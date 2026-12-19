// ==UserScript==
// @name         Phase Nine Network Input
// @namespace    https://example.org/phase9/
// @version      1
// @match        https://example.com/*
// @run-at       document-end
// @grant        none
// ==/UserScript==
(function(){
if (window !== top || !/^\?chromorph-net=[a-f0-9]{32}$/.test(location.search)) return;
const button = document.createElement("button");
button.id = "phase9-request";
button.textContent = "Request three resources";
button.onclick = async e => {
  if (!e.isTrusted || button.disabled) return;
  button.disabled = true;
  for (const url of [
    "https://static.cloudflareinsights.com/beacon.min.js",
    "https://www.google-analytics.com/analytics.js",
    "https://example.com/?control"
  ]) {
    try {
      await fetch(url, {cache:"no-store",credentials:"omit",referrerPolicy:"no-referrer"});
    } catch {}
  }
  button.textContent = "Done";
};
document.body.prepend(button);
})();
