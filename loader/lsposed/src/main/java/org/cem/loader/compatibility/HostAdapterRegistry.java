// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.compatibility;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Selects a {@link HostAdapter} for a fingerprint.
 *
 * <p>Selection is ordered: version-pinned adapters come first and win an exact Chromium-tag
 * match; the generic package-family adapter is last and matches anything else. There is no
 * "closest version" fallback among pinned adapters — grafting an engine built for one milestone
 * onto another is exactly the failure mode CEM exists to avoid. The generic adapter is different
 * in kind: it claims no capability and no engine, it only keeps the module attachable and
 * diagnosable after a host update.
 *
 * <p>Adding a pinned version means:
 * <ol>
 *   <li>adding an adapter class under {@code compatibility};
 *   <li>registering it here <em>before</em> the generic adapter;
 *   <li>running {@code tools/analysis/host_matrix.py} against the new APK to fill in the
 *       capability table.
 * </ol>
 */
public final class HostAdapterRegistry {

    private final List<HostAdapter> adapters = new ArrayList<>();

    public HostAdapterRegistry() {
        // Order matters: pinned adapters first, generic fallback last.
        adapters.add(new Chrome159StableAdapter());
        adapters.add(new GenericChromeAdapter());
    }

    /**
     * Returns the adapter for this host, or null when the package is not a supported Chrome
     * variant at all.
     *
     * <p>Selection requires {@link HostAdapter#matches}. {@link HostAdapter#verified()} describes
     * whether the mapping has been confirmed on real hardware; it gates what the adapter is
     * allowed to <em>claim</em>, not whether it can report the host's capabilities. Gating
     * selection on verified() would make an unverified build silently invisible instead of
     * producing an explicit diagnosis.
     */
    @Nullable
    public HostAdapter select(@NonNull HostFingerprint fingerprint) {
        for (HostAdapter adapter : adapters) {
            if (adapter.matches(fingerprint)) {
                return adapter;
            }
        }
        return null;
    }

    @NonNull
    public List<HostAdapter> all() {
        return new ArrayList<>(adapters);
    }
}
