// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.cem.loader.cdp.CdpClient;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.Json;
import org.cem.loader.ipc.Wire;
import org.cem.loader.nativebridge.NativeLoader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;

/** A signed-host transport for a committed, regular document. */
final class ContentScriptHost {
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newFixedThreadPool(2);
    private static final ExecutorService SCRIPTS = new ThreadPoolExecutor(0, 4, 15,
            TimeUnit.SECONDS, new SynchronousQueue<>());
    private static final ExecutorService REQUESTS = new ThreadPoolExecutor(1, 1, 0,
            TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(16));
    private static final Map<Integer, ContentScriptHost> LIVE = new ConcurrentHashMap<>();
    private static final Object PREPARE = new Object();
    private static final ContentScriptPlan.ExchangeBudget BUDGET = new ContentScriptPlan.ExchangeBudget();
    // Private to Chrome's proof world. A BFCache restore or IPC reconnect
    // must never evaluate a fresh copy over a previously claimed document.
    private static final String CLAIMED = UUID.randomUUID().toString();
    private static volatile IpcPeer current;
    private static volatile String binding;
    private final IpcPeer peer;
    private final long generation;
    private final int tab;
    private final WeakReference<Object> tabObject;
    private volatile HostTabBridge.CommitInfo commit;
    private String sentUrl;
    private final List<World> worlds = new ArrayList<>();
    private final Map<String, Map<String, Object>> contexts = new ConcurrentHashMap<>();
    private final String proof, challenge;
    private final ContentScriptHost owner;
    private final HostFrameTree.Target target;
    private final ContentScriptPlan.Element element;
    private final Map<Integer, ContentScriptHost> children = new ConcurrentHashMap<>();
    private volatile String frameScope;
    private volatile boolean framesChanged = true;
    private volatile HostFrameQuery.Frames observed;
    private long checkFramesAt, renewFramesAt;
    private CdpClient.EventListener listener;
    private CdpClient client;
    private volatile String session;
    private String mainFrame;
    private String regularContext;
    private String mainLoader;
    private String mainContext;
    private volatile ContentScriptPlan.Lifecycle lifecycle;
    private volatile boolean invalidated;
    private volatile boolean verified;
    private volatile DocumentRequests requests;
    private String networkKey, securityOrigin;
    private int process, sequence;
    private long renewAt;
    private boolean secureRegularTarget;
    private boolean stylesEnabled;
    private final Set<String> createdSheets = ConcurrentHashMap.newKeySet();
    private volatile Set<String> addingSheets;
    private int networkSamples;
    private final HostFrameTree frameTree = new HostFrameTree();
    private final ContentScriptPlan.ExchangePacer pacer = new ContentScriptPlan.ExchangePacer();

    // Retained by the primary Page identity only. Do not retain a CDP
    // session, peer, old message batch or in-flight callback across a freeze.
    static final class DocumentState {
        final String marker = UUID.randomUUID().toString();
        final Map<String, SavedContext> saved = new ConcurrentHashMap<>();
        volatile int ready = -1;
    }

    private static final class SavedContext {
        final String ticket, context, endpoint;
        final long generation;

        SavedContext(String ticket, World world, long generation) {
            this.ticket = ticket;
            this.context = world.context;
            this.endpoint = world.endpoint;
            this.generation = generation;
        }
    }

    private static final class World {
        final String key, id, root;
        final ContentScriptPlan plan;
        final boolean tabPorts;
        String endpoint;
        boolean saved;
        String context;
        List<?> scripts;
        Object outbound = Collections.emptyList();
        boolean bound;
        final DocumentInjection.Styles styles = new DocumentInjection.Styles();
        FutureTask<String> pending;
        String requestId;
        HostTabBridge.CommitInfo requestDocument;
        World(Map<String, Object> item) throws IOException {
            plan = new ContentScriptPlan(item);
            tabPorts = plan.messaging && Boolean.TRUE.equals(item.get("tabPorts"));
            key = (String) item.get("key");
            id = (String) item.get("id");
            root = (String) item.get("root");
            if (key == null || key.isEmpty() || id == null || !id.matches("[a-p]{32}")
                    || !("chrome-extension://" + id + "/").equals(root)) throw new IOException();
            endpoint = plan.messaging ? UUID.randomUUID().toString() : null;
        }
    }

    private ContentScriptHost(IpcPeer peer, int id, Object object,
                              HostTabBridge.CommitInfo commit) {
        this.peer = peer;
        generation = peer.generation();
        tab = id;
        tabObject = new WeakReference<>(object);
        this.commit = commit;
        sentUrl = commit.url;
        element = commit.element;
        owner = null;
        target = null;
        proof = UUID.randomUUID().toString();
        challenge = UUID.randomUUID().toString();
    }

    private ContentScriptHost(ContentScriptHost owner, HostFrameTree.Target target, String proof) {
        this.owner = owner;
        this.target = target;
        this.proof = proof;
        challenge = target.challenge;
        peer = owner.peer;
        generation = owner.generation;
        tab = owner.tab;
        tabObject = owner.tabObject;
        commit = owner.commit;
        sentUrl = (String) target.row.get("url");
        element = new ContentScriptPlan.Element();
        client = owner.client;
    }

    static void attached(IpcPeer peer) {
        current = peer;
        UI.post(() -> {
            if (current != peer) return;
            for (HostTabBridge.TabView view : HostTabBridge.snapshot()) {
                if (!view.incognito) committed(view.tabObject(), HostTabBridge.commitOf(view.tabObject()));
            }
        });
    }

    static void detached() {
        current = null;
        LIVE.clear();
    }

    static void removed(int id) {
        LIVE.remove(id);
    }

    static void rendererGone(Object object, HostTabBridge.CommitInfo document) {
        document.state.saved.clear();
        ContentScriptHost host = LIVE.get(HostTabBridge.regularTabId(object));
        if (host != null && host.tabObject.get() == object && host.commit == document) {
            host.invalidated = true;
            LIVE.remove(host.tab, host);
        }
    }

