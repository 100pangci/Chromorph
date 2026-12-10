// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import android.content.Context;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Chooses the engine runtime this host APK actually embeds.
 *
 * <p>The transport shell is compiled by a plain javac build that has no
 * Chromium classes; the native host is a full Chromium APK whose Java sources
 * include {@link NativeEngineRuntime} and its JNI bridge. The two builds share
 * every other class, so the seam is selected at runtime by the presence of the
 * native runtime class rather than by a compile-time flag:
 *
 * <ul>
 *   <li>class present: the native runtime is used. It starts the real browser
 *       process and answers extension requests from the real registry;
 *   <li>class absent: {@link AbsentEngineRuntime} reports the exact gap. This
 *       is the transport-only build, kept deliberately for negative testing of
 *       the IPC path. It is never selected when the native class exists.
 * </ul>
 *
 * <p>Reflection is confined to this one factory. No engine behaviour is
 * simulated here: a missing native class means the host really cannot serve
 * extension requests, and a native class that fails to start reports FAILED
 * through the same {@link EngineRuntime} contract instead of being replaced by
 * an optimistic stub.
 */
public final class EngineRuntimeFactory {

    private static final String TAG = "CEMEngine";

    private static final String NATIVE_RUNTIME_CLASS =
            "org.cem.enginehost.NativeEngineRuntime";

    private EngineRuntimeFactory() {}

    public static EngineRuntime create(Context context) {
        try {
            Class<?> nativeClass = Class.forName(NATIVE_RUNTIME_CLASS);
            Method create = nativeClass.getMethod("create", Context.class);
            Object runtime = create.invoke(null, context);
            if (runtime instanceof EngineRuntime) {
                Log.i(TAG, "CEM engine runtime: " + nativeClass.getName());
                return (EngineRuntime) runtime;
            }
            Log.e(TAG, "CEM native runtime class does not implement EngineRuntime");
        } catch (ClassNotFoundException e) {
            // Expected for the transport-only shell.
            Log.i(TAG, "CEM native runtime class not present in this host APK");
        } catch (Throwable t) {
            // A native host whose runtime cannot even be constructed must not
            // be downgraded to "absent": the failure is a real engine failure.
            Log.e(TAG, "CEM native runtime could not be created", t);
            return AbsentEngineRuntime.withReason(
                    "native runtime creation failed: " + t.getClass().getSimpleName()
                            + ": " + t.getMessage());
        }
        return AbsentEngineRuntime.detect(context);
    }
}
