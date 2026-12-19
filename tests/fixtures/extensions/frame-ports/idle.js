marks.order += 'idle,';
const rt = chrome.runtime;
const nonce = globalThis.frameNonce;
const echo = value => ({value, nonce});
rt.onMessage.addListener((message, sender, reply) => {
  if (sender.id === rt.id && sender.origin === 'chrome-extension://' + rt.id) reply(echo(message));
});
rt.onConnect.addListener(port => {
  if (port.name !== 'down' || port.sender.id !== rt.id) return port.disconnect();
  port.onMessage.addListener(message => port.postMessage(echo(message)));
});
const port = rt.connect({name:'up'});
port.postMessage(nonce);
port.onMessage.addListener(async message => {
  if (message !== nonce) return;
  const result = await rt.sendMessage({op:'report', nonce, primary:!!globalThis.primaryOnly,
    count:+marks.count, order:marks.order, start:+marks.start, first:+marks.first,
    dom:+marks.dom, load:+marks.load, saw:marks.saw === 'true', leak:marks.leak !== 'false'});
  if (self !== top || !result) return;
  for (let round = 0; round < 2; round++) {
    for (;;) {
      const sample = await rt.sendMessage({op:'sample', round});
      marks.progress = JSON.stringify(sample);
      if (sample.error) return;
      if (sample.complete) {
        marks['round' + round] = JSON.stringify(sample);
        break;
      }
      await new Promise(resolve => setTimeout(resolve, 250));
    }
    if (!round) document.dispatchEvent(new Event('refresh-child'));
  }
  if (!location.pathname.endsWith('/cost')) return;
  const latency = [];
  for (let i = 0; i < 12; ++i) {
    const before = performance.now();
    if (await rt.sendMessage({op:'echo', value:i}) !== i) throw new Error('echo');
    latency.push(performance.now() - before);
  }
  marks.latency = JSON.stringify(latency);
});
