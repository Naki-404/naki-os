package com.gathin.tvhome;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Naki OS: the «Продолжить просмотр» row. Naki Link (dev.naki.link) remembers what was watched and answers
 * {@code recent} (several titles), {@code thumb} (a key's cover) and {@code resume} (go back to a key); the system's
 * Watch Next list adds what other apps published there. Everything here runs off the main thread: a provider call
 * can wait for Naki Link's process to start.
 *
 * <p>Naki Link is asked only when the history provider really is Naki Link's and Naki Link is signed with this
 * launcher's key, so an app that squats on the authority (or a Naki Link from someone else) never gets the call.
 */
final class ContinueWatching {
    static final String AUTHORITY = "dev.naki.link.history";
    static final String LINK_PACKAGE = "dev.naki.link";
    /** The system's Watch Next list (TvContract.WatchNextPrograms); readable with READ_TV_LISTINGS. */
    private static final String WATCH_NEXT = "content://android.media.tv/watch_next_program";
    static final String READ_TV_LISTINGS = "android.permission.READ_TV_LISTINGS";
    /** The row shows at most this many cards. */
    static final int MAX = 4;
    /** A cover bigger than this is not read (a broken or hostile answer must not fill the memory). */
    private static final int MAX_THUMB_BYTES = 4 * 1024 * 1024;
    private static final String TAG = "TvHomeContinue";

    /** One card. key is Naki Link's; intentUri a Watch Next row's. */
    static final class Entry {
        final String key;
        final String label;
        final String app;
        /** 0..100, or -1 when unknown. */
        final int percent;
        final long at;
        /** What is left to watch, in ms; 0 or less when unknown. */
        final long remainingMs;
        /** Watch Next: the row's own launch intent (intent: or a plain URI) and its poster; null for Naki Link. */
        final String intentUri;
        final String posterUri;

        Entry(String key, String label, String app, int percent, long at, long remainingMs, String intentUri,
              String posterUri) {
            this.key = key;
            this.label = label;
            this.app = app;
            this.percent = percent;
            this.at = at;
            this.remainingMs = remainingMs;
            this.intentUri = intentUri;
            this.posterUri = posterUri;
        }

        boolean fromWatchNext() {
            return intentUri != null;
        }

        /** What identifies the cover: the same key watched again later gets a fresh one. */
        String thumbKey() {
            return (key != null ? key : intentUri) + "@" + at;
        }
    }

    private ContinueWatching() {
    }

    /** Parsed on use, not in a static field: the JVM unit tests load this class without Android's Uri. */
    private static Uri history() {
        return Uri.parse("content://" + AUTHORITY);
    }

    // ---- Naki Link ------------------------------------------------------------------------------------------

    /**
     * True only when {@link #AUTHORITY} belongs to {@link #LINK_PACKAGE} and that package is signed with this
     * launcher's own key. Checked before every call: a reinstall can change either.
     */
    static boolean trusted(Context c) {
        try {
            PackageManager pm = c.getPackageManager();
            ProviderInfo provider = pm.resolveContentProvider(AUTHORITY, 0);
            if (provider == null || !LINK_PACKAGE.equals(provider.packageName)) return false;
            return pm.checkSignatures(c.getPackageName(), LINK_PACKAGE) == PackageManager.SIGNATURE_MATCH;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Naki Link's recent titles, newest first: {@code recent} when this Naki Link has it, else its single
     * {@code last}. Empty when Naki Link is missing, untrusted or has nothing fresh.
     */
    static List<Entry> recent(Context c) {
        if (!trusted(c)) return Collections.emptyList();
        ContentResolver cr = c.getContentResolver();
        try {
            Bundle b = cr.call(history(), "recent", null, null);
            List<Entry> list = b == null ? null : parseRecent(b);
            if (list != null) return list;
            Bundle last = cr.call(history(), "last", null, null);
            Entry e = last == null ? null : entry(last);
            return e == null ? Collections.emptyList() : Collections.singletonList(e);
        } catch (RuntimeException e) {   // not installed (IllegalArgumentException), no permission (SecurityException)
            Log.d(TAG, "no history: " + e);
            return Collections.emptyList();
        }
    }

    /** The entries of a {@code recent} answer (a list of Bundles, or a JSON array), or null when it has none. */
    @SuppressWarnings("deprecation")
    private static List<Entry> parseRecent(Bundle b) {
        // Naki OS: Naki Link answers "items" (a list of Bundles); "entries" and "recent" are older spellings
        Object raw = b.get("items");
        if (raw == null) raw = b.get("entries");
        if (raw == null) raw = b.get("recent");
        if (raw == null) return null;
        List<Entry> out = new ArrayList<>();
        if (raw instanceof List) {
            for (Object o : (List<?>) raw) if (o instanceof Bundle) add(out, entry((Bundle) o));
        } else if (raw instanceof Parcelable[]) {
            for (Parcelable o : (Parcelable[]) raw) if (o instanceof Bundle) add(out, entry((Bundle) o));
        } else if (raw instanceof String) {
            try {
                JSONArray a = new JSONArray((String) raw);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o == null) continue;
                    add(out, entry(o.optString("key", null), o.optString("label", null), o.optString("app", null),
                            o.optInt("percent", -1), o.optLong("at", 0), o.optLong("remainingMs", 0)));
                }
            } catch (org.json.JSONException e) {
                return null;
            }
        } else {
            return null;
        }
        return out;
    }

    private static void add(List<Entry> out, Entry e) {
        if (e != null && out.size() < MAX * 2) out.add(e);
    }

    @SuppressWarnings("deprecation")
    private static Entry entry(Bundle b) {
        return entry(b.getString("key"), b.getString("label"), b.getString("app"), (int) number(b.get("percent"), -1),
                number(b.get("at"), 0), number(b.get("remainingMs"), 0));
    }

    private static Entry entry(String key, String label, String app, int percent, long at, long remainingMs) {
        if (label == null || label.trim().isEmpty() || app == null || app.isEmpty()) return null;
        label = label.trim();
        if (label.length() > 80) label = label.substring(0, 80) + "…";
        // An old Naki Link answers «last» without a key: resume then goes back to its last title.
        return new Entry(key == null ? "" : key, label, app, Math.min(100, percent), at, remainingMs, null, null);
    }

    private static long number(Object o, long fallback) {
        return o instanceof Number ? ((Number) o).longValue() : fallback;
    }

    /** The cover Naki Link keeps for a key, decoded to about w×h; null when there is none. */
    static Bitmap thumb(Context c, String key, int w, int h) {
        if (key == null || key.isEmpty() || !trusted(c)) return null;
        try {
            Bundle b = c.getContentResolver().call(history(), "thumb", key, null);
            if (b == null) return null;
            for (String name : b.keySet()) {
                @SuppressWarnings("deprecation") Object v = b.get(name);
                if (v instanceof Bitmap) return (Bitmap) v;
                byte[] bytes = null;
                if (v instanceof byte[]) bytes = (byte[]) v;
                else if (v instanceof ParcelFileDescriptor) bytes = read((ParcelFileDescriptor) v);
                if (bytes != null) return decode(bytes, w, h);
            }
        } catch (RuntimeException e) {
            Log.d(TAG, "no thumb: " + e);
        }
        return null;
    }

    /** All of a descriptor's bytes (a pipe cannot seek, and decoding needs two passes), up to MAX_THUMB_BYTES. */
    private static byte[] read(ParcelFileDescriptor pfd) {
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
            return readAll(in);
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > MAX_THUMB_BYTES) return null;
        }
        return out.toByteArray();
    }

    /** Decodes at the largest power-of-two sample that still covers w×h, without alpha (the cards are opaque). */
    static Bitmap decode(byte[] bytes, int w, int h) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            o.inJustDecodeBounds = false;
            o.inSampleSize = WallpaperSize.sampleSize(o.outWidth, o.outHeight, w, h);
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    /** Asks Naki Link to go back to this key (its last title for an empty key); false when it could not be asked. */
    static boolean resume(Context c, String key) {
        if (!trusted(c)) return false;
        try {
            Bundle b = c.getContentResolver().call(history(), "resume", key == null || key.isEmpty() ? null : key, null);
            return b != null && b.getBoolean("ok");
        } catch (RuntimeException e) {
            Log.w(TAG, "resume: " + e);
            return false;
        }
    }

    // ---- the system's Watch Next ----------------------------------------------------------------------------

    /**
     * Other apps' Watch Next rows, most recently engaged first, when this launcher holds READ_TV_LISTINGS (granted
     * with pm grant; never asked for). Read without a selection and filtered here: firmware differs in which
     * columns it lets a selection name.
     */
    static List<Entry> watchNext(Context c) {
        if (c.checkSelfPermission(READ_TV_LISTINGS) != PackageManager.PERMISSION_GRANTED) return Collections.emptyList();
        List<Entry> out = new ArrayList<>();
        List<Long> engaged = new ArrayList<>();
        try (Cursor cur = c.getContentResolver().query(Uri.parse(WATCH_NEXT), null, null, null, null)) {
            if (cur == null) return out;
            int pkg = cur.getColumnIndex("package_name"), title = cur.getColumnIndex("title"),
                    pos = cur.getColumnIndex("last_playback_position_millis"), dur = cur.getColumnIndex("duration_millis"),
                    intent = cur.getColumnIndex("intent_uri"), poster = cur.getColumnIndex("poster_art_uri"),
                    when = cur.getColumnIndex("last_engagement_time_utc_millis"), browsable = cur.getColumnIndex("browsable");
            if (pkg < 0 || title < 0 || intent < 0) return out;
            while (cur.moveToNext() && out.size() < 32) {
                String app = cur.getString(pkg), name = cur.getString(title), uri = cur.getString(intent);
                if (app == null || app.equals(c.getPackageName()) || name == null || name.trim().isEmpty()
                        || uri == null || uri.isEmpty()) continue;
                if (browsable >= 0 && !cur.isNull(browsable) && cur.getInt(browsable) == 0) continue;
                long p = pos >= 0 ? cur.getLong(pos) : 0, d = dur >= 0 ? cur.getLong(dur) : 0;
                long at = when >= 0 ? cur.getLong(when) : 0;
                Entry e = new Entry(null, name.trim(), app, percent(p, d), at, d > 0 && p > 0 ? d - p : 0, uri,
                        poster >= 0 ? cur.getString(poster) : null);
                // Newest first: insertion sort, the list is short.
                int i = 0;
                while (i < engaged.size() && engaged.get(i) >= at) i++;
                engaged.add(i, at);
                out.add(i, e);
            }
        } catch (RuntimeException e) {
            Log.d(TAG, "no watch next: " + e);
        }
        return out;
    }

    /**
     * A Watch Next row's own intent, kept inside the app that published the row: an intent: URI may name any
     * component, so the package is pinned and URI-grant flags and selectors are dropped. Null when unparsable.
     */
    static Intent watchNextIntent(Entry e) {
        if (e == null || e.intentUri == null) return null;
        try {
            Intent i = Intent.parseUri(e.intentUri, Intent.URI_INTENT_SCHEME);
            i.setSelector(null);
            i.setComponent(null);
            i.setPackage(e.app);
            i.setClipData(null);
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            return i;
        } catch (java.net.URISyntaxException | RuntimeException ex) {
            return null;
        }
    }

    /**
     * A Watch Next poster from a content: or android.resource: URI, or an https link (Netflix and most apps publish
     * those): fetched with short timeouts, https only (redirects too), at most 2 MB, never anything else.
     */
    static Bitmap poster(Context c, String uri, int w, int h) {
        if (uri == null) return null;
        Uri u = Uri.parse(uri);
        String scheme = u.getScheme();
        if ("https".equals(scheme)) {
            byte[] bytes = fetch(uri);
            return bytes == null ? null : decode(bytes, w, h);
        }
        if (!ContentResolver.SCHEME_CONTENT.equals(scheme) && !ContentResolver.SCHEME_ANDROID_RESOURCE.equals(scheme)) {
            return null;
        }
        try (InputStream in = c.getContentResolver().openInputStream(u)) {
            byte[] bytes = in == null ? null : readAll(in);
            return bytes == null ? null : decode(bytes, w, h);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static final int MAX_WEB_BYTES = 2 * 1024 * 1024;

    /** HTTPS GET for a poster: 4 s to connect, 6 s to read, https redirects only, at most 2 MB; null on anything else. */
    static byte[] fetch(String link) {
        try {
            for (int hop = 0; hop < 4; hop++) {
                if (link == null || !link.startsWith("https://")) return null;
                java.net.HttpURLConnection h = (java.net.HttpURLConnection) new java.net.URL(link).openConnection();
                h.setConnectTimeout(4000);
                h.setReadTimeout(6000);
                h.setInstanceFollowRedirects(false);
                try {
                    int code = h.getResponseCode();
                    if (code / 100 == 3) {
                        link = h.getHeaderField("Location");
                        continue;
                    }
                    if (code != 200 || h.getContentLengthLong() > MAX_WEB_BYTES) return null;
                    try (InputStream in = h.getInputStream()) {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        byte[] buf = new byte[32 * 1024];
                        for (int n; (n = in.read(buf)) > 0; ) {
                            out.write(buf, 0, n);
                            if (out.size() > MAX_WEB_BYTES) return null;
                        }
                        return out.toByteArray();
                    }
                } finally {
                    h.disconnect();
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "poster: " + e);
        }
        return null;
    }

    // ---- pure helpers (unit tested) -------------------------------------------------------------------------

    static int percent(long position, long duration) {
        if (duration <= 0 || position <= 0) return -1;
        return (int) Math.max(0, Math.min(100, position * 100 / duration));
    }

    /**
     * Naki Link's titles first (they resume at the right place), then Watch Next rows whose title is not already
     * there, up to max. Titles match ignoring case, spaces and punctuation, so «Дюна: Часть вторая» from Naki Link
     * and «Дюна. Часть вторая» from Watch Next are one card.
     */
    static List<Entry> merge(List<Entry> link, List<Entry> system, int max) {
        List<Entry> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<List<Entry>> sources = new ArrayList<>();
        sources.add(link);
        sources.add(system);
        for (List<Entry> list : sources) {
            for (Entry e : list) {
                if (out.size() >= max) return out;
                if (seen.add(titleKey(e.label))) out.add(e);
            }
        }
        return out;
    }

    /** A title reduced to its letters and digits, lower case, ё as е: the dedupe key. */
    static String titleKey(String title) {
        if (title == null) return "";
        StringBuilder b = new StringBuilder();
        String lower = title.toLowerCase(Locale.ROOT).replace('ё', 'е');
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if (Character.isLetterOrDigit(ch)) b.append(ch);
        }
        return b.toString();
    }

    /** {hours, minutes} left, rounded up to the next minute; null when unknown (0 or less). */
    static int[] remaining(long ms) {
        if (ms <= 0) return null;
        long minutes = (ms + 59_999) / 60_000;
        return new int[]{(int) (minutes / 60), (int) (minutes % 60)};
    }
}
