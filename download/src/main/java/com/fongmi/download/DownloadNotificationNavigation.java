package com.fongmi.download;

import androidx.annotation.Nullable;

import java.util.List;

/**
 * Decides where a tap on the download notification body should go.
 *
 * <p>The download service keeps one aggregate foreground notification. A single active task can
 * open the matching series episode list or the standalone video detail page; several active tasks
 * keep the download centre as their destination. Identity is always the existing download record
 * id and {@link OfflineSeriesStore} episode membership, never a title or list position.</p>
 */
final class DownloadNotificationNavigation {

    enum Kind {
        DOWNLOAD_CENTER,
        SERIES_EPISODES,
        VIDEO_DETAIL
    }

    record Destination(Kind kind, @Nullable String id) {
        Destination {
            kind = kind == null ? Kind.DOWNLOAD_CENTER : kind;
            if (kind != Kind.DOWNLOAD_CENTER && (id == null || id.isEmpty())) {
                kind = Kind.DOWNLOAD_CENTER;
                id = null;
            }
            if (kind == Kind.DOWNLOAD_CENTER) id = null;
        }

        static Destination downloadCenter() {
            return new Destination(Kind.DOWNLOAD_CENTER, null);
        }

        static Destination seriesEpisodes(String groupId) {
            return new Destination(Kind.SERIES_EPISODES, normalize(groupId));
        }

        static Destination videoDetail(String downloadId) {
            return new Destination(Kind.VIDEO_DETAIL, normalize(downloadId));
        }
    }

    interface GroupLookup {
        /** Returns the group id containing this download id, or {@code null} for a standalone record. */
        @Nullable
        String groupIdFor(String downloadId);
    }

    private DownloadNotificationNavigation() {
    }

    static Destination resolve(@Nullable List<String> downloadIds, @Nullable GroupLookup lookup) {
        if (downloadIds == null || downloadIds.size() != 1) return Destination.downloadCenter();
        String id = normalize(downloadIds.get(0));
        if (id.isEmpty()) return Destination.downloadCenter();
        if (lookup == null) return Destination.downloadCenter();
        String groupId;
        try {
            groupId = normalize(lookup.groupIdFor(id));
        } catch (RuntimeException error) {
            return Destination.downloadCenter();
        }
        if (!groupId.isEmpty()) return Destination.seriesEpisodes(groupId);
        return Destination.videoDetail(id);
    }

    static Destination resolve(@Nullable List<String> downloadIds,
                               @Nullable List<OfflineSeriesStore.Series> groups) {
        return resolve(downloadIds, id -> {
            if (groups == null) return null;
            for (OfflineSeriesStore.Series group : groups) {
                if (group == null) continue;
                for (OfflineSeriesStore.Episode episode : group.episodes()) {
                    if (id.equals(episode.id())) return group.id();
                }
            }
            return null;
        });
    }

    private static String normalize(@Nullable String value) {
        return value == null ? "" : value.trim();
    }
}
