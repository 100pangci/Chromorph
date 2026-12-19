#!/usr/bin/env python3
# Copyright 2025 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""配置并构建 G3 最小扩展运行时 APK（Service-only，无浏览器 Activity）。"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.build import build_module as bm  # noqa: E402
from tools.build import jrun  # noqa: E402
from tools.build import signing  # noqa: E402
from tools.build import version as build_version  # noqa: E402
from tools.build.gn_args import write_args  # noqa: E402
from tools.build.patch_state import verify_applied, verify_chromium_pin  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

PRODUCTION_STACK = "chromorph-production"

TARGET_DIR = "engine/extension_apk"
APK_TARGET = "chromorph_extension_runtime_apk"
APK_NAME = "ChromorphExtensionRuntime.apk"
PRODUCTION_APK_REL = Path("apks") / "production" / APK_NAME
LIBRARY = "libchromorph_extension_runtime_apk.so"
LINK_MAP = f"lib.unstripped/{LIBRARY}.map.gz"
ARGS_TEMPLATE = cc.REPO_ROOT / "engine/configs/cem_extension_runtime.args.gn"
RUNTIME_INFO_REL = (Path(TARGET_DIR) / "java/src/org/chromorph/"
                    "extension_runtime/ExtensionRuntimeInfo.java")
RUNTIME_INFO = cc.REPO_ROOT / RUNTIME_INFO_REL
PIN_NAME = "host.properties"


def sync_tree(origin: Path, destination: Path) -> None:
    """Recursively copies changed files from origin into destination."""
    for path in origin.rglob("*"):
        if not path.is_file():
            continue
        relative = path.relative_to(origin)
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        if not target.is_file() or path.read_bytes() != target.read_bytes():
            shutil.copyfile(path, target)


def appended_engine_build_id(base: str, version_name: str) -> str:
    """Append the product version to a runtime build id (idempotent)."""
    suffix = f"-{version_name}"
    return base if base.endswith(suffix) else base + suffix


def versioned_runtime_info(text: str, version: build_version.BuildVersion) -> str:
    """Return staged ExtensionRuntimeInfo.java with version in build id."""
    pattern = re.compile(
        r'(String\s+ENGINE_BUILD_ID\s*=\s*")([^"]+)(")')

    def replace(match: re.Match[str]) -> str:
        return (match.group(1)
                + appended_engine_build_id(match.group(2), version.version_name)
                + match.group(3))

    updated, count = pattern.subn(replace, text)
    if count != 1:
        raise cc.CemError(
            "ExtensionRuntimeInfo.java must contain exactly one "
            "ENGINE_BUILD_ID constant")
    return updated


def versioned_build_gn(text: str, version: build_version.BuildVersion) -> str:
    """Inject version_code/version_name into the staged runtime BUILD.gn.

    The repository's BUILD.gn is left untouched; only the copy staged into
    the Chromium checkout is versioned before ``gn gen``.
    """
    anchor = 'android_apk("chromorph_extension_runtime_apk") {'
    if text.count(anchor) != 1:
        raise cc.CemError(
            "staged extension_apk/BUILD.gn must define exactly one "
            "chromorph_extension_runtime_apk target")
    pattern = re.compile(
        r'(android_apk\("chromorph_extension_runtime_apk"\)\s*\{\n)'
        r'(?:  version_code = [^\n]*\n)?'
        r'(?:  version_name = [^\n]*\n)?')
    insertion = (f'  version_code = "{version.version_code}"\n'
                 f'  version_name = "{version.version_name}"\n')
    updated, count = pattern.subn(
        lambda match: match.group(1) + insertion, text, count=1)
    if count != 1:
        raise cc.CemError("failed to inject version into staged BUILD.gn")
    return updated


def stage_apk_sources(source: Path,
                      version: build_version.BuildVersion | None = None) -> None:
    """把本 APK 及其共享 Java 依赖同步到 Chromium 源码树。"""
    ver = version or build_version.load_version()
    destination = source / TARGET_DIR
    sync_tree(cc.REPO_ROOT / TARGET_DIR, destination)
    build_gn = destination / "BUILD.gn"
    build_gn.write_text(
        versioned_build_gn(build_gn.read_text(encoding="utf-8"), ver),
        encoding="utf-8")
    runtime_info = source / RUNTIME_INFO_REL
    runtime_info.write_text(
        versioned_runtime_info(runtime_info.read_text(encoding="utf-8"), ver),
        encoding="utf-8")
    cc.info(f"staged extension APK version {ver.version_name} "
            f"({ver.version_code})")


