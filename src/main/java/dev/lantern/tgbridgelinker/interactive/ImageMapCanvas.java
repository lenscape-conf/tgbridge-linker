package dev.lantern.tgbridgelinker.interactive;

import org.bukkit.map.*;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.image.BufferedImage;

/** Холст 128x128, на который отрисовываются MapRenderer'ы карты (ванильные и плагинов вроде ImageOnMap). */
final class ImageMapCanvas implements MapCanvas {
    final BufferedImage image = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
    private final MapView view;
    private MapCursorCollection cursors = new MapCursorCollection();

    ImageMapCanvas(MapView view) {
        this.view = view;
    }

    private static boolean in(int x, int y) { return x >= 0 && y >= 0 && x < 128 && y < 128; }

    @Override public MapView getMapView() { return view; }
    @Override public MapCursorCollection getCursors() { return cursors; }
    @Override public void setCursors(MapCursorCollection cursors) { this.cursors = cursors; }

    @Override public void setPixelColor(int x, int y, Color color) {
        if (in(x, y)) image.setRGB(x, y, color == null ? 0 : color.getRGB());
    }

    @Override public Color getPixelColor(int x, int y) {
        return in(x, y) ? new Color(image.getRGB(x, y), true) : null;
    }

    @Override public Color getBasePixelColor(int x, int y) { return getPixelColor(x, y); }

    @SuppressWarnings("deprecation")
    @Override public void setPixel(int x, int y, byte color) {
        if (!in(x, y)) return;
        image.setRGB(x, y, (color >= 0 && color < 4) ? 0 : MapPalette.getColor(color).getRGB());
    }

    @SuppressWarnings("deprecation")
    @Override public byte getPixel(int x, int y) {
        return in(x, y) ? MapPalette.matchColor(new Color(image.getRGB(x, y), true)) : 0;
    }

    @Override public byte getBasePixel(int x, int y) { return getPixel(x, y); }

    @Override public void drawImage(int x, int y, Image img) {
        Graphics2D g = image.createGraphics();
        g.drawImage(img, x, y, null);
        g.dispose();
    }

    @Override public void drawText(int x, int y, MapFont font, String text) {
        // подписи на картах не рисуем: нужен шрифт MapFont, на изображении карты они редки
    }
}
