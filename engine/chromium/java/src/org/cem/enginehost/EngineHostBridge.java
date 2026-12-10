// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import org.jni_zero.JniType;
import org.jni_zero.NativeMethods;

import org.chromium.chrome.browser.profiles.Profile;

/**
 * JNI bridge to the embedded Chromium extension runtime.
 *
 * <p>This class only exists in the native engine host build: it is compiled
 * against Chromium's Java classes and linked to the Chromium browser library.
 * The transport shell does not contain it, so its presence is what
 * {@link EngineRuntimeFactory} uses to select the real runtime.
 *
 * <p>Every method must be called on the UI thread. The C++ side reads and
 * mutates the extension registry, which is a UI-thread object; the Java caller
 * schedules calls accordingly and blocks its own worker thread, never the UI
 * thread, while waiting for a reply.
 *
 * <p>Results are JSON strings so the wire representation is identical to the
 * one the IPC protocol already uses; nothing is projected into a fixed Java
 * shape that would have to be kept in sync with the native state.
 */
public final class EngineHostBridge {

    private EngineHostBridge() {}

    /** Binds the runtime to the regular profile created by browser startup. */
    static String attach(Profile profile) {
        return EngineHostBridgeJni.get().attach(profile);
    }

    /** Browser-process and extension-system runtime state. */
    static String status() {
        return EngineHostBridgeJni.get().status();
    }

    /** Every installed extension (enabled, disabled, terminated, blocked). */
    static String listExtensions() {
        return EngineHostBridgeJni.get().listExtensions();
    }

    /** One extension by id, or a typed NOT_FOUND result. */
    static String getExtension(String id) {
        return EngineHostBridgeJni.get().getExtension(id);
    }

    /**
     * Installs an unpacked extension from a directory inside this app's data.
     *
     * <p>The directory must already contain a manifest.json and must stay in
     * place: Chromium's unpacked installer records the path and reloads the
     * extension from it, it does not copy the files. Completion is
     * asynchronous; the result appears in {@link #status()} under
     * {@code last_operation} and in the registry itself.
     */
    static String installUnpacked(String path) {
        return EngineHostBridgeJni.get().installUnpacked(path);
    }

    /** Uninstalls an installed extension through the real registrar. */
    static String uninstall(String id) {
        return EngineHostBridgeJni.get().uninstall(id);
    }

    /** Enables or disables an installed extension through the registrar. */
    static String setEnabled(String id, boolean enabled) {
        return EngineHostBridgeJni.get().setEnabled(id, enabled);
    }

    /** Reloads an installed extension from its recorded path. */
    static String reload(String id) {
        return EngineHostBridgeJni.get().reload(id);
    }

    /**
     * Reloads every unpacked extension this engine installed in an earlier
     * process, from the record it keeps inside the profile.
     *
     * <p>Chromium does not restore IPC-installed unpacked extensions by
     * itself. The call is asynchronous; {@link #status()} reports
     * {@code unpacked_restores_in_progress} until every reload finished.
     */
    static String restoreUnpacked() {
        return EngineHostBridgeJni.get().restoreUnpacked();
    }

    /** Detaches the runtime; the profile itself is owned by the browser. */
    static void shutdown() {
        EngineHostBridgeJni.get().shutdown();
    }

    @NativeMethods
    interface Natives {
        @JniType("std::string")
        String attach(@JniType("Profile*") Profile profile);

        @JniType("std::string")
        String status();

        @JniType("std::string")
        String listExtensions();

        @JniType("std::string")
        String getExtension(@JniType("std::string") String id);

        @JniType("std::string")
        String installUnpacked(@JniType("std::string") String path);

        @JniType("std::string")
        String uninstall(@JniType("std::string") String id);

        @JniType("std::string")
        String setEnabled(@JniType("std::string") String id, boolean enabled);

        @JniType("std::string")
        String reload(@JniType("std::string") String id);

        @JniType("std::string")
        String restoreUnpacked();

        void shutdown();
    }
}
