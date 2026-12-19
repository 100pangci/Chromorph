#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Measure a signed Dark Reader on a disposable light document and its real popup."""
import hashlib
import time

import cem_device as cd
import run_crx_package as package
import run_g7_interaction as interaction
import stylus_roundtrip
from secure_document import Target

LIGHT = b"""<!doctype html><meta charset=utf-8><title>Theme check</title>
<style>html,body{background-color:rgb(255,255,255);color:rgb(10,10,10)}
p{background-color:rgb(241,245,249)}</style><p id=sample>Theme check</p>"""


class ThemeTrial(stylus_roundtrip.StyleTrial):
    open_action = staticmethod(package.open_action)

    def open(self, serial):
        self.target = None
        self.body = LIGHT
        self.report['samples'] = []
        if self.production:
            self.restore_pending = True
            self.switch(self.production)
            self.report['production_sha256'] = hashlib.sha256(self.production.read_bytes()).hexdigest()
        super().open(serial)

    def expect(self, values):
        self.attach('initial')

    def attach(self, step):
        self.target = Target(self.serial, 'chrome_devtools_remote')
        self.target.connect(lambda u: u == self.url)
        self.loader = self.frame()['loaderId']
        if not self.sample(step, True, 12):
            raise cd.ProbeError('no dynamic theme on light document')

    def frame(self):
        frame = self.target.call('Page.getFrameTree')['frameTree']['frame']
        if frame.get('unreachableUrl') or frame['url'] != self.url:
            raise cd.ProbeError('theme test target changed')
        return frame

    def sample(self, step, enabled, timeout):
        until = time.monotonic() + timeout
        while time.monotonic() < until:
            if self.frame()['loaderId'] != self.loader:
                raise cd.ProbeError('unexpected document replacement')
            result = self.target.evaluate("""(() => {
                const bg = e => getComputedStyle(e).backgroundColor;
                return {body:bg(document.body), sample:bg(document.getElementById('sample')),
                    dynamic: document.documentElement.dataset.darkreaderMode === 'dynamic' &&
                        !!document.querySelector('style.darkreader--variables'),
                    styles: document.querySelectorAll('style.darkreader').length,
                    leaked: !!window.chrome?.runtime?.id};
            })()""")
            if result['leaked'] or self.frame()['loaderId'] != self.loader:
                raise cd.ProbeError('wrong document or main-world exposure')
            body = result['body'] == 'rgb(255, 255, 255)'
            sample = result['sample'] == 'rgb(241, 245, 249)'
            if ((enabled and result['dynamic'] and not body and not sample)
                    or (not enabled and not result['styles'] and body and sample)):
                self.report['samples'].append(dict(step=step, **result))
                print(step, result, flush=True)
                return True
            time.sleep(.25)
        return False

    def exercise(self, serial, page, before, title):
        for label, enabled in [('Off', False), ('On', True)]:
            area = package.popup_bounds(serial, page, before)
            nodes = [n for n in cd._nodes(interaction.chrome_nodes(serial))
                     if interaction._inside(n['bounds'], area)
                     and n['class'].endswith('.TextView') and n['text'] == label]
            if len(nodes) != 1 or not interaction.tap_bounds(serial, nodes[0]['bounds']):
                raise cd.ProbeError('missing or ambiguous theme switch')
            step = label.lower()
            changed = self.sample(step, enabled, 6)
            self.report[step + '_live'] = changed
            print(step, 'live', changed, flush=True)
            cd.press_back(serial)
            interaction.wait_log_after(serial, 'CEM popup surface detached: ' + page, before, 6)
            # Check persistence independently, even when live delivery failed.
            offset = len(interaction.log_text(serial))
            self.target.call('Page.reload', ignoreCache=True)
            interaction.wait_log_after(serial, 'CEM host commit commit{url=' + self.url + ',',
                                       offset, 16)
            interaction.wait_log_after(serial, 'CEM isolated content scripts executed=', offset, 16)
            current = self.frame()['loaderId']
            if current == self.loader:
                raise cd.ProbeError('theme document did not reload')
            self.loader = current
            if not self.sample(step + '_reload', enabled, 12):
                raise cd.ProbeError('theme switch not reflected after reload')
            if enabled:
                self.popup_closed = True
                break
            page, before, self.report['popup'] = self.open_action(serial, title)
        if not self.report['off_live'] or not self.report['on_live']:
            raise cd.ProbeError('persisted change did not reach live document')

    def close_target(self):
        try:
            if self.target and self.target.ws and self.target.evaluate('location.href') == self.url:
                with self.target.http.open(
                        f'http://{self.target.host}/json/close/{self.target.target_id}', timeout=4):
                    pass
        finally:
            if self.target:
                self.target.close()
            self.target = None

    def close(self):
        try:
            self.close_target()
        finally:
            super().close()


if __name__ == '__main__':
    raise SystemExit(stylus_roundtrip.main(ThemeTrial))
