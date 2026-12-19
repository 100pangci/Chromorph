#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the original English popup and editor with Android input on production."""
import argparse
from functools import partial
import hashlib
from pathlib import Path
import shlex
import sys
import time
from urllib.parse import urlsplit

import cem_device as cd
import run_crx_package as package
import run_g7_interaction as interaction
from stylus_editor import EditorTrial, SECOND
from stylus_roundtrip import COLOR, StyleTrial


def find(nodes, kind, label):
    matches = [n for n in nodes if n['class'] == 'android.widget.' + kind
               or n['class'] == 'android.view.' + kind]
    matches = [n for n in matches if label in (n['text'], n['content-desc'])]
    return matches[0] if len(matches) == 1 else None


class ProductionTrial(EditorTrial):
    def __init__(self, *args, production, acceptance):
        super().__init__(*args, android_ime=True)
        self.production, self.acceptance = production, acceptance

    def open(self, serial):
        StyleTrial.switch(self, self.production)
        self.report['production_sha256'] = hashlib.sha256(self.production.read_bytes()).hexdigest()
        super().open(serial)

    def close(self):
        try:
            super().close()
        finally:
            StyleTrial.switch(self, self.acceptance)

    def nodes(self, popup):
        xml = interaction.chrome_nodes(self.serial)
        if popup:
            area = package.popup_bounds(self.serial, *popup)
        else:
            page = interaction.find_node(xml, content_desc=interaction.PAGE_LABEL)
            area = interaction.bounds_rect(page['bounds']) if page else None
        if not area:
            return []
        return [n for n in cd._nodes(xml) if interaction._inside(n['bounds'], area)]

    def wait(self, resolve, label, popup=None):
        deadline = time.monotonic() + 16
        while time.monotonic() < deadline:
            nodes = self.nodes(popup)
            if any('Cannot read properties' in n['text'] for n in nodes):
                self.report['extension_error_visible'] = True
            result = resolve(nodes)
            if result:
                return result
            time.sleep(.25)
        raise cd.ProbeError('missing or ambiguous Android control: ' + label)

    def click(self, kind, label, popup=None):
        control = self.wait(lambda ns: find(ns, kind, label), label, popup)
        interaction.activate_node(self.serial, control)

    def input(self, offset, old, text):
        log = interaction.wait_log_after(self.serial, 'CEMIME startInput ', offset, 6)
        binding = [line for line in log.splitlines() if 'CEMIME startInput ' in line][-1]
        if 'pkg=com.android.chrome ' not in binding or 'ic=true' not in binding:
            raise cd.ProbeError('missing Chrome input connection')
        cd.adb(self.serial, ['shell', 'input', 'keycombination', 'KEYCODE_CTRL_LEFT', 'KEYCODE_A'])
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            state = interaction.ime_exec(self.serial, 'state')
            if ('ok=true' in state and
                    (f'selected="{old}"' in state if old else 'before="" sel=0..0' in state)):
                break
            time.sleep(.2)
        else:
            raise cd.ProbeError('unexpected text in active editor')
        result = interaction.ime_exec(self.serial, 'commit', text=shlex.quote(text))
        if 'ok=true' not in result:
            raise cd.ProbeError('input method rejected edit')
        self.report['ime_commits'] = self.report.get('ime_commits', 0) + 1

    def edit(self, popup, new, *, initial_rule=None, verify_saved=None):
        url = urlsplit(self.doc.url)
        label = self.doc.url.split(url.netloc, 1)[1] if new else '✏'
        start = interaction.log_checkpoint(self.serial)
        self.click('View', label, popup)
        interaction.wait_log_after(self.serial, 'CEM extensions page opened:', start, 14)
        # For a URL prefix, the editor appends a non-root document path.
        old_name = 'Production trial'
        if new:
            old_name = url.hostname + (url.path if url.path != '/' else '')
        name = 'Production trial' if new else 'Production edited'
        css = lambda color: 'body { background-color: ' + color + ' !important; }'
        field = self.wait(lambda ns: find(ns, 'EditText', old_name), 'name')
        if self.doc.target.evaluate('document.visibilityState') != 'hidden':
            raise cd.ProbeError('web document still visible')
        start = interaction.log_checkpoint(self.serial)
        interaction.activate_node(self.serial, field)
        self.input(start, old_name, name)

        # CodeMirror exposes its input after focus. Locate the single section
        # between the toolbar and bottom actions on the measured NativePage.
        def section(ns):
            if not find(ns, 'EditText', name) or not find(ns, 'View', 'Sections (1)'):
                return None
            save = find(ns, 'Button', 'Save')
            if not save:
                return None
            page = find(ns, 'FrameLayout', interaction.PAGE_LABEL)
            if not page:
                return None
            left, top, right, bottom = interaction.bounds_rect(page['bounds'])
            top = interaction.bounds_rect(save['bounds'])[3]
            if bottom <= top:
                return None
            return (left + right) // 2, (top + bottom) // 2
        x, y = self.wait(section, 'single section')
        start = interaction.log_checkpoint(self.serial)
        cd.adb(self.serial, ['shell', 'input', 'tap', str(x), str(y)])
        self.wait(lambda ns: find(ns, 'EditText', self.doc.url), 'style URL')
        self.input(start, '' if new else css(COLOR), initial_rule or css(COLOR if new else SECOND))
        self.click('Button', 'Save')
        if verify_saved:
            verify_saved()
        else:
            self.doc.sample('editor_save' if new else 'editor_update', COLOR if new else SECOND)
        self.back()

    def exercise(self, serial, page, before, title):
        self.edit((page, before), True)
        self.edit(package.open_action(serial, title)[:2], False)
        # Verify persisted state on a new popup after each operation. The
        # master switch has the same class but belongs to a different row.
        def style_switch(nodes):
            anchor = find(nodes, 'View', 'Action menu')
            if not anchor or not find(nodes, 'View', '✏'):
                return None
            row = interaction.bounds_rect(anchor['bounds'])
            candidates = [n for n in nodes if n['class'].endswith('.CheckBox')
                          and interaction._inside(n['bounds'], (0, row[1], row[0], row[3]))]
            return candidates[0] if len(candidates) == 1 else None
        for index, expected in enumerate((True, False, True)):
            page, before, self.report['popup'] = package.open_action(serial, title)
            popup = (page, before)
            switch = self.wait(style_switch, 'style checkbox', popup)
            if switch['checked'] != str(expected).lower():
                raise cd.ProbeError('stored style state disagrees with page')
            if index == 2:
                break
            start = len(interaction.log_text(serial))
            interaction.activate_node(serial, switch)
            interaction.wait_log_after(serial, 'CEM remote page AX click: page=' + page, start, 5)
            self.doc.sample('disabled' if expected else 'enabled', self.baseline if expected else SECOND)
            self.report['toggles'] = self.report.get('toggles', 0) + 1
            cd.press_back(serial)
            interaction.wait_log_after(serial, 'CEM popup surface detached: ' + page, start, 6)
        self.click('View', 'Action menu', popup)
        self.wait(lambda ns: find(ns, 'TextView', 'Production edited'), 'updated name', popup)
        if not find(self.nodes(popup), 'Button', 'Delete'):
            left, top, right, bottom = package.popup_bounds(serial, *popup)
            center = str((left + right) // 2)
            inset = (bottom - top) // 6
            cd.adb(serial, ['shell', 'input', 'swipe', center, str(bottom - inset),
                            center, str(top + inset), '400'])
        self.click('Button', 'Delete', popup)
        self.wait(lambda ns: find(ns, 'Button', 'Delete') and
                  not find(ns, 'TextView', 'Current tab only'), 'delete confirmation', popup)
        self.click('Button', 'Delete', popup)
        self.doc.sample('editor_deleted', self.baseline)
        self.wait(lambda ns: find(ns, 'TextView', 'No styles installed for this site.'),
                  'empty style list', popup)
        self.report['deleted_by_popup'] = True


def main():
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument('--production-apk', type=Path, required=True)
    parser.add_argument('--acceptance-apk', type=Path, required=True)
    args, remaining = parser.parse_known_args()
    if not all(f.is_file() for f in (args.production_apk, args.acceptance_apk)):
        parser.error('both APKs must exist')
    sys.argv[1:] = remaining
    return package.main(partial(ProductionTrial, production=args.production_apk,
                                acceptance=args.acceptance_apk))


if __name__ == '__main__':
    raise SystemExit(main())
