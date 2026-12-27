package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OfflinePauseRulesTest {

    private static final int SINGLE = 1;
    private static final int SERIES = 2;
    private static final int NONE = 0;

    @Test
    public void wholeGroupPauseCoversSiblingsButNotReleasedEpisode() {
        assertTrue(OfflinePauseRules.groupCovers(true, false));
        assertFalse(OfflinePauseRules.groupCovers(true, true));
        assertFalse(OfflinePauseRules.groupCovers(false, false));
        assertFalse(OfflinePauseRules.groupCovers(false, true));
    }

    @Test
    public void singlePauseUnderGroupPauseOnlyActsOnReleasedEpisode() {
        assertTrue(OfflinePauseRules.allowsSinglePause(false, false));
        assertTrue(OfflinePauseRules.allowsSinglePause(true, true));
        assertFalse(OfflinePauseRules.allowsSinglePause(true, false));
    }

    @Test
    public void legacyDirectResumeCannotBypassWholeGroupPause() {
        assertTrue(OfflinePauseRules.allowsDirectResume(false));
        assertFalse(OfflinePauseRules.allowsDirectResume(true));
    }

    @Test
    public void releasedGroupEpisodeStartsWhileSiblingsKeepSeriesStopReason() {
        assertEquals(NONE, OfflinePauseRules.stopReason(
                false, true, true, SINGLE, SERIES, NONE));
        assertEquals(SERIES, OfflinePauseRules.stopReason(
                false, true, false, SINGLE, SERIES, NONE));
    }

    @Test
    public void individualPauseWinsOverGroupPauseUntilExplicitlyResumed() {
        assertEquals(SINGLE, OfflinePauseRules.stopReason(
                true, true, false, SINGLE, SERIES, NONE));
        assertEquals(SINGLE, OfflinePauseRules.stopReason(
                true, true, true, SINGLE, SERIES, NONE));
        assertEquals(NONE, OfflinePauseRules.stopReason(
                false, false, false, SINGLE, SERIES, NONE));
    }
}
