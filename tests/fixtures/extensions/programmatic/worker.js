// SPDX-License-Identifier: GPL-3.0-or-later
chrome.runtime.onMessage.addListener((message, sender, reply) => {
  if (sender.id !== chrome.runtime.id || !sender.tab || !sender.documentId || sender.frameId !== 0) return;
  if (message.ping) {
    reply({doc: sender.documentId, value: message.ping + 1});
    return;
  }
  if (!message.start) return;
  reply(true);
  const tabId = sender.tab.id, doc = sender.documentId;
  const target = {tabId, documentIds: [doc]};
  const trace = {};
  let step = 'initial';
  const send = extra => chrome.tabs.sendMessage(tabId, {trace, ...extra}, {documentId: doc});
  const invoke = async (label, args) => {
    step = label;
    const result = await chrome.scripting.executeScript({target, ...args});
    if (result.length !== 1 || result[0].frameId !== 0 ||
        result[0].documentId.toLowerCase() !== doc.toLowerCase()) throw Error('identity');
    return result[0].result;
  };
  const css = ':root { --cm-probe: injected !important; }';
  const sample = async label => {
    trace[label] = await invoke(label, {func: () => {
      const style = getComputedStyle(document.documentElement);
      return ['--cm-probe', '--cm-file'].map(k => style.getPropertyValue(k).trim());
    }});
  };
  const denied = async (label, alternate) => {
    step = label;
    try {
      await chrome.scripting.executeScript({target: alternate, func: () => {
        document.documentElement.dataset.misrouted = '1';
      }});
    } catch {
      trace[label] = true;
      return;
    }
    throw Error('unexpected access');
  };
  (async () => {
    const {previous} = await chrome.storage.local.get('previous');
    await chrome.storage.local.set({previous: doc});
    if (previous) await denied('stale', {tabId, documentIds: [previous]});
    await denied('unknownFrame', {tabId, frameIds: [2147483647]});
    await denied('conflict', {...target, frameIds: [0]});
    trace.isolated = await invoke('isolated', {func: async (n, x) => ({
      sum: await Promise.resolve(n + x.a + globalThis.privateMarker),
      api: !!chrome.runtime.id
    }), args: [2, {a: 3}]});
    trace.main = await invoke('main', {world: 'MAIN', injectImmediately: true, target: {tabId},
      func: () => {
        globalThis.programmaticPage = 'actual';
        return {api: !!globalThis.chrome?.runtime?.id, leaked: !!globalThis.privateMarker};
      }});
    trace.files = await invoke('files', {target: {tabId, frameIds: [0]}, files: ['one.js', 'two.js']});
    const ping = await invoke('message', {func: () => chrome.runtime.sendMessage({ping: 19})});
    trace.message = ping.doc === doc && ping.value === 20;
    await sample('before');
    step = 'insertFirst';
    await chrome.scripting.insertCSS({target, css});
    step = 'insertDuplicate';
    await chrome.scripting.insertCSS({target, css});
    step = 'insertFile';
    await chrome.scripting.insertCSS({target, files: ['style.css']});
    await sample('added');
    step = 'removeOne';
    await chrome.scripting.removeCSS({target, css});
    await sample('oneLeft');
    step = 'removeOther';
    await chrome.scripting.removeCSS({target, css});
    await sample('fileOnly');
    step = 'removeFile';
    await chrome.scripting.removeCSS({target, files: ['style.css']});
    await sample('after');
    await send({complete: true});
  })().catch(error => send({step, error: String(error.message).slice(0, 110)}));
});
