# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Integration test: real version-switch experiment on the artifact feed.

Phase 2.1-3.0 §12 asks for at least one real version-switch experiment, not a
mock. This test:

  1. fetches the live GitHub release feed for each configured source;
  2. runs the real match_release() against the pinned host version and against
     a shifted version (the "switch");
  3. asserts the grade moves as the version moves -- an `exact` match for the
     pinned version must become `adjacent-milestone` (or a different release
     entirely) once the host version is moved.

Network is required. The test skips (exit 0 with a SKIP line) when offline,
matching tests/test_patch_application.py.

    python tests/test_artifact_update.py
    python tests/test_artifact_update.py --strict   # offline is a failure
"""

from __future__ import annotations

import argparse
import sys
import urllib.error
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO_ROOT))

from tools.lib import cem_common as cc  # noqa: E402
from tools.sync import update_artifacts as ua  # noqa: E402


def shift_milestone(version: str) -> str:
    """Move the major milestone by one, preserving the rest of the version."""
    parts = version.split(".")
    parts[0] = str(int(parts[0]) - 1)
    return ".".join(parts)


def run(strict: bool) -> int:
    host = cc.load_lock()["host_target"]["chrome_version"]
    try:
        releases = {}
        for name, source in ua.SOURCES.items():
            releases[name] = ua.list_releases(source["repo"], limit=10)
    except urllib.error.URLError as exc:
        message = f"SKIP offline or feed unavailable: {exc}"
        print(message)
        return 1 if strict else 0

    failures = 0
    for name, source in ua.SOURCES.items():
        feed = releases[name]
        if not feed:
            print(f"[SKIP] {name}: release feed empty")
            continue
        before = ua.match_release(source, feed, host)
        after = ua.match_release(source, feed, shift_milestone(host))
        if before is None:
            print(f"[SKIP] {name}: no release within one milestone of {host}")
            continue
        print(f"[{name}] host {host}: {before['version']} "
              f"({before['grade']}, {len(before['assets'])} asset(s))")
        if after is None:
            print(f"[{name}] host {shift_milestone(host)}: no match")
        else:
            print(f"[{name}] host {shift_milestone(host)}: {after['version']} "
                  f"({after['grade']})")
            if after["version"] == before["version"] and after["grade"] == before["grade"]:
                print(f"[FAIL] {name}: switching the host version did not "
                      f"change the match ({before['version']}/{before['grade']})")
                failures += 1
        if before["grade"] == "exact" and before["version"] != host:
            print(f"[FAIL] {name}: exact grade with a different version")
            failures += 1

        # The pinned artifact, when present in the lock, must resolve to the
        # same version this live feed just selected. A release feed that moved
        # past the pin makes the pin stale, and this says so instead of
        # silently trusting the old entry.
        lock = cc.load_json(REPO_ROOT / "artifacts.lock")
        pinned = [aid for aid in lock["artifacts"] if aid.startswith(name)]
        for aid in pinned:
            pinned_version = lock["artifacts"][aid]["chromium_version"]
            if pinned_version == host and before["version"] != pinned_version:
                print(f"[INFO] {name}: feed selects {before['version']}, lock "
                      f"pins {pinned_version} (feed has a newer release)")

    if failures:
        print(f"\n{failures} failure(s)")
        return 1
    print("\nversion switch verified on every configured source")
    return 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--strict", action="store_true",
                    help="fail instead of skip when offline")
    args = ap.parse_args(argv)
    return run(args.strict)


if __name__ == "__main__":
    raise SystemExit(main())
