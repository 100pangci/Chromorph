# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""CEM test runner.

Tests are plain Python (no pytest dependency) and cover the parts of CEM that
can be verified without a device or a Chromium checkout:

  * lock parsing and pin consistency
  * patch series parsing and stack generation
  * export contract (map/header/json)
  * JNI contract (Java <-> C++)
  * the Java module compiles (when a toolchain is present)

Some checks depend on inputs that are deliberately not in the repository:
the NDK (hundreds of MiB), the upstream Chromium tree, and the multi-gigabyte
analysis evidence under artifacts/. Those checks are skipped with an explicit
reason when their input is absent, so a fresh clone runs green instead of red;
on a machine that has the inputs they always run.

    python tests/run_tests.py
    python tests/run_tests.py --verbose
    python tests/run_tests.py --strict   # missing inputs fail instead of skip
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import traceback
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO_ROOT))

from tools.build import jrun  # noqa: E402
from tools.lib import cem_common as cc  # noqa: E402

INTEGRATION_TESTS = [
    ("tests/test_patch_application.py", []),
    # Phase 2.1-3.0 §12: a real version-switch experiment. Moves the host
    # version and requires the live release feed to change the selected
    # release/grade. Skips offline.
    ("tests/test_artifact_update.py", []),
]

STRICT = False


class _Skip:
    """Sentinel returned by a test whose optional input is absent."""


SKIP = _Skip()


# ---------------------------------------------------------------------------
# Prerequisite probes. Each returns None when the input is present, or a
# human-readable reason it is not.
# ---------------------------------------------------------------------------

def need_ndk() -> str | None:
    try:
        cc.android_ndk_root()
        return None
    except Exception:
        return "Android NDK not found (set ANDROID_SDK_ROOT)"


def need_evidence(*names: str) -> str | None:
    missing = [n for n in names if not (REPO_ROOT / "artifacts" / n).exists()]
    if missing:
        return ("analysis evidence missing: " + ", ".join(missing)
                + " (regenerate with the tools in tools/analysis; not in git)")
    return None


def need_cryptography() -> str | None:
    try:
        import cryptography  # noqa: F401
        return None
    except Exception:
        return "Python cryptography package not installed"


def need_upstream() -> str | None:
    lock = cc.load_lock()
    checkout = lock["upstreams"]["chromium"]["checkout"]
    if not (REPO_ROOT / checkout / "extensions").exists():
        return f"{checkout} not checked out (run chromorph.py sync-upstream)"
    return None


def need_closure_inputs() -> str | None:
    """The closure check needs the 159 checkout plus its host-side evidence.

    The evidence files are what make the check meaningful; without them the
    tool would classify every target as engine-only again, which is exactly the
    vacuous result this check exists to prevent.
    """
    reasons = [need_upstream(),
               need_evidence("all-dex-classes.txt", "elf/official.dynsyms.txt")]
    reasons = [r for r in reasons if r]
    return "; ".join(reasons) if reasons else None


TESTS = [
    ("tests/test_phase9_timing.py", [], None),
    ("tests/test_start_order.py", [], None),
    ("tests/test_host_scheme.py", [], None),
    ("tests/test_popup_renderer_state.py", [], None),
    ("tests/test_cross_version_frame_matrix.py", [], None),
    ("tests/test_host_upgrade.py", [], None),
    ("tools/analysis/host_artifacts.py", [], None),
    ("tests/test_runtime_footprint.py", [], None),
    ("tests/test_release.py", [], None),
    ("tests/test_isolated_builder.py", [], None),
    ("tests/test_public_fetch.py", [], None),
    ("tools/sync/gen_stack.py", ["--check"], None),
    ("tools/build/verify_exports.py", [], None),
    # The engine cannot be compiled here, so the host-facing lifetime rules
    # (uninstall's upstream CHECK, UI-thread requirements, handle validity) are
    # asserted on the source text. See tools/build/verify_engine_lifetime.py.
    ("tools/build/verify_engine_lifetime.py", [], None),
    # The init state ladder is compiled for real against minimal stubs and
    # asserted to advance only where its rung is observable. Both halves guard
    # against the "init succeeded, so extensions are running" overclaim.
    ("tools/build/verify_engine_ladder.py", [], need_ndk),
    # The reference bootstrap is injected into SplitCompatApplication.java.
    # It is compiled here against stand-ins, and its call site is asserted to
    # be after initCommandLine. No-op when the upstream tree is not synced.
    ("tools/build/verify_reference_bootstrap.py", [], None),
    # The acceptance run rests on four upstream facts (--load-extension is
    # consumed, the branding gate cannot fire, kEnableExtensionsAndroid
    # defaults off, the fixture is MV3). If upstream changes one, acceptance
    # would silently measure nothing; this keeps that from going unnoticed.
    ("tools/build/verify_reference_runtime_chain.py", [], None),
    ("tools/build/gen_host_symbols.py", ["--check"], None),
    ("tools/build/verify_mangling.py", [], need_ndk),
    ("tools/build/verify_jni.py", [], None),
    # The G8 CRX fixture signs the exact byte range crx_file::Verify checks and
    # re-verifies its own output, including the tampered-signature negative
    # case. A broken generator would make device acceptance prove nothing.
    ("tests/fixtures/crx/build_crx3.py", ["--self-test"], need_cryptography),
    ("tools/analysis/api_contract.py", [], None),
    ("tools/analysis/verify_hook_strategy.py", [], None),
    # AGENTS.md's permanent architecture gates: stack coverage, no build-script
    # patch application, production safety defaults, 0 browser product targets
    # in the runtime closure, and a current provenance manifest.
    ("tools/analysis/architecture_gates.py", [], None),
    ("tools/build/syntax_check_native.py", [], need_ndk),
    # Native-integration phase 2. Three claims the rest of the docs depend on,
    # each of which a later edit could silently invalidate:
    #   * every J/N mux method still resolves, and the isIncognito switch number
    #     read from the dex still matches the constant in the native probe;
    #   * the extensions closure is still entirely engine-only;
    #   * the probe's Java and C++ JNI surfaces still agree.
    ("tools/analysis/host_interface_identify.py", ["--check"],
     lambda: need_evidence("elf/libchrome.so", "orderfile/orderfile.arm64.out",
                           "dex-scratch/base.disasm.txt",
                           "dex-scratch/split.disasm.txt")),
    ("tools/analysis/extensions_closure.py", ["--check"], need_closure_inputs),
    ("tools/build/build_host_probe.py", ["--check"], None),
]


