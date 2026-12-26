package com.fongmi.download;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fongmi.download.OfflineSelectionRules.Bucket;
import com.fongmi.download.OfflineSelectionRules.RecordState;
import com.fongmi.download.OfflineSelectionRules.SourceKey;
import com.fongmi.download.OfflineSelectionRules.StoreState;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class OfflineSelectionRulesTest {

    @Test
    public void rangeIncludesBothEndpointsAndSingleEndpoint() {
        assertArrayEquals(new int[]{2, 3, 4}, OfflineSelectionRules.range(5, 2, 4));
        assertArrayEquals(new int[]{3}, OfflineSelectionRules.range(5, 3, 3));
    }

    @Test
    public void rangeRejectsInvalidBoundsAndReversedEndpoints() {
        assertEquals(0, OfflineSelectionRules.range(5, 3, 2).length);
        assertEquals(0, OfflineSelectionRules.range(5, -1, 2).length);
        assertEquals(0, OfflineSelectionRules.range(5, 2, 5).length);
        assertEquals(0, OfflineSelectionRules.range(0, 0, 0).length);
        assertTrue(OfflineSelectionRules.endBeforeStart(4, 2));
        assertFalse(OfflineSelectionRules.endBeforeStart(2, 4));
        assertFalse(OfflineSelectionRules.endBeforeStart(3, 3));
    }

    @Test
    public void initialRangeEndCoversCurrentThroughLastListedEntry() {
        int end = OfflineSelectionRules.initialRangeEnd(24);
        assertEquals(23, end);
        assertArrayEquals(new int[]{22, 23}, OfflineSelectionRules.range(24, 22, end));
        assertEquals(23, OfflineSelectionRules.initialRangeEnd(24));
        assertArrayEquals(new int[]{23}, OfflineSelectionRules.range(24, 23, end));
    }

    @Test
    public void initialRangeEndIsSafeForSingletonAndEmptyLists() {
        int singletonEnd = OfflineSelectionRules.initialRangeEnd(1);
        assertEquals(0, singletonEnd);
        assertArrayEquals(new int[]{0}, OfflineSelectionRules.range(1, 0, singletonEnd));
        assertEquals(0, OfflineSelectionRules.initialRangeEnd(1));
        assertEquals(-1, OfflineSelectionRules.initialRangeEnd(0));
    }

    @Test
    public void labelsAddListNumberOnlyForDuplicateNames() {
        String[] labels = OfflineSelectionRules.labels(
                Arrays.asList("第01集", "特别篇", "特别篇", "第02集"));
        assertEquals("第01集", labels[0]);
        assertEquals("2 · 特别篇", labels[1]);
        assertEquals("3 · 特别篇", labels[2]);
        assertEquals("第02集", labels[3]);
    }

    @Test
    public void classifyNewAndRemovedArePrepared() {
        assertEquals(Bucket.NEW, OfflineSelectionRules.classify(
                RecordState.NONE, StoreState.NONE, false, false, false));
        assertEquals(Bucket.NEW, OfflineSelectionRules.classify(
                RecordState.NONE, StoreState.PENDING, false, false, false));
        assertEquals(Bucket.REMOVED, OfflineSelectionRules.classify(
                RecordState.USABLE, StoreState.QUEUED, true, false, false));
        assertTrue(OfflineSelectionRules.shouldPrepare(Bucket.NEW));
        assertTrue(OfflineSelectionRules.shouldPrepare(Bucket.REMOVED));
        assertFalse(OfflineSelectionRules.shouldPrepare(Bucket.EXISTING));
    }

    @Test
    public void classifyExistingTasksAreReusedNotPrepared() {
        assertEquals(Bucket.EXISTING, OfflineSelectionRules.classify(
                RecordState.USABLE, StoreState.NONE, false, false, false));
        assertEquals(Bucket.EXISTING, OfflineSelectionRules.classify(
                RecordState.BUSY, StoreState.PENDING, false, false, false));
        assertEquals(Bucket.EXISTING, OfflineSelectionRules.classify(
                RecordState.REMOVING, StoreState.NONE, false, false, false));
        assertEquals(Bucket.EXISTING, OfflineSelectionRules.classify(
                RecordState.NONE, StoreState.QUEUED, false, false, false));
        assertEquals(Bucket.EXISTING, OfflineSelectionRules.classify(
                RecordState.NONE, StoreState.PENDING, false, true, false));
        assertEquals(Bucket.EXISTING, OfflineSelectionRules.classify(
                RecordState.NONE, StoreState.PENDING, false, false, true));
        assertFalse(OfflineSelectionRules.shouldPrepare(Bucket.EXISTING));
    }

    @Test
    public void classifyFailedAndSkippedStayInDownloadList() {
        assertEquals(Bucket.FAILED, OfflineSelectionRules.classify(
                RecordState.FAILED, StoreState.NONE, false, false, false));
        assertEquals(Bucket.FAILED, OfflineSelectionRules.classify(
                RecordState.NONE, StoreState.FAILED, false, false, false));
        assertEquals(Bucket.SKIPPED, OfflineSelectionRules.classify(
                RecordState.NONE, StoreState.SKIPPED, false, false, false));
        assertFalse(OfflineSelectionRules.shouldPrepare(Bucket.FAILED));
        assertFalse(OfflineSelectionRules.shouldPrepare(Bucket.SKIPPED));
    }

    @Test
    public void dedupeIdsKeepsFirstOrderAndDropsBlanks() {
        List<String> result = OfflineSelectionRules.dedupeIds(
                Arrays.asList("b", " a ", "", "b", null, "a", "c"));
        assertEquals(Arrays.asList("b", "a", "c"), result);
    }

    @Test
    public void sameSourceComparesIdentityFields() {
        SourceKey first = new SourceKey("sub", "site", "line", 2, false, true);
        SourceKey same = new SourceKey("sub", "site", "line", 2, false, true);
        SourceKey other = new SourceKey("sub", "site", "line", 3, false, true);
        assertTrue(OfflineSelectionRules.sameSource(first, same));
        assertFalse(OfflineSelectionRules.sameSource(first, other));
        assertFalse(OfflineSelectionRules.sameSource(first, null));
    }
}
