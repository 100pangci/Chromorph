# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Generate the loader's symbol probe table from the HostSymbols.json contract.

Historically the table was hand-written in host_symbols.cpp while
HostSymbols.json declared a different set, so the contract could say a symbol
was required that the loader never probed (or probed under a different name).
With the JSON as the single source of truth, the two cannot drift.

    python tools/build/gen_host_symbols.py            # rewrite the .inc
    python tools/build/gen_host_symbols.py --check    # fail if out of date
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

CONTRACT = cc.REPO_ROOT / "engine" / "exports" / "HostSymbols.json"
OUTPUT = cc.REPO_ROOT / "loader" / "native" / "host_symbols.inc"

HEADER = """\
// GENERATED FILE -- do not edit.
// Source: engine/exports/HostSymbols.json
// Regenerate with: python tools/build/gen_host_symbols.py
//
// Each entry maps a logical capability to the mangled symbols that can
// satisfy it. verify_mangling.py checks every literal below against
// llvm-cxxfilt, so a length-prefix typo fails the test suite instead of
// silently making the probe unreachable.
"""


def render() -> str:
    data = cc.load_json(CONTRACT)
    lines = [HEADER, ""]
    for category, spec in data["categories"].items():
        required = "true" if spec.get("required") else "false"
        lines.append(f"// {category}: {spec.get('reason', '').strip()}")
        lines.append(f"// required = {required}")
        for sym in spec["symbols"]:
            logical = sym["logical"]
            candidates = sym["candidates"]
            # Emit the candidates as flat macro arguments: the C++ PROBE macro
            # re-adds the braces. Emitting `{"a","b"}` here would nest a brace
            # group inside the array initializer and fail to compile.
            literal = ", ".join(f'"{c}"' for c in candidates)
            lines.append(f'PROBE("{logical}", {literal})')
        lines.append("")
    return "\n".join(lines).rstrip() + "\n"


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Generate host_symbols.inc")
    parser.add_argument("--check", action="store_true",
                        help="fail if the file is stale instead of rewriting it")
    args = parser.parse_args(argv)

    if not CONTRACT.exists():
        cc.error(f"contract missing: {CONTRACT}")
        return 1
    expected = render()
    if args.check:
        if not OUTPUT.exists():
            cc.error(f"{OUTPUT.name} missing; run gen_host_symbols.py")
            return 1
        actual = OUTPUT.read_text(encoding="utf-8")
        if actual != expected:
            cc.error(f"{OUTPUT.name} is stale; run gen_host_symbols.py")
            return 1
        cc.ok(f"{OUTPUT.name} matches HostSymbols.json")
        return 0
    # LF line endings explicitly: Windows would otherwise write CRLF, and the
    # --check comparison against a generated string would then fail on this
    # host only (the checked-in file is LF).
    OUTPUT.write_text(expected, encoding="utf-8", newline="\n")
    cc.ok(f"wrote {cc.rel(OUTPUT)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
