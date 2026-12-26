package com.fongmi.download;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Pure selection rules shared by the episode selection sheet and its unit tests. No Android or
 * media3 types belong here so the classification and range rules stay deterministic.
 */
public final class OfflineSelectionRules {

    private OfflineSelectionRules() {
    }

    /** Existing media3 state collapsed to the states that change selection behaviour. */
    public enum RecordState {
        NONE, USABLE, BUSY, REMOVING, FAILED
    }

    /** Stored series episode state; {@code NONE} means the group has no row for the episode. */
    public enum StoreState {
        NONE, PENDING, QUEUED, FAILED, SKIPPED
    }

    /** How one selected episode is counted when the user confirms. */
    public enum Bucket {
        NEW, REMOVED, EXISTING, FAILED, SKIPPED
    }

    public static Bucket classify(RecordState record, StoreState store, boolean removed,
                                  boolean groupPaused, boolean groupPreparing) {
        if (removed) return Bucket.REMOVED;
        if (record == RecordState.FAILED) return Bucket.FAILED;
        if (record == RecordState.USABLE || record == RecordState.BUSY || record == RecordState.REMOVING) {
            return Bucket.EXISTING;
        }
        if (store == StoreState.SKIPPED) return Bucket.SKIPPED;
        if (store == StoreState.FAILED) return Bucket.FAILED;
        if (store == StoreState.QUEUED) return Bucket.EXISTING;
        if (store == StoreState.PENDING && (groupPaused || groupPreparing)) return Bucket.EXISTING;
        return Bucket.NEW;
    }

    /** Only new or explicitly re-approved removed episodes enter the preparation batch. */
    public static boolean shouldPrepare(Bucket bucket) {
        return bucket == Bucket.NEW || bucket == Bucket.REMOVED;
    }

    /**
     * Inclusive index range in list order. Both endpoints must be valid and end must not precede
     * start; same endpoint yields one index. Invalid input yields an empty range.
     */
    public static int[] range(int total, int start, int end) {
        if (total <= 0 || start < 0 || end < 0 || start >= total || end >= total || end < start) {
            return new int[0];
        }
        int[] result = new int[end - start + 1];
        for (int i = 0; i < result.length; i++) result[i] = start + i;
        return result;
    }

    public static boolean endBeforeStart(int start, int end) {
        return start >= 0 && end >= 0 && end < start;
    }

    /**
     * Default end index when the range mode is first opened: the last entry on the current line
     * in displayed list order. Returns -1 for an empty list. A one-entry list stays a singleton
     * regardless of the requested start.
     */
    public static int initialRangeEnd(int total) {
        return total <= 0 ? -1 : total - 1;
    }

    /**
     * Display labels for the episode picker. Unique names stay unchanged; a duplicated name is
     * prefixed with its 1-based list position so the two entries can be told apart.
     */
    public static String[] labels(List<String> names) {
        if (names == null) return new String[0];
        Map<String, Integer> counts = new HashMap<>();
        for (String name : names) {
            String key = name == null ? "" : name;
            counts.put(key, counts.getOrDefault(key, 0) + 1);
        }
        String[] result = new String[names.size()];
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i) == null ? "" : names.get(i);
            result[i] = counts.getOrDefault(name, 0) > 1 ? (i + 1) + " · " + name : name;
        }
        return result;
    }

    public static List<String> dedupeIds(List<String> ids) {
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        if (ids != null) {
            for (String id : ids) {
                if (id != null && !id.trim().isEmpty()) unique.add(id.trim());
            }
        }
        return new ArrayList<>(unique);
    }

    /** The fields that must match before two queued batches for one group may be merged. */
    public record SourceKey(String subscriptionUrl, String siteKey, String lineKey,
                            int qualityPosition, boolean builtin, boolean useParse) {
    }

    public static boolean sameSource(SourceKey first, SourceKey second) {
        return first != null && first.equals(second);
    }
}
