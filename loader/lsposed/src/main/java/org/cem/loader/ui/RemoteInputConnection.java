// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.CorrectionInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputContentInfo;
import android.view.inputmethod.SurroundingText;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The real {@link InputConnection} the host IME talks to for a remote page.
 *
 * <p>Every editing call is forwarded, in order, to the runtime page's actual
 * {@code ThreadedInputConnection} (see {@code RemotePagePeer.imeCommand}); the
 * local {@link RemoteTextMirror} only answers the synchronous query methods so
 * Android's IME does not block on IPC. There is no hidden EditText and no
 * per-character synthetic key stream: IMEs edit the page through exactly the
 * operations they would use on an in-process editor.
 */
final class RemoteInputConnection implements InputConnection {

    private final RemotePageBridge mBridge;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private boolean mClosed;

    RemoteInputConnection(@NonNull RemotePageBridge bridge) {
        mBridge = bridge;
    }

    boolean isClosed() {
        return mClosed;
    }

    // ------------------------------------------------------------------
    // Text queries
    // ------------------------------------------------------------------

    @Override
    public @Nullable CharSequence getTextBeforeCursor(int length, int flags) {
        RemoteTextMirror mirror = mBridge.mirror();
        return mirror == null ? null : mirror.textBeforeCursor(length, flags);
    }

    @Override
    public @Nullable CharSequence getTextAfterCursor(int length, int flags) {
        RemoteTextMirror mirror = mBridge.mirror();
        return mirror == null ? null : mirror.textAfterCursor(length, flags);
    }

    @Override
    public @Nullable CharSequence getSelectedText(int flags) {
        RemoteTextMirror mirror = mBridge.mirror();
        return mirror == null ? null : mirror.selectedText();
    }

    @Override
    public @Nullable SurroundingText getSurroundingText(int beforeLength, int afterLength,
                                                        int flags) {
        RemoteTextMirror mirror = mBridge.mirror();
        return mirror == null ? null : mirror.surroundingText(beforeLength, afterLength, flags);
    }

    @Override
    public int getCursorCapsMode(int reqModes) {
        RemoteTextMirror mirror = mBridge.mirror();
        return mirror == null ? 0 : mirror.cursorCapsMode(reqModes);
    }

