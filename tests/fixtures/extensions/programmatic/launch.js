// SPDX-License-Identifier: GPL-3.0-or-later
globalThis.privateMarker = 17;
chrome.runtime.onMessage.addListener((message, sender, reply) => {
  if (sender.id !== chrome.runtime.id || !message.trace) return;
  document.documentElement.dataset.trace = JSON.stringify(message);
  reply(true);
});
chrome.runtime.sendMessage({start: true}).catch(() => {
  document.documentElement.dataset.trace = '{"error":"sender"}';
});
