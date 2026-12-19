# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""The public-network acceptance driver must reject ambiguous failures."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent / 'official-chrome-acceptance'))
from run_public_fetch import BEACON, CONTROL, Observer, blocked, cd, delivered


class NetworkOutcomeTest(unittest.TestCase):
    def setUp(self):
        self.results = {}
        self.observe = Observer('https://example.org/', self.results)
        self.observe.frame = dict(id='main', loaderId='document')
        self.start = dict(requestId='n', frameId='main', loaderId='document',
                          documentURL=self.observe.url, type='Fetch',
                          initiator=dict(type='script'), request=dict(method='GET', url=BEACON))

    def test_identity(self):
        for change in (dict(requestId=''), dict(frameId='other'), dict(loaderId='old'),
                       dict(documentURL=CONTROL), dict(type='XHR'), dict(redirectResponse={}),
                       dict(initiator=dict(type='parser'))):
            with self.assertRaises(cd.ProbeError):
                self.observe('Network.requestWillBeSent', self.start | change)
        self.observe('Network.requestWillBeSent', self.start)
        for change in (dict(requestId='other'), dict(request=dict(method='GET', url=CONTROL))):
            with self.assertRaises(cd.ProbeError):
                self.observe('Network.requestWillBeSent', self.start | change)

    def test_block(self):
        self.observe('Network.requestWillBeSent', self.start)
        failed = dict(requestId='n', blockedReason='inspector',
                      errorText='net::ERR_BLOCKED_BY_CLIENT.Inspector')
        self.observe('Network.loadingFailed', failed)
        row = self.results[BEACON]
        self.assertTrue(blocked(row))
        self.assertFalse(delivered(row))
        for change in (dict(failed='net::ERR_FAILED'), dict(reason=None), dict(status=200),
                       dict(failed='net::ERR_BLOCKED_BY_CLIENT'), dict(cache_event=True),
                       dict(loaded=True), dict(bytes=1)):
            self.assertFalse(blocked(row | change))
        with self.assertRaises(cd.ProbeError):
            self.observe('Network.loadingFinished', dict(requestId='n', encodedDataLength=123))

    def test_control(self):
        self.observe('Network.requestWillBeSent', self.start)
        tls = dict(url=BEACON, status=200, securityState='secure',
                   securityDetails=dict(protocol='TLS 1.3'))
        with self.assertRaises(cd.ProbeError):
            self.observe('Network.responseReceived', dict(requestId='n', response=tls | dict(url=CONTROL)))
        self.observe('Network.responseReceived', dict(requestId='n', response=tls))
        row = self.results[BEACON]
        self.assertFalse(delivered(row))
        self.observe('Network.loadingFinished', dict(requestId='n', encodedDataLength=123))
        self.assertTrue(delivered(row))
        for change in (dict(bytes=0), dict(status=302), dict(from_cache=True),
                       dict(cache_event=True), dict(tls=None), dict(security='insecure')):
            self.assertFalse(delivered(row | change))


if __name__ == '__main__':
    unittest.main()
