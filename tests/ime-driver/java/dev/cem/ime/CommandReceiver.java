// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.cem.ime;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Test-only command entry point for {@link ScriptedIme}.
 *
 * <p>Only the acceptance run uses it (exported for {@code adb shell am
 * broadcast}); the package is never part of a production artifact. The
 * receiver only forwards structured editing commands to the currently bound
 * IME instance; it cannot start an activity, read storage or change settings.
 */
public final class CommandReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String command = intent.getStringExtra("cmd");
        if (command == null || command.isEmpty()) {
            Log.i("CEMIME", "CEMIME command missing cmd");
            return;
        }
        if ("chrome_nodes".equals(command)) {
            MenuAccessibilityService service = MenuAccessibilityService.instance();
            if (service != null && isOrderedBroadcast()) {
                String xml = service.chromeNodes();
                byte[] bytes = xml.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (bytes.length <= 128 * 1024) {
                    setResultData(android.util.Base64.encodeToString(
                            bytes, android.util.Base64.NO_WRAP));
                }
            }
            return;
        }
        if ("activate_node".equals(command)) {
            MenuAccessibilityService service = MenuAccessibilityService.instance();
            if (service != null && isOrderedBroadcast()) {
                setResultData(service.activate(intent.getStringExtra("bounds"),
                        intent.getStringExtra("class")) ? "activated" : "unavailable");
            }
            return;
        }
        if ("a11y_click".equals(command)) {
            MenuAccessibilityService service = MenuAccessibilityService.instance();
            if (service == null) {
                Log.i("CEMIME", "CEMIME a11y click dropped: service not connected");
                return;
            }
            Log.i("CEMIME", "CEMIME a11y click request label="
                    + intent.getStringExtra("text") + " ok="
                    + service.click(intent.getStringExtra("text")));
            return;
        }
        if ("a11y_dump".equals(command)) {
            MenuAccessibilityService service = MenuAccessibilityService.instance();
            if (service == null) {
                Log.i("CEMIME", "CEMIME a11y dump dropped: service not connected");
            } else {
                service.dumpWindows();
            }
            return;
        }
        ScriptedIme ime = ScriptedIme.instance();
        if (ime == null) {
            Log.i("CEMIME", "CEMIME command " + command + " dropped: no IME bound");
            return;
        }
        ime.execute(command,
                intent.getStringExtra("text"),
                intent.getIntExtra("start", 0),
                intent.getIntExtra("end", 0),
                intent.getIntExtra("before", 0),
                intent.getIntExtra("after", 0),
                intent.getIntExtra("action", 0),
                intent.getIntExtra("key_code", 0));
    }
}
