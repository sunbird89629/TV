package com.fongmi.download;

import androidx.annotation.Nullable;
import androidx.media3.exoplayer.offline.Download;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Ordered playback queue for one offline download. A series download becomes a queue of its
 * episodes; a standalone download becomes a single-entry queue.
 */
final class OfflinePlayerQueue {

    enum Status {
        READY, DOWNLOADING, PAUSED, FAILED, WAITING
    }

    static final class Entry {
        final String id;
        final String title;
        final Status status;

        Entry(String id, String title, Status status) {
            this.id = id == null ? "" : id;
            this.title = title == null ? "" : title;
            this.status = status == null ? Status.WAITING : status;
        }

        boolean playable() {
            return status == Status.READY;
        }
    }

    static final class Queue {
        final boolean series;
        final String seriesTitle;
        final List<Entry> entries;
        final int currentIndex;

        Queue(boolean series, @Nullable String seriesTitle, List<Entry> entries, int currentIndex) {
            this.series = series;
            this.seriesTitle = seriesTitle == null ? "" : seriesTitle;
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            this.currentIndex = currentIndex;
        }

        int total() {
            return entries.size();
        }

        int currentNumber() {
            return currentIndex + 1;
        }

        Entry current() {
            return entries.get(currentIndex);
        }

        String displayTitle() {
            Entry entry = current();
            if (!series || seriesTitle.isEmpty() || entry.title.isEmpty()) return entry.title;
            return seriesTitle + " · " + entry.title;
        }

        /** Returns a copy of this queue with another entry selected. */
        Queue withCurrent(int index) {
            if (index < 0 || index >= entries.size()) return this;
            return new Queue(series, seriesTitle, entries, index);
        }

        int previousPlayable() {
            for (int i = currentIndex - 1; i >= 0; i--) {
                if (entries.get(i).playable()) return i;
            }
            return -1;
        }

        int nextPlayable() {
            for (int i = currentIndex + 1; i < entries.size(); i++) {
                if (entries.get(i).playable()) return i;
            }
            return -1;
        }

        int indexOf(@Nullable String id) {
            if (id == null) return -1;
            for (int i = 0; i < entries.size(); i++) {
                if (id.equals(entries.get(i).id)) return i;
            }
            return -1;
        }
    }

    private OfflinePlayerQueue() {
    }

    /**
     * Builds the playback queue for an already completed record. Series downloads become an
     * ordered queue of their non-removed episodes; a standalone download becomes a single entry.
     * Main thread only because {@link OfflineDownloads#download(String)} is main-thread bound.
     */
    @Nullable
    static Queue load(OfflineDownloads downloads, @Nullable OfflineSeriesStore seriesStore, @Nullable Download currentRecord) {
        if (currentRecord == null || currentRecord.request == null) return null;
        String id = currentRecord.request.id;
        if (seriesStore != null) {
            List<OfflineSeriesStore.Series> groups;
            try {
                groups = seriesStore.list();
            } catch (RuntimeException error) {
                groups = Collections.emptyList();
            }
            for (OfflineSeriesStore.Series group : groups) {
                boolean contains = false;
                for (OfflineSeriesStore.Episode episode : group.episodes()) {
                    if (id.equals(episode.id())) {
                        contains = true;
                        break;
                    }
                }
                if (!contains) continue;
                List<OfflineSeriesStore.Episode> visible = new ArrayList<>();
                for (OfflineSeriesStore.Episode episode : group.episodes()) {
                    if (!isEpisodeRemoved(downloads, seriesStore, group, episode)) visible.add(episode);
                }
                List<OfflineSeriesStore.Episode> ordered = OfflineEpisodeOrder.order(group.title(), visible);
                Map<String, Status> statuses = new HashMap<>();
                for (OfflineSeriesStore.Episode episode : ordered) {
                    statuses.put(episode.id(), statusOf(safeDownload(downloads, episode.id()), episode));
                }
                statuses.put(id, Status.READY);
                Queue built = fromSeries(group.title(), id, ordered, statuses);
                if (built != null) return built;
            }
        }
        String title = downloads == null ? "" : downloads.title(currentRecord.request);
        return single(id, title);
    }

    private static boolean isEpisodeRemoved(@Nullable OfflineDownloads downloads,
                                            @Nullable OfflineSeriesStore seriesStore,
                                            OfflineSeriesStore.Series group,
                                            OfflineSeriesStore.Episode episode) {
        if (downloads != null) return downloads.isRemoved(episode.id());
        return seriesStore != null && seriesStore.isRemoved(group.id(), episode.id());
    }

    @Nullable
    private static Download safeDownload(@Nullable OfflineDownloads downloads, @Nullable String id) {
        if (downloads == null) return null;
        try {
            return downloads.download(id);
        } catch (RuntimeException error) {
            return null;
        }
    }

    /** Entry indices of the playable items, in playback order. */
    static List<Integer> playableIndices(@Nullable Queue queue) {
        if (queue == null) return Collections.emptyList();
        List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < queue.entries.size(); i++) {
            if (queue.entries.get(i).playable()) indices.add(i);
        }
        return indices;
    }

    /** Display title of one queue entry, matching {@link Queue#displayTitle()} for the current entry. */
    static String entryDisplayTitle(@Nullable Queue queue, int index) {
        if (queue == null || index < 0 || index >= queue.entries.size()) return "";
        Entry entry = queue.entries.get(index);
        if (!queue.series || queue.seriesTitle.isEmpty() || entry.title.isEmpty()) return entry.title;
        return queue.seriesTitle + " · " + entry.title;
    }

    static Status statusOf(@Nullable Download record, @Nullable OfflineSeriesStore.Episode episode) {
        if (record != null) {
            return switch (record.state) {
                case Download.STATE_COMPLETED -> Status.READY;
                case Download.STATE_STOPPED -> Status.PAUSED;
                case Download.STATE_FAILED -> Status.FAILED;
                case Download.STATE_DOWNLOADING, Download.STATE_QUEUED,
                        Download.STATE_RESTARTING, Download.STATE_REMOVING -> Status.DOWNLOADING;
                default -> Status.WAITING;
            };
        }
        if (episode != null && episode.state() == OfflineSeriesStore.State.FAILED) return Status.FAILED;
        return Status.WAITING;
    }

    /**
     * Builds a queue from an already ordered series episode list. Returns null when the current id
     * is not part of the ordered list.
     */
    @Nullable
    static Queue fromSeries(String seriesTitle, String currentId, List<OfflineSeriesStore.Episode> ordered,
                            Map<String, Status> statuses) {
        if (ordered == null || ordered.isEmpty() || currentId == null) return null;
        String title = normalize(seriesTitle);
        List<Entry> entries = new ArrayList<>(ordered.size());
        int currentIndex = -1;
        for (int i = 0; i < ordered.size(); i++) {
            OfflineSeriesStore.Episode episode = ordered.get(i);
            String name = OfflineEpisodeOrder.episodeName(title, episode);
            Status status = statuses != null && statuses.containsKey(episode.id())
                    ? statuses.get(episode.id()) : statusOf(null, episode);
            entries.add(new Entry(episode.id(), name, status));
            if (currentId.equals(episode.id())) currentIndex = i;
        }
        if (currentIndex < 0) return null;
        return new Queue(true, title, entries, currentIndex);
    }

    static Queue single(String id, String title) {
        Entry entry = new Entry(id, normalize(title), Status.READY);
        return new Queue(false, "", List.of(entry), 0);
    }

    private static String normalize(@Nullable String value) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed;
    }
}
