# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Apply the reference-runtime bootstrap patch to the staged Chromium checkout.

The reference runtime (org.cem.engine) is the only build that starts with the
extension system enabled and a test extension preloaded. Neither change belongs
in the LSPosed module or in any artifact a user installs, and neither requires a
device security change: the bootstrap file lives in the app's own private
directory and the test extension ships inside the app's own APK.

Prerequisite
------------
This patch does NOT define ``extensions_features::kEnableExtensionsAndroid``.
That feature is added by Thorium's ``android-extensions-support.patch``, which
is part of the ``cem-minimal-extensions`` stack. Apply that stack first (or at
least that patch); the reference build is meaningless without the extension
system compiled in. The script checks for the feature and refuses to run
otherwise, so a missing prerequisite is a build failure rather than a runtime
puzzle ("why does --enable-features do nothing?").

Bootstrap ordering (why append, not init)
-----------------------------------------
``CommandLine.init(String[])`` sets ``isInitialized()`` and RESETS the switch
map; ``CommandLineInitUtil.initCommandLine`` asserts that the command line is
not initialized yet. So anything the bootstrap adds must be appended *after*
``initCommandLine`` runs, through
``CommandLine.getInstance().appendSwitchesAndArguments(...)``. An earlier
revision called ``CommandLine.init`` before the upstream call, which both
tripped that assert on the next line and discarded the switches it had just
queued.

    python tools/build/apply_reference_runtime_patch.py            # apply
    python tools/build/apply_reference_runtime_patch.py --check    # verify present
    python tools/build/apply_reference_runtime_patch.py --revert   # remove
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

SRC = cc.UPSTREAM_DIR / "chromium" / "src"

MARKER = "CEM-REFERENCE-RUNTIME"

# ---------------------------------------------------------------------------
# Prerequisite: the extension feature must exist in the tree.
# ---------------------------------------------------------------------------
EXTERNAL_FEATURES = SRC / "extensions" / "common" / "external_extension_features.cc"
FEATURE_DECL = SRC / "extensions" / "common" / "extension_features.h"

# ---------------------------------------------------------------------------
# 1. Bootstrap the command line and unpack the test extension, after
#    initCommandLine has run.
# ---------------------------------------------------------------------------
SPLIT = (SRC / "chrome" / "android" / "java" / "src" / "org" / "chromium"
         / "chrome" / "browser" / "base" / "SplitCompatApplication.java")
SPLIT_ANCHOR = """            CommandLineInitUtil.initCommandLine(
                    COMMAND_LINE_FILE, SplitCompatApplication::shouldUseDebugFlags);
"""
SPLIT_AFTER = """            PathUtils.setPrivateDataDirectorySuffix(PRIVATE_DATA_DIRECTORY_SUFFIX);
"""
SPLIT_INSERT = SPLIT_ANCHOR + f"""            // {MARKER} begin.
            // Appended after initCommandLine: CommandLine.init() resets the
            // switch map and CommandLineInitUtil asserts !isInitialized(), so
            // bootstrap flags must join the already-initialized command line
            // rather than starting a new one. Sources are the app's own
            // private directory -- a user-build device denies /data/local
            // (SELinux untrusted_app -> system_data_file) and changing that
            // policy is out of scope.
            seedReferenceCommandLineAndExtensions(this);
            // {MARKER} end.
"""

