package com.fongmi.android.tv.download;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.playback.vod.EpisodeRef;
import com.fongmi.android.tv.playback.vod.VodPlaybackController.SeriesDownloadEpisode;
import com.fongmi.android.tv.playback.vod.VodPlaybackController.SeriesDownloadSnapshot;
import com.fongmi.download.DownloadPlan;
import com.fongmi.download.DownloadTarget;
import com.fongmi.download.OfflineFollowCandidate;
import com.fongmi.download.OfflineSeriesDownloads;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Turns a selection of snapshot episode indices into the batch submitted by
 * {@link OfflineSeriesDownloads#startWithResult}. Lives in the mobile flavor because the download
 * module types are only visible there.
 */
public final class SeriesDownloadSelection {

    private SeriesDownloadSelection() {
    }

    @Nullable
    public static DownloadTarget targetAt(SeriesDownloadSnapshot snapshot, int index) {
        if (snapshot == null || index < 0 || index >= snapshot.episodes().size()) return null;
        return VodTargets.of(snapshot.episodes().get(index).target());
    }

    /** Original episode names in snapshot list order. */
    public static String[] episodeNames(SeriesDownloadSnapshot snapshot) {
        if (snapshot == null) return new String[0];
        List<SeriesDownloadEpisode> episodes = snapshot.episodes();
        String[] names = new String[episodes.size()];
        for (int i = 0; i < episodes.size(); i++) {
            DownloadTarget target = VodTargets.of(episodes.get(i).target());
            String name = target == null ? "" : target.getEpisodeName();
            if (name == null || name.isEmpty()) name = target == null ? "" : target.getId();
            names[i] = name;
        }
        return names;
    }

    /** Logical download ids in snapshot list order; entries without a target id are skipped later. */
    public static List<String> ids(SeriesDownloadSnapshot snapshot) {
        List<String> ids = new ArrayList<>();
        if (snapshot == null) return ids;
        for (SeriesDownloadEpisode episode : snapshot.episodes()) {
            DownloadTarget target = VodTargets.of(episode.target());
            if (target != null) ids.add(target.getId());
        }
        return ids;
    }

    /** Snapshot index of the playing episode, or -1 when it is not in the list. */
    public static int indexOf(SeriesDownloadSnapshot snapshot, @Nullable EpisodeRef ref) {
        if (snapshot == null) return -1;
        DownloadTarget wanted = VodTargets.of(ref);
        if (wanted == null) return -1;
        List<SeriesDownloadEpisode> episodes = snapshot.episodes();
        for (int i = 0; i < episodes.size(); i++) {
            DownloadTarget target = VodTargets.of(episodes.get(i).target());
            if (target != null && wanted.getId().equals(target.getId())) return i;
        }
        return -1;
    }

    /**
     * Converts the player's current series snapshot into the module's follow candidate. Returns
     * {@code null} when the snapshot has no usable episode or spans more than one download group.
     */
    @Nullable
    public static OfflineFollowCandidate followCandidate(@Nullable SeriesDownloadSnapshot snapshot) {
        if (snapshot == null || snapshot.episodes().isEmpty()) return null;
        List<OfflineFollowCandidate.Episode> episodes = new ArrayList<>();
        String vodId = "";
        for (SeriesDownloadEpisode episode : snapshot.episodes()) {
            DownloadTarget target = VodTargets.of(episode.target());
            if (target == null || target.getId().isEmpty()) continue;
            if (vodId.isEmpty()) vodId = target.getVodId();
            episodes.add(new OfflineFollowCandidate.Episode(target, episode.sourceId()));
        }
        if (episodes.isEmpty() || vodId.isEmpty()) return null;
        OfflineFollowCandidate candidate = new OfflineFollowCandidate(snapshot.title(),
                snapshot.subscriptionUrl(), snapshot.siteKey(), vodId, snapshot.lineKey(),
                snapshot.lineLabel(), snapshot.qualityLabel(), snapshot.qualityPosition(),
                snapshot.builtin(), snapshot.useParse(), episodes);
        return candidate.groupId() == null ? null : candidate;
    }

    /**
     * Builds one batch for the selected snapshot indices. Returns {@code null} when nothing valid
     * is selected or the selection somehow spans more than one download group.
     */
    @Nullable
    public static OfflineSeriesDownloads.Batch buildBatch(SeriesDownloadSnapshot snapshot,
                                                          @Nullable List<Integer> indices,
                                                          @Nullable DownloadPlan currentPlan,
                                                          String lineLabel, String qualityLabel) {
        if (snapshot == null || indices == null || indices.isEmpty()) return null;
        List<SeriesDownloadEpisode> source = snapshot.episodes();
        TreeSet<Integer> ordered = new TreeSet<>(indices);
        DownloadTarget currentTarget = VodTargets.of(snapshot.currentTarget());
        String currentId = currentTarget == null ? "" : currentTarget.getId();
        List<OfflineSeriesDownloads.Episode> episodes = new ArrayList<>();
        java.util.LinkedHashMap<String, OfflineSeriesDownloads.Episode> unique = new java.util.LinkedHashMap<>();
        for (int index : ordered) {
            if (index < 0 || index >= source.size()) continue;
            SeriesDownloadEpisode item = source.get(index);
            DownloadTarget target = VodTargets.of(item.target());
            if (target == null || target.getId().isEmpty()) continue;
            DownloadPlan plan = null;
            if (currentPlan != null && currentPlan.getRejection() == null && !currentId.isEmpty()
                    && currentId.equals(target.getId()) && currentPlan.getTarget() != null
                    && target.getId().equals(currentPlan.getTarget().getId())) {
                plan = currentPlan;
            }
            String sourceId = item.sourceId();
            if (sourceId == null || sourceId.isEmpty()) continue;
            unique.putIfAbsent(target.getId(), new OfflineSeriesDownloads.Episode(target, sourceId, plan));
        }
        if (unique.isEmpty()) return null;
        String groupId = null;
        for (OfflineSeriesDownloads.Episode episode : unique.values()) {
            String candidate = episode.target().getGroupId();
            if (groupId == null) groupId = candidate;
            else if (!groupId.equals(candidate)) return null;
        }
        episodes.addAll(unique.values());
        return new OfflineSeriesDownloads.Batch(groupId, snapshot.title(), snapshot.subscriptionUrl(),
                snapshot.siteKey(), snapshot.lineKey(), lineLabel, qualityLabel,
                snapshot.qualityPosition(), snapshot.builtin(), snapshot.useParse(), episodes, snapshot.site());
    }
}
