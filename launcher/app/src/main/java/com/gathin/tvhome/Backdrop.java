package com.gathin.tvhome;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;

import java.io.File;

/**
 * Naki OS: the wallpaper as the glass material shows it, without a live blur. When WallpaperPlayer decodes a
 * picture it also draws it once into {@link #W}×{@link #H} pixels, cropped the way the screen shows it, and box
 * blurs that. {@link MaterialDrawable} stretches the result back over the screen behind a panel: one small texture,
 * no RenderEffect and no per-frame work on a TV SoC.
 */
final class Backdrop {
    static final int W = 240, H = 135;
    /** Box radius in backdrop pixels; three passes approximate a gaussian (about 50 screen px on 1080p). */
    static final int RADIUS = 4, PASSES = 3;

    /** The blurred copy of the wallpaper on Home now, or null (no wallpaper, or Home not built yet). */
    private static volatile Bitmap latest;

    private Backdrop() {
    }

    static Bitmap latest() {
        return latest;
    }

    /** Publishes the backdrop of the picture now on screen. The old one is left to the GC: a panel may still draw it. */
    static void set(Bitmap backdrop) {
        latest = backdrop;
    }

    /**
     * The picture as CENTER_CROP shows it on a screenW×screenH screen, reduced to W×H and blurred. Software bitmaps
     * only (call it before a copy to HARDWARE). Null when it cannot be made; the material then falls back to a plain
     * surface.
     */
    static Bitmap from(Bitmap picture, int screenW, int screenH) {
        if (picture == null || picture.getConfig() == Bitmap.Config.HARDWARE || screenW <= 0 || screenH <= 0) return null;
        try {
            // Twice the size first, then a filtered halving: a single 8× step would skip most source pixels.
            Bitmap big = Bitmap.createBitmap(W * 2, H * 2, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(big);
            float[] crop = centerCrop(picture.getWidth(), picture.getHeight(), screenW, screenH);
            Matrix m = new Matrix();
            m.setScale(crop[0], crop[0]);
            m.postTranslate(crop[1], crop[2]);
            m.postScale(W * 2f / screenW, H * 2f / screenH);
            c.drawBitmap(picture, m, new Paint(Paint.FILTER_BITMAP_FLAG));
            Bitmap small = Bitmap.createScaledBitmap(big, W, H, true);
            if (small != big) big.recycle();
            int[] px = new int[W * H];
            small.getPixels(px, 0, W, 0, 0, W, H);
            px = blur(px, W, H, RADIUS, PASSES);
            Bitmap out = small.isMutable() ? small : small.copy(Bitmap.Config.ARGB_8888, true);
            if (out != small) small.recycle();
            out.setPixels(px, 0, W, 0, 0, W, H);
            return out;
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    /** Decodes a wallpaper file small (for a screen opened without Home's backdrop) and blurs it. */
    static Bitmap decode(File file, int screenW, int screenH) {
        if (file == null || !file.isFile()) return null;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            o.inJustDecodeBounds = false;
            o.inSampleSize = WallpaperSize.sampleSize(o.outWidth, o.outHeight, W * 2, H * 2);
            Bitmap small = BitmapFactory.decodeFile(file.getPath(), o);
            if (small == null) return null;
            Bitmap out = from(small, screenW, screenH);
            small.recycle();
            return out;
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    /**
     * {scale, dx, dy} that map a w×h picture onto a screenW×screenH screen the way ImageView's CENTER_CROP does:
     * the picture covers the screen and is centred on it.
     */
    static float[] centerCrop(int w, int h, int screenW, int screenH) {
        float scale = Math.max(screenW / (float) w, screenH / (float) h);
        return new float[]{scale, (screenW - w * scale) / 2f, (screenH - h * scale) / 2f};
    }

    /**
     * Separable box blur of opaque ARGB pixels, {@code passes} times, each pass a running sum along the rows and then
     * the columns with the edges clamped. Plain int maths, so it runs (and is tested) off Android.
     */
    static int[] blur(int[] src, int w, int h, int radius, int passes) {
        if (radius <= 0 || passes <= 0 || w <= 0 || h <= 0) return src;
        int[] a = src.clone(), b = new int[src.length];
        for (int p = 0; p < passes; p++) {
            boxPass(a, b, w, h, radius, true);
            boxPass(b, a, w, h, radius, false);
        }
        return a;
    }

    private static void boxPass(int[] in, int[] out, int w, int h, int radius, boolean rows) {
        int lines = rows ? h : w, len = rows ? w : h, span = 2 * radius + 1;
        for (int line = 0; line < lines; line++) {
            int r = 0, g = 0, bl = 0;
            for (int k = -radius; k <= radius; k++) {
                int p = in[index(line, clamp(k, len), w, rows)];
                r += (p >> 16) & 0xFF;
                g += (p >> 8) & 0xFF;
                bl += p & 0xFF;
            }
            for (int i = 0; i < len; i++) {
                out[index(line, i, w, rows)] = 0xFF000000 | ((r / span) << 16) | ((g / span) << 8) | (bl / span);
                int leaving = in[index(line, clamp(i - radius, len), w, rows)];
                int entering = in[index(line, clamp(i + radius + 1, len), w, rows)];
                r += ((entering >> 16) & 0xFF) - ((leaving >> 16) & 0xFF);
                g += ((entering >> 8) & 0xFF) - ((leaving >> 8) & 0xFF);
                bl += (entering & 0xFF) - (leaving & 0xFF);
            }
        }
    }

    private static int clamp(int i, int len) {
        return i < 0 ? 0 : i >= len ? len - 1 : i;
    }

    private static int index(int line, int i, int w, boolean rows) {
        return rows ? line * w + i : i * w + line;
    }
}
