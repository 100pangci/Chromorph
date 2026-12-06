# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Classify the extensions GN dependency closure for native grafting.

Task 5 of the native-integration feasibility study: take the GN targets that
the extension system pulls in and sort them by what the installed host can
actually provide:

  ENGINE_ONLY  -- not in the host; must be compiled into a CEM engine. This is
                  the bulk of the extension system.
  REUSABLE_HOST-- the target's own code is measurably present in the installed
                  host: its declared Java classes are in the host dex, or its
                  BUILD.gn's generate_jni bridge class is (which proves the
                  native half was linked in).
  ADAPTER      -- present only behind a different surface (not observed here).
  BUILD_ONLY   -- generated at build time, never linked into the APK
                  (generate_jni / grit / actions), so presence does not apply.
  CONFLICT     -- not a target: a process-global facility an engine would
                  duplicate (allocator, FeatureList, Mojo registry, V8
                  snapshot, BrowserProcess/Profile).

Evidence rules, and why the earlier version was wrong:

  * Presence is decided per target from that target's own declared sources.
    The previous version guessed a Java package prefix from the GN directory
    (`"L" + pkg.replace("/", "/") + "/"` -- a no-op replacement), which never
    matched a real descriptor (`Lorg/chromium/...`). "0 reusable" was therefore
    vacuously true, and factually wrong: the host contains the always-compiled
    URL-override shim, org.chromium.chrome.browser.extensions
    .ExtensionsUrlOverrideRegistryManager (present in both the Chrome 157 and
    Chrome 158 dex).
  * A target is gated when its BUILD.gn has a top-level
    `assert(enable_extensions_core)` (or `enable_extensions`,
    `enable_platform_apps`, `enable_hosted_apps`), or the target sits inside an
    `if (...)` block testing one of those. Substring matching is not used.
    Gating is corroboration only -- the host dex and .so are the authority.
  * Extension JNI entry points are looked up in the host's dynamic symbols
    (`Java_org_chromium_extensions*`, `Java_org_chromium_chrome_browser_extensions*`).
  * Test-only targets (`testonly = true`, `*_tests`, `test_support`) are
    excluded from the buckets and counted separately: they are never shipped.

    python tools/analysis/extensions_closure.py --summary
    python tools/analysis/extensions_closure.py --json artifacts/extensions-closure.json
    python tools/analysis/extensions_closure.py --check
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

# Directory roots scanned as a proxy for the GN closure of the extension
# browser targets. A directory scan keeps the result independent of a full
# `gn desc`, which needs depot_tools and a configured Linux build.
SCAN_ROOTS = [
    "extensions",
    "chrome/browser/extensions",
    "chrome/browser/android/extensions",
]

# The gateway targets whose closure matters: everything the browser-side
# extension system links when extensions are enabled.
ROOT_TARGETS = [
    "//extensions/browser",
    "//extensions/common",
    "//extensions/renderer",
    "//chrome/browser/extensions",
]

# Guards that are false on a shipping Android phone build. `is_desktop_android`
# is the only Android configuration where extensions are enabled, and the phone
# APK is not it (build/config/chrome_build.gni: is_desktop_android = false).
# `!is_android` covers the older desktop-only targets (e.g. contextual_tasks).
ABSENCE_GUARDS = (
    "enable_extensions_core",
    "enable_extensions",
    "enable_platform_apps",
    "enable_hosted_apps",
    "!is_android",
)

TARGET_RE = re.compile(
    r"^(android_library|java_library|android_aidl|generate_jni|grit|"
    r"component|source_set|static_library|shared_library|executable|group|"
    r"action|action_foreach|proto_library)\s*\(\s*\"([^\"]+)\"",
    re.MULTILINE,
)
PACKAGE_RE = re.compile(r"^\s*package\s+([\w.]+)\s*;", re.MULTILINE)
TEST_NAME_RE = re.compile(r"(^|_)(test|tests|test_support|unittests|browsertests)$")
JAVA_KINDS = {"android_library", "java_library"}
BUILD_ONLY_KINDS = {"generate_jni", "grit", "action", "action_foreach"}


