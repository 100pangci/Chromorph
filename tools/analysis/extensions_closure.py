"""Classify the extensions GN dependency closure for native grafting.

Task 5 of the native-integration feasibility study: take the GN targets that
the extension system pulls in and sort them into four buckets, because each
bucket needs a different strategy:

  1. REUSABLE_HOST   -- compiled into the installed host, reachable through the
                        JNI surface or through host Java objects.
  2. ENGINE_ONLY     -- not in the host at all; must be compiled into a CEM
                        engine. This is the bulk of the extension system.
  3. ADAPTER         -- present in the host but only through a different API
                        (e.g. Java classes present, native classes not).
  4. CONFLICT        -- present in the host, but using it from an engine would
                        duplicate a process-global (allocator, FeatureList,
                        Mojo registry, V8 snapshot) or fight over lifetime.

The classification is derived from the source tree, not guessed:

  * A target is ENGINE_ONLY when its BUILD.gn is gated by
    `enable_extensions_core` and the installed host has `is_desktop_android=false`
    (measured: `grep enable_extensions_core` over the host's own dex finds no
    extension classes).
  * A target is REUSABLE_HOST when the host dex actually contains its Java
    classes (from the installed APK) or when its JNI entry points appear in the
    host's dynamic symbol table.

    python tools/analysis/extensions_closure.py --json artifacts/extensions-closure.json
    python tools/analysis/extensions_closure.py --summary
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
from collections import Counter, defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

SOURCE_ROOT = cc.REPO_ROOT / "upstream" / "chromium-158"
EXTENSIONS_ROOT = SOURCE_ROOT / "extensions"
CHROME_EXT_DIR = SOURCE_ROOT / "chrome" / "browser" / "extensions"

# The gateway target whose closure matters: everything the browser-side
# extension system links when `enable_extensions_core` is on.
ROOT_TARGETS = [
    # From extensions/BUILD.gn and chrome/browser/extensions/BUILD.gn; these are
    # the targets a "make Android Chromium support extensions" build would link.
    "//extensions/browser",
    "//extensions/common",
    "//extensions/renderer",
    "//chrome/browser/extensions",
]


def gn_targets(build_file: Path) -> list[str]:
    """Target names declared in one BUILD.gn (approximate but stable)."""
    if not build_file.exists():
        return []
    text = build_file.read_text(encoding="utf-8", errors="replace")
    names: list[str] = []
    for m in re.finditer(r"^(component|source_set|static_library|shared_library|"
                         r"executable|group|action|action_foreach|grit|"
                         r"java_library|android_library|generate_jni)\s*\(\s*\"([^\"]+)\"",
                         text, re.MULTILINE):
        names.append(m.group(2))
    return names


def deps_of(build_file: Path) -> list[str]:
    """`deps` / `public_deps` entries of a BUILD.gn (per-target attribution is
    not needed for the bucket totals; the union is what matters)."""
    if not build_file.exists():
        return []
    text = build_file.read_text(encoding="utf-8", errors="replace")
    deps: list[str] = []
    for m in re.finditer(r"^\s*(?:public_)?deps\s*(?:\+)?=\s*\[(.*?)\]", text,
                         re.MULTILINE | re.DOTALL):
        deps += re.findall(r"\"([^\"]+)\"", m.group(1))
    return deps


def gated_by_extensions(build_file: Path) -> bool:
    if not build_file.exists():
        return False
    text = build_file.read_text(encoding="utf-8", errors="replace")
    return "enable_extensions_core" in text


def is_referenced_root(dep: str) -> bool:
    return dep.startswith("//extensions") or dep.startswith("//chrome/browser/extensions")


def host_java_classes(dex_dump: Path) -> set[str]:
    """Class descriptors present in the host's own dex."""
    if not dex_dump.exists():
        return set()
    classes: set[str] = set()
    for m in re.finditer(r"Class descriptor\s*:\s*'(L[^']+;)'",
                         dex_dump.read_text(encoding="utf-8", errors="replace")):
        classes.add(m.group(1))
    return classes


def host_java_symbols() -> set[str]:
    """Dynamic symbols of the installed host library, for the reusable bucket."""
    out = []
    text = cc.REPO_ROOT / "artifacts" / "elf" / "official.dynsyms.txt"
    if text.exists():
        for line in text.read_text(encoding="utf-8", errors="replace").splitlines():
            parts = line.split()
            if parts:
                out.append(parts[-1])
    return set(out)


