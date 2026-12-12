#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""在 Android 真机上验证 G4 扩展运行时：原生安装、存储、SW、DNR 与重启持久化。"""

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
APP_DATA = f"/data/user/0/{PACKAGE}"
PROFILE = f"{APP_DATA}/app_chromorph_extension_runtime/extension_profile"
G3_DIR = f"{APP_DATA}/app_unpacked_extensions/g3_smoke"
G4_DIR = f"{APP_DATA}/app_unpacked_extensions/g4_smoke"
G4_NAME = "Chromorph G4 Runtime Probe"
G4_VERSION = "1.0.0"
UNPACKED_LOCATION = 4
DNR_MANIFEST_ID = "g4_static_rules"
DNR_RULE_COUNT = 2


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


def parse_status(dump: str) -> dict | None:
    candidates = [line.strip() for line in dump.splitlines() if line.strip().startswith("{")]
    ready = [line for line in candidates if '"ready"' in line]
    if not ready:
        return None
    try:
        value = json.loads(ready[-1])
    except json.JSONDecodeError:
        return None
    return value if isinstance(value, dict) else None


def dumpsys_service(serial: str | None) -> str:
    return shell(serial, "dumpsys", "activity", "service", COMPONENT, check=False).stdout


def wait_ready(serial: str | None, timeout: float = 180.0) -> dict | None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        status = parse_status(dumpsys_service(serial))
        if status and status.get("ready"):
            return status
        if status and status.get("error"):
            return status
        time.sleep(2)
    return None


def g4_probe_complete(status: dict | None) -> bool:
    if not status:
        return False
    g4 = status.get("g4")
    if not isinstance(g4, dict):
        return False
    storage = g4.get("storage_local")
    return (
        int(g4.get("worker_count") or 0) >= 1
        and bool(g4.get("dnr_rulesets"))
        and isinstance(storage, dict)
        and "g4_sw_starts" in storage
        and bool(storage.get("g4_install_nonce"))
    )


def wait_g4_complete(serial: str | None, timeout: float = 120.0) -> dict | None:
    deadline = time.monotonic() + timeout
    observed = None
    while time.monotonic() < deadline:
        status = parse_status(dumpsys_service(serial))
        if status and status.get("ready"):
            observed = status
            if g4_probe_complete(status):
                return status
        elif status and status.get("error"):
            return status
        time.sleep(2)
    return observed


def pid_of(serial: str | None) -> int | None:
    output = shell(serial, "pidof", "-s", PACKAGE, check=False).stdout.strip()
    return int(output) if output.isdigit() else None


def extension_settings(prefs_json: object) -> dict:
    if not isinstance(prefs_json, dict):
        return {}
    extensions = prefs_json.get("extensions")
    if isinstance(extensions, dict) and isinstance(extensions.get("settings"), dict):
        return extensions["settings"]
    flat = prefs_json.get("extensions.settings")
    return flat if isinstance(flat, dict) else {}


def logcat_tail(serial: str | None, lines: int = 800) -> str:
    return shell(serial, "logcat", "-d", "-v", "brief", "-t", str(lines),
                 check=False).stdout


def read_prefs(serial: str | None) -> tuple[object | None, str]:
    result = shell(serial, "run-as", PACKAGE, "cat", f"{PROFILE}/Preferences",
                   check=False)
    try:
        return json.loads(result.stdout), result.stdout
    except json.JSONDecodeError:
        return None, result.stdout


def start_service(serial: str | None, g4: bool) -> subprocess.CompletedProcess:
    args = ["am", "start-foreground-service", "-n", COMPONENT]
    if g4:
        args += ["--ez", "chromorph_g4", "true"]
    return shell(serial, *args, check=False)


def apk_checks(apk: Path, report: dict) -> None:
    checks = report["checks"]
    with zipfile.ZipFile(apk) as archive:
        names = set(archive.namelist())
    checks["apk_native_library"] = {
        "pass": "lib/arm64-v8a/libchromorph_extension_runtime_apk.so" in names,
        "entries": sorted(name for name in names if name.startswith("lib/")),
    }
    checks["apk_assets"] = {
        "pass": "assets/chromorph_extension_runtime.pak" in names
        and "assets/icudtl.dat" in names,
        "entries": sorted(name for name in names if name.startswith("assets/")),
    }
    aapt2 = (ROOT / "upstream/chromium/src/third_party/android_sdk/public/build-tools/"
             "37.0.0/aapt2")
    if not aapt2.is_file():
        checks["apk_manifest"] = {"pass": False, "error": f"缺少 aapt2: {aapt2}"}
        return
    result = subprocess.run([str(aapt2), "dump", "xmltree",
                             "--file", "AndroidManifest.xml", str(apk)],
                            capture_output=True, text=True, timeout=120)
    tree = result.stdout
    checks["apk_manifest"] = {
        "pass": result.returncode == 0
        and "NativeOnlySandboxedProcessService0" in tree
        and "NativeChildProcessService_onCreate" in tree
        # aapt2 prints attribute names fully qualified with the android
        # namespace URI, so match on the attribute name only.
        and "zygotePreloadName(" in tree
        and "zygotePreloadNativeLib(" in tree
        and "PROPERTY_NATIVE_SERVICE_LIBRARY_NAME" in tree,
        "native_services": tree.count("NativeOnlySandboxedProcessService"),
        "zygote_preload": "zygotePreloadName(" in tree,
    }


