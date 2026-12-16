// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.chromorph.extension_runtime;

import android.graphics.Rect;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ResultReceiver;
import android.util.Log;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inputmethod.CursorAnchorInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.InputConnection;

import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

import org.cem.loader.ipc.Json;
import org.chromium.content.browser.accessibility.WebContentsAccessibilityImpl;
import org.chromium.content.browser.input.ImeAdapterImpl;
import org.chromium.content.browser.selection.SelectionPopupControllerImpl;
import org.chromium.content.browser.webcontents.WebContentsImpl;
import org.chromium.content_public.browser.ImeAdapter;
import org.chromium.content_public.browser.InputMethodManagerWrapper;
import org.chromium.content_public.browser.WebContents;
import org.chromium.content_public.browser.WebContentsAccessibility;
import org.chromium.ui.base.ViewAndroidDelegate;
import org.chromium.ui.base.WindowAndroid;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runtime half of the RemotePage interaction bridge.
 *
 * <p>Every piece of state here is read from, or written through, the real
 * Chromium objects that already drive the page: {@code ImeAdapterImpl} owns
 * the text input state and creates the real {@link InputConnection};
 * {@code WebContentsImpl} executes the platform editing commands; and
 * {@code WebContentsAccessibilityImpl} owns the renderer AX tree. The loader
 * receives only structured state (bounded text/selection/composition, node
 * roles, bounds and action ids) and sends back protocol calls. There is no
 * hidden EditText, no per-character synthetic key stream, no JavaScript text
 * injection and no OCR/screenshot accessibility; the only synthetic key event
 * is the soft-keyboard Enter that upstream commitText("\n") itself emits.
 *
 * <p>All methods run on the process UI thread; the controller posts Binder
 * requests there. The session is destroyed with its popup/page.
 */
final class RemotePagePeer {

    private static final String TAG = "ChromorphExtRuntime";
    private static final int MAX_TEXT = 4096;
    private static final int MAX_AX_NODES = 400;

    // The fresh-state request upstream ThreadedInputConnection.endBatchEdit
    // performs. Resolved by signature because ImeAdapterImpl keeps it
    // package-private; calls run on the UI thread only.
    private static volatile java.lang.reflect.Method sFreshTextState;
    private static boolean sFreshTextStateResolved;

    static final class Session {
        final String pageId;
        final WebContents webContents;
        ImeAdapterImpl imeAdapter;
        InputConnection inputConnection;
        EditorInfo editorInfo;
        WebContentsAccessibilityImpl accessibility;
        int selectionStart = -1;
        int selectionEnd = -1;
        int composingStart = -1;
        int composingEnd = -1;
        boolean editable;
        long sequence;
        /**
         * Open InputConnection batch-edit nesting. The upstream
         * ThreadedInputConnection counters batch edits on its dedicated IME
         * thread and asserts that thread; this dispatcher runs on the UI
         * thread, so the same nesting is tracked here and selection updates
         * are held until the outermost batch closes.
         */
        int batchEditDepth;
        /** A selection update arrived while batching; the close refreshes it. */
        boolean batchStatePending;
        /**
         * Incremented on every committed non-same-document main-frame
         * navigation of this page. Write requests carry the host's generation
         * and are rejected here when it does not name the live document.
         */
        long documentGeneration;
        /** InputConnection creation for a host query; its event is suppressed. */
        boolean creatingConnection;
        /** Host surface size in pixels, for mapping AX bounds to the host view. */
        int viewportWidth;
        int viewportHeight;

        Session(String pageId, WebContents webContents) {
            this.pageId = pageId;
            this.webContents = webContents;
        }
    }

    private RemotePagePeer() {}

