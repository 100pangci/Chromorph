// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// CEM acceptance fixture content script.
//
// Every step writes a uniquely named marker into the page's own DOM so an
// external verifier (the acceptance harness reading the live tab over CDP)
// can prove *this* run happened, not a cached render:
//
//   <div id="cem-acceptance-marker"
//        data-stage="done" data-run="<run id>"
//        data-runtime="<extension id>" data-storage="<chrome.storage value>"
//        data-echo="<reply from the service worker>"
//        data-nonce="<per-navigation nonce from the page>"
//        data-href="<page URL>">
//
// The run id comes from chrome.storage.local (written by the service worker on
// install) so a marker left by a previous install cannot be mistaken for a
// current one. The page nonce comes from the page itself (query string), so a
// marker left by a previous navigation cannot be mistaken for this one.
//
// Messaging shape (this was a real fixture bug, fixed 2026-12-09):
// chrome.runtime.sendMessage's callback receives exactly the value the service
// worker passed to sendResponse. The response is NOT also broadcast as an
// onMessage event; a content script that waits for an onMessage echo never gets
// one and reports a false failure. The callback is the reply.
//
//   content script --sendMessage--> service worker --sendResponse--> callback

(function () {
  'use strict';

  const MARKER_ID = 'cem-acceptance-marker';
  const CHANNEL = 'cem-acceptance';

  function pageNonce() {
    // The page script writes window.__cemPageNonce from its query string. It
    // lives in the main world, so the isolated world sees it through the DOM
    // (the attribute) or through window, depending on Chromium's world
    // isolation for property access. Read both; prefer the attribute because
    // it is observable by the harness after the fact.
    try {
      const status = document.getElementById('status');
      const attr = status && status.getAttribute('data-page-nonce');
      if (attr) {
        return attr;
      }
    } catch (e) {
      // fall through
    }
    try {
      return String(window.__cemPageNonce || '');
    } catch (e) {
      return '';
    }
  }

  function emit(payload) {
    let el = document.getElementById(MARKER_ID);
    if (!el) {
      el = document.createElement('div');
      el.id = MARKER_ID;
      el.style.display = 'none';
      (document.body || document.documentElement).appendChild(el);
    }
    for (const key of Object.keys(payload)) {
      el.setAttribute('data-' + key, String(payload[key]));
    }
    document.dispatchEvent(new CustomEvent('cem-acceptance-result', {detail: payload}));
    return el;
  }

  function fail(stage, error) {
    emit({
      stage: 'error',
      error: stage + ': ' + (error && error.message ? error.message : error),
      nonce: pageNonce(),
      href: location.href,
    });
  }

  // The content script only exists if the extension runtime wired the isolated
  // world. chrome.runtime.id being a 32-char extension id, and chrome.storage
  // being usable, are the two facts a page-injected script cannot fake.
  if (typeof chrome === 'undefined' || !chrome.runtime || !chrome.runtime.id) {
    emit({stage: 'error', error: 'chrome.runtime unavailable in content script',
          nonce: pageNonce(), href: location.href});
    return;
  }

  const runtimeId = chrome.runtime.id;
  const nonce = pageNonce();

  function begin() {
    try {
      chrome.storage.local.get(['cem_run_id'], function (values) {
        if (chrome.runtime.lastError) {
          fail('storage.get', chrome.runtime.lastError);
          return;
        }
        const runId = (values && values.cem_run_id) || '';
        emit({stage: 'content', run: runId, runtime: runtimeId,
              nonce: nonce, href: location.href});
        chrome.runtime.sendMessage(
            {channel: CHANNEL, type: 'hello', run: runId, nonce: nonce,
             href: location.href},
            function (response) {
              if (chrome.runtime.lastError) {
                fail('sendMessage', chrome.runtime.lastError);
                return;
              }
              if (!response || response.type !== 'echo') {
                fail('sendMessage',
                     'no echo reply from service worker: ' + JSON.stringify(response));
                return;
              }
              // The callback is the reply; there is no separate onMessage
              // event to wait for. Record the full round trip.
              emit({
                stage: 'done',
                run: response.run || runId,
                runtime: runtimeId,
                storage: response.storage || '',
                echo: response.echo || '',
                nonce: nonce,
                fromTab: response.from,
                href: location.href,
              });
            });
      });
    } catch (e) {
      fail('begin', e);
    }
  }

  begin();
})();
