#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""M5 acceptance: host capability providers reach AVAILABLE by real calls.

The loader's capability registry only accepts AVAILABLE after a contract was
exercised. This run starts official Chrome, lets the late probe pass find a
live tab, and then asserts the two independent validation paths:

  * JNI Zero: ``WebContentsImpl.isDestroyed()`` / ``isIncognito()`` compiled to
    ``J/N.ZJ(switch, handle)``; the loader calls the real mux entry on a live
    WebContents and compares the native boolean with the Java API;
  * DEX/Java: the real ``BrowserStartupControllerImpl`` instance answers
    ``isFullBrowserStarted()``, the real Profile factory returns a
    ``BrowserContextHandle`` pointer, and the live TabModel enumerates and
    reads its active tab.

Evidence: the loader's own ``compatibility.json`` (written into Chrome's
private files dir), the ``CEM capability`` logcat lines, and the live-probe
lines that carry the switch number and the agreeing boolean.

No host data leaves the device; only capability statuses and switch facts are
recorded.

    python tests/official-chrome-acceptance/run_m5_host_capabilities.py

The device must already be awake and unlocked; this script never holds the
device password.
"""

from __future__ import annotations

import argparse
import datetime
import json
import re
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import cem_device as cd  # noqa: E402

REPO_ROOT = cd.REPO_ROOT
COMPAT_PATH = "/data/data/com.android.chrome/files/cem/compatibility.json"

REQUIRED = {
    "host.browser_process": "AVAILABLE",
    "webcontents.is_destroyed": "AVAILABLE",
}
EXPECTED_AVAILABLE = {
    "webcontents.is_incognito": "AVAILABLE",
    "tabs.model_list": "AVAILABLE",
    "tabs.model_active": "AVAILABLE",
    "profile.regular": "AVAILABLE",
}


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


def capability(compat: dict, capability_id: str) -> dict:
    for row in compat.get("capabilities", []):
        if row.get("id") == capability_id:
            return row
    return {}


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=150.0)
    parser.add_argument("--summary-json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m5-host-capabilities.json"))
    parser.add_argument("--log-out", default=str(
        REPO_ROOT / "artifacts"
        / "official-chrome-m5-host-capabilities-logcat.txt"))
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
        if not cd.package_installed(serial, cd.CHROME_PACKAGE):
            raise cd.ProbeError("official Chrome is not installed")
        cd.adb(serial, ["shell", "settings", "put", "system",
                        "screen_off_timeout", "600000"], check=False)
        cd.adb(serial, ["shell", "svc", "power", "stayon", "usb"], check=False)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.force_stop(serial, cd.CHROME_PACKAGE)
        cd.logcat_clear(serial)
        cd.start_chrome(serial)
        cd.wait_for_log(serial, "CEM tab bridge attached", 90)

        logs = cd.wait_for_log(
            serial, "CEM capability AVAILABLE host.browser_process via "
            "dex-java", args.timeout)
        destroyed_line = ("CEM capability AVAILABLE "
                          "webcontents.is_destroyed via jni-zero")
        wait_deadline = time.time() + args.timeout
        while destroyed_line not in logs and time.time() < wait_deadline:
            time.sleep(0.5)
            logs = cd.logcat(serial)
        summary["host_browser_process_log"] = "AVAILABLE" in logs
        summary["is_destroyed_log"] = (
            "CEM capability AVAILABLE webcontents.is_destroyed via jni-zero"
            in logs)
        checks.append(checked(
            "dex-real-call", "host.browser_process via dex-java" in logs,
            "real BrowserStartupController instance answered"))
        checks.append(checked(
            "jni-real-call", summary["is_destroyed_log"],
            "real J/N mux entry answered for a live WebContents"))

        probe_lines = [line for line in logs.splitlines()
                       if "CEM live capability probe" in line]
        destroyed_probe = [line for line in probe_lines
                           if "webcontents.isDestroyed" in line
                           and "ok=1;" in line]
        incognito_probe = [line for line in probe_lines
                           if "webcontents.isIncognito" in line
                           and "ok=1;" in line]
        summary["probe_lines"] = probe_lines[-10:]
        checks.append(checked(
            "destroyed-switch-exercised", bool(destroyed_probe),
            destroyed_probe[-1][-200:] if destroyed_probe else "none"))
        checks.append(checked(
            "incognito-switch-exercised", bool(incognito_probe),
            incognito_probe[-1][-200:] if incognito_probe else "none"))

        # The registry's own persisted report is the authoritative status.
        compat = None
        deadline = time.time() + args.timeout
        while time.time() < deadline:
            compat = read_compat(serial)
            if compat is not None:
                observed = {row.get("id"): row.get("status")
                            for row in compat.get("capabilities", [])}
                if all(observed.get(cap) == "AVAILABLE" for cap in REQUIRED):
                    break
            time.sleep(1)
        summary["compat"] = compat
        if compat is None:
            checks.append(checked("compat-report", False,
                                  f"cannot read {COMPAT_PATH}"))
        else:
            rows = {row.get("id"): row for row in compat.get("capabilities", [])}
            for cap, minimum in REQUIRED.items():
                row = rows.get(cap, {})
                checks.append(checked(
                    f"status-{cap}", row.get("status") == minimum,
                    f"{row.get('status')} via {row.get('provider')} "
                    f"evidence={row.get('evidence_count')}"))
            for cap, expected in EXPECTED_AVAILABLE.items():
                row = rows.get(cap, {})
                checks.append(checked(
                    f"status-{cap}", row.get("status") == expected,
                    f"{row.get('status')} via {row.get('provider')} "
                    f"evidence={row.get('evidence_count')}"))
            satisfied = [r for r in compat.get("requirements", [])
                         if r.get("satisfied")]
            unsatisfied = [r for r in compat.get("requirements", [])
                           if not r.get("satisfied")]
            summary["unsatisfied"] = unsatisfied
            checks.append(checked(
                "requirements-satisfied", not unsatisfied,
                f"unsatisfied={[r.get('capability') for r in unsatisfied]}"))
            checks.append(checked(
                "report-ok", compat.get("ok") is True,
                f"report ok={compat.get('ok')}"))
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
        print(f"[{'OK' if summary['ok'] else 'FAIL'}] M5 summary: "
              f"{args.summary_json}")
    return exit_code


if __name__ == "__main__":
    sys.exit(main())