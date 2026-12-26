package com.fongmi.download;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.media3.exoplayer.offline.Download;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Process-wide transfer speed sampler shared by all download screens. It runs a single main-thread
 * ticker only while at least one visible screen is subscribed and delivers one snapshot containing
 * both the manager-wide total and per-download rates.
 */
final class OfflineSpeedMonitor {

    interface Listener {
        void onTransferSpeed(TransferSpeedSampler.Snapshot snapshot);
    }

    private static final long SAMPLE_INTERVAL_MS = 1000L;
    private static final OfflineSpeedMonitor INSTANCE = new OfflineSpeedMonitor();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final TransferSpeedSampler sampler = new TransferSpeedSampler();
    private final Map<Listener, OfflineDownloads> listeners = new LinkedHashMap<>();
    private final Runnable ticker = this::tick;

    private TransferSpeedSampler.Snapshot latest = TransferSpeedSampler.Snapshot.empty();

    private OfflineSpeedMonitor() {
    }

    static OfflineSpeedMonitor get() {
        return INSTANCE;
    }

    static TransferSpeedSampler.Snapshot emptySnapshot() {
        return TransferSpeedSampler.Snapshot.empty();
    }

    void addListener(OfflineDownloads downloads, Listener listener) {
        if (listener == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(() -> addListener(downloads, listener));
            return;
        }
        boolean wasEmpty = listeners.isEmpty();
        listeners.put(listener, downloads);
        if (wasEmpty) {
            main.removeCallbacks(ticker);
            sampler.reset();
            latest = TransferSpeedSampler.Snapshot.empty();
            tick();
        } else {
            listener.onTransferSpeed(latest);
        }
    }

    void removeListener(Listener listener) {
        if (listener == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(() -> removeListener(listener));
            return;
        }
        listeners.remove(listener);
        if (!listeners.isEmpty()) return;
        main.removeCallbacks(ticker);
        sampler.reset();
        latest = TransferSpeedSampler.Snapshot.empty();
    }

    private void tick() {
        if (listeners.isEmpty()) return;
        OfflineDownloads downloads = null;
        for (OfflineDownloads candidate : listeners.values()) {
            if (candidate != null) {
                downloads = candidate;
                break;
            }
        }
        Map<String, Long> activeBytes = new HashMap<>();
        if (downloads != null) {
            try {
                for (Download record : downloads.manager().getCurrentDownloads()) {
                    if (record == null || record.request == null) continue;
                    if (record.state != Download.STATE_DOWNLOADING) continue;
                    activeBytes.put(record.request.id, record.getBytesDownloaded());
                }
            } catch (RuntimeException ignored) {
                // Keep serving zero instead of crashing a title bar if the manager is unavailable.
            }
        }
        latest = sampler.sample(activeBytes, SystemClock.elapsedRealtime());
        List<Listener> subscribers = new ArrayList<>(listeners.keySet());
        for (Listener listener : subscribers) {
            if (!listeners.containsKey(listener)) continue;
            try {
                listener.onTransferSpeed(latest);
            } catch (RuntimeException ignored) {
                // One screen must not stop the shared sampler for the other screens.
            }
        }
        if (listeners.isEmpty()) return;
        main.postDelayed(ticker, SAMPLE_INTERVAL_MS);
    }
}
