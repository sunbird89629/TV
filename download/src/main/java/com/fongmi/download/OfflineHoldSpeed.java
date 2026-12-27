package com.fongmi.download;

/**
 * State for the temporary hold-to-boost speed gesture.
 *
 * <p>The selected playback speed stays untouched while the temporary speed is active. Any
 * playback-parameters callback echoing the temporary speed is ignored, both while held and while
 * the restore command is pending, so a stale callback cannot overwrite the selection or be
 * persisted on a later lifecycle save.</p>
 */
final class OfflineHoldSpeed {

    static final float HOLD_SPEED = 2f;
    private static final float EPSILON = 0.001f;

    private float restoreSpeed = 1f;
    private boolean active;
    private boolean restorePending;

    /** Starts a hold at the currently selected speed. Returns false if already active. */
    boolean start(float selectedSpeed) {
        if (active) return false;
        restoreSpeed = selectedSpeed;
        active = true;
        restorePending = false;
        return true;
    }

    /** Ends the active hold. Returns false when no hold was active. */
    boolean end() {
        if (!active) return false;
        active = false;
        restorePending = Math.abs(restoreSpeed - HOLD_SPEED) >= EPSILON;
        return true;
    }

    float restoreSpeed() {
        return restoreSpeed;
    }

    boolean isActive() {
        return active;
    }

    boolean isRestorePending() {
        return restorePending;
    }

    /** Drops any pending restore expectation, e.g. after reconnecting a fresh controller. */
    void reset() {
        active = false;
        restorePending = false;
    }

    /**
     * Whether a playback-parameters callback should update the selected speed. Echoes of the
     * temporary hold speed are ignored until the original selected speed has been observed again.
     */
    boolean shouldSync(float observedSpeed) {
        if (active) return false;
        if (restorePending) {
            if (Math.abs(observedSpeed - HOLD_SPEED) < EPSILON) return false;
            restorePending = false;
        }
        return true;
    }
}
