// ==UserScript==
// @name         Phase Nine Parser Order
// @namespace    https://example.org/phase9/
// @version      1
// @match        http://127.0.0.1/chromorph-parser/*
// @run-at       document-start
// @grant        none
// ==/UserScript==
(() => {
  const now = performance.now();
  const state = document.readyState;
  const root = document.documentElement;
  function record() {
    const d = document.documentElement.dataset;
    d.vmAt = String(now);
    d.vmState = state;
    d.vmRoot = String(!!root);
    d.vmRuns = String(Number(d.vmRuns || 0) + 1);
  }
  if (root) record();
  else addEventListener('DOMContentLoaded', record, {once:true});
})();
