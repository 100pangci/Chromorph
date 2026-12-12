#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""M4 acceptance: real action, event routing and DNR evaluation.

``dev.cem.ipcdriver`` (self-contained, unexported, no external input) installs
the embedded capabilities fixture through the real ``UnpackedInstaller``,
then drives three further engine surfaces:

  * ``engine.extension.action`` reads the manifest action from Chromium's
    ``ExtensionActionManager`` and dispatches ``action.onClicked`` through the
    real ``EventRouter``;
  * ``engine.event.dispatch`` delivers ``tabs.onActivated`` with tab id
    424242 through the same router;
  * the MV3 worker observes both and writes to ``chrome.storage.local``,
    which the driver reads back through ``engine.extension.storage``;
  * ``engine.dnr.evaluate`` evaluates block, allow, redirect and no-match
    requests against the fixture's static ruleset through ``CompositeMatcher``;
  * uninstall removes the fixture.

Evidence: the driver report, the loader capability rows
(``engine.extension.action``, ``engine.event.dispatch``,
``engine.dnr.evaluate`` AVAILABLE), filtered logcat, and a trimmed summary.
No device model, serial or ABI is recorded. The script deletes nothing on the
device and does not clear logcat.

    python tests/official-chrome-acceptance/run_m4_capabilities.py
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
DRIVER_ACTIVITY = DRIVER_PACKAGE + "/.CapabilitiesActivity"
DRIVER_FILES = f"/data/user/0/{DRIVER_PACKAGE}/files"
DRIVER_REPORT = "m4-report-capabilities.json"
ENGINE_PACKAGE = "org.chromorph.extension_runtime"
CHROME_PACKAGE = "com.android.chrome"
CHROME_ACTIVITY = CHROME_PACKAGE + "/com.google.android.apps.chrome.Main"
DEFAULT_DRIVER_APK = REPO_ROOT / "builds" / "tests" / "ipc-driver" / "ipc-driver-debug.apk"

CAPABILITIES = (
    "engine.extension.action",
    "engine.event.dispatch",
    "engine.dnr.evaluate",
)
TAB_ID = 424242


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


def wait_capabilities(serial: str, timeout: float) -> set[str]:
    """Starts Chrome once and waits until every M4 row is reported AVAILABLE."""
    force_stop(serial, ENGINE_PACKAGE)
    force_stop(serial, CHROME_PACKAGE)
    adb(serial, ["shell", "am", "start", "-n", CHROME_ACTIVITY], check=False)
    sleep_screen(serial)
    deadline = time.time() + timeout
    seen: set[str] = set()
    while time.time() < deadline:
        logs = read_logs(serial)
        for capability in CAPABILITIES:
            if "CEM capability AVAILABLE " + capability in logs:
                seen.add(capability)
        if len(seen) == len(CAPABILITIES):
            break
        time.sleep(1.0)
    return seen


def steps_of(report: dict) -> list[dict]:
    steps = report.get("steps")
    return [step for step in steps if isinstance(step, dict)] \
        if isinstance(steps, list) else []


def step_result(report: dict, method: str, occurrence: int = -1) -> dict:
    matches = [step for step in steps_of(report)
               if step.get("method") == method]
    if not matches:
        return {}
    value = matches[occurrence].get("result")
    return value if isinstance(value, dict) else {}


def dict_field(value, key: str) -> dict:
    raw = value.get(key) if isinstance(value, dict) else None
    return raw if isinstance(raw, dict) else {}


def number_field(value, key: str) -> int | None:
    raw = value.get(key) if isinstance(value, dict) else None
    return raw if isinstance(raw, int) else None


