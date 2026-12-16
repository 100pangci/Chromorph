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

function isolated(id) {
  const listeners = {};
  const world = vm.createContext({
    addEventListener(type, fn) { listeners[type] = fn; },
  });
  vm.runInContext('self = top = globalThis', world);
  const bind = vm.runInContext(source, world);
  assert.equal(bind(id, 'chrome-extension://' + id + '/', 'testEndpoint'), true);
  assert.throws(() => bind(id, '', 'second'), /Invalid content world/);
  return {world, runtime: world.chrome.runtime, close: listeners.pagehide,
          tick: events => JSON.parse(JSON.stringify(world.testEndpoint(events || [])))};
}

async function test() {
  const a = isolated('a'), b = isolated('b');
  assert.equal(a.runtime.id, 'a');
  assert.equal(b.runtime.id, 'b');
  const sub = {self: {}, top: {}};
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
