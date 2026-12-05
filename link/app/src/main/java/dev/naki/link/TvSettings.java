package dev.naki.link;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.provider.Settings;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

import java.util.Locale;

/**
 * Picture and sound by voice: TCL's own settings pages, walked the way the remote does — «режим изображения
 * кино», «звук музыка», «сделай ярче», and scenes that set both («режим кино», «верни как было»). The page opens
 * over what plays, the option is chosen, Back returns to the app and what played goes on.
 * Takes a few seconds, so it runs in the background; a failure shows on the screen.
 */
final class TvSettings {
    /** TCL C6K's choices, in the order its pickers show them. */
    static final String[] PICTURE = {"Интеллектуальный", "Динамический", "Стандарт", "Спорт", "FILMMAKER MODE", "Кино"};
    static final String[] SOUND = {"Стандарт", "Кино", "Музыка", "Чистый голос", "Игра", "Спорт"};
    private static final String SETTINGS = "com.android.tv.settings";
    private static final String SOUND_PAGE = "com.android.tv.action.VIEW_SOUND_SETTINGS";

    private TvSettings() {}

    /** The option as the TV spells it, or null: «кино» → «Кино», «filmmaker» → «FILMMAKER MODE». */
    static String known(String[] list, String said) {
        String s = said.trim().toLowerCase(Locale.ROOT).replace('ё', 'е');
        for (String o : list) if (o.toLowerCase(Locale.ROOT).equals(s)) return o;
        for (String o : list) if (!s.isEmpty() && o.toLowerCase(Locale.ROOT).startsWith(s)) return o;
        return null;
    }

    private static String listOf(String[] list) {
        return String.join(", ", list).replace("FILMMAKER MODE", "режиссёрский");
    }

