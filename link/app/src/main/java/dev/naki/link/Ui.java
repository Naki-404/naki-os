package dev.naki.link;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.SparseArray;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.TextView;

/**
 * The look of Naki Link: matte graphite panels with a 12% white hairline (a little brighter at the top), colour only
 * where it means something (ok #30D158, warn #FF9F0A, crit #FF453A), white focus, one easing curve, Geist and
 * Geist Mono, nothing smaller than 13sp.
 * Everything is drawn with plain drawables: no images, no extra libraries.
 */
final class Ui {
    // tokens (dark theme)
    static final int BG = 0xFF060607;
    static final int PANEL_TOP = 0xFF18181B, PANEL_BOTTOM = 0xFF121214;
    static final int SHEET_TOP = 0xFF1C1C20, SHEET_BOTTOM = 0xFF151518;
    static final int RAISED = 0xFF222226, RAISED_2 = 0xFF2A2A2F;
    static final int RESTING_TOP = 0xFF323238, RESTING_BOTTOM = 0xFF28282D;
    static final int LINE = 0x14FFFFFF, LINE_STRONG = 0x1FFFFFFF;
    static final int EDGE_TOP = 0x29FFFFFF, EDGE_BOTTOM = 0x1FFFFFFF;
    static final int TEXT = 0xFFF2F2F4, TEXT_2 = 0xFFA7A7AF, TEXT_3 = 0xFF86868F;
    static final int BTN_TOP = 0xFFF6F6F8, BTN_BOTTOM = 0xFFDCDCE0, BTN_TEXT = 0xFF0A0A0C;
    static final int OK = 0xFF30D158, OK_SOFT = 0x2430D158;
    static final int WARN = 0xFFFF9F0A, WARN_SOFT = 0x24FF9F0A;
    static final int CRIT = 0xFFFF453A, CRIT_SOFT = 0x1FFF453A;
    static final int SCRIM = 0xB3000000;

    static final int R_TAG = 6, R_CTL = 10, R_CARD = 16;
    static final long T_FAST = 140, T_MENU = 200, T_ENTER = 320;
    static final Interpolator EASE = new PathInterpolator(0.22f, 1f, 0.36f, 1f);

    private static Typeface base, mono;
    private static final SparseArray<Typeface> sans = new SparseArray<>(), monos = new SparseArray<>();

    private Ui() {}

    // ---- type --------------------------------------------------------------------------------------

    /** The screen is gone: drop the cached faces (the service never draws). */
    static void release() {
        sans.clear();
        monos.clear();
    }

    /** Geist at a weight (variable font; falls back to the system face if the asset is missing). */
    static Typeface sans(Context c, int weight) {
        Typeface t = sans.get(weight);
        if (t == null) {
            t = variable(c, "fonts/Geist.ttf", weight);
            sans.put(weight, t);
        }
        return t;
    }

    static Typeface mono(Context c, int weight) {
        Typeface t = monos.get(weight);
        if (t == null) {
            t = variable(c, "fonts/GeistMono.ttf", weight);
            monos.put(weight, t);
        }
        return t;
    }

