#!/usr/bin/env node
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const bgPath = path.join(
  __dirname,
  '..',
  'gecko-app/app/src/main/assets/extensions/veil-proxy-router/background.js'
);
const code = fs.readFileSync(bgPath, 'utf8');

function createHarness(options) {
  const opts = options || {};
  const storageData = {};
  const portMessages = [];
  let onMessageListener = null;
  let onTabCreatedListener = null;
  let onTabRemovedListener = null;
  let onProxyRequestListener = null;
  let onBeforeSendHeadersListener = null;
  let onHeadersReceivedListener = null;

  const port = {
    postMessage(msg) {
      portMessages.push(msg);
    },
    onMessage: {
      addListener(fn) {
        onMessageListener = fn;
      },
    },
    onDisconnect: {
      addListener() {},
    },
  };

  const sandbox = {
    console,
    URL,
    Promise,
    Set,
    Map,
    Array,
    Object,
    JSON,
    Math,
    Number,
    String,
    Boolean,
    RegExp,
    Error,
    Date,
    setTimeout,
    clearTimeout,
    __VEIL_TEST_HOOKS__: {},
    browser: {
      storage: {
        local: {
          async get(key) {
            return { [key]: storageData[key] };
          },
          async set(obj) {
            Object.assign(storageData, obj);
          },
        },
      },
      runtime: {
        connectNative() {
          return port;
        },
      },
      tabs: {
        async query() {
          return [];
        },
        onCreated: {
          addListener(fn) {
            onTabCreatedListener = fn;
          },
        },
        onRemoved: {
          addListener(fn) {
            onTabRemovedListener = fn;
          },
        },
      },
      proxy: {
        onRequest: {
          addListener(fn) {
            onProxyRequestListener = fn;
          },
        },
      },
      webRequest: {
        onAuthRequired: {
          addListener() {},
        },
        onBeforeSendHeaders: {
          addListener(fn) {
            onBeforeSendHeadersListener = fn;
          },
        },
        onHeadersReceived: {
          addListener(fn) {
            onHeadersReceivedListener = fn;
          },
        },
      },
      cookies: opts.cookiesApi || {
        async getAll() {
          return [];
        },
        async set() {
          return {};
        },
        async remove() {
          return {};
        },
      },
    },
  };

  vm.createContext(sandbox);
  vm.runInContext(code, sandbox);

  return {
    hooks: sandbox.__VEIL_TEST_HOOKS__,
    storageData,
    portMessages,
    emitPortMessage: (msg) => onMessageListener(msg),
    emitTabCreated: (tab) => onTabCreatedListener(tab),
    emitTabRemoved: (tabId) => onTabRemovedListener(tabId),
    emitProxyRequest: (details) => onProxyRequestListener(details),
    emitBeforeSendHeaders: (details) => onBeforeSendHeadersListener(details),
    emitHeadersReceived: (details) => onHeadersReceivedListener(details),
  };
}

