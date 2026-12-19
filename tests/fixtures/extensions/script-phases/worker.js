const id = 'phase-check';
chrome.runtime.onMessage.addListener((message, sender, reply) => {
  if (sender.id !== chrome.runtime.id || sender.frameId !== 0 ||
      !sender.documentId || !Number.isInteger(sender.tab?.id) ||
      !sender.url?.startsWith('http://127.0.0.1:')) return;
  (async () => {
    const command = message.command;
    const previous = (await chrome.storage.local.get('last')).last;
    let stale = null;
    if (previous && previous.tab === sender.tab.id && previous.doc !== sender.documentId) {
      try {
        await chrome.tabs.sendMessage(previous.tab, 'stale', {documentId: previous.doc});
        stale = false;
      } catch (e) {
        stale = e.message === 'Could not establish connection. Receiving end does not exist.';
      }
    }
    const current = {tab: sender.tab.id, doc: sender.documentId};
    await chrome.storage.local.set({last: current});
    if (command === 'register') {
      await chrome.scripting.registerContentScripts([{
        id, matches: ['http://127.0.0.1/chromorph-phase9/*'],
        js: ['original.js'], runAt: 'document_idle', persistAcrossSessions: true,
      }]);
    } else if (command === 'update') {
      await chrome.scripting.updateContentScripts([{id, js: ['updated.js']}]);
    } else if (command === 'unregister') {
      await chrome.scripting.unregisterContentScripts({ids: [id]});
    }
    const entries = await chrome.scripting.getRegisteredContentScripts({ids: [id]});
    const [incognito, file, windows, excluded] = await Promise.all([
      chrome.extension.isAllowedIncognitoAccess(),
      chrome.extension.isAllowedFileSchemeAccess(),
      chrome.windows.getAll({populate: true, windowTypes: ['normal']}),
      chrome.windows.getAll({windowTypes: ['popup']}),
    ]);
    const win = windows.find(w => w.tabs?.some(t =>
      t.id === current.tab && t.windowId === w.id && t.url === sender.url));
    if (windows.length !== 1 || !win || win.incognito || excluded.length) {
      throw new RangeError('snapshot');
    }
    const same = await chrome.windows.get(win.id);
    let rejected = false;
    try {
      await chrome.windows.get(chrome.windows.WINDOW_ID_NONE);
    } catch {
      rejected = true;
    }
    reply({id: sender.id, ...current, stale, files: entries.map(entry => entry.js),
      policy: {incognito, file, rejected, snapshot: same.id === win.id &&
        same.type === 'normal' && !('tabs' in same)}});
  })().catch(e => reply({failure: e.name}));
  return true;
});
