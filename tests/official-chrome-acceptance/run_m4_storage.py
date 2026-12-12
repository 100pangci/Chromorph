#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""M4 acceptance: real extension storage through the engine IPC.

``dev.cem.ipcdriver`` (self-contained, unexported, no external input) installs
the embedded MV3 fixture through the real ``UnpackedInstaller``, then drives
``engine.extension.storage`` with a per-run marker:

  get (absent) -> set {marker,n} -> get (marker+n match) -> keys (marker
  present) -> remove marker -> get (absent) -> uninstall.

The engine answers from ``extensions::StorageFrontend`` and the profile's
local ValueStore (``<profile>/Local Extension Settings/<id>``); no state lives
in this script or in the driver.

Evidence: the driver report, the loader capability row
(``engine.extension.storage`` AVAILABLE), filtered logcat, and a trimmed
summary. No device model, serial or ABI is recorded. The script deletes
nothing on the device and does not clear logcat.

    python tests/official-chrome-acceptance/run_m4_storage.py
"""

from __future__ import annotations

import argparse
import datetime
import json
import re
import subprocess
import sys
import time
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DRIVER_PACKAGE = "dev.cem.ipcdriver"
DRIVER_STORAGE_ACTIVITY = DRIVER_PACKAGE + "/.StorageActivity"
DRIVER_FILES = f"/data/user/0/{DRIVER_PACKAGE}/files"
ENGINE_PACKAGE = "org.chromorph.extension_runtime"
CHROME_PACKAGE = "com.android.chrome"
CHROME_ACTIVITY = CHROME_PACKAGE + "/com.google.android.apps.chrome.Main"
DEFAULT_DRIVER_APK = REPO_ROOT / "builds" / "tests" / "ipc-driver" / "ipc-driver-debug.apk"

# uninstall is its own management call, not a storage op.
EXPECTED_OPS = ("get", "set", "get", "keys", "remove", "get")
EXPECTED_KEYS = ("marker", "n")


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


def package_installed(serial: str, package: str) -> bool:
    proc = adb(serial, ["shell", "pm", "path", package], check=False)
    return proc.returncode == 0 and "package:" in proc.stdout


def install_driver(serial: str, apk: Path) -> None:
    if not apk.is_file():
        raise ProbeError(
            f"driver APK missing at {apk}; build it with "
            "python tests/ipc-driver/build_driver_apk.py")
    proc = adb(serial, ["install", "-r", str(apk)], check=False, timeout=120)
    if proc.returncode != 0 or "Success" not in proc.stdout:
        raise ProbeError(
            f"cannot install the driver: {proc.stdout}\n{proc.stderr}")


def force_stop(serial: str, package: str) -> None:
    adb(serial, ["shell", "am", "force-stop", package], check=False)


def read_remote(serial: str, path: str) -> str | None:
    proc = su(serial, f"cat {path}")
    return proc.stdout if proc.returncode == 0 else None


def start_activity(serial: str, activity: str) -> None:
    proc = su(serial, f"am start -W -n {activity}")
    if proc.returncode != 0 or "Error" in proc.stdout:
        raise ProbeError(f"cannot start {activity}: {proc.stdout}\n{proc.stderr}")


def wait_report(serial: str, name: str, previous: str | None,
                timeout: float) -> dict:
    path = f"{DRIVER_FILES}/{name}"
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
        f"timed out waiting for {path}; last content: {last[:400]!r}")


def read_logs(serial: str) -> str:
    return su(serial, "logcat -d -s CEM CEMIPC CEMEngine CEMDRIVER",
              timeout=120).stdout


def wait_capability(serial: str, capability: str, timeout: float) -> bool:
    deadline = time.time() + timeout
    needle = "CEM capability AVAILABLE " + capability
    while time.time() < deadline:
        if needle in read_logs(serial):
            return True
        time.sleep(1.0)
    return False


def steps_of(report: dict) -> list[dict]:
    steps = report.get("steps")
    return [step for step in steps if isinstance(step, dict)] \
        if isinstance(steps, list) else []


def result_of(step: dict | None) -> dict:
    value = (step or {}).get("result")
    return value if isinstance(value, dict) else {}


def storage_steps(report: dict) -> list[dict]:
    return [step for step in steps_of(report)
            if step.get("method") == "engine.extension.storage"]


def checked(name: str, passed: bool, detail: str) -> dict:
    return {"check": name, "pass": bool(passed), "detail": detail}


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=150.0)
    parser.add_argument("--driver-apk", default=str(DEFAULT_DRIVER_APK))
    parser.add_argument("--summary-json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m4.json"))
    parser.add_argument("--log-out", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m4-logcat.txt"))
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
        if not package_installed(serial, ENGINE_PACKAGE):
            raise ProbeError(f"{ENGINE_PACKAGE} is not installed")
        install_driver(serial, Path(args.driver_apk))
        force_stop(serial, CHROME_PACKAGE)
        force_stop(serial, ENGINE_PACKAGE)
        previous = read_remote(
            serial, f"{DRIVER_FILES}/m4-report-storage.json")

        started = time.time()
        start_activity(serial, DRIVER_STORAGE_ACTIVITY)
        report = wait_report(serial, "m4-report-storage.json", previous,
                             args.timeout)
        summary["storage"] = report
        summary["elapsed_ms"] = int((time.time() - started) * 1000)

        marker = str(report.get("marker") or "")
        storage = storage_steps(report)
        ops = [step.get("result", {}).get("op") if isinstance(step.get("result"), dict)
               else None for step in storage]
        checks.append(checked(
            "storage-sequence",
            ops == list(EXPECTED_OPS),
            f"{len(ops)} storage calls: {ops}"))
        failed = [step for step in steps_of(report) if not step.get("ok")]
        checks.append(checked(
            "storage-report-ok", bool(report.get("ok")) and not failed,
            "every storage call succeeded" if report.get("ok") and not failed
            else json.dumps(failed or report.get("error"))))

        gets = [result_of(step) for step in storage
                if (result_of(step).get("op") == "get")]
        sets = [result_of(step) for step in storage
                if (result_of(step).get("op") == "set")]
        keys = [result_of(step) for step in storage
                if (result_of(step).get("op") == "keys")]
        removes = [result_of(step) for step in storage
                   if (result_of(step).get("op") == "remove")]
        checks.append(checked(
            "storage-empty-before",
            len(gets) >= 1 and not (gets[0].get("data") or {}).get("marker"),
            f"data before set: {gets[0].get('data') if gets else None}"))
        checks.append(checked(
            "storage-set-accepted", bool(sets) and sets[0].get("ok") is True,
            json.dumps(sets[0]) if sets else "no set step"))
        checks.append(checked(
            "storage-get-after",
            len(gets) >= 2
            and isinstance(gets[1].get("data"), dict)
            and gets[1]["data"].get("marker") == marker
            and gets[1]["data"].get("n") == 1,
            json.dumps(gets[1].get("data")) if len(gets) >= 2 else "no get"))
        stored_keys = keys[0].get("keys") if keys else None
        checks.append(checked(
            "storage-keys",
            isinstance(stored_keys, list)
            and all(key in stored_keys for key in EXPECTED_KEYS),
            json.dumps(stored_keys) if keys else "no keys step"))
        checks.append(checked(
            "storage-remove-accepted",
            bool(removes) and removes[0].get("ok") is True,
            json.dumps(removes[0]) if removes else "no remove step"))
        checks.append(checked(
            "storage-gone-after-remove",
            len(gets) >= 3 and "marker" not in (gets[2].get("data") or {}),
            json.dumps(gets[2].get("data")) if len(gets) >= 3 else "no get"))
        uninstalls = [result_of(step) for step in steps_of(report)
                      if step.get("method") == "engine.extension.uninstall"]
        checks.append(checked(
            "storage-uninstalled",
            bool(uninstalls) and uninstalls[-1].get("ok") is True
            and uninstalls[-1].get("extension") is None,
            json.dumps(uninstalls[-1]) if uninstalls else "no uninstall step"))

        # The loader's own capability row comes from a fresh Chrome attach to
        # a fresh engine process, after the driver sequence (the binder admits
        # one registered UID at a time).
        force_stop(serial, ENGINE_PACKAGE)
        force_stop(serial, CHROME_PACKAGE)
        adb(serial, ["shell", "am", "start", "-n", CHROME_ACTIVITY],
            check=False)
        sleep_screen(serial)
        seen = wait_capability(serial, "engine.extension.storage", args.timeout)
        checks.append(checked(
            "capability-storage-available", seen,
            "loader reported engine.extension.storage AVAILABLE" if seen
            else "the loader never printed the storage capability row"))

        logs = read_logs(serial)
        trimmed = "\n".join(
            line for line in logs.splitlines()
            if any(marker_word in line for marker_word in
                   ("CEM", "CEMDRIVER", "CEMEngine", "CEMIPC"))) + "\n"
        Path(args.log_out).parent.mkdir(parents=True, exist_ok=True)
        Path(args.log_out).write_text(trimmed, encoding="utf-8")
        summary["log_out"] = args.log_out
        summary["marker"] = marker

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
    if "checks" in summary:
        for check in summary["checks"]:
            print(f"[{'PASS' if check['pass'] else 'FAIL'}] "
                  f"{check['check']}: {check['detail']}")
        print(f"[INFO] {summary.get('passed', 0)} passed, "
              f"{summary.get('failed', 0)} failed")
    if exit_code != 0:
        print(f"[ERROR] {summary.get('error', 'acceptance failed')}",
              file=sys.stderr)
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
