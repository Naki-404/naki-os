package dev.naki.link;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;

import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.ArrayList;

/**
 * The launcher's «Продолжить просмотр» (content://dev.naki.link.history): what was watched, with covers, and
 * «resume» to go back to it the same way as «Алиса, продолжи то, что смотрел». Only apps signed with Naki Link's own
 * key may ask: the permission is signature level, and every call() and openFile() checks it by hand (Android does
 * not check it for call()).
 *
 * <ul>
 * <li>call("last") → label, app, at, percent (−1 unknown) of the newest entry watched in the past 4 days.</li>
 * <li>call("recent") → "items": up to 8 Bundles, newest first, watched in the past 14 days: key, label, app,
 *     percent (−1 unknown), at (ms), remainingMs (−1 unknown), thumb (id for openFile, absent without a cover).</li>
 * <li>call("resume", key?) → ok; resumes that entry (by its key from "recent"), or the newest without a key.</li>
 * <li>call("thumb", key) → "jpeg": the entry's cover (at most 400×225, ~20–40 KB), absent without one.</li>
 * <li>openFile("content://dev.naki.link.history/thumb/&lt;thumb id&gt;", "r") → the same JPEG as a file.</li>
 * </ul>
 */
public final class HistoryProvider extends ContentProvider {
    static final String PERMISSION = "dev.naki.link.permission.HISTORY";
    /** Older than this, the pill does not show: yesterday's film is a suggestion, last month's is noise. */
    private static final long FRESH_MS = 4L * 24 * 3600 * 1000;
    /** The row of cards shows a little further back. */
    private static final long RECENT_MS = 14L * 24 * 3600 * 1000;
    private static final int RECENT_MAX = 8;
    private static final int FINISHED_PERCENT = 97;

    @Override
    public boolean onCreate() {
        return true;
    }

    private void checkCaller() {
        if (getContext().checkCallingPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("needs " + PERMISSION);
        }
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        checkCaller();
        Watcher.start(getContext());
        Bundle out = new Bundle();
        switch (method) {
            case "last": {
                JSONObject e = Watcher.find("");
                if (e == null || System.currentTimeMillis() - e.optLong("at") > FRESH_MS) return out;
                out.putString("key", e.optString("k"));
                out.putString("label", Watcher.describe(e));
                out.putString("app", e.optString("app"));
                out.putLong("at", e.optLong("at"));
                out.putInt("percent", percent(e));
                return out;
            }
            case "recent": {
                ArrayList<Bundle> items = new ArrayList<>();
                java.util.List<JSONObject> recent = Watcher.recent(RECENT_MAX, RECENT_MS);
                // watched to the end (the credits at most): nothing to continue
                recent.removeIf(e -> percent(e) >= FINISHED_PERCENT);
                Watcher.backfillCovers(recent);   // in the background; the next return to Home shows them
                for (JSONObject e : recent) {
                    Bundle b = new Bundle();
                    String key = e.optString("k");
                    long pos = e.optLong("pos"), dur = e.optLong("dur");
                    b.putString("key", key);
                    b.putString("label", Watcher.describe(e));
                    b.putString("app", e.optString("app"));
                    b.putInt("percent", percent(e));
                    b.putLong("at", e.optLong("at"));
                    b.putLong("remainingMs", dur > 0 ? Math.max(0, dur - pos) : -1);
                    String id = Watcher.thumbId(key);
                    if (Watcher.thumbFile(getContext(), id).isFile()) b.putString("thumb", id);
                    items.add(b);
                }
                out.putParcelableArrayList("items", items);
                return out;
            }
            case "thumb": {
                if (arg == null || arg.isEmpty()) return out;
                File f = Watcher.thumbFile(getContext(), Watcher.thumbId(arg));
                if (!f.isFile() || f.length() > 256 * 1024) return out;
                try {
                    out.putByteArray("jpeg", java.nio.file.Files.readAllBytes(f.toPath()));
                } catch (java.io.IOException e) {
                    // removed meanwhile: no cover
                }
                return out;
            }
            case "resume": {
                LinkService.start(getContext());
                final android.content.Context c = getContext().getApplicationContext();
                final String key = arg == null ? "" : arg;
                new Thread(() -> {
                    try {
                        Object[] r = CloudCommands.run(c, new JSONObject().put("cmd", "resume_last").put("key", key));
                        LinkService.journal("[лаунчер продолжить] " + r[1]);
                        if (!(Boolean) r[0]) Watcher.show(String.valueOf(r[1]), 4000);
                    } catch (Exception ex) {
                        LinkService.journal("[лаунчер продолжить] ошибка: " + ex);
                    }
                }, "naki-resume").start();
                out.putBoolean("ok", true);
                return out;
            }
            default:
                return out;
        }
    }

    private static int percent(JSONObject e) {
        long pos = e.optLong("pos"), dur = e.optLong("dur");
        return dur > 0 ? (int) Math.max(0, Math.min(100, pos * 100 / dur)) : -1;
    }

    /** content://dev.naki.link.history/thumb/<16 hex>: a cover, read-only. */
    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        checkCaller();
        if (!"r".equals(mode)) throw new SecurityException("read-only");
        java.util.List<String> seg = uri.getPathSegments();
        if (seg.size() != 2 || !"thumb".equals(seg.get(0)) || !seg.get(1).matches("[0-9a-f]{16}")) {
            throw new FileNotFoundException(uri.toString());
        }
        File f = Watcher.thumbFile(getContext(), seg.get(1));
        if (!f.isFile()) throw new FileNotFoundException(uri.toString());
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    // Not a table: everything goes through call() and openFile().
    @Override public Cursor query(Uri uri, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri uri) { return uri.getPath() != null && uri.getPath().startsWith("/thumb/") ? "image/jpeg" : null; }
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
