// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
// These tests exercise the wire adapter, not the browser's permission or port
// implementation. End-to-end evidence comes from the Android package trial.
'use strict';
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const source = fs.readFileSync(path.join(__dirname,
    '../loader/lsposed/src/main/assets/engine/content-transport.js'), 'utf8');

function isolated(id, tabPorts = false, user = false, child = false) {
  const listeners = {};
  const world = vm.createContext({
    addEventListener(type, fn) { listeners[type] = fn; },
  });
  vm.runInContext(child ? 'self = globalThis; top = {}' : 'self = top = globalThis', world);
  const bind = vm.runInContext(source, world);
  assert.throws(() => bind(id, '', 'bad', tabPorts, user, !child), /Invalid content world/);
  assert.equal(bind(id, 'chrome-extension://' + id + '/', 'testEndpoint', tabPorts, user, child), true);
  assert.throws(() => bind(id, '', 'second', tabPorts, user, child), /Invalid content world/);
  return {world, runtime: world.chrome.runtime,
          close: (persisted = false) => listeners.pagehide({persisted, isTrusted: true}),
          show: (isTrusted = true) => listeners.pageshow({persisted: true, isTrusted}),
          tick: events => JSON.parse(JSON.stringify(world.testEndpoint(events || [])))};
}

async function test() {
  const cached = isolated('restored', true);
  const old = cached.runtime.connect({name: 'old'});
  let retired = 0;
  old.onDisconnect.addListener(() => retired++);
  cached.runtime.onMessage.addListener(() => {});
  const waiting = cached.runtime.sendMessage('going away');
  cached.close(true);
  await assert.rejects(waiting, /unloaded/);
  assert.equal(retired, 1);
  cached.show(false);
  assert.equal(cached.runtime.id, undefined);
  cached.show();
  assert.deepEqual(cached.tick(), []);
  assert.equal(cached.runtime.id, 'restored');
  assert.equal(cached.runtime.onMessage.hasListeners(), true);
  assert.throws(() => old.postMessage('stale'), /disconnected/);
  cached.close();
  cached.show();
  assert.equal(cached.runtime.id, undefined);
  const a = isolated('a'), b = isolated('b');
  assert.equal(a.runtime.id, 'a');
  const user = isolated('a', true, true);
  assert.equal(user.runtime.id, 'a');
  assert.equal(user.runtime.getURL, undefined);
  assert.equal(a.runtime.getURL('test'), 'chrome-extension://a/test');
  const add = user.runtime.onMessage.addListener;
  user.runtime.onMessage.addListener = new Proxy(add, {});
  user.runtime.onMessage.addListener(() => {});
  assert.equal(user.runtime.onMessage.hasListeners(), true);
  assert.equal(a.runtime.onMessage.hasListeners(), false);
  user.close();
  assert.equal(b.runtime.id, 'b');
  assert.equal(a.runtime.onConnect, undefined);
  const tab = isolated('c', true);
  const sender = {id: 'c', origin: 'chrome-extension://c', url: 'chrome-extension://c/w.js'};
  const incoming = {op: 'incoming', id: 'R1', data: 'dialog', sender};
  assert.throws(() => b.tick([incoming]), /Invalid tab sender/);
  for (const bad of [undefined, {...sender, id: 'a'}, {...sender, origin: 'null'},
                     {...sender, url: 'chrome-extension://ca/w.js'}]) {
    assert.throws(() => tab.tick([{...incoming, sender: bad}]), /Invalid tab sender/);
  }
  assert.throws(() => tab.tick([{...incoming, id: 's1'}]), /Invalid tab sender/);
  assert.equal(tab.tick([incoming])[0].op, 'unhandled');
  let remote, disconnected = 0;
  tab.runtime.onConnect.addListener(() => { throw new Error('listener failure'); });
  tab.runtime.onConnect.addListener(p => {
    remote = p;
    p.onMessage.addListener(n => p.postMessage(n + 1));
    p.onDisconnect.addListener(() => { disconnected++; });
  });
  assert.deepEqual(tab.tick([incoming, {op: 'message', id: 'R1', data: '5'}]),
                   [{op: 'post', id: 'R1', data: '6'}]);
  assert.equal(remote.name, 'dialog');
  assert.equal(remote.sender.url, sender.url);
  assert.throws(() => tab.tick([incoming]), /Invalid tab sender/);
  const end = {op: 'disconnect', id: 'R1', data: ''};
  tab.tick([end, end]);
  assert.equal(disconnected, 1);
  assert.throws(() => remote.postMessage(1), /disconnected/);
  tab.runtime.onMessage.addListener((_, from, reply) => reply(from.url));
  assert.equal(tab.tick([{op: 'request', id: 'R2', data: '0', sender}])[0].data,
               JSON.stringify(sender.url));
  tab.close();
  assert.equal(tab.tick([incoming]), null);
  const sub = {self: {}, top: {}};
  const child = isolated('a', true, false, true);
  assert.equal(child.runtime.id, 'a');
  child.close();
  assert.equal(child.runtime.id, undefined);
  assert.equal(a.runtime.id, 'a');
  assert.throws(() => vm.runInNewContext(source, sub)('x', '', 'y'), /Invalid/);
  assert.throws(() => a.runtime.sendMessage('b', {hello: 1}), /same-extension/);
  const pending = a.runtime.sendMessage({hello: 7});
  const [out] = a.tick();
  assert.equal(out.op, 'send');
  assert.equal(out.data, '{"hello":7}');
  assert.deepEqual(b.tick(), []);
  assert.deepEqual(a.tick([{id: out.id, op: 'answer', data: '"ok"'}]),
                   [{op: 'close', id: out.id, data: ''}]);
  assert.equal(await pending, 'ok');
  let error;
  a.runtime.sendMessage('a', null, () => { error = a.runtime.lastError.message; });
  a.tick([{id: a.tick()[0].id, op: 'disconnect', data: 'gone'}]);
  await Promise.resolve();
  assert.equal(error, 'gone');
  assert.equal(a.runtime.lastError, undefined);

  const request = {id: 'peer1', op: 'request', data: '{"n":42}'};
  assert.equal(b.tick([request])[0].op, 'close');
  a.runtime.onMessage.addListener((msg, sender, respond) => {
    respond([sender.id, msg.n]);
    respond('second reply');
  });
  assert.deepEqual(a.tick([request]), [{op: 'reply', id: 'peer1', data: '["a",42]'}]);
  vm.runInContext('chrome.runtime.onMessage.addListener(async ({n}) => n + 1)', b.world);
  assert.deepEqual(b.tick([request]), []);
  await Promise.resolve();
  assert.equal(b.tick()[0].data, '43');

  const port = b.runtime.connect({name: 'stream'});
  const [start] = b.tick();
  assert.equal(start.op, 'connect');
  port.postMessage(true);
  assert.equal(b.tick()[0].id, start.id);
  let message, closed;
  port.onMessage.addListener(data => { message = data; });
  port.onDisconnect.addListener(() => { closed = true; });
  b.tick([{op: 'message', id: start.id, data: '9'},
          {op: 'disconnect', id: start.id, data: ''}]);
  assert.equal(message, 9);
  assert.equal(closed, true);
  assert.throws(() => port.postMessage(null), /disconnected/);
  await assert.rejects(b.runtime.sendMessage('x'.repeat(49153)), /budget/);
  const late = a.runtime.sendMessage('pending');
  a.close();
  await assert.rejects(late, /unloaded/);
  assert.equal(a.tick([request]), null);
  assert.equal(a.runtime.id, undefined);
  assert.equal(b.runtime.id, 'b');
  console.log('OK');
}
test().catch(e => { console.error(e); process.exitCode = 1; });
