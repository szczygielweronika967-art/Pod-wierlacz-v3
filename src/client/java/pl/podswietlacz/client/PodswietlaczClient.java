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
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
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
import java.util.regex.Pattern;

public class PodswietlaczClient implements ClientModInitializer {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("podswietlacz_frazy.json");

    private static final List<String> BANNED_PHRASES = new ArrayList<>();
    private static final LinkedList<AlertEntry> MINI_CHAT = new LinkedList<>();

    private static final Set<String> IGNORED_WORDS = Set.of(
        "gracz", "vip", "svip", "mvip", "sponsor", "elita", "legenda",
        "admin", "mod", "moderator", "helper", "kidmod", "wlasciciel", "headadmin", "zarzad",
        "serwer", "server", "info", "informacja", "ogloszenie", "alert", "system", "konsola", "sklep", "event"
    );

    private static String lastSender = "";
    private static String lastContent = "";
    private static int consecutiveMessages = 0;
    private static int scrollOffset = 0;


    private static int boxLeft = 4;
    private static int boxTop = 10;
    private static int boxRight = 260;
    private static int boxBottom = 100;

    private static final Pattern REPEAT_20_PATTERN = Pattern.compile("(.{1,12}?)(?:\\s*\\1){19,}", Pattern.CASE_INSENSITIVE);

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

        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (screen instanceof ChatScreen) {
                scrollOffset = 0;
                ScreenMouseEvents.allowMouseScroll(screen).register((scr, mouseX, mouseY, horizontalAmount, verticalAmount) -> {
                    if (mouseX >= boxLeft && mouseX <= boxRight && mouseY >= boxTop - 15 && mouseY <= boxBottom + 5) {
                        if (verticalAmount > 0) {
                            scrollOffset++;
                        } else if (verticalAmount < 0 && scrollOffset > 0) {
                            scrollOffset--;
                        }
                        return false;
                    }
                    return true;
                });
            }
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
        String clean = original.getString().replaceAll("§.", "");
        if (clean.startsWith("[Podświetlacz]") || clean.startsWith("[FRAZA]") || clean.startsWith("[SPAM") || clean.startsWith("[ZNAKI]")) {
            return original;
        }

        String sender = extractSender(clean);
        String content = extractContent(clean);

        if (!sender.isEmpty()) {
            if (sender.equalsIgnoreCase(lastSender) && content.equalsIgnoreCase(lastContent)) {
                consecutiveMessages++;
            } else {
                lastSender = sender;
                lastContent = content;
                consecutiveMessages = 1;
            }
        } else {
            lastSender = "";
            lastContent = "";
            consecutiveMessages = 0;
        }


        boolean isSpam = !sender.isEmpty() && consecutiveMessages >= 6;
        boolean isStretch = REPEAT_20_PATTERN.matcher(content).find();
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
            .append(Component.literal(clean).withStyle(highlightColor));

        addToMiniChat(highlighted);

        Minecraft client = Minecraft.getInstance();
        if (client.player != null) {
            client.player.playSound(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0f, 1.2f);
        }

        return highlighted;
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

    private String extractSender(String clean) {
        int sepIdx = findSeparator(clean);
        if (sepIdx > 0 && sepIdx < 60) {
            String before = clean.substring(0, sepIdx).trim();
            String[] words = before.split("\\s+");
            String candidate = words[words.length - 1].replaceAll("[^a-zA-Z0-9_]", "");
            if (isValidNick(candidate)) return candidate;
        }
        int angleEnd = clean.indexOf('>');
        if (clean.startsWith("<") && angleEnd > 1 && angleEnd < 30) {
            String candidate = clean.substring(1, angleEnd).replaceAll("[^a-zA-Z0-9_]", "");
            if (isValidNick(candidate)) return candidate;
        }
        return "";
    }

