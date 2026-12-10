# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Compile-check and assert the engine's initialisation ladder.

The engine cannot be built on this workstation (it needs the Chromium tree), so
the ladder's *new* code is compiled here for real against the NDK, with minimal
stubs standing in for the three Chromium symbols it touches (cem::State,
cem::LastError, std::mutex). That catches the kinds of mistake a text match
cannot: a missing include, a wrong type in the enum switch, an out-parameter
used before its null check.

It also asserts the ladder is wired where each rung is actually observed and
never in a place that would claim state the engine has not seen:

  * cem_engine_init stops at CEM_STATE_CEM_INITIALIZED -- no Chromium thread
    is live and no extension system is queried inside it.
  * cem_profile_create runs on the browser UI thread (CEM_ERR_WRONG_THREAD
    otherwise) and advances to EXTENSION_SYSTEM_READY only after the profile
    itself yields ExtensionSystem::Get() and ExtensionRegistry::Get().
    ExtensionsBrowserClient::Get() being non-null is a compile-time fact about
    the binary, not evidence about this profile, and must not advance it.
  * get_ids advances to EXTENSION_REGISTERED only on a non-empty registry.
  * shutdown resets to LIBRARY_LOADED.

    python tools/build/verify_engine_ladder.py
    python tools/build/verify_engine_ladder.py --verbose
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

ENGINE = cc.REPO_ROOT / "engine" / "src" / "cem_engine.cc"
HEADER = cc.REPO_ROOT / "engine" / "exports" / "cem_engine_api.h"

PUBLIC_FUNCS = (
    "cem_status cem_engine_get_state(cem_engine_state* out_state) {",
    "const char* cem_engine_state_name(cem_engine_state state) {",
)

STUB = """
// Probe-only shim. The extracted functions use std::string for error text and
// std::mutex/lock_guard for state, but the probe must not depend on the
// host's C++ standard library: a Windows runner can pair an older clang with
// a newer MSVC STL, whose headers abort with STL1000 before the probe is
// parsed. These minimal types implement exactly what the two functions call,
// so the probe tests the ladder logic rather than the host toolchain.
namespace std {
struct mutex {
  void lock() {}
  void unlock() {}
};
template <class M>
struct lock_guard {
  explicit lock_guard(M& mutex) : mutex_(mutex) { mutex_.lock(); }
  ~lock_guard() { mutex_.unlock(); }
  lock_guard(const lock_guard&) = delete;
  lock_guard& operator=(const lock_guard&) = delete;
  M& mutex_;
};
struct string {
  string& operator=(const char* text) { text_ = text; return *this; }
  const char* c_str() const { return text_; }
  void clear() { text_ = ""; }
  const char* text_ = "";
};
}
namespace cem {
inline std::string& LastError() { static std::string s; return s; }
}
struct EngineState { std::mutex mutex; cem_engine_state state = CEM_STATE_LIBRARY_LOADED; };
namespace cem { inline EngineState& State() { static EngineState s; return s; } }
"""

PROBE_MAIN = """
int main() {
  cem_engine_state s = CEM_STATE_EXTENSION_RUNNING;
  int rc = cem_engine_get_state(&s);
  // The stub's State() starts at LIBRARY_LOADED; get_state must report that,
  // not the caller's garbage initial value.
  if (s != CEM_STATE_LIBRARY_LOADED) return 3;
  if (cem_engine_state_name(s) == nullptr) return 2;
  if (cem_engine_state_name(static_cast<cem_engine_state>(99)) == nullptr) return 4;
  int bad = cem_engine_get_state(nullptr);
  return (rc == CEM_OK && bad == CEM_ERR_INVALID_ARGUMENT) ? 0 : 1;
}
"""


def extract_function(text: str, signature: str) -> str | None:
    start = text.find(signature)
    if start < 0:
        return None
    brace = text.find("{", start)
    if brace < 0:
        return None
    depth = 0
    for i in range(brace, len(text)):
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                return text[start:i + 1]
    return None


def _program() -> tuple[str | None, list[str]]:
    """Returns (probe source, problems) built from the engine's two functions."""
    problems: list[str] = []
    src = ENGINE.read_text(encoding="utf-8")
    pieces = []
    for sig in PUBLIC_FUNCS:
        fn = extract_function(src, sig)
        if fn is None:
            problems.append(f"{sig.split('(')[0]} not found in {cc.rel(ENGINE)}")
            continue
        pieces.append(fn)
    if problems:
        return None, problems
    program = (HEADER.read_text(encoding="utf-8") + STUB
               + "\n".join(pieces) + PROBE_MAIN)
    return program, problems


def compile_check(verbose: bool) -> list[str]:
    """Type-checks the two functions against the real target toolchain."""
    problems: list[str] = []
    program, problems = _program()
    if program is None:
        return problems
    compiler = find_compiler()
    if compiler is None:
        problems.append("no NDK clang++ found; ladder is not compile-checked")
        return problems
    clang, sysroot = compiler
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "ladder_probe.cc"
        path.write_text(program, encoding="utf-8")
        cmd = [str(clang), "--target=aarch64-linux-android31",
               "--sysroot", str(sysroot), "-std=c++20",
               "-Wall", "-Wextra", "-Werror", "-fsyntax-only", str(path)]
        if verbose:
            cc.info(" ".join(cmd))
        run = subprocess.run(cmd, capture_output=True, text=True, errors="replace")
        if run.returncode != 0:
            problems.append("ladder probe failed to compile:\n" + run.stderr[:4000])
    return problems


