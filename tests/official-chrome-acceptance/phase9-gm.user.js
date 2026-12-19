// ==UserScript==
// @name         Phase Nine Probe
// @namespace    https://example.org/phase9/
// @version      3
// @match        http://127.0.0.1/chromorph-phase9/*
// @exclude      http://127.0.0.1:*/chromorph-phase9/*/excluded
// @run-at       document-end
// @grant        GM_getValue
// @grant        GM_setValue
// @grant        GM_xmlhttpRequest
// @connect      127.0.0.1
// @connect      example.com
// ==/UserScript==
(function(){
const d = document.documentElement.dataset;
d.runs = String(1 + Number(d.runs || 0));
d.gm = typeof GM_getValue + "/" + typeof GM_setValue + "/" + typeof GM_xmlhttpRequest;
d.before = String(GM_getValue("visits", 0));
GM_setValue("visits", 1 + Number(d.before));
d.after = String(GM_getValue("visits", -1));
d.order += "vm,";
const url = d.requestUrl || "";
if (/^https:\/\/example\.com\/\?gm=[a-f0-9]{32}$/.test(url) ||
    /^http:\/\/127\.0\.0\.1:\d{4,5}\/[a-f0-9]{32}\/request$/.test(url)) {
  GM_xmlhttpRequest({method:"GET",url,
    onload:r=>{d.reply=r.status + "/" + r.responseText},
    onerror:()=>{d.reply="error"}});
}
})();
