// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.compatibility;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

/**
 * Version-specific host adapter.
 *
 * <p>An adapter answers one question: "for this exact host build, which entry points are real?"
 * It never guesses. Every accessor returns {@code null} when the host lacks the capability, and
 * the caller degrades rather than invoking an unverified method.
 *
 * <p>Adapters are selected by {@link HostAdapterRegistry} from the host fingerprint. Adding
 * support for a new Chrome version means adding an adapter, not touching the extension code.
 */
public interface HostAdapter {

    /** Human-readable adapter id, e.g. {@code "chrome-159-stable"}. */
    String id();

    /**
     * True when this adapter applies to the given host.
     *
     * <p>The default compares the exact Chromium tag, which is what a version-pinned adapter
     * wants. A generic adapter overrides this to match a package family so that a Chrome update
     * still yields a diagnosable attach instead of silence.
     */
    default boolean matches(@NonNull HostFingerprint fingerprint) {
        return expectedChromiumTag().equals(fingerprint.chromiumTag);
    }

    /**
     * True only when this adapter's mapping was confirmed against the running host. An adapter
     * that merely declares a version mapping returns false; the registry must not treat an
     * unverified declaration as proof.
     */
    boolean verified();

    /**
     * Returns the class that owns extension registry access, or {@code null} if the host has no
     * extension system compiled in.
     */
    @Nullable
    Class<?> extensionRegistryClass();

    /** Returns the class exposing the toolbar extension menu, or {@code null}. */
    @Nullable
    Class<?> extensionsMenuClass();

    /** Returns the class that hosts chrome://extensions WebUI, or {@code null}. */
    @Nullable
    Class<?> extensionsWebUiClass();

    /**
     * Describes where the native engine library should be loaded from, relative to the module's
     * own APK. Returns {@code null} when no compatible engine artifact exists for this host.
     */
    @Nullable
    String engineLibraryPath();

    /** Expected Chromium tag for this host, e.g. {@code "159.0.8154.58"}. */
    String expectedChromiumTag();
}
