# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Verify the archived reference-runtime bootstrap (legacy, read-only).

The bootstrap used to be injected by rewriting upstream Java and GN files. It
is now the explicit patch
``patches/chromorph/legacy/0001-reference-runtime-bootstrap.patch`` in the
``chromorph-legacy`` stack. The reference runtime (org.cem.reference) is a
Phase 7 acceptance artifact, never a production dependency.

    python tools/build/apply_reference_runtime_patch.py --check
    python tools/build/apply_reference_runtime_patch.py           # refuse
    python tools/build/apply_reference_runtime_patch.py --revert  # refuse
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.build.patch_state import verify_applied  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

LEGACY_STACK = "chromorph-legacy"


def apply(check_only: bool = False) -> int:
    if not check_only:
        cc.error(
            "apply_reference_runtime_patch.py no longer edits upstream "
            "sources. Apply the declared stack instead:\n"
            f"  python tools/sync/apply_patches.py --apply --stack {LEGACY_STACK}"
        )
        return 1
    try:
        verify_applied(LEGACY_STACK)
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    cc.ok("reference-runtime bootstrap is applied (declared patch)")
    return 0


def revert() -> int:
    cc.error(
        "Reverting is done through the declared patch stack:\n"
        f"  python tools/sync/apply_patches.py --revert --stack {LEGACY_STACK}"
    )
    return 1


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--revert", action="store_true")
    args = parser.parse_args(argv)
    try:
        if args.revert:
            return revert()
        return apply(check_only=args.check)
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
