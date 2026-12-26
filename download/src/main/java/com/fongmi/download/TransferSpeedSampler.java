package com.fongmi.download;

import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure, clock-injected sampler that derives aggregate and per-download byte rates from one
 * snapshot of active download counters. Callers pass monotonic elapsed-realtime milliseconds.
 */
final class TransferSpeedSampler {

    static final class Snapshot {
        private static final Snapshot EMPTY = new Snapshot(0d, Collections.emptyMap());

        private final double totalBytesPerSecond;
        private final Map<String, Double> rates;

        private Snapshot(double totalBytesPerSecond, Map<String, Double> rates) {
            this.totalBytesPerSecond = totalBytesPerSecond;
            this.rates = rates;
        }

        static Snapshot empty() {
            return EMPTY;
        }

        double totalBytesPerSecond() {
            return totalBytesPerSecond;
        }

        double bytesPerSecond(String id) {
            if (id == null) return 0d;
            Double rate = rates.get(id);
            return rate == null ? 0d : rate;
        }

        Map<String, Double> rates() {
            return rates;
        }
    }

    private final Map<String, Long> lastBytes = new HashMap<>();
    private long lastSampleAt = -1L;

    /**
     * Samples the current active counters. Newly active downloads, downloads that disappeared or
     * paused, and counters that decreased are rebased at their current byte count so the next
     * sample reports a real rate without a spike or negative delta.
     */
    Snapshot sample(Map<String, Long> activeBytes, long nowMillis) {
        Map<String, Long> current = new HashMap<>();
        if (activeBytes != null) {
            for (Map.Entry<String, Long> entry : activeBytes.entrySet()) {
                if (entry.getKey() == null) continue;
                Long value = entry.getValue();
                current.put(entry.getKey(), value == null ? 0L : Math.max(0L, value));
            }
        }
        // First sample, duplicate timestamp, or a non-monotonic clock: establish a fresh baseline.
        if (lastSampleAt < 0L || nowMillis <= lastSampleAt) {
            lastBytes.clear();
            lastBytes.putAll(current);
            lastSampleAt = nowMillis;
            return Snapshot.empty();
        }
        long elapsed = nowMillis - lastSampleAt;
        Map<String, Double> rates = new HashMap<>();
        double total = 0d;
        for (Map.Entry<String, Long> entry : current.entrySet()) {
            String id = entry.getKey();
            long bytes = entry.getValue();
            Long previous = lastBytes.get(id);
            double rate;
            if (previous == null || bytes < previous) {
                rate = 0d;
            } else {
                rate = (bytes - previous) * 1000d / elapsed;
            }
            rates.put(id, rate);
            total += rate;
        }
        lastBytes.clear();
        lastBytes.putAll(current);
        lastSampleAt = nowMillis;
        return new Snapshot(total, Collections.unmodifiableMap(rates));
    }

    void reset() {
        lastBytes.clear();
        lastSampleAt = -1L;
    }

    static String formatSpeed(double bytesPerSecond) {
        if (bytesPerSecond >= 1024 * 1024) {
            return String.format(Locale.getDefault(), "%.1f MB/s", bytesPerSecond / (1024d * 1024d));
        }
        if (bytesPerSecond >= 1024) {
            return String.format(Locale.getDefault(), "%.0f KB/s", bytesPerSecond / 1024d);
        }
        return "0 MB/s";
    }
}