def stage_shared_sources(source: Path, acceptance: bool = False) -> None:
    """Stages the Phase 7 transport and ACL sources the APK compiles.

    The APK must not depend on files left behind by an engine-host build, so
    every shared source is copied from this repository before gn gen.

    ``acceptance`` selects the test-only caller allowlist that admits
    ``dev.cem.ipcdriver`` next to official Chrome. The productive build
    (default) always ships the Chrome-only ACL.
    """
    sync_tree(cc.REPO_ROOT / "engine/host/src", source / "engine/host/src")
    loader_java = cc.REPO_ROOT / "loader/lsposed/src/main/java/org/cem/loader"
    sync_tree(loader_java / "ipc",
              source / "loader/lsposed/src/main/java/org/cem/loader/ipc")
    for name in ("CapabilityIds.java", "HostIdentity.java"):
        relative = Path("loader/lsposed/src/main/java/org/cem/loader/capability") / name
        target = source / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(cc.REPO_ROOT / relative, target)
    acl = Path("engine/chromium/assets/engine-host/acl.properties")
    acl_source = (Path("engine/chromium/assets/engine-host/"
                       "acl-acceptance.properties") if acceptance else acl)
    target = source / acl
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(cc.REPO_ROOT / acl_source, target)


def read_runtime_const(name: str) -> str:
    text = RUNTIME_INFO.read_text(encoding="utf-8")
    match = re.search(r'String\s+' + name + r'\s*=\s*"([^"]+)"', text)
    if not match:
        raise cc.CemError(f"ExtensionRuntimeInfo has no {name} constant")
    return match.group(1)


def read_runtime_int(name: str) -> int:
    text = RUNTIME_INFO.read_text(encoding="utf-8")
    match = re.search(r'int\s+' + name + r'\s*=\s*(\d+)', text)
    if not match:
        raise cc.CemError(f"ExtensionRuntimeInfo has no {name} integer constant")
    return int(match.group(1))


def runtime_build_id(version: build_version.BuildVersion | None = None) -> str:
    """The staged runtime's ENGINE_BUILD_ID: base id plus product version."""
    ver = version or build_version.load_version()
    return appended_engine_build_id(
        read_runtime_const("ENGINE_BUILD_ID"), ver.version_name)


def apk_signer_sha256(apk: Path, tc=None) -> str:
    """Reads the signer digest from the built APK, not from a keystore."""
    toolchain = tc or bm.Toolchain()
    return signing.apk_signer_sha256(toolchain, apk)


def write_host_pin(out: Path, apk: Path,
                   version: build_version.BuildVersion | None = None, *,
                   signer_sha256: str | None = None,
                   runtime_sha256: str | None = None) -> Path:
    """Writes the loader pin for this final APK's identity and signer."""
    ver = version or build_version.load_version()
    pin = out / PIN_NAME
    pin.parent.mkdir(parents=True, exist_ok=True)
    pin.write_text(
        "# Generated by tools/build/build_extension_apk.py. Do not edit.\n"
        f"package={read_runtime_const('PACKAGE')}\n"
        f"action={read_runtime_const('ACTION')}\n"
        f"signer_sha256={signer_sha256 or apk_signer_sha256(apk)}\n"
        f"engine_build_id={runtime_build_id(ver)}\n"
        f"protocol_version={read_runtime_int('PROTOCOL_VERSION')}\n"
        f"runtime_sha256={runtime_sha256 or cc.sha256_file(apk)}\n",
        encoding="utf-8",
    )
    return pin


def chromium_commit(source: Path) -> str:
    revision = cc.run(["git", "-C", str(source), "rev-parse", "HEAD"], quiet=True)
    return revision.stdout.strip()


EXPECTED_EXPORTED_COMPONENT = (
    "org.chromorph.extension_runtime.ExtensionRuntimeService")
PRODUCTION_ACL_PACKAGE = "com.android.chrome"