HELPER = f"""
    // {MARKER} begin.
    private static final String REFERENCE_FLAGS_FILE = "cem-reference-flags.txt";
    private static final String REFERENCE_EXTENSION_ASSET = "cem-reference/extensions";

    /**
     * Appends switches from filesDir/cem-reference-flags.txt and one
     * --load-extension for each extension extracted from
     * assets/cem-reference/extensions into filesDir/cem/extensions.
     *
     * <p>Must run after CommandLineInitUtil.initCommandLine. Both
     * locations are inside this app's own data directory, so no device
     * permission or SELinux change is involved. A missing flags file or missing
     * assets make this a no-op: the runtime then behaves exactly like an
     * ordinary build, except that --enable-features=... in the flags
     * file still applies.
     */
    private static void seedReferenceCommandLineAndExtensions(
            android.content.Context context) {{
        try {{
            java.util.ArrayList<String> args = new java.util.ArrayList<>();
            java.io.File flagsFile =
                    new java.io.File(context.getFilesDir(), REFERENCE_FLAGS_FILE);
            if (flagsFile.isFile()) {{
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.FileReader(flagsFile))) {{
                    String line;
                    while ((line = reader.readLine()) != null) {{
                        line = line.trim();
                        if (!line.isEmpty() && !line.startsWith("#")) {{
                            args.add(line);
                        }}
                    }}
                }}
            }}
            java.io.File extensionRoot =
                    new java.io.File(context.getFilesDir(), "cem/extensions");
            extractReferenceExtensions(context, extensionRoot);
            java.io.File[] dirs = extensionRoot.listFiles();
            if (dirs != null) {{
                java.util.Arrays.sort(dirs);
                for (java.io.File dir : dirs) {{
                    if (dir.isDirectory()
                            && new java.io.File(dir, "manifest.json").isFile()) {{
                        args.add("--load-extension=" + dir.getAbsolutePath());
                    }}
                }}
            }}
            if (!args.isEmpty()) {{
                org.chromium.base.CommandLine.getInstance()
                        .appendSwitchesAndArguments(args.toArray(new String[0]));
                Log.i("CEM", "reference runtime bootstrap: "
                        + args.size() + " switch(es) appended");
            }}
        }} catch (Throwable t) {{
            Log.e("CEM", "reference runtime bootstrap failed", t);
        }}
    }}

    /**
     * Unpacks assets/cem-reference/extensions into the given directory.
     *
     * <p>Rewritten on every start: the assets are small text files, and a stale
     * copy from a previous build would silently test the previous extension.
     */
    private static void extractReferenceExtensions(
            android.content.Context context, java.io.File root) {{
        try {{
            String[] entries = context.getAssets().list(REFERENCE_EXTENSION_ASSET);
            if (entries == null || entries.length == 0) {{
                return;
            }}
            java.util.Arrays.sort(entries);
            deleteRecursively(root);
            for (String extensionName : entries) {{
                copyAssetDir(context,
                        REFERENCE_EXTENSION_ASSET + "/" + extensionName,
                        new java.io.File(root, extensionName));
            }}
        }} catch (java.io.IOException e) {{
            Log.e("CEM", "cannot extract reference extensions", e);
        }}
    }}

    /**
     * Copies one asset subtree. AssetManager.list returns an empty array
     * for both a leaf file and an empty directory; the fixture has no empty
     * directories, so an empty list means "file" and copyAssetFile
     * fails loudly if that ever stops being true.
     */
    private static void copyAssetDir(
            android.content.Context context, String assetPath, java.io.File dir)
            throws java.io.IOException {{
        String[] children = context.getAssets().list(assetPath);
        if (children == null || children.length == 0) {{
            copyAssetFile(context, assetPath, dir);
            return;
        }}
        if (!dir.isDirectory() && !dir.mkdirs()) {{
            throw new java.io.IOException("cannot create " + dir);
        }}
        for (String child : children) {{
            String childAsset = assetPath + "/" + child;
            java.io.File childFile = new java.io.File(dir, child);
            String[] grandchildren = context.getAssets().list(childAsset);
            if (grandchildren != null && grandchildren.length > 0) {{
                copyAssetDir(context, childAsset, childFile);
            }} else {{
                copyAssetFile(context, childAsset, childFile);
            }}
        }}
    }}

    private static void copyAssetFile(
            android.content.Context context, String assetPath, java.io.File file)
            throws java.io.IOException {{
        java.io.File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {{
            throw new java.io.IOException("cannot create " + parent);
        }}
        try (java.io.InputStream in = context.getAssets().open(assetPath);
             java.io.OutputStream out = new java.io.FileOutputStream(file)) {{
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {{
                out.write(buf, 0, n);
            }}
        }}
    }}

    private static void deleteRecursively(java.io.File file) {{
        if (file == null || !file.exists()) {{
            return;
        }}
        java.io.File[] children = file.listFiles();
        if (children != null) {{
            for (java.io.File child : children) {{
                deleteRecursively(child);
            }}
        }}
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }}
    // {MARKER} end.
"""

