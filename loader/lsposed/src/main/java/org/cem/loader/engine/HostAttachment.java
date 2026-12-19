// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.engine;

import android.app.Application;
import android.util.Log;

import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.capability.CapabilityRegistry;
import org.cem.loader.capability.CapabilityRequirement;
import org.cem.loader.capability.CapabilityResolver;
import org.cem.loader.capability.CapabilityStatus;
import org.cem.loader.capability.CompatibilityReport;
import org.cem.loader.capability.HostIdentity;
import org.cem.loader.capability.HostSession;
import org.cem.loader.capability.provider.CdpProvider;
import org.cem.loader.capability.provider.DexJavaProvider;
import org.cem.loader.capability.provider.EngineIpcProvider;
import org.cem.loader.capability.provider.JniZeroProvider;
import org.cem.loader.compatibility.HostFingerprint;
import org.cem.loader.host.HostCapabilityReport;
import org.cem.loader.host.HostDexLiveProbe;
import org.cem.loader.host.HostIdentityFactory;
import org.cem.loader.host.HostInterfaceManifest;
import org.cem.loader.host.HostInterfaceResolver;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.nativebridge.HostNativeProbe;
import org.cem.loader.nativebridge.NativeLoader;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Production attachment pipeline for one official-Chrome process.
 *
 * <p>The old path loaded {@code libcem_engine.so} into the host process. That
 * is gone: the engine cannot be initialised on a host that does not compile
 * the extension system, and a shared .so in a foreign process has no Profile,
 * no threads and no BrowserContext of its own. The current path is:
 *
 * <pre>
 *   host identity (complete artifact) -> capability providers -> compatibility
 *   report -> IPC handshake with the engine host -> engine capabilities
 * </pre>
 *
 * <p>Every step runs on a private background thread: hashing the installed
 * APKs and scanning every dex are linear in host size and must never block the
 * browser UI thread. The pipeline is fail-closed — an incomplete identity
 * reports every artifact-bound capability as unsupported rather than
 * connecting to an engine with a guessed build.
 */
public final class HostAttachment {

    private static final String TAG = "CEM";

    private static final List<CapabilityRequirement> REQUIREMENTS = Arrays.asList(
            new CapabilityRequirement(CapabilityIds.HOST_BROWSER_PROCESS,
                    CapabilityStatus.AVAILABLE, true),
            new CapabilityRequirement(CapabilityIds.WEB_CONTENTS_IS_DESTROYED,
                    CapabilityStatus.AVAILABLE, true),
            new CapabilityRequirement(CapabilityIds.WEB_CONTENTS_IS_INCOGNITO,
                    CapabilityStatus.DEGRADED, false),
            new CapabilityRequirement(CapabilityIds.TAB_MODEL_LIST,
                    CapabilityStatus.DEGRADED, false),
            new CapabilityRequirement(CapabilityIds.ENGINE_HEALTH,
                    CapabilityStatus.AVAILABLE, true),
            new CapabilityRequirement(CapabilityIds.ENGINE_EXTENSION_LIST,
                    CapabilityStatus.AVAILABLE, false),
            new CapabilityRequirement(CapabilityIds.ENGINE_EVENT_BROADCAST,
                    CapabilityStatus.AVAILABLE, false),
            new CapabilityRequirement(CapabilityIds.ENGINE_RUNTIME_MESSAGE,
                    CapabilityStatus.AVAILABLE, false),
            new CapabilityRequirement(CapabilityIds.CDP_BROWSER,
                    CapabilityStatus.AVAILABLE, false),
            new CapabilityRequirement(CapabilityIds.CDP_TARGET,
                    CapabilityStatus.AVAILABLE, false));