def run_tool(script: str, args: list[str]) -> tuple[bool, str]:
    # Keep diagnostics from the Python checks intact on Windows consoles
    # whose legacy encoding cannot represent the reports' punctuation.
    cmd = [sys.executable, "-X", "utf8", str(REPO_ROOT / script), *args]
    proc = subprocess.run(cmd, capture_output=True, encoding="utf-8", errors="replace")
    output = (proc.stdout or "") + (proc.stderr or "")
    return proc.returncode == 0, output


def test_lock_consistency() -> tuple[bool, str]:
    lock = cc.load_lock()
    problems = []
    host = lock["host_target"]
    chromium = lock["upstreams"]["chromium"]
    if chromium["commit"] != host["chromium_commit"]:
        problems.append("chromium commit != host_target.chromium_commit")
    if chromium["tag"] != host["chromium_tag"]:
        problems.append("chromium tag != host_target.chromium_tag")
    thorium = lock["upstreams"]["thorium"]
    if thorium.get("milestone") != host["milestone"]:
        problems.append("thorium milestone != chromium milestone")
    for name, spec in lock["upstreams"].items():
        if len(spec["commit"]) != 40:
            problems.append(f"{name}: commit is not a full sha1")
        if not spec.get("license"):
            problems.append(f"{name}: no license recorded")
    return not problems, "\n".join(problems) or "lock is internally consistent"


def test_stack_generation() -> tuple[bool, str]:
    from tools.sync import gen_stack

    full = gen_stack.build_full_stack()
    minimal = gen_stack.build_minimal_stack()
    problems = []
    if len(full["patches"]) < 50:
        problems.append(f"full stack suspiciously small: {len(full['patches'])}")
    if len(minimal["patches"]) < 5:
        problems.append(f"minimal stack suspiciously small: {len(minimal['patches'])}")
    names = [p["patch"] for p in minimal["patches"]]
    for required in ("android-extensions-support", "android-extensions-opt-in-ui"):
        if not any(required in n for n in names):
            problems.append(f"minimal stack missing {required}")
    return not problems, "\n".join(problems) or (
        f"full={len(full['patches'])}, minimal={len(minimal['patches'])}")


def test_vendor_manifest() -> tuple[bool, str]:
    manifest = cc.PATCHES_DIR / "vendor" / "MANIFEST.json"
    if not manifest.exists():
        return False, "patches/vendor/MANIFEST.json missing (run gen_vendor_manifest.py)"
    data = cc.load_json(manifest)
    bad = []
    listed = set()
    for item in data["files"]:
        listed.add(item["path"])
        path = cc.REPO_ROOT / item["path"]
        if not path.exists():
            bad.append(f"{item['path']} missing")
        elif cc.sha256_file(path) != item["sha256"]:
            bad.append(f"{item['path']} digest mismatch")
    # Coverage matters as much as the digests: a manifest that pins only some
    # of the vendored patches silently stops protecting the rest. The earlier
    # manifest listed 11 of 165 files and every check passed. Regenerate with
    # tools/sync/gen_vendor_manifest.py, which rglobs the whole directory.
    actual = {cc.rel(p) for p in (cc.PATCHES_DIR / "vendor").rglob("*")
              if p.is_file() and p.name not in ("MANIFEST.json", "series.txt")}
    unlisted = sorted(actual - listed)
    if unlisted:
        bad.append(f"{len(unlisted)} vendored file(s) not in MANIFEST: "
                   + ", ".join(unlisted[:5]))
    return not bad, "\n".join(bad) or (
        f"{len(data['files'])} vendored files verified; manifest covers all "
        f"{len(actual)}")