    private static Typeface variable(Context c, String asset, int weight) {
        try {
            return new Typeface.Builder(c.getAssets(), asset).setFontVariationSettings("'wght' " + weight).build();
        } catch (RuntimeException e) {
            return Typeface.create(asset.contains("Mono") ? Typeface.MONOSPACE : Typeface.SANS_SERIF,
                    weight >= 600 ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    static TextView text(Context c, CharSequence s, float sp, int color, Typeface face) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(face);
        t.setIncludeFontPadding(false);
        return t;
    }

    // ---- surfaces ----------------------------------------------------------------------------------

    /** A card: the panel gradient inside a 1 px border that is lighter at the top (the "lit edge"). */
    static Drawable card(Context c) {
        return edged(c, PANEL_TOP, PANEL_BOTTOM, R_CARD);
    }

    static Drawable raised(Context c, int radiusDp) {
        return edged(c, RAISED_2, RAISED, radiusDp);
    }

    static Drawable edged(Context c, int top, int bottom, int radiusDp) {
        GradientDrawable edge = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{EDGE_TOP, EDGE_BOTTOM});
        edge.setCornerRadius(dp(c, radiusDp));
        GradientDrawable fill = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, bottom});
        fill.setCornerRadius(dp(c, radiusDp) - 1);
        LayerDrawable l = new LayerDrawable(new Drawable[]{edge, fill});
        int px = Math.max(1, Math.round(dp(c, 1) * 0.75f));
        l.setLayerInset(1, px, px, px, px);
        return l;
    }

    static GradientDrawable solid(Context c, int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    /** The white primary surface: on TV it marks the focused control. */
    static GradientDrawable primary(Context c, int radiusDp) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{BTN_TOP, BTN_BOTTOM});
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    /**
     * A button. Resting: raised graphite (primary ones a little brighter); focused: the white primary
     * with dark text and a slight lift. Only the focused control is white, so the D-pad position is obvious.
     */
    static TextView button(Context c, String label, boolean primary) {
        TextView b = text(c, label, 15, TEXT, sans(c, 500));
        b.setFocusable(true);
        b.setClickable(true);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(c, 44));
        b.setPadding(dp(c, 20), 0, dp(c, 20), 0);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, primary(c, R_CTL));
        s.addState(new int[]{android.R.attr.state_pressed}, primary(c, R_CTL));
        s.addState(new int[]{}, primary ? edged(c, RESTING_TOP, RESTING_BOTTOM, R_CTL) : raised(c, R_CTL));
        s.setEnterFadeDuration((int) T_FAST);
        s.setExitFadeDuration((int) T_FAST);
        b.setBackground(s);
        b.setTextColor(new ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {android.R.attr.state_pressed}, {}},
                new int[]{BTN_TEXT, BTN_TEXT, primary ? TEXT : TEXT_2}));
        lift(b);
        return b;
    }

    /** Focus grows the control a little, on the one easing curve. */
    static void lift(View v) {
        v.setOnFocusChangeListener((view, has) -> view.animate()
                .scaleX(has ? 1.04f : 1f).scaleY(has ? 1.04f : 1f)
                .setDuration(T_MENU).setInterpolator(EASE).start());
    }

    /** A small round status dot. */
    static View dot(Context c, int color) {
        View d = new View(c);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        d.setBackground(g);
        d.setLayoutParams(new ViewGroup.MarginLayoutParams(dp(c, 7), dp(c, 7)));
        return d;
    }

    static void tint(View dot, int color) {
        ((GradientDrawable) dot.getBackground()).setColor(color);
    }

    // ---- motion ------------------------------------------------------------------------------------

    /** Screen entrance: rise a few dp and fade in, staggered. */
    static void rise(View v, long delay) {
        v.setAlpha(0f);
        v.setTranslationY(dp(v.getContext(), 10));
        v.animate().alpha(1f).translationY(0).setStartDelay(delay).setDuration(T_ENTER)
                .setInterpolator(EASE).withLayer().start();
    }

    /** Text change with a short cross-fade, only if the text actually changed. */
    static void swap(TextView t, CharSequence s) {
        if (s.toString().contentEquals(t.getText())) return;
        if (!t.isLaidOut() || t.getVisibility() != View.VISIBLE) {
            t.setText(s);
            return;
        }
        t.animate().cancel();
        t.animate().alpha(0f).setDuration(T_FAST / 2).withEndAction(() -> {
            t.setText(s);
            t.setTranslationY(dp(t.getContext(), 4));
            t.animate().alpha(1f).translationY(0).setDuration(T_MENU).setInterpolator(EASE).start();
        }).start();
    }

    static void show(View v, boolean visible) {
        int want = visible ? View.VISIBLE : View.GONE;
        if (v.getVisibility() == want) return;
        v.setVisibility(want);
        if (visible) {
            v.setAlpha(0f);
            v.animate().alpha(1f).setDuration(T_MENU).setInterpolator(EASE).start();
        }
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}
