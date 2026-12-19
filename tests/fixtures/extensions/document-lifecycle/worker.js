// SPDX-License-Identifier: GPL-3.0-or-later
chrome.runtime.onMessage.addListener((request, sender, reply) => {
  if (sender.id !== chrome.runtime.id || sender.frameId !== 0 || !sender.documentId ||
      !sender.tab || request !== 'probe') return;
  const doc = sender.documentId;
  chrome.scripting.executeScript({
    target: {tabId: sender.tab.id, documentIds: [doc]},
    func: () => globalThis.lifecycleMarker
  }).then(result => reply({doc, frame: result[0].frameId,
                           matched: result[0].documentId.toLowerCase() === doc.toLowerCase(),
                           marker: result[0].result}), () => reply({doc, error: true}));
  return true;
});
