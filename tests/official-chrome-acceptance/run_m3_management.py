#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""M3 acceptance: real extension management through the engine IPC.

The sequence is driven by ``dev.cem.ipcdriver``, a self-contained test client
that speaks the real framed protocol through the loader's own ``IpcPeer`` and
Binder transport. The client is unexported and carries its fixture inside the
APK; it accepts no input from outside its process. Only an engine-host build
with ``cem_enginehost_acceptance=true`` admits it (the productive ACL admits
official Chrome alone), so this script refuses to draw conclusions from a host
that denies the client.

  Phase A   install an unpacked MV3 fixture through
            ``engine.extension.install``. The engine runs Chromium's real
            ``UnpackedInstaller`` on its own profile and persists the source
            directory in its own restore record.
  Restart   the engine-host process is force-stopped. The next bind starts a
            new process, which must reload the extension from that record.
  Phase B   list (restored set), disable, get, list, enable, get, reload, get,
            list, uninstall, get (NOT_FOUND), list (absent).

Evidence: the driver's two JSON reports, filtered logcat, the capability rows
printed by the loader, and the trimmed compatibility report. The summary omits
device model, serial and ABI. The script deletes nothing on the device; each
report is overwritten by the driver and the script waits for content newer
than what it pre-read.

    python tests/official-chrome-acceptance/run_m3_management.py
    python tests/official-chrome-acceptance/run_m3_management.py --timeout 180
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
DRIVER_INSTALL_ACTIVITY = DRIVER_PACKAGE + "/.InstallActivity"
DRIVER_MANAGE_ACTIVITY = DRIVER_PACKAGE + "/.ManageActivity"
DRIVER_FILES = f"/data/user/0/{DRIVER_PACKAGE}/files"
ENGINE_PACKAGE = "org.chromorph.extension_runtime"
CHROME_PACKAGE = "com.android.chrome"
CHROME_ACTIVITY = CHROME_PACKAGE + "/com.google.android.apps.chrome.Main"
COMPATIBILITY_PATH = f"/data/user/0/{CHROME_PACKAGE}/files/cem/compatibility.json"
DEFAULT_DRIVER_APK = REPO_ROOT / "builds" / "tests" / "ipc-driver" / "ipc-driver-debug.apk"

MANAGEMENT_CAPABILITIES = (
    "engine.extension.install",
    "engine.extension.uninstall",
    "engine.extension.enable",
    "engine.extension.disable",
    "engine.extension.reload",
)

# The exact management sequence DriverCore::runManage issues.
EXPECTED_MANAGE_METHODS = (
    "engine.extension.list",
    "engine.extension.disable",
    "engine.extension.get",
    "engine.extension.list",
    "engine.extension.enable",
    "engine.extension.get",
    "engine.extension.reload",
    "engine.extension.get",
    "engine.extension.list",
    "engine.extension.uninstall",
    "engine.extension.get",
    "engine.extension.list",
)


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
    """Keeps the OLED off between automation steps."""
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
    if proc.returncode != 0:
        return None
    return proc.stdout


def start_activity(serial: str, activity: str) -> None:
    """Starts an unexported test activity as root.

    The shell UID cannot start a non-exported component of another package;
    su asserts the device owner's authority, exactly like the acceptance
    harness does for every other step.
    """
    proc = su(serial, f"am start -W -n {activity}")
    if proc.returncode != 0 or "Error" in proc.stdout:
        raise ProbeError(
            f"cannot start {activity}: {proc.stdout}\n{proc.stderr}")


def wait_report(serial: str, name: str, previous: str | None,
                timeout: float) -> dict:
    """Waits until the driver overwrites its report with a newer document.

    Reports have fixed names per phase, so a previous run's file may still be
    on disk. Waiting for different bytes (the session id differs every run)
    reads this run's report without deleting anything on the device.
    """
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


