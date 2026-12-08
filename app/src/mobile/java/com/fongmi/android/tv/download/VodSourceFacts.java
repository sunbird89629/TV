package com.fongmi.android.tv.download;

import android.net.Uri;
import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.media3.common.C;

import com.fongmi.android.tv.player.extractor.Source;
import com.fongmi.android.tv.player.media.ConcatenatingUrl;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.utils.SourceUrl;
import com.fongmi.download.SourceFacts;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Translates the spec the player actually resolved into the facts the download policy consumes.
 *
 * <p>This class owns every judgement that depends on host URL schemes, so the download module only
 * ever sees named facts. The resulting URL and headers are the ones the player itself would use,
 * so parsed redirects and auth-derived headers are honored.</p>
 */
public final class VodSourceFacts {

    private VodSourceFacts() {
    }

    @Nullable
    public static SourceFacts of(@Nullable PlaySpec spec, boolean livePlayback) {
        if (spec == null) return null;
        String url = spec.getUrl();
        Uri uri = spec.getUri();
        String scheme = uri == null || uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        Map<String, String> headers = new HashMap<>();
        if (spec.getHeaders() != null) headers.putAll(spec.getHeaders());
        boolean empty = TextUtils.isEmpty(url);
        return new SourceFacts(
                url,
                uri,
                spec.getFormat(),
                headers,
                livePlayback || spec.getTimeshift() != null,
                spec.getDrm() != null,
                spec.getIsoEditionIndex() != C.INDEX_UNSET,
                "http".equals(scheme) || "https".equals(scheme),
                !empty && SourceUrl.match(url),
                !empty && ConcatenatingUrl.matches(url),
                !empty && Source.isBuiltin(url));
    }
}