def source_root(override: Path | None = None) -> Path:
    if override is not None:
        return override
    lock = cc.load_lock()
    checkout = lock["upstreams"]["chromium"].get("checkout",
                                                 "upstream/chromium/src")
    return cc.REPO_ROOT / checkout


def strip_strings_and_comments(text: str) -> str:
    """Blank out string literals and `#` comments, preserving offsets."""
    out = list(text)
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if c == '"':
            j = i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == '"':
                    break
                j += 1
            for k in range(i + 1, min(j, n)):
                out[k] = " "
            i = j + 1
        elif c == "#":
            j = text.find("\n", i)
            if j < 0:
                j = n
            for k in range(i, j):
                out[k] = " "
            i = j
        else:
            i += 1
    return "".join(out)


def _skip_parens(text: str, i: int) -> int:
    depth, n = 1, len(text)
    j = i + 1
    while j < n and depth:
        if text[j] == "(":
            depth += 1
        elif text[j] == ")":
            depth -= 1
        j += 1
    return j


def _block_end(text: str, brace: int) -> int:
    depth, n = 1, len(text)
    j = brace + 1
    while j < n and depth:
        if text[j] == "{":
            depth += 1
        elif text[j] == "}":
            depth -= 1
        j += 1
    return j


def targets_with_gating(build_file: Path) -> list[dict]:
    """Every declared target, its declared source paths, and its gate."""
    raw = build_file.read_text(encoding="utf-8", errors="replace")
    clean = strip_strings_and_comments(raw)
    file_gate = None
    for guard in ABSENCE_GUARDS:
        if re.search(rf"^\s*assert\s*\(\s*{guard}\b", clean, re.MULTILINE):
            file_gate = f"assert({guard})"
            break

    results: list[dict] = []
    stack: list[str | None] = []
    pending_if: str | None = None
    i, n = 0, len(clean)
    while i < n:
        c = clean[i]
        if c == "(" and pending_if is not None:
            j = _skip_parens(clean, i)
            pending_if = raw[i + 1:j - 1]
            i = j
            continue
        if (clean.startswith("if", i)
                and (i == 0 or not (clean[i - 1].isalnum() or clean[i - 1] == "_"))
                and i + 2 < n and clean[i + 2] in " \t\n("):
            pending_if = ""
            i += 2
            continue
        if c == "{":
            stack.append(pending_if)
            pending_if = None
        elif c == "}":
            if stack:
                stack.pop()
        else:
            m = TARGET_RE.match(raw, i)
            if m:
                kind, name = m.group(1), m.group(2)
                brace = raw.find("{", m.end())
                block = ""
                if brace >= 0:
                    block = raw[brace:_block_end(raw, brace)]
                sources: list[str] = []
                for sm in re.finditer(r"\bsources\s*\+?=\s*\[(.*?)\]", block,
                                      re.DOTALL):
                    sources += [s for s in re.findall(r"\"([^\"]+)\"", sm.group(1))
                                if "$" not in s]
                gate = file_gate or next(
                    (f"if ({cond.strip()})" for cond in stack
                     if cond and any(g in cond for g in ABSENCE_GUARDS)), None)
                results.append({
                    "kind": kind,
                    "name": name,
                    "sources": sources,
                    "testonly": ("testonly = true" in block
                                 or bool(TEST_NAME_RE.search(name))),
                    "gated": gate is not None,
                    "gate": gate,
                })
                i = m.end()
                continue
        if c not in " \t\n":
            pending_if = None
        i += 1
    return results


def java_classes_for(build_dir: Path, sources: list[str]) -> list[dict]:
    """Fully-qualified names of the Java files a target declares."""
    out: list[dict] = []
    for src in sources:
        if not src.endswith(".java"):
            continue
        path = build_dir / src
        if not path.exists():
            continue
        text = path.read_text(encoding="utf-8", errors="replace")
        m = PACKAGE_RE.search(text)
        if m:
            out.append({"fqn": f"{m.group(1)}.{path.stem}", "source": src})
    return out


