#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""G8 acceptance: CRX3 install through Chromium's real CrxInstaller.

The test driver embeds one RSA-2048 signed CRX3 and a copy with one signature
byte flipped. It asks the extension runtime to install both through
``engine.extension.install`` with the ``crx`` payload. The runtime writes each
archive into its own staging directory and hands it to the upstream
``extensions::CrxInstaller``; no byte is verified or unpacked by Java.

This run proves:

  * the signed archive installs, its id is the one the CRX3 signed header
    declares (SHA-256 of the embedded SPKI), and the registry row matches the
    manifest name and version;
  * the installed worker actually runs: an external message opens a real
    ``MessageService`` channel, the worker answers, and its own
    ``chrome.storage.local`` record names the same nonce and extension id;
  * the tampered archive is refused with the upstream verifier's typed
    ``CRX_SIGNATURE_VERIFICATION_FAILED`` reason (18) and does not disturb the
    valid install;
  * after a full extension-runtime process restart, the CRX install is
    restored from the extension prefs with the same manifest, and uninstall
    cleans it up;
  * the loader log shows the native runtime received the signed id, completed
    the install, and logged the restored CRX id.

Evidence: the driver's two JSON reports, a filtered CEM logcat, and the
summary. The driver and runtime are force-stopped and the screen is locked at
the end.

    python tests/official-chrome-acceptance/run_g8_crx_install.py

The device must be awake and unlocked. The run never holds the device
password.
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import cem_device as cd  # noqa: E402

REPO_ROOT = cd.REPO_ROOT
DRIVER_PACKAGE = "dev.cem.ipcdriver"
DRIVER_ACTIVITY = DRIVER_PACKAGE + "/.CrxInstallActivity"
DRIVER_RESTORE_ACTIVITY = DRIVER_PACKAGE + "/.CrxRestoreActivity"
DRIVER_FILES = f"/data/user/0/{DRIVER_PACKAGE}/files"
DRIVER_APK = REPO_ROOT / "builds/tests/ipc-driver/ipc-driver-debug.apk"
FIXTURE_DIR = REPO_ROOT / "builds/tests/ipc-driver/crx-fixture"
FIXTURE_METADATA = FIXTURE_DIR / "cem-crx-fixture.json"
REPORT_NAME = "g8-report-crx.json"
REPORT_NAME_RESTORE = "g8-report-crx-restore.json"
SCHEMA = "cem.ipcdriver-g8/1"
SCHEMA_RESTORE = "cem.ipcdriver-g8-restore/1"
LOG_TAGS = "CEM CEMEngine CEMDRIVER chromium"


def read_remote(serial: str, path: str) -> str | None:
    proc = cd.su(serial, f"cat {path}")
    if proc.returncode != 0:
        return None
    return proc.stdout


def install_driver(serial: str, apk: Path) -> str:
    if not apk.is_file():
        raise cd.ProbeError(
            f"driver APK missing at {apk}; build it with "
            "python tests/ipc-driver/build_driver_apk.py")
    proc = cd.adb(serial, ["install", "-r", str(apk)], check=False,
                  timeout=180)
    if proc.returncode != 0 or "Success" not in proc.stdout:
        raise cd.ProbeError(
            f"cannot install the driver: {proc.stdout}\n{proc.stderr}")
    return proc.stdout.strip().splitlines()[-1]


def start_activity(serial: str, activity: str) -> None:
    proc = cd.su(serial, f"am start -W -n {activity}")
    if proc.returncode != 0 or "Error" in proc.stdout:
        raise cd.ProbeError(
            f"cannot start {activity}: {proc.stdout}\n{proc.stderr}")


def wait_report(serial: str, name: str, schema: str, previous: str | None,
                timeout: float) -> dict:
    """Waits until the driver overwrites its fixed-name report."""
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
            if isinstance(report, dict) and report.get("schema") == schema:
                return report
        time.sleep(0.5)
    raise cd.ProbeError(
        f"timed out waiting for {path}; last content: {last[:400]!r}")


