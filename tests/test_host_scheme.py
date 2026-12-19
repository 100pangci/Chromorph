#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Synthetic evidence checks. No Chrome, device, or extension execution."""
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parent / 'official-chrome-acceptance'))
from cem_device import ProbeError
from run_original_coexistence import HostPopupTrial, scheme_observation

EXTENSION = 'chrome-extension://' + 'a' * 32
OTHER = 'chrome-extension://' + 'b' * 32


def observations(opaque):
    def row(origin):
        return dict(serialized=origin, opaque=origin == 'null',
                    same_host=origin != 'null', other_host=False)
    return dict(https=row('https://example.com'), chrome=row('chrome://version'),
                unknown=row('null'), extension=row('null' if opaque else EXTENSION),
                page_privileges=False)


class HostSchemeTests(unittest.TestCase):
    def test_tuple_and_opaque_are_observations_only(self):
        for opaque in (True, False):
            data = observations(opaque)
            self.assertEqual(data, scheme_observation(data, EXTENSION))
            self.assertNotIn('host_equivalence_verified', data)

    def test_invalid_control_or_host_is_not_evidence(self):
        for key, changes in (
            ('https', dict(serialized='null', opaque=True, same_host=False)),
            ('chrome', dict(serialized='chrome://settings')),
            ('unknown', dict(same_host=True)),
            ('extension', dict(serialized=OTHER)),
            ('extension', dict(opaque=True)),
            ('extension', dict(same_host=False)),
            ('extension', dict(other_host=True)),
            ('extension', dict(opaque=0)),
            ('extension', dict(extra='untrusted')),
        ):
            data = observations(False)
            data[key].update(changes)
            with self.subTest(key=key, changes=changes), self.assertRaises(ProbeError):
                scheme_observation(data, EXTENSION)
        opaque = observations(True)
        opaque['extension']['same_host'] = True
        for data in (opaque, None, {}, dict(observations(True), page_privileges=True)):
            with self.assertRaises(ProbeError):
                scheme_observation(data, EXTENSION)

    def setUp(self):
        self.trial = HostPopupTrial(None, {})
        base = 'http://127.0.0.1:8123'
        self.trial.base = base + '/test/'
        self.trial.loader = 'loader'
        self.frame = dict(id='frame', loaderId='loader', url=self.trial.base + 'popup-check',
                          securityOrigin=base)
        self.trial.frame = Mock(return_value=self.frame)
        self.default = dict(uniqueId='unique', origin=base, auxData=dict(isDefault=True, frameId='frame'))
        self.trial.target = Mock(contexts={1: self.default})
        self.trial.target.call.return_value = dict(result=dict(value=observations(True)))

    def probe(self):
        return self.trial._scheme_probe('frame', EXTENSION + '/popup.html', EXTENSION, OTHER)

    def test_only_observe_verified_default_context(self):
        self.assertEqual(self.probe(), observations(True))
        self.trial.target.call.assert_called_once()
        args, params = self.trial.target.call.call_args
        self.assertEqual(args, ('Runtime.evaluate',))
        self.assertEqual(params['uniqueContextId'], 'unique')
        self.assertIs(params['allowUnsafeEvalBlockedByCSP'], False)

    def test_ambiguous_or_missing_default_context(self):
        for extra in (dict(origin='null'), dict(uniqueId=''),
                      dict(auxData=dict(isDefault=False, frameId='frame'))):
            self.trial.target.contexts = {1: dict(self.default, **extra)}
            with self.assertRaises(ProbeError):
                self.probe()
        self.trial.target.contexts = {1: self.default, 2: dict(self.default, uniqueId='other')}
        with self.assertRaises(ProbeError):
            self.probe()
        self.trial.target.call.assert_not_called()

    def test_replacement_even_at_same_url(self):
        for change in (dict(id='other'), dict(loaderId='other'), dict(parentId='other'),
                       dict(unreachableUrl=self.frame['url']), dict(securityOrigin='null')):
            self.trial.frame.side_effect = [self.frame, dict(self.frame, **change)]
            with self.subTest(change=change), self.assertRaises(ProbeError):
                self.probe()
        self.trial.frame.side_effect = None

        def swap_context(*args, **kwargs):
            self.default['uniqueId'] = 'replaced'
            return dict(result=dict(value=observations(True)))

        self.trial.target.call.side_effect = swap_context
        with self.assertRaises(ProbeError):
            self.probe()


if __name__ == '__main__':
    unittest.main()
