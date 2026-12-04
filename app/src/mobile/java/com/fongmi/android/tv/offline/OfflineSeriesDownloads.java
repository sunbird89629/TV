package com.fongmi.android.tv.offline;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.playback.vod.VodDownloadPlan;
import com.fongmi.android.tv.playback.vod.VodDownloadTarget;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bounded whole-series download preparation.
 *
 * <p>The batch is a snapshot of the line, quality and episodes the user approved. It is prepared
 * one episode at a time off the main thread, using the same media3 download manager as a single
 * episode download. Existing completed, queued, downloading and paused requests are reused by
 * their exact id; missing or still-failed requests are resolved and added. The batch never
 * follows later source updates and never removes or replaces an existing non-failed request.</p>
 *
 * <p>Status is recorded in {@link OfflineSeriesStore} as each episode settles. The preparation
 * worker holds only the application context, so it keeps running after the player screen closes.
 * If the process stops, starting the same batch again inspects the download index and fills only
 * the missing or failed episodes.</p>
 */
public final class OfflineSeriesDownloads {

    private static final long MAIN_CALL_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(5);
    private static final long RESOLVE_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(45);
    private static final long ENQUEUE_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(60);
    private static final long SERIES_SETTLE_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(2);
    private static final long SERIES_SETTLE_POLL_MS = 100;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<String> PREPARING = ConcurrentHashMap.newKeySet();
    private static final ExecutorService PREPARE_EXECUTOR = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "offline-series-prepare");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * Exactly one resolver task may run. The running flag is cleared only by the resolver task
     * itself, so a timed-out job that ignores interruption rejects every later episode instead of
     * letting a queue build up behind it.
     */
    private static final AtomicBoolean RESOLVER_RUNNING = new AtomicBoolean();
    private static final ExecutorService RESOLVER_EXECUTOR = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "offline-series-resolve");
        thread.setDaemon(true);
        return thread;
    });

    private OfflineSeriesDownloads() {
    }

    /**
     * Starts one batch. Must be called on the main thread.
     *
     * @return {@code true} when the batch was accepted, {@code false} when the same batch is
     * already preparing or the arguments are unusable.
     */
    public static boolean start(Context context, Batch batch) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("OfflineSeriesDownloads.start must be called on the main thread");
        }
        if (context == null || batch == null || batch.id().trim().isEmpty() || batch.episodes().isEmpty()) return false;
        String key = batch.id().trim();
        if (!PREPARING.add(key)) return false;
        Context app = context.getApplicationContext();
        Context target = app == null ? context : app;
        Map<String, Long> removals = OfflineDownloads.captureRemovalEpochs(ids(batch));
        try {
            PREPARE_EXECUTOR.execute(() -> {
                try {
                    run(target, batch, removals);
                } catch (Throwable ignored) {
                    // A single batch must not stop the preparation thread for later batches.
                } finally {
                    PREPARING.remove(key);
                }
            });
            return true;
        } catch (RuntimeException e) {
            PREPARING.remove(key);
            return false;
        }
    }

    private static void run(Context context, Batch batch, Map<String, Long> removals) {
        OfflineSeriesStore store = null;
        try {
            store = new OfflineSeriesStore(context);
        } catch (RuntimeException ignored) {
            // Downloads can still be prepared; only the visible group status is unavailable.
        }

        OfflineDownloads downloads = null;
        try {
            OfflineDownloads current = onMain(() -> OfflineDownloads.get(context));
            downloads = current;
        } catch (Exception ignored) {
            // Every episode below is recorded as failed.
        }

        Map<String, Integer> initial = initialStates(downloads, batch);
        save(store, series(batch, initial, removals));

        if (downloads == null) {
            for (Episode episode : batch.episodes()) {
                update(store, batch.id(), episode.target().getId(), OfflineSeriesStore.State.FAILED);
            }
            return;
        }

        boolean subscriptionValid = sameSubscription(batch);
        for (Episode episode : batch.episodes()) {
            String id = episode.target().getId();
            try {
                if (removed(removals, id)) {
                    update(store, batch.id(), id, OfflineSeriesStore.State.PENDING);
                    continue;
                }
                int state = requestState(downloads, id);
                if (state == OfflineDownloads.SERIES_REUSABLE) {
                    update(store, batch.id(), id, OfflineSeriesStore.State.QUEUED);
                    continue;
                }
                if (state == OfflineDownloads.SERIES_BUSY || state == OfflineDownloads.SERIES_REMOVING) {
                    state = settle(downloads, id);
                    if (removed(removals, id)) {
                        update(store, batch.id(), id, OfflineSeriesStore.State.PENDING);
                        continue;
                    }
                    if (state == OfflineDownloads.SERIES_REUSABLE) {
                        update(store, batch.id(), id, OfflineSeriesStore.State.QUEUED);
                        continue;
                    }
                    if (state == OfflineDownloads.SERIES_BUSY || state == OfflineDownloads.SERIES_REMOVING) {
                        // Still owned by another operation: leave it retry-ready, not queued.
                        update(store, batch.id(), id, OfflineSeriesStore.State.PENDING);
                        continue;
                    }
                }
                if (!subscriptionValid) {
                    update(store, batch.id(), id, OfflineSeriesStore.State.SKIPPED, OfflineSeriesStore.Reason.SOURCE_CHANGED);
                    continue;
                }
                if (!sameSubscription(batch)) {
                    subscriptionValid = false;
                    update(store, batch.id(), id, OfflineSeriesStore.State.SKIPPED, OfflineSeriesStore.Reason.SOURCE_CHANGED);
                    continue;
                }

                OfflineSeriesResolver.Resolution resolution;
                try {
                    resolution = resolve(batch, episode);
                } catch (Exception e) {
                    update(store, batch.id(), id, removed(removals, id)
                            ? OfflineSeriesStore.State.PENDING
                            : OfflineSeriesStore.State.FAILED);
                    continue;
                }
                if (removed(removals, id)) {
                    update(store, batch.id(), id, OfflineSeriesStore.State.PENDING);
                    continue;
                }
                if (!sameSubscription(batch)) {
                    subscriptionValid = false;
                    update(store, batch.id(), id, OfflineSeriesStore.State.SKIPPED, OfflineSeriesStore.Reason.SOURCE_CHANGED);
                    continue;
                }
                VodDownloadPlan plan = resolution.plan();
                if (plan == null || plan.getRejection() != null) {
                    update(store, batch.id(), id, OfflineSeriesStore.State.SKIPPED, resolution.reason());
                    continue;
                }
                if (plan.getTarget() == null || !id.equals(plan.getTarget().getId())) {
                    update(store, batch.id(), id, OfflineSeriesStore.State.SKIPPED, OfflineSeriesStore.Reason.TARGET_CHANGED);
                    continue;
                }

                Exception error = enqueue(downloads, batch, id, episode, plan, removalEpoch(removals, id));
                if (removed(removals, id)) {
                    update(store, batch.id(), id, OfflineSeriesStore.State.PENDING);
                    continue;
                }
                if (error != null) {
                    update(store, batch.id(), id, OfflineSeriesStore.State.FAILED);
                    continue;
                }
                int after = requestState(downloads, id);
                update(store, batch.id(), id, after == OfflineDownloads.SERIES_REUSABLE
                        ? OfflineSeriesStore.State.QUEUED
                        : after == OfflineDownloads.SERIES_FAILED
                                ? OfflineSeriesStore.State.FAILED
                                : OfflineSeriesStore.State.PENDING);
            } catch (Exception e) {
                update(store, batch.id(), id, OfflineSeriesStore.State.FAILED);
            }
        }
    }

    private static List<String> ids(Batch batch) {
        List<String> ids = new ArrayList<>(batch.episodes().size());
        for (Episode episode : batch.episodes()) ids.add(episode.target().getId());
        return ids;
    }

    private static boolean removed(Map<String, Long> removals, String id) {
        Long baseline = removals.get(id);
        return baseline != null && OfflineDownloads.removalChanged(id, baseline);
    }

    private static long removalEpoch(Map<String, Long> removals, String id) {
        Long baseline = removals.get(id);
        return baseline == null ? 0L : baseline;
    }

    private static int settle(OfflineDownloads downloads, String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SERIES_SETTLE_TIMEOUT_MS);
        while (true) {
            int state = requestState(downloads, id);
            if (state != OfflineDownloads.SERIES_BUSY && state != OfflineDownloads.SERIES_REMOVING) return state;
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return state;
            TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(SERIES_SETTLE_POLL_MS)));
        }
    }

    private static Map<String, Integer> initialStates(@Nullable OfflineDownloads downloads, Batch batch) {
        Map<String, Integer> states = new HashMap<>();
        List<String> ids = new ArrayList<>(batch.episodes().size());
        for (Episode episode : batch.episodes()) {
            String id = episode.target().getId();
            states.put(id, OfflineDownloads.SERIES_NONE);
            ids.add(id);
        }
        if (downloads == null) return states;
        try {
            return onMain(() -> downloads.seriesStates(ids));
        } catch (Exception ignored) {
            return states;
        }
    }

    private static int requestState(OfflineDownloads downloads, String id) throws Exception {
        return onMain(() -> downloads.seriesState(id));
    }

    private static OfflineSeriesResolver.Resolution resolve(Batch batch, Episode episode) throws Exception {
        if (RESOLVER_RUNNING.get()) {
            // A previously timed-out job is still running; do not queue more full timeouts.
            throw new IOException("Series episode resolution is still busy");
        }
        Future<OfflineSeriesResolver.Resolution> future;
        try {
            future = RESOLVER_EXECUTOR.submit(() -> {
                if (!RESOLVER_RUNNING.compareAndSet(false, true)) {
                    throw new IOException("Series episode resolution is still busy");
                }
                try {
                    return OfflineSeriesResolver.resolve(batch, episode);
                } finally {
                    RESOLVER_RUNNING.set(false);
                }
            });
        } catch (RuntimeException e) {
            throw new IOException("Series episode resolution is unavailable", e);
        }
        try {
            return future.get(RESOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IOException("Series episode resolution timed out", e);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("Series episode resolution interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException("Series episode resolution failed", cause);
        }
    }

    private static Exception enqueue(OfflineDownloads downloads, Batch batch, String id, Episode episode, VodDownloadPlan plan,
                                     long removalEpoch) throws Exception {
        if (OfflineDownloads.removalChanged(id, removalEpoch)) return null;
        CountDownLatch settled = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        ConsumerCallback callback = new ConsumerCallback(settled, error);
        boolean started = onMain(() -> {
            if (OfflineDownloads.removalChanged(id, removalEpoch)) return false;
            if (!OfflineSeriesResolver.matchesSource(batch)) throw new IOException("Download source changed");
            downloads.enqueueSeries(id, episode.target().getDisplayTitle(), plan.getUri(), plan.getMimeType(), plan.getHeaders(), callback, removalEpoch);
            return true;
        });
        if (!started) return null;
        if (!settled.await(ENQUEUE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            try {
                onMain(() -> {
                    downloads.cancelSeriesPrepare(id);
                    return null;
                });
            } catch (Exception ignored) {
                // The prepare is already gone or the main thread is unavailable.
            }
            return new IOException("Download preparation timed out");
        }
        return error.get();
    }

    private static boolean sameSubscription(Batch batch) {
        try {
            return onMain(() -> OfflineSeriesResolver.matchesSource(batch));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static OfflineSeriesStore.Series series(Batch batch, Map<String, Integer> states, Map<String, Long> removals) {
        List<OfflineSeriesStore.Episode> episodes = new ArrayList<>();
        for (Episode episode : batch.episodes()) {
            String id = episode.target().getId();
            Integer state = states.get(id);
            boolean reusable = state != null && state == OfflineDownloads.SERIES_REUSABLE && !removed(removals, id);
            episodes.add(new OfflineSeriesStore.Episode(
                    id,
                    episode.target().getDisplayTitle(),
                    reusable ? OfflineSeriesStore.State.QUEUED : OfflineSeriesStore.State.PENDING
            ));
        }
        return new OfflineSeriesStore.Series(batch.id(), batch.title(), batch.lineLabel(), batch.qualityLabel(), episodes);
    }

    private static void save(@Nullable OfflineSeriesStore store, OfflineSeriesStore.Series series) {
        if (store == null) return;
        try {
            store.save(series);
        } catch (RuntimeException ignored) {
            // Preparation still has value even if the visible list cannot be written.
        }
    }

    private static void update(@Nullable OfflineSeriesStore store, String seriesId, String episodeId, OfflineSeriesStore.State state) {
        update(store, seriesId, episodeId, state, null);
    }

    private static void update(@Nullable OfflineSeriesStore store, String seriesId, String episodeId, OfflineSeriesStore.State state,
                               @Nullable OfflineSeriesStore.Reason reason) {
        if (store == null) return;
        try {
            store.update(seriesId, episodeId, state, reason);
        } catch (RuntimeException ignored) {
            // Keep preparing the remaining episodes.
        }
    }

    private static <T> T onMain(Callable<T> callable) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) return callable.call();
        FutureTask<T> task = new FutureTask<>(callable);
        MAIN.post(task);
        try {
            return task.get(MAIN_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // Never interrupt the main thread; just abandon the answer.
            task.cancel(false);
            throw new TimeoutException("Main thread did not answer in time");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException("Main thread call failed", cause);
        }
    }

    private static final class ConsumerCallback implements java.util.function.Consumer<Exception> {
        private final CountDownLatch settled;
        private final AtomicReference<Exception> error;
        private final AtomicBoolean done = new AtomicBoolean();

        private ConsumerCallback(CountDownLatch settled, AtomicReference<Exception> error) {
            this.settled = settled;
            this.error = error;
        }

        @Override
        public void accept(Exception value) {
            if (!done.compareAndSet(false, true)) return;
            error.set(value);
            settled.countDown();
        }
    }

    /** One episode in the approved snapshot. */
    public record Episode(VodDownloadTarget target, String sourceId, @Nullable VodDownloadPlan currentPlan) {

        public Episode {
            target = Objects.requireNonNull(target, "target");
            sourceId = sourceId == null ? "" : sourceId;
        }
    }

    /** Immutable snapshot of the line, quality and episode list the user approved. */
    public record Batch(String id, String title, String subscriptionUrl, String siteKey, String lineKey,
                        String lineLabel, String qualityLabel, int qualityPosition, boolean builtin,
                        boolean useParse, List<Episode> episodes, @Nullable Site site) {

        public Batch(String id, String title, String subscriptionUrl, String siteKey, String lineKey,
                     String lineLabel, String qualityLabel, int qualityPosition, boolean builtin,
                     boolean useParse, List<Episode> episodes) {
            this(id, title, subscriptionUrl, siteKey, lineKey, lineLabel, qualityLabel, qualityPosition,
                    builtin, useParse, episodes, OfflineSeriesResolver.findSite(siteKey == null ? "" : siteKey));
        }

        public Batch {
            id = Objects.requireNonNull(id, "id");
            title = title == null ? "" : title;
            subscriptionUrl = subscriptionUrl == null ? "" : subscriptionUrl;
            siteKey = siteKey == null ? "" : siteKey;
            lineKey = lineKey == null ? "" : lineKey;
            lineLabel = lineLabel == null ? "" : lineLabel;
            qualityLabel = qualityLabel == null ? "" : qualityLabel;
            episodes = List.copyOf(episodes == null ? List.of() : episodes);
        }
    }
}
