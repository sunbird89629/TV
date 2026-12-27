package com.fongmi.download;

/**
 * Pure reasons for reconciling whole-group pause, individual pause and an explicit single-episode
 * exception. Keeping the precedence here makes the persisted stop-reason rules testable without
 * Android or Media3.
 */
final class OfflinePauseRules {

    private OfflinePauseRules() {
    }

    /** Whole-group pause covers every episode in its membership except an explicit release. */
    static boolean groupCovers(boolean groupPaused, boolean releasedFromGroupPause) {
        return groupPaused && !releasedFromGroupPause;
    }

    /** An individual pause under a whole-group pause only needs to act on a released episode. */
    static boolean allowsSinglePause(boolean groupPaused, boolean releasedFromGroupPause) {
        return !groupPaused || releasedFromGroupPause;
    }

    /** Legacy direct resume cannot bypass a whole-group pause; resumePaused owns that exception. */
    static boolean allowsDirectResume(boolean groupPaused) {
        return !groupPaused;
    }

    /**
     * Individual pause wins over the group reason so a group resume cannot release it. A selected
     * episode explicitly released from a whole-group pause receives no stop reason while its
     * siblings keep the group reason.
     */
    static int stopReason(boolean singlePaused, boolean groupPaused, boolean releasedFromGroupPause,
                          int singleReason, int groupReason, int noReason) {
        if (singlePaused) return singleReason;
        if (groupCovers(groupPaused, releasedFromGroupPause)) return groupReason;
        return noReason;
    }
}
