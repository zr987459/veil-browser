"use strict";

const NATIVE_APP = "veilProxyRouter";

let port = null;
let reconnectTimer = null;
let containerProxies = Object.create(null);
let contextAliases = Object.create(null);
let cookieStoreToContext = Object.create(null);
let tabIdToContext = Object.create(null);
let activeContextId = "veil_default";
let expectedContextId = null;

function isLoopbackRequest(details) {
  if (!details || !details.url) return false;
  try {
    const parsed = new URL(details.url);
    const host = (parsed.hostname || "").toLowerCase();
    return host === "127.0.0.1" || host === "localhost" || host === "::1" || host === "[::1]";
  } catch (e) {
    return false;
  }
}

function normalizeProxySpec(raw) {
  if (!raw || typeof raw !== "object") {
    return { type: "direct" };
  }
  const type = String(raw.type || "direct").toLowerCase();
  if (type === "direct" || !raw.host || !raw.port) {
    return { type: "direct" };
  }
  const portNum = Number(raw.port);
  if (!Number.isFinite(portNum) || portNum <= 0 || portNum > 65535) {
    return { type: "direct" };
  }

  if (type === "socks" || type === "socks5") {
    const res = {
      type: "socks",
      host: String(raw.host),
      port: portNum,
      proxyDNS: raw.proxyDNS !== false
    };
    if (raw.username) {
      res.username = String(raw.username);
    }
    if (raw.password) {
      res.password = String(raw.password);
    }
    return res;
  }

  if (type === "http" || type === "https") {
    return {
      type: type,
      host: String(raw.host),
      port: portNum,
      username: raw.username ? String(raw.username) : "",
      password: raw.password ? String(raw.password) : ""
    };
  }

  return { type: "direct" };
}

function getRawSpecForContext(ctxId) {
  if (!ctxId) return null;
  if (containerProxies[ctxId]) return containerProxies[ctxId];
  const alias = contextAliases[ctxId];
  if (alias && containerProxies[alias]) return containerProxies[alias];
  return null;
}

function resolveRawSpec(details) {
  const storeId = details && details.cookieStoreId ? String(details.cookieStoreId) : "";
  if (storeId) {
    const directHit = getRawSpecForContext(storeId);
    if (directHit) return directHit;

    const mapped = cookieStoreToContext[storeId];
    if (mapped) {
      const hit = getRawSpecForContext(mapped);
      if (hit) return hit;
    }
  }

  const tabId = details && typeof details.tabId === "number" ? details.tabId : -1;
  if (tabId >= 0 && tabIdToContext[tabId]) {
    const hit = getRawSpecForContext(tabIdToContext[tabId]);
    if (hit) return hit;
  }

  if (storeId === "firefox-default") {
    const defHit = getRawSpecForContext("veil_default");
    if (defHit) return defHit;
  }

  if (!storeId && activeContextId) {
    const activeHit = getRawSpecForContext(activeContextId);
    if (activeHit) return activeHit;
  }

  return null;
}

function toFirefoxProxyResponse(raw) {
  const spec = normalizeProxySpec(raw);
  if (spec.type === "http" || spec.type === "https") {
    return {
      type: spec.type,
      host: spec.host,
      port: spec.port
    };
  }
  return spec;
}

function handleMessage(msg) {
  if (!msg || typeof msg !== "object") return;
  if (msg.type === "syncRoutes") {
    if (msg.containerProxies && typeof msg.containerProxies === "object") {
      containerProxies = Object.assign(Object.create(null), msg.containerProxies);
    }
    if (msg.contextAliases && typeof msg.contextAliases === "object") {
      contextAliases = Object.assign(Object.create(null), msg.contextAliases);
    }
    if (typeof msg.activeContextId === "string" && msg.activeContextId) {
      activeContextId = msg.activeContextId;
    }
    if (typeof msg.expectedContextId === "string" && msg.expectedContextId) {
      expectedContextId = msg.expectedContextId;
    }
  } else if (msg.type === "expectSession") {
    if (typeof msg.contextId === "string" && msg.contextId) {
      expectedContextId = msg.contextId;
    }
  }
}

function connectNativePort() {
  if (reconnectTimer) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
  try {
    port = browser.runtime.connectNative(NATIVE_APP);
    port.onMessage.addListener(handleMessage);
    port.onDisconnect.addListener(() => {
      port = null;
      reconnectTimer = setTimeout(connectNativePort, 1500);
    });
    port.postMessage({ type: "ready" });
  } catch (err) {
    port = null;
    reconnectTimer = setTimeout(connectNativePort, 2000);
  }
}

if (browser.tabs && browser.tabs.onCreated) {
  browser.tabs.onCreated.addListener((tab) => {
    if (!tab) return;
    if (expectedContextId) {
      tabIdToContext[tab.id] = expectedContextId;
      if (tab.cookieStoreId && tab.cookieStoreId.startsWith("firefox-container-") && !cookieStoreToContext[tab.cookieStoreId]) {
        cookieStoreToContext[tab.cookieStoreId] = expectedContextId;
      }
      expectedContextId = null;
    } else if (tab.cookieStoreId === "firefox-default") {
      tabIdToContext[tab.id] = "veil_default";
    }
  });
}

if (browser.tabs && browser.tabs.onRemoved) {
  browser.tabs.onRemoved.addListener((tabId) => {
    delete tabIdToContext[tabId];
  });
}

if (browser.proxy && browser.proxy.onRequest) {
  browser.proxy.onRequest.addListener(
    (details) => {
      try {
        if (isLoopbackRequest(details)) {
          return { type: "direct" };
        }
        const raw = resolveRawSpec(details);
        return toFirefoxProxyResponse(raw);
      } catch (e) {
        return { type: "direct" };
      }
    },
    { urls: ["<all_urls>"] }
  );
}

if (browser.webRequest && browser.webRequest.onAuthRequired) {
  browser.webRequest.onAuthRequired.addListener(
    (details) => {
      if (!details || !details.isProxy) return {};
      const raw = resolveRawSpec(details);
      const spec = normalizeProxySpec(raw);
      if (spec.username || spec.password) {
        return {
          authCredentials: {
            username: spec.username || "",
            password: spec.password || ""
          }
        };
      }
      return {};
    },
    { urls: ["<all_urls>"] },
    ["blocking"]
  );
}

connectNativePort();
