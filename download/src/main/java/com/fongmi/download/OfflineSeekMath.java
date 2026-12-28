package com.fongmi.download;

import java.util.Locale;

/** Pure value calculations for the offline player's horizontal seek gestures. */
final class OfflineSeekMath {

    /** Portrait keeps the online player's per-pixel horizontal seek sensitivity. */
    static final long PORTRAIT_MS_PER_PIXEL = 50L;
    /** In landscape, dragging one quarter of the effective width seeks two minutes. */
    static final long LANDSCAPE_QUARTER_WIDTH_MS = 120_000L;
    static final long LANDSCAPE_FULL_WIDTH_MS = LANDSCAPE_QUARTER_WIDTH_MS * 4L;

    private OfflineSeekMath() {
    }

    static long portraitDeltaMs(float displacementX) {
        if (!Float.isFinite(displacementX)) return 0L;
        return Math.round((double) displacementX * PORTRAIT_MS_PER_PIXEL);
    }

    /**
     * Maps a horizontal displacement to a seek delta using the effective landscape gesture/video
     * width so the same drag fraction always produces the same delta across resolutions.
     */
    static long landscapeDeltaMs(float displacementX, int effectiveWidth) {
        if (effectiveWidth <= 0 || !Float.isFinite(displacementX)) return 0L;
        double delta = (double) displacementX / effectiveWidth * LANDSCAPE_FULL_WIDTH_MS;
        if (!Double.isFinite(delta)) return displacementX > 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
        return Math.round(delta);
    }

    /** Clamps the requested target inclusively to [0, duration]. */
    static long targetMs(long startMs, long deltaMs, long durationMs) {
        if (durationMs <= 0L) return 0L;
        long raw = safeAdd(startMs, deltaMs);
        if (raw < 0L) return 0L;
        if (raw > durationMs) return durationMs;
        return raw;
    }

    /** The offset actually applied after clamping, relative to the drag start position. */
    static long actualOffsetMs(long startMs, long targetMs) {
        return safeSubtract(targetMs, startMs);
    }

    /** Formats an offset with an explicit sign, e.g. +02:00 or -00:10. */
    static String offsetLabel(long offsetMs) {
        long absolute = offsetMs == Long.MIN_VALUE ? Long.MAX_VALUE : Math.abs(offsetMs);
        long totalSeconds = absolute / 1000L;
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        String value = hours > 0
                ? String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
                : String.format(Locale.US, "%02d:%02d", minutes, seconds);
        return (offsetMs < 0L ? "-" : "+") + value;
    }

    private static long safeAdd(long left, long right) {
        if (right > 0L && left > Long.MAX_VALUE - right) return Long.MAX_VALUE;
        if (right < 0L && left < Long.MIN_VALUE - right) return Long.MIN_VALUE;
        return left + right;
    }

    private static long safeSubtract(long left, long right) {
        if (right < 0L && left > Long.MAX_VALUE + right) return Long.MAX_VALUE;
        if (right > 0L && left < Long.MIN_VALUE + right) return Long.MIN_VALUE;
        return left - right;
    }
}
