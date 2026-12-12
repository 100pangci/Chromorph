#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""配置并构建独立的 Android 扩展运行时与可选冒烟工具。"""

from __future__ import annotations

import argparse
import json
import re
import shutil
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.build import jrun  # noqa: E402
from tools.build.build_engine import write_args  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

TARGET_DIR = "engine/extension_runtime"
ROOT_LABEL = f"//{TARGET_DIR}"
RUNTIME_TARGET = "runtime_artifacts"
SMOKE_TARGET = "chromorph_extension_runtime_smoke"
LIBRARY = "libchromorph_extension_runtime.so"
API_PACK = "chromorph_extension_api.pak"
LINK_MAP = f"lib.unstripped/{LIBRARY}.map.gz"
ARGS_TEMPLATE = cc.REPO_ROOT / "engine/configs/cem_extension_runtime.args.gn"


def stage_runtime(source: Path) -> None:
    destination = source / TARGET_DIR
    destination.mkdir(parents=True, exist_ok=True)
    for path in (cc.REPO_ROOT / TARGET_DIR).iterdir():
        if path.is_file():
            target = destination / path.name
            if not target.is_file() or path.read_bytes() != target.read_bytes():
                shutil.copyfile(path, target)


def chromium_commit(source: Path) -> str:
    revision = cc.run(["git", "-C", str(source), "rev-parse", "HEAD"], quiet=True)
    return revision.stdout.strip()


def write_artifact_manifest(out: Path, source: Path, *, smoke: bool) -> None:
    readelf = source / "third_party/llvm-build/Release+Asserts/bin/llvm-readelf"
    elf = cc.run([str(readelf), "-n", str(out / LIBRARY)], quiet=True).stdout
    build_id = re.search(r"Build ID:\s*([0-9a-f]+)", elf)
    if build_id is None:
        raise cc.CemError("扩展运行时 ELF 缺少 Build ID")

    names = [LIBRARY, API_PACK, "icudtl.dat", LINK_MAP]
    if smoke:
        names.append(SMOKE_TARGET)
    artifacts = {}
    for name in names:
        path = out / name
        artifacts[name] = {"size": path.stat().st_size, "sha256": cc.sha256_file(path)}
    build = {
        "role": "PRODUCTION_EXTENSION_RUNTIME",
        "scope": "manifest_core",
        "chromium_commit": chromium_commit(source),
        "elf_build_id": build_id.group(1),
        "gn_args_sha256": cc.sha256_file(out / "args.gn"),
        "artifacts": artifacts,
    }
    (out / "extension-runtime-manifest.json").write_text(
        json.dumps(build, indent=2) + "\n", encoding="utf-8"
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, default=cc.UPSTREAM_DIR / "chromium/src")
    parser.add_argument("--out", type=Path,
                        default=cc.BUILDS_DIR / "engine/extension-runtime-arm64")
    parser.add_argument("--gen-only", action="store_true", help="只生成独立 GN 构建图")
    parser.add_argument("--with-smoke", action="store_true", help="额外构建真机冒烟入口")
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
            raise cc.CemError(f"Chromium 提交 {actual} 与 upstream.lock 的 {expected} 不一致")
        stage_runtime(source)
        write_args(out, abi="arm64", debug=False, template=ARGS_TEMPLATE)
        recipe_targets = [RUNTIME_TARGET]
        if args.with_smoke:
            recipe_targets.append(SMOKE_TARGET)
        cc.run([str(gn), "gen", str(out), f"--root={source}",
                f"--root-target={ROOT_LABEL}:{RUNTIME_TARGET}"], cwd=cc.REPO_ROOT)
        if args.gen_only:
            return 0
        result = jrun.run_java([str(ninja), "-C", str(out), "-j", str(args.jobs),
                                *recipe_targets], timeout=6 * 3600, quiet=True)
        build_log = out / "extension-runtime-ninja.log"
        build_log.write_text(result.stdout + result.stderr, encoding="utf-8")
        if result.returncode:
            cc.error(f"Ninja 退出码 {result.returncode}，日志 {cc.rel(build_log)}")
            return result.returncode
        write_artifact_manifest(out, source, smoke=args.with_smoke)
    except (OSError, cc.CemError) as error:
        cc.error(str(error))
        return 1
    cc.ok(f"扩展运行时已构建，制品位于 {cc.rel(out)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
