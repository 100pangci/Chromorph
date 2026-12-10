# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Compile-check the reference-runtime bootstrap the patch injects.

apply_reference_runtime_patch.py inserts a block of Java into
SplitCompatApplication.java. That code is plain Java touching only
android.content.Context, org.chromium.base.CommandLine and Log -- no part of
the Chromium build graph -- so it can be extracted and compiled here against
tiny stand-ins. That catches the mistakes a text search cannot: a missing
import, a wrong method signature, a brace that swallowed the following method.

It also asserts the two things a passing compile cannot:

  * the bootstrap call site is AFTER CommandLineInitUtil.initCommandLine and
    uses appendSwitchesAndArguments, not CommandLine.init -- init resets the
    switch map and initCommandLine asserts the command line is not yet
    initialized, so the wrong form either discards the flags or trips an
    assert; and
  * the GN asset target uses renaming_sources + renaming_destinations without
    also listing the same files in `sources` (android_assets flattens both and
    emits one output per source, so listing a file twice trips its length
    assertion).

Both hold on the working tree whether or not the patch is currently applied:
if the markers are absent this reports "not applied" and succeeds, because
the requirement is on the generator, which tests the tree that produced it.

    python tools/build/verify_reference_bootstrap.py
    python tools/build/verify_reference_bootstrap.py --verbose
