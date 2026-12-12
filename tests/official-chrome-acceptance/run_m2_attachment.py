#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""M2 acceptance: official Chrome attaches to the native engine host.

Restarts official Chrome on the connected device, waits for the LSPosed module
to complete the engine handshake, and asserts the engine capability rows that
only become AVAILABLE when a real Chromium extension runtime answered over IPC:

    engine.health / engine.capabilities / engine.runtime_state
    engine.extension.list / engine.extension.get

The evidence is the logcat itself: the module prints the session, the
capability table and the compatibility summary; the engine host prints its
state ladder and the real ExtensionRegistry counts. The script writes a
compact summary (no device model, serial or ABI) and the filtered logcat.

Exit status is non-zero unless every required check passes. Missing device or
adb is a hard failure: a skipped M2 run must never read as a pass.

    python tests/official-chrome-acceptance/run_m2_attachment.py
    python tests/official-chrome-acceptance/run_m2_attachment.py \
        --summary-json artifacts/official-chrome-m2.json --timeout 60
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
CHROME_PACKAGE = "com.android.chrome"
CHROME_ACTIVITY = "com.android.chrome/com.google.android.apps.chrome.Main"
RUNTIME_PACKAGE = "org.chromorph.extension_runtime"
RUNTIME_COMPONENT = RUNTIME_PACKAGE + "/.ExtensionRuntimeService"
DEFAULT_ENGINE_BUILD_ID = "chromorph-extension-runtime-g5-159"
COMPATIBILITY_PATH = \
    "/data/user/0/com.android.chrome/files/cem/compatibility.json"

ENGINE_CAPABILITIES = (
    "engine.health",
    "engine.capabilities",
    "engine.runtime_state",
    "engine.extension.list",
    "engine.extension.get",
)


class ProbeError(Exception):
    pass


def adb(serial: str | None, args: list[str], *, check: bool = True,
        timeout: int = 30) -> subprocess.CompletedProcess:
    cmd = ["adb"]
    if serial:
        cmd += ["-s", serial]
    cmd += args
    proc = subprocess.run(cmd, capture_output=True, text=True,
                          errors="replace", timeout=timeout)
    if check and proc.returncode != 0:
        raise ProbeError(f"{' '.join(cmd)} failed: {proc.stderr.strip()}")
    return proc


def device_serial(requested: str | None) -> str:
    proc = adb(None, ["devices"], check=True)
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


def read_logs(serial: str) -> str:
    return adb(serial, ["logcat", "-d", "-s", "CEM", "CEMIPC",
                        "CEMEngine"], check=False).stdout


def wait_for_attachment(serial: str, timeout: float) -> tuple[str, float]:
    deadline = time.time() + timeout
    logs = ""
    started = time.time()
    while time.time() < deadline:
        logs = read_logs(serial)
        if ("CEM engine attachment complete" in logs
                and "CEM engine registry probe:" in logs):
            # One more pass so the per-capability rows that follow the
            # attachment line are included.
            time.sleep(1.0)
            return read_logs(serial), time.time() - started
        time.sleep(1.0)
    raise ProbeError(
        f"engine attachment/probe did not complete within {timeout:.0f}s; "
        f"last log tail:\n{tail(logs, 20)}")


def tail(text: str, lines: int) -> str:
    return "\n".join(text.splitlines()[-lines:])


def capability_status(logs: str) -> dict[str, str]:
    """Reads `CEM capability <STATUS> <id> via ...` rows, last one wins."""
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
    proc = adb(serial, ["shell", "su", "-c", f"cat {COMPATIBILITY_PATH}"],
               check=False)
    if proc.returncode != 0 or not proc.stdout.strip():
        return None
    try:
        return json.loads(proc.stdout)
    except json.JSONDecodeError:
        return None


