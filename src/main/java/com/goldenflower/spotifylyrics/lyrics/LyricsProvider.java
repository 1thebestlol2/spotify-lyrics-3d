package com.goldenflower.spotifylyrics.lyrics;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fetches synchronized lyrics from LRCLIB (exact match with album & duration + scored search fallback).
 */
public class LyricsProvider {

    public record LyricsResult(List<LyricLine> lines, boolean synced) {
        public static final LyricsResult EMPTY = new LyricsResult(Collections.emptyList(), false);
    }

    private static final String API_BASE = "https://lrclib.net/api";
    private static final Pattern TITLE_SUFFIX_NOISE = Pattern.compile(
            "\\s*(?:\\((?:feat\\.|ft\\.|with|remaster(?:ed)?|live|deluxe|bonus|explicit|radio edit)[^)]*\\)"
                    + "|\\[(?:feat\\.|ft\\.|remaster(?:ed)?|live|deluxe)[^\\]]*\\]"
                    + "|\\s+-\\s+(?:remaster(?:ed)?|live|single|mono|stereo|radio edit).*)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern LRC_OFFSET_TAG = Pattern.compile("^\\[offset:([+-]?\\d+)]$");

    private final HttpClient http;
    private final Map<String, LyricsResult> cache = new ConcurrentHashMap<>();

    public LyricsProvider() {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(6))
                .build();
    }

    public void fetchLyrics(String trackId, String title, String artist, String album,
                            long durationMs, Consumer<LyricsResult> callback) {
        if (trackId != null && cache.containsKey(trackId)) {
            callback.accept(cache.get(trackId));
            return;
        }

        CompletableFuture.supplyAsync(() -> doFetch(title, artist, album, durationMs))
                .thenAccept(result -> {
                    LyricsResult safe = result != null ? result : LyricsResult.EMPTY;
                    if (trackId != null && result != null) {
                        cache.put(trackId, safe);
                    }
                    callback.accept(safe);
                });
    }

    private LyricsResult doFetch(String title, String artist, String album, long durationMs) {
        try {
            String primary = primaryArtist(artist);
            String clean = cleanTitle(title);

            // 1. Exact lookup with album + duration (prevents picking radio edit without intro)
            LyricsResult exact = tryGetExact(title, artist, album, durationMs);
            if (exact != null && exact.synced() && !exact.lines().isEmpty()) {
                return exact;
            }
            if (!primary.equalsIgnoreCase(artist)) {
                LyricsResult exactPrimary = tryGetExact(title, primary, album, durationMs);
                if (exactPrimary != null && exactPrimary.synced() && !exactPrimary.lines().isEmpty()) {
                    return exactPrimary;
                }
            }
            if (!clean.equalsIgnoreCase(title)) {
                LyricsResult exactClean = tryGetExact(clean, primary, album, durationMs);
                if (exactClean != null && exactClean.synced() && !exactClean.lines().isEmpty()) {
                    return exactClean;
                }
            }

            // 2. Scored search fallback preferring close duration & matching album
            LyricsResult searched = trySearch(title, primary, album, durationMs);
            if (searched != null && searched.synced() && !searched.lines().isEmpty()) {
                return searched;
            }

            if (!clean.equalsIgnoreCase(title)) {
                LyricsResult searchedClean = trySearch(clean, primary, album, durationMs);
                if (searchedClean != null && searchedClean.synced() && !searchedClean.lines().isEmpty()) {
                    return searchedClean;
                }
            }

            // 3. Fallback to plain lyrics if no synced LRC exists anywhere
            if (exact != null && !exact.lines().isEmpty()) return exact;
            if (searched != null && !searched.lines().isEmpty()) return searched;

            return LyricsResult.EMPTY;
        } catch (Exception e) {
            return null;
        }
    }

