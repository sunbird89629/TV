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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs follow checks: fetch the latest episode list on a background thread, then apply the result
 * on the main thread where {@link OfflineSeriesDownloads#startWithResult(Context, OfflineSeriesDownloads.Batch)}
 * must run.
 *
 * <p>Checks are shared per follow id. A dialog, a check-all sequence or the periodic job that ask
 * for the same follow while a check is running all receive that check's outcome. Cancelling one
 * caller detaches only that caller; the underlying fetch and commit are invalidated only when no
 * caller remains and the main-thread commit has not started yet. An invalidated check performs no
 * store write, queue enqueue, reminder record or notification.</p>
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

    /** Handle for one caller's shared-check subscription. Cancelling is idempotent. */
    public static final class Handle {
        private final OfflineFollowCheckJobs.Job job;
        private final Slot slot;

        private Handle(OfflineFollowCheckJobs.Job job, Slot slot) {
            this.job = job;
            this.slot = slot;
        }

        public void cancel() {
            if (!slot.active.compareAndSet(true, false)) return;
            boolean invalidated = JOBS.cancel(job, slot);
            if (invalidated) {
                Future<?> future = job.future;
                if (future != null) future.cancel(true);
            }
        }

        public boolean isActive() {
            return slot.active.get() && !job.finished && !job.cancelled;
        }
    }

    private static final class Slot {
        final Callback callback;
        final AtomicBoolean active = new AtomicBoolean(true);

        Slot(@Nullable Callback callback) {
            this.callback = callback;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final OfflineFollowCheckJobs JOBS = new OfflineFollowCheckJobs();
    private static final ExecutorService FETCH = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "offline-follow-check");
        thread.setDaemon(true);
        return thread;
    });

    private OfflineFollowChecker() {
    }

    public static boolean isChecking(@Nullable String followId) {
        return followId != null && !followId.trim().isEmpty()
                && JOBS.isChecking(followId.trim());
    }

    /** Starts or joins one shared check; returns false when it could not start. Callback is main thread. */
    public static boolean check(Context context, @Nullable String followId, @Nullable Callback callback) {
        return checkHandle(context, followId, callback) != null;
    }

    /**
     * Starts or joins one shared foreground check and returns this caller's cancellable
     * subscription. Cancelling it does not affect other callers that joined the same follow check.
     */
    @Nullable
    public static Handle checkHandle(Context context, @Nullable String followId,
                                     @Nullable Callback callback) {
        return checkHandle(context, followId, callback, false);
    }

    @Nullable
    private static Handle checkHandle(Context context, @Nullable String followId,
                                      @Nullable Callback callback, boolean background) {
        Context app = application(context);
        if (app == null || followId == null || followId.trim().isEmpty()) return null;
        String key = followId.trim();
        OfflineFollowStore.Follow follow;
        try {
            follow = new OfflineFollowStore(app).find(key);
        } catch (RuntimeException error) {
            reportFailure(key, "", OfflineFollowStore.Reason.NETWORK, error);
            deliver(callback, new Outcome(key, "", Result.FAILED, 0, OfflineFollowStore.Reason.NETWORK));
            return null;
        }
        if (follow == null) {
            deliver(callback, new Outcome(key, "", Result.NOT_FOLLOWING, 0, null));
            return null;
        }
        Slot slot = new Slot(callback);
        OfflineFollowCheckJobs.Join join = JOBS.joinOrCreate(key, slot, background);
        Handle handle = new Handle(join.job(), slot);
        if (join.created()) launch(app, join.job(), follow);
        return handle;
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
        runSequence(app, ids, 0, new ArrayList<>(), false, callback);
    }

    /**
     * Checks follows that are due for the fixed 2-hour interval. Honours the global auto-check
     * switch. Runs on the main thread for the due selection; callbacks are main thread.
     */
    public static void runDue(Context context, @Nullable AllCallback callback) {
        runDue(context, false, callback);
    }

    /**
     * Same due selection with an explicit trigger. Only a scheduled/background check
     * ({@code background == true}) may post system notifications; foreground discoveries are
     * kept for the independently deduped in-app prompt.
     */
    public static void runDue(Context context, boolean background, @Nullable AllCallback callback) {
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
                if (OfflineFollowRules.isDue(follow, now)) {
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
        runSequence(app, ids, 0, new ArrayList<>(), background, callback);
    }

    private static void launch(Context app, OfflineFollowCheckJobs.Job job,
                               OfflineFollowStore.Follow follow) {
        FollowSource source = OfflineWiring.followSource();
        if (source == null) {
            MAIN.post(() -> onFetchFinished(app, job, null,
                    OfflineFollowStore.Reason.SOURCE_CHANGED, null));
            return;
        }
        FollowSource.Query query = new FollowSource.Query(follow.subscriptionFingerprint(),
                follow.siteKey(), follow.vodId(), follow.lineKey(), follow.builtin());
        try {
            Future<?> future = FETCH.submit(() -> {
                FollowSource.Snapshot snapshot = null;
                OfflineFollowStore.Reason reason = null;
                Throwable fetchError = null;
                try {
                    if (job.cancelled) return;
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
                if (job.cancelled) return;
                FollowSource.Snapshot result = snapshot;
                OfflineFollowStore.Reason failure = reason;
                Throwable error = fetchError;
                MAIN.post(() -> onFetchFinished(app, job, result, failure, error));
            });
            JOBS.attachFuture(job, future);
        } catch (RuntimeException error) {
            MAIN.post(() -> onFetchFinished(app, job, null, OfflineFollowStore.Reason.NETWORK, error));
        }
    }

    private static void runSequence(Context app, List<String> ids, int index,
                                    List<Outcome> outcomes, boolean background,
                                    @Nullable AllCallback callback) {
        if (index >= ids.size()) {
            deliverAll(callback, outcomes);
            return;
        }
        String id = ids.get(index);
        checkHandle(app, id, outcome -> {
            outcomes.add(outcome);
            runSequence(app, ids, index + 1, outcomes, background, callback);
        }, background);
    }

    private static void onFetchFinished(Context app, OfflineFollowCheckJobs.Job job,
                                        @Nullable FollowSource.Snapshot snapshot,
                                        @Nullable OfflineFollowStore.Reason failure,
                                        @Nullable Throwable failureError) {
        List<Object> subscribers = JOBS.beginCommit(job);
        if (subscribers == null) return;
        Outcome outcome;
        try {
            outcome = commit(app, job.key, snapshot, failure, failureError, job.background);
        } finally {
            JOBS.finishCommit(job);
        }
        for (Object value : subscribers) {
            if (!(value instanceof Slot slot) || !slot.active.get()) continue;
            slot.active.set(false);
            deliver(slot.callback, outcome);
        }
    }

    private static Outcome commit(Context app, String followId,
                                  @Nullable FollowSource.Snapshot snapshot,
                                  @Nullable OfflineFollowStore.Reason failure,
                                  @Nullable Throwable failureError, boolean background) {
        try {
            OfflineFollowStore store = new OfflineFollowStore(app);
            OfflineFollowStore.Follow follow = store.find(followId);
            if (follow == null) {
                return new Outcome(followId, "", Result.NOT_FOLLOWING, 0, null);
            }
            long now = System.currentTimeMillis();
            if (snapshot == null) {
                OfflineFollowStore.Reason reason = failure == null
                        ? OfflineFollowStore.Reason.NETWORK : failure;
                store.recordFailure(followId, reason, now);
                reportFailure(followId, follow.title(), reason, failureError);
                return new Outcome(followId, follow.title(), Result.FAILED, 0, reason);
            }
            List<OfflineFollowRules.Episode> fetched = rulesEpisodesFromSource(snapshot.episodes());
            List<OfflineFollowRules.Episode> known = rulesEpisodesFromKnown(follow.known());
            List<OfflineFollowRules.Episode> fresh = OfflineFollowRules.newEpisodes(fetched, known);
            if (fresh.isEmpty()) {
                store.recordSuccess(followId, snapshot.title(), snapshot.lineLabel(), snapshot.episodes(),
                        List.of(), now);
                return new Outcome(followId, follow.title(), Result.UP_TO_DATE, 0, null);
            }
            List<OfflineSeriesDownloads.Episode> batchEpisodes = new ArrayList<>();
            List<OfflineFollowStore.AddedEpisode> added = new ArrayList<>();
            List<OfflineFollowReminder> discoveries = new ArrayList<>();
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
                    return new Outcome(followId, follow.title(), Result.FAILED, 0,
                            OfflineFollowStore.Reason.SOURCE_CHANGED);
                }
                batchEpisodes.add(new OfflineSeriesDownloads.Episode(target, episode.key(), null));
                added.add(new OfflineFollowStore.AddedEpisode(target.getId(), episode.name()));
                // Foreground discovery still records the independently deduped in-app prompt,
                // but only a scheduled/background discovery is allowed to create a system notice.
                OfflineFollowReminder discovered = OfflineFollowReminder.discovered(
                        follow, target, episode.name(), now, background);
                if (discovered != null && discovered.hasId()) discoveries.add(discovered);
            }
            if (batchEpisodes.isEmpty()) {
                store.recordFailure(followId, OfflineFollowStore.Reason.SOURCE_UNAVAILABLE, now);
                reportFailure(followId, follow.title(), OfflineFollowStore.Reason.SOURCE_UNAVAILABLE, null);
                return new Outcome(followId, follow.title(), Result.FAILED, 0,
                        OfflineFollowStore.Reason.SOURCE_UNAVAILABLE);
            }
            // Discovery reminders are recorded before download preparation: finding a new episode
            // is enough, independent of whether any download succeeds or finishes.
            if (!discoveries.isEmpty()) {
                try {
                    new OfflineFollowReminderStore(app).recordDiscovered(discoveries);
                } catch (RuntimeException ignored) {
                    // A reminder storage failure must not block the approved auto-download rule.
                }
                if (background) {
                    try {
                        FollowReminderNotifier.notifyPending(app);
                    } catch (RuntimeException ignored) {
                        // Permission denial or vendor policy must not fail the check.
                    }
                }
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
                return new Outcome(followId, follow.title(), Result.FAILED, 0,
                        OfflineFollowStore.Reason.PREPARATION_FAILED);
            }
            store.recordSuccess(followId, snapshot.title(), snapshot.lineLabel(), snapshot.episodes(),
                    added, now);
            return new Outcome(followId, follow.title(), Result.ADDED, added.size(), null);
        } catch (RuntimeException error) {
            try {
                new OfflineFollowStore(app).recordFailure(followId, OfflineFollowStore.Reason.NETWORK,
                        System.currentTimeMillis());
            } catch (RuntimeException ignored) {
                // Best effort.
            }
            reportFailure(followId, "", OfflineFollowStore.Reason.NETWORK, error);
            return new Outcome(followId, "", Result.FAILED, 0, OfflineFollowStore.Reason.NETWORK);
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
