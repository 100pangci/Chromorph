const step = location.pathname.split('/').pop();
if (['base', 'arm', 'cold', 'clear', 'enabled'].includes(step)) {
  chrome.runtime.sendMessage(step).then(result => {
    document.documentElement.dataset.rules = JSON.stringify(result);
    document.dispatchEvent(new Event('rules-ready'));
  });
}
