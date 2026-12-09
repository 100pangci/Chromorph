# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Runtime-level PoCs for two engine capabilities the Phase 5.0 plan needs.

These are *engine-runtime* PoCs, not host grafts. They run against the
reference runtime APK (a full Chromium with the extension system compiled in)
and prove that the engine's own Chromium code, not a mock and not a JS
re-implementation, does the work:

  DNR      Static declarativeNetRequest rules are compiled and evaluated by
           Chromium's own DNR engine. A broad block rule, a higher-priority
           allow rule and a redirect rule are exercised against a real page
           served over loopback. A disable/re-enable control proves the block
           came from the extension and not from the network stack.

  tabs     chrome.tabs lifecycle events reach an MV3 service worker. A tab is
           created, activated, navigated and closed over CDP; the worker's
           event log in chrome.storage.local must contain created/activated/
           removed for it. This is the engine-side half of the event bridge;
           the official-Chrome host half remains blocked on a rebuild (see
           docs/architecture/engine-host-graft.md).

Both PoCs temporarily replace the messaging fixture at its install path,
because the reference build consumes exactly one --load-extension switch per
process and the bootstrap's extracted fixture wins the command-line map
(repeated switches with the same name are last-wins). The path -- and
therefore the extension id -- is unchanged. The messaging fixture is restored
and verified at the end of each phase; a failed restore is a failed PoC.

The DNR redirect target is fixed at 127.0.0.1:8137 because static rules are
fixed JSON. --port must match the fixture when changed.

    python tests/reference-acceptance/run_engine_pocs.py --skip-install

