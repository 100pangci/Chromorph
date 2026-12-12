#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Bounded drills for the upstream sync path.

These exercise the same code the workflows call, without modifying the lock,
the checkout or main:

  1. conflict drill: a patch whose context no longer matches is reported as a
     conflict and the tree is left byte-identical;
  2. update drill: resolve the live Chromium stable tag and Thorium main, then
     run gen_lock's consistency checks to prove a candidate lock can be built;
  3. provenance drill: regenerate the manifest in memory and compare it with
     the committed one.

    python tools/sync/run_sync_drills.py --json artifacts/upstream-sync-drills.json
"""

from __future__ import annotations

import argparse
import json
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402
from tools.sync import apply_patches as ap  # noqa: E402
from tools.sync import gen_lock  # noqa: E402
from tools.sync import gen_provenance as gp  # noqa: E402
from tools.sync import upstream_watch as uw  # noqa: E402


def conflict_drill() -> dict:
    """A stale-context patch must be refused without touching the tree."""
    original = "int value() {\n  return 1;\n}\n"
    stale_hunk = (
        "diff --git a/value.cc b/value.cc\n"
        "--- a/value.cc\n"
        "+++ b/value.cc\n"
        "@@ -1,3 +1,3 @@\n"
        " int value() {\n"
        "-  return 2;\n"
        "+  return 3;\n"
        " }\n"
    )
    changed = "int value() {\n  return 9;\n}\n"
    with tempfile.TemporaryDirectory(prefix="chromorph-conflict-drill-") as tmp:
        src = Path(tmp) / "src"
        src.mkdir()
        target = src / "value.cc"
        target.write_text(changed, encoding="utf-8", newline="\n")
        patch_file = Path(tmp) / "stale.patch"
        patch_file.write_text(stale_hunk, encoding="utf-8", newline="\n")
        saved = ap.SRC
        ap.SRC = src
        try:
            before = target.read_bytes()
            probe = ap.probe({"patch": "stale.patch"}, patch_file)
            applied = ap.apply_one({"patch": "stale.patch"}, patch_file)
            after = target.read_bytes()
        finally:
            ap.SRC = saved
    ok = (probe["status"] == "conflict"
          and applied["status"] == "failed"
          and before == after)
    return {
        "name": "patch-context-conflict",
        "ok": ok,
        "probe_status": probe["status"],
        "apply_status": applied["status"],
        "tree_unchanged": before == after,
        "detail": "a conflicting hunk is rejected and the file is untouched",
    }


def update_drill() -> dict:
    """Resolve live upstreams and run the lock consistency checks."""
    lock = cc.load_lock()
    chromium = uw.fetch_chromium_stable()
    thorium_commit = uw.fetch_branch_commit(
        lock["upstreams"]["thorium"]["url"],
        lock["upstreams"]["thorium"].get("branch", "main"))
    pinned_tag = lock["upstreams"]["chromium"]["tag"]
    release_commit = gen_lock.resolve_tag(
        lock["upstreams"]["chromium"]["url"], chromium["version"])
    milestone = gen_lock.milestone_of(chromium["version"])
    ok = (release_commit == chromium.get("revision")
          and milestone >= gen_lock.milestone_of(pinned_tag)
          and bool(thorium_commit))
    return {
        "name": "upstream-update-candidate",
        "ok": ok,
        "pinned_chromium": pinned_tag,
        "candidate_chromium": chromium["version"],
        "candidate_chromium_commit": release_commit,
        "candidate_thorium_commit": thorium_commit,
        "milestone": milestone,
        "wrote_lock": False,
        "detail": "candidate resolves and passes gen_lock's milestone check; "
                  "upstream.lock is not modified",
    }


def provenance_drill() -> dict:
    manifest = gp.build_manifest()
    text = json.dumps(manifest, indent=2, sort_keys=True) + "\n"
    committed = gp.OUTPUT.read_text(encoding="utf-8") if gp.OUTPUT.is_file() else ""
    return {
        "name": "provenance-regeneration",
        "ok": committed == text,
        "components": len(manifest["components"]),
        "upstream_files": sum(len(c["upstream"]) for c in manifest["components"]),
        "detail": "in-memory regeneration matches the committed manifest",
    }


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", type=Path,
                        default=cc.ARTIFACTS_DIR / "upstream-sync-drills.json")
    args = parser.parse_args(argv)
    drills = []
    for func in (conflict_drill, update_drill, provenance_drill):
        try:
            result = func()
        except (cc.CemError, OSError, ValueError) as exc:
            result = {"name": func.__name__, "ok": False, "error": str(exc)}
        drills.append(result)
        (cc.ok if result["ok"] else cc.error)(
            f"{result['name']}: {'PASS' if result['ok'] else 'FAIL'}")
    report = {
        "schema_version": 1,
        "generated_by": "tools/sync/run_sync_drills.py",
        "results": drills,
        "ok": all(item["ok"] for item in drills),
    }
    args.json.parent.mkdir(parents=True, exist_ok=True)
    cc.write_text(args.json, json.dumps(report, indent=2, sort_keys=True) + "\n")
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
