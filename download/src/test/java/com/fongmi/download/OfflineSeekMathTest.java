package com.fongmi.download;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class OfflineSeekMathTest {

    @Test
    public void landscapeQuarterWidthSeeksTwoMinutesBothDirections() {
        assertEquals(120_000L, OfflineSeekMath.landscapeDeltaMs(250f, 1000));
        assertEquals(-120_000L, OfflineSeekMath.landscapeDeltaMs(-250f, 1000));
        assertEquals(240_000L, OfflineSeekMath.landscapeDeltaMs(500f, 1000));
        assertEquals(-240_000L, OfflineSeekMath.landscapeDeltaMs(-500f, 1000));
    }

    @Test
    public void landscapeDeltaIsNormalizedAcrossWidthsAndResolutions() {
        int[] widths = {720, 1080, 1440, 1920, 2400, 3200};
        for (int width : widths) {
            assertEquals(120_000L, OfflineSeekMath.landscapeDeltaMs(width / 4f, width));
            assertEquals(-120_000L, OfflineSeekMath.landscapeDeltaMs(width / -4f, width));
            assertEquals(60_000L, OfflineSeekMath.landscapeDeltaMs(width / 8f, width));
            assertEquals(0L, OfflineSeekMath.landscapeDeltaMs(0f, width));
        }
    }

    @Test
    public void landscapeDeltaHandlesInvalidWidthsAndDisplacements() {
        assertEquals(0L, OfflineSeekMath.landscapeDeltaMs(100f, 0));
        assertEquals(0L, OfflineSeekMath.landscapeDeltaMs(100f, -1));
        assertEquals(0L, OfflineSeekMath.landscapeDeltaMs(Float.NaN, 1000));
        assertEquals(0L, OfflineSeekMath.landscapeDeltaMs(Float.POSITIVE_INFINITY, 1000));
        assertEquals(0L, OfflineSeekMath.landscapeDeltaMs(Float.NEGATIVE_INFINITY, 1000));
    }

    @Test
    public void portraitDeltaKeepsPerPixelSensitivity() {
        assertEquals(0L, OfflineSeekMath.portraitDeltaMs(0f));
        assertEquals(5_000L, OfflineSeekMath.portraitDeltaMs(100f));
        assertEquals(-5_000L, OfflineSeekMath.portraitDeltaMs(-100f));
        assertEquals(0L, OfflineSeekMath.portraitDeltaMs(Float.NaN));
    }

    @Test
    public void targetClipsToInclusivePlaybackBounds() {
        assertEquals(0L, OfflineSeekMath.targetMs(60_000L, -120_000L, 1_500_000L));
        assertEquals(0L, OfflineSeekMath.targetMs(0L, 0L, 1_500_000L));
        assertEquals(1_500_000L, OfflineSeekMath.targetMs(1_440_000L, 120_000L, 1_500_000L));
        assertEquals(1_500_000L, OfflineSeekMath.targetMs(1_500_000L, 1L, 1_500_000L));
        assertEquals(240_000L, OfflineSeekMath.targetMs(120_000L, 120_000L, 1_500_000L));
    }

    @Test
    public void targetHandlesNonPositiveDurationAndOverflow() {
        assertEquals(0L, OfflineSeekMath.targetMs(10_000L, 10_000L, 0L));
        assertEquals(0L, OfflineSeekMath.targetMs(10_000L, 10_000L, -1L));
        assertEquals(Long.MAX_VALUE,
                OfflineSeekMath.targetMs(Long.MAX_VALUE - 10L, 100L, Long.MAX_VALUE));
        assertEquals(0L, OfflineSeekMath.targetMs(10L, -100L, Long.MAX_VALUE));
    }

    @Test
    public void actualOffsetUsesClampedTargetNotRequestedDelta() {
        long start = 1_440_000L;
        long duration = 1_500_000L;
        long target = OfflineSeekMath.targetMs(start, 120_000L, duration);
        assertEquals(duration, target);
        assertEquals(60_000L, OfflineSeekMath.actualOffsetMs(start, target));

        long early = 30_000L;
        long back = OfflineSeekMath.targetMs(early, -120_000L, duration);
        assertEquals(0L, back);
        assertEquals(-30_000L, OfflineSeekMath.actualOffsetMs(early, back));
    }

    @Test
    public void offsetLabelIncludesSignAndHoursWhenNeeded() {
        assertEquals("+00:00", OfflineSeekMath.offsetLabel(0L));
        assertEquals("+02:00", OfflineSeekMath.offsetLabel(120_000L));
        assertEquals("-00:10", OfflineSeekMath.offsetLabel(-10_000L));
        assertEquals("+1:02:03", OfflineSeekMath.offsetLabel(3_723_000L));
        assertEquals("-1:02:03", OfflineSeekMath.offsetLabel(-3_723_000L));
    }
}
