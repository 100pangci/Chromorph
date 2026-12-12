#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Validate an upstream update against the declared patch stacks.

This is the decision step of ``upstream-sync.yml``. It never checks out or
mutates the Chromium tree: the workflow checks out the candidate commit first,
then this tool resolves the candidate lock, probes every declared stack, and
optionally writes the lock and stack pins on a PR branch. A conflict leaves
``upstream.lock`` untouched and exits non-zero so no PR is created.

    python tools/sync/upstream_sync.py --chromium-tag 160.0.8195.35
    python tools/sync/upstream_sync.py --chromium-tag ... --write-lock
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402
from tools.sync import apply_patches as ap  # noqa: E402
from tools.sync import gen_lock  # noqa: E402

SRC = cc.UPSTREAM_DIR / "chromium" / "src"
STACKS = ("chromorph-production", "chromorph-engine-build", "chromorph-legacy")
OK_STATUSES = {"clean", "already-applied", "needs-predecessor", "skipped"}


def later_removed(stack: dict, index: int) -> dict[str, set[str]]:
    merged: dict[str, set[str]] = {}
    for entry in stack["patches"][index + 1:]:
        path = ap.resolve_entry_path(entry, stack)
        if not path.exists():
            continue
        for name, lines in ap.patch_removed_lines(path).items():
            merged.setdefault(name, set()).update(lines)
    return merged


def probe_stack(name: str) -> dict:
    stack = ap.load_stack(name)
    results = []
    earlier: set[str] = set()
    saved = ap.SRC
    ap.SRC = SRC
    try:
        for index, entry in enumerate(stack["patches"]):
            if entry.get("condition") and not cc.patch_condition_enabled(
                    entry["condition"], stack.get("conditions", {})):
                results.append({"patch": entry["patch"], "status": "skipped"})
                continue
            path = ap.resolve_entry_path(entry, stack)
            result = ap.probe(entry, path, earlier,
                              later_removed(stack, index))
            results.append(result)
            earlier |= set(ap.patch_target_files(path))
    finally:
        ap.SRC = saved
    conflicts = [r for r in results if r["status"] not in OK_STATUSES]
    return {
        "stack": name,
        "patches": len(results),
        "conflicts": conflicts,
        "ready": not conflicts,
        "results": results,
    }


def update_stack_pins(candidate: dict) -> None:
    chromium = candidate["upstreams"]["chromium"]
    thorium = candidate["upstreams"]["thorium"]
    for manifest in sorted(cc.PATCHES_DIR.rglob("*.stack.json")):
        data = cc.load_json(manifest)
        changed = False
        for key, value in (("chromium_tag", chromium.get("tag")),
                           ("chromium_commit", chromium.get("commit")),
                           ("thorium_commit", thorium.get("commit"))):
            if data.get(key) != value:
                data[key] = value
                changed = True
        if changed:
            cc.save_json(manifest, data)
            cc.ok(f"updated pins in {cc.rel(manifest)}")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium-tag", required=True)
    parser.add_argument("--thorium-branch", default="main")
    parser.add_argument("--vanadium-tag", default=None)
    parser.add_argument("--write-lock", action="store_true",
                        help="write upstream.lock and stack pins after a clean probe")
    parser.add_argument("--json", type=Path,
                        default=cc.ARTIFACTS_DIR / "upstream-sync.json")
    args = parser.parse_args(argv)
    base = cc.load_lock()
    try:
        candidate = gen_lock.build_lock(
            argparse.Namespace(
                chromium_tag=args.chromium_tag,
                thorium=args.thorium_branch,
                titanium=base["upstreams"]["titanium"].get("branch", "main"),
                vanadium_tag=(args.vanadium_tag
                              or base["upstreams"]["vanadium"]["tag"]),
            ),
            base,
        )
    except cc.CemError as exc:
        cc.error(f"candidate lock rejected: {exc}")
        return 1

    head = cc.git_head(SRC) if (SRC / ".git").exists() else None
    expected = candidate["upstreams"]["chromium"]["commit"]
    if head != expected:
        report = {
            "schema_version": 1,
            "candidate": {"chromium": candidate["upstreams"]["chromium"],
                          "thorium": candidate["upstreams"]["thorium"]},
            "checkout": {"path": cc.rel(SRC), "head": head, "expected": expected},
            "ok": False,
            "error": "checkout is not at the candidate Chromium commit",
        }
        cc.write_text(args.json,
                      json.dumps(report, indent=2, sort_keys=True) + "\n")
        cc.error(report["error"])
        return 1

    stacks = [probe_stack(name) for name in STACKS]
    ok = all(stack["ready"] for stack in stacks)
    report = {
        "schema_version": 1,
        "generated_by": "tools/sync/upstream_sync.py",
        "candidate": {
            "chromium_tag": candidate["upstreams"]["chromium"].get("tag"),
            "chromium_commit": expected,
            "thorium_commit": candidate["upstreams"]["thorium"].get("commit"),
        },
        "checkout": {"path": cc.rel(SRC), "head": head},
        "stacks": stacks,
        "ok": ok,
        "wrote_lock": False,
    }
    args.json.parent.mkdir(parents=True, exist_ok=True)
    cc.write_text(args.json, json.dumps(report, indent=2, sort_keys=True) + "\n")
    if not ok:
        for stack in stacks:
            for conflict in stack["conflicts"]:
                cc.error(f"{stack['stack']}: {conflict['patch']} -> "
                         f"{conflict['status']}")
        cc.error("upstream update blocked by patch conflicts; lock not written")
        return 1
    if args.write_lock:
        cc.save_json(cc.LOCK_PATH, candidate)
        update_stack_pins(candidate)
        report["wrote_lock"] = True
        cc.write_text(args.json,
                      json.dumps(report, indent=2, sort_keys=True) + "\n")
        cc.ok(f"wrote {cc.rel(cc.LOCK_PATH)} and stack pins")
    cc.ok(f"all {len(STACKS)} stacks probe clean at "
          f"{candidate['upstreams']['chromium'].get('tag')}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
