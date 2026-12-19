#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Install a signed request fixture through Chrome on an empty disposable profile.

The fixture issues real requests only after a trusted button press. The driver
switches rules using the extension popup and observes Chrome Network events.
Optional --ubol installs the verified original after the fixture's dynamic
rules have been removed. Alternatively --conflict installs a second signed
fixture to exercise cross-extension action precedence.
"""
import argparse
import hashlib
import json
from pathlib import Path

import cem_device as cd
import run_public_fetch as net
from run_cross_check import Install, settings
from run_four_originals import FourPage
from run_package_ui import interaction
from run_script_phases import PhaseTrial, identity
from run_userscript_gm import cold_start


def resources(token):
    urls = {'https://example.com/?p9-' + name + '=' + token:
            ('Fetch' if name == 'session' else 'XHR', name)
            for name in ('control', 'dynamic', 'session', 'allow')}
    urls[net.BEACON + '?p9=' + token] = ('XHR', 'beacon')
    return urls


def visit(serial, report, action, blocked):
    row = dict(action=action)
    report.setdefault('rounds', []).append(row)
    net.visit(serial, row, resources=resources, label='Request test resources')
    results = row['requests']
    for name in ('control', 'dynamic', 'session', 'allow'):
        check = net.blocked if name in blocked else net.delivered
        if not check(results[name]):
            raise cd.ProbeError('unexpected ' + name + ' decision at ' + action)
    row['verified_fixture'] = True


class RuleTrial(PhaseTrial):
    source = cd.REPO_ROOT / 'tests/fixtures/extensions/public-requests'

    def change(self, before, after):
        services = interaction.secure_get(self.serial, 'enabled_accessibility_services')
        enabled = interaction.secure_get(self.serial, 'accessibility_enabled')
        try:
            interaction.set_enabled_services(self.serial, services, (interaction.MENU_SERVICE_COMPONENT,))
            self.ax = True
            popup, _, _ = FourPage.open_action(self.serial, 'Chromorph request test')
            def named(label):
                return lambda ns: [n for n in ns if label in (n['text'], n['content-desc'])]
            control = FourPage.stable_control(self, named(before))
            interaction.activate_node(self.serial, control)
            FourPage.stable_control(self, named(after))
            self.step(after)
            cd.press_back(self.serial)
            interaction.wait_log_after(self.serial, 'CEM popup surface detached: ' + popup, 0, 8)
        finally:
            self.ax = False
            interaction.restore_setting(self.serial, 'enabled_accessibility_services', services)
            interaction.restore_setting(self.serial, 'accessibility_enabled', enabled)

    def measure(self):
        visit(self.serial, self.report, 'static', {'allow'})
        self.change('Install request rules', 'Request rules active')
        visit(self.serial, self.report, 'dynamic and session', {'dynamic', 'session'})
        cold_start(self.serial)
        self.persisted('1.0')
        visit(self.serial, self.report, 'cold', {'dynamic'})
        self.change('Remove persisted rules', 'Install request rules')
        visit(self.serial, self.report, 'removed', {'allow'})


def original(serial, report, path):
    inputs = json.loads((cd.REPO_ROOT / 'artifacts/phase9-original-inputs.json').read_text())
    [row] = [p for p in inputs['packages'] if p['id'] == net.UBOL_ID]
    raw = path.read_bytes()
    if hashlib.sha256(raw).hexdigest() != row['sha256'] or set(settings(serial)) != {report['id']}:
        raise cd.ProbeError('unexpected input before original filter')
    install = report['original'] = dict(package=row)
    # The last test tab was just closed. Begin a fresh foreground session
    # before launching DocumentsUI, without replaying a failed prompt.
    cold_start(serial)
    Install(serial, install, row, raw).run()
    cold_start(serial)
    rows = settings(serial)
    if (set(rows) != {report['id'], row['id']} or any(r.get('disable_reasons') for r in rows.values())
            or rows[row['id']]['manifest']['version'] != row['version']):
        raise cd.ProbeError('unexpected extension state')
    visit(serial, report, 'original filter after cold start', {'allow'})
    before, after = report['rounds'][-2:]
    if not (net.delivered(before['requests']['beacon']) and net.blocked(after['requests']['beacon'])):
        raise cd.ProbeError('no direct XHR delivery and cancellation pair')
    install['beacon_blocked'] = True
    toggle(serial, report)


def toggle(serial, report):
    for enabled in (False, True):
        action = 'reenabled' if enabled else 'disabled'
        state = report.setdefault('toggles', {})[action] = {}
        net.set_filter_enabled(serial, enabled, state, companion=report['id'])
        cold_start(serial)
        rows = settings(serial)
        if (set(rows) != {report['id'], net.UBOL_ID} or rows[report['id']].get('disable_reasons')
                or bool(rows[net.UBOL_ID].get('disable_reasons')) == enabled
                or rows[net.UBOL_ID]['manifest']['version'] != report['original']['package']['version']):
            raise cd.ProbeError('unexpected state after filter toggle')
        visit(serial, report, action, {'allow'})
        check = net.blocked if enabled else net.delivered
        if not check(report['rounds'][-1]['requests']['beacon']):
            raise cd.ProbeError('filter XHR control failed at ' + action)


class Competitor(PhaseTrial):
    source = cd.REPO_ROOT / 'tests/fixtures/extensions/public-conflict'

    def measure(self):
        self.step('second signed rule set installed')


def conflict(serial, report):
    # Reinstall the first extension's dynamic block and higher-priority allow.
    # A cold restart drops its session rule before each comparison.
    if set(settings(serial)) != {report['id']}:
        raise cd.ProbeError('unexpected profile before conflict')
    RuleTrial(serial, report.setdefault('changes', {})).change(
        'Install request rules', 'Request rules active')
    cold_start(serial)
    visit(serial, report, 'only first extension', {'dynamic'})
    cold_start(serial)
    second = report['competitor'] = {}
    Competitor(serial, second).run()
    cold_start(serial)
    rows = settings(serial)
    if (report['id'] == second['id'] or set(rows) != {report['id'], second['id']} or
            any(r.get('disable_reasons') or r['manifest']['version'] != '1.0'
                for r in rows.values())):
        raise cd.ProbeError('competing fixture missing or disabled')
    visit(serial, report, 'both extensions', {'dynamic', 'allow'})


def run(serial, report, ubol=None, *, compete=False):
    cold_start(serial)
    if settings(serial):
        raise cd.ProbeError('requires an empty disposable extension profile')
    RuleTrial(serial, report).run()
    if ubol:
        original(serial, report, ubol)
    elif compete:
        conflict(serial, report)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial')
    parser.add_argument('--out', type=Path, required=True)
    alternatives = parser.add_mutually_exclusive_group()
    alternatives.add_argument('--ubol', type=Path)
    alternatives.add_argument('--conflict', action='store_true')
    args = parser.parse_args()
    device = cd.device_serial(args.serial)
    result = dict(schema='chromorph.public-rules/1', ok=False)
    try:
        cd.require_unlocked(device)
        result.update(identity(device))
        run(device, result, args.ubol, compete=args.conflict)
        result['ok'] = True
    except Exception as exc:
        result['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(device)
        args.out.write_text(json.dumps(result, indent=2) + '\n', encoding='utf8')
    raise SystemExit(0 if result['ok'] else 1)
