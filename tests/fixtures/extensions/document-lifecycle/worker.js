// SPDX-License-Identifier: GPL-3.0-or-later
chrome.runtime.onMessage.addListener((request, sender, reply) => {
  if (sender.id !== chrome.runtime.id || sender.frameId !== 0 || !sender.documentId ||
      !sender.tab || request !== 'probe') return;
  const doc = sender.documentId;
  const tabId = sender.tab.id;
  (async () => {
    const frames = await chrome.webNavigation.getAllFrames({tabId});
    if (frames.length !== 1 || frames[0].documentId !== doc || frames[0].frameId !== 0 ||
        frames[0].processId <= 0) throw Error('unconfirmed host renderer');
    const {last} = await chrome.storage.local.get('last');
    if (last && last !== doc) {
      let denied = false;
      try {
        await chrome.scripting.executeScript({target: {tabId, documentIds: [last]},
          func: () => { document.documentElement.dataset.misrouted = '1'; }});
      } catch {
        denied = true;
      }
      if (!denied) throw Error('inactive document accepted');
    }
    await chrome.storage.local.set({last: doc});
    const result = await chrome.scripting.executeScript({
      target: {tabId, documentIds: [doc]}, func: () => globalThis.lifecycleMarker
    });
    reply({doc, frame: result[0].frameId, process: frames[0].processId, tabId,
           matched: result[0].documentId === doc, marker: result[0].result});
  })().catch(() => reply({doc, error: true}));
  return true;
});
