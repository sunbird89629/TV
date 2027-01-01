package com.fongmi.download;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.media3.common.MediaItem;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.NoOpCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.offline.DefaultDownloadIndex;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.offline.DownloadCursor;
import androidx.media3.exoplayer.offline.DownloadHelper;
import androidx.media3.exoplayer.offline.DownloadManager;
import androidx.media3.exoplayer.offline.DownloadRequest;
import androidx.media3.exoplayer.offline.DownloadService;
import androidx.media3.exoplayer.scheduler.Requirements;

import com.fongmi.diagnostics.Diagnostics;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

/**
 * Public entry point for mobile offline downloads.
 *
 * <p>All methods are intended to be called on the main thread. The manager is created on the
 * main thread and its callbacks stay there. The cache lives in the app files directory (not the
 * cache directory) so completed downloads survive system cache trimming.</p>
 */
public final class OfflineDownloads {

    /** Stop reason used by {@link #pause(String)}. */
    public static final int STOP_REASON_PAUSED = 1;

    /**
     * Stop reason used by a whole-group pause. Keeping it distinct from {@link #STOP_REASON_PAUSED}
     * lets a group resume release only the pauses it owns; a single-episode pause is left stopped.
     */
    static final int STOP_REASON_SERIES_PAUSED = 2;

    /** Existing request state used by whole-series preparation. */
    static final int SERIES_NONE = 0;
    static final int SERIES_REUSABLE = 1;
    static final int SERIES_FAILED = 2;
    static final int SERIES_BUSY = 3;
    static final int SERIES_REMOVING = 4;
    static final String PREPARE_CANCELLED = "Series download preparation was cancelled";

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<String, SeriesPrepare> SERIES_HELPERS = new HashMap<>();
    private static final Set<DownloadHelper> RELEASED_HELPERS = Collections.newSetFromMap(new WeakHashMap<>());
    private static volatile OfflineDownloads instance;


    private final Context context;
    private final SimpleCache cache;
    private final DefaultDownloadIndex downloadIndex;
    private final DownloadManager manager;
    private final OfflinePendingStore pendingStore;
    private final OfflineWatchHistory watchHistory;
    private final ExecutorService sweeper;
    private final ExecutorService downloadExecutor;
    private final Map<String, Pending> pending = new HashMap<>();
    private final Set<String> clearing = new HashSet<>();

    private boolean restoredPending;

