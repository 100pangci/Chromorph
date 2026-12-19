#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Fail closed on mixed Chrome builds or stale device recovery observations."""
from copy import deepcopy
import json
from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from tools.analysis.host_artifacts import compare_live


class UpgradeTests(unittest.TestCase):
    def setUp(self):
        data = json.loads((ROOT / 'artifacts/official-chrome-phase97-host.json').read_text('utf8'))
        self.matrix = data['offline']['builds']
        self.live = data['start_order']
        self.repeated = data['repeated_reconnect']
        self.current = next(r for r in self.matrix if r['version'] == self.live['chrome'])

    def test_recorded_build_only(self):
        row, = compare_live(self.matrix, [self.live])
        self.assertEqual(row['native_build_id'], self.live['observed_host']['native_build_id'])
        with self.assertRaises(ValueError):
            compare_live(self.matrix + [self.current], [self.live])
        with self.assertRaises(ValueError):
            compare_live(self.matrix, [self.live, self.live])

    def test_wrong_build_or_unproven_discovery(self):
        for section, key, value in (
                (None, 'version_code', 0), (None, 'signer_sha256', '0' * 64),
                (None, 'process_abi', 'other'), ('discovery', 'native_build_id', ''),
                ('discovery', 'unique_pointer_accessor', False),
                ('discovery', 'both_named_main_frame_getters', False),
                ('discovery', 'named_global_frame_id_getter', False),
                ('discovery', 'rfh_execute_string_callback', 0),
                ('discovery', 'webcontents.isDestroyed', 'AMBIGUOUS'),
                ('apk_sha256', 'unexpected.apk', '1' * 64)):
            candidate = deepcopy(self.current)
            (candidate[section] if section else candidate)[key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                compare_live([candidate], [self.live])

    def test_reconnect_failure_and_stale_results(self):
        for section, key, value in (
                ((), 'ok', False), (('probes',), 'webcontents.is_incognito', 'UNAVAILABLE'),
                (('recovery',), 'new_session', False),
                (('recovery', 'probes'), 'engine.health', 'UNAVAILABLE'),
                (('recovery', 'document'), 'leaked', True),
                (('recovery', 'document'), 'old_document_rejected', False),
                (('recovery', 'document'), 'port_round_trips', {})):
            copy = deepcopy(self.live)
            target = copy
            for name in section:
                target = target[name]
            target[key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                compare_live(self.matrix, [copy])

    def test_earlier_failures_are_not_masked_by_final_recovery(self):
        self.assertEqual(5, len(self.repeated['cycles']))
        self.assertEqual(1, len(compare_live(self.matrix, [self.repeated])))
        self.repeated['cycles'][1]['same_host_process'] = False
        with self.assertRaises(ValueError):
            compare_live(self.matrix, [self.repeated])

    def test_synthetic_higher_build_requires_same_pair(self):
        # Mutations only exercise the comparison. Never emit them as device evidence.
        future, sample = deepcopy(self.current), deepcopy(self.live)
        future['version_code'] += 1
        sample['observed_host']['version_code'] = future['version_code']
        rows = [self.current, future]
        with self.assertRaises(ValueError):
            compare_live(rows, [self.live, sample])
        future['apk_sha256']['base.apk'] = sample['chrome_apks']['base.apk'] = '1' * 64
        self.assertEqual(2, len(compare_live(rows, [self.live, sample])))
        with self.assertRaises(ValueError):
            compare_live(rows, [sample, self.live])
        for name in ('loader_sha256', 'runtime_sha256'):
            with self.subTest(name=name), self.assertRaises(ValueError):
                compare_live(rows, [self.live, dict(sample, **{name: '0' * 64})])


if __name__ == '__main__':
    unittest.main()
