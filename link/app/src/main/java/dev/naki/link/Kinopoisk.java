package dev.naki.link;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Kinopoisk's own catalogue, without its screen: the app publishes a search-suggestions provider for the TV's
 * global search. Asking it gives titles with years and the link that opens exactly that title, so "включи
 * Интерстеллар" never depends on typing into its on-screen keyboard or on which card happens to be first.
 */
final class Kinopoisk {
    static final String PKG = "ru.kinopoisk.tv";
    private static final Uri SUGGEST = Uri.parse("content://ru.kinopoisk.tv.search.kinopoisk.tv/search_suggest_query");

    private Kinopoisk() {}

    /** Every row the provider gives for the query, all columns as text (empty list if it is not there). */
    static List<Map<String, String>> rows(Context c, String query) {
        List<Map<String, String>> out = new ArrayList<>();
        unreachable = false;
        try (Cursor cur = c.getContentResolver().query(SUGGEST, null, null, new String[]{query}, null)) {
            if (cur == null) {
                unreachable = true;
                return out;
            }
            while (cur.moveToNext() && out.size() < 30) {
                Map<String, String> row = new LinkedHashMap<>();
                for (int i = 0; i < cur.getColumnCount(); i++) {
                    String v = cur.getType(i) == Cursor.FIELD_TYPE_BLOB ? "<blob>" : cur.getString(i);
                    if (v != null) row.put(cur.getColumnName(i), v);
                }
                out.add(row);
            }
        } catch (RuntimeException e) {
            unreachable = true;
            LinkService.journal("[kinopoisk] каталог недоступен: " + e.getClass().getSimpleName() + " " + e.getMessage());
        }
        return out;
    }

    /**
     * Whether the last rows() could not reach the catalogue at all. TCL's firmware (TclAppBoot) refuses to start
     * Kinopoisk's process for another app's query, so with Kinopoisk closed the catalogue does not answer.
     */
    private static volatile boolean unreachable;

    /** rows() for a title about to be opened in Kinopoisk anyway: if the catalogue is asleep, open Kinopoisk first. */
    private static List<Map<String, String>> rowsWaking(Context c, String query) {
        List<Map<String, String>> out = rows(c, query);
        if (!out.isEmpty() || !unreachable) return out;
        Actions.wake(c);
        Actions.openApp(c, PKG);
        for (int i = 0; i < 16 && unreachable; i++) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return out;
            }
            out = rows(c, query);
        }
        return out;
    }

    static String norm(String s) {
        return s == null ? "" : s.toLowerCase(java.util.Locale.ROOT).replace('ё', 'е')
                .replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    /**
     * The catalogue row for a title, or null. The Russian title or the original one must match: exactly is best,
     * "Дюна" for "Дюна: Часть вторая" is weaker; among equals the catalogue's own order and rating decide.
     * A row that matches nothing is never taken, so a wrong film is not opened just for being first.
     * exactOnly: only the exact title (when the phrase may not have been a title at all).
     */
    static Map<String, String> find(Context c, String title, String alt, boolean exactOnly) {
        List<Map<String, String>> all = candidates(c, title, alt, exactOnly);
        return all.isEmpty() ? null : all.get(0);
    }

    /** Every row that matches the title, best first (a series and the films named after it all match "Лунтик"). */
    static List<Map<String, String>> candidates(Context c, String title, String alt, boolean exactOnly) {
        List<Map<String, String>> out = new ArrayList<>();
        String want = norm(title), orig = norm(alt);
        if (want.isEmpty()) return out;
        // exactOnly: the phrase may not be a title at all, so Kinopoisk is not opened just to ask
        List<Map<String, String>> rows = exactOnly ? rows(c, title) : rowsWaking(c, title);
        if (rows.isEmpty() && !orig.isEmpty()) rows = exactOnly ? rows(c, alt) : rowsWaking(c, alt);
        List<double[]> scored = new ArrayList<>();   // {score, row index}
        for (int i = 0; i < rows.size(); i++) {
            Map<String, String> r = rows.get(i);
            if (r.get("suggest_intent_data") == null) continue;
            String t = norm(r.get("suggest_text_1")), o = norm(r.get("suggest_text_2"));
            double s = 0;
            if (t.equals(want) || (!orig.isEmpty() && o.equals(orig))) s = 100;
            else if (t.startsWith(want + " ") || (!orig.isEmpty() && o.startsWith(orig + " "))) s = 60;
            else if (stemPrefix(want, t) == 2) s = 70;   // "друзей" → «Друзья», "лунтика" → «Лунтик»
            else if (want.startsWith(t + " ") && t.length() >= 4) s = 50;
            else if (stemPrefix(want, t) == 1) s = 45;   // "лунтика" → «Лунтик и его друзья»
            else if (t.contains(want) && want.length() >= 4) s = 40;
            if (s == 0 || (exactOnly && s < 100)) continue;
            try { s += Integer.parseInt(r.getOrDefault("suggest_rating_score", "0")) / 20.0; } catch (NumberFormatException ignored) {}
            s -= i * 0.8;   // the catalogue's own relevance order
            scored.add(new double[]{s, i});
        }
        scored.sort((x, y) -> Double.compare(y[0], x[0]));
        for (double[] x : scored) out.add(rows.get((int) x[1]));
        return out;
    }

    /** The same word up to its ending, as Russian speech bends titles: "друзей" ~ "друзья", "лунтика" ~ "лунтик". */
    private static boolean sameStem(String a, String b) {
        int n = 0, max = Math.min(a.length(), b.length());
        while (n < max && a.charAt(n) == b.charAt(n)) n++;
        return (n == a.length() && n == b.length()) || n >= Math.max(3, Math.max(a.length(), b.length()) - 2);
    }

    /** 2: the title is the wanted words up to their endings; 1: it starts with them; 0: neither. */
    private static int stemPrefix(String want, String title) {
        String[] w = want.split(" "), x = title.split(" ");
        if (w.length > x.length) return 0;
        for (int i = 0; i < w.length; i++) if (!sameStem(w[i], x[i])) return 0;
        return w.length == x.length ? 2 : 1;
    }

    /** Opens the title page from a catalogue row (kpatv://film?filmId=…). */
    static boolean open(Context c, Map<String, String> row) {
        try {
            android.content.Intent i = new android.content.Intent(
                    row.getOrDefault("suggest_intent_action", android.content.Intent.ACTION_VIEW),
                    Uri.parse(row.get("suggest_intent_data")))
                    .setPackage(PKG).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (RuntimeException e) {
            LinkService.journal("[kinopoisk] не открылось: " + e.getMessage());
            return false;
        }
    }

    /** `dumpsys activity service dev.naki.link/.LinkService kp <query>`: the raw rows, for debugging. */
    static void describe(Context c, String query, PrintWriter out) {
        List<Map<String, String>> rows = rows(c, query);
        out.println("kinopoisk «" + query + "»: " + rows.size() + " rows");
        for (Map<String, String> r : rows) out.println("  " + r);
    }
}
