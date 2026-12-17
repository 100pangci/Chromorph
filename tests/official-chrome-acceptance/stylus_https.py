#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run a signed extension on a real HTTPS document. Use a disposable profile."""
import argparse
from functools import partial
import hashlib
import json
from pathlib import Path
import sys
import time

import cem_device as cd
import run_crx_package as package
import run_g7_interaction as interaction
from secure_document import PublicDocument
from stylus_roundtrip import COLOR, StyleTrial


def toggle_style(serial, page, before, observe):
    controls = package.checkboxes(serial, page, before)
    checked = [n for n in controls if n['checked'] == 'true']
    if len(checked) != 1:
        raise cd.ProbeError('expected exactly one enabled style')
    selected = checked[0]
    # A popup can reflow after toggling a style. Reacquire the same AX
    # control by its unique label or by uniqueness within this live surface.
    def identity(node):
        return tuple(node[key] for key in ('class', 'text', 'content-desc', 'resource-id'))

    key = identity(selected)
    unique = sum(identity(n) == key for n in controls) == 1
    for enabled in (False, True):
        offset = len(interaction.log_text(serial))
        interaction.activate_node(serial, selected)
        interaction.wait_log_after(serial, 'CEM remote page AX click: page=' + page, offset, 5)
        observe(enabled)
        deadline = time.monotonic() + 6
        while time.monotonic() < deadline:
            current = package.checkboxes(serial, page, before)
            if unique and (any(key[1:]) or len(controls) == len(current) == 1):
                candidates = [n for n in current if identity(n) == key]
            else:
                candidates = [n for n in current if n['bounds'] == selected['bounds']
                              and n['class'] == selected['class']]
            if len(candidates) == 1 and candidates[0]['checked'] == str(enabled).lower():
                if candidates[0]['bounds'] != selected['bounds']:
                    print('style control moved during popup layout', flush=True)
                selected = candidates[0]
                break
            time.sleep(.2)
        else:
            raise cd.ProbeError('style control failed to change')


class HttpsTrial(StyleTrial):
    public_https = True

    def open(self, serial):
        self.doc = PublicDocument(serial, self.report)
        self.doc.open()
        self.baseline = self.doc.sample('initial')
        if self.baseline == COLOR:
            raise cd.ProbeError('ambiguous initial color')

    def exercise(self, serial, page, before, title):
        self.connect()
        style = dict(name='HTTPS round trip', enabled=True, sections=[
            dict(urls=[self.doc.url], code='body {background-color: rgb(17, 93, 181) !important}')])
        saved = self.popup_eval('(async()=> (await API.styles.editSave(' + json.dumps(style) + ')).id)()')
        if type(saved) is not int or saved < 1:
            raise cd.ProbeError('missing new style ID')
        self.doc.sample('saved', COLOR)
        self.disconnect()
        cd.press_back(serial)
        self.doc.close()
        self.restore_pending = True
        self.switch(self.production)
        self.doc.open()
        self.doc.sample('production_reloaded', COLOR)
        self.report['production_sha256'] = hashlib.sha256(self.production.read_bytes()).hexdigest()
        page, before, self.report['action'] = package.open_action(serial, title)
        toggle_style(serial, page, before,
                     lambda on: self.doc.sample('enabled' if on else 'disabled',
                                                COLOR if on else self.baseline))
        cd.press_back(serial)
        self.doc.close()
        self.switch(self.acceptance)
        self.restore_pending = False
        self.doc.open()
        self.doc.sample('restored', COLOR)
        package.open_action(serial, title)
        self.connect()
        self.popup_eval(f'API.styles.remove({saved})')
        self.doc.sample('deleted', self.baseline)
        self.report['main_world_clean'] = True

    def close(self):
        try:
            self.doc.close()
        finally:
            super().close()


def main():
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument('--production-apk', type=Path, required=True)
    parser.add_argument('--acceptance-apk', type=Path, required=True)
    args, remaining = parser.parse_known_args()
    if not all(f.is_file() for f in (args.production_apk, args.acceptance_apk)):
        parser.error('both APKs must exist')
    sys.argv[1:] = remaining
    return package.main(partial(HttpsTrial, production=args.production_apk,
                                acceptance=args.acceptance_apk))


if __name__ == "__main__":
    raise SystemExit(main())
