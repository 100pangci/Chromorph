// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.view.accessibility.AccessibilityNodeProvider;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.engine.HostAttachment;
import org.cem.loader.ipc.IpcPeer;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Host half of the RemotePage interaction boundary, shared by the
 * chrome://extensions management page and extension action popups.
 *
 * <p>It owns the host {@link InputConnection}, the text/selection mirror, the
 * platform selection ActionMode, and the accessibility node provider. Every
 * value it applies comes from the runtime's real Chromium objects: the page's
 * {@code ImeAdapterImpl} state, its {@code WebContentsImpl} editing commands
 * and its {@code WebContentsAccessibilityImpl} tree. The host never runs a
 * hidden editor or a parallel DOM.
 *
 * <p>All methods run on the UI thread unless stated otherwise.
 */
final class RemotePageBridge {

    private static final String TAG = "CEM";
    private static final int MENU_SELECT_ALL = 1;
    private static final int MENU_CUT = 2;
    private static final int MENU_COPY = 3;
    private static final int MENU_PASTE = 4;

    private static final CopyOnWriteArrayList<RemotePageBridge> BRIDGES =
            new CopyOnWriteArrayList<>();

    private final View mHostView;
    private final @Nullable Activity mActivity;
    private final String mPageId;
    private final IpcPeer mOwner;
    private final String mCapability;
    private final RemotePageChannel mChannel;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final InputMethodManager mInputMethodManager;
    private final RemoteAccessibilityProvider mAccessibilityProvider;

    private @Nullable RemoteTextMirror mMirror;
    private @Nullable RemoteInputConnection mConnection;
    private boolean mEditable;
    private int mInputType;
    private int mImeOptions;
    private @Nullable CharSequence mHintText;
    private boolean mAcceptEvents;
    private boolean mDisposed;
    private boolean mResyncScheduled;
    private long mDocumentGeneration;
    private @Nullable ActionMode mActionMode;
    private @Nullable View.AccessibilityDelegate mAccessibilityDelegate;

    RemotePageBridge(@NonNull View hostView, @Nullable Activity activity,
                     @NonNull ExtensionsDataSource source,
                     @NonNull String pageId, @NonNull String capability) {
        mHostView = hostView;
        mActivity = activity != null ? activity : activityFrom(hostView.getContext());
        mPageId = pageId;
        mOwner = HostAttachment.peer();
        mCapability = capability;
        mChannel = new RemotePageChannel(source, capability, pageId, mOwner);
        mInputMethodManager = (InputMethodManager) hostView.getContext()
                .getSystemService(Context.INPUT_METHOD_SERVICE);
        // A Surface-backed page has no child views of its own; without an
        // explicit YES the framework may skip its virtual accessibility tree
        // or treat the decorative parent label as the only node.
        mHostView.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        mAccessibilityProvider = new RemoteAccessibilityProvider(this);
        BRIDGES.add(this);
        installAccessibilityDelegate();
    }

    @NonNull
    String pageId() {
        return mPageId;
    }

    @NonNull
    RemotePageChannel channel() {
        return mChannel;
    }

    @NonNull
    View hostView() {
        return mHostView;
    }

    @NonNull
    Handler mainHandler() {
        return mMainHandler;
    }

    long documentGeneration() {
        return mDocumentGeneration;
    }

    /**
     * Adopts a document generation the runtime reports. A response is built
     * against the runtime's live document, so a higher value than the host has
     * seen means the host missed (or has not yet received) the commit event;
     * taking it keeps request stamping aligned without ever moving backwards.
     * A generation advance always means a new document, so the same
     * invalidation the commit event performs runs here too: mirror, host
     * connection, pending requests and accessibility state of the previous
     * document must never survive under the new generation, or a later write
     * stamped with the new value could execute against the old text.
     * Responses from an older document carry their own older generation and
     * are dropped by the callers.
     */
    void adoptDocumentGeneration(long generation) {
        if (generation > mDocumentGeneration) {
            handleDocumentChanged(generation);
        }
    }

    static long generationOf(@Nullable Map<String, Object> result, long fallback) {
        if (result == null) {
            return fallback;
        }
        Object value = result.get("document_generation");
        return value instanceof Number ? ((Number) value).longValue() : fallback;
    }