    /** Installs the real ImeAdapter and its host-facing wrapper for one page. */
    static Session install(String pageId, WebContents webContents) {
        Session session = new Session(pageId, webContents);
        try {
            ImeAdapter adapter = ImeAdapter.fromWebContents(webContents);
            if (adapter instanceof ImeAdapterImpl) {
                session.imeAdapter = (ImeAdapterImpl) adapter;
                session.imeAdapter.setInputMethodManagerWrapper(
                        new HostImeWrapper(session));
                // RenderWidgetHostViewAndroid needs the native selection
                // controller to create its touch handles on the first press.
                // Creating it lazily in selectionState is already too late.
                if (SelectionPopupControllerImpl.fromWebContents(webContents) == null) {
                    throw new IllegalStateException("no selection controller");
                }
                Log.i(TAG, "remote page IME installed: page=" + pageId);
            } else {
                Log.w(TAG, "remote page has no ImeAdapterImpl: page=" + pageId);
            }
        } catch (Throwable t) {
            Log.w(TAG, "remote page IME unavailable: page=" + pageId, t);
        }
        return session;
    }

    static void dispose(Session session) {
        if (session == null) {
            return;
        }
        try {
            if (session.inputConnection != null) {
                session.inputConnection.closeConnection();
            }
        } catch (Throwable t) {
            Log.d(TAG, "remote page input connection close failed: " + t);
        }
        session.inputConnection = null;
        session.imeAdapter = null;
        session.accessibility = null;
    }

    /**
     * Creates the real InputConnection for the focused editable node and
     * returns the fields the host's View must publish synchronously to the
     * IME (input type/options, initial selection and surrounding text).
     */
    static String editorJson(Session session) {
        if (session == null || session.imeAdapter == null) {
            return error("no IME adapter");
        }
        try {
            if (!session.imeAdapter.focusedNodeEditable()) {
                session.editable = false;
                session.inputConnection = null;
                session.editorInfo = null;
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("ok", true);
                result.put("editable", false);
                result.put("document_generation", session.documentGeneration);
                return Json.write(result);
            }
            EditorInfo info = new EditorInfo();
            // Upstream fires onInputConnectionCreated for every call; during
            // this explicit query the resulting "created" event would make the
            // host query the editor again, creating an unbounded IPC loop.
            InputConnection connection;
            session.creatingConnection = true;
            try {
                connection = session.imeAdapter.onCreateInputConnection(info);
            } finally {
                session.creatingConnection = false;
            }
            if (connection == null) {
                session.editable = false;
                session.inputConnection = null;
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("ok", true);
                result.put("editable", false);
                result.put("document_generation", session.documentGeneration);
                return Json.write(result);
            }
            session.inputConnection = connection;
            session.editorInfo = info;
            session.editable = true;
            // A new connection starts outside any host batch edit.
            session.batchEditDepth = 0;
            session.batchStatePending = false;
            // The real connection's cached text/selection is the coherent
            // window the host mirror is rebuilt from; EditorInfo only adds
            // the IME-facing type/options/hint.
            Map<String, Object> result = textState(session);
            result.put("ok", true);
            result.put("editable", true);
            result.put("input_type", info.inputType);
            result.put("ime_options", info.imeOptions);
            result.put("hint", info.hintText == null ? "" : info.hintText.toString());
            result.put("package", info.packageName == null ? "" : info.packageName.toString());
            return Json.write(result);
        } catch (Throwable t) {
            Log.w(TAG, "remote page editor state failed: " + t);
            return error("editor state failed: " + t);
        }
    }

