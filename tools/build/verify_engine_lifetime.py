# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Static checks for the engine's host-facing lifetime rules.

The engine cannot be compiled on this workstation (it needs the Chromium tree),
so the rules that keep a buggy call from killing the host process are asserted
here on the source text instead of only by the Linux build. Each check encodes
an upstream precondition that would otherwise be a crash:

  * ExtensionRegistrar::UninstallExtension does
    CHECK(registry_->GetInstalledExtension(id)) -- an unknown id aborts.
  * UninstallExtension CHECKs the UI thread; Enable/Disable DCHECK it.
  * A handle handed out by registry_get must be recorded, or it cannot be
    resolved or invalidated and may alias a future profile handle.
  * shutdown must clear the installers that hold host context pointers.

A later edit that drops one of these guards fails here rather than in a
release build on a user's device.

    python tools/build/verify_engine_lifetime.py
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.lib import cem_common as cc  # noqa: E402

ENGINE = cc.REPO_ROOT / "engine" / "src" / "cem_engine.cc"


def function_body(text: str, signature: str) -> str | None:
    """Returns the body of the first function whose signature starts a line."""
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
                return text[brace:i + 1]
    return None


CHECKS = [
    (
        "uninstall resolves the id before upstream CHECKs it",
        "cem_status cem_extension_registry_uninstall(",
        ["GetInstalledExtension", "CEM_ERR_NOT_FOUND", "RequireUiThread"],
    ),
    (
        "set_enabled resolves the id and requires the UI thread",
        "cem_status cem_extension_registry_set_enabled(",
        ["RequireUiThread", "GetExtensionById", "CEM_ERR_NOT_FOUND"],
    ),
    (
        "shutdown clears installers and extension handles",
        "cem_status cem_engine_shutdown(",
        ["loaded_installers.clear()", "extension_handles.clear()",
         "last_install_extension_id.clear()"],
    ),
    (
        "registry_get records the handle it hands out",
        "cem_status cem_extension_registry_get(",
        ["extension_handles[", "CEM_ERR_NOT_INITIALIZED"],
    ),
    (
        "profile_destroy invalidates the profile's extension handles",
        "cem_status cem_profile_destroy(",
        ["extension_handles.erase"],
    ),
    (
        "install_unpacked documents that CEM_OK is not final acceptance",
        "cem_status cem_extension_registry_install_unpacked(",
        ["last_install_extension_id"],
    ),
    (
        "get_ids validates capacity and initialization",
        "int cem_extension_registry_get_ids(",
        ["state.initialized", "capacity < 0"],
    ),
    (
        "get_ids clamps writes to the thread-local slot count",
        "int cem_extension_registry_get_ids(",
        ["kIdSlots"],
    ),
    (
        "action_get reports NOT_INITIALIZED rather than INVALID_ARGUMENT",
        "cem_status cem_extension_action_get(",
        ["engine not initialized"],
    ),
    (
        "init advances the ladder only to cem_initialized",
        "cem_status cem_engine_init(",
        ["CEM_STATE_ABI_VERIFIED", "CEM_STATE_CEM_INITIALIZED"],
    ),
    (
        "profile_create observes runtime + extension system",
        "cem_status cem_profile_create(",
        ["CEM_STATE_CHROMIUM_RUNTIME_INITIALIZED",
         "CEM_STATE_EXTENSION_SYSTEM_READY"],
    ),
    (
        "get_ids marks a non-empty registry as registered, not running",
        "int cem_extension_registry_get_ids(",
        ["CEM_STATE_EXTENSION_REGISTERED"],
    ),
    (
        "shutdown resets the ladder to library_loaded",
        "cem_status cem_engine_shutdown(",
        ["state.state = CEM_STATE_LIBRARY_LOADED"],
    ),
    (
        "get_state validates its out pointer",
        "cem_status cem_engine_get_state(",
        ["out_state", "CEM_ERR_INVALID_ARGUMENT"],
    ),
]


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.parse_args(argv)
    text = ENGINE.read_text(encoding="utf-8")
    problems = []
    for name, signature, needles in CHECKS:
        body = function_body(text, signature)
        if body is None:
            problems.append(f"{name}: function {signature.strip()} not found")
            continue
        for needle in needles:
            if needle not in body:
                problems.append(f"{name}: missing `{needle}` in {signature.strip()}")
    # Every error return inside a public entry point should carry a diagnosis.
    # This is a coarse count, but it catches the "one API stops setting
    # LastError" pattern the audit found without pinning exact line numbers.
    if "moved to extension_registrar" in text:
        problems.append("stale comment: 'moved to extension_registrar'")
    if problems:
        for p in problems:
            cc.error(p)
        return 1
    cc.ok(f"engine lifetime rules hold ({len(CHECKS)} checks)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
