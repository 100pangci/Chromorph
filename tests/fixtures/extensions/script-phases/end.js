recordPhase('isolated-end');
document.documentElement.dataset.privateWorld = String(
  globalThis.phaseOwner === chrome.runtime.id && !globalThis.pageOnly);
