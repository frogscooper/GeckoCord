/*
 * GeckoCord privacy background script.
 * Blocks Discord's analytics/science endpoints when enabled via Settings.
 */
(() => {
  "use strict";

  let blockTelemetry = true;

  browser.runtime.onMessage.addListener((msg) => {
    if (msg && msg.type === "setBlockTelemetry" && typeof msg.enabled === "boolean") {
      blockTelemetry = msg.enabled;
    }
  });

  if (browser.webRequest && browser.webRequest.onBeforeRequest) {
    browser.webRequest.onBeforeRequest.addListener(
      () => (blockTelemetry ? { cancel: true } : {}),
      {
        urls: [
          "https://discord.com/api/*/science*",
          "https://*.discord.com/api/*/science*",
          "https://discord.com/api/science*",
          "https://*.discord.com/api/science*",
        ],
      },
      ["blocking"]
    );
  }
})();
