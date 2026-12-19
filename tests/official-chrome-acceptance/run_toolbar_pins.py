#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise actual Chrome action buttons and the upstream detail toggle.

Requires a disposable copy of the retained two-extension profile, a
production pair and the independent AX input driver. Restores AX and locks.
"""
import argparse
import json
from pathlib import Path
import re
import time

from check_phase86_profile import BASELINE, compare
import cem_device as cd
from run_direct_dual import ORIGINALS
from run_four_originals import FourPage
from run_package_ui import Trial, interaction, nav
from run_script_phases import identity
from run_start_order import checked_host, main_pid, read_compat, restart_session
from run_userscript_gm import cold_start


def rect(node):
    return interaction.bounds_rect(node['bounds'])


def detail_switch(nodes):
    # In the pinned upstream detail_view.html.ts, siteSettings separates
    # site access requests from the options group. Some Android AX versions
    # omit the accessible name of a slotted extensions-toggle-row. In that
    # case require the complete observed group and intervening link row.
    rows = sorted([n for n in nodes if n['class'].endswith('Switch')],
                  key=lambda n: rect(n)[1])
    named = [n for n in rows if (n['text'] or n['content-desc']) in (
        'Pin to toolbar', 'Show in toolbar', '固定到工具栏', '在工具栏上显示')]
    if named:
        return named
    if len(rows) != 5 or any(n['checked'] != 'false' for n in rows[-2:]):
        return []
    _, before, _, after = rect(rows[1])
    left, top, right, _ = rect(rows[2])
    if (rows[1]['checked'] != 'true' or top <= before or
            any(rect(n)[0] != left for n in rows[1:])):
        return []
    links = [n for n in nodes if rect(n)[0] == 0 and rect(n)[2] >= right
             and after <= rect(n)[1] < rect(n)[3] <= top]
    return [rows[2]] if len(links) == 1 else []


class PinTrial(Trial):
    ax = True

    def observe(self, action, expected, detail=True, disabled=False):
        start = time.monotonic()
        while time.monotonic() - start < 12:
            nodes = self.nodes()
            buttons = [n for n in nodes if n['class'].endswith('ImageButton')
                       and n['content-desc'] in self.order and rect(n)[0] >= 0
                       and rect(n)[2] > rect(n)[0] and rect(n)[3] > rect(n)[1]]
            visible = [n['content-desc'] for n in sorted(buttons, key=lambda n: rect(n)[0])]
            desired = self.order if expected and not disabled else self.order[:1]
            pinned = self.order if expected else self.order[:1]
            switch = detail_switch(nodes) if detail else []
            if visible == desired and (not detail or (
                    len(switch) == 1 and switch[0]['checked'] == str(expected).lower())):
                raw = json.loads(cd.read_remote_text(self.serial, cd.ENGINE_PROFILE + '/Preferences'))
                if raw['extensions']['pinned_extensions'] == [self.ids[x] for x in pinned]:
                    row = dict(action=action, visible=visible, persisted=pinned,
                               detail_checked=expected if detail else None,
                               observed_ms=round((time.monotonic() - start) * 1000))
                    self.report['observed'].append(row)
                    self.step(action)
                    return
            time.sleep(.12)
        raise cd.ProbeError('toolbar and preference did not converge at ' + action)

    def context_toggle(self, pin):
        self.menu()

        def match(nodes):
            labels = [n for n in nodes if n['text'] == self.order[-1] and
                      n['resource-id'].endswith('extensions_menu_item_title')]
            if len(labels) != 1:
                return []
            y = sum(rect(labels[0])[1::2]) // 2
            return [n for n in nodes if n['resource-id'].endswith('extensions_menu_item_context_menu')
                    and rect(n)[1] <= y < rect(n)[3]]

        interaction.activate_node(self.serial, FourPage.stable_control(self, match))
        labels = ('Pin to toolbar', '固定到工具栏') if pin else ('Unpin from toolbar', '从工具栏取消固定')
        self.tap(self.text(*labels))
        self.find(lambda n: n['text'] in nav.MANAGE_ROW)
        cd.press_back(self.serial)

    def recover_manager(self, session):
        serial = self.serial
        chrome = main_pid(serial, cd.CHROME_PACKAGE)
        if not chrome.isdecimal():
            raise cd.ProbeError('missing host process')

        def page_ids():
            logs = cd.adb(serial, ['logcat', '-d', '--pid=' + chrome, 'CEM:I', '*:S']).stdout
            return re.findall(r'CEM extensions page opened: ([a-f0-9-]{36})\b', logs)

        original = set(page_ids())
        if not original:
            raise cd.ProbeError('no initial manager identity')
        self.report['observed_host'] = checked_host(read_compat(serial), self.report, session)
        host, current, recovery, _ = restart_session(serial, self.report, session)
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            if set(page_ids()) - original:
                break
            time.sleep(.3)
        else:
            raise cd.ProbeError('no new manager page identity')
        # No re-open command or new navigation. Require the original extension
        # and use this recovered list for all subsequent detail/pin actions.
        self.find(lambda n: n['content-desc'] == nav.PAGE_LABEL)
        self.find(lambda n: self.report['id'] in n['text'])
        if (host != chrome or main_pid(serial, cd.CHROME_PACKAGE) != chrome or
                main_pid(serial, cd.ENGINE_PACKAGE) != current):
            raise cd.ProbeError('process changed during manager recovery')
        recovery['new_manager_page'] = True

    def verify(self, reconnect=False):
        self.report['observed'] = []
        self.report['inputs'] = [dict(name=n, version=v, id=i, sha256=h) for n, v, i, h in ORIGINALS]
        baseline = json.loads(BASELINE.read_text(encoding='utf8'))
        self.order = baseline['pin_order']
        self.ids = {x: y['id'] for x, y in baseline['extensions'].items()}
        prefs = json.loads(cd.read_remote_text(self.serial, cd.ENGINE_PROFILE + '/Preferences'))
        if not all(compare(prefs, baseline).values()) or self.order != ['Stylus', 'Dark Reader']:
            raise cd.ProbeError('requires matched disposable profile')
        self.report['id'] = self.ids[self.order[-1]]
        previous = interaction.secure_get(self.serial, 'enabled_accessibility_services')
        enabled = interaction.secure_get(self.serial, 'accessibility_enabled')
        try:
            session = cold_start(self.serial)
            interaction.set_enabled_services(self.serial, previous, (interaction.MENU_SERVICE_COMPONENT,))
            self.open_manager()
            if reconnect:
                self.recover_manager(session)
            def details(nodes):
                ids = [n for n in nodes if self.report['id'] in n['text']]
                if len(ids) != 1:
                    return []
                bottom = rect(ids[0])[3]
                return [n for n in nodes if n['text'] in ('详情', 'Details')
                        and bottom <= rect(n)[1] < bottom + 180]
            interaction.activate_node(self.serial, FourPage.stable_control(self, details))
            self.find(lambda n: n['text'] == self.order[-1])
            time.sleep(.7)
            cd.adb(self.serial, ['shell', 'input', 'swipe', '690', '2720', '690', '1050', '560'])
            time.sleep(.8)
            self.observe('detail opened', True)
            for expected in (False, True):
                interaction.activate_node(self.serial, FourPage.stable_control(self, detail_switch))
                self.observe('detail ' + ('pin' if expected else 'unpin'), expected)
            for expected in (False, True):
                self.context_toggle(expected)
                self.observe('menu ' + ('pin' if expected else 'unpin'), expected)
            # The detail view's header is followed by the extension enable
            # row. The global developer-mode switch is above the header.
            cd.adb(self.serial, ['shell', 'input', 'swipe', '690', '970', '690', '2880', '600'])
            time.sleep(.8)
            version = baseline['extensions'][self.order[-1]]['version']
            for enabled_now in (False, True):
                def enable_row(nodes):
                    headers = [n for n in nodes if n['text'] == self.order[-1]]
                    if len(headers) != 1:
                        return []
                    bottom = rect(headers[0])[3]
                    return [n for n in nodes if n['class'].endswith('Switch')
                            and bottom < rect(n)[1] < bottom + 300
                            and n['checked'] == str(not enabled_now).lower()]
                interaction.activate_node(self.serial, FourPage.stable_control(self, enable_row))
                self.persisted(version, enabled_now)
                self.observe('reenabled' if enabled_now else 'disabled', True,
                             detail=False, disabled=not enabled_now)
            cold_start(self.serial)
            self.observe('cold restore', True, detail=False)
        finally:
            interaction.restore_setting(self.serial, 'enabled_accessibility_services', previous)
            interaction.restore_setting(self.serial, 'accessibility_enabled', enabled)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', required=True, type=Path)
    parser.add_argument('--reconnect', action='store_true')
    args = parser.parse_args()
    serial = cd.device_serial(None)
    report = dict(schema='chromorph.toolbar-pins/1', ok=False)
    try:
        cd.require_unlocked(serial)
        report.update(identity(serial))
        PinTrial(serial, report).verify(reconnect=args.reconnect)
        report['ok'] = True
    except Exception as exc:
        report['error'] = type(exc).__name__
    finally:
        cd.sleep_screen(serial)
        args.out.write_text(json.dumps(report, indent=2) + '\n', encoding='utf8')
    return 0 if report['ok'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
