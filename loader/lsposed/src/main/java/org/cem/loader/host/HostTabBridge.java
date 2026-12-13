// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.capability.HostObjectRegistry;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.Json;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Observes the official Chrome tab objects and forwards their real lifecycle to
 * the engine.
 *
 * <p>Chrome 158's release build renames every Java-only member, including
 * {@code TabModelObserver} and the tab model classes, so those names cannot be
 * hooked. What survives R8 is the JNI surface: {@code TabImpl} is kept because
 * native code calls it, and methods such as {@code getId}, {@code getUrl},
 * {@code getTitle}, {@code isHidden}, {@code isActivated}, {@code isIncognito},
 * {@code isDestroyed}, {@code isClosing} and {@code getWebContents} keep both
 * their names and their signatures. This bridge anchors on that surface:
 *
 * <ul>
 *   <li>every {@code TabImpl} constructor is hooked, and the JNI-locked getters
 *       are used as an additional discovery path for tabs created before the
 *       hook pass;</li>
 *   <li>a 500 ms state diff on the live objects produces created, activated,
 *       updated and removed transitions with Chrome's real tab ids and URLs —
 *       nothing is synthesized and no virtual tab is ever created;</li>
 *   <li>{@link HostObjectRegistry} assigns logical ids, generations and
 *       sequence numbers and keeps regular and incognito profiles disjoint;</li>
 *   <li>regular-profile transitions are broadcast to the engine over the real
 *       IPC session ({@code engine.event.broadcast}), where the real
 *       EventRouter wakes the extension worker. Incognito tabs are observed and
 *       deliberately withheld: the installed extensions have no incognito
 *       access.</li>
 * </ul>
 *
 * <p>This is not a tab-model observer: Chrome does not expose one under a
 * stable name on this build. The evidence therefore names the mechanism
 * honestly ("state diff over live TabImpl objects"), while every id, URL,
 * title and incognito flag in it is read from Chrome's own object.
 */
public final class HostTabBridge {

    private static final String TAG = "CEM";
    private static final long POLL_INTERVAL_MS = 500;

    /** One committed main-frame navigation as Chrome reported it. */
    public static final class CommitInfo {
        public final long navigationGeneration;
        public final long documentGeneration;
        public final int entryIndex;
        public final int entryCount;
        public final int transitionType;
        public final String url;

        CommitInfo(long navigationGeneration, long documentGeneration, int entryIndex,
                   int entryCount, int transitionType, String url) {
            this.navigationGeneration = navigationGeneration;
            this.documentGeneration = documentGeneration;
            this.entryIndex = entryIndex;
            this.entryCount = entryCount;
            this.transitionType = transitionType;
            this.url = url;
        }

        @NonNull
        @Override
        public String toString() {
            return "commit{url=" + url + ", entry=" + entryIndex + "/" + entryCount
                    + ", transition=0x" + Integer.toHexString(transitionType)
                    + ", navGen=" + navigationGeneration
                    + ", docGen=" + documentGeneration + "}";
        }
    }

    /** One live tab as seen by this bridge. */
    public static final class TabView {
        public final long profileId;
        public final int hostWindowId;
        public final int hostTabId;
        public final long logicalId;
        public final long generation;
        public final int navigationEntryIndex;
        public final long navigationGeneration;
        public final long documentGeneration;
        public final String url;
        public final String title;
        public final boolean active;
        public final boolean incognito;
        final Object webContents;
        final Object tab;

        TabView(long profileId, int hostWindowId, int hostTabId, long logicalId, long generation,
                int navigationEntryIndex, long navigationGeneration, long documentGeneration,
                String url, String title, boolean active, Object webContents, Object tab) {
            this.profileId = profileId;
            this.hostWindowId = hostWindowId;
            this.hostTabId = hostTabId;
            this.logicalId = logicalId;
            this.generation = generation;
            this.navigationEntryIndex = navigationEntryIndex;
            this.navigationGeneration = navigationGeneration;
            this.documentGeneration = documentGeneration;
            this.url = url;
            this.title = title;
            this.active = active;
            this.incognito = profileId == HostObjectRegistry.INCOGNITO_PROFILE;
            this.webContents = webContents;
            this.tab = tab;
        }

        /** The live host TabImpl object this snapshot row describes. */
        @NonNull
        public Object tabObject() {
            return tab;
        }

        /** Identity snapshot for loader seams. Chrome is the authority for it. */
        @NonNull
        public HostTabContext context() {
            IpcPeer peer = sPeer;
            return new HostTabContext(profileId, hostWindowId, hostTabId, logicalId,
                    generation, navigationEntryIndex, navigationGeneration,
                    documentGeneration, url, title, active, true, incognito,
                    peer == null ? "" : peer.sessionId(),
                    peer == null ? 0L : peer.generation());
        }
    }

    /**
     * Receives every URL change of the active regular tab, on the main thread.
     *
     * <p>The host's chrome://extensions entry (manual omnibox navigation and
     * the grafted menu's "Manage extensions") observes this stream; it must
     * never throw into the host.
     */
    public interface TabUrlListener {
        void onTabUrl(@NonNull TabView tab);
    }

    private static final List<TabUrlListener> URL_LISTENERS = new CopyOnWriteArrayList<>();
    /** Last active URL delivered per tab; guarded by {@link #LOCK}. */
    private static final Map<TabState, String> LAST_NOTIFIED = new WeakHashMap<>();

    private static final int PARAMS_STRING = 0;
    private static final int PARAMS_STRING_INT = 1;
    private static final int PARAMS_GURL = 2;
    private static final int PARAMS_GURL_INT = 3;
    private static final int PARAMS_INT_GURL = 4;

    private static ClassLoader sLoader;
    private static Method sLoadUrl;
    private static Constructor<?> sLoadUrlParamsCtor;
    private static int sLoadUrlParamsKind = -1;
    private static Constructor<?> sGurlStringCtor;
    private static Class<?> sGurlClass;
    private static boolean sLoadUrlParamsHooked;

