#!/usr/bin/env python3
"""Emit the engine build stamp consumed by the loader's compatibility check.

Called from GN as an action. Writes a JSON file recording exactly what the
engine was built from so the loader can refuse to graft an engine built for a
different host version.
"""

import argparse
import hashlib
import json
import os
import sys


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", required=True)
    parser.add_argument("--target-cpu", required=True)
    parser.add_argument("--chromium-version", required=True)
    parser.add_argument("--chromium-commit", required=True)
    parser.add_argument("--is-official", required=True)
    parser.add_argument("--extensions-core", required=True)
    parser.add_argument("--desktop-android-thorium", required=True)
    args = parser.parse_args()

    identity = "|".join([
        args.target_cpu,
        args.chromium_version,
        args.chromium_commit,
        args.is_official,
        args.extensions_core,
        args.desktop_android_thorium,
    ])
    build_id = hashlib.sha256(identity.encode()).hexdigest()[:16]

    stamp = {
        "build_id": build_id,
        "target_cpu": args.target_cpu,
        "chromium_version": args.chromium_version,
        "chromium_commit": args.chromium_commit,
        "is_official": args.is_official == "true",
        "enable_extensions_core": args.extensions_core == "true",
        "is_desktop_android_thorium": args.desktop_android_thorium == "true",
        "generated_by": "engine/gen_stamp.py",
    }
    # GN actions run in $root_build_dir, and the output directory may not have
    # been created yet ($root_gen_dir/cem is not made automatically). Without
    # this, a clean build fails with FileNotFoundError.
    parent = os.path.dirname(os.path.abspath(args.out))
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(args.out, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(stamp, fh, indent=2)
        fh.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
