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
    public void groupPausedRemovedBusyOrNonPausedEpisodeDoesNotAllowPausedActions() {
        assertFalse(OfflineEpisodeActionRules.allowsPausedActions(
                true, true, false, false));
        assertFalse(OfflineEpisodeActionRules.allowsPausedActions(
                true, false, true, false));
        assertFalse(OfflineEpisodeActionRules.allowsPausedActions(
                true, false, false, true));
        assertFalse(OfflineEpisodeActionRules.allowsPausedActions(
                false, false, false, false));
    }

    @Test
    public void groupPauseDisablesEveryPrimaryRowAction() {
        for (State state : State.values()) {
            for (EpisodeState episode : EpisodeState.values()) {
                assertEquals(Action.NONE, OfflineEpisodeActionRules.primary(
                        state, episode, true, false));
            }
        }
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
}
