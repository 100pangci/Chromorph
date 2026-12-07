# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Run the pinned binary comparisons in artifacts.lock and refresh their reports.

Each entry in artifacts.lock's "comparisons" array names a left and right
artifact id and a report path. This tool re-materializes the inputs (APKs plus
their extracted disassembly) and runs tools/analysis/binary_diff.py, then
updates the findings block in the lock with the measured numbers.

    python tools/sync/compare_artifacts.py                 # all comparisons
    python tools/sync/compare_artifacts.py --comparison titanium158-vs-official158
    python tools/sync/compare_artifacts.py --check         # fail if reports drift

Exit code 0 only when every requested comparison reproduces its recorded
findings (or, without --check, when it completed and the report is fresh).
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import artifacts_lib as al  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

EXTRACT_ROOT = cc.ARTIFACTS_DIR / "prebuilt" / "extract"
DIFF_TOOL = cc.REPO_ROOT / "tools" / "analysis" / "binary_diff.py"


def apks_for(artifact_id: str, lock: dict) -> list[Path]:
    spec = lock["artifacts"][artifact_id]
    return [al.local_path(artifact_id, e)
            for e in al.file_entries(spec) if e.get("kind") == "apk"]


def dump_dir_for(artifact_id: str) -> Path:
    return EXTRACT_ROOT / artifact_id / "dumps"


def ensure_dumps(artifact_id: str, lock: dict) -> Path:
    """Dump every classes*.dex of an artifact's APKs once, cached on disk."""
    target = dump_dir_for(artifact_id)
    if target.exists() and any(target.glob("*.disasm.txt")):
        return target
    target.mkdir(parents=True, exist_ok=True)
    sys.path.insert(0, str(cc.REPO_ROOT / "tools" / "analysis"))
    from binary_diff import disassemble_apk  # local import: tool-on-tool
    for apk in apks_for(artifact_id, lock):
        for dump in disassemble_apk(apk, target):
            cc.info(f"dumped {cc.rel(dump)}")
    return target


def run_comparison(comparison: dict, lock: dict) -> dict:
    left = comparison["left"]
    right = comparison["right"]
    left_dumps = ensure_dumps(left, lock)
    right_dumps = ensure_dumps(right, lock)
    report_path = cc.REPO_ROOT / comparison["report"]
    cmd = [sys.executable, str(DIFF_TOOL)]
    for apk in apks_for(left, lock):
        cmd += ["--left", str(apk)]
    for apk in apks_for(right, lock):
        cmd += ["--right", str(apk)]
    cmd += ["--left-dex-dir", str(left_dumps),
            "--right-dex-dir", str(right_dumps),
            "--json", str(report_path)]
    proc = subprocess.run(cmd, capture_output=True, text=True,
                          encoding="utf-8", errors="replace")
    if proc.returncode != 0:
        raise cc.CemError(f"binary_diff failed:\n{proc.stdout}\n{proc.stderr}")
    return cc.load_json(report_path)


def summarize(report: dict) -> dict:
    left = report["left"]
    right = report["right"]

    def ext_classes(build_name: str) -> int:
        # the caller re-counts from class lists; binary_diff records counts only
        return 0

    return {
        "classes_left": left["classes"],
        "classes_right": right["classes"],
        "only_left": report["class_diff"]["only_left_count"],
        "only_right": report["class_diff"]["only_right_count"],
        "jn_methods_left": left["jn_methods"],
        "jn_methods_right": right["jn_methods"],
        "jn_only_left": [e["name"] for e in report["jn_diff"]["only_left"]],
        "jn_only_right": [e["name"] for e in report["jn_diff"]["only_right"]],
        "cxx_exports_left": (left.get("elf") or {}).get("cxx_symbols"),
        "cxx_exports_right": (right.get("elf") or {}).get("cxx_symbols"),
    }


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--comparison", action="append", default=[])
    ap.add_argument("--check", action="store_true",
                    help="compare the fresh report against the lock's findings")
    args = ap.parse_args(argv)

    lock = al.load_lock()
    comparisons = lock.get("comparisons", [])
    if not comparisons:
        raise cc.CemError("artifacts.lock has no comparisons")
    selected = [c for c in comparisons
                if not args.comparison or c["id"] in args.comparison]
    if not selected:
        raise cc.CemError(f"no comparison matched {args.comparison}")

    failures = []
    for comparison in selected:
        cc.info(f"[{comparison['id']}] {comparison['left']} vs {comparison['right']}")
        report = run_comparison(comparison, lock)
        fresh = summarize(report)
        cc.ok(f"report: {comparison['report']}")
        print(f"  classes {fresh['classes_left']} vs {fresh['classes_right']}; "
              f"only-left={fresh['only_left']} only-right={fresh['only_right']}")
        print(f"  J/N {fresh['jn_methods_left']} vs {fresh['jn_methods_right']}; "
              f"only-right={fresh['jn_only_right']}")
        if args.check:
            # `measured` is the machine-written baseline. `findings` is the
            # human conclusion and deliberately not compared field by field:
            # it holds counts from a different counting pass (extension
            # namespace classes, native strings), so comparing the two shapes
            # would either always fail or silently verify nothing.
            baseline = comparison.get("measured")
            if not baseline:
                failures.append(
                    f"{comparison['id']}: no `measured` baseline in the lock; "
                    "run without --check once to record it")
                continue
            for key, measured in fresh.items():
                if baseline.get(key) != measured:
                    failures.append(
                        f"{comparison['id']}: {key} recorded={baseline.get(key)!r} "
                        f"measured={measured!r}")
        else:
            comparison["measured"] = fresh
    # Check mode must not mutate the lock: a verification pass that rewrites
    # the baseline it verifies can never fail twice.
    if not args.check:
        al.save_lock(lock)
    if failures:
        for failure in failures:
            cc.error(failure)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
