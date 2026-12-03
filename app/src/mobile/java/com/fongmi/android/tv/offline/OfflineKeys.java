package com.fongmi.android.tv.offline;

import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheKeyFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/**
 * Cache key namespacing for offline downloads.
 *
 * <p>Every cache key written on behalf of a download is prefixed with a token derived from the
 * download id. This applies to the manifest, media playlists, HLS segments and HLS AES key URIs,
 * because media3 builds all of those keys through the {@link CacheKeyFactory}. Removing a
 * download can therefore always sweep the complete prefix, even when a playlist is malformed or
 * the URL has changed since the failed attempt.</p>
 */
final class OfflineKeys {

    private static final String ROOT = "offline/";
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private OfflineKeys() {
    }

    static String prefix(String id) {
        return ROOT + idToken(id) + '/';
    }

    static CacheKeyFactory factory(String id) {
        String prefix = prefix(id);
        return dataSpec -> prefix + baseKey(dataSpec);
    }

    private static String baseKey(DataSpec dataSpec) {
        return dataSpec.key != null ? dataSpec.key : dataSpec.uri.toString();
    }

    /**
     * Removes every cache resource belonging to {@code id}. The id is hex encoded so that ids
     * cannot collide through separators (for example {@code a/b} and {@code a}). Callers may use
     * this in addition to a downloader's own remove implementation.
     */
    static void sweep(Cache cache, String id) {
        if (cache == null || id == null) return;
        String prefix = prefix(id);
        for (String key : new ArrayList<>(cache.getKeys())) {
            if (key != null && key.startsWith(prefix)) cache.removeResource(key);
        }
    }

    static String idToken(String id) {
        byte[] bytes = String.valueOf(id).getBytes(StandardCharsets.UTF_8);
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            out[i * 2] = HEX[value >>> 4];
            out[i * 2 + 1] = HEX[value & 0x0f];
        }
        return new String(out);
    }
}
