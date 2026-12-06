# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Verify every mangled symbol in host_symbols.cpp against llvm-cxxfilt.

Itanium ABI mangled names embed the length of every name component. A single
off-by-one length prefix makes dlsym never match, which silently turns every
host capability probe into "absent". Hand-written manglings are therefore
untrustworthy; this check uses the demangler as ground truth:

  * if llvm-cxxfilt echoes the input unchanged, the name is malformed;
  * if the demangled form does not mention the expected entity, the table's
    comment and the literal disagree.

The NDK ships llvm-cxxfilt, so this runs on the same toolchain that builds the
loader. Fails (not skips) when the tool is unavailable in CI by default; pass
--allow-missing-tool when running on a host without the NDK.

    python tools/build/verify_mangling.py
    python tools/build/verify_mangling.py --verbose
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

SOURCE = cc.REPO_ROOT / "loader" / "native" / "host_symbols.cpp"
# The probe literals now live in the generated table.
GENERATED = cc.REPO_ROOT / "loader" / "native" / "host_symbols.inc"

# literal -> substring that must appear in the demangled form
EXPECTED = {
    "_Znwm": "operator new",
    "_Znam": "operator new[]",
    "_ZdlPv": "operator delete",
    "_ZdaPv": "operator delete[]",
    "_ZnwmSt11align_val_t": "operator new",
    "_ZnamSt11align_val_t": "operator new[]",
    "_ZdlPvSt11align_val_t": "operator delete",
    "_ZdaPvSt11align_val_t": "operator delete[]",
    "_ZN4base11CommandLine17ForCurrentProcessEv": "base::CommandLine::ForCurrentProcess",
    "_ZN4base11PathService3GetEiPNS_8FilePathE": "base::PathService::Get",
    "_ZNK4base11FeatureList9IsEnabledERKNS_7FeatureE": "base::FeatureList::IsEnabled",
    "_ZN4base25SequencedTaskRunnerHandle3GetEv": "base::SequencedTaskRunnerHandle::Get",
    "_ZN4base22ThreadTaskRunnerHandle3GetEv": "base::ThreadTaskRunnerHandle::Get",
    "_ZN7content11WebContents19FromJavaWebContentsERKN4base7android7JavaRefIPvEE":
        "content::WebContents::FromJavaWebContents",
    "_ZN7content17RenderProcessHost25GetProcessCountForTestingEv":
        "content::RenderProcessHost::GetProcessCountForTesting",
    "_ZN10extensions17ExtensionRegistry3GetEPN7content14BrowserContextE":
        "extensions::ExtensionRegistry::Get",
    "_ZN10extensions15ExtensionSystem3GetEPN7content14BrowserContextE":
        "extensions::ExtensionSystem::Get",
    "_ZN10extensions22ExtensionActionManager3GetEPN7content14BrowserContextE":
        "extensions::ExtensionActionManager::Get",
}


def cxxfilt() -> Path | None:
    found = cc.which("llvm-cxxfilt")
    if found:
        return Path(found)
    try:
        ndk = cc.android_ndk_root()
    except cc.CemError:
        # No NDK and no PATH tool. Returning None lets main() report it as a
        # clean "tool not found" and honour --allow-missing-tool; letting the
        # CemError escape turned a fresh-clone run into a traceback.
        return None
    host = "windows-x86_64" if cc.host_is_windows() else "linux-x86_64"
    cand = ndk / "toolchains" / "llvm" / "prebuilt" / host / "bin" / "llvm-cxxfilt.exe"
    if cand.exists():
        return cand
    cand = cand.with_suffix("")
    return cand if cand.exists() else None


def source_literals() -> list[str]:
    literals: list[str] = []
    for path in (SOURCE, GENERATED):
        if not path.exists():
            continue
        text = path.read_text(encoding="utf-8")
        literals.extend(re.findall(r'"(?:_Z[A-Za-z0-9_]+)"', text))
    return literals


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Verify mangled names")
    parser.add_argument("--verbose", action="store_true")
    parser.add_argument("--allow-missing-tool", action="store_true")
    args = parser.parse_args(argv)

    tool = cxxfilt()
    if tool is None:
        msg = "llvm-cxxfilt not found (NDK or PATH)"
        if args.allow_missing_tool:
            cc.warn(msg + "; skipping by explicit request")
            return 0
        cc.error(msg)
        return 1

    literals = source_literals()
    problems = []
    for lit in literals:
        name = lit.strip('"')
        proc = subprocess.run([str(tool), name], capture_output=True,
                              text=True, errors="replace")
        demangled = (proc.stdout or "").strip()
        if not demangled or demangled == name:
            problems.append(f"{name}: malformed (demangler echoed input)")
            continue
        expected = EXPECTED.get(name)
        if expected is None:
            problems.append(f"{name}: not listed in EXPECTED ({demangled})")
        elif expected not in demangled:
            problems.append(f"{name}: demangled to {demangled!r}, "
                            f"expected it to contain {expected!r}")
        elif args.verbose:
            print(f"  OK {name} -> {demangled}")

    # Every EXPECTED entry must still appear in the sources, or the table and
    # the check have drifted apart.
    present = {lit.strip('"') for lit in literals}
    for name in EXPECTED:
        if name not in present:
            problems.append(f"{name}: in EXPECTED but absent from the probe table")

    if problems:
        for p in problems:
            cc.error(p)
        return 1
    cc.ok(f"{len(literals)} mangled names verified against {tool.name}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
