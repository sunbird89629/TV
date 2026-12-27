package com.fongmi.android.tv.download;

import android.app.Activity;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.bean.Parse;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.bean.Url;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.player.extractor.Source;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.player.parse.ParseRoute;
import com.fongmi.android.tv.player.parse.TypeOneParse;
import com.fongmi.android.tv.ui.activity.VideoActivity;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.SourceUrl;
import com.fongmi.download.DownloadPlan;
import com.fongmi.download.DownloadPolicy;
import com.fongmi.download.DownloadRejection;
import com.fongmi.download.DownloadTarget;
import com.fongmi.download.FollowSource;
import com.fongmi.download.OfflineArtwork;
import com.fongmi.download.FollowReminderActivity;
import com.fongmi.download.OfflineFollowReminder;
import com.fongmi.download.OfflineFollowStore;
import com.fongmi.download.OfflineSeriesDownloads;
import com.fongmi.download.OfflineSeriesStore;
import com.fongmi.download.SourceResolver;
import com.github.catvod.Proxy;
import com.google.common.net.HttpHeaders;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The host half of a whole-series download: it knows the site, the parser and the subscription.
 *
 * <p>It resolves one snapshotted episode without widening eligibility. Direct results and an
 * already-resolved current plan keep their previous path. A result that the player itself would
 * parse (and only such a result) may use the independent type-1 HTTP parser; every other parse
 * requirement keeps its original closed reason. The parser is never the player, so no playback
 * state is read or changed here.</p>
 */
public final class VodSourceResolver implements SourceResolver, FollowSource, OfflineArtwork.Source {

    @Nullable
    @Override
    public String subscriptionUrl() {
        return VodConfig.getUrl();
    }

    /**
     * The live site instance for a key, so a batch can prove it still points at the same object the
     * current configuration serves. A replaced site yields a new instance, which invalidates the
     * batch instead of silently resolving it against different content.
     */
    @Nullable
    @Override
    public Object bind(String siteKey) {
        Site site = VodConfig.get().getSite(siteKey);
        return site.isEmpty() ? null : site;
    }

    @Override
    public boolean matchesSource(OfflineSeriesDownloads.Batch batch, @Nullable Object binding) {
        return Objects.equals(batch.subscriptionUrl(), VodConfig.getUrl()) && binding == bind(batch.siteKey());
    }

    @Override
    public boolean openOnline(Activity activity, DownloadTarget target) {
        String siteKey = target.getSiteKey();
        if (!target.getSubscriptionKey().equals(VodConfig.getUrl())
                || (bind(siteKey) == null && !SiteApi.PUSH.equals(siteKey))) return false;
        VideoActivity.openFromDownloads(activity, siteKey, target.getVodId(), target.getVodName(), target.getLineKey());
        return true;
    }

