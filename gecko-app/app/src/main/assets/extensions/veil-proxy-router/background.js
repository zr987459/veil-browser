"use strict";

const NATIVE_APP = "veilProxyRouter";
const STORAGE_KEY = "veil_cookie_store_map_v1";

let port = null;
let reconnectTimer = null;
let containerProxies = Object.create(null);
let contextAliases = Object.create(null);
let cookieStoreToContext = Object.create(null);
let contextToCookieStore = Object.create(null);
let tabIdToContext = Object.create(null);
let pendingContexts = [];
let routesSynced = false;
const lastUnmappedReportAt = Object.create(null);

bindContextCookieStoreInMemory("veil_default", "firefox-default");

let storageLoadedPromise = loadPersistedStoreMappings();

async function loadPersistedStoreMappings() {
  try {
    if (!browser.storage || !browser.storage.local || !browser.storage.local.get) {
      return;
    }
    const data = await browser.storage.local.get(STORAGE_KEY);
    const saved = data && data[STORAGE_KEY];
    if (saved && typeof saved === "object") {
      if (saved.cookieStoreToContext && typeof saved.cookieStoreToContext === "object") {
        for (const sid of Object.keys(saved.cookieStoreToContext)) {
          const cid = saved.cookieStoreToContext[sid];
          if (sid && cid && !cookieStoreToContext[sid]) {
            cookieStoreToContext[sid] = String(cid);
          }
        }
      }
      if (saved.contextToCookieStore && typeof saved.contextToCookieStore === "object") {
        for (const cid of Object.keys(saved.contextToCookieStore)) {
          const sid = saved.contextToCookieStore[cid];
          if (cid && sid && !contextToCookieStore[cid]) {
            contextToCookieStore[cid] = String(sid);
          }
        }
      }
    }
    bindContextCookieStoreInMemory("veil_default", "firefox-default");
    if (port) {
      replyOnPort({
        type: "storeMapSnapshot",
        mappedContexts: Object.keys(contextToCookieStore)
      });
    }
  } catch (e) {}
}

function persistStoreMappings() {
  try {
    if (!browser.storage || !browser.storage.local || !browser.storage.local.set) {
      return;
    }
    const payload = {
      cookieStoreToContext: Object.assign({}, cookieStoreToContext),
      contextToCookieStore: Object.assign({}, contextToCookieStore)
    };
    Promise.resolve(browser.storage.local.set({ [STORAGE_KEY]: payload })).catch(() => {});
  } catch (e) {}
}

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
  if (type === "failclosed" || type === "fail_closed") {
    return { cancel: true };
  }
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

function hasAnyProxiedContainer() {
  for (const cid of Object.keys(containerProxies)) {
    const spec = normalizeProxySpec(containerProxies[cid]);
    if (spec.cancel || spec.type !== "direct") {
      return true;
    }
  }
  return false;
}

function getRawSpecForContext(ctxId) {
  if (!ctxId) return null;
  if (containerProxies[ctxId]) return containerProxies[ctxId];
  const alias = contextAliases[ctxId];
  if (alias && containerProxies[alias]) return containerProxies[alias];
  return null;
}

function reportUnmappedStore(storeId, tabId, url) {
  if (!storeId) return;
  const now = Date.now();
  const prev = lastUnmappedReportAt[storeId] || 0;
  if (now - prev < 1000) return;
  lastUnmappedReportAt[storeId] = now;
  replyOnPort({
    type: "unmappedStore",
    storeId: String(storeId),
    tabId: typeof tabId === "number" ? tabId : -1,
    url: url ? String(url) : ""
  });
}

