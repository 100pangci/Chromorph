// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.JavascriptInterface;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.Json;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Provides the page half of the official-Chrome to engine bridge.
 *
 * <p>Chrome 158 renamed the renderer-facing Java API, but two pieces survived
 * with usable structure: {@code JavascriptInjectorImpl} still accepts a live
 * {@code WebContents} and exposes a method with the signature
 * {@code (Object, String, OriginMatcher)} — the origin-constrained interface
 * injection — and {@code OriginMatcher} still constructs and accepts a rule
 * list. This bridge uses exactly that upstream mechanism; it does not evaluate
 * script on its own and does not fake a JS API.
 *
 * <p>A Java object is injected under the fixed name {@code cemHost} for one
 * origin only: an origin that the page currently has, and that an enabled
 * engine extension declared in its granted host permissions. The origin
 * matcher enforces the same origin inside Chromium, every {@code send} call
 * re-reads the tab URL before forwarding, and the payload must be a JSON
 * object of bounded size. The engine receives the message through its real
 * {@code MessageService} channel; the worker answers with {@code sendResponse}
 * and the page polls the result.
 *
 * <p>The bridge is a capability provider, not a general-purpose scripting
 * surface: it exposes no browsing API, opens no navigation, and refuses every
 * origin that no extension has host access to.
 */
public final class HostPageBridge {

    private static final String TAG = "CEM";
    /** Interface name visible in the page as {@code window.cemHost}. */
    private static final String INTERFACE_NAME = "cemHost";
    private static final int MAX_PAYLOAD_BYTES = 16 * 1024;
    private static final int MAX_RESULTS = 64;
    private static final long POLL_INTERVAL_MS = 750;
    private static final long AUTH_REFRESH_MS = 15_000;

    /**
     * One authorized page: the document this object represents.
     *
     * <p>The interface keeps only logical identity — the tab/document snapshot
     * it was injected for, never a live TabImpl or WebContents. Every entry
     * point re-reads the tab from {@link HostTabBridge} and compares document
     * generations, so a call arriving from a document Chrome already replaced
     * fails closed even when the origin and the URL stay the same.
     */
    public static final class PageInterface {
        /**
         * One completed engine round trip together with the identity it was
         * produced for. Delivery re-checks that identity, so an answer that
         * arrives after a reload, a session reconnect, a navigation away or an
         * extension disable is refused instead of being handed to a document
         * that never asked for it.
         */
        private static final class Stored {
            final String response;
            final HostTabContext document;
            final String origin;
            final String extensionId;

            Stored(String response, HostTabContext document, String origin,
                   String extensionId) {
                this.response = response;
                this.document = document;
                this.origin = origin;
                this.extensionId = extensionId;
            }
        }

        private final HostTabContext document;
        private final long profileId;
        private final int hostTabId;
        private final long logicalId;
        private final long tabGeneration;
        private final String origin;
        private final String extensionId;
        private final Map<String, Stored> results =
                Collections.synchronizedMap(new LinkedHashMap<String, Stored>());
        private final AtomicLong ids = new AtomicLong();

        PageInterface(HostTabContext document, long profileId, int hostTabId,
                      long logicalId, long tabGeneration, String origin,
                      String extensionId) {
            this.document = document;
            this.profileId = profileId;
            this.hostTabId = hostTabId;
            this.logicalId = logicalId;
            this.tabGeneration = tabGeneration;
            this.origin = origin;
            this.extensionId = extensionId;
        }

        /** Returns a small identity receipt; proves the interface is live. */
        @JavascriptInterface
        public String hello() {
            Map<String, Object> reply = new LinkedHashMap<>();
            reply.put("ok", true);
            reply.put("origin", origin);
            reply.put("tabId", hostTabId);
            reply.put("extension", extensionId);
            reply.put("protocol", 1);
            return Json.write(reply);
        }