    @Nullable
    RemoteTextMirror mirror() {
        return mMirror;
    }

    boolean editable() {
        return mEditable;
    }

    // ------------------------------------------------------------------
    // View integration
    // ------------------------------------------------------------------

    boolean handleCheckIsTextEditor() {
        return mEditable;
    }

    @Nullable
    InputConnection handleCreateInputConnection(@NonNull EditorInfo outAttrs) {
        RemoteTextMirror mirror = mMirror;
        if (mirror == null || !mEditable || mDisposed) {
            return null;
        }
        outAttrs.inputType = mInputType;
        outAttrs.imeOptions = mImeOptions;
        outAttrs.initialSelStart = mirror.selectionStart();
        outAttrs.initialSelEnd = mirror.selectionEnd();
        outAttrs.initialCapsMode = mirror.cursorCapsMode(
                TextUtils.CAP_MODE_CHARACTERS);
        if (mHintText != null) {
            outAttrs.hintText = mHintText;
        }
        // The framework is replacing the served connection; retire the old
        // host object so late IME calls fail closed instead of being
        // dispatched as if they still belonged to the page.
        RemoteInputConnection previous = mConnection;
        if (previous != null && !previous.isClosed()) {
            previous.closeConnection();
        }
        mConnection = new RemoteInputConnection(this);
        return mConnection;
    }

    void handleViewFocusChanged(boolean focused) {
        if (!focused) {
            closeInputConnection();
            cancelActionMode();
        }
    }

    void handleWindowFocusChanged(boolean hasFocus) {
        if (!hasFocus) {
            closeInputConnection();
            if (mInputMethodManager != null) {
                try {
                    mInputMethodManager.hideSoftInputFromWindow(
                            mHostView.getWindowToken(), 0);
                } catch (Throwable t) {
                    Log.d(TAG, "CEM remote page hide IME failed: " + t);
                }
            }
        }
    }

    void dispose() {
        if (mDisposed) {
            return;
        }
        mDisposed = true;
        BRIDGES.remove(this);
        cancelActionMode();
        closeInputConnection();
        mChannel.dispose();
        mAccessibilityProvider.dispose();
        if (mAccessibilityDelegate != null) {
            try {
                mHostView.setAccessibilityDelegate(null);
            } catch (Throwable ignored) {
            }
            mAccessibilityDelegate = null;
        }
        mMirror = null;
        mAcceptEvents = false;
    }

    void onInputConnectionClosed(@NonNull RemoteInputConnection connection) {
        if (mConnection == connection) {
            mConnection = null;
        }
    }

    private void closeInputConnection() {
        RemoteInputConnection connection = mConnection;
        mConnection = null;
        if (connection != null && !connection.isClosed()) {
            connection.closeConnection();
        }
    }

    // ------------------------------------------------------------------
    // IME operations from the host InputConnection
    // ------------------------------------------------------------------

    boolean dispatchImeOperation(@NonNull Map<String, Object> op) {
        if (mDisposed) {
            return false;
        }
        // The wire operation is the shared ime_command wrapper; the concrete
        // InputConnection operation travels in ime_op. The runtime rejects a
        // write whose document generation is not its live one, so a request
        // produced against a document that has since been replaced never runs
        // against the new document.
        final long generation = mDocumentGeneration;
        final String imeOp = String.valueOf(op.get("op"));
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("op", "ime_command");
        request.put("ime_op", imeOp);
        request.put("document_generation", generation);
        for (Map.Entry<String, Object> entry : op.entrySet()) {
            if (!"op".equals(entry.getKey())) {
                request.put(entry.getKey(), entry.getValue());
            }
        }
        Log.d(TAG, "CEM remote page IME op: " + imeOp + " page=" + mPageId);
        boolean accepted = mChannel.imeCommand(request,
                new RemotePageChannel.RemotePageCallback() {
            @Override
            public void onResult(@Nullable Map<String, Object> result,
                                 @Nullable String error) {
                if (mDisposed) {
                    return;
                }
                long responseGeneration = generationOf(result, generation);
                if (responseGeneration < mDocumentGeneration) {
                    // State of a document that has been replaced.
                    return;
                }
                adoptDocumentGeneration(responseGeneration);
                if (error != null) {
                    Log.w(TAG, "CEM remote page IME op failed: " + imeOp
                            + ": " + error);
                    scheduleResync();
                    return;
                }
                if (result != null) {
                    applyState(result);
                }
            }
        });
        // The IME must see a rejected edit (channel closed or queue full) as
        // a failed operation; the callback already reports the reason.
        return accepted;
    }

