"use strict";

const NATIVE_APP = "veilProxyRouter";

let port = null;
let reconnectTimer = null;
let containerProxies = Object.create(null);
let contextAliases = Object.create(null);
let cookieStoreToContext = Object.create(null);
let contextToCookieStore = Object.create(null);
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

function bindContextCookieStore(contextId, storeId) {
  if (!contextId || !storeId) return;
  cookieStoreToContext[storeId] = contextId;
  contextToCookieStore[contextId] = storeId;
}

function resolveCookieStoreId(contextId) {
  if (!contextId || contextId === "veil_default") {
    return "firefox-default";
  }
  if (contextToCookieStore[contextId]) {
    return contextToCookieStore[contextId];
  }
  for (const sid of Object.keys(cookieStoreToContext)) {
    if (cookieStoreToContext[sid] === contextId) {
      contextToCookieStore[contextId] = sid;
      return sid;
    }
  }
  return null;
}

function cleanDomainName(domain) {
  if (!domain) return "";
  return String(domain).trim().replace(/^\.+/, "").replace(/\.+$/, "").toLowerCase();
}

function cookieDomainMatches(cookieDomain, targetDomain) {
  const target = cleanDomainName(targetDomain);
  if (!target) return true;
  const cd = cleanDomainName(cookieDomain);
  if (!cd) return false;
  return cd === target || cd.endsWith("." + target) || target.endsWith("." + cd);
}

function normalizeSameSite(raw) {
  if (!raw) return undefined;
  const s = String(raw).trim().toLowerCase();
  if (s === "no_restriction" || s === "none") return "no_restriction";
  if (s === "lax") return "lax";
  if (s === "strict") return "strict";
  if (s === "unspecified") return "unspecified";
  return undefined;
}

async function handleCookiesExport(msg) {
  const reqId = msg.reqId || "";
  const contextId = msg.contextId || "veil_default";
  const targetDomain = msg.domain || "";
  try {
    if (!browser.cookies || !browser.cookies.getAll) {
      throw new Error("browser.cookies API unavailable");
    }
    const storeId = resolveCookieStoreId(contextId);
    if (!storeId) {
      return { type: "cookieResult", reqId, ok: true, cookies: [] };
    }
    const all = await browser.cookies.getAll({ storeId });
    const filtered = [];
    for (const c of all) {
      if (!c || !c.name) continue;
      if (targetDomain && !cookieDomainMatches(c.domain, targetDomain)) continue;
      filtered.push({
        name: c.name,
        value: c.value || "",
        domain: c.domain || "",
        path: c.path || "/",
        secure: !!c.secure,
        httpOnly: !!c.httpOnly,
        sameSite: c.sameSite || "unspecified",
        expirationDate: typeof c.expirationDate === "number" ? c.expirationDate : 0,
        hostOnly: !!c.hostOnly,
        session: !!c.session
      });
    }
    return { type: "cookieResult", reqId, ok: true, cookies: filtered };
  } catch (err) {
    return { type: "cookieResult", reqId, ok: false, error: String(err && err.message ? err.message : err) };
  }
}

async function handleCookiesImport(msg) {
  const reqId = msg.reqId || "";
  const contextId = msg.contextId || "veil_default";
  const fallbackUrl = msg.url || "";
  const cookies = Array.isArray(msg.cookies) ? msg.cookies : [];
  try {
    if (!browser.cookies || !browser.cookies.set) {
      throw new Error("browser.cookies API unavailable");
    }
    const storeId = resolveCookieStoreId(contextId);
    if (!storeId) {
      throw new Error("Container session not initialized yet; open a web page in this container first");
    }
    let importedCount = 0;
    for (const item of cookies) {
      if (!item || !item.name) continue;
      const rawDom = item.domain ? String(item.domain).trim() : "";
      const cleanHost = cleanDomainName(rawDom) || cleanDomainName(msg.domain || "");
      let targetUrl = fallbackUrl;
      if (cleanHost) {
        const scheme = item.secure ? "https://" : "http://";
        const path = item.path && String(item.path).startsWith("/") ? String(item.path) : "/";
        targetUrl = scheme + cleanHost + path;
      }
      if (!targetUrl || (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://"))) {
        continue;
      }
      const details = {
        url: targetUrl,
        name: String(item.name),
        value: item.value != null ? String(item.value) : "",
        path: item.path ? String(item.path) : "/",
        secure: !!item.secure,
        httpOnly: !!item.httpOnly,
        storeId
      };
      if (rawDom && rawDom.startsWith(".")) {
        details.domain = rawDom;
      } else if (rawDom && !item.hostOnly) {
        details.domain = cleanHost;
      }
      const sameSite = normalizeSameSite(item.sameSite);
      if (sameSite) {
        details.sameSite = sameSite;
      }
      if (typeof item.expirationDate === "number" && Number.isFinite(item.expirationDate) && item.expirationDate > 0) {
        details.expirationDate = item.expirationDate;
      }
      const setRes = await browser.cookies.set(details);
      if (setRes) importedCount++;
    }
    return { type: "cookieResult", reqId, ok: true, importedCount };
  } catch (err) {
    return { type: "cookieResult", reqId, ok: false, error: String(err && err.message ? err.message : err) };
  }
}

async function handleCookiesClear(msg) {
  const reqId = msg.reqId || "";
  const contextId = msg.contextId || "veil_default";
  const targetDomain = msg.domain || "";
  try {
    if (!browser.cookies || !browser.cookies.getAll || !browser.cookies.remove) {
      throw new Error("browser.cookies API unavailable");
    }
    const storeId = resolveCookieStoreId(contextId);
    if (!storeId) {
      return { type: "cookieResult", reqId, ok: true, removedCount: 0 };
    }
    const all = await browser.cookies.getAll({ storeId });
    let removedCount = 0;
    for (const c of all) {
      if (!c || !c.name) continue;
      if (targetDomain && !cookieDomainMatches(c.domain, targetDomain)) continue;
      const host = cleanDomainName(c.domain);
      if (!host) continue;
      const scheme = c.secure ? "https://" : "http://";
      const path = c.path && c.path.startsWith("/") ? c.path : "/";
      await browser.cookies.remove({
        url: scheme + host + path,
        name: c.name,
        storeId
      });
      removedCount++;
    }
    return { type: "cookieResult", reqId, ok: true, removedCount };
  } catch (err) {
    return { type: "cookieResult", reqId, ok: false, error: String(err && err.message ? err.message : err) };
  }
}

function replyOnPort(payload) {
  if (port && payload) {
    try {
      port.postMessage(payload);
    } catch (e) {}
  }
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
  } else if (msg.type === "cookies_export") {
    handleCookiesExport(msg).then(replyOnPort);
  } else if (msg.type === "cookies_import") {
    handleCookiesImport(msg).then(replyOnPort);
  } else if (msg.type === "cookies_clear") {
    handleCookiesClear(msg).then(replyOnPort);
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

bindContextCookieStore("veil_default", "firefox-default");

if (browser.tabs && browser.tabs.onCreated) {
  browser.tabs.onCreated.addListener((tab) => {
    if (!tab) return;
    if (expectedContextId) {
      tabIdToContext[tab.id] = expectedContextId;
      if (tab.cookieStoreId && tab.cookieStoreId.startsWith("firefox-container-")) {
        bindContextCookieStore(expectedContextId, tab.cookieStoreId);
      }
      expectedContextId = null;
    } else if (tab.cookieStoreId === "firefox-default") {
      tabIdToContext[tab.id] = "veil_default";
      bindContextCookieStore("veil_default", "firefox-default");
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