def test_host_dex_parser() -> tuple[bool, str]:
    """The runtime DEX parser, run against a real pulled APK.

    This is the one place the "resolve the switch number from installed
    bytecode" claim is executable without a device. It compiles the shipped
    HostDex.java plus tests/HostDexTest.java and asserts the measured facts
    (ZJ descriptor, isIncognito=133, isDestroyed=130) on the Chrome 158 pull,
    which were first confirmed with dexdump. A parser regression that silently
    shifts strings or reads the wrong header offset fails here instead of
    surfacing as an unexplained UNRESOLVED in logcat.

    The test also carries a synthetic-dex suite that needs no pulled APK: it
    exercises every const form, both invoke-static encodings, bad registers,
    duplicate/conflicting candidates, truncated instructions and implausible
    header counts. That part always runs, so a fresh clone still tests the
    parser.
    """
    apks = [p for p in (REPO_ROOT / "artifacts" / "chrome-apks").glob("*.apk")
            if p.name in ("base.apk", "split_chrome.apk")]
    if not apks:
        return SKIP, "pulled Chrome APKs missing (artifacts/chrome-apks)"
    # A second real build with a different switch map. The same version
    # number must not imply the same numbers: official 158 has
    # isIncognito=133/isDestroyed=130, ChromePublic 159 has no isIncognito and
    # isDestroyed=128. Including it here makes that measured difference a
    # locked test, not a paragraph in a doc.
    for extra in sorted((REPO_ROOT / "artifacts" / "prebuilt").glob(
            "chrome-public-*/ChromePublic_arm64.apk")):
        apks.append(extra)
        break
    # Titanium 158 is the third build the host matrix documents
    # (isDestroyed=ZJ#132). Its file name carries a build timestamp, so it is
    # matched by the directory, which is pinned in artifacts.lock.
    for extra in sorted((REPO_ROOT / "artifacts" / "prebuilt").glob(
            "titanium-158.*/*.apk")):
        apks.append(extra)
        break
    try:
        javac = cc.java_tool("javac")
        java = cc.java_tool("java")
    except cc.CemError as exc:
        return False, str(exc)
    src_root = REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java"
    annotations = sorted((src_root / "org" / "cem" / "loader" / "annotations").glob("*.java"))
    test_classes = REPO_ROOT / "builds" / "tests" / "hostdex"
    out = test_classes / "classes"
    out.mkdir(parents=True, exist_ok=True)
    cmd = [str(javac), "-d", str(out)]
    cmd += [str(p) for p in annotations]
    cmd.append(str(src_root / "org" / "cem" / "loader" / "host" / "HostDex.java"))
    cmd.append(str(REPO_ROOT / "tests" / "HostDexTest.java"))
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
    if proc.returncode != 0:
        return False, "javac failed:\n" + proc.stdout + proc.stderr
    try:
        run = subprocess.run([str(java), "-Xmx2g", "-cp", str(out),
                              "org.cem.loader.host.HostDexTest",
                              *[str(p) for p in apks]],
                             capture_output=True, text=True, timeout=600)
    except subprocess.TimeoutExpired:
        return False, "HostDexTest exceeded 300 s (parser loop or huge APK)"
    finally:
        jrun.sweep_orphans(quiet=True)
    detail = (run.stdout + run.stderr).strip()
    return run.returncode == 0, detail


def test_host_integration_contract() -> tuple[bool, str]:
    """Offline host-identity contract: entries, documents, refresh slots.

    Compiles the pure-Java host-contract types (HostTabContext,
    NavigationMirror, NativePageSemantics) and runs the invariant suite. These
    rules decide whether two repeated URLs are distinct history entries,
    whether replaceState may create a host entry, when a pending mirror may
    claim a commit, and which obfuscated NativePage slot is refresh. A
    regression here is visible without a device and without logcat.
    """
    try:
        javac = cc.java_tool("javac")
        java = cc.java_tool("java")
    except cc.CemError as exc:
        return False, str(exc)
    src_root = REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java"
    annotations = sorted((src_root / "org" / "cem" / "loader" / "annotations").glob("*.java"))
    out = REPO_ROOT / "builds" / "tests" / "host-contract" / "classes"
    out.mkdir(parents=True, exist_ok=True)
    host_root = src_root / "org" / "cem" / "loader" / "host"
    sources = [str(p) for p in annotations] + [
        str(host_root / "HostDex.java"),
        str(host_root / "HostTabContext.java"),
        str(host_root / "HostFrameTree.java"),
        str(host_root / "ChildHistory.java"),
        str(host_root / "ContentScriptBundle.java"),
        str(host_root / "ContentScriptPlan.java"),
        str(host_root / "DocumentInjection.java"),
        str(host_root / "PageHistory.java"),
        str(host_root.parent / "ui" / "ToolbarRefresh.java"),
        str(host_root / "DocumentRequests.java"),
        str(host_root / "ExtensionTabPlacement.java"),
        str(host_root.parent / "dnr" / "DnrTargetSessions.java"),
        str(REPO_ROOT / "tests" / "DnrTargetSessionsTest.java"),
        str(host_root.parent / "ipc" / "Json.java"),
        str(host_root / "NavigationMirror.java"),
        str(host_root / "NativePageSemantics.java"),
        str(REPO_ROOT / "tests" / "HostIntegrationContractTest.java"),
    ]
    proc = subprocess.run(
        [str(javac), "-encoding", "UTF-8", "-d", str(out), *sources],
        capture_output=True, text=True, timeout=300)
    if proc.returncode != 0:
        return False, "javac failed:\n" + proc.stdout + proc.stderr
    try:
        run = subprocess.run(
            [str(java), "-cp", str(out),
             "org.cem.loader.host.HostIntegrationContractTest"],
            capture_output=True, text=True, timeout=120)
    finally:
        jrun.sweep_orphans(quiet=True)
    detail = (run.stdout + run.stderr).strip()
    return run.returncode == 0, detail


