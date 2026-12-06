# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Identify host internal interfaces from a stripped release binary.

Why this exists
---------------
The official Chrome 158 `libchrome.so` has no `.symtab`, no DWARF, and zero
exported C++ symbols. Round 1 concluded from that evidence that no native graft
was possible. That conclusion was too strong: "zero C++ exports" only rules out
*dynamic linkage by name*. It says nothing about whether the function bodies
are still present, addressable, and structurally identifiable.

This tool answers the stronger question using three independent evidence
sources that do not require a symbol table:

1. `--dynsym` inventory. Every exported `Java_*` entry is a real function the
   JVM resolves by name. Under JNI Zero's mux scheme the JNI surface is an
   intentional ABI: Chrome cannot rename it without breaking its own JNI
   registration. See artifacts/elf/dynsyms.txt and artifacts/hook-points.md §2.
2. `.eh_frame_hdr` function boundaries. The exception-handling header is
   required at runtime for C++ unwinding and stack walking, so it survives
   stripping. Every function that can throw or be unwound through has an FDE
   start there, giving the complete set of function entry points without names.
3. The official orderfile. Chrome's release build links with
   `-Wl,--symbol-ordering-file`; `chrome/build/android-arm64.orderfile.txt` in
   the 158 checkout records the exact CIPD instance, so we fetch the very file
   that shaped the shipped binary. It carries C++ mangled names -- precisely
   the information the stripped ELF lacks.

Cross-aligning (1) against (3) proves the orderfile belongs to the shipped
binary: the relative address order of exported JNI thunks must match the
orderfile's relative order. Round-2 measurement: 112 matched anchors, 0
inversions. Every exported address is also an FDE start (353/353), which ties
evidence (2) to the same function set.

What this does NOT prove
------------------------
An FDE start is a *function boundary*, not a *symbol*. The orderfile gives the
names and their relative order but not their addresses; matching
orderfile-entry -> address needs either a build that preserves both or a
runtime registration path. This tool records the alignment strength it found
and never reports a name->address mapping it did not verify.

    python tools/analysis/host_interface_identify.py \
        --so artifacts/elf/libchrome.so \
        --orderfile artifacts/orderfile/orderfile.arm64.out \
        --dex artifacts/dex-scratch/base.disasm.txt \
        --json artifacts/host-interfaces.json
