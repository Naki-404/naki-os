package dev.naki.link;

import android.content.Context;
import android.content.pm.PackageManager;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The TV's memory: «Алиса, сколько памяти?», «очисти память», the «Очистить» button and the automatic clean-up.
 *
 * <p>Why it fills: the TCL has 2.4 GB of RAM and a 0.9 GB zram swap (MediaTek hardware compression, about 3:1).
 * Android keeps every app that was opened (YouTube, Kinopoisk with its two side processes, Netflix, Play Market…)
 * cached and compressed into zram, and lets go of them only when memory is already short, so zram stays near 100 %.
 *
 * <p>Android 14 lets no app close another (killBackgroundProcesses refuses any package but the caller's own), so
 * Naki Link asks the TV's own shell through {@link SelfAdb}: `am kill` for each app whose processes are cached
 * (Android's own word for «in the background, safe to drop»). A playing app, a service in use, Naki Link, the
 * launcher and speech synthesis are never touched. Automatically: when zram is at least AUTO_SWAP % full and less
 * than AUTO_FREE_MB is free, at most every AUTO_EVERY_MS, keeping the app the owner left last (they may go back).
 */
final class Memory {
    private static final long CHECK_MS = 5 * 60_000, TELL_MS = 6 * 3600_000L, AUTO_EVERY_MS = 30 * 60_000;
    private static final int AUTO_SWAP = 90, AUTO_FREE_MB = 900;
    /** Never closed: Naki Link itself, the launcher, speech, Google's core services and system providers. */
    private static final Set<String> KEEP = new HashSet<>(Arrays.asList(
            "dev.naki.link", "com.gathin.tvhome", "com.google.android.tts", "com.google.android.gms",
            "com.google.android.gsf", "com.google.android.ext.services", "com.google.android.permissioncontroller",
            "com.google.android.tv.remote.service", "com.google.android.apps.mediashell"));
    /** `dumpsys activity lru`: "#34: cch    LAST ------ 16650:ru.kinopoisk.tv/u0a127 act:…" (cached, an app's uid). */
    private static final Pattern CACHED = Pattern.compile(
            "^\\s*#\\s*\\d+:\\s+cch.*?\\s\\d+:([A-Za-z0-9_.]+)(?::[A-Za-z0-9_.]+)?/u\\d+a\\d+");
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+");

    private static long lastCheck, lastTold, lastAuto;
    private static volatile boolean cleaning;
    private static boolean toldPortClosed;
    /** The last clean-up, for the app's screen: "закрыто 5 · +420 МБ", or null. */
    static volatile String lastResult;

    private Memory() {}

    static boolean busy() {
        return cleaning;
    }

    /** {MemAvailable, SwapTotal, SwapFree} in kB from /proc/meminfo, -1 where unknown. */
    static long[] read() {
        long[] out = {-1, -1, -1};
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/meminfo"))) {
            for (String line; (line = r.readLine()) != null; ) {
                int i = line.startsWith("MemAvailable:") ? 0 : line.startsWith("SwapTotal:") ? 1 : line.startsWith("SwapFree:") ? 2 : -1;
                if (i >= 0) out[i] = Long.parseLong(line.replaceAll("[^0-9]", ""));
            }
        } catch (IOException | NumberFormatException e) {
            // unknown
        }
        return out;
    }

    /** zram used, 0..100, or -1 without swap. */
    static int swapUsed(long[] m) {
        return m[1] > 0 && m[2] >= 0 ? (int) (100 - m[2] * 100 / m[1]) : -1;
    }

    /** Watcher, every tick: every five minutes a look; cleans when it is full and Naki Link is allowed to. */
    static void tick(Context c, long now) {
        if (now - lastCheck < CHECK_MS) return;
        lastCheck = now;
        long[] m = read();
        int used = swapUsed(m);
        boolean full = used >= AUTO_SWAP && m[0] >= 0 && m[0] / 1024 < AUTO_FREE_MB;
        if (!full) return;
        if (SelfAdb.approved(c) && now - lastAuto > AUTO_EVERY_MS && !cleaning) {
            lastAuto = now;
            Thread t = new Thread(() -> {
                try {
                    clean(c, false, true);
                } catch (SelfAdb.Failure f) {
                    if (f.kind == SelfAdb.Failure.Kind.PORT_CLOSED && !toldPortClosed) {
                        toldPortClosed = true;
                        LinkService.journal("[память] автоочистка ждёт: на телевизоре выключена отладка по сети");
                    } else if (f.kind != SelfAdb.Failure.Kind.PORT_CLOSED) {
                        LinkService.journal("[память] автоочистка не удалась: " + f.getMessage());
                    }
                }
            }, "naki-memory");
            t.setPriority(Thread.MIN_PRIORITY + 1);
            t.start();
        } else if (!SelfAdb.approved(c) && used >= 95 && now - lastTold > TELL_MS) {
            lastTold = now;
            LinkService.journal("[память] zram занят на " + used + " %, свободно " + mb(m[0])
                    + " · чтобы чистить сама, нажмите «Очистить» в Naki Link");
        }
    }

    /**
     * Closes the apps that sit in the background and reports what it freed. mayAsk: the TV may ask its owner to
     * allow Naki Link (only on the owner's own request); keepLast: keep the app the owner left last.
     */
    static String clean(Context c, boolean mayAsk, boolean keepLast) throws SelfAdb.Failure {
        if (cleaning) return "Уже чищу память.";
        cleaning = true;
        try {
            long[] before = read();
            String lru = SelfAdb.shell(c, "dumpsys activity lru", mayAsk, 90_000);
            if (mayAsk) toldPortClosed = false;
            List<String> victims = cachedApps(lru, keepLast);
            if (victims.isEmpty()) {
                lastResult = "нечего закрывать";
                return "В фоне ничего лишнего: " + status(before);
            }
            StringBuilder cmd = new StringBuilder();
            for (String p : victims) cmd.append("am kill ").append(p).append("; ");
            SelfAdb.shell(c, cmd.toString(), false, 0);
            try {
                Thread.sleep(1500);   // the kernel frees the swap of the dead processes
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            long[] after = read();
            long gained = before[0] >= 0 && after[0] >= 0 ? (after[0] - before[0]) / 1024 : 0;
            String names = labels(c, victims);
            lastResult = "закрыто " + victims.size() + (gained > 0 ? " · +" + gained + " МБ" : "");
            LinkService.journal("[память] закрыла в фоне: " + names + " · свободно " + mb(before[0]) + " → " + mb(after[0])
                    + ", zram " + swapUsed(before) + " → " + swapUsed(after) + " %");
            return "Закрыла приложения в фоне: " + names + ". " + status(after);
        } finally {
            cleaning = false;
        }
    }

    /** Apps with a screen and a cached process, most recently used first, without KEEP (and without the newest one). */
    static List<String> cachedApps(String lru, boolean keepLast) {
        Set<String> found = new LinkedHashSet<>();
        for (String line : lru.split("\n")) {
            Matcher m = CACHED.matcher(line);
            if (m.find()) found.add(m.group(1));
        }
        List<String> out = new ArrayList<>();
        boolean skipped = !keepLast;
        for (String p : found) {
            // only apps with a screen (YouTube, Kinopoisk, Play Market…); their side processes go with them
            if (KEEP.contains(p) || !PACKAGE.matcher(p).matches() || !isActivityApp(lru, p)) continue;
            if (!skipped) {
                skipped = true;   // the app the owner left last: they may go back to it
                continue;
            }
            out.add(p);
        }
        return out;
    }

    /** Whether the package shows in the «Activities» part of the list (an app with a screen, not a side process). */
    private static boolean isActivityApp(String lru, String pkg) {
        int a = lru.indexOf("Activities:"), o = lru.indexOf("Other:");
        if (a < 0) return false;
        String part = o > a ? lru.substring(a, o) : lru.substring(a);
        return part.contains(":" + pkg + "/");
    }

    /** «сколько памяти», «очисти память». */
    static Object[] command(Context c, boolean clean) {
        long[] m = read();
        if (!clean) return new Object[]{true, status(m)};
        final Context app = c.getApplicationContext();
        final boolean approved = SelfAdb.approved(app);
        final String[] answer = new String[1];
        Thread t = startClean(app, answer);   // the network stays off the caller's thread
        try {
            t.join(1800);   // Alice waits about two seconds
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        synchronized (answer) {
            if (answer[0] != null) return new Object[]{!answer[0].startsWith("Чистить не могу"), answer[0]};
        }
        if (!approved) {
            return new Object[]{true, "На экране телевизора появится вопрос «Разрешить отладку?». Отметьте «Всегда "
                    + "разрешать» и нажмите «Разрешить» — после этого я сама буду чистить память."};
        }
        return new Object[]{true, "Чищу память, итог будет в журнале Naki Link."};
    }

    /** The «Очистить» button and the voice: cleans in the background, may ask the owner on the screen. */
    static Thread startClean(Context c) {
        return startClean(c.getApplicationContext(), new String[1]);
    }

    private static Thread startClean(Context app, String[] answer) {
        Thread t = new Thread(() -> {
            String r;
            try {
                r = clean(app, true, false);
            } catch (SelfAdb.Failure f) {
                r = failure(f);
                lastResult = r;
                LinkService.journal("[память] " + r);
            }
            synchronized (answer) {
                answer[0] = r;
            }
        }, "naki-memory");
        t.start();
        return t;
    }

    static String failure(SelfAdb.Failure f) {
        switch (f.kind) {
            case PORT_CLOSED: return "Чистить не могу: на телевизоре выключена отладка "
                    + "(Настройки → Система → Для разработчиков → «Отладка по USB»).";
            case NOT_APPROVED: return "Очистка не разрешена: на вопрос «Разрешить отладку?» не ответили.";
            case DECLINED: return "Телевизор отказал Naki Link в отладке.";
            default: return "Очистка не удалась: " + f.getMessage();
        }
    }

    static String status(long[] m) {
        return "Свободно " + mb(m[0]) + " памяти, сжатая память занята на " + swapUsed(m) + " %.";
    }

    private static String labels(Context c, List<String> pkgs) {
        PackageManager pm = c.getPackageManager();
        Set<String> out = new LinkedHashSet<>();
        int other = 0;
        for (String p : pkgs) {
            try {   // apps Naki Link may see (its <queries>) by name, the rest only counted
                out.add(String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(p, 0))));
            } catch (PackageManager.NameNotFoundException | RuntimeException e) {
                other++;
            }
        }
        if (other > 0) out.add(out.isEmpty() ? other + " фоновых процесса" : "ещё " + other);
        return String.join(", ", out);
    }

    static String mb(long kb) {
        if (kb < 0) return "?";
        return kb >= 1024 * 1024 ? String.format(Locale.ROOT, "%.1f ГБ", kb / 1024.0 / 1024.0).replace('.', ',') : kb / 1024 + " МБ";
    }
}
