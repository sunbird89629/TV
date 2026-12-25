package com.fongmi.download;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.fongmi.diagnostics.Diagnostics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs follow checks: fetch the latest episode list on a background thread, then apply the result
 * on the main thread where {@link OfflineSeriesDownloads#startWithResult(Context, OfflineSeriesDownloads.Batch)}
 * must run.
 */
public final class OfflineFollowChecker {

    public enum Result {
        UP_TO_DATE, ADDED, FAILED, ALREADY_CHECKING, NOT_FOLLOWING
    }

    public record Outcome(String followId, String title, Result result, int added,
                          @Nullable OfflineFollowStore.Reason reason) {

        public Outcome {
            followId = followId == null ? "" : followId;
            title = title == null ? "" : title;
        }
    }

    public interface Callback {
        void onOutcome(Outcome outcome);
    }

    public interface AllCallback {
        void onFinished(List<Outcome> outcomes);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<String> CHECKING = ConcurrentHashMap.newKeySet();
    private static final ExecutorService FETCH = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "offline-follow-check");
        thread.setDaemon(true);
        return thread;
    });

    private OfflineFollowChecker() {
    }

    public static boolean isChecking(@Nullable String followId) {
        return followId != null && CHECKING.contains(followId);
    }

    /** Starts one user-initiated check; returns false when it could not start. Callback is main thread. */
    public static boolean check(Context context, @Nullable String followId, @Nullable Callback callback) {
        Context app = application(context);
        if (app == null || followId == null || followId.trim().isEmpty()) return false;
        return startCheck(app, followId.trim(), callback);
    }

    /** Checks every followed series, regardless of the global auto-check switch. */
    public static void checkAll(Context context, @Nullable AllCallback callback) {
        Context app = application(context);
        if (app == null) {
            deliverAll(callback, List.of());
            return;
        }
        List<String> ids = new ArrayList<>();
        try {
            for (OfflineFollowStore.Follow follow : new OfflineFollowStore(app).list()) ids.add(follow.id());
        } catch (RuntimeException ignored) {
            // Nothing to check.
        }
        runSequence(app, ids, 0, new ArrayList<>(), callback);
    }

    /**
     * Checks follows that are due for the fixed 2-hour interval. Honours the global auto-check
     * switch. Runs on the main thread for the due selection; callbacks are main thread.
     */
    public static void runDue(Context context, @Nullable AllCallback callback) {
        Context app = application(context);
        if (app == null) {
            deliverAll(callback, List.of());
            return;
        }
        if (!OfflineDownloadSettings.get(app).followAutoCheck()) {
            deliverAll(callback, List.of());
            return;
        }
        long now = System.currentTimeMillis();
        List<String> ids = new ArrayList<>();
        try {
            for (OfflineFollowStore.Follow follow : new OfflineFollowStore(app).list()) {
                if (OfflineFollowRules.isDue(follow, now) && !CHECKING.contains(follow.id())) {
                    ids.add(follow.id());
                }
            }
        } catch (RuntimeException ignored) {
            // Nothing due.
        }
        if (ids.isEmpty()) {
            deliverAll(callback, List.of());
            return;
        }
        runSequence(app, ids, 0, new ArrayList<>(), callback);
    }

    private static boolean startCheck(Context app, String followId, @Nullable Callback callback) {
        OfflineFollowStore store;
        OfflineFollowStore.Follow follow;
        try {
            store = new OfflineFollowStore(app);
            follow = store.find(followId);
        } catch (RuntimeException error) {
            reportFailure(followId, "", OfflineFollowStore.Reason.NETWORK, error);
            deliver(callback, new Outcome(followId, "", Result.FAILED, 0, OfflineFollowStore.Reason.NETWORK));
            return false;
        }
        if (follow == null) {
            deliver(callback, new Outcome(followId, "", Result.NOT_FOLLOWING, 0, null));
            return false;
        }
        if (!CHECKING.add(followId)) {
            deliver(callback, new Outcome(followId, follow.title(), Result.ALREADY_CHECKING, 0, null));
            return false;
        }
        FollowSource source = OfflineWiring.followSource();
        if (source == null) {
            CHECKING.remove(followId);
            onFetchFinished(app, followId, null, OfflineFollowStore.Reason.SOURCE_CHANGED, null, callback);
            return true;
        }
        FollowSource.Query query = new FollowSource.Query(follow.subscriptionFingerprint(),
                follow.siteKey(), follow.vodId(), follow.lineKey(), follow.builtin());
        try {
            FETCH.execute(() -> {
                FollowSource.Snapshot snapshot = null;
                OfflineFollowStore.Reason reason = null;
                Throwable fetchError = null;
                try {
                    snapshot = source.fetch(query);
                    if (snapshot == null || snapshot.episodes().isEmpty()) {
                        reason = OfflineFollowStore.Reason.SOURCE_UNAVAILABLE;
                    }
                } catch (FollowSource.Failure error) {
                    reason = error.reason();
                    fetchError = error;
                } catch (Throwable error) {
                    reason = OfflineFollowStore.Reason.NETWORK;
                    fetchError = error;
                }
                FollowSource.Snapshot result = snapshot;
                OfflineFollowStore.Reason failure = reason;
                Throwable error = fetchError;
                MAIN.post(() -> onFetchFinished(app, followId, result, failure, error, callback));
            });
        } catch (RuntimeException error) {
            onFetchFinished(app, followId, null, OfflineFollowStore.Reason.NETWORK, error, callback);
            return false;
        }
        return true;
    }

    private static void runSequence(Context app, List<String> ids, int index,
                                    List<Outcome> outcomes, @Nullable AllCallback callback) {
        if (index >= ids.size()) {
            deliverAll(callback, outcomes);
            return;
        }
        String id = ids.get(index);
        startCheck(app, id, outcome -> {
            outcomes.add(outcome);
            runSequence(app, ids, index + 1, outcomes, callback);
        });
    }

    private static void onFetchFinished(Context app, String followId, @Nullable FollowSource.Snapshot snapshot,
                                        @Nullable OfflineFollowStore.Reason failure, @Nullable Throwable failureError,
                                        @Nullable Callback callback) {
        try {
            OfflineFollowStore store = new OfflineFollowStore(app);
            OfflineFollowStore.Follow follow = store.find(followId);
            if (follow == null) {
                deliver(callback, new Outcome(followId, "", Result.NOT_FOLLOWING, 0, null));
                return;
            }
            long now = System.currentTimeMillis();
            if (snapshot == null) {
                OfflineFollowStore.Reason reason = failure == null
                        ? OfflineFollowStore.Reason.NETWORK : failure;
                store.recordFailure(followId, reason, now);
                reportFailure(followId, follow.title(), reason, failureError);
                deliver(callback, new Outcome(followId, follow.title(), Result.FAILED, 0, reason));
                return;
            }
            List<OfflineFollowRules.Episode> fetched = rulesEpisodesFromSource(snapshot.episodes());
            List<OfflineFollowRules.Episode> known = rulesEpisodesFromKnown(follow.known());
            List<OfflineFollowRules.Episode> fresh = OfflineFollowRules.newEpisodes(fetched, known);
            if (fresh.isEmpty()) {
                store.recordSuccess(followId, snapshot.title(), snapshot.lineLabel(), snapshot.episodes(),
                        List.of(), now);
                deliver(callback, new Outcome(followId, follow.title(), Result.UP_TO_DATE, 0, null));
                return;
            }
            List<OfflineSeriesDownloads.Episode> batchEpisodes = new ArrayList<>();
            List<OfflineFollowStore.AddedEpisode> added = new ArrayList<>();
            Set<String> seen = new java.util.HashSet<>();
            for (OfflineFollowRules.Episode episode : fresh) {
                if (!seen.add(episode.key())) continue;
                DownloadTarget target = DownloadTarget.create(follow.siteKey(), snapshot.subscriptionUrl(),
                        follow.vodId(), follow.title(), follow.lineKey(), follow.lineLabel(),
                        episode.key(), episode.name(), follow.qualityName(), follow.qualityPosition());
                if (target == null || target.getId().isEmpty()) continue;
                if (!follow.id().equals(target.getGroupId())) {
                    store.recordFailure(followId, OfflineFollowStore.Reason.SOURCE_CHANGED, now);
                    reportFailure(followId, follow.title(), OfflineFollowStore.Reason.SOURCE_CHANGED, null);
                    deliver(callback, new Outcome(followId, follow.title(), Result.FAILED, 0,
                            OfflineFollowStore.Reason.SOURCE_CHANGED));
                    return;
                }
                batchEpisodes.add(new OfflineSeriesDownloads.Episode(target, episode.key(), null));
                added.add(new OfflineFollowStore.AddedEpisode(target.getId(), episode.name()));
            }
            if (batchEpisodes.isEmpty()) {
                store.recordFailure(followId, OfflineFollowStore.Reason.SOURCE_UNAVAILABLE, now);
                reportFailure(followId, follow.title(), OfflineFollowStore.Reason.SOURCE_UNAVAILABLE, null);
                deliver(callback, new Outcome(followId, follow.title(), Result.FAILED, 0,
                        OfflineFollowStore.Reason.SOURCE_UNAVAILABLE));
                return;
            }
            OfflineSeriesDownloads.Batch batch = new OfflineSeriesDownloads.Batch(follow.id(),
                    follow.title(), snapshot.subscriptionUrl(), follow.siteKey(), follow.lineKey(),
                    follow.lineLabel(), follow.qualityName(), follow.qualityPosition(),
                    follow.builtin(), follow.useParse(), batchEpisodes);
            OfflineSeriesDownloads.StartResult result;
            Throwable prepareError = null;
            try {
                result = OfflineSeriesDownloads.startWithResult(app, batch, snapshot.artworkUrl());
            } catch (RuntimeException error) {
                result = null;
                prepareError = error;
            }
            if (result == null || !result.accepted()) {
                store.recordFailure(followId, OfflineFollowStore.Reason.PREPARATION_FAILED, now);
                reportFailure(followId, follow.title(), OfflineFollowStore.Reason.PREPARATION_FAILED, prepareError);
                deliver(callback, new Outcome(followId, follow.title(), Result.FAILED, 0,
                        OfflineFollowStore.Reason.PREPARATION_FAILED));
                return;
            }
            store.recordSuccess(followId, snapshot.title(), snapshot.lineLabel(), snapshot.episodes(),
                    added, now);
            deliver(callback, new Outcome(followId, follow.title(), Result.ADDED, added.size(), null));
        } catch (RuntimeException error) {
            try {
                new OfflineFollowStore(app).recordFailure(followId, OfflineFollowStore.Reason.NETWORK,
                        System.currentTimeMillis());
            } catch (RuntimeException ignored) {
                // Best effort.
            }
            reportFailure(followId, "", OfflineFollowStore.Reason.NETWORK, error);
            deliver(callback, new Outcome(followId, "", Result.FAILED, 0, OfflineFollowStore.Reason.NETWORK));
        } finally {
            CHECKING.remove(followId);
        }
    }

    private static void reportFailure(String followId, @Nullable String title,
                                      @Nullable OfflineFollowStore.Reason reason, @Nullable Throwable error) {
        try {
            Map<String, String> details = new LinkedHashMap<>();
            details.put("followId", followId == null ? "" : followId);
            if (title != null && !title.isEmpty()) details.put("title", title);
            if (reason != null) details.put("reason", reason.name());
            String message = "Follow check failed: " + (reason == null ? "UNKNOWN" : reason.name());
            Diagnostics.record(Diagnostics.CATEGORY_OFFLINE, "offline.follow.failed", message, error, details);
        } catch (Throwable ignored) {
        }
    }

    private static List<OfflineFollowRules.Episode> rulesEpisodesFromSource(List<FollowSource.Episode> episodes) {
        List<OfflineFollowRules.Episode> result = new ArrayList<>(episodes.size());
        for (FollowSource.Episode episode : episodes) {
            result.add(new OfflineFollowRules.Episode(episode.id(), episode.name()));
        }
        return result;
    }

    private static List<OfflineFollowRules.Episode> rulesEpisodesFromKnown(List<OfflineFollowStore.KnownEpisode> known) {
        List<OfflineFollowRules.Episode> result = new ArrayList<>(known.size());
        for (OfflineFollowStore.KnownEpisode episode : known) {
            result.add(new OfflineFollowRules.Episode(episode.key(), episode.name()));
        }
        return result;
    }

    private static void deliver(@Nullable Callback callback, Outcome outcome) {
        if (callback == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) callback.onOutcome(outcome);
        else MAIN.post(() -> callback.onOutcome(outcome));
    }

    private static void deliverAll(@Nullable AllCallback callback, List<Outcome> outcomes) {
        if (callback == null) return;
        List<Outcome> copy = Collections.unmodifiableList(new ArrayList<>(outcomes));
        if (Looper.myLooper() == Looper.getMainLooper()) callback.onFinished(copy);
        else MAIN.post(() -> callback.onFinished(copy));
    }

    @Nullable
    private static Context application(@Nullable Context context) {
        if (context == null) return null;
        Context app = context.getApplicationContext();
        return app == null ? context : app;
    }
}
