package com.gathin.tvhome;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;

/** Naki OS: the continue row's card size against the dock, and the wallpaper picker's pure helpers. */
public class ContinueRowTest {

    @Test
    public void cardsFillTheFiveColumnDock() {
        // 802 dp at density 2: four cards and three 16 dp gaps fill it, 192.5 dp each (under the 220 dp design).
        assertEquals((1604 - 3 * 32) / 4, ContinueRow.cardWidthFor(1604, 2f));
    }

    @Test
    public void neverWiderThanTheDesign() {
        assertEquals(440, ContinueRow.cardWidthFor(4000, 2f));
    }

    @Test
    public void neverNarrowerThan150dp() {
        assertEquals(300, ContinueRow.cardWidthFor(900, 2f));
    }

    @Test
    public void heightIsTheCompactCardAndItsRing() {
        // 72 dp card, 3 dp ring padding above and below, whatever the width.
        assertEquals(156, ContinueRow.heightPx(392, 2f));
        assertEquals(156, ContinueRow.heightPx(300, 2f));
    }

    @Test
    public void pickerStartsOnTheSavedChoice() {
        List<String> names = Arrays.asList("a.jpg", "b.jpg");
        assertEquals(0, WallpaperPicker.currentPosition(names, null));
        assertEquals(1, WallpaperPicker.currentPosition(names, "none"));
        assertEquals(3, WallpaperPicker.currentPosition(names, "b.jpg"));
        assertEquals(0, WallpaperPicker.currentPosition(names, "gone.jpg"));
    }

    @Test
    public void thumbnailsDecodeNearTheirSize() {
        assertEquals(8, WallpaperPicker.thumbSample(3840, 2160));
        assertEquals(4, WallpaperPicker.thumbSample(1920, 1080));
        assertEquals(1, WallpaperPicker.thumbSample(500, 300));
    }
}
