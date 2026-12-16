// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
(() => {
  'use strict';
  const id = chrome.runtime.id;
  const token = crypto.randomUUID();
  const isolated = !('__worldOwner' in globalThis);
  globalThis.__worldOwner = id;
  let inbound = 0, foreign = 0;
  chrome.runtime.onMessage.addListener((request, sender, reply) => {
    if (request.id !== id || request.token !== token || sender.id !== id) {
      ++foreign;
      return;
    }
    ++inbound;
    reply({id, challenge: request.challenge});
  });
  async function run() {
    let report = {id, isolated};
    try {
      const answer = await chrome.runtime.sendMessage({token});
      report.direct = answer?.id === id && answer.token === token;
      report.reverse = answer?.reverse === true && inbound === 1;
      report.documentId = answer?.doc;
      const port = chrome.runtime.connect({name: 'same-port-name'});
      report.stream = await new Promise(resolve => {
        let n = 0;
        port.onDisconnect.addListener(() => resolve(false));
        port.onMessage.addListener(data => {
          if (data.id !== id || data.token !== token || data.n !== n) return resolve(false);
          if (++n === 3) return resolve(true);
          port.postMessage({token, n});
        });
        port.postMessage({token, n});
      });
      port.disconnect();
    } catch {
      report.failed = true;
    }
    report.unmixed = globalThis.__worldOwner === id && foreign === 0;
    const node = document.createElement('output');
    node.dataset.roundtrip = JSON.stringify(report);
    document.documentElement.append(node);
  }
  run();
})();
