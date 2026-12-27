package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class OfflineFollowReminderStoreTest {

    private static OfflineFollowReminder item(String id, boolean home, boolean system) {
        return new OfflineFollowReminder(id, "follow", "Title", "第2集", "site", "vod",
                "line", "Line", "1080P", 2, true, false, "fingerprint", 55L, home, system);
    }

    @Test
    public void codecRoundTripsSafeFieldsAndFlags() {
        List<OfflineFollowReminder> source = List.of(item("ep-1", true, false),
                item("ep-2", false, true));

        String encoded = OfflineFollowReminderStore.encode(source);
        List<OfflineFollowReminder> decoded = OfflineFollowReminderStore.decode(encoded);

        assertEquals(source, decoded);
        assertTrue(encoded.contains("\"builtin\":true"));
        assertTrue(encoded.contains("\"qualityPosition\":2"));
        assertFalse(encoded.contains("subscriptionUrl"));
        assertFalse(encoded.contains("episodeUrl"));
    }

    @Test
    public void decoderRejectsMalformedBlankAndDuplicateEntries() {
        assertTrue(OfflineFollowReminderStore.decode(null).isEmpty());
        assertTrue(OfflineFollowReminderStore.decode("").isEmpty());
        assertTrue(OfflineFollowReminderStore.decode("not-json").isEmpty());
        assertTrue(OfflineFollowReminderStore.decode("{\"reminders\":\"nope\"}").isEmpty());

        List<OfflineFollowReminder> decoded = OfflineFollowReminderStore.decode(
                "{\"reminders\":["
                        + "{\"id\":\"\"},"
                        + "{\"id\":\"ep-1\",\"episodeName\":\"第2集\",\"homePending\":true},"
                        + "{\"id\":\"ep-1\",\"episodeName\":\"duplicate\",\"systemPending\":true},"
                        + "42]}");

        assertEquals(1, decoded.size());
        assertEquals("ep-1", decoded.get(0).id());
        assertTrue(decoded.get(0).homePending());
        assertFalse(decoded.get(0).systemPending());
    }

    @Test
    public void decodeMissingFlagsDefaultNotPending() {
        List<OfflineFollowReminder> decoded = OfflineFollowReminderStore.decode(
                "{\"reminders\":[{\"id\":\"ep-1\"}]}");

        assertEquals(1, decoded.size());
        assertFalse(decoded.get(0).homePending());
        assertFalse(decoded.get(0).systemPending());
        assertNull(OfflineFollowReminderRules.latest(List.of()));
    }
}