SPLIT_HELPER_ANCHOR = """    private static Boolean shouldUseDebugFlags() {
"""

# ---------------------------------------------------------------------------
# 2. Ship the test extension as APK assets.
#
#    android_assets has no "outputs" parameter (build/config/android/rules.gni
#    around line 933 takes sources/deps/disable_compression/treat_as_locale_paks/
#    renaming_sources/renaming_destinations). The staged files live under
#    chrome/android/cem_reference_assets/ -- deliberately outside java/res/,
#    which is a compiled resource root -- and are mapped to
#    cem-reference/extensions/<name>/... with renaming_*; the explicit source
#    list is generated by tools/build/stage_reference_extension.py, so GN never
#    expands a glob over a directory that might be absent.
# ---------------------------------------------------------------------------
CHROME_BUILD_GN = SRC / "chrome" / "android" / "BUILD.gn"
NON_PAK_ANCHOR = """  java_group("chrome_public_non_pak_assets") {
    deps = [
      "//chrome/android/webapk/libs/runtime_library:runtime_library_assets",
    ]
  }
"""
NON_PAK_NEW = f"""  java_group("chrome_public_non_pak_assets") {{
    deps = [
      "//chrome/android/webapk/libs/runtime_library:runtime_library_assets",
      # {MARKER}: the reference runtime preloads a test extension. The files
      # are copied into //chrome/android/cem_reference_assets by
      # tools/build/stage_reference_extension.py before gn gen; the explicit
      # list beside them is generated so GN never globs at generation time.
      "//chrome/android:cem_reference_assets",
    ]
  }}

  # {MARKER}: test-extension assets for the reference runtime only.
  #
  # The import is unconditional because GN has no file-existence function.
  # `exists()` and `file_exists()` are both unbuilt-in in GN 2616 (checked
  # against the build host's gn: `gn help exists` and `gn help file_exists`
  # both say "No help"), so a guard around this import fails `gn gen` with
  # "Unknown function". stage_reference_extension.py therefore always writes
  # the .gni, falling back to empty lists when no fixture is staged, and
  # android_assets accepts empty renaming lists (no sources -> no action).
  import("//chrome/android/cem_reference_assets/cem_reference_assets.gni")

  android_assets("cem_reference_assets") {{
    # Only renaming_sources, not sources + renaming_sources:
    # android_assets flattens both into one list and emits one output entry
    # per source, so naming a file in both doubles it and trips
    # renaming_sources.length != renaming_destinations.length.
    renaming_sources = cem_reference_asset_sources
    renaming_destinations = cem_reference_asset_outputs
    disable_compression = true
  }}
"""


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


def _write(path: Path, text: str) -> None:
    path.write_text(text, encoding="utf-8", newline="\n")


def feature_present() -> bool:
    """True when the Android extension feature exists in the tree.

    It is added by Thorium's android-extensions-support.patch, not by this
    script. Check both the declaration and the (possibly generated) definition
    site so a partial patch application is caught too.
    """
    if not FEATURE_DECL.exists():
        return False
    if "kEnableExtensionsAndroid" not in _read(FEATURE_DECL):
        return False
    for candidate in (SRC / "extensions" / "common" / "extension_features.cc",
                      EXTERNAL_FEATURES):
        if candidate.exists() and "kEnableExtensionsAndroid" in _read(candidate):
            return True
    return False


