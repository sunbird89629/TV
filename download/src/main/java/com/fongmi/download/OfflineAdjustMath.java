package com.fongmi.download;

/** Pure value calculations for the offline player's brightness/volume drag gestures. */
final class OfflineAdjustMath {

    /** Matches the online player: dragging half the view height covers the full range. */
    static final float SENSITIVITY = 2f;

    private OfflineAdjustMath() {
    }

    static float brightness(float initial, float deltaRatio) {
        return clamp(initial + deltaRatio * SENSITIVITY, 0f, 1f);
    }

    static int volumeIndex(int initial, int max, float deltaRatio) {
        if (max <= 0) return 0;
        long raw = Math.round(initial + (double) deltaRatio * SENSITIVITY * max);
        return (int) clamp(raw, 0, max);
    }

    static int percent(float value) {
        return Math.round(clamp(value, 0f, 1f) * 100f);
    }

    static int volumePercent(int index, int max) {
        if (max <= 0) return 0;
        return Math.round(clamp((float) index / max, 0f, 1f) * 100f);
    }

    private static float clamp(float value, float min, float max) {
        if (Float.isNaN(value)) return min;
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    private static long clamp(long value, long min, long max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }
}