def test_script_schedule() -> tuple[bool, str]:
    compiler = shutil.which("c++") or shutil.which("clang++") or shutil.which("g++")
    msvc = shutil.which("cl.exe") if os.name == "nt" else None
    if not (compiler or msvc):
        return SKIP, "host C++20 compiler unavailable"
    output = REPO_ROOT / "builds" / "tests" / "content_script_schedule"
    if os.name == "nt":
        output = output.with_suffix(".exe")
    output.parent.mkdir(parents=True, exist_ok=True)
    source = REPO_ROOT / "tests/content_script_schedule_test.cc"
    if msvc:
        command = [msvc, "/nologo", "/std:c++20", "/EHsc", "/W4", "/WX", "/UNDEBUG",
                   "/I" + str(REPO_ROOT), str(source), "/Fo" + str(output.with_suffix(".obj")),
                   "/Fe" + str(output)]
    else:
        command = [compiler, "-std=c++20", "-Wall", "-Wextra", "-Werror", "-UNDEBUG",
                   "-I", str(REPO_ROOT), str(source), "-o", str(output)]
    subprocess.run(command, check=True, timeout=90)
    result = subprocess.run([str(output)], timeout=10)
    return result.returncode == 0, "ordered claims, replay, empty phases and bounds"


def test_content_transport() -> tuple[bool, str]:
    node = shutil.which("node")
    if not node:
        return SKIP, "Node.js unavailable for the isolated content transport test"
    result = subprocess.run([node, str(REPO_ROOT / "tests" / "content_transport_test.cjs")],
                            capture_output=True, text=True, timeout=20)
    return result.returncode == 0, (result.stdout + result.stderr).strip()


def native_bridge_jvm_test(name: str) -> tuple[bool, str]:
    """Exercise the Android-independent staging code with real files on the JVM."""
    try:
        javac = cc.java_tool("javac")
        java = cc.java_tool("java")
    except cc.CemError as exc:
        return False, str(exc)
    src_root = REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java"
    out = REPO_ROOT / "builds" / "tests" / name / "classes"
    out.mkdir(parents=True, exist_ok=True)
    proc = subprocess.run(
        [str(javac), "-encoding", "UTF-8", "-d", str(out),
         str(src_root / "org" / "cem" / "loader" / "nativebridge" / f"{name}.java"),
         str(REPO_ROOT / "tests" / f"{name}Test.java")],
        capture_output=True, text=True, timeout=300)
    if proc.returncode != 0:
        return False, "javac failed:\n" + proc.stdout + proc.stderr
    try:
        run = subprocess.run(
            [str(java), "-cp", str(out), f"org.cem.loader.nativebridge.{name}Test"],
            capture_output=True, text=True, timeout=300)
    finally:
        jrun.sweep_orphans(quiet=True)
    detail = (run.stdout + run.stderr).strip()
    return run.returncode == 0, detail


def test_capability_ipc() -> tuple[bool, str]:
    """The capability ladder and the IPC protocol, on a plain JVM.

    These two are the parts of this phase that must be correct before a device
    or an engine exists: a capability may not become AVAILABLE without a real
    validation, and the IPC peer must reject an unauthenticated or
    build-mismatched handshake, honour timeouts/cancellation/backpressure, and
    keep its framing bounds. All of that is asserted here against the same
    source files the module ships.
    """
    try:
        javac = cc.java_tool("javac")
        java = cc.java_tool("java")
    except cc.CemError as exc:
        return False, str(exc)
    src_root = REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java"
    capability = sorted((src_root / "org" / "cem" / "loader" / "capability").glob("*.java"))
    ipc = sorted((src_root / "org" / "cem" / "loader" / "ipc").glob("*.java"))
    if not capability or not ipc:
        return False, "capability/ipc sources missing"
    out = REPO_ROOT / "builds" / "tests" / "capability-ipc" / "classes"
    out.mkdir(parents=True, exist_ok=True)
    cmd = [str(javac), "-encoding", "UTF-8", "-d", str(out)]
    cmd += [str(p) for p in capability] + [str(p) for p in ipc]
    cmd.append(str(src_root / "org" / "cem" / "loader" / "host" / "HostFrameTree.java"))
    cmd.append(str(REPO_ROOT / "tests" / "HostFrameIpcFixture.java"))
    cmd.append(str(REPO_ROOT / "tests" / "CapabilityIpcTest.java"))
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
    if proc.returncode != 0:
        return False, "javac failed:\n" + proc.stdout + proc.stderr
    try:
        run = subprocess.run(
            [str(java), "-cp", str(out),
             "org.cem.loader.tests.CapabilityIpcTest"],
            capture_output=True, text=True, timeout=300)
    finally:
        jrun.sweep_orphans(quiet=True)
    detail = (run.stdout + run.stderr).strip()
    return run.returncode == 0, detail


