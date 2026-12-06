# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Generate patch stack manifests from the vendored Thorium series.

Two stacks are produced:

  thorium-android-full
      Every entry of Thorium's series, in Thorium's own order, applied directly
      from the upstream/thorium checkout. This reproduces Thorium's reference
      build and is the baseline the minimal stack is derived from.

  cem-minimal-extensions
      Only the patches the CEM engine needs: the build-configuration switch
      that compiles the extension system for phone Android, the phone UI glue,
      and the patches those depend on. Files are applied from patches/vendor so
      every byte is digest-pinned.

Classification is explicit. A patch that touches an extension path must appear
in EXTENSION_CORE, EXTENSION_DEPENDENCIES, or INCIDENTAL (with a reason), or the
check fails. This is what stops the minimal stack from silently drifting when
Thorium adds a new extension patch.

    python tools/sync/gen_stack.py --check
    python tools/sync/gen_stack.py --write
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

SERIES = cc.PATCHES_DIR / "vendor" / "thorium" / "series.txt"
THORIUM_ROOT = cc.UPSTREAM_DIR / "thorium"
OUT_DIR = cc.PATCHES_DIR / "android-extensions"

# ---------------------------------------------------------------------------
# Classification
# ---------------------------------------------------------------------------

# Required to build the extension system into a phone-UI Android browser.
EXTENSION_CORE = {
    # Defines is_desktop_android_thorium and flips enable_extensions_core on
    # for Android. Also carries the phone UI wiring for the extension system.
    "other/android-extensions-support.patch",
    # chrome://extensions opt-in page and its strings.
    "other/android-extensions-opt-in-ui.patch",
    # Extensions menu: quick toggles and scrollbar behaviour on phone.
    "other/add-quick-extension-toggle-menu.patch",
    "other/fix-extensions-menu-scrollbar.patch",
    # Hosted apps visibility in the manager.
    "other/show-hosted-apps-in-extensions.patch",
    # Flag to hide the extensions menu button.
    "other/add-flag-to-hide-extensions-menu.patch",
    # Manifest V2 policy surface.
    "other/allow_manifest_v2_extensions.patch",
    # Incognito support; edits the C++ added by android-extensions-support.
    "other/enable-extension-in-incognito.patch",
}

# Needed so the core patches apply and compile cleanly.
EXTENSION_DEPENDENCIES = {
    # The support patch edits branded resource strings declared by this patch.
    "other/android-thorium-branding.patch",
    # Extension UI embeds the devtools frontend on Android.
    "other/enable-android-devtools-frontend.patch",
}

# Patches that touch an extension path incidentally. They are NOT part of the
# engine: excluding them changes product behaviour (branding, downloads, icons)
# but not whether the extension system exists. Each needs a reason.
INCIDENTAL = {
    "other/restore_download_shelf.patch":
        "restores the downloads shelf UI; touches downloads_api.cc for display only",
    "other/GPC.patch":
        "Global Privacy Control pref; touches settings_private/prefs_util.cc only",
    "other/disable-thorium-icons.patch":
        "icon theming; touches desktop toolbar views and extension_icon_manager.cc",
    "other/thorium-2024-ui-core.patch":
        "desktop views UI; its extension files are all chrome/browser/ui/views/*",
    "other/preinstall-ublock-origin.patch":
        "preinstalls uBlock Origin; depends on a working engine but is not required by it",
    "other/increase-dnr-limits.patch":
        "raises DNR rule limits; a policy tweak on top of the engine",
    "other/developer-crx-installation.patch":
        "developer-mode CRX drag-and-drop in chrome://extensions",
    "other/thorium-internal-url-scheme-alias.patch":
        "URL scheme aliasing; touches extension_tab_util.cc for URL handling",
    "other/thorium-common-branding-paths.patch":
        "branding paths; touches a Windows-only messaging file",
}

# Paths that indicate the Chromium extension system itself. Matched against the
# patch-relative path (root prefix already applied).
EXTENSION_PATH_MARKERS = (
    "extensions/browser/",
    "extensions/common/",
    "extensions/renderer/",
    "chrome/browser/extensions/",
    "chrome/browser/ui/android/extensions/",
    "chrome/browser/ui/android/toolbar/java/src/org/chromium/chrome/browser/toolbar/extensions/",
    "chrome/common/extensions/",
    "chrome/browser/resources/extensions/",
    "chrome/app/extensions_strings.grdp",
)

# Directories under a patch root that must never count as extension-system
# paths. ANGLE and other third_party projects have an `extensions/` directory
# of their own.
IGNORED_ROOTS = ("third_party/", "v8/", "tools/", "infra/")


def _classify(patch_path: str) -> str:
    if patch_path in EXTENSION_CORE:
        return "core"
    if patch_path in EXTENSION_DEPENDENCIES:
        return "dependency"
    if patch_path in INCIDENTAL:
        return "incidental"
    return "other"