def dnr_summary(g4: dict) -> dict | None:
    rulesets = g4.get("dnr_rulesets")
    if not isinstance(rulesets, list):
        return None
    for entry in rulesets:
        if isinstance(entry, dict) and entry.get("manifest_id") == DNR_MANIFEST_ID:
            return entry
    return None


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

    g3_id = expected_extension_id(G3_DIR)
    g4_id = expected_extension_id(G4_DIR)
    report: dict = {
        "scope": "g4_native_extension_runtime_sw_storage_dnr",
        "apk": str(args.apk),
        "apk_sha256": sha256(args.apk),
        "android_sdk": shell(args.serial, "getprop", "ro.build.version.sdk").stdout.strip(),
        "android_abi": shell(args.serial, "getprop", "ro.product.cpu.abi").stdout.strip(),
        "device_model": shell(args.serial, "getprop", "ro.product.model").stdout.strip(),
        "expected_extension_ids": {"g3": g3_id, "g4": g4_id},
        "checks": {},
        "status": {},
        "notes": {},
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
        start = start_service(args.serial, g4=True)
        checks["service_start"] = {
            "pass": start.returncode == 0,
            "output": (start.stdout + start.stderr).strip()[-1000:],
        }

        first = wait_ready(args.serial)
        report["status"]["first_start"] = first
        checks["runtime_ready"] = {"pass": bool(first and first.get("ready")),
                                   "observed": first}

        g3_ok = bool(
            first
            and first.get("extension_id") == g3_id
            and first.get("extension_name") == "Chromorph G3 Smoke"
        )
        checks["g3_extension_loaded"] = {"pass": g3_ok,
                                         "observed_id": first.get("extension_id") if first else None,
                                         "expected_id": g3_id}

        g4_ok = bool(
            first
            and first.get("g4_extension_id") == g4_id
            and first.get("g4_extension_name") == G4_NAME
        )
        checks["g4_extension_loaded"] = {
            "pass": g4_ok,
            "expected_id": g4_id,
            "observed": first,
        }

        complete = wait_g4_complete(args.serial)
        report["status"]["first_g4"] = complete
        g4 = complete.get("g4") if complete and isinstance(complete.get("g4"), dict) else {}

        if g4:
            checks["g4_extension_fields"] = {
                "pass": g4.get("extension_id") == g4_id
                and g4.get("extension_name") == G4_NAME
                and g4.get("extension_version") == G4_VERSION,
                "observed": g4,
            }
            workers = g4.get("workers") if isinstance(g4.get("workers"), list) else []
            first_worker = workers[0] if workers and isinstance(workers[0], dict) else {}
            checks["g4_service_worker"] = {
                "pass": int(g4.get("worker_count") or 0) >= 1
                and first_worker.get("render_process_id", 0) > 0,
                "worker_count": g4.get("worker_count"),
                "workers": workers,
            }
            storage = g4.get("storage_local")
            starts = None
            nonce = None
            if isinstance(storage, dict):
                starts = storage.get("g4_sw_starts")
                nonce = storage.get("g4_install_nonce")
            checks["g4_storage"] = {
                "pass": isinstance(starts, int) and starts >= 1
                and isinstance(nonce, str) and bool(nonce),
                "storage_local": storage,
            }
            ruleset = dnr_summary(g4)
            checks["g4_dnr_static_rules"] = {
                "pass": bool(ruleset)
                and ruleset.get("rule_count") == DNR_RULE_COUNT
                and ruleset.get("regex_rule_count") == 0
                and int(ruleset.get("ruleset_id", 0)) >= 1,
                "manifest_id": DNR_MANIFEST_ID,
                "observed": ruleset,
                "all_rulesets": g4.get("dnr_rulesets"),
            }
        else:
            checks["g4_extension_fields"] = {"pass": False, "observed": complete}
            checks["g4_service_worker"] = {"pass": False}
            checks["g4_storage"] = {"pass": False}
            checks["g4_dnr_static_rules"] = {"pass": False}

        process_pid = pid_of(args.serial)
        checks["process_alive"] = {
            "pass": bool(first and process_pid == first.get("pid")),
            "pidof": process_pid,
            "status_pid": first.get("pid") if first else None,
        }

        listing = shell(args.serial, "run-as", PACKAGE, "ls", "-lR", PROFILE,
                        check=False)
        prefs_json, prefs_raw = read_prefs(args.serial)
        settings = extension_settings(prefs_json)
        checks["profile_persisted"] = {
            "pass": listing.returncode == 0 and "Preferences" in listing.stdout,
            "listing": listing.stdout[-2000:],
        }
        checks["prefs_recorded_both"] = {
            "pass": g3_id in settings and g4_id in settings,
            "settings_keys": sorted(settings),
            "g3_present": g3_id in settings,
            "g4_present": g4_id in settings,
        }

        logcat = logcat_tail(args.serial)
        report["notes"]["logcat"] = {
            "g4_console_marker": "CHROMORPH_G4" in logcat,
            "g4_static_rules_marker": "g4_static_rules" in logcat,
            "sandboxed_process_marker": "sandboxed_process" in logcat,
            "native_service_marker": "NativeChildProcessService" in logcat,
        }

        force_stop = shell(args.serial, "am", "force-stop", PACKAGE, check=False)
        deadline = time.monotonic() + 30
        while pid_of(args.serial) is not None and time.monotonic() < deadline:
            time.sleep(1)
        checks["force_stop"] = {
            "pass": force_stop.returncode == 0 and pid_of(args.serial) is None,
        }

        restart = start_service(args.serial, g4=True)
        second = wait_g4_complete(args.serial)
        report["status"]["second_start"] = second
        checks["restart_ready"] = {
            "pass": restart.returncode == 0 and bool(second and second.get("ready")),
            "observed": second,
        }
        second_g4 = second.get("g4") if second and isinstance(second.get("g4"), dict) else {}
        first_g4 = g4 if isinstance(g4, dict) else {}
        first_storage = first_g4.get("storage_local") if isinstance(first_g4.get("storage_local"), dict) else {}
        second_storage = second_g4.get("storage_local") if isinstance(second_g4.get("storage_local"), dict) else {}
        first_starts = first_storage.get("g4_sw_starts")
        second_starts = second_storage.get("g4_sw_starts")
        checks["restart_g4_worker"] = {
            "pass": int(second_g4.get("worker_count") or 0) >= 1,
            "worker_count": second_g4.get("worker_count"),
            "workers": second_g4.get("workers"),
        }
        checks["restart_storage_persisted"] = {
            "pass": isinstance(first_starts, int)
            and isinstance(second_starts, int)
            and second_starts >= first_starts
            and second_storage.get("g4_install_nonce") == first_storage.get("g4_install_nonce"),
            "first_starts": first_starts,
            "second_starts": second_starts,
            "nonce_stable": second_storage.get("g4_install_nonce")
            == first_storage.get("g4_install_nonce"),
            "second_storage": second_storage,
        }
        second_rule = dnr_summary(second_g4)
        checks["restart_dnr_rules"] = {
            "pass": bool(second_rule)
            and second_rule.get("rule_count") == DNR_RULE_COUNT,
            "observed": second_rule,
        }
        checks["restart_same_extension_ids"] = {
            "pass": bool(first and second)
            and first.get("extension_id") == second.get("extension_id")
            and first.get("g4_extension_id") == second.get("g4_extension_id"),
            "first": {"g3": first.get("extension_id") if first else None,
                      "g4": first.get("g4_extension_id") if first else None},
            "second": {"g3": second.get("extension_id") if second else None,
                       "g4": second.get("g4_extension_id") if second else None},
        }

        prefs_after, prefs_after_raw = read_prefs(args.serial)
        after_settings = extension_settings(prefs_after)
        checks["prefs_survive_restart"] = {
            "pass": g3_id in after_settings and g4_id in after_settings,
            "settings_keys": sorted(after_settings),
        }
    finally:
        report["logcat_tail"] = logcat_tail(args.serial)
        stop = shell(args.serial, "am", "force-stop", PACKAGE, check=False)
        cleanup_ok = stop.returncode == 0
        if not args.skip_lock:
            lock = shell(args.serial, "input", "keyevent", "KEYCODE_SLEEP",
                         check=False)
            locked = lock.returncode == 0
    report["device_cleanup"] = {
        "force_stop_exit_code": 0 if cleanup_ok else 1,
        "screen_locked": locked,
    }

    args.json.parent.mkdir(parents=True, exist_ok=True)
    args.json.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n",
                         encoding="utf-8")
    total = sum(1 for name in checks if name not in ("apk_native_library", "apk_assets",
                                                     "apk_manifest"))
    passed = sum(1 for name, row in checks.items()
                 if name not in ("apk_native_library", "apk_assets", "apk_manifest")
                 and row.get("pass"))
    static_passed = sum(1 for name in ("apk_native_library", "apk_assets", "apk_manifest")
                        if checks.get(name, {}).get("pass"))
    print(f"G4 真机检查 {passed}/{total} 通过，静态 {static_passed}/3，"
          f"证据写入 {args.json}")
    for name, row in checks.items():
        if not row.get("pass"):
            print(f"  未通过: {name}")
    return int(passed != total)


if __name__ == "__main__":
    raise SystemExit(main())
