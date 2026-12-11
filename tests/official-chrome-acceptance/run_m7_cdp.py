#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""M7 acceptance: the loader's in-process CDP provider reaches AVAILABLE.

Official Chrome starts its DevTools server on the Android abstract socket
``chrome_devtools_remote``. The module runs in the same process and uid, so it
connects directly: HTTP ``/json/version`` proves the browser identity, then an
RFC 6455 WebSocket on ``/devtools/browser`` carries real CDP commands. This run
asserts that both CDP capabilities were promoted by answered commands:

  * ``cdp.browser`` — ``Browser.getVersion`` answered;
  * ``cdp.target`` — ``Target.getTargets`` answered.

No adb forward is used for the assertion path; the socket is the browser
process's own service. Evidence is the loader's compatibility.json and the
CDP handshake logs.

    python tests/official-chrome-acceptance/run_m7_cdp.py
"""

from __future__ import annotations

import argparse
import datetime
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import cem_device as cd  # noqa: E402

REPO_ROOT = cd.REPO_ROOT
COMPAT_PATH = "/data/data/com.android.chrome/files/cem/compatibility.json"
CAPABILITIES = {"cdp.browser": "AVAILABLE", "cdp.target": "AVAILABLE"}


def checked(name: str, passed: bool, detail: str) -> dict:
    return {"check": name, "pass": bool(passed), "detail": detail}


def read_compat(serial: str) -> dict | None:
    proc = cd.su(serial, f"cat {COMPAT_PATH}", timeout=30)
    if proc.returncode != 0 or not proc.stdout.strip():
        return None
    try:
        return json.loads(proc.stdout)
    except json.JSONDecodeError:
        return None


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=120.0)
    parser.add_argument("--summary-json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m7-cdp.json"))
    parser.add_argument("--log-out", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m7-cdp-logcat.txt"))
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
    summary: dict = {"run_id": run_id}
    exit_code = 0
    quick = cd.adb(serial, ["shell", "settings", "get", "system",
                            "screen_off_timeout"], check=False).stdout.strip()
    original_timeout = quick if quick.isdigit() else "120000"
    try:
        cd.adb(serial, ["shell", "settings", "put", "system",
                        "screen_off_timeout", "600000"], check=False)
        cd.adb(serial, ["shell", "svc", "power", "stayon", "usb"], check=False)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.logcat_clear(serial)
        cd.start_chrome(serial)
        cd.wait_for_log(serial, "CEM tab bridge attached", 90, tags="CEM")
        logs = cd.wait_for_log(
            serial, "CEM capability AVAILABLE cdp.browser via cdp",
            args.timeout, tags="CEM CEMEngine")
        deadline = time.time() + args.timeout
        while "CEM capability AVAILABLE cdp.target via cdp" not in logs \
                and time.time() < deadline:
            time.sleep(0.5)
            logs = cd.logcat(serial)
        checks.append(checked(
            "cdp-handshake",
            "CEM CDP WebSocket established on @chrome_devtools_remote"
            in logs,
            "HTTP /json/version and WebSocket upgrade completed"))
        checks.append(checked(
            "cdp-browser-available",
            "CEM capability AVAILABLE cdp.browser via cdp" in logs,
            "Browser.getVersion answered over the socket"))
        checks.append(checked(
            "cdp-target-available",
            "CEM capability AVAILABLE cdp.target via cdp" in logs,
            "Target.getTargets answered over the socket"))

        compat = None
        deadline = time.time() + args.timeout
        while time.time() < deadline:
            compat = read_compat(serial)
            if compat is not None:
                rows = {row.get("id"): row for row in compat.get("capabilities", [])}
                if all(rows.get(cap, {}).get("status") == status
                       for cap, status in CAPABILITIES.items()):
                    break
            time.sleep(1)
        summary["compat"] = compat
        if compat is None:
            checks.append(checked("compat-report", False, COMPAT_PATH))
        else:
            rows = {row.get("id"): row for row in compat.get("capabilities", [])}
            for cap, expected in CAPABILITIES.items():
                row = rows.get(cap, {})
                checks.append(checked(
                    f"status-{cap}", row.get("status") == expected,
                    f"{row.get('status')} via {row.get('provider')} "
                    f"evidence={row.get('evidence_count')}"))
            summary["rows"] = {cap: rows.get(cap) for cap in CAPABILITIES}
    except cd.ProbeError as exc:
        summary["error"] = str(exc)
        checks.append(checked("run", False, str(exc)))
        exit_code = 1
    finally:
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
        print(f"[{'OK' if summary['ok'] else 'FAIL'}] M7 summary: "
              f"{args.summary_json}")
    return exit_code


if __name__ == "__main__":
    sys.exit(main())