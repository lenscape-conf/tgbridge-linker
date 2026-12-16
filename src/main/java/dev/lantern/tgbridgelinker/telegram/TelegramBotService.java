package dev.lantern.tgbridgelinker.telegram;

import dev.lantern.tgbridgelinker.TgBridgeLinkerPlugin;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.telegram.telegrambots.bots.TelegramLongPollingBot;
import org.telegram.telegrambots.meta.TelegramBotsApi;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.send.SendPhoto;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.DeleteMessage;
import org.telegram.telegrambots.meta.api.objects.InputFile;
import org.telegram.telegrambots.meta.api.objects.Message;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.updatesreceivers.DefaultBotSession;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class TelegramBotService extends TelegramLongPollingBot {
    private final TgBridgeLinkerPlugin plugin;
    private final String token;
    private final String username;
    private TelegramBotsApi api;
    private DefaultBotSession session;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "tgbridge-linker-tg");
        t.setDaemon(true);
        return t;
    });
    private final ItemViews views;
    private final PlayerCommands commands;
    private final MenuService menus;

    public TelegramBotService(TgBridgeLinkerPlugin plugin, String token, String username) {
        super(token);
        this.plugin = plugin;
        this.token = token;
        this.username = username == null ? "" : username;
        this.views = new ItemViews(plugin, this);
        this.commands = new PlayerCommands(plugin, this);
        this.menus = new MenuService(plugin, this);
        scheduler.scheduleWithFixedDelay(() -> {
            try { views.sweep(); menus.sweep(); } catch (Throwable ignored) {}
        }, 5, 5, TimeUnit.SECONDS);
    }

    public ItemViews getViews() { return views; }
    public MenuService menus() { return menus; }
    PlayerCommands commands() { return commands; }

    public void start() throws Exception {
        if (token == null || token.isBlank()) throw new IllegalArgumentException("Telegram bot token is empty");
        api = new TelegramBotsApi(DefaultBotSession.class);
        session = (DefaultBotSession) api.registerBot(this);
        plugin.getLogger().info("Telegram bot started.");
    }

    public void shutdown() {
        // DefaultBotSession.stop() can block on the server thread (long polling). Never block disable.
        try {
            DefaultBotSession s = session;
            session = null;
            if (s != null) {
                Thread t = new Thread(() -> {
                    try { s.stop(); } catch (Throwable ignored) {}
                }, "tgbridge-linker-tg-stop");
                t.setDaemon(true);
                t.start();
                try { t.join(1500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        } catch (Throwable ignored) {}
        try { scheduler.shutdownNow(); } catch (Throwable ignored) {}
    }

    @Override
    public String getBotUsername() {
        return username == null || username.isBlank() ? "tgbridge_linker_bot" : username;
    }

    @Override
    public void onUpdateReceived(Update update) {
        try {
            if (update.hasCallbackQuery()) {
                handleCallback(update);
                return;
            }
            if (!update.hasMessage() || !update.getMessage().hasText()) return;
            Message msg = update.getMessage();
            String text = msg.getText().trim();
            if (!text.startsWith("/")) return;
            dispatchCommand(msg.getChatId(), msg.getMessageThreadId(),
                    msg.getFrom() == null ? 0 : msg.getFrom().getId(), msg.getMessageId(), text);
        } catch (Throwable t) {
            plugin.getLogger().warning("Telegram update error: " + t.getMessage());
        }
    }

    private static final java.util.Set<String> COMMANDS = java.util.Set.of("/playerinfo", "/stats", "/playerlist", "/online", "/list", "/menu",
            "/inv", "/invplayer", "/invasuser", "/inventory", "/ender", "/enderasuser", "/enderchest",
            "/item", "/itemasuser", "/itemplayer");
    private final Map<String, Long> handledCommands = new ConcurrentHashMap<>();

    public static boolean isCommandText(String text) {
        if (text == null) return false;
        String cmd = text.trim().split("\\s+")[0].toLowerCase(Locale.ROOT);
        int at = cmd.indexOf('@');
        if (at > 0) cmd = cmd.substring(0, at);
        return COMMANDS.contains(cmd);
    }

    /**
     * Единая точка входа для команд. Её вызывают и этот бот (long polling), и плагин для сообщений, которые
     * увидел основной бот tgbridge: в группе второй бот обычные "/команды" без @имени не получает.
     */
    public void dispatchCommand(long chatId, Integer threadId, long fromId, int messageId, String text) {
        if (!isCommandText(text)) return;
        long now = System.currentTimeMillis();
        handledCommands.values().removeIf(t -> now - t > 120_000);
        if (handledCommands.putIfAbsent(chatId + ":" + messageId, now) != null) return; // уже обработано другим путём

        String cmd = text.trim().split("\\s+")[0].toLowerCase(Locale.ROOT);
        int at = cmd.indexOf('@');
        if (at > 0) cmd = cmd.substring(0, at);

        if (plugin.getConfig().getBoolean("telegram-bot.delete-user-command", true)) {
            scheduleDelete(String.valueOf(chatId), messageId, plugin.getConfig().getInt("telegram-bot.auto-delete-seconds", 60));
        }
        if (!isAllowedChat(chatId, threadId)) return;
        if (!plugin.getConfig().getBoolean("telegram-commands.enabled", true)) return;
        try {
            String[] words = text.trim().split("\\s+");
            String[] args = java.util.Arrays.copyOfRange(words, 1, words.length);
            String name = cmd.substring(1);
            switch (name) {
                case "menu" -> {
                    if (ensureLinked(chatId, threadId, fromId)) menus.open(chatId, threadId, fromId, "main");
                }
                case "list", "playerlist", "online" -> {
                    if (!plugin.getConfig().getBoolean("telegram-commands.playerlist.enabled", true)) {
                        sendAutoDelete(chatId, threadId, plugin.msgPlain("tg-cmd-disabled"));
                    } else if (ensureLinked(chatId, threadId, fromId)) {
                        menus.open(chatId, threadId, fromId, "online");
                    }
                }
                default -> commands.run(chatId, threadId, fromId, name, args);
            }
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.WARNING, "Telegram command error: " + t, t);
        }
    }

    private boolean isAllowedChat(long chatId, Integer threadId) {
        java.util.List<TgBridgeLinkerPlugin.ChatTarget> allowed = plugin.parseChatTargets("telegram-bot.allowed-chat-ids");
        if (allowed == null || allowed.isEmpty()) return true;
        for (TgBridgeLinkerPlugin.ChatTarget t : allowed) {
            if (t.chatId() != chatId) continue;
            if (t.threadId() == null) return true; // whole chat allowed
            if (threadId != null && t.threadId().equals(threadId)) return true;
        }
        return false;
    }

    private Player resolveLinkedOnlinePlayer(long tgId) {
        UUID uuid = plugin.getLinkedMinecraftUuid(tgId);
        if (uuid == null) return null;
        return Bukkit.getPlayer(uuid);
    }

    boolean ensureLinked(long chatId, Integer threadId, long fromId) {
        String mode = plugin.getConfig().getString("telegram-commands.access", "linked");
        if (!"linked".equalsIgnoreCase(mode)) return true;
        if (plugin.getLinkedMinecraftUuid(fromId) != null) return true;
        sendAutoDelete(chatId, threadId, plugin.msgPlain("tg-cmd-not-linked"));
        return false;
    }

    private void sendTextInventoryFallback(long chatId, Integer threadId, Player p, boolean ender) {
        org.bukkit.inventory.Inventory inv = ender ? p.getEnderChest() : p.getInventory();
        StringBuilder sb = new StringBuilder();
        sb.append("<b>").append(ender ? "Ender chest: " : "Inventory: ").append(escape(p.getName())).append("</b>");
        int count = 0;
        int max = ender ? inv.getSize() : Math.min(inv.getSize(), 36);
        for (int slot = 0; slot < max; slot++) {
            ItemStack it = inv.getItem(slot);
            if (it == null || it.getType().isAir()) continue;
            if (count++ < 40) sb.append("\n").append(slot + 1).append(". ").append(escape(prettyItemName(it))).append(" x").append(it.getAmount());
        }
        if (count == 0) sb.append("\n<i>Empty</i>");
        if (count > 40) sb.append("\n...");
        sb.append("\n\n<i>(Image render unavailable: InteractiveChatDiscordSrvAddon required)</i>");
        sendAutoDelete(chatId, threadId, sb.toString());
    }
    private void handleCallback(Update update) {
        var cq = update.getCallbackQuery();
        String data = cq.getData();
        if (data != null && data.startsWith("v:")) {
            views.onCallback(cq);
        } else if (data != null && data.startsWith("m:")) {
            menus.onCallback(cq);
        } else {
            answer(cq.getId(), "Кнопка устарела", false);
        }
    }

    private void answer(String callbackId, String text, boolean alert) {
        try {
            AnswerCallbackQuery a = new AnswerCallbackQuery();
            a.setCallbackQueryId(callbackId);
            a.setText(text);
            a.setShowAlert(alert);
            execute(a);
        } catch (Throwable ignored) {}
    }

    public void sendPlain(long chatId, Integer threadId, String html) {
        try {
            SendMessage sm = new SendMessage();
            sm.setChatId(String.valueOf(chatId));
            if (threadId != null) sm.setMessageThreadId(threadId);
            sm.setText(html);
            sm.setParseMode("HTML");
            execute(sm);
        } catch (Throwable t) {
            plugin.getLogger().warning("TG send failed: " + t.getMessage());
        }
    }
    public void sendAutoDelete(long chatId, Integer threadId, String html) {
        try {
            SendMessage sm = new SendMessage();
            sm.setChatId(String.valueOf(chatId));
            if (threadId != null) sm.setMessageThreadId(threadId);
            sm.setText(html);
            sm.setParseMode("HTML");
            Message sent = execute(sm);
            scheduleDelete(String.valueOf(chatId), sent.getMessageId(), plugin.getConfig().getInt("telegram-bot.auto-delete-seconds", 60));
        } catch (Throwable t) {
            plugin.getLogger().warning("TG send failed: " + t.getMessage());
        }
    }

    public Message sendPhotoAutoDelete(long chatId, Integer threadId, byte[] png, String captionHtml, InlineKeyboardMarkup markup) {
        try {
            SendPhoto sp = new SendPhoto();
            sp.setChatId(String.valueOf(chatId));
            if (threadId != null) sp.setMessageThreadId(threadId);
            sp.setPhoto(new InputFile(new ByteArrayInputStream(png), "render.png"));
            if (captionHtml != null) {
                sp.setCaption(captionHtml);
                sp.setParseMode("HTML");
            }
            if (markup != null) sp.setReplyMarkup(markup);
            Message sent = execute(sp);
            scheduleDelete(String.valueOf(chatId), sent.getMessageId(), plugin.getConfig().getInt("telegram-bot.auto-delete-seconds", 60));
            return sent;
        } catch (Throwable t) {
            plugin.getLogger().warning("TG photo send failed: " + t.getMessage());
            return null;
        }
    }

    /** Фото без автоудаления: им управляет ItemViews. */
    public Message sendPhoto(long chatId, Integer threadId, byte[] png, String captionHtml, InlineKeyboardMarkup markup) {
        try {
            SendPhoto sp = new SendPhoto();
            sp.setChatId(String.valueOf(chatId));
            if (threadId != null) sp.setMessageThreadId(threadId);
            sp.setPhoto(new InputFile(new ByteArrayInputStream(png), "render.png"));
            if (captionHtml != null) {
                sp.setCaption(captionHtml);
                sp.setParseMode("HTML");
            }
            if (markup != null) sp.setReplyMarkup(markup);
            return execute(sp);
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.WARNING, "Telegram sendPhoto failed: " + t.getMessage());
            return null;
        }
    }

    public void deleteMessage(long chatId, int messageId) {
        try {
            DeleteMessage dm = new DeleteMessage();
            dm.setChatId(String.valueOf(chatId));
            dm.setMessageId(messageId);
            execute(dm);
        } catch (Throwable ignored) {}
    }

    public void scheduleDelete(String chatId, int messageId, int seconds) {
        if (seconds <= 0) return;
        scheduler.schedule(() -> {
            try {
                DeleteMessage dm = new DeleteMessage();
                dm.setChatId(chatId);
                dm.setMessageId(messageId);
                execute(dm);
            } catch (Throwable ignored) {}
        }, seconds, TimeUnit.SECONDS);
    }

    private static String prettyItemName(ItemStack item) {
        if (item.hasItemMeta() && item.getItemMeta().hasDisplayName()) return item.getItemMeta().getDisplayName();
        String n = item.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
        if (n.isEmpty()) return "item";
        return Character.toUpperCase(n.charAt(0)) + n.substring(1);
    }

    public static String escapeHtml(String s) { return escape(s); }
    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

}