def host_classes() -> tuple[set[str], str, dict]:
    merged = cc.REPO_ROOT / "artifacts" / "all-dex-classes.txt"
    if merged.exists():
        names = {ln.strip() for ln in
                 merged.read_text(encoding="utf-8", errors="replace").splitlines()
                 if ln.strip()}
        return names, cc.rel(merged), {
            "source": "merged dex (base + split_chrome + split_on_demand)",
            "host_versions": ["157.0.8103.78", "158.0.8127.107"],
        }
    dump = cc.REPO_ROOT / "artifacts" / "dex-scratch" / "split.disasm.txt"
    if not dump.exists():
        return set(), "missing", {}
    descriptors = set(re.findall(
        r"Class descriptor\s*:\s*'(L[^']+;)'",
        dump.read_text(encoding="utf-8", errors="replace")))
    return ({d[1:-1].replace("/", ".") for d in descriptors},
            cc.rel(dump), {"source": "split_chrome dex only", "host_versions": []})


def host_dynamic_symbols() -> tuple[set[str], str]:
    text = cc.REPO_ROOT / "artifacts" / "elf" / "official.dynsyms.txt"
    if not text.exists():
        return set(), "missing"
    out = set()
    for line in text.read_text(encoding="utf-8", errors="replace").splitlines():
        parts = line.split()
        if parts:
            out.add(parts[-1])
    return out, cc.rel(text)