function resolveRawSpec(details) {
  const storeId = details && details.cookieStoreId ? String(details.cookieStoreId) : "";
  const tabId = details && typeof details.tabId === "number" ? details.tabId : -1;

  if (storeId) {
    const directHit = getRawSpecForContext(storeId);
    if (directHit) return directHit;

    const mapped = cookieStoreToContext[storeId];
    if (mapped) {
      const hit = getRawSpecForContext(mapped);
      if (hit) return hit;
    }
  }

  if (tabId >= 0 && tabIdToContext[tabId]) {
    const hit = getRawSpecForContext(tabIdToContext[tabId]);
    if (hit) return hit;
  }

  if (storeId === "firefox-default" || storeId === "firefox-private") {
    const defHit = getRawSpecForContext("veil_default");
    if (defHit) return defHit;
  }

  return null;
}

function resolveProxyDecision(details) {
  if (isLoopbackRequest(details)) {
    return { type: "direct" };
  }
  const storeId = details && details.cookieStoreId ? String(details.cookieStoreId) : "";
  const tabId = details && typeof details.tabId === "number" ? details.tabId : -1;

  const raw = resolveRawSpec(details);
  if (raw) {
    return toFirefoxProxyResponse(raw);
  }

  if (storeId && storeId !== "firefox-default" && storeId !== "firefox-private") {
    reportUnmappedStore(storeId, tabId, details && details.url);
    if (!routesSynced || hasAnyProxiedContainer()) {
      return { cancel: true };
    }
    return { type: "direct" };
  }

  if (!routesSynced && hasAnyProxiedContainer()) {
    return { cancel: true };
  }

  return { type: "direct" };
}

function toFirefoxProxyResponse(raw) {
  const spec = normalizeProxySpec(raw);
  if (spec.cancel) {
    return { cancel: true };
  }
  if (spec.type === "http" || spec.type === "https") {
    return {
      type: spec.type,
      host: spec.host,
      port: spec.port
    };
  }
  return spec;
}

function bindContextCookieStoreInMemory(contextId, storeId) {
  if (!contextId || !storeId) return false;
  if (storeId === "firefox-private") return false;
  const changed =
    cookieStoreToContext[storeId] !== contextId || contextToCookieStore[contextId] !== storeId;
  cookieStoreToContext[storeId] = contextId;
  contextToCookieStore[contextId] = storeId;
  return changed;
}

