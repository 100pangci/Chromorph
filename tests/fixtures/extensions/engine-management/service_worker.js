// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// Present so the installed fixture is a genuine MV3 extension with a
// background context, not a manifest-only stub.
chrome.runtime.onInstalled.addListener(() => {
  chrome.storage.local.set({ cem_m3_installed: true });
});
