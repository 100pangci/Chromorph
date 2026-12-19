const id = 'phase-check';
const ids = [id, 'temporary', 'explicit'];

function fromDocument(sender) {
  return sender?.id === chrome.runtime.id && sender.frameId === 0 &&
      sender.documentId && sender.documentLifecycle === 'active' &&
      Number.isInteger(sender.tab?.id) && sender.url?.startsWith('http://127.0.0.1:') &&
      sender.tab.url === sender.url && sender.origin === new URL(sender.url).origin;
}

chrome.runtime.onConnect.addListener(port => {
  const s = port.sender;
  if (port.name !== 'to-worker' || !fromDocument(s)) return port.disconnect();
  port.onMessage.addListener(value => {
    if (value === 'done') port.disconnect();
    else port.postMessage({value: value + 1, doc: s.documentId, tab: s.tab.id});
  });
});

async function pingTab(sender) {
  const tab = sender.tab.id;
  const documentId = sender.documentId;
  const response = await chrome.tabs.sendMessage(tab, 'identify', {documentId});
  if (response !== 'verified') throw new Error('unverified worker');
  return new Promise((resolve, reject) => {
    const port = chrome.tabs.connect(tab, {name: 'to-tab', documentId});
    let count = 0;
    port.onMessage.addListener(value => {
      if (value !== ++count) return reject(new Error('wrong sequence'));
      port.postMessage(count === 2 ? 'done' : count);
    });
    port.onDisconnect.addListener(() => {
      if (chrome.runtime.lastError || count !== 2) reject(new Error('early disconnect'));
      else resolve(count);
    });
    port.postMessage(0);
  });
}

async function checkFrames(sender, previous, command) {
  const path = new URL(sender.url).pathname;
  const deep = path.endsWith('/oopif-entry');
  const split = deep || path.endsWith('/oopif');
  const nested = split || command === 'read' || command === 'child-reloaded';
  const tabId = sender.tab.id;
  const all = await chrome.webNavigation.getAllFrames({tabId});
  const frame = filter => chrome.webNavigation.getFrame({tabId, ...filter});
  const root = all.find(f => f.frameId === 0);
  if (!root || root.documentId !== sender.documentId || root.parentFrameId !== -1 ||
      root.url !== sender.url || root.frameType !== 'outermost_frame' ||
      new Set(all.map(f => f.documentId)).size !== all.length ||
      new Set(all.map(f => f.frameId)).size !== all.length) {
    throw new RangeError('root');
  }
  for (const f of all) {
    const details = await frame({frameId: f.frameId, documentId: f.documentId});
    if (!details || details.url !== f.url || details.documentId !== f.documentId ||
        details.documentLifecycle !== 'active' || details.errorOccurred ||
        details.frameType !== f.frameType || details.parentFrameId !== f.parentFrameId ||
        details.parentDocumentId !== f.parentDocumentId || 'processId' in details ||
        'frameId' in details) throw new TypeError('frame projection');
    if (f !== root && (f.frameType !== 'sub_frame' || !all.some(parent =>
        parent.frameId === f.parentFrameId && parent.documentId === f.parentDocumentId))) {
      throw new TypeError('parent');
    }
  }
  if ((await frame({frameId: 0})).documentId !== root.documentId ||
      (await frame({documentId: root.documentId})).parentFrameId !== -1) {
    throw new RangeError('selector');
  }
  let old = null;
  if (previous && previous.tab === tabId && previous.doc !== root.documentId) {
    old = await frame({frameId: 0, documentId: previous.doc}) === null;
    if (!old) throw new RangeError('stale document');
  }
  if (command === 'cold' && (await chrome.storage.session.get('tree')).tree !== undefined) {
    throw new RangeError('session survived process restart');
  }
  if (nested) {
    const twins = all.filter(f => f.parentFrameId === 0 && f.url.endsWith('/child.html'));
    if (all.length !== (deep ? 8 : 6) || twins.length !== 2 || twins[0].url !== twins[1].url ||
        !all.some(f => f.parentFrameId === 0 && f.url === 'about:blank') ||
        !twins.every(t => all.some(f => f.parentFrameId === t.frameId &&
            f.url === 'about:srcdoc' && f.parentDocumentId === t.documentId)) ||
        await frame({frameId: twins[0].frameId, documentId: twins[1].documentId}) !== null) {
      throw new RangeError('siblings');
    }
    if (!all.every(f => Number.isInteger(f.processId) && f.processId > 0) ||
        !twins.every(t => (t.processId !== root.processId) === split &&
          all.find(f => f.parentFrameId === t.frameId && f.url === 'about:srcdoc').processId ===
            t.processId) ||
        (deep && !twins.every(t => all.some(f => f.parentFrameId === t.frameId &&
          f.url.endsWith('/grand.html') && f.processId !== t.processId))) ||
        all.find(f => f.url === 'about:blank').processId !== root.processId) {
      throw new RangeError('renderer identity');
    }
    for (const query of [{documentId: 'bad'}, {}]) {
      let rejected = false;
      try { await frame(query); } catch { rejected = true; }
      if (!rejected) throw new RangeError('invalid filter');
    }
    if (command === 'child-reloaded') {
      const {tree} = await chrome.storage.session.get('tree');
      if (!tree || tree.tabId !== tabId || tree.root !== root.documentId) {
        throw new RangeError('wrong document');
      }
      const replaced = tree.twins.filter(before => twins.some(after =>
        after.frameId === before.frameId && after.documentId !== before.documentId));
      const unchanged = tree.twins.filter(before => twins.some(after =>
        after.frameId === before.frameId && after.documentId === before.documentId));
      if (replaced.length !== 1 || unchanged.length !== 1) throw new RangeError('child reload');
      const {frameId, documentId} = replaced[0];
      if (await frame({frameId, documentId}) !== null ||
          await frame({documentId}) !== null) throw new RangeError('old document');
      for (const documentId of replaced[0].descendants) {
        if (await frame({documentId}) !== null) throw new RangeError('old descendant');
      }
      for (const documentId of unchanged[0].descendants) {
        if ((await frame({documentId}))?.parentDocumentId !== unchanged[0].documentId) {
          throw new RangeError('changed sibling');
        }
      }
      return {reloaded: true, siblingPreserved: true, oldSubtreeMissing: true, split};
    }
    await chrome.storage.session.set({tree: {
      tabId, root: root.documentId, twins: twins.map(({frameId, documentId}) => ({
        frameId, documentId, descendants: all.filter(f => f.parentFrameId === frameId)
          .map(f => f.documentId),
      })),
    }});
  }
  return {count: all.length, nested, old, split};
}

