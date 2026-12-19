#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Bounded four-package test on a disposable copy of the 8.6 device profile.

Installs two pinned originals through Chrome and leaves them installed. The
retained profile must already contain the 7px test style. The AX input driver
must support chrome_nodes. A passing report covers coexistence, the two popup
surfaces and the two existing style effects only. No userscript or DNR claim.
"""
import argparse
import hashlib
import json
from pathlib import Path
import secrets

import cem_device as cd
from check_phase86_profile import BASELINE, compare
import run_crx_package as package
from run_direct_dual import ORIGINALS
from run_dual_https import PublicDualTrial
from run_package_ui import Trial, interaction
from run_script_phases import identity

INPUTS = cd.REPO_ROOT / 'artifacts/phase9-original-inputs.json'


class RetainedPage(PublicDualTrial):
    def prepare(self):
        super().prepare()
        self.spacing = '7px'

    def check_owners(self, owners):
        # A registered content script may add a third or fourth world.
        # Keep both required style owners and reject all unrelated IDs.
        if not self.ids <= owners <= self.ids.union(self.report['additional_ids']):
            raise cd.ProbeError('missing style owner or unexpected extension identity')
        self.report.setdefault('observed_world_ids', []).append(sorted(owners))


class Coexistence(Trial):
    def __init__(self, serial, report, violentmonkey, ubol):
        super().__init__(serial, report)
        self.inputs = {'Violentmonkey': violentmonkey, 'uBlock Origin Lite': ubol}

    def prepare(self, directory):
        raw = cd.read_remote_text(self.serial, cd.ENGINE_PROFILE + '/Preferences')
        baseline = json.loads(BASELINE.read_text(encoding='utf8'))
        if not raw or not all(compare(json.loads(raw), baseline).values()):
            raise cd.ProbeError('requires a disposable matched Phase 8.6 profile')
        self.report['retained'] = [
            dict(name=n, version=v, id=i, sha256=h) for n, v, i, h in ORIGINALS]
        rows = json.loads(INPUTS.read_text(encoding='utf8'))['packages']
        self.added = self.report['installed_inputs'] = {}
        paths = {}
        for name, source in self.inputs.items():
            data = source.read_bytes()
            digest = hashlib.sha256(data).hexdigest()
            matches = [r for r in rows if r['signatures_verified'] and r['sha256'] == digest]
            if len(matches) != 1 or digest in (r['sha256'] for r in self.added.values()):
                raise cd.ProbeError('unrecognized or duplicate original package')
            self.added[name] = {k: matches[0][k] for k in ('id', 'version', 'sha256')}
            path = directory / ('Chromorph-' + secrets.token_hex(6) + '.crx')
            path.write_bytes(data)
            paths[name] = path
        return next(iter(self.added.values()))['id'], paths

    def exercise(self, paths):
        for name, row in self.added.items():
            self.report['id'] = row['id']
            self.choose(paths[name])
            self.confirm(('Install extension', '安装扩展程序'))
            self.persisted(row['version'], timeout=35)
            self.step(name + ' installed')
        self.check_installed()

    def check_installed(self):
        cd.force_stop(self.serial, cd.CHROME_PACKAGE)
        cd.force_stop(self.serial, cd.ENGINE_PACKAGE)
        services = interaction.secure_get(self.serial, 'enabled_accessibility_services')
        enabled = interaction.secure_get(self.serial, 'accessibility_enabled')
        observations = self.report['public'] = dict(companion_ids=[ORIGINALS[1][2]])
        observations['additional_ids'] = [r['id'] for r in self.added.values()]
        page = RetainedPage(self.serial, ORIGINALS[0][2], observations)
        try:
            interaction.set_enabled_services(self.serial, services,
                                             (interaction.MENU_SERVICE_COMPONENT,))
            offset = len(interaction.log_text(self.serial))
            cd.start_chrome(self.serial)
            interaction.wait_log_after(self.serial, 'CEM engine session', offset, 30)
            for row in [*self.report['retained'], *self.added.values()]:
                self.report['id'] = row['id']
                self.persisted(row['version'])
            del self.report['id']
            self.step('four enabled preferences after cold start')
            page.open(self.serial)
            self.step('retained style and theme on public HTTPS')
            self.ax = True
            popups = self.report['popups'] = {}
            for name in self.added:
                labels = [name, '暴力猴'] if name == 'Violentmonkey' else [name]
                # Android can move pinned actions out of the visible toolbar.
                # Use the unique named row in the actual extension menu.
                self.menu()
                row = self.find(lambda n: n['text'] in labels and n['class'].endswith('TextView'))
                previous = package.popup_ids(self.serial)
                self.tap(row)
                popup, before, result = package.observe_action(self.serial, previous)
                popups[name] = result
                self.step(name + ' actionable popup')
                cd.press_back(self.serial)
                interaction.wait_log_after(self.serial, 'CEM popup surface detached: ' + popup,
                                           0, 8)
            page.close_target()
            page.navigate()
            page.attach('after_popups')
            page.verify_worlds()
            if page.frame()['loaderId'] != page.loader:
                raise cd.ProbeError('document changed after popup checks')
            self.step('fresh HTTPS document after both popups')
        finally:
            try:
                if getattr(page, 'document', None):
                    page.close()
            finally:
                interaction.restore_setting(self.serial, 'enabled_accessibility_services', services)
                interaction.restore_setting(self.serial, 'accessibility_enabled', enabled)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--violentmonkey', type=Path, required=True)
    parser.add_argument('--ubol', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    serial = cd.device_serial(None)
    report = dict(schema='chromorph.original-coexistence/1', ok=False)
    try:
        cd.require_unlocked(serial)
        report.update(identity(serial))
        Coexistence(serial, report, args.violentmonkey, args.ubol).run()
        report['ok'] = True
    except Exception as exc:
        report['error'] = type(exc).__name__
        print('coexistence probe failed', type(exc).__name__)
    finally:
        cd.sleep_screen(serial)
        args.out.write_text(json.dumps(report, indent=2) + chr(10), encoding='utf8')
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
