// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.text.TextUtils;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.SurroundingText;

import org.cem.loader.annotations.NonNull;

import java.util.Map;

/**
 * Host-side mirror of the runtime page's real text input state.
 *
 * <p>The runtime is authoritative: every snapshot it sends is a query of the
 * page's real {@code ThreadedInputConnection} cache (see
 * {@code RemotePagePeer.textState}). This class only serves the synchronous
 * questions Android's {@code InputConnection} contract must answer on the UI
 * thread (text around the cursor, selected text, extracted text, caps mode).
 * It is a bounded window ({@code MAX_TEXT} on each side), exactly like the
 * window the upstream threaded connection keeps for the IME. Edits are applied
 * optimistically so typing feedback never blocks, then replaced by the next
 * authoritative sequence-stamped snapshot.
 *
 * <p>All access happens on the UI thread.
 */
final class RemoteTextMirror {

    static final int MAX_TEXT = 4096;

    private String text = "";
    private int selectionStart;
    private int selectionEnd;
    private int composingStart = -1;
    private int composingEnd = -1;
    private boolean editable;
    private long sequence;

    static RemoteTextMirror from(@NonNull Map<String, Object> state) {
        RemoteTextMirror mirror = new RemoteTextMirror();
        mirror.apply(state);
        return mirror;
    }

    /**
     * Applies a runtime snapshot if it is sequence-stamped and not older than
     * the current state. A response without a sequence carries no text state
     * (for example an acknowledgement); it must not clear the mirror.
     */
    boolean apply(@NonNull Map<String, Object> state) {
        long seq = longValue(state.get("seq"), -1L);
        if (seq < 0 || seq < sequence) {
            return false;
        }
        String value = stringValue(state.get("text"), "");
        if (value.length() > MAX_TEXT * 3) {
            value = value.substring(0, MAX_TEXT * 3);
        }
        text = value;
        editable = Boolean.TRUE.equals(state.get("editable"));
        selectionStart = clamp(intValue(state.get("sel_start"), 0), 0, text.length());
        selectionEnd = clamp(intValue(state.get("sel_end"), selectionStart),
                0, text.length());
        if (selectionEnd < selectionStart) {
            int swap = selectionStart;
            selectionStart = selectionEnd;
            selectionEnd = swap;
        }
        composingStart = intValue(state.get("comp_start"), -1);
        composingEnd = intValue(state.get("comp_end"), -1);
        if (composingStart >= 0 && composingEnd >= composingStart
                && composingStart <= text.length()) {
            composingStart = clamp(composingStart, 0, text.length());
            composingEnd = clamp(composingEnd, composingStart, text.length());
        } else {
            composingStart = -1;
            composingEnd = -1;
        }
        if (seq >= 0) {
            sequence = seq;
        }
        return true;
    }

    RemoteTextMirror copy() {
        RemoteTextMirror copy = new RemoteTextMirror();
        copy.text = text;
        copy.selectionStart = selectionStart;
        copy.selectionEnd = selectionEnd;
        copy.composingStart = composingStart;
        copy.composingEnd = composingEnd;
        copy.editable = editable;
        copy.sequence = sequence;
        return copy;
    }

    boolean editable() {
        return editable;
    }

    long sequence() {
        return sequence;
    }

    String text() {
        return text;
    }

    int selectionStart() {
        return selectionStart;
    }

    int selectionEnd() {
        return selectionEnd;
    }

    int composingStart() {
        return composingStart;
    }

    int composingEnd() {
        return composingEnd;
    }

    int cursor() {
        return selectionEnd;
    }

    /** Replaces the composing region (or selection) with committed text. */
    void commitText(@NonNull String committed, int newCursorPosition) {
        int start;
        int end;
        if (composingStart >= 0) {
            start = composingStart;
            end = composingEnd;
        } else {
            start = selectionStart;
            end = selectionEnd;
        }
        int insertedAt = replace(start, end, committed);
        int cursor = clamp(insertedAt + committed.length() + newCursorPosition - 1,
                0, text.length());
        selectionStart = cursor;
        selectionEnd = cursor;
        clearComposing();
    }

    /** Replaces the composing region (or selection) and marks the result composing. */
    void setComposingText(@NonNull String composing, int newCursorPosition) {
        int start;
        int end;
        if (composingStart >= 0) {
            start = composingStart;
            end = composingEnd;
        } else {
            start = selectionStart;
            end = selectionEnd;
        }
        int insertedAt = replace(start, end, composing);
        int cursor = clamp(insertedAt + composing.length() + newCursorPosition - 1,
                0, text.length());
        selectionStart = cursor;
        selectionEnd = cursor;
        composingStart = insertedAt;
        composingEnd = insertedAt + composing.length();
    }

