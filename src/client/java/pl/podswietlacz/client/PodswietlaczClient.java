package pl.podswietlacz.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PodswietlaczClient implements ClientModInitializer {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("podswietlacz_frazy.json");

    private static final List<String> BANNED_PHRASES = new ArrayList<>();
    private static final LinkedList<AlertEntry> MINI_CHAT = new LinkedList<>();

    private static final Set<String> IGNORED_PREFIXES = Set.of(
        "gracz", "vip", "svip", "mvip", "sponsor", "elita", "legenda",
        "admin", "mod", "moderator", "helper", "kidmod", "wlasciciel", "headadmin", "zarzad",
        "serwer", "server", "info", "informacja", "ogloszenie", "alert", "system", "konsola", "sklep", "event"
    );

    private static String lastSender = "";
    private static int consecutiveMessages = 0;
    private static long lastMessageTime = 0L;

    private static final Pattern STRETCH_PATTERN = Pattern.compile("(.{1,6}?)\\1{3,}", Pattern.CASE_INSENSITIVE);

    private record AlertEntry(Component message, long timestamp) {}

    @Override
    public void onInitializeClient() {
        loadPhrases();

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("szukaj")
                .then(ClientCommandManager.literal("dodaj")
                    .then(ClientCommandManager.argument("fraza", StringArgumentType.greedyString())
                        .executes(ctx -> {
                            String phrase = StringArgumentType.getString(ctx, "fraza").trim().toLowerCase(Locale.ROOT);
                            if (!phrase.isEmpty() && !BANNED_PHRASES.contains(phrase)) {
                                BANNED_PHRASES.add(phrase);
                                savePhrases();
                                ctx.getSource().sendFeedback(Component.literal("[Podświetlacz] Dodano frazę: ").withStyle(ChatFormatting.GREEN)
                                    .append(Component.literal(phrase).withStyle(ChatFormatting.YELLOW)));
                            } else {
                                ctx.getSource().sendFeedback(Component.literal("[Podświetlacz] Ta fraza już jest na liście.").withStyle(ChatFormatting.RED));
                            }
                            return 1;
                        })
                    )
                )
                .then(ClientCommandManager.literal("usun")
                    .then(ClientCommandManager.argument("fraza", StringArgumentType.greedyString())
                        .executes(ctx -> {
                            String phrase = StringArgumentType.getString(ctx, "fraza").trim().toLowerCase(Locale.ROOT);
                            if (BANNED_PHRASES.remove(phrase)) {
                                savePhrases();
                                ctx.getSource().sendFeedback(Component.literal("[Podświetlacz] Usunięto frazę: ").withStyle(ChatFormatting.GREEN)
                                    .append(Component.literal(phrase).withStyle(ChatFormatting.YELLOW)));
                            } else {
                                ctx.getSource().sendFeedback(Component.literal("[Podświetlacz] Nie znaleziono takiej frazy.").withStyle(ChatFormatting.RED));
                            }
                            return 1;
                        })
                    )
                )
                .then(ClientCommandManager.literal("lista")
                    .executes(ctx -> {
                        if (BANNED_PHRASES.isEmpty()) {
                            ctx.getSource().sendFeedback(Component.literal("[Podświetlacz] Lista zakazanych fraz jest pusta.").withStyle(ChatFormatting.GRAY));
                        } else {
                            ctx.getSource().sendFeedback(Component.literal("[Podświetlacz] Zakazane frazy: " + String.join(", ", BANNED_PHRASES)).withStyle(ChatFormatting.AQUA));
                        }
                        return 1;
                    })
                )
            );
        });

        ClientReceiveMessageEvents.ALLOW_CHAT.register((message, signedMessage, sender, params, receptionTimestamp) -> {
            Component modified = processIncomingMessage(message);
            if (modified != message) {
                Minecraft.getInstance().gui.getChat().addMessage(modified);
                return false;
            }
            return true;
        });

        ClientReceiveMessageEvents.MODIFY_GAME.register((message, overlay) -> {
            if (overlay) return message;
            return processIncomingMessage(message);
        });

        HudElementRegistry.addLast(
            Identifier.fromNamespaceAndPath("podswietlacz", "mini_chat"),
            (graphics, deltaTracker) -> renderMiniChat(graphics)
        );
    }

    private Component processIncomingMessage(Component original) {
        String raw = original.getString();
        if (raw.startsWith("[Podświetlacz]") || raw.startsWith("[FRAZA]") || raw.startsWith("[SPAM") || raw.startsWith("[ZNAKI]")) {
            return original;
        }

        String sender = extractSender(raw);
        String content = extractContent(raw);

        long now = System.currentTimeMillis();
        if (!sender.isEmpty()) {
            if (sender.equalsIgnoreCase(lastSender) && (now - lastMessageTime) < 30_000L) {
                consecutiveMessages++;
            } else {
                lastSender = sender;
                consecutiveMessages = 1;
            }
            lastMessageTime = now;
        }

        boolean isSpam = !sender.isEmpty() && consecutiveMessages >= 6;
        boolean isStretch = hasStretchedText(content);
        boolean isBanned = hasBannedPhrase(content);

        if (!isSpam && !isStretch && !isBanned) {
            return original;
        }

        ChatFormatting highlightColor;
        String tag;
        if (isBanned) {
            highlightColor = ChatFormatting.RED;
            tag = "[FRAZA] ";
        } else if (isSpam) {
            highlightColor = ChatFormatting.BLUE;
            tag = "[SPAM x" + consecutiveMessages + "] ";
        } else {
            highlightColor = ChatFormatting.LIGHT_PURPLE;
            tag = "[ZNAKI] ";
        }

        MutableComponent highlighted = Component.literal(tag).withStyle(highlightColor, ChatFormatting.BOLD)
            .append(Component.literal(raw).withStyle(highlightColor));

        addToMiniChat(highlighted);

        Minecraft client = Minecraft.getInstance();
        if (client.player != null) {
            client.player.playSound(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0f, 1.2f);
        }

        return highlighted;
    }

    private boolean hasStretchedText(String text) {
        Matcher matcher = STRETCH_PATTERN.matcher(text);
        while (matcher.find()) {
            if (matcher.group(0).length() >= 20) {
                return true;
            }
        }
        return false;
    }

    private boolean hasBannedPhrase(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String phrase : BANNED_PHRASES) {
            if (lower.contains(phrase)) {
                return true;
            }
        }
        return false;
    }

    private String extractSender(String raw) {
        int sepIdx = findMessageSeparatorIndex(raw);
        if (sepIdx > 0 && sepIdx < 60) {
            String prefix = raw.substring(0, sepIdx).trim();
            String[] parts = prefix.split("\\s+");
            String candidate = parts[parts.length - 1].replaceAll("[^a-zA-Z0-9_]", "");
            if (isValidPlayerNick(candidate)) {
                return candidate;
            }
        }
        int angleEnd = raw.indexOf('>');
        if (raw.startsWith("<") && angleEnd > 1 && angleEnd < 30) {
            String candidate = raw.substring(1, angleEnd).replaceAll("[^a-zA-Z0-9_]", "");
            if (isValidPlayerNick(candidate)) {
                return candidate;
            }
        }
        return "";
    }

    private String extractContent(String raw) {
        int sepIdx = findMessageSeparatorIndex(raw);
        if (sepIdx > 0 && sepIdx < 60) {
            return raw.substring(sepIdx + 1).trim();
        }
        int angleEnd = raw.indexOf('>');
        if (raw.startsWith("<") && angleEnd > 1 && angleEnd < 30) {
            return raw.substring(angleEnd + 1).trim();
        }
        return raw;
    }

    private int findMessageSeparatorIndex(String raw) {
        int arrowIdx = raw.indexOf('»');
        int colonIdx = raw.indexOf(':');

        if (arrowIdx > 0 && colonIdx > arrowIdx && colonIdx < 60) {
            String between = raw.substring(arrowIdx + 1, colonIdx).trim();
            String[] parts = between.split("\\s+");
            String candidate = parts[parts.length - 1].replaceAll("[^a-zA-Z0-9_]", "");
            if (isValidPlayerNick(candidate)) {
                return colonIdx;
            }
        }
        if (arrowIdx > 0 && arrowIdx < 60) {
            return arrowIdx;
        }
        if (colonIdx > 0 && colonIdx < 60) {
            return colonIdx;
        }
        return -1;
    }

    private boolean isValidPlayerNick(String nick) {
        if (nick.length() < 3 || nick.length() > 16) return false;
        return !IGNORED_PREFIXES.contains(nick.toLowerCase(Locale.ROOT));
    }

    private void addToMiniChat(Component msg) {
        synchronized (MINI_CHAT) {
            MINI_CHAT.addFirst(new AlertEntry(msg, System.currentTimeMillis()));
            while (MINI_CHAT.size() > 8) {
                MINI_CHAT.removeLast();
            }
        }
    }

    private void renderMiniChat(GuiGraphics graphics) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.options.hideGui) return;

        boolean chatOpen = client.screen instanceof ChatScreen;
        long now = System.currentTimeMillis();

        List<AlertEntry> visible = new ArrayList<>();
        synchronized (MINI_CHAT) {
            for (AlertEntry entry : MINI_CHAT) {
                if (chatOpen || (now - entry.timestamp()) < 25_000L) {
                    visible.add(entry);
                }
            }
        }

        if (visible.isEmpty()) return;

        Font font = client.font;
        int screenHeight = client.getWindow().getGuiScaledHeight();

        float scale = 0.8f;
        int maxBoxWidth = 310;
        int baseX = 4;
        int baseY = screenHeight - 195;

        graphics.pose().pushMatrix();
        graphics.pose().scale(scale, scale);

        int scaledX = (int) (baseX / scale);
        int bottomY = (int) (baseY / scale);

        List<FormattedCharSequence> allLinesTopToBottom = new ArrayList<>();
        for (int i = visible.size() - 1; i >= 0; i--) {
            List<FormattedCharSequence> wrapped = font.split(visible.get(i).message(), maxBoxWidth - 8);
            allLinesTopToBottom.addAll(wrapped);
        }

        int lineHeight = 10;
        int totalTextHeight = allLinesTopToBottom.size() * lineHeight;
        int topTextY = bottomY - totalTextHeight;
        int headerY = topTextY - 12;

        graphics.fill(scaledX - 3, headerY - 3, scaledX + maxBoxWidth, bottomY + 3, 0x88000000);
        graphics.drawString(font, Component.literal("▲ PODŚWIETLONE WIADOMOŚCI").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD), scaledX, headerY, 0xFFFFFFFF);

        for (int i = 0; i < allLinesTopToBottom.size(); i++) {
            int y = topTextY + (i * lineHeight);
            graphics.drawString(font, allLinesTopToBottom.get(i), scaledX, y, 0xFFFFFFFF);
        }

        graphics.pose().popMatrix();
    }

    private void loadPhrases() {
        try {
            if (Files.exists(CONFIG_PATH)) {
                String json = Files.readString(CONFIG_PATH);
                Type listType = new TypeToken<List<String>>() {}.getType();
                List<String> loaded = GSON.fromJson(json, listType);
                if (loaded != null) {
                    BANNED_PHRASES.clear();
                    BANNED_PHRASES.addAll(loaded);
                }
            } else {
                savePhrases();
            }
        } catch (IOException ignored) {}
    }

    private void savePhrases() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(BANNED_PHRASES));
        } catch (IOException ignored) {}
    }
}