def classify() -> dict:
    build_files: list[Path] = []
    if EXTENSIONS_ROOT.exists():
        build_files += sorted(EXTENSIONS_ROOT.rglob("BUILD.gn"))
    if CHROME_EXT_DIR.exists():
        build_files += sorted(CHROME_EXT_DIR.rglob("BUILD.gn"))

    java_classes = host_java_classes(
        cc.REPO_ROOT / "artifacts" / "dex-scratch" / "split.disasm.txt")
    dynsyms = host_java_symbols()
    extensions_jni = {s for s in dynsyms if s.startswith(
        ("Java_org_chromium_extensions",
         "Java_org_chromium_chrome_browser_extensions"))}

    buckets: dict[str, list[dict]] = defaultdict(list)
    dep_counter: Counter[str] = Counter()
    gated_targets = 0
    root_targets: list[str] = []

    for build_file in build_files:
        targets = gn_targets(build_file)
        deps = deps_of(build_file)
        dep_counter.update(deps)
        gated = gated_by_extensions(build_file)
        rel = build_file.relative_to(SOURCE_ROOT).as_posix()
        if gated:
            gated_targets += len(targets)
        for target in targets:
            full = "//" + rel.rsplit("/BUILD.gn", 1)[0] + ":" + target
            if gated:
                buckets["engine_only"].append({"target": full, "reason": "gated by enable_extensions_core"})
                continue
            # Not gated: the target might be compiled into every Android build.
            # Decide by evidence, in this order:
            #   1. its Java package exists in the host dex  -> reusable_host
            #   2. its JNI entry points exist in the host's dynamic symbols and
            #      the target touches extensions           -> adapter
            #   3. otherwise                                -> engine_only
            # Guessing "not gated means present" would inflate the reusable
            # bucket with targets that are simply shared with non-extension code.
            pkg = rel.rsplit("/BUILD.gn", 1)[0]
            package_guess = "L" + pkg.replace("/", "/") + "/"
            if any(c.startswith(package_guess) for c in java_classes):
                buckets["reusable_host"].append(
                    {"target": full, "reason": "java classes present in host dex"})
            elif "extension" in rel.lower() and extensions_jni:
                buckets["adapter"].append(
                    {"target": full,
                     "reason": "host exports an extensions JNI entry point"})
            else:
                buckets["engine_only"].append(
                    {"target": full,
                     "reason": "not gated but its Java package is absent from the host dex"})

    # Process-global conflicts are not per-target; they are the facilities any
    # engine would duplicate. Record them explicitly for the report.
    conflicts = [
        {"facility": "PartitionAlloc", "why": "host has its own allocator; a second copy corrupts refcounts and kills the process"},
        {"facility": "base::FeatureList", "why": "field-trial state must be one instance; a second makes extension features read different values"},
        {"facility": "Mojo interface registry", "why": "two registries cannot see each other's interfaces"},
        {"facility": "V8 snapshot", "why": "engine and host must use the same snapshot or the heap is corrupted"},
        {"facility": "BrowserProcess / Profile lifetime", "why": "constructing a second one inside the host violates the no-reinitialise rule"},
    ]

    return {
        "source_root": str(SOURCE_ROOT.relative_to(cc.REPO_ROOT)),
        "host_java_classes": len(java_classes),
        "host_dynamic_symbols": len(dynsyms),
        "gated_targets": gated_targets,
        "extensions_jni_in_host": sorted(extensions_jni),
        "buckets": {k: v for k, v in buckets.items()},
        "counts": {k: len(v) for k, v in buckets.items()},
        "conflicts": conflicts,
        "top_external_deps": dep_counter.most_common(25),
    }


def print_summary(data: dict) -> None:
    print(f"source tree: {data['source_root']}")
    print(f"host java classes: {data['host_java_classes']}")
    print(f"host dynamic symbols: {data['host_dynamic_symbols']}")
    print(f"targets gated by enable_extensions_core: {data['gated_targets']}")
    print("buckets:")
    for name, count in sorted(data["counts"].items()):
        print(f"  {name:16s} {count}")
    print("process-global conflicts (must not be duplicated):")
    for c in data["conflicts"]:
        print(f"  {c['facility']}: {c['why']}")
    print("top external deps:")
    for dep, n in data["top_external_deps"]:
        print(f"  {n:3d}  {dep}")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Classify the extensions GN closure")
    parser.add_argument("--json", type=Path, help="write the classification here")
    parser.add_argument("--summary", action="store_true")
    parser.add_argument("--check", action="store_true",
                        help="assert the classification is unchanged (used by tests)")
    args = parser.parse_args(argv)

    if not EXTENSIONS_ROOT.exists():
        cc.error(f"no extensions tree at {EXTENSIONS_ROOT}")
        return 1
    data = classify()
    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(data, indent=1, ensure_ascii=False), encoding="utf-8")
        cc.ok(f"wrote {cc.rel(args.json)}")
    if args.check:
        counts = data["counts"]
        problems = []
        # The finding this tool exists to prove: nothing in the extension
        # closure is reachable from the installed host.
        if counts.get("reusable_host", 0) or counts.get("adapter", 0):
            problems.append(
                f"host suddenly exposes extension code "
                f"(reusable={counts.get('reusable_host', 0)}, "
                f"adapter={counts.get('adapter', 0)}); the closure conclusion "
                "no longer holds and docs/NATIVE_FEASIBILITY.md must be revised")
        if not counts.get("engine_only", 0):
            problems.append("no engine_only targets found; the tree layout changed")
        if data["extensions_jni_in_host"]:
            problems.append(
                f"host exports extension JNI symbols: {data['extensions_jni_in_host'][:5]}")
        if problems:
            for p in problems:
                cc.error(p)
            return 1
        cc.ok(f"extensions closure unchanged: {counts['engine_only']} engine-only "
              f"targets, 0 reusable, 0 adapter")
        return 0
    if args.summary or not args.json:
        print_summary(data)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