    boolean runEditingCommand(@NonNull String command) {
        if (mDisposed) {
            return false;
        }
        final long generation = mDocumentGeneration;
        boolean accepted = mChannel.editingCommand(command, generation,
                new RemotePageChannel.RemotePageCallback() {
            @Override
            public void onResult(@Nullable Map<String, Object> result,
                                 @Nullable String error) {
                if (mDisposed) {
                    return;
                }
                long responseGeneration = generationOf(result, generation);
                if (responseGeneration < mDocumentGeneration) {
                    return;
                }
                adoptDocumentGeneration(responseGeneration);
                if (error != null) {
                    Log.w(TAG, "CEM remote page editing command failed: "
                            + command + ": " + error);
                } else {
                    Log.i(TAG, "CEM remote page editing command: " + command
                            + " page=" + mPageId);
                }
            }
        });
        return accepted;
    }

    // ------------------------------------------------------------------
    // Runtime events
    // ------------------------------------------------------------------

    private void maybeInteraction(@NonNull String pageId, @NonNull Map<String, Object> data) {
        if (!mPageId.equals(pageId)) {
            return;
        }
        final Map<String, Object> copy = new LinkedHashMap<>(data);
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!mDisposed && mOwner != null && mOwner == HostAttachment.peer()) {
                    handleInteraction(copy);
                }
            }
        });
    }

    private void maybeDocumentChanged(@NonNull String pageId, final long generation) {
        if (!mPageId.equals(pageId)) {
            return;
        }
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!mDisposed && mOwner != null && mOwner == HostAttachment.peer()) {
                    handleDocumentChanged(generation);
                }
            }
        });
    }

    private void handleDocumentChanged(long generation) {
        if (generation >= 0) {
            if (generation <= mDocumentGeneration) {
                // This commit's document generation was already reflected —
                // either a duplicate event or a generation the host adopted
                // from an interaction response. The state that response
                // carried already replaced the old document's.
                return;
            }
            mDocumentGeneration = generation;
        } else {
            // An older runtime reports no value; count the commit locally.
            mDocumentGeneration++;
        }
        // Clear the resync flag before reset(): reset answers every dropped
        // request through its callback, and a callback that schedules a
        // resync (the channel is already usable for the new document) must
        // not have that schedule cleared afterwards.
        mResyncScheduled = false;
        mChannel.reset();
        mAcceptEvents = false;
        mMirror = null;
        mEditable = false;
        mInputType = 0;
        mImeOptions = 0;
        mHintText = null;
        closeInputConnection();
        cancelActionMode();
        mAccessibilityProvider.invalidate();
        if (mInputMethodManager != null) {
            try {
                mInputMethodManager.hideSoftInputFromWindow(
                        mHostView.getWindowToken(), 0);
            } catch (Throwable ignored) {
            }
        }
    }

    private void handleInteraction(@NonNull Map<String, Object> data) {
        String kind = data.get("kind") instanceof String ? (String) data.get("kind") : "";
        if (!mAcceptEvents) {
            // A commit replaced the document. Until an editor snapshot for the
            // new document arrives, only focus requests may wake the bridge;
            // stale text/selection from the old document is dropped.
            if ("show".equals(kind)) {
                requestShowSoftInput();
            } else if ("restart".equals(kind)) {
                // The runtime itself restarted input for the new document;
                // once its editor snapshot is applied the host must restart
                // its own IME binding too, or the IME stays on the old
                // connection after the commit.
                requestEditorSync(true);
            }
            return;
        }
        switch (kind) {
            case "show":
                requestShowSoftInput();
                break;
            case "hide":
                if (mInputMethodManager != null) {
                    try {
                        mInputMethodManager.hideSoftInputFromWindow(
                                mHostView.getWindowToken(), 0);
                    } catch (Throwable ignored) {
                    }
                }
                break;
            case "restart":
                requestEditorSync(true);
                break;
            case "created":
                requestEditorSync(false);
                break;
            case "state":
                applyState(data);
                break;
            default:
                break;
        }
    }

    private void requestShowSoftInput() {
        final long generation = mDocumentGeneration;
        mChannel.queryEditor(new RemotePageChannel.RemotePageCallback() {
            @Override
            public void onResult(@Nullable Map<String, Object> result,
                                 @Nullable String error) {
                if (mDisposed) {
                    return;
                }
                long responseGeneration = generationOf(result, generation);
                if (responseGeneration < mDocumentGeneration) {
                    return;
                }
                adoptDocumentGeneration(responseGeneration);
                if (error != null) {
                    Log.w(TAG, "CEM remote page editor query failed: " + error);
                    return;
                }
                if (result != null) {
                    applyEditor(result);
                }
                if (mEditable && mHostView.hasWindowFocus()
                        && mInputMethodManager != null) {
                    // Accessibility click (TalkBack) focuses the page editor
                    // without a touch, so nothing has focused the host view.
                    // The InputConnection the IME binds to belongs to the
                    // focused view; request focus before asking for the IME.
                    mHostView.requestFocus();
                    // Force the framework to (re)create the host connection
                    // now that the editor snapshot is applied; a connection
                    // requested before this snapshot would have been refused.
                    mInputMethodManager.restartInput(mHostView);
                    mInputMethodManager.showSoftInput(mHostView, 0);
                    Log.i(TAG, "CEM remote page IME shown: page=" + mPageId
                            + " inputType=" + mInputType
                            + " sel=" + mMirror.selectionStart()
                            + ".." + mMirror.selectionEnd());
                }
            }
        });
    }

    private void requestEditorSync(boolean restartInput) {
        final long generation = mDocumentGeneration;
        mChannel.queryEditor(new RemotePageChannel.RemotePageCallback() {
            @Override
            public void onResult(@Nullable Map<String, Object> result,
                                 @Nullable String error) {
                if (mDisposed) {
                    return;
                }
                long responseGeneration = generationOf(result, generation);
                if (responseGeneration < mDocumentGeneration) {
                    return;
                }
                adoptDocumentGeneration(responseGeneration);
                if (error != null) {
                    Log.w(TAG, "CEM remote page editor sync failed: " + error);
                    return;
                }
                if (result != null) {
                    applyEditor(result);
                }
                if (restartInput && mEditable && mInputMethodManager != null) {
                    mInputMethodManager.restartInput(mHostView);
                }
            }
        });
    }

    private void scheduleResync() {
        if (mResyncScheduled || mDisposed) {
            return;
        }
        mResyncScheduled = true;
        final long generation = mDocumentGeneration;
        mChannel.queryEditor(new RemotePageChannel.RemotePageCallback() {
            @Override
            public void onResult(@Nullable Map<String, Object> result,
                                 @Nullable String error) {
                mResyncScheduled = false;
                if (mDisposed) {
                    return;
                }
                long responseGeneration = generationOf(result, generation);
                if (responseGeneration < mDocumentGeneration
                        || error != null || result == null) {
                    return;
                }
                adoptDocumentGeneration(responseGeneration);
                applyEditor(result);
            }
        });
    }

    private void applyEditor(@NonNull Map<String, Object> result) {
        mEditable = Boolean.TRUE.equals(result.get("editable"));
        mInputType = intValue(result.get("input_type"), mInputType);
        mImeOptions = intValue(result.get("ime_options"), mImeOptions);
        Object hint = result.get("hint");
        mHintText = hint instanceof String && !((String) hint).isEmpty()
                ? (String) hint : null;
        mMirror = RemoteTextMirror.from(result);
        mAcceptEvents = true;
        if (!mEditable) {
            closeInputConnection();
        }
    }

    private void applyState(@NonNull Map<String, Object> state) {
        RemoteTextMirror mirror = mMirror;
        if (mirror == null) {
            mirror = new RemoteTextMirror();
            mMirror = mirror;
        }
        int oldComposingStart = mMirror == null ? -1 : mMirror.composingStart();
        int oldComposingEnd = mMirror == null ? -1 : mMirror.composingEnd();
        if (!mirror.apply(state)) {
            return;
        }
        if (mirror.composingStart() != oldComposingStart
                || mirror.composingEnd() != oldComposingEnd) {
            Log.i(TAG, "CEM remote page composition: page=" + mPageId
                    + " " + oldComposingStart + ".." + oldComposingEnd
                    + " -> " + mirror.composingStart() + ".."
                    + mirror.composingEnd());
        }
        mEditable = mirror.editable();
        if (!mirror.editable() || mInputType == 0) {
            // Some consumers only need selection sync; input type is filled by
            // the next editor snapshot.
        }
        if (mInputMethodManager != null) {
            try {
                mInputMethodManager.updateSelection(mHostView,
                        mirror.selectionStart(), mirror.selectionEnd(),
                        mirror.composingStart(), mirror.composingEnd());
            } catch (Throwable t) {
                Log.d(TAG, "CEM remote page updateSelection failed: " + t);
            }
        }
    }

    // ------------------------------------------------------------------
    // Selection ActionMode
    // ------------------------------------------------------------------

    /**
     * Long-press entry point. The renderer selects text on its own; ask the
     * page's real selection state shortly after the press instead of guessing
     * of a selection exists, then show the platform menu only when there is
     * one (or the focused node is an editor, where Paste matters).
     */
    void onLongPress() {
        if (mDisposed) {
            return;
        }
        final long generation = mDocumentGeneration;
        mMainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (mDisposed || generation != mDocumentGeneration) {
                    return;
                }
                mChannel.selectionState(new RemotePageChannel.RemotePageCallback() {
                    @Override
                    public void onResult(@Nullable Map<String, Object> result,
                                         @Nullable String error) {
                        if (mDisposed) {
                            return;
                        }
                        long responseGeneration = generationOf(result, generation);
                        if (responseGeneration < mDocumentGeneration
                                || error != null) {
                            return;
                        }
                        adoptDocumentGeneration(responseGeneration);
                        if (result != null) {
                            // The long press reads the live state from the
                            // runtime; use it for the menu contents too instead
                            // of the last editor snapshot, which may predate
                            // this document.
                            mEditable = Boolean.TRUE.equals(result.get("editable"));
                        }
                        if (result != null
                                && (Boolean.TRUE.equals(result.get("has_selection"))
                                || mEditable)) {
                            Object selected = result.get("text");
                            Log.i(TAG, "CEM remote page selection ready: page="
                                    + mPageId + " has="
                                    + Boolean.TRUE.equals(result.get("has_selection"))
                                    + " editable=" + mEditable
                                    + " chars=" + (selected instanceof String
                                    ? ((String) selected).length() : 0));
                            showSelectionActionMode();
                        }
                    }
                });
            }
        }, 120);
    }

    void showSelectionActionMode() {
        if (mDisposed || mActionMode != null) {
            return;
        }
        ActionMode.Callback callback = new ActionMode.Callback() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                menu.add(Menu.NONE, MENU_SELECT_ALL, 0, android.R.string.selectAll);
                if (mEditable) {
                    menu.add(Menu.NONE, MENU_CUT, 1, android.R.string.cut);
                }
                menu.add(Menu.NONE, MENU_COPY, 2, android.R.string.copy);
                if (mEditable) {
                    menu.add(Menu.NONE, MENU_PASTE, 3, android.R.string.paste);
                }
                // The platform floating toolbar may move items that do not
                // fit into its overflow; the menu itself always carries the
                // real editing actions, which is what this line records.
                Log.i(TAG, "CEM remote page ActionMode menu: "
                        + (mEditable ? "selectAll,cut,copy,paste"
                        : "selectAll,copy") + " page=" + mPageId);
                return true;
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                return false;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                int id = item.getItemId();
                mode.finish();
                if (id == MENU_SELECT_ALL) {
                    return runEditingCommand("select_all");
                }
                if (id == MENU_CUT) {
                    return runEditingCommand("cut");
                }
                if (id == MENU_COPY) {
                    return runEditingCommand("copy");
                }
                if (id == MENU_PASTE) {
                    return runEditingCommand("paste");
                }
                return false;
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
                if (mActionMode == mode) {
                    mActionMode = null;
                }
            }
        };
        ActionMode mode = null;
        try {
            if (mHostView.isAttachedToWindow()) {
                mode = mHostView.startActionMode(callback, ActionMode.TYPE_FLOATING);
            }
        } catch (Throwable t) {
            Log.d(TAG, "CEM remote page view ActionMode unavailable: " + t);
        }
        if (mode == null && mActivity != null && !mActivity.isFinishing()) {
            try {
                mode = mActivity.startActionMode(callback, ActionMode.TYPE_FLOATING);
            } catch (Throwable t) {
                Log.w(TAG, "CEM remote page ActionMode unavailable: " + t);
            }
        }
        mActionMode = mode;
    }

    private void cancelActionMode() {
        ActionMode mode = mActionMode;
        mActionMode = null;
        if (mode != null) {
            try {
                mode.finish();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Accessibility
    // ------------------------------------------------------------------

    private void installAccessibilityDelegate() {
        mAccessibilityDelegate = new View.AccessibilityDelegate() {
            @Override
            public AccessibilityNodeProvider getAccessibilityNodeProvider(View host) {
                return mAccessibilityProvider.provider();
            }
        };
        try {
            mHostView.setAccessibilityDelegate(mAccessibilityDelegate);
        } catch (Throwable t) {
            Log.w(TAG, "CEM remote page accessibility delegate failed: " + t);
        }
    }

    void sendAccessibilityContentChanged() {
        try {
            // A generic window change invalidates the host alone. The cached
            // virtual descendants must also be refreshed after a page edit.
            android.view.accessibility.AccessibilityEvent event =
                    android.view.accessibility.AccessibilityEvent.obtain(
                            android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
            event.setContentChangeTypes(
                    android.view.accessibility.AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE);
            mHostView.sendAccessibilityEventUnchecked(event);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Announces a focus change on one real AX node. TalkBack focuses virtual
     * nodes through events that name the node id; forwarding only the toggle
     * to the runtime provider without the event would leave the service's
     * focus out of sync with the tree.
     */
    void sendAccessibilityNodeEvent(int eventType, int nodeId,
                                     @Nullable CharSequence className) {
        try {
            android.view.accessibility.AccessibilityEvent event =
                    android.view.accessibility.AccessibilityEvent.obtain(eventType);
            event.setPackageName(mHostView.getContext().getPackageName());
            if (className != null) {
                event.setClassName(className);
            }
            event.setSource(mHostView, nodeId);
            android.view.ViewParent parent = mHostView.getParent();
            if (parent != null) {
                parent.requestSendAccessibilityEvent(mHostView, event);
            } else {
                event.recycle();
            }
        } catch (Throwable t) {
            Log.d(TAG, "CEM remote page accessibility event failed: " + t);
        }
    }

    // ------------------------------------------------------------------
    // Static routing
    // ------------------------------------------------------------------

    /** Called from the IPC reader thread for every page interaction event. */
    static void onRuntimeInteraction(IpcPeer peer, @NonNull Map<String, Object> data) {
        Object pageId = data.get("popup_id");
        if (!(pageId instanceof String) || ((String) pageId).isEmpty()) {
            return;
        }
        for (RemotePageBridge bridge : BRIDGES) {
            if (bridge.mOwner == peer) bridge.maybeInteraction((String) pageId, data);
        }
    }

    /** Called from the IPC reader thread for committed page navigations. */
    static void onRuntimeNavigation(IpcPeer peer, @NonNull String pageId, boolean sameDocument,
                                    long documentGeneration) {
        if (sameDocument) {
            return;
        }
        for (RemotePageBridge bridge : BRIDGES) {
            if (bridge.mOwner == peer) bridge.maybeDocumentChanged(pageId, documentGeneration);
        }
    }

    // ------------------------------------------------------------------

    private static @Nullable Activity activityFrom(@NonNull Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            current = ((ContextWrapper) current).getBaseContext();
        }
        return null;
    }

    private static int intValue(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }
}
