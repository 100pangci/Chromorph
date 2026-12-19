// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// Compare low-entropy properties locally. Do not export either user agent.
chrome.runtime.onMessage.addListener((request, sender, reply) => {
  if (sender.id !== chrome.runtime.id || sender.url !== chrome.runtime.getURL('popup.html'))
    return;
  const hints = navigator.userAgentData;
  reply({
    same: !!navigator.userAgent && request.ua === navigator.userAgent,
    android: hints?.platform === 'Android' && hints.platform === request.platform,
    chromium: hints?.brands.some(b => b.brand === 'Chromium') &&
              !hints.brands.some(b => b.brand === 'Google Chrome')
  });
});
