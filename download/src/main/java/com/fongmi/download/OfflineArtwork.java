package com.fongmi.download;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.ImageView;

import androidx.annotation.Nullable;
import androidx.core.util.AtomicFile;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestManager;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.request.FutureTarget;
import com.bumptech.glide.signature.ObjectKey;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One persistent thumbnail per catalogue title, shared across episodes, lines and qualities. */
public final class OfflineArtwork {

    /** The host supplies old metadata and resolves artwork models with its usual image headers. */
    public interface Source {
        @Nullable
        String findArtwork(Key key);

        @Nullable
        Object artworkModel(String url);
    }

    public record Key(String subscriptionFingerprint, String siteKey, String vodId) {

        public boolean matchesSubscription(String url) {
            return subscriptionFingerprint.equals(OfflineSeriesStore.fingerprint(url));
        }

        String fileId() {
            return OfflineSeriesStore.fingerprint(subscriptionFingerprint + ":" + siteKey.length()
                    + ":" + siteKey + vodId);
        }
    }

    private static final int MAX_SIZE = 640;
    private static final long RETRY_DELAY_MS = 60_000;
    private static OfflineArtwork instance;

    private final Context app;
    private final OfflineSeriesStore series;
    private final SharedPreferences urls;
    private final File directory;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final Set<String> fetching = new HashSet<>();
    private final Map<String, Long> retryAfter = new HashMap<>();

    private OfflineArtwork(Context app) {
        this.app = app;
        series = new OfflineSeriesStore(app);
        urls = app.getSharedPreferences("offline_artwork", Context.MODE_PRIVATE);
        directory = new File(app.getNoBackupFilesDir(), "offline_artwork");
        prune();
    }

    static synchronized OfflineArtwork get(Context context) {
        if (instance == null) instance = new OfflineArtwork(context.getApplicationContext());
        return instance;
    }

    void addListener(Runnable listener) {
        listeners.add(listener);
    }

    void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    void bind(ImageView view, @Nullable Key key) {
        File file = key == null ? null : file(key.fileId());
        RequestManager requests = Glide.with(view);
        if (file == null || !file.isFile()) {
            requests.clear(view);
            view.setVisibility(View.GONE);
            request(key, null);
            return;
        }
        view.setVisibility(View.VISIBLE);
        requests.load(file).signature(new ObjectKey(file.lastModified()))
                .diskCacheStrategy(DiskCacheStrategy.NONE).centerCrop().dontAnimate().into(view);
    }

    synchronized void request(@Nullable Key key, @Nullable String suppliedUrl) {
        if (key == null) return;
        String id = key.fileId();
        if (suppliedUrl != null && !suppliedUrl.isBlank()
                && !suppliedUrl.equals(urls.getString(id, null))) {
            urls.edit().putString(id, suppliedUrl).apply();
            retryAfter.remove(id);
        }
        Source source = OfflineWiring.artworkSource();
        if (source == null || file(id).isFile() || fetching.contains(id)
                || retryAfter.getOrDefault(id, 0L) > SystemClock.elapsedRealtime()) return;
        fetching.add(id);
        retryAfter.put(id, SystemClock.elapsedRealtime() + RETRY_DELAY_MS);
        worker.execute(() -> fetch(key, id, source));
    }

    private void fetch(Key key, String id, Source source) {
        boolean saved = false;
        try {
            String url = urls.getString(id, null);
            if (url == null) {
                String historyUrl = source.findArtwork(key);
                synchronized (this) {
                    if (!series.hasArtwork(key)) return;
                    // A new submission can supply an address while the history query is running.
                    url = urls.getString(id, historyUrl);
                    if (url != null && !url.isBlank()) urls.edit().putString(id, url).apply();
                }
            }
            Object model = url == null || url.isBlank() ? null : source.artworkModel(url);
            if (model == null) return;
            RequestManager requests = Glide.with(app);
            FutureTarget<Bitmap> target = requests.asBitmap().load(model).fitCenter()
                    .submit(MAX_SIZE, MAX_SIZE);
            try {
                Bitmap bitmap = target.get(15, TimeUnit.SECONDS);
                synchronized (this) {
                    if (series.hasArtwork(key)) saved = write(file(id), bitmap);
                }
            } finally {
                requests.clear(target);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | IOException | RuntimeException ignored) {
            // Artwork can be retried independently of the video task.
        } finally {
            synchronized (this) {
                fetching.remove(id);
                if (saved) retryAfter.remove(id);
            }
        }
        if (saved) main.post(() -> listeners.forEach(Runnable::run));
    }

    void prune() {
        worker.execute(() -> {
            synchronized (this) {
                Set<String> active = series.activeArtworkIds();
                SharedPreferences.Editor edit = urls.edit();
                for (String id : urls.getAll().keySet()) {
                    if (!active.contains(id)) edit.remove(id);
                }
                edit.apply();
                retryAfter.keySet().retainAll(active);
                File[] files = directory.listFiles();
                if (files == null) return;
                for (File file : files) {
                    String name = file.getName();
                    int extension = name.indexOf('.');
                    if (extension > 0 && !active.contains(name.substring(0, extension))) file.delete();
                }
            }
        });
    }

    private File file(String id) {
        return new File(directory, id + ".jpg");
    }

    private boolean write(File file, Bitmap bitmap) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) return false;
        AtomicFile image = new AtomicFile(file);
        FileOutputStream stream = image.startWrite();
        boolean written = false;
        try {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 88, stream)) return false;
            image.finishWrite(stream);
            written = true;
            return file.isFile();
        } finally {
            if (!written) image.failWrite(stream);
        }
    }
}
