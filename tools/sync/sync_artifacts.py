# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Download the prebuilt artifacts pinned in artifacts.lock.

    python tools/sync/sync_artifacts.py                 # everything
    python tools/sync/sync_artifacts.py --only titanium-158.0.8127.107
    python tools/sync/sync_artifacts.py --check         # exit 1 if anything missing
    python tools/sync/sync_artifacts.py --status

Downloads are resumable (`.part` + Range), digest-checked when the lock pins a
sha256, and never re-fetched when the local file already matches. Nothing is
committed: the cache lives under artifacts/prebuilt/, which is git-ignored.
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import artifacts_lib as al  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402


def select(lock: dict, only: list[str], kinds: list[str]) -> list[tuple[str, dict]]:
    items = []
    for artifact_id, spec in lock["artifacts"].items():
        if only and artifact_id not in only:
            continue
        items.append((artifact_id, spec))
    if only:
        known = set(lock["artifacts"])
        for requested in only:
            if requested not in known:
                raise cc.CemError(f"unknown artifact id {requested!r}; "
                                  f"known: {', '.join(sorted(known))}")
    return items


def download_artifact(artifact_id: str, spec: dict) -> dict:
    cc.info(f"[{artifact_id}] {spec.get('project', '')} "
            f"{spec.get('chromium_version', '')}")
    results = {}
    meta = al.load_meta(artifact_id)
    meta.update({
        "artifact_id": artifact_id,
        "upstream": spec.get("upstream"),
        "release_url": spec.get("release_url"),
        "chromium_version": spec.get("chromium_version"),
        "abi": spec.get("abi"),
        "synced_at": cc.timestamp(),
    })
    meta.setdefault("files", {})
    for entry in al.file_entries(spec):
        if entry.get("kind") == "metadata":
            # Metadata files are tiny and usually produced locally; skip
            # silent network calls unless a URL is recorded.
            if not entry.get("url"):
                continue
        dest = al.local_path(artifact_id, entry)
        record = al.download(entry["url"], dest,
                             expected_sha256=entry.get("sha256"),
                             resume=True)
        if entry.get("sha256") and record["sha256"] != entry["sha256"]:
            raise cc.CemError(f"{artifact_id}:{entry['path']} digest mismatch")
        meta["files"][entry["path"]] = {
            "sha256": record["sha256"],
            "size": record["size"],
            "url": entry["url"],
            "kind": entry.get("kind", "?"),
            "downloaded_at": cc.timestamp(),
        }
        results[entry["path"]] = record
    al.save_meta(artifact_id, meta)
    return results


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--only", action="append", default=[],
                    help="artifact id (repeatable)")
    ap.add_argument("--check", action="store_true",
                    help="verify presence and digests; no network access")
    ap.add_argument("--status", action="store_true", help="list cached artifacts")
    args = ap.parse_args(argv)

    lock = al.load_lock()
    items = select(lock, args.only, [])

    if args.status:
        for artifact_id, spec in items:
            present = 0
            total = 0
            for entry in al.file_entries(spec):
                total += 1
                path = al.local_path(artifact_id, entry)
                if path.exists():
                    present += 1
            state = "complete" if present == total else (
                "partial" if present else "missing")
            print(f"{artifact_id:<40} {state:<10} {present}/{total} files")
        return 0

    if args.check:
        problems = []
        for artifact_id, spec in items:
            for entry in al.file_entries(spec):
                path = al.local_path(artifact_id, entry)
                if not path.exists():
                    problems.append(f"{artifact_id}:{entry['path']} missing")
                    continue
                if entry.get("sha256"):
                    actual = al.sha256_file(path)
                    if actual != entry["sha256"]:
                        problems.append(
                            f"{artifact_id}:{entry['path']} digest {actual} "
                            f"!= lock {entry['sha256']}")
        if problems:
            for p in problems:
                cc.error(p)
            return 1
        cc.ok(f"{len(items)} artifact(s) present and digest-clean")
        return 0

    for artifact_id, spec in items:
        download_artifact(artifact_id, spec)
    cc.ok("artifacts synced")
    return 0


if __name__ == "__main__":
    sys.exit(main())
