// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.compatibility;

import org.cem.loader.annotations.Nullable;

/**
 * Adapter for Chrome 159 stable (Chromium {@code 159.0.8154.58}).
 *
 * <p>Capability findings for this build (recorded in {@code docs/HOST_MATRIX.md}):
 *
 * <ul>
 *   <li>Extension <em>C++</em> system: NOT compiled. {@code enable_extensions} is
 *       {@code !is_android}, and {@code is_desktop_android} is false for phone builds, so
 *       {@code enable_extensions_core} resolves false.
 *   <li>Extension <em>Java UI interfaces</em>: present as stub factories
 *       ({@code ExtensionUiBackend}, {@code *BridgeFactory} stubs). They compile unconditionally
 *       and return null when no implementation exists.
 *   <li>Therefore no extension class the loader needs is present in the host at runtime.
 * </ul>
 *
 * <p>Consequence: the CEM engine must supply the entire extension stack for this host, and the
 * Java bridge must be installed by replacing the stub factories. That replacement is what this
 * adapter's {@code *Class()} methods return when the classes exist; today they return null and the
 * module reports "host lacks extension system" instead of pretending.
 */
public final class Chrome159StableAdapter implements HostAdapter {

    public static final String CHROMIUM_TAG = "159.0.8154.58";

    @Override
    public String id() {
        return "chrome-159-stable";
    }

    @Override
    public boolean verified() {
        // This adapter is a *declaration* for Chromium 159, not a runtime
        // verification. Reporting true here would make the registry treat an
        // unverified mapping as proven and could let a future call site skip
        // the probe. The honest answer is "declared, not verified": nothing
        // this adapter names has been observed in a running host yet.
        return false;
    }

    @Override
    @Nullable
    public Class<?> extensionRegistryClass() {
        // Not present in the host: enable_extensions_core is false for phone
        // Android in official Chrome 159. Returning null is the correct answer.
        return null;
    }

    @Override
    @Nullable
    public Class<?> extensionsMenuClass() {
        // The toolbar extensions menu is gated behind enable_extensions_core.
        return null;
    }

    @Override
    @Nullable
    public Class<?> extensionsWebUiClass() {
        // chrome://extensions WebUI is not registered in this build.
        return null;
    }

    @Override
    @Nullable
    public String engineLibraryPath() {
        // No engine artifact can be loaded into this host: the host does not
        // export the symbols the engine needs (see docs/HOST_MATRIX.md). The
        // loader must not attempt a dlopen.
        return null;
    }

    @Override
    public String expectedChromiumTag() {
        return CHROMIUM_TAG;
    }
}
