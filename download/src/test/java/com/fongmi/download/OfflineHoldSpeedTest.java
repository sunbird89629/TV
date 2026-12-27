package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OfflineHoldSpeedTest {

    private static final float EPS = 0.0001f;

    @Test
    public void holdFromNormalSpeedRestoresExactOneX() {
        OfflineHoldSpeed state = new OfflineHoldSpeed();

        assertTrue(state.start(1f));
        assertTrue(state.isActive());
        assertEquals(OfflineHoldSpeed.HOLD_SPEED, 2f, EPS);
        assertFalse(state.shouldSync(OfflineHoldSpeed.HOLD_SPEED));

        assertTrue(state.end());
        assertFalse(state.isActive());
        assertEquals(1f, state.restoreSpeed(), EPS);
        assertTrue(state.isRestorePending());
        assertFalse(state.shouldSync(OfflineHoldSpeed.HOLD_SPEED));
        assertTrue(state.shouldSync(1f));
        assertFalse(state.isRestorePending());
    }

    @Test
    public void holdFromOneAndHalfXRestoresExactSelectedSpeed() {
        OfflineHoldSpeed state = new OfflineHoldSpeed();

        assertTrue(state.start(1.5f));
        assertFalse(state.shouldSync(2f));
        assertTrue(state.end());

        assertEquals(1.5f, state.restoreSpeed(), EPS);
        assertTrue(state.shouldSync(1.5f));
        assertFalse(state.isRestorePending());
    }

    @Test
    public void staleTemporaryCallbackAfterRestoreDoesNotOverrideSelection() {
        OfflineHoldSpeed state = new OfflineHoldSpeed();

        state.start(1.5f);
        state.end();

        assertFalse(state.shouldSync(2f));
        assertTrue(state.isRestorePending());
        assertTrue(state.shouldSync(1.5f));
        assertTrue(state.shouldSync(1.25f));
    }

    @Test
    public void repeatedStartDoesNotForgetOriginalSpeed() {
        OfflineHoldSpeed state = new OfflineHoldSpeed();

        assertTrue(state.start(1.25f));
        assertFalse(state.start(1.5f));
        assertTrue(state.end());
        assertEquals(1.25f, state.restoreSpeed(), EPS);
    }

    @Test
    public void endWithoutActiveHoldIsNoOp() {
        OfflineHoldSpeed state = new OfflineHoldSpeed();

        assertFalse(state.end());
        assertEquals(1f, state.restoreSpeed(), EPS);
        assertTrue(state.shouldSync(1.5f));
    }

    @Test
    public void selectingTwoXKeepsTwoXAfterHold() {
        OfflineHoldSpeed state = new OfflineHoldSpeed();

        assertTrue(state.start(2f));
        assertTrue(state.end());
        assertEquals(2f, state.restoreSpeed(), EPS);
        assertFalse(state.isRestorePending());
        assertTrue(state.shouldSync(2f));
    }

    @Test
    public void resetDropsPendingRestoreExpectation() {
        OfflineHoldSpeed state = new OfflineHoldSpeed();

        state.start(1.5f);
        state.end();
        assertTrue(state.isRestorePending());

        state.reset();
        assertFalse(state.isActive());
        assertFalse(state.isRestorePending());
        assertTrue(state.shouldSync(2f));
    }
}
