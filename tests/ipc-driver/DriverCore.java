// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.cem.ipcdriver;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.IBinder;
import android.util.Log;

import org.cem.loader.capability.HostIdentity;
import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;
import org.cem.loader.ipc.IpcScheduler;
import org.cem.loader.ipc.IpcTransport;
import org.cem.loader.ipc.Json;
import org.cem.loader.ipc.binder.BinderIpcTransport;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Positive IPC client used by the M3 acceptance run.
 *
 * <p>The driver is deliberately self-contained and non-interactive: the
 * fixture archive is compiled into the APK ({@link FixtureData}), both
 * activities are unexported, and no method, parameter or payload comes from
 * outside this process. It exists only to drive the real framed protocol
 * against the engine host in a scripted sequence; it cannot be used to load an
 * arbitrary extension.
 *
 * <p>Two phases, separated by a full engine-host process restart:
 *
 * <ul>
 *   <li>{@code install}: send {@code engine.extension.install} with the
 *       embedded zip, then get/list; the resulting id is saved for phase
 *       two;</li>
 *   <li>{@code manage}: disable/get/list, enable/get, reload/get/list,
 *       uninstall/get(NOT_FOUND)/list — all with the saved id, so the
 *       extension must have been restored from the engine profile's
 *       prefs.</li>
 * </ul>
 *
 * <p>The client speaks the real framed protocol through the loader's own
 * {@link IpcPeer} and {@link BinderIpcTransport}; only the identity claims
 * this app (its own package, signer and APK hash). The engine authenticates
 * the caller from the Binder UID against its ACL, and the sequence is only
 * possible when this test app is listed there in the acceptance build.
 */
final class DriverCore {

    private static final String TAG = "CEMDRIVER";
    private static final String ACTION = "org.cem.enginehost.IPC";
    private static final String ENGINE_PACKAGE = "org.cem.enginehost";
    private static final String ENGINE_BUILD_ID = "cem-enginehost-native-159";
    private static final int PROTOCOL_VERSION = 1;
    private static final long REQUEST_TIMEOUT_MS = 30000;
    private static final long CONNECT_TIMEOUT_MS = 15000;
    /** How long the MV3 worker may take to start and observe events. */
    private static final long WORKER_OBSERVATION_TIMEOUT_MS = 20000;
    /** How long DNR static rulesets may take to load after install. */
    private static final long DNR_LOAD_TIMEOUT_MS = 15000;
    private static final String ID_FILE = "m3-install-id.txt";

    private final Context context;
    private final CountDownLatch connected = new CountDownLatch(1);
    private final AtomicReference<Throwable> connectFailure = new AtomicReference<>();
    private final DelegatingTransport transport = new DelegatingTransport();
    private volatile IpcPeer peer;
    private volatile boolean bound;
    private volatile boolean handshakeComplete;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            try {
                int engineUid = context.getPackageManager()
                        .getApplicationInfo(ENGINE_PACKAGE, 0).uid;
                IpcPeer created = new IpcPeer(IpcPeer.Role.CLIENT, transport,
                        ENGINE_BUILD_ID, PROTOCOL_VERSION,
                        new IpcScheduler.Default());
                created.setHandshakeTimeoutMs(CONNECT_TIMEOUT_MS);
                peer = created;
                transport.setDelegate(new BinderIpcTransport(service, created,
                        engineUid));
                created.setHandshakeListener(new IpcPeer.HandshakeListener() {
                    @Override
                    public void onHandshakeComplete(String sessionId, long generation,
                                                    Map<String, String> caps) {
                        // Runs inside the engine's synchronous HELLO_ACK
                        // transaction. Only signal the worker; never issue a
                        // request from this thread.
                        handshakeComplete = true;
                        connected.countDown();
                    }

                    @Override
                    public void onHandshakeFailed(IpcException error) {
                        connectFailure.set(error);
                        connected.countDown();
                    }
                });
                created.startClient(ownIdentity(), new ArrayList<String>(Arrays.asList(
                        "engine.health",
                        "engine.extension.list",
                        "engine.extension.get",
                        "engine.extension.install",
                        "engine.extension.uninstall",
                        "engine.extension.enable",
                        "engine.extension.disable",
                        "engine.extension.reload",
                        "engine.extension.storage",
                        "engine.extension.action",
                        "engine.event.dispatch",
                        "engine.dnr.evaluate")));
            } catch (Throwable t) {
                connectFailure.set(t);
                connected.countDown();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            connectFailure.set(new IOException("engine service disconnected"));
            connected.countDown();
        }