chrome.runtime.onMessage.addListener((message, sender, reply) => {
  if (!fromDocument(sender)) return reply({failure: 'sender'});
  (async () => {
    const command = message.command;
    const previous = (await chrome.storage.local.get('last')).last;
    const frames = await checkFrames(sender, previous, command);
    if (command === 'child-reloaded') return reply(frames);
    const toTab = await pingTab(sender);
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
      }, ...ids.slice(1).map(name => ({
        id: name, matches: ['http://127.0.0.1/chromorph-never/*'],
        js: ['original.js'], persistAcrossSessions: name === 'temporary',
      }))]);
    } else if (command === 'update') {
      await chrome.scripting.updateContentScripts([
        {id, js: ['updated.js']},
        {id: 'temporary', persistAcrossSessions: false},
        {id: 'explicit', persistAcrossSessions: true},
      ]);
    } else if (command === 'unregister') {
      await chrome.scripting.unregisterContentScripts({});
    }
    const entries = await chrome.scripting.getRegisteredContentScripts({ids});
    const persisted = Object.fromEntries(entries.map(s => [s.id, s.persistAcrossSessions]));
    const [incognito, file, windows, excluded, languages] = await Promise.all([
      chrome.extension.isAllowedIncognitoAccess(),
      chrome.extension.isAllowedFileSchemeAccess(),
      chrome.windows.getAll({populate: true, windowTypes: ['normal']}),
      chrome.windows.getAll({windowTypes: ['popup']}),
      chrome.i18n.getAcceptLanguages(),
    ]);
    const languageListValid = Array.isArray(languages) && languages.length > 0 &&
      languages.every(value => typeof value === 'string' && value.trim().length > 0);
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
    reply({id: sender.id, ...current, stale, persisted, frames, toTab,
      files: entries.filter(s => s.id === id).map(entry => entry.js),
      policy: {incognito, file, rejected, languageListValid, snapshot: same.id === win.id &&
        same.type === 'normal' && !('tabs' in same)}});
  })().catch(e => reply({failure: e.name}));
  return true;
});
