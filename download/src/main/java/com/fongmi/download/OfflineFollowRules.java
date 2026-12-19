package com.fongmi.download;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure follow-series rules: new episode detection, frequency timing and status derivation.
 * No Android or media3 types belong here so the rules stay deterministic and unit-testable.
 */
public final class OfflineFollowRules {

    public static final int DEFAULT_FREQUENCY_HOURS = 6;
    public static final int[] FREQUENCY_HOURS = {6, 12, 24};

    private OfflineFollowRules() {
    }

    /** One episode keyed by its source episode id. */
    public record Episode(String key, String name) {

        public Episode {
            key = clean(key);
            name = clean(name);
        }
    }

    /** Neutral download state of one episode that was added by a follow check. */
    public enum DownloadState {
        PENDING, ACTIVE, PAUSED, COMPLETED, FAILED, SKIPPED
    }

    public record AddedState(String id, String name, DownloadState state, float percent) {

        public AddedState {
            id = clean(id);
            name = clean(name);
            percent = Float.isFinite(percent) ? Math.max(0f, Math.min(100f, percent)) : 0f;
        }
    }

    public enum Kind {
        DOWNLOADING, UP_TO_DATE, PAUSED, FAILED, DOWNLOAD_FAILED
    }

    /**
     * Derived display status of one follow.
     *
     * @param episodeName name of the episode being downloaded or the latest known episode
     * @param percent     download progress 0..100 while {@link Kind#DOWNLOADING}
     * @param newTag      whether the row shows the "new episodes" tag
     * @param lastAddedName most recent episode added by an earlier check and now completed
     */
    public record Status(Kind kind, String episodeName, int percent, boolean newTag,
                         @Nullable String lastAddedName) {
    }

    public static int normalizeFrequency(int hours) {
        for (int allowed : FREQUENCY_HOURS) {
            if (allowed == hours) return hours;
        }
        return DEFAULT_FREQUENCY_HOURS;
    }

    public static long frequencyMillis(int hours) {
        return normalizeFrequency(hours) * 3_600_000L;
    }

    public static long nextCheckAt(OfflineFollowStore.Follow follow) {
        long last = follow.lastCheckAt();
        long base = last > 0 ? last : follow.createdAt();
        return base + frequencyMillis(follow.frequencyHours());
    }

    public static boolean isDue(OfflineFollowStore.Follow follow, long now) {
        return follow.autoCheck() && (follow.lastCheckAt() <= 0 || now >= nextCheckAt(follow));
    }

    /**
     * Episodes in {@code fetched} that were not part of {@code known}. An episode counts as known
     * when either its source id or its normalized display name matches a known episode, so a source
     * that rotates signed episode ids does not make the whole series look new.
     */
    public static List<Episode> newEpisodes(List<Episode> fetched, List<Episode> known) {
        Set<String> keys = new HashSet<>();
        Set<String> names = new HashSet<>();
        if (known != null) {
            for (Episode episode : known) {
                if (episode == null) continue;
                if (!episode.key().isEmpty()) keys.add(episode.key());
                String name = normalizeName(episode.name());
                if (!name.isEmpty()) names.add(name);
            }
        }
        List<Episode> result = new ArrayList<>();
        if (fetched == null) return result;
        Set<String> seenKeys = new HashSet<>();
        for (Episode episode : fetched) {
            if (episode == null || episode.key().isEmpty()) continue;
            if (!seenKeys.add(episode.key())) continue;
            String name = normalizeName(episode.name());
            if (keys.contains(episode.key())) continue;
            if (!name.isEmpty() && names.contains(name)) continue;
            result.add(episode);
        }
        return result;
    }

    /**
     * Latest episode of a list: the highest parsed episode number when any episode is numbered,
     * otherwise the last list entry. Returns its display name (or key when the name is empty).
     */
    public static String latestName(List<Episode> episodes) {
        if (episodes == null || episodes.isEmpty()) return "";
        int bestIndex = -1;
        int bestNumber = -1;
        for (int i = 0; i < episodes.size(); i++) {
            Episode episode = episodes.get(i);
            if (episode == null) continue;
            int number = episodeNumber(episode.name());
            if (number >= 0 && number >= bestNumber) {
                bestNumber = number;
                bestIndex = i;
            }
        }
        Episode picked = episodes.get(bestIndex >= 0 ? bestIndex : lastNonNullIndex(episodes));
        if (picked == null) return "";
        return picked.name().isEmpty() ? picked.key() : picked.name();
    }

    public static int episodeNumber(String title) {
        return OfflineEpisodeOrder.episodeNumber(title);
    }

    /** Next numeric episode label after {@code latestName}, or -1 when no number is present. */
    public static int nextEpisodeNumber(String latestName) {
        int number = episodeNumber(latestName);
        return number < 0 ? -1 : number + 1;
    }

    public static Status status(OfflineFollowStore.Follow follow, List<AddedState> lastAddedStates) {
        String latest = displayName(follow.latestName(), follow.title());
        List<AddedState> states = lastAddedStates == null ? List.of() : lastAddedStates;
        if (!follow.autoCheck()) {
            return new Status(Kind.PAUSED, latest, 0, false, null);
        }
        if (follow.lastError() != null) {
            return new Status(Kind.FAILED, latest, 0, false, null);
        }
        AddedState active = null;
        AddedState pending = null;
        AddedState paused = null;
        AddedState failed = null;
        AddedState completed = null;
        for (AddedState state : states) {
            if (state == null) continue;
            switch (state.state()) {
                case ACTIVE -> {
                    if (active == null) active = state;
                }
                case PENDING -> {
                    if (pending == null) pending = state;
                }
                case PAUSED -> {
                    if (paused == null) paused = state;
                }
                case FAILED, SKIPPED -> {
                    if (failed == null) failed = state;
                }
                case COMPLETED -> {
                    if (completed == null) completed = state;
                }
            }
        }
        AddedState downloading = active != null ? active : pending != null ? pending : paused;
        if (downloading != null) {
            int percent = Math.round(downloading.percent());
            return new Status(Kind.DOWNLOADING, displayName(downloading.name(), latest), percent, true, null);
        }
        if (failed != null) {
            return new Status(Kind.DOWNLOAD_FAILED, displayName(failed.name(), latest), 0, false, null);
        }
        return new Status(Kind.UP_TO_DATE, latest, 0, false, completed == null ? null : completed.name());
    }

    private static String displayName(@Nullable String name, String fallback) {
        String cleaned = clean(name);
        if (!cleaned.isEmpty()) return cleaned;
        return fallback == null ? "" : fallback;
    }

    public static String normalizeName(@Nullable String name) {
        return clean(name).toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }

    private static int lastNonNullIndex(List<Episode> episodes) {
        for (int i = episodes.size() - 1; i >= 0; i--) {
            if (episodes.get(i) != null) return i;
        }
        return -1;
    }

    private static String clean(@Nullable String value) {
        return value == null ? "" : value.trim();
    }
}
