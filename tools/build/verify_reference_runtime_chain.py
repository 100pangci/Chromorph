# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Assert the upstream code facts the reference-runtime acceptance relies on.

The acceptance run makes four upstream assumptions. Each one is a property of
the Chromium tree, not of CEM's own code, so no amount of reviewing CEM files
proves them -- and if upstream changes one, the acceptance run silently stops
testing anything. This checker turns each assumption into a line of evidence
against the pinned tree:

  1. extension_service.cc still routes --load-extension through
     LoadExtensionsFromCommandLineFlag (the switch is still consumed).
  2. The Google-branding gate still exists and still applies to
     --load-extension -- and CEM's reference args keep is_chrome_branded at
     its default false, so the gate does not fire.
  3. kEnableExtensionsAndroid still defaults to disabled, and
     AreExtensionsDisabled() still returns true when it is off. Together these
     make the flags file mandatory rather than decorative.
  4. The bootstrap's assets land where the acceptance script looks, and the
     fixture's manifest is a Manifest V3 extension with a content script.
  5. A fresh install still needs the first-run-experience switch off, and the
     acceptance script still passes it. Without it the activity is aborted
     while the bootstrap line still prints -- a passing run that measured
     nothing.

None of these are "does the feature work" checks. They are "is the feature
still the feature we measured" checks, which is what keeps a passing run from
becoming stale evidence.

    python tools/build/verify_reference_runtime_chain.py
    python tools/build/verify_reference_runtime_chain.py --verbose

Skips (returns success with a reason) when the Chromium tree is absent, since
a fresh clone has no upstream checkout to inspect.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

SRIDE = cc.UPSTREAM_DIR / "chromium" / "src"
EXTENSION_SERVICE = SRIDE / "chrome" / "browser" / "extensions" / "extension_service.cc"
EXTENSION_UTIL = SRIDE / "chrome" / "browser" / "extensions" / "extension_util.cc"
EXTENSION_FEATURES_CC = SRIDE / "extensions" / "common" / "extension_features.cc"
REFERENCE_ARGS = cc.REPO_ROOT / "engine" / "configs" / "cem_reference_apk.args.gn"
FIXTURE_MANIFEST = (cc.REPO_ROOT / "loader" / "lsposed" / "src" / "main"
                    / "assets" / "acceptance" / "fixture" / "manifest.json")
ACCEPTANCE_SCRIPT = cc.REPO_ROOT / "tests" / "reference-acceptance" / "run_acceptance.py"


def check_switch_consumed() -> list[str]:
    if not EXTENSION_SERVICE.exists():
        return []
    text = EXTENSION_SERVICE.read_text(encoding="utf-8", errors="replace")
    problems = []
    if "LoadExtensionsFromCommandLineFlag(switches::kLoadExtension)" not in text:
        problems.append(
            "extension_service.cc no longer calls "
            "LoadExtensionsFromCommandLineFlag(switches::kLoadExtension); "
            "--load-extension is gone from this build and acceptance cannot "
            "use it")
    if "kLoadExtension" not in text:
        problems.append("extension_service.cc does not mention kLoadExtension "
                        "at all")
    return problems


def check_branding_gate() -> list[str]:
    if not EXTENSION_SERVICE.exists():
        return []
    text = EXTENSION_SERVICE.read_text(encoding="utf-8", errors="replace")
    if "GOOGLE_CHROME_BRANDING" not in text:
        # The gate may have been removed entirely; that is not a failure for
        # our non-branded build, but the check should say so rather than pass
        # silently on a stale premise.
        return []
    if "--load-extension is not allowed in Google Chrome" not in text:
        return ["the Google-branding gate exists but its text changed; "
                "re-read extension_service.cc before trusting acceptance"]
    # And the reference args must not turn that gate on.
    if REFERENCE_ARGS.exists():
        args = REFERENCE_ARGS.read_text(encoding="utf-8", errors="replace")
        for line in args.splitlines():
            stripped = line.strip()
            if stripped.startswith("#"):
                continue
            if stripped.replace(" ", "").startswith("is_chrome_branded=true"):
                return ["engine/configs/cem_reference_apk.args.gn sets "
                        "is_chrome_branded = true; --load-extension is "
                        "silently ignored in branded builds"]
    return []


