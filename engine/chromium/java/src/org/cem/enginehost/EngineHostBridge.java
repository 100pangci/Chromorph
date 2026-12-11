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

    /**
     * Runs one storage request through the real StorageFrontend.
     *
     * <p>{@code request} is a JSON object with {@code op} (get/set/remove/
     * keys), {@code id}, and optionally {@code keys} or {@code values}. The
     * answer is immediate ({@code pending}); the terminal result appears in
     * {@link #status()} under {@code last_operation}, like an install.
     */
    static String storage(String request) {
        return EngineHostBridgeJni.get().storage(request);
    }

    /**
     * Reads the real manifest action of an extension or dispatches an
     * {@code action.onClicked} event through the extension event router.
     *
     * <p>{@code request} is a JSON object with {@code op} ({@code get} or
     * {@code click}) and {@code id}; the answer is immediate because both
     * operations read or signal UI-thread state.
     */
    static String action(String request) {
        return EngineHostBridgeJni.get().action(request);
    }

    /**
     * Dispatches one extension event through the real upstream EventRouter.
     *
     * <p>{@code request} is a JSON object with {@code id}, {@code event} (an
     * API event name such as {@code tabs.onActivated}) and an optional
     * {@code args} array. The reply reports whether a listener was registered
     * when the event was dispatched.
     */
    static String dispatchEvent(String request) {
        return EngineHostBridgeJni.get().dispatchEvent(request);
    }

    /**
     * Evaluates a request against the extension's real DNR static rulesets.
     *
     * <p>{@code request} is a JSON object with {@code id}, {@code url} and
     * optional {@code type}, {@code method}, {@code initiator} and
     * {@code top_origin}. {@code NO_RULESETS} means the ruleset has not
     * finished loading yet and the call may be retried.
     */
    static String dnrEvaluate(String request) {
        return EngineHostBridgeJni.get().dnrEvaluate(request);
    }

    /**
     * Fans one host-observed event out to every enabled listener.
     *
     * <p>{@code request} is a JSON object with {@code event} and optional
     * {@code args}. The loader uses this to deliver real Chrome tab events;
     * each extension that registered a listener is woken exactly as
     * EventRouter would wake it, and the reply names the extensions that
     * received the event.
     */
    static String broadcastEvent(String request) {
        return EngineHostBridgeJni.get().broadcastEvent(request);
    }

    /**
     * Delivers one external message to an extension and waits for its answer.
     *
     * <p>{@code request} is a JSON object with {@code id} and {@code message}
     * (raw JSON text). The engine opens a real upstream `MessageService`
     * channel as a native messaging endpoint, so the worker receives
     * {@code runtime.onMessageExternal}; a worker that calls
     * {@code sendResponse} produces the reply returned here. Blocks the
     * calling thread (the UI thread) for at most {@code timeout_ms}.
     */
    static String runtimeMessage(String request) {
        return EngineHostBridgeJni.get().runtimeMessage(request);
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

        @JniType("std::string")
        String storage(@JniType("std::string") String request);

        @JniType("std::string")
        String action(@JniType("std::string") String request);

        @JniType("std::string")
        String dispatchEvent(@JniType("std::string") String request);

        @JniType("std::string")
        String dnrEvaluate(@JniType("std::string") String request);

        @JniType("std::string")
        String broadcastEvent(@JniType("std::string") String request);

        @JniType("std::string")
        String runtimeMessage(@JniType("std::string") String request);

        void shutdown();
    }
}
