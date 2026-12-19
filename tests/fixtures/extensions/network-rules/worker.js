const dnr = chrome.declarativeNetRequest;
function change(id, group, enable) {
  return {removeRuleIds: [id], addRules: enable ? [{
    id, priority: 1, action: {type: 'block'},
    condition: {urlFilter: '|http://127.0.0.1:*/chromorph-dnr/*/' + group + '|',
                resourceTypes: ['xmlhttprequest']},
  }] : []};
}
chrome.runtime.onMessage.addListener((step, sender, reply) => {
  if (sender.id !== chrome.runtime.id || sender.frameId !== 0 ||
      !sender.url?.startsWith('http://127.0.0.1:') || !sender.documentId ||
      !['base', 'arm', 'cold', 'clear', 'enabled'].includes(step)) return;
  (async () => {
    if (step === 'arm' || step === 'clear') {
      await dnr.updateDynamicRules(change(3, 'dynamic', step === 'arm'));
      await dnr.updateSessionRules(change(4, 'session', step === 'arm'));
    }
    const dynamic = await dnr.getDynamicRules();
    const session = await dnr.getSessionRules();
    reply({dynamic: dynamic.map(r => r.id), session: session.map(r => r.id),
           enabled: await dnr.getEnabledRulesets()});
  })().catch(e => reply({error: e.name}));
  return true;
});