    private OfflineDownloads(Context context) {
        this.context = context.getApplicationContext();
        this.watchHistory = new OfflineWatchHistory(this.context);
        File directory = new File(this.context.getFilesDir(), "offline-downloads");
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IllegalStateException("Unable to create offline download directory");
        }
        StandaloneDatabaseProvider databaseProvider = new StandaloneDatabaseProvider(this.context);
        this.cache = new SimpleCache(directory, new NoOpCacheEvictor(), databaseProvider);
        this.downloadIndex = new DefaultDownloadIndex(databaseProvider);
        this.sweeper = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "offline-download-sweep"));
        this.downloadExecutor = Executors.newFixedThreadPool(2, runnable -> new Thread(runnable, "offline-download-io"));
        this.manager = new DownloadManager(this.context, downloadIndex, new OfflineDownloaderFactory(cache, downloadExecutor));
        OfflineDownloadSettings settings = OfflineDownloadSettings.get(this.context);
        this.manager.setMaxParallelDownloads(settings.maxParallel());
        this.manager.setRequirements(settings.wifiOnly()
                ? new Requirements(Requirements.NETWORK_UNMETERED)
                : DownloadManager.DEFAULT_REQUIREMENTS);
        this.pendingStore = new OfflinePendingStore(this.context);
        this.manager.addListener(new DownloadManager.Listener() {
            @Override
            public void onDownloadChanged(DownloadManager downloadManager, Download download, @Nullable Exception finalException) {
                onChanged(download);
                if (download.state == Download.STATE_FAILED && finalException != null) {
                    recordTransferFailure(download, finalException);
                }
            }

            @Override
            public void onDownloadRemoved(DownloadManager downloadManager, Download download) {
                onRemoved(download);
            }
        });
        restoreStopReasons();
        restorePending();
    }

    public static OfflineDownloads get(Context context) {
        OfflineDownloads local = instance;
        if (local != null) return local;
        synchronized (LOCK) {
            local = instance;
            if (local == null) {
                checkMainThread();
                local = new OfflineDownloads(Objects.requireNonNull(context, "context"));
                instance = local;
                local.startIfNeeded();
            }
        }
        return local;
    }

    /**
     * Adds a new download, or refreshes an existing download with the same id.
     *
     * <p>The callback is invoked on the main thread with {@code null} once the request was handed
     * to the download manager. The initial prepare/inspection happens asynchronously; a validation
     * failure is reported through the callback. When the id already exists with a different URL,
     * MIME type, header set or track selection, the old download and its complete cache prefix are
     * removed before the replacement is queued.</p>
     */
    public void enqueue(String id, String title, Uri uri, @Nullable String mimeType, Map<String, String> headers, Consumer<Exception> callback) {
        Consumer<Exception> safeCallback = callback == null ? ignored -> { } : callback;
        if (!isMainThread()) {
            MAIN.post(() -> enqueue(id, title, uri, mimeType, headers, safeCallback));
            return;
        }
        Consumer<Exception> report = error -> {
            if (error != null) reportPrepareFailure(id, title, error);
            safeCallback.accept(error);
        };
        if (id == null || id.trim().isEmpty()) {
            report.accept(new IllegalArgumentException("Missing download id"));
            return;
        }
        pendingStore.clearRemoved(id);
        try {
            String resolvedMime = OfflineMedia.resolveMime(uri, mimeType);
            Map<String, String> safeHeaders = OfflineRequestData.sanitize(headers);
            byte[] data = OfflineRequestData.encode(title, safeHeaders);
            MediaItem mediaItem = new MediaItem.Builder()
                    .setMediaId(id)
                    .setUri(uri)
                    .setMimeType(resolvedMime)
                    .build();
            DownloadHelper helper = new DownloadHelper.Factory()
                    .setDataSourceFactory(OfflineDownloaderFactory.upstream(safeHeaders))
                    .setRenderersFactory(new DefaultRenderersFactory(context))
                    .create(mediaItem);
            long token = Token.next(id);
            helper.prepare(new DownloadHelper.Callback() {
                @Override
                public void onPrepared(DownloadHelper prepared, boolean tracksInfoAvailable) {
                    if (!Token.consume(id, token)) {
                        prepared.release();
                        report.accept(new IOException("Download request was superseded"));
                        return;
                    }
                    try {
                        OfflineMedia.inspect(prepared, resolvedMime);
                        DownloadRequest built = prepared.getDownloadRequest(id, data);
                        DownloadRequest request = OfflineMedia.buildRequest(id, uri, resolvedMime, built, data);
                        OfflineMedia.validateRequest(request, resolvedMime);
                        enqueuePrepared(request, report);
                    } catch (Exception e) {
                        report.accept(asException(e));
                    } finally {
                        prepared.release();
                    }
                }

                @Override
                public void onPrepareError(DownloadHelper failed, IOException e) {
                    if (!Token.consume(id, token)) {
                        failed.release();
                        report.accept(new IOException("Download request was superseded"));
                        return;
                    }
                    failed.release();
                    report.accept(e);
                }
            });
        } catch (Exception e) {
            report.accept(asException(e));
        }
    }

    /**
     * Adds a request only when it is missing or still failed.
     *
     * <p>Whole-series preparation must never replace a completed, queued, downloading or paused
     * request, nor supersede a single download's asynchronous prepare. The existing index and the
     * pending maps are checked before preparing and again before the request is handed to the
     * manager. A concurrent single prepare is allowed to win; this method then reports success
     * without touching the request.</p>
     */
    void enqueueSeries(String id, String title, Uri uri, @Nullable String mimeType, Map<String, String> headers,
                       Consumer<Exception> callback, long removalEpoch) {
        enqueueSeries(id, title, uri, mimeType, headers, callback, removalEpoch, () -> false);
    }

    /**
     * Variant with an extra main-thread cancellation check. The check runs before starting the
     * asynchronous prepare and again immediately before the request is handed to the manager, so a
     * pause that arrives while the helper is preparing cannot still enqueue the episode.
     */
    void enqueueSeries(String id, String title, Uri uri, @Nullable String mimeType, Map<String, String> headers,
                       Consumer<Exception> callback, long removalEpoch, BooleanSupplier cancelled) {
        Consumer<Exception> safeCallback = callback == null ? ignored -> { } : callback;
        BooleanSupplier stop = cancelled == null ? () -> false : cancelled;
        if (!isMainThread()) {
            MAIN.post(() -> enqueueSeries(id, title, uri, mimeType, headers, safeCallback, removalEpoch, stop));
            return;
        }
        Consumer<Exception> report = once(error -> {
            if (error != null) reportPrepareFailure(id, title, error);
            safeCallback.accept(error);
        });
        if (id == null || id.trim().isEmpty()) {
            report.accept(new IllegalArgumentException("Missing download id"));
            return;
        }
        pendingStore.clearRemoved(id);
        if (removalChanged(id, removalEpoch) || stop.getAsBoolean()) {
            report.accept(null);
            return;
        }
        if (deferToOther(id)) {
            report.accept(null);
            return;
        }
        long token = -1L;
        DownloadHelper helper = null;
        try {
            String resolvedMime = OfflineMedia.resolveMime(uri, mimeType);
            Map<String, String> safeHeaders = OfflineRequestData.sanitize(headers);
            byte[] data = OfflineRequestData.encode(title, safeHeaders);
            MediaItem mediaItem = new MediaItem.Builder()
                    .setMediaId(id)
                    .setUri(uri)
                    .setMimeType(resolvedMime)
                    .build();
            token = BatchToken.next(id);
            helper = new DownloadHelper.Factory()
                    .setDataSourceFactory(OfflineDownloaderFactory.upstream(safeHeaders))
                    .setRenderersFactory(new DefaultRenderersFactory(context))
                    .create(mediaItem);
            trackSeriesHelper(id, helper, report);
            long preparedToken = token;
            helper.prepare(new DownloadHelper.Callback() {
                @Override
                public void onPrepared(DownloadHelper prepared, boolean tracksInfoAvailable) {
                    if (!BatchToken.consume(id, preparedToken)) {
                        releaseHelper(prepared);
                        report.accept(new IOException("Download request was superseded"));
                        return;
                    }
                    forgetSeriesHelper(id, prepared);
                    if (removalChanged(id, removalEpoch) || stop.getAsBoolean() || deferToOther(id)) {
                        releaseHelper(prepared);
                        report.accept(null);
                        return;
                    }
                    try {
                        OfflineMedia.inspect(prepared, resolvedMime);
                        DownloadRequest built = prepared.getDownloadRequest(id, data);
                        DownloadRequest request = OfflineMedia.buildRequest(id, uri, resolvedMime, built, data);
                        OfflineMedia.validateRequest(request, resolvedMime);
                        if (removalChanged(id, removalEpoch) || stop.getAsBoolean() || deferToOther(id)) {
                            report.accept(null);
                            return;
                        }
                        enqueuePrepared(request, report, true, stop);
                    } catch (Exception e) {
                        report.accept(asException(e));
                    } finally {
                        releaseHelper(prepared);
                    }
                }

                @Override
                public void onPrepareError(DownloadHelper failed, IOException e) {
                    if (!BatchToken.consume(id, preparedToken)) {
                        releaseHelper(failed);
                        report.accept(new IOException("Download request was superseded"));
                        return;
                    }
                    forgetSeriesHelper(id, failed);
                    releaseHelper(failed);
                    report.accept(e);
                }
            });
        } catch (Exception e) {
            if (token != -1L && BatchToken.consume(id, token)) {
                releaseSeriesHelper(id, false);
            } else if (helper != null) {
                forgetSeriesHelper(id, helper);
                releaseHelper(helper);
            }
            report.accept(asException(e));
        }
    }

    /**
     * Snapshot of the state relevant to whole-series reuse. Must be called on the main thread.
     */
    int seriesState(@Nullable String id) {
        if (!isMainThread()) {
            throw new IllegalStateException("OfflineDownloads must be accessed on the main thread");
        }
        if (id == null) return SERIES_NONE;
        if (Token.pending(id) || pending.containsKey(id)) return SERIES_BUSY;
        if (clearing.contains(id)) return SERIES_REMOVING;
        Download existing = find(id);
        if (existing == null) return SERIES_NONE;
        return seriesState(existing);
    }

    /** Main-thread snapshot used to detect a user removal after a whole-series batch started. */
    static Map<String, Long> captureRemovalEpochs(Collection<String> ids) {
        Map<String, Long> epochs = new HashMap<>();
        if (ids == null) return epochs;
        for (String id : ids) {
            if (id != null) epochs.put(id, RemovalEpoch.current(id));
        }
        return epochs;
    }

    /** Explicit approval only: the next asynchronous restore must not clear this tombstone. */
    void clearRemoved(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        pendingStore.clearRemoved(ids);
    }

    boolean isRemoved(@Nullable String id) {
        return id != null && pendingStore.isRemoved(id);
    }

    static boolean removalChanged(@Nullable String id, long baseline) {
        return id != null && RemovalEpoch.current(id) != baseline;
    }

    static long removalEpoch(String id) {
        return RemovalEpoch.current(id);
    }

    OfflineWatchHistory watchHistory() {
        return watchHistory;
    }

    /** Bulk variant used to seed a whole-series view without one index query per episode. */
    Map<String, Integer> seriesStates(Collection<String> ids) {
        if (!isMainThread()) {
            throw new IllegalStateException("OfflineDownloads must be accessed on the main thread");
        }
        Map<String, Integer> result = new HashMap<>();
        if (ids == null) return result;
        for (String id : ids) {
            if (id != null) result.put(id, SERIES_NONE);
        }
        try (DownloadCursor cursor = downloadIndex.getDownloads()) {
            while (cursor.moveToNext()) {
                Download existing = cursor.getDownload();
                if (existing == null || existing.request == null) continue;
                String id = existing.request.id;
                if (result.containsKey(id)) result.put(id, seriesState(existing));
            }
        } catch (Exception ignored) {
            // Treat unreadable rows as missing; per-episode preparation checks again.
        }
        for (String id : ids) {
            if (id == null) continue;
            if (Token.pending(id) || pending.containsKey(id)) result.put(id, SERIES_BUSY);
            else if (clearing.contains(id)) result.put(id, SERIES_REMOVING);
        }
        return result;
    }

    private static int seriesState(Download existing) {
        if (existing.state == Download.STATE_FAILED) return SERIES_FAILED;
        if (existing.state == Download.STATE_REMOVING) return SERIES_REMOVING;
        if (existing.state == Download.STATE_RESTARTING) return SERIES_BUSY;
        return SERIES_REUSABLE;
    }

    /** Cancels only a whole-series prepare; a single download's token is left untouched. */
    void cancelSeriesPrepare(@Nullable String id) {
        if (!isMainThread()) {
            MAIN.post(() -> cancelSeriesPrepare(id));
            return;
        }
        BatchToken.cancel(id);
        releaseSeriesHelper(id, true);
    }

    /** Pauses a whole-group episode. A single-episode pause keeps its own stop reason. */
    void pauseSeries(@Nullable String id) {
        if (!isMainThread()) {
            MAIN.post(() -> pauseSeries(id));
            return;
        }
        if (id == null) return;
        pendingStore.setReleasedFromGroupPause(id, false);
        Download existing = find(id);
        if (existing != null && existing.state == Download.STATE_COMPLETED) return;
        if (!singlePaused(id, existing)) manager.setStopReason(id, STOP_REASON_SERIES_PAUSED);
    }

    /** Clears the group stop reason without releasing a single-episode pause. */
    void resumeSeries(@Nullable String id) {
        checkMainThread();
        if (id == null) return;
        pendingStore.setReleasedFromGroupPause(id, false);
        Download existing = find(id);
        if (existing != null && existing.state == Download.STATE_COMPLETED) return;
        if (singlePaused(id, existing)) return;
        // The pause command can still be in the manager's queue. Clear it in the same queue
        // even when the index has not reported the new stop reason yet.
        manager.setStopReason(id, Download.STOP_REASON_NONE);
    }

    void startResumedSeries() {
        manager.resumeDownloads();
        startService();
    }

    /** Read-only record lookup for the download business layer. Must run on the main thread. */
    @Nullable
    Download download(@Nullable String id) {
        if (!isMainThread()) {
            throw new IllegalStateException("OfflineDownloads.download must be called on the main thread");
        }
        return id == null ? null : find(id);
    }

    /**
     * Pauses one download without affecting other tasks. Under a whole-group pause only an
     * episode explicitly released for individual action can be paused again.
     */
    public void pause(String id) {
        if (!isMainThread()) {
            MAIN.post(() -> pause(id));
            return;
        }
        if (id == null) return;
        boolean groupPaused = groupPaused(id);
        if (!OfflinePauseRules.allowsSinglePause(groupPaused, pendingStore.isReleasedFromGroupPause(id))) return;
        pendingStore.setEpisodePauseState(id, true, false);
        manager.setStopReason(id, STOP_REASON_PAUSED);
    }

    /**
     * Clears the pause reason and makes sure the download service is running. A whole-group pause
     * remains a guard for legacy direct callers; {@link #resumePaused(String)} is the sole
     * per-episode override under a group pause.
     */
    public void resume(String id) {
        if (!isMainThread()) {
            MAIN.post(() -> resume(id));
            return;
        }
        if (id == null) return;
        if (!OfflinePauseRules.allowsDirectResume(groupPaused(id))) return;
        resumeRecord(id, false);
    }

    /**
     * True for one paused, non-removed record with no add/remove/prepare in flight. A whole-group
     * pause does not exclude the row because each paused episode exposes its own actions.
     */
    boolean isPausedDownload(@Nullable String id) {
        checkMainThread();
        if (id == null) return false;
        Download existing = find(id);
        boolean paused = existing != null && existing.request != null
                && existing.state == Download.STATE_STOPPED;
        boolean busy = isEpisodeBusy(id);
        return OfflineEpisodeActionRules.allowsPausedActions(
                paused, groupPaused(id), removedDownload(id), busy);
    }

    /** True while an add/remove/prepare owns this exact id. Main thread only. */
    boolean isEpisodeBusy(@Nullable String id) {
        checkMainThread();
        return id != null && (Token.pending(id) || BatchToken.pending(id) || pending.containsKey(id)
                || clearing.contains(id));
    }

    boolean isReleasedFromGroupPause(@Nullable String id) {
        checkMainThread();
        return pendingStore.isReleasedFromGroupPause(id);
    }

    /** Persists an individual resume/restart exception before a worker or Media3 sees it. */
    boolean releaseFromGroupPause(@Nullable String id) {
        checkMainThread();
        if (id == null) return false;
        pendingStore.setEpisodePauseState(id, false, true);
        return true;
    }

    void clearReleasedFromGroupPause(@Nullable Collection<String> ids) {
        checkMainThread();
        pendingStore.clearReleasedFromGroupPause(ids);
    }

    /** Clears a stale request journal before an explicit pending-episode restart. */
    void discardPendingJournal(@Nullable String id) {
        checkMainThread();
        if (id != null) pendingStore.remove(id);
    }

    /** Validates one paused record and resumes it, preserving its cache progress. */
    boolean resumePaused(@Nullable String id) {
        checkMainThread();
        if (id == null || !isPausedDownload(id)) return false;
        Download existing = find(id);
        if (existing == null || existing.request == null) return false;
        resumeRecord(id, groupPaused(id));
        return true;
    }

    private void resumeRecord(String id, boolean releasedFromGroupPause) {
        pendingStore.setEpisodePauseState(id, false, releasedFromGroupPause);
        manager.setStopReason(id, Download.STOP_REASON_NONE);
        manager.resumeDownloads();
        startService();
    }

    /**
     * Restarts one unfinished record from zero using its exact existing request id and cache
     * identity. The durable restart journal and group-pause exception are written together before
     * the pause flag is cleared or the Media3 record is removed, so a process stop at any later
     * step still sweeps only this id's incomplete cache and adds the same request again. Other
     * episodes and their pause flags are never touched; watch history is preserved.
     */
    boolean restartEpisode(@Nullable String id) {
        checkMainThread();
        if (id == null || removedDownload(id) || replacing(id)) return false;
        Download existing = find(id);
        if (existing == null || existing.request == null || existing.state == Download.STATE_COMPLETED
                || existing.state == Download.STATE_REMOVING || existing.state == Download.STATE_RESTARTING) return false;
        invalidatePreparation(id);
        return restartRequest(existing, existing.request);
    }

    // Only the preparation generation requested by this episode may force replacement.
    private final java.util.Map<String, Long> freshRequests = new java.util.HashMap<>();

    boolean freshRequested(String id) {
        return freshRequests.containsKey(id);
    }

    void finishPreparation(String id, long epoch) {
        freshRequests.remove(id, epoch);
    }

    boolean heldPreparation(String id) {
        return pendingStore.isSinglePaused(id, false);
    }

    void releasePreparation(String id) {
        pendingStore.setEpisodePauseState(id, false, groupPaused(id));
    }

    void prepareFresh(String id) {
        invalidatePreparation(id);
        freshRequests.put(id, removalEpoch(id));
    }

    boolean replacing(String id) {
        return pending.containsKey(id) || clearing.contains(id);
    }

    void invalidatePreparation(String id) {
        freshRequests.remove(id);
        RemovalEpoch.bump(id);
        cancelSeriesPrepare(id);
    }

    private boolean restartRequest(Download existing, DownloadRequest request) {
        String id = request.id;
        boolean wasSinglePaused = pendingStore.isSinglePaused(
                id, existing.stopReason == STOP_REASON_PAUSED);
        boolean wasReleased = pendingStore.isReleasedFromGroupPause(id);
        boolean releaseFromGroup = groupPaused(id);
        pendingStore.putRestart(request, releaseFromGroup);
        Pending next = new Pending(request, null, null, true);
        Pending previous = pending.put(id, next);
        notifyPending(previous, null);
        try {
            // onDownloadRemoved sweeps this id's cache prefix, then finishReplace adds the same
            // request with the current stop reason (Wi-Fi/network requirements stay on manager).
            manager.removeDownload(id);
        } catch (RuntimeException e) {
            if (pending.remove(id, next)) {
                pendingStore.remove(id);
                pendingStore.setEpisodePauseState(id, wasSinglePaused, wasReleased);
                notifyPending(next, asException(e));
            }
            return false;
        }
        return true;
    }

    /** Retries a failed download. A changed request is treated as a clean refresh. */
    public void retry(DownloadRequest request) {
        if (request == null) return;
        if (!isMainThread()) {
            MAIN.post(() -> retry(request));
            return;
        }
        Download existing = find(request.id);
        if (existing == null || pending.containsKey(request.id) || !sameSource(existing.request, request)) return;
        if (existing.state == Download.STATE_FAILED) add(existing.request, null);
    }

    /** Retries an existing failed record without changing or replacing its request. */
    void retry(String id) {
        if (!isMainThread()) {
            MAIN.post(() -> retry(id));
            return;
        }
        Download existing = find(id);
        if (existing == null || pending.containsKey(id) || existing.state != Download.STATE_FAILED) return;
        add(existing.request, null);
    }

    /** Removes a download and every cache entry under its id prefix. */
    public void remove(String id) {
        if (!isMainThread()) {
            MAIN.post(() -> remove(id));
            return;
        }
        if (id == null) return;
        removeAll(Collections.singletonList(id));
    }

    /**
     * Removes several downloads with one tombstone write per store. The tombstone batch is
     * persisted before any cancellation, then every unique id keeps the single-delete order:
     * removal epoch, prepare tokens/helpers, pending callback, then the media3 record or cache
     * sweep. Ids are exact: the same id is the same download and is cleaned up once.
     */
    void removeAll(@Nullable Collection<String> ids) {
        if (!isMainThread()) {
            List<String> copy = ids == null ? null : new ArrayList<>(ids);
            MAIN.post(() -> removeAll(copy));
            return;
        }
        List<String> unique = uniqueIds(ids);
        if (unique.isEmpty()) return;
        markRemoved(unique);
        for (String id : unique) removeNow(id);
        watchHistory.remove(unique);
    }

    private static List<String> uniqueIds(@Nullable Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return Collections.emptyList();
        List<String> unique = new ArrayList<>(ids.size());
        Set<String> seen = new HashSet<>();
        for (String id : ids) {
            if (id == null || !seen.add(id)) continue;
            unique.add(id);
        }
        return unique;
    }

    private void markRemoved(Collection<String> ids) {
        try {
            pendingStore.markRemovedAll(ids);
            // Keep a durable tombstone so a later whole-group resume cannot restore a deleted
            // episode from stale PENDING bookkeeping written before the process restarted.
            if (new OfflineSeriesStore(context).markRemovedAll(ids)) {
                OfflineArtwork.get(context).prune();
            }
        } catch (RuntimeException ignored) {
            // Deleting the media3 record must not depend on the optional grouping index.
        }
    }

    private void removeNow(String id) {
        freshRequests.remove(id);
        RemovalEpoch.bump(id);
        Token.cancel(id);
        BatchToken.cancel(id);
        releaseSeriesHelper(id, true);
        clearing.remove(id);
        Pending inFlight = pending.remove(id);
        notifyPending(inFlight, null);
        try {
            Download existing = downloadIndex.getDownload(id);
            if (existing != null) manager.removeDownload(id);
            else sweeper.execute(() -> OfflineKeys.sweep(cache, id));
        } catch (Exception e) {
            manager.removeDownload(id);
        }
    }

    /** Title stored with the request, or a URL/id fallback for old/foreign requests. */
    public String title(DownloadRequest request) {
        return OfflineRequestData.title(request);
    }

    /**
     * Read-only data source factory for an already downloaded request. It has no upstream, so a
     * cache miss fails instead of silently going online.
     */
    public DataSource.Factory playbackFactory(DownloadRequest request) {
        Objects.requireNonNull(request, "request");
        return new CacheDataSource.Factory()
                .setCache(cache)
                .setCacheKeyFactory(OfflineKeys.factory(request.id));
    }

    public DownloadManager manager() {
        return manager;
    }

    public OfflineDownloadSettings settings() {
        return OfflineDownloadSettings.get(context);
    }

    /** Applies the user's Wi-Fi-only preference to the running manager. Main thread only. */
    public void setWifiOnly(boolean wifiOnly) {
        OfflineDownloadSettings.get(context).setWifiOnly(wifiOnly);
        manager.setRequirements(wifiOnly
                ? new Requirements(Requirements.NETWORK_UNMETERED)
                : DownloadManager.DEFAULT_REQUIREMENTS);
    }

    /** Applies the user's parallel-download preference to the running manager. Main thread only. */
    public void setMaxParallelDownloads(int value) {
        OfflineDownloadSettings.get(context).setMaxParallel(value);
        manager.setMaxParallelDownloads(OfflineDownloadSettings.get(context).maxParallel());
    }

    private void enqueuePrepared(DownloadRequest request, Consumer<Exception> callback) {
        enqueuePrepared(request, callback, false, () -> false);
    }

    private void enqueuePrepared(DownloadRequest request, Consumer<Exception> callback, boolean series) {
        enqueuePrepared(request, callback, series, () -> false);
    }

    private void enqueuePrepared(DownloadRequest request, Consumer<Exception> callback, boolean series, BooleanSupplier cancelled) {
        BooleanSupplier stop = cancelled == null ? () -> false : cancelled;
        if (stop.getAsBoolean()) {
            callback.accept(null);
            return;
        }
        Download existing;
        try {
            existing = downloadIndex.getDownload(request.id);
        } catch (Exception e) {
            callback.accept(asException(e));
            return;
        }
        if (series && (Token.pending(request.id) || pending.containsKey(request.id) || clearing.contains(request.id)
                || (existing != null && existing.state != Download.STATE_FAILED))) {
            callback.accept(null);
            return;
        }
        if (series && existing != null && existing.state == Download.STATE_FAILED && freshRequests.remove(request.id) != null) {
            boolean accepted = restartRequest(existing, request);
            callback.accept(accepted ? null : new IllegalStateException("Restart rejected"));
            return;
        }
        if (existing != null && sameSource(existing.request, request)) {
            int state = existing.state;
            if (state == Download.STATE_FAILED || state == Download.STATE_STOPPED
                    || state == Download.STATE_REMOVING || state == Download.STATE_RESTARTING) {
                add(request, callback);
            } else {
                callback.accept(null);
            }
            return;
        }
        if (existing == null) {
            Pending previous = pending.get(request.id);
            if (previous != null || clearing.contains(request.id)) {
                // An add or a removal/sweep is already in flight for this id. Keep only the
                // latest desired request; it is added after the current operation is settled.
                // A series request keeps its guard and its journal write for that handoff.
                Pending next = series ? new Pending(request, callback, stop) : new Pending(request, callback);
                if (previous != null && sameSource(previous.request, request)) {
                    next.awaitingSweep = previous.awaitingSweep;
                }
                pending.put(request.id, next);
                notifyPending(previous, null);
                if (!next.deferJournal()) pendingStore.put(request);
                if (previous != null && sameSource(previous.request, request)) {
                    notifyPending(next, null);
                } else {
                    Download observed = find(request.id);
                    if (observed != null) {
                        next.awaitingSweep = true;
                        clearing.add(request.id);
                        manager.removeDownload(request.id);
                    } else if (previous != null && previous.awaitingSweep) {
                        next.awaitingSweep = true;
                    }
                }
                return;
            }
            addNew(request, callback, series ? stop : null);
            return;
        }
        replace(request, callback, series ? stop : null);
    }

    /** True when another operation owns the id, or a non-failed request already exists. */
    private boolean deferToOther(String id) {
        if (Token.pending(id) || pending.containsKey(id) || clearing.contains(id)) return true;
        Download existing = find(id);
        return existing != null && existing.state != Download.STATE_FAILED;
    }

    /**
     * Adds a request for an id that has no index row, after sweeping any orphaned prefix.
     *
     * <p>For a whole-series request the sweep finishes later on the main thread, so both the
     * caller's cancellation check and the journal write move to that final handoff: a cancelled
     * series request must never be restorable from the journal.</p>
     */
    private void addNew(DownloadRequest request, Consumer<Exception> callback, @Nullable BooleanSupplier cancelled) {
        Pending next = new Pending(request, callback, cancelled, true);
        Pending previous = pending.put(request.id, next);
        notifyPending(previous, null);
        if (!next.deferJournal()) pendingStore.put(request);
        clearing.add(request.id);
        sweepForReplacement(next);
    }

    private void add(DownloadRequest request, @Nullable Consumer<Exception> callback) {
        if (removedDownload(request.id)) {
            pendingStore.remove(request.id);
            if (callback != null) callback.accept(null);
            return;
        }
        Pending next = new Pending(request, callback);
        Pending previous = pending.put(request.id, next);
        notifyPending(previous, null);
        pendingStore.put(request);
        try {
            addDownload(request);
            notifyPending(next, null);
        } catch (RuntimeException e) {
            if (pending.remove(request.id, next)) {
                pendingStore.remove(request.id);
                notifyPending(next, asException(e));
            }
        }
    }

    /**
     * Replaces an existing request: the removal, its sweep and the add all happen asynchronously.
     *
     * <p>For a whole-series request the cancellation check and the journal write move to the
     * guarded main-thread handoff that follows the removal.</p>
     */
    private void replace(DownloadRequest request, @Nullable Consumer<Exception> callback, @Nullable BooleanSupplier cancelled) {
        Pending next = new Pending(request, callback, cancelled, true);
        Pending previous = pending.put(request.id, next);
        notifyPending(previous, null);
        if (!next.deferJournal()) pendingStore.put(request);
        try {
            manager.removeDownload(request.id);
        } catch (RuntimeException e) {
            if (pending.remove(request.id, next)) {
                pendingStore.remove(request.id);
                notifyPending(next, asException(e));
            }
        }
    }

    private void onRemoved(Download download) {
        clearing.add(download.request.id);
        Pending waiting = pending.get(download.request.id);
        if (waiting == null) {
            clearing.remove(download.request.id);
            pendingStore.remove(download.request.id);
            return;
        }
        sweepForReplacement(waiting);
    }

    private void sweepForReplacement(Pending waiting) {
        String id = waiting.request.id;
        sweeper.execute(() -> {
            try {
                OfflineKeys.sweep(cache, id);
                String prefix = OfflineKeys.prefix(id);
                for (String key : cache.getKeys()) {
                    if (key.startsWith(prefix)) throw new IllegalStateException("Incomplete cache removal");
                }
                MAIN.post(() -> finishReplace(waiting));
            } catch (RuntimeException error) {
                MAIN.post(() -> {
                    clearing.remove(id);
                    Pending failed = pending.remove(id);
                    pendingStore.remove(id);
                    notifyPending(failed, error);
                    new OfflineSeriesStore(context).recordTransferFailure(id, OfflineSeriesStore.Reason.PREPARATION_FAILED);
                });
            }
        });
    }

    private void finishReplace(Pending waiting) {
        Pending current = pending.get(waiting.request.id);
        if (current == null) {
            clearing.remove(waiting.request.id);
            return;
        }
        if (removedDownload(current.request.id)) {
            pending.remove(current.request.id, current);
            clearing.remove(current.request.id);
            pendingStore.remove(current.request.id);
            notifyPending(current, null);
            return;
        }
        try {
            // Series-only: the sweep or removal can outlive the caller's source/pause/epoch
            // decision, so the same guard runs once more at the exact main-thread handoff to the
            // manager. A request that already reached the manager is left alone; only this
            // pending add is dropped. The journal entry is written after the guard, so a restart
            // cannot replay an invalidated series request.
            if (current.isCancelled()) {
                pending.remove(current.request.id);
                clearing.remove(current.request.id);
                pendingStore.remove(current.request.id);
                notifyPending(current, null);
                return;
            }
            // The prefix has been swept. Add the latest desired request, even if a newer enqueue
            // superseded the one that triggered this removal.
            if (current.deferJournal()) pendingStore.put(current.request);
            addDownload(current.request);
            current.awaitingSweep = false;
            pendingStore.clearRestart(current.request.id);
            current.cancelled = null;
            notifyPending(current, null);
        } catch (RuntimeException e) {
            if (pending.remove(current.request.id, current)) {
                clearing.remove(current.request.id);
                pendingStore.remove(current.request.id);
                notifyPending(current, asException(e));
            }
        }
    }

    private void onChanged(Download download) {
        if (download == null) return;
        String id = download.request.id;
        Pending desired = pending.get(id);
        int state = download.state;
        if (desired != null && !desired.awaitingSweep
                && state != Download.STATE_REMOVING && state != Download.STATE_RESTARTING
                && !sameSource(desired.request, download.request)) {
            // An older add is still present while a newer source is desired. Remove it; the
            // removal listener sweeps the prefix and adds the latest request afterwards.
            clearing.add(id);
            if (!desired.deferJournal()) pendingStore.put(desired.request);
            manager.removeDownload(id);
            return;
        }
        clearPending(download);
    }

    private void recordTransferFailure(Download download, Exception failure) {
        String id = download.request.id;
        OfflineSeriesStore.Reason reason = OfflineSeriesStore.Reason.TRANSFER_FAILED;
        int httpCode = 0;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (!(cause instanceof HttpDataSource.InvalidResponseCodeException response)) continue;
            reason = OfflineSeriesStore.Reason.fromHttpCode(response.responseCode);
            httpCode = response.responseCode;
            break;
        }
        new OfflineSeriesStore(context).recordTransferFailure(id, reason);
        try {
            Map<String, String> details = new LinkedHashMap<>();
            details.put("id", id);
            details.put("title", title(download.request));
            details.put("state", String.valueOf(download.state));
            details.put("reason", reason.name());
            if (httpCode != 0) details.put("httpCode", String.valueOf(httpCode));
            String message = failure.getClass().getSimpleName();
            if (failure.getMessage() != null && !failure.getMessage().isEmpty()) {
                message += ": " + failure.getMessage();
            }
            Diagnostics.record(Diagnostics.CATEGORY_OFFLINE, "offline.download.failed", message, failure, details);
        } catch (Throwable ignored) {
        }
    }

    private void reportPrepareFailure(String id, String title, Exception error) {
        if (error == null) return;
        String text = error.getMessage() == null ? "" : error.getMessage();
        if (text.contains("superseded")
                || text.contains("cancelled")
                || text.contains("canceled")
                || error instanceof java.util.concurrent.CancellationException
                || error instanceof InterruptedException) {
            return;
        }
        try {
            Map<String, String> details = new LinkedHashMap<>();
            details.put("id", id == null ? "" : id);
            if (title != null) details.put("title", title);
            String message = error.getClass().getSimpleName();
            if (error.getMessage() != null && !error.getMessage().isEmpty()) {
                message += ": " + error.getMessage();
            }
            Diagnostics.record(Diagnostics.CATEGORY_OFFLINE, "offline.download.prepare_failed", message, error, details);
        } catch (Throwable ignored) {
        }
    }

    private void clearPending(Download download) {
        if (download == null) return;
        Pending waiting = pending.get(download.request.id);
        if (waiting == null) return;
        int state = download.state;
        if (!OfflineDownloadRecoveryRules.shouldClearPending(waiting.awaitingSweep,
                sameSource(waiting.request, download.request),
                state == Download.STATE_REMOVING || state == Download.STATE_RESTARTING)) {
            return;
        }
        pending.remove(download.request.id);
        clearing.remove(download.request.id);
        pendingStore.remove(download.request.id);
    }

    private void restoreStopReasons() {
        // The store can commit a pause, resume or delete just before the process stops. Apply
        // that decision to the existing index before any journal replay or service can resume it.
        try (DownloadCursor cursor = downloadIndex.getDownloads()) {
            while (cursor.moveToNext()) {
                Download record = cursor.getDownload();
                String id = record.request.id;
                OfflineDownloadRecoveryRules.StopReasonAction action =
                        OfflineDownloadRecoveryRules.stopReasonAction(removedDownload(id),
                                pendingStore.isRestart(id),
                                record.state == Download.STATE_COMPLETED);
                if (action == OfflineDownloadRecoveryRules.StopReasonAction.REMOVE) {
                    manager.removeDownload(id);
                    restoredPending = true;
                } else if (action == OfflineDownloadRecoveryRules.StopReasonAction.RECONCILE) {
                    int reason = stopReason(id, record);
                    if (reason != record.stopReason) {
                        manager.setStopReason(id, reason);
                        if (reason == Download.STOP_REASON_NONE) restoredPending = true;
                    }
                }
            }
        } catch (Exception ignored) {
            // An unavailable index must not prevent the manager from opening.
        }
    }

    private void restorePending() {
        List<DownloadRequest> requests = pendingStore.load();
        for (DownloadRequest request : requests) {
            try {
                Download existing = downloadIndex.getDownload(request.id);
                // A delete tombstone wins over an interrupted journal entry after a restart.
                if (removedDownload(request.id)) {
                    pendingStore.remove(request.id);
                    if (existing != null) manager.removeDownload(request.id);
                    continue;
                }
                boolean restart = pendingStore.isRestart(request.id);
                if (restart) pendingStore.setSinglePaused(request.id, false);
                if (existing == null) {
                    Pending restored = new Pending(request, null, null, true);
                    pending.put(request.id, restored);
                    clearing.add(request.id);
                    sweepForReplacement(restored);
                    restoredPending = true;
                } else if (restart) {
                    // An interrupted restart must discard the old partial cache even though the
                    // request has the same identity, so use the remove/sweep/re-add path.
                    pending.put(request.id, new Pending(request, null, null, true));
                    manager.removeDownload(request.id);
                    restoredPending = true;
                } else if (sameSource(existing.request, request)
                        && existing.state != Download.STATE_REMOVING
                        && existing.state != Download.STATE_RESTARTING) {
                    if (existing.state == Download.STATE_FAILED || existing.state == Download.STATE_STOPPED) {
                        // The interrupted operation had reached the index but not yet re-queued it.
                        pending.put(request.id, new Pending(request, null));
                        addDownload(request);
                        restoredPending = true;
                    } else {
                        // The interrupted operation had already reached the index.
                        pendingStore.remove(request.id);
                    }
                } else {
                    // Finish the interrupted refresh in the same order as a live refresh: remove
                    // the old entry and its prefix first, then add the replacement.
                    pending.put(request.id, new Pending(request, null, null, true));
                    manager.removeDownload(request.id);
                    restoredPending = true;
                }
            } catch (Exception ignored) {
                // Leave the journal entry in place for the next launch.
                pending.remove(request.id);
            }
        }
    }

    private void startIfNeeded() {
        if (!restoredPending && !hasUnfinishedDownloads()) return;
        restoredPending = false;
        manager.resumeDownloads();
        startService();
    }

    private boolean hasUnfinishedDownloads() {
        try (DownloadCursor cursor = downloadIndex.getDownloads(
                Download.STATE_QUEUED,
                Download.STATE_DOWNLOADING,
                Download.STATE_REMOVING,
                Download.STATE_RESTARTING)) {
            return cursor.getCount() > 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void startService() {
        try {
            DownloadService.startForeground(context, OfflineDownloadService.class);
        } catch (RuntimeException ignored) {
            // Android may refuse a foreground service start from the background. The manager can
            // still make progress while the process is alive; the next foreground action retries.
        }
    }

    @Nullable
    private Download find(String id) {
        try {
            return downloadIndex.getDownload(id);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Every add path goes through here. The current durable state decides the stop reason at the
     * moment media3 receives the request, so a pause that raced an asynchronous replace, journal
     * restore or retry cannot start the download. A single-episode pause is preserved unless it was
     * explicitly resumed, and a whole-group pause covers every sibling except its durable
     * single-episode release.
     */
    private void addDownload(DownloadRequest request) {
        manager.addDownload(request, stopReason(request.id, find(request.id)));
        manager.resumeDownloads();
        startService();
    }

    private int stopReason(String id, @Nullable Download existing) {
        return OfflinePauseRules.stopReason(singlePaused(id, existing), groupPaused(id),
                pendingStore.isReleasedFromGroupPause(id), STOP_REASON_PAUSED,
                STOP_REASON_SERIES_PAUSED, Download.STOP_REASON_NONE);
    }

    private boolean singlePaused(String id, @Nullable Download existing) {
        return pendingStore.isSinglePaused(id, existing != null && existing.stopReason == STOP_REASON_PAUSED);
    }

    private boolean groupPaused(String id) {
        try {
            return new OfflineSeriesStore(context).isPausedEpisode(id);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean removedDownload(String id) {
        if (pendingStore.isRemoved(id)) return true;
        try {
            return new OfflineSeriesStore(context).isRemoved(id);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean sameSource(DownloadRequest first, DownloadRequest second) {
        if (first == null || second == null) return false;
        if (!first.id.equals(second.id) || !first.uri.equals(second.uri)) return false;
        if (!Objects.equals(first.mimeType, second.mimeType)) return false;
        if (!Objects.equals(first.customCacheKey, second.customCacheKey)) return false;
        if (!Arrays.equals(first.keySetId, second.keySetId)) return false;
        if (!OfflineRequestData.headers(first).equals(OfflineRequestData.headers(second))) return false;
        return new HashSet<>(first.streamKeys).equals(new HashSet<>(second.streamKeys));
    }

    private static Consumer<Exception> once(Consumer<Exception> callback) {
        AtomicBoolean done = new AtomicBoolean();
        return value -> {
            if (done.compareAndSet(false, true)) callback.accept(value);
        };
    }

    private record SeriesPrepare(DownloadHelper helper, Consumer<Exception> callback) {}

    private static void trackSeriesHelper(String id, DownloadHelper helper, Consumer<Exception> callback) {
        releaseSeriesHelper(id, true);
        SERIES_HELPERS.put(id, new SeriesPrepare(helper, callback));
    }

    private static void forgetSeriesHelper(String id, DownloadHelper helper) {
        SeriesPrepare prepare = SERIES_HELPERS.get(id);
        if (prepare != null && prepare.helper() == helper) SERIES_HELPERS.remove(id);
    }

    private static void releaseSeriesHelper(@Nullable String id, boolean cancelled) {
        SeriesPrepare prepare = id == null ? null : SERIES_HELPERS.remove(id);
        if (prepare == null) return;
        releaseHelper(prepare.helper());
        if (cancelled) prepare.callback().accept(new IOException(PREPARE_CANCELLED));
    }

    private static void releaseHelper(@Nullable DownloadHelper helper) {
        if (helper == null || !RELEASED_HELPERS.add(helper)) return;
        try {
            helper.release();
        } catch (RuntimeException ignored) {
            // Releasing a prepare must never break the main-thread cleanup path.
        }
    }

    private static void notifyPending(@Nullable Pending item, @Nullable Exception error) {
        if (item == null || item.done) return;
        item.done = true;
        if (item.callback == null) return;
        try {
            item.callback.accept(error);
        } catch (RuntimeException ignored) {
            // A UI callback must not be able to break the download manager's main-thread loop.
        }
    }

    private static Exception asException(Throwable throwable) {
        if (throwable instanceof Exception) return (Exception) throwable;
        return new RuntimeException(throwable);
    }

    private static boolean isMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    private static void checkMainThread() {
        if (!isMainThread()) {
            throw new IllegalStateException("OfflineDownloads must be accessed on the main thread");
        }
    }

    private static final class Pending {
        final DownloadRequest request;
        final Consumer<Exception> callback;
        /**
         * Series-only final guard, supplied by the whole-series caller. It is consulted once more
         * at the main-thread manager handoff, after any asynchronous sweep or removal. After
         * the manager accepts the request, the pending entry uses the normal recovery path.
         */
        @Nullable BooleanSupplier cancelled;
        /**
         * True while this request waits for an old record to be removed and its cache prefix
         * swept before finishReplace hands the request to media3. Stale same-source callbacks
         * must not clear this pending entry or its journal during that window.
         */
        boolean awaitingSweep;
        boolean done;

        private Pending(DownloadRequest request, @Nullable Consumer<Exception> callback) {
            this(request, callback, null, false);
        }

        private Pending(DownloadRequest request, @Nullable Consumer<Exception> callback, @Nullable BooleanSupplier cancelled) {
            this(request, callback, cancelled, false);
        }

        private Pending(DownloadRequest request, @Nullable Consumer<Exception> callback,
                        @Nullable BooleanSupplier cancelled, boolean awaitingSweep) {
            this.request = request;
            this.callback = callback;
            this.cancelled = cancelled;
            this.awaitingSweep = awaitingSweep;
        }

        /**
         * A series request writes its journal entry only at the guarded handoff, so an invalidated
         * request cannot be restored and re-added from the journal before that last check.
         */
        private boolean deferJournal() {
            return cancelled != null;
        }

        private boolean isCancelled() {
            return cancelled != null && cancelled.getAsBoolean();
        }
    }

    /** Per-id token so a stale asynchronous prepare cannot enqueue after a newer request. */
    private static final class Token {
        private static final Map<String, Long> VALUES = new HashMap<>();
        private static long sequence;

        private static long next(String id) {
            long value = ++sequence;
            VALUES.put(id, value);
            return value;
        }

        private static boolean consume(String id, long token) {
            Long current = VALUES.get(id);
            if (current == null || current != token) return false;
            VALUES.remove(id);
            return true;
        }

        private static void cancel(String id) {
            VALUES.remove(id);
        }

        private static boolean pending(String id) {
            return VALUES.containsKey(id);
        }
    }

    /**
     * Per-id removal generation. A batch captures the current generation before it starts
     * resolving; a later user removal bumps it so the batch cannot re-add that id.
     */
    private static final class RemovalEpoch {
        private static final Map<String, Long> VALUES = new ConcurrentHashMap<>();
        private static final AtomicLong SEQUENCE = new AtomicLong();

        private static long current(String id) {
            Long value = VALUES.get(id);
            return value == null ? 0L : value;
        }

        private static long bump(String id) {
            long value = SEQUENCE.incrementAndGet();
            VALUES.put(id, value);
            return value;
        }
    }

    /**
     * Separate guard for whole-series preparation. Keeping it apart from {@link Token} means a
     * batch prepare can never supersede a user's pending single-download prepare.
     */
    private static final class BatchToken {
        private static final Map<String, Long> VALUES = new HashMap<>();
        private static long sequence;

        private static long next(String id) {
            long value = ++sequence;
            VALUES.put(id, value);
            return value;
        }

        private static boolean consume(String id, long token) {
            Long current = VALUES.get(id);
            if (current == null || current != token) return false;
            VALUES.remove(id);
            return true;
        }

        private static void cancel(@Nullable String id) {
            if (id != null) VALUES.remove(id);
        }

        private static boolean pending(String id) {
            return VALUES.containsKey(id);
        }
    }
}
