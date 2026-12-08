package com.fongmi.download;

import android.net.Uri;
import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.media3.common.MimeTypes;

import java.util.HashMap;
import java.util.Locale;

/**
 * Decides whether one resolved source may be downloaded, and with which MIME type.
 *
 * <p>Only HTTP(S) MP4 and on-demand HLS are accepted. The check order is part of the contract: a
 * fixable condition (not resolved yet) is reported before a permanent one, and a multi-stream
 * source is reported as multi-part rather than as an unsupported source. Every rejection maps to
 * one closed reason that the download UI can translate.</p>
 */
public final class DownloadPolicy {

    private static final String MIME_MP4 = MimeTypes.VIDEO_MP4;
    private static final String MIME_HLS = MimeTypes.APPLICATION_M3U8;

    private DownloadPolicy() {
    }

    public static DownloadPlan create(@Nullable DownloadTarget target, @Nullable SourceFacts facts) {
        if (target == null) return DownloadPlan.rejected(DownloadRejection.UNAVAILABLE);
        if (facts == null || TextUtils.isEmpty(facts.url()) || facts.uri() == null) return DownloadPlan.rejected(DownloadRejection.NOT_RESOLVED);
        if (facts.live()) return DownloadPlan.rejected(DownloadRejection.LIVE);
        if (facts.drm()) return DownloadPlan.rejected(DownloadRejection.DRM);
        if (facts.isoMultiple()) return DownloadPlan.rejected(DownloadRejection.UNSUPPORTED_MULTIPLE);
        if (!facts.httpScheme()) return DownloadPlan.rejected(DownloadRejection.UNSUPPORTED_SOURCE);
        if (facts.prefixedSource()) return DownloadPlan.rejected(DownloadRejection.UNSUPPORTED_SOURCE);
        if (facts.concatenated()) return DownloadPlan.rejected(DownloadRejection.UNSUPPORTED_MULTIPLE);
        if (facts.builtinSource()) return DownloadPlan.rejected(DownloadRejection.UNSUPPORTED_SOURCE);
        MimeKind kind = resolveMime(facts.format(), facts.uri());
        if (kind == MimeKind.UNSUPPORTED) return DownloadPlan.rejected(DownloadRejection.UNSUPPORTED_FORMAT);
        return DownloadPlan.resolved(target, facts.uri(), kind.mimeType, new HashMap<>(facts.headers()));
    }

    /**
     * An unknown kind is allowed through for the backend to inspect from the response; an
     * explicitly named but unsupported format is rejected before anything is written.
     */
    private enum MimeKind {
        MP4(MIME_MP4),
        HLS(MIME_HLS),
        UNKNOWN(null),
        UNSUPPORTED(null);

        private final String mimeType;

        MimeKind(String mimeType) {
            this.mimeType = mimeType;
        }
    }

    private static MimeKind resolveMime(@Nullable String format, Uri uri) {
        if (!TextUtils.isEmpty(format)) return toMime(format);
        return fromPath(uri.getPath());
    }

    private static MimeKind toMime(String format) {
        String value = format.toLowerCase(Locale.ROOT);
        if (value.contains("mpegurl") || value.contains("m3u8")) return MimeKind.HLS;
        if (value.equals("hls") || value.equals("m3u")) return MimeKind.HLS;
        if (value.contains("mp4") || value.contains("m4v")) return MimeKind.MP4;
        return MimeKind.UNSUPPORTED;
    }

    private static MimeKind fromPath(@Nullable String path) {
        if (TextUtils.isEmpty(path)) return MimeKind.UNKNOWN;
        String value = path.toLowerCase(Locale.ROOT);
        if (value.endsWith(".m3u8") || value.endsWith(".m3u")) return MimeKind.HLS;
        if (value.endsWith(".mp4") || value.endsWith(".m4v")) return MimeKind.MP4;
        return MimeKind.UNKNOWN;
    }
}
