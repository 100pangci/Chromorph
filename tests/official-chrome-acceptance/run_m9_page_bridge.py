#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""M9 acceptance: official-Chrome page <-> engine MV3 worker round trip.

The chain exercised here is the real one:

  * the loader injects the ``cemHost`` Java interface into documents of an
    origin that one enabled engine extension holds in its granted host
    permissions (``JavascriptInjectorImpl`` + ``OriginMatcher``);
  * the page calls ``cemHost.send``; the loader forwards the payload through
    ``engine.runtime.message``;
  * the engine opens a real ``MessageService`` channel from a native-app
    endpoint, so the extension's service worker receives
    ``runtime.onMessageExternal`` and answers with ``sendResponse``;
  * the loader reads the recorded answer and the page observes it through
    ``cemHost.poll``, then reports the result through ``cemHost.report``.

Checks:

  * the bridge is injected for the authorized origin only;
  * the worker answered the exact nonce the page generated, and the worker's
    own storage record names the same nonce and its real extension origin;
  * a page on a second loopback origin without a host permission never gets
    the interface (negative authorization);
  * the message arrives over the external native-app endpoint (the worker's
    sender has no tab), not from a content script.

No page data leaves the device: the page fixture is served over a loopback
HTTP server, and the evidence is the engine's own storage plus logcat.

    python tests/official-chrome-acceptance/run_m9_page_bridge.py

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
PORT_A = 8137
PORT_B = 8138

PAGE = """<!doctype html><meta charset="utf-8"><title>CEM m9 loading</title>
<h1 id="h">CEM m9 loading</h1>
<script>
(function(){
  var nonce = 'p' + Date.now();
  function finish(text) {
    document.title = 'M9 ' + text;
    var h = document.getElementById('h');
    if (h) { h.textContent = text; }
    try { if (window.cemHost) { window.cemHost.report('m9-page ' + text); } } catch (e) {}
  }
  if (!window.cemHost) {
    var retry = /[?&]retry=(\\d+)/.exec(location.search);
    var attempt = retry ? parseInt(retry[1], 10) : 0;
    if (attempt < 12) {
      setTimeout(function(){
        location.href = '/m9.html?retry=' + (attempt + 1);
      }, 2000);
    }
    finish('no-bridge nonce=' + nonce + ' attempt=' + attempt);
    return;
  }
  var hello = 'unknown';
  try { hello = window.cemHost.hello(); } catch (e) { hello = 'hello-error ' + e; }
  var sent;
  try {
    sent = window.cemHost.send(JSON.stringify({type:'m9-ping', nonce: nonce}));
  } catch (e) {
    finish('send-error ' + e + ' hello=' + hello);
    return;
  }
  var parsed;
  try { parsed = JSON.parse(sent); } catch (e) { finish('send-parse-error ' + sent); return; }
  if (!parsed.ok) { finish('send-rejected ' + sent); return; }
  var rid = parsed.requestId;
  var tries = 0;
  var timer = setInterval(function(){
    tries++;
    var state = window.cemHost.poll(rid);
    var value;
    try { value = JSON.parse(state); } catch (e) { value = {raw: state}; }
    if (value && value.state === 'done') {
      clearInterval(timer);
      finish('nonce=' + nonce + ' hello=' + hello + ' poll=' + state);
    } else if (tries > 160) {
      clearInterval(timer);
      finish('poll-timeout nonce=' + nonce + ' last=' + state);
    }
  }, 250);
})();
</script>
"""


class PageHandler(BaseHTTPRequestHandler):
    def do_GET(self):  # noqa: N802
        path = self.path.split("?", 1)[0]
        if path not in ("/m9.html", "/"):
            self.send_response(404)
            self.end_headers()
            return
        data = PAGE.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, fmt, *args):  # noqa: A003
        pass


def start_server(port: int) -> ThreadingHTTPServer:
    try:
        server = ThreadingHTTPServer(("127.0.0.1", port), PageHandler)
    except OSError as exc:
        raise cd.ProbeError(
            f"127.0.0.1:{port} is already in use ({exc}); stop the other "
            "fixture server first") from exc
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


def checked(name: str, passed: bool, detail: str) -> dict:
    return {"check": name, "pass": bool(passed), "detail": detail}


def ui_text(serial: str) -> str:
    path = "/data/local/tmp/cem-ui.xml"
    cd.adb(serial, ["shell", "rm", "-f", path], check=False)
    cd.adb(serial, ["shell", "uiautomator", "dump", path],
           check=False, timeout=60)
    proc = cd.su(serial, f"cat {path}", timeout=30)
    return proc.stdout


