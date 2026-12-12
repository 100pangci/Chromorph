#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""在 Android 真机上执行独立运行时的 manifest 冒烟验证。"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import re
import shlex
import subprocess
import tempfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
BINARIES = ("chromorph_extension_runtime_smoke", "libchromorph_extension_runtime.so",
            "chromorph_extension_api.pak", "icudtl.dat")


def adb(serial: str | None, *args: str, check: bool = True) -> subprocess.CompletedProcess:
    command = ["adb", "-s", serial] if serial else ["adb"]
    return subprocess.run([*command, *args], check=check, capture_output=True,
                          text=True, timeout=60)


def shell(serial: str | None, *args: str, check: bool = True) -> subprocess.CompletedProcess:
    return adb(serial, "shell", shlex.join(args), check=check)


def fixture_id(fixture: Path) -> str:
    manifest = json.loads((fixture / "manifest.json").read_bytes())
    digest = hashlib.sha256(base64.b64decode(manifest["key"], validate=True)).hexdigest()
    return digest[:32].translate(str.maketrans("0123456789abcdef", "abcdefghijklmnop"))


def sha256(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=ROOT / "builds/engine/extension-runtime-arm64")
    parser.add_argument("--serial")
    parser.add_argument("--json", type=Path, required=True)
    args = parser.parse_args(argv)
    for name in BINARIES:
        if not (args.out / name).is_file():
            parser.error(f"缺少构建制品 {name}")

    report = {
        "scope": "manifest_core_shell_process",
        "artifacts": {name: sha256(args.out / name) for name in BINARIES},
        "android_sdk": shell(args.serial, "getprop", "ro.build.version.sdk").stdout.strip(),
        "android_abi": shell(args.serial, "getprop", "ro.product.cpu.abi").stdout.strip(),
        "checks": {},
    }
    remote = shell(args.serial, "mktemp", "-d", "/data/local/tmp/chromorph-runtime.XXXXXXXX").stdout.strip()
    if not re.fullmatch(r"/data/local/tmp/chromorph-runtime\.[A-Za-z0-9]{8}", remote):
        raise ValueError("ADB 返回了意外的临时路径")

    fixture = ROOT / "tests/fixtures/extensions/host-bridge"
    try:
        for name in BINARIES:
            adb(args.serial, "push", str(args.out / name), f"{remote}/{name}")
        shell(args.serial, "chmod", "700", f"{remote}/{BINARIES[0]}")
        shell(args.serial, "mkdir", *(f"{remote}/{name}" for name in
                                      ("valid", "invalid", "malformed", "future", "empty")))
        for path in fixture.iterdir():
            if path.is_file():
                adb(args.serial, "push", str(path), f"{remote}/valid/{path.name}")
        with tempfile.TemporaryDirectory() as temporary:
            input_file = Path(temporary) / "input"
            inputs = {
                "invalid/manifest.json": '{"manifest_version":3,"name":"invalid","version":"x"}',
                "malformed/manifest.json": "[]",
                "future/manifest.json": '{"manifest_version":3,"name":"future","version":"1",'
                                        '"minimum_chrome_version":"100000.0"}',
                "corrupt.pak": "invalid",
            }
            for path, content in inputs.items():
                input_file.write_text(content, encoding="utf-8")
                adb(args.serial, "push", str(input_file), f"{remote}/{path}")

        def run(fixture_dir: str, pack: str = BINARIES[2]) -> tuple[int, dict]:
            result = shell(args.serial, f"{remote}/{BINARIES[0]}", f"{remote}/{BINARIES[1]}",
                           f"{remote}/{BINARIES[3]}", f"{remote}/{pack}", fixture_dir, check=False)
            stream = result.stdout if result.returncode == 0 else result.stderr
            try:
                observed = json.loads(stream)
            except json.JSONDecodeError:
                observed = {"stdout": result.stdout, "stderr": result.stderr}
            return result.returncode, observed

        expected = {"status": 0, "extensionId": fixture_id(fixture), "manifestVersion": 3,
                    "requestsStorage": True, "explicitHostCount": 1}
        cases = (
            ("valid_mv3", f"{remote}/valid", BINARIES[2], 0, expected),
            ("invalid_version", f"{remote}/invalid", BINARIES[2], 3, {"status": 3}),
            ("non_object_manifest", f"{remote}/malformed", BINARIES[2], 3, {"status": 3}),
            ("unsupported_chrome_version", f"{remote}/future", BINARIES[2], 3, {"status": 3}),
            ("missing_manifest", f"{remote}/empty", BINARIES[2], 3, {"status": 3}),
            ("relative_directory", "valid", BINARIES[2], 1, {"status": 1}),
            ("missing_resource_pack", f"{remote}/valid", "missing.pak", 2, {"status": 2}),
            ("corrupt_resource_pack", f"{remote}/valid", "corrupt.pak", 2, {"status": 2}),
        )
        for name, directory, pack, status, expected_result in cases:
            code, observed = run(directory, pack)
            report["checks"][name] = {"pass": (code, observed) == (status, expected_result),
                                      "exit_code": code, "observed": observed}
    finally:
        cleanup = shell(args.serial, "rm", "-rf", remote, check=False)
        lock = shell(args.serial, "input", "keyevent", "KEYCODE_SLEEP", check=False)
        report["device_cleanup_exit_code"] = cleanup.returncode
        report["device_sleep_exit_code"] = lock.returncode

    args.json.parent.mkdir(parents=True, exist_ok=True)
    args.json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    count = sum(row["pass"] for row in report["checks"].values())
    print(f"真机检查 {count}/{len(cases)} 通过，证据写入 {args.json}")
    return int(count != len(cases) or cleanup.returncode != 0 or lock.returncode != 0)


if __name__ == "__main__":
    raise SystemExit(main())
