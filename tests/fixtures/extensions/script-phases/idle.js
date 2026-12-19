recordPhase('isolated-idle');
(() => {
  const data = document.documentElement.dataset;
  const command = location.pathname.split('/').pop();
  function pingWorker(reply) {
    return new Promise((resolve, reject) => {
      const port = chrome.runtime.connect({name: 'to-worker'});
      let count = 0;
      port.onMessage.addListener(answer => {
        if (answer.doc !== reply.doc || answer.tab !== reply.tab ||
            answer.value !== ++count) return reject(new Error('wrong sender or sequence'));
        port.postMessage(count === 2 ? 'done' : count);
      });
      port.onDisconnect.addListener(() => {
        if (chrome.runtime.lastError || count !== 2) reject(new Error('early disconnect'));
        else resolve(count);
      });
      port.postMessage(0);
    });
  }
  chrome.runtime.sendMessage({command}).then(async reply => {
    if (reply?.doc) reply.toWorker = await pingWorker(reply);
    if (['read', 'oopif', 'oopif-entry'].includes(command) && reply?.frames?.nested) {
      await new Promise(resolve => {
        document.addEventListener('child-reloaded', resolve, {once: true});
        document.dispatchEvent(new Event('refresh-child'));
      });
      reply.refresh = await chrome.runtime.sendMessage({command: 'child-reloaded'});
    }
    data.result = JSON.stringify(reply);
  }).catch(() => { data.result = '{"failure":"channel"}'; });
})();
