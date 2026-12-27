package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fongmi.download.OfflineFollowReminderRules.Route;
import com.fongmi.download.OfflineFollowReminderRules.SeriesGroup;

import org.junit.Test;

import java.util.List;

public class OfflineFollowReminderRulesTest {

    private static final String FP = "fp-1111";

    private static OfflineFollowReminder reminder(String id, String followId, String title,
                                                 String episode, boolean home, boolean system) {
        return new OfflineFollowReminder(id, followId, title, episode, "site", "vod",
                "line", "Line", "1080P", 0, false, false, FP, 100L, home, system);
    }

    @Test
    public void discoveryDedupesByEpisodeAndKeepsIndependentFlags() {
        OfflineFollowReminder first = reminder("ep-1", "follow-1", "三体", "第2集", true, true);
        OfflineFollowReminder second = reminder("ep-2", "follow-1", "三体", "第3集", true, true);
        OfflineFollowReminderRules.MergeResult initial =
                OfflineFollowReminderRules.mergeDiscovered(List.of(), List.of(first, second));
        assertEquals(2, initial.added().size());
        assertEquals(2, initial.all().size());

        // Home was shown, system notification was not.
        List<OfflineFollowReminder> afterHome = OfflineFollowReminderRules.markDelivered(
                initial.all(), List.of("ep-1"), true);
        assertEquals(2, OfflineFollowReminderRules.pendingSystem(afterHome).size());
        assertTrue(OfflineFollowReminderRules.pendingSystem(afterHome).get(0).systemPending());
        assertEquals(List.of("ep-2"), OfflineFollowReminderRules.pendingHome(afterHome).stream()
                .map(OfflineFollowReminder::id).toList());

        // Re-discovering ep-1 must not reset the already delivered home flag.
        OfflineFollowReminderRules.MergeResult again = OfflineFollowReminderRules.mergeDiscovered(
                afterHome, List.of(first, first));
        assertTrue(again.added().isEmpty());
        assertEquals(2, again.all().size());
        OfflineFollowReminder ep1 = again.all().stream()
                .filter(item -> item.id().equals("ep-1")).findFirst().orElseThrow();
        assertFalse(ep1.homePending());
        assertTrue(ep1.systemPending());
    }

    @Test
    public void systemDeliveryDoesNotReplaceHomePromptAndViceVersa() {
        List<OfflineFollowReminder> initial = List.of(
                reminder("ep-1", "follow-1", "A", "第2集", true, true));
        List<OfflineFollowReminder> afterSystem =
                OfflineFollowReminderRules.markDelivered(initial, List.of("ep-1"), false);
        assertFalse(afterSystem.get(0).systemPending());
        assertTrue(afterSystem.get(0).homePending());
        assertTrue(OfflineFollowReminderRules.pendingSystem(afterSystem).isEmpty());
        assertEquals(1, OfflineFollowReminderRules.pendingHome(afterSystem).size());

        List<OfflineFollowReminder> afterHome =
                OfflineFollowReminderRules.markDelivered(initial, List.of("ep-1"), true);
        assertFalse(afterHome.get(0).homePending());
        assertTrue(afterHome.get(0).systemPending());
    }

    @Test
    public void groupingPicksLatestEpisodePerSeries() {
        List<OfflineFollowReminder> pending = List.of(
                reminder("a-2", "follow-a", "A", "第2集", true, true),
                reminder("a-10", "follow-a", "A", "第10集", true, true),
                reminder("b-1", "follow-b", "B", "EP01", true, true));

        List<SeriesGroup> groups = OfflineFollowReminderRules.groupBySeries(pending);

        assertEquals(2, groups.size());
        assertEquals("A", groups.get(0).title());
        assertEquals(2, groups.get(0).count());
        assertEquals("a-10", groups.get(0).latest().id());
        assertEquals("b-1", groups.get(1).latest().id());
        assertNull(OfflineFollowReminderRules.latest(List.of()));
    }

    @Test
    public void routePrefersCompletedOfflineThenOnlineOnlyForMatchingSource() {
        OfflineFollowReminder item = reminder("ep-hash", "follow-1", "A", "第2集", false, false);

        assertEquals(Route.OFFLINE, OfflineFollowReminderRules.route(
                item, "ep-hash", false, "different"));
        assertEquals(Route.OFFLINE, OfflineFollowReminderRules.route(
                item, "ep-hash", true, FP));
        assertEquals(Route.ONLINE, OfflineFollowReminderRules.route(
                item, null, true, FP));
        assertEquals(Route.ONLINE, OfflineFollowReminderRules.route(
                item, "other-id", true, FP));
        assertEquals(Route.UNAVAILABLE, OfflineFollowReminderRules.route(
                item, "other-id", true, "changed"));
        assertEquals(Route.UNAVAILABLE, OfflineFollowReminderRules.route(
                item, null, false, FP));
        assertEquals(Route.UNAVAILABLE, OfflineFollowReminderRules.route(
                null, "ep-hash", true, FP));
    }