    @Override
    public @Nullable ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
        RemoteTextMirror mirror = mBridge.mirror();
        if (mirror == null || request == null) {
            return null;
        }
        return mirror.extractedText(request.token);
    }

    // ------------------------------------------------------------------
    // Edits
    // ------------------------------------------------------------------

    @Override
    public boolean commitText(CharSequence text, int newCursorPosition) {
        if (mClosed) {
            return false;
        }
        String committed = text == null ? "" : text.toString();
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "commit_text");
        op.put("text", committed);
        op.put("new_cursor_position", newCursorPosition);
        // The optimistic mirror update is applied only when the runtime
        // accepted the edit; a rejected request must not leave text in the
        // host mirror that the page never received.
        boolean accepted = mBridge.dispatchImeOperation(op);
        if (accepted) {
            RemoteTextMirror mirror = mBridge.mirror();
            if (mirror != null) {
                mirror.commitText(committed, newCursorPosition);
            }
        }
        return accepted;
    }

    @Override
    public boolean setComposingText(CharSequence text, int newCursorPosition) {
        if (mClosed) {
            return false;
        }
        String composing = text == null ? "" : text.toString();
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "set_composing_text");
        op.put("text", composing);
        op.put("new_cursor_position", newCursorPosition);
        boolean accepted = mBridge.dispatchImeOperation(op);
        if (accepted) {
            RemoteTextMirror mirror = mBridge.mirror();
            if (mirror != null) {
                mirror.setComposingText(composing, newCursorPosition);
            }
        }
        return accepted;
    }

    @Override
    public boolean setComposingRegion(int start, int end) {
        if (mClosed) {
            return false;
        }
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "set_composing_region");
        op.put("start", start);
        op.put("end", end);
        boolean accepted = mBridge.dispatchImeOperation(op);
        if (accepted) {
            RemoteTextMirror mirror = mBridge.mirror();
            if (mirror != null) {
                mirror.setComposingRegion(start, end);
            }
        }
        return accepted;
    }

    @Override
    public boolean finishComposingText() {
        if (mClosed) {
            return false;
        }
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "finish_composing");
        boolean accepted = mBridge.dispatchImeOperation(op);
        if (accepted) {
            RemoteTextMirror mirror = mBridge.mirror();
            if (mirror != null) {
                mirror.finishComposing();
            }
        }
        return accepted;
    }

    @Override
    public boolean deleteSurroundingText(int beforeLength, int afterLength) {
        if (mClosed) {
            return false;
        }
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "delete_surrounding");
        op.put("before", beforeLength);
        op.put("after", afterLength);
        boolean accepted = mBridge.dispatchImeOperation(op);
        if (accepted) {
            RemoteTextMirror mirror = mBridge.mirror();
            if (mirror != null) {
                mirror.deleteSurrounding(beforeLength, afterLength);
            }
        }
        return accepted;
    }

    @Override
    public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
        if (mClosed) {
            return false;
        }
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "delete_surrounding_codepoints");
        op.put("before", beforeLength);
        op.put("after", afterLength);
        boolean accepted = mBridge.dispatchImeOperation(op);
        if (accepted) {
            RemoteTextMirror mirror = mBridge.mirror();
            if (mirror != null) {
                mirror.deleteSurroundingCodePoints(beforeLength, afterLength);
            }
        }
        return accepted;
    }

    @Override
    public boolean setSelection(int start, int end) {
        if (mClosed) {
            return false;
        }
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "set_selection");
        op.put("start", start);
        op.put("end", end);
        boolean accepted = mBridge.dispatchImeOperation(op);
        if (accepted) {
            RemoteTextMirror mirror = mBridge.mirror();
            if (mirror != null) {
                mirror.setSelection(start, end);
            }
        }
        return accepted;
    }

    @Override
    public boolean performEditorAction(int editorAction) {
        if (mClosed) {
            return false;
        }
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "editor_action");
        op.put("action", editorAction);
        return mBridge.dispatchImeOperation(op);
    }

    @Override
    public boolean sendKeyEvent(KeyEvent event) {
        if (mClosed || event == null) {
            return false;
        }
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "send_key");
        op.put("action", event.getAction());
        op.put("key_code", event.getKeyCode());
        op.put("meta_state", event.getMetaState());
        return mBridge.dispatchImeOperation(op);
    }

    @Override
    public boolean performContextMenuAction(int id) {
        if (id == android.R.id.selectAll) {
            return mBridge.runEditingCommand("select_all");
        }
        if (id == android.R.id.cut) {
            return mBridge.runEditingCommand("cut");
        }
        if (id == android.R.id.copy) {
            return mBridge.runEditingCommand("copy");
        }
        if (id == android.R.id.paste) {
            return mBridge.runEditingCommand("paste");
        }
        return false;
    }

    @Override
    public boolean beginBatchEdit() {
        if (mClosed) {
            return false;
        }
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "batch_edit_begin");
        return mBridge.dispatchImeOperation(op);
    }

    @Override
    public boolean endBatchEdit() {
        if (mClosed) {
            return false;
        }
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "batch_edit_end");
        return mBridge.dispatchImeOperation(op);
    }

    @Override
    public boolean requestCursorUpdates(int cursorUpdateMode) {
        if (mClosed) {
            return false;
        }
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("op", "request_cursor_updates");
        op.put("mode", cursorUpdateMode);
        return mBridge.dispatchImeOperation(op);
    }

    // ------------------------------------------------------------------
    // Operations the runtime does not expose yet: fail closed.
    // ------------------------------------------------------------------

    @Override
    public boolean commitCompletion(CompletionInfo text) {
        return false;
    }

    @Override
    public boolean commitCorrection(CorrectionInfo correctionInfo) {
        return false;
    }

    @Override
    public boolean commitContent(InputContentInfo inputContentInfo, int flags,
                                 android.os.Bundle opts) {
        return false;
    }

    @Override
    public boolean performPrivateCommand(String action, android.os.Bundle data) {
        return false;
    }

    @Override
    public boolean reportFullscreenMode(boolean enabled) {
        return false;
    }

    @Override
    public boolean clearMetaKeyStates(int states) {
        // Meta key state lives in the renderer; the runtime connection owns
        // it and receives real key events through sendKeyEvent. Claiming the
        // clear locally would fake state we do not hold.
        return false;
    }

    @Override
    public @NonNull Handler getHandler() {
        return mHandler;
    }

    @Override
    public void closeConnection() {
        if (mClosed) {
            return;
        }
        mClosed = true;
        mBridge.onInputConnectionClosed(this);
        // The runtime's real ThreadedInputConnection is owned by
        // ImeAdapterImpl and survives host-side closes (upstream keeps it
        // across focus moves), so no request is sent: the popup/page host's
        // own "close" operation means "destroy this page" and must never be
        // produced by an IME lifecycle callback.
    }
}
