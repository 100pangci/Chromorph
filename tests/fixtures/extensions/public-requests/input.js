// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

(() => {
  const token = /^\?chromorph-net=([a-f0-9]{32})$/.exec(location.search)?.[1];
  if (!token || self !== top) return;
  const button = document.createElement('button');
  button.id = 'phase9-request';
  button.textContent = 'Request test resources';
  button.onclick = async event => {
    if (!event.isTrusted || button.disabled) return;
    button.disabled = true;
    for (const name of ['control', 'dynamic', 'session', 'allow', 'beacon']) {
      const url = name === 'beacon'
        ? 'https://static.cloudflareinsights.com/beacon.min.js?p9=' + token
        : 'https://example.com/?p9-' + name + '=' + token;
      if (name === 'session') {
        try { await fetch(url, {cache: 'no-store', credentials: 'omit'}); } catch {}
      } else {
        await new Promise(done => {
          const request = new XMLHttpRequest();
          request.open('GET', url, true);
          request.onloadend = done;
          request.timeout = 10000;
          request.send();
        });
      }
    }
    button.textContent = 'Requests complete';
  };
  document.body.prepend(button);
})();
