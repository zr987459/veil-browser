"use strict";

const NATIVE_APP = "veilProxyRouter";
const STORAGE_KEY = "veil_cookie_store_map_v1";
const OBSERVED_COOKIES_STORAGE_KEY = "veil_observed_cookies_v1";
const ZOOM_STORAGE_KEY = "veil_zoom_by_host_v1";
const ENV_STORAGE_KEY = "veil_container_envs_v1";
const FP_CONFIG_ORIGIN = "https://__veil_fp__.invalid/";
const MAX_OBSERVED_COOKIES_PER_CONTEXT = 500;
const PENDING_BATCH_WINDOW_MS = 8000;
const PENDING_MAIN_DOC_GRACE_MS = 3000;
const PENDING_UNCOMMITTED_TTL_MS = 30 * 60 * 1000;

let port = null;
let reconnectTimer = null;
let containerProxies = Object.create(null);
let containerEnvs = Object.create(null);
let contextAliases = Object.create(null);
let cookieStoreToContext = Object.create(null);
let contextToCookieStore = Object.create(null);
let tabIdToContext = Object.create(null);
let pendingContexts = [];
let routesSynced = false;
const lastUnmappedReportAt = Object.create(null);

// contextId -> Map<hostKey, Map<cookieName, CookieObj>>
const observedCookiesByContext = Object.create(null);
// contextId -> Array<PendingInjection>
const pendingInjections = Object.create(null);
let persistObservedTimer = null;
let zoomByHost = Object.create(null);
let persistZoomTimer = null;
// tabId -> Map<frameId, { frameId, url, title, isTop, updatedAt }>
const framesByTabId = Object.create(null);

bindContextCookieStoreInMemory("veil_default", "firefox-default");

let storageLoadedPromise = Promise.all([
  loadPersistedStoreMappings(),
  loadPersistedObservedCookies(),
  loadPersistedZoomByHost(),
  loadPersistedContainerEnvs()
]);

async function loadPersistedContainerEnvs() {
  try {
    if (!browser.storage || !browser.storage.local || !browser.storage.local.get) {
      return;
    }
    const data = await browser.storage.local.get(ENV_STORAGE_KEY);
    const saved = data && data[ENV_STORAGE_KEY];
    if (saved && typeof saved === "object") {
      for (const cid of Object.keys(saved)) {
        const norm = normalizeContextId(cid);
        const env = saved[cid];
        if (norm && env && typeof env === "object" && !containerEnvs[norm]) {
          containerEnvs[norm] = env;
        }
      }
    }
  } catch (e) {}
}

function persistContainerEnvs() {
  try {
    if (!browser.storage || !browser.storage.local || !browser.storage.local.set) {
      return;
    }
    const payload = Object.assign({}, containerEnvs);
    Promise.resolve(browser.storage.local.set({ [ENV_STORAGE_KEY]: payload })).catch(() => {});
  } catch (e) {}
}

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

function getContextHostMap(contextId, createIfMissing) {
  if (!contextId) return null;
  let hostMap = observedCookiesByContext[contextId];
  if (!hostMap && createIfMissing) {
    hostMap = new Map();
    observedCookiesByContext[contextId] = hostMap;
  }
  return hostMap || null;
}

function countCookiesInHostMap(hostMap) {
  if (!hostMap) return 0;
  let total = 0;
  for (const nameMap of hostMap.values()) {
    total += nameMap.size;
  }
  return total;
}

function enforceContextCookieLimit(contextId) {
  const hostMap = observedCookiesByContext[contextId];
  if (!hostMap) return;
  const nowSec = Date.now() / 1000;
  for (const [hk, nameMap] of hostMap.entries()) {
    for (const [cname, cobj] of nameMap.entries()) {
      if (cobj && typeof cobj.expirationDate === "number" && cobj.expirationDate > 0 && cobj.expirationDate <= nowSec) {
        nameMap.delete(cname);
      }
    }
    if (nameMap.size === 0) {
      hostMap.delete(hk);
    }
  }
  let total = countCookiesInHostMap(hostMap);
  if (total <= MAX_OBSERVED_COOKIES_PER_CONTEXT) return;
  const allEntries = [];
  for (const [hk, nameMap] of hostMap.entries()) {
    for (const [cname, cobj] of nameMap.entries()) {
      allEntries.push({ hk, cname, updatedAt: (cobj && cobj.updatedAt) || 0 });
    }
  }
  allEntries.sort((a, b) => a.updatedAt - b.updatedAt);
  let toRemove = total - MAX_OBSERVED_COOKIES_PER_CONTEXT;
  for (let i = 0; i < allEntries.length && toRemove > 0; i++) {
    const item = allEntries[i];
    const nameMap = hostMap.get(item.hk);
    if (nameMap && nameMap.delete(item.cname)) {
      toRemove--;
      if (nameMap.size === 0) {
        hostMap.delete(item.hk);
      }
    }
  }
}

function serializeObservedCookies() {
  const out = Object.create(null);
  const nowSec = Date.now() / 1000;
  for (const cid of Object.keys(observedCookiesByContext)) {
    const hostMap = observedCookiesByContext[cid];
    if (!hostMap || hostMap.size === 0) continue;
    const list = [];
    for (const [hk, nameMap] of hostMap.entries()) {
      for (const c of nameMap.values()) {
        if (!c || !c.name) continue;
        if (typeof c.expirationDate === "number" && c.expirationDate > 0 && c.expirationDate <= nowSec) {
          continue;
        }
        list.push({
          name: c.name,
          value: c.value || "",
          hostKey: c.hostKey || hk,
          domain: c.domain || hk,
          domainAttr: c.domainAttr || "",
          path: c.path || "/",
          secure: !!c.secure,
          httpOnly: !!c.httpOnly,
          sameSite: c.sameSite || "unspecified",
          expirationDate: typeof c.expirationDate === "number" ? c.expirationDate : 0,
          hostOnly: !!c.hostOnly,
          session: !!c.session,
          updatedAt: c.updatedAt || 0
        });
      }
    }
    if (list.length > 0) {
      if (list.length > MAX_OBSERVED_COOKIES_PER_CONTEXT) {
        list.sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
        list.length = MAX_OBSERVED_COOKIES_PER_CONTEXT;
      }
      out[cid] = list;
    }
  }
  return out;
}

function persistObservedCookiesImmediate() {
  if (persistObservedTimer) {
    clearTimeout(persistObservedTimer);
    persistObservedTimer = null;
  }
  try {
    if (!browser.storage || !browser.storage.local || !browser.storage.local.set) {
      return;
    }
    const payload = serializeObservedCookies();
    Promise.resolve(browser.storage.local.set({ [OBSERVED_COOKIES_STORAGE_KEY]: payload })).catch(() => {});
  } catch (e) {}
}

function schedulePersistObservedCookies() {
  if (persistObservedTimer) return;
  persistObservedTimer = setTimeout(() => {
    persistObservedTimer = null;
    persistObservedCookiesImmediate();
  }, 250);
}

