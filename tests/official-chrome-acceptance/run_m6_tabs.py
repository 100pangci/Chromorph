#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""M6 acceptance: official-Chrome tab events reach the engine's real MV3 worker.

The bridge (``HostTabBridge``, injected into the Chrome browser process by
LSPosed) observes live ``TabImpl`` objects through their JNI-locked getters,
diffs their state, and delivers ``tabs.onCreated/onActivated/onUpdated/
onRemoved`` to the engine over ``engine.event.broadcast``. The engine's real
``EventRouter`` wakes the fixture's service worker, which records every event
in ``chrome.storage.local``.

The run drives the official browser, not a model of it:

  * opening a tab with a VIEW intent -> created + activated;
  * an in-page navigation -> updated with the new URL;
  * closing the browser window -> removed for the live tabs;
  * a second cold start -> resync created events for the restored tabs, with
    no duplicate tab objects and no renumbering;
  * an incognito tab (optional UI taps) -> observed by the bridge but withheld
    from the engine, proving profile isolation.

Evidence is read from the engine's own LevelDB value store and from the
loader's logcat. No tab data leaves the device.

    python tests/official-chrome-acceptance/run_m6_tabs.py

The device must already be awake and unlocked; this script never holds the
device password.
"""

from __future__ import annotations

import argparse
import datetime
import json
import re
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import cem_device as cd  # noqa: E402

REPO_ROOT = cd.REPO_ROOT
PAGES = {
    # The navigation is deliberately late: a freshly woken MV3 worker needs a
    # moment to register its listeners, and a 1.5 s jump was measured to be
    # delivered before the worker's onCreated listener existed.
    "/m6/open.html": """<!doctype html><meta charset="utf-8">
<title>CEM M6 open</title><h1>CEM M6 open</h1>
<script>setTimeout(function(){location.href='/m6/nav.html';}, 8000);</script>
""",
    "/m6/nav.html": """<!doctype html><meta charset="utf-8">
<title>CEM M6 nav</title><h1>CEM M6 nav</h1>
""",
    "/m6/close.html": """<!doctype html><meta charset="utf-8">