        /**
         * Accepts one JSON object payload and starts an engine round trip.
         *
         * <p>Runs in the renderer's Java-interface call on the UI thread, so it
         * only validates and enqueues. The answer is fetched with
         * {@link #poll(String)}.
         */
        @JavascriptInterface
        public String send(String payloadJson) {
            if (payloadJson == null || payloadJson.isEmpty()
                    || payloadJson.length() > MAX_PAYLOAD_BYTES) {
                return error("payload size", "payload must be a JSON object under "
                        + MAX_PAYLOAD_BYTES + " bytes");
            }
            Object parsed;
            try {
                parsed = Json.parse(payloadJson);
            } catch (Throwable t) {
                return error("payload json", "payload is not valid JSON");
            }
            if (!(parsed instanceof Map)) {
                return error("payload json", "payload must be a JSON object");
            }
            HostTabBridge.TabView current = currentTab();
            if (current == null) {
                return error("origin", "the tab is no longer live");
            }
            HostTabContext currentContext = current.context();
            if (!document.authorizesDocument(currentContext)) {
                // The interface object itself does not carry which document is
                // asking; the tab's committed document generation does. A call
                // from a replaced document, a reconnected engine session or an
                // unidentified generation is refused until the poll injects
                // the interface again for the new one.
                return error("document",
                        "the document that owns this interface is no longer current");
            }
            String currentOrigin = currentContext.origin();
            if (!origin.equals(currentOrigin)) {
                return error("origin", "the document origin is no longer authorized");
            }
            if (!extensionId.equals(extensionForOrigin(origin))) {
                return error("extension",
                        "no enabled extension authorizes this origin any more");
            }
            String requestId = Long.toString(ids.incrementAndGet());
            results.put(requestId, new Stored(pending(), document, origin, extensionId));
            trimResults();
            final String id = requestId;
            HostPageBridge.SENDER.execute(() -> {
                String response;
                try {
                    response = HostPageBridge.forward(extensionId, payloadJson);
                } catch (Throwable t) {
                    response = error("engine", String.valueOf(t));
                }
                Stored previous = results.get(id);
                if (previous == null) {
                    return; // revoked while the engine round trip ran
                }
                results.put(id, new Stored(response, previous.document,
                        previous.origin, previous.extensionId));
            });
            Map<String, Object> reply = new LinkedHashMap<>();
            reply.put("ok", true);
            reply.put("requestId", requestId);
            return Json.write(reply);
        }

        /**
         * Returns the state of one request started by {@link #send(String)}.
         *
         * <p>Delivery repeats the submission checks: the request is returned
         * only while the same document and runtime session are current, the
         * origin still matches, and the same enabled extension still owns the
         * origin. Otherwise the stored answer is dropped.
         */
        @JavascriptInterface
        public String poll(String requestId) {
            Stored stored = requestId == null ? null : results.get(requestId);
            if (stored == null) {
                return error("unknown request", "no such request id");
            }
            HostTabBridge.TabView current = currentTab();
            HostTabContext currentContext = current == null ? null : current.context();
            if (stored.document.authorizesDocument(currentContext)) {
                String currentOrigin = currentContext.origin();
                if (stored.origin.equals(currentOrigin)
                        && stored.extensionId.equals(extensionForOrigin(stored.origin))) {
                    return stored.response;
                }
            }
            results.remove(requestId);
            return error("document",
                    "the request's document, session or extension authorization is gone");
        }

        /** The page reports what it observed; recorded for acceptance evidence. */
        @JavascriptInterface
        public String report(String observation) {
            Log.i(TAG, "CEM page observed: origin=" + origin + " tab=" + hostTabId
                    + " extension=" + extensionId + " " + observation);
            sLastReport = origin + " " + observation;
            return "{\"ok\":true}";
        }

        private HostTabBridge.TabView currentTab() {
            for (HostTabBridge.TabView view : HostTabBridge.snapshot()) {
                if (view.hostTabId == hostTabId && view.profileId == profileId
                        && view.logicalId == logicalId
                        && view.generation == tabGeneration) {
                    return view;
                }
            }
            return null;
        }

        private void trimResults() {
            if (results.size() <= MAX_RESULTS) {
                return;
            }
            String first = results.keySet().iterator().next();
            results.remove(first);

        }
    }

    private static final Object LOCK = new Object();

