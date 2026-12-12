#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""在 Android 真机上验证 G3 扩展运行时 APK：Service 启动、真实扩展加载与持久化。"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import shlex
import subprocess
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_APK = ROOT / "builds/engine/extension-apk-arm64/apks/ChromorphExtensionRuntime.apk"
PACKAGE = "org.chromorph.extension_runtime"
COMPONENT = f"{PACKAGE}/.ExtensionRuntimeService"
PROFILE_TAIL = "app_chromorph_extension_runtime/extension_profile"
EXPECTED_EXTENSION_NAME = "Chromorph G3 Smoke"
EXPECTED_EXTENSION_VERSION = "1.0.0"
# Extension::location() 记录的是 mojom::ManifestLocation 枚举数值，kUnpacked = 4。
UNPACKED_LOCATION = 4


def adb(serial: str | None, *args: str, check: bool = True) -> subprocess.CompletedProcess:
    command = ["adb", "-s", serial] if serial else ["adb"]
    return subprocess.run([*command, *args], check=check, capture_output=True,
                          text=True, timeout=120)


def shell(serial: str | None, *args: str, check: bool = True) -> subprocess.CompletedProcess:
    return adb(serial, "shell", shlex.join(args), check=check)


def sha256(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def expected_extension_id(path: str) -> str:
    digest = hashlib.sha256(path.encode("utf-8")).digest()[:16].hex()
    return digest.translate(str.maketrans("0123456789abcdef", "abcdefghijklmnop"))


def status_line(dump: str) -> str | None:
    candidates = [line.strip() for line in dump.splitlines() if line.strip().startswith("{")]
    ready = [line for line in candidates if '"ready"' in line]
    return ready[-1] if ready else None


def parse_status(dump: str) -> dict | None:
    line = status_line(dump)
    if line is None:
        return None
    try:
        value = json.loads(line)
    except json.JSONDecodeError:
        return None
    return value if isinstance(value, dict) else None


def dumpsys_service(serial: str | None) -> str:
    return shell(serial, "dumpsys", "activity", "service", COMPONENT, check=False).stdout


def wait_status(serial: str | None, timeout: float = 180.0) -> dict | None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        status = parse_status(dumpsys_service(serial))
        if status and status.get("ready"):
            return status
        if status and not status.get("ready") and "error" in status:
            return status
        time.sleep(2)
    return None


def pid_of(serial: str | None) -> int | None:
    output = shell(serial, "pidof", "-s", PACKAGE, check=False).stdout.strip()
    return int(output) if output.isdigit() else None


def extension_settings(prefs_json: object) -> dict:
    """Chromium 的 Preferences 把点号键序列化成嵌套字典。"""
    if not isinstance(prefs_json, dict):
        return {}
    extensions = prefs_json.get("extensions")
    if isinstance(extensions, dict) and isinstance(extensions.get("settings"), dict):
        return extensions["settings"]
    flat = prefs_json.get("extensions.settings")
    return flat if isinstance(flat, dict) else {}


def logcat_tail(serial: str | None, lines: int = 300) -> str:
    result = shell(serial, "logcat", "-d", "-v", "brief", "-t", str(lines), check=False)
    return result.stdout


def apk_checks(apk: Path, report: dict) -> None:
    checks = report["checks"]
    with zipfile.ZipFile(apk) as archive:
        names = set(archive.namelist())
    checks["apk_native_library"] = {
        "pass": f"lib/arm64-v8a/libchromorph_extension_runtime_apk.so" in names,
        "entries": sorted(name for name in names if name.startswith("lib/")),
    }
    assets = sorted(name for name in names if name.startswith("assets/"))
    checks["apk_assets"] = {
        "pass": "assets/chromorph_extension_runtime.pak" in names
        and "assets/icudtl.dat" in names,
        "entries": assets,
    }
    aapt2 = (ROOT / "upstream/chromium/src/third_party/android_sdk/public/build-tools/"
             "37.0.0/aapt2")
    if aapt2.is_file():
        result = subprocess.run([str(aapt2), "dump", "badging", str(apk)],
                                capture_output=True, text=True, timeout=120)
        badging = result.stdout
        checks["apk_manifest"] = {
            "pass": result.returncode == 0
            and f"package: name='{PACKAGE}'" in badging
            and "launchable-activity:" not in badging,
            "launchable_activity": "launchable-activity:" in badging,
            "package_line": next((line for line in badging.splitlines()
                                  if line.startswith("package:")), None),
        }
    else:
        checks["apk_manifest"] = {"pass": False, "error": f"缺少 aapt2: {aapt2}"}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, default=DEFAULT_APK)
    parser.add_argument("--serial")
    parser.add_argument("--json", type=Path, required=True)
    parser.add_argument("--skip-lock", action="store_true",
                        help="debug only: do not lock the screen at the end")
    args = parser.parse_args(argv)
    if not args.apk.is_file():
        parser.error(f"缺少 APK 制品 {args.apk}")

    report: dict = {
        "scope": "g3_service_only_extension_runtime",
        "apk": str(args.apk),
        "apk_sha256": sha256(args.apk),
        "android_sdk": shell(args.serial, "getprop", "ro.build.version.sdk").stdout.strip(),
        "android_abi": shell(args.serial, "getprop", "ro.product.cpu.abi").stdout.strip(),
        "device_model": shell(args.serial, "getprop", "ro.product.model").stdout.strip(),
        "checks": {},
        "status": {},
    }
    checks = report["checks"]
    cleanup_ok = False
    locked = False
    try:
        apk_checks(args.apk, report)

        install = adb(args.serial, "install", "-r", str(args.apk), check=False)
        install_output = (install.stdout + install.stderr).strip()
        checks["install"] = {
            "pass": install.returncode == 0 and "Success" in install_output,
            "output": install_output[-2000:],
        }

        shell(args.serial, "logcat", "-c", check=False)
        start = shell(args.serial, "am", "start-foreground-service", "-n", COMPONENT,
                      check=False)
        checks["service_start"] = {
            "pass": start.returncode == 0,
            "output": (start.stdout + start.stderr).strip()[-1000:],
        }

        first = wait_status(args.serial)
        report["status"]["first_start"] = first
        checks["runtime_ready"] = {
            "pass": bool(first and first.get("ready")),
            "observed": first,
        }

        app_data = f"/data/user/0/{PACKAGE}"
        expected_id = expected_extension_id(f"{app_data}/app_unpacked_extensions/g3_smoke")
        fields_ok = bool(
            first
            and first.get("extension_id") == expected_id
            and first.get("extension_name") == EXPECTED_EXTENSION_NAME
            and first.get("extension_version") == EXPECTED_EXTENSION_VERSION
            and first.get("manifest_version") == 3
            and first.get("location") == UNPACKED_LOCATION
            and first.get("enabled") is True
            and first.get("extension_path") == f"{app_data}/app_unpacked_extensions/g3_smoke"
        )
        checks["extension_fields"] = {
            "pass": fields_ok,
            "expected_id": expected_id,
            "observed": first,
        }

        process_pid = pid_of(args.serial)
        checks["process_alive"] = {
            "pass": bool(first and process_pid == first.get("pid")),
            "pidof": process_pid,
            "status_pid": first.get("pid") if first else None,
        }

        ls_profile = shell(args.serial, "run-as", PACKAGE, "ls", "-lR",
                           f"/data/user/0/{PACKAGE}/{PROFILE_TAIL}", check=False)
        prefs = shell(args.serial, "run-as", PACKAGE, "cat",
                      f"/data/user/0/{PACKAGE}/{PROFILE_TAIL}/Preferences", check=False)
        checks["profile_persisted"] = {
            "pass": ls_profile.returncode == 0 and prefs.returncode == 0
            and "Preferences" in ls_profile.stdout,
            "listing": ls_profile.stdout[-3000:],
        }
        try:
            prefs_json = json.loads(prefs.stdout)
        except json.JSONDecodeError:
            prefs_json = None
        settings = extension_settings(prefs_json)
        checks["extension_prefs_recorded"] = {
            "pass": bool(first) and first.get("extension_id") in settings,
            "settings_keys": sorted(settings),
        }

        force_stop = shell(args.serial, "am", "force-stop", PACKAGE, check=False)
        deadline = time.monotonic() + 30
        while pid_of(args.serial) is not None and time.monotonic() < deadline:
            time.sleep(1)
        checks["force_stop"] = {
            "pass": force_stop.returncode == 0 and pid_of(args.serial) is None,
        }

        restart = shell(args.serial, "am", "start-foreground-service", "-n", COMPONENT,
                        check=False)
        second = wait_status(args.serial)
        report["status"]["second_start"] = second
        checks["restart_ready"] = {
            "pass": restart.returncode == 0 and bool(second and second.get("ready")),
            "observed": second,
        }
        checks["restart_stable_id"] = {
            "pass": bool(first and second
                         and first.get("extension_id") == second.get("extension_id")),
            "first_id": first.get("extension_id") if first else None,
            "second_id": second.get("extension_id") if second else None,
        }

        prefs_after = shell(args.serial, "run-as", PACKAGE, "cat",
                            f"/data/user/0/{PACKAGE}/{PROFILE_TAIL}/Preferences",
                            check=False)
        try:
            after_json = json.loads(prefs_after.stdout)
        except json.JSONDecodeError:
            after_json = None
        after_settings = extension_settings(after_json)
        checks["prefs_survive_restart"] = {
            "pass": bool(second and second.get("extension_id") in after_settings),
        }
    finally:
        report["logcat_tail"] = logcat_tail(args.serial)
        stop = shell(args.serial, "am", "force-stop", PACKAGE, check=False)
        cleanup_ok = stop.returncode == 0
        if not args.skip_lock:
            lock = shell(args.serial, "input", "keyevent", "KEYCODE_SLEEP", check=False)
            locked = lock.returncode == 0
    report["device_cleanup"] = {"force_stop_exit_code": 0 if cleanup_ok else 1,
                                "screen_locked": locked}

    args.json.parent.mkdir(parents=True, exist_ok=True)
    args.json.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n",
                         encoding="utf-8")
    total = len(checks)
    passed = sum(1 for row in checks.values() if row.get("pass"))
    print(f"G3 真机检查 {passed}/{total} 通过，证据写入 {args.json}")
    for name, row in checks.items():
        if not row.get("pass"):
            print(f"  未通过: {name}")
    return int(passed != total)


if __name__ == "__main__":
    raise SystemExit(main())
