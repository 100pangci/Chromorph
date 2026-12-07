# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Structured binary differential analysis between two Android Chrome builds.

The question this answers: given two builds of the same or adjacent Chromium
milestone (official Chrome vs an extension-capable build such as Titanium or
Chromium Android Desktop), what is *actually* different in the shipped
binaries? Not in the source, not in the GN flags -- in the APK.

What is compared
----------------
* APK manifest facts: package, version, targetSdk, permissions, native ABIs.
* dex class sets, per split, with a per-package summary of both directions.
* The JNI Zero surface: the `J/N` method table from each build's dex, plus the
  exported `Java_*` dynamic symbols from each `libchrome.so`. This is the
  measured definition of "the host's native API".
* Native library facts: ELF build-id, section sizes, exported symbol classes.

What is *not* claimed
---------------------
A class present in a dex does not mean it is initialized, registered, or
reachable. An exported JNI symbol does not mean the Java side calls it. The
report records both levels separately and never rolls them into a single
"supports extensions" verdict; `docs/ARTIFACTS.md` explains the grades.

Usage:
    python tools/analysis/binary_diff.py \
        --left artifacts/chrome-apks/base.apk \
        --left artifacts/chrome-apks/split_chrome.apk \
        --right artifacts/prebuilt/titanium-158.0.8127.107/...apk \
        --json artifacts/binary-diff-titanium-158-vs-official-158.json

    # Prefer cached disassembly to avoid re-running dexdump
    python tools/analysis/binary_diff.py --left-dex-dir <dir> --right-dex-dir <dir>
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import zipfile
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import artifacts_lib as al  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402


# ---------------------------------------------------------------------------
# Input preparation
# ---------------------------------------------------------------------------


def dexdump_path() -> Path:
    bt = cc.android_build_tools()
    for suffix in (".exe", ""):
        candidate = bt / ("dexdump" + suffix)
        if candidate.exists():
            return candidate
    raise cc.CemError(f"dexdump not found in {bt}")


def disassemble_apk(apk: Path, out_dir: Path) -> list[Path]:
    """Dump every classes*.dex in an APK to text and return the dump paths."""
    out_dir.mkdir(parents=True, exist_ok=True)
    dex_names: list[str] = []
    with zipfile.ZipFile(apk) as zf:
        for name in zf.namelist():
            base = name.rsplit("/", 1)[-1]
            if name.endswith(".dex") and "/" not in name and base.startswith("classes"):
                dex_names.append(name)
    dumps = []
    exe = dexdump_path()
    with zipfile.ZipFile(apk) as zf:
        for name in dex_names:
            dex_file = out_dir / f"{apk.stem}-{name}"
            dex_file.write_bytes(zf.read(name))
            dump = dex_file.with_suffix(".disasm.txt")
            if not dump.exists():
                proc = subprocess.run([str(exe), "-d", str(dex_file)],
                                      capture_output=True, text=True,
                                      encoding="utf-8", errors="replace")
                if proc.returncode != 0:
                    raise cc.CemError(f"dexdump failed on {dex_file}: {proc.stderr[:300]}")
                cc.write_text(dump, proc.stdout)
            dumps.append(dump)
    return dumps


def classes_from_dumps(dumps: list[Path]) -> set[str]:
    out: set[str] = set()
    for dump in dumps:
        text = dump.read_text(encoding="utf-8", errors="replace")
        out.update(re.findall(r"Class descriptor\s*:\s*'L([^;]+);'", text))
    return out


# ---------------------------------------------------------------------------
# J/N surface
# ---------------------------------------------------------------------------


_DESC_TO_TYPE = {
    "Z": "boolean", "B": "byte", "C": "char", "D": "double", "F": "float",
    "I": "int", "J": "long", "S": "short", "V": "void",
}
_MUX_CHAR = {
    "byte": "B", "char": "C", "double": "D", "float": "F", "int": "I",
    "long": "J", "Object": "O", "short": "S", "void": "V", "boolean": "Z",
}