def apply(check_only: bool = False) -> int:
    problems = []
    for path in (SPLIT, CHROME_BUILD_GN):
        if not path.exists():
            problems.append(f"missing {cc.rel(path)} (run sync-upstream "
                            "--chromium-full first)")
    if problems:
        for p in problems:
            cc.error(p)
        return 1
    if not feature_present():
        cc.error(
            "extensions_features::kEnableExtensionsAndroid is not in the tree. "
            "It is added by Thorium's android-extensions-support.patch; apply "
            "the cem-minimal-extensions stack first "
            "(python tools/sync/apply_patches.py --apply --stack "
            "cem-minimal-extensions). Without it, --enable-features="
            "EnableExtensionsAndroid would be accepted by the command line and "
            "then ignored, and the reference build would not contain the "
            "extension system at all.")
        return 1

    split = _read(SPLIT)
    chrome_gn = _read(CHROME_BUILD_GN)
    want_split = MARKER in split and "appendSwitchesAndArguments" in split
    want_assets = "cem_reference_assets" in chrome_gn
    if check_only:
        if want_split and want_assets:
            cc.ok("reference-runtime patch is applied")
            return 0
        cc.error("reference-runtime patch is not applied")
        return 1

    if not want_split:
        if SPLIT_INSERT in split:
            cc.error(f"{cc.rel(SPLIT)}: marker present but bootstrap shape "
                     "unexpected; revert and re-apply")
            return 1
        if SPLIT_ANCHOR not in split:
            cc.error(f"{cc.rel(SPLIT)}: initCommandLine anchor not found; "
                     "the checkout may have drifted from 159.0.8154.58")
            return 1
        if SPLIT_HELPER_ANCHOR not in split:
            cc.error(f"{cc.rel(SPLIT)}: shouldUseDebugFlags anchor not found")
            return 1
        split = split.replace(SPLIT_ANCHOR, SPLIT_INSERT, 1)
        split = split.replace(SPLIT_HELPER_ANCHOR,
                              HELPER + SPLIT_HELPER_ANCHOR, 1)
        if "import org.chromium.base.CommandLine;" not in split:
            split = split.replace(
                "import org.chromium.base.CommandLineInitUtil;",
                "import org.chromium.base.CommandLine;\n"
                "import org.chromium.base.CommandLineInitUtil;", 1)
        _write(SPLIT, split)
        cc.ok(f"added reference bootstrap to {cc.rel(SPLIT)}")

    if not want_assets:
        if NON_PAK_ANCHOR not in chrome_gn:
            cc.error(f"{cc.rel(CHROME_BUILD_GN)}: non_pak_assets anchor not found")
            return 1
        chrome_gn = chrome_gn.replace(NON_PAK_ANCHOR, NON_PAK_NEW, 1)
        _write(CHROME_BUILD_GN, chrome_gn)
        cc.ok(f"added reference asset target to {cc.rel(CHROME_BUILD_GN)}")

    return 0


def _gn_block_span(text: str) -> tuple[int, int] | None:
    """Returns (start, end) of the injected GN `if`-block, or None.

    Marker-based removal, not exact-template matching: when the template
    changes between versions, an older injected block no longer equals the
    current template and an exact match silently leaves it behind. That
    happened on the build host: `revert` reported success while the old
    `exists(...)` target survived, and `gn gen` kept failing.

    Walks back from the target declaration to the enclosing `if (`, includes
    the contiguous marker comment lines above it, and brace-matches through
    `} else { ... }` (an `if` body ending where an `else` follows is not the
    end of the construct).
    """
    target = 'android_assets("cem_reference_assets")'
    idx = text.find(target)
    if idx < 0:
        return None
    if_idx = text.rfind("if (", 0, idx)
    if if_idx < 0:
        return None
    start = if_idx
    # Absorb the comment block above the `if`, but only up to (and including)
    # the marker line -- the block ends there, and any earlier comment belongs
    # to whatever upstream code precedes it.
    #
    # Walk to the *previous* physical line each iteration: `start` sits on the
    # `if` line, so the newline at rfind("\n", 0, start) ends the line above.
    # The earlier version used that newline as the start of the previous line,
    # which handed back this line's own indentation, saw a blank line, and
    # stopped before absorbing anything.
    while start > 0:
        above_nl = text.rfind("\n", 0, start)
        if above_nl < 0:
            break  # no line above; this is the first line of the file
        prev_nl = text.rfind("\n", 0, above_nl)
        line_start = prev_nl + 1
        line = text[line_start:above_nl]
        if line.strip().startswith("#"):
            start = line_start
            if MARKER in line:
                # Absorbed the marker line; the injected header starts here.
                break
        else:
            break
    depth = 0
    i = if_idx
    while i < len(text):
        c = text[i]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                rest = text[i + 1:].lstrip()
                if rest.startswith("else"):
                    # `}` closed the if-body but the construct continues.
                    brace = text.index("{", i + 1)
                    depth = 1
                    i = brace + 1
                    continue
                end = i + 1
                while end < len(text) and text[end] in "\r\n":
                    end += 1
                return start, end
        i += 1
    return None


