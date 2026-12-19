// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

const api = chrome.declarativeNetRequest;
const button = document.querySelector('button');
function rule(id, name, type) {
  return {id, priority: 2, action: {type},
          condition: {urlFilter: '|https://example.com/?p9-' + name + '=',
                      resourceTypes: ['xmlhttprequest']}};
}

async function read() {
  const ids = rows => rows.map(r => r.id).sort().join(',');
  const current = [ids(await api.getDynamicRules()), ids(await api.getSessionRules())].join('/');
  const states = {'/': 'Install request rules', '2,3/4': 'Request rules active',
                  '2,3/': 'Remove persisted rules'};
  if (!states[current]) throw new Error('Unexpected rules');
  button.textContent = states[current];
  button.disabled = current === '2,3/4';
  button.onclick = async event => {
    if (!event.isTrusted || button.disabled) return;
    button.disabled = true;
    if (current === '/') {
      await api.updateDynamicRules({addRules: [rule(2, 'dynamic', 'block'), rule(3, 'allow', 'allow')]});
      await api.updateSessionRules({addRules: [rule(4, 'session', 'block')]});
    } else if (current === '2,3/') {
      await api.updateDynamicRules({removeRuleIds: [2, 3]});
    }
    await read();
  };
}
read();
