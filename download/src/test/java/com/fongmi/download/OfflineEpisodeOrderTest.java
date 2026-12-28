package com.fongmi.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fongmi.download.OfflineEpisodeOrder.RowTitle;

import org.junit.Test;

public class OfflineEpisodeOrderTest {

    @Test
    public void bareNumbersAndEpisodeLabelsAreGenericEvenWithLeadingZeroes() {
        RowTitle bare = OfflineEpisodeOrder.rowTitle("23");
        assertTrue(bare.generic());
        assertEquals(23, bare.number());

        RowTitle padded = OfflineEpisodeOrder.rowTitle("023");
        assertTrue(padded.generic());
        assertEquals(23, padded.number());

        RowTitle chinese = OfflineEpisodeOrder.rowTitle("第 23 集");
        assertTrue(chinese.generic());
        assertEquals(23, chinese.number());

        RowTitle compact = OfflineEpisodeOrder.rowTitle("第023集");
        assertTrue(compact.generic());
        assertEquals(23, compact.number());

        RowTitle otherUnit = OfflineEpisodeOrder.rowTitle("第 7 話");
        assertTrue(otherUnit.generic());
        assertEquals(7, otherUnit.number());
    }

    @Test
    public void meaningfulTitlesStayTitlesWithOrWithoutEpisodeNumbers() {
        RowTitle named = OfflineEpisodeOrder.rowTitle("重逢");
        assertFalse(named.generic());
        assertEquals("重逢", named.text());
        assertEquals(-1, named.number());

        RowTitle numberedTitle = OfflineEpisodeOrder.rowTitle("第23集 重逢");
        assertFalse(numberedTitle.generic());
        assertEquals("第23集 重逢", numberedTitle.text());
        assertEquals(23, numberedTitle.number());

        RowTitle leadingZeroTitle = OfflineEpisodeOrder.rowTitle("023 重逢");
        assertFalse(leadingZeroTitle.generic());
        assertEquals("023 重逢", leadingZeroTitle.text());
        assertEquals(23, leadingZeroTitle.number());

        RowTitle special = OfflineEpisodeOrder.rowTitle("特别篇 01");
        assertFalse(special.generic());
        assertEquals("特别篇 01", special.text());
        assertEquals(1, special.number());
    }

    @Test
    public void blankTitleIsNotGeneric() {
        RowTitle blank = OfflineEpisodeOrder.rowTitle("   ");
        assertFalse(blank.generic());
        assertEquals("", blank.text());
        assertEquals(-1, blank.number());
    }
}
