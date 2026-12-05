package dev.naki.link;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.media.session.PlaybackState;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Calendar;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Looks at what plays every few seconds on its own thread, and does what needs time rather than one command:
 * <ul>
 * <li>a short history of what was watched (titles from the players' media sessions; kept only on the TV),</li>
 * <li>«выключи после этой серии»: the TV sleeps when the next episode starts or the film ends,</li>
 * <li>a viewing limit («мультики не больше часа»): counts playing time, then pauses and sleeps — and for an hour
 *     after that anything that starts playing is stopped again,</li>
 * <li>a night volume cap: between its hours the volume never goes above the cap, also from the remote,</li>
 * <li>reminders shown over whatever plays.</li>
 * </ul>
 */
final class Watcher {
    /** Kinopoisk's episode title: "Лунтик и его друзья — 1 сезон, 2 серия, Сон". */
    static final Pattern EPISODE = Pattern.compile("^(.+?) — (\\d+) сезон, (\\d+) серия");

    private static final ScheduledExecutorService CLOCK = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "naki-watcher"));
    private static final int TICK_MS = 3000;
    private static volatile Context app;

    private Watcher() {}

    static synchronized void start(Context c) {
        if (app != null) return;
        app = c.getApplicationContext();
        CLOCK.scheduleWithFixedDelay(Watcher::tick, 5000, TICK_MS, TimeUnit.MILLISECONDS);
        // the remote's volume keys: pulled back under the night cap at once, not on the next tick
        BroadcastReceiver volume = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent i) {
                if (i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", AudioManager.STREAM_MUSIC) == AudioManager.STREAM_MUSIC)
                    CLOCK.execute(() -> {
                        holdNightCap();
                        report();
                    });
            }
        };
        IntentFilter f = new IntentFilter("android.media.VOLUME_CHANGED_ACTION");
        if (android.os.Build.VERSION.SDK_INT >= 33) app.registerReceiver(volume, f, Context.RECEIVER_EXPORTED);
        else app.registerReceiver(volume, f);
    }

    private static SharedPreferences prefs() {
        return app.getSharedPreferences("watcher", Context.MODE_PRIVATE);
    }

    /** A message over whatever is on screen (nothing if the accessibility service is off). */
    static void show(String text, long ms) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a != null) a.showMessage(text, ms);
    }

    private static long lastTick;

    private static void tick() {
        try {
            long now = System.currentTimeMillis();
            long step = lastTick == 0 ? TICK_MS : Math.min(10000, Math.max(0, now - lastTick));
            lastTick = now;
            boolean on = Actions.isOn(app);
            MediaController mc = on ? NakiMedia.current(app, LinkService.foreground()) : null;
            PlaybackState ps = mc == null ? null : mc.getPlaybackState();
            boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
            String title = mc == null ? null : NakiMedia.title(mc);
            if (playing && title != null) remember(mc, title, NakiMedia.position(mc), NakiMedia.duration(mc), now);
            if (afterLeft > 0) sleepAfterTick(mc, title, playing, now);
            limitTick(on, playing, step, now);
            holdNightCap();
            if (on && !playing) Updater.dailyCheck(app);
            Memory.tick(app, now);
            if (!on) onSince = 0;
            else if (onSince == 0) onSince = now;
            if (on && !playing && (now - onSince < 120000 || homeInFront())) eveningTick();
            report();
        } catch (RuntimeException e) {
            LinkService.journal("[наблюдатель] ошибка: " + e);
        }
    }

    /** The state for the cloud's copy (LinkService.reportState sends it only when it changed and a link exists). */
    private static void report() {
        if (!LinkService.homeLinked && !LinkService.dialogLinked) return;
        try {
            LinkService.reportState(CloudCommands.liveState(app));
        } catch (RuntimeException | JSONException e) {
            android.util.Log.w("NakiLink", "state", e);
        }
    }

    /** A command or the screen just changed something: report in ms instead of waiting for the next tick. */
    static void reportSoon(long ms) {
        if (app == null) return;
        CLOCK.schedule(Watcher::report, ms, TimeUnit.MILLISECONDS);
    }

    // ---- what was watched -------------------------------------------------------------------------------

    private static JSONArray seen;
    private static String lastKey;
    private static long lastSave;
    /** The title whose cover was last looked at: one try per title, not every tick. */
    private static String lastArt;
    private static final int MAX_SEEN = 40;

    private static synchronized JSONArray seen() {
        if (seen == null) {
            try {
                seen = new JSONArray(prefs().getString("seen", "[]"));
            } catch (JSONException e) {
                seen = new JSONArray();
            }
        }
        return seen;
    }

    /** One entry per series (its latest episode) or per title, newest first, at most 40. */
    private static synchronized void remember(MediaController mc, String title, long pos, long dur, long now) {
        try {
            Matcher m = EPISODE.matcher(title);
            String key = mc.getPackageName() + "|" + (m.find() ? m.group(1) : title);
            JSONArray old = seen(), out = new JSONArray();
            JSONObject e = new JSONObject().put("k", key).put("t", title).put("app", mc.getPackageName())
                    .put("at", now).put("pos", pos).put("dur", dur);
            out.put(e);
            for (int i = 0; i < old.length(); i++) {
                String k = old.getJSONObject(i).optString("k");
                if (key.equals(k)) continue;
                if (out.length() < MAX_SEEN) out.put(old.getJSONObject(i));
                else deleteThumb(k);   // the entry is gone, its cover goes with it
            }
            seen = out;
            if (!key.equals(lastKey) || now - lastSave > 30000) {
                prefs().edit().putString("seen", out.toString()).apply();
                lastKey = key;
                lastSave = now;
            }
            // the cover may come a moment after the title: tried each tick until one is kept; a player that gives
            // no picture (Kinopoisk) gets one fetched (Covers), and a title that already has one is left alone
            if (!title.equals(lastArt)) {
                if (saveThumb(mc, key) || thumbFile(app, thumbId(key)).isFile()) lastArt = title;
                else Covers.fetch(app, mc.getPackageName(), m.find(0) ? m.group(1) : title, key, mc.getMetadata());
            }
        } catch (JSONException ignored) {
            // nothing to keep
        }
    }

    // ---- covers for the launcher's «Продолжить просмотр» row ---------------------------------------------------

    /** Frames (16:9) at most 480×270, posters (2:3) at most 300×450: sharp on the launcher's cards, ~20–50 KB. */
    private static final int FRAME_W = 480, FRAME_H = 270, POSTER_W = 300, POSTER_H = 450;

    /** filesDir/thumbs/<16 hex of SHA-256 of the entry's key>.jpg */
    static String thumbId(String key) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 8; i++) b.append(String.format(Locale.ROOT, "%02x", d[i]));
            return b.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static java.io.File thumbFile(Context c, String id) {
        return new java.io.File(new java.io.File(c.getFilesDir(), "thumbs"), id + ".jpg");
    }

    /** The player's cover (MediaMetadata ART, ALBUM_ART or DISPLAY_ICON) when it gives one as a picture. */
    private static boolean saveThumb(MediaController mc, String key) {
        android.media.MediaMetadata md = mc.getMetadata();
        if (md == null) return false;
        android.graphics.Bitmap art = null;
        for (String k : new String[]{android.media.MediaMetadata.METADATA_KEY_ART, android.media.MediaMetadata.METADATA_KEY_ALBUM_ART,
                android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
            art = md.getBitmap(k);
            if (art != null && art.getWidth() > 8 && art.getHeight() > 8) break;
            art = null;
        }
        return art != null && storeThumb(key, art);
    }

    /** Keeps a cover for the entry key as a JPEG (Covers uses it too); the bitmap stays the caller's. */
    static boolean storeThumb(String key, android.graphics.Bitmap art) {
        if (app == null || art.getWidth() < 16 || art.getHeight() < 16) return false;
        java.io.File f = thumbFile(app, thumbId(key));
        java.io.File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return false;
        boolean poster = art.getHeight() > art.getWidth();
        float k = Math.min(1f, Math.min((poster ? POSTER_W : FRAME_W) / (float) art.getWidth(),
                (poster ? POSTER_H : FRAME_H) / (float) art.getHeight()));
        android.graphics.Bitmap small = k < 1f ? android.graphics.Bitmap.createScaledBitmap(art,
                Math.max(1, Math.round(art.getWidth() * k)), Math.max(1, Math.round(art.getHeight() * k)), true) : art;
        java.io.File tmp = new java.io.File(dir, f.getName() + ".tmp");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
            small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out);
        } catch (java.io.IOException | RuntimeException e) {
            tmp.delete();
            return false;
        } finally {
            if (small != art) small.recycle();
        }
        if (!tmp.renameTo(f)) {
            tmp.delete();
            return false;
        }
        pruneThumbs();
        return true;
    }

    private static void deleteThumb(String key) {
        java.io.File f = thumbFile(app, thumbId(key));
        if (f.exists() && !f.delete()) android.util.Log.w("NakiLink", "could not delete " + f);
    }

    /** Covers whose entry is gone (40 entries at most, so 40 covers at most). */
    private static synchronized void pruneThumbs() {
        java.io.File[] files = new java.io.File(app.getFilesDir(), "thumbs").listFiles();
        if (files == null) return;
        java.util.Set<String> keep = new java.util.HashSet<>();
        JSONArray all = seen();
        for (int i = 0; i < all.length(); i++) {
            JSONObject e = all.optJSONObject(i);
            if (e != null) keep.add(thumbId(e.optString("k")) + ".jpg");
        }
        for (java.io.File f : files) if (!keep.contains(f.getName()) && !f.delete()) android.util.Log.w("NakiLink", "could not delete " + f);
    }

    /** The entry with this key (from recent()), or null. */
    static synchronized JSONObject byKey(String key) {
        JSONArray all = seen();
        for (int i = 0; i < all.length(); i++) {
            JSONObject e = all.optJSONObject(i);
            if (e != null && key.equals(e.optString("k"))) return e;
        }
        return null;
    }

    /**
     * Entries without a cover get one fetched (launcher's «recent», Kinopoisk's titles watched before covers were
     * fetched). Kinopoisk's catalogue answers only while Kinopoisk runs, so a miss is simply tried again later.
     */
    static void backfillCovers(java.util.List<JSONObject> entries) {
        if (app == null) return;
        for (JSONObject e : entries) {
            String key = e.optString("k");
            if (key.isEmpty() || thumbFile(app, thumbId(key)).isFile()) continue;
            Matcher m = EPISODE.matcher(e.optString("t"));
            Covers.fetch(app, e.optString("app"), m.find() ? m.group(1) : e.optString("t"), key, null);
        }
    }

    /** Up to max entries watched within maxAgeMs, newest first (copies). */
    static synchronized java.util.List<JSONObject> recent(int max, long maxAgeMs) {
        java.util.List<JSONObject> out = new java.util.ArrayList<>();
        JSONArray all = seen();
        long now = System.currentTimeMillis();
        for (int i = 0; i < all.length() && out.size() < max; i++) {
            JSONObject e = all.optJSONObject(i);
            if (e == null || now - e.optLong("at") > maxAgeMs) continue;
            try {
                out.add(new JSONObject(e.toString()));
            } catch (JSONException ignored) {
                // skip it
            }
        }
        return out;
    }

    private static String norm(String s) {
        return s.toLowerCase(Locale.ROOT).replace('ё', 'е').replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    /** «лунтика», «друзей»: compared without Russian endings. */
    private static String stem(String w) {
        return w.length() > 5 ? w.substring(0, w.length() - 2) : w.length() > 3 ? w.substring(0, w.length() - 1) : w;
    }

    /** The newest entry whose title has every word of the query, or the newest of all for an empty query. */
    static synchronized JSONObject find(String query) {
        JSONArray all = seen();
        String[] want = norm(query).isEmpty() ? new String[0] : norm(query).split(" ");
        for (int i = 0; i < all.length(); i++) {
            JSONObject e = all.optJSONObject(i);
            if (e == null) continue;
            String[] words = norm(e.optString("t")).split(" ");
            boolean every = true;
            for (String w : want) {
                boolean hit = false;
                for (String x : words) if (x.startsWith(stem(w))) { hit = true; break; }
                if (!hit) { every = false; break; }
            }
            if (every) return e;
        }
        return null;
    }

    /** "«Лунтик и его друзья», 1 сезон, 2 серия" / "«Дюна»" / a YouTube video "Название — Канал". */
    static String describe(JSONObject e) {
        String t = e.optString("t");
        Matcher m = EPISODE.matcher(t);
        if (m.find()) return "«" + m.group(1) + "», " + m.group(2) + " сезон, " + m.group(3) + " серия";
        return "«" + (t.length() > 90 ? t.substring(0, 90) + "…" : t) + "»";
    }

    private static String when(long at) {
        Calendar c = Calendar.getInstance(), today = Calendar.getInstance();
        c.setTimeInMillis(at);
        String hm = String.format(Locale.ROOT, "%d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
        int days = dayNumber(today) - dayNumber(c);
        if (days == 0) return "сегодня в " + hm;
        if (days == 1) return "вчера в " + hm;
        String[] months = {"января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа", "сентября", "октября", "ноября", "декабря"};
        return c.get(Calendar.DAY_OF_MONTH) + " " + months[c.get(Calendar.MONTH)];
    }

    private static int dayNumber(Calendar c) {
        return c.get(Calendar.YEAR) * 400 + c.get(Calendar.DAY_OF_YEAR);
    }

    /** «что я смотрел (вчера)», «на какой я серии Лунтика». day: "today", "yesterday" or "". */
    static Object[] history(String title, String day) {
        if (!title.isEmpty()) {
            JSONObject e = find(title);
            if (e == null) return no("Не помню «" + title + "» среди того, что смотрели.");
            long pos = e.optLong("pos"), dur = e.optLong("dur");
            boolean unfinished = dur > 0 && pos < dur - 120000 && pos > 30000;
            return yes(describe(e) + (unfinished ? ", остановились на " + NakiMedia.clock(pos) : "")
                    + ". Смотрели " + when(e.optLong("at")) + ".");
        }
        JSONArray all = seen();
        Calendar today = Calendar.getInstance();
        StringBuilder b = new StringBuilder();
        int n = 0;
        for (int i = 0; i < all.length() && n < 5; i++) {
            JSONObject e = all.optJSONObject(i);
            if (e == null) continue;
            Calendar c = Calendar.getInstance();
            c.setTimeInMillis(e.optLong("at"));
            int ago = dayNumber(today) - dayNumber(c);
            if ("today".equals(day) && ago != 0) continue;
            if ("yesterday".equals(day) && ago != 1) continue;
            b.append(n == 0 ? "" : "; ").append(describe(e)).append(day.isEmpty() ? " — " + when(e.optLong("at")) : "");
            n++;
        }
        if (n == 0) return yes("today".equals(day) ? "Сегодня ещё ничего не смотрели." : "yesterday".equals(day)
                ? "Вчера ничего не смотрели — или телевизор этого не запомнил." : "Я пока не помню, что вы смотрели.");
        String head = "today".equals(day) ? "Сегодня: " : "yesterday".equals(day) ? "Вчера: " : "Недавно: ";
        return yes(head + b + ".");
    }

    // ---- «выключи после этой серии» -----------------------------------------------------------------------

    private static volatile int afterLeft;
    private static String afterTitle;
    private static long nearEndSince;

    /** n episodes or films from the one playing now; 0 cancels. */
    static synchronized Object[] sleepAfter(Context c, int n) {
        if (n <= 0) {
            boolean was = afterLeft > 0;
            afterLeft = 0;
            return yes(was ? "Хорошо, не выключу после серии." : "Выключение после серии и не было включено.");
        }
        MediaController mc = NakiMedia.current(c, LinkService.foreground());
        String title = mc == null ? null : NakiMedia.title(mc);
        if (title == null) return no("Сейчас ничего не играет. Скажите «выключи телевизор через 30 минут».");
        afterTitle = title;
        afterLeft = Math.min(10, n);
        nearEndSince = 0;
        boolean series = EPISODE.matcher(title).find() || title.matches(".*\\d+ (серия|эпизод).*");
        String what = n == 1 ? (series ? "после этой серии" : CloudCommands.YOUTUBE.equals(mc.getPackageName()) ? "после этого видео" : "после этого фильма")
                : "после " + n + (series ? " серий" : " видео");
        return yes("Выключу телевизор " + what + ".");
    }

    static boolean sleepAfterOn() {
        return afterLeft > 0;
    }

    private static synchronized void sleepAfterTick(MediaController mc, String title, boolean playing, long now) {
        if (afterLeft <= 0) return;
        if (title != null && !title.equals(afterTitle)) {
            // the next episode (or video) started: one less to go
            afterTitle = title;
            nearEndSince = 0;
            if (--afterLeft <= 0) { goToSleep("Серия закончилась — выключаю телевизор."); return; }
        }
        long dur = mc == null ? 0 : NakiMedia.duration(mc), pos = mc == null ? 0 : NakiMedia.position(mc);
        boolean nearEnd = dur > 0 && pos >= dur - 20000;
        if (nearEnd && nearEndSince == 0) nearEndSince = now;
        // the film ended and nothing came next: the player stopped at its end, or closed
        if (nearEndSince > 0 && (mc == null || !playing) && now - nearEndSince > 15000) {
            afterLeft = 0;
            goToSleep("Фильм закончился — выключаю телевизор.");
        }
    }

    private static void goToSleep(String why) {
        afterLeft = 0;
        pauseNow();
        sleepSoon("после серии", why);
    }

    /** Pause is done by the caller; the reason shows for three seconds, then the TV sleeps (checked, once retried). */
    private static void sleepSoon(String who, String why) {
        LinkService.journal("[" + who + "] " + why);
        show(why, 3000);
        CLOCK.schedule(() -> {
            LinkAccessibility a = LinkAccessibility.instance;
            LinkService.bye();
            boolean taken = a != null && a.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN);
            if (!taken) LinkService.journal("[" + who + "] телевизор не принял команду сна");
            // a player that keeps going (the next episode) can wake the TV again: checked twice, put back to sleep.
            // Timers stand still while the TV sleeps: a check that runs late means the user turned it on — left alone.
            final long slept = System.currentTimeMillis();
            for (long later : new long[]{5000, 30000}) {
                CLOCK.schedule(() -> {
                    if (System.currentTimeMillis() - slept > later + 10000) return;
                    if (!Actions.isOn(app) || (later > 5000 && !playingNow())) return;
                    LinkService.journal("[" + who + "] телевизор снова включён — пауза и сон");
                    pauseNow();
                    Actions.sleep(app);
                }, later, TimeUnit.MILLISECONDS);
            }
        }, 3600, TimeUnit.MILLISECONDS);
    }

    /** Pause through the player's own session (a media key alone may miss a player that just switched episodes). */
    private static void pauseNow() {
        MediaController mc = NakiMedia.current(app, LinkService.foreground());
        if (mc != null) mc.getTransportControls().pause();
        Actions.pauseMedia(app);
    }

    private static boolean playingNow() {
        MediaController mc = NakiMedia.current(app, LinkService.foreground());
        PlaybackState ps = mc == null ? null : mc.getPlaybackState();
        return ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
    }

    // ---- viewing limit ------------------------------------------------------------------------------------

    private static final long LOCK_MS = 3600000;
    private static long lastLockHit;
    private static boolean warned;

    /** «мультики не больше часа»: ms of playing time from now; 0 lifts the limit (and the lock after it). */
    static synchronized Object[] limit(long ms) {
        if (ms <= 0) {
            boolean was = prefs().getLong("left", 0) > 0 || prefs().getLong("lock", 0) > System.currentTimeMillis();
            prefs().edit().putLong("left", 0).putLong("lock", 0).apply();
            return yes(was ? "Ограничение снято." : "Ограничения и не было.");
        }
        ms = Math.min(ms, 12 * 3600000L);
        prefs().edit().putLong("left", ms).putLong("lock", 0).apply();
        warned = ms <= 5 * 60000;
        return yes("Хорошо: смотреть можно ещё " + minutes(ms) + ", потом телевизор выключится. Паузы не считаются.");
    }

    static Object[] limitLeft() {
        long left = prefs().getLong("left", 0), lock = prefs().getLong("lock", 0);
        if (lock > System.currentTimeMillis()) {
            Calendar c = Calendar.getInstance();
            c.setTimeInMillis(lock);
            return yes(String.format(Locale.ROOT, "Время просмотра вышло. До %d:%02d телевизор будет выключаться.",
                    c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE)));
        }
        return yes(left > 0 ? "Осталось " + minutes(left) + " просмотра." : "Ограничения нет.");
    }

    private static String minutes(long ms) {
        long m = Math.max(1, Math.round(ms / 60000.0));
        if (m < 60) return m + " мин";
        return (m / 60) + " ч" + (m % 60 > 0 ? " " + (m % 60) + " мин" : "");
    }

    private static synchronized void limitTick(boolean on, boolean playing, long step, long now) {
        long left = prefs().getLong("left", 0), lock = prefs().getLong("lock", 0);
        if (lock > now) {
            if (on && playing && now - lastLockHit > 20000) {
                lastLockHit = now;
                pauseNow();
                sleepSoon("лимит", "Время просмотра закончилось — выключаю телевизор.");
            }
            return;
        }
        if (left <= 0 || !on || !playing) return;
        left -= step;
        if (!warned && left <= 5 * 60000 && left > 0) {
            warned = true;
            show("Осталось 5 минут просмотра.", 6000);
        }
        if (left <= 0) {
            prefs().edit().putLong("left", 0).putLong("lock", now + LOCK_MS).apply();
            lastLockHit = now;
            pauseNow();
            sleepSoon("лимит", "Время просмотра закончилось — выключаю телевизор.");
            return;
        }
        // SharedPreferences answers from memory; the file is written in the background (apply)
        prefs().edit().putLong("left", left).apply();
    }

    // ---- evening picture and sound --------------------------------------------------------------------------

    /**
     * «включи вечерний режим»: from 22 to 7 (or the hours said) the screen dims to level and the sound becomes «Чистый
     * голос»; in the morning both come back. Switched only with nothing playing and either in the first two minutes
     * after the screen comes on or on the home screen, so the settings pages never cover a film or an app's menus.
     */
    static Object[] evening(JSONObject m) {
        SharedPreferences p = prefs();
        if (!m.optBoolean("on", true)) {
            boolean dimmed = "night".equals(p.getString("ev_phase", "day"));
            p.edit().putBoolean("evening", false).putString("ev_phase", "day").apply();
            if (dimmed) TvSettings.evening(app, false, 0);
            return yes("Вечерний режим выключен." + (dimmed ? " Возвращаю яркость и звук." : ""));
        }
        int from = m.has("from") ? Math.floorMod(m.optInt("from"), 24) : p.getInt("ev_from", 22);
        int to = m.has("to") ? Math.floorMod(m.optInt("to"), 24) : p.getInt("ev_to", 7);
        int level = m.has("level") ? Math.max(5, Math.min(100, m.optInt("level"))) : p.getInt("ev_level", 60);
        if (from == to) return no("Вечер не может длиться круглые сутки: скажите, с какого часа и до какого.");
        p.edit().putBoolean("evening", true).putInt("ev_from", from).putInt("ev_to", to).putInt("ev_level", level).apply();
        return yes("Вечерний режим: с " + from + ":00 до " + to + ":00 яркость " + level + " и звук «Чистый голос», утром верну как было."
                + (inHours(from, to) ? " Сейчас уже вечер: приглушу на главном экране или когда включите телевизор." : ""));
    }

    private static long onSince;
    private static String home;

    /** The launcher is in front: nothing is being browsed that a settings page would cover. */
    private static boolean homeInFront() {
        if (home == null) {
            android.content.pm.ResolveInfo r = app.getPackageManager().resolveActivity(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0);
            home = r == null || r.activityInfo == null ? "" : r.activityInfo.packageName;
        }
        return !home.isEmpty() && home.equals(LinkService.foreground());
    }

    private static boolean inHours(int from, int to) {
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return from < to ? h >= from && h < to : h >= from || h < to;
    }

    private static void eveningTick() {
        SharedPreferences p = prefs();
        if (!p.getBoolean("evening", false) || LinkAccessibility.instance == null) return;
        boolean night = inHours(p.getInt("ev_from", 22), p.getInt("ev_to", 7));
        String phase = night ? "night" : "day";
        if (phase.equals(p.getString("ev_phase", "day"))) return;
        p.edit().putString("ev_phase", phase).apply();   // once per switch, even if a page fails
        LinkService.journal("[вечерний режим] " + (night ? "вечер: приглушаю" : "утро: возвращаю"));
        TvSettings.evening(app, night, p.getInt("ev_level", 60));
    }

    // ---- night volume ---------------------------------------------------------------------------------------

    /** «включи ночной режим»: on/off, the cap (percent) and the hours (from, to: 0–23). */
    static Object[] night(JSONObject m) {
        SharedPreferences p = prefs();
        if (!m.optBoolean("on", true)) {
            p.edit().putBoolean("night", false).apply();
            return yes("Ночной режим выключен.");
        }
        int cap = m.has("cap") ? Math.max(1, Math.min(100, m.optInt("cap"))) : p.getInt("cap", 15);
        int from = m.has("from") ? Math.floorMod(m.optInt("from"), 24) : p.getInt("from", 23);
        int to = m.has("to") ? Math.floorMod(m.optInt("to"), 24) : p.getInt("to", 7);
        p.edit().putBoolean("night", true).putInt("cap", cap).putInt("from", from).putInt("to", to).apply();
        holdNightCap();
        return yes("Ночной режим включён: " + (from == to ? "круглые сутки" : "с " + from + ":00 до " + to + ":00") + " громкость не выше " + cap + "."
                + (nightNow() ? " Он уже действует." : ""));
    }

    static boolean nightNow() {
        SharedPreferences p = prefs();
        if (!p.getBoolean("night", false)) return false;
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY), from = p.getInt("from", 23), to = p.getInt("to", 7);
        return from == to || (from < to ? h >= from && h < to : h >= from || h < to);
    }

    /** The highest volume (percent) allowed right now: the night cap, else 100. */
    static int volumeCap() {
        return app != null && nightNow() ? prefs().getInt("cap", 15) : 100;
    }

    private static void holdNightCap() {
        if (app == null || !nightNow()) return;
        AudioManager am = app.getSystemService(AudioManager.class);
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int cap = (int) Math.floor(prefs().getInt("cap", 15) * max / 100.0);
        if (am.getStreamVolume(AudioManager.STREAM_MUSIC) > cap) {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, cap, AudioManager.FLAG_SHOW_UI);
        }
    }

    // ---- reminders ------------------------------------------------------------------------------------------

    private static final java.util.List<ScheduledFuture<?>> reminders = new java.util.ArrayList<>();

    /**
     * «напомни через 20 минут вынуть пиццу», «напомни в 21:30 позвонить маме», «покажи на экране …» (now).
     * m: text, ms (from now) or at ("21:30"), pause (pause what plays), cancel.
     */
    static synchronized Object[] remind(JSONObject m) {
        if (m.optBoolean("cancel")) {
            int n = 0;
            for (ScheduledFuture<?> f : reminders) if (f.cancel(false)) n++;
            reminders.clear();
            return yes(n > 0 ? "Напоминания отменены." : "Напоминаний не было.");
        }
        String text = m.optString("text").replaceAll("\\s+", " ").trim();
        if (text.isEmpty()) return no("О чём напомнить?");
        if (text.length() > 120) text = text.substring(0, 120);
        text = Character.toUpperCase(text.charAt(0)) + text.substring(1);
        final boolean pause = m.optBoolean("pause");
        long delay = Math.max(0, m.optLong("ms"));
        String at = m.optString("at");
        Calendar when = Calendar.getInstance();
        Matcher hm = Pattern.compile("^(\\d{1,2}):(\\d{2})$").matcher(at);
        if (hm.find()) {
            int h = Integer.parseInt(hm.group(1)), mi = Integer.parseInt(hm.group(2));
            if (h > 23 || mi > 59) return no("Не поняла время.");
            Calendar t = Calendar.getInstance();
            t.set(Calendar.HOUR_OF_DAY, h);
            t.set(Calendar.MINUTE, mi);
            t.set(Calendar.SECOND, 0);
            if (t.getTimeInMillis() <= System.currentTimeMillis()) t.add(Calendar.DAY_OF_MONTH, 1);
            delay = t.getTimeInMillis() - System.currentTimeMillis();
        }
        if (delay > 24 * 3600000L) return no("Напоминаю не дальше чем на сутки вперёд.");
        final String say = text;
        if (delay < 1000) {
            if (pause) Actions.pauseMedia(app);
            show(say, 15000);
            return yes("Показала на экране.");
        }
        reminders.removeIf(f -> f.isDone());
        final long due = System.currentTimeMillis() + delay;
        reminders.add(CLOCK.schedule(() -> {
            // timers stand still while the TV sleeps: one that comes much later than asked is dropped
            if (System.currentTimeMillis() - due > 120000) { LinkService.journal("[напоминание] пропущено, ТВ спал: " + say); return; }
            LinkService.journal("[напоминание] " + say);
            if (!Actions.isOn(app)) return;   // the TV is off: Alice's own reminders are for that
            if (pause) Actions.pauseMedia(app);
            show("Напоминание: " + say, 30000);
        }, delay, TimeUnit.MILLISECONDS));
        when.setTimeInMillis(System.currentTimeMillis() + delay);
        String hhmm = String.format(Locale.ROOT, "%d:%02d", when.get(Calendar.HOUR_OF_DAY), when.get(Calendar.MINUTE));
        return yes("Напомню на экране в " + hhmm + ": " + say + (pause ? ", и поставлю паузу." : "."));
    }

    private static Object[] yes(String say) {
        return new Object[]{true, say};
    }

    private static Object[] no(String say) {
        return new Object[]{false, say};
    }
}
