#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Read-only upstream watch: compare the lock with live upstream state.

It never modifies the lock, patches or the checkout. The daily workflow uses
the JSON report for the job summary and, when there is drift, to open one
issue. Keeping the heavy sync and build out of this job is deliberate: a
watch failure must not be able to touch main.

    python tools/sync/upstream_watch.py
    python tools/sync/upstream_watch.py --json artifacts/upstream-watch.json
    python tools/sync/upstream_watch.py --fail-on-drift
"""

from __future__ import annotations

import argparse
import json
import sys
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

DASH_URL = ("https://chromiumdash.appspot.com/fetch_releases"
            "?platform=Android&channel=Stable&num=1")
USER_AGENT = "Chromorph-upstream-watch/1.0"


def fetch_chromium_stable(timeout: float = 30.0) -> dict:
    request = urllib.request.Request(DASH_URL, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        payload = json.loads(response.read().decode("utf-8"))
    if not isinstance(payload, list) or not payload:
        raise cc.CemError("chromiumdash returned no stable release")
    release = payload[0]
    return {
        "version": release.get("version"),
        "milestone": release.get("milestone"),
        "revision": (release.get("hashes") or {}).get("chromium"),
        "main_branch_position": release.get("chromium_main_branch_position"),
        "channel": release.get("channel"),
    }


def fetch_branch_commit(url: str, branch: str,
                        timeout: float = 60.0) -> str:
    proc = cc.run(["git", "ls-remote", url, f"refs/heads/{branch}"],
                  timeout=timeout, quiet=True, check=False)
    if proc.returncode != 0 or not proc.stdout.strip():
        raise cc.CemError(f"cannot resolve {branch} of {url}")
    return proc.stdout.split()[0]


def compare(lock: dict, chromium: dict, thorium_commit: str) -> dict:
    pinned_chromium = lock["upstreams"]["chromium"]
    pinned_thorium = lock["upstreams"]["thorium"]
    chromium_drift = bool(
        chromium.get("version") != pinned_chromium.get("tag")
        or (chromium.get("revision")
            and chromium["revision"] != pinned_chromium.get("commit")))
    thorium_drift = thorium_commit != pinned_thorium.get("commit")
    milestone_changed = (chromium.get("milestone") is not None
                         and chromium["milestone"]
                         != lock["host_target"].get("milestone"))
    return {
        "chromium": chromium_drift,
        "thorium": thorium_drift,
        "milestone_changed": milestone_changed,
    }


def build_report() -> dict:
    lock = cc.load_lock()
    chromium = fetch_chromium_stable()
    thorium_commit = fetch_branch_commit(
        lock["upstreams"]["thorium"]["url"],
        lock["upstreams"]["thorium"].get("branch", "main"))
    drift = compare(lock, chromium, thorium_commit)
    return {
        "schema_version": 1,
        "generated_by": "tools/sync/upstream_watch.py",
        "pinned": {
            "chromium_tag": lock["upstreams"]["chromium"].get("tag"),
            "chromium_commit": lock["upstreams"]["chromium"].get("commit"),
            "thorium_commit": lock["upstreams"]["thorium"].get("commit"),
        },
        "latest": {
            "chromium": chromium,
            "thorium": {"branch": lock["upstreams"]["thorium"].get("branch"),
                        "commit": thorium_commit},
        },
        "drift": drift,
        "status": "drift" if any(drift.values()) else "current",
    }


def markdown(report: dict) -> str:
    pinned = report["pinned"]
    latest = report["latest"]
    chromium = latest["chromium"]
    thorium = latest["thorium"]
    rows = [
        "## Upstream watch",
        "",
        "| Upstream | Pinned | Latest | State |",
        "| --- | --- | --- | --- |",
        (f"| Chromium Android stable | {pinned['chromium_tag']} "
         f"`{pinned['chromium_commit'][:12]}` | {chromium.get('version')} "
         f"`{(chromium.get('revision') or '')[:12]}` | "
         f"{'DRIFT' if report['drift']['chromium'] else 'current'} |"),
        (f"| Thorium main | `{pinned['thorium_commit'][:12]}` | "
         f"`{thorium['commit'][:12]}` | "
         f"{'DRIFT' if report['drift']['thorium'] else 'current'} |"),
        "",
    ]
    if report["drift"]["milestone_changed"]:
        rows.append("Milestone changed. An upstream update must go through "
                    "`upstream-sync.yml`; it is never applied directly to main.")
        rows.append("")
    if report["status"] == "current":
        rows.append("No upstream drift.")
    return "\n".join(rows)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", type=Path,
                        help="write the machine-readable report")
    parser.add_argument("--github-summary", action="store_true",
                        help="print a Markdown job summary")
    parser.add_argument("--fail-on-drift", action="store_true",
                        help="exit 1 when upstream moved")
    args = parser.parse_args(argv)
    try:
        report = build_report()
    except (cc.CemError, OSError, ValueError) as exc:
        cc.error(f"upstream watch failed: {exc}")
        return 2
    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        cc.write_text(args.json,
                      json.dumps(report, indent=2, sort_keys=True) + "\n")
    if args.github_summary:
        print(markdown(report))
    else:
        cc.ok(f"chromium={report['latest']['chromium'].get('version')} "
              f"thorium={report['latest']['thorium']['commit'][:12]} "
              f"status={report['status']}")
    if args.fail_on_drift and report["status"] == "drift":
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