def classify(root: Path) -> dict:
    hosts, host_source, host_meta = host_classes()
    dynsyms, dynsym_source = host_dynamic_symbols()
    extensions_jni = sorted(s for s in dynsyms if s.startswith(
        ("Java_org_chromium_extensions",
         "Java_org_chromium_chrome_browser_extensions")))

    buckets: dict[str, list[dict]] = defaultdict(list)
    dep_counter: Counter[str] = Counter()
    gated_targets = 0
    total_targets = 0
    test_targets = 0
    missing_roots: list[str] = []

    for scan in SCAN_ROOTS:
        scan_dir = root / scan
        if not scan_dir.exists():
            missing_roots.append(scan)
            continue
        for build_file in sorted(scan_dir.rglob("BUILD.gn")):
            rel_dir = build_file.parent.relative_to(root).as_posix()
            text = build_file.read_text(encoding="utf-8", errors="replace")
            # Collect dependency edges from the raw text. The stripped copy
            # exists so that `extension` in a comment or a string cannot make
            # a target look gated; it is useless for finding quoted paths
            # because it blanks their contents too. The previous order ran
            # this regex over the stripped text and therefore always produced
            # an empty top_external_deps list.
            dep_counter.update(re.findall(r"\"(//[^\"]+)\"", text))
            clean = strip_strings_and_comments(text)

            declared = targets_with_gating(build_file)
            # A C++ target cannot be located in the host by itself: JNI Zero
            # muxing collapses every native method to `Java_J_N_*`, so the
            # symbol table has no per-target names. The one precise signal is
            # the file's JNI bridge: a generate_jni target naming a Java class
            # that is measurably in the host dex. That Java class is the
            # documented surface of the native code, and it is linked only when
            # the native side is (jni_headers drives the generated bridge).
            shim_classes = sorted({
                c["fqn"]
                for t in declared if t["kind"] == "generate_jni"
                for c in java_classes_for(build_file.parent, t["sources"])
                if c["fqn"] in hosts})

            for target in declared:
                if target["testonly"]:
                    test_targets += 1
                    continue
                total_targets += 1
                full = f"//{rel_dir}:{target['name']}"
                if target["gated"]:
                    gated_targets += 1

                if target["kind"] in BUILD_ONLY_KINDS:
                    buckets["build_only"].append({
                        "target": full, "kind": target["kind"],
                        "reason": "generated at build time; never linked into the APK",
                        "gated": target["gated"],
                    })
                    continue

                entry = {"target": full, "kind": target["kind"],
                         "gated": target["gated"]}
                if target["gated"]:
                    entry["gate"] = target["gate"]

                classes = java_classes_for(build_file.parent, target["sources"])
                if classes and target["kind"] in JAVA_KINDS:
                    present = [c["fqn"] for c in classes if c["fqn"] in hosts]
                    absent = [c["fqn"] for c in classes if c["fqn"] not in hosts]
                    if present:
                        entry["reason"] = ("Java classes this target declares are "
                                           "in the host dex")
                        entry["present_classes"] = present
                        entry["absent_classes"] = absent
                        entry["partial"] = bool(absent) or target["gated"]
                        buckets["reusable_host"].append(entry)
                    else:
                        entry["reason"] = (
                            f"none of its {len(classes)} declared Java class(es) "
                            "is in the host dex")
                        buckets["engine_only"].append(entry)
                    continue

                # C++ target: use this BUILD.gn's JNI bridge as the evidence.
                # The bridge class being in the host dex proves the native half
                # was compiled in; a class only in a sibling gated block cannot
                # promote an ungated target. The .so's raw string pool is not
                # valid evidence: it is a mixed table (resource names, proto
                # fields, unrelated same-named classes) and matching it by file
                # stem produced false positives (ActionInfo, PermissionsData).
                if shim_classes:
                    entry["reason"] = ("its BUILD.gn's JNI bridge class(es) are in "
                                       "the host dex, so the native half was built in")
                    entry["jni_bridge_classes"] = shim_classes
                    entry["partial"] = bool(target["gated"])
                    buckets["reusable_host"].append(entry)
                elif "extension" in rel_dir.lower() and extensions_jni:
                    entry["reason"] = "host exports an extensions JNI entry point"
                    buckets["adapter"].append(entry)
                else:
                    entry["reason"] = (
                        "no host-side evidence: no declared Java class in the host "
                        "dex, no JNI bridge class in the host dex, and no exported "
                        "extension JNI symbol"
                        + (f"; additionally gated by {target['gate']}"
                           if target["gated"] else ""))
                    buckets["engine_only"].append(entry)

    conflicts = [
        {"facility": "PartitionAlloc", "why": "host has its own allocator; a second copy corrupts refcounts and kills the process"},
        {"facility": "base::FeatureList", "why": "field-trial state must be one instance; a second makes extension features read different values"},
        {"facility": "Mojo interface registry", "why": "two registries cannot see each other's interfaces"},
        {"facility": "V8 snapshot", "why": "engine and host must use the same snapshot or the heap is corrupted"},
        {"facility": "BrowserProcess / Profile lifetime", "why": "constructing a second one inside the host violates the no-reinitialise rule"},
    ]

    present_classes = sorted({
        c for item in buckets["reusable_host"] for c in item.get("present_classes", [])})
    bridge_hits = sorted({
        c for item in buckets["reusable_host"]
        for c in item.get("jni_bridge_classes", [])} - set(present_classes))

    tree = _tree_version(root)
    return {
        "source_root": tree["path"],
        "tree": tree,
        "scan_roots": SCAN_ROOTS,
        "root_targets": ROOT_TARGETS,
        "host_evidence": {
            "dex_source": host_source,
            "dex_classes": len(hosts),
            **host_meta,
            "dynsym_source": dynsym_source,
            "dynamic_symbols": len(dynsyms),
        },
        "gated_targets": gated_targets,
        "total_targets": total_targets,
        "test_targets_excluded": test_targets,
        "missing_scan_roots": missing_roots,
        "extensions_jni_in_host": extensions_jni,
        "buckets": dict(buckets),
        "counts": {k: len(v) for k, v in buckets.items()},
        "host_extension_java_classes": present_classes,
        "host_extension_jni_bridge_classes": bridge_hits,
        "conflicts": conflicts,
        "top_external_deps": dep_counter.most_common(25),
        "measurement": ("python tools/analysis/extensions_closure.py "
                        "--summary --json artifacts/extensions-closure.json"),
    }


def _tree_version(root: Path) -> dict:
    lock = cc.load_lock()
    chromium = lock["upstreams"]["chromium"]
    # Repository-relative path only: the artifacts are committed, and an
    # absolute path would put the local username and checkout location into
    # the public history.
    try:
        info: dict = {"path": root.relative_to(cc.REPO_ROOT).as_posix()}
    except ValueError:
        info = {"path": root.name}
    try:
        proc = cc.run(["git", "-C", str(root), "describe", "--tags", "--always"],
                      check=False, quiet=True)
        if proc.returncode == 0 and proc.stdout.strip():
            info["describe"] = proc.stdout.strip()
    except Exception:
        pass
    expected = cc.REPO_ROOT / chromium["checkout"]
    if root.resolve() == expected.resolve():
        info.update(version=lock["host_target"]["chrome_version"],
                    commit=chromium["commit"], pinned=True)
    return info


