package dev.naki.link;

import android.accessibilityservice.AccessibilityService;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;
import java.util.Locale;

/**
 * Bound by the system, which lets Naki Link put the TV to sleep (GLOBAL_ACTION_LOCK_SCREEN), open apps from the
 * background and know which app is in front. For voice commands it can also look at the window in front —
 * only at that moment — to type a search into a search field or press the focused item ("включи первое").
 * It filters no keys: the remote behaves exactly as before.
 */
public final class LinkAccessibility extends AccessibilityService {
    static volatile LinkAccessibility instance;

    @Override
    protected void onServiceConnected() {
        instance = this;
    }

    /** Only the package of the window in front, so each app's outlet shows whether that app is open. */
    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.getPackageName() == null) return;
        LinkService.onForeground(event.getPackageName().toString());
    }

    @Override
    public void onInterrupt() {}

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    // ---- helpers for voice commands -----------------------------------------------------------------

    /**
     * The window in front, read fresh. The service listens only to window changes, so the system's node cache
     * never hears that an app redrew (Kinopoisk's search box, its focus): without clearing it every read would
     * see the screen as it was when the window opened.
     */
    AccessibilityNodeInfo root() {
        if (android.os.Build.VERSION.SDK_INT >= 33) clearCache();
        return getRootInActiveWindow();
    }

    /**
     * Queues a node's children. A child can vanish while the app redraws (a page that is still loading) and comes
     * back as null — ArrayDeque refuses nulls, and that once took the whole app down.
     */
    private static void kids(ArrayDeque<AccessibilityNodeInfo> q, AccessibilityNodeInfo n) {
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo k = n.getChild(i);
            if (k != null) q.add(k);
        }
    }

    /** Package of the window in front, or "". */
    String frontPackage() {
        AccessibilityNodeInfo root = root();
        return root == null || root.getPackageName() == null ? "" : root.getPackageName().toString();
    }

    /**
     * Packages of the windows that take the remote's keys now: the active window and any focused one (a system
     * dialog over an app). The voice commands' safety check (CloudCommands.guard) looks at these.
     */
    java.util.Set<String> keyWindowPackages() {
        java.util.Set<String> out = new java.util.HashSet<>();
        String front = frontPackage();
        if (!front.isEmpty()) out.add(front);
        try {
            for (android.view.accessibility.AccessibilityWindowInfo w : getWindows()) {
                if (!w.isActive() && !w.isFocused()) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && r.getPackageName() != null) out.add(r.getPackageName().toString());
            }
        } catch (RuntimeException ignored) {
            // windows changed while reading: the active one above is enough
        }
        if (out.isEmpty() && !LinkService.foreground().isEmpty()) out.add(LinkService.foreground());
        return out;
    }

    /** The first editable field in the window in front (a search box), or null. */
    AccessibilityNodeInfo findEditable() {
        AccessibilityNodeInfo root = root();
        if (root == null) return null;
        AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f != null && f.isEditable()) return f;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isEditable() || (n.getClassName() != null && n.getClassName().toString().endsWith("EditText"))) return n;
            kids(q, n);
        }
        return null;
    }

    static boolean setText(AccessibilityNodeInfo field, String text) {
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        return field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
    }

    /** A node whose text or description equals one of the labels (case-insensitive), or null. */
    AccessibilityNodeInfo findLabel(String... labels) {
        AccessibilityNodeInfo root = root();
        if (root == null) return null;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            String t = n.getText() == null ? "" : n.getText().toString().trim();
            String d = n.getContentDescription() == null ? "" : n.getContentDescription().toString().trim();
            for (String l : labels) {
                if (l.equalsIgnoreCase(t) || l.equalsIgnoreCase(d)) return n;
            }
            kids(q, n);
        }
        return null;
    }

    /** A visible node whose text or description starts with one of the prefixes (a "Смотреть …" button), or null. */
    AccessibilityNodeInfo findStarting(String... prefixes) {
        AccessibilityNodeInfo root = root();
        if (root == null) return null;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            String t = (n.getText() == null ? "" : n.getText().toString().trim()).toLowerCase(Locale.ROOT);
            String d = (n.getContentDescription() == null ? "" : n.getContentDescription().toString().trim()).toLowerCase(Locale.ROOT);
            if (n.isVisibleToUser()) {
                for (String p : prefixes) {
                    String l = p.toLowerCase(Locale.ROOT);
                    if (t.startsWith(l) || d.startsWith(l)) return n;
                }
            }
            kids(q, n);
        }
        return null;
    }

    /**
     * The first result card under an on-screen keyboard: the top-left large focusable item below the lowest
     * of the given keyboard labels. Null if there is none.
     */
    AccessibilityNodeInfo firstCardBelow(String... keyboardLabels) {
        java.util.List<AccessibilityNodeInfo> cards = cardsBelow(keyboardLabels);
        return cards.isEmpty() ? null : cards.get(0);
    }

    /**
     * The large focusable items below an on-screen keyboard (search results), in reading order: row by row
     * (rows within 20 px count as one), left to right. Nested duplicates of the same card are dropped.
     */
    java.util.List<AccessibilityNodeInfo> cardsBelow(String... keyboardLabels) {
        java.util.List<AccessibilityNodeInfo> out = new java.util.ArrayList<>();
        AccessibilityNodeInfo root = root();
        if (root == null) return out;
        android.graphics.Rect r = new android.graphics.Rect();
        int floor = -1;
        for (String l : keyboardLabels) {
            AccessibilityNodeInfo k = findLabel(l);
            if (k != null) { k.getBoundsInScreen(r); floor = Math.max(floor, r.bottom); }
        }
        if (floor < 0) return out;
        java.util.List<android.graphics.Rect> boxes = new java.util.ArrayList<>();
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isVisibleToUser() && (n.isClickable() || n.isFocusable())) {
                android.graphics.Rect b = new android.graphics.Rect();
                n.getBoundsInScreen(b);
                boolean inside = false;
                for (android.graphics.Rect o : boxes) if (o.contains(b.centerX(), b.centerY())) inside = true;
                if (b.top > floor && b.width() > 150 && b.height() > 100 && !inside) {
                    out.add(n);
                    boxes.add(b);
                }
            }
            kids(q, n);
        }
        java.util.List<Integer> order = new java.util.ArrayList<>();
        for (int i = 0; i < out.size(); i++) order.add(i);
        order.sort((x, y) -> {
            android.graphics.Rect a1 = boxes.get(x), b1 = boxes.get(y);
            if (Math.abs(a1.top - b1.top) > 20) return Integer.compare(a1.top, b1.top);
            return Integer.compare(a1.left, b1.left);
        });
        java.util.List<AccessibilityNodeInfo> sorted = new java.util.ArrayList<>();
        for (int i : order) sorted.add(out.get(i));
        return sorted;
    }

    /** True if any visible text or description in the window in front contains one of the parts (case-insensitive). */
    boolean screenHas(String... parts) {
        AccessibilityNodeInfo root = root();
        if (root == null) return false;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            String s = ((n.getText() == null ? "" : n.getText()) + " " + (n.getContentDescription() == null ? "" : n.getContentDescription()))
                    .toLowerCase(Locale.ROOT);
            if (n.isVisibleToUser()) {
                for (String p : parts) if (s.contains(p.toLowerCase(Locale.ROOT))) return true;
            }
            kids(q, n);
        }
        return false;
    }

    // ---- "нажми поиск", "выбери Слабый герой": an on-screen item by what the user calls it ----------------

    /** Russian word stems → the English words apps use in their view ids (searchButton, profileButton…). */
    private static final String[][] ID_WORDS = {
            {"поиск", "search"}, {"найт", "search"}, {"иска", "search"}, {"главн", "home"}, {"домо", "home"},
            {"тв", "tv", "live", "channel"}, {"телеви", "tv", "live"}, {"канал", "channel", "tv", "live"}, {"эфир", "live", "tv"},
            {"спорт", "sport"}, {"музык", "music"}, {"магаз", "store", "shop"}, {"покуп", "store", "purchases"},
            {"мое", "personal", "my", "favorite", "bookmark", "library"}, {"мои", "personal", "my", "favorite", "library"},
            {"избран", "favorite", "bookmark", "personal"}, {"заклад", "bookmark", "favorite", "personal"},
            {"подпис", "subscription", "subscriptions"}, {"профил", "profile", "account", "user"},
            {"аккаун", "profile", "account", "user"}, {"учетн", "account", "profile"}, {"настро", "settings", "setting"},
            {"катал", "catalog", "browse"}, {"фильм", "movie", "movies", "film", "films"}, {"сериал", "series", "show", "shows"},
            {"детск", "kids", "child"}, {"библио", "library"}, {"трейл", "trailer"}, {"смотр", "play", "watch"},
            {"закры", "close"}, {"отмен", "cancel"}, {"дале", "next", "continue"}, {"пропус", "skip"},
    };

    /** Words that only say what kind of thing to press: "вкладку поиск", "кнопку смотреть", "на профиль". */
    private static final java.util.Set<String> FILLER = new java.util.HashSet<>(java.util.Arrays.asList(
            "на", "в", "во", "по", "мне", "пожалуйста", "вкладку", "вкладка", "раздел", "кнопку", "кнопка", "пункт",
            "страницу", "экран", "приложение", "это", "этот", "эту", "там", "тут", "сюда"));

    static String normLabel(CharSequence s) {
        return s == null ? "" : s.toString().toLowerCase(Locale.ROOT).replace('ё', 'е')
                .replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    private static String stem(String w) {
        return w.length() <= 4 ? w : w.substring(0, Math.max(4, w.length() - 2));
    }

    private static boolean sameWord(String a, String b) {
        return a.equals(b) || (a.length() >= 3 && b.length() >= 3 && (a.startsWith(stem(b)) || b.startsWith(stem(a))));
    }

    /** The spoken words that name the thing (filler dropped), or the whole phrase if that leaves nothing. */
    static String[] wantedWords(String spoken) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String w : normLabel(spoken).split(" ")) if (!w.isEmpty() && !FILLER.contains(w)) out.add(w);
        if (out.isEmpty()) out.addAll(java.util.Arrays.asList(normLabel(spoken).split(" ")));
        return out.toArray(new String[0]);
    }

    /** How well a label (text / description) answers the spoken words, 0–100. */
    static int labelScore(String label, String[] want) {
        String l = normLabel(label);
        if (l.isEmpty()) return 0;
        String q = String.join(" ", want);
        if (l.equals(q)) return 100;
        // "Главная роль" only starts with "главная": a button whose id says home is the better answer
        if (q.length() >= 3 && l.startsWith(q)) return 76;
        if (q.length() >= 4 && l.contains(q)) return 70;
        String[] lw = l.split(" ");
        int hit = 0;
        for (String w : want) for (String x : lw) if (sameWord(w, x)) { hit++; break; }
        if (hit == 0) return 0;
        int s = 80 * hit / want.length;
        // a short label that covers only part of a long phrase is a weaker answer
        if (hit < lw.length) s -= 5 * Math.min(4, lw.length - hit);
        return s;
    }

    /** How well a view id ("searchButton", "profile_button") answers the spoken words, 0, 72 or 86. */
    static int idScore(String id, String[] want) {
        if (id == null || id.isEmpty()) return 0;
        String words = " " + id.replaceFirst(".*:id/", "").replaceAll("([a-z])([A-Z])", "$1 $2").replaceAll("[_\\-.]", " ")
                .toLowerCase(Locale.ROOT) + " ";
        for (String w : want) {
            for (String[] m : ID_WORDS) {
                if (!w.startsWith(m[0]) && !(m[0].length() <= 2 && w.equals(m[0]))) continue;
                for (int i = 1; i < m.length; i++) if (words.contains(" " + m[i] + " ")) return want.length == 1 ? 86 : 72;
            }
        }
        return 0;
    }

    /** The visible item that best matches what the user called it, or null if nothing matches well enough. */
    AccessibilityNodeInfo findNamed(String spoken) {
        AccessibilityNodeInfo root = root();
        if (root == null) return null;
        String[] want = wantedWords(spoken);
        if (want.length == 0) return null;
        AccessibilityNodeInfo best = null;
        int bestScore = 0;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isVisibleToUser()) {
                int s = Math.max(Math.max(labelScore(n.getText() == null ? "" : n.getText().toString(), want),
                        labelScore(n.getContentDescription() == null ? "" : n.getContentDescription().toString(), want)),
                        idScore(n.getViewIdResourceName(), want));
                // a plain caption ("Голосовой поиск" over a search box) loses to a button with the same word
                if (s > 0 && !pressable(n)) s -= 30;
                // nor is a container the size of the screen (mainContainer) a thing to press
                if (s > 0) {
                    android.graphics.Rect b = new android.graphics.Rect();
                    n.getBoundsInScreen(b);
                    android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                    if ((long) b.width() * b.height() * 3 >= (long) dm.widthPixels * dm.heightPixels) s -= 40;
                }
                if (s > bestScore) { bestScore = s; best = n; }
            }
            kids(q, n);
        }
        return bestScore >= 60 ? best : null;
    }

    /** It or a parent takes a click or focus. */
    static boolean pressable(AccessibilityNodeInfo n) {
        for (AccessibilityNodeInfo x = n; x != null; x = x.getParent()) if (x.isClickable() || x.isFocusable()) return true;
        return false;
    }

    /**
     * Presses an item. Where the app shows its focus (TV apps), the way a remote does: arrows until the focus
     * is on it, then OK — Kinopoisk takes its menu only like that. Otherwise a click on it or its clickable
     * parent, else a tap on its middle.
     */
    boolean press(AccessibilityNodeInfo n) {
        if (focusable(n) != null && walkTo(focusable(n))) return true;
        if (click(n)) return true;
        android.graphics.Rect r = new android.graphics.Rect();
        n.getBoundsInScreen(r);
        return !r.isEmpty() && tap(r.centerX(), r.centerY());
    }

    private static AccessibilityNodeInfo focusable(AccessibilityNodeInfo n) {
        for (AccessibilityNodeInfo x = n; x != null; x = x.getParent()) if (x.isFocusable()) return x;
        return null;
    }

    /**
     * Moves the focus to the target with the remote's arrows and presses OK. Along a row or a column it goes
     * straight; diagonally it tries across first, then along. An arrow that does not move the focus closes that
     * way; when both are closed, or after 24 steps, it gives up.
     */
    boolean walkTo(AccessibilityNodeInfo target) {
        android.graphics.Rect t = new android.graphics.Rect(), f = new android.graphics.Rect(), before = new android.graphics.Rect();
        boolean hStuck = false, vStuck = false;
        int blind = 0;
        for (int i = 0; i < 24; i++) {
            AccessibilityNodeInfo focus = visibleFocus();
            if (!target.refresh()) return false;
            target.getBoundsInScreen(t);
            if (focus == null) {
                // The focus is inside something that draws itself (Compose, a player): step towards the target's
                // side of the screen until the focus shows up in a part we can see — e.g. Kinopoisk's menu.
                if (++blind > 5) return false;
                android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                int dx = t.centerX() - dm.widthPixels / 2, dy = t.centerY() - dm.heightPixels / 2;
                Actions.globalAction(Math.abs(dx) * dm.heightPixels >= Math.abs(dy) * dm.widthPixels
                        ? (dx < 0 ? GLOBAL_ACTION_DPAD_LEFT : GLOBAL_ACTION_DPAD_RIGHT)
                        : (dy < 0 ? GLOBAL_ACTION_DPAD_UP : GLOBAL_ACTION_DPAD_DOWN));
                try { Thread.sleep(300); } catch (InterruptedException e) { return false; }
                continue;
            }
            focus.getBoundsInScreen(f);
            // on it: the same node, or a box of about its size over it (not a whole row that happens to cover it)
            if (focus.equals(target) || t.contains(f.centerX(), f.centerY())
                    || (f.contains(t.centerX(), t.centerY()) && (long) f.width() * f.height() <= 4L * t.width() * t.height())) {
                Actions.globalAction(GLOBAL_ACTION_DPAD_CENTER);
                return true;
            }
            boolean sameRow = t.top < f.bottom && f.top < t.bottom, sameColumn = t.left < f.right && f.left < t.right;
            boolean horizontal = sameRow || (!sameColumn && !hStuck);
            if (horizontal && hStuck) horizontal = false;
            if (!horizontal && vStuck) horizontal = !hStuck;
            if (hStuck && vStuck) return false;
            int dir = horizontal ? (t.centerX() < f.centerX() ? GLOBAL_ACTION_DPAD_LEFT : GLOBAL_ACTION_DPAD_RIGHT)
                    : (t.centerY() < f.centerY() ? GLOBAL_ACTION_DPAD_UP : GLOBAL_ACTION_DPAD_DOWN);
            before.set(f);
            Actions.globalAction(dir);
            try { Thread.sleep(260); } catch (InterruptedException e) { return false; }
            AccessibilityNodeInfo now = visibleFocus();
            android.graphics.Rect after = new android.graphics.Rect();
            if (now != null) now.getBoundsInScreen(after);
            if (now == null || (now.equals(focus) && after.equals(before))) {
                if (horizontal) hStuck = true; else vStuck = true;
            } else {
                hStuck = false;
                vStuck = false;
            }
        }
        return false;
    }

    /**
     * The node with input focus, if it is a real item. A focus box over half the screen, or a whole row, is a container
     * that draws its own items (Kinopoisk's Compose rows report their whole view): where the focus really is,
     * is then unknown.
     */
    private AccessibilityNodeInfo visibleFocus() {
        AccessibilityNodeInfo r = root();
        AccessibilityNodeInfo f = r == null ? null : r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f == null) return null;
        android.graphics.Rect b = new android.graphics.Rect();
        f.getBoundsInScreen(b);
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        boolean container = (long) b.width() * b.height() * 2 >= (long) dm.widthPixels * dm.heightPixels
                || b.width() * 10 >= dm.widthPixels * 7;   // a whole row
        return container ? null : f;
    }

    /** A short touch at a point: apps that ignore the window tree's clicks still take a tap. */
    boolean tap(int x, int y) {
        android.graphics.Path p = new android.graphics.Path();
        p.moveTo(x, y);
        return dispatchGesture(new android.accessibilityservice.GestureDescription.Builder()
                .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null);
    }

    /** Debug: every visible node with a label, its flags and bounds, as the voice commands see them. */
    void describe(java.io.PrintWriter out) {
        AccessibilityNodeInfo root = root();
        if (root == null) { out.println("(no window)"); return; }
        out.println("window " + root.getPackageName());
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        android.graphics.Rect r = new android.graphics.Rect();
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            String t = n.getText() == null ? "" : n.getText().toString();
            String d = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
            String id = n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName();
            if (n.isVisibleToUser() && (!t.isEmpty() || !d.isEmpty() || n.isFocusable() || n.isClickable())) {
                n.getBoundsInScreen(r);
                out.println((t + " | " + d).replace('\n', ' ') + " | " + id.replaceFirst(".*:id/", "")
                        + (n.isClickable() ? " C" : "") + (n.isFocusable() ? " F" : "") + (n.isFocused() ? " *" : "")
                        + (n.isSelected() ? " S" : "") + " " + r.toShortString() + " " + n.getClassName());
            }
            kids(q, n);
        }
    }

    /** Clicks the node or its nearest clickable ancestor. */
    static boolean click(AccessibilityNodeInfo n) {
        for (AccessibilityNodeInfo x = n; x != null; x = x.getParent()) {
            if (x.isClickable()) return x.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        return n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    /** "OK" on the item that has focus (the first search result right after a search). */
    boolean clickFocused() {
        AccessibilityNodeInfo root = root();
        if (root == null) return false;
        AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f == null) f = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
        return f != null && click(f);
    }

    /** Types text on an app's own on-screen keyboard, key by key (for search boxes that are not editable). */
    /**
     * Types on an app's own on-screen keyboard (Kinopoisk) by clicking its keys. Only what the keyboard has: "ё" as
     * "е", punctuation as a space ("Акула: Шторм" → "АКУЛА ШТОРМ"), a key it does not show (a Latin letter on the
     * Russian layout) is left out. Returns what was typed ("" if nothing). Stops when a newer command comes.
     */
    String typeOnKeyboard(String text) {
        String clean = text.toUpperCase(Locale.ROOT).replace('Ё', 'Е')
                .replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
        StringBuilder typed = new StringBuilder();
        for (char ch : clean.toCharArray()) {
            CloudCommands.checkCancelled();
            if (ch == ' ') {
                AccessibilityNodeInfo space = findLabel("Пробел", "space");
                if (space != null && typed.length() > 0 && typed.charAt(typed.length() - 1) != ' ' && click(space)) typed.append(' ');
            } else {
                AccessibilityNodeInfo key = findLabel(String.valueOf(ch));
                if (key == null || !click(key)) continue;
                typed.append(ch);
            }
            CloudCommands.sleep(90);
        }
        return typed.toString().trim();
    }

    /** Where the focused item is (a card, a button), or null when nothing small enough has the focus. */
    android.graphics.Rect focusBounds() {
        android.graphics.Rect b = new android.graphics.Rect();
        AccessibilityNodeInfo f = visibleFocus();
        if (f != null) {
            f.getBoundsInScreen(b);
            return b;
        }
        // findFocus may stop at a row that holds the focus (Kinopoisk's episode rows): look for the focused item itself
        AccessibilityNodeInfo root = root();
        if (root == null) return null;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isFocused() && n.isVisibleToUser()) {
                n.getBoundsInScreen(b);
                if (b.width() * 10 < dm.widthPixels * 7 && !b.isEmpty()) return b;
            }
            kids(q, n);
        }
        return null;
    }

    /** Bounds of the first visible node whose text starts with the prefix (a "2 сезон, …" row title), or null. */
    android.graphics.Rect boundsStarting(String prefix) {
        AccessibilityNodeInfo n = findStarting(prefix);
        if (n == null) return null;
        android.graphics.Rect b = new android.graphics.Rect();
        n.getBoundsInScreen(b);
        return b;
    }

    /** Texts of the visible nodes that lie inside the rect: the title of a focused card drawn over it. */
    java.util.List<String> textsInside(android.graphics.Rect area) {
        java.util.List<String> out = new java.util.ArrayList<>();
        AccessibilityNodeInfo root = root();
        if (root == null || area == null) return out;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        android.graphics.Rect b = new android.graphics.Rect();
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isVisibleToUser() && n.getText() != null && n.getText().length() > 0) {
                n.getBoundsInScreen(b);
                if (area.contains(b)) out.add(n.getText().toString().trim());
            }
            kids(q, n);
        }
        return out;
    }

    /** The visible nodes that carry text, in tree order (a menu's options, a column of choices). */
    java.util.List<AccessibilityNodeInfo> visibleTexts() {
        java.util.List<AccessibilityNodeInfo> out = new java.util.ArrayList<>();
        AccessibilityNodeInfo root = root();
        if (root == null) return out;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isVisibleToUser() && n.getText() != null && n.getText().toString().trim().length() > 0) out.add(n);
            kids(q, n);
        }
        return out;
    }

    /**
     * True if an item of normal size that takes a click covers the point. Kinopoisk's track menu marks the chosen
     * option by making only its row unclickable; a layer over the whole screen ("Скрыть панель") does not count.
     */
    boolean clickableAt(int x, int y) {
        return clickableNodeAt(x, y) != null;
    }

    /** The smallest clickable item (not a full-screen layer) over the point, or null. */
    AccessibilityNodeInfo clickableNodeAt(int x, int y) {
        AccessibilityNodeInfo root = root();
        if (root == null) return null;
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        android.graphics.Rect b = new android.graphics.Rect();
        AccessibilityNodeInfo best = null;
        long bestArea = Long.MAX_VALUE;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isClickable() && n.isVisibleToUser()) {
                n.getBoundsInScreen(b);
                long area = (long) b.width() * b.height();
                if (b.contains(x, y) && area * 2 < (long) dm.widthPixels * dm.heightPixels && area < bestArea) {
                    best = n;
                    bestArea = area;
                }
            }
            kids(q, n);
        }
        return best;
    }

    /** Text of the focused item (a settings picker's option), or null. */
    String focusedText() {
        AccessibilityNodeInfo root = root();
        if (root == null) return null;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isFocused() && n.getText() != null && n.getText().length() > 0) return n.getText().toString().trim();
            kids(q, n);
        }
        return null;
    }

    // ---- a message over every app: reminders, the viewing limit, a setting that did not work ----------------

    private android.view.View message;

    /**
     * Shows a short text at the top of the screen for ms, over whatever plays. An accessibility overlay needs no
     * extra permission and takes no focus or touches, so the remote keeps working; a newer message replaces it.
     */
    void showMessage(String text, long ms) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            android.view.WindowManager wm = getSystemService(android.view.WindowManager.class);
            if (wm == null) return;
            if (message != null) {
                try { wm.removeView(message); } catch (RuntimeException ignored) { /* already gone */ }
                message = null;
            }
            android.widget.TextView v = new android.widget.TextView(this);
            v.setText(text);
            v.setTextColor(0xFFFFFFFF);
            v.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 46);
            v.setMaxWidth(1400);
            v.setPadding(48, 28, 48, 28);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xE61B1B1F);
            bg.setCornerRadius(28);
            v.setBackground(bg);
            android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT, android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                    android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    android.graphics.PixelFormat.TRANSLUCENT);
            lp.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
            lp.y = 72;
            try {
                wm.addView(v, lp);
            } catch (RuntimeException e) {
                LinkService.journal("Надпись на экране не показалась: " + e.getMessage());
                return;
            }
            message = v;
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                if (message != v) return;
                try { wm.removeView(v); } catch (RuntimeException ignored) { /* already gone */ }
                message = null;
            }, Math.max(2000, ms));
        });
    }

    /** Text of the first node whose view id ends with "/idEnd" (Kinopoisk's searchTextView), or null. */
    String textOfId(String idEnd) {
        AccessibilityNodeInfo root = root();
        if (root == null) return null;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            String id = n.getViewIdResourceName();
            if (id != null && id.endsWith("/" + idEnd)) return n.getText() == null ? "" : n.getText().toString();
            kids(q, n);
        }
        return null;
    }

    /**
     * What is on the screen in a few words, for the model: the app, then visible labels in reading order (focused
     * one marked with *). Single keyboard letters and long descriptions are left out; at most max labels.
     */
    org.json.JSONObject brief(int max) {
        org.json.JSONObject out = new org.json.JSONObject();
        AccessibilityNodeInfo root = root();
        if (root == null) return out;
        java.util.LinkedHashSet<String> labels = new java.util.LinkedHashSet<>();
        String focused = null;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty() && labels.size() < max) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isVisibleToUser()) {
                String t = n.getText() == null ? "" : n.getText().toString().trim();
                String d = n.getContentDescription() == null ? "" : n.getContentDescription().toString().trim();
                String l = (t.isEmpty() ? d : t).replace('\n', ' ');
                if (l.length() >= 2 && l.length() <= 60) {
                    labels.add(l);
                    if (n.isFocused() || n.isAccessibilityFocused()) focused = l;
                }
            }
            kids(q, n);
        }
        try {
            out.put("app", root.getPackageName() == null ? "" : root.getPackageName().toString());
            out.put("labels", new org.json.JSONArray(labels));
            if (focused != null) out.put("focused", focused);
        } catch (org.json.JSONException ignored) {
        }
        return out;
    }
}
