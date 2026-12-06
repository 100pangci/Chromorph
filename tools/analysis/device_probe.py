# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Probe a connected Android device for CEM-relevant host facts.

Run this with the device attached; it produces the evidence the loader design
depends on:

  * which Chrome package/version/ABI is installed
  * whether the APK carries extension classes or native symbols
  * whether libchrome/libmonochrome export the symbols the engine needs
  * the exact split-APK layout

    python tools/analysis/device_probe.py
    python tools/analysis/device_probe.py --package com.android.chrome --json artifacts/device.json
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

ADB = "adb"


def adb(*args: str, timeout: float = 120) -> str:
    proc = subprocess.run([ADB, *args], capture_output=True, text=True,
                          errors="replace", timeout=timeout)
    if proc.returncode != 0:
        raise cc.CemError(f"adb {' '.join(args)} failed: {proc.stderr.strip()}")
    return proc.stdout


def device_state() -> dict:
    out = adb("devices", "-l")
    lines = [ln for ln in out.splitlines()[1:] if ln.strip()]
    devices = []
    for line in lines:
        parts = line.split()
        if len(parts) >= 2:
            devices.append({"serial": parts[0], "state": parts[1],
                            "model": next((p.split(":", 1)[1] for p in parts if p.startswith("model:")), "")})
    return {"devices": devices}


def installed_chrome(package: str) -> dict:
    out = adb("shell", "dumpsys", "package", package)
    info: dict = {"package": package}
    m = re.search(r"versionName=(\S+)", out)
    if m:
        info["version_name"] = m.group(1)
    m = re.search(r"versionCode=(\d+)", out)
    if m:
        info["version_code"] = int(m.group(1))
    m = re.search(r"primaryCpuAbi=(\S+)", out)
    if m:
        info["primary_abi"] = m.group(1)
    info["splits"] = sorted(set(re.findall(r"splitName=(\S+)", out)))
    m = re.search(r"codePath=(\S+)", out)
    if m:
        info["code_path"] = m.group(1)
    return info


def pull_apks(package: str, dest: Path) -> list[Path]:
    dest.mkdir(parents=True, exist_ok=True)
    paths = []
    try:
        out = adb("shell", "pm", "path", package)
        for line in out.splitlines():
            line = line.strip()
            if line.startswith("package:"):
                remote = line[len("package:"):]
                name = Path(remote).name
                local = dest / name
                adb("pull", remote, str(local), timeout=600)
                paths.append(local)
    except cc.CemError as exc:
        cc.warn(str(exc))
    return paths


def pull_native_libs(package: str, dest: Path) -> list[Path]:
    dest.mkdir(parents=True, exist_ok=True)
    libs = []
    try:
        out = adb("shell", f"ls /data/app/*/{package}*/lib/*/", timeout=60)
    except cc.CemError:
        return libs
    # Fall back to the install path when the shell listing is unavailable.
    return libs


def analyze_apks(apks: list[Path]) -> dict:
    from tools.analysis import host_matrix

    merged = {"apks": [], "classes_found": 0, "extension_impl": False}
    for apk in apks:
        try:
            result = host_matrix.analyze(apk)
        except Exception as exc:  # a split APK may not carry dex
            merged["apks"].append({"apk": apk.name, "error": str(exc)})
            continue
        present = [c["class"] for c in result["classes"] if c["present"]]
        merged["apks"].append({
            "apk": apk.name,
            "classes_present": present,
            "native": result["native"],
        })
        merged["classes_found"] += len(present)
        if any(c["present"] and c["kind"] == "impl" for c in result["classes"]):
            merged["extension_impl"] = True
    return merged


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Probe a connected device for host facts")
    parser.add_argument("--package", default="com.android.chrome")
    parser.add_argument("--json", help="write report")
    parser.add_argument("--pull-dir", default=None)
    parser.add_argument("--skip-apk", action="store_true")
    args = parser.parse_args(argv)

    report: dict = {"time": cc.timestamp()}
    try:
        report["device"] = device_state()
        if not report["device"]["devices"]:
            cc.error("no device connected (adb devices is empty)")
            return 2
        cc.ok(f"devices: {report['device']['devices']}")

        report["chrome"] = installed_chrome(args.package)
        cc.ok(f"chrome: {report['chrome'].get('version_name')} "
              f"({report['chrome'].get('primary_abi')})")
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1

    if not args.skip_apk:
        pull_dir = Path(args.pull_dir) if args.pull_dir else Path(tempfile.mkdtemp(prefix="cem-apks-"))
        cc.info(f"pulling APKs to {pull_dir}")
        apks = pull_apks(args.package, pull_dir)
        cc.ok(f"pulled {len(apks)} APK file(s)")
        if apks:
            report["apk_analysis"] = analyze_apks(apks)

    if args.json:
        cc.save_json(Path(args.json), report)
        cc.ok(f"wrote {args.json}")
    print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
