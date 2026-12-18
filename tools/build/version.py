#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Single source of truth for the Chromorph product version.

``version.json`` at the repository root carries ``schema_version``,
``version_name`` and ``version_code``.  The version name follows SemVer with
the prerelease stages this product uses:

    MAJOR.MINOR.PATCH-alpha.N
    MAJOR.MINOR.PATCH-beta.N
    MAJOR.MINOR.PATCH-rc.N
    MAJOR.MINOR.PATCH            (stable)

``version_code`` is not an arbitrary counter: it is derived from the version
name with a fixed, monotonic bit layout and validated against the stored value
on every load.  The ordering is exactly SemVer precedence:

    alpha.N < beta.N < rc.N < stable < next patch's alpha.1

Bits (31 bits total, below Android's 2,100,000,000 limit):

    [ major:5 ][ minor:7 ][ patch:10 ][ stage:2 ][ prerelease:7 ]

    code = (major << 26) | (minor << 19) | (patch << 9)
           | (stage << 7) | prerelease

    stage: alpha=0, beta=1, rc=2, stable=3

To bump the version, edit ``version.json``; ``--code-for`` prints the code to
put in the file.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parents[2]
VERSION_PATH = REPO_ROOT / "version.json"

SCHEMA_VERSION = 1
ANDROID_MAX_VERSION_CODE = 2_100_000_000

_VERSION_NAME_RE = re.compile(
    r"^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)"
    r"(?:-(alpha|beta|rc)\.([1-9][0-9]*))?$"
)
_STAGE_BITS = {
    "alpha": 0,
    "beta": 1,
    "rc": 2,
    "stable": 3,
}
_MAX_MAJOR = 30
_MAX_MINOR = 127
_MAX_PATCH = 1023
_MAX_PRERELEASE = 127
_REQUIRED_FIELDS = {"schema_version", "version_name", "version_code"}


@dataclass(frozen=True)
class BuildVersion:
    """Validated product version."""

    version_name: str
    version_code: int
    schema_version: int = SCHEMA_VERSION
    major: int = 0
    minor: int = 0
    patch: int = 0
    stage: str = "stable"
    prerelease: int = 0

    @property
    def is_stable(self) -> bool:
        return self.stage == "stable"

    @property
    def artifact_version(self) -> str:
        return self.version_name

    def as_dict(self) -> dict:
        return {
            "schema_version": self.schema_version,
            "version_name": self.version_name,
            "version_code": self.version_code,
        }


def version_code_for(name: str) -> int:
    """Return the deterministic Android versionCode for a SemVer name."""
    if not isinstance(name, str):
        raise cc.CemError(f"version_name must be a string, got {type(name).__name__}")
    match = _VERSION_NAME_RE.fullmatch(name)
    if not match:
        raise cc.CemError(
            "invalid version_name "
            f"{name!r}: expected MAJOR.MINOR.PATCH[-alpha.N|-beta.N|-rc.N]")
    major, minor, patch = (int(match.group(i)) for i in (1, 2, 3))
    stage = match.group(4) or "stable"
    prerelease = int(match.group(5)) if match.group(5) is not None else 0
    if major > _MAX_MAJOR:
        raise cc.CemError(
            f"version major {major} exceeds versionCode limit {_MAX_MAJOR}")
    if minor > _MAX_MINOR:
        raise cc.CemError(
            f"version minor {minor} exceeds versionCode limit {_MAX_MINOR}")
    if patch > _MAX_PATCH:
        raise cc.CemError(
            f"version patch {patch} exceeds versionCode limit {_MAX_PATCH}")
    if prerelease > _MAX_PRERELEASE:
        raise cc.CemError(
            f"prerelease number {prerelease} exceeds versionCode limit "
            f"{_MAX_PRERELEASE}")
    code = (
        (major << 26)
        | (minor << 19)
        | (patch << 9)
        | (_STAGE_BITS[stage] << 7)
        | prerelease
    )
    if not 0 < code <= ANDROID_MAX_VERSION_CODE:
        raise cc.CemError(
            f"version_code {code} for {name!r} is outside Android's "
            f"1..{ANDROID_MAX_VERSION_CODE} range")
    return code


def parse_version(name: str, version_code: int | None = None) -> BuildVersion:
    """Parse and validate a version name; verify version_code when supplied."""
    computed = version_code_for(name)
    if version_code is not None:
        if isinstance(version_code, bool) or not isinstance(version_code, int):
            raise cc.CemError(
                f"version_code must be an integer, got {version_code!r}")
        if version_code != computed:
            raise cc.CemError(
                f"version_code {version_code} does not match semantic version "
                f"{name!r} (expected {computed})")
    match = _VERSION_NAME_RE.fullmatch(name)
    assert match is not None
    major, minor, patch = (int(match.group(i)) for i in (1, 2, 3))
    stage = match.group(4) or "stable"
    prerelease = int(match.group(5)) if match.group(5) is not None else 0
    return BuildVersion(
        version_name=name,
        version_code=computed,
        schema_version=SCHEMA_VERSION,
        major=major,
        minor=minor,
        patch=patch,
        stage=stage,
        prerelease=prerelease,
    )


def load_version(path: Path | str | None = None) -> BuildVersion:
    """Load and validate ``version.json`` (strict, fail-closed)."""
    target = Path(path) if path is not None else VERSION_PATH
    if not target.is_file():
        raise cc.CemError(f"version file not found: {target}")
    try:
        data = json.loads(target.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise cc.CemError(f"cannot read version file {target}: {exc}") from exc
    if not isinstance(data, dict):
        raise cc.CemError(f"{target}: version file must be a JSON object")
    keys = set(data)
    missing = sorted(_REQUIRED_FIELDS - keys)
    unknown = sorted(keys - _REQUIRED_FIELDS)
    if missing:
        raise cc.CemError(f"{target}: missing fields: {', '.join(missing)}")
    if unknown:
        raise cc.CemError(f"{target}: unknown fields: {', '.join(unknown)}")
    schema = data["schema_version"]
    if isinstance(schema, bool) or not isinstance(schema, int) or schema != SCHEMA_VERSION:
        raise cc.CemError(
            f"{target}: unsupported schema_version {schema!r} "
            f"(expected {SCHEMA_VERSION})")
    name = data["version_name"]
    if not isinstance(name, str):
        raise cc.CemError(f"{target}: version_name must be a string")
    code = data["version_code"]
    if isinstance(code, bool) or not isinstance(code, int):
        raise cc.CemError(f"{target}: version_code must be an integer")
    parsed = parse_version(name, code)
    return BuildVersion(
        version_name=parsed.version_name,
        version_code=parsed.version_code,
        schema_version=schema,
        major=parsed.major,
        minor=parsed.minor,
        patch=parsed.patch,
        stage=parsed.stage,
        prerelease=parsed.prerelease,
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--path", type=Path, default=None,
                        help="version.json path (default: repository root)")
    parser.add_argument(
        "--field",
        choices=["schema_version", "version_name", "version_code", "stage"],
        help="print a single field instead of JSON",
    )
    parser.add_argument(
        "--code-for",
        metavar="VERSION",
        help="print the semantic versionCode for VERSION and exit",
    )
    args = parser.parse_args(argv)
    try:
        if args.code_for is not None:
            print(version_code_for(args.code_for))
            return 0
        version = load_version(args.path)
        if args.field:
            print(getattr(version, args.field))
        else:
            print(json.dumps(version.as_dict(), indent=2))
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
