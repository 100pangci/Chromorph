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
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.Json;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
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
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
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
        private final WeakReference<Object> contents;
        final String documentId;
        final ContentScriptPlan.Element element;
        final WeakReference<Object> primary;
        final ContentScriptHost.DocumentState state;
        final boolean restored;
        volatile boolean terminated;

        CommitInfo(long navigationGeneration, long documentGeneration, int entryIndex,
                   int entryCount, int transitionType, String url, Object webContents,
                   @Nullable CommitInfo sameDocument) {
            this(navigationGeneration, documentGeneration, entryIndex, entryCount, transitionType,
                    url, webContents, sameDocument, false);
        }

        CommitInfo(long navigationGeneration, long documentGeneration, int entryIndex,
                   int entryCount, int transitionType, String url, Object webContents,
                   @Nullable CommitInfo sameDocument, boolean activation) {
            contents = new WeakReference<>(webContents);
            // The independent runtime cannot own DocumentUserData on Chrome's
            // RenderFrameHost. Allocate an opaque ID on the observed commit.
            boolean retained = sameDocument != null && !sameDocument.terminated &&
                    sameDocument.contents.get() == webContents;
            restored = retained && activation;
            state = retained ? sameDocument.state : new ContentScriptHost.DocumentState();
            documentId = retained ? sameDocument.documentId
                    : java.util.UUID.randomUUID().toString().replace("-", "");
            element = retained ? sameDocument.element : new ContentScriptPlan.Element();
            primary = retained ? sameDocument.primary :
                    new WeakReference<>(HostFrameQuery.primaryFrame(webContents));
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
        final PageHistory<CommitInfo> history = new PageHistory<>();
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
            HostTabQuery.install(loader, tabImpl);
            HostFrameQuery.install(loader);
            resolveHostNavigation(tabImpl, loader);
            // Chrome 158's post-commit Java surface is the content library's
            // NavigationHandle/WebContentsObserverProxy pair, both kept under
            // their JNI names. That seam reports every committed primary
            // main-frame navigation with the full commit flags (including
            // same-document), which the old guessed TabImpl method never did.
            // The TabImpl five-argument shape is retained only as a fallback
            // for host builds that expose it and lack the content seam.
            if (!hookNavigationObservation(loader, gurl, tabImpl)) {
                hookCommit(tabImpl, gurl);
            }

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
        ContentScriptHost.attached(peer);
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
        ContentScriptHost.detached();
        Log.i(TAG, "CEM tab bridge detached from engine: " + reason);
    }

    /** Only the current, authenticated engine can request a fresh tab-model read. */
    public static Map<String, Object> queryTabs(IpcPeer peer, IpcPeer.CancelToken token,
                                                Map<String, Object> params)
            throws IpcException {
        if (sPeer == null && peer.isActive() && !token.isCancelled() && params.isEmpty()) {
            // The handshake can finish before onEngineAttached runs. No
            // snapshot may be read yet. The same peer can retry after attach.
            throw new IpcException(IpcException.Code.NOT_AVAILABLE, "tab bridge not attached");
        }
        if (peer != sPeer || !peer.isActive() || token.isCancelled()) {
            throw new IpcException(IpcException.Code.SESSION_INVALID, "inactive tab session");
        }
        // RFH references and per-query challenges stay in Chrome. Only the
        // logical result of a completed proof can enter the response.
        HostFrameQuery.Frames frames = new HostFrameQuery.Frames();
        FutureTask<Map<String, Object>> snapshot =
                new FutureTask<>(() -> HostTabQuery.read(params, frames));
        MAIN.post(snapshot);
        try {
            Map<String, Object> result = snapshot.get(1500, TimeUnit.MILLISECONDS);
            if (params.containsKey("framesFor")) ContentScriptHost.completeFrames(peer, result, frames);
            if (peer != sPeer || !peer.isActive() || token.isCancelled()) {
                throw new IpcException(IpcException.Code.SESSION_INVALID, "stale tab session");
            }
            return result;
        } catch (IpcException error) {
            throw error;
        } catch (Exception e) {
            snapshot.cancel(false);
            if (e.getCause() instanceof IpcException) throw (IpcException) e.getCause();
            throw new IpcException(IpcException.Code.NOT_AVAILABLE, "unverified host frame tree");
        }
    }

    public static Map<String, Object> createExtensionTab(IpcPeer peer, IpcPeer.CancelToken token,
                                                         Map<String, Object> params)
            throws IpcException {
        FutureTask<Map<String, Object>> open = new FutureTask<>(() -> {
            if (peer != sPeer || !peer.isActive() || token.isCancelled()) {
                throw new IpcException(IpcException.Code.SESSION_INVALID, "stale create request");
            }
            return HostTabQuery.createDocument(peer, params);
        });
        MAIN.post(open);
        try {
            return open.get(2000, TimeUnit.MILLISECONDS);
        } catch (Exception error) {
            open.cancel(false);
            throw new IpcException(IpcException.Code.NOT_AVAILABLE, "cannot create an extension tab");
        }
    }

    public static String documentTicket(Object tab, String url, IpcPeer peer) {
        return peer == null || peer != sPeer || !peer.isActive() ? null
                : HostTabQuery.documentTicket(tab, url, peer);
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
    private static volatile Class<?> sNavigationControllerClass;
    private static volatile boolean sCommitUnavailable;
    /**
     * Per-NavigationHandle facts captured from Chrome's own content callback.
     * The handle is a short-lived Java projection of the native navigation; a
     * weak map keeps a cancelled navigation from being retained.
     */
    private static final Map<Object, NavInfo> NAVIGATIONS =
            Collections.synchronizedMap(new WeakHashMap<Object, NavInfo>());
    private static final Map<Object, CommitInfo> OBSERVED_DOCUMENTS = new WeakHashMap<>();
    private static final Map<Object, ChildHistory> ENTRY_DETAILS = new WeakHashMap<>();

    private static final class NavInfo {
        boolean inPrimaryMainFrame;
        boolean sameDocument;
        boolean activation;
        boolean rendererInitiated;
        boolean reload;
        boolean history;
        boolean back;
        boolean forward;
        long navigationId;
        int transition;
        Object webContents;
        boolean sawStart;
        CommitInfo finished;
    }

    private static volatile Class<?> sNavigationHandleClass;
    private static volatile Method sDidStart;
    private static volatile Method sDidFinish;
    private static volatile Method sObserverDidFinish;
    private static volatile boolean sNavigationSeamUnavailable;
    /** True only after every content callback hook installed successfully. */
    private static volatile boolean sNavigationSeamActive;

    /**
     * Structural view of Chrome's NavigationController. NavigationEntry keeps
     * its public content name; the controller methods and the Java-only
     * NavigationHistory class are renamed, so roles are matched by shape:
     * {@code ()I} is the last committed index, {@code (I)NavigationEntry} is
     * the entry accessor, a zero-argument getter whose return type has the
     * entry-list/int-count/entry-accessor shape is the history, and the
     * single {@code (I)V} is goToNavigationIndex on Chrome 158. Chrome 158's
     * DEX shows that survivor invoked with an absolute NavigationEntry index
     * (the caller subtracts an offset from the history's current index to
     * compute the argument), so it is not goToOffset. If a future build
     * exposes two {@code (I)V} slots the capability stays disabled.
     */
    private static volatile Method sControllerLastIndex;
    private static volatile Method sControllerEntryAt;
    private static volatile Method sControllerHistory;
    private static volatile Method sControllerGoToIndex;
    private static volatile Field sHistoryEntries;
    private static volatile Class<?> sNavigationEntryClass;
    private static volatile Field sEntryIndexField;
    private static volatile Field sEntryUrlField;
    private static volatile Field sEntryTransitionField;
    private static volatile boolean sControllerSurfaceResolved;
    private static volatile boolean sGoToIndexRejected;
    /** Tab -> requested absolute index; validated against the next real commit. */
    private static final Map<Object, Integer> PENDING_GO_TO =
            Collections.synchronizedMap(new WeakHashMap<Object, Integer>());
    /** Tab -> the URL that entry held when the traversal was requested. */
    private static final Map<Object, String> PENDING_GO_TO_URL =
            Collections.synchronizedMap(new WeakHashMap<Object, String>());
    /** Tab -> request time; diagnostics and eviction only, never identity. */
    private static final Map<Object, Long> PENDING_GO_TO_AT =
            Collections.synchronizedMap(new WeakHashMap<Object, Long>());

    /** One committed entry as read from Chrome's own NavigationController. */
    private static final class EntrySnapshot {
        final int index;
        final int count;
        final String url;
        final int transition;

        EntrySnapshot(int index, int count, String url, int transition) {
            this.index = index;
            this.count = count;
            this.url = url;
            this.transition = transition;
        }
    }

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
     * Installs the content-library navigation seam.
     *
     * <p>The hook anchors are JNI surfaces whose names Chrome keeps:
     * {@code NavigationHandle.didStart}/{@code didFinish} (the native commit
     * projection, called before the observer fan-out) and
     * {@link org.chromium.content.browser.webcontents.WebContentsObserverProxy}'s
     * primary-main-frame finishing callback (the exact call boundary in which
     * {@code TabImpl.handleDidFinishNavigation} asks the delegate factory for
     * the native page). Neither the obfuscated {@code TabImpl} method nor a
     * time window is involved.
     *
     * @return whether the full seam is active; a partial installation leaves
     *     {@link #sNavigationSeamActive} false and is not used for identity
     */
    private static boolean hookNavigationObservation(@NonNull ClassLoader loader,
                                                     @NonNull Class<?> gurl,
                                                     @NonNull Class<?> tabImpl) {
        if (sNavigationSeamActive) {
            return true;
        }
        if (sNavigationSeamUnavailable) {
            return false;
        }
        try {
            Class<?> handle = HostProbe.hostClass(
                    "org.chromium.content_public.browser.NavigationHandle", loader);
            Class<?> observer = HostProbe.hostClass(
                    "org.chromium.content.browser.webcontents.WebContentsObserverProxy", loader);
            if (handle == null || observer == null) {
                sNavigationSeamUnavailable = true;
                Log.i(TAG, "CEM navigation seam unavailable: handle=" + handle
                        + " observer=" + observer);
                return false;
            }
            Method didStart = declaredMethod(handle, "didStart", 17);
            Method didFinish = declaredMethod(handle, "didFinish", 17);
            Method observerDidFinish = declaredMethod(
                    observer, "didFinishNavigationInPrimaryMainFrame", 1);
            if (didStart == null || didFinish == null || observerDidFinish == null) {
                sNavigationSeamUnavailable = true;
                Log.i(TAG, "CEM navigation seam unavailable: didStart=" + didStart
                        + " didFinish=" + didFinish + " observer=" + observerDidFinish);
                return false;
            }
            // isReload/isHistory/isBack/isForward live only in the constructor;
            // the finish callback's transition also carries the back/forward
            // bit, so this is corroborating state rather than the only source.
            try {
                for (Constructor<?> ctor : handle.getDeclaredConstructors()) {
                    Class<?>[] p = ctor.getParameterTypes();
                    if (p.length != 8 || p[0] != long.class || p[1] != gurl
                            || p[2] != boolean.class || p[3] != boolean.class
                            || p[4] != boolean.class || p[5] != boolean.class
                            || p[6] != boolean.class || p[7] != boolean.class) {
                        continue;
                    }
                    ctor.setAccessible(true);
                    XposedBridge.hookMethod(ctor, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (!sNavigationSeamActive) {
                                return;
                            }
                            NavInfo info = new NavInfo();
                            info.rendererInitiated = Boolean.TRUE.equals(param.args[2]);
                            info.reload = Boolean.TRUE.equals(param.args[3]);
                            info.history = Boolean.TRUE.equals(param.args[4]);
                            info.back = Boolean.TRUE.equals(param.args[5]);
                            info.forward = Boolean.TRUE.equals(param.args[6]);
                            NAVIGATIONS.put(param.thisObject, info);
                        }
                    });
                    break;
                }
            } catch (Throwable t) {
                Log.d(TAG, "CEM navigation constructor hook skipped: " + t);
            }
            XposedBridge.hookMethod(didStart, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!sNavigationSeamActive) {
                        return;
                    }
                    try {
                        onNavigationStarted(param.thisObject, param.args);
                    } catch (Throwable t) {
                        Log.w(TAG, "CEM navigation start observation failed", t);
                    }
                }
            });
            XposedBridge.hookMethod(didFinish, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!sNavigationSeamActive) {
                        return;
                    }
                    try {
                        onNavigationFinished(param.thisObject, param.args);
                    } catch (Throwable t) {
                        // Navigation identity must never break Chrome's commit.
                        Log.w(TAG, "CEM navigation finish observation failed", t);
                    }
                }
            });
            installElementObserver(observer);
            installRendererObserver(observer);
            installEntryObserver(observer, gurl);
            XposedBridge.hookMethod(observerDidFinish, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!sNavigationSeamActive) {
                        return;
                    }
                    COMMIT_DEPTH.get()[0]++;
                    NavInfo info = NAVIGATIONS.get(param.args[0]);
                    if (info != null && info.finished != null) {
                        OBSERVED_DOCUMENTS.put(param.thisObject, info.finished);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!sNavigationSeamActive) {
                        return;
                    }
                    int[] depth = COMMIT_DEPTH.get();
                    if (depth[0] > 0) {
                        depth[0]--;
                    }
                }
            });
            sNavigationHandleClass = handle;
            sDidStart = didStart;
            sDidFinish = didFinish;
            sObserverDidFinish = observerDidFinish;
            sNavigationSeamActive = true;
            Log.i(TAG, "CEM navigation seam installed: " + handle.getName()
                    + ".didStart/didFinish + " + observer.getName()
                    + ".didFinishNavigationInPrimaryMainFrame (tab="
                    + tabImpl.getSimpleName() + ")");
            return true;
        } catch (Throwable t) {
            sNavigationSeamUnavailable = true;
            Log.w(TAG, "CEM navigation seam hook failed: " + t);
            return false;
        }
    }

    private static void installRendererObserver(Class<?> observer) {
        try {
            Method method = declaredMethod(observer, "primaryMainFrameRenderProcessGone", 1);
            if (method == null || method.getDeclaringClass() != observer ||
                    Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class ||
                    method.getParameterTypes()[0] != int.class) return;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (!sNavigationSeamActive) return;
                    CommitInfo document = OBSERVED_DOCUMENTS.remove(param.thisObject);
                    if (document == null) return;
                    Object contents = document.contents.get();
                    TabState state = stateForWebContents(contents);
                    Object tab = state == null ? null : state.tab.get();
                    if (tab == null || commitOf(tab) != document || state.lastCommit != document
                            || invoke(sGetWebContents, tab) != contents) return;
                    document.terminated = true;
                    state.history.clear();
                    ContentScriptHost.rendererGone(tab, document);
                    Log.i(TAG, "CEM primary renderer retired");
                }
            });
        } catch (Throwable unavailable) {
            Log.w(TAG, "CEM renderer exit observation unavailable");
        }
    }

    // This notification crosses a process boundary. It proves a lower bound
    // on document_start, never that the parser has not run a page script.
    private static void installElementObserver(Class<?> observer) {
        try {
            Method method = declaredMethod(observer, "primaryMainDocumentElementAvailable", 0);
            if (method == null || method.getDeclaringClass() != observer
                    || Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class) {
                return;
            }
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!sNavigationSeamActive) return;
                    CommitInfo document = OBSERVED_DOCUMENTS.get(param.thisObject);
                    if (document == null || document.element.present()) return;
                    Object contents = document.contents.get();
                    TabState state = stateForWebContents(contents);
                    Object tab = state == null ? null : state.tab.get();
                    if (tab == null || commitOf(tab) != document || regularTabId(tab) < 0
                            || invoke(sGetWebContents, tab) != contents) return;
                    document.element.observe();
                }
            });
        } catch (Throwable unavailable) {
            Log.w(TAG, "CEM primary element observation unavailable");
        }
    }

    // A child can append to joint session history without a primary
    // NavigationHandle. Read the actual native cause and the new controller
    // index, never infer a transition from a URL or an index delta.
    private static void installEntryObserver(Class<?> observer, Class<?> gurl) {
        try {
            Method entry = declaredMethod(observer, "navigationEntryCommitted", 1);
            if (entry == null || entry.getDeclaringClass() != observer
                    || Modifier.isStatic(entry.getModifiers()) || entry.getReturnType() != void.class) {
                return;
            }
            Class<?> type = entry.getParameterTypes()[0];
            Constructor<?> constructor = type.getDeclaredConstructor(int.class, gurl, boolean.class,
                    boolean.class, boolean.class, int.class);
            XposedBridge.hookMethod(constructor, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!sNavigationSeamActive || param.hasThrowable()
                            || Looper.myLooper() != Looper.getMainLooper()) return;
                    // @CalledByNative(previousIndex, previousMainFrameUrl,
                    // didReplaceEntry, isSameDocument, isMainFrame, httpStatus).
                    ENTRY_DETAILS.put(param.thisObject, new ChildHistory((int) param.args[0],
                            (boolean) param.args[4], (boolean) param.args[2]));
                }
            });
            XposedBridge.hookMethod(entry, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!sNavigationSeamActive || Looper.myLooper() != Looper.getMainLooper()) return;
                    ChildHistory cause = ENTRY_DETAILS.remove(param.args[0]);
                    CommitInfo current = OBSERVED_DOCUMENTS.get(param.thisObject);
                    if (cause == null || current == null || !cause.matches(current.entryIndex)) return;
                    updateChildEntry(param.thisObject, current, cause);
                }
            });
        } catch (Throwable unavailable) {
            Log.w(TAG, "CEM child history observation unavailable");
        }
    }

    private static void updateChildEntry(Object observer, CommitInfo current, ChildHistory cause) {
        Object contents = current.contents.get();
        TabState state = stateForWebContents(contents);
        Object tab = state == null ? null : state.tab.get();
        if (tab == null || commitOf(tab) != current || regularTabId(tab) < 0) return;
        EntrySnapshot entry = readCommittedEntry(tab, current.url);
        if (entry == null || !cause.advances(current.entryIndex, entry.index, entry.count,
                current.primary, HostFrameQuery.primaryFrame(contents))) return;
        CommitInfo next = new CommitInfo(current.navigationGeneration + 1,
                current.documentGeneration, entry.index, entry.count, current.transitionType,
                current.url, contents, current);
        synchronized (LOCK) {
            if (state.removed || state.tab.get() != tab || state.webContents != contents
                    || state.lastCommit != current || COMMITS.get(tab) != current
                    || OBSERVED_DOCUMENTS.get(observer) != current) return;
            COMMITS.put(tab, next);
            OBSERVED_DOCUMENTS.put(observer, next);
            state.navigationGeneration = next.navigationGeneration;
            state.navigationEntryIndex = entry.index;
            state.navigationEntryCount = entry.count;
            state.lastCommit = next;
        }
        ContentScriptHost.sameDocument(tab, next);
    }

    private static void onNavigationStarted(@Nullable Object handle, @Nullable Object[] args) {
        if (handle == null || args == null || args.length < 17) {
            return;
        }
        NavInfo info = NAVIGATIONS.get(handle);
        if (info == null) {
            info = new NavInfo();
            NAVIGATIONS.put(handle, info);
        }
        info.sawStart = true;
        info.inPrimaryMainFrame = Boolean.TRUE.equals(args[3]);
        info.sameDocument = Boolean.TRUE.equals(args[4]);
        info.activation = Boolean.TRUE.equals(args[12]) && sDidStart != null && sDidFinish != null
                && sDidStart.getParameterTypes()[12] == boolean.class
                && !sDidFinish.getParameterTypes()[13].isPrimitive();
        info.transition = args[6] instanceof Integer ? (Integer) args[6] : 0;
        info.navigationId = args[11] instanceof Long ? (Long) args[11] : 0L;
        // The last argument is the WebContents the navigation belongs to; it
        // is the object identity that maps the commit back to a live TabImpl.
        if (args[16] != null) {
            info.webContents = args[16];
        }
    }

    /**
     * Records one committed primary-main-frame navigation from the arguments
     * of {@code NavigationHandle.didFinish}, whose upstream order is:
     * url, isErrorPage, hasCommitted, isPrimaryMainFrameFragmentNavigation,
     * isDownload, isValidSearchFormUrl, transition, errorCode,
     * errorDescription, httpStatusCode, isExternalProtocol, isPdf, mimeType,
     * currentPage, isSameOrigin, responseHeaders, ignoredDuplicateCount.
     *
     * <p>Only a real commit updates the tab identity. An aborted, failed,
     * error-page or download navigation leaves the previous committed identity
     * untouched. The committed NavigationEntry is read back and its URL must
     * equal the finish URL; otherwise the entry index is reported unknown
     * instead of being attached to the wrong document.
     */
    private static void onNavigationFinished(@Nullable Object handle, @Nullable Object[] args) {
        if (handle == null || args == null || args.length < 17) {
            return;
        }
        NavInfo info = NAVIGATIONS.get(handle);
        if (info == null || !info.inPrimaryMainFrame || info.webContents == null) {
            return;
        }
        boolean errorPage = Boolean.TRUE.equals(args[1]);
        boolean committed = Boolean.TRUE.equals(args[2]);
        boolean download = Boolean.TRUE.equals(args[4]);
        if (!committed || errorPage || download) {
            return;
        }
        String url = gurlSpec(args[0]);
        if (url.isEmpty()) {
            return;
        }
        int transition = args[6] instanceof Integer ? (Integer) args[6] : info.transition;
        TabState state = stateForWebContents(info.webContents);
        if (state == null) {
            return;
        }
        Object tab = state.tab.get();
        if (tab == null) {
            return;
        }
        EntrySnapshot entry = readCommittedEntry(tab, url);
        CommitInfo commit;
        synchronized (LOCK) {
            if (state.removed || state.tab.get() != tab) {
                return;
            }
            CommitInfo previous = COMMITS.get(tab);
            long navGen = previous == null ? 1L : previous.navigationGeneration + 1L;
            // A same-document pushState/replaceState is a new navigation entry
            // but the same document; only a cross-document commit advances the
            // document generation. If didStart was not observed the answer is
            // unknown, and the safe interpretation is a new document.
            boolean sameDocument = info.sawStart && info.sameDocument &&
                    previous != null && !previous.terminated && previous.contents.get() == info.webContents;
            Object primary = HostFrameQuery.primaryFrame(info.webContents);
            CommitInfo activated = state.history.activate(info.sawStart && info.activation &&
                    !info.sameDocument, args[13], info.webContents, primary);
            long docGen = previous == null ? 1L
                    : previous.documentGeneration + (sameDocument ? 0L : 1L);
            int entryIndex = entry == null ? HostTabContext.UNKNOWN_INDEX : entry.index;
            int entryCount = entry == null ? 0 : entry.count;
            commit = new CommitInfo(navGen, docGen, entryIndex, entryCount, transition, url,
                    info.webContents, sameDocument ? previous : activated, activated != null);
            state.history.remember(args[13], info.webContents, primary, commit);
            COMMITS.put(tab, commit);
            info.finished = commit;
            state.navigationGeneration = navGen;
            state.documentGeneration = docGen;
            state.navigationEntryIndex = entryIndex;
            state.navigationEntryCount = entryCount;
            state.lastTransition = transition;
            state.lastCommit = commit;
            state.webContents = info.webContents;
        }
        validateGoToResult(tab, commit, entry);
        if (commit.restored) Log.i(TAG, "CEM primary page reactivated");
        if (info.sawStart && info.sameDocument) {
            ContentScriptHost.sameDocument(tab, commit);
        } else {
            ContentScriptHost.committed(tab, commit);
        }
        Log.d(TAG, "CEM host commit " + commit + " sameDocument="
                + (info.sawStart && info.sameDocument)
                + (entry == null ? " entry=unavailable" : ""));
    }

    /** Resolve a finish against a live WebContents, including before the first poll. */
    @Nullable
    private static TabState stateForWebContents(@Nullable Object webContents) {
        if (webContents == null) return null;
        List<Object> tracked;
        synchronized (TABS) {
            tracked = new ArrayList<>(TABS.keySet());
        }
        Object match = null;
        for (Object tab : tracked) {
            if (tab == null || invoke(sGetWebContents, tab) != webContents) continue;
            if (match != null) return null;
            match = tab;
        }
        if (match == null || !Boolean.FALSE.equals(invoke(sIsIncognito, match))) return null;
        // A fast first load can commit between the TabImpl constructor and
        // the first poll. Use the normal registration path for this tab only.
        if (TABS.get(match) == null) pollTabs(Collections.singletonList(match));
        synchronized (LOCK) {
            TabState state = TABS.get(match);
            if (state == null || state.removed || state.logicalId == 0L
                    || state.tab.get() != match || invoke(sGetWebContents, match) != webContents) {
                return null;
            }
            return state;
        }
    }

    /**
     * Finds one declared method by name and arity. A subclass override is the
     * single answer even though the base class declares the same method; two
     * same-named same-arity declarations on one class level are ambiguous.
     */
    @Nullable
    private static Method declaredMethod(@NonNull Class<?> cls, @NonNull String name,
                                         int parameterCount) {
        for (Class<?> current = cls; current != null && current != Object.class;
             current = current.getSuperclass()) {
            Method match = null;
            for (Method method : current.getDeclaredMethods()) {
                if (!name.equals(method.getName())
                        || method.getParameterCount() != parameterCount) {
                    continue;
                }
                if (match != null) {
                    Log.w(TAG, "CEM navigation seam: several " + name
                            + " methods on " + current.getName()
                            + "; refusing to choose");
                    return null;
                }
                method.setAccessible(true);
                match = method;
            }
            if (match != null) {
                return match;
            }
        }
        return null;
    }

    /**
     * Reads the committed entry through Chrome's real controller, by shape.
     * Returns null when the surface is unavailable or the entry disagrees with
     * the committed URL — both cases leave the entry index unknown instead of
     * attaching a wrong identity.
     */
    @Nullable
    private static EntrySnapshot readCommittedEntry(@NonNull Object tab,
                                                    @NonNull String committedUrl) {
        Object webContents = invoke(sGetWebContents, tab);
        if (webContents == null) {
            return null;
        }
        try {
            Method getter = navigationControllerGetter(webContents.getClass());
            if (getter == null) {
                return null;
            }
            Object controller = getter.invoke(webContents);
            if (controller == null) {
                return null;
            }
            resolveControllerSurface(controller.getClass());
            if (sControllerLastIndex == null || sControllerEntryAt == null) {
                return null;
            }
            Object rawIndex = sControllerLastIndex.invoke(controller);
            if (!(rawIndex instanceof Integer)) {
                return null;
            }
            int index = (Integer) rawIndex;
            if (index < 0) {
                return null;
            }
            Object entry = sControllerEntryAt.invoke(controller, index);
            if (entry == null) {
                return null;
            }
            int count = navigationHistoryCount(controller);
            String entryUrl = entryUrl(entry);
            int transition = entryTransition(entry);
            int entryIndex = entryIndex(entry);
            if (entryUrl == null || !entryUrl.equals(committedUrl)) {
                Log.w(TAG, "CEM committed entry URL mismatch: handle=" + committedUrl
                        + " entry=" + entryUrl + "; entry identity disabled for this commit");
                return null;
            }
            if (entryIndex != HostTabContext.UNKNOWN_INDEX && entryIndex != index) {
                Log.w(TAG, "CEM committed entry index mismatch: controller=" + index
                        + " entry=" + entryIndex + "; entry identity disabled for this commit");
                return null;
            }
            return new EntrySnapshot(index, count, entryUrl, transition);
        } catch (Throwable t) {
            Log.d(TAG, "CEM committed entry unavailable: " + t);
            return null;
        }
    }

    /**
     * Resolves the obfuscated NavigationController methods by shape. The
     * public content class names (NavigationEntry/NavigationHistory) are kept;
     * the interface method names are not, so each role is matched by its
     * signature and uniqueness is enforced.
     */
    private static void resolveControllerSurface(@NonNull Class<?> controllerClass) {
        if (sControllerSurfaceResolved
                && sControllerLastIndex != null
                && sControllerLastIndex.getDeclaringClass().isAssignableFrom(controllerClass)) {
            return;
        }
        synchronized (LOCK) {
            if (sControllerSurfaceResolved
                    && sControllerLastIndex != null
                    && sControllerLastIndex.getDeclaringClass()
                            .isAssignableFrom(controllerClass)) {
                return;
            }
            sNavigationControllerClass = controllerClass;
            Method lastIndex = uniqueMethod(controllerClass, 0, int.class, null);
            Method entryAt = uniqueMethod(controllerClass, 1, null, "NavigationEntry");
            Class<?> entryClass = entryAt == null ? null : entryAt.getReturnType();
            // NavigationHistory is a Java-only type and is obfuscated in this
            // build (its name is not "NavigationHistory"), so the history
            // getter is matched by the shape of the returned type: one
            // ArrayList of entries, one int count, and an (int) -> Entry
            // accessor.
            Method history = findHistoryGetter(controllerClass, entryClass);
            Method goTo = uniqueVoidInt(controllerClass);
            Class<?> historyClass = history == null ? null : history.getReturnType();
            Field historyEntries = singleFieldOfType(historyClass,
                    java.util.ArrayList.class);
            Field[] entryFields = declaredInstanceFields(entryClass);
            boolean entryShape = entryFields.length == 7
                    && entryFields[0].getType() == int.class
                    && entryFields[1].getType() == sGurlClass
                    && entryFields[2].getType() == sGurlClass
                    && entryFields[3].getType() == String.class
                    && entryFields[4].getType() == android.graphics.Bitmap.class
                    && entryFields[5].getType() == int.class
                    && entryFields[6].getType() == boolean.class;
            if (lastIndex == null || entryAt == null || history == null
                    || historyEntries == null || !entryShape) {
                Log.w(TAG, "CEM NavigationController surface incomplete: index=" + lastIndex
                        + " entryAt=" + entryAt + " history=" + history
                        + " historyEntries=" + historyEntries
                        + " entryShape=" + entryShape);
                sControllerLastIndex = null;
                sControllerEntryAt = null;
                sControllerHistory = null;
                sControllerGoToIndex = null;
                sHistoryEntries = null;
                sEntryIndexField = null;
                sEntryUrlField = null;
                sEntryTransitionField = null;
                sNavigationEntryClass = null;
                sControllerSurfaceResolved = true;
                return;
            }
            try {
                for (Field field : entryFields) {
                    field.setAccessible(true);
                }
                historyEntries.setAccessible(true);
            } catch (Throwable t) {
                Log.w(TAG, "CEM NavigationController fields inaccessible: " + t);
            }
            sControllerLastIndex = lastIndex;
            sControllerEntryAt = entryAt;
            sControllerHistory = history;
            sControllerGoToIndex = goTo;
            sHistoryEntries = historyEntries;
            sNavigationEntryClass = entryClass;
            sEntryIndexField = entryFields[0];
            sEntryUrlField = entryFields[1];
            sEntryTransitionField = entryFields[5];
            sControllerSurfaceResolved = true;
            Log.i(TAG, "CEM NavigationController surface resolved: "
                    + controllerClass.getName() + "." + lastIndex.getName() + "()I, "
                    + entryAt.getName() + "(I)NavigationEntry, history "
                    + history.getName() + "(), goTo="
                    + (goTo == null ? "unavailable" : goTo.getName() + "(I)V")
                    + " (absolute index evidence; runtime-validated)");
        }
    }

    /**
     * Finds the controller's history getter by the shape of its return type.
     * This build obfuscates the NavigationHistory class name, so a name match
     * would never succeed; the structural signature (entry list + int count +
     * entry accessor) is the evidence, and an ambiguous match disables the
     * entry count rather than picking one.
     */
    @Nullable
    private static Method findHistoryGetter(@NonNull Class<?> controllerClass,
                                            @Nullable Class<?> entryClass) {
        if (entryClass == null) {
            return null;
        }
        for (Class<?> current = controllerClass; current != null && current != Object.class;
             current = current.getSuperclass()) {
            Method match = null;
            for (Method method : current.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers())
                        || method.getParameterCount() != 0) {
                    continue;
                }
                Class<?> type = method.getReturnType();
                if (type.isPrimitive() || type == String.class || type == entryClass
                        || !looksLikeNavigationHistory(type, entryClass)) {
                    continue;
                }
                if (match != null && !match.getName().equals(method.getName())) {
                    Log.w(TAG, "CEM NavigationController history getter ambiguous on "
                            + current.getName() + " (" + match.getName() + " / "
                            + method.getName() + "); entry count disabled");
                    return null;
                }
                method.setAccessible(true);
                match = method;
            }
            if (match != null) {
                return match;
            }
        }
        return null;
    }

    private static boolean looksLikeNavigationHistory(@NonNull Class<?> type,
                                                      @NonNull Class<?> entryClass) {
        boolean list = false;
        boolean count = false;
        for (Field field : declaredInstanceFields(type)) {
            if (field.getType() == java.util.ArrayList.class) {
                list = true;
            } else if (field.getType() == int.class) {
                count = true;
            }
        }
        if (!list || !count) {
            return false;
        }
        for (Method method : type.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())
                    && method.getParameterCount() == 1
                    && method.getParameterTypes()[0] == int.class
                    && method.getReturnType() == entryClass) {
                return true;
            }
        }
        return false;
    }

    /** The one declared method with the given arity/return/return-class rules, or null. */
    @Nullable
    private static Method uniqueMethod(@NonNull Class<?> cls, int parameterCount,
                                       @Nullable Class<?> returnType,
                                       @Nullable String returnClassSimpleName) {
        Method match = null;
        for (Class<?> current = cls; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers())
                        || method.getParameterCount() != parameterCount) {
                    continue;
                }
                if (returnType != null && method.getReturnType() != returnType) {
                    continue;
                }
                if (returnClassSimpleName != null
                        && !returnClassSimpleName.equals(
                                method.getReturnType().getSimpleName())) {
                    continue;
                }
                if (match != null) {
                    if (match.getName().equals(method.getName())) {
                        continue; // the same method redeclared by a subclass
                    }
                    Log.w(TAG, "CEM NavigationController role ambiguous on "
                            + cls.getName() + ": " + match.getName() + " / "
                            + method.getName());
                    return null;
                }
                method.setAccessible(true);
                match = method;
            }
        }
        return match;
    }

    /** The single {@code void(int)} method, or null when zero or several exist. */
    @Nullable
    private static Method uniqueVoidInt(@NonNull Class<?> cls) {
        Method match = null;
        for (Class<?> current = cls; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();
                if (Modifier.isStatic(method.getModifiers())
                        || p.length != 1 || p[0] != int.class
                        || method.getReturnType() != void.class) {
                    continue;
                }
                if (match != null && !match.getName().equals(method.getName())) {
                    Log.w(TAG, "CEM NavigationController has several void(int) slots on "
                            + cls.getName() + " (" + match.getName() + " / "
                            + method.getName() + "); goToNavigationIndex disabled");
                    return null;
                }
                method.setAccessible(true);
                match = method;
            }
        }
        return match;
    }

    @NonNull
    private static Field[] declaredInstanceFields(@Nullable Class<?> cls) {
        if (cls == null) {
            return new Field[0];
        }
        List<Field> fields = new ArrayList<>();
        for (Field field : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                fields.add(field);
            }
        }
        return fields.toArray(new Field[0]);
    }

    @Nullable
    private static Field singleFieldOfType(@Nullable Class<?> cls,
                                           @NonNull Class<?> type) {
        Field match = null;
        for (Field field : declaredInstanceFields(cls)) {
            if (field.getType() != type) {
                continue;
            }
            if (match != null) {
                Log.w(TAG, "CEM NavigationHistory has several " + type.getSimpleName()
                        + " fields; entry count disabled");
                return null;
            }
            match = field;
        }
        return match;
    }

    private static int navigationHistoryCount(@NonNull Object controller) {
        try {
            if (sControllerHistory == null || sHistoryEntries == null) {
                return 0;
            }
            Object history = sControllerHistory.invoke(controller);
            if (history == null) {
                return 0;
            }
            Object entries = sHistoryEntries.get(history);
            return entries instanceof java.util.List ? ((java.util.List<?>) entries).size() : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    @Nullable
    private static String entryUrl(@NonNull Object entry) {
        try {
            if (sEntryUrlField == null) {
                return null;
            }
            String spec = gurlSpec(sEntryUrlField.get(entry));
            return spec.isEmpty() ? null : spec;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int entryIndex(@NonNull Object entry) {
        try {
            return sEntryIndexField == null ? HostTabContext.UNKNOWN_INDEX
                    : ((Number) sEntryIndexField.get(entry)).intValue();
        } catch (Throwable t) {
            return HostTabContext.UNKNOWN_INDEX;
        }
    }

    private static int entryTransition(@NonNull Object entry) {
        try {
            return sEntryTransitionField == null ? 0
                    : ((Number) sEntryTransitionField.get(entry)).intValue();
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * Checks the surviving {@code (I)V} controller method against the next
     * real commit. The method's absolute-index semantics are already evidenced
     * by the shipped call sites (the argument is a NavigationEntry index, not
     * a relative offset); this runtime check makes a wrong mapping impossible
     * to keep using instead of silently trusting the structural inference.
     */
    private static void validateGoToResult(@NonNull Object tab, @NonNull CommitInfo commit,
                                           @Nullable EntrySnapshot entry) {
        Integer expected = PENDING_GO_TO.remove(tab);
        if (expected == null) {
            return;
        }
        String expectedUrl = PENDING_GO_TO_URL.remove(tab);
        Long at = PENDING_GO_TO_AT.remove(tab);
        if (entry == null) {
            sGoToIndexRejected = true;
            Log.w(TAG, "CEM goToNavigationIndex could not be verified (entry unavailable);"
                    + " traversal capability disabled");
            return;
        }
        boolean indexMatches = entry.index == expected;
        boolean urlMatches = expectedUrl == null || expectedUrl.equals(entry.url);
        if (!indexMatches || !urlMatches) {
            sGoToIndexRejected = true;
            Log.w(TAG, "CEM goToNavigationIndex semantics rejected: requested=" + expected
                    + " " + expectedUrl + " committed=" + entry.index + " " + entry.url
                    + " atGen=" + at + " commit=" + commit
                    + "; refusing further traversals");
        } else {
            Log.i(TAG, "CEM goToNavigationIndex verified: entry=" + expected
                    + " url=" + entry.url);
        }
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
        EntrySnapshot entry = readCommittedEntry(tab, url);
        int index = entry == null ? HostTabContext.UNKNOWN_INDEX : entry.index;
        int count = entry == null ? 0 : entry.count;
        Object webContents = invoke(sGetWebContents, tab);
        PENDING_LOADS.remove(tab);
        CommitInfo commit;
        synchronized (LOCK) {
            TabState state = TABS.get(tab);
            if (state != null && (state.removed || state.tab.get() != tab)) {
                return;
            }
            CommitInfo previous = COMMITS.get(tab);
            long navGen = previous == null ? 1L : previous.navigationGeneration + 1;
            // The fallback seam has no same-document observation, so every
            // reported commit advances the document generation. Treating an
            // unknown commit as a new document is the fail-closed direction:
            // it can only revoke authority, never preserve it across a commit.
            long docGen = previous == null ? 1L : previous.documentGeneration + 1;
            commit = new CommitInfo(navGen, docGen, index, count, transition, url, webContents, null);
            COMMITS.put(tab, commit);
            if (state != null) {
                state.navigationGeneration = navGen;
                state.documentGeneration = docGen;
                state.navigationEntryIndex = index;
                state.navigationEntryCount = count;
                state.lastTransition = transition;
                state.lastCommit = commit;
                state.webContents = webContents;
            }
        }
        validateGoToResult(tab, commit, entry);
    }

    /** The latest commit Chrome reported for {@code tab}, or null. */
    @Nullable
    public static CommitInfo commitOf(@Nullable Object tab) {
        CommitInfo commit = tab == null ? null : COMMITS.get(tab);
        return commit != null && !commit.terminated ? commit : null;
    }

    /** Sensitive API fields require the original tab, document and current entry. */
    @Nullable
    static CommitInfo verifiedCommit(Object tab) {
        CommitInfo commit = commitOf(tab);
        if (commit == null || commit.entryIndex < 0 || commit.documentGeneration <= 0) return null;
        Object contents = commit.contents.get();
        if (contents == null || contents != invoke(sGetWebContents, tab)) return null;
        EntrySnapshot entry = readCommittedEntry(tab, commit.url);
        return entry != null && entry.index == commit.entryIndex && commitOf(tab) == commit
                ? commit : null;
    }

    @Nullable
    static Integer primaryFrameProcess(Object tab, CommitInfo commit, HostFrameQuery.Frames tree)
            throws ReflectiveOperationException {
        Object contents = commit.contents.get();
        if (contents == null || contents != invoke(sGetWebContents, tab)) return null;
        Integer process = HostFrameQuery.primaryProcess(contents, tree);
        return verifiedCommit(tab) == commit ? process : null;
    }

    static boolean currentFrames(Object tab, CommitInfo commit, HostFrameQuery.Frames frames)
            throws ReflectiveOperationException {
        return verifiedCommit(tab) == commit && frames.current(commit.contents.get());
    }

    static int regularTabId(Object tab) {
        if (!Boolean.FALSE.equals(invoke(sIsIncognito, tab))) return -1;
        Object id = invoke(sGetId, tab);
        return id instanceof Integer ? (int) id : -1;
    }

    static boolean markContentFrame(Object tab, CommitInfo commit, String key, String value) {
        if (regularTabId(tab) < 0 || verifiedCommit(tab) != commit) return false;
        return HostFrameQuery.mark(commit.contents.get(), key, value);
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
        pollTabs(tabs);
    }

    private static void pollTabs(List<Object> tabs) {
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
                        ContentScriptHost.removed(hostId);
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
     * duplicate entry). The index came from this bridge's own entry-identity
     * mapping, so it is a logical entry identity, not a URL guess.
     *
     * <p>Chrome 158 obfuscates the controller method names, so the traversal
     * slot is the unique {@code void(int)} method of the real controller, and
     * its absolute-index semantics are evidence-based (158 call sites pass a
     * NavigationEntry index). The first real commit after a traversal is
     * checked against the requested entry index and URL; a mismatch disables
     * the capability instead of silently navigating to a wrong history entry.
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
        if (sGoToIndexRejected) {
            Log.w(TAG, "CEM host traversal refused: goToNavigationIndex was rejected by"
                    + " runtime validation");
            return false;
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
            resolveControllerSurface(controller.getClass());
            if (sControllerLastIndex == null || sControllerGoToIndex == null) {
                return false;
            }
            Object current = sControllerLastIndex.invoke(controller);
            if (current instanceof Integer && (Integer) current == index) {
                return true;
            }
            String targetUrl = "";
            if (sControllerEntryAt != null) {
                try {
                    Object entry = sControllerEntryAt.invoke(controller, index);
                    if (entry != null) {
                        String spec = entryUrl(entry);
                        if (spec != null) {
                            targetUrl = spec;
                        }
                    }
                } catch (Throwable ignored) {
                    // The index/URL verification still runs on the commit.
                }
            }
            PENDING_GO_TO.put(tab, index);
            PENDING_GO_TO_URL.put(tab, targetUrl);
            PENDING_GO_TO_AT.put(tab, System.currentTimeMillis());
            sControllerGoToIndex.invoke(controller, index);
            Log.i(TAG, "CEM host navigation to entry " + index + " (" + targetUrl
                    + ") requested via " + sControllerGoToIndex.getName() + "(int)");
            return true;
        } catch (Throwable t) {
            PENDING_GO_TO.remove(tab);
            PENDING_GO_TO_URL.remove(tab);
            PENDING_GO_TO_AT.remove(tab);
            Log.w(TAG, "CEM host navigation to entry " + index + " failed", t);
            return false;
        }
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
        return createTab(activity, url, useCurrentTabAsParent) != null;
    }

    static Object createTab(Activity activity, String url, boolean useCurrentTabAsParent) {
        return createExtensionTab(activity, url,
                useCurrentTabAsParent ? parentTabForNewTab() : null, INVALID_TAB_INDEX);
    }

    @Nullable
    static Object createExtensionTab(Activity activity, String url, Object parent, int position) {
        try {
            resolveTabCreator(activity);
            if (sCreator == null) {
                Log.i(TAG, "CEM host tab creation unavailable: no TabCreator-shaped getter on "
                        + activity.getClass().getName());
                return null;
            }
            Object params = newLoadUrlParams(url, PAGE_TRANSITION_AUTO_TOPLEVEL);
            Object created = null;
            if (position >= 0) {
                // ChromeTabCreator's null-Intent overload resolves the actual
                // parent's model index and places the new tab immediately next
                // to it. The caller also checks the resulting live model.
                if (parent == null || sCreateWithIntent == null
                        || !sCreateWithIntent.getParameterTypes()[2].isInstance(parent)) return null;
            }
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
                return null;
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
            return created;
        } catch (Throwable t) {
            Log.w(TAG, "CEM host tab creation failed: " + url, t);
            return null;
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
        Method found = null;
        for (Method method : type.getMethods()) {
            Class<?>[] p = method.getParameterTypes();
            if (method.isBridge() || method.isSynthetic()
                    || java.lang.reflect.Modifier.isStatic(method.getModifiers())
                    || method.getReturnType().isPrimitive()
                    || p.length != (extra == null ? 3 : 4)
                    || p[0] != loadUrlParams || p[1] != int.class || p[2].isPrimitive()
                    || (extra != null && p[3] != extra)) continue;
            if (found != null) return null;
            found = method;
        }
        return found;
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
