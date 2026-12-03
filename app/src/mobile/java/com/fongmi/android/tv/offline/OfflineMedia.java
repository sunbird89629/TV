package com.fongmi.android.tv.offline;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Tracks;
import androidx.media3.exoplayer.hls.HlsManifest;
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist;
import androidx.media3.exoplayer.offline.DownloadHelper;
import androidx.media3.exoplayer.offline.DownloadRequest;

import java.io.IOException;
import java.util.Locale;

/**
 * Validation for the deliberately small download surface: http(s) MP4 and HLS only.
 *
 * <p>Live streams, DRM protected streams and non-media responses are rejected while the media is
 * inspected through {@link DownloadHelper}. DownloadHelper itself rejects live timelines; the
 * manifest checks below keep the contract explicit and also reject HLS sample encryption.</p>
 */
final class OfflineMedia {

    private static final String MP4 = MimeTypes.VIDEO_MP4;
    private static final String HLS = MimeTypes.APPLICATION_M3U8;

    private OfflineMedia() {
    }

    static String resolveMime(@Nullable Uri uri, @Nullable String mimeType) {
        if (uri == null) throw new IllegalArgumentException("Missing media URL");
        validateUri(uri);
        String explicit = normalize(mimeType);
        String inferred = infer(uri);
        if (explicit != null && inferred != null && !explicit.equals(inferred)) {
            throw new IllegalArgumentException("Media type does not match the URL");
        }
        String resolved = explicit != null ? explicit : inferred;
        if (resolved == null) {
            // No format hint and no recognisable extension: inspect it as a progressive stream.
            // DownloadHelper still rejects HTML, live or otherwise unparseable media before any
            // download request is created. Known non-MP4/HLS extensions are rejected by infer().
            resolved = MP4;
        }
        return resolved;
    }

    static void validateUri(Uri uri) {
        String scheme = uri.getScheme();
        boolean http = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
        if (!http || uri.getHost() == null || uri.getHost().isEmpty()) {
            throw new IllegalArgumentException("Only http(s) downloads are supported");
        }
    }

    static boolean isHls(@Nullable String mimeType) {
        return HLS.equalsIgnoreCase(mimeType);
    }

    static boolean isMp4(@Nullable String mimeType) {
        return MP4.equalsIgnoreCase(mimeType);
    }

    static void inspect(DownloadHelper helper, String mimeType) throws IOException {
        if (helper.getPeriodCount() <= 0) throw new IOException("No playable media found");
        if (!isHls(mimeType)) return;
        Object manifest = helper.getManifest();
        HlsMediaPlaylist mediaPlaylist = null;
        HlsMultivariantPlaylist multivariantPlaylist = null;
        if (manifest instanceof HlsManifest) {
            mediaPlaylist = ((HlsManifest) manifest).mediaPlaylist;
            multivariantPlaylist = ((HlsManifest) manifest).multivariantPlaylist;
        } else if (manifest instanceof HlsMediaPlaylist) {
            mediaPlaylist = (HlsMediaPlaylist) manifest;
        } else if (manifest instanceof HlsMultivariantPlaylist) {
            multivariantPlaylist = (HlsMultivariantPlaylist) manifest;
        } else {
            throw new IOException("Unsupported HLS manifest");
        }
        if (mediaPlaylist != null) {
            if (!mediaPlaylist.hasEndTag && mediaPlaylist.playlistType != HlsMediaPlaylist.PLAYLIST_TYPE_VOD) {
                throw new IOException("Live HLS streams cannot be downloaded");
            }
            if (mediaPlaylist.protectionSchemes != null) {
                throw new IOException("DRM protected media cannot be downloaded");
            }
        }
        if (multivariantPlaylist != null) {
            if (multivariantPlaylist.variants.isEmpty()) throw new IOException("No playable HLS variants found");
            if (multivariantPlaylist.sessionKeyDrmInitData != null
                    && !multivariantPlaylist.sessionKeyDrmInitData.isEmpty()) {
                throw new IOException("DRM protected media cannot be downloaded");
            }
        }
        Tracks tracks = helper.getTracks(0);
        if (tracks.isEmpty()) throw new IOException("No downloadable tracks found");
        rejectDrmTracks(tracks);
    }

    static DownloadRequest buildRequest(String id, Uri uri, String mimeType, DownloadRequest prepared, byte[] data) {
        // media3 forbids customCacheKey for HLS/DASH/SS. Progressive MP4 gets a stable key so
        // the base key does not depend on a signed URL; HLS is namespaced by the prefix factory
        // because its playlist/segment/key-URI keys must stay URL based.
        String customCacheKey = isHls(mimeType) ? null : id;
        return new DownloadRequest.Builder(id, uri)
                .setMimeType(mimeType)
                .setStreamKeys(prepared.streamKeys)
                .setCustomCacheKey(customCacheKey)
                .setData(data)
                .build();
    }

    static void validateRequest(DownloadRequest request, String mimeType) throws IOException {
        validateUri(request.uri);
        if (request.keySetId != null) throw new IOException("DRM protected media cannot be downloaded");
        if (isHls(mimeType) && (request.streamKeys == null || request.streamKeys.isEmpty())) {
            throw new IOException("No downloadable HLS tracks found");
        }
    }

    private static void rejectDrmTracks(Tracks tracks) throws IOException {
        for (Tracks.Group group : tracks.getGroups()) {
            for (int i = 0; i < group.length; i++) {
                Format format = group.getTrackFormat(i);
                if (format != null && format.drmInitData != null) {
                    throw new IOException("DRM protected media cannot be downloaded");
                }
            }
        }
    }

    @Nullable
    private static String normalize(@Nullable String mimeType) {
        if (mimeType == null) return null;
        String value = mimeType.trim().toLowerCase(Locale.ROOT);
        int separator = value.indexOf(';');
        if (separator >= 0) value = value.substring(0, separator).trim();
        if (value.isEmpty()) return null;
        switch (value) {
            case "video/mp4":
            case "application/mp4":
                return MP4;
            case "application/x-mpegurl":
            case "application/vnd.apple.mpegurl":
            case "audio/mpegurl":
            case "audio/x-mpegurl":
                return HLS;
            case "application/octet-stream":
                return null;
            default:
                throw new IllegalArgumentException("Unsupported media type");
        }
    }

    @Nullable
    private static String infer(Uri uri) {
        String path = uri.getPath();
        if (path == null) return null;
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".m3u8") || lower.endsWith(".m3u")) return HLS;
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return MP4;
        if (lower.endsWith(".mpd") || lower.endsWith(".mkv") || lower.endsWith(".webm")
                || lower.endsWith(".flv") || lower.endsWith(".ts") || lower.endsWith(".mov")
                || lower.endsWith(".avi") || lower.endsWith(".wmv") || lower.endsWith(".mpeg")
                || lower.endsWith(".mpg")) {
            throw new IllegalArgumentException("Only MP4 or HLS downloads are supported");
        }
        return null;
    }
}
