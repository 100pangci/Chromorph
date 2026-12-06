# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Extract analysis material from a pinned prebuilt APK.

Extraction is deliberately separated from download: the cache holds the
original APK byte-for-byte (its SHA-256 is the identity in artifacts.lock),
and everything derived lands under artifacts/prebuilt/extract/ which is
git-ignored and regenerable.

What can be extracted:
  --so           every lib/**/libchrome.so, plus a rename-free copy per ABI
  --dex          classes*.dex from the APK and every class in the dex table
  --disasm       dexdump -d output for each classes*.dex
  --register     JNI Zero method table from the disassembly (JSON)
  --pak          the .pak/.bin assets (for resource-id comparison)

    python tools/sync/extract_artifacts.py --artifact titanium-158.0.8127.107 \\
        --all --out artifacts/prebuilt/extract/titanium-158
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import artifacts_lib as al  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402


def apks_of(artifact_id: str, spec: dict) -> list[Path]:
    return [al.local_path(artifact_id, entry)
            for entry in al.file_entries(spec) if entry.get("kind") == "apk"]


def extract_so(apk: Path, out: Path) -> list[Path]:
    written = []
    with zipfile.ZipFile(apk) as zf:
        for name in zf.namelist():
            base = name.rsplit("/", 1)[-1]
            if (name.startswith("lib/") and base.endswith(".so")):
                abi = name.split("/")[1]
                dest = out / abi / base
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(zf.read(name))
                written.append(dest)
    return written


def extract_dex(apk: Path, out: Path) -> list[Path]:
    written = []
    out.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(apk) as zf:
        for name in zf.namelist():
            base = name.rsplit("/", 1)[-1]
            if "/" in name or not (base.startswith("classes") and base.endswith(".dex")):
                continue
            # avoid collisions between two APKs' classes.dex
            dest = out / f"{apk.stem}-{base}"
            dest.write_bytes(zf.read(name))
            written.append(dest)
    return written


def dexdump_binary() -> Path:
    bt = cc.android_build_tools()
    for suffix in (".exe", ""):
        candidate = bt / ("dexdump" + suffix)
        if candidate.exists():
            return candidate
    raise cc.CemError(f"dexdump not found in {bt}")


def disassemble(dex: Path) -> Path:
    dump = dex.with_suffix(".disasm.txt")
    exe = dexdump_binary()
    proc = subprocess.run([str(exe), "-d", str(dex)], capture_output=True,
                          text=True, encoding="utf-8", errors="replace")
    if proc.returncode != 0:
        raise cc.CemError(f"dexdump failed on {dex}: {proc.stderr[:300]}")
    cc.write_text(dump, proc.stdout)
    return dump


def jn_table_from_dump(dump: Path) -> dict:
    """Minimal J/N table extraction; shared shape with binary_diff.jn_table."""
    text = dump.read_text(encoding="utf-8", errors="replace")
    m = re.search(r"Class descriptor\s*:\s*'LJ/N;'.*?(?=\nClass #\d+|\Z)", text, re.S)
    if not m:
        return {}
    out = {}
    for name, desc in re.findall(
            r"name\s*:\s*'([A-Za-z0-9_$]+)'\n\s*type\s*:\s*'([^']+)'", m.group(0)):
        if not desc.startswith("("):
            continue
        out[name] = desc
    return out


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--artifact", required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--all", action="store_true")
    ap.add_argument("--so", action="store_true")
    ap.add_argument("--dex", action="store_true")
    ap.add_argument("--disasm", action="store_true")
    ap.add_argument("--register", action="store_true")
    args = ap.parse_args(argv)

    lock = al.load_lock()
    if args.artifact not in lock["artifacts"]:
        raise cc.CemError(f"unknown artifact {args.artifact!r}")
    spec = lock["artifacts"][args.artifact]
    apks = apks_of(args.artifact, spec)
    if not apks:
        raise cc.CemError(f"{args.artifact} has no APK files")

    out = args.out
    out.mkdir(parents=True, exist_ok=True)
    want_all = args.all
    written: dict[str, list[str]] = {"so": [], "dex": [], "disasm": [], "register": []}

    for apk in apks:
        if not apk.exists():
            raise cc.CemError(f"missing {apk}; run tools/sync/sync_artifacts.py")
        if want_all or args.so:
            for path in extract_so(apk, out / "so"):
                written["so"].append(cc.rel(path))
        dexes: list[Path] = []
        if want_all or args.dex or args.disasm or args.register:
            dexes = extract_dex(apk, out / "dex")
            if want_all or args.dex:
                written["dex"] += [cc.rel(p) for p in dexes]
        if want_all or args.disasm or args.register:
            for dex in dexes:
                dump = disassemble(dex)
                if want_all or args.disasm:
                    written["disasm"].append(cc.rel(dump))
                if want_all or args.register:
                    table = jn_table_from_dump(dump)
                    if table:
                        dest = dump.with_name(dump.stem + ".jn-table.json")
                        cc.write_text(dest, json.dumps(table, indent=2, sort_keys=True) + "\n")
                        written["register"].append(cc.rel(dest))

    cc.write_text(out / "extract-index.json",
                  json.dumps({"artifact": args.artifact,
                              "files": written}, indent=2) + "\n")
    for kind, files in written.items():
        if files:
            cc.ok(f"{kind}: {len(files)} file(s)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
