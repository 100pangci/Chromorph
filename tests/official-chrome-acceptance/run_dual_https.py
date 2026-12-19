#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Two unmodified store packages on the same unique public HTTPS document."""
import time

import cem_device as cd
from run_dual_styles import DualTrial
from secure_document import PublicDocument
import stylus_roundtrip


class PublicDualTrial(DualTrial):
    public_https = True
    selector = 'h1'

    def open(self, serial):
        self.prepare()
        self.document = PublicDocument(serial, self.report,
                                       'https://www.iana.org/help/example-domains')
        self.url = self.document.url
        self.colors = {}
        self.navigate()
        self.attach('initial')

    def navigate(self):
        self.document.open()
        self.target = self.document.target

    def close_target(self):
        self.document.close()
        self.target = None

    def attach(self, step):
        self.loader = self.document.loader
        if not self.sample(step, True, 15):
            raise cd.ProbeError('missing public dynamic theme at ' + step)

    def sample(self, step, enabled, timeout):
        frame = self.frame()
        url, state, protocol, status = self.target.responses.get(self.loader, (None,) * 4)
        if (frame['loaderId'] != self.loader or frame['securityOrigin'] != 'https://www.iana.org'
                or url != self.url or state != 'secure' or status != 200
                or not (protocol or '').startswith('TLS')):
            raise cd.ProbeError('HTTPS response did not match current document')
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            value = self.target.evaluate("""(() => {
                const heading = document.querySelector('h1');
                if (!heading) return null;
                const root = document.documentElement;
                return {secure:isSecureContext, leaked:!!window.chrome?.runtime?.id,
                    foreground:getComputedStyle(heading).color,
                    background:getComputedStyle(root).backgroundColor,
                    dynamic:root.dataset.darkreaderMode === 'dynamic' &&
                        !!document.querySelector('style.darkreader--variables'),
                    styles:document.querySelectorAll('style.darkreader').length};
            })()""")
            if self.frame()['loaderId'] != self.loader or (value and
                    (not value['secure'] or value['leaked'])):
                raise cd.ProbeError('document changed or main world exposed')
            if value and value['dynamic'] == enabled and bool(value['styles']) == enabled:
                colors = value['foreground'], value['background']
                if (colors == self.colors.get(enabled, colors) and
                        colors[0] != self.colors.get(not enabled, (None,))[0]):
                    self.colors[enabled] = colors
                    print(step, colors, flush=True)
                    self.report['samples'].append(dict(step=step, tls=protocol, status=status,
                                                       **value))
                    return self.verify_spacing(step)
            time.sleep(.2)
        if value:
            self.report['failed_theme'] = dict(step=step, dynamic=value['dynamic'],
                                               styles=value['styles'], secure=value['secure'],
                                               leaked=value['leaked'])
        print('last public observation', step, value, self.target.evaluate("""({
            ready:document.readyState, type:document.contentType,
            count:document.body?.childElementCount,
            tags:Array.from(document.body?.children||[], e=>e.tagName).slice(0,12),
            textLength:document.body?.innerText.length,
            mode:document.documentElement.dataset.darkreaderMode,
            styles:document.querySelectorAll('style.darkreader').length
        })"""), flush=True)
        return False


if __name__ == '__main__':
    raise SystemExit(stylus_roundtrip.main(PublicDualTrial))