function bindContextCookieStore(contextId, storeId) {
  const changed = bindContextCookieStoreInMemory(contextId, storeId);
  if (changed && storeId && storeId.startsWith("firefox-container-")) {
    persistStoreMappings();
    replyOnPort({
      type: "storeMapped",
      contextId: contextId,
      storeId: storeId
    });
  }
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
    await storageLoadedPromise;
    if (!browser.cookies || !browser.cookies.getAll) {
      throw new Error("browser.cookies API unavailable");
    }
    const storeId = resolveCookieStoreId(contextId);
    if (!storeId) {
      return {
        type: "cookieResult",
        reqId,
        ok: false,
        unmappedStore: true,
        contextId,
        cookies: [],
        error: "COOKIE_STORE_UNMAPPED"
      };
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
    await storageLoadedPromise;
    if (!browser.cookies || !browser.cookies.set) {
      throw new Error("browser.cookies API unavailable");
    }
    const storeId = resolveCookieStoreId(contextId);
    if (!storeId) {
      return {
        type: "cookieResult",
        reqId,
        ok: false,
        unmappedStore: true,
        contextId,
        error: "COOKIE_STORE_UNMAPPED"
      };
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
    await storageLoadedPromise;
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

function enqueueExpectedContext(contextId, seq) {
  if (!contextId || typeof contextId !== "string") return;
  const numSeq = typeof seq === "number" ? seq : 0;
  if (numSeq > 0) {
    for (let i = 0; i < pendingContexts.length; i++) {
      if (pendingContexts[i].seq === numSeq) {
        return;
      }
    }
  }
  pendingContexts.push({ contextId, seq: numSeq });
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
      routesSynced = true;
    }
    if (msg.contextAliases && typeof msg.contextAliases === "object") {
      contextAliases = Object.assign(Object.create(null), msg.contextAliases);
    }
    if (Array.isArray(msg.pendingContexts)) {
      for (const item of msg.pendingContexts) {
        if (item && typeof item.contextId === "string" && item.contextId) {
          enqueueExpectedContext(item.contextId, item.seq);
        }
      }
    } else if (typeof msg.expectedContextId === "string" && msg.expectedContextId) {
      enqueueExpectedContext(msg.expectedContextId, 0);
    }
    replyOnPort({
      type: "syncRoutesAck",
      syncSeq: typeof msg.syncSeq === "number" ? msg.syncSeq : 0,
      mappedContexts: Object.keys(contextToCookieStore)
    });
  } else if (msg.type === "expectContext" || msg.type === "expectSession") {
    if (typeof msg.contextId === "string" && msg.contextId) {
      enqueueExpectedContext(msg.contextId, msg.seq);
    }
    replyOnPort({
      type: "expectContextAck",
      seq: typeof msg.seq === "number" ? msg.seq : 0,
      contextId: msg.contextId || ""
    });
  } else if (msg.type === "cookies_export") {
    handleCookiesExport(msg).then(replyOnPort);
  } else if (msg.type === "cookies_import") {
    handleCookiesImport(msg).then(replyOnPort);
  } else if (msg.type === "cookies_clear") {
    handleCookiesClear(msg).then(replyOnPort);
  }
}

function handleTabCreated(tab) {
  if (!tab) return;
  const storeId = tab.cookieStoreId ? String(tab.cookieStoreId) : "";

  if (storeId === "firefox-private") {
    let ctxId = "veil_default";
    if (pendingContexts.length > 0) {
      const entry = pendingContexts.shift();
      if (entry && entry.contextId) ctxId = entry.contextId;
    }
    tabIdToContext[tab.id] = ctxId;
    return;
  }

  if (storeId.startsWith("firefox-container-")) {
    const knownCtx = cookieStoreToContext[storeId];
    if (knownCtx) {
      tabIdToContext[tab.id] = knownCtx;
      const matchIdx = pendingContexts.findIndex((p) => p && p.contextId === knownCtx);
      if (matchIdx >= 0) {
        pendingContexts.splice(matchIdx, 1);
      }
      return;
    }
    if (pendingContexts.length > 0) {
      const entry = pendingContexts.shift();
      if (entry && entry.contextId) {
        tabIdToContext[tab.id] = entry.contextId;
        bindContextCookieStore(entry.contextId, storeId);
      }
    }
    return;
  }

  if (storeId === "firefox-default") {
    if (pendingContexts.length > 0 && pendingContexts[0] && pendingContexts[0].contextId === "veil_default") {
      pendingContexts.shift();
    }
    tabIdToContext[tab.id] = "veil_default";
    bindContextCookieStore("veil_default", "firefox-default");
    return;
  }

  if (pendingContexts.length > 0) {
    const entry = pendingContexts.shift();
    if (entry && entry.contextId) {
      tabIdToContext[tab.id] = entry.contextId;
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
    port.postMessage({
      type: "ready",
      mappedContexts: Object.keys(contextToCookieStore)
    });
  } catch (err) {
    port = null;
    reconnectTimer = setTimeout(connectNativePort, 2000);
  }
}

if (browser.tabs && browser.tabs.onCreated) {
  browser.tabs.onCreated.addListener(handleTabCreated);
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
        return resolveProxyDecision(details);
      } catch (e) {
        const storeId = details && details.cookieStoreId ? String(details.cookieStoreId) : "";
        if ((storeId && storeId !== "firefox-default" && storeId !== "firefox-private") || hasAnyProxiedContainer()) {
          return { cancel: true };
        }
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

if (typeof globalThis !== "undefined" && globalThis.__VEIL_TEST_HOOKS__) {
  globalThis.__VEIL_TEST_HOOKS__.exports = {
    handleMessage,
    handleTabCreated,
    resolveRawSpec,
    resolveProxyDecision,
    getState: () => ({
      containerProxies,
      cookieStoreToContext,
      contextToCookieStore,
      tabIdToContext,
      pendingContexts,
      routesSynced
    })
  };
}
