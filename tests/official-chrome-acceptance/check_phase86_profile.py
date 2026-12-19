#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Compare the retained Phase 8.6 profile before or after an in-place update.

Reads the runtime's Preferences through authorized ADB root access. Never
installs anything or writes profile data. Locks the device on exit. Verify
registry, editor and page behavior separately on the running pair.
"""
import argparse
import hashlib
import json
import subprocess
import time

import cem_device as cd


BASELINE = cd.REPO_ROOT / "artifacts/official-chrome-phase86-upgrade-baseline.json"


def digest(value):
    raw = json.dumps(value, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def compare(profile, baseline):
    expected = baseline["extensions"]
    if baseline["schema"] != "chromorph.official-chrome.phase86.upgrade-baseline/1" or not expected:
        raise ValueError("invalid baseline")
    ids = [row["id"] for row in expected.values()]
    if len(set(ids)) != len(ids) or sorted(baseline["pin_order"]) != sorted(expected):
        raise ValueError("invalid baseline identities")

    extensions = profile["extensions"]
    settings = extensions.get("settings", {})
    checks = {
        "registered_ids": set(settings) == set(ids),
        "pin_order": extensions.get("pinned_extensions") == [
            expected[name]["id"] for name in baseline["pin_order"]
        ],
    }
    for name, reference in expected.items():
        row = settings.get(reference["id"], {})
        checks[f"{name} version"] = row.get("manifest", {}).get("version") == reference["version"]
        checks[f"{name} no disable reasons"] = row.get("disable_reasons") == []
        for field in ("active_permissions", "granted_permissions"):
            checks[f"{name} {field}"] = (
                field in row and digest(row[field]) == reference["permissions_sha256"][field]
            )
    return checks


def check_device(serial, baseline):
    try:
        if cd.adb(serial, ["shell", "am", "get-current-user"]).stdout.strip() != "0":
            raise cd.ProbeError("not the profile owner")
        raw = cd.read_remote_text(serial, cd.ENGINE_PROFILE + "/Preferences")
        if not raw:
            raise cd.ProbeError("Preferences unavailable")
        return compare(json.loads(raw), baseline)
    finally:
        cd.sleep_screen(serial)
        for _ in range(12):
            policy = cd.adb(serial, ["shell", "dumpsys", "window", "policy"]).stdout
            if "showing=true" in policy and "inputRestricted=true" in policy:
                break
            time.sleep(0.5)
        else:
            raise cd.ProbeError("lock not confirmed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    args = parser.parse_args()
    try:
        baseline = json.loads(BASELINE.read_text(encoding="utf-8"))
        checks = check_device(cd.device_serial(args.serial), baseline)
    except (cd.ProbeError, OSError, subprocess.SubprocessError, ValueError, KeyError,
            TypeError, AttributeError):
        # ADB exceptions can contain serials, command lines or private output.
        print("Profile check incomplete. Check ADB, owner profile, root access, "
              "baseline and screen lock.")
        return 2
    for label, passed in checks.items():
        print("[MATCH]" if passed else "[DIFF]", label)
    print("Preferences only. Check both extension actions and the IANA sample in Chrome.")
    return 0 if all(checks.values()) else 1


if __name__ == "__main__":
    raise SystemExit(main())
