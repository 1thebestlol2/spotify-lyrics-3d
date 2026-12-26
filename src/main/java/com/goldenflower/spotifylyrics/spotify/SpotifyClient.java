package com.goldenflower.spotifylyrics.spotify;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Desktop;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.Reader;
import java.io.Writer;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Spotify Web API client supporting both standard OAuth2 Authorization Code
 * (with client_secret) and PKCE (when client_secret is omitted).
 */
public class SpotifyClient {

    private static final Logger LOGGER = LoggerFactory.getLogger("spotify-lyrics");

    private static final String AUTH_URL = "https://accounts.spotify.com/authorize";
    private static final String TOKEN_URL = "https://accounts.spotify.com/api/token";
    private static final String CURRENT_URL = "https://api.spotify.com/v1/me/player/currently-playing";
    public static final int REDIRECT_PORT = 8765;
    public static final String REDIRECT_URI = "http://127.0.0.1:" + REDIRECT_PORT + "/callback";
    private static final String SCOPES = "user-read-currently-playing user-read-playback-state";

    private volatile String clientId;
    private volatile String clientSecret;
    private final HttpClient http;

    private volatile String accessToken;
    private volatile String refreshToken;
    private volatile long tokenExpiresAt;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SpotifyLyrics-Poller");
        t.setDaemon(true);
        return t;
    });
    private volatile ScheduledFuture<?> pollTask;

    private volatile TrackInfo currentTrack;
    private volatile Consumer<TrackInfo> onTrackChanged;
    private volatile String lastStatusMessage = "Не авторизован";

    public SpotifyClient(String clientId, String clientSecret) {
        this.clientId = sanitize(clientId);
        this.clientSecret = sanitizeSecret(clientSecret);
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(6))
                .build();
    }

    public void updateCredentials(String clientId, String clientSecret) {
        this.clientId = sanitize(clientId);
        this.clientSecret = sanitizeSecret(clientSecret);
    }

    public void setOnTrackChanged(Consumer<TrackInfo> listener) {
        this.onTrackChanged = listener;
    }

    public boolean hasClientId() {
        return clientId != null && !clientId.isEmpty() && !clientId.equals("YOUR_CLIENT_ID");
    }

    public String getLastStatusMessage() {
        return lastStatusMessage;
    }

    /**
     * Runs OAuth2 authorization flow in browser and awaits local callback.
     */
    public boolean authorize(Consumer<String> authUrlCallback) throws Exception {
        if (!hasClientId()) {
            lastStatusMessage = "Не указан client_id";
            return false;
        }

        String state = randomUrlSafeString(24);
        boolean usePkce = clientSecret.isEmpty();
        String codeVerifier = usePkce ? randomUrlSafeString(64) : null;

        StringBuilder authUrl = new StringBuilder(AUTH_URL)
                .append("?client_id=").append(enc(clientId))
                .append("&response_type=code")
                .append("&redirect_uri=").append(enc(REDIRECT_URI))
                .append("&scope=").append(enc(SCOPES))
                .append("&state=").append(enc(state));

        if (usePkce) {
            String challenge = sha256Base64Url(codeVerifier);
            authUrl.append("&code_challenge_method=S256")
                    .append("&code_challenge=").append(enc(challenge));
        }

        String url = authUrl.toString();
        if (authUrlCallback != null) {
            authUrlCallback.accept(url);
        }
        openBrowser(url);

        String code = waitForCode(state);
        if (code == null || code.isBlank()) {
            lastStatusMessage = "Авторизация отменена или истек таймаут";
            return false;
        }

        boolean ok = exchangeCode(code, codeVerifier);
        lastStatusMessage = ok ? "Авторизован" : "Ошибка обмена токена Spotify";
        return ok;
    }

    private String waitForCode(String expectedState) throws IOException {
        try (ServerSocket server = new ServerSocket(REDIRECT_PORT)) {
            server.setSoTimeout(120_000);
            while (true) {
                try (Socket socket = server.accept()) {
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    String requestLine = reader.readLine();
                    if (requestLine == null) {
                        continue;
                    }

                    String[] parts = requestLine.split(" ");
                    if (parts.length < 2) {
                        continue;
                    }

                    String pathAndQuery = parts[1];
                    if (!pathAndQuery.startsWith("/callback")) {
                        writeHttpResponse(socket, 404, "Not found");
                        continue;
                    }

                    int q = pathAndQuery.indexOf('?');
                    if (q < 0) {
                        writeHttpResponse(socket, 400, "Missing query parameters");
                        return null;
                    }

                    String query = pathAndQuery.substring(q + 1);
                    String code = null;
                    String state = null;
                    String error = null;
                    for (String pair : query.split("&")) {
                        String[] kv = pair.split("=", 2);
                        if (kv.length == 2) {
                            String key = kv[0];
                            String val = URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
                            switch (key) {
                                case "code" -> code = val;
                                case "state" -> state = val;
                                case "error" -> error = val;
                                default -> {}
                            }
                        }
                    }

                    if (error != null) {
                        writeHttpResponse(socket, 400,
                                "<html><body style='font-family:sans-serif;text-align:center;padding:60px;background:#121212;color:#fff'>"
                                        + "<h2 style='color:#ff5555'>Ошибка авторизации: " + escapeHtml(error) + "</h2>"
                                        + "<p>Можно закрыть окно и повторить в Minecraft.</p></body></html>");
                        return null;
                    }

                    writeHttpResponse(socket, 200,
                            "<html><body style='font-family:sans-serif;text-align:center;padding:60px;background:#121212;color:#fff'>"
                                    + "<h2 style='color:#1DB954'>\u2713 Spotify подключён!</h2>"
                                    + "<p>Можно закрыть это окно и вернуться в Minecraft.</p>"
                                    + "</body></html>");

                    if (!expectedState.equals(state)) {
                        return null;
                    }
                    return code;
                }
            }
        }
    }

    private static void writeHttpResponse(Socket socket, int status, String html) throws IOException {
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        PrintWriter out = new PrintWriter(socket.getOutputStream(), false, StandardCharsets.UTF_8);
        out.print("HTTP/1.1 " + status + (status == 200 ? " OK" : " Error")
                + "\r\nContent-Type: text/html; charset=utf-8"
                + "\r\nConnection: close"
                + "\r\nContent-Length: " + bytes.length + "\r\n\r\n");
        out.flush();
        socket.getOutputStream().write(bytes);
        socket.getOutputStream().flush();
    }

    private boolean exchangeCode(String code, String codeVerifier) throws Exception {
        StringBuilder body = new StringBuilder()
                .append("grant_type=authorization_code")
                .append("&code=").append(enc(code))
                .append("&redirect_uri=").append(enc(REDIRECT_URI));

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(TOKEN_URL))
                .header("Content-Type", "application/x-www-form-urlencoded");

        if (codeVerifier != null) {
            body.append("&client_id=").append(enc(clientId))
                    .append("&code_verifier=").append(enc(codeVerifier));
        } else {
            String credentials = Base64.getEncoder().encodeToString(
                    (clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
            req.header("Authorization", "Basic " + credentials);
        }

        HttpResponse<String> res = http.send(
                req.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        if (res.statusCode() != 200) {
            LOGGER.warn("[SpotifyLyrics] Token exchange failed ({}): {}", res.statusCode(), res.body());
            return false;
        }

        parseTokenResponse(res.body());
        return accessToken != null;
    }

    private boolean refreshAccessToken() {
        if (refreshToken == null || refreshToken.isBlank() || !hasClientId()) {
            return false;
        }
        try {
            StringBuilder body = new StringBuilder()
                    .append("grant_type=refresh_token")
                    .append("&refresh_token=").append(enc(refreshToken));

            HttpRequest.Builder req = HttpRequest.newBuilder()
                    .uri(URI.create(TOKEN_URL))
                    .header("Content-Type", "application/x-www-form-urlencoded");

            if (clientSecret.isEmpty()) {
                body.append("&client_id=").append(enc(clientId));
            } else {
                String credentials = Base64.getEncoder().encodeToString(
                        (clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
                req.header("Authorization", "Basic " + credentials);
            }

            HttpResponse<String> res = http.send(
                    req.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            if (res.statusCode() == 200) {
                parseTokenResponse(res.body());
                return true;
            }
            LOGGER.warn("[SpotifyLyrics] Token refresh failed ({}): {}", res.statusCode(), res.body());
        } catch (Exception e) {
            LOGGER.debug("[SpotifyLyrics] Token refresh error: {}", e.getMessage());
        }
        return false;
    }

    private void parseTokenResponse(String json) {
        JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
        if (obj.has("access_token") && !obj.get("access_token").isJsonNull()) {
            accessToken = obj.get("access_token").getAsString();
        }
        if (obj.has("refresh_token") && !obj.get("refresh_token").isJsonNull()) {
            refreshToken = obj.get("refresh_token").getAsString();
        }
        int expiresIn = obj.has("expires_in") ? obj.get("expires_in").getAsInt() : 3600;
        tokenExpiresAt = System.currentTimeMillis() + Math.max(60, expiresIn - 60) * 1000L;
    }

    public synchronized void startPolling(int intervalSeconds) {
        if (pollTask != null) {
            pollTask.cancel(false);
        }
        pollTask = scheduler.scheduleAtFixedRate(
                this::pollCurrentTrack,
                0,
                Math.max(1, intervalSeconds),
                TimeUnit.SECONDS
        );
    }

    public synchronized void stopPolling() {
        if (pollTask != null) {
            pollTask.cancel(false);
            pollTask = null;
        }
    }

    private void pollCurrentTrack() {
        try {
            if (accessToken == null || accessToken.isBlank()) {
                return;
            }
            if (System.currentTimeMillis() >= tokenExpiresAt) {
                if (!refreshAccessToken()) {
                    lastStatusMessage = "Токен истёк — нажми O или /lyrics auth";
                    return;
                }
            }

            HttpResponse<String> res = sendCurrentlyPlaying();
            if (res.statusCode() == 401 && refreshAccessToken()) {
                res = sendCurrentlyPlaying();
            }

            if (res.statusCode() == 204 || res.body() == null || res.body().isBlank()) {
                lastStatusMessage = "Ничего не играет в Spotify";
                updateTrack(null);
                return;
            }
            if (res.statusCode() != 200) {
                lastStatusMessage = "Spotify API HTTP " + res.statusCode();
                return;
            }

            JsonObject json = JsonParser.parseString(res.body()).getAsJsonObject();
            if (!json.has("item") || json.get("item").isJsonNull()) {
                lastStatusMessage = "Нет активного трека";
                updateTrack(null);
                return;
            }

            boolean isPlaying = json.has("is_playing") && !json.get("is_playing").isJsonNull()
                    && json.get("is_playing").getAsBoolean();
            long progressMs = json.has("progress_ms") && !json.get("progress_ms").isJsonNull()
                    ? json.get("progress_ms").getAsLong()
                    : 0L;

            JsonObject item = json.getAsJsonObject("item");
            String title = item.has("name") && !item.get("name").isJsonNull()
                    ? item.get("name").getAsString()
                    : "Unknown Track";
            String artist = extractArtists(item);
            String album = extractAlbum(item);
            String trackId = item.has("id") && !item.get("id").isJsonNull()
                    ? item.get("id").getAsString()
                    : (artist + "::" + title);
            long durationMs = item.has("duration_ms") && !item.get("duration_ms").isJsonNull()
                    ? item.get("duration_ms").getAsLong()
                    : 0L;

            TrackInfo track = new TrackInfo(
                    trackId,
                    title,
                    artist,
                    album,
                    durationMs,
                    progressMs,
                    isPlaying,
                    System.currentTimeMillis()
            );
            lastStatusMessage = (isPlaying ? "Играет: " : "Пауза: ") + artist + " — " + title;
            updateTrack(track);
        } catch (Exception ignored) {
            // Temporary network glitch; try again on next poll
        }
    }

    private HttpResponse<String> sendCurrentlyPlaying() throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(CURRENT_URL))
                .header("Authorization", "Bearer " + accessToken)
                .GET()
                .timeout(Duration.ofSeconds(5))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String extractArtists(JsonObject item) {
        if (!item.has("artists") || !item.get("artists").isJsonArray()) {
            if (item.has("show") && item.get("show").isJsonObject()) {
                JsonObject show = item.getAsJsonObject("show");
                if (show.has("name") && !show.get("name").isJsonNull()) {
                    return show.get("name").getAsString();
                }
            }
            return "Unknown Artist";
        }
        JsonArray arr = item.getAsJsonArray("artists");
        if (arr.isEmpty()) {
            return "Unknown Artist";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(arr.size(), 2); i++) {
            JsonElement el = arr.get(i);
            if (el.isJsonObject()) {
                JsonObject artistObj = el.getAsJsonObject();
                if (artistObj.has("name") && !artistObj.get("name").isJsonNull()) {
                    if (!sb.isEmpty()) sb.append(", ");
                    sb.append(artistObj.get("name").getAsString());
                }
            }
        }
        return sb.isEmpty() ? "Unknown Artist" : sb.toString();
    }

    private static String extractAlbum(JsonObject item) {
        if (item.has("album") && item.get("album").isJsonObject()) {
            JsonObject album = item.getAsJsonObject("album");
            if (album.has("name") && !album.get("name").isJsonNull()) {
                return album.get("name").getAsString();
            }
        }
        return "";
    }

    private void updateTrack(TrackInfo track) {
        TrackInfo prev = currentTrack;
        boolean trackChanged = (prev == null && track != null)
                || (prev != null && !prev.sameTrack(track));
        currentTrack = track;
        if (trackChanged && onTrackChanged != null) {
            onTrackChanged.accept(track);
        }
    }

    public TrackInfo getCurrentTrack() {
        return currentTrack;
    }

    public boolean isAuthorized() {
        return accessToken != null && !accessToken.isBlank();
    }

    public void saveTokens(File file) throws IOException {
        if (file.getParentFile() != null) {
            file.getParentFile().mkdirs();
        }
        Properties p = new Properties();
        if (accessToken != null) p.setProperty("access_token", accessToken);
        if (refreshToken != null) p.setProperty("refresh_token", refreshToken);
        p.setProperty("expires_at", String.valueOf(tokenExpiresAt));
        try (Writer w = new FileWriter(file, StandardCharsets.UTF_8)) {
            p.store(w, "SpotifyLyrics tokens");
        }
    }

    public void loadTokens(File file) throws IOException {
        if (!file.exists()) {
            return;
        }
        Properties p = new Properties();
        try (Reader r = new FileReader(file, StandardCharsets.UTF_8)) {
            p.load(r);
        }
        accessToken = p.getProperty("access_token");
        refreshToken = p.getProperty("refresh_token");
        try {
            tokenExpiresAt = Long.parseLong(p.getProperty("expires_at", "0"));
        } catch (NumberFormatException ignored) {
            tokenExpiresAt = 0L;
        }
        if (isAuthorized()) {
            lastStatusMessage = "Токены загружены";
        }
    }

    private static void openBrowser(String url) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (os.contains("win")) {
                new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start();
                return;
            }
            if (os.contains("mac")) {
                new ProcessBuilder("open", url).start();
                return;
            }
            new ProcessBuilder("xdg-open", url).start();
            return;
        } catch (IOException ignored) {
            // Fall through to java.awt.Desktop if available
        }

        try {
            if (Desktop.isDesktopSupported()) {
                Desktop desktop = Desktop.getDesktop();
                if (desktop.isSupported(Desktop.Action.BROWSE)) {
                    desktop.browse(new URI(url));
                }
            }
        } catch (Exception e) {
            LOGGER.warn("[SpotifyLyrics] Could not open browser automatically: {}", e.getMessage());
        }
    }

    private static String sanitize(String v) {
        return v == null ? "" : v.trim();
    }

    private static String sanitizeSecret(String v) {
        String s = sanitize(v);
        return s.equals("YOUR_CLIENT_SECRET") ? "" : s;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String randomUrlSafeString(int len) {
        byte[] b = new byte[len];
        new SecureRandom().nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b).substring(0, len);
    }

    private static String sha256Base64Url(String input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(input.getBytes(StandardCharsets.US_ASCII));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