    private String extractContent(String clean) {
        int sepIdx = findSeparator(clean);
        if (sepIdx > 0 && sepIdx < 60) {
            return clean.substring(sepIdx + 1).trim();
        }
        int angleEnd = clean.indexOf('>');
        if (clean.startsWith("<") && angleEnd > 1 && angleEnd < 30) {
            return clean.substring(angleEnd + 1).trim();
        }
        return clean;
    }

    private int findSeparator(String clean) {
        int firstArrow = clean.indexOf('»');
        if (firstArrow > 0 && firstArrow < 60) {
            int secondArrow = clean.indexOf('»', firstArrow + 1);
            if (secondArrow > firstArrow && secondArrow < 60) return secondArrow;
            int colonAfter = clean.indexOf(':', firstArrow + 1);
            if (colonAfter > firstArrow && colonAfter < 60) return colonAfter;
            return firstArrow;
        }
        int colon = clean.indexOf(':');
        return (colon > 0 && colon < 60) ? colon : -1;
    }

    private boolean isValidNick(String nick) {
        if (nick.length() < 3 || nick.length() > 16) return false;
        return !IGNORED_WORDS.contains(nick.toLowerCase(Locale.ROOT));
    }

    private void addToMiniChat(Component msg) {
        synchronized (MINI_CHAT) {
            MINI_CHAT.addFirst(new AlertEntry(msg, System.currentTimeMillis()));
            while (MINI_CHAT.size() > 50) {
                MINI_CHAT.removeLast();
            }
        }
    }

    private void renderMiniChat(GuiGraphics graphics) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.options.hideGui) return;

        boolean chatOpen = client.screen instanceof ChatScreen;
        long now = System.currentTimeMillis();

        List<AlertEntry> entries = new ArrayList<>();
        synchronized (MINI_CHAT) {
            for (AlertEntry entry : MINI_CHAT) {
                if (chatOpen || (now - entry.timestamp()) < 25_000L) {
                    entries.add(entry);
                }
            }
        }

        if (entries.isEmpty()) return;

        Font font = client.font;
        int screenHeight = client.getWindow().getGuiScaledHeight();

        float scale = 0.8f;
        int boxWidth = 310;
        int baseX = 4;
        int baseY = screenHeight - 195;

        List<FormattedCharSequence> allLines = new ArrayList<>();
        for (int i = entries.size() - 1; i >= 0; i--) {
            allLines.addAll(font.split(entries.get(i).message(), boxWidth - 8));
        }

        int maxVisible = 8;
        int maxScroll = Math.max(0, allLines.size() - maxVisible);
        if (!chatOpen) scrollOffset = 0;
        if (scrollOffset > maxScroll) scrollOffset = maxScroll;

        int endIdx = allLines.size() - scrollOffset;
        int startIdx = Math.max(0, endIdx - maxVisible);
        List<FormattedCharSequence> visibleLines = allLines.subList(startIdx, endIdx);

        int lineHeight = 10;
        int totalHeight = visibleLines.size() * lineHeight;
        int scaledX = (int) (baseX / scale);
        int bottomY = (int) (baseY / scale);
        int topTextY = bottomY - totalHeight;
        int headerY = topTextY - 12;

        boxLeft = baseX - 3;
        boxTop = (int) ((headerY - 3) * scale);
        boxRight = (int) ((scaledX + boxWidth) * scale);
        boxBottom = (int) ((bottomY + 3) * scale);

        graphics.pose().pushMatrix();
        graphics.pose().scale(scale, scale);

        graphics.fill(scaledX - 3, headerY - 3, scaledX + boxWidth, bottomY + 3, 0x99000000);
        String title = chatOpen && maxScroll > 0
            ? "▲ PODŚWIETLONE (kółko myszy: +" + scrollOffset + "/" + maxScroll + ")"
            : "▲ PODŚWIETLONE WIADOMOŚCI";
        graphics.drawString(font, Component.literal(title).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD), scaledX, headerY, 0xFFFFFFFF);

        for (int i = 0; i < visibleLines.size(); i++) {
            graphics.drawString(font, visibleLines.get(i), scaledX, topTextY + (i * lineHeight), 0xFFFFFFFF);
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