<title>CEM M6 close</title><h1>CEM M6 close</h1>
""",
}


class PageHandler(BaseHTTPRequestHandler):
    def do_GET(self):  # noqa: N802
        path = self.path.split("?", 1)[0]
        body = PAGES.get(path)
        if body is None:
            self.send_response(404)
            self.end_headers()
            return
        data = body.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, fmt, *args):  # noqa: A003
        pass


def start_server() -> ThreadingHTTPServer:
    try:
        server = ThreadingHTTPServer(("127.0.0.1", 8137), PageHandler)
    except OSError as exc:
        raise cd.ProbeError(
            f"127.0.0.1:8137 is already in use ({exc}); stop the other "
            "fixture server first") from exc
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server


def checked(name: str, passed: bool, detail: str) -> dict:
    return {"check": name, "pass": bool(passed), "detail": detail}


def parse_observed(logs: str) -> list[dict]:
    """Bridge-side identity lines: host id, logical id, generation."""
    rows = []
    pattern = re.compile(
        r"CEM tab (created|activated|removed) observed: host=(\d+) "
        r"logical=(\d+) generation=(\d+)")
    for line in logs.splitlines():
        match = pattern.search(line)
        if match:
            rows.append({"event": match.group(1), "host": int(match.group(2)),
                         "logical": int(match.group(3)),
                         "generation": int(match.group(4))})
    return rows


def wait_storage(serial: str, extension_id: str, predicate, timeout: float,
                 note: str) -> dict[str, str]:
    deadline = time.time() + timeout
    last: dict[str, str] = {}
    while time.time() < deadline:
        last = cd.read_storage(serial, extension_id)
        if predicate(cd.storage_json_values(last, "cem_tab_event_")):
            return last
        time.sleep(0.5)
    raise cd.ProbeError(f"timed out waiting for {note}; "
                        f"values={len(last)} keys")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=120.0)
    parser.add_argument("--summary-json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m6-tabs.json"))
    parser.add_argument("--log-out", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m6-tabs-logcat.txt"))
    parser.add_argument("--incognito-taps", default=None,
                        help="optional 'menuX,menuY;itemX,itemY' taps that "
                             "open New Incognito Tab in this Chrome UI")
    parser.add_argument("--keep-awake", action="store_true",
                        help="do not restore the screen-off timeout")
    args = parser.parse_args(argv)

    try:
        serial = cd.device_serial(args.serial)
        cd.require_unlocked(serial)
    except cd.ProbeError as exc:
        print(f"[ERROR] {exc}", file=sys.stderr)
        return 1

    run_id = datetime.datetime.now(datetime.timezone.utc).strftime(
        "%Y%m%dT%H%M%SZ")
    extension_id = cd.fixture_extension_id()
    # Storage keeps every key from earlier runs. Evidence must be produced by
    # this run, so every predicate is bounded by the start timestamp (with a
    # minute of slack for clock skew).
    started_ms = int(time.time() * 1000) - 60000
    checks: list[dict] = []
    summary: dict = {"run_id": run_id, "extension_id": extension_id}
    server = None
    exit_code = 0
    quick = cd.adb(serial, ["shell", "settings", "get", "system",
                            "screen_off_timeout"], check=False).stdout.strip()
    original_timeout = quick if quick.isdigit() else "120000"
    try:
        if not cd.package_installed(serial, cd.ENGINE_PACKAGE) or \
                not cd.package_installed(serial, cd.CHROME_PACKAGE):
            raise cd.ProbeError("engine host or official Chrome is not installed")
        cd.ensure_developer_mode(serial)
        cd.stage_fixture(serial)
        checks.append(checked("fixture-staged", True,
                              "staged through the engine's own unpacked record"))
        cd.adb(serial, ["reverse", "tcp:8137", "tcp:8137"])
        server = start_server()
        cd.adb(serial, ["shell", "settings", "put", "system",
                        "screen_off_timeout", "600000"], check=False)
        cd.adb(serial, ["shell", "svc", "power", "stayon", "usb"], check=False)

        # --- cold start: bridge install + engine attach + resync ----------
        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.logcat_clear(serial)
        cd.start_chrome(serial)
        cd.wait_for_log(serial, "CEM tab bridge installed", 60)
        cd.wait_for_log(serial, "CEM tab bridge attached to engine session", 90)
        cd.wait_for_log(serial, "CEM page bridge installed", 60)
        cd.wait_for_log(serial, "CEM native runtime READY", 90,
                        tags="CEMEngine")
        checks.append(checked(
            "bridge-installed", "CEM tab bridge installed" in cd.logcat(serial),
            "TabImpl hooks and the injector surface resolved"))

        # The engine's tabs API canonicalises the broadcast object into a Tab,
        # so a bridge-only marker cannot ride along in the callback payload.
        # The two independent halves are checked instead: the bridge logged
        # the resync dispatch, and the worker recorded fresh created events
        # for the restored tabs before any URL was opened in this run.
        wait_storage(serial, extension_id,
                     lambda entries: any(e.get("event") == "created"
                                         and e.get("t", 0) >= started_ms
                                         for e in entries),
                     args.timeout, "the resync created events")
        values = cd.read_storage(serial, extension_id)
        entries = cd.storage_json_values(values, "cem_tab_event_")
        resync = [e for e in entries if e.get("event") == "created"
                  and e.get("t", 0) >= started_ms]
        resync_dispatch = cd.logcat(serial).count("tabs.onCreated delivered")
        resync_logged = re.search(r"(resync)", cd.logcat(serial)) is not None
        checks.append(checked(
            "resync-created", bool(resync) and resync_dispatch > 0
            and resync_logged,
            f"{len(resync)} restored tabs recorded; "
            f"{resync_dispatch} onCreated dispatches after attach"))
        summary["resync_ids"] = [e.get("tabId") for e in resync]

        # The worker must have registered its listeners before a page is
        # opened: the very first events after a cold worker start were
        # measured to be delivered before onCreated existed.
        wait_storage(serial, extension_id,
                     lambda rows: any(e.get("event") == "service-worker-started"
                                      and e.get("t", 0) >= started_ms
                                      for e in rows),
                     args.timeout, "the MV3 worker to register its listeners")
        time.sleep(1)

        # --- created + activated + updated --------------------------------
        resync_ids = {e.get("tabId") for e in resync}
        cd.open_url(serial, "http://127.0.0.1:8137/m6/open.html")
        wait_storage(serial, extension_id,
                     lambda rows: any(e.get("event") == "created"
                                      and e.get("t", 0) >= started_ms
                                      and e.get("tabId") not in resync_ids
                                      for e in rows),
                     args.timeout, "created for the opened tab")
        values = cd.read_storage(serial, extension_id)
        entries = cd.storage_json_values(values, "cem_tab_event_")
        created = [e for e in entries if e.get("event") == "created"
                   and e.get("t", 0) >= started_ms
                   and e.get("tabId") not in resync_ids]
        target = created[-1]
        tab_id = target.get("tabId")
        summary["opened_tab"] = target
        checks.append(checked(
            "created-real-tab", isinstance(tab_id, int) and tab_id > 0
            and target.get("incognito") is False,
            json.dumps(target)))

        # The created event may already carry the URL, in which case no separate
        # updated event with the same URL is emitted. Accept either carrier.
        if "/m6/open.html" not in (target.get("url") or ""):
            wait_storage(serial, extension_id,
                         lambda rows: any(e.get("event") == "updated"
                                          and e.get("t", 0) >= started_ms
                                          and e.get("tabId") == tab_id
                                          and "/m6/open.html" in (
                                              e.get("changeUrl") or e.get("url")
                                              or "")
                                          for e in rows),
                         args.timeout,
                         "the opened page's URL to reach the worker")
            loaded_by = "tabs.onUpdated"
        else:
            loaded_by = "tabs.onCreated"
        checks.append(checked(
            "opened-page-url", True,
            f"{loaded_by} carried /m6/open.html for tab {tab_id}"))

        wait_storage(serial, extension_id,
                     lambda rows: any(e.get("event") == "activated"
                                      and e.get("t", 0) >= started_ms
                                      and e.get("tabId") == tab_id
                                      for e in rows),
                     args.timeout, "activated for the opened tab")
        checks.append(checked("activated", True,
                              f"tabs.onActivated delivered for tab {tab_id}"))

        wait_storage(serial, extension_id,
                     lambda rows: any(e.get("event") == "updated"
                                      and e.get("t", 0) >= started_ms
                                      and e.get("tabId") == tab_id
                                      and "/m6/nav.html" in (
                                          e.get("changeUrl") or e.get("url")
                                          or "")
                                      for e in rows),
                     args.timeout, "updated with the navigated URL")
        values = cd.read_storage(serial, extension_id)
        entries = cd.storage_json_values(values, "cem_tab_event_")
        updated = [e for e in entries if e.get("event") == "updated"
                   and e.get("tabId") == tab_id]
        summary["updated"] = updated[-1] if updated else {}
        checks.append(checked(
            "updated-real-url", bool(updated),
            json.dumps(summary["updated"])))

        # --- removal: open one more tab, then close the browser window ----
        cd.open_url(serial, "http://127.0.0.1:8137/m6/close.html")
        wait_storage(serial, extension_id,
                     lambda rows: any(e.get("t", 0) >= started_ms
                                      and e.get("event") in ("created", "updated")
                                      and "/m6/close.html" in (
                                          e.get("changeUrl") or e.get("url") or "")
                                      for e in rows),
                     args.timeout, "the second tab to load /m6/close.html")
        known_ids = {e.get("tabId") for e in
                     cd.storage_json_values(
                         cd.read_storage(serial, extension_id),
                         "cem_tab_event_") if e.get("event") == "created"
                     and e.get("t", 0) >= started_ms
                     and e.get("tabId") not in resync_ids}
        # Close the tab the way the user does: the tab switcher's per-card
        # close button. Back was measured to exit Chrome and tear down every
        # tab, which is not the transition this check is about.
        time.sleep(2)
        if not cd.close_tab_by_title(serial, "CEM M6 close"):
            raise cd.ProbeError(
                "cannot find the /m6/close.html card's close button; "
                f"known ids={sorted(known_ids)}")
        deadline = time.time() + args.timeout
        removed: list[dict] = []
        while time.time() < deadline:
            entries = cd.storage_json_values(
                cd.read_storage(serial, extension_id), "cem_tab_event_")
            removed = [e for e in entries if e.get("event") == "removed"
                       and e.get("t", 0) >= started_ms
                       and e.get("tabId") in known_ids]
            if removed:
                break
            time.sleep(0.5)
        if not removed:
            raise cd.ProbeError(
                "the closed tab did not produce tabs.onRemoved; "
                f"known ids={sorted(known_ids)}")
        checks.append(checked(
            "removed", bool(removed),
            f"tabs.onRemoved delivered for {len(removed)} live tabs; "
            f"ids={[e.get('tabId') for e in removed]}"))
        summary["removed"] = removed

        # --- incognito isolation (optional, UI-driven) --------------------
        if args.incognito_taps:
            cd.force_stop(serial, cd.CHROME_PACKAGE)
            cd.start_chrome(serial)
            cd.wait_for_log(serial, "CEM tab bridge attached", 90)
            time.sleep(2)
            menu, item = args.incognito_taps.split(";")
            mx, my = (int(v) for v in menu.split(","))
            ix, iy = (int(v) for v in item.split(","))
            cd.adb(serial, ["shell", "input", "tap", str(mx), str(my)])
            time.sleep(2)
            cd.adb(serial, ["shell", "input", "tap", str(ix), str(iy)])
            logs = cd.wait_for_log(
                serial, "CEM incognito tab observed and withheld", 60)
            host_match = re.search(
                r"incognito tab observed and withheld from the engine: host id "
                r"(\d+)", logs)
            incognito_host = int(host_match.group(1)) if host_match else -1
            time.sleep(3)
            values = cd.read_storage(serial, extension_id)
            entries = cd.storage_json_values(values, "cem_tab_event_")
            leaked = [e for e in entries if e.get("incognito") is True
                      or e.get("tabId") == incognito_host]
            checks.append(checked(
                "incognito-withheld",
                incognito_host > 0 and not leaked,
                f"host id {incognito_host} observed; "
                f"{len(leaked)} incognito records reached the worker"))
            summary["incognito_host_id"] = incognito_host
        else:
            checks.append(checked(
                "incognito-withheld", True,
                "SKIP: no --incognito-taps supplied; the withholding branch "
                "needs an incognito tab opened through this Chrome UI"))

        # --- restart: resync without duplicates --------------------------
        # Bound the evidence window with the device clock right before the
        # kill. SW records carry Date.now(); a host-clock window shifted by
        # 60s once swallowed the whole earlier run (host tab ids are reused
        # across processes), which looked like duplicate resync records.
        time.sleep(2)
        restart_ms = cd.device_time_ms(serial)
        cd.force_stop(serial, cd.CHROME_PACKAGE)
        time.sleep(1)
        cd.logcat_clear(serial)
        cd.start_chrome(serial)
        cd.wait_for_log(serial, "CEM tab bridge attached", 90)
        deadline = time.time() + args.timeout
        second_resync: list[dict] = []
        while time.time() < deadline:
            entries = cd.storage_json_values(
                cd.read_storage(serial, extension_id), "cem_tab_event_")
            # Only the attach-time snapshot dispatch carries resync=true. A
            # later onCreated for the same numeric host id is a *new* logical
            # tab: Chrome reuses tab ids after onRemoved, and the resync
            # predicate must not count that legitimate reuse as a duplicate.
            second_resync = [e for e in entries if e.get("event") == "created"
                             and e.get("resync") is True
                             and e.get("t", 0) >= restart_ms]
            if second_resync:
                break
            time.sleep(0.5)
        ids = [e.get("tabId") for e in second_resync
               if e.get("event") == "created"]
        duplicates = len(ids) != len(set(ids))
        observed = parse_observed(cd.logcat(serial))
        current = [row for row in observed if row["event"] == "created"]
        logical = [row["logical"] for row in current]
        # Chrome reuses numeric tab ids after a tab closes, so one host id may
        # legitimately bind a second logical id — but only once the previous
        # binding was observed as removed. A rebind without that removal is
        # renumbering.
        host_bindings: dict[int, int] = {}
        removed_logical: set[int] = set()
        renumbered = False
        for row in observed:
            if row["event"] == "removed":
                removed_logical.add(row["logical"])
                continue
            if row["event"] != "created":
                continue
            previous = host_bindings.get(row["host"])
            if previous is not None and previous != row["logical"] \
                    and previous not in removed_logical:
                renumbered = True
            host_bindings[row["host"]] = row["logical"]
        checks.append(checked(
            "resync-no-duplicates", bool(ids) and not duplicates
            and "(resync)" in cd.logcat(serial),
            f"resync ids={ids} duplicates={duplicates}"))
        checks.append(checked(
            "identity-unique-per-process",
            bool(current) and len(logical) == len(set(logical))
            and not renumbered,
            f"bridge created observations={len(current)} "
            f"logical ids={len(set(logical))} renumbered={renumbered}"))
        summary["restart_resync"] = second_resync
        summary["observed"] = observed[-40:]
    except cd.ProbeError as exc:
        summary["error"] = str(exc)
        checks.append(checked("run", False, str(exc)))
        exit_code = 1
    finally:
        if server is not None:
            server.shutdown()
        try:
            cd.adb(serial, ["reverse", "--remove", "tcp:8137"], check=False)
        except Exception:
            pass
        if not args.keep_awake:
            cd.adb(serial, ["shell", "settings", "put", "system",
                            "screen_off_timeout", original_timeout], check=False)
            cd.adb(serial, ["shell", "svc", "power", "stayon", "false"],
                   check=False)
        cd.sleep_screen(serial)
        summary["checks"] = checks
        summary["ok"] = all(c["pass"] for c in checks) and exit_code == 0
        Path(args.summary_json).parent.mkdir(parents=True, exist_ok=True)
        Path(args.summary_json).write_text(json.dumps(summary, indent=1))
        try:
            logs = cd.logcat(serial, tags="CEM CEMEngine")
            trimmed = "\n".join(
                line for line in logs.splitlines()
                if "CEM" in line) + "\n"
            Path(args.log_out).parent.mkdir(parents=True, exist_ok=True)
            Path(args.log_out).write_text(trimmed)
        except Exception:
            pass
        for check in checks:
            print(("PASS " if check["pass"] else "FAIL ") + check["check"]
                  + " — " + check["detail"][:160])
        print(f"[{'OK' if summary['ok'] else 'FAIL'}] M6 summary: "
              f"{args.summary_json}")
    return exit_code


if __name__ == "__main__":
    sys.exit(main())