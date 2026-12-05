package com.gathin.tvhome;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Naki OS: the «Продолжить просмотр» row above the dock, up to four compact cards (72dp) from Naki Link's history and
 * the system's Watch Next (ContinueWatching). Each card shows the title's own picture sharp — a poster (2:3) or a
 * frame (4:3) — with the title, «app · time left» and the progress beside it, on a surface tinted by the picture.
 * Without a picture the app's own icon stands in; nothing is blurred.
 *
 * <p>Motion: the cards rise in one after another when the row appears or changes, the progress fills, a picture
 * that arrives later fades in, the focused card lifts with a white ring. Reduced motion: no rise, short fades only.
 *
 * <p>It floats over Home at a place MainActivity gives it, so nothing in the header or the dock moves. Loading runs
 * on one reusable background thread (a provider call can wait for Naki Link to start); the views are built once and
 * only rebound. Up from the dock comes here, Up again goes to the top bar, Down goes back.
 */
final class ContinueRow {
    interface Host {
        /** Down from a card: back to the dock tile Up came from. */
        void continueDown();

        /** Up from a card: into the top bar. */
        void continueUp();
    }

    static final float CARD_W_DP = 220f, MIN_CARD_W_DP = 150f, CARD_H_DP = 72f, GAP_DP = 16f;
    /** The card's padding inside its cell, where the focus ring is drawn. */
    static final float RING_PAD_DP = 3f;
    /** The picture's width: a poster (2:3), a frame cropped to 4:3, or the app's icon on its own. */
    private static final float POSTER_W_DP = 48f, FRAME_W_DP = 96f, ICON_W_DP = 56f;
    private static final float FOCUS_SCALE = 1.06f;
    private static final int RISE_MS = 320, RISE_STAGGER_MS = 55, FILL_MS = 650, ART_FADE_MS = 220;
    private static final int SURFACE = 0xFF1C1C1E;

