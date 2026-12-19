#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run the Loader's static discovery against signed Chrome APK sets, offline."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tools.build import build_module, jrun, signing
from tools.lib import cem_common as cc


def compile_scan(out):
    root = ROOT / 'loader/lsposed/src/main/java/org/cem/loader'
    sources = [*sorted((root / 'annotations').glob('*.java')),
               *(root / 'host' / f'{name}.java'
                 for name in ('HostDex', 'ElfNotes', 'HostArtifactScan')),
               ROOT / 'tests/HostArtifactScanTest.java']
    subprocess.run([cc.java_tool('javac'), '-encoding', 'UTF-8', '-d', out, *sources],
                   check=True, timeout=120)
    return [cc.java_tool('java'), '-cp', out, 'org.cem.loader.host.HostArtifactScanTest']


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def inspect_set(folder, tc, scan, abi):
    acl = (ROOT / 'engine/chromium/assets/engine-host/acl.properties').read_text()
    pins = dict(line.split('=', 1) for line in acl.splitlines() if line.startswith('allow.1.'))
    files = sorted(folder.glob('*.apk'))
    if not files or files[0].name != 'base.apk':
        raise ValueError('an installed APK set with base.apk is required')
    hashes = {f.name: digest(f) for f in files}
    version = None
    splits = set()
    for apk in files:
        if signing.verify_apk_signature(tc, apk) != pins['allow.1.signer_sha256']:
            raise ValueError('unexpected Chrome signing certificate')
        manifest = subprocess.check_output([tc.aapt2, 'dump', 'badging', apk],
                                           timeout=60).decode('utf8')
        row = manifest.splitlines()[0]
        attrs = dict(re.findall(r"(\w+)='([^']*)'", row))
        if (not row.startswith('package: ') or attrs.get('name') != pins['allow.1.package']
                or 'application-debuggable' in manifest):
            raise ValueError('unexpected host package or debugging configuration')
        code, name, split = int(attrs['versionCode']), attrs.get('versionName'), attrs.get('split')
        if apk.name == 'base.apk':
            if split or not name or code <= 0:
                raise ValueError('invalid base identity')
            version = (code, name)
        elif (not split or split in splits or code != version[0]
              or (name and name != version[1])):
            raise ValueError('mixed versions or duplicate/missing split identity')
        splits.add(split)
    result = json.loads(subprocess.check_output([*scan, '--scan', abi, *files], timeout=180))
    if files != sorted(folder.glob('*.apk')) or hashes != {f.name: digest(f) for f in files}:
        raise ValueError('APK set changed during verification')
    return dict(package=pins['allow.1.package'], signer_sha256=pins['allow.1.signer_sha256'],
                version_code=version[0], version=version[1], apk_sha256=hashes,
                process_abi=abi, discovery=result)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', type=Path)
    parser.add_argument('--abi', default='arm64-v8a')
    parser.add_argument('sets', type=Path, nargs='*')
    args = parser.parse_args()
    if bool(args.sets) != bool(args.out):
        parser.error('supply APK directories with --out or no arguments for unit tests')
    try:
        with tempfile.TemporaryDirectory() as tmp:
            scan = compile_scan(Path(tmp))
            subprocess.run(scan, check=True, timeout=60)
            if args.sets:
                tc = build_module.Toolchain()
                rows = [inspect_set(folder, tc, scan, args.abi) for folder in args.sets]
                args.out.write_text(json.dumps(dict(scope='static discovery only', builds=rows),
                                               indent=2) + '\n', encoding='utf8')
    finally:
        jrun.sweep_orphans(quiet=True)


if __name__ == '__main__':
    main()
