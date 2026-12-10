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
import org.cem.loader.capability.provider.DexJavaProvider;
import org.cem.loader.capability.provider.EngineIpcProvider;
import org.cem.loader.capability.provider.JniZeroProvider;
import org.cem.loader.compatibility.HostFingerprint;
import org.cem.loader.host.HostCapabilityReport;
import org.cem.loader.host.HostIdentityFactory;
import org.cem.loader.host.HostInterfaceManifest;
import org.cem.loader.host.HostInterfaceResolver;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.nativebridge.NativeLoader;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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
        sManifest = manifest;
        Log.i(TAG, "CEM host interfaces: " + (manifest == null ? "unavailable"
                : manifest.describe()));

        HostIdentity identity = HostIdentityFactory.from(app, fingerprint, manifest);
        sIdentity = identity;

        CapabilityRegistry registry = new CapabilityRegistry(null);
        CapabilityResolver resolver = new CapabilityResolver(registry);
        // Validation needs a trusted live WebContents handle. Until that probe
        // is wired, the JNI provider stops at RESOLVED instead of claiming the
        // capability works from a switch number alone.
        resolver.addProvider(new JniZeroProvider("jni-zero", interfaceResolver, null));
        resolver.addProvider(new DexJavaProvider("dex-java", probeReport));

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
        final EngineHostConfig pin = config;
        final Application application = app;
        EngineBridge bridge = new EngineBridge(app, identity, fingerprint, config,
                requiredCaps, new EngineBridge.Listener() {
            @Override
            public void onConnected(IpcPeer peer, HostIdentity connectedIdentity,
                                    HostFingerprint connectedFingerprint) {
                CapabilityResolver resolver = sResolver;
                CapabilityRegistry registry = sRegistry;
                if (resolver == null || registry == null) {
                    return;
                }
                synchronized (resolver) {
                    resolver.addProvider(new EngineIpcProvider("engine-ipc", peer, 5000));
                    resolver.resolveAll();
                }
                // The report must carry the session that actually completed the
                // handshake, not a placeholder: an engine build id or session id
                // invented by the host would defeat the identity check the IPC
                // layer just performed.
                HostSession session = new HostSession(peer.sessionId(), connectedIdentity,
                        pin.engineBuildId, pin.protocolVersion, peer.generation());
                session.beginHandshake();
                session.activate();
                Log.i(TAG, "CEM engine attachment complete: session="
                        + peer.sessionId() + " caps=" + peer.peerCapabilities());
                emitReport(resolver, registry, connectedIdentity, session, peer, application);
            }

            @Override
            public void onFailure(String reason) {
                Log.w(TAG, "CEM engine attachment unavailable: " + reason);
                CapabilityResolver resolver = sResolver;
                CapabilityRegistry registry = sRegistry;
                if (resolver != null && registry != null) {
                    emitReport(resolver, registry, sIdentity, null, null, application);
                }
            }
        }, 15000);
        sBridge = bridge;
        bridge.connect();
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
        return sReport;
    }

    public static HostIdentity identity() {
        return sIdentity;
    }

    public static HostInterfaceManifest manifest() {
        return sManifest;
    }

    public static void shutdown() {
        EngineBridge bridge = sBridge;
        if (bridge != null) {
            bridge.close("host shutdown");
        }
        if (sResolver != null) {
            sResolver.shutdown();
        }
    }

}