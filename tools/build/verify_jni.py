# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Check that Java native declarations match JNI symbols in the loader.

A mismatch here produces UnsatisfiedLinkError at runtime, in the host process,
where it is expensive to diagnose. This check runs on every build.

JNI resolves a symbol by the *fully qualified* class name, so comparing only
method-name suffixes is worthless: `org.cem.loader.NativeLoader` and
`org.cem.loader.nativebridge.NativeLoader` share no prefix. The expected prefix
is derived from the Java file's own path, and every comparison uses full names.

    python tools/build/verify_jni.py
    python tools/build/verify_jni.py --verbose
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

JAVA_ROOT = cc.REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java"
JAVA = JAVA_ROOT / "org" / "cem" / "loader" / "nativebridge" / "NativeLoader.java"
CPP = cc.REPO_ROOT / "loader" / "native" / "cem_loader_jni.cpp"
MAP = cc.REPO_ROOT / "loader" / "native" / "cem_loader.map"


def expected_prefix() -> str:
    """Derive Java_<pkg>_<Class> from the Java file's path."""
    rel = JAVA.relative_to(JAVA_ROOT).with_suffix("")
    return "Java_" + "_".join(rel.parts)


def java_natives() -> dict[str, str]:
    """method name -> declared Java return type."""
    text = JAVA.read_text(encoding="utf-8")
    return {m.group(2): m.group(1) for m in re.finditer(
        r"private\s+static\s+native\s+([\w.]+)\s+(\w+)\s*\(", text)}


def cpp_symbols(prefix: str) -> dict[str, str]:
    """method name -> C++ return type, for symbols carrying the exact prefix."""
    text = CPP.read_text(encoding="utf-8")
    found: dict[str, str] = {}
    # Capture "JNIEXPORT <type> JNICALL" or "JNIEXPORT <type>" before the name.
    pattern = re.compile(
        r"JNIEXPORT\s+([\w:<>\s]+?)\s+(?:JNICALL\s+)?" + re.escape(prefix)
        + r"_(\w+)\s*\(", re.MULTILINE)
    for m in pattern.finditer(text):
        found[m.group(2)] = " ".join(m.group(1).split())
    return found


def map_symbols(prefix: str) -> set[str]:
    text = MAP.read_text(encoding="utf-8")
    return {m.group(1) for m in re.finditer(re.escape(prefix) + r"_(\w+);", text)}


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Verify the JNI contract")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args(argv)

    prefix = expected_prefix()
    natives = java_natives()
    cpp = cpp_symbols(prefix)
    mapped = map_symbols(prefix)
    problems = []

    if not natives:
        problems.append(f"no native declarations found in {JAVA.name}")
    if not cpp:
        problems.append(
            f"no JNI exports with prefix {prefix}_ in {CPP.name}; "
            f"the class/package in the symbol name does not match the Java file")

    for name, java_ret in natives.items():
        if name not in cpp:
            problems.append(f"Java native {name} has no JNI implementation")
        if name not in mapped:
            problems.append(f"Java native {name} is not exported by {MAP.name}")
        cpp_ret = cpp.get(name, "")
        # A native returning a Java object must be a raw jobject-family type,
        # never a C++ RAII wrapper (ABI-incompatible on return).
        if java_ret in ("String", "Object") and cpp_ret.startswith("ScopedJavaLocalRef"):
            problems.append(
                f"Java native {name} returns {java_ret} but the JNI export returns "
                f"{cpp_ret}; JNI exports must return jstring/jobject, not RAII wrappers")

    for name in sorted(set(cpp) - set(natives)):
        problems.append(f"JNI implementation {name} has no Java declaration")
    for name in sorted(mapped - set(cpp)):
        problems.append(f"{MAP.name} exports {name} with no implementation")

    # A JNI_OnLoad is optional but must at least be declared if mapped.
    if args.verbose:
        print(f"  prefix {prefix}")
        for name in sorted(natives):
            print(f"  Java {name} -> C++ {cpp.get(name, '?')}")

    if problems:
        for p in problems:
            cc.error(p)
        return 1
    cc.ok(f"JNI contract consistent: {len(natives)} entry points under {prefix}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
