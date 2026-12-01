package dev.naki.link;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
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

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * The only screen, in the Naki look: a status bar on top, Matter (pairing, rename helper, devices) on the left,
 * the «Наки» skill and the command journal on the right. Built once; updates change only what changed, and the
 * only running animations are the ones that mean something (a pulsing dot while waiting, the code timer).
 */
public final class MainActivity extends Activity {
    private static final long CODE_TTL = 10 * 60 * 1000L;
    private static final int JOURNAL_ROWS = 6;
    private static final int ROW_DP = 34;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean renderQueued;
    private final Runnable renderTask = () -> {
        renderQueued = false;
        render();
    };

    private FrameLayout root;
    // top bar
    private View matterDot, nakiDot;
    private TextView matterPill, nakiPill;
    private ObjectAnimator matterPulse, nakiPulse;
    // hero card: one of four states
    private View starting, pairing, linked, rename;
    private View scanTrack, scanGlow;
    private ObjectAnimator scan;
    private TextView startingNote, pairTitle, pairCode, pairNote, figure, figureLabel, moreText, moreCode,
            renameHint, renameName;
    private ImageView pairQr, moreQr;
    private View more;
    private TextView renameButton, resetButton;
    // devices
    private View devicesCard, phrases;
    private Flow chips;
    private TextView devicesCount;
    private String chipsShown = "";
    // «Наки»
    private TextView nakiState, nakiText, nakiButton;
    private LinearLayout codeRow;
    private final TextView[] digits = new TextView[4];
    private View codeBar;
    private String codeShown;
    // journal
    private LinearLayout journalList;
    private TextView journalEmpty;
    private final List<String> journalShown = new ArrayList<>();
    // confirm overlay
    private View overlay;
    private TextView overlayTitle, overlayBody, overlayAction, overlayCancel;
    private Runnable overlayRun;

