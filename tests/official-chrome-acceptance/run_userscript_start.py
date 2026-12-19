#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Measure the original script manager's document-start on an unheld response.

Save phase9-start.user.js in the original editor on a disposable profile.
The observer never installs scripts, pauses the parser or grants permissions.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path
import secrets
import time

import cem_device as cd
import run_userscript_gm as gm
from run_script_phases import identity
from secure_document import Target

PAGE = b"""<!doctype html><script>
  const first = performance.now();
  const record = document.documentElement.dataset;
  record.first = String(first);
  record.saw = String(record.vmRuns === '1');
  addEventListener('DOMContentLoaded', () => record.dom = String(performance.now()));
  addEventListener('load', () => record.load = String(performance.now()));
</script><title>Parser order</title>"""

READ = """(() => {
  const d = document.documentElement?.dataset;
  if (!d || !d.vmRuns || !d.load) return null;
  return {page:+d.first, dom:+d.dom, load:+d.load, start:+d.vmAt, state:d.vmState,
    root:d.vmRoot === 'true', runs:+d.vmRuns, saw:d.saw === 'true',
    leaked:!!(globalThis.chrome?.runtime?.id || globalThis.GM_getValue)};
})()"""


def check(row):
    if (not all(type(row.get(k)) in (float, int) and math.isfinite(row[k]) and row[k] >= 0
                for k in ('start', 'page', 'dom', 'load'))
            or any(type(row.get(k)) is not bool for k in ('saw', 'leaked', 'root'))
            or type(row.get('runs')) is not int or row['runs'] != 1 or row['leaked']
            or row['state'] not in ('loading', 'interactive', 'complete')
            or not row['page'] <= row['dom'] <= row['load']
            or (row['root'] and ((row['saw'] and row['start'] > row['page'])
                                or (not row['saw'] and row['start'] < row['page'])))):
        raise cd.ProbeError('ambiguous parser observation')
    return row['root'] and row['saw'] and row['start'] < row['page']


def observe(target, address, previous, action):
    deadline = time.monotonic() + 18
    while time.monotonic() < deadline:
        frame = target.call('Page.getFrameTree')['frameTree']['frame']
        if (frame.get('id') and frame.get('loaderId') and frame['url'] == address
                and not frame.get('unreachableUrl') and not frame.get('parentId')
                and (previous is None or (previous['id'] == frame['id']
                                          and previous['loaderId'] != frame['loaderId']))):
            row = target.evaluate(READ)
            if row is not None:
                after = target.call('Page.getFrameTree')['frameTree']['frame']
                if after['id'] != frame['id'] or after['loaderId'] != frame['loaderId']:
                    raise cd.ProbeError('document changed while sampling')
                row['before_first_page_script'] = check(row)
                row['action'] = action
                return frame, row
        time.sleep(.1)
    raise cd.ProbeError('no user script marker for this document')


def run(serial, crx, report):
    manifest = json.loads((cd.REPO_ROOT / 'artifacts/phase9-original-inputs.json').read_text())
    package = next(p for p in manifest['packages'] if p['id'] == gm.VM_ID)
    prefs = json.loads(cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences'))
    item = prefs['extensions']['settings'].get(gm.VM_ID, {})
    if (not package['signatures_verified'] or hashlib.sha256(crx.read_bytes()).hexdigest()
            != package['sha256'] or item.get('disable_reasons')
            or item.get('manifest', {}).get('version') != package['version']
            or item.get('user_scripts_enabled') is not True):
        raise cd.ProbeError('missing original package or user script grant')
    report['extension'] = {k: package[k] for k in ('id', 'version', 'sha256')}
    report['input_sha256'] = hashlib.sha256(
        Path(__file__).with_name('phase9-start.user.js').read_bytes()).hexdigest()
    samples = report['samples'] = []
    path = '/chromorph-parser/' + secrets.token_hex(16)
    with gm.origin(serial, lambda p: ('text/html', PAGE) if p == path else None) as origin:
        address = origin + path
        for actions in (('open', 'reload'), ('cold',)):
            gm.cold_start(serial)
            target = Target(serial, 'chrome_devtools_remote')
            try:
                cd.open_url(serial, address)
                target.connect(lambda u: u == address)
                previous = None
                for action in actions:
                    if previous is not None:
                        target.call('Page.reload', ignoreCache=True)
                    previous, row = observe(target, address, previous, action)
                    samples.append(row)
            finally:
                try:
                    if target.ws and target.call('Page.getFrameTree')['frameTree']['frame']['url'] == address:
                        with target.http.open(f'http://{target.host}/json/close/{target.target_id}',
                                              timeout=5):
                            pass
                finally:
                    target.close()
    report['early_count'] = sum(s['before_first_page_script'] for s in samples)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--crx', required=True, type=Path)
    parser.add_argument('--out', required=True, type=Path)
    args = parser.parse_args()
    device = cd.device_serial(None)
    result = dict(schema='chromorph.userscript-start/1', observation_complete=False)
    try:
        cd.require_unlocked(device)
        result.update(identity(device))
        run(device, args.crx, result)
        result['observation_complete'] = True
    except Exception as exc:
        result['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(device)
        args.out.write_text(json.dumps(result, indent=2) + '\n', encoding='utf8')
    raise SystemExit(0 if result['observation_complete'] else 1)
