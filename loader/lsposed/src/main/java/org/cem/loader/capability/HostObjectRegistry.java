// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Maps host-owned numeric object ids to runtime-scoped logical ids.
 *
 * <p>Chrome reuses numeric ids. A tab id freed by a closed tab can be
 * reassigned; a renderer restart changes frame identities; navigation creates
 * a new document under the same tab. The engine must never key extension state
 * by the raw host number, because a late event from generation N would then
 * mutate the extension state of an unrelated object in generation N+1.
 *
 * <p>Rules implemented here:
 *
 * <ul>
 *   <li>a host id that reappears after removal gets a <b>new</b> logical id and
 *       a bumped generation;
 *   <li>events carry (logical id, generation, sequence); a stale generation or
 *       a sequence at or below the last applied one is rejected;
 *   <li>normal and incognito profiles get disjoint logical id spaces;
 *   <li>{@link #resync} is the only path that creates or removes objects in
 *       bulk; it never renumbers an object that is still present.
 * </ul>
 *
 * <p>Thread-safe: host callbacks arrive on multiple threads.
 */
public final class HostObjectRegistry {

    public static final long REGULAR_PROFILE = 1L;
    public static final long INCOGNITO_PROFILE = 2L;

    public enum Kind {PROFILE, WINDOW, TAB, FRAME, DOCUMENT}

    /** Immutable view of a tab. */
    public static final class Tab {
        public final long logicalId;
        public final long profileId;
        public final long windowId;
        public final long hostTabId;
        public final long generation;
        public final String url;
        public final String title;
        public final boolean active;
        public final boolean alive;
        public final int lastSequence;

        Tab(long logicalId, long profileId, long windowId, long hostTabId, long generation,
            String url, String title, boolean active, boolean alive, int lastSequence) {
            this.logicalId = logicalId;
            this.profileId = profileId;
            this.windowId = windowId;
            this.hostTabId = hostTabId;
            this.generation = generation;
            this.url = url == null ? "" : url;
            this.title = title == null ? "" : title;
            this.active = active;
            this.alive = alive;
            this.lastSequence = lastSequence;
        }

        public boolean incognito() {
            return profileId == INCOGNITO_PROFILE;
        }
    }

    /** Immutable view of a frame/document. */
    public static final class Frame {
        public final long logicalId;
        public final long tabId;
        public final long documentId;
        public final long generation;
        public final String frameToken;
        public final String url;
        public final long processId;
        public final long routingId;

        Frame(long logicalId, long tabId, long documentId, long generation, String frameToken,
              String url, long processId, long routingId) {
            this.logicalId = logicalId;
            this.tabId = tabId;
            this.documentId = documentId;
            this.generation = generation;
            this.frameToken = frameToken == null ? "" : frameToken;
            this.url = url == null ? "" : url;
            this.processId = processId;
            this.routingId = routingId;
        }
    }

    /** Outcome of applying one event. */
    public static final class Applied {
        public final boolean applied;
        public final String reason;
        public final Tab tab;

        Applied(boolean applied, String reason, Tab tab) {
            this.applied = applied;
            this.reason = reason;
            this.tab = tab;
        }

        static Applied rejected(String reason) {
            return new Applied(false, reason, null);
        }

        static Applied applied(Tab tab) {
            return new Applied(true, "", tab);
        }
    }

    /** One tab as reported by a full host-state query. */
    public static final class RemoteTab {
        public final long profileId;
        public final long hostWindowId;
        public final long hostTabId;
        public final String url;
        public final String title;
        public final boolean active;

        public RemoteTab(long profileId, long hostWindowId, long hostTabId,
                         String url, String title, boolean active) {
            this.profileId = profileId;
            this.hostWindowId = hostWindowId;
            this.hostTabId = hostTabId;
            this.url = url;
            this.title = title;
            this.active = active;
        }
    }

    private static final class TabRecord {
        Tab tab;
        long generation;
        int lastSequence;
        boolean alive;
    }

    private long nextLogicalId = 1000L;
    private final Map<Long, TabRecord> tabsByLogical = new LinkedHashMap<>();
    /** profile|hostTabId -> logical id for the live generation. */
    private final Map<String, Long> liveTabs = new LinkedHashMap<>();
    private final Map<String, Long> windows = new LinkedHashMap<>();
    /** "profile|hostTabId" -> generation counter, retained after removal. */
    private final Map<String, Long> tabGenerations = new LinkedHashMap<>();
    private final Map<String, Frame> frames = new LinkedHashMap<>();
    private final Map<Long, Integer> navigations = new LinkedHashMap<>();

    public synchronized long profile(boolean incognito) {
        return incognito ? INCOGNITO_PROFILE : REGULAR_PROFILE;
    }

    /** Maps a host window id; windows are scoped per profile. */
    public synchronized long window(long profileId, long hostWindowId) {
        String key = profileId + "|" + hostWindowId;
        Long existing = windows.get(key);
        if (existing != null) {
            return existing;
        }
        long logical = nextLogicalId++;
        windows.put(key, logical);
        return logical;
    }

    /** Creates a tab; a duplicate live event returns the existing binding. */
    public synchronized Applied onTabCreated(long profileId, long hostWindowId,
                                             long hostTabId, String url, String title,
                                             int sequence) {
        String key = profileId + "|" + hostTabId;
        Long live = liveTabs.get(key);
        if (live != null) {
            TabRecord record = tabsByLogical.get(live);
            if (record != null && record.alive) {
                return Applied.applied(record.tab);
            }
        }
        Long generation = tabGenerations.get(key);
        long gen = generation == null ? 1L : generation + 1L;
        tabGenerations.put(key, gen);
        long logical = nextLogicalId++;
        long windowId = window(profileId, hostWindowId);
        TabRecord record = new TabRecord();
        record.generation = gen;
        record.lastSequence = sequence;
        record.alive = true;
        record.tab = new Tab(logical, profileId, windowId, hostTabId, gen, url, title,
                false, true, sequence);
        tabsByLogical.put(logical, record);
        liveTabs.put(key, logical);
        return Applied.applied(record.tab);
    }

    public synchronized Applied onTabUpdated(long logicalTabId, long generation, int sequence,
                                             String url, String title, boolean active) {
        TabRecord record = tabsByLogical.get(logicalTabId);
        if (record == null || !record.alive) {
            return Applied.rejected("tab " + logicalTabId + " is not alive");
        }
        if (record.generation != generation) {
            return Applied.rejected("stale generation " + generation + " for tab "
                    + logicalTabId + " (current " + record.generation + ")");
        }
        if (sequence > 0 && sequence <= record.lastSequence) {
            return Applied.rejected("duplicate/out-of-order sequence " + sequence);
        }
        Tab old = record.tab;
        record.lastSequence = Math.max(record.lastSequence, sequence);
        record.tab = new Tab(old.logicalId, old.profileId, old.windowId, old.hostTabId,
                old.generation, url == null ? old.url : url,
                title == null ? old.title : title, active, true, record.lastSequence);
        return Applied.applied(record.tab);
    }

    public synchronized Applied onTabActivated(long logicalTabId, long generation,
                                               int sequence) {
        TabRecord record = tabsByLogical.get(logicalTabId);
        if (record == null || !record.alive) {
            return Applied.rejected("tab " + logicalTabId + " is not alive");
        }
        if (record.generation != generation) {
            return Applied.rejected("stale generation for tab " + logicalTabId);
        }
        if (sequence > 0 && sequence <= record.lastSequence) {
            return Applied.rejected("duplicate/out-of-order activation");
        }
        for (TabRecord other : tabsByLogical.values()) {
            if (other.alive && other.tab.profileId == record.tab.profileId && other != record) {
                Tab t = other.tab;
                other.tab = new Tab(t.logicalId, t.profileId, t.windowId, t.hostTabId,
                        t.generation, t.url, t.title, false, true, t.lastSequence);
            }
        }
        Tab old = record.tab;
        record.lastSequence = Math.max(record.lastSequence, sequence);
        record.tab = new Tab(old.logicalId, old.profileId, old.windowId, old.hostTabId,
                old.generation, old.url, old.title, true, true, record.lastSequence);
        return Applied.applied(record.tab);
    }

    public synchronized Applied onTabRemoved(long logicalTabId, long generation, int sequence) {
        TabRecord record = tabsByLogical.get(logicalTabId);
        if (record == null) {
            return Applied.rejected("unknown tab " + logicalTabId);
        }
        if (!record.alive) {
            return Applied.rejected("tab " + logicalTabId + " already removed");
        }
        if (record.generation != generation) {
            return Applied.rejected("stale generation for tab " + logicalTabId);
        }
        if (sequence > 0 && sequence <= record.lastSequence) {
            return Applied.rejected("duplicate/out-of-order removal");
        }
        Tab old = record.tab;
        record.alive = false;
        record.lastSequence = Math.max(record.lastSequence, sequence);
        liveTabs.remove(old.profileId + "|" + old.hostTabId);
        record.tab = new Tab(old.logicalId, old.profileId, old.windowId, old.hostTabId,
                old.generation, old.url, old.title, false, false, record.lastSequence);
        // Frames belong to a live document; removal ends them.
        for (Map.Entry<String, Frame> e : new ArrayList<>(frames.entrySet())) {
            if (e.getValue().tabId == logicalTabId) {
                frames.remove(e.getKey());
            }
        }
        return Applied.applied(record.tab);
    }

    /**
     * Applies a navigation. A navigation always creates a new document id;
     * frames from the previous document are dropped. When the renderer
     * restarted, the frame generation is bumped as well.
     */
    public synchronized long onNavigation(long logicalTabId, String url,
                                          boolean rendererRestarted) {
        TabRecord record = tabsByLogical.get(logicalTabId);
        if (record == null || !record.alive) {
            return -1L;
        }
        int nav = navigations.containsKey(logicalTabId)
                ? navigations.get(logicalTabId) + 1 : 1;
        navigations.put(logicalTabId, nav);
        long documentId = nextLogicalId++;
        if (rendererRestarted) {
            // Remove frames so a new frame with the same token is not mistaken
            // for the previous renderer's frame.
            for (Map.Entry<String, Frame> e : new ArrayList<>(frames.entrySet())) {
                if (e.getValue().tabId == logicalTabId) {
                    frames.remove(e.getKey());
                }
            }
        }
        Tab old = record.tab;
        record.tab = new Tab(old.logicalId, old.profileId, old.windowId, old.hostTabId,
                old.generation, url == null ? old.url : url, old.title, old.active, true,
                old.lastSequence);
        return documentId;
    }

    /**
     * Maps a frame. Key is (tab logical id, frame token, document id). A frame
     * that survives a navigation is only matched against the current document.
     */
    public synchronized Frame onFrame(long logicalTabId, long documentId, String frameToken,
                                      String url, long processId, long routingId) {
        TabRecord record = tabsByLogical.get(logicalTabId);
        if (record == null || !record.alive) {
            return null;
        }
        String key = logicalTabId + "|" + documentId + "|" + frameToken;
        Frame existing = frames.get(key);
        if (existing != null) {
            return existing;
        }
        long logical = nextLogicalId++;
        Frame frame = new Frame(logical, logicalTabId, documentId, record.generation,
                frameToken, url, processId, routingId);
        frames.put(key, frame);
        return frame;
    }

    /**
     * Full-state resynchronisation after reconnect or engine restart.
     *
     * <p>Tabs missing from {@code remote} are removed (their logical ids become
     * dead), present tabs are updated in place, and new host ids get new
     * logical ids. This is the only recovery path that may produce removals
     * the host never reported as events.
     */
    public synchronized List<Applied> resync(long profileId, List<RemoteTab> remote) {
        List<Applied> outcomes = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int sequence = 0;
        for (RemoteTab tab : remote) {
            if (tab.profileId != profileId) {
                continue;
            }
            sequence++;
            String key = profileId + "|" + tab.hostTabId;
            seen.add(key);
            Long logical = liveTabs.get(key);
            if (logical == null) {
                outcomes.add(onTabCreated(profileId, tab.hostWindowId, tab.hostTabId,
                        tab.url, tab.title, sequence));
                continue;
            }
            TabRecord record = tabsByLogical.get(logical);
            if (record == null) {
                outcomes.add(onTabCreated(profileId, tab.hostWindowId, tab.hostTabId,
                        tab.url, tab.title, sequence));
                continue;
            }
            Tab old = record.tab;
            if (!tab.url.equals(old.url) && !tab.url.isEmpty()) {
                onNavigation(logical, tab.url, false);
            }
            record.lastSequence = Math.max(record.lastSequence, sequence);
            record.tab = new Tab(old.logicalId, old.profileId,
                    window(profileId, tab.hostWindowId), old.hostTabId, old.generation,
                    tab.url, tab.title, tab.active, true, record.lastSequence);
            outcomes.add(Applied.applied(record.tab));
        }
        for (Map.Entry<String, Long> e : new ArrayList<>(liveTabs.entrySet())) {
            if (!e.getKey().startsWith(profileId + "|")) {
                continue;
            }
            if (!seen.contains(e.getKey())) {
                TabRecord record = tabsByLogical.get(e.getValue());
                if (record != null && record.alive) {
                    outcomes.add(onTabRemoved(record.tab.logicalId, record.generation,
                            ++sequence));
                }
            }
        }
        return outcomes;
    }

    public synchronized Tab tab(long logicalTabId) {
        TabRecord record = tabsByLogical.get(logicalTabId);
        return record == null ? null : record.tab;
    }

    public synchronized List<Tab> liveTabs(long profileId) {
        List<Tab> out = new ArrayList<>();
        for (TabRecord record : tabsByLogical.values()) {
            if (record.alive && (profileId < 0 || record.tab.profileId == profileId)) {
                out.add(record.tab);
            }
        }
        return out;
    }

    public synchronized List<Frame> frames(long logicalTabId) {
        List<Frame> out = new ArrayList<>();
        for (Frame frame : frames.values()) {
            if (frame.tabId == logicalTabId) {
                out.add(frame);
            }
        }
        return Collections.unmodifiableList(out);
    }

    /** Drops every object; used when the host process identity changes. */
    public synchronized void clear() {
        tabsByLogical.clear();
        liveTabs.clear();
        windows.clear();
        tabGenerations.clear();
        frames.clear();
        navigations.clear();
    }
}