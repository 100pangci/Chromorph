#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""M3b acceptance: a user-disabled extension stays disabled across restart.

The restore pass re-runs Chromium's real ``UnpackedInstaller`` for every
recorded unpacked directory. That path finishes in
``ExtensionRegistrar::AddNewOrUpdatedExtension``, which asks the embedder
delegate for the disable reasons to persist. Chrome's own delegate inherits
the extension's existing reasons; a delegate that returns the default empty
set would silently re-enable a disabled extension. This run proves the
runtime keeps the real behaviour:

  Phase A   install the embedded MV3 fixture (``InstallActivity``).
  Phase D   disable it; the registry row must report ``enabled=false``.
  Restart   force-stop the engine process.
  Phase R   a fresh process must restore the extension as *disabled*, then
            enable and uninstall it so the profile is clean.

The driver is the same unexported acceptance client as M3; only an engine
build with ``cem_enginehost_acceptance=true`` admits it.

    python tests/official-chrome-acceptance/run_m3_disable_restore.py
"""

from __future__ import annotations

import argparse
import datetime
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import run_m3_management as m3  # noqa: E402

DRIVER_INSTALL_ACTIVITY = m3.DRIVER_PACKAGE + "/.InstallActivity"
DRIVER_DISABLE_ACTIVITY = m3.DRIVER_PACKAGE + "/.DisableActivity"
DRIVER_RESTORE_ACTIVITY = m3.DRIVER_PACKAGE + "/.RestoreCheckActivity"


def checked(name: str, passed: bool, detail: str) -> dict:
    return {"check": name, "pass": bool(passed), "detail": detail}


def steps(report: dict) -> list[dict]:
    raw = report.get("steps")
    return [step for step in raw if isinstance(step, dict)] \
        if isinstance(raw, list) else []


def all_steps_ok(report: dict) -> bool:
    return bool(report.get("ok")) and all(
        step.get("ok") is True for step in steps(report))


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=150.0)
    parser.add_argument("--driver-apk", default=str(m3.DEFAULT_DRIVER_APK))
    parser.add_argument("--summary-json", default=str(
        m3.REPO_ROOT / "artifacts" / "official-chrome-m3-disable-restore.json"))
    parser.add_argument("--log-out", default=str(
        m3.REPO_ROOT / "artifacts" / "official-chrome-m3-disable-restore-logcat.txt"))
    args = parser.parse_args(argv)

    try:
        serial = m3.device_serial(args.serial)
    except m3.ProbeError as exc:
        print(f"[ERROR] {exc}", file=sys.stderr)
        return 1

    run_id = datetime.datetime.now(datetime.timezone.utc).strftime(
        "%Y%m%dT%H%M%SZ")
    print(f"[INFO] device {serial}; run {run_id}")
    checks: list[dict] = []
    summary: dict = {"run_id": run_id}
    exit_code = 0

    try:
        if not m3.package_installed(serial, m3.ENGINE_PACKAGE):
            raise m3.ProbeError(f"{m3.ENGINE_PACKAGE} is not installed")
        m3.install_driver(serial, Path(args.driver_apk))
        m3.force_stop(serial, m3.CHROME_PACKAGE)
        m3.force_stop(serial, m3.ENGINE_PACKAGE)

        previous_install = m3.read_remote(
            serial, f"{m3.DRIVER_FILES}/m3-report-install.json")
        previous_disable = m3.read_remote(
            serial, f"{m3.DRIVER_FILES}/m3-report-disable.json")
        previous_restore = m3.read_remote(
            serial, f"{m3.DRIVER_FILES}/m3-report-restore-check.json")

        # ---- Phase A: install the fixture and persist its id.
        install_report, install_meta = m3.run_driver(
            serial, DRIVER_INSTALL_ACTIVITY, "m3-report-install.json",
            previous_install, args.timeout)
        summary["install"] = install_report
        summary["install_meta"] = install_meta
        extension_id = str(install_report.get("id") or "")
        checks.append(checked(
            "install-ok", bool(install_report.get("ok")) and bool(extension_id),
            f"id={extension_id}" if install_report.get("ok")
            else str(install_report.get("error"))))

        # ---- Phase D: disable and read the row back.
        disable_report, disable_meta = m3.run_driver(
            serial, DRIVER_DISABLE_ACTIVITY, "m3-report-disable.json",
            previous_disable, args.timeout)
        summary["disable"] = disable_report
        summary["disable_meta"] = disable_meta
        checks.append(checked(
            "disable-ok", all_steps_ok(disable_report),
            "disable completed and the registry row reports enabled=false"
            if all_steps_ok(disable_report)
            else json.dumps(disable_report.get("error")
                            or disable_report.get("steps"))))
        checks.append(checked(
            "disable-row",
            disable_report.get("id") == extension_id
            and disable_report.get("enabled") is False,
            f"id={disable_report.get('id')} enabled="
            f"{disable_report.get('enabled')}"))

        # ---- Restart the whole engine process.
        time.sleep(2.0)
        m3.force_stop(serial, m3.ENGINE_PACKAGE)
        time.sleep(1.0)

        # ---- Phase R: the restored row must still be disabled.
        restore_report, restore_meta = m3.run_driver(
            serial, DRIVER_RESTORE_ACTIVITY, "m3-report-restore-check.json",
            previous_restore, args.timeout)
        summary["restore"] = restore_report
        summary["restore_meta"] = restore_meta
        checks.append(checked(
            "restart-restored-disabled",
            restore_report.get("id") == extension_id
            and restore_report.get("restored_enabled") is False,
            f"id={restore_report.get('id')} restored_enabled="
            f"{restore_report.get('restored_enabled')}"))
        checks.append(checked(
            "restore-steps", all_steps_ok(restore_report)
            and restore_report.get("enabled_after_enable") is True,
            "restored row disabled; enable and uninstall succeeded"
            if all_steps_ok(restore_report) else
            json.dumps(restore_report.get("error")
                       or restore_report.get("steps"))))

        logs = m3.read_logs(serial)
        Path(args.log_out).parent.mkdir(parents=True, exist_ok=True)
        Path(args.log_out).write_text(m3.trim_logs(logs), encoding="utf-8")
        summary["log_out"] = args.log_out

        summary["checks"] = checks
        summary["passed"] = sum(1 for check in checks if check["pass"])
        summary["failed"] = len(checks) - summary["passed"]
    except m3.ProbeError as exc:
        checks.append(checked("probe", False, str(exc)))
        summary["checks"] = checks
        summary["error"] = str(exc)
        exit_code = 1
    finally:
        m3.sleep_screen(serial)

    Path(args.summary_json).parent.mkdir(parents=True, exist_ok=True)
    Path(args.summary_json).write_text(
        json.dumps(summary, indent=2, sort_keys=True) + "\n",
        encoding="utf-8")
    print(f"[INFO] summary: {args.summary_json}")
    for check in summary.get("checks", []):
        print(f"[{'PASS' if check['pass'] else 'FAIL'}] "
              f"{check['check']}: {check['detail']}")
    if "checks" in summary:
        print(f"[INFO] {summary.get('passed', 0)} passed, "
              f"{summary.get('failed', 0)} failed")
    if exit_code != 0:
        print(f"[ERROR] {summary.get('error', 'acceptance failed')}",
              file=sys.stderr)
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
