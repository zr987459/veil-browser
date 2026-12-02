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

function createHarness() {
  const storageData = {};
  const portMessages = [];
  let onMessageListener = null;
  let onTabCreatedListener = null;
  let onTabRemovedListener = null;
  let onProxyRequestListener = null;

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
      cookies: {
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

  // 9. cookies_export on unmapped context returns COOKIE_STORE_UNMAPPED
  await h.emitPortMessage({ type: 'cookies_export', reqId: 'req-unmapped', contextId: 'veil_unmapped', domain: 'example.com' });
  await new Promise((r) => setTimeout(r, 10));
  const unmappedResp = h.portMessages.find((m) => m.type === 'cookieResult' && m.reqId === 'req-unmapped');
  assert.ok(unmappedResp && !unmappedResp.ok && unmappedResp.error === 'COOKIE_STORE_UNMAPPED');

  console.log('ALL_PROXY_ROUTER_TESTS_PASSED');
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
