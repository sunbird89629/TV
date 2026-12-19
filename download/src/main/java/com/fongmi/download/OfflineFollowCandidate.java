package com.fongmi.download;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Plain snapshot of a series the user is about to follow, created from the player's current
 * series download snapshot. The host converts its {@code SeriesDownloadSnapshot} into this type
 * so the download module never needs the player's classes.
 */
public record OfflineFollowCandidate(String title, String subscriptionUrl, String siteKey, String vodId,
                                     String lineKey, String lineLabel, String qualityName,
                                     int qualityPosition, boolean builtin, boolean useParse,
                                     List<Episode> episodes) {

    public record Episode(DownloadTarget target, String sourceId) {

        public Episode {
            sourceId = sourceId == null ? "" : sourceId.trim();
        }
    }

    public OfflineFollowCandidate {
        title = clean(title);
        subscriptionUrl = clean(subscriptionUrl);
        siteKey = clean(siteKey);
        vodId = clean(vodId);
        lineKey = clean(lineKey);
        lineLabel = clean(lineLabel);
        qualityName = clean(qualityName);
        qualityPosition = Math.max(0, qualityPosition);
        List<Episode> copy = new ArrayList<>();
        if (episodes != null) {
            for (Episode episode : episodes) {
                if (episode == null || episode.target() == null) continue;
                if (episode.target().getId().isEmpty()) continue;
                copy.add(episode);
            }
        }
        episodes = List.copyOf(copy);
    }

    @Nullable
    public String groupId() {
        if (episodes.isEmpty()) return null;
        String group = episodes.get(0).target().getGroupId();
        for (Episode episode : episodes) {
            if (!group.equals(episode.target().getGroupId())) return null;
        }
        return group.isEmpty() ? null : group;
    }

    private static String clean(@Nullable String value) {
        return value == null ? "" : value.trim();
    }
}