def run_driver(serial: str, activity: str, report_name: str,
               previous: str | None, timeout: float) -> tuple[dict, dict]:
    started = time.time()
    start_activity(serial, activity)
    report = wait_report(serial, report_name, previous, timeout)
    elapsed_ms = int((time.time() - started) * 1000)
    return report, {"activity": activity, "elapsed_ms": elapsed_ms}


def read_logs(serial: str) -> str:
    """Reads the acceptance tags only, not the whole device log.

    logcat -T with a host-formatted timestamp is not portable across toybox
    builds, and clearing the buffer would destroy unrelated evidence. The
    four tags below are exactly what this acceptance writes and reads back.
    """
    return su(serial, "logcat -d -s CEM CEMIPC CEMEngine CEMDRIVER",
              timeout=120).stdout


def wait_capability(serial: str, capability: str, timeout: float) -> bool:
    """Waits until the loader inside Chrome prints the capability row.

    The row is the loader's own report from the authenticated IPC attach, so
    waiting for it (rather than only reading logs at the end) makes the run
    independent of how fast Chrome finishes startup.
    """
    deadline = time.time() + timeout
    needle = "CEM capability AVAILABLE " + capability
    while time.time() < deadline:
        if needle in read_logs(serial):
            return True
        time.sleep(1.0)
    return False


def trim_logs(logs: str) -> str:
    markers = ("CEM", "CEMDRIVER", "CEMEngine", "CEMIPC")
    lines = [line for line in logs.splitlines()
             if any(marker in line for marker in markers)]
    return "\n".join(lines) + "\n"


def capability_status(logs: str) -> dict[str, str]:
    found: dict[str, str] = {}
    pattern = re.compile(
        r"CEM capability (AVAILABLE|DEGRADED|UNSUPPORTED|RESOLVED|UNKNOWN)"
        r" (engine\.[a-z_.]+) via")
    for match in pattern.finditer(logs):
        found[match.group(2)] = match.group(1)
    return found


def engine_build_id(logs: str) -> str:
    match = re.search(r"CEM engine host started; build=(\S+)", logs)
    return match.group(1) if match else ""


def chrome_version(serial: str) -> str:
    proc = adb(serial, ["shell", "dumpsys", "package", CHROME_PACKAGE],
               check=False)
    match = re.search(r"versionName=(\S+)", proc.stdout)
    return match.group(1) if match else "unknown"


def read_compatibility(serial: str) -> dict | None:
    proc = su(serial, f"cat {COMPATIBILITY_PATH}")
    if proc.returncode != 0 or not proc.stdout.strip():
        return None
    try:
        return json.loads(proc.stdout)
    except json.JSONDecodeError:
        return None


def trimmed_compatibility(report: dict | None) -> dict | None:
    """Keeps capability rows and versions; drops device identity fields."""
    if not isinstance(report, dict):
        return report
    allowed = {"schema", "generated_at", "chrome_version", "engine_build_id",
               "adapter", "rows", "capabilities", "summary"}
    return {key: value for key, value in report.items() if key in allowed}


def checked(name: str, passed: bool, detail: str) -> dict:
    return {"check": name, "pass": bool(passed), "detail": detail}


def steps_of(report: dict) -> list[dict]:
    steps = report.get("steps")
    return [step for step in steps if isinstance(step, dict)] \
        if isinstance(steps, list) else []


def step_by_method(report: dict, method: str) -> list[dict]:
    return [step for step in steps_of(report) if step.get("method") == method]


def last_error(report: dict, method: str) -> str:
    matches = [step for step in step_by_method(report, method)
               if not step.get("ok")]
    return str(matches[-1].get("error")) if matches else ""


