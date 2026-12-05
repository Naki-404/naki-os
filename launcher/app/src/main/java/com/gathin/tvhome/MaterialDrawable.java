package com.gathin.tvhome;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * Naki OS: the «glass» material without a live blur. It draws the {@link Backdrop} (the wallpaper, small and
 * blurred once) through a BitmapShader mapped to screen coordinates, so the panel shows the blurred wallpaper that
 * is really behind it, then a dark tint and a hairline, all in rounded corners. Nothing is rendered per frame
 * beyond one textured rounded rect. Without a wallpaper it is a plain dark surface.
 */
final class MaterialDrawable extends Drawable {
    /** Tint strengths (black over the blurred wallpaper): thin for small chips, regular for menus, thick for sheets. */
    static final float THIN = 0.30f, REGULAR = 0.50f, THICK = 0.70f;
    /** The settings screen's full-screen background: the wallpaper under 60 % black. */
    static final float SCREEN = 0.60f;

    private final Paint image = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint shade = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hairline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint surface = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Matrix matrix = new Matrix();
    private final int[] at = new int[2];
    private final int screenW, screenH;
    private final float radius;
    private final boolean outline;
    private final Bitmap backdrop;
    private int alpha = 255;
    /** The tint's own alpha, 0..255, before the drawable's alpha. */
    private final int shadeAlpha;

    /**
     * @param tint   black over the wallpaper, 0..1 (THIN, REGULAR, THICK or SCREEN).
     * @param radius corner radius in px; 0 for a full-screen background.
     */
    MaterialDrawable(Context context, float tint, float radius) {
        this(context, tint, radius, radius > 0);
    }

    MaterialDrawable(Context context, float tint, float radius, boolean hairlineEdge) {
        this.radius = radius;
        this.outline = hairlineEdge;
        screenW = context.getResources().getDisplayMetrics().widthPixels;
        screenH = context.getResources().getDisplayMetrics().heightPixels;
        backdrop = Backdrop.latest();
        if (backdrop != null) image.setShader(new BitmapShader(backdrop, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        shadeAlpha = Math.round(Math.max(0f, Math.min(1f, tint)) * 255);
        shade.setColor(0xFF000000);
        // No wallpaper to show through: the surface token, nearly opaque, stands in for blur and tint together.
        surface.setColor(0xF21C1C1E);
        hairline.setStyle(Paint.Style.STROKE);
        hairline.setStrokeWidth(context.getResources().getDisplayMetrics().density);
        hairline.setColor(0x1FFFFFFF);
    }

    /** True when there is a wallpaper backdrop to show; false draws the plain surface. */
    boolean hasBackdrop() {
        return backdrop != null;
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        rect.set(b);
        if (backdrop != null) {
            // Map the 240×135 backdrop onto the screen, then into this view's coordinates. The view's own translation
            // and scale are left out on purpose: a drop-in animation moves the panel without re-recording this, and
            // the blur must line up where the panel comes to rest.
            locate();
            matrix.setScale(screenW / (float) Backdrop.W, screenH / (float) Backdrop.H);
            matrix.postTranslate(-at[0], -at[1]);
            image.getShader().setLocalMatrix(matrix);
            image.setAlpha(alpha);
            canvas.drawRoundRect(rect, radius, radius, image);
            shade.setAlpha(shadeAlpha * alpha / 255);
            canvas.drawRoundRect(rect, radius, radius, shade);
        } else {
            surface.setAlpha(Math.round(0xF2 * alpha / 255f));
            canvas.drawRoundRect(rect, radius, radius, surface);
        }
        if (outline) {
            float half = hairline.getStrokeWidth() / 2f;
            rect.inset(half, half);
            canvas.drawRoundRect(rect, radius, radius, hairline);
        }
    }

    /** The host view's top left on screen, without its own translation (its parent's place plus its layout place). */
    private void locate() {
        at[0] = 0;
        at[1] = 0;
        Callback cb = getCallback();
        if (!(cb instanceof View)) return;
        View host = (View) cb;
        if (host.getParent() instanceof View) {
            ((View) host.getParent()).getLocationOnScreen(at);
            at[0] += host.getLeft();
            at[1] += host.getTop();
        } else {
            host.getLocationOnScreen(at);
            at[0] -= Math.round(host.getTranslationX());
            at[1] -= Math.round(host.getTranslationY());
        }
    }

    @Override
    public void getOutline(Outline outline) {
        outline.setRoundRect(getBounds(), radius);
    }

    @Override
    public void setAlpha(int alpha) {
        this.alpha = alpha;
        invalidateSelf();
    }

    @Override
    public int getAlpha() {
        return alpha;
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        image.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