def test_engine_identity() -> tuple[bool, str]:
    """The engine identity is derived from the checkout, not hardcoded.

    BUILD.gn calls engine/gen_identity.py at gn-gen time. This drives the
    script on synthetic VERSION/LASTCHANGE files: a valid pair must produce the
    exact version string and commit, and a malformed or missing input must
    fail. A regression to a literal in BUILD.gn is caught by a separate check
    that the file contains no hardcoded commit.
    """
    import json
    import tempfile

    script = REPO_ROOT / "engine" / "gen_identity.py"
    gn = REPO_ROOT / "engine" / "BUILD.gn"
    if not script.is_file():
        return False, "engine/gen_identity.py missing"
    text = gn.read_text(encoding="utf-8")
    if "dddaafb376caed960222ec039fe068737c3bb2db" in text:
        return False, "engine/BUILD.gn still hardcodes the Chromium commit"
    if "159.0.8154.58" in text:
        return False, "engine/BUILD.gn still hardcodes the Chromium version"
    with tempfile.TemporaryDirectory() as td:
        root = Path(td)
        version = root / "VERSION"
        lastchange = root / "LASTCHANGE"
        version.write_text("MAJOR=159\nMINOR=0\nBUILD=8154\nPATCH=58\n",
                           encoding="utf-8")
        lastchange.write_text(
            "LASTCHANGE=dddaafb376caed960222ec039fe068737c3bb2db\n",
            encoding="utf-8")

        def run(*args):
            return subprocess.run(
                [sys.executable, "-I", str(script), *args],
                capture_output=True, text=True, timeout=60)

        ok = run("--version-file", str(version),
                 "--lastchange-file", str(lastchange))
        if ok.returncode != 0:
            return False, "valid inputs rejected:\n" + ok.stderr
        data = json.loads(ok.stdout)
        if data.get("version") != "159.0.8154.58":
            return False, f"version mismatch: {data}"
        if data.get("commit") != "dddaafb376caed960222ec039fe068737c3bb2db":
            return False, f"commit mismatch: {data}"

        version.write_text("MAJOR=159\nMINOR=zero\nBUILD=8154\nPATCH=58\n",
                           encoding="utf-8")
        bad = run("--version-file", str(version),
                  "--lastchange-file", str(lastchange))
        if bad.returncode == 0:
            return False, "non-numeric MINOR was accepted"

        version.write_text("MAJOR=159\nMINOR=0\nBUILD=8154\nPATCH=58\n",
                           encoding="utf-8")
        lastchange.write_text("LASTCHANGE=deadbeef\n", encoding="utf-8")
        bad = run("--version-file", str(version),
                  "--lastchange-file", str(lastchange))
        if bad.returncode == 0:
            return False, "short commit was accepted"

        bad = run("--version-file", str(root / "absent"),
                  "--lastchange-file", str(lastchange))
        if bad.returncode == 0:
            return False, "missing VERSION was accepted"
    return True, "identity derived from checkout; malformed inputs refused"


def test_engine_host() -> tuple[bool, str]:
    """The engine host's routing and its honesty about an absent runtime.

    Compiles the real engine host sources plus the loader's IPC/capability
    classes and runs them over an in-memory transport. Asserts the HELLO_ACK
    capability map never advertises an extension capability when the runtime
    is absent, that engine.health says UNAVAILABLE, and that extension
    requests fail NOT_AVAILABLE instead of returning an empty success.
    """
    try:
        javac = cc.java_tool("javac")
        java = cc.java_tool("java")
        platform = cc.android_platform_jar()
    except cc.CemError as exc:
        return False, str(exc)
    src_root = REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java"
    host_src = sorted((REPO_ROOT / "engine" / "host" / "src").rglob("*.java"))
    ipc = sorted((src_root / "org" / "cem" / "loader" / "ipc").rglob("*.java"))
    capability = sorted((src_root / "org" / "cem" / "loader" / "capability").glob("*.java"))
    if not host_src or not ipc or not capability:
        return False, "engine host or loader IPC sources missing"
    out = REPO_ROOT / "builds" / "tests" / "engine-host" / "classes"
    out.mkdir(parents=True, exist_ok=True)
    cmd = [str(javac), "-encoding", "UTF-8", "-d", str(out),
           "-classpath", str(platform)]
    cmd += [str(p) for p in host_src] + [str(p) for p in ipc] \
        + [str(p) for p in capability]
    cmd.append(str(REPO_ROOT / "tests" / "EngineHostTest.java"))
    cmd += [str(REPO_ROOT / "engine/extension_apk/java/src/org/chromorph/extension_runtime/CrxUpload.java"),
            str(src_root / "org/cem/loader/ui/CrxUploadPacer.java"),
            str(REPO_ROOT / "tests/CrxUploadTest.java")]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
    if proc.returncode != 0:
        return False, "javac failed:\n" + proc.stdout + proc.stderr
    try:
        run = subprocess.run(
            [str(java), "-cp", str(out) + os.pathsep + str(platform),
             "org.cem.enginehost.EngineHostTest"],
            capture_output=True, text=True, timeout=300)
        if run.returncode == 0:
            upload = subprocess.run(
                [str(java), "-cp", str(out) + os.pathsep + str(platform),
                 "org.chromorph.extension_runtime.CrxUploadTest"],
                capture_output=True, text=True, timeout=60)
            return upload.returncode == 0, (run.stdout + run.stderr
                                            + upload.stdout + upload.stderr).strip()
    finally:
        jrun.sweep_orphans(quiet=True)
    detail = (run.stdout + run.stderr).strip()
    return run.returncode == 0, detail


