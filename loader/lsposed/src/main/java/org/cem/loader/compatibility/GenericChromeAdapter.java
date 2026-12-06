// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.compatibility;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

/**
 * Adapter that applies to any official Chrome build, regardless of Chromium version.
 *
 * <p>The version-pinned adapters answer "which entry points are real for this exact build".
 * This one answers a different question: "should CEM still attach and diagnose when the host
 * has moved past every pinned adapter?" Without it, a Chrome update silently disables the
 * module, because {@link HostAdapterRegistry} would return null and every code path would stop.
 *
 * <p>It therefore never claims capability. {@link #extensionRegistryClass()} returns null (the
 * extension system is not compiled into phone Chrome under default build flags, and that is
 * checked again at runtime by the capability probe), and {@link #engineLibraryPath()} returns
 * null because no engine artifact has been built for an arbitrary future host. What it does
 * provide is a non-null adapter, so the lifecycle hooks in
 * {@code org.cem.loader.lifecycle.HookTargets} are still installed and the capability report
 * still records what the new host actually offers. Those hooks resolve their targets from
 * JNI-locked names and the live manifest, not from this adapter, so they remain valid across
 * upgrades.
 */
public final class GenericChromeAdapter implements HostAdapter {

    /** Packages this adapter covers. Must stay in sync with CemModule.SUPPORTED_PACKAGES. */
    private static final String[] PACKAGES = {
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary",
    };

    @Override
    public String id() {
        return "chrome-generic";
    }

    @Override
    public boolean matches(@NonNull HostFingerprint fingerprint) {
        for (String pkg : PACKAGES) {
            if (pkg.equals(fingerprint.packageName)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean verified() {
        // Matches by package only; nothing about the running build has been
        // confirmed by this adapter. The capability probe does the confirming.
        return false;
    }

    @Override
    @Nullable
    public Class<?> extensionRegistryClass() {
        // Not known statically for an arbitrary version. The runtime probe
        // (HostProbe) answers presence; hooks do not depend on this accessor.
        return null;
    }

    @Override
    @Nullable
    public Class<?> extensionsMenuClass() {
        return null;
    }

    @Override
    @Nullable
    public Class<?> extensionsWebUiClass() {
        return null;
    }

    @Override
    @Nullable
    public String engineLibraryPath() {
        // No engine artifact exists for an unpinned host; refusing to dlopen a
        // mismatched engine is the safety property, not a limitation to paper over.
        return null;
    }

    @Override
    public String expectedChromiumTag() {
        // No single tag applies. Selection uses matches(), not this string.
        return "";
    }
}
