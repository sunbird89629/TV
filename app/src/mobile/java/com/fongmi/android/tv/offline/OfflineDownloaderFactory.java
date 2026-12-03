package com.fongmi.android.tv.offline;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory;
import androidx.media3.exoplayer.offline.DownloadRequest;
import androidx.media3.exoplayer.offline.Downloader;
import androidx.media3.exoplayer.offline.DownloaderFactory;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.Executor;

import okhttp3.OkHttpClient;

/**
 * Creates media3 downloaders whose cache keys are namespaced for one request id.
 *
 * <p>Media3's default downloader factory receives a shared {@link CacheDataSource.Factory}. That
 * would write every download under the plain URL key, which makes removal after a malformed
 * playlist or a refreshed URL unreliable and allows bytes from different tasks to be mixed. A
 * factory is created per request here, with a cache key factory that prepends the id prefix. The
 * wrapper also sweeps the whole prefix on removal, which catches partial playlists and stale
 * segment keys that the delegate's manifest-driven remove cannot discover.</p>
 */
final class OfflineDownloaderFactory implements DownloaderFactory {

    private static final OkHttpClient HTTP = new OkHttpClient();

    private final Cache cache;
    private final Executor executor;

    OfflineDownloaderFactory(Cache cache, Executor executor) {
        this.cache = cache;
        this.executor = executor;
    }

    @Override
    public Downloader createDownloader(DownloadRequest request) {
        CacheDataSource.Factory cacheFactory = new CacheDataSource.Factory()
                .setCache(cache)
                .setCacheKeyFactory(OfflineKeys.factory(request.id))
                .setUpstreamDataSourceFactory(upstream(OfflineRequestData.headers(request)));
        Downloader delegate = new DefaultDownloaderFactory(cacheFactory, executor).createDownloader(request);
        return new PrefixDownloader(delegate, cache, request.id);
    }

    static DataSource.Factory upstream(Map<String, String> headers) {
        return new OkHttpDataSource.Factory(HTTP)
                .setDefaultRequestProperties(headers == null ? Map.of() : headers);
    }

    private static final class PrefixDownloader implements Downloader {

        private final Downloader delegate;
        private final Cache cache;
        private final String id;

        private PrefixDownloader(Downloader delegate, Cache cache, String id) {
            this.delegate = delegate;
            this.cache = cache;
            this.id = id;
        }

        @Override
        public void download(ProgressListener progressListener) throws IOException, InterruptedException {
            delegate.download(progressListener);
        }

        @Override
        public void cancel() {
            delegate.cancel();
        }

        @Override
        public void remove() {
            OfflineKeys.sweep(cache, id);
        }
    }
}
