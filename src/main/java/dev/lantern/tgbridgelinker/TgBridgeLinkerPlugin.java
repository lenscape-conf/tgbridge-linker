package dev.lantern.tgbridgelinker;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.plugin.java.JavaPlugin;
import dev.lantern.tgbridgelinker.interactive.InteractiveRenderService;
import dev.lantern.tgbridgelinker.telegram.TelegramBotService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.logging.Level;

public final class TgBridgeLinkerPlugin extends JavaPlugin implements TabCompleter, Listener {

    private final Map<String, PendingLink> pendingByCode = new ConcurrentHashMap<>();
    private final Map<Long, LinkRecord> linksByTgId = new ConcurrentHashMap<>();
    private final Map<UUID, Long> tgIdByUuid = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastUnlinkedNoticeAt = new ConcurrentHashMap<>();

    private File linksFile;
    private YamlConfiguration linksConfig;
    private volatile boolean eventHooked = false;
    private volatile boolean commandHooked = false;
    private volatile boolean reloadHooked = false;
    private volatile boolean linksLoaded = false;
    private volatile boolean linksDirty = false;
    private Consumer<Object> tgChatConsumer;
    private Consumer<Object> mcChatConsumer;
    private Consumer<Object> tgRawMessageConsumer;
    private Consumer<Object> reloadConsumer;

