# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Build or configure the native CEM engine.

The engine build consumes the patched Chromium checkout under
upstream/chromium/src and requires a Linux host with depot_tools.

This tool never fakes a build on an unsupported host. On Windows it prints the
exact command to run on the Linux builder and exits non-zero, because producing
an engine that was not really compiled is worse than producing nothing.

    python tools/build/build_engine.py --check-host
    python tools/build/build_engine.py --gen            # gn gen only
    python tools/build/build_engine.py --build          # gn gen + autoninja
    python tools/build/build_engine.py --abi arm64 --debug
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.build import jrun  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

CHROMIUM_DIR = cc.UPSTREAM_DIR / "chromium"
SRC = CHROMIUM_DIR / "src"
ARGS_TEMPLATE = cc.REPO_ROOT / "engine" / "configs" / "cem_engine.args.gn"
OUT_ROOT = cc.BUILDS_DIR / "engine"


def check_host(*, strict: bool = True) -> bool:
    """A Chromium Android build needs Linux, depot_tools, GN and Ninja."""
    problems = []
    if cc.host_is_windows():
        problems.append("host is Windows; Chromium Android builds require Linux x86_64")
    for tool in ("gn", "autoninja", "gclient"):
        if cc.which(tool) is None:
            problems.append(f"{tool} not on PATH (install depot_tools)")
    if not (SRC / "build" / "config").exists():
        problems.append(f"Chromium source missing at {cc.rel(SRC)} (run sync-upstream --chromium-full)")
    if problems:
        cc.error("engine build host is not ready:")
        for p in problems:
            cc.error(f"  - {p}")
        print()
        print("Run this on the Linux builder:")
        print("  git clone https://chromium.googlesource.com/chromium/tools/depot_tools.git ~/depot_tools")
        print("  export PATH=$HOME/depot_tools:$PATH")
        print("  python chromorph.py sync-upstream -- --chromium-full")
        print("  python chromorph.py apply-patches -- --apply --stack cem-minimal-extensions")
        print("  python chromorph.py build-engine -- --build --abi arm64")
        return not strict
    return True


def write_args(out_dir: Path, *, abi: str, debug: bool) -> Path:
    text = ARGS_TEMPLATE.read_text(encoding="utf-8")
    overrides = [
        f'target_cpu = "{abi}"',
        f'v8_target_cpu = "{abi}"',
        f"is_debug = {'true' if debug else 'false'}",
        f"is_official_build = {'false' if debug else 'true'}",
    ]
    # Strip comments, then apply overrides on top of the template's values.
    lines = []
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        key = stripped.split("=", 1)[0].strip()
        if any(o.startswith(f"{key} =") for o in overrides):
            continue
        lines.append(stripped)
    lines.extend(overrides)
    out_dir.mkdir(parents=True, exist_ok=True)
    args_file = out_dir / "args.gn"
    args_file.write_text("\n".join(lines) + "\n", encoding="utf-8")
    cc.ok(f"wrote {cc.rel(args_file)}")
    return args_file


def stage_sources() -> None:
    """Copy CEM's GN-referenced directories into the Chromium tree.

    The GN files reference //engine/... and //loader/native/..., which only
    resolve if those directories exist under SRC. build_engine.py previously
    ran gn gen without staging them, so every build failed with "target not
    found" on a clean checkout. Staging is idempotent: files are overwritten
    only when their content differs.

    The staged copies are never committed to the Chromium repo; a .gitignore
    entry keeps `git status` clean, and apply_patches.py does not touch them.
    """
    import shutil

    mappings = [
        (cc.REPO_ROOT / "engine", SRC / "engine"),
        (cc.REPO_ROOT / "loader", SRC / "loader"),
    ]
    for src_root, dst_root in mappings:
        if not src_root.exists():
            raise cc.CemError(f"missing staging source: {src_root}")
        for src in src_root.rglob("*"):
            if src.is_dir() or "__pycache__" in src.parts:
                continue
            if src.suffix in (".pyc",):
                continue
            dst = dst_root / src.relative_to(src_root)
            if dst.exists() and cc.sha256_file(dst) == cc.sha256_file(src):
                continue
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src, dst)
        cc.ok(f"staged {cc.rel(dst_root)}")

    # Keep the Chromium worktree clean for verify_upstream's clean check.
    ignore = SRC / ".git" / "info" / "exclude"
    if ignore.exists():
        text = ignore.read_text(encoding="utf-8", errors="replace")
        needed = [p for p in ("/engine/", "/loader/")
                  if p not in text.splitlines()]
        if needed:
            with ignore.open("a", encoding="utf-8", newline="\n") as fh:
                if text and not text.endswith("\n"):
                    fh.write("\n")
                fh.write("# CEM staging (build_engine.py)\n")
                for line in needed:
                    fh.write(line + "\n")


def gen(out_dir: Path) -> None:
    gn = cc.which("gn")
    if gn is None:
        raise cc.CemError("gn not found; install depot_tools")
    stage_sources()
    cc.run([str(gn), "gen", str(out_dir)], cwd=SRC, timeout=1800)
    cc.ok(f"generated {cc.rel(out_dir)}")


def build(out_dir: Path, targets: list[str]) -> None:
    autoninja = cc.which("autoninja")
    if autoninja is None:
        raise cc.CemError("autoninja not found; install depot_tools")
    cc.run([str(autoninja), "-C", str(out_dir), *targets], cwd=SRC, timeout=8 * 3600)
    cc.ok("engine build complete")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Build the CEM native engine")
    parser.add_argument("--check-host", action="store_true")
    parser.add_argument("--gen", action="store_true")
    parser.add_argument("--build", action="store_true")
    parser.add_argument("--abi", default="arm64", choices=["arm64", "arm", "x64"])
    parser.add_argument("--debug", action="store_true")
    parser.add_argument("--target", action="append", default=[],
                        help="GN target (default: cem_engine_all)")
    args = parser.parse_args(argv)

    try:
        if args.check_host:
            return 0 if check_host(strict=True) else 1
        if not check_host(strict=True):
            return 1
        out_dir = OUT_ROOT / f"{args.abi}-{'debug' if args.debug else 'release'}"
        write_args(out_dir, abi=args.abi, debug=args.debug)
        if args.gen or args.build:
            gen(out_dir)
        if args.build:
            build(out_dir, args.target or ["cem_engine_all"])
        if not (args.gen or args.build or args.check_host):
            parser.print_help()
            return 2
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    finally:
        jrun.sweep_orphans(quiet=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
