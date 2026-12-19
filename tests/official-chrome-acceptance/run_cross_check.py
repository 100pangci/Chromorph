#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Independent original-package checks on separate disposable profiles.

Run the userscript manager on a clean profile. For the filter use the
Violentmonkey-only baseline from run_public_fetch with both inputs saved.
No extension state is written directly. A popup only proves a UI surface.
"""
import argparse
import hashlib
import json
from pathlib import Path
import secrets

import cem_device as cd
from run_four_originals import FourPage
from run_package_ui import Trial, interaction
import run_public_fetch as network
from run_script_phases import identity
from run_userscript_gm import cold_start, VM_ID


def settings(serial):
    # A freshly initialized profile omits the empty extension settings map.
    prefs = json.loads(cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences'))
    rows = prefs['extensions'].get('settings', {})
    if not isinstance(rows, dict):
        raise cd.ProbeError('invalid extension registry')
    return rows


class Install(Trial):
    def __init__(self, serial, report, row, raw):
        super().__init__(serial, report)
        self.row, self.raw = row, raw

    def prepare(self, directory):
        target = directory / ('Chromorph-' + secrets.token_hex(6) + '.crx')
        target.write_bytes(self.raw)
        return self.row['id'], {self.row['version']: target}

    def exercise(self, paths):
        self.choose(paths[self.row['version']])
        self.confirm(('Install extension', '安装扩展程序'))
        self.persisted(self.row['version'], timeout=45)


def run(serial, directory, name, install, report):
    inputs = cd.REPO_ROOT / 'artifacts/phase9-cross-check-inputs.json'
    [row] = [p for p in json.loads(inputs.read_text())['packages'] if p['name'] == name]
    key = row['id']
    raw = (directory / (key + '.crx')).read_bytes()
    if hashlib.sha256(raw).hexdigest() != row['sha256']:
        raise cd.ProbeError('unrecognized test package')
    report['package'] = row
    filtering = name == 'AdGuard'
    expected = {VM_ID} if filtering else set()
    if filtering:
        baseline = cd.REPO_ROOT / 'artifacts/phase9-original-inputs.json'
        [vm] = [p for p in json.loads(baseline.read_text())['packages'] if p['id'] == VM_ID]
        if hashlib.sha256((directory / (VM_ID + '.crx')).read_bytes()).hexdigest() != vm['sha256']:
            raise cd.ProbeError('unverified input provider')
        report['input_provider'] = vm
    if install:
        cold_start(serial)
        if set(settings(serial)) != expected:
            raise cd.ProbeError('unexpected extensions before installation')
        Install(serial, report, row, raw).run()
    cold_start(serial)
    current = settings(serial)
    if (set(current) != expected | {key} or any(r.get('disable_reasons') for r in current.values())
            or current[key]['manifest']['version'] != row['version']
            or filtering and (current[VM_ID]['manifest']['version'] != vm['version']
                              or current[VM_ID].get('user_scripts_enabled') is not True)):
        raise cd.ProbeError('unexpected state after cold start')
    report['enabled_after_restart'] = True
    report['user_scripts_enabled'] = current[key].get('user_scripts_enabled') is True
    if filtering:
        script = Path(__file__).with_name('phase9-network-input.user.js')
        report['input_sha256'] = hashlib.sha256(script.read_bytes()).hexdigest()
        network.visit(serial, report)
        rows = report['requests']
        if not network.delivered(rows[network.CONTROL]):
            raise cd.ProbeError('invalid control')
        report['beacon_blocked'] = network.blocked(rows[network.BEACON])
        if not report['beacon_blocked']:
            raise cd.ProbeError('filter cancellation unconfirmed')
        return

    original = interaction.secure_get(serial, 'enabled_accessibility_services')
    prior = interaction.secure_get(serial, 'accessibility_enabled')
    try:
        interaction.set_enabled_services(serial, original, (interaction.MENU_SERVICE_COMPONENT,))
        popup, _, report['popup'] = FourPage.open_action(serial, row.get('menu_title', name))
        cd.press_back(serial)
        interaction.wait_log_after(serial, 'CEM popup surface detached: ' + popup, 0, 8)
    finally:
        interaction.restore_setting(serial, 'enabled_accessibility_services', original)
        interaction.restore_setting(serial, 'accessibility_enabled', prior)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial')
    parser.add_argument('--crx-directory', type=Path, required=True)
    parser.add_argument('--name', choices=['Tampermonkey', 'AdGuard', 'Bitwarden'], required=True)
    parser.add_argument('--install', action='store_true')
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    device = cd.device_serial(args.serial)
    result = dict(schema='chromorph.secondary/1', ok=False)
    try:
        cd.require_unlocked(device)
        result.update(identity(device))
        run(device, args.crx_directory, args.name, args.install, result)
        result['ok'] = True
    except Exception as exc:
        result['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(device)
        args.out.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    raise SystemExit(0 if result['ok'] else 1)