def get_extension_steps(report: dict) -> list[dict]:
    rows = []
    for step in step_by_method(report, "engine.extension.get"):
        result = step.get("result")
        rows.append(result.get("extension") or {}
                    if isinstance(result, dict) else {})
    return rows


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=150.0,
                        help="per-driver-phase timeout in seconds")
    parser.add_argument("--driver-apk", default=str(DEFAULT_DRIVER_APK))
    parser.add_argument("--summary-json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m3.json"))
    parser.add_argument("--log-out", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m3-logcat.txt"))
    parser.add_argument("--compatibility-out", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m3-compatibility.json"))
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
        # ---- Preconditions: the acceptance build and the driver are present.
        if not package_installed(serial, ENGINE_PACKAGE):
            raise ProbeError(f"{ENGINE_PACKAGE} is not installed")
        install_driver(serial, Path(args.driver_apk))
        if not package_installed(serial, DRIVER_PACKAGE):
            raise ProbeError(f"{DRIVER_PACKAGE} is still not installed")

        summary["chrome_version"] = chrome_version(serial)
        force_stop(serial, CHROME_PACKAGE)
        force_stop(serial, ENGINE_PACKAGE)
        install_previous = read_remote(
            serial, f"{DRIVER_FILES}/m3-report-install.json")
        manage_previous = read_remote(
            serial, f"{DRIVER_FILES}/m3-report-manage.json")

        # ---- Phase A: a real UnpackedInstaller install.
        install_report, install_meta = run_driver(
            serial, DRIVER_INSTALL_ACTIVITY, "m3-report-install.json",
            install_previous, args.timeout)
        summary["install"] = install_report
        summary["install_meta"] = install_meta
        install_ok = bool(install_report.get("ok"))
        extension_id = str(install_report.get("id") or "")
        install_result = None
        for step in steps_of(install_report):
            if step.get("method") == "engine.extension.install":
                install_result = step.get("result")
                break
        accepted = isinstance(install_result, dict) and \
            install_result.get("ok") is True and \
            install_result.get("state") == "INSTALLED"
        checks.append(checked(
            "install-accepted", accepted,
            "engine.extension.install completed on the native runtime"
            if accepted else str(install_result or install_report.get("error"))))
        checks.append(checked(
            "install-ok", install_ok,
            f"id={extension_id}" if install_ok else
            str(install_report.get("error") or steps_of(install_report))))
        checks.append(checked(
            "install-id", bool(extension_id),
            extension_id or "the install report carries no id"))
        # The follow-up get must show the installed extension and its registry
        # row must say enabled.
        installed_rows = [step for step in
                          step_by_method(install_report, "engine.extension.get")]
        got = installed_rows[-1].get("result") if installed_rows else None
        got_extension = (got or {}).get("extension") if isinstance(got, dict) \
            else None
        checks.append(checked(
            "install-registry-row",
            isinstance(got_extension, dict)
            and got_extension.get("id") == extension_id
            and got_extension.get("enabled") is True,
            json.dumps(got_extension, sort_keys=True)
            if got_extension is not None else "no extension row"))

        # ---- Restart the whole engine process; state must come back from the
        # engine's own record, not from a live object.
        #
        # The install set extensions.ui.developer_mode and scheduled the
        # profile pref write. Wait for that write to land before killing the
        # process: UnpackedInstaller needs the pref when it restores the
        # extension in the next process, and a force-stop cancels pending
        # writes.
        time.sleep(2.0)
        force_stop(serial, ENGINE_PACKAGE)
        time.sleep(1.0)
        summary["engine_restarted"] = True

        # ---- Phase B: management against the restored extension.
        manage_report, manage_meta = run_driver(
            serial, DRIVER_MANAGE_ACTIVITY, "m3-report-manage.json",
            manage_previous, args.timeout)
        summary["manage"] = manage_report
        summary["manage_meta"] = manage_meta
        manage_ok = bool(manage_report.get("ok"))
        methods = tuple(step.get("method") for step in steps_of(manage_report))
        checks.append(checked(
            "manage-sequence", methods == EXPECTED_MANAGE_METHODS,
            f"{len(methods)} steps: {list(methods)}"))
        # The final get is *expected* to answer NOT_FOUND after uninstall;
        # the driver marks that step ok=false with expected_satisfied=true.
        failed = [step for step in steps_of(manage_report)
                  if not step.get("ok")
                  and step.get("expected_satisfied") is not True]
        checks.append(checked(
            "manage-steps", manage_ok and not failed,
            "every management call succeeded" if manage_ok and not failed
            else json.dumps(failed or manage_report.get("error"))))

        # Disable/enable must be observable in the registry rows that follow:
        # get after disable is disabled, get after enable is enabled, get after
        # reload is enabled again, and the final get (after uninstall) has no
        # row at all.
        expected_flags = [False, True, True, None]
        got_flags = [row.get("enabled") for row in
                     get_extension_steps(manage_report)]
        checks.append(checked(
            "manage-registry-transitions",
            len(got_flags) == len(expected_flags)
            and got_flags == expected_flags,
            f"enabled flags after disable/enable/reload/uninstall: {got_flags}"))

        final_get = [step for step in
                     step_by_method(manage_report, "engine.extension.get")]
        absent = bool(final_get) \
            and final_get[-1].get("expected_satisfied") is True
        checks.append(checked(
            "uninstall-absent", absent,
            json.dumps(final_get[-1].get("result"))
            if final_get else "no final get step"))

        # The restored id must be the one installed before the restart.
        checks.append(checked(
            "restart-restored-id",
            manage_report.get("id") == extension_id,
            f"installed={extension_id} managed={manage_report.get('id')}"))

        # Android hands every client of one Service instance the same binder
        # that the first onBind returned, and a binder accepts one registered
        # UID. The driver and Chrome therefore run one after the other: the
        # driver sequence above, then a fresh engine process for Chrome.
        force_stop(serial, ENGINE_PACKAGE)
        force_stop(serial, CHROME_PACKAGE)
        adb(serial, ["shell", "am", "start", "-n", CHROME_ACTIVITY],
            check=False)
        sleep_screen(serial)
        capabilities_seen = wait_capability(
            serial, "engine.extension.install", args.timeout)
        checks.append(checked(
            "loader-capability-log", capabilities_seen,
            "loader reported engine.extension.install AVAILABLE"
            if capabilities_seen else
            "the loader never printed the management capability row"))

        # ---- Logs, capabilities and compatibility.
        logs = read_logs(serial)
        trimmed = trim_logs(logs)
        Path(args.log_out).parent.mkdir(parents=True, exist_ok=True)
        Path(args.log_out).write_text(trimmed, encoding="utf-8")
        summary["log_out"] = args.log_out

        caps = capability_status(trimmed)
        summary["capability_rows"] = caps
        missing = [cap for cap in MANAGEMENT_CAPABILITIES
                   if caps.get(cap) != "AVAILABLE"]
        checks.append(checked(
            "capability-management-available", not missing,
            "all five management methods AVAILABLE" if not missing
            else f"not AVAILABLE: {missing}"))

        restore_seen = bool(re.search(
            r"CEM restored unpacked extension|unpacked restore:.*loaded",
            trimmed))
        checks.append(checked(
            "engine-restore-log", restore_seen,
            "engine logged the unpacked restore after the restart"))

        summary["engine_build_id"] = engine_build_id(trimmed)
        compatibility = trimmed_compatibility(read_compatibility(serial))
        Path(args.compatibility_out).parent.mkdir(parents=True, exist_ok=True)
        Path(args.compatibility_out).write_text(
            json.dumps(compatibility, indent=2, sort_keys=True) + "\n",
            encoding="utf-8")
        summary["compatibility_out"] = args.compatibility_out
        summary["compatibility_rows"] = (
            len(compatibility.get("rows") or [])
            if isinstance(compatibility, dict)
            and isinstance(compatibility.get("rows"), list) else None)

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
