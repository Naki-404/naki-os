package dev.naki.link;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

/**
 * Commands from naki-cloud — the «Наки» skill and «Умный дом»: each one does a single, allow-listed thing on
 * the TV and returns a short sentence for Alice to say (and, for «Умный дом» polls, data). Runs on its own
 * thread (some steps wait for an app to open).
 * Search text is only ever typed into a search box or put in a search link; nothing is executed.
 */
final class CloudCommands {
    static final String KINOPOISK = "ru.kinopoisk.tv";
    static final String YOUTUBE = "com.google.android.youtube.tv";

    private CloudCommands() {}

    /** Result: [ok, say] or [ok, say, data]. */
    static Object[] run(Context c, JSONObject m) {
        String cmd = m.optString("cmd");
        try {
            switch (cmd) {
                case "sh_devices": return new Object[]{true, "", new JSONObject().put("apps", Devices.apps(c.getPackageManager()))};
                case "sh_state": return new Object[]{true, "", state(c)};
                case "wake": {
                    boolean was = Actions.isOn(c);
                    Actions.wake(c);
                    return ok(was ? "Телевизор уже включён." : "Включаю телевизор.");
                }
                case "volume_rel": {
                    int level = Math.max(0, Math.min(100, volumePercent(c) + m.optInt("delta")));
                    Actions.setVolume(c, level / 100.0);
                    return ok("Громкость " + level + ".");
                }
                case "open_app": {
                    String pkg = m.optString("pkg");
                    if (!installed(c, pkg)) return no("Такого приложения на телевизоре нет.");
                    Actions.openApp(c, pkg);
                    return ok("Открываю " + m.optString("app", "приложение") + ".");
                }
                case "search": return search(c, m.optString("query").trim(), m.optString("pkg", ""));
                case "play_first": return playFirst(c);
                case "nav": {
                    if (LinkAccessibility.instance == null) return no("Нет доступа к экрану: включите службу Naki Link.");
                    String dir = m.optString("dir");
                    int n = Math.max(1, Math.min(10, m.optInt("n", 1)));
                    int action = "up".equals(dir) ? AccessibilityService.GLOBAL_ACTION_DPAD_UP
                            : "down".equals(dir) ? AccessibilityService.GLOBAL_ACTION_DPAD_DOWN
                            : "left".equals(dir) ? AccessibilityService.GLOBAL_ACTION_DPAD_LEFT
                            : "right".equals(dir) ? AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT
                            : AccessibilityService.GLOBAL_ACTION_DPAD_CENTER;
                    for (int i = 0; i < n; i++) {
                        if (i > 0) sleep(180);
                        Actions.globalAction(action);
                    }
                    return ok("center".equals(dir) ? "Ок." : "Готово.");
                }
                case "pause": return playback(c, "pause");
                case "resume": return playback(c, "play");
                case "stop": return playback(c, "stop");
                case "next": return playback(c, "next");
                case "prev": return playback(c, "prev");
                case "seek_rel": return seek(c, m.optLong("ms"), true);
                case "seek_abs": return seek(c, m.optLong("ms"), false);
                case "what_playing": {
                    MediaController mc = NakiMedia.current(c, LinkService.foreground());
                    String t = mc == null ? null : NakiMedia.title(mc);
                    if (t == null) return ok("Сейчас ничего не играет.");
                    long pos = NakiMedia.position(mc), dur = NakiMedia.duration(mc);
                    return ok("Сейчас идёт: " + t + (dur > 0 ? ". " + NakiMedia.clock(pos) + " из " + NakiMedia.clock(dur) + "." : "."));
                }
                case "volume_set": {
                    int level = Math.max(0, Math.min(100, m.optInt("level")));
                    Actions.setVolume(c, level / 100.0);
                    return ok("Громкость " + level + ".");
                }
                case "volume_up": case "volume_down": {
                    AudioManager am = c.getSystemService(AudioManager.class);
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int step = Math.max(1, Math.min(50, m.optInt("step", 3)));
                    int now = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                    int target = Math.max(0, Math.min(max, now + ("volume_up".equals(cmd) ? step : -step)));
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI);
                    return ok("Громкость " + Math.round(target * 100.0 / max) + ".");
                }
                case "mute": Actions.adjustVolume(c, AudioManager.ADJUST_MUTE); return ok("Звук выключен.");
                case "unmute": Actions.adjustVolume(c, AudioManager.ADJUST_UNMUTE); return ok("Звук включён.");
                case "back": Actions.globalAction(AccessibilityService.GLOBAL_ACTION_BACK); return ok("Назад.");
                case "home": Actions.home(c); return ok("На главный экран.");
                case "tv_off": Actions.sleep(c); return ok("Выключаю телевизор.");
                default: return no("Эту команду я пока не умею.");
            }
        } catch (RuntimeException | org.json.JSONException e) {
            return no("Не получилось: " + e.getClass().getSimpleName());
        }
    }

    // ---- «Умный дом» state ----------------------------------------------------------------------------

    /** What «Дом с Алисой» shows: screen on, volume 0–100, mute, pause, the app in front and the app ids. */
    private static JSONObject state(Context c) throws org.json.JSONException {
        AudioManager am = c.getSystemService(AudioManager.class);
        MediaController mc = NakiMedia.current(c, LinkService.foreground());
        PlaybackState ps = mc == null ? null : mc.getPlaybackState();
        boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
        return new JSONObject()
                .put("on", Actions.isOn(c))
                .put("volume", volumePercent(c))
                .put("muted", am.isStreamMute(AudioManager.STREAM_MUSIC))
                .put("paused", !playing)
                .put("front", LinkService.foreground())
                .put("apps", Devices.appIds(c.getPackageManager()));
    }

    private static int volumePercent(Context c) {
        AudioManager am = c.getSystemService(AudioManager.class);
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        return (int) Math.round(am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100.0 / max);
    }

    // ---- search -------------------------------------------------------------------------------------

    private static Object[] search(Context c, String query, String pkg) {
        if (query.isEmpty()) return no("Что найти?");
        if (query.length() > 100) query = query.substring(0, 100);
        if (pkg.isEmpty()) {
            String front = LinkService.foreground();
            pkg = KINOPOISK.equals(front) ? KINOPOISK : YOUTUBE;
        }
        if (YOUTUBE.equals(pkg)) {
            Intent i = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query)))
                    .setPackage(YOUTUBE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Actions.wake(c);
            c.startActivity(i);
            return ok("Ищу «" + query + "» на Ютубе. Скажите «включи первое», чтобы запустить.");
        }
        if (KINOPOISK.equals(pkg)) {
            // Takes a few seconds (open the app, reach its search, type): answer Alice now, finish on the TV.
            final String q = query;
            new Thread(() -> {
                Object[] r = searchKinopoisk(c, q);
                LinkService.journal("[search kinopoisk] " + r[1]);
            }, "naki-kp-search").start();
            return ok("Ищу «" + query + "» в Кинопоиске.");
        }
        return no("В этом приложении искать я пока не умею. Могу на Ютубе или в Кинопоиске.");
    }

    /**
     * Kinopoisk has no search link: open it, get to its search screen (Back from a title card leads there,
     * or the "Поиск" item of its menu), then type into the search box — or press its on-screen keys.
     */
    private static Object[] searchKinopoisk(Context c, String query) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
        if (!installed(c, KINOPOISK)) return no("Кинопоиска нет на телевизоре.");
        if (!KINOPOISK.equals(a.frontPackage())) {
            Actions.openApp(c, KINOPOISK);
            if (!waitFront(a, KINOPOISK, 8000)) return no("Кинопоиск не открылся.");
            sleep(2500);
        }
        for (int attempt = 0; attempt < 4; attempt++) {
            AccessibilityNodeInfo field = a.findEditable();
            if (field != null && LinkAccessibility.setText(field, query)) {
                return ok("Ищу «" + query + "» в Кинопоиске. Скажите «включи первое», чтобы открыть.");
            }
            if (a.findLabel("Й", "Ц", "У") != null) {   // its on-screen keyboard is up
                AccessibilityNodeInfo erase = a.findLabel("Стереть", "Удалить", "Очистить");
                if (erase != null) LinkAccessibility.click(erase);
                if (a.typeOnKeyboard(query)) return ok("Ищу «" + query + "» в Кинопоиске.");
            }
            AccessibilityNodeInfo searchItem = a.findLabel("Поиск", "Search");
            if (searchItem != null) LinkAccessibility.click(searchItem);
            else Actions.globalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            sleep(1500);
        }
        return no("Не нашла поиск в Кинопоиске. Откройте его вручную, а я впишу запрос.");
    }

    /**
     * "Включи первое": the remote's OK on whatever has focus (right after a search that is the first result).
     * YouTube draws everything itself, so a click through the window tree does not reach it — the OK key does.
     * On a cold start YouTube first asks which profile to use; OK picks the focused one and the search results
     * follow, so if nothing started playing a moment later, OK is pressed once more.
     */
    private static Object[] playFirst(Context c) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
        String front = a.frontPackage();
        if (KINOPOISK.equals(front)) {
            // Title page: its watch button. Search screen: the first card under the keyboard.
            boolean keyboard = a.findLabel("Й", "Ц", "У") != null;
            // Never press into a purchase: a title outside the current subscription shows an offer or a price.
            if (!keyboard && a.screenHas("бесплатно", "в месяц", "оформить", "купить", "аренда", "₽", "₸", "попробовать"))
                return no("Этот фильм не входит в подписку — покупку или пробный период я не включаю. Это можно сделать пультом.");
            AccessibilityNodeInfo watch = keyboard ? null : a.findStarting("Смотреть", "Продолжить просмотр", "Продолжить");
            if (watch != null && LinkAccessibility.click(watch)) return ok("Включаю.");
            AccessibilityNodeInfo card = a.firstCardBelow("Рус", "Eng", "123+", "Я", "Ю");
            if (card != null) {
                if (LinkAccessibility.click(card)) return ok("Открываю. Скажите «включи», чтобы смотреть.");
                card.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER);
                return ok("Открываю. Скажите «включи», чтобы смотреть.");
            }
        }
        if (!YOUTUBE.equals(front) && a.clickFocused()) return ok("Включаю.");
        final String before = playingSignature(c, front);
        Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER);
        if (YOUTUBE.equals(front)) {
            new Thread(() -> {
                sleep(3500);
                String after = playingSignature(c, front);
                if (after.equals(before) && !after.startsWith("playing")) {
                    Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER);
                    LinkService.journal("[play_first] ещё раз ОК (выбор профиля Ютуба)");
                }
            }, "naki-play-first").start();
        }
        return ok("Включаю.");
    }

    /** State and title of the app's media session, to tell whether a key press started something. */
    private static String playingSignature(Context c, String pkg) {
        MediaController mc = NakiMedia.current(c, pkg);
        if (mc == null || !mc.getPackageName().equals(pkg)) return "none";
        PlaybackState s = mc.getPlaybackState();
        int st = s == null ? 0 : s.getState();
        boolean active = st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
                || st == PlaybackState.STATE_CONNECTING;
        return (active ? "playing" : "idle" + st) + ":" + NakiMedia.title(mc);
    }

    // ---- playback -----------------------------------------------------------------------------------

    private static Object[] playback(Context c, String what) {
        MediaController mc = NakiMedia.current(c, LinkService.foreground());
        if (mc == null) {
            // No session visible (or no access yet): the same keys the remote sends.
            int key = "pause".equals(what) ? KeyEvent.KEYCODE_MEDIA_PAUSE : "play".equals(what) ? KeyEvent.KEYCODE_MEDIA_PLAY
                    : "stop".equals(what) ? KeyEvent.KEYCODE_MEDIA_STOP : "next".equals(what) ? KeyEvent.KEYCODE_MEDIA_NEXT
                    : KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            Actions.mediaKey(c, key);
            return ok(sayFor(what));
        }
        MediaController.TransportControls tc = mc.getTransportControls();
        switch (what) {
            case "pause": tc.pause(); break;
            case "play": tc.play(); break;
            case "stop": tc.stop(); break;
            case "next": if (!NakiMedia.can(mc, PlaybackState.ACTION_SKIP_TO_NEXT)) return no("Этот плеер не умеет переключать вперёд."); tc.skipToNext(); break;
            default: if (!NakiMedia.can(mc, PlaybackState.ACTION_SKIP_TO_PREVIOUS)) return no("Этот плеер не умеет переключать назад."); tc.skipToPrevious(); break;
        }
        return ok(sayFor(what));
    }

    private static String sayFor(String what) {
        switch (what) {
            case "pause": return "Пауза.";
            case "play": return "Продолжаю.";
            case "stop": return "Остановила.";
            case "next": return "Следующее.";
            default: return "Предыдущее.";
        }
    }

    private static Object[] seek(Context c, long ms, boolean relative) {
        MediaController mc = NakiMedia.current(c, LinkService.foreground());
        if (mc == null) return no("Не вижу плеер. Включите видео и повторите.");
        if (!NakiMedia.can(mc, PlaybackState.ACTION_SEEK_TO)) return no("Этот плеер не даёт перематывать.");
        long dur = NakiMedia.duration(mc);
        long target = relative ? NakiMedia.position(mc) + ms : ms;
        if (dur > 0) target = Math.min(target, Math.max(0, dur - 1000));
        target = Math.max(0, target);
        mc.getTransportControls().seekTo(target);
        String where = NakiMedia.clock(target);
        if (!relative) return ok("Перематываю на " + where + ".");
        long s = Math.abs(ms) / 1000;
        String amount = s >= 3600 ? (s / 3600) + " ч " + (s % 3600 / 60) + " мин" : s >= 60 ? (s / 60) + " мин" + (s % 60 > 0 ? " " + (s % 60) + " с" : "") : s + " с";
        return ok((ms >= 0 ? "Вперёд на " : "Назад на ") + amount + ", теперь " + where + ".");
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private static boolean installed(Context c, String pkg) {
        return c.getPackageManager().getLeanbackLaunchIntentForPackage(pkg) != null
                || c.getPackageManager().getLaunchIntentForPackage(pkg) != null;
    }

    private static boolean waitFront(LinkAccessibility a, String pkg, long ms) {
        long until = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < until) {
            if (pkg.equals(a.frontPackage())) return true;
            sleep(250);
        }
        return false;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    private static Object[] ok(String say) { return new Object[]{true, say}; }

    private static Object[] no(String say) { return new Object[]{false, say}; }
}
