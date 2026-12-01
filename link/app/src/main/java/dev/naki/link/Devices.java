package dev.naki.link;

import android.content.pm.PackageManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the Yandex Station sees: "Телевизор" plus one device per installed app from this list. The names are
 * what you say to Alice ("Алиса, включи Кинопоиск"); they can be renamed in the «Дом с Алисой» app.
 */
final class Devices {
    private Devices() {}

    /** package → name; only installed ones become devices. */
    static final Map<String, String> APPS = new LinkedHashMap<>();
    static {
        APPS.put("ru.kinopoisk.tv", "Кинопоиск");
        APPS.put("com.google.android.youtube.tv", "Ютуб");
        APPS.put("com.google.android.youtube.tvmusic", "Ютуб Музыка");
        APPS.put("com.apple.atve.androidtv.appletv", "Эпл ТВ");
        APPS.put("ru.ivi.client", "Иви");
        APPS.put("ru.more.play", "Окко");
        APPS.put("ru.rt.video.app.tv", "Винк");
        APPS.put("com.vk.tv", "ВК Видео");
        APPS.put("com.netflix.ninja", "Нетфликс");
        APPS.put("org.videolan.vlc", "ВЛЦ");
        APPS.put("com.android.vending", "Плей Маркет");
    }

    static String idFor(String pkg) {
        return "app-" + pkg.replaceAll("[^A-Za-z0-9]", "-");
    }

    static JSONArray build(PackageManager pm) throws Exception {
        JSONArray out = new JSONArray();
        // One Matter node ("power strip") for everything: «Дом с Алисой» keys devices by MAC, so separate nodes on
        // the TV's one MAC replace each other, while the outlets of one node all show up.
        out.put(new JSONObject().put("id", "tv").put("name", "Телевизор").put("kind", "tv")
                .put("node", "main").put("nodeLabel", "Naki TV"));
        for (Map.Entry<String, String> e : APPS.entrySet()) {
            if (pm.getLeanbackLaunchIntentForPackage(e.getKey()) == null
                    && pm.getLaunchIntentForPackage(e.getKey()) == null) continue;
            out.put(new JSONObject().put("id", idFor(e.getKey())).put("name", e.getValue())
                    .put("kind", "app").put("pkg", e.getKey()).put("node", "main"));
        }
        // Buttons: an outlet that does one thing when switched on, then switches itself off again.
        String[][] buttons = {
                {"btn-pause", "Пауза", "playpause"}, {"btn-louder", "Громче", "volup"}, {"btn-quieter", "Тише", "voldown"},
                {"btn-mute", "Без звука", "mute"}, {"btn-home", "Домой", "home"}, {"btn-back", "Назад", "back"}};
        for (String[] b : buttons) {
            out.put(new JSONObject().put("id", b[0]).put("name", b[1]).put("kind", "button").put("action", b[2])
                    .put("node", "main"));
        }
        // "Громкость": its own node (own local MAC, so Yandex keeps it beside the group). Yandex shows it as a
        // smart device with on/off and a brightness slider: brightness = volume, off = mute.
        out.put(new JSONObject().put("id", "speaker").put("name", "Громкость").put("kind", "speaker")
                .put("node", "volume").put("nodeLabel", "Naki Volume").put("fakeMac", true));
        return out;
    }
}
