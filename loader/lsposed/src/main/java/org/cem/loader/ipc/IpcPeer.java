// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ipc;

import org.cem.loader.capability.HostIdentity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Versioned request/response + event protocol between the official Chrome
 * loader and the independent engine host.
 *
 * <p>Both ends run this class. The wire is {@link Wire}; the payload of every
 * frame is JSON. The peer refuses to operate before a successful handshake and
 * refuses a handshake whose protocol, engine build or host identity is not the
 * expected one. It never authenticates a peer from a self-declared package
 * name: {@link Authenticator} is supplied by a transport that can name the
 * caller (Binder calling UID), and a server without an authenticator denies
 * every connection.
 *
 * <p>Bounded on every axis:
 *
 * <ul>
 *   <li>frame payload &lt;= {@link Wire#MAX_PAYLOAD};
 *   <li>outstanding client requests &lt;= {@code maxOutstandingRequests};
 *   <li>concurrent server handlers &lt;= {@code maxConcurrentInbound};
 *   <li>server request rate &lt;= {@code maxRequestsPerSecond};
 *   <li>subscriptions must be authorized by {@link SubscriptionPolicy}.
 * </ul>
 *
 * <p>Failure semantics: a timeout removes the pending request, sends CANCEL and
 * reports TIMEOUT; a closed transport fails every pending request with
 * PEER_DIED; a malformed frame fails the connection with a typed ERROR and no
 * partial application.
 */
public final class IpcPeer {

    public enum Role { CLIENT, SERVER }

    private enum State { NEW, AWAITING_HELLO, AWAITING_ACK, ACTIVE, CLOSED }

    // ------------------------------------------------------------------
    // Collaborators
    // ------------------------------------------------------------------

    public interface Callback {
        void onResponse(Map<String, Object> result);

        void onFailure(IpcException error);
    }

    public interface EventListener {
        void onEvent(String event, Map<String, Object> data);
    }

    public interface HandshakeListener {
        void onHandshakeComplete(String sessionId, long generation,
                                 Map<String, String> engineCapabilities);

        void onHandshakeFailed(IpcException error);
    }

    /** Names the peer from transport credentials; default DENY when absent. */
    public interface Authenticator {
        final class Decision {
            public final boolean allowed;
            public final String peerLabel;
            public final String reason;

            private Decision(boolean allowed, String peerLabel, String reason) {
                this.allowed = allowed;
                this.peerLabel = peerLabel;
                this.reason = reason;
            }

            public static Decision allow(String peerLabel) {
                return new Decision(true, peerLabel, "");
            }

            public static Decision deny(String reason) {
                return new Decision(false, "", reason);
            }
        }

        /** @param hello the complete HELLO map, including the claimed identity */
        Decision authenticate(Map<String, Object> hello);
    }

    /** Server-side method implementation. */
    public interface Handler {
        /**
         * @param token cancellation state; the handler must stop when true
         * @return a JSON-encodable map (null is treated as an empty map)
         */
        Map<String, Object> handle(String method, Map<String, Object> params, CancelToken token)
                throws IpcException;
    }

    /**
     * Notified once when the association ends, from either side. The owner
     * uses this to invalidate derived state and reconnect; without it a peer
     * that died after the handshake looks identical to a live one until the
     * next request times out.
     */
    public interface ClosedListener {
        void onClosed(String reason);
    }

    public interface CancelToken {
        boolean isCancelled();
    }

    /** Which events a given client may subscribe to; default deny. */
    public interface SubscriptionPolicy {
        boolean canSubscribe(String event);
    }

    /** Supplies the engine's capability snapshot for the HELLO_ACK. */
    public interface CapabilitiesSupplier {
        List<Map<String, Object>> capabilities();
    }

    // ------------------------------------------------------------------
    // Configuration
    // ------------------------------------------------------------------

    private final Role role;
    private final IpcTransport transport;
    private final String engineBuildId;
    private final IpcScheduler scheduler;
    private final int expectedProtocolVersion;

    private int maxOutstandingRequests = 32;
    private int maxConcurrentInbound = 8;
    private int maxRequestsPerSecond = 200;
    private long handshakeTimeoutMs = 10000;

    private Authenticator authenticator;
    private Handler handler;
    private final Map<String, Handler> hostHandlers = new HashMap<>();
    private SubscriptionPolicy subscriptionPolicy;
    private CapabilitiesSupplier capabilitiesSupplier;
    private Executor dispatchExecutor = new Executor() {
        @Override
        public void execute(Runnable command) {
            command.run();
        }
    };
    private HandshakeListener handshakeListener;
    private ClosedListener closedListener;
    private boolean closedNotified;

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------

    private static final String IPC_TAG = "CEMIPC";

    /**
     * Diagnostic logcat sink resolved reflectively.
     *
     * <p>The same source is compiled by plain-javac unit tests, whose
     * classpath has no Android classes at all, so android.util.Log cannot be
     * referenced at compile time. On Android the lookup succeeds once and the
     * method is cached; on the JVM it resolves to null and logging is a no-op.
     * Logging must never take down a protocol path.
     */
    private static final java.lang.reflect.Method LOG_INFO =
            androidLogMethod("i");
    private static final java.lang.reflect.Method LOG_WARN =
            androidLogMethod("w");

    private static java.lang.reflect.Method androidLogMethod(String name) {
        try {
            return Class.forName("android.util.Log")
                    .getMethod(name, String.class, String.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void logInfo(String message) {
        invokeLog(LOG_INFO, message);
    }

    private static void logWarn(String message) {
        invokeLog(LOG_WARN, message);
    }

    private static void invokeLog(java.lang.reflect.Method method, String message) {
        if (method == null) {
            return;
        }
        try {
            method.invoke(null, IPC_TAG, message);
        } catch (Throwable ignored) {
            // Logging is diagnostic only.
        }
    }

    private final Object lock = new Object();

    /**
     * Outbound frames waiting for the connection's single writer thread.
     *
     * <p>{@link IpcTransport#send} is a synchronous Binder transaction against
     * another process. Calling it while holding {@link #lock} let one slow
     * frame block every inbound frame (the delivery path needs the same lock),
     * which deadlocked the whole association: the engine host waited for a
     * client callback while holding its own lock, and the client waited for
     * the engine's binder thread while holding its lock. The queue is ordered
     * here and the writer performs the transaction with no lock held.
     */
    private final ArrayDeque<byte[]> outbound = new ArrayDeque<>();
    private final Object outboundLock = new Object();
    private Thread outboundWriter;
    private boolean outboundStopped;
    private boolean outboundBusy;
    private long outboundDropped;
    private static final int MAX_OUTBOUND_FRAMES = 1024;

    private State state = State.NEW;
    private String sessionId = "";
    private long generation;
    private String resumeToken = "";
    private Map<String, String> peerCapabilities = new LinkedHashMap<>();
    private Map<String, Object> peerIdentity = new LinkedHashMap<>();

    private final AtomicLong nextRequestId = new AtomicLong(1);
    private final Map<Long, Pending> pending = new HashMap<>();
    private final Map<Long, Boolean> cancelledInbound = new HashMap<>();
    /**
     * Handles of requests currently being served. A CANCEL frame must flip the
     * same token the handler is observing, not only suppress the response: a
     * long-running runtime call has to be able to stop early. Guarded by
     * {@link #lock}.
     */
    private final Map<Long, CancelFlag> inboundCancels = new HashMap<>();
    private final Set<String> subscriptions = new HashSet<>();
    private final Map<String, EventListener> eventListeners = new HashMap<>();

    private final AtomicLong inboundActive = new AtomicLong();
    private long rateWindowStartMs;
    private int rateWindowCount;
    /**
     * Extension tab events travel as requests through
     * {@code engine.event.broadcast}. They get their own window so a burst of
     * tab lifecycle events (session restore with many tabs) can never starve
     * control requests such as opening the management page. Both budgets stay
     * bounded.
     */
    private int eventWindowCount;
    private int maxEventRequestsPerSecond = 400;
    private IpcScheduler.Cancelable handshakeTimeout;

    /**
     * Server-side resume state. The engine host supplies one store shared by
     * every binder connection, so a reconnect after a client death can resume
     * the same session instead of silently starting a new one.
     */
    private ResumeStore resumeStore = new MemoryResumeStore();

    private static final class Pending {
        final Callback callback;
        final IpcScheduler.Cancelable timeout;
        final String method;

        Pending(Callback callback, IpcScheduler.Cancelable timeout, String method) {
            this.callback = callback;
            this.timeout = timeout;
            this.method = method;
        }
    }

    /** Immutable resume record; expires so an old client cannot resurrect forever. */
    public static final class ResumeRecord {
        public final Map<String, Object> identity;
        public final String sessionId;
        public final long generation;
        public final long expiresAtMs;

        public ResumeRecord(Map<String, Object> identity, String sessionId, long generation,
                            long expiresAtMs) {
            this.identity = identity;
            this.sessionId = sessionId;
            this.generation = generation;
            this.expiresAtMs = expiresAtMs;
        }

        public boolean isValidFor(Map<String, Object> candidate, long nowMs) {
            return expiresAtMs > nowMs && identity.equals(candidate);
        }
    }

    public interface ResumeStore {
        void save(String token, ResumeRecord record);

        /** Removes and returns the record, or null when unknown/expired. */
        ResumeRecord take(String token);
    }

    /** In-memory store bounded to the current process lifetime. */
    public static final class MemoryResumeStore implements ResumeStore {
        private final Map<String, ResumeRecord> records = new HashMap<>();

        @Override
        public synchronized void save(String token, ResumeRecord record) {
            long now = System.currentTimeMillis();
            java.util.Iterator<Map.Entry<String, ResumeRecord>> it =
                    records.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getValue().expiresAtMs <= now) {
                    it.remove();
                }
            }
            records.put(token, record);
        }

        @Override
        public synchronized ResumeRecord take(String token) {
            ResumeRecord record = records.remove(token);
            return record != null && record.expiresAtMs > System.currentTimeMillis()
                    ? record : null;
        }
    }

    public IpcPeer(Role role, IpcTransport transport, String engineBuildId,
                   int expectedProtocolVersion, IpcScheduler scheduler) {
        if (role == null || transport == null || engineBuildId == null
                || engineBuildId.isEmpty()) {
            throw new IllegalArgumentException("peer needs role, transport and engine build id");
        }
        this.role = role;
        this.transport = transport;
        this.engineBuildId = engineBuildId;
        this.expectedProtocolVersion = expectedProtocolVersion;
        this.scheduler = scheduler == null ? new IpcScheduler.Default() : scheduler;
    }

    public IpcPeer setMaxOutstandingRequests(int value) {
        this.maxOutstandingRequests = Math.max(1, value);
        return this;
    }

    public IpcPeer setMaxConcurrentInbound(int value) {
        this.maxConcurrentInbound = Math.max(1, value);
        return this;
    }

    public IpcPeer setMaxRequestsPerSecond(int value) {
        this.maxRequestsPerSecond = Math.max(1, value);
        return this;
    }

    public IpcPeer setHandshakeTimeoutMs(long value) {
        this.handshakeTimeoutMs = Math.max(1, value);
        return this;
    }

    public IpcPeer setAuthenticator(Authenticator value) {
        this.authenticator = value;
        return this;
    }

    /** Only explicitly registered methods may run on the host, sealed at handshake. */
    public IpcPeer allowHostRequest(String method, Handler value) {
        synchronized (lock) {
            if (role != Role.CLIENT || state != State.NEW || hostHandlers.containsKey(method) || method == null
                    || method.isEmpty() || value == null) {
                throw new IllegalStateException("invalid host request registration");
            }
            hostHandlers.put(method, value);
        }
        return this;
    }

    public IpcPeer setHandler(Handler value) {
        this.handler = value;
        return this;
    }

    public IpcPeer setSubscriptionPolicy(SubscriptionPolicy value) {
        this.subscriptionPolicy = value;
        return this;
    }

    public IpcPeer setCapabilitiesSupplier(CapabilitiesSupplier value) {
        this.capabilitiesSupplier = value;
        return this;
    }

    public IpcPeer setDispatchExecutor(Executor value) {
        this.dispatchExecutor = value == null ? new Executor() {
            @Override
            public void execute(Runnable command) {
                command.run();
            }
        } : value;
        return this;
    }

    /** Restores the token from a previous connection before startClient(). */
    public IpcPeer setResumeToken(String token) {
        synchronized (lock) {
            this.resumeToken = token == null ? "" : token;
        }
        return this;
    }

    public IpcPeer setResumeStore(ResumeStore value) {
        this.resumeStore = value == null ? new MemoryResumeStore() : value;
        return this;
    }

    public IpcPeer setHandshakeListener(HandshakeListener value) {
        this.handshakeListener = value;
        return this;
    }

    /**
     * Installs the closed notification. It fires once, after the state has
     * become CLOSED, outside the state lock, so the listener may close other
     * resources or reconnect without deadlocking the peer.
     */
    public IpcPeer setClosedListener(ClosedListener value) {
        this.closedListener = value;
        return this;
    }

    // ------------------------------------------------------------------
    // Handshake
    // ------------------------------------------------------------------

    /** Server entry point: waits for a HELLO. */
    public void startServer() throws IpcException {
        synchronized (lock) {
            if (role != Role.SERVER) {
                throw new IpcException(IpcException.Code.INTERNAL, "not a server peer");
            }
            if (state != State.NEW) {
                throw new IpcException(IpcException.Code.INTERNAL, "already started");
            }
            state = State.AWAITING_HELLO;
        }
    }

    /**
     * Client entry point. Sends HELLO with the complete host identity.
     *
     * @param requiredCapabilities capability ids the caller cannot do without;
     *                             the server's status map is returned as-is, and
     *                             the caller decides what a missing one means.
     */
    public void startClient(HostIdentity identity, List<String> requiredCapabilities)
            throws IpcException {
        if (!identity.complete()) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "host identity is incomplete: " + identity.missingFields());
        }
        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("protocol", Long.valueOf(expectedProtocolVersion));
        hello.put("engine_build_id", engineBuildId);
        hello.put("host", identity.toJson());
        hello.put("required_capabilities", new ArrayList<Object>(requiredCapabilities));
        hello.put("nonce", UUID.randomUUID().toString());
        synchronized (lock) {
            if (role != Role.CLIENT || state != State.NEW) {
                throw new IpcException(IpcException.Code.INTERNAL, "already started");
            }
            if (!resumeToken.isEmpty()) {
                hello.put("resume_token", resumeToken);
            }
            state = State.AWAITING_ACK;
            handshakeTimeout = scheduler.schedule(new Runnable() {
                @Override
                public void run() {
                    IpcException timeout = new IpcException(IpcException.Code.TIMEOUT,
                            "handshake timed out");
                    failHandshake(timeout);
                }
            }, handshakeTimeoutMs);
            sendFrame(Wire.Type.HELLO, 0, hello);
        }
    }

    /** Client token for a reconnect; empty before the first handshake. */
    public String resumeToken() {
        synchronized (lock) {
            return resumeToken;
        }
    }

    public String sessionId() {
        synchronized (lock) {
            return sessionId;
        }
    }

    public long generation() {
        synchronized (lock) {
            return generation;
        }
    }

    public boolean isActive() {
        synchronized (lock) {
            return state == State.ACTIVE;
        }
    }

    /**
     * True once the association can never accept another frame. A transport
     * owner (the engine service) uses this to decide whether the binder it is
     * about to hand to a new client still has a live session to forward to.
     */
    public boolean isClosed() {
        synchronized (lock) {
            return state == State.CLOSED;
        }
    }

    public Map<String, String> peerCapabilities() {
        synchronized (lock) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(peerCapabilities));
        }
    }

    public Map<String, Object> peerIdentity() {
        synchronized (lock) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(peerIdentity));
        }
    }

    // ------------------------------------------------------------------
    // Frames in
    // ------------------------------------------------------------------

    /** Called by the transport's frame reader with one complete frame. */
    public void receive(byte[] raw) {
        Wire.Frame frame;
        try {
            frame = Wire.decode(raw);
        } catch (IpcException e) {
            protocolFailure(e);
            return;
        }
        try {
            handle(frame);
        } catch (IpcException e) {
            if (frame.requestId != 0) {
                sendError(frame.requestId, e);
            } else {
                protocolFailure(e);
            }
        } catch (Throwable t) {
            IpcException internal = new IpcException(IpcException.Code.INTERNAL,
                    t.getClass().getSimpleName()
                            + (t.getMessage() == null ? "" : ": " + t.getMessage()));
            if (frame.requestId != 0) {
                sendError(frame.requestId, internal);
            } else {
                protocolFailure(internal);
            }
        }
    }

    private void handle(Wire.Frame frame) throws IpcException {
        if (frame.protocolVersion != expectedProtocolVersion) {
            throw new IpcException(IpcException.Code.VERSION_MISMATCH,
                    "peer protocol " + frame.protocolVersion + " != "
                            + expectedProtocolVersion);
        }
        switch (frame.type) {
            case Wire.Type.HELLO:
                onHello(frame);
                return;
            case Wire.Type.HELLO_ACK:
                onHelloAck(frame);
                return;
            case Wire.Type.REQUEST:
                onRequest(frame);
                return;
            case Wire.Type.RESPONSE:
                onResponse(frame);
                return;
            case Wire.Type.EVENT:
                onEvent(frame);
                return;
            case Wire.Type.SUBSCRIBE:
                onSubscribe(frame);
                return;
            case Wire.Type.UNSUBSCRIBE:
                onUnsubscribe(frame);
                return;
            case Wire.Type.CANCEL:
                onCancel(frame);
                return;
            case Wire.Type.PING:
                synchronized (lock) {
                    sendFrame(Wire.Type.PONG, frame.requestId,
                            Collections.<String, Object>emptyMap());
                }
                return;
            case Wire.Type.PONG:
                return;
            case Wire.Type.ERROR:
                onError(frame);
                return;
            case Wire.Type.CLOSE:
                close("peer closed: " + frame.payloadText());
                return;
            default:
                throw new IpcException(IpcException.Code.PROTOCOL_MISMATCH,
                        "unexpected frame " + Wire.Type.name(frame.type));
        }
    }

    private void onHello(Wire.Frame frame) throws IpcException {
        synchronized (lock) {
            if (role != Role.SERVER || state != State.AWAITING_HELLO) {
                throw new IpcException(IpcException.Code.PROTOCOL_MISMATCH,
                        "HELLO is not valid in state " + state);
            }
        }
        Map<String, Object> hello = Json.parseObject(frame.payloadText());
        if (authenticator == null) {
            throw new IpcException(IpcException.Code.AUTH_DENIED,
                    "server has no authenticator; default deny");
        }
        Authenticator.Decision decision = authenticator.authenticate(hello);
        if (decision == null || !decision.allowed) {
            throw new IpcException(IpcException.Code.AUTH_DENIED,
                    decision == null ? "denied" : decision.reason);
        }
        if (!(hello.get("protocol") instanceof Number)
                || ((Number) hello.get("protocol")).intValue() != expectedProtocolVersion) {
            throw new IpcException(IpcException.Code.VERSION_MISMATCH,
                    "client protocol mismatch");
        }
        String clientEngine = hello.get("engine_build_id") instanceof String
                ? (String) hello.get("engine_build_id") : "";
        if (!engineBuildId.equals(clientEngine)) {
            throw new IpcException(IpcException.Code.BUILD_MISMATCH,
                    "engine build mismatch: client expects " + clientEngine
                            + ", server is " + engineBuildId);
        }
        Map<String, Object> identity = hello.get("host") instanceof Map
                ? mapOf(hello.get("host")) : null;
        if (!identityStructurallyComplete(identity)) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "host identity is incomplete");
        }

        String ackSession;
        long ackGeneration;
        String token = UUID.randomUUID().toString();
        String presentedToken = hello.get("resume_token") instanceof String
                ? (String) hello.get("resume_token") : "";
        ResumeRecord resumed = null;
        synchronized (lock) {
            if (!presentedToken.isEmpty()) {
                ResumeRecord candidate = resumeStore.take(presentedToken);
                if (candidate != null && candidate.isValidFor(identity,
                        System.currentTimeMillis())) {
                    resumed = candidate;
                }
            }
            if (resumed != null) {
                // Every resume is a new generation. A client that still holds
                // a response from the previous generation can tell it apart
                // from the connection it is now using; reusing the recorded
                // number would let an old frame masquerade as current.
                ackSession = resumed.sessionId;
                ackGeneration = resumed.generation + 1;
            } else {
                ackSession = UUID.randomUUID().toString();
                ackGeneration = 0;
            }
            Map<String, Object> ack = new LinkedHashMap<>();
            ack.put("protocol", Long.valueOf(expectedProtocolVersion));
            ack.put("engine_build_id", engineBuildId);
            ack.put("session_id", ackSession);
            ack.put("generation", Long.valueOf(ackGeneration));
            ack.put("resume_token", token);
            ack.put("capabilities", capabilitiesNow());
            ack.put("peer", decision.peerLabel);
            // Commit the session before the ACK leaves. A client may send its
            // first request the instant it decodes HELLO_ACK; sending first
            // left a window in which that request was answered with
            // NOT_HANDSHAKEN even though the handshake had completed.
            sessionId = ackSession;
            generation = ackGeneration;
            peerIdentity = identity;
            peerCapabilities = capabilityMap(ack.get("capabilities"));
            state = State.ACTIVE;
            resumeStore.save(token, new ResumeRecord(identity, ackSession, ackGeneration,
                    System.currentTimeMillis() + 24L * 60 * 60 * 1000));
            logInfo( "handshake committed thread="
                    + Thread.currentThread().getName() + " session=" + ackSession);
            sendFrame(Wire.Type.HELLO_ACK, 0, ack);
            logInfo( "HELLO_ACK sent thread="
                    + Thread.currentThread().getName());
        }
    }

    private void onHelloAck(Wire.Frame frame) throws IpcException {
        Map<String, Object> ack = Json.parseObject(frame.payloadText());
        String ackEngine = ack.get("engine_build_id") instanceof String
                ? (String) ack.get("engine_build_id") : "";
        if (!engineBuildId.equals(ackEngine)) {
            throw new IpcException(IpcException.Code.BUILD_MISMATCH,
                    "engine build mismatch: expected " + engineBuildId
                            + ", server is " + ackEngine);
        }
        String ackSession = ack.get("session_id") instanceof String
                ? (String) ack.get("session_id") : "";
        if (ackSession.isEmpty()) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "HELLO_ACK has no session id");
        }
        Map<String, String> caps = capabilityMap(ack.get("capabilities"));
        Map<String, Object> ackIdentity = ack.get("peer") instanceof Map
                ? mapOf(ack.get("peer")) : null;
        logInfo( "HELLO_ACK received thread="
                + Thread.currentThread().getName());
        synchronized (lock) {
            if (role != Role.CLIENT || state != State.AWAITING_ACK) {
                throw new IpcException(IpcException.Code.PROTOCOL_MISMATCH,
                        "HELLO_ACK is not valid in state " + state);
            }
            if (handshakeTimeout != null) {
                handshakeTimeout.cancel();
                handshakeTimeout = null;
            }
            sessionId = ackSession;
            generation = ack.get("generation") instanceof Number
                    ? ((Number) ack.get("generation")).longValue() : 0L;
            resumeToken = ack.get("resume_token") instanceof String
                    ? (String) ack.get("resume_token") : "";
            peerCapabilities = caps;
            if (ackIdentity != null) {
                peerIdentity = ackIdentity;
            }
            state = State.ACTIVE;
            logInfo( "client handshake active thread="
                    + Thread.currentThread().getName() + " session=" + ackSession);
        }
        if (handshakeListener != null) {
            handshakeListener.onHandshakeComplete(ackSession, generation, caps);
        }
    }

    private void onRequest(Wire.Frame frame) throws IpcException {
        synchronized (lock) {
            if (state != State.ACTIVE || (role != Role.SERVER && hostHandlers.isEmpty())) {
                logWarn( "request rejected thread="
                        + Thread.currentThread().getName() + " role=" + role
                        + " state=" + state);
                throw new IpcException(IpcException.Code.NOT_HANDSHAKEN,
                        "request before handshake");
            }
            if (role == Role.SERVER && handler == null) {
                throw new IpcException(IpcException.Code.UNKNOWN_METHOD,
                        "server has no handler");
            }
        }
        Map<String, Object> body = Json.parseObject(frame.payloadText());
        String method = body.get("method") instanceof String
                ? (String) body.get("method") : "";
        Map<String, Object> params = body.get("params") instanceof Map
                ? mapOf(body.get("params")) : Collections.<String, Object>emptyMap();
        final Handler dispatch = role == Role.CLIENT ? hostHandlers.get(method) : handler;
        if (dispatch == null) {
            sendError(frame.requestId, new IpcException(IpcException.Code.UNKNOWN_METHOD,
                    "host method not registered"));
            return;
        }
        if (method.isEmpty()) {
            sendError(frame.requestId, new IpcException(IpcException.Code.INVALID_ARGUMENT,
                    "request has no method"));
            return;
        }
        if (!rateAllowed(method)) {
            sendError(frame.requestId, new IpcException(IpcException.Code.RATE_LIMITED,
                    "request rate exceeded"));
            return;
        }
        if (inboundActive.get() >= maxConcurrentInbound) {
            sendError(frame.requestId, new IpcException(IpcException.Code.BACKPRESSURE,
                    "too many concurrent requests"));
            return;
        }
        final long requestId = frame.requestId;
        final CancelFlag cancel = new CancelFlag();
        synchronized (lock) {
            // Publish the token before the handler can run so a CANCEL that
            // races with dispatch always finds it.
            inboundCancels.put(requestId, cancel);
        }
        inboundActive.incrementAndGet();
        dispatchExecutor.execute(new Runnable() {
            @Override
            public void run() {
                Map<String, Object> result = null;
                IpcException failure = null;
                try {
                    result = dispatch.handle(method, params, cancel);
                } catch (IpcException e) {
                    failure = e;
                } catch (Throwable t) {
                    failure = new IpcException(IpcException.Code.INTERNAL,
                            t.getClass().getSimpleName());
                } finally {
                    inboundActive.decrementAndGet();
                }
                synchronized (lock) {
                    inboundCancels.remove(requestId);
                    Boolean wasCancelled = cancelledInbound.remove(requestId);
                    if (cancel.isCancelled() || wasCancelled != null) {
                        return;
                    }
                }
                if (failure != null) {
                    sendError(requestId, failure);
                } else {
                    Map<String, Object> response = new LinkedHashMap<>();
                    response.put("ok", Boolean.TRUE);
                    response.put("result", result == null
                            ? new LinkedHashMap<String, Object>() : result);
                    synchronized (lock) {
                        sendFrame(Wire.Type.RESPONSE, requestId, response);
                    }
                }
            }
        });
    }

    private void onResponse(Wire.Frame frame) {
        Map<String, Object> body;
        try {
            body = Json.parseObject(frame.payloadText());
        } catch (RuntimeException e) {
            protocolFailure(new IpcException(IpcException.Code.PROTOCOL_MISMATCH,
                    "invalid RESPONSE payload"));
            return;
        }
        Pending p;
        synchronized (lock) {
            p = pending.remove(frame.requestId);
        }
        if (p == null) {
            return;
        }
        if (p.timeout != null) {
            p.timeout.cancel();
        }
        if (Boolean.TRUE.equals(body.get("ok"))) {
            Map<String, Object> result = body.get("result") instanceof Map
                    ? mapOf(body.get("result")) : Collections.<String, Object>emptyMap();
            p.callback.onResponse(result);
        } else {
            p.callback.onFailure(new IpcException(
                    IpcException.Code.fromWire(number(body.get("code"), (int) IpcException
                            .Code.INTERNAL.wireCode)),
                    body.get("message") instanceof String
                            ? (String) body.get("message") : "remote failure"));
        }
    }

    private void onEvent(Wire.Frame frame) {
        Map<String, Object> body;
        try {
            body = Json.parseObject(frame.payloadText());
        } catch (RuntimeException e) {
            protocolFailure(new IpcException(IpcException.Code.PROTOCOL_MISMATCH,
                    "invalid EVENT payload"));
            return;
        }
        String event = body.get("event") instanceof String
                ? (String) body.get("event") : "";
        Map<String, Object> data = body.get("data") instanceof Map
                ? mapOf(body.get("data")) : Collections.<String, Object>emptyMap();
        EventListener listener;
        synchronized (lock) {
            listener = eventListeners.get(event);
        }
        if (listener != null) {
            listener.onEvent(event, data);
        }
    }

    private void onSubscribe(Wire.Frame frame) throws IpcException {
        Map<String, Object> body = Json.parseObject(frame.payloadText());
        String event = body.get("event") instanceof String
                ? (String) body.get("event") : "";
        if (state != State.ACTIVE) {
            throw new IpcException(IpcException.Code.NOT_HANDSHAKEN, "not active");
        }
        if (subscriptionPolicy == null || !subscriptionPolicy.canSubscribe(event)) {
            sendError(frame.requestId, new IpcException(IpcException.Code.AUTH_DENIED,
                    "subscription denied: " + event));
            return;
        }
        synchronized (lock) {
            subscriptions.add(event);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ok", Boolean.TRUE);
        response.put("result", new LinkedHashMap<String, Object>());
        synchronized (lock) {
            sendFrame(Wire.Type.RESPONSE, frame.requestId, response);
        }
    }

    private void onUnsubscribe(Wire.Frame frame) throws IpcException {
        Map<String, Object> body = Json.parseObject(frame.payloadText());
        String event = body.get("event") instanceof String
                ? (String) body.get("event") : "";
        synchronized (lock) {
            subscriptions.remove(event);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ok", Boolean.TRUE);
        response.put("result", new LinkedHashMap<String, Object>());
        synchronized (lock) {
            sendFrame(Wire.Type.RESPONSE, frame.requestId, response);
        }
    }

    private void onCancel(Wire.Frame frame) {
        synchronized (lock) {
            Pending p = pending.get(frame.requestId);
            if (p != null) {
                pending.remove(frame.requestId);
                p.timeout.cancel();
                p.callback.onFailure(new IpcException(IpcException.Code.CANCELLED,
                        "cancelled by local request"));
            }
            CancelFlag inbound = inboundCancels.get(frame.requestId);
            if (inbound != null) {
                // The remote peer withdrew the request. Make that observable
                // to the handler, which may be inside a long runtime call.
                inbound.cancel();
            }
            cancelledInbound.put(frame.requestId, Boolean.TRUE);
        }
    }

    private void onError(Wire.Frame frame) {
        Map<String, Object> body;
        try {
            body = Json.parseObject(frame.payloadText());
        } catch (RuntimeException e) {
            protocolFailure(new IpcException(IpcException.Code.PROTOCOL_MISMATCH,
                    "invalid ERROR payload"));
            return;
        }
        IpcException error = new IpcException(
                IpcException.Code.fromWire(number(body.get("code"),
                        (int) IpcException.Code.INTERNAL.wireCode)),
                body.get("message") instanceof String
                        ? (String) body.get("message") : "peer error");
        if (frame.requestId != 0) {
            Pending p;
            synchronized (lock) {
                p = pending.remove(frame.requestId);
            }
            if (p != null) {
                if (p.timeout != null) {
                    p.timeout.cancel();
                }
                p.callback.onFailure(error);
            }
            return;
        }
        // A connection-level error ends the association. The callback runs
        // outside the lock because it may call back into the peer.
        failHandshake(error);
        close(error.getMessage());
    }

    // ------------------------------------------------------------------
    // Frames out
    // ------------------------------------------------------------------

    public long request(String method, Map<String, Object> params, long timeoutMs,
                        final Callback callback) throws IpcException {
        if (method == null || method.isEmpty()) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT, "method is empty");
        }
        final long requestId;
        synchronized (lock) {
            requireActive();
            if (pending.size() >= maxOutstandingRequests) {
                throw new IpcException(IpcException.Code.BACKPRESSURE,
                        "outstanding requests " + pending.size() + " >= "
                                + maxOutstandingRequests);
            }
            requestId = nextRequestId.getAndIncrement();
            IpcScheduler.Cancelable timeout = null;
            if (timeoutMs > 0) {
                timeout = scheduler.schedule(new Runnable() {
                    @Override
                    public void run() {
                        onTimeout(requestId);
                    }
                }, timeoutMs);
            }
            pending.put(requestId, new Pending(callback, timeout, method));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("method", method);
            body.put("params", params == null
                    ? new LinkedHashMap<String, Object>() : params);
            logInfo( "request " + method + " id=" + requestId + " thread="
                    + Thread.currentThread().getName() + " state=" + state);
            sendFrame(Wire.Type.REQUEST, requestId, body);
        }
        return requestId;
    }

    /** Blocking helper for tests and background code; never call on the UI thread. */
    public Map<String, Object> requestBlocking(String method, Map<String, Object> params,
                                               long timeoutMs) throws IpcException {
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        final Map<String, Object>[] result = new Map[]{null};
        final IpcException[] error = new IpcException[]{null};
        request(method, params, timeoutMs, new Callback() {
            @Override
            public void onResponse(Map<String, Object> value) {
                result[0] = value;
                latch.countDown();
            }

            @Override
            public void onFailure(IpcException failure) {
                error[0] = failure;
                latch.countDown();
            }
        });
        try {
            if (!latch.await(Math.max(1, timeoutMs + 1000),
                    java.util.concurrent.TimeUnit.MILLISECONDS)) {
                throw new IpcException(IpcException.Code.TIMEOUT, "blocking call timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IpcException(IpcException.Code.CANCELLED, "interrupted");
        }
        if (error[0] != null) {
            throw error[0];
        }
        return result[0];
    }

    public void cancel(long requestId) {
        synchronized (lock) {
            Pending p = pending.remove(requestId);
            if (p != null) {
                if (p.timeout != null) {
                    p.timeout.cancel();
                }
                p.callback.onFailure(new IpcException(IpcException.Code.CANCELLED,
                        "cancelled"));
            }
            sendFrame(Wire.Type.CANCEL, requestId,
                    Collections.<String, Object>emptyMap());
        }
    }

    /** Subscribes to one event; the callback is invoked on the reader thread. */
    public void subscribe(final String event, final EventListener listener)
            throws IpcException {
        if (event == null || event.isEmpty()) {
            throw new IpcException(IpcException.Code.INVALID_ARGUMENT, "event is empty");
        }
        synchronized (lock) {
            requireActive();
            eventListeners.put(event, listener);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("event", event);
            // Subscription is a request/response exchange so a denial is
            // observable; the listener is only installed after ACK.
            final long id = nextRequestId.getAndIncrement();
            IpcScheduler.Cancelable timeout = scheduler.schedule(new Runnable() {
                @Override
                public void run() {
                    onTimeout(id);
                }
            }, handshakeTimeoutMs);
            pending.put(id, new Pending(new Callback() {
                @Override
                public void onResponse(Map<String, Object> result) {
                }

                @Override
                public void onFailure(IpcException error) {
                    synchronized (lock) {
                        eventListeners.remove(event);
                    }
                }
            }, timeout, "subscribe:" + event));
            sendFrame(Wire.Type.SUBSCRIBE, id, body);
        }
    }

    /** Server side: emits one event to the connected client if subscribed. */
    public boolean publishEvent(String event, Map<String, Object> data) {
        synchronized (lock) {
            if (state != State.ACTIVE || !subscriptions.contains(event)) {
                return false;
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("event", event);
            body.put("data", data == null
                    ? new LinkedHashMap<String, Object>() : data);
            body.put("session_id", sessionId);
            body.put("generation", Long.valueOf(generation));
            sendFrame(Wire.Type.EVENT, 0, body);
            return true;
        }
    }

    private void sendError(long requestId, IpcException error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", Boolean.FALSE);
        body.put("code", Long.valueOf(error.code.wireCode));
        body.put("code_name", error.code.name());
        body.put("message", error.getMessage());
        body.put("retryable", Boolean.valueOf(error.retryable()));
        synchronized (lock) {
            sendFrame(Wire.Type.ERROR, requestId, body);
        }
    }

    private void sendFrame(int type, long requestId, Map<String, Object> body) {
        enqueueFrame(Wire.encodeJson(type, requestId, body));
    }

    /**
     * Queues one encoded frame; the writer thread performs the transport call.
     *
     * <p>Never blocks on the peer, so a caller that holds {@link #lock} cannot
     * stall the frame reader behind a slow synchronous transport. Order is the
     * enqueue order, which is the order the lock-holding callers produced.
     */
    private void enqueueFrame(byte[] frame) {
        synchronized (outboundLock) {
            if (outboundStopped) {
                return;
            }
            if (outbound.size() >= MAX_OUTBOUND_FRAMES) {
                outboundDropped++;
                if (outboundDropped == 1 || (outboundDropped & (outboundDropped - 1)) == 0) {
                    logWarn("outbound frame dropped: queue full ("
                            + MAX_OUTBOUND_FRAMES + "); dropped=" + outboundDropped);
                }
                return;
            }
            outbound.add(frame);
            if (outboundWriter == null) {
                Thread writer = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        drainOutbound();
                    }
                }, "cem-ipc-writer");
                writer.setDaemon(true);
                outboundWriter = writer;
                writer.start();
            }
            outboundLock.notifyAll();
        }
    }

    private void drainOutbound() {
        while (true) {
            byte[] frame;
            synchronized (outboundLock) {
                while (outbound.isEmpty() && !outboundStopped) {
                    try {
                        outboundLock.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (outboundStopped && outbound.isEmpty()) {
                    return;
                }
                frame = outbound.poll();
                outboundBusy = true;
            }
            try {
                transport.send(frame);
            } catch (IOException e) {
                synchronized (outboundLock) {
                    outboundBusy = false;
                    outboundLock.notifyAll();
                }
                stopOutboundWriter();
                onTransportClosed("send failed: " + e.getMessage());
                return;
            }
            synchronized (outboundLock) {
                outboundBusy = false;
                outboundLock.notifyAll();
            }
        }
    }

    /**
     * Waits until every queued frame has been handed to the transport.
     *
     * <p>Tests and acceptance probes use this to make frame order observable
     * after a call that only enqueues; production code never waits here.
     */
    public void flushOutbound(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(1, timeoutMs);
        synchronized (outboundLock) {
            while (!outboundStopped && (!outbound.isEmpty() || outboundBusy)) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return;
                }
                try {
                    outboundLock.wait(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** Stops the writer; queued frames that were not sent are discarded. */
    private void stopOutboundWriter() {
        synchronized (outboundLock) {
            outboundStopped = true;
            outbound.clear();
            outboundLock.notifyAll();
        }
    }

    /** Waits up to {@code timeoutMs} for the queue to drain; used by close. */
    private void awaitOutboundIdle(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (outboundLock) {
            while (!outbound.isEmpty()) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return;
                }
                try {
                    outboundLock.wait(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private List<Map<String, Object>> capabilitiesNow() {
        if (capabilitiesSupplier == null) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> caps = capabilitiesSupplier.capabilities();
        return caps == null ? new ArrayList<Map<String, Object>>() : caps;
    }

    // ------------------------------------------------------------------
    // Failure / lifetime
    // ------------------------------------------------------------------

    private void onTimeout(long requestId) {
        Pending p;
        synchronized (lock) {
            p = pending.remove(requestId);
            if (p != null) {
                sendFrame(Wire.Type.CANCEL, requestId,
                        Collections.<String, Object>emptyMap());
            }
        }
        if (p != null) {
            p.callback.onFailure(new IpcException(IpcException.Code.TIMEOUT,
                    "request " + p.method + " timed out"));
        }
    }

    private boolean rateAllowed(String method) {
        synchronized (lock) {
            long now = System.currentTimeMillis();
            if (now - rateWindowStartMs >= 1000) {
                rateWindowStartMs = now;
                rateWindowCount = 0;
                eventWindowCount = 0;
            }
            if (EVENT_BROADCAST_METHOD.equals(method)) {
                eventWindowCount++;
                return eventWindowCount <= maxEventRequestsPerSecond;
            }
            rateWindowCount++;
            return rateWindowCount <= maxRequestsPerSecond;
        }
    }

    /** The loader-to-engine request that carries one extension tab event. */
    private static final String EVENT_BROADCAST_METHOD = "engine.event.broadcast";

    private void failHandshake(IpcException error) {
        synchronized (lock) {
            if (handshakeTimeout != null) {
                handshakeTimeout.cancel();
                handshakeTimeout = null;
            }
        }
        if (handshakeListener != null) {
            handshakeListener.onHandshakeFailed(error);
        }
        close(error.getMessage());
    }

    private void protocolFailure(IpcException error) {
        sendError(0, error);
        close(error.getMessage());
    }

    private void requireActive() throws IpcException {
        if (state != State.ACTIVE) {
            throw new IpcException(IpcException.Code.NOT_HANDSHAKEN,
                    "peer is " + state);
        }
    }

    /** Called by the transport reader when the connection ends. */
    public void onTransportClosed(String reason) {
        List<Pending> failed = new ArrayList<>();
        synchronized (lock) {
            if (state == State.CLOSED) {
                return;
            }
            boolean wasHandshaking = state == State.AWAITING_HELLO
                    || state == State.AWAITING_ACK;
            state = State.CLOSED;
            failed.addAll(pending.values());
            pending.clear();
            if (handshakeTimeout != null) {
                handshakeTimeout.cancel();
                handshakeTimeout = null;
            }
            if (wasHandshaking && handshakeListener != null) {
                handshakeListener.onHandshakeFailed(new IpcException(
                        IpcException.Code.PEER_DIED,
                        reason == null ? "peer died during handshake" : reason));
            }
        }
        for (Pending p : failed) {
            if (p.timeout != null) {
                p.timeout.cancel();
            }
            p.callback.onFailure(new IpcException(IpcException.Code.PEER_DIED,
                    reason == null ? "peer died" : reason));
        }
        stopOutboundWriter();
        transport.close();
        notifyClosed(reason == null ? "peer died" : reason);
    }

    /** Closes the association; idempotent. */
    public void close(String reason) {
        List<Pending> failed = new ArrayList<>();
        byte[] closeFrame = null;
        synchronized (lock) {
            if (state == State.CLOSED) {
                return;
            }
            boolean wasActive = state == State.ACTIVE;
            state = State.CLOSED;
            failed.addAll(pending.values());
            pending.clear();
            if (handshakeTimeout != null) {
                handshakeTimeout.cancel();
                handshakeTimeout = null;
            }
            if (wasActive) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("reason", reason == null ? "" : reason);
                closeFrame = Wire.encodeJson(Wire.Type.CLOSE, 0, body);
            }
        }
        if (closeFrame != null) {
            enqueueFrame(closeFrame);
        }
        // Let the writer flush the frames that explain the close (an ERROR
        // queued before this call is the peer's only notice); an unresponsive
        // peer must not keep close() waiting.
        awaitOutboundIdle(500);
        stopOutboundWriter();
        transport.close();
        for (Pending p : failed) {
            if (p.timeout != null) {
                p.timeout.cancel();
            }
            p.callback.onFailure(new IpcException(IpcException.Code.PEER_DIED,
                    reason == null ? "closed" : reason));
        }
        notifyClosed(reason == null ? "closed" : reason);
    }

    /** Fires the closed listener exactly once, outside the state lock. */
    private void notifyClosed(String reason) {
        ClosedListener listener;
        synchronized (lock) {
            if (closedNotified) {
                return;
            }
            closedNotified = true;
            listener = closedListener;
        }
        if (listener != null) {
            listener.onClosed(reason);
        }
    }

    private static final class CancelFlag implements CancelToken {
        private final AtomicBoolean cancelled = new AtomicBoolean();

        void cancel() {
            cancelled.set(true);
        }

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object value) {
        if (!(value instanceof Map)) {
            return new LinkedHashMap<>();
        }
        return new LinkedHashMap<>((Map<String, Object>) value);
    }

    private static int number(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    /**
     * Re-derives completeness from the fields themselves. A peer that merely
     * sets {@code "complete": true} on an identity missing the signer or the
     * native build id is refused; the boolean is a convenience for readers,
     * never the authority.
     */
    private static boolean identityStructurallyComplete(Map<String, Object> identity) {
        if (identity == null) {
            return false;
        }
        String[] requiredStrings = {
                "package", "version", "process_abi", "signer_sha256",
                "base_apk_sha256", "native_build_id"
        };
        for (String key : requiredStrings) {
            Object value = identity.get(key);
            if (!(value instanceof String) || ((String) value).isEmpty()) {
                return false;
            }
        }
        Object versionCode = identity.get("version_code");
        if (!(versionCode instanceof Number) || ((Number) versionCode).longValue() <= 0) {
            return false;
        }
        Object providerSchema = identity.get("provider_schema_version");
        Object resolver = identity.get("resolver_version");
        if (!(providerSchema instanceof Number) || ((Number) providerSchema).intValue() <= 0
                || !(resolver instanceof Number) || ((Number) resolver).intValue() <= 0) {
            return false;
        }
        Object splits = identity.get("split_apk_sha256");
        if (splits != null && !(splits instanceof Map)) {
            return false;
        }
        if (splits instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) splits).entrySet()) {
                if (!(e.getKey() instanceof String) || ((String) e.getKey()).isEmpty()
                        || !(e.getValue() instanceof String)
                        || ((String) e.getValue()).isEmpty()) {
                    return false;
                }
            }
        }
        return true;
    }

    private static Map<String, String> capabilityMap(Object caps) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!(caps instanceof List)) {
            return out;
        }
        for (Object item : (List<?>) caps) {
            if (!(item instanceof Map)) {
                continue;
            }
            Map<?, ?> m = (Map<?, ?>) item;
            Object id = m.get("id");
            Object status = m.get("status");
            if (id instanceof String && status instanceof String) {
                out.put((String) id, (String) status);
            }
        }
        return out;
    }
}