    private String qrBitsShown, moreBitsShown;
    private int doneShown = -1, totalShown = -1;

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
        LinkService.listener = this::queueRender;
        queueRender();
    }

    @Override
    protected void onPause() {
        LinkService.listener = null;
        ui.removeCallbacks(renderTask);
        renderQueued = false;
        stopLoops();
        super.onPause();
    }

    /** Updates arrive from the bridge thread in bursts; draw at most once per 60 ms. */
    private void queueRender() {
        if (renderQueued) return;
        renderQueued = true;
        ui.postDelayed(renderTask, 60);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && overlay.getVisibility() == View.VISIBLE) {
            closeOverlay();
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

        LinearLayout left = column();
        body.addView(left, new LinearLayout.LayoutParams(0, -1, 1.22f));
        left.addView(hero(), new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, -2);
        dlp.topMargin = dp(12);
        devicesCard = devicesCard();
        left.addView(devicesCard, dlp);

        LinearLayout right = column();
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, -1, 1f);
        rlp.leftMargin = dp(12);
        body.addView(right, rlp);
        right.addView(nakiCard(), new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams jlp = new LinearLayout.LayoutParams(-1, 0, 1);
        jlp.topMargin = dp(12);
        right.addView(journalCard(), jlp);

        root.addView(overlay(), match());
        return root;
    }

    private View topBar() {
        LinearLayout bar = row();
        bar.setGravity(Gravity.CENTER_VERTICAL);

        TextView mark = Ui.text(this, "N", 17, Ui.BTN_TEXT, Ui.sans(this, 700));
        mark.setGravity(Gravity.CENTER);
        mark.setBackground(Ui.primary(this, 9));
        bar.addView(mark, new LinearLayout.LayoutParams(dp(34), dp(34)));

        LinearLayout brand = column();
        brand.setPadding(dp(12), 0, 0, 0);
        TextView name = Ui.text(this, "Naki Link", 19, Ui.TEXT, Ui.sans(this, 600));
        name.setLetterSpacing(-0.01f);
        brand.addView(name);
        TextView sub = Ui.text(this, "голос для телевизора · Naki OS", 12, Ui.TEXT_3, Ui.mono(this, 400));
        sub.setPadding(0, dp(4), 0, 0);
        brand.addView(sub);
        bar.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));

        matterDot = Ui.dot(this, Ui.WARN);
        matterPill = pill(matterDot);
        bar.addView((View) matterPill.getParent());
        nakiDot = Ui.dot(this, Ui.TEXT_3);
        nakiPill = pill(nakiDot);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
        p.leftMargin = dp(10);
        bar.addView((View) nakiPill.getParent(), p);
        return bar;
    }

    private TextView pill(View dot) {
        LinearLayout pill = row();
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(Ui.raised(this, 999));
        pill.setPadding(dp(14), dp(9), dp(16), dp(9));
        pill.addView(dot);
        TextView t = Ui.text(this, "", 13, Ui.TEXT_2, Ui.mono(this, 400));
        t.setPadding(dp(9), 0, 0, 0);
        pill.addView(t);
        return t;
    }

    private View hero() {
        LinearLayout card = cardColumn();
        card.setPadding(dp(26), dp(20), dp(26), dp(20));
        FrameLayout states = new FrameLayout(this);
        card.addView(states, new LinearLayout.LayoutParams(-1, 0, 1));

        // starting
        LinearLayout s = column();
        s.addView(eyebrow("Matter · Дом с Алисой"));
        s.addView(gap(Ui.text(this, "Запускаю мост", 26, Ui.TEXT, Ui.sans(this, 500)), 14, 0));
        startingNote = Ui.text(this, "", 15, Ui.TEXT_2, Ui.sans(this, 400));
        s.addView(gap(startingNote, 10, 0));
        FrameLayout track = new FrameLayout(this);
        track.setBackground(Ui.solid(this, Ui.LINE_STRONG, 1));
        scanGlow = new View(this);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{0x00F2F2F4, 0xCCF2F2F4, 0x00F2F2F4});
        scanGlow.setBackground(g);
        track.addView(scanGlow, new FrameLayout.LayoutParams(dp(120), -1));
        scanTrack = track;
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(-1, dp(2));
        tl.topMargin = dp(26);
        s.addView(track, tl);
        s.addView(gap(Ui.text(this, "При первом запуске это занимает до минуты.", 13, Ui.TEXT_3, Ui.sans(this, 400)), 14, 0));
        starting = s;
        states.addView(s, match());

        // pairing: steps and the code on the left, QR on the right
        LinearLayout p = row();
        LinearLayout steps = column();
        steps.addView(eyebrow("Matter · Дом с Алисой"));
        pairTitle = Ui.text(this, "Подключите к Алисе", 26, Ui.TEXT, Ui.sans(this, 500));
        steps.addView(gap(pairTitle, 14, 6));
        steps.addView(step("01", "Телефон — в той же Wi-Fi сети, что телевизор и Станция."));
        steps.addView(step("02", "«Дом с Алисой» → «+» → «Устройство умного дома» → Matter."));
        steps.addView(step("03", "Отсканируйте QR-код или введите код вручную:"));
        pairCode = Ui.text(this, "", 30, Ui.TEXT, Ui.mono(this, 400));
        pairCode.setLetterSpacing(0.06f);
        steps.addView(gap(pairCode, 12, 0));
        pairNote = Ui.text(this, "Поиск дольше минуты — выньте шнур Станции на 10 секунд и попробуйте снова.", 13, Ui.TEXT_3, Ui.sans(this, 400));
        pairNote.setLineSpacing(dp(3), 1f);
        steps.addView(gap(pairNote, 14, 0));
        p.addView(steps, new LinearLayout.LayoutParams(0, -2, 1));
        pairQr = qrView();
        LinearLayout.LayoutParams ql = new LinearLayout.LayoutParams(dp(196), dp(196));
        ql.leftMargin = dp(24);
        ql.topMargin = dp(4);
        p.addView(pairQr, ql);
        pairing = p;
        states.addView(p, match());

        // linked: the count, phrases to try, and a second node still waiting (if any)
        LinearLayout l = column();
        l.addView(eyebrow("Matter · Дом с Алисой"));
        LinearLayout fig = row();
        fig.setGravity(Gravity.BOTTOM);
        figure = Ui.text(this, "", 48, Ui.TEXT, Ui.sans(this, 200));
        figure.setIncludeFontPadding(true);
        figure.setLetterSpacing(-0.02f);
        fig.addView(figure);
        figureLabel = Ui.text(this, "", 15, Ui.TEXT_2, Ui.sans(this, 400));
        figureLabel.setPadding(dp(14), 0, 0, dp(10));
        fig.addView(figureLabel);
        l.addView(gap(fig, 2, 0));
        LinearLayout ph = column();
        ph.addView(gap(Ui.text(this, "попробуйте", 12, Ui.TEXT_3, Ui.mono(this, 400)), 12, 6));
        ph.addView(phrase("«Алиса, включи Кинопоиск»  ·  «Алиса, пауза»"));
        ph.addView(phrase("«Алиса, громче»  ·  «Алиса, выключи телевизор»"));
        phrases = ph;
        l.addView(ph);
        LinearLayout m = row();
        m.setGravity(Gravity.CENTER_VERTICAL);
        m.setBackground(Ui.raised(this, Ui.R_CTL));
        m.setPadding(dp(8), dp(8), dp(16), dp(8));
        moreQr = qrView();
        moreQr.setPadding(dp(6), dp(6), dp(6), dp(6));
        m.addView(moreQr, new LinearLayout.LayoutParams(dp(84), dp(84)));
        LinearLayout mt = column();
        mt.setPadding(dp(16), 0, 0, 0);
        moreText = Ui.text(this, "", 13, Ui.TEXT_2, Ui.sans(this, 400));
        moreText.setLineSpacing(dp(3), 1f);
        mt.addView(moreText);
        moreCode = Ui.text(this, "", 18, Ui.TEXT, Ui.mono(this, 400));
        mt.addView(gap(moreCode, 6, 0));
        m.addView(mt, new LinearLayout.LayoutParams(0, -2, 1));
        more = m;
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(-1, -2);
        ml.topMargin = dp(12);
        l.addView(m, ml);
        linked = l;
        states.addView(l, match());

        // rename helper
        LinearLayout r = column();
        LinearLayout rh = row();
        rh.setGravity(Gravity.CENTER_VERTICAL);
        rh.addView(Ui.dot(this, Ui.WARN));
        TextView re = Ui.text(this, "режим переименования", 12, Ui.WARN, Ui.mono(this, 400));
        re.setPadding(dp(8), 0, 0, 0);
        rh.addView(re);
        r.addView(rh);
        renameHint = Ui.text(this, "", 15, Ui.TEXT_2, Ui.sans(this, 400));
        r.addView(gap(renameHint, 14, 0));
        renameName = Ui.text(this, "", 36, Ui.TEXT, Ui.sans(this, 500));
        renameName.setIncludeFontPadding(true);
        renameName.setSingleLine(true);
        renameName.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(gap(renameName, 6, 0));
        TextView how = Ui.text(this,
                "Нажимайте розетки по одной — здесь появится имя. Затем: розетка → ⚙ → «Название».",
                13, Ui.TEXT_3, Ui.sans(this, 400));
        how.setLineSpacing(dp(4), 1f);
        r.addView(gap(how, 14, 0));
        rename = r;
        states.addView(r, match());

        return card;
    }

    private View devicesCard() {
        LinearLayout card = cardColumn();
        card.setPadding(dp(24), dp(16), dp(24), dp(18));
        LinearLayout head = row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout title = column();
        title.addView(Ui.text(this, "Устройства", 15, Ui.TEXT, Ui.sans(this, 500)));
        devicesCount = Ui.text(this, "", 12, Ui.TEXT_3, Ui.mono(this, 400));
        title.addView(gap(devicesCount, 5, 0));
        head.addView(title, new LinearLayout.LayoutParams(-2, -2));
        head.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        renameButton = Ui.button(this, "Переименовать", true);
        renameButton.setOnClickListener(v -> toggleRename());
        head.addView(renameButton);
        resetButton = Ui.button(this, "Отвязать", false);
        resetButton.setOnClickListener(v -> confirm("Отвязать Naki Link?",
                "Все устройства пропадут из «Дома с Алисой». Подключить снова можно по новому QR-коду. "
                        + "Удалите их и в приложении «Дом с Алисой».",
                "Отвязать", LinkService::reset));
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-2, -2);
        bl.leftMargin = dp(10);
        head.addView(resetButton, bl);
        card.addView(head);
        chips = new Flow(this, dp(6), dp(6));
        card.addView(gap(chips, 12, 0), new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    private View nakiCard() {
        LinearLayout card = cardColumn();
        card.addView(eyebrow("навык Алисы"));
        LinearLayout head = row();
        head.setGravity(Gravity.BOTTOM);
        head.addView(Ui.text(this, "«Наки»", 24, Ui.TEXT, Ui.sans(this, 500)));
        nakiState = Ui.text(this, "", 13, Ui.TEXT_3, Ui.mono(this, 400));
        nakiState.setPadding(dp(14), 0, 0, dp(3));
        head.addView(nakiState);
        card.addView(gap(head, 10, 0));

        codeRow = row();
        for (int i = 0; i < 4; i++) {
            TextView d = Ui.text(this, "", 34, Ui.TEXT, Ui.mono(this, 500));
            d.setGravity(Gravity.CENTER);
            d.setBackground(Ui.raised(this, Ui.R_CTL));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(58), dp(70));
            if (i > 0) lp.leftMargin = dp(10);
            codeRow.addView(d, lp);
            digits[i] = d;
        }
        LinearLayout.LayoutParams cr = new LinearLayout.LayoutParams(-2, -2);
        cr.topMargin = dp(16);
        card.addView(codeRow, cr);
        FrameLayout bar = new FrameLayout(this);
        bar.setBackground(Ui.solid(this, Ui.LINE_STRONG, 1));
        codeBar = new View(this);
        codeBar.setBackground(Ui.solid(this, Ui.TEXT_2, 1));
        codeBar.setPivotX(0);
        bar.addView(codeBar, match());
        LinearLayout.LayoutParams br = new LinearLayout.LayoutParams(dp(58 * 4 + 30), dp(2));
        br.topMargin = dp(12);
        card.addView(bar, br);

        nakiText = Ui.text(this, "", 14, Ui.TEXT_2, Ui.sans(this, 400));
        nakiText.setLineSpacing(dp(4), 1f);
        card.addView(gap(nakiText, 14, 0));
        nakiButton = Ui.button(this, "Подключить Наки", true);
        nakiButton.setOnClickListener(v -> {
            if (LinkService.cloudLinked) {
                confirm("Отвязать «Наки»?",
                        "Алиса перестанет управлять телевизором через навык «Наки». Подключить снова можно в любой момент.",
                        "Отвязать", () -> LinkService.unlinkCloud(this));
            } else {
                LinkService.requestPairCode();
            }
        });
        LinearLayout.LayoutParams nb = new LinearLayout.LayoutParams(-2, -2);
        nb.topMargin = dp(16);
        card.addView(nakiButton, nb);
        return card;
    }

    private View journalCard() {
        LinearLayout card = cardColumn();
        card.setPadding(dp(24), dp(18), dp(24), dp(18));
        card.addView(Ui.text(this, "Последние команды", 15, Ui.TEXT, Ui.sans(this, 500)));
        journalEmpty = Ui.text(this, "Пока тихо. Скажите Станции: «Алиса, включи Кинопоиск».", 13, Ui.TEXT_3, Ui.sans(this, 400));
        journalEmpty.setLineSpacing(dp(3), 1f);
        card.addView(gap(journalEmpty, 12, 0));
        journalList = column();
        card.addView(gap(journalList, 8, 0), new LinearLayout.LayoutParams(-1, 0, 1));
        // Rows have one fixed height, so the list shows exactly as many whole rows as fit; when its height
        // changes (the «Наки» card above grew or shrank), it is filled again.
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
        card.setBackground(Ui.edged(this, 0xFF17171B, 0xFF111114, Ui.R_CARD));
        card.setPadding(dp(30), dp(26), dp(30), dp(26));
        overlayTitle = Ui.text(this, "", 22, Ui.TEXT, Ui.sans(this, 600));
        card.addView(overlayTitle);
        overlayBody = Ui.text(this, "", 15, Ui.TEXT_2, Ui.sans(this, 400));
        overlayBody.setLineSpacing(dp(4), 1f);
        card.addView(gap(overlayBody, 12, 0));
        LinearLayout b = row();
        overlayCancel = Ui.button(this, "Отмена", true);
        overlayCancel.setOnClickListener(v -> closeOverlay());
        b.addView(overlayCancel);
        overlayAction = Ui.button(this, "", false);
        overlayAction.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}}, new int[]{0xFFC51C23, Ui.CRIT}));
        overlayAction.setOnClickListener(v -> {
            Runnable r = overlayRun;
            closeOverlay();
            if (r != null) r.run();
        });
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(-2, -2);
        al.leftMargin = dp(12);
        b.addView(overlayAction, al);
        card.addView(gap(b, 24, 0));
        o.addView(card, new FrameLayout.LayoutParams(dp(540), -2, Gravity.CENTER));
        o.setVisibility(View.GONE);
        overlay = o;
        return o;
    }

    // ---- state -------------------------------------------------------------------------------------------

    private void render() {
        JSONArray nodes = LinkService.pairing == null ? null : LinkService.pairing.optJSONArray("devices");
        int total = nodes == null ? 0 : nodes.length(), done = 0;
        JSONObject waiting = null;
        for (int i = 0; i < total; i++) {
            JSONObject n = nodes.optJSONObject(i);
            if (n.optBoolean("commissioned")) done++;
            else if (waiting == null) waiting = n;
        }

        // top bar
        if (nodes == null) status(matterDot, matterPill, Ui.WARN, true, "Matter · запуск");
        else status(matterDot, matterPill, done == total ? Ui.OK : Ui.WARN, false, "Matter · " + done + "/" + total);
        String cs = LinkService.cloudState;
        boolean online = "online".equals(cs);
        if (online) status(nakiDot, nakiPill, LinkService.cloudLinked ? Ui.OK : Ui.WARN, !LinkService.cloudLinked && codeValid(),
                LinkService.cloudLinked ? "Наки · привязан" : "Наки · на связи");
        else if ("connecting".equals(cs) || "off".equals(cs)) status(nakiDot, nakiPill, Ui.TEXT_3, true, "Наки · подключаюсь");
        else status(nakiDot, nakiPill, Ui.CRIT, false, "Наки · нет сети");

        // hero
        View state = nodes == null ? starting : LinkService.renameMode ? rename : done == 0 ? pairing : linked;
        showState(state);
        if (state == starting) {
            startingNote.setText(LinkService.status);
        } else if (state == pairing) {
            pairTitle.setText(total > 1 ? "Подключите «" + firstName(waiting) + "»" : "Подключите к Алисе");
            pairCode.setText(manual(waiting));
            if (!waiting.optString("bits").equals(qrBitsShown)) {
                qrBitsShown = waiting.optString("bits");
                setQr(pairQr, waiting);
            }
        } else if (state == linked) {
            figure(done, total);
            figureLabel.setText(done == total ? (total == 1 ? "устройство в «Доме с Алисой»" : "устройства в «Доме с Алисой»")
                    : "подключено к «Дому с Алисой»");
            Ui.show(more, waiting != null);
            Ui.show(phrases, waiting == null);
            if (waiting != null) {
                moreText.setText("Ещё не добавлено: «" + firstName(waiting) + "».\nТак же: «Дом с Алисой» → «+» → Matter.");
                moreCode.setText(manual(waiting));
                if (!waiting.optString("bits").equals(moreBitsShown)) {
                    moreBitsShown = waiting.optString("bits");
                    setQr(moreQr, waiting);
                }
            }
        } else {
            String last = LinkService.lastIdentified;
            Ui.swap(renameHint, last == null ? "Нажмите любую розетку в «Доме с Алисой»"
                    : "tv".equals(last) ? "Это общий выключатель — назовите его «Телевизор»" : "Эта розетка — назовите её");
            Ui.swap(renameName, last == null ? "…" : "«" + LinkService.nameOf(last) + "»");
        }
        Ui.show(devicesCard, nodes != null && done > 0);
        renameButton.setText(LinkService.renameMode ? "Готово" : "Переименовать");

        renderChips();
        renderNaki(online);
        renderJournal();
        if (getCurrentFocus() == null || getCurrentFocus().getVisibility() != View.VISIBLE) defaultFocus();
    }

    private void status(View dot, TextView label, int color, boolean pulse, String text) {
        Ui.tint(dot, color);
        Ui.swap(label, text);
        ObjectAnimator a = dot == matterDot ? matterPulse : nakiPulse;
        if (pulse && a == null) {
            a = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.3f);
            a.setDuration(900);
            a.setRepeatMode(ValueAnimator.REVERSE);
            a.setRepeatCount(ValueAnimator.INFINITE);
            a.start();
        } else if (!pulse && a != null) {
            a.cancel();
            dot.setAlpha(1f);
            a = null;
        }
        if (dot == matterDot) matterPulse = a;
        else nakiPulse = a;
    }

    private void showState(View want) {
        for (View v : new View[]{starting, pairing, linked, rename}) {
            if (v == want) {
                if (v.getVisibility() != View.VISIBLE) {
                    v.setVisibility(View.VISIBLE);
                    v.setAlpha(0f);
                    v.setTranslationY(dp(8));
                    v.animate().alpha(1f).translationY(0).setDuration(Ui.T_ENTER).setInterpolator(Ui.EASE).start();
                }
            } else {
                v.setVisibility(View.GONE);
            }
        }
        // the scanning line runs only while the bridge is starting
        if (want == starting && scan == null) {
            scanTrack.post(() -> {
                if (starting.getVisibility() != View.VISIBLE || scan != null) return;
                scan = ObjectAnimator.ofFloat(scanGlow, View.TRANSLATION_X, -dp(120), scanTrack.getWidth());
                scan.setDuration(1600);
                scan.setInterpolator(Ui.EASE);
                scan.setRepeatCount(ValueAnimator.INFINITE);
                scan.start();
            });
        } else if (want != starting && scan != null) {
            scan.cancel();
            scan = null;
        }
    }

    private void figure(int done, int total) {
        if (done == doneShown && total == totalShown) return;
        int from = Math.max(0, doneShown);
        doneShown = done;
        totalShown = total;
        ValueAnimator a = ValueAnimator.ofInt(from, done);
        a.setDuration(Ui.T_ENTER * 2);
        a.setInterpolator(Ui.EASE);
        a.addUpdateListener(x -> figure.setText(x.getAnimatedValue() + "/" + total));
        a.start();
    }

    private void renderChips() {
        JSONArray devs = LinkService.devices;
        String last = LinkService.lastIdentified;
        StringBuilder sig = new StringBuilder().append(LinkService.renameMode).append('|').append(last).append('|');
        synchronized (LinkService.identified) {
            sig.append(LinkService.identified);
        }
        sig.append('|').append(devs.length());
        devicesCount.setText(LinkService.renameMode ? LinkService.identified.size() + " из " + devs.length() + " названо"
                : devs.length() + " шт.");
        if (sig.toString().equals(chipsShown)) return;
        chipsShown = sig.toString();
        chips.removeAllViews();
        for (int i = 0; i < devs.length(); i++) {
            JSONObject d = devs.optJSONObject(i);
            if (d == null) continue;
            String id = d.optString("id");
            boolean found = LinkService.identified.contains(id);
            boolean current = LinkService.renameMode && id.equals(last);
            String label = (LinkService.renameMode && found ? "✓  " : "") + d.optString("name") + ("tv".equals(id) ? "  · общий" : "");
            TextView c = Ui.text(this, label, 12.5f, current ? Ui.BTN_TEXT : found && LinkService.renameMode ? Ui.OK : Ui.TEXT_2,
                    Ui.sans(this, current ? 600 : 450));
            c.setPadding(dp(11), dp(5), dp(11), dp(5));
            c.setBackground(current ? Ui.primary(this, Ui.R_TAG)
                    : found && LinkService.renameMode ? Ui.solid(this, Ui.OK_SOFT, Ui.R_TAG) : Ui.raised(this, Ui.R_TAG));
            chips.addView(c);
            if (current) {
                c.setScaleX(0.9f);
                c.setScaleY(0.9f);
                c.animate().scaleX(1f).scaleY(1f).setDuration(Ui.T_ENTER).setInterpolator(Ui.EASE).start();
            }
        }
    }

    private boolean codeValid() {
        return LinkService.cloudCode != null && System.currentTimeMillis() < LinkService.cloudCodeUntil;
    }

    private void renderNaki(boolean online) {
        boolean valid = !LinkService.cloudLinked && codeValid();
        Ui.show(codeRow, valid);
        Ui.show((View) codeBar.getParent(), valid);
        if (valid && !LinkService.cloudCode.equals(codeShown)) {
            codeShown = LinkService.cloudCode;
            for (int i = 0; i < 4; i++) {
                TextView d = digits[i];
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

        String state;
        String text;
        if (LinkService.cloudLinked) {
            state = online ? "привязан" : "нет сети";
            text = "«Алиса, попроси Наки поставить паузу» — или запустите навык и говорите: "
                    + "«найди Интерстеллар в Кинопоиске», «перемотай на минуту», «громкость 20», «вниз», «ок».";
        } else if (valid) {
            state = "код на 10 минут";
            text = "Скажите Станции: «Алиса, запусти навык Наки» — и назовите этот код.";
        } else if (online) {
            state = "не привязан";
            text = "Свободные команды: поиск в Кинопоиске и на Ютубе, пауза, перемотка, громкость, стрелки пульта.";
        } else {
            state = "нет связи";
            text = "Нет связи с облаком навыка. Как только появится интернет, телевизор подключится сам.";
        }
        Ui.swap(nakiState, state);
        Ui.swap(nakiText, text);
        nakiButton.setText(LinkService.cloudLinked ? "Отвязать Наки" : valid ? "Новый код" : "Подключить Наки");
        Ui.show(nakiButton, online || LinkService.cloudLinked);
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

    /** "HH:mm:ss  [naki search] Ищу …" → time · tag · text. */
    private View journalRow(String line, boolean newest) {
        String time = line.length() >= 8 ? line.substring(0, 5) : "";
        String rest = line.length() > 10 ? line.substring(10) : line;
        String tag = "Алиса";
        if (rest.startsWith("[naki ") || rest.startsWith("[search") || rest.startsWith("[play_first")) tag = "Наки";
        else if (rest.startsWith("Наки:")) {
            tag = "Наки";
            rest = rest.substring(5).trim();
        }
        int close = rest.startsWith("[") ? rest.indexOf("] ") : -1;
        if (close > 0) rest = rest.substring(close + 2);
        LinearLayout row = row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = Ui.text(this, time, 12, Ui.TEXT_3, Ui.mono(this, 400));
        row.addView(t, new LinearLayout.LayoutParams(dp(48), -2));
        TextView g = Ui.text(this, tag, 11, Ui.TEXT_2, Ui.mono(this, 400));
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

    private void toggleRename() {
        boolean on = !LinkService.renameMode;
        if (on) {
            LinkService.identified.clear();
            LinkService.lastIdentified = null;
        }
        LinkService.renameMode = on;
        if (!on) LinkService.syncTv(this);
        render();
    }

    private void confirm(String title, String body, String action, Runnable run) {
        overlayTitle.setText(title);
        overlayBody.setText(body);
        overlayAction.setText(action);
        overlayRun = run;
        overlay.setVisibility(View.VISIBLE);
        overlay.setAlpha(0f);
        overlay.animate().alpha(1f).setDuration(Ui.T_MENU).setInterpolator(Ui.EASE).start();
        View card = ((ViewGroup) overlay).getChildAt(0);
        card.setScaleX(0.96f);
        card.setScaleY(0.96f);
        card.animate().scaleX(1f).scaleY(1f).setDuration(Ui.T_ENTER).setInterpolator(Ui.EASE).start();
        overlayCancel.requestFocus();
    }

    private void closeOverlay() {
        overlayRun = null;
        overlay.animate().alpha(0f).setDuration(Ui.T_FAST).withEndAction(() -> {
            overlay.setVisibility(View.GONE);
            defaultFocus();
        }).start();
    }

    private void defaultFocus() {
        View[] order = LinkService.cloudLinked
                ? new View[]{renameButton, nakiButton, resetButton}
                : new View[]{nakiButton, renameButton, resetButton};
        for (View v : order) {
            if (v.getVisibility() == View.VISIBLE) {
                v.requestFocus();
                return;
            }
        }
    }

    // ---- entrance ----------------------------------------------------------------------------------------

    private void enter() {
        ViewGroup page = (ViewGroup) root.getChildAt(0);
        Ui.rise(page.getChildAt(0), 0);
        ViewGroup body = (ViewGroup) page.getChildAt(1);
        ViewGroup left = (ViewGroup) body.getChildAt(0), right = (ViewGroup) body.getChildAt(1);
        Ui.rise(left.getChildAt(0), 60);
        Ui.rise(right.getChildAt(0), 120);
        Ui.rise(left.getChildAt(1), 180);
        Ui.rise(right.getChildAt(1), 240);
    }

    private void stopLoops() {
        if (scan != null) {
            scan.cancel();
            scan = null;
        }
        if (matterPulse != null) {
            matterPulse.cancel();
            matterPulse = null;
            matterDot.setAlpha(1f);
        }
        if (nakiPulse != null) {
            nakiPulse.cancel();
            nakiPulse = null;
            nakiDot.setAlpha(1f);
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private static String firstName(JSONObject node) {
        String n = node == null ? "" : node.optString("name");
        int comma = n.indexOf(',');
        return comma > 0 ? n.substring(0, comma) : n;
    }

    private static String manual(JSONObject node) {
        String m = node == null ? "" : node.optString("manual");
        return m.length() == 11 ? m.substring(0, 4) + " " + m.substring(4, 7) + " " + m.substring(7) : m;
    }

    private ImageView qrView() {
        ImageView q = new ImageView(this);
        q.setBackground(Ui.solid(this, Color.WHITE, 12));
        q.setPadding(dp(12), dp(12), dp(12), dp(12));
        q.setScaleType(ImageView.ScaleType.FIT_CENTER);
        return q;
    }

    /** One pixel per module, drawn without smoothing: a few hundred bytes instead of a large bitmap. */
    private void setQr(ImageView view, JSONObject node) {
        int size = node.optInt("size");
        String bits = node.optString("bits");
        if (size <= 0 || bits.length() < size * size) {
            view.setImageDrawable(null);
            return;
        }
        int[] px = new int[size * size];
        for (int i = 0; i < px.length; i++) px[i] = bits.charAt(i) == '1' ? Color.BLACK : Color.WHITE;
        Bitmap b = Bitmap.createBitmap(px, size, size, Bitmap.Config.RGB_565);
        BitmapDrawable d = new BitmapDrawable(getResources(), b);
        d.setFilterBitmap(false);
        d.setAntiAlias(false);
        view.setImageDrawable(d);
    }

    private TextView eyebrow(String s) {
        return Ui.text(this, s, 12, Ui.TEXT_3, Ui.mono(this, 400));
    }

    private View step(String n, String s) {
        LinearLayout r = row();
        r.setPadding(0, dp(7), 0, dp(7));
        TextView num = Ui.text(this, n, 13, Ui.TEXT_3, Ui.mono(this, 400));
        num.setPadding(0, dp(2), 0, 0);
        r.addView(num, new LinearLayout.LayoutParams(dp(34), -2));
        TextView t = Ui.text(this, s, 15, Ui.TEXT, Ui.sans(this, 400));
        t.setLineSpacing(dp(3), 1f);
        r.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        return r;
    }

    private View phrase(String s) {
        TextView t = Ui.text(this, s, 16, Ui.TEXT_2, Ui.sans(this, 400));
        t.setPadding(0, dp(5), 0, dp(5));
        return t;
    }

    private LinearLayout cardColumn() {
        LinearLayout c = column();
        c.setBackground(Ui.card(this));
        c.setPadding(dp(28), dp(24), dp(28), dp(24));
        c.setElevation(0);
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
