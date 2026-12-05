package dev.naki.link;

import android.content.pm.PackageManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The apps «Дом с Алисой» gets a switch for ("Алиса, включи Кинопоиск"), next to the «Телевизор» itself.
 * Only installed ones; the names can be changed in the «Дом с Алисой» app.
 */
final class Devices {
    private Devices() {}

    /** package → name. */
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
        APPS.put("com.swiftsoft.anixartd", "Аниксарт");
        APPS.put("org.videolan.vlc", "ВЛЦ");
        APPS.put("com.android.vending", "Плей Маркет");
    }

    static String idFor(String pkg) {
        return "app-" + pkg.replaceAll("[^A-Za-z0-9]", "-");
    }

    private static boolean installed(PackageManager pm, String pkg) {
        return pm.getLeanbackLaunchIntentForPackage(pkg) != null || pm.getLaunchIntentForPackage(pkg) != null;
    }

    /** [{id, pkg, name}] for the installed ones. */
    static JSONArray apps(PackageManager pm) throws JSONException {
        JSONArray out = new JSONArray();
        for (Map.Entry<String, String> e : APPS.entrySet()) {
            if (installed(pm, e.getKey())) {
                out.put(new JSONObject().put("id", idFor(e.getKey())).put("pkg", e.getKey()).put("name", e.getValue()));
            }
        }
        return out;
    }

    /** {id: pkg} for the installed ones. */
    static JSONObject appIds(PackageManager pm) throws JSONException {
        JSONObject out = new JSONObject();
        for (String pkg : APPS.keySet()) if (installed(pm, pkg)) out.put(idFor(pkg), pkg);
        return out;
    }
}
