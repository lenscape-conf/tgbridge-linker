package dev.lantern.tgbridgelinker.interactive;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.logging.Level;

public final class InteractiveRenderService {
    private final Plugin plugin;
    private volatile boolean icPresent;
    private volatile boolean icsrvPresent;
    private volatile Object resourceManager; // ICDSRA ResourceManager

    public InteractiveRenderService(Plugin plugin) {
        this.plugin = plugin;
        detect();
    }

    public void detect() {
        icPresent = Bukkit.getPluginManager().getPlugin("InteractiveChat") != null;
        icsrvPresent = Bukkit.getPluginManager().getPlugin("InteractiveChatDiscordSrvAddon") != null;
        if (icsrvPresent) {
            tryHookIcdsrAddon();
        }
        plugin.getLogger().info("InteractiveChat hook: " + icPresent + ", ICDiscordSRVAddon hook: " + icsrvPresent + ", resourceManager=" + (resourceManager != null));
    }

    public boolean isInteractiveChatPresent() { return icPresent; }
    public boolean isIcdsrAddonPresent() { return icsrvPresent && resourceManager != null; }

    private void tryHookIcdsrAddon() {
        try {
            Class<?> main = Class.forName("com.loohp.interactivechatdiscordsrvaddon.InteractiveChatDiscordSrvAddon");
            Field pluginField = main.getField("plugin");
            Object addon = pluginField.get(null);
            if (addon == null) return;
            resourceManager = getFieldValue(addon, "resourceManager");
            if (resourceManager == null) resourceManager = getFieldValue(addon, "resourcesManager");
            if (resourceManager == null) {
                Method m = findNoArg(addon.getClass(), "getResourceManager");
                if (m != null) resourceManager = m.invoke(addon);
            }
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "Failed to hook ICDiscordSRVAddon resources: " + t.getMessage());
        }
    }

    /** Simple item render. Maps/images are rendered only when allowMapImage is true. */
    public byte[] renderItem(Player player, ItemStack item) throws Exception {
        return renderItem(player, item, false);
    }

    /**
     * allowMapImage: render actual map image only for explicit [item] usage when enabled by config/permission.
     */
    public byte[] renderItem(Player player, ItemStack item, boolean allowMapImage) throws Exception {
        if (item == null) return null;
        this.mapAllowed.set(allowMapImage);
        try {
            return renderItemInternal(player, item);
        } finally {
            this.mapAllowed.remove();
        }
    }

    private final ThreadLocal<Boolean> mapAllowed = ThreadLocal.withInitial(() -> false);

    private byte[] renderItemInternal(Player player, ItemStack item) throws Exception {
        if (isIcdsrAddonPresent()) {
            try {
                byte[] tooltip = renderTooltipViaIcdsr(player, item);
                if (tooltip != null) return tooltip;
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "ICDSR tooltip render failed, using icon: " + t, t);
            }
            try {
                byte[] out = renderItemViaIcdsr(player, item);
                if (out != null) return out;
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "ICDSR item render failed: " + t, t);
            }
        }
        return null;
    }

    public byte[] renderInventory(Player player, Inventory inventory, boolean isEnder) throws Exception {
        if (inventory == null) return null;
        if (isIcdsrAddonPresent()) {
            try {
                byte[] out = renderInventoryViaIcdsr(player, inventory, isEnder);
                if (out != null) return out;
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "ICDSR inventory render failed: " + t, t);
            }
        }
        return null;
    }

    /** Item display name like ICDSRA uses. */
    public String itemName(Player player, ItemStack item) {
        try {
            if (isIcdsrAddonPresent()) {
                Class<?> utils = Class.forName("com.loohp.interactivechatdiscordsrvaddon.utils.DiscordItemStackUtils");
                Class<?> factory = Class.forName("com.loohp.interactivechat.objectholders.ICPlayerFactory");
                Class<?> main = Class.forName("com.loohp.interactivechatdiscordsrvaddon.InteractiveChatDiscordSrvAddon");
                Object addon = main.getField("plugin").get(null);
                String language = String.valueOf(addon.getClass().getField("language").get(addon));
                Object icPlayer = factory.getMethod("getICPlayer", Player.class).invoke(null, player);
                for (Method m : utils.getMethods()) {
                    Class<?>[] p = m.getParameterTypes();
                    if (m.getName().equals("getItemNameForDiscord") && p.length == 3 && p[1].getName().endsWith("OfflineICPlayer")) {
                        Object r = m.invoke(null, item, icPlayer, language);
                        if (r != null && !String.valueOf(r).isBlank()) return org.bukkit.ChatColor.stripColor(String.valueOf(r));
                    }
                }
            }
        } catch (Throwable t) {
            plugin.getLogger().log(Level.FINE, "item name via ICDSRA failed: " + t);
        }
        if (item.hasItemMeta() && item.getItemMeta().hasDisplayName()) return org.bukkit.ChatColor.stripColor(item.getItemMeta().getDisplayName());
        String n = item.getType().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
        return n.isEmpty() ? "item" : Character.toUpperCase(n.charAt(0)) + n.substring(1);
    }

    private byte[] renderTooltipViaIcdsr(Player player, ItemStack item) throws Exception {
        Class<?> imageGen = Class.forName("com.loohp.interactivechatdiscordsrvaddon.graphics.ImageGeneration");
        Class<?> utils = Class.forName("com.loohp.interactivechatdiscordsrvaddon.utils.DiscordItemStackUtils");
        Class<?> factory = Class.forName("com.loohp.interactivechat.objectholders.ICPlayerFactory");
        Object icPlayer = factory.getMethod("getICPlayer", Player.class).invoke(null, player);

        Method getToolTip = null;
        for (Method m : utils.getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("getToolTip") && p.length == 3 && ItemStack.class.isAssignableFrom(p[0])
                    && p[1].getName().endsWith("OfflineICPlayer") && p[2] == boolean.class) { getToolTip = m; break; }
        }
        if (getToolTip == null) throw new NoSuchMethodException("DiscordItemStackUtils.getToolTip(ItemStack, OfflineICPlayer, boolean)");
        Object toolTip = getToolTip.invoke(null, item, icPlayer, Boolean.TRUE);
        if ((Boolean) toolTip.getClass().getMethod("isHideTooltip").invoke(toolTip)) return null;
        Object components = toolTip.getClass().getMethod("getComponents").invoke(toolTip);

        Object key = null;
        try {
            Class<?> nms = Class.forName("com.loohp.interactivechatdiscordsrvaddon.nms.NMSAddon");
            Object wrapper = nms.getMethod("getInstance").invoke(null);
            for (Method m : wrapper.getClass().getMethods()) {
                if (m.getName().equals("getCustomTooltipResourceLocation") && m.getParameterCount() == 1) {
                    key = m.invoke(wrapper, item);
                    break;
                }
            }
        } catch (Throwable ignored) {
        }

        Method render = null;
        for (Method m : imageGen.getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("getToolTipImage") && p.length == 2 && java.util.List.class.isAssignableFrom(p[0])) { render = m; break; }
        }
        if (render == null) throw new NoSuchMethodException("ImageGeneration.getToolTipImage(List, Key)");
        Object result = render.invoke(null, components, key);
        if (!(result instanceof BufferedImage img)) return null;
        BufferedImage icon = null;
        boolean big = false;
        if (mapAllowed.get()) {
            try {
                icon = mapImage(player, item);
                big = icon != null;
                if (icon == null) {
                    plugin.getLogger().warning("Map preview produced no image for " + item.getType()
                            + " (mapView=" + (item.getItemMeta() instanceof org.bukkit.inventory.meta.MapMeta mm && (mm.hasMapView() || mm.hasMapId()))
                            + "). Falling back to item icon.");
                }
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "Map render failed, using icon: " + t, t);
            }
        }
        if (icon == null && plugin.getConfig().getBoolean("interactive.painting-preview.enabled", true)) {
            try {
                icon = paintingImage(item);
                big = icon != null;
            } catch (Throwable t) {
                plugin.getLogger().log(Level.FINE, "Painting render failed, using icon: " + t);
            }
        }
        if (icon == null) {
            try {
                icon = iconViaIcdsr(player, item);
            } catch (Throwable ignored) {
            }
        }
        return toPng(withIcon(upscale(img, 4), icon, big));
    }

    private BufferedImage iconViaIcdsr(Player player, ItemStack item) throws Exception {
        Class<?> imageGen = Class.forName("com.loohp.interactivechatdiscordsrvaddon.graphics.ImageGeneration");
        Class<?> factory = Class.forName("com.loohp.interactivechat.objectholders.ICPlayerFactory");
        Object icPlayer = factory.getMethod("getICPlayer", Player.class).invoke(null, player);
        Method target = exact(imageGen, "getItemStackImage", ItemStack.class);
        if (target == null) return null;
        Object result = target.invoke(null, buildArgs(target.getParameterTypes(), icPlayer, player, item, null));
        return result instanceof BufferedImage img ? img : null;
    }

    /** Render actual filled-map pixels (DrMap/custom renderers included). */
    private BufferedImage mapImage(Player player, ItemStack item) {
        if (item.getType() != org.bukkit.Material.FILLED_MAP) return null;
        if (!(item.getItemMeta() instanceof org.bukkit.inventory.meta.MapMeta meta)) return null;
        org.bukkit.map.MapView view = meta.getMapView();
        if (view == null) {
            try {
                if (meta.hasMapId()) view = org.bukkit.Bukkit.getMap(meta.getMapId());
            } catch (Throwable ignored) {
            }
        }
        if (view == null) return null;
        ImageMapCanvas canvas = new ImageMapCanvas(view);
        java.util.List<org.bukkit.map.MapRenderer> renderers = new java.util.ArrayList<>(view.getRenderers());
        for (org.bukkit.map.MapRenderer renderer : renderers) {
            try { renderer.initialize(view); } catch (Throwable ignored) {}
            try { renderer.render(view, canvas, player); } catch (Throwable t) {
                plugin.getLogger().log(Level.FINE, "Map renderer failed: " + t);
            }
        }
        BufferedImage img = canvas.snapshot();
        if (isMostlyBlank(img)) {
            // Some renderers (e.g. DrMap) keep an internal "already rendered" flag and skip redraw.
            // Try resetting common flags, then render again.
            for (org.bukkit.map.MapRenderer renderer : renderers) {
                resetRendererFlags(renderer);
            }
            for (org.bukkit.map.MapRenderer renderer : renderers) {
                try { renderer.render(view, canvas, player); } catch (Throwable ignored) {}
            }
            img = canvas.snapshot();
        }
        if (isMostlyBlank(img)) {
            // Fallback: extract the image directly from renderer fields (DrMap stores java.awt.Image image).
            img = extractRendererImage(renderers);
        }
        return isMostlyBlank(img) ? null : img;
    }

    private static void resetRendererFlags(Object renderer) {
        if (renderer == null) return;
        for (String name : new String[]{"rendered", "hasRendered", "dirty", "render"}) {
            try {
                Field f = renderer.getClass().getDeclaredField(name);
                f.setAccessible(true);
                if (f.getType() == boolean.class) f.setBoolean(renderer, name.equals("dirty"));
            } catch (Throwable ignored) {
            }
        }
    }

    private static BufferedImage extractRendererImage(java.util.List<org.bukkit.map.MapRenderer> renderers) {
        for (org.bukkit.map.MapRenderer r : renderers) {
            BufferedImage img = reflectImage(r);
            if (img != null && !isMostlyBlank(img)) return img;
        }
        return null;
    }

    private static BufferedImage reflectImage(Object obj) {
        if (obj == null) return null;
        // Known method/field names first.
        for (String name : new String[]{"getImage", "image", "getArtwork", "artwork", "picture", "getPicture", "cachedImage", "mapImage"}) {
            try {
                Object v = null;
                try {
                    Method m = obj.getClass().getMethod(name);
                    v = m.invoke(obj);
                } catch (NoSuchMethodException e) {
                    Field f = obj.getClass().getDeclaredField(name);
                    f.setAccessible(true);
                    v = f.get(obj);
                }
                BufferedImage bi = toBufferedImage(v);
                if (bi != null) return bi;
            } catch (Throwable ignored) {
            }
        }
        // Scan all declared fields.
        for (Field f : obj.getClass().getDeclaredFields()) {
            try {
                f.setAccessible(true);
                Object v = f.get(obj);
                BufferedImage bi = toBufferedImage(v);
                if (bi != null) return bi;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static BufferedImage toBufferedImage(Object v) {
        if (v == null) return null;
        try {
            if (v instanceof BufferedImage bi) {
                return (bi.getWidth() > 0 && bi.getHeight() > 0) ? bi : null;
            }
            if (v instanceof java.awt.Image img) {
                int w = img.getWidth(null);
                int h = img.getHeight(null);
                if (w <= 0 || h <= 0) return null;
                BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
                java.awt.Graphics2D g = bi.createGraphics();
                g.drawImage(img, 0, 0, null);
                g.dispose();
                return bi;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isMostlyBlank(BufferedImage img) {
        if (img == null) return true;
        int opaque = 0, total = 0;
        for (int y = 0; y < img.getHeight(); y += 2) {
            for (int x = 0; x < img.getWidth(); x += 2) {
                total++;
                int a = (img.getRGB(x, y) >>> 24) & 0xFF;
                if (a > 8) opaque++;
            }
        }
        return total == 0 || opaque < Math.max(10, total / 100);
    }

    /** Painting variant key from item (Paper 1.21.5+ data component, with legacy fallback). */
    private static String paintingVariant(ItemStack item) {
        try {
            Class<?> types = Class.forName("io.papermc.paper.datacomponent.DataComponentTypes");
            Class<?> valued = Class.forName("io.papermc.paper.datacomponent.DataComponentType$Valued");
            Object type = types.getField("PAINTING_VARIANT").get(null);
            Object art = ItemStack.class.getMethod("getData", valued).invoke(item, type);
            if (art instanceof org.bukkit.Keyed keyed) return keyed.getKey().toString();
        } catch (Throwable ignored) {
        }
        for (String method : new String[]{"getAsComponentString", "getAsString"}) {
            try {
                Object meta = item.getItemMeta();
                Object text = meta.getClass().getMethod(method).invoke(meta);
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("variant[^a-z0-9_]*(?:([a-z0-9_.-]+):)?([a-z0-9_/.-]+)").matcher(String.valueOf(text));
                if (m.find()) return (m.group(1) == null ? "minecraft" : m.group(1)) + ":" + m.group(2);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** Painting image from ICDiscordSRV resource pack textures. */
    private BufferedImage paintingImage(ItemStack item) throws Exception {
        if (item.getType() != org.bukkit.Material.PAINTING || resourceManager == null) return null;
        String variant = paintingVariant(item);
        if (variant == null) return null;
        int colon = variant.indexOf(':');
        String location = variant.substring(0, colon) + ":painting/" + variant.substring(colon + 1);
        Object textures = resourceManager.getClass().getMethod("getTextureManager").invoke(resourceManager);
        Method get = textures.getClass().getMethod("getTexture", String.class, boolean.class);
        Object resource = get.invoke(textures, location, false);
        if (resource == null) return null;
        Object img = resource.getClass().getMethod("getTexture").invoke(resource);
        return img instanceof BufferedImage b ? b : null;
    }

    private static BufferedImage withIcon(BufferedImage tooltip, BufferedImage icon, boolean bigMap) {
        if (icon == null) return tooltip;
        int pad = 16;
        int iconW = 96, iconH = 96;
        if (bigMap) {
            double k = Math.min(384.0 / icon.getWidth(), 384.0 / icon.getHeight());
            if (k >= 1) k = Math.floor(k);
            iconW = Math.max(1, (int) Math.round(icon.getWidth() * k));
            iconH = Math.max(1, (int) Math.round(icon.getHeight() * k));
        }
        int width = Math.max(tooltip.getWidth(), bigMap ? iconW : 0);
        BufferedImage out = new BufferedImage(width + pad * 2,
                tooltip.getHeight() + pad * 2 + iconH + 8, BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g = out.createGraphics();
        g.setColor(new java.awt.Color(0x1E1F22));
        g.fillRect(0, 0, out.getWidth(), out.getHeight());
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        g.drawImage(icon, bigMap ? (out.getWidth() - iconW) / 2 : out.getWidth() - pad - iconW, pad, iconW, iconH, null);
        g.drawImage(tooltip, pad, pad + iconH + 8, null);
        g.dispose();
        return out;
    }

    private static BufferedImage upscale(BufferedImage src, int k) {
        BufferedImage out = new BufferedImage(src.getWidth() * k, src.getHeight() * k, BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g = out.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        g.drawImage(src, 0, 0, out.getWidth(), out.getHeight(), null);
        g.dispose();
        return out;
    }

    private byte[] renderItemViaIcdsr(Player player, ItemStack item) throws Exception {
        Class<?> imageGen = Class.forName("com.loohp.interactivechatdiscordsrvaddon.graphics.ImageGeneration");
        Class<?> icPlayerFactory = Class.forName("com.loohp.interactivechat.objectholders.ICPlayerFactory");
        Method getICPlayer = icPlayerFactory.getMethod("getICPlayer", Player.class);
        Object icPlayer = getICPlayer.invoke(null, player);

        Method target = exact(imageGen, "getItemStackImage", ItemStack.class);
        if (target == null) throw new NoSuchMethodException("ImageGeneration.getItemStackImage(ItemStack, OfflineICPlayer)");
        Object[] args = buildArgs(target.getParameterTypes(), icPlayer, player, item, null);
        Object result = target.invoke(null, args);
        if (result instanceof BufferedImage img) return toPng(upscale(img, img.getWidth() < 128 ? 4 : 1));
        return imageResultToBytes(result);
    }

    private byte[] renderInventoryViaIcdsr(Player player, Inventory inventory, boolean isEnder) throws Exception {
        Class<?> imageGen = Class.forName("com.loohp.interactivechatdiscordsrvaddon.graphics.ImageGeneration");
        Class<?> icPlayerFactory = Class.forName("com.loohp.interactivechat.objectholders.ICPlayerFactory");
        Method getICPlayer = icPlayerFactory.getMethod("getICPlayer", Player.class);
        Object icPlayer = getICPlayer.invoke(null, player);

        Method target = exact(imageGen, isEnder ? "getInventoryImage" : "getPlayerInventoryImage", Inventory.class);
        if (target == null) throw new NoSuchMethodException("ImageGeneration." + (isEnder ? "getInventoryImage" : "getPlayerInventoryImage") + "(Inventory, OfflineICPlayer)");
        Object[] args = buildArgs(target.getParameterTypes(), icPlayer, player, null, inventory);
        Object result = target.invoke(null, args);
        return imageResultToBytes(result);
    }

    private static Method exact(Class<?> cls, String name, Class<?> first) {
        for (Method m : cls.getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals(name) && p.length == 2 && first.isAssignableFrom(p[0])
                    && p[1].getName().endsWith("OfflineICPlayer")) return m;
        }
        return null;
    }

    private Object[] buildArgs(Class<?>[] params, Object icPlayer, Player player, ItemStack item, Inventory inv) {
        Object[] args = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            Class<?> p = params[i];
            if (p.getName().contains("OfflineICPlayer") || p.getName().endsWith("ICPlayer")) args[i] = icPlayer;
            else if (Player.class.isAssignableFrom(p)) args[i] = player;
            else if (item != null && ItemStack.class.isAssignableFrom(p)) args[i] = item;
            else if (inv != null && Inventory.class.isAssignableFrom(p)) args[i] = inv;
            else if (p == boolean.class || p == Boolean.class) args[i] = Boolean.TRUE;
            else if (p == int.class || p == Integer.class) args[i] = Integer.valueOf(0);
            else if (p == long.class || p == Long.class) args[i] = Long.valueOf(0L);
            else if (p.getName().contains("Component")) args[i] = null;
            else args[i] = null;
        }
        return args;
    }

    private byte[] imageResultToBytes(Object result) throws Exception {
        if (result == null) return null;
        if (result instanceof byte[]) return (byte[]) result;
        if (result instanceof BufferedImage) return toPng((BufferedImage) result);
        for (String name : new String[]{"getImage", "getBufferedImage", "image", "get"}) {
            Method m = findNoArg(result.getClass(), name);
            if (m != null) {
                Object inner = m.invoke(result);
                if (inner instanceof BufferedImage) return toPng((BufferedImage) inner);
                if (inner instanceof byte[]) return (byte[]) inner;
            }
        }
        if (result instanceof java.util.concurrent.Future) {
            Object inner = ((java.util.concurrent.Future<?>) result).get(10, java.util.concurrent.TimeUnit.SECONDS);
            return imageResultToBytes(inner);
        }
        return null;
    }

    private static byte[] toPng(BufferedImage img) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }

    public String formatPlayerInfo(Player player) {
        String name = player.getName();
        String world = player.getWorld() == null ? "?" : player.getWorld().getName();
        double hp = player.getHealth();
        int food = player.getFoodLevel();
        int level = player.getLevel();
        String gm = player.getGameMode().name().toLowerCase();
        return "<b>" + escapeHtml(name) + "</b>\n"
                + "HP: <code>" + String.format("%.1f", hp) + "</code> | Food: <code>" + food + "</code>\n"
                + "Level: <code>" + level + "</code> | GM: <code>" + escapeHtml(gm) + "</code>\n"
                + "World: <code>" + escapeHtml(world) + "</code>";
    }

    public static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static Object getFieldValue(Object obj, String name) {
        try {
            Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(obj);
        } catch (Throwable ignored) {
            try {
                Field f = obj.getClass().getField(name);
                return f.get(obj);
            } catch (Throwable ignored2) {
                return null;
            }
        }
    }

    private static Method findNoArg(Class<?> cls, String name) {
        try { return cls.getMethod(name); } catch (Throwable ignored) {}
        try { Method m = cls.getDeclaredMethod(name); m.setAccessible(true); return m; } catch (Throwable ignored) {}
        return null;
    }
}