def test_report_key_contract() -> tuple[bool, str]:
    """The load-report key the Java side reads exists in the C++ serializer.

    `NativeLoader.verifyEngineIdentity` compared the running engine's build id
    against the manifest by reading a report key. The first draft read
    `build_id`, but the C++ serializer emits `engine_build` -- so the check
    found nothing on every load and failed every engine with "no build id", a
    false negative that shut the engine down. This asserts the two ends agree
    without needing a device.
    """
    jni = REPO_ROOT / "loader" / "native" / "cem_loader_jni.cpp"
    java = (REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java" / "org"
            / "cem" / "loader" / "nativebridge" / "NativeLoader.java")
    cpp_text = jni.read_text(encoding="utf-8")
    java_text = java.read_text(encoding="utf-8")
    emitted = set(re.findall(r'out \+= "([a-z_]+)="', cpp_text))
    if not emitted:
        return False, f"no report keys found in {cc.rel(jni)}"
    # Keys the Java side reads out of the parsed report.
    read = set(re.findall(r'report\.get\("([a-z_]+)"\)', java_text))
    missing = sorted(k for k in read if k not in emitted)
    if missing:
        return False, (f"NativeLoader reads report key(s) the serializer never "
                       f"emits: {missing}; emitted={sorted(emitted)}")
    if "engine_build" not in read:
        return False, ("NativeLoader.verifyEngineIdentity no longer reads "
                       "`engine_build`; the identity check would be a no-op")
    return True, f"report keys agree ({len(read)} read, all emitted)"


def test_engine_input_gate() -> tuple[bool, str]:
    """Only an exact-grade artifact may be an engine input (policy, executable).

    The gate is what turns "analysis samples are not engines" from a doc line
    into a check. Both directions are asserted: the exact-grade prebuilt must
    pass, and a same-family-but-different-version artifact must be refused.
    """
    gate = REPO_ROOT / "tools" / "sync" / "verify_artifacts.py"
    exact = "chrome-public-159.0.8154.58"
    sample = "titanium-158.0.8127.107"
    lock = cc.load_json(REPO_ROOT / "artifacts.lock")
    if exact not in lock["artifacts"] or sample not in lock["artifacts"]:
        return False, "artifacts.lock is missing the ids this test expects"
    if not (REPO_ROOT / "artifacts" / "prebuilt").exists():
        return SKIP, "prebuilt cache absent (run sync-artifacts)"

    ok = subprocess.run([sys.executable, str(gate), "--require-engine-input", exact],
                        capture_output=True, text=True)
    if ok.returncode != 0:
        return False, f"exact artifact was refused:\n{ok.stdout}{ok.stderr}"
    bad = subprocess.run([sys.executable, str(gate), "--require-engine-input", sample],
                         capture_output=True, text=True)
    if bad.returncode == 0:
        return False, "non-exact artifact was allowed as an engine input"
    refusal = bad.stdout + bad.stderr
    if "only 'exact' may be an engine input" not in refusal:
        return False, "refusal did not state the policy reason"
    return True, f"{exact} allowed; {sample} refused with the policy reason"


def test_native_engine_workflow() -> tuple[bool, str]:
    """The heavy build workflow must stay manual-only and opt-in for cost.

    A push or PR must never start a multi-hour Chromium build, and a dispatch
    must never spend money without an explicit input. Both are one edit away
    from being silently undone, so they are asserted here.

    Parsed with text checks instead of PyYAML: cem_common promises JSON as the
    only serialization dependency, and the workflow file is ours to keep in
    the shape asserted below.
    """
    path = REPO_ROOT / ".github" / "workflows" / "native-engine-build.yml"
    if not path.exists():
        return False, "native-engine-build.yml missing"
    text = path.read_text(encoding="utf-8")
    problems = []
    # The `on:` block must contain workflow_dispatch and no other trigger.
    on_match = re.search(r"(?m)^on:\s*$(.*?)(?=^\S)", text, re.S)
    on_block = on_match.group(1) if on_match else ""
    top_triggers = [m.group(1) for m in
                    re.finditer(r"(?m)^  ([A-Za-z_][\w-]*):\s*$", on_block)]
    if top_triggers != ["workflow_dispatch"]:
        problems.append(f"triggers are {top_triggers}; must be manual-only")
    # paid_runners must default to false wherever it is declared.
    paid = re.search(r"(?m)^(\s*)paid_runners:[^\n]*\n((?:\1\s+[^\n]*\n)*)", text)
    if not paid or not re.search(r"(?m)^\s+default:\s*false\s*$", paid.group(2)):
        problems.append("paid_runners default false not found; a dispatch would spend money")
    if not re.search(r"(?m)^\s*-\s*prebuilt-first\s*$", text):
        problems.append("prebuilt-first is not a mode option")
    gate = re.search(r"(?m)^\s*if:\s*(.*can_build_engine.*)$", text)
    if not gate or "needs.preflight.outputs.can_build_engine == 'true'" not in gate.group(1):
        problems.append("engine job is not gated on the resource preflight")
    return not problems, "\n".join(problems) or (
        "manual-only, paid_runners default off, preflight-gated engine job")


