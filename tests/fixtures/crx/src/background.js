// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// Minimal MV3 worker for the signed CRX fixture. The acceptance installs this
// extension through Chromium's real CrxInstaller, then drives the G8 message
// leg: an external message is delivered through MessageService and the worker
// records the nonce in chrome.storage.local. That storage record is read back
// through the runtime's real StorageFrontend, so the evidence proves the
// CRX-installed worker actually ran with its declared permissions rather than
// only that the archive was unpacked.
const G8_PREFIX = 'g8_';

chrome.runtime.onInstalled.addListener((details) => {
  chrome.storage.local.set({
    g8_oninstalled_reason: details.reason,
    g8_extension_id: chrome.runtime.id,
  });
  console.log(`CHROMORPH_G8 crx-installed reason=${details.reason}`);
});

chrome.runtime.onMessageExternal.addListener(
    (message, sender, sendResponse) => {
      const nonce = message && typeof message.nonce === 'string'
          ? message.nonce : '';
      chrome.storage.local.set({
        g8_message_nonce: nonce,
        g8_extension_id: chrome.runtime.id,
        g8_sender_extension: sender && sender.id ? sender.id : '',
        g8_sender_has_tab: sender && sender.tab ? true : false,
      }, () => {
        sendResponse({
          answer: 'g8-pong',
          nonce,
          extension: chrome.runtime.id,
        });
      });
      return true;
    });
