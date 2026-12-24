package dev.lantern.tgbridgelinker;

import net.skinsrestorer.api.SkinsRestorer;
import net.skinsrestorer.api.SkinsRestorerProvider;
import net.skinsrestorer.api.property.SkinProperty;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class SkinsRestorerBridge {
    private static final Pattern TEXTURE_URL = Pattern.compile("\"url\"\\s*:\\s*\"(http[s]?://textures\\.minecraft\\.net/texture/[a-fA-F0-9]+)\"");

    private SkinsRestorerBridge() {
    }

    static String getTextureHash(UUID uuid, String name) {
        try {
            SkinsRestorer api = SkinsRestorerProvider.get();
            if (api == null) return null;

            Optional<SkinProperty> skin = api.getPlayerStorage().getSkinOfPlayer(uuid);
            if (skin.isEmpty() && name != null && !name.isBlank()) {
                skin = api.getPlayerStorage().getSkinForPlayer(uuid, name);
            }
            if (skin.isEmpty()) return null;

            return extractHash(skin.get().getValue());
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String extractHash(String textureValue) {
        if (textureValue == null || textureValue.isBlank()) return null;
        try {
            String json = new String(Base64.getDecoder().decode(textureValue), StandardCharsets.UTF_8);
            Matcher m = TEXTURE_URL.matcher(json);
            if (!m.find()) return null;
            String url = m.group(1);
            int slash = url.lastIndexOf('/');
            if (slash < 0 || slash + 1 >= url.length()) return null;
            String hash = url.substring(slash + 1).trim();
            return hash.isEmpty() ? null : hash;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
