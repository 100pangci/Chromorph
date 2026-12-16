// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
const id = chrome.runtime.id;
function valid(sender) {
  return sender.id === id && sender.frameId === 0 && sender.tab?.id >= 0 &&
      !!sender.documentId && sender.url.startsWith('http://127.0.0.1:');
}
chrome.runtime.onMessage.addListener(({token}, sender, reply) => {
  if (!valid(sender)) return;
  const challenge = crypto.randomUUID();
  chrome.tabs.sendMessage(sender.tab.id, {token, challenge, id},
                          {documentId: sender.documentId})
      .then(answer => reply({id, token, doc: sender.documentId,
                             reverse: answer?.id === id && answer.challenge === challenge}))
      .catch(() => reply({reverse: false}));
  return true;
});
chrome.runtime.onConnect.addListener(port => {
  if (!valid(port.sender) || port.name !== 'same-port-name') return;
  port.onMessage.addListener(({token, n}) => port.postMessage({id, token, n}));
});
