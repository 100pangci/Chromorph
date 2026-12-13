// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * The explicit identity mapping between one host tab's navigation entries and
 * the management page's WebContents entries.
 *
 * <p>Chrome owns the tab history; the upstream page inside the extension
 * runtime owns a second history (its document commits and
 * {@code pushState}/{@code replaceState} entries). The two are kept aligned by
 * logical entry identity, never by URL equality:
 *
 * <ul>
 *   <li>a runtime entry commit is mirrored into the host with one
 *       {@code loadUrl}; the resulting host entry index is mapped to the
 *       runtime entry id (the runtime's stable NavigationEntry unique id);
 *   <li>a host Back/Forward is resolved to the runtime entry id mapped at
 *       that host index and reached with {@code GoToIndex}, so repeated URLs
 *       and same-document entries stay distinct;
 *   <li>{@code replaceState} is not mirrored as a new entry; it updates the
 *       runtime entry in place and leaves the host mapping untouched;
 *   <li>a host-led new navigation (deep link, restored tab) records which host
 *       index is waiting for the runtime's first commit at its URL, and maps
 *       the runtime entry id when that commit is reported.
 * </ul>
 *
 * <p>Rapid runtime commits produce several pending mirrors in order; host
 * commits complete them in the same order, matched by the URL the mirror
 * requested. A commit that matches none of the pending mirrors is a
 * host-chosen navigation and is handed to {@link #onHostChosenCommit}. All
 * methods are synchronized: runtime events arrive on the main thread, but the
 * mapping is also read from the factory hook and must stay coherent.
 */
public final class NavigationMirror {

    public static final int NONE = -1;
    /** Upper bound for pending runtime commits not yet committed by the host. */
    private static final int MAX_PENDING = 16;
    /** PageTransition core/qualifier values copied from ui/base. */
    public static final int TRANSITION_RELOAD = 8;
    public static final int TRANSITION_FORWARD_BACK = 0x01000000;

    private static final class Pending {
        final int runtimeEntryId;
        final String hostUrl;
        Pending(int runtimeEntryId, String hostUrl) {
            this.runtimeEntryId = runtimeEntryId;
            this.hostUrl = hostUrl;
        }
    }

    private final Map<Integer, Integer> hostEntryToRuntime = new HashMap<>();
    private final Deque<Pending> pendingMirrors = new ArrayDeque<>();
    private int pendingHostEntryIndex = NONE;
    private String pendingHostUrl = "";
    private long epoch;

    /** A snapshot of the mapping for diagnostics/tests. */
    @NonNull
    public synchronized Map<Integer, Integer> snapshot() {
        return new HashMap<>(hostEntryToRuntime);
    }

    public synchronized long epoch() {
        return epoch;
    }

    /**
     * Registers a runtime entry commit that the host is about to mirror with a
     * real {@code loadUrl}.
     */
    public synchronized void beginMirror(int runtimeEntryId, @NonNull String hostUrl) {
        if (runtimeEntryId == NONE || hostUrl.isEmpty()) {
            return;
        }
        pendingMirrors.addLast(new Pending(runtimeEntryId, hostUrl));
        while (pendingMirrors.size() > MAX_PENDING) {
            pendingMirrors.removeFirst();
        }
        epoch++;
    }

    /**
     * Completes the pending mirror whose host URL equals the entry the host
     * just committed.
     *
     * @return the mapped runtime entry id, or {@link #NONE} when this commit
     *     was not one of our mirrors
     */
    public synchronized int completeMirror(int hostEntryIndex, int hostEntryCount,
                                           @NonNull String hostUrl) {
        if (hostEntryIndex < 0) {
            return NONE;
        }
        Pending match = null;
        for (Pending pending : pendingMirrors) {
            if (pending.hostUrl.equals(hostUrl)) {
                match = pending;
                break;
            }
        }
        if (match == null) {
            return NONE;
        }
        // Everything before the match belongs to a commit that never arrived
        // (cancelled navigation or an interleaved host navigation). Drop it:
        // its runtime entry has no host identity, which is reported honestly
        // rather than guessed from the URL.
        while (!pendingMirrors.isEmpty() && pendingMirrors.peekFirst() != match) {
            pendingMirrors.removeFirst();
        }
        pendingMirrors.removeFirst();
        pendingHostEntryIndex = NONE;
        pendingHostUrl = "";
        mapInternal(hostEntryIndex, match.runtimeEntryId);
        pruneForward(hostEntryIndex, hostEntryCount);
        epoch++;
        return match.runtimeEntryId;
    }

    /** True when at least one runtime commit is waiting for its host entry. */
    public synchronized boolean hasPendingMirror() {
        return !pendingMirrors.isEmpty();
    }

    /**
     * Drops one mirror whose {@code loadUrl} was rejected by the host. The
     * runtime entry keeps existing without a host identity; a later host
     * traversal of it is reported as unmapped rather than guessed.
     */
    public synchronized void cancelMirror(int runtimeEntryId) {
        Iterator<Pending> it = pendingMirrors.iterator();
        while (it.hasNext()) {
            if (it.next().runtimeEntryId == runtimeEntryId) {
                it.remove();
                epoch++;
                return;
            }
        }
    }

    /** Records a host-chosen navigation that a runtime commit will answer. */
    public synchronized void beginHostLedNavigation(int hostEntryIndex, @NonNull String hostUrl) {
        pendingHostEntryIndex = hostEntryIndex;
        pendingHostUrl = hostUrl == null ? "" : hostUrl;
        epoch++;
    }

    /**
     * Drops the host-chosen navigation whose runtime answer was rejected (or
     * never arrived). Nothing is mapped: the host entry keeps no runtime
     * identity instead of inheriting a stale one.
     */
    public synchronized void cancelHostLedNavigation() {
        if (pendingHostEntryIndex == NONE && pendingHostUrl.isEmpty()) {
            return;
        }
        pendingHostEntryIndex = NONE;
        pendingHostUrl = "";
        epoch++;
    }

    /** The host-chosen navigation currently waiting for a runtime commit. */
    public synchronized boolean hasPendingHostLedNavigation() {
        return pendingHostEntryIndex != NONE && !pendingHostUrl.isEmpty();
    }

    /**
     * Maps the runtime entry that committed to the host entry waiting for it.
     *
     * @return true when this event answered the pending host-led navigation
     */
    public synchronized boolean completeHostLedNavigation(int runtimeEntryId,
                                                          @NonNull String runtimeUrl) {
        if (pendingHostEntryIndex == NONE || runtimeEntryId == NONE) {
            return false;
        }
        // The loader converts the runtime URL to the host spelling first.
        if (!pendingHostUrl.equals(runtimeUrl)) {
            return false;
        }
        int hostIndex = pendingHostEntryIndex;
        pendingHostEntryIndex = NONE;
        pendingHostUrl = "";
        mapInternal(hostIndex, runtimeEntryId);
        epoch++;
        return true;
    }

    /** Maps an existing host entry to a runtime entry id. */
    public synchronized void map(int hostEntryIndex, int runtimeEntryId) {
        if (hostEntryIndex < 0 || runtimeEntryId == NONE) {
            return;
        }
        mapInternal(hostEntryIndex, runtimeEntryId);
        epoch++;
    }

    /** The runtime entry id for a host entry, or {@link #NONE}. */
    public synchronized int runtimeEntryForHost(int hostEntryIndex) {
        Integer value = hostEntryToRuntime.get(hostEntryIndex);
        return value == null ? NONE : value;
    }

    /** The host entry currently answering {@code runtimeEntryId}, or {@link #NONE}. */
    public synchronized int hostEntryForRuntime(int runtimeEntryId) {
        for (Map.Entry<Integer, Integer> entry : hostEntryToRuntime.entrySet()) {
            if (entry.getValue() == runtimeEntryId) {
                return entry.getKey();
            }
        }
        return NONE;
    }

    /**
     * Applies a host-chosen commit that was not one of our mirrors.
     *
     * <p>A normal new navigation truncates the host's forward history; the
     * mappings for the dropped entries no longer describe anything the user
     * can reach. Back/Forward and reload keep every mapping: those entries
     * still exist and still have runtime identities.
     */
    public synchronized void onHostChosenCommit(int hostEntryIndex, int hostEntryCount,
                                                int transitionType) {
        pendingMirrors.clear();
        pendingHostEntryIndex = NONE;
        pendingHostUrl = "";
        boolean historyTraversal =
                (transitionType & TRANSITION_FORWARD_BACK) != 0
                        || (transitionType & 0xFF) == TRANSITION_RELOAD;
        if (!historyTraversal) {
            // A new navigation replaced the entry at this index: both the
            // forward history and the previous identity *at* the index no
            // longer describe anything reachable. The runtime commit that may
            // answer this navigation is recorded by beginHostLedNavigation().
            dropFrom(hostEntryIndex);
        }
        epoch++;
    }

    /** Drops every mapping; a new runtime page starts a new identity space. */
    public synchronized void reset() {
        hostEntryToRuntime.clear();
        pendingMirrors.clear();
        pendingHostEntryIndex = NONE;
        pendingHostUrl = "";
        epoch++;
    }

    private void mapInternal(int hostEntryIndex, int runtimeEntryId) {
        hostEntryToRuntime.put(hostEntryIndex, runtimeEntryId);
    }

    private void pruneForward(int hostEntryIndex, int hostEntryCount) {
        Iterator<Map.Entry<Integer, Integer>> it = hostEntryToRuntime.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Integer> entry = it.next();
            // A new navigation committed at hostEntryIndex replaces (and
            // truncates) everything after it. Entries before it are untouched.
            if (entry.getKey() > hostEntryIndex) {
                it.remove();
            }
        }
    }

    /** Drops mappings at or after {@code hostEntryIndex}, index included. */
    private void dropFrom(int hostEntryIndex) {
        Iterator<Map.Entry<Integer, Integer>> it = hostEntryToRuntime.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getKey() >= hostEntryIndex) {
                it.remove();
            }
        }
    }
}
