package com.gathin.tvhome;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.net.Inet4Address;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Naki OS system card, opened by the remote's "?" button (app_keys "165:com.gathin.tvhome/.NakiInfoActivity").
 * A translucent glass card over Home or the playing app: device, uptime, RAM and swap, storage, network and DNS
 * protection, how many packages are switched off. Refreshes every two seconds; Back, OK or "?" closes it.
 */
public final class NakiInfoActivity extends Activity {
    // Naki OS: the tokens (naki_tokens.xml) instead of the mint accent: white fills, green only for «on», the
    // system's orange and red for warnings.
    private static final int FILL = 0xFFFFFFFF;
    private static final int OK = 0xFF30D158;
    private static final int WARN = 0xFFFF9F0A;
    private static final int ALERT = 0xFFFF453A;
    private static final int SECTION = 0xFF8E8E93;
    private static final int TEXT = 0xFFF4F5F7;
    private static final int DIM = 0x99F4F5F7;
    private static final long REFRESH_MS = 2000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Typeface light, regular, medium;

    private TextView uptime, ramValue, swapValue, storageValue, tempValue, netValue, signalValue, dnsValue, disabledValue;
    private View tempRow;
    private Bar ramBar, swapBar, storageBar;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(LauncherLocale.wrap(base));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // Naki OS: Geist (the brand face) at the same weights.
        light = font(R.font.geist_light);
        regular = font(R.font.geist_regular);
        medium = font(R.font.geist_medium);
        setContentView(build());
        refreshStatic();
    }

    @Override protected void onResume() { super.onResume(); handler.post(tick); }

    @Override
    @SuppressWarnings("deprecation")
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(tick);
        finish();
        overridePendingTransition(0, 0);
    }

    /** "?" pressed again while the card is up. */
    @Override protected void onNewIntent(Intent intent) { super.onNewIntent(intent); finish(); }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_INFO) {
            finish();
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    // ---- layout ------------------------------------------------------------------------------------

    private View build() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0x8C000000);
        root.setOnClickListener(v -> finish());

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xF2202226, 0xF2121316});
        bg.setCornerRadius(dp(28));
        bg.setStroke(dp(1), 0x2EFFFFFF);
        card.setBackground(bg);
        card.setElevation(dp(24));
        card.setPadding(dp(36), dp(30), dp(36), dp(26));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(dp(720), ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        root.addView(card, cardLp);

        // Header: NAKI OS, a thin accent line, the device and the uptime.
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.BOTTOM);
        // Naki OS: the 32dp mark before the name, centred on its capitals.
        android.widget.ImageView mark = new android.widget.ImageView(this);
        mark.setImageResource(R.drawable.naki_mark);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams markLp = new LinearLayout.LayoutParams(dp(32), dp(32));
        markLp.setMarginEnd(dp(12));
        markLp.gravity = Gravity.CENTER_VERTICAL;
        head.addView(mark, markLp);
        TextView brand = text("NAKI OS", 30, TEXT, medium);
        brand.setLetterSpacing(0.32f);
        head.addView(brand, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        uptime = text("", 15, DIM, regular);
        head.addView(uptime);
        card.addView(head);

        View line = new View(this);
        GradientDrawable lineBg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{FILL, 0x00FFFFFF});   // Naki OS: white to clear
        line.setBackground(lineBg);
        LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(dp(160), dp(2));
        lineLp.topMargin = dp(10);
        lineLp.bottomMargin = dp(6);
        card.addView(line, lineLp);

        TextView device = text(deviceLine(), 15, DIM, light);
        card.addView(device);

        // Two columns: resources on the left, system on the right.
        LinearLayout cols = new LinearLayout(this);
        cols.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams colsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        colsLp.topMargin = dp(22);
        card.addView(cols, colsLp);

        LinearLayout left = column();
        LinearLayout right = column();
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        leftLp.rightMargin = dp(18);
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        rightLp.leftMargin = dp(18);
        cols.addView(left, leftLp);
        cols.addView(right, rightLp);

        section(left, "РЕСУРСЫ");
        ramValue = meter(left, "Оперативная память");
        ramBar = (Bar) left.getChildAt(left.getChildCount() - 1);
        swapValue = meter(left, "Подкачка (zram)");
        swapBar = (Bar) left.getChildAt(left.getChildCount() - 1);
        storageValue = meter(left, "Хранилище");
        storageBar = (Bar) left.getChildAt(left.getChildCount() - 1);
        tempValue = row(left, "Температура чипа");
        tempRow = (View) tempValue.getParent();

        section(right, "СИСТЕМА");
        netValue = row(right, "Сеть");
        signalValue = row(right, "Сигнал");
        dnsValue = row(right, "Защита DNS");
        disabledValue = row(right, "Отключено пакетов");
        row(right, "Экран").setText(screenLine());
        row(right, "Версия").setText("Naki OS " + versionName());

        TextView hint = text("«?», OK или Назад — закрыть", 13, 0x66F4F5F7, light);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = dp(20);
        hintLp.gravity = Gravity.END;
        card.addView(hint, hintLp);
        return root;
    }

    private LinearLayout column() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        return c;
    }

    private void section(LinearLayout col, String title) {
        TextView t = text(title, 13, SECTION, medium);   // Naki OS: brand grey, 13sp
        t.setLetterSpacing(0.24f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        col.addView(t, lp);
    }

    /** Label left, value right; returns the value view. */
    private TextView row(LinearLayout col, String label) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.addView(text(label, 15, DIM, light), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView v = text("—", 15, TEXT, regular);
        v.setGravity(Gravity.END);
        r.addView(v);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(9);
        col.addView(r, lp);
        return v;
    }

    /** A row plus a slim bar under it; the bar is the column's last child after this returns. */
    private TextView meter(LinearLayout col, String label) {
        TextView v = row(col, label);
        Bar bar = new Bar(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(5));
        lp.topMargin = dp(6);
        col.addView(bar, lp);
        return v;
    }

    private TextView text(String s, int sp, int color, Typeface face) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (face != null) t.setTypeface(face);
        t.setIncludeFontPadding(false);
        return t;
    }

    // ---- data --------------------------------------------------------------------------------------

    private void refreshStatic() {
        disabledValue.setText(disabledCount());
    }

    private void refresh() {
        uptime.setText("в работе " + duration(SystemClock.elapsedRealtime()));

        long[] mem = readMeminfo();   // total, available, swapTotal, swapFree (kB)
        if (mem != null && mem[0] > 0) {
            long used = mem[0] - mem[1];
            ramValue.setText(gb(used) + " из " + gb(mem[0]));
            ramBar.set(used / (float) mem[0]);
            if (mem[2] > 0) {
                long swapUsed = mem[2] - mem[3];
                swapValue.setText(gb(swapUsed) + " из " + gb(mem[2]));
                swapBar.set(swapUsed / (float) mem[2]);
            }
        }

        try {
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            long total = fs.getTotalBytes(), free = fs.getAvailableBytes();
            storageValue.setText(String.format(Locale.US, "%.1f ГБ свободно", free / 1073741824.0));
            storageBar.set((total - free) / (float) total);
        } catch (RuntimeException ignored) { }

        float temp = cpuTemp();
        if (temp > 0) {
            tempRow.setVisibility(View.VISIBLE);
            tempValue.setText(String.format(Locale.US, "%.0f °C", temp));
            tempValue.setTextColor(temp >= 80 ? ALERT : temp >= 65 ? WARN : TEXT);
        } else {
            tempRow.setVisibility(View.GONE);
        }

        refreshNetwork();
    }

    @SuppressWarnings("deprecation")
    private void refreshNetwork() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        Network n = cm == null ? null : cm.getActiveNetwork();
        NetworkCapabilities caps = n == null ? null : cm.getNetworkCapabilities(n);
        LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
        if (caps == null) {
            netValue.setText("нет подключения");
            netValue.setTextColor(ALERT);
            signalValue.setText("—");
            dnsValue.setText("—");
            return;
        }
        netValue.setTextColor(TEXT);
        String ip = "";
        if (lp != null) for (LinkAddress a : lp.getLinkAddresses()) {
            if (a.getAddress() instanceof Inet4Address) ip = a.getAddress().getHostAddress();
        }
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
            WifiInfo info = wm == null ? null : wm.getConnectionInfo();
            String ssid = info == null ? "" : info.getSSID();
            if (ssid == null || ssid.contains("unknown")) ssid = "Wi-Fi";
            ssid = ssid.replace("\"", "");
            netValue.setText(ip.isEmpty() ? ssid : ssid + " · " + ip);
            if (info != null) {
                int rssi = info.getRssi();
                int level = WifiManager.calculateSignalLevel(rssi, 5);
                String[] words = {"очень слабый", "слабый", "средний", "хороший", "отличный"};
                signalValue.setText(words[Math.max(0, Math.min(4, level))] + " · " + rssi + " дБм · "
                        + info.getLinkSpeed() + " Мбит/с");
                signalValue.setTextColor(level <= 1 ? WARN : TEXT);
            }
        } else {
            netValue.setText(ip.isEmpty() ? "Ethernet" : "Ethernet · " + ip);
            signalValue.setText("кабель");
            signalValue.setTextColor(TEXT);
        }
        String dns = lp == null || Build.VERSION.SDK_INT < 28 ? null : lp.getPrivateDnsServerName();
        boolean active = lp != null && Build.VERSION.SDK_INT >= 28 && lp.isPrivateDnsActive();
        if (dns != null && dns.contains("adguard")) {
            dnsValue.setText(active ? "AdGuard · включена" : "AdGuard · не отвечает");
            dnsValue.setTextColor(active ? OK : WARN);   // Naki OS: green means on
        } else if (active) {
            dnsValue.setText(dns == null ? "зашифрованный DNS" : dns);
            dnsValue.setTextColor(OK);   // Naki OS
        } else {
            dnsValue.setText("выключена");
            dnsValue.setTextColor(WARN);
        }
    }

    private String disabledCount() {
        try {
            List<ApplicationInfo> apps = getPackageManager().getInstalledApplications(
                    PackageManager.MATCH_DISABLED_COMPONENTS | PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS);
            int off = 0;
            for (ApplicationInfo a : apps) if (!a.enabled) off++;
            return off + " из " + apps.size();
        } catch (RuntimeException e) {
            return "—";
        }
    }

    /** {MemTotal, MemAvailable, SwapTotal, SwapFree} in kB, or null. */
    private static long[] readMeminfo() {
        long[] v = {-1, -1, -1, -1};
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("MemTotal:")) v[0] = kb(line);
                else if (line.startsWith("MemAvailable:")) v[1] = kb(line);
                else if (line.startsWith("SwapTotal:")) v[2] = kb(line);
                else if (line.startsWith("SwapFree:")) v[3] = kb(line);
            }
        } catch (Exception e) {
            return null;
        }
        return v[0] > 0 && v[1] >= 0 ? v : null;
    }

    private static long kb(String line) {
        String[] t = line.trim().split("\\s+");
        try { return Long.parseLong(t[1]); } catch (RuntimeException e) { return -1; }
    }

    /** Hottest readable thermal zone in °C, or -1 when the firmware hides them. */
    private static float cpuTemp() {
        float best = -1;
        File[] zones = new File("/sys/class/thermal").listFiles();
        if (zones == null) return -1;
        for (File z : zones) {
            if (!z.getName().startsWith("thermal_zone")) continue;
            try (BufferedReader r = new BufferedReader(new FileReader(new File(z, "temp")))) {
                String s = r.readLine();
                if (s == null) continue;
                float t = Float.parseFloat(s.trim());
                if (t > 1000) t /= 1000f;
                if (t > 0 && t < 150 && t > best) best = t;
            } catch (Exception ignored) { }
        }
        return best;
    }

    private String deviceLine() {
        List<String> parts = new ArrayList<>();
        parts.add(Build.MANUFACTURER.toUpperCase(Locale.ROOT) + " " + Build.MODEL);
        parts.add("Android " + Build.VERSION.RELEASE);
        String id = Build.DISPLAY == null ? "" : Build.DISPLAY;
        String[] words = id.split(" ");
        if (words.length >= 2) parts.add(words[words.length - 3 >= 0 ? words.length - 3 : 0] + " " + words[words.length - 2]);
        return String.join("  ·  ", parts);
    }

    private String screenLine() {
        Display d = getWindowManager().getDefaultDisplay();
        Display.Mode m = d.getMode();
        return m.getPhysicalWidth() + "×" + m.getPhysicalHeight() + " · "
                + Math.round(m.getRefreshRate()) + " Гц";
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    private static String gb(long kb) {
        double g = kb / 1048576.0;
        return g >= 1 ? String.format(Locale.US, "%.2f ГБ", g) : (kb / 1024) + " МБ";
    }

    private static String duration(long ms) {
        long min = ms / 60000, h = min / 60, d = h / 24;
        if (d > 0) return d + " д " + (h % 24) + " ч";
        if (h > 0) return h + " ч " + (min % 60) + " мин";
        return min + " мин";
    }

    private Typeface font(int res) {
        try { return getResources().getFont(res); } catch (RuntimeException e) { return null; }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** A rounded track with a fill that turns amber past 75% and red past 90%. */
    private static final class Bar extends View {
        private final GradientDrawable track = new GradientDrawable();
        private final GradientDrawable fill = new GradientDrawable();
        private float value;

        Bar(Context c) {
            super(c);
            track.setColor(0x1FFFFFFF);
            fill.setColor(FILL);   // Naki OS: white, orange past 75 %, red past 90 %
        }

        void set(float v) {
            value = Math.max(0f, Math.min(1f, v));
            fill.setColor(value >= 0.9f ? ALERT : value >= 0.75f ? WARN : FILL);
            invalidate();
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            int w = getWidth(), h = getHeight();
            float r = h / 2f;
            track.setCornerRadius(r);
            fill.setCornerRadius(r);
            track.setBounds(0, 0, w, h);
            track.draw(canvas);
            int fw = Math.max(h, Math.round(w * value));
            if (value > 0) {
                fill.setBounds(0, 0, fw, h);
                fill.draw(canvas);
            }
        }
    }
}
