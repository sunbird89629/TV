package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fongmi.download.DownloadCenterLabels.Hint;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class DownloadCenterLabelsTest {

    @Test
    public void uniqueTitlesHaveNoAuxiliaryHint() {
        Hint[] hints = DownloadCenterLabels.hints(
                Arrays.asList("广州风云", "灵笼"),
                Arrays.asList("线路一 · 1080P", "线路二 · 720P"));

        assertNull(hints[0]);
        assertNull(hints[1]);
    }

    @Test
    public void duplicateTitlesUseDistinctRealMetadata() {
        Hint[] hints = DownloadCenterLabels.hints(
                Arrays.asList("广州风云", "广州风云", "灵笼"),
                Arrays.asList("线路一 · 1080P", "线路二 · 720P", ""));

        assertFalse(hints[0].isFallback());
        assertEquals("线路一 · 1080P", hints[0].metadata());
        assertFalse(hints[1].isFallback());
        assertEquals("线路二 · 720P", hints[1].metadata());
        assertNull(hints[2]);
    }

    @Test
    public void duplicateRowsFallBackToOrdinalsWhenMetadataIsMissingOrShared() {
        Hint[] hints = DownloadCenterLabels.hints(
                Arrays.asList("广州风云", "广州风云", "广州风云"),
                Arrays.asList("", "  ", "线路一 · 1080P"));

        assertTrue(hints[0].isFallback());
        assertEquals(1, hints[0].ordinal());
        assertTrue(hints[1].isFallback());
        assertEquals(2, hints[1].ordinal());
        assertFalse(hints[2].isFallback());
        assertEquals("线路一 · 1080P", hints[2].metadata());

        Hint[] shared = DownloadCenterLabels.hints(
                Arrays.asList("广州风云", "广州风云"),
                Arrays.asList("线路一 · 1080P", " 线路一 · 1080P "));
        assertTrue(shared[0].isFallback());
        assertEquals(1, shared[0].ordinal());
        assertTrue(shared[1].isFallback());
        assertEquals(2, shared[1].ordinal());
    }

    @Test
    public void duplicateRowsWithOneMetadataHintUseFallbackForTheOther() {
        Hint[] hints = DownloadCenterLabels.hints(
                Arrays.asList("广州风云", "广州风云"),
                Arrays.asList("", "线路一 · 1080P"));

        assertTrue(hints[0].isFallback());
        assertEquals(1, hints[0].ordinal());
        assertFalse(hints[1].isFallback());
        assertEquals("线路一 · 1080P", hints[1].metadata());
    }

    @Test
    public void handlesEmptyAndNullInputs() {
        Hint[] empty = DownloadCenterLabels.hints(Collections.emptyList(), Collections.emptyList());
        assertEquals(0, empty.length);
        Hint[] missingDetails = DownloadCenterLabels.hints(
                Arrays.asList("广州风云", "广州风云"), null);
        assertTrue(missingDetails[0].isFallback());
        assertEquals(1, missingDetails[0].ordinal());
        assertTrue(missingDetails[1].isFallback());
        assertEquals(2, missingDetails[1].ordinal());
        Hint[] mismatched = DownloadCenterLabels.hints(
                Arrays.asList("广州风云", "广州风云"), List.of("线路一"));
        assertFalse(mismatched[0].isFallback());
        assertTrue(mismatched[1].isFallback());
        assertEquals(2, mismatched[1].ordinal());
    }
}
