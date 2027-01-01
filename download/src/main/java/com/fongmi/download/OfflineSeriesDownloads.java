package com.fongmi.download;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.offline.Download;

import com.fongmi.diagnostics.Diagnostics;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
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
import java.util.function.BooleanSupplier;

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
 *
 * <p>The group pause is durable and covers active, queued and not-yet-enqueued episodes. Resume
 * reconnects approved episodes that never reached media3, using the stored original source
 * context, while leaving an individually paused record stopped. Retry re-resolves only failed
 * episodes from that same line and quality; an older record without context stays a media3 retry
 * and is never silently re-added after deletion.</p>
 */
public final class OfflineSeriesDownloads {

    private static final long MAIN_CALL_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(5);
    private static final long RESOLVE_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(45);
    private static final long ENQUEUE_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(60);
    private static final long SERIES_SETTLE_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(2);
    private static final long SERIES_SETTLE_POLL_MS = 100;
    private static final long RESOLVE_CANCEL_WAIT_MS = TimeUnit.SECONDS.toMillis(2);

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<String> PREPARING = ConcurrentHashMap.newKeySet();
    private static final Map<String, Attempt> RERUN = new ConcurrentHashMap<>();
    // Bumped by whole-group pause. An older batch or resolve that captured an older value must
    // never be accepted, even when the group is resumed again before it finishes.
    private static final Map<String, Long> ATTEMPT_EPOCHS = new ConcurrentHashMap<>();
    private static final Map<String, ResolveHandle> RESOLVING = new ConcurrentHashMap<>();
    // Main-thread only. Keep the approved snapshot for in-process resume, including source
    // addresses that the store deliberately does not persist.
    private static final Map<String, Attempt> ACTIVE_BATCHES = new HashMap<>();
    private static final Map<String, Attempt> PAUSED_BATCHES = new HashMap<>();
    private static final ExecutorService PREPARE_EXECUTOR = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "offline-series-prepare");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * Exactly one resolver task may run. The owner is cleared only by the resolver task itself, so
     * a timed-out job that ignores interruption rejects every later episode instead of letting a
     * queue build up behind it. The owner's epoch lets a resumed group wait briefly for its own
     * invalidated request to unwind instead of permanently blocking the new attempt.
     */
    private static final AtomicReference<ResolveOwner> RESOLVER_OWNER = new AtomicReference<>();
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
        return startWithResult(context, batch).accepted();
    }

    /**
     * Starts one batch and reports how the selected episodes were classified. Must be called on
     * the main thread.
     *
     * <p>New and re-approved (previously removed) episodes are persisted first. When the group is
     * paused they wait in the paused queue; when the group is still preparing they are merged into
     * the rerun attempt instead of being rejected. Existing tasks, true failures and terminal skips
     * stay in the list without being resolved again.</p>
     */
    public static StartResult startWithResult(Context context, Batch batch) {
        return startWithResult(context, batch, null);
    }

    public static StartResult startWithResult(Context context, Batch batch, @Nullable String artworkUrl) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("OfflineSeriesDownloads.start must be called on the main thread");
        }
        if (context == null || batch == null || batch.id().trim().isEmpty() || batch.episodes().isEmpty()) {
            return new StartResult(false, 0, 0, 0, false, false);
        }
        String key = batch.id().trim();
        OfflineSeriesStore store = store(context);
        OfflineDownloads downloads = downloads(context);
        List<String> ids = ids(batch);
        LinkedHashMap<String, OfflineSelectionRules.Bucket> buckets = classify(store, downloads, key, ids);
        int added = 0;
        int existing = 0;
        int failed = 0;
        List<Episode> process = new ArrayList<>();
        for (Episode episode : batch.episodes()) {
            OfflineSelectionRules.Bucket bucket = buckets.get(episode.target().getId());
            if (bucket == null) bucket = OfflineSelectionRules.Bucket.NEW;
            if (OfflineSelectionRules.shouldPrepare(bucket)) {
                process.add(episode);
                added++;
            } else {
                existing++;
                if (bucket == OfflineSelectionRules.Bucket.FAILED) failed++;
            }
        }
        // Persist the approved snapshot before any worker starts so a process stop cannot lose
        // episodes that were approved but not yet enqueued.
        if (downloads != null) downloads.clearRemoved(ids);
        Map<String, Long> removals = OfflineDownloads.captureRemovalEpochs(ids);
        save(store, series(batch, initialStates(downloads, batch), removals), batch);
        if (store != null) {
            try {
                OfflineArtwork.get(context).request(store.artworkKey(key), artworkUrl);
            } catch (RuntimeException ignored) {
                // A thumbnail is optional even when its storage is unavailable.
            }
        }
        boolean paused = isPaused(store, key);
        if (process.isEmpty()) {
            return new StartResult(true, added, existing, failed, false, paused);
        }
        Batch processBatch = process.size() == batch.episodes().size() ? batch : subset(batch, process);
        if (paused) {
            PAUSED_BATCHES.merge(key, attempt(key, processBatch), OfflineSeriesDownloads::mergeAttempts);
            return new StartResult(true, added, existing, failed, false, true);
        }
        if (PREPARING.contains(key)) {
            // The active worker keeps its snapshot; the newer request runs after it finishes.
            RERUN.merge(key, attempt(key, processBatch), OfflineSeriesDownloads::mergeAttempts);
            return new StartResult(true, added, existing, failed, true, false);
        }
        boolean submitted = submit(context, key, processBatch);
        return new StartResult(submitted, submitted ? added : 0, submitted ? existing : 0,
                submitted ? failed : 0, false, false);
    }

    /**
     * Classifies the selected episodes for the selection preview. Main thread only. Counts match
     * {@link #startWithResult(Context, Batch)}: added counts new or previously removed episodes;
     * existing includes usable, busy, failed and skipped episodes already in the list.
     */
    public static SelectionSummary inspect(Context context, @Nullable String groupId, @Nullable List<String> episodeIds) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("OfflineSeriesDownloads.inspect must be called on the main thread");
        }
        String key = normalize(groupId);
        List<String> ids = ids(episodeIds);
        OfflineSeriesStore store = store(context);
        OfflineDownloads downloads = downloads(context);
        LinkedHashMap<String, OfflineSelectionRules.Bucket> buckets = classify(store, downloads, key, ids);
        List<SelectionEntry> entries = new ArrayList<>(ids.size());
        int added = 0;
        int existing = 0;
        int failed = 0;
        for (String id : ids) {
            OfflineSelectionRules.Bucket bucket = buckets.getOrDefault(id, OfflineSelectionRules.Bucket.NEW);
            entries.add(new SelectionEntry(id, bucket));
            if (OfflineSelectionRules.shouldPrepare(bucket)) {
                added++;
            } else {
                existing++;
                if (bucket == OfflineSelectionRules.Bucket.FAILED) failed++;
            }
        }
        return new SelectionSummary(List.copyOf(entries), ids.size(), added, existing, failed);
    }

    private static LinkedHashMap<String, OfflineSelectionRules.Bucket> classify(
            @Nullable OfflineSeriesStore store, @Nullable OfflineDownloads downloads,
            String groupId, List<String> ids) {
        LinkedHashMap<String, OfflineSelectionRules.Bucket> result = new LinkedHashMap<>();
        List<String> unique = ids(ids);
        if (unique.isEmpty()) return result;
        Map<String, Integer> media = null;
        if (downloads != null) {
            try {
                media = downloads.seriesStates(unique);
            } catch (RuntimeException ignored) {
                media = null;
            }
        }
        Map<String, OfflineSeriesStore.State> stored = new HashMap<>();
        OfflineSeriesStore.Series group = store == null ? null : findGroup(store, groupId);
        if (group != null) {
            for (OfflineSeriesStore.Episode episode : group.episodes()) {
                stored.put(episode.id(), episode.state());
            }
        }
        boolean groupPaused = isPaused(store, groupId);
        boolean groupPreparing = PREPARING.contains(groupId);
        for (String id : unique) {
            boolean removed = false;
            if (store != null) {
                try {
                    removed = store.isRemoved(groupId, id);
                } catch (RuntimeException ignored) {
                    removed = false;
                }
            }
            if (!removed && downloads != null) {
                try {
                    removed = downloads.isRemoved(id);
                } catch (RuntimeException ignored) {
                    removed = false;
                }
            }
            OfflineSelectionRules.RecordState record = recordState(media == null ? null : media.get(id));
            OfflineSelectionRules.StoreState storeState = storeState(stored.get(id));
            result.put(id, OfflineSelectionRules.classify(record, storeState, removed, groupPaused, groupPreparing));
        }
        return result;
    }

    private static OfflineSelectionRules.RecordState recordState(@Nullable Integer code) {
        if (code == null) return OfflineSelectionRules.RecordState.NONE;
        return switch (code) {
            case OfflineDownloads.SERIES_FAILED -> OfflineSelectionRules.RecordState.FAILED;
            case OfflineDownloads.SERIES_BUSY -> OfflineSelectionRules.RecordState.BUSY;
            case OfflineDownloads.SERIES_REMOVING -> OfflineSelectionRules.RecordState.REMOVING;
            case OfflineDownloads.SERIES_REUSABLE -> OfflineSelectionRules.RecordState.USABLE;
            default -> OfflineSelectionRules.RecordState.NONE;
        };
    }

    private static OfflineSelectionRules.StoreState storeState(@Nullable OfflineSeriesStore.State state) {
        if (state == null) return OfflineSelectionRules.StoreState.NONE;
        return switch (state) {
            case PENDING -> OfflineSelectionRules.StoreState.PENDING;
            case QUEUED -> OfflineSelectionRules.StoreState.QUEUED;
            case FAILED -> OfflineSelectionRules.StoreState.FAILED;
            case SKIPPED -> OfflineSelectionRules.StoreState.SKIPPED;
        };
    }

    private static Batch subset(Batch source, List<Episode> episodes) {
        return new Batch(source.id(), source.title(), source.subscriptionUrl(), source.siteKey(),
                source.lineKey(), source.lineLabel(), source.qualityLabel(), source.qualityPosition(),
                source.builtin(), source.useParse(), episodes, source.sourceBinding());
    }

    /**
     * Durable whole-group pause flag, including episodes that are still being prepared. A legacy
     * single record has no group row, so its media3 stop reason is also consulted.
     */
    public static boolean isPaused(Context context, String groupId) {
        String key = normalize(groupId);
        if (key.isEmpty()) return false;
        OfflineSeriesStore store = store(context);
        if (store != null && store.isPaused(key)) return true;
        Context app = application(context);
        if (app == null) return false;
        try {
            Boolean paused = onMain(() -> {
                Download download = OfflineDownloads.get(app).download(key);
                return download != null && (download.stopReason == OfflineDownloads.STOP_REASON_PAUSED
                        || download.stopReason == OfflineDownloads.STOP_REASON_SERIES_PAUSED);
            });
            return Boolean.TRUE.equals(paused);
        } catch (Exception ignored) {
            return false;
        }
    }

    /** True while a batch, resume or retry worker is running for this group. */
    static boolean preparingEpisode(String key, String id) {
        Attempt current = ACTIVE_BATCHES.get(key);
        Attempt next = RERUN.get(key);
        return current != null && find(current.batch(), id) != null
                || next != null && find(next.batch(), id) != null;
    }

    public static boolean isPreparing(String groupId) {
        String key = normalize(groupId);
        return !key.isEmpty() && PREPARING.contains(key);
    }

    /**
     * Whole-group pause. The group's current store membership decides the episodes, so an empty
     * list is valid and an episode added concurrently is still covered by the durable group flag.
     * For a legacy record whose groupId is its own episode id, the supplied list (or that id) is
     * the media3 fallback. Use {@link #pauseEpisode(Context, String, String)} for one episode.
     *
     * <p>Must be called on the main thread; a caller on another thread is posted there. Active,
     * queued and preparing episodes are all covered: an asynchronous prepare is cancelled and
     * re-checked before it can enqueue.</p>
     */
    public static void pause(Context context, String groupId, List<String> episodeIds) {
        if (!isMain()) {
            MAIN.post(() -> pause(context, groupId, episodeIds));
            return;
        }
        String key = normalize(groupId);
        if (key.isEmpty()) return;
        OfflineSeriesStore store = store(context);
        boolean known = store != null && store.hasSeries(key);
        // Invalidate before changing the durable flag so an in-flight resolve or media3 handoff
        // cannot slip through between the pause write and the epoch check.
        invalidateAttempt(key);
        List<String> ids = known ? groupIds(store, key) : legacyIds(key, episodeIds);
        if (known) {
            // A new whole-group pause covers every episode, so clear any single-episode release
            // before the durable group flag is written. A crash after this point still leaves
            // the group paused for all siblings instead of letting one episode slip through.
            clearGroupReleases(context, ids);
            store.setPaused(key, true);
            Attempt active = ACTIVE_BATCHES.get(key);
            if (active != null) PAUSED_BATCHES.put(key, active);
        }
        OfflineDownloads downloads = downloads(context);
        if (downloads == null) return;
        for (String id : ids) {
            downloads.cancelSeriesPrepare(id);
            if (known) downloads.pauseSeries(id);
            else downloads.pause(id);
        }
    }

    /**
     * Whole-group resume based on the group's current store membership. It reconnects approved
     * pending episodes and releases only a whole-group pause; a single-episode pause is never
     * released here. An empty list is valid, and a legacy record falls back to its supplied media3
     * ids. Use {@link #resumeEpisode(Context, String, String)} for one episode.
     */
    public static void resume(Context context, String groupId, List<String> episodeIds) {
        if (!isMain()) {
            MAIN.post(() -> resume(context, groupId, episodeIds));
            return;
        }
        String key = normalize(groupId);
        if (key.isEmpty()) return;
        OfflineSeriesStore store = store(context);
        OfflineDownloads downloads = downloads(context);
        boolean known = store != null && store.hasSeries(key);
        boolean groupPaused = known && store.isPaused(key);
        if (groupPaused) store.setPaused(key, false);
        if (downloads == null) return;
        if (!known) {
            for (String id : legacyIds(key, episodeIds)) downloads.resume(id);
            return;
        }
        List<String> ids = groupIds(store, key);
        // Whole-group resume clears every single-episode exception after the durable group flag
        // is off; the group's own pause decision, not a stale exception, now governs the group.
        downloads.clearReleasedFromGroupPause(ids);
        List<String> pending = new ArrayList<>();
        for (String id : ids) {
            if (groupPaused) downloads.resumeSeries(id);
            Download record = downloads.download(id);
            if (record == null && !store.isRemoved(key, id) && !downloads.isRemoved(id)
                    && episodeState(store, key, id) == OfflineSeriesStore.State.PENDING) {
                pending.add(id);
            }
        }
        if (groupPaused) downloads.startResumedSeries();
        Attempt pausedAttempt = PAUSED_BATCHES.remove(key);
        Batch paused = pausedAttempt == null ? null : pausedAttempt.batch();
        if (pending.isEmpty()) return;
        Batch batch = storedBatch(store, key, pending);
        Batch retained = selectEpisodes(paused, pending);
        // The persisted snapshot carries the current site binding; the in-memory one keeps
        // currentPlan for the playing episode, so retained stays first for episode order.
        if (retained != null) batch = batch == null ? retained : mergeBatches(retained, batch);
        if (batch != null) submit(context, key, batch);
    }

    /**
     * Pauses one exact episode without marking the whole group paused. Under a whole-group pause
     * this only acts on an episode that was individually released; already group-paused siblings
     * remain covered by the group flag. The group flag/reason is always kept so a later group
     * resume cannot release an individually paused episode.
     */
    public static void pauseEpisode(Context context, String groupId, String episodeId) {
        if (!isMain()) {
            MAIN.post(() -> pauseEpisode(context, groupId, episodeId));
            return;
        }
        String key = normalize(groupId);
        String id = normalize(episodeId);
        if (id.isEmpty()) return;
        OfflineSeriesStore store = store(context);
        if (store != null && store.isRemoved(key, id)) return;
        OfflineDownloads downloads = downloads(context);
        if (downloads == null) return;
        boolean groupPaused = store != null && store.isPaused(key);
        if (groupPaused && !downloads.isReleasedFromGroupPause(id)) return;
        downloads.invalidatePreparation(id);
        downloads.pause(id);
    }

    /**
     * Resumes one exact paused episode while preserving its progress. A stopped record is resumed
     * as-is even under a whole-group pause; a stored pending episode under a whole-group pause is
     * resolved and queued alone. The selected episode gets a durable single-episode release, the
     * whole-group pause flag stays set, and sibling paused or unfinished episodes are untouched.
     */
    public static boolean resumeEpisode(Context context, String groupId, String episodeId) {
        if (!isMain()) {
            MAIN.post(() -> resumeEpisode(context, groupId, episodeId));
            return true;
        }
        String key = normalize(groupId);
        String id = normalize(episodeId);
        if (id.isEmpty()) return false;
        OfflineSeriesStore store = store(context);
        if (store != null && store.isRemoved(key, id)) return false;
        OfflineDownloads downloads = downloads(context);
        if (downloads == null || downloads.isRemoved(id)) return false;
        Download record = downloads.download(id);
        if ((record == null || record.state == Download.STATE_FAILED) && downloads.heldPreparation(id)) {
            Batch retry = store == null ? null : storedBatch(store, key, List.of(id));
            if (retry == null) return false;
            downloads.releasePreparation(id);
            submit(context, key, attempt(key, retry));
            return true;
        }
        if (record != null) {
            if (record.state != Download.STATE_STOPPED) return false;
            return downloads.resumePaused(id);
        }
        if (downloads.isEpisodeBusy(id) || store == null) return false;
        if (!store.isPaused(key)) return false;
        if (episodeState(store, key, id) != OfflineSeriesStore.State.PENDING) return false;
        Batch batch = storedBatch(store, key, List.of(id));
        if (batch == null) return false;
        downloads.releaseFromGroupPause(id);
        submit(context, key, attempt(key, batch));
        return true;
    }

    /**
     * Restarts one exact unfinished episode from 0% while keeping its siblings paused. A stopped
     * record journals its restart and group-pause release atomically, then clears only its
     * incomplete cache and Media3 record before queuing the same identity again. A stored pending
     * episode under a whole-group pause is released and prepared alone; first add sweeps any
     * orphaned cache prefix for this exact id. The whole-group pause flag is never cleared.
     */
    public static boolean restartEpisode(Context context, String groupId, String episodeId) {
        if (!isMain()) {
            MAIN.post(() -> restartEpisode(context, groupId, episodeId));
            return true;
        }
        String key = normalize(groupId);
        String id = normalize(episodeId);
        if (id.isEmpty()) return false;
        OfflineSeriesStore store = store(context);
        if (store != null && store.isRemoved(key, id)) return false;
        OfflineDownloads downloads = downloads(context);
        if (downloads == null || downloads.isRemoved(id)) return false;
        Download record = downloads.download(id);
        if (store == null || !groupIds(store, key).contains(id) || downloads.replacing(id)) return false;
        OfflineSeriesStore.State state = episodeState(store, key, id);
        if (state == null || state == OfflineSeriesStore.State.SKIPPED) return false;
        if (record != null && record.state != Download.STATE_FAILED) return downloads.restartEpisode(id);
        Batch batch = storedBatch(store, key, List.of(id));
        if (batch == null) return record != null && downloads.restartEpisode(id);
        if (downloads.freshRequested(id)) return false;
        downloads.prepareFresh(id);
        downloads.discardPendingJournal(id);
        downloads.releasePreparation(id);
        if (submit(context, key, attempt(key, batch)) || preparingEpisode(key, id)) return true;
        downloads.finishPreparation(id, OfflineDownloads.removalEpoch(id));
        return false;
    }

    /**
     * Whether an old/failed episode still has enough original source identity to be resolved
     * again under the current subscription. False means the UI should tell the user to return to
     * the playback page and download it again.
     */
    public static boolean canResolve(Context context, String groupId, String episodeId) {
        String key = normalize(groupId);
        String id = normalize(episodeId);
        if (key.isEmpty() || id.isEmpty()) return false;
        OfflineSeriesStore store = store(context);
        if (store == null) return false;
        if (store.isRemoved(key, id)) return false;
        OfflineSeriesStore.GroupSource contextInfo = store.source(key);
        if (contextInfo == null || contextInfo.source() == null) return false;
        OfflineSeriesStore.Source source = contextInfo.source();
        String subscription = OfflineWiring.subscription();
        if (source.subscriptionFingerprint().isEmpty()
                || !source.subscriptionFingerprint().equals(OfflineSeriesStore.fingerprint(subscription))) {
            return false;
        }
        OfflineSeriesStore.SourceEpisode info = contextInfo.episodes().get(id);
        if (info == null || info.sourceId().isEmpty()) return false;
        DownloadTarget target = DownloadTarget.restore(source.siteKey(), subscription,
                info.vodId(), info.vodName(), source.lineKey(), info.lineName(), info.episodeKey(),
                info.episodeName(), info.qualityKey(), info.qualityName());
        return target != null && id.equals(target.getId());
    }

    /**
     * Retries only failed or old not-yet-enqueued episodes. An explicit {@code SKIPPED} decision is
     * terminal and is never resolved again. With a stored source context the original line and
     * quality are resolved again, so an expired media URL is replaced rather than replayed. A
     * legacy record without context falls back to retrying its existing media3 request; it is not
     * silently re-added after a delete because only a present failed record is touched.
     */
    public static void retry(Context context, String groupId, List<String> episodeIds) {
        if (!isMain()) {
            MAIN.post(() -> retry(context, groupId, episodeIds));
            return;
        }
        String key = normalize(groupId);
        if (key.isEmpty()) return;
        List<String> ids = ids(episodeIds);
        if (ids.isEmpty()) return;
        OfflineSeriesStore store = store(context);
        OfflineDownloads downloads = downloads(context);
        if (downloads == null) return;
        boolean known = store != null && store.hasSeries(key);
        if (!known) {
            for (String id : ids) downloads.retry(id);
            return;
        }
        if (store.isPaused(key)) return;
        List<String> candidates = new ArrayList<>();
        for (String id : ids) {
            OfflineSeriesStore.State state = episodeState(store, key, id);
            // An explicit unsupported/skip decision is terminal until the user starts a new
            // explicit download from the playback page. Retrying it would resolve it again.
            if (state == OfflineSeriesStore.State.SKIPPED) continue;
            if (store.isRemoved(key, id) || downloads.isRemoved(id)) continue;
            Download record = downloads.download(id);
            if (record == null) {
                if (state != OfflineSeriesStore.State.FAILED
                        && state != OfflineSeriesStore.State.PENDING) continue;
            } else if (record.state != Download.STATE_FAILED) {
                continue;
            }
            candidates.add(id);
        }
        if (candidates.isEmpty()) return;
        Batch all = storedBatch(store, key, candidates);
        if (all == null) {
            for (String id : candidates) {
                if (downloads.download(id) != null) downloads.retry(id);
            }
            return;
        }
        List<Episode> retryable = new ArrayList<>();
        for (String id : candidates) {
            Episode episode = find(all, id);
            if (episode != null) {
                retryable.add(episode);
            } else if (downloads.download(id) != null) {
                // Old context-less record: retry the existing request only.
                downloads.retry(id);
            }
        }
        if (retryable.isEmpty()) return;
        Batch batch = new Batch(all.id(), all.title(), all.subscriptionUrl(), all.siteKey(), all.lineKey(),
                all.lineLabel(), all.qualityLabel(), all.qualityPosition(), all.builtin(), all.useParse(),
                retryable, all.sourceBinding());
        submit(context, key, batch);
    }

    private static boolean submit(Context context, String key, Batch batch) {
        return submit(context, key, attempt(key, batch));
    }

    private static boolean submit(Context context, String key, Attempt attempt) {
        Batch batch = attempt.batch();
        if (!PREPARING.add(key)) {
            // A pause/resume can arrive while a worker is finishing. Run the newer request after
            // the current worker so an approved episode cannot be stranded.
            RERUN.merge(key, attempt, OfflineSeriesDownloads::mergeAttempts);
            return false;
        }
        ACTIVE_BATCHES.put(key, attempt);
        Context app = context.getApplicationContext();
        Context target = app == null ? context : app;
        Map<String, Long> removals = OfflineDownloads.captureRemovalEpochs(ids(batch));
        try {
            PREPARE_EXECUTOR.execute(() -> {
                try {
                    run(target, attempt, removals);
                } catch (Throwable ignored) {
                    // A single batch must not stop the preparation thread for later batches.
                } finally {
                    MAIN.post(() -> {
                        OfflineDownloads engine = downloads(target);
                        if (engine != null) removals.forEach(engine::finishPreparation);
                        ACTIVE_BATCHES.remove(key);
                        PREPARING.remove(key);
                        Attempt next = RERUN.remove(key);
                        if (next != null) {
                            scheduleRerun(target, key, next);
                        }
                    });
                }
            });
            return true;
        } catch (RuntimeException e) {
            ACTIVE_BATCHES.remove(key);
            PREPARING.remove(key);
            try {
                Map<String, String> details = new LinkedHashMap<>();
                details.put("groupId", batch.id());
                details.put("title", batch.title());
                Diagnostics.record(Diagnostics.CATEGORY_OFFLINE, "offline.series.start_failed",
                        "Series batch could not start: " + e.getClass().getSimpleName(), e, details);
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    /**
     * Runs a merged follow-up request after the current worker. Under a whole-group pause only
     * episodes with a durable single-episode release may run; the rest stay in the paused queue
     * for a later whole-group resume instead of being stranded or silently enabled.
     */
    private static void scheduleRerun(Context context, String key, Attempt next) {
        OfflineSeriesStore store = store(context);
        if (!isPaused(store, key)) {
            submit(context, key, next);
            return;
        }
        OfflinePendingStore pending = pendingStore(context);
        List<Episode> runnable = new ArrayList<>();
        List<Episode> held = new ArrayList<>();
        for (Episode episode : next.batch().episodes()) {
            String id = episode.target().getId();
            if (pending != null && pending.isReleasedFromGroupPause(id)) runnable.add(episode);
            else held.add(episode);
        }
        if (!runnable.isEmpty()) {
            submit(context, key, attempt(key, filterBatch(next.batch(), runnable)));
        }
        if (!held.isEmpty()) {
            PAUSED_BATCHES.merge(key, attempt(key, filterBatch(next.batch(), held)),
                    OfflineSeriesDownloads::mergeAttempts);
        }
    }

    private static Batch filterBatch(Batch source, List<Episode> episodes) {
        return new Batch(source.id(), source.title(), source.subscriptionUrl(), source.siteKey(),
                source.lineKey(), source.lineLabel(), source.qualityLabel(), source.qualityPosition(),
                source.builtin(), source.useParse(), episodes, source.sourceBinding());
    }

    @Nullable
    private static Batch selectEpisodes(@Nullable Batch batch, List<String> ids) {
        if (batch == null) return null;
        Set<String> selected = new HashSet<>(ids);
        List<Episode> episodes = new ArrayList<>();
        for (Episode episode : batch.episodes()) {
            if (selected.contains(episode.target().getId())) episodes.add(episode);
        }
        if (episodes.isEmpty()) return null;
        return new Batch(batch.id(), batch.title(), batch.subscriptionUrl(), batch.siteKey(), batch.lineKey(),
                batch.lineLabel(), batch.qualityLabel(), batch.qualityPosition(), batch.builtin(),
                batch.useParse(), episodes, batch.sourceBinding());
    }

    /**
     * Merge queued rerun requests instead of overwriting them. A retry subset must not hide a
     * pending resume, and the episode order in the current batch is kept; only new ids append.
     * Batches whose source identity differs are never mixed: the newer submission replaces the
     * stale attempt's metadata.
     */
    private static Batch mergeBatches(Batch first, Batch second) {
        if (first == null) return second;
        if (second == null || !first.id().equals(second.id())) return second == null ? first : second;
        if (!sameSource(first, second)) return second;
        Map<String, Episode> episodes = new LinkedHashMap<>();
        for (Episode episode : first.episodes()) episodes.putIfAbsent(episode.target().getId(), episode);
        for (Episode episode : second.episodes()) episodes.putIfAbsent(episode.target().getId(), episode);
        return new Batch(second.id(), second.title(), second.subscriptionUrl(), second.siteKey(),
                second.lineKey(), second.lineLabel(), second.qualityLabel(), second.qualityPosition(),
                second.builtin(), second.useParse(), new ArrayList<>(episodes.values()), second.sourceBinding());
    }

    private static boolean sameSource(Batch first, Batch second) {
        return OfflineSelectionRules.sameSource(
                new OfflineSelectionRules.SourceKey(first.subscriptionUrl(), first.siteKey(), first.lineKey(),
                        first.qualityPosition(), first.builtin(), first.useParse()),
                new OfflineSelectionRules.SourceKey(second.subscriptionUrl(), second.siteKey(), second.lineKey(),
                        second.qualityPosition(), second.builtin(), second.useParse()));
    }

    private static Attempt mergeAttempts(Attempt first, Attempt second) {
        if (first == null) return second;
        if (second == null) return first;
        String key = second.batch().id();
        if (!sameSource(first.batch(), second.batch())) {
            // The old worker must stop using its stale site binding; the newer attempt starts
            // under a fresh epoch after the invalidation bump.
            invalidateAttempt(key);
            return new Attempt(second.batch(), epoch(key));
        }
        return new Attempt(mergeBatches(first.batch(), second.batch()), Math.max(first.epoch(), second.epoch()));
    }

    private static void run(Context context, Attempt attempt, Map<String, Long> removals) {
        Batch batch = attempt.batch();
        String groupId = batch.id();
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

        if (invalidated(groupId, attempt.epoch())) return;
        if (downloads == null) {
            for (Episode episode : batch.episodes()) {
                String id = episode.target().getId();
                if (groupPausedFor(context, store, groupId, id)
                        || invalidated(groupId, attempt.epoch())) break;
                if (isRemoved(store, groupId, id)) continue;
                update(store, groupId, id, OfflineSeriesStore.State.FAILED,
                        OfflineSeriesStore.Reason.PREPARATION_FAILED);
            }
            return;
        }

        for (Episode episode : batch.episodes()) {
            String id = episode.target().getId();
            if (groupPausedFor(context, store, groupId, id)
                    || invalidated(groupId, attempt.epoch())) break;
            try {
                if (isRemoved(store, groupId, id) || downloads.isRemoved(id) || downloads.heldPreparation(id)) continue;
                if (removed(removals, id)) {
                    update(store, groupId, id, OfflineSeriesStore.State.PENDING);
                    continue;
                }
                int state = requestState(downloads, id);
                if (state == OfflineDownloads.SERIES_REUSABLE) {
                    update(store, groupId, id, OfflineSeriesStore.State.QUEUED);
                    continue;
                }
                if (state == OfflineDownloads.SERIES_BUSY || state == OfflineDownloads.SERIES_REMOVING) {
                    state = settle(downloads, id);
                    if (removed(removals, id)) {
                        update(store, groupId, id, OfflineSeriesStore.State.PENDING);
                        continue;
                    }
                    if (state == OfflineDownloads.SERIES_REUSABLE) {
                        update(store, groupId, id, OfflineSeriesStore.State.QUEUED);
                        continue;
                    }
                    if (state == OfflineDownloads.SERIES_BUSY || state == OfflineDownloads.SERIES_REMOVING) {
                        // Still owned by another operation: leave it retry-ready, not queued.
                        update(store, groupId, id, OfflineSeriesStore.State.PENDING);
                        continue;
                    }
                }
                if (groupPausedFor(context, store, groupId, id)
                        || invalidated(groupId, attempt.epoch())) break;
                if (!onMain(() -> OfflineWiring.matchesSource(batch))) {
                    recordResolutionIssue(store, groupId, id, OfflineSeriesStore.Reason.SOURCE_CHANGED);
                    continue;
                }

                SourceResolver.Resolution resolution;
                try {
                    resolution = resolve(batch, episode, attempt.epoch());
                } catch (AttemptInvalidatedException e) {
                    if (!removed(removals, id)) update(store, groupId, id, OfflineSeriesStore.State.PENDING);
                    break;
                } catch (Exception e) {
                    if (invalidated(groupId, attempt.epoch())) {
                        if (!removed(removals, id)) update(store, groupId, id, OfflineSeriesStore.State.PENDING);
                        break;
                    }
                    if (groupPausedFor(context, store, groupId, id)) break;
                    update(store, groupId, id, removed(removals, id)
                            ? OfflineSeriesStore.State.PENDING
                            : OfflineSeriesStore.State.FAILED,
                            removed(removals, id) ? null : OfflineSeriesStore.Reason.RESOLUTION_FAILED, e);
                    continue;
                }
                if (removed(removals, id)) {
                    update(store, groupId, id, OfflineSeriesStore.State.PENDING);
                    continue;
                }
                if (groupPausedFor(context, store, groupId, id)
                        || invalidated(groupId, attempt.epoch())) {
                    update(store, groupId, id, OfflineSeriesStore.State.PENDING);
                    break;
                }
                if (!onMain(() -> OfflineWiring.matchesSource(batch))) {
                    recordResolutionIssue(store, groupId, id, OfflineSeriesStore.Reason.SOURCE_CHANGED);
                    continue;
                }
                DownloadPlan plan = resolution.plan();
                if (plan == null || plan.getRejection() != null) {
                    recordResolutionIssue(store, groupId, id, resolution.reason());
                    continue;
                }
                if (plan.getTarget() == null || !id.equals(plan.getTarget().getId())) {
                    update(store, groupId, id, OfflineSeriesStore.State.SKIPPED, OfflineSeriesStore.Reason.TARGET_CHANGED);
                    continue;
                }

                Exception error = enqueue(context, downloads, store, attempt, id, episode, plan,
                        removalEpoch(removals, id));
                if (removed(removals, id)) {
                    update(store, groupId, id, OfflineSeriesStore.State.PENDING);
                    continue;
                }
                if (groupPausedFor(context, store, groupId, id)
                        || invalidated(groupId, attempt.epoch())) {
                    update(store, groupId, id, OfflineSeriesStore.State.PENDING);
                    break;
                }
                if (error != null) {
                    if (isPreparationCancelled(error)) {
                        // Pause/cancel is not a source or preparation failure. Leave it retry-ready
                        // for the queued rerun instead of showing a failure reason.
                        update(store, groupId, id, OfflineSeriesStore.State.PENDING);
                    } else {
                        update(store, groupId, id, OfflineSeriesStore.State.FAILED, failureReason(error), error);
                    }
                    continue;
                }
                int after = requestState(downloads, id);
                if (after != OfflineDownloads.SERIES_FAILED) {
                    update(store, groupId, id, after == OfflineDownloads.SERIES_REUSABLE
                            ? OfflineSeriesStore.State.QUEUED
                            : OfflineSeriesStore.State.PENDING);
                }
            } catch (Exception e) {
                if (invalidated(groupId, attempt.epoch())) {
                    if (!removed(removals, id)) update(store, groupId, id, OfflineSeriesStore.State.PENDING);
                    break;
                }
                if (groupPausedFor(context, store, groupId, id)) break;
                update(store, groupId, id, removed(removals, id)
                        ? OfflineSeriesStore.State.PENDING
                        : OfflineSeriesStore.State.FAILED,
                        removed(removals, id) ? null : failureReason(e), e);
            }
        }
    }

    private static List<String> ids(Batch batch) {
        List<String> ids = new ArrayList<>(batch.episodes().size());
        for (Episode episode : batch.episodes()) ids.add(episode.target().getId());
        return ids;
    }

    private static List<String> ids(@Nullable List<String> values) {
        if (values == null || values.isEmpty()) return List.of();
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String value : values) {
            String id = normalize(value);
            if (!id.isEmpty()) result.add(id);
        }
        return new ArrayList<>(result);
    }

    /** Current store membership of a group, read at action time rather than from the caller list. */
    private static List<String> groupIds(@Nullable OfflineSeriesStore store, String groupId) {
        if (store == null) return List.of();
        OfflineSeriesStore.Series group = findGroup(store, groupId);
        if (group == null) return List.of();
        List<String> all = new ArrayList<>(group.episodes().size());
        for (OfflineSeriesStore.Episode episode : group.episodes()) all.add(episode.id());
        return all;
    }

    /** A legacy card uses its record id as the group id; keep the supplied list as a fallback. */
    private static List<String> legacyIds(String groupId, @Nullable List<String> values) {
        List<String> ids = ids(values);
        if (!ids.isEmpty()) return ids;
        return groupId == null || groupId.trim().isEmpty() ? List.of() : List.of(groupId.trim());
    }

    @Nullable
    private static Batch storedBatch(OfflineSeriesStore store, String groupId, List<String> requested) {
        OfflineSeriesStore.GroupSource context = store.source(groupId);
        if (context == null || context.source() == null) return null;
        OfflineSeriesStore.Series group = findGroup(store, groupId);
        if (group == null) return null;
        OfflineSeriesStore.Source source = context.source();
        String subscription = OfflineWiring.subscription();
        if (source.subscriptionFingerprint().isEmpty()
                || !source.subscriptionFingerprint().equals(OfflineSeriesStore.fingerprint(subscription))) {
            return null;
        }
        Set<String> wanted = new HashSet<>(requested);
        List<Episode> episodes = new ArrayList<>();
        for (OfflineSeriesStore.Episode stored : group.episodes()) {
            if (!wanted.isEmpty() && !wanted.contains(stored.id())) continue;
            OfflineSeriesStore.SourceEpisode info = context.episodes().get(stored.id());
            if (info == null || info.sourceId().isEmpty()) continue;
            DownloadTarget target = DownloadTarget.restore(source.siteKey(), subscription,
                    info.vodId(), info.vodName(), source.lineKey(), info.lineName(), info.episodeKey(),
                    info.episodeName(), info.qualityKey(), info.qualityName());
            // Only regroup an exact identity. A title match or a stale row must stay an orphan card.
            if (target == null || !stored.id().equals(target.getId())) continue;
            episodes.add(new Episode(target, info.sourceId(), null));
        }
        if (episodes.isEmpty()) return null;
        return new Batch(groupId, group.title(), subscription, source.siteKey(), source.lineKey(),
                source.lineLabel(), source.qualityLabel(), source.qualityPosition(), source.builtin(),
                source.useParse(), episodes);
    }

    static boolean openOnline(Activity activity, OfflineSeriesStore store, String groupId) {
        SourceResolver host = OfflineWiring.resolver();
        Batch batch = host == null ? null : storedBatch(store, groupId, List.of());
        if (batch == null) return false;
        for (Episode episode : batch.episodes()) {
            DownloadTarget target = episode.target();
            if (groupId.equals(target.getGroupId())) return host.openOnline(activity, target);
        }
        return false;
    }

    /**
     * Rebuilds the follow candidate for a stored download group from its approved source context.
     * Returns {@code null} for legacy groups without source context or when the current
     * subscription no longer matches the stored fingerprint.
     */
    @Nullable
    public static OfflineFollowCandidate followCandidate(@Nullable Context context,
                                                         @Nullable String groupId) {
        String key = normalize(groupId);
        if (key.isEmpty()) return null;
        OfflineSeriesStore store = store(context);
        if (store == null) return null;
        Batch batch = storedBatch(store, key, List.of());
        if (batch == null || batch.episodes().isEmpty()) return null;
        List<OfflineFollowCandidate.Episode> episodes = new ArrayList<>(batch.episodes().size());
        String vodId = "";
        for (Episode episode : batch.episodes()) {
            DownloadTarget target = episode.target();
            if (vodId.isEmpty()) vodId = target.getVodId();
            episodes.add(new OfflineFollowCandidate.Episode(target, episode.sourceId()));
        }
        if (vodId.isEmpty()) return null;
        OfflineFollowCandidate candidate = new OfflineFollowCandidate(batch.title(),
                batch.subscriptionUrl(), batch.siteKey(), vodId, batch.lineKey(), batch.lineLabel(),
                batch.qualityLabel(), batch.qualityPosition(), batch.builtin(), batch.useParse(),
                episodes);
        return candidate.groupId() == null ? null : candidate;
    }

    @Nullable
    private static OfflineSeriesStore.Series findGroup(OfflineSeriesStore store, String groupId) {
        try {
            for (OfflineSeriesStore.Series group : store.list()) {
                if (group.id().equals(groupId)) return group;
            }
        } catch (RuntimeException ignored) {
            // A missing or unreadable library means there is no context to resolve again.
        }
        return null;
    }

    @Nullable
    private static Episode find(Batch batch, String episodeId) {
        for (Episode episode : batch.episodes()) {
            if (episode.target().getId().equals(episodeId)) return episode;
        }
        return null;
    }

    private static OfflineSeriesStore.State episodeState(OfflineSeriesStore store, String groupId, String episodeId) {
        OfflineSeriesStore.Series group = findGroup(store, groupId);
        if (group == null) return OfflineSeriesStore.State.PENDING;
        for (OfflineSeriesStore.Episode episode : group.episodes()) {
            if (episode.id().equals(episodeId)) return episode.state();
        }
        return OfflineSeriesStore.State.PENDING;
    }

    private static OfflineSeriesStore.Source source(Batch batch) {
        return new OfflineSeriesStore.Source(OfflineSeriesStore.fingerprint(batch.subscriptionUrl()),
                batch.siteKey(), batch.lineKey(),
                batch.lineLabel(), batch.qualityLabel(), batch.qualityPosition(), batch.builtin(),
                batch.useParse());
    }

    private static Map<String, OfflineSeriesStore.SourceEpisode> sourceEpisodes(Batch batch) {
        Map<String, OfflineSeriesStore.SourceEpisode> result = new HashMap<>();
        for (Episode episode : batch.episodes()) {
            DownloadTarget target = episode.target();
            String id = target.getId();
            if (id.isEmpty() || episode.sourceId().isEmpty()) continue;
            result.put(id, new OfflineSeriesStore.SourceEpisode(episode.sourceId(), target.getVodId(),
                    target.getVodName(), target.getLineName(), target.getEpisodeKey(),
                    target.getEpisodeName(), target.getQualityKey(), target.getQualityName()));
        }
        return result;
    }

    private static boolean isPaused(@Nullable OfflineSeriesStore store, String groupId) {
        if (store == null) return false;
        try {
            return store.isPaused(groupId);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** True when the group pause still covers this exact episode (it has no durable release). */
    private static boolean groupPausedFor(@Nullable Context context, @Nullable OfflineSeriesStore store,
                                          String groupId, String episodeId) {
        if (!isPaused(store, groupId)) return false;
        OfflinePendingStore pending = pendingStore(context);
        return pending == null || !pending.isReleasedFromGroupPause(episodeId);
    }

    private static void clearGroupReleases(@Nullable Context context, Collection<String> ids) {
        OfflinePendingStore pending = pendingStore(context);
        if (pending != null) pending.clearReleasedFromGroupPause(ids);
    }

    @Nullable
    private static OfflinePendingStore pendingStore(@Nullable Context context) {
        Context app = application(context);
        if (app == null) return null;
        try {
            return new OfflinePendingStore(app);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static Attempt attempt(String key, Batch batch) {
        return new Attempt(batch, epoch(key));
    }

    private static long epoch(String key) {
        Long value = ATTEMPT_EPOCHS.get(key);
        return value == null ? 0L : value;
    }

    private static boolean valid(String key, long epoch) {
        return epoch(key) == epoch;
    }

    private static boolean invalidated(String key, long epoch) {
        return !valid(key, epoch);
    }

    /** Pauses invalidate only the currently started attempts; a later resume captures a new epoch. */
    private static void invalidateAttempt(String key) {
        ATTEMPT_EPOCHS.merge(key, 1L, Long::sum);
        ResolveHandle handle = RESOLVING.get(key);
        if (handle != null && invalidated(key, handle.epoch())) {
            if (RESOLVING.remove(key, handle)) handle.future().cancel(true);
        }
    }

    private static boolean attemptStopped(@Nullable Context context, @Nullable OfflineSeriesStore store,
                                          Attempt attempt, String episodeId) {
        try {
            if (groupPausedFor(context, store, attempt.batch().id(), episodeId)) return true;
            if (invalidated(attempt.batch().id(), attempt.epoch())) return true;
            return !OfflineWiring.matchesSource(attempt.batch());
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    private static boolean isRemoved(@Nullable OfflineSeriesStore store, String groupId, String episodeId) {
        if (store == null) return false;
        try {
            return store.isRemoved(groupId, episodeId);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean isPreparationCancelled(@Nullable Exception error) {
        return error instanceof IOException
                && OfflineDownloads.PREPARE_CANCELLED.equals(error.getMessage());
    }

    @Nullable
    private static OfflineSeriesStore store(@Nullable Context context) {
        Context app = application(context);
        if (app == null) return null;
        try {
            return new OfflineSeriesStore(app);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    @Nullable
    private static OfflineDownloads downloads(@Nullable Context context) {
        Context app = application(context);
        if (app == null) return null;
        try {
            return onMain(() -> OfflineDownloads.get(app));
        } catch (Exception ignored) {
            return null;
        }
    }

    @Nullable
    private static Context application(@Nullable Context context) {
        if (context == null) return null;
        Context app = context.getApplicationContext();
        return app == null ? context : app;
    }

    private static boolean isMain() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    private static String normalize(@Nullable String value) {
        return value == null ? "" : value.trim();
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

    private static SourceResolver.Resolution resolve(Batch batch, Episode episode, long epoch) throws Exception {
        String key = batch.id();
        if (invalidated(key, epoch)) throw new AttemptInvalidatedException();
        awaitStaleResolver(key, epoch);
        if (invalidated(key, epoch)) throw new AttemptInvalidatedException();

        Future<SourceResolver.Resolution> future;
        try {
            future = RESOLVER_EXECUTOR.submit(() -> {
                ResolveOwner owner = new ResolveOwner(key, epoch);
                if (!RESOLVER_OWNER.compareAndSet(null, owner)) {
                    throw new IOException("Series episode resolution is still busy");
                }
                try {
                    if (invalidated(key, epoch)) throw new AttemptInvalidatedException();
                    return OfflineWiring.resolve(batch, episode);
                } finally {
                    RESOLVER_OWNER.compareAndSet(owner, null);
                }
            });
        } catch (RuntimeException e) {
            throw new IOException("Series episode resolution is unavailable", e);
        }
        ResolveHandle handle = new ResolveHandle(key, epoch, future);
        RESOLVING.put(key, handle);
        try {
            // A pause may have arrived between the submission and this registration.
            if (invalidated(key, epoch)) {
                future.cancel(true);
                throw new AttemptInvalidatedException();
            }
            SourceResolver.Resolution resolution = future.get(RESOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (invalidated(key, epoch)) throw new AttemptInvalidatedException();
            return resolution;
        } catch (TimeoutException e) {
            future.cancel(true);
            if (invalidated(key, epoch)) throw new AttemptInvalidatedException();
            throw new IOException("Series episode resolution timed out", e);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            if (invalidated(key, epoch)) throw new AttemptInvalidatedException();
            throw new IOException("Series episode resolution interrupted", e);
        } catch (CancellationException e) {
            if (invalidated(key, epoch)) throw new AttemptInvalidatedException();
            throw new IOException("Series episode resolution cancelled", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof AttemptInvalidatedException) throw (AttemptInvalidatedException) cause;
            if (invalidated(key, epoch)) throw new AttemptInvalidatedException();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException("Series episode resolution failed", cause);
        } finally {
            RESOLVING.remove(key, handle);
        }
    }

    /**
     * A resumed group may find its own previously cancelled resolver still unwinding. Wait a
     * short bounded time for that stale owner only; a different group or a valid owner still
     * means the single resolver is busy and the episode is retryable.
     */
    private static void awaitStaleResolver(String key, long epoch) throws Exception {
        ResolveOwner owner = RESOLVER_OWNER.get();
        if (owner == null) return;
        if (!owner.groupId().equals(key) || valid(key, owner.epoch())) {
            throw new IOException("Series episode resolution is still busy");
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RESOLVE_CANCEL_WAIT_MS);
        while (RESOLVER_OWNER.get() == owner) {
            if (invalidated(key, epoch)) throw new AttemptInvalidatedException();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(20)));
        }
        if (RESOLVER_OWNER.get() != null) {
            throw new IOException("Series episode resolution is still busy");
        }
    }

    private static Exception enqueue(Context context, OfflineDownloads downloads,
                                     @Nullable OfflineSeriesStore store, Attempt attempt,
                                     String id, Episode episode, DownloadPlan plan, long removalEpoch) throws Exception {
        Batch batch = attempt.batch();
        if (OfflineDownloads.removalChanged(id, removalEpoch)) return null;
        if (groupPausedFor(context, store, batch.id(), id)
                || invalidated(batch.id(), attempt.epoch())) return null;
        CountDownLatch settled = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        ConsumerCallback callback = new ConsumerCallback(settled, error);
        AtomicBoolean abandoned = new AtomicBoolean();
        // Keep the same invalidation checks through the final Media3 handoff, including a deferred add.
        BooleanSupplier stopped = () -> abandoned.get() || OfflineDownloads.removalChanged(id, removalEpoch)
                || attemptStopped(context, store, attempt, id);
        try {
            boolean started = onMain(() -> {
                if (stopped.getAsBoolean()) return false;
                downloads.enqueueSeries(id, episode.target().getDisplayTitle(), plan.getUri(), plan.getMimeType(),
                        plan.getHeaders(), callback, removalEpoch, stopped);
                return true;
            });
            if (!started) return null;
            if (settled.await(ENQUEUE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return error.get();
            abandoned.set(true);
            try {
                onMain(() -> {
                    downloads.cancelSeriesPrepare(id);
                    return null;
                });
            } catch (Exception ignored) {
                // The prepare is already gone or the main thread is unavailable.
            }
            return new IOException("Download preparation timed out");
        } catch (Exception e) {
            abandoned.set(true);
            throw e;
        }
    }

    /**
     * Maps a media3 prepare/add failure to the closest reason the user can act on.
     *
     * <p>Preparation fetches the manifest, so an HTTP status arrives here, not in the transfer
     * callback. Without this mapping every preparation failure collapses into a generic reason and
     * a 403 looks identical to a timeout.</p>
     */
    private static OfflineSeriesStore.Reason failureReason(@Nullable Exception error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpDataSource.InvalidResponseCodeException response) {
                return OfflineSeriesStore.Reason.fromHttpCode(response.responseCode);
            }
        }
        return OfflineSeriesStore.Reason.PREPARATION_FAILED;
    }

    private static void recordResolutionIssue(@Nullable OfflineSeriesStore store, String groupId,
                                              String id, @Nullable OfflineSeriesStore.Reason reason) {
        boolean retryable = reason != null && reason.isRetryableResolutionIssue();
        update(store, groupId, id, retryable ? OfflineSeriesStore.State.FAILED : OfflineSeriesStore.State.SKIPPED,
                reason);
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

    private static void save(@Nullable OfflineSeriesStore store, OfflineSeriesStore.Series series, Batch batch) {
        if (store == null) return;
        try {
            store.save(series, source(batch), sourceEpisodes(batch));
        } catch (RuntimeException ignored) {
            // Preparation still has value even if the visible list cannot be written.
        }
    }

    private static void update(@Nullable OfflineSeriesStore store, String seriesId, String episodeId, OfflineSeriesStore.State state) {
        update(store, seriesId, episodeId, state, null);
    }

    private static void update(@Nullable OfflineSeriesStore store, String seriesId, String episodeId, OfflineSeriesStore.State state,
                               @Nullable OfflineSeriesStore.Reason reason) {
        update(store, seriesId, episodeId, state, reason, null);
    }

    private static void update(@Nullable OfflineSeriesStore store, String seriesId, String episodeId, OfflineSeriesStore.State state,
                               @Nullable OfflineSeriesStore.Reason reason, @Nullable Throwable error) {
        if (store != null) {
            try {
                store.update(seriesId, episodeId, state, reason);
            } catch (RuntimeException ignored) {
                // Keep preparing the remaining episodes.
            }
        }
        if (state == OfflineSeriesStore.State.FAILED) reportEpisodeFailure(seriesId, episodeId, reason, error);
    }

    private static void reportEpisodeFailure(String seriesId, String episodeId,
                                             @Nullable OfflineSeriesStore.Reason reason, @Nullable Throwable error) {
        try {
            Map<String, String> details = new LinkedHashMap<>();
            details.put("groupId", seriesId == null ? "" : seriesId);
            details.put("episodeId", episodeId == null ? "" : episodeId);
            if (reason != null) details.put("reason", reason.name());
            String message = "Series episode failed" + (reason == null ? "" : ": " + reason.name());
            Diagnostics.record(Diagnostics.CATEGORY_OFFLINE, "offline.series.episode_failed", message, error, details);
        } catch (Throwable ignored) {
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

    /** One submitted batch plus the pause epoch it was started under. */
    private record Attempt(Batch batch, long epoch) {
    }

    private record ResolveOwner(String groupId, long epoch) {
    }

    private record ResolveHandle(String groupId, long epoch, Future<?> future) {
    }

    /** A pause invalidated the attempt while its resolve was running. This is not retryable. */
    private static final class AttemptInvalidatedException extends IOException {

        private AttemptInvalidatedException() {
            super("Series download attempt was invalidated");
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

    /** One selected episode and how it will be counted on confirmation. */
    public record SelectionEntry(String id, OfflineSelectionRules.Bucket bucket) {
    }

    /**
     * Preview summary for a selected episode list. {@code added} counts new or re-approved removed
     * episodes; {@code existing} counts reusable, busy, failed and skipped episodes already in the
     * list; {@code failed} is the failed subset of existing.
     */
    public record SelectionSummary(List<SelectionEntry> entries, int total, int added, int existing, int failed) {
    }

    /** Outcome of a selection submission. */
    public record StartResult(boolean accepted, int added, int existing, int failed, boolean deferred, boolean paused) {
    }

    /** One episode in the approved snapshot. */
    public record Episode(DownloadTarget target, String sourceId, @Nullable DownloadPlan currentPlan) {

        public Episode {
            target = Objects.requireNonNull(target, "target");
            sourceId = sourceId == null ? "" : sourceId;
        }
    }

    /**
     * Immutable snapshot of the line, quality and episode list the user approved.
     *
     * <p>{@code sourceBinding} is the host's own site context for {@code siteKey}, obtained from
     * {@link OfflineWiring#bind(String)} and never inspected here. It lets the host prove that a
     * batch still belongs to the site it was snapshotted from.</p>
     */
    public record Batch(String id, String title, String subscriptionUrl, String siteKey, String lineKey,
                        String lineLabel, String qualityLabel, int qualityPosition, boolean builtin,
                        boolean useParse, List<Episode> episodes, @Nullable Object sourceBinding) {

        public Batch(String id, String title, String subscriptionUrl, String siteKey, String lineKey,
                     String lineLabel, String qualityLabel, int qualityPosition, boolean builtin,
                     boolean useParse, List<Episode> episodes) {
            this(id, title, subscriptionUrl, siteKey, lineKey, lineLabel, qualityLabel, qualityPosition,
                    builtin, useParse, episodes, OfflineWiring.bind(siteKey));
        }

        public Batch {
            id = Objects.requireNonNull(id, "id").trim();
            title = title == null ? "" : title;
            subscriptionUrl = subscriptionUrl == null ? "" : subscriptionUrl;
            siteKey = siteKey == null ? "" : siteKey;
            lineKey = lineKey == null ? "" : lineKey;
            lineLabel = lineLabel == null ? "" : lineLabel;
            qualityLabel = qualityLabel == null ? "" : qualityLabel;
            LinkedHashMap<String, Episode> unique = new LinkedHashMap<>();
            if (episodes != null) {
                for (Episode episode : episodes) {
                    if (episode == null || episode.target() == null) continue;
                    unique.putIfAbsent(episode.target().getId(), episode);
                }
            }
            episodes = List.copyOf(unique.values());
        }
    }
}
