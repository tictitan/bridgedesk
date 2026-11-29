package com.bridgedesk.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Injects taps, swipes and text so the PC can drive this phone remotely.
 * Android routes all synthetic input through an accessibility service; the OS blocks it on a
 * secure lock screen, so remote touch works once the phone is unlocked (screen viewing works either way).
 */
public class ControlService extends AccessibilityService {
    static ControlService instance;

    @Override public void onServiceConnected() { instance = this; }
    @Override public void onAccessibilityEvent(AccessibilityEvent e) {}
    @Override public void onInterrupt() {}
    @Override public boolean onUnbind(android.content.Intent i) { instance = null; return super.onUnbind(i); }

    public static boolean available() { return instance != null; }

    /** Tap at absolute pixel coordinates. */
    public void tap(float x, float y) {
        Path p = new Path(); p.moveTo(x, y);
        dispatch(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 60)).build());
    }

    public void longPress(float x, float y) {
        Path p = new Path(); p.moveTo(x, y);
        dispatch(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 600)).build());
    }

    public void swipe(float x1, float y1, float x2, float y2, int ms) {
        Path p = new Path(); p.moveTo(x1, y1); p.lineTo(x2, y2);
        dispatch(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, Math.max(60, ms))).build());
    }

    private void dispatch(GestureDescription g) {
        try { dispatchGesture(g, null, null); } catch (Exception ignored) {}
    }

    /** Type text into the currently focused editable field. */
    public boolean typeText(String text) {
        AccessibilityNodeInfo node = findFocusedEditable();
        if (node == null) return false;
        Bundle args = new Bundle();
        CharSequence existing = node.getText();
        String combined = (existing == null ? "" : existing.toString()) + text;
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined);
        boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        node.recycle();
        return ok;
    }

    /** Delete the last character of the focused editable field. */
    public boolean deleteChar() {
        AccessibilityNodeInfo node = findFocusedEditable();
        if (node == null) return false;
        CharSequence existing = node.getText();
        String s = existing == null ? "" : existing.toString();
        if (s.isEmpty()) { node.recycle(); return true; }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s.substring(0, s.length() - 1));
        boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        node.recycle();
        return ok;
    }

    /** Click WhatsApp's Send button (by view id, falling back to its "Send" label). */
    public boolean clickSend(String pkg) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        java.util.List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(pkg + ":id/send");
        if (nodes == null || nodes.isEmpty()) nodes = root.findAccessibilityNodeInfosByText("Send");
        if (nodes == null) return false;
        for (AccessibilityNodeInfo n : nodes) {
            AccessibilityNodeInfo t = n;
            while (t != null && !t.isClickable()) t = t.getParent();
            if (t != null && t.isEnabled() && t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        }
        return false;
    }

    private AccessibilityNodeInfo findFocusedEditable() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f != null && f.isEditable()) return f;
        return null;
    }

    // ================= app control for Aria herself =================
    // Elements from the last read_screen, so the agent can act on them by number.
    private final java.util.List<AccessibilityNodeInfo> lastNodes = new java.util.ArrayList<>();

    /** Root of the app the user is looking at — skipping Aria's own bubble/overlay windows. */
    private AccessibilityNodeInfo appRoot() {
        try {
            for (android.view.accessibility.AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && r.getPackageName() != null && !getPackageName().contentEquals(r.getPackageName())) return r;
            }
        } catch (Exception ignored) {}
        return getRootInActiveWindow();
    }

    /** What's on screen: numbered visible elements with text, role and flags. Password text is hidden. */
    public org.json.JSONObject readScreen() throws Exception {
        org.json.JSONObject out = new org.json.JSONObject();
        org.json.JSONArray els = new org.json.JSONArray();
        lastNodes.clear();
        AccessibilityNodeInfo root = appRoot();
        if (root == null) return out.put("error", "no screen available (is the phone unlocked?)");
        out.put("app", String.valueOf(root.getPackageName()));
        java.util.ArrayDeque<AccessibilityNodeInfo> q = new java.util.ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty() && els.length() < 120) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
            if (!n.isVisibleToUser()) continue;
            CharSequence t = n.getText(), d = n.getContentDescription();
            String label = t != null && t.length() > 0 ? t.toString() : (d != null ? d.toString() : "");
            boolean useful = !label.isEmpty() || n.isClickable() || n.isEditable() || n.isScrollable();
            if (!useful) continue;
            android.graphics.Rect b = new android.graphics.Rect();
            n.getBoundsInScreen(b);
            org.json.JSONObject e = new org.json.JSONObject();
            e.put("id", lastNodes.size());
            if (n.isPassword()) label = "•••• (password field)";
            if (label.length() > 80) label = label.substring(0, 80) + "…";
            if (!label.isEmpty()) e.put("text", label);
            String cls = n.getClassName() == null ? "" : n.getClassName().toString();
            e.put("role", cls.substring(cls.lastIndexOf('.') + 1));
            if (n.isClickable()) e.put("click", true);
            if (n.isEditable()) e.put("edit", true);
            if (n.isScrollable()) e.put("scroll", true);
            if (n.isCheckable()) e.put("checked", n.isChecked());
            e.put("x", b.centerX()).put("y", b.centerY());
            lastNodes.add(n);
            els.put(e);
        }
        return out.put("elements", els);
    }

    /** Tap element #id from the last read_screen (its clickable ancestor, else its center). */
    public boolean clickElement(int id) {
        if (id < 0 || id >= lastNodes.size()) return false;
        AccessibilityNodeInfo n = lastNodes.get(id);
        for (AccessibilityNodeInfo t = n; t != null; t = t.getParent())
            if (t.isClickable() && t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        android.graphics.Rect b = new android.graphics.Rect();
        n.getBoundsInScreen(b);
        tap(b.centerX(), b.centerY());
        return true;
    }

    /** Tap the first visible element whose text/description contains `text`. */
    public boolean clickText(String text) {
        AccessibilityNodeInfo root = appRoot();
        if (root == null || text == null || text.isEmpty()) return false;
        java.util.List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(text);
        if (nodes == null) return false;
        for (AccessibilityNodeInfo n : nodes) {
            if (!n.isVisibleToUser()) continue;
            for (AccessibilityNodeInfo t = n; t != null; t = t.getParent())
                if (t.isClickable() && t.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        }
        return false;
    }

    /** Put text into element #id (or the focused field). Refuses password fields. Returns a status. */
    public String enterText(int id, String text, boolean replace) {
        AccessibilityNodeInfo n = id >= 0 && id < lastNodes.size() ? lastNodes.get(id) : null;
        if (n == null) { AccessibilityNodeInfo r = appRoot(); n = r == null ? null : r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT); }
        if (n == null || !n.isEditable()) return "no editable field (tap the field first, or pass its id)";
        if (n.isPassword()) return "refused: that's a password field — Aria never types passwords";
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        CharSequence cur = n.getText();
        String value = replace || cur == null ? text : cur + text;
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) ? "typed" : "the field didn't accept text";
    }

    /** Scroll the main scrollable area forward (down) or backward (up), falling back to a swipe. */
    public boolean scroll(boolean down) {
        AccessibilityNodeInfo root = appRoot();
        java.util.ArrayDeque<AccessibilityNodeInfo> q = new java.util.ArrayDeque<>();
        if (root != null) q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isScrollable() && n.isVisibleToUser())
                return n.performAction(down ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
            for (int i = 0; i < n.getChildCount(); i++) q.add(n.getChild(i));
        }
        android.util.DisplayMetrics m = getResources().getDisplayMetrics();
        float cx = m.widthPixels / 2f, y1 = m.heightPixels * 0.7f, y2 = m.heightPixels * 0.3f;
        if (down) swipe(cx, y1, cx, y2, 300); else swipe(cx, y2, cx, y1, 300);
        return true;
    }

    /** Map named keys to global navigation actions available to an accessibility service. */
    public boolean globalKey(String key) {
        int action;
        switch (key) {
            case "home": action = GLOBAL_ACTION_HOME; break;
            case "back": action = GLOBAL_ACTION_BACK; break;
            case "recents": action = GLOBAL_ACTION_RECENTS; break;
            case "notifications": action = GLOBAL_ACTION_NOTIFICATIONS; break;
            case "quicksettings": action = GLOBAL_ACTION_QUICK_SETTINGS; break;
            case "power": action = GLOBAL_ACTION_POWER_DIALOG; break;
            case "lock":
                if (android.os.Build.VERSION.SDK_INT >= 28) action = GLOBAL_ACTION_LOCK_SCREEN; else return false;
                break;
            default: return false;
        }
        return performGlobalAction(action);
    }
}
