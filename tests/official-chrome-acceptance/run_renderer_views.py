#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise Chromium's synchronous extension.getViews in a signed popup.

Requires the production APK pair, AX test input driver and an empty disposable
extension profile. Leaves the test extension installed and locks on exit.
"""
import argparse
import json
from pathlib import Path

import cem_device as cd
from run_four_originals import FourPage
from run_package_ui import interaction
from run_script_phases import PhaseTrial, identity
from run_userscript_gm import cold_start


class ViewTrial(PhaseTrial):
    source = cd.REPO_ROOT / 'tests/fixtures/extensions/renderer-views'

    def measure(self):
        services = interaction.secure_get(self.serial, 'enabled_accessibility_services')
        enabled = interaction.secure_get(self.serial, 'accessibility_enabled')
        self.report['popups'] = []
        opened = set()
        try:
            interaction.set_enabled_services(self.serial, services, (interaction.MENU_SERVICE_COMPONENT,))
            self.ax = True
            for _ in range(2):
                popup, _, stats = FourPage.open_action(self.serial, 'Chromorph view test')
                if popup in opened:
                    raise cd.ProbeError('reused popup identity')
                opened.add(popup)

                def named(label):
                    return lambda nodes: [node for node in nodes if
                                          label in (node['text'], node['content-desc'])]

                control = FourPage.stable_control(self, named('Verified popup view'))
                interaction.activate_node(self.serial, control)
                FourPage.stable_control(self, named('Confirmed live popup'))
                cd.press_back(self.serial)
                interaction.wait_log_after(self.serial, 'CEM popup surface detached: ' + popup, 0, 8)
                self.report['popups'].append(dict(stats, live_view_after_click=True,
                                                  matching_worker_ua=True, chromium_android=True))
        finally:
            interaction.restore_setting(self.serial, 'enabled_accessibility_services', services)
            interaction.restore_setting(self.serial, 'accessibility_enabled', enabled)


def verify(serial, report):
    cold_start(serial)
    prefs = json.loads(cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences'))
    if prefs['extensions'].get('settings', {}):
        raise cd.ProbeError('requires an empty disposable profile')
    ViewTrial(serial, report).run()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial')
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    device = cd.device_serial(args.serial)
    result = dict(schema='chromorph.renderer-views/1', ok=False)
    try:
        cd.require_unlocked(device)
        result.update(identity(device))
        verify(device, result)
        result['ok'] = True
    except Exception as exc:
        result['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(device)
        args.out.write_text(json.dumps(result, indent=2) + '\n', encoding='utf8')
    raise SystemExit(0 if result['ok'] else 1)