def revert() -> int:
    if SPLIT.exists():
        text = _read(SPLIT)
        begin = f"// {MARKER} begin."
        endm = f"// {MARKER} end."
        # Two marker-delimited regions exist: the call-site insert and the
        # helper block. Remove them one at a time from the start, because each
        # removal shifts the offsets of the later one.
        while begin in text:
            b = text.find(begin)
            e = text.find(endm, b)
            if e < 0:
                cc.error(f"{cc.rel(SPLIT)}: marker begin without end; clean "
                         "the checkout instead")
                return 1
            e = text.find("\n", e) + 1
            text = text[:b] + text[e:]
        # The import was added in front of CommandLineInitUtil's import; undo
        # it whether or not markers remained after the block removals.
        text = text.replace(
            "import org.chromium.base.CommandLine;\n"
            "import org.chromium.base.CommandLineInitUtil;",
            "import org.chromium.base.CommandLineInitUtil;", 1)
        text = text.replace(
            "import org.chromium.base.CommandLine;\r\n"
            "import org.chromium.base.CommandLineInitUtil;",
            "import org.chromium.base.CommandLineInitUtil;", 1)
        _write(SPLIT, text)
        cc.ok(f"reverted {cc.rel(SPLIT)}")

    if CHROME_BUILD_GN.exists():
        text = _read(CHROME_BUILD_GN)
        # Remove the dep entry added to the non_pak_assets group, together with
        # every comment line that belongs to it. The marker line is the *first*
        # of several injected comment lines, so removal starts there and must
        # extend through the dep line -- anchoring on the marker line alone
        # leaves the following comment lines (which also contain the string
        # `cem_reference_assets`) behind, and the "fully removed" assertion
        # then fails.
        dep_marker = f"# {MARKER}: the reference runtime preloads a test extension."
        if dep_marker in text:
            ms = text.find(dep_marker)
            line_start = text.rfind("\n", 0, ms) + 1
            dep_line = '"//chrome/android:cem_reference_assets",'
            de = text.find(dep_line, ms)
            if de < 0:
                cc.error(f"{cc.rel(CHROME_BUILD_GN)}: dep marker without the "
                         "dep line; clean the checkout instead")
                return 1
            de = text.find("\n", de) + 1
            text = text[:line_start] + text[de:]
        span = _gn_block_span(text)
        if span is not None:
            start, end = span
            text = text[:start] + text[end:]
        if MARKER in text or "cem_reference_assets" in text:
            cc.error(f"{cc.rel(CHROME_BUILD_GN)}: could not fully remove the "
                     "injected asset target; clean the checkout instead")
            return 1
        _write(CHROME_BUILD_GN, text)
        cc.ok(f"reverted {cc.rel(CHROME_BUILD_GN)}")
    return 0


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--check", action="store_true")
    p.add_argument("--revert", action="store_true")
    args = p.parse_args(argv)
    try:
        if args.revert:
            return revert()
        return apply(check_only=args.check)
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
