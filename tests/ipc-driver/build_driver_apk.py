#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Build the M3 IPC acceptance driver APK.

The driver is a self-contained test client for the engine's management
methods. The extension fixture is compiled into the APK as base64
(generated FixtureData.java), both activities are unexported, and no input
comes from outside the app process. It reuses the loader's framed-protocol
classes so the wire path is the real one, not a reimplementation.

    python tests/ipc-driver/build_driver_apk.py

Outputs builds/tests/ipc-driver/ipc-driver-debug.apk, signed with the project
debug key. The productive engine host does not admit this package; only a
build with cem_enginehost_acceptance=true does.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
sys.path.insert(0, str(REPO_ROOT))

from tools.build import build_module as bm  # noqa: E402
from tools.build import jrun  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

OUT_ROOT = cc.BUILDS_DIR / "tests" / "ipc-driver"
FIXTURE_DIR = REPO_ROOT / "tests" / "fixtures" / "extensions" / "engine-management"
RUNTIME_INFO = (REPO_ROOT / "engine" / "extension_apk" / "java" / "src"
                / "org" / "chromorph" / "extension_runtime"
                / "ExtensionRuntimeInfo.java")
CAPABILITIES_FIXTURE_DIR = (
    REPO_ROOT / "tests" / "fixtures" / "extensions" / "engine-capabilities")
ACTION_FIXTURE_DIR = (
    REPO_ROOT / "tests" / "fixtures" / "extensions" / "action-badge")
POPUP_FIXTURE_DIR = (
    REPO_ROOT / "tests" / "fixtures" / "extensions" / "action-popup")