def _effective_path(entry: dict, file_path: str) -> str:
    """Prefix a patch-relative file path with the entry's apply root."""
    root = entry.get("root") or ""
    if root:
        return f"{root.rstrip('/')}/{file_path}"
    return file_path


def _touches_extension_system(entry: dict, file_paths: list[str]) -> list[str]:
    hits = []
    for file_path in file_paths:
        effective = _effective_path(entry, file_path)
        if effective.startswith(IGNORED_ROOTS):
            continue
        if any(marker in effective for marker in EXTENSION_PATH_MARKERS):
            hits.append(effective)
    return hits


def _patch_files(path: Path) -> list[str]:
    if not path.exists():
        return []
    files = []
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        if line.startswith("diff --git "):
            files.append(line.split(" b/", 1)[-1])
    return files


# ---------------------------------------------------------------------------
# Stack construction
# ---------------------------------------------------------------------------


def _lock() -> dict:
    return cc.load_lock()


def build_full_stack() -> dict:
    lock = _lock()
    entries = cc.parse_series(SERIES)
    patches = []
    for e in entries:
        item = {"patch": e["patch"]}
        if e["root"]:
            item["root"] = e["root"]
        if e["condition"]:
            item["condition"] = e["condition"]
        patches.append(item)
    return {
        "name": "thorium-android-full",
        "description": (
            "Complete Thorium M159 patch series applied to Chromium 159.0.8154.58. "
            "Reproduces Thorium's reference build: phone UI plus the native extension system."
        ),
        "base_dir": "upstream/thorium",
        "chromium_tag": lock["host_target"]["chromium_tag"],
        "chromium_commit": lock["host_target"]["chromium_commit"],
        "thorium_commit": lock["upstreams"]["thorium"]["commit"],
        "conditions": {"sse2": False},
        "patches": patches,
        "note": "Generated by tools/sync/gen_stack.py; do not hand-edit.",
    }


def build_minimal_stack() -> dict:
    lock = _lock()
    entries = cc.parse_series(SERIES)
    patches = []
    for e in entries:
        if _classify(e["patch"]) in ("core", "dependency"):
            item = {"patch": f"vendor/thorium/{Path(e['patch']).name}"}
            if e["root"]:
                item["root"] = e["root"]
            patches.append(item)
    return {
        "name": "cem-minimal-extensions",
        "description": (
            "Minimal patch set that compiles the native extension system into a "
            "phone-form-factor Android build. This is the CEM engine base."
        ),
        "base_dir": "patches",
        "chromium_tag": lock["host_target"]["chromium_tag"],
        "chromium_commit": lock["host_target"]["chromium_commit"],
        "thorium_commit": lock["upstreams"]["thorium"]["commit"],
        "conditions": {},
        "patches": patches,
        "note": "Generated by tools/sync/gen_stack.py; do not hand-edit.",
    }


# ---------------------------------------------------------------------------
# Checks
# ---------------------------------------------------------------------------


def check() -> int:
    entries = cc.parse_series(SERIES)
    unclassified = []
    for e in entries:
        if _classify(e["patch"]) != "other":
            continue
        hits = _touches_extension_system(e, _patch_files(THORIUM_ROOT / e["patch"]))
        if hits:
            unclassified.append((e["patch"], hits[:3]))
    if unclassified:
        cc.error("patches touch extension paths but are not classified:")
        for patch, hits in unclassified:
            cc.error(f"  {patch}")
            for h in hits:
                cc.error(f"      {h}")
        cc.error("add each to EXTENSION_CORE, EXTENSION_DEPENDENCIES or INCIDENTAL")
        return 1

    counts = {"core": 0, "dependency": 0, "incidental": 0, "other": 0}
    for e in entries:
        counts[_classify(e["patch"])] += 1
    cc.ok(
        f"classification complete: {len(entries)} series entries "
        f"({counts['core']} core, {counts['dependency']} dependencies, "
        f"{counts['incidental']} incidental)")

    # The minimal stack must actually reference the enablement switch.
    minimal = build_minimal_stack()
    names = {Path(p["patch"]).name for p in minimal["patches"]}
    if "android-extensions-support.patch" not in names:
        cc.error("minimal stack lacks android-extensions-support.patch")
        return 1
    cc.ok(f"minimal stack: {len(minimal['patches'])} patches")
    return 0


def write() -> int:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    full = build_full_stack()
    minimal = build_minimal_stack()
    cc.save_json(OUT_DIR / "thorium-android-full.stack.json", full)
    cc.save_json(OUT_DIR / "cem-minimal-extensions.stack.json", minimal)
    cc.ok(f"wrote {len(full['patches'])} entries to thorium-android-full.stack.json")
    cc.ok(f"wrote {len(minimal['patches'])} entries to cem-minimal-extensions.stack.json")
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Generate CEM patch stacks")
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--check", action="store_true")
    group.add_argument("--write", action="store_true")
    args = parser.parse_args(argv)
    return check() if args.check else write()


if __name__ == "__main__":
    raise SystemExit(main())
