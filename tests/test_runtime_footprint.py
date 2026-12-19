#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools.analysis.extension_apk_static import optimized_layout
from tools.analysis.runtime_footprint import component, elf, group, link_inputs


class FootprintTest(unittest.TestCase):
    def test_accounting(self):
        self.assertEqual('dex', group('classes2.dex'))
        self.assertEqual('pak', group('assets/test.pak'))
        self.assertEqual('android_resources', group('res/image.png'))
        self.assertEqual('third_party/blink', component('//third_party/blink/core:unit'))
        self.assertEqual('v8', component('//v8:base'))
        with self.assertRaises(ValueError):
            elf(b'invalid')
        with self.assertRaises(ValueError):
            link_inputs([])
        self.assertEqual({'third_party/blink': 16, 'media': 11}, link_inputs([
            '  12 12 28 4 .text', '12 12 10 4   obj/third_party/blink/a.o:(.text.foo)',
            '12 12 10 4       symbol', '22 22 b 4   obj/media/lib.a(foo.o):(.text)',
            '2d 2d 41 4 .bss', '2d 2d 41 4   obj/media/bar.o:(.bss)']))

    def test_size_regression(self):
        dex = {'name': 'classes.dex', 'size': 1_357_920}
        self.assertTrue(optimized_layout({'dex': [dex]}, 190_678_400))
        self.assertFalse(optimized_layout({'dex': [dex]}, 213_202_627))
        arm = dict(name='lib/arm64-v8a/libchromorph_extension_runtime_apk.so',
                   size=176_949_832)
        layout = dict(libraries=[arm], dex=[dex])
        self.assertTrue(optimized_layout(layout, 190_350_720))
        self.assertFalse(optimized_layout(layout, 190_743_936))
        self.assertFalse(optimized_layout(
            dict(layout, libraries=[dict(arm, size=177_343_048)]), 190_350_720))
        self.assertTrue(optimized_layout(
            dict(layout, libraries=[dict(arm, name='lib/x86_64/example.so')]), 190_743_936))
        for items in ([], [dex, dex], [dict(dex, name='classes2.dex')],
                      [dict(dex, size=23_139_012)], [dict(dex, size=0)]):
            self.assertFalse(optimized_layout({'dex': items}, 190_678_400))


if __name__ == '__main__':
    unittest.main()
