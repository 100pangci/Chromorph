#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit tests for the acceptance observers, without a device or CRX signer."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent / 'official-chrome-acceptance'))
from cem_device import ProbeError
from run_script_phases import check_trace
from run_userscript_start import check
from run_frame_ports import validate


class TimingTests(unittest.TestCase):
    def test_child_clock_and_renderer(self):
        rows = [dict(frameId=i, documentId=str(i), process=2 if parent == 0 else 1,
                     parent=parent, order='first,dom,load,start,end,idle,',
                     first=2, dom=3, load=4, start=5, saw=False)
                for i, parent in enumerate((-1, 0, 0, 1, 2))]
        self.assertEqual(5, len(validate(rows, True)))
        with self.assertRaises(ProbeError):
            validate(rows, False)
        for change in (dict(documentId='0'), dict(process=2), dict(saw=True),
                       dict(start=1), dict(order=rows[-1]['order'] + 'start,')):
            with self.subTest(change=change), self.assertRaises(ProbeError):
                validate(rows[:-1] + [dict(rows[-1], **change)], True)

    def test_fixture(self):
        early = ['isolated-start', 'second-file', 'page-first']
        rest = ['dom', 'isolated-end', 'main-end', 'load', 'isolated-idle']
        row = dict(order=early + rest, pageSawStart=True, main=True, isolated=True,
                   leaked=False, clock=[1, 2, 3, 4])
        self.assertTrue(check_trace(row))
        self.assertFalse(check_trace(dict(row, clock=[2, 2, 3, 4])))
        self.assertFalse(check_trace(dict(row, order=['page-first'] + early[:2] + rest,
                                          pageSawStart=False, clock=[5, 2, 3, 4])))
        for change in (dict(pageSawStart=False), dict(order=early + rest + early),
                       dict(leaked=True), dict(clock=[4, 1, 2, 3]),
                       dict(clock=[float('nan'), 1, 2, 3])):
            with self.subTest(change=change), self.assertRaises(ProbeError):
                check_trace(dict(row, **change))

    def test_original_script(self):
        row = dict(start=1, page=2, dom=3, load=4, runs=1, state='loading',
                   root=True, saw=True, leaked=False)
        self.assertTrue(check(row))
        self.assertFalse(check(dict(row, start=2)))
        self.assertFalse(check(dict(row, root=False, saw=False)))
        self.assertFalse(check(dict(row, start=5, saw=False, state='complete')))
        for change in (dict(saw=False), dict(start=5), dict(leaked=True),
                       dict(root='false'), dict(runs=2), dict(load=2), dict(page=None)):
            with self.subTest(change=change), self.assertRaises(ProbeError):
                check(dict(row, **change))


if __name__ == '__main__':
    unittest.main()
