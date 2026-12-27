package com.fongmi.download;

import android.app.Activity;

import androidx.annotation.Nullable;

/**
 * The host application's side of a whole-series download.
 *
 * <p>The download module never knows how a catalogue resolves an episode: the host owns the site,
 * the parser and the subscription. This port carries exactly the three questions a batch needs
 * answered, so the module can keep its own queueing, persistence and UI.</p>
 *
 * <p>Implementations are called from a background resolver thread, except
 * {@link #matchesSource(OfflineSeriesDownloads.Batch, Object)} and {@link #bind(String)} which the
 * module also calls on the main thread. They must be cheap and must never block on I/O beyond the
 * source request itself.</p>
 */
public interface SourceResolver {

    /** The subscription the host is currently serving, or empty when none is loaded. */
    @Nullable
    String subscriptionUrl();

    /**
     * Opaque host context for one site key, or {@code null} when the site is no longer known.
     * The module stores it on a batch and hands it back unchanged.
     */
    @Nullable
    Object bind(String siteKey);

    /**
     * Whether the batch still belongs to the current subscription and site. A batch that no longer
     * matches must not be resolved, because its stored line and quality belong to other content.
     */
    boolean matchesSource(OfflineSeriesDownloads.Batch batch, @Nullable Object binding);

    /** Opens a download group's catalogue title in the host player. Called on the main thread. */
    default boolean openOnline(Activity activity, DownloadTarget target) {
        return false;
    }

    /**
     * Opens one exact follow-reminder episode online in the host player. Called on the main
     * thread. The target carries only safe catalogue identity and a one-way fingerprint, never a
     * subscription URL, signed episode link, token or header. Returning {@code false} means the
     * source changed or the host could not start the route; the caller reports it gracefully.
     */
    default boolean openFollowEpisode(Activity activity, OfflineFollowReminder.Target target) {
        return false;
    }

    /**
     * Resolves one snapshotted episode without widening eligibility.
     *
     * @throws Exception for a transient failure that may be retried; a permanent condition must be
     *                   returned as a {@link Resolution} with a reason instead
     */
    Resolution resolve(OfflineSeriesDownloads.Batch batch, OfflineSeriesDownloads.Episode episode) throws Exception;

    /**
     * One resolution outcome. A usable plan is returned with no reason; a skipped episode carries
     * only a closed {@link OfflineSeriesStore.Reason} code, never a message, URL, header or
     * exception text.
     */
    record Resolution(@Nullable DownloadPlan plan, @Nullable OfflineSeriesStore.Reason reason) {

        public static Resolution resolved(DownloadPlan plan) {
            return new Resolution(plan, null);
        }

        public static Resolution skipped(OfflineSeriesStore.Reason reason) {
            return new Resolution(null, reason);
        }
    }
}
