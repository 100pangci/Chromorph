// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable snapshot of one host tab document as Chrome currently owns it.
 *
 * <p>This is the single identity the loader hands to every host-integration
 * seam (NativePage routing, menu snapshots, page-interface authorization,
 * toolbar state). It exists because a URL is not an identity: two history
 * entries can carry the same URL, a same-document {@code pushState} keeps the
 * document alive, and a reload creates a new document at the same URL/entry.
 *
 * <p>Authority split:
 *
 * <ul>
 *   <li>Chrome owns every field here. The loader only reads it.
 *   <li>{@code hostWindowId} is {@link #UNKNOWN} when this host build exposes
 *       no window identity on the Tab surface; it is never synthesized as 0.
 *   <li>{@code navigationEntryIndex} is {@link #UNKNOWN} when the host's
 *       NavigationController surface is not resolvable. Consumers must then
 *       fall back to the per-tab generation, not to URL equality.
 *   <li>{@code runtimeSessionId}/{@code runtimeSessionGeneration} identify the
 *       authenticated engine session the snapshot was taken under; a callback
 *       carrying an older pair is stale even if every tab field still matches.
 * </ul>
 */
public final class HostTabContext {

    public static final int UNKNOWN_INDEX = -1;
    public static final long UNKNOWN_GENERATION = 0L;

    /** The profile model: regular or incognito, kept disjoint by the registry. */
    public final long profileId;
    /** Chrome's window id, or -1 when this build does not expose one. */
    public final int hostWindowId;
    public final int hostTabId;
    /** Registry logical id, stable for one tab generation. */
    public final long logicalId;
    /** Bumped when a host tab id is reused by a different TabImpl. */
    public final long tabGeneration;
    /** Current NavigationController entry index, or -1 when unresolved. */
    public final int navigationEntryIndex;
    /** Bumped on every committed main-frame navigation. */
    public final long navigationGeneration;
    /** Bumped when a new document is committed (reload included). */
    public final long documentGeneration;
    @NonNull
    public final String url;
    @NonNull
    public final String title;
    public final boolean active;
    public final boolean visible;
    public final boolean incognito;
    /** Authenticated engine session id, or "" when no engine is attached. */
    @NonNull
    public final String runtimeSessionId;
    /** Engine session generation; 0 when no engine is attached. */
    public final long runtimeSessionGeneration;

    public HostTabContext(long profileId, int hostWindowId, int hostTabId, long logicalId,
                          long tabGeneration, int navigationEntryIndex,
                          long navigationGeneration, long documentGeneration,
                          @NonNull String url, @NonNull String title, boolean active,
                          boolean visible, boolean incognito,
                          @NonNull String runtimeSessionId, long runtimeSessionGeneration) {
        this.profileId = profileId;
        this.hostWindowId = hostWindowId;
        this.hostTabId = hostTabId;
        this.logicalId = logicalId;
        this.tabGeneration = tabGeneration;
        this.navigationEntryIndex = navigationEntryIndex;
        this.navigationGeneration = navigationGeneration;
        this.documentGeneration = documentGeneration;
        this.url = url == null ? "" : url;
        this.title = title == null ? "" : title;
        this.active = active;
        this.visible = visible;
        this.incognito = incognito;
        this.runtimeSessionId = runtimeSessionId == null ? "" : runtimeSessionId;
        this.runtimeSessionGeneration = runtimeSessionGeneration;
    }

    /** Lower-case http(s) origin of the committed URL, or null for opaque/absent. */
    @Nullable
    public String origin() {
        return originOf(url);
    }

    /**
     * True when both snapshots describe the same live document.
     *
     * <p>Tab ids and URL equality are deliberately not enough: the tab
     * generation rules out a reused host id, and the document generation rules
     * out a new document at the same URL.
     */
    public boolean sameDocumentAs(@Nullable HostTabContext other) {
        if (other == null) {
            return false;
        }
        return profileId == other.profileId
                && hostTabId == other.hostTabId
                && logicalId == other.logicalId
                && tabGeneration == other.tabGeneration
                && documentGeneration == other.documentGeneration
                && navigationGeneration == other.navigationGeneration;
    }

    /** True when this snapshot predates the engine session in {@code current}. */
    public boolean isStaleAgainst(@Nullable HostTabContext current) {
        if (current == null) {
            return true;
        }
        if (!runtimeSessionId.equals(current.runtimeSessionId)) {
            return true;
        }
        if (runtimeSessionGeneration != current.runtimeSessionGeneration) {
            return true;
        }
        return !sameDocumentAs(current);
    }

    /** Wire form for menu/page requests. Logical ids, never object identities. */
    @NonNull
    public Map<String, Object> toWire() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("profile_id", profileId);
        out.put("window_id", hostWindowId);
        out.put("host_tab_id", hostTabId);
        out.put("logical_tab_id", logicalId);
        out.put("tab_generation", tabGeneration);
        out.put("navigation_entry_index", navigationEntryIndex);
        out.put("navigation_generation", navigationGeneration);
        out.put("document_generation", documentGeneration);
        out.put("url", url);
        out.put("origin", origin() == null ? "" : origin());
        out.put("active", active);
        out.put("incognito", incognito);
        out.put("runtime_session_id", runtimeSessionId);
        out.put("runtime_session_generation", runtimeSessionGeneration);
        return out;
    }

    @NonNull
    @Override
    public String toString() {
        return "HostTabContext{profile=" + profileId + ", tab=" + hostTabId
                + ", logical=" + logicalId + ", tabGen=" + tabGeneration
                + ", entry=" + navigationEntryIndex + ", navGen=" + navigationGeneration
                + ", docGen=" + documentGeneration + ", url=" + url + "}";
    }

    /** Origin extraction shared with the page bridge, kept deliberately strict. */
    @Nullable
    public static String originOf(@Nullable String url) {
        if (url == null || url.isEmpty()) {
            return null;
        }
        int schemeEnd = url.indexOf("://");
        if (schemeEnd <= 0) {
            return null;
        }
        String scheme = url.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return null;
        }
        int authorityStart = schemeEnd + 3;
        int authorityEnd = url.length();
        for (int i = authorityStart; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                authorityEnd = i;
                break;
            }
        }
        if (authorityEnd <= authorityStart) {
            return null;
        }
        String authority = url.substring(authorityStart, authorityEnd);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        }
        if (authority.isEmpty()) {
            return null;
        }
        return scheme + "://" + authority.toLowerCase(Locale.ROOT);
    }
}