def compare_to_artifact(data: dict) -> list[str]:
    path = cc.REPO_ROOT / "artifacts" / "extensions-closure.json"
    if not path.exists():
        return [f"{cc.rel(path)} missing; cannot verify the recorded numbers"]
    recorded = cc.load_json(path)
    problems = []
    keys = ("counts", "host_extension_java_classes",
            "host_extension_jni_bridge_classes", "extensions_jni_in_host",
            "gated_targets", "total_targets", "test_targets_excluded")
    for key in keys:
        if recorded.get(key) != data.get(key):
            problems.append(f"{key}: artifact={recorded.get(key)!r} "
                            f"now={data.get(key)!r}")
    return problems


def print_summary(data: dict) -> None:
    tree = data["tree"]
    print(f"source tree: {data['source_root']} "
          f"({tree.get('describe', 'version unknown')})")
    print(f"scan roots: {', '.join(data['scan_roots'])}")
    if data["missing_scan_roots"]:
        print(f"MISSING scan roots: {', '.join(data['missing_scan_roots'])}")
    ev = data["host_evidence"]
    print(f"host dex: {ev['dex_classes']} classes from {ev['dex_source']} "
          f"({', '.join(ev.get('host_versions', [])) or 'version unrecorded'})")
    print(f"host dynamic symbols: {ev['dynamic_symbols']} from {ev['dynsym_source']}")
    print(f"targets: {data['total_targets']} "
          f"(+{data['test_targets_excluded']} test-only, excluded), "
          f"gated by an extensions guard: {data['gated_targets']}")
    print("buckets:")
    for name, count in sorted(data["counts"].items()):
        print(f"  {name:16s} {count}")
    if data["host_extension_java_classes"]:
        print("extension Java classes in the host dex:")
        for name in data["host_extension_java_classes"]:
            print(f"  {name}")
    if data["host_extension_jni_bridge_classes"]:
        print("extension JNI bridge classes in the host dex (native half present):")
        for name in data["host_extension_jni_bridge_classes"]:
            print(f"  {name}")
    print("extension JNI entry points exported by the host: "
          + (", ".join(data["extensions_jni_in_host"]) or "none"))
    print("process-global conflicts (must not be duplicated):")
    for c in data["conflicts"]:
        print(f"  {c['facility']}: {c['why']}")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Classify the extensions GN closure")
    parser.add_argument("--json", type=Path, help="write the classification here")
    parser.add_argument("--summary", action="store_true")
    parser.add_argument("--source-root", type=Path,
                        help="Chromium checkout to analyse (default: upstream.lock)")
    parser.add_argument("--check", action="store_true",
                        help="assert the classification matches the checked-in artifact")
    args = parser.parse_args(argv)

    root = source_root(args.source_root)
    if not (root / "extensions").exists():
        cc.error(f"no extensions tree under {root}")
        return 1
    data = classify(root)
    if data["missing_scan_roots"]:
        cc.error("scan roots missing (incomplete checkout?): "
                 + ", ".join(data["missing_scan_roots"]))
        return 1
    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(data, indent=1, ensure_ascii=False) + "\n",
                             encoding="utf-8", newline="\n")
        cc.ok(f"wrote {cc.rel(args.json)}")
    if args.check:
        problems = compare_to_artifact(data)
        if data["extensions_jni_in_host"]:
            problems.append("host exports extension JNI entry points: "
                            + ", ".join(data["extensions_jni_in_host"][:5]))
        if not data["counts"].get("engine_only", 0):
            problems.append("no engine_only targets found; the tree layout changed")
        if problems:
            for p in problems:
                cc.error(p)
            return 1
        cc.ok("extensions closure matches the artifact: "
              f"{data['counts'].get('engine_only', 0)} engine-only, "
              f"{data['counts'].get('reusable_host', 0)} reusable, "
              f"{data['counts'].get('adapter', 0)} adapter")
        return 0
    if args.summary or not args.json:
        print_summary(data)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
