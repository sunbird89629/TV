package com.fongmi.android.tv.playback.vod;

import android.net.Uri;
import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MimeTypes;

import com.fongmi.android.tv.player.extractor.Source;
import com.fongmi.android.tv.player.media.ConcatenatingUrl;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.utils.SourceUrl;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Eligibility decision and enqueue payload for the mobile episode download entry.
 *
 * <p>Built only from a {@link PlaySpec} that the player has already resolved for the exact
 * {@link VodDownloadTarget} (see {@code PlayerManager#getResolvedPlaySpec(Object)}), never from a
 * pending {@code Result}. The resulting URI and headers are what the player itself would use, so
 * parsed redirects and auth-derived headers are honored.</p>
 */
public final class VodDownloadPlan {

    /** Why a download cannot start. The UI maps these to mobile-only string resources. */
    public enum Rejection {
        UNAVAILABLE,
        NOT_RESOLVED,
        LIVE,
        DRM,
        UNSUPPORTED_SOURCE,
        UNSUPPORTED_MULTIPLE,
        UNSUPPORTED_FORMAT
    }

    private static final String MIME_MP4 = MimeTypes.VIDEO_MP4;
    private static final String MIME_HLS = MimeTypes.APPLICATION_M3U8;

    private final VodDownloadTarget target;
    private final Rejection rejection;
    private final Uri uri;
    private final String mimeType;
    private final Map<String, String> headers;

    private VodDownloadPlan(VodDownloadTarget target, Rejection rejection, Uri uri, String mimeType, Map<String, String> headers) {
        this.target = target;
        this.rejection = rejection;
        this.uri = uri;
        this.mimeType = mimeType;
        this.headers = headers;
    }

    public static VodDownloadPlan create(@Nullable VodDownloadTarget target, @Nullable PlaySpec spec, boolean livePlayback) {
        if (target == null) return reject(Rejection.UNAVAILABLE);
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return reject(Rejection.NOT_RESOLVED);
        if (livePlayback || spec.getTimeshift() != null) return reject(Rejection.LIVE);
        if (spec.getDrm() != null) return reject(Rejection.DRM);
        if (spec.getIsoEditionIndex() != C.INDEX_UNSET) return reject(Rejection.UNSUPPORTED_MULTIPLE);
        String url = spec.getUrl();
        Uri uri = spec.getUri();
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) return reject(Rejection.UNSUPPORTED_SOURCE);
        if (SourceUrl.match(url)) return reject(Rejection.UNSUPPORTED_SOURCE);
        if (ConcatenatingUrl.matches(url)) return reject(Rejection.UNSUPPORTED_MULTIPLE);
        if (Source.isBuiltin(url)) return reject(Rejection.UNSUPPORTED_SOURCE);
        MimeKind kind = resolveMime(spec, uri);
        if (kind == MimeKind.UNSUPPORTED) return reject(Rejection.UNSUPPORTED_FORMAT);
        String mimeType = kind.mimeType;
        Map<String, String> headers = new HashMap<>();
        Map<String, String> source = spec.getHeaders();
        if (source != null) headers.putAll(source);
        return new VodDownloadPlan(target, null, uri, mimeType, headers);
    }

    private static VodDownloadPlan reject(Rejection rejection) {
        return new VodDownloadPlan(null, rejection, null, null, null);
    }

    @Nullable
    public VodDownloadTarget getTarget() {
        return target;
    }

    @Nullable
    public Rejection getRejection() {
        return rejection;
    }

    @Nullable
    public Uri getUri() {
        return uri;
    }

    @Nullable
    public String getMimeType() {
        return mimeType;
    }

    public Map<String, String> getHeaders() {
        return headers == null ? Map.of() : headers;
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

    private static MimeKind resolveMime(PlaySpec spec, Uri uri) {
        String format = spec.getFormat();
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