    // Query on the host executor, then check RFH membership again on the UI
    // thread. A process swap or a different commit denies the entire result.
    static void completeFrames(IpcPeer peer, Map<String, Object> snapshot,
                               HostFrameQuery.Frames frames) throws Exception {
        for (Object item : list(snapshot.get("tabs"))) {
            Map<String, Object> row = dict(item);
            int count = (Integer) row.get("frameCount");
            if (count == 1) continue;
            ContentScriptHost host = LIVE.get((Integer) row.get("id"));
            if (host == null || !host.verified || host.peer != peer || !host.live()
                    || !host.commit.documentId.equals(row.get("documentId"))) throw new IOException();
            HostTabBridge.CommitInfo current = host.commit;
            int primary = (Integer) row.get("processId");
            synchronized (host.frameTree) {
                if (frames.key == null) {
                    Map<String, Object> tree = dict(host.call("Page.getFrameTree", map()).get("frameTree"));
                    row.put("children", host.frameTree.children(tree, host.mainFrame, host.mainLoader,
                            count, primary));
                } else {
                    HostFrameSessions sessions = new HostFrameSessions(host.client, host.session,
                            host.mainFrame, host.regularContext, host.contexts);
                    row.put("children", host.frameTree.children(
                            sessions.read(frames, host.mainLoader, primary)));
                }
            }
            FutureTask<Boolean> check = new FutureTask<>(() -> host.live()
                    && HostTabBridge.currentFrames(host.tabObject.get(), current, frames));
            UI.post(check);
            if (!check.get(500, TimeUnit.MILLISECONDS)) throw new IOException();
            if (host.commit != current || !host.live() || !host.verified
                    || Json.write(snapshot).getBytes(StandardCharsets.UTF_8).length
                            > Wire.MAX_PAYLOAD - 1024) throw new IOException();
            Log.d("CEM", "CEM verified host frame tree count=" + count);
        }
    }

    static void sameDocument(Object object, HostTabBridge.CommitInfo next) {
        ContentScriptHost host = LIVE.get(HostTabBridge.regularTabId(object));
        if (host == null || host.tabObject.get() != object) return;
        if (!host.commit.documentId.equals(next.documentId)
                || HostTabBridge.verifiedCommit(object) != next) {
            LIVE.remove(host.tab, host);
            return;
        }
        // pushState and fragment changes do not create a new execution context.
        host.commit = next;
        for (ContentScriptHost child : host.children.values()) child.commit = next;
    }

    static void committed(Object object, HostTabBridge.CommitInfo commit) {
        if (object == null || commit == null || current == null) return;
        WeakReference<Object> weak = new WeakReference<>(object);
        UI.post(() -> start(weak, commit, 0));
    }

    private static void start(WeakReference<Object> weak, HostTabBridge.CommitInfo commit, int retry) {
        Object object = weak.get();
        IpcPeer peer = current;
        if (peer == null || !peer.isActive() || object == null
                || HostTabBridge.commitOf(object) != commit) return;
        try {
            int id = HostTabBridge.regularTabId(object);
            if (id < 0) return;
            ContentScriptHost old = LIVE.get(id);
            if (old != null && old.peer == peer && old.commit == commit) return;
            if (old != null) LIVE.remove(id, old);
            if (!(commit.url.startsWith("https://") || commit.url.startsWith("http://"))
                    || HostTabBridge.verifiedCommit(object) != commit) return;
            Map<String, Object> facts = HostTabQuery.readContentTarget(id);
            List<?> rows = (List<?>) facts.get("tabs");
            if (rows.size() != 1) return;
            Map<String, Object> row = dict(rows.get(0));
            if (!Boolean.TRUE.equals(row.get("active"))
                    || !commit.documentId.equals(row.get("documentId"))) return;
            ContentScriptHost host = new ContentScriptHost(peer, id, object, commit);
            LIVE.put(id, host);
            IO.execute(() -> host.prepare(row, null));
        } catch (Exception e) {
            if (retry < 5) UI.postDelayed(() -> start(weak, commit, retry + 1), 300);
        }
    }

    private boolean live() {
        if (owner != null) {
            return !invalidated && owner.verified && owner.live()
                    && owner.children.get(target.row.get("id")) == this;
        }
        return !invalidated && current == peer && peer.isActive() && peer.generation() == generation
                && LIVE.get(tab) == this && tabObject.get() != null
                && HostTabBridge.commitOf(tabObject.get()) == commit;
    }

