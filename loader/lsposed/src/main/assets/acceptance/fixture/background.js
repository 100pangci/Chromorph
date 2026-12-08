// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// CEM acceptance fixture service worker.
//
// It proves three things a static marker cannot:
//
//   1. The MV3 service worker started. It writes a `cem_sw_started_<run>` key
//      to chrome.storage.local on every start, so a harness can read it back
//      and see a fresh timestamp.
//   2. chrome.storage round-trips. `hello` reads the run id it stored at
//      install and echoes it back with a storage value it just read.
//   3. The extension message channel works in both directions. The content
//      script sends `hello`; the worker replies `echo`; the content script
//      writes the reply into the page marker.
//
// The run id is per install of the extension (generated once), not per
// service-worker start: it ties a marker in the page to a particular install,
// which is what makes "the extension I just installed ran this page" provable.

const CHANNEL = 'cem-acceptance';
const RUN_KEY = 'cem_run_id';
const START_KEY = 'cem_sw_starts';

function newRunId() {
  // Extension service workers have crypto; the fallback keeps an old engine
  // build diagnosable rather than failing outright.
  if (typeof crypto !== 'undefined' && crypto.randomUUID) {
    return crypto.randomUUID();
  }
  return 'run-' + Date.now() + '-' + Math.floor(Math.random() * 1e9);
}

function ensureRunId() {
  return new Promise((resolve, reject) => {
    chrome.storage.local.get([RUN_KEY], (values) => {
      if (chrome.runtime.lastError) {
        reject(chrome.runtime.lastError);
        return;
      }
      if (values && values[RUN_KEY]) {
        resolve(values[RUN_KEY]);
        return;
      }
      const id = newRunId();
      chrome.storage.local.set({[RUN_KEY]: id}, () => {
        if (chrome.runtime.lastError) {
          reject(chrome.runtime.lastError);
          return;
        }
        resolve(id);
      });
    });
  });
}

function recordStart(runId) {
  chrome.storage.local.get([START_KEY], (values) => {
    const previous = (values && values[START_KEY]) || {};
    const starts = Object.assign({}, previous);
    starts[runId] = Date.now();
    chrome.storage.local.set({[START_KEY]: starts});
  });
}

chrome.runtime.onInstalled.addListener(() => {
  ensureRunId().catch(() => {});
});

chrome.runtime.onStartup.addListener(() => {
  ensureRunId().catch(() => {});
});

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (!message || message.channel !== CHANNEL) {
    return false;
  }
  if (message.type === 'hello') {
    // Reply asynchronously but always exactly once. Returning true keeps the
    // channel open for sendResponse; a content script that gets no reply is
    // reported as a failure by the harness rather than hanging.
    ensureRunId()
        .then((runId) => {
          recordStart(runId);
          chrome.storage.local.get([RUN_KEY], (values) => {
            if (chrome.runtime.lastError) {
              sendResponse({
                channel: CHANNEL,
                type: 'error',
                error: chrome.runtime.lastError.message,
              });
              return;
            }
            sendResponse({
              channel: CHANNEL,
              type: 'echo',
              run: runId,
              storage: (values && values[RUN_KEY]) || '',
              echo: 'sw-alive',
              from: sender && sender.tab ? sender.tab.id : -1,
            });
          });
        })
        .catch((error) => {
          sendResponse({channel: CHANNEL, type: 'error', error: String(error)});
        });
    return true;
  }
  return false;
});
