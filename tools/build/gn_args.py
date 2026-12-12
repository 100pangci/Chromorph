# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""GN args rendering shared by every Chromium build entry.

Kept in its own module so the archived engine-host entry and the production
extension-runtime entries render args identically. Rendering is pure: it only
writes the build directory's args.gn and never touches the upstream tree.
"""

from __future__ import annotations

from pathlib import Path

from tools.lib import cem_common as cc

ARGS_TEMPLATE = cc.REPO_ROOT / "engine" / "configs" / "cem_engine.args.gn"


def write_args(out_dir: Path, *, abi: str, debug: bool,
               template: Path | None = None,
               extra_args: list[str] | None = None) -> Path:
    text = (template or ARGS_TEMPLATE).read_text(encoding="utf-8")
    # target_cpu follows --abi. is_debug follows --debug. is_official_build is
    # NOT forced: a template that says `is_official_build = false` must keep
    # it. Forcing it from --debug silently rewrote the reference-APK template
    # to official=true, and `debuggable_apks = enable_wrap_sh &&
    # !is_official_build` then evaluated false -- the APK lost
    # android:debuggable and the non-root run-as acceptance route could not
    # work. A template that omits is_official_build still gets the
    # engine-build default (official in release).
    overrides = [
        f'target_cpu = "{abi}"',
        f'v8_target_cpu = "{abi}"',
        f"is_debug = {'true' if debug else 'false'}",
    ]
    template_sets_official = any(
        ln.strip().split("=", 1)[0].strip() == "is_official_build"
        for ln in text.splitlines()
        if ln.strip() and not ln.strip().startswith("#"))
    if not template_sets_official:
        overrides.append(f"is_official_build = {'false' if debug else 'true'}")
    # Strip comments, then apply overrides on top of the template's values.
    # GN rejects a duplicated assignment in args.gn, and the template itself
    # lists dcheck_always_on twice, so the last definition of each key wins.
    values: dict[str, str] = {}
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        key = stripped.split("=", 1)[0].strip()
        values[key] = stripped
    for override in overrides:
        key = override.split("=", 1)[0].strip()
        values[key] = override
    for extra in extra_args or []:
        stripped = extra.strip()
        if not stripped or stripped.startswith("#"):
            continue
        key = stripped.split("=", 1)[0].strip()
        values[key] = stripped
    lines = list(values.values())
    out_dir.mkdir(parents=True, exist_ok=True)
    args_file = out_dir / "args.gn"
    args_file.write_text("\n".join(lines) + "\n", encoding="utf-8")
    cc.ok(f"wrote {cc.rel(args_file)}")
    return args_file