async function main() {
  const h = createHarness();
  await new Promise((r) => setTimeout(r, 20));

  // 1. Router emits ready and syncRoutesAck
  assert.ok(h.portMessages.some((m) => m.type === 'ready'), 'Expected initial ready message');

  await h.emitPortMessage({
    type: 'syncRoutes',
    syncSeq: 7,
    containerProxies: {
      veil_c1: { type: 'socks', host: '127.0.0.1', port: 28101, proxyDNS: true },
      veil_bad: { type: 'failClosed' },
      veil_default: { type: 'direct' },
    },
    contextAliases: { veil_c1: 'veil_c1', veil_bad: 'veil_bad' },
  });
  const syncAck = h.portMessages.find((m) => m.type === 'syncRoutesAck' && m.syncSeq === 7);
  assert.ok(syncAck, 'Expected syncRoutesAck with syncSeq=7');

  // 2. FIFO pendingContexts queue + expectContextAck
  await h.emitPortMessage({ type: 'expectContext', contextId: 'veil_c1', seq: 11 });
  await h.emitPortMessage({ type: 'expectContext', contextId: 'veil_bad', seq: 12 });
  assert.ok(h.portMessages.some((m) => m.type === 'expectContextAck' && m.seq === 11));
  assert.ok(h.portMessages.some((m) => m.type === 'expectContextAck' && m.seq === 12));

  h.emitTabCreated({ id: 101, cookieStoreId: 'firefox-container-1', url: 'https://example.com' });
  h.emitTabCreated({ id: 102, cookieStoreId: 'firefox-container-2', url: 'https://example.org' });

  // 3. Container c1 routes through its dedicated SOCKS5 listener
  const r1 = await h.emitProxyRequest({
    tabId: 101,
    cookieStoreId: 'firefox-container-1',
    url: 'https://api.ipify.org',
  });
  assert.strictEqual(r1.type, 'socks');
  assert.strictEqual(r1.port, 28101);

  // 4. Container with failClosed cancels request rather than leaking direct IP
  const rBad = await h.emitProxyRequest({
    tabId: 102,
    cookieStoreId: 'firefox-container-2',
    url: 'https://api.ipify.org',
  });
  assert.deepStrictEqual(JSON.parse(JSON.stringify(rBad)), { cancel: true });

  // 5. Unmapped cookieStoreId fails closed instead of falling back to direct
  const rUnmapped = await h.emitProxyRequest({
    tabId: 999,
    cookieStoreId: 'firefox-container-unknown',
    url: 'https://api.ipify.org',
  });
  assert.deepStrictEqual(JSON.parse(JSON.stringify(rUnmapped)), { cancel: true });

  // 6. Loopback stays direct even if unmapped
  const rLoopback = await h.emitProxyRequest({
    tabId: 999,
    cookieStoreId: 'firefox-container-unknown',
    url: 'http://127.0.0.1:8080/health',
  });
  assert.deepStrictEqual(JSON.parse(JSON.stringify(rLoopback)), { type: 'direct' });

  // 7. Private browsing tab never writes to persistent store map
  h.emitTabCreated({ id: 103, cookieStoreId: 'firefox-private', url: 'https://example.net' });
  const state = h.hooks.exports.getState();
  assert.strictEqual(state.cookieStoreToContext['firefox-private'], undefined);

  // 8. Cookie store mapping persisted to browser.storage.local
  assert.strictEqual(state.contextToCookieStore['veil_c1'], 'firefox-container-1');
  const saved = h.storageData['veil_cookie_store_map_v1'];
  assert.ok(
    saved && saved.cookieStoreToContext && saved.cookieStoreToContext['firefox-container-1'] === 'veil_c1',
    'Expected persisted store map'
  );

  // 9. cookies_export on unmapped context safely falls back to observedCookies (no COOKIE_STORE_UNMAPPED crash)
  await h.emitPortMessage({ type: 'cookies_export', reqId: 'req-unmapped', contextId: 'veil_unmapped', domain: 'example.com' });
  await new Promise((r) => setTimeout(r, 10));
  const unmappedResp = h.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'req-unmapped');
  assert.ok(unmappedResp && unmappedResp.ok && Array.isArray(unmappedResp.cookies) && unmappedResp.cookies.length === 0);

  // 10. GeckoView 161 "Invalid cookie store id: firefox-container-veil_c2" full dual-channel test suite
  await runGeckoView161CustomContainerCookieSuite();

  console.log('ALL_PROXY_ROUTER_TESTS_PASSED');
}

