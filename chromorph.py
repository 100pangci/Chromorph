#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Chromorph unified CLI.

The entry points named in the project plan:

    sync-upstream      fetch/refresh every pinned upstream
    update-upstream    move the pins forward and regenerate the lock
    apply-patches      apply a patch stack to the Chromium tree
    verify-upstream    integrity gate (pins, digests, licenses)
    build-engine       configure/build the native engine (Linux host required)
    build-module       build the LSPosed module APK (works on Windows)
    test-integration   run the host-independent test suite

Prebuilt artifact management (docs/ARTIFACTS.md):

    sync-artifacts     download the files pinned in artifacts.lock
    verify-artifacts   verify digests/signer/build-id/version grade
    extract-artifacts  extract so/dex/disasm from a pinned APK
    compare-artifacts  run pinned binary comparisons
    update-artifacts   discover releases and propose lock updates
    binary-diff        diff two Android Chrome builds (J/N table, ELF)

Every subcommand reaps Java processes before returning.
"""

from __future__ import annotations

import argparse
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(REPO_ROOT))

from tools.build import jrun  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402


def _run_tool(script: str, *args: str) -> int:
    cmd = [sys.executable, str(REPO_ROOT / script), *args]
    proc = subprocess.run(cmd)
    return proc.returncode


def cmd_sync_upstream(args) -> int:
    return _run_tool("tools/sync/sync_upstream.py", "--all", *args.extra)


def cmd_update_upstream(args) -> int:
    return _run_tool("tools/sync/gen_lock.py", *args.extra)


def cmd_apply_patches(args) -> int:
    return _run_tool("tools/sync/apply_patches.py", *args.extra)


def cmd_verify_upstream(args) -> int:
    return _run_tool("tools/sync/verify_upstream.py", *args.extra)


def cmd_build_engine(args) -> int:
    return _run_tool("tools/build/build_engine.py", *args.extra)


def cmd_build_module(args) -> int:
    return _run_tool("tools/build/build_module.py", *args.extra)


def cmd_test_integration(args) -> int:
    return _run_tool("tests/run_tests.py", *args.extra)


def cmd_sync_artifacts(args) -> int:
    return _run_tool("tools/sync/sync_artifacts.py", *args.extra)


def cmd_verify_artifacts(args) -> int:
    return _run_tool("tools/sync/verify_artifacts.py", *args.extra)


def cmd_extract_artifacts(args) -> int:
    return _run_tool("tools/sync/extract_artifacts.py", *args.extra)


def cmd_compare_artifacts(args) -> int:
    return _run_tool("tools/sync/compare_artifacts.py", *args.extra)


def cmd_update_artifacts(args) -> int:
    return _run_tool("tools/sync/update_artifacts.py", *args.extra)


def cmd_binary_diff(args) -> int:
    return _run_tool("tools/analysis/binary_diff.py", *args.extra)


def cmd_status(args) -> int:
    rc = _run_tool("tools/sync/verify_upstream.py")
    print()
    _run_tool("tools/sync/sync_upstream.py", "--status")
    return rc


COMMANDS = {
    "sync-upstream": (cmd_sync_upstream, "fetch all pinned upstreams"),
    "update-upstream": (cmd_update_upstream, "advance pins and regenerate upstream.lock"),
    "apply-patches": (cmd_apply_patches, "apply/verify a patch stack"),
    "verify-upstream": (cmd_verify_upstream, "integrity gate"),
    "build-engine": (cmd_build_engine, "build the native engine (Linux host)"),
    "build-module": (cmd_build_module, "build the LSPosed module APK"),
    "test-integration": (cmd_test_integration, "run tests"),
    "sync-artifacts": (cmd_sync_artifacts, "download pinned prebuilt artifacts"),
    "verify-artifacts": (cmd_verify_artifacts, "verify artifact digests and measure facts"),
    "extract-artifacts": (cmd_extract_artifacts, "extract so/dex/disasm from a pinned APK"),
    "compare-artifacts": (cmd_compare_artifacts, "run pinned binary comparisons"),
    "update-artifacts": (cmd_update_artifacts, "discover/receive new upstream artifacts"),
    "binary-diff": (cmd_binary_diff, "diff two Android Chrome builds"),
    "status": (cmd_status, "show lock + pin status"),
}


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        prog="chromorph",
        description="Chromorph - native extension transplant for official Chrome",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="\n".join(f"  {name:<18} {desc}" for name, (_, desc) in COMMANDS.items()),
    )
    parser.add_argument("command", choices=sorted(COMMANDS))
    parser.add_argument("extra", nargs=argparse.REMAINDER,
                        help="arguments forwarded to the underlying tool")
    args = parser.parse_args(argv)

    func = COMMANDS[args.command][0]
    try:
        return func(args)
    finally:
        jrun.sweep_orphans(quiet=True)


if __name__ == "__main__":
    raise SystemExit(main())
