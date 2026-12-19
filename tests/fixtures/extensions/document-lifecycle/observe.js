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
      data.reply = JSON.stringify({count, doc: reply.doc, ok: reply.matched && reply.frame === 0 &&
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