    private LyricsResult tryGetExact(String title, String artist, String album, long durationMs) throws Exception {
        StringBuilder url = new StringBuilder(API_BASE)
                .append("/get?track_name=").append(enc(title))
                .append("&artist_name=").append(enc(artist));
        if (album != null && !album.isBlank()) {
            url.append("&album_name=").append(enc(album));
        }
        if (durationMs > 0) {
            url.append("&duration=").append(Math.round(durationMs / 1000.0));
        }

        HttpResponse<String> res = sendGet(url.toString());
        if (res.statusCode() != 200) {
            return null;
        }
        JsonObject json = JsonParser.parseString(res.body()).getAsJsonObject();
        return extractLyricsFromJson(json, durationMs);
    }

    private LyricsResult trySearch(String title, String artist, String album, long durationMs) throws Exception {
        String url = API_BASE + "/search?track_name=" + enc(title)
                + "&artist_name=" + enc(artist);

        HttpResponse<String> res = sendGet(url);
        if (res.statusCode() != 200) {
            return null;
        }

        JsonElement parsed = JsonParser.parseString(res.body());
        if (!parsed.isJsonArray()) {
            return null;
        }
        JsonArray results = parsed.getAsJsonArray();
        if (results.isEmpty()) {
            return null;
        }

        JsonObject bestSynced = null;
        double bestSyncedScore = Double.MAX_VALUE;
        JsonObject bestPlain = null;
        double bestPlainScore = Double.MAX_VALUE;

        long targetSec = durationMs > 0 ? Math.round(durationMs / 1000.0) : -1L;
        String normAlbum = album != null ? album.trim().toLowerCase(Locale.ROOT) : "";

        for (JsonElement el : results) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();

            long dur = obj.has("duration") && !obj.get("duration").isJsonNull()
                    ? obj.get("duration").getAsLong()
                    : -1L;
            long diff = (targetSec > 0 && dur > 0) ? Math.abs(targetSec - dur) : 12L;

            String candAlbum = obj.has("albumName") && !obj.get("albumName").isJsonNull()
                    ? obj.get("albumName").getAsString().trim().toLowerCase(Locale.ROOT)
                    : "";
            boolean albumMatch = !normAlbum.isEmpty() && normAlbum.equals(candAlbum);

            // Lower score is better; penalize duration mismatch heavily (intro/outro edits!)
            double score = diff - (albumMatch ? 3.5 : 0.0);

            boolean hasSynced = obj.has("syncedLyrics") && !obj.get("syncedLyrics").isJsonNull()
                    && !obj.get("syncedLyrics").getAsString().isBlank();
            boolean hasPlain = obj.has("plainLyrics") && !obj.get("plainLyrics").isJsonNull()
                    && !obj.get("plainLyrics").getAsString().isBlank();

            if (hasSynced && score < bestSyncedScore) {
                bestSyncedScore = score;
                bestSynced = obj;
            } else if (hasPlain && score < bestPlainScore) {
                bestPlainScore = score;
                bestPlain = obj;
            }
        }

