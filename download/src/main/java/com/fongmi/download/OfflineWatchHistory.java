package com.fongmi.download;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import java.util.Collection;
import java.util.Locale;
import java.util.function.Predicate;

final class OfflineWatchHistory {

    record EpisodeProgress(OfflineSeriesStore.Episode episode, Progress progress) {}

    record Progress(long positionMs, long durationMs, long updatedAt, boolean finished) {
        long resumePosition() {
            return finished ? 0 : positionMs;
        }

        CharSequence label(Context context) {
            if (finished) return context.getString(R.string.offline_watch_finished);
            String position = formatTime(positionMs);
            return durationMs > 0
                    ? context.getString(R.string.offline_watch_progress, position, formatTime(durationMs))
                    : context.getString(R.string.offline_watch_position, position);
        }

        int playLabel() {
            return finished ? R.string.offline_watch_replay
                    : positionMs > 0 ? R.string.offline_watch_resume : R.string.downloads_action_play;
        }
    }

    private final SharedPreferences preferences;

    OfflineWatchHistory(Context context) {
        preferences = context.getSharedPreferences("offline_watch_history", Context.MODE_PRIVATE);
    }

    @Nullable
    Progress get(String id) {
        String value = preferences.getString(id, null);
        if (value == null) return null;
        String[] fields = value.split(",", -1);
        if (fields.length != 4) return null;
        try {
            return new Progress(Long.parseLong(fields[0]), Long.parseLong(fields[1]),
                    Long.parseLong(fields[2]), Boolean.parseBoolean(fields[3]));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    long resumePosition(String id) {
        Progress saved = get(id);
        return saved == null ? 0 : saved.resumePosition();
    }

    @Nullable
    EpisodeProgress latestEpisode(Iterable<OfflineSeriesStore.Episode> episodes,
                                  Predicate<String> playable, boolean resumableOnly) {
        EpisodeProgress latest = null;
        for (OfflineSeriesStore.Episode episode : episodes) {
            Progress candidate = get(episode.id());
            if (candidate == null || (resumableOnly && candidate.resumePosition() == 0)
                    || !playable.test(episode.id())) continue;
            if (latest == null || candidate.updatedAt() > latest.progress().updatedAt()) {
                latest = new EpisodeProgress(episode, candidate);
            }
        }
        return latest;
    }

    void save(String id, long positionMs, long durationMs, boolean finished, boolean seekToStart) {
        long position = Math.max(0, positionMs);
        Progress previous = get(id);
        if (!finished && position == 0 && (!seekToStart || previous == null || previous.finished())) return;
        long duration = durationMs > 0 ? durationMs : previous == null ? 0 : previous.durationMs();
        if (finished && duration > 0) position = duration;
        if (previous != null && previous.positionMs() == position && previous.durationMs() == duration
                && previous.finished() == finished) return;
        preferences.edit().putString(id, position + "," + duration + ","
                + System.currentTimeMillis() + "," + finished).apply();
    }

    void remove(Collection<String> ids) {
        SharedPreferences.Editor editor = preferences.edit();
        for (String id : ids) editor.remove(id);
        editor.apply();
    }

    void addListener(SharedPreferences.OnSharedPreferenceChangeListener listener) {
        preferences.registerOnSharedPreferenceChangeListener(listener);
    }

    void removeListener(SharedPreferences.OnSharedPreferenceChangeListener listener) {
        preferences.unregisterOnSharedPreferenceChangeListener(listener);
    }

    static String formatTime(long ms) {
        long totalSeconds = Math.max(0, ms) / 1000L;
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        if (hours > 0) return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
        return String.format(Locale.US, "%02d:%02d", minutes, seconds);
    }
}