def exported_components(manifest_tree: str) -> list[dict]:
    """Return named manifest elements with android:exported=true.

    aapt2's xmltree output nests attributes under their element; keeping the
    element's indentation lets us attach name/exported to the right node
    instead of reporting an anonymous attribute line.
    """
    stack: list[tuple[int, dict]] = []
    found: list[dict] = []
    for line in manifest_tree.splitlines():
        stripped = line.strip()
        indent = len(line) - len(line.lstrip())
        match = re.match(r"E: (\w+) \(line=\d+\)$", stripped)
        if match:
            while stack and stack[-1][0] >= indent:
                stack.pop()
            entry = {"tag": match.group(1), "name": None, "exported": False}
            stack.append((indent, entry))
            found.append(entry)
            continue
        if not stack:
            continue
        name = re.search(r'android:name\(0x01010003\)="([^"]+)"', stripped)
        if name and stack[-1][1]["name"] is None:
            stack[-1][1]["name"] = name.group(1)
        if re.search(r"android:exported\(0x[0-9a-f]+\)=true", stripped):
            stack[-1][1]["exported"] = True
    return [entry for entry in found if entry["exported"]]


def ipc_service_action(tree: str) -> bool:
    """只认可声明在目标导出 Service 的 intent-filter 下的 IPC action。"""
    stack = []
    for line in tree.splitlines():
        level = len(line) - len(line.lstrip())
        node = re.match(r'E: ([\w-]+) ', line.lstrip())
        if node:
            while stack and stack[-1][0] >= level:
                stack.pop()
            stack.append([level, node[1], None])
        attr = re.search(r'android:name\(0x01010003\)="([^"]+)"', line)
        if attr and stack:
            stack[-1][2] = attr[1]
            if ([entry[1] for entry in stack[-3:]] == ['service', 'intent-filter', 'action']
                    and stack[-3][2] == EXPECTED_EXPORTED_COMPONENT
                    and attr[1] == read_runtime_const('ACTION')):
                return True
    return False


def contains_test_socket(archive: zipfile.ZipFile, name: str) -> bool:
    """Check the linked ELF as well as the manifest, including split reads."""
    marker = b"chromorph_test_devtools_remote"
    tail = b""
    with archive.open(name) as stream:
        while chunk := stream.read(1024 * 1024):
            if marker in tail + chunk:
                return True
            tail = chunk[-(len(marker) - 1):]
    return False


def check_chromium_version(archive: zipfile.ZipFile, expected: str) -> None:
    """A product versionName alone cannot satisfy native manifest checks."""
    if (not re.fullmatch(r"(?:0|[1-9][0-9]{0,9})(?:\.[0-9]{1,10}){3}", expected)
            or any(int(part) > 0xffffffff for part in expected.split("."))):
        raise cc.CemError("无效的 Chromium 锁定版本")
    # DEX string_data_item starts with the UTF-16 length (one ULEB128 byte
    # for a four-component ASCII version) and ends with a NUL.
    marker = bytes([len(expected)]) + expected.encode("ascii") + b"\0"
    if not any(marker in archive.read(name) for name in archive.namelist()
               if re.fullmatch(r"classes[0-9]*\.dex", name)):
        raise cc.CemError(f"Runtime DEX 缺少 Chromium 内核版本 {expected}")


