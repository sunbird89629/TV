package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fongmi.download.OfflineFollowRules.AddedState;
import com.fongmi.download.OfflineFollowRules.DownloadState;
import com.fongmi.download.OfflineFollowRules.Episode;
import com.fongmi.download.OfflineFollowRules.Kind;
import com.fongmi.download.OfflineFollowRules.Status;

import org.junit.Test;

import java.util.List;

public class OfflineFollowRulesTest {

    private static OfflineFollowStore.Follow follow(int frequencyHours, boolean autoCheck,
                                                    OfflineFollowStore.Reason error, long lastCheckAt,
                                                    List<OfflineFollowStore.AddedEpisode> added) {
        return new OfflineFollowStore.Follow("group-1", "三体", "site", "vod-1", "line-1",
                "dbm3u8", "1080P", 0, false, false, "fp", frequencyHours, autoCheck, 1_000L,
                lastCheckAt, lastCheckAt, error, List.of(new OfflineFollowStore.KnownEpisode("e1", "第1集")),
                "第2集", added);
    }

    @Test
    public void newEpisodesDetectNewKeysAndNamesOnly() {
        List<Episode> known = List.of(
                new Episode("e1", "第1集"),
                new Episode("e2", "第2集"));
        List<Episode> fetched = List.of(
                new Episode("e1", "第1集"),
                new Episode("e2", "第2集"),
                new Episode("e3", "第3集"),
                new Episode("e4", "第4集"));

        List<Episode> fresh = OfflineFollowRules.newEpisodes(fetched, known);
        assertEquals(List.of(new Episode("e3", "第3集"), new Episode("e4", "第4集")), fresh);
    }

    @Test
    public void renamedKeyOrReusedNameIsNotNew() {
        List<Episode> known = List.of(
                new Episode("e1", "第1集"),
                new Episode("e2", "第2集"));
        List<Episode> fetched = List.of(
                new Episode("e1-signed", "第1集"),
                new Episode("e2", "第2集 高清"),
                new Episode("e2-new", "第 2 集"));

        assertTrue(OfflineFollowRules.newEpisodes(fetched, known).isEmpty());
    }

    @Test
    public void newEpisodesKeepFetchedOrderAndIgnoreBlanks() {
        List<Episode> known = List.of(new Episode("e1", "第1集"));
        List<Episode> fetched = List.of(
                new Episode("e3", "第3集"),
                new Episode("e1", "第1集"),
                new Episode("", "空"),
                new Episode("e2", "第2集"),
                new Episode("e3", "第3集 重复"));

        List<Episode> fresh = OfflineFollowRules.newEpisodes(fetched, known);
        assertEquals(List.of(new Episode("e3", "第3集"), new Episode("e2", "第2集")), fresh);
        assertTrue(OfflineFollowRules.newEpisodes(List.of(), known).isEmpty());
    }

    @Test
    public void latestEpisodeUsesHighestNumberOrLastItem() {
        assertEquals("第10集", OfflineFollowRules.latestName(List.of(
                new Episode("a", "第1集"),
                new Episode("b", "第10集"),
                new Episode("c", "第2集"),
                new Episode("d", "中章"))));
        assertEquals("EP12", OfflineFollowRules.latestName(List.of(
                new Episode("a", "EP08"),
                new Episode("b", "EP12"),
                new Episode("c", "番外"))));
        assertEquals("中章", OfflineFollowRules.latestName(List.of(
                new Episode("a", "序章"),
                new Episode("b", "中章"))));
        assertEquals("e9", OfflineFollowRules.latestName(List.of(new Episode("e9", ""))));
        assertEquals("", OfflineFollowRules.latestName(List.of()));
        assertEquals(3, OfflineFollowRules.nextEpisodeNumber("第2集"));
        assertEquals(-1, OfflineFollowRules.nextEpisodeNumber("番外"));
    }

    @Test
    public void dueCalculationFollowsFrequencyAndAutoSwitch() {
        long hour = 3_600_000L;
        long now = 100 * hour;
        OfflineFollowStore.Follow fresh = follow(6, true, null, now, List.of());
        assertFalse(OfflineFollowRules.isDue(fresh, now + 5 * hour));
        assertTrue(OfflineFollowRules.isDue(fresh, now + 6 * hour));

        OfflineFollowStore.Follow twelve = fresh.withFrequency(12);
        assertFalse(OfflineFollowRules.isDue(twelve, now + 6 * hour));
        assertTrue(OfflineFollowRules.isDue(twelve, now + 12 * hour));

        OfflineFollowStore.Follow paused = fresh.withAutoCheck(false);
        assertFalse(OfflineFollowRules.isDue(paused, now + 24 * hour));

        assertEquals(6, OfflineFollowRules.normalizeFrequency(7));
        assertEquals(24, OfflineFollowRules.normalizeFrequency(24));
        assertEquals(now + 6 * hour, OfflineFollowRules.nextCheckAt(fresh));
    }

    @Test
    public void statusCoversPausedFailedDownloadingAndLatest() {
        long now = 10_000L;
        List<OfflineFollowStore.AddedEpisode> added = List.of(
                new OfflineFollowStore.AddedEpisode("t1", "第3集"));

        Status paused = OfflineFollowRules.status(
                follow(6, false, null, now, added), List.of());
        assertEquals(Kind.PAUSED, paused.kind());
        assertEquals("第2集", paused.episodeName());

        Status failed = OfflineFollowRules.status(
                follow(6, true, OfflineFollowStore.Reason.NETWORK, now, added), List.of());
        assertEquals(Kind.FAILED, failed.kind());

        Status downloading = OfflineFollowRules.status(
                follow(6, true, null, now, added),
                List.of(new AddedState("t1", "第3集", DownloadState.ACTIVE, 42.4f)));
        assertEquals(Kind.DOWNLOADING, downloading.kind());
        assertEquals("第3集", downloading.episodeName());
        assertEquals(42, downloading.percent());
        assertTrue(downloading.newTag());

        Status pending = OfflineFollowRules.status(
                follow(6, true, null, now, added),
                List.of(new AddedState("t1", "第3集", DownloadState.PENDING, 0f)));
        assertEquals(Kind.DOWNLOADING, pending.kind());
        assertEquals(0, pending.percent());

        Status completed = OfflineFollowRules.status(
                follow(6, true, null, now, added),
                List.of(new AddedState("t1", "第3集", DownloadState.COMPLETED, 100f)));
        assertEquals(Kind.UP_TO_DATE, completed.kind());
        assertEquals("第3集", completed.lastAddedName());
        assertFalse(completed.newTag());

        Status plain = OfflineFollowRules.status(
                follow(6, true, null, now, List.of()), List.of());
        assertEquals(Kind.UP_TO_DATE, plain.kind());
        assertEquals("第2集", plain.episodeName());
        assertEquals(null, plain.lastAddedName());

        Status downloadFailed = OfflineFollowRules.status(
                follow(6, true, null, now, added),
                List.of(new AddedState("t1", "第3集", DownloadState.FAILED, 0f)));
        assertEquals(Kind.DOWNLOAD_FAILED, downloadFailed.kind());
        assertEquals("第3集", downloadFailed.episodeName());
    }
}
