(() => {
  const root = document.documentElement.dataset;
  root.startClock = String(performance.now());
  root.startState = document.readyState;
  globalThis.phaseOwner = chrome.runtime.id;
  globalThis.recordPhase = name => {
    const data = document.documentElement.dataset;
    data.order = (data.order || '') + name + ',';
  };
  recordPhase('isolated-start');
  function worker(sender) {
    const base = chrome.runtime.getURL('');
    return sender?.id === chrome.runtime.id && sender.origin + '/' === base &&
        sender.url === chrome.runtime.getURL('worker.js') && !sender.tab;
  }
  chrome.runtime.onMessage.addListener((msg, sender, reply) => {
    if (msg === 'identify' && worker(sender)) reply('verified');
  });
  chrome.runtime.onConnect.addListener(port => {
    if (port.name !== 'to-tab' || !worker(port.sender)) return port.disconnect();
    port.onMessage.addListener(value => {
      if (value === 'done') port.disconnect();
      else port.postMessage(value + 1);
    });
  });
})();
