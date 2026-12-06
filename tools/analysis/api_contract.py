# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Verify that the engine calls only APIs that exist at the pinned Chromium revision.

The engine cannot be compiled on this host, so signature drift would otherwise
be discovered only on the Linux builder — or worse, at runtime. This tool
checks the declarations the engine relies on against the upstream headers.

Two modes:
  * offline (default): check against the declarative contract in
    engine/api_contract.json, which records what was verified against the
    pinned revision.
  * --online: fetch headers from chromium.googlesource.com at the pinned commit
    and confirm each declaration is present.

    python tools/analysis/api_contract.py
    python tools/analysis/api_contract.py --online
"""

from __future__ import annotations

import argparse
import base64
import re
import sys
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

CONTRACT = cc.REPO_ROOT / "engine" / "api_contract.json"
ENGINE_CC = cc.REPO_ROOT / "engine" / "src" / "cem_engine.cc"

GITILES = "https://chromium.googlesource.com/chromium/src/+/{commit}/{path}?format=TEXT"


def fetch_header(commit: str, path: str) -> str | None:
    url = GITILES.format(commit=commit, path=path)
    try:
        with urllib.request.urlopen(url, timeout=60) as resp:
            return base64.b64decode(resp.read()).decode("utf-8", errors="replace")
    except Exception as exc:
        cc.warn(f"cannot fetch {path}: {exc}")
        return None


def normalize_signature(sig: str) -> str:
    """Collapse whitespace so comparisons ignore formatting.

    Upstream declarations wrap differently from our contract text; collapsing
    runs of whitespace makes the comparison about content, not layout.
    """
    collapsed = re.sub(r"\s+", " ", sig).strip()
    # Remove whitespace that line-wrapping introduces right inside parentheses
    # or before a semicolon, so a multi-line upstream declaration matches the
    # single-line form used in this contract.
    collapsed = re.sub(r"\(\s+", "(", collapsed)
    collapsed = re.sub(r"\s+\)", ")", collapsed)
    collapsed = re.sub(r"\s+;", ";", collapsed)
    return collapsed


def check_online() -> int:
    lock = cc.load_lock()
    commit = lock["upstreams"]["chromium"]["commit"]
    contract = cc.load_json(CONTRACT)
    failures = 0
    headers: dict[str, str | None] = {}

    for entry in contract["declarations"]:
        path = entry["header"]
        if path not in headers:
            headers[path] = fetch_header(commit, path)
        text = headers[path]
        if text is None:
            cc.error(f"{entry['symbol']}: header {path} unavailable")
            failures += 1
            continue
        needle = normalize_signature(entry["declaration"])
        haystack = normalize_signature(text)
        if needle in haystack:
            cc.ok(f"{entry['symbol']}: present in {path}")
        else:
            cc.error(f"{entry['symbol']}: declaration not found in {path}")
            cc.error(f"    expected: {needle}")
            failures += 1
    return 0 if failures == 0 else 1


def strip_comments(source: str) -> str:
    """Remove // and /* */ comments so checks do not match prose.

    The source deliberately names removed APIs in comments (e.g. "has no
    GetIsEnabled"), and a naive search for the bare name would flag those
    explanations as violations. String and character literals are preserved
    well enough for this purpose: the checks look for identifier-call patterns,
    not for text inside strings.
    """
    out = []
    i = 0
    n = len(source)
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""
        if ch == "/" and nxt == "/":
            j = source.find("\n", i)
            i = n if j < 0 else j
            continue
        if ch == "/" and nxt == "*":
            j = source.find("*/", i + 2)
            i = n if j < 0 else j + 2
            continue
        if ch in ('"', "'"):
            quote = ch
            out.append(ch)
            i += 1
            while i < n:
                out.append(source[i])
                if source[i] == "\\":
                    if i + 1 < n:
                        out.append(source[i + 1])
                        i += 2
                        continue
                elif source[i] == quote:
                    i += 1
                    break
                i += 1
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def check_offline() -> int:
    """Confirm every contract entry is cited from cem_engine.cc."""
    contract = cc.load_json(CONTRACT)
    source = ENGINE_CC.read_text(encoding="utf-8")
    failures = 0
    for entry in contract["declarations"]:
        # Match the bare member name; the contract spells symbols qualified
        # (e.g. ExtensionAction::GetTitle) while the source calls them by name.
        bare = entry.get("bare_name") or entry["symbol"].split("::")[-1].split(" ")[0]
        if bare not in source:
            cc.warn(f"{entry['symbol']}: declared in contract but not used by cem_engine.cc")
        if not entry.get("verified_against"):
            cc.error(f"{entry['symbol']}: no verified_against revision recorded")
            failures += 1
    required_includes = contract.get("required_includes", [])
    for inc in required_includes:
        if f'#include "{inc}"' not in source:
            cc.error(f"missing include in cem_engine.cc: {inc}")
            failures += 1
    # An explicitly-absent API must not creep back into the source. The list
    # records calls that this Chromium revision removed (for example
    # ExtensionAction::GetIsEnabled); a later edit that reintroduces one would
    # fail to compile, but only on the Linux builder. Catch it here instead.
    code_lines = strip_comments(source).splitlines()
    for entry in contract.get("explicitly_absent", []):
        symbol = entry.get("symbol", "")
        bare = entry.get("bare_name") or symbol.split("::")[-1].split("(")[0].strip()
        if not bare:
            continue
        pattern = re.compile(rf"\b{re.escape(bare)}\s*\(")
        for lineno, line in enumerate(code_lines, 1):
            if pattern.search(line):
                cc.error(f"{symbol}: explicitly absent from this revision but "
                         f"called at line {lineno}: {line.strip()}")
                failures += 1
                break
    if failures == 0:
        cc.ok(f"contract covers {len(contract['declarations'])} declarations; "
              f"all includes present")
    return 0 if failures == 0 else 1


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Verify engine API contract")
    parser.add_argument("--online", action="store_true",
                        help="fetch headers from chromium.googlesource.com")
    args = parser.parse_args(argv)
    return check_online() if args.online else check_offline()


if __name__ == "__main__":
    raise SystemExit(main())
