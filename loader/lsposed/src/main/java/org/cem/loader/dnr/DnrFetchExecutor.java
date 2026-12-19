// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.dnr;

import android.util.Log;

import org.cem.loader.cdp.CdpClient;
import org.cem.loader.ipc.IpcPeer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Applies the engine's DNR decisions to requests in the official browser.
 *
 * <p>The engine already evaluates real extension rulesets through Chromium's
 * own {@code CompositeMatcher} ({@code engine.dnr.evaluate}). This class is the
 * execution half: it attaches to the host's page targets over CDP, enables the
 * {@code Fetch} domain for loopback requests, and on every paused request asks
 * the engine for an action:
 *
 * <ul>
 *   <li>{@code block} — {@code Fetch.failRequest} with
 *       {@code BlockedByClient}, the same net error a Chromium block rule
 *       produces;</li>
 *   <li>{@code allow} — {@code Fetch.continueRequest};</li>
 *   <li>{@code redirect} — {@code Fetch.continueRequest} with the rule's
 *       target URL;</li>
 *   <li>no match or evaluation failure — continue (fail open, and log it).
 * </ul>
 *
 * <p>Scope: interception is enabled only for loopback URLs. The engine's IPC
 * does not expose the ruleset's URL filters, so the executor cannot yet derive
 * a narrower Fetch pattern from the rules themselves; loopback is the
 * acceptance scope and keeps ordinary browsing untouched. Decisions are still
 * the engine's, made by the real matcher over the extension's static rulesets.
 *
 * <p>Threading: CDP events arrive on the client's reader thread; calling the
 * client from there would deadlock on its own response. Keep paused requests
 * ordered on a separate worker. Fetch.enable on a different (e.g. frozen)
 * target can wait for seconds and must never stall a live page's requests.
 */
public final class DnrFetchExecutor {

