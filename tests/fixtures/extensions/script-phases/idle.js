recordPhase('isolated-idle');
(() => {
  const data = document.documentElement.dataset;
  const command = location.pathname.split('/').pop();
  chrome.runtime.sendMessage({command}).then(async reply => {
    if (command === 'read' && reply?.frames?.nested) {
      await new Promise(resolve => {
        document.addEventListener('child-reloaded', resolve, {once: true});
        document.dispatchEvent(new Event('refresh-child'));
      });
      reply.refresh = await chrome.runtime.sendMessage({command: 'child-reloaded'});
    }
    data.result = JSON.stringify(reply);
  }).catch(() => { data.result = '{"failure":"channel"}'; });
})();
