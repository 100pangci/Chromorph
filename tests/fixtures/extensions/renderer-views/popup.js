// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// No service worker, background page or other extension tab in this fixture.
const result = document.getElementById('result');
try {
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
} catch (error) {
  result.textContent = 'View verification failed';
}
