#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Check signed Chrome sets and optionally correlate real reconnect observations.

Two matching device observations compare builds. They cannot by themselves
prove that an in-place update preserved a profile or that native timing works.
"""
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


def match_live(rows, report):
    """Bind one completed --reconnect measurement to the exact signed files."""
    if report.get('schema') != 'chromorph.start-order/1' or report.get('ok') is not True:
        raise ValueError('expected a completed start-order observation')
    host = report['observed_host']
    matches = [row for row in rows if (
        row['package'] == 'com.android.chrome'
        and row['version'] == report['chrome']
        and row['version_code'] == host['version_code']
        and row['signer_sha256'] == host['signer_sha256']
        and row['process_abi'] == report['abi'] == host['process_abi']
        and row['apk_sha256'] == report['chrome_apks']
        and row['discovery']['native_build_id'] == host['native_build_id'])]
    if len(matches) != 1 or not host['native_build_id']:
        raise ValueError('missing or ambiguous exact signed Chrome match')
    row = matches[0]
    scan = row['discovery']
    if (scan['unique_pointer_accessor'] is not True or any(
            scan[name] != 'UNIQUE' for name in ('webcontents.isIncognito', 'webcontents.isDestroyed'))):
        raise ValueError('offline ABI discovery did not confirm the live probes')
    # A pinned name is preferred, but R8-renamed releases can be resolved from
    # a unique frame-return shape paired with the reverse global-ID lookup.
    # HostFrameQuery validates that pair again on live objects, so a static
    # shape alone never authorizes a candidate.
    named_frame_methods = (
        scan['both_named_main_frame_getters'] is True
        and scan['named_global_frame_id_getter'] is True)
    # A static shape pair is not enough for a complete device observation.
    # Future acceptance reports may opt into the fallback only after the
    # running host returned a unique main frame and a matching reverse-ID
    # lookup.  Older reports contain no such proof and stay on the named path.
    generic_frame_methods = (
        scan.get('generic_frame_lookup_supported') is True
        and report.get('frame_lookup_mode') == 'shape-paired-and-runtime-verified')
    if (not named_frame_methods and not generic_frame_methods) or \
            scan['rfh_execute_string_callback'] != 1:
        raise ValueError('missing uniquely verified frame methods for the measured document path')
    cycles = report.get('cycles', [report['recovery']])
    if not cycles or cycles[-1] != report['recovery']:
        raise ValueError('missing or inconsistent last recovery')
    for observed in (report, *cycles):
        for probe in ('webcontents.is_incognito', 'webcontents.is_destroyed',
                      'host.browser_process', 'engine.health'):
            if observed['probes'].get(probe) != 'AVAILABLE':
                raise ValueError('missing live probe: ' + probe)
    for recovery in cycles:
        document = recovery['document']
        if (not all(recovery.get(k) is True for k in ('same_host_process', 'new_runtime_process',
                    'new_session', 'same_host_artifacts', 'preserved_loader'))
                or not all(document.get(k) is True for k in ('new_document', 'old_document_rejected',
                                                             'main_unprivileged', 'isolated'))
                or document.get('leaked') is not False
                or document['port_round_trips'] != {'toTab': 2, 'toWorker': 2}):
            raise ValueError('incomplete rebind or stale-document proof')
    for key, length in (('source_revision', 40), ('loader_sha256', 64), ('runtime_sha256', 64)):
        if not re.fullmatch('[0-9a-f]{%d}' % length, report[key]):
            raise ValueError('missing source or installed artifact identity')
    return row


def compare_live(rows, reports):
    if len(reports) not in (1, 2):
        raise ValueError('expected one reconnect report or an ordered pair')
    matches = [match_live(rows, report) for report in reports]
    if len(matches) == 2:
        before, after = matches
        if (before['version_code'] >= after['version_code']
                or before['apk_sha256']['base.apk'] == after['apk_sha256']['base.apk']
                or before['signer_sha256'] != after['signer_sha256']
                or any(reports[0][k] != reports[1][k] for k in (
                    'abi', 'loader_sha256', 'runtime_sha256'))):
            raise ValueError('expected a newer signed host on the same Loader and Runtime')
    return [dict(version_code=row['version_code'], source_revision=r['source_revision'],
                 loader_sha256=r['loader_sha256'], runtime_sha256=r['runtime_sha256'],
                 native_build_id=row['discovery']['native_build_id'])
            for row, r in zip(matches, reports)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', type=Path)
    parser.add_argument('--abi', default='arm64-v8a')
    parser.add_argument('--live', type=Path, action='append', default=[],
                        help='run_start_order.py --reconnect JSON, optionally twice in upgrade order')
    parser.add_argument('sets', type=Path, nargs='*')
    args = parser.parse_args()
    if (bool(args.sets) != bool(args.out) or len(args.live) > 2 or
            (args.live and not args.sets)):
        parser.error('supply APK directories with --out or no arguments for unit tests')
    try:
        with tempfile.TemporaryDirectory() as tmp:
            scan = compile_scan(Path(tmp))
            subprocess.run(scan, check=True, timeout=60)
            if args.sets:
                tc = build_module.Toolchain()
                rows = [inspect_set(folder, tc, scan, args.abi) for folder in args.sets]
                result = dict(scope='static discovery of supplied files only', builds=rows)
                if args.live:
                    reports = [json.loads(path.read_text(encoding='utf8')) for path in args.live]
                    result['matched_reconnect_reports'] = compare_live(rows, reports)
                args.out.write_text(json.dumps(result, indent=2) + '\n', encoding='utf8')
    finally:
        jrun.sweep_orphans(quiet=True)


if __name__ == '__main__':
    main()
