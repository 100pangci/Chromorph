# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Write the vendored patch manifest (paths + sha256) for integrity checks."""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

VENDOR = cc.PATCHES_DIR / "vendor"


def main() -> int:
    files = []
    for path in sorted(VENDOR.rglob("*")):
        if not path.is_file():
            continue
        if path.name in ("MANIFEST.json", "series.txt"):
            continue
        files.append({
            "path": cc.rel(path),
            "sha256": cc.sha256_file(path),
            "size": path.stat().st_size,
        })
    manifest = {
        "generated_at": cc.timestamp(),
        "root": cc.rel(VENDOR),
        "files": files,
    }
    cc.save_json(VENDOR / "MANIFEST.json", manifest)
    cc.ok(f"wrote {len(files)} entries to patches/vendor/MANIFEST.json")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
