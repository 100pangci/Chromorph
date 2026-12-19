// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later
//
// Wire adapter installed only in the new private execution context. No DOM
// events, page-world objects, JS interfaces, or extension-supplied identity.
// MessageService in the independent runtime opens and closes the actual ports.
((id, root, endpoint, tabPorts, user, child) => {
  'use strict';
  if (typeof child !== 'boolean' || (self !== top) !== child ||
      globalThis[endpoint] || globalThis.chrome?.runtime?.id)
    throw new Error('Invalid content world');
  const queue = [];
  const promises = new Map();
  const ports = new Map();
  const listeners = new Set();
  const connections = new Set();
  const stringify = JSON.stringify.bind(JSON);
  const parse = JSON.parse.bind(JSON);
  let sequence = 0;
  let live = true;
  const emit = (op, key, data = '') => {
    if (!live || queue.length >= 32 || data.length > 49152)
      throw new Error('Content port unavailable or over budget');
    queue.push({op, id: key, data});
  };
  const event = set => ({
    addListener(fn) {
      if (typeof fn !== 'function') throw new TypeError('Expected a listener');
      set.add(fn);
    },
    removeListener: fn => set.delete(fn),
    hasListener: fn => set.has(fn),
    hasListeners: () => set.size > 0,
  });
  const runtime = {
    get id() { return live ? id : undefined; },
    getURL(path) {
      return root + String(path).replace(/^\/+/, '');
    },
    onMessage: event(listeners),
    sendMessage(...args) {
      const cb = typeof args.at(-1) === 'function' && args.pop();
      if (args.length > 1 && args[0] === id) args.shift();
      if (args.length !== 1) throw new TypeError('Only same-extension JSON messages are supported');
      const key = 's' + ++sequence;
      const result = new Promise((resolve, reject) => {
        emit('send', key, stringify(args[0] ?? null));
        promises.set(key, {resolve, reject});
      });
      if (!cb) return result;
      result.then(cb, error => {
        runtime.lastError = {message: error.message};
        try { cb(); } finally { delete runtime.lastError; }
      });
    },
    connect(options = {}) {
      if (typeof options !== 'object' || !options)
        throw new TypeError('Only same-extension connections are supported');
      const key = 's' + ++sequence;
      const name = String(options.name ?? '');
      emit('connect', key, name);
      return makePort(key, name);
    },
  };
  if (user) delete runtime.getURL;
  if (tabPorts) runtime.onConnect = event(connections);

  function makePort(key, name, sender) {
    const messages = new Set(), disconnect = new Set();
    const port = {
      name, onMessage: event(messages), onDisconnect: event(disconnect),
      postMessage(message) {
        if (!live || ports.get(key)?.port !== port) throw new Error('Port is disconnected');
        emit('post', key, stringify(message ?? null));
      },
      disconnect() {
        if (live && ports.get(key)?.port === port && ports.delete(key)) emit('close', key);
      },
    };
    if (sender) port.sender = sender;
    ports.set(key, {messages, disconnect, port});
    return port;
  }

  function notify(listeners, ...args) {
    for (const listener of [...listeners]) {
      try { listener(...args); } catch { /* Continue dispatch to other listeners. */ }
    }
  }

  function dispatch(key, data, sender) {
    if (tabPorts && !listeners.size) return emit('unhandled', key);
    let done = false, pending = false;
    const respond = value => {
      if (!done && live) {
        emit('reply', key, stringify(value ?? null));
        done = true;
      }
    };
    for (const listener of [...listeners]) {
      try {
        const result = listener(parse(data), {...sender}, respond);
        if (result === true) pending = true;
        if (result instanceof Promise) {
          pending = true;
          result.then(respond, () => { if (!done && live) emit('close', key); });
        }
      } catch {
        // A broken listener must not starve the next listener.
      }
    }
    if (!pending && !done) emit('close', key);
  }

  function exchange(batch) {
    if (!live) return null;
    for (const {op, id: key, data, sender} of batch) {
      if ((op === 'incoming' || (tabPorts && op === 'request')) &&
          (!tabPorts || !sender || sender.id !== id || sender.origin + '/' !== root ||
           typeof sender.url !== 'string' || !sender.url.startsWith(root) ||
           key.startsWith('s') || ports.has(key))) {
        throw new Error('Invalid tab sender');
      }
      if (op === 'request') {
        dispatch(key, data, tabPorts ? sender : {id});
      } else if (op === 'incoming') {
        if (!connections.size) emit('unhandled', key);
        else notify(connections, makePort(key, data, sender));
      } else if (op === 'answer' || op === 'disconnect') {
        const promise = promises.get(key);
        if (promise) {
          promises.delete(key);
          if (op === 'answer') {
            promise.resolve(parse(data));
            emit('close', key);
          } else if (data) promise.reject(new Error(data));
          else promise.resolve();
        }
        const channel = ports.get(key);
        if (channel && op === 'disconnect') {
          ports.delete(key);
          if (data) runtime.lastError = {message: data};
          try { notify(channel.disconnect, channel.port); }
          finally { if (data) delete runtime.lastError; }
        }
      } else if (op === 'message') {
        const channel = ports.get(key);
        if (channel) notify(channel.messages, parse(data), channel.port);
      }
    }
    return queue.splice(0);
  }

  if (!globalThis.chrome) Object.defineProperty(globalThis, 'chrome', {value: {}});
  Object.defineProperty(chrome, 'runtime', {value: runtime});
  Object.defineProperty(globalThis, endpoint, {value: exchange});
  let frozen = false;
  addEventListener('pagehide', event => {
    if (!event.isTrusted) return;
    frozen = event.persisted && !child && !user;
    live = false;
    for (const p of promises.values()) p.reject(new Error('Document unloaded'));
    for (const channel of ports.values())
      notify(channel.disconnect, channel.port);
    queue.length = 0;
    promises.clear();
    ports.clear();
    if (!frozen) {
      listeners.clear();
      connections.clear();
    }
  }, true);
  addEventListener('pageshow', event => {
    if (!event.isTrusted || !event.persisted || !frozen) return;
    frozen = false;
    // Delivery still needs a fresh authenticated document lease. No old
    // port, callback, or message batch crosses the freeze.
    live = true;
  }, true);
  return true;
})
