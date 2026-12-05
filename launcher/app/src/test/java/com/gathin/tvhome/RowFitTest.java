package com.gathin.tvhome;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Naki OS: single_row's edge clip that keeps the next tile's card out of view (RowFit). */
public class RowFitTest {

    @Test
    public void sevenColumnsAt1080pClipsTheSliver() {
        // 1920 px screen less Home's 56 dp sides: a 1696 px grid with 10 dp (20 px) padding, inner 1656.
        int width = 1696, pad = 20, cols = 7;
        int cell = (width - 2 * pad) / cols;   // 236, remainder 4
        int card = (int) ((cell - 24) / 1.1f); // 192: margin 22
        int[] clip = RowFit.clip(width, pad, pad, cols, card);
        // The neighbour's card starts margin - remainder = 18 px past the inner edge: clip there.
        assertArrayEquals(new int[]{pad - 18, width - pad + 18}, clip);
        // The last visible column's card, zoomed 10 %, still fits inside the clip.
        int lastCardRight = pad + 7 * cell - (cell - card) / 2;
        assertTrue(lastCardRight + card * 0.05f < clip[1]);
    }

    @Test
    public void fiveColumnsNeedNoClip() {
        int width = 1696, pad = 20, cols = 5;
        int cell = (width - 2 * pad) / cols;   // 331, remainder 1
        int card = (int) ((cell - 24) / 1.1f); // 279: margin 26, wider than the padding
        assertNull(RowFit.clip(width, pad, pad, cols, card));
    }

    @Test
    public void cardsWiderThanTheirCellClipAtTheInnerEdge() {
        assertArrayEquals(new int[]{20, 980}, RowFit.clip(1000, 20, 20, 3, 400));
    }

    @Test
    public void nothingBeforeLayout() {
        assertNull(RowFit.clip(0, 20, 20, 5, 100));
        assertNull(RowFit.clip(1000, 20, 20, 0, 100));
    }
}