    /**
     * Executes one InputConnection operation against the real upstream
     * connection. Returns the resulting text/selection snapshot so the host
     * can answer IME queries immediately, even before the next adapter event.
     */
    static String imeCommand(Session session, Map<String, Object> request) {
        if (session == null || session.inputConnection == null) {
            return error("no active input connection");
        }
        if (staleDocument(session, request)) {
            return staleError(session, request);
        }
        InputConnection connection = session.inputConnection;
        String op = string(request, "ime_op");
        if (op.isEmpty()) {
            return error("missing ime_op");
        }
        try {
            switch (op) {
                case "commit_text": {
                    CharSequence text = string(request, "text");
                    int position = integer(request, "new_cursor_position", 1);
                    if (android.text.TextUtils.equals(text, "\n")) {
                        // Upstream ThreadedInputConnection.commitText("\n")
                        // clears the composition and emits a soft-keyboard
                        // Enter key press, but wraps that sequence in
                        // beginBatchEdit()/endBatchEdit(), which assert the
                        // dedicated IME thread and would throw from this
                        // UI-thread dispatcher. Perform the same upstream
                        // steps here instead of letting the newline fail.
                        connection.commitText("", 1);
                        if (session.imeAdapter == null) {
                            return error("no IME adapter");
                        }
                        session.imeAdapter.sendSyntheticKeyPress(
                                android.view.KeyEvent.KEYCODE_ENTER,
                                android.view.KeyEvent.FLAG_SOFT_KEYBOARD
                                        | android.view.KeyEvent.FLAG_KEEP_TOUCH_MODE);
                        // Upstream wraps this sequence in batch edits and its
                        // endBatchEdit requests a fresh state after the key
                        // press; without that the host mirror could keep the
                        // pre-Enter caret until an unrelated update arrives.
                        requestFreshTextState(session);
                    } else {
                        connection.commitText(text, position);
                    }
                    break;
                }
                case "set_composing_text": {
                    CharSequence text = string(request, "text");
                    int position = integer(request, "new_cursor_position", 1);
                    connection.setComposingText(text, position);
                    break;
                }
                case "finish_composing":
                    connection.finishComposingText();
                    break;
                case "set_composing_region":
                    connection.setComposingRegion(integer(request, "start", 0),
                            integer(request, "end", 0));
                    break;
                case "delete_surrounding":
                    connection.deleteSurroundingText(integer(request, "before", 0),
                            integer(request, "after", 0));
                    break;
                case "delete_surrounding_codepoints":
                    connection.deleteSurroundingTextInCodePoints(
                            integer(request, "before", 0), integer(request, "after", 0));
                    break;
                case "set_selection":
                    connection.setSelection(integer(request, "start", 0),
                            integer(request, "end", 0));
                    break;
                case "editor_action":
                    connection.performEditorAction(integer(request, "action", 0));
                    break;
                case "send_key": {
                    int action = integer(request, "action",
                            android.view.KeyEvent.ACTION_DOWN);
                    int code = integer(request, "key_code", 0);
                    int meta = integer(request, "meta_state", 0);
                    long now = android.os.SystemClock.uptimeMillis();
                    connection.sendKeyEvent(new android.view.KeyEvent(
                            now, now, action, code, 0, meta));
                    break;
                }
                case "batch_edit_begin":
                    // Upstream beginBatchEdit()/endBatchEdit() assert the
                    // IME thread (see ThreadedInputConnection); they cannot
                    // be called from this UI-thread dispatcher. Track the
                    // same nesting here: receiveHeldSelection() mirrors
                    // upstream's suppression of updateSelection while a
                    // batch is open, and the outermost close requests a
                    // fresh text-input state exactly like upstream's
                    // endBatchEdit does.
                    session.batchEditDepth++;
                    break;
                case "batch_edit_end":
                    if (session.batchEditDepth == 0) {
                        // Upstream endBatchEdit returns false for an
                        // unmatched close and leaves the state alone.
                        break;
                    }
                    session.batchEditDepth--;
                    if (session.batchEditDepth == 0
                            && session.batchStatePending) {
                        session.batchStatePending = false;
                        requestFreshTextState(session);
                    }
                    break;
                case "request_cursor_updates":
                    connection.requestCursorUpdates(
                            integer(request, "mode",
                                    InputConnection.CURSOR_UPDATE_IMMEDIATE));
                    break;
                default:
                    return error("unknown IME operation: " + op);
            }
            // The edit was dispatched to the real ThreadedInputConnection. Its
            // text cache on the UI thread may still predate the edit, so it
            // must not be returned as an authoritative snapshot with a new
            // seq: the host keeps its optimistic mirror until the adapter's
            // real updateSelection event publishes the post-edit state.
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("document_generation", session.documentGeneration);
            return Json.write(result);
        } catch (Throwable t) {
            Log.w(TAG, "remote page IME operation failed: " + op, t);
            return error("IME operation failed: " + t);
        }
    }