    void setComposingRegion(int start, int end) {
        int from = clamp(Math.min(start, end), 0, text.length());
        int to = clamp(Math.max(start, end), 0, text.length());
        composingStart = from;
        composingEnd = to;
    }

    void finishComposing() {
        clearComposing();
    }

    void setSelection(int start, int end) {
        selectionStart = clamp(start, 0, text.length());
        selectionEnd = clamp(end, 0, text.length());
        if (selectionEnd < selectionStart) {
            int swap = selectionStart;
            selectionStart = selectionEnd;
            selectionEnd = swap;
        }
    }

    void deleteSurrounding(int beforeLength, int afterLength) {
        if (selectionStart != selectionEnd) {
            int at = replace(selectionStart, selectionEnd, "");
            selectionStart = at;
            selectionEnd = at;
            clearComposing();
            return;
        }
        int anchor = selectionStart;
        int start = clamp(anchor - Math.max(0, beforeLength), 0, text.length());
        int end = clamp(anchor + Math.max(0, afterLength), 0, text.length());
        if (end < start) {
            end = start;
        }
        int at = replace(start, end, "");
        selectionStart = at;
        selectionEnd = at;
        clearComposing();
    }

    void deleteSurroundingCodePoints(int beforeLength, int afterLength) {
        if (selectionStart != selectionEnd) {
            deleteSurrounding(0, 0);
            return;
        }
        int cursor = selectionStart;
        int beforeCodePoints = Math.min(Math.max(0, beforeLength),
                text.codePointCount(0, cursor));
        int start = text.offsetByCodePoints(cursor, -beforeCodePoints);
        int afterCodePoints = Math.min(Math.max(0, afterLength),
                text.codePointCount(cursor, text.length()));
        int end = text.offsetByCodePoints(cursor, afterCodePoints);
        int at = replace(start, end, "");
        selectionStart = at;
        selectionEnd = at;
        clearComposing();
    }

    @NonNull
    CharSequence textBeforeCursor(int length, int flags) {
        int cursor = cursor();
        int from = Math.max(0, cursor - Math.max(0, length));
        return text.substring(from, cursor);
    }

    @NonNull
    CharSequence textAfterCursor(int length, int flags) {
        int cursor = cursor();
        int to = Math.min(text.length(), cursor + Math.max(0, length));
        return text.substring(cursor, to);
    }

    @NonNull
    CharSequence selectedText() {
        return text.substring(selectionStart, selectionEnd);
    }

    @NonNull
    ExtractedText extractedText(int token) {
        ExtractedText extracted = new ExtractedText();
        // ExtractedText.token has no public setter on this SDK; the IME
        // correlates the answer by the request it just made, and upstream's
        // connection keeps the same contract.
        extracted.startOffset = 0;
        extracted.partialStartOffset = -1;
        extracted.partialEndOffset = -1;
        extracted.selectionStart = selectionStart;
        extracted.selectionEnd = selectionEnd;
        extracted.flags = 0;
        extracted.text = text;
        return extracted;
    }

    @NonNull
    SurroundingText surroundingText(int beforeLength, int afterLength, int flags) {
        int cursor = cursor();
        int from = Math.max(0, cursor - Math.max(0, beforeLength));
        int to = Math.min(text.length(), cursor + Math.max(0, afterLength));
        return new SurroundingText(text.substring(from, to),
                selectionStart - from, selectionEnd - from, from);
    }

    int cursorCapsMode(int reqModes) {
        return TextUtils.getCapsMode(text, cursor(), reqModes);
    }

    // ------------------------------------------------------------------

    private int replace(int start, int end, @NonNull String replacement) {
        int from = clamp(start, 0, text.length());
        int to = clamp(end, 0, text.length());
        if (to < from) {
            int swap = from;
            from = to;
            to = swap;
        }
        text = text.substring(0, from) + replacement + text.substring(to);
        if (text.length() > MAX_TEXT * 3) {
            int overflow = text.length() - MAX_TEXT * 3;
            text = text.substring(overflow);
            from = Math.max(0, from - overflow);
        }
        return from;
    }

    private void clearComposing() {
        composingStart = -1;
        composingEnd = -1;
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    private static String stringValue(Object value, @NonNull String fallback) {
        return value instanceof String ? (String) value : fallback;
    }

    private static int intValue(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static long longValue(Object value, long fallback) {
        return value instanceof Number ? ((Number) value).longValue() : fallback;
    }
}
