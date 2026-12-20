#!/usr/bin/env python3
# Copyright 2026 The Chromorph Authors
# SPDX-License-Identifier: GPL-3.0-or-later
"""Guard the popup renderer evidence contract without a device build.

The runtime state is intentionally sourced from the live WebContents and
RenderFrameHost.  This test keeps the production seam from regressing to a
surface-only or URL-only claim while still allowing a fresh checkout to run
the check without the Android toolchain.
"""

from pathlib import Path
import re
import unittest


ROOT = Path(__file__).resolve().parents[1]
POPUP_H = ROOT / "engine/extension_apk/chromorph_popup.h"
POPUP_CC = ROOT / "engine/extension_apk/chromorph_popup.cc"
JNI_CC = ROOT / "engine/extension_apk/extension_runtime_jni.cc"
DATA_SOURCE_JAVA = (ROOT / "loader/lsposed/src/main/java/org/cem/loader/ui/"
                    "IpcExtensionsDataSource.java")
POPUP_WINDOW_JAVA = (ROOT / "loader/lsposed/src/main/java/org/cem/loader/ui/"
                     "ExtensionPopupWindow.java")
ACCEPTANCE = (ROOT / "tests/official-chrome-acceptance/"
              "run_g7_interaction.py")


class PopupRendererStateTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.header = POPUP_H.read_text(encoding="utf-8")
        cls.native = POPUP_CC.read_text(encoding="utf-8")
        cls.jni = JNI_CC.read_text(encoding="utf-8")
        cls.data_source = DATA_SOURCE_JAVA.read_text(encoding="utf-8")
        cls.popup_window = POPUP_WINDOW_JAVA.read_text(encoding="utf-8")
        cls.acceptance = ACCEPTANCE.read_text(encoding="utf-8")

    def test_evidence_has_real_frame_and_process_checks(self):
        for token in (
            "GetPrimaryMainFrame()",
            "GetLastCommittedOrigin().Serialize()",
            "GetSiteInstance()",
            "GetProcess()",
            "ProcessMap::Get(context_)",
            "processes->Contains(extension_id_, process->GetID())",
            "process->GetBrowserContext() == context_",
            "GetViewType(render_frame_host)",
        ):
            with self.subTest(token=token):
                self.assertIn(token, self.native)

    def test_navigation_retires_previous_proof(self):
        self.assertRegex(
            self.native,
            r"if \(!navigation_handle->IsSameDocument\(\)\)\s*\{"
            r"\s*loaded_ = false;\s*renderer_evidence_ = PopupRendererEvidence\(\);",
        )

    def test_authenticated_state_is_structured(self):
        for field in (
            "renderer_is_extension_view",
            "renderer_live",
            "renderer_context_matches",
            "renderer_process_map_member",
            "renderer_same_origin",
            "renderer_verified",
            "renderer_origin",
            "renderer_site_url",
        ):
            with self.subTest(field=field):
                self.assertIn(f'dict.Set("{field}"', self.jni)
        # The state must not become a native handle or an OS process identity
        # transport.  The existing authenticated IPC carries only booleans and
        # serialized origins/site information.
        state = self.jni.split("const auto& renderer", 1)[1]
        state = state.split('dict.Set("renderer_site_url"', 1)[0]
        self.assertNotRegex(
            state,
            r"renderer_(?:process_id|pid)|\b(?:uintptr|intptr|pointer|address)\b",
        )

    def test_header_documents_no_pointer_transport(self):
        evidence = self.header.split("struct PopupRendererEvidence", 1)[1]
        evidence = evidence.split("};", 1)[0]
        self.assertNotRegex(evidence, r"\*|uintptr|intptr|ProcessHandle")
        for field in ("committed_origin", "site_url", "verified"):
            self.assertIn(field, evidence)

    def test_authenticated_state_is_consumed_before_surface_presentation(self):
        for field in ("renderer_verified", "renderer_origin", "renderer_site_url"):
            with self.subTest(field=field):
                self.assertIn(f'response.get("{field}")', self.data_source)
        self.assertIn("if (!rendererVerified)", self.popup_window)
        self.assertIn("showWhenLoaded();", self.popup_window)
        self.assertLess(self.popup_window.index("if (!rendererVerified)"),
                        self.popup_window.index("showWhenLoaded();"))

    def test_device_acceptance_requires_verified_origin_and_site(self):
        for token in (
            "popup-renderer-evidence",
            "CEM extension popup renderer verified:",
            "renderer_match.group(1) == expected_origin",
            "renderer_match.group(2) == expected_origin",
        ):
            with self.subTest(token=token):
                self.assertIn(token, self.acceptance)


if __name__ == "__main__":
    unittest.main()
