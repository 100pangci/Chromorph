# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Read-only proof that a build tree is the declared upstream + patch stack.

No build entry may edit an upstream file. The only mutation path is
``tools/sync/apply_patches.py``; every build verifies its required stack first
and refuses to compile an undeclared tree.
"""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.sync import apply_patches  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402


def verify_applied(stack: str) -> None:
    """Raise CemError unless every patch in ``stack`` is applied."""
    if apply_patches.cmd_verify_applied(stack) != 0:
        raise cc.CemError(
            f"refusing to build: the Chromium checkout is not the declared "
            f"tree (stack {stack}). Apply it with tools/sync/apply_patches.py."
        )


def chromium_commit(source: Path) -> str:
    return cc.run(["git", "-C", str(source), "rev-parse", "HEAD"],
                  quiet=True).stdout.strip()


def verify_chromium_pin(source: Path) -> None:
    """The checkout must be exactly the commit pinned in upstream.lock."""
    expected = cc.load_lock()["upstreams"]["chromium"]["commit"]
    actual = chromium_commit(source)
    if actual != expected:
        raise cc.CemError(
            f"Chromium commit {actual} does not match upstream.lock ({expected})"
        )
