package dev.lantern.tgbridgelinker.telegram;

import dev.lantern.tgbridgelinker.TgBridgeLinkerPlugin;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Statistic;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/** Команды из ICDiscordSRV для Telegram: playerinfo, stats, inv/invasuser, ender/enderasuser, item/itemasuser. */
public final class PlayerCommands {
    private final TgBridgeLinkerPlugin plugin;
    private final TelegramBotService bot;

    PlayerCommands(TgBridgeLinkerPlugin plugin, TelegramBotService bot) {
        this.plugin = plugin;
        this.bot = bot;
    }

    <T> T sync(Callable<T> task) throws Exception {
        if (Bukkit.isPrimaryThread()) return task.call();
        return Bukkit.getScheduler().callSyncMethod(plugin, task).get(10, TimeUnit.SECONDS);
    }

    /** cmd без "/" и без @бота, args - слова после команды. */
    void run(long chatId, Integer threadId, long fromId, String cmd, String[] args) throws Exception {
        String base = switch (cmd) {
            case "invasuser", "inventory", "invplayer" -> "inv";
            case "enderasuser", "enderchest" -> "ender";
            case "itemasuser", "itemplayer" -> "item";
            default -> cmd;
        };
        if (!plugin.getConfig().getBoolean("telegram-commands." + base + ".enabled", true)) {
            bot.sendAutoDelete(chatId, threadId, plugin.msgPlain("tg-cmd-disabled"));
            return;
        }
        if (!bot.ensureLinked(chatId, threadId, fromId)) return;

        boolean asUser = cmd.endsWith("asuser");
        int next = 0;
        String name = null;
        if (asUser || (args.length > 0 && !(base.equals("item") && isItemSub(args[0])))) {
            if (args.length == 0) {
                bot.sendAutoDelete(chatId, threadId, "Укажите ник игрока: /" + cmd + " НИК");
                return;
            }
            name = args[0];
            next = 1;
        }
        OfflinePlayer target = resolve(chatId, threadId, fromId, name, base);
        if (target == null) return;

        switch (base) {
            case "playerinfo" -> bot.sendAutoDelete(chatId, threadId, sync(() -> infoHtml(target)));
            case "stats" -> bot.sendAutoDelete(chatId, threadId, sync(() -> statsHtml(target)));
            case "inv", "ender" -> {
                Player p = target.getPlayer();
                if (p == null) {
                    bot.sendAutoDelete(chatId, threadId, "Игрок " + escape(String.valueOf(target.getName())) + " не в сети.");
                    return;
                }
                boolean ender = base.equals("ender");
                Bukkit.getScheduler().runTask(plugin, () -> bot.getViews().openInventory(chatId, threadId, p, ender,
                        plugin.captionFor(ender ? "command-ender" : "command-inv", p, null), fromId));
            }
            case "item" -> item(chatId, threadId, target, args, next);
            default -> { }
        }
    }

    public static boolean isItemSub(String s) {
        return switch (s.toLowerCase(Locale.ROOT)) {
            case "mainhand", "offhand", "hotbar", "inventory", "armor", "ender" -> true;
            default -> false;
        };
    }

