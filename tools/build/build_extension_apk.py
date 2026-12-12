#!/usr/bin/env python3
# Copyright 2025 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""配置并构建 G3 最小扩展运行时 APK（Service-only，无浏览器 Activity）。"""

from __future__ import annotations

import argparse
import json
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.build import jrun  # noqa: E402
from tools.build.build_engine import write_args  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

TARGET_DIR = "engine/extension_apk"
APK_TARGET = "chromorph_extension_runtime_apk"
APK_NAME = "ChromorphExtensionRuntime.apk"
LIBRARY = "libchromorph_extension_runtime_apk.so"
LINK_MAP = f"lib.unstripped/{LIBRARY}.map.gz"
ARGS_TEMPLATE = cc.REPO_ROOT / "engine/configs/cem_extension_runtime.args.gn"


def stage_apk_sources(source: Path) -> None:
    """把 engine/extension_apk 递归同步到 Chromium 源码树。"""
    origin = cc.REPO_ROOT / TARGET_DIR
    destination = source / TARGET_DIR
    for path in origin.rglob("*"):
        if not path.is_file():
            continue
        relative = path.relative_to(origin)
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        if not target.is_file() or path.read_bytes() != target.read_bytes():
            shutil.copyfile(path, target)


def chromium_commit(source: Path) -> str:
    revision = cc.run(["git", "-C", str(source), "rev-parse", "HEAD"], quiet=True)
    return revision.stdout.strip()


RENDERER_RESOURCES_MARKER = (
    "# Chromorph: the extension renderer does not include chrome/ headers"
)


def gate_renderer_chrome_resources(source: Path) -> None:
    """Drop //chrome:resources from the extensions renderer deps.

    extensions::Renderer is the renderer half of the extracted subsystem and
    must be linked into the runtime APK, but its upstream BUILD.gn declares a
    dependency on //chrome:resources. That group reaches
    //chrome/browser:resources and //chrome/browser:resources_grit, so the
    extension APK's assert_no_deps gate would (correctly) reject the whole
    browser product subtree. No source under extensions/renderer/ includes a
    chrome/ header or uses IDR_CHROME_*; the pak is only there for historical
    convenience. Chrome's own //chrome/renderer:renderer keeps its direct
    //chrome:resources dependency, so dropping this one cannot change the
    packaged official Chrome resources.

    Idempotent and exact: the anchor is a single deps entry line, and the
    marker prevents a second edit.
    """
    build_gn = source / "extensions/renderer/BUILD.gn"
    if not build_gn.is_file():
        raise cc.CemError(f"缺少上游构建文件：{cc.rel(build_gn)}")
    text = build_gn.read_text(encoding="utf-8", errors="replace")
    if RENDERER_RESOURCES_MARKER in text:
        return
    anchor = '    "//chrome:resources",\n'
    if text.count(anchor) != 1:
        raise cc.CemError(
            "extensions/renderer/BUILD.gn 中 //chrome:resources 依赖锚点不唯一"
        )
    text = text.replace(
        anchor,
        f"    {RENDERER_RESOURCES_MARKER} (no chrome/ includes); the\n"
        "    # closure gate below keeps //chrome/browser:resources out of the\n"
        "    # extension APK.\n",
        1,
    )
    build_gn.write_text(text, encoding="utf-8", newline="\n")
    cc.ok("已在 extensions/renderer 中去掉 //chrome:resources 依赖")


def verify_renderer_resources_gate(source: Path) -> None:
    build_gn = source / "extensions/renderer/BUILD.gn"
    text = build_gn.read_text(encoding="utf-8", errors="replace")
    if RENDERER_RESOURCES_MARKER not in text:
        raise cc.CemError(
            "extensions/renderer/BUILD.gn 未应用 Chromorph 资源依赖门禁"
        )


def apk_static_checks(apk: Path, source: Path) -> dict:
    """不依赖设备的 APK 结构校验，作为制品证据写入 manifest。"""
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
    expected_assets = (
        "assets/chromorph_extension_runtime.pak",
        "assets/icudtl.dat",
        "assets/snapshot_blob_64.bin",
    )
    native_library = f"lib/arm64-v8a/{LIBRARY}"
    aapt2 = (source / "third_party/android_sdk/public/build-tools/37.0.0"
             / "aapt2")
    badging = ""
    if aapt2.is_file():
        badging = subprocess.run(
            [str(aapt2), "dump", "badging", str(apk)],
            capture_output=True, text=True, timeout=120, check=False
        ).stdout
    checks = {
        "package": next(
            (line.removeprefix("package: name='").split("'")[0]
             for line in badging.splitlines() if line.startswith("package:")),
            None,
        ),
        "launchable_activity": "launchable-activity:" in badging,
        "native_library": native_library in names,
        "assets": {name: name in names for name in expected_assets},
        "lib_entries": sorted(name for name in names if name.startswith("lib/")),
    }
    if (checks["package"] != "org.chromorph.extension_runtime"
            or checks["launchable_activity"]
            or not checks["native_library"]
            or not all(checks["assets"].values())):
        raise cc.CemError(f"APK 静态校验失败: {json.dumps(checks, ensure_ascii=False)}")
    return checks


def write_artifact_manifest(out: Path, source: Path) -> None:
    apk = out / "apks" / APK_NAME
    readelf = source / "third_party/llvm-build/Release+Asserts/bin/llvm-readelf"
    elf = cc.run([str(readelf), "-n", str(out / LIBRARY)], quiet=True).stdout
    build_id = re.search(r"Build ID:\s*([0-9a-f]+)", elf)
    if build_id is None:
        raise cc.CemError("扩展运行时 APK 原生库缺少 Build ID")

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
        "apk_package": "org.chromorph.extension_runtime",
        "apk_static": apk_static_checks(apk, source),
        "artifacts": artifacts,
    }
    (out / "extension-apk-manifest.json").write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )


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
    parser.add_argument("--jobs", type=int, default=6)
    args = parser.parse_args(argv)
    source, out = args.source.resolve(), args.out.resolve()
    if args.jobs < 1:
        parser.error("--jobs 必须大于零")
    gn = source / "buildtools/linux64/gn"
    ninja = source / "third_party/ninja/ninja"
    if not gn.is_file() or not ninja.is_file():
        parser.error("需要已同步依赖的 Linux Chromium checkout")
    try:
        expected = cc.load_lock()["upstreams"]["chromium"]["commit"]
        actual = chromium_commit(source)
        if actual != expected:
            raise cc.CemError(
                f"Chromium 提交 {actual} 与 upstream.lock 的 {expected} 不一致"
            )
        if args.manifest_only:
            write_artifact_manifest(out, source)
            cc.ok(f"扩展运行时 APK 清单已重新生成，位置 {cc.rel(out)}")
            return 0
        stage_apk_sources(source)
        gate_renderer_chrome_resources(source)
        verify_renderer_resources_gate(source)
        write_args(out, abi="arm64", debug=False, template=ARGS_TEMPLATE)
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
        write_artifact_manifest(out, source)
    except (OSError, cc.CemError) as error:
        cc.error(str(error))
        return 1
    cc.ok(f"扩展运行时 APK 已构建，制品位于 {cc.rel(out)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
