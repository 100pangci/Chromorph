document.getElementById('open').onclick = async () => {
  try {
    await chrome.runtime.openOptionsPage();
  } catch {
    document.body.textContent = 'Options unavailable';
  }
};