    /**
     * Reads the page's real selection state. {@code hasSelection},
     * {@code focusedNodeEditable} and the selected text come from
     * {@code SelectionPopupControllerImpl}, the same object that drives
     * Chrome's own selection UI; the text is bounded before leaving the
     * process.
     */
    static String selectionState(Session session) {
        if (session == null || session.webContents == null
                || session.webContents.isDestroyed()) {
            return error("no page");
        }
        try {
            SelectionPopupControllerImpl selection =
                    SelectionPopupControllerImpl.fromWebContents(session.webContents);
            boolean hasSelection = selection != null && selection.hasSelection();
            String selected = hasSelection ? selection.getSelectedText() : "";
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("has_selection", hasSelection);
            result.put("text", bounded(selected == null ? "" : selected));
            result.put("editable", selection != null && selection.isFocusedNodeEditable());
            result.put("document_generation", session.documentGeneration);
            return Json.write(result);
        } catch (Throwable t) {
            Log.w(TAG, "remote page selection state failed: " + t);
            return error("selection state failed: " + t);
        }
    }

    /** Runs a platform editing command through WebContentsImpl. */
    static String editingCommand(Session session, Map<String, Object> request) {
        if (session == null || !(session.webContents instanceof WebContentsImpl)) {
            return error("no editable WebContents");
        }
        if (staleDocument(session, request)) {
            return staleError(session, request);
        }
        String op = string(request, "command");
        WebContentsImpl contents = (WebContentsImpl) session.webContents;
        try {
            switch (op) {
                case "select_all":
                    contents.selectAll();
                    break;
                case "copy":
                    contents.copy();
                    break;
                case "cut":
                    contents.cut();
                    break;
                case "paste":
                    contents.paste();
                    break;
                case "paste_plain":
                    contents.pasteAsPlainText();
                    break;
                case "collapse_selection":
                    contents.collapseSelection();
                    break;
                default:
                    return error("unknown editing command: " + op);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("document_generation", session.documentGeneration);
            return Json.write(result);
        } catch (Throwable t) {
            Log.w(TAG, "remote page editing command failed: " + op, t);
            return error("editing command failed: " + t);
        }
    }

    /**
     * Serializes the live renderer accessibility tree.
     *
     * <p>The tree is read from {@code WebContentsAccessibilityImpl}: node
     * construction, roles, text, actions and child/parent ids all come from
     * the real AX tree. Accessibility is initialized lazily by upstream's own
     * provider; until its root manager is connected this returns
     * {@code pending}, never a fabricated tree.
     */
    static String accessibilitySnapshot(Session session, int maxNodes) {
        if (session == null || session.webContents == null) {
            return error("no page");
        }
        try {
            WebContentsAccessibility wca =
                    WebContentsAccessibility.fromWebContents(session.webContents);
            if (!(wca instanceof WebContentsAccessibilityImpl)) {
                return disabled();
            }
            WebContentsAccessibilityImpl impl = (WebContentsAccessibilityImpl) wca;
            session.accessibility = impl;
            AccessibilityNodeProvider provider = impl.getAccessibilityNodeProvider();
            if (provider == null) {
                Map<String, Object> pending = new LinkedHashMap<>();
                pending.put("ok", true);
                pending.put("enabled", false);
                pending.put("pending", true);
                pending.put("detail", "accessibility root manager is connecting");
                pending.put("document_generation", session.documentGeneration);
                return Json.write(pending);
            }
            // The platform queries the host node first. This refreshes Chromium's
            // root id, including after a navigation which replaced the AX tree.
            AccessibilityNodeInfo hostInfo = provider.createAccessibilityNodeInfo(View.NO_ID);
            if (hostInfo != null) hostInfo.recycle();
            int rootId = impl.getCurrentRootIdForExperiment();
            if (rootId == View.NO_ID) {
                Map<String, Object> pending = new LinkedHashMap<>();
                pending.put("ok", true);
                pending.put("enabled", false);
                pending.put("pending", true);
                pending.put("detail", "renderer has not published a root yet");
                pending.put("document_generation", session.documentGeneration);
                return Json.write(pending);
            }
            int limit = Math.max(1, Math.min(maxNodes <= 0 ? 200 : maxNodes, MAX_AX_NODES));
            List<Map<String, Object>> nodes = new ArrayList<>();
            Map<String, Object> host = new LinkedHashMap<>();
            host.put("id", View.NO_ID);
            host.put("parent", Integer.MIN_VALUE);
            host.put("children", new int[] {rootId});
            host.put("class", "android.view.View");
            host.put("text", "");
            host.put("desc", "");
            host.put("bounds", new int[] {
                    0, 0, viewportWidth(session), viewportHeight(session)});
            host.put("actions", new int[0]);
            host.put("flags", 0);
            nodes.add(host);

            ArrayDeque<Integer> queue = new ArrayDeque<>();
            // The *ForTesting JNI implementations are absent from release
            // builds. Retain the real parent edge while traversing the AX tree.
            Map<Integer, Integer> parents = new HashMap<>();
            queue.add(rootId);
            parents.put(rootId, View.NO_ID);
            while (!queue.isEmpty() && nodes.size() < limit) {
                int id = queue.removeFirst();
                int[] children = impl.getChildIdsForExperiment(id);
                List<Integer> included = new ArrayList<>();
                if (children != null) {
                    for (int child : children) {
                        if (parents.size() >= limit - 1) break;
                        if (child != View.NO_ID && !parents.containsKey(child)) {
                            parents.put(child, id);
                            included.add(child);
                            queue.add(child);
                        }
                    }
                }
                AccessibilityNodeInfoCompat node = impl.buildFreshAccessibilityNodeInfo(id);
                Map<String, Object> encoded = new LinkedHashMap<>();
                encoded.put("id", id);
                encoded.put("parent", parents.get(id));
                encoded.put("children", included);
                if (node != null) {
                    encoded.put("class", nullToEmpty(node.getClassName()));
                    encoded.put("text", nullToEmpty(node.getText()));
                    encoded.put("desc", nullToEmpty(node.getContentDescription()));
                    Rect bounds = new Rect();
                    node.getBoundsInScreen(bounds);
                    encoded.put("bounds", new int[] {
                            bounds.left, bounds.top, bounds.right, bounds.bottom});
                    int[] actions = new int[node.getActionList().size()];
                    for (int i = 0; i < actions.length; i++) {
                        actions[i] = node.getActionList().get(i).getId();
                    }
                    encoded.put("actions", actions);
                    encoded.put("flags", flags(node));
                    node.recycle();
                } else {
                    encoded.put("class", "");
                    encoded.put("text", "");
                    encoded.put("desc", "");
                    encoded.put("bounds", new int[] {0, 0, 0, 0});
                    encoded.put("actions", new int[0]);
                    encoded.put("flags", 0);
                }
                nodes.add(encoded);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("enabled", true);
            result.put("root", View.NO_ID);
            result.put("document_generation", session.documentGeneration);
            result.put("viewport", new int[] {
                    viewportWidth(session), viewportHeight(session)});
            result.put("nodes", nodes);
            return Json.write(result);
        } catch (Throwable t) {
            Log.w(TAG, "remote page accessibility snapshot failed", t);
            return error("accessibility snapshot failed: " + t);
        }
    }

    /** Performs one accessibility action on the real provider node. */
    static String accessibilityAction(Session session, Map<String, Object> request) {
        if (session == null) {
            return error("no page");
        }
        if (staleDocument(session, request)) {
            return staleError(session, request);
        }
        WebContentsAccessibilityImpl impl = session.accessibility;
        if (impl == null) {
            WebContentsAccessibility wca =
                    WebContentsAccessibility.fromWebContents(session.webContents);
            if (wca instanceof WebContentsAccessibilityImpl) {
                impl = (WebContentsAccessibilityImpl) wca;
                session.accessibility = impl;
            }
        }
        AccessibilityNodeProvider provider =
                impl == null ? null : impl.getAccessibilityNodeProvider();
        if (provider == null) {
            return error("accessibility provider unavailable");
        }
        try {
            int nodeId = integer(request, "node_id", Integer.MIN_VALUE);
            int action = integer(request, "action", 0);
            Bundle arguments = null;
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                String text = string(request, "text");
                arguments = new Bundle();
                arguments.putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        text);
            } else if (action == AccessibilityNodeInfo.ACTION_SET_SELECTION) {
                arguments = new Bundle();
                arguments.putInt(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT,
                        integer(request, "start", 0));
                arguments.putInt(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                        integer(request, "end", 0));
            } else {
                float amount = number(request, "scroll_amount", 0f);
                if (amount != 0f && isScrollAction(action)) {
                    arguments = new Bundle();
                    arguments.putFloat(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SCROLL_AMOUNT_FLOAT,
                            amount);
                }
            }
            boolean performed = provider.performAction(nodeId, action, arguments);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", performed);
            result.put("node_id", nodeId);
            result.put("document_generation", session.documentGeneration);
            result.put("action", action);
            return Json.write(result);
        } catch (Throwable t) {
            Log.w(TAG, "remote page accessibility action failed: " + t);
            return error("accessibility action failed: " + t);
        }
    }

