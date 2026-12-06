# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Build the official-Chrome host capability matrix from one or more APKs.

Answers the five-category question from the plan:
  1. compiled and directly reusable
  2. exists but never initialised
  3. excluded by build flags
  4. entirely absent, must come from CEM
  5. cannot be attached as a separate shared library

The analysis is evidence-based: it reads the APK's dex and native libraries and
records what it actually finds. It never infers "should be there".

On split installs the classes are spread across base.apk, split_chrome.apk,
split_on_demand.apk and friends, so pass every APK with repeated --apk flags.
Class presence is then the union across all APKs; each class records the APK
files that carry it.

    python tools/analysis/host_matrix.py --apk chrome.apk
    python tools/analysis/host_matrix.py --apk base.apk --apk split_chrome.apk
    python tools/analysis/host_matrix.py --apk chrome.apk --json artifacts/host-matrix.json
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import zipfile
from collections.abc import Sequence
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

# Classes whose presence is diagnostic of the compiled extension system.
#
# Verified against the Chromium 159 tree:
#   * ExtensionUi / ExtensionUiBackend are compiled unconditionally
#     (BUILD.gn `android_library("java")` outside the enable_extensions_core
#     guard), so their presence says nothing about the C++ system.
#   * Everything under the `if (enable_extensions_core)` guard in that same
#     BUILD.gn is the real implementation surface.
#   * The three *Factory classes exist in every build; what differs is whether
#     create() returns an instance (internal/) or null (stub/). A class-presence
#     check cannot tell them apart -- this script records presence, and the
#     on-device HostProbe.probeFactory() answers the stronger question.
EXTENSION_CLASSES = [
    # Unconditional seam -- presence is expected on every host.
    ("org.chromium.chrome.browser.ui.extensions.ExtensionUi", "stub-surface", "extension_ui"),
    ("org.chromium.chrome.browser.ui.extensions.ExtensionUiBackend", "stub-surface", "backend_interface"),

    # Implementation surface -- compiled only when enable_extensions_core.
    ("org.chromium.chrome.browser.ui.extensions.ExtensionUiBackendImpl", "impl", "extension_ui_impl"),
    ("org.chromium.chrome.browser.ui.extensions.ExtensionAction", "impl", "extension_action"),
    ("org.chromium.chrome.browser.ui.extensions.ExtensionActionsBridge", "impl", "actions_bridge"),
    ("org.chromium.chrome.browser.ui.extensions.ExtensionActionPopupContents", "impl", "popup"),
    ("org.chromium.chrome.browser.ui.extensions.ExtensionsMenuBridge", "impl", "menu_bridge"),
    ("org.chromium.chrome.browser.ui.extensions.ExtensionsToolbarBridge", "impl", "toolbar_bridge"),
    ("org.chromium.chrome.browser.ui.extensions.ExtensionInstallDialogBridge", "impl", "install_dialog"),
    ("org.chromium.chrome.browser.ui.extensions.ExtensionDeveloperPrivateBridge", "impl", "developer_private"),

    # Factory seams -- present in all builds, return null when stubbed.
    ("org.chromium.chrome.browser.ui.extensions.browser_window_helper."
     "ExtensionBrowserWindowHelperBridgeFactory", "factory", "window_helper_factory"),
    ("org.chromium.chrome.browser.ui.extensions.side_panel."
     "ExtensionSidePanelManagerBridgeFactory", "factory", "side_panel_factory"),
    ("org.chromium.chrome.browser.ui.extensions.windowing."
     "ExtensionWindowControllerBridgeFactory", "factory", "windowing_factory"),

    # Host core, used for context. Not diagnostics of the extension system.
    ("org.chromium.chrome.browser.profiles.Profile", "core", "profile"),
    ("org.chromium.chrome.browser.browser_controls.BrowserControlsVisibilityManager", "core", "browser_controls"),
]

# Native symbols the engine needs from the host.
#
# Kept in sync with the loader's generated probe table (loader/native/
# host_symbols.inc, itself generated from engine/exports/HostSymbols.json).
# Every literal here must demangle -- see tools/build/verify_mangling.py.
HOST_SYMBOLS = [
    "_Znwm",
    "_ZdlPv",
    "_ZN4base11CommandLine17ForCurrentProcessEv",
    "_ZN4base11PathService3GetEiPNS_8FilePathE",
    "_ZNK4base11FeatureList9IsEnabledERKNS_7FeatureE",
    "_ZN10extensions17ExtensionRegistry3GetEPN7content14BrowserContextE",
    "_ZN10extensions15ExtensionSystem3GetEPN7content14BrowserContextE",
]


