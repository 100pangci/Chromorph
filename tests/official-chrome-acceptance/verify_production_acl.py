#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Verify the productive engine host refuses the acceptance driver.

The M3 run needs a build with ``cem_enginehost_acceptance=true`` so the
self-contained driver package is on the ACL. This script is the negative
half of that arrangement: the installed engine host must admit only the
release Chrome package and its release signer again, and the driver must be
rejected at registration.

It checks three independent facts:

* the installed APK's packaged ``acl.properties`` does not list the driver;
* a real driver registration attempt fails (the report records the refusal);
* the engine host's own audit log records the denied UID.

    python tests/official-chrome-acceptance/verify_production_acl.py
"""

from __future__ import annotations

import argparse
import datetime
import json
import subprocess
import sys
import time
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DRIVER_PACKAGE = "dev.cem.ipcdriver"
DRIVER_ACTIVITY = DRIVER_PACKAGE + "/.InstallActivity"
DRIVER_FILES = f"/data/user/0/{DRIVER_PACKAGE}/files"
DRIVER_REPORT = "m3-report-install.json"
ENGINE_PACKAGE = "org.chromorph.extension_runtime"
CHROME_PACKAGE = "com.android.chrome"


class ProbeError(Exception):
    pass


def adb(serial: str, args: list[str], *, check: bool = True,
        timeout: int = 60) -> subprocess.CompletedProcess:
    cmd = ["adb", "-s", serial] + args
    proc = subprocess.run(cmd, capture_output=True, text=True,
                          errors="replace", timeout=timeout)
    if check and proc.returncode != 0:
        raise ProbeError(f"{' '.join(cmd)} failed: {proc.stderr.strip()}")
    return proc


def su(serial: str, command: str, *, check: bool = False,
       timeout: int = 60) -> subprocess.CompletedProcess:
    return adb(serial, ["shell", "su", "-c", command], check=check,
               timeout=timeout)


def device_serial(requested: str | None) -> str:
    proc = subprocess.run(["adb", "devices"], capture_output=True, text=True)
    devices = [line.split()[0] for line in proc.stdout.splitlines()[1:]
               if line.strip() and line.split()[1:2] == ["device"]]
    if requested:
        if requested not in devices:
            raise ProbeError(f"device {requested} is not connected")
        return requested
    if not devices:
        raise ProbeError("no adb device is connected")
    if len(devices) > 1:
        raise ProbeError("more than one device is connected; use --serial")
    return devices[0]


def sleep_screen(serial: str) -> None:
    adb(serial, ["shell", "input", "keyevent", "KEYCODE_SLEEP"], check=False)


def force_stop(serial: str, package: str) -> None:
    adb(serial, ["shell", "am", "force-stop", package], check=False)


def read_remote(serial: str, path: str) -> str | None:
    proc = su(serial, f"cat {path}")
    return proc.stdout if proc.returncode == 0 else None


def packaged_acl(serial: str) -> str | None:
    """Reads assets/engine-host/acl.properties out of the installed APK."""
    path = adb(serial, ["shell", "pm", "path", ENGINE_PACKAGE],
               check=False).stdout.strip()
    if path.startswith("package:"):
        path = path.split(":", 1)[1]
    if not path:
        return None
    proc = su(serial, f"unzip -p {path} assets/engine-host/acl.properties")
    return proc.stdout if proc.returncode == 0 else None


def wait_report_change(serial: str, previous: str | None,
                       timeout: float) -> dict:
    path = f"{DRIVER_FILES}/{DRIVER_REPORT}"
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        text = read_remote(serial, path)
        if text is not None and text.strip() and text != previous:
            try:
                report = json.loads(text)
            except json.JSONDecodeError:
                last = text
                time.sleep(0.5)
                continue
            if isinstance(report, dict) and report.get("schema"):
                return report
        time.sleep(0.5)
    raise ProbeError(
        f"timed out waiting for a new {path}; last content: {last[:400]!r}")


def deny_log_lines(serial: str) -> list[str]:
    proc = su(serial, "logcat -d -s CEMEngine", timeout=120)
    return [line for line in proc.stdout.splitlines()
            if "denied uid" in line]


def checked(name: str, passed: bool, detail: str) -> dict:
    return {"check": name, "pass": bool(passed), "detail": detail}


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=60.0)
    parser.add_argument("--summary-json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-acl-production.json"))
    args = parser.parse_args(argv)

    try:
        serial = device_serial(args.serial)
    except ProbeError as exc:
        print(f"[ERROR] {exc}", file=sys.stderr)
        return 1

    run_id = datetime.datetime.now(datetime.timezone.utc).strftime(
        "%Y%m%dT%H%M%SZ")
    print(f"[INFO] device {serial}; run {run_id}")
    checks: list[dict] = []
    summary: dict = {"run_id": run_id}
    exit_code = 0

    try:
        acl = packaged_acl(serial)
        if acl is None:
            raise ProbeError("cannot read the installed ACL asset")
        summary["packaged_acl"] = acl
        driver_listed = DRIVER_PACKAGE in acl
        checks.append(checked(
            "acl-excludes-driver", not driver_listed,
            "the packaged ACL lists only the release client"
            if not driver_listed else acl))
        checks.append(checked(
            "acl-includes-chrome", CHROME_PACKAGE in acl,
            "the release Chrome package is on the ACL" if CHROME_PACKAGE in acl
            else "the release Chrome package is missing from the ACL"))

        force_stop(serial, CHROME_PACKAGE)
        force_stop(serial, ENGINE_PACKAGE)
        # Two denial runs produce byte-identical reports, so a content
        # comparison cannot tell a stale report from a new one. Archive the
        # previous report instead and require the file to appear again.
        su(serial, f"mv {DRIVER_FILES}/{DRIVER_REPORT} "
                   f"{DRIVER_FILES}/{DRIVER_REPORT}.prev")

        proc = su(serial, f"am start -W -n {DRIVER_ACTIVITY}")
        if proc.returncode != 0 or "Error" in proc.stdout:
            raise ProbeError(
                f"cannot start {DRIVER_ACTIVITY}: {proc.stdout}\n{proc.stderr}")
        report = wait_report_change(serial, None, args.timeout)
        summary["driver_report"] = report

        error = str(report.get("error") or "")
        refused = report.get("ok") is False and (
            "refused callback registration" in error
            or "handshake" in error.lower()
            or "not allowed" in error.lower())
        checks.append(checked(
            "driver-registration-refused", refused,
            error or json.dumps(report)))

        logs = deny_log_lines(serial)
        checks.append(checked(
            "audit-deny-log", bool(logs),
            logs[-1] if logs else "no 'denied uid' line in logcat"))
        summary["deny_log"] = logs[-1] if logs else None

        summary["checks"] = checks
        summary["passed"] = sum(1 for check in checks if check["pass"])
        summary["failed"] = len(checks) - summary["passed"]
    except ProbeError as exc:
        checks.append(checked("probe", False, str(exc)))
        summary["checks"] = checks
        summary["error"] = str(exc)
        exit_code = 1
    finally:
        sleep_screen(serial)

    Path(args.summary_json).parent.mkdir(parents=True, exist_ok=True)
    Path(args.summary_json).write_text(
        json.dumps(summary, indent=2, sort_keys=True) + "\n",
        encoding="utf-8")
    print(f"[INFO] summary: {args.summary_json}")
    for check in summary.get("checks", []):
        print(f"[{'PASS' if check['pass'] else 'FAIL'}] "
              f"{check['check']}: {check['detail']}")
    if "passed" in summary:
        print(f"[INFO] {summary['passed']} passed, "
              f"{summary['failed']} failed")
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
