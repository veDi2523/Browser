"use strict";
(function () {
  function bindReceiver() {
    var bridge = window.__rustyBrowserIpc;
    if (!bridge || bridge.__gwBound) return;
    bridge.__gwBound = true;
    var deliver = function (ev) {
      try {
        var raw = ev && typeof ev === "object" && "data" in ev ? ev.data : ev;
        var msg = typeof raw === "string" ? JSON.parse(raw) : raw;
        if (msg && typeof window.mbReceive === "function") {
          window.mbReceive(msg);
        }
      } catch (_) {}
    };
    if (typeof bridge.addEventListener === "function") {
      bridge.addEventListener("message", deliver);
    } else {
      bridge.onmessage = deliver;
    }
  }

  bindReceiver();
  document.addEventListener("DOMContentLoaded", bindReceiver);

  if (!window.ipc || typeof window.ipc.postMessage !== "function") {
    window.ipc = {
      postMessage: function (msg) {
        bindReceiver();
        var payload = typeof msg === "string" ? msg : JSON.stringify(msg);
        if (window.__rustyBrowserIpc && typeof window.__rustyBrowserIpc.postMessage === "function") {
          window.__rustyBrowserIpc.postMessage(payload);
        }
      }
    };
  }
})();
