package com.fongmi.download;

/**
 * Pure decisions for pending-download recovery across process death and for ignoring stale
 * Media3 callbacks while an old record is being removed and swept before its replacement is
 * added.
 */
final class OfflineDownloadRecoveryRules {

    private OfflineDownloadRecoveryRules() {
    }

    enum StopReasonAction {
        REMOVE, DEFER_TO_RESTART, RECONCILE, IGNORE
    }

    /**
     * Decides what restoreStopReasons does for one indexed record. A pending restart is deferred
     * to restorePending so the old stopped record is not first turned active by a stop-reason
     * update; restorePending removes it, sweeps its prefix and adds the same request again.
     */
    static StopReasonAction stopReasonAction(boolean removed, boolean restart, boolean completed) {
        if (removed) return StopReasonAction.REMOVE;
        if (restart) return StopReasonAction.DEFER_TO_RESTART;
        if (completed) return StopReasonAction.IGNORE;
        return StopReasonAction.RECONCILE;
    }

    /**
     * Decides whether a Media3 change callback may settle a pending request. While the pending
     * request still awaits its remove/sweep/add handoff, stale same-source callbacks from the old
     * record must not clear the pending entry or its durable restart journal.
     */
    static boolean shouldClearPending(boolean awaitingSweep, boolean sameSource, boolean removingOrRestarting) {
        return !awaitingSweep && sameSource && !removingOrRestarting;
    }
}
