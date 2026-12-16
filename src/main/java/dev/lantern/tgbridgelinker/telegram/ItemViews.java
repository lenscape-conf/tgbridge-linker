package dev.lantern.tgbridgelinker.telegram;

import dev.lantern.tgbridgelinker.TgBridgeLinkerPlugin;
import dev.lantern.tgbridgelinker.interactive.InteractiveRenderService;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageMedia;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageReplyMarkup;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.InputFile;
import org.telegram.telegrambots.meta.api.objects.Message;
import org.telegram.telegrambots.meta.api.objects.media.InputMediaPhoto;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * Интерактивный просмотр инвентаря/эндер-сундука в одном сообщении (как селектор в Discord у ICDiscordSRV):
 * кнопка "Выберите нужное" -> список предметов -> картинка предмета с кнопками предыдущий/следующий/назад.
 * Сообщение удаляется через telegram-bot.auto-delete-seconds после последнего нажатия.
 */
public final class ItemViews {
    private static final int PAGE_SIZE = 8;

    private static final class View {
        final String id = Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(Long.MAX_VALUE), 36);
        long chatId;
        volatile int messageId;
        long openerTgId; // 0 = любой участник (инвентарь, которым поделились из игры)
        UUID owner;
        String ownerName;
        boolean ender;
        ItemStack[] items;
        String[] names;
        byte[] overview;
        String caption;
        int page;
        int selected = -1;
        volatile long expiresAt = Long.MAX_VALUE;
    }

    private final TgBridgeLinkerPlugin plugin;
    private final TelegramBotService bot;
    private final Map<String, View> views = new ConcurrentHashMap<>();

    ItemViews(TgBridgeLinkerPlugin plugin, TelegramBotService bot) {
        this.plugin = plugin;
        this.bot = bot;
    }

    /** Вызывать из главного потока. captionHtml - уже экранированный HTML. */
    public void openInventory(long chatId, Integer threadId, Player owner, boolean ender, String captionHtml) {
        openInventory(chatId, threadId, owner, ender, captionHtml, 0);
    }

    /** openerTgId != 0: кнопки доступны только этому пользователю Telegram (запрос командой или из меню). */
    public void openInventory(long chatId, Integer threadId, Player owner, boolean ender, String captionHtml, long openerTgId) {
        InteractiveRenderService render = plugin.getInteractiveRenderService();
        try {
            Inventory inv = ender ? owner.getEnderChest() : owner.getInventory();
            byte[] png = render.renderInventory(owner, inv, ender);
            if (png == null) {
                bot.sendAutoDelete(chatId, threadId, captionHtml + "\n<i>(Image render unavailable)</i>");
                return;
            }
            View v = new View();
            v.chatId = chatId;
            v.openerTgId = openerTgId;
            v.owner = owner.getUniqueId();
            v.ownerName = owner.getName();
            v.ender = ender;
            ItemStack[] contents = inv.getContents();
            v.items = new ItemStack[contents.length];
            v.names = new String[contents.length];
            for (int i = 0; i < contents.length; i++) {
                ItemStack it = contents[i];
                if (it == null || it.getType().isAir()) continue;
                v.items[i] = it.clone();
                v.names[i] = render.itemName(owner, it);
            }
            v.overview = png;
            v.caption = captionHtml;
            boolean buttons = plugin.getConfig().getBoolean("telegram-bot.interactive-buttons", true) && hasItems(v);
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                Message sent = bot.sendPhoto(chatId, threadId, png, captionHtml, buttons ? mainKeyboard(v) : null);
                if (sent == null) return;
                v.messageId = sent.getMessageId();
                touch(v);
                views.put(v.id, v);
            });
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "Inventory view failed: " + t, t);
        }
    }

    public void sweep() {
        long now = System.currentTimeMillis();
        for (View v : views.values()) {
            if (now > v.expiresAt) {
                views.remove(v.id);
                bot.deleteMessage(v.chatId, v.messageId);
            }
        }
        if (views.size() > 300) views.keySet().stream().limit(views.size() - 300).toList().forEach(views::remove);
    }

    private void touch(View v) {
        int seconds = plugin.getConfig().getInt("telegram-bot.auto-delete-seconds", 60);
        v.expiresAt = seconds <= 0 ? Long.MAX_VALUE : System.currentTimeMillis() + seconds * 1000L;
    }

    private static boolean hasItems(View v) {
        for (ItemStack it : v.items) if (it != null) return true;
        return false;
    }

    /* ---------- клавиатуры ---------- */

    private static InlineKeyboardButton button(String text, String data) {
        InlineKeyboardButton b = new InlineKeyboardButton();
        b.setText(text);
        b.setCallbackData(data);
        return b;
    }

    private static InlineKeyboardMarkup markup(List<List<InlineKeyboardButton>> rows) {
        InlineKeyboardMarkup m = new InlineKeyboardMarkup();
        m.setKeyboard(rows);
        return m;
    }

    private InlineKeyboardMarkup mainKeyboard(View v) {
        return markup(List.of(List.of(button("\uD83D\uDD3D Выберите нужное", "v:" + v.id + ":m:0"))));
    }

    private List<Integer> filled(View v) {
        List<Integer> list = new ArrayList<>();
        for (int i = 0; i < v.items.length; i++) if (v.items[i] != null) list.add(i);
        return list;
    }

    private String label(View v, int idx) {
        String name = v.names[idx] == null ? v.items[idx].getType().name() : v.names[idx];
        String text = (idx + 1) + " - " + name;
        if (v.items[idx].getAmount() > 1) text += " x" + v.items[idx].getAmount();
        return text.length() > 48 ? text.substring(0, 47) + "…" : text;
    }

    private InlineKeyboardMarkup menuKeyboard(View v, int page) {
        List<Integer> list = filled(v);
        int pages = Math.max(1, (list.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        v.page = Math.max(0, Math.min(page, pages - 1));
        List<List<InlineKeyboardButton>> rows = new ArrayList<>();
        for (int i = v.page * PAGE_SIZE; i < Math.min(list.size(), (v.page + 1) * PAGE_SIZE); i++) {
            int idx = list.get(i);
            rows.add(List.of(button(label(v, idx), "v:" + v.id + ":i:" + idx)));
        }
        if (pages > 1) {
            List<InlineKeyboardButton> nav = new ArrayList<>();
            if (v.page > 0) nav.add(button("◀", "v:" + v.id + ":m:" + (v.page - 1)));
            nav.add(button((v.page + 1) + "/" + pages, "v:" + v.id + ":n"));
            if (v.page < pages - 1) nav.add(button("▶", "v:" + v.id + ":m:" + (v.page + 1)));
            rows.add(nav);
        }
        rows.add(List.of(button("⬅ Назад", "v:" + v.id + ":b")));
        return markup(rows);
    }

    private InlineKeyboardMarkup itemKeyboard(View v) {
        List<List<InlineKeyboardButton>> rows = new ArrayList<>();
        rows.add(List.of(button("◀ Предыдущий", "v:" + v.id + ":i:prev"), button("Следующий ▶", "v:" + v.id + ":i:next")));
        rows.add(List.of(button("⬅ Назад", "v:" + v.id + ":m:" + v.page)));
        return markup(rows);
    }

    /* ---------- нажатия ---------- */

    public void onCallback(CallbackQuery cq) {
        String[] p = cq.getData().split(":");
        View v = p.length >= 3 ? views.get(p[1]) : null;
        if (v == null || cq.getMessage() == null || cq.getMessage().getChatId() != v.chatId) {
            answer(cq, "Этот просмотр уже закрыт", true);
            return;
        }
        if (v.openerTgId != 0 && cq.getFrom() != null && cq.getFrom().getId() != v.openerTgId
                && plugin.getConfig().getBoolean("telegram-bot.restrict-buttons-to-opener", true)) {
            answer(cq, "Это меню открыл другой участник. Вызовите свою команду, например /inv", true);
            return;
        }
        String toast = null;
        synchronized (v) {
            touch(v);
            try {
                switch (p[2]) {
                    case "m" -> showMenu(v, Integer.parseInt(p[3]));
                    case "b" -> showOverview(v);
                    case "i" -> toast = showItem(v, p[3]);
                    default -> { }
                }
            } catch (Throwable t) {
                if (!String.valueOf(t.getMessage()).contains("message is not modified")) {
                    plugin.getLogger().log(Level.WARNING, "Inventory button failed: " + t, t);
                    toast = "Ошибка";
                }
            }
        }
        answer(cq, toast, false);
    }

    private void showOverview(View v) throws Exception {
        if (v.selected >= 0) editMedia(v, v.overview, v.caption, mainKeyboard(v));
        else editMarkup(v, mainKeyboard(v));
        v.selected = -1;
    }

    private void showMenu(View v, int page) throws Exception {
        InlineKeyboardMarkup kb = menuKeyboard(v, page);
        if (v.selected >= 0) editMedia(v, v.overview, v.caption, kb);
        else editMarkup(v, kb);
        v.selected = -1;
    }

    private String showItem(View v, String arg) throws Exception {
        List<Integer> list = filled(v);
        if (list.isEmpty()) return "Пусто";
        int idx;
        if (arg.equals("prev") || arg.equals("next")) {
            int pos = list.indexOf(v.selected);
            if (pos < 0) pos = 0;
            else pos = Math.floorMod(pos + (arg.equals("next") ? 1 : -1), list.size());
            idx = list.get(pos);
        } else {
            idx = Integer.parseInt(arg);
        }
        if (idx < 0 || idx >= v.items.length || v.items[idx] == null) return "Пустой слот";
        ItemStack item = v.items[idx];
        Player viewer = Bukkit.getPlayer(v.owner);
        if (viewer == null && !Bukkit.getOnlinePlayers().isEmpty()) viewer = Bukkit.getOnlinePlayers().iterator().next();
        if (viewer == null) return "На сервере нет игроков";
        Player renderer = viewer;
        final boolean allowMap = plugin.cfgBool("interactive.map-preview.enabled", false);
        byte[] png = Bukkit.getScheduler().callSyncMethod(plugin,
                (Callable<byte[]>) () -> plugin.getInteractiveRenderService().renderItem(renderer, item, allowMap)).get(15, TimeUnit.SECONDS);
        if (png == null) return "Не удалось нарисовать предмет";
        v.selected = idx;
        v.page = list.indexOf(idx) / PAGE_SIZE;
        String caption = "<b>" + TelegramBotService.escapeHtml(label(v, idx)) + "</b>\n"
                + (v.ender ? "Эндер сундук " : "Инвентарь ") + TelegramBotService.escapeHtml(v.ownerName);
        editMedia(v, png, caption, itemKeyboard(v));
        return null;
    }

    /* ---------- Telegram ---------- */

    private void editMedia(View v, byte[] png, String captionHtml, InlineKeyboardMarkup kb) throws Exception {
        InputMediaPhoto media = new InputMediaPhoto();
        media.setMedia(new ByteArrayInputStream(png), "view.png");
        media.setCaption(captionHtml);
        media.setParseMode("HTML");
        EditMessageMedia em = new EditMessageMedia();
        em.setChatId(String.valueOf(v.chatId));
        em.setMessageId(v.messageId);
        em.setMedia(media);
        em.setReplyMarkup(kb);
        bot.execute(em);
    }

    private void editMarkup(View v, InlineKeyboardMarkup kb) throws Exception {
        EditMessageReplyMarkup er = new EditMessageReplyMarkup();
        er.setChatId(String.valueOf(v.chatId));
        er.setMessageId(v.messageId);
        er.setReplyMarkup(kb);
        bot.execute(er);
    }

    private void answer(CallbackQuery cq, String text, boolean alert) {
        try {
            AnswerCallbackQuery a = new AnswerCallbackQuery();
            a.setCallbackQueryId(cq.getId());
            if (text != null) a.setText(text);
            a.setShowAlert(alert);
            bot.execute(a);
        } catch (Throwable ignored) {
        }
    }
}
