#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""M8 acceptance: official Chrome traffic obeys the engine's real DNR rules.

The chain is the real one, end to end:

  * the engine loads a static ``declarativeNetRequest`` ruleset from an
    unpacked extension and evaluates requests with Chromium's own
    ``CompositeMatcher`` (``engine.dnr.evaluate``);
  * the loader's executor attaches to the host's page targets over the
    in-process CDP socket, enables the ``Fetch`` domain for loopback URLs, and
    on every paused request asks the engine for an action;
  * the action is applied with the browser's own network interception:
    ``Fetch.failRequest(BlockedByClient)`` for block,
    ``Fetch.continueRequest`` for allow, and ``Fetch.continueRequest(url=...)``
    for redirect.

Checks: the extension's ruleset is loaded (engine answered ``ok``), the
executor attached to a page target, and each of block / allow / redirect /
no-match is both decided with the expected rule id and observable in the
page: a blocked navigation never renders the page, an allowed one renders,
a redirect lands on the rule's target URL, and an unmatched URL loads
normally.

Pages are served over loopback and navigated by a small driver page that
waits long enough for the executor to attach to the new tab before the
decision-relevant navigation starts.

    python tests/official-chrome-acceptance/run_m8_dnr.py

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
PORT = 8139
DNR_FIXTURE_DIR = REPO_ROOT / "tests" / "fixtures" / "extensions" / "dnr-fetch"
DNR_EXTENSION_ID = "cchinagccheacnebkpnajdbcjecddcho"