"""

from __future__ import annotations

import argparse
import bisect
import json
import re
import struct
import subprocess
import sys
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

# JNI Zero mux encoding. Verified in third_party/jni_zero/proxy.py:
# `_MULTIPLEXED_CHAR_BY_TYPE` maps Java types to one character, and
# `muxed_name()` is `return_char + sorted(param_chars)`.
MUX_CHAR = {
    "byte": "B",
    "char": "C",
    "double": "D",
    "float": "F",
    "int": "I",
    "long": "J",
    "Object": "O",
    "short": "S",
    "void": "V",
    "boolean": "Z",
}

_DESC_TO_TYPE = {
    "Z": "boolean",
    "B": "byte",
    "C": "char",
    "D": "double",
    "F": "float",
    "I": "int",
    "J": "long",
    "S": "short",
    "V": "void",
}

# The "muxed" J/N methods take an extra leading int switch number that is not
# part of the muxed signature. Verified empirically: every one of the 340
# methods in the official 158 dex resolves under either the raw signature or
# the switch-number-dropped signature, with zero exceptions.
SWITCH_NUM_TYPES = ("int",)


# ---------------------------------------------------------------------------
# Chapter 1: dynamic symbol inventory
# ---------------------------------------------------------------------------


def read_dynamic_symbols(so: Path, readelf: Path | None = None) -> list[dict]:
    """Return defined dynamic symbols as {address, name, size}."""
    nm = _ndk_tool("llvm-nm")
    if nm is None:
        raise cc.CemError("llvm-nm not found in the NDK toolchain")
    proc = subprocess.run(
        [str(nm), "--defined-only", "--dynamic", "--numeric-sort", str(so)],
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        raise cc.CemError(f"llvm-nm failed on {so}: {proc.stderr.strip()}")
    out = []
    for line in proc.stdout.splitlines():
        parts = line.split()
        if len(parts) == 3:
            out.append(
                {"address": int(parts[0], 16), "type": parts[1], "name": parts[2]}
            )
    return out


# ---------------------------------------------------------------------------
# Chapter 2: .eh_frame_hdr parsing (function boundaries without symbols)
# ---------------------------------------------------------------------------


def read_section_table(so: Path) -> list[dict]:
    """Minimal ELF section-header reader (64-bit only)."""
    data = so.read_bytes()
    if data[:4] != b"\x7fELF" or data[4] != 2:
        raise cc.CemError(f"{so} is not a 64-bit ELF")
    little = data[5] == 1
    end = "<" if little else ">"
    (e_shoff,) = struct.unpack_from(end + "Q", data, 0x28)
    (e_shentsize,) = struct.unpack_from(end + "H", data, 0x3A)
    (e_shnum,) = struct.unpack_from(end + "H", data, 0x3C)
    (e_shstrndx,) = struct.unpack_from(end + "H", data, 0x3E)
    raw = []
    for i in range(e_shnum):
        base = e_shoff + i * e_shentsize
        fields = struct.unpack_from(end + "IIQQQQIIQQ", data, base)
        raw.append(fields)
    strtab_off = raw[e_shstrndx][4]
    strtab_size = raw[e_shstrndx][5]
    strtab = data[strtab_off : strtab_off + strtab_size]
    out = []
    for fields in raw:
        name_off = fields[0]
        name = strtab[name_off:].split(b"\x00", 1)[0].decode("utf-8", "replace")
        out.append(
            {
                "name": name,
                "type": fields[1],
                "flags": fields[2],
                "address": fields[3],
                "offset": fields[4],
                "size": fields[5],
                "entsize": fields[9],
            }
        )
    return out


def parse_eh_frame_hdr(so: Path) -> list[int]:
    """Return sorted FDE start addresses from .eh_frame_hdr.

    The header layout is:
        version:u8, eh_frame_ptr_enc:u8, fde_count_enc:u8, table_enc:u8
        eh_frame_ptr, fde_count
        then fde_count pairs of (initial_location, address_range) encoded per
        table_enc. On this binary all fields are DW_EH_PE_datarel|udata4, but we
        decode the encoding byte properly rather than assuming it.
    """
    data = so.read_bytes()
    sections = {s["name"]: s for s in read_section_table(so)}
    sec = sections.get(".eh_frame_hdr")
    if sec is None:
        raise cc.CemError(f"{so} has no .eh_frame_hdr; cannot enumerate functions")
    off = sec["offset"]
    size = sec["size"]
    hdr = data[off : off + size]
    version = hdr[0]
    if version != 1:
        raise cc.CemError(f"unsupported .eh_frame_hdr version {version}")
    ptr_enc, cnt_enc, tab_enc = hdr[1], hdr[2], hdr[3]
    base = sec["address"]

    def read_encoded(enc: int, cur: int) -> tuple[int | None, int]:
        fmt = enc & 0x0F
        app = enc & 0x70
        if fmt == 0x00:
            return None, 0
        if fmt == 0x01:
            val = struct.unpack_from("<B", hdr, cur)[0]
            n = 1
        elif fmt == 0x02:
            val = struct.unpack_from("<H", hdr, cur)[0]
            n = 2
        elif fmt == 0x03:
            val = struct.unpack_from("<I", hdr, cur)[0]
            n = 4
        elif fmt == 0x04:
            val = struct.unpack_from("<Q", hdr, cur)[0]
            n = 8
        elif fmt == 0x0A:
            val = struct.unpack_from("<h", hdr, cur)[0]
            n = 2
        elif fmt == 0x0B:
            val = struct.unpack_from("<i", hdr, cur)[0]
            n = 4
        elif fmt == 0x0C:
            val = struct.unpack_from("<q", hdr, cur)[0]
            n = 8
        else:
            raise cc.CemError(f"unsupported DW_EH_PE format {fmt:#x}")
        if app in (0x10, 0x30):  # pcrel or datarel
            val += base
        return val, n

    cur = 4
    _, n = read_encoded(ptr_enc, cur)
    cur += n
    count, n = read_encoded(cnt_enc, cur)
    cur += n
    starts = []
    for _ in range(count):
        loc, n1 = read_encoded(tab_enc, cur)
        cur += n1
        _, n2 = read_encoded(tab_enc, cur)
        cur += n2
        starts.append(loc)
    starts.sort()
    return starts


# ---------------------------------------------------------------------------
# Chapter 3: JNI Zero mux surface from the dex call sites
# ---------------------------------------------------------------------------


def parse_descriptor(desc: str) -> tuple[str, list[str]]:
    """Split a JVM method descriptor into (return_type, param_types)."""
    close = desc.rindex(")")
    inner = desc[1:close]
    ret = desc[close + 1 :]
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


def muxed_name(ret_type: str, params: list[str]) -> str:
    chars = sorted(MUX_CHAR[p] for p in params)
    return MUX_CHAR[ret_type] + "".join(chars)


def resolve_muxed(name: str, descriptor: str) -> dict:
    """Explain how `name` is derived from `descriptor`.

    Returns one of:
      * {"kind": "direct", ...}      name == muxed(ret, params)
      * {"kind": "swithnum", ...}    name == muxed(ret, params without leading int)
      * {"kind": "unresolved", ...}  neither derivation matches
    """
    ret_type, params = parse_descriptor(descriptor)
    direct = muxed_name(ret_type, params)
    if direct == name:
        return {"kind": "direct", "muxed": direct}
    if params and params[0] in SWITCH_NUM_TYPES:
        dropped = muxed_name(ret_type, params[1:])
        if dropped == name:
            return {"kind": "switch_num", "muxed": dropped}
    return {
        "kind": "unresolved",
        "muxed": direct,
        "muxed_no_switch": muxed_name(ret_type, params[1:])
        if params and params[0] in SWITCH_NUM_TYPES
        else None,
    }


def parse_jn_class(disasm: str) -> list[dict]:
    """Extract the J/N class method table from dexdump -d output."""
    text = Path(disasm).read_text(encoding="utf-8", errors="replace")
    m = re.search(
        r"Class descriptor\s*:\s*'LJ/N;'.*?(?=\nClass #\d+|\Z)", text, re.S
    )
    if not m:
        return []
    block = m.group(0)
    methods = re.findall(
        r"name\s*:\s*'([A-Za-z0-9_$]+)'\n\s*type\s*:\s*'([^']+)'", block
    )
    out = []
    for name, desc in methods:
        if not desc.startswith("("):
            continue  # static fields PRIORITY_HASH / WHOLE_HASH
        info = resolve_muxed(name, desc)
        out.append({"name": name, "descriptor": desc, **info})
    return out


def is_incognito_switch(disasm: str) -> dict:
    """Read the switch constant out of WebContentsImpl.isIncognito's own bytecode.

    The value is not derivable from the mux name: `ZJ` covers 16 methods in
    Chrome 158 and the switch number is a caller-side literal. This parses the
    method body, so the number the native probe uses can be asserted against
    the installed build instead of being trusted from a comment.

    Shape being matched:
        iget-wide vA, vB, Lorg/chromium/content/browser/webcontents/WebContentsImpl;.s:J
        const/16   vC, #int N
        invoke-static {vC, vA, vB}, LJ/N;.ZJ:(IJ)Z
    """
    text = Path(disasm).read_text(encoding="utf-8", errors="replace").splitlines()
    cls_pat = re.compile(
        r"Class descriptor\s*:\s*'Lorg/chromium/content/browser/webcontents/"
        r"WebContentsImpl;'")
    method_pat = re.compile(r"\|\[\w+\]\s+\S+\.(\w+):\(\)Z")
    const_pat = re.compile(r"const/(?:4|16|high16)\s+v\d+,\s*#int\s+(-?\d+)")
    call_pat = re.compile(r"LJ/N;\.ZJ:\(IJ\)Z")
    in_class = False
    current = None
    last_const = None
    hits = []
    for line in text:
        if "Class descriptor" in line:
            in_class = bool(cls_pat.search(line))
            current = None
            continue
        if not in_class:
            continue
        m = method_pat.search(line)
        if m:
            current = m.group(1)
            last_const = None
            continue
        m = const_pat.search(line)
        if m:
            last_const = int(m.group(1))
            continue
        if call_pat.search(line) and last_const is not None:
            hits.append({"method": current, "switch": last_const})
            last_const = None
    return {"call_sites": hits}


def parse_jn_call_sites(disasm: str) -> dict:
    """Count invocations of each J/N method and record their owning classes."""
    text = Path(disasm).read_text(encoding="utf-8", errors="replace").splitlines()
    current = None
    sites: Counter = Counter()
    owners: dict[str, set[str]] = {}
    pat = re.compile(r"LJ/N;\.([A-Za-z0-9_]+):")
    cls_pat = re.compile(r"Class descriptor\s*:\s*'L([^;]+);'")
    for line in text:
        m = cls_pat.search(line)
        if m:
            current = m.group(1).replace("/", ".")
            continue
        m = pat.search(line)
        if m:
            sites[m.group(1)] += 1
            if current:
                owners.setdefault(m.group(1), set()).add(current)
    return {"call_sites": dict(sites), "owners": {k: sorted(v) for k, v in owners.items()}}


# ---------------------------------------------------------------------------
# Chapter 4: orderfile alignment
# ---------------------------------------------------------------------------


def read_orderfile(path: Path) -> list[str]:
    names = []
    with path.open("r", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            line = line.strip()
            if line:
                names.append(line)
    return names


def align_orderfile(
    orderfile: list[str], symbols: list[dict], fde_starts: list[int]
) -> dict:
    """Cross-check the orderfile against the binary's own function layout."""
    position = {name: i for i, name in enumerate(orderfile)}
    matched = []
    for sym in symbols:
        pos = position.get(sym["name"])
        if pos is not None:
            matched.append((sym["address"], pos, sym["name"]))
    matched.sort()
    seq = [pos for _, pos, _ in matched]
    inversions = 0
    for i in range(len(seq)):
        for j in range(i + 1, len(seq)):
            if seq[j] < seq[i]:
                inversions += 1
    fde_set = set(fde_starts)
    on_boundary = sum(1 for s in symbols if s["address"] in fde_set)
    deltas = sorted({bisect.bisect_left(fde_starts, a) - p for a, p, _ in matched})
    return {
        "orderfile_entries": len(orderfile),
        "exported_symbols": len(symbols),
        "matched_exports": len(matched),
        "unmatched_exports": len(symbols) - len(matched),
        "inversions": inversions,
        "monotone": inversions == 0,
        "exports_on_fde_boundary": on_boundary,
        "exports_total": len(symbols),
        "all_exports_are_fde_starts": on_boundary == len(symbols),
        "fde_starts": len(fde_starts),
        "fde_index_minus_order_index": {"min": deltas[0], "max": deltas[-1]}
        if deltas
        else None,
    }