def read_logs(serial: str) -> str:
    return cd.logcat(serial, LOG_TAGS, timeout=120)


def id_from_spki_sha256(spki_sha256: str) -> str:
    """The a-p extension id crx_file::id_util derives from an SPKI hash."""
    digest = bytes.fromhex(spki_sha256)[:16]
    return "".join(chr(ord("a") + int(ch, 16)) for ch in digest.hex())


def step_by_method(report: dict, method: str) -> list[dict]:
    return [step for step in report.get("steps", [])
            if isinstance(step, dict) and step.get("method") == method]


def fixture_checks(metadata: dict) -> tuple[bool, str]:
    """Validates the embedded fixture metadata on the host side."""
    try:
        extension = metadata["extension"]
        crx = metadata["crx"]
        tampered = metadata["tampered"]
        crx_path = FIXTURE_DIR / crx["file"]
        if not crx_path.is_file():
            return False, f"{crx_path} is missing"
        digest = hashlib.sha256(crx_path.read_bytes()).hexdigest()
        if digest != crx["sha256"]:
            return False, "CRX sha256 does not match its metadata"
        if hashlib.sha256((FIXTURE_DIR / tampered["file"]).read_bytes()
                          ).hexdigest() != tampered["sha256"]:
            return False, "tampered CRX sha256 does not match its metadata"
        derived = id_from_spki_sha256(metadata["public_key_spki_sha256"])
        if derived != extension["id"]:
            return False, (f"declared id {extension['id']} is not derived"
                           f" from the SPKI ({derived})")
        if tampered["verification"] != "invalid-signature":
            return False, "generator did not confirm the tampered rejection"
        return True, (f"id={extension['id']} crx_sha256={digest[:16]}…"
                      f" size={crx['size']}")
    except (KeyError, TypeError, ValueError) as error:
        return False, f"fixture metadata is incomplete: {error}"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default=None)
    parser.add_argument("--timeout", type=float, default=120.0)
    parser.add_argument("--json", default=str(
        REPO_ROOT / "artifacts" / "phase8-extension-g8-crx-install.json"))
    parser.add_argument("--logcat", default=str(
        REPO_ROOT / "artifacts" /
        "phase8-extension-g8-crx-install-logcat.txt"))
    args = parser.parse_args()

    serial = cd.device_serial(args.serial)
    report: dict = {
        "schema": "cem.extension-runtime-g8-crx-install/1",
        "serial": serial,
        "run_id": datetime.datetime.now(datetime.timezone.utc)
        .strftime("%Y%m%dT%H%M%SZ"),
        "checks": [],
        "failed": 0,
        "driver_report": None,
        "fixture": None,
    }
    log_text = ""

    def add(name: str, ok: bool, detail: str) -> None:
        report["checks"].append(
            {"check": name, "pass": bool(ok), "detail": detail})
        if not ok:
            report["failed"] += 1
        print(("PASS " if ok else "FAIL ") + name + " — " + detail)

    try:
        cd.require_unlocked(serial)
        add("prerequisite-extension-runtime",
            cd.package_installed(serial, cd.ENGINE_PACKAGE),
            cd.ENGINE_PACKAGE + " installed")

        if not FIXTURE_METADATA.is_file():
            raise cd.ProbeError(
                f"missing {FIXTURE_METADATA}; rebuild the driver APK")
        metadata = json.loads(FIXTURE_METADATA.read_text(encoding="utf-8"))
        report["fixture"] = {
            "id": metadata["extension"]["id"],
            "name": metadata["extension"]["name"],
            "version": metadata["extension"]["version"],
            "crx_sha256": metadata["crx"]["sha256"],
            "crx_size": metadata["crx"]["size"],
            "tampered_sha256": metadata["tampered"]["sha256"],
            "public_key_spki_sha256": metadata["public_key_spki_sha256"],
        }
        fixture_ok, fixture_detail = fixture_checks(metadata)
        add("fixture-metadata-consistent", fixture_ok, fixture_detail)
        expected_id = metadata["extension"]["id"]

        install_line = install_driver(serial, DRIVER_APK)
        add("driver-installed", True, install_line)

        cd.force_stop(serial, DRIVER_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        cd.logcat_clear(serial)
        previous = read_remote(serial, f"{DRIVER_FILES}/{REPORT_NAME}")

        start_activity(serial, DRIVER_ACTIVITY)
        driver = wait_report(serial, REPORT_NAME, SCHEMA, previous,
                             args.timeout)
        report["driver_report"] = driver
        add("driver-phase-ok", bool(driver.get("ok")),
            "driver reported ok=" + str(driver.get("ok")))

        add("reported-id-matches-signed-header",
            driver.get("expected_id") == expected_id
            and driver.get("id_matches") is True,
            f"expected={expected_id} report={driver.get('expected_id')}")

        install_steps = step_by_method(driver, "engine.extension.install")
        first = install_steps[0] if install_steps else {}
        first_result = first.get("result") if isinstance(
            first.get("result"), dict) else {}
        add("install-format-crx",
            bool(install_steps) and first.get("ok") is True
            and first_result.get("format") == "crx"
            and first_result.get("state") == "INSTALLED",
            f"install result format={first_result.get('format')}"
            f" state={first_result.get('state')}")

        add("install-row-name-version",
            driver.get("name_matches") is True
            and driver.get("version_matches") is True
            and driver.get("install_row_present") is True,
            f"name={metadata['extension']['name']}"
            f" version={metadata['extension']['version']}")

        add("registry-listed-after-install",
            driver.get("absent_before_install") is True
            and driver.get("listed_after_install") is True,
            "absent before install, listed afterwards")

        # The archive's code must actually run: a real external message opens
        # a MessageService channel to the CRX-installed worker, and the worker
        # records its answer in the runtime's own storage.
        message_steps = step_by_method(driver, "engine.runtime.message")
        send_step = message_steps[0] if message_steps else {}
        poll_step = message_steps[-1] if len(message_steps) > 1 else {}
        send_result = send_step.get("result") if isinstance(
            send_step.get("result"), dict) else {}
        poll_result = poll_step.get("result") if isinstance(
            poll_step.get("result"), dict) else {}
        answer = str(poll_result.get("response_json") or "")
        add("crx-worker-answered-external-message",
            driver.get("message_answered") is True
            and send_step.get("ok") is True
            and send_result.get("state") == "pending"
            and poll_result.get("state") == "done"
            and "g8-pong" in answer,
            f"nonce={driver.get('message_nonce')} answer={answer[:200]}")
        add("crx-worker-storage-recorded",
            driver.get("worker_storage_nonce_matches") is True
            and driver.get("worker_storage_identity") is True,
            json.dumps(driver.get("worker_storage")))

        tampered_steps = step_by_method(
            driver, "engine.extension.install")[1:]
        tampered = tampered_steps[0] if tampered_steps else {}
        tampered_error = str(tampered.get("error") or "")
        add("tampered-signature-refused",
            driver.get("tampered_refused") is True
            and tampered.get("ok") is False
            and tampered.get("expected_satisfied") is True
            and "CRX_SIGNATURE_VERIFICATION_FAILED" in tampered_error
            # SandboxedUnpackerFailureReason::CRX_SIGNATURE_VERIFICATION_FAILED
            # is 18; the typed reason proves the verifier path, not a generic
            # unpack failure.
            and "sandbox_failure_detail=18" in tampered_error,
            tampered_error)

        add("valid-install-survived-tampered",
            driver.get("listed_after_reject") is True,
            "registry still lists the valid install after the refusal")

        # Restart leg: CrxInstaller records the archive under the INTERNAL
        # location. A full runtime process restart must rebuild it from the
        # extension prefs and expose the same manifest again.
        cd.force_stop(serial, DRIVER_PACKAGE)
        cd.force_stop(serial, cd.ENGINE_PACKAGE)
        previous_restore = read_remote(
            serial, f"{DRIVER_FILES}/{REPORT_NAME_RESTORE}")
        start_activity(serial, DRIVER_RESTORE_ACTIVITY)
        restore = wait_report(serial, REPORT_NAME_RESTORE, SCHEMA_RESTORE,
                              previous_restore, args.timeout)
        report["restore_report"] = restore
        add("crx-restored-after-runtime-restart",
            bool(restore.get("ok")) is True
            and restore.get("restored_listed") is True
            and restore.get("restored_name_matches") is True
            and restore.get("restored_version_matches") is True
            and restore.get("restored_enabled") is True,
            "restored id=" + str(restore.get("expected_id"))
            + " listed=" + str(restore.get("restored_listed")))
        nonce = driver.get("message_nonce")
        add("worker-local-and-offline-sync-isolated-after-restart",
            bool(nonce) and restore.get("local_nonce") == nonce
            and restore.get("sync_nonce") == "sync-" + nonce,
            "same key, distinct values read after a runtime restart")
        add("uninstalled-clean-after-restore",
            restore.get("cleanup_uninstalled") is True,
            "post-restore engine.extension.get reported NOT_FOUND")

        log_text = read_logs(serial)
        accepted_line = next(
            (line for line in log_text.splitlines()
             if "CRX3 install accepted:" in line
             and expected_id in line), "")
        add("runtime-log-native-accepted", bool(accepted_line),
            accepted_line.strip() or "no CEMEngine accepted line")

        done_line = next(
            (line for line in log_text.splitlines()
             if "CRX3 install result:" in line
             and expected_id in line
             and "state=done" in line), "")
        add("runtime-log-install-done", bool(done_line),
            done_line.strip() or "no CEMEngine completion line")

        reject_line = next(
            (line for line in log_text.splitlines()
             if "CRX3 install result:" in line
             and expected_id in line
             and "state=failed" in line
             and "CRX_SIGNATURE_VERIFICATION_FAILED" in line), "")
        add("runtime-log-tampered-refused", bool(reject_line),
            reject_line.strip() or "no CEMEngine signature-failure line")

        restored_line = next(
            (line for line in log_text.splitlines()
             if "CEM restored CRX extension" in line
             and expected_id in line), "")
        add("runtime-log-crx-restored", bool(restored_line),
            restored_line.strip() or "no restored-CRX evidence line")
        restore_pass_line = next(
            (line for line in log_text.splitlines()
             if "CRX restore pass:" in line and "restored=1" in line), "")
        add("runtime-log-crx-restore-pass", bool(restore_pass_line),
            restore_pass_line.strip() or "no CRX restore pass line")
    except cd.ProbeError as error:
        add("run", False, str(error))
    except Exception as error:  # noqa: BLE001 - report, do not mask
        add("run", False, f"{type(error).__name__}: {error}")
    finally:
        try:
            if not log_text:
                log_text = read_logs(serial)
            Path(args.logcat).write_text(log_text, encoding="utf-8")
        except Exception:  # noqa: BLE001
            pass
        # Cleanup must never skip the screen lock: each step is isolated so a
        # timeout or adb failure in force-stop cannot strand the device awake.
        for package in (DRIVER_PACKAGE, cd.ENGINE_PACKAGE):
            try:
                cd.force_stop(serial, package)
            except Exception:  # noqa: BLE001
                pass
        try:
            cd.sleep_screen(serial)
        except Exception:  # noqa: BLE001
            pass

    report["logcat"] = args.logcat
    report["passed"] = len(report["checks"]) - report["failed"]
    Path(args.json).write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8")
    print(f"[INFO] {report['passed']} passed, {report['failed']} failed")
    print(f"[OK] G8 summary: {args.json}")
    return 0 if report["failed"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