def apk_static_checks(apk: Path, source: Path, acceptance: bool = False,
                      allow_debuggable: bool = False,
                      version: build_version.BuildVersion | None = None, *,
                      aapt2: Path | None = None) -> dict:
    """不依赖设备的 APK 结构校验，作为制品证据写入 manifest。

    Fail-closed: aapt2 is required. An absent tool used to leave the manifest
    strings empty, which made the debuggable check pass by accident.
    """
    ver = version or build_version.load_version()
    native_library = f"lib/arm64-v8a/{LIBRARY}"
    with zipfile.ZipFile(apk) as archive:
        check_chromium_version(archive, cc.load_lock()["upstreams"]["chromium"]["tag"])
        names = archive.namelist()
        test_socket = native_library in names and contains_test_socket(archive, native_library)
        acl = archive.read("assets/engine-host/acl.properties").decode(
            "utf-8", errors="replace") if "assets/engine-host/acl.properties" in names else ""
    expected_assets = (
        "assets/chromorph_extension_runtime.pak",
        "assets/icudtl.dat",
        "assets/snapshot_blob_64.bin",
    )
    if aapt2 is None:
        aapt2 = source / "third_party/android_sdk/public/build-tools/37.0.0/aapt2"
    if not aapt2.is_file():
        raise cc.CemError(f"APK 静态校验缺少 aapt2: {cc.rel(aapt2)}")
    badging = subprocess.run(
        [str(aapt2), "dump", "badging", str(apk)],
        capture_output=True, text=True, timeout=120, check=False
    ).stdout
    manifest_tree = subprocess.run(
        [str(aapt2), "dump", "xmltree", "--file", "AndroidManifest.xml",
         str(apk)],
        capture_output=True, text=True, timeout=120, check=False
    ).stdout
    package_match = re.search(
        r"^package: name='([^']+)' versionCode='([^']*)' "
        r"versionName='([^']*)'",
        badging, re.MULTILINE)
    if not package_match:
        raise cc.CemError("aapt2 badging 缺少 package/version 信息")
    acl_packages = sorted(set(re.findall(
        r"^allow\.\d+\.package=(.+)$", acl, re.MULTILINE)))
    acl_signers = sorted(set(re.findall(
        r"^allow\.\d+\.signer_sha256=([0-9a-f]{64})$", acl, re.MULTILINE)))
    checks = {
        "package": package_match.group(1),
        "version_code": package_match.group(2),
        "version_name": package_match.group(3),
        "launchable_activity": "launchable-activity:" in badging,
        "debuggable": bool(re.search(
            r"android:debuggable\(0x[0-9a-f]+\)=true", manifest_tree)),
        "native_library": native_library in names,
        "assets": {name: name in names for name in expected_assets},
        "acl_asset": "assets/engine-host/acl.properties" in names,
        "acl_packages": acl_packages,
        "acl_signer_count": len(acl_signers),
        "test_caller_acl": "dev.cem.ipcdriver" in acl,
        "test_devtools_socket": test_socket,
        "ipc_action": ipc_service_action(manifest_tree),
        "exported_components": exported_components(manifest_tree),
        "lib_entries": sorted(name for name in names if name.startswith("lib/")),
    }
    problems = []
    if checks["package"] != "org.chromorph.extension_runtime":
        problems.append("package")
    if checks["version_code"] != str(ver.version_code):
        problems.append("version_code")
    if checks["version_name"] != ver.version_name:
        problems.append("version_name")
    if checks["launchable_activity"]:
        problems.append("launchable_activity")
    if not checks["native_library"]:
        problems.append("native_library")
    if not all(checks["assets"].values()):
        problems.append("assets")
    if not checks["acl_asset"]:
        problems.append("acl_asset")
    if not checks["ipc_action"]:
        problems.append("ipc_action")
    if checks["exported_components"] != [{"tag": "service", "name": EXPECTED_EXPORTED_COMPONENT, "exported": True}]:
        problems.append("unexpected_exported_components")
    if not acceptance:
        if acl_packages != [PRODUCTION_ACL_PACKAGE]:
            problems.append("production_acl_package")
        if checks["acl_signer_count"] != 1:
            problems.append("production_acl_signer")
    # Production safety gates. The acceptance ACL and a debuggable manifest
    # belong to test builds only; a production APK must carry neither.
    if not allow_debuggable and checks["debuggable"]:
        problems.append("production_apk_is_debuggable")
    if test_socket and (not allow_debuggable or not checks["debuggable"]):
        problems.append("unexpected_test_devtools_socket")
    if allow_debuggable and not test_socket:
        problems.append("missing_test_devtools_socket")
    if not acceptance and checks["test_caller_acl"]:
        problems.append("production_apk_has_test_caller_acl")
    if acceptance and not checks["test_caller_acl"]:
        problems.append("acceptance_apk_lacks_test_caller_acl")
    if problems:
        raise cc.CemError(
            f"APK 静态校验失败 {problems}: "
            f"{json.dumps(checks, ensure_ascii=False)}")
    return checks


