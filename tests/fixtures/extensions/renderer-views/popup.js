// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// A service worker has no window and must never appear in getViews.
const result = document.getElementById('result');
async function checkViews() {
  const identity = await chrome.runtime.sendMessage({
    ua: navigator.userAgent,
    platform: navigator.userAgentData?.platform
  });
  if (!identity?.same || !identity.android || !identity.chromium)
    throw new Error('inconsistent runtime identity');
  const views = chrome.extension.getViews();
  const popups = chrome.extension.getViews({type: 'popup'});
  if (views.length !== 1 || views[0] !== window ||
      popups.length !== 1 || popups[0] !== window ||
      chrome.extension.getViews({type: 'tab'}).length ||
      chrome.extension.getViews({tabId: 123456}).length ||
      chrome.extension.getViews({windowId: 123456}).length ||
      chrome.extension.inIncognitoContext !== false ||
      chrome.runtime.id !== location.hostname) {
    throw new Error('unfiltered view or missing popup');
  }
  const button = document.createElement('button');
  button.textContent = 'Verified popup view';
  button.addEventListener('click', () => {
    const current = chrome.extension.getViews({type: 'popup'});
    if (current.length === 1 && current[0] === window)
      button.textContent = 'Confirmed live popup';
  }, {once: true});
  result.replaceChildren(button);
}

checkViews().catch(() => {
  result.textContent = 'View verification failed';
});