    @Test
    public void tombstonedDownloadNeverRoutesOffline() {
        OfflineFollowReminder item = reminder("ep-hash", "follow-1", "A", "第2集", false, false);

        assertEquals(Route.ONLINE, OfflineFollowReminderRules.route(
                item, "ep-hash", true, true, FP));
        assertEquals(Route.UNAVAILABLE, OfflineFollowReminderRules.route(
                item, "ep-hash", true, false, FP));
        assertEquals(Route.UNAVAILABLE, OfflineFollowReminderRules.route(
                item, "ep-hash", true, true, "changed"));
        // Without a tombstone the same completed record keeps the offline preference.
        assertEquals(Route.OFFLINE, OfflineFollowReminderRules.route(
                item, "ep-hash", false, false, "changed"));
    }

    @Test
    public void foregroundDiscoveryKeepsOnlyTheInAppPrompt() {
        DownloadTarget target = DownloadTarget.create("site", "https://sub.example/?token=secret",
                "vod-1", "三体", "line-1", "Line", "ep-1", "第2集", "1080P", 0);
        assertNotNull(target);
        OfflineFollowStore.Follow follow = new OfflineFollowStore.Follow("follow-1", "三体",
                "site", "vod-1", "line-1", "Line", "1080P", 0, false, false,
                OfflineFollowStore.fingerprint("https://sub.example/?token=secret"), 1L, 1L, 1L,
                null, List.of(new OfflineFollowStore.KnownEpisode("old", "第1集")), "第1集",
                List.of());

        OfflineFollowReminder foreground = OfflineFollowReminder.discovered(
                follow, target, "第2集", 1L, false);
        OfflineFollowReminder background = OfflineFollowReminder.discovered(
                follow, target, "第2集", 2L, true);

        assertNotNull(foreground);
        assertNotNull(background);
        assertTrue(foreground.homePending());
        assertFalse(foreground.systemPending());
        assertTrue(background.homePending());
        assertTrue(background.systemPending());

        // The in-app discovery still dedupes against later background discovery of the same id,
        // and the existing entry keeps its in-app-only flags.
        OfflineFollowReminderRules.MergeResult merged = OfflineFollowReminderRules.mergeDiscovered(
                List.of(foreground), List.of(background));
        assertTrue(merged.added().isEmpty());
        assertEquals(1, merged.all().size());
        assertTrue(merged.all().get(0).homePending());
        assertFalse(merged.all().get(0).systemPending());
    }

    @Test
    public void incompleteKeysFailClosedInsteadOfOpeningWrongEpisode() {
        OfflineFollowReminder broken = new OfflineFollowReminder("id", "follow", "A", "第2集",
                "", "", "", "", "", 0, false, false, FP, 1L, false, false);

        assertFalse(broken.routableOnline());
        assertEquals(Route.UNAVAILABLE, OfflineFollowReminderRules.route(
                broken, null, true, FP));
    }

    @Test
    public void notificationIdentityIsStableAndUniquePerEpisode() {
        int first = OfflineFollowReminderRules.notificationId("ep-1");
        int again = OfflineFollowReminderRules.notificationId("ep-1");
        int second = OfflineFollowReminderRules.notificationId("ep-2");
        int requestFirst = OfflineFollowReminderRules.pendingIntentRequestCode("ep-1");
        int requestSecond = OfflineFollowReminderRules.pendingIntentRequestCode("ep-2");

        assertTrue(first != 0);
        assertEquals(first, again);
        assertNotEquals(first, second);
        assertNotEquals(requestFirst, requestSecond);
        assertNotEquals(first, requestFirst);
        assertEquals(0, OfflineFollowReminderRules.notificationId(null));
        assertEquals(0, OfflineFollowReminderRules.notificationId("  "));
        assertEquals(0, OfflineFollowReminderRules.pendingIntentRequestCode(""));
    }

    @Test
    public void discoveredReminderDoesNotCarryEpisodeLinkOrToken() {
        DownloadTarget target = DownloadTarget.create("site", "https://sub.example/?token=secret",
                "vod-1", "三体", "line-1", "Line", "https://cdn.example/ep1.m3u8?token=secret",
                "第2集", "1080P", 0);
        assertNotNull(target);
        OfflineFollowStore.Follow follow = new OfflineFollowStore.Follow("follow-1", "三体",
                "site", "vod-1", "line-1", "Line", "1080P", 0, false, false,
                OfflineFollowStore.fingerprint("https://sub.example/?token=secret"), 1L, 1L, 1L,
                null, List.of(new OfflineFollowStore.KnownEpisode("old", "第1集")), "第1集",
                List.of());

        OfflineFollowReminder discovered = OfflineFollowReminder.discovered(
                follow, target, "第2集", 123L);

        assertNotNull(discovered);
        assertEquals(target.getId(), discovered.id());
        assertTrue(follow.subscriptionFingerprint().length() > 0);
        assertFalse(discovered.siteKey().contains("http"));
        String encoded = OfflineFollowReminderStore.encode(List.of(discovered));
        assertFalse(encoded.contains("https://"));
        assertFalse(encoded.contains("token"));
        assertFalse(encoded.contains("secret"));
        assertFalse(encoded.contains("ep1.m3u8"));
        assertTrue(encoded.contains(target.getId()));
    }
}