    private static final ExecutorService EXECUTOR =
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cem-attach");
                    t.setDaemon(true);
                    return t;
                }
            });

    private static volatile CapabilityRegistry sRegistry;
    private static volatile CapabilityResolver sResolver;
    private static volatile CompatibilityReport sReport;
    private static volatile EngineBridge sBridge;
    private static volatile HostIdentity sIdentity;
    private static volatile HostInterfaceManifest sManifest;
    private static volatile Application sApp;
    private static volatile HostSession sSession;
    private static volatile IpcPeer sPeer;
    private static volatile long sLastRefreshAt;

    private HostAttachment() {}

    /** Schedules the attachment pipeline. Returns immediately. */
    public static void start(final Application app, final HostFingerprint fingerprint,
                             final ClassLoader hostLoader,
                             final HostCapabilityReport probeReport) {
        EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    runPipeline(app, fingerprint, probeReport);
                } catch (Throwable t) {
                    Log.e(TAG, "CEM attachment pipeline failed", t);
                }
            }
        });
    }

    private static void runPipeline(Application app, HostFingerprint fingerprint,
                                    HostCapabilityReport probeReport) {
        Log.i(TAG, "CEM attachment: resolving host artifact identity");
        HostInterfaceResolver interfaceResolver = new HostInterfaceResolver(app);
        HostInterfaceManifest manifest = interfaceResolver.resolve();
        Log.i(TAG, "CEM host interfaces: " + (manifest == null ? "unavailable"
                : manifest.describe()));

        HostIdentity identity = HostIdentityFactory.from(app, fingerprint, manifest);
        sIdentity = identity;
        // The provider and live invocation must use the same verified
        // manifest. A new process performs a fresh scan after an update.
        final HostInterfaceManifest verified = identity.complete() ? manifest : null;
        sManifest = verified;

        CapabilityRegistry registry = new CapabilityRegistry(null);
        CapabilityResolver resolver = new CapabilityResolver(registry);
        sApp = app;
        // Validation needs a trusted live object. The JNI probe calls the real
        // J/N mux entry on a live WebContents; the DEX probe calls the real
        // BrowserStartupController, Profile factory and TabModel. Resolution
        // alone cannot make either provider AVAILABLE.
        JniZeroProvider.LiveProbe jniProbe = new JniZeroProvider.LiveProbe() {
            @Override
            public JniZeroProvider.Result probe(String capabilityId) {
                HostNativeProbe.LiveRead read = HostNativeProbe.probeLive(
                        app, verified, capabilityId);
                return new JniZeroProvider.Result(read.available, read.value,
                        read.detail);
            }
        };
        DexJavaProvider.LiveProbe dexProbe = new DexJavaProvider.LiveProbe() {
            @Override
            public DexJavaProvider.Result probe(String capabilityId) {
                HostDexLiveProbe.Read read = HostDexLiveProbe.probe(app,
                        capabilityId);
                return new DexJavaProvider.Result(read.available, read.detail,
                        read.facts);
            }
        };
        resolver.addProvider(new JniZeroProvider("jni-zero", verified,
                jniProbe));
        resolver.addProvider(new DexJavaProvider("dex-java", probeReport, dexProbe));
        resolver.addProvider(new CdpProvider("cdp"));

        // Engine capabilities are registered even when no engine is installed,
        // so the report names the gap instead of omitting it.
        EngineHostConfig config = EngineHostConfig.load(NativeLoader.moduleApkPath());
        List<String> requiredCaps = new ArrayList<>();
        for (CapabilityRequirement requirement : REQUIREMENTS) {
            if (requirement.required) {
                requiredCaps.add(requirement.capabilityId);
            }
        }
        if (config == null) {
            resolver.register(engineDescriptor(CapabilityIds.ENGINE_HEALTH));
            resolver.register(engineDescriptor(CapabilityIds.ENGINE_EXTENSION_LIST));
        }

        resolver.resolveAll();
        sRegistry = registry;
        sResolver = resolver;
        emitReport(resolver, registry, identity, null, null, app);

        if (config == null) {
            Log.w(TAG, "CEM no engine host pin in the module APK; "
                    + "engine capabilities stay unsupported");
            return;
        }
        if (!identity.complete()) {
            Log.w(TAG, "CEM identity incomplete; refusing to connect to engine: "
                    + identity.missingFields());
            return;
        }
        Log.i(TAG, "CEM connecting to engine host " + config);
        connectEngine(app, identity, fingerprint, config, requiredCaps, 0);
    }

    // ------------------------------------------------------------------
    // Engine attachment with bounded reconnect
    // ------------------------------------------------------------------

    /** The number of bind attempts; the first connect is attempt zero. */
    private static final int MAX_CONNECT_ATTEMPTS = 4;
    /** Delay before attempt n+1; the last entry repeats only if raised. */
    private static final long[] RECONNECT_BACKOFF_MS = {2000, 5000, 15000, 30000};
    private static final String ENGINE_PROVIDER_ID = "engine-ipc";

    private static volatile boolean sShuttingDown;

    /**
     * Binds, handshakes, and — if the engine dies or a bind fails before the
     * session is active — retries a bounded number of times with backoff.
     *
     * <p>Without this, killing the engine host left official Chrome with a
     * closed peer for the rest of the browser process lifetime, even though
     * the service is {@code BIND_AUTO_CREATE} and becomes available again.
     * Retries are bounded (not an infinite poll): after the last attempt the
     * failure is reported and the engine capabilities stay invalidated.
     *
     * <p>The attachment executor serializes binds, reports and retirement.
     * The main looper only schedules retries and handles Android callbacks.
     */
    private static void connectEngine(final Application app, final HostIdentity identity,
                                      final HostFingerprint fingerprint,
                                      final EngineHostConfig pin,
                                      final List<String> requiredCaps,
                                      final int attempt) {
        if (sShuttingDown) {
            return;
        }
        EngineBridge.Listener listener = new EngineBridge.Listener() {
            @Override
            public void onConnected(final IpcPeer peer, final HostIdentity connectedIdentity,
                                    final HostFingerprint connectedFingerprint) {
                // Do not run the capability round trip on the frame-delivery
                // thread. That thread is inside the engine host's synchronous
                // HELLO_ACK transaction: the host is still blocked in
                // Binder.transact() until this callback returns, so issuing a
                // request (and waiting for its answer) here deadlocks both
                // sides until the request times out. Handing the work to the
                // attachment executor breaks the nested Binder wait; the
                // handshake is already committed at this point.
                EXECUTOR.execute(new Runnable() {
                    @Override
                    public void run() {
                        finishAttachment(peer, connectedIdentity, attempt, app, pin);
                    }
                });
            }

            @Override
            public void onFailure(IpcPeer failedPeer, String reason) {
                // The peer is already closed. Serialize retirement with any
                // capability RPC that was still running when Binder died.
                EXECUTOR.execute(() -> retire(failedPeer, reason));
            }

            private void retire(IpcPeer failedPeer, String reason) {
                final boolean attached;
                synchronized (HostAttachment.class) {
                    if (sShuttingDown || sBridge == null || sBridge.peer() != failedPeer) return;
                    attached = sSession != null && sPeer == failedPeer;
                    sBridge = null;
                    sPeer = null;
                    if (sSession != null) sSession.invalidate("engine disconnected");
                    sSession = null;
                    sReport = null;
                }
                Log.w(TAG, "CEM engine attachment unavailable: " + reason
                        + " attempt=" + attempt);
                // Both bridges stop sending immediately: a tab event or a page
                // message must never be queued across a dead session.
                org.cem.loader.host.HostTabBridge.onEngineDetached(reason);
                org.cem.loader.host.HostPageBridge.onEngineDetached(reason);
                org.cem.loader.ui.IpcExtensionsDataSource.onEngineDetached(failedPeer);
                org.cem.loader.dnr.DnrFetchExecutor.onEngineDetached(failedPeer);
                try {
                    CapabilityResolver resolver = sResolver;
                    CapabilityRegistry registry = sRegistry;
                    if (resolver != null && registry != null) {
                        synchronized (resolver) {
                            resolver.removeProvider(ENGINE_PROVIDER_ID);
                            // The engine's capabilities were proven by a
                            // session that no longer exists. A report must not
                            // keep them AVAILABLE; invalidate the exact
                            // provider rows (the state machine skips rows
                            // that were already unsupported).
                            registry.invalidateProvider(ENGINE_PROVIDER_ID,
                                    "engine session lost: " + reason);
                        }
                        emitReport(resolver, registry, sIdentity, null, null, app);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "CEM engine failure callback failed", t);
                }
                // Reconnect is scheduling, not validation: it must run even
                // when the reporting path above failed.
                // Bound consecutive failures, not independent successful sessions.
                scheduleReconnect(app, identity, fingerprint, pin, requiredCaps,
                        attached ? 0 : attempt);
            }
        };
        EngineBridge bridge;
        synchronized (HostAttachment.class) {
            if (sShuttingDown || sBridge != null || !identity.matches(sIdentity)) {
                return;
            }
            bridge = new EngineBridge(app, identity, fingerprint, pin, requiredCaps,
                    listener, 15000);
            sBridge = bridge;
        }
        bridge.connect();
    }

    private static boolean current(IpcPeer peer, HostIdentity identity) {
        EngineBridge bridge = sBridge;
        return !sShuttingDown && bridge != null && peer != null && bridge.peer() == peer
                && peer.isActive() && identity != null && identity.matches(sIdentity);
    }

    /**
     * Runs the engine capability round trip off the Binder delivery thread.
     *
     * <p>Separated from the handshake callback because the callback executes
     * inside the engine host's HELLO_ACK transaction: any request issued
     * there cannot be answered until the host's transaction completes, and
     * the host cannot complete it until the callback returns.
     */
    private static void finishAttachment(IpcPeer peer, HostIdentity identity, int attempt,
                                         Application app, EngineHostConfig pin) {
        try {
            CapabilityResolver resolver = sResolver;
            CapabilityRegistry registry = sRegistry;
            if (resolver == null || registry == null || !current(peer, identity)) {
                return;
            }
            synchronized (resolver) {
                // A prior session's provider is dead; leaving it in the
                // pipeline would let its stale failures run after this
                // provider's freshly validated contract.
                resolver.removeProvider(ENGINE_PROVIDER_ID);
                resolver.addProvider(
                        new EngineIpcProvider(ENGINE_PROVIDER_ID, peer, 5000));
                resolver.resolveAll();
            }
            if (!current(peer, identity)) return;
            probeExtensionRegistry(peer);
            if (!current(peer, identity)) return;
            // The report must carry the session that actually completed
            // the handshake, not a placeholder: an engine build id or
            // session id invented by the host would defeat the identity
            // check the IPC layer just performed.
            HostSession session = new HostSession(peer.sessionId(), identity,
                    pin.engineBuildId, pin.protocolVersion, peer.generation());
            session.beginHandshake();
            session.activate();
            synchronized (HostAttachment.class) {
                if (sShuttingDown || sBridge == null || sBridge.peer() != peer) return;
                sSession = session;
                sPeer = peer;
            }
            Log.i(TAG, "CEM engine attachment complete: session="
                    + peer.sessionId() + " caps=" + peer.peerCapabilities()
                    + " attempt=" + attempt);
            if (peer() != peer) return;
            // Host bridges are capability-gated: a runtime that only serves
            // M2 must not receive tab broadcasts or page-message requests it
            // never advertised.
            if ("AVAILABLE".equals(
                    peer.peerCapabilities().get(CapabilityIds.ENGINE_EVENT_BROADCAST))) {
                org.cem.loader.host.HostTabBridge.onEngineAttached(peer);
            }
            if ("AVAILABLE".equals(
                    peer.peerCapabilities().get(CapabilityIds.ENGINE_RUNTIME_MESSAGE))) {
                org.cem.loader.host.HostPageBridge.onEngineAttached(peer);
            }
            // The management page reports each committed route so the host
            // tab can mirror it into a real navigation entry. Subscribing is
            // a transport-level exchange on this session; the page keeps
            // working unmirrored if the runtime does not offer the event.
            if ("AVAILABLE".equals(
                    peer.peerCapabilities().get(CapabilityIds.ENGINE_EXTENSIONS_PAGE))) {
                org.cem.loader.ui.IpcExtensionsDataSource.onEngineAttached(peer);
            }
            // DNR execution needs the engine's own matcher, so only start it
            // when the peer advertised the evaluate operation as AVAILABLE.
            if ("AVAILABLE".equals(
                    peer.peerCapabilities().get(CapabilityIds.ENGINE_DNR_EVALUATE))) {
                org.cem.loader.dnr.DnrFetchExecutor.onEngineAttached(peer);
            }
            if (peer() == peer) emitReport(resolver, registry, identity, session, peer, app);
        } catch (Throwable t) {
            // An exception here must not be fatal to the browser. Report the
            // failed attachment and let the session continue without engine
            // capabilities.
            Log.e(TAG, "CEM engine attachment callback failed", t);
        }
    }

    /**
     * Reads the engine's real extension registry over the active session.
     *
     * <p>This is the M2 contract's data proof: the capability table says the
     * method exists, and this probe shows an actual request/response carrying
     * real registry rows. It never invents an extension; an empty registry is
     * reported as {@code count=0}.
     */
    private static void probeExtensionRegistry(IpcPeer peer) {
        Map<String, String> caps = peer.peerCapabilities();
        if (!"AVAILABLE".equals(caps.get(CapabilityIds.ENGINE_EXTENSION_LIST))) {
            return;
        }
        try {
            Map<String, Object> list = peer.requestBlocking(
                    CapabilityIds.ENGINE_EXTENSION_LIST,
                    Collections.<String, Object>emptyMap(), 5000);
            int count = 0;
            String firstId = null;
            Object raw = list.get("extensions");
            if (raw instanceof List) {
                List<?> rows = (List<?>) raw;
                count = rows.size();
                for (Object row : rows) {
                    if (!(row instanceof Map)) {
                        continue;
                    }
                    Object id = ((Map<?, ?>) row).get("id");
                    if (id instanceof String && !((String) id).isEmpty()) {
                        firstId = (String) id;
                        break;
                    }
                }
            }
            Log.i(TAG, "CEM engine registry probe: count=" + count
                    + " first=" + (firstId == null ? "" : firstId));
            if (firstId == null
                    || !"AVAILABLE".equals(caps.get(CapabilityIds.ENGINE_EXTENSION_GET))) {
                return;
            }
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("id", firstId);
            Map<String, Object> got = peer.requestBlocking(
                    CapabilityIds.ENGINE_EXTENSION_GET, params, 5000);
            Object extension = got.get("extension");
            Object gotId = extension instanceof Map
                    ? ((Map<?, ?>) extension).get("id") : null;
            Log.i(TAG, "CEM engine registry get: id=" + gotId
                    + " match=" + firstId.equals(gotId));
        } catch (Throwable t) {
            Log.w(TAG, "CEM engine registry probe failed: " + t);
        }
    }

    private static void scheduleReconnect(final Application app, final HostIdentity identity,
                                          final HostFingerprint fingerprint,
                                          final EngineHostConfig pin,
                                          final List<String> requiredCaps, final int attempt) {
        if (sShuttingDown || attempt + 1 >= MAX_CONNECT_ATTEMPTS) {
            if (!sShuttingDown) {
                Log.w(TAG, "CEM engine reconnect exhausted after " + (attempt + 1)
                        + " attempt(s); engine capabilities remain invalidated");
            }
            return;
        }
        long delay = RECONNECT_BACKOFF_MS[Math.min(attempt, RECONNECT_BACKOFF_MS.length - 1)];
        Log.i(TAG, "CEM engine reconnect in " + delay + " ms (attempt "
                + (attempt + 2) + "/" + MAX_CONNECT_ATTEMPTS + ")");
        android.os.Handler handler = new android.os.Handler(
                android.os.Looper.getMainLooper());
        handler.postDelayed(() -> EXECUTOR.execute(() -> {
            if (sShuttingDown || sBridge != null || !identity.matches(sIdentity)) return;
            // The installed package can change while we are backing off.
            // A loaded class loader cannot be rebound to a new APK's DEX.
            HostIdentity observed;
            HostFingerprint fresh;
            try {
                fresh = HostFingerprint.from(app, fingerprint.packageName);
                observed = HostIdentityFactory.from(app, fresh, sManifest);
            } catch (Exception unavailable) {
                Log.w(TAG, "CEM reconnect host identity unavailable");
                scheduleReconnect(app, identity, fingerprint, pin, requiredCaps, attempt + 1);
                return;
            }
            if (!identity.matches(observed)) {
                sManifest = null;
                sIdentity = null;
                CapabilityResolver resolver = sResolver;
                sResolver = null;
                String reason = "host changed or incomplete during reconnect";
                Log.w(TAG, "CEM " + reason);
                for (String id : Arrays.asList("jni-zero", "dex-java")) {
                    resolver.invalidate(id, reason);
                    sRegistry.invalidateProvider(id, reason);
                }
                emitReport(resolver, sRegistry, observed, null, null, app);
                return;
            }
            Log.i(TAG, "CEM reconnect host artifact verified");
            connectEngine(app, observed, fresh, pin, requiredCaps, attempt + 1);
        }), delay);
    }

    private static org.cem.loader.capability.CapabilityDescriptor engineDescriptor(
            String id) {
        return org.cem.loader.capability.CapabilityDescriptor.builder(id,
                        "engine capability " + id)
                .provider(org.cem.loader.capability.ProviderType.ENGINE)
                .source("IPC to independent engine")
                .thread("any; blocking request must not run on the UI thread")
                .permission("authenticated host session")
                .lifecycle("active engine session")
                .build();
    }

    /**
     * Writes the compatibility report to private storage so a device run can
     * be pulled with {@code adb pull} without relying on logcat truncation.
     */
    private static void emitReport(CapabilityResolver resolver, CapabilityRegistry registry,
                                   HostIdentity identity, HostSession session, IpcPeer peer,
                                   Application app) {
        List<CapabilityRequirement> requirements = new ArrayList<>(REQUIREMENTS);
        if (peer == null) {
            for (CapabilityRequirement requirement : requirements) {
                if (requirement.capabilityId.startsWith("engine.")) {
                    // Engine is known absent: name it rather than reporting a
                    // requirement as silently unmet.
                    if (registry.snapshot(requirement.capabilityId) == null) {
                        resolver.register(engineDescriptor(requirement.capabilityId));
                    }
                }
            }
        }
        CompatibilityReport report = resolver.report(requirements, identity, session,
                session == null ? "" : session.engineBuildId(),
                session == null ? 0 : session.protocolVersion());
        sReport = report;
        for (CapabilityRegistry.Snapshot snapshot : registry.snapshots()) {
            Log.i(TAG, "CEM capability " + snapshot.status + " " + snapshot.descriptor.id()
                    + " via " + (snapshot.provider.isEmpty() ? "(none)" : snapshot.provider)
                    + (snapshot.failureReason.isEmpty() ? "" : " — "
                    + snapshot.failureReason));
        }
        String json = report.toJson();
        Log.i(TAG, "CEM compatibility: " + (report.ok() ? "OK" : "INCOMPLETE")
                + "; unsatisfied=" + report.unsatisfiedRequired());
        try {
            File dir = new File(app.getFilesDir(), "cem");
            if (!dir.exists() && !dir.mkdirs()) {
                throw new java.io.IOException("cannot create " + dir);
            }
            File out = new File(dir, "compatibility.json");
            File tmp = new File(dir, "compatibility.json.tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(json.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            if (!tmp.renameTo(out)) {
                throw new java.io.IOException("rename failed");
            }
            Log.i(TAG, "CEM compatibility report written to " + out);
        } catch (Throwable t) {
            Log.w(TAG, "CEM cannot write compatibility report", t);
        }
    }

    public static CompatibilityReport report() {
        if (sSession != null && peer() == null) return null;
        return sReport;
    }

    /**
     * Re-runs provider validation once a live host object exists.
     *
     * <p>The attachment pipeline runs before Chrome has necessarily created a
     * tab, so a JNI or DEX probe can legitimately answer "no live object" the
     * first time. The late probe watch calls this when it has fresh evidence;
     * the call is throttled and runs on the attachment executor, never on the
     * UI thread. Already-AVAILABLE capabilities are left alone by each
     * provider's own guard.
     */
    public static void refreshCapabilities() {
        final Application app = sApp;
        final CapabilityResolver resolver = sResolver;
        final CapabilityRegistry registry = sRegistry;
        final HostIdentity identity = sIdentity;
        if (app == null || resolver == null || registry == null || identity == null) {
            return;
        }
        synchronized (HostAttachment.class) {
            long now = System.currentTimeMillis();
            if (now - sLastRefreshAt < 5000) {
                return;
            }
            sLastRefreshAt = now;
        }
        EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                if (sShuttingDown || resolver != sResolver || !identity.matches(sIdentity)) return;
                try {
                    for (org.cem.loader.capability.CapabilityProvider provider
                            : resolver.providers()) {
                        try {
                            provider.validate(registry);
                        } catch (Throwable t) {
                            Log.w(TAG, "CEM capability revalidation failed for "
                                    + provider.id(), t);
                        }
                    }
                    HostSession active = sSession;
                    IpcPeer peer = peer();
                    if (active != null && peer == null) return;
                    emitReport(resolver, registry, identity, active, peer, app);
                } catch (Throwable t) {
                    Log.w(TAG, "CEM capability refresh failed", t);
                }
            }
        });
    }

    public static HostIdentity identity() {
        return sIdentity;
    }

    public static HostInterfaceManifest manifest() {
        return sManifest;
    }

    /**
     * The live engine peer, or {@code null} before attachment and after shutdown.
     *
     * <p>Shared with the grafted extension UI, which reads the same
     * {@code engine.extension.list} rows the capability probe already consumes.
     * Callers must not block the UI thread on requests.
     */
    public static IpcPeer peer() {
        IpcPeer peer = sPeer;
        HostSession session = sSession;
        HostIdentity identity = sIdentity;
        return session != null && current(peer, identity)
                && session.owns(peer.sessionId(), peer.generation(), identity) ? peer : null;
    }

    /**
     * The live Binder transport for transfers that cannot travel in JSON
     * frames (the popup output Surface and forwarded input). Null before
     * attachment and after shutdown; callers must handle null, not retry an
     * unauthenticated path.
     */
    public static org.cem.loader.ipc.binder.BinderIpcTransport binderTransport() {
        EngineBridge bridge;
        synchronized (HostAttachment.class) {
            bridge = sBridge;
        }
        return bridge != null && bridge.peer() == peer() ? bridge.binderTransport() : null;
    }

    public static void shutdown() {
        sShuttingDown = true;
        EngineBridge bridge;
        synchronized (HostAttachment.class) {
            bridge = sBridge;
            sBridge = null;
            sPeer = null;
            sManifest = null;
            if (sSession != null) sSession.close("host shutdown");
            sSession = null;
            sReport = null;
        }
        if (bridge != null) {
            bridge.close("host shutdown");
        }
        if (sResolver != null) {
            sResolver.shutdown();
        }
    }

}
