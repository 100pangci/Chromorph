(() => {
  const data = document.documentElement.dataset;
  data.order = (data.order || '') + 'main-end,';
  data.pageWorld = String(globalThis.pageOnly === true && !globalThis.phaseOwner &&
    !globalThis.recordPhase && !globalThis.chrome?.runtime?.id &&
    !globalThis.chrome?.runtime?.sendMessage && !globalThis.chrome?.runtime?.connect);
})();
