#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the four original CRXs on one disposable production profile.

Start with the enabled two-package profile from run_public_fetch. Both test
userscripts must have been saved in the original editor. --install-styles
adds the two signed style packages via Chrome's menu. The style test creates
a new rule in the original editor. Use a fresh test profile for each run.
--retained-style instead checks the pre-existing 7px style and both popups.
--compare-filter also disables and re-enables the filter via Chrome's UI.
"""
import argparse
import json
from pathlib import Path
import time

import cem_device as cd
import run_crx_package as package
from run_direct_dual import DirectTrial, ORIGINALS
from run_dual_https import PublicDualTrial
from run_package_ui import Trial, interaction, nav
import run_public_fetch as network
from run_script_phases import identity
import run_userscript_gm as gm


class FourPage(PublicDualTrial):
    def check_owners(self, owners):
        if not self.ids <= owners <= self.ids | {gm.VM_ID, network.UBOL_ID}:
            raise cd.ProbeError('unexpected extension on style document')
        self.report.setdefault('isolated_owners', []).append(sorted(owners))

    @staticmethod
    def stable_control(trial, resolve):
        # Chrome can re-layout both the toolbar and the menu after reload.
        # Resolve from two snapshots before dispatch. Never replay a click.
        previous = None
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            candidates = resolve(trial.nodes())
            if len(candidates) > 1:
                raise cd.ProbeError('ambiguous Chrome control')
            if candidates and candidates[0] == previous:
                return candidates[0]
            previous = candidates[0] if candidates else None
            time.sleep(.2)
        raise cd.ProbeError('no stable Chrome control')

    @classmethod
    def open_action(cls, serial, title):
        # With four actions Chrome can move individual buttons off the toolbar.
        trial = Trial(serial, {})
        trial.ax = True
        entry = cls.stable_control(trial, lambda ns: [
            n for n in ns if n['content-desc'] in nav.ENTRY_LABEL and
            n['class'].endswith('ImageButton')])
        interaction.activate_node(serial, entry)

        def primary(nodes):
            labels = [n for n in nodes if n['text'] == title and
                      n['resource-id'].endswith('extensions_menu_item_title')]
            if not labels:
                return []
            [label] = labels
            return [n for n in nodes if n['resource-id'].endswith('extensions_menu_item_primary_action')
                    and interaction._inside(label['bounds'], interaction.bounds_rect(n['bounds']))]

        previous = package.popup_ids(serial)
        item = cls.stable_control(trial, primary)
        interaction.activate_node(serial, item)
        return package.observe_action(serial, previous)


class StyleTrial(DirectTrial):
    page_type = FourPage

    def exercise(self, paths):
        for name, version, key, _ in ORIGINALS:
            self.report['id'] = key
            self.choose(paths[name])
            self.confirm(('Install extension', '安装扩展程序'))
            self.persisted(version, timeout=30)
            self.step(name + ' installed')
        del self.report['id']


def check_profile(serial, styles):
    prefs = json.loads(cd.read_remote_text(serial, cd.ENGINE_PROFILE + '/Preferences'))
    rows = prefs['extensions']['settings']
    expected = json.loads((cd.REPO_ROOT / 'artifacts/phase9-original-inputs.json').read_text())
    versions = {p['id']: p['version'] for p in expected['packages']}
    if styles:
        versions.update({key: version for _, version, key, _ in ORIGINALS})
    if (set(rows) != set(versions) or
            any(rows[k]['manifest']['version'] != v or rows[k].get('disable_reasons')
                for k, v in versions.items()) or rows[gm.VM_ID].get('user_scripts_enabled') is not True):
        raise cd.ProbeError('unexpected extension state on disposable profile')


def run(serial, directory, styles, install, report, *, retained=False, compare_filter=False):
    if retained and install:
        raise cd.ProbeError('retained style requires preinstalled packages')
    check_profile(serial, not install)
    if install:
        gm.cold_start(serial)
        report['installation'] = {}
        StyleTrial(serial, report['installation'], *styles).run()
        check_profile(serial, True)

    report['network'] = {}
    network.run(serial, directory, 'enabled', report['network'], styles=styles)
    report['network']['ok'] = True
    if compare_filter:
        for enabled in (False, True):
            state = 'enabled' if enabled else 'disabled'
            case = report['reenabled' if enabled else 'disabled'] = {}
            network.set_filter_enabled(serial, enabled, case, styles=styles)
            network.run(serial, directory, state, case, styles=styles)
            case['ok'] = True
    check_profile(serial, True)
    report['userscript'] = {}
    gm.run(serial, directory / (gm.VM_ID + '.crx'), report['userscript'])
    report['userscript']['ok'] = True
    check_profile(serial, True)

    if retained:
        from run_original_coexistence import Coexistence
        # network.run checked all four package hashes, versions and enabled state.
        data = report['styles'] = {}
        trial = Coexistence(serial, data, directory / (gm.VM_ID + '.crx'),
                            directory / (network.UBOL_ID + '.crx'))
        packages = {r['id']: r for r in report['network']['packages']}
        data['retained'] = [packages[key] for _, _, key, _ in ORIGINALS]
        trial.added = data['installed_inputs'] = {
            'Violentmonkey': packages[gm.VM_ID],
            'uBlock Origin Lite': packages[network.UBOL_ID],
        }
        trial.host_popup = True
        trial.check_installed()
        check_profile(serial, True)
        data['ok'] = True
        return

    original = interaction.secure_get(serial, 'enabled_accessibility_services')
    prior = interaction.secure_get(serial, 'accessibility_enabled')
    report['styles'] = {}
    try:
        interaction.set_enabled_services(serial, original, (interaction.MENU_SERVICE_COMPONENT,))
        trial = StyleTrial(serial, report['styles'], *styles)
        trial.check_public_page()
        check_profile(serial, True)
        report['styles']['ok'] = True
    finally:
        interaction.restore_setting(serial, 'enabled_accessibility_services', original)
        interaction.restore_setting(serial, 'accessibility_enabled', prior)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial')
    parser.add_argument('--crx-directory', type=Path, required=True)
    parser.add_argument('--stylus', type=Path, required=True)
    parser.add_argument('--dark-reader', type=Path, required=True)
    setup = parser.add_mutually_exclusive_group()
    setup.add_argument('--install-styles', action='store_true')
    setup.add_argument('--retained-style', action='store_true')
    parser.add_argument('--compare-filter', action='store_true')
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    device = cd.device_serial(args.serial)
    result = dict(schema='chromorph.four-originals/1', ok=False)
    try:
        cd.require_unlocked(device)
        result.update(identity(device))
        run(device, args.crx_directory, (args.stylus, args.dark_reader), args.install_styles, result,
            retained=args.retained_style, compare_filter=args.compare_filter)
        result['ok'] = True
    except Exception as exc:
        result['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(device)
        args.out.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    raise SystemExit(0 if result['ok'] else 1)