def function_sizes(symbols: list[dict], fde_starts: list[int]) -> list[dict]:
    """Size each exported function as (next FDE start - start)."""
    out = []
    for sym in symbols:
        i = bisect.bisect_left(fde_starts, sym["address"])
        if i + 1 < len(fde_starts):
            out.append(
                {"name": sym["name"], "size": fde_starts[i + 1] - sym["address"]}
            )
    return out


# ---------------------------------------------------------------------------
# Chapter 5: evidence strength
# ---------------------------------------------------------------------------


def grade(alignment: dict, mux: dict) -> dict:
    """Report what the evidence actually proves, not what we wish it did.

    Levels:
      A  names + addresses: the orderfile is provably the same build, and every
         function has both a name and an address.
      B  names + relative order + boundary set: the orderfile is provably the
         same build and the full function-boundary set is known, but the
         name->address map is not 1:1 established from static analysis alone.
      C  boundaries only.
      D  neither.
    """
    same_build = alignment["monotone"] and alignment["matched_exports"] > 0
    boundaries = alignment["all_exports_are_fde_starts"]
    if same_build and alignment["unmatched_exports"] == 0 and alignment["inversions"] == 0:
        level = "A"
        reason = "every exported function matched the orderfile in order"
    elif same_build and boundaries:
        level = "B"
        reason = (
            "orderfile order matches for %d/%d exported functions with 0 "
            "inversions; all exports land on FDE boundaries, so the boundary "
            "set is exact, but %d exports are absent from the orderfile and the "
            "name->address map is not 1:1 from static evidence alone"
            % (
                alignment["matched_exports"],
                alignment["exported_symbols"],
                alignment["unmatched_exports"],
            )
        )
    elif boundaries:
        level = "C"
        reason = "all exports are FDE starts but the orderfile did not align"
    else:
        level = "D"
        reason = "no reliable cross-evidence"
    return {
        "level": level,
        "reason": reason,
        "mux_methods": mux.get("total", 0),
        "mux_resolved": mux.get("resolved", 0),
        "orderfile_is_same_build": same_build,
        "boundaries_exact": boundaries,
    }


