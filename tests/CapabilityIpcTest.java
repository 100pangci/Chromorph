// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
//
// JVM tests for the host capability framework and the IPC protocol.
//
// Nothing here touches Android: the capability core, HostIdentity, the object
// registry and IpcPeer are deliberately platform-free, so the evidence ladder
// and the wire rules can be asserted on a build host without a device or a
// Chromium checkout. Device-only pieces (Binder transport, JNI provider) are
// compiled by the module build and are not claimed to be tested here.

package org.cem.loader.tests;

import org.cem.loader.capability.CapabilityDescriptor;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.capability.CapabilityProvider;
import org.cem.loader.capability.CapabilityRegistry;
import org.cem.loader.capability.CapabilityRequest;
import org.cem.loader.capability.CapabilityRequirement;
import org.cem.loader.capability.CapabilityResolver;
import org.cem.loader.capability.CapabilityStatus;
import org.cem.loader.capability.CompatibilityReport;
import org.cem.loader.capability.HostIdentity;
import org.cem.loader.capability.HostObjectRegistry;
import org.cem.loader.capability.HostSession;
import org.cem.loader.capability.ProviderException;
import org.cem.loader.capability.ProviderSelector;
import org.cem.loader.capability.ProviderType;
import org.cem.loader.host.HostFrameIpcFixture;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.IpcScheduler;
import org.cem.loader.ipc.IpcTransport;
import org.cem.loader.ipc.Json;
import org.cem.loader.ipc.Wire;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class CapabilityIpcTest {

    private static int failures;
    private static int checks;

    public static void main(String[] args) throws Exception {
        jsonTests();
        identityTests();
        sessionTests();
        capabilityLadderTests();
        resolverTests();
        objectRegistryTests();
        wireTests();
        ipcHandshakeTests();
        ipcRequestTests();
        ipcFailureTests();
        ipcResumeTests();
        if (failures > 0) {
            System.err.println(failures + " assertion(s) failed out of " + checks);
            System.exit(1);
        }
        System.out.println("OK (" + checks + " assertions)");
    }

    // ------------------------------------------------------------------
    // Assertions
    // ------------------------------------------------------------------

    private static void check(boolean condition, String what) {
        checks++;
        if (!condition) {
            failures++;
            System.err.println("FAIL: " + what);
        }
    }

    private static void eq(Object expected, Object actual, String what) {
        checks++;
        boolean same = expected == null ? actual == null : expected.equals(actual);
        if (!same) {
            failures++;
            System.err.println("FAIL: " + what + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void throwsIllegalState(Runnable body, String what) {
        checks++;
        try {
            body.run();
            failures++;
            System.err.println("FAIL: " + what + " (no exception)");
        } catch (IllegalStateException expected) {
            // ok
        } catch (RuntimeException e) {
            failures++;
            System.err.println("FAIL: " + what + " unexpected " + e);
        }
    }

    // ------------------------------------------------------------------
    // JSON
    // ------------------------------------------------------------------

    private static void jsonTests() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("text", "a\"b\\c\n\u0001");
        value.put("int", Long.valueOf(42));
        value.put("neg", Long.valueOf(-7));
        value.put("bool", Boolean.TRUE);
        value.put("nil", null);
        value.put("list", Arrays.asList("x", Long.valueOf(2)));
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("k", "v");
        value.put("obj", nested);
        String encoded = Json.write(value);
        Object decoded = Json.parse(encoded);
        check(decoded instanceof Map, "json object round trip");
        Map<?, ?> map = (Map<?, ?>) decoded;
        eq("a\"b\\c\n\u0001", map.get("text"), "json string escapes");
        eq(Long.valueOf(42), map.get("int"), "json integer");
        eq(Boolean.TRUE, map.get("bool"), "json boolean");

        boolean duplicateRejected = false;
        try {
            Json.parse("{\"a\":1,\"a\":2}");
        } catch (IllegalArgumentException e) {
            duplicateRejected = true;
        }
        check(duplicateRejected, "json duplicate key rejected");

        boolean trailingRejected = false;
        try {
            Json.parse("{}x");
        } catch (IllegalArgumentException e) {
            trailingRejected = true;
        }
        check(trailingRejected, "json trailing data rejected");

        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            deep.append('[');
        }
        for (int i = 0; i < 100; i++) {
            deep.append(']');
        }
        boolean depthRejected = false;
        try {
            Json.parse(deep.toString());
        } catch (IllegalArgumentException e) {
            depthRejected = true;
        }
        check(depthRejected, "json depth bound");
    }

    // ------------------------------------------------------------------
    // Identity / session
    // ------------------------------------------------------------------

    private static HostIdentity completeIdentity(String buildId) {
        return HostIdentity.builder("com.android.chrome", "159.0.8154.58", 815405800L)
                .processAbi("arm64-v8a")
                .signer("32a2fc74d731105859e5a85df16d95f102d85b22099b8064c5d8915c61dad1e0")
                .baseApk("aaaa")
                .splitApk("split_chrome.apk", "bbbb")
                .nativeBuildId(buildId)
                .providerSchemaVersion(1)
                .resolverVersion(1)
                .build();
    }

    private static void identityTests() {
        HostIdentity full = completeIdentity("49099085ba0ec110f5a054935f3041af944befe4");
        check(full.complete(), "complete identity");
        check(full.matches(completeIdentity("49099085ba0ec110f5a054935f3041af944befe4")),
                "identity matches same artifact");
        check(!full.matches(completeIdentity("0000000000000000000000000000000000000000")),
                "identity rejects different native build id");

        HostIdentity noBuild = HostIdentity.builder("com.android.chrome", "159.0.8154.58", 1L)
                .processAbi("arm64-v8a").signer("s").baseApk("b")
                .providerSchemaVersion(1).resolverVersion(1).build();
        check(!noBuild.complete(), "identity without build id is incomplete");
        check(noBuild.missingFields().contains("native_build_id"),
                "missing field is named");
        check(!noBuild.matches(noBuild), "incomplete identity never matches");
        check(!full.matches(noBuild), "complete vs incomplete does not match");

        HostIdentity otherSigner = HostIdentity.builder("com.android.chrome", "159.0.8154.58",
                815405800L).processAbi("arm64-v8a").signer("other")
                .baseApk("aaaa").splitApk("split_chrome.apk", "bbbb")
                .nativeBuildId("49099085ba0ec110f5a054935f3041af944befe4")
                .providerSchemaVersion(1).resolverVersion(1).build();
        check(!full.matches(otherSigner), "same version different signer rejected");

        HostIdentity otherSplit = HostIdentity.builder("com.android.chrome", "159.0.8154.58",
                815405800L).processAbi("arm64-v8a")
                .signer("32a2fc74d731105859e5a85df16d95f102d85b22099b8064c5d8915c61dad1e0")
                .baseApk("aaaa").splitApk("split_chrome.apk", "cccc")
                .nativeBuildId("49099085ba0ec110f5a054935f3041af944befe4")
                .providerSchemaVersion(1).resolverVersion(1).build();
        check(!full.matches(otherSplit), "different split digest rejected");
        HostIdentity.Builder collision = HostIdentity.builder(full.packageName(), full.versionName(),
                full.versionCode()).processAbi(full.processAbi()).signer(full.signerSha256())
                .baseApk(full.baseApkSha256()).nativeBuildId(full.nativeBuildId())
                .splitApk("split_chrome.apk", "bbbb");
        check(!collision.splitApk("split_chrome.apk", "bbbb").build().complete(),
                "duplicate split names do not collapse to one artifact");
        for (String changed : Arrays.asList("version", "code", "abi", "base", "extra", "removed", "resolver")) {
            HostIdentity.Builder install = HostIdentity.builder(full.packageName(),
                    changed.equals("version") ? "next" : full.versionName(),
                    full.versionCode() + (changed.equals("code") ? 1 : 0))
                    .processAbi(changed.equals("abi") ? "other" : full.processAbi())
                    .signer(full.signerSha256()).nativeBuildId(full.nativeBuildId())
                    .resolverVersion(changed.equals("resolver") ? 2 : full.resolverVersion())
                    .baseApk(changed.equals("base") ? "updated" : full.baseApkSha256());
            if (!changed.equals("removed")) install.splitApk("split_chrome.apk", "bbbb");
            if (changed.equals("extra")) install.splitApk("language.apk", "zzzz");
            HostIdentity updated = install.build();
            check(updated.complete() && !full.matches(updated), "upgrade invalidates " + changed);
            HostSession old = new HostSession(full, "runtime", 1);
            old.beginHandshake();
            old.activate();
            check(!old.compatibleWith(updated, "runtime", 1), "previous session rejects " + changed);
            HostSession fresh = new HostSession(updated, "runtime", 1);
            fresh.beginHandshake();
            fresh.activate();
            check(fresh.compatibleWith(updated, "runtime", 1), "reverified session accepts " + changed);
        }

        Map<String, Object> json = full.toJson();
        eq(Boolean.TRUE, json.get("complete"), "identity json completeness");
        eq("arm64-v8a", json.get("process_abi"), "identity json abi");
    }

    private static void sessionTests() {
        HostIdentity identity = completeIdentity("b1");
        HostSession session = new HostSession(identity, "engine-1", 1);
        check(!session.owns(session.sessionId(), session.generation(), identity),
                "created session cannot publish a peer");
        session.beginHandshake();
        check(!session.owns(session.sessionId(), session.generation(), identity),
                "pending handshake is not a live session");
        session.activate();
        check(session.owns(session.sessionId(), session.generation(), identity),
                "handshake owns its exact host and generation");
        check(!session.owns("other", session.generation(), identity),
                "generation reuse by another engine process is rejected");
        check(!session.owns(session.sessionId(), session.generation() + 1, identity),
                "stale generation rejected");
        check(!session.owns(session.sessionId(), session.generation(), completeIdentity("b2")),
                "new host artifact cannot inherit an authenticated peer");
        eq(HostSession.State.ACTIVE, session.state(), "session active");
        check(session.compatibleWith(identity, "engine-1", 1), "session compatible");
        check(!session.compatibleWith(identity, "engine-2", 1), "session rejects other engine");
        check(!session.compatibleWith(completeIdentity("b2"), "engine-1", 1),
                "session rejects other host artifact");
        long gen = session.invalidate("host updated");
        eq(1L, gen, "invalidate advances generation");
        check(!session.owns(session.sessionId(), gen, identity), "invalidated peer never revives");
        eq(HostSession.State.INVALIDATED, session.state(), "session invalidated");
        check(!session.compatibleWith(identity, "engine-1", 1),
                "invalidated session not compatible");
    }

    // ------------------------------------------------------------------
    // Capability ladder
    // ------------------------------------------------------------------

    private static CapabilityRegistry.Clock fixedClock() {
        return new CapabilityRegistry.Clock() {
            private long now = 1000;

            @Override
            public long nowMs() {
                return now += 10;
            }
        };
    }

    private static CapabilityDescriptor descriptor(String id) {
        return CapabilityDescriptor.builder(id, "test contract")
                .provider(ProviderType.TEST)
                .source("test")
                .build();
    }

    private static void capabilityLadderTests() {
        CapabilityRegistry registry = new CapabilityRegistry(fixedClock());
        registry.register(descriptor("test.cap"));
        eq(CapabilityStatus.UNKNOWN, registry.status("test.cap"), "starts UNKNOWN");
        registry.recordDiscovered("test.cap", "p1", "saw interface", null);
        eq(CapabilityStatus.DISCOVERED, registry.status("test.cap"), "discovered");
        throwsIllegalState(new Runnable() {
            @Override
            public void run() {
                registry.recordAvailable("test.cap", "p1", "claim", null);
            }
        }, "AVAILABLE before validation refused");
        registry.recordResolved("test.cap", "p1", "switch=7", facts("switch", "7"));
        registry.recordValidated("test.cap", "p1", "called it", null);
        eq(CapabilityStatus.VERIFIED, registry.status("test.cap"), "validated -> VERIFIED");
        registry.recordAvailable("test.cap", "p1", "available", null);
        eq(CapabilityStatus.AVAILABLE, registry.status("test.cap"), "available");
        eq("p1", registry.snapshot("test.cap").provider, "provider recorded");

        // A later provider's discovery must not steal the contract.
        registry.recordDiscovered("test.cap", "p2", "also saw it", null);
        eq(CapabilityStatus.AVAILABLE, registry.status("test.cap"),
                "discovery keeps AVAILABLE");
        eq("p1", registry.snapshot("test.cap").provider,
                "discovery does not steal provider");
        registry.recordResolved("test.cap", "p2", "also resolved", null);
        eq(CapabilityStatus.AVAILABLE, registry.status("test.cap"),
                "resolution keeps AVAILABLE");
        eq("p1", registry.snapshot("test.cap").provider,
                "resolution does not steal provider");

        registry.recordInvocationFailure("test.cap", "p1", "call failed", null);
        eq(CapabilityStatus.DEGRADED, registry.status("test.cap"),
                "failed invocation degrades");
        registry.recordValidated("test.cap", "p1", "recovered", null);
        registry.recordAvailable("test.cap", "p1", "recovered", null);
        eq(CapabilityStatus.AVAILABLE, registry.status("test.cap"),
                "degraded can recover after validation");

        registry.recordUnsupported("test.cap", "p2", "gone", null);
        eq(CapabilityStatus.UNSUPPORTED, registry.status("test.cap"), "unsupported");
        registry.recordDiscovered("test.cap", "p1", "new cycle", null);
        eq(CapabilityStatus.DISCOVERED, registry.status("test.cap"),
                "new cycle rediscovers");
        registry.invalidateAll("host updated");
        eq(CapabilityStatus.INVALIDATED, registry.status("test.cap"), "invalidated");
        check(registry.evidence("test.cap").size() >= 6, "evidence is retained");
    }

    private static Map<String, String> facts(String k, String v) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(k, v);
        return m;
    }

    // ------------------------------------------------------------------
    // Resolver + selector
    // ------------------------------------------------------------------

    private static class FakeProvider implements CapabilityProvider {
        final String id;
        final ProviderType type;
        final List<String> caps;
        final List<String> calls = new ArrayList<>();

        FakeProvider(String id, ProviderType type, String cap) {
            this.id = id;
            this.type = type;
            this.caps = Collections.singletonList(cap);
        }

        @Override public String id() { return id; }
        @Override public ProviderType type() { return type; }
        @Override public List<String> capabilities() { return caps; }

        @Override
        public List<CapabilityDescriptor> descriptors() {
            return Collections.singletonList(CapabilityDescriptor.builder(caps.get(0),
                    "fake contract").provider(type).source(id).build());
        }

        @Override
        public void discover(CapabilityRegistry registry) throws Exception {
            calls.add("discover");
            registry.recordDiscovered(caps.get(0), id, "fake discovery", null);
        }

        @Override
        public void resolve(CapabilityRegistry registry) throws Exception {
            calls.add("resolve");
            registry.recordResolved(caps.get(0), id, "fake resolution", null);
        }

        @Override
        public void validate(CapabilityRegistry registry) throws Exception {
            calls.add("validate");
            registry.recordValidated(caps.get(0), id, "fake validation", null);
            registry.recordAvailable(caps.get(0), id, "fake available", null);
        }

        @Override
        public Map<String, Object> invoke(CapabilityRequest request) throws ProviderException {
            return Collections.<String, Object>singletonMap("provider", id);
        }

        @Override
        public void invalidate(CapabilityRegistry registry, String reason) {
            registry.recordUnsupported(caps.get(0), id, reason, null);
        }

        @Override public void shutdown() { }
    }

    private static void resolverTests() {
        final String cap = "test.resolver";
        CapabilityRegistry registry = new CapabilityRegistry(fixedClock());
        CapabilityResolver resolver = new CapabilityResolver(registry);

        resolver.addProvider(new FakeProvider("a", ProviderType.DEX_JAVA, cap));
        resolver.addProvider(new FakeProvider("b", ProviderType.CDP, cap));
        resolver.resolveAll();
        eq(CapabilityStatus.AVAILABLE, registry.status(cap), "resolver reaches AVAILABLE");
        // b ran last and validated, so b is the selected provider.
        ProviderSelector selector = new ProviderSelector(resolver.providers());
        ProviderSelector.Selection selection = selector.select(cap, registry, false);
        check(selection.provider != null, "selector picks a provider");
        eq("b", selection.provider.id(), "selector uses last validated provider");

        // A provider that throws after a validated contract must not clobber it.
        resolver.addProvider(new FakeProvider("broken", ProviderType.JNI_ZERO, cap) {
            @Override
            public void discover(CapabilityRegistry registry) throws Exception {
                throw new IllegalStateException("boom");
            }
        });
        resolver.resolveAll();
        eq(CapabilityStatus.AVAILABLE, registry.status(cap),
                "provider exception does not clobber AVAILABLE");

        // Requirement satisfied and report is JSON-serializable.
        List<CapabilityRequirement> requirements = Arrays.asList(
                new CapabilityRequirement(cap, CapabilityStatus.AVAILABLE, true),
                CapabilityRequirement.optional("test.missing", CapabilityStatus.RESOLVED));
        HostIdentity identity = completeIdentity("b1");
        HostSession session = new HostSession(identity, "engine-1", 1);
        session.beginHandshake();
        session.activate();
        CompatibilityReport report = resolver.report(requirements, identity, session,
                "engine-1", 1);
        check(report.ok(), "required capability satisfied");
        eq(1, report.unsatisfiedOptional().size(), "missing optional reported");
        String json = report.toJson();
        Map<String, Object> parsed = Json.parseObject(json);
        eq(Boolean.TRUE, parsed.get("ok"), "report json ok");
        check(parsed.get("capabilities") instanceof List, "report json capabilities");

        // A test provider is never selected for production.
        CapabilityRegistry testRegistry = new CapabilityRegistry(fixedClock());
        CapabilityResolver testResolver = new CapabilityResolver(testRegistry);
        testResolver.addProvider(new FakeProvider("t", ProviderType.TEST, "test.only"));
        testResolver.resolveAll();
        ProviderSelector.Selection none = new ProviderSelector(testResolver.providers())
                .select("test.only", testRegistry, false);
        check(none.provider == null, "test provider not selected in production");
    }

    // ------------------------------------------------------------------
    // Host object registry
    // ------------------------------------------------------------------

    private static void objectRegistryTests() {
        HostObjectRegistry objects = new HostObjectRegistry();
        HostObjectRegistry.Applied created = objects.onTabCreated(
                HostObjectRegistry.REGULAR_PROFILE, 77L, 5L, "https://a/", "A", 1);
        check(created.applied, "tab created");
        long tab = created.tab.logicalId;
        long generation = created.tab.generation;

        HostObjectRegistry.Applied updated = objects.onTabUpdated(tab, generation, 2,
                "https://a/2", "A2", false);
        check(updated.applied, "tab update applied");
        eq("https://a/2", updated.tab.url, "url updated");
        check(!objects.onTabUpdated(tab, generation, 1, "x", "x", false).applied,
                "older sequence rejected");
        check(!objects.onTabUpdated(tab, generation + 1, 3, "x", "x", false).applied,
                "stale generation rejected");

        long document = objects.onNavigation(tab, "https://a/3", false);
        check(document > 0, "navigation creates document");
        HostObjectRegistry.Frame frame = objects.onFrame(tab, document, "main",
                "https://a/3", 100, 1);
        check(frame != null, "frame mapped");
        eq(1, objects.frames(tab).size(), "frame count");

        HostObjectRegistry.Applied removed = objects.onTabRemoved(tab, generation, 3);
        check(removed.applied, "tab removed");
        check(!objects.onTabRemoved(tab, generation, 4).applied, "double removal rejected");

        HostObjectRegistry.Applied reused = objects.onTabCreated(
                HostObjectRegistry.REGULAR_PROFILE, 77L, 5L, "https://b/", "B", 1);
        check(reused.applied, "reused host tab id creates a new binding");
        check(reused.tab.logicalId != tab, "logical id is not reused");
        check(reused.tab.generation > generation, "generation advanced");
        check(!objects.onTabUpdated(tab, generation, 5, "old", "old", false).applied,
                "old generation event cannot touch new tab");

        HostObjectRegistry.Applied incognito = objects.onTabCreated(
                HostObjectRegistry.INCOGNITO_PROFILE, 77L, 5L, "https://private/", "P", 1);
        check(incognito.applied, "incognito tab separate");
        check(incognito.tab.logicalId != reused.tab.logicalId,
                "incognito logical id disjoint");
        check(incognito.tab.incognito(), "incognito flag");

        // Resync removes a tab the host no longer reports and keeps the other.
        List<HostObjectRegistry.RemoteTab> remote = new ArrayList<>();
        remote.add(new HostObjectRegistry.RemoteTab(HostObjectRegistry.REGULAR_PROFILE,
                77L, 9L, "https://c/", "C", true));
        List<HostObjectRegistry.Applied> outcomes = objects.resync(
                HostObjectRegistry.REGULAR_PROFILE, remote);
        check(outcomes.size() >= 2, "resync reports removals and additions");
        eq(1, objects.liveTabs(HostObjectRegistry.REGULAR_PROFILE).size(),
                "resync leaves exactly one regular tab");
        long reusedLogical = reused.tab.logicalId;
        eq(false, objects.tab(reusedLogical).alive, "resync removed missing tab");
        check(objects.liveTabs(HostObjectRegistry.INCOGNITO_PROFILE).size() == 1,
                "resync does not touch incognito");
    }

    // ------------------------------------------------------------------
    // Wire
    // ------------------------------------------------------------------

    private static void wireTests() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("hello", "world");
        byte[] frame = Wire.encodeJson(Wire.Type.HELLO, 42L, body);
        Wire.Frame decoded = Wire.decode(frame);
        eq(Wire.Type.HELLO, decoded.type, "wire type");
        eq(42L, decoded.requestId, "wire request id");
        eq("world", Json.parseObject(decoded.payloadText()).get("hello"),
                "wire payload");

        byte[] truncated = Arrays.copyOf(frame, frame.length - 1);
        try {
            Wire.decode(truncated);
            check(false, "truncated frame rejected");
        } catch (IpcException e) {
            eq(IpcException.Code.PROTOCOL_MISMATCH, e.code, "truncated frame typed");
        }
        byte[] badVersion = frame.clone();
        badVersion[4] = 2;
        try {
            Wire.decode(badVersion);
            check(false, "version mismatch rejected");
        } catch (IpcException e) {
            eq(IpcException.Code.VERSION_MISMATCH, e.code, "version mismatch typed");
        }
        byte[] badMagic = frame.clone();
        badMagic[0] = 0;
        try {
            Wire.decode(badMagic);
            check(false, "bad magic rejected");
        } catch (IpcException e) {
            eq(IpcException.Code.PROTOCOL_MISMATCH, e.code, "bad magic typed");
        }
        boolean tooLarge = false;
        try {
            Wire.encode(Wire.Type.REQUEST, 1, new byte[Wire.MAX_PAYLOAD + 1]);
        } catch (IllegalArgumentException e) {
            tooLarge = true;
        }
        check(tooLarge, "oversized payload rejected");
    }

    // ------------------------------------------------------------------
    // IPC harness
    // ------------------------------------------------------------------

    private static final class MemTransport implements IpcTransport {
        private final List<byte[]> out = new ArrayList<>();
        boolean closed;

        @Override
        public synchronized void send(byte[] frame) {
            if (closed) {
                throw new IllegalStateException("closed");
            }
            out.add(frame);
        }

        @Override
        public synchronized void close() {
            closed = true;
        }

        @Override
        public String describe() {
            return "mem";
        }

        synchronized List<byte[]> drain() {
            List<byte[]> copy = new ArrayList<>(out);
            out.clear();
            return copy;
        }

        synchronized int size() {
            return out.size();
        }
    }

    private static void deliver(MemTransport from, IpcPeer to) {
        for (byte[] frame : from.drain()) {
            to.receive(frame);
        }
    }

    private static final class Fixture {
        final MemTransport clientTransport = new MemTransport();
        final MemTransport serverTransport = new MemTransport();
        final IpcScheduler.Default scheduler = new IpcScheduler.Default();
        final IpcPeer client;
        final IpcPeer server;
        final AtomicReference<String> failure = new AtomicReference<>();
        final AtomicReference<String> session = new AtomicReference<>();
        final AtomicReference<Map<String, String>> caps = new AtomicReference<>();
        final CountDownLatch handshake = new CountDownLatch(1);

        Fixture(String clientBuild, String serverBuild, boolean authenticate)
                throws Exception {
            client = new IpcPeer(IpcPeer.Role.CLIENT, clientTransport, clientBuild, 1,
                    scheduler);
            server = new IpcPeer(IpcPeer.Role.SERVER, serverTransport, serverBuild, 1,
                    scheduler);
            if (authenticate) {
                server.setAuthenticator(new IpcPeer.Authenticator() {
                    @Override
                    public Decision authenticate(Map<String, Object> hello) {
                        return Decision.allow("test-peer");
                    }
                });
            }
            server.setCapabilitiesSupplier(new IpcPeer.CapabilitiesSupplier() {
                @Override
                public List<Map<String, Object>> capabilities() {
                    List<Map<String, Object>> list = new ArrayList<>();
                    Map<String, Object> cap = new LinkedHashMap<>();
                    cap.put("id", CapabilityIds.ENGINE_HEALTH);
                    cap.put("status", "AVAILABLE");
                    list.add(cap);
                    return list;
                }
            });
            client.setHandshakeListener(new IpcPeer.HandshakeListener() {
                @Override
                public void onHandshakeComplete(String sessionId, long generation,
                                                Map<String, String> engineCapabilities) {
                    session.set(sessionId);
                    caps.set(engineCapabilities);
                    handshake.countDown();
                }

                @Override
                public void onHandshakeFailed(IpcException error) {
                    failure.set(error.code.name());
                    handshake.countDown();
                }
            });
            server.startServer();
        }

        void shake(HostIdentity identity) throws Exception {
            client.startClient(identity, Collections.singletonList(CapabilityIds.ENGINE_HEALTH));
            client.flushOutbound(2000);
            deliver(clientTransport, server);
            server.flushOutbound(2000);
            deliver(serverTransport, client);
            check(handshake.await(2, TimeUnit.SECONDS), "handshake completed");
            deliver(clientTransport, server);
            deliver(serverTransport, client);
        }

        void close() {
            client.close("test done");
            server.close("test done");
            scheduler.shutdown();
        }
    }

    private static void ipcHandshakeTests() throws Exception {
        HostIdentity identity = completeIdentity("engine-1");

        Fixture denied = new Fixture("engine-1", "engine-1", false);
        denied.client.startClient(identity, Collections.<String>emptyList());
        denied.client.flushOutbound(2000);
        deliver(denied.clientTransport, denied.server);
        denied.server.flushOutbound(2000);
        deliver(denied.serverTransport, denied.client);
        check(denied.handshake.await(2, TimeUnit.SECONDS), "denied handshake returns");
        eq("AUTH_DENIED", denied.failure.get(), "server without authenticator denies");
        denied.close();

        Fixture mismatch = new Fixture("engine-1", "engine-2", true);
        mismatch.client.startClient(identity, Collections.<String>emptyList());
        mismatch.client.flushOutbound(2000);
        deliver(mismatch.clientTransport, mismatch.server);
        mismatch.server.flushOutbound(2000);
        deliver(mismatch.serverTransport, mismatch.client);
        check(mismatch.handshake.await(2, TimeUnit.SECONDS), "mismatch handshake returns");
        eq("BUILD_MISMATCH", mismatch.failure.get(), "engine build mismatch rejected");
        mismatch.close();

        Fixture ok = new Fixture("engine-1", "engine-1", true);
        ok.shake(identity);
        check(ok.client.isActive(), "client active");
        check(ok.server.isActive(), "server active");
        check(ok.session.get() != null && !ok.session.get().isEmpty(),
                "session id assigned");
        eq("AVAILABLE", ok.caps.get().get(CapabilityIds.ENGINE_HEALTH),
                "capability negotiated");
        ok.close();

        // Incomplete identity is refused before the server sees a contract.
        Fixture incomplete = new Fixture("engine-1", "engine-1", true);
        HostIdentity partial = HostIdentity.builder("com.android.chrome", "159.0.8154.58", 1L)
                .processAbi("arm64-v8a").build();
        boolean refused = false;
        try {
            incomplete.client.startClient(partial, Collections.<String>emptyList());
        } catch (IpcException e) {
            refused = e.code == IpcException.Code.INVALID_ARGUMENT;
        }
        check(refused, "incomplete identity refused locally");
        incomplete.close();
    }

    private static void ipcRequestTests() throws Exception {
        Fixture reverse = new Fixture("engine-1", "engine-1", true);
        Map<String, Object> projected = HostFrameIpcFixture.snapshot();
        reverse.client.allowHostRequest(CapabilityIds.HOST_TAB_SNAPSHOT,
                (method, params, token) -> {
                    if (params.isEmpty()) return Collections.singletonMap("operation", "read");
                    if (!params.equals(Map.of("framesFor", 46L, "frameProcesses", true))) {
                        throw new IpcException(IpcException.Code.INVALID_ARGUMENT, "frame contract");
                    }
                    return projected;
                });
        reverse.client.allowHostRequest(CapabilityIds.HOST_EXTENSION_TAB_CREATE,
                (method, params, token) -> Collections.singletonMap("operation", "create"));
        try {
            reverse.client.allowHostRequest(CapabilityIds.HOST_TAB_SNAPSHOT,
                    (method, params, token) -> Collections.emptyMap());
            throw new AssertionError("duplicate handler accepted");
        } catch (IllegalStateException expected) {}
        reverse.shake(completeIdentity("engine-1"));
        try {
            reverse.client.allowHostRequest("other",
                    (method, params, token) -> Collections.emptyMap());
            throw new AssertionError("handler registration after handshake");
        } catch (IllegalStateException expected) {}
        for (String method : new String[] { CapabilityIds.HOST_TAB_SNAPSHOT,
                CapabilityIds.HOST_EXTENSION_TAB_CREATE, "other" }) {
            AtomicReference<Object> answer = new AtomicReference<>();
            reverse.server.request(method, Collections.emptyMap(), 2000, new IpcPeer.Callback() {
                @Override public void onResponse(Map<String, Object> result) {
                    answer.set(result.get("operation"));
                }
                @Override public void onFailure(IpcException error) {
                    answer.set(error.code);
                }
            });
            reverse.server.flushOutbound(2000);
            deliver(reverse.serverTransport, reverse.client);
            reverse.client.flushOutbound(2000);
            deliver(reverse.clientTransport, reverse.server);
            Object expected = "other".equals(method) ? IpcException.Code.UNKNOWN_METHOD
                    : CapabilityIds.HOST_TAB_SNAPSHOT.equals(method) ? "read" : "create";
            eq(expected, answer.get(), "only the correct explicit host handler is callable");
        }
        for (boolean negotiated : List.of(false, true)) {
            AtomicReference<Object> reply = new AtomicReference<>();
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("framesFor", 46);
            if (negotiated) request.put("frameProcesses", true);
            reverse.server.request(CapabilityIds.HOST_TAB_SNAPSHOT, request, 2000,
                    new IpcPeer.Callback() {
                        @Override public void onResponse(Map<String, Object> value) { reply.set(value); }
                        @Override public void onFailure(IpcException error) { reply.set(error.code); }
                    });
            reverse.server.flushOutbound(2000);
            deliver(reverse.serverTransport, reverse.client);
            reverse.client.flushOutbound(2000);
            deliver(reverse.clientTransport, reverse.server);
            if (!negotiated) {
                eq(IpcException.Code.INVALID_ARGUMENT, reply.get(), "no legacy renderer substitution");
                continue;
            }
            check(!Json.write(reply.get()).contains("private-"), "debugger tokens stay in Chrome");
            Map<?, ?> tab = (Map<?, ?>) ((List<?>) ((Map<?, ?>) reply.get()).get("tabs")).get(0);
            List<?> children = (List<?>) tab.get("children");
            Map<?, ?> child = (Map<?, ?>) children.get(0);
            Map<?, ?> inner = (Map<?, ?>) children.get(1);
            eq(8L, tab.get("processId"), "primary renderer on wire");
            eq(27L, child.get("processId"), "remote renderer on wire");
            eq(27L, inner.get("processId"), "remote local descendant renderer on wire");
            eq(child.get("id"), inner.get("parent"), "parent edge on wire");
            check(!child.get("document").equals(inner.get("document")), "distinct child documents");
        }
        reverse.close();
        Fixture fixture = new Fixture("engine-1", "engine-1", true);
        final AtomicReference<Map<String, Object>> response = new AtomicReference<>();
        final AtomicReference<String> error = new AtomicReference<>();
        fixture.server.setHandler(new IpcPeer.Handler() {
            @Override
            public Map<String, Object> handle(String method, Map<String, Object> params,
                                              IpcPeer.CancelToken token) throws IpcException {
                if ("engine.content.exchange".equals(method)) return params;
                if ("echo".equals(method)) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("method", method);
                    out.put("value", params.get("value"));
                    return out;
                }
                throw new IpcException(IpcException.Code.UNKNOWN_METHOD, "no " + method);
            }
        });
        fixture.shake(completeIdentity("engine-1"));

        var update = HostFrameIpcFixture.scriptUpdate();
        fixture.client.request("engine.content.exchange", update, 2000, new IpcPeer.Callback() {
            @Override public void onResponse(Map<String, Object> result) { response.set(result); }
            @Override public void onFailure(IpcException failure) { error.set(failure.code.name()); }
        });
        fixture.client.flushOutbound(2000);
        deliver(fixture.clientTransport, fixture.server);
        fixture.server.flushOutbound(2000);
        deliver(fixture.serverTransport, fixture.client);
        eq(Json.parse(Json.write(update)), response.get(), "child script tree on authenticated wire");
        check(!Json.write(response.get()).contains("private-"), "execution proof stays in Chrome");
        response.set(null);
        fixture.client.request("echo", Collections.<String, Object>singletonMap(
                "value", "x"), 2000, new IpcPeer.Callback() {
            @Override
            public void onResponse(Map<String, Object> result) {
                response.set(result);
            }

            @Override
            public void onFailure(IpcException failure) {
                error.set(failure.code.name());
            }
        });
        fixture.client.flushOutbound(2000);
        deliver(fixture.clientTransport, fixture.server);
        fixture.server.flushOutbound(2000);
        deliver(fixture.serverTransport, fixture.client);
        eq("echo", response.get() == null ? null : response.get().get("method"),
                "request/response round trip");
        eq("x", response.get() == null ? null : response.get().get("value"),
                "params round trip");

        // Unknown method comes back as a typed error.
        response.set(null);
        fixture.client.request("missing", Collections.<String, Object>emptyMap(), 2000,
                new IpcPeer.Callback() {
                    @Override
                    public void onResponse(Map<String, Object> result) {
                        response.set(result);
                    }

                    @Override
                    public void onFailure(IpcException failure) {
                        error.set(failure.code.name());
                    }
                });
        fixture.client.flushOutbound(2000);
        deliver(fixture.clientTransport, fixture.server);
        fixture.server.flushOutbound(2000);
        deliver(fixture.serverTransport, fixture.client);
        eq("UNKNOWN_METHOD", error.get(), "unknown method typed");

        // Events require an explicit subscription.
        fixture.server.setSubscriptionPolicy(new IpcPeer.SubscriptionPolicy() {
            @Override
            public boolean canSubscribe(String event) {
                return "tabs.created".equals(event);
            }
        });
        final AtomicReference<Map<String, Object>> event = new AtomicReference<>();
        final CountDownLatch eventLatch = new CountDownLatch(1);
        fixture.client.subscribe("tabs.created", new IpcPeer.EventListener() {
            @Override
            public void onEvent(String name, Map<String, Object> data) {
                event.set(data);
                eventLatch.countDown();
            }
        });
        fixture.client.flushOutbound(2000);
        deliver(fixture.clientTransport, fixture.server);
        fixture.server.flushOutbound(2000);
        deliver(fixture.serverTransport, fixture.client);
        check(fixture.server.publishEvent("tabs.created", Collections.<String, Object>singletonMap(
                "tab", Long.valueOf(1))), "subscribed event published");
        check(!fixture.server.publishEvent("tabs.removed", Collections.<String, Object>emptyMap()),
                "unsubscribed event not published");
        fixture.server.flushOutbound(2000);
        deliver(fixture.serverTransport, fixture.client);
        check(eventLatch.await(2, TimeUnit.SECONDS), "event delivered");
        eq(Long.valueOf(1), event.get().get("tab"), "event payload");

        fixture.close();
    }

    private static void ipcFailureTests() throws Exception {
        Fixture fixture = new Fixture("engine-1", "engine-1", true);
        final CountDownLatch handlerRunning = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        fixture.server.setHandler(new IpcPeer.Handler() {
            @Override
            public Map<String, Object> handle(String method, Map<String, Object> params,
                                              IpcPeer.CancelToken token) {
                handlerRunning.countDown();
                try {
                    release.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                return Collections.<String, Object>emptyMap();
            }
        });
        fixture.server.setDispatchExecutor(new java.util.concurrent.Executor() {
            @Override
            public void execute(Runnable command) {
                new Thread(command, "test-handler").start();
            }
        });
        fixture.shake(completeIdentity("engine-1"));

        // Inbound concurrency bound: the second request is refused while the
        // first handler is still running.
        fixture.server.setMaxConcurrentInbound(1);
        fixture.client.request("slow", Collections.<String, Object>emptyMap(), 0,
                new IpcPeer.Callback() {
            @Override public void onResponse(Map<String, Object> result) { }
            @Override public void onFailure(IpcException failure) { }
        });
        fixture.client.flushOutbound(2000);
        deliver(fixture.clientTransport, fixture.server);
        check(handlerRunning.await(2, TimeUnit.SECONDS), "handler started");

        final AtomicReference<String> secondError = new AtomicReference<>();
        fixture.client.request("slow", Collections.<String, Object>emptyMap(), 0,
                new IpcPeer.Callback() {
            @Override public void onResponse(Map<String, Object> result) { }
            @Override public void onFailure(IpcException failure) {
                secondError.set(failure.code.name());
            }
        });
        fixture.client.flushOutbound(2000);
        deliver(fixture.clientTransport, fixture.server);
        fixture.server.flushOutbound(2000);
        deliver(fixture.serverTransport, fixture.client);
        eq("BACKPRESSURE", secondError.get(), "inbound concurrency bound");
        release.countDown();

        // Client-side outstanding-request bound.
        Fixture bound = new Fixture("engine-1", "engine-1", true);
        bound.shake(completeIdentity("engine-1"));
        bound.client.setMaxOutstandingRequests(1);
        bound.client.request("pending", Collections.<String, Object>emptyMap(), 0,
                new IpcPeer.Callback() {
            @Override public void onResponse(Map<String, Object> result) { }
            @Override public void onFailure(IpcException failure) { }
        });
        boolean refused = false;
        try {
            bound.client.request("pending", Collections.<String, Object>emptyMap(), 0,
                    new IpcPeer.Callback() {
                @Override public void onResponse(Map<String, Object> result) { }
                @Override public void onFailure(IpcException failure) { }
            });
        } catch (IpcException e) {
            refused = e.code == IpcException.Code.BACKPRESSURE;
        }
        check(refused, "outstanding request bound");

        // Timeout on a fake scheduler: pending is removed and CANCEL is sent.
        FakeScheduler fake = new FakeScheduler();
        MemTransport ct = new MemTransport();
        MemTransport st = new MemTransport();
        IpcPeer client = new IpcPeer(IpcPeer.Role.CLIENT, ct, "engine-1", 1, fake);
        IpcPeer server = new IpcPeer(IpcPeer.Role.SERVER, st, "engine-1", 1, fake);
        server.setAuthenticator(new IpcPeer.Authenticator() {
            @Override
            public Decision authenticate(Map<String, Object> hello) {
                return Decision.allow("test");
            }
        });
        server.setHandler(new IpcPeer.Handler() {
            @Override
            public Map<String, Object> handle(String method, Map<String, Object> params,
                                              IpcPeer.CancelToken token) {
                return null;
            }
        });
        server.startServer();
        final CountDownLatch handshaken = new CountDownLatch(1);
        client.setHandshakeListener(new IpcPeer.HandshakeListener() {
            @Override
            public void onHandshakeComplete(String sessionId, long generation,
                                            Map<String, String> caps) {
                handshaken.countDown();
            }

            @Override
            public void onHandshakeFailed(IpcException error) {
                handshaken.countDown();
            }
        });
        client.startClient(completeIdentity("engine-1"), Collections.<String>emptyList());
        client.flushOutbound(2000);
        deliver(ct, server);
        server.flushOutbound(2000);
        deliver(st, client);
        check(handshaken.await(2, TimeUnit.SECONDS), "fake-scheduler handshake");

        final AtomicReference<String> timeoutError = new AtomicReference<>();
        client.request("never", Collections.<String, Object>emptyMap(), 50,
                new IpcPeer.Callback() {
            @Override public void onResponse(Map<String, Object> result) { }
            @Override public void onFailure(IpcException failure) {
                timeoutError.set(failure.code.name());
            }
        });
        fake.runAll();
        client.flushOutbound(2000);
        eq("TIMEOUT", timeoutError.get(), "request timeout");
        boolean cancelSent = false;
        for (byte[] bytes : ct.drain()) {
            try {
                if (Wire.decode(bytes).type == Wire.Type.CANCEL) {
                    cancelSent = true;
                }
            } catch (IpcException ignored) {
            }
        }
        check(cancelSent, "timeout emits CANCEL");
        client.close("done");
        server.close("done");
        fixture.close();
        bound.close();
    }

    private static void ipcResumeTests() throws Exception {
        IpcPeer.MemoryResumeStore store = new IpcPeer.MemoryResumeStore();
        HostIdentity identity = completeIdentity("engine-1");

        Fixture first = new Fixture("engine-1", "engine-1", true);
        first.server.setResumeStore(store);
        first.shake(identity);
        String token = first.client.resumeToken();
        String session = first.client.sessionId();
        check(!token.isEmpty(), "resume token issued");
        first.close();

        Fixture second = new Fixture("engine-1", "engine-1", true);
        second.server.setResumeStore(store);
        second.client.setResumeToken(token);
        second.shake(identity);
        eq(session, second.client.sessionId(), "resume keeps session id");
        second.close();
    }

    private static final class FakeScheduler implements IpcScheduler {
        private final List<Task> tasks = new ArrayList<>();

        private static final class Task {
            final Runnable runnable;
            final AtomicBoolean cancelled = new AtomicBoolean();

            Task(Runnable runnable) {
                this.runnable = runnable;
            }
        }

        @Override
        public Cancelable schedule(Runnable task, long delayMs) {
            final Task t = new Task(task);
            tasks.add(t);
            return new Cancelable() {
                @Override
                public void cancel() {
                    t.cancelled.set(true);
                }
            };
        }

        @Override
        public void shutdown() { }

        public void runAll() {
            for (Task t : tasks) {
                if (!t.cancelled.get()) {
                    t.runnable.run();
                }
            }
            tasks.clear();
        }
    }
}
