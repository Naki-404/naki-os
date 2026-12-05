package com.gathin.tvhome;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Naki OS: the material's backdrop: the box blur and the centre-crop mapping, off Android. */
public class BackdropTest {

    @Test
    public void uniformPictureStaysUniform() {
        int[] px = new int[8 * 5];
        java.util.Arrays.fill(px, 0xFF336699);
        int[] out = Backdrop.blur(px, 8, 5, Backdrop.RADIUS, Backdrop.PASSES);
        for (int p : out) assertEquals(0xFF336699, p);
    }

    @Test
    public void pointSpreadsSymmetricallyAndStaysOpaque() {
        int w = 21, h = 21;
        int[] px = new int[w * h];
        java.util.Arrays.fill(px, 0xFF000000);
        px[10 * w + 10] = 0xFFFFFFFF;
        int[] out = Backdrop.blur(px, w, h, 2, 2);
        int centre = out[10 * w + 10] & 0xFF;
        assertTrue(centre > 0 && centre < 255);
        assertEquals(out[10 * w + 8], out[10 * w + 12]);
        assertEquals(out[8 * w + 10], out[12 * w + 10]);
        assertEquals(out[10 * w + 8], out[8 * w + 10]);
        for (int p : out) assertEquals(0xFF, p >>> 24);
    }

    @Test
    public void noRadiusReturnsTheInput() {
        int[] px = {0xFF010203, 0xFF040506};
        assertArrayEquals(px, Backdrop.blur(px, 2, 1, 0, 3));
    }

    @Test
    public void centerCropCoversAndCentres() {
        // A 4:3 picture on a 16:9 screen: scaled to the width, cropped top and bottom equally.
        float[] m = Backdrop.centerCrop(400, 300, 1920, 1080);
        assertEquals(4.8f, m[0], 1e-4);
        assertEquals(0f, m[1], 1e-3);
        assertEquals((1080 - 300 * 4.8f) / 2f, m[2], 1e-3);
        // A wide picture: scaled to the height, cropped at the sides.
        m = Backdrop.centerCrop(3000, 1000, 1920, 1080);
        assertEquals(1.08f, m[0], 1e-4);
        assertEquals((1920 - 3000 * 1.08f) / 2f, m[1], 1e-2);
        assertEquals(0f, m[2], 1e-3);
    }
}