CRX_GENERATOR = REPO_ROOT / "tests" / "fixtures" / "crx" / "build_crx3.py"
CRX_SOURCE = REPO_ROOT / "tests" / "fixtures" / "crx" / "src"
LOADER_JAVA = (REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java")
IPC_SOURCES = [
    LOADER_JAVA / "org" / "cem" / "loader" / "ipc" / name
    for name in ("IpcException.java", "IpcFrameReader.java", "IpcPeer.java",
                 "IpcScheduler.java", "IpcTransport.java", "Json.java",
                 "Wire.java")
] + [
    LOADER_JAVA / "org" / "cem" / "loader" / "ipc" / "binder"
    / "BinderIpcTransport.java",
    # BinderIpcTransport shares the transaction status codes with the server
    # binder; compiling the server class too keeps the driver on the same wire
    # constants instead of duplicating them.
    LOADER_JAVA / "org" / "cem" / "loader" / "ipc" / "binder"
    / "EngineBinder.java",
    LOADER_JAVA / "org" / "cem" / "loader" / "capability"
    / "HostIdentity.java",
]
DRIVER_SOURCES = [
    HERE / "DriverCore.java",
    HERE / "InstallActivity.java",
    HERE / "ManageActivity.java",
    HERE / "StorageActivity.java",
    HERE / "CapabilitiesActivity.java",
    HERE / "DisableActivity.java",
    HERE / "RestoreCheckActivity.java",
    HERE / "CrxInstallActivity.java",
    HERE / "CrxRestoreActivity.java",
    HERE / "PackageProbeActivity.java",
    HERE / "ActionBadgeActivity.java",
    HERE / "ActionBadgeCleanupActivity.java",
    HERE / "ActionPopupActivity.java",
    HERE / "ActionPopupCleanupActivity.java",
]
MIN_API = 31
TARGET_SDK = 36


def fixture_zip_base64(directory: Path) -> str:
    """Zips every file of one fixture directory, keeping relative paths."""
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        for path in sorted(p for p in directory.rglob("*") if p.is_file()):
            archive.writestr(str(path.relative_to(directory)),
                             path.read_bytes())
    data = buffer.getvalue()
    if len(data) > 64 * 1024:
        raise cc.CemError(f"fixture archive is too large: {len(data)} bytes")
    return base64.b64encode(data).decode("ascii")


def java_string_constant(encoded: str) -> str:
    chunks = [encoded[i:i + 900] for i in range(0, len(encoded), 900)]
    return "\n            + ".join(f'"{chunk}"' for chunk in chunks)


def read_runtime_const(name: str) -> str:
    """Reads one String constant from ExtensionRuntimeInfo.java.

    The acceptance driver and the runtime APK must name the same package,
    action and build id; deriving the defaults from the single source of
    truth keeps a rebuild from silently pinning a stale value.
    """
    import re
    text = RUNTIME_INFO.read_text(encoding="utf-8")
    match = re.search(r'String\s+' + name + r'\s*=\s*"([^"]+)"', text)
    if not match:
        raise cc.CemError(f"ExtensionRuntimeInfo has no {name} constant")
    return match.group(1)


def write_config_java(out: Path, engine_package: str, engine_action: str,
                      engine_build_id: str) -> Path:
    target = out / "gen" / "dev" / "cem" / "ipcdriver" / "DriverConfig.java"
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(
        "// Generated by tests/ipc-driver/build_driver_apk.py. Do not edit.\n"
        "package dev.cem.ipcdriver;\n\n"
        "final class DriverConfig {\n"
        f'    static final String ENGINE_PACKAGE = "{engine_package}";\n'
        f'    static final String ENGINE_ACTION = "{engine_action}";\n'
        f'    static final String ENGINE_BUILD_ID = "{engine_build_id}";\n\n'
        "    private DriverConfig() {}\n"
        "}\n", encoding="utf-8")
    return target


def write_fixture_java(out: Path) -> Path:
    management = java_string_constant(fixture_zip_base64(FIXTURE_DIR))
    capabilities = java_string_constant(
        fixture_zip_base64(CAPABILITIES_FIXTURE_DIR))
    action = java_string_constant(fixture_zip_base64(ACTION_FIXTURE_DIR))
    popup = java_string_constant(fixture_zip_base64(POPUP_FIXTURE_DIR))
    target = out / "gen" / "dev" / "cem" / "ipcdriver" / "FixtureData.java"
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(
        "// Generated by tests/ipc-driver/build_driver_apk.py. Do not edit.\n"
        "package dev.cem.ipcdriver;\n\n"
        "final class FixtureData {\n"
        "    static final String ZIP_B64 =\n"
        f"            {management};\n\n"
        "    static final String CAPABILITIES_ZIP_B64 =\n"
        f"            {capabilities};\n\n"
        "    static final String ACTION_ZIP_B64 =\n"
        f"            {action};\n\n"
        "    static final String POPUP_ZIP_B64 =\n"
        f"            {popup};\n\n"
        "    private FixtureData() {}\n"
        "}\n", encoding="utf-8")
    return target


def write_crx_fixture_java(out: Path) -> Path:
    """Generates the signed CRX3 fixture and compiles it into the APK.

    The key is created for this build only; only the public CRX bytes and the
    id they derive are embedded. The generator's metadata stays next to the
    APK so the acceptance script can compare the runtime's answer with the
    exact archive that was tested.
    """
    fixture_dir = out / "crx-fixture"
    result = subprocess.run(
        [sys.executable, str(CRX_GENERATOR), "--source", str(CRX_SOURCE),
         "--out", str(fixture_dir)],
        capture_output=True, text=True)
    if result.returncode:
        raise cc.CemError(
            "CRX fixture generation failed:\n" + result.stdout + result.stderr)
    metadata = cc.load_json(fixture_dir / "cem-crx-fixture.json")
    crx_b64 = base64.b64encode(
        (fixture_dir / metadata["crx"]["file"]).read_bytes()).decode("ascii")
    tampered_b64 = base64.b64encode(
        (fixture_dir / metadata["tampered"]["file"]).read_bytes()).decode(
            "ascii")
    extension = metadata["extension"]
    target = out / "gen" / "dev" / "cem" / "ipcdriver" / "CrxFixtureData.java"
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(
        "// Generated by tests/ipc-driver/build_driver_apk.py. Do not edit.\n"
        "package dev.cem.ipcdriver;\n\n"
        "final class CrxFixtureData {\n"
        f"    static final String EXTENSION_ID = \"{extension['id']}\";\n"
        f"    static final String EXTENSION_NAME = \"{extension['name']}\";\n"
        f"    static final String EXTENSION_VERSION ="
        f" \"{extension['version']}\";\n\n"
        "    static final String CRX_B64 =\n"
        f"            {java_string_constant(crx_b64)};\n\n"
        "    static final String TAMPERED_B64 =\n"
        f"            {java_string_constant(tampered_b64)};\n\n"
        "    private CrxFixtureData() {}\n"
        "}\n", encoding="utf-8")
    return target


def package_assets(path: Path, expected_id: str) -> tuple[bytes, str]:
    """Keep the vendor's signed file byte-for-byte, including the CRX header."""
    if not re.fullmatch("[a-p]{32}", expected_id):
        raise cc.CemError("--expected-id must be the published extension id")
    if not path.is_file() or not 12 < path.stat().st_size <= 32 * 1024 * 1024:
        raise cc.CemError("missing or oversized CRX3 package")
    data = path.read_bytes()
    if not data.startswith(b"Cr24\x03\x00\x00\x00"):
        raise cc.CemError("expected a signed CRX3 file")
    # Only extract metadata for assertions. Chromium verifies the signature,
    # unpacks the archive and parses the actual manifest at install time.
    try:
        with zipfile.ZipFile(io.BytesIO(data)) as zf:
            if zf.getinfo("manifest.json").file_size > 1024 * 1024:
                raise cc.CemError("oversized manifest")
            manifest = json.loads(zf.read("manifest.json").decode("utf-8-sig"))
            version = manifest["version"]
    except (KeyError, ValueError, TypeError, zipfile.BadZipFile) as error:
        raise cc.CemError("cannot read CRX version") from error
    worker = bool((manifest.get("background") or {}).get("service_worker"))
    return data, json.dumps({"id": expected_id, "version": version, "size": len(data),
                             "declares_worker": worker,
                             "sha256": hashlib.sha256(data).hexdigest()})


def build(debug: bool, engine_package: str, engine_action: str,
          engine_build_id: str, crx: Path | None = None, expected_id: str = "",
          isolation_pair: bool = False, companion_crx: Path | None = None,
          companion_id: str = "") -> Path:
    del debug  # Only a debug-signed test build exists.
    out = OUT_ROOT
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True, exist_ok=True)
    tc = bm.Toolchain()

    resources = out / "resources.apk"
    result = jrun.run_java([
        str(tc.aapt2), "link", "-o", str(resources),
        "-I", str(tc.platform_jar),
        "--manifest", str(HERE / "AndroidManifest.xml"),
        "--min-sdk-version", str(MIN_API),
        "--target-sdk-version", str(TARGET_SDK),
        "--version-code", "1", "--version-name", "1",
    ])
    if not result.ok:
        raise cc.CemError(f"aapt2 link failed:\n{result.tail()}")

    fixture_java = write_fixture_java(out)
    crx_java = write_crx_fixture_java(out)
    config_java = write_config_java(out, engine_package, engine_action,
                                    engine_build_id)
    classes = out / "classes"
    classes.mkdir()
    result = jrun.run_java([
        str(tc.javac), "-source", "17", "-target", "17", "-encoding", "UTF-8",
        "-Xlint:-options", "-proc:none", "-classpath", str(tc.platform_jar),
        "-d", str(classes),
        *[str(p) for p in IPC_SOURCES + DRIVER_SOURCES
          + [fixture_java, crx_java, config_java]],
    ])
    if not result.ok:
        raise cc.CemError(f"javac failed:\n{result.tail()}")

    # Keep d8.bat below the Windows command-line length limit.
    archive = out / "driver.jar"
    with zipfile.ZipFile(archive, "w") as jar:
        for item in sorted(classes.rglob("*.class")):
            jar.write(item, item.relative_to(classes).as_posix())
    dex = out / "dex"
    dex.mkdir()
    result = jrun.run_java([
        str(tc.d8), "--release", "--min-api", str(MIN_API),
        "--lib", str(tc.platform_jar), "--output", str(dex),
        str(archive),
    ])
    if not result.ok:
        raise cc.CemError(f"d8 failed:\n{result.tail()}")

    unsigned = out / "unsigned.apk"
    shutil.copy2(resources, unsigned)
    with zipfile.ZipFile(unsigned, "a") as zf:
        for entry in sorted(dex.glob("classes*.dex")):
            zf.write(entry, entry.name)
        if crx is not None:
            data, metadata = package_assets(crx, expected_id)
            companions = []
            if isolation_pair:
                # The same sources signed twice give two distinct real origins.
                source = REPO_ROOT / "tests/fixtures/extensions/isolated-messaging"
                for i in range(2):
                    directory = out / f"probe-{i}"
                    subprocess.run([sys.executable, str(CRX_GENERATOR), "--source", str(source),
                                    "--out", str(directory)], check=True, capture_output=True)
                    info = cc.load_json(directory / "cem-crx-fixture.json")
                    body, companion = package_assets(directory / info["crx"]["file"],
                                                     info["extension"]["id"])
                    companions.append(json.loads(companion))
                    zf.writestr(f"assets/companion{i}.crx", body)
            elif companion_crx:
                body, companion = package_assets(companion_crx, companion_id)
                companions.append(json.loads(companion))
                zf.writestr("assets/companion0.crx", body)
            if companions:
                if len({expected_id, *(item['id'] for item in companions)}) != 1 + len(companions):
                    raise cc.CemError("CRX origins must be distinct")
                metadata = json.dumps(dict(json.loads(metadata), companions=companions))
            zf.writestr("assets/probe.crx", data)
            zf.writestr("assets/probe.json", metadata)

    aligned = bm.step_align(tc, out, unsigned)
    final = OUT_ROOT / "ipc-driver-debug.apk"
    bm.step_sign(tc, aligned, final)
    return final



