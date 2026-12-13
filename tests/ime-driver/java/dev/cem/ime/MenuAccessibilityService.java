// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.cem.ime;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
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

    /** Logs the text/description of every interactive window's nodes. */
    void dumpWindows() {
        List<AccessibilityWindowInfo> windows = getWindows();
        Log.i(TAG, "CEMIME a11y windows count="
                + (windows == null ? -1 : windows.size()));
        if (windows == null) {
            return;
        }
        for (AccessibilityWindowInfo window : windows) {
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null) {
                continue;
            }
            int type = window.getType();
            int count = 0;
            ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
            queue.add(root);
            while (!queue.isEmpty() && count < 400) {
                AccessibilityNodeInfo node = queue.removeFirst();
                count++;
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
                if ((text != null && text.length() > 0)
                        || (desc != null && desc.length() > 0)) {
                    Log.i(TAG, "CEMIME a11y node window=" + type
                            + " class=" + node.getClassName()
                            + " text=" + text
                            + " desc=" + desc);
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

    /** Clicks the first node in any window whose text/desc contains label. */
    boolean click(String label) {
        List<AccessibilityWindowInfo> windows = getWindows();
        if (windows == null) {
            Log.i(TAG, "CEMIME a11y click label=" + label + " ok=false reason=no-windows");
            return false;
        }
        List<String> seen = new ArrayList<>();
        for (AccessibilityWindowInfo window : windows) {
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null) {
                continue;
            }
            ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
            queue.add(root);
            int visited = 0;
            while (!queue.isEmpty() && visited < 600) {
                AccessibilityNodeInfo node = queue.removeFirst();
                visited++;
                CharSequence text = node.getText();
                CharSequence desc = node.getContentDescription();
                String valueText = text == null ? "" : text.toString();
                String valueDesc = desc == null ? "" : desc.toString();
                if (!valueText.isEmpty() || !valueDesc.isEmpty()) {
                    seen.add(valueText + "|" + valueDesc);
                }
                if (valueText.contains(label) || valueDesc.contains(label)) {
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
                + " ok=false reason=not-found seen=" + seen);
        return false;
    }
}