def list_dex_classes(apk: Path) -> set[str]:
    """Extract class descriptors from every classes*.dex using dexdump.

    Uses a scratch directory under artifacts/ rather than tempfile: on Windows
    under Git Bash, tempfile's TMPDIR can be presented to the child as a POSIX
    path (/tmp/...) while Windows dexdump expects a native path, and dexdump
    fails with "ReadFileToString failed" -- silently yielding zero classes.
    A repo-relative scratch dir keeps the path native for both sides.
    """
    dexdump = cc.android_build_tools() / ("dexdump.exe" if cc.host_is_windows() else "dexdump")
    if not dexdump.exists():
        raise cc.CemError(f"dexdump not found at {dexdump}")
    scratch = cc.ARTIFACTS_DIR / "dex-scratch"
    scratch.mkdir(parents=True, exist_ok=True)
    classes: set[str] = set()
    with zipfile.ZipFile(apk) as zf:
        dex_names = [n for n in zf.namelist()
                     if re.match(r"(?:.*/)?classes\d*\.dex$", n)]
        for name in dex_names:
            data = zf.read(name)
            tmp_dex = scratch / ("one.dex")
            tmp_dex.write_bytes(data)
            proc = subprocess.run([str(dexdump), "-f", str(tmp_dex)],
                                  capture_output=True, text=True, errors="replace")
            if proc.returncode != 0:
                raise cc.CemError(
                    f"dexdump failed on {apk.name}:{name}: {(proc.stderr or '')[:300]}")
            # dexdump prints "Class descriptor  : 'Lcom/foo/Bar;'"
            found = 0
            for m in re.finditer(r"Class descriptor\s*:\s*'L([^;]+);'", proc.stdout):
                classes.add(m.group(1).replace("/", "."))
                found += 1
            if found == 0:
                raise cc.CemError(
                    f"dexdump parsed {apk.name}:{name} but found no classes; "
                    "the tool did not actually run")
    return classes


def list_native_libs(apk: Path) -> dict[str, list[str]]:
    libs: dict[str, list[str]] = {}
    with zipfile.ZipFile(apk) as zf:
        for name in zf.namelist():
            m = re.match(r"lib/([^/]+)/(.+\.so)$", name)
            if m:
                libs.setdefault(m.group(1), []).append(m.group(2))
    return libs


def probe_symbols(so: Path) -> dict[str, bool]:
    readelf = cc.which("llvm-readelf") or cc.which("readelf")
    if readelf is None:
        ndk = cc.android_ndk_root()
        cand = ndk / "toolchains" / "llvm" / "prebuilt" / "windows-x86_64" / "bin" / "llvm-readelf.exe"
        if cand.exists():
            readelf = cand
    if readelf is None:
        return {}
    proc = subprocess.run([str(readelf), "--dyn-syms", "-W", str(so)],
                          capture_output=True, text=True, errors="replace")
    exported = set()
    for line in proc.stdout.splitlines():
        parts = line.split()
        if len(parts) >= 8 and parts[6] != "UND":
            exported.add(parts[7].split("@")[0])
    return {sym: sym in exported for sym in HOST_SYMBOLS}


def _as_apk_list(apks: Path | Sequence[Path]) -> list[Path]:
    """Normalize a single APK path or a sequence of paths to a list."""
    if isinstance(apks, (str, Path)):
        return [Path(apks)]
    return [Path(apk) for apk in apks]