    private static final ExecutorService FOLLOW_OPEN_EXECUTOR = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "follow-reminder-open");
        thread.setDaemon(true);
        return thread;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicLong FOLLOW_OPEN_GENERATION = new AtomicLong();

    /**
     * Re-resolves the exact discovered episode before opening it online. The reminder carries no
     * episode URL; the current catalogue line is matched by the same one-way download id and the
     * subscription fingerprint must still match. The exact source episode key is then passed only
     * through the in-memory launch intent, never persisted, so duplicate display names cannot
     * resolve to another episode while the reminder itself still stores no episode link or token.
     */
    @Override
    public boolean openFollowEpisode(Activity activity, OfflineFollowReminder.Target target) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return false;
        if (target == null || !target.routableOnline()) return false;
        final String expectedFingerprint = target.subscriptionFingerprint();
        final String siteKey = target.siteKey();
        final String vodId = target.vodId();
        final String lineKey = target.lineKey();
        final String reminderId = target.id();
        final long generation = FOLLOW_OPEN_GENERATION.incrementAndGet();
        FOLLOW_OPEN_EXECUTOR.execute(() -> {
            try {
                if (!isCurrent(generation)) return;
                VodConfig.get().ensureLoaded();
                if (!isCurrent(generation)) return;
                String subscriptionUrl = VodConfig.getUrl();
                if (subscriptionUrl == null || subscriptionUrl.isEmpty()
                        || !OfflineFollowStore.fingerprint(subscriptionUrl).equals(expectedFingerprint)) {
                    fail(activity, generation);
                    return;
                }
                Site site = VodConfig.get().getSite(siteKey);
                if (site.isEmpty() && !SiteApi.PUSH.equals(siteKey)) {
                    fail(activity, generation);
                    return;
                }
                Result result = SiteApi.detailContent(siteKey, vodId, target.builtin());
                if (!isCurrent(generation)) return;
                if (result.hasMsg() || result.getVod() == null) {
                    fail(activity, generation);
                    return;
                }
                Vod vod = result.getVod();
                Flag matched = null;
                for (Flag flag : vod.getFlags()) {
                    if (flag.getFlag().equals(lineKey)) {
                        matched = flag;
                        break;
                    }
                }
                if (matched == null) {
                    fail(activity, generation);
                    return;
                }
                String episodeName = null;
                String episodeKey = null;
                for (com.fongmi.android.tv.bean.Episode episode : matched.getEpisodes()) {
                    String sourceId = episode.getUrl();
                    if (sourceId == null || sourceId.trim().isEmpty()) continue;
                    String candidateKey = sourceId.trim();
                    DownloadTarget candidate = DownloadTarget.create(siteKey, subscriptionUrl, vodId,
                            vod.getName(), matched.getFlag(), matched.getShow(), candidateKey,
                            episode.getName(), target.qualityName(), target.qualityPosition());
                    if (candidate != null && reminderId.equals(candidate.getId())) {
                        episodeName = episode.getName();
                        episodeKey = candidateKey;
                        break;
                    }
                }
                if (episodeName == null || episodeName.trim().isEmpty()
                        || episodeKey == null || episodeKey.isEmpty()) {
                    fail(activity, generation);
                    return;
                }
                String after = VodConfig.getUrl();
                if (after == null || after.isEmpty()
                        || !OfflineFollowStore.fingerprint(after).equals(expectedFingerprint)) {
                    fail(activity, generation);
                    return;
                }
                final String resolvedName = episodeName.trim();
                final String resolvedKey = episodeKey;
                final String resolvedTitle = vod.getName();
                MAIN.post(() -> {
                    if (!isCurrent(generation)) return;
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    String latest = VodConfig.getUrl();
                    if (latest == null || latest.isEmpty()
                            || !OfflineFollowStore.fingerprint(latest).equals(expectedFingerprint)) {
                        followFailed(activity);
                        return;
                    }
                    // The trampoline lives in its own isolated task and this launch has no
                    // NEW_TASK flag, so singleTop VideoActivity cannot resolve back into an
                    // existing pinned default-affinity task.
                    VideoActivity.openFromDownloads(activity, siteKey, vodId, resolvedTitle,
                            lineKey, resolvedName, resolvedKey, expectedFingerprint);
                    FollowReminderActivity.closeTrampoline(activity, true);
                });
            } catch (Exception error) {
                fail(activity, generation);
            }
        });
        return true;
    }

    private static boolean isCurrent(long generation) {
        return generation == FOLLOW_OPEN_GENERATION.get();
    }

    private static void fail(Activity activity, long generation) {
        if (activity == null || generation != FOLLOW_OPEN_GENERATION.get()) return;
        MAIN.post(() -> {
            if (generation != FOLLOW_OPEN_GENERATION.get()) return;
            followFailed(activity);
        });
    }

    private static void followFailed(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        FollowReminderActivity.showUnavailable(activity);
        FollowReminderActivity.closeTrampoline(activity, false);
    }

    @Override
    public Resolution resolve(OfflineSeriesDownloads.Batch batch, OfflineSeriesDownloads.Episode episode) throws Exception {
        if (!matchesSource(batch, batch.sourceBinding())) return Resolution.skipped(OfflineSeriesStore.Reason.SOURCE_CHANGED);
        DownloadPlan current = episode.currentPlan();
        if (current != null && current.getRejection() == null && episode.target().equals(current.getTarget())
                && isDirect(current.getUri())) return Resolution.resolved(current);

        String sourceId = episode.sourceId();
        if (sourceId.isEmpty()) return Resolution.skipped(OfflineSeriesStore.Reason.NO_SOURCE);
        // The local site and an already-resolved id can only be expanded by the player itself.
        if (SiteApi.LOCAL.equals(batch.siteKey()) || SourceUrl.isResolved(sourceId)) {
            return Resolution.skipped(OfflineSeriesStore.Reason.UNSUPPORTED_SOURCE);
        }
        // A snapshot whose site is gone from the current config can no longer be honored exactly.
        Site site = siteOf(batch.sourceBinding());
        if (site == null && !SiteApi.PUSH.equals(batch.siteKey())) {
            return Resolution.skipped(OfflineSeriesStore.Reason.SOURCE_CHANGED);
        }
        Result result = SiteApi.downloadContent(batch.siteKey(), batch.lineKey(), sourceId, batch.builtin(), site);
        if (!matchesSource(batch, batch.sourceBinding())) return Resolution.skipped(OfflineSeriesStore.Reason.SOURCE_CHANGED);
        if (result.hasMsg()) throw new IOException("Episode source returned an error");
        if (!batch.lineKey().equals(result.getFlag())) return Resolution.skipped(OfflineSeriesStore.Reason.LINE_CHANGED);

        // A play URL prefix, auth context or expanded episode list is never by itself a reason to
        // parse. Without a playback parse requirement, keep the original guard order and reasons.
        if (result.needParse() || result.isUseParse()) return parse(batch, episode, result);
        if (!result.getPlayUrl().isEmpty()) return Resolution.skipped(OfflineSeriesStore.Reason.REQUIRES_PARSE_PLAY_URL);
        if (result.getAuth() != null) return Resolution.skipped(OfflineSeriesStore.Reason.PLAYBACK_AUTH);
        if (!result.getResolvedEpisodes().isEmpty()) return Resolution.skipped(OfflineSeriesStore.Reason.EXPANDED_EPISODE);

        Url url = result.getUrl();
        if (url.getValues().isEmpty()) return Resolution.skipped(OfflineSeriesStore.Reason.NO_SOURCE);
        int position = qualityPosition(url, batch.qualityPosition(), episode.target().getQualityName());
        if (position < 0) return Resolution.skipped(OfflineSeriesStore.Reason.QUALITY_MISMATCH);
        url.set(position);
        if (!isDirect(url.uri())) return Resolution.skipped(OfflineSeriesStore.Reason.UNSUPPORTED_SOURCE);
        DownloadPlan plan = DownloadPolicy.create(episode.target(), VodSourceFacts.of(PlaySpec.from(result, episode.target().getId(), null), false));
        if (plan.getRejection() != null) return Resolution.skipped(reason(plan.getRejection()));
        return Resolution.resolved(plan);
    }

    /**
     * Parses only the single route the player would choose. The line and selected quality are
     * checked before any parser IO, and the exact position is placed on the result so a parser
     * can never fall back to another quality. Auth and expanded-episode results keep their
     * previous restrictions, while DRM and live hints are rejected before the parser is called.
     */
    private Resolution parse(OfflineSeriesDownloads.Batch batch, OfflineSeriesDownloads.Episode episode,
                             Result result) throws Exception {
        if (result.getAuth() != null) return Resolution.skipped(OfflineSeriesStore.Reason.PLAYBACK_AUTH);
        if (!result.getResolvedEpisodes().isEmpty()) {
            return Resolution.skipped(OfflineSeriesStore.Reason.EXPANDED_EPISODE);
        }
        // These are already known from the source result; do not make a network request to
        // discover a rejection the final download plan would apply anyway.
        if (result.getDrm() != null) return Resolution.skipped(OfflineSeriesStore.Reason.PLAN_DRM);
        if (result.getTimeshift() != null) return Resolution.skipped(OfflineSeriesStore.Reason.PLAN_LIVE);

        Url url = result.getUrl();
        if (url.getValues().isEmpty()) return Resolution.skipped(OfflineSeriesStore.Reason.NO_SOURCE);
        int position = qualityPosition(url, batch.qualityPosition(), episode.target().getQualityName());
        if (position < 0) return Resolution.skipped(OfflineSeriesStore.Reason.QUALITY_MISMATCH);
        if (url.v(position).trim().isEmpty()) return Resolution.skipped(OfflineSeriesStore.Reason.NO_SOURCE);
        url.set(position);

        Parse parser = ParseRoute.select(result, result.isUseParse());
        // Only type-1 HTTP JSON is independent of the player. Anything else keeps the reason the
        // original playback gate would have reported.
        if (parser.getType() != 1) return Resolution.skipped(parseReason(result));
        if (!matchesSource(batch, batch.sourceBinding())) return Resolution.skipped(OfflineSeriesStore.Reason.SOURCE_CHANGED);

        TypeOneParse.Resolved parsed = TypeOneParse.resolve(parser, result);
        if (!matchesSource(batch, batch.sourceBinding())) return Resolution.skipped(OfflineSeriesStore.Reason.SOURCE_CHANGED);
        if (parsed == null || parsed.url() == null || parsed.url().trim().isEmpty()) {
            // The parser reached no media address. Treat it as transient so the episode can be
            // retried; never record the raw address or headers.
            throw new IOException("Episode parser returned no media address");
        }

        // Preserve the result's format, DRM, auth, timeshift and identity; only the parsed URL and
        // headers are added. A Range header belongs to the player request, not the downloader.
        PlaySpec spec = PlaySpec.fromParse(result, episode.target().getId(), null);
        spec.setUrl(parsed.url());
        spec.setHeaders(downloadHeaders(parsed.headers()));
        if (!isDirect(spec.getUri())) return Resolution.skipped(OfflineSeriesStore.Reason.UNSUPPORTED_SOURCE);
        DownloadPlan plan = DownloadPolicy.create(episode.target(), VodSourceFacts.of(spec, false));
        if (plan.getRejection() != null) return Resolution.skipped(reason(plan.getRejection()));
        return Resolution.resolved(plan);
    }

    @Nullable
    private static Site siteOf(@Nullable Object binding) {
        return binding instanceof Site site ? site : null;
    }

    /**
     * Fetches the latest episode list of one followed series line. The subscription fingerprint,
     * site and line are verified before returning episodes; failures use a closed reason code so
     * nothing misleading is persisted or downloaded from another source.
     */
    @Nullable
    @Override
    public Snapshot fetch(Query query) throws Exception {
        if (query == null) throw new Failure(OfflineFollowStore.Reason.SOURCE_UNAVAILABLE);
        try {
            VodConfig.get().ensureLoaded();
        } catch (RuntimeException error) {
            throw new Failure(OfflineFollowStore.Reason.NETWORK, error);
        }
        String subscriptionUrl = VodConfig.getUrl();
        if (subscriptionUrl == null || subscriptionUrl.isEmpty()
                || !OfflineFollowStore.fingerprint(subscriptionUrl).equals(query.subscriptionFingerprint())) {
            throw new Failure(OfflineFollowStore.Reason.SOURCE_CHANGED);
        }
        Site site = VodConfig.get().getSite(query.siteKey());
        if (site.isEmpty() && !SiteApi.PUSH.equals(query.siteKey())) {
            throw new Failure(OfflineFollowStore.Reason.SOURCE_CHANGED);
        }
        Result result;
        try {
            result = SiteApi.detailContent(query.siteKey(), query.vodId(), query.builtin());
        } catch (Exception error) {
            throw new Failure(OfflineFollowStore.Reason.NETWORK, error);
        }
        if (result.hasMsg()) throw new Failure(OfflineFollowStore.Reason.SOURCE_UNAVAILABLE);
        Vod vod = result.getVod();
        Flag matched = null;
        for (Flag flag : vod.getFlags()) {
            if (flag.getFlag().equals(query.lineKey())) {
                matched = flag;
                break;
            }
        }
        if (matched == null) throw new Failure(OfflineFollowStore.Reason.LINE_CHANGED);
        List<FollowSource.Episode> episodes = new ArrayList<>();
        for (com.fongmi.android.tv.bean.Episode episode : matched.getEpisodes()) {
            if (episode.getUrl().isEmpty()) continue;
            episodes.add(new FollowSource.Episode(episode.getUrl(), episode.getName()));
        }
        if (episodes.isEmpty()) throw new Failure(OfflineFollowStore.Reason.SOURCE_UNAVAILABLE);
        return new Snapshot(subscriptionUrl, vod.getName(), matched.getShow(), episodes, vod.getPic());
    }

    @Nullable
    @Override
    public String findArtwork(OfflineArtwork.Key key) {
        AppDatabase database = AppDatabase.get();
        for (Config config : database.getConfigDao().findUrlByType(VodConfig.VOD)) {
            if (!key.matchesSubscription(config.getUrl())) continue;
            int cid = config.getId();
            String historyKey = key.siteKey() + AppDatabase.SYMBOL + key.vodId() + AppDatabase.SYMBOL + cid;
            History history = database.getHistoryDao().find(cid, historyKey);
            return history == null ? null : history.getVodPic();
        }
        return null;
    }

    @Nullable
    @Override
    public Object artworkModel(String url) {
        return ImgUtil.getUrl(url);
    }

    private static OfflineSeriesStore.Reason parseReason(Result result) {
        if (result.needParse()) return OfflineSeriesStore.Reason.REQUIRES_PARSE_SOURCE_FLAG;
        if (result.isUseParse()) return OfflineSeriesStore.Reason.REQUIRES_PARSE_CONFIG;
        if (!result.getPlayUrl().isEmpty()) return OfflineSeriesStore.Reason.REQUIRES_PARSE_PLAY_URL;
        return OfflineSeriesStore.Reason.UNSUPPORTED_SOURCE;
    }

    private static Map<String, String> downloadHeaders(@Nullable Map<String, String> headers) {
        Map<String, String> copy = new HashMap<>();
        if (headers == null) return copy;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || HttpHeaders.RANGE.equalsIgnoreCase(entry.getKey())) continue;
            copy.put(entry.getKey(), entry.getValue());
        }
        return copy;
    }

    private static OfflineSeriesStore.Reason reason(DownloadRejection rejection) {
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
