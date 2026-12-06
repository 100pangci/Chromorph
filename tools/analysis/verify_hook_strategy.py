# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Verify the loader's lifecycle hook strategy stays version-independent.

Why this exists
---------------
On Chrome 158.0.8127.107 (measured, see artifacts/hook-points.md) R8 renamed
``ChromeBrowserInitializer`` to ``bm4`` and inlined ``handleSynchronousStartup``
away entirely. A hook installed by that source name can never resolve, and the
failure is silent: the module loads, finds nothing, and simply never initialises
the engine. A future edit could reintroduce the same class of bug with a new
"obvious" class name that R8 happens to strip in the next milestone.

The hook strategy is therefore anchored to two kinds of names only:

  * T1: names the JNI Zero proguard rules preserve because native code calls
    them (``@CalledByNative``); ``BrowserStartupControllerImpl`` is the anchor.
  * T2/T3: names read from the live AndroidManifest / Application object at
    runtime (PackageManager + getClass()), never hard-coded.

This script fails the test suite if:
  * the loader references a known-invalid hook target (ChromeBrowserInitializer,
    handleSynchronousStartup, LibraryLoader) anywhere in Java sources;
  * the T1 anchor class is not the expected JNI-locked name;
  * HookTargets stops resolving activities through PackageManager (which is
    what makes upgrades work) and hard-codes activity class names instead;
  * a pinned adapter regresses to tag-only selection without the generic
    fallback being registered.

    python tools/analysis/verify_hook_strategy.py
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

LOADER_JAVA = cc.REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java"

# Source names proven unusable on Chrome 158 (R8-renamed or dead-stripped).
# See artifacts/hook-points.md section 6 for the evidence trail.
FORBIDDEN = {
    "ChromeBrowserInitializer": (
        "R8 renames it (bm4 on Chrome 158); no keep rule protects it"),
    "handleSynchronousStartup": (
        "inlined away by R8 on Chrome 158; 0 occurrences in every dex"),
    "startBrowserProcessesSync": (
        "method name absent from dex; functionality kept under obfuscated names"),
    "startBrowserProcessesAsync": (
        "method name absent from dex; functionality kept under obfuscated names"),
    "org.chromium.base.library_loader.LibraryLoader": (
        "class descriptor absent from all Chrome 158 dex files"),
}

T1_ANCHOR = "org.chromium.content.browser.BrowserStartupControllerImpl"


def java_files() -> list[Path]:
    return sorted(LOADER_JAVA.rglob("*.java"))


def strip_comments(text: str) -> str:
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    text = re.sub(r"//[^\n]*", "", text)
    return text


def check_forbidden() -> list[str]:
    problems = []
    for path in java_files():
        code = strip_comments(path.read_text(encoding="utf-8"))
        for needle, why in FORBIDDEN.items():
            if needle in code:
                problems.append(
                    f"{cc.rel(path)} references forbidden hook target "
                    f"'{needle}' ({why})")
    return problems


def check_t1_anchor() -> list[str]:
    path = LOADER_JAVA / "org" / "cem" / "loader" / "lifecycle" / "HookTargets.java"
    if not path.exists():
        return [f"{cc.rel(path)} missing"]
    code = strip_comments(path.read_text(encoding="utf-8"))
    problems = []
    if T1_ANCHOR not in code:
        problems.append(
            f"HookTargets does not name the JNI-locked anchor {T1_ANCHOR}")
    if "hookAllMethods" not in code:
        problems.append(
            "HookTargets must use hookAllMethods: the JNI guarantee locks the "
            "method name, not its parameter list, and a signature match would "
            "turn a still-valid hook into a false negative")
    return problems