def analyze(apks: Path | Sequence[Path]) -> dict:
    """Analyze one APK or a set of split APKs as a single merged host.

    For split installs the classes are spread across base and feature splits.
    Presence is therefore the union across every APK, and each class entry
    records the APK file names that contain it. Native libraries are collected
    from every APK and probed once per library name, using the first APK in
    argument order that provides that library.
    """
    apk_paths = _as_apk_list(apks)
    if not apk_paths:
        raise cc.CemError("no APK provided")

    class_apks: dict[str, set[str]] = {}
    native_sources: dict[str, Path] = {}
    for apk in apk_paths:
        cc.info(f"analyzing {apk}")
        classes = list_dex_classes(apk)
        libs = list_native_libs(apk)
        cc.info(f"dex classes: {len(classes)}; abis: {', '.join(sorted(libs))}")
        for class_name in classes:
            class_apks.setdefault(class_name, set()).add(apk.name)
        for name in sorted(libs.get("arm64-v8a", [])):
            if name in ("libchrome.so", "libmonochrome.so") and name not in native_sources:
                native_sources[name] = apk

    findings = []
    for class_name, kind, label in EXTENSION_CLASSES:
        present_in = sorted(class_apks.get(class_name, ()))
        present = bool(present_in)
        if present and kind == "impl":
            category = "3-present-impl"
        elif present and kind == "factory":
            # Present in every build; the backend behind create() differs.
            category = "2-exists-uninitialized"
        elif present and kind == "stub-surface":
            category = "2-exists-uninitialized"
        elif present:
            category = "1-directly-reusable"
        else:
            category = "4-absent-must-come-from-cem"
        findings.append({
            "class": class_name,
            "label": label,
            "kind": kind,
            "present": present,
            "category": category,
            "apks": present_in,
        })

    symbol_results: dict[str, tuple[str, dict[str, bool]]] = {}
    # Use a repo-relative scratch dir, not tempfile: on Windows under Git
    # Bash a tempdir can be handed to llvm-readelf.exe as a POSIX path.
    scratch = cc.ARTIFACTS_DIR / "so-scratch"
    if native_sources:
        scratch.mkdir(parents=True, exist_ok=True)
    for name, source_apk in native_sources.items():
        with zipfile.ZipFile(source_apk) as zf:
            data = zf.read(f"lib/arm64-v8a/{name}")
        so = scratch / name
        so.write_bytes(data)
        try:
            symbol_results[name] = (source_apk.name, probe_symbols(so))
        finally:
            so.unlink(missing_ok=True)

    # Native symbol availability decides category 5.
    native_findings = []
    for name, (source_apk, result) in symbol_results.items():
        if not result:
            native_findings.append({
                "lib": name,
                "apk": source_apk,
                "note": "symbol inspection unavailable",
            })
            continue
        missing = [s for s, ok in result.items() if not ok]
        native_findings.append({
            "lib": name,
            "apk": source_apk,
            "symbols_present": sum(result.values()),
            "symbols_total": len(result),
            "missing": missing,
            "category": "5-not-attachable-as-separate-lib" if missing else "1-directly-reusable",
        })

    # Only an "impl" class proves the C++/Java extension system was compiled.
    # A stub-surface interface and a factory class are present regardless.
    impl_present = any(f["present"] and f["kind"] == "impl" for f in findings)
    impl_seen = [f["label"] for f in findings
                 if f["present"] and f["kind"] == "impl"]
    summary = {
        "apk": apk_paths[0].name,
        "apks": [apk.name for apk in apk_paths],
        "extension_system_compiled": impl_present,
        "impl_classes_present": impl_seen,
        "conclusion": (
            "host contains the compiled extension system "
            f"(impl classes present: {', '.join(impl_seen)})"
            if impl_present else
            "host does NOT contain the compiled extension system; "
            "engine must supply it and grafting requires replacing stub factories"
        ),
        "classes": findings,
        "native": native_findings,
        # Not part of the report: the merged class universe, consumed by
        # --classes-out and popped before the JSON is written.
        "_all_classes": sorted(class_apks),
    }
    return summary


def render_markdown(result: dict) -> str:
    apks = result.get("apks") or [result["apk"]]
    lines = [f"# Host capability matrix — {' + '.join(apks)}", ""]
    lines.append(f"**Conclusion:** {result['conclusion']}")
    lines.append("")
    lines.append("## Java classes")
    lines.append("")
    if len(apks) > 1:
        lines.append("| class | kind | present | category | apks |")
        lines.append("|---|---|---|---|---|")
        for f in result["classes"]:
            lines.append(
                f"| `{f['class']}` | {f['kind']} | {f['present']} | "
                f"{f['category']} | {', '.join(f.get('apks', []))} |")
    else:
        lines.append("| class | kind | present | category |")
        lines.append("|---|---|---|---|")
        for f in result["classes"]:
            lines.append(f"| `{f['class']}` | {f['kind']} | {f['present']} | {f['category']} |")
    lines.append("")
    lines.append("## Native symbols")
    lines.append("")
    for n in result["native"]:
        lines.append(f"### {n['lib']}")
        if "note" in n:
            lines.append(n["note"])
        else:
            lines.append(f"{n['symbols_present']}/{n['symbols_total']} present — {n['category']}")
            if n["missing"]:
                lines.append("")
                lines.append("Missing:")
                for s in n["missing"]:
                    lines.append(f"- `{s}`")
        lines.append("")
    return "\n".join(lines)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="Analyze an official Chrome APK, or several split APKs merged")
    parser.add_argument(
        "--apk", required=True, action="append", metavar="APK",
        help="APK file to analyze; repeat the flag to merge a base APK and its splits")
    parser.add_argument("--json", help="write JSON report")
    parser.add_argument("--markdown", help="write Markdown report")
    parser.add_argument(
        "--classes-out", metavar="TXT",
        help="write every class name found (one dotted name per line); this is "
             "the host evidence file tools/analysis/extensions_closure.py reads")
    args = parser.parse_args(argv)

    apks = [Path(value) for value in args.apk]
    for apk in apks:
        if not apk.exists():
            cc.error(f"APK not found: {apk}")
            return 1
    try:
        result = analyze(apks)
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    all_classes = result.pop("_all_classes", [])
    if args.classes_out:
        target = Path(args.classes_out)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text("\n".join(all_classes) + "\n", encoding="utf-8",
                          newline="\n")
        cc.ok(f"wrote {len(all_classes)} class names to {args.classes_out}")
    if args.json:
        cc.save_json(Path(args.json), result)
        cc.ok(f"wrote {args.json}")
    if args.markdown:
        cc.write_text(Path(args.markdown), render_markdown(result))
        cc.ok(f"wrote {args.markdown}")
    print(json.dumps(result, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
