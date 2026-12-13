// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.chromorph.extension_runtime;

/**
 * Stable identity of the Chromorph extension runtime APK as seen by the loader.
 *
 * <p>These values are written into {@code host.properties} by the APK build and
 * must match the pin embedded in the loader module exactly. The build id is
 * deliberately distinct from the Phase 7 engine host: the two APKs can coexist
 * on a device, and a pin written for one must never attach to the other.
 */
public final class ExtensionRuntimeInfo {

    private ExtensionRuntimeInfo() {}

    /** Package name of this service-only APK. */
    public static final String PACKAGE = "org.chromorph.extension_runtime";

    /** Explicit Binder action; the loader binds with {@code setPackage}. */
    public static final String ACTION = "org.chromorph.extension_runtime.IPC";

    /** HELLO_ACK build identity. Must equal the loader pin exactly. */
    public static final String ENGINE_BUILD_ID = "chromorph-extension-runtime-g5-159";

    /** Framed IPC protocol version implemented by both sides. */
    public static final int PROTOCOL_VERSION = 1;

    /** Caller allowlist asset consumed by {@code AuthPolicy}. */
    public static final String ACL_ASSET = "engine-host/acl.properties";

    /** Bind extra: official Chrome's UI language tag (BCP 47). */
    public static final String EXTRA_LOCALE = "chromorph_locale";

    /** Bind extra: whether official Chrome is currently in dark theme. */
    public static final String EXTRA_NIGHT_MODE = "chromorph_night_mode";
}
