package com.fongmi.download;

import android.net.Uri;

import androidx.annotation.Nullable;

import java.util.Map;

/**
 * Everything the download policy needs to know about one resolved media source, expressed without
 * any player or catalogue type.
 *
 * <p>The host application owns the knowledge of its own URL schemes and parser results. It fills
 * this record from the spec the player actually resolved, so the decision below is taken on the
 * same URL and headers the player would use. Each boolean is a separate fact, never a
 * pre-computed verdict, because the policy reports a different rejection for each one.</p>
 *
 * @param url             the resolved media address; empty means the source is not resolved yet
 * @param uri             the same address parsed, used for scheme and path checks
 * @param format          the player's declared format hint, or {@code null} when unknown
 * @param headers         request headers the player would send, already stripped of Range
 * @param live            live playback or a timeshift window; such a source has no fixed length
 * @param drm             the source needs a DRM session, so its bytes are not portable
 * @param isoMultiple     a multi-edition disc request rather than a single media stream
 * @param httpScheme      the address is plain HTTP(S)
 * @param prefixedSource  the address carries a source prefix that is not a fetchable URL
 * @param concatenated    the address joins several streams into one playback item
 * @param builtinSource   the address is served by the app itself, not by a remote host
 */
public record SourceFacts(@Nullable String url, @Nullable Uri uri, @Nullable String format,
                          Map<String, String> headers, boolean live, boolean drm, boolean isoMultiple,
                          boolean httpScheme, boolean prefixedSource, boolean concatenated,
                          boolean builtinSource) {

    public SourceFacts {
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }
}