    // ------------------------------------------------------------------
    // IME host wrapper
    // ------------------------------------------------------------------

    /**
     * Replaces the platform IMM calls for a page that is presented through a
     * host-owned surface. show/hide/restart and selection/composition changes
     * become structured events; the host performs the corresponding calls on
     * its own attached View (where the real IME is actually attached).
     */
    private static final class HostImeWrapper implements InputMethodManagerWrapper {
        private final Session session;

        HostImeWrapper(Session session) {
            this.session = session;
        }

        @Override
        public void restartInput(View view) {
            publish("restart", null);
        }

        @Override
        public void showSoftInput(View view, int flags, ResultReceiver resultReceiver) {
            publish("show", null);
        }

        @Override
        public boolean isActive(View view) {
            return session.inputConnection != null;
        }

        @Override
        public boolean hideSoftInputFromWindow(IBinder windowToken, int flags,
                                               ResultReceiver resultReceiver) {
            publish("hide", null);
            return true;
        }

        @Override
        public void updateSelection(View view, int selStart, int selEnd,
                                    int candidatesStart, int candidatesEnd) {
            session.selectionStart = selStart;
            session.selectionEnd = selEnd;
            session.composingStart = candidatesStart;
            session.composingEnd = candidatesEnd;
            if (session.batchEditDepth > 0) {
                // Same semantics as upstream ThreadedInputConnection: while a
                // batch edit is open the IME does not receive intermediate
                // selection states; the outer close requests a fresh one.
                session.batchStatePending = true;
                return;
            }
            publish("state", null);
        }