Exit codes: 0 both PoCs passed, 1 a PoC failed, 2 could not run.
"""

from __future__ import annotations

import argparse
import functools
import json
import sys
import threading
import time
import uuid
from http.server import ThreadingHTTPServer
from pathlib import Path

THIS_DIR = Path(__file__).resolve().parent
REPO_ROOT = THIS_DIR.parents[1]
sys.path.insert(0, str(THIS_DIR))
sys.path.insert(0, str(REPO_ROOT))

from tools.lib import cem_common as cc  # noqa: E402
import cdp  # noqa: E402
import run_acceptance as ra  # noqa: E402

POC_FIXTURES = REPO_ROOT / "tests" / "fixtures" / "extensions"
DNR_FIXTURE = POC_FIXTURES / "dnr"
TABS_FIXTURE = POC_FIXTURES / "tabs"
DEFAULT_PORT = 8137

DNR_FETCH_EXPR = r"""
(async function () {
  const names = ['allowed.txt', 'blocked.txt', 'redirect-me.txt'];
  const out = {};
  for (const name of names) {
    try {
      const response = await fetch(name + '?poc=' + Date.now(),
                                   {cache: 'no-store'});
      const body = await response.text();
      out[name] = {ok: true, status: response.status, body: body.trim(),
                   url: response.url};
    } catch (error) {
      out[name] = {ok: false, error: String(error)};
    }
  }
  return JSON.stringify(out);
})()
"""

BLOCKED_ONLY_EXPR = r"""
(async function () {
  try {
    const response = await fetch('blocked.txt?poc=' + Date.now(),
                                 {cache: 'no-store'});
    const body = await response.text();
    return JSON.stringify({ok: true, status: response.status,
                           body: body.trim()});
  } catch (error) {
    return JSON.stringify({ok: false, error: String(error)});
  }
})()
"""


class PocRun:
    def __init__(self, args):
        self.args = args
        self.checks: list[dict] = []
        self.evidence: dict = {"dnr": {}, "tabs": {}}
        self.run_id = uuid.uuid4().hex[:8]

    def record(self, name: str, ok: bool, detail: str,
               evidence: dict | None = None) -> bool:
        self.checks.append({"name": name, "status": "pass" if ok else "fail",
                            "detail": detail})
        print(f"[{'OK' if ok else 'FAIL'}] {name}: {detail}")
        if evidence is not None:
            self.evidence.setdefault(name, evidence)
        return ok

    # -- device plumbing ----------------------------------------------------

    def push_files(self, local_dir: Path, names: list[str]) -> dict:
        staging = f"/data/local/tmp/cem-poc-{self.run_id}"
        ra.adb_shell(self.serial, f"mkdir -p {staging}")
        for name in names:
            proc = ra.adb("push", str(local_dir / name),
                          f"{staging}/{name}", timeout=60,
                          serial=self.serial)
            if proc.returncode != 0:
                raise cc.CemError(f"push {name} failed: {proc.stdout}"
                                  f"{proc.stderr}")
        copies = " && ".join(
            f"cp {staging}/{name} {ra.EXTENSION_SUBDIR}/{name}"
            for name in names)
        hashes = " ".join(f"{ra.EXTENSION_SUBDIR}/{name}" for name in names)
        proc = ra.adb_shell(
            self.serial,
            f"run-as {self.args.package} sh -c 'cd "
            f"{ra.package_data_dir(self.args.package)} && {copies} && "
            f"sha256sum {hashes}'")
        ra.adb_shell(self.serial, f"rm -rf {staging}")
        if proc.returncode != 0:
            raise cc.CemError(f"copy {names} failed: {proc.stdout}"
                              f"{proc.stderr}")
        remote: dict[str, str] = {}
        for line in proc.stdout.splitlines():
            parts = line.split()
            if len(parts) == 2:
                remote[Path(parts[1]).name] = parts[0]
        for name in names:
            local_sha = cc.sha256_file(local_dir / name)
            if remote.get(name) != local_sha:
                raise cc.CemError(f"{name} did not round-trip: local "
                                  f"{local_sha} remote {remote.get(name)}")
        return remote

    def wait_registry(self, ext_id: str, predicate, *, timeout: float = 25.0
                      ) -> dict | None:
        deadline = time.time() + timeout
        entry = None
        while time.time() < deadline:
            entry = ra.find_extension(
                ra.registry_snapshot(self.runtime), ext_id)
            if entry is not None and predicate(entry):
                return entry
            time.sleep(1)
        return None

    def clear_tab_events(self, sw: dict) -> str:
        """Drop event keys from earlier PoC runs, so the next log is this run."""
        c = self.runtime.cdp
        session = c.attach(sw["targetId"])
        c.call("Runtime.enable", session_id=session)
        expr = (
            "new Promise(function(resolve){chrome.storage.local.get(null,"
            "function(v){var keys=Object.keys(v||{}).filter(function(k){"
            "return k.indexOf('cem_tab_event_')===0;});"
            "chrome.storage.local.remove(keys,function(){"
            "resolve(String(keys.length));});});})")
        res = c.call("Runtime.evaluate",
                     {"expression": expr, "awaitPromise": True,
                      "returnByValue": True}, session_id=session,
                     timeout=20)
        if res.get("exceptionDetails"):
            raise cc.CemError(f"clearing the tab event log failed: "
                              f"{res['exceptionDetails']}")
        return str((res.get("result") or {}).get("value"))

    def fetch_page(self, url: str, expression: str,
                   *, timeout: float = 60.0) -> dict:
        runtime = self.runtime
        tid = runtime.cdp.create_target(url)
        page = cdp.Page(runtime.cdp, tid)
        try:
            deadline = time.time() + 20
            while time.time() < deadline:
                try:
                    if page.eval_value("document.readyState") == "complete":
                        break
                except cdp.CDPError:
                    pass
                time.sleep(0.3)
            raw = page.eval_value(expression, await_promise=True,
                                  timeout=timeout)
            return json.loads(raw) if raw else {}
        finally:
            page.close_target()

    # -- phases -------------------------------------------------------------

    def phase_dnr(self) -> bool:
        ext_id = self.extension_id
        self.push_files(DNR_FIXTURE, ["manifest.json", "rules.json"])
        ext = ra.ExtensionsPage(self.runtime)
        ok = True
        try:
            ext.ensure_developer_mode()
            result = ext.reload(ext_id)
            if (result or {}).get("lastError"):
                return self.record("dnr.reload", False,
                                   f"reload failed: {result}")
            entry = self.wait_registry(
                ext_id, lambda e: e.get("name") == "CEM DNR Fixture")
            ok &= self.record(
                "dnr.registered", entry is not None,
                f"registry holds CEM DNR Fixture as "
                f"{entry.get('location') if entry else None} "
                f"{entry.get('registry_status') if entry else None}",
                entry)
            if entry is None:
                return False
            results = self.fetch_page(
                f"http://127.0.0.1:{self.port}/index.html?poc=dnr",
                DNR_FETCH_EXPR)
            self.evidence["dnr"]["requests"] = results
            blocked = results.get("blocked.txt") or {}
            allowed = results.get("allowed.txt") or {}
            redirected = results.get("redirect-me.txt") or {}
            ok &= self.record(
                "dnr.block", not blocked.get("ok"),
                f"blocked.txt request failed as required: "
                f"{blocked.get('error', 'unexpectedly succeeded')}",
                blocked)
            ok &= self.record(
                "dnr.allow",
                allowed.get("ok") and allowed.get("body") == "ALLOWED_BY_DNR",
                f"allowed.txt request succeeded through the priority-2 "
                f"allow rule: {allowed}",
                allowed)
            ok &= self.record(
                "dnr.redirect",
                redirected.get("ok")
                and redirected.get("body") == "ALLOWED_BY_DNR"
                and str(redirected.get("url", "")).endswith("allowed.txt"),
                f"redirect-me.txt landed on allowed.txt: {redirected}",
                redirected)
            # Control: with the extension disabled the same blocked request
            # must succeed. Without this, a proxy or a bad page would look
            # like DNR.
            disable = ext.set_enabled(ext_id, False)
            if (disable or {}).get("lastError"):
                ok &= self.record("dnr.control_disable", False,
                                  f"setEnabled(false) failed: {disable}")
            else:
                self.wait_registry(
                    ext_id, lambda e: e.get("registry_status") == "DISABLED")
                control = self.fetch_page(
                    f"http://127.0.0.1:{self.port}/index.html?poc=control",
                    BLOCKED_ONLY_EXPR)
                self.evidence["dnr"]["control"] = control
                ok &= self.record(
                    "dnr.control", bool(control.get("ok")),
                    "with the extension disabled blocked.txt succeeds, so "
                    f"the block is DNR's: {control}",
                    control)
                enable = ext.set_enabled(ext_id, True)
                if (enable or {}).get("lastError"):
                    ok &= self.record("dnr.control_enable", False,
                                      f"setEnabled(true) failed: {enable}")
                else:
                    self.wait_registry(
                        ext_id, lambda e: e.get("registry_status") == "ENABLED")
                    ok &= self.record(
                        "dnr.control_enable", True,
                        "the extension was re-enabled after the control")
        finally:
            ext.close()
        return ok

    def phase_tabs(self) -> bool:
        ext_id = self.extension_id
        self.push_files(TABS_FIXTURE, ["manifest.json", "sw.js"])
        ext = ra.ExtensionsPage(self.runtime)
        ok = True
        try:
            ext.ensure_developer_mode()
            result = ext.reload(ext_id)
            if (result or {}).get("lastError"):
                return self.record("tabs.reload", False,
                                   f"reload failed: {result}")
            entry = self.wait_registry(
                ext_id, lambda e: e.get("name") == "CEM Tabs Event Fixture")
            ok &= self.record(
                "tabs.registered", entry is not None,
                f"registry holds CEM Tabs Event Fixture as "
                f"{entry.get('location') if entry else None} "
                f"{entry.get('registry_status') if entry else None}",
                entry)
            if entry is None:
                return False
            # onCreated is only delivered if the worker is already listening.
            # A reload returns before the worker necessarily starts (the
            # onInstalled dispatch races the reload callback), so wait for the
            # worker target first; otherwise the very first event of the run
            # is missed and the log looks like Chrome never created the tab.
            sw = None
            deadline = time.time() + 20
            while time.time() < deadline:
                sw = ra.find_service_worker(self.runtime, ext_id, timeout=5)
                if sw is not None:
                    break
                time.sleep(1)
            ok &= self.record(
                "tabs.worker_running", sw is not None,
                f"the MV3 service worker target exists before the tab is "
                f"driven ({sw.get('url') if sw else 'not found'})",
                sw)
            if sw is not None:
                cleared = self.clear_tab_events(sw)
                self.evidence["tabs"]["cleared_events"] = cleared
                self.record(
                    "tabs.clear", True,
                    f"removed {cleared} event key(s) left by earlier runs")
            # Drive a real tab: create -> activate -> navigate -> close.
            tid = self.runtime.cdp.create_target("about:blank")
            self.runtime.cdp.call("Target.activateTarget", {"targetId": tid})
            page = cdp.Page(self.runtime.cdp, tid)
            time.sleep(1)
            page.navigate(f"http://127.0.0.1:{self.port}/index.html?poc=tabs")
            time.sleep(2)
            page.close_target()
            time.sleep(1)
            self.runtime.cdp.call("Target.activateTarget",
                                  {"targetId": ext.target_id})
            # Wait for the worker to have persisted the events.
            deadline = time.time() + 25
            log: list = []
            while time.time() < deadline:
                sw = ra.find_service_worker(self.runtime, ext_id, timeout=5)
                if sw:
                    try:
                        values = ra.read_extension_storage(
                            self.runtime, sw["targetId"]).get("values") or {}
                        log = [v for key, v in values.items()
                               if key.startswith("cem_tab_event_")]
                        log.sort(key=lambda event: event.get("t", 0))
                    except (cc.CemError, cdp.CDPError):
                        log = []
                events = {e.get("event") for e in log}
                if {"created", "activated", "removed"} <= events:
                    break
                time.sleep(1)
            self.evidence["tabs"]["event_log"] = log
            events = {e.get("event") for e in log}
            ok &= self.record(
                "tabs.events", {"created", "activated", "removed"} <= events,
                f"service worker saw tab events {sorted(events)}",
                {"events": log})
            # The id in the SW log must be the numeric id Chrome assigned, and
            # a created tab must be the one that was later removed. Matching
            # the pair by id (not by position) keeps this true even though
            # the harness itself opens and closes helper tabs.
            created = [e for e in log if e.get("event") == "created"]
            removed = [e for e in log if e.get("event") == "removed"]
            created_ids = {e.get("id") for e in created
                           if isinstance(e.get("id"), int)}
            match = any(isinstance(e.get("id"), int)
                        and e.get("id") in created_ids for e in removed)
            ok &= self.record(
                "tabs.ids", match,
                f"a tab created and later removed shares the same numeric id "
                f"(created {sorted(created_ids)}, removed "
                f"{[e.get('id') for e in removed]})",
                {"created": created, "removed": removed})
        finally:
            ext.close()
        return ok

    def restore_messaging_fixture(self) -> bool:
        ra.push_fixture(self.serial, self.args.package, self.run_id)
        ext = ra.ExtensionsPage(self.runtime)
        try:
            ext.ensure_developer_mode()
            result = ext.reload(self.extension_id)
            if (result or {}).get("lastError"):
                return self.record("restore.reload", False,
                                   f"reload failed: {result}")
        finally:
            ext.close()
        entry = self.wait_registry(
            self.extension_id,
            lambda e: e.get("name") == ra.FIXTURE_NAME)
        if entry is None:
            return self.record("restore.registry", False,
                               "the messaging fixture did not come back")
        nonce = uuid.uuid4().hex
        nav = ra.run_navigation(self.runtime, self.extension_id,
                                self.base_url, nonce)
        self.evidence["restore"] = {"stage": nav.stage, "nonce": nonce,
                                    "attrs": nav.attrs}
        return self.record(
            "restore.messaging", nav.stage == "done",
            "the messaging fixture runs again after the PoCs "
            f"(stage={nav.stage})")


def main(argv=None) -> int:
    p = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--apk", type=Path, default=ra.DEFAULT_APK)
    p.add_argument("--package", default=ra.DEFAULT_PACKAGE)
    p.add_argument("--serial", default=None)
    p.add_argument("--port", type=int, default=DEFAULT_PORT,
                   help="fixed loopback port the DNR redirect rule targets")
    p.add_argument("--skip-install", action="store_true")
    p.add_argument("--poc", choices=("all", "dnr", "tabs"), default="all",
                   help="run both PoCs (default) or one, for iteration")
    p.add_argument("--timeout", type=int, default=120)
    p.add_argument("--summary-json", type=Path,
                   default=REPO_ROOT / "artifacts" / "reference-acceptance-pocs.json")
    args = p.parse_args(argv)
    try:
        serial = args.serial or ra.device_serial()
    except ra.EnvError as exc:
        cc.error(str(exc))
        return 2

    run = PocRun(args)
    run.serial = serial
    run.extension_id = ra.extension_id_for_path(
        f"{ra.package_data_dir(args.package)}/{ra.EXTENSION_SUBDIR}")
    run.port = args.port
    run.base_url = f"http://127.0.0.1:{args.port}"
    run.runtime = None
    server = None
    exit_code = 0
    try:
        if not args.skip_install:
            ra.install(serial, args.apk)
        if not ra.adb_shell(serial, f"pm path {args.package}").stdout.strip():
            raise ra.EnvError(f"{args.package} is not installed")
        ra.prepare_device(serial)
        ra.write_flags(serial, args.package)
        ra.start_browser(serial, args.package, timeout=args.timeout)
        # Committed test pages, fixed port because the redirect rule's target
        # is part of a static JSON ruleset.
        handler = functools.partial(ra._QuietHandler,
                                    directory=str(ra.HTTP_ROOT))
        server = ThreadingHTTPServer(("127.0.0.1", args.port), handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        rev = ra.adb("reverse", f"tcp:{args.port}", f"tcp:{args.port}",
                     serial=serial, check=False)
        if rev.returncode != 0:
            raise ra.EnvError(f"adb reverse failed: {rev.stdout}{rev.stderr}")
        run.runtime = ra.Runtime(serial, args.package)
        run.runtime.connect(deadline_s=90)
        results = []
        if args.poc in ("all", "dnr"):
            results.append(run.phase_dnr())
            # Restore before the tabs phase: the tabs fixture replaces the
            # same manifest, and a failed DNR phase must not leave a broken
            # extension for the tabs phase.
            results.append(run.restore_messaging_fixture())
        if args.poc in ("all", "tabs"):
            results.append(run.phase_tabs())
            results.append(run.restore_messaging_fixture())
        exit_code = 0 if all(results) else 1
    except ra.EnvError as exc:
        cc.error(str(exc))
        run.record("environment", False, str(exc))
        exit_code = 2
    except (cc.CemError, cdp.CDPError, OSError) as exc:
        cc.error(str(exc))
        run.record("fatal", False, str(exc))
        exit_code = 1
    finally:
        if run.runtime is not None:
            run.runtime.close()
        ra.adb("reverse", "--remove", f"tcp:{args.port}", check=False,
               serial=serial)
        if server is not None:
            server.shutdown()
            server.server_close()
        report = {
            "schema": "cem.reference-pocs/1",
            "run_id": run.run_id,
            "level": "runtime-pocs",
            "result": "pass" if exit_code == 0 else "fail",
            "checks": run.checks,
            "evidence": run.evidence,
            "extension_id": run.extension_id,
            "package": args.package,
        }
        out_dir = (REPO_ROOT / "artifacts" / "reference-acceptance" / "pocs"
                   / run.run_id)
        cc.save_json(out_dir / "report.json", report)
        compact = {k: report[k] for k in
                   ("schema", "run_id", "result", "checks", "extension_id")}
        try:
            cc.save_json(args.summary_json, compact)
        except OSError as exc:
            cc.warn(f"could not write {args.summary_json}: {exc}")
        print()
        print(f"runtime PoCs: {'PASS' if exit_code == 0 else 'FAIL'}")
        print(f"evidence: {cc.rel(out_dir / 'report.json')}")
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
