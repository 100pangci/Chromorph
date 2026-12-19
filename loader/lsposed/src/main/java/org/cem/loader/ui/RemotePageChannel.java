// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.engine.HostAttachment;
import org.cem.loader.ipc.IpcPeer;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded request channel for one remote page's interaction ops.
 *
 * <p>There is exactly one interaction request in flight per page. That is the
 * backpressure mechanism: the runtime executes IME commands against a real
 * {@code InputConnection} in order, so the loader must not flood it with
 * composing updates. Pending composing changes coalesce (the newest replaces
 * the previous unsent one), the queue is capped, and a burst that would exceed
 * the cap fails the offending op explicitly instead of growing without bound.
 *
 * <p>Callbacks run on the main thread, in request order.
 */
final class RemotePageChannel {

    private static final String TAG = "CEM";
    private static final int MAX_QUEUED = 24;

    private static final class Pending {
        final Map<String, Object> op;
        final RemotePageCallback callback;

        Pending(Map<String, Object> op, RemotePageCallback callback) {
            this.op = op;
            this.callback = callback;
        }
    }

    /** Dropped requests are reported after the channel lock is released. */
    private static void fail(@Nullable String detail,
                             @NonNull RemotePageCallback callback) {
        callback.onResult(null, detail);
    }

    /** Receives the runtime response on the main thread. */
    interface RemotePageCallback {
        void onResult(@Nullable Map<String, Object> result, @Nullable String error);
    }

    private final ExtensionsDataSource mSource;
    private final String mCapability;
    private final String mPageId;
    private final IpcPeer mOwner;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ArrayDeque<Pending> mQueue = new ArrayDeque<>();
    private boolean mDraining;
    private boolean mDisposed;

    private final Runnable mDrainTask = new Runnable() {
        @Override
        public void run() {
            drain();
        }
    };

    RemotePageChannel(@NonNull ExtensionsDataSource source, @NonNull String capability,
                      @NonNull String pageId, IpcPeer owner) {
        mOwner = owner;
        mSource = source;
        mCapability = capability;
        mPageId = pageId;
    }

    @NonNull
    String pageId() {
        return mPageId;
    }

    /** Refreshes the editable node's type/options/text/selection. */
    void queryEditor(@NonNull RemotePageCallback callback) {
        enqueue("ime_editor", callback);
    }

    /**
     * Sends one InputConnection operation (already wrapped as ime_command).
     * Returns whether the request was accepted into the queue; a rejected
     * edit is answered through the callback as an error and must be reported
     * to the IME as a failed operation, never as success.
     */
    boolean imeCommand(@NonNull Map<String, Object> op,
                       @NonNull RemotePageCallback callback) {
        return enqueue(new LinkedHashMap<>(op), callback);
    }

    /** Reads the real selection state (SelectionPopupControllerImpl). */
    void selectionState(@NonNull RemotePageCallback callback) {
        enqueue("selection_state", callback);
    }

