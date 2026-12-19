const statusLine = document.getElementById('status');
const button = document.getElementById('check');
const id = 'policy-check';

async function checkPolicy() {
  button.disabled = true;
  try {
    const tab = await chrome.tabs.getCurrent();
    if (!Number.isInteger(tab?.id) || tab.incognito || !tab.active) {
      throw new Error('no active tab');
    }
    if (!chrome.userScripts) {
      statusLine.textContent = 'User scripts unavailable';
      return;
    }
    const ids = [id];
    const scripts = await chrome.userScripts.getScripts({ids});
    if (scripts.length) throw new Error('unexpected old registration');
    await chrome.userScripts.register([{
      id, matches: ['http://127.0.0.1/chromorph-phase9/*'],
      js: [{code: "document.documentElement.dataset.policyCheck = 'ran'"}],
      world: 'USER_SCRIPT',
    }]);
    try {
      const registered = await chrome.userScripts.getScripts({ids});
      if (registered.length !== 1 || registered[0].id !== id ||
          registered[0].world !== 'USER_SCRIPT') throw new Error('wrong registration');
    } finally {
      await chrome.userScripts.unregister({ids});
    }
    if ((await chrome.userScripts.getScripts({ids})).length) throw new Error('still registered');
    statusLine.textContent = 'User script registered and removed';
  } catch (e) {
    statusLine.textContent = 'Policy check failed ' + e.name;
  } finally {
    button.disabled = false;
  }
}

button.onclick = checkPolicy;
checkPolicy();
