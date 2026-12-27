package com.fongmi.download;

import androidx.annotation.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure follow-reminder rules: per-episode dedupe, independent home/system delivery flags, series
 * grouping, route choice and stable notification identities. Android code only persists or
 * renders what these rules decide.
 */
public final class OfflineFollowReminderRules {

    private static final int NOTIFICATION_PREFIX = 0x46000000;
    private static final int REQUEST_PREFIX = 0x47000000;
    private static final int MASK = 0x00FFFFFF;

    public enum Route {
        OFFLINE, ONLINE, UNAVAILABLE
    }

    public record SeriesGroup(String followId, String title,
                              List<OfflineFollowReminder> episodes) {

        public SeriesGroup {
            followId = value(followId);
            title = value(title);
            episodes = immutable(episodes);
        }

        public int count() {
            return episodes.size();
        }

        public OfflineFollowReminder latest() {
            return OfflineFollowReminderRules.latest(episodes);
        }
    }

    public record MergeResult(List<OfflineFollowReminder> all,
                              List<OfflineFollowReminder> added) {

        public MergeResult {
            all = immutable(all);
            added = immutable(added);
        }
    }

    private OfflineFollowReminderRules() {
    }

    /**
     * Adds discovered reminders by exact episode id. An existing entry wins and keeps its own
     * home/system delivery flags, so repeated checks or app opens cannot re-trigger an entry point.
     */
    public static MergeResult mergeDiscovered(@Nullable List<OfflineFollowReminder> existing,
                                              @Nullable List<OfflineFollowReminder> discovered) {
        Map<String, OfflineFollowReminder> merged = new LinkedHashMap<>();
        if (existing != null) {
            for (OfflineFollowReminder item : existing) {
                if (item == null) continue;
                OfflineFollowReminder normalized = normalize(item);
                if (normalized == null) continue;
                merged.putIfAbsent(normalized.id(), normalized);
            }
        }
        Map<String, OfflineFollowReminder> additions = new LinkedHashMap<>();
        if (discovered != null) {
            for (OfflineFollowReminder item : discovered) {
                if (item == null) continue;
                OfflineFollowReminder normalized = normalize(item);
                if (normalized == null) continue;
                if (merged.containsKey(normalized.id()) || additions.containsKey(normalized.id())) continue;
                additions.put(normalized.id(), normalized);
            }
        }
        List<OfflineFollowReminder> all = new ArrayList<>(merged.size() + additions.size());
        all.addAll(merged.values());
        all.addAll(additions.values());
        return new MergeResult(all, new ArrayList<>(additions.values()));
    }

    public static List<OfflineFollowReminder> pendingHome(@Nullable List<OfflineFollowReminder> values) {
        return pending(values, true);
    }

    public static List<OfflineFollowReminder> pendingSystem(@Nullable List<OfflineFollowReminder> values) {
        return pending(values, false);
    }

    private static List<OfflineFollowReminder> pending(@Nullable List<OfflineFollowReminder> values,
                                                       boolean home) {
        if (values == null || values.isEmpty()) return List.of();
        List<OfflineFollowReminder> result = new ArrayList<>();
        for (OfflineFollowReminder item : values) {
            if (item == null || !item.hasId()) continue;
            if (home ? item.homePending() : item.systemPending()) result.add(item);
        }
        return List.copyOf(result);
    }

    /** Marks only the named entries delivered for one entry point, leaving the other flag intact. */
    public static List<OfflineFollowReminder> markDelivered(@Nullable List<OfflineFollowReminder> values,
                                                            @Nullable List<String> ids, boolean home) {
        if (values == null || values.isEmpty()) return List.of();
        Map<String, Boolean> wanted = new LinkedHashMap<>();
        if (ids != null) {
            for (String id : ids) {
                String key = value(id);
                if (!key.isEmpty()) wanted.put(key, Boolean.TRUE);
            }
        }
        List<OfflineFollowReminder> result = new ArrayList<>(values.size());
        for (OfflineFollowReminder item : values) {
            if (item == null) continue;
            OfflineFollowReminder normalized = normalize(item);
            if (normalized == null) continue;
            if (wanted.containsKey(normalized.id())) {
                normalized = home ? normalized.withHomeDelivered() : normalized.withSystemDelivered();
            }
            result.add(normalized);
        }
        return List.copyOf(result);
    }

