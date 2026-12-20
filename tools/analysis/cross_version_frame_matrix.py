#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Produce an offline frame-discovery matrix for signed Chrome APK sets.

Each directory is treated as one installed split set.  The scanner reads the
same DEX files that the Loader reads at runtime and records both stable method
names and the shape-paired fallback used by ``HostFrameQuery``.  The report is
evidence only.  A shape match still requires the runtime self-identity and
reverse GlobalRenderFrameHostId checks before a frame is used.

    python tools/analysis/cross_version_frame_matrix.py \
        --apk-dir artifacts/chrome-157-arm64 \
        --apk-dir artifacts/chrome-apks \
        --out artifacts/official-chrome-phase97-cross-version-discovery.json
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))

from tools.analysis import host_artifacts  # noqa: E402
from tools.build import build_module, jrun  # noqa: E402


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk-dir", type=Path, action="append", required=True,
                        help="directory containing base.apk and installed splits")
    parser.add_argument("--abi", default="arm64-v8a")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args(argv)

    for folder in args.apk_dir:
        if not folder.is_dir() or not (folder / "base.apk").is_file():
            parser.error(f"{folder} must contain base.apk")

    rows = []
    try:
        with tempfile.TemporaryDirectory(prefix="cem-frame-matrix-") as tmp:
            scan = host_artifacts.compile_scan(Path(tmp))
            tc = build_module.Toolchain()
            for folder in args.apk_dir:
                rows.append(host_artifacts.inspect_set(folder, tc, scan, args.abi))
    finally:
        jrun.sweep_orphans(quiet=True)

    # Keep the runtime decision explicit in the machine-readable evidence.
    for row in rows:
        discovery = row["discovery"]
        discovery["runtime_identity_validation"] = (
            "required for every candidate; shape evidence never selects a frame"
        )
        discovery["frame_lookup_mode"] = (
            "named-and-runtime-verified"
            if discovery.get("both_named_main_frame_getters") is True
            and discovery.get("named_global_frame_id_getter") is True
            else "shape-paired-and-runtime-verified"
            if discovery.get("generic_frame_lookup_supported") is True
            else "unavailable"
        )

    report = {
        "schema": "chromorph.phase97.cross-version-frame-discovery/1",
        "scope": "offline signed Chrome split APK discovery; no live frame claim",
        "abi": args.abi,
        "builds": rows,
    }
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n",
                        encoding="utf-8")
    print(f"wrote {args.out} ({len(rows)} Chrome build(s))")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