def wait_page_observation(serial: str, timeout: float) -> str:
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        last = cd.logcat(serial)
        match = re.search(r"CEM page observed: origin=(\S+) tab=(\d+) "
                          r"extension=(\S+) m9-page (.*)", last)
        if match:
            return match.group(0)
        time.sleep(0.5)
    raise cd.ProbeError(f"no page observation within {timeout}s; "
                        f"tail={last[-400:]!r}")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=120.0)
    parser.add_argument("--summary-json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m9-page-bridge.json"))
    parser.add_argument("--log-out", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m9-page-bridge-logcat.txt"))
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
    checks: list[dict] = []
    summary: dict = {"run_id": run_id, "extension_id": extension_id}
    servers: list[ThreadingHTTPServer] = []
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
        cd.adb(serial, ["reverse", f"tcp:{PORT_A}", f"tcp:{PORT_A}"])
        cd.adb(serial, ["reverse", f"tcp:{PORT_B}", f"tcp:{PORT_B}"])
        servers.append(start_server(PORT_A))
        servers.append(start_server(PORT_B))
        cd.adb(serial, ["shell", "settings", "put", "system",
                        "screen_off_timeout", "600000"], check=False)
        cd.adb(serial, ["shell", "svc", "power", "stayon", "usb"], check=False)

        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.logcat_clear(serial)
        cd.start_chrome(serial)
        cd.wait_for_log(serial, "CEM page bridge installed", 60)
        cd.wait_for_log(serial, "CEM tab bridge attached to engine session", 90)
        cd.wait_for_log(serial, "CEM native runtime READY", 90,
                        tags="CEMEngine")
        checks.append(checked(
            "bridge-installed", True,
            "JavascriptInjectorImpl and OriginMatcher resolved"))

        # --- positive origin: the full round trip ------------------------
        cd.open_url(serial, f"http://127.0.0.1:{PORT_A}/m9.html")
        observation = wait_page_observation(serial, args.timeout)
        summary["observation"] = observation
        nonce_match = re.search(r"nonce=(p\d+)", observation)
        poll_match = re.search(r"poll=(\{.*\})\s*$", observation)
        hello_match = re.search(r"hello=(\{.*?\})\s+poll=", observation)
        nonce = nonce_match.group(1) if nonce_match else ""
        poll = poll_match.group(1) if poll_match else ""
        hello = hello_match.group(1) if hello_match else ""
        summary.update({"nonce": nonce, "poll": poll, "hello": hello})
        checks.append(checked(
            "page-bridge-injected",
            f"for http://127.0.0.1:{PORT_A}" in cd.logcat(serial),
            "injection log names the authorized origin"))
        checks.append(checked(
            "page-hello", '"ok":true' in hello
            and f'"origin":"http://127.0.0.1:{PORT_A}"' in hello
            and f'"extension":"{extension_id}"' in hello,
            hello))
        checks.append(checked(
            "page-received-answer",
            '"state":"done"' in poll and '"ok":true' in poll
            and f'"nonce":"{nonce}"' in poll
            and f"chrome-extension://{extension_id}/" in poll,
            poll[:400]))
        checks.append(checked(
            "engine-reply-logged",
            f'"nonce":"{nonce}"' in cd.logcat(serial)
            and "CEM page bridge engine reply" in cd.logcat(serial),
            "loader logged the engine's recorded answer"))

        # The worker's own record: same nonce, real extension identity, and
        # a native-app sender (no tab), which is what the external channel
        # produces.
        deadline = time.time() + 20
        worker_record = None
        while time.time() < deadline:
            values = cd.read_storage(serial, extension_id)
            records = cd.storage_json_values(values, "cem_m9_message_")
            matching = [r for r in records if r.get("nonce") == nonce]
            if matching:
                worker_record = matching[-1]
                break
            time.sleep(0.5)
        summary["worker_record"] = worker_record
        checks.append(checked(
            "worker-recorded-message", bool(worker_record),
            json.dumps(worker_record)))
        checks.append(checked(
            "worker-identity-and-endpoint",
            bool(worker_record)
            and worker_record.get("extension") == extension_id
            and f"chrome-extension://{extension_id}/" in (
                worker_record.get("baseUrl") or "")
            and worker_record.get("hasTab") == "false",
            json.dumps(worker_record)))

        # --- negative origin: no host permission, no interface ----------
        cd.logcat_clear(serial)
        cd.open_url(serial, f"http://127.0.0.1:{PORT_B}/m9.html")
        time.sleep(7)
        negative_logs = cd.logcat(serial)
        text = ui_text(serial)
        negative_match = re.search(r"no-bridge nonce=(p\d+)", text)
        negative_nonce = negative_match.group(1) if negative_match else ""
        leaked = []
        values = cd.read_storage(serial, extension_id)
        if negative_nonce:
            leaked = [r for r in cd.storage_json_values(
                values, "cem_m9_message_") if r.get("nonce") == negative_nonce]
        summary["negative_nonce"] = negative_nonce
        checks.append(checked(
            "negative-origin-not-injected",
            f"page bridge injected as cemHost for http://127.0.0.1:{PORT_B}"
            not in negative_logs
            and "no-bridge nonce=" in text,
            f"negative page text contains no-bridge; "
            f"injection lines={negative_logs.count('page bridge injected')}"))
        checks.append(checked(
            "negative-origin-no-worker-record",
            negative_nonce != "" and not leaked,
            f"nonce={negative_nonce} storage records={len(leaked)}"))
    except cd.ProbeError as exc:
        summary["error"] = str(exc)
        checks.append(checked("run", False, str(exc)))
        exit_code = 1
    finally:
        for server in servers:
            server.shutdown()
        for port in (PORT_A, PORT_B):
            try:
                cd.adb(serial, ["reverse", "--remove", f"tcp:{port}"],
                       check=False)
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
            logs = cd.logcat(serial, tags="CEM CEMEngine")
            trimmed = "\n".join(line for line in logs.splitlines()
                                if "CEM" in line) + "\n"
            Path(args.log_out).parent.mkdir(parents=True, exist_ok=True)
            Path(args.log_out).write_text(trimmed)
        except Exception:
            pass
        for check in checks:
            print(("PASS " if check["pass"] else "FAIL ") + check["check"]
                  + " — " + check["detail"][:160])
        print(f"[{'OK' if summary['ok'] else 'FAIL'}] M9 summary: "
              f"{args.summary_json}")
    return exit_code


if __name__ == "__main__":
    sys.exit(main())