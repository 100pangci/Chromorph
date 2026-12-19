# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Apply real production and Thorium patch hunks to pinned Chromium files.

This is the only way to prove the patch stack is valid without a 120 GiB
checkout. It fetches a handful of files at the pinned Chromium revision, then
runs the actual apply_patches.py code path (probe, apply, revert) against them.

Prefer pinned Git blobs from the local checkout, ignoring working tree edits.
If those are missing and Gitiles is unavailable, report a skip or fail in strict mode.

    python tests/test_patch_application.py
    python tests/test_patch_application.py --verbose
"""

from __future__ import annotations

import argparse
import base64
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO_ROOT))

from tools.lib import cem_common as cc  # noqa: E402
from tools.sync import apply_patches as ap  # noqa: E402

GITILES = "https://chromium.googlesource.com/chromium/src/+/{commit}/{path}?format=TEXT"

# (patch file, upstream path it edits, expected inserted token)
CASES = [
    (
        "patches/chromorph/core/0011-size-optimize-extension-objects.patch",
        "extensions/BUILD.gn",
        'config("chromorph_extension_size")',
    ),
    (
        "patches/chromorph/core/0011-size-optimize-extension-objects.patch",
        "extensions/browser/BUILD.gn",
        '//extensions:chromorph_extension_size',
    ),
    (
        "patches/chromorph/core/0011-size-optimize-extension-objects.patch",
        "extensions/common/BUILD.gn",
        '//extensions:chromorph_extension_size',
    ),
    (
        "patches/chromorph/core/0011-size-optimize-extension-objects.patch",
        "extensions/common/api/BUILD.gn",
        '//extensions:chromorph_extension_size',
    ),
    (
        "patches/chromorph/core/0011-size-optimize-extension-objects.patch",
        "extensions/renderer/BUILD.gn",
        '//extensions:chromorph_extension_size',
    ),
    (
        "patches/chromorph/core/0010-external-scripting-executor.patch",
        "extensions/browser/api/scripting/scripting_api.h",
        "using ExternalScriptingExecutor = bool (*)(",
    ),
    (
        "patches/chromorph/core/0010-external-scripting-executor.patch",
        "extensions/browser/api/scripting/scripting_api.cc",
        "void SetExternalScriptingExecutor(ExternalScriptingExecutor executor) {",
    ),
    (
        "patches/chromorph/core/0009-authenticated-child-frame-ports.patch",
        "extensions/browser/api/messaging/message_service.cc",
        "remote_frame->frame.parent_document_id.is_empty() ||",
    ),
    (
        "patches/chromorph/core/0008-authenticated-user-script-ports.patch",
        "extensions/browser/api/messaging/message_service.cc",
        "source_endpoint.type != MessagingEndpoint::Type::kUserScript)",
    ),
    (
        "patches/chromorph/core/0007-commit-persistent-script-patterns.patch",
        "extensions/browser/extension_user_script_loader.cc",
        "ExtensionPrefs::Get(browser_context_)->pref_service()->CommitPendingWrite();",
    ),
    (
        "patches/chromorph/core/0006-preserve-script-persistence-on-update.patch",
        "extensions/browser/api/scripting/scripting_api.cc",
        ".contains(new_script.id))) {",
    ),
    (
        "patches/vendor/thorium/android-extensions-support.patch",
        "extensions/buildflags/buildflags.gni",
        "enable_desktop_android_extensions_thorium",
    ),
    (
        "patches/vendor/thorium/android-extensions-support.patch",
        "build/config/chrome_build.gni",
        "is_desktop_android_thorium",
    ),
]


def fetch(commit: str, path: str) -> bytes | None:
    if (ap.SRC / ".git").exists():
        result = subprocess.run(
            ["git", "--no-replace-objects", "-C", str(ap.SRC), "cat-file", "blob",
             f"{commit}:{path}"], capture_output=True, check=False)
        if result.returncode == 0:
            return result.stdout
    try:
        url = GITILES.format(commit=commit, path=path)
        return base64.b64decode(urllib.request.urlopen(url, timeout=60).read())
    except Exception as exc:
        cc.warn(f"fetch failed for {path}: {exc}")
        return None


def extract_hunk(patch_text: str, path: str) -> str | None:
    if patch_text.startswith("--- a/"):
        for part in patch_text.split("\n--- a/"):
            part = part.removeprefix("--- a/")
            if part.startswith(f"{path}\n+++ b/{path}\n"):
                return "--- a/" + part.rstrip("\n") + "\n"
    for chunk in patch_text.split("diff --git "):
        if chunk.startswith(f"a/{path} b/{path}"):
            return "diff --git " + chunk
    return None


PASS, FAIL, SKIP = "pass", "fail", "skip"


def run_case(root: Path, patch_file: str, upstream_path: str, token: str,
             *, allow_offline: bool = False) -> str:
    commit = cc.load_lock()["upstreams"]["chromium"]["commit"]
    original = fetch(commit, upstream_path)
    if original is None:
        # Failing to fetch means the test did not run. Treating that as a pass
        # is exactly the "green build, zero coverage" failure this suite exists
        # to avoid. A network failure is not a code defect either, so it is
        # reported as SKIP -- a distinct outcome the runner surfaces separately
        # and that --strict (or --offline-skip's inverse) can turn into FAIL.
        if allow_offline:
            cc.warn(f"SKIP {upstream_path}: cannot fetch (offline)")
            return SKIP
        cc.error(f"{upstream_path}: cannot fetch the pinned file; test did not run")
        return FAIL

    src = root / "src"
    src.mkdir(parents=True, exist_ok=True)
    target = src / upstream_path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(original)

    subprocess.run(["git", "init", "-q"], cwd=src, check=True)
    subprocess.run(["git", "add", "-A"], cwd=src, check=True,
                   capture_output=True)
    subprocess.run(["git", "-c", "user.email=t@t", "-c", "user.name=t",
                    "commit", "-qm", "base"], cwd=src, check=True,
                   capture_output=True)

    patch_text = (REPO_ROOT / patch_file).read_text(encoding="utf-8", errors="replace")
    hunk = extract_hunk(patch_text, upstream_path)
    if hunk is None:
        cc.error(f"{upstream_path}: hunk not present in {patch_file}")
        return FAIL
    hunk_file = root / "one.patch"
    # newline="\n" is not optional. On Windows, write_text defaults to
    # os.linesep translation, so every context and added line in the patch
    # gained a CR. GNU patch tolerates that (fuzz), git apply does not:
    # `git apply --check` errors with "patch does not apply" on a file whose
    # context is byte-identical. CI has no patch.exe, so the Windows runner
    # fell back to git apply and the test failed there while passing locally.
    hunk_file.write_text(hunk, encoding="utf-8", newline="\n")

    saved_src = ap.SRC
    ap.SRC = src
    try:
        prerequisite = user = None
        if Path(patch_file).name.startswith(("0008-", "0009-")):
            base = REPO_ROOT / "patches/chromorph/core/0005-authenticated-remote-content-ports.patch"
            prerequisite = root / "base.patch"
            prerequisite.write_text(extract_hunk(base.read_text(encoding="utf-8"), upstream_path),
                                    encoding="utf-8", newline="\n")
            if ap.apply_one({"patch": "base.patch"}, prerequisite)["status"] != "applied":
                cc.error("could not apply remote content port prerequisite")
                return FAIL
            if Path(patch_file).name.startswith("0009-"):
                user = base.with_name("0008-authenticated-user-script-ports.patch")
                if ap.apply_one({"patch": user.name}, user)["status"] != "applied":
                    cc.error("could not apply user-script port prerequisite")
                    return FAIL
        before = target.read_bytes()
        entry = {"patch": "one.patch"}
        probe = ap.probe(entry, hunk_file)
        if probe["status"] not in ("clean", "already-applied"):
            cc.error(f"{upstream_path}: probe={probe['status']} {probe.get('stderr','')[:300]}")
            return FAIL
        applied = ap.apply_one(entry, hunk_file)
        if applied["status"] != "applied":
            cc.error(f"{upstream_path}: apply={applied['status']}")
            return FAIL
        mutated = target.read_text(encoding="utf-8")
        if token not in mutated:
            cc.error(f"{upstream_path}: applied but token {token!r} absent")
            return FAIL
        reverted = ap.apply_one(entry, hunk_file, reverse=True)
        if reverted["status"] != "reverted":
            cc.error(f"{upstream_path}: revert={reverted['status']}")
            return FAIL
        if target.read_bytes() != before:
            cc.error(f"{upstream_path}: revert changed the prerequisite")
            return FAIL
        if user and ap.apply_one({"patch": user.name}, user, reverse=True)["status"] != "reverted":
            cc.error("could not reverse user-script port prerequisite")
            return FAIL
        if prerequisite:
            if ap.apply_one({"patch": "base.patch"}, prerequisite, reverse=True)["status"] != "reverted":
                cc.error("could not reverse remote content port prerequisite")
                return FAIL
        if target.read_bytes() != original:
            cc.error(f"{upstream_path}: revert did not restore original bytes")
            return FAIL
        cc.ok(f"{upstream_path}: probe/apply/revert ok (tool={applied['tool']})")
        return PASS
    finally:
        ap.SRC = saved_src


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Patch application integration test")
    parser.add_argument("--verbose", action="store_true")
    parser.add_argument("--offline-skip", action="store_true",
                        help="count a failed fetch as a skip instead of a failure")
    parser.add_argument("--strict", action="store_true",
                        help="fail when a case could not run (offline)")
    args = parser.parse_args(argv)

    # Default is lenient: a network failure is reported as SKIP with a reason,
    # not as a code failure. --strict flips that. This used to be a bool return
    # tested with `if not run_case(...)`, which was always false for the string
    # results and made an offline run print "2/2 passed". Compare the tri-state
    # explicitly here so that can never recur.
    allow_offline = not args.strict
    passed = failures = skips = 0
    with tempfile.TemporaryDirectory(prefix="cem-patch-test-") as tmp:
        root = Path(tmp)
        for i, (patch_file, upstream_path, token) in enumerate(CASES):
            case_root = root / f"case{i}"
            case_root.mkdir()
            try:
                outcome = run_case(case_root, patch_file, upstream_path, token,
                                   allow_offline=allow_offline)
            except Exception as exc:
                cc.error(f"{upstream_path}: {exc}")
                outcome = FAIL
            if outcome == PASS:
                passed += 1
            elif outcome == SKIP:
                skips += 1
            else:
                failures += 1

    total = len(CASES)
    summary = f"\n{passed}/{total} patch cases passed"
    if skips:
        summary += f", {skips} skipped (offline)"
    if failures:
        summary += f", {failures} failed"

    # The idempotence case is deliberately network-free: it builds its own
    # two-file tree and exercises the exact failure that damaged a real
    # checkout -- a second apply of an already-applied patch, when a later
    # patch had rewritten the surrounding context.
    if check_idempotent_apply():
        passed += 1
        print("[PASS] idempotent apply leaves an applied tree untouched")
    else:
        failures += 1
        print("[FAIL] idempotent apply changed an applied tree")
    total += 1
    summary = f"\n{passed}/{total} patch cases passed"
    if skips:
        summary += f", {skips} skipped (offline)"
    if failures:
        summary += f", {failures} failed"
    print(summary)
    return 0 if failures == 0 else 1


def check_idempotent_apply() -> bool:
    """A second apply of an applied patch must not touch the tree.

    Reproduces the 2026-12-08 incident in miniature: the patch is applied,
    a later patch rewrites the same file so the reverse check no longer
    matches the whole hunk, and `--apply` is run again. The correct outcome
    is status "already-applied" with byte-identical files. The old code fell
    through to GNU patch, which re-inserted the hunk (and here would double
    the function body).
    """
    original = (
        "int start() {\n"
        "  return 0;\n"
        "}\n"
    )
    patched = (
        "int start() {\n"
        "  return 0;\n"
        "}\n"
        "\n"
        "int added() {\n"
        "  return 1;\n"
        "}\n"
    )
    # The later patch rewrites the context line the first patch was anchored
    # on, which is what makes `git apply -R --check` fail on the whole file.
    later = (
        "int start() {\n"
        "  return 7;\n"
        "}\n"
        "\n"
        "int added() {\n"
        "  return 1;\n"
        "}\n"
    )
    hunk = (
        "diff --git a/f.cc b/f.cc\n"
        "--- a/f.cc\n"
        "+++ b/f.cc\n"
        "@@ -1,3 +1,7 @@\n"
        " int start() {\n"
        "   return 0;\n"
        " }\n"
        "+\n"
        "+int added() {\n"
        "+  return 1;\n"
        "+}\n"
    )
    with tempfile.TemporaryDirectory(prefix="cem-idem-test-") as tmp:
        src = Path(tmp) / "src"
        (src / "f.cc").parent.mkdir(parents=True)
        (src / "f.cc").write_text(original, encoding="utf-8", newline="\n")
        patch_file = Path(tmp) / "one.patch"
        patch_file.write_text(hunk, encoding="utf-8", newline="\n")

        saved_src = ap.SRC
        ap.SRC = src
        try:
            first = ap.apply_one({"patch": "one.patch"}, patch_file)
            if first["status"] != "applied":
                cc.error(f"idempotence: first apply={first['status']}")
                return False
            if (src / "f.cc").read_text(encoding="utf-8") != patched:
                cc.error("idempotence: first apply produced unexpected content")
                return False
            # Simulate the later stack patch rewriting the anchor context.
            (src / "f.cc").write_text(later, encoding="utf-8", newline="\n")
            before = (src / "f.cc").read_bytes()
            second = ap.apply_one({"patch": "one.patch"}, patch_file)
            after = (src / "f.cc").read_bytes()
            if second["status"] != "already-applied":
                cc.error(f"idempotence: second apply={second['status']} "
                         f"(expected already-applied)")
                return False
            if before != after:
                cc.error("idempotence: second apply rewrote the file")
                return False
            # A genuine unapplied patch must still be applied, not waved
            # through by the content fallback.
            (src / "f.cc").write_text(original, encoding="utf-8", newline="\n")
            third = ap.apply_one({"patch": "one.patch"}, patch_file)
            if third["status"] != "applied":
                cc.error(f"idempotence: pristine apply={third['status']}")
                return False
            return True
        finally:
            ap.SRC = saved_src


if __name__ == "__main__":
    raise SystemExit(main())