    private void prepare(Map<String, Object> row, Map<String, Object> result) {
        String step = "authorize";
        try {
            if (!live()) {
                close();
                return;
            }
            if (owner == null) {
                // Only a live primary can retire previous leases for the tab.
                synchronized (PREPARE) {
                    Map<String, Object> request = map("op", "prepare", "tab", row, "scriptProtocol", 2,
                            "tabPorts", true, "userWorlds", true, "networkDocument", true,
                            "frameScripts", true, "programmatic", true);
                    if (commit.restored) {
                        Map<String, Object> tickets = new LinkedHashMap<>();
                        for (Map.Entry<String, SavedContext> saved : commit.state.saved.entrySet()) {
                            if (saved.getValue().generation == generation) {
                                tickets.put(saved.getKey(), saved.getValue().ticket);
                            }
                        }
                        request.put("resume", tickets);
                    }
                    result = exchange(request);
                }
                frameScope = (String) result.get("frameScope");
            }
            Set<String> seen = new HashSet<>();
            for (Object item : list(result.get("plans"))) {
                World world = new World(dict(item));
                if (world.plan.restored != (target == null && commit.restored)) throw new IOException();
                if (!seen.add(world.id + "/" + dict(item).get("world")) || seen.size() > 32) {
                    throw new IOException("ambiguous script world");
                }
                worlds.add(world);
            }
            if (result.get("networkKey") instanceof String && commit.url.startsWith("https://")) {
                networkKey = (String) result.get("networkKey");
                process = ((Number) row.get("processId")).intValue();
            }
            if (worlds.isEmpty() && networkKey == null && frameScope == null) {
                LIVE.remove(tab, this);
                return;
            }
            Log.i("CEM", "CEM content plans=" + worlds.size());
            if (owner == null) {
                step = "host connection";
                // The first commit can precede startup of the Android debugging
                // socket. Retry only the transport, never a failed identity check.
                for (int attempt = 0; ; attempt++) {
                    if (!live()) throw new IOException();
                    try {
                        client = CdpClient.connect();
                        break;
                    } catch (IOException unavailable) {
                        if (attempt >= 10) throw unavailable;
                        Thread.sleep(200);
                    }
                }
                step = "frame proof";
                CountDownLatch marked = new CountDownLatch(1);
                UI.post(() -> {
                    if (live() && HostTabBridge.markContentFrame(tabObject.get(), commit,
                            proof, challenge)) marked.countDown();
                });
                if (!marked.await(2500, TimeUnit.MILLISECONDS) || !live()) throw new IOException();
            }
            step = "target identity";
            securityOrigin = (String) result.get("securityOrigin");
            String verifiedContext = identify(securityOrigin);
            lifecycle = new ContentScriptPlan.Lifecycle(mainFrame, mainLoader);
            call("Page.enable", map());
            call("Page.setLifecycleEventsEnabled", map("enabled", true));
            step = "isolated context";
            Boolean policySupported = null;
            for (World world : new ArrayList<>(worlds)) {
                if (world.plan.main) {
                    world.context = mainContext;
                    continue;
                }
                try {
                    if (world.plan.restored) {
                        SavedContext saved = commit.state.saved.remove(world.id);
                        if (saved == null || saved.generation != generation ||
                                regularContext == null || contexts.values().stream().noneMatch(c ->
                                isolated(c) && saved.context.equals(c.get("uniqueId")))) {
                            throw new IOException("isolated context not retained");
                        }
                        world.context = saved.context;
                        world.endpoint = saved.endpoint;
                        continue;
                    }
                    String name = "Chromorph-" + UUID.randomUUID();
                    Map<String, Object> params = map("frameId", mainFrame,
                            "worldName", name, "grantUniveralAccess", false);
                    if (world.plan.user) {
                        if (policySupported == null) policySupported = supportsUserPolicy();
                        if (!policySupported) throw new IOException("missing isolated CSP");
                        params.put("contentSecurityPolicy", world.plan.csp);
                    }
                    Object id = call("Page.createIsolatedWorld", params).get("executionContextId");
                    Map<String, Object> context = contexts.get(String.valueOf(id));
                    if (!isolated(context) || !name.equals(context.get("name"))) throw new IOException();
                    world.context = (String) context.get("uniqueId");
                    if (world.context == null || world.context.isEmpty() ||
                            world.context.equals(mainContext)) throw new IOException();
                } catch (IOException e) {
                    discard(world, "isolated context", e);
                }
            }
            if (worlds.isEmpty() && networkKey == null && frameScope == null) { close(); return; }
            // A cross-document navigation can race createIsolatedWorld while
            // preserving the target and frame IDs. Demand the same unique
            // context again before delivering any capabilities or source.
            step = "document recheck";
            if (target != null &&
                    !target.present(dict(call("Page.getFrameTree", map()).get("frameTree")))) {
                throw new IOException();
            }
            String key = Json.write(proof);
            String claimed = Json.write(CLAIMED);
            String marker = Json.write(target == null ? commit.state.marker : challenge);
            String ownership = target == null && commit.restored
                    ? "if(globalThis[" + claimed + "]!==" + marker + ")return null;"
                    : "if(globalThis[" + claimed + "])return null;Object.defineProperty(globalThis,"
                            + claimed + ",{value:" + marker + "});";
            List<?> checked = list(evaluate(verifiedContext,
                    "(()=>{const v=globalThis[" + key + "];delete globalThis[" + key
                            + "];if(v!==" + Json.write(challenge) + ")return null;" + ownership
                            + "return [v,document.documentElement!==null]})()", true));
            if (checked.size() != 2 || !challenge.equals(checked.get(0))
                    || !(checked.get(1) instanceof Boolean)) throw new IOException();
            // The native event may predate attachment. Only a positive read
            // in the proven, non-page context can supply a missed milestone.
            if (Boolean.TRUE.equals(checked.get(1))) element.observe();
            if (!element.present()) Log.d("CEM", "CEM verified document awaiting root");
            verified = true;
            Log.d("CEM", "CEM fetch policy offered=" + (networkKey != null)
                    + " secure=" + secureRegularTarget);
            if (networkKey != null && secureRegularTarget) {
                try {
                    call("Network.enable", map());
                    requests = new DocumentRequests(mainFrame, mainLoader, securityOrigin);
                    call("Fetch.enable", map("patterns", Collections.singletonList(
                            map("urlPattern", "https://*", "resourceType", "Fetch",
                                    "requestStage", "Request")), "handleAuthRequests", false));
                } catch (IOException unavailable) {
                    requests = null;
                    Log.w("CEM", "CEM document network observation unavailable");
                }
            }
            // Do not make a start file wait for end-only or idle-only bundles.
            List<World> pending = new ArrayList<>(worlds);
            pending.sort((a, b) -> Integer.compare(a.plan.done() ? 3 : a.plan.phase(),
                    b.plan.done() ? 3 : b.plan.phase()));
            for (World world : pending) {
                try {
                    if (world.plan.restored) {
                        checkDocument(commit);
                        if (!Boolean.TRUE.equals(evaluate(world.context,
                                "typeof globalThis[" + Json.write(world.endpoint)
                                + "]==='function' && chrome.runtime.id===" + Json.write(world.id), true))) {
                            throw new IOException("inactive isolated binding");
                        }
                        world.bound = true;
                    } else if (!world.plan.done()) loadScripts(world);
                    if ((owner == null || owner.observed != null)
                            && lifecycle.ready(element) >= ContentScriptPlan.START) {
                        execute(world, ContentScriptPlan.START);
                    }
                } catch (Exception e) {
                    discard(world, "script load or start", e);
                }
            }
            if (frameScope != null && regularContext == null) frameScope = null;
            tick();
        } catch (Exception e) {
            fail(step, e);
        }
    }

    private Map<String, Object> frameCommand(String action) {
        return map("op", "frames", "action", action, "tabId", tab,
                "documentId", commit.documentId, "scope", frameScope);
    }

