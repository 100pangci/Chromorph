// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// Acceptance observer for the M4 action/event capabilities. Every listener is
// registered at the top level so Chromium records it as an event listener and
// can start this MV3 worker to deliver an event dispatched by the engine.
// Results are written to chrome.storage.local, which the engine reads back
// through its real StorageFrontend, so the observable is Chromium's own
// storage rather than anything the driver or the engine fabricate.

chrome.runtime.onInstalled.addListener(function () {
  chrome.storage.local.set({cem_capabilities_installed: true});
});

// The engine host has no browser tab, so the click carries no tab argument.
// Recording its type proves the listener ran and documents the semantics.
chrome.action.onClicked.addListener(function (tab) {
  chrome.storage.local.get({cem_action_clicks: 0}, function (values) {
    chrome.storage.local.set({
      cem_action_clicks: (values.cem_action_clicks || 0) + 1,
      cem_action_tab_type: typeof tab
    });
  });
});

chrome.tabs.onActivated.addListener(function (info) {
  chrome.storage.local.set({
    cem_event_name: 'tabs.onActivated',
    cem_event_tab_id: info.tabId
  });
});