def checked(name: str, passed: bool, detail: str) -> dict:
    return {"check": name, "pass": bool(passed), "detail": detail}


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=180.0)
    parser.add_argument("--driver-apk", default=str(DEFAULT_DRIVER_APK))
    parser.add_argument("--summary-json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m4-capabilities.json"))
    parser.add_argument("--log-out", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m4-capabilities-logcat.txt"))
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
        previous = read_remote(serial, f"{DRIVER_FILES}/{DRIVER_REPORT}")

        started = time.time()
        start_activity(serial, DRIVER_ACTIVITY)
        report = wait_report(serial, DRIVER_REPORT, previous, args.timeout)
        summary["capabilities"] = report
        summary["elapsed_ms"] = int((time.time() - started) * 1000)

        failed = [step for step in steps_of(report) if not step.get("ok")]
        expected_ok = [step for step in steps_of(report)
                       if step.get("expected_satisfied") is True]
        checks.append(checked(
            "capabilities-report-ok",
            bool(report.get("ok")) and not failed,
            "every scripted call succeeded" if report.get("ok") and not failed
            else json.dumps(failed[:3] or report.get("error"))))

        actions = [step for step in steps_of(report)
                   if step.get("method") == "engine.extension.action"]
        action_get = step_result(report, "engine.extension.action", 0)
        action_state = dict_field(action_get, "action")
        checks.append(checked(
            "action-get",
            len(actions) >= 2
            and action_state.get("type") == "action"
            and action_state.get("visible") is True
            and action_state.get("title") == "CEM capabilities fixture"
            and action_state.get("has_popup") is False,
            json.dumps(action_state)))

        click = step_result(report, "engine.extension.action", 1)
        checks.append(checked(
            "action-click-dispatched",
            click.get("event") == "action.onClicked"
            and click.get("dispatched") is True,
            json.dumps(click)))

        tab_event = step_result(report, "engine.event.dispatch")
        checks.append(checked(
            "event-dispatched",
            tab_event.get("event") == "tabs.onActivated"
            and tab_event.get("dispatched") is True,
            json.dumps(tab_event)))

        observed = dict_field(report, "observed")
        observed_data = dict_field(observed, "data")
        checks.append(checked(
            "worker-saw-action-click",
            report.get("action_observed") is True
            and (number_field(observed_data, "cem_action_clicks") or 0) >= 1,
            json.dumps(observed_data)))
        checks.append(checked(
            "worker-saw-tabs-event",
            report.get("event_observed") is True
            and number_field(observed_data, "cem_event_tab_id") == TAB_ID
            and observed_data.get("cem_event_name") == "tabs.onActivated",
            json.dumps(observed_data)))

        def dnr_check(key: str, action_type: str, rule_id: int,
                      redirect: str | None = None) -> dict:
            probe = dict_field(report, key)
            result = dict_field(probe, "result")
            action = dict_field(result, "action")
            passed = (
                probe.get("expected_satisfied") is True
                and result.get("matched") is True
                and action.get("type") == action_type
                and number_field(action, "rule_id") == rule_id)
            if redirect is not None:
                passed = passed and action.get("redirect_url") == redirect
            return checked(key.replace("dnr_", "dnr-"), passed,
                           json.dumps(probe))

        checks.append(dnr_check("dnr_block", "block", 1))
        checks.append(dnr_check("dnr_allow", "allow", 2))
        checks.append(dnr_check(
            "dnr_redirect", "redirect", 3,
            "http://127.0.0.1:8137/cem-target.txt"))
        unmatched = dict_field(report, "dnr_none")
        unmatched_result = dict_field(unmatched, "result")
        checks.append(checked(
            "dnr-no-match",
            unmatched.get("expected_satisfied") is True
            and unmatched_result.get("matched") is False,
            json.dumps(unmatched)))

        uninstalls = [step for step in steps_of(report)
                      if step.get("method") == "engine.extension.uninstall"]
        uninstall_result = step_result(report, "engine.extension.uninstall")
        checks.append(checked(
            "capabilities-uninstalled",
            bool(uninstalls) and uninstalls[-1].get("ok") is True
            and uninstall_result.get("extension") is None,
            json.dumps(uninstall_result)))

        seen = wait_capabilities(serial, args.timeout)
        checks.append(checked(
            "capabilities-available",
            len(seen) == len(CAPABILITIES),
            "loader reported AVAILABLE for " + ", ".join(sorted(seen))
            if seen else "the loader never printed the capability rows"))

        logs = read_logs(serial)
        trimmed = "\n".join(
            line for line in logs.splitlines()
            if any(marker_word in line for marker_word in
                   ("CEM", "CEMDRIVER", "CEMEngine", "CEMIPC"))) + "\n"
        Path(args.log_out).parent.mkdir(parents=True, exist_ok=True)
        Path(args.log_out).write_text(trimmed, encoding="utf-8")
        summary["log_out"] = args.log_out
        summary["expected_ok_steps"] = len(expected_ok)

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
