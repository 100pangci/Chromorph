(() => {
  globalThis.phaseOwner = chrome.runtime.id;
  globalThis.recordPhase = name => {
    const data = document.documentElement.dataset;
    data.order = (data.order || '') + name + ',';
  };
  recordPhase('isolated-start');
})();
