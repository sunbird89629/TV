package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

public class TransferSpeedSamplerTest {

    private static Map<String, Long> active(Object... pairs) {
        Map<String, Long> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], (Long) pairs[i + 1]);
        }
        return map;
    }

    @Test
    public void firstSampleIsBaselineAndNoActiveTransferIsZero() {
        TransferSpeedSampler sampler = new TransferSpeedSampler();
        TransferSpeedSampler.Snapshot baseline = sampler.sample(active("a", 1000L), 1000L);
        assertEquals(0d, baseline.totalBytesPerSecond(), 0.0001d);
        assertEquals(0d, baseline.bytesPerSecond("a"), 0.0001d);

        TransferSpeedSampler.Snapshot empty = sampler.sample(active(), 2000L);
        assertEquals(0d, empty.totalBytesPerSecond(), 0.0001d);
        assertEquals(0d, empty.bytesPerSecond("a"), 0.0001d);
        assertTrue(empty.rates().isEmpty());
    }

    @Test
    public void simultaneousDownloadsHaveIndividualRatesAndTotal() {
        TransferSpeedSampler sampler = new TransferSpeedSampler();
        sampler.sample(active("a", 0L, "b", 1000L), 1000L);
        TransferSpeedSampler.Snapshot snapshot = sampler.sample(
                active("a", 100_000L, "b", 301_000L), 2000L);

        assertEquals(100_000d, snapshot.bytesPerSecond("a"), 0.01d);
        assertEquals(300_000d, snapshot.bytesPerSecond("b"), 0.01d);
        assertEquals(400_000d, snapshot.totalBytesPerSecond(), 0.01d);
    }

    @Test
    public void newlyActiveDownloadDoesNotSpikeFromExistingBytes() {
        TransferSpeedSampler sampler = new TransferSpeedSampler();
        sampler.sample(active("a", 0L), 1000L);
        TransferSpeedSampler.Snapshot added = sampler.sample(
                active("a", 2000L, "b", 5_000_000L), 2000L);

        assertEquals(2000d, added.bytesPerSecond("a"), 0.01d);
        assertEquals(0d, added.bytesPerSecond("b"), 0.01d);
        assertEquals(2000d, added.totalBytesPerSecond(), 0.01d);

        TransferSpeedSampler.Snapshot next = sampler.sample(
                active("a", 4000L, "b", 5_100_000L), 3000L);
        assertEquals(2000d, next.bytesPerSecond("a"), 0.01d);
        assertEquals(100_000d, next.bytesPerSecond("b"), 0.01d);
    }

    @Test
    public void pausedOrDisappearedDownloadIsDroppedAndResumeStartsFresh() {
        TransferSpeedSampler sampler = new TransferSpeedSampler();
        sampler.sample(active("a", 0L, "b", 0L), 1000L);
        TransferSpeedSampler.Snapshot paused = sampler.sample(active("b", 50_000L), 2000L);

        assertEquals(50_000d, paused.bytesPerSecond("b"), 0.01d);
        assertFalse(paused.rates().containsKey("a"));
        assertEquals(0d, paused.bytesPerSecond("a"), 0.01d);

        TransferSpeedSampler.Snapshot resumed = sampler.sample(
                active("a", 1_000_000L, "b", 100_000L), 3000L);
        assertEquals(0d, resumed.bytesPerSecond("a"), 0.01d);
        assertEquals(50_000d, resumed.bytesPerSecond("b"), 0.01d);

        TransferSpeedSampler.Snapshot resumedNext = sampler.sample(
                active("a", 1_050_000L, "b", 150_000L), 4000L);
        assertEquals(50_000d, resumedNext.bytesPerSecond("a"), 0.01d);
        assertEquals(50_000d, resumedNext.bytesPerSecond("b"), 0.01d);
    }

    @Test
    public void retryCounterResetRebasesInsteadOfNegativeOrHugeRate() {
        TransferSpeedSampler sampler = new TransferSpeedSampler();
        sampler.sample(active("a", 500_000L), 1000L);
        TransferSpeedSampler.Snapshot reset = sampler.sample(active("a", 10_000L), 2000L);
        assertEquals(0d, reset.bytesPerSecond("a"), 0.01d);
        assertEquals(0d, reset.totalBytesPerSecond(), 0.01d);

        TransferSpeedSampler.Snapshot afterRetry = sampler.sample(active("a", 30_000L), 3000L);
        assertEquals(20_000d, afterRetry.bytesPerSecond("a"), 0.01d);
    }

    @Test
    public void nonMonotonicOrDuplicateClockResetsBaseline() {
        TransferSpeedSampler sampler = new TransferSpeedSampler();
        sampler.sample(active("a", 0L), 5000L);
        TransferSpeedSampler.Snapshot backwards = sampler.sample(active("a", 500_000L), 4000L);
        assertEquals(0d, backwards.totalBytesPerSecond(), 0.01d);
        assertTrue(backwards.rates().isEmpty() || backwards.bytesPerSecond("a") == 0d);

        sampler.sample(active("a", 500_000L), 4000L);
        TransferSpeedSampler.Snapshot sameTime = sampler.sample(active("a", 600_000L), 4000L);
        assertEquals(0d, sameTime.totalBytesPerSecond(), 0.01d);

        TransferSpeedSampler.Snapshot next = sampler.sample(active("a", 610_000L), 5000L);
        assertEquals(10_000d, next.bytesPerSecond("a"), 0.01d);
    }

    @Test
    public void elapsedTimeUsesActualMonotonicDeltaAcrossIntervals() {
        TransferSpeedSampler sampler = new TransferSpeedSampler();
        sampler.sample(active("a", 0L), 1000L);
        TransferSpeedSampler.Snapshot twoSeconds = sampler.sample(active("a", 200_000L), 3000L);
        assertEquals(100_000d, twoSeconds.bytesPerSecond("a"), 0.01d);
    }

    @Test
    public void formatSpeedShowsZeroWithoutActiveTransfer() {
        assertEquals("0 MB/s", TransferSpeedSampler.formatSpeed(0d));
    }
}
