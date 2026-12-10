#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Derive the Chromium version and commit from the checkout at gn-gen time.

BUILD.gn used to hardcode ``159.0.8154.58`` and a commit hash. That made the
engine's build identity independent of its inputs: rebuilding the engine from a
different checkout produced the same stamp and the same build id, so the loader
could attach a pin to an engine that was not the binary it described.

This script is invoked with ``exec_script`` from engine/BUILD.gn. It reads:

* ``chrome/VERSION`` — ``MAJOR/MINOR/BUILD/PATCH`` lines;
* ``build/util/LASTCHANGE`` — ``LASTCHANGE=<git commit>``.

It prints a JSON object ``{"version": "...", "commit": "..."}`` and exits
non-zero on a missing or malformed input. gn gen then fails; there is no
fallback to a literal, because a guessed identity is exactly the failure this
replaced.

    python3 engine/gen_identity.py \
        --version-file /path/to/chrome/VERSION \
        --lastchange-file /path/to/build/util/LASTCHANGE
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

_VERSION_KEYS = ("MAJOR", "MINOR", "BUILD", "PATCH")
_COMMIT_RE = re.compile(r"^[0-9a-f]{40}$")
# Branch checkouts record "LASTCHANGE=<40-hex>-refs/branch-heads/<n>@{#m}";
# the commit is the leading 40 hex. Plain git checkouts carry only the hash.
_LASTCHANGE_RE = re.compile(
    r"^\s*LASTCHANGE=([0-9a-f]{40})(?:-[^\s]*)?\s*$", re.MULTILINE)


class IdentityError(Exception):
    pass


def read_version(path: Path) -> str:
    fields: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, sep, value = line.partition("=")
        if not sep:
            raise IdentityError(f"{path}: malformed line {line!r}")
        fields[key.strip()] = value.strip()
    missing = [key for key in _VERSION_KEYS if not fields.get(key)]
    if missing:
        raise IdentityError(f"{path}: missing {', '.join(missing)}")
    for key in _VERSION_KEYS:
        if not fields[key].isdigit():
            raise IdentityError(f"{path}: {key} is not numeric: {fields[key]!r}")
    # Chromium's version string is MAJOR.MINOR.BUILD.PATCH, e.g.
    # 159.0.8154.58.
    return ".".join(fields[key] for key in _VERSION_KEYS)


def read_commit(path: Path) -> str:
    text = path.read_text(encoding="utf-8", errors="strict")
    match = _LASTCHANGE_RE.search(text)
    if not match:
        raise IdentityError(
            f"{path}: no LASTCHANGE=<40-hex-commit> line; was the checkout "
            "created by runhooks?")
    commit = match.group(1)
    if not _COMMIT_RE.match(commit):
        raise IdentityError(f"{path}: invalid commit {commit!r}")
    return commit


def derive(version_file: Path, lastchange_file: Path) -> dict[str, str]:
    if not version_file.is_file():
        raise IdentityError(f"version file not found: {version_file}")
    if not lastchange_file.is_file():
        raise IdentityError(f"LASTCHANGE file not found: {lastchange_file}")
    return {
        "version": read_version(version_file),
        "commit": read_commit(lastchange_file),
    }


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version-file", required=True)
    parser.add_argument("--lastchange-file", required=True)
    args = parser.parse_args(argv)
    try:
        print(json.dumps(derive(Path(args.version_file),
                                Path(args.lastchange_file))))
    except (IdentityError, OSError) as exc:
        print(f"gen_identity: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())