    private static final String TAG = "CEM";
    private static final String URL_PATTERN = "http://127.0.0.1:*/*";
    // A frozen target can wait for the full CDP timeout. Keep discovery and
    // paused requests off these bounded workers. Never block the CDP reader.
    private static final ExecutorService ATTACH = new ThreadPoolExecutor(
            4, 4, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64), task -> {
                Thread thread = new Thread(task, "cem-dnr-enable");
                thread.setDaemon(true);
                return thread;
            });
    private static final int MAX_REDIRECTS_PER_URL = 5;

    private static final ExecutorService WORK = worker("cem-dnr-targets");
    private static final ExecutorService REQUESTS = worker("cem-dnr-fetch");

    private static ExecutorService worker(String name) {
        return Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    private static final DnrTargetSessions TARGET_SESSIONS = new DnrTargetSessions();
    private static final Map<String, Long> REDIRECT_HOPS = new ConcurrentHashMap<>();
    private static final Map<String, Long> REDIRECT_LAST = new ConcurrentHashMap<>();
    /** Extensions whose ruleset the engine has answered for at least once. */
    private static final Set<String> RULESET_READY =
            ConcurrentHashMap.newKeySet();

    private static volatile String regularContext;
    private static volatile IpcPeer sPeer;
    private static volatile boolean sStarted;
    private static volatile CdpClient sClient;

    public static void onEngineDetached(IpcPeer peer) {
        if (sPeer == peer) sPeer = null;
    }

    /** Starts the executor once the engine session and CDP socket both exist. */
    public static void onEngineAttached(final IpcPeer peer) {
        sPeer = peer;
        if (sStarted) {
            return;
        }
        sStarted = true;
        WORK.execute(new Runnable() {
            @Override
            public void run() {
                start();
            }
        });
    }

    private static void start() {
        try {
            CdpClient client = CdpClient.connect();
            client.addListener(new CdpClient.EventListener() {
                @Override
                public void onEvent(String method, Map<String, Object> params,
                                    String sessionId) {
                    onCdpEvent(client, method, params, sessionId);
                }
            });
            Object id = client.call("Target.getBrowserContexts", null)
                    .get("defaultBrowserContextId");
            if (!(id instanceof String) || ((String) id).isEmpty()) {
                client.close();
                Log.w(TAG, "CEM DNR default context unavailable");
                return;
            }
            regularContext = (String) id;
            sClient = client;
            client.call("Target.setDiscoverTargets", singletonMap("discover", true));
            for (Map<String, Object> target : pageTargets(client)) {
                attachTarget(client, target);
            }
            startRulesetWarmUp();
        } catch (Throwable t) {
            Log.w(TAG, "CEM DNR executor cannot start", t);
        }
    }

    /**
     * Static rulesets load asynchronously in the engine after the extension
     * is installed. Evaluation answers {@code NO_RULESETS} until the matcher
     * exists, so one benign evaluation per enabled extension is retried until
     * the engine answers {@code ok} — that is the signal the ruleset is
     * actually loaded and a navigation may be decided.
     */
    private static void startRulesetWarmUp() {
        Thread warmUp = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int attempt = 0; attempt < 15; attempt++) {
                    IpcPeer peer = sPeer;
                    if (peer != null && peer.isActive()) {
                        List<String> ids = enabledExtensions(peer);
                        boolean allReady = !ids.isEmpty();
                        for (String id : ids) {
                            if (RULESET_READY.contains(id)) {
                                continue;
                            }
                            Map<String, Object> params = new LinkedHashMap<>();
                            params.put("id", id);
                            params.put("url", "http://127.0.0.1:8139/m8/warmup");
                            params.put("type", "main_frame");
                            params.put("method", "get");
                            try {
                                Map<String, Object> result = peer.requestBlocking(
                                        "engine.dnr.evaluate", params, 3000);
                                if (Boolean.TRUE.equals(result.get("ok"))) {
                                    RULESET_READY.add(id);
                                    Log.i(TAG, "CEM DNR ruleset ready: extension=" + id);
                                } else {
                                    allReady = false;
                                }
                            } catch (Throwable ignored) {
                                // engine not answering yet; retry
                                allReady = false;
                            }
                        }
                        if (allReady) {
                            return;
                        }
                    }
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                Log.w(TAG, "CEM DNR ruleset warm-up exhausted without an answer");
            }
        }, "cem-dnr-warmup");
        warmUp.setDaemon(true);
        warmUp.start();
    }

    private static void onCdpEvent(CdpClient source, String method, Map<String, Object> params,
                                   String sessionId) {
        if (source != sClient) return;
        if ("Target.targetCreated".equals(method)) {
            Object raw = params.get("targetInfo");
            if (raw instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> info = (Map<String, Object>) raw;
                attachTarget(source, info);
            }
        } else if ("Target.targetDestroyed".equals(method)) {
            TARGET_SESSIONS.destroyed(stringValue(params.get("targetId")));
        } else if ("Target.detachedFromTarget".equals(method)) {
            TARGET_SESSIONS.release(TARGET_SESSIONS.find(stringValue(params.get("sessionId"))));
        } else if ("Fetch.requestPaused".equals(method)) {
            DnrTargetSessions.Lease lease = TARGET_SESSIONS.find(sessionId);
            IpcPeer peer = sPeer;
            REQUESTS.execute(() -> {
                if (source == sClient) handlePaused(source, sessionId, params, lease, peer);
            });
        }
    }

    private static List<Map<String, Object>> pageTargets(CdpClient client)
            throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, Object> result = client.call("Target.getTargets", null);
        Object infos = result.get("targetInfos");
        if (infos instanceof List) {
            for (Object raw : (List<?>) infos) {
                if (raw instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> map = (Map<String, Object>) raw;
                    out.add(map);
                }
            }
        }
        return out;
    }

    private static void attachTarget(CdpClient client, Map<String, Object> info) {
        DnrTargetSessions.Lease lease = TARGET_SESSIONS.reserve(regularContext, info);
        if (lease == null) return;
        try {
            ATTACH.execute(() -> enableFetch(client, lease));
        } catch (RejectedExecutionException e) {
            TARGET_SESSIONS.release(lease);
            Log.w(TAG, "CEM DNR target queue full");
        }
    }

    private static void enableFetch(CdpClient client, DnrTargetSessions.Lease lease) {
        String session = null;
        boolean enabled = false;
        try {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("targetId", lease.target);
            params.put("flatten", true);
            String attached = stringValue(client.call("Target.attachToTarget", params).get("sessionId"));
            if (attached.isEmpty()) return;
            session = attached;
            if (!TARGET_SESSIONS.bind(lease, session) || client != sClient) return;
            Map<String, Object> pattern = new LinkedHashMap<>();
            pattern.put("urlPattern", URL_PATTERN);
            pattern.put("requestStage", "Request");
            Map<String, Object> enable = new LinkedHashMap<>();
            enable.put("patterns", Collections.singletonList(pattern));
            enable.put("handleAuthRequests", false);
            client.callOnSession(session, "Fetch.enable", enable);
            int count = TARGET_SESSIONS.enabled(lease);
            if (count == 0 || client != sClient) return;
            enabled = true;
            Log.i(TAG, "CEM DNR attached target=" + lease.target + " session=" + session);
            Log.i(TAG, "CEM DNR executor ready: attached " + count
                    + " page target(s); pattern=" + URL_PATTERN);
        } catch (Exception e) {
            Log.w(TAG, "CEM DNR cannot attach a page target", e);
        } finally {
            if (!enabled) {
                TARGET_SESSIONS.release(lease);
                if (session != null) {
                    try {
                        client.call("Target.detachFromTarget", singletonMap("sessionId", session));
                    } catch (Exception ignored) {
                        // The target may already have been destroyed.
                    }
                }
            }
        }
    }

    private static void handlePaused(CdpClient client, String sessionId,
                                     Map<String, Object> params,
                                     DnrTargetSessions.Lease lease, IpcPeer peer) {
        Object rawRequestId = params.get("requestId");
        if (client == null || sessionId == null || !(rawRequestId instanceof String)) {
            return;
        }
        String requestId = (String) rawRequestId;
        Map<?, ?> request = params.get("request") instanceof Map
                ? (Map<?, ?>) params.get("request") : Collections.emptyMap();
        String url = stringValue(request.get("url"));
        String method = stringValue(request.get("method"));
        String type = dnrType(stringValue(params.get("resourceType")));
        if (url.isEmpty() || lease == null || TARGET_SESSIONS.find(sessionId) != lease
                || peer == null || peer != sPeer || !peer.isActive()) {
            continueRequest(client, sessionId, requestId, null);
            return;
        }
        Action action = null;
        String extension = null;
        try {
            Decision decision = evaluate(peer, url, method, type);
            action = decision.action;
            extension = decision.extension;
        } catch (Throwable t) {
            Log.w(TAG, "CEM DNR evaluate failed for " + url + ": " + t);
        }
        if (action == null || peer != sPeer || !peer.isActive()
                || TARGET_SESSIONS.find(sessionId) != lease) {
            continueRequest(client, sessionId, requestId, null);
            Log.i(TAG, "CEM DNR continue (no match): url=" + url);
            return;
        }
        // COLLAPSE requires network cancellation as well. Fetch cannot
        // propagate Chromium's should_collapse_initiator to the renderer.
        if (DnrTargetSessions.cancelsRequest(action.type)) {
            Map<String, Object> fail = new LinkedHashMap<>();
            fail.put("requestId", requestId);
            fail.put("errorReason", "BlockedByClient");
            try {
                client.callOnSession(sessionId, "Fetch.failRequest", fail);
                Log.i(TAG, "CEM DNR block applied: url=" + url
                        + " extension=" + extension + " rule=" + action.ruleId);
            } catch (Throwable t) {
                Log.w(TAG, "CEM DNR failRequest failed: " + t);
            }
            return;
        }
        if ("redirect".equals(action.type) && action.redirectUrl != null
                && !action.redirectUrl.isEmpty()) {
            if (action.redirectUrl.equals(url) || redirectLooping(action.redirectUrl)) {
                continueRequest(client, sessionId, requestId, null);
                Log.w(TAG, "CEM DNR redirect suppressed (loop): url=" + url);
                return;
            }
            continueRequest(client, sessionId, requestId, action.redirectUrl);
            Log.i(TAG, "CEM DNR redirect applied: url=" + url + " -> "
                    + action.redirectUrl + " extension=" + extension
                    + " rule=" + action.ruleId);
            return;
        }
        continueRequest(client, sessionId, requestId, null);
        Log.i(TAG, "CEM DNR " + action.type + " applied: url=" + url
                + " extension=" + extension + " rule=" + action.ruleId);
    }

    /**
     * Bounds redirect chains that return to the same URL. Each hop through a
     * target URL is counted inside a five-second window; the sixth hop falls
     * back to a plain continue so a self-referential rule cannot spin the
     * navigations forever.
     */
    private static boolean redirectLooping(String url) {
        long now = System.currentTimeMillis();
        Long last = REDIRECT_LAST.get(url);
        if (last == null || now - last > 5000) {
            REDIRECT_LAST.put(url, now);
            REDIRECT_HOPS.put(url, 1L);
            return false;
        }
        Long previous = REDIRECT_HOPS.get(url);
        long hops = (previous == null ? 0L : previous) + 1L;
        REDIRECT_HOPS.put(url, hops);
        REDIRECT_LAST.put(url, now);
        if (hops > MAX_REDIRECTS_PER_URL) {
            REDIRECT_HOPS.remove(url);
            REDIRECT_LAST.remove(url);
            return true;
        }
        return false;
    }

    private static void continueRequest(CdpClient client, String sessionId,
                                        String requestId, String overrideUrl) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("requestId", requestId);
        if (overrideUrl != null) {
            params.put("url", overrideUrl);
        }
        try {
            client.callOnSession(sessionId, "Fetch.continueRequest", params);
        } catch (Throwable t) {
            Log.w(TAG, "CEM DNR continueRequest failed: " + t);
        }
    }

    private static final class Action {
        final String type;
        final int ruleId;
        final String redirectUrl;

        Action(String type, int ruleId, String redirectUrl) {
            this.type = type;
            this.ruleId = ruleId;
            this.redirectUrl = redirectUrl;
        }
    }

    private static final class Decision {
        final Action action;
        final String extension;

        Decision(Action action, String extension) {
            this.action = action;
            this.extension = extension;
        }
    }

    /**
     * Asks the engine for the first matched action across enabled extensions.
     *
     * <p>Chromium's network stack evaluates every extension's ruleset and
     * applies a globally ordered action; the IPC surface exposes one
     * extension id per call. With more than one ruleset extension installed
     * the executor applies the first match, which is exact for the single
     * ruleset it is scoped to and documented as a limitation otherwise.
     */
    private static Decision evaluate(IpcPeer peer, String url, String method, String type)
            throws Exception {
        if (peer == null || !peer.isActive()) {
            return new Decision(null, null);
        }
        for (String extensionId : enabledExtensions(peer)) {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("id", extensionId);
            params.put("url", url);
            params.put("type", type);
            params.put("method", method.toLowerCase(java.util.Locale.ROOT));
            Map<String, Object> result;
            try {
                result = peer.requestBlocking("engine.dnr.evaluate", params, 3000);
            } catch (org.cem.loader.ipc.IpcException e) {
                // An extension without declarativeNetRequest answers
                // NO_RULESETS; that says nothing about the other extensions'
                // rulesets, so the decision continues with the next one.
                Log.d(TAG, "CEM DNR no ruleset for " + extensionId
                        + " on " + url + ": " + e.getMessage());
                continue;
            }
            if (!Boolean.TRUE.equals(result.get("ok"))) {
                continue;
            }
            Object rawAction = result.get("action");
            if (!(rawAction instanceof Map)) {
                continue;
            }
            Map<?, ?> map = (Map<?, ?>) rawAction;
            String actionType = stringValue(map.get("type"));
            Object ruleId = map.get("rule_id");
            String redirect = map.get("redirect_url") instanceof String
                    ? (String) map.get("redirect_url") : null;
            if (!actionType.isEmpty()) {
                return new Decision(new Action(actionType,
                        ruleId instanceof Number ? ((Number) ruleId).intValue() : -1,
                        redirect), extensionId);
            }
        }
        return new Decision(null, null);
    }

    private static List<String> enabledExtensions(IpcPeer peer) {
        try {
            Map<String, Object> result = peer.requestBlocking(
                    "engine.extension.list", new LinkedHashMap<String, Object>(), 3000);
            Object rows = result.get("extensions");
            List<String> ids = new ArrayList<>();
            if (rows instanceof List) {
                for (Object raw : (List<?>) rows) {
                    if (!(raw instanceof Map)) {
                        continue;
                    }
                    Map<?, ?> row = (Map<?, ?>) raw;
                    Object id = row.get("id");
                    if (id instanceof String && Boolean.TRUE.equals(row.get("enabled"))) {
                        ids.add((String) id);
                    }
                }
            }
            return new ArrayList<>(new LinkedHashSet<>(ids));
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /** CDP resource type to the DNR resource type vocabulary. */
    private static String dnrType(String cdpType) {
        if ("Document".equals(cdpType)) {
            return "main_frame";
        }
        if ("Stylesheet".equals(cdpType)) {
            return "stylesheet";
        }
        if ("Image".equals(cdpType)) {
            return "image";
        }
        if ("Media".equals(cdpType)) {
            return "media";
        }
        if ("Font".equals(cdpType)) {
            return "font";
        }
        if ("Script".equals(cdpType)) {
            return "script";
        }
        if ("XHR".equals(cdpType) || "Fetch".equals(cdpType)
                || "EventSource".equals(cdpType) || "Preflight".equals(cdpType)) {
            return "xmlhttprequest";
        }
        if ("WebSocket".equals(cdpType)) {
            return "websocket";
        }
        if ("Ping".equals(cdpType)) {
            return "ping";
        }
        if ("CSPViolationReport".equals(cdpType)) {
            return "csp_report";
        }
        return "other";
    }

    private static String stringValue(Object value) {
        return value instanceof String ? (String) value : "";
    }

    private static Map<String, Object> singletonMap(String key, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }
}
