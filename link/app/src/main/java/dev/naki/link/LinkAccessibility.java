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

    /** Package of the window in front, or "". */
    String frontPackage() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        return root == null || root.getPackageName() == null ? "" : root.getPackageName().toString();
    }

    /** The first editable field in the window in front (a search box), or null. */
    AccessibilityNodeInfo findEditable() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f != null && f.isEditable()) return f;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isEditable() || (n.getClassName() != null && n.getClassName().toString().endsWith("EditText"))) return n;
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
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
        AccessibilityNodeInfo root = getRootInActiveWindow();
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
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
        }
        return null;
    }

    /** A visible node whose text or description starts with one of the prefixes (a "Смотреть …" button), or null. */
    AccessibilityNodeInfo findStarting(String... prefixes) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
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
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
        }
        return null;
    }

    /**
     * The first result card under an on-screen keyboard: the top-left large focusable item below the lowest
     * of the given keyboard labels. Null if there is none.
     */
    AccessibilityNodeInfo firstCardBelow(String... keyboardLabels) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        android.graphics.Rect r = new android.graphics.Rect();
        int floor = -1;
        for (String l : keyboardLabels) {
            AccessibilityNodeInfo k = findLabel(l);
            if (k != null) { k.getBoundsInScreen(r); floor = Math.max(floor, r.bottom); }
        }
        if (floor < 0) return null;
        AccessibilityNodeInfo best = null;
        int bestTop = Integer.MAX_VALUE, bestLeft = Integer.MAX_VALUE;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isVisibleToUser() && (n.isClickable() || n.isFocusable())) {
                n.getBoundsInScreen(r);
                if (r.top > floor && r.width() > 150 && r.height() > 100
                        && (r.top < bestTop - 20 || (Math.abs(r.top - bestTop) <= 20 && r.left < bestLeft))) {
                    best = n; bestTop = r.top; bestLeft = r.left;
                }
            }
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
        }
        return best;
    }

    /** True if any visible text or description in the window in front contains one of the parts (case-insensitive). */
    boolean screenHas(String... parts) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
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
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
        }
        return false;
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
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f == null) f = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
        return f != null && click(f);
    }

    /** Types text on an app's own on-screen keyboard, key by key (for search boxes that are not editable). */
    boolean typeOnKeyboard(String text) {
        for (char ch : text.toUpperCase(Locale.ROOT).toCharArray()) {
            String key = ch == ' ' ? null : String.valueOf(ch);
            AccessibilityNodeInfo n = key == null ? findLabel("Пробел", "space", " ") : findLabel(key);
            if (n == null && key == null) continue;
            if (n == null || !click(n)) return false;
            try { Thread.sleep(90); } catch (InterruptedException e) { return false; }
        }
        return true;
    }
}
