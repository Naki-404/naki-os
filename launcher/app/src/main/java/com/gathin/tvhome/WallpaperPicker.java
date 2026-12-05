package com.gathin.tvhome;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Naki OS: the wallpaper picker as a grid of pictures instead of a list of file names. Four columns of 200×112 dp
 * thumbnails on the thick material, «Как в теме» and «Без обоев» first. Thumbnails are decoded on one background
 * thread with inSampleSize down to about 400×225 in RGB_565 (a few hundred KB each), only when their cell is bound,
 * and dropped when the picker closes.
 */
final class WallpaperPicker {
    interface Listener {
        /** null: the theme's own wallpaper; "none": no wallpaper; otherwise the file's name. */
        void picked(String choice);
    }

    static final int COLUMNS = 4;
    static final float THUMB_W_DP = 200f, THUMB_H_DP = 112f;
    /** A cell's ring padding around its thumbnail, and its margin on each side: 16 dp between thumbnails. */
    static final float RING_DP = 4f, MARGIN_DP = 4f;
    /** The decoded thumbnail's size: twice the dp size at density 1, about the size on a 1080p screen. */
    static final int DECODE_W = 400, DECODE_H = 225;

    private final Activity activity;
    private final List<File> images;
    private final List<String> labels;
    private final String current;
    private final Listener listener;
    private final float density;
    private final Dialog dialog;
    private final ExecutorService decoder = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tvhome-thumbs");
        t.setPriority(Thread.MIN_PRIORITY + 1);
        return t;
    });
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Thumbnails by file, decoded once while the picker is open (main thread only). */
    private final Map<File, Bitmap> thumbs = new HashMap<>();
    private boolean closed;

    /**
     * @param images  the theme's wallpapers, in order
     * @param labels  their names (captions.txt or file names), same order
     * @param current the saved choice: null (theme default), "none" or a file name
     */
    WallpaperPicker(Activity activity, List<File> images, List<String> labels, String current, Listener listener) {
        this.activity = activity;
        this.images = images;
        this.labels = labels;
        this.current = current;
        this.listener = listener;
        density = activity.getResources().getDisplayMetrics().density;
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setOnDismissListener(d -> close());
    }

    /** The adapter position of the saved choice: 0 theme default, 1 none, then the pictures. */
    static int currentPosition(List<String> names, String current) {
        if (current == null) return 0;
        if ("none".equals(current)) return 1;
        int i = names.indexOf(current);
        return i < 0 ? 0 : i + 2;
    }

    /** The sample size that brings w×h down to at least DECODE_W×DECODE_H, a power of two. */
    static int thumbSample(int w, int h) {
        int sample = 1;
        while (w / (sample * 2) >= DECODE_W && h / (sample * 2) >= DECODE_H) sample *= 2;
        return sample;
    }

    void show() {
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        panel.setPadding(pad, dp(22), pad, dp(18));
        TextView title = new TextView(activity, null, 0, R.style.SettingsHeading);
        title.setText(R.string.wallpaper_label);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        panel.addView(title);
        RecyclerView grid = new RecyclerView(activity);
        grid.setLayoutManager(new GridLayoutManager(activity, COLUMNS));
        grid.setClipToPadding(false);
        grid.setClipChildren(false);
        grid.setOverScrollMode(View.OVER_SCROLL_NEVER);
        grid.setItemAnimator(null);
        int edge = dp(6);
        grid.setPadding(edge, edge, edge, edge);
        grid.setAdapter(new Adapter());
        LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = dp(10);
        panel.addView(grid, gridLp);

        // Four cells (thumbnail, ring padding, margins), the grid's and the panel's padding: 916 dp, inside 960.
        int cellW = dp(THUMB_W_DP) + 2 * dp(RING_DP) + 2 * dp(MARGIN_DP);
        int width = Math.min(COLUMNS * cellW + 2 * edge + 2 * pad,
                activity.getResources().getDisplayMetrics().widthPixels - dp(16));
        int height = activity.getResources().getDisplayMetrics().heightPixels - dp(64);
        dialog.setContentView(panel, new ViewGroup.LayoutParams(width, height));
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(width, height);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.4f);
            w.setWindowAnimations(0);
        }
        panel.setBackground(new MaterialDrawable(activity, MaterialDrawable.THICK, 24 * density));
        dialog.show();
        int at = currentPosition(names(), current);
        grid.scrollToPosition(at);
        grid.post(() -> {
            RecyclerView.ViewHolder vh = grid.findViewHolderForAdapterPosition(at);
            if (vh != null) vh.itemView.requestFocus();
            else grid.requestFocus();
        });
    }

    private List<String> names() {
        List<String> names = new java.util.ArrayList<>();
        for (File f : images) names.add(f.getName());
        return names;
    }

    private void close() {
        closed = true;
        decoder.shutdownNow();
        thumbs.clear();   // the bitmaps go with the views; nothing else holds them
    }

    private void pick(String choice) {
        dialog.dismiss();
        listener.picked(choice);
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    private final class Holder extends RecyclerView.ViewHolder {
        final ImageView image;
        final TextView word, caption;
        File file;

        Holder(View v, ImageView image, TextView word, TextView caption) {
            super(v);
            this.image = image;
            this.word = word;
            this.caption = caption;
        }
    }

    private final class Adapter extends RecyclerView.Adapter<Holder> {
        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LinearLayout cell = new LinearLayout(activity);
            cell.setOrientation(LinearLayout.VERTICAL);
            int ring = dp(RING_DP);
            cell.setPadding(ring, ring, ring, ring);
            cell.setBackgroundResource(R.drawable.picker_cell_bg);
            cell.setFocusable(true);
            cell.setClickable(true);
            FrameLayout frame = new FrameLayout(activity);
            frame.setBackgroundColor(activity.getColor(R.color.naki_surface));
            float radius = activity.getResources().getDimension(R.dimen.naki_radius_tile);
            frame.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                }
            });
            frame.setClipToOutline(true);
            ImageView image = new ImageView(activity);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            frame.addView(image, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            TextView word = new TextView(activity, null, 0, R.style.SettingsHint);
            word.setGravity(Gravity.CENTER);
            word.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            word.setTextColor(activity.getColor(R.color.naki_text_primary));
            frame.addView(word, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            cell.addView(frame, new LinearLayout.LayoutParams(dp(THUMB_W_DP), dp(THUMB_H_DP)));
            TextView caption = new TextView(activity, null, 0, R.style.SettingsHint);
            caption.setSingleLine(true);
            caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(dp(THUMB_W_DP),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            capLp.topMargin = dp(6);
            cell.addView(caption, capLp);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(MARGIN_DP), dp(MARGIN_DP), dp(MARGIN_DP), dp(MARGIN_DP));
            cell.setLayoutParams(lp);
            Holder h = new Holder(cell, image, word, caption);
            cell.setOnClickListener(v -> {
                int pos = h.getBindingAdapterPosition();
                if (pos == RecyclerView.NO_POSITION) return;
                pick(pos == 0 ? null : pos == 1 ? "none" : images.get(pos - 2).getName());
            });
            cell.setOnFocusChangeListener((v, focused) -> h.caption.setTextColor(activity.getColor(
                    focused ? R.color.naki_text_primary : R.color.naki_text_secondary)));
            return h;
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            h.itemView.setSelected(position == currentPosition(names(), current));
            if (position < 2) {
                h.file = null;
                h.image.setImageDrawable(null);
                h.word.setVisibility(View.VISIBLE);
                h.word.setText(position == 0 ? R.string.wallpaper_theme_default : R.string.wallpaper_none);
                h.caption.setText(position == 0 ? R.string.wallpaper_theme_default : R.string.wallpaper_none);
                h.caption.setVisibility(View.INVISIBLE);   // the word inside says it; keep the row's height
                return;
            }
            File f = images.get(position - 2);
            h.file = f;
            h.word.setVisibility(View.GONE);
            h.caption.setVisibility(View.VISIBLE);
            h.caption.setText(labels.get(position - 2));
            Bitmap known = thumbs.get(f);
            h.image.setImageBitmap(known);
            if (known == null) load(h, f);
        }

        @Override
        public int getItemCount() {
            return images.size() + 2;
        }
    }

    /** Decodes one thumbnail off the main thread and shows it if the cell still shows that file. */
    private void load(Holder h, File f) {
        if (closed) return;
        try {
            decoder.execute(() -> {
                Bitmap b = decode(f);
                main.post(() -> {
                    if (closed || b == null) return;
                    thumbs.put(f, b);
                    if (h.file == f) h.image.setImageBitmap(b);
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // closed meanwhile
        }
    }

    private static Bitmap decode(File f) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            o.inJustDecodeBounds = false;
            o.inSampleSize = thumbSample(o.outWidth, o.outHeight);
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeFile(f.getPath(), o);
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }
}