    private void item(long chatId, Integer threadId, OfflinePlayer target, String[] args, int next) {
        Player p = target.getPlayer();
        if (p == null) {
            bot.sendAutoDelete(chatId, threadId, "Игрок " + escape(String.valueOf(target.getName())) + " не в сети.");
            return;
        }
        String sub = args.length > next ? args[next].toLowerCase(Locale.ROOT) : "mainhand";
        int n = 0;
        if (args.length > next + 1) {
            try {
                n = Integer.parseInt(args[next + 1]);
            } catch (NumberFormatException ignored) {
            }
        }
        final int number = n;
        Bukkit.getScheduler().runTask(plugin, () -> {
            ItemStack stack = null;
            String error = null;
            switch (sub) {
                case "mainhand" -> stack = p.getInventory().getItemInMainHand();
                case "offhand" -> stack = p.getInventory().getItemInOffHand();
                case "hotbar" -> { if (number >= 1 && number <= 9) stack = p.getInventory().getItem(number - 1); else error = "hotbar 1-9"; }
                case "inventory" -> { if (number >= 1 && number <= 41) stack = p.getInventory().getItem(number - 1); else error = "inventory 1-41"; }
                case "armor" -> { if (number >= 1 && number <= 4) stack = p.getInventory().getItem(40 - number); else error = "armor 1-4 (1 - шлем, 4 - ботинки)"; }
                case "ender" -> { if (number >= 1 && number <= 27) stack = p.getEnderChest().getItem(number - 1); else error = "ender 1-27"; }
                default -> error = "mainhand | offhand | hotbar N | inventory N | armor N | ender N";
            }
            if (error != null) {
                bot.sendAutoDelete(chatId, threadId, "Формат: /item " + error);
                return;
            }
            if (stack == null || stack.getType().isAir()) {
                bot.sendAutoDelete(chatId, threadId, "Слот пуст.");
                return;
            }
            try {
                byte[] png = plugin.getInteractiveRenderService().renderItem(p, stack);
                String caption = plugin.captionFor("command-item", p, stack);
                if (png != null) bot.sendPhotoAutoDelete(chatId, threadId, png, caption, null);
                else bot.sendAutoDelete(chatId, threadId, caption);
            } catch (Throwable t) {
                bot.sendAutoDelete(chatId, threadId, "Ошибка рендера: " + escape(String.valueOf(t.getMessage())));
            }
        });
    }

    /* ---------- кого можно смотреть ---------- */

    /** null = ответ уже отправлен. name == null - сам игрок. */
    OfflinePlayer resolve(long chatId, Integer threadId, long fromId, String name, String base) throws Exception {
        UUID selfId = plugin.getLinkedMinecraftUuid(fromId);
        if (name == null) {
            if (selfId == null) {
                bot.sendAutoDelete(chatId, threadId, plugin.msgPlain("tg-cmd-not-linked"));
                return null;
            }
            return Bukkit.getOfflinePlayer(selfId);
        }
        OfflinePlayer found = sync(() -> find(name));
        if (found == null || found.getName() == null) {
            bot.sendAutoDelete(chatId, threadId, plugin.msgPlain("tg-cmd-player-not-found"));
            return null;
        }
        boolean self = selfId != null && selfId.equals(found.getUniqueId());
        if (!self && !othersAllowed(fromId, base)) {
            bot.sendAutoDelete(chatId, threadId, "Смотреть данные других игроков запрещено.");
            return null;
        }
        return found;
    }

    private boolean othersAllowed(long fromId, String base) {
        if (!plugin.getConfig().getBoolean("telegram-commands." + base + ".allow-others", true)) return false;
        return switch (plugin.getConfig().getString("telegram-commands.others-access", "linked").toLowerCase(Locale.ROOT)) {
            case "admins" -> plugin.getConfig().getLongList("telegram-commands.admin-ids").contains(fromId);
            case "none" -> false;
            default -> plugin.getLinkedMinecraftUuid(fromId) != null || !"linked".equalsIgnoreCase(
                    plugin.getConfig().getString("telegram-commands.access", "linked"));
        };
    }

