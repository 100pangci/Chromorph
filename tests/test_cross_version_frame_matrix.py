#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later

"""Contract checks for the offline Chrome frame-discovery evidence."""

import json
from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[1]
REPORT = ROOT / "artifacts" / "official-chrome-phase97-cross-version-discovery.json"


class CrossVersionFrameMatrixTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if not REPORT.is_file():
            raise unittest.SkipTest(f"missing generated evidence {REPORT}")
        cls.report = json.loads(REPORT.read_text(encoding="utf-8"))

    def test_report_is_signed_split_set_evidence(self):
        self.assertEqual(
            "chromorph.phase97.cross-version-frame-discovery/1",
            self.report["schema"],
        )
        self.assertEqual("arm64-v8a", self.report["abi"])
        self.assertEqual(2, len(self.report["builds"]))
        rows = {row["version"]: row for row in self.report["builds"]}
        self.assertEqual({"157.0.8103.78", "158.0.8127.107"}, set(rows))
        self.assertEqual(
            "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83",
            rows["157.0.8103.78"]["signer_sha256"],
        )
        self.assertEqual(
            rows["157.0.8103.78"]["signer_sha256"],
            rows["158.0.8127.107"]["signer_sha256"],
        )
        self.assertNotEqual(
            rows["157.0.8103.78"]["discovery"]["native_build_id"],
            rows["158.0.8127.107"]["discovery"]["native_build_id"],
        )
        for row in rows.values():
            self.assertEqual("com.android.chrome", row["package"])
            self.assertTrue(row["apk_sha256"]["base.apk"])
            self.assertTrue(row["discovery"]["unique_pointer_accessor"])
            self.assertEqual(
                "required for every candidate; shape evidence never selects a frame",
                row["discovery"]["runtime_identity_validation"],
            )

    def test_157_uses_shape_pair_and_158_uses_named_pair(self):
        rows = {row["version"]: row for row in self.report["builds"]}
        old = rows["157.0.8103.78"]["discovery"]
        current = rows["158.0.8127.107"]["discovery"]
        self.assertFalse(old["both_named_main_frame_getters"])
        self.assertFalse(old["named_global_frame_id_getter"])
        self.assertEqual("shape-paired-and-runtime-verified", old["frame_lookup_mode"])
        self.assertEqual(1, old["generic_frame_identity_pairs"])
        self.assertTrue(old["generic_frame_lookup_supported"])
        # Two WebContents methods have the RFH return shape on M157. The
        # runtime self-identity check must therefore remain in the binding.
        self.assertEqual(2, old["webcontents_frame_return_shapes"])
        self.assertTrue(current["both_named_main_frame_getters"])
        self.assertTrue(current["named_global_frame_id_getter"])
        self.assertEqual("named-and-runtime-verified", current["frame_lookup_mode"])


if __name__ == "__main__":
    unittest.main()
