package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import com.fongmi.download.DownloadNotificationNavigation.Destination;
import com.fongmi.download.DownloadNotificationNavigation.Kind;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class DownloadNotificationNavigationTest {

    private static OfflineSeriesStore.Series group(String id, String... episodeIds) {
        List<OfflineSeriesStore.Episode> episodes = new ArrayList<>();
        for (String episodeId : episodeIds) {
            episodes.add(new OfflineSeriesStore.Episode(
                    episodeId, episodeId, OfflineSeriesStore.State.QUEUED));
        }
        return new OfflineSeriesStore.Series(id, id, "line", "quality", episodes);
    }

    @Test
    public void oneTaskRoutesToItsMatchingSeriesGroup() {
        List<OfflineSeriesStore.Series> groups = List.of(
                group("group-a", "episode-a1", "episode-a2"),
                group("group-b", "episode-b1"));

        Destination destination = DownloadNotificationNavigation.resolve(
                List.of("episode-a2"), groups);

        assertEquals(Kind.SERIES_EPISODES, destination.kind());
        assertEquals("group-a", destination.id());
    }

    @Test
    public void oneStandaloneTaskRoutesToVideoDetail() {
        Destination destination = DownloadNotificationNavigation.resolve(
                List.of("video-1"), Collections.emptyList());

        assertEquals(Kind.VIDEO_DETAIL, destination.kind());
        assertEquals("video-1", destination.id());
    }

    @Test
    public void multipleTasksRouteToDownloadCenter() {
        Destination destination = DownloadNotificationNavigation.resolve(
                List.of("episode-a1", "episode-b1"),
                List.of(group("group-a", "episode-a1"), group("group-b", "episode-b1")));

        assertEquals(Kind.DOWNLOAD_CENTER, destination.kind());
        assertNull(destination.id());
    }

    @Test
    public void missingOrBlankTaskIdentityFallsBackToDownloadCenter() {
        assertEquals(Kind.DOWNLOAD_CENTER, DownloadNotificationNavigation.resolve(
                null, Collections.emptyList()).kind());
        assertEquals(Kind.DOWNLOAD_CENTER, DownloadNotificationNavigation.resolve(
                Collections.emptyList(), Collections.emptyList()).kind());
        assertEquals(Kind.DOWNLOAD_CENTER, DownloadNotificationNavigation.resolve(
                Arrays.asList(null, "  ", ""), Collections.emptyList()).kind());
        assertEquals(Kind.DOWNLOAD_CENTER, DownloadNotificationNavigation.resolve(
                Arrays.asList("episode-a1", " "),
                List.of(group("group-a", "episode-a1"))).kind());
    }

    @Test
    public void unresolvedLookupFallsBackToDownloadCenter() {
        DownloadNotificationNavigation.GroupLookup failing = id -> {
            throw new IllegalStateException("store unavailable");
        };

        Destination destination = DownloadNotificationNavigation.resolve(
                List.of("episode-a1"), failing);

        assertEquals(Kind.DOWNLOAD_CENTER, destination.kind());
        assertNull(destination.id());
        assertEquals(Kind.DOWNLOAD_CENTER, DownloadNotificationNavigation.resolve(
                List.of("episode-a1"), (DownloadNotificationNavigation.GroupLookup) null).kind());
    }

    @Test
    public void lookupReturnsNullForStandaloneButNonNullForSeries() {
        DownloadNotificationNavigation.GroupLookup lookup = id ->
                "episode-a1".equals(id) ? "group-a" : null;

        Destination series = DownloadNotificationNavigation.resolve(
                List.of("episode-a1"), lookup);
        Destination video = DownloadNotificationNavigation.resolve(
                List.of("video-1"), lookup);

        assertEquals(new Destination(Kind.SERIES_EPISODES, "group-a"), series);
        assertEquals(new Destination(Kind.VIDEO_DETAIL, "video-1"), video);
    }

    @Test
    public void trimsSingleTaskIdAndRejectsBlankSeriesIdentity() {
        Destination trimmed = DownloadNotificationNavigation.resolve(
                List.of("  video-1  "), Collections.emptyList());
        Destination blankGroup = DownloadNotificationNavigation.resolve(
                List.of("episode-a1"), id -> "   ");

        assertEquals(new Destination(Kind.VIDEO_DETAIL, "video-1"), trimmed);
        assertEquals(new Destination(Kind.VIDEO_DETAIL, "episode-a1"), blankGroup);
    }
}
