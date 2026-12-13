// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
//
// Evidence written by the popup document itself. Each counter is bumped by
// real page JavaScript inside the runtime's extension renderer, read back by
// the acceptance driver through chrome.storage.local. Nothing here talks to
// the loader or the host: the only bridge is the real extension API surface.

const RECORD_KEY = 'g7_popup';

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