    public static List<SeriesGroup> groupBySeries(@Nullable List<OfflineFollowReminder> values) {
        if (values == null || values.isEmpty()) return List.of();
        Map<String, List<OfflineFollowReminder>> grouped = new LinkedHashMap<>();
        Map<String, String> titles = new LinkedHashMap<>();
        for (OfflineFollowReminder item : values) {
            if (item == null) continue;
            OfflineFollowReminder normalized = normalize(item);
            if (normalized == null) continue;
            String followId = normalized.followId().isEmpty() ? normalized.id() : normalized.followId();
            grouped.computeIfAbsent(followId, ignored -> new ArrayList<>()).add(normalized);
            if (!normalized.title().isEmpty()) titles.putIfAbsent(followId, normalized.title());
        }
        List<SeriesGroup> result = new ArrayList<>(grouped.size());
        for (Map.Entry<String, List<OfflineFollowReminder>> entry : grouped.entrySet()) {
            result.add(new SeriesGroup(entry.getKey(), titles.getOrDefault(entry.getKey(), ""),
                    entry.getValue()));
        }
        return List.copyOf(result);
    }

    /**
     * Chooses the newest episode of a group. Numbered episode names pick the highest number, then
     * list order breaks ties; unnumbered lists use the last discovered entry.
     */
    public static OfflineFollowReminder latest(@Nullable List<OfflineFollowReminder> episodes) {
        if (episodes == null || episodes.isEmpty()) return null;
        OfflineFollowReminder best = null;
        int bestNumber = -1;
        for (OfflineFollowReminder item : episodes) {
            if (item == null) continue;
            int number = OfflineFollowRules.episodeNumber(item.episodeName());
            if (best == null || number >= bestNumber) {
                best = item;
                bestNumber = number;
            }
        }
        return best;
    }

    /**
     * Decides where tapping a reminder goes. A completed exact download always wins, even if the
     * source changed afterwards. Otherwise the host may open online only when the reminder carries
     * safe identity and still belongs to the current subscription fingerprint.
     */
    public static Route route(@Nullable OfflineFollowReminder reminder,
                              @Nullable String completedDownloadId, boolean hostAvailable,
                              @Nullable String currentSubscriptionFingerprint) {
        return route(reminder, completedDownloadId, false, hostAvailable, currentSubscriptionFingerprint);
    }

    /**
     * Same routing decision with an explicit delete tombstone. A tombstoned download is never
     * treated as completed offline, even if its old media3 record still says completed; the tap
     * may still use the online route only when the current source still matches.
     */
    public static Route route(@Nullable OfflineFollowReminder reminder,
                              @Nullable String completedDownloadId, boolean completedRemoved,
                              boolean hostAvailable,
                              @Nullable String currentSubscriptionFingerprint) {
        if (reminder == null || !reminder.hasId()) return Route.UNAVAILABLE;
        String completed = value(completedDownloadId);
        if (!completedRemoved && !completed.isEmpty() && completed.equals(reminder.id())) {
            return Route.OFFLINE;
        }
        if (!hostAvailable || !reminder.routableOnline()) return Route.UNAVAILABLE;
        String current = value(currentSubscriptionFingerprint);
        if (current.isEmpty() || !current.equals(reminder.subscriptionFingerprint())) {
            return Route.UNAVAILABLE;
        }
        return Route.ONLINE;
    }

    public static boolean sameSubscription(@Nullable OfflineFollowReminder reminder,
                                           @Nullable String currentSubscriptionFingerprint) {
        if (reminder == null) return false;
        String current = value(currentSubscriptionFingerprint);
        return !current.isEmpty() && current.equals(reminder.subscriptionFingerprint());
    }

    /** Stable notification id derived from the opaque download id, outside the download range. */
    public static int notificationId(@Nullable String reminderId) {
        String id = value(reminderId);
        if (id.isEmpty()) return 0;
        return NOTIFICATION_PREFIX | (hash(id) & MASK);
    }

    /** Stable PendingIntent request code per reminder, so two notices never overwrite each other. */
    public static int pendingIntentRequestCode(@Nullable String reminderId) {
        String id = value(reminderId);
        if (id.isEmpty()) return 0;
        return REQUEST_PREFIX | (hash(id) & MASK);
    }

    private static int hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return ((digest[0] & 0xff) << 24)
                    | ((digest[1] & 0xff) << 16)
                    | ((digest[2] & 0xff) << 8)
                    | (digest[3] & 0xff);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    @Nullable
    private static OfflineFollowReminder normalize(OfflineFollowReminder item) {
        if (item == null || item.id().isEmpty()) return null;
        return item;
    }

    private static List<OfflineFollowReminder> immutable(@Nullable List<OfflineFollowReminder> values) {
        if (values == null || values.isEmpty()) return List.of();
        List<OfflineFollowReminder> copy = new ArrayList<>(values.size());
        for (OfflineFollowReminder item : values) {
            if (item != null && item.hasId()) copy.add(item);
        }
        return Collections.unmodifiableList(copy);
    }

    private static String value(@Nullable String value) {
        return value == null ? "" : value.trim();
    }
}
