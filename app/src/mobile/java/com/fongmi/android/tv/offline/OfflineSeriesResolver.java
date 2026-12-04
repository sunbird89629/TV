package com.fongmi.android.tv.offline;

import android.net.Uri;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Url;
import com.fongmi.android.tv.player.extractor.Source;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.playback.vod.VodDownloadPlan;
import com.fongmi.android.tv.utils.SourceUrl;
import com.github.catvod.Proxy;

import java.io.IOException;
import java.util.Objects;

final class OfflineSeriesResolver {

    private OfflineSeriesResolver() {
    }

    /**
     * One resolution outcome. A usable plan is returned with no reason; a skipped episode carries
     * only a closed {@link OfflineSeriesStore.Reason} code, never a message, URL, header or
     * exception text.
     */
    record Resolution(@Nullable VodDownloadPlan plan, @Nullable OfflineSeriesStore.Reason reason) {

        static Resolution resolved(VodDownloadPlan plan) {
            return new Resolution(plan, null);
        }

        static Resolution skipped(OfflineSeriesStore.Reason reason) {
            return new Resolution(null, reason);
        }
    }

    @Nullable
    static Site findSite(String key) {
        Site site = VodConfig.get().getSite(key);
        return site.isEmpty() ? null : site;
    }

    static boolean matchesSource(OfflineSeriesDownloads.Batch batch) {
        return Objects.equals(batch.subscriptionUrl(), VodConfig.getUrl())
                && batch.site() == findSite(batch.siteKey());
    }

    /**
     * Resolves one snapshotted episode without widening eligibility. Every gate below is the same
     * gate as before; it now reports which closed reason stopped the episode so the downloads list
     * can localize it. Reasons are classified per gate: a different line is not a quality
     * mismatch, and quality is not a generic failure.
     */
    static Resolution resolve(OfflineSeriesDownloads.Batch batch, OfflineSeriesDownloads.Episode episode) throws Exception {
        if (!matchesSource(batch)) return Resolution.skipped(OfflineSeriesStore.Reason.SOURCE_CHANGED);
        VodDownloadPlan current = episode.currentPlan();
        if (current != null && current.getRejection() == null && episode.target().equals(current.getTarget())
                && isDirect(current.getUri())) return Resolution.resolved(current);

        String sourceId = episode.sourceId();
        if (sourceId.isEmpty()) return Resolution.skipped(OfflineSeriesStore.Reason.NO_SOURCE);
        // The local site and an already-resolved id can only be expanded by the player itself.
        if (SiteApi.LOCAL.equals(batch.siteKey()) || SourceUrl.isResolved(sourceId)) {
            return Resolution.skipped(OfflineSeriesStore.Reason.UNSUPPORTED_SOURCE);
        }
        // A snapshot whose site is gone from the current config can no longer be honored exactly.
        if (batch.site() == null && !SiteApi.PUSH.equals(batch.siteKey())) {
            return Resolution.skipped(OfflineSeriesStore.Reason.SOURCE_CHANGED);
        }
        Result result = SiteApi.downloadContent(batch.siteKey(), batch.lineKey(), sourceId, batch.builtin(), batch.site());
        if (!matchesSource(batch)) return Resolution.skipped(OfflineSeriesStore.Reason.SOURCE_CHANGED);
        if (result.hasMsg()) throw new IOException("Episode source returned an error");
        if (!batch.lineKey().equals(result.getFlag())) return Resolution.skipped(OfflineSeriesStore.Reason.LINE_CHANGED);
        // Keep the original guard order. The code identifies the first true condition, not the
        // parser type. Check only if the address prefix is empty. Do not record the prefix.
        if (result.needParse()) return Resolution.skipped(OfflineSeriesStore.Reason.REQUIRES_PARSE_SOURCE_FLAG);
        if (result.isUseParse()) return Resolution.skipped(OfflineSeriesStore.Reason.REQUIRES_PARSE_CONFIG);
        if (!result.getPlayUrl().isEmpty()) return Resolution.skipped(OfflineSeriesStore.Reason.REQUIRES_PARSE_PLAY_URL);
        if (result.getAuth() != null) return Resolution.skipped(OfflineSeriesStore.Reason.PLAYBACK_AUTH);
        if (!result.getResolvedEpisodes().isEmpty()) return Resolution.skipped(OfflineSeriesStore.Reason.EXPANDED_EPISODE);

        Url url = result.getUrl();
        if (url.getValues().isEmpty()) return Resolution.skipped(OfflineSeriesStore.Reason.NO_SOURCE);
        int position = qualityPosition(url, batch.qualityPosition(), episode.target().getQualityName());
        if (position < 0) return Resolution.skipped(OfflineSeriesStore.Reason.QUALITY_MISMATCH);
        url.set(position);
        if (!isDirect(url.uri())) return Resolution.skipped(OfflineSeriesStore.Reason.UNSUPPORTED_SOURCE);
        VodDownloadPlan plan = VodDownloadPlan.create(episode.target(), PlaySpec.from(result, episode.target().getId(), null), false);
        if (plan.getRejection() != null) return Resolution.skipped(reason(plan.getRejection()));
        return Resolution.resolved(plan);
    }

    private static OfflineSeriesStore.Reason reason(VodDownloadPlan.Rejection rejection) {
        return switch (rejection) {
            case UNAVAILABLE -> OfflineSeriesStore.Reason.PLAN_UNAVAILABLE;
            case NOT_RESOLVED -> OfflineSeriesStore.Reason.PLAN_NOT_RESOLVED;
            case LIVE -> OfflineSeriesStore.Reason.PLAN_LIVE;
            case DRM -> OfflineSeriesStore.Reason.PLAN_DRM;
            case UNSUPPORTED_SOURCE -> OfflineSeriesStore.Reason.PLAN_UNSUPPORTED_SOURCE;
            case UNSUPPORTED_MULTIPLE -> OfflineSeriesStore.Reason.PLAN_UNSUPPORTED_MULTIPLE;
            case UNSUPPORTED_FORMAT -> OfflineSeriesStore.Reason.PLAN_UNSUPPORTED_FORMAT;
        };
    }

    private static int qualityPosition(Url url, int selected, String label) {
        int position = Math.max(0, selected);
        if (position >= url.getValues().size()) return -1;
        // A different position has a different single-episode download id.
        return label.isEmpty() || label.equalsIgnoreCase(url.n(position).trim()) ? position : -1;
    }

    private static boolean isDirect(@Nullable Uri uri) {
        if (uri == null || uri.getHost() == null) return false;
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) return false;
        if (uri.getPort() == Proxy.getPort() && "/proxy".equals(uri.getPath())) return false;
        return Source.get().canPreload(uri);
    }
}
