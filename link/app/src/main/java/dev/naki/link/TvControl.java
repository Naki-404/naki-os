package dev.naki.link;

import android.accessibilityservice.AccessibilityService;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The rest of the TV beyond apps and playback: HDMI inputs (with the names of what is plugged in, from HDMI-CEC),
 * any installed app by its name, settings and the quick menu, typing into the field on screen, and a sleep timer. Everything goes through public Android APIs.
 */
final class TvControl {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Runnable sleepTask;
    private static long sleepAt;

    private TvControl() {}

    // ---- inputs ---------------------------------------------------------------------------------------

    static final class Input {
        final String id, label;
        final int port;
        final boolean connected;

        Input(String id, String label, int port, boolean connected) {
            this.id = id;
            this.label = label;
            this.port = port;
            this.connected = connected;
        }
    }

    /** HDMI ports in port order; the label is the user's own name, else the plugged device's CEC name, else "HDMI n". */
    static List<Input> inputs(Context c) {
        List<Input> out = new ArrayList<>();
        TvInputManager tim = c.getSystemService(TvInputManager.class);
        if (tim == null) return out;
        List<TvInputInfo> all = tim.getTvInputList();
        for (TvInputInfo port : all) {
            if (!port.isPassthroughInput() || port.getParentId() != null || port.getType() != TvInputInfo.TYPE_HDMI) continue;
            CharSequence custom = port.loadCustomLabel(c);
            String plain = String.valueOf(port.loadLabel(c));
            String device = null;
            for (TvInputInfo child : all) {
                // a CEC device behind this port is its own input, labelled with the device's name
                if (port.getId().equals(child.getParentId())) {
                    CharSequence l = child.loadLabel(c);
                    if (l != null && l.length() > 0) {
                        device = l.toString();
                        break;
                    }
                }
            }
            String label = custom != null && custom.length() > 0 ? custom.toString() : device != null && !device.isEmpty() ? device : plain;
            int n = 0;
            for (char ch : plain.toCharArray()) if (Character.isDigit(ch)) n = n * 10 + (ch - '0');
            boolean on = tim.getInputState(port.getId()) == TvInputManager.INPUT_STATE_CONNECTED;
            out.add(new Input(port.getId(), label, n > 0 ? n : out.size() + 1, on));
        }
        out.sort((a, b) -> Integer.compare(a.port, b.port));
        return out;
    }

    static JSONArray inputsJson(Context c) throws JSONException {
        JSONArray a = new JSONArray();
        for (Input i : inputs(c)) {
            a.put(new JSONObject().put("id", "in-" + Integer.toHexString(i.id.hashCode())).put("name", i.label)
                    .put("port", i.port).put("connected", i.connected));
        }
        return a;
    }