    /**
     * One injector per host tab (one WebContents), keyed by the registry's
     * logical tab identity rather than by the WebContents object. The value
     * holds the injector, which natively holds the WebContents, so a
     * WeakHashMap keyed by WebContents would keep its own key strongly
     * reachable. Entries are released explicitly when the tab closes
     * ({@link #onTabRemoved}) and pruned on each poll as a safety net.
     */
    // Guarded by LOCK: every access (poll, inject, tab removal) holds it.
    private static final Map<InjectionKey, Injection> INJECTIONS =
            new HashMap<InjectionKey, Injection>();

    private static final class InjectionKey {
        final long logicalId;
        final long tabGeneration;

        InjectionKey(long logicalId, long tabGeneration) {
            this.logicalId = logicalId;
            this.tabGeneration = tabGeneration;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof InjectionKey)) {
                return false;
            }
            InjectionKey key = (InjectionKey) other;
            return logicalId == key.logicalId && tabGeneration == key.tabGeneration;
        }

        @Override
        public int hashCode() {
            return 31 * Long.hashCode(logicalId) + Long.hashCode(tabGeneration);
        }
    }
    private static final ExecutorService SENDER = Executors.newSingleThreadExecutor(
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread thread = new Thread(r, "cem-page-bridge");
                    thread.setDaemon(true);
                    return thread;
                }
            });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile boolean sInstalled;
    private static volatile boolean sPolling;
    private static volatile IpcPeer sPeer;
    private static volatile long sAuthRefreshedAt;
    /** True while one authorization refresh is queued or running on SENDER. */
    private static volatile boolean sAuthRefreshing;
    private static volatile List<Map<String, Object>> sExtensions =
            Collections.emptyList();
    private static volatile String sLastReport = "";
    private static volatile String sLastForward = "";

    private static Constructor<?> sInjectorCtor;
    private static Method sAddToOrigins;
    private static Constructor<?> sMatcherCtor;
    private static Method sSetRules;

    private static final class Injection {
        /** The one JavascriptInjectorImpl this process created for this WebContents. */
        final Object injector;
        /** The document the current named object was created for. */
        final HostTabContext document;
        final String origin;
        final String extensionId;
        final Object interfaceObject;

        Injection(Object injector, HostTabContext document, String origin,
                  String extensionId, Object interfaceObject) {
            this.injector = injector;
            this.document = document;
            this.origin = origin;
            this.extensionId = extensionId;
            this.interfaceObject = interfaceObject;
        }
    }

    private HostPageBridge() {}

    /**
     * Resolves the injector surface. Safe to call repeatedly; returns false
     * until the split-hosted classes exist.
     */
    public static boolean install(@NonNull ClassLoader loader,
                                  @NonNull HostCapabilityReport report) {
        if (sInstalled) {
            return true;
        }
        try {
            Class<?> injectorImpl = HostProbe.hostClass(
                    "org.chromium.content.browser.JavascriptInjectorImpl", loader);
            Class<?> matcherClass = HostProbe.hostClass(
                    "org.chromium.components.origin_matcher.OriginMatcher", loader);
            if (injectorImpl == null || matcherClass == null) {
                throw new ClassNotFoundException("injector or OriginMatcher");
            }
            Constructor<?> injectorCtor = null;
            Method addToOrigins = null;
            for (Constructor<?> candidate : injectorImpl.getDeclaredConstructors()) {
                Class<?>[] params = candidate.getParameterTypes();
                if (params.length == 1 && params[0].getName().endsWith("WebContentsImpl")) {
                    injectorCtor = candidate;
                    break;
                }
            }
            for (Method method : injectorImpl.getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 3 && params[1] == String.class
                        && params[2] == matcherClass) {
                    addToOrigins = method;
                    break;
                }
            }
            Constructor<?> matcherCtor;
            try {
                matcherCtor = matcherClass.getDeclaredConstructor();
            } catch (Throwable t) {
                matcherCtor = null;
            }
            Method setRules = null;
            for (Method method : matcherClass.getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1 && params[0] == List.class) {
                    setRules = method;
                    break;
                }
            }
            if (injectorCtor == null || addToOrigins == null
                    || matcherCtor == null || setRules == null) {
                Log.d(TAG, "CEM page bridge surfaces incomplete: injector="
                        + (injectorCtor != null) + " add=" + (addToOrigins != null)
                        + " matcher=" + (matcherCtor != null) + " rules=" + (setRules != null));
                return false;
            }
            injectorCtor.setAccessible(true);
            addToOrigins.setAccessible(true);
            matcherCtor.setAccessible(true);
            setRules.setAccessible(true);
            sInjectorCtor = injectorCtor;
            sAddToOrigins = addToOrigins;
            sMatcherCtor = matcherCtor;
            sSetRules = setRules;
            sInstalled = true;
            report.put(CapabilityIds.HOST_PAGE_SCRIPT, HostCapabilityReport.State.PRESENT,
                    "Chromium JavascriptInjectorImpl, origin-constrained injection"
                            + " (renamed members matched structurally)");
            report.put(CapabilityIds.HOST_PAGE_BRIDGE, HostCapabilityReport.State.PRESENT,
                    "cemHost Java interface bound to the tab; every send revalidates origin");
            startPolling();
            Log.i(TAG, "CEM page bridge installed: injector=" + injectorImpl.getName()
                    + " add=" + addToOrigins.getName() + " rules=" + setRules.getName());
            return true;
        } catch (Throwable t) {
            Log.d(TAG, "CEM page bridge surfaces not resolvable yet: " + t);
            return false;
        }
    }

    /** Called when the engine session becomes active. */
    public static void onEngineAttached(@NonNull IpcPeer peer) {
        sPeer = peer;
        sAuthRefreshedAt = 0L;
        sAuthRefreshing = false;
        refreshAuthorization();
    }

    public static void onEngineDetached(String reason) {
        // The injected object and its native JavascriptInjector belong to the
        // page, not to the engine session, and the native constructor CHECKs
        // that a WebContents has at most one injector. Keep the per-WebContents
        // record across a session restart: a later session reuses the same
        // injector instead of constructing a second one, which would abort the
        // browser process. Sends made while the engine is detached answer
        // "no active engine session" and are not queued.
        sPeer = null;
        Log.i(TAG, "CEM page bridge detached from engine: " + reason);
    }

    /**
     * Releases the injector record for one closed tab. Chrome destroyed the
     * TabImpl and its WebContents, so the injector is gone with them; called
     * from {@link HostTabBridge} at the removal observation, independent of
     * the engine session state.
     */
    static void onTabRemoved(long logicalId, long tabGeneration) {
        synchronized (LOCK) {
            INJECTIONS.remove(new InjectionKey(logicalId, tabGeneration));
        }
    }

    @NonNull
    public static String lastReport() {
        return sLastReport;
    }

    @NonNull
    public static String lastForward() {
        return sLastForward;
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
                    Log.w(TAG, "CEM page bridge poll failed", t);
                } finally {
                    MAIN.postDelayed(this, POLL_INTERVAL_MS);
                }
            }
        }, POLL_INTERVAL_MS);
    }

    /** Injects the bridge on every authorized regular tab document. */
    private static void poll() {
        // This runs on the main looper, in the browser process. Never touch
        // IpcPeer here: isActive() takes the peer lock and a concurrent
        // blocking request (the authorization refresh) may hold it for
        // seconds, which is exactly how Chrome ANR'd once. Detach sets
        // sPeer to null; an unexpectedly dead transport is reported by the
        // background forward path instead.
        IpcPeer peer = sPeer;
        if (peer == null) {
            return;
        }
        // No pre-stamp here: only a successful list refresh advances the
        // cache. A cold browser can keep the engine's UI thread busy past the
        // request timeout; pre-stamping on an attempt that failed would leave
        // the authorization list empty for a whole refresh interval, and
        // every navigation in it would silently miss the injection.
        if (System.currentTimeMillis() - sAuthRefreshedAt > AUTH_REFRESH_MS) {
            refreshAuthorization();
        }
        List<HostTabBridge.TabView> tabs = HostTabBridge.snapshot();
        Set<InjectionKey> live = new HashSet<>();
        for (HostTabBridge.TabView tab : tabs) {
            if (tab.incognito || tab.webContents == null) {
                continue;
            }
            // Liveness is independent of the current origin: a tab that is
            // open but on an unauthorized origin must keep its injector record,
            // because constructing a second injector for the same WebContents
            // aborts the browser process.
            live.add(new InjectionKey(tab.logicalId, tab.generation));
            String origin = originOf(tab.url);
            if (origin == null) {
                continue;
            }
            String extension = extensionForOrigin(origin);
            if (extension == null) {
                continue;
            }
            synchronized (LOCK) {
                Injection existing = INJECTIONS.get(
                        new InjectionKey(tab.logicalId, tab.generation));
                if (existing != null && existing.origin.equals(origin)
                        && existing.extensionId.equals(extension)
                        && existing.document.sameDocumentAs(tab.context())) {
                    continue;
                }
                if (existing != null && existing.origin.equals(origin)
                        && existing.extensionId.equals(extension)
                        && !tab.context().hasIdentifiedDocument()) {
                    // The host cannot tell whether this is a new document. A
                    // second interface for the same WebContents would abort
                    // the browser (JavascriptInjectorImpl is per-WebContents),
                    // and the existing interface already fails closed on
                    // every call. Keep it instead of re-injecting forever.
                    continue;
                }
                try {
                    inject(tab, origin, extension);
                } catch (Throwable t) {
                    Log.w(TAG, "CEM page bridge injection failed for " + origin + ": " + t);
                }
            }
        }
        // Safety net for tabs whose removal observation raced the poll: a
        // record whose tab is no longer live cannot be re-injected against a
        // destroyed WebContents anyway, so it is safe to drop.
        synchronized (LOCK) {
            INJECTIONS.keySet().retainAll(live);
        }
    }

    /**
     * Injects one Java object for one origin.
     *
     * <p>Only an origin that an enabled extension has in its granted host
     * permissions reaches this point; the matcher repeats the same decision
     * inside Chromium so a frame from any other origin never receives the
     * object.
     */
    private static void inject(@NonNull HostTabBridge.TabView tab, @NonNull String origin,
                               @NonNull String extensionId) throws Exception {
        // One JavascriptInjectorImpl per WebContents, ever: the native Init
        // CHECKs that no injector exists yet. A second injection (new origin,
        // new extension, a new document, or a restarted engine session) reuses
        // the injector created the first time and replaces the named object
        // through the same addInterface call.
        InjectionKey key = new InjectionKey(tab.logicalId, tab.generation);
        Injection existing = INJECTIONS.get(key);
        Object injector = existing != null
                ? existing.injector
                : sInjectorCtor.newInstance(tab.webContents);
        Object matcher = sMatcherCtor.newInstance();
        Object bad = sSetRules.invoke(matcher, List.of(origin));
        if (bad instanceof List && !((List<?>) bad).isEmpty()) {
            throw new IllegalStateException("origin matcher rejected " + origin + ": " + bad);
        }
        HostTabContext document = tab.context();
        Object iface = new PageInterface(document, tab.profileId, tab.hostTabId,
                tab.logicalId, tab.generation, origin, extensionId);
        sAddToOrigins.invoke(injector, iface, INTERFACE_NAME, matcher);
        INJECTIONS.put(key, new Injection(injector, document, origin, extensionId, iface));
        Log.i(TAG, "CEM page bridge injected as " + INTERFACE_NAME + " for " + origin
                + " (extension " + extensionId + ", tab " + tab.hostTabId
                + ", doc=" + document.documentGeneration
                + (existing != null ? ", reused injector" : ", new injector") + ")");
    }

    /**
     * Forwards one payload through the real engine message channel.
     *
     * <p>Runs on the bridge executor, never on the UI or renderer thread. The
     * engine cannot wait for the worker inside its UI thread (Android's
     * message pump rejects a nested loop), so the send transaction returns a
     * request id and this method polls the engine for the recorded answer.
     */
    @NonNull
    private static String forward(@NonNull String extensionId, @NonNull String payloadJson) {
        IpcPeer peer = sPeer;
        if (peer == null || !peer.isActive()) {
            return error("engine", "no active engine session");
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("id", extensionId);
        params.put("message", payloadJson);
        params.put("timeout_ms", 15000);
        long started = System.currentTimeMillis();
        try {
            Map<String, Object> result = peer.requestBlocking(
                    "engine.runtime.message", params, 12_000);
            Object requestId = result.get("request_id");
            if (Boolean.TRUE.equals(result.get("ok")) && requestId instanceof String) {
                result = awaitReply(peer, extensionId, (String) requestId, started);
            }
            Map<String, Object> reply = new LinkedHashMap<>();
            reply.put("state", "done");
            reply.put("ok", Boolean.TRUE.equals(result.get("ok"))
                    && !"pending".equals(result.get("state")));
            reply.put("extension", extensionId);
            reply.put("elapsed_ms", System.currentTimeMillis() - started);
            if (result.get("response_json") != null) {
                reply.put("response_json", result.get("response_json"));
            }
            if (result.get("response") != null) {
                reply.put("response", result.get("response"));
            }
            if (result.get("code") != null) {
                reply.put("code", result.get("code"));
            }
            if (result.get("detail") != null) {
                reply.put("detail", result.get("detail"));
            }
            sLastForward = "ok=" + reply.get("ok") + " extension=" + extensionId
                    + " elapsed=" + reply.get("elapsed_ms");
            Log.i(TAG, "CEM page bridge engine reply: " + Json.write(reply));
            return Json.write(reply);
        } catch (Throwable t) {
            sLastForward = "failed:" + t;
            return error("engine", String.valueOf(t));
        }
    }

    /** Polls the engine for one recorded message answer, then cancels on timeout. */
    @NonNull
    private static Map<String, Object> awaitReply(@NonNull IpcPeer peer,
                                                  @NonNull String extensionId,
                                                  @NonNull String requestId,
                                                  long started) throws Exception {
        long deadline = started + 16000;
        Map<String, Object> last = null;
        while (System.currentTimeMillis() < deadline) {
            Map<String, Object> poll = new LinkedHashMap<>();
            poll.put("id", extensionId);
            poll.put("action", "result");
            poll.put("request_id", requestId);
            last = peer.requestBlocking("engine.runtime.message", poll, 4000);
            if (!"pending".equals(last.get("state"))
                    || !Boolean.TRUE.equals(last.get("ok"))) {
                return last;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Map<String, Object> cancel = new LinkedHashMap<>();
        cancel.put("id", extensionId);
        cancel.put("action", "cancel");
        cancel.put("request_id", requestId);
        try {
            peer.requestBlocking("engine.runtime.message", cancel, 4000);
        } catch (Throwable ignored) {
            // The timeout answer below is the authoritative result.
        }
        Map<String, Object> timeout = new LinkedHashMap<>();
        timeout.put("ok", Boolean.FALSE);
        timeout.put("state", "failed");
        timeout.put("code", "TIMEOUT");
        timeout.put("detail", "the extension worker did not answer within "
                + (System.currentTimeMillis() - started) + " ms");
        return timeout;
    }

    /** Refreshes the enabled-extension host-permission view from the engine. */
    private static void refreshAuthorization() {
        IpcPeer peer = sPeer;
        if (peer == null || sAuthRefreshing) {
            return;
        }
        sAuthRefreshing = true;
        SENDER.execute(() -> {
            try {
                // A cold engine may still be finishing browser startup on its
                // UI thread; the list request is short once it runs, but the
                // queue behind startup can exceed a narrow timeout.
                Map<String, Object> result = peer.requestBlocking(
                        "engine.extension.list", new LinkedHashMap<>(), 10_000);
                Object rows = result.get("extensions");
                List<Map<String, Object>> parsed = new ArrayList<>();
                if (rows instanceof List) {
                    for (Object row : (List<?>) rows) {
                        if (row instanceof Map) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> map = (Map<String, Object>) row;
                            parsed.add(map);
                        }
                    }
                }
                sExtensions = Collections.unmodifiableList(parsed);
                sAuthRefreshedAt = System.currentTimeMillis();
                Log.i(TAG, "CEM page bridge authorization refreshed: "
                        + parsed.size() + " extension(s) visible");
            } catch (Throwable t) {
                // Leave the cache stale so the next poll retries, but do not
                // spin: one attempt every few seconds while the engine
                // settles.
                sAuthRefreshedAt = System.currentTimeMillis()
                        - (AUTH_REFRESH_MS - 3000);
                Log.w(TAG, "CEM page bridge cannot read engine extension list: " + t);
            } finally {
                sAuthRefreshing = false;
            }
        });
    }

    /**
     * Returns the first enabled extension whose granted host permissions cover
     * {@code origin}, or null when none does.
     */
    @Nullable
    private static String extensionForOrigin(@NonNull String origin) {
        for (Map<String, Object> extension : sExtensions) {
            if (!Boolean.TRUE.equals(extension.get("enabled"))) {
                continue;
            }
            Object id = extension.get("id");
            Object hosts = extension.get("host_permissions");
            if (!(id instanceof String) || !(hosts instanceof List)) {
                continue;
            }
            for (Object pattern : (List<?>) hosts) {
                if (pattern instanceof String && patternCoversOrigin((String) pattern, origin)) {
                    return (String) id;
                }
            }
        }
        return null;
    }

    /**
     * Matches one manifest host-permission pattern against an origin.
     *
     * <p>Only http(s) patterns are considered. The match is on the pattern's
     * origin part (before the path); {@code *} matches any scheme or host,
     * a leading {@code *.} matches subdomains, and a missing port means "the
     * scheme's default port". This is deliberately narrower than
     * {@code URLPattern}: the page bridge only needs to recognize the loopback
     * test origin and refuses anything it cannot parse exactly.
     */
    private static boolean patternCoversOrigin(@NonNull String pattern,
                                               @NonNull String origin) {
        String normalized = pattern.trim().toLowerCase(Locale.ROOT);
        int schemeEnd = normalized.indexOf("://");
        if (schemeEnd <= 0) {
            return false;
        }
        String scheme = normalized.substring(0, schemeEnd);
        if (!scheme.equals("http") && !scheme.equals("https") && !scheme.equals("*")) {
            return false;
        }
        String rest = normalized.substring(schemeEnd + 3);
        int path = rest.indexOf('/');
        if (path >= 0) {
            rest = rest.substring(0, path);
        }
        String wanted = origin.toLowerCase(Locale.ROOT);
        int wantedSchemeEnd = wanted.indexOf("://");
        if (wantedSchemeEnd <= 0) {
            return false;
        }
        String wantedScheme = wanted.substring(0, wantedSchemeEnd);
        if (!scheme.equals("*") && !scheme.equals(wantedScheme)) {
            return false;
        }
        String wantedHostPort = wanted.substring(wantedSchemeEnd + 3);
        if (rest.isEmpty() || wantedHostPort.isEmpty()) {
            return false;
        }
        if (rest.equals(wantedHostPort)) {
            return true;
        }
        if (rest.startsWith("*.")) {
            String suffix = rest.substring(1); // ".domain:port"
            int wantedColon = wantedHostPort.lastIndexOf(':');
            String wantedHost = wantedColon < 0 ? wantedHostPort
                    : wantedHostPort.substring(0, wantedColon);
            String wantedPort = wantedColon < 0 ? "" : wantedHostPort.substring(wantedColon);
            if (wantedHost.endsWith(suffix)) {
                return true;
            }
            int suffixColon = suffix.lastIndexOf(':');
            if (suffixColon >= 0) {
                String hostOnly = suffix.substring(0, suffixColon);
                String portOnly = suffix.substring(suffixColon);
                return wantedHost.endsWith(hostOnly)
                        && (wantedPort.equals(portOnly) || wantedPort.isEmpty());
            }
            return wantedHost.endsWith(suffix);
        }
        return false;
    }

    /** Returns the lower-case http(s) origin of a URL, or null. */
    @Nullable
    private static String originOf(@Nullable String url) {
        if (url == null || url.isEmpty()) {
            return null;
        }
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            if (scheme == null) {
                return null;
            }
            scheme = scheme.toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                return null;
            }
            String host = uri.getHost();
            if (host == null || host.isEmpty()) {
                return null;
            }
            int port = uri.getPort();
            return port < 0 ? scheme + "://" + host
                    : scheme + "://" + host + ":" + port;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String pending() {
        return "{\"state\":\"pending\"}";
    }

    private static String error(String code, String detail) {
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("state", "done");
        reply.put("ok", Boolean.FALSE);
        reply.put("code", code);
        reply.put("detail", detail);
        return Json.write(reply);
    }
}