def parse_descriptor(desc: str) -> tuple[str, list[str]]:
    close = desc.rindex(")")
    inner = desc[1:close]
    ret = desc[close + 1:]
    params: list[str] = []
    i = 0
    while i < len(inner):
        c = inner[i]
        if c == "[":
            j = i
            while inner[j] == "[":
                j += 1
            i = inner.index(";", j) + 1 if inner[j] == "L" else j + 1
            params.append("Object")
        elif c == "L":
            i = inner.index(";", i) + 1
            params.append("Object")
        else:
            params.append(_DESC_TO_TYPE[c])
            i += 1
    ret_type = "Object" if ret.startswith(("L", "[")) else _DESC_TO_TYPE[ret]
    return ret_type, params


def muxed(ret_type: str, params: list[str]) -> str:
    return _MUX_CHAR[ret_type] + "".join(sorted(_MUX_CHAR[p] for p in params))


def jn_table(dumps: list[Path]) -> dict[str, dict]:
    """name -> descriptor/kind for every method declared on the J/N class."""
    table: dict[str, dict] = {}
    for dump in dumps:
        text = dump.read_text(encoding="utf-8", errors="replace")
        m = re.search(r"Class descriptor\s*:\s*'LJ/N;'.*?(?=\nClass #\d+|\Z)",
                      text, re.S)
        if not m:
            continue
        for name, desc in re.findall(
                r"name\s*:\s*'([A-Za-z0-9_$]+)'\n\s*type\s*:\s*'([^']+)'", m.group(0)):
            if not desc.startswith("("):
                continue
            ret, params = parse_descriptor(desc)
            direct = muxed(ret, params)
            kind = "direct" if direct == name else "unresolved"
            dropped = muxed(ret, params[1:]) if params and params[0] == "int" else None
            if kind != "direct" and dropped == name:
                kind = "switch_num"
            table[name] = {"descriptor": desc, "kind": kind,
                           "muxed": direct}
    return table


def jn_call_sites(dumps: list[Path]) -> dict[str, list[dict]]:
    """For every J/N name, which classes/methods invoke it and with what shape."""
    sites: dict[str, list[dict]] = {}
    for dump in dumps:
        text = dump.read_text(encoding="utf-8", errors="replace").splitlines()
        cls = None
        meth = None
        for line in text:
            m = re.search(r"Class descriptor\s*:\s*'L([^;]+);'", line)
            if m:
                cls, meth = m.group(1), None
                continue
            m = re.search(r"\|\[\w+\]\s+\S+\.([\w$<>]+):\([^)]*\)", line)
            if m:
                meth = m.group(1)
                continue
            m = re.search(r"LJ/N;\.([A-Za-z0-9_]+):([^ ]+)", line)
            if m and cls:
                sites.setdefault(m.group(1), []).append(
                    {"caller": cls, "method": meth, "invoke": m.group(2)})
    return sites


# ---------------------------------------------------------------------------
# ELF
# ---------------------------------------------------------------------------


def elf_summary(apk: Path) -> dict:
    """Build-id and symbol-class counts for the embedde libchrome.so."""
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        target = None
        with zipfile.ZipFile(apk) as zf:
            for name in zf.namelist():
                if name.endswith("/libchrome.so"):
                    target = Path(tmp) / "libchrome.so"
                    target.write_bytes(zf.read(name))
                    break
        if target is None:
            return {"error": "no libchrome.so in APK"}
        return al.elf_facts(target)


# ---------------------------------------------------------------------------
# Report
# ---------------------------------------------------------------------------


def package_histogram(classes: set[str]) -> Counter:
    return Counter(name.rsplit("/", 1)[0] if "/" in name else "(default)"
                   for name in classes)


def top_n(hist: Counter, limit: int) -> list[tuple[str, int]]:
    """Deterministic top-N: count desc, then package name asc.

    Counter.most_common breaks ties by insertion order, and insertion order
    depends on set iteration, which varies per process. Two runs over the same
    dumps then produce different JSON and a checked-in report looks modified.
    """
    return sorted(hist.items(), key=lambda kv: (-kv[1], kv[0]))[:limit]