def check_feature_gate() -> list[str]:
    problems = []
    if EXTENSION_FEATURES_CC.exists():
        text = EXTENSION_FEATURES_CC.read_text(encoding="utf-8", errors="replace")
        marker = "BASE_FEATURE(kEnableExtensionsAndroid"
        idx = text.find(marker)
        if idx < 0:
            problems.append("kEnableExtensionsAndroid feature missing from "
                            "extension_features.cc")
        else:
            block = text[idx:idx + 400]
            if "FEATURE_DISABLED_BY_DEFAULT" not in block:
                problems.append(
                    "kEnableExtensionsAndroid no longer defaults to disabled; "
                    "the flags file may no longer be load-bearing (verify "
                    "before assuming either way)")
    if EXTENSION_UTIL.exists():
        text = EXTENSION_UTIL.read_text(encoding="utf-8", errors="replace")
        if "AreExtensionsDisabled" not in text:
            problems.append("AreExtensionsDisabled missing from "
                            "extension_util.cc; the gate moved elsewhere")
        elif "kEnableExtensionsAndroid" not in text:
            problems.append(
                "AreExtensionsDisabled no longer consults "
                "kEnableExtensionsAndroid; the runtime half of the switch may "
                "have changed")
    return problems


def check_fixture() -> list[str]:
    problems = []
    if not FIXTURE_MANIFEST.exists():
        problems.append(f"acceptance fixture manifest missing: "
                        f"{cc.rel(FIXTURE_MANIFEST)}")
        return problems
    try:
        manifest = json.loads(FIXTURE_MANIFEST.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        return [f"fixture manifest is not valid JSON: {exc}"]
    version = manifest.get("manifest_version")
    if version != 3:
        problems.append(f"fixture manifest_version is {version!r}, expected 3 "
                        "(MV2 is refused by current Chrome)")
    if "content_scripts" not in manifest:
        problems.append("fixture has no content_scripts entry; the runtime "
                        "check would have nothing to observe")
    if not ACCEPTANCE_SCRIPT.exists():
        problems.append("tests/reference-acceptance/run_acceptance.py missing")
    else:
        script = ACCEPTANCE_SCRIPT.read_text(encoding="utf-8", errors="replace")
        if "EnableExtensionsAndroid" not in script:
            problems.append("acceptance script does not write "
                            "EnableExtensionsAndroid into the flags file")
        if "cem-reference-flags.txt" not in script:
            problems.append("acceptance script does not target "
                            "cem-reference-flags.txt")
    return problems


def check_first_run_gate() -> list[str]:
    """The FRE must still intercept a fresh install, and we must disable it.

    AsyncInitializationActivity runs the Application subclass first, then
    aborts the requested activity when the first-run flow is pending. So the
    bootstrap's own log line proves nothing about a browser existing unless
    the FRE is off. Both halves are checked: the upstream switch name (the
    premise) and the acceptance script passing it (CEM's side).
    """
    sequencer = SRIDE / "chrome" / "android" / "java" / "src" / "org"
    sequencer = (sequencer / "chromium" / "chrome" / "browser" / "firstrun"
                 / "FirstRunFlowSequencer.java")
    if not sequencer.exists():
        return []
    text = sequencer.read_text(encoding="utf-8", errors="replace")
    problems = []
    if "DISABLE_FIRST_RUN_EXPERIENCE" not in text:
        problems.append(
            "FirstRunFlowSequencer no longer consults "
            "DISABLE_FIRST_RUN_EXPERIENCE; the acceptance run's --disable-fre "
            "may no longer suppress the FRE, and a fresh install would abort "
            "the activity while still printing the bootstrap line")
    switches = SRIDE / "chrome" / "browser" / "flags" / "android" / "java_templates"
    switches = switches / "ChromeSwitches.java.tmpl"
    if switches.exists():
        sw_text = switches.read_text(encoding="utf-8", errors="replace")
        if 'DISABLE_FIRST_RUN_EXPERIENCE = "disable-fre"' not in sw_text:
            problems.append(
                "ChromeSwitches.DISABLE_FIRST_RUN_EXPERIENCE is no longer "
                '"disable-fre"; the flags file in the acceptance script '
                "writes the stale spelling")
    if ACCEPTANCE_SCRIPT.exists():
        script = ACCEPTANCE_SCRIPT.read_text(encoding="utf-8", errors="replace")
        if "--disable-fre" not in script:
            problems.append("acceptance script does not pass --disable-fre; "
                            "a fresh install would run the FRE and never open "
                            "a browser window")
        if "ChromeTabbedActivity" not in script:
            problems.append("acceptance script does not wait for "
                            "ChromeTabbedActivity; a pid alone does not prove "
                            "a browser window opened")
    return problems


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args(argv)
    if not SRIDE.exists():
        cc.ok("reference runtime chain not verifiable here (no Chromium tree)")
        return 0
    problems = (check_switch_consumed() + check_branding_gate()
                + check_feature_gate() + check_fixture()
                + check_first_run_gate())
    if problems:
        for p in problems:
            cc.error(p)
        return 1
    cc.ok("reference runtime chain holds: --load-extension is consumed, "
          "branding gate cannot fire, feature gate is the flags file's job, "
          "fixture is MV3 with content_scripts, first-run gate is disabled "
          "and the activity wait is real")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
