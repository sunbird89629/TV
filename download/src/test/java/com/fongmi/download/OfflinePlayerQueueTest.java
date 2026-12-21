package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fongmi.download.OfflinePlayerQueue.Queue;
import com.fongmi.download.OfflinePlayerQueue.Status;

import org.junit.Test;

import java.util.List;
import java.util.Map;

public class OfflinePlayerQueueTest {

    private static OfflineSeriesStore.Episode episode(String id, String title) {
        return new OfflineSeriesStore.Episode(id, title, OfflineSeriesStore.State.QUEUED);
    }

    @Test
    public void singleVideoIsOneEntryQueue() {
        Queue queue = OfflinePlayerQueue.single("video-1", "  独立视频  ");

        assertFalse(queue.series);
        assertEquals(1, queue.total());
        assertEquals(1, queue.currentNumber());
        assertEquals("独立视频", queue.displayTitle());
        assertEquals("video-1", queue.current().id);
        assertTrue(queue.current().playable());
        assertEquals(-1, queue.previousPlayable());
        assertEquals(-1, queue.nextPlayable());
    }

    @Test
    public void seriesOrderingAndTitleDeduplication() {
        List<OfflineSeriesStore.Episode> ordered = OfflineEpisodeOrder.order("三体", List.of(
                episode("e2", "三体 · 第2集"),
                episode("e1", "第1集"),
                episode("e3", "三体 · 第3集"),
                episode("mid", "中章"),
                episode("extra", "番外")));

        assertEquals(List.of("e1", "e2", "e3", "mid", "extra"),
                ordered.stream().map(OfflineSeriesStore.Episode::id).toList());

        Map<String, Status> statuses = Map.of(
                "e1", Status.READY,
                "e2", Status.READY,
                "e3", Status.DOWNLOADING,
                "mid", Status.PAUSED,
                "extra", Status.READY);
        Queue queue = OfflinePlayerQueue.fromSeries("三体", "e2", ordered, statuses);

        assertNotNull(queue);
        assertEquals(5, queue.total());
        assertEquals(2, queue.currentNumber());
        assertEquals("三体 · 第2集", queue.displayTitle());
        assertEquals("第3集", queue.entries.get(2).title);
        assertEquals(0, queue.previousPlayable());
        assertEquals(4, queue.nextPlayable());
        assertFalse(queue.entries.get(2).playable());
        assertFalse(queue.entries.get(3).playable());
    }

    @Test
    public void selectMovesCurrentAndUpdatesBoundaries() {
        List<OfflineSeriesStore.Episode> ordered = List.of(
                episode("e1", "第1集"),
                episode("e2", "第2集"),
                episode("e3", "第3集"));
        Map<String, Status> statuses = Map.of(
                "e1", Status.READY,
                "e2", Status.READY,
                "e3", Status.READY);
        Queue queue = OfflinePlayerQueue.fromSeries("标题", "e1", ordered, statuses);
        assertNotNull(queue);
        assertEquals(-1, queue.previousPlayable());

        Queue last = queue.withCurrent(2);
        assertEquals(3, last.currentNumber());
        assertEquals("标题 · 第3集", last.displayTitle());
        assertEquals(1, last.previousPlayable());
        assertEquals(-1, last.nextPlayable());

        Queue first = queue.withCurrent(0);
        assertEquals(-1, first.previousPlayable());
        assertEquals(1, first.nextPlayable());
    }

    @Test
    public void fromSeriesReturnsNullWhenCurrentIsMissing() {
        List<OfflineSeriesStore.Episode> ordered = List.of(episode("e1", "第1集"));
        Map<String, Status> statuses = Map.of("e1", Status.READY);

        assertNull(OfflinePlayerQueue.fromSeries("标题", "unknown", ordered, statuses));
        assertNull(OfflinePlayerQueue.fromSeries("标题", "e1", List.of(), statuses));
    }

    @Test
    public void episodeNameStripsSeriesPrefixAndParsesNumbers() {
        OfflineSeriesStore.Episode prefixed = new OfflineSeriesStore.Episode(
                "e12", "三体 · 第12集", OfflineSeriesStore.State.QUEUED);
        OfflineSeriesStore.Episode numbered = new OfflineSeriesStore.Episode(
                "e7", "EP07", OfflineSeriesStore.State.QUEUED);

        assertEquals("第12集", OfflineEpisodeOrder.episodeName("三体", prefixed));
        assertEquals(12, OfflineEpisodeOrder.episodeNumber(OfflineEpisodeOrder.episodeName("三体", prefixed)));
        assertEquals(7, OfflineEpisodeOrder.episodeNumber(OfflineEpisodeOrder.episodeName("三体", numbered)));
    }

    @Test
    public void playableIndicesFollowQueueOrderAndSkipUnavailableEntries() {
        List<OfflineSeriesStore.Episode> ordered = List.of(
                episode("e1", "第1集"),
                episode("e2", "第2集"),
                episode("e3", "第3集"),
                episode("e4", "第4集"));
        Map<String, Status> statuses = Map.of(
                "e1", Status.READY,
                "e2", Status.DOWNLOADING,
                "e3", Status.PAUSED,
                "e4", Status.READY);
        Queue queue = OfflinePlayerQueue.fromSeries("标题", "e1", ordered, statuses);
        assertNotNull(queue);

        assertEquals(List.of(0, 3), OfflinePlayerQueue.playableIndices(queue));
        assertEquals(List.of(), OfflinePlayerQueue.playableIndices(null));

        Queue none = OfflinePlayerQueue.fromSeries("标题", "e1", ordered, Map.of(
                "e1", Status.FAILED,
                "e2", Status.PAUSED,
                "e3", Status.DOWNLOADING,
                "e4", Status.WAITING));
        assertNotNull(none);
        assertEquals(List.of(), OfflinePlayerQueue.playableIndices(none));
    }

    @Test
    public void entryDisplayTitleMatchesCurrentTitleAndHandlesSingle() {
        List<OfflineSeriesStore.Episode> ordered = List.of(
                episode("e1", "第1集"),
                episode("e2", "第2集"));
        Queue series = OfflinePlayerQueue.fromSeries("三体", "e2", ordered,
                Map.of("e1", Status.READY, "e2", Status.READY));
        assertNotNull(series);

        assertEquals("三体 · 第2集", OfflinePlayerQueue.entryDisplayTitle(series, 1));
        assertEquals(series.displayTitle(), OfflinePlayerQueue.entryDisplayTitle(series, series.currentIndex));
        assertEquals("", OfflinePlayerQueue.entryDisplayTitle(series, -1));
        assertEquals("", OfflinePlayerQueue.entryDisplayTitle(series, 2));

        Queue single = OfflinePlayerQueue.single("video-1", "独立视频");
        assertEquals("独立视频", OfflinePlayerQueue.entryDisplayTitle(single, 0));
        assertEquals("", OfflinePlayerQueue.entryDisplayTitle(null, 0));
    }

    @Test
    public void indexOfFindsEntryById() {
        Queue single = OfflinePlayerQueue.single("video-1", "独立视频");
        assertEquals(0, single.indexOf("video-1"));
        assertEquals(-1, single.indexOf("missing"));
        assertEquals(-1, single.indexOf(null));
    }
}
