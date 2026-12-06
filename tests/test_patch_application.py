# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Integration test: apply real Thorium patch hunks to real Chromium files.

This is the only way to prove the patch stack is valid without a 120 GiB
checkout. It fetches a handful of files at the pinned Chromium revision, then
runs the actual apply_patches.py code path (probe, apply, revert) against them.

Network is required. The test skips (does not fail) when offline.

    python tests/test_patch_application.py
    python tests/test_patch_application.py --verbose
"""

from __future__ import annotations

import argparse
import base64
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO_ROOT))

from tools.lib import cem_common as cc  # noqa: E402
from tools.sync import apply_patches as ap  # noqa: E402

GITILES = "https://chromium.googlesource.com/chromium/src/+/{commit}/{path}?format=TEXT"

# (patch file, upstream path it edits, expected inserted token)
CASES = [
    (
        "patches/vendor/thorium/android-extensions-support.patch",
        "extensions/buildflags/buildflags.gni",
        "enable_desktop_android_extensions_thorium",
    ),
    (
        "patches/vendor/thorium/android-extensions-support.patch",
        "build/config/chrome_build.gni",
        "is_desktop_android_thorium",
    ),
]


def fetch(commit: str, path: str) -> bytes | None:
    try:
        url = GITILES.format(commit=commit, path=path)
        return base64.b64decode(urllib.request.urlopen(url, timeout=60).read())
    except Exception as exc:
        cc.warn(f"fetch failed for {path}: {exc}")
        return None


def extract_hunk(patch_text: str, path: str) -> str | None:
    marker = f"diff --git a/{path} b/{path}"
    for chunk in patch_text.split("diff --git "):
        if chunk.startswith(f"a/{path} b/{path}"):
            return "diff --git " + chunk
    return None


PASS, FAIL, SKIP = "pass", "fail", "skip"


def run_case(root: Path, patch_file: str, upstream_path: str, token: str,
             *, allow_offline: bool = False) -> str:
    commit = cc.load_lock()["upstreams"]["chromium"]["commit"]
    original = fetch(commit, upstream_path)
    if original is None:
        # Failing to fetch means the test did not run. Treating that as a pass
        # is exactly the "green build, zero coverage" failure this suite exists
        # to avoid. A network failure is not a code defect either, so it is
        # reported as SKIP -- a distinct outcome the runner surfaces separately
        # and that --strict (or --offline-skip's inverse) can turn into FAIL.
        if allow_offline:
            cc.warn(f"SKIP {upstream_path}: cannot fetch (offline)")
            return SKIP
        cc.error(f"{upstream_path}: cannot fetch the pinned file; test did not run")
        return FAIL

    src = root / "src"
    src.mkdir(parents=True, exist_ok=True)
    target = src / upstream_path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(original)

    subprocess.run(["git", "init", "-q"], cwd=src, check=True)
    subprocess.run(["git", "add", "-A"], cwd=src, check=True,
                   capture_output=True)
    subprocess.run(["git", "-c", "user.email=t@t", "-c", "user.name=t",
                    "commit", "-qm", "base"], cwd=src, check=True,
                   capture_output=True)

    patch_text = (REPO_ROOT / patch_file).read_text(encoding="utf-8", errors="replace")
    hunk = extract_hunk(patch_text, upstream_path)
    if hunk is None:
        cc.error(f"{upstream_path}: hunk not present in {patch_file}")
        return FAIL
    hunk_file = root / "one.patch"
    # newline="\n" is not optional. On Windows, write_text defaults to
    # os.linesep translation, so every context and added line in the patch
    # gained a CR. GNU patch tolerates that (fuzz), git apply does not:
    # `git apply --check` errors with "patch does not apply" on a file whose
    # context is byte-identical. CI has no patch.exe, so the Windows runner
    # fell back to git apply and the test failed there while passing locally.
    hunk_file.write_text(hunk, encoding="utf-8", newline="\n")

    saved_src = ap.SRC
    ap.SRC = src
    try:
        entry = {"patch": "one.patch"}
        probe = ap.probe(entry, hunk_file)
        if probe["status"] not in ("clean", "already-applied"):
            cc.error(f"{upstream_path}: probe={probe['status']} {probe.get('stderr','')[:300]}")
            return FAIL
        applied = ap.apply_one(entry, hunk_file)
        if applied["status"] != "applied":
            cc.error(f"{upstream_path}: apply={applied['status']}")
            return FAIL
        mutated = target.read_text(encoding="utf-8")
        if token not in mutated:
            cc.error(f"{upstream_path}: applied but token {token!r} absent")
            return FAIL
        reverted = ap.apply_one(entry, hunk_file, reverse=True)
        if reverted["status"] != "reverted":
            cc.error(f"{upstream_path}: revert={reverted['status']}")
            return FAIL
        if target.read_bytes() != original:
            cc.error(f"{upstream_path}: revert did not restore original bytes")
            return FAIL
        cc.ok(f"{upstream_path}: probe/apply/revert ok (tool={applied['tool']})")
        return PASS
    finally:
        ap.SRC = saved_src


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Patch application integration test")
    parser.add_argument("--verbose", action="store_true")
    parser.add_argument("--offline-skip", action="store_true",
                        help="count a failed fetch as a skip instead of a failure")
    parser.add_argument("--strict", action="store_true",
                        help="fail when a case could not run (offline)")
    args = parser.parse_args(argv)

    # Default is lenient: a network failure is reported as SKIP with a reason,
    # not as a code failure. --strict flips that. This used to be a bool return
    # tested with `if not run_case(...)`, which was always false for the string
    # results and made an offline run print "2/2 passed". Compare the tri-state
    # explicitly here so that can never recur.
    allow_offline = not args.strict
    passed = failures = skips = 0
    with tempfile.TemporaryDirectory(prefix="cem-patch-test-") as tmp:
        root = Path(tmp)
        for i, (patch_file, upstream_path, token) in enumerate(CASES):
            case_root = root / f"case{i}"
            case_root.mkdir()
            try:
                outcome = run_case(case_root, patch_file, upstream_path, token,
                                   allow_offline=allow_offline)
            except Exception as exc:
                cc.error(f"{upstream_path}: {exc}")
                outcome = FAIL
            if outcome == PASS:
                passed += 1
            elif outcome == SKIP:
                skips += 1
            else:
                failures += 1

    total = len(CASES)
    summary = f"\n{passed}/{total} patch cases passed"
    if skips:
        summary += f", {skips} skipped (offline)"
    if failures:
        summary += f", {failures} failed"
    print(summary)
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