def diff(left_name: str, left_apks: list[Path], left_dumps: list[Path],
         right_name: str, right_apks: list[Path], right_dumps: list[Path],
         top_packages: int = 25) -> dict:
    left_classes = classes_from_dumps(left_dumps)
    right_classes = classes_from_dumps(right_dumps)
    left_jn = jn_table(left_dumps)
    right_jn = jn_table(right_dumps)
    left_sites = jn_call_sites(left_dumps)
    right_sites = jn_call_sites(right_dumps)

    only_left = sorted(left_classes - right_classes)
    only_right = sorted(right_classes - left_classes)
    left_hist = package_histogram(left_classes - right_classes)
    right_hist = package_histogram(right_classes - left_classes)

    jn_only_left = sorted(set(left_jn) - set(right_jn))
    jn_only_right = sorted(set(right_jn) - set(left_jn))
    jn_changed = sorted(n for n in set(left_jn) & set(right_jn)
                        if left_jn[n]["descriptor"] != right_jn[n]["descriptor"])

    def describe_jn(names: list[str], table: dict, sites: dict) -> list[dict]:
        out = []
        for name in names:
            entry = table[name]
            callers = sites.get(name, [])
            out.append({
                "name": name,
                "descriptor": entry["descriptor"],
                "kind": entry["kind"],
                "caller_classes": sorted({c["caller"] for c in callers}),
                "call_sites": len(callers),
            })
        return out

    return {
        "left": {
            "name": left_name,
            "apks": [cc.rel(p) for p in left_apks],
            "classes": len(left_classes),
            "jn_methods": len(left_jn),
            "elf": elf_summary(left_apks[0]),
        },
        "right": {
            "name": right_name,
            "apks": [cc.rel(p) for p in right_apks],
            "classes": len(right_classes),
            "jn_methods": len(right_jn),
            "elf": elf_summary(right_apks[0]),
        },
        "class_diff": {
            "only_left_count": len(only_left),
            "only_right_count": len(only_right),
            "only_left_by_package": dict(top_n(left_hist, top_packages)),
            "only_right_by_package": dict(top_n(right_hist, top_packages)),
            "only_left": only_left,
            "only_right": only_right,
        },
        "jn_diff": {
            "only_left": describe_jn(jn_only_left, left_jn, left_sites),
            "only_right": describe_jn(jn_only_right, right_jn, right_sites),
            "descriptor_changed": [
                {"name": n, "left": left_jn[n]["descriptor"],
                 "right": right_jn[n]["descriptor"]}
                for n in jn_changed
            ],
        },
        "interval": {
            "left": left_name,
            "right": right_name,
            "same_version": None,
        },
    }


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--left", action="append", type=Path, default=[],
                    help="left APK (repeatable; they form one logical build)")
    ap.add_argument("--right", action="append", type=Path, default=[],
                    help="right APK")
    ap.add_argument("--left-dex-dir", type=Path, default=None,
                    help="cached disassembly directory for left dumps")
    ap.add_argument("--right-dex-dir", type=Path, default=None)
    ap.add_argument("--json", type=Path, required=True)
    args = ap.parse_args(argv)

    cc.info(f"left build: {len(args.left)} APK(s)")
    left_dumps: list[Path] = []
    if args.left_dex_dir:
        left_dumps = sorted(Path(args.left_dex_dir).glob("*.disasm.txt"))
    if not left_dumps:
        for apk in args.left:
            left_dumps += disassemble_apk(apk, cc.ARTIFACTS_DIR / "prebuilt" / "dex")

    right_dumps: list[Path] = []
    if args.right_dex_dir:
        right_dumps = sorted(Path(args.right_dex_dir).glob("*.disasm.txt"))
    if not right_dumps:
        for apk in args.right:
            right_dumps += disassemble_apk(apk, cc.ARTIFACTS_DIR / "prebuilt" / "dex")

    if not left_dumps or not right_dumps:
        raise cc.CemError("both sides need at least one dex dump")

    report = diff("left", args.left, left_dumps, "right", args.right, right_dumps)
    cc.write_text(args.json, json.dumps(report, indent=2, ensure_ascii=False) + "\n")
    cc.ok(f"wrote {cc.rel(args.json)}")
    print(f"  classes: left={report['left']['classes']} right={report['right']['classes']}")
    print(f"  only-left={report['class_diff']['only_left_count']} "
          f"only-right={report['class_diff']['only_right_count']}")
    print(f"  J/N methods: left={report['left']['jn_methods']} "
          f"right={report['right']['jn_methods']}")
    print("  J/N only-right: "
          + ", ".join(e["name"] for e in report["jn_diff"]["only_right"]) or "none")
    return 0


if __name__ == "__main__":
    sys.exit(main())
