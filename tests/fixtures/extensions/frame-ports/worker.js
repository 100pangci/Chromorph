// Every nonce is generated in its own isolated world. The worker checks
// actual Chromium senders and delivery, independently of page observations.
const clients = new Map();
const gone = new Set();
const previous = new Map();

function verified(sender) {
  return sender?.id === chrome.runtime.id && sender.frameId >= 0 && sender.documentId &&
    sender.documentLifecycle === 'active' && Number.isInteger(sender.tab?.id) &&
    sender.tab.url?.startsWith('http://127.0.0.1:') &&
    sender.origin === new URL(sender.url).origin;
}

chrome.runtime.onConnect.addListener(port => {
  const s = port.sender;
  if (!verified(s) || port.name !== 'up') return port.disconnect();
  port.onMessage.addListener(nonce => {
    if (clients.has(s.documentId)) return port.disconnect();
    clients.set(s.documentId, {nonce, sender:s});
    port.postMessage(nonce);
  });
  port.onDisconnect.addListener(() => {
    clients.delete(s.documentId);
    gone.add(s.documentId);
  });
});

function viaPort(id, frameId, documentId) {
  return new Promise((resolve, reject) => {
    const port = chrome.tabs.connect(id, {frameId, documentId, name:'down'});
    port.onMessage.addListener(response => {
      resolve(response);
      port.disconnect();
    });
    port.onDisconnect.addListener(() => reject(new Error('down disconnect')));
    port.postMessage('down');
  });
}

async function check(s, round) {
  const tabId = s.tab.id;
  const frames = await chrome.webNavigation.getAllFrames({tabId});
  const root = frames.find(f => f.frameId === 0);
  if (root?.documentId !== s.documentId) throw new Error('root');
  const earlier = previous.get(tabId);
  const retired = (earlier || []).filter(f => !frames.some(g => g.documentId === f.documentId));
  if (frames.length !== 5 || frames.some(f => !clients.get(f.documentId)?.report) ||
      (round && (retired.length !== 2 || retired.some(f => !gone.has(f.documentId))))) {
    return {frames:frames.length, clients:clients.size, reports:[...clients.values()].filter(c => c.report).length,
      retired:retired.length, gone:gone.size};
  }
  const samples = [];
  const send = (options, message) => chrome.tabs.sendMessage(tabId, message, options);
  async function reject(options) {
    try { await send(options, 'misrouted'); } catch { return; }
    throw new Error('mismatched recipient');
  }
  const deliveries = [];
  for (const f of frames) {
    const {frameId, documentId} = f;
    const {nonce, sender, report} = clients.get(documentId);
    if (sender.frameId !== frameId || sender.url !== f.url || sender.tab.id !== tabId ||
        sender.tab.url !== root.url || report.primary !== !frameId ||
        report.count !== 1 || report.leak) throw new Error('sender or world');
    const parent = frames.find(p => p.frameId === f.parentFrameId);
    if (frameId && parent?.documentId !== f.parentDocumentId) throw new Error('parent');
    const sibling = frames.find(g => g.url === f.url && g.frameId !== frameId);
    if (frameId && !sibling) throw new Error('missing twin');
    samples.push({frameId, documentId, parent:f.parentFrameId, process:f.processId,
      order:report.order, start:report.start, first:report.first, dom:report.dom, load:report.load,
      saw:report.saw});
    deliveries.push((async () => {
      const answers = await Promise.all([send({frameId}, 'frame'), send({documentId}, 'document'),
        send({frameId, documentId}, 'both'), viaPort(tabId, frameId, documentId)]);
      if (answers.some((r, i) => r?.nonce !== nonce ||
          r.value !== ['frame','document','both','down'][i])) throw new Error('echo');
      if (sibling) await reject({frameId, documentId:sibling.documentId});
    })());
  }
  await Promise.all(deliveries);
  for (const f of retired) await reject({documentId:f.documentId});
  previous.set(tabId, frames);
  return {complete:true, retired:retired.length, samples};
}

chrome.runtime.onMessage.addListener((message, sender, reply) => {
  if (!verified(sender)) return;
  if (!sender.frameId && message.op === 'echo' && clients.get(sender.documentId)?.report) {
    reply(message.value);
    return;
  }
  if (message.op === 'report') {
    const client = clients.get(sender.documentId);
    if (client?.nonce !== message.nonce || client.sender.frameId !== sender.frameId ||
        client.sender.url !== sender.url || client.report) return;
    client.report = message;
    reply(true);
    return;
  }
  if (!sender.frameId && message.op === 'sample') {
    check(sender, message.round).then(reply, e => reply({error:e.message.slice(0, 100)}));
    return true;
  }
});
