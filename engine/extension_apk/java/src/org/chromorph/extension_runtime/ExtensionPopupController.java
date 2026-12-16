// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.chromorph.extension_runtime;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.widget.FrameLayout;

import org.cem.loader.ipc.Json;
import org.chromium.base.version_info.VersionInfo;
import org.chromium.content_public.browser.WebContents;
import org.chromium.ui.base.EventForwarder;
import org.chromium.ui.base.ViewAndroidDelegate;
import org.chromium.ui.base.WindowAndroid;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Runtime half of a grafted extension action popup.
 *
 * <p>Each popup is a real {@link WebContents} in this process, navigated by
 * native {@code ChromorphPopup} to the manifest action's popup URL. The page
 * is presented through the upstream {@link ViewAndroidDelegate} and a
 * WindowAndroid-backed compositor, not through Chrome's Android ContentView:
 * the popup never occupies a window in this process, so its pixels come from
 * the compositor surface and its input is injected via the real
 * {@code EventForwarder}. {@code setDelegates(null)} installs upstream's
 * EmptyInternalAccessDelegate, which is exactly right for a detached host.
 * Official Chrome owns only the Android window: it supplies the output
 * Surface and forwards touch/key events over the authenticated Binder session.
 * The page itself never leaves this runtime's real extension renderer.
 *
 * <p>Every method that touches a native object runs on the process UI thread.
 * Binder callbacks arrive on engine dispatcher threads and are posted here.
 */
final class ExtensionPopupController {

    private static final String TAG = "ChromorphExtRuntime";

    /** Input event kinds carried by the loader's popup transaction. */
    static final int INPUT_TOUCH = 1;
    static final int INPUT_KEY = 2;
    static final int INPUT_GENERIC_MOTION = 3;

    private final Context mContext;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Map<String, Popup> mPopups = new HashMap<>();

    private static final class Popup {
        final String id;
        final WindowAndroid windowAndroid;
        final FrameLayout containerView;
        WebContents webContents;
        RemotePagePeer.Session peer;
        int viewportWidth;
        int viewportHeight;

        Popup(String id, WindowAndroid windowAndroid, FrameLayout containerView) {
            this.id = id;
            this.windowAndroid = windowAndroid;
            this.containerView = containerView;
        }
    }

    /**
     * The ViewAndroidDelegate container. It anchors renderer-side views and is
     * never attached to a window in this process.
     *
     * <p>{@code GestureListenerManagerImpl#offerLongPressToEmbedder} calls
     * {@link android.view.View#performLongClick()} on this container when the
     * renderer reports a long press. The default implementation forwards to
     * {@code getParent().showContextMenuForChild(this)}; with no window there
     * is no parent and that path crashes the runtime process. This host shows
     * no embedder context menu, so report the press as unconsumed — the same
     * answer Chrome's container gives when no menu target is hit — and let the
     * renderer's own long-press handling (text selection) proceed.
     */
    private static final class DetachedContainerView extends FrameLayout {
        DetachedContainerView(Context context) {
            super(context);
        }

        @Override
        public boolean showContextMenu() {
            return false;
        }

        @Override
        public boolean showContextMenu(float x, float y) {
            return false;
        }
    }

    ExtensionPopupController(Context context) {
        mContext = context.getApplicationContext();
    }

    /**
     * Handles an {@code engine.extension.popup} request. Runs on the UI thread;
     * returns the native JSON answer for the caller to relay.
     */
    String handle(String requestJson) {
        Map<String, Object> request;
        try {
            request = Json.parseObject(requestJson);
        } catch (Throwable t) {
            return error("popup request is not valid JSON: " + t.getMessage());
        }
        Object rawOp = request.get("op");
        String op = rawOp instanceof String ? (String) rawOp : "";
        if ("open".equals(op)) {
            return open(request);
        }
        if ("state".equals(op)) {
            String popupId = stringField(request, "popup_id");
            if (popupId.isEmpty()) {
                return error("popup state needs popup_id");
            }
            return ExtensionRuntimeServiceJni.get().nativePopupState(popupId);
        }
        if ("close".equals(op)) {
            String popupId = stringField(request, "popup_id");
            if (popupId.isEmpty()) {
                return error("popup close needs popup_id");
            }
            destroy(popupId);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", Boolean.TRUE);
            result.put("popup_id", popupId);
            return Json.write(result);
        }
        if (isRemotePageOp(op)) {
            return handleRemotePage(op, request);
        }
        return error("unknown popup op: " + op);
    }

