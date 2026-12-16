// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Android accessibility provider for a remote page.
 *
 * <p>Nodes are not reconstructed from pixels: the runtime serializes its live
 * {@code WebContentsAccessibilityImpl} tree — the same AX tree TalkBack would
 * see inside the extension process — and this provider exposes those nodes to
 * the host accessibility service. Roles, text, actions, focus and bounds come
 * from that tree; the provider only maps runtime viewport coordinates to the
 * host view and forwards actions back to the real provider.
 *
 * <p>Refresh is bounded: only while an accessibility service is connected,
 * at most one snapshot in flight, and only one per {@link #REFRESH_INTERVAL_MS}
 * unless an action or document change asks for an immediate one.
 */
final class RemoteAccessibilityProvider extends AccessibilityNodeProvider {

    private static final String TAG = "CEM";
    private static final int MAX_NODES = 300;
    private static final long REFRESH_INTERVAL_MS = 1_000;
    private static final long DISABLED_RECHECK_MS = 4_000;

    private static final int FLAG_CLICKABLE = 1;
    private static final int FLAG_LONG_CLICKABLE = 1 << 1;
    private static final int FLAG_FOCUSABLE = 1 << 2;
    private static final int FLAG_FOCUSED = 1 << 3;
    private static final int FLAG_EDITABLE = 1 << 4;
    private static final int FLAG_ENABLED = 1 << 5;
    private static final int FLAG_CHECKABLE = 1 << 6;
    private static final int FLAG_CHECKED = 1 << 7;
    private static final int FLAG_SELECTED = 1 << 8;
    private static final int FLAG_SCROLLABLE = 1 << 9;
    private static final int FLAG_PASSWORD = 1 << 10;
    private static final int FLAG_VISIBLE = 1 << 11;
    private static final int FLAG_ACCESSIBILITY_FOCUSED = 1 << 12;

    private static final class Node {
        int id;
        int parent = View.NO_ID;
        int[] children = new int[0];
        String className = "";
        String text = "";
        String description = "";
        int[] bounds = new int[] {0, 0, 0, 0};
        int[] actions = new int[0];
        int flags;
    }

    private final RemotePageBridge mBridge;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    // Accessibility interaction runs on the system's interaction thread; the
    // snapshot is swapped atomically and never mutated after publication.
    private volatile Map<Integer, Node> mNodes = new HashMap<>();
    private volatile List<Integer> mRoots = new ArrayList<>();
    private volatile int mViewportWidth;
    private volatile int mViewportHeight;
    private volatile long mGeneration = -1;
    private long mContentHash;
    private boolean mCreated;
    private boolean mDisposed;
    private boolean mRefreshInFlight;

    private final Runnable mRefreshTask = new Runnable() {
        @Override
        public void run() {
            refresh();
        }
    };

    RemoteAccessibilityProvider(@NonNull RemotePageBridge bridge) {
        mBridge = bridge;
    }

    /** Returns this provider; the first call starts the bounded refresh loop. */
    @NonNull
    AccessibilityNodeProvider provider() {
        if (!mCreated) {
            mCreated = true;
            scheduleRefresh(0);
        }
        return this;
    }

    void invalidate() {
        mNodes = new HashMap<>();
        mRoots = new ArrayList<>();
        mGeneration = -1;
        if (mCreated) {
            scheduleRefresh(0);
        }
    }

    void dispose() {
        mDisposed = true;
        mMainHandler.removeCallbacksAndMessages(null);
        mNodes = new HashMap<>();
        mRoots = new ArrayList<>();
    }

    // ------------------------------------------------------------------
    // AccessibilityNodeProvider
    // ------------------------------------------------------------------

    @Override
    public @Nullable AccessibilityNodeInfo createAccessibilityNodeInfo(int virtualViewId) {
        if (mDisposed) {
            return null;
        }
        if (virtualViewId == View.NO_ID) {
            AccessibilityNodeInfo host = AccessibilityNodeInfo.obtain(mBridge.hostView());
            host.setPackageName(mBridge.hostView().getContext().getPackageName());
            host.setClassName(View.class.getName());
            host.setVisibleToUser(true);
            int width = mBridge.hostView().getWidth();
            int height = mBridge.hostView().getHeight();
            host.setBoundsInScreen(screenBounds(0, 0, width, height));
            host.setEnabled(true);
            host.setFocusable(true);
            host.setFocused(mBridge.hostView().isFocused());
            for (Integer root : mRoots) {
                host.addChild(mBridge.hostView(), root);
            }
            if (mNodes.isEmpty()) {
                scheduleRefresh(0);
            }
            return host;
        }
        Node node = mNodes.get(virtualViewId);
        if (node == null) {
            return null;
        }
        AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain();
        info.setSource(mBridge.hostView(), node.id);
        info.setPackageName(mBridge.hostView().getContext().getPackageName());
        if (node.parent != View.NO_ID && mNodes.containsKey(node.parent)) {
            info.setParent(mBridge.hostView(), node.parent);
        } else {
            info.setParent(mBridge.hostView());
        }
        if (!TextUtils.isEmpty(node.className)) {
            info.setClassName(node.className);
        }
        if (!TextUtils.isEmpty(node.text)) {
            info.setText(node.text);
        }
        if (!TextUtils.isEmpty(node.description)) {
            info.setContentDescription(node.description);
        }
        for (int child : node.children) {
            if (mNodes.containsKey(child)) {
                info.addChild(mBridge.hostView(), child);
            }
        }
        info.setBoundsInScreen(screenBounds(node.bounds[0], node.bounds[1],
                node.bounds[2], node.bounds[3]));
        for (int action : node.actions) {
            // addAction(int) takes a legacy bit mask. Chromium also exposes
            // framework resource IDs (e.g. ACTION_SHOW_ON_SCREEN).
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(action, null));
        }
        info.setClickable((node.flags & FLAG_CLICKABLE) != 0);
        info.setLongClickable((node.flags & FLAG_LONG_CLICKABLE) != 0);
        info.setFocusable((node.flags & FLAG_FOCUSABLE) != 0);
        info.setFocused((node.flags & FLAG_FOCUSED) != 0);
        info.setEditable((node.flags & FLAG_EDITABLE) != 0);
        info.setEnabled((node.flags & FLAG_ENABLED) != 0);
        info.setCheckable((node.flags & FLAG_CHECKABLE) != 0);
        info.setChecked((node.flags & FLAG_CHECKED) != 0);
        info.setSelected((node.flags & FLAG_SELECTED) != 0);
        info.setScrollable((node.flags & FLAG_SCROLLABLE) != 0);
        info.setPassword((node.flags & FLAG_PASSWORD) != 0);
        info.setVisibleToUser((node.flags & FLAG_VISIBLE) != 0);
        info.setAccessibilityFocused((node.flags & FLAG_ACCESSIBILITY_FOCUSED) != 0);
        return info;
    }

    @Override
    public boolean performAction(int virtualViewId, int action, @Nullable Bundle arguments) {
        if (mDisposed) {
            return false;
        }
        if (virtualViewId == View.NO_ID) {
            // Host-level focus traversal is handled by the platform; page
            // actions always name a real AX node.
            return false;
        }
        Node node = mNodes.get(virtualViewId);
        if (node == null) {
            return false;
        }
        if (action == AccessibilityNodeInfo.ACTION_CLICK) {
            Log.i(TAG, "CEM remote page AX click: page=" + mBridge.pageId()
                    + " node=" + virtualViewId);
        }
        if (action == AccessibilityNodeInfo.ACTION_CLICK
                || action == AccessibilityNodeInfo.ACTION_FOCUS
                || action == AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS
                || action == AccessibilityNodeInfo.ACTION_SET_TEXT
                || action == AccessibilityNodeInfo.ACTION_SET_SELECTION) {
            // TalkBack can focus an editor without any touch; the host view
            // must own input focus for the framework to bind the IME to the
            // InputConnection this provider's page exposes.
            mBridge.hostView().requestFocus();
        }
        if (action == AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) {
            mBridge.sendAccessibilityNodeEvent(
                    android.view.accessibility.AccessibilityEvent
                            .TYPE_VIEW_ACCESSIBILITY_FOCUSED,
                    virtualViewId, node.className);
        } else if (action == AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS) {
            mBridge.sendAccessibilityNodeEvent(
                    android.view.accessibility.AccessibilityEvent
                            .TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED,
                    virtualViewId, node.className);
        } else if (action == AccessibilityNodeInfo.ACTION_FOCUS) {
            mBridge.sendAccessibilityNodeEvent(
                    android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED,
                    virtualViewId, node.className);
        }
        Map<String, Object> args = new HashMap<>();
        if (action == AccessibilityNodeInfo.ACTION_SET_TEXT && arguments != null) {
            CharSequence text = arguments.getCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE);
            args.put("text", text == null ? "" : text.toString());
        } else if (action == AccessibilityNodeInfo.ACTION_SET_SELECTION && arguments != null) {
            args.put("start", arguments.getInt(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0));
            args.put("end", arguments.getInt(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 0));
        } else if (arguments != null) {
            // Absolute scroll actions (ACTION_SCROLL_UP/DOWN/LEFT/RIGHT) carry
            // an amount; the runtime turns it into the real provider's
            // ACTION_ARGUMENT_SCROLL_AMOUNT_FLOAT. Forward/backward actions
            // scroll one page and need no argument.
            float amount = arguments.getFloat(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SCROLL_AMOUNT_FLOAT, 0f);
            if (amount != 0f) {
                args.put("scroll_amount", amount);
            }
        }
        mBridge.channel().accessibilityAction(virtualViewId, action, args,
                mBridge.documentGeneration(),
                new RemotePageChannel.RemotePageCallback() {
                    @Override
                    public void onResult(@Nullable Map<String, Object> result,
                                         @Nullable String error) {
                        if (mDisposed) {
                            return;
                        }
                        if (error != null) {
                            Log.w(TAG, "CEM accessibility action failed: " + error);
                        }
                        // The AX tree changes after clicks/scrolls/text edits;
                        // read it again shortly instead of waiting a full tick.
                        scheduleRefresh(120);
                    }
                });
        return true;
    }

    @Override
    public @Nullable List<AccessibilityNodeInfo> findAccessibilityNodeInfosByText(
            String searched, int virtualViewId) {
        if (mDisposed || TextUtils.isEmpty(searched)) {
            return null;
        }
        String needle = searched.toLowerCase();
        List<AccessibilityNodeInfo> matches = new ArrayList<>();
        for (Node node : mNodes.values()) {
            if (node.text.toLowerCase().contains(needle)
                    || node.description.toLowerCase().contains(needle)) {
                AccessibilityNodeInfo info = createAccessibilityNodeInfo(node.id);
                if (info != null) {
                    matches.add(info);
                }
            }
        }
        return matches;
    }

    @Override
    public @Nullable AccessibilityNodeInfo findFocus(int focus) {
        int wanted = focus == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY
                ? FLAG_ACCESSIBILITY_FOCUSED : FLAG_FOCUSED;
        for (Node node : mNodes.values()) {
            if ((node.flags & wanted) != 0) {
                return createAccessibilityNodeInfo(node.id);
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Refresh
    // ------------------------------------------------------------------

    private void scheduleRefresh(long delayMs) {
        if (mDisposed || !mCreated) {
            return;
        }
        mMainHandler.removeCallbacks(mRefreshTask);
        mMainHandler.postDelayed(mRefreshTask, Math.max(0, delayMs));
    }

    private void refresh() {
        if (mDisposed || !mCreated || mRefreshInFlight) {
            return;
        }
        if (!accessibilityEnabled()) {
            scheduleRefresh(DISABLED_RECHECK_MS);
            return;
        }
        mRefreshInFlight = true;
        final long generation = mBridge.documentGeneration();
        mBridge.channel().accessibilitySnapshot(MAX_NODES,
                new RemotePageChannel.RemotePageCallback() {
                    @Override
                    public void onResult(@Nullable Map<String, Object> result,
                                         @Nullable String error) {
                        mRefreshInFlight = false;
                        if (mDisposed) {
                            return;
                        }
                        if (error != null || result == null) {
                            Log.w(TAG, "CEM accessibility snapshot failed: " + error);
                            scheduleRefresh(REFRESH_INTERVAL_MS);
                            return;
                        }
                        long responseGeneration =
                                RemotePageBridge.generationOf(result, generation);
                        if (responseGeneration < mBridge.documentGeneration()) {
                            // The snapshot belongs to a document that is gone.
                            scheduleRefresh(0);
                            return;
                        }
                        // A higher generation means the host has not processed
                        // the commit yet; the snapshot is the live document's
                        // full tree, so adopt the generation and apply it.
                        mBridge.adoptDocumentGeneration(responseGeneration);
                        applySnapshot(result);
                        scheduleRefresh(REFRESH_INTERVAL_MS);
                    }
                });
    }

    private void applySnapshot(@NonNull Map<String, Object> snapshot) {
        Object enabled = snapshot.get("enabled");
        if (!Boolean.TRUE.equals(enabled)) {
            if (!mNodes.isEmpty()) {
                // Swap in new collections instead of clearing the published
                // ones in place: the accessibility interaction thread reads
                // these maps concurrently.
                mNodes = new HashMap<>();
                mRoots = new ArrayList<>();
                mBridge.sendAccessibilityContentChanged();
            }
            return;
        }
        Object viewport = snapshot.get("viewport");
        int vw = 0;
        int vh = 0;
        if (viewport instanceof List && ((List<?>) viewport).size() == 2) {
            vw = intValue(((List<?>) viewport).get(0), 0);
            vh = intValue(((List<?>) viewport).get(1), 0);
        }
        Object rawNodes = snapshot.get("nodes");
        if (!(rawNodes instanceof List)) {
            return;
        }
        Map<Integer, Node> next = new HashMap<>();
        List<Integer> roots = new ArrayList<>();
        long hash = 17;
        for (Object raw : (List<?>) rawNodes) {
            if (!(raw instanceof Map)) {
                continue;
            }
            Map<?, ?> map = (Map<?, ?>) raw;
            Node node = new Node();
            node.id = intValue(map.get("id"), View.NO_ID);
            if (node.id == View.NO_ID) {
                // The synthetic host node; its children are the roots.
                Object children = map.get("children");
                if (children instanceof List) {
                    for (Object child : (List<?>) children) {
                        roots.add(intValue(child, View.NO_ID));
                    }
                }
                continue;
            }
            node.parent = intValue(map.get("parent"), View.NO_ID);
            node.children = intArray(map.get("children"));
            node.className = stringValue(map.get("class"), "");
            node.text = stringValue(map.get("text"), "");
            node.description = stringValue(map.get("desc"), "");
            node.bounds = intArray(map.get("bounds"));
            if (node.bounds.length != 4) {
                node.bounds = new int[] {0, 0, 0, 0};
            }
            node.actions = intArray(map.get("actions"));
            node.flags = intValue(map.get("flags"), 0);
            next.put(node.id, node);
            // The event that wakes accessibility services must cover every
            // value the provider serves, not only the node set: an IME edit or
            // a dynamic DOM update keeps the ids and changes text/flags.
            hash = hash * 31 + node.id;
            hash = hash * 31 + node.text.hashCode();
            hash = hash * 31 + node.description.hashCode();
            hash = hash * 31 + node.className.hashCode();
            hash = hash * 31 + node.flags;
            for (int bound : node.bounds) {
                hash = hash * 31 + bound;
            }
            for (int action : node.actions) {
                hash = hash * 31 + action;
            }
        }
        if (!next.isEmpty() && roots.isEmpty()) {
            // Fallback to nodes whose parent is not part of the snapshot.
            for (Node node : next.values()) {
                if (!next.containsKey(node.parent)) {
                    roots.add(node.id);
                }
            }
        }
        Map<Integer, Node> previous = mNodes;
        boolean changed = hash != mContentHash
                || !next.keySet().equals(previous.keySet());
        mNodes = next;
        mRoots = roots;
        mViewportWidth = vw;
        mViewportHeight = vh;
        mGeneration = mBridge.documentGeneration();
        if (changed) {
            mContentHash = hash;
            int clicks = 0;
            for (Node node : next.values()) {
                for (int action : node.actions) {
                    if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                        clicks++;
                        break;
                    }
                }
            }
            Log.i(TAG, "CEM remote page AX snapshot: page=" + mBridge.pageId()
                    + " nodes=" + next.size() + " roots=" + roots.size() + " clicks=" + clicks);
            mBridge.sendAccessibilityContentChanged();
        }
    }

    private boolean accessibilityEnabled() {
        Context context = mBridge.hostView().getContext();
        AccessibilityManager manager = (AccessibilityManager) context
                .getSystemService(Context.ACCESSIBILITY_SERVICE);
        if (manager == null || !manager.isEnabled()) {
            return false;
        }
        try {
            List<AccessibilityServiceInfo> services = manager
                    .getEnabledAccessibilityServiceList(
                            AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            return (services != null && !services.isEmpty())
                    || manager.isTouchExplorationEnabled();
        } catch (Throwable t) {
            return manager.isTouchExplorationEnabled();
        }
    }

    @NonNull
    private Rect screenBounds(int left, int top, int right, int bottom) {
        int hostWidth = mBridge.hostView().getWidth();
        int hostHeight = mBridge.hostView().getHeight();
        float scaleX = mViewportWidth > 0 ? hostWidth / (float) mViewportWidth : 1f;
        float scaleY = mViewportHeight > 0 ? hostHeight / (float) mViewportHeight : 1f;
        int[] location = new int[2];
        mBridge.hostView().getLocationOnScreen(location);
        return new Rect(
                location[0] + Math.round(left * scaleX),
                location[1] + Math.round(top * scaleY),
                location[0] + Math.round(right * scaleX),
                location[1] + Math.round(bottom * scaleY));
    }

    // ------------------------------------------------------------------

    private static int intValue(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static String stringValue(Object value, @NonNull String fallback) {
        return value instanceof String ? (String) value : fallback;
    }

    private static int[] intArray(Object value) {
        if (!(value instanceof List)) {
            return new int[0];
        }
        List<?> list = (List<?>) value;
        int[] result = new int[list.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = intValue(list.get(i), 0);
        }
        return result;
    }
}
