recordPhase('isolated-idle');
(() => {
  const data = document.documentElement.dataset;
  const command = location.pathname.split('/').pop();
  chrome.runtime.sendMessage({command}).then(reply => {
    data.result = JSON.stringify(reply);
  }, () => { data.result = '{"failure":"channel"}'; });
})();
