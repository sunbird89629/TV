package com.fongmi.android.tv.offline;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.media3.common.MediaItem;
import androidx.media3.datasource.DataSource;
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

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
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

    /** Existing request state used by whole-series preparation. */
    static final int SERIES_NONE = 0;
    static final int SERIES_REUSABLE = 1;
    static final int SERIES_FAILED = 2;
    static final int SERIES_BUSY = 3;
    static final int SERIES_REMOVING = 4;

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
    private final ExecutorService sweeper;
    private final ExecutorService downloadExecutor;
    private final Map<String, Pending> pending = new HashMap<>();
    private final Set<String> clearing = new HashSet<>();

    private boolean restoredPending;

    private OfflineDownloads(Context context) {
        this.context = context.getApplicationContext();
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
        this.pendingStore = new OfflinePendingStore(this.context);
        this.manager.addListener(new DownloadManager.Listener() {
            @Override
            public void onDownloadChanged(DownloadManager downloadManager, Download download, @Nullable Exception finalException) {
                onChanged(download);
            }

            @Override
            public void onDownloadRemoved(DownloadManager downloadManager, Download download) {
                onRemoved(download);
            }
        });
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
        if (id == null || id.trim().isEmpty()) {
            safeCallback.accept(new IllegalArgumentException("Missing download id"));
            return;
        }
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
                        safeCallback.accept(new IOException("Download request was superseded"));
                        return;
                    }
                    try {
                        OfflineMedia.inspect(prepared, resolvedMime);
                        DownloadRequest built = prepared.getDownloadRequest(id, data);
                        DownloadRequest request = OfflineMedia.buildRequest(id, uri, resolvedMime, built, data);
                        OfflineMedia.validateRequest(request, resolvedMime);
                        enqueuePrepared(request, safeCallback);
                    } catch (Exception e) {
                        safeCallback.accept(asException(e));
                    } finally {
                        prepared.release();
                    }
                }

                @Override
                public void onPrepareError(DownloadHelper failed, IOException e) {
                    if (!Token.consume(id, token)) {
                        failed.release();
                        safeCallback.accept(new IOException("Download request was superseded"));
                        return;
                    }
                    failed.release();
                    safeCallback.accept(e);
                }
            });
        } catch (Exception e) {
            safeCallback.accept(asException(e));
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
        Consumer<Exception> safeCallback = callback == null ? ignored -> { } : callback;
        Consumer<Exception> report = once(safeCallback);
        if (!isMainThread()) {
            MAIN.post(() -> enqueueSeries(id, title, uri, mimeType, headers, report, removalEpoch));
            return;
        }
        if (id == null || id.trim().isEmpty()) {
            report.accept(new IllegalArgumentException("Missing download id"));
            return;
        }
        if (removalChanged(id, removalEpoch)) {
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
                    if (removalChanged(id, removalEpoch) || deferToOther(id)) {
                        releaseHelper(prepared);
                        report.accept(null);
                        return;
                    }
                    try {
                        OfflineMedia.inspect(prepared, resolvedMime);
                        DownloadRequest built = prepared.getDownloadRequest(id, data);
                        DownloadRequest request = OfflineMedia.buildRequest(id, uri, resolvedMime, built, data);
                        OfflineMedia.validateRequest(request, resolvedMime);
                        if (removalChanged(id, removalEpoch) || deferToOther(id)) {
                            report.accept(null);
                            return;
                        }
                        enqueuePrepared(request, report, true);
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

    static boolean removalChanged(@Nullable String id, long baseline) {
        return id != null && RemovalEpoch.current(id) != baseline;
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

    /** Pauses one download without affecting other tasks. */
    public void pause(String id) {
        if (!isMainThread()) {
            MAIN.post(() -> pause(id));
            return;
        }
        if (id == null) return;
        manager.setStopReason(id, STOP_REASON_PAUSED);
    }

    /** Clears the pause reason and makes sure the download service is running. */
    public void resume(String id) {
        if (!isMainThread()) {
            MAIN.post(() -> resume(id));
            return;
        }
        if (id == null) return;
        manager.setStopReason(id, Download.STOP_REASON_NONE);
        manager.resumeDownloads();
        startService();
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

    /** Removes a download and every cache entry under its id prefix. */
    public void remove(String id) {
        if (!isMainThread()) {
            MAIN.post(() -> remove(id));
            return;
        }
        if (id == null) return;
        RemovalEpoch.bump(id);
        Token.cancel(id);
        BatchToken.cancel(id);
        releaseSeriesHelper(id, true);
        clearing.remove(id);
        Pending inFlight = pending.remove(id);
        notifyPending(inFlight, null);
        pendingStore.remove(id);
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

    private void enqueuePrepared(DownloadRequest request, Consumer<Exception> callback) {
        enqueuePrepared(request, callback, false);
    }

    private void enqueuePrepared(DownloadRequest request, Consumer<Exception> callback, boolean series) {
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
                Pending next = new Pending(request, callback);
                pending.put(request.id, next);
                notifyPending(previous, null);
                pendingStore.put(request);
                if (previous != null && sameSource(previous.request, request)) {
                    notifyPending(next, null);
                } else {
                    Download observed = find(request.id);
                    if (observed != null) {
                        clearing.add(request.id);
                        manager.removeDownload(request.id);
                    }
                }
                return;
            }
            addNew(request, callback);
            return;
        }
        replace(request, callback);
    }

    /** True when another operation owns the id, or a non-failed request already exists. */
    private boolean deferToOther(String id) {
        if (Token.pending(id) || pending.containsKey(id) || clearing.contains(id)) return true;
        Download existing = find(id);
        return existing != null && existing.state != Download.STATE_FAILED;
    }

    /** Adds a request for an id that has no index row, after sweeping any orphaned prefix. */
    private void addNew(DownloadRequest request, Consumer<Exception> callback) {
        Pending next = new Pending(request, callback);
        Pending previous = pending.put(request.id, next);
        notifyPending(previous, null);
        pendingStore.put(request);
        clearing.add(request.id);
        sweeper.execute(() -> {
            try {
                OfflineKeys.sweep(cache, request.id);
            } finally {
                MAIN.post(() -> finishReplace(next));
            }
        });
    }

    private void add(DownloadRequest request, @Nullable Consumer<Exception> callback) {
        Pending next = new Pending(request, callback);
        Pending previous = pending.put(request.id, next);
        notifyPending(previous, null);
        pendingStore.put(request);
        try {
            manager.addDownload(request);
            manager.resumeDownloads();
            startService();
            notifyPending(next, null);
        } catch (RuntimeException e) {
            if (pending.remove(request.id, next)) {
                pendingStore.remove(request.id);
                notifyPending(next, asException(e));
            }
        }
    }

    private void replace(DownloadRequest request, @Nullable Consumer<Exception> callback) {
        Pending next = new Pending(request, callback);
        Pending previous = pending.put(request.id, next);
        notifyPending(previous, null);
        pendingStore.put(request);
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
        sweeper.execute(() -> {
            try {
                OfflineKeys.sweep(cache, waiting.request.id);
            } finally {
                MAIN.post(() -> finishReplace(waiting));
            }
        });
    }

    private void finishReplace(Pending waiting) {
        Pending current = pending.get(waiting.request.id);
        if (current == null) {
            clearing.remove(waiting.request.id);
            return;
        }
        try {
            // The prefix has been swept. Add the latest desired request, even if a newer enqueue
            // superseded the one that triggered this removal.
            manager.addDownload(current.request);
            manager.resumeDownloads();
            startService();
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
        if (desired != null && state != Download.STATE_REMOVING && state != Download.STATE_RESTARTING
                && !sameSource(desired.request, download.request)) {
            // An older add is still present while a newer source is desired. Remove it; the
            // removal listener sweeps the prefix and adds the latest request afterwards.
            clearing.add(id);
            pendingStore.put(desired.request);
            manager.removeDownload(id);
            return;
        }
        clearPending(download);
    }

    private void clearPending(Download download) {
        if (download == null) return;
        int state = download.state;
        if (state == Download.STATE_REMOVING || state == Download.STATE_RESTARTING) return;
        Pending waiting = pending.get(download.request.id);
        if (waiting != null && sameSource(waiting.request, download.request)) {
            pending.remove(download.request.id);
            clearing.remove(download.request.id);
            pendingStore.remove(download.request.id);
        }
    }

    private void restorePending() {
        List<DownloadRequest> requests = pendingStore.load();
        for (DownloadRequest request : requests) {
            try {
                Download existing = downloadIndex.getDownload(request.id);
                if (existing == null) {
                    Pending restored = new Pending(request, null);
                    pending.put(request.id, restored);
                    clearing.add(request.id);
                    sweeper.execute(() -> {
                        try {
                            OfflineKeys.sweep(cache, request.id);
                        } finally {
                            MAIN.post(() -> finishReplace(restored));
                        }
                    });
                    restoredPending = true;
                } else if (sameSource(existing.request, request)
                        && existing.state != Download.STATE_REMOVING
                        && existing.state != Download.STATE_RESTARTING) {
                    if (existing.state == Download.STATE_FAILED || existing.state == Download.STATE_STOPPED) {
                        // The interrupted operation had reached the index but not yet re-queued it.
                        pending.put(request.id, new Pending(request, null));
                        manager.addDownload(request);
                        restoredPending = true;
                    } else {
                        // The interrupted operation had already reached the index.
                        pendingStore.remove(request.id);
                    }
                } else {
                    // Finish the interrupted refresh in the same order as a live refresh: remove
                    // the old entry and its prefix first, then add the replacement.
                    pending.put(request.id, new Pending(request, null));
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
        if (cancelled) prepare.callback().accept(new IOException("Series download preparation was cancelled"));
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
        boolean done;

        private Pending(DownloadRequest request, @Nullable Consumer<Exception> callback) {
            this.request = request;
            this.callback = callback;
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
    }
}
