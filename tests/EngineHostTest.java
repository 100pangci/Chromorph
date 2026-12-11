// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.capability.HostIdentity;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.IpcTransport;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JVM test for the engine host's request routing and honesty about an absent
 * runtime.
 *
 * <p>It wires two real {@link IpcPeer}s together over a direct in-memory
 * transport: the same handshake, capability negotiation, request routing,
 * error codes and subscription policy the device runs, minus Binder and the
 * Android PackageManager (covered by the device run and by AuthPolicy's
 * explicit default-deny logic). The runtime is injected with a known reason
 * so the test asserts the exact statuses the service reports when it does not
 * embed the engine.
 *
 * <p>What it guards:
 *
 * <ul>
 *   <li>HELLO_ACK advertises engine.health/runtime_state as DEGRADED and every
 *       extension capability as UNSUPPORTED — never AVAILABLE;
 *   <li>engine.health reports {@code runtime_state=UNAVAILABLE} with the reason;
 *   <li>an extension request fails with NOT_AVAILABLE, not an empty success;
 *   <li>unknown methods are UNKNOWN_METHOD, subscriptions are denied.
 * </ul>
 */
public final class EngineHostTest {

    private static int assertions;
    private static int failures;

    public static void main(String[] args) {
        aclTests();
        hostTests();
        System.out.println(failures == 0 ? "OK (" + assertions + " assertions)"
                : failures + " failure(s) of " + assertions);
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static void aclTests() {
        byte[] certificate = new byte[]{1, 2, 3, 4};
        String digest = sha256Hex(certificate);
        try {
            ClientAcl acl = ClientAcl.parse(
                    "acl=1\n"
                            + "allow.1.package=com.android.chrome\n"
                            + "allow.1.signer_sha256=" + digest + "\n");
            check(acl.allows("com.android.chrome", certificate),
                    "ACL admits the listed package and signer");
            check(!acl.allows("com.android.chrome", new byte[]{9}),
                    "ACL denies a signer mismatch");
            check(!acl.allows("org.cem.loader", certificate),
                    "ACL denies an unlisted package");
            check(acl.lists("com.android.chrome")
                            && !acl.lists("org.cem.loader"),
                    "ACL reports listed packages");

            ClientAcl malformed = ClientAcl.parse(
                    "acl=1\nallow.1.package=com.android.chrome\n"
                            + "allow.1.signer_sha256=nothex\n");
            check(!malformed.allows("com.android.chrome", certificate),
                    "malformed ACL entry denies");
            ClientAcl noSchema = ClientAcl.parse(
                    "allow.1.package=com.android.chrome\n"
                            + "allow.1.signer_sha256=" + digest + "\n");
            check(!noSchema.allows("com.android.chrome", certificate),
                    "ACL without schema is denied");
        } catch (java.io.IOException e) {
            check(false, "ACL parse threw: " + e);
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(data);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void hostTests() {
        AbsentEngineRuntime runtime = AbsentEngineRuntime.withReason(
                "test: libcem_engine.so not bundled");
        Link serverLink = new Link();
        Link clientLink = new Link();

        IpcPeer server = new IpcPeer(IpcPeer.Role.SERVER, serverLink,
                EngineHostInfo.ENGINE_BUILD_ID, EngineHostInfo.PROTOCOL_VERSION, null)
                .setHandler(new EngineRequestHandler(runtime))
                .setCapabilitiesSupplier(new IpcPeer.CapabilitiesSupplier() {
                    @Override
                    public java.util.List<Map<String, Object>> capabilities() {
                        return runtime.capabilities();
                    }
                })
                .setAuthenticator(new IpcPeer.Authenticator() {
                    @Override
                    public Decision authenticate(Map<String, Object> hello) {
                        return Decision.allow("test-client");
                    }
                })
                .setSubscriptionPolicy(new IpcPeer.SubscriptionPolicy() {
                    @Override
                    public boolean canSubscribe(String event) {
                        return false;
                    }
                });
        final IpcPeer client = new IpcPeer(IpcPeer.Role.CLIENT, clientLink,
                EngineHostInfo.ENGINE_BUILD_ID, EngineHostInfo.PROTOCOL_VERSION, null);
        // The server's transport delivers to the client and vice versa.
        serverLink.target = client;
        clientLink.target = server;

        try {
            server.startServer();
            client.startClient(identity(), Collections.singletonList(
                    CapabilityIds.ENGINE_HEALTH));
        } catch (IpcException e) {
            check(false, "handshake should succeed: " + e.code + " " + e.getMessage());
            return;
        }

        // Frames are written by the peer's outbound thread, so the in-memory
        // link delivers the handshake a moment after startClient returns.
        long deadline = System.currentTimeMillis() + 5000;
        while (!client.isActive() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        check(client.isActive(), "handshake completed");

        Map<String, String> caps = client.peerCapabilities();
        check("DEGRADED".equals(caps.get(CapabilityIds.ENGINE_HEALTH)),
                "engine.health is DEGRADED when the runtime is absent");
        check("DEGRADED".equals(caps.get(CapabilityIds.ENGINE_RUNTIME_STATE)),
                "engine.runtime_state is DEGRADED");
        check("UNSUPPORTED".equals(caps.get(CapabilityIds.ENGINE_EXTENSION_LIST)),
                "extension list is UNSUPPORTED");
        check("UNSUPPORTED".equals(caps.get(CapabilityIds.ENGINE_DNR_EVALUATE)),
                "DNR evaluation is UNSUPPORTED");
        check(!caps.containsKey("webcontents.is_destroyed"),
                "engine host does not advertise host capabilities");

        try {
            Map<String, Object> health = client.requestBlocking(
                    CapabilityIds.ENGINE_HEALTH,
                    new LinkedHashMap<String, Object>(), 2000);
            check(Boolean.FALSE.equals(health.get("ok")),
                    "health is not ok when the runtime is absent");
            check("UNAVAILABLE".equals(health.get("runtime_state")),
                    "health reports runtime UNAVAILABLE");
            check(String.valueOf(health.get("reason")).contains("not bundled"),
                    "health carries the absence reason");
            check("reachable".equals(health.get("service")),
                    "health still reports the service reachable");
        } catch (IpcException e) {
            check(false, "engine.health should answer: " + e.code);
        }

        try {
            Map<String, Object> state = client.requestBlocking(
                    CapabilityIds.ENGINE_RUNTIME_STATE,
                    new LinkedHashMap<String, Object>(), 2000);
            check("UNAVAILABLE".equals(state.get("state")),
                    "runtime_state reports UNAVAILABLE");
            check(!String.valueOf(state.get("ladder")).contains("READY"),
                    "runtime ladder never claims READY");
        } catch (IpcException e) {
            check(false, "engine.runtime_state should answer: " + e.code);
        }

        try {
            Map<String, Object> listing = client.requestBlocking(
                    CapabilityIds.ENGINE_EXTENSION_LIST,
                    new LinkedHashMap<String, Object>(), 2000);
            check(false, "extension.list must fail, got " + listing);
        } catch (IpcException e) {
            check(e.code == IpcException.Code.NOT_AVAILABLE,
                    "extension.list fails NOT_AVAILABLE, got " + e.code);
        }

        try {
            client.requestBlocking("engine.nonexistent",
                    new LinkedHashMap<String, Object>(), 2000);
            check(false, "unknown engine method must fail");
        } catch (IpcException e) {
            check(e.code == IpcException.Code.NOT_AVAILABLE,
                    "unknown engine method is routed to the absent runtime: " + e.code);
        }

        try {
            client.requestBlocking("not.engine",
                    new LinkedHashMap<String, Object>(), 2000);
            check(false, "non-engine method must be refused");
        } catch (IpcException e) {
            check(e.code == IpcException.Code.UNKNOWN_METHOD,
                    "non-engine method is UNKNOWN_METHOD, got " + e.code);
        }

        // Denial is delivered as an ERROR frame and removes the listener. The
        // observable effect is that the server refuses to publish the event.
        try {
            client.subscribe("engine.event", new IpcPeer.EventListener() {
                @Override
                public void onEvent(String event, Map<String, Object> data) {
                }
            });
        } catch (IpcException e) {
            check(false, "subscribe should send the request: " + e.code);
        }
        check(!server.publishEvent("engine.event",
                        new LinkedHashMap<String, Object>()),
                "default-deny subscription never registers an event");

        client.close("test done");
        server.close("test done");
    }

    private static HostIdentity identity() {
        return HostIdentity.builder("com.android.chrome", "158.0.8127.107", 812710700L)
                .processAbi("arm64-v8a")
                .signer(repeat("a"))
                .baseApk(repeat("b"))
                .splitApk("split_chrome.apk", repeat("c"))
                .nativeBuildId("49099085ba0ec110")
                .providerSchemaVersion(1)
                .resolverVersion(1)
                .build();
    }

    private static String repeat(String s) {
        return new String(new char[64]).replace("\0", s);
    }

    private static void check(boolean condition, String what) {
        assertions++;
        if (!condition) {
            failures++;
            System.out.println("[FAIL] " + what);
        }
    }

    /**
     * Direct in-memory transport. Delivery is synchronous on the caller's
     * thread, which is legal for the protocol: {@code receive} is reentrant
     * and the peer uses its own lock.
     */
    private static final class Link implements IpcTransport {
        volatile IpcPeer target;
        private volatile boolean closed;

        @Override
        public void send(byte[] frame) throws IOException {
            IpcPeer peer = target;
            if (closed || peer == null) {
                throw new IOException("link closed");
            }
            peer.receive(frame);
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public String describe() {
            return "memory-link";
        }
    }
}