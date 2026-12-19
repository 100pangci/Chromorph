#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Check default denial, then observe an explicit user-scripts grant in Chrome.

Requires an empty disposable profile, the AX input driver and a signed
production pair. The extension remains installed. During the consent step
only the actual user-scripts switch on the matching details page should be
turned on. No preference is written by this driver.
"""
import argparse
import json
import re
from pathlib import Path
import secrets
import time

import cem_device as cd
import run_crx_package as package
from run_package_ui import Trial, fixture_crx, interaction
from run_script_phases import identity


class PolicyTrial(Trial):
    def prepare(self, directory):
        source = cd.REPO_ROOT / 'tests/fixtures/extensions/user-script-policy'
        meta = fixture_crx().build(source, directory)
        path = directory / ('Chromorph-' + secrets.token_hex(5) + '.crx')
        (directory / meta['crx']['file']).rename(path)
        return meta['extension']['id'], {'1.0': path}

    def result(self, expected):
        popup, _, observation = package.open_action(self.serial, 'Script policy check')
        self.report.setdefault('popups', []).append(observation)
        def documents():
            return set(re.findall(r'CEM extensions page opened: (\S+) url=chrome://extensions/document/',
                                  interaction.log_text(self.serial)))

        previous = documents()
        interaction.activate_node(self.serial, self.text('Open policy options'))
        until = time.monotonic() + 12
        while time.monotonic() < until:
            nodes = self.nodes()
            if any(n['text'] == 'Script policy options' for n in nodes):
                break
            if any(n['text'] == 'Options unavailable' for n in nodes):
                raise cd.ProbeError('options request failed')
            fresh = documents() - previous
            if len(fresh) > 1:
                raise cd.ProbeError('ambiguous extension options page')
            if (fresh and any(n['text'] == 'Open policy options' for n in nodes)
                    and 'CEM popup surface detached: ' + popup not in
                    interaction.log_text(self.serial)):
                cd.press_back(self.serial)
                interaction.wait_log_after(self.serial, 'CEM popup surface detached: ' + popup,
                                           0, 6)
                self.step('dismiss overlay')
                break
            time.sleep(.2)
        self.find(lambda n: n['class'].endswith('TextView') and
                  'Script policy options' in (n['text'], n['content-desc']))
        self.step('runtime.openOptionsPage')
        self.text(expected)
        self.step(expected)

    def has_grant(self):
        prefs = json.loads(cd.read_remote_text(self.serial, cd.ENGINE_PROFILE + '/Preferences'))
        return prefs['extensions']['settings'][self.report['id']].get('user_scripts_enabled') is True

    def exercise(self, paths):
        self.choose(paths['1.0'])
        self.confirm(('Install extension', '安装扩展程序'))
        self.persisted('1.0')
        services = interaction.secure_get(self.serial, 'enabled_accessibility_services')
        enabled = interaction.secure_get(self.serial, 'accessibility_enabled')
        try:
            interaction.set_enabled_services(self.serial, services,
                                             (interaction.MENU_SERVICE_COMPONENT,))
            self.ax = True
            if self.has_grant():
                raise cd.ProbeError('unexpected pre-existing grant')
            self.result('User scripts unavailable')
            cd.press_back(self.serial)
            self.open_manager()
            self.find(lambda n: n['text'] == 'Script policy check')
            interaction.activate_node(self.serial, self.text('详情', '详细信息', 'Details'))
            self.step('Enable Allow user scripts on the Script policy check details page')
            end = time.monotonic() + 120
            while time.monotonic() < end:
                if self.has_grant():
                    break
                time.sleep(.5)
            else:
                raise cd.ProbeError('no explicit user-script authorization')
            self.step('user_scripts_enabled from manager')
            self.result('User script registered and removed')
        finally:
            interaction.restore_setting(self.serial, 'enabled_accessibility_services', services)
            interaction.restore_setting(self.serial, 'accessibility_enabled', enabled)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    serial = cd.device_serial(None)
    report = dict(schema='chromorph.user-script-policy/1', ok=False)
    try:
        cd.require_unlocked(serial)
        report.update(identity(serial))
        raw = cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences')
        if not raw or json.loads(raw).get('extensions', {}).get('settings'):
            raise cd.ProbeError('requires initialized empty test profile')
        PolicyTrial(serial, report).run()
        report['ok'] = True
    except Exception as exc:
        report['error'] = type(exc).__name__
        print('policy trial failed', type(exc).__name__)
    finally:
        cd.sleep_screen(serial)
        args.out.write_text(json.dumps(report, indent=2) + chr(10), encoding='utf8')
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
