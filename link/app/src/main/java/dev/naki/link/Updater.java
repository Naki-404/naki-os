package dev.naki.link;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updates without a computer: a GitHub release of Naki-404/naki-os that carries an asset "naki-link-<versionCode>.apk"
 * is a new Naki Link. «обнови Наки Линк» downloads it and hands it to Android's installer, which shows its own
 * «Обновить?» screen (OK on the remote). Before that the file itself is checked (verify): it is Naki Link, newer than
 * what is installed, and signed with our key — the release key of the v3.1 rotation lineage (old debug key → "CN=Naki
 * OS"), whichever of them the installed app trusts. Android refuses a foreign key too; checking first means nothing
 * foreign ever reaches the installer's screen. Once a day, with the screen on and nothing playing, the watcher
 * looks for a new release and says so on the screen once per version.
 */
final class Updater {
    private static final String RELEASES = "https://api.github.com/repos/Naki-404/naki-os/releases?per_page=10";
    private static final Pattern ASSET = Pattern.compile("^naki-link-(\\d{1,6})\\.apk$");
    private static final long MAX_APK = 40L * 1024 * 1024;
    private static final long DAY = 24L * 3600 * 1000;
    static final String ACTION_DONE = "dev.naki.link.UPDATE_DONE";

    private static volatile boolean busy;

    private Updater() {}

    /** The newest release asset: {code, url, name}, or null when there is none. */
    private static JSONObject newest() throws IOException, org.json.JSONException {
        JSONArray releases = new JSONArray(new String(get(RELEASES, 2L * 1024 * 1024), "UTF-8"));
        JSONObject best = null;
        for (int i = 0; i < releases.length(); i++) {
            JSONObject r = releases.getJSONObject(i);
            if (r.optBoolean("draft") || r.optBoolean("prerelease")) continue;
            JSONArray assets = r.optJSONArray("assets");
            for (int j = 0; assets != null && j < assets.length(); j++) {
                JSONObject a = assets.getJSONObject(j);
                Matcher m = ASSET.matcher(a.optString("name"));
                if (!m.matches()) continue;
                int code = Integer.parseInt(m.group(1));
                if (best == null || code > best.getInt("code")) {
                    best = new JSONObject().put("code", code).put("url", a.optString("browser_download_url"))
                            .put("name", r.optString("name", r.optString("tag_name")));
                }
            }
        }
        return best;
    }

    static long installed(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    /** «есть обновление?»: the answer if GitHub replies in time for Alice, otherwise on the screen a moment later. */
    static Object[] check(Context c) {
        java.util.concurrent.FutureTask<Object[]> task = new java.util.concurrent.FutureTask<>(() -> {
            try {
                JSONObject n = newest();
                long have = installed(c);
                if (n == null || n.getInt("code") <= have) return new Object[]{true, "Обновлений нет: стоит последняя версия Naki Link."};
                return new Object[]{true, "Есть новая версия Naki Link: " + n.optString("name") + ". Скажите «обнови Наки Линк»."};
            } catch (Exception e) {
                return new Object[]{false, "Не получилось проверить обновления: " + e.getClass().getSimpleName() + "."};
            }
        });
        // whichever of the two comes second speaks: the thread on the screen when Alice has already been answered
        java.util.concurrent.atomic.AtomicBoolean other = new java.util.concurrent.atomic.AtomicBoolean();
        CloudCommands.safeThread(() -> {
            task.run();
            try {
                if (other.getAndSet(true)) Watcher.show(String.valueOf(task.get()[1]), 8000);
            } catch (Exception ignored) {
                // nothing to show
            }
        }, "naki-update-check").start();
        try {
            return task.get(1300, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            if (other.getAndSet(true)) {
                try {
                    return task.get();
                } catch (Exception again) {
                    return new Object[]{false, "Не получилось проверить обновления."};
                }
            }
            return new Object[]{true, "Проверяю обновления — ответ покажу на экране."};
        }
    }

    /** «обнови Наки Линк»: download in the background, then Android asks on the screen. */
    static Object[] update(Context c) {
        if (busy) return new Object[]{true, "Обновление уже скачивается."};
        busy = true;
        Context app = c.getApplicationContext();
        CloudCommands.safeThread(() -> {
            try {
                JSONObject n = newest();
                if (n == null || n.getInt("code") <= installed(app)) {
                    Watcher.show("Обновлений нет: стоит последняя версия Naki Link.", 5000);
                    return;
                }
                Watcher.show("Скачиваю Naki Link " + n.optString("name") + "…", 4000);
                File apk = new File(app.getCacheDir(), "update.apk");
                try {
                    download(n.getString("url"), MAX_APK, apk);
                    String refused = verify(app, apk);
                    if (refused != null) {
                        LinkService.journal("[обновление] отказ: " + refused);
                        Watcher.show("Обновление не установлено: " + refused, 8000);
                        return;
                    }
                    install(app, apk);
                    LinkService.journal("[обновление] скачано " + apk.length() / 1024 + " КБ, проверено, жду подтверждения на экране");
                } finally {
                    if (apk.exists() && !apk.delete()) LinkService.journal("[обновление] не удалился " + apk);
                }
            } catch (Exception e) {
                LinkService.journal("[обновление] ошибка: " + e);
                Watcher.show("Обновить не получилось: " + e.getClass().getSimpleName(), 6000);
            } finally {
                busy = false;
            }
        }, "naki-update").start();
        return new Object[]{true, "Проверяю и скачиваю обновление Naki Link. Подтвердите установку кнопкой ОК на пульте."};
    }

    /**
     * null if the downloaded APK may go to the installer; else why not (for the journal and the screen).
     * Ours: the same package name, a higher versionCode, and a current signer that the installed app trusts —
     * hasSigningCertificate (the installed lineage, so the rotated release key counts), the same signers as the
     * installed app, or an APK whose own lineage holds the installed app's current signer (the next rotation).
     */
    @SuppressWarnings("deprecation")
    static String verify(Context c, File apk) {
        PackageManager pm = c.getPackageManager();
        // GET_SIGNATURES as well: Android 9 collects an archive's certificates only for that flag
        PackageInfo got = pm.getPackageArchiveInfo(apk.getPath(),
                PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES);
        if (got == null) return "файл не читается как приложение";
        if (!c.getPackageName().equals(got.packageName)) return "это другое приложение (" + got.packageName + ")";
        long have = installed(c);
        if (got.getLongVersionCode() <= have) return "версия " + got.getLongVersionCode() + " не новее установленной " + have;
        SigningInfo theirs = got.signingInfo;
        if (theirs == null) return "у файла нет подписи";
        Signature[] current = theirs.getApkContentsSigners();
        if (current == null || current.length == 0) return "у файла нет подписи";
        boolean trusted = true;
        for (Signature s : current) {
            if (!pm.hasSigningCertificate(c.getPackageName(), s.toByteArray(), PackageManager.CERT_INPUT_RAW_X509)) trusted = false;
        }
        if (trusted) return null;
        try {
            SigningInfo ours = pm.getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES).signingInfo;
            if (ours == null) return "не удалось прочитать свою подпись";
            java.util.Set<String> mine = sha256(ours.getApkContentsSigners());
            if (!mine.isEmpty() && mine.equals(sha256(current))) return null;
            if (!theirs.hasMultipleSigners() && !ours.hasMultipleSigners()) {
                java.util.Set<String> lineage = sha256(theirs.getSigningCertificateHistory());
                if (lineage.containsAll(mine) && !mine.isEmpty()) return null;
            }
        } catch (PackageManager.NameNotFoundException e) {
            return "не удалось прочитать свою подпись";
        }
        return "подписано чужим ключом (" + String.join(", ", sha256(current)).substring(0, 16) + "…)";
    }

    private static java.util.Set<String> sha256(Signature[] certs) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        if (certs == null) return out;
        try {
            for (Signature s : certs) {
                byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray());
                StringBuilder b = new StringBuilder();
                for (byte x : d) b.append(String.format(java.util.Locale.ROOT, "%02x", x));
                out.add(b.toString());
            }
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    private static void install(Context c, File apk) throws IOException {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(c.getPackageName());
        p.setSize(apk.length());
        int id = pi.createSession(p);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (OutputStream out = s.openWrite("naki-link.apk", 0, apk.length());
                 InputStream in = new FileInputStream(apk)) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                s.fsync(out);
            }
            Intent done = new Intent(ACTION_DONE).setPackage(c.getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            s.commit(PendingIntent.getBroadcast(c, id, done, flags).getIntentSender());
        }
    }

    /** The installer's answer: show its confirmation screen, or say what went wrong. */
    public static final class Done extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) {
            int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            }
            if (status == PackageInstaller.STATUS_SUCCESS) return;   // the new version restarts by MY_PACKAGE_REPLACED
            String why = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            LinkService.journal("[обновление] не установлено: " + status + " " + why);
            Watcher.show(status == PackageInstaller.STATUS_FAILURE_ABORTED ? "Обновление отменено."
                    : "Обновление не установилось" + (why == null ? "." : ": " + why), 6000);
        }
    }

    /** Watcher, on a tick with the screen on and nothing playing: at most once a day, quietly. */
    static void dailyCheck(Context c) {
        SharedPreferences p = c.getSharedPreferences("watcher", Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (now - p.getLong("update_checked", 0) < DAY || busy) return;
        p.edit().putLong("update_checked", now).apply();
        CloudCommands.safeThread(() -> {
            try {
                JSONObject n = newest();
                if (n == null || n.getInt("code") <= installed(c) || n.getInt("code") == p.getInt("update_told", 0)) return;
                p.edit().putInt("update_told", n.getInt("code")).apply();
                Watcher.show("Есть новая версия Naki Link: " + n.optString("name") + ". Скажите Алисе «обнови Наки Линк».", 12000);
            } catch (Exception e) {
                LinkService.journal("[обновление] проверка: " + e);
            }
        }, "naki-update-check").start();
    }

    /** HTTPS GET with a size limit; GitHub's asset links redirect to its file host, which is followed. */
    private static byte[] get(String url, long max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        fetch(url, max, out);
        return out.toByteArray();
    }

    /** The same, into a file (an APK is parsed from disk before it is installed). */
    private static void download(String url, long max, File to) throws IOException {
        try (OutputStream out = new FileOutputStream(to)) {
            fetch(url, max, out);
        }
    }

    private static void fetch(String url, long max, OutputStream out) throws IOException {
        for (int hop = 0; hop < 5; hop++) {
            if (!url.startsWith("https://")) throw new IOException("not https");
            HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
            h.setConnectTimeout(10000);
            h.setReadTimeout(30000);
            h.setInstanceFollowRedirects(false);
            h.setRequestProperty("User-Agent", "naki-link");
            h.setRequestProperty("Accept", url.contains("api.github.com") ? "application/vnd.github+json" : "application/octet-stream");
            int code = h.getResponseCode();
            if (code / 100 == 3) {
                url = h.getHeaderField("Location");
                h.disconnect();
                if (url == null) throw new IOException("redirect without Location");
                continue;
            }
            if (code != 200) throw new IOException("HTTP " + code);
            if (h.getContentLengthLong() > max) throw new IOException("too big");
            try (InputStream in = h.getInputStream()) {
                byte[] buf = new byte[64 * 1024];
                long total = 0;
                for (int n; (n = in.read(buf)) > 0; ) {
                    total += n;
                    if (total > max) throw new IOException("too big");
                    out.write(buf, 0, n);
                }
                return;
            } finally {
                h.disconnect();
            }
        }
        throw new IOException("too many redirects");
    }
}
