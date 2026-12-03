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

    @Nullable
    static Site findSite(String key) {
        Site site = VodConfig.get().getSite(key);
        return site.isEmpty() ? null : site;
    }

    static boolean matchesSource(OfflineSeriesDownloads.Batch batch) {
        return Objects.equals(batch.subscriptionUrl(), VodConfig.getUrl())
                && batch.site() == findSite(batch.siteKey());
    }

    @Nullable
    static VodDownloadPlan resolve(OfflineSeriesDownloads.Batch batch, OfflineSeriesDownloads.Episode episode) throws Exception {
        if (!matchesSource(batch)) return null;
        VodDownloadPlan current = episode.currentPlan();
        if (current != null && current.getRejection() == null && episode.target().equals(current.getTarget())
                && isDirect(current.getUri())) return current;

        String sourceId = episode.sourceId();
        if (sourceId.isEmpty() || SiteApi.LOCAL.equals(batch.siteKey()) || SourceUrl.isResolved(sourceId)
                || (batch.site() == null && !SiteApi.PUSH.equals(batch.siteKey()))) return null;
        Result result = SiteApi.downloadContent(batch.siteKey(), batch.lineKey(), sourceId, batch.builtin(), batch.site());
        if (!matchesSource(batch)) return null;
        if (result.hasMsg()) throw new IOException("Episode source returned an error");
        if (!batch.lineKey().equals(result.getFlag()) || result.needParse() || result.isUseParse()
                || !result.getPlayUrl().isEmpty() || result.getAuth() != null
                || !result.getResolvedEpisodes().isEmpty()) return null;

        Url url = result.getUrl();
        int position = qualityPosition(url, batch.qualityPosition(), episode.target().getQualityName());
        if (position < 0) return null;
        url.set(position);
        if (!isDirect(url.uri())) return null;
        return VodDownloadPlan.create(episode.target(), PlaySpec.from(result, episode.target().getId(), null), false);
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
