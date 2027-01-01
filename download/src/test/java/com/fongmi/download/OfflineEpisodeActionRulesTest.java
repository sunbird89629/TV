package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fongmi.download.OfflineEpisodeActionRules.Action;
import com.fongmi.download.OfflineEpisodeActionRules.EpisodeState;
import com.fongmi.download.OfflineEpisodeActionRules.State;

import org.junit.Test;

public class OfflineEpisodeActionRulesTest {

    @Test
    public void individuallyPausedEpisodeAllowsResumeAndRestart() {
        assertTrue(OfflineEpisodeActionRules.allowsPausedActions(
                true, false, false, false));
    }

    @Test
    public void groupPausedEpisodeStillAllowsSingleResumeAndRestart() {
        assertTrue(OfflineEpisodeActionRules.allowsPausedActions(
                true, true, false, false));
    }

    @Test
    public void removedBusyOrNonPausedEpisodeDoesNotAllowPausedActions() {
        assertFalse(OfflineEpisodeActionRules.allowsPausedActions(
                true, true, true, false));
        assertFalse(OfflineEpisodeActionRules.allowsPausedActions(
                true, false, true, false));
        assertFalse(OfflineEpisodeActionRules.allowsPausedActions(
                true, false, false, true));
        assertFalse(OfflineEpisodeActionRules.allowsPausedActions(
                false, false, false, false));
    }

    @Test
    public void pausedRowsIncludeStoppedRecordsAndGroupHeldPendingEpisodes() {
        assertTrue(OfflineEpisodeActionRules.isPausedRow(
                State.PAUSED, EpisodeState.QUEUED, false));
        assertTrue(OfflineEpisodeActionRules.isPausedRow(
                State.PAUSED, EpisodeState.QUEUED, true));
        assertTrue(OfflineEpisodeActionRules.isPausedRow(
                State.NONE, EpisodeState.PENDING, true));
        assertFalse(OfflineEpisodeActionRules.isPausedRow(
                State.NONE, EpisodeState.PENDING, false));
        assertFalse(OfflineEpisodeActionRules.isPausedRow(
                State.NONE, EpisodeState.FAILED, true));
        assertFalse(OfflineEpisodeActionRules.isPausedRow(
                State.COMPLETED, EpisodeState.QUEUED, true));
        assertFalse(OfflineEpisodeActionRules.isPausedRow(
                State.QUEUED, EpisodeState.QUEUED, true));
    }

    @Test
    public void groupPauseKeepsPausedRowsActionableAndNonPausedRowsUnchanged() {
        assertEquals(Action.RESUME, OfflineEpisodeActionRules.primary(
                State.PAUSED, EpisodeState.QUEUED, true, false));
        assertEquals(Action.RESUME, OfflineEpisodeActionRules.primary(
                State.NONE, EpisodeState.PENDING, true, false));
        assertEquals(Action.PAUSE, OfflineEpisodeActionRules.primary(
                State.DOWNLOADING, EpisodeState.QUEUED, true, false));
        assertEquals(Action.PAUSE, OfflineEpisodeActionRules.primary(
                State.QUEUED, EpisodeState.QUEUED, true, false));
        assertEquals(Action.NONE, OfflineEpisodeActionRules.primary(
                State.COMPLETED, EpisodeState.QUEUED, true, false));
        assertEquals(Action.NONE, OfflineEpisodeActionRules.primary(
                State.FAILED, EpisodeState.FAILED, true, false));
        assertEquals(Action.NONE, OfflineEpisodeActionRules.primary(
                State.NONE, EpisodeState.FAILED, true, false));
        assertEquals(Action.NONE, OfflineEpisodeActionRules.primary(
                State.REMOVING, EpisodeState.QUEUED, true, false));
    }