def test_reference_acceptance_contracts() -> tuple[bool, str]:
    """The acceptance harness's pure verdict machinery, checked offline.

    The device run is where the evidence comes from, but the pieces that
    decide whether evidence counts must be right before a device is involved:
    the extension id derived from the canonical path (the /data/user/0 symlink
    trap is asserted in both directions), the marker parser, and the level
    arithmetic -- a level with no executed checks must never be "achieved",
    because that is the vacuous pass the harness exists to prevent.

    The fixture source is also asserted: the content script must use the
    sendMessage callback, and must not wait for an onMessage event. That shape
    was a real bug that made a working runtime report a false failure.
    """
    import contextlib
    import importlib.util
    import io

    path = (REPO_ROOT / "tests" / "reference-acceptance"
            / "run_acceptance.py")
    spec = importlib.util.spec_from_file_location("cem_reference_acceptance",
                                                  path)
    if spec is None or spec.loader is None:
        return False, f"cannot load {path}"
    mod = importlib.util.module_from_spec(spec)
    # Register before executing: dataclasses resolves the module's string
    # annotations through sys.modules[cls.__module__], which is None for a
    # spec-loaded module that was never inserted.
    sys.modules[spec.name] = mod
    try:
        spec.loader.exec_module(mod)
    except Exception:
        return False, traceback.format_exc()

    problems = []
    canonical = "/data/data/org.cem.reference/files/cem/extensions/hello"
    symlinked = "/data/user/0/org.cem.reference/files/cem/extensions/hello"
    expected = "dmlidcpfmjaibafcindhmpnhlfocofmc"
    if mod.extension_id_for_path(canonical) != expected:
        problems.append("canonical fixture path does not derive "
                        f"{expected}: "
                        f"{mod.extension_id_for_path(canonical)}")
    if mod.extension_id_for_path(symlinked) == expected:
        problems.append("the symlinked spelling derived the canonical id; "
                        "the canonicalization contract is not tested")
    # The negative no-marker checks must require a positive page load signal;
    # a navigation that never reached the page must not read as "the
    # extension did not run".
    nav = mod.NavResult(nonce="n")
    if getattr(nav, "page_loaded", None) is not False:
        problems.append("NavResult no longer defaults page_loaded to False")
    source = path.read_text(encoding="utf-8")
    for name in ("negative.disabled_no_marker", "negative.uninstalled_no_marker"):
        idx = source.find(name)
        if idx < 0:
            problems.append(f"{name} is missing from the harness")
            continue
        window = source[idx: idx + 1200]
        if "page_loaded" not in window:
            problems.append(f"{name} accepts an absence without a page load "
                            "proof")
    marker = (
        '<div id="cem-acceptance-marker" data-stage="done" data-run="run-1" '
        'data-runtime="dmlidcpfmjaibafcindhmpnhlfocofmc" data-storage="run-1" '
        'data-echo="sw-alive" data-nonce="n-1" data-fromtab="7" '
        'data-href="http://127.0.0.1:8000/index.html?nonce=n-1" '
        'style="display: none;"></div>')
    attrs = mod.parse_marker(marker)
    for key, want in (("stage", "done"), ("run", "run-1"),
                      ("runtime", "dmlidcpfmjaibafcindhmpnhlfocofmc"),
                      ("storage", "run-1"), ("echo", "sw-alive"),
                      ("nonce", "n-1"), ("fromtab", "7")):
        if attrs.get(key) != want:
            problems.append(f"marker parser lost {key}: {attrs.get(key)!r}")
    with contextlib.redirect_stdout(io.StringIO()):
        stopped = mod.Reporter()
        stopped.passed("seeded", "seeded.ok", "ok")
        stopped.failed("registered", "registered.bad", "bad")
        empty = mod.Reporter()
        registered = mod.Reporter()
        registered.passed("seeded", "seeded.ok", "ok")
        registered.passed("registered", "registered.ok", "ok")
    if stopped.level_achieved("running") != "seeded":
        problems.append("a registered failure still achieved a higher level: "
                        f"{stopped.level_achieved('running')}")
    if empty.level_achieved("seeded") != "none":
        problems.append("a level with no executed checks was reported as "
                        "achieved")
    if registered.level_achieved("registered") != "registered":
        problems.append("a fully passing registered run did not achieve "
                        "registered")
    fixture = REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "assets" \
        / "acceptance" / "fixture"
    content = (fixture / "content.js").read_text(encoding="utf-8")
    background = (fixture / "background.js").read_text(encoding="utf-8")
    if "chrome.runtime.sendMessage" not in content:
        problems.append("content fixture no longer sends a runtime message")
    if "response.type !== 'echo'" not in content:
        problems.append("content fixture no longer requires the echo reply")
    if re.search(r"chrome\.runtime\.onMessage\.addListener", content):
        problems.append("content fixture waits for its own onMessage event "
                        "again; the sendMessage callback is the reply")
    if "sendResponse(" not in background or "return true" not in background:
        problems.append("background fixture no longer keeps the sendResponse "
                        "channel open")
    return not problems, "\n".join(problems) or (
        "id/path, marker, level gating and fixture messaging contracts hold")


