package com.goldenflower.spotifylyrics.lyrics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single lyric line with timestamp (ms) and per-word relative timings for kinetic animation.
 */
public record LyricLine(
        long startMs,
        String text,
        List<WordSlice> words
) {
    private static final Pattern INLINE_WORD_TIME = Pattern.compile("<(\\d{1,3}:\\d{2}(?:\\.\\d{1,3})?)>");

    public record WordSlice(String word, float startFraction, float endFraction, long exactOffsetMs) {}

    public LyricLine(long startMs, String text) {
        this(startMs, text, buildDefaultWords(text));
    }

    /**
     * Builds a LyricLine from raw LRC body that may contain enhanced word timestamps {@code <mm:ss.xx>}.
     */
    public static LyricLine fromLrcContent(long lineStartMs, String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return new LyricLine(lineStartMs, "", Collections.emptyList());
        }
        Matcher m = INLINE_WORD_TIME.matcher(rawText);
        if (!m.find()) {
            String clean = rawText.trim();
            return new LyricLine(lineStartMs, clean, buildDefaultWords(clean));
        }

        // Parse enhanced LRC word tags
        m.reset();
        List<Long> tagTimes = new ArrayList<>();
        List<String> segments = new ArrayList<>();
        int lastEnd = 0;
        while (m.find()) {
            String before = rawText.substring(lastEnd, m.start()).trim();
            if (!before.isEmpty() && tagTimes.isEmpty()) {
                // Text before first inline tag starts at lineStartMs
                tagTimes.add(lineStartMs);
                segments.add(before);
            } else if (!before.isEmpty() && !segments.isEmpty()) {
                // Append to previous segment
                int idx = segments.size() - 1;
                segments.set(idx, (segments.get(idx) + " " + before).trim());
            }
            long ms = parseTimestamp(m.group(1));
            tagTimes.add(ms >= 0 ? ms : lineStartMs);
            segments.add("");
            lastEnd = m.end();
        }
        String tail = rawText.substring(lastEnd).trim();
        if (!tail.isEmpty() && !segments.isEmpty()) {
            int idx = segments.size() - 1;
            segments.set(idx, (segments.get(idx) + " " + tail).trim());
        }

        StringBuilder fullText = new StringBuilder();
        List<WordSlice> slices = new ArrayList<>();
        for (int i = 0; i < segments.size(); i++) {
            String seg = segments.get(i).trim();
            if (seg.isEmpty()) continue;
            long startOffset = Math.max(0L, tagTimes.get(i) - lineStartMs);
            for (String token : seg.split("\\s+")) {
                if (token.isEmpty()) continue;
                if (!fullText.isEmpty()) fullText.append(' ');
                fullText.append(token);
                slices.add(new WordSlice(token, 0f, 1f, startOffset));
            }
        }
        if (slices.isEmpty()) {
            String clean = INLINE_WORD_TIME.matcher(rawText).replaceAll("").trim();
            return new LyricLine(lineStartMs, clean, buildDefaultWords(clean));
        }

        // Normalize fractions across exact offsets when available
        long maxOffset = Math.max(400L, slices.getLast().exactOffsetMs() + 350L);
        List<WordSlice> normalized = new ArrayList<>(slices.size());
        for (int i = 0; i < slices.size(); i++) {
            WordSlice cur = slices.get(i);
            long nextOff = (i + 1 < slices.size())
                    ? Math.max(cur.exactOffsetMs() + 120L, slices.get(i + 1).exactOffsetMs())
                    : maxOffset;
            float sFrac = Math.clamp((float) cur.exactOffsetMs() / maxOffset, 0f, 0.98f);
            float eFrac = Math.clamp((float) nextOff / maxOffset, sFrac + 0.02f, 1f);
            normalized.add(new WordSlice(cur.word(), sFrac, eFrac, cur.exactOffsetMs()));
        }
        return new LyricLine(lineStartMs, fullText.toString(), Collections.unmodifiableList(normalized));
    }

    private static List<WordSlice> buildDefaultWords(String text) {
        if (text == null || text.isBlank()) {
            return Collections.emptyList();
        }
        String[] tokens = text.trim().split("\\s+");
        if (tokens.length == 0) {
            return Collections.emptyList();
        }
        double[] weights = new double[tokens.length];
        double totalWeight = 0.0;
        for (int i = 0; i < tokens.length; i++) {
            // Base weight + character length so short words don't flicker past instantaneously
            double w = 1.6 + Math.min(10, tokens[i].length()) * 0.65;
            if (tokens[i].endsWith(",") || tokens[i].endsWith(";") || tokens[i].endsWith("—")) {
                w += 0.9;
            }
            weights[i] = w;
            totalWeight += w;
        }

        List<WordSlice> result = new ArrayList<>(tokens.length);
        double acc = 0.0;
        for (int i = 0; i < tokens.length; i++) {
            float startFrac = (float) (acc / totalWeight);
            acc += weights[i];
            float endFrac = (float) (acc / totalWeight);
            result.add(new WordSlice(tokens[i], startFrac, endFrac, -1L));
        }
        return Collections.unmodifiableList(result);
    }

    public static long parseTimestamp(String ts) {
        try {
            String[] parts = ts.split(":");
            if (parts.length < 2) return -1L;
            int min = Integer.parseInt(parts[0].trim());
            double sec = Double.parseDouble(parts[1].trim());
            return (long) (min * 60_000L + sec * 1000.0);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }
}
