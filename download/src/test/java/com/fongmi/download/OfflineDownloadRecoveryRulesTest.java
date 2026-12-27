package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fongmi.download.OfflineDownloadRecoveryRules.StopReasonAction;

import org.junit.Test;

public class OfflineDownloadRecoveryRulesTest {

    @Test
    public void removedWinsAndRestartDefersStopReasonUntilRemoveSweepAdd() {
        assertEquals(StopReasonAction.REMOVE,
                OfflineDownloadRecoveryRules.stopReasonAction(true, true, false));
        assertEquals(StopReasonAction.REMOVE,
                OfflineDownloadRecoveryRules.stopReasonAction(true, false, true));
        assertEquals(StopReasonAction.DEFER_TO_RESTART,
                OfflineDownloadRecoveryRules.stopReasonAction(false, true, false));
        assertEquals(StopReasonAction.RECONCILE,
                OfflineDownloadRecoveryRules.stopReasonAction(false, false, false));
        assertEquals(StopReasonAction.IGNORE,
                OfflineDownloadRecoveryRules.stopReasonAction(false, false, true));
    }

    @Test
    public void staleSameSourceCallbackCannotClearRestartRemovalBeforeHandoff() {
        // A pending restart is awaiting removal/sweep/add, so an old same-source STOPPED/QUEUED
        // callback must leave its pending entry and durable restart journal intact.
        assertFalse(OfflineDownloadRecoveryRules.shouldClearPending(true, true, false));
        assertFalse(OfflineDownloadRecoveryRules.shouldClearPending(true, true, true));

        // Media3 REMOVING/RESTARTING callbacks never settle a pending request.
        assertFalse(OfflineDownloadRecoveryRules.shouldClearPending(false, true, true));

        // A different source belongs to the replacement branch, not plain pending cleanup.
        assertFalse(OfflineDownloadRecoveryRules.shouldClearPending(false, false, false));

        // Only after finishReplace adds the replacement and clears awaitingSweep may a matching
        // callback settle the pending request and its journal.
        assertTrue(OfflineDownloadRecoveryRules.shouldClearPending(false, true, false));
    }

    @Test
    public void restartRecoveryKeepsPendingThroughStaleCallbackUntilAddHandoff() {
        boolean awaitingSweep = true;
        assertEquals(StopReasonAction.DEFER_TO_RESTART,
                OfflineDownloadRecoveryRules.stopReasonAction(false, true, false));
        assertFalse(OfflineDownloadRecoveryRules.shouldClearPending(awaitingSweep, true, false));

        // finishReplace hands the request to media3 and clears the handoff marker.
        awaitingSweep = false;
        assertTrue(OfflineDownloadRecoveryRules.shouldClearPending(awaitingSweep, true, false));
    }
}