def check_manifest_derivation() -> list[str]:
    path = LOADER_JAVA / "org" / "cem" / "loader" / "lifecycle" / "HookTargets.java"
    if not path.exists():
        return []
    code = strip_comments(path.read_text(encoding="utf-8"))
    problems = []
    if "getPackageInfo" not in code or "GET_ACTIVITIES" not in code:
        problems.append(
            "HookTargets must resolve activity names from PackageManager "
            "(manifest-derived) so a Chrome update needs no new adapter; "
            "hard-coded activity names would break on rename")
    if "finishNativeInitialization" not in code:
        problems.append(
            "HookTargets no longer looks for finishNativeInitialization")
    # Hard-coded Chromium activity names would defeat the point.
    for hardcoded in ("ChromeTabbedActivity", "CustomTabActivity"):
        if hardcoded in code:
            problems.append(
                f"HookTargets hard-codes {hardcoded}; activity names must come "
                "from the manifest at runtime")
    return problems


def check_split_aware_loading() -> list[str]:
    """The split-APK class loader must keep being consulted.

    Measured on Chrome 158: lpparam.classLoader only resolves base.apk classes,
    so every split-hosted activity and Profile reported ClassNotFoundException
    until the probe fell back to the Application's own loader. Dropping that
    fallback would silently reduce the matrix to base.apk again.
    """
    targets = {
        LOADER_JAVA / "org" / "cem" / "loader" / "lifecycle" / "HookTargets.java":
            ["splitAwareLoader", "loadWithFallback"],
        LOADER_JAVA / "org" / "cem" / "loader" / "host" / "HostProbe.java":
            ["setApplicationLoader", "splitAwareLoader"],
    }
    problems = []
    for path, needles in targets.items():
        if not path.exists():
            problems.append(f"{cc.rel(path)} missing")
            continue
        code = strip_comments(path.read_text(encoding="utf-8"))
        for needle in needles:
            if needle not in code:
                problems.append(
                    f"{cc.rel(path)} no longer provides '{needle}': split-APK "
                    "classes would be invisible and the matrix would regress to "
                    "base.apk only")
    return problems


def check_build_fails_loudly() -> list[str]:
    """A failed compile must not leave an installable APK behind.

    This bit once: javac failed, the build still printed "APK ready", and the
    stale APK was installed and tested for several rounds against code that was
    never compiled.
    """
    path = cc.REPO_ROOT / "tools" / "build" / "build_module.py"
    if not path.exists():
        return [f"{cc.rel(path)} missing"]
    code = path.read_text(encoding="utf-8")
    if "_remove_stale_apk" not in code:
        return [
            "build_module.py no longer removes a stale APK after a failed build; "
            "a compile error would leave the previous artifact installable and "
            "silently test old code"]
    return []


def check_generic_adapter_registered() -> list[str]:
    registry = (LOADER_JAVA / "org" / "cem" / "loader" / "compatibility"
                / "HostAdapterRegistry.java")
    generic = (LOADER_JAVA / "org" / "cem" / "loader" / "compatibility"
               / "GenericChromeAdapter.java")
    problems = []
    if not generic.exists():
        return ["GenericChromeAdapter.java missing: an upgraded Chrome would "
                "match no adapter and the module would go silent"]
    code = strip_comments(registry.read_text(encoding="utf-8"))
    if "new GenericChromeAdapter()" not in code:
        problems.append("GenericChromeAdapter is not registered")
    # The generic adapter must be last: pinned adapters win exact matches.
    if "new GenericChromeAdapter()" in code and "new Chrome159StableAdapter()" in code:
        if code.index("new GenericChromeAdapter()") < code.index("new Chrome159StableAdapter()"):
            problems.append(
                "GenericChromeAdapter is registered before a pinned adapter; "
                "the generic fallback must be last so exact matches win")
    return problems


def main(argv=None) -> int:
    problems = []
    problems += check_forbidden()
    problems += check_t1_anchor()
    problems += check_manifest_derivation()
    problems += check_generic_adapter_registered()
    problems += check_split_aware_loading()
    problems += check_build_fails_loudly()
    if problems:
        for p in problems:
            cc.error(p)
        return 1
    cc.ok("hook strategy is version-independent: T1 JNI-locked anchor, "
          "manifest-derived activities, generic adapter fallback")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