    /**
     * True for the interaction operations shared by popups and the
     * chrome://extensions page. They run against the real ImeAdapter,
     * WebContents editing commands and accessibility tree of the page, never
     * against a simulated text field or a copied DOM.
     */
    private static boolean isRemotePageOp(String op) {
        switch (op) {
            case "ime_editor":
            case "ime_command":
            case "editing_command":
            case "selection_state":
            case "a11y_snapshot":
            case "a11y_action":
                return true;
            default:
                return false;
        }
    }

    private String handleRemotePage(String op, Map<String, Object> request) {
        String popupId = stringField(request, "popup_id");
        if (popupId.isEmpty()) {
            return error(op + " needs popup_id");
        }
        Popup popup = mPopups.get(popupId);
        if (popup == null) {
            return error(op + " names no live page: " + popupId);
        }
        if (popup.webContents == null || popup.webContents.isDestroyed()) {
            return error(op + " page is gone: " + popupId);
        }
        RemotePagePeer.Session session = popup.peer;
        if (session == null) {
            return error(op + " page has no interaction session: " + popupId);
        }
        switch (op) {
            case "ime_editor":
                return RemotePagePeer.editorJson(session);
            case "ime_command":
                return RemotePagePeer.imeCommand(session, request);
            case "editing_command":
                return RemotePagePeer.editingCommand(session, request);
            case "selection_state":
                return RemotePagePeer.selectionState(session);
            case "a11y_snapshot":
                return RemotePagePeer.accessibilitySnapshot(
                        session, intField(request, "max_nodes", 0));
            case "a11y_action":
                return RemotePagePeer.accessibilityAction(session, request);
            default:
                return error("unknown page interaction op: " + op);
        }
    }

