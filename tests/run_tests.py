# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""CEM test runner.

Tests are plain Python (no pytest dependency) and cover the parts of CEM that
can be verified without a device or a Chromium checkout:

  * lock parsing and pin consistency
  * patch series parsing and stack generation
  * export contract (map/header/json)
  * JNI contract (Java <-> C++)
  * the Java module compiles (when a toolchain is present)

Some checks depend on inputs that are deliberately not in the repository:
the NDK (hundreds of MiB), the upstream Chromium tree, and the multi-gigabyte
analysis evidence under artifacts/. Those checks are skipped with an explicit
reason when their input is absent, so a fresh clone runs green instead of red;
on a machine that has the inputs they always run.

    python tests/run_tests.py
    python tests/run_tests.py --verbose
    python tests/run_tests.py --strict   # missing inputs fail instead of skip
"""

from __future__ import annotations

import argparse
import subprocess
import sys
import traceback
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO_ROOT))

from tools.build import jrun  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

INTEGRATION_TESTS = [
    ("tests/test_patch_application.py", []),
]

STRICT = False


# ---------------------------------------------------------------------------
# Prerequisite probes. Each returns None when the input is present, or a
# human-readable reason it is not.
# ---------------------------------------------------------------------------

def need_ndk() -> str | None:
    try:
        cc.android_ndk_root()
        return None
    except Exception:
        return "Android NDK not found (set ANDROID_SDK_ROOT)"


def need_evidence(*names: str) -> str | None:
    missing = [n for n in names if not (REPO_ROOT / "artifacts" / n).exists()]
    if missing:
        return ("analysis evidence missing: " + ", ".join(missing)
                + " (regenerate with the tools in tools/analysis; not in git)")
    return None


def need_upstream() -> str | None:
    lock = cc.load_lock()
    checkout = lock["upstreams"]["chromium"]["checkout"]
    if not (REPO_ROOT / checkout / "extensions").exists():
        return f"{checkout} not checked out (run chromorph.py sync-upstream)"
    return None


def need_closure_inputs() -> str | None:
    """The closure check needs the 159 checkout plus its host-side evidence.

    The evidence files are what make the check meaningful; without them the
    tool would classify every target as engine-only again, which is exactly the
    vacuous result this check exists to prevent.
    """
    reasons = [need_upstream(),
               need_evidence("all-dex-classes.txt", "elf/official.dynsyms.txt")]
    reasons = [r for r in reasons if r]
    return "; ".join(reasons) if reasons else None


TESTS = [
    ("tools/sync/gen_stack.py", ["--check"], None),
    ("tools/build/verify_exports.py", [], None),
    ("tools/build/gen_host_symbols.py", ["--check"], None),
    ("tools/build/verify_mangling.py", [], need_ndk),
    ("tools/build/verify_jni.py", [], None),
    ("tools/analysis/api_contract.py", [], None),
    ("tools/analysis/verify_hook_strategy.py", [], None),
    ("tools/build/syntax_check_native.py", [], need_ndk),
    # Native-integration phase 2. Three claims the rest of the docs depend on,
    # each of which a later edit could silently invalidate:
    #   * every J/N mux method still resolves, and the isIncognito switch number
    #     read from the dex still matches the constant in the native probe;
    #   * the extensions closure is still entirely engine-only;
    #   * the probe's Java and C++ JNI surfaces still agree.
    ("tools/analysis/host_interface_identify.py", ["--check"],
     lambda: need_evidence("elf/libchrome.so", "orderfile/orderfile.arm64.out",
                           "dex-scratch/base.disasm.txt",
                           "dex-scratch/split.disasm.txt")),
    ("tools/analysis/extensions_closure.py", ["--check"], need_closure_inputs),
    ("tools/build/build_host_probe.py", ["--check"], None),
]


def run_tool(script: str, args: list[str]) -> tuple[bool, str]:
    cmd = [sys.executable, str(REPO_ROOT / script), *args]
    proc = subprocess.run(cmd, capture_output=True, text=True)
    output = (proc.stdout or "") + (proc.stderr or "")
    return proc.returncode == 0, output


def test_lock_consistency() -> tuple[bool, str]:
    lock = cc.load_lock()
    problems = []
    host = lock["host_target"]
    chromium = lock["upstreams"]["chromium"]
    if chromium["commit"] != host["chromium_commit"]:
        problems.append("chromium commit != host_target.chromium_commit")
    if chromium["tag"] != host["chromium_tag"]:
        problems.append("chromium tag != host_target.chromium_tag")
    thorium = lock["upstreams"]["thorium"]
    if thorium.get("milestone") != host["milestone"]:
        problems.append("thorium milestone != chromium milestone")
    for name, spec in lock["upstreams"].items():
        if len(spec["commit"]) != 40:
            problems.append(f"{name}: commit is not a full sha1")
        if not spec.get("license"):
            problems.append(f"{name}: no license recorded")
    return not problems, "\n".join(problems) or "lock is internally consistent"


def test_stack_generation() -> tuple[bool, str]:
    from tools.sync import gen_stack

    full = gen_stack.build_full_stack()
    minimal = gen_stack.build_minimal_stack()
    problems = []
    if len(full["patches"]) < 50:
        problems.append(f"full stack suspiciously small: {len(full['patches'])}")
    if len(minimal["patches"]) < 5:
        problems.append(f"minimal stack suspiciously small: {len(minimal['patches'])}")
    names = [p["patch"] for p in minimal["patches"]]
    for required in ("android-extensions-support", "android-extensions-opt-in-ui"):
        if not any(required in n for n in names):
            problems.append(f"minimal stack missing {required}")
    return not problems, "\n".join(problems) or (
        f"full={len(full['patches'])}, minimal={len(minimal['patches'])}")


def test_vendor_manifest() -> tuple[bool, str]:
    manifest = cc.PATCHES_DIR / "vendor" / "MANIFEST.json"
    if not manifest.exists():
        return False, "patches/vendor/MANIFEST.json missing (run gen_vendor_manifest.py)"
    data = cc.load_json(manifest)
    bad = []
    listed = set()
    for item in data["files"]:
        listed.add(item["path"])
        path = cc.REPO_ROOT / item["path"]
        if not path.exists():
            bad.append(f"{item['path']} missing")
        elif cc.sha256_file(path) != item["sha256"]:
            bad.append(f"{item['path']} digest mismatch")
    # Coverage matters as much as the digests: a manifest that pins only some
    # of the vendored patches silently stops protecting the rest. The earlier
    # manifest listed 11 of 165 files and every check passed. Regenerate with
    # tools/sync/gen_vendor_manifest.py, which rglobs the whole directory.
    actual = {cc.rel(p) for p in (cc.PATCHES_DIR / "vendor").rglob("*")
              if p.is_file() and p.name not in ("MANIFEST.json", "series.txt")}
    unlisted = sorted(actual - listed)
    if unlisted:
        bad.append(f"{len(unlisted)} vendored file(s) not in MANIFEST: "
                   + ", ".join(unlisted[:5]))
    return not bad, "\n".join(bad) or (
        f"{len(data['files'])} vendored files verified; manifest covers all "
        f"{len(actual)}")


def test_host_adapters_present() -> tuple[bool, str]:
    adapters = list((REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java"
                     ).rglob("*Adapter.java"))
    if not adapters:
        return False, "no host adapters found"
    registry = REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java" / "org" / "cem" / "loader" / "compatibility" / "HostAdapterRegistry.java"
    text = registry.read_text(encoding="utf-8") if registry.exists() else ""
    problems = []
    if not registry.exists():
        problems.append("HostAdapterRegistry.java missing")
    for adapter in adapters:
        name = adapter.stem
        if name in ("HostAdapter", "HostAdapterRegistry"):
            continue
        if f"new {name}()" not in text:
            problems.append(f"{name} not registered")
    return not problems, "\n".join(problems) or f"{len(adapters)} adapters registered"


def skipped(prereq) -> str | None:
    """Return the skip reason for a missing prerequisite, honouring --strict."""
    if prereq is None:
        return None
    reason = prereq()
    if reason is None:
        return None
    if STRICT:
        return None
    return reason


def main(argv=None) -> int:
    global STRICT
    parser = argparse.ArgumentParser(description="Run CEM tests")
    parser.add_argument("--verbose", action="store_true")
    parser.add_argument("--strict", action="store_true",
                        help="fail instead of skip when an optional input is missing")
    args = parser.parse_args(argv)
    STRICT = args.strict

    cases = [
        ("lock consistency", test_lock_consistency),
        ("stack generation", test_stack_generation),
        ("vendor manifest", test_vendor_manifest),
        ("host adapters", test_host_adapters_present),
    ]
    failures = 0
    skips = 0
    for name, fn in cases:
        try:
            ok, detail = fn()
        except Exception:
            ok, detail = False, traceback.format_exc()
        status = "PASS" if ok else "FAIL"
        print(f"[{status}] {name}: {detail}")
        if not ok:
            failures += 1

    # Fast contract checks.
    for script, tool_args, prereq in TESTS:
        reason = skipped(prereq)
        if reason is not None:
            print(f"[SKIP] {script} {' '.join(tool_args)}: {reason}")
            skips += 1
            continue
        ok, output = run_tool(script, tool_args)
        print(f"[{'PASS' if ok else 'FAIL'}] {script} {' '.join(tool_args)}")
        if not ok or args.verbose:
            print(output.rstrip())
        if not ok:
            failures += 1

    # Network-backed integration tests, run last. --strict is passed through so
    # an offline run fails here too instead of reporting a skip as success.
    for script, tool_args in INTEGRATION_TESTS:
        carried = list(tool_args) + (["--strict"] if STRICT else [])
        ok, output = run_tool(script, carried)
        print(f"[{'PASS' if ok else 'FAIL'}] {script} {' '.join(tool_args)}")
        if not ok or args.verbose:
            print(output.rstrip())
        if not ok:
            failures += 1

    jrun.sweep_orphans(quiet=True)
    summary = f"\n{failures} failure(s)"
    if skips:
        summary += f", {skips} skipped (missing optional input; see reasons above)"
    print(summary)
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