    private final Activity activity;
    private final Context app;
    private final Host host;
    private final boolean animations, reducedMotion;
    private final float density;
    private final float radius;
    private final LinearLayout row;
    private final List<Cell> cells = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    /** One thread for every load and resume, reused across returns to Home (not a new Thread each time). */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tvhome-continue");
        t.setPriority(Thread.MIN_PRIORITY + 1);
        return t;
    });
    /** Pictures by Entry.thumbKey(), so a return to Home does not fetch the same pictures again. Main thread only. */
    private Map<String, Card> cache = new HashMap<>();
    private List<Card> shown = Collections.emptyList();
    /** What the row showed last, to rise in only when it changed. */
    private String shownSignature = "";
    private boolean loading, again;
    /** The row has room on this layout (MainActivity.placeContinueRow), and the grid is not scrolled under it. */
    private boolean fits, away;
    private boolean closed;
    private int cardW, cardH;
    private float x, bottom;

    /** One card's data, made on the worker: the entry, its picture, the app's icon and name, the tint. */
    private static final class Card {
        ContinueWatching.Entry entry;
        Bitmap art;
        Drawable icon;
        String appLabel;
        /** The card's surface: dark, leaning towards the picture's own colour. */
        int surface = SURFACE;
    }

    private final class Cell {
        final View cell, card, artBox;
        final ImageView art, badge, appIcon;
        final TextView title, meta;
        final Progress progress;
        final GradientDrawable surface = new GradientDrawable();
        Card data;

        Cell(View root) {
            cell = root;
            card = root.findViewById(R.id.continueCard);
            artBox = root.findViewById(R.id.continueArtBox);
            art = root.findViewById(R.id.continueArt);
            badge = root.findViewById(R.id.continueBadge);
            appIcon = root.findViewById(R.id.continueAppIcon);
            title = root.findViewById(R.id.continueTitle);
            meta = root.findViewById(R.id.continueMeta);
            progress = root.findViewById(R.id.continueProgress);
            surface.setCornerRadius(radius);
            surface.setStroke(Math.max(1, Math.round(density)), 0x1FFFFFFF);
            surface.setColor(SURFACE);
            card.setBackground(surface);
        }
    }

    ContinueRow(Activity activity, FrameLayout parent, int index, Host host, boolean animations, boolean reducedMotion) {
        this.activity = activity;
        this.app = activity.getApplicationContext();
        this.host = host;
        this.animations = animations;
        this.reducedMotion = reducedMotion;
        density = activity.getResources().getDisplayMetrics().density;
        radius = activity.getResources().getDimension(R.dimen.naki_radius_card);
        row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setClipChildren(false);
        row.setClipToPadding(false);
        row.setVisibility(View.GONE);
        row.setAlpha(0f);
        parent.addView(row, index, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT));
        // Rows are placed by translation: a new place costs no layout pass.
        row.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> applyPlace());
        LayoutInflater inflater = LayoutInflater.from(activity);
        for (int i = 0; i < ContinueWatching.MAX; i++) {
            Cell c = new Cell(inflater.inflate(R.layout.continue_card, row, false));
            c.cell.setId(View.generateViewId());
            c.card.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                }
            });
            c.card.setClipToOutline(true);
            final int at = i;
            c.cell.setOnFocusChangeListener((v, focused) -> focusChanged(c, focused));
            c.cell.setOnClickListener(v -> open(c));
            c.cell.setOnKeyListener((v, code, event) -> key(at, code, event));
            row.addView(c.cell, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            c.cell.setVisibility(View.GONE);
            cells.add(c);
        }
        setCardWidth(Math.round(CARD_W_DP * density));
    }

    // ---- place ------------------------------------------------------------------------------------------------

    /** The row's height in px: the card and the ring's padding around it (the card width does not change it). */
    static int heightPx(int cardWidthPx, float density) {
        return Math.round((CARD_H_DP + 2 * RING_PAD_DP) * density);
    }

    /** Card width for a span (the dock's tiles, edge to edge): four cards and three gaps fill it, 150–220 dp. */
    static int cardWidthFor(int spanPx, float density) {
        int gap = Math.round(GAP_DP * density);
        int fit = (spanPx - (ContinueWatching.MAX - 1) * gap) / ContinueWatching.MAX;
        return Math.max(Math.round(MIN_CARD_W_DP * density), Math.min(Math.round(CARD_W_DP * density), fit));
    }

    void setCardWidth(int px) {
        if (px == cardW) return;
        cardW = px;
        cardH = Math.round(CARD_H_DP * density);
        int gap = Math.round(GAP_DP * density), ring = Math.round(RING_PAD_DP * density);
        for (int i = 0; i < cells.size(); i++) {
            Cell c = cells.get(i);
            ViewGroup.LayoutParams card = c.card.getLayoutParams();
            card.width = cardW;
            card.height = cardH;
            c.card.setLayoutParams(card);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) c.cell.getLayoutParams();
            // The cells' rings sit in the gap: cards are GAP apart, cells GAP minus both rings.
            lp.leftMargin = i == 0 ? 0 : gap - 2 * ring;
            c.cell.setLayoutParams(lp);
        }
    }

    /**
     * Where the row goes: x is the first card's left edge, bottom the row's bottom (px, in the parent). fits false
     * keeps it hidden (no room between the header and the dock on this layout).
     */
    void place(float x, float bottom, boolean fits) {
        this.x = x - RING_PAD_DP * density;
        this.bottom = bottom;
        this.fits = fits;
        applyPlace();
        updateVisibility(false);
    }

    private void applyPlace() {
        row.setX(x);
        row.setY(bottom - (row.getHeight() > 0 ? row.getHeight() : heightPx(cardW, density)));
    }

    /** The grid scrolled away from the dock (rows_below_dock): the row would lie over the tiles, so it goes. */
    void scrolledAway(boolean away) {
        if (this.away == away) return;
        this.away = away;
        updateVisibility(true);
    }

    // ---- data -------------------------------------------------------------------------------------------------

    /** Reads the titles again (each return to Home). A load already running is followed by one more. */
    void refresh() {
        if (closed) return;
        if (loading) {
            again = true;
            return;
        }
        loading = true;
        final Map<String, Card> known = cache;
        // pictures are decoded for the widest slot (a frame), twice its size on screen at most
        final int w = Math.round(FRAME_W_DP * density), h = Math.round(CARD_H_DP * density);
        worker.execute(() -> {
            List<ContinueWatching.Entry> entries = ContinueWatching.merge(ContinueWatching.recent(app),
                    ContinueWatching.watchNext(app), ContinueWatching.MAX);
            List<Card> cards = new ArrayList<>();
            for (ContinueWatching.Entry e : entries) cards.add(card(e, known.get(e.thumbKey()), w, h));
            main.post(() -> {
                loading = false;
                if (closed || activity.isDestroyed()) return;
                Map<String, Card> next = new HashMap<>();
                for (Card c : cards) next.put(c.entry.thumbKey(), c);
                cache = next;
                bind(cards);
                if (again) {
                    again = false;
                    refresh();
                }
            });
        });
    }

    /** One card's picture, icon and tint (worker thread), reusing what the last load made for the same title. */
    private Card card(ContinueWatching.Entry e, Card known, int w, int h) {
        // a known card without a picture is asked again: Naki Link may have fetched the cover meanwhile
        if (known != null && known.art != null) {
            Card c = new Card();
            c.entry = e;
            c.art = known.art;
            c.icon = known.icon;
            c.appLabel = known.appLabel;
            c.surface = known.surface;
            return c;
        }
        Card c = new Card();
        c.entry = e;
        c.art = e.fromWatchNext() ? ContinueWatching.poster(app, e.posterUri, w, h)
                : ContinueWatching.thumb(app, e.key, w, h);
        PackageManager pm = app.getPackageManager();
        try {
            ApplicationInfo info = pm.getApplicationInfo(e.app, 0);
            c.appLabel = String.valueOf(pm.getApplicationLabel(info));
            c.icon = pm.getApplicationIcon(info);
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            c.appLabel = "";
        }
        if (c.art != null) c.surface = tint(c.art);
        return c;
    }

    /** The surface under a picture: its average colour, darkened into the card's own dark grey. */
    static int tint(Bitmap art) {
        try {
            Bitmap one = Bitmap.createScaledBitmap(art, 1, 1, true);
            int avg = one.getPixel(0, 0);
            if (one != art) one.recycle();
            float[] hsv = new float[3];
            Color.colorToHSV(avg, hsv);
            hsv[1] = Math.min(hsv[1], 0.55f);
            hsv[2] = Math.min(hsv[2], 0.30f);
            int dark = Color.HSVToColor(hsv);
            // 65 % of the picture's colour over the plain surface: tinted, never loud
            int r = Math.round(Color.red(SURFACE) * 0.35f + Color.red(dark) * 0.65f);
            int g = Math.round(Color.green(SURFACE) * 0.35f + Color.green(dark) * 0.65f);
            int b = Math.round(Color.blue(SURFACE) * 0.35f + Color.blue(dark) * 0.65f);
            return Color.rgb(r, g, b);
        } catch (RuntimeException e) {
            return SURFACE;
        }
    }

    private void bind(List<Card> cards) {
        boolean wasShown = isShown();
        StringBuilder sig = new StringBuilder();
        for (Card d : cards) sig.append(d.entry.thumbKey()).append('|');
        boolean changed = !sig.toString().equals(shownSignature);
        shownSignature = sig.toString();
        shown = cards;
        View focused = activity.getCurrentFocus();
        int focusedAt = -1;
        for (int i = 0; i < cells.size(); i++) if (cells.get(i).cell == focused) focusedAt = i;
        for (int i = 0; i < cells.size(); i++) {
            Cell c = cells.get(i);
            Card d = i < cards.size() ? cards.get(i) : null;
            Bitmap before = c.data == null ? null : c.data.art;
            c.data = d;
            if (d == null) {
                c.cell.setVisibility(View.GONE);
                c.art.setImageDrawable(null);
                continue;
            }
            bindArt(c, d, before);
            c.surface.setColor(d.surface);
            c.appIcon.setImageDrawable(d.icon);
            c.appIcon.setVisibility(d.icon != null ? View.VISIBLE : View.GONE);
            c.title.setText(d.entry.label);
            c.meta.setText(meta(d));
            c.progress.setPercent(d.entry.percent, false);
            c.cell.setContentDescription(d.entry.label + ", " + (d.appLabel == null ? "" : d.appLabel + ", ")
                    + c.meta.getText());
            c.cell.setVisibility(View.VISIBLE);
        }
        if (focusedAt >= cards.size()) {
            // The focused card is gone: the last one left, or back to the dock.
            if (!cards.isEmpty()) cells.get(cards.size() - 1).cell.requestFocus();
            else host.continueDown();
        }
        updateVisibility(true);
        if (isShown() && (changed || !wasShown)) riseIn();
    }

    /** The picture and the slot's width for it; a picture that was not there before fades in. */
    private void bindArt(Cell c, Card d, Bitmap before) {
        float slot;
        if (d.art == null) slot = ICON_W_DP;
        else slot = d.art.getHeight() > d.art.getWidth() ? POSTER_W_DP : FRAME_W_DP;
        ViewGroup.LayoutParams lp = c.artBox.getLayoutParams();
        int w = Math.round(slot * density);
        if (lp.width != w) {
            lp.width = w;
            c.artBox.setLayoutParams(lp);
        }
        if (d.art == null) {
            c.art.setImageDrawable(null);
            c.badge.setImageDrawable(d.icon);
            c.badge.setVisibility(d.icon != null ? View.VISIBLE : View.GONE);
            return;
        }
        c.badge.setVisibility(View.GONE);
        c.art.setImageBitmap(d.art);
        if (before == null && animations) {
            c.art.setAlpha(0f);
            c.art.animate().alpha(1f).setDuration(reducedMotion ? Motion.REDUCED_MS : ART_FADE_MS)
                    .setInterpolator(AppAdapter.Ease.STANDARD).start();
        } else {
            c.art.setAlpha(1f);
        }
    }

    /** The cards rise in one after another, and their progress fills; reduced motion: a short fade only. */
    private void riseIn() {
        float rise = 14 * density;
        int n = 0;
        for (Cell c : cells) {
            if (c.cell.getVisibility() != View.VISIBLE || c.data == null) continue;
            c.cell.animate().cancel();
            if (!animations) {
                c.cell.setAlpha(1f);
                c.cell.setTranslationY(0f);
                c.progress.setPercent(c.data.entry.percent, false);
                continue;
            }
            if (reducedMotion) {
                c.cell.setTranslationY(0f);
                c.cell.setAlpha(0f);
                c.cell.animate().alpha(1f).setDuration(Motion.REDUCED_MS).start();
                c.progress.setPercent(c.data.entry.percent, false);
                continue;
            }
            int delay = n++ * RISE_STAGGER_MS;
            c.cell.setAlpha(0f);
            c.cell.setTranslationY(rise);
            c.cell.animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(RISE_MS)
                    .setInterpolator(AppAdapter.Ease.STANDARD).start();
            c.progress.fillFromZero(c.data.entry.percent, delay + RISE_MS / 2, FILL_MS);
        }
    }

    /** «Кинопоиск · осталось 34 мин», or the watched share when the time left is unknown. */
    private String meta(Card d) {
        String left = null;
        int[] hm = ContinueWatching.remaining(d.entry.remainingMs);
        if (hm != null) {
            left = hm[0] == 0 ? activity.getString(R.string.continue_left_min, hm[1])
                    : hm[1] == 0 ? activity.getString(R.string.continue_left_h, hm[0])
                    : activity.getString(R.string.continue_left_hm, hm[0], hm[1]);
        } else if (d.entry.percent > 0) {
            left = activity.getString(R.string.continue_watched, d.entry.percent);
        }
        String name = d.appLabel == null ? "" : d.appLabel;
        if (left == null) return name;
        return name.isEmpty() ? left : name + " · " + left;
    }

    private void updateVisibility(boolean fade) {
        boolean show = fits && !away && !shown.isEmpty();
        if (show == (row.getVisibility() == View.VISIBLE)) return;
        row.animate().cancel();
        if (!show) {
            if (row.hasFocus()) host.continueDown();
            row.setVisibility(View.GONE);
            row.setAlpha(0f);
            return;
        }
        row.setVisibility(View.VISIBLE);
        if (!fade || !animations) {
            row.setAlpha(1f);
        } else {
            row.setAlpha(0f);
            row.animate().alpha(1f).setDuration(reducedMotion ? Motion.REDUCED_MS : 160)
                    .setInterpolator(AppAdapter.Ease.STANDARD).start();
        }
    }

    boolean isShown() {
        return row.getVisibility() == View.VISIBLE && !shown.isEmpty();
    }

    boolean hasFocus() {
        return row.hasFocus();
    }

    /** Focuses the card whose centre is nearest to screenX (Up from the dock lands above the tile it left). */
    boolean focusNear(float screenX) {
        if (!isShown()) return false;
        Cell best = null;
        float bestD = Float.MAX_VALUE;
        int[] at = new int[2];
        for (Cell c : cells) {
            if (c.cell.getVisibility() != View.VISIBLE) continue;
            c.cell.getLocationOnScreen(at);
            float d = Math.abs(at[0] + c.cell.getWidth() / 2f - screenX);
            if (d < bestD) {
                bestD = d;
                best = c;
            }
        }
        return best != null && best.cell.requestFocus();
    }

    /** Focuses the first card (Down from the top bar). */
    boolean focusFirst() {
        return isShown() && cells.get(0).cell.requestFocus();
    }

    // ---- focus, keys and OK -----------------------------------------------------------------------------------

    /** Focus: the card lifts a little and the white ring appears (continue_ring). */
    private void focusChanged(Cell c, boolean focused) {
        float s = focused ? FOCUS_SCALE : 1f;
        float lift = focused ? -2 * density : 0f;
        c.cell.animate().cancel();
        if (!animations) return;
        if (reducedMotion) {
            c.cell.animate().scaleX(s).scaleY(s).translationY(0f).setDuration(Motion.REDUCED_MS).start();
            return;
        }
        c.cell.animate().scaleX(s).scaleY(s).translationY(lift).alpha(1f)
                .setDuration(focused ? AppAdapter.LIFT_IN_MS : AppAdapter.LIFT_OUT_MS)
                .setInterpolator(AppAdapter.Ease.STANDARD).withLayer().start();
    }

    private boolean key(int at, int code, KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_DOWN:
                host.continueDown();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                host.continueUp();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return at == 0;   // the row's start: nothing further left
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return at >= shown.size() - 1;
            default:
                return false;
        }
    }

    /** OK: a short press-in, then Naki Link resumes the title (on the worker) or the Watch Next row opens. */
    private void open(Cell c) {
        Card d = c.data;
        if (d == null) return;
        if (animations && !reducedMotion) {
            c.cell.animate().cancel();
            c.cell.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).setInterpolator(AppAdapter.Ease.STANDARD)
                    .withEndAction(() -> c.cell.animate().scaleX(c.cell.isFocused() ? FOCUS_SCALE : 1f)
                            .scaleY(c.cell.isFocused() ? FOCUS_SCALE : 1f).setDuration(160).start()).start();
        } else {
            c.card.setAlpha(0.7f);
            c.card.postDelayed(() -> c.card.setAlpha(1f), Motion.REDUCED_MS);
        }
        if (d.entry.fromWatchNext()) {
            Intent i = ContinueWatching.watchNextIntent(d.entry);
            try {
                if (i == null) throw new ActivityNotFoundException();
                activity.startActivity(i);
            } catch (ActivityNotFoundException | SecurityException e) {
                Toast.makeText(activity, activity.getString(R.string.cant_open, d.entry.label), Toast.LENGTH_SHORT).show();
            }
            return;
        }
        String key = d.entry.key;
        worker.execute(() -> {
            if (!ContinueWatching.resume(app, key)) {
                main.post(() -> Toast.makeText(app, app.getString(R.string.cant_open, d.entry.label),
                        Toast.LENGTH_SHORT).show());
            }
        });
    }

    void close() {
        closed = true;
        worker.shutdownNow();
    }

    /** The card's progress: a 3dp line, the track white at 22 %, the watched part white. Hidden when unknown. */
    public static final class Progress extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private int percent = -1;
        /** 0..1 of percent drawn (the fill animation). */
        private float shownPart = 1f;
        private ValueAnimator fillAnim;

        public Progress(Context context, AttributeSet attrs) {
            super(context, attrs);
            track.setColor(0x38FFFFFF);
            fill.setColor(0xFFFFFFFF);
        }

        void setPercent(int p, boolean keepAnimation) {
            if (!keepAnimation && fillAnim != null) {
                fillAnim.cancel();
                fillAnim = null;
                shownPart = 1f;
            }
            percent = p;
            setVisibility(p >= 0 ? VISIBLE : INVISIBLE);
            invalidate();
        }

        /** The fill grows from nothing to p after delayMs, over ms. */
        void fillFromZero(int p, long delayMs, long ms) {
            setPercent(p, false);
            if (p <= 0) return;
            shownPart = 0f;
            invalidate();
            fillAnim = ValueAnimator.ofFloat(0f, 1f);
            fillAnim.setStartDelay(delayMs);
            fillAnim.setDuration(ms);
            fillAnim.setInterpolator(AppAdapter.Ease.STANDARD);
            fillAnim.addUpdateListener(a -> {
                shownPart = (float) a.getAnimatedValue();
                invalidate();
            });
            fillAnim.start();
        }

        @Override
        protected void onDetachedFromWindow() {
            if (fillAnim != null) fillAnim.cancel();
            super.onDetachedFromWindow();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float h = getHeight(), rad = h / 2f;
            r.set(0, 0, getWidth(), h);
            canvas.drawRoundRect(r, rad, rad, track);
            if (percent <= 0 || shownPart <= 0f) return;
            r.right = Math.max(h, getWidth() * Math.min(100, percent) / 100f * shownPart);
            canvas.drawRoundRect(r, rad, rad, fill);
        }
    }
}
