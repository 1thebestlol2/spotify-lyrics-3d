package com.goldenflower.spotifylyrics.config;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Properties;

/**
 * Persistent configuration for Spotify credentials and unattached 3D world-space lyrics.
 */
public class LyricsConfig {

    public enum DisplayMode {
        SCATTER("Разброс спереди"),
        TRAIL("Коридор пути"),
        ARC("Широкая дуга");

        private final String labelRu;

        DisplayMode(String labelRu) {
            this.labelRu = labelRu;
        }

        public String labelRu() {
            return labelRu;
        }

        public DisplayMode next() {
            DisplayMode[] vals = values();
            return vals[(ordinal() + 1) % vals.length];
        }

        public static DisplayMode parse(String raw) {
            if (raw == null) return SCATTER;
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            return switch (normalized) {
                case "SCATTER", "BESIDE", "ABOVE" -> SCATTER;
                case "TRAIL", "PATH" -> TRAIL;
                case "ARC", "AROUND", "ORBIT", "360" -> ARC;
                default -> SCATTER;
            };
        }
    }

    public String clientId = "";
    public String clientSecret = "";
    public DisplayMode displayMode = DisplayMode.SCATTER;
    public float scale = 1.0f;
    public float distance = 2.70f;
    public float heightOffset = 0.25f;
    public float lingerSeconds = 3.5f;
    public int offsetMs = 0;
    public boolean wordAnimation = true;
    public boolean showTrackBanner = true;
    public boolean seeThroughWalls = false;

    public void load(File file) throws IOException {
        if (!file.exists()) {
            save(file);
            return;
        }
        Properties p = new Properties();
        try (FileReader r = new FileReader(file, StandardCharsets.UTF_8)) {
            p.load(r);
        }
        clientId = cleanValue(p.getProperty("client_id", ""), "YOUR_CLIENT_ID");
        clientSecret = cleanValue(p.getProperty("client_secret", ""), "YOUR_CLIENT_SECRET");
        displayMode = DisplayMode.parse(p.getProperty("display_mode", "SCATTER"));
        scale = parseClampedFloat(p.getProperty("scale"), 1.0f, 0.5f, 2.5f);
        distance = parseClampedFloat(p.getProperty("distance"), 2.70f, 1.2f, 6.0f);
        heightOffset = parseClampedFloat(p.getProperty("height_offset"), 0.25f, -1.0f, 2.5f);
        lingerSeconds = parseClampedFloat(p.getProperty("linger_seconds"), 3.5f, 0.5f, 12.0f);
        offsetMs = parseClampedInt(p.getProperty("offset_ms"), 0, -30000, 30000);
        wordAnimation = parseBoolean(p.getProperty("word_animation"), true);
        showTrackBanner = parseBoolean(p.getProperty("show_track_banner"), true);
        seeThroughWalls = parseBoolean(p.getProperty("see_through_walls"), false);
    }

    public void save(File file) throws IOException {
        if (file.getParentFile() != null) {
            file.getParentFile().mkdirs();
        }
        String content = """
                # Spotify Lyrics Mod (Minecraft 26.3 Fabric)
                # 1) Создай приложение на https://developer.spotify.com/dashboard
                # 2) В настройках приложения укажи Redirect URI:
                #      http://127.0.0.1:8765/callback
                # 3) Укажи client_id ниже (client_secret можно оставить пустым — используется PKCE)
                #    Либо в игре введи: /lyrics setup <client_id> [client_secret]

                client_id=%s
                client_secret=%s

                # Режим появления строк перед игроком: SCATTER (разброс), TRAIL (коридор пути), ARC (широкая дуга)
                display_mode=%s
                scale=%s
                distance=%s
                height_offset=%s
                linger_seconds=%s
                offset_ms=%s
                word_animation=%s
                show_track_banner=%s
                see_through_walls=%s
                """.formatted(
                clientId.isEmpty() ? "YOUR_CLIENT_ID" : clientId,
                clientSecret.isEmpty() ? "" : clientSecret,
                displayMode.name(),
                String.format(Locale.ROOT, "%.2f", scale),
                String.format(Locale.ROOT, "%.2f", distance),
                String.format(Locale.ROOT, "%.2f", heightOffset),
                String.format(Locale.ROOT, "%.2f", lingerSeconds),
                offsetMs,
                wordAnimation,
                showTrackBanner,
                seeThroughWalls
        );
        try (FileWriter w = new FileWriter(file, StandardCharsets.UTF_8)) {
            w.write(content);
        }
    }

    private static String cleanValue(String v, String placeholder) {
        String s = v == null ? "" : v.trim();
        return s.equals(placeholder) ? "" : s;
    }

    private static float parseClampedFloat(String raw, float def, float min, float max) {
        if (raw == null || raw.isBlank()) return def;
        try {
            return Math.clamp(Float.parseFloat(raw.trim()), min, max);
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static boolean parseBoolean(String raw, boolean def) {
        if (raw == null || raw.isBlank()) return def;
        return Boolean.parseBoolean(raw.trim());
    }

    private static int parseClampedInt(String raw, int def, int min, int max) {
        if (raw == null || raw.isBlank()) return def;
        try {
            return Math.clamp(Integer.parseInt(raw.trim()), min, max);
        } catch (NumberFormatException ignored) {
            return def;
        }
    }
}