"""

from __future__ import annotations

import argparse
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

SPLIT = (cc.UPSTREAM_DIR / "chromium" / "src" / "chrome" / "android" / "java"
         / "src" / "org" / "chromium" / "chrome" / "browser" / "base"
         / "SplitCompatApplication.java")
CHROME_GN = cc.UPSTREAM_DIR / "chromium" / "src" / "chrome" / "android" / "BUILD.gn"
MARKER = "CEM-REFERENCE-RUNTIME"
HELPER_START = "    private static final String REFERENCE_FLAGS_FILE"
HELPER_END = "// CEM-REFERENCE-RUNTIME end."

# The injected helper uses fully-qualified names (android.content.Context,
# org.chromium.base.CommandLine) plus the bare Log that SplitCompatApplication
# already imports. The stubs mirror those real package paths, so a compile here
# means the same names resolve in the real file.
# Each stub is written as its own file under a real package directory; only the
# imports need to live here, because javac resolves the stub sources off the
# -sourcepath. They mirror the names SplitCompatApplication.java already
# imports, so a compile here means those names resolve in the real file.
PROBE_IMPORTS = """
import android.content.Context;
import org.chromium.base.CommandLine;
import org.chromium.base.Log;
"""


def compile_helpers(verbose: bool) -> list[str]:
    problems = []
    if not SPLIT.exists():
        return []  # upstream not synced; nothing to compile here
    text = SPLIT.read_text(encoding="utf-8", errors="replace")
    if HELPER_START not in text:
        return []  # patch not applied; generator is covered by its own test
    start = text.index(HELPER_START)
    if HELPER_END not in text:
        return ["CEM-REFERENCE-RUNTIME end marker missing in SplitCompatApplication"]
    end = text.index(HELPER_END, start) + len(HELPER_END)
    helpers = text[start:end]
    try:
        javac = cc.java_tool("javac")
    except cc.CemError as exc:
        return [str(exc)]
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        base = root / "org" / "chromium" / "base"
        ctx = root / "android" / "content"
        base.mkdir(parents=True)
        ctx.mkdir(parents=True)
        (base / "Log.java").write_text(
            "package org.chromium.base;\n"
            "public class Log {\n"
            "  public static void i(String t, String m) {}\n"
            "  public static void e(String t, String m, Throwable x) {}\n"
            "}\n", encoding="utf-8")
        (base / "CommandLine.java").write_text(
            "package org.chromium.base;\n"
            "public class CommandLine {\n"
            "  public static CommandLine getInstance() { return new CommandLine(); }\n"
            "  public void appendSwitchesAndArguments(String[] a) {}\n"
            "}\n", encoding="utf-8")
        (ctx / "Context.java").write_text(
            "package android.content;\n"
            "public class Context {\n"
            "  public String getPackageName() { return \"org.cem.reference\"; }\n"
            "  public java.io.File getFilesDir() { return new java.io.File(\"/tmp\"); }\n"
            "  public AssetManager getAssets() { return new AssetManager(); }\n"
            "  public static class AssetManager {\n"
            "    public String[] list(String p) { return new String[0]; }\n"
            "    public java.io.InputStream open(String p) throws java.io.IOException {\n"
            "      return null;\n"
            "    }\n"
            "  }\n"
            "}\n", encoding="utf-8")
        probe_dir = root / "probe"
        probe_dir.mkdir()
        program = ("package probe;\n"
                   + PROBE_IMPORTS
                   + "\npublic class Probe {\n" + helpers + "\n}\n")
        path = probe_dir / "Probe.java"
        path.write_text(program, encoding="utf-8")
        # -sourcepath is required: the stubs are loose .java files beside the
        # probe, and javac only resolves un-compiled imports through it. With
        # an empty sourcepath the probe cannot see org.chromium.base.Log.
        cmd = [str(javac), "-encoding", "UTF-8", "-Xlint:all",
               "-sourcepath", tmp, "-d", tmp, str(path)]
        if verbose:
            cc.info(" ".join(cmd))
        run = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
        if run.returncode != 0:
            problems.append("injected bootstrap does not compile:\n"
                            + (run.stdout + run.stderr)[:4000])
    return problems


def ordering_checks() -> list[str]:
    problems = []
    if not SPLIT.exists():
        return problems
    text = SPLIT.read_text(encoding="utf-8", errors="replace")
    if MARKER not in text:
        return problems
    call = text.find("seedReferenceCommandLineAndExtensions(this);")
    init = text.find("CommandLineInitUtil.initCommandLine(")
    if call < 0:
        return ["bootstrap call site not found though marker is present"]
    if init < 0:
        return ["CommandLineInitUtil.initCommandLine not found"]
    if call < init:
        problems.append(
            "bootstrap call is BEFORE initCommandLine; CommandLine.init() "
            "would reset the switch map and the next initCommandLine asserts "
            "!isInitialized")
    if "appendSwitchesAndArguments" not in text:
        problems.append("bootstrap does not use appendSwitchesAndArguments")
    # CommandLine.init( must not appear inside the injected helper region:
    # that would re-initialize and drop everything already on the line.
    start = text.find(HELPER_START)
    end = text.find(HELPER_END, start) if start >= 0 else -1
    if start >= 0 and end >= 0:
        helpers = text[start:end]
        if "CommandLine.init(" in helpers:
            problems.append("injected helper calls CommandLine.init(), which "
                            "resets the command line")

    gn = CHROME_GN.read_text(encoding="utf-8", errors="replace") if CHROME_GN.exists() else ""
    if MARKER not in gn:
        return problems
    block_start = gn.find('android_assets("cem_reference_assets")')
    if block_start < 0:
        problems.append("android_assets(cem_reference_assets) target missing")
        return problems
    block_end = gn.find("}", block_start)
    block = gn[block_start:block_end]
    if "renaming_sources" not in block or "renaming_destinations" not in block:
        problems.append("android_assets target lacks renaming_* fields")
    # The bootstrap finds the fixture with
    # AssetManager.list("cem-reference/extensions"), so the destination paths
    # the staging tool writes must be zip paths rooted at that prefix. The
    # destination travels renaming_destinations -> assets build config ->
    # write_build_config.py (zipPath "excluding assets/ prefix") ->
    # apkbuilder.py, which joins 'assets/' + dest_path. A destination already
    # starting with "assets/" therefore becomes assets/assets/... and the
    # bootstrap finds nothing. Assert the generator's output shape here so a
    # future edit cannot silently move the fixture.
    gni_path = (CHROME_GN.parent / "cem_reference_assets"
                / "cem_reference_assets.gni")
    if gni_path.exists():
        gni = gni_path.read_text(encoding="utf-8", errors="replace")
        dest_start = gni.find("cem_reference_asset_outputs = [")
        if dest_start < 0:
            problems.append("staged .gni has no output list")
        else:
            dest_block = gni[dest_start:gni.find("]", dest_start)]
            for line in dest_block.splitlines():
                s = line.strip().strip('",')
                if not s or s.startswith("#") or s.startswith("cem_"):
                    continue
                if not s.startswith("cem-reference/extensions/"):
                    problems.append(
                        f"staged asset destination {s!r} is not under "
                        "cem-reference/extensions/; AssetManager.list() in the "
                        "bootstrap would not find it")
                if s.startswith("assets/"):
                    problems.append(
                        f"staged asset destination {s!r} starts with "
                        "'assets/'; renaming_destinations are zip paths joined "
                        "onto the assets root, so that would nest it one level "
                        "too deep")
    # `sources =` at the top level of this block would double-list the files.
    for line in block.splitlines():
        stripped = line.strip()
        if stripped.startswith("sources ="):
            problems.append("android_assets target sets `sources` alongside "
                            "renaming_sources; android_assets flattens both and "
                            "asserts renaming lengths")
    # GN has no file-existence function at all: `gn help exists` and
    # `gn help file_exists` both answer "No help" on GN 2616 (the build host's
    # binary). An earlier version of this checker asserted `file_exists` was
    # the right builtin; that was wrong and cost two failed `gn gen` runs.
    # The only sound form is an unconditional import of a file the staging
    # script always writes.
    injected = gn[gn.find(MARKER):] if MARKER in gn else ""
    # Comments explain why those functions are not used and must not be read
    # as calls; only executable lines matter.
    code_lines = [ln for ln in injected.splitlines()
                  if not ln.strip().startswith("#")]
    code = "\n".join(code_lines)
    if "exists(" in code.replace("file_exists(", ""):
        problems.append("injected GN calls exists(); GN 2616 has no such "
                        "builtin and gn gen fails with 'Unknown function'")
    if "file_exists(" in code:
        problems.append("injected GN calls file_exists(); GN 2616 has no such "
                        "builtin and gn gen fails with 'Unknown function'")
    if "cem_reference_assets.gni" in code and "import(" not in code:
        problems.append("injected GN names the .gni without importing it")
    return problems


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args(argv)
    try:
        applied = SPLIT.exists() and MARKER in SPLIT.read_text(
            encoding="utf-8", errors="replace")
        problems = ordering_checks() + compile_helpers(args.verbose)
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    if problems:
        for p in problems:
            cc.error(p)
        return 1
    if not applied:
        cc.ok("reference bootstrap not applied in this tree (nothing to verify)")
    else:
        cc.ok("reference bootstrap ordering and Java compile are sound")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
