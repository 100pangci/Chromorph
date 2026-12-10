// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

/**
 * Identity constants of the engine host app.
 *
 * <p>These are the values the loader's {@code assets/engine/host.properties}
 * pin must name. They are plain constants, not build-dependent strings, so the
 * pin cannot silently drift from the installed service. The APK signer digest
 * is the one field that is not a constant: it is derived from the signing
 * certificate at build time and written into the generated pin.
 *
 * <p>{@link #ENGINE_BUILD_ID} identifies this host's protocol/build contract.
 * It is not a Chromium engine build: until a native extension runtime is
 * embedded behind {@link EngineRuntime}, the host advertises only transport
 * health and reports every extension capability as unsupported. Replacing the
 * runtime must also change this id, because a pin that matched the old build
 * must not attach to a new engine implementation.
 */
public final class EngineHostInfo {

    private EngineHostInfo() {}

    /** Package name of the service the loader pins. */
    public static final String PACKAGE = "org.cem.enginehost";

    /** Explicit service action; the loader binds with {@code setPackage}. */
    public static final String ACTION = "org.cem.enginehost.IPC";

    /**
     * Permission name declared for deployments where the caller really is the
     * loader app. The shipped service does NOT require it: the injected module
     * runs under the browser's UID, which does not hold a permission granted
     * to {@code org.cem.loader}. Authorization is per transaction instead.
     */
    public static final String PERMISSION = "org.cem.engine.permission.IPC";

    /**
     * Build identity presented in HELLO_ACK. Must match the pin exactly; a
     * mismatch is BUILD_MISMATCH and no session is created.
     */
    public static final String ENGINE_BUILD_ID = "cem-enginehost-java-1";

    /** Framed IPC protocol version implemented by both sides. */
    public static final int PROTOCOL_VERSION = 1;

    /**
     * Asset holding the caller allowlist: package names with the SHA-256 of
     * their signing certificate. Absent means deny every caller. The loader
     * module itself is not the caller at runtime; the browser process that
     * hosts the injected module is.
     */
    public static final String ACL_ASSET = "engine-host/acl.properties";
}