def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Build the M3 IPC driver APK")
    parser.add_argument("--debug", action="store_true")
    parser.add_argument("--crx", type=Path, help="embed an unmodified CRX3 for the package probe")
    parser.add_argument("--expected-id", default="", help="published ID of the optional CRX3")
    extra = parser.add_mutually_exclusive_group()
    extra.add_argument("--isolation-pair", action="store_true",
                       help="also package two independent signed messaging fixtures")
    extra.add_argument("--companion-crx", type=Path, help="another unmodified CRX3")
    parser.add_argument("--companion-id", default="", help="published ID of the second package")
    parser.add_argument("--engine-package",
                        default=read_runtime_const("PACKAGE"))
    parser.add_argument("--engine-action",
                        default=read_runtime_const("ACTION"))
    parser.add_argument("--engine-build-id",
                        default=read_runtime_const("ENGINE_BUILD_ID"))
    args = parser.parse_args(argv)
    if (args.isolation_pair or args.companion_crx) and not args.crx:
        parser.error("companions require an original --crx")
    if bool(args.companion_crx) != bool(args.companion_id):
        parser.error("--companion-crx and --companion-id must be specified together")
    if bool(args.crx) != bool(args.expected_id):
        parser.error("--crx and --expected-id must be specified together")
    try:
        final = build(True, args.engine_package, args.engine_action,
                      args.engine_build_id, args.crx, args.expected_id, args.isolation_pair,
                      args.companion_crx, args.companion_id)
        cc.ok(f"APK ready: {cc.rel(final)} ({cc.human_size(final.stat().st_size)})")
        return 0
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    finally:
        jrun.sweep_orphans(quiet=True)


if __name__ == "__main__":
    raise SystemExit(main())