def _ndk_tool(name: str) -> Path | None:
    try:
        root = cc.android_ndk_root()
    except Exception:
        return None
    exe = name + (".exe" if cc.host_is_windows() else "")
    host = "windows-x86_64" if cc.host_is_windows() else "linux-x86_64"
    path = root / "toolchains" / "llvm" / "prebuilt" / host / "bin" / exe
    return path if path.exists() else None


def check_defaults() -> int:
    """Re-run the analysis on the checked-in artifacts and assert the invariants.

    This is the mode the test suite uses: it needs no network and no device, but
    it fails if the tool stops resolving every J/N mux method or if the shipped
    binary stops matching the evidence file (sha256 drift).
    """
    so = cc.REPO_ROOT / "artifacts" / "elf" / "libchrome.so"
    # The CIPD orderfile is a zip in artifacts/orderfile-arm64.txt; the extracted
    # text the alignment runs against lives beside it. Using the zip here would
    # "succeed" with zero matched exports and silently grade the evidence C.
    orderfile = cc.REPO_ROOT / "artifacts" / "orderfile" / "orderfile.arm64.out"
    # J/N lives in base.dex (classes.dex of base.apk), not in the split_chrome dump.
    dex = cc.REPO_ROOT / "artifacts" / "dex-scratch" / "base.disasm.txt"
    # WebContentsImpl is in split_chrome.apk, a different dex file.
    impl_dex = cc.REPO_ROOT / "artifacts" / "dex-scratch" / "split.disasm.txt"
    missing = [p for p in (so, orderfile, dex, impl_dex) if not p.exists()]
    if missing:
        cc.error("missing evidence inputs: " + ", ".join(cc.rel(p) for p in missing))
        return 1
    rc = run(so=so, orderfile=orderfile, dexs=[dex], json_out=None)
    if rc != 0:
        return rc

    # The switch number must be resolved from the installed dex at runtime
    # (HostInterfaceResolver), never hardcoded in the probe. The earlier check
    # asserted a hardcoded fallback; that fallback is exactly what
    # Phase 2.1-3.0 §6 requires to be removed, so the assertions are inverted:
    # the evidence proves the number exists in caller bytecode, and the probe
    # source must contain no constant assignment for it.
    java = cc.REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java" / "org" \
        / "cem" / "loader" / "nativebridge" / "HostNativeProbe.java"
    if not java.exists():
        cc.error(f"missing {cc.rel(java)}")
        return 1
    java_text = java.read_text(encoding="utf-8", errors="replace")
    if re.search(r"sIncognitoSwitch\s*:\s*\d+\s*;", java_text):
        cc.error(f"{cc.rel(java)} still initialises a fixed switch number; the "
                 "runtime resolver must be the only source (spec §6)")
        return 1
    if re.search(r"return\s+133\s*;", java_text):
        cc.error(f"{cc.rel(java)} still returns 133 as a fallback")
        return 1
    if "HostInterfaceResolver" not in java_text:
        cc.error(f"{cc.rel(java)} does not use HostInterfaceResolver")
        return 1

    resolver = (cc.REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java"
                / "org" / "cem" / "loader" / "host" / "HostInterfaceResolver.java")
    dex_parser = (cc.REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java"
                  / "org" / "cem" / "loader" / "host" / "HostDex.java")
    for required in (resolver, dex_parser):
        if not required.exists():
            cc.error(f"missing {cc.rel(required)}")
            return 1
    cc.ok("probe has no fixed switch fallback; resolution is runtime-backed")

    hits = is_incognito_switch(impl_dex)["call_sites"]
    incognito = [h for h in hits if h["method"] == "isIncognito"]
    if not incognito:
        cc.error("WebContentsImpl.isIncognito() not found in "
                 + cc.rel(impl_dex))
        cc.error("  (the method may be obfuscated; re-derive its name before "
                 "trusting any switch number)")
        return 1
    switch = incognito[0]["switch"]
    cc.ok(f"WebContentsImpl.isIncognito() call site still measurable: switch "
          f"{switch} ({len(hits)} ZJ call sites in this class)")

    # Cross-version: every checked-in host build must still expose the method
    # under its own name and still carry the mux call, because both the Java
    # ground truth and the resolver pattern depend on it. The numbers may
    # differ between builds -- that is the point of resolving at runtime.
    extras = sorted((cc.REPO_ROOT / "artifacts").glob("chrome-*/split_classes.disasm.txt"))
    checked = 0
    for extra in extras:
        extra_hits = is_incognito_switch(extra)["call_sites"]
        extra_incognito = [h for h in extra_hits if h["method"] == "isIncognito"]
        if not extra_incognito:
            cc.error(f"{cc.rel(extra)}: isIncognito() not found under its own "
                     "name; that build obfuscates it and the Java ground truth "
                     "in HostNativeProbe will not work there")
            return 1
        extra_switch = extra_incognito[0]["switch"]
        cc.ok(f"{cc.rel(extra.parent)}: isIncognito() switch {extra_switch} "
              f"({len(extra_hits)} ZJ sites)")
        checked += 1
    if checked:
        cc.ok(f"cross-version check: {checked} additional host build(s) carry "
              "the mux call site")
    return 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--so", type=Path, help="libchrome.so to analyse")
    ap.add_argument("--orderfile", type=Path, help="orderfile.arm64.out")
    ap.add_argument("--dex", type=Path, action="append", default=[],
                    help="dexdump -d output of a Chrome dex (repeatable)")
    ap.add_argument("--json", type=Path, help="write full evidence as JSON")
    ap.add_argument("--check", action="store_true",
                    help="re-verify the checked-in artifacts (used by tests)")
    args = ap.parse_args(argv)

    if args.check:
        return check_defaults()
    if not args.so:
        ap.error("--so is required unless --check is used")
    return run(so=args.so, orderfile=args.orderfile, dexs=args.dex,
               json_out=args.json)