async function loadPersistedObservedCookies() {
  try {
    if (!browser.storage || !browser.storage.local || !browser.storage.local.get) {
      return;
    }
    const data = await browser.storage.local.get(OBSERVED_COOKIES_STORAGE_KEY);
    const saved = data && data[OBSERVED_COOKIES_STORAGE_KEY];
    if (!saved || typeof saved !== "object") return;
    const nowSec = Date.now() / 1000;
    for (const cid of Object.keys(saved)) {
      const normCid = normalizeContextId(cid);
      const arr = saved[cid];
      if (!Array.isArray(arr)) continue;
      for (const raw of arr) {
        if (!raw || !raw.name) continue;
        if (typeof raw.expirationDate === "number" && raw.expirationDate > 0 && raw.expirationDate <= nowSec) {
          continue;
        }
        const norm = normalizeCookieItem(raw, raw.hostKey || raw.domain || "", "");
        if (!norm || !norm.hostKey) continue;
        upsertObservedCookie(normCid, norm, false);
      }
    }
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
  const norm = normalizeContextId(ctxId);
  if (norm && containerProxies[norm]) return containerProxies[norm];
  if (norm && contextAliases[norm] && containerProxies[contextAliases[norm]]) {
    return containerProxies[contextAliases[norm]];
  }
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

  // 1. Explicit non-default container cookieStoreId takes precedence when mapped
  if (storeId && storeId !== "firefox-default" && storeId !== "firefox-private") {
    const directHit = getRawSpecForContext(storeId);
    if (directHit) return directHit;

    const mapped = cookieStoreToContext[storeId];
    if (mapped) {
      const hit = getRawSpecForContext(mapped);
      if (hit) return hit;
    }

    if (storeId.startsWith("firefox-container-")) {
      const suffix = storeId.slice("firefox-container-".length);
      if (suffix) {
        const suffixHit = getRawSpecForContext(suffix);
        if (suffixHit) {
          bindContextCookieStoreInMemory(suffix, storeId);
          return suffixHit;
        }
      }
    }
  }

  // 2. Per-tab context mapping MUST take precedence over firefox-default / cookieStoreToContext["firefox-default"]
  //    so GeckoView 161 tabs reporting cookieStoreId === "firefox-default" never leak into veil_default.
  if (tabId >= 0 && tabIdToContext[tabId]) {
    const tabCtx = normalizeContextId(tabIdToContext[tabId]);
    const hit = getRawSpecForContext(tabCtx);
    if (hit) return hit;
    if (tabCtx && tabCtx !== "veil_default") {
      return { type: "failClosed" };
    }
  }

  // 3. Default / private store fallback (only when tabId did not resolve to a specific container)
  if (storeId) {
    const directHit = getRawSpecForContext(storeId);
    if (directHit) return directHit;

    const mapped = cookieStoreToContext[storeId];
    if (mapped) {
      const hit = getRawSpecForContext(mapped);
      if (hit) return hit;
    }
  }

  if (storeId === "firefox-default" || storeId === "firefox-private") {
    const defHit = getRawSpecForContext("veil_default");
    if (defHit) return defHit;
  }

  return null;
}

function resolveProxyDecision(details) {
  if (details && details.url && String(details.url).startsWith(FP_CONFIG_ORIGIN)) {
    return { type: "direct" };
  }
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

function normalizeContextId(raw) {
  if (!raw || typeof raw !== "string") return "veil_default";
  const s = raw.trim();
  if (!s) return "veil_default";
  if (s === "__private__") return "__private__";
  if (s === "default" || s === "veil_default") return "veil_default";
  if (s.startsWith("veil_")) return s;
  return "veil_" + s;
}

function resolveCookieStoreId(contextId) {
  const normCtx = normalizeContextId(contextId);
  if (!normCtx || normCtx === "veil_default") {
    return "firefox-default";
  }
  if (contextToCookieStore[normCtx]) {
    return contextToCookieStore[normCtx];
  }
  for (const sid of Object.keys(cookieStoreToContext)) {
    if (normalizeContextId(cookieStoreToContext[sid]) === normCtx) {
      contextToCookieStore[normCtx] = sid;
      return sid;
    }
  }
  return null;
}

const SECOND_LEVEL_PUBLIC_SUFFIXES = new Set([
  "co.uk", "org.uk", "ac.uk", "gov.uk", "net.uk", "me.uk",
  "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn", "ac.cn",
  "com.hk", "org.hk", "edu.hk", "gov.hk",
  "com.tw", "org.tw", "net.tw", "edu.tw", "gov.tw",
  "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp",
  "com.au", "net.au", "org.au", "edu.au", "gov.au",
  "com.sg", "org.sg", "edu.sg",
  "co.kr", "or.kr", "ne.kr", "re.kr",
  "com.br", "net.br", "org.br",
  "com.mx", "org.mx",
  "co.in", "net.in", "org.in", "gen.in",
  "co.nz", "net.nz", "org.nz",
  "com.tr", "co.za", "com.ar", "com.my", "com.ph", "co.id", "co.th", "com.vn",
  "eu.cc", "us.kg", "eu.org", "pp.ua",
  "github.io", "pages.dev", "vercel.app", "onrender.com", "workers.dev", "netlify.app", "herokuapp.com", "appspot.com"
]);

function cleanDomainName(domain) {
  if (!domain) return "";
  return String(domain).trim().replace(/^\.+/, "").replace(/\.+$/, "").toLowerCase();
}

function isIpOrLocalhost(host) {
  if (!host) return true;
  if (host === "localhost" || host.indexOf(":") >= 0) return true;
  return /^\d{1,3}(\.\d{1,3}){3}$/.test(host);
}

function computeShareableBaseDomain(host) {
  const clean = cleanDomainName(host);
  if (!clean || isIpOrLocalhost(clean)) return "";
  const parts = clean.split(".").filter(Boolean);
  if (parts.length < 2) return "";
  if (parts.length === 2) return clean;
  const lastTwo = parts[parts.length - 2] + "." + parts[parts.length - 1];
  if (SECOND_LEVEL_PUBLIC_SUFFIXES.has(lastTwo) && parts.length >= 3) {
    return parts[parts.length - 3] + "." + lastTwo;
  }
  return lastTwo;
}

function extractUrlInfo(url) {
  if (!url || typeof url !== "string") return null;
  try {
    const u = new URL(url);
    const protocol = (u.protocol || "").toLowerCase();
    if (protocol !== "http:" && protocol !== "https:") {
      return null;
    }
    const host = cleanDomainName(u.hostname || "");
    if (!host) return null;
    return {
      host,
      path: u.pathname || "/",
      isHttps: protocol === "https:"
    };
  } catch (e) {
    return null;
  }
}

function cookieDomainMatches(cookieDomain, targetDomain) {
  const target = cleanDomainName(targetDomain);
  if (!target) return true;
  const cd = cleanDomainName(cookieDomain);
  if (!cd) return false;
  return cd === target || cd.endsWith("." + target) || target.endsWith("." + cd);
}

function cookieMatchesRequestDomain(cookie, reqHost) {
  if (!cookie || !reqHost) return false;
  const hk = cookie.hostKey || cleanDomainName(cookie.domain);
  if (!hk) return false;
  if (cookie.isHostPrefix || cookie.hostOnly) {
    return reqHost === hk;
  }
  return reqHost === hk || reqHost.endsWith("." + hk);
}

function cookiePathMatches(cookiePath, reqPath) {
  const cp = cookiePath && cookiePath.startsWith("/") ? cookiePath : "/";
  const rp = reqPath && reqPath.startsWith("/") ? reqPath : "/";
  if (cp === "/") return true;
  if (rp === cp) return true;
  if (rp.startsWith(cp)) {
    return cp.endsWith("/") || rp.charAt(cp.length) === "/";
  }
  return false;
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

function normalizeCookieItem(item, fallbackDomain, fallbackUrl, opts) {
  if (!item || !item.name) return null;
  const name = String(item.name).trim();
  if (!name) return null;
  const value = item.value != null ? String(item.value) : "";
  const isHostPrefix = name.startsWith("__Host-");
  const isSecurePrefix = isHostPrefix || name.startsWith("__Secure-");
  const fromImport = !!(opts && opts.fromImport);

  const rawDom = item.domain ? String(item.domain).trim() : "";
  const fbInfo = extractUrlInfo(fallbackUrl);
  const cleanHost = cleanDomainName(rawDom) || cleanDomainName(fallbackDomain) || (fbInfo ? fbInfo.host : "");
  const hasLeadingDot = rawDom.startsWith(".");

  let path = item.path && String(item.path).startsWith("/") ? String(item.path) : "/";
  const parsedSameSite = normalizeSameSite(item.sameSite);
  let secure = !!item.secure;
  if (isSecurePrefix) {
    secure = true;
  } else if (parsedSameSite === "no_restriction") {
    secure = true;
  } else if (item.secure === undefined && fbInfo && fbInfo.isHttps) {
    secure = true;
  }

  let hostOnly;
  let domain;
  let domainAttr = "";
  let hostKey = cleanHost;
  if (isHostPrefix) {
    path = "/";
    hostOnly = true;
    domain = cleanHost;
    domainAttr = "";
    hostKey = cleanHost;
  } else if (fromImport && item.hostOnly !== true && cleanHost) {
    const shareBase = computeShareableBaseDomain(cleanHost);
    if (shareBase) {
      hostOnly = false;
      hostKey = shareBase;
      domain = "." + shareBase;
      domainAttr = "." + shareBase;
    } else {
      hostOnly = true;
      hostKey = cleanHost;
      domain = cleanHost;
      domainAttr = "";
    }
  } else if (hasLeadingDot && cleanHost) {
    hostOnly = false;
    domain = "." + cleanHost;
    domainAttr = "." + cleanHost;
    hostKey = cleanHost;
  } else if (item.hostOnly === false && cleanHost) {
    hostOnly = false;
    domain = "." + cleanHost;
    domainAttr = "." + cleanHost;
    hostKey = cleanHost;
  } else {
    hostOnly = true;
    domain = cleanHost;
    domainAttr = "";
    hostKey = cleanHost;
  }

  let expirationDate = 0;
  if (typeof item.expirationDate === "number" && Number.isFinite(item.expirationDate) && item.expirationDate > 0) {
    expirationDate = item.expirationDate;
  }
  let sameSite = parsedSameSite || "unspecified";
  if (fromImport && !isHostPrefix && !hostOnly && secure && sameSite === "unspecified") {
    sameSite = "lax";
  }

  return {
    name,
    value,
    hostKey,
    domain,
    domainAttr,
    path,
    secure,
    httpOnly: !!item.httpOnly,
    sameSite,
    expirationDate,
    hostOnly,
    session: expirationDate <= 0,
    isHostPrefix,
    isSecurePrefix,
    updatedAt: typeof item.updatedAt === "number" ? item.updatedAt : Date.now()
  };
}

function buildSetCookieHeader(cookie, reqHost) {
  const parts = [cookie.name + "=" + cookie.value];
  const path = cookie.isHostPrefix ? "/" : (cookie.path || "/");
  parts.push("Path=" + path);
  if (!cookie.isHostPrefix && !cookie.hostOnly && cookie.domainAttr) {
    const cleanAttr = cleanDomainName(cookie.domainAttr);
    if (cleanAttr && (!reqHost || reqHost === cleanAttr || reqHost.endsWith("." + cleanAttr))) {
      parts.push("Domain=" + cookie.domainAttr);
    }
  }
  const mustSecure = cookie.secure || cookie.isHostPrefix || cookie.isSecurePrefix;
  if (mustSecure) {
    parts.push("Secure");
  }
  if (cookie.httpOnly) {
    parts.push("HttpOnly");
  }
  if (cookie.sameSite === "no_restriction") {
    if (mustSecure) {
      parts.push("SameSite=None");
    }
  } else if (cookie.sameSite === "strict") {
    parts.push("SameSite=Strict");
  } else if (cookie.sameSite === "lax") {
    parts.push("SameSite=Lax");
  }
  if (typeof cookie.expirationDate === "number" && cookie.expirationDate > 0) {
    parts.push("Expires=" + new Date(cookie.expirationDate * 1000).toUTCString());
  } else {
    parts.push("Max-Age=2592000");
  }
  return parts.join("; ");
}

function isCookieStoreIdApiSupported(storeId) {
  if (!storeId) return false;
  return (
    storeId === "firefox-default" ||
    storeId === "firefox-private" ||
    /^firefox-container-\d+$/.test(storeId)
  );
}

function resolveContextIdForDetails(details) {
  const storeId = details && details.cookieStoreId ? String(details.cookieStoreId) : "";
  const tabId = details && typeof details.tabId === "number" ? details.tabId : -1;

  // 1. Non-default cookieStoreId takes precedence when mapped or explicit veil_ suffix
  if (storeId && storeId !== "firefox-default" && storeId !== "firefox-private") {
    if (cookieStoreToContext[storeId]) {
      return normalizeContextId(cookieStoreToContext[storeId]);
    }
    if (storeId.startsWith("firefox-container-")) {
      const suffix = storeId.slice("firefox-container-".length);
      if (suffix && !/^\d+$/.test(suffix)) {
        return normalizeContextId(suffix);
      }
    }
  }

  // 2. Per-tab context mapping (takes precedence over firefox-default)
  if (tabId >= 0 && tabIdToContext[tabId]) {
    return normalizeContextId(tabIdToContext[tabId]);
  }

  // 3. Fallback for firefox-container-* (e.g. numeric container id when tabId is unmapped)
  if (storeId && storeId.startsWith("firefox-container-")) {
    const suffix = storeId.slice("firefox-container-".length);
    if (suffix) {
      return normalizeContextId(suffix);
    }
  }

  // 4. Default container fallback
  return "veil_default";
}

const B64_URL_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

function encodeUtf8Bytes(str) {
  const bytes = [];
  for (let i = 0; i < str.length; i++) {
    let code = str.charCodeAt(i);
    if (code < 0x80) {
      bytes.push(code);
    } else if (code < 0x800) {
      bytes.push(0xc0 | (code >> 6), 0x80 | (code & 0x3f));
    } else if (code >= 0xd800 && code <= 0xdbff && i + 1 < str.length) {
      const next = str.charCodeAt(++i);
      const cp = 0x10000 + (((code & 0x3ff) << 10) | (next & 0x3ff));
      bytes.push(
        0xf0 | (cp >> 18),
        0x80 | ((cp >> 12) & 0x3f),
        0x80 | ((cp >> 6) & 0x3f),
        0x80 | (cp & 0x3f)
      );
    } else {
      bytes.push(0xe0 | (code >> 12), 0x80 | ((code >> 6) & 0x3f), 0x80 | (code & 0x3f));
    }
  }
  return bytes;
}

function toBase64UrlUtf8(str) {
  const bytes = encodeUtf8Bytes(String(str));
  let out = "";
  for (let i = 0; i < bytes.length; i += 3) {
    const b0 = bytes[i];
    const has1 = i + 1 < bytes.length;
    const has2 = i + 2 < bytes.length;
    const b1 = has1 ? bytes[i + 1] : 0;
    const b2 = has2 ? bytes[i + 2] : 0;
    const n = (b0 << 16) | (b1 << 8) | b2;
    out += B64_URL_CHARS[(n >>> 18) & 63];
    out += B64_URL_CHARS[(n >>> 12) & 63];
    if (has1) out += B64_URL_CHARS[(n >>> 6) & 63];
    if (has2) out += B64_URL_CHARS[n & 63];
  }
  return out;
}

async function handleBeforeRequest(details) {
  const baseUrl =
    browser.runtime && typeof browser.runtime.getURL === "function"
      ? browser.runtime.getURL("cfg.json")
      : "moz-extension://veil-proxy-router/cfg.json";
  try {
    await storageLoadedPromise;
    let ctxId = resolveContextIdForDetails(details);
    const tabId = details && typeof details.tabId === "number" ? details.tabId : -1;
    if (
      ctxId === "veil_default" &&
      tabId >= 0 &&
      !tabIdToContext[tabId] &&
      browser.tabs &&
      typeof browser.tabs.get === "function"
    ) {
      try {
        const tab = await browser.tabs.get(tabId);
        if (
          tab &&
          tab.cookieStoreId &&
          tab.cookieStoreId !== "firefox-default" &&
          tab.cookieStoreId !== "firefox-private"
        ) {
          const resolvedFromTab = resolveContextIdForDetails({
            tabId: tabId,
            cookieStoreId: tab.cookieStoreId
          });
          if (resolvedFromTab && resolvedFromTab !== "veil_default") {
            ctxId = resolvedFromTab;
            tabIdToContext[tabId] = ctxId;
          }
        }
      } catch (eTab) {}
    }
    const env =
      (ctxId && containerEnvs[ctxId]) ||
      containerEnvs["veil_default"] ||
      { isolated: false };
    const b64 = toBase64UrlUtf8(JSON.stringify(env));
    return { redirectUrl: baseUrl + "?p=" + b64 };
  } catch (e) {
    return { redirectUrl: baseUrl + "?p=" + toBase64UrlUtf8('{"isolated":false}') };
  }
}

function resolveContextIdForCookieDetails(details) {
  const storeId = details && details.cookieStoreId ? String(details.cookieStoreId) : "";
  const tabId = details && typeof details.tabId === "number" ? details.tabId : -1;
  if (storeId === "firefox-private") {
    return "__private__";
  }
  if (storeId && storeId !== "firefox-default" && cookieStoreToContext[storeId]) {
    return normalizeContextId(cookieStoreToContext[storeId]);
  }
  if (tabId >= 0 && tabIdToContext[tabId]) {
    return normalizeContextId(tabIdToContext[tabId]);
  }
  if (storeId && storeId.startsWith("firefox-container-")) {
    const suffix = storeId.slice("firefox-container-".length);
    if (suffix && !/^\d+$/.test(suffix)) {
      return normalizeContextId(suffix);
    }
  }
  if (storeId === "firefox-default") {
    return "veil_default";
  }
  return null;
}

function upsertObservedCookie(contextId, cookie, persist) {
  if (!contextId || contextId === "__private__" || !cookie || !cookie.name || !cookie.hostKey) return;
  const hostMap = getContextHostMap(contextId, true);
  let nameMap = hostMap.get(cookie.hostKey);
  if (!nameMap) {
    nameMap = new Map();
    hostMap.set(cookie.hostKey, nameMap);
  }
  nameMap.set(cookie.name, Object.assign({}, cookie, { updatedAt: Date.now() }));
  enforceContextCookieLimit(contextId);
  if (persist !== false) {
    schedulePersistObservedCookies();
  }
}

function removeObservedCookies(contextId, targetDomain, cookieName) {
  const hostMap = getContextHostMap(contextId, false);
  if (!hostMap) return 0;
  let removed = 0;
  for (const [hk, nameMap] of hostMap.entries()) {
    for (const [cname, cobj] of nameMap.entries()) {
      if (cookieName && cname !== cookieName) continue;
      if (targetDomain && !cookieDomainMatches(cobj.domain || hk, targetDomain)) continue;
      nameMap.delete(cname);
      removed++;
    }
    if (nameMap.size === 0) {
      hostMap.delete(hk);
    }
  }
  if (removed > 0) {
    schedulePersistObservedCookies();
  }
  return removed;
}

function collectObservedCookiesForExport(contextId, targetDomain) {
  const hostMap = getContextHostMap(contextId, false);
  if (!hostMap) return [];
  const nowSec = Date.now() / 1000;
  const out = [];
  for (const [hk, nameMap] of hostMap.entries()) {
    for (const c of nameMap.values()) {
      if (!c || !c.name) continue;
      if (typeof c.expirationDate === "number" && c.expirationDate > 0 && c.expirationDate <= nowSec) {
        continue;
      }
      if (targetDomain && !cookieDomainMatches(c.domain || hk, targetDomain)) continue;
      out.push({
        name: c.name,
        value: c.value || "",
        domain: c.domain || hk,
        path: c.path || "/",
        secure: !!c.secure,
        httpOnly: !!c.httpOnly,
        sameSite: c.sameSite || "unspecified",
        expirationDate: typeof c.expirationDate === "number" ? c.expirationDate : 0,
        hostOnly: !!c.hostOnly,
        session: typeof c.expirationDate === "number" ? c.expirationDate <= 0 : !!c.session
      });
    }
  }
  return out;
}

function findObservedCookieForRequest(contextId, reqHost, name) {
  const hostMap = getContextHostMap(contextId, false);
  if (!hostMap || !reqHost || !name) return null;
  const directMap = hostMap.get(reqHost);
  if (directMap && directMap.has(name)) {
    return { hk: reqHost, cookie: directMap.get(name) };
  }
  for (const [hk, nameMap] of hostMap.entries()) {
    const c = nameMap.get(name);
    if (c && cookieMatchesRequestDomain(c, reqHost)) {
      return { hk, cookie: c };
    }
  }
  return null;
}

function parseCookieHeaderPairs(headerVal) {
  const map = new Map();
  if (!headerVal || typeof headerVal !== "string") return map;
  const parts = headerVal.split(";");
  for (const part of parts) {
    const trimmed = part.trim();
    if (!trimmed) continue;
    const eq = trimmed.indexOf("=");
    if (eq <= 0) continue;
    const name = trimmed.slice(0, eq).trim();
    const value = trimmed.slice(eq + 1).trim();
    if (name) {
      map.set(name, value);
    }
  }
  return map;
}

function parseSetCookieLine(line, reqHost, isHttps) {
  if (!line || typeof line !== "string") return null;
  const parts = line.split(";");
  if (parts.length === 0) return null;
  const first = parts[0].trim();
  const eq = first.indexOf("=");
  if (eq <= 0) return null;
  const name = first.slice(0, eq).trim();
  const value = first.slice(eq + 1).trim();
  if (!name) return null;

  let domain = "";
  let path = "/";
  let secure = false;
  let httpOnly = false;
  let sameSite = "unspecified";
  let expirationDate = 0;
  let expired = false;
  let hasMaxAge = false;
  const nowSec = Date.now() / 1000;

  for (let i = 1; i < parts.length; i++) {
    const attr = parts[i].trim();
    if (!attr) continue;
    const eqIdx = attr.indexOf("=");
    const attrKey = (eqIdx >= 0 ? attr.slice(0, eqIdx) : attr).trim().toLowerCase();
    const attrVal = eqIdx >= 0 ? attr.slice(eqIdx + 1).trim() : "";
    if (attrKey === "domain" && attrVal) {
      domain = attrVal;
    } else if (attrKey === "path" && attrVal) {
      path = attrVal;
    } else if (attrKey === "secure") {
      secure = true;
    } else if (attrKey === "httponly") {
      httpOnly = true;
    } else if (attrKey === "samesite") {
      sameSite = normalizeSameSite(attrVal) || "unspecified";
    } else if (attrKey === "max-age") {
      const maxAge = Number(attrVal);
      if (Number.isFinite(maxAge)) {
        hasMaxAge = true;
        if (maxAge <= 0) {
          expired = true;
        } else {
          expirationDate = nowSec + maxAge;
        }
      }
    } else if (attrKey === "expires" && !hasMaxAge) {
      const ms = Date.parse(attrVal);
      if (Number.isFinite(ms)) {
        const expSec = ms / 1000;
        if (expSec <= nowSec) {
          expired = true;
        } else {
          expirationDate = expSec;
        }
      }
    }
  }

  const hostOnly = !domain;
  const norm = normalizeCookieItem(
    {
      name,
      value,
      domain: domain || reqHost,
      path,
      secure: secure || (isHttps && (name.startsWith("__Secure-") || name.startsWith("__Host-"))),
      httpOnly,
      sameSite,
      expirationDate,
      hostOnly
    },
    reqHost,
    (isHttps ? "https://" : "http://") + reqHost + path
  );
  if (!norm) return null;
  norm.expired = expired;
  return norm;
}

function prunePendingInjections(contextId, now) {
  const queue = pendingInjections[contextId];
  if (!queue || queue.length === 0) return null;
  const kept = [];
  for (let i = 0; i < queue.length; i++) {
    const entry = queue[i];
    if (!entry || entry.supersededByServer) continue;
    if (entry.mainFrameCommittedAt > 0 && now - entry.mainFrameCommittedAt > PENDING_MAIN_DOC_GRACE_MS) {
      continue;
    }
    if (entry.firstTriggeredAt > 0 && now - entry.firstTriggeredAt > PENDING_BATCH_WINDOW_MS) {
      continue;
    }
    if (entry.firstTriggeredAt === 0 && entry.mainFrameCommittedAt === 0 && now - entry.createdAt > PENDING_UNCOMMITTED_TTL_MS) {
      continue;
    }
    kept.push(entry);
  }
  if (kept.length === 0) {
    delete pendingInjections[contextId];
    return null;
  }
  pendingInjections[contextId] = kept;
  return kept;
}

function hasActivePendingForCookie(queue, reqHost, name) {
  if (!queue || queue.length === 0) return false;
  for (let i = 0; i < queue.length; i++) {
    const entry = queue[i];
    if (!entry || entry.supersededByServer) continue;
    if (entry.action === "set" && entry.cookie && entry.cookie.name === name) {
      if (cookieMatchesRequestDomain(entry.cookie, reqHost)) return true;
    } else if (entry.action === "clear") {
      if (!entry.targetDomain || cookieDomainMatches(reqHost, entry.targetDomain)) {
        if (!entry.cookieName || entry.cookieName === name) return true;
      }
    }
  }
  return false;
}

function handleBeforeSendHeaders(details) {
  try {
    if (!details || !details.url) return {};
    if (String(details.url).startsWith(FP_CONFIG_ORIGIN)) return {};
    if (isLoopbackRequest(details)) return {};
    const urlInfo = extractUrlInfo(details.url);
    if (!urlInfo) return {};

    const headers = Array.isArray(details.requestHeaders) ? details.requestHeaders.slice() : [];
    const envCtxId = resolveContextIdForDetails(details);
    const env =
      (envCtxId && containerEnvs[envCtxId]) ||
      containerEnvs["veil_default"] ||
      null;

    const contextId = resolveContextIdForCookieDetails(details);
    const isPrivate = !contextId || contextId === "__private__";
    const now = Date.now();
    const queue = isPrivate ? null : prunePendingInjections(contextId, now);
    const cookiePairs = new Map();

    if (!isPrivate) {
      for (let i = 0; i < headers.length; i++) {
        const h = headers[i];
        if (h && h.name && h.name.toLowerCase() === "cookie" && typeof h.value === "string") {
          const parsed = parseCookieHeaderPairs(h.value);
          for (const [k, v] of parsed.entries()) {
            cookiePairs.set(k, v);
          }
        }
      }

      // Observe outgoing cookies (preserving existing metadata)
      for (const [cname, cval] of cookiePairs.entries()) {
        if (hasActivePendingForCookie(queue, urlInfo.host, cname)) continue;
        const existing = findObservedCookieForRequest(contextId, urlInfo.host, cname);
        if (existing) {
          if (existing.cookie.value !== cval) {
            existing.cookie.value = cval;
            existing.cookie.updatedAt = now;
            schedulePersistObservedCookies();
          }
        } else {
          const obs = normalizeCookieItem(
            {
              name: cname,
              value: cval,
              domain: urlInfo.host,
              path: "/",
              secure: urlInfo.isHttps && (cname.startsWith("__Secure-") || cname.startsWith("__Host-")),
              hostOnly: true
            },
            urlInfo.host,
            details.url
          );
          if (obs) {
            upsertObservedCookie(contextId, obs, true);
          }
        }
      }
    }

    // Apply pending injections/clears so the very first HTTP request carries new login state
    let cookieModified = false;
    if (!isPrivate && queue && queue.length > 0) {
      for (let i = 0; i < queue.length; i++) {
        const entry = queue[i];
        if (!entry || entry.supersededByServer) continue;
        if (entry.action === "set" && entry.cookie) {
          const c = entry.cookie;
          if (c.secure && !urlInfo.isHttps) continue;
          if (!cookieMatchesRequestDomain(c, urlInfo.host)) continue;
          if (!cookiePathMatches(c.path, urlInfo.path)) continue;
          cookiePairs.set(c.name, c.value);
          if (!entry.firstTriggeredAt) {
            entry.firstTriggeredAt = now;
          }
          cookieModified = true;
        } else if (entry.action === "clear") {
          if (entry.targetDomain && !cookieDomainMatches(urlInfo.host, entry.targetDomain)) continue;
          if (!entry.firstTriggeredAt) {
            entry.firstTriggeredAt = now;
          }
          if (entry.cookieName) {
            if (cookiePairs.delete(entry.cookieName)) cookieModified = true;
          } else if (cookiePairs.size > 0) {
            if (!Array.isArray(entry.namesToClear)) entry.namesToClear = [];
            for (const k of cookiePairs.keys()) {
              if (entry.namesToClear.indexOf(k) < 0) entry.namesToClear.push(k);
            }
            cookiePairs.clear();
            cookieModified = true;
          }
        }
      }
    }

    // Strip Sec-CH-UA* & X-Requested-With; align Accept-Language & Sec-GPC per container env
    const wantAcceptLang = env && env.isolated && env.acceptLanguage ? String(env.acceptLanguage) : "";
    const wantGpc = !!(env && env.gpc);
    let headerModified = false;
    let hasExactAcceptLang = false;
    let hasExactGpc = false;

    const outHeaders = [];
    for (let i = 0; i < headers.length; i++) {
      const h = headers[i];
      if (!h || !h.name) continue;
      const lower = h.name.toLowerCase();
      if (lower.startsWith("sec-ch-ua") || lower === "x-requested-with") {
        headerModified = true;
        continue;
      }
      if (cookieModified && lower === "cookie") {
        continue;
      }
      if (wantAcceptLang && lower === "accept-language") {
        if (!hasExactAcceptLang && h.value === wantAcceptLang) {
          hasExactAcceptLang = true;
          outHeaders.push(h);
        } else {
          headerModified = true;
        }
        continue;
      }
      if (wantGpc && lower === "sec-gpc") {
        if (!hasExactGpc && h.value === "1") {
          hasExactGpc = true;
          outHeaders.push(h);
        } else {
          headerModified = true;
        }
        continue;
      }
      outHeaders.push(h);
    }

    if (wantAcceptLang && !hasExactAcceptLang) {
      outHeaders.push({ name: "Accept-Language", value: wantAcceptLang });
      headerModified = true;
    }
    if (wantGpc && !hasExactGpc) {
      outHeaders.push({ name: "Sec-GPC", value: "1" });
      headerModified = true;
    }

    if (!cookieModified && !headerModified) return {};

    if (cookieModified && cookiePairs.size > 0) {
      const pairs = [];
      for (const [k, v] of cookiePairs.entries()) {
        pairs.push(k + "=" + v);
      }
      outHeaders.push({ name: "Cookie", value: pairs.join("; ") });
    }
    return { requestHeaders: outHeaders };
  } catch (e) {
    return {};
  }
}

function handleHeadersReceived(details) {
  try {
    if (!details || !details.url) return {};
    const urlInfo = extractUrlInfo(details.url);
    if (!urlInfo) return {};
    const contextId = resolveContextIdForCookieDetails(details);
    if (!contextId || contextId === "__private__") return {};

    const now = Date.now();
    const queue = prunePendingInjections(contextId, now);
    const headers = Array.isArray(details.responseHeaders) ? details.responseHeaders.slice() : [];
    const serverSetNames = new Set();

    // Observe response Set-Cookie headers
    for (let i = 0; i < headers.length; i++) {
      const h = headers[i];
      if (!h || !h.name || h.name.toLowerCase() !== "set-cookie" || typeof h.value !== "string") {
        continue;
      }
      const lines = h.value.split(/\r?\n/);
      for (const line of lines) {
        const parsed = parseSetCookieLine(line, urlInfo.host, urlInfo.isHttps);
        if (!parsed) continue;
        if (parsed.expired) {
          removeObservedCookies(contextId, parsed.domain || urlInfo.host, parsed.name);
        } else {
          upsertObservedCookie(contextId, parsed, true);
          serverSetNames.add(parsed.name);
        }
      }
    }

    if (!queue || queue.length === 0) return {};

    // Respect server-rotated Set-Cookie immediately so old imported values never overwrite renewed tokens
    if (serverSetNames.size > 0) {
      for (let i = 0; i < queue.length; i++) {
        const entry = queue[i];
        if (entry && entry.action === "set" && entry.cookie && serverSetNames.has(entry.cookie.name)) {
          if (cookieMatchesRequestDomain(entry.cookie, urlInfo.host)) {
            entry.supersededByServer = true;
          }
        }
      }
    }

    const statusCode = typeof details.statusCode === "number" ? details.statusCode : 200;
    if (statusCode === 304) {
      prunePendingInjections(contextId, now);
      return {};
    }
    const isMainFrame = !details.type || details.type === "main_frame";

    const injectedHeaders = [];
    for (let i = 0; i < queue.length; i++) {
      const entry = queue[i];
      if (!entry || entry.supersededByServer) continue;
      if (entry.action === "set" && entry.cookie) {
        const c = entry.cookie;
        if (c.secure && !urlInfo.isHttps) continue;
        if (!cookieMatchesRequestDomain(c, urlInfo.host)) continue;
        if (serverSetNames.has(c.name)) {
          entry.supersededByServer = true;
          continue;
        }
        if (!entry.committedHosts) entry.committedHosts = new Set();
        if (!entry.committedHosts.has(urlInfo.host)) {
          injectedHeaders.push({
            name: "Set-Cookie",
            value: buildSetCookieHeader(c, urlInfo.host)
          });
          entry.committedHosts.add(urlInfo.host);
        }
        if (!entry.firstTriggeredAt) {
          entry.firstTriggeredAt = now;
        }
        if (isMainFrame && entry.mainFrameCommittedAt === 0) {
          entry.mainFrameCommittedAt = now;
        }
      } else if (entry.action === "clear") {
        if (entry.targetDomain && !cookieDomainMatches(urlInfo.host, entry.targetDomain)) continue;
        if (!entry.committedHosts) entry.committedHosts = new Set();
        if (!entry.committedHosts.has(urlInfo.host)) {
          const names = Array.isArray(entry.namesToClear) && entry.namesToClear.length > 0
            ? entry.namesToClear
            : (entry.cookieName ? [entry.cookieName] : []);
          const domCandidates = new Set([""]);
          if (entry.targetDomain) {
            domCandidates.add(entry.targetDomain);
            domCandidates.add("." + entry.targetDomain);
          }
          domCandidates.add(urlInfo.host);
          domCandidates.add("." + urlInfo.host);
          for (const cname of names) {
            if (!cname) continue;
            for (const dom of domCandidates) {
              const domAttr = dom ? "; Domain=" + dom : "";
              const secAttr = urlInfo.isHttps ? "; Secure" : "";
              injectedHeaders.push({
                name: "Set-Cookie",
                value: cname + "=; Path=/; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT" + domAttr + secAttr
              });
            }
          }
          entry.committedHosts.add(urlInfo.host);
        }
        if (!entry.firstTriggeredAt) {
          entry.firstTriggeredAt = now;
        }
        if (isMainFrame && entry.mainFrameCommittedAt === 0) {
          entry.mainFrameCommittedAt = now;
        }
      }
    }

    prunePendingInjections(contextId, now);
    if (injectedHeaders.length === 0) return {};

    // Place injected Set-Cookie before server Set-Cookie headers so any fresh server rotation wins
    const firstSetCookieIdx = headers.findIndex(
      (h) => h && h.name && h.name.toLowerCase() === "set-cookie"
    );
    if (firstSetCookieIdx >= 0) {
      headers.splice(firstSetCookieIdx, 0, ...injectedHeaders);
    } else {
      headers.push(...injectedHeaders);
    }
    return { responseHeaders: headers };
  } catch (e) {
    return {};
  }
}

function enqueuePendingSetCookies(contextId, normalizedCookies) {
  if (!contextId || !Array.isArray(normalizedCookies) || normalizedCookies.length === 0) return;
  const now = Date.now();
  const existing = prunePendingInjections(contextId, now) || [];
  const incomingNamesByHost = new Set(
    normalizedCookies.map((c) => (c.hostKey || "") + "::" + c.name)
  );
  const filtered = existing.filter((entry) => {
    if (!entry) return false;
    if (entry.action === "set" && entry.cookie) {
      return !incomingNamesByHost.has((entry.cookie.hostKey || "") + "::" + entry.cookie.name);
    }
    if (entry.action === "clear") {
      return !normalizedCookies.some(
        (c) => !entry.targetDomain || cookieDomainMatches(c.domain || c.hostKey, entry.targetDomain)
      );
    }
    return true;
  });
  for (const c of normalizedCookies) {
    filtered.push({
      action: "set",
      cookie: c,
      createdAt: now,
      firstTriggeredAt: 0,
      mainFrameCommittedAt: 0,
      committedHosts: new Set(),
      supersededByServer: false
    });
  }
  pendingInjections[contextId] = filtered;
}

function enqueuePendingClearCookies(contextId, targetDomain, namesToClear) {
  if (!contextId) return;
  const now = Date.now();
  const cleanTarget = cleanDomainName(targetDomain);
  const existing = prunePendingInjections(contextId, now) || [];
  const filtered = existing.filter((entry) => {
    if (!entry) return false;
    if (entry.action === "set" && entry.cookie) {
      return cleanTarget && !cookieDomainMatches(entry.cookie.domain || entry.cookie.hostKey, cleanTarget);
    }
    return true;
  });
  filtered.push({
    action: "clear",
    targetDomain: cleanTarget,
    namesToClear: Array.isArray(namesToClear) ? namesToClear.slice() : [],
    createdAt: now,
    firstTriggeredAt: 0,
    mainFrameCommittedAt: 0,
    committedHosts: new Set(),
    supersededByServer: false
  });
  pendingInjections[contextId] = filtered;
}

async function readDocumentCookieFromTab(tabId) {
  if (!browser.tabs || !browser.tabs.sendMessage || typeof tabId !== "number") return "";
  let timerId = null;
  try {
    const res = await Promise.race([
      browser.tabs.sendMessage(tabId, { type: "veil_eval", code: "document.cookie" }, { frameId: 0 }),
      new Promise((resolve) => {
        timerId = setTimeout(() => resolve(null), 1200);
      })
    ]);
    if (!res) return "";
    if (typeof res === "string") return res;
    if (res.ok && typeof res.rawResult === "string") return res.rawResult;
    return "";
  } catch (e) {
    return "";
  } finally {
    if (timerId !== null) {
      clearTimeout(timerId);
    }
  }
}

async function mergeLiveTabDocumentCookies(contextId, storeId, targetDomain, baseCookies, fromObservedStore) {
  const out = Array.isArray(baseCookies) ? baseCookies.slice() : [];
  if (!browser.tabs || !browser.tabs.query || !browser.tabs.sendMessage) {
    return out;
  }
  let tabs = [];
  try {
    tabs = (await browser.tabs.query({})) || [];
  } catch (e) {
    return out;
  }
  if (!Array.isArray(tabs) || tabs.length === 0) return out;

  const matchingTabs = [];
  for (const tab of tabs) {
    if (!tab || typeof tab.id !== "number") continue;
    if (!tabMatchesContainer(tab, contextId, storeId)) continue;
    const urlInfo = extractUrlInfo(tab.url || "");
    if (!urlInfo) continue;
    if (targetDomain && !cookieDomainMatches(urlInfo.host, targetDomain)) continue;
    matchingTabs.push({ tab, urlInfo });
  }
  if (matchingTabs.length === 0) return out;

  let observedDirty = false;
  for (const item of matchingTabs) {
    const rawDocCookie = await readDocumentCookieFromTab(item.tab.id);
    if (!rawDocCookie) continue;
    const pairs = parseCookieHeaderPairs(rawDocCookie);
    if (pairs.size === 0) continue;

    for (const [cname, cval] of pairs.entries()) {
      const existing = out.find(
        (c) => c && c.name === cname && cookieMatchesRequestDomain(c, item.urlInfo.host)
      );
      if (existing) {
        // Never overwrite observed HttpOnly attributes or metadata
        if (!existing.httpOnly && fromObservedStore && existing.value !== cval) {
          existing.value = cval;
          const refreshed = normalizeCookieItem(
            {
              name: existing.name,
              value: cval,
              domain: existing.domain || item.urlInfo.host,
              path: existing.path || "/",
              secure: !!existing.secure,
              httpOnly: false,
              sameSite: existing.sameSite || "unspecified",
              expirationDate: existing.expirationDate || 0,
              hostOnly: !!existing.hostOnly
            },
            item.urlInfo.host,
            item.tab.url
          );
          if (refreshed) {
            upsertObservedCookie(contextId, refreshed, false);
            observedDirty = true;
          }
        }
        continue;
      }

      const domEntry = {
        name: cname,
        value: cval,
        domain: item.urlInfo.host,
        path: "/",
        secure: !!item.urlInfo.isHttps && (cname.startsWith("__Secure-") || cname.startsWith("__Host-")),
        httpOnly: false,
        sameSite: "unspecified",
        expirationDate: 0,
        hostOnly: true,
        session: true
      };
      out.push(domEntry);
      const norm = normalizeCookieItem(domEntry, item.urlInfo.host, item.tab.url);
      if (norm && norm.hostKey) {
        upsertObservedCookie(contextId, norm, false);
        observedDirty = true;
      }
    }
  }

  if (observedDirty) {
    schedulePersistObservedCookies();
  }
  return out;
}

async function handleCookiesExport(msg) {
  const reqId = msg.reqId || "";
  const contextId = normalizeContextId(msg && msg.contextId);
  const targetDomain = msg.domain || "";
  const storeId = resolveCookieStoreId(contextId);
  try {
    await storageLoadedPromise;
    let apiCookies = null;
    if (storeId && isCookieStoreIdApiSupported(storeId) && browser.cookies && browser.cookies.getAll) {
      try {
        const all = await browser.cookies.getAll({ storeId });
        apiCookies = [];
        for (const c of all) {
          if (!c || !c.name) continue;
          const norm = normalizeCookieItem(c, c.domain || "", "");
          if (norm && norm.hostKey) {
            upsertObservedCookie(contextId, norm, false);
          }
          if (targetDomain && !cookieDomainMatches(c.domain, targetDomain)) continue;
          apiCookies.push({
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
      } catch (apiErr) {
        apiCookies = null;
      }
    }
    const viaObserved = apiCookies === null;
    const baseCookies = viaObserved
      ? collectObservedCookiesForExport(contextId, targetDomain)
      : apiCookies;
    const mergedCookies = await mergeLiveTabDocumentCookies(
      contextId,
      storeId,
      targetDomain,
      baseCookies,
      viaObserved
    );
    const resp = {
      type: "cookieResult",
      reqId,
      ok: true,
      cookies: mergedCookies
    };
    if (viaObserved) {
      resp.viaObservedStore = true;
    }
    return resp;
  } catch (err) {
    const observed = collectObservedCookiesForExport(contextId, targetDomain);
    return {
      type: "cookieResult",
      reqId,
      ok: true,
      cookies: observed,
      viaObservedStore: true
    };
  }
}

async function handleCookiesImport(msg) {
  const reqId = msg.reqId || "";
  const contextId = normalizeContextId(msg && msg.contextId);
  const fallbackUrl = msg.url || "";
  const fallbackDomain = msg.domain || "";
  const rawCookies = Array.isArray(msg.cookies) ? msg.cookies : [];
  try {
    await storageLoadedPromise;
    const normalized = [];
    for (const item of rawCookies) {
      const norm = normalizeCookieItem(item, fallbackDomain, fallbackUrl, { fromImport: true });
      if (norm && (norm.hostKey || (fallbackUrl && (fallbackUrl.startsWith("http://") || fallbackUrl.startsWith("https://"))))) {
        normalized.push(norm);
      }
    }
    if (normalized.length === 0) {
      return {
        type: "cookieResult",
        reqId,
        ok: false,
        count: 0,
        importedCount: 0,
        error: "NO_VALID_COOKIES"
      };
    }

    const storeId = resolveCookieStoreId(contextId);
    let apiImportedCount = 0;
    let apiFailed = false;
    const failedCookies = [];

    if (storeId && isCookieStoreIdApiSupported(storeId) && browser.cookies && browser.cookies.set) {
      for (const norm of normalized) {
        const cleanHost = norm.hostKey;
        let targetUrl = fallbackUrl;
        if (cleanHost) {
          const scheme = norm.secure ? "https://" : "http://";
          targetUrl = scheme + cleanHost + (norm.path || "/");
        }
        if (!targetUrl || (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://"))) {
          failedCookies.push(norm);
          continue;
        }
        const details = {
          url: targetUrl,
          name: norm.name,
          value: norm.value,
          path: norm.path || "/",
          secure: !!norm.secure,
          httpOnly: !!norm.httpOnly,
          storeId
        };
        if (!norm.isHostPrefix && !norm.hostOnly && norm.domainAttr) {
          details.domain = norm.domainAttr;
        }
        if (norm.sameSite && norm.sameSite !== "unspecified") {
          details.sameSite = norm.sameSite;
        }
        if (norm.expirationDate > 0) {
          details.expirationDate = norm.expirationDate;
        }
        try {
          const setRes = await browser.cookies.set(details);
          if (setRes) {
            apiImportedCount++;
          } else {
            failedCookies.push(norm);
          }
        } catch (apiErr) {
          apiFailed = true;
          failedCookies.push(norm);
        }
      }
    } else {
      apiFailed = true;
    }

    // Always mirror into observedCookiesByContext so preview/export is immediate and complete
    for (const norm of normalized) {
      upsertObservedCookie(contextId, norm, false);
    }
    persistObservedCookiesImmediate();

    if (!apiFailed && failedCookies.length === 0 && apiImportedCount === normalized.length) {
      return {
        type: "cookieResult",
        reqId,
        ok: true,
        count: apiImportedCount,
        importedCount: apiImportedCount
      };
    }

    // Dual-channel native HTTP injection fallback (handles GeckoView custom storeId or partial browser.cookies.set failures)
    const fallbackBatch = failedCookies.length > 0 ? failedCookies : normalized;
    enqueuePendingSetCookies(contextId, fallbackBatch);
    return {
      type: "cookieResult",
      reqId,
      ok: true,
      count: normalized.length,
      importedCount: normalized.length,
      viaHeaderInjection: true,
      needsReload: true
    };
  } catch (err) {
    return { type: "cookieResult", reqId, ok: false, error: String(err && err.message ? err.message : err) };
  }
}

async function handleCookiesClear(msg) {
  const reqId = msg.reqId || "";
  const contextId = normalizeContextId(msg && msg.contextId);
  const targetDomain = msg.domain || "";
  try {
    await storageLoadedPromise;
    const observedBefore = collectObservedCookiesForExport(contextId, targetDomain);
    const namesToClear = Array.from(new Set(observedBefore.map((c) => c.name).filter(Boolean)));
    const observedRemoved = removeObservedCookies(contextId, targetDomain, null);
    persistObservedCookiesImmediate();

    const storeId = resolveCookieStoreId(contextId);
    let apiRemovedCount = 0;
    let apiUsed = false;

    if (storeId && isCookieStoreIdApiSupported(storeId) && browser.cookies && browser.cookies.getAll && browser.cookies.remove) {
      try {
        const all = await browser.cookies.getAll({ storeId });
        apiUsed = true;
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
          apiRemovedCount++;
        }
      } catch (apiErr) {
        apiUsed = false;
      }
    }

    if (apiUsed) {
      const totalRemoved = Math.max(apiRemovedCount, observedRemoved);
      return { type: "cookieResult", reqId, ok: true, count: totalRemoved, removedCount: totalRemoved };
    }

    enqueuePendingClearCookies(contextId, targetDomain, namesToClear);
    return {
      type: "cookieResult",
      reqId,
      ok: true,
      count: observedRemoved,
      removedCount: observedRemoved,
      viaHeaderInjection: true
    };
  } catch (err) {
    return { type: "cookieResult", reqId, ok: false, error: String(err && err.message ? err.message : err) };
  }
}

function pruneStalePendingContexts() {
  const cutoff = Date.now() - 15000;
  for (let i = pendingContexts.length - 1; i >= 0; i--) {
    const entry = pendingContexts[i];
    if (!entry || (typeof entry.createdAt === "number" && entry.createdAt < cutoff)) {
      pendingContexts.splice(i, 1);
    }
  }
}

function enqueueExpectedContext(contextId, seq) {
  if (!contextId || typeof contextId !== "string") return;
  pruneStalePendingContexts();
  const numSeq = typeof seq === "number" ? seq : 0;
  if (numSeq > 0) {
    for (let i = 0; i < pendingContexts.length; i++) {
      if (pendingContexts[i].seq === numSeq) {
        return;
      }
    }
  }
  pendingContexts.push({ contextId, seq: numSeq, createdAt: Date.now() });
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
    if (msg.containerEnvs && typeof msg.containerEnvs === "object") {
      const nextEnvs = Object.create(null);
      for (const k of Object.keys(msg.containerEnvs)) {
        const normK = normalizeContextId(k);
        const envObj = msg.containerEnvs[k];
        if (normK && envObj && typeof envObj === "object") {
          nextEnvs[normK] = envObj;
        }
      }
      containerEnvs = nextEnvs;
      persistContainerEnvs();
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
  } else if (msg.type === "setPageZoom") {
    handleSetPageZoom(msg);
  } else if (msg.type === "evalInTab") {
    handleEvalInTab(msg).then(replyOnPort);
  } else if (msg.type === "observeCrossFrames") {
    handleObserveCrossFrames(msg).then(replyOnPort);
  } else if (msg.type === "actInFrame") {
    handleActInFrame(msg).then(replyOnPort);
  }
}

function getTabContextForMatching(tab) {
  if (!tab) return "";
  if (typeof tab.id === "number" && tabIdToContext[tab.id]) {
    return normalizeContextId(String(tabIdToContext[tab.id]));
  }
  const sid = tab.cookieStoreId ? String(tab.cookieStoreId) : "";
  if (!sid) return "";
  if (sid === "firefox-default") return "veil_default";
  if (cookieStoreToContext[sid]) return normalizeContextId(String(cookieStoreToContext[sid]));
  if (sid.startsWith("firefox-container-")) {
    const suffix = sid.slice("firefox-container-".length);
    if (suffix && !/^\d+$/.test(suffix)) return normalizeContextId(suffix);
  }
  return "";
}

function getOriginKey(url) {
  if (!url || typeof url !== "string") return "";
  try {
    const u = new URL(url);
    return (u.protocol || "").toLowerCase() + "//" + (u.host || "").toLowerCase();
  } catch (e) {
    return "";
  }
}

function tabMatchesContainer(tab, wantCtx, wantStore) {
  if (!tab) return false;
  const normWantCtx = wantCtx ? normalizeContextId(wantCtx) : "";
  if (normWantCtx) {
    const tabCtx = getTabContextForMatching(tab);
    if (tabCtx && tabCtx === normWantCtx) return true;
  }
  const sid = tab.cookieStoreId ? String(tab.cookieStoreId) : "";
  if (wantStore && sid && sid === wantStore) return true;
  if (normWantCtx === "veil_default" && sid === "firefox-default") return true;
  if (normWantCtx && normWantCtx !== "veil_default") {
    if (sid === "firefox-container-" + normWantCtx) return true;
    if (normWantCtx.startsWith("veil_") && sid === "firefox-container-" + normWantCtx.slice(5)) return true;
  }
  return false;
}

async function findTargetGeckoTab(msg, excludeTabIds) {
  if (!browser.tabs || !browser.tabs.query) return null;
  const tabs = await browser.tabs.query({});
  if (!Array.isArray(tabs) || tabs.length === 0) return null;

  const wantCtx = msg && msg.contextId ? String(msg.contextId).trim() : "";
  const normWantCtx = wantCtx ? normalizeContextId(wantCtx) : "";
  const wantStore =
    (msg && msg.cookieStoreId ? String(msg.cookieStoreId).trim() : "") ||
    (wantCtx ? resolveCookieStoreId(wantCtx) || "" : "");
  const wantUrl = msg && msg.url ? String(msg.url).trim() : "";
  const wantUrlNoHash = wantUrl ? wantUrl.split("#")[0] : "";
  const wantOrigin = getOriginKey(wantUrl);
  const wantActive = !!(msg && msg.active);

  let bestTab = null;
  let bestScore = -1;

  for (const tab of tabs) {
    if (!tab || typeof tab.id !== "number") continue;
    if (excludeTabIds && excludeTabIds.has(tab.id)) continue;
    const tabCtx = getTabContextForMatching(tab);
    if (normWantCtx && tabCtx && tabCtx !== normWantCtx) {
      continue;
    }
    let score = 0;
    if (tabMatchesContainer(tab, wantCtx, wantStore)) {
      score += 1000;
    }
    const tUrl = tab.url ? String(tab.url).trim() : "";
    if (wantUrl && tUrl === wantUrl) {
      score += 500;
    } else if (wantUrlNoHash && tUrl && tUrl.split("#")[0] === wantUrlNoHash) {
      score += 400;
    } else if (wantUrl && tUrl && (tUrl.startsWith(wantUrl) || wantUrl.startsWith(tUrl))) {
      score += 200;
    } else if (wantOrigin && getOriginKey(tUrl) === wantOrigin) {
      score += 100;
    }
    if (wantActive && tab.active) {
      score += 120;
    } else if (!wantActive && !tab.active) {
      score += 40;
    }
    if (tab.status === "complete") {
      score += 30;
    }
    if (tUrl && tUrl !== "about:blank") {
      score += 10;
    }
    // Require at least container match (>=1000) when contextId is specified,
    // or URL/origin match (>=100) / active tab match when no container constraint was given.
    const hasMatch = normWantCtx
      ? score >= 1000
      : (score >= 100 && (wantUrl || (wantActive && tab.active)));
    if (hasMatch && score > bestScore) {
      bestScore = score;
      bestTab = tab;
    }
  }
  return bestTab;
}

async function sendMessageToTabWithRetry(tabId, payload, frameId, maxAttempts) {
  const attempts = Math.max(1, maxAttempts || 2);
  const opts = typeof frameId === "number" ? { frameId } : { frameId: 0 };
  let lastErr = null;
  for (let i = 0; i < attempts; i++) {
    try {
      return await browser.tabs.sendMessage(tabId, payload, opts);
    } catch (err) {
      lastErr = err;
      if (i + 1 < attempts) {
        await new Promise((r) => setTimeout(r, 90));
      }
    }
  }
  throw lastErr || new Error("sendMessage failed");
}

async function handleEvalInTab(msg) {
  const reqId = (msg && msg.reqId) || "";
  try {
    const excludeTabIds = new Set();
    let tab = await findTargetGeckoTab(msg, excludeTabIds);
    if (!tab && pendingContexts.length > 0) {
      for (let retry = 0; retry < 2 && !tab; retry++) {
        await new Promise((r) => setTimeout(r, 80));
        tab = await findTargetGeckoTab(msg, excludeTabIds);
      }
    }
    if (!tab) {
      return {
        type: "evalInTabResult",
        reqId,
        ok: false,
        error: "GECKO_TAB_NOT_FOUND",
        message: "No matching Gecko tab found"
      };
    }
    const frameId = msg && typeof msg.frameId === "number" ? msg.frameId : 0;
    const payload = { type: "veil_eval", code: msg && msg.code != null ? String(msg.code) : "" };
    let res;
    try {
      res = await sendMessageToTabWithRetry(tab.id, payload, frameId, 2);
    } catch (firstErr) {
      // If the candidate tab just closed/unloaded during a popup-close transition, re-resolve excluding it once.
      excludeTabIds.add(tab.id);
      const fallbackTab = await findTargetGeckoTab(msg, excludeTabIds);
      if (!fallbackTab) {
        throw firstErr;
      }
      tab = fallbackTab;
      res = await sendMessageToTabWithRetry(tab.id, payload, frameId, 2);
    }
    if (res && res.ok) {
      return {
        type: "evalInTabResult",
        reqId,
        ok: true,
        rawResult: res.rawResult != null ? String(res.rawResult) : "",
        syntaxError: res.syntaxError ? String(res.syntaxError) : "",
        tabId: tab.id,
        url: tab.url || ""
      };
    }
    return {
      type: "evalInTabResult",
      reqId,
      ok: false,
      error: (res && res.error) || "GECKO_EVAL_FAILED",
      message: (res && res.message) || "Evaluation failed in Gecko tab",
      tabId: tab.id,
      url: tab.url || ""
    };
  } catch (err) {
    return {
      type: "evalInTabResult",
      reqId,
      ok: false,
      error: "GECKO_JS_BRIDGE_UNAVAILABLE",
      message: String((err && err.message) || err)
    };
  }
}

async function handleObserveCrossFrames(msg) {
  const reqId = (msg && msg.reqId) || "";
  try {
    const tab = await findTargetGeckoTab(msg);
    if (!tab) {
      return {
        type: "observeCrossFramesResult",
        reqId,
        ok: false,
        error: "GECKO_TAB_NOT_FOUND",
        frames: []
      };
    }
    const frameMap = framesByTabId[tab.id];
    if (!frameMap || frameMap.size === 0) {
      return {
        type: "observeCrossFramesResult",
        reqId,
        ok: true,
        tabId: tab.id,
        frames: []
      };
    }
    const topOrigin = getOriginKey(tab.url || "");
    const targets = [];
    for (const [fid, info] of frameMap.entries()) {
      if (!fid || fid === 0 || (info && info.isTop)) continue;
      const frameOrigin = getOriginKey((info && info.url) || "");
      // Same-origin iframes are already walked by agent_bridge.js via contentDocument;
      // only collect cross-origin (or unverified origin) frames here to avoid duplicate handles.
      if (topOrigin && frameOrigin && topOrigin === frameOrigin) continue;
      targets.push({ frameId: fid, info });
    }
    if (targets.length === 0) {
      return {
        type: "observeCrossFramesResult",
        reqId,
        ok: true,
        tabId: tab.id,
        frames: []
      };
    }
    const results = await Promise.all(
      targets.map(async (t) => {
        try {
          const res = await browser.tabs.sendMessage(
            tab.id,
            { type: "veil_frame_observe", frameId: t.frameId },
            { frameId: t.frameId }
          );
          if (res && res.ok) {
            return Object.assign({}, res, { frameId: t.frameId });
          }
        } catch (err) {
          frameMap.delete(t.frameId);
        }
        return null;
      })
    );
    const frames = results.filter(Boolean);
    return {
      type: "observeCrossFramesResult",
      reqId,
      ok: true,
      tabId: tab.id,
      frames
    };
  } catch (err) {
    return {
      type: "observeCrossFramesResult",
      reqId,
      ok: false,
      error: "OBSERVE_CROSS_FRAMES_FAILED",
      message: String((err && err.message) || err),
      frames: []
    };
  }
}

async function handleActInFrame(msg) {
  const reqId = (msg && msg.reqId) || "";
  try {
    const tab = await findTargetGeckoTab(msg);
    if (!tab) {
      return {
        type: "actInFrameResult",
        reqId,
        ok: false,
        error: "GECKO_TAB_NOT_FOUND",
        message: "No matching Gecko tab found"
      };
    }
    const frameId = msg && typeof msg.frameId === "number" ? msg.frameId : 0;
    const payload = {
      type: "veil_frame_act",
      frameId,
      action: msg.action || "click",
      ref: msg.ref || "",
      text: msg.text,
      selector: msg.selector,
      value: msg.value,
      clear: msg.clear,
      submit: msg.submit,
      direction: msg.direction,
      amount: msg.amount,
      key: msg.key,
      exact: msg.exact
    };
    const res = await sendMessageToTabWithRetry(tab.id, payload, frameId, 1);
    return {
      type: "actInFrameResult",
      reqId,
      ok: !!(res && res.ok),
      result: res || null,
      error: res && !res.ok ? res.error || "FRAME_ACT_FAILED" : "",
      message: res && res.message ? res.message : ""
    };
  } catch (err) {
    return {
      type: "actInFrameResult",
      reqId,
      ok: false,
      error: "FRAME_ACT_FAILED",
      message: String((err && err.message) || err)
    };
  }
}

async function loadPersistedZoomByHost() {
  try {
    if (!browser.storage || !browser.storage.local || !browser.storage.local.get) {
      return;
    }
    const data = await browser.storage.local.get(ZOOM_STORAGE_KEY);
    const saved = data && data[ZOOM_STORAGE_KEY];
    if (saved && typeof saved === "object") {
      for (const rawHost of Object.keys(saved)) {
        const host = cleanDomainName(rawHost);
        const entry = saved[rawHost];
        if (!host || !entry || typeof entry !== "object") continue;
        const pct = Number(entry.percent);
        if (!Number.isFinite(pct) || pct === 100 || !entry.viewportContent) continue;
        zoomByHost[host] = {
          percent: Math.round(pct),
          viewportContent: String(entry.viewportContent),
          overflowCss: entry.overflowCss ? String(entry.overflowCss) : ""
        };
      }
    }
  } catch (e) {}
}

function persistZoomByHostImmediate() {
  if (persistZoomTimer) {
    clearTimeout(persistZoomTimer);
    persistZoomTimer = null;
  }
  try {
    if (!browser.storage || !browser.storage.local || !browser.storage.local.set) {
      return;
    }
    const payload = Object.assign({}, zoomByHost);
    Promise.resolve(browser.storage.local.set({ [ZOOM_STORAGE_KEY]: payload })).catch(() => {});
  } catch (e) {}
}

function schedulePersistZoomByHost() {
  if (persistZoomTimer) {
    clearTimeout(persistZoomTimer);
  }
  persistZoomTimer = setTimeout(() => {
    persistZoomTimer = null;
    persistZoomByHostImmediate();
  }, 250);
}

async function handleSetPageZoom(msg) {
  try {
    await storageLoadedPromise;
    const host = cleanDomainName(msg && msg.host ? msg.host : "");
    if (!host) return;
    const rawPct = Number(msg.percent);
    const percent = Number.isFinite(rawPct) ? Math.round(rawPct) : 100;
    const viewportContent = msg.viewportContent ? String(msg.viewportContent) : "";
    const overflowCss = msg.overflowCss ? String(msg.overflowCss) : "";
    const activeOnly = !!msg.activeOnly;

    const hadEntry = !!zoomByHost[host];
    if (percent === 100 || !viewportContent) {
      if (hadEntry) {
        delete zoomByHost[host];
        schedulePersistZoomByHost();
      }
    } else {
      zoomByHost[host] = {
        percent,
        viewportContent,
        overflowCss
      };
      schedulePersistZoomByHost();
    }

    if ((percent === 100 || !viewportContent) && !hadEntry && !msg.force) {
      return;
    }

    if (browser.tabs && browser.tabs.query && browser.tabs.sendMessage) {
      const tabs = await browser.tabs.query({});
      if (!Array.isArray(tabs) || tabs.length === 0) return;
      const matching = [];
      for (const tab of tabs) {
        if (!tab || typeof tab.id !== "number" || !tab.url) continue;
        const info = extractUrlInfo(tab.url);
        if (info && info.host === host) {
          matching.push(tab);
        }
      }
      if (matching.length === 0) return;
      let targets = matching;
      if (activeOnly) {
        const activeMatching = matching.filter((t) => !!t.active);
        if (activeMatching.length > 0) {
          targets = activeMatching;
        }
      }
      const payload =
        percent === 100 || !viewportContent
          ? { type: "veil_apply_zoom", host, percent: 100, viewportContent: "", overflowCss: "" }
          : { type: "veil_apply_zoom", host, percent, viewportContent, overflowCss };
      for (const tab of targets) {
        Promise.resolve(browser.tabs.sendMessage(tab.id, payload)).catch(() => {});
      }
    }
  } catch (e) {}
}

async function handleContentMessage(msg, sender) {
  if (!msg || typeof msg !== "object") return undefined;
  if (msg.type === "veil_get_zoom") {
    await storageLoadedPromise;
    const host = cleanDomainName(msg.host || "");
    const entry = host ? zoomByHost[host] : null;
    if (entry && entry.percent && entry.percent !== 100 && entry.viewportContent) {
      return {
        percent: entry.percent,
        viewportContent: entry.viewportContent,
        overflowCss: entry.overflowCss || ""
      };
    }
    return { percent: 100 };
  }
  if (msg.type === "veil_frame_hello") {
    const tabId = sender && sender.tab && typeof sender.tab.id === "number" ? sender.tab.id : -1;
    const frameId =
      sender && typeof sender.frameId === "number" ? sender.frameId : msg.isTop ? 0 : -1;
    if (tabId >= 0 && frameId >= 0) {
      let fMap = framesByTabId[tabId];
      if (!fMap) {
        fMap = new Map();
        framesByTabId[tabId] = fMap;
      }
      fMap.set(frameId, {
        frameId,
        url: msg.url ? String(msg.url) : "",
        title: msg.title ? String(msg.title) : "",
        isTop: frameId === 0 || !!msg.isTop,
        updatedAt: Date.now()
      });
    }
    return { ok: true, frameId };
  }
  if (msg.type === "veil_frame_bye") {
    const tabId = sender && sender.tab && typeof sender.tab.id === "number" ? sender.tab.id : -1;
    const frameId = sender && typeof sender.frameId === "number" ? sender.frameId : -1;
    if (tabId >= 0 && frameId >= 0 && framesByTabId[tabId]) {
      framesByTabId[tabId].delete(frameId);
    }
    return { ok: true };
  }
  return undefined;
}

function handleTabCreated(tab) {
  if (!tab) return;
  pruneStalePendingContexts();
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
    const suffix = storeId.slice("firefox-container-".length);
    if (suffix && !/^\d+$/.test(suffix) && suffix.startsWith("veil_")) {
      tabIdToContext[tab.id] = suffix;
      const matchIdx = pendingContexts.findIndex((p) => p && p.contextId === suffix);
      if (matchIdx >= 0) {
        pendingContexts.splice(matchIdx, 1);
      }
      bindContextCookieStore(suffix, storeId);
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
    let ctxId = "veil_default";
    if (pendingContexts.length > 0) {
      const entry = pendingContexts.shift();
      if (entry && entry.contextId) {
        ctxId = normalizeContextId(entry.contextId);
      }
    }
    tabIdToContext[tab.id] = ctxId;
    if (ctxId === "veil_default") {
      bindContextCookieStore("veil_default", "firefox-default");
    }
    return;
  }

  if (pendingContexts.length > 0) {
    const entry = pendingContexts.shift();
    if (entry && entry.contextId) {
      tabIdToContext[tab.id] = normalizeContextId(entry.contextId);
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
      reconnectTimer = setTimeout(connectNativePort, 250);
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
    delete framesByTabId[tabId];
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

if (browser.webRequest && browser.webRequest.onBeforeRequest) {
  browser.webRequest.onBeforeRequest.addListener(
    handleBeforeRequest,
    { urls: [FP_CONFIG_ORIGIN + "*"] },
    ["blocking"]
  );
}

if (browser.webRequest && browser.webRequest.onBeforeSendHeaders) {
  browser.webRequest.onBeforeSendHeaders.addListener(
    handleBeforeSendHeaders,
    { urls: ["<all_urls>"] },
    ["blocking", "requestHeaders"]
  );
}

if (browser.webRequest && browser.webRequest.onHeadersReceived) {
  browser.webRequest.onHeadersReceived.addListener(
    handleHeadersReceived,
    { urls: ["<all_urls>"] },
    ["blocking", "responseHeaders"]
  );
}

if (browser.runtime && browser.runtime.onMessage && browser.runtime.onMessage.addListener) {
  browser.runtime.onMessage.addListener((msg, sender) => {
    if (
      msg &&
      (msg.type === "veil_get_zoom" ||
        msg.type === "veil_frame_hello" ||
        msg.type === "veil_frame_bye")
    ) {
      return handleContentMessage(msg, sender);
    }
    return undefined;
  });
}

connectNativePort();

if (typeof globalThis !== "undefined" && globalThis.__VEIL_TEST_HOOKS__) {
  globalThis.__VEIL_TEST_HOOKS__.exports = {
    handleMessage,
    handleTabCreated,
    resolveRawSpec,
    resolveProxyDecision,
    resolveContextIdForDetails,
    handleBeforeRequest,
    handleCookiesImport,
    handleCookiesExport,
    handleCookiesClear,
    handleBeforeSendHeaders,
    handleHeadersReceived,
    handleSetPageZoom,
    handleContentMessage,
    handleEvalInTab,
    handleObserveCrossFrames,
    handleActInFrame,
    normalizeCookieItem,
    buildSetCookieHeader,
    get containerEnvs() {
      return containerEnvs;
    },
    getState: () => ({
      containerProxies,
      containerEnvs,
      cookieStoreToContext,
      contextToCookieStore,
      tabIdToContext,
      framesByTabId,
      pendingContexts,
      routesSynced,
      observedCookiesByContext,
      pendingInjections,
      zoomByHost
    })
  };
}
