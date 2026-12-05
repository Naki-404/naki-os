package com.gathin.tvhome;

import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.view.Gravity;

/**
 * Naki OS: glass_style «lift». The soft shadow under a focused tile, rendered once into one ALPHA_8 bitmap at half
 * resolution and shared by every tile (they are all one size). Each tile shows it on a view behind its card whose
 * alpha and scale follow the card's focus zoom, so focusing costs two property animations and no shadow rendering:
 * no elevation, no per-frame dynamic shadow.
 */
final class LiftShadow {
    /** How far the blur reaches past the tile on every side, and how far the shadow drops below it, in dp. */
    static final float SPREAD_DP = 20f, DROP_DP = 8f;
    /** The shadow's darkness at full focus. */
    static final int ALPHA = 0x8C;

    private static Bitmap bitmap;
    private static int forW, forH;

    private LiftShadow() {
    }

    /** The view size around a w×h tile, in px: the tile plus the spread on both sides. */
    static int outer(int tilePx, float density) {
        return tilePx + 2 * Math.round(SPREAD_DP * density);
    }

    /** A drawable over the shared bitmap for one tile's shadow view (cheap: drawables share the bitmap). */
    static synchronized Drawable drawable(Resources res, int tileW, int tileH, float density) {
        if (bitmap == null || forW != tileW || forH != tileH) {
            bitmap = render(tileW, tileH, density);
            forW = tileW;
            forH = tileH;
        }
        BitmapDrawable d = new BitmapDrawable(res, bitmap);
        d.setGravity(Gravity.FILL);
        d.setFilterBitmap(true);
        d.setTint(0xFF000000);   // ALPHA_8 is a mask: the paint colour (black here) fills it
        d.setAlpha(ALPHA);
        return d;
    }

    /** The tile's rounded rect, blurred, at half the screen resolution (the view stretches it back, filtered). */
    private static Bitmap render(int tileW, int tileH, float density) {
        int w = Math.max(1, outer(tileW, density) / 2), h = Math.max(1, outer(tileH, density) / 2);
        Bitmap mask = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8);
        Canvas c = new Canvas(mask);
        float spread = SPREAD_DP * density / 2f;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFF000000);
        // A software canvas on a mask bitmap: the blur runs once here, not on the GPU per frame.
        p.setMaskFilter(new BlurMaskFilter(spread * 0.75f, BlurMaskFilter.Blur.NORMAL));
        float r = AppAdapter.cornerRadius(tileW, density) / 2f;
        // Slightly inset, so the shadow reads as under the tile rather than a dark halo around it.
        float inset = spread + 4 * density / 2f;
        c.drawRoundRect(new RectF(inset, inset, w - inset, h - inset), r, r, p);
        return mask;
    }
}
