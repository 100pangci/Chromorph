// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

// CEM acceptance fixture content script.
//
// Every step writes a uniquely named marker into the page's own DOM so an
// external verifier (AcceptanceHarness reading the live tab over CDP/devtools,
// or a page fetch) can prove *this* run happened, not a cached render:
//
//   <div id="cem-acceptance-marker" data-run="<run id>"
//        data-runtime="<chrome.runtime id>"
//        data-storage="<value read back from chrome.storage.local>"
//        data-echo="<reply from the service worker>">
//
// The run id comes from chrome.storage.local (written by the service worker on
// install) so a marker left by a previous install cannot be mistaken for a
// current one.

(function () {
  'use strict';

  const MARKER_ID = 'cem-acceptance-marker';
  const CHANNEL = 'cem-acceptance';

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
    // A DOM event makes a live listener (AcceptanceHarness) observe the result
    // without polling, while the attribute stays readable by automation that
    // attaches later.
    document.dispatchEvent(new CustomEvent('cem-acceptance-result', {detail: payload}));
    return el;
  }

  function fail(stage, error) {
    emit({
      stage: 'error',
      error: stage + ': ' + (error && error.message ? error.message : error),
      href: location.href,
    });
  }

  // The content script only exists if the extension runtime wired the isolated
  // world. chrome.runtime.id being a 32-char extension id, and chrome.storage
  // being usable, are the two facts a page-injected script cannot fake.
  if (typeof chrome === 'undefined' || !chrome.runtime || !chrome.runtime.id) {
    // Nothing can report through the extension channel; leave a marker the
    // harness can still see so the failure is diagnosable rather than silent.
    emit({stage: 'error', error: 'chrome.runtime unavailable in content script',
          href: location.href});
    return;
  }

  const runtimeId = chrome.runtime.id;
  let reply = null;

  chrome.runtime.onMessage.addListener(function (message, sender) {
    if (!message || message.channel !== CHANNEL || message.type !== 'echo') {
      return;
    }
    reply = message;
    emit({
      stage: 'done',
      run: message.run || '',
      runtime: runtimeId,
      storage: message.storage || '',
      echo: message.echo || '',
      href: location.href,
    });
  });

  function begin() {
    try {
      chrome.storage.local.get(['cem_run_id'], function (values) {
        if (chrome.runtime.lastError) {
          fail('storage.get', chrome.runtime.lastError);
          return;
        }
        const runId = (values && values.cem_run_id) || '';
        emit({stage: 'content', run: runId, runtime: runtimeId, href: location.href});
        chrome.runtime.sendMessage(
            {channel: CHANNEL, type: 'hello', run: runId, href: location.href},
            function (response) {
              if (chrome.runtime.lastError) {
                fail('sendMessage', chrome.runtime.lastError);
                return;
              }
              if (!response || response.type !== 'echo') {
                fail('sendMessage', 'no echo reply from service worker');
              }
            });
      });
    } catch (e) {
      fail('begin', e);
    }
  }

  begin();
})();
