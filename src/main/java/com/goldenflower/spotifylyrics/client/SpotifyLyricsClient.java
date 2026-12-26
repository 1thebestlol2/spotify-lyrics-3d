package com.goldenflower.spotifylyrics.client;

import com.goldenflower.spotifylyrics.config.LyricsConfig;
import com.goldenflower.spotifylyrics.lyrics.LyricLine;
import com.goldenflower.spotifylyrics.lyrics.LyricsProvider;
import com.goldenflower.spotifylyrics.render.WorldLyricsRenderer;
import com.goldenflower.spotifylyrics.spotify.SpotifyClient;
import com.goldenflower.spotifylyrics.spotify.TrackInfo;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;

/**
 * Client entrypoint for Spotify Lyrics (Minecraft 26.3 Fabric).
 *
 * Keybindings:
 *   L — show/hide 3D lyrics
 *   M — cycle 3D spawn mode (Scatter / Trail / Arc)
 *   O — authorize Spotify in browser
 *
 * Client commands: /lyrics ...
 */
public class SpotifyLyricsClient implements ClientModInitializer {

    public static final Logger LOGGER = LoggerFactory.getLogger("spotify-lyrics");
    public static final String MOD_ID = "spotify-lyrics";

    private static final KeyMapping.Category KEY_CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath(MOD_ID, "category")
    );

    private LyricsConfig config;
    private SpotifyClient spotify;
    private LyricsProvider lyricsProvider;
    private WorldLyricsRenderer worldRenderer;

    private KeyMapping keyToggle;
    private KeyMapping keyMode;
    private KeyMapping keyAuth;

    private File configFile;
    private File tokensFile;

    // Built-in demo playback state (/lyrics demo)
    private volatile boolean demoActive = false;
    private volatile boolean currentLyricsSynced = false;
    private volatile long demoStartedAtMs = 0L;
    private static final long DEMO_DURATION_MS = 22_000L;
    private static final List<LyricLine> DEMO_LINES = List.of(
            new LyricLine(0L, "Шаги звучат в ночной тиши"),
            new LyricLine(3200L, "Слова плывут вокруг тебя"),
            new LyricLine(6400L, "Пока идёшь или стоишь"),
            new LyricLine(9600L, "Живая музыка рядом всегда"),
            new LyricLine(13200L, "Ритм ведёт вперёд сквозь мир"),
            new LyricLine(17000L, "Spotify Lyrics 3D — 26.3 Fabric")
    );

    @Override
    public void onInitializeClient() {
        File gameDir = Minecraft.getInstance().gameDirectory;
        configFile = new File(gameDir, "config/spotify-lyrics.properties");
        tokensFile = new File(gameDir, "config/spotify-lyrics-tokens.properties");

        config = new LyricsConfig();
        try {
            config.load(configFile);
        } catch (IOException e) {
            LOGGER.error("[SpotifyLyrics] Не удалось прочитать конфиг: {}", e.getMessage());
        }

        spotify = new SpotifyClient(config.clientId, config.clientSecret);
        lyricsProvider = new LyricsProvider();
        worldRenderer = new WorldLyricsRenderer(config);

        try {
            spotify.loadTokens(tokensFile);
        } catch (IOException ignored) {}

        // Register 3D world-space renderer
        LevelRenderEvents.COLLECT_SUBMITS.register(worldRenderer::onCollectSubmits);

        // Register keybindings
        keyToggle = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.spotify_lyrics.toggle",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_L,
                KEY_CATEGORY
        ));
        keyMode = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.spotify_lyrics.mode",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_M,
                KEY_CATEGORY
        ));
        keyAuth = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.spotify_lyrics.auth",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_O,
                KEY_CATEGORY
        ));

        spotify.setOnTrackChanged(this::onTrackChanged);

        if (spotify.isAuthorized()) {
            spotify.startPolling(3);
            LOGGER.info("[SpotifyLyrics] Авторизован. Polling запущен.");
        } else if (!spotify.hasClientId()) {
            LOGGER.warn("[SpotifyLyrics] Укажи client_id в config/spotify-lyrics.properties или командой /lyrics setup <client_id>");
        }

        registerCommands();

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            handleKeys(client);
            syncTrackState();
        });
    }

    private void onTrackChanged(TrackInfo track) {
        if (demoActive) return;

        if (track == null) {
            currentLyricsSynced = false;
            worldRenderer.setTrack(null, List.of());
            return;
        }

        LOGGER.info("[SpotifyLyrics] Трек: {} — {} (альбом: {})", track.artist(), track.title(), track.album());
        currentLyricsSynced = false;
        worldRenderer.setTrack(track, List.of());

        lyricsProvider.fetchLyrics(
                track.id(),
                track.title(),
                track.artist(),
                track.album(),
                track.durationMs(),
                result -> {
                    if (result.lines().isEmpty()) {
                        LOGGER.info("[SpotifyLyrics] Текст не найден для: {}", track.title());
                    } else {
                        LOGGER.info("[SpotifyLyrics] Загружено {} строк (synced={}) для {}",
                                result.lines().size(), result.synced(), track.title());
                    }
                    if (!demoActive) {
                        currentLyricsSynced = result.synced();
                        worldRenderer.setTrack(track, result.lines());
                    }
                }
        );
    }

    private void syncTrackState() {
        if (demoActive) {
            long elapsed = System.currentTimeMillis() - demoStartedAtMs;
            if (elapsed >= DEMO_DURATION_MS) {
                demoActive = false;
                TrackInfo real = spotify.getCurrentTrack();
                worldRenderer.setTrack(real, List.of());
                if (real != null) {
                    onTrackChanged(real);
                }
                return;
            }
            TrackInfo demoTrack = new TrackInfo(
                    "demo-track",
                    "Demo 3D Lyrics",
                    "Spotify Lyrics",
                    "",
                    DEMO_DURATION_MS,
                    elapsed,
                    true,
                    System.currentTimeMillis()
            );
            worldRenderer.setTrack(demoTrack, DEMO_LINES);
            return;
        }

        TrackInfo current = spotify.getCurrentTrack();
        if (current != null) {
            worldRenderer.setTrack(current, null);
        }
    }

    private void handleKeys(Minecraft client) {
        while (keyToggle.consumeClick()) {
            boolean v = !worldRenderer.isVisible();
            worldRenderer.setVisible(v);
            if (client.player != null) {
                client.player.sendOverlayMessage(
                        Component.literal("§e[Spotify Lyrics] " + (v ? "§aВключено" : "§cСкрыто"))
                );
            }
        }

        while (keyMode.consumeClick()) {
            config.displayMode = config.displayMode.next();
            saveConfigQuietly();
            worldRenderer.resetAnchor();
            if (client.player != null) {
                client.player.sendOverlayMessage(
                        Component.literal("§e[Spotify Lyrics] Режим: §b" + config.displayMode.labelRu())
                );
            }
        }

        while (keyAuth.consumeClick()) {
            authorizeAsync();
        }
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommands.literal("lyrics")
                        .then(ClientCommands.literal("toggle").executes(ctx -> {
                            boolean v = !worldRenderer.isVisible();
                            worldRenderer.setVisible(v);
                            ctx.getSource().sendFeedback(Component.literal(
                                    "§a[Spotify Lyrics] Отображение " + (v ? "включено" : "скрыто") + "."
                            ));
                            return 1;
                        }))
                        .then(ClientCommands.literal("mode")
                                .then(ClientCommands.argument("mode", StringArgumentType.word())
                                        .suggests((c, b) -> {
                                            b.suggest("scatter");
                                            b.suggest("trail");
                                            b.suggest("arc");
                                            return b.buildFuture();
                                        })
                                        .executes(ctx -> {
                                            String raw = StringArgumentType.getString(ctx, "mode");
                                            config.displayMode = LyricsConfig.DisplayMode.parse(raw);
                                            saveConfigQuietly();
                                            worldRenderer.resetAnchor();
                                            ctx.getSource().sendFeedback(Component.literal(
                                                    "§a[Spotify Lyrics] Режим 3D: §b" + config.displayMode.labelRu()
                                            ));
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("scale")
                                .then(ClientCommands.argument("value", FloatArgumentType.floatArg(0.5f, 2.5f))
                                        .executes(ctx -> {
                                            config.scale = FloatArgumentType.getFloat(ctx, "value");
                                            saveConfigQuietly();
                                            ctx.getSource().sendFeedback(Component.literal(
                                                    String.format(Locale.ROOT, "§a[Spotify Lyrics] Масштаб: §f%.2f", config.scale)
                                            ));
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("distance")
                                .then(ClientCommands.argument("value", FloatArgumentType.floatArg(1.2f, 6.0f))
                                        .executes(ctx -> {
                                            config.distance = FloatArgumentType.getFloat(ctx, "value");
                                            saveConfigQuietly();
                                            worldRenderer.resetAnchor();
                                            ctx.getSource().sendFeedback(Component.literal(
                                                    String.format(Locale.ROOT, "§a[Spotify Lyrics] Дистанция: §f%.2f м", config.distance)
                                            ));
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("linger")
                                .then(ClientCommands.argument("seconds", FloatArgumentType.floatArg(0.5f, 12.0f))
                                        .executes(ctx -> {
                                            config.lingerSeconds = FloatArgumentType.getFloat(ctx, "seconds");
                                            saveConfigQuietly();
                                            ctx.getSource().sendFeedback(Component.literal(
                                                    String.format(Locale.ROOT, "§a[Spotify Lyrics] Время жизни строк в мире: §f%.1f сек", config.lingerSeconds)
                                            ));
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("offset")
                                .then(ClientCommands.argument("ms", IntegerArgumentType.integer(-30000, 30000))
                                        .executes(ctx -> {
                                            config.offsetMs = IntegerArgumentType.getInteger(ctx, "ms");
                                            saveConfigQuietly();
                                            ctx.getSource().sendFeedback(Component.literal(
                                                    "§a[Spotify Lyrics] Сдвиг тайминга: §f" + config.offsetMs + " мс"
                                                            + " §7(отрицательное значение — слова позже)"
                                            ));
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("words")
                                .executes(ctx -> {
                                    config.wordAnimation = !config.wordAnimation;
                                    saveConfigQuietly();
                                    ctx.getSource().sendFeedback(Component.literal(
                                            "§a[Spotify Lyrics] Анимация по словам: " + (config.wordAnimation ? "§aВКЛ" : "§cВЫКЛ")
                                    ));
                                    return 1;
                                }))
                        .then(ClientCommands.literal("seethrough")
                                .executes(ctx -> {
                                    config.seeThroughWalls = !config.seeThroughWalls;
                                    saveConfigQuietly();
                                    ctx.getSource().sendFeedback(Component.literal(
                                            "§a[Spotify Lyrics] Видно сквозь блоки: " + (config.seeThroughWalls ? "§aВКЛ" : "§cВЫКЛ")
                                    ));
                                    return 1;
                                }))
                        .then(ClientCommands.literal("setup")
                                .then(ClientCommands.argument("clientId", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String id = StringArgumentType.getString(ctx, "clientId");
                                            applySetup(id, "");
                                            ctx.getSource().sendFeedback(Component.literal(
                                                    "§a[Spotify Lyrics] client_id сохранён (PKCE). Открываю авторизацию Spotify..."
                                            ));
                                            authorizeAsync();
                                            return 1;
                                        })
                                        .then(ClientCommands.argument("clientSecret", StringArgumentType.word())
                                                .executes(ctx -> {
                                                    String id = StringArgumentType.getString(ctx, "clientId");
                                                    String secret = StringArgumentType.getString(ctx, "clientSecret");
                                                    applySetup(id, secret);
                                                    ctx.getSource().sendFeedback(Component.literal(
                                                            "§a[Spotify Lyrics] Ключи сохранены. Открываю авторизацию Spotify..."
                                                    ));
                                                    authorizeAsync();
                                                    return 1;
                                                }))))
                        .then(ClientCommands.literal("auth").executes(ctx -> {
                            if (!spotify.hasClientId()) {
                                ctx.getSource().sendError(Component.literal(
                                        "§c[Spotify Lyrics] Сначала укажи client_id: /lyrics setup <client_id>"
                                ));
                                return 0;
                            }
                            ctx.getSource().sendFeedback(Component.literal("§e[Spotify Lyrics] Открываю браузер для входа в Spotify..."));
                            authorizeAsync();
                            return 1;
                        }))
                        .then(ClientCommands.literal("demo").executes(ctx -> {
                            demoActive = !demoActive;
                            if (demoActive) {
                                demoStartedAtMs = System.currentTimeMillis();
                                worldRenderer.setVisible(true);
                                ctx.getSource().sendFeedback(Component.literal(
                                        "§a[Spotify Lyrics] Демо-режим запущен на 22 сек! Походи вокруг или нажми F5."
                                ));
                            } else {
                                TrackInfo real = spotify.getCurrentTrack();
                                worldRenderer.setTrack(real, List.of());
                                if (real != null) onTrackChanged(real);
                                ctx.getSource().sendFeedback(Component.literal("§e[Spotify Lyrics] Демо остановлено."));
                            }
                            return 1;
                        }))
                        .then(ClientCommands.literal("status").executes(ctx -> {
                            String authState = spotify.isAuthorized() ? "§aПодключён" : "§cНе подключён";
                            String syncState = spotify.getCurrentTrack() == null
                                    ? ""
                                    : (currentLyricsSynced ? " §8| §aLRC-тайминги" : " §8| §eБез LRC-таймингов");
                            ctx.getSource().sendFeedback(Component.literal(
                                    "§e[Spotify Lyrics] §7Статус: " + authState
                                            + " §8| §7" + spotify.getLastStatusMessage()
                                            + syncState
                                            + " §8| §7Сдвиг: §f" + config.offsetMs + "мс"
                                            + " §8| §7Режим: §b" + config.displayMode.labelRu()
                            ));
                            return 1;
                        }))
                )
        );
    }

    private void applySetup(String clientId, String clientSecret) {
        config.clientId = clientId.trim();
        config.clientSecret = clientSecret.trim();
        saveConfigQuietly();
        spotify.updateCredentials(config.clientId, config.clientSecret);
    }

    private void saveConfigQuietly() {
        try {
            config.save(configFile);
        } catch (IOException e) {
            LOGGER.warn("[SpotifyLyrics] Ошибка сохранения конфига: {}", e.getMessage());
        }
    }

    private void authorizeAsync() {
        if (!spotify.hasClientId()) {
            sendChat(Component.literal("§c[Spotify Lyrics] Укажи client_id в config/spotify-lyrics.properties или /lyrics setup <client_id>"));
            return;
        }
        Thread t = new Thread(() -> {
            try {
                LOGGER.info("[SpotifyLyrics] Открываю браузер для авторизации...");
                boolean ok = spotify.authorize(url -> sendChat(
                        Component.literal("§e[Spotify Lyrics] Если браузер не открылся — ")
                                .append(Component.literal("§a§n[нажми сюда для входа в Spotify]")
                                        .withStyle(style -> style
                                                .withColor(ChatFormatting.GREEN)
                                                .withUnderlined(true)
                                                .withClickEvent(new ClickEvent.OpenUrl(URI.create(url)))))
                ));
                if (ok) {
                    spotify.saveTokens(tokensFile);
                    spotify.startPolling(3);
                    LOGGER.info("[SpotifyLyrics] Авторизация успешна!");
                    sendChat(Component.literal("§a[Spotify Lyrics] Spotify успешно подключён! Включай трек."));
                } else {
                    LOGGER.error("[SpotifyLyrics] Авторизация не удалась.");
                    sendChat(Component.literal("§c[Spotify Lyrics] Не удалось авторизоваться: " + spotify.getLastStatusMessage()));
                }
            } catch (Exception e) {
                LOGGER.error("[SpotifyLyrics] Ошибка авторизации: {}", e.getMessage());
                sendChat(Component.literal("§c[Spotify Lyrics] Ошибка авторизации: " + e.getMessage()));
            }
        }, "SpotifyLyrics-Auth");
        t.setDaemon(true);
        t.start();
    }

    private static void sendChat(Component message) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.sendSystemMessage(message);
            }
        });
    }
}
