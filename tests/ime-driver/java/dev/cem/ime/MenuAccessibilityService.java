// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.cem.ime;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.util.Log;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Test-only accessibility service used by the Phase 8.2 acceptance run.
 *
 * <p>It does not simulate page semantics: its only job is to enumerate the
 * platform's interactive windows (the floating ActionMode panel is a separate
 * non-focusable window that {@code uiautomator dump} does not include) and to
 * activate a menu label through {@link AccessibilityNodeInfo#performAction},
 * exactly as TalkBack activates a node. Page content still comes from the
 * host's provider and is verified separately.
 */
public final class MenuAccessibilityService extends AccessibilityService {

    private static final String TAG = "CEMIME";

    private static volatile MenuAccessibilityService sInstance;

    static MenuAccessibilityService instance() {
        return sInstance;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        Log.i(TAG, "CEMIME a11y service connected");
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        Log.i(TAG, "CEMIME a11y service unbound");
        if (sInstance == this) {
            sInstance = null;
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // The driver queries on demand; events are not needed.
    }

    @Override
    public void onInterrupt() {
    }

    // A uiautomator dump temporarily suppresses the other accessibility
    // services, including TalkBack. Read Chrome's own platform nodes through
    // the already-bound service instead. No accessibility text in logcat.
    String chromeNodes() {
        StringBuilder xml = new StringBuilder("<hierarchy>");
        for (AccessibilityWindowInfo window : getWindows()) {
            if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null || !"com.android.chrome".contentEquals(
                    String.valueOf(root.getPackageName()))) continue;
            ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
            queue.add(root);
            int remaining = 500;
            while (!queue.isEmpty() && remaining-- > 0) {
                AccessibilityNodeInfo node = queue.removeFirst();
                if (node.isPassword() || !node.isVisibleToUser()
                        || "com.android.chrome:id/url_bar".equals(node.getViewIdResourceName())) continue;
                Rect bounds = new Rect();
                node.getBoundsInScreen(bounds);
                xml.append("<node class=\"").append(node.getClassName())
                        .append("\" checkable=\"").append(node.isCheckable())
                        .append("\" checked=\"").append(node.isChecked())
                        .append("\" resource-id=\"").append(escaped(node.getViewIdResourceName()))
                        .append("\" bounds=\"").append(bounds.toShortString())
                        .append("\" text=\"").append(escaped(node.getText()))
                        .append("\" content-desc=\"").append(escaped(node.getContentDescription()))
                        .append("\"/>");
                for (int i = 0; i < node.getChildCount(); i++) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) queue.add(child);
                }
            }
        }
        return xml.append("</hierarchy>").toString();
    }

    private static String escaped(CharSequence value) {
        return value == null ? "" : TextUtils.htmlEncode(value.toString());
    }

    /** Activate a unique visible Chrome control previously resolved from its AX tree. */
    boolean activate(String bounds, String className) {
        AccessibilityNodeInfo target = null;
        Rect rect = new Rect();
        for (AccessibilityWindowInfo window : getWindows()) {
            if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null || !"com.android.chrome".contentEquals(
                    String.valueOf(root.getPackageName()))) continue;
            ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
            queue.add(root);
            int remaining = 500;
            while (!queue.isEmpty()) {
                if (--remaining < 0) return false;
                AccessibilityNodeInfo node = queue.removeFirst();
                if (node.isPassword() || !node.isVisibleToUser()
                        || "com.android.chrome:id/url_bar".equals(node.getViewIdResourceName())) continue;
                node.getBoundsInScreen(rect);
                if (rect.toShortString().equals(bounds)
                        && String.valueOf(node.getClassName()).equals(className)) {
                    if (target != null) return false;
                    target = node;
                }
                for (int i = 0; i < node.getChildCount(); i++) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) queue.add(child);
                }
            }
        }
        if (target == null) return false;
        target.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS);
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private static boolean menuLabel(CharSequence value) {
        if (value == null) return false;
        switch (value.toString()) {
            case "全选": case "剪切": case "复制": case "粘贴":
            case "Select all": case "Cut": case "Copy": case "Paste":
            case "更多选项": case "More options": case "More":
                return true;
            default:
                return false;
        }
    }

    /** Only report known edit controls and bounds in Chrome's windows. */
    void dumpWindows() {
        List<AccessibilityWindowInfo> windows = getWindows();
        Log.i(TAG, "CEMIME a11y windows count="
                + (windows == null ? -1 : windows.size()));
        if (windows == null) {
            return;
        }
        for (AccessibilityWindowInfo window : windows) {
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null || !"com.android.chrome".contentEquals(
                    String.valueOf(root.getPackageName()))) {
                continue;
            }
            int type = window.getType();
            int count = 0;
            ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
            queue.add(root);
            while (!queue.isEmpty() && count < 400) {
                AccessibilityNodeInfo node = queue.removeFirst();
                count++;
                if (node.isPassword() || !node.isVisibleToUser()
                        || "com.android.chrome:id/url_bar".equals(node.getViewIdResourceName())) continue;
                CharSequence text = node.getText();
                CharSequence desc = node.getContentDescription();
                CharSequence className = node.getClassName();
                if (className != null
                        && className.toString().contains("EditText")) {
                    // The popup is its own window; uiautomator's active-window
                    // dump may omit it, so the acceptance run uses this
                    // cross-window enumeration to find the real page editor.
                    Rect bounds = new Rect();
                    node.getBoundsInScreen(bounds);
                    Log.i(TAG, "CEMIME a11y editable window=" + type
                            + " layer=" + window.getLayer()
                            + " class=" + className
                            + " bounds=[" + bounds.left + "," + bounds.top
                            + "," + bounds.right + "," + bounds.bottom + "]");
                }
                if (menuLabel(text) || menuLabel(desc)) {
                    Log.i(TAG, "CEMIME a11y node window=" + type
                            + " class=" + node.getClassName()
                            + " label=" + (menuLabel(text) ? text : desc));
                }
                for (int i = 0; i < node.getChildCount(); i++) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) {
                        queue.add(child);
                    }
                }
            }
        }
    }

    /** Clicks an exact editing command in Chrome's floating menu. */
    boolean click(String label) {
        List<AccessibilityWindowInfo> windows = getWindows();
        if (windows == null) {
            Log.i(TAG, "CEMIME a11y click label=" + label + " ok=false reason=no-windows");
            return false;
        }
        if (!menuLabel(label)) return false;
        for (AccessibilityWindowInfo window : windows) {
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null || !"com.android.chrome".contentEquals(
                    String.valueOf(root.getPackageName()))) {
                continue;
            }
            ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
            queue.add(root);
            int visited = 0;
            while (!queue.isEmpty() && visited < 600) {
                AccessibilityNodeInfo node = queue.removeFirst();
                visited++;
                if (node.isPassword() || !node.isVisibleToUser()) continue;
                CharSequence text = node.getText();
                CharSequence desc = node.getContentDescription();
                String valueText = text == null ? "" : text.toString();
                String valueDesc = desc == null ? "" : desc.toString();
                if (node.isClickable() && (valueText.equals(label) || valueDesc.equals(label))) {
                    boolean ok = node.performAction(
                            AccessibilityNodeInfo.ACTION_CLICK);
                    Log.i(TAG, "CEMIME a11y click label=" + label
                            + " ok=" + ok + " window=" + window.getType()
                            + " class=" + node.getClassName());
                    return ok;
                }
                for (int i = 0; i < node.getChildCount(); i++) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) {
                        queue.add(child);
                    }
                }
            }
        }
        Log.i(TAG, "CEMIME a11y click label=" + label
                + " ok=false reason=not-found");
        return false;
    }
}
