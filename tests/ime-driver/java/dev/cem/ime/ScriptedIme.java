// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.cem.ime;

import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;

/**
 * Test-only platform IME that executes scripted editing commands against the
 * focused client.
 *
 * <p>The acceptance run uses it to exercise the host's real
 * {@code InputConnection} through the Android input-method framework instead
 * of injecting characters into the page or synthesizing a key stream. Every
 * command is applied by the platform to whatever connection the focused field
 * created; the IME has no view, so it cannot be confused with a UI substitute.
 */
public final class ScriptedIme extends InputMethodService {

    static final String TAG = "CEMIME";

    private static volatile ScriptedIme sInstance;

    private final Handler mHandler = new Handler(Looper.getMainLooper());

    static ScriptedIme instance() {
        return sInstance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        Log.i(TAG, "CEMIME service created");
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "CEMIME service destroyed");
        if (sInstance == this) {
            sInstance = null;
        }
        super.onDestroy();
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        InputConnection connection = getCurrentInputConnection();
        String pkg = attribute == null ? "" : String.valueOf(attribute.packageName);
        int inputType = attribute == null ? 0 : attribute.inputType;
        int imeOptions = attribute == null ? 0 : attribute.imeOptions;
        CharSequence hint = attribute == null ? null : attribute.hintText;
        Log.i(TAG, "CEMIME startInput restarting=" + restarting
                + " pkg=" + pkg
                + " inputType=0x" + Integer.toHexString(inputType)
                + " imeOptions=0x" + Integer.toHexString(imeOptions)
                + " hint=" + (hint == null ? "" : hint)
                + " ic=" + (connection != null));
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        Log.i(TAG, "CEMIME startInputView restarting=" + restarting
                + " inputType=0x"
                + Integer.toHexString(info == null ? 0 : info.inputType));
    }

    @Override
    public void onFinishInput() {
        Log.i(TAG, "CEMIME finishInput");
        super.onFinishInput();
    }

    /** Executes one command broadcast on the IME's main thread. */
    void execute(final String command, final String text, final int start,
                 final int end, final int before, final int after,
                 final int action, final int keyCode) {
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                runCommand(command, text, start, end, before, after,
                        action, keyCode);
            }
        });
    }

    private void runCommand(String command, String text, int start, int end,
                            int before, int after, int action, int keyCode) {
        InputConnection connection = getCurrentInputConnection();
        if (connection == null) {
            Log.i(TAG, "CEMIME exec cmd=" + command + " ok=false reason=no-connection");
            return;
        }
        boolean ok;
        try {
            switch (command) {
                case "commit": {
                    CharSequence value = text == null ? "" : text;
                    ok = connection.commitText(value, 1);
                    break;
                }
                case "composing": {
                    CharSequence value = text == null ? "" : text;
                    ok = connection.setComposingText(value, 1);
                    break;
                }
                case "finish_composing":
                    ok = connection.finishComposingText();
                    break;
                case "set_composing_region":
                    ok = connection.setComposingRegion(start, end);
                    break;
                case "delete":
                    ok = connection.deleteSurroundingText(before, after);
                    break;
                case "delete_codepoints":
                    ok = connection.deleteSurroundingTextInCodePoints(before, after);
                    break;
                case "set_selection":
                    ok = connection.setSelection(start, end);
                    break;
                case "context_menu": {
                    // Android's InputConnection contract for the IME's own
                    // text-action menu; the host maps these ids to Chromium's
                    // WebContentsImpl editing commands.
                    int id;
                    if ("selectAll".equals(text)) {
                        id = android.R.id.selectAll;
                    } else if ("cut".equals(text)) {
                        id = android.R.id.cut;
                    } else if ("copy".equals(text)) {
                        id = android.R.id.copy;
                    } else if ("paste".equals(text)) {
                        id = android.R.id.paste;
                    } else {
                        Log.i(TAG, "CEMIME exec cmd=context_menu ok=false"
                                + " reason=unknown-action " + text);
                        return;
                    }
                    ok = connection.performContextMenuAction(id);
                    break;
                }
                case "editor_action":
                    ok = connection.performEditorAction(action);
                    break;
                case "send_key": {
                    long now = android.os.SystemClock.uptimeMillis();
                    boolean down = connection.sendKeyEvent(
                            new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0));
                    boolean up = connection.sendKeyEvent(
                            new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, 0));
                    ok = down && up;
                    break;
                }
                case "begin_batch":
                    ok = connection.beginBatchEdit();
                    break;
                case "end_batch":
                    ok = connection.endBatchEdit();
                    break;
                case "cursor_updates":
                    ok = connection.requestCursorUpdates(
                            InputConnection.CURSOR_UPDATE_IMMEDIATE
                                    | InputConnection.CURSOR_UPDATE_MONITOR);
                    break;
                case "state":
                    ok = true;
                    break;
                default:
                    Log.i(TAG, "CEMIME exec cmd=" + command
                            + " ok=false reason=unknown-command");
                    return;
            }
        } catch (Throwable t) {
            Log.i(TAG, "CEMIME exec cmd=" + command + " ok=false error=" + t);
            return;
        }
        String state = describe(connection);
        Log.i(TAG, "CEMIME exec cmd=" + command
                + (text == null || text.isEmpty() ? "" : " text=" + text)
                + " ok=" + ok + " " + state);
    }

    /** Reports what the client's connection answers right after the edit. */
    private static String describe(InputConnection connection) {
        String before = "";
        String selected = "";
        String after = "";
        int selStart = -1;
        int selEnd = -1;
        try {
            CharSequence value = connection.getTextBeforeCursor(256, 0);
            before = value == null ? "" : value.toString();
            value = connection.getSelectedText(0);
            selected = value == null ? "" : value.toString();
            value = connection.getTextAfterCursor(256, 0);
            after = value == null ? "" : value.toString();
            ExtractedText extracted = connection.getExtractedText(
                    new ExtractedTextRequest(), 0);
            if (extracted != null) {
                selStart = extracted.selectionStart;
                selEnd = extracted.selectionEnd;
            }
        } catch (Throwable t) {
            return "state=unavailable error=" + t;
        }
        StringBuilder out = new StringBuilder("before=").append(quote(before));
        if (!selected.isEmpty()) {
            out.append(" selected=").append(quote(selected));
        }
        if (!after.isEmpty()) {
            out.append(" after=").append(quote(after));
        }
        out.append(" sel=").append(selStart).append("..").append(selEnd);
        return out.toString();
    }

    private static String quote(String value) {
        String bounded = value.length() > 120 ? value.substring(0, 120) : value;
        return "\"" + bounded.replace("\n", "\\n") + "\"";
    }
}