        if (bestSynced != null) {
            return extractLyricsFromJson(bestSynced, durationMs);
        }
        if (bestPlain != null) {
            return extractLyricsFromJson(bestPlain, durationMs);
        }
        return null;
    }

    private HttpResponse<String> sendGet(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Lrclib-Client", "SpotifyLyricsMod/2.0.0 (Minecraft 26.3)")
                .GET()
                .timeout(Duration.ofSeconds(8))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private LyricsResult extractLyricsFromJson(JsonObject json, long trackDurationMs) {
        if (json.has("syncedLyrics") && !json.get("syncedLyrics").isJsonNull()) {
            String lrc = json.get("syncedLyrics").getAsString();
            if (!lrc.isBlank()) {
                List<LyricLine> lines = parseLrc(lrc);
                if (!lines.isEmpty()) {
                    return new LyricsResult(lines, true);
                }
            }
        }
        if (json.has("plainLyrics") && !json.get("plainLyrics").isJsonNull()) {
            String plain = json.get("plainLyrics").getAsString();
            if (!plain.isBlank()) {
                return new LyricsResult(parsePlain(plain, trackDurationMs), false);
            }
        }
        return LyricsResult.EMPTY;
    }

    private List<LyricLine> parseLrc(String lrc) {
        long lrcOffsetMs = 0L;
        List<LyricLine> rawLines = new ArrayList<>();

        for (String raw : lrc.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || !line.startsWith("[")) {
                continue;
            }
            Matcher offsetMatcher = LRC_OFFSET_TAG.matcher(line);
            if (offsetMatcher.matches()) {
                try {
                    lrcOffsetMs = Long.parseLong(offsetMatcher.group(1));
                } catch (NumberFormatException ignored) {}
                continue;
            }

            int close = line.indexOf(']');
            if (close <= 0) {
                continue;
            }
            String tag = line.substring(1, close);
            long ms = LyricLine.parseTimestamp(tag);
            if (ms < 0) {
                continue;
            }
            String text = line.substring(close + 1).trim();
            rawLines.add(LyricLine.fromLrcContent(ms, text));
        }

        if (lrcOffsetMs != 0L && !rawLines.isEmpty()) {
            List<LyricLine> shifted = new ArrayList<>(rawLines.size());
            for (LyricLine line : rawLines) {
                // Standard LRC spec: positive [offset:+ms] makes lyrics appear earlier
                long adj = Math.max(0L, line.startMs() - lrcOffsetMs);
                shifted.add(new LyricLine(adj, line.text(), line.words()));
            }
            rawLines = shifted;
        }

        rawLines.sort(Comparator.comparingLong(LyricLine::startMs));
        return rawLines;
    }

    /**
     * Fallback when only unsynced plain lyrics exist: reserves an intro/outro margin
     * and distributes lines across the remaining track duration instead of starting at 0ms.
     */
    private List<LyricLine> parsePlain(String plain, long durationMs) {
        List<String> nonEmpty = new ArrayList<>();
        for (String line : plain.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                nonEmpty.add(trimmed);
            }
        }
        if (nonEmpty.isEmpty()) {
            return Collections.emptyList();
        }

        long introMs;
        long stepMs;
        if (durationMs > 30_000L) {
            introMs = Math.clamp(Math.round(durationMs * 0.11), 6_000L, 18_000L);
            long outroMs = Math.clamp(Math.round(durationMs * 0.08), 4_000L, 14_000L);
            long usable = Math.max(nonEmpty.size() * 2_000L, durationMs - introMs - outroMs);
            stepMs = Math.clamp(usable / nonEmpty.size(), 2_200L, 6_000L);
        } else {
            introMs = 4_000L;
            stepMs = 3_800L;
        }

        List<LyricLine> result = new ArrayList<>(nonEmpty.size());
        long t = introMs;
        for (String line : nonEmpty) {
            result.add(new LyricLine(t, line));
            t += stepMs;
        }
        return result;
    }

    private static String primaryArtist(String artist) {
        if (artist == null) return "";
        int comma = artist.indexOf(',');
        return (comma > 0 ? artist.substring(0, comma) : artist).trim();
    }

    private static String cleanTitle(String title) {
        if (title == null) return "";
        return TITLE_SUFFIX_NOISE.matcher(title).replaceAll("").trim();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    public static int findCurrentIndex(List<LyricLine> lines, long progressMs) {
        if (lines == null || lines.isEmpty()) return -1;
        int current = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startMs() <= progressMs) {
                current = i;
            } else {
                break;
            }
        }
        return current;
    }

    public static LyricLine findCurrentLine(List<LyricLine> lines, long progressMs) {
        int idx = findCurrentIndex(lines, progressMs);
        return idx >= 0 ? lines.get(idx) : null;
    }

    public static LyricLine findNextLine(List<LyricLine> lines, long progressMs) {
        int idx = findCurrentIndex(lines, progressMs);
        if (idx >= 0 && idx + 1 < lines.size()) {
            for (int j = idx + 1; j < lines.size(); j++) {
                if (!lines.get(j).text().isBlank()) {
                    return lines.get(j);
                }
            }
        }
        return null;
    }
}