    private InteractiveRenderService interactiveRenderService;
    private TelegramBotService telegramBotService;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        mergeConfigDefaults();
        loadLinks();
        interactiveRenderService = new InteractiveRenderService(this);
        hookTgBridge();
        startTelegramBot();
        Bukkit.getPluginManager().registerEvents(this, this);
        // tgbridge may initialize later; retry a few times.
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (!eventHooked || !commandHooked) {
                hookTgBridge();
            }
            if (interactiveRenderService != null && !interactiveRenderService.isIcdsrAddonPresent()) {
                interactiveRenderService.detect();
            }
        }, 40L, 100L);
        if (getCommand("tg") != null) getCommand("tg").setTabCompleter(this);
        getLogger().info("TgBridgeLinker enabled. Links: " + linksByTgId.size());
    }

    @Override
    public void onDisable() {
        unregisterTgHooks();
        if (telegramBotService != null) {
            try { telegramBotService.shutdown(); } catch (Throwable ignored) {}
            telegramBotService = null;
        }
        if (linksDirty) {
            saveLinks();
        } else {
            getLogger().info("Links unchanged, skipping links.yml save on disable.");
        }
    }


    private void mergeConfigDefaults() {
        try {
            java.io.InputStream in = getResource("config.yml");
            if (in == null) return;
            try (java.io.InputStreamReader reader = new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)) {
                org.bukkit.configuration.file.YamlConfiguration def = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(reader);
                getConfig().setDefaults(def);
                getConfig().options().copyDefaults(true);
                saveConfig();
            }
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Failed to merge config defaults: " + t.getMessage(), t);
        }
    }

    /* ------------------------- Commands ------------------------- */

    @Override
    public java.util.List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String name = command.getName().toLowerCase(Locale.ROOT);
        if (!name.equals("tg") && !name.equals("tglink") && !name.equals("tglinkadmin")) return java.util.Collections.emptyList();
        if (args.length == 1) {
            java.util.List<String> base = new java.util.ArrayList<>();
            base.add("link");
            base.add("status");
            base.add("unlink");
            if (sender.hasPermission("tgbridgelinker.admin")) {
                base.add("reload");
                base.add("info");
            }
            String p = args[0].toLowerCase(Locale.ROOT);
            java.util.List<String> out = new java.util.ArrayList<>();
            for (String s : base) if (s.startsWith(p)) out.add(s);
            return out;
        }
        if (args.length == 2 && sender.hasPermission("tgbridgelinker.admin")) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (sub.equals("info") || sub.equals("unlink")) {
                String p = args[1].toLowerCase(Locale.ROOT);
                java.util.List<String> out = new java.util.ArrayList<>();
                for (Player pl : Bukkit.getOnlinePlayers()) {
                    if (pl.getName().toLowerCase(Locale.ROOT).startsWith(p)) out.add(pl.getName());
                }
                return out;
            }
        }
        return java.util.Collections.emptyList();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String name = command.getName().toLowerCase(Locale.ROOT);
        if (!name.equals("tg") && !name.equals("tglink") && !name.equals("tglinkadmin")) return false;

        // Support legacy /tglink and /tglinkadmin
        if (name.equals("tglinkadmin")) {
            return handleAdmin(sender, args);
        }
        if (name.equals("tglink")) {
            // /tglink status|unlink|link or just /tglink
            if (args.length == 0) return handleLink(sender);
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (sub.equals("status")) return handleStatus(sender);
            if (sub.equals("unlink")) return handleUnlink(sender);
            if (sub.equals("link")) return handleLink(sender);
            return handleLink(sender);
        }

        // /tg ...
        if (args.length == 0) {
            sender.sendMessage(colorize("&#1E6E87› &#8FD3E8Использование: &#4DB8D9/tg link&#8FD3E8, &#4DB8D9/tg status&#8FD3E8, &#4DB8D9/tg unlink"));
            if (sender.hasPermission("tgbridgelinker.admin")) {
                sender.sendMessage(colorize("&#1E6E87› &#8FD3E8Админ: &#4DB8D9/tg reload&#8FD3E8, &#4DB8D9/tg info <ник|tgId>&#8FD3E8, &#4DB8D9/tg unlink <ник|tgId>"));
            }
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "link" -> { return handleLink(sender); }
            case "status" -> { return handleStatus(sender); }
            case "unlink" -> {
                if (args.length >= 2 && sender.hasPermission("tgbridgelinker.admin")) {
                    return handleAdminUnlink(sender, args[1]);
                }
                return handleUnlink(sender);
            }
            case "reload" -> { return handleAdminReload(sender); }
            case "info" -> {
                if (args.length < 2) {
                    sender.sendMessage(colorize("&#1E6E87› &#8FD3E8Использование: &#4DB8D9/tg info <ник|tgId|uuid>"));
                    return true;
                }
                return handleAdminInfo(sender, args[1]);
            }
            default -> {
                sender.sendMessage(colorize("&#1E6E87› &#8FD3E8Неизвестная команда. Используй &#4DB8D9/tg link&#8FD3E8."));
                return true;
            }
        }
    }

    private boolean handleLink(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(msg("only-player"));
            return true;
        }
        if (!player.hasPermission("tgbridgelinker.use")) {
            player.sendMessage(msg("no-permission"));
            return true;
        }
        cleanupExpiredCodes();
        Long existingTg = tgIdByUuid.get(player.getUniqueId());
        if (existingTg != null) {
            LinkRecord rec = linksByTgId.get(existingTg);
            if (rec != null) {
                player.sendMessage(msg("already-linked")
                        .replace("%tg_name%", safe(rec.tgName))
                        .replace("%tg_id%", String.valueOf(existingTg)));
                return true;
            }
        }
        String code = generateCode();
        long expiresAt = Instant.now().getEpochSecond() + getConfig().getLong("code-ttl-seconds", 600);
        pendingByCode.put(code, new PendingLink(player.getUniqueId(), player.getName(), expiresAt));
        long minutes = Math.max(1, (expiresAt - Instant.now().getEpochSecond()) / 60);

        String botUsername = getConfig().getString("telegram-bot.username", "lenscapebot");
        if (botUsername == null || botUsername.isBlank()) botUsername = "lenscapebot";
        botUsername = botUsername.startsWith("@") ? botUsername.substring(1) : botUsername;
        String botUrl = "https://t.me/" + botUsername;
        String linkCommand = "/link " + code;

        Component message = Component.empty()
                .append(legacyMsg("&#1E6E87› &#8FD3E8Код для привязки Telegram: &#4DB8D9" + code))
                .append(Component.newline())
                .append(legacyMsg("&#1E6E87› &#8FD3E81. Открой в Telegram бота "))
                .append(legacyMsg("&#4DB8D9@" + botUsername)
                        .clickEvent(ClickEvent.openUrl(botUrl))
                        .hoverEvent(HoverEvent.showText(legacyMsg("&#8FD3E8Открыть бота в Telegram"))))
                .append(Component.newline())
                .append(legacyMsg("&#1E6E87› &#8FD3E82. Отправь ему команду: "))
                .append(legacyMsg("&#4DB8D9" + linkCommand)
                        .clickEvent(ClickEvent.copyToClipboard(linkCommand))
                        .hoverEvent(HoverEvent.showText(legacyMsg("&#8FD3E8Нажми, чтобы скопировать команду"))))
                .append(Component.newline())
                .append(legacyMsg("&#1E6E87› &#8FD3E8Код действует &#4DB8D9" + minutes + " мин&#8FD3E8."));

        player.sendMessage(message);
        return true;
    }

    private Component legacyMsg(String text) {
        return LegacyComponentSerializer.legacySection().deserialize(colorize(text));
    }

    private boolean handleStatus(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(msg("only-player"));
            return true;
        }
        if (!sender.hasPermission("tgbridgelinker.use")) {
            sender.sendMessage(msg("no-permission"));
            return true;
        }
        Long tgId = tgIdByUuid.get(player.getUniqueId());
        LinkRecord rec = tgId == null ? null : linksByTgId.get(tgId);
        if (rec == null) {
            player.sendMessage(msg("status-not-linked"));
        } else {
            player.sendMessage(msg("status-linked")
                    .replace("%tg_name%", safe(rec.tgName))
                    .replace("%tg_id%", String.valueOf(rec.tgId)));
        }
        return true;
    }

    private boolean handleUnlink(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(msg("only-player"));
            return true;
        }
        if (!sender.hasPermission("tgbridgelinker.use")) {
            sender.sendMessage(msg("no-permission"));
            return true;
        }
        Long tgId = tgIdByUuid.remove(player.getUniqueId());
        if (tgId == null) {
            player.sendMessage(msg("not-linked"));
        } else {
            linksByTgId.remove(tgId);
            linksDirty = true;
            saveLinksAsync();
            player.sendMessage(msg("unlinked"));
        }
        return true;
    }

    private boolean handleAdminReload(CommandSender sender) {
        if (!sender.hasPermission("tgbridgelinker.admin")) {
            sender.sendMessage(msg("no-permission"));
            return true;
        }
        reloadConfig();
        loadLinks();
        if (telegramBotService != null) telegramBotService.menus().reload();
        sender.sendMessage(msg("reload"));
        return true;
    }

    private boolean handleAdminUnlink(CommandSender sender, String target) {
        if (!sender.hasPermission("tgbridgelinker.admin")) {
            sender.sendMessage(msg("no-permission"));
            return true;
        }
        LinkRecord rec = findRecord(target);
        if (rec == null) {
            sender.sendMessage(msg("admin-not-found").replace("%target%", target));
        } else {
            linksByTgId.remove(rec.tgId);
            tgIdByUuid.remove(rec.uuid);
            linksDirty = true;
            saveLinksAsync();
            sender.sendMessage(msg("admin-unlinked").replace("%target%", rec.lastKnownName));
        }
        return true;
    }

    private boolean handleAdminInfo(CommandSender sender, String target) {
        if (!sender.hasPermission("tgbridgelinker.admin")) {
            sender.sendMessage(msg("no-permission"));
            return true;
        }
        LinkRecord rec = findRecord(target);
        if (rec == null) {
            sender.sendMessage(msg("admin-not-found").replace("%target%", target));
        } else {
            sender.sendMessage(msg("admin-info")
                    .replace("%target%", target)
                    .replace("%tg_id%", String.valueOf(rec.tgId))
                    .replace("%tg_name%", safe(rec.tgName))
                    .replace("%uuid%", rec.uuid.toString())
                    .replace("%name%", safe(rec.lastKnownName)));
        }
        return true;
    }

    private boolean handleAdmin(CommandSender sender, String[] args) {
        if (args.length == 0) {
            return handleAdminReload(sender);
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("reload")) return handleAdminReload(sender);
        if (sub.equals("info") && args.length >= 2) return handleAdminInfo(sender, args[1]);
        if (sub.equals("unlink") && args.length >= 2) return handleAdminUnlink(sender, args[1]);
        sender.sendMessage(colorize("&#1E6E87› &#8FD3E8Использование: &#4DB8D9/tg reload&#8FD3E8, &#4DB8D9/tg info <ник|tgId>&#8FD3E8, &#4DB8D9/tg unlink <ник|tgId>"));
        return true;
    }

    private void unregisterTgHooks() {
        try {
            if (tgChatConsumer != null) {
                Class<?> eventsClass = Class.forName("dev.vanutp.tgbridge.common.TgbridgeEvents");
                Object eventsInstance = eventsClass.getField("INSTANCE").get(null);
                Object handler = eventsClass.getMethod("getTG_CHAT_MESSAGE").invoke(eventsInstance);
                for (Method m : handler.getClass().getMethods()) {
                    if (m.getName().equals("removeListener") && m.getParameterCount() == 1 && m.getParameterTypes()[0] == Consumer.class) {
                        m.invoke(handler, tgChatConsumer);
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            if (mcChatConsumer != null) {
                Class<?> eventsClass = Class.forName("dev.vanutp.tgbridge.common.TgbridgeEvents");
                Object eventsInstance = eventsClass.getField("INSTANCE").get(null);
                Object handler = eventsClass.getMethod("getMC_CHAT_MESSAGE").invoke(eventsInstance);
                for (Method m : handler.getClass().getMethods()) {
                    if (m.getName().equals("removeListener") && m.getParameterCount() == 1 && m.getParameterTypes()[0] == Consumer.class) {
                        m.invoke(handler, mcChatConsumer);
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            if (reloadConsumer != null) {
                Class<?> eventsClass = Class.forName("dev.vanutp.tgbridge.common.TgbridgeEvents");
                Object eventsInstance = eventsClass.getField("INSTANCE").get(null);
                Object handler = eventsClass.getMethod("getPOST_RELOAD").invoke(eventsInstance);
                for (Method m : handler.getClass().getMethods()) {
                    if (m.getName().equals("removeListener") && m.getParameterCount() == 1 && m.getParameterTypes()[0] == Consumer.class) {
                        m.invoke(handler, reloadConsumer);
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
        // TelegramBot has no removeListener API; guard handlers with isEnabled().
        tgChatConsumer = null;
        mcChatConsumer = null;
        reloadConsumer = null;
        tgRawMessageConsumer = null;
        eventHooked = false;
        commandHooked = false;
        reloadHooked = false;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMcChatRender(AsyncPlayerChatEvent event) {
        // Rendering/placeholder handling is done in onMcChatMessage (tgbridge MC_CHAT_MESSAGE hook)
        // to cover all configured channels/formats and avoid duplicate bot messages.
    }
    private boolean matchesAnyKeyword(String lowerMessage, java.util.List<String> keywords) {
        if (keywords == null || keywords.isEmpty()) return false;
        for (String k : keywords) {
            if (k == null || k.isBlank()) continue;
            if (lowerMessage.contains(k.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    public record ChatTarget(long chatId, Integer threadId) {}

    public java.util.List<ChatTarget> getRenderChatTargets() {
        java.util.List<ChatTarget> targets = parseChatTargets("telegram-bot.render-chat-ids");
        if (!targets.isEmpty()) return targets;
        return parseChatTargets("telegram-bot.allowed-chat-ids");
    }

    private java.util.List<Long> getRenderChatIds() {
        java.util.List<Long> out = new java.util.ArrayList<>();
        for (ChatTarget t : getRenderChatTargets()) out.add(t.chatId());
        return out;
    }

    public java.util.List<ChatTarget> parseChatTargets(String path) {
        java.util.List<ChatTarget> out = new java.util.ArrayList<>();
        java.util.List<?> raw = getConfig().getList(path);
        if (raw != null) {
            for (Object o : raw) {
                ChatTarget t = parseChatTargetObject(o);
                if (t != null) out.add(t);
            }
        }
        if (!out.isEmpty()) return out;
        // Backward compat: plain numeric list
        for (Long id : getConfig().getLongList(path)) {
            if (id != null) out.add(new ChatTarget(id, null));
        }
        return out;
    }

    private ChatTarget parseChatTargetObject(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return new ChatTarget(n.longValue(), null);
        if (o instanceof String s) return parseChatTargetString(s);
        if (o instanceof java.util.Map<?, ?> map) {
            Object chatObj = map.containsKey("chat-id") ? map.get("chat-id") : map.get("chatId");
            if (chatObj == null) chatObj = map.get("id");
            if (chatObj == null) return null;
            long chatId;
            try { chatId = Long.parseLong(String.valueOf(chatObj).trim()); } catch (Exception e) { return null; }
            Integer threadId = null;
            Object threadObj = map.containsKey("thread-id") ? map.get("thread-id") : map.get("topic-id");
            if (threadObj == null) threadObj = map.get("threadId");
            if (threadObj == null) threadObj = map.get("topicId");
            if (threadObj != null && !String.valueOf(threadObj).isBlank()) {
                try { threadId = Integer.parseInt(String.valueOf(threadObj).trim()); } catch (Exception ignored) {}
            }
            return new ChatTarget(chatId, threadId);
        }
        return parseChatTargetString(String.valueOf(o));
    }

    private ChatTarget parseChatTargetString(String s) {
        if (s == null) return null;
        String v = s.trim();
        if (v.isEmpty()) return null;
        String[] parts = v.split("[:/#]", 2);
        try {
            long chatId = Long.parseLong(parts[0].trim());
            Integer threadId = null;
            if (parts.length > 1 && !parts[1].trim().isEmpty()) threadId = Integer.parseInt(parts[1].trim());
            return new ChatTarget(chatId, threadId);
        } catch (Exception e) {
            return null;
        }
    }

    private static String safeItemName(org.bukkit.inventory.ItemStack item) {
        if (item.hasItemMeta() && item.getItemMeta().hasDisplayName()) return ChatColor.stripColor(item.getItemMeta().getDisplayName());
        String n = item.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
        if (n.isEmpty()) return "item";
        return Character.toUpperCase(n.charAt(0)) + n.substring(1);
    }

    private void startTelegramBot() {
        if (!getConfig().getBoolean("telegram-bot.enabled", true)) {
            getLogger().info("Telegram bot disabled in config.");
            return;
        }
        String token = getConfig().getString("telegram-bot.token", "");
        String username = getConfig().getString("telegram-bot.username", "");
        if (token == null || token.isBlank()) {
            // Do NOT auto-use tgbridge token: tgbridge already polls getUpdates on that bot and a second poller will conflict.
            // Set a separate bot token for interactive commands/buttons, or disable telegram-bot.enabled.
            getLogger().warning("telegram-bot.token is empty. Interactive Telegram commands/buttons are disabled (separate bot token required to avoid conflict with tgbridge polling). Link/mention forwarding still works.");
            return;
        }
        try {
            telegramBotService = new TelegramBotService(this, token.trim(), username);
            telegramBotService.start();
        } catch (Throwable t) {
            telegramBotService = null;
            getLogger().log(Level.WARNING, "Failed to start Telegram bot service: " + t.getMessage(), t);
        }
    }


    /* ------------------------- TG hook ------------------------- */

    private void hookTgBridge() {
        try {
            if (!eventHooked) {
                Class<?> eventsClass = Class.forName("dev.vanutp.tgbridge.common.TgbridgeEvents");
                Field instanceField = eventsClass.getField("INSTANCE");
                Object eventsInstance = instanceField.get(null);
                Class<?> eventPriorityClass = Class.forName("dev.vanutp.tgbridge.common.EventPriority");
                Object priority = Enum.valueOf((Class<Enum>) eventPriorityClass.asSubclass(Enum.class), "NORMAL");

                Method getTgChatMessage = eventsClass.getMethod("getTG_CHAT_MESSAGE");
                Object tgHandler = getTgChatMessage.invoke(eventsInstance);
                if (tgHandler != null) {
                    Method addListener = null;
                    for (Method m : tgHandler.getClass().getMethods()) {
                        if (m.getName().equals("addListener") && m.getParameterCount() == 2
                                && m.getParameterTypes()[0] == eventPriorityClass
                                && m.getParameterTypes()[1] == Consumer.class) {
                            addListener = m; break;
                        }
                    }
                    if (addListener != null) {
                        tgChatConsumer = this::onTgChatMessage;
                        addListener.invoke(tgHandler, priority, tgChatConsumer);
                    }
                }

                Method getMcChatMessage = eventsClass.getMethod("getMC_CHAT_MESSAGE");
                Object mcHandler = getMcChatMessage.invoke(eventsInstance);
                if (mcHandler != null) {
                    Method addListener = null;
                    for (Method m : mcHandler.getClass().getMethods()) {
                        if (m.getName().equals("addListener") && m.getParameterCount() == 2
                                && m.getParameterTypes()[0] == eventPriorityClass
                                && m.getParameterTypes()[1] == Consumer.class) {
                            addListener = m; break;
                        }
                    }
                    if (addListener != null) {
                        mcChatConsumer = this::onMcChatMessage;
                        addListener.invoke(mcHandler, priority, mcChatConsumer);
                    }
                }

                eventHooked = true;
                getLogger().info("Hooked into tgbridge TG_CHAT_MESSAGE/MC_CHAT_MESSAGE.");
            }

            if (!commandHooked) {
                hookTelegramCommandHandler();
            }

            hookReloadEvent();
        } catch (ClassNotFoundException e) {
            // tgbridge not loaded yet
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Failed to hook tgbridge: " + t.getMessage(), t);
        }
    }

    private void hookReloadEvent() {
        if (reloadHooked) return;
        try {
            Class<?> eventsClass = Class.forName("dev.vanutp.tgbridge.common.TgbridgeEvents");
            Field instanceField = eventsClass.getField("INSTANCE");
            Object eventsInstance = instanceField.get(null);
            Method getPostReload = eventsClass.getMethod("getPOST_RELOAD");
            Object handler = getPostReload.invoke(eventsInstance);
            if (handler == null) return;
            Class<?> eventPriorityClass = Class.forName("dev.vanutp.tgbridge.common.EventPriority");
            Object priority = Enum.valueOf((Class<Enum>) eventPriorityClass.asSubclass(Enum.class), "NORMAL");
            Method addListener = null;
            for (Method m : handler.getClass().getMethods()) {
                if (m.getName().equals("addListener") && m.getParameterCount() == 2
                        && m.getParameterTypes()[0] == eventPriorityClass
                        && m.getParameterTypes()[1] == Consumer.class) {
                    addListener = m;
                    break;
                }
            }
            if (addListener == null) return;
            reloadConsumer = e -> {
                if (!isEnabled()) return;
                // Do NOT reset commandHooked here: TelegramBot has no removeListener API,
                // and re-registering would create duplicate /link handlers.
                Bukkit.getScheduler().runTaskLater(this, this::hookTgBridge, 40L);
            };
            addListener.invoke(handler, priority, reloadConsumer);
            reloadHooked = true;
        } catch (Throwable t) {
            getLogger().log(Level.FINE, "Could not hook POST_RELOAD: " + t.getMessage());
        }
    }

    private void hookTelegramCommandHandler() {
        try {
            Class<?> bridgeClass = Class.forName("dev.vanutp.tgbridge.common.TelegramBridge");
            Field companionField = bridgeClass.getField("Companion");
            Object companion = companionField.get(null);
            Method getInstance = companion.getClass().getMethod("getINSTANCE");
            Object bridge = getInstance.invoke(companion);
            if (bridge == null) return;
            Method getBot = bridge.getClass().getMethod("getBot");
            Object bot = getBot.invoke(bridge);
            if (bot == null) {
                getLogger().info("tgbridge bot not ready yet; /link command hook will be retried.");
                return;
            }
            Method registerMessageHandler = null;
            for (Method m : bot.getClass().getMethods()) {
                if (m.getName().equals("registerMessageHandler") && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == Consumer.class) {
                    registerMessageHandler = m;
                    break;
                }
            }
            if (registerMessageHandler == null) {
                getLogger().warning("Could not find TelegramBot.registerMessageHandler(Consumer)");
                return;
            }
            tgRawMessageConsumer = this::onTelegramRawMessage;
            registerMessageHandler.invoke(bot, tgRawMessageConsumer);
            commandHooked = true;
            getLogger().info("Registered Telegram /link message handler.");
            installEarlyCommands(bot);
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Failed to register Telegram /link handler: " + t.getMessage(), t);
        }
    }

    private void onTgChatMessage(Object event) {
        if (!isEnabled()) return;
        try {
            Method isCancelled = event.getClass().getMethod("isCancelled");
            if ((boolean) isCancelled.invoke(event)) return;

            Method getMessage = event.getClass().getMethod("getMessage");
            Object tgMessage = getMessage.invoke(event);
            if (tgMessage == null) return;

            Method getFrom = tgMessage.getClass().getMethod("getFrom");
            Object from = getFrom.invoke(tgMessage);
            if (from == null) {
                // channel/anonymous sender - block to be safe
                cancelEvent(event);
                return;
            }

            Method getId = from.getClass().getMethod("getId");
            long tgId = (long) getId.invoke(from);

            Method getText = tgMessage.getClass().getMethod("getText");
            Object textObj = getText.invoke(tgMessage);
            String text = textObj == null ? null : String.valueOf(textObj);

            // Allow /link command messages to be consumed by our handler without forwarding
            if (text != null && text.trim().toLowerCase(Locale.ROOT).startsWith("/link")) {
                cancelEvent(event);
                return;
            }

            // /playerinfo, /inv, /ender, /item ...: не пересылаем в игру, обрабатываем сами
            if (text != null && telegramBotService != null && TelegramBotService.isCommandText(text)) {
                Object chat = tgMessage.getClass().getMethod("getChat").invoke(tgMessage);
                long chatId = (long) chat.getClass().getMethod("getId").invoke(chat);
                Object thread = tgMessage.getClass().getMethod("getMessageThreadId").invoke(tgMessage);
                int messageId = (int) tgMessage.getClass().getMethod("getMessageId").invoke(tgMessage);
                cancelEvent(event);
                telegramBotService.dispatchCommand(chatId, thread instanceof Number n ? n.intValue() : null, tgId, messageId, text.trim());
                return;
            }

            LinkRecord rec = linksByTgId.get(tgId);
            if (rec == null) {
                cancelEvent(event);
                maybeNotifyUnlinked(tgMessage, from);
                return;
            }

            // linked
            updateTgName(rec, from);

            if (!getConfig().getBoolean("forward-as-linked-mc", true)) {
                return; // let tgbridge handle as before
            }

            String effective = extractEffectiveText(tgMessage);
            String tgName = safe(rec.tgName);
            try { tgName = extractTgName(from); } catch (Throwable ignored) {}

            // Always replace sender placeholder so tgbridge formats use MC name.
            replaceSenderPlaceholder(event, rec.lastKnownName);

            String webhook = getConfig().getString("discord-webhook-url", "");
            boolean hasText = effective != null && !effective.isBlank();
            String contentText = hasText ? effective : detectMediaPlaceholder(tgMessage);

            if (contentText == null || contentText.isBlank()) {
                // unsupported payload: let tgbridge handle (will use replaced name)
                return;
            }

            if (webhook == null || webhook.isBlank()) {
                // No webhook configured: let tgbridge forward with replaced MC name.
                // (Nick will be MC name, but Discord avatar won't be MC skin.)
                return;
            }

            // Webhook configured: full control (MC broadcast + Discord webhook with skin).
            cancelEvent(event);
            String replyPrefixMc = buildReplyPrefix(tgMessage, false);
            String replyPrefixDiscord = buildReplyPrefix(tgMessage, true);
            forwardAsLinkedPlayer(rec, tgName, contentText, replyPrefixMc, replyPrefixDiscord);
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Error in TG message hook: " + t.getMessage(), t);
        }
    }

    private void onMcChatMessage(Object event) {
        if (!isEnabled()) return;
        try {
            Method getChatName = event.getClass().getMethod("getChatName");
            Object chatNameObj = getChatName.invoke(event);
            String chatName = chatNameObj == null ? null : String.valueOf(chatNameObj);

            java.util.List<String> allow = getConfig().getStringList("mc-chat-allowlist");
            if (allow != null && !allow.isEmpty()) {
                boolean ok = false;
                for (String a : allow) {
                    if (a != null && chatName != null && a.equalsIgnoreCase(chatName)) { ok = true; break; }
                }
                if (!ok) {
                    Method setCancelled = event.getClass().getMethod("setCancelled", boolean.class);
                    setCancelled.invoke(event, true);
                    return;
                }
            }

            String text = extractEventText(event);
            if (text == null) return;
            String original = text;
            if (getConfig().getBoolean("interactive.debug", false)) {
                getLogger().info("[debug] MC->TG chat=" + chatName + " text=" + text);
            }

            if (getConfig().getBoolean("interactive.mention-tagging.enabled", true) && text.contains("!@")) {
                String replaced = replaceMcMentionsForTelegram(text);
                if (replaced != null) text = replaced;
            }

            if (getConfig().getBoolean("interactive.render-placeholders.enabled", true)) {
                PlaceholderProcessResult pr = processInteractivePlaceholders(event, text);
                if (pr != null) {
                    text = pr.text();
                    if (getConfig().getBoolean("interactive.debug", false)) {
                        getLogger().info("[debug] placeholders found=" + (pr.renders() == null ? 0 : pr.renders().size()) + " newText=" + text);
                    }
                    if (pr.hasRenderRequests() && telegramBotService != null && getConfig().getBoolean("interactive.render-placeholders.render-images", true)) {
                        schedulePlaceholderRenders(pr);
                        if (getConfig().getBoolean("interactive.render-placeholders.hide-message-if-only-placeholder", true)
                                && onlyRenderTokens(text)) {
                            // в Telegram приходит только картинка, без текстового "Ник › [item]"
                            cancelEvent(event);
                            return;
                        }
                    }
                }
            }

            if (!text.equals(original)) {
                setEventText(event, text);
            }
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "MC chat filter/mention/placeholder error: " + t, t);
        }
    }

    private void onTelegramRawMessage(Object tgMessage) {
        if (!isEnabled()) return;
        try {
            Method getText = tgMessage.getClass().getMethod("getText");
            Object textObj = getText.invoke(tgMessage);
            if (textObj == null) return;
            String text = String.valueOf(textObj).trim();
            if (text.isEmpty()) return;

            String lower = text.toLowerCase(Locale.ROOT);
            String code = null;
            if (lower.startsWith("/link")) {
                String[] parts = text.split("\\s+", 2);
                if (parts.length < 2) {
                    replyToTelegram(tgMessage, "Использование: /link КОД (код можно получить в игре: /tg link)");
                    return;
                }
                code = parts[1].trim().toUpperCase(Locale.ROOT);
            } else if (isPendingCode(text)) {
                // allow plain code only as convenience (e.g. in private with bot)
                code = text.trim().toUpperCase(Locale.ROOT);
            } else {
                return;
            }

            Method getFrom = tgMessage.getClass().getMethod("getFrom");
            Object from = getFrom.invoke(tgMessage);
            if (from == null) return;
            Method getId = from.getClass().getMethod("getId");
            long tgId = (long) getId.invoke(from);
            String tgName = extractTgName(from);

            LinkRecord existing = linksByTgId.get(tgId);
            if (existing != null) {
                replyToTelegram(tgMessage, formatTg("tg-link-already")
                        .replace("%mc_name%", existing.lastKnownName));
                return;
            }

            cleanupExpiredCodes();
            PendingLink pending = pendingByCode.remove(code);
            if (pending == null || pending.expiresAtEpochSeconds < Instant.now().getEpochSecond()) {
                replyToTelegram(tgMessage, formatTg("tg-link-invalid"));
                return;
            }

            // Ensure MC player is not already linked to another TG
            Long oldTg = tgIdByUuid.get(pending.uuid);
            if (oldTg != null) {
                linksByTgId.remove(oldTg);
            }

            LinkRecord rec = new LinkRecord(tgId, tgName, pending.uuid, pending.playerName, Instant.now().getEpochSecond());
            linksByTgId.put(tgId, rec);
            tgIdByUuid.put(pending.uuid, tgId);
            linksDirty = true;
            saveLinksAsync();

            replyToTelegram(tgMessage, formatTg("tg-link-success").replace("%mc_name%", pending.playerName));

            final String tgNameFinal = tgName;
            Bukkit.getScheduler().runTask(this, () -> {
                Player online = Bukkit.getPlayer(pending.uuid);
                if (online != null && online.isOnline()) {
                    online.sendMessage(colorize("&#1E6E87› &#8FD3E8Telegram привязан: &#4DB8D9" + tgNameFinal + " &#1E6E87(id " + tgId + ")"));
                }
            });
            getLogger().info("Linked TG " + tgId + " (" + tgName + ") to MC " + pending.playerName + " (" + pending.uuid + ")");
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Error handling Telegram /link message: " + t.getMessage(), t);
        }
    }

    private String extractEffectiveText(Object tgMessage) {
        try {
            Method getEffectiveText = tgMessage.getClass().getMethod("getEffectiveText");
            Object v = getEffectiveText.invoke(tgMessage);
            if (v != null && !String.valueOf(v).isBlank()) return String.valueOf(v);
        } catch (Throwable ignored) {}
        try {
            Method getText = tgMessage.getClass().getMethod("getText");
            Object v = getText.invoke(tgMessage);
            if (v != null) return String.valueOf(v);
        } catch (Throwable ignored) {}
        try {
            Method getCaption = tgMessage.getClass().getMethod("getCaption");
            Object v = getCaption.invoke(tgMessage);
            if (v != null && !String.valueOf(v).isBlank()) return String.valueOf(v);
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * В tgbridge TgbridgeMcChatMessageEvent.message - это adventure Component, а не String.
     * Раньше здесь был String.valueOf(component) (получался "TextComponentImpl{...}"), а setMessage(String)
     * не существует, поэтому замены молча не применялись.
     */
    private String extractEventText(Object event) {
        try {
            Method getMessage = event.getClass().getMethod("getMessage");
            Object v = getMessage.invoke(event);
            if (v == null) return null;
            if (v instanceof CharSequence) return v.toString();
            Class<?> type = getMessage.getReturnType();
            Class<?> serializer = Class.forName(type.getPackageName() + ".serializer.plain.PlainTextComponentSerializer",
                    true, type.getClassLoader());
            Object plain = serializer.getMethod("plainText").invoke(null);
            for (Method m : serializer.getMethods()) {
                if (m.getName().equals("serialize") && m.getParameterCount() == 1 && m.getParameterTypes()[0] == type) {
                    return (String) m.invoke(plain, v);
                }
            }
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Не удалось прочитать текст сообщения tgbridge: " + t);
        }
        return null;
    }

    private void setEventText(Object event, String text) {
        try {
            Method getMessage = event.getClass().getMethod("getMessage");
            Class<?> type = getMessage.getReturnType();
            Object value = type == String.class ? text : type.getMethod("text", String.class).invoke(null, text);
            event.getClass().getMethod("setMessage", type).invoke(event, value);
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Не удалось записать текст сообщения tgbridge: " + t);
        }
    }

    /** true, если после удаления [item]/[inv]/[ender] в тексте не осталось букв и цифр. */
    private static boolean onlyRenderTokens(String text) {
        if (text == null) return false;
        String rest = text.replaceAll("(?i)\\[(item|inv|ender)]", "");
        return !rest.codePoints().anyMatch(Character::isLetterOrDigit);
    }

    private record RenderRequest(String type, String playerName, UUID playerUuid) {}
    private record PlaceholderProcessResult(String text, java.util.List<RenderRequest> renders) {
        boolean hasRenderRequests() { return renders != null && !renders.isEmpty(); }
    }

    private PlaceholderProcessResult processInteractivePlaceholders(Object event, String text) {
        if (text == null || text.isBlank()) return new PlaceholderProcessResult(text, java.util.Collections.emptyList());
        String out = text;
        java.util.List<RenderRequest> renders = new java.util.ArrayList<>();
        UUID senderUuid = extractEventSenderUuid(event);
        String senderName = extractEventSenderName(event);
        Player sender = senderUuid != null ? Bukkit.getPlayer(senderUuid) : (senderName != null ? Bukkit.getPlayerExact(senderName) : null);
        if (senderName == null && sender != null) senderName = sender.getName();

        boolean useIc = getConfig().getBoolean("interactive.render-placeholders.use-interactivechat-placeholders", true);
        boolean replacedAny = false;

        if (useIc) {
            try {
                Class<?> icClass = Class.forName("com.loohp.interactivechat.InteractiveChat");
                Object itemPh = icClass.getField("itemPlaceholder").get(null);
                Object invPh = icClass.getField("invPlaceholder").get(null);
                Object enderPh = icClass.getField("enderPlaceholder").get(null);

                java.util.regex.Pattern itemPat = extractPlaceholderPattern(itemPh);
                java.util.regex.Pattern invPat = extractPlaceholderPattern(invPh);
                java.util.regex.Pattern enderPat = extractPlaceholderPattern(enderPh);

                // Рендерится только то, что в сообщении встретилось первым ([inv] [ender] -> только инвентарь).
                // Остальные слова остаются в тексте как есть.
                boolean replaceInText = getConfig().getBoolean("interactive.render-placeholders.replace-in-text", true);
                String[] types = {"item", "inv", "ender"};
                java.util.regex.Pattern[] pats = {itemPat, invPat, enderPat};
                int firstPos = Integer.MAX_VALUE;
                String firstType = null;
                for (int i = 0; i < 3; i++) {
                    if (pats[i] == null) continue;
                    java.util.regex.Matcher fm = pats[i].matcher(out);
                    if (fm.find() && fm.start() < firstPos) {
                        firstPos = fm.start();
                        firstType = types[i];
                    }
                }
                for (int i = 0; i < 3; i++) {
                    if (pats[i] == null || !pats[i].matcher(out).find()) continue;
                    if (types[i].equals(firstType)) {
                        renders.add(new RenderRequest(types[i], senderName, sender != null ? sender.getUniqueId() : senderUuid));
                    }
                    if (replaceInText) out = pats[i].matcher(out).replaceAll(java.util.regex.Matcher.quoteReplacement("[" + types[i] + "]"));
                    replacedAny = true;
                }

                Object mapObj = icClass.getField("placeholderList").get(null);
                if (mapObj instanceof java.util.Map<?, ?> map) {
                    for (Object v : map.values()) {
                        if (v == null || v == itemPh || v == invPh || v == enderPh) continue;
                        java.util.regex.Pattern p = extractPlaceholderPattern(v);
                        if (p == null) continue;
                        java.util.regex.Matcher m = p.matcher(out);
                        if (!m.find()) continue;
                        if (getConfig().getBoolean("interactive.render-placeholders.replace-in-text", true)) {
                            final Player papiPlayer = sender;
                            out = p.matcher(out).replaceAll(mr -> java.util.regex.Matcher.quoteReplacement(
                                    resolveCustomReplacement(v, mr, papiPlayer)));
                        }
                        replacedAny = true;
                    }
                }
            } catch (Throwable t) {
                getLogger().log(Level.WARNING, "InteractiveChat placeholders unavailable, using config keywords: " + t);
            }
        }

        if (!replacedAny) {
            boolean replaceText = getConfig().getBoolean("interactive.render-placeholders.replace-in-text", true);
            if (matchesAnyKeyword(out.toLowerCase(Locale.ROOT), getConfig().getStringList("interactive.render-placeholders.item-keywords"))) {
                renders.add(new RenderRequest("item", senderName, sender != null ? sender.getUniqueId() : senderUuid));
                if (replaceText) out = replaceKeywords(out, getConfig().getStringList("interactive.render-placeholders.item-keywords"), "[item]");
            } else if (matchesAnyKeyword(out.toLowerCase(Locale.ROOT), getConfig().getStringList("interactive.render-placeholders.inv-keywords"))) {
                renders.add(new RenderRequest("inv", senderName, sender != null ? sender.getUniqueId() : senderUuid));
                if (replaceText) out = replaceKeywords(out, getConfig().getStringList("interactive.render-placeholders.inv-keywords"), "[inv]");
            } else if (matchesAnyKeyword(out.toLowerCase(Locale.ROOT), getConfig().getStringList("interactive.render-placeholders.ender-keywords"))) {
                renders.add(new RenderRequest("ender", senderName, sender != null ? sender.getUniqueId() : senderUuid));
                if (replaceText) out = replaceKeywords(out, getConfig().getStringList("interactive.render-placeholders.ender-keywords"), "[ender]");
            }
        }

        if (!getConfig().getBoolean("interactive.render-placeholders.replace-in-text", true)) {
            return new PlaceholderProcessResult(text, renders);
        }
        return new PlaceholderProcessResult(out, renders);
    }

    private java.util.regex.Pattern extractPlaceholderPattern(Object placeholder) {
        if (placeholder == null) return null;
        try {
            Method m = placeholder.getClass().getMethod("getKeyword");
            Object r = m.invoke(placeholder);
            if (r instanceof java.util.regex.Pattern p) return p;
        } catch (Throwable ignored) {}
        try {
            Method m = placeholder.getClass().getMethod("getRawKeyword");
            Object r = m.invoke(placeholder);
            if (r instanceof java.util.regex.Pattern p) return p;
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Текст замены кастомного плейсхолдера InteractiveChat. В новых версиях IC getReplaceText() возвращает adventure
     * Component, а не строку (раньше это превращалось в "TextComponentImpl{...}"). Подставляем $1, $2..., PlaceholderAPI
     * и убираем цветовые коды, так как в Telegram цветного текста нет.
     */
    private String resolveCustomReplacement(Object placeholder, java.util.regex.MatchResult mr, Player sender) {
        String template = null;
        try {
            Object repl = placeholder.getClass().getMethod("getReplace").invoke(placeholder);
            if (repl != null && Boolean.TRUE.equals(repl.getClass().getMethod("isEnabled").invoke(repl))) {
                template = componentOrString(repl.getClass().getMethod("getReplaceText").invoke(repl));
            }
        } catch (Throwable ignored) {
        }
        if (template == null || template.isBlank()) {
            try {
                Object name = placeholder.getClass().getMethod("getName").invoke(placeholder);
                if (name != null && !String.valueOf(name).isBlank()) template = String.valueOf(name);
            } catch (Throwable ignored) {
            }
        }
        if (template == null || template.isBlank()) return mr.group();
        for (int i = mr.groupCount(); i >= 1; i--) template = template.replace("$" + i, mr.group(i) == null ? "" : mr.group(i));
        if (sender != null && template.indexOf('%') >= 0 && Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            try {
                Class<?> api = Class.forName("me.clip.placeholderapi.PlaceholderAPI", true,
                        Bukkit.getPluginManager().getPlugin("PlaceholderAPI").getClass().getClassLoader());
                template = (String) api.getMethod("setPlaceholders", org.bukkit.OfflinePlayer.class, String.class).invoke(null, sender, template);
            } catch (Throwable ignored) {
            }
        }
        return template.replaceAll("(?i)[&§]x([&§][0-9a-f]){6}", "")
                .replaceAll("&#[0-9a-fA-F]{6}", "")
                .replaceAll("(?i)[&§][0-9a-fk-or]", "");
    }

    /** CharSequence -> строка, adventure Component -> простой текст (без стилей). */
    private static String componentOrString(Object value) {
        if (value == null) return null;
        if (value instanceof CharSequence) return value.toString();
        try {
            Class<?> component = Class.forName("net.kyori.adventure.text.Component", true, value.getClass().getClassLoader());
            if (component.isInstance(value)) {
                Class<?> serializer = Class.forName("net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer",
                        true, component.getClassLoader());
                Object plain = serializer.getMethod("plainText").invoke(null);
                for (Method m : serializer.getMethods()) {
                    if (m.getName().equals("serialize") && m.getParameterCount() == 1 && m.getParameterTypes()[0] == component) {
                        return (String) m.invoke(plain, value);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return String.valueOf(value);
    }

    @SuppressWarnings("unused")
    private String extractCustomPlaceholderReplacement(Object placeholder, String matched) {
        try {
            Method getReplace = placeholder.getClass().getMethod("getReplace");
            Object repl = getReplace.invoke(placeholder);
            if (repl != null) {
                Method isEnabled = repl.getClass().getMethod("isEnabled");
                Object en = isEnabled.invoke(repl);
                if (en instanceof Boolean b && b) {
                    Method getReplaceText = repl.getClass().getMethod("getReplaceText");
                    Object txt = getReplaceText.invoke(repl);
                    if (txt != null) {
                        String s = String.valueOf(txt);
                        if (!s.isBlank()) return s.replace("%s", matched);
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            Method getName = placeholder.getClass().getMethod("getName");
            Object name = getName.invoke(placeholder);
            if (name != null && !String.valueOf(name).isBlank()) return "[" + name + "]";
        } catch (Throwable ignored) {}
        return matched;
    }

    /** Картинка карты вместо иконки: включено в конфиге и есть право. Только для [item] из игрового чата. */
    private boolean mapPreviewAllowed(Player player) {
        if (!getConfig().getBoolean("interactive.map-preview.enabled", false)) return false;
        String perm = getConfig().getString("interactive.map-preview.permission", "tgbridgelinker.render.maps");
        return perm == null || perm.isBlank() || player.hasPermission(perm);
    }

    /** Подпись к картинке. kind: item | inv | ender | command-item | command-inv | command-ender. HTML уже экранирован. */
    public String captionFor(String kind, Player player, org.bukkit.inventory.ItemStack item) {
        String def = switch (kind) {
            case "item" -> "%player% показывает %item%";
            case "inv" -> "%player% показывает свой инвентарь\nУровень чар: %level%";
            case "ender" -> "%player% показывает свой эндер сундук";
            case "command-item" -> "%player%: %item%";
            case "command-inv" -> "Инвентарь %player%\nУровень чар: %level%";
            default -> "Эндер сундук %player%";
        };
        String template = getConfig().getString("interactive.captions." + kind, def);
        String itemName = item == null || interactiveRenderService == null ? "" : interactiveRenderService.itemName(player, item);
        return TelegramBotService.escapeHtml(template.replace("\\n", "\n")
                .replace("%player%", player.getName())
                .replace("%item%", itemName)
                .replace("%level%", String.valueOf(player.getLevel())));
    }

    private void schedulePlaceholderRenders(PlaceholderProcessResult pr) {
        if (telegramBotService == null || pr == null || !pr.hasRenderRequests()) return;
        java.util.List<ChatTarget> chats = getRenderChatTargets();
        if (chats.isEmpty()) {
            getLogger().warning("Interactive placeholder detected, but telegram-bot.render-chat-ids/allowed-chat-ids is empty; cannot send render.");
            return;
        }
        for (RenderRequest req : pr.renders()) {
            Bukkit.getScheduler().runTask(this, () -> {
                try {
                    Player player = req.playerUuid() != null ? Bukkit.getPlayer(req.playerUuid()) : null;
                    if (player == null && req.playerName() != null) player = Bukkit.getPlayerExact(req.playerName());
                    if (player == null) {
                        getLogger().warning("Cannot render " + req.type() + " placeholder: sender player not resolved (name=" + req.playerName() + ", uuid=" + req.playerUuid() + ")");
                        return;
                    }
                    if (interactiveRenderService == null) {
                        getLogger().warning("Cannot render " + req.type() + " placeholder: InteractiveRenderService is not initialized.");
                        return;
                    }
                    if (req.type().equals("inv") || req.type().equals("ender")) {
                        boolean ender = req.type().equals("ender");
                        for (ChatTarget chat : chats) {
                            telegramBotService.getViews().openInventory(chat.chatId(), chat.threadId(), player, ender,
                                    captionFor(ender ? "ender" : "inv", player, null));
                        }
                        return;
                    }
                    byte[] png;
                    String caption;
                    switch (req.type()) {
                        case "item" -> {
                            org.bukkit.inventory.ItemStack hand = player.getInventory().getItemInMainHand();
                            if (hand == null || hand.getType().isAir()) {
                                getLogger().warning("Cannot render [item]: player hand is empty (" + player.getName() + ")");
                                return;
                            }
                            png = interactiveRenderService.renderItem(player, hand, mapPreviewAllowed(player));
                            caption = captionFor("item", player, hand);
                        }
                        default -> { return; }
                    }
                    if (png == null) {
                        getLogger().warning("Render returned null for " + req.type() + " (InteractiveChatDiscordSrvAddon renderer unavailable or failed). Sending text fallback.");
                        for (ChatTarget chat : chats) {
                            telegramBotService.sendAutoDelete(chat.chatId(), chat.threadId(), caption + "\n<i>(Image render unavailable)</i>");
                        }
                        return;
                    }
                    for (ChatTarget chat : chats) {
                        telegramBotService.sendPhotoAutoDelete(chat.chatId(), chat.threadId(), png, caption, null);
                    }
                } catch (Throwable t) {
                    getLogger().log(Level.WARNING, "Render dispatch failed: " + t.getMessage(), t);
                }
            });
        }
    }

    private String replaceKeywords(String text, java.util.List<String> keywords, String replacement) {
        if (text == null || keywords == null || keywords.isEmpty()) return text;
        String out = text;
        for (String k : keywords) {
            if (k == null || k.isBlank()) continue;
            out = out.replace(k, replacement);
            out = out.replace(k.toLowerCase(Locale.ROOT), replacement);
            out = out.replace(k.toUpperCase(Locale.ROOT), replacement);
        }
        return out;
    }

    private UUID extractEventSenderUuid(Object event) {
        for (String mName : new String[]{"getSenderUuid", "getUuid", "getPlayerUuid"}) {
            try {
                Method m = event.getClass().getMethod(mName);
                Object v = m.invoke(event);
                if (v instanceof UUID u) return u;
                if (v instanceof String s) return UUID.fromString(s);
            } catch (Throwable ignored) {}
        }
        try {
            Method getSender = event.getClass().getMethod("getSender");
            Object sender = getSender.invoke(event);
            if (sender != null) {
                for (String mName : new String[]{"getUniqueId", "getUuid", "uuid"}) {
                    try {
                        Method m = sender.getClass().getMethod(mName);
                        Object v = m.invoke(sender);
                        if (v instanceof UUID u) return u;
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private String extractEventSenderName(Object event) {
        for (String mName : new String[]{"getSenderName", "getUsername", "getPlayerName", "getName"}) {
            try {
                Method m = event.getClass().getMethod(mName);
                Object v = m.invoke(event);
                if (v instanceof String s && !s.isBlank()) return s;
            } catch (Throwable ignored) {}
        }
        try {
            Method getSender = event.getClass().getMethod("getSender");
            Object sender = getSender.invoke(event);
            if (sender != null) {
                for (String mName : new String[]{"getName", "getDisplayName", "getUsername"}) {
                    try {
                        Method m = sender.getClass().getMethod(mName);
                        Object v = m.invoke(sender);
                        if (v instanceof String s && !s.isBlank()) return s;
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }
    private String replaceMcMentionsForTelegram(String text) {
        if (text == null || text.isEmpty()) return text;
        // replace !@Name tokens
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("!@([A-Za-z0-9_]{3,16})");
        java.util.regex.Matcher m = p.matcher(text);
        StringBuffer sb = new StringBuffer();
        boolean changed = false;
        while (m.find()) {
            String mcName = m.group(1);
            LinkRecord rec = findRecord(mcName);
            String repl;
            if (rec != null && rec.tgName() != null && rec.tgName().startsWith("@")) {
                repl = rec.tgName();
                changed = true;
            } else {
                // keep plain name but strip !@
                repl = getConfig().getBoolean("interactive.mention-tagging.fallback-to-name", true) ? mcName : m.group(0);
                if (!repl.equals(m.group(0))) changed = true;
            }
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        return changed ? sb.toString() : text;
    }

    private String detectMediaPlaceholder(Object tgMessage) {
        try {
            if (invokeNoArg(tgMessage, "getPhoto") != null) return "[Фото]";
            if (invokeNoArg(tgMessage, "getVideo") != null) return "[Видео]";
            if (invokeNoArg(tgMessage, "getVideoNote") != null) return "[Кружок]";
            if (invokeNoArg(tgMessage, "getVoice") != null) return "[Голосовое]";
            if (invokeNoArg(tgMessage, "getAudio") != null) return "[Аудио]";
            if (invokeNoArg(tgMessage, "getDocument") != null) return "[Файл]";
            if (invokeNoArg(tgMessage, "getSticker") != null) return "[Стикер]";
            if (invokeNoArg(tgMessage, "getAnimation") != null) return "[GIF]";
            Object poll = invokeNoArg(tgMessage, "getPoll");
            if (poll != null) {
                try {
                    Object q = poll.getClass().getMethod("getQuestion").invoke(poll);
                    if (q != null && !String.valueOf(q).isBlank()) return "[Опрос: " + q + "]";
                } catch (Throwable ignored) {}
                return "[Опрос]";
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Object invokeNoArg(Object obj, String method) {
        try {
            Method m = obj.getClass().getMethod(method);
            Object v = m.invoke(obj);
            if (v instanceof java.util.Collection<?> c && c.isEmpty()) return null;
            return v;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void forwardAsLinkedPlayer(LinkRecord rec, String tgName, String text, String replyPrefixMc, String replyPrefixDiscord) {
        final String tgNameFinal = safe(tgName);
        final String mcName = safe(rec.lastKnownName);
        final String uuid = rec.uuid.toString();

        String mcText = (replyPrefixMc == null || replyPrefixMc.isBlank()) ? text : (replyPrefixMc + " " + text);
        String dcText = (replyPrefixDiscord == null || replyPrefixDiscord.isBlank()) ? text : (replyPrefixDiscord + "\n" + text);

        String mcFormat = getConfig().getString("minecraft-format", "&#4DB8D9%mc_name% &#1E6E87› &#8FD3E8%text%");
        String mcMsg = colorize(mcFormat
                .replace("%mc_name%", mcName)
                .replace("%text%", mcText)
                .replace("%tg_name%", tgNameFinal)
                .replace("%tg_id%", String.valueOf(rec.tgId)));

        Bukkit.getScheduler().runTask(this, () -> {
            Bukkit.broadcastMessage(mcMsg);
            // Refresh stored MC name if the player is online under a new name.
            try {
                Player online = Bukkit.getPlayer(rec.uuid());
                if (online != null && online.getName() != null && !online.getName().isBlank()
                        && !online.getName().equals(rec.lastKnownName())) {
                    LinkRecord updated = new LinkRecord(rec.tgId(), rec.tgName(), rec.uuid(), online.getName(), rec.linkedAt());
                    linksByTgId.put(rec.tgId(), updated);
                    tgIdByUuid.put(rec.uuid(), rec.tgId());
                    saveLinksAsync();
                }
            } catch (Throwable ignored) {}
        });

        String webhook = getConfig().getString("discord-webhook-url", "");
        if (webhook != null && !webhook.isBlank()) {
            String avatarTemplate = getConfig().getString("discord-avatar-url", "https://mc-heads.net/avatar/%uuid%/128.png");
            String content = getConfig().getString("discord-message-format", "%text%\n-# из Telegram")
                    .replace("%mc_name%", mcName)
                    .replace("%text%", dcText)
                    .replace("%tg_name%", tgNameFinal)
                    .replace("%tg_id%", String.valueOf(rec.tgId));
            final String w = webhook.trim();
            final String nameForAvatar = mcName;
            final String uuidForAvatar = uuid;
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                String avatar = resolveAvatarUrl(rec.uuid(), nameForAvatar, avatarTemplate, uuidForAvatar);
                sendDiscordWebhook(w, nameForAvatar, avatar, content);
            });
        }
    }

    private String buildReplyPrefix(Object tgMessage, boolean forDiscord) {
        try {
            Method getReply = tgMessage.getClass().getMethod("getReplyToMessage");
            Object reply = getReply.invoke(tgMessage);
            if (reply == null || reply == tgMessage) return null;

            // Guard against non-reply messages where API may return an empty/placeholder object
            try {
                Method getMessageId = reply.getClass().getMethod("getMessageId");
                Object ridObj = getMessageId.invoke(reply);
                Method getMessageId2 = tgMessage.getClass().getMethod("getMessageId");
                Object midObj = getMessageId2.invoke(tgMessage);
                int rid = (ridObj instanceof Number) ? ((Number) ridObj).intValue() : -1;
                int mid = (midObj instanceof Number) ? ((Number) midObj).intValue() : -2;
                // Real reply must point to a different, valid message id.
                if (rid <= 0 || rid == mid) {
                    return null;
                }
                // In forum topics, normal messages may reference the topic root message as reply.
                try {
                    Method getThreadId = tgMessage.getClass().getMethod("getMessageThreadId");
                    Object tidObj = getThreadId.invoke(tgMessage);
                    if (tidObj instanceof Number && ((Number) tidObj).intValue() == rid) {
                        return null;
                    }
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {
                // If we can't confirm it's a real reply, don't show a fake prefix.
                return null;
            }

            Method getSenderName = reply.getClass().getMethod("getSenderName");
            String sender = String.valueOf(getSenderName.invoke(reply));
            if (sender == null || sender.isBlank() || "null".equals(sender)) sender = "сообщение";
            sender = sender.replace("\n", " ").trim();

            // If replying to a bridged bot message (e.g. "Player › text"), show the original player name.
            String replyText = extractEffectiveText(reply);
            if (replyText != null) {
                String rt = replyText.replace("\n", " ").trim();
                int sep = rt.indexOf(" › ");
                if (sep > 0 && sep <= 48) {
                    String maybeName = rt.substring(0, sep).trim();
                    // avoid false positives on long/freeform text
                    if (!maybeName.isEmpty() && !maybeName.contains("  ")) {
                        sender = maybeName;
                    }
                }
            }

            if (forDiscord) {
                return "> â†© **" + sender + "**";
            }
            return "&#1E6E87â†© &#4DB8D9" + sender + "&#1E6E87: &#8FD3E8";
        } catch (Throwable ignored) {}
        return null;
    }

    private void replaceSenderPlaceholder(Object event, String mcName) {
        try {
            Method getPlaceholders = event.getClass().getMethod("getPlaceholders");
            Object placeholders = getPlaceholders.invoke(event);
            if (placeholders == null) return;

            Object updated = placeholders;
            // tgbridge Placeholders is immutable-style: addPlain(key,val) returns new Placeholders
            try {
                Method addPlain = placeholders.getClass().getMethod("addPlain", String.class, String.class);
                updated = addPlain.invoke(updated, "sender", mcName);
                // also override username if present in plain map semantics
                updated = addPlain.invoke(updated, "username", mcName);
            } catch (NoSuchMethodException e) {
                // fallback: mutate plain map if exposed
                try {
                    Method getPlain = placeholders.getClass().getMethod("getPlain");
                    Object plain = getPlain.invoke(placeholders);
                    if (plain instanceof java.util.Map) {
                        ((java.util.Map<String, String>) plain).put("sender", mcName);
                        ((java.util.Map<String, String>) plain).put("username", mcName);
                    }
                } catch (Throwable ignored) {}
            }

            Method setPlaceholders = event.getClass().getMethod("setPlaceholders", placeholders.getClass());
            setPlaceholders.invoke(event, updated);
        } catch (Throwable t) {
            getLogger().warning("Could not replace sender placeholder: " + t.getMessage());
        }
    }

    private String resolveAvatarUrl(UUID uuid, String name, String configuredTemplate, String uuidString) {
        String textureHash = null;

        try {
            Player online = Bukkit.getPlayer(uuid);
            if (online != null) {
                for (com.destroystokyo.paper.profile.ProfileProperty prop : online.getPlayerProfile().getProperties()) {
                    if ("textures".equals(prop.getName())) {
                        textureHash = SkinsRestorerBridge.extractHash(prop.getValue());
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        if (textureHash == null && Bukkit.getPluginManager().isPluginEnabled("SkinsRestorer")) {
            textureHash = SkinsRestorerBridge.getTextureHash(uuid, name);
        }

        if (textureHash != null && !textureHash.isBlank()) {
            return "https://mc-heads.net/avatar/" + textureHash;
        }

        String template = (configuredTemplate == null || configuredTemplate.isBlank())
                ? "https://mc-heads.net/avatar/%uuid%/128.png"
                : configuredTemplate;
        return template
                .replace("%uuid%", uuidString == null ? "" : uuidString)
                .replace("%name%", name == null ? "" : name);
    }

    private void sendDiscordWebhook(String webhookUrl, String username, String avatarUrl, String content) {
        try {
            if (content != null && content.length() > 1950) {
                content = content.substring(0, 1947) + "...";
            }
            String payload = "{\"username\":" + jsonString(username)
                    + ",\"avatar_url\":" + jsonString(avatarUrl)
                    + ",\"content\":" + jsonString(content)
                    + ",\"allowed_mentions\":{\"parse\":[]}}";
            java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(webhookUrl))
                    .header("Content-Type", "application/json")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            java.net.http.HttpResponse<String> resp = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 300) {
                getLogger().warning("Discord webhook failed: " + resp.statusCode() + " " + resp.body());
            }
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Discord webhook error: " + t.getMessage());
        }
    }

    private static String jsonString(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
                }
            }
        }
        sb.append("\"");
        return sb.toString();
    }

    /**
     * Команда /list зашита в tgbridge и срабатывает раньше всех обработчиков плагинов, поэтому её меню
     * нельзя поймать обычным событием. Добавляем свой обработчик в начало списка команд tgbridge.
     */
    @SuppressWarnings("unchecked")
    private void installEarlyCommands(Object bot) {
        try {
            Field f = bot.getClass().getDeclaredField("commandHandlers");
            f.setAccessible(true);
            java.util.List<Object> list = (java.util.List<Object>) f.get(bot);
            Class<?> fn2 = Class.forName("kotlin.jvm.functions.Function2", true, bot.getClass().getClassLoader());
            Object handler = java.lang.reflect.Proxy.newProxyInstance(fn2.getClassLoader(), new Class<?>[]{fn2}, (proxy, method, args) -> {
                if (!method.getName().equals("invoke") || args == null || args.length < 1) {
                    return switch (method.getName()) {
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> "ListMenuHandler";
                    };
                }
                try {
                    return handleEarlyListCommand(args[0]);
                } catch (Throwable t) {
                    getLogger().log(Level.WARNING, "/list handler: " + t);
                    return Boolean.FALSE;
                }
            });
            list.add(0, handler);
            getLogger().info("Registered /list menu handler (overrides tgbridge /list).");
        } catch (Throwable t) {
            getLogger().warning("Could not override tgbridge /list (" + t + "). Use /playerlist instead.");
        }
    }

    private Boolean handleEarlyListCommand(Object tgMessage) throws Exception {
        if (telegramBotService == null || tgMessage == null) return Boolean.FALSE;
        Object tgText = tgMessage.getClass().getMethod("getTgText").invoke(tgMessage);
        if (tgText == null) return Boolean.FALSE;
        String text = String.valueOf(tgText.getClass().getMethod("getText").invoke(tgText)).trim();
        if (!text.matches("(?i)^/list(@\\w+)?(\\s.*)?$")) return Boolean.FALSE;
        Object chat = tgMessage.getClass().getMethod("getChat").invoke(tgMessage);
        Object from = tgMessage.getClass().getMethod("getFrom").invoke(tgMessage);
        if (chat == null || from == null) return Boolean.FALSE;
        long chatId = (long) chat.getClass().getMethod("getId").invoke(chat);
        long fromId = (long) from.getClass().getMethod("getId").invoke(from);
        Object thread = tgMessage.getClass().getMethod("getMessageThreadId").invoke(tgMessage);
        int messageId = (int) tgMessage.getClass().getMethod("getMessageId").invoke(tgMessage);
        telegramBotService.dispatchCommand(chatId, thread instanceof Number n ? n.intValue() : null, fromId, messageId, text);
        return Boolean.TRUE;
    }

    private void cancelEvent(Object event) {
        try {
            Method setCancelled = event.getClass().getMethod("setCancelled", boolean.class);
            setCancelled.invoke(event, true);
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Failed to cancel TG event: " + t.getMessage());
        }
    }

    private void maybeNotifyUnlinked(Object tgMessage, Object from) {
        if (!getConfig().getBoolean("notify-unlinked", true)) return;
        try {
            Method getId = from.getClass().getMethod("getId");
            long tgId = (long) getId.invoke(from);
            long now = System.currentTimeMillis();
            long cooldownMs = getConfig().getLong("notify-cooldown-seconds", 60) * 1000L;
            Long last = lastUnlinkedNoticeAt.get(tgId);
            if (last != null && (now - last) < cooldownMs) return;
            lastUnlinkedNoticeAt.put(tgId, now);
            replyToTelegram(tgMessage, formatTg("tg-not-linked"));
        } catch (Throwable t) {
            // ignore
        }
    }

    private void replyToTelegram(Object tgMessage, String text) {
        try {
            Method getChat = tgMessage.getClass().getMethod("getChat");
            Object chat = getChat.invoke(tgMessage);
            if (chat == null) return;
            Method getChatId = chat.getClass().getMethod("getId");
            long chatId = (long) getChatId.invoke(chat);

            Method getMessageId = tgMessage.getClass().getMethod("getMessageId");
            int messageId = (int) getMessageId.invoke(tgMessage);

            Class<?> bridgeClass = Class.forName("dev.vanutp.tgbridge.common.TelegramBridge");
            Field companionField = bridgeClass.getField("Companion");
            Object companion = companionField.get(null);
            Method getInstance = companion.getClass().getMethod("getINSTANCE");
            Object bridge = getInstance.invoke(companion);
            if (bridge == null) return;
            Method getBot = bridge.getClass().getMethod("getBot");
            Object bot = getBot.invoke(bridge);
            if (bot == null) return;

            // sendMessageAsync(chatId, text, entities, replyToMessageId, threadId, disableNotification)
            Method send = null;
            for (Method m : bot.getClass().getMethods()) {
                if (m.getName().equals("sendMessageAsync") && m.getParameterCount() == 6) {
                    send = m;
                    break;
                }
            }
            if (send == null) return;
            send.invoke(bot, chatId, text, null, Integer.valueOf(messageId), null, Boolean.FALSE);
        } catch (Throwable t) {
            getLogger().log(Level.FINE, "Could not reply in Telegram: " + t.getMessage());
        }
    }

    private void updateTgName(LinkRecord rec, Object from) {
        try {
            String name = extractTgName(from);
            if (name != null && !name.isBlank() && !name.equals(rec.tgName)) {
                LinkRecord updated = new LinkRecord(rec.tgId, name, rec.uuid, rec.lastKnownName, rec.linkedAt);
                linksByTgId.put(rec.tgId, updated);
                saveLinksAsync();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String extractTgName(Object from) throws Exception {
        Method getUsername = from.getClass().getMethod("getUsername");
        Object username = getUsername.invoke(from);
        if (username != null && !String.valueOf(username).isBlank()) {
            return "@" + username;
        }
        Method getFullName = from.getClass().getMethod("getFullName");
        Object fullName = getFullName.invoke(from);
        if (fullName != null && !String.valueOf(fullName).isBlank()) {
            return String.valueOf(fullName);
        }
        return "unknown";
    }

    /* ------------------------- Storage ------------------------- */

    private void loadLinks() {
        linksFile = new File(getDataFolder(), "links.yml");
        if (!getDataFolder().exists()) getDataFolder().mkdirs();

        Map<Long, LinkRecord> loadedByTg = new ConcurrentHashMap<>();
        Map<UUID, Long> loadedByUuid = new ConcurrentHashMap<>();

        if (!linksFile.exists()) {
            linksByTgId.clear();
            tgIdByUuid.clear();
            linksConfig = new YamlConfiguration();
            linksLoaded = true;
            linksDirty = false;
            getLogger().info("links.yml not found, starting with 0 links (file will be created on first change).");
            return;
        }

        YamlConfiguration loaded = YamlConfiguration.loadConfiguration(linksFile);
        if (loaded.getConfigurationSection("links") != null) {
            for (String key : loaded.getConfigurationSection("links").getKeys(false)) {
                try {
                    long tgId = Long.parseLong(key);
                    String uuidStr = loaded.getString("links." + key + ".uuid");
                    String name = loaded.getString("links." + key + ".name", "unknown");
                    String tgName = loaded.getString("links." + key + ".tgName", "unknown");
                    long linkedAt = loaded.getLong("links." + key + ".linkedAt", 0L);
                    if (uuidStr == null) continue;
                    UUID uuid = UUID.fromString(uuidStr);
                    LinkRecord rec = new LinkRecord(tgId, tgName, uuid, name, linkedAt);
                    loadedByTg.put(tgId, rec);
                    loadedByUuid.put(uuid, tgId);
                } catch (Exception e) {
                    getLogger().warning("Bad link entry " + key + ": " + e.getMessage());
                }
            }
        }

        linksByTgId.clear();
        linksByTgId.putAll(loadedByTg);
        tgIdByUuid.clear();
        tgIdByUuid.putAll(loadedByUuid);
        linksConfig = loaded;
        linksLoaded = true;
        linksDirty = false;
    }

    private void saveLinks() {
        if (!linksLoaded) {
            getLogger().warning("Skipping links.yml save: links were not loaded.");
            return;
        }
        if (linksFile == null) {
            linksFile = new File(getDataFolder(), "links.yml");
        }
        if (!getDataFolder().exists()) getDataFolder().mkdirs();

        // Safety guard: never overwrite a non-empty links file with an empty in-memory state.
        // This prevents accidental wipe on bad load / PlugMan-style lifecycle issues.
        if (linksByTgId.isEmpty() && linksFile.exists() && linksFile.length() > 0) {
            YamlConfiguration onDisk = YamlConfiguration.loadConfiguration(linksFile);
            int diskCount = onDisk.getConfigurationSection("links") == null
                    ? 0 : onDisk.getConfigurationSection("links").getKeys(false).size();
            if (diskCount > 0) {
                getLogger().severe("Refusing to overwrite links.yml: in-memory=0 but on-disk=" + diskCount
                        + ". Keeping existing file. Use /tglinkadmin reload after fixing the cause.");
                return;
            }
        }

        YamlConfiguration out = new YamlConfiguration();
        for (Map.Entry<Long, LinkRecord> e : linksByTgId.entrySet()) {
            String key = String.valueOf(e.getKey());
            LinkRecord r = e.getValue();
            out.set("links." + key + ".uuid", r.uuid.toString());
            out.set("links." + key + ".name", r.lastKnownName);
            out.set("links." + key + ".tgName", r.tgName);
            out.set("links." + key + ".linkedAt", r.linkedAt);
        }

        File tmp = new File(linksFile.getParentFile(), linksFile.getName() + ".tmp");
        try {
            out.save(tmp);
            java.nio.file.Files.move(tmp.toPath(), linksFile.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            linksConfig = out;
            linksDirty = false;
        } catch (IOException e) {
            // Fallback for filesystems without atomic move support.
            try {
                out.save(linksFile);
                linksConfig = out;
                linksDirty = false;
            } catch (IOException ex) {
                getLogger().log(Level.SEVERE, "Failed to save links.yml", ex);
            }
        } catch (Exception e) {
            try {
                out.save(linksFile);
                linksConfig = out;
                linksDirty = false;
            } catch (IOException ex) {
                getLogger().log(Level.SEVERE, "Failed to save links.yml", ex);
            }
        } finally {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private void saveLinksAsync() {
        Bukkit.getScheduler().runTaskAsynchronously(this, this::saveLinks);
    }

    /* ------------------------- Utils ------------------------- */

    private void cleanupExpiredCodes() {
        long now = Instant.now().getEpochSecond();
        pendingByCode.entrySet().removeIf(e -> e.getValue().expiresAtEpochSeconds < now);
    }

    private boolean isPendingCode(String text) {
        if (text == null) return false;
        String normalized = text.trim().toUpperCase(Locale.ROOT);
        PendingLink p = pendingByCode.get(normalized);
        return p != null && p.expiresAtEpochSeconds >= Instant.now().getEpochSecond();
    }

    private String generateCode() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < 20; attempt++) {
            StringBuilder sb = new StringBuilder(6);
            for (int i = 0; i < 6; i++) sb.append(chars.charAt(rnd.nextInt(chars.length())));
            String code = sb.toString();
            if (!pendingByCode.containsKey(code)) return code;
        }
        return String.valueOf(System.currentTimeMillis() % 1000000);
    }

    public UUID getLinkedMinecraftUuid(long tgId) {
        LinkRecord rec = linksByTgId.get(tgId);
        return rec == null ? null : rec.uuid();
    }

    public String getLinkedMinecraftName(long tgId) {
        LinkRecord rec = linksByTgId.get(tgId);
        return rec == null ? null : rec.lastKnownName();
    }

    public LinkRecord getLinkByTgId(long tgId) {
        return linksByTgId.get(tgId);
    }

    public InteractiveRenderService getInteractiveRenderService() {
        return interactiveRenderService;
    }

    public String msgPlain(String key) {
        String raw = getConfig().getString("messages." + key, key);
        return raw;
    }

    public boolean cfgBool(String path, boolean def) {
        if (getConfig().isBoolean(path)) return getConfig().getBoolean(path, def);
        if (getConfig().isConfigurationSection(path)) return getConfig().getBoolean(path + ".enabled", def);
        return getConfig().getBoolean(path, def);
    }

    private LinkRecord findRecord(String target) {
        // tgId
        try {
            long tgId = Long.parseLong(target);
            LinkRecord rec = linksByTgId.get(tgId);
            if (rec != null) return rec;
        } catch (NumberFormatException ignored) {}
        // uuid
        try {
            UUID uuid = UUID.fromString(target);
            Long tgId = tgIdByUuid.get(uuid);
            if (tgId != null) return linksByTgId.get(tgId);
        } catch (IllegalArgumentException ignored) {}
        // player name (last known)
        for (LinkRecord rec : linksByTgId.values()) {
            if (rec.lastKnownName != null && rec.lastKnownName.equalsIgnoreCase(target)) {
                return rec;
            }
        }
        return null;
    }

    private String msg(String key) {
        String raw = getConfig().getString("messages." + key, key);
        return colorize(raw);
    }

    private String formatTg(String key) {
        return getConfig().getString("messages." + key, key);
    }

    private static String colorize(String s) {
        if (s == null) return "";
        // support &#RRGGBB
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("&#([A-Fa-f0-9]{6})").matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String hex = m.group(1);
            StringBuilder rep = new StringBuilder(); rep.append(ChatColor.COLOR_CHAR).append('x');
            for (char c : hex.toCharArray()) rep.append(ChatColor.COLOR_CHAR).append(c);
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(rep.toString()));
        }
        m.appendTail(sb);
        return ChatColor.translateAlternateColorCodes('&', sb.toString());
    }

    private static String safe(String s) {
        return s == null ? "unknown" : s;
    }

    private record PendingLink(UUID uuid, String playerName, long expiresAtEpochSeconds) {}
    private record LinkRecord(long tgId, String tgName, UUID uuid, String lastKnownName, long linkedAt) {}
}







