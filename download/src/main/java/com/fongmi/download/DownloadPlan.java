package com.fongmi.download;

import android.net.Uri;

import androidx.annotation.Nullable;

import java.util.Map;

/**
 * Eligibility decision and enqueue payload for one download.
 *
 * <p>A plan is either a resolved request (target, URI, MIME type and headers) or a rejection with
 * a closed reason code. It never carries exception text, and it is built only from the source the
 * player itself resolved, so parsed redirects and auth-derived headers are honored.</p>
 */
public final class DownloadPlan {

    private final DownloadTarget target;
    private final DownloadRejection rejection;
    private final Uri uri;
    private final String mimeType;
    private final Map<String, String> headers;

    private DownloadPlan(DownloadTarget target, DownloadRejection rejection, Uri uri, String mimeType, Map<String, String> headers) {
        this.target = target;
        this.rejection = rejection;
        this.uri = uri;
        this.mimeType = mimeType;
        this.headers = headers;
    }

    static DownloadPlan resolved(DownloadTarget target, Uri uri, String mimeType, Map<String, String> headers) {
        return new DownloadPlan(target, null, uri, mimeType, headers);
    }

    public static DownloadPlan rejected(DownloadRejection rejection) {
        return new DownloadPlan(null, rejection, null, null, null);
    }

    @Nullable
    public DownloadTarget getTarget() {
        return target;
    }

    @Nullable
    public DownloadRejection getRejection() {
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
}