    /**
     * Handles an {@code engine.extensions.page} request. Runs on the UI
     * thread; the chrome://extensions management page shares this popup host
     * (same WebContents+Compositor delegates, same Surface/input transfer),
     * and only the create path differs: no extension id and no auto-resize.
     * {@code state}/{@code close} address the page by popup id and reuse the
     * popup handlers unchanged.
     */
    String handlePage(String requestJson) {
        Map<String, Object> request;
        try {
            request = Json.parseObject(requestJson);
        } catch (Throwable t) {
            return error("page request is not valid JSON: " + t.getMessage());
        }
        Object rawOp = request.get("op");
        String op = rawOp instanceof String ? (String) rawOp : "";
        if ("open".equals(op)) {
            Object rawUrl = request.get("url");
            String url = rawUrl instanceof String ? (String) rawUrl
                    : "chrome://extensions/";
            return openPage(url, stringField(request, "document_ticket"));
        }
        if ("reload".equals(op)) {
            String popupId = stringField(request, "popup_id");
            if (popupId.isEmpty()) {
                return error("page reload needs popup_id");
            }
            if (!ExtensionRuntimeServiceJni.get().nativePopupReload(popupId)) {
                return error("page reload failed for " + popupId);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", Boolean.TRUE);
            result.put("popup_id", popupId);
            return Json.write(result);
        }
        if ("navigate".equals(op)) {
            String popupId = stringField(request, "popup_id");
            String url = stringField(request, "url");
            Object rawEntryId = request.get("entry_id");
            long entryId = rawEntryId instanceof Number
                    ? ((Number) rawEntryId).longValue() : -1L;
            if (popupId.isEmpty()) {
                return error("page navigate needs popup_id");
            }
            if (!url.startsWith("chrome://extensions")) {
                return error("page navigate needs a chrome://extensions URL");
            }
            // entryId is the runtime NavigationEntry identity the host
            // mapped; a negative value means "load this URL as a new
            // document". A stale id fails in native instead of guessing.
            if (!ExtensionRuntimeServiceJni.get()
                    .nativePopupNavigatePage(popupId, url, entryId)) {
                return error("page navigate failed for " + popupId
                        + " entry=" + entryId);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", Boolean.TRUE);
            result.put("popup_id", popupId);
            result.put("url", url);
            result.put("entry_id", entryId);
            return Json.write(result);
        }
        return handle(requestJson);
    }

    private String openPage(String url, String ticket) {
        String pageId = UUID.randomUUID().toString();
        WindowAndroid windowAndroid = null;
        try {
            windowAndroid = new WindowAndroid(mContext, /* occlusionTrackingAllowed= */ false);
            String created = ExtensionRuntimeServiceJni.get()
                    .nativePopupCreatePage(pageId, windowAndroid, url, ticket);
            Map<String, Object> answer;
            try {
                answer = Json.parseObject(created);
            } catch (Throwable t) {
                throw new IllegalStateException(
                        "native page create returned unparseable JSON", t);
            }
            if (!Boolean.TRUE.equals(answer.get("ok"))) {
                return created;
            }
            WebContents webContents = ExtensionRuntimeServiceJni.get()
                    .nativePopupWebContents(pageId);
            if (webContents == null) {
                throw new IllegalStateException("native page has no WebContents");
            }
            FrameLayout containerView = new DetachedContainerView(mContext);
            webContents.setDelegates(
                    VersionInfo.getProductVersion(),
                    ViewAndroidDelegate.createBasicDelegate(containerView),
                    /* accessDelegate= */ null,
                    windowAndroid,
                    WebContents.createDefaultInternalsHolder());
            Popup page = new Popup(pageId, windowAndroid, containerView);
            page.webContents = webContents;
            page.peer = RemotePagePeer.install(pageId, webContents);
            mPopups.put(pageId, page);
            if (!ExtensionRuntimeServiceJni.get().nativePopupLoad(pageId)) {
                throw new IllegalStateException("native page did not start loading");
            }
            return created;
        } catch (Throwable t) {
            Log.e(TAG, "extensions page open failed", t);
            ExtensionRuntimeServiceJni.get().nativePopupDestroy(pageId);
            if (windowAndroid != null) {
                windowAndroid.destroy();
            }
            return error("extensions page open failed: " + t);
        }
    }

    private String open(Map<String, Object> request) {
        String extensionId = stringField(request, "id");
        if (extensionId.isEmpty()) {
            return error("popup open needs an extension id");
        }
        String popupId = UUID.randomUUID().toString();
        WindowAndroid windowAndroid = null;
        try {
            // Same construction path as the upstream popup's window; occlusion
            // tracking is irrelevant for an offscreen compositor window.
            windowAndroid = new WindowAndroid(mContext, /* occlusionTrackingAllowed= */ false);
            String created = ExtensionRuntimeServiceJni.get()
                    .nativePopupCreate(popupId, extensionId, windowAndroid);
            Map<String, Object> answer;
            try {
                answer = Json.parseObject(created);
            } catch (Throwable t) {
                throw new IllegalStateException(
                        "native popup create returned unparseable JSON", t);
            }
            if (!Boolean.TRUE.equals(answer.get("ok"))) {
                return created;
            }
            WebContents webContents = ExtensionRuntimeServiceJni.get()
                    .nativePopupWebContents(popupId);
            if (webContents == null) {
                throw new IllegalStateException("native popup has no WebContents");
            }
            // Upstream ExtensionActionPopup installs its delegates before
            // loading the initial page. The container only anchors renderer
            // side views (e.g. select popups); it is never attached to a
            // window, so ContentView's event/IME pipeline is not needed and
            // its embedder-support dependency stays out of this APK.
            FrameLayout containerView = new DetachedContainerView(mContext);
            webContents.setDelegates(
                    VersionInfo.getProductVersion(),
                    ViewAndroidDelegate.createBasicDelegate(containerView),
                    /* accessDelegate= */ null,
                    windowAndroid,
                    WebContents.createDefaultInternalsHolder());
            Popup popup = new Popup(popupId, windowAndroid, containerView);
            popup.webContents = webContents;
            popup.peer = RemotePagePeer.install(popupId, webContents);
            mPopups.put(popupId, popup);
            if (!ExtensionRuntimeServiceJni.get().nativePopupLoad(popupId)) {
                throw new IllegalStateException("native popup did not start loading");
            }
            return created;
        } catch (Throwable t) {
            Log.e(TAG, "popup open failed for " + extensionId, t);
            ExtensionRuntimeServiceJni.get().nativePopupDestroy(popupId);
            if (windowAndroid != null) {
                windowAndroid.destroy();
            }
            return error("popup open failed: " + t);
        }
    }

    /** The loader's surface is ready (or resized); runs on a Binder thread. */
    void attachSurface(final String popupId, final Surface surface,
                       final int width, final int height) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                Popup popup = mPopups.get(popupId);
                if (popup == null) {
                    return;
                }
                if (surface == null) {
                    ExtensionRuntimeServiceJni.get().nativePopupDetachSurface(popupId);
                } else {
                    ExtensionRuntimeServiceJni.get()
                            .nativePopupAttachSurface(popupId, surface, width, height);
                    // The host surface size is the page's visible viewport;
                    // AX bounds are expressed in that space.
                    popup.viewportWidth = width;
                    popup.viewportHeight = height;
                    if (popup.peer != null) {
                        popup.peer.viewportWidth = width;
                        popup.peer.viewportHeight = height;
                    }
                }
            }
        });
    }

    /**
     * A committed non-same-document navigation of one page. The session's
     * document generation advances here, before any later request can be
     * served, so a write produced against the previous document is rejected
     * instead of running against the new one. Returns the new generation so
     * the published event carries it (the host aligns by value, so a commit
     * it already learned from a response is not counted twice), or -1 when
     * no live session exists. Called on the UI thread.
     */
    long onDocumentCommitted(String popupId, boolean sameDocument) {
        if (sameDocument) {
            return -1;
        }
        Popup popup = mPopups.get(popupId);
        if (popup == null || popup.peer == null) {
            return -1;
        }
        popup.peer.documentGeneration++;
        popup.peer.editable = false;
        popup.peer.selectionStart = -1;
        popup.peer.selectionEnd = -1;
        popup.peer.composingStart = -1;
        popup.peer.composingEnd = -1;
        // An IME batch edit cannot span a document; the host abandons its
        // connection on the same commit.
        popup.peer.batchEditDepth = 0;
        popup.peer.batchStatePending = false;
        Log.i(TAG, "remote page document committed: page=" + popupId
                + " generation=" + popup.peer.documentGeneration);
        return popup.peer.documentGeneration;
    }

    /** The loader's surface was destroyed; runs on a Binder thread. */
    void detachSurface(final String popupId) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (mPopups.containsKey(popupId)) {
                    ExtensionRuntimeServiceJni.get().nativePopupDetachSurface(popupId);
                }
            }
        });
    }

    /**
     * Injects a forwarded input event into the real WebContents. Runs from a
     * Binder thread; the event is consumed and recycled on the UI thread.
     */
    void input(final String popupId, final int kind, final Parcelable event) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                Popup popup = mPopups.get(popupId);
                if (popup == null || popup.webContents == null
                        || popup.webContents.isDestroyed()) {
                    recycle(event);
                    return;
                }
                EventForwarder forwarder = popup.webContents.getEventForwarder();
                if (forwarder == null) {
                    recycle(event);
                    return;
                }
                if (kind == INPUT_TOUCH && event instanceof MotionEvent) {
                    MotionEvent motion = (MotionEvent) event;
                    try {
                        forwarder.onTouchEvent(motion);
                    } finally {
                        motion.recycle();
                    }
                } else if (kind == INPUT_KEY && event instanceof KeyEvent) {
                    forwarder.dispatchKeyEvent((KeyEvent) event);
                } else if (kind == INPUT_GENERIC_MOTION && event instanceof MotionEvent) {
                    MotionEvent motion = (MotionEvent) event;
                    try {
                        forwarder.onGenericMotionEvent(motion);
                    } finally {
                        motion.recycle();
                    }
                } else {
                    recycle(event);
                }
            }
        });
    }

    private static void recycle(Parcelable event) {
        if (event instanceof MotionEvent) {
            ((MotionEvent) event).recycle();
        }
    }

    /** Destroys one popup and its native WebContents. UI thread. */
    void destroy(String popupId) {
        Popup popup = mPopups.remove(popupId);
        if (popup == null) {
            ExtensionRuntimeServiceJni.get().nativePopupDestroy(popupId);
            return;
        }
        RemotePagePeer.dispose(popup.peer);
        popup.peer = null;
        ExtensionRuntimeServiceJni.get().nativePopupDestroy(popupId);
        if (popup.windowAndroid != null) {
            popup.windowAndroid.destroy();
        }
    }

    /** Destroys every popup; used before the profile is torn down. UI thread. */
    void destroyAll() {
        List<String> ids = new ArrayList<>(mPopups.keySet());
        for (String id : ids) {
            destroy(id);
        }
    }

    private static String stringField(Map<String, Object> request, String key) {
        Object value = request.get(key);
        return value instanceof String ? (String) value : "";
    }

    private static int intField(Map<String, Object> request, String key, int fallback) {
        Object value = request.get(key);
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static String error(String detail) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", Boolean.FALSE);
        result.put("detail", detail);
        return Json.write(result);
    }
}
