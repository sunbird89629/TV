package com.fongmi.download;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class OfflineAdjustMathTest {

    private static final float EPS = 0.0001f;

    @Test
    public void brightnessFollowsDragDirectionAndClamps() {
        assertEquals(0.5f, OfflineAdjustMath.brightness(0.5f, 0f), EPS);
        assertEquals(0.75f, OfflineAdjustMath.brightness(0.5f, 0.125f), EPS);
        assertEquals(0.25f, OfflineAdjustMath.brightness(0.5f, -0.125f), EPS);
        assertEquals(1f, OfflineAdjustMath.brightness(0.5f, 10f), EPS);
        assertEquals(0f, OfflineAdjustMath.brightness(0.5f, -10f), EPS);
    }

    @Test
    public void halfHeightDragCoversFullBrightnessRange() {
        assertEquals(0f, OfflineAdjustMath.brightness(0f, -0.5f), EPS);
        assertEquals(1f, OfflineAdjustMath.brightness(0f, 0.5f), EPS);
        assertEquals(0f, OfflineAdjustMath.brightness(1f, -0.5f), EPS);
        assertEquals(1f, OfflineAdjustMath.brightness(1f, 0.5f), EPS);
    }

    @Test
    public void volumeIndexFollowsDragDirectionAndClamps() {
        assertEquals(7, OfflineAdjustMath.volumeIndex(7, 15, 0f));
        assertEquals(10, OfflineAdjustMath.volumeIndex(7, 15, 0.1f));
        assertEquals(4, OfflineAdjustMath.volumeIndex(7, 15, -0.1f));
        assertEquals(15, OfflineAdjustMath.volumeIndex(7, 15, 10f));
        assertEquals(0, OfflineAdjustMath.volumeIndex(7, 15, -10f));
    }

    @Test
    public void zeroMaxVolumeDoesNotDivideByZero() {
        assertEquals(0, OfflineAdjustMath.volumeIndex(3, 0, 0.2f));
        assertEquals(0, OfflineAdjustMath.volumePercent(3, 0));
        assertEquals(0, OfflineAdjustMath.volumePercent(0, -1));
    }

    @Test
    public void percentRoundsAndClamps() {
        assertEquals(0, OfflineAdjustMath.percent(0f));
        assertEquals(50, OfflineAdjustMath.percent(0.5f));
        assertEquals(33, OfflineAdjustMath.percent(0.334f));
        assertEquals(100, OfflineAdjustMath.percent(1f));
        assertEquals(100, OfflineAdjustMath.percent(1.4f));
        assertEquals(0, OfflineAdjustMath.percent(-0.2f));
        assertEquals(50, OfflineAdjustMath.volumePercent(7, 14));
        assertEquals(100, OfflineAdjustMath.volumePercent(20, 14));
    }
}
