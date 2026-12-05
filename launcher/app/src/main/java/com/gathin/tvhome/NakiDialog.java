package com.gathin.tvhome;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Naki OS: the settings dialogs, in place of AlertDialog.Builder (whose system theme brought its own colours and
 * fonts): a thick-material panel (MaterialDrawable, radius 24) with a title, an optional message, a list of choices
 * (the current one 20 % white) and buttons, all as 48dp settings rows with the white focus. Back closes it.
 */
final class NakiDialog {
    private final Activity activity;
    private final Dialog dialog;
    private final LinearLayout panel, list, buttons;
    private final float density;
    private final List<View> rows = new ArrayList<>();
    private View preferred;

    NakiDialog(Activity activity, CharSequence title) {
        this.activity = activity;
        density = activity.getResources().getDisplayMetrics().density;
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(24);
        panel.setPadding(pad, dp(22), pad, dp(20));
        TextView heading = new TextView(activity, null, 0, R.style.SettingsHeading);
        heading.setText(title);
        heading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        panel.addView(heading, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.addView(list);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        panel.addView(scroll, scrollLp);
        buttons = new LinearLayout(activity);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams buttonsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonsLp.topMargin = dp(16);
        panel.addView(buttons, buttonsLp);
        buttons.setVisibility(View.GONE);
    }

    /** A line of text under the title. */
    NakiDialog message(CharSequence text) {
        TextView t = new TextView(activity, null, 0, R.style.SettingsHint);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(4);
        list.addView(t, lp);
        return this;
    }

    /** A choice row: OK closes the dialog, then runs the action. The current one is marked and focused first. */
    NakiDialog choice(CharSequence label, boolean current, Runnable action) {
        TextView row = row(label, action);
        row.setSelected(current);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = list.getChildCount() == 0 ? dp(16) : dp(6);
        list.addView(row, lp);
        if (current) preferred = row;
        return this;
    }

    /** A button along the bottom; the first one added is focused when there are no choices. */
    NakiDialog button(CharSequence label, Runnable action) {
        TextView b = row(label, action);
        b.setGravity(android.view.Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        if (buttons.getChildCount() > 0) lp.setMarginStart(dp(10));
        buttons.addView(b, lp);
        buttons.setVisibility(View.VISIBLE);
        return this;
    }

    private TextView row(CharSequence label, Runnable action) {
        TextView row = new TextView(activity, null, 0, R.style.SettingsRow);
        row.setText(label);
        row.setFocusable(true);
        row.setClickable(true);
        row.setOnClickListener(v -> {
            dialog.dismiss();
            if (action != null) action.run();
        });
        rows.add(row);
        return row;
    }

    void show() {
        int width = Math.min(dp(560), activity.getResources().getDisplayMetrics().widthPixels - dp(96));
        dialog.setContentView(panel, new ViewGroup.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT));
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
            // A plain dim behind, no blur: the material already carries the wallpaper.
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.4f);
            w.setWindowAnimations(0);
        }
        // Set after the window exists: MaterialDrawable maps the wallpaper to where the panel is on screen.
        panel.setBackground(new MaterialDrawable(activity, MaterialDrawable.THICK, 24 * density));
        // Long lists stop short of the screen's edges and scroll inside the panel.
        int maxH = activity.getResources().getDisplayMetrics().heightPixels - dp(96);
        panel.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
        if (panel.getMeasuredHeight() >= maxH && w != null) w.setLayout(width, maxH);
        View first = preferred != null ? preferred : !rows.isEmpty() ? rows.get(0) : null;
        dialog.show();
        if (first != null) first.requestFocus();
    }

    private int dp(float v) {
        return Math.round(v * density);
    }
}
