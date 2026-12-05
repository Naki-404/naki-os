package dev.naki.link;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * The only screen: the cloud status on top; on the left, linking to Alice (one code for both «Дом с Алисой»
 * and the «Наки» skill); on the right, what to say and the last commands. Built once; updates change only what
 * changed. The only running animations mean something: a pulsing dot while connecting, the code timer.
 * When an account said the code, the cloud asks first, and this screen comes up with the question (Подключить / Отмена).
 */
public final class MainActivity extends Activity {
    private static final long CODE_TTL = 10 * 60 * 1000L;
    private static final int JOURNAL_ROWS = 8;
    private static final int ROW_DP = 34;

    /** In front right now: LinkService brings the screen up for a pairing question only when it is not. */
    static volatile boolean visible;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean renderQueued;
    private final Runnable renderTask = () -> {
        renderQueued = false;
        render();
    };

    private FrameLayout root;
    private View cloudDot, homeDot, dialogDot;
    private TextView cloudPill, homeState, dialogState;
    private ObjectAnimator cloudPulse;
    private TextView title, hint, connectButton, unlinkButton;
    private LinearLayout codeRow, codeHelp;
    /** The code is 4 digits from older clouds, 6 from newer ones (plan 0.1): as many boxes as it has. */
    private static final int MAX_DIGITS = 6;
    private final TextView[] digits = new TextView[MAX_DIGITS];
    private View codeBar;
    private String codeShown;
    private TextView memLine, memState, memButton;
    private View memFill;
    private final Runnable memTick = () -> {
        renderMemory();
        scheduleMemory();
    };
    private LinearLayout journalList;
    private TextView journalEmpty;
    private final List<String> journalShown = new ArrayList<>();
    private View overlay;
    private TextView overlayTitle, overlayBody, overlayAction, overlayCancel;
    private LinearLayout overlayButtons;
    private Runnable overlayRun, overlayCancelRun;
    /** The pairing question on screen (its rid), or null. */
    private String confirmShown;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinkService.start(this);
        getWindow().setBackgroundDrawable(new ColorDrawable(Ui.BG));
        setContentView(build());
        render();
        enter();
        root.post(this::defaultFocus);
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        LinkService.listener = this::queueRender;
        queueRender();
        scheduleMemory();
    }

    @Override
    protected void onPause() {
        visible = false;
        LinkService.listener = null;
        ui.removeCallbacks(renderTask);
        ui.removeCallbacks(memTick);
        renderQueued = false;
        if (cloudPulse != null) {
            cloudPulse.cancel();
            cloudPulse = null;
            cloudDot.setAlpha(1f);
        }
        super.onPause();
    }

    /**
     * Leaving the screen closes it: in the background only the small service stays (the connection and the
     * commands); fonts, views and graphics go back to the TV.
     */
    @Override
    protected void onStop() {
        super.onStop();
        if (!isChangingConfigurations()) finish();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        Ui.release();
    }

    /** Updates arrive from network threads in bursts; draw at most once per 60 ms. */
    private void queueRender() {
        if (renderQueued) return;
        renderQueued = true;
        ui.postDelayed(renderTask, 60);
    }

    /** The user moved the focus with the remote: from then on it stays where they put it. */
    private boolean focusMoved;

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT
                || k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN) focusMoved = true;
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && overlay.getVisibility() == View.VISIBLE) {
            cancelOverlay();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ---- layout ------------------------------------------------------------------------------------------

    private View build() {
        root = new FrameLayout(this);
        // A faint light from above, like the lit edge of the cards, so the black is not flat.
        GradientDrawable glow = new GradientDrawable();
        glow.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        glow.setGradientCenter(0.5f, 0f);
        glow.setGradientRadius(dp(720));
        glow.setColors(new int[]{0x0CFFFFFF, 0x00FFFFFF});
        root.setBackground(glow);

        LinearLayout page = column();
        page.setPadding(dp(48), dp(24), dp(48), dp(24));
        root.addView(page, match());
        page.addView(topBar(), new LinearLayout.LayoutParams(-1, -2));

        LinearLayout body = row();
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, 0, 1);
        blp.topMargin = dp(18);
        page.addView(body, blp);
        body.addView(linkCard(), new LinearLayout.LayoutParams(0, -1, 1.15f));
        LinearLayout right = column();
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, -1, 1f);
        rlp.leftMargin = dp(12);
        body.addView(right, rlp);
        right.addView(phrasesCard(), new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, -2);
        mlp.topMargin = dp(12);
        right.addView(memoryCard(), mlp);
        LinearLayout.LayoutParams jlp = new LinearLayout.LayoutParams(-1, 0, 1);
        jlp.topMargin = dp(12);
        right.addView(journalCard(), jlp);

        root.addView(overlay(), match());
        return root;
    }

    private View topBar() {
        LinearLayout bar = row();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        ImageView mark = new ImageView(this);   // the «Арка» mark on its black squircle
        mark.setImageResource(R.drawable.mark);
        mark.setContentDescription("Naki Link");
        bar.addView(mark, new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout brand = column();
        brand.setPadding(dp(14), 0, 0, 0);
        brand.addView(Ui.text(this, "Naki Link", 19, Ui.TEXT, Ui.sans(this, 600)));
        TextView sub = Ui.text(this, "Алиса управляет телевизором · Naki OS", 13, Ui.TEXT_3, Ui.mono(this, 400));
        sub.setPadding(0, dp(4), 0, 0);
        brand.addView(sub);
        bar.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));

        LinearLayout pill = row();
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(Ui.raised(this, 999));
        pill.setPadding(dp(14), dp(9), dp(16), dp(9));
        cloudDot = Ui.dot(this, Ui.TEXT_3);
        pill.addView(cloudDot);
        cloudPill = Ui.text(this, "", 13, Ui.TEXT_2, Ui.mono(this, 400));
        cloudPill.setPadding(dp(9), 0, 0, 0);
        pill.addView(cloudPill);
        bar.addView(pill);
        return bar;
    }

    private View linkCard() {
        LinearLayout card = cardColumn();
        card.setPadding(dp(28), dp(22), dp(28), dp(22));
        card.addView(eyebrow("Алиса · Яндекс"));
        title = Ui.text(this, "Подключение", 26, Ui.TEXT, Ui.sans(this, 500));
        card.addView(gap(title, 10, 12));

        homeDot = Ui.dot(this, Ui.TEXT_3);
        homeState = Ui.text(this, "", 13, Ui.TEXT_3, Ui.mono(this, 400));
        card.addView(linkRow(homeDot, "«Дом с Алисой»", "Одно устройство «Телевизор»", homeState));
        dialogDot = Ui.dot(this, Ui.TEXT_3);
        dialogState = Ui.text(this, "", 13, Ui.TEXT_3, Ui.mono(this, 400));
        card.addView(linkRow(dialogDot, "Навык «Наки ТВ»", "Приложения, поиск, стрелки, PlayStation", dialogState));

        codeRow = row();
        for (int i = 0; i < MAX_DIGITS; i++) {
            TextView d = Ui.text(this, "", 32, Ui.TEXT, Ui.mono(this, 500));
            d.setGravity(Gravity.CENTER);
            d.setBackground(Ui.raised(this, Ui.R_CTL));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(52), dp(62));
            if (i > 0) lp.leftMargin = dp(10);
            codeRow.addView(d, lp);
            digits[i] = d;
        }
        LinearLayout.LayoutParams cr = new LinearLayout.LayoutParams(-2, -2);
        cr.topMargin = dp(14);
        card.addView(codeRow, cr);
        FrameLayout bar = new FrameLayout(this);
        bar.setBackground(Ui.solid(this, Ui.LINE_STRONG, 1));
        codeBar = new View(this);
        codeBar.setBackground(Ui.solid(this, Ui.TEXT_2, 1));
        codeBar.setPivotX(0);
        bar.addView(codeBar, match());
        LinearLayout.LayoutParams br = new LinearLayout.LayoutParams(dp(52 * 4 + 30), dp(2));
        br.topMargin = dp(12);
        card.addView(bar, br);
        codeHelp = column();
        codeHelp.addView(step("1", "«Дом с Алисой» → «+» → Умный дом → Naki → код"));
        codeHelp.addView(step("2", "«Алиса, запусти навык Наки ТВ» → назовите код"));
        card.addView(gap(codeHelp, 6, 0));

        hint = Ui.text(this, "", 14, Ui.TEXT_2, Ui.sans(this, 400));
        hint.setLineSpacing(dp(4), 1f);
        card.addView(gap(hint, 16, 0));

        card.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1));
        LinearLayout buttons = row();
        connectButton = Ui.button(this, "Подключить", true);
        connectButton.setOnClickListener(v -> LinkService.requestPairCode());
        buttons.addView(connectButton);
        unlinkButton = Ui.button(this, "Отвязать всё", false);
        unlinkButton.setOnClickListener(v -> confirm("Отвязать от Алисы?",
                "Алиса перестанет управлять телевизором — и через «Дом с Алисой», и через навык «Наки ТВ». "
                        + "Удалите телевизор и в приложении «Дом с Алисой». Подключить снова можно в любой момент.",
                "Отвязать", () -> LinkService.unlinkAll(this)));
        LinearLayout.LayoutParams ul = new LinearLayout.LayoutParams(-2, -2);
        ul.leftMargin = dp(12);
        buttons.addView(unlinkButton, ul);
        card.addView(gap(buttons, 12, 0));
        return card;
    }

    private View linkRow(View dot, String title, String sub, TextView state) {
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(8), 0, dp(8));
        r.addView(dot);
        LinearLayout t = column();
        t.setPadding(dp(12), 0, dp(12), 0);
        t.addView(Ui.text(this, title, 16, Ui.TEXT, Ui.sans(this, 500)));
        TextView s = Ui.text(this, sub, 13, Ui.TEXT_3, Ui.sans(this, 400));
        s.setPadding(0, dp(4), 0, 0);
        t.addView(s);
        r.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        r.addView(state);
        return r;
    }

    private View phrasesCard() {
        LinearLayout card = cardColumn();
        card.setPadding(dp(24), dp(18), dp(24), dp(18));
        card.addView(Ui.text(this, "Что сказать", 15, Ui.TEXT, Ui.sans(this, 500)));
        String[][] lines = {
                {"дом", "«Алиса, поставь телевизор на паузу»"},
                {"дом", "«Алиса, громкость телевизора 20»"},
                {"наки", "«Алиса, попроси Наки ТВ найти Дюну»"},
                {"наки", "«Алиса, запусти навык Наки ТВ»"},
        };
        for (String[] l : lines) {
            LinearLayout r = row();
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(0, dp(9), 0, 0);
            TextView tag = Ui.text(this, l[0], 13, Ui.TEXT_3, Ui.mono(this, 400));
            r.addView(tag, new LinearLayout.LayoutParams(dp(48), -2));
            TextView p = Ui.text(this, l[1], 15, Ui.TEXT_2, Ui.sans(this, 400));
            p.setSingleLine(true);
            p.setEllipsize(TextUtils.TruncateAt.END);
            r.addView(p, new LinearLayout.LayoutParams(0, -2, 1));
            card.addView(r);
        }
        return card;
    }

    /** «Память»: what is free, how full zram is, «Очистить» and whether Naki Link cleans by itself. */
    private View memoryCard() {
        LinearLayout card = cardColumn();
        card.setPadding(dp(24), dp(16), dp(24), dp(16));
        LinearLayout top = row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout text = column();
        text.addView(Ui.text(this, "Память", 15, Ui.TEXT, Ui.sans(this, 500)));
        memLine = Ui.text(this, "", 13, Ui.TEXT_2, Ui.mono(this, 400));
        memLine.setPadding(0, dp(5), 0, 0);
        text.addView(memLine);
        top.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        memButton = Ui.button(this, "Очистить", false);
        memButton.setOnClickListener(v -> {
            Memory.startClean(this);
            ui.postDelayed(this::renderMemory, 300);
        });
        top.addView(memButton);
        card.addView(top);

        FrameLayout track = new FrameLayout(this);
        track.setBackground(Ui.solid(this, Ui.LINE_STRONG, 2));
        memFill = new View(this);
        memFill.setPivotX(0);
        memFill.setScaleX(0f);
        track.addView(memFill, match());
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(-1, dp(4));
        tl.topMargin = dp(12);
        card.addView(track, tl);

        memState = Ui.text(this, "", 13, Ui.TEXT_3, Ui.sans(this, 400));
        memState.setSingleLine(true);
        memState.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(gap(memState, 10, 0));
        return card;
    }

    private void scheduleMemory() {
        ui.removeCallbacks(memTick);
        if (visible) ui.postDelayed(memTick, 4000);
    }

    private void renderMemory() {
        if (memLine == null) return;
        long[] m = Memory.read();
        int used = Memory.swapUsed(m);
        Ui.swap(memLine, "свободно " + Memory.mb(m[0]) + (used >= 0 ? " · сжатая " + used + " %" : ""));
        if (used >= 0) {
            int color = used >= 95 ? Ui.CRIT : used >= 80 ? Ui.WARN : Ui.OK;
            memFill.setBackground(Ui.solid(this, color, 2));
            memFill.animate().scaleX(used / 100f).setDuration(Ui.T_ENTER * 2).setInterpolator(Ui.EASE).start();
        }
        String last = Memory.lastResult;
        boolean approved = SelfAdb.approved(this);
        String st;
        if (Memory.busy()) st = approved ? "Закрываю приложения в фоне…"
                : "Ответьте на вопрос на экране: «Всегда разрешать» → «Разрешить»";
        else if (approved) st = "Автоочистка включена" + (last != null ? " · " + last : "");
        else if (last != null) st = last;
        else st = "Нажмите «Очистить» и разрешите отладку — дальше я чищу сама";
        Ui.swap(memState, st);
    }

    private View journalCard() {
        LinearLayout card = cardColumn();
        card.setPadding(dp(24), dp(18), dp(24), dp(18));
        card.addView(Ui.text(this, "Последние команды", 15, Ui.TEXT, Ui.sans(this, 500)));
        journalEmpty = Ui.text(this, "Пока тихо.", 13, Ui.TEXT_3, Ui.sans(this, 400));
        card.addView(gap(journalEmpty, 12, 0));
        journalList = column();
        card.addView(gap(journalList, 8, 0), new LinearLayout.LayoutParams(-1, 0, 1));
        // Rows have one fixed height, so the list shows exactly as many whole rows as fit.
        journalList.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (b - t != ob - ot) queueRender();
        });
        return card;
    }

    private View overlay() {
        FrameLayout o = new FrameLayout(this);
        o.setBackgroundColor(Ui.SCRIM);
        o.setClickable(true);
        LinearLayout card = cardColumn();
        card.setBackground(Ui.edged(this, Ui.SHEET_TOP, Ui.SHEET_BOTTOM, Ui.R_CARD));
        card.setPadding(dp(30), dp(26), dp(30), dp(26));
        overlayTitle = Ui.text(this, "", 22, Ui.TEXT, Ui.sans(this, 600));
        card.addView(overlayTitle);
        overlayBody = Ui.text(this, "", 15, Ui.TEXT_2, Ui.sans(this, 400));
        overlayBody.setLineSpacing(dp(4), 1f);
        card.addView(gap(overlayBody, 12, 0));
        overlayButtons = row();
        overlayCancel = Ui.button(this, "Отмена", true);
        overlayCancel.setOnClickListener(v -> cancelOverlay());
        overlayAction = Ui.button(this, "", false);
        overlayAction.setOnClickListener(v -> {
            Runnable r = overlayRun;
            closeOverlay();
            if (r != null) r.run();
        });
        card.addView(gap(overlayButtons, 24, 0));
        o.addView(card, new FrameLayout.LayoutParams(dp(540), -2, Gravity.CENTER));
        o.setVisibility(View.GONE);
        overlay = o;
        return o;
    }

    // ---- state -------------------------------------------------------------------------------------------

    private void render() {
        String cs = LinkService.cloudState;
        boolean online = "online".equals(cs);
        if (online) cloud(Ui.OK, false, "Облако · на связи");
        else if ("offline".equals(cs)) cloud(Ui.CRIT, false, "Облако · нет сети");
        else cloud(Ui.TEXT_3, true, "Облако · подключаюсь");

        boolean home = LinkService.homeLinked, dialog = LinkService.dialogLinked;
        Ui.tint(homeDot, home ? Ui.OK : Ui.TEXT_3);
        Ui.swap(homeState, home ? "подключён" : "нет");
        homeState.setTextColor(home ? Ui.OK : Ui.TEXT_3);
        Ui.tint(dialogDot, dialog ? Ui.OK : Ui.TEXT_3);
        Ui.swap(dialogState, dialog ? "подключён" : "нет");
        dialogState.setTextColor(dialog ? Ui.OK : Ui.TEXT_3);

        renderConfirm();
        boolean valid = codeValid();
        Ui.show(codeRow, valid);
        Ui.show((View) codeBar.getParent(), valid);
        Ui.show(codeHelp, valid);
        Ui.show(title, !valid);   // the code needs the room
        if (valid && !LinkService.cloudCode.equals(codeShown)) {
            codeShown = LinkService.cloudCode;
            int n = codeShown.length();
            View barFrame = (View) codeBar.getParent();
            barFrame.getLayoutParams().width = dp(52 * n + 10 * (n - 1));
            barFrame.requestLayout();
            for (int i = 0; i < MAX_DIGITS; i++) {
                TextView d = digits[i];
                d.setVisibility(i < n ? View.VISIBLE : View.GONE);
                if (i >= n) continue;
                d.setText(String.valueOf(codeShown.charAt(i)));
                d.setAlpha(0f);
                d.setTranslationY(dp(12));
                d.animate().alpha(1f).translationY(0).setStartDelay(i * 60L).setDuration(Ui.T_ENTER)
                        .setInterpolator(Ui.EASE).start();
            }
            long left = LinkService.cloudCodeUntil - System.currentTimeMillis();
            codeBar.animate().cancel();
            codeBar.setScaleX(Math.min(1f, left / (float) CODE_TTL));
            codeBar.animate().scaleX(0f).setDuration(Math.max(0, left)).setInterpolator(new LinearInterpolator()).start();
            ui.postDelayed(this::queueRender, Math.max(0, left) + 200);   // hide it when it runs out
        }
        if (!valid) codeShown = null;

        String h;
        String error = LinkService.pairError;
        if (valid) h = "";
        else if (error != null && online) h = "Код не выдан: " + error;
        else if (!online) h = "Нет связи с облаком. Как только появится интернет, телевизор подключится сам.";
        else if (home && dialog) h = "Всё подключено. Для другого аккаунта Яндекса нажмите «Подключить» ещё раз.";
        else if (home || dialog) h = "Можно подключить и второй способ: нажмите «Подключить» — появится код.";
        else h = "Нажмите «Подключить» — появится код. Он подходит и для «Дома с Алисой», и для навыка «Наки ТВ».";
        Ui.swap(hint, h);
        hint.setTextColor(error != null && !valid && online ? Ui.WARN : Ui.TEXT_2);
        Ui.show(hint, !h.isEmpty());
        connectButton.setText(valid ? "Новый код" : "Подключить");
        Ui.show(connectButton, online);
        Ui.show(unlinkButton, home || dialog);

        renderJournal();
        renderMemory();
        View f = getCurrentFocus();
        if (overlay.getVisibility() != View.VISIBLE
                && (!focusMoved || f == null || f.getVisibility() != View.VISIBLE)) defaultFocus();
    }

    private void cloud(int color, boolean pulse, String text) {
        Ui.tint(cloudDot, color);
        Ui.swap(cloudPill, text);
        if (pulse && cloudPulse == null) {
            cloudPulse = ObjectAnimator.ofFloat(cloudDot, View.ALPHA, 1f, 0.3f);
            cloudPulse.setDuration(900);
            cloudPulse.setRepeatMode(ValueAnimator.REVERSE);
            cloudPulse.setRepeatCount(ValueAnimator.INFINITE);
            cloudPulse.start();
        } else if (!pulse && cloudPulse != null) {
            cloudPulse.cancel();
            cloudPulse = null;
            cloudDot.setAlpha(1f);
        }
    }

    private boolean codeValid() {
        String c = LinkService.cloudCode;
        return c != null && c.matches("[0-9]{4,6}") && System.currentTimeMillis() < LinkService.cloudCodeUntil;
    }

    private void renderJournal() {
        List<String> all;
        synchronized (LinkService.journal) {
            all = new ArrayList<>(LinkService.journal);
        }
        int room = journalList.getHeight() - journalList.getPaddingTop();
        int fit = room > 0 ? Math.max(1, Math.min(JOURNAL_ROWS, room / dp(ROW_DP))) : JOURNAL_ROWS;
        List<String> last = all.subList(Math.max(0, all.size() - fit), all.size());
        if (last.equals(journalShown) && journalList.getChildCount() == last.size()) return;
        // rows that were not on screen yet slide in; the rest just move
        int fresh = 0;
        while (fresh < last.size() && !journalShown.contains(last.get(last.size() - 1 - fresh))) fresh++;
        boolean first = journalShown.isEmpty() && journalList.getChildCount() == 0;
        journalShown.clear();
        journalShown.addAll(last);
        journalList.removeAllViews();
        for (int i = last.size() - 1, k = 0; i >= 0; i--, k++) {
            View row = journalRow(last.get(i), k == 0);
            journalList.addView(row, new LinearLayout.LayoutParams(-1, dp(ROW_DP)));
            if (!first && k < fresh) {
                row.setAlpha(0f);
                row.setTranslationX(-dp(10));
                row.animate().alpha(1f).translationX(0).setStartDelay(k * 60L).setDuration(Ui.T_ENTER * 2)
                        .setInterpolator(Ui.EASE).start();
            }
        }
        Ui.show(journalEmpty, last.isEmpty());
    }

    /** "HH:mm:ss  [alice volume_set] Громкость 20." → time · source · text. */
    private View journalRow(String line, boolean newest) {
        String time = line.length() >= 8 ? line.substring(0, 5) : "";
        String rest = line.length() > 10 ? line.substring(10) : line;
        String tag = "Naki";
        if (rest.startsWith("[naki ") || rest.startsWith("[search") || rest.startsWith("[play_first")) tag = "Наки";
        else if (rest.startsWith("[alice ")) tag = "Дом";
        else if (rest.startsWith("Наки:")) {
            tag = "Наки";
            rest = rest.substring(5).trim();
        } else if (rest.startsWith("Умный дом:")) {
            tag = "Дом";
            rest = rest.substring(10).trim();
        }
        int close = rest.startsWith("[") ? rest.indexOf("] ") : -1;
        if (close > 0) rest = rest.substring(close + 2);
        LinearLayout row = row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(Ui.text(this, time, 13, Ui.TEXT_3, Ui.mono(this, 400)), new LinearLayout.LayoutParams(dp(52), -2));
        TextView g = Ui.text(this, tag, 13, Ui.TEXT_2, Ui.mono(this, 400));
        g.setBackground(Ui.solid(this, Ui.RAISED_2, Ui.R_TAG));
        g.setPadding(dp(7), dp(3), dp(7), dp(3));
        row.addView(g);
        TextView x = Ui.text(this, rest, 14, newest ? Ui.TEXT : Ui.TEXT_2, Ui.sans(this, 400));
        x.setSingleLine(true);
        x.setEllipsize(TextUtils.TruncateAt.END);
        x.setPadding(dp(10), 0, 0, 0);
        row.addView(x, new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }

    // ---- actions ------------------------------------------------------------------------------------------

    /** A destructive question: «Отмена» first and focused, the action in red. */
    private void confirm(String title, String body, String action, Runnable run) {
        ask(title, body, action, true, run, null);
    }

    /**
     * The pairing question from the cloud: «Подключить» first and focused, «Отмена» (and Back) says no. It goes away
     * by itself when its 120 s run out (the cloud has given up by then) or another question replaces it.
     */
    private void renderConfirm() {
        String rid = LinkService.confirmRid;
        boolean live = rid != null && System.currentTimeMillis() < LinkService.confirmUntil;
        if (live && !rid.equals(confirmShown)) {
            confirmShown = rid;
            String via = LinkService.viaName(LinkService.confirmVia);
            ask("Подключить к Алисе: " + via + "?",
                    "Кто-то только что назвал код с этого экрана. Подключите, если это вы: Алиса сможет управлять "
                            + "телевизором через " + via + ". Если нет — «Отмена».",
                    "Подключить", false, () -> LinkService.answerConfirm(rid, true), () -> LinkService.answerConfirm(rid, false));
            ui.postDelayed(this::queueRender, Math.max(0, LinkService.confirmUntil - System.currentTimeMillis()) + 200);
        } else if (!live && confirmShown != null) {
            confirmShown = null;
            if (overlay.getVisibility() == View.VISIBLE) closeOverlay();
        }
    }

    private void ask(String title, String body, String action, boolean danger, Runnable run, Runnable cancel) {
        overlayTitle.setText(title);
        overlayBody.setText(body);
        overlayAction.setText(action);
        overlayAction.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {android.R.attr.state_pressed}, {}},
                danger ? new int[]{0xFFC51C23, 0xFFC51C23, Ui.CRIT} : new int[]{Ui.BTN_TEXT, Ui.BTN_TEXT, Ui.TEXT}));
        overlayRun = run;
        overlayCancelRun = cancel;
        overlayButtons.removeAllViews();
        TextView first = danger ? overlayCancel : overlayAction, second = danger ? overlayAction : overlayCancel;
        overlayButtons.addView(first);
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(-2, -2);
        al.leftMargin = dp(12);
        overlayButtons.addView(second, al);
        overlay.animate().cancel();
        overlay.setVisibility(View.VISIBLE);
        overlay.setAlpha(0f);
        overlay.animate().alpha(1f).setDuration(Ui.T_MENU).setInterpolator(Ui.EASE).start();
        View card = ((ViewGroup) overlay).getChildAt(0);
        card.setScaleX(0.96f);
        card.setScaleY(0.96f);
        card.animate().scaleX(1f).scaleY(1f).setDuration(Ui.T_ENTER).setInterpolator(Ui.EASE).start();
        first.requestFocus();
    }

    /** «Отмена» or Back: the question's own answer to no, if it has one. */
    private void cancelOverlay() {
        Runnable r = overlayCancelRun;
        closeOverlay();
        if (r != null) r.run();
    }

    private void closeOverlay() {
        overlayRun = null;
        overlayCancelRun = null;
        overlay.animate().alpha(0f).setDuration(Ui.T_FAST).withEndAction(() -> {
            overlay.setVisibility(View.GONE);
            defaultFocus();
        }).start();
    }

    private void defaultFocus() {
        for (View v : new View[]{connectButton, unlinkButton}) {
            if (v.getVisibility() == View.VISIBLE) {
                if (!v.isFocused()) v.requestFocus();
                return;
            }
        }
    }

    private void enter() {
        ViewGroup page = (ViewGroup) root.getChildAt(0);
        Ui.rise(page.getChildAt(0), 0);
        ViewGroup body = (ViewGroup) page.getChildAt(1);
        Ui.rise(body.getChildAt(0), 60);
        ViewGroup right = (ViewGroup) body.getChildAt(1);
        for (int i = 0; i < right.getChildCount(); i++) Ui.rise(right.getChildAt(i), 120 + 60L * i);
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private TextView eyebrow(String s) {
        return Ui.text(this, s, 13, Ui.TEXT_3, Ui.mono(this, 400));
    }

    private View step(String n, String s) {
        LinearLayout r = row();
        r.setPadding(0, dp(6), 0, 0);
        TextView num = Ui.text(this, n, 13, Ui.TEXT_3, Ui.mono(this, 400));
        num.setPadding(0, dp(2), 0, 0);
        r.addView(num, new LinearLayout.LayoutParams(dp(22), -2));
        TextView t = Ui.text(this, s, 14, Ui.TEXT_2, Ui.sans(this, 400));
        t.setLineSpacing(dp(3), 1f);
        r.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        return r;
    }

    private LinearLayout cardColumn() {
        LinearLayout c = column();
        c.setBackground(Ui.card(this));
        c.setPadding(dp(28), dp(24), dp(28), dp(24));
        return c;
    }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(-1, -1);
    }

    private <V extends View> V gap(V v, int topDp, int bottomDp) {
        v.setPadding(v.getPaddingLeft(), v.getPaddingTop() + dp(topDp), v.getPaddingRight(), v.getPaddingBottom() + dp(bottomDp));
        return v;
    }

    private int dp(int v) {
        return Ui.dp(this, v);
    }
}
