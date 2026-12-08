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
  const storageData = Object.assign({}, opts.initialStorage || {});
  const portMessages = [];
  const sentTabMessages = [];
  const mockTabs = Array.isArray(opts.tabs) ? opts.tabs : [];
  let onMessageListener = null;
  let onRuntimeMessageListener = null;
  let onTabCreatedListener = null;
  let onTabRemovedListener = null;
  let onProxyRequestListener = null;
  let onBeforeRequestListener = null;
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
        getURL(p) {
          return 'moz-extension://test-ext-uuid/' + String(p || '');
        },
        onMessage: {
          addListener(fn) {
            onRuntimeMessageListener = fn;
          },
        },
      },
      tabs: {
        async get(tabId) {
          return mockTabs.find((t) => t && t.id === tabId) || null;
        },
        async query() {
          return mockTabs.slice();
        },
        async sendMessage(tabId, msg, sendOpts) {
          sentTabMessages.push({ tabId, msg, sendOpts });
          if (typeof opts.onTabSendMessage === 'function') {
            return opts.onTabSendMessage(tabId, msg, sendOpts);
          }
          return { ok: true };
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
        onBeforeRequest: {
          addListener(fn) {
            onBeforeRequestListener = fn;
          },
        },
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
    sentTabMessages,
    emitPortMessage: (msg) => onMessageListener(msg),
    emitRuntimeMessage: (msg, sender) => onRuntimeMessageListener(msg, sender),
    emitTabCreated: (tab) => onTabCreatedListener(tab),
    emitTabRemoved: (tabId) => onTabRemovedListener(tabId),
    emitProxyRequest: (details) => onProxyRequestListener(details),
    emitBeforeRequest: (details) => onBeforeRequestListener(details),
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

  // 10.8 Real hark.com cross-subdomain legacy WebView JSON import & server rotation suite
  await runHarkCrossSubdomainSuite();

  // 11. Reflow pinch-zoom persistence, tab broadcast & veil_get_zoom first-paint query suite
  await runReflowZoomSuite();

  // 12. Gecko automation bridge (evalInTab, cross-origin iframe observe & act, cleanup)
  await runGeckoAutomationSuite();

  console.log('ALL_PROXY_ROUTER_TESTS_PASSED');
}

async function runHarkCrossSubdomainSuite() {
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

  const h = createHarness({ cookiesApi: invalidStoreCookieApi });
  await new Promise((r) => setTimeout(r, 20));

  await h.emitPortMessage({ type: 'expectContext', contextId: 'veil_c2', seq: 31 });
  h.emitTabCreated({ id: 301, cookieStoreId: 'firefox-container-veil_c2', url: 'https://hark.com/' });

  // 10.8.1 Direct normalizeCookieItem verification for legacy WebView JSON + __Host-csrf
  const normSession = h.hooks.exports.normalizeCookieItem(
    { name: '__Secure-hark.session_token', value: 'tok_abc', domain: 'hark.com', secure: false },
    'hark.com',
    'https://hark.com/',
    { fromImport: true }
  );
  assert.strictEqual(normSession.hostOnly, false);
  assert.strictEqual(normSession.domain, '.hark.com');
  assert.strictEqual(normSession.domainAttr, '.hark.com');
  assert.strictEqual(normSession.secure, true);
  assert.strictEqual(normSession.sameSite, 'lax');

  const normHost = h.hooks.exports.normalizeCookieItem(
    { name: '__Host-csrf', value: 'csrf_xyz', domain: '.hark.com', path: '/sub', secure: false },
    'hark.com',
    'https://hark.com/',
    { fromImport: true }
  );
  assert.strictEqual(normHost.hostOnly, true);
  assert.strictEqual(normHost.domain, 'hark.com');
  assert.strictEqual(normHost.domainAttr, '');
  assert.strictEqual(normHost.path, '/');
  assert.strictEqual(normHost.secure, true);

  // 10.8.2 Import into firefox-container-veil_c2 via cookies_import
  await h.emitPortMessage({
    type: 'cookies_import',
    reqId: 'hark-imp-1',
    contextId: 'veil_c2',
    url: 'https://hark.com/',
    domain: 'hark.com',
    cookies: [
      { name: '__Secure-hark.session_token', value: 'tok_abc', domain: 'hark.com', secure: false },
      { name: '__Host-csrf', value: 'csrf_xyz', domain: 'hark.com', secure: false },
    ],
  });
  await new Promise((r) => setTimeout(r, 15));
  const impAck = h.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'hark-imp-1');
  assert.ok(impAck && impAck.ok && impAck.count === 2);

  // 10.8.3 304 response on main doc must NOT prematurely consume pending batch
  const res304 = h.emitHeadersReceived({
    tabId: 301,
    cookieStoreId: 'firefox-container-veil_c2',
    url: 'https://hark.com/',
    type: 'main_frame',
    statusCode: 304,
    responseHeaders: [],
  });
  assert.deepStrictEqual(JSON.parse(JSON.stringify(res304)), {});

  // 10.8.4 onBeforeSendHeaders injects Cookie on hark.com, api.hark.com, AND app.hark.com
  for (const targetUrl of [
    'https://hark.com/',
    'https://api.hark.com/api/auth/get-session',
    'https://app.hark.com/chat',
  ]) {
    const req = h.emitBeforeSendHeaders({
      tabId: 301,
      cookieStoreId: 'firefox-container-veil_c2',
      url: targetUrl,
      requestHeaders: [{ name: 'User-Agent', value: 'VeilGecko/161' }],
    });
    assert.ok(req && Array.isArray(req.requestHeaders), `Expected requestHeaders for ${targetUrl}`);
    const ck = req.requestHeaders.find((x) => x.name.toLowerCase() === 'cookie');
    assert.ok(
      ck && ck.value.includes('__Secure-hark.session_token=tok_abc'),
      `Expected __Secure-hark.session_token=tok_abc on ${targetUrl}, got ${ck && ck.value}`
    );
    if (targetUrl === 'https://hark.com/') {
      assert.ok(ck.value.includes('__Host-csrf=csrf_xyz'), 'Expected __Host-csrf on hark.com');
    } else {
      assert.ok(!ck.value.includes('__Host-csrf='), `__Host-csrf must stay hostOnly, not sent to ${targetUrl}`);
    }
  }

  // 10.8.5 onHeadersReceived emits Set-Cookie with Domain=.hark.com; Secure on main_frame 200
  const respMain = h.emitHeadersReceived({
    tabId: 301,
    cookieStoreId: 'firefox-container-veil_c2',
    url: 'https://hark.com/',
    type: 'main_frame',
    statusCode: 200,
    responseHeaders: [{ name: 'Content-Type', value: 'text/html' }],
  });
  assert.ok(respMain && Array.isArray(respMain.responseHeaders));
  const scSession = respMain.responseHeaders.find(
    (x) => x.name === 'Set-Cookie' && x.value.includes('__Secure-hark.session_token=tok_abc')
  );
  assert.ok(scSession, 'Expected Set-Cookie for __Secure-hark.session_token');
  assert.ok(scSession.value.includes('Domain=.hark.com'), `Expected Domain=.hark.com in ${scSession.value}`);
  assert.ok(scSession.value.includes('Secure'), `Expected Secure in ${scSession.value}`);

  const scHost = respMain.responseHeaders.find(
    (x) => x.name === 'Set-Cookie' && x.value.includes('__Host-csrf=csrf_xyz')
  );
  assert.ok(scHost && !/Domain=/i.test(scHost.value), '__Host-csrf must not emit Domain=');

  // 10.8.6 Subsequent concurrent XHR on api.hark.com still receives Cookie within 3000ms main_frame grace window
  const xhrBefore = h.emitBeforeSendHeaders({
    tabId: 301,
    cookieStoreId: 'firefox-container-veil_c2',
    url: 'https://api.hark.com/api/auth/get-session',
    requestHeaders: [],
  });
  assert.ok(
    xhrBefore && xhrBefore.requestHeaders.some((x) => x.name === 'Cookie' && x.value.includes('tok_abc')),
    'Expected XHR on api.hark.com to keep receiving Cookie after main_frame 200'
  );

  // 10.8.7 When server rotates token with its own Set-Cookie, old imported value never overwrites it
  const rotatedResp = h.emitHeadersReceived({
    tabId: 301,
    cookieStoreId: 'firefox-container-veil_c2',
    url: 'https://api.hark.com/api/auth/get-session',
    type: 'xmlhttprequest',
    statusCode: 200,
    responseHeaders: [
      { name: 'Set-Cookie', value: '__Secure-hark.session_token=tok_renewed; Path=/; Domain=.hark.com; Secure; HttpOnly' },
    ],
  });
  assert.deepStrictEqual(
    JSON.parse(JSON.stringify(rotatedResp)),
    {},
    'Server-rotated Set-Cookie must not be overridden by old pending injection'
  );

  const afterRotateReq = h.emitBeforeSendHeaders({
    tabId: 301,
    cookieStoreId: 'firefox-container-veil_c2',
    url: 'https://app.hark.com/chat',
    requestHeaders: [{ name: 'Cookie', value: '__Secure-hark.session_token=tok_renewed' }],
  });
  assert.deepStrictEqual(
    JSON.parse(JSON.stringify(afterRotateReq)),
    {},
    'After server token rotation, old imported value must not override Cookie header'
  );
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

async function runReflowZoomSuite() {
  const z = createHarness({
    tabs: [
      { id: 1, url: 'https://pi.ziro.eu.cc/chat/1', active: true },
      { id: 2, url: 'https://pi.ziro.eu.cc/docs', active: false },
      { id: 3, url: 'https://example.com/article', active: false },
    ],
  });
  await new Promise((r) => setTimeout(r, 20));

  const vp160 = 'width=225,initial-scale=1.6000,minimum-scale=1.6000,maximum-scale=1.6000,user-scalable=no';
  const css160 = 'html,body{overflow-x:hidden!important;}pre,code{white-space:pre-wrap!important;}';

  // 11.1 setPageZoom with activeOnly=true sends only to active matching tab
  await z.emitPortMessage({
    type: 'setPageZoom',
    host: 'PI.ZIRO.EU.CC',
    percent: 155,
    viewportContent: vp160,
    overflowCss: css160,
    activeOnly: true,
  });
  await new Promise((r) => setTimeout(r, 20));
  assert.strictEqual(z.sentTabMessages.length, 1);
  assert.strictEqual(z.sentTabMessages[0].tabId, 1);
  assert.strictEqual(z.sentTabMessages[0].msg.type, 'veil_apply_zoom');
  assert.strictEqual(z.sentTabMessages[0].msg.percent, 155);

  // 11.2 setPageZoom with activeOnly=false broadcasts to all matching host tabs and persists to storage
  z.sentTabMessages.length = 0;
  await z.emitPortMessage({
    type: 'setPageZoom',
    host: 'pi.ziro.eu.cc',
    percent: 160,
    viewportContent: vp160,
    overflowCss: css160,
    activeOnly: false,
  });
  await new Promise((r) => setTimeout(r, 300));

  assert.strictEqual(z.sentTabMessages.length, 2, 'Expected broadcast to both pi.ziro.eu.cc tabs');
  assert.deepStrictEqual(
    z.sentTabMessages.map((m) => m.tabId).sort(),
    [1, 2]
  );
  assert.strictEqual(z.sentTabMessages[0].msg.viewportContent, vp160);
  assert.strictEqual(z.sentTabMessages[1].msg.overflowCss, css160);

  const persisted = z.storageData['veil_zoom_by_host_v1'];
  assert.ok(persisted && persisted['pi.ziro.eu.cc'], 'Expected zoom persisted under veil_zoom_by_host_v1');
  assert.strictEqual(persisted['pi.ziro.eu.cc'].percent, 160);

  // 11.3 veil_get_zoom first-paint query returns saved spec for pi.ziro.eu.cc and 100 for others
  const qHit = await z.emitRuntimeMessage({ type: 'veil_get_zoom', host: 'pi.ziro.eu.cc' });
  assert.strictEqual(qHit.percent, 160);
  assert.strictEqual(qHit.viewportContent, vp160);
  assert.strictEqual(qHit.overflowCss, css160);

  const qMiss = await z.emitRuntimeMessage({ type: 'veil_get_zoom', host: 'example.com' });
  assert.deepStrictEqual(JSON.parse(JSON.stringify(qMiss)), { percent: 100 });

  // 11.4 Fresh harness loads persisted veil_zoom_by_host_v1 on boot
  const zReloaded = createHarness({
    initialStorage: {
      veil_zoom_by_host_v1: JSON.parse(JSON.stringify(persisted)),
    },
  });
  await new Promise((r) => setTimeout(r, 20));
  const qReloaded = await zReloaded.emitRuntimeMessage({ type: 'veil_get_zoom', host: 'pi.ziro.eu.cc' });
  assert.strictEqual(qReloaded.percent, 160);
  assert.strictEqual(qReloaded.viewportContent, vp160);

  // 11.5 Restoring percent=100 deletes host entry, updates storage, and notifies matching tabs
  z.sentTabMessages.length = 0;
  await z.emitPortMessage({
    type: 'setPageZoom',
    host: 'pi.ziro.eu.cc',
    percent: 100,
    viewportContent: '',
    overflowCss: '',
    activeOnly: false,
  });
  await new Promise((r) => setTimeout(r, 300));

  const stateAfterReset = z.hooks.exports.getState();
  assert.strictEqual(stateAfterReset.zoomByHost['pi.ziro.eu.cc'], undefined);
  assert.strictEqual(z.storageData['veil_zoom_by_host_v1']['pi.ziro.eu.cc'], undefined);
  assert.strictEqual(z.sentTabMessages.length, 2);
  assert.strictEqual(z.sentTabMessages[0].msg.percent, 100);
  assert.strictEqual(z.sentTabMessages[0].msg.viewportContent, '');

  const qAfterReset = await z.emitRuntimeMessage({ type: 'veil_get_zoom', host: 'pi.ziro.eu.cc' });
  assert.deepStrictEqual(JSON.parse(JSON.stringify(qAfterReset)), { percent: 100 });
}

async function runGeckoAutomationSuite() {
  let evalAttempts = 0;
  const g = createHarness({
    tabs: [
      { id: 10, cookieStoreId: 'firefox-default', url: 'https://main.example.com/survey', active: true },
      { id: 20, cookieStoreId: 'firefox-container-veil_c1', url: 'https://panel.example.org/q1', active: false },
    ],
    onTabSendMessage: async (tabId, msg, sendOpts) => {
      if (msg.type === 'veil_eval') {
        evalAttempts++;
        if (tabId === 20 && msg.code === 'retry_test' && evalAttempts === 1) {
          throw new Error('Could not establish connection. Receiving end does not exist.');
        }
        return { ok: true, rawResult: 'result_for_' + tabId + ':' + msg.code };
      }
      if (msg.type === 'veil_frame_observe') {
        const fid = sendOpts && sendOpts.frameId;
        if (fid === 12) {
          return {
            ok: true,
            url: 'https://challenges.cloudflare.com/turnstile',
            text: 'Verify you are human',
            elements: [{ ref: 'f12:e1', tag: 'input', type: 'checkbox', label: 'Human check' }],
          };
        }
        if (fid === 11) {
          return {
            ok: true,
            url: 'https://panel.example.org/same-origin-frame',
            text: 'Same origin frame',
            elements: [{ ref: 'f11:e1', tag: 'button', label: 'Inner' }],
          };
        }
      }
      if (msg.type === 'veil_frame_act') {
        return { ok: true, ref: msg.ref, frameId: sendOpts && sendOpts.frameId, action: msg.action };
      }
      return { ok: true };
    },
  });
  await new Promise((r) => setTimeout(r, 20));

  // 12.1 evalInTab resolves background container tab (veil_c1 -> firefox-container-veil_c1)
  await g.emitPortMessage({
    type: 'evalInTab',
    reqId: 'ev-1',
    contextId: 'veil_c1',
    url: 'https://panel.example.org/q1',
    active: false,
    code: 'document.title',
  });
  await new Promise((r) => setTimeout(r, 20));
  const ev1 = g.portMessages.find((m) => m.type === 'evalInTabResult' && m.reqId === 'ev-1');
  assert.ok(ev1 && ev1.ok === true && ev1.tabId === 20);
  assert.strictEqual(ev1.rawResult, 'result_for_20:document.title');

  // 12.2 evalInTab retries transient receiving-end error once
  evalAttempts = 0;
  await g.emitPortMessage({
    type: 'evalInTab',
    reqId: 'ev-retry',
    contextId: 'veil_c1',
    url: 'https://panel.example.org/q1',
    active: false,
    code: 'retry_test',
  });
  await new Promise((r) => setTimeout(r, 200));
  const evRetry = g.portMessages.find((m) => m.type === 'evalInTabResult' && m.reqId === 'ev-retry');
  assert.ok(evRetry && evRetry.ok === true, 'Expected retry to succeed');
  assert.strictEqual(evRetry.rawResult, 'result_for_20:retry_test');

  // 12.3 evalInTab returns GECKO_TAB_NOT_FOUND when no tab matches
  await g.emitPortMessage({
    type: 'evalInTab',
    reqId: 'ev-missing',
    contextId: 'veil_nonexistent',
    url: 'https://nope.example.com/',
    active: false,
    code: '1+1',
  });
  await new Promise((r) => setTimeout(r, 20));
  const evMiss = g.portMessages.find((m) => m.type === 'evalInTabResult' && m.reqId === 'ev-missing');
  assert.ok(evMiss && evMiss.ok === false && evMiss.error === 'GECKO_TAB_NOT_FOUND');

  // 12.4 Frame registry + observeCrossFrames skips same-origin and keeps cross-origin iframe
  await g.emitRuntimeMessage(
    { type: 'veil_frame_hello', url: 'https://panel.example.org/same-origin-frame', isTop: false },
    { tab: { id: 20 }, frameId: 11 }
  );
  await g.emitRuntimeMessage(
    { type: 'veil_frame_hello', url: 'https://challenges.cloudflare.com/turnstile', isTop: false },
    { tab: { id: 20 }, frameId: 12 }
  );

  await g.emitPortMessage({
    type: 'observeCrossFrames',
    reqId: 'obs-cf-1',
    contextId: 'veil_c1',
    url: 'https://panel.example.org/q1',
    active: false,
  });
  await new Promise((r) => setTimeout(r, 20));
  const obsCf = g.portMessages.find((m) => m.type === 'observeCrossFramesResult' && m.reqId === 'obs-cf-1');
  assert.ok(obsCf && obsCf.ok === true && Array.isArray(obsCf.frames));
  assert.strictEqual(obsCf.frames.length, 1, 'Expected only cross-origin iframe (frameId 12)');
  assert.strictEqual(obsCf.frames[0].frameId, 12);
  assert.strictEqual(obsCf.frames[0].elements[0].ref, 'f12:e1');

  // 12.5 actInFrame routes directly to frameId 12
  await g.emitPortMessage({
    type: 'actInFrame',
    reqId: 'act-cf-1',
    contextId: 'veil_c1',
    url: 'https://panel.example.org/q1',
    active: false,
    frameId: 12,
    action: 'click',
    ref: 'f12:e1',
  });
  await new Promise((r) => setTimeout(r, 20));
  const actCf = g.portMessages.find((m) => m.type === 'actInFrameResult' && m.reqId === 'act-cf-1');
  assert.ok(actCf && actCf.ok === true && actCf.result && actCf.result.frameId === 12);
  assert.strictEqual(actCf.result.ref, 'f12:e1');

  // 12.6 tabs.onRemoved cleans up framesByTabId
  g.emitTabRemoved(20);
  const stateAfterTabClose = g.hooks.exports.getState();
  assert.strictEqual(stateAfterTabClose.framesByTabId[20], undefined);
}

async function testDirectStoreIdContainerResolution() {
  const g = createHarness();
  await g.emitPortMessage({
    type: 'syncRoutes',
    containerProxies: {
      veil_default: { type: 'direct' },
      veil_c1: { type: 'http', host: '127.0.0.1', port: 18081 },
      veil_c3: { type: 'direct' },
    },
  });
  // Before cookieStoreToContext has any mapping for veil_c3, storeId 'firefox-container-veil_c3'
  // must resolve directly to { type: 'direct' } instead of failing closed with { cancel: true }.
  const decision = g.emitProxyRequest({
    url: 'https://example.org/test',
    cookieStoreId: 'firefox-container-veil_c3',
    tabId: 99,
  });
  assert.deepStrictEqual(JSON.parse(JSON.stringify(decision)), { type: 'direct' });
  const state = g.hooks.exports.getState();
  assert.strictEqual(state.cookieStoreToContext['firefox-container-veil_c3'], 'veil_c3');
}

function testAgentBridgeObserveAndReadEnhancements() {
  const bridgePath = path.join(
    __dirname,
    '..',
    'gecko-app/app/src/main/assets/agent_bridge.js'
  );
  const bridgeCode = fs.readFileSync(bridgePath, 'utf8');

  function makeEl(tag, opts) {
    const o = opts || {};
    const el = {
      nodeType: 1,
      tagName: tag.toUpperCase(),
      id: o.id || '',
      className: o.className || '',
      name: o.name || '',
      href: o.href || '',
      value: o.value || '',
      textContent: o.textContent || '',
      innerText: o.innerText || '',
      hidden: !!o.hidden,
      disabled: !!o.disabled,
      children: [],
      childNodes: [],
      style: Object.assign({ display: 'block', visibility: 'visible', opacity: '1', zIndex: '0', cursor: 'default' }, o.style || {}),
      attrs: Object.assign({}, o.attrs || {}),
      rect: Object.assign({ left: 10, top: 10, right: 110, bottom: 50, width: 100, height: 40 }, o.rect || {}),
      parentElement: null,
      previousElementSibling: null,
      nextElementSibling: null,
      isConnected: true,
      getAttribute(k) {
        if (k === 'id') return this.id || null;
        if (k === 'class') return this.className || null;
        if (k === 'href') return this.href || null;
        return Object.prototype.hasOwnProperty.call(this.attrs, k) ? this.attrs[k] : null;
      },
      hasAttribute(k) {
        return this.getAttribute(k) !== null;
      },
      setAttribute(k, v) {
        this.attrs[k] = String(v);
      },
      getBoundingClientRect() {
        return this.rect;
      },
      getClientRects() {
        return [this.rect];
      },
      closest() {
        return null;
      },
      querySelector(sel) {
        return this.querySelectorAll(sel)[0] || null;
      },
      querySelectorAll(sel) {
        const parts = sel.split(',').map((s) => s.trim()).filter(Boolean);
        const out = [];
        function matchSingle(node, s) {
          if (s.startsWith('.')) {
            const cls = s.slice(1);
            return (' ' + (node.className || '') + ' ').includes(' ' + cls + ' ');
          }
          if (s === '[role="dialog"]') return node.getAttribute('role') === 'dialog';
          if (s === '[aria-modal="true"]') return node.getAttribute('aria-modal') === 'true';
          if (s === 'a[href]') return node.tagName === 'A' && !!node.href;
          if (s === 'svg' || s === 'img' || s === 'i') return node.tagName.toLowerCase() === s;
          if (s === '[class*="icon"]') return (node.className || '').includes('icon');
          return node.tagName.toLowerCase() === s.toLowerCase();
        }
        function dfs(n) {
          for (const c of n.children || []) {
            if (parts.some((p) => matchSingle(c, p))) out.push(c);
            dfs(c);
          }
        }
        dfs(this);
        return out;
      },
      appendChild(child) {
        const prev = this.children[this.children.length - 1] || null;
        if (prev) {
          prev.nextElementSibling = child;
          child.previousElementSibling = prev;
        }
        child.parentElement = this;
        this.children.push(child);
        this.childNodes.push(child);
        return child;
      },
    };
    if (o.textContent) {
      el.childNodes.push({ nodeType: 3, nodeValue: o.textContent });
    }
    return el;
  }

  function runBridgeWithDom(buildDomFn) {
    const doc = {
      title: 'Test Page',
      readyState: 'complete',
      documentElement: { clientWidth: 360, clientHeight: 720, scrollHeight: 1200, scrollTop: 0 },
      body: makeEl('body', { rect: { left: 0, top: 0, right: 360, bottom: 1200, width: 360, height: 1200 } }),
      getElementById(id) {
        const all = [this.body];
        while (all.length) {
          const cur = all.shift();
          if (cur.id === id) return cur;
          for (const c of cur.children || []) all.push(c);
        }
        return null;
      },
      querySelector(sel) {
        return this.body.querySelector(sel);
      },
      querySelectorAll(sel) {
        return this.body.querySelectorAll(sel);
      },
      elementFromPoint() {
        return null;
      },
    };
    buildDomFn(doc);
    const win = {
      innerWidth: 360,
      innerHeight: 720,
      scrollY: 0,
      location: { href: 'https://example.org/app' },
      document: doc,
      getComputedStyle(el) {
        return el.style || { display: 'block', visibility: 'visible', opacity: '1' };
      },
    };
    const sandbox = {
      window: win,
      document: doc,
      location: win.location,
      Node: { ELEMENT_NODE: 1, TEXT_NODE: 3 },
      URL,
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
      Date,
      Proxy,
      MutationObserver: undefined,
    };
    vm.runInNewContext(bridgeCode, sandbox);
    return win.__acidBridge;
  }

  // 14.1 Empty page (0 elements) with offset=0 must NOT emit OFFSET_OUT_OF_BOUNDS
  const emptyBridge = runBridgeWithDom((doc) => {
    doc.body.appendChild(makeEl('p', { textContent: 'Empty static notice' }));
  });
  const emptyObs = emptyBridge.observe({ offset: 0, limit: 180 });
  assert.strictEqual(emptyObs.ok, true);
  assert.strictEqual(emptyObs.elementCount, 0);
  assert.ok(!emptyObs.compactText.includes('OFFSET_OUT_OF_BOUNDS'), 'offset=0 with 0 elements must not trigger OFFSET_OUT_OF_BOUNDS');
  const oobObs = emptyBridge.observe({ offset: 5, limit: 180 });
  assert.ok(oobObs.compactText.includes('OFFSET_OUT_OF_BOUNDS'), 'offset > 0 exceeding total must still report OFFSET_OUT_OF_BOUNDS');

  // 14.2 Modal prioritization + icon-only near="..." context + Vue/Vant SPA readPage fallback
  const modalBridge = runBridgeWithDom((doc) => {
    const main = makeEl('main', { textContent: 'Header' });
    doc.body.appendChild(main);
    // Background buttons
    for (let i = 0; i < 4; i++) {
      doc.body.appendChild(makeEl('button', { textContent: 'BgItem ' + i, rect: { left: 10, top: 80 + i * 50, right: 200, bottom: 120 + i * 50, width: 190, height: 40 } }));
    }
    // Card with icon-only button without text or aria-label
    const card = makeEl('div', { className: 'van-card', rect: { left: 10, top: 300, right: 340, bottom: 380, width: 330, height: 80 } });
    const cardTitle = makeEl('span', { textContent: 'Task Reward Card Item Long Name', rect: { left: 15, top: 310, right: 220, bottom: 335, width: 205, height: 25 } });
    const iconBtn = makeEl('button', { rect: { left: 260, top: 310, right: 300, bottom: 350, width: 40, height: 40 } });
    iconBtn.appendChild(makeEl('svg'));
    card.appendChild(cardTitle);
    card.appendChild(iconBtn);
    doc.body.appendChild(card);

    // Modal appended at end of body with high zIndex
    const dialog = makeEl('div', {
      className: 'van-popup',
      attrs: { role: 'dialog', 'aria-modal': 'true' },
      style: { display: 'block', visibility: 'visible', opacity: '1', zIndex: '2005', position: 'fixed' },
      rect: { left: 20, top: 150, right: 340, bottom: 450, width: 320, height: 300 },
    });
    const closeBtn = makeEl('i', { className: 'van-icon van-icon-cross van-popup__close-icon', rect: { left: 300, top: 160, right: 324, bottom: 184, width: 24, height: 24 } });
    const confirmBtn = makeEl('button', { textContent: 'Confirm Modal', rect: { left: 120, top: 380, right: 240, bottom: 420, width: 120, height: 40 } });
    dialog.appendChild(closeBtn);
    dialog.appendChild(confirmBtn);
    doc.body.appendChild(dialog);

    doc.body.innerText = 'Task Reward 1\nTask Reward 1\nEarn 500 coins\nTask Reward 2\nEarn 800 coins\n' + 'x'.repeat(200);
  });

  const modalObs = modalBridge.observe({ offset: 0, limit: 180 });
  assert.strictEqual(modalObs.ok, true);
  assert.ok(modalObs.elements.length >= 6);
  // First elements must come from the prioritized modal
  assert.strictEqual(modalObs.elements[0].tag, 'i');
  assert.strictEqual(modalObs.elements[1].label, 'Confirm Modal');
  // Icon-only button has near context <= 24 chars
  const iconMeta = modalObs.elements.find((e) => e.tag === 'button' && !e.label);
  assert.ok(iconMeta && iconMeta.near && iconMeta.near.length <= 24, 'Expected near context <= 24 chars on icon-only button');
  assert.ok(modalObs.compactText.includes('near="'), 'compactText must render near="..." for icon-only button');

  // 14.3 readPage supports options object AND SPA innerText fallback with deduplicated lines
  const readRes = modalBridge.readPage({ maxChars: 2000, includeLinks: false });
  assert.strictEqual(readRes.ok, true);
  assert.ok(readRes.content.includes('Task Reward 1'));
  assert.ok(readRes.text === readRes.content);
  const occurrences = readRes.content.split('Task Reward 1').length - 1;
  assert.strictEqual(occurrences, 1, 'Expected deduplicated visible lines in readPage fallback');
}

async function testCookieContextNormalizationAndDocumentCookieMerge() {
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

  const h = createHarness({
    cookiesApi: invalidStoreCookieApi,
    tabs: [
      {
        id: 501,
        cookieStoreId: 'firefox-container-veil_c3',
        url: 'https://m.weizhuan365.com/#/home',
        active: true,
      },
      {
        id: 502,
        cookieStoreId: 'firefox-default',
        url: 'https://default.example.com/app',
        active: false,
      },
    ],
    onTabSendMessage: async (tabId, msg, sendOpts) => {
      assert.strictEqual(sendOpts && sendOpts.frameId, 0);
      if (msg && msg.type === 'veil_eval' && msg.code === 'document.cookie') {
        if (tabId === 501) {
          // Includes a missing client-side JS cookie AND attempts to shadow observed HttpOnly sid
          return { ok: true, rawResult: 'client_flag=abc123; uid=7788; sid=dom_shadow_attempt' };
        }
        if (tabId === 502) {
          return { ok: true, rawResult: 'def_js=ok1' };
        }
      }
      return { ok: true };
    },
  });
  await new Promise((r) => setTimeout(r, 20));

  // 15.1 Import with short container id "c3", observe HttpOnly sid via Set-Cookie, export with "veil_c3" AND "c3"
  await h.emitPortMessage({
    type: 'cookies_import',
    reqId: 'norm-imp-c3',
    contextId: 'c3',
    url: 'https://m.weizhuan365.com/',
    domain: 'weizhuan365.com',
    cookies: [
      { name: 'sid', value: 'server_httponly_secret', domain: '.weizhuan365.com', secure: true, httpOnly: true },
    ],
  });
  await new Promise((r) => setTimeout(r, 15));
  const impC3 = h.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'norm-imp-c3');
  assert.ok(impC3 && impC3.ok && impC3.count === 1);

  // Export using prefixed "veil_c3"
  await h.emitPortMessage({
    type: 'cookies_export',
    reqId: 'norm-exp-veil-c3',
    contextId: 'veil_c3',
    domain: 'weizhuan365.com',
  });
  await new Promise((r) => setTimeout(r, 25));
  const expVeilC3 = h.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'norm-exp-veil-c3');
  assert.ok(expVeilC3 && expVeilC3.ok, 'Expected cookies_export for veil_c3 to succeed');
  const sidCookie = expVeilC3.cookies.find((c) => c.name === 'sid');
  const clientFlag = expVeilC3.cookies.find((c) => c.name === 'client_flag');
  const uidCookie = expVeilC3.cookies.find((c) => c.name === 'uid');
  assert.ok(sidCookie, 'Expected observed HttpOnly cookie sid');
  assert.strictEqual(sidCookie.httpOnly, true, 'Observed HttpOnly flag must never be overwritten by document.cookie');
  assert.strictEqual(sidCookie.value, 'server_httponly_secret', 'Observed HttpOnly value must be preserved');
  assert.ok(clientFlag && clientFlag.value === 'abc123' && clientFlag.httpOnly === false, 'Missing document.cookie must be merged');
  assert.ok(uidCookie && uidCookie.value === '7788' && uidCookie.httpOnly === false);

  // Export using short "c3" hits the exact same normalized container
  await h.emitPortMessage({
    type: 'cookies_export',
    reqId: 'norm-exp-short-c3',
    contextId: 'c3',
    domain: 'weizhuan365.com',
  });
  await new Promise((r) => setTimeout(r, 25));
  const expShortC3 = h.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'norm-exp-short-c3');
  assert.ok(expShortC3 && expShortC3.ok && expShortC3.cookies.length === 3);

  // Clear using short "c3", verify observed store for "veil_c3" is cleared
  await h.emitPortMessage({
    type: 'cookies_clear',
    reqId: 'norm-clr-c3',
    contextId: 'c3',
    domain: 'weizhuan365.com',
  });
  await new Promise((r) => setTimeout(r, 15));
  const clrC3 = h.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'norm-clr-c3');
  assert.ok(clrC3 && clrC3.ok && clrC3.removedCount >= 3);
  const stateAfterClr = h.hooks.exports.getState();
  assert.strictEqual(stateAfterClr.observedCookiesByContext['c3'], undefined, 'No raw unprefixed key should exist');

  // 15.2 "default" <-> "veil_default" normalization
  await h.emitPortMessage({
    type: 'cookies_import',
    reqId: 'norm-imp-def',
    contextId: 'default',
    url: 'https://default.example.com/',
    domain: 'default.example.com',
    cookies: [{ name: 'pref_tok', value: 'v1', domain: 'default.example.com', httpOnly: true }],
  });
  await new Promise((r) => setTimeout(r, 15));
  await h.emitPortMessage({
    type: 'cookies_export',
    reqId: 'norm-exp-def',
    contextId: 'veil_default',
    domain: 'default.example.com',
  });
  await new Promise((r) => setTimeout(r, 25));
  const expDef = h.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'norm-exp-def');
  assert.ok(expDef && expDef.ok);
  assert.ok(expDef.cookies.some((c) => c.name === 'pref_tok' && c.httpOnly === true));
  assert.ok(expDef.cookies.some((c) => c.name === 'def_js' && c.value === 'ok1' && c.httpOnly === false));
}