def test_host_adapters_present() -> tuple[bool, str]:
    # Host adapters are the classes that declare the compatibility contract.
    # Upstream UI ports can also be named "...Adapter" (for example the
    # RecyclerView-based ExtensionsMenuListAdapter) and are not host
    # compatibility adapters, so match the contract instead of the suffix.
    adapter_files = list((REPO_ROOT / "loader" / "lsposed" / "src" / "main"
                          / "java").rglob("*Adapter.java"))
    adapters = []
    for path in adapter_files:
        if path.stem in ("HostAdapter", "HostAdapterRegistry"):
            continue
        text = path.read_text(encoding="utf-8")
        if re.search(r"\bimplements\s+HostAdapter\b|\bextends\s+HostAdapter\b", text):
            adapters.append(path)
    if not adapters:
        return False, "no host adapters found"
    registry = REPO_ROOT / "loader" / "lsposed" / "src" / "main" / "java" / "org" / "cem" / "loader" / "compatibility" / "HostAdapterRegistry.java"
    text = registry.read_text(encoding="utf-8") if registry.exists() else ""
    problems = []
    if not registry.exists():
        problems.append("HostAdapterRegistry.java missing")
    for adapter in adapters:
        name = adapter.stem
        if name in ("HostAdapter", "HostAdapterRegistry"):
            continue
        if f"new {name}()" not in text:
            problems.append(f"{name} not registered")
    return not problems, "\n".join(problems) or f"{len(adapters)} adapters registered"


def skipped(prereq) -> str | None:
    """Return the skip reason for a missing prerequisite, honouring --strict."""
    if prereq is None:
        return None
    reason = prereq()
    if reason is None:
        return None
    if STRICT:
        return None
    return reason


def main(argv=None) -> int:
    global STRICT
    parser = argparse.ArgumentParser(description="Run CEM tests")
    parser.add_argument("--verbose", action="store_true")
    parser.add_argument("--strict", action="store_true",
                        help="fail instead of skip when an optional input is missing")
    args = parser.parse_args(argv)
    STRICT = args.strict

    cases = [
        ("lock consistency", test_lock_consistency),
        ("stack generation", test_stack_generation),
        ("vendor manifest", test_vendor_manifest),
        ("host adapters", test_host_adapters_present),
        ("host dex parser", test_host_dex_parser),
        ("host integration contract", test_host_integration_contract),
        ("native script schedule", test_script_schedule),
        ("isolated content transport", test_content_transport),
        ("engine manifest", lambda: native_bridge_jvm_test("EngineManifest")),
        ("read-only JNI libraries", lambda: native_bridge_jvm_test("ModuleNativeLibrary")),
        ("verified host accessors", lambda: native_bridge_jvm_test("HostProbeValues")),
        ("capability framework + IPC", test_capability_ipc),
        ("engine host routing/honesty", test_engine_host),
        ("engine identity from checkout", test_engine_identity),
        ("report key contract", test_report_key_contract),
        ("engine input gate", test_engine_input_gate),
        ("native engine workflow", test_native_engine_workflow),
        ("reference acceptance contracts", test_reference_acceptance_contracts),
    ]
    failures = 0
    skips = 0
    for name, fn in cases:
        try:
            ok, detail = fn()
        except Exception:
            ok, detail = False, traceback.format_exc()
        if ok is SKIP:
            if STRICT:
                ok, detail = False, "missing optional input (--strict): " + detail
            else:
                print(f"[SKIP] {name}: {detail}")
                skips += 1
                continue
        status = "PASS" if ok else "FAIL"
        print(f"[{status}] {name}: {detail}")
        if not ok:
            failures += 1

    # Fast contract checks.
    for script, tool_args, prereq in TESTS:
        reason = skipped(prereq)
        if reason is not None:
            print(f"[SKIP] {script} {' '.join(tool_args)}: {reason}")
            skips += 1
            continue
        ok, output = run_tool(script, tool_args)
        print(f"[{'PASS' if ok else 'FAIL'}] {script} {' '.join(tool_args)}")
        if not ok or args.verbose:
            print(output.rstrip())
        if not ok:
            failures += 1

    # Network-backed integration tests, run last. --strict is passed through so
    # an offline run fails here too instead of reporting a skip as success.
    for script, tool_args in INTEGRATION_TESTS:
        carried = list(tool_args) + (["--strict"] if STRICT else [])
        ok, output = run_tool(script, carried)
        print(f"[{'PASS' if ok else 'FAIL'}] {script} {' '.join(tool_args)}")
        if not ok or args.verbose:
            print(output.rstrip())
        if not ok:
            failures += 1

    jrun.sweep_orphans(quiet=True)
    summary = f"\n{failures} failure(s)"
    if skips:
        summary += f", {skips} skipped (missing optional input; see reasons above)"
    print(summary)
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
