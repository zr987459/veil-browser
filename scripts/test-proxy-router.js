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
        onMessage: {
          addListener(fn) {
            onRuntimeMessageListener = fn;
          },
        },
      },
      tabs: {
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

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