    /** Runs one platform editing command (copy/cut/paste/selectAll). */
    boolean editingCommand(@NonNull String command, long documentGeneration,
                           @NonNull RemotePageCallback callback) {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "editing_command");
        op.put("command", command);
        op.put("document_generation", documentGeneration);
        return enqueue(op, callback);
    }

    void accessibilitySnapshot(int maxNodes, @NonNull RemotePageCallback callback) {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "a11y_snapshot");
        op.put("max_nodes", maxNodes);
        enqueue(op, callback);
    }

    void accessibilityAction(int nodeId, int action, @Nullable Map<String, Object> args,
                             long documentGeneration,
                             @NonNull RemotePageCallback callback) {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "a11y_action");
        op.put("node_id", nodeId);
        op.put("action", action);
        op.put("document_generation", documentGeneration);
        if (args != null) {
            op.putAll(args);
        }
        enqueue(op, callback);
    }

    /**
     * Drops queued state that belongs to a document that no longer exists.
     * Called on a commit that is not the same document; the in-flight request
     * is allowed to finish and its answer is ignored by the bridge's document
     * generation check.
     */
    void reset() {
        ArrayDeque<Pending> dropped;
        synchronized (this) {
            dropped = new ArrayDeque<>(mQueue);
            mQueue.clear();
        }
        for (Pending pending : dropped) {
            fail("remote page document changed", pending.callback);
        }
    }

    void dispose() {
        ArrayDeque<Pending> drained;
        synchronized (this) {
            if (mDisposed) {
                return;
            }
            mDisposed = true;
            drained = new ArrayDeque<>(mQueue);
            mQueue.clear();
        }
        mMainHandler.removeCallbacks(mDrainTask);
        for (Pending pending : drained) {
            fail("remote page closed", pending.callback);
        }
    }

    // ------------------------------------------------------------------

    private void enqueue(@NonNull String kind, @NonNull RemotePageCallback callback) {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", kind);
        enqueue(op, callback);
    }

    /**
     * @return true when the request was accepted (including the case where a
     *     previously queued composing update was coalesced away), false when
     *     it was rejected because the channel is closed or its bounded queue
     *     is full.
     */
    private boolean enqueue(@NonNull Map<String, Object> op,
                            @NonNull RemotePageCallback callback) {
        boolean startDrain = false;
        String failure = null;
        Pending coalesced = null;
        Pending dropped = null;
        synchronized (this) {
            if (mDisposed || mOwner == null || mOwner != HostAttachment.peer()) {
                failure = "remote page closed";
            } else {
                if (isComposingUpdate(op)) {
                    Pending last = mQueue.peekLast();
                    if (last != null && isComposingUpdate(last.op)) {
                        coalesced = mQueue.removeLast();
                    }
                }
                if (mQueue.size() >= MAX_QUEUED) {
                    dropped = dropOldestComposing();
                    if (dropped == null) {
                        Log.w(TAG, "CEM page interaction queue full; rejecting "
                                + describe(op));
                        failure = "page interaction queue full";
                    }
                }
                if (failure == null) {
                    mQueue.addLast(new Pending(op, callback));
                    startDrain = !mDraining;
                    if (startDrain) {
                        mDraining = true;
                    }
                }
            }
        }
        // Every removed request is answered — with a null result and no error,
        // which callers treat as "superseded", never as a failure worth a
        // resync. The callbacks run outside the lock, as everywhere else.
        if (coalesced != null) {
            coalesced.callback.onResult(null, null);
        }
        if (dropped != null) {
            dropped.callback.onResult(null, null);
        }
        if (failure != null) {
            fail(failure, callback);
            return false;
        }
        if (startDrain) {
            drain();
        }
        return true;
    }

    private void drain() {
        final Pending next;
        synchronized (this) {
            if (mDisposed) {
                mDraining = false;
                return;
            }
            next = mQueue.pollFirst();
            if (next == null) {
                mDraining = false;
                return;
            }
        }
        if (mOwner == null || mOwner != HostAttachment.peer()) {
            dispose();
            fail("engine session changed", next.callback);
            return;
        }
        mSource.remotePageRequest(mCapability, mPageId, next.op,
                new ExtensionsDataSource.RemotePageCallback() {
                    @Override
                    public void onResult(Map<String, Object> result, String error) {
                        if (mOwner != HostAttachment.peer()) {
                            dispose();
                            fail("engine session changed", next.callback);
                            return;
                        }
                        next.callback.onResult(result, error);
                        // The next request starts on a fresh main-loop turn so
                        // a synchronous callback cannot recurse the queue.
                        mMainHandler.post(mDrainTask);
                    }
                });
    }

    private @Nullable Pending dropOldestComposing() {
        for (Pending pending : mQueue) {
            if (isComposingUpdate(pending.op)) {
                mQueue.remove(pending);
                return pending;
            }
        }
        return null;
    }

    /**
     * Compose updates carry their real operation in {@code ime_op}; the wire
     * {@code op} is the shared {@code ime_command} wrapper the runtime
     * dispatches on.
     */
    private static boolean isComposingUpdate(@NonNull Map<String, Object> op) {
        return "set_composing_text".equals(op.get("ime_op"));
    }

    private static String describe(@NonNull Map<String, Object> op) {
        return op.get("ime_op") instanceof String
                ? (String) op.get("ime_op") : String.valueOf(op.get("op"));
    }
}
