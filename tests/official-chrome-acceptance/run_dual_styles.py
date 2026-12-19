#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Two store CRXs, two independent effects on one controlled Chrome document."""
import hashlib
import json
import time

import cem_device as cd
import run_crx_package as package
import run_g7_interaction as interaction
import stylus_roundtrip
from darkreader_roundtrip import LIGHT, ThemeTrial


class DualTrial(ThemeTrial):
    selector = '#sample'

    def prepare(self):
        self.target = None
        self.ids = set(self.report.get('companion_ids', [])) | {self.extension_id}
        if len(self.ids) != 2:
            raise cd.ProbeError('two signed extensions required')
        self.body = LIGHT
        self.spacing = 'normal'
        self.report['samples'] = []
        self.report['isolated_documents'] = 0
        self.worlds = set()

    def open(self, serial):
        self.prepare()
        stylus_roundtrip.StyleTrial.open(self, serial)

    def verify_worlds(self):
        self.target.call('Runtime.enable')
        frame = self.frame()
        contexts = {}
        for ctx in list(self.target.contexts.values()):
            aux = ctx.get('auxData', {})
            if aux.get('type') != 'isolated' or aux.get('frameId') != frame['id']:
                continue
            uid = ctx['uniqueId']
            result = self.target.call('Runtime.evaluate', uniqueContextId=uid, returnByValue=True,
                                      expression='globalThis.chrome?.runtime?.id || null')
            if 'exceptionDetails' in result:
                raise cd.ProbeError('could not read isolated world identity')
            owner = result['result'].get('value')
            if owner:
                if owner in contexts or uid in self.worlds:
                    raise cd.ProbeError('duplicate or reused extension context')
                contexts[owner] = uid
        if len(set(contexts.values())) != len(contexts):
            raise cd.ProbeError('shared isolated extension context')
        self.check_owners(set(contexts))
        self.worlds.update(contexts.values())
        self.report['isolated_documents'] += 1

    def check_owners(self, owners):
        if owners != self.ids:
            raise cd.ProbeError('expected exactly the two installed extension identities')

    def sample(self, step, enabled, timeout):
        if not super().sample(step, enabled, timeout):
            return False
        return self.verify_spacing(step)

    def verify_spacing(self, step):
        end = time.monotonic() + 8
        while time.monotonic() < end:
            value = self.target.evaluate("getComputedStyle(document.querySelector(" +
                                         json.dumps(self.selector) + ")).letterSpacing")
            if value == self.spacing:
                break
            time.sleep(.2)
        else:
            raise cd.ProbeError('unexpected letter spacing at ' + step)
        self.report['samples'][-1]['letter_spacing'] = value
        if step in ('initial', 'production', 'off_reload', 'on_reload'):
            self.verify_worlds()
        if self.frame()['loaderId'] != self.loader:
            raise cd.ProbeError('document changed between observations')
        return True

    def exercise(self, serial, page, before, title):
        if not self.production:
            raise cd.ProbeError('both runtime APKs required')
        self.connect()
        style = dict(name='Spacing probe', enabled=True, sections=[
            dict(urls=[self.url], code=self.selector + ' { letter-spacing: 7px !important; }')])
        saved = self.popup_eval('(async()=> (await API.styles.editSave(' + json.dumps(style) + ')).id)()')
        if type(saved) is not int or saved < 1:
            raise cd.ProbeError('unable to save test style')
        self.spacing = '7px'
        if not self.sample('saved', True, 8):
            raise cd.ProbeError('theme lost after style save')
        self.disconnect()
        cd.press_back(serial)
        self.close_target()
        self.restore_pending = True
        self.switch(self.production)
        self.report['production_sha256'] = hashlib.sha256(self.production.read_bytes()).hexdigest()
        self.navigate()
        self.attach('production')
        self.switch_effects(serial, title)

    def switch_effects(self, serial, title):
        theme = 'Dark Reader'
        page, before, self.report['theme_popup'] = package.open_action(serial, theme)
        super().exercise(serial, page, before, theme)
        for enabled in (False, True):
            page, before, self.report['style_popup'] = package.open_action(serial, title)
            nodes = cd._nodes(interaction.chrome_nodes(serial))
            area = package.popup_bounds(serial, page, before)
            menus = [n for n in nodes if n['text'] == 'Action menu'
                     and interaction._inside(n['bounds'], area)]
            if len(menus) != 1:
                raise cd.ProbeError('expected one installed style')
            x, y, _, bottom = interaction.bounds_rect(menus[0]['bounds'])
            switches = [n for n in package.checkboxes(serial, page, before)
                        if interaction._inside(n['bounds'], (area[0], y, x, bottom))]
            if len(switches) != 1 or switches[0]['checked'] != str(not enabled).lower():
                raise cd.ProbeError('style switch state mismatch')
            interaction.activate_node(serial, switches[0])
            self.spacing = '7px' if enabled else 'normal'
            if not self.sample('style_on' if enabled else 'style_off', True, 8):
                raise cd.ProbeError('theme changed when toggling spacing')
            cd.press_back(serial)
            interaction.wait_log_after(serial, 'CEM popup surface detached: ' + page, before, 6)


if __name__ == '__main__':
    raise SystemExit(stylus_roundtrip.main(DualTrial))
