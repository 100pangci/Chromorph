# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Wire the productive engine host into the staged Chromium checkout.

The engine host is a Chromium APK whose package is org.cem.enginehost. It
needs four things that are not part of the upstream Android build:

1. SplitCompatApplication bootstrap: append the engine switches (most
   importantly --enable-features=EnableExtensionsAndroid) after
   initCommandLine has run, and --load-extension for unpacked extensions in
   the app's own data directory.
2. AndroidManifest.xml: declare the exported IPC service that the LSPosed
   module binds to. AuthPolicy authenticates the Binder caller; exported only
   makes the endpoint reachable.
3. chrome/android/BUILD.gn: compile the engine host's Java sources (IPC
   service, native runtime, JNI bridge and the shared framed protocol) into
   chrome_java, add the JNI bridge to chrome_jni_headers (one jni_zero srcjar
   per Java compilation), and include the caller ACL asset.
4. chrome/browser/BUILD.gn: link the native JNI bridge, which reads the real
   extensions::ExtensionRegistry through the profile this process created.

Every site is guarded by cem_enginehost_build (declared in
//engine/chromium/enginehost_build.gni), so the reference runtime build and
any other Chromium build in this checkout are unchanged. All inserts carry
CEM-ENGINEHOST-RUNTIME begin/end markers so --revert is exact.

    python tools/build/apply_enginehost_patch.py            # apply
    python tools/build/apply_enginehost_patch.py --check    # verify present
    python tools/build/apply_enginehost_patch.py --revert   # remove
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

SRC = cc.UPSTREAM_DIR / "chromium" / "src"

MARKER = "CEM-ENGINEHOST-RUNTIME"

SPLIT = (SRC / "chrome" / "android" / "java" / "src" / "org" / "chromium"
         / "chrome" / "browser" / "base" / "SplitCompatApplication.java")
MANIFEST = SRC / "chrome" / "android" / "java" / "AndroidManifest.xml"
CHROME_GN = SRC / "chrome" / "android" / "BUILD.gn"
BROWSER_GN = SRC / "chrome" / "browser" / "BUILD.gn"
PROGUARD = SRC / "chrome" / "android" / "proguard" / "main.flags"

# ---------------------------------------------------------------------------
# 1. Command line bootstrap and unpacked-extension directory.
# ---------------------------------------------------------------------------
SPLIT_ANCHOR = """            CommandLineInitUtil.initCommandLine(
                    COMMAND_LINE_FILE, SplitCompatApplication::shouldUseDebugFlags);
"""
SPLIT_INSERT = SPLIT_ANCHOR + f"""            // {MARKER} begin.
            // Appended after initCommandLine for the same reason as the
            // reference-runtime bootstrap: CommandLine.init() resets the
            // switch map, so these flags must join the initialized command
            // line. The helper is a no-op outside org.cem.enginehost.
            seedEngineHostCommandLineAndExtensions(this);
            // {MARKER} end.
"""

HELPER = f"""    // {MARKER} begin.
    private static final String ENGINEHOST_FLAGS_FILE = "cem-enginehost-flags.txt";
    private static final String ENGINEHOST_EXTENSIONS_DIR = "cem/extensions";

    /**
     * Appends the engine host's switches after initCommandLine has run.
     *
     * <p>Runs only in the productive engine host package. The extension
     * feature is always enabled: this APK exists to run the native Android
     * extension system, and an engine host without it could not serve a
     * single extension request. Optional flags and unpacked extensions live
     * in the app's own data directory, so no device permission or SELinux
     * change is involved.
     *
     * <p>The flags file is read line by line; blank lines and # comments are
     * ignored. A --enable-features line is extended with
     * EnableExtensionsAndroid instead of adding a second --enable-features
     * switch, which would overwrite the first one.
     */
    private static void seedEngineHostCommandLineAndExtensions(
            android.content.Context context) {{
        if (!"org.cem.enginehost".equals(context.getPackageName())) {{
            return;
        }}
        try {{
            java.util.ArrayList<String> args = new java.util.ArrayList<>();
            boolean enableFeaturesSeen = false;
            java.io.File flagsFile =
                    new java.io.File(context.getFilesDir(), ENGINEHOST_FLAGS_FILE);
            if (flagsFile.isFile()) {{
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.FileReader(flagsFile))) {{
                    String line;
                    while ((line = reader.readLine()) != null) {{
                        line = line.trim();
                        if (line.isEmpty() || line.startsWith("#")) {{
                            continue;
                        }}
                        if (line.startsWith("--enable-features=")) {{
                            enableFeaturesSeen = true;
                            if (!line.contains("EnableExtensionsAndroid")) {{
                                line = line + ",EnableExtensionsAndroid";
                            }}
                        }}
                        args.add(line);
                    }}
                }}
            }}
            if (!enableFeaturesSeen) {{
                args.add("--enable-features=EnableExtensionsAndroid");
            }}
            java.io.File extensionRoot =
                    new java.io.File(context.getFilesDir(), ENGINEHOST_EXTENSIONS_DIR);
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
            org.chromium.base.CommandLine.getInstance()
                    .appendSwitchesAndArguments(args.toArray(new String[0]));
            Log.i("CEM", "engine host bootstrap: "
                    + args.size() + " switch(es) appended");
        }} catch (Throwable t) {{
            Log.e("CEM", "engine host bootstrap failed", t);
        }}
    }}
    // {MARKER} end.
"""

SPLIT_HELPER_ANCHOR = """    private static Boolean shouldUseDebugFlags() {
"""

# ---------------------------------------------------------------------------
# 2. The exported IPC service.
#
#    manifest_package is the jinja variable chrome_public_apk_tmpl.gni feeds
#    into AndroidManifest.xml; it equals chrome_public_manifest_package, so
#    only the engine host APK declares the service.
# ---------------------------------------------------------------------------
MANIFEST_ANCHOR = """        {% block extra_application_attributes %}{% endblock %}>

        {% if channel in ['canary', 'dev', 'default'] %}
"""
MANIFEST_INSERT = f"""        {{% block extra_application_attributes %}}{{% endblock %}}>
        {{# {MARKER} begin. #}}
        {{% if manifest_package == 'org.cem.enginehost' %}}
        <!-- Productive engine host IPC endpoint. AuthPolicy resolves the
             Binder calling UID to a package and signing certificate and
             compares both with assets/engine-host/acl.properties; being
             exported only makes the endpoint reachable, not usable. -->
        <service
            android:name="org.cem.enginehost.EngineIpcService"
            android:exported="true">
            <intent-filter>
                <action android:name="org.cem.enginehost.IPC" />
            </intent-filter>
        </service>
        {{% endif %}}
        {{# {MARKER} end. #}}

        {{% if channel in ['canary', 'dev', 'default'] %}}
"""

# ---------------------------------------------------------------------------
# 3. chrome/android/BUILD.gn.
# ---------------------------------------------------------------------------
CHROME_GN_IMPORT_ANCHOR = (
    'import("//components/supervised_user/buildflags.gni")\n')
CHROME_GN_IMPORT_INSERT = CHROME_GN_IMPORT_ANCHOR + f"""
# {MARKER} begin.
# Engine host sources are compiled into chrome_java only in the productive
# engine host build; the source list and the build switch are declared next to
# the native bridge in //engine/chromium.
import("//engine/chromium/cem_enginehost_java_sources.gni")
import("//engine/chromium/enginehost_build.gni")
# {MARKER} end.
"""

CHROME_JAVA_ANCHOR = '    srcjar_deps += [ ":chrome_jni_headers" ]\n'
CHROME_JAVA_INSERT = CHROME_JAVA_ANCHOR + f"""
    # {MARKER} begin.
    # The IPC service, the runtime seam, the native runtime and the framed
    # protocol are part of the engine host APK. The JNI holder class comes
    # from :chrome_jni_headers, which EngineHostBridge.java joins below; a
    # separate generate_jni target would add a second placeholder GEN_JNI to
    # this Java compilation and turbine rejects the duplicate class.
    if (cem_enginehost_build) {{
      sources += cem_enginehost_java_sources
    }}
    # {MARKER} end.
"""

CHROME_JNI_HEADERS_HEADER = '  generate_jni("chrome_jni_headers") {\n'
CHROME_JNI_HEADERS_INSERT = f"""    # {MARKER} begin.
    # EngineHostBridge.java joins the one jni_zero srcjar chrome_java already
    # compiles. See the chrome_java block above: a second generate_jni srcjar
    # in the same Java compilation emits a duplicate org/jni_zero/GEN_JNI.java.
    if (cem_enginehost_build) {{
      sources += [ "//engine/chromium/java/src/org/cem/enginehost/EngineHostBridge.java" ]
    }}
    # {MARKER} end.
"""

ASSET_GROUP_HEADER = '  java_group("chrome_public_non_pak_assets") {'
ASSET_GROUP_INSERT = f"""    # {MARKER} begin.
    # The caller ACL ships inside the APK; AuthPolicy reads it from assets and
    # denies every caller when it is absent.
    if (cem_enginehost_build) {{
      deps += [ "//engine/chromium:cem_enginehost_assets" ]
    }}
    # {MARKER} end.
"""

# ---------------------------------------------------------------------------
# 3b. R8 keep rules.
#
#    EngineRuntimeFactory finds NativeEngineRuntime with Class.forName: the
#    transport-only shell does not compile that class, so no direct reference
#    may exist at compile time. R8 rewrites the Class.forName string together
#    with the class name, so the class is still found -- but its static
#    "create" method is renamed and getMethod("create") fails at runtime
#    (observed on the first real device run). jni_zero likewise resolves
#    EngineHostBridge by its binary name, which obfuscation also breaks.
#    Both classes must keep their names and the reflected/JNI members.
# ---------------------------------------------------------------------------
PROGUARD_INSERT = f"""
# {MARKER} begin.
# The transport shell selects NativeEngineRuntime by binary name at runtime;
# R8 rewrites the Class.forName string along with the class, but would also
# rename its @NativeMethods holder's JNI-visible members.
-keep class org.cem.enginehost.NativeEngineRuntime {{
  public static *** create(android.content.Context);
}}
# jni_zero registers native methods on these classes by their binary names and
# method names; renaming either makes registration point at nothing.
-keep class org.cem.enginehost.EngineHostBridge {{ *; }}
-keep interface org.cem.enginehost.EngineHostBridge$Natives {{ *; }}
# {MARKER} end.
"""

# ---------------------------------------------------------------------------
# 4. chrome/browser/BUILD.gn.
# ---------------------------------------------------------------------------
BROWSER_GN_IMPORT_ANCHOR = 'import("//crypto/features.gni")\n'
BROWSER_GN_IMPORT_INSERT = BROWSER_GN_IMPORT_ANCHOR + f"""
# {MARKER} begin.
import("//engine/chromium/enginehost_build.gni")
# {MARKER} end.
"""

BROWSER_DEPS_ANCHOR = '  public_deps += [ ":core" ]\n'
BROWSER_DEPS_INSERT = BROWSER_DEPS_ANCHOR + f"""
  # {MARKER} begin.
  # The JNI bridge reads the real extensions::ExtensionRegistry through the
  # profile browser startup created. Linked only into the engine host build.
  # public_deps, not deps: the target's deps list is assigned further down and
  # GN has no implicit zero value, so `deps +=` here would be undefined.
  if (cem_enginehost_build) {{
    public_deps += [ "//engine/chromium:cem_enginehost_native" ]
  }}
  # {MARKER} end.
"""


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


def _write(path: Path, text: str) -> None:
    path.write_text(text, encoding="utf-8", newline="\n")


def _insert_after_sources_list(text: str, header: str,
                               block: str) -> str | None:
    """Appends block after the `sources = [ ... ]` list of the target at header.

    Used for chrome_jni_headers, whose source list is hundreds of lines long
    and changes upstream. The list has no nested brackets, so the first
    four-space `]` line after the assignment is its terminator.
    """
    idx = text.find(header)
    if idx < 0:
        return None
    start = text.find("    sources = [\n", idx)
    if start < 0:
        return None
    end = text.find("\n    ]\n", start)
    if end < 0:
        return None
    pos = end + len("\n    ]\n")
    return text[:pos] + block + text[pos:]


def _insert_before_group_close(text: str, header: str,
                               block: str) -> str | None:
    """Inserts block before the closing brace of the block opened at header.

    The assets group is small and one-level, but inserting by exact template
    would break as soon as the reference patch (which also touches this group)
    changes it. Finding the matching brace keeps both patches independent.
    """
    idx = text.find(header)
    if idx < 0:
        return None
    brace = text.find("{", idx)
    if brace < 0:
        return None
    depth = 0
    i = brace
    while i < len(text):
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                line_start = text.rfind("\n", 0, i) + 1
                return text[:line_start] + block + text[line_start:]
        i += 1
    return None


def _marked_regions_present(path: Path) -> bool:
    # The comment syntax differs per file (// in Java, {# in the manifest,
    # # in GN), so match the marker itself.
    return f"{MARKER} begin." in _read(path)


def apply(check_only: bool = False) -> int:
    problems = []
    for path in (SPLIT, MANIFEST, CHROME_GN, BROWSER_GN):
        if not path.exists():
            problems.append(f"missing {cc.rel(path)} (run sync-upstream "
                            "--chromium-full first)")
    for staged in (SRC / "engine" / "chromium" / "BUILD.gn",
                   SRC / "engine" / "chromium" / "enginehost_build.gni",
                   SRC / "engine" / "chromium" / "cem_enginehost_java_sources.gni"):
        if not staged.exists():
            problems.append(f"missing {cc.rel(staged)}; run build_engine.py "
                            "once (it stages //engine into the checkout) or "
                            "stage the repository's engine/ directory")
    if problems:
        for problem in problems:
            cc.error(problem)
        return 1

    applied = all(_marked_regions_present(path) for path in
                  (SPLIT, MANIFEST, CHROME_GN, BROWSER_GN, PROGUARD))
    if check_only:
        if applied:
            cc.ok("engine-host patch is applied")
            return 0
        cc.error("engine-host patch is not applied")
        return 1

    split = _read(SPLIT)
    if f"// {MARKER} begin." not in split:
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
        _write(SPLIT, split)
        cc.ok(f"added engine-host bootstrap to {cc.rel(SPLIT)}")

    manifest = _read(MANIFEST)
    if f"# {MARKER} begin." not in manifest:
        if MANIFEST_ANCHOR not in manifest:
            cc.error(f"{cc.rel(MANIFEST)}: application anchor not found")
            return 1
        manifest = manifest.replace(MANIFEST_ANCHOR, MANIFEST_INSERT, 1)
        _write(MANIFEST, manifest)
        cc.ok(f"declared the IPC service in {cc.rel(MANIFEST)}")

    chrome_gn = _read(CHROME_GN)
    if f"# {MARKER} begin." not in chrome_gn:
        if CHROME_GN_IMPORT_ANCHOR not in chrome_gn:
            cc.error(f"{cc.rel(CHROME_GN)}: import anchor not found")
            return 1
        if CHROME_JAVA_ANCHOR not in chrome_gn:
            cc.error(f"{cc.rel(CHROME_GN)}: chrome_java srcjar anchor not found")
            return 1
        chrome_gn = chrome_gn.replace(CHROME_GN_IMPORT_ANCHOR,
                                      CHROME_GN_IMPORT_INSERT, 1)
        chrome_gn = chrome_gn.replace(CHROME_JAVA_ANCHOR,
                                      CHROME_JAVA_INSERT, 1)
        chrome_gn = _insert_after_sources_list(
            chrome_gn, CHROME_JNI_HEADERS_HEADER, CHROME_JNI_HEADERS_INSERT)
        if chrome_gn is None:
            cc.error(f"{cc.rel(CHROME_GN)}: chrome_jni_headers sources list "
                     "not found")
            return 1
        chrome_gn = _insert_before_group_close(chrome_gn, ASSET_GROUP_HEADER,
                                               ASSET_GROUP_INSERT)
        if chrome_gn is None:
            cc.error(f"{cc.rel(CHROME_GN)}: non_pak_assets group not found")
            return 1
        _write(CHROME_GN, chrome_gn)
        cc.ok(f"added engine-host Java, JNI and asset wiring to "
              f"{cc.rel(CHROME_GN)}")

    browser_gn = _read(BROWSER_GN)
    if f"# {MARKER} begin." not in browser_gn:
        if BROWSER_GN_IMPORT_ANCHOR not in browser_gn:
            cc.error(f"{cc.rel(BROWSER_GN)}: import anchor not found")
            return 1
        if BROWSER_DEPS_ANCHOR not in browser_gn:
            cc.error(f"{cc.rel(BROWSER_GN)}: :core anchor not found")
            return 1
        browser_gn = browser_gn.replace(BROWSER_GN_IMPORT_ANCHOR,
                                        BROWSER_GN_IMPORT_INSERT, 1)
        browser_gn = browser_gn.replace(BROWSER_DEPS_ANCHOR,
                                        BROWSER_DEPS_INSERT, 1)
        _write(BROWSER_GN, browser_gn)
        cc.ok(f"linked the native bridge in {cc.rel(BROWSER_GN)}")

    proguard = _read(PROGUARD)
    if f"# {MARKER} begin." not in proguard:
        _write(PROGUARD, proguard.rstrip("\n") + "\n" + PROGUARD_INSERT)
        cc.ok(f"kept the engine host's reflected/JNI classes in "
              f"{cc.rel(PROGUARD)}")

    return 0


def _remove_marked_regions(text: str, comment: str) -> tuple[str, bool]:
    begin = f"{comment} {MARKER} begin."
    endm = f"{comment} {MARKER} end."
    while begin in text:
        b = text.find(begin)
        b = text.rfind("\n", 0, b) + 1
        e = text.find(endm, b)
        if e < 0:
            return text, False
        e = text.find("\n", e) + 1
        if e == 0:
            e = len(text)
        text = text[:b] + text[e:]
    return text, True


def revert() -> int:
    ok = True
    for path, comment in ((SPLIT, "//"), (MANIFEST, "{#"),
                          (CHROME_GN, "#"), (BROWSER_GN, "#"),
                          (PROGUARD, "#")):
        if not path.exists():
            continue
        text = _read(path)
        text, complete = _remove_marked_regions(text, comment)
        if not complete:
            cc.error(f"{cc.rel(path)}: marker begin without end; clean the "
                     "checkout instead")
            ok = False
            continue
        _write(path, text)
        cc.ok(f"reverted {cc.rel(path)}")
    return 0 if ok else 1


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