    @Test
    public void nonPausedPrimaryActionsStayUnchanged() {
        assertEquals(Action.PLAY, OfflineEpisodeActionRules.primary(
                State.COMPLETED, EpisodeState.QUEUED, false, false));
        assertEquals(Action.RESUME, OfflineEpisodeActionRules.primary(
                State.PAUSED, EpisodeState.QUEUED, false, false));
        assertEquals(Action.PAUSE, OfflineEpisodeActionRules.primary(
                State.DOWNLOADING, EpisodeState.QUEUED, false, false));
        assertEquals(Action.PAUSE, OfflineEpisodeActionRules.primary(
                State.QUEUED, EpisodeState.QUEUED, false, false));
        assertEquals(Action.NONE, OfflineEpisodeActionRules.primary(
                State.REMOVING, EpisodeState.QUEUED, false, false));
        assertEquals(Action.NONE, OfflineEpisodeActionRules.primary(
                State.RESTARTING, EpisodeState.QUEUED, false, false));
    }

    @Test
    public void transferSpeedStaysVisibleForReleasedActiveEpisodeUnderGroupPause() {
        assertTrue(OfflineEpisodeActionRules.showsTransferSpeed(
                State.DOWNLOADING, false, false));
        assertTrue(OfflineEpisodeActionRules.showsTransferSpeed(
                State.DOWNLOADING, true, true));
        assertFalse(OfflineEpisodeActionRules.showsTransferSpeed(
                State.DOWNLOADING, true, false));
        assertFalse(OfflineEpisodeActionRules.showsTransferSpeed(
                State.PAUSED, false, false));
        assertFalse(OfflineEpisodeActionRules.showsTransferSpeed(
                State.QUEUED, true, true));
        assertFalse(OfflineEpisodeActionRules.showsTransferSpeed(
                State.COMPLETED, false, false));
        assertFalse(OfflineEpisodeActionRules.showsTransferSpeed(
                State.NONE, true, true));
    }

    @Test
    public void failedAndMissingRowsKeepRetryAndRestoreRules() {
        assertEquals(Action.RETRY, OfflineEpisodeActionRules.primary(
                State.FAILED, EpisodeState.FAILED, false, false));
        assertEquals(Action.RETRY, OfflineEpisodeActionRules.primary(
                State.NONE, EpisodeState.FAILED, false, false));
        assertEquals(Action.NONE, OfflineEpisodeActionRules.primary(
                State.FAILED, EpisodeState.SKIPPED, false, false));
        assertEquals(Action.RETRY, OfflineEpisodeActionRules.primary(
                State.FAILED, EpisodeState.NONE, false, false));
        assertEquals(Action.RESTORE, OfflineEpisodeActionRules.primary(
                State.NONE, EpisodeState.PENDING, false, false));
        assertEquals(Action.NONE, OfflineEpisodeActionRules.primary(
                State.NONE, EpisodeState.PENDING, false, true));
        assertEquals(Action.NONE, OfflineEpisodeActionRules.primary(
                State.NONE, EpisodeState.SKIPPED, false, false));
        assertEquals(Action.NONE, OfflineEpisodeActionRules.primary(
                State.NONE, EpisodeState.NONE, false, false));
    }

    @Test
    public void restartOnlyUnfinishedAndNotAlreadyReplacing() {
        for (State state : State.values()) {
            boolean eligible = state == State.QUEUED || state == State.DOWNLOADING
                    || state == State.PAUSED || state == State.FAILED || state == State.NONE;
            assertEquals(state.name(), eligible, OfflineEpisodeActionRules.canRestart(state, EpisodeState.QUEUED, false, false));
            assertFalse(OfflineEpisodeActionRules.canRestart(state, EpisodeState.QUEUED, true, false));
            assertFalse(OfflineEpisodeActionRules.canRestart(state, EpisodeState.QUEUED, false, true));
            assertFalse(OfflineEpisodeActionRules.canRestart(state, EpisodeState.SKIPPED, false, false));
        }
    }

    @Test
    public void restartCanResolveUnindexedPreparationOrFailure() {
        assertTrue(OfflineEpisodeActionRules.canRestart(State.NONE, EpisodeState.PENDING, false, false));
        assertTrue(OfflineEpisodeActionRules.canRestart(State.NONE, EpisodeState.FAILED, false, false));
        assertFalse(OfflineEpisodeActionRules.canRestart(State.NONE, EpisodeState.NONE, false, false));
    }
}
