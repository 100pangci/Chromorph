# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Verify the archived EngineHost integration (legacy, read-only).

The EngineHost edits used to be applied by rewriting upstream files in place.
They are now explicit, reversible patches in
``patches/chromorph/legacy/0002-enginehost-integration.patch`` and belong to the
``chromorph-legacy`` stack. This module keeps the historical entry point so old
runbooks fail honestly instead of silently mutating the checkout.

The production runtime is the service-only extension APK; it does not use this
stack.

    python tools/build/apply_enginehost_patch.py --check   # verify applied
    python tools/build/apply_enginehost_patch.py           # refuse to mutate
    python tools/build/apply_enginehost_patch.py --revert  # refuse to mutate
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
    """Check-only compatibility entry point."""
    if not check_only:
        cc.error(
            "apply_enginehost_patch.py no longer edits upstream sources. "
            f"Apply the declared stack instead:\n"
            f"  python tools/sync/apply_patches.py --apply --stack {LEGACY_STACK}"
        )
        return 1
    try:
        verify_applied(LEGACY_STACK)
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    cc.ok("engine-host integration is applied (declared patch)")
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
