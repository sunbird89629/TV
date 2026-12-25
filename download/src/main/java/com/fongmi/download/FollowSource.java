package com.fongmi.download;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Host half of the follow-series feature: fetch the latest episode list of a series from the
 * same subscription, site and line the follow was created on.
 *
 * <p>Installed by the mobile host alongside {@link SourceResolver} through
 * {@link OfflineWiring#install(SourceResolver)}. Implementations are called on a background
 * thread and must not touch player state.</p>
 */
public interface FollowSource {

    /** Snapshot of what a follow needs to find the same series line again. */
    record Query(String subscriptionFingerprint, String siteKey, String vodId, String lineKey,
                 boolean builtin) {

        public Query {
            subscriptionFingerprint = value(subscriptionFingerprint);
            siteKey = value(siteKey);
            vodId = value(vodId);
            lineKey = value(lineKey);
        }

        private static String value(@Nullable String value) {
            return value == null ? "" : value.trim();
        }
    }

    /** One episode returned by the source, in source list order. */
    record Episode(String id, String name) {

        public Episode {
            id = value(id);
            name = value(name);
        }

        private static String value(@Nullable String value) {
            return value == null ? "" : value.trim();
        }
    }

    /** Latest episode list of the queried series line. */
    record Snapshot(String subscriptionUrl, String title, String lineLabel, List<Episode> episodes,
                    @Nullable String artworkUrl) {

        public Snapshot(String subscriptionUrl, String title, String lineLabel, List<Episode> episodes) {
            this(subscriptionUrl, title, lineLabel, episodes, null);
        }

        public Snapshot {
            subscriptionUrl = subscriptionUrl == null ? "" : subscriptionUrl;
            title = title == null ? "" : title.trim();
            lineLabel = lineLabel == null ? "" : lineLabel.trim();
            List<Episode> copy = new ArrayList<>();
            if (episodes != null) {
                for (Episode episode : episodes) {
                    if (episode != null && !episode.id().isEmpty()) copy.add(episode);
                }
            }
            episodes = List.copyOf(copy);
        }
    }

    /** Closed failure raised by an implementation; never carries user text or raw URLs. */
    final class Failure extends Exception {

        private final OfflineFollowStore.Reason reason;

        public Failure(OfflineFollowStore.Reason reason) {
            super(reason.name());
            this.reason = reason;
        }

        public Failure(OfflineFollowStore.Reason reason, Throwable cause) {
            super(reason.name(), cause);
            this.reason = reason;
        }

        public OfflineFollowStore.Reason reason() {
            return reason;
        }
    }

    @Nullable
    Snapshot fetch(Query query) throws Exception;
}