async function runGeckoView161CustomContainerCookieSuite() {
  const invalidStoreCookieApi = {
    async getAll({ storeId }) {
      throw new Error(`Invalid cookie store id: "${storeId}"`);
    },
    async set(details) {
      throw new Error(`Invalid cookie store id: "${details.storeId}"`);
    },
    async remove(details) {
      throw new Error(`Invalid cookie store id: "${details.storeId}"`);
    },
  };

  const g = createHarness({ cookiesApi: invalidStoreCookieApi });
  await new Promise((r) => setTimeout(r, 20));

  // Bind veil_c2 -> firefox-container-veil_c2 and veil_c3 -> firefox-container-veil_c3
  await g.emitPortMessage({ type: 'expectContext', contextId: 'veil_c2', seq: 21 });
  g.emitTabCreated({ id: 202, cookieStoreId: 'firefox-container-veil_c2', url: 'https://hark.com/' });
  await g.emitPortMessage({ type: 'expectContext', contextId: 'veil_c3', seq: 22 });
  g.emitTabCreated({ id: 203, cookieStoreId: 'firefox-container-veil_c3', url: 'https://hark.com/' });

  // 10.1 Import __Secure- cookie with secure=false -> auto-normalizes secure=true & falls back without error
  await g.emitPortMessage({
    type: 'cookies_import',
    reqId: 'gv-imp-1',
    contextId: 'veil_c2',
    url: 'https://hark.com/chat',
    domain: 'hark.com',
    cookies: [
      {
        name: '__Secure-hark.session_token',
        value: 'tok123',
        domain: 'hark.com',
        secure: false,
        httpOnly: true,
      },
    ],
  });
  await new Promise((r) => setTimeout(r, 15));
  const impResp = g.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'gv-imp-1');
  assert.ok(impResp, 'Expected cookieResult for gv-imp-1');
  assert.strictEqual(impResp.ok, true);
  assert.strictEqual(impResp.count, 1);
  assert.strictEqual(impResp.viaHeaderInjection, true);

  // 10.2 onBeforeSendHeaders injects Cookie: __Secure-hark.session_token=tok123 on very first GET
  const beforeRes = g.emitBeforeSendHeaders({
    tabId: 202,
    cookieStoreId: 'firefox-container-veil_c2',
    url: 'https://hark.com/chat',
    requestHeaders: [{ name: 'User-Agent', value: 'VeilGecko/161' }],
  });
  assert.ok(beforeRes && Array.isArray(beforeRes.requestHeaders), 'Expected modified requestHeaders');
  const cookieReqHdr = beforeRes.requestHeaders.find((h) => h.name.toLowerCase() === 'cookie');
  assert.ok(cookieReqHdr && cookieReqHdr.value.includes('__Secure-hark.session_token=tok123'));

  // 10.3 onHeadersReceived emits persistent Set-Cookie with Secure and Path=/
  const recvRes = g.emitHeadersReceived({
    tabId: 202,
    cookieStoreId: 'firefox-container-veil_c2',
    url: 'https://hark.com/chat',
    responseHeaders: [{ name: 'Content-Type', value: 'text/html' }],
  });
  assert.ok(recvRes && Array.isArray(recvRes.responseHeaders), 'Expected modified responseHeaders');
  const setCookieHdrs = recvRes.responseHeaders.filter((h) => h.name.toLowerCase() === 'set-cookie');
  assert.strictEqual(setCookieHdrs.length, 1);
  assert.ok(setCookieHdrs[0].value.includes('__Secure-hark.session_token=tok123'));
  assert.ok(setCookieHdrs[0].value.includes('Path=/'));
  assert.ok(setCookieHdrs[0].value.includes('Secure'));
  assert.ok(setCookieHdrs[0].value.includes('HttpOnly'));

  // 10.4 handleCookiesExport reads back __Secure-hark.session_token completely
  await g.emitPortMessage({
    type: 'cookies_export',
    reqId: 'gv-exp-1',
    contextId: 'veil_c2',
    domain: 'hark.com',
  });
  await new Promise((r) => setTimeout(r, 15));
  const expResp = g.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'gv-exp-1');
  assert.ok(expResp && expResp.ok, 'Expected export ok=true');
  assert.strictEqual(expResp.cookies.length, 1);
  assert.strictEqual(expResp.cookies[0].name, '__Secure-hark.session_token');
  assert.strictEqual(expResp.cookies[0].value, 'tok123');
  assert.strictEqual(expResp.cookies[0].secure, true);
  assert.strictEqual(expResp.cookies[0].httpOnly, true);

  // 10.5 Container veil_c3 is 100% isolated (no injected Cookie header, empty observedCookies)
  const c3Before = g.emitBeforeSendHeaders({
    tabId: 203,
    cookieStoreId: 'firefox-container-veil_c3',
    url: 'https://hark.com/chat',
    requestHeaders: [{ name: 'User-Agent', value: 'VeilGecko/161' }],
  });
  assert.deepStrictEqual(JSON.parse(JSON.stringify(c3Before)), {});
  await g.emitPortMessage({
    type: 'cookies_export',
    reqId: 'gv-exp-c3',
    contextId: 'veil_c3',
    domain: 'hark.com',
  });
  await new Promise((r) => setTimeout(r, 15));
  const c3Exp = g.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'gv-exp-c3');
  assert.ok(c3Exp && c3Exp.ok && c3Exp.cookies.length === 0, 'veil_c3 must have zero cookies from veil_c2');

  // 10.6 __Host-token enforces Path=/; Secure and forbids Domain=
  await g.emitPortMessage({
    type: 'cookies_import',
    reqId: 'gv-imp-host',
    contextId: 'veil_c3',
    url: 'https://hark.com/app',
    domain: '.hark.com',
    cookies: [
      {
        name: '__Host-token',
        value: 'hostVal',
        domain: '.hark.com',
        path: '/sub',
        secure: false,
        httpOnly: true,
        hostOnly: false,
      },
    ],
  });
  await new Promise((r) => setTimeout(r, 15));
  const hostRecv = g.emitHeadersReceived({
    tabId: 203,
    cookieStoreId: 'firefox-container-veil_c3',
    url: 'https://hark.com/app',
    responseHeaders: [],
  });
  assert.ok(hostRecv && Array.isArray(hostRecv.responseHeaders));
  const hostSetCookie = hostRecv.responseHeaders.find((h) => h.name === 'Set-Cookie');
  assert.ok(hostSetCookie, 'Expected Set-Cookie for __Host-token');
  assert.ok(hostSetCookie.value.includes('__Host-token=hostVal'));
  assert.ok(hostSetCookie.value.includes('Path=/'));
  assert.ok(hostSetCookie.value.includes('Secure'));
  assert.ok(!/Domain=/i.test(hostSetCookie.value), '__Host- cookie must never emit Domain=');

  // 10.7 handleCookiesClear strips Cookie header on request and emits Max-Age=0 Set-Cookie
  await g.emitPortMessage({
    type: 'cookies_clear',
    reqId: 'gv-clr-1',
    contextId: 'veil_c2',
    domain: 'hark.com',
  });
  await new Promise((r) => setTimeout(r, 15));
  const clrResp = g.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'gv-clr-1');
  assert.ok(clrResp && clrResp.ok && clrResp.viaHeaderInjection);

  const afterClearReq = g.emitBeforeSendHeaders({
    tabId: 202,
    cookieStoreId: 'firefox-container-veil_c2',
    url: 'https://hark.com/chat',
    requestHeaders: [{ name: 'Cookie', value: '__Secure-hark.session_token=tok123' }],
  });
  assert.ok(afterClearReq && Array.isArray(afterClearReq.requestHeaders));
  assert.strictEqual(
    afterClearReq.requestHeaders.some((h) => h.name.toLowerCase() === 'cookie'),
    false,
    'Expected Cookie header stripped after clear'
  );

  const afterClearResp = g.emitHeadersReceived({
    tabId: 202,
    cookieStoreId: 'firefox-container-veil_c2',
    url: 'https://hark.com/chat',
    responseHeaders: [],
  });
  assert.ok(afterClearResp && Array.isArray(afterClearResp.responseHeaders));
  assert.ok(
    afterClearResp.responseHeaders.some(
      (h) => h.name === 'Set-Cookie' && h.value.includes('__Secure-hark.session_token=;') && h.value.includes('Max-Age=0')
    ),
    'Expected Max-Age=0 deletion Set-Cookie header'
  );
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
