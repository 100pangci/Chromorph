# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Verify the three-way contract between engine header, version script and JSON.

If these three ever disagree, the loader will dlopen an engine that does not
provide a symbol it bound, which fails at call time rather than load time.

    python tools/build/verify_exports.py
    python tools/build/verify_exports.py --check-so builds/out/cem_engine/libcem_engine.so
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

ENGINE = cc.REPO_ROOT / "engine"
MAP = ENGINE / "exports" / "cem_engine.map"
HEADER = ENGINE / "exports" / "cem_engine_api.h"
JSON = ENGINE / "exports" / "EngineExports.json"


def map_symbols() -> set[str]:
    text = MAP.read_text(encoding="utf-8")
    body = text.split("global:", 1)[1].split("local:", 1)[0]
    return {line.strip().rstrip(";") for line in body.splitlines()
            if line.strip() and not line.strip().startswith(("*", "/*", "//"))}


def header_symbols() -> set[str]:
    text = HEADER.read_text(encoding="utf-8")
    # Match a return type followed by a function name and '(' so that only
    # declarations are picked up, not call sites.
    pattern = re.compile(r"^[A-Za-z_][\w\s\*]*?\b(cem_[a-z0-9_]+)\s*\(", re.MULTILINE)
    return set(pattern.findall(text))


def json_symbols() -> set[str]:
    data = cc.load_json(JSON)
    return {s["name"] for s in data["symbols"]}


def check_set(name: str, expected: set[str], actual: set[str]) -> list[str]:
    problems = []
    for missing in sorted(expected - actual):
        problems.append(f"{name}: missing {missing}")
    for extra in sorted(actual - expected):
        problems.append(f"{name}: unexpected {extra}")
    return problems


def check_so(path: Path) -> list[str]:
    """Cross-check the built library's dynamic symbol table."""
    if not path.exists():
        return [f"shared object not found: {path}"]
    readelf = cc.which("llvm-readelf") or cc.which("readelf")
    if readelf is None:
        ndk = cc.android_ndk_root()
        candidate = ndk / "toolchains" / "llvm" / "prebuilt" / "windows-x86_64" / "bin" / "llvm-readelf.exe"
        if candidate.exists():
            readelf = candidate
    if readelf is None:
        return ["no readelf available; skipped ELF check"]
    proc = subprocess.run([str(readelf), "--dyn-syms", "-W", str(path)],
                          capture_output=True, text=True)
    if proc.returncode != 0:
        return [f"readelf failed: {proc.stderr[-400:]}"]
    exported = set()
    for line in proc.stdout.splitlines():
        parts = line.split()
        # llvm-readelf: Num: Value Size Type Bind Vis Ndx Name
        if len(parts) >= 8 and parts[3] == "FUNC" and parts[6] != "UND":
            exported.add(parts[7].split("@")[0])
    expected = map_symbols()
    missing = sorted(expected - exported)
    return [f"ELF: missing exported {m}" for m in missing]


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Verify engine export contract")
    parser.add_argument("--check-so", help="also verify a built .so")
    args = parser.parse_args(argv)

    problems = []
    m, h, j = map_symbols(), header_symbols(), json_symbols()
    problems += check_set("header", m, h)
    problems += check_set("json", m, j)

    if args.check_so:
        problems += check_so(Path(args.check_so))

    if problems:
        for p in problems:
            cc.error(p)
        return 1
    cc.ok(f"export contract consistent: {len(m)} symbols in map/header/json")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