    private OfflinePlayer find(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online;
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null) return cached;
        for (OfflinePlayer p : Bukkit.getOfflinePlayers()) if (name.equalsIgnoreCase(p.getName())) return p;
        return null;
    }

    /** Публично для меню. Возвращает null, если игрока нет. */
    public OfflinePlayer lookup(String name) throws Exception {
        return sync(() -> find(name));
    }

    /* ---------- тексты ---------- */

    private static String escape(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String papi(OfflinePlayer p, String text) {
        text = text.replace("%player_name%", String.valueOf(p.getName()));
        if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            try {
                Class<?> api = Class.forName("me.clip.placeholderapi.PlaceholderAPI", true,
                        Bukkit.getPluginManager().getPlugin("PlaceholderAPI").getClass().getClassLoader());
                return (String) api.getMethod("setPlaceholders", OfflinePlayer.class, String.class).invoke(null, p, text);
            } catch (Throwable ignored) {
            }
        }
        return text;
    }

    /**
     * Подставляет PlaceholderAPI в шаблон меню. Каждый %токен% заменяется отдельно, цвета убираются,
     * а для HTML-текстов результат экранируется (теги <b> из шаблона остаются как есть).
     * Нужен главный поток, поэтому вызывается через sync().
     */
    String fill(OfflinePlayer p, String template, boolean html) throws Exception {
        if (p == null || template == null || template.indexOf('%') < 0) return template;
        return sync(() -> {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("%[A-Za-z0-9_:.\\-]+%").matcher(template);
            StringBuilder out = new StringBuilder();
            while (m.find()) {
                String token = m.group();
                String value = plain(papi(p, token));
                m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(value.equals(token) ? token : html ? escape(value) : value));
            }
            m.appendTail(out);
            return out.toString();
        });
    }

    private static String plain(String s) {
        return s.replaceAll("&#[0-9a-fA-F]{6}", "").replaceAll("[&§][0-9a-fk-orA-FK-OR]", "");
    }

    /** Главный поток. Строки как в InfoFormatting ICDiscordSRV (menus.yml). */
    String infoHtml(OfflinePlayer p) {
        var cfg = bot.menus().config();
        boolean online = p.getPlayer() != null && !vanished(p.getPlayer());
        StringBuilder sb = new StringBuilder("<b>" + escape(plain(papi(p, cfg.getString("playerinfo.title", "Информация о %player_name%")))) + "</b>");
        for (String line : cfg.getStringList(online ? "playerinfo.online" : "playerinfo.offline")) {
            String v = plain(papi(p, line)).trim();
            if (!v.isEmpty()) sb.append('\n').append(escape(v));
        }
        return sb.toString();
    }

    String statsHtml(OfflinePlayer p) {
        var cfg = bot.menus().config();
        StringBuilder sb = new StringBuilder("<b>" + escape(plain(papi(p, cfg.getString("stats.title", "Статистика %player_name%")))) + "</b>");
        for (String line : cfg.getStringList("stats.lines")) {
            String v = line
                    .replace("%playtime%", duration(stat(p, Statistic.PLAY_ONE_MINUTE) / 20))
                    .replace("%deaths%", String.valueOf(stat(p, Statistic.DEATHS)))
                    .replace("%mob_kills%", String.valueOf(stat(p, Statistic.MOB_KILLS)))
                    .replace("%player_kills%", String.valueOf(stat(p, Statistic.PLAYER_KILLS)))
                    .replace("%walked_km%", String.format(Locale.ROOT, "%.1f", stat(p, Statistic.WALK_ONE_CM) / 100000.0))
                    .replace("%jumps%", String.valueOf(stat(p, Statistic.JUMP)))
                    .replace("%first_played%", date(p.getFirstPlayed()))
                    .replace("%last_played%", p.getPlayer() != null ? "сейчас в игре" : date(p.getLastPlayed()));
            v = plain(papi(p, v)).trim();
            if (!v.isEmpty()) sb.append('\n').append(escape(v));
        }
        return sb.toString();
    }

    private static long stat(OfflinePlayer p, Statistic s) {
        try {
            return p.getStatistic(s);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String date(long millis) {
        if (millis <= 0) return "—";
        return DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis));
    }

    private static String duration(long seconds) {
        long d = seconds / 86400, h = seconds % 86400 / 3600, m = seconds % 3600 / 60;
        return (d > 0 ? d + " д " : "") + h + " ч " + m + " мин";
    }

    static boolean vanished(Player p) {
        return p.getMetadata("vanished").stream().anyMatch(m -> m.asBoolean());
    }
}