    /** picture {mode} | {brightness: 0–100} | {delta: ±1–100}. */
    static Object[] picture(Context c, JSONObject m) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
        String said = m.optString("mode").trim();
        if (!said.isEmpty()) {
            String mode = known(PICTURE, said);
            if (mode == null) return no("Такого режима изображения нет. Есть: " + listOf(PICTURE) + ".");
            background(c, "режим изображения", () -> {
                String r = setOption(c, a, Settings.ACTION_DISPLAY_SETTINGS, "Режим изображения", PICTURE, mode);
                return r == null ? null : "не получилось: " + r;
            });
            return ok("Ставлю режим изображения «" + mode.replace("FILMMAKER MODE", "Filmmaker") + "».");
        }
        if (!m.has("brightness") && !m.has("delta")) return no("Что сделать с картинкой?");
        int target = m.has("brightness") ? Math.max(0, Math.min(100, m.optInt("brightness"))) : -1;
        int delta = Math.max(-100, Math.min(100, m.optInt("delta")));
        if (target < 0 && delta == 0) return no("Ярче или темнее?");
        background(c, "яркость", () -> brightness(c, a, target, delta));
        return ok(target >= 0 ? "Ставлю яркость " + target + "." : delta > 0 ? "Делаю ярче." : "Делаю темнее.");
    }

    static Object[] soundMode(Context c, String said) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
        String mode = known(SOUND, said);
        if (mode == null) return no("Такого режима звука нет. Есть: " + listOf(SOUND) + ".");
        background(c, "режим звука", () -> {
            String r = setOption(c, a, SOUND_PAGE, "Звуковой режим", SOUND, mode);
            return r == null ? null : "не получилось: " + r;
        });
        return ok("Ставлю режим звука «" + mode + "».");
    }

    /**
     * «режим кино» (picture and sound «Кино», then Kinopoisk), «спортивный режим», «игровой режим»; «обычный
     * режим» puts back what was set before the first scene.
     */
    /** The scene that is on ("cinema", "sport", "game"), or "" — for the «Режим кино» switch in «Умный дом». */
    static String sceneNow(Context c) {
        return c.getSharedPreferences("watcher", Context.MODE_PRIVATE).getString("scene", "");
    }

    static Object[] scene(Context c, String name) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
        SharedPreferences p = c.getSharedPreferences("watcher", Context.MODE_PRIVATE);
        final String pic, snd, say;
        final boolean kinopoisk = "cinema".equals(name);
        switch (name) {
            case "cinema": pic = "Кино"; snd = "Кино"; say = "Включаю режим кино: картинка и звук «Кино», открываю Кинопоиск."; break;
            case "sport": pic = "Спорт"; snd = "Спорт"; say = "Включаю спортивный режим картинки и звука."; break;
            case "game": pic = "Стандарт"; snd = "Игра"; say = "Включаю игровой режим: картинка «Стандарт», звук «Игра»."; break;
            case "normal":
                pic = p.getString("pic", null);
                snd = p.getString("snd", null);
                if (pic == null && snd == null) { p.edit().remove("scene").apply(); return ok("Режим и так обычный: картинку и звук я не меняла."); }
                say = "Возвращаю картинку «" + (pic == null ? "как была" : pic) + "» и звук «" + (snd == null ? "как был" : snd) + "».";
                break;
            default: return no("Такого режима нет. Есть: кино, спорт, игра и обычный.");
        }
        background(c, "режим " + name, () -> {
            boolean first = !p.contains("pic") && !p.contains("snd");
            String[] was = new String[2];
            String err = null;
            if (pic != null) {
                String r = setOption(c, a, Settings.ACTION_DISPLAY_SETTINGS, "Режим изображения", PICTURE, pic, was, 0);
                if (r != null) err = "картинка: " + r;
            }
            if (snd != null) {
                String r = setOption(c, a, SOUND_PAGE, "Звуковой режим", SOUND, snd, was, 1);
                if (r != null) err = (err == null ? "" : err + "; ") + "звук: " + r;
            }
            if ("normal".equals(name)) {
                p.edit().remove("pic").remove("snd").remove("scene").apply();
            } else if (first) {
                // what the user had before any scene: «обычный режим» comes back to it
                SharedPreferences.Editor e = p.edit();
                if (was[0] != null) e.putString("pic", was[0]);
                if (was[1] != null) e.putString("snd", was[1]);
                e.apply();
            }
            if (!"normal".equals(name)) p.edit().putString("scene", name).apply();
            if (kinopoisk && !CloudCommands.KINOPOISK.equals(a.frontPackage())) Actions.openApp(c, CloudCommands.KINOPOISK);
            return err == null ? null : "не получилось — " + err;
        });
        return ok(say);
    }

    // ---- walking the settings pages -------------------------------------------------------------------------

    interface Job {
        /** null when done; else what went wrong, shown on the screen. */
        String run();
    }

    /** Runs the job in the background, then puts back what played before the page opened. */
    private static void background(Context c, String what, Job job) {
        CloudCommands.safeThread(() -> {
            MediaController mc = NakiMedia.current(c, LinkService.foreground());
            PlaybackState ps = mc == null ? null : mc.getPlaybackState();
            boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
            String err = job.run();
            LinkService.journal("[" + what + "] " + (err == null ? "готово" : err));
            if (err != null) Watcher.show("Настройка «" + what + "» " + err, 6000);
            if (playing) {
                CloudCommands.sleep(800);
                MediaController now = NakiMedia.current(c, LinkService.foreground());
                PlaybackState s = now == null ? null : now.getPlaybackState();
                if (now != null && (s == null || s.getState() != PlaybackState.STATE_PLAYING)) now.getTransportControls().play();
            }
        }, "naki-settings").start();
    }

    private static String setOption(Context c, LinkAccessibility a, String action, String row, String[] list, String want) {
        return setOption(c, a, action, row, list, want, new String[1], 0);
    }

    /**
     * Opens the page, presses the row («Режим изображения»), moves its picker to want (each step applies at
     * once) and leaves. was[slot] gets the value it had. Returns null when done, else what went wrong.
     */
    private static String setOption(Context c, LinkAccessibility a, String action, String row, String[] list, String want,
                                    String[] was, int slot) {
        try {
            if (!open(c, a, action, row)) return "страница настроек не открылась";
            AccessibilityNodeInfo r = a.findLabel(row);
            if (r == null || !a.press(r)) return "нет пункта «" + row + "»";
            String cur = null;
            for (int i = 0; i < 12 && cur == null; i++) {
                CloudCommands.sleep(300);
                if (a.textOfId("operate_option_title") != null) cur = a.focusedText();
            }
            if (cur == null) return "список вариантов не открылся";
            was[slot] = cur;
            boolean rightClosed = false, leftClosed = false;
            for (int i = 0; i < 14 && !cur.equalsIgnoreCase(want); i++) {
                int from = indexOf(list, cur), to = indexOf(list, want);
                boolean left = (from >= 0 && to >= 0 ? to < from : rightClosed) && !leftClosed;
                Actions.globalAction(left ? AccessibilityService.GLOBAL_ACTION_DPAD_LEFT : AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT);
                CloudCommands.sleep(450);
                String now = a.focusedText();
                if (now == null) return "список вариантов закрылся";
                if (now.equals(cur)) {
                    if (left) leftClosed = true; else rightClosed = true;
                    if (leftClosed && rightClosed) break;
                }
                cur = now;
            }
            return cur.equalsIgnoreCase(want) ? null : "нет варианта «" + want + "»";
        } finally {
            leave(a);
        }
    }

    private static int indexOf(String[] list, String s) {
        for (int i = 0; i < list.length; i++) if (list[i].equalsIgnoreCase(s)) return i;
        return -1;
    }

    /**
     * The evening mode's switch (Watcher): night = brightness down to level and sound «Чистый голос», keeping what was
     * set; day = put both back. Runs in the background like the rest; nothing playing, so nothing to resume.
     */
    static void evening(Context c, boolean night, int level) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return;
        SharedPreferences p = c.getSharedPreferences("watcher", Context.MODE_PRIVATE);
        background(c, night ? "вечерний режим" : "дневной режим", () -> {
            String err = null;
            if (night) {
                int[] was = {-1};
                String r = brightness(c, a, level, 0, was);
                if (r != null) err = "яркость: " + r;
                if (was[0] >= 0 && !p.contains("ev_bri")) p.edit().putInt("ev_bri", was[0]).apply();
                String[] snd = new String[2];
                r = setOption(c, a, SOUND_PAGE, "Звуковой режим", SOUND, "Чистый голос", snd, 1);
                if (r != null) err = (err == null ? "" : err + "; ") + "звук: " + r;
                if (snd[1] != null && !p.contains("ev_snd")) p.edit().putString("ev_snd", snd[1]).apply();
            } else {
                int bri = p.getInt("ev_bri", -1);
                String snd = p.getString("ev_snd", null);
                if (bri >= 0) {
                    String r = brightness(c, a, bri, 0, new int[1]);
                    if (r != null) err = "яркость: " + r;
                }
                if (snd != null && !"Чистый голос".equals(snd)) {
                    String r = setOption(c, a, SOUND_PAGE, "Звуковой режим", SOUND, snd);
                    if (r != null) err = (err == null ? "" : err + "; ") + "звук: " + r;
                }
                p.edit().remove("ev_bri").remove("ev_snd").apply();
            }
            return err == null ? null : "не получилось — " + err;
        });
    }

    private static String brightness(Context c, LinkAccessibility a, int target, int delta) {
        return brightness(c, a, target, delta, new int[1]);
    }

    /** Brightness on the picture page's «Яркость» slider: one remote step is one point. was[0] gets the old value. */
    private static String brightness(Context c, LinkAccessibility a, int target, int delta, int[] was) {
        try {
            if (!open(c, a, Settings.ACTION_DISPLAY_SETTINGS, "Режим изображения")) return "страница изображения не открылась";
            AccessibilityNodeInfo row = a.findLabel("Яркость");
            if (row == null || !a.press(row)) return "нет пункта «Яркость»";
            Integer cur = null;
            for (int i = 0; i < 12 && cur == null; i++) {
                CloudCommands.sleep(300);
                cur = brightnessNow(a);
            }
            if (cur == null) return "не вижу ползунок яркости";
            was[0] = cur;
            int want = target >= 0 ? target : Math.max(0, Math.min(100, cur + delta));
            for (int round = 0; round < 3 && cur != null && cur != want; round++) {
                int d = want - cur;
                for (int k = 0; k < Math.abs(d); k++) {
                    Actions.globalAction(d > 0 ? AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT : AccessibilityService.GLOBAL_ACTION_DPAD_LEFT);
                    CloudCommands.sleep(70);
                }
                CloudCommands.sleep(500);
                cur = brightnessNow(a);
            }
            return cur != null && cur == want ? null : "яркость встала на " + cur;
        } finally {
            leave(a);
        }
    }

    /** The «Яркость» slider's number, once its page is up. */
    private static Integer brightnessNow(LinkAccessibility a) {
        if (!"Яркость".equals(a.textOfId("tv_element_item_progress_left_text"))) return null;
        String v = a.textOfId("tv_element_item_progress_right_text");
        try {
            return v == null ? null : Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean open(Context c, LinkAccessibility a, String action, String label) {
        Actions.wake(c);
        try {
            c.startActivity(new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            return false;
        }
        for (int i = 0; i < 20; i++) {
            CloudCommands.sleep(300);
            if (SETTINGS.equals(a.frontPackage()) && a.findLabel(label) != null) return true;
        }
        return false;
    }

    /** Back until the settings are gone: the app that was playing comes back. */
    private static void leave(LinkAccessibility a) {
        for (int i = 0; i < 5 && SETTINGS.equals(a.frontPackage()); i++) {
            Actions.globalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            try { Thread.sleep(650); } catch (InterruptedException e) { return; }
        }
    }

    private static Object[] ok(String say) {
        return new Object[]{true, say};
    }

    private static Object[] no(String say) {
        return new Object[]{false, say};
    }
}