        @Override
        public void updateCursorAnchorInfo(View view, CursorAnchorInfo cursorAnchorInfo) {
            // The host IME obtains cursor anchors from its own view; the
            // runtime has no window to anchor them to.
        }

        @Override
        public void updateExtractedText(View view, int token, ExtractedText text) {
            // Extracted text is answered by the host's InputConnection.
        }

        @Override
        public void onWindowAndroidChanged(WindowAndroid newWindowAndroid) {
        }

        @Override
        public void onInputConnectionCreated() {
            if (session.creatingConnection) {
                // Produced by an explicit editor query; the query's response
                // already carries the resulting state.
                return;
            }
            publish("created", null);
        }

        private void publish(String kind, Map<String, Object> extra) {
            try {
                Map<String, Object> data = textState(session);
                data.put("popup_id", session.pageId);
                data.put("kind", kind);
                if (extra != null) {
                    data.putAll(extra);
                }
                ExtensionRuntimeService.publishPageInteraction(data);
            } catch (Throwable t) {
                Log.w(TAG, "remote page IME event failed: " + kind, t);
            }
        }
    }

    /**
     * Reconstructs the editable state from the real InputConnection's cached
     * text (before/selected/after cursor). Runs on the UI thread, where those
     * queries return the cached state without blocking.
     *
     * <p>Offsets are window-relative: the window is the returned text
     * {@code before + selected + after}. That is the same bounded window the
     * upstream threaded connection gives the IME, and it keeps the host
     * mirror's selections coherent even when the node holds more than
     * {@link #MAX_TEXT} characters. {@code window_start} carries the absolute
     * page offset for diagnostics only.
     */
    private static Map<String, Object> textState(Session session) {
        Map<String, Object> data = new LinkedHashMap<>();
        InputConnection connection = session.inputConnection;
        String before = "";
        String selected = "";
        String after = "";
        if (connection != null) {
            try {
                CharSequence value = connection.getTextBeforeCursor(MAX_TEXT, 0);
                before = value == null ? "" : value.toString();
                value = connection.getSelectedText(0);
                selected = value == null ? "" : value.toString();
                value = connection.getTextAfterCursor(MAX_TEXT, 0);
                after = value == null ? "" : value.toString();
            } catch (Throwable t) {
                Log.d(TAG, "remote page text query failed: " + t);
            }
        }
        int beforeLength = before.length();
        int selectedLength = selected.length();
        int windowStart = session.selectionStart >= 0
                ? session.selectionStart - beforeLength : 0;
        data.put("editable", session.editable);
        data.put("text", bounded(before + selected + after));
        data.put("cursor", beforeLength);
        data.put("window_start", windowStart);
        data.put("sel_start", beforeLength);
        data.put("sel_end", beforeLength + selectedLength);
        data.put("comp_start", session.composingStart >= 0
                ? session.composingStart - windowStart : -1);
        data.put("comp_end", session.composingEnd >= 0
                ? session.composingEnd - windowStart : -1);
        data.put("seq", ++session.sequence);
        data.put("document_generation", session.documentGeneration);
        if (session.editorInfo != null) {
            data.put("input_type", session.editorInfo.inputType);
            data.put("ime_options", session.editorInfo.imeOptions);
        }
        return data;
    }