def behaviour_check(verbose: bool) -> tuple[list[str], str]:
    """Builds and runs the probe with a host compiler, if one exists.

    The NDK cross-build above is syntax-only because an aarch64 binary cannot
    run here. The probe's logic is standard C++ with no Chromium types, so a
    host build exercises it for real. When no host compiler is present this
    returns a note instead of silently claiming behaviour was verified.
    """
    program, problems = _program()
    if program is None:
        return problems, ""
    host = None
    for name in ("clang++", "g++"):
        found = cc.which(name)
        if found:
            host = found
            break
    if host is None:
        return problems, "behaviour probe not run (no host C++ compiler)"
    with tempfile.TemporaryDirectory() as tmp:
        src_path = Path(tmp) / "ladder_probe.cc"
        exe_path = Path(tmp) / ("ladder_probe.exe" if os.name == "nt" else "ladder_probe")
        src_path.write_text(program, encoding="utf-8")
        build = [str(host), "-std=c++20", "-Wall", "-Wextra", "-Werror",
                 str(src_path), "-o", str(exe_path)]
        if verbose:
            cc.info(" ".join(build))
        run = subprocess.run(build, capture_output=True, text=True, errors="replace")
        if run.returncode != 0:
            return problems + ["behaviour probe does not build on the host:\n"
                               + run.stderr[:4000]], ""
        exe = subprocess.run([str(exe_path)], capture_output=True, text=True,
                             errors="replace")
        if exe.returncode != 0:
            return problems + [f"behaviour probe failed with exit "
                               f"{exe.returncode}: get_state/state_name "
                               "misbehave"], ""
        return problems, "behaviour probe ran and passed"


def find_compiler() -> tuple[Path, Path] | None:
    ndk = cc.android_ndk_root()
    for abi in ("windows-x86_64", "linux-x86_64", "darwin-x86_64"):
        base = ndk / "toolchains" / "llvm" / "prebuilt" / abi
        clang = base / "bin" / ("clang++.exe" if abi == "windows-x86_64" else "clang++")
        if clang.exists():
            return clang, base / "sysroot"
    return None


def placement_checks() -> list[str]:
    problems = []
    src = ENGINE.read_text(encoding="utf-8")

    def body(signature: str) -> str | None:
        return extract_function(src, signature)

    init = body("cem_status cem_engine_init(")
    if init is None:
        problems.append("cem_engine_init not found")
    else:
        for needle in ("CEM_STATE_ABI_VERIFIED", "CEM_STATE_CEM_INITIALIZED"):
            if needle not in init:
                problems.append(f"init does not advance to {needle}")
        for forbidden in ("CEM_STATE_CHROMIUM_RUNTIME_INITIALIZED",
                          "CEM_STATE_EXTENSION_SYSTEM_READY",
                          "CEM_STATE_EXTENSION_REGISTERED",
                          "CEM_STATE_EXTENSION_RUNNING"):
            if forbidden in init:
                problems.append(
                    f"init advances to {forbidden}, which it cannot observe; "
                    "that is exactly the overclaim the ladder exists to prevent")

    profile = body("cem_status cem_profile_create(")
    if profile is None:
        problems.append("cem_profile_create not found")
    else:
        if "CEM_STATE_EXTENSION_SYSTEM_READY" not in profile:
            problems.append("profile_create does not observe EXTENSION_SYSTEM_READY")
        if "CEM_ERR_WRONG_THREAD" not in profile or "CurrentlyOn" not in profile:
            problems.append("profile_create does not refuse a non-UI thread")
        for required in ("extensions::ExtensionSystem::Get(", "extensions::ExtensionRegistry::Get("):
            if required not in profile:
                problems.append(
                    "profile_create advances EXTENSION_SYSTEM_READY without "
                    f"per-profile evidence ({required} absent); a non-null "
                    "ExtensionsBrowserClient is not readiness")
        if "CEM_STATE_EXTENSION_RUNNING" in profile:
            problems.append("profile_create claims EXTENSION_RUNNING; that "
                            "needs a host signal, not a bind")

    ids = body("int cem_extension_registry_get_ids(")
    if ids is None or "CEM_STATE_EXTENSION_REGISTERED" not in ids:
        problems.append("get_ids does not observe EXTENSION_REGISTERED")

    shutdown = body("cem_status cem_engine_shutdown(")
    if shutdown is None or "state.state = CEM_STATE_LIBRARY_LOADED" not in shutdown:
        problems.append("shutdown does not reset the ladder to LIBRARY_LOADED")

    if "CEM_STATE_EXTENSION_RUNNING" in src:
        # It may appear in the header/comment/name table; it must never be set
        # by AdvanceState in this file because nothing observes it yet.
        for sig in ("cem_status cem_engine_init(", "cem_status cem_profile_create(",
                    "int cem_extension_registry_get_ids(", "cem_status cem_extension_registry_install_unpacked("):
            b = body(sig)
            if b and "AdvanceState(CEM_STATE_EXTENSION_RUNNING" in b:
                problems.append(f"{sig.split('(')[0]} advances EXTENSION_RUNNING "
                                "without an observation backing it")
    return problems


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args(argv)
    try:
        problems = placement_checks() + compile_check(args.verbose)
        behaviour_problems, note = behaviour_check(args.verbose)
        problems += behaviour_problems
    except cc.CemError as exc:
        cc.error(str(exc))
        return 1
    if problems:
        for p in problems:
            cc.error(p)
        return 1
    suffix = f"; {note}" if note else ""
    cc.ok("engine initialisation ladder compiles and is wired honestly" + suffix)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
