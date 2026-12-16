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
import java.util.concurrent.ConcurrentHashMap;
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
    private static final long EXTENSION_CACHE_MS = 3000;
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

    private static final Map<String, String> TARGET_SESSIONS = new ConcurrentHashMap<>();
    private static final Map<String, Long> REDIRECT_HOPS = new ConcurrentHashMap<>();
    private static final Map<String, Long> REDIRECT_LAST = new ConcurrentHashMap<>();
    /** Extensions whose ruleset the engine has answered for at least once. */
    private static final Set<String> RULESET_READY =
            ConcurrentHashMap.newKeySet();

    /**
     * Browser contexts that were explicitly created (incognito and anything
     * else non-default). Regular tabs also report a non-empty
     * {@code browserContextId} on Android Chrome, so the only reliable test is
     * membership in what {@code Target.getBrowserContexts} returned.
     */
    private static final Set<String> NON_DEFAULT_CONTEXTS =
            Collections.synchronizedSet(new LinkedHashSet<String>());
    private static volatile long sContextsRefreshedAt;

    private static volatile IpcPeer sPeer;
    private static volatile boolean sStarted;
    private static volatile CdpClient sClient;
    private static volatile List<String> sExtensions = Collections.emptyList();
    private static volatile long sExtensionsAt;

    private DnrFetchExecutor() {}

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
            sClient = client;
            client.call("Target.setDiscoverTargets", singletonMap("discover", true));
            refreshBrowserContexts(client);
            List<Map<String, Object>> targets = pageTargets(client);
            // A cold browser lists no page target for the first seconds; the
            // targetCreated events attach on their own, but the ready line
            // should name a settled view.
            for (int attempt = 0; attempt < 10 && targets.isEmpty(); attempt++) {
                Thread.sleep(500);
                targets = pageTargets(client);
            }
            StringBuilder types = new StringBuilder();
            for (Map<String, Object> target : targets) {
                Object type = target.get("type");
                if (types.length() > 0) {
                    types.append(',');
                }
                types.append(type);
                attachTarget(client, target);
            }
            Log.i(TAG, "CEM DNR executor ready: attached "
                    + TARGET_SESSIONS.size() + " page target(s) of "
                    + targets.size() + " scanned (" + types
                    + "); pattern=" + URL_PATTERN);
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
        if (!"Fetch.requestPaused".equals(method)) {
            Log.d(TAG, "CEM DNR cdp event: " + method
                    + (sessionId == null ? "" : " session=" + sessionId));
        }
        if ("Target.targetCreated".equals(method)) {
            Object raw = params.get("targetInfo");
            if (!(raw instanceof Map)) {
                return;
            }
            @SuppressWarnings("unchecked")
            final Map<String, Object> targetInfo = (Map<String, Object>) raw;
            WORK.execute(new Runnable() {
                @Override
                public void run() {
                    CdpClient client = sClient;
                    if (client == null || "browser".equals(targetInfo.get("type"))
                            || !"page".equals(targetInfo.get("type"))) {
                        return;
                    }
                    if (attachTarget(client, targetInfo)) {
                        Log.i(TAG, "CEM DNR attached late target: "
                                + targetInfo.get("targetId"));
                    }
                }
            });
            return;
        }
        if ("Target.targetDestroyed".equals(method)) {
            final Object targetId = params.get("targetId");
            WORK.execute(new Runnable() {
                @Override
                public void run() {
                    if (targetId != null) {
                        TARGET_SESSIONS.remove(String.valueOf(targetId));
                    }
                }
            });
            return;
        }
        if (!"Fetch.requestPaused".equals(method)) {
            return;
        }
        final Map<String, Object> paused =
                new LinkedHashMap<String, Object>(params);
        final String session = sessionId;
        REQUESTS.execute(() -> {
            if (source == sClient) handlePaused(source, session, paused);
        });
    }

    /**
     * Re-reads the set of explicitly created browser contexts. On Android the
     * default context is not listed; a regular tab's browserContextId simply
     * does not appear here.
     */
    private static void refreshBrowserContexts(CdpClient client) {
        try {
            Map<String, Object> result = client.call("Target.getBrowserContexts", null);
            Object ids = result.get("browserContextIds");
            Set<String> refreshed = new LinkedHashSet<>();
            if (ids instanceof List) {
                for (Object id : (List<?>) ids) {
                    if (id instanceof String) {
                        refreshed.add((String) id);
                    }
                }
            }
            NON_DEFAULT_CONTEXTS.clear();
            NON_DEFAULT_CONTEXTS.addAll(refreshed);
            sContextsRefreshedAt = System.currentTimeMillis();
            Log.d(TAG, "CEM DNR browser contexts: " + refreshed.size()
                    + " explicit context(s)");
        } catch (Throwable t) {
            // An older CDP surface may not answer this; pages are still
            // attached, which is the fail-open direction for regular tabs.
            Log.d(TAG, "CEM DNR cannot read browser contexts: " + t);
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

    private static boolean attachTarget(CdpClient client,
                                        Map<String, Object> targetInfo) {
        try {
            if (!"page".equals(targetInfo.get("type"))) {
                return false;
            }
            // Only a context that was actually created (incognito or another
            // non-default context) is skipped. Regular Android Chrome tabs
            // also carry a non-empty browserContextId, so "non-empty" alone
            // must never be read as "non-default".
            Object context = targetInfo.get("browserContextId");
            if (context instanceof String && !((String) context).isEmpty()) {
                String contextId = (String) context;
                if (!NON_DEFAULT_CONTEXTS.contains(contextId)
                        && System.currentTimeMillis() - sContextsRefreshedAt > 5000) {
                    refreshBrowserContexts(client);
                }
                if (NON_DEFAULT_CONTEXTS.contains(contextId)) {
                    Log.i(TAG, "CEM DNR skipping non-default-context target "
                            + targetInfo.get("targetId") + " context=" + contextId);
                    return false;
                }
            }
            Object rawId = targetInfo.get("targetId");
            if (!(rawId instanceof String)) {
                return false;
            }
            String targetId = (String) rawId;
            if (TARGET_SESSIONS.containsKey(targetId)) {
                return false;
            }
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("targetId", targetId);
            params.put("flatten", Boolean.TRUE);
            Map<String, Object> attached =
                    client.call("Target.attachToTarget", params);
            Object rawSession = attached.get("sessionId");
            if (!(rawSession instanceof String)) {
                return false;
            }
            String sessionId = (String) rawSession;
            Map<String, Object> pattern = new LinkedHashMap<>();
            pattern.put("urlPattern", URL_PATTERN);
            pattern.put("requestStage", "Request");
            Map<String, Object> enable = new LinkedHashMap<>();
            enable.put("patterns", Collections.singletonList(pattern));
            enable.put("handleAuthRequests", Boolean.FALSE);
            client.callOnSession(sessionId, "Fetch.enable", enable);
            TARGET_SESSIONS.put(targetId, sessionId);
            Log.i(TAG, "CEM DNR attached target=" + targetId
                    + " session=" + sessionId);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "CEM DNR cannot attach a page target", t);
            return false;
        }
    }

    private static void handlePaused(CdpClient client, String sessionId,
                                     Map<String, Object> params) {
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
        if (url.isEmpty()) {
            continueRequest(client, sessionId, requestId, null);
            return;
        }
        Action action = null;
        String extension = null;
        try {
            Decision decision = evaluate(url, method, type);
            action = decision.action;
            extension = decision.extension;
        } catch (Throwable t) {
            Log.w(TAG, "CEM DNR evaluate failed for " + url + ": " + t);
        }
        if (action == null) {
            continueRequest(client, sessionId, requestId, null);
            Log.i(TAG, "CEM DNR continue (no match): url=" + url);
            return;
        }
        if ("block".equals(action.type)) {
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
    private static Decision evaluate(String url, String method, String type)
            throws Exception {
        IpcPeer peer = sPeer;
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
        long now = System.currentTimeMillis();
        if (now - sExtensionsAt < EXTENSION_CACHE_MS && !sExtensions.isEmpty()) {
            return sExtensions;
        }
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
            if (!ids.isEmpty()) {
                sExtensions = new ArrayList<String>(new LinkedHashSet<String>(ids));
            }
            sExtensionsAt = now;
            return sExtensions;
        } catch (Throwable t) {
            return sExtensions;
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
