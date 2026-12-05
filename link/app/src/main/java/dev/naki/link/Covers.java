package dev.naki.link;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Covers the player did not hand over as a picture. Kinopoisk gives none at all (its session has only titles), so its
 * poster comes from its own catalogue (suggest_result_card_image, a Yandex picture link that takes any size: the
 * 280x420 at its end is swapped for 400x600). Other players may give a link (ART_URI and the like) instead of a
 * bitmap. Everything is fetched on its own thread, once per title every two minutes at most, https or content only,
 * at most 2 MB, and saved through Watcher.storeThumb like any other cover.
 */
final class Covers {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final long RETRY_MS = 2 * 60 * 1000;
    private static final Set<String> busy = ConcurrentHashMap.newKeySet();
    private static final Map<String, Long> tried = new ConcurrentHashMap<>();

    private Covers() {}

    /**
     * Fetches a cover for the history entry key in the background. name: the title without the episode (what
     * Kinopoisk's catalogue knows); md: the player's metadata, or null for an entry from the history.
     */
    static void fetch(Context c, String pkg, String name, String key, MediaMetadata md) {
        long now = System.currentTimeMillis();
        Long last = tried.get(key);
        if (last != null && now - last < RETRY_MS) return;
        if (!busy.add(key)) return;
        tried.put(key, now);
        List<String> links = new ArrayList<>();
        if (md != null) {
            for (String k : new String[]{MediaMetadata.METADATA_KEY_ART_URI, MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                    MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI}) {
                String v = md.getString(k);
                if (v != null && !v.isEmpty()) links.add(v);
            }
        }
        final Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                Bitmap art = null;
                for (int i = 0; i < links.size() && art == null; i++) art = load(app, links.get(i));
                if (art == null && CloudCommands.KINOPOISK.equals(pkg)) art = kinopoiskPoster(app, name);
                if (art != null && Watcher.storeThumb(key, art)) {
                    LinkService.journal("[обложка] «" + name + "» " + art.getWidth() + "×" + art.getHeight());
                } else {
                    android.util.Log.i("NakiLink", "cover: none for " + pkg + " «" + name + "» (" + links.size() + " links)");
                }
                if (art != null) art.recycle();
            } catch (RuntimeException | OutOfMemoryError e) {
                android.util.Log.w("NakiLink", "cover", e);
            } finally {
                busy.remove(key);
            }
        }, "naki-cover");
        t.setPriority(Thread.MIN_PRIORITY + 1);
        t.start();
    }

    /**
     * The poster from Kinopoisk's catalogue, only on an exact title: never a near miss, and never by opening
     * Kinopoisk (the catalogue answers while Kinopoisk runs, which it does while its title plays).
     */
    private static Bitmap kinopoiskPoster(Context c, String name) {
        Map<String, String> row = Kinopoisk.find(c, name, "", true);
        String link = row == null ? null : row.get("suggest_result_card_image");
        if (link == null || !link.startsWith("https://")) {
            android.util.Log.i("NakiLink", "cover: catalogue " + (row == null ? "has no exact «" + name + "»" : "row without a picture"));
            return null;
        }
        Bitmap b = load(c, link.replaceFirst("/\\d{2,4}x\\d{2,4}$", "/400x600"));
        if (b == null) android.util.Log.i("NakiLink", "cover: could not load " + link.replaceAll("^(https://[^/]+).*", "$1"));
        return b;
    }

    /** A picture from an https link or a content / android.resource URI, decoded no bigger than about 600 px. */
    private static Bitmap load(Context c, String link) {
        byte[] bytes;
        try {
            Uri u = Uri.parse(link);
            String scheme = u.getScheme();
            if ("https".equals(scheme)) bytes = get(link);
            else if (ContentResolver.SCHEME_CONTENT.equals(scheme) || ContentResolver.SCHEME_ANDROID_RESOURCE.equals(scheme)) {
                try (InputStream in = c.getContentResolver().openInputStream(u)) {
                    bytes = in == null ? null : read(in);
                }
            } else {
                return null;
            }
        } catch (IOException | RuntimeException e) {
            android.util.Log.i("NakiLink", "cover: " + e);
            return null;
        }
        if (bytes == null) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
        if (o.outWidth < 16 || o.outHeight < 16 || o.outWidth > 8192 || o.outHeight > 8192) return null;
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= 600) sample *= 2;
        o.inJustDecodeBounds = false;
        o.inSampleSize = sample;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
    }

    /** HTTPS GET, redirects followed only to https, at most MAX_BYTES. */
    private static byte[] get(String link) throws IOException {
        for (int hop = 0; hop < 4; hop++) {
            if (!link.startsWith("https://")) return null;
            HttpURLConnection h = (HttpURLConnection) new URL(link).openConnection();
            h.setConnectTimeout(5000);
            h.setReadTimeout(8000);
            h.setInstanceFollowRedirects(false);
            h.setRequestProperty("User-Agent", "naki-link");
            try {
                int code = h.getResponseCode();
                if (code / 100 == 3) {
                    link = h.getHeaderField("Location");
                    if (link == null) return null;
                    continue;
                }
                if (code != 200 || h.getContentLengthLong() > MAX_BYTES) {
                    android.util.Log.i("NakiLink", "cover: http " + code + ", " + h.getContentLengthLong() + " bytes");
                    return null;
                }
                try (InputStream in = h.getInputStream()) {
                    return read(in);
                }
            } finally {
                h.disconnect();
            }
        }
        return null;
    }

    private static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[32 * 1024];
        for (int n; (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
            if (out.size() > MAX_BYTES) return null;
        }
        return out.toByteArray();
    }
}
