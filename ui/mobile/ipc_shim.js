"use strict";
(function () {
  if (window.ipc && typeof window.ipc.postMessage === "function") return;
  window.ipc = {
    postMessage: function (msg) {
      var payload = typeof msg === "string" ? msg : JSON.stringify(msg);
      if (window.__gunwaleIpc && typeof window.__gunwaleIpc.postMessage === "function") {
        window.__gunwaleIpc.postMessage(payload);
      }
    }
  };
})();