        @Override
        public void onBindingDied(ComponentName name) {
            connectFailure.set(new IOException("engine binding died"));
            connected.countDown();
        }
    };

    /** Breaks the peer<->transport construction cycle. */
    private static final class DelegatingTransport implements IpcTransport {
        private volatile IpcTransport delegate;

        void setDelegate(IpcTransport value) {
            delegate = value;
        }

        @Override
        public void send(byte[] frame) throws IOException {
            IpcTransport target = delegate;
            if (target == null) {
                throw new IOException("binder transport not connected yet");
            }
            target.send(frame);
        }

        @Override
        public void close() {
            IpcTransport target = delegate;
            if (target != null) {
                target.close();
            }
        }

        @Override
        public String describe() {
            IpcTransport target = delegate;
            return target == null ? "pending" : target.describe();
        }
    }

    DriverCore(Context context) {
        this.context = context.getApplicationContext();
    }

    // ------------------------------------------------------------------
    // Phases
    // ------------------------------------------------------------------

    boolean runInstall() {
        Map<String, Object> report = baseReport("install");
        List<Object> steps = new ArrayList<>();
        report.put("steps", steps);
        boolean ok = false;
        try {
            connectAndWait(report);
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("zip", FixtureData.ZIP_B64);
            Map<String, Object> install = call("engine.extension.install", params);
            ok = addStep(steps, install);
            Object result = install.get("result");
            String id = null;
            if (result instanceof Map) {
                Object rawId = ((Map<?, ?>) result).get("id");
                if (rawId instanceof String) {
                    id = (String) rawId;
                }
            }
            report.put("id", id);
            if (id != null) {
                saveInstalledId(id);
                ok &= addStep(steps, call("engine.extension.get", idParams(id)));
            }
            ok &= addStep(steps, call("engine.extension.list",
                    new LinkedHashMap<String, Object>()));
        } catch (Throwable t) {
            report.put("error", String.valueOf(t));
            Log.e(TAG, "CEMDRIVER install phase failed", t);
        } finally {
            report.put("ok", Boolean.valueOf(ok));
            closePeer();
            writeReport("install", report);
        }
        return ok;
    }

    boolean runManage() {
        Map<String, Object> report = baseReport("manage");
        List<Object> steps = new ArrayList<>();
        report.put("steps", steps);
        boolean ok = false;
        try {
            String id = readInstalledId();
            if (id == null || id.isEmpty()) {
                throw new IOException("no installed id from the install phase");
            }
            report.put("id", id);
            connectAndWait(report);
            Map<String, Object> params = idParams(id);
            ok = true;
            ok &= addStep(steps, call("engine.extension.list",
                    new LinkedHashMap<String, Object>()));
            ok &= addStep(steps, call("engine.extension.disable", params));
            ok &= addStep(steps, call("engine.extension.get", params));
            ok &= addStep(steps, call("engine.extension.list",
                    new LinkedHashMap<String, Object>()));
            ok &= addStep(steps, call("engine.extension.enable", params));
            ok &= addStep(steps, call("engine.extension.get", params));
            ok &= addStep(steps, call("engine.extension.reload", params));
            // Reload re-adds the extension asynchronously; read after a short
            // settle instead of racing the registrar.
            sleepQuietly(1200);
            ok &= addStep(steps, call("engine.extension.get", params));
            ok &= addStep(steps, call("engine.extension.list",
                    new LinkedHashMap<String, Object>()));
            ok &= addStep(steps, call("engine.extension.uninstall", params));
            Map<String, Object> finalGet = call("engine.extension.get", params);
            boolean notFound = Boolean.FALSE.equals(finalGet.get("ok"))
                    && String.valueOf(finalGet.get("error")).contains("NOT_FOUND");
            finalGet.put("expected", "NOT_FOUND");
            finalGet.put("expected_satisfied", Boolean.valueOf(notFound));
            steps.add(finalGet);
            Log.i(TAG, "CEMDRIVER step engine.extension.get expected=NOT_FOUND"
                    + " satisfied=" + notFound);
            ok &= notFound;
            ok &= addStep(steps, call("engine.extension.list",
                    new LinkedHashMap<String, Object>()));
        } catch (Throwable t) {
            report.put("error", String.valueOf(t));
            Log.e(TAG, "CEMDRIVER manage phase failed", t);
        } finally {
            report.put("ok", Boolean.valueOf(ok));
            closePeer();
            writeReport("manage", report);
        }
        return ok;
    }

    /**
     * M4 phase: install the embedded fixture, exercise the engine storage
     * surface (get/set/get/keys/remove/get), then uninstall. The marker is
     * generated per run, so a stale report can never satisfy the assertions.
     */
    boolean runStorage() {
        Map<String, Object> report = baseReport("storage");
        List<Object> steps = new ArrayList<>();
        report.put("steps", steps);
        boolean ok = false;
        String id = null;
        String marker = "m4-" + System.currentTimeMillis();
        report.put("marker", marker);
        try {
            connectAndWait(report);
            Map<String, Object> installParams = new LinkedHashMap<>();
            installParams.put("zip", FixtureData.ZIP_B64);
            Map<String, Object> install = call("engine.extension.install",
                    installParams);
            ok = addStep(steps, install);
            Object result = install.get("result");
            if (result instanceof Map) {
                Object rawId = ((Map<?, ?>) result).get("id");
                if (rawId instanceof String) {
                    id = (String) rawId;
                }
            }
            report.put("id", id);
            if (id == null) {
                throw new IOException("install returned no id");
            }

            Map<String, Object> getBefore = storageParams("get", id);
            getBefore.put("keys", Arrays.asList("marker"));
            ok &= addStep(steps, call("engine.extension.storage", getBefore));

            Map<String, Object> set = storageParams("set", id);
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("marker", marker);
            values.put("n", Integer.valueOf(1));
            set.put("values", values);
            ok &= addStep(steps, call("engine.extension.storage", set));

            Map<String, Object> getAfter = storageParams("get", id);
            getAfter.put("keys", Arrays.asList("marker", "n"));
            ok &= addStep(steps, call("engine.extension.storage", getAfter));

            Map<String, Object> keys = storageParams("keys", id);
            ok &= addStep(steps, call("engine.extension.storage", keys));

            Map<String, Object> remove = storageParams("remove", id);
            remove.put("keys", Arrays.asList("marker"));
            ok &= addStep(steps, call("engine.extension.storage", remove));

            Map<String, Object> getRemoved = storageParams("get", id);
            getRemoved.put("keys", Arrays.asList("marker"));
            ok &= addStep(steps, call("engine.extension.storage", getRemoved));

            ok &= addStep(steps, call("engine.extension.uninstall",
                    idParams(id)));
        } catch (Throwable t) {
            report.put("error", String.valueOf(t));
            Log.e(TAG, "CEMDRIVER storage phase failed", t);
        } finally {
            report.put("ok", Boolean.valueOf(ok));
            closePeer();
            writeReport("storage", report);
        }
        return ok;
    }

    private static Map<String, Object> storageParams(String op, String id) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("op", op);
        params.put("id", id);
        return params;
    }

    /**
     * M4 phase: install the capabilities fixture, then exercise the engine's
     * action, event and DNR surfaces against it.
     *
     * <ol>
     *   <li>{@code engine.extension.action op=get} reads the real manifest
     *       action;</li>
     *   <li>{@code op=click} dispatches {@code action.onClicked} through the
     *       event router;</li>
     *   <li>{@code engine.event.dispatch} delivers {@code tabs.onActivated}
     *       with a known tab id;</li>
     *   <li>the worker's own storage writes are read back through
     *       {@code engine.extension.storage};</li>
     *   <li>{@code engine.dnr.evaluate} evaluates block, allow, redirect and
     *       no-match requests against the static ruleset;</li>
     *   <li>uninstall removes the fixture.</li>
     * </ol>
     *
     * <p>MV3 worker start and static ruleset loading are asynchronous, so the
     * event deliveries and DNR probes are retried until the observable or a
     * deadline; the report records attempts so a slow start is visible.
     */
    boolean runCapabilities() {
        Map<String, Object> report = baseReport("capabilities");
        List<Object> steps = new ArrayList<>();
        report.put("steps", steps);
        boolean ok = false;
        String id = null;
        try {
            connectAndWait(report);
            Map<String, Object> installParams = new LinkedHashMap<>();
            installParams.put("zip", FixtureData.CAPABILITIES_ZIP_B64);
            Map<String, Object> install = call("engine.extension.install",
                    installParams);
            ok = addStep(steps, install);
            Object result = install.get("result");
            if (result instanceof Map) {
                Object rawId = ((Map<?, ?>) result).get("id");
                if (rawId instanceof String) {
                    id = (String) rawId;
                }
            }
            report.put("id", id);
            if (id == null) {
                throw new IOException("install returned no id");
            }

            Map<String, Object> actionGet = call("engine.extension.action",
                    actionParams("get", id));
            report.put("action", resultMap(actionGet));
            ok &= addStep(steps, actionGet);

            Map<String, Object> click = call("engine.extension.action",
                    actionParams("click", id));
            report.put("click", resultMap(click));
            ok &= addStep(steps, click);

            Map<String, Object> tabEvent = call("engine.event.dispatch",
                    dispatchParams(id, "tabs.onActivated",
                            tabActivatedArgs(424242, 1)));
            report.put("tab_event", resultMap(tabEvent));
            ok &= addStep(steps, tabEvent);

            Map<String, Object> observed = waitForWorkerObservations(id);
            steps.add(observed);
            report.put("observed", resultMap(observed));
            boolean sawClick = numberAtLeast(resultData(observed),
                    "cem_action_clicks", 1);
            boolean sawEvent = 424242 == numberValue(
                    resultData(observed), "cem_event_tab_id", -1);
            report.put("action_observed", Boolean.valueOf(sawClick));
            report.put("event_observed", Boolean.valueOf(sawEvent));
            ok &= sawClick && sawEvent;

            Map<String, Object> blocked = evaluateDnr(id,
                    "http://127.0.0.1/cem-blocked.txt", "block", 1, true);
            report.put("dnr_block", blocked);
            ok &= addExpectedStep(steps, blocked);

            Map<String, Object> allowed = evaluateDnr(id,
                    "http://127.0.0.1/cem-allowed.txt", "allow", 2, true);
            report.put("dnr_allow", allowed);
            ok &= addExpectedStep(steps, allowed);

            Map<String, Object> redirected = evaluateDnr(id,
                    "http://127.0.0.1/cem-redirect.txt", "redirect", 3, true);
            report.put("dnr_redirect", redirected);
            ok &= addExpectedStep(steps, redirected);

            Map<String, Object> unmatched = evaluateDnr(id,
                    "http://127.0.0.1/cem-unmatched.txt", null, -1, false);
            report.put("dnr_none", unmatched);
            ok &= addExpectedStep(steps, unmatched);

            ok &= addStep(steps, call("engine.extension.uninstall",
                    idParams(id)));
        } catch (Throwable t) {
            report.put("error", String.valueOf(t));
            Log.e(TAG, "CEMDRIVER capabilities phase failed", t);
        } finally {
            report.put("ok", Boolean.valueOf(ok));
            closePeer();
            writeReport("capabilities", report);
        }
        return ok;
    }

    private static Map<String, Object> actionParams(String op, String id) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("op", op);
        params.put("id", id);
        return params;
    }

    private static Map<String, Object> dispatchParams(String id, String event,
                                                      List<Object> args) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("id", id);
        params.put("event", event);
        params.put("args", args);
        return params;
    }

    private static List<Object> tabActivatedArgs(int tabId, int windowId) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("tabId", Integer.valueOf(tabId));
        info.put("windowId", Integer.valueOf(windowId));
        List<Object> args = new ArrayList<>();
        args.add(info);
        return args;
    }

    /**
     * Polls the worker's own {@code chrome.storage.local} writes, re-sending
     * the click and the tabs event while the MV3 worker is still starting.
     * Every delivery before the listener registration is known is dropped by
     * Chromium, so retrying is the only way to observe the delivery deadline
     * without inventing a wake-up channel the extension API does not have.
     */
    private Map<String, Object> waitForWorkerObservations(String id) {
        long deadline = System.currentTimeMillis() + WORKER_OBSERVATION_TIMEOUT_MS;
        Map<String, Object> last = null;
        int retries = 0;
        while (System.currentTimeMillis() < deadline) {
            last = callRaw("engine.extension.storage",
                    storageGetParams(id, Arrays.asList(
                            "cem_action_clicks", "cem_event_tab_id",
                            "cem_event_name")));
            Map<String, Object> data = resultData(last);
            if (numberAtLeast(data, "cem_action_clicks", 1)
                    && 424242 == numberValue(data, "cem_event_tab_id", -1)) {
                break;
            }
            if (retries < 12) {
                callRaw("engine.extension.action", actionParams("click", id));
                callRaw("engine.event.dispatch",
                        dispatchParams(id, "tabs.onActivated",
                                tabActivatedArgs(424242, 1)));
                retries++;
            }
            sleepQuietly(500);
        }
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("method", "engine.extension.storage");
        step.put("ok", Boolean.valueOf(last != null
                && Boolean.TRUE.equals(last.get("ok"))));
        step.put("result", last == null ? null : last.get("result"));
        step.put("retries", Integer.valueOf(retries));
        return step;
    }

    private static Map<String, Object> storageGetParams(String id,
                                                        List<String> keys) {
        Map<String, Object> params = storageParams("get", id);
        params.put("keys", keys);
        return params;
    }

    /**
     * Evaluates one request against the extension's static ruleset. While the
     * ruleset is still loading the engine answers NO_RULESETS; that is
     * retried, any other failure is decisive.
     */
    private Map<String, Object> evaluateDnr(String id, String url,
                                            String expectedAction,
                                            int expectedRuleId,
                                            boolean expectMatch) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("id", id);
        params.put("url", url);
        params.put("type", "main_frame");
        long deadline = System.currentTimeMillis() + DNR_LOAD_TIMEOUT_MS;
        Map<String, Object> last = null;
        int attempts = 0;
        while (System.currentTimeMillis() < deadline) {
            last = callRaw("engine.dnr.evaluate", params);
            attempts++;
            Map<String, Object> result = resultMap(last);
            if (Boolean.TRUE.equals(last.get("ok"))) {
                boolean matched = Boolean.TRUE.equals(result.get("matched"));
                if (!expectMatch) {
                    if (!matched) {
                        break;
                    }
                } else {
                    Map<String, Object> action = dict(result.get("action"));
                    Object type = action.get("type");
                    Object ruleId = action.get("rule_id");
                    if (matched && expectedAction.equals(type)
                            && ruleId instanceof Number
                            && ((Number) ruleId).intValue() == expectedRuleId) {
                        break;
                    }
                }
            } else if (!String.valueOf(last.get("error"))
                    .contains("NO_RULESETS")) {
                break;
            }
            sleepQuietly(500);
        }
        Map<String, Object> step = new LinkedHashMap<>(
                last == null ? new LinkedHashMap<String, Object>() : last);
        step.put("expected_action", expectedAction);
        step.put("expected_rule_id", Integer.valueOf(expectedRuleId));
        step.put("expected_matched", Boolean.valueOf(expectMatch));
        step.put("attempts", Integer.valueOf(attempts));
        step.put("expected_satisfied",
                Boolean.valueOf(dnrMatches(last, expectedAction,
                        expectedRuleId, expectMatch)));
        Log.i(TAG, "CEMDRIVER dnr " + url + " attempts=" + attempts
                + " satisfied=" + step.get("expected_satisfied"));
        return step;
    }

    private static boolean dnrMatches(Map<String, Object> step,
                                      String expectedAction,
                                      int expectedRuleId,
                                      boolean expectMatch) {
        if (step == null || !Boolean.TRUE.equals(step.get("ok"))) {
            return false;
        }
        Map<String, Object> result = resultMap(step);
        boolean matched = Boolean.TRUE.equals(result.get("matched"));
        if (!expectMatch) {
            return !matched;
        }
        if (!matched) {
            return false;
        }
        Map<String, Object> action = dict(result.get("action"));
        Object type = action.get("type");
        Object ruleId = action.get("rule_id");
        return expectedAction.equals(type) && ruleId instanceof Number
                && ((Number) ruleId).intValue() == expectedRuleId;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resultMap(Map<String, Object> step) {
        Object raw = step == null ? null : step.get("result");
        return raw instanceof Map ? (Map<String, Object>) raw
                : new LinkedHashMap<String, Object>();
    }

    /** The storage operation's {@code data} object, if present. */
    private static Map<String, Object> resultData(Map<String, Object> step) {
        return dict(resultMap(step).get("data"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dict(Object raw) {
        return raw instanceof Map ? (Map<String, Object>) raw
                : new LinkedHashMap<String, Object>();
    }

    private static boolean numberAtLeast(Map<String, Object> map, String key,
                                         int minimum) {
        Object value = map.get(key);
        return value instanceof Number
                && ((Number) value).intValue() >= minimum;
    }

    private static int numberValue(Map<String, Object> map, String key,
                                   int fallback) {
        Object value = map.get(key);
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static boolean addExpectedStep(List<Object> steps,
                                           Map<String, Object> step) {
        steps.add(step);
        return Boolean.TRUE.equals(step.get("expected_satisfied"));
    }

    /**
     * Like {@link #call(String, Map)} but leaves the step out of the scripted
     * report; used by the retry/poll paths whose intermediate answers are
     * timing noise.
     */
    private Map<String, Object> callRaw(String method,
                                        Map<String, Object> params) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("method", method);
        long started = System.currentTimeMillis();
        try {
            Map<String, Object> answer = peer.requestBlocking(method, params,
                    REQUEST_TIMEOUT_MS);
            step.put("ok", Boolean.TRUE);
            step.put("result", answer);
        } catch (Throwable t) {
            step.put("ok", Boolean.FALSE);
            step.put("error", String.valueOf(t));
        }
        step.put("duration_ms", Long.valueOf(
                System.currentTimeMillis() - started));
        Log.i(TAG, "CEMDRIVER probe " + method + " ok=" + step.get("ok")
                + " ms=" + step.get("duration_ms")
                + (step.containsKey("error") ? " error=" + step.get("error") : ""));
        return step;
    }

    private Map<String, Object> baseReport(String phase) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("schema", "cem.ipcdriver-m3/1");
        report.put("phase", phase);
        return report;
    }

    private void connectAndWait(Map<String, Object> report) throws Exception {
        Intent intent = new Intent(ACTION).setPackage(ENGINE_PACKAGE);
        bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE);
        if (!bound) {
            throw new IOException("bindService returned false for " + ENGINE_PACKAGE);
        }
        if (!connected.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new IOException("handshake did not complete within "
                    + CONNECT_TIMEOUT_MS + " ms");
        }
        if (connectFailure.get() != null) {
            throw new IOException("connect failed: " + connectFailure.get(),
                    connectFailure.get());
        }
        if (!handshakeComplete || peer == null) {
            throw new IOException("handshake finished without an active peer");
        }
        report.put("session_id", peer.sessionId());
        report.put("peer_capabilities",
                new LinkedHashMap<String, Object>(peer.peerCapabilities()));
        Log.i(TAG, "CEMDRIVER session " + peer.sessionId() + " caps="
                + peer.peerCapabilities());
    }

    private void closePeer() {
        IpcPeer current = peer;
        if (current != null) {
            try {
                current.close("driver finished");
            } catch (Throwable ignored) {
            }
        }
        if (bound) {
            try {
                context.unbindService(connection);
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Requests
    // ------------------------------------------------------------------

    private static Map<String, Object> idParams(String id) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("id", id);
        return params;
    }

    private Map<String, Object> call(String method, Map<String, Object> params) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("method", method);
        long started = System.currentTimeMillis();
        try {
            Map<String, Object> answer = peer.requestBlocking(method, params,
                    REQUEST_TIMEOUT_MS);
            step.put("ok", Boolean.TRUE);
            step.put("result", answer);
        } catch (Throwable t) {
            step.put("ok", Boolean.FALSE);
            step.put("error", String.valueOf(t));
        }
        step.put("duration_ms", Long.valueOf(
                System.currentTimeMillis() - started));
        Log.i(TAG, "CEMDRIVER step " + method + " ok=" + step.get("ok")
                + " ms=" + step.get("duration_ms")
                + (step.containsKey("error") ? " error=" + step.get("error") : ""));
        return step;
    }

    private static boolean addStep(List<Object> steps, Map<String, Object> step) {
        steps.add(step);
        return Boolean.TRUE.equals(step.get("ok"));
    }

    // ------------------------------------------------------------------
    // Identity and persistence
    // ------------------------------------------------------------------

    /**
     * A complete identity for this app's own artifact. The engine's ACL, not
     * these fields, decides admission; the fields exist because the protocol
     * requires a complete claimed identity rather than an anonymous client.
     */
    private HostIdentity ownIdentity() throws Exception {
        PackageManager pm = context.getPackageManager();
        PackageInfo info = pm.getPackageInfo(context.getPackageName(),
                PackageManager.GET_SIGNING_CERTIFICATES);
        Signature[] signers = info.signingInfo == null ? null
                : info.signingInfo.getApkContentsSigners();
        if (signers == null || signers.length != 1) {
            throw new IOException("driver has no single signing certificate");
        }
        return HostIdentity.builder(context.getPackageName(),
                        info.versionName == null ? "0" : info.versionName,
                        info.getLongVersionCode())
                .processAbi(android.os.Build.SUPPORTED_ABIS[0])
                .signer(sha256(signers[0].toByteArray()))
                .baseApk(sha256File(new File(info.applicationInfo.sourceDir)))
                .nativeBuildId("ipcdriver-acceptance")
                .providerSchemaVersion(1)
                .resolverVersion(1)
                .build();
    }

    private static String sha256(byte[] data) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String sha256File(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return hex(digest.digest());
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    private void saveInstalledId(String id) {
        try (FileOutputStream fos = new FileOutputStream(
                new File(context.getFilesDir(), ID_FILE))) {
            fos.write(id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            fos.getFD().sync();
        } catch (Throwable t) {
            Log.e(TAG, "CEMDRIVER cannot persist the installed id", t);
        }
    }

    private String readInstalledId() {
        File file = new File(context.getFilesDir(), ID_FILE);
        if (!file.isFile()) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] data = new byte[(int) file.length()];
            int offset = 0;
            while (offset < data.length) {
                int read = in.read(data, offset, data.length - offset);
                if (read < 0) {
                    break;
                }
                offset += read;
            }
            return new String(data, 0, offset,
                    java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            Log.e(TAG, "CEMDRIVER cannot read the installed id", t);
            return null;
        }
    }

    private void writeReport(String phase, Map<String, Object> report) {
        String json = Json.write(report);
        String name;
        if ("storage".equals(phase)) {
            name = "m4-report-storage.json";
        } else if ("capabilities".equals(phase)) {
            name = "m4-report-capabilities.json";
        } else {
            name = "m3-report-" + phase + ".json";
        }
        File out = new File(context.getFilesDir(), name);
        File tmp = new File(context.getFilesDir(), name + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            fos.getFD().sync();
        } catch (Throwable t) {
            Log.e(TAG, "CEMDRIVER cannot write report", t);
            return;
        }
        if (!tmp.renameTo(out)) {
            Log.e(TAG, "CEMDRIVER cannot rename report to " + out);
            return;
        }
        Log.i(TAG, "CEMDRIVER report written: " + out + " " + json);
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