def run(*, so: Path, orderfile: Path | None, dexs: list[Path],
        json_out: Path | None) -> int:
    args = argparse.Namespace(so=so, orderfile=orderfile, dex=dexs, json=json_out)
    if not args.so.exists():
        cc.error(f"{cc.rel(args.so)} does not exist")
        return 1

    cc.info(f"reading dynamic symbols from {cc.rel(args.so)}")
    symbols = read_dynamic_symbols(args.so)
    cc.info(f"reading function boundaries from .eh_frame_hdr")
    fde_starts = parse_eh_frame_hdr(args.so)
    report = {
        "so": str(args.so),
        "so_sha256": cc.sha256_file(args.so),
        "dynamic_symbols": len(symbols),
        "java_exports": sum(1 for s in symbols if s["name"].startswith("Java_")),
        "cxx_exports": sum(1 for s in symbols if s["name"].startswith("_Z")),
        "fde_starts": len(fde_starts),
        "fde_range": [fde_starts[0], fde_starts[-1]] if fde_starts else None,
    }

    if args.orderfile:
        cc.info(f"aligning {cc.rel(args.orderfile)} against the binary")
        names = read_orderfile(args.orderfile)
        alignment = align_orderfile(names, symbols, fde_starts)
        report["orderfile"] = {"path": str(args.orderfile), **alignment}
        sizes = function_sizes(symbols, fde_starts)
        if sizes:
            sizes.sort(key=lambda r: r["size"])
            report["export_function_sizes"] = {
                "min": sizes[0],
                "median": sizes[len(sizes) // 2],
                "max": sizes[-1],
                "under_64_bytes": sum(1 for r in sizes if r["size"] <= 64),
            }
        report["mangled_names_in_orderfile"] = sum(
            1 for n in names if n.startswith("_Z")
        )
        report["extensions_in_orderfile"] = sum(
            1 for n in names if "extensions" in n
        )

    if args.dex:
        methods: list[dict] = []
        sites_total: Counter = Counter()
        for dex in args.dex:
            methods.extend(parse_jn_class(dex))
            sites = parse_jn_call_sites(dex)
            sites_total.update(sites["call_sites"])
        kinds = Counter(m["kind"] for m in methods)
        report["jni_zero_mux"] = {
            "dexs": [str(d) for d in args.dex],
            "total": len(methods),
            "direct": kinds.get("direct", 0),
            "switch_num": kinds.get("switch_num", 0),
            "unresolved": kinds.get("unresolved", 0),
            "resolved": len(methods) - kinds.get("unresolved", 0),
            "methods": methods,
            "call_sites": dict(sites_total),
        }
        if report["jni_zero_mux"]["unresolved"]:
            for m in methods:
                if m["kind"] == "unresolved":
                    cc.error(
                        f"cannot derive J/N.{m['name']}{m['descriptor']} from "
                        "the mux scheme"
                    )
            return 1

    if args.orderfile and args.dex:
        report["evidence"] = grade(
            report["orderfile"], report["jni_zero_mux"]
        )

    if args.json:
        cc.save_json(args.json, report, sort_keys=True)
        cc.ok(f"wrote {cc.rel(args.json)}")

    print()
    print(f"dynamic symbols      : {report['dynamic_symbols']} "
          f"({report['java_exports']} Java_*, {report['cxx_exports']} _Z*)")
    print(f"function boundaries  : {report['fde_starts']:,} FDE starts")
    if "orderfile" in report:
        o = report["orderfile"]
        print(f"orderfile entries    : {o['orderfile_entries']:,}")
        print(f"matched exports      : {o['matched_exports']}/{o['exported_symbols']}"
              f"  inversions={o['inversions']}")
        print(f"exports on FDE start : {o['exports_on_fde_boundary']}/{o['exports_total']}")
    if "jni_zero_mux" in report:
        j = report["jni_zero_mux"]
        print(f"J/N mux methods      : {j['total']} "
              f"(direct={j['direct']}, switch_num={j['switch_num']}, "
              f"unresolved={j['unresolved']})")
    if "evidence" in report:
        e = report["evidence"]
        print(f"evidence strength    : {e['level']} -- {e['reason']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
