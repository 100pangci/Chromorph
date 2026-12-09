// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// Append-only event log for the tabs-event PoC. Each listener is registered at
// the top level, which is what lets Chromium wake this MV3 worker for the
// event even when the worker was stopped.
//
// Every event gets its own storage key instead of an array. The first version
// read an array, pushed and wrote it back; a burst of four tab events
// (created/activated/updated/removed) lost the first entry because two
// read-modify-write cycles interleaved and the later write was based on the
// pre-created snapshot. That looked exactly like "onCreated never fired". The
// per-event key makes the write idempotent and the harness reconstructs order
// from the timestamp, so the observable cannot depend on storage scheduling.

const LOG_PREFIX = 'cem_tab_event_';
const CHANNEL = 'cem-acceptance';
let sequence = 0;

function append(entry) {
  const now = Date.now();
  const key = LOG_PREFIX + now + '_' + (sequence++);
  chrome.storage.local.set({[key]: Object.assign({t: now}, entry)});
}

chrome.tabs.onCreated.addListener((tab) => {
  append({event: 'created', id: tab.id, url: tab.url || ''});
});

chrome.tabs.onUpdated.addListener((id, info, tab) => {
  append({event: 'updated', id, status: info.status || '',
          url: tab.url || ''});
});

chrome.tabs.onActivated.addListener((info) => {
  append({event: 'activated', id: info.tabId});
});

chrome.tabs.onRemoved.addListener((id) => {
  append({event: 'removed', id});
});

function readLog(callback) {
  chrome.storage.local.get(null, (values) => {
    const log = Object.keys(values || {})
        .filter((key) => key.startsWith(LOG_PREFIX))
        .map((key) => values[key])
        .sort((a, b) => (a.t - b.t) || String(a.event).localeCompare(b.event));
    callback(log);
  });
}

// A small read path so the harness can ask the worker itself, not only
// storage. It also proves chrome.runtime messaging works for this worker.
chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (!message || message.channel !== CHANNEL
      || message.type !== 'tabs-log') {
    return false;
  }
  readLog((log) => sendResponse({answer: 'tabs-log', log}));
  return true;
});
