package com.goldenflower.spotifylyrics.spotify;

import java.util.Objects;

/**
 * Immutable snapshot of the currently playing Spotify track.
 */
public record TrackInfo(
        String id,
        String title,
        String artist,
        String album,
        long durationMs,
        long progressMs,
        boolean isPlaying,
        long capturedAtMs
) {
    /**
     * Checks whether two snapshots represent the same track ID.
     */
    public boolean sameTrack(TrackInfo other) {
        return other != null && Objects.equals(id, other.id);
    }

    /**
     * Returns interpolated playback progress at the current wall-clock time.
     */
    public long estimatedProgressMs() {
        if (!isPlaying) {
            return Math.max(0L, progressMs);
        }
        long elapsed = Math.max(0L, System.currentTimeMillis() - capturedAtMs);
        long estimated = progressMs + elapsed;
        return durationMs > 0 ? Math.min(estimated, durationMs) : estimated;
    }

    public String displayLine() {
        return "\u266B " + artist + " \u2014 " + title;
    }
}