def checked(name: str, passed: bool, detail: str) -> dict:
    return {"check": name, "pass": bool(passed), "detail": detail}


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=90.0)
    parser.add_argument("--engine-build-id", default=DEFAULT_ENGINE_BUILD_ID,
                        help="engine build id the loader pin must name")
    parser.add_argument("--start-runtime-smoke", action=argparse.BooleanOptionalAction,
                        default=True,
                        help="start the extension runtime with its G3 sample so"
                             " the registry probe has a real row to read")
    parser.add_argument("--summary-json", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m2.json"))
    parser.add_argument("--log-out", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m2-logcat.txt"))
    parser.add_argument("--compatibility-out", default=str(
        REPO_ROOT / "artifacts" / "official-chrome-m2-compatibility.json"))
    args = parser.parse_args(argv)

    try:
        serial = device_serial(args.serial)
    except ProbeError as exc:
        print(f"[ERROR] {exc}", file=sys.stderr)
        return 1

    run_id = datetime.datetime.now(datetime.timezone.utc).strftime(
        "%Y%m%dT%H%M%SZ")
    print(f"[INFO] device {serial}; run {run_id}")

    adb(serial, ["logcat", "-c"], check=False)
    # A fresh runtime process is what proves the bind path; leaving a previous
    # smoke process alive would make an old session look like a new one.
    adb(serial, ["shell", "am", "force-stop", RUNTIME_PACKAGE], check=False)
    if args.start_runtime_smoke:
        # The G3 sample gives the list->get probe a real registry row. This is
        # an explicit device-test start, never the production bind path.
        adb(serial, ["shell", "am", "start-foreground-service", "-n",
                     RUNTIME_COMPONENT], check=False)
    adb(serial, ["shell", "am", "force-stop", CHROME_PACKAGE], check=False)
    time.sleep(1)
    adb(serial, ["shell", "am", "start", "-n", CHROME_ACTIVITY], check=False)
    print("[INFO] official Chrome restarted; waiting for the engine session")

    try:
        logs, elapsed = wait_for_attachment(serial, args.timeout)
    except ProbeError as exc:
        print(f"[ERROR] {exc}", file=sys.stderr)
        return 1

    caps = capability_status(logs)
    checks = []
    actual_build = engine_build_id(logs)
    checks.append(checked(
        "engine build id matches the loader pin",
        actual_build == args.engine_build_id,
        actual_build or "missing build id"))
    # The loader gates M6/M9 on the Phase 7 line; the runtime's own state
    # ladder may also report the same transition with its descriptive text.
    ready = ("CEM native runtime READY" in logs
             or "Chromorph extension runtime READY" in logs)
    checks.append(checked(
        "extension runtime reached READY", ready,
        "CEMEngine READY" if ready else "missing READY line"))

    for capability in ENGINE_CAPABILITIES:
        status = caps.get(capability, "MISSING")
        checks.append(checked(
            f"{capability} is AVAILABLE", status == "AVAILABLE", status))

    probe = re.search(
        r"CEM engine registry probe: count=(\d+) first=(\S*)", logs)
    checks.append(checked(
        "engine.extension.list returned real registry data over IPC",
        bool(probe), probe.group(0) if probe else "missing registry probe"))
    if probe and int(probe.group(1)) > 0:
        get_match = re.search(
            r"CEM engine registry get: id=(\S+) match=(true|false)", logs)
        checks.append(checked(
            "engine.extension.get returned the listed extension",
            bool(get_match and get_match.group(2) == "true"),
            get_match.group(0) if get_match else "missing registry get"))
    elif args.start_runtime_smoke:
        checks.append(checked(
            "the G3 sample is visible to the registry probe", False,
            "count=0 with --start-runtime-smoke"))

    committed = re.search(
        r"CEMIPC\s+: handshake committed thread=(\S+)", logs)
    ack_sent = re.search(r"CEMIPC\s+: HELLO_ACK sent thread=(\S+)", logs)
    ordered = bool(committed and ack_sent
                   and committed.start() < ack_sent.start())
    checks.append(checked(
        "server commits the session before HELLO_ACK is sent", ordered,
        f"{committed.group(1) if committed else 'missing'} -> "
        f"{ack_sent.group(1) if ack_sent else 'missing'}"))

    health_request = re.search(
        r"CEMIPC\s+: request engine\.health id=\d+ thread=(\S+) state=ACTIVE",
        logs)
    checks.append(checked(
        "engine.health is requested after the client handshake is ACTIVE",
        bool(health_request), health_request.group(1) if health_request else
        "missing request line"))

    broken = re.search(r"NOT_HANDSHAKEN|blocking call timed out", logs)
    checks.append(checked(
        "no handshake or request timeout in this run", not broken,
        broken.group(0) if broken else "clean"))

    compatibility = read_compatibility(serial)
    checks.append(checked(
        "compatibility report exists", compatibility is not None,
        "missing " + COMPATIBILITY_PATH if compatibility is None else "present"))
    if compatibility is not None:
        checks.append(checked(
            "compatibility report names the pinned engine build",
            compatibility.get("engine_build_id") == args.engine_build_id,
            str(compatibility.get("engine_build_id", "missing"))))
        engine_rows = {row.get("id"): row
                       for row in compatibility.get("capabilities", [])
                       if str(row.get("id", "")).startswith("engine.")}
        for capability in ENGINE_CAPABILITIES:
            row = engine_rows.get(capability, {})
            checks.append(checked(
                f"compatibility report {capability}",
                row.get("status") == "AVAILABLE",
                str(row.get("status", "missing"))))

    passed = all(check["pass"] for check in checks)
    summary = {
        "schema": "cem.official-chrome-m2/1",
        "run_id": run_id,
        "result": "pass" if passed else "fail",
        "attached_after_seconds": round(elapsed, 2),
        "chrome_version": chrome_version(serial),
        "engine_build_id": engine_build_id(logs),
        "expected_engine_build_id": args.engine_build_id,
        "runtime_smoke_started": args.start_runtime_smoke,
        "capabilities": {cap: caps.get(cap, "MISSING")
                         for cap in ENGINE_CAPABILITIES},
        "checks": checks,
    }

    out = Path(args.summary_json)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    Path(args.log_out).write_text(logs, encoding="utf-8")
    if compatibility is not None:
        # Keep only what the check cites: the host identity block carries
        # device-specific artifact hashes and an ABI, which the artifact
        # convention deliberately keeps out of committed evidence.
        compact = {
            "schema": compatibility.get("schema"),
            "protocol_version": compatibility.get("protocol_version"),
            "engine_build_id": compatibility.get("engine_build_id"),
            "session": compatibility.get("session"),
            "ok": compatibility.get("ok"),
            "requirements": compatibility.get("requirements", []),
            "capabilities": [
                row for row in compatibility.get("capabilities", [])
                if str(row.get("id", "")).startswith("engine.")
            ],
        }
        Path(args.compatibility_out).write_text(
            json.dumps(compact, indent=2) + "\n", encoding="utf-8")

    for check in checks:
        mark = "PASS" if check["pass"] else "FAIL"
        print(f"[{mark}] {check['check']}: {check['detail']}")
    print(f"[INFO] summary: {out}")
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