PAGES = {
    "/m8/driver.html": """<!doctype html><meta charset="utf-8">
<title>CEM M8 driver</title><h1>CEM M8 driver</h1>
<script>
(function(){
  var params = new URLSearchParams(location.search);
  var to = params.get('to') || '/m8/plain.html';
  setTimeout(function(){ location.href = to; }, 2500);
})();
</script>
""",
    "/m8/blocked": """<!doctype html><meta charset="utf-8">
<title>CEM M8 blocked</title><h1>CEM M8 blocked</h1>
""",
    "/m8/allowed": """<!doctype html><meta charset="utf-8">
<title>CEM M8 allowed</title><h1>CEM M8 allowed</h1>
""",
    "/m8/redirect": """<!doctype html><meta charset="utf-8">
<title>CEM M8 redirect source</title><h1>CEM M8 redirect source</h1>
""",
    "/m8/target.html": """<!doctype html><meta charset="utf-8">
<title>CEM M8 target</title><h1>CEM M8 target</h1>
""",
    "/m8/plain.html": """<!doctype html><meta charset="utf-8">
<title>CEM M8 plain</title><h1>CEM M8 plain</h1>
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
        server = ThreadingHTTPServer(("127.0.0.1", PORT), PageHandler)
    except OSError as exc:
        raise cd.ProbeError(
            f"127.0.0.1:{PORT} is already in use ({exc}); stop the other "
            "fixture server first") from exc
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


def checked(name: str, passed: bool, detail: str) -> dict:
    return {"check": name, "pass": bool(passed), "detail": detail}


def wait_log(serial: str, pattern: str, timeout: float) -> str:
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        last = cd.logcat(serial)
        match = re.search(pattern, last)
        if match:
            return match.group(0)
        time.sleep(0.5)
    raise cd.ProbeError(f"timed out waiting for {pattern!r}; "
                        f"tail={last[-400:]!r}")


def wait_ui(serial: str, needle: str, timeout: float) -> str:
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        last = cd.ui_xml(serial)
        if needle in last:
            return last
        time.sleep(0.5)
    raise cd.ProbeError(f"UI never showed {needle!r}; tail={last[-400:]!r}")


def navigate_via_driver(serial: str, target: str) -> None:
    cd.open_url(serial, f"http://127.0.0.1:{PORT}/m8/driver.html?to={target}")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=90.0)
    parser.add_argument("--summary-json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m8-dnr.json"))
    parser.add_argument("--log-out", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m8-dnr-logcat.txt"))
    args = parser.parse_args(argv)

    try:
        serial = cd.device_serial(args.serial)
        cd.require_unlocked(serial)
    except cd.ProbeError as exc:
        print(f"[ERROR] {exc}", file=sys.stderr)
        return 1

    run_id = datetime.datetime.now(datetime.timezone.utc).strftime(
        "%Y%m%dT%H%M%SZ")
    checks: list[dict] = []
    summary: dict = {"run_id": run_id, "extension_id": DNR_EXTENSION_ID}
    server = None
    exit_code = 0
    quick = cd.adb(serial, ["shell", "settings", "get", "system",
                            "screen_off_timeout"], check=False).stdout.strip()
    original_timeout = quick if quick.isdigit() else "120000"
    try:
        if not cd.package_installed(serial, cd.CHROME_PACKAGE) or \
                not cd.package_installed(serial, cd.ENGINE_PACKAGE):
            raise cd.ProbeError("engine host or official Chrome is not installed")
        cd.ensure_developer_mode(serial)
        cd.stage_fixture_dir(serial, "dnr-fetch", DNR_FIXTURE_DIR)
        checks.append(checked(
            "fixture-staged", True,
            "dnr-fetch staged through the engine's own unpacked record"))
        cd.adb(serial, ["reverse", f"tcp:{PORT}", f"tcp:{PORT}"])
        server = start_server()
        cd.adb(serial, ["shell", "settings", "put", "system",
                        "screen_off_timeout", "600000"], check=False)
        cd.adb(serial, ["shell", "svc", "power", "stayon", "usb"], check=False)

        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.logcat_clear(serial)
        cd.start_chrome(serial)
        cd.wait_for_log(serial, "CEM tab bridge attached to engine session", 90)
        attached = wait_log(serial, r"CEM DNR executor ready: attached \d+ page target",
                            args.timeout)
        checks.append(checked("executor-attached",
                              "attached 0" not in attached, attached))
        ready = wait_log(
            serial,
            r"CEM DNR ruleset ready: extension=" + DNR_EXTENSION_ID,
            args.timeout)
        checks.append(checked(
            "ruleset-loaded", True,
            "engine answered a real evaluation for the DNR extension"))
        summary["ruleset_ready"] = ready

        # --- block ---------------------------------------------------------
        navigate_via_driver(serial, "/m8/blocked")
        decision = wait_log(
            serial, r"CEM DNR block applied: url=http://127\.0\.0\.1:8139/m8/blocked"
                    r"[^\n]*", args.timeout)
        checks.append(checked(
            "block-decision", f"rule=1" in decision
            and f"extension={DNR_EXTENSION_ID}" in decision, decision))
        time.sleep(2)
        blocked_ui = cd.ui_xml(serial)
        checks.append(checked(
            "block-not-rendered", "CEM M8 blocked" not in blocked_ui,
            "the blocked document never reached the renderer"
            + (" (error page mentions ERR_BLOCKED_BY_CLIENT)"
               if "ERR_BLOCKED_BY_CLIENT" in blocked_ui else "")))

        # --- allow (higher-priority allow over a block rule) ---------------
        navigate_via_driver(serial, "/m8/allowed")
        decision = wait_log(
            serial, r"CEM DNR allow applied: url=http://127\.0\.0\.1:8139/m8/allowed"
                    r"[^\n]*", args.timeout)
        checks.append(checked(
            "allow-decision", "rule=3" in decision
            and f"extension={DNR_EXTENSION_ID}" in decision, decision))
        wait_ui(serial, "CEM M8 allowed", 20)
        checks.append(checked(
            "allow-rendered", True,
            "the allowed navigation completed and rendered its page"))

        # --- redirect ------------------------------------------------------
        navigate_via_driver(serial, "/m8/redirect")
        decision = wait_log(
            serial, r"CEM DNR redirect applied: url=http://127\.0\.0\.1:8139/m8/redirect"
                    r" -> http://127\.0\.0\.1:8139/m8/target\.html[^\n]*",
            args.timeout)
        checks.append(checked(
            "redirect-decision", "rule=4" in decision
            and f"extension={DNR_EXTENSION_ID}" in decision, decision))
        wait_ui(serial, "CEM M8 target", 20)
        checks.append(checked(
            "redirect-landed", True,
            "the navigation followed the rule's redirect target"))
        checks.append(checked(
            "redirect-source-not-rendered",
            "CEM M8 redirect source" not in cd.ui_xml(serial),
            "the source document never rendered"))

        # --- no-match control ---------------------------------------------
        navigate_via_driver(serial, "/m8/plain.html")
        decision = wait_log(
            serial, r"CEM DNR continue \(no match\): "
                    r"url=http://127\.0\.0\.1:8139/m8/plain\.html", args.timeout)
        checks.append(checked("no-match-decision", True, decision))
        wait_ui(serial, "CEM M8 plain", 20)
        checks.append(checked(
            "no-match-rendered", True,
            "an unmatched navigation continued and rendered normally"))
        summary["decisions"] = [c["detail"] for c in checks
                                if c["check"].endswith("-decision")]
    except cd.ProbeError as exc:
        summary["error"] = str(exc)
        checks.append(checked("run", False, str(exc)))
        exit_code = 1
    finally:
        if server is not None:
            server.shutdown()
        try:
            cd.adb(serial, ["reverse", "--remove", f"tcp:{PORT}"], check=False)
        except Exception:
            pass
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
            logs = cd.logcat(serial)
            trimmed = "\n".join(line for line in logs.splitlines()
                                if "CEM" in line) + "\n"
            Path(args.log_out).parent.mkdir(parents=True, exist_ok=True)
            Path(args.log_out).write_text(trimmed)
        except Exception:
            pass
        for check in checks:
            print(("PASS " if check["pass"] else "FAIL ") + check["check"]
                  + " — " + check["detail"][:160])
        print(f"[{'OK' if summary['ok'] else 'FAIL'}] M8 summary: "
              f"{args.summary_json}")
    return exit_code


if __name__ == "__main__":
    sys.exit(main())