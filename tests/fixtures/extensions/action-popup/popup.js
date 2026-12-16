// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
//
// Evidence written by the popup document itself. Each counter is bumped by
// real page JavaScript inside the runtime's extension renderer, read back by
// the acceptance driver through chrome.storage.local. Nothing here talks to
// the loader or the host: the only bridge is the real extension API surface.

const RECORD_KEY = 'g7_popup';

// This fixture holds only "storage". Never persist any browser identifiers,
// URLs, titles or the number of tabs. Check the returned properties in situ.
async function checkTabAccess() {
  try {
    const all = await chrome.tabs.query({});
    const current = await chrome.tabs.query({currentWindow: true, active: true});
    const host = await chrome.windows.getCurrent({populate: true});
    const last = await chrome.windows.getLastFocused();
    const sensitive = ['url', 'pendingUrl', 'title', 'favIconUrl'];
    const filtered = await chrome.tabs.query({url: '<all_urls>'});
    const unsupported = await chrome.tabs.query({discarded: true}).then(
        () => false, () => true);
    // This fixture has no content scripts. Chromium should disconnect a
    // message port without a receiver, not return an "unknown API" error.
    const disconnected = await chrome.tabs.sendMessage(current[0].id, {probe: true}).then(
        () => false, error => error.message.includes('Receiving end does not exist'));
    return {
      ordered: all.length > 0 && all.every((t, i) =>
        !t.incognito && t.index === i && Number.isInteger(t.id)),
      current: current.length === 1 && current[0].active &&
          all.filter(t => t.active).length === 1 &&
          all[current[0].index]?.id === current[0].id,
      window: host.id === current[0].windowId && last.id === host.id &&
          !host.incognito && !last.tabs && host.tabs.length === all.length &&
          host.tabs.every((t, i) => t.id === all[i].id),
      scrubbed: [...all, ...current, ...host.tabs].every(t => sensitive.every(k => !(k in t))),
      filtered: filtered.length === 0,
      unsupported,
      disconnected,
    };
  } catch {
    return {failed: true};
  }
}

function bump(field, callback) {
  chrome.storage.local.get({[RECORD_KEY]: {}}, (data) => {
    const record = data[RECORD_KEY] || {};
    record[field] = (record[field] || 0) + 1;
    record.last_url = location.href;
    record.last_title = document.title;
    chrome.storage.local.set({[RECORD_KEY]: record}, () => {
      if (callback) {
        callback(record);
      }
    });
  });
}

document.addEventListener('DOMContentLoaded', () => {
  bump('opens');
  checkTabAccess().then(checks => chrome.storage.local.set({tab_checks: checks}));

  // Phase 8.2: the host IME edits this real DOM node through Chromium's own
  // ImeAdapter/InputConnection. The record is written by the popup document
  // itself, so a nonzero `inputs` value with `last_value` is renderer-side
  // proof that the edit reached the document (not just the host mirror).
  const input = document.getElementById('g7-input');
  input.addEventListener('focus', () => {
    bump('focus');
  });
  let inputTimer = 0;
  input.addEventListener('input', () => {
    clearTimeout(inputTimer);
    inputTimer = setTimeout(() => {
      chrome.storage.local.get({[RECORD_KEY]: {}}, (data) => {
        const record = data[RECORD_KEY] || {};
        record.inputs = (record.inputs || 0) + 1;
        record.last_value = input.value;
        record.last_url = location.href;
        chrome.storage.local.set({[RECORD_KEY]: record});
      });
    }, 120);
  });

  document.getElementById('g7-click').addEventListener('click', () => {
    bump('clicks');
  });

  // Changing the document size drives Chromium's auto-resize path; the host
  // window polls the resulting preferred size and grows the popup.
  document.getElementById('g7-grow').addEventListener('click', () => {
    document.documentElement.style.width = '420px';
    document.documentElement.style.height = '300px';
    document.body.style.width = '420px';
    document.body.style.height = '300px';
    bump('grows');
  });

  document.getElementById('g7-close').addEventListener('click', () => {
    bump('closes', () => {
      setTimeout(() => window.close(), 50);
    });
  });
});
