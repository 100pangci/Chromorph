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


def write_args(out_dir: Path, *, abi: str, debug: bool,
               template: Path | None = None,
               extra_args: list[str] | None = None) -> Path:
    text = (template or ARGS_TEMPLATE).read_text(encoding="utf-8")
    # target_cpu follows --abi. is_debug follows --debug. is_official_build is
    # NOT forced: a template that says `is_official_build = false` must keep
    # it. Forcing it from --debug silently rewrote the reference-APK template
    # to official=true, and `debuggable_apks = enable_wrap_sh &&
    # !is_official_build` then evaluated false -- the APK lost
    # android:debuggable and the non-root run-as acceptance route could not
    # work. A template that omits is_official_build still gets the
    # engine-build default (official in release).
    overrides = [
        f'target_cpu = "{abi}"',
        f'v8_target_cpu = "{abi}"',
        f"is_debug = {'true' if debug else 'false'}",
    ]
    # Check non-comment lines: a template that merely *mentions*
    # is_official_build in a comment has not set it.
    template_sets_official = any(
        ln.strip().split("=", 1)[0].strip() == "is_official_build"
        for ln in text.splitlines()
        if ln.strip() and not ln.strip().startswith("#"))
    if not template_sets_official:
        overrides.append(f"is_official_build = {'false' if debug else 'true'}")
    # Strip comments, then apply overrides on top of the template's values.
    # GN rejects a duplicated assignment in args.gn, and the template itself
    # lists dcheck_always_on twice, so the last definition of each key wins.
    values: dict[str, str] = {}
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        key = stripped.split("=", 1)[0].strip()
        values[key] = stripped
    for override in overrides:
        key = override.split("=", 1)[0].strip()
        values[key] = override
    # Callers may add or replace individual GN args (for example the
    # engine-host acceptance ACL switch) without duplicating a whole
    # template.
    for extra in extra_args or []:
        stripped = extra.strip()
        if not stripped or stripped.startswith("#"):
            continue
        key = stripped.split("=", 1)[0].strip()
        values[key] = stripped
    lines = list(values.values())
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

    allow_engine_exec_script()
    ensure_root_target()
    gate_webui_test_targets()
    gate_manifest_verification()


EXEC_SCRIPT_MARKER = "# Chromorph: the engine build reads its identity at gn-gen time"


def allow_engine_exec_script() -> None:
    """Admits //engine/BUILD.gn to the exec_script allowlist.

    The engine build id comes from //chrome/VERSION and //build/util/LASTCHANGE,
    read by //engine/gen_identity.py at gn-gen time: a literal would silently
    name a different revision than the tree actually contains. GN requires
    every exec_script caller to be listed in //.gn; without this entry `gn gen`
    fails the moment //engine/BUILD.gn is evaluated (which the root `default`
    group below guarantees). Idempotent and exact (whole-line insertion).
    """
    dot_gn = SRC / ".gn"
    if not dot_gn.exists():
        return
    text = dot_gn.read_text(encoding="utf-8", errors="replace")
    if EXEC_SCRIPT_MARKER in text:
        return
    anchor = '      "//build_overrides/build.gni",\n'
    if anchor not in text:
        cc.warn(f"exec_script allowlist anchor not found in {cc.rel(dot_gn)}; "
                "leaving it (gn gen will report the omission)")
        return
    text = text.replace(
        anchor,
        anchor + f"\n      {EXEC_SCRIPT_MARKER}.\n"
        '      "//engine/BUILD.gn",\n',
        1,
    )
    dot_gn.write_text(text, encoding="utf-8", newline="\n")
    cc.ok("allowed //engine/BUILD.gn to run exec_script at gn-gen time")


ROOT_TARGET_MARKER = "# CEM engine reference build root target"


def ensure_root_target() -> None:
    """Make //engine:cem_engine_all the GN root target.

    Chromium's BUILD.gn has no `group("default")`, so every target declared in
    it is evaluated by `gn gen`, including the test targets the engine never
    links. A `default` group keeps the ninja entry point at the engine, and
    documents intent for anyone running `ninja -C out` without a target.
    Idempotent; the block only exists in the staged checkout.
    """
    build_gn = SRC / "BUILD.gn"
    if not build_gn.exists():
        return
    text = build_gn.read_text(encoding="utf-8", errors="replace")
    if ROOT_TARGET_MARKER in text:
        return
    block = f"""

{ROOT_TARGET_MARKER}.
# The default target is the engine; `autoninja -C out` builds it directly.
group("default") {{
  deps = [ "//engine:cem_engine_all" ]
}}
"""
    with build_gn.open("a", encoding="utf-8", newline="\n") as fh:
        fh.write(block)
    cc.ok("declared //:default -> //engine:cem_engine_all")


