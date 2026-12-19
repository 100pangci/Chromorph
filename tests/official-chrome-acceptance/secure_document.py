# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Observe a real, unique public HTTPS document without modifying its contents."""
from http.client import RemoteDisconnected
import json
import secrets
import time
import urllib.request
from urllib.parse import urlsplit

import cem_device as cd
import run_g7_interaction as interaction


class Target:
    def __init__(self, serial, socket_name, *, observe_network=None):
        self.serial = serial
        self.port = int(cd.adb(serial, ['forward', 'tcp:0', 'localabstract:' + socket_name]).stdout)
        self.host = f'127.0.0.1:{self.port}'
        self.http = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        self.ws = None
        self.sequence = 0
        self.responses = {}
        self.contexts = {}
        self.observe_network = observe_network

    def connect(self, expected, kind='page'):
        from websockets.sync.client import connect
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            try:
                with self.http.open(f'http://{self.host}/json/list', timeout=5) as response:
                    pages = [item for item in json.load(response)
                             if item.get('type') == kind and expected(item.get('url', ''))]
            except (RemoteDisconnected, ConnectionResetError):
                # An ADB forward may be live before Chrome listens after a cold start.
                # Retry only enumeration, never a command on an attached target.
                time.sleep(.25)
                continue
            if len(pages) > 1:
                raise cd.ProbeError('ambiguous test target')
            if pages:
                self.target_id = pages[0]["id"]
                self.ws = connect(f'ws://{self.host}/devtools/page/{pages[0]["id"]}',
                                  open_timeout=6, close_timeout=2, proxy=None, max_size=4194304)
                return
            time.sleep(.25)
        raise cd.ProbeError('test target not available')

    def call(self, method, **params):
        self.sequence += 1
        self.ws.send(json.dumps(dict(id=self.sequence, method=method, params=params)))
        while True:
            reply = json.loads(self.ws.recv(timeout=12))
            if self.observe_network and reply.get('method', '').startswith('Network.'):
                self.observe_network(reply['method'], reply['params'])
            if reply.get('method') == 'Runtime.executionContextCreated':
                context = reply['params']['context']
                self.contexts[context['id']] = context
            if reply.get('method') == 'Runtime.executionContextDestroyed':
                self.contexts.pop(reply['params']['executionContextId'], None)
            if reply.get('method') == 'Runtime.executionContextsCleared':
                self.contexts.clear()
            if reply.get('method') == 'Network.responseReceived':
                params = reply['params']
                if params.get('type') == 'Document':
                    response = params['response']
                    self.responses[params['loaderId']] = (
                        response.get('url'), response.get('securityState'),
                        response.get('securityDetails', {}).get('protocol'), response.get('status'))
            if reply.get('id') == self.sequence:
                if 'error' in reply:
                    raise cd.ProbeError('CDP command failed: ' + method)
                return reply['result']

    def evaluate(self, expression):
        result = self.call('Runtime.evaluate', expression=expression, awaitPromise=True,
                           returnByValue=True, allowUnsafeEvalBlockedByCSP=False)
        if result.get('exceptionDetails'):
            raise cd.ProbeError('test expression failed')
        return result['result'].get('value')

    def close(self):
        try:
            if self.ws:
                self.ws.close()
        finally:
            if self.port:
                cd.adb(self.serial, ['forward', '--remove', f'tcp:{self.port}'], check=False)
                self.port = None


class PublicDocument:
    def __init__(self, serial, report, site='https://example.com/'):
        self.serial = serial
        self.report = report
        self.url = site + '?chromorph-check=' + secrets.token_hex(12)
        self.report['site'] = site
        self.report['samples'] = []
        self.target = None
        self.loader = None

    def open(self):
        start = interaction.log_checkpoint(self.serial)
        cd.open_url(self.serial, self.url)
        interaction.wait_log_after(self.serial, 'CEM host commit commit{url=' + self.url + ',',
                                   start, 24)
        interaction.wait_log_after(self.serial, 'CEM isolated content scripts executed=', start, 16)
        self.attach()

    def attach(self):
        self.target = Target(self.serial, 'chrome_devtools_remote')
        self.target.connect(lambda url: url == self.url)
        # Android does not always emit visibleSecurityStateChanged. Check the
        # certificate-backed document response of a fresh, uncached reload.
        self.target.call('Network.enable')
        before = interaction.log_checkpoint(self.serial)
        self.target.call('Page.reload', ignoreCache=True)
        interaction.wait_log_after(self.serial, 'CEM host commit commit{url=' + self.url + ',',
                                   before, 24)
        interaction.wait_log_after(self.serial, 'CEM isolated content scripts executed=', before, 16)
        frame = self.target.call('Page.getFrameTree')['frameTree']['frame']
        self.loader = frame['loaderId']
        url, state, protocol, status = self.target.responses.get(self.loader, (None,)*4)
        if (frame.get('unreachableUrl') or frame['url'] != self.url or
                frame['securityOrigin'] != 'https://' + urlsplit(self.url).netloc or
                state != 'secure' or not (protocol or '').startswith('TLS') or
                url != self.url or status != 200):
            raise cd.ProbeError(f'HTTPS verification failed: {state} {protocol} {status}')
        self.report['tls'] = protocol
        self.report['security_state'] = state
        self.report['status'] = status
        print('confirmed HTTPS', protocol, flush=True)

    def sample(self, step, expected=None):
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            frame = self.target.call('Page.getFrameTree')['frameTree']['frame']
            if frame['loaderId'] != self.loader or frame['url'] != self.url:
                raise cd.ProbeError('document changed during observation')
            observation = self.target.evaluate("""(() => ({
                url: location.href, secure: isSecureContext, html: document.contentType,
                leak: !!(window.chrome?.runtime?.id || window.API || window['apply.js']),
                value: document.body && getComputedStyle(document.body).backgroundColor
            }))()""")
            if (not observation['secure'] or observation['leak'] or observation['url'] != self.url or
                    observation['html'] != 'text/html'):
                raise cd.ProbeError('wrong context or main world exposure')
            actual = observation['value']
            if actual and (expected is None or actual == expected):
                self.report['samples'].append(dict(step=step, background=actual))
                print(step, actual, flush=True)
                return actual
            time.sleep(.15)
        raise cd.ProbeError('unexpected computed style at ' + step)

    def close(self):
        if self.target:
            try:
                if self.target.ws and self.target.evaluate('location.href') == self.url:
                    with self.target.http.open(
                            f'http://{self.target.host}/json/close/{self.target.target_id}', timeout=4):
                        pass
            finally:
                self.target.close()
                self.target = None
