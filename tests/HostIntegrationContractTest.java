// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// Same package as the classes under test; these are pure-Java host-contract
// types with no Android dependencies, so the whole test runs on a plain JVM.
package org.cem.loader.host;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Offline contract test for the host-integration identity model.
 *
 * <p>These are the invariants that Phase 8.1's navigation work depends on and
 * that a device test cannot exhaust cheaply: repeated URLs as distinct
 * entries, same-document push/replace semantics, forward-history pruning,
 * pending mirror/host-led correlation, document-generation identity (never URL
 * equality), and the deterministic NativePage refresh-slot classification.
 *
 * <p>Run by tests/run_tests.py; exit code 0 iff every assertion holds.
 */
public final class HostIntegrationContractTest {

    private static int failures;

    public static void main(String[] args) throws Exception {
        scriptTransfer();
        scriptPhases();
        documentInjection();
        documentRequests();
        extensionTabPlacement();
        org.cem.loader.dnr.DnrTargetSessionsTest.run();
        frameTreeIdentity();
        navigationMirrorIdentity();
        navigationMirrorPendingCorrelation();
        navigationMirrorPruning();
        navigationMirrorIsolationAndLateCommits();
        hostTabContextIdentity();
        nativePageSemanticsClassification();
        if (failures > 0) {
            System.err.println(failures + " assertion(s) failed");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static void extensionTabPlacement() {
        var placement = new ExtensionTabPlacement(Map.of(
                "ticket", "t", "opener", 23L, "window", 6L, "index", 3L));
        expect("adjacent active tab", true, placement.acceptsParent(6, 23, 2));
        expect("other window", false, placement.acceptsParent(7, 23, 2));
        expect("other active identity", false, placement.acceptsParent(6, 24, 2));
        expect("moved opener", false, placement.acceptsParent(6, 23, 1));
        expect("exact placement", true, placement.acceptsResult(3, 2));
        expect("unexpected insertion", false, placement.acceptsResult(4, 2));
        expect("opener gone", false, placement.acceptsResult(3, -1));
        expect("opener shifted", false, placement.acceptsResult(3, 1));
        var implicit = new ExtensionTabPlacement(Map.of(
                "ticket", "t", "opener", -1, "window", -1));
        expect("original three fields", true, implicit.acceptsParent(6, 23, 2));
        expect("missing selection", false, implicit.acceptsParent(6, 23, -1));
        expect("missing result", false, implicit.acceptsResult(-1, 2));
        for (Map<String, Object> request : List.<Map<String, Object>>of(
                Map.of("ticket", "t", "window", -2, "opener", -1, "index", 1),
                Map.of("ticket", "t", "window", -3, "opener", 0),
                Map.of("ticket", "t", "window", 1, "opener", -2),
                Map.of("ticket", "t", "window", 1, "opener", 0, "index", 0),
                Map.of("ticket", "t", "window", 1, "opener", 0, "index", 2.0),
                Map.of("ticket", "t", "window", 1, "opener", 0, "index", "3"),
                Map.of("ticket", "t", "window", 1, "opener", 0, "index", 4294967299L),
                Map.of("ticket", "t", "window", 1, "opener", 0, "active", true),
                Map.of("ticket", "t", "window", 1, "index", 2))) {
            try {
                new ExtensionTabPlacement(request);
                failures++;
                System.err.println("invalid placement accepted");
            } catch (IllegalArgumentException expected) {
                // Reject the complete grant, never fall back to default placement.
            }
        }
    }

    private static String proof(DocumentRequests ledger, Map<String, Object> paused)
            throws Exception {
        DocumentRequests.Match match = ledger.pause(paused);
        return match == null ? null : match.await(0);
    }

    private static void documentRequests() throws Exception {
        var ledger = new DocumentRequests("main", "loader", "https://page.test");
        String page = "https://page.test/";
        String url = "https://asset.test/resource";
        var request = Map.of("url", url, "method", "GET", "headers", Map.of());
        var event = Map.<String, Object>of("requestId", "N", "frameId", "main",
                "loaderId", "loader", "documentURL", page, "type", "Fetch", "request", request,
                "initiator", Map.of("type", "script"));
        var paused = Map.<String, Object>of("networkId", "N", "frameId", "main",
                "resourceType", "XHR", "request", request);
        ledger.observe(event, page);
        expect("verified GET fetch", url, proof(ledger, paused));
        expect("fetch consumed once", true, proof(ledger, paused) == null);
        ledger.finished(event);
        var first = ledger.pause(paused);
        expect("pause alone", true, first.await(0) == null);
        ledger.observe(event, page);
        expect("pause before network", url, first.await(0));
        ledger.finished(event);
        expect("revoke during decision", false, first.valid());
        expect("revoke request type", true, first.resourceType() == null);
        var xhr = new java.util.HashMap<>(event);
        xhr.put("type", "XHR");
        for (boolean pauseFirst : List.of(false, true)) {
            if (!pauseFirst) ledger.observe(xhr, page);
            var pair = ledger.pause(paused);
            if (pauseFirst) ledger.observe(xhr, page);
            expect("XHR matched", url, pair.await(0));
            expect("XHR network type", "XHR", pair.resourceType());
            ledger.observe(event, page);
            expect("conflicting Fetch invalidates XHR", true, pair.resourceType() == null);
            ledger.finished(xhr);
        }
        for (String kind : List.of("EventSource", "Preflight", "Prefetch", "Ping")) {
            var other = new java.util.HashMap<>(event);
            other.put("type", kind);
            var pending = ledger.pause(paused);
            ledger.observe(other, page);
            expect("shared loader rejects " + kind, true, pending.await(0) == null);
            ledger.finished(other);
        }
        var delayed = ledger.pause(paused);
        var redirected = new java.util.HashMap<>(event);
        redirected.put("redirectResponse", Map.of());
        ledger.observe(redirected, page);
        ledger.observe(event, page);
        expect("redirect cannot rearm", true, delayed.await(0) == null);
        ledger.finished(event);
        for (var key : List.of("requestId", "frameId", "loaderId", "type", "documentURL",
                               "redirectResponse", "initiator")) {
            var stale = new java.util.HashMap<>(event);
            stale.put(key, "other");
            ledger.observe(stale, page);
            expect("deny changed " + key, true, proof(ledger, paused) == null);
            // A different network ID is an independent, valid request.
            ledger.finished(stale);
            ledger.finished(event);
        }
        for (var key : List.of("networkId", "frameId", "resourceType", "redirectedRequestId",
                               "request", "responseStatusCode")) {
            ledger.observe(event, page);
            var stale = new java.util.HashMap<>(paused);
            stale.put(key, "other");
            expect("deny paused " + key, true, proof(ledger, stale) == null);
            ledger.finished(event);
            ledger.finished(Map.of("requestId", "other"));
        }
        var invalid = new java.util.HashMap<>(event);
        invalid.put("request", Map.of("url", url, "method", "GET",
                "headers", Map.of("origin", "https://other.test")));
        ledger.observe(invalid, page);
        expect("foreign origin", true, proof(ledger, paused) == null);
        ledger.finished(event);
        var different = new java.util.HashMap<>(paused);
        different.put("request", Map.of("url", url + "2", "method", "GET", "headers", Map.of()));
        ledger.observe(event, page);
        expect("wrong resource", true, proof(ledger, different) == null);
        ledger.finished(event);
        ledger.observe(event, page);
        ledger.observe(event, page);
        ledger.observe(event, page);
        expect("ambiguous request", true, proof(ledger, paused) == null);
        ledger.finished(event);
        ledger.observe(event, page);
        ledger.finished(event);
        expect("late pause", true, proof(ledger, paused) == null);
        ledger.finished(event);
        for (int i = 0; i < 128; i++) {
            var pending = new java.util.HashMap<>(paused);
            pending.put("networkId", "id" + i);
            expect("bounded pending", true, ledger.pause(pending) != null);
        }
        expect("full ledger", true, ledger.pause(paused) == null);
        ledger.finished(Map.of("requestId", "id0"));
        ledger.observe(event, page);
        expect("slot released", url, proof(ledger, paused));
    }

    private static void documentInjection() throws Exception {
        var history = new PageHistory<String>();
        Object page = new String("same"), contents = new Object(), frame = new Object();
        history.remember(page, contents, frame, "cached");
        expect("no activation", null, history.activate(false, page, contents, frame));
        expect("distinct Page", null, history.activate(true, new String("same"), contents, frame));
        expect("swapped contents", null, history.activate(true, page, new Object(), frame));
        expect("new renderer", null, history.activate(true, page, contents, new Object()));
        expect("same Page and frame", "cached", history.activate(true, page, contents, frame));
        history.clear();
        expect("renderer gone", null, history.activate(true, page, contents, frame));
        expect("resume with no new bundle", true, new ContentScriptPlan(Map.of("world", "ISOLATED",
                "stages", List.of(), "tabPorts", true, "restored", true)).done());
        String doc = "abcd".repeat(8), nonce = "F".repeat(32);
        var plan = new ContentScriptPlan(Map.of("world", "ISOLATED", "stages", List.of(),
                "programmatic", true, "tabPorts", true));
        expect("passive executor has no implicit script", true, plan.done());
        for (String world : List.of("MAIN", "USER_SCRIPT", "ISOLATED")) {
            try {
                new ContentScriptPlan(Map.of("world", world, "stages", List.of(),
                        "programmatic", true, "tabPorts", !world.equals("ISOLATED")));
                throw new AssertionError("unsafe endpoint");
            } catch (IOException expected) { }
        }
        var packet = Map.of("id", nonce, "documentId", doc, "kind", "isolated",
                "sources", List.of("one", "two"));
        expect("source order", List.of("one", "two"),
                new DocumentInjection(packet, doc.toUpperCase()).code);
        try {
            new DocumentInjection(packet, nonce);
            throw new AssertionError("different document");
        } catch (IOException expected) { }
        for (var bad : List.of(
                Map.of("id", nonce, "documentId", doc, "kind", "main", "sources", List.of(1)),
                Map.of("id", nonce, "documentId", doc, "kind", "user", "sources", List.of("")),
                Map.of("id", nonce, "documentId", doc, "kind", "insert", "sources", List.of("")),
                Map.of("id", nonce, "documentId", doc, "kind", "remove", "sources",
                        List.of(Map.of("key", "a", "text", "unexpected"))))) {
            try {
                new DocumentInjection(bad, doc);
                throw new AssertionError("invalid injection");
            } catch (IOException expected) { }
        }
        var add = new DocumentInjection(Map.of("id", nonce, "documentId", doc, "kind", "insert",
                "sources", List.of(Map.of("key", "a", "text", "A"), Map.of("key", "b", "text", "B"))), doc);
        var remove = new DocumentInjection(Map.of("id", nonce, "documentId", doc, "kind", "remove",
                "sources", List.of(Map.of("key", "a"))), doc);
        class Sheets implements DocumentInjection.StyleHost {
            int next;
            boolean fail;
            final Map<String, String> values = new java.util.LinkedHashMap<>();
            public String create() { return Integer.toString(++next); }
            public void replace(String sheet, String text) throws IOException {
                if (fail && "B".equals(text)) throw new IOException();
                values.put(sheet, text);
            }
        }
        var host = new Sheets();
        var styles = new DocumentInjection.Styles();
        styles.apply(add, host);
        styles.apply(add, host);
        new DocumentInjection.Styles().apply(remove, host);
        expect("separate extension", "A", host.values.get("3"));
        styles.apply(remove, host);
        expect("last matching key", Map.of("1", "A", "2", "B", "3", "", "4", "B"), host.values);
        host.fail = true;
        try {
            styles.apply(add, host);
            throw new AssertionError("partial add");
        } catch (IOException expected) { }
        expect("rollback", "", host.values.get("5"));
        expect("existing preserved", "A", host.values.get("1"));
        styles.clear(host);
        expect("access revoked", true, host.values.values().stream().allMatch(String::isEmpty));
    }

    private static void scriptPhases() throws Exception {
        var pacer = new ContentScriptPlan.ExchangePacer();
        var refresh = new org.cem.loader.ui.ToolbarRefresh();
        expect("start toolbar read", true, refresh.begin());
        expect("pin during toolbar read", false, refresh.begin());
        expect("second pin coalesced", false, refresh.begin());
        expect("discard stale toolbar answer", false, refresh.finish());
        expect("refresh from prefs", true, refresh.begin());
        expect("apply current toolbar answer", true, refresh.finish());
        expect("quiet document", 300, pacer.nextDelayMillis());
        pacer.observe(false, false, true);
        pacer.observe(false, false, false);
        expect("do not delay a queued frame request", 0, pacer.nextDelayMillis());
        pacer.observe(true, false, false);
        expect("worker reply outstanding", 45, pacer.nextDelayMillis());
        pacer.observe(false, true, false);
        expect("incoming reply is activity", 45, pacer.nextDelayMillis());
        for (int i = 0; i < 6; ++i) {
            pacer.observe(true, true, true);
            expect("bounded continuous exchange", i % 2 == 0 ? 0 : 45, pacer.nextDelayMillis());
        }
        expect("back to quiet", 300, pacer.nextDelayMillis());
        var budget = new ContentScriptPlan.ExchangeBudget();
        for (int i = 0; i < 76; i++) expect("initial burst", 0L, budget.acquire(i));
        expect("shared backpressure", 700L, budget.acquire(300));
        expect("failed acquisition consumes nothing", 1L, budget.acquire(999));
        expect("one slot restored", 0L, budget.acquire(1000));
        expect("no window-edge double burst", 1L, budget.acquire(1000));
        var clock = new ContentScriptPlan.Lifecycle("top", "new");
        var root = new ContentScriptPlan.Element();
        var old = new ContentScriptPlan.Element();
        int[] wakeups = {0};
        Runnable wake = () -> wakeups[0]++;
        expect("no root on commit", -1, clock.ready(root));
        expect("arm root signal", true, root.arm(wake));
        expect("lease renewal wins", true, root.remove(wake));
        expect("lease cannot advance stage", -1, clock.ready(root));
        old.observe();
        expect("stale root cannot unlock current", -1, clock.ready(root));
        expect("re-arm for callback", true, root.arm(wake));
        root.observe();
        root.observe();
        expect("only one native wake", 1, wakeups[0]);
        expect("renewal loses after wake", false, root.remove(wake));
        expect("observed before arm", false, root.arm(wake));
        expect("verified element releases start", 0, clock.ready(root));
        for (var event : List.of(
                Map.<String, Object>of("frameId", "child", "loaderId", "new", "name", "DOMContentLoaded"),
                Map.<String, Object>of("frameId", "top", "loaderId", "old", "name", "DOMContentLoaded"),
                Map.<String, Object>of("frameId", "top", "loaderId", "new", "name", "networkIdle"),
                Map.<String, Object>of("frameId", "top", "loaderId", "new", "name", "load"))) {
            clock.observe(event);
            expect("unrelated or out-of-order milestone", 0, clock.ready(root));
            expect("no root inferred", -1, clock.ready(new ContentScriptPlan.Element()));
        }
        var end = Map.<String, Object>of("frameId", "top", "loaderId", "new", "name", "DOMContentLoaded");
        clock.observe(end);
        clock.observe(end);
        expect("end exactly once", 1, clock.ready(root));
        expect("late attachment after DOMContentLoaded", 1, clock.ready(new ContentScriptPlan.Element()));
        clock.observe(Map.of("frameId", "top", "loaderId", "new", "name", "load"));
        clock.observe(end);
        expect("late event cannot rewind", 2, clock.ready(root));
        var plan = new ContentScriptPlan(Map.of("world", "ISOLATED", "stages", List.of(0L, 0L, 2L)));
        plan.checkSize(3);
        expect("private world", false, plan.main);
        expect("first phase", 0, plan.phase());
        plan.claim(0, 0L);
        expect("both files consumed", 2, plan.position());
        expect("skips empty phase", 2, plan.phase());
        for (int invalid : new int[]{0, 1, 3}) {
            try {
                plan.claim(invalid, invalid);
                expect("duplicate or out-of-order claim accepted", true, false);
            } catch (IOException expected) {
                expect("failed claim leaves cursor", 2, plan.position());
            }
        }
        try {
            plan.claim(2, 1L);
            expect("wrong acknowledgement accepted", true, false);
        } catch (IOException expected) {
            expect("wrong ack leaves cursor", 2, plan.position());
        }
        plan.claim(2, 2);
        expect("completed", true, plan.done());
        var main = new ContentScriptPlan(Map.of("world", "MAIN", "stages", List.of(1L)));
        expect("default world", true, main.main);
        expect("page has no transport", false, main.messaging);
        var user = new ContentScriptPlan(Map.of("world", "USER_SCRIPT", "stages", List.of(0),
                "csp", "script-src 'none'", "messaging", false));
        expect("separate user world", true, user.user && !user.main);
        expect("no implicit user messaging", false, user.messaging);
        expect("policy retained", "script-src 'none'", user.csp);
        String error = "{\"code\":-32602,\"data\":\"Failed to deserialize " +
                "params.contentSecurityPolicy - BINDINGS: string value expected at position 39\"}";
        expect("typed policy", true, ContentScriptPlan.recognizesPolicy(error));
        expect("unsupported field", false, ContentScriptPlan.recognizesPolicy("No frame for given id"));
        expect("other invalid argument", false,
                ContentScriptPlan.recognizesPolicy(error.replace("contentSecurityPolicy", "frameId")));
        expect("end only", 1, main.phase());
        try {
            main.checkSize(2);
            expect("extra source accepted", true, false);
        } catch (IOException expected) {
            expect("no partial consumption", 0, main.position());
        }
        for (var bad : List.of(Map.<String, Object>of(), Map.<String, Object>of("world", "other", "stages", List.of(0)),
                Map.<String, Object>of("world", "USER_SCRIPT", "stages", List.of(0)),
                Map.<String, Object>of("world", "MAIN", "stages", List.of(0), "messaging", true),
                Map.<String, Object>of("world", "ISOLATED", "stages", List.of(0), "csp", "default-src *"),
                Map.<String, Object>of("world", "USER_SCRIPT", "stages", List.of(0), "csp",
                        "script-src 'SeLf'", "messaging", true),
                Map.<String, Object>of("world", "USER_SCRIPT", "stages", List.of(0), "csp",
                        "script-src 'none'", "messaging", false, "tabPorts", true),
                Map.<String, Object>of("world", "MAIN", "stages", List.of()),
                Map.<String, Object>of("world", "MAIN", "stages", List.of(2, 1)),
                Map.<String, Object>of("world", "MAIN", "stages", List.of(-1)),
                Map.<String, Object>of("world", "MAIN", "stages", List.of(0.0)),
                Map.<String, Object>of("world", "MAIN", "stages", List.of(4294967296L)),
                Map.<String, Object>of("world", "ISOLATED", "stages", java.util.Collections.nCopies(33, 1)))) {
            try {
                new ContentScriptPlan(bad);
                expect("malformed IPC accepted", true, false);
            } catch (IOException expected) {
                // Fail before evaluating any file.
            }
        }
    }

    private static Map<String, Object> branch(String id, String loader, String parent) {
        return Map.of("frame", Map.of("id", id, "loaderId", loader, "securityOrigin", "https://example.test",
                "parentId", parent, "url", "https://example.test/repeated"));
    }

    private static Map<String, Object> tree(List<?> children) {
        return Map.of("frame", Map.of("id", "main", "loaderId", "commit"),
                "childFrames", children);
    }

    private static void splitFrameTree(HostFrameTree frames) throws Exception {
        var local = tree(List.of(branch("local", "L", "main")));
        var remote = Map.<String, Object>of("frame", branch("out", "R", "local").get("frame"),
                "childFrames", List.of(branch("nested", "N", "out")));
        for (String fault : List.of("parent target", "embedding", "target", "duplicate",
                "wrong session", "unknown", "missing", "same renderer", "split local",
                "reused proof", "incomplete", "ok")) {
            try {
                var s = new HostFrameTree.Snapshot(local, "main", "commit", 5, 7);
                s.attach(fault.equals("target") ? "other" : "out",
                        fault.equals("parent target") ? "forged" : "main",
                        fault.equals("embedding") ? "main" : "local", remote);
                if (fault.equals("duplicate")) s.attach("out", "main", "local", remote);
                if (!fault.equals("incomplete")) {
                    s.attach("back", "out", "nested", branch("back", "B", "nested"));
                    s.prove("back", "back", 7);
                }
                s.prove("main", "local", 7);
                s.prove(fault.equals("wrong session") ? "main" : "out", "out",
                        fault.equals("same renderer") ? 7 : 11);
                if (fault.equals("unknown")) s.prove("out", "other", 11);
                if (fault.equals("reused proof")) s.prove("out", "out", 11);
                if (!fault.equals("missing"))
                    s.prove("out", "nested", fault.equals("split local") ? 7 : 11);
                List<Object> result = frames.children(s);
                expect("unverified split tree", "ok", fault);
                try {
                    frames.targets(s);
                    throw new AssertionError("script projection without challenges");
                } catch (IOException expected) {
                    // Successful query projection alone cannot authorize execution.
                }
                for (String id : List.of("local", "out", "nested", "back")) {
                    s.challenge(id, "proof-" + id);
                }
                var targets = frames.targets(s);
                expect("OOPIF owner", "out", targets.get(2).owner);
                expect("exact embedded frame", true, targets.get(2).present(remote));
                expect("child cannot move", false,
                        targets.get(2).present(branch("nested", "N", "other")));
                expect("replacement rejected", false,
                        targets.get(2).present(branch("nested", "new", "out")));
                expect("wrong sibling", false,
                        targets.get(2).present(branch("other", "N", "out")));
                expect("same logical ID as webNavigation", ((Map<?, ?>) result.get(1)).get("id"),
                        targets.get(1).row.get("id"));
                expect("proof remains private", false, targets.get(2).row.containsValue("proof-nested"));
                for (int i = 0; i < result.size(); ++i) {
                    Map<?, ?> node = (Map<?, ?>) result.get(i);
                    expect("renderer " + i, i == 0 || i == 3 ? 7 : 11, node.get("processId"));
                    expect("actual parent " + i, i == 0 ? 0 : ((Map<?, ?>) result.get(i - 1)).get("id"),
                            node.get("parent"));
                    expect("opaque child row", 5, node.size());
                }
            } catch (java.io.IOException error) {
                if (fault.equals("ok")) throw error;
            }
        }
    }

    private static void frameTreeIdentity() throws Exception {
        Object main = new Object();
        var seen = new java.lang.ref.WeakReference<>(main);
        ChildHistory commit = new ChildHistory(3, false, false);
        expect("child entry appended", true, commit.advances(3, 4, 5, seen, main));
        expect("entry not guessed from delta", true, commit.advances(3, 1, 5, seen, main));
        expect("old primary", false, commit.advances(3, 4, 5, seen, new Object()));
        expect("unknown entry", false, commit.advances(-1, 4, 5, seen, main));
        expect("unknown primary", false, commit.advances(3, 4, 5, seen, null));
        expect("late child entry", false, commit.advances(2, 4, 5, seen, main));
        expect("same index", false, commit.advances(3, 3, 4, seen, main));
        expect("out of range", false, commit.advances(3, 4, 4, seen, main));
        expect("replacement", false, new ChildHistory(3, false, true).matches(3));
        expect("main navigation", false, new ChildHistory(3, true, false).matches(3));
        HostFrameTree frames = new HostFrameTree();
        splitFrameTree(frames);
        var child = branch("a", "document1", "main");
        var sibling = branch("b", "document2", "main");
        List<Object> pair = frames.children(tree(List.of(child, sibling)), "main", "commit", 3, 7);
        Map<?, ?> first = (Map<?, ?>) pair.get(0);
        Map<?, ?> second = (Map<?, ?>) pair.get(1);
        expect("same URL different frame", false, first.get("id").equals(second.get("id")));
        expect("same URL different document", false,
                first.get("document").equals(second.get("document")));
        Map<?, ?> again = (Map<?, ?>) frames.children(tree(List.of(child)), "main", "commit", 2, 7).get(0);
        expect("stable aliases", first, again);
        var nested = Map.<String, Object>of("frame", child.get("frame"),
                "childFrames", List.of(branch("inner", "nested", "a")));
        List<Object> moved = frames.children(tree(List.of(sibling, nested)), "main", "commit", 4, 7);
        expect("sibling identity after reorder", second, moved.get(0));
        expect("parent identity after reorder", first, moved.get(1));
        expect("nested frame references actual parent", first.get("id"),
                ((Map<?, ?>) moved.get(2)).get("parent"));
        var other = new HostFrameTree().children(tree(List.of(nested)), "main", "commit", 3, 7);
        expect("no document replay across host instances", false,
                first.get("document").equals(((Map<?, ?>) other.get(0)).get("document")));
        expect("no sibling alias across host instances", false,
                first.get("id").equals(((Map<?, ?>) other.get(0)).get("id")));
        Map<?, ?> reloaded = (Map<?, ?>) frames.children(
                tree(List.of(branch("a", "document3", "main"))), "main", "commit", 2, 7).get(0);
        expect("frame survives reload", first.get("id"), reloaded.get("id"));
        expect("document expires on reload", false,
                first.get("document").equals(reloaded.get("document")));
        for (var invalid : List.of(tree(List.of(child, child)),
                tree(List.of(branch("b", "doc", "unknown"))), tree(List.of()),
                tree(List.of(branch("main", "doc", "main"))),
                Map.<String, Object>of("frame", Map.of("id", "main", "loaderId", "stale"),
                        "childFrames", List.of(child)))) {
            try {
                frames.children(invalid, "main", "commit", 2, 7);
                expect("invalid tree accepted", true, false);
            } catch (java.io.IOException expected) {
                // An incomplete or ambiguous tree is not a partial success.
            }
        }
    }

    // ------------------------------------------------------------------
    // NavigationMirror
    // ------------------------------------------------------------------

    /** Two entries with the same URL stay distinct because identity is the id. */
    private static void navigationMirrorIdentity() {
        NavigationMirror mirror = new NavigationMirror();
        String url = "chrome-native://extensions/?id=abc";
        mirror.beginMirror(10, url);
        expect("first same-URL mirror", 10, mirror.completeMirror(0, 1, url));
        mirror.beginMirror(20, url);
        expect("second same-URL mirror", 20, mirror.completeMirror(1, 2, url));

        expect("host 0 -> runtime 10", 10, mirror.runtimeEntryForHost(0));
        expect("host 1 -> runtime 20", 20, mirror.runtimeEntryForHost(1));
        expect("runtime 20 -> host 1", 1, mirror.hostEntryForRuntime(20));
        expect("runtime 20 -> host 1 (by another id)", 1,
                mirror.hostEntryForRuntime(20));
        expect("unknown runtime id", NavigationMirror.NONE,
                mirror.hostEntryForRuntime(999));
        expect("unknown host index", NavigationMirror.NONE,
                mirror.runtimeEntryForHost(9));

        // A host-led entry with no runtime counterpart yet maps when the
        // runtime reports its commit, not when the request is sent.
        mirror.beginHostLedNavigation(2, "chrome-native://extensions/?id=zz");
        expect("host-led accepted", true,
                mirror.completeHostLedNavigation(
                        30, "chrome-native://extensions/?id=zz"));
        expect("host-led mapping", 30, mirror.runtimeEntryForHost(2));
        expect("host-led mapping reverse", 2, mirror.hostEntryForRuntime(30));
    }

    /** Pending mirrors complete in order; cancellations leave no identity. */
    private static void navigationMirrorPendingCorrelation() {
        NavigationMirror mirror = new NavigationMirror();
        mirror.beginMirror(10, "chrome-native://extensions/a");
        mirror.beginMirror(20, "chrome-native://extensions/b");
        expect("first pending completes", 10,
                mirror.completeMirror(0, 2, "chrome-native://extensions/a"));
        expect("second pending completes", 20,
                mirror.completeMirror(1, 2, "chrome-native://extensions/b"));
        expect("pending queue drained", false, mirror.hasPendingMirror());

        // A cancelled mirror must not map anything later, even at the same URL.
        mirror.beginMirror(30, "chrome-native://extensions/c");
        mirror.cancelMirror(30);
        expect("cancelled mirror does not complete", NavigationMirror.NONE,
                mirror.completeMirror(2, 3, "chrome-native://extensions/c"));
        expect("cancelled mirror drained", false, mirror.hasPendingMirror());

        // A host-led request whose runtime answer never comes is dropped too.
        mirror.beginHostLedNavigation(3, "chrome-native://extensions/d");
        expect("host-led is pending", true, mirror.hasPendingHostLedNavigation());
        mirror.cancelHostLedNavigation();
        expect("host-led cancelled", false, mirror.hasPendingHostLedNavigation());
        expect("cancelled host-led maps nothing", NavigationMirror.NONE,
                mirror.runtimeEntryForHost(3));

        // Completing a mirror clears a stale host-led request: the commit that
        // arrived is the authority.
        mirror.beginHostLedNavigation(4, "chrome-native://extensions/e");
        mirror.beginMirror(40, "chrome-native://extensions/f");
        expect("mirror completes while host-led pending", 40,
                mirror.completeMirror(5, 6, "chrome-native://extensions/f"));
        expect("mirror completion clears host-led", false,
                mirror.hasPendingHostLedNavigation());

        // Pending mirrors are bounded; the oldest is dropped, never the newest.
        NavigationMirror bounded = new NavigationMirror();
        for (int i = 0; i < 20; i++) {
            bounded.beginMirror(100 + i, "chrome-native://extensions/p" + i);
        }
        expect("bounded queue drops oldest", NavigationMirror.NONE,
                bounded.completeMirror(0, 1, "chrome-native://extensions/p0"));
        expect("bounded queue keeps newest", 119,
                bounded.completeMirror(1, 2, "chrome-native://extensions/p19"));
    }

    /** Forward mappings are dropped only for a new navigation, not history. */
    private static void navigationMirrorPruning() {
        NavigationMirror mirror = new NavigationMirror();
        mirror.beginMirror(10, "chrome-native://extensions/0");
        mirror.completeMirror(0, 4, "chrome-native://extensions/0");
        mirror.beginMirror(20, "chrome-native://extensions/1");
        mirror.completeMirror(1, 4, "chrome-native://extensions/1");
        mirror.beginMirror(30, "chrome-native://extensions/3");
        mirror.completeMirror(3, 4, "chrome-native://extensions/3");

        // Back/Forward keeps every entry mapping.
        mirror.onHostChosenCommit(0, 4, NavigationMirror.TRANSITION_FORWARD_BACK);
        expect("forward-back keeps entry 1", 20, mirror.runtimeEntryForHost(1));
        expect("forward-back keeps entry 3", 30, mirror.runtimeEntryForHost(3));

        // Reload keeps every entry mapping too.
        mirror.onHostChosenCommit(1, 4, NavigationMirror.TRANSITION_RELOAD);
        expect("reload keeps entry 3", 30, mirror.runtimeEntryForHost(3));

        // A new navigation at index 2 truncates everything after it.
        mirror.onHostChosenCommit(2, 3, 0);
        expect("new navigation keeps index 0", 10, mirror.runtimeEntryForHost(0));
        expect("new navigation keeps index 1", 20, mirror.runtimeEntryForHost(1));
        expect("new navigation drops index 3", NavigationMirror.NONE,
                mirror.runtimeEntryForHost(3));

        // Reset wipes the identity space (a new runtime page).
        mirror.reset();
        expect("reset drops index 0", NavigationMirror.NONE,
                mirror.runtimeEntryForHost(0));
        expectSnapshotEmpty(mirror);
    }

    /**
     * Independent management tabs never share identity; late or superseded
     * host commits map nothing; a replaced host entry loses its old identity.
     */
    private static void navigationMirrorIsolationAndLateCommits() {
        NavigationMirror first = new NavigationMirror();
        NavigationMirror second = new NavigationMirror();
        String url = "chrome-native://extensions/?id=abc";
        first.beginMirror(10, url);
        second.beginMirror(10, url);
        expect("tab 1 mirrors the same URL", 10, first.completeMirror(0, 1, url));
        expect("tab 2 mirrors the same URL", 10, second.completeMirror(0, 1, url));
        expect("tab 1 mapping", 10, first.runtimeEntryForHost(0));
        expect("tab 2 mapping", 10, second.runtimeEntryForHost(0));
        expect("tab 1 never sees tab 2's epoch", 2L, first.epoch());

        // Two runtime commits raced; the host committed the second first.
        NavigationMirror late = new NavigationMirror();
        late.beginMirror(40, "chrome-native://extensions/a");
        late.beginMirror(50, "chrome-native://extensions/b");
        expect("later commit completes first", 50,
                late.completeMirror(1, 2, "chrome-native://extensions/b"));
        expect("superseded commit maps nothing", NavigationMirror.NONE,
                late.completeMirror(0, 2, "chrome-native://extensions/a"));
        expect("superseded commit leaves no mapping", NavigationMirror.NONE,
                late.runtimeEntryForHost(0));

        // A new navigation at a mapped host index replaces that entry.
        NavigationMirror replace = new NavigationMirror();
        replace.beginMirror(60, "chrome-native://extensions/x");
        replace.completeMirror(3, 4, "chrome-native://extensions/x");
        expect("entry mapped before replacement", 60, replace.runtimeEntryForHost(3));
        replace.onHostChosenCommit(3, 4, 0);
        expect("new navigation drops the replaced entry", NavigationMirror.NONE,
                replace.runtimeEntryForHost(3));
    }

    private static void expectSnapshotEmpty(NavigationMirror mirror) {
        Map<Integer, Integer> snapshot = mirror.snapshot();
        if (!snapshot.isEmpty()) {
            fail("reset", "snapshot not empty: " + snapshot);
        }
    }

    // ------------------------------------------------------------------
    // HostTabContext
    // ------------------------------------------------------------------

    private static HostTabContext context(long docGen, long navGen, String session,
                                          long sessionGen) {
        return new HostTabContext(1, -1, 7, 70, 3, 2, navGen, docGen,
                "https://example.com/", "Example", true, true, false,
                session, sessionGen);
    }

    /** One tab identity with explicit profile/tab/logical/tab-generation. */
    private static HostTabContext tabContext(long profileId, int tabId, long logicalId,
                                             long tabGeneration) {
        return new HostTabContext(profileId, -1, tabId, logicalId, tabGeneration,
                0, 1, 1, "https://example.com/", "Example", true, true,
                profileId == 2, "s1", 1);
    }

    /** URL equality is not document identity; generations are. */
    private static void hostTabContextIdentity() {
        HostTabContext a = context(4, 4, "s1", 1);
        HostTabContext same = context(4, 4, "s1", 1);
        HostTabContext newDocument = context(5, 5, "s1", 1);
        HostTabContext newNavigation = context(4, 5, "s1", 1);
        expect("same document", true, a.sameDocumentAs(same));
        expect("same URL, new document", false, a.sameDocumentAs(newDocument));
        // pushState/replaceState keep the document generation: a new
        // navigation inside the same document must stay SAME at document level
        // while its navigation identity is DIFFERENT.
        expect("same document, new navigation", true,
                a.sameDocumentAs(newNavigation));
        expect("same document, new navigation identity", HostTabContext.Identity.DIFFERENT,
                a.navigationIdentity(newNavigation));
        expect("same document, same navigation identity", HostTabContext.Identity.SAME,
                a.navigationIdentity(same));
        expect("null is not the same document", false, a.sameDocumentAs(null));
        expect("null identity is unknown", HostTabContext.Identity.UNKNOWN,
                a.documentIdentity(null));

        // Unknown generation counters (including 0/0) are not evidence of
        // sameness and never authorize a document-scoped operation.
        HostTabContext unknown = context(0, 0, "s1", 1);
        HostTabContext unknownToo = context(0, 0, "s1", 1);
        expect("unknown generations are not the same document", false,
                unknown.sameDocumentAs(unknownToo));
        expect("unknown generations are UNKNOWN", HostTabContext.Identity.UNKNOWN,
                unknown.documentIdentity(unknownToo));
        expect("unknown navigation identity", HostTabContext.Identity.UNKNOWN,
                unknown.navigationIdentity(unknownToo));
        expect("unknown document is unidentified", false, unknown.hasIdentifiedDocument());
        expect("known document is identified", true, a.hasIdentifiedDocument());
        expect("unknown generations are stale", true,
                unknown.isStaleAgainst(unknownToo));

        expect("fresh snapshot is not stale", false, a.isStaleAgainst(same));
        expect("null current makes snapshot stale", true, a.isStaleAgainst(null));
        expect("older session generation is stale", true,
                a.isStaleAgainst(context(4, 4, "s1", 2)));
        expect("other session is stale", true, a.isStaleAgainst(context(4, 4, "s2", 1)));
        expect("older document is stale", true, a.isStaleAgainst(newDocument));
        // A request captured for the previous navigation of the same document
        // must not be delivered against the new one.
        expect("previous navigation is stale", true,
                a.isStaleAgainst(newNavigation));
        expect("same navigation is not stale", false, a.isStaleAgainst(same));
        expect("runtime session is identified", true, a.hasRuntimeSession());
        expect("empty runtime session is not identified", false,
                context(4, 4, "", 0).hasRuntimeSession());
        expect("same document is authorized", true, a.authorizesDocument(same));
        expect("pushState keeps document authority", true,
                a.authorizesDocument(newNavigation));
        expect("new document revokes authority", false,
                a.authorizesDocument(newDocument));
        expect("unknown generation revokes authority", false,
                unknown.authorizesDocument(unknownToo));
        expect("sync transfer to another session is unauthorized", false,
                a.authorizesDocument(context(4, 4, "s1", 2)));
        expect("null current is unauthorized", false, a.authorizesDocument(null));

        // A closed and reopened tab may reuse Chrome's host tab id; the tab
        // generation (and logical id) is what keeps the two apart.
        HostTabContext original = tabContext(1, 7, 70, 3);
        expect("reused host tab id, new generation", false,
                original.sameDocumentAs(tabContext(1, 7, 71, 4)));
        expect("same tab identity in a different profile", false,
                original.sameDocumentAs(tabContext(2, 7, 70, 3)));
        expect("identical identity", true,
                original.sameDocumentAs(tabContext(1, 7, 70, 3)));

        expect("origin is lower-case host", "https://example.com",
                HostTabContext.originOf("HTTPS://Example.COM/path?q=1"));
        expect("opaque scheme has no origin", null,
                HostTabContext.originOf("chrome-native://extensions/"));
        expect("missing URL has no origin", null, HostTabContext.originOf(""));
    }

    // ------------------------------------------------------------------
    // NativePageSemantics
    // ------------------------------------------------------------------

    interface FakeNativePage {
        void reload();
        void download();
        void notifyHidingWithBack();
    }

    private static void nativePageSemanticsClassification() {
        List<String> names = new java.util.ArrayList<>(
                NativePageSemantics.sameShapeSlots(FakeNativePage.class));
        java.util.Collections.sort(names);
        expect("same-shape slots", "[download, notifyHidingWithBack, reload]",
                names.toString());

        String tabImpl = "org.chromium.chrome.browser.tab.TabImpl";
        // A resolved slot is decisive; no other same-shape slot is refresh.
        expect("resolved reload", NativePageSemantics.RELOAD,
                NativePageSemantics.classify("reload", true, "reload",
                        tabImpl, tabImpl, true));
        expect("resolved download ignored", NativePageSemantics.IGNORE,
                NativePageSemantics.classify("download", true, "reload",
                        tabImpl, tabImpl, true));

        // Without bytecode evidence the immediate caller is the signal.
        expect("caller fallback reload", NativePageSemantics.RELOAD,
                NativePageSemantics.classify("reload", true, null,
                        tabImpl, tabImpl, true));
        expect("caller fallback other caller", NativePageSemantics.IGNORE,
                NativePageSemantics.classify("reload", true, null,
                        "org.chromium.chrome.browser.toolbar.X", tabImpl, true));
        expect("ambiguous scan disables fallback", NativePageSemantics.IGNORE,
                NativePageSemantics.classify("reload", true, null,
                        tabImpl, tabImpl, false));
        expect("wrong shape ignored", NativePageSemantics.IGNORE,
                NativePageSemantics.classify("reload", false, "reload",
                        tabImpl, tabImpl, true));

        NativePageSemantics.Resolution pending =
                NativePageSemantics.unresolved("scan pending");
        expect("unresolved never guesses a slot", null, pending.reloadMethodName);
        expect("unresolved allows caller identity", true,
                pending.callerFallbackAllowed);
        expect("unresolved is not resolved", false, pending.resolved);
    }

    // ------------------------------------------------------------------

    private static Map<String, Object> part(byte[] data, int offset) {
        byte[] chunk = Arrays.copyOfRange(data, offset, Math.min(data.length, offset + 60 * 1024));
        return Map.of("scriptOffset", offset, "scriptBytes", data.length,
                "scriptPart", Base64.getEncoder().encodeToString(chunk));
    }

    private static void scriptTransfer() throws Exception {
        String text = "a".repeat(60 * 1024 - 3) + "网页";
        byte[] data = ("[\"" + text + "\",\"second\"]").getBytes(StandardCharsets.UTF_8);
        List<?> files = ContentScriptBundle.read(part(data, 0), offset -> part(data, offset));
        expect("UTF-8 character crossing a part boundary", true, files.equals(List.of(text, "second")));
        expect("inline scripts", List.of("one"), ContentScriptBundle.read(
                Map.of("scripts", List.of("one")), offset -> { throw new AssertionError(); }));
        for (Map<String, Object> invalid : List.<Map<String, Object>>of(
                part(data, 0), part(data, 60 * 1024 + 1),
                part(Arrays.copyOf(data, data.length - 1), 60 * 1024),
                Map.of("scriptBytes", 2097153, "scriptOffset", 61440, "scriptPart", "AA=="),
                Map.of("scriptBytes", data.length, "scriptOffset", 61440, "scriptPart", ""),
                Map.of("scripts", List.of("bad")))) {
            try {
                ContentScriptBundle.read(part(data, 0), offset -> invalid);
                fail("script transfer", "accepted inconsistent continuation");
            } catch (IOException expected) {
                // No partial source returned to the executor.
            }
        }
    }

    private static void expect(String what, Object want, Object got) {
        if (want == null ? got == null : want.equals(got)) {
            System.out.println("[ok] " + what + " -> " + got);
            return;
        }
        fail(what, "expected " + want + ", got " + got);
    }

    private static void fail(String what, String detail) {
        failures++;
        System.err.println("[FAIL] " + what + ": " + detail);
    }
}
