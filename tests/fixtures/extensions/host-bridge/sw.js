// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// Acceptance fixture for the official-Chrome host bridges.
//
// Every observation is written to chrome.storage.local, inside this engine's
// own profile. The acceptance script reads the engine's local value store
// through the device's root shell, so evidence never leaves the extension's
// process through a side channel: a key existing in storage is proof that the
// engine's real MV3 worker ran its listener.
//
// Keys are per-event rather than a single array: concurrent read-modify-write
// cycles on one array lose entries when four tab events arrive together, which
// looks exactly like "the event never fired".

const PREFIX = 'cem_tab_event_';
const M9_PREFIX = 'cem_m9_message_';
let sequence = 0;

function record(prefix, entry) {
  const now = Date.now();
  const key = prefix + now + '_' + (sequence++);
  entry.t = now;
  chrome.storage.local.set({[key]: entry});
}

function tabFields(tab) {
  if (!tab) {
    return {tabId: -1};
  }
  return {
    tabId: typeof tab.id === 'number' ? tab.id : -1,
    windowId: typeof tab.windowId === 'number' ? tab.windowId : -1,
    url: tab.url || '',
    title: tab.title || '',
    active: tab.active === true,
    incognito: tab.incognito === true,
    status: tab.status || '',
    resync: tab.resync === true,
  };
}

record(PREFIX, {event: 'service-worker-started',
                extension: chrome.runtime.id});

chrome.tabs.onCreated.addListener((tab) => {
  record(PREFIX, Object.assign({event: 'created'}, tabFields(tab)));
});

chrome.tabs.onActivated.addListener((info) => {
  record(PREFIX, {event: 'activated', tabId: info.tabId,
                  windowId: info.windowId === undefined ? -1 : info.windowId});
});

chrome.tabs.onUpdated.addListener((tabId, changeInfo, tab) => {
  record(PREFIX, Object.assign({
    event: 'updated',
    tabId,
    changeUrl: changeInfo.url || '',
    changeStatus: changeInfo.status || '',
  }, tabFields(tab)));
});

chrome.tabs.onRemoved.addListener((tabId, removeInfo) => {
  record(PREFIX, {event: 'removed', tabId,
                  windowId: removeInfo && removeInfo.windowId !== undefined
                      ? removeInfo.windowId : -1,
                  isWindowClosing:
                      removeInfo && removeInfo.isWindowClosing === true});
});

// The M9 leg. A message from the engine's native-app channel is delivered to
// this listener as runtime.onMessageExternal. The worker records what it
// received and answers; the page side records the same nonce, so the two
// records together prove the full round trip.
chrome.runtime.onMessageExternal.addListener(
    (message, sender, sendResponse) => {
      const nonce = message && typeof message.nonce === 'string'
          ? message.nonce : '';
      record(M9_PREFIX, {
        event: 'external-message',
        nonce,
        message: JSON.stringify(message === undefined ? null : message),
        senderId: sender && sender.id ? sender.id : '',
        senderOrigin: sender && sender.origin ? sender.origin : '',
        senderUrl: sender && sender.url ? sender.url : '',
        hasTab: sender && sender.tab ? 'true' : 'false',
        extension: chrome.runtime.id,
        baseUrl: chrome.runtime.getURL(''),
      });
      sendResponse({
        answer: 'm9-pong',
        nonce,
        extension: chrome.runtime.id,
        baseUrl: chrome.runtime.getURL(''),
      });
      return false;
    });