async function testGeckoView161FirefoxDefaultTabWithPendingContainerRoute() {
  const h = createHarness();
  await new Promise((r) => setTimeout(r, 20));

  // Sync routes: default -> Japan Mihomo (127.0.0.1:28101), c4 -> Beijing manual SOCKS5 (49.7.119.247:5888), c5 -> local HTTP tunnel
  await h.emitPortMessage({
    type: 'syncRoutes',
    syncSeq: 91,
    containerProxies: {
      veil_default: { type: 'socks', host: '127.0.0.1', port: 28101, proxyDNS: true },
      veil_c4: {
        type: 'socks',
        host: '49.7.119.247',
        port: 5888,
        proxyDNS: true,
        username: 'user',
        password: 'pass',
      },
      veil_c5: {
        type: 'http',
        host: '127.0.0.1',
        port: 39901,
        proxyDNS: true,
      },
    },
    contextAliases: {
      veil_default: 'veil_default',
      veil_c4: 'veil_c4',
      veil_c5: 'veil_c5',
    },
  });

  // 1. Expect veil_c4, then GeckoView 161 fires tabs.onCreated with cookieStoreId === "firefox-default"
  await h.emitPortMessage({ type: 'expectContext', contextId: 'veil_c4', seq: 401 });
  h.emitTabCreated({ id: 204, cookieStoreId: 'firefox-default', url: 'http://ip-api.com/json' });

  const state = h.hooks.exports.getState();
  assert.strictEqual(state.pendingContexts.length, 0, 'pendingContexts must be consumed when firefox-default tab opens');
  assert.strictEqual(state.tabIdToContext[204], 'veil_c4', 'tab 204 must bind to veil_c4, never veil_default');
  assert.strictEqual(
    state.cookieStoreToContext['firefox-default'],
    'veil_default',
    'firefox-default store mapping must stay bound to veil_default, never overwritten by veil_c4'
  );

  // 2. Request from tab 204 reporting cookieStoreId="firefox-default" MUST route to veil_c4 (49.7.119.247:5888), NOT veil_default (127.0.0.1:28101)
  const rC4 = await h.emitProxyRequest({
    tabId: 204,
    cookieStoreId: 'firefox-default',
    url: 'http://ip-api.com/json',
  });
  assert.strictEqual(rC4.type, 'socks');
  assert.strictEqual(rC4.host, '49.7.119.247');
  assert.strictEqual(rC4.port, 5888);
  assert.strictEqual(rC4.username, 'user');
  assert.strictEqual(rC4.password, 'pass');
  assert.strictEqual(rC4.proxyDNS, true);

  // 3. Ordinary default tab (tabId=100) still routes to veil_default (127.0.0.1:28101)
  h.emitTabCreated({ id: 100, cookieStoreId: 'firefox-default', url: 'http://ip-api.com/json' });
  assert.strictEqual(state.tabIdToContext[100], 'veil_default');
  const rDef = await h.emitProxyRequest({
    tabId: 100,
    cookieStoreId: 'firefox-default',
    url: 'http://ip-api.com/json',
  });
  assert.strictEqual(rDef.type, 'socks');
  assert.strictEqual(rDef.host, '127.0.0.1');
  assert.strictEqual(rDef.port, 28101);

  // 4. Local tunnel route (c5) also respects tabIdToContext over firefox-default
  await h.emitPortMessage({ type: 'expectContext', contextId: 'veil_c5', seq: 402 });
  h.emitTabCreated({ id: 205, cookieStoreId: 'firefox-default', url: 'https://ip-api.com/json' });
  const rC5 = await h.emitProxyRequest({
    tabId: 205,
    cookieStoreId: 'firefox-default',
    url: 'https://ip-api.com/json',
  });
  assert.strictEqual(rC5.type, 'http');
  assert.strictEqual(rC5.host, '127.0.0.1');
  assert.strictEqual(rC5.port, 39901);

  // 5. Cookies observed on tab 204 with cookieStoreId="firefox-default" must be attributed to veil_c4, not veil_default
  await h.emitHeadersReceived({
    tabId: 204,
    cookieStoreId: 'firefox-default',
    url: 'https://c4.example.org/login',
    responseHeaders: [{ name: 'Set-Cookie', value: 'c4_sid=secret_c4; Path=/; HttpOnly' }],
  });
  await h.emitPortMessage({ type: 'cookies_export', reqId: 'exp-c4-gv161', contextId: 'c4', domain: 'c4.example.org' });
  await h.emitPortMessage({ type: 'cookies_export', reqId: 'exp-def-gv161', contextId: 'default', domain: 'c4.example.org' });
  await new Promise((r) => setTimeout(r, 20));
  const c4Cookies = h.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'exp-c4-gv161');
  const defCookies = h.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'exp-def-gv161');
  assert.ok(c4Cookies && c4Cookies.ok && c4Cookies.cookies.some((c) => c.name === 'c4_sid'), 'Expected c4 cookie isolated to veil_c4');
  assert.ok(defCookies && defCookies.ok && defCookies.cookies.length === 0, 'c4 cookie must never leak to veil_default');

  // 6. If veil_c4 is missing from containerProxies, tab 204 MUST fail closed rather than falling back to veil_default
  await h.emitPortMessage({
    type: 'syncRoutes',
    syncSeq: 92,
    containerProxies: {
      veil_default: { type: 'socks', host: '127.0.0.1', port: 28101, proxyDNS: true },
    },
    contextAliases: { veil_default: 'veil_default' },
  });
  const rC4FailClosed = await h.emitProxyRequest({
    tabId: 204,
    cookieStoreId: 'firefox-default',
    url: 'http://ip-api.com/json',
  });
  assert.deepStrictEqual(JSON.parse(JSON.stringify(rC4FailClosed)), { cancel: true });
}