def write_artifact_manifest(out: Path, source: Path,
                            acceptance: bool = False,
                            allow_debuggable: bool = False,
                            version: build_version.BuildVersion | None = None,
                            production_signing: bool = False) -> None:
    ver = version or build_version.load_version()
    apk = out / (PRODUCTION_APK_REL if production_signing
                 else Path("apks") / APK_NAME)
    if not apk.is_file():
        raise cc.CemError(f"扩展运行时 APK 不存在: {cc.rel(apk)}")
    readelf = source / "third_party/llvm-build/Release+Asserts/bin/llvm-readelf"
    elf = cc.run([str(readelf), "-n", str(out / LIBRARY)], quiet=True).stdout
    build_id = re.search(r"Build ID:\s*([0-9a-f]+)", elf)
    if build_id is None:
        raise cc.CemError("扩展运行时 APK 原生库缺少 Build ID")

    signer = apk_signer_sha256(apk)
    if production_signing and signing.is_development_certificate(bm.Toolchain(), signer):
        raise cc.CemError(
            "生产运行时 APK 仍使用开发/调试证书签名: "
            f"{cc.rel(apk)}")
    runtime_sha = cc.sha256_file(apk)
    checks = apk_static_checks(apk, source, acceptance, allow_debuggable, ver)
    pin = write_host_pin(out, apk, ver, signer_sha256=signer,
                         runtime_sha256=runtime_sha)
    artifacts = {}
    for name, path in (
        (LIBRARY, out / LIBRARY),
        (LINK_MAP, out / LINK_MAP),
        (APK_NAME, apk),
    ):
        artifacts[name] = {
            "size": path.stat().st_size,
            "sha256": cc.sha256_file(path),
        }

    manifest = {
        "role": "NATIVE_SMOKE_HOST",
        "scope": "g4_extension_runtime_apk",
        "chromium_commit": chromium_commit(source),
        "elf_build_id": build_id.group(1),
        "gn_args_sha256": cc.sha256_file(out / "args.gn"),
        "version_name": ver.version_name,
        "version_code": ver.version_code,
        "apk_package": "org.chromorph.extension_runtime",
        "apk_path": apk.relative_to(out).as_posix(),
        "acceptance_acl": acceptance,
        "debuggable": allow_debuggable,
        "signing": {
            "mode": "production" if production_signing else "development",
            "signer_sha256": signer,
            "runtime_sha256": runtime_sha,
        },
        "apk_static": checks,
        "host_pin": {
            "name": PIN_NAME,
            "sha256": cc.sha256_file(pin),
            "engine_build_id": runtime_build_id(ver),
            "runtime_sha256": runtime_sha,
        },
        "artifacts": artifacts,
    }
    (out / "extension-apk-manifest.json").write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )


