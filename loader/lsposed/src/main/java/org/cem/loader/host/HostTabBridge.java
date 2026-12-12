// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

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

    /** One live tab as seen by this bridge. */
    public static final class TabView {
        public final long profileId;
        public final int hostTabId;
        public final long logicalId;
        public final long generation;
        public final String url;
        public final String title;
        public final boolean active;
        public final boolean incognito;
        final Object webContents;
        final Object tab;

        TabView(long profileId, int hostTabId, long logicalId, long generation, String url,
                String title, boolean active, Object webContents, Object tab) {
            this.profileId = profileId;
            this.hostTabId = hostTabId;
            this.logicalId = logicalId;
            this.generation = generation;
            this.url = url;
            this.title = title;
            this.active = active;
            this.incognito = profileId == HostObjectRegistry.INCOGNITO_PROFILE;
            this.webContents = webContents;
            this.tab = tab;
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
        int hostTabId;
        String url = "";
        String title = "";
        boolean active;
        boolean removed;
        long logicalId;
        long generation;
        WeakReference<Object> tab = new WeakReference<>(null);
        Object webContents;
    }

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
                out.add(new TabView(state.profileId, state.hostTabId, state.logicalId,
                        state.generation, state.url, state.title,
                        state.active, state.webContents, tab));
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
                    HostObjectRegistry.Applied applied = REGISTRY.onTabCreated(profileId,
                            /*hostWindowId=*/0, hostId, url, title, nextSequence());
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
                    HostObjectRegistry.Applied applied = REGISTRY.onTabCreated(profileId,
                            /*hostWindowId=*/0, hostId, url, title, nextSequence());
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
                        emit("tabs.onRemoved", removedArgs(hostId, state.logicalId));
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
            if (gurlClass == null && (kind == PARAMS_GURL || kind == PARAMS_GURL_INT
                    || kind == PARAMS_INT_GURL)) {
                gurlClass = HostProbe.hostClass("org.chromium.url.GURL", loader);
            }
            if (kind == PARAMS_GURL || kind == PARAMS_GURL_INT
                    || kind == PARAMS_INT_GURL) {
                if (gurlClass == null) {
                    Log.i(TAG, "CEM host navigation unavailable: no GURL class");
                    return;
                }
                Constructor<?> gurlCtor = null;
                for (Constructor<?> candidate : gurlClass.getDeclaredConstructors()) {
                    Class<?>[] p = candidate.getParameterTypes();
                    if (p.length == 1 && p[0] == String.class) {
                        gurlCtor = candidate;
                        break;
                    }
                }
                if (gurlCtor == null) {
                    Log.i(TAG, "CEM host navigation unavailable: GURL has no String ctor");
                    return;
                }
                gurlCtor.setAccessible(true);
                sGurlStringCtor = gurlCtor;
            }
            ctor.setAccessible(true);
            load.setAccessible(true);
            sLoadUrlParamsCtor = ctor;
            sLoadUrlParamsKind = kind;
            sLoadUrl = load;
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
        Method load = sLoadUrl;
        Constructor<?> ctor = sLoadUrlParamsCtor;
        if (!sInstalled || load == null || ctor == null) {
            return false;
        }
        Object tab = null;
        synchronized (LOCK) {
            for (TabState state : STATES.values()) {
                if (state.removed || !state.active
                        || state.profileId == HostObjectRegistry.INCOGNITO_PROFILE) {
                    continue;
                }
                Object candidate = state.tab.get();
                if (candidate != null) {
                    tab = candidate;
                    break;
                }
            }
        }
        if (tab == null) {
            return false;
        }
        try {
            Object params = newLoadUrlParams(url);
            load.invoke(tab, params);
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
            Log.w(TAG, "CEM host navigation failed: " + url, t);
            return false;
        }
    }

    /** Builds a LoadUrlParams for {@code url} in whichever shape resolved. */
    private static Object newLoadUrlParams(@NonNull String url) throws Exception {
        Constructor<?> ctor = sLoadUrlParamsCtor;
        switch (sLoadUrlParamsKind) {
            case PARAMS_STRING:
                return ctor.newInstance(url);
            case PARAMS_STRING_INT:
                // PageTransition.TYPED == 1 (NavigationController default for
                // user-entered URLs).
                return ctor.newInstance(url, 1);
            case PARAMS_GURL: {
                Object gurl = sGurlStringCtor.newInstance(url);
                return ctor.newInstance(gurl);
            }
            case PARAMS_GURL_INT: {
                Object gurl = sGurlStringCtor.newInstance(url);
                return ctor.newInstance(gurl, 1);
            }
            case PARAMS_INT_GURL: {
                Object gurl = sGurlStringCtor.newInstance(url);
                return ctor.newInstance(1, gurl);
            }
            default:
                throw new IllegalStateException("no LoadUrlParams shape");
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
                changed.add(new TabView(state.profileId, state.hostTabId, state.logicalId,
                        state.generation, state.url, state.title, state.active,
                        state.webContents, tab));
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
        Map<String, Object> tab = tabDict(view.hostTabId, view.logicalId, view.generation,
                view.url, view.title, view.active, view.incognito, resync);
        List<Object> args = new ArrayList<>();
        args.add(tab);
        return args;
    }

    private static List<Object> createdArgs(TabState state, boolean resync) {
        Map<String, Object> tab = tabDict(state.hostTabId, state.logicalId, state.generation,
                state.url, state.title, state.active, false, resync);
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
        args.add(tabDict(state.hostTabId, state.logicalId, state.generation, state.url,
                state.title, state.active, false, false));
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

    private static Map<String, Object> tabDict(int hostTabId, long logicalId, long generation,
                                               String url, String title, boolean active,
                                               boolean incognito, boolean resync) {
        Map<String, Object> tab = new LinkedHashMap<>();
        tab.put("id", hostTabId);
        tab.put("logicalId", logicalId);
        tab.put("generation", generation);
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
            rows.add(tabDict(tab.hostTabId, -1, 0, tab.url, tab.title, tab.active,
                    tab.incognito, false));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tabs", rows);
        return Json.write(out);
    }
}