async function testBeta15ParallelAntiMaskPaginationAndUnwrap() {
  // 1. gecko_automation.js injects __veilUnwrap without breaking repeated veil_eval calls
  const autoCode = fs.readFileSync(
    path.resolve(__dirname, '../gecko-app/app/src/main/assets/extensions/veil-proxy-router/gecko_automation.js'),
    'utf8'
  );
  let onMsgHandler = null;
  const autoWin = {
    location: { href: 'https://vue.example.org/app' },
    addEventListener() {},
  };
  autoWin.top = autoWin;
  const autoSandbox = {
    window: autoWin,
    document: { title: 'Vue App', body: null },
    location: autoWin.location,
    Promise,
    JSON,
    Object,
    String,
    Number,
    Boolean,
    Array,
    Math,
    browser: {
      runtime: {
        sendMessage: async () => ({}),
        onMessage: {
          addListener(fn) {
            onMsgHandler = fn;
          },
        },
      },
    },
  };
  autoSandbox.globalThis = autoSandbox;
  vm.runInNewContext(autoCode, autoSandbox);
  assert.strictEqual(typeof onMsgHandler, 'function');
  const u1 = await onMsgHandler({
    type: 'veil_eval',
    code: 'JSON.stringify({ t: typeof __veilUnwrap, val: __veilUnwrap({ wrappedJSObject: { __vueParentComponent: 77 } }).__vueParentComponent, plain: __veilUnwrap({ ok: 9 }).ok })',
  });
  assert.strictEqual(u1.ok, true);
  assert.deepStrictEqual(JSON.parse(u1.rawResult), { t: 'function', val: 77, plain: 9 });
  // Repeated call must not throw SyntaxError: redeclaration
  const u2 = await onMsgHandler({
    type: 'veil_eval',
    code: 'typeof __veilUnwrap',
  });
  assert.strictEqual(u2.ok, true);
  assert.strictEqual(u2.rawResult, 'function');

  // 2. background.js handleEvalInTab excludes dying popup tab and resolves surviving tab in same container
  const bgHarness = createHarness({
    tabs: [
      { id: 301, cookieStoreId: 'firefox-container-c5', url: 'https://survey.example.com/step1', active: false, status: 'complete' },
      { id: 302, cookieStoreId: 'firefox-container-c5', url: 'https://survey.example.com/popup', active: true, status: 'complete' },
      { id: 401, cookieStoreId: 'firefox-container-c2', url: 'https://survey.example.com/step1', active: false, status: 'complete' },
    ],
    onTabSendMessage: async (tabId, payload) => {
      if (tabId === 302) {
        throw new Error('Could not establish connection. Receiving end does not exist.');
      }
      return { ok: true, rawResult: `survived:${tabId}:${payload.code}` };
    },
  });
  await bgHarness.emitPortMessage({
    type: 'evalInTab',
    reqId: 'ev-popup-race',
    contextId: 'veil_c5',
    url: 'https://survey.example.com/step1',
    active: true,
    code: 'ok',
  });
  await new Promise((r) => setTimeout(r, 240));
  const evRace = bgHarness.portMessages.find((m) => m.type === 'evalInTabResult' && m.reqId === 'ev-popup-race');
  assert.ok(evRace && evRace.ok === true, 'Expected popup-close exclusion fallback to succeed on surviving container tab');
  assert.strictEqual(evRace.tabId, 301);
  assert.strictEqual(evRace.rawResult, 'survived:301:ok');

  // 3. agent_bridge.js: paginated observe(offset>0) preserves prior refs even after viewportOnly=true trailing observe,
  //    anti-mask widgets & .iw-picker__content & label.ui-checkbox & horizontal overflow scrollIntoView & jsClickAt/jsDrag
  const bridgeCode = fs.readFileSync(
    path.resolve(__dirname, '../gecko-app/app/src/main/assets/agent_bridge.js'),
    'utf8'
  );
  let scrollCalls = [];
  function makeNode(tag, opts = {}) {
    const node = {
      nodeType: 1,
      tagName: tag.toUpperCase(),
      id: opts.id || '',
      className: opts.className || '',
      type: opts.type || '',
      value: opts.value || '',
      textContent: opts.textContent || '',
      innerText: opts.innerText || opts.textContent || '',
      children: [],
      childNodes: opts.textContent ? [{ nodeType: 3, nodeValue: opts.textContent }] : [],
      attributes: Object.assign({}, opts.attrs || {}),
      style: Object.assign({ display: 'block', visibility: 'visible', opacity: '1' }, opts.style || {}),
      parentElement: null,
      ownerDocument: null,
      isConnected: true,
      disabled: !!opts.disabled,
      control: opts.control || null,
      rect: opts.rect || { left: 10, top: 10, right: 120, bottom: 50, width: 110, height: 40 },
      clicked: 0,
      focused: 0,
      events: [],
      appendChild(c) {
        c.parentElement = this;
        c.ownerDocument = this.ownerDocument;
        this.children.push(c);
        this.childNodes.push(c);
        return c;
      },
      getAttribute(k) {
        if (k === 'class') return this.className;
        return Object.prototype.hasOwnProperty.call(this.attributes, k) ? this.attributes[k] : null;
      },
      hasAttribute(k) {
        if (k === 'class') return !!this.className;
        return Object.prototype.hasOwnProperty.call(this.attributes, k);
      },
      setAttribute(k, v) {
        this.attributes[k] = String(v);
      },
      getBoundingClientRect() {
        return this.rect;
      },
      contains(other) {
        let p = other;
        while (p) {
          if (p === this) return true;
          p = p.parentElement;
        }
        return false;
      },
      scrollIntoView(arg) {
        scrollCalls.push({ id: this.id || this.className || this.tagName, arg });
        if (this.rect && this.rect.left > 1000) {
          this.rect = { left: 200, top: 200, right: 300, bottom: 240, width: 100, height: 40 };
        }
      },
      focus() {
        this.focused++;
        if (this.ownerDocument) this.ownerDocument.activeElement = this;
      },
      click() {
        this.clicked++;
      },
      dispatchEvent(ev) {
        this.events.push(ev && ev.type ? ev.type : 'unknown');
        return true;
      },
      querySelector(sel) {
        const list = this.querySelectorAll(sel);
        return list.length > 0 ? list[0] : null;
      },
      querySelectorAll(sel) {
        const parts = sel.split(',').map((s) => s.trim()).filter(Boolean);
        const out = [];
        const walk = (n) => {
          for (const c of n.children || []) {
            const cTag = (c.tagName || '').toLowerCase();
            const cCls = c.className || '';
            const matched = parts.some((p) => {
              if (p.startsWith('.')) return cCls.split(/\s+/).includes(p.slice(1));
              if (p === '[role="option"]') return c.getAttribute('role') === 'option';
              if (p === '[data-value]') return c.hasAttribute('data-value');
              return cTag === p;
            });
            if (matched) out.push(c);
            walk(c);
          }
        };
        walk(this);
        return out;
      },
      closest(sel) {
        const parts = sel.split(',').map((s) => s.trim()).filter(Boolean);
        let cur = this;
        while (cur) {
          const cTag = (cur.tagName || '').toLowerCase();
          const cCls = (cur.className || '').split(/\s+/);
          if (parts.some((p) => (p.startsWith('.') ? cCls.includes(p.slice(1)) : cTag === p))) {
            return cur;
          }
          cur = cur.parentElement;
        }
        return null;
      },
    };
    return node;
  }

  let hitOverride = null;
  const doc = {
    title: 'Components Test',
    activeElement: null,
    documentElement: { clientWidth: 1280, clientHeight: 720 },
    body: null,
    querySelector(sel) { return this.body.querySelector(sel); },
    querySelectorAll(sel) { return this.body.querySelectorAll(sel); },
    getElementById() { return null; },
    elementFromPoint(x, y) {
      if (typeof hitOverride === 'function') return hitOverride(x, y);
      return null;
    },
  };
  doc.body = makeNode('body');
  doc.body.ownerDocument = doc;

  const addrBox = makeNode('div', { className: 'address-container', rect: { left: 10, top: 10, right: 200, bottom: 50, width: 190, height: 40 } });
  const addrMask = makeNode('div', { className: 'mask', style: { display: 'block', visibility: 'visible', opacity: '0' }, rect: { left: 10, top: 10, right: 200, bottom: 50, width: 190, height: 40 } });
  addrBox.appendChild(addrMask);

  const elSelect = makeNode('div', { className: 'el-select', textContent: 'Choose City', rect: { left: 10, top: 60, right: 200, bottom: 100, width: 190, height: 40 } });
  const vanField = makeNode('div', { className: 'van-field', textContent: 'Region', rect: { left: 10, top: 110, right: 200, bottom: 150, width: 190, height: 40 } });
  const hiddenCb = makeNode('input', { type: 'checkbox', style: { display: 'none', visibility: 'hidden', opacity: '0' }, rect: { left: 0, top: 0, right: 0, bottom: 0, width: 0, height: 0 } });
  const uiCb = makeNode('label', { className: 'ui-checkbox', textContent: 'Agree Terms', control: hiddenCb, rect: { left: 10, top: 160, right: 160, bottom: 190, width: 150, height: 30 } });
  uiCb.appendChild(hiddenCb);

  const pickerItem = makeNode('div', { className: 'iw-picker__item', style: { cursor: 'pointer' }, rect: { left: 10, top: 200, right: 220, bottom: 240, width: 210, height: 40 } });
  const pickerContent = makeNode('div', { className: 'iw-picker__content', textContent: 'Beijing', rect: { left: 15, top: 205, right: 215, bottom: 235, width: 200, height: 30 } });
  pickerItem.appendChild(pickerContent);

  const optCard = makeNode('div', { attrs: { 'data-value': 'opt_a' }, textContent: 'Option A', rect: { left: 10, top: 250, right: 200, bottom: 290, width: 190, height: 40 } });
  const offscreenBtn = makeNode('button', { id: 'wide-right-btn', textContent: 'Submit Right', rect: { left: 1400, top: 200, right: 1520, bottom: 240, width: 120, height: 40 } });

  [addrBox, elSelect, vanField, uiCb, pickerItem, optCard, offscreenBtn].forEach((n) => doc.body.appendChild(n));

  // Simulate transparent sibling mask over elSelect at center
  const localMask = makeNode('div', { className: 'el-input__suffix mask', style: { display: 'block', visibility: 'visible', opacity: '0' }, rect: { left: 10, top: 60, right: 200, bottom: 100, width: 190, height: 40 } });
  elSelect.parentElement.appendChild(localMask);
  hitOverride = (x, y) => {
    if (y >= 60 && y <= 100) return localMask;
    if (y >= 10 && y <= 50) return addrMask;
    if (y >= 200 && y <= 240 && x >= 200 && x <= 300) return offscreenBtn;
    return null;
  };

  const bridgeWin = {
    innerWidth: 1280,
    innerHeight: 720,
    visualViewport: { width: 1280, height: 720, offsetLeft: 0, offsetTop: 0, scale: 1 },
    scrollY: 0,
    location: { href: 'https://pc.example.com/form' },
    document: doc,
    getComputedStyle(el) {
      return el.style || { display: 'block', visibility: 'visible', opacity: '1' };
    },
  };
  const bridgeSandbox = {
    window: bridgeWin,
    document: doc,
    location: bridgeWin.location,
    Node: { ELEMENT_NODE: 1, TEXT_NODE: 3 },
    URL,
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
    Date,
    Proxy,
    Event: class Event { constructor(t, o) { Object.assign(this, o, { type: t }); } },
    MouseEvent: class MouseEvent { constructor(t, o) { Object.assign(this, o, { type: t }); } },
    PointerEvent: class PointerEvent { constructor(t, o) { Object.assign(this, o, { type: t }); } },
    KeyboardEvent: class KeyboardEvent { constructor(t, o) { Object.assign(this, o, { type: t }); } },
    setTimeout: setTimeout,
    MutationObserver: undefined,
  };
  vm.runInNewContext(bridgeCode, bridgeSandbox);
  const b = bridgeWin.__acidBridge;

  // Observe page 1 (offset=0, limit=3) -> gets e1..e3
  const p1 = b.observe({ offset: 0, limit: 3 });
  assert.strictEqual(p1.ok, true);
  assert.strictEqual(p1.elements.length, 3);
  // Simulate trailing action observe(viewportOnly=true) in between
  b.observe({ offset: 0, limit: 2, viewportOnly: true });
  // Now observe page 2 (offset=3, limit=10) -> must retain e1..e3 AND append e4..
  const p2 = b.observe({ offset: 3, limit: 10 });
  assert.strictEqual(p2.ok, true);
  assert.ok(p2.elements.length >= 4, 'Expected remaining custom widgets in page 2');
  const allObsLabels = p1.elements.concat(p2.elements).map((x) => x.label);
  assert.ok(allObsLabels.includes('Choose City'), 'Expected .el-select detected despite local mask');
  assert.ok(allObsLabels.includes('Region'), 'Expected .van-field detected');
  assert.ok(allObsLabels.includes('Agree Terms'), 'Expected label.ui-checkbox detected');
  assert.ok(allObsLabels.includes('Beijing'), 'Expected .iw-picker__content preferred over .iw-picker__item');
  assert.ok(allObsLabels.includes('Option A'), 'Expected [data-value] card detected');

  // Verify e1 (from page 1) AND e4+ (from page 2) both still resolve cleanly!
  const prepE1 = b.prepareClick({ ref: 'e1' });
  assert.strictEqual(prepE1.ok, true, 'e1 from page 1 must remain clickable after offset>0 page 2');
  const prepCity = b.prepareClick({ ref: 'e2' });
  assert.strictEqual(prepCity.ok, true);
  assert.strictEqual(prepCity.occluded, false, 'Local transparent mask must not falsely mark el-select as occluded');

  // Horizontal overflow self-healing prepareClick
  scrollCalls = [];
  const wideBtnMeta = p2.elements.find((e) => e.label === 'Submit Right');
  assert.ok(wideBtnMeta && wideBtnMeta.ref, 'Expected wide right button in observe');
  const prepWide = b.prepareClick({ ref: wideBtnMeta.ref });
  assert.strictEqual(prepWide.ok, true);
  assert.ok(scrollCalls.some((s) => s.id === 'wide-right-btn' && s.arg && s.arg.inline === 'center'),
    'Expected scrollIntoView({ inline: "center" }) for horizontally overflowing element');

  // jsClickAt & jsDrag & pressKey(key, targetRef)
  const clickAtRes = b.jsClickAt(250, 220);
  assert.strictEqual(clickAtRes.ok, true);
  assert.strictEqual(clickAtRes.strategy, 'DOM_ELEMENT_FROM_POINT');
  assert.ok(offscreenBtn.events.includes('pointerover') && offscreenBtn.events.includes('pointerdown') && offscreenBtn.clicked >= 1);

  const dragRes = b.jsDrag(250, 220, 450, 220, 300);
  assert.strictEqual(dragRes.ok, true);
  assert.strictEqual(dragRes.strategy, 'DOM_SYNTHETIC_DRAG');
  assert.ok(dragRes.steps >= 16, 'Expected upgraded human drag steps >= 16');
  assert.ok(offscreenBtn.events.includes('pointermove') && offscreenBtn.events.includes('pointerup'));

  const dragAsyncRes = await b.jsDragAsync(250, 220, 450, 220, 200);
  assert.strictEqual(dragAsyncRes.ok, true);
  assert.strictEqual(dragAsyncRes.strategy, 'DOM_SYNTHETIC_DRAG_ASYNC');
  assert.ok(dragAsyncRes.steps >= 16);

  const pressRes = b.pressKey('Enter', wideBtnMeta.ref);
  assert.strictEqual(pressRes.ok, true);
  assert.ok(offscreenBtn.focused >= 1);
}

async function testPerContainerEnvSyncAndHeaderSanitization() {
  const { decodeEnvFromUrl } = require(path.join(
    __dirname,
    '..',
    'gecko-app/app/src/main/assets/extensions/veil-proxy-router/fp_stealth.js'
  ));

  const h = createHarness();
  h.emitPortMessage({
    type: 'syncRoutes',
    syncSeq: 7,
    containerProxies: {
      veil_default: { type: 'direct' },
      veil_c1: { type: 'socks', host: '127.0.0.1', port: 19001, proxyDNS: true },
      veil_c2: { type: 'socks', host: '127.0.0.1', port: 19002, proxyDNS: true },
    },
    containerEnvs: {
      veil_default: {
        isolated: false,
        gpc: true,
        webrtcMode: 'off',
      },
      veil_c1: {
        isolated: true,
        gpc: true,
        acceptLanguage: 'en-US,en;q=0.9',
        timezone: 'America/New_York',
        webrtcMode: 'sanitize',
      },
      veil_c2: {
        isolated: true,
        gpc: false,
        acceptLanguage: 'ja-JP,ja;q=0.9,en;q=0.8',
        timezone: 'Asia/Tokyo',
        webrtcMode: 'block',
      },
    },
  });

  // 1. Verify containerEnvs stored & persisted
  const state = h.hooks.exports.getState();
  assert.strictEqual(state.containerEnvs.veil_c1.timezone, 'America/New_York');
  assert.strictEqual(state.containerEnvs.veil_c2.timezone, 'Asia/Tokyo');
  await new Promise((r) => setTimeout(r, 10));
  assert.ok(h.storageData.veil_container_envs_v1, 'Expected containerEnvs persisted in storage.local');

  // 2. Map tab 501 -> veil_c1 (even when cookieStoreId is firefox-default) and cookieStore firefox-container-veil_c2 -> veil_c2
  h.emitPortMessage({ type: 'expectContext', seq: 1, contextId: 'veil_c1' });
  h.emitTabCreated({ id: 501, cookieStoreId: 'firefox-default' });

  // Priority check: non-default cookieStoreId > tabIdToContext[tabId] > firefox-container-* > veil_default
  assert.strictEqual(
    h.hooks.exports.resolveContextIdForDetails({ tabId: 501, cookieStoreId: 'firefox-container-veil_c2' }),
    'veil_c2'
  );
  assert.strictEqual(
    h.hooks.exports.resolveContextIdForDetails({ tabId: 501, cookieStoreId: 'firefox-default' }),
    'veil_c1'
  );
  assert.strictEqual(
    h.hooks.exports.resolveContextIdForDetails({ tabId: -1, cookieStoreId: 'firefox-container-99' }),
    'veil_99'
  );
  assert.strictEqual(
    h.hooks.exports.resolveContextIdForDetails({ tabId: 999, cookieStoreId: 'firefox-default' }),
    'veil_default'
  );

  // 3. proxy.onRequest must bypass __veil_fp__.invalid directly
  const proxyRes = h.emitProxyRequest({
    url: 'https://__veil_fp__.invalid/cfg?t=1',
    tabId: 501,
    cookieStoreId: 'firefox-default',
  });
  assert.strictEqual(proxyRes && proxyRes.type, 'direct');

  // 4. webRequest.onBeforeRequest redirects to moz-extension://.../cfg.json?p=<b64>
  const redir1 = await h.emitBeforeRequest({
    url: 'https://__veil_fp__.invalid/cfg?t=123',
    tabId: 501,
    cookieStoreId: 'firefox-default',
  });
  assert.ok(redir1 && redir1.redirectUrl.startsWith('moz-extension://test-ext-uuid/cfg.json?p='));
  const decoded1 = decodeEnvFromUrl(redir1.redirectUrl);
  assert.strictEqual(decoded1.timezone, 'America/New_York');
  assert.strictEqual(decoded1.gpc, true);

  const redir2 = await h.emitBeforeRequest({
    url: 'https://__veil_fp__.invalid/cfg?t=456',
    tabId: 501,
    cookieStoreId: 'firefox-container-veil_c2',
  });
  const decoded2 = decodeEnvFromUrl(redir2.redirectUrl);
  assert.strictEqual(decoded2.timezone, 'Asia/Tokyo');
  assert.strictEqual(decoded2.gpc, false);

  // 4b. When details reports firefox-default and tabIdToContext is empty (e.g. background restart/race),
  //     handleBeforeRequest falls back to browser.tabs.get(tabId) and resolves container env
  const hRace = createHarness({
    tabs: [
      { id: 777, cookieStoreId: 'firefox-container-veil_c2', url: 'https://example.jp/', active: false },
    ],
  });
  hRace.emitPortMessage({
    type: 'syncRoutes',
    syncSeq: 8,
    containerProxies: {
      veil_default: { type: 'direct' },
      veil_c2: { type: 'socks', host: '127.0.0.1', port: 19002, proxyDNS: true },
    },
    containerEnvs: {
      veil_default: { isolated: false, gpc: true, seed: 111 },
      veil_c2: { isolated: true, gpc: false, timezone: 'Asia/Tokyo', seed: 222 },
    },
  });
  const redirRace = await hRace.emitBeforeRequest({
    url: 'https://__veil_fp__.invalid/cfg?t=789',
    tabId: 777,
    cookieStoreId: 'firefox-default',
  });
  const decodedRace = decodeEnvFromUrl(redirRace.redirectUrl);
  assert.strictEqual(decodedRace.timezone, 'Asia/Tokyo');
  assert.strictEqual(decodedRace.seed, 222);
  assert.strictEqual(hRace.hooks.exports.getState().tabIdToContext[777], 'veil_c2');

  // 5. handleBeforeSendHeaders strips Sec-CH-UA* & X-Requested-With, aligns Accept-Language & Sec-GPC
  const hdrRes1 = h.emitBeforeSendHeaders({
    url: 'https://example.com/api',
    tabId: 501,
    cookieStoreId: 'firefox-default',
    requestHeaders: [
      { name: 'User-Agent', value: 'Mozilla/5.0' },
      { name: 'Sec-CH-UA', value: '"Chromium";v="130"' },
      { name: 'Sec-CH-UA-Mobile', value: '?1' },
      { name: 'X-Requested-With', value: 'com.acid.browser' },
      { name: 'Accept-Language', value: 'zh-CN,zh;q=0.9' },
    ],
  });
  assert.ok(hdrRes1 && Array.isArray(hdrRes1.requestHeaders));
  const names1 = hdrRes1.requestHeaders.map((x) => x.name.toLowerCase());
  assert.ok(!names1.includes('sec-ch-ua'));
  assert.ok(!names1.includes('sec-ch-ua-mobile'));
  assert.ok(!names1.includes('x-requested-with'));
  assert.strictEqual(
    hdrRes1.requestHeaders.find((x) => x.name.toLowerCase() === 'accept-language').value,
    'en-US,en;q=0.9'
  );
  assert.strictEqual(
    hdrRes1.requestHeaders.find((x) => x.name.toLowerCase() === 'sec-gpc').value,
    '1'
  );

  // Container c2 has gpc:false -> Sec-GPC should NOT be added, Accept-Language should be ja-JP
  const hdrRes2 = h.emitBeforeSendHeaders({
    url: 'https://example.jp/',
    tabId: 501,
    cookieStoreId: 'firefox-container-veil_c2',
    requestHeaders: [{ name: 'User-Agent', value: 'Mozilla/5.0' }],
  });
  assert.ok(hdrRes2 && Array.isArray(hdrRes2.requestHeaders));
  assert.strictEqual(
    hdrRes2.requestHeaders.find((x) => x.name.toLowerCase() === 'accept-language').value,
    'ja-JP,ja;q=0.9,en;q=0.8'
  );
  assert.strictEqual(
    hdrRes2.requestHeaders.find((x) => x.name.toLowerCase() === 'sec-gpc'),
    undefined
  );

  // 6. Loopback requests pass through handleBeforeSendHeaders untouched & evalInTab with contextId never crosses to unmapped same-URL tab
  const lbRes = h.emitBeforeSendHeaders({
    url: 'http://127.0.0.1:3090/mcp',
    tabId: 501,
    cookieStoreId: 'firefox-default',
    requestHeaders: [{ name: 'User-Agent', value: 'VeilBridge/1.0' }],
  });
  assert.deepStrictEqual(JSON.parse(JSON.stringify(lbRes)), {});

  const crossHarness = createHarness({
    tabs: [
      { id: 801, cookieStoreId: 'firefox-container-99', url: 'https://survey.example.com/q1', active: true, status: 'complete' },
    ],
  });
  await crossHarness.emitPortMessage({
    type: 'evalInTab',
    reqId: 'ev-no-cross',
    contextId: 'veil_c5',
    url: 'https://survey.example.com/q1',
    code: '1+1',
  });
  await new Promise((r) => setTimeout(r, 80));
  const evNoCross = crossHarness.portMessages.find((m) => m.type === 'evalInTabResult' && m.reqId === 'ev-no-cross');
  assert.ok(evNoCross && evNoCross.ok === false && evNoCross.error === 'GECKO_TAB_NOT_FOUND',
    'Expected evalInTab with explicit contextId to never cross into unmapped same-URL tab');

  console.log('testPerContainerEnvSyncAndHeaderSanitization PASS');
}

main()
  .then(() => testDirectStoreIdContainerResolution())
  .then(() => testAgentBridgeObserveAndReadEnhancements())
  .then(() => testCookieContextNormalizationAndDocumentCookieMerge())
  .then(() => testGeckoView161FirefoxDefaultTabWithPendingContainerRoute())
  .then(() => testBeta15ParallelAntiMaskPaginationAndUnwrap())
  .then(() => testPerContainerEnvSyncAndHeaderSanitization())
  .catch((err) => {
    console.error(err);
    process.exit(1);
  });