WEBUI_GATE_MARKER = "# CEM: Thorium phone config counts as desktop Android here"


def gate_webui_test_targets() -> None:
    """Admit is_desktop_android_thorium to two webui test Android asserts.

    GN evaluates every target in a BUILD.gn file, so `gn gen` for the engine
    parses //chrome/test/data/webui even though the engine links no webui test.
    M159 added `assert(!is_android || is_desktop_android)` to
    cr_components/searchbox and cr_components/composebox, reached through
    new_tab_page's build_ts deps. In the Thorium phone configuration
    is_desktop_android is deliberately false and is_desktop_android_thorium is
    the switch that is on, so the asserts fire.

    Gating the targets off is not an option: the same template invocation
    produces build_grdp, which //chrome/test/data/webui:build_grd needs for
    chrome://extensions resources. Widening the assert is what Thorium does
    elsewhere in the tree (`is_desktop_android` -> `is_desktop_android_thorium`
    at every site it touched). This is the same substitution, applied only to
    files that would otherwise block `gn gen`. Idempotent and exact (whole-line
    match), so it cannot corrupt an unrelated assert.
    """
    files = [
        SRC / "chrome" / "test" / "data" / "webui" / "cr_components" / "searchbox" / "BUILD.gn",
        SRC / "chrome" / "test" / "data" / "webui" / "cr_components" / "composebox" / "BUILD.gn",
    ]
    changed = 0
    for build_gn in files:
        if not build_gn.exists():
            continue
        text = build_gn.read_text(encoding="utf-8", errors="replace")
        if WEBUI_GATE_MARKER in text:
            continue
        old = "assert(!is_android || is_desktop_android)\n"
        if old not in text:
            cc.warn(f"expected assert not found in {cc.rel(build_gn)}; leaving it")
            continue
        text = text.replace(
            old,
            f"{WEBUI_GATE_MARKER} (was is_desktop_android).\n"
            "# assert(!is_android || is_desktop_android)\n"
            "assert(!is_android || is_desktop_android_thorium)\n",
            1,
        )
        build_gn.write_text(text, encoding="utf-8", newline="\n")
        changed += 1
    if changed:
        cc.ok(f"widened webui test Android asserts in {changed} file(s)")


MANIFEST_GATE_MARKER = "# CEM: manifest expectation checks are official-only"


def gate_manifest_verification() -> None:
    """Restore the missing is_official_build gate on manifest verification.

    chrome/android/expectations/expectations.gni computes
    enable_manifest_verification from channel, CPU and coverage state -- but,
    unlike enable_libs_and_assets_verification directly above it, not from
    is_official_build. The checks compare against expected manifests checked
    in for Google's official artifacts, so every expected_* field is passed
    only by the official bundle targets; for a non-official arm64 stable build
    the targets are never generated while //chrome/android:validate_expectations
    still lists them, and gn gen fails with "Unresolved dependencies"
    (observed on the reference-APK build: chrome_public_32_bundle and
    android_webview system_webview *_validate_android_manifest and
    *_validate_proguard_config). Skipping the checks there loses no signal:
    the reference host has a different package name and android:debuggable,
    so its manifest could never match the checked-in expectations anyway.
    Idempotent, and a no-op for is_official_build=true (the engine build).
    """
    gni = SRC / "chrome" / "android" / "expectations" / "expectations.gni"
    if not gni.exists():
        return
    text = gni.read_text(encoding="utf-8", errors="replace")
    if MANIFEST_GATE_MARKER in text:
        return
    old = ('enable_manifest_verification =\n'
           '    !is_java_debug && !enable_chrome_android_internal && '
           '!use_jacoco_coverage &&\n')
    if old not in text:
        cc.warn(f"expected enable_manifest_verification formula not found in "
                f"{cc.rel(gni)}; leaving it (a changing upstream may fix it)")
        return
    text = text.replace(
        old,
        f"{MANIFEST_GATE_MARKER}.\n"
        "# Matches the gate enable_libs_and_assets_verification already has:\n"
        "# the expected manifests belong to official artifacts.\n"
        "enable_manifest_verification =\n"
        "    is_official_build && !is_java_debug &&\n"
        "    !enable_chrome_android_internal && !use_jacoco_coverage &&\n",
        1,
    )
    gni.write_text(text, encoding="utf-8", newline="\n")
    cc.ok("gated enable_manifest_verification on is_official_build")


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
