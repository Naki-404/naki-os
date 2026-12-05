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

    /**
     * Screens where a voice must not press, move the focus or type: the Play Store (purchases, installs), the package
     * installer and the permission dialogs, System UI (the «Разрешить отладку по USB?» dialog) and the settings.
     * Only the cloud's own commands (nav, press, pick, play_first, type_text) are checked here. TvSettings walks the
     * picture and sound pages with Actions.globalAction and LinkAccessibility.press directly and never comes
     * through these commands, so its own steps keep working.
     */
    static final java.util.Set<String> GUARDED = new java.util.HashSet<>(java.util.Arrays.asList(
            "com.android.vending", "com.google.android.packageinstaller", "com.android.packageinstaller",
            "com.google.android.permissioncontroller", "com.android.permissioncontroller", "com.android.systemui",
            "com.android.settings", "com.android.tv.settings"));
    static final String GUARDED_SAY = "На этом экране управлять голосом нельзя — это системное окно.";

    /** null when a voice may press and type on the screen in front; else what to say. */
    static String guard(LinkAccessibility a) {
        for (String pkg : a.keyWindowPackages()) {
            if (GUARDED.contains(pkg)) {
                LinkService.journal("[защита] отказ: впереди " + pkg);
                return GUARDED_SAY;
            }
        }
        return null;
    }

    /**
     * Every command from the cloud that does something starts a new generation: background work of an older one
     * (typing a search, walking to an episode) stops at its next pause, so a new request or «хватит» ends it.
     */
    private static volatile int generation;
    private static final ThreadLocal<Integer> MINE = new ThreadLocal<>();
    private static final class Cancelled extends RuntimeException {
        Cancelled() { super(null, null, false, false); }
    }

    /** A command's background work: a failure goes to the journal instead of taking the whole app down. */
    static Thread safeThread(Runnable r, String name) {
        final int g = generation;
        return new Thread(() -> {
            MINE.set(g);
            try {
                r.run();
            } catch (Cancelled e) {
                LinkService.journal("[" + name + "] остановлено: пришла новая команда");
            } catch (RuntimeException e) {
                LinkService.journal("[" + name + "] ошибка: " + e);
            }
        }, name);
    }

    /** In background work: stop here if a newer command came. */
    static void checkCancelled() {
        Integer g = MINE.get();
        if (g != null && g != generation) throw new Cancelled();
    }

    /** Result: [ok, say] or [ok, say, data]. */
    static Object[] run(Context c, JSONObject m) {
        String cmd = m.optString("cmd");
        // looks at the screen or state do not interrupt anything; everything else supersedes older background work
        if (!java.util.Arrays.asList("screen", "what_playing", "sh_state", "sh_devices", "catalog", "history", "limit_left", "update_check").contains(cmd)) generation++;
        try {
            switch (cmd) {
                case "cancel": return ok("Остановила.");
                case "sh_devices": return new Object[]{true, "", new JSONObject().put("apps", Devices.apps(c.getPackageManager()))
                        .put("inputs", TvControl.inputsJson(c))};
                case "input": return TvControl.switchInput(c, m);
                case "settings": return TvControl.settings(c, m.optString("page", "main"));
                case "quick_menu": return TvControl.quickMenu(c);
                case "type_text": {
                    LinkAccessibility a = LinkAccessibility.instance;
                    if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
                    String blocked = guard(a);
                    if (blocked != null) return no(blocked);
                    return TvControl.type(m.optString("text").trim());
                }
                case "sleep_timer": {
                    // «отмени таймер» also cancels «выключи после этой серии»
                    if (m.optLong("ms") <= 0 && Watcher.sleepAfterOn()) {
                        TvControl.sleepTimer(c, 0);
                        return Watcher.sleepAfter(c, 0);
                    }
                    return TvControl.sleepTimer(c, m.optLong("ms"));
                }
                case "sleep_after": return Watcher.sleepAfter(c, m.optInt("n", 1));
                case "update_check": return Updater.check(c);
                case "memory": return Memory.command(c, m.optBoolean("clean"));
                case "update_link": return Updater.update(c);
                case "history": return Watcher.history(m.optString("title").trim(), m.optString("day"));
                case "resume_last": return resumeLast(c, m.optString("title").trim(), m.optString("key"));
                case "limit": return Watcher.limit(m.optLong("ms"));
                case "limit_left": return Watcher.limitLeft();
                case "night": return Watcher.night(m);
                case "evening": return Watcher.evening(m);
                case "remind": return Watcher.remind(m);
                case "picture": return TvSettings.picture(c, m);
                case "sound_mode": return TvSettings.soundMode(c, m.optString("mode"));
                case "scene": return TvSettings.scene(c, m.optString("name"));
                case "tracks": return tracks(c, m.optString("kind"), m.optString("want"));
                case "yt_video": return youtubeVideo(c, m.optString("video"), m.optString("title"), m.optString("channel"));
                case "sh_state": return new Object[]{true, "", state(c)};
                case "wake": {
                    boolean was = Actions.isOn(c);
                    Actions.wake(c);
                    return ok(was ? "Телевизор уже включён." : "Включаю телевизор.");
                }
                case "volume_rel": return setVolume(c, volumePercent(c) + m.optInt("delta"));
                case "open_app": {
                    String pkg = m.optString("pkg");
                    if (pkg.isEmpty() && !m.optString("name").isEmpty()) {
                        // any installed app, by how its name sounds
                        pkg = TvControl.findApp(c, m.optString("name"));
                        if (pkg == null) return no("Не нашла на телевизоре приложение «" + m.optString("name") + "».");
                        Actions.openApp(c, pkg);
                        CharSequence label = c.getPackageManager().getApplicationLabel(c.getPackageManager().getApplicationInfo(pkg, 0));
                        return ok("Открываю " + label + ".");
                    }
                    if (!installed(c, pkg)) return no("Такого приложения на телевизоре нет.");
                    Actions.openApp(c, pkg);
                    return ok("Открываю " + m.optString("app", "приложение") + ".");
                }
                case "search": return search(c, m.optString("query").trim(), m.optString("pkg", ""));
                case "play_first": return playFirst(c);
                case "press": return press(c, m.optString("text").trim(), m.optBoolean("apps"), m.optBoolean("title"), m.optBoolean("home"));
                case "watch": return watch(c, m.optString("title").trim(), m.optString("alt").trim(), m.optString("pkg", ""));
                case "episode": return episode(c, m.optString("title").trim(), m.optString("alt").trim(),
                        m.optInt("season", 0), m.optInt("episode", 0), m.optInt("step", 0), m.optString("last").trim());
                case "catalog": {   // Kinopoisk's catalogue for the cloud: titles, original titles, ratings
                    org.json.JSONArray items = new org.json.JSONArray();
                    for (java.util.Map<String, String> r : Kinopoisk.rows(c, m.optString("query").trim())) {
                        items.put(new JSONObject().put("title", r.get("suggest_text_1")).put("alt", r.get("suggest_text_2"))
                                .put("rating", r.get("suggest_rating_score")));
                        if (items.length() >= 8) break;
                    }
                    return new Object[]{true, "", new JSONObject().put("items", items)};
                }
                case "screen": {    // what is on the screen, briefly, so the model can name real buttons
                    LinkAccessibility a = LinkAccessibility.instance;
                    if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
                    return new Object[]{true, "", a.brief(40)};
                }
                case "pick": return pick(c, Math.max(2, Math.min(20, m.optInt("n", 2))));
                case "nav": {
                    LinkAccessibility a = LinkAccessibility.instance;
                    if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
                    String blocked = guard(a);   // the arrows and OK too: OK on «Разрешить» is all it takes
                    if (blocked != null) return no(blocked);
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
                    // the title also goes back as data: the cloud keeps it for «кто там играет?»
                    return new Object[]{true, "Сейчас идёт: " + t + (dur > 0 ? ". " + NakiMedia.clock(pos) + " из " + NakiMedia.clock(dur) + "." : "."),
                            new JSONObject().put("title", t).put("app", mc.getPackageName())};
                }
                case "volume_set": return setVolume(c, m.optInt("level"));
                case "volume_up": case "volume_down": {
                    AudioManager am = c.getSystemService(AudioManager.class);
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int step = Math.max(1, Math.min(50, m.optInt("step", 3)));
                    int now = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                    int target = Math.max(0, Math.min(max, now + ("volume_up".equals(cmd) ? step : -step)));
                    int cap = (int) Math.floor(Watcher.volumeCap() * max / 100.0);
                    if ("volume_up".equals(cmd) && target > cap) {
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(now, cap), AudioManager.FLAG_SHOW_UI);
                        return ok("Ночной режим: громче " + Watcher.volumeCap() + " не делаю.");
                    }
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
        } catch (RuntimeException | org.json.JSONException | android.content.pm.PackageManager.NameNotFoundException e) {
            return no("Не получилось: " + e.getClass().getSimpleName());
        }
    }

    // ---- «Умный дом» state ----------------------------------------------------------------------------

    /**
     * The state the TV pushes to the cloud ({t:"state"}): screen on, volume 0–100, mute, pause, scene, and what plays
     * (title and the player's package; null when nothing does or the screen is off).
     */
    static JSONObject liveState(Context c) throws org.json.JSONException {
        AudioManager am = c.getSystemService(AudioManager.class);
        boolean on = Actions.isOn(c);
        MediaController mc = on ? NakiMedia.current(c, LinkService.foreground()) : null;
        PlaybackState ps = mc == null ? null : mc.getPlaybackState();
        boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
        String title = mc == null ? null : NakiMedia.title(mc);
        if (title != null && title.length() > 200) title = title.substring(0, 200);
        return new JSONObject()
                .put("on", on)
                .put("volume", volumePercent(c))
                .put("muted", am.isStreamMute(AudioManager.STREAM_MUSIC))
                .put("paused", !playing)
                .put("scene", TvSettings.sceneNow(c))
                .put("title", title == null ? JSONObject.NULL : title)
                .put("app", mc == null || title == null ? JSONObject.NULL : mc.getPackageName());
    }

    /** What «Дом с Алисой» asks for (sh_state): the live state, the app in front and the app ids. */
    static JSONObject state(Context c) throws org.json.JSONException {
        return liveState(c)
                .put("front", LinkService.foreground())
                .put("apps", Devices.appIds(c.getPackageManager()));
    }

    /** Volume in percent, kept under the night cap. */
    private static Object[] setVolume(Context c, int level) {
        level = Math.max(0, Math.min(100, level));
        int cap = Watcher.volumeCap();
        if (level > cap) {
            Actions.setVolume(c, cap / 100.0);
            return ok("Ночной режим: громкость " + cap + ", громче не делаю.");
        }
        Actions.setVolume(c, level / 100.0);
        return ok("Громкость " + level + ".");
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
            safeThread(() -> {
                Object[] r = searchKinopoisk(c, q);
                LinkService.journal("[search kinopoisk] " + r[1]);
            }, "naki-kp-search").start();
            return ok("Ищу «" + query + "» в Кинопоиске.");
        }
        return no("В этом приложении искать я пока не умею. Могу на Ютубе или в Кинопоиске.");
    }

    /**
     * "Включи Интерстеллар", "включи второй" after a recommendation. In Kinopoisk the title is looked up in its own
     * catalogue (exact title or the original one) and opened by its link — no typing, no guessing which card is
     * first — then its watch button is pressed unless the page offers a purchase or a trial. A title the catalogue
     * does not know is typed into its search instead. Without Kinopoisk: YouTube's search and its first video.
     * alt: the original title, if the cloud knows it ("Interstellar").
     */
    /** The title from Kinopoisk's catalogue: open its page, then its watch button. null if the catalogue has no such title. */
    private static Object[] fromCatalog(Context c, String title, String alt, boolean exactOnly) {
        if (!installed(c, KINOPOISK)) return null;
        java.util.Map<String, String> row = Kinopoisk.find(c, title, alt, exactOnly);
        if (row == null) return null;
        String name = row.get("suggest_text_1");
        Actions.wake(c);
        if (!Kinopoisk.open(c, row)) return null;
        safeThread(() -> LinkService.journal("[watch «" + name + "»] " + watchOnCard(c)[1]), "naki-watch").start();
        return ok("Открываю «" + name + "» в Кинопоиске.");
    }

    private static Object[] watch(Context c, String title, String alt, String pkg) {
        if (title.isEmpty()) return no("Что включить?");
        if (title.length() > 100) title = title.substring(0, 100);
        if (pkg.isEmpty()) pkg = installed(c, KINOPOISK) ? KINOPOISK : YOUTUBE;
        if (KINOPOISK.equals(pkg)) {
            Object[] r = fromCatalog(c, title, alt, false);
            if (r != null) return r;
        }
        final String q = title;
        if (YOUTUBE.equals(pkg)) {
            Object[] r = search(c, q, YOUTUBE);
            if (!(Boolean) r[0]) return r;
            safeThread(() -> {
                sleep(4500);
                LinkService.journal("[watch → первый результат] " + playFirst(c)[1]);
            }, "naki-watch").start();
            return ok("Ищу «" + q + "» на Ютубе и включаю первый результат.");
        }
        if (!KINOPOISK.equals(pkg)) return no("Включать фильмы я умею в Кинопоиске и на Ютубе.");
        // Not in the catalogue under that name: show Kinopoisk's own search for it, but do not start whatever
        // card comes first — it would be some other film. The user picks with «включи второй» or the remote.
        safeThread(() -> LinkService.journal("[watch → поиск] " + searchKinopoisk(c, q)[1]), "naki-watch").start();
        return ok("Точного «" + q + "» в каталоге Кинопоиска нет. Показываю поиск — скажите, какой включить.");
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
        // from deep inside (player → seasons → title page → menu) Back may be needed several times
        for (int attempt = 0; attempt < 7; attempt++) {
            AccessibilityNodeInfo field = a.findEditable();
            if (field != null && LinkAccessibility.setText(field, query)) {
                return ok("Ищу «" + query + "» в Кинопоиске. Скажите «включи первое», чтобы открыть.");
            }
            if (a.findLabel("Й", "Ц", "У") != null) {   // its on-screen keyboard is up: one try, never a retype loop
                clearKinopoiskQuery(a);
                String typed = a.typeOnKeyboard(query);
                return typed.isEmpty() ? no("Не получилось набрать «" + query + "» на клавиатуре Кинопоиска.")
                        : ok("Ищу «" + typed + "» в Кинопоиске.");
            }
            AccessibilityNodeInfo searchItem = a.findLabel("Поиск", "Search");
            if (searchItem != null) LinkAccessibility.click(searchItem);
            else Actions.globalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            sleep(1500);
        }
        return no("Не нашла поиск в Кинопоиске. Откройте его вручную, а я впишу запрос.");
    }

    /**
     * Kinopoisk keeps the last query in its search box and its "Удалить" key takes one letter: press it until the
     * box shows its placeholder again (otherwise the next title is typed after the previous one).
     */
    private static void clearKinopoiskQuery(LinkAccessibility a) {
        String before = null;
        for (int i = 0; i < 80; i++) {
            String now = a.textOfId("searchTextView");
            // empty shows a placeholder ("Голосовой поиск", "Поиск фильмов, сериалов и персон"); a press that changes
            // nothing means there was nothing to erase
            if (now == null || now.trim().isEmpty() || now.startsWith("Голосовой поиск") || now.startsWith("Поиск ")
                    || now.equals(before)) return;
            AccessibilityNodeInfo erase = a.findLabel("Удалить", "Стереть", "Очистить");
            if (erase == null || !LinkAccessibility.click(erase)) return;
            before = now;
            sleep(110);
        }
    }

    /**
     * On a Kinopoisk title page that was just opened: wait for it, then its watch button. Never a purchase:
     * a title outside the subscription shows an offer or a price, and then the page is left as it is.
     */
    private static Object[] watchOnCard(Context c) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану.");
        if (!waitFront(a, KINOPOISK, 8000)) return no("Кинопоиск не открылся.");
        for (int i = 0; i < 16; i++) {   // the page fills in over a second or two
            sleep(i == 0 ? 1500 : 500);   // first let the new page replace whatever Kinopoisk showed
            if (a.screenHas("бесплатно", "в месяц", "оформить", "купить", "аренда", "₽", "₸", "попробовать"))
                return no("Этот фильм не входит в подписку — покупку или пробный период я не включаю.");
            AccessibilityNodeInfo watch = a.findStarting("Смотреть", "Продолжить просмотр", "Продолжить");
            if (watch != null) return a.press(watch) ? ok("Включаю.") : no("Не получилось нажать «Смотреть».");
        }
        return no("Страница фильма открыта, кнопку «Смотреть» не нашла.");
    }

    // ---- series: «включи третью серию второго сезона», «предыдущая серия» ------------------------------

    /** Kinopoisk's player title: "Лунтик и его друзья — 2 сезон, 84 серия, Фотографии". */
    private static final java.util.regex.Pattern KP_EPISODE =
            java.util.regex.Pattern.compile("^(.+?) — (\\d+) сезон, (\\d+) серия");

    /** {series, season, number} of the episode Kinopoisk is playing (or paused on), or null. */
    private static String[] kinopoiskEpisode(Context c) {
        MediaController mc = NakiMedia.current(c, KINOPOISK);
        if (mc == null || !KINOPOISK.equals(mc.getPackageName())) return null;
        String t = NakiMedia.title(mc);
        java.util.regex.Matcher m = t == null ? null : KP_EPISODE.matcher(t);
        return m != null && m.find() ? new String[]{m.group(1).trim(), m.group(2), m.group(3)} : null;
    }

    /** What a Kinopoisk title page offers: "buy" (an offer or a price), "series", "film", or null until it loads. */
    private static String cardKind(LinkAccessibility a) {
        // A page fills in piece by piece: its buttons may come before its offer, so a yes must hold on a second look.
        String k = cardKindNow(a);
        if (k == null || "buy".equals(k)) return k;
        sleep(350);
        String again = cardKindNow(a);
        return k.equals(again) ? k : again == null ? null : cardKindNow(a);
    }

    private static String cardKindNow(LinkAccessibility a) {
        if (a.screenHas("бесплатно", "в месяц", "оформить", "купить", "аренда", "₽", "₸", "попробовать")) return "buy";
        // The main button comes together with the offer (if there is one); "Выбрать сезон" alone comes earlier.
        if (a.findStarting("Смотреть", "Продолжить") == null) return null;
        String count = a.textOfId("durationOrSeasonsCountText");
        boolean series = (count != null && count.contains("сезон")) || a.findStarting("Выбрать сезон", "Смотреть сериал") != null;
        return series ? "series" : "film";
    }

    /**
     * An episode of a series in Kinopoisk. The series comes from the catalogue (unnamed: the one playing). Its page
     * is opened first and checked — outside the subscription nothing is pressed; then the seasons screen opens on
     * the season (kpatv://seasons?filmId=…&seasonNumber=S, focus on its first episode) and the remote's right arrow
     * walks to the episode-th card. Without season and episode: the page's own button (on from where it stopped).
     */
    private static Object[] episode(Context c, String title, String alt, int season, int episode, int step, String last) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
        if (!installed(c, KINOPOISK)) return no("Сериалы я включаю в Кинопоиске, а его нет на телевизоре.");
        if (title.isEmpty()) {
            // unnamed: the series playing ("вторую серию" = of its season, "следующий сезон" = from its season),
            // else the one asked for last in this conversation
            String[] now = kinopoiskEpisode(c);
            if (now != null) {
                title = now[0];
                int playing = Integer.parseInt(now[1]);
                if (step != 0) { season = playing + step; episode = 1; }
                else if (season == 0 && episode > 0) season = playing;
            } else if (!last.isEmpty()) {
                title = last;
            } else {
                return no("Какой сериал включить?");
            }
        }
        if (step != 0 && season == 0) return no("Сначала включите сериал — тогда смогу переключить сезон.");
        if (season < 0 || (step < 0 && season == 0)) return no("Это первый сезон.");
        if (season < 0 || episode < 0 || season > 60 || episode > 400) return no("Такой серии нет.");
        java.util.List<java.util.Map<String, String>> rows = Kinopoisk.candidates(c, title, alt, false);
        if (rows.isEmpty()) return no("Не нашла сериал «" + title + "» в Кинопоиске.");
        final java.util.List<java.util.Map<String, String>> tries = new java.util.ArrayList<>(rows.subList(0, Math.min(3, rows.size())));
        final int s = season == 0 ? 1 : season, e = Math.max(1, episode);
        final boolean fromStart = season == 0 && episode == 0;
        final String what = fromStart ? "." : ": " + s + " сезон, " + e + " серия.";
        Actions.wake(c);
        // The first match is checked while Alice waits, so she can say yes or no; the rest goes on in the background.
        final String name = tries.get(0).get("suggest_text_1");
        final String kind = openCard(c, a, tries.get(0), 1500);
        if ("buy".equals(kind)) return no("«" + name + "» не входит в подписку — покупку или пробный период я не включаю.");
        if ("film".equals(kind) && tries.size() == 1) return no("«" + name + "» — фильм, а не сериал. Скажите «включи фильм " + name + "».");
        final String asked = title;
        safeThread(() -> {
            // A film can share the name ("Лунтик. Обратная сторона Луны"): then the series is one of the other matches.
            for (int i = 0; i < tries.size(); i++) {
                java.util.Map<String, String> r = tries.get(i);
                String k = i == 0 ? kind : openCard(c, a, r, 6000);
                for (int w = 0; w < 15 && k == null; w++) { sleep(400); k = cardKind(a); }
                if ("film".equals(k)) continue;
                LinkService.journal("[сериал «" + r.get("suggest_text_1") + "»] " + ("buy".equals(k) ? "не входит в подписку"
                        : k == null ? "страница не открылась" : onSeries(c, a, r, k, s, e, fromStart)[1]));
                return;
            }
            LinkService.journal("[сериал «" + asked + "»] в каталоге только фильмы");
        }, "naki-episode").start();
        return ok("series".equals(kind) ? "Включаю «" + name + "»" + what : "Ищу сериал «" + title + "»" + what);
    }

    /** Opens a catalogue row's page and waits up to ms for what it offers (cardKind); null if it did not load. */
    private static String openCard(Context c, LinkAccessibility a, java.util.Map<String, String> row, long ms) {
        if (!Kinopoisk.open(c, row) || !waitFront(a, KINOPOISK, 6000)) return null;
        long until = System.currentTimeMillis() + ms;
        sleep(1200);   // let the new page replace whatever Kinopoisk showed before
        String kind = cardKind(a);
        while (kind == null && System.currentTimeMillis() < until) {
            sleep(300);
            kind = cardKind(a);
        }
        return kind;
    }

    /** On the series' page (kind: what it offered, null if not loaded yet): its own button, or the episode. */
    private static Object[] onSeries(Context c, LinkAccessibility a, java.util.Map<String, String> row, String kind,
                                     int s, int e, boolean fromStart) {
        if (fromStart) return watchOnCard(c);
        String filmId = Uri.parse(row.get("suggest_intent_data")).getQueryParameter("filmId");
        if (filmId == null || !filmId.matches("[0-9a-zA-Z]{6,64}")) return no("нет ссылки на сериал");
        return toEpisode(c, a, row.get("suggest_text_1"), filmId, s, e, kind);
    }

    private static Object[] toEpisode(Context c, LinkAccessibility a, String name, String filmId, int s, int e, String kind) {
        for (int i = 0; i < 20 && kind == null; i++) { sleep(400); kind = cardKind(a); }
        if (!"series".equals(kind)) return no("buy".equals(kind) ? "не входит в подписку" : "film".equals(kind) ? "это фильм" : "страница сериала не открылась");
        try {
            c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("kpatv://seasons?filmId=" + filmId + "&seasonNumber=" + s))
                    .setPackage(KINOPOISK).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException ex) {
            return no("сезоны не открылись: " + ex.getMessage());
        }
        // The season's row: "2 сезон, 50 серий" with the focus on its first card right below it.
        String head = s + " сезон, ";
        android.graphics.Rect row = null, focus = null;
        for (int i = 0; i < 20; i++) {
            sleep(400);
            row = a.boundsStarting(head);
            focus = a.focusBounds();
            if (row != null && focus != null && focus.top > row.top && focus.top - row.bottom < 160) break;
        }
        if (row == null) return no("у «" + name + "» нет " + s + " сезона");
        if (focus == null || focus.top < row.top || focus.top - row.bottom >= 160) return no("не нашла серии " + s + " сезона");
        AccessibilityNodeInfo label = a.findStarting(head);
        java.util.regex.Matcher cnt = java.util.regex.Pattern.compile("(\\d+) сери")
                .matcher(label == null || label.getText() == null ? "" : label.getText().toString());
        if (cnt.find() && e > Integer.parseInt(cnt.group(1))) return no("в " + s + " сезоне только " + cnt.group(1) + " серий");
        for (int k = 1; k < e; k++) {
            Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT);
            sleep(160);
        }
        sleep(500);
        android.graphics.Rect now = a.focusBounds();
        if (now == null || Math.abs(now.top - focus.top) > 40) return no("сбилась с ряда серий");
        return playFocused(c, a, "включено");
    }

    /** OK on the focused episode, then make sure it plays — a checkout page (Kinopoisk's offer) is left at once. */
    private static Object[] playFocused(Context c, LinkAccessibility a, String done) {
        Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER);
        boolean resumed = false;
        for (int i = 0; i < 24; i++) {
            sleep(500);
            if (a.screenHas("Оплатить картой", "Вы подключаете", "Сейчас спишется", "Добавить новую карту")) {
                Actions.globalAction(AccessibilityService.GLOBAL_ACTION_BACK);
                return no("Эта серия не входит в подписку — оплату я не открываю.");
            }
            if (playingSignature(c, KINOPOISK).startsWith("playing")) return ok(done);
            // an episode watched before asks first: on from where it stopped
            AccessibilityNodeInfo resume = resumed ? null : a.findLabel("Продолжить просмотр");
            if (resume != null && a.screenHas("Начать с начала")) {
                resumed = true;   // once: a second OK would land in the player that is starting
                sleep(300);
                a.press(resume);
            }
        }
        return ok("нажато, но плеер не подтвердил");
    }

    /**
     * «Предыдущая серия» in Kinopoisk's player: its media session's "previous" only restarts the episode, so the
     * player's own "Серии" list is opened (focus on the episode playing), one step left, OK.
     */
    private static Object[] previousEpisode(Context c) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null || !KINOPOISK.equals(a.frontPackage())) return null;
        String[] now = kinopoiskEpisode(c);
        if (now == null) return null;
        // the list takes a few seconds — longer than Alice waits — so it is walked in the background
        safeThread(() -> LinkService.journal("[предыдущая серия] " + stepBack(c, a, now[1])[1]), "naki-episode").start();
        return ok("Включаю предыдущую серию.");
    }

    private static Object[] stepBack(Context c, LinkAccessibility a, String season) {
        AccessibilityNodeInfo list = a.findLabel("Серии");
        // the player's panel hides after a few seconds and an arrow brings it back (at an episode's start the
        // first arrow may only move between "Смотреть заставку" and "Пропустить")
        for (int i = 0; i < 3 && list == null; i++) {
            Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_DOWN);
            sleep(900);
            list = a.findLabel("Серии");
        }
        if (list == null || !a.press(list)) return no("Не нашла список серий в плеере.");
        android.graphics.Rect focus = null;
        java.util.List<String> before = null;
        for (int i = 0; i < 12; i++) {
            sleep(300);
            focus = a.focusBounds();
            before = a.textsInside(focus);
            if (focus != null && a.boundsStarting(season + " сезон, ") != null && !before.isEmpty()) break;
        }
        if (focus == null || before == null || before.isEmpty()) return no("Список серий не открылся.");
        Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_LEFT);
        sleep(600);
        java.util.List<String> after = a.textsInside(a.focusBounds());
        if (after.isEmpty() || after.equals(before)) {
            Actions.globalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            return no("это первая серия сезона");
        }
        return playFocused(c, a, "включено");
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
        String blocked = guard(a);   // also when it runs seconds after a search: a system dialog may have come up
        if (blocked != null) return no(blocked);
        String front = a.frontPackage();
        if (KINOPOISK.equals(front)) {
            // Title page: its watch button. Search screen: the first card under the keyboard.
            boolean keyboard = a.findLabel("Й", "Ц", "У") != null;
            // Never press into a purchase: a title outside the current subscription shows an offer or a price.
            if (!keyboard && a.screenHas("бесплатно", "в месяц", "оформить", "купить", "аренда", "₽", "₸", "попробовать"))
                return no("Этот фильм не входит в подписку — покупку или пробный период я не включаю. Это можно сделать пультом.");
            AccessibilityNodeInfo watch = keyboard ? null : a.findStarting("Смотреть", "Продолжить просмотр", "Продолжить");
            if (watch != null && a.press(watch)) return ok("Включаю.");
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
            safeThread(() -> {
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

    /**
     * "Выбери второе видео": in Kinopoisk's search, the n-th card under the keyboard; elsewhere (YouTube's results
     * with the first one in focus, rows of a launcher) n−1 steps to the right and OK.
     */
    private static Object[] pick(Context c, int n) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
        String blocked = guard(a);
        if (blocked != null) return no(blocked);
        if (KINOPOISK.equals(a.frontPackage()) && a.findLabel("Й", "Ц", "У") != null) {
            java.util.List<AccessibilityNodeInfo> cards = a.cardsBelow("Рус", "Eng", "123+", "Я", "Ю");
            if (cards.size() >= n) {
                AccessibilityNodeInfo card = cards.get(n - 1);
                if (!LinkAccessibility.click(card)) {
                    card.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                    Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER);
                }
                return ok("Открываю " + n + "-й.");
            }
        }
        for (int i = 1; i < n; i++) {
            Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT);
            sleep(200);
        }
        sleep(150);
        Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER);
        return ok("Включаю " + n + "-й.");
    }

    /**
     * "Нажми поиск", "выбери основной аккаунт", "выбери Слабый герой": the item on screen with that name — its
     * text, description or view id (searchButton). Not on screen: an installed app by that name (apps), or the
     * title searched in Kinopoisk / YouTube and its first result opened (title). YouTube and Apple TV draw
     * everything themselves, so there only the profile picker (OK on the focused, main profile) and search work.
     */
    private static Object[] press(Context c, String text, boolean apps, boolean title, boolean home) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
        if (text.isEmpty()) return no("Что нажать?");
        String front = a.frontPackage();
        String said = LinkAccessibility.normLabel(text);
        // names of the app's own tabs and buttons (not a title to search for); short ones only as whole words
        boolean uiWord = said.matches(".*(поиск|найти|главн|домой|профил|аккаунт|учетн|настройк|каталог|подписк|магазин|"
                + "избран|заклад|спорт|музык|библиотек|канал|эфир|назад|далее|пропуст).*")
                || (" " + said + " ").matches(".* (тв|мое|мои|моё) .*");
        String blocked = guard(a);
        if (blocked != null) {
            // nothing on this screen is pressed; an app by that name may still be opened over it
            String pkg = apps && !uiWord ? TvControl.findApp(c, text) : null;
            if (pkg == null) return no(blocked);
            Actions.openApp(c, pkg);
            return ok("Открываю приложение.");
        }
        AccessibilityNodeInfo n = a.findNamed(text);
        // Kinopoisk's menu is not on a title page: step back to where it is (at most twice)
        for (int i = 0; n == null && uiWord && KINOPOISK.equals(front) && i < 2; i++) {
            Actions.globalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            sleep(900);
            n = a.findNamed(text);
        }
        if (n != null) {
            CharSequence l = n.getText() != null && n.getText().length() > 0 ? n.getText() : n.getContentDescription();
            String label = l == null || l.length() == 0 ? text : l.toString().trim();
            String low = label.toLowerCase(java.util.Locale.ROOT);
            if (low.matches(".*(купить|оформить|попробовать|бесплатно|аренд|₽|₸|руб).*"))
                return no("Кнопки покупки и подписки голосом не нажимаю. Это можно сделать пультом.");
            // walking the focus there takes a moment: answer now, press on the TV
            final AccessibilityNodeInfo target = n;
            safeThread(() -> LinkService.journal("[press] " + (a.press(target) ? "нажато" : "не получилось")), "naki-press").start();
            return ok("Нажимаю «" + (label.length() > 40 ? label.substring(0, 40) + "…" : label) + "».");
        }
        // YouTube draws itself; on its profile picker the main profile comes first and has focus
        if (YOUTUBE.equals(front) && said.matches(".*(аккаунт|профил|основн|главн|мой|мое|первый).*")) {
            Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER);
            return ok("Выбираю основной.");
        }
        if (apps && !uiWord) {
            String pkg = TvControl.findApp(c, text);
            if (pkg != null) {
                Actions.openApp(c, pkg);
                try {
                    return ok("Открываю " + c.getPackageManager().getApplicationLabel(c.getPackageManager().getApplicationInfo(pkg, 0)) + ".");
                } catch (android.content.pm.PackageManager.NameNotFoundException e) {
                    return ok("Открываю.");
                }
            }
        }
        if (said.matches("(поиск|найти|искать)") && YOUTUBE.equals(front))
            return no("Скажите «найди» и что искать — открою результаты на Ютубе.");
        if (title && !uiWord && (KINOPOISK.equals(front) || YOUTUBE.equals(front))) {
            final String pkg = front, q = text;
            if (KINOPOISK.equals(pkg)) return watch(c, q, "", KINOPOISK);   // the catalogue first, typing if unknown
            if (YOUTUBE.equals(pkg)) {
                Object[] r = search(c, q, pkg);
                if (!(Boolean) r[0]) return r;
            }
            safeThread(() -> {
                if (KINOPOISK.equals(pkg)) {
                    Object[] r = searchKinopoisk(c, q);
                    LinkService.journal("[press → поиск] " + r[1]);
                    if (!(Boolean) r[0]) return;
                    sleep(2500);   // the results show up a moment after the last key
                } else {
                    sleep(4500);
                }
                LinkService.journal("[press → первый результат] " + playFirst(c)[1]);
            }, "naki-press-title").start();
            return ok("Ищу «" + q + "» и открываю первый результат.");
        }
        if (home) {
            Actions.home(c);
            return ok("На главный экран.");
        }
        // «включи Интерстеллар» from anywhere: a title Kinopoisk's catalogue knows exactly (never a near miss)
        if (title && !uiWord) {
            Object[] r = fromCatalog(c, text, "", true);
            if (r != null) return r;
        }
        if (apps) return no("Не вижу на экране «" + text + "» и не нашла такого приложения.");
        return no("Не вижу на экране «" + text + "».");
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
        if ("prev".equals(what)) {
            Object[] r = previousEpisode(c);   // a Kinopoisk series: the episode before, not the same one again
            if (r != null) return r;
        }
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
        boolean series = "next".equals(what) && KINOPOISK.equals(mc.getPackageName()) && kinopoiskEpisode(c) != null;
        return ok(series ? "Следующая серия." : sayFor(what));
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

    // ---- subtitles and dubbing: Kinopoisk's «Аудио и субтитры» ---------------------------------------------

    /** Language codes from the cloud → how Kinopoisk's menu starts their names. */
    private static final String[][] LANGS = {{"ru", "рус"}, {"en", "англ"}, {"uk", "укр"}, {"kk", "казах"}, {"uz", "узбек"},
            {"de", "нем"}, {"fr", "франц"}, {"es", "испан"}, {"it", "итал"}, {"ja", "япон"}, {"ko", "корей"}, {"zh", "кит"}};

    /**
     * kind: "subs" or "audio"; want: "on", "off", "next", "original" or a language code. Only in Kinopoisk's player:
     * the panel's «Аудио и субтитры» opens a menu with columns ЗВУК / АУДИО / СУБТИТРЫ; the chosen option is the row
     * that takes no click. Takes a few seconds — runs in the background, a failure shows on the screen.
     */
    private static Object[] tracks(Context c, String kind, String want) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
        boolean subs = "subs".equals(kind);
        if (!subs && !"audio".equals(kind)) return no("Субтитры или озвучку?");
        MediaController mc = NakiMedia.current(c, KINOPOISK);
        if (!KINOPOISK.equals(a.frontPackage()) || mc == null || !KINOPOISK.equals(mc.getPackageName()))
            return no("Субтитры и озвучку я переключаю в плеере Кинопоиска — сначала включите фильм.");
        safeThread(() -> {
            Object[] r = switchTrack(c, a, mc, subs, want);
            LinkService.journal("[дорожки] " + r[1]);
            if (!(Boolean) r[0]) Watcher.show((String) r[1], 6000);
        }, "naki-tracks").start();
        String lang = langWord(want);
        return ok(subs ? ("off".equals(want) ? "Выключаю субтитры." : "Включаю " + (lang.isEmpty() ? "" : lang + "ие ") + "субтитры.")
                : "next".equals(want) ? "Переключаю озвучку." : "original".equals(want) ? "Включаю оригинальную озвучку."
                : "Включаю " + (lang.isEmpty() ? "другую" : lang + "ую") + " озвучку.");
    }

    /** "ru" → "русск", "en" → "английск": the stem for «русские субтитры» / «английскую озвучку». */
    private static String langWord(String code) {
        switch (code) {
            case "ru": return "русск";
            case "en": return "английск";
            case "uk": return "украинск";
            case "kk": return "казахск";
            case "uz": return "узбекск";
            case "de": return "немецк";
            case "fr": return "французск";
            case "es": return "испанск";
            case "it": return "итальянск";
            case "ja": return "японск";
            case "ko": return "корейск";
            case "zh": return "китайск";
            default: return "";
        }
    }

    private static Object[] switchTrack(Context c, LinkAccessibility a, MediaController mc, boolean subs, String want) {
        PlaybackState ps = mc.getPlaybackState();
        boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
        AccessibilityNodeInfo button = a.findLabel("Аудио и субтитры");
        for (int i = 0; i < 3 && button == null; i++) {   // the panel hides after a few seconds; an arrow brings it back
            Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_DOWN);
            sleep(900);
            button = a.findLabel("Аудио и субтитры");
        }
        if (button == null) return no("Не нашла в плеере кнопку «Аудио и субтитры».");
        android.graphics.Rect b = new android.graphics.Rect();
        button.getBoundsInScreen(b);
        // the player draws its own focus, so arrows would wander: a click on the button, else a tap on it
        String headName = subs ? "Субтитры" : "Аудио";
        AccessibilityNodeInfo head = null;
        for (int attempt = 0; attempt < 2 && head == null; attempt++) {
            if (attempt == 0) LinkAccessibility.click(button);
            else a.tap(b.centerX(), b.centerY());
            for (int i = 0; i < 6 && head == null; i++) {
                sleep(300);
                head = a.findLabel(headName);
            }
        }
        if (head == null) return no("Меню аудио и субтитров не открылось.");
        android.graphics.Rect h = new android.graphics.Rect();
        head.getBoundsInScreen(h);
        // the column's options: texts under its header, starting where it starts
        java.util.List<String> names = new java.util.ArrayList<>();
        java.util.List<android.graphics.Rect> boxes = new java.util.ArrayList<>();
        for (AccessibilityNodeInfo n : a.visibleTexts()) {
            android.graphics.Rect r = new android.graphics.Rect();
            n.getBoundsInScreen(r);
            if (r.top > h.bottom && r.left >= h.left - 30 && r.left < h.right) {
                names.add(n.getText().toString().trim());
                boxes.add(r);
            }
        }
        int chosen = -1;
        for (int i = 0; i < names.size(); i++) if (!a.clickableAt(boxes.get(i).centerX(), boxes.get(i).centerY())) chosen = i;
        int pick = -1;
        String stem = "";
        for (String[] l : LANGS) if (l[0].equals(want)) stem = l[1];
        for (int i = 0; i < names.size() && pick < 0; i++) {
            String n = names.get(i).toLowerCase(java.util.Locale.ROOT);
            boolean none = n.equals("нет") || n.startsWith("выкл") || n.startsWith("отключ");
            if ("off".equals(want) && none) pick = i;
            else if (!stem.isEmpty() && n.startsWith(stem)) pick = i;
            else if ("original".equals(want) && (n.contains("оригинал") || n.startsWith("англ"))) pick = i;
        }
        if (pick < 0 && "original".equals(want)) {
            for (int i = 0; i < names.size() && pick < 0; i++) if (!names.get(i).toLowerCase(java.util.Locale.ROOT).startsWith("рус")) pick = i;
        }
        if (pick < 0 && "on".equals(want)) {
            // subtitles on: Russian first, else the first that is not «Нет»
            for (int i = 0; i < names.size() && pick < 0; i++) if (names.get(i).toLowerCase(java.util.Locale.ROOT).startsWith("рус")) pick = i;
            for (int i = 0; i < names.size() && pick < 0; i++) if (!names.get(i).equalsIgnoreCase("Нет")) pick = i;
        }
        if (pick < 0 && "next".equals(want) && names.size() > 1) {
            pick = (chosen + 1) % names.size();
            if (subs && names.get(pick).equalsIgnoreCase("Нет")) pick = (pick + 1) % names.size();
        }
        Object[] result;
        if (pick < 0) {
            result = no((subs ? "Таких субтитров нет" : "Такой озвучки нет") + (names.isEmpty() ? "." : ". Есть: " + String.join(", ", names) + "."));
        } else if (pick == chosen) {
            result = ok("уже выбрано: " + names.get(pick));
        } else {
            int x = boxes.get(pick).centerX(), y = boxes.get(pick).centerY();
            AccessibilityNodeInfo row = a.clickableNodeAt(x, y);
            if (row == null || !row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) a.tap(x, y);
            sleep(700);
            result = a.clickableAt(x, y) ? no("Не получилось выбрать «" + names.get(pick) + "».") : ok("выбрано: " + names.get(pick));
        }
        Actions.globalAction(AccessibilityService.GLOBAL_ACTION_BACK);   // close the menu (it paused the film)
        sleep(500);
        if (playing) mc.getTransportControls().play();
        return result;
    }

    // ---- «продолжи то, что смотрел», «включи последнее видео вДудя» --------------------------------------------

    /**
     * The newest entry of the TV's history (or the one named, or the launcher's card by its key): a series at its
     * episode, a film, a YouTube video.
     */
    private static Object[] resumeLast(Context c, String title, String key) {
        JSONObject e = key.isEmpty() ? Watcher.find(title) : Watcher.byKey(key);
        if (e == null) return no(!key.isEmpty() ? "Этой записи больше нет в журнале просмотров."
                : title.isEmpty() ? "Я пока не помню, что вы смотрели." : "Не помню «" + title + "» среди того, что смотрели.");
        return resumeEntry(c, e);
    }

    private static Object[] resumeEntry(Context c, JSONObject e) {
        String app = e.optString("app"), t = e.optString("t");
        MediaController mc = NakiMedia.current(c, LinkService.foreground());
        if (mc != null && t.equals(NakiMedia.title(mc)) && app.equals(mc.getPackageName())) {
            mc.getTransportControls().play();   // it is right there, paused
            return ok("Продолжаю " + Watcher.describe(e) + ".");
        }
        java.util.regex.Matcher ep = Watcher.EPISODE.matcher(t);
        if (KINOPOISK.equals(app)) {
            // Kinopoisk itself asks «Продолжить просмотр?» for an episode or film started before, and that is pressed
            if (ep.find()) return episode(c, ep.group(1), "", Integer.parseInt(ep.group(2)), Integer.parseInt(ep.group(3)), 0, "");
            return watch(c, t, "", KINOPOISK);
        }
        if (YOUTUBE.equals(app)) {
            String name = t.contains(" — ") ? t.substring(0, t.lastIndexOf(" — ")) : t;
            Object[] r = watch(c, name, "", YOUTUBE);
            long pos = e.optLong("pos");
            if ((Boolean) r[0] && pos > 60000) {
                // YouTube starts from the beginning: once the same video plays, jump to where it stopped
                safeThread(() -> {
                    for (int i = 0; i < 30; i++) {
                        sleep(1000);
                        MediaController now = NakiMedia.current(c, YOUTUBE);
                        if (now != null && t.equals(NakiMedia.title(now)) && NakiMedia.position(now) < pos - 30000) {
                            now.getTransportControls().seekTo(pos - 5000);
                            LinkService.journal("[продолжить] перемотала на " + NakiMedia.clock(pos - 5000));
                            return;
                        }
                    }
                }, "naki-resume").start();
            }
            return ok("Включаю " + Watcher.describe(e) + (pos > 60000 ? " с " + NakiMedia.clock(pos) : "") + ".");
        }
        if (!installed(c, app)) return no("Приложения, где это смотрели, больше нет.");
        Actions.openApp(c, app);
        return ok("Открываю приложение, где смотрели " + Watcher.describe(e) + ".");
    }

    /** A YouTube video by its id ("video": the cloud found the channel's latest), opened in YouTube's own player. */
    private static Object[] youtubeVideo(Context c, String id, String title, String channel) {
        if (!id.matches("[A-Za-z0-9_-]{11}")) return no("Не получилось открыть видео.");
        if (!installed(c, YOUTUBE)) return no("Ютуба нет на телевизоре.");
        Actions.wake(c);
        Intent open = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=" + id))
                .setPackage(YOUTUBE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(open);
        // a cold start asks which profile first: OK on the focused (main) one, then the link once more
        safeThread(() -> {
            sleep(5000);
            if (playingSignature(c, YOUTUBE).startsWith("playing")) return;
            Actions.globalAction(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER);
            sleep(3500);
            if (playingSignature(c, YOUTUBE).startsWith("playing")) return;
            c.startActivity(open);
            LinkService.journal("[ютуб] выбран профиль, видео открыто ещё раз");
        }, "naki-yt-video").start();
        String t = title.length() > 80 ? title.substring(0, 80) + "…" : title;
        return ok("Включаю " + (channel.isEmpty() ? "" : "последнее видео " + channel + ": ") + "«" + t + "».");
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

    static void sleep(long ms) {
        checkCancelled();
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        checkCancelled();
    }

    private static Object[] ok(String say) { return new Object[]{true, say}; }

    private static Object[] no(String say) { return new Object[]{false, say}; }
}
