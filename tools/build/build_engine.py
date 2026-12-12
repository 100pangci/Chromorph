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
from tools.build.gn_args import write_args  # noqa: E402,F401  (re-export)
from tools.build.patch_state import verify_applied, verify_chromium_pin  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

ENGINE_STACK = "chromorph-engine-build"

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


def build(out_dir: Path, targets: list[str], *, jobs: int | None = None,
          load_average: float | None = None) -> None:
    """Run autoninja with an optional concurrency cap.

    A full chrome_public_apk build on a 16-core / 30 GB host multiplies into
    hundreds of concurrent clang processes, and the link steps (lld on
    chrome_public_apk, several GB resident) run beside them. That combination
    drove the build host into swap thrashing: the machine stayed powered on
    but stopped answering SSH, which reads exactly like a network outage from
    the outside. The caps below exist so that cannot silently happen again.
    autoninja's own heuristic only sees core count; it has no idea how much
    RAM each concurrent link will take.

    -j limits compile jobs. -l makes ninja wait until the load average drops
    below the given value before starting another job, which is what actually
    keeps link peaks from stacking on top of a full compile wave.
    """
    autoninja = cc.which("autoninja")
    if autoninja is None:
        raise cc.CemError("autoninja not found; install depot_tools")
    cmd = [str(autoninja), "-C", str(out_dir)]
    if jobs is not None:
        cmd.append(f"-j{jobs}")
    if load_average is not None:
        cmd.append(f"-l{load_average}")
    cmd.extend(targets)
    cc.run(cmd, cwd=SRC, timeout=8 * 3600)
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
    parser.add_argument("--args-template", type=Path, default=None,
                        help="GN args template (default: engine/configs/"
                             "cem_engine.args.gn). Use "
                             "engine/configs/cem_reference_apk.args.gn with "
                             "--target chrome_public_apk for the reference "
                             "runtime APK.")
    parser.add_argument("--out-name", default=None,
                        help="output directory name (default: <abi>-<mode>). "
                             "Separates the reference APK build from the "
                             "engine build so one does not invalidate the "
                             "other's ninja files.")
    parser.add_argument("-j", "--jobs", type=int, default=None,
                        help="cap concurrent compile jobs (autoninja -jN). "
                             "A full chrome_public_apk build on 16 cores "
                             "drove the 30 GB builder into swap thrashing; "
                             "use this to keep memory bounded.")
    parser.add_argument("-l", "--load-average", type=float, default=None,
                        help="tell ninja to hold new jobs while the load "
                             "average is above this value (autoninja -lN). "
                             "This is the cap that keeps a multi-GB link "
                             "from stacking on a full compile wave.")
    parser.add_argument("--extra-args", action="append", default=[],
                        metavar="KEY=VALUE",
                        help="append or override one GN arg after the "
                             "template (repeatable). Used for test-only "
                             "switches such as cem_enginehost_acceptance.")
    args = parser.parse_args(argv)

    try:
        if args.check_host:
            return 0 if check_host(strict=True) else 1
        if not check_host(strict=True):
            return 1
        # This entry compiles a Chromium product (the Phase 7 reference engine).
        # The tree must be exactly the pinned commit plus the declared stack;
        # the build never edits upstream sources itself.
        verify_chromium_pin(SRC)
        verify_applied(ENGINE_STACK)
        out_name = args.out_name or f"{args.abi}-{'debug' if args.debug else 'release'}"
        out_dir = OUT_ROOT / out_name
        write_args(out_dir, abi=args.abi, debug=args.debug,
                   template=args.args_template, extra_args=args.extra_args)
        if args.gen or args.build:
            gen(out_dir)
        if args.build:
            build(out_dir, args.target or ["cem_engine_all"],
                  jobs=args.jobs, load_average=args.load_average)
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
