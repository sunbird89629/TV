package com.fongmi.download;

import androidx.annotation.Nullable;

/**
 * Process-wide holder for the host's {@link SourceResolver}.
 *
 * <p>The download service, the download list and a batch resumed after a process restart all run
 * without a player screen, so the resolver cannot be passed through an Intent. The host installs
 * one implementation at application start.</p>
 *
 * <p>Without an installed resolver every decision fails closed: a batch episode is skipped with
 * {@link OfflineSeriesStore.Reason#SOURCE_CHANGED} and no request is made, because the module can
 * no longer prove that the stored line and quality still describe the current subscription.</p>
 */
public final class OfflineWiring {

    @Nullable
    private static volatile SourceResolver resolver;
    @Nullable
    private static volatile FollowSource followSource;
    @Nullable
    private static volatile OfflineArtwork.Source artworkSource;

    private OfflineWiring() {
    }

    public static void install(SourceResolver value) {
        resolver = value;
        followSource = value instanceof FollowSource source ? source : null;
        artworkSource = value instanceof OfflineArtwork.Source source ? source : null;
    }

    @Nullable
    public static SourceResolver resolver() {
        return resolver;
    }

    @Nullable
    public static FollowSource followSource() {
        return followSource;
    }

    @Nullable
    static OfflineArtwork.Source artworkSource() {
        return artworkSource;
    }

    /** The current subscription, or empty when nothing is installed. */
    static String subscription() {
        SourceResolver current = resolver;
        String url = current == null ? null : current.subscriptionUrl();
        return url == null ? "" : url;
    }

    @Nullable
    static Object bind(String siteKey) {
        SourceResolver current = resolver;
        return current == null ? null : current.bind(siteKey == null ? "" : siteKey);
    }

    static boolean matchesSource(OfflineSeriesDownloads.Batch batch) {
        SourceResolver current = resolver;
        return current != null && current.matchesSource(batch, batch.sourceBinding());
    }

    static SourceResolver.Resolution resolve(OfflineSeriesDownloads.Batch batch, OfflineSeriesDownloads.Episode episode) throws Exception {
        SourceResolver current = resolver;
        if (current == null) return SourceResolver.Resolution.skipped(OfflineSeriesStore.Reason.SOURCE_CHANGED);
        return current.resolve(batch, episode);
    }
}