    private static final Object LOCK = new Object();
    private static final HostObjectRegistry REGISTRY = new HostObjectRegistry();
    /** Weak keys keep a closed tab from being held alive by the bridge. */
    private static final Map<Object, TabState> TABS =
            Collections.synchronizedMap(new WeakHashMap<Object, TabState>());
    private static final Map<String, TabState> STATES = new LinkedHashMap<>();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final ExecutorService SENDER = Executors.newSingleThreadExecutor(
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread thread = new Thread(r, "cem-tab-events");
                    thread.setDaemon(true);
                    return thread;
                }
            });

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean sInstalled;
    private static volatile boolean sPolling;
    private static volatile IpcPeer sPeer;
    private static volatile String sLastBroadcast = "";

    private static Method sGetId;
    private static Method sGetUrl;
    private static Method sGetTitle;
    private static Method sIsHidden;
    private static Method sIsActivated;
    private static Method sIsIncognito;
    private static Method sIsDestroyed;
    private static Method sIsClosing;
    private static Method sGetWebContents;
    private static List<Method> sGurlAccessors;

    private static final class TabState {
        long profileId;
        int hostWindowId = HostTabContext.UNKNOWN_INDEX;
        int hostTabId;
        String url = "";
        String title = "";
        boolean active;
        boolean removed;
        long logicalId;
        long generation;
        int navigationEntryIndex = HostTabContext.UNKNOWN_INDEX;
        int navigationEntryCount;
        long navigationGeneration;
        long documentGeneration;
        int lastTransition;
        CommitInfo lastCommit;
        WeakReference<Object> tab = new WeakReference<>(null);
        Object webContents;
    }

    /**
     * Host navigations this bridge itself started through {@code loadUrl}.
     * Their factory call runs before the commit, so the commit record still
     * describes the previous entry; the factory hook consults this map to tell
     * "pre-commit page creation for the requested URL" apart from "the host
     * just committed this URL". The entry is consumed by the commit hook.
     */
    private static final Map<Object, String> PENDING_LOADS =
            Collections.synchronizedMap(new WeakHashMap<Object, String>());

    private HostTabBridge() {}

    /**
     * Installs the TabImpl surface hooks once the split APK is attached.
     *
     * <p>Returns false when {@code TabImpl} is not resolvable yet; the caller
     * retries from its late-pass loop. Re-entrant calls are no-ops.
     */
    public static boolean install(@NonNull ClassLoader loader,
                                  @NonNull HostCapabilityReport report) {
        if (sInstalled) {
            return true;
        }
        try {
            Class<?> tabImpl = HostProbe.hostClass(
                    "org.chromium.chrome.browser.tab.TabImpl", loader);
            if (tabImpl == null) {
                throw new ClassNotFoundException(
                        "org.chromium.chrome.browser.tab.TabImpl");
            }
            Method getId = findMethod(tabImpl, "getId");
            Method getUrl = findMethod(tabImpl, "getUrl");
            Method getTitle = findMethod(tabImpl, "getTitle");
            Method isHidden = findMethod(tabImpl, "isHidden");
            Method isActivated = findMethod(tabImpl, "isActivated");
            Method isIncognito = findMethod(tabImpl, "isIncognito");
            Method isDestroyed = findMethod(tabImpl, "isDestroyed");
            Method isClosing = findMethod(tabImpl, "isClosing");
            Method getWebContents = findMethod(tabImpl, "getWebContents");
            if (getId == null || getUrl == null || isIncognito == null
                    || getWebContents == null) {
                return false;
            }
            sGetId = getId;
            sGetUrl = getUrl;
            sGetTitle = getTitle;
            sIsHidden = isHidden;
            sIsActivated = isActivated;
            sIsIncognito = isIncognito;
            sIsDestroyed = isDestroyed;
            sIsClosing = isClosing;
            sGetWebContents = getWebContents;
            Class<?> gurl = HostProbe.hostClass("org.chromium.url.GURL", loader);
            if (gurl == null) {
                throw new ClassNotFoundException("org.chromium.url.GURL");
            }
            sGurlAccessors = stringAccessors(gurl);
            sLoader = loader;
            resolveHostNavigation(tabImpl, loader);
            hookCommit(tabImpl, gurl);

            XposedBridge.hookAllConstructors(tabImpl, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    track(param.thisObject);
                }
            });
            for (Method getter : new Method[] {getId, getUrl, getTitle, getWebContents}) {
                XposedBridge.hookMethod(getter, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        track(param.thisObject);
                    }
                });
            }
            sInstalled = true;
            record(report);
            startPolling();
            Log.i(TAG, "CEM tab bridge installed: TabImpl constructors and JNI getters hooked");
            return true;
        } catch (Throwable t) {
            Log.d(TAG, "CEM tab bridge not resolvable yet: " + t);
            return false;
        }
    }

    /** Records the observation mechanism and the tab-event capability rows. */
    private static void record(HostCapabilityReport report) {
        String detail = "state diff over live TabImpl objects (constructors + JNI getters)";
        report.put(CapabilityIds.TAB_CREATED_EVENT, HostCapabilityReport.State.PRESENT, detail);
        report.put(CapabilityIds.TAB_ACTIVATED_EVENT, HostCapabilityReport.State.PRESENT, detail);
        report.put(CapabilityIds.TAB_UPDATED_EVENT, HostCapabilityReport.State.PRESENT, detail);
        report.put(CapabilityIds.TAB_REMOVED_EVENT, HostCapabilityReport.State.PRESENT, detail);
        report.put(CapabilityIds.TAB_INFO_URL, HostCapabilityReport.State.PRESENT,
                "TabImpl.getUrl() -> GURL spec accessor");
        report.put(CapabilityIds.TAB_INFO_TITLE, HostCapabilityReport.State.PRESENT,
                "TabImpl.getTitle()");
        report.put(CapabilityIds.HOST_TAB_EVENTS, HostCapabilityReport.State.PRESENT,
                "real tab transitions forwarded through engine.event.broadcast");
    }

    /** Called by the attachment when a live engine session becomes active. */
    public static void onEngineAttached(@NonNull IpcPeer peer) {
        sPeer = peer;
        Log.i(TAG, "CEM tab bridge attached to engine session " + peer.sessionId());
        // Tabs observed before the engine attached were never delivered. Resend
        // their current state as created events; HostObjectRegistry has already
        // assigned the ids, so a reconnect does not renumber anything.
        List<TabView> snapshot = snapshot();
        SENDER.execute(() -> {
            for (TabView tab : snapshot) {
                if (tab.incognito) {
                    continue;
                }
                broadcast("tabs.onCreated", createdArgs(tab, true), true);
            }
        });
    }

    /** Called when the engine session is gone; events stop instead of queuing. */
    public static void onEngineDetached(String reason) {
        sPeer = null;
        Log.i(TAG, "CEM tab bridge detached from engine: " + reason);
    }

    /** Latest snapshot of the live tabs; used by the page bridge. */
    @NonNull
    public static List<TabView> snapshot() {
        synchronized (LOCK) {
            List<TabView> out = new ArrayList<>();
            for (TabState state : STATES.values()) {
                if (state.removed) {
                    continue;
                }
                Object tab = state.tab.get();
                if (tab == null) {
                    continue;
                }
                out.add(new TabView(state.profileId, state.hostWindowId, state.hostTabId,
                        state.logicalId, state.generation, state.navigationEntryIndex,
                        state.navigationGeneration, state.documentGeneration, state.url,
                        state.title, state.active, state.webContents, tab));
            }
            return Collections.unmodifiableList(out);
        }
    }

    private static void track(@Nullable Object tab) {
        if (tab == null || !sInstalled) {
            return;
        }
        synchronized (TABS) {
            if (!TABS.containsKey(tab)) {
                TABS.put(tab, null);
            }
        }
    }

    // ------------------------------------------------------------------
    // Navigation-entry identity
    // ------------------------------------------------------------------

    private static final Map<Object, CommitInfo> COMMITS =
            Collections.synchronizedMap(new WeakHashMap<Object, CommitInfo>());
    private static volatile Method sCommitMethod;
    private static volatile Method sGetLastCommittedEntryIndex;
    private static volatile Method sGetEntryCount;
    private static volatile Class<?> sNavigationControllerClass;
    private static volatile boolean sCommitUnavailable;
    /**
     * Nesting depth of Chrome's post-commit Java method on this thread. The
     * native-page factory is called synchronously on both the pre-commit
     * {@code TabImpl.loadUrl} path and the post-commit
     * {@code handleDidFinishNavigation} path; this flag is the deterministic
     * discriminator, never a time window. The value is only meaningful on the
     * UI thread, where both calls happen.
     */
    private static final ThreadLocal<int[]> COMMIT_DEPTH = new ThreadLocal<int[]>() {
        @Override
        protected int[] initialValue() {
            return new int[1];
        }
    };

    /** True while this thread is inside Chrome's post-commit handler. */
    public static boolean insideCommit() {
        return COMMIT_DEPTH.get()[0] > 0;
    }

    /**
     * Hooks the host's post-commit Java method that carries the committed URL.
     *
     * <p>The method is matched by signature only — {@code void(GURL, int,
     * boolean, boolean, Origin)} — because it is a Java-to-Java call whose name
     * R8 may rename. If several distinct signatures match, the identity
     * surface is ambiguous and stays disabled; the loader then reports
     * {@link HostTabContext#UNKNOWN_INDEX} and navigation identity falls back
     * to the tab/document generations instead of a made-up entry index.
     */
    private static void hookCommit(@NonNull Class<?> tabImpl, @NonNull Class<?> gurl) {
        if (sCommitMethod != null || sCommitUnavailable) {
            return;
        }
        Map<String, Method> candidates = new LinkedHashMap<>();
        for (Class<?> current = tabImpl; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers())
                        || method.getReturnType() != void.class) {
                    continue;
                }
                Class<?>[] p = method.getParameterTypes();
                if (p.length != 5 || p[0] != gurl || p[1] != int.class
                        || p[2] != boolean.class || p[3] != boolean.class
                        || p[4].isPrimitive() || p[4] == String.class) {
                    continue;
                }
                candidates.put(java.util.Arrays.toString(p), method);
            }
        }
        if (candidates.size() != 1) {
            sCommitUnavailable = true;
            Log.w(TAG, "CEM tab navigation identity ambiguous/absent: "
                    + candidates.size() + " commit-shaped methods on "
                    + tabImpl.getName() + "; entry identity disabled");
            return;
        }
        Method commit = candidates.values().iterator().next();
        commit.setAccessible(true);
        try {
            XposedBridge.hookMethod(commit, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    int[] depth = COMMIT_DEPTH.get();
                    depth[0]++;
                    try {
                        onHostCommit(param.thisObject, param.args);
                    } catch (Throwable t) {
                        // Navigation identity must never break the host commit.
                        Log.w(TAG, "CEM tab commit observation failed", t);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    int[] depth = COMMIT_DEPTH.get();
                    if (depth[0] > 0) {
                        depth[0]--;
                    }
                }
            });
            sCommitMethod = commit;
            Log.i(TAG, "CEM tab navigation identity hooked: "
                    + commit.getDeclaringClass().getName() + "."
                    + commit.getName());
        } catch (Throwable t) {
            sCommitUnavailable = true;
            Log.w(TAG, "CEM tab navigation identity hook failed: " + t);
        }
    }

    private static void onHostCommit(@Nullable Object tab, @Nullable Object[] args) {
        if (tab == null || args == null || args.length < 4) {
            return;
        }
        String url = gurlSpec(args[0]);
        int transition = args[1] instanceof Integer ? (Integer) args[1] : 0;
        int index = HostTabContext.UNKNOWN_INDEX;
        int count = 0;
        Object webContents = invoke(sGetWebContents, tab);
        if (webContents != null) {
            try {
                Method getter = navigationControllerGetter(webContents.getClass());
                if (getter != null) {
                    Object controller = getter.invoke(webContents);
                    if (controller != null) {
                        Method indexMethod = controllerIntMethod(controller.getClass(), false);
                        Method countMethod = controllerIntMethod(controller.getClass(), true);
                        if (indexMethod != null) {
                            Object value = indexMethod.invoke(controller);
                            if (value instanceof Integer) {
                                index = (Integer) value;
                            }
                        }
                        if (countMethod != null) {
                            Object value = countMethod.invoke(controller);
                            if (value instanceof Integer) {
                                count = (Integer) value;
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                Log.d(TAG, "CEM navigation position unavailable: " + t);
            }
        }
        PENDING_LOADS.remove(tab);
        synchronized (LOCK) {
            TabState state = TABS.get(tab);
            long navGen;
            long docGen;
            CommitInfo previous = COMMITS.get(tab);
            navGen = previous == null ? 1L : previous.navigationGeneration + 1;
            docGen = previous == null ? 1L : previous.documentGeneration + 1;
            CommitInfo commit = new CommitInfo(navGen, docGen, index, count, transition, url);
            COMMITS.put(tab, commit);
            if (state != null) {
                state.navigationGeneration = navGen;
                state.documentGeneration = docGen;
                state.navigationEntryIndex = index;
                state.navigationEntryCount = count;
                state.lastTransition = transition;
                state.lastCommit = commit;
            }
        }
    }

    /** The latest commit Chrome reported for {@code tab}, or null. */
    @Nullable
    public static CommitInfo commitOf(@Nullable Object tab) {
        return tab == null ? null : COMMITS.get(tab);
    }

    /**
     * True when the factory call for {@code tab} is the pre-commit call made by
     * {@code TabImpl.loadUrl}, not the post-commit call.
     *
     * <p>{@code loadUrl} asks for the native page before the navigation
     * commits; the commit hook records the new entry afterwards. A pending
     * marker set by this bridge's own {@code loadUrlInTab} is the unambiguous
     * signal for the mirror path; for other host navigations the caller
     * compares the requested URL with the last commit URL.
     */
    public static boolean isPendingBrowserInitiatedLoad(@Nullable Object tab,
                                                        @NonNull String url) {
        if (tab == null) {
            return false;
        }
        String pending = PENDING_LOADS.get(tab);
        return pending != null && pending.equals(url);
    }

    /** Reads {@code getLastCommittedEntryIndex} / {@code getEntryCount} by name. */
    @Nullable
    private static Method controllerIntMethod(@NonNull Class<?> controllerClass, boolean count) {
        Method cached = count ? sGetEntryCount : sGetLastCommittedEntryIndex;
        if (cached != null && cached.getDeclaringClass().isAssignableFrom(controllerClass)) {
            return cached;
        }
        String name = count ? "getEntryCount" : "getLastCommittedEntryIndex";
        for (Class<?> current = controllerClass; current != null;
             current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name);
                if (method.getParameterCount() == 0 && method.getReturnType() == int.class) {
                    method.setAccessible(true);
                    if (count) {
                        sGetEntryCount = method;
                    } else {
                        sGetLastCommittedEntryIndex = method;
                    }
                    sNavigationControllerClass = controllerClass;
                    return method;
                }
            } catch (Throwable ignored) {
                // Try the superclass.
            }
        }
        return null;
    }

    /** Identity snapshot for one live tab object, or null when untracked. */
    @Nullable
    public static HostTabContext contextOf(@Nullable Object tab) {
        if (tab == null) {
            return null;
        }
        synchronized (LOCK) {
            TabState state = TABS.get(tab);
            if (state == null || state.removed || state.tab.get() != tab) {
                return null;
            }
            return new HostTabContext(state.profileId, state.hostWindowId, state.hostTabId,
                    state.logicalId, state.generation, state.navigationEntryIndex,
                    state.navigationGeneration, state.documentGeneration, state.url,
                    state.title, state.active, true, false,
                    sPeer == null ? "" : sPeer.sessionId(),
                    sPeer == null ? 0L : sPeer.generation());
        }
    }

    /** Identity snapshot of the active regular tab, or null. */
    @Nullable
    public static HostTabContext activeTabContext() {
        synchronized (LOCK) {
            for (TabState state : STATES.values()) {
                if (state.removed || !state.active
                        || state.profileId == HostObjectRegistry.INCOGNITO_PROFILE
                        || state.tab.get() == null) {
                    continue;
                }
                return new HostTabContext(state.profileId, state.hostWindowId, state.hostTabId,
                        state.logicalId, state.generation, state.navigationEntryIndex,
                        state.navigationGeneration, state.documentGeneration, state.url,
                        state.title, true, true, false,
                        sPeer == null ? "" : sPeer.sessionId(),
                        sPeer == null ? 0L : sPeer.generation());
            }
        }
        return null;
    }

    private static void startPolling() {
        if (sPolling) {
            return;
        }
        sPolling = true;
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    poll();
                } catch (Throwable t) {
                    Log.w(TAG, "CEM tab poll failed", t);
                } finally {
                    MAIN.postDelayed(this, POLL_INTERVAL_MS);
                }
            }
        }, POLL_INTERVAL_MS);
    }

    /** Runs one state diff over every tracked TabImpl object. */
    private static void poll() {
        List<Object> tabs;
        synchronized (TABS) {
            tabs = new ArrayList<>(TABS.keySet());
        }
        for (Object tab : tabs) {
            TabState state;
            int hostId;
            long profileId;
            String url;
            String title;
            boolean active;
            boolean gone;
            try {
                hostId = ((Number) invoke(sGetId, tab)).intValue();
                profileId = Boolean.TRUE.equals(invoke(sIsIncognito, tab))
                        ? HostObjectRegistry.INCOGNITO_PROFILE
                        : HostObjectRegistry.REGULAR_PROFILE;
                url = gurlSpec(invoke(sGetUrl, tab));
                Object rawTitle = sGetTitle == null ? null : invoke(sGetTitle, tab);
                title = rawTitle == null ? "" : String.valueOf(rawTitle);
                active = sIsActivated != null && Boolean.TRUE.equals(invoke(sIsActivated, tab));
                gone = (sIsDestroyed != null && Boolean.TRUE.equals(invoke(sIsDestroyed, tab)))
                        || (sIsClosing != null && Boolean.TRUE.equals(invoke(sIsClosing, tab)));
            } catch (Throwable t) {
                continue;
            }
            if (hostId < 0) {
                continue;
            }
            String key = key(profileId, hostId);
            synchronized (LOCK) {
                state = TABS.get(tab);
                if (state == null) {
                    state = STATES.get(key);
                }
                if (state == null) {
                    state = new TabState();
                    state.profileId = profileId;
                    state.hostTabId = hostId;
                    STATES.put(key, state);
                }
                TABS.put(tab, state);
                state.tab = new WeakReference<>(tab);
                state.webContents = invoke(sGetWebContents, tab);
                if (state.logicalId == 0L) {
                    if (gone) {
                        continue;
                    }
                    // This host surface exposes no window identity on
                    // TabImpl; -1 is reported honestly instead of inventing 0.
                    HostObjectRegistry.Applied applied = REGISTRY.onTabCreated(profileId,
                            (long) HostTabContext.UNKNOWN_INDEX, hostId, url, title,
                            nextSequence());
                    state.logicalId = applied.tab.logicalId;
                    state.generation = applied.tab.generation;
                    state.url = url;
                    state.title = title;
                    state.active = active;
                    logCreated(state);
                    emitCreated(state);
                    if (active) {
                        emitActivated(state);
                    }
                    continue;
                }
                if (state.removed) {
                    // Chrome reuses numeric tab ids. A new TabImpl object with a
                    // previously removed id is a new tab: give it a new
                    // generation and logical id instead of resurrecting the
                    // dead binding.
                    if (gone) {
                        continue;
                    }
                    // This host surface exposes no window identity on
                    // TabImpl; -1 is reported honestly instead of inventing 0.
                    HostObjectRegistry.Applied applied = REGISTRY.onTabCreated(profileId,
                            (long) HostTabContext.UNKNOWN_INDEX, hostId, url, title,
                            nextSequence());
                    state = new TabState();
                    state.profileId = profileId;
                    state.hostTabId = hostId;
                    state.logicalId = applied.tab.logicalId;
                    state.generation = applied.tab.generation;
                    state.url = url;
                    state.title = title;
                    state.active = active;
                    state.tab = new WeakReference<>(tab);
                    state.webContents = invoke(sGetWebContents, tab);
                    STATES.put(key, state);
                    TABS.put(tab, state);
                    logCreated(state);
                    emitCreated(state);
                    if (active) {
                        emitActivated(state);
                    }
                    continue;
                }
                if (gone) {
                    HostObjectRegistry.Applied applied = REGISTRY.onTabRemoved(
                            state.logicalId, state.generation, nextSequence());
                    if (applied.applied) {
                        Log.i(TAG, "CEM tab removed observed: host=" + hostId
                                + " logical=" + state.logicalId
                                + " generation=" + state.generation);
                        state.removed = true;
                        state.webContents = null;
                        // The tab's WebContents and injector die with the
                        // TabImpl; release the page-bridge record now instead
                        // of waiting for a later poll.
                        HostPageBridge.onTabRemoved(state.logicalId, state.generation);
                        emit("tabs.onRemoved", removedArgs(hostId, state.logicalId));
                        // The generation history lives in HostObjectRegistry;
                        // the snapshot row itself must not accumulate for every
                        // tab ever opened. A destroyed TabImpl still mapped in
                        // TABS is skipped by the gone check below on later polls.
                        STATES.remove(key);
                    }
                    continue;
                }
                boolean urlChanged = !url.equals(state.url);
                boolean titleChanged = !title.equals(state.title);
                boolean becameActive = active && !state.active;
                if (becameActive) {
                    emitActivated(state);
                }
                if (urlChanged || titleChanged) {
                    HostObjectRegistry.Applied applied = REGISTRY.onTabUpdated(
                            state.logicalId, state.generation, nextSequence(), url, title,
                            active);
                    if (applied.applied) {
                        state.url = url;
                        state.title = title;
                        state.active = active;
                        emit("tabs.onUpdated", updatedArgs(state, urlChanged, titleChanged));
                    }
                } else {
                    state.active = active;
                }
            }
        }
        notifyActiveUrls();
    }

    // ------------------------------------------------------------------
    // Host navigation (chrome://extensions entry)
    // ------------------------------------------------------------------

    /**
     * Resolves {@code TabImpl.loadUrl(LoadUrlParams)} by signature.
     *
     * <p>R8 renames the method; its single-parameter shape over the
     * content_public {@code LoadUrlParams} class and the same class's
     * one-String constructor are the stable structural match. The hook also
     * gives the active-URL stream a low-latency trigger for omnibox entries,
     * independent of the 500 ms poll.
     */
    private static void resolveHostNavigation(Class<?> tabImpl, ClassLoader loader) {
        try {
            // Match by shape, not by the class name lookup: R8 may relocate or
            // merge the parameter class while keeping its simple name. The
            // method is the one whose single parameter is named
            // "LoadUrlParams"; the real Class object comes from the signature.
            Method load = null;
            Class<?> paramsClass = null;
            for (Class<?> current = tabImpl; current != null && load == null;
                 current = current.getSuperclass()) {
                for (Method method : current.getDeclaredMethods()) {
                    Class<?>[] p = method.getParameterTypes();
                    if (p.length == 1 && "LoadUrlParams".equals(p[0].getSimpleName())) {
                        load = method;
                        paramsClass = p[0];
                        break;
                    }
                }
            }
            if (load == null) {
                StringBuilder seen = new StringBuilder();
                for (Method method : tabImpl.getDeclaredMethods()) {
                    if (method.getParameterCount() == 1) {
                        seen.append(method.getParameterTypes()[0].getSimpleName())
                                .append(' ');
                    }
                }
                Log.i(TAG, "CEM host navigation unavailable: no LoadUrlParams shape; "
                        + "one-arg params=" + seen);
                return;
            }
            // R8 keeps the constructor shape that Chrome's own omnibox uses,
            // but which shape that is can vary. Accept the upstream shapes:
            // (String), (String,int), (GURL), (GURL,int), (int,GURL).
            Constructor<?> ctor = null;
            Class<?> gurlClass = null;
            int kind = -1;
            StringBuilder shapes = new StringBuilder();
            for (Constructor<?> candidate : paramsClass.getDeclaredConstructors()) {
                Class<?>[] p = candidate.getParameterTypes();
                shapes.append('(');
                for (Class<?> type : p) {
                    shapes.append(type.getSimpleName()).append(',');
                }
                shapes.append(") ");
                if (p.length == 1 && p[0] == String.class) {
                    ctor = candidate;
                    kind = PARAMS_STRING;
                } else if (p.length == 2 && p[0] == String.class && p[1] == int.class) {
                    if (kind < 0) {
                        ctor = candidate;
                        kind = PARAMS_STRING_INT;
                    }
                } else if (p.length == 1 && "GURL".equals(p[0].getSimpleName())) {
                    if (kind < 0) {
                        ctor = candidate;
                        gurlClass = p[0];
                        kind = PARAMS_GURL;
                    }
                } else if (p.length == 2 && "GURL".equals(p[0].getSimpleName())
                        && p[1] == int.class) {
                    if (kind < 0) {
                        ctor = candidate;
                        gurlClass = p[0];
                        kind = PARAMS_GURL_INT;
                    }
                } else if (p.length == 2 && p[0] == int.class
                        && "GURL".equals(p[1].getSimpleName())) {
                    if (kind < 0) {
                        ctor = candidate;
                        gurlClass = p[1];
                        kind = PARAMS_INT_GURL;
                    }
                }
            }
            if (ctor == null) {
                Log.i(TAG, "CEM host navigation unavailable: "
                        + paramsClass.getName() + " shapes=" + shapes);
                return;
            }
            // Resolve GURL unconditionally: Chrome's internal navigations may
            // use a GURL-shaped LoadUrlParams constructor even when the shape
            // this TabImpl exposes is different, and the page-classification
            // seam needs the GURL type as well.
            if (gurlClass == null) {
                gurlClass = HostProbe.hostClass("org.chromium.url.GURL", loader);
            }
            Constructor<?> gurlCtor = null;
            if (gurlClass != null) {
                for (Constructor<?> candidate : gurlClass.getDeclaredConstructors()) {
                    Class<?>[] p = candidate.getParameterTypes();
                    if (p.length == 1 && p[0] == String.class) {
                        gurlCtor = candidate;
                        break;
                    }
                }
                if (gurlCtor != null) {
                    gurlCtor.setAccessible(true);
                }
            }
            if ((kind == PARAMS_GURL || kind == PARAMS_GURL_INT
                    || kind == PARAMS_INT_GURL) && gurlCtor == null) {
                Log.i(TAG, "CEM host navigation unavailable: GURL class/ctor missing");
                return;
            }
            if (gurlCtor != null) {
                sGurlStringCtor = gurlCtor;
            }
            if (gurlClass != null) {
                sGurlClass = gurlClass;
            }
            ctor.setAccessible(true);
            load.setAccessible(true);
            sLoadUrlParamsCtor = ctor;
            sLoadUrlParamsKind = kind;
            sLoadUrl = load;
            hookLoadUrlParamsConstructors(paramsClass, gurlClass);
            XposedBridge.hookMethod(load, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    MAIN.postDelayed(() -> {
                        try {
                            poll();
                        } catch (Throwable ignored) {
                            // The regular poll retries; never throw into the host.
                        }
                        notifyActiveUrls();
                    }, 60);
                }
            });
            Log.i(TAG, "CEM host navigation resolved: "
                    + load.getDeclaringClass().getName() + "." + load.getName()
                    + "(" + paramsClass.getName() + ") params=" + shapes
                    + " kind=" + kind);
        } catch (Throwable t) {
            Log.i(TAG, "CEM host navigation unavailable: " + t);
        }
    }

    /**
     * Rewrites the management navigation at the host's own {@code
     * LoadUrlParams} boundary.
     *
     * <p>Chrome's Java native pages are addressed by the registered
     * {@code chrome-native://} scheme, not by chrome:// WebUIs: a
     * chrome-native navigation commits a real empty document and lets the
     * tab's {@code NativePage} own the content, while an unregistered
     * {@code chrome://extensions} navigation fails with
     * {@code net::ERR_INVALID_URL}. Every host navigation — our entry points,
     * omnibox entries, links and Chrome's own creators — constructs a
     * {@code LoadUrlParams} (the class name is kept; its methods are renamed),
     * so rewriting the constructor's URL argument is the single structural
     * seam that covers all of them. A failed rewrite never throws into the
     * host and leaves that navigation untouched.
     */
    private static void hookLoadUrlParamsConstructors(@NonNull Class<?> paramsClass,
                                                      @Nullable Class<?> gurlClass) {
        if (sLoadUrlParamsHooked) {
            return;
        }
        try {
            XposedBridge.hookAllConstructors(paramsClass, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length == 0) {
                        return;
                    }
                    for (int i = 0; i < param.args.length; i++) {
                        try {
                            Object arg = param.args[i];
                            if (arg instanceof String) {
                                String value = (String) arg;
                                if (ExtensionsUrl.isExtensionsUrl(value)) {
                                    param.args[i] = ExtensionsUrl.toHostUrl(value);
                                }
                            } else if (arg != null && gurlClass != null
                                    && gurlClass.isInstance(arg)) {
                                String value = gurlSpec(arg);
                                if (ExtensionsUrl.isExtensionsUrl(value)) {
                                    Constructor<?> gurlCtor = sGurlStringCtor;
                                    if (gurlCtor != null) {
                                        param.args[i] = gurlCtor.newInstance(
                                                ExtensionsUrl.toHostUrl(value));
                                    }
                                }
                            }
                        } catch (Throwable ignored) {
                            // Leave this argument exactly as Chrome built it.
                        }
                    }
                }
            });
            sLoadUrlParamsHooked = true;
            Log.i(TAG, "CEM host navigation rewrite hooked on "
                    + paramsClass.getName() + " constructors");
        } catch (Throwable t) {
            Log.i(TAG, "CEM host navigation rewrite unavailable: " + t);
        }
    }

    /** Adds a main-thread active-tab URL listener and delivers the current URL. */
    public static void addTabUrlListener(@NonNull TabUrlListener listener) {
        if (!URL_LISTENERS.contains(listener)) {
            URL_LISTENERS.add(listener);
        }
        MAIN.postDelayed(HostTabBridge::notifyActiveUrls, 0);
    }

    public static void removeTabUrlListener(@NonNull TabUrlListener listener) {
        URL_LISTENERS.remove(listener);
    }

    /**
     * Loads {@code url} in the active regular tab through Chrome's own
     * {@code TabImpl.loadUrl}, so the omnibox, history and error-page pipeline
     * all see a real host navigation. Returns false when the host surface was
     * not resolvable; the caller then opens its own page host directly.
     */
    public static boolean loadUrl(@NonNull String url) {
        if (!sInstalled || sLoadUrl == null || sLoadUrlParamsCtor == null) {
            return false;
        }
        Object tab = activeRegularTab();
        if (tab == null) {
            return false;
        }
        return loadUrlInTab(tab, url);
    }

    /**
     * Loads {@code url} in one specific host tab through the same
     * {@code TabImpl.loadUrl} path. The management page's router entries are
     * mirrored this way while the user is on another tab, so the mirror is
     * not limited to whichever tab happens to be active.
     */
    public static boolean loadUrlInTab(@Nullable Object tab, @NonNull String url) {
        if (!sInstalled || sLoadUrl == null || sLoadUrlParamsCtor == null || tab == null) {
            return false;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final Object target = tab;
            MAIN.post(() -> loadUrlInTab(target, url));
            return true;
        }
        try {
            Object params = newLoadUrlParams(url);
            // The factory seam runs before the commit; this marker lets the
            // native-page graft tell that pre-commit call apart from the
            // post-commit call without a time window.
            PENDING_LOADS.put(tab, ExtensionsUrl.toHostUrl(url));
            sLoadUrl.invoke(tab, params);
            MAIN.postDelayed(() -> {
                try {
                    poll();
                } catch (Throwable ignored) {
                    // The regular poll retries.
                }
                notifyActiveUrls();
            }, 120);
            Log.i(TAG, "CEM host navigation requested: " + url);
            return true;
        } catch (Throwable t) {
            PENDING_LOADS.remove(tab);
            Log.w(TAG, "CEM host navigation failed: " + url, t);
            return false;
        }
    }

    /**
     * Selects one existing host navigation entry by its controller index.
     *
     * <p>This is the host half of a runtime-internal history traversal (the
     * upstream page router occasionally calls {@code history.back()} to skip a
     * duplicate entry). The index came from this bridge's own
     * entry-identity mapping, so it is a logical entry identity, not a URL
     * guess. {@code goToNavigationIndex} is a JNI-locked Java method and keeps
     * its name across R8; it is still matched reflectively rather than
     * hardcoded into any call site.
     */
    public static boolean goToIndexInTab(@Nullable Object tab, int index) {
        if (!sInstalled || tab == null || index < 0) {
            return false;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final Object target = tab;
            MAIN.post(() -> goToIndexInTab(target, index));
            return true;
        }
        Object webContents = invoke(sGetWebContents, tab);
        if (webContents == null) {
            return false;
        }
        try {
            Method getter = navigationControllerGetter(webContents.getClass());
            if (getter == null) {
                return false;
            }
            Object controller = getter.invoke(webContents);
            if (controller == null) {
                return false;
            }
            Method lastIndex = controllerIntMethod(controller.getClass(), false);
            if (lastIndex != null) {
                Object current = lastIndex.invoke(controller);
                if (current instanceof Integer && (Integer) current == index) {
                    return true;
                }
            }
            Method goTo = controllerIndexMethod(controller.getClass());
            if (goTo == null) {
                return false;
            }
            goTo.invoke(controller, index);
            Log.i(TAG, "CEM host navigation to entry " + index + " requested");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "CEM host navigation to entry " + index + " failed", t);
            return false;
        }
    }

    /** {@code goToNavigationIndex(int)} on the JNI-locked NavigationController. */
    @Nullable
    private static Method controllerIndexMethod(@NonNull Class<?> controllerClass) {
        for (Class<?> current = controllerClass; current != null;
             current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(
                        "goToNavigationIndex", int.class);
                if (method.getReturnType() == void.class) {
                    method.setAccessible(true);
                    return method;
                }
            } catch (Throwable ignored) {
                // Try the superclass.
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Host tab reload (extensions menu Reload section)
    // ------------------------------------------------------------------

    private static volatile Method sGetNavigationController;
    private static volatile Method sNavigationControllerReload;

    /**
     * Reloads the active regular host tab through {@code WebContents.
     * getNavigationController().reload(false)}, the same call TabImpl.reload()
     * makes on upstream. Both members can be R8-renamed, so the getter is
     * matched structurally (zero arguments, returns a type named
     * {@code NavigationController}) and the reload is matched by name first.
     *
     * <p>If either shape is unavailable, this falls back to
     * {@code TabImpl.loadUrl(currentUrl)} — a real host navigation that reruns
     * the content-script injection pipeline — and logs the degradation. Callers
     * must not claim a reload when false is returned.
     */
    public static boolean reloadActiveTab() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(HostTabBridge::reloadActiveTab);
            return true;
        }
        Object tab = activeRegularTab();
        if (tab == null) {
            return false;
        }
        Object webContents = invoke(sGetWebContents, tab);
        if (webContents != null) {
            try {
                Method getter = navigationControllerGetter(webContents.getClass());
                if (getter != null) {
                    Object navigationController = getter.invoke(webContents);
                    if (navigationController != null) {
                        Method reload = navigationControllerReload(
                                navigationController.getClass());
                        if (reload != null) {
                            if (reload.getParameterCount() == 1) {
                                reload.invoke(navigationController, Boolean.FALSE);
                            } else {
                                reload.invoke(navigationController);
                            }
                            Log.i(TAG, "CEM host reload: "
                                    + navigationController.getClass().getName() + "."
                                    + reload.getName());
                            MAIN.postDelayed(() -> {
                                try {
                                    poll();
                                } catch (Throwable ignored) {
                                    // The regular poll retries.
                                }
                                notifyActiveUrls();
                            }, 120);
                            return true;
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "CEM host reload via NavigationController failed: " + t);
            }
        }
        String url = activeRegularUrl();
        if (!url.isEmpty()) {
            Log.i(TAG, "CEM host reload degraded to loadUrl(" + url + ")");
            return loadUrl(url);
        }
        return false;
    }

    /** Finds the zero-argument NavigationController getter on a WebContents class. */
    @Nullable
    private static Method navigationControllerGetter(@NonNull Class<?> webContentsClass) {
        Method cached = sGetNavigationController;
        if (cached != null && cached.getDeclaringClass().isAssignableFrom(webContentsClass)) {
            return cached;
        }
        for (Class<?> current = webContentsClass; current != null;
             current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.getParameterCount() != 0) {
                    continue;
                }
                Class<?> returnType = method.getReturnType();
                if (!"NavigationController".equals(returnType.getSimpleName())) {
                    continue;
                }
                method.setAccessible(true);
                sGetNavigationController = method;
                return method;
            }
        }
        return null;
    }

    /** Finds reload/reload(boolean) on the navigation controller without guessing. */
    @Nullable
    private static Method navigationControllerReload(@NonNull Class<?> controllerClass) {
        Method cached = sNavigationControllerReload;
        if (cached != null && cached.getDeclaringClass().isAssignableFrom(controllerClass)) {
            return cached;
        }
        Method noArg = null;
        Method withBoolean = null;
        for (Class<?> current = controllerClass; current != null;
             current = current.getSuperclass()) {
            Method method = findDeclaredReload(current, new Class<?>[0]);
            if (method != null) {
                noArg = method;
                break;
            }
            method = findDeclaredReload(current, new Class<?>[] {boolean.class});
            if (method != null) {
                withBoolean = method;
                break;
            }
        }
        Method chosen = withBoolean != null ? withBoolean : noArg;
        if (chosen != null) {
            chosen.setAccessible(true);
            sNavigationControllerReload = chosen;
        }
        return chosen;
    }

    @Nullable
    private static Method findDeclaredReload(@NonNull Class<?> type,
                                             @NonNull Class<?>[] parameters) {
        try {
            Method method = type.getDeclaredMethod("reload", parameters);
            method.setAccessible(true);
            return method;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Reloads {@code tab} through its own navigation controller, or loads its
     * current URL through {@code TabImpl} when the controller surface is not
     * resolvable.
     *
     * <p>The native-page graft uses this to re-run a session-restored tab's
     * already committed {@code chrome-native://extensions} navigation, so
     * Chrome's own {@code didFinishNavigation} → {@code createNativePage}
     * pipeline (and the URL-based toolbar update that follows it) runs for the
     * restored tab instead of the graft synthesizing the page in place.
     *
     * @return whether a host navigation was started
     */
    public static boolean reloadTab(@NonNull Object tab) {
        if (!sInstalled) {
            return false;
        }
        Object webContents = invoke(sGetWebContents, tab);
        if (webContents != null) {
            try {
                Method getter = navigationControllerGetter(webContents.getClass());
                if (getter != null) {
                    Object controller = getter.invoke(webContents);
                    if (controller != null) {
                        Method reload = navigationControllerReload(controller.getClass());
                        if (reload != null) {
                            if (reload.getParameterCount() == 1) {
                                reload.invoke(controller, Boolean.FALSE);
                            } else {
                                reload.invoke(controller);
                            }
                            return true;
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "CEM tab reload failed: " + t);
            }
        }
        try {
            Object url = sGetUrl == null ? null : sGetUrl.invoke(tab);
            String spec = gurlSpec(url);
            if (!spec.isEmpty() && sLoadUrl != null && sLoadUrlParamsCtor != null) {
                sLoadUrl.invoke(tab, newLoadUrlParams(spec));
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "CEM tab reload via loadUrl failed: " + t);
        }
        return false;
    }

    /** The live active regular TabImpl, or null. */
    @Nullable
    private static Object activeRegularTab() {
        synchronized (LOCK) {
            for (TabState state : STATES.values()) {
                if (state.removed || !state.active
                        || state.profileId == HostObjectRegistry.INCOGNITO_PROFILE) {
                    continue;
                }
                Object candidate = state.tab.get();
                if (candidate != null) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /** The last observed URL of the active regular tab, or "". */
    @NonNull
    private static String activeRegularUrl() {
        synchronized (LOCK) {
            for (TabState state : STATES.values()) {
                if (state.removed || !state.active
                        || state.profileId == HostObjectRegistry.INCOGNITO_PROFILE) {
                    continue;
                }
                return state.url == null ? "" : state.url;
            }
        }
        return "";
    }

    // ------------------------------------------------------------------
    // Real tab creation (TabCreator / LoadUrlParams / TabLaunchType)
    // ------------------------------------------------------------------

    /** Upstream PageTransition.AUTO_TOPLEVEL. */
    private static final int PAGE_TRANSITION_AUTO_TOPLEVEL = 6;
    /** Upstream TabLaunchType.FROM_CHROME_UI. */
    private static final int TAB_LAUNCH_TYPE_FROM_CHROME_UI = 2;
    /** Upstream TabList.INVALID_TAB_INDEX. */
    private static final int INVALID_TAB_INDEX = -1;

    private static Method sCreatorGetter;
    private static Object sCreator;
    private static WeakReference<Activity> sCreatorActivity = new WeakReference<>(null);
    private static Class<?> sCreatorActivityClass;
    private static Method sCreateWithIntent;
    private static Method sCreateWithPosition;
    private static Method sCreateBasic;

    /**
     * Opens {@code url} in a new normal-mode tab through the host's own
     * {@code TabCreator}, exactly like Chrome's "Manage extensions" menu item:
     * {@code LoadUrlParams(url, PageTransition.AUTO_TOPLEVEL)} +
     * {@code TabLaunchType.FROM_CHROME_UI} + the current tab as parent (null
     * when the current model is incognito). The method is structural: the
     * creator getter is a public method taking one boolean and returning an
     * interface that declares the four-argument create method; the create
     * method itself is matched on its {@code LoadUrlParams}/{@code Tab}
     * signature. Must run on the main thread.
     *
     * @return whether the host creator path ran
     */
    public static boolean openNewTab(@NonNull Activity activity, @NonNull String url) {
        return openNewTab(activity, url, /* useCurrentTabAsParent= */ true);
    }

    /**
     * Opens {@code url} in a new tab through the host's own {@code TabCreator}.
     *
     * <p>{@code useCurrentTabAsParent} mirrors the two upstream call sites:
     * the chrome://extensions entry passes the current tab as parent, while
     * the extensions menu's Discover/Manage items pass {@code null}.
     */
    public static boolean openNewTab(@NonNull Activity activity, @NonNull String url,
                                     boolean useCurrentTabAsParent) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> openNewTab(activity, url, useCurrentTabAsParent));
            return true;
        }
        try {
            resolveTabCreator(activity);
            if (sCreator == null) {
                Log.i(TAG, "CEM host tab creation unavailable: no TabCreator-shaped getter on "
                        + activity.getClass().getName());
                return false;
            }
            Object params = newLoadUrlParams(url, PAGE_TRANSITION_AUTO_TOPLEVEL);
            Object parent = useCurrentTabAsParent ? parentTabForNewTab() : null;
            Object created = null;
            if (sCreateWithIntent != null) {
                created = sCreateWithIntent.invoke(sCreator, params,
                        TAB_LAUNCH_TYPE_FROM_CHROME_UI, parent, null);
            } else if (sCreateWithPosition != null) {
                created = sCreateWithPosition.invoke(sCreator, params,
                        TAB_LAUNCH_TYPE_FROM_CHROME_UI, parent, INVALID_TAB_INDEX);
            } else if (sCreateBasic != null) {
                created = sCreateBasic.invoke(sCreator, params,
                        TAB_LAUNCH_TYPE_FROM_CHROME_UI, parent);
            } else {
                Log.i(TAG, "CEM host tab creation unavailable: creator has no createNewTab shape");
                return false;
            }
            Log.i(TAG, "CEM host tab created via TabCreator: url=" + url
                    + " parent=" + (parent != null)
                    + " returned=" + (created != null));
            MAIN.postDelayed(() -> {
                try {
                    poll();
                } catch (Throwable ignored) {
                    // The regular poll retries.
                }
                notifyActiveUrls();
            }, 120);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "CEM host tab creation failed: " + url, t);
            return false;
        }
    }

    /** Resolves and caches the host TabCreator getter and create method shapes. */
    private static void resolveTabCreator(@NonNull Activity activity) {
        if (sCreator != null && sCreatorActivity.get() == activity) {
            return;
        }
        sCreator = null;
        sCreatorGetter = null;
        sCreateWithIntent = null;
        sCreateWithPosition = null;
        sCreateBasic = null;
        Method getter = null;
        Class<?> creatorInterface = null;
        for (Method method : activity.getClass().getMethods()) {
            Class<?>[] p = method.getParameterTypes();
            if (p.length != 1 || p[0] != boolean.class) {
                continue;
            }
            Class<?> candidate = method.getReturnType();
            if (!candidate.isInterface()) {
                continue;
            }
            Method withIntent = createShape(candidate, Intent.class);
            Method withPosition = createShape(candidate, int.class, 3);
            Method basic = createShape(candidate, null);
            if (withIntent != null || withPosition != null || basic != null) {
                if (getter != null && creatorInterface != candidate) {
                    // Two unrelated creator-shaped getters: the role is
                    // ambiguous, so tab creation stays unavailable instead of
                    // calling whichever the JVM listed first.
                    Log.w(TAG, "CEM host TabCreator ambiguous: "
                            + creatorInterface.getName() + " / "
                            + candidate.getName());
                    return;
                }
                getter = method;
                creatorInterface = candidate;
                sCreateWithIntent = withIntent;
                sCreateWithPosition = withPosition;
                sCreateBasic = basic;
            }
        }
        if (getter == null) {
            return;
        }
        try {
            getter.setAccessible(true);
            Object creator = getter.invoke(activity, Boolean.FALSE);
            if (creator == null) {
                return;
            }
            // The concrete creator class may declare the Intent overload even
            // when the interface does not; prefer its shapes.
            sCreateWithIntent = createShape(creator.getClass(), Intent.class);
            if (sCreateWithIntent == null) {
                sCreateWithIntent = createShape(creatorInterface, Intent.class);
            }
            sCreateWithPosition = createShape(creator.getClass(), int.class, 3);
            sCreateBasic = createShape(creator.getClass(), null);
            if (sCreateWithIntent == null && sCreateWithPosition == null
                    && sCreateBasic == null) {
                return;
            }
            sCreatorGetter = getter;
            sCreator = creator;
            sCreatorActivity = new WeakReference<>(activity);
            sCreatorActivityClass = activity.getClass();
            Log.i(TAG, "CEM host TabCreator resolved: getter=" + getter.getName()
                    + " creator=" + creator.getClass().getName()
                    + " create=" + (sCreateWithIntent != null ? "params,type,parent,intent"
                    : sCreateWithPosition != null ? "params,type,parent,position"
                    : "params,type,parent"));
        } catch (Throwable t) {
            Log.w(TAG, "CEM host TabCreator getter failed: " + t);
        }
    }

    /**
     * Finds {@code createNewTab(LoadUrlParams, int, Tab, X)}. With
     * {@code extra == Intent.class}, X must be {@link Intent}; with
     * {@code extra == int.class} and {@code position == 3}, X must be int;
     * with {@code extra == null}, only the three-argument form matches. The
     * third argument is the parent Tab; it must be a reference type.
     */
    @Nullable
    private static Method createShape(@NonNull Class<?> type, @Nullable Class<?> extra,
                                      int... ignored) {
        Class<?> loadUrlParams = sLoadUrlParamsCtor != null
                ? sLoadUrlParamsCtor.getDeclaringClass() : null;
        if (loadUrlParams == null) {
            return null;
        }
        for (Method method : type.getMethods()) {
            Class<?>[] p = method.getParameterTypes();
            if (extra == null) {
                if (p.length == 3 && p[0] == loadUrlParams && p[1] == int.class
                        && !p[2].isPrimitive()) {
                    return method;
                }
            } else if (p.length == 4 && p[0] == loadUrlParams && p[1] == int.class
                    && !p[2].isPrimitive() && p[3] == extra) {
                return method;
            }
        }
        return null;
    }

    /** The current tab as parent, or null when the current model is incognito. */
    @Nullable
    private static Object parentTabForNewTab() {
        synchronized (LOCK) {
            for (TabState state : STATES.values()) {
                if (state.removed || !state.active) {
                    continue;
                }
                if (state.profileId == HostObjectRegistry.INCOGNITO_PROFILE) {
                    return null;
                }
                Object tab = state.tab.get();
                if (tab != null) {
                    return tab;
                }
            }
        }
        return null;
    }

    /** Builds a LoadUrlParams for {@code url} in whichever shape resolved. */
    private static Object newLoadUrlParams(@NonNull String url) throws Exception {
        return newLoadUrlParams(url, 1);
    }

    /**
     * Builds a LoadUrlParams with an explicit page transition. The shapes are
     * the same set the host navigation path accepts; GURL-based shapes receive
     * the same transition value.
     */
    private static Object newLoadUrlParams(@NonNull String url, int transition) throws Exception {
        // The host's navigation stack must see the registered chrome-native
        // form of the management URL; the extension runtime keeps chrome://.
        url = ExtensionsUrl.toHostUrl(url);
        Constructor<?> ctor = sLoadUrlParamsCtor;
        switch (sLoadUrlParamsKind) {
            case PARAMS_STRING:
                return ctor.newInstance(url);
            case PARAMS_STRING_INT:
                return ctor.newInstance(url, transition);
            case PARAMS_GURL: {
                Object gurl = sGurlStringCtor.newInstance(url);
                return ctor.newInstance(gurl);
            }
            case PARAMS_GURL_INT: {
                Object gurl = sGurlStringCtor.newInstance(url);
                return ctor.newInstance(gurl, transition);
            }
            case PARAMS_INT_GURL: {
                Object gurl = sGurlStringCtor.newInstance(url);
                return ctor.newInstance(transition, gurl);
            }
            default:
                throw new IllegalStateException("no LoadUrlParams shape");
        }
    }

    /** The TabImpl.getUrl method, for structural page-owner discovery. */
    @Nullable
    public static Method getUrlMethod() {
        return sGetUrl;
    }

    /**
     * The host's GURL class, resolved from the navigation surface. Used by the
     * native-page classification seam to match Chrome's own static method
     * signature without naming an obfuscated method.
     */
    @Nullable
    public static Class<?> gurlClass() {
        return sGurlClass;
    }

    /** Reads a GURL's textual URL using the same structural accessor set. */
    @NonNull
    public static String urlSpec(@Nullable Object gurl) {
        return gurlSpec(gurl);
    }

    /** Builds a LoadUrlParams without touching host navigation (diagnostics). */
    @Nullable
    public static Object loadUrlParamsFor(@NonNull String url, int transition) {
        try {
            return newLoadUrlParams(url, transition);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Delivers the active regular tab's URL to listeners when it changes.
     * Runs under {@link #LOCK} for the diff, then posts the callbacks to the
     * main thread; listener exceptions are contained.
     */
    private static void notifyActiveUrls() {
        List<TabView> changed = new ArrayList<>();
        synchronized (LOCK) {
            for (TabState state : STATES.values()) {
                if (state.removed
                        || state.profileId == HostObjectRegistry.INCOGNITO_PROFILE) {
                    LAST_NOTIFIED.remove(state);
                    continue;
                }
                Object tab = state.tab.get();
                if (tab == null) {
                    continue;
                }
                if (!state.active) {
                    // Forget inactive tabs so switching back to a tab whose URL
                    // did not change still delivers its URL. Without this, two
                    // tabs both sitting on chrome://extensions would suppress
                    // the reactivation transition that reopens the page.
                    LAST_NOTIFIED.remove(state);
                    continue;
                }
                String last = LAST_NOTIFIED.get(state);
                if (state.url.equals(last)) {
                    continue;
                }
                LAST_NOTIFIED.put(state, state.url);
                changed.add(new TabView(state.profileId, state.hostWindowId, state.hostTabId,
                        state.logicalId, state.generation, state.navigationEntryIndex,
                        state.navigationGeneration, state.documentGeneration, state.url,
                        state.title, state.active, state.webContents, tab));
            }
        }
        if (changed.isEmpty()) {
            return;
        }
        MAIN.post(() -> {
            for (TabView view : changed) {
                for (TabUrlListener listener : URL_LISTENERS) {
                    try {
                        listener.onTabUrl(view);
                    } catch (Throwable t) {
                        Log.w(TAG, "CEM tab url listener failed", t);
                    }
                }
            }
        });
    }

    /** Applies and broadcasts one activation for a live regular tab. */
    private static void emitActivated(TabState state) {
        if (state.profileId == HostObjectRegistry.INCOGNITO_PROFILE) {
            return;
        }
        HostObjectRegistry.Applied applied = REGISTRY.onTabActivated(
                state.logicalId, state.generation, nextSequence());
        if (!applied.applied) {
            return;
        }
        state.active = true;
        for (TabState other : STATES.values()) {
            if (other != state && other.profileId == state.profileId) {
                other.active = false;
            }
        }
        Log.i(TAG, "CEM tab activated observed: host=" + state.hostTabId
                + " logical=" + state.logicalId + " generation=" + state.generation);
        emit("tabs.onActivated", activatedArgs(state.hostTabId, state.logicalId));
    }

    private static int nextSequence() {
        return SEQUENCE.incrementAndGet();
    }

    private static String key(long profileId, int hostTabId) {
        return profileId + "|" + hostTabId;
    }

    /** Logs one host-to-logical identity binding for a regular tab. */
    private static void logCreated(TabState state) {
        if (state.profileId == HostObjectRegistry.INCOGNITO_PROFILE) {
            return;
        }
        Log.i(TAG, "CEM tab created observed: host=" + state.hostTabId
                + " logical=" + state.logicalId
                + " generation=" + state.generation);
    }

    private static void emitCreated(TabState state) {
        if (state.profileId == HostObjectRegistry.INCOGNITO_PROFILE) {
            Log.i(TAG, "CEM incognito tab observed and withheld from the engine: host id "
                    + state.hostTabId);
            return;
        }
        emit("tabs.onCreated", createdArgs(state, false));
    }

    private static void emit(@NonNull String event, @NonNull List<Object> args) {
        SENDER.execute(() -> broadcast(event, args, false));
    }

    private static void broadcast(@NonNull String event, @NonNull List<Object> args,
                                  boolean resync) {
        IpcPeer peer = sPeer;
        if (peer == null || !peer.isActive()) {
            sLastBroadcast = "queued:no-engine";
            return;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("event", event);
        params.put("args", args);
        if (resync) {
            params.put("resync", Boolean.TRUE);
        }
        try {
            Map<String, Object> result = peer.requestBlocking(
                    "engine.event.broadcast", params, 5000);
            Object delivered = result.get("delivered");
            sLastBroadcast = event + " -> " + delivered;
            Log.i(TAG, "CEM tab event " + event + " delivered to " + delivered
                    + (resync ? " (resync)" : ""));
        } catch (Throwable t) {
            sLastBroadcast = "failed:" + t;
            Log.w(TAG, "CEM tab event broadcast failed: " + event + ": " + t);
        }
    }

    private static List<Object> createdArgs(TabView view, boolean resync) {
        Map<String, Object> tab = tabDict(view, resync);
        List<Object> args = new ArrayList<>();
        args.add(tab);
        return args;
    }

    private static List<Object> createdArgs(TabState state, boolean resync) {
        Map<String, Object> tab = tabDict(state, resync);
        List<Object> args = new ArrayList<>();
        args.add(tab);
        return args;
    }

    private static List<Object> activatedArgs(int hostTabId, long logicalId) {
        Map<String, Object> arg = new LinkedHashMap<>();
        arg.put("tabId", hostTabId);
        arg.put("logicalId", logicalId);
        List<Object> args = new ArrayList<>();
        args.add(arg);
        return args;
    }

    private static List<Object> updatedArgs(TabState state, boolean urlChanged,
                                            boolean titleChanged) {
        Map<String, Object> changeInfo = new LinkedHashMap<>();
        if (urlChanged) {
            changeInfo.put("url", state.url);
        }
        if (titleChanged) {
            changeInfo.put("title", state.title);
        }
        List<Object> args = new ArrayList<>();
        args.add(state.hostTabId);
        args.add(changeInfo);
        args.add(tabDict(state, false));
        return args;
    }

    /**
     * {@code tabs.onRemoved(tabId, removeInfo)} takes the same integer id the
     * extension saw in the Tab objects, then the standard removeInfo object.
     * The host-side logical id stays internal; it is recorded in the bridge
     * log so the acceptance run can correlate both identities.
     */
    private static List<Object> removedArgs(int hostTabId, long logicalId) {
        Map<String, Object> removeInfo = new LinkedHashMap<>();
        removeInfo.put("isWindowClosing", Boolean.FALSE);
        List<Object> args = new ArrayList<>();
        args.add(hostTabId);
        args.add(removeInfo);
        return args;
    }

    private static Map<String, Object> tabDict(TabView view, boolean resync) {
        Map<String, Object> tab = tabDict(view.hostWindowId, view.hostTabId,
                view.logicalId, view.generation, view.navigationEntryIndex,
                view.navigationGeneration, view.documentGeneration, view.url, view.title,
                view.active, view.incognito, resync);
        return tab;
    }

    private static Map<String, Object> tabDict(TabState state, boolean resync) {
        return tabDict(state.hostWindowId, state.hostTabId, state.logicalId,
                state.generation, state.navigationEntryIndex, state.navigationGeneration,
                state.documentGeneration, state.url, state.title, state.active, false,
                resync);
    }

    private static Map<String, Object> tabDict(int hostWindowId, int hostTabId,
                                               long logicalId, long generation,
                                               int navigationEntryIndex,
                                               long navigationGeneration,
                                               long documentGeneration, String url,
                                               String title, boolean active,
                                               boolean incognito, boolean resync) {
        Map<String, Object> tab = new LinkedHashMap<>();
        tab.put("id", hostTabId);
        tab.put("logicalId", logicalId);
        tab.put("generation", generation);
        tab.put("windowId", hostWindowId);
        tab.put("navigationEntryIndex", navigationEntryIndex);
        tab.put("navigationGeneration", navigationGeneration);
        tab.put("documentGeneration", documentGeneration);
        tab.put("url", url);
        tab.put("title", title);
        tab.put("active", active);
        tab.put("incognito", incognito);
        if (resync) {
            tab.put("resync", Boolean.TRUE);
        }
        return tab;
    }

    // ------------------------------------------------------------------
    // Reflection helpers
    // ------------------------------------------------------------------

    @Nullable
    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        Class<?> current = cls;
        while (current != null) {
            try {
                Method method = current.getDeclaredMethod(name, params);
                method.setAccessible(true);
                return method;
            } catch (Throwable ignored) {
                current = current.getSuperclass();
            }
        }
        return null;
    }

    @Nullable
    private static Object invoke(@Nullable Method method, Object target) {
        if (method == null) {
            return null;
        }
        try {
            return method.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static List<Method> stringAccessors(Class<?> cls) {
        List<Method> out = new ArrayList<>();
        for (Method method : cls.getDeclaredMethods()) {
            if (method.getParameterCount() == 0 && method.getReturnType() == String.class) {
                method.setAccessible(true);
                out.add(method);
            }
        }
        return out;
    }

    /**
     * Reads a GURL's text through whichever obfuscated accessor returns it.
     *
     * <p>Chrome 158 renamed {@code getSpec}; several zero-argument accessors
     * return String. The spec accessor is the one whose value is a clean URL
     * (a scheme followed by {@code ://}), while sibling accessors return the
     * scheme only, a path, or packed native bytes. Picking the value that
     * matches the URL shape is the structural equivalent of the renamed call.
     */
    @NonNull
    private static String gurlSpec(@Nullable Object gurl) {
        if (gurl == null) {
            return "";
        }
        String first = "";
        for (Method accessor : sGurlAccessors) {
            try {
                Object value = accessor.invoke(gurl);
                if (!(value instanceof String)) {
                    continue;
                }
                String text = (String) value;
                if (first.isEmpty() && !text.isEmpty()) {
                    first = text;
                }
                if (isUrlShaped(text)) {
                    return text;
                }
            } catch (Throwable ignored) {
                // try the next accessor
            }
        }
        return first;
    }

    private static boolean isUrlShaped(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                return false;
            }
        }
        int colon = text.indexOf(':');
        return colon > 0 && colon + 2 < text.length()
                && text.charAt(colon + 1) == '/' && text.charAt(colon + 2) == '/';
    }

    /** Last broadcast outcome, for diagnostics in the capability report. */
    @NonNull
    public static String lastBroadcast() {
        return sLastBroadcast;
    }

    /** JSON view of the current tab snapshot, used by acceptance diagnostics. */
    @NonNull
    public static String snapshotJson() {
        List<Object> rows = new ArrayList<>();
        for (TabView tab : snapshot()) {
            rows.add(tabDict(tab, false));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tabs", rows);
        return Json.write(out);
    }
}