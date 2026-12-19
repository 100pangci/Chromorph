# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""The public-network acceptance driver must reject ambiguous failures."""
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parent / 'official-chrome-acceptance'))
from run_public_fetch import BEACON, CONTROL, Observer, blocked, cd, delivered
import run_crx_package
import run_g7_interaction as interaction
from run_four_originals import FourPage


class ObservationTest(unittest.TestCase):
    @patch('run_four_originals.time.sleep')
    def test_moving_menu(self, delay):
        trial = Mock()
        old = {'bounds': 'old'}
        new = {'bounds': 'current'}
        trial.nodes.side_effect = [[old], [], [new], [new]]
        self.assertEqual(FourPage.stable_control(trial, list), new)
        self.assertEqual(trial.nodes.call_count, 4)
        trial.nodes.side_effect = [[old, new]]
        with self.assertRaises(cd.ProbeError):
            FourPage.stable_control(trial, list)

    def test_popup_after_rotation(self):
        log = ('CEM extension popup shown: unique extension\n'
               'CEM popup surface layout: unique size=320x400 at=16,72\n')
        with patch.object(interaction, 'log_text', return_value=log):
            self.assertEqual(run_crx_package.popup_bounds(None, 'unique', 999), (16, 72, 336, 472))
        for extra in ('CEM popup surface detached: unique\n',
                      'CEM extension popup shown: newer extension\n', log):
            with patch.object(interaction, 'log_text', return_value=log + extra):
                with self.assertRaises(cd.ProbeError):
                    run_crx_package.popup_bounds(None, 'unique', 0)

    def test_rolling_log(self):
        with patch.object(interaction, 'log_text', return_value='first' * 100 + 'anchor\n'):
            checkpoint = interaction.log_checkpoint(None)
        with patch.object(interaction, 'log_text', return_value='old\n' + checkpoint + 'new\n'):
            self.assertEqual(interaction.wait_log_after(None, 'new', checkpoint, 1), 'new\n')
        for text in ('new\n', checkpoint * 2 + 'new\n'):
            with patch.object(interaction, 'log_text', return_value=text):
                with self.assertRaises(cd.ProbeError):
                    interaction.wait_log_after(None, 'new', checkpoint, 1)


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