def check_apk_plan(plan: str) -> None:
    lines = plan.splitlines()
    if lines == ['ninja: no work to do.']:
        return
    if not 1 <= len(lines) <= 64 or any(not re.match(
            r'^\[\d+/\d+\] (?:ACTION //engine/extension_apk:'
            r'(?:extension_runtime_acl_assets|extension_runtime_chromium_version|'
            r'extension_runtime_java__(?:compile_java|dex)|'
            r'chromorph_extension_runtime_apk__(?:merge_manifests|compile_resources|compile_java|java__dex|final_dex|create))\('
            r'|COPY (?:obj|gen)/engine/extension_apk/chromorph_extension_runtime_apk)', line)
            for line in lines):
        raise cc.CemError(f'增量计划超出 APK 打包范围（{len(lines)} 步），需要全量构建资源')


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--source", type=Path, default=cc.UPSTREAM_DIR / "chromium/src"
    )
    parser.add_argument(
        "--out", type=Path, default=cc.BUILDS_DIR / "engine/extension-apk-arm64"
    )
    parser.add_argument("--gen-only", action="store_true", help="只生成 GN 构建图")
    parser.add_argument(
        "--manifest-only",
        action="store_true",
        help="不重新构建，仅从现有制品重新生成清单与校验结果",
    )
    parser.add_argument("--apk-incremental-only", action="store_true")
    parser.add_argument("--jobs", type=int, default=6)
    parser.add_argument(
        "--acceptance",
        action="store_true",
        help="test build: pack the test-only caller ACL "
             "(official Chrome + dev.cem.ipcdriver) and mark the APK debuggable "
             "so the on-device smoke driver can use run-as",
    )
    parser.add_argument(
        "--debuggable",
        action="store_true",
        help="test-only: mark the APK debuggable; production refuses this",
    )
    parser.add_argument(
        "--production-signing",
        action="store_true",
        help="production-sign the built runtime APK with credentials from "
             "CHROMORPH_KEYSTORE/CHROMORPH_KEYSTORE_PASSWORD/"
             "CHROMORPH_KEY_ALIAS into apks/production/ without overwriting "
             "the Ninja output; fails closed on missing/debug credentials",
    )
    args = parser.parse_args(argv)
    source, out = args.source.resolve(), args.out.resolve()
    if args.jobs < 1:
        parser.error("--jobs 必须大于零")
    gn = source / "buildtools/linux64/gn"
    ninja = source / "third_party/ninja/ninja"
    if not gn.is_file() or not ninja.is_file():
        parser.error("需要已同步依赖的 Linux Chromium checkout")
    try:
        signing_config = signing.consume_environment(args.production_signing)
        if args.production_signing and (args.manifest_only or args.gen_only or (out / PRODUCTION_APK_REL).exists()):
            raise cc.CemError('正式签名要求全新输出路径和完整构建，拒绝复用或仅生成清单')
        verify_chromium_pin(source)
        verify_applied(PRODUCTION_STACK)
        test_build = args.acceptance or args.debuggable
        if args.production_signing and test_build:
            raise cc.CemError(
                "--production-signing 不能与 --acceptance/--debuggable 同时使用")
        ver = build_version.load_version()
        expected_prod_digest = None
        tc = None
        if args.production_signing:
            tc = bm.Toolchain()
            expected_prod_digest = signing.validate_production_config(
                tc, signing_config)
        if args.manifest_only:
            write_artifact_manifest(out, source, args.acceptance, test_build,
                                    ver, args.production_signing)
            cc.ok(f"扩展运行时 APK 清单已重新生成，位置 {cc.rel(out)}")
            return 0
        stage_apk_sources(source, ver)
        stage_shared_sources(source, args.acceptance)
        # The renderer //chrome:resources removal is a declared patch
        # (patches/chromorph/core), not something this build edits in place.
        extra_args = (["chromorph_extension_runtime_debuggable=true"]
                      if test_build else [])
        write_args(out, abi="arm64", debug=False, template=ARGS_TEMPLATE,
                   extra_args=extra_args)
        cc.run(
            [
                str(gn),
                "gen",
                str(out),
                f"--root={source}",
                f"--root-target=//{TARGET_DIR}:{APK_TARGET}",
            ],
            cwd=cc.REPO_ROOT,
        )
        if args.gen_only:
            return 0
        if args.apk_incremental_only:
            plan = subprocess.run([str(ninja), '-n', APK_TARGET], cwd=out,
                                  env={**os.environ, 'NINJA_STATUS': '[%f/%t] '},
                                  text=True, stdout=subprocess.PIPE, check=True)
            check_apk_plan(plan.stdout)
        result = jrun.run_java(
            [str(ninja), "-C", str(out), "-j", str(args.jobs), APK_TARGET],
            timeout=6 * 3600,
            quiet=True,
            # Chromium 构建脚本中的 CheckOutput 把 JVM 启动时的
            # "Picked up JAVA_TOOL_OPTIONS" 提示误判为构建错误。
            use_java_tool_options=False,
        )
        build_log = out / "extension-apk-ninja.log"
        build_log.write_text(result.stdout + result.stderr, encoding="utf-8")
        if result.returncode:
            cc.error(f"Ninja 退出码 {result.returncode}，日志 {cc.rel(build_log)}")
            return result.returncode
        if args.production_signing:
            gn_apk = out / "apks" / APK_NAME
            if not gn_apk.is_file():
                raise cc.CemError(f"Ninja 输出 APK 不存在: {cc.rel(gn_apk)}")
            gn_sha_before = cc.sha256_file(gn_apk)
            production_apk = out / PRODUCTION_APK_REL
            signing.resign_apk(
                tc, gn_apk, production_apk, signing_config,
                preserve_alignment=True)
            if cc.sha256_file(gn_apk) != gn_sha_before:
                raise cc.CemError(
                    "生产重签修改了 Ninja 输出 APK: " + cc.rel(gn_apk))
            actual = signing.apk_signer_sha256(tc, production_apk)
            if actual != expected_prod_digest:
                raise cc.CemError(
                    "生产运行时 APK 签名与当前生产证书不匹配: "
                    f"{actual} != {expected_prod_digest}")
            cc.ok(f"生产签名 APK（独立输出）: {cc.rel(production_apk)}")
        write_artifact_manifest(out, source, args.acceptance, test_build,
                                ver, args.production_signing)
    except (OSError, cc.CemError) as error:
        cc.error(str(error))
        return 1
    if args.production_signing:
        cc.ok(f"扩展运行时 APK 已构建并生产签名，制品位于 "
              f"{cc.rel(out / PRODUCTION_APK_REL)}")
    else:
        cc.ok(f"扩展运行时 APK 已构建，制品位于 {cc.rel(out)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
