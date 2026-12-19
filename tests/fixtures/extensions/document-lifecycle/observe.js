// SPDX-License-Identifier: GPL-3.0-or-later
(() => {
  const data = document.documentElement.dataset;
  data.starts = String(Number(data.starts || 0) + 1);
  globalThis.lifecycleMarker = crypto.randomUUID();
  async function probe() {
    const count = Number(data.probes || 0) + 1;
    data.probes = String(count);
    try {
      const reply = await chrome.runtime.sendMessage('probe');
      data.reply = JSON.stringify({count, doc: reply.doc, process: reply.process, tab: reply.tabId,
        ok: reply.matched && reply.frame === 0 && !data.misrouted &&
        reply.marker === globalThis.lifecycleMarker});
    } catch {
      data.reply = JSON.stringify({count, ok: false});
    }
  }
  addEventListener('pageshow', event => {
    if (event.isTrusted && event.persisted) probe();
  });
  probe();
})();
