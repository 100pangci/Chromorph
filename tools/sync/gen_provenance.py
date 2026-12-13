#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Generate the machine-readable provenance manifest.

Every upstream-derived component is listed with:

  * the upstream repository, pinned commit and original path;
  * the git blob id and SHA-256 of the pristine pinned file, read from the
    upstream checkout's object database (never the patched working tree);
  * the checkout-local adaptation (a patch entry of a declared stack, or a
    local file that ports the upstream semantics);
  * a derivation rule that states how the runtime obtains the code.

The manifest is deterministic. ``--check`` regenerates it in memory and fails
if the committed file no longer matches, so CI catches hand edits.

    python tools/sync/gen_provenance.py
    python tools/sync/gen_provenance.py --check
"""

from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402
from tools.sync import apply_patches as ap  # noqa: E402

OUTPUT = cc.REPO_ROOT / "provenance" / "upstream-provenance.json"
SRC = cc.UPSTREAM_DIR / "chromium" / "src"
PRODUCTION_STACK = "chromorph-production"

# Derivations:
#   linked-upstream       the production GN closure compiles the upstream file
#   adapted-copy          a local file ports the upstream file, keeping upstream
#                         semantics and replacing only host seams
#   host-adapter          host-side implementation of a surface the official
#                         Chrome APK cannot be modified to provide; upstream
#                         files are the behavioural reference, not linked
#   vendored-build-output a build product captured from the pinned reference
#                         build, served verbatim by the runtime
COMPONENTS = [
    {
        "id": "extension_action_api",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/extensions/api/extension_action/extension_action_api.cc",
            "chrome/browser/extensions/api/extension_action/extension_action_api.h",
            "extensions/browser/extension_action.cc",
            "extensions/browser/extension_action.h",
            "extensions/browser/extension_action_manager.cc",
            "extensions/browser/extension_action_manager.h",
        ],
        "local": [
            "engine/extension_apk/extension_action_api.cc",
            "engine/extension_apk/extension_action_api.h",
        ],
        "notes": [
            "API semantics (argument validation, badge size, colour parsing, "
            "tab-specific state) are the upstream implementations.",
            "Host seams replaced: browser-tab resolution, in-process UI "
            "notification, and openPopup/getUserSettings registration.",
        ],
    },
    {
        "id": "developer_private",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/extensions/api/developer_private/developer_private_api.cc",
            "chrome/browser/extensions/api/developer_private/developer_private_api.h",
            "chrome/browser/extensions/api/developer_private/developer_private_functions.cc",
            "chrome/browser/extensions/api/developer_private/developer_private_functions.h",
            "chrome/browser/extensions/api/developer_private/profile_info_generator.cc",
            "chrome/browser/extensions/api/developer_private/profile_info_generator.h",
        ],
        "local": [
            "engine/extension_apk/chromorph_developer_private.cc",
            "engine/extension_apk/chromorph_developer_private.h",
            "engine/extension_apk/chromorph_developer_prefs.h",
            "engine/extension_apk/chromorph_profile_info.cc",
            "engine/extension_apk/chromorph_profile_info.h",
        ],
        "notes": [
            "Functions used by the upstream chrome://extensions page are "
            "registered against the runtime's real ExtensionRegistry, "
            "ExtensionPrefs and ExtensionRegistrar.",
            "Browser-window, dialog and Profile-bound seams fail closed or are "
            "provided by the host.",
        ],
    },
    {
        "id": "extension_info_generator",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/extensions/api/developer_private/extension_info_generator.cc",
            "chrome/browser/extensions/api/developer_private/extension_info_generator.h",
        ],
        "local": [
            "engine/extension_apk/chromorph_extension_info_generator.cc",
            "engine/extension_apk/chromorph_extension_info_generator.h",
        ],
        "notes": [
            "Generates developer_private::ExtensionInfo from the real "
            "Extension, PermissionSet, ImageLoader and ManagementPolicy.",
            "Views, commands and safety-check state have no browser UI in this "
            "process and are returned as the upstream empty values.",
        ],
    },
    {
        "id": "extensions_ui",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/ui/webui/extensions/extensions_ui.cc",
            "chrome/browser/ui/webui/extensions/extensions_ui.h",
            "chrome/browser/ui/webui/extensions/extensions_ui_prefs.cc",
            "chrome/browser/ui/webui/extensions/extensions_ui_prefs.h",
            "chrome/browser/ui/webui/theme_source.cc",
            "chrome/browser/ui/webui/theme_source.h",
            "chrome/browser/ui/webui/current_channel_logo.cc",
            "chrome/browser/ui/webui/current_channel_logo.h",
        ],
        "local": [
            "engine/extension_apk/chromorph_extensions_ui.cc",
            "engine/extension_apk/chromorph_extensions_ui.h",
            "engine/extension_apk/chromorph_theme_source.cc",
            "engine/extension_apk/chromorph_theme_source.h",
        ],
        "notes": [
            "Registers a real WebUIConfig for chrome://extensions and recreates "
            "the upstream data source. The page itself is the vendored upstream "
            "build product (see extensions_webui_resources).",
            "chrome://theme/colors.css and the channel logo are served from "
            "captured reference responses instead of linking browser products.",
        ],
    },
    {
        "id": "developer_private_event_router",
        "derivation": "adapted-copy",
        "upstream": [
            "chrome/browser/extensions/api/developer_private/developer_private_event_router.cc",
            "chrome/browser/extensions/api/developer_private/developer_private_event_router.h",
        ],
        "local": [
            "engine/extension_apk/chromorph_developer_private_event_router.cc",
            "engine/extension_apk/chromorph_developer_private_event_router.h",
        ],
        "notes": [
            "Observes the runtime's ExtensionRegistry, ExtensionPrefs, "
            "PermissionsManager and WarningService and emits upstream "
            "onItemStateChanged / onProfileStateChanged events.",
        ],
    },
    {
        "id": "extension_action_popup",
        "derivation": "adapted-port",
        "upstream": [
            "chrome/browser/ui/android/extensions/extension_action_popup_contents.cc",
            "chrome/browser/ui/android/extensions/extension_action_popup_contents.h",
            "chrome/browser/ui/android/extensions/java/src/org/chromium/chrome/browser/ui/extensions/ExtensionActionPopupContents.java",
            "chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/ExtensionActionPopup.java",
            "chrome/browser/ui/views/extensions/extension_popup.cc",
            "chrome/browser/ui/views/extensions/extension_popup.h",
        ],
        "local": [
            "engine/extension_apk/chromorph_popup.cc",
            "engine/extension_apk/chromorph_popup.h",
            "engine/extension_apk/java/src/org/chromorph/extension_runtime/ExtensionPopupController.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionPopupWindow.java",
        ],
        "notes": [
            "The runtime hosts a real WebContents for the action popup and "
            "composites its cc::slim tree into a Surface passed to the host; "
            "the upstream popup contents/controller are the working reference.",
        ],
    },
    {
        "id": "extensions_menu_toolbar",
        "derivation": "host-adapter",
        "upstream": [
            "chrome/browser/ui/android/extensions/java/src/org/chromium/chrome/browser/ui/extensions/ExtensionsToolbarBridge.java",
            "chrome/browser/ui/android/extensions/java/src/org/chromium/chrome/browser/ui/extensions/ExtensionsMenuBridge.java",
            "chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/ExtensionsMenuCoordinator.java",
            "chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/ExtensionActionListMediator.java",
            "chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/ExtensionActionListCoordinator.java",
            "chrome/browser/ui/views/extensions/extensions_menu_coordinator.cc",
            "chrome/browser/ui/views/extensions/extensions_menu_main_page_view.cc",
            "chrome/browser/ui/views/extensions/extensions_menu_view.cc",
            "chrome/browser/ui/views/extensions/extensions_toolbar_coordinator.cc",
            "chrome/browser/ui/views/extensions/extensions_toolbar_desktop.cc",
        ],
        "local": [
            "loader/lsposed/src/main/java/org/cem/loader/ui/Callback.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ChromeExtensionsEntry.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionActionButtons.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionToolbarInjector.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuBridge.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuContextMenu.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuCoordinator.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuItemProperties.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuItemViewBinder.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuListAdapter.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuMediator.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuProperties.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuTypes.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/ExtensionsMenuViewBinder.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/HostToolbarAnchor.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/MaterialSwitch.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/RadioButtonWithDescription.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/RadioButtonWithDescriptionLayout.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/SitePermissionsPageProperties.java",
            "loader/lsposed/src/main/java/org/cem/loader/ui/SitePermissionsPageViewBinder.java",
        ],
        "notes": [
            "The official Chrome APK is the only full browser and is never "
            "rebuilt, so the host injects the action buttons and menu into "
            "Chrome's live view tree. Upstream Android extension UI is the "
            "behavioural reference; no upstream file is linked.",
        ],
    },
    {
        "id": "extensions_webui_resources",
        "derivation": "vendored-build-output",
        "upstream": [
            "chrome/browser/resources/extensions/BUILD.gn",
            "chrome/browser/resources/extensions/extensions.html",
            "chrome/browser/resources/extensions/extensions.ts",
            "chrome/browser/resources/extensions/app.html.ts",
            "chrome/browser/resources/extensions/app.ts",
            "chrome/browser/resources/extensions/app.css",
            "chrome/browser/ui/webui/extensions/extensions_ui.cc",
            "chrome/browser/ui/webui/theme_source.cc",
            "chrome/browser/ui/webui/current_channel_logo.cc",
        ],
        "local": [
            "engine/extension_apk/resources/extensions_ui/extensions.html",
            "engine/extension_apk/resources/extensions_ui/extensions.js",
            "engine/extension_apk/resources/extensions_ui/colors_light.css",
            "engine/extension_apk/resources/extensions_ui/colors_dark.css",
            "engine/extension_apk/resources/extensions_ui/current_channel_logo.png",
            "engine/extension_apk/resources/extensions_ui/extensions_ui_resources.grd",
            "engine/extension_apk/resources/extensions_ui/resource_ids.spec",
            "engine/extension_apk/resources/extensions_ui/PROVENANCE.md",
        ],
        "notes": [
            "extensions.html/js are the real rollup build products extracted "
            "from the pinned Thorium M159 extensions_resources pak.",
            "colors_*.css and current_channel_logo.png are the reference "
            "build's chrome://theme responses; Chromium is not modified.",
            "extensions_ui_resources.grd and resource_ids.spec are the "
            "Chromorph middle-layer packaging, not upstream copies.",
        ],
    },
]

# Patches that add files which do not exist at the pinned upstream commit.
ADDED_BY_PATCH = {
    "chrome/browser/resources/extensions/app.css",
    "chrome/browser/resources/extensions/app.html.ts",
    "chrome/browser/resources/extensions/app.ts",
}


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def git_bytes(args: list[str], cwd: Path) -> bytes:
    proc = subprocess.run(["git", *args], cwd=cwd, capture_output=True,
                          check=False)
    if proc.returncode != 0:
        raise cc.CemError(proc.stderr.decode("utf-8", "replace")[-2000:])
    return proc.stdout


def upstream_blob(commit: str, path: str) -> dict:
    """Return the pinned blob id and content hash, or a patch-added marker."""
    resolved = subprocess.run(
        ["git", "rev-parse", "--verify", "--quiet", f"{commit}:{path}"],
        cwd=SRC, capture_output=True, text=True, check=False)
    if resolved.returncode != 0:
        if path in ADDED_BY_PATCH:
            return {
                "path": path,
                "origin": "added-by-patch",
                "blob": None,
                "sha256": None,
            }
        raise cc.CemError(f"pinned upstream has no file: {path}")
    blob = resolved.stdout.strip()
    data = git_bytes(["cat-file", "blob", blob], SRC)
    return {
        "path": path,
        "origin": "upstream",
        "blob": blob,
        "sha256": sha256_bytes(data),
        "bytes": len(data),
    }


def stack_patch_files() -> dict[str, list[dict]]:
    """Map each patched upstream path to the production-stack patch entries."""
    stack = ap.load_stack(PRODUCTION_STACK)
    mapping: dict[str, list[dict]] = {}
    for entry in stack["patches"]:
        patch_path = Path(entry["patch"])
        if not patch_path.is_absolute():
            patch_path = Path(entry.get("_base", cc.REPO_ROOT)) / patch_path
        text = patch_path.read_text(encoding="utf-8", errors="replace")
        record = {
            "patch": cc.rel(patch_path),
            "sha256": cc.sha256_file(patch_path),
        }
        for line in text.splitlines():
            if not line.startswith("diff --git "):
                continue
            fields = line.split()
            if len(fields) < 4 or not fields[3].startswith("b/"):
                continue
            path = fields[3][2:]
            mapping.setdefault(path, []).append(record)
    return mapping


def local_file(path: str) -> dict:
    target = cc.REPO_ROOT / path
    if not target.is_file():
        raise cc.CemError(f"missing local provenance file: {path}")
    return {
        "path": path,
        "sha256": cc.sha256_file(target),
        "bytes": target.stat().st_size,
    }


def build_manifest() -> dict:
    lock = cc.load_lock()
    chromium = lock["upstreams"]["chromium"]
    thorium = lock["upstreams"]["thorium"]
    commit = chromium["commit"]
    head = cc.git_head(SRC)
    if head != commit:
        raise cc.CemError(
            f"upstream checkout at {head} does not match the lock commit {commit}")
    patch_files = stack_patch_files()

    components = []
    for spec in COMPONENTS:
        upstream = []
        for path in spec["upstream"]:
            entry = upstream_blob(commit, path)
            entry["patches"] = patch_files.get(path, [])
            upstream.append(entry)
        local = [local_file(path) for path in spec["local"]]
        components.append({
            "id": spec["id"],
            "derivation": spec["derivation"],
            "upstream": upstream,
            "local": local,
            "notes": spec["notes"],
        })

    stack = ap.load_stack(PRODUCTION_STACK)
    stack_entries = []
    for entry in stack["patches"]:
        patch_path = Path(entry["patch"])
        if not patch_path.is_absolute():
            patch_path = Path(entry.get("_base", cc.REPO_ROOT)) / patch_path
        stack_entries.append({
            "patch": cc.rel(patch_path),
            "sha256": cc.sha256_file(patch_path),
            "required_for": entry.get("required_for", "production"),
        })

    return {
        "schema_version": 1,
        "generated_by": "tools/sync/gen_provenance.py",
        "policy": {
            "production_stack": PRODUCTION_STACK,
            "forbidden": [
                "hand-copied upstream source without a provenance entry",
                "a build script editing a tracked upstream file",
                "a browser product target in the production GN closure",
            ],
        },
        "pinned": {
            "chromium": {
                "repo": chromium["url"],
                "tag": chromium.get("tag"),
                "commit": commit,
            },
            "thorium": {
                "repo": thorium["url"],
                "commit": thorium["commit"],
                "role": thorium.get("role"),
            },
        },
        "production_stack": stack_entries,
        "components": components,
    }


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true",
                        help="fail if the committed manifest is stale")
    parser.add_argument("--output", type=Path, default=OUTPUT)
    args = parser.parse_args(argv)

    manifest = build_manifest()
    text = json.dumps(manifest, indent=2, sort_keys=True) + "\n"
    if args.check:
        if not args.output.is_file():
            cc.error(f"missing {cc.rel(args.output)}; run gen_provenance.py")
            return 1
        current = args.output.read_text(encoding="utf-8")
        if current != text:
            cc.error(f"{cc.rel(args.output)} is stale; run gen_provenance.py")
            return 1
        cc.ok(f"{cc.rel(args.output)} matches the pinned upstream")
        return 0

    args.output.parent.mkdir(parents=True, exist_ok=True)
    cc.write_text(args.output, text)
    files = sum(len(c["upstream"]) for c in manifest["components"])
    cc.ok(f"wrote {cc.rel(args.output)} ({files} upstream files, "
          f"{len(manifest['components'])} components)")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except cc.CemError as exc:
        cc.error(str(exc))
        raise SystemExit(1)