    private void checkFrames() {
        if (frameScope == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        try {
            if (observed != null && now >= renewFramesAt) {
                if (!Boolean.TRUE.equals(exchange(frameCommand("renew")).get("ok"))) {
                    children.clear();
                    frameScope = null;
                    return;
                }
                renewFramesAt = now + 5000;
            }
            // Topology notifications can race discovery, or be confined
            // to a nested target. Compare actual RFHs on the UI thread.
            if (!framesChanged && now < checkFramesAt) return;
            boolean refresh = framesChanged;
            framesChanged = false;
            checkFramesAt = now + 1200;
            HostTabBridge.CommitInfo top = commit;
            HostFrameQuery.Frames frames = new HostFrameQuery.Frames(true);
            FutureTask<Integer> collect = new FutureTask<>(() -> {
                if (!live() || top != commit) return null;
                if (!refresh && observed != null &&
                        HostTabBridge.currentFrames(tabObject.get(), top, observed)) return 0;
                return HostTabBridge.primaryFrameProcess(tabObject.get(), top, frames);
            });
            UI.post(collect);
            Integer primary = collect.get(500, TimeUnit.MILLISECONDS);
            if (primary == null) throw new IOException();
            if (primary == 0) return;
            List<HostFrameTree.Target> found = Collections.emptyList();
            if (frames.size() > 1) {
                synchronized (frameTree) {
                    HostFrameSessions read = new HostFrameSessions(client, session, mainFrame,
                            regularContext, contexts);
                    found = frameTree.targets(read.read(frames, mainLoader, primary));
                }
            }
            FutureTask<Boolean> recheck = new FutureTask<>(() -> live() && top == commit
                    && HostTabBridge.currentFrames(tabObject.get(), top, frames));
            UI.post(recheck);
            if (!recheck.get(500, TimeUnit.MILLISECONDS) || top != commit) throw new IOException();
            Map<Integer, HostFrameTree.Target> byId = new LinkedHashMap<>();
            List<Object> rows = new ArrayList<>();
            for (HostFrameTree.Target candidate : found) {
                byId.put((Integer) candidate.row.get("id"), candidate);
                rows.add(candidate.row);
            }
            Map<String, Object> update = frameCommand("replace");
            update.put("children", rows);
            Map<String, Object> result = exchange(update);
            if (!Boolean.TRUE.equals(result.get("ok")) || !(result.get("additions") instanceof List)
                    || top != commit || !live()) throw new IOException();
            children.entrySet().removeIf(entry -> {
                HostFrameTree.Target target = byId.get(entry.getKey());
                return target == null || !entry.getValue().target.row.equals(target.row);
            });
            observed = frames;
            renewFramesAt = now + 5000;
            for (Object raw : list(result.get("additions"))) {
                Map<String, Object> addition = dict(raw);
                int id = ((Number) addition.get("id")).intValue();
                HostFrameTree.Target target = byId.get(id);
                if (target == null || !((String) target.row.get("document"))
                        .equalsIgnoreCase((String) addition.get("document"))
                        || !addition.get("securityOrigin").equals(target.row.get("origin"))) {
                    throw new IOException();
                }
                ContentScriptHost child = new ContentScriptHost(this, target, frames.key);
                if (children.putIfAbsent(id, child) != null) throw new IOException();
                IO.execute(() -> child.prepare(null, addition));
            }
        } catch (Exception unavailable) {
            // A swap can make a whole-tree read fail before the replacement
            // RFH exists. Suspend child exchanges until a complete proof
            // reconciles identities. Do not renew a suspended lease.
            observed = null;
            checkFramesAt = now + 300;
            if (renewFramesAt != 0 && now - renewFramesAt >= 15000) {
                children.clear();
                frameScope = null;
            }
            Log.d("CEM", "CEM frame read unavailable " + unavailable.getClass().getSimpleName());
        }
    }

    private String identifyChild(String origin) throws IOException {
        if (owner.regularContext == null || !origin.equals(target.row.get("origin"))) {
            throw new IOException();
        }
        Map<String, Object> info = dict(client.call("Target.getTargetInfo",
                map("targetId", target.owner)).get("targetInfo"));
        if (!target.owner.equals(info.get("targetId"))
                || !owner.regularContext.equals(info.get("browserContextId"))
                || !(owner.mainFrame.equals(target.owner) ? "page" : "iframe")
                        .equals(info.get("type"))) throw new IOException();
        session = (String) client.call("Target.attachToTarget",
                map("targetId", target.owner, "flatten", true)).get("sessionId");
        if (session == null) throw new IOException();
        mainFrame = target.frame;
        mainLoader = target.loader;
        call("Runtime.enable", map());
        if (!target.present(dict(call("Page.getFrameTree", map()).get("frameTree")))) {
            throw new IOException();
        }
        mainContext = defaultContext(origin);
        for (Map<String, Object> context : new ArrayList<>(contexts.values())) {
            if (!isolated(context)) continue;
            String uid = HostFrameTree.field(context, "uniqueId");
            if (challenge.equals(evaluate(uid, "globalThis[" + Json.write(proof) + "]", true))) {
                return uid;
            }
        }
        throw new IOException("missing frame proof");
    }

    private boolean supportsUserPolicy() {
        try {
            call("Page.createIsolatedWorld", map("frameId", "", "contentSecurityPolicy", false));
            return false;
        } catch (IOException e) {
            return ContentScriptPlan.recognizesPolicy(e.getMessage());
        }
    }

    private Map<String, Object> networkCommand(String action) {
        return map("op", "network", "action", action, "tabId", tab,
                "documentId", commit.documentId, "key", networkKey);
    }

    private void resume(String id) {
        try {
            client.resumeRequest(session, id);
        } catch (IOException disconnected) {
            // Detaching releases all outstanding pauses in this session.
            invalidated = true;
            client.close();
        }
    }

    private void paused(Map<String, Object> event) {
        Object id = event.get("requestId");
        if (!(id instanceof String) || ((String) id).isEmpty()) return;
        DocumentRequests active = requests;
        DocumentRequests.Match match = active == null ? null : active.pause(event);
        if (match == null) {
            resume((String) id);
            return;
        }
        boolean trace = networkSamples++ < 4;
        HostTabBridge.CommitInfo document = commit;
        // Time only bounds the wait for evidence. It never identifies a
        // request, a document, or its source. Do not block the CDP reader.
        long deadline = android.os.SystemClock.elapsedRealtime() + 300;
        Runnable decide = () -> {
            boolean cancel = false;
            try {
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                String url = remaining > 0 ? match.await(remaining) : null;
                if (url != null && active == requests && live() && verified && document == commit) {
                    int serial = ++sequence;
                    Map<String, Object> message = networkCommand("evaluate");
                    message.putAll(map("sequence", serial, "type", match.resourceType(), "method", "GET",
                            "origin", securityOrigin, "processId", process, "url", url));
                    Map<String, Object> answer = peer.requestBlocking(
                            "engine.content.exchange", message, 1500);
                    cancel = Boolean.TRUE.equals(answer.get("ok")) &&
                            Boolean.TRUE.equals(answer.get("cancel")) &&
                            document.documentId.equalsIgnoreCase((String) answer.get("documentId")) &&
                            answer.get("sequence") instanceof Number &&
                            ((Number) answer.get("sequence")).longValue() == serial;
                    if (trace) Log.d("CEM", "CEM fetch policy evaluated cancel=" + cancel);
                } else if (trace) {
                    Log.d("CEM", "CEM fetch policy no current proof");
                }
            } catch (Exception unavailable) {
                if (trace) {
                    String failure = String.valueOf(unavailable.getMessage());
                    Log.d("CEM", "CEM fetch policy unavailable: " +
                            (failure.contains("ambiguous renderer identity") ? "renderer collision"
                            : failure.contains("hidden request") ? "hidden"
                            : failure.contains("unverified network request") ? "request"
                            : unavailable.getClass().getSimpleName()));
                }
            }
            try {
                if (cancel && match.valid() && active == requests && verified && live() && document == commit) {
                    call("Fetch.failRequest", map("requestId", id, "errorReason", "BlockedByClient"));
                    return;
                }
            } catch (IOException unavailable) {
                // Resume below if Chrome still has this request.
            }
            resume((String) id);
        };
        try {
            REQUESTS.execute(decide);
        } catch (RejectedExecutionException busy) {
            resume((String) id);
        }
    }

    private void loadScripts(World world) throws Exception {
        Map<String, Object> packet;
        int attempts = 0;
        do {
            if (++attempts > 40 || !live()) throw new IOException();
            packet = exchange(map("op", "exchange", "key", world.key));
            if (Boolean.TRUE.equals(packet.get("pending"))) Thread.sleep(60);
        } while (Boolean.TRUE.equals(packet.get("pending")));
        world.scripts = ContentScriptBundle.read(packet, offset ->
                exchange(map("op", "exchange", "key", world.key, "scriptOffset", offset)));
        world.plan.checkSize(world.scripts.size());
    }

    private void execute(World world, int stage) throws Exception {
        if (world.plan.phase() != stage) return;
        HostTabBridge.CommitInfo document = commit;
        int first = world.plan.position();
        Map<String, Object> response = exchange(map("op", "claim", "key", world.key,
                "stage", stage, "documentId", target == null ? document.documentId : target.row.get("document"),
                "url", target == null ? document.url : target.row.get("url")));
        world.plan.claim(stage, response.get("stage"));
        if (!verified || document != commit || world.context == null) throw new IOException();
        if (first == 0 && !world.plan.main && world.plan.messaging) {
            bind(world);
        }
        for (int i = first; i < world.plan.position(); i++) {
            if (document != commit || !verified) throw new IOException();
            evaluate(world.context, (String) world.scripts.get(i), false);
        }
        if (world.plan.done()) world.scripts = null;
        Log.i("CEM", "CEM " + (world.plan.main ? "main" : world.plan.user ? "user" : "isolated")
                + " content scripts executed=" + (world.plan.position() - first)
                + " phase=" + stage);
    }

    // Android may inline the Java world-ID argument. Its native isolated
    // context is used only for the random, short-lived document challenge.
    // An origin/URL or a CDP target ID by itself never authorizes execution.
    private String identify(String origin) throws Exception {
        if (origin == null || origin.isEmpty() || "null".equals(origin)) throw new IOException();
        listener = (method, params, sid) -> {
            if (session != null && "Target.detachedFromTarget".equals(method)
                    && session.equals(params.get("sessionId"))) invalidated = true;
            if (sid == null || !sid.equals(session)) return;
            if ("CSS.styleSheetAdded".equals(method)) {
                Set<String> pending = addingSheets;
                Map<String, Object> header = dict(params.get("header"));
                if (pending != null && mainFrame.equals(header.get("frameId"))
                        && "inspector".equals(header.get("origin"))
                        && Boolean.FALSE.equals(header.get("isInline"))
                        && header.get("styleSheetId") instanceof String) {
                    pending.add((String) header.get("styleSheetId"));
                }
            } else if ("CSS.styleSheetRemoved".equals(method)
                    && params.get("styleSheetId") instanceof String) {
                createdSheets.remove(params.get("styleSheetId"));
            }
            if ("Page.frameAttached".equals(method) || "Page.frameDetached".equals(method)
                    || "Page.frameNavigated".equals(method) || "Page.frameStoppedLoading".equals(method)) {
                (owner == null ? this : owner).framesChanged = true;
            }
            if ("Inspector.detached".equals(method) || (owner != null
                    && "Page.navigatedWithinDocument".equals(method)
                    && target.frame.equals(params.get("frameId")))) invalidated = true;
            DocumentRequests active = requests;
            if ("Fetch.requestPaused".equals(method)) {
                paused(params);
            } else if (active != null && "Network.requestWillBeSent".equals(method)) {
                active.observe(params, commit.url);
            } else if (active != null && ("Network.loadingFinished".equals(method) ||
                    "Network.loadingFailed".equals(method))) {
                active.finished(params);
            } else if ("Page.lifecycleEvent".equals(method)) {
                ContentScriptPlan.Lifecycle document = lifecycle;
                if (document != null) document.observe(params);
            } else if ("Runtime.executionContextCreated".equals(method)) {
                Map<String, Object> context = dict(params.get("context"));
                contexts.put(String.valueOf(context.get("id")), context);
            } else if ("Runtime.executionContextDestroyed".equals(method)) {
                String id = String.valueOf(params.get("executionContextId"));
                Map<String, Object> old = contexts.get(id);
                Object uid = params.get("executionContextUniqueId");
                if (old != null && (uid == null || uid.equals(old.get("uniqueId")))
                        && contexts.remove(id, old) && old.get("uniqueId") != null
                        && old.get("uniqueId").equals(mainContext)) invalidated = true;
            } else if ("Runtime.executionContextsCleared".equals(method)) {
                if (mainContext != null) invalidated = true;
                verified = false;
                contexts.clear();
            } else if ("Page.frameDetached".equals(method) && mainFrame != null
                    && mainFrame.equals(params.get("frameId"))) {
                invalidated = true;
            } else if ("Page.frameNavigated".equals(method) && mainLoader != null) {
                Map<String, Object> frame = dict(params.get("frame"));
                if (mainFrame.equals(frame.get("id")) && !mainLoader.equals(frame.get("loaderId"))) {
                    invalidated = true;
                }
            }
        };
        client.addListener(listener);
        if (owner != null) return identifyChild(origin);
        Map<String, Object> browserContexts = client.call("Target.getBrowserContexts", map());
        Set<?> excluded = new HashSet<>(list(browserContexts.get("browserContextIds")));
        Object regular = browserContexts.get("defaultBrowserContextId");
        for (Object target : list(client.call("Target.getTargets", map()).get("targetInfos"))) {
            Map<String, Object> info = dict(target);
            if (!"page".equals(info.get("type")) || !commit.url.equals(info.get("url"))
                    || excluded.contains(info.get("browserContextId"))) continue;
            session = (String) client.call("Target.attachToTarget",
                    map("targetId", info.get("targetId"), "flatten", true)).get("sessionId");
            if (session == null) throw new IOException();
            contexts.clear();
            Map<String, Object> frame = dict(dict(call("Page.getFrameTree", map())
                    .get("frameTree")).get("frame"));
            mainFrame = (String) frame.get("id");
            mainLoader = (String) frame.get("loaderId");
            call("Runtime.enable", map());
            if (mainFrame == null || mainLoader == null || mainLoader.isEmpty()) throw new IOException();
            for (Map<String, Object> context : new ArrayList<>(contexts.values())) {
                if (!isolated(context)) continue;
                String uid = (String) context.get("uniqueId");
                if (uid == null || uid.isEmpty()) continue;
                String key = Json.write(proof);
                Object value = evaluate(uid, "globalThis[" + key + "]", true);
                if (challenge.equals(value)) {
                    if (!origin.equals(frame.get("securityOrigin")) || frame.containsKey("unreachableUrl")
                            || frame.containsKey("parentId")) throw new IOException();
                    mainContext = defaultContext(origin);
                    if (regular instanceof String && !((String) regular).isEmpty()
                            && regular.equals(info.get("browserContextId"))) regularContext = (String) regular;
                    secureRegularTarget = regularContext != null && origin.startsWith("https://")
                            && "Secure".equals(frame.get("secureContextType"));
                    Log.i("CEM", "CEM isolated document proof matched");
                    return uid;
                }
            }
            client.call("Target.detachFromTarget", map("sessionId", session));
            session = null;
        }
        throw new IOException("no verified context");
    }

    private String defaultContext(String origin) throws IOException {
        String found = null;
        for (Map<String, Object> context : contexts.values()) {
            Map<String, Object> aux = dict(context.get("auxData"));
            if (!mainFrame.equals(aux.get("frameId")) || !Boolean.TRUE.equals(aux.get("isDefault"))) {
                continue;
            }
            if (found != null || !"default".equals(aux.get("type"))
                    || !origin.equals(context.get("origin"))) throw new IOException();
            found = (String) context.get("uniqueId");
            if (found == null || found.isEmpty()) throw new IOException();
        }
        if (found == null) throw new IOException();
        return found;
    }

    private boolean isolated(Map<String, Object> context) {
        if (context == null || mainFrame == null) return false;
        Map<String, Object> aux = dict(context.get("auxData"));
        return mainFrame.equals(aux.get("frameId")) && Boolean.FALSE.equals(aux.get("isDefault"))
                && "isolated".equals(aux.get("type"));
    }

    private void bind(World world) throws IOException {
        if (world.bound) return;
        if (!world.plan.messaging || world.plan.main || world.context == null
                || world.context.equals(mainContext)) throw new IOException();
        String args = Json.write(world.id) + "," + Json.write(world.root)
                + "," + Json.write(world.endpoint) + "," + world.tabPorts + "," + world.plan.user
                + "," + (target != null);
        if (!Boolean.TRUE.equals(evaluate(world.context, bindings() + "(" + args + ")", true))) {
            throw new IOException();
        }
        world.bound = true;
    }

    private String documentId(HostTabBridge.CommitInfo document) {
        return target == null ? document.documentId : (String) target.row.get("document");
    }

    private void checkDocument(HostTabBridge.CommitInfo document) throws IOException {
        if (!verified || !live() || document != commit ||
                (owner == null ? regularContext : owner.regularContext) == null) throw new IOException();
        Map<String, Object> tree = dict(call("Page.getFrameTree", map()).get("frameTree"));
        Map<String, Object> frame = dict(tree.get("frame"));
        if (target == null ? (!mainFrame.equals(frame.get("id")) ||
                !mainLoader.equals(frame.get("loaderId")) || frame.containsKey("parentId")
                || frame.containsKey("unreachableUrl") || !securityOrigin.equals(frame.get("securityOrigin")))
                : !target.present(tree)) throw new IOException("different frame");
        if (!mainContext.equals(defaultContext(securityOrigin)) ||
                !verified || !live() || document != commit) throw new IOException();
    }

    private DocumentInjection.StyleHost styleHost(HostTabBridge.CommitInfo document) {
        return new DocumentInjection.StyleHost() {
            @Override public String create() throws IOException {
                checkDocument(document);
                if (!stylesEnabled) {
                    call("DOM.enable", map());
                    call("CSS.enable", map());
                    // An older agent could silently ignore force and hand us
                    // another client's default sheet. Probe the typed field
                    // with an invalid frame, so the probe cannot create one.
                    try {
                        call("CSS.createStyleSheet", map("frameId", "", "force", "invalid"));
                        throw new IOException("missing force support");
                    } catch (IOException e) {
                        String error = e.getMessage();
                        if (error == null || !error.contains("\"code\":-32602") ||
                                !error.contains("params.force - BINDINGS: bool value expected")) throw e;
                    }
                    stylesEnabled = true;
                }
                checkDocument(document);
                // InspectorStyleSheetText caches the last edited text by
                // document, including on fresh sheets. Require a matching
                // creation event from this frame in this exact session.
                Set<String> added = ConcurrentHashMap.newKeySet();
                addingSheets = added;
                try {
                    Object id = call("CSS.createStyleSheet", map("frameId", mainFrame, "force", true))
                            .get("styleSheetId");
                    checkDocument(document);
                    if (!(id instanceof String) || !added.contains(id)
                            || !createdSheets.add((String) id)) throw new IOException("unverified stylesheet");
                    return (String) id;
                } finally {
                    addingSheets = null;
                }
            }

            @Override public void replace(String sheet, String text) throws IOException {
                checkDocument(document);
                if (!createdSheets.contains(sheet)) throw new IOException();
                call("CSS.setStyleSheetText", map("styleSheetId", sheet, "text", text));
                checkDocument(document);
                if (!text.equals(call("CSS.getStyleSheetText", map("styleSheetId", sheet)).get("text"))) {
                    throw new IOException("unconfirmed stylesheet");
                }
            }
        };
    }

    private String runScript(World world, DocumentInjection task, HostTabBridge.CommitInfo document)
            throws IOException {
        String uid = "main".equals(task.kind) ? mainContext : world.context;
        Object value = null;
        for (int i = 0; i < task.code.size(); ++i) {
            checkDocument(document);
            boolean last = i + 1 == task.code.size();
            Map<String, Object> response = client.callOnSession(session, "Runtime.evaluate",
                    map("uniqueContextId", uid, "expression", task.code.get(i), "silent", true,
                            "allowUnsafeEvalBlockedByCSP", false, "returnByValue", last,
                            "awaitPromise", last), 6000);
            Map<String, Object> result = dict(response.get("result"));
            if (response.containsKey("exceptionDetails") || !result.containsKey("type")
                    || result.containsKey("unserializableValue")) throw new IOException();
            value = result.get("value");
        }
        checkDocument(document);
        String json = Json.write(value);
        if (json.getBytes(StandardCharsets.UTF_8).length > 48 * 1024) throw new IOException();
        return json;
    }

    private void inject(World world, Map<?, ?> packet, HostTabBridge.CommitInfo document)
            throws IOException {
        if (!world.plan.programmatic || world.pending != null) throw new IOException();
        DocumentInjection task = new DocumentInjection(packet, documentId(document));
        checkDocument(document);
        world.pending = new FutureTask<>(() -> {
            if (task.keys.isEmpty()) return runScript(world, task, document);
            world.styles.apply(task, styleHost(document));
            return "null";
        });
        world.requestId = task.id;
        world.requestDocument = document;
        if ("isolated".equals(task.kind)) bind(world);
        if (!task.keys.isEmpty()) {
            world.pending.run();
        } else {
            // An awaited promise can depend on runtime.sendMessage. Keep
            // the exchange loop pumping while the renderer waits for it.
            try {
                SCRIPTS.execute(world.pending);
            } catch (RejectedExecutionException busy) {
                world.pending.cancel(false);
            }
        }
    }

    private void finishInjection(World world) throws Exception {
        if (world.pending == null || !world.pending.isDone()) return;
        Map<String, Object> response = map("op", "injectionResult", "key", world.key,
                "documentId", documentId(world.requestDocument), "id", world.requestId);
        try {
            String json = world.pending.get();
            checkDocument(world.requestDocument);
            response.put("resultJson", json);
            response.put("success", true);
        } catch (Exception failure) {
            response.put("success", false);
        }
        world.pending = null;
        world.requestDocument = null;
        world.requestId = null;
        if (!Boolean.TRUE.equals(exchange(response).get("ok"))) throw new IOException();
        pacer.observe(true, false, false);
    }

    private void tick() {
        if ((worlds.isEmpty() && requests == null && frameScope == null) || !verified || !live()) {
            close();
            return;
        }
        if (requests != null && android.os.SystemClock.elapsedRealtime() >= renewAt) {
            try {
                if (!Boolean.TRUE.equals(exchange(networkCommand("renew")).get("ok"))) {
                    throw new IOException();
                }
                renewAt = android.os.SystemClock.elapsedRealtime() + 5000;
            } catch (Exception expired) {
                requests = null;
                try { call("Fetch.disable", map()); } catch (IOException ignored) {}
            }
        }
        if (owner != null && owner.observed == null) {
            UI.postDelayed(() -> IO.execute(this::tick), 100);
            return;
        }
        if (frameScope != null) checkFrames();
        int ready = lifecycle.ready(element);
        if (target == null) {
            if (commit.restored) ready = Math.max(ready, commit.state.ready);
            commit.state.ready = ready;
        }
        for (int stage = ContentScriptPlan.START; stage <= ready; ++stage) {
            for (World world : new ArrayList<>(worlds)) {
                try {
                    execute(world, stage);
                    if (!world.plan.messaging && world.plan.done()) {
                        worlds.remove(world);
                        release(world);
                    }
                } catch (Exception e) {
                    discard(world, "script phase", e);
                }
            }
        }
        HostTabBridge.CommitInfo currentDocument = commit;
        for (World world : new ArrayList<>(worlds)) {
            try {
                finishInjection(world);
                Map<String, Object> request = map("op", "exchange",
                        "key", world.key, "events", world.outbound);
                if (!world.saved && world.bound && world.plan.done() && world.tabPorts
                        && !world.plan.user && target == null && regularContext != null) {
                    request.put("saveContext", true);
                }
                if (world.plan.programmatic && (owner == null ? regularContext : owner.regularContext) != null) {
                    request.put("ready", ready);
                    request.put("documentId", documentId(currentDocument));
                }
                if (target == null && !sentUrl.equals(currentDocument.url)) {
                    request.put("url", currentDocument.url);
                    request.put("documentId", currentDocument.documentId);
                }
                Map<String, Object> packet = exchange(request);
                if (packet.containsKey("ticket")) {
                    String ticket = (String) packet.get("ticket");
                    if (!request.containsKey("saveContext") || !ticket.matches("[A-F0-9]{32}")
                            || currentDocument.state != commit.state || !live()) throw new IOException();
                    currentDocument.state.saved.put(world.id, new SavedContext(ticket, world, generation));
                    world.saved = true;
                }
                if (packet.containsKey("injection")) {
                    inject(world, dict(packet.get("injection")), currentDocument);
                    pacer.observe(false, true, true);
                }
                List<?> events = list(packet.get("events"));
                if (!world.plan.messaging || !world.bound) {
                    if (!events.isEmpty()) throw new IOException();
                    continue;
                }
                String expression = "globalThis[" + Json.write(world.endpoint) + "]("
                        + Json.write(events) + ")";
                Object value = evaluate(world.context, expression, true);
                if (!(value instanceof List)) throw new IOException("content context unloaded");
                pacer.observe(!list(world.outbound).isEmpty(), !events.isEmpty(), !list(value).isEmpty());
                world.outbound = value;
                if (!events.isEmpty() || !list(value).isEmpty()) {
                    Log.d("CEM", "CEM content exchange fromWorker=" + events.size()
                            + " fromFrame=" + list(value).size());
                }
            } catch (Exception e) {
                discard(world, "exchange", e);
            }
        }
        if (target == null) sentUrl = currentDocument.url;
        if (worlds.isEmpty() && requests == null && frameScope == null) {
            close();
        } else if (ready < ContentScriptPlan.START) {
            // A native wake and a lease renewal can race. Only one schedules
            // the next serial tick. A timeout never advances the lifecycle.
            Runnable wake = () -> IO.execute(this::tick);
            if (element.arm(wake)) {
                UI.postDelayed(() -> {
                    if (element.remove(wake)) wake.run();
                }, 300);
            } else {
                wake.run();
            }
        } else {
            int delay = pacer.nextDelayMillis();
            if (delay == 0) IO.execute(this::tick);
            else UI.postDelayed(() -> IO.execute(this::tick), delay);
        }
    }

    private Object evaluate(String uid, String expression, boolean result) throws IOException {
        if (!live()) throw new IOException();
        Map<String, Object> response = call("Runtime.evaluate", map("uniqueContextId", uid,
                "expression", expression, "returnByValue", result, "silent", true,
                "allowUnsafeEvalBlockedByCSP", false));
        if (response.containsKey("exceptionDetails")) {
            throw new IOException("script exception");
        }
        return dict(response.get("result")).get("value");
    }

    private Map<String, Object> call(String method, Map<String, Object> params) throws IOException {
        return client.callOnSession(session, method, params);
    }

    private Map<String, Object> exchange(Map<String, Object> params) throws Exception {
        for (int attempt = 0; ; ++attempt) {
            long wait;
            while ((wait = BUDGET.acquire(android.os.SystemClock.elapsedRealtime())) > 0) {
                Thread.sleep(wait);
            }
            if (!live()) throw new IOException();
            try {
                return peer.requestBlocking("engine.content.exchange", params, 5000);
            } catch (IpcException error) {
                // Only this rejection is guaranteed to precede handler dispatch.
                // Never replay an ambiguous claim or a delivered message batch.
                if (error.code != IpcException.Code.RATE_LIMITED || attempt != 0) throw error;
                Log.d("CEM", "CEM content exchange deferred by peer");
                Thread.sleep(1000);
            }
        }
    }

    private void fail(String step, Exception e) {
        if (live()) Log.w("CEM", "CEM content unavailable at " + step + ": "
                + e.getClass().getSimpleName());
        close();
    }

    private void close() {
        verified = false;
        requests = null;
        LIVE.remove(tab, this);
        if (client != null && listener != null) client.removeListener(listener);
        if (owner == null) {
            children.clear();
            if (client != null) client.close();
            if (frameScope != null && peer.isActive()) {
                try {
                    peer.requestBlocking("engine.content.exchange", frameCommand("release"), 2000);
                } catch (Exception ignored) {
                    // The authenticated scope expires independently.
                }
            }
        } else {
            owner.children.remove(target.row.get("id"), this);
            if (invalidated) owner.framesChanged = true;
            if (session != null) {
                try {
                    client.call("Target.detachFromTarget", map("sessionId", session));
                } catch (IOException ignored) {
                    // The target or its parent may already be gone.
                }
            }
        }
        if (networkKey != null && peer.isActive()) {
            try {
                peer.requestBlocking("engine.content.exchange", networkCommand("release"), 2000);
            } catch (Exception ignored) {
                // The document lease expires independently.
            }
        }
        for (World world : worlds) release(world);
        worlds.clear();
    }

    private void discard(World world, String step, Exception e) {
        if (verified && live()) {
            try {
                world.styles.clear(styleHost(commit));
            } catch (IOException lostDocument) {
                Log.w("CEM", "CEM document sheet cleanup unavailable");
            }
        }
        if (live()) Log.w("CEM", "CEM content unavailable at " + step + ": "
                + (e instanceof IpcException ? ((IpcException) e).code.name() : e.getClass().getSimpleName()));
        worlds.remove(world);
        release(world);
    }

    private void release(World world) {
        if (world.pending != null) world.pending.cancel(true);
        if (!peer.isActive()) return;
        try {
            peer.requestBlocking("engine.content.exchange",
                    map("op", "release", "key", world.key), 2000);
        } catch (Exception ignored) {
            // The native lease expires independently of the host.
        }
    }

    private static String bindings() throws IOException {
        if (binding != null) return binding;
        try (ZipFile apk = new ZipFile(NativeLoader.moduleApkPath());
             InputStream in = apk.getInputStream(apk.getEntry("assets/engine/content-transport.js"));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] block = new byte[4096];
            for (int read; (read = in.read(block)) != -1;) out.write(block, 0, read);
            binding = new String(out.toByteArray(), StandardCharsets.UTF_8);
            return binding;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dict(Object raw) {
        return raw instanceof Map ? (Map<String, Object>) raw : Collections.emptyMap();
    }

    private static List<?> list(Object raw) {
        return raw instanceof List ? (List<?>) raw : Collections.emptyList();
    }

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        return result;
    }
}