    /** By port number, by the switch id «Дом с Алисой» knows, or by what is plugged in ("плейстейшн"). */
    static Object[] switchInput(Context c, JSONObject m) {
        List<Input> list = inputs(c);
        if (list.isEmpty()) return no("Не вижу входов HDMI.");
        Input pick = null;
        int n = m.optInt("n", 0), index = m.optInt("index", 0);
        String sid = m.optString("id", ""), name = m.optString("name", "");
        if (n > 0) for (Input i : list) if (i.port == n) pick = i;
        if (pick == null && index > 0 && index <= list.size()) pick = list.get(index - 1);
        if (pick == null && !sid.isEmpty()) for (Input i : list) if (sid.equals("in-" + Integer.toHexString(i.id.hashCode()))) pick = i;
        if (pick == null && !name.isEmpty()) {
            String want = kind(name);
            for (Input i : list) if (want != null && kind(i.label) != null && want.equals(kind(i.label))) pick = i;
            // a console with no CEC name: the first connected port
            if (pick == null) for (Input i : list) if (i.connected) { pick = i; break; }
        }
        if (pick == null && n == 0 && index == 0 && sid.isEmpty() && name.isEmpty()) {
            for (Input i : list) if (i.connected) { pick = i; break; }
        }
        if (pick == null) return no(n > 0 ? "Нет входа HDMI " + n + "." : "Не нашла такой вход.");
        Actions.wake(c);
        try {
            c.startActivity(new Intent(Intent.ACTION_VIEW, TvContract.buildChannelUriForPassthroughInput(pick.id))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException e) {
            return no("Телевизор не дал переключить вход.");
        }
        return ok("Переключаю на " + pick.label + (pick.label.contains(String.valueOf(pick.port)) ? "." : " (HDMI " + pick.port + ")."));
    }

    /** "плейстейшн", "PlayStation 5", "PS5", "Sony" → "playstation"; same for Xbox, Nintendo, a computer. */
    private static String kind(String s) {
        String t = s.toLowerCase(Locale.ROOT);
        if (t.matches(".*(плейст|плэйст|playstation|\\bps ?[2-5]|пс ?[2-5]|sony|сони).*")) return "playstation";
        if (t.matches(".*(xbox|иксбокс).*")) return "xbox";
        if (t.matches(".*(nintendo|нинтендо|switch).*")) return "nintendo";
        if (t.matches(".*(компьютер|ноутбук|pc|computer|laptop).*")) return "pc";
        if (t.matches(".*(приставк|console|консол).*")) return "console";
        return null;
    }

    // ---- apps by name ---------------------------------------------------------------------------------

    /** The installed app whose name sounds like this one ("нетфликс" → Netflix), or null. */
    static String findApp(Context c, String name) {
        PackageManager pm = c.getPackageManager();
        String want = sound(name);
        if (want.length() < 2) return null;
        List<ResolveInfo> apps = new ArrayList<>(pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0));
        apps.addAll(pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0));
        String best = null;
        int bestScore = Integer.MAX_VALUE;
        for (ResolveInfo r : apps) {
            String pkg = r.activityInfo.packageName;
            if (pkg.equals(c.getPackageName())) continue;
            String label = sound(String.valueOf(r.loadLabel(pm)));
            int score = label.equals(want) ? 0 : label.startsWith(want) || want.startsWith(label) ? 1
                    : label.contains(want) ? 2 : 3 + distance(label, want);
            if (score < bestScore) {
                bestScore = score;
                best = pkg;
            }
        }
        return bestScore <= 3 + Math.max(1, want.length() / 4) ? best : null;
    }

    /** Lowercase Latin "sound" of a name, so Cyrillic and Latin spellings meet: "Нетфликс" ≈ "Netflix". */
    private static String sound(String s) {
        String[] map = {"а", "a", "б", "b", "в", "v", "г", "g", "д", "d", "е", "e", "ё", "e", "ж", "zh", "з", "z", "и", "i",
                "й", "i", "к", "k", "л", "l", "м", "m", "н", "n", "о", "o", "п", "p", "р", "r", "с", "s", "т", "t", "у", "u",
                "ф", "f", "х", "h", "ц", "ts", "ч", "ch", "ш", "sh", "щ", "sh", "ъ", "", "ы", "i", "ь", "", "э", "e", "ю", "yu", "я", "ya"};
        String t = s.toLowerCase(Locale.ROOT);
        for (int i = 0; i < map.length; i += 2) t = t.replace(map[i], map[i + 1]);
        t = t.replaceAll("[^a-z0-9]", "");
        // Latin "c" before e/i/y sounds like "ц" (center = центр), elsewhere like "к" (cinema → sinema is rare enough)
        t = t.replaceAll("c(?=[eiy])", "ts");
        return t.replace("x", "ks").replace("w", "v").replace("ph", "f").replace("c", "k").replace("q", "k")
                .replace("y", "i").replace("ee", "i").replace("ou", "u").replace("oo", "u");
    }

    private static int distance(String a, String b) {
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            }
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return prev[b.length()];
    }

    // ---- settings, menu, search, typing -----------------------------------------------------------------

    static Object[] settings(Context c, String page) {
        String action;
        String say;
        switch (page) {
            case "wifi": action = Settings.ACTION_WIFI_SETTINGS; say = "Открываю настройки сети."; break;
            case "sound": action = Settings.ACTION_SOUND_SETTINGS; say = "Открываю настройки звука."; break;
            case "display": action = Settings.ACTION_DISPLAY_SETTINGS; say = "Открываю настройки экрана."; break;
            case "bluetooth": action = Settings.ACTION_BLUETOOTH_SETTINGS; say = "Открываю пульты и аксессуары."; break;
            default: action = Settings.ACTION_SETTINGS; say = "Открываю настройки.";
        }
        Actions.wake(c);
        try {
            c.startActivity(new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException e) {
            c.startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            say = "Открываю настройки.";
        }
        return ok(say);
    }

    /** The TV's quick panel (inputs, apps, recent) — TCL's own, else Android's quick settings. */
    static Object[] quickMenu(Context c) {
        Intent panel = c.getPackageManager().getLeanbackLaunchIntentForPackage("com.tcl.suspension");
        if (panel != null) {
            Actions.wake(c);
            c.startActivity(panel.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return ok("Открываю меню.");
        }
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
        return a.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS) ? ok("Открываю меню.") : no("Меню не открылось.");
    }

    /** Typed text is cut to this many characters, like a search. */
    static final int MAX_TYPED = 100;

    /**
     * "Напиши …": into the text field on screen, or key by key on the app's own keyboard. Never into a password
     * field. The caller (CloudCommands) has already refused system screens.
     */
    static Object[] type(String text) {
        LinkAccessibility a = LinkAccessibility.instance;
        if (a == null) return no("Нет доступа к экрану: включите службу Naki Link.");
        if (text.isEmpty()) return no("Что написать?");
        if (text.length() > MAX_TYPED) text = text.substring(0, MAX_TYPED);
        AccessibilityNodeInfo field = a.findEditable();
        if (field != null && field.isPassword()) return no("В поле пароля голосом не пишу — введите его пультом.");
        if (field != null && LinkAccessibility.setText(field, text)) return ok("Написала «" + text + "».");
        if (a.findLabel("Й", "Ц", "У") != null && !a.typeOnKeyboard(text).isEmpty()) return ok("Набрала «" + text + "».");
        return no("Не вижу на экране поле ввода.");
    }

    // ---- sleep timer ------------------------------------------------------------------------------------

    static Object[] sleepTimer(Context c, long ms) {
        if (sleepTask != null) MAIN.removeCallbacks(sleepTask);
        sleepTask = null;
        if (ms <= 0) return ok(sleepAt > System.currentTimeMillis() ? "Таймер отменён." : "Таймера и не было.");
        sleepAt = System.currentTimeMillis() + ms;
        sleepTask = () -> {
            sleepTask = null;
            LinkService.journal("Таймер сна: выключаю телевизор");
            Actions.sleep(c);
        };
        MAIN.postDelayed(sleepTask, ms);
        long min = Math.max(1, Math.round(ms / 60000.0));
        return ok("Выключу телевизор через " + (min >= 60 ? (min / 60) + " ч " + (min % 60 > 0 ? (min % 60) + " мин" : "") : min + " мин").trim() + ".");
    }

    private static Object[] ok(String say) {
        return new Object[]{true, say};
    }

    private static Object[] no(String say) {
        return new Object[]{false, say};
    }
}