    /**
     * Asks the real {@code ImeAdapterImpl} for a fresh text-input state, the
     * same request upstream {@code ThreadedInputConnection.endBatchEdit}
     * makes after the outermost batch closes. The method is package-private
     * upstream, so it is resolved by signature and invoked reflectively from
     * this UI-thread dispatcher; if a future upstream removes it the batch
     * still closes and the adapter's ordinary update event stays the only
     * source of truth (fail-soft, never a synthesized state).
     */
    private static void requestFreshTextState(Session session) {
        if (session == null || session.imeAdapter == null) {
            return;
        }
        try {
            java.lang.reflect.Method method = sFreshTextState;
            if (method == null && !sFreshTextStateResolved) {
                sFreshTextStateResolved = true;
                method = ImeAdapterImpl.class.getDeclaredMethod(
                        "requestTextInputStateUpdate");
                method.setAccessible(true);
                sFreshTextState = method;
            }
            if (method == null) {
                return;
            }
            method.invoke(session.imeAdapter);
        } catch (Throwable t) {
            Log.d(TAG, "remote page text state request unavailable: " + t);
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static boolean isScrollAction(int action) {
        return action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                || action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                || action == AccessibilityNodeInfo.AccessibilityAction
                        .ACTION_SCROLL_UP.getId()
                || action == AccessibilityNodeInfo.AccessibilityAction
                        .ACTION_SCROLL_DOWN.getId()
                || action == AccessibilityNodeInfo.AccessibilityAction
                        .ACTION_SCROLL_LEFT.getId()
                || action == AccessibilityNodeInfo.AccessibilityAction
                        .ACTION_SCROLL_RIGHT.getId();
    }

    private static int flags(AccessibilityNodeInfoCompat node) {
        int flags = 0;
        if (node.isClickable()) flags |= 1;
        if (node.isLongClickable()) flags |= 1 << 1;
        if (node.isFocusable()) flags |= 1 << 2;
        if (node.isFocused()) flags |= 1 << 3;
        if (node.isEditable()) flags |= 1 << 4;
        if (node.isEnabled()) flags |= 1 << 5;
        if (node.isCheckable()) flags |= 1 << 6;
        if (node.isChecked()) flags |= 1 << 7;
        if (node.isSelected()) flags |= 1 << 8;
        if (node.isScrollable()) flags |= 1 << 9;
        if (node.isPassword()) flags |= 1 << 10;
        if (node.isVisibleToUser()) flags |= 1 << 11;
        if (node.isAccessibilityFocused()) flags |= 1 << 12;
        return flags;
    }

    /**
     * The page's visible size. The host surface size is authoritative for a
     * remotely presented page; the container view is detached in this process
     * and never measured, so it is only a last-resort fallback.
     */
    private static int viewportWidth(Session session) {
        return session.viewportWidth > 0 ? session.viewportWidth : width(session);
    }

    private static int viewportHeight(Session session) {
        return session.viewportHeight > 0 ? session.viewportHeight : height(session);
    }

    private static int width(Session session) {
        try {
            ViewAndroidDelegate delegate = session.webContents.getViewAndroidDelegate();
            View view = delegate == null ? null : delegate.getContainerView();
            return view == null ? 0 : view.getWidth();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int height(Session session) {
        try {
            ViewAndroidDelegate delegate = session.webContents.getViewAndroidDelegate();
            View view = delegate == null ? null : delegate.getContainerView();
            return view == null ? 0 : view.getHeight();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String bounded(String text) {
        return text.length() <= MAX_TEXT ? text : text.substring(0, MAX_TEXT);
    }

    private static String nullToEmpty(CharSequence value) {
        return value == null ? "" : value.toString();
    }

    private static String string(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value instanceof String ? (String) value : "";
    }

    private static int integer(Map<String, Object> map, String key, int fallback) {
        Object value = map.get(key);
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static float number(Map<String, Object> map, String key, float fallback) {
        Object value = map.get(key);
        return value instanceof Number ? ((Number) value).floatValue() : fallback;
    }

    /**
     * True when the request names a document this session no longer serves.
     * Requests that carry no generation are admitted for compatibility, but
     * every host in this build stamps one on write operations.
     */
    private static boolean staleDocument(Session session, Map<String, Object> request) {
        Object value = request.get("document_generation");
        return value instanceof Number
                && ((Number) value).longValue() != session.documentGeneration;
    }

    private static String staleError(Session session, Map<String, Object> request) {
        Object value = request.get("document_generation");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("detail", "stale document: request=" + value
                + " live=" + session.documentGeneration);
        result.put("document_generation", session.documentGeneration);
        return Json.write(result);
    }

    private static String error(String detail) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("detail", detail);
        return Json.write(result);
    }

    private static String disabled() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("enabled", false);
        result.put("pending", false);
        result.put("detail", "accessibility is not available for this page");
        return Json.write(result);
    }
}
