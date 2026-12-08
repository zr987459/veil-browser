#!/usr/bin/env node
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const stealthPath = path.join(
  __dirname,
  '..',
  'gecko-app/app/src/main/assets/extensions/veil-proxy-router/fp_stealth.js'
);
const stealthCode = fs.readFileSync(stealthPath, 'utf8');
const {
  isExemptHref,
  decodeEnvFromUrl,
  createStealthEngine,
} = require(stealthPath);

function createMockWindow(options) {
  const opts = options || {};
  const nativeUa = opts.nativeUa || 'Mozilla/5.0 (Android 10; Mobile; rv:161.0) Gecko/161.0 Firefox/161.0';
  const smStyle = !!opts.spiderMonkeyToString;

  // Build an isolated VM context so Date, Function, Object, Proxy, Intl, etc. are independent per mock window
  const ctx = vm.createContext({
    console,
  });

  vm.runInContext(`
    (function() {
      globalThis.Object = Object;
      globalThis.Function = Function;
      globalThis.Array = Array;
      globalThis.Date = Date;
      globalThis.Intl = Intl;
      globalThis.Proxy = Proxy;
      globalThis.Reflect = Reflect;
      globalThis.Promise = Promise;
      globalThis.Map = Map;
      globalThis.Set = Set;
      globalThis.WeakMap = WeakMap;
      globalThis.WeakSet = WeakSet;
      globalThis.Error = Error;
      var origToStr = Function.prototype.toString;
      if (${smStyle}) {
        Function.prototype.toString = function toString() {
          var s = origToStr.call(this);
          if (s.indexOf('[native code]') >= 0) {
            var fnName = this.name || '';
            return 'function ' + fnName + '() {\\n    [native code]\\n}';
          }
          return s;
        };
      }

      globalThis.window = globalThis;
      globalThis.Window = function Window() {};
      globalThis.DOMException = function DOMException(msg, name) {
        var e = new Error(msg);
        e.name = name || 'DOMException';
        return e;
      };
      globalThis.DOMException.prototype = Error.prototype;

      globalThis.Navigator = function Navigator() {};
      Object.defineProperties(Navigator.prototype, {
        userAgent: { get: function userAgent() { return ${JSON.stringify(nativeUa)}; }, enumerable: true, configurable: true },
        appVersion: { get: function appVersion() { return '5.0'; }, enumerable: true, configurable: true },
        platform: { get: function platform() { return 'Linux aarch64'; }, enumerable: true, configurable: true },
        oscpu: { get: function oscpu() { return 'Linux aarch64'; }, enumerable: true, configurable: true },
        vendor: { get: function vendor() { return ''; }, enumerable: true, configurable: true },
        product: { get: function product() { return 'Gecko'; }, enumerable: true, configurable: true },
        productSub: { get: function productSub() { return '20100101'; }, enumerable: true, configurable: true },
        language: { get: function language() { return 'zh-CN'; }, enumerable: true, configurable: true },
        languages: { get: function languages() { return ['zh-CN']; }, enumerable: true, configurable: true },
        hardwareConcurrency: { get: function hardwareConcurrency() { return 4; }, enumerable: true, configurable: true },
        maxTouchPoints: { get: function maxTouchPoints() { return 5; }, enumerable: true, configurable: true },
        webdriver: { get: function webdriver() { return true; }, enumerable: true, configurable: true },
      });

      globalThis.MediaDevices = function MediaDevices() {};
      MediaDevices.prototype.enumerateDevices = function enumerateDevices() { return Promise.resolve([{ kind: 'audioinput' }]); };
      MediaDevices.prototype.getUserMedia = function getUserMedia() { return Promise.resolve({ id: 'stream' }); };
      MediaDevices.prototype.getDisplayMedia = function getDisplayMedia() { return Promise.resolve({ id: 'display' }); };
      var md = new MediaDevices();
      Object.defineProperty(Navigator.prototype, 'mediaDevices', { get: function() { return md; }, enumerable: true, configurable: true });
      globalThis.navigator = new Navigator();

      globalThis.Screen = function Screen() {};
      Object.defineProperties(Screen.prototype, {
        width: { get: function() { return 360; }, enumerable: true, configurable: true },
        height: { get: function() { return 800; }, enumerable: true, configurable: true },
        availWidth: { get: function() { return 360; }, enumerable: true, configurable: true },
        availHeight: { get: function() { return 800; }, enumerable: true, configurable: true },
        colorDepth: { get: function() { return 24; }, enumerable: true, configurable: true },
        pixelDepth: { get: function() { return 24; }, enumerable: true, configurable: true },
      });
      globalThis.ScreenOrientation = function ScreenOrientation() {};
      Object.defineProperties(ScreenOrientation.prototype, {
        type: { get: function() { return 'landscape-primary'; }, enumerable: true, configurable: true },
        angle: { get: function() { return 90; }, enumerable: true, configurable: true },
      });
      Screen.prototype.orientation = new ScreenOrientation();
      globalThis.screen = new Screen();
      globalThis.__rawViewport = { innerW: 360, innerH: 680, clientW: 360, clientH: 680, vvW: 360, vvH: 680 };
      Object.defineProperty(globalThis, 'devicePixelRatio', { get: function() { return 3; }, configurable: true });
      Object.defineProperty(globalThis, 'outerWidth', { get: function() { return 360; }, configurable: true });
      Object.defineProperty(globalThis, 'outerHeight', { get: function() { return 800; }, configurable: true });
      Object.defineProperty(globalThis, 'innerWidth', { get: function() { return globalThis.__rawViewport.innerW; }, configurable: true });
      Object.defineProperty(globalThis, 'innerHeight', { get: function() { return globalThis.__rawViewport.innerH; }, configurable: true });
      Object.defineProperty(globalThis, 'screenX', { get: function() { return 0; }, configurable: true });
      Object.defineProperty(globalThis, 'screenY', { get: function() { return 0; }, configurable: true });
      Object.defineProperty(globalThis, 'screenLeft', { get: function() { return 0; }, configurable: true });
      Object.defineProperty(globalThis, 'screenTop', { get: function() { return 0; }, configurable: true });

      globalThis.VisualViewport = function VisualViewport() {};
      Object.defineProperties(VisualViewport.prototype, {
        width: { get: function() { return globalThis.__rawViewport.vvW; }, enumerable: true, configurable: true },
        height: { get: function() { return globalThis.__rawViewport.vvH; }, enumerable: true, configurable: true },
      });
      globalThis.visualViewport = new VisualViewport();

      globalThis.MediaQueryList = function MediaQueryList(q, m) {
        this.media = q;
        this.matches = !!m;
        this._listeners = [];
      };
      MediaQueryList.prototype.addEventListener = function addEventListener(t, fn) {
        this._listeners.push(fn);
      };
      globalThis.matchMedia = function matchMedia(q) {
        return new MediaQueryList(q, false);
      };

      globalThis.Element = function Element(tag) { this.tagName = tag || 'DIV'; this._cw = 120; this._ch = 40; };
      Object.defineProperties(Element.prototype, {
        clientWidth: { get: function() { return this === globalThis.document.documentElement ? globalThis.__rawViewport.clientW : (this._cw || 0); }, enumerable: true, configurable: true },
        clientHeight: { get: function() { return this === globalThis.document.documentElement ? globalThis.__rawViewport.clientH : (this._ch || 0); }, enumerable: true, configurable: true },
      });
      var origRect = function getBoundingClientRect() { return { x: 1, y: 2, width: 100, height: 20 }; };
      var origRects = function getClientRects() { return [{ x: 1, y: 2, width: 100, height: 20 }]; };
      Element.prototype.getBoundingClientRect = origRect;
      Element.prototype.getClientRects = origRects;
      globalThis.__origGetBoundingClientRect = origRect;
      globalThis.__origGetClientRects = origRects;

      globalThis.WebGLRenderingContext = function WebGLRenderingContext() {};
      WebGLRenderingContext.prototype.getParameter = function getParameter(p) {
        if (p === 0x1F00) return 'Mozilla';
        if (p === 0x1F01) return 'Mali-T760, or similar';
        if (p === 0x9245) return 'RawVendor';
        if (p === 0x9246) return 'RawRenderer';
        return null;
      };
      WebGLRenderingContext.prototype.getExtension = function getExtension(name) {
        if (name === 'WEBGL_debug_renderer_info') return { UNMASKED_VENDOR_WEBGL: 0x9245, UNMASKED_RENDERER_WEBGL: 0x9246 };
        return null;
      };
      globalThis.WebGL2RenderingContext = function WebGL2RenderingContext() {};
      WebGL2RenderingContext.prototype.getParameter = WebGLRenderingContext.prototype.getParameter;
      WebGL2RenderingContext.prototype.getExtension = WebGLRenderingContext.prototype.getExtension;

      globalThis.CanvasRenderingContext2D = function CanvasRenderingContext2D(canvas) {
        this._canvas = canvas;
      };
      CanvasRenderingContext2D.prototype.getImageData = function getImageData(x, y, w, h) {
        var copy = new Uint8ClampedArray(this._canvas._pixels);
        return { width: w, height: h, data: copy };
      };
      CanvasRenderingContext2D.prototype.putImageData = function putImageData(imgData) {
        this._canvas._pixels = new Uint8ClampedArray(imgData.data);
      };

      globalThis.HTMLCanvasElement = function HTMLCanvasElement() {
        this.width = 4;
        this.height = 4;
        this._pixels = new Uint8ClampedArray(4 * 4 * 4);
        for (var i = 0; i < this._pixels.length; i += 4) {
          this._pixels[i] = 100;
          this._pixels[i + 1] = 150;
          this._pixels[i + 2] = 200;
          this._pixels[i + 3] = 255;
        }
        this._ctx2d = new CanvasRenderingContext2D(this);
      };
      HTMLCanvasElement.prototype.getContext = function getContext(type) {
        return type === '2d' ? this._ctx2d : null;
      };
      HTMLCanvasElement.prototype.toDataURL = function toDataURL() {
        return 'data:image/png;base64,' + Array.from(this._pixels).join(',');
      };
      HTMLCanvasElement.prototype.toBlob = function toBlob(cb) {
        cb({ size: this._pixels.length, bytes: Array.from(this._pixels) });
      };

      globalThis.OffscreenCanvas = function OffscreenCanvas(w, h) {
        this.width = w;
        this.height = h;
        this._pixels = new Uint8ClampedArray(w * h * 4);
        for (var i = 0; i < this._pixels.length; i += 4) {
          this._pixels[i] = 80;
          this._pixels[i + 1] = 90;
          this._pixels[i + 2] = 100;
          this._pixels[i + 3] = 255;
        }
        this._ctx2d = new CanvasRenderingContext2D(this);
      };
      OffscreenCanvas.prototype.getContext = function getContext(type) {
        return type === '2d' ? this._ctx2d : null;
      };
      OffscreenCanvas.prototype.convertToBlob = function convertToBlob() {
        return Promise.resolve({ bytes: Array.from(this._pixels) });
      };

      var docRootEl = new Element('HTML');
      globalThis.document = {
        documentElement: docRootEl,
        createElement: function createElement(tag) {
          if (String(tag).toLowerCase() === 'canvas') return new HTMLCanvasElement();
          return new Element(String(tag).toUpperCase());
        }
      };

      globalThis.AudioBuffer = function AudioBuffer(len) {
        this.numberOfChannels = 2;
        this._channels = [new Float32Array(len), new Float32Array(len)];
        for (var i = 0; i < len; i++) {
          this._channels[0][i] = 0.25;
          this._channels[1][i] = -0.25;
        }
      };
      AudioBuffer.prototype.getChannelData = function getChannelData(ch) {
        return this._channels[ch];
      };
      AudioBuffer.prototype.copyFromChannel = function copyFromChannel(dest, ch, start) {
        var src = this._channels[ch];
        var off = start || 0;
        for (var i = 0; i < dest.length && off + i < src.length; i++) {
          dest[i] = src[off + i];
        }
      };

      globalThis.OfflineAudioContext = function OfflineAudioContext(channels, length) {
        this._len = typeof length === 'number' && length > 0 ? length : 64;
      };
      OfflineAudioContext.prototype.startRendering = function startRendering() {
        var len = this._len || 64;
        var buf = new AudioBuffer(len);
        for (var i = 0; i < len; i++) {
          buf._channels[0][i] = Math.sin(i * 0.05) * 0.5 + 0.1;
          buf._channels[1][i] = Math.cos(i * 0.05) * 0.5 - 0.1;
        }
        return Promise.resolve(buf);
      };

      globalThis.RTCPeerConnection = function RTCPeerConnection(cfg) {
        this._cfg = cfg;
        this._listeners = {};
        this._onice = null;
        this._localDesc = {
          type: 'offer',
          sdp: [
            'v=0',
            'a=candidate:1 1 udp 2122260223 192.168.1.55 54321 typ host',
            'a=candidate:2 1 udp 2122194687 abcdef.local 54322 typ host',
            'a=candidate:3 1 udp 1686052607 198.51.100.42 40001 typ srflx raddr 0.0.0.0 rport 0',
            'a=candidate:4 1 udp 41885439 203.0.113.9 50002 typ relay'
          ].join('\\r\\n')
        };
      };
      RTCPeerConnection.prototype.addEventListener = function addEventListener(type, fn) {
        if (!this._listeners[type]) this._listeners[type] = [];
        this._listeners[type].push(fn);
      };
      RTCPeerConnection.prototype.removeEventListener = function removeEventListener(type, fn) {
        var arr = this._listeners[type] || [];
        var idx = arr.indexOf(fn);
        if (idx >= 0) arr.splice(idx, 1);
      };
      Object.defineProperty(RTCPeerConnection.prototype, 'onicecandidate', {
        get: function() { return this._onice; },
        set: function(fn) { this._onice = fn; },
        enumerable: true,
        configurable: true
      });
      RTCPeerConnection.prototype._emitCandidate = function(candStr) {
        var ev = candStr === null ? { candidate: null } : { candidate: { candidate: candStr } };
        if (this._onice) this._onice.call(this, ev);
        var list = this._listeners['icecandidate'] || [];
        for (var i = 0; i < list.length; i++) list[i].call(this, ev);
      };
      RTCPeerConnection.prototype.setConfiguration = function setConfiguration(cfg) {
        this._cfg = cfg;
      };
      RTCPeerConnection.prototype.getConfiguration = function getConfiguration() {
        return this._cfg;
      };
      RTCPeerConnection.prototype.createOffer = function createOffer() {
        return Promise.resolve(this._localDesc);
      };
      RTCPeerConnection.prototype.createAnswer = function createAnswer() {
        return Promise.resolve({ type: 'answer', sdp: this._localDesc.sdp });
      };
      Object.defineProperty(RTCPeerConnection.prototype, 'localDescription', {
        get: function() { return this._localDesc; },
        enumerable: true,
        configurable: true
      });
      RTCPeerConnection.prototype.getStats = function getStats() {
        var m = new Map();
        m.set('cand1', { type: 'local-candidate', candidateType: 'host', ip: '192.168.1.55' });
        m.set('cand2', { type: 'local-candidate', candidateType: 'srflx', ip: '198.51.100.42' });
        m.set('cand3', { type: 'local-candidate', candidateType: 'prflx', ip: '198.51.100.43' });
        m.set('cand4', { type: 'local-candidate', candidateType: 'relay', ip: '203.0.113.9' });
        m.set('pair1', { type: 'candidate-pair', state: 'succeeded' });
        return Promise.resolve(m);
      };

      globalThis.Node = function Node() {};
      Node.prototype.appendChild = function appendChild(child) { return child; };
      Node.prototype.insertBefore = function insertBefore(child) { return child; };
      Node.prototype.replaceChild = function replaceChild(child) { return child; };
      Element.prototype.append = function append(child) { return child; };
      Element.prototype.prepend = function prepend(child) { return child; };

      globalThis.HTMLIFrameElement = function HTMLIFrameElement() {
        this.tagName = 'IFRAME';
        this._cw = null;
      };
      Object.defineProperty(HTMLIFrameElement.prototype, 'contentWindow', {
        get: function() { return this._cw; },
        enumerable: true,
        configurable: true
      });
    })();
  `, ctx);

  return ctx;
}

function testExemptionsAndUrlDecoding() {
  // Top-level about:blank / about:srcdoc without opener -> exempt
  const topWin = { opener: null };
  topWin.top = topWin;
  assert.strictEqual(isExemptHref('about:blank', topWin), true);
  assert.strictEqual(isExemptHref('about:srcdoc', topWin), true);
  assert.strictEqual(isExemptHref('about:config', topWin), true);
  assert.strictEqual(isExemptHref('about:addons', topWin), true);

  // Sub-frame about:blank / about:srcdoc -> NOT exempt (must patch)
  const subFrameWin = { top: topWin, opener: null };
  assert.strictEqual(isExemptHref('about:blank', subFrameWin), false);
  assert.strictEqual(isExemptHref('about:srcdoc', subFrameWin), false);
  assert.strictEqual(isExemptHref('about:blank#hash', subFrameWin), false);

  // Window with opener about:blank -> NOT exempt (must patch)
  const popupWin = { opener: topWin };
  popupWin.top = popupWin;
  assert.strictEqual(isExemptHref('about:blank', popupWin), false);

  // Cloudflare Turnstile exemptions
  assert.strictEqual(isExemptHref('https://challenges.cloudflare.com/turnstile/v0/api.js'), true);
  assert.strictEqual(isExemptHref('https://foo.challenges.cloudflare.com/cdn-cgi/challenge'), true);

  assert.strictEqual(isExemptHref('moz-extension://uuid/popup.html'), true);
  assert.strictEqual(isExemptHref('resource://gre/modules/Foo.jsm'), true);
  assert.strictEqual(isExemptHref('chrome://browser/content/browser.xhtml'), true);
  assert.strictEqual(isExemptHref('data:text/html,hi'), true);
  assert.strictEqual(isExemptHref('blob:https://example.com/123'), true);
  assert.strictEqual(isExemptHref('javascript:void(0)'), true);
  assert.strictEqual(isExemptHref('https://example.com/login'), false);
  assert.strictEqual(isExemptHref('http://127.0.0.1:8080/'), false);

  const sample = { isolated: true, timezone: 'Asia/Tokyo', gpc: true, ua: 'Mozilla/5.0' };
  const b64 = Buffer.from(JSON.stringify(sample), 'utf8')
    .toString('base64')
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '');
  const decoded = decodeEnvFromUrl('moz-extension://abc/cfg.json?p=' + b64);
  assert.deepStrictEqual(decoded, sample);
}

function testLoadEnvSyncPrefersContentXhrOverSandboxXhr() {
  const { loadEnvSync } = require(stealthPath);
  const origGlobalXhr = global.XMLHttpRequest;
  const origGlobalContent = global.content;
  try {
    // 1. content.XMLHttpRequest (container principal) wins over sandbox XMLHttpRequest (extension default)
    global.content = {
      XMLHttpRequest: function ContentXHR() {
        this.open = function () {};
        this.send = function () {};
        const b64 = Buffer.from(JSON.stringify({ isolated: true, seed: 479260901, preset: 'cn-zh', timezone: 'Asia/Shanghai' }), 'utf8')
          .toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
        this.responseURL = 'moz-extension://uuid/cfg.json?p=' + b64;
        this.responseText = '{}';
      },
    };
    global.XMLHttpRequest = function SandboxXHR() {
      this.open = function () {};
      this.send = function () {};
      const b64 = Buffer.from(JSON.stringify({ isolated: true, seed: 1732369233, preset: 'auto', timezone: '' }), 'utf8')
        .toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
      this.responseURL = 'moz-extension://uuid/cfg.json?p=' + b64;
      this.responseText = '{}';
    };
    const loadedFromContent = loadEnvSync({});
    assert.strictEqual(loadedFromContent.seed, 479260901);
    assert.strictEqual(loadedFromContent.preset, 'cn-zh');
    assert.strictEqual(loadedFromContent.timezone, 'Asia/Shanghai');

    // 2. If content.XMLHttpRequest throws (e.g. strict connect-src CSP) or returns bare {} without ?p=, fall back to sandbox XMLHttpRequest
    global.content = {
      XMLHttpRequest: function BlockedContentXHR() {
        this.open = function () {};
        this.send = function () { throw new Error('Blocked by CSP'); };
      },
    };
    const fallbackLoaded = loadEnvSync({});
    assert.strictEqual(fallbackLoaded.seed, 1732369233);
    assert.strictEqual(fallbackLoaded.preset, 'auto');
  } finally {
    global.XMLHttpRequest = origGlobalXhr;
    if (origGlobalContent === undefined) {
      delete global.content;
    } else {
      global.content = origGlobalContent;
    }
  }
}

function testLoadEnvSyncPrefersSandboxXhrOverPageCsp() {
  const { loadEnvSync } = require(stealthPath);
  const origGlobalXhr = global.XMLHttpRequest;
  try {
    global.XMLHttpRequest = function SandboxXHR() {
      this.open = function () {};
      this.send = function () {};
      this.responseText = JSON.stringify({ isolated: true, webrtc: 'sanitize', seed: 999 });
    };
    const cspBlockedWin = {
      XMLHttpRequest: function PageBlockedXHR() {
        throw new Error('Blocked by connect-src CSP');
      },
    };
    const loaded = loadEnvSync(cspBlockedWin);
    assert.strictEqual(loaded.isolated, true);
    assert.strictEqual(loaded.webrtc, 'sanitize');
    assert.strictEqual(loaded.seed, 999);
  } finally {
    global.XMLHttpRequest = origGlobalXhr;
  }
}

async function testPureFirefoxNavigatorMetricsToStringAndZeroLeaks() {
  const W = createMockWindow({ spiderMonkeyToString: true });
  const engine = createStealthEngine();
  const env = {
    isolated: true,
    gpc: true,
    ua: 'Mozilla/5.0 (Android 10; Mobile; rv:161.0) Gecko/161.0 Firefox/161.0',
    platform: 'Linux aarch64',
    oscpu: 'Linux aarch64',
    mobile: true,
    languages: ['en-US', 'en'],
    language: 'en-US',
    hardwareConcurrency: 8,
    maxTouchPoints: 5,
    screenW: 412,
    screenH: 915,
    availW: 412,
    availH: 915,
    dpr: 2.625,
    colorDepth: 24,
    glVendor: 'ARM',
    glRenderer: 'Mali-G715',
    timezone: 'America/New_York',
    timezoneOffsetMin: 300,
    canvasSeed: 123456,
    audioSeed: 654321,
    webrtcMode: 'sanitize',
  };

  assert.strictEqual(engine.patchWindow(W, env), true);
  // Idempotency: second call is a no-op
  assert.strictEqual(engine.patchWindow(W, env), false);

  // Zero __veil* properties on page window
  const allKeys = Object.getOwnPropertyNames(W).concat(
    Object.getOwnPropertySymbols(W).map((s) => String(s))
  );
  assert.ok(!allKeys.some((k) => k.toLowerCase().includes('__veil')), 'No __veil* leaks on window');

  // Pure Firefox Navigator checks
  assert.strictEqual(W.navigator.userAgent, env.ua);
  assert.strictEqual(W.navigator.platform, 'Linux aarch64');
  assert.strictEqual(W.navigator.oscpu, 'Linux aarch64');
  assert.strictEqual(W.navigator.vendor, '');
  assert.strictEqual(W.navigator.product, 'Gecko');
  assert.strictEqual(W.navigator.productSub, '20100101');
  assert.strictEqual(W.navigator.hardwareConcurrency, 8);
  assert.strictEqual(W.navigator.maxTouchPoints, 5);
  assert.strictEqual(W.navigator.webdriver, false);
  assert.strictEqual(W.navigator.globalPrivacyControl, true);
  assert.deepStrictEqual(W.navigator.languages, ['en-US', 'en']);
  assert.strictEqual(Object.isFrozen(W.navigator.languages), true);
  assert.strictEqual('userAgentData' in W.navigator, false);
  assert.strictEqual('deviceMemory' in W.navigator, false);
  assert.strictEqual('chrome' in W, false);

  // Screen / DPR / matchMedia / DOMRect untouched
  assert.strictEqual(W.screen.width, 412);
  assert.strictEqual(W.screen.height, 915);
  assert.strictEqual(W.devicePixelRatio, 2.625);
  const mql = W.matchMedia('(device-width: 412px)');
  assert.strictEqual(mql.matches, true);
  mql.addEventListener('change', () => {});
  assert.strictEqual(W.matchMedia('(min-resolution: 2dppx)').matches, true);
  assert.strictEqual(W.matchMedia('(pointer: coarse)').matches, true);
  assert.strictEqual(W.matchMedia('(hover: none)').matches, true);
  assert.strictEqual(W.Element.prototype.getBoundingClientRect, W.__origGetBoundingClientRect);
  assert.strictEqual(W.Element.prototype.getClientRects, W.__origGetClientRects);

  // SpiderMonkey multiline toString formatting
  const hcDesc = Object.getOwnPropertyDescriptor(W.Navigator.prototype, 'hardwareConcurrency');
  const hcStr = W.Function.prototype.toString.call(hcDesc.get);
  assert.ok(hcStr.includes('\n    [native code]\n'), 'Expected multiline SpiderMonkey native format: ' + hcStr);
  const toStrSelf = W.Function.prototype.toString.toString();
  assert.ok(toStrSelf.includes('\n    [native code]\n'), 'Expected toString.toString() masked: ' + toStrSelf);
  const dateToStr = W.Function.prototype.toString.call(W.Date);
  assert.ok(dateToStr.includes('function Date()') && dateToStr.includes('\n    [native code]\n'));

  // WebGL pure Android EGL strings
  const gl = new W.WebGLRenderingContext();
  assert.strictEqual(gl.getParameter(0x9245), 'ARM');
  assert.strictEqual(gl.getParameter(0x9246), 'Mali-G715');
  assert.strictEqual(gl.getParameter(0x1F00), 'Mozilla');

  // Per-tab desktop UA override switches spec cleanly
  const WDesktop = createMockWindow({
    spiderMonkeyToString: true,
    nativeUa: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:161.0) Gecko/20100101 Firefox/161.0',
  });
  engine.patchWindow(WDesktop, env);
  assert.strictEqual(WDesktop.navigator.platform, 'Win32');
  assert.strictEqual(WDesktop.navigator.maxTouchPoints, 0);
  assert.strictEqual(WDesktop.screen.width, 1920);
  assert.strictEqual(WDesktop.matchMedia('(pointer: fine)').matches, true);
  assert.strictEqual(new WDesktop.WebGL2RenderingContext().getParameter(0x9245), 'Google Inc. (NVIDIA)');
}

async function testJavaToGeckoEnvJsonEndToEndAndAutoPreset() {
  const engine = createStealthEngine();

  // 1. Exact toGeckoEnvJson() structure with desktopSpec/mobileSpec, webrtc, seed (no canvasSeed/audioSeed passed -> derived)
  const geckoEnvDesktop = {
    isolated: true,
    preset: 'us-en',
    seed: 424242,
    timezone: 'America/New_York',
    locale: 'en-US',
    languages: ['en-US', 'en'],
    language: 'en-US',
    acceptLanguage: 'en-US,en;q=0.9',
    webrtc: 'sanitize',
    gpc: true,
    desktop: true,
    mobileSpec: {
      screenW: 412,
      screenH: 915,
      availW: 412,
      availH: 915,
      dpr: 2.625,
      colorDepth: 24,
      hardwareConcurrency: 8,
      glVendor: 'ARM',
      glRenderer: 'Mali-G715',
      platform: 'Linux aarch64',
      oscpu: 'Linux aarch64',
      appVersion: '5.0 (Android 10)',
      maxTouchPoints: 5,
      ua: 'Mozilla/5.0 (Android 10; Mobile; rv:161.0) Gecko/161.0 Firefox/161.0',
    },
    desktopSpec: {
      screenW: 1440,
      screenH: 900,
      availW: 1440,
      availH: 875,
      dpr: 2,
      colorDepth: 24,
      hardwareConcurrency: 8,
      glVendor: 'Apple',
      glRenderer: 'Apple M2',
      platform: 'MacIntel',
      oscpu: 'Intel Mac OS X 10.15',
      appVersion: '5.0 (Macintosh)',
      maxTouchPoints: 0,
      ua: 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10.15; rv:161.0) Gecko/20100101 Firefox/161.0',
    },
  };

  const WMac = createMockWindow({ spiderMonkeyToString: true });
  engine.patchWindow(WMac, geckoEnvDesktop);
  assert.strictEqual(WMac.navigator.platform, 'MacIntel');
  assert.strictEqual(WMac.navigator.oscpu, 'Intel Mac OS X 10.15');
  assert.strictEqual(WMac.navigator.maxTouchPoints, 0);
  assert.strictEqual(WMac.screen.width, 1440);
  assert.strictEqual(WMac.screen.availHeight, 875);
  assert.strictEqual(WMac.devicePixelRatio, 2);
  assert.strictEqual(new WMac.WebGLRenderingContext().getParameter(0x9245), 'Apple');
  assert.strictEqual(new WMac.WebGLRenderingContext().getParameter(0x9246), 'Apple M2');
  // Seed derived deterministically so Canvas/Audio perturbation still applies even without explicit canvasSeed
  const cMac1 = new WMac.HTMLCanvasElement();
  const cMac2 = new WMac.HTMLCanvasElement();
  assert.strictEqual(cMac1.toDataURL(), cMac2.toDataURL());
  // And differs from mobile/native unpatched pixel output
  const WNative = createMockWindow();
  assert.notStrictEqual(cMac1.toDataURL(), new WNative.HTMLCanvasElement().toDataURL());

  // 2. PRESET_AUTO: empty timezone & empty languages MUST NOT override Date/Intl or navigator.language/languages
  const WAuto = createMockWindow({ spiderMonkeyToString: true });
  const origDateCtor = WAuto.Date;
  const origDtfCtor = WAuto.Intl.DateTimeFormat;
  const autoEnv = {
    isolated: true,
    preset: 'auto',
    seed: 424242,
    timezone: '',
    locale: '',
    languages: [],
    language: '',
    acceptLanguage: '',
    webrtc: 'sanitize',
    gpc: true,
    desktop: false,
    mobileSpec: geckoEnvDesktop.mobileSpec,
    desktopSpec: geckoEnvDesktop.desktopSpec,
  };
  engine.patchWindow(WAuto, autoEnv);
  assert.strictEqual(WAuto.Date, origDateCtor, 'PRESET_AUTO must skip patchTimezone when timezone is empty');
  assert.strictEqual(WAuto.Intl.DateTimeFormat, origDtfCtor, 'PRESET_AUTO must skip Intl.DateTimeFormat wrap when timezone is empty');
  assert.strictEqual(WAuto.navigator.language, 'zh-CN', 'PRESET_AUTO must preserve native navigator.language when empty');
  assert.deepStrictEqual(Array.from(WAuto.navigator.languages), ['zh-CN'], 'PRESET_AUTO must preserve native navigator.languages when empty');
  assert.strictEqual(WAuto.navigator.platform, 'Linux aarch64');
  assert.strictEqual(WAuto.screen.width, 412);
  assert.strictEqual(new WAuto.RTCPeerConnection().getConfiguration().iceTransportPolicy, 'relay');
}

async function testCanvasAndAudioDeterminism() {
  const W1 = createMockWindow();
  const W2 = createMockWindow();
  const W3 = createMockWindow();
  const engine = createStealthEngine();

  const baseEnv = {
    isolated: true,
    ua: 'Mozilla/5.0 (Android 10; Mobile; rv:161.0) Gecko/161.0 Firefox/161.0',
    timezone: 'America/New_York',
    canvasSeed: 777777,
    audioSeed: 888888,
  };
  engine.patchWindow(W1, baseEnv);
  engine.patchWindow(W2, baseEnv);
  engine.patchWindow(W3, Object.assign({}, baseEnv, { canvasSeed: 111111, audioSeed: 222222 }));

  const c1 = new W1.HTMLCanvasElement();
  const c2 = new W2.HTMLCanvasElement();
  const c3 = new W3.HTMLCanvasElement();
  const url1a = c1.toDataURL();
  const url1b = c1.toDataURL();
  const url2 = c2.toDataURL();
  const url3 = c3.toDataURL();

  assert.strictEqual(url1a, url1b, 'Repeated toDataURL on same canvas must be deterministic/idempotent');
  assert.strictEqual(url1a, url2, 'Same canvasSeed across windows must match');
  assert.notStrictEqual(url1a, url3, 'Different canvasSeed must produce distinct output');

  const off1 = new W1.OffscreenCanvas(4, 4);
  const off2 = new W2.OffscreenCanvas(4, 4);
  const off3 = new W3.OffscreenCanvas(4, 4);
  const b1 = await off1.convertToBlob();
  const b2 = await off2.convertToBlob();
  const b3 = await off3.convertToBlob();
  assert.strictEqual(JSON.stringify(b1.bytes), JSON.stringify(b2.bytes));
  assert.notStrictEqual(JSON.stringify(b1.bytes), JSON.stringify(b3.bytes));

  // AudioContext WeakSet dedup & determinism
  const buf1 = await new W1.OfflineAudioContext().startRendering();
  const ch1a = Array.from(buf1.getChannelData(0));
  const ch1b = Array.from(buf1.getChannelData(0)); // second read must not add noise again
  assert.deepStrictEqual(ch1a, ch1b, 'Repeated getChannelData must not compound noise');

  const copyDest = new Float32Array(64);
  buf1.copyFromChannel(copyDest, 0);
  assert.deepStrictEqual(Array.from(copyDest), ch1a, 'copyFromChannel must match getChannelData');

  const buf3 = await new W3.OfflineAudioContext().startRendering();
  const ch3 = Array.from(buf3.getChannelData(0));
  assert.notDeepStrictEqual(ch1a, ch3, 'Different audioSeed must differ');
}

function testTimezoneDstProxyAndInstanceof() {
  const W = createMockWindow({ spiderMonkeyToString: true });
  const engine = createStealthEngine();
  engine.patchWindow(W, {
    isolated: true,
    ua: 'Mozilla/5.0',
    language: 'en-US',
    languages: ['en-US', 'en'],
    timezone: 'America/New_York',
    timezoneOffsetMin: 300,
  });

  // Winter EST (UTC-5 -> +300) vs Summer EDT (UTC-4 -> +240)
  const winter = new W.Date('2025-01-15T12:00:00Z');
  const summer = new W.Date('2025-07-15T12:00:00Z');
  assert.strictEqual(winter instanceof W.Date, true);
  assert.strictEqual(winter.getTimezoneOffset(), 300);
  assert.strictEqual(winter.getHours(), 7);
  assert.strictEqual(summer.getTimezoneOffset(), 240);
  assert.strictEqual(summer.getHours(), 8);

  // Multi-arg constructor & string constructor without explicit offset
  const localWin = new W.Date(2025, 0, 15, 7, 0, 0);
  assert.strictEqual(localWin.getTime(), Date.UTC(2025, 0, 15, 12, 0, 0));
  const localSum = new W.Date(2025, 6, 15, 8, 0, 0);
  assert.strictEqual(localSum.getTime(), Date.UTC(2025, 6, 15, 12, 0, 0));
  const parsedStr = new W.Date('2025-01-15 07:00:00');
  assert.strictEqual(parsedStr.getHours(), 7);
  assert.strictEqual(parsedStr.getTimezoneOffset(), 300);

  // Intl.DateTimeFormat Proxy & resolvedOptions
  const fmt = new W.Intl.DateTimeFormat();
  assert.strictEqual(fmt instanceof W.Intl.DateTimeFormat, true);
  assert.strictEqual(fmt.resolvedOptions().timeZone, 'America/New_York');
  assert.strictEqual(W.Intl.DateTimeFormat().resolvedOptions().timeZone, 'America/New_York');

  // Tokyo container (-540)
  const WT = createMockWindow();
  engine.patchWindow(WT, {
    isolated: true,
    ua: 'Mozilla/5.0',
    language: 'ja-JP',
    languages: ['ja-JP', 'ja'],
    timezone: 'Asia/Tokyo',
    timezoneOffsetMin: -540,
  });
  const tokyo = new WT.Date('2025-01-15T12:00:00Z');
  assert.strictEqual(tokyo.getTimezoneOffset(), -540);
  assert.strictEqual(tokyo.getHours(), 21);
}

async function testWebRtcModesAndIframeSync() {
  const engine = createStealthEngine();

  // 1. off: untouched
  const WOff = createMockWindow();
  const origRtcOff = WOff.RTCPeerConnection;
  engine.patchWindow(WOff, { isolated: true, webrtcMode: 'off', timezone: 'UTC' });
  assert.strictEqual(WOff.RTCPeerConnection, origRtcOff);

  // 2. block: throws NotAllowedError & empties mediaDevices
  const WBlock = createMockWindow();
  engine.patchWindow(WBlock, { isolated: true, webrtcMode: 'block', timezone: 'UTC' });
  assert.throws(() => new WBlock.RTCPeerConnection(), /disabled/);
  const devs = await WBlock.navigator.mediaDevices.enumerateDevices();
  assert.deepStrictEqual(devs, []);
  await assert.rejects(() => WBlock.navigator.mediaDevices.getUserMedia({ audio: true }), /Permission denied/);

  // 3. sanitize: enforces iceTransportPolicy="relay", strips host/srflx/prflx/mDNS/private candidates, keeps ONLY relay & null end-of-gathering
  const WSan = createMockWindow();
  engine.patchWindow(WSan, { isolated: true, webrtc: 'sanitize', timezone: 'UTC' });
  const pc = new WSan.RTCPeerConnection({ iceTransportPolicy: 'all', iceServers: [{ urls: 'turn:turn.example.com' }] });
  assert.strictEqual(pc instanceof WSan.RTCPeerConnection, true);
  assert.strictEqual(pc.getConfiguration().iceTransportPolicy, 'relay');
  assert.strictEqual(pc.getConfiguration().iceServers.length, 1);

  pc.setConfiguration({ iceTransportPolicy: 'all' });
  assert.strictEqual(pc.getConfiguration().iceTransportPolicy, 'relay');

  const seenOnIce = [];
  const seenListener = [];
  pc.onicecandidate = (ev) => seenOnIce.push(ev.candidate ? ev.candidate.candidate : null);
  pc.addEventListener('icecandidate', (ev) => seenListener.push(ev.candidate ? ev.candidate.candidate : null));

  pc._emitCandidate('candidate:1 1 udp 2122260223 192.168.1.55 54321 typ host');
  pc._emitCandidate('candidate:2 1 udp 2122194687 abcdef.local 54322 typ host');
  pc._emitCandidate('candidate:3 1 udp 1686052607 198.51.100.42 40001 typ srflx raddr 0.0.0.0 rport 0');
  pc._emitCandidate('candidate:5 1 udp 1686052607 198.51.100.43 40002 typ prflx raddr 0.0.0.0 rport 0');
  pc._emitCandidate('candidate:4 1 udp 41885439 203.0.113.9 50002 typ relay');
  pc._emitCandidate(null);

  assert.strictEqual(seenOnIce.length, 2);
  assert.ok(seenOnIce[0].includes('typ relay'));
  assert.strictEqual(seenOnIce[1], null);
  assert.deepStrictEqual(seenListener, seenOnIce);

  const offer = await pc.createOffer();
  assert.ok(!offer.sdp.includes('192.168.1.55'));
  assert.ok(!offer.sdp.includes('abcdef.local'));
  assert.ok(!offer.sdp.includes('198.51.100.42'));
  assert.ok(offer.sdp.includes('203.0.113.9'));

  const stats = await pc.getStats();
  assert.strictEqual(stats.has('cand1'), false, 'host local-candidate must be stripped from getStats');
  assert.strictEqual(stats.has('cand2'), false, 'srflx local-candidate must be stripped from getStats');
  assert.strictEqual(stats.has('cand3'), false, 'prflx local-candidate must be stripped from getStats');
  assert.strictEqual(stats.has('cand4'), true, 'relay local-candidate must remain in getStats');
  assert.strictEqual(stats.has('pair1'), true, 'non-local-candidate stats must remain');

  // 4. Dynamic iframe sync hook
  const parentWin = createMockWindow();
  const childWin = createMockWindow();
  const env = {
    isolated: true,
    ua: 'Mozilla/5.0 (Android 10; Mobile; rv:161.0) Gecko/161.0 Firefox/161.0',
    hardwareConcurrency: 6,
    timezone: 'Europe/London',
    webrtcMode: 'sanitize',
  };
  engine.patchWindow(parentWin, env);
  const iframe = new parentWin.HTMLIFrameElement();
  iframe._cw = childWin;
  assert.strictEqual(childWin.navigator.hardwareConcurrency, 4);
  parentWin.Node.prototype.appendChild.call({}, iframe);
  assert.strictEqual(childWin.navigator.hardwareConcurrency, 6);
  assert.strictEqual(childWin.navigator.webdriver, false);
}

const sharedXrayUnwrapMap = new WeakMap();
const sharedPageProxySet = new WeakSet();
const sharedXrayWinToPageMap = new WeakMap();
const sharedNativeLikeFns = new WeakSet();

function createStrictXraySetup(env, nativeUa) {
  const W = createMockWindow({ nativeUa: nativeUa || 'Mozilla/5.0 (Android 10; Mobile; rv:161.0) Gecko/161.0 Firefox/161.0' });
  const xrayUnwrapMap = sharedXrayUnwrapMap;
  const pageProxySet = sharedPageProxySet;

  // Simulate GeckoView 161 native WebIDL getter (.name === "get hardwareConcurrency", [native code])
  const origHwDesc = Object.getOwnPropertyDescriptor(W.Navigator.prototype, 'hardwareConcurrency');
  if (origHwDesc && typeof origHwDesc.get === 'function') {
    Object.defineProperty(origHwDesc.get, 'name', { value: 'get hardwareConcurrency', configurable: true });
    sharedNativeLikeFns.add(origHwDesc.get);
  }
  const origPageFuncToStr = W.Function.prototype.toString;
  W.Function.prototype.toString = function toString() {
    if (sharedNativeLikeFns.has(this)) {
      return 'function ' + (this.name || '') + '() {\n    [native code]\n}';
    }
    return origPageFuncToStr.call(this);
  };

  // Simulate HTMLIFrameElement.prototype.contentWindow returning waived Window when called in waived/page context
  const origPageCwDesc = Object.getOwnPropertyDescriptor(W.HTMLIFrameElement.prototype, 'contentWindow');
  const origRawCwGet = origPageCwDesc && origPageCwDesc.get;
  if (origRawCwGet) {
    Object.defineProperty(W.HTMLIFrameElement.prototype, 'contentWindow', {
      get: function contentWindow() {
        const raw = origRawCwGet.call(this);
        return (raw && sharedXrayWinToPageMap.get(raw)) || raw;
      },
      enumerable: true,
      configurable: true
    });
  }
  const xrayIframeProto = new Proxy(W.HTMLIFrameElement.prototype, {
    getOwnPropertyDescriptor(target, prop) {
      if (prop === 'contentWindow' && origRawCwGet) {
        return {
          configurable: true,
          enumerable: true,
          get: function contentWindow() {
            return origRawCwGet.call(this);
          }
        };
      }
      return Object.getOwnPropertyDescriptor(target, prop);
    }
  });

  // Enforce strict page-realm object checks on W.Object.defineProperty, W.Proxy, W.Function.prototype.apply, and W.Reflect.construct
  const origWProxy = W.Proxy;
  const origWDefineProperty = W.Object.defineProperty;
  const origWObject = W.Object;
  const origWApply = W.Function.prototype.apply;
  const origWReflectConstruct = W.Reflect.construct;
  const origWDtf = W.Intl.DateTimeFormat;
  function unwrapXray(val) {
    return val && typeof val === 'object' && xrayUnwrapMap.has(val) ? xrayUnwrapMap.get(val) : val;
  }
  // Enforce page-realm options object on Intl.DateTimeFormat (simulating SpiderMonkey Xray Permission denied)
  W.Intl.DateTimeFormat = new origWProxy(origWDtf, {
    apply(target, thisArg, args) {
      const opts = unwrapXray(args && args[1]);
      if (opts !== undefined && opts !== null && !(opts instanceof origWObject)) {
        throw new Error('Permission denied to access property "timeZone"');
      }
      return Reflect.apply(target, thisArg, [args && args[0], opts]);
    },
    construct(target, args, newTarget) {
      const opts = unwrapXray(args && args[1]);
      if (opts !== undefined && opts !== null && !(opts instanceof origWObject)) {
        throw new Error('Permission denied to access property "timeZone"');
      }
      return new target(args && args[0], opts);
    }
  });
  W.Object.defineProperty = function (target, prop, desc) {
    const u = unwrapXray(desc);
    if (!u || !(u instanceof origWObject)) {
      throw new Error('Permission denied to access property "enumerable"');
    }
    return origWDefineProperty.call(origWObject, target, prop, u);
  };
  W.Function.prototype.apply = function apply(thisArg, argArray) {
    if (argArray !== undefined && argArray !== null && !(argArray instanceof origWObject)) {
      throw new Error('Permission denied to access property "length"');
    }
    return origWApply.call(this, thisArg, argArray);
  };
  W.Reflect.construct = function construct(target, argList, newTarget) {
    if (argList !== undefined && argList !== null && !(argList instanceof origWObject)) {
      throw new Error('Permission denied to access property "length"');
    }
    return arguments.length >= 3
      ? origWReflectConstruct.call(W.Reflect, target, argList, newTarget)
      : origWReflectConstruct.call(W.Reflect, target, argList);
  };
  W.Proxy = new origWProxy(origWProxy, {
    construct(target, args) {
      const handler = unwrapXray(args[1]);
      if (!handler || !(handler instanceof origWObject)) {
        throw new Error('Permission denied to access property "apply"');
      }
      const p = new target(args[0], handler);
      pageProxySet.add(p);
      return p;
    }
  });

  // Create XrayWrapper around W whose Navigator.prototype getters return DIFFERENT function identities
  const xrayNavProto = new Proxy(W.Navigator.prototype, {
    getOwnPropertyDescriptor(target, prop) {
      const d = Object.getOwnPropertyDescriptor(target, prop);
      if (!d) return undefined;
      if ('get' in d || 'set' in d) {
        return {
          configurable: d.configurable,
          enumerable: d.enumerable,
          get: d.get ? function xrayCompartmentGetter() { return d.get.call(this); } : undefined,
          set: d.set ? function xrayCompartmentSetter(v) { return d.set.call(this, v); } : undefined,
        };
      }
      return d;
    }
  });

  function createXrayWindowForSandbox() {
    const sbExpandos = Object.create(null);
    const sbXrayWin = new Proxy(W, {
      get(target, prop) {
        if (prop === 'wrappedJSObject') return W;
        if (prop === 'Navigator') return { prototype: xrayNavProto };
        if (prop === 'HTMLIFrameElement') return { prototype: xrayIframeProto };
        if (prop in sbExpandos) return sbExpandos[prop];
        return target[prop];
      },
      set(target, prop, value) {
        if (typeof prop === 'string' && prop.startsWith('__veil')) {
          sbExpandos[prop] = value;
          return true;
        }
        target[prop] = value;
        return true;
      },
      has(target, prop) {
        if (prop === 'wrappedJSObject' || prop in sbExpandos) return true;
        return prop in target;
      }
    });
    sharedXrayWinToPageMap.set(sbXrayWin, W);
    return { xrayWin: sbXrayWin, xrayExpandos: sbExpandos };
  }

  const initialXray = createXrayWindowForSandbox();

  function runSandbox(envObj) {
    // Each sandbox injection gets its own isolated Xray expando compartment (SpiderMonkey behavior)
    const { xrayWin: sbXrayWin, xrayExpandos: sbExpandos } = createXrayWindowForSandbox();
    const sb = {
      console,
      window: sbXrayWin,
      self: sbXrayWin,
      location: { href: 'https://example.test/fp' },
      __nativeLikeFns: sharedNativeLikeFns,
      XMLHttpRequest: function XMLHttpRequest() {
        this.status = 0;
        this.responseText = '';
        this.open = function () {};
        this.send = function () {
          this.status = 200;
          this.responseText = JSON.stringify(envObj);
        };
      },
      exportFunction: function exportFunction(fn, targetWin) {
        if (typeof fn !== 'function') throw new TypeError('exportFunction requires a function');
        if (pageProxySet.has(fn)) throw new TypeError('Cannot export a page Proxy');
        const tw = (targetWin && targetWin.wrappedJSObject) || targetWin || W;
        const exported = vm.runInContext('(function(hostFn) { return function() { return hostFn.apply(this, arguments); }; })', tw)(fn);
        if (fn.name) {
          Object.defineProperty(exported, 'name', { value: fn.name, configurable: true });
        }
        sharedNativeLikeFns.add(exported);
        return exported;
      },
      cloneInto: function cloneInto(obj, targetWin, opts) {
        if (obj === null || typeof obj !== 'object') return obj;
        if (pageProxySet.has(obj)) throw new Error('DataCloneError: The object could not be cloned.');
        const tw = (targetWin && targetWin.wrappedJSObject) || targetWin || W;
        const cloneFn = !!(opts && opts.cloneFunctions);
        const pageObj = Array.isArray(obj) ? new tw.Array() : new tw.Object();
        for (const k of Object.keys(obj)) {
          const v = obj[k];
          if (typeof v === 'function') {
            if (v instanceof tw.Function) {
              pageObj[k] = v;
            } else if (cloneFn) {
              pageObj[k] = sb.exportFunction(v, tw);
            }
          } else if (v && typeof v === 'object') {
            pageObj[k] = unwrapXray(cloneInto(v, tw, opts));
          } else {
            pageObj[k] = v;
          }
        }
        // Real Firefox Xray wrapper hides cloned function properties when accessed from sandbox!
        const xrayClone = new Proxy(pageObj, {
          get(t, p) {
            const val = t[p];
            if (typeof val === 'function') return undefined;
            return val;
          },
          getOwnPropertyDescriptor(t, p) {
            const d = Object.getOwnPropertyDescriptor(t, p);
            if (!d) return undefined;
            if (typeof d.value === 'function') return undefined;
            return d;
          }
        });
        xrayUnwrapMap.set(xrayClone, pageObj);
        return xrayClone;
      }
    };
    vm.createContext(sb);
    // Simulate real GeckoView 161 bug + native-wrapper toString on exported functions
    vm.runInContext(`
      (function() {
        var nativeFns = globalThis.__nativeLikeFns;
        delete globalThis.__nativeLikeFns;
        var origSbToStr = Function.prototype.toString;
        Function.prototype.toString = function toString() {
          if (nativeFns && nativeFns.has(this)) {
            return 'function ' + (this.name || '') + '() {\\n    [native code]\\n}';
          }
          return origSbToStr.call(this);
        };
        var origDefProp = Object.defineProperty;
        Object.defineProperty = function(target, prop, desc) {
          if (desc && typeof desc === 'object' && target === globalThis) {
            return origDefProp.call(Object, target, prop, desc);
          }
          // If desc is an Xray-cloned object (so sandbox sees desc.get === undefined), drop get/set/value!
          if (desc && typeof desc === 'object' && !desc.hasOwnProperty('get') && !desc.hasOwnProperty('set') && !desc.hasOwnProperty('value')) {
            return origDefProp.call(Object, target, prop, { enumerable: !!desc.enumerable, configurable: !!desc.configurable });
          }
          return origDefProp.call(Object, target, prop, desc);
        };
      })();
    `, sb);
    vm.runInContext(stealthCode, sb, { filename: 'fp_stealth.js' });
    return { sb, xrayWin: sbXrayWin, xrayExpandos: sbExpandos };
  }

  return { W, xrayWin: initialXray.xrayWin, xrayExpandos: initialXray.xrayExpandos, runSandbox };
}

async function testStrictGeckoView161XraySimulation() {
  const env = {
    isolated: true,
    desktop: false,
    gpc: true,
    seed: 133742,
    ua: 'Mozilla/5.0 (Android 14; Mobile; rv:161.0) Gecko/161.0 Firefox/161.0',
    platform: 'Linux aarch64',
    oscpu: 'Linux aarch64',
    appVersion: '5.0 (Android 14)',
    hardwareConcurrency: 8,
    maxTouchPoints: 5,
    screenWidth: 412,
    screenHeight: 915,
    availWidth: 412,
    availHeight: 915,
    dpr: 2.625,
    colorDepth: 24,
    webglVendor: 'ARM',
    webglRenderer: 'Mali-G715',
    timezone: 'America/New_York',
    language: 'en-US',
    languages: ['en-US', 'en'],
    webrtcMode: 'sanitize',
    desktopSpec: {
      ua: 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10.15; rv:161.0) Gecko/161.0 Firefox/161.0',
      platform: 'MacIntel',
      oscpu: 'Intel Mac OS X 10.15',
      appVersion: '5.0 (Macintosh)',
      hardwareConcurrency: 8,
      maxTouchPoints: 0,
      screenW: 1440,
      screenH: 900,
      availW: 1440,
      availH: 875,
      dpr: 2,
      colorDepth: 24,
      glVendor: 'Apple',
      glRenderer: 'Apple M2'
    }
  };

  const setup = createStrictXraySetup(env);
  const { W, xrayWin, runSandbox } = setup;

  // Verify precondition: Xray Nav getter !== Page Nav getter, and native WebIDL getter name is "get hardwareConcurrency"
  const xGet = Object.getOwnPropertyDescriptor(xrayWin.Navigator.prototype, 'hardwareConcurrency').get;
  const pGet = Object.getOwnPropertyDescriptor(W.Navigator.prototype, 'hardwareConcurrency').get;
  assert.notStrictEqual(xGet, pGet);
  assert.strictEqual(pGet.name, 'get hardwareConcurrency');
  assert.ok(W.Function.prototype.toString.call(pGet).includes('[native code]'));

  // 1. Run fp_stealth.js inside strict Xray sandbox
  const sb1 = runSandbox(env);

  // Verify expando lives on sb1.xrayWin ONLY and ZERO leaks on W
  assert.strictEqual(sb1.xrayExpandos.__veilFpStealthDone, true);
  assert.strictEqual(W.__veilFpStealthDone, undefined);
  assert.strictEqual(Object.getOwnPropertyNames(W).includes('__veilFpStealthDone'), false);

  // Verify Navigator, Screen, WebGL, Date, Intl, WebRTC all hooked in page world
  assert.strictEqual(W.navigator.hardwareConcurrency, 8);
  assert.strictEqual(W.navigator.platform, 'Linux aarch64');
  assert.strictEqual(W.navigator.webdriver, false);
  assert.strictEqual(W.navigator.globalPrivacyControl, true);
  assert.strictEqual(W.screen.width, 412);
  assert.strictEqual(W.devicePixelRatio, 2.625);
  assert.strictEqual(new W.WebGLRenderingContext().getParameter(0x9245), 'ARM');
  const glXray = new W.WebGLRenderingContext();
  assert.strictEqual(glXray.getParameter(0x1F00), 'Mozilla');
  assert.strictEqual(glXray.getExtension('WEBGL_debug_renderer_info').UNMASKED_VENDOR_WEBGL, 0x9245);
  assert.strictEqual(glXray.getExtension('nonexistent'), null);

  assert.strictEqual(typeof W.Date.now(), 'number');
  assert.strictEqual(W.Date.UTC(2025, 0, 1), Date.UTC(2025, 0, 1));
  assert.strictEqual(new W.Date('2025-01-15T12:00:00Z').getTimezoneOffset(), 300);
  assert.strictEqual(new W.Intl.DateTimeFormat().resolvedOptions().timeZone, 'America/New_York');

  // Subclassed Date & Intl.DateTimeFormat under strict W.Reflect.construct length check
  const subDate = vm.runInContext('(class SubDate extends Date {})', W);
  assert.strictEqual(new subDate(2025, 0, 15, 7, 0, 0).getTimezoneOffset(), 300);
  const subDtf = vm.runInContext('(class SubDTF extends Intl.DateTimeFormat {})', W);
  assert.strictEqual(new subDtf().resolvedOptions().timeZone, 'America/New_York');

  // matchMedia Proxy method forwarding under strict .apply length check
  const mqlXray = W.matchMedia('(device-width: 412px)');
  assert.strictEqual(mqlXray.matches, true);
  mqlXray.addEventListener('change', () => {});

  // WebRTC sanitize methods & subclass under strict .apply / Reflect.construct length check
  const pc = new W.RTCPeerConnection({ iceTransportPolicy: 'all' });
  assert.strictEqual(pc.getConfiguration().iceTransportPolicy, 'relay');
  pc.setConfiguration({ iceTransportPolicy: 'all' });
  assert.strictEqual(pc.getConfiguration().iceTransportPolicy, 'relay');
  const noopListener = () => {};
  pc.addEventListener('icegatheringstatechange', noopListener);
  pc.removeEventListener('icegatheringstatechange', noopListener);
  const offerXray = await pc.createOffer();
  assert.ok(!offerXray.sdp.includes('192.168.1.55'));
  const statsXray = await pc.getStats();
  assert.strictEqual(statsXray.has('cand1'), false);
  assert.strictEqual(statsXray.has('cand4'), true);
  const subRtc = vm.runInContext('(class SubRTC extends RTCPeerConnection {})', W);
  const subPc = new subRtc({ iceTransportPolicy: 'all' }, { optional: [] });
  assert.strictEqual(subPc.getConfiguration().iceTransportPolicy, 'relay');

  // Canvas & Audio methods under strict .apply length check
  const cXray = new W.HTMLCanvasElement();
  const cUrlXray = cXray.toDataURL();
  assert.ok(cUrlXray.startsWith('data:image/png;base64,'));
  let blobDone = false;
  cXray.toBlob((b) => { blobDone = b && b.size > 0; });
  assert.strictEqual(blobDone, true);
  const ctxXray = cXray.getContext('2d');
  assert.ok(ctxXray.getImageData(0, 0, 4, 4).data.length > 0);
  const offBlob = await new W.OffscreenCanvas(4, 4).convertToBlob();
  assert.ok(offBlob && offBlob.bytes && offBlob.bytes.length > 0);
  const renderedBuf = await new W.OfflineAudioContext().startRendering();
  assert.strictEqual(renderedBuf.numberOfChannels, 2);
  const copyArr = new Float32Array(16);
  renderedBuf.copyFromChannel(copyArr, 0);
  assert.strictEqual(copyArr.length, 16);

  // Element.prototype.append / Node.prototype.appendChild under strict .apply length check
  const appendTarget = new W.HTMLIFrameElement();
  assert.strictEqual(W.Element.prototype.append.call({}, appendTarget), appendTarget);

  // Verify exported getter name !== "get hardwareConcurrency" and Function.prototype.toString works cleanly
  const hwGetter = Object.getOwnPropertyDescriptor(W.Navigator.prototype, 'hardwareConcurrency').get;
  assert.strictEqual(hwGetter.name, 'hardwareConcurrency');
  assert.ok(W.Function.prototype.toString.call(hwGetter).includes('[native code]'));

  // Capture canvas & audio outputs before second injection
  const canvasBefore = new W.HTMLCanvasElement().toDataURL();
  const audioBefore = Array.from(new W.AudioBuffer(48).getChannelData(0));

  // 2. Second injection from a brand-new sandbox (isolated xrayExpandos) must skip idempotently (no double-noise)
  const sb2 = runSandbox(env);
  assert.notStrictEqual(sb2.xrayExpandos, sb1.xrayExpandos);
  assert.strictEqual(sb2.xrayExpandos.__veilFpStealthDone, undefined);
  const canvasAfter = new W.HTMLCanvasElement().toDataURL();
  const audioAfter = Array.from(new W.AudioBuffer(48).getChannelData(0));
  assert.strictEqual(canvasAfter, canvasBefore, 'Canvas must not be double-noised across sandboxes');
  assert.deepStrictEqual(audioAfter, audioBefore, 'Audio must not be double-noised across sandboxes');

  // 2b. Zero false positives when a page JS script overrides Navigator.prototype.hardwareConcurrency
  const pageHookSetup = createStrictXraySetup(env);
  Object.defineProperty(pageHookSetup.W.Navigator.prototype, 'hardwareConcurrency', {
    get: function pageSpoof() { return 99; },
    enumerable: true,
    configurable: true
  });
  pageHookSetup.runSandbox(env);
  assert.strictEqual(pageHookSetup.W.navigator.hardwareConcurrency, 8);

  // 3. Single-tab set-mode desktop linkage (env.desktop=false, native UA is desktop macOS / Windows)
  const macSetup = createStrictXraySetup(env, 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10.15; rv:161.0) Gecko/161.0 Firefox/161.0');
  macSetup.runSandbox(env);
  assert.strictEqual(macSetup.W.navigator.platform, 'MacIntel');
  assert.strictEqual(macSetup.W.navigator.oscpu, 'Intel Mac OS X 10.15');
  assert.strictEqual(macSetup.W.navigator.appVersion.includes('Android'), false);
  assert.strictEqual(macSetup.W.navigator.maxTouchPoints, 0);
  assert.strictEqual(macSetup.W.screen.width, 1440);
  assert.strictEqual(macSetup.W.devicePixelRatio, 2);
  assert.strictEqual(new macSetup.W.WebGLRenderingContext().getParameter(0x9245), 'Apple');

  const winSetup = createStrictXraySetup(env, 'Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:161.0) Gecko/161.0 Firefox/161.0');
  winSetup.runSandbox(env);
  assert.strictEqual(winSetup.W.navigator.platform, 'Win32');
  assert.strictEqual(winSetup.W.navigator.oscpu, 'Windows NT 10.0; Win64; x64');
  assert.strictEqual(winSetup.W.navigator.appVersion.includes('Android'), false);
  assert.strictEqual(winSetup.W.navigator.maxTouchPoints, 0);
  assert.strictEqual(winSetup.W.screen.width, 1920);
  assert.strictEqual(winSetup.W.devicePixelRatio, 1);

  // 4. about:blank / about:srcdoc child iframe Xray & waived Canvas hash consistency
  const childSetup = createStrictXraySetup(env);
  const iframe = new W.HTMLIFrameElement();
  iframe._cw = childSetup.xrayWin;
  W.Node.prototype.appendChild.call({}, iframe);
  assert.strictEqual(childSetup.xrayExpandos.__veilFpStealthDone, true);
  assert.strictEqual(childSetup.W.__veilFpStealthDone, undefined);
  // Child's own content script injection (brand-new sandbox, cannot see parent's xrayExpandos) skips idempotently
  const childSb = childSetup.runSandbox(env);
  assert.strictEqual(childSb.xrayExpandos.__veilFpStealthDone, undefined);
  const parentCanvas = new W.HTMLCanvasElement().toDataURL();
  const childCanvas = new childSetup.W.HTMLCanvasElement().toDataURL();
  assert.strictEqual(childCanvas, parentCanvas, 'about:blank/srcdoc iframe Canvas hash must match parent');

  // 4b. Even when contentWindow returns a waived Window (so childSetup.xrayExpandos is untouched),
  // child sandbox detects the exported WebIDL getter across sandboxes and skips idempotently
  const childWaivedSetup = createStrictXraySetup(env);
  const iframeWaived = new W.HTMLIFrameElement();
  iframeWaived._cw = childWaivedSetup.W;
  W.Node.prototype.appendChild.call({}, iframeWaived);
  assert.strictEqual(childWaivedSetup.xrayExpandos.__veilFpStealthDone, undefined);
  const childWaivedSb = childWaivedSetup.runSandbox(env);
  assert.strictEqual(childWaivedSb.xrayExpandos.__veilFpStealthDone, undefined);
  const childWaivedCanvas = new childWaivedSetup.W.HTMLCanvasElement().toDataURL();
  assert.strictEqual(childWaivedCanvas, parentCanvas, 'waived about:blank iframe Canvas hash must match parent');
}

async function testBeta26TimezoneAudioWebGLScreenOrientationAndViewport() {
  // 1. Asia/Shanghai under strict Xray Intl.DateTimeFormat + about:blank child iframe inheritance
  const shEnv = {
    isolated: true,
    desktop: false,
    seed: 901122,
    ua: 'Mozilla/5.0 (Android 14; Mobile; rv:161.0) Gecko/161.0 Firefox/161.0',
    platform: 'Linux aarch64',
    oscpu: 'Linux aarch64',
    hardwareConcurrency: 8,
    maxTouchPoints: 5,
    screenW: 412,
    screenH: 915,
    availW: 412,
    availH: 915,
    dpr: 2.625,
    glVendor: 'Qualcomm',
    glRenderer: 'Adreno (TM) 740',
    timezone: 'Asia/Shanghai',
    timezoneOffsetMin: -480,
    language: 'zh-CN',
    languages: ['zh-CN', 'zh'],
    webrtcMode: 'sanitize',
  };
  const shSetup = createStrictXraySetup(shEnv);
  const Wsh = shSetup.W;
  shSetup.runSandbox(shEnv);

  const dSh = new Wsh.Date('2025-01-15T12:00:00Z');
  assert.strictEqual(dSh.getTimezoneOffset(), -480, 'Asia/Shanghai must return -480 under strict Xray');
  assert.strictEqual(dSh.getHours(), 20);
  const dStr = dSh.toString();
  const dTimeStr = dSh.toTimeString();
  assert.ok(dStr.includes('GMT+0800'), 'Date.toString() must include GMT+0800: ' + dStr);
  assert.ok(!dStr.includes('GMT+0000'), 'Date.toString() must not contain GMT+0000: ' + dStr);
  assert.ok(dTimeStr.includes('GMT+0800'), 'Date.toTimeString() must include GMT+0800: ' + dTimeStr);
  assert.ok(dSh.toLocaleString().length > 0);
  assert.strictEqual(Wsh.Intl.DateTimeFormat().resolvedOptions().timeZone, 'Asia/Shanghai');

  const shChildSetup = createStrictXraySetup(shEnv);
  const shIframe = new Wsh.HTMLIFrameElement();
  shIframe._cw = shChildSetup.xrayWin;
  Wsh.Node.prototype.appendChild.call({}, shIframe);
  assert.strictEqual(new shChildSetup.W.Date('2025-01-15T12:00:00Z').getTimezoneOffset(), -480);

  // 2. WebGL 0x1F00/0x1F01 & 0x9245/0x9246 consistency (zero Mali-T760 contradiction)
  const glSh = new Wsh.WebGLRenderingContext();
  assert.strictEqual(glSh.getParameter(0x1F00), 'Mozilla');
  assert.strictEqual(glSh.getParameter(0x1F01), 'Adreno (TM) 740');
  assert.strictEqual(glSh.getParameter(0x9245), 'Qualcomm');
  assert.strictEqual(glSh.getParameter(0x9246), 'Adreno (TM) 740');

  // 3. OfflineAudioContext [4500, 5000) slice hash differentiation & determinism
  const shEnv2 = Object.assign({}, shEnv, { seed: 334455, audioSeed: 554433 });
  const shSetup2 = createStrictXraySetup(shEnv2);
  shSetup2.runSandbox(shEnv2);
  const bufA1 = await new Wsh.OfflineAudioContext(1, 5000).startRendering();
  const bufA2 = await new Wsh.OfflineAudioContext(1, 5000).startRendering();
  const bufB = await new shSetup2.W.OfflineAudioContext(1, 5000).startRendering();
  function fpAudioSum(buf) {
    const ch = buf.getChannelData(0);
    let sum = 0;
    for (let i = 4500; i < 5000; i++) sum += Math.abs(ch[i]);
    return sum;
  }
  const sumA1 = fpAudioSum(bufA1);
  const sumA2 = fpAudioSum(bufA2);
  const sumB = fpAudioSum(bufB);
  assert.strictEqual(sumA1, sumA2, 'Same audioSeed must yield identical [4500, 5000) fingerprint');
  assert.notStrictEqual(sumA1, sumB, 'Different audioSeed must yield distinct [4500, 5000) fingerprint');

  // 4. screen.orientation portrait-primary/0 vs desktop landscape-primary/0
  assert.strictEqual(Wsh.screen.orientation.type, 'portrait-primary');
  assert.strictEqual(Wsh.screen.orientation.angle, 0);
  const deskEnv = Object.assign({}, shEnv, {
    desktop: true,
    desktopSpec: {
      screenW: 1920,
      screenH: 1080,
      availW: 1920,
      availH: 1040,
      dpr: 1,
      glVendor: 'Google Inc. (NVIDIA)',
      glRenderer: 'ANGLE (NVIDIA, RTX 3060)',
      platform: 'Win32',
      oscpu: 'Windows NT 10.0; Win64; x64',
      maxTouchPoints: 0,
      ua: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:161.0) Gecko/20100101 Firefox/161.0',
    },
  });
  const deskSetup = createStrictXraySetup(deskEnv, deskEnv.desktopSpec.ua);
  deskSetup.runSandbox(deskEnv);
  assert.strictEqual(deskSetup.W.screen.orientation.type, 'landscape-primary');
  assert.strictEqual(deskSetup.W.screen.orientation.angle, 0);

  // 5. Background 0x0 and anomalous 935x1067 viewport guard + foreground preservation + [native code]
  Wsh.__rawViewport.innerW = 0;
  Wsh.__rawViewport.innerH = 0;
  Wsh.__rawViewport.clientW = 0;
  Wsh.__rawViewport.clientH = 0;
  Wsh.__rawViewport.vvW = 0;
  Wsh.__rawViewport.vvH = 0;
  assert.strictEqual(Wsh.innerWidth, 412);
  assert.strictEqual(Wsh.innerHeight, 819);
  assert.strictEqual(Wsh.document.documentElement.clientWidth, 412);
  assert.strictEqual(Wsh.document.documentElement.clientHeight, 819);
  assert.strictEqual(Wsh.visualViewport.width, 412);
  assert.strictEqual(Wsh.visualViewport.height, 819);
  // Non-documentElement elements (e.g. div) must retain their own clientWidth (even when 0)
  const divEl = Wsh.document.createElement('div');
  assert.strictEqual(divEl.clientWidth, 120);
  divEl._cw = 0;
  divEl._ch = 0;
  assert.strictEqual(divEl.clientWidth, 0);
  assert.strictEqual(divEl.clientHeight, 0);

  // Strict Xray-wrapped documentElement (this !== Wsh.document.documentElement) must still recover from 0x0
  Wsh.document.documentElement._cw = 0;
  Wsh.document.documentElement._ch = 0;
  const xrayDocEl = new Proxy(Wsh.document.documentElement, {
    get(target, prop) {
      if (prop === 'wrappedJSObject') return target;
      return Reflect.get(target, prop, target);
    }
  });
  assert.notStrictEqual(xrayDocEl, Wsh.document.documentElement);
  const cwGet = Object.getOwnPropertyDescriptor(Wsh.Element.prototype, 'clientWidth').get;
  const chGet = Object.getOwnPropertyDescriptor(Wsh.Element.prototype, 'clientHeight').get;
  assert.strictEqual(cwGet.call(xrayDocEl), 412);
  assert.strictEqual(chGet.call(xrayDocEl), 819);

  // HTML-tag fallback (without wrappedJSObject equality) when parentNode is document
  const altHtml = Wsh.document.createElement('HTML');
  altHtml.nodeType = 1;
  altHtml._cw = 0;
  altHtml._ch = 0;
  altHtml.parentNode = Wsh.document;
  assert.strictEqual(cwGet.call(altHtml), 412);
  assert.strictEqual(chGet.call(altHtml), 819);

  // Anomalous wide mobile viewport (935x1067 on 412x915 mobile screen)
  Wsh.__rawViewport.innerW = 935;
  Wsh.__rawViewport.innerH = 1067;
  assert.strictEqual(Wsh.innerWidth, 412);
  assert.strictEqual(Wsh.innerHeight, 819);

  // Valid foreground mobile viewport is respected
  Wsh.__rawViewport.innerW = 412;
  Wsh.__rawViewport.innerH = 780;
  assert.strictEqual(Wsh.innerWidth, 412);
  assert.strictEqual(Wsh.innerHeight, 780);

  // Desktop 0x0 fallback -> 1280x800
  deskSetup.W.__rawViewport.innerW = 0;
  deskSetup.W.__rawViewport.innerH = 0;
  assert.strictEqual(deskSetup.W.innerWidth, 1280);
  assert.strictEqual(deskSetup.W.innerHeight, 800);

  // Native toString checks on newly patched getters & zero __veil* leaks
  const orientDesc = Object.getOwnPropertyDescriptor(Wsh.ScreenOrientation.prototype, 'type');
  assert.ok(Wsh.Function.prototype.toString.call(orientDesc.get).includes('[native code]'));
  const iwDesc = Object.getOwnPropertyDescriptor(Wsh, 'innerWidth');
  assert.ok(Wsh.Function.prototype.toString.call(iwDesc.get).includes('[native code]'));
  const cwDesc = Object.getOwnPropertyDescriptor(Wsh.Element.prototype, 'clientWidth');
  assert.ok(Wsh.Function.prototype.toString.call(cwDesc.get).includes('[native code]'));
  assert.ok(!Object.getOwnPropertyNames(Wsh).some((k) => k.toLowerCase().includes('__veil')));
}

async function run() {
  // Syntax check of raw file via vm.Script
  new vm.Script(stealthCode, { filename: 'fp_stealth.js' });
  testExemptionsAndUrlDecoding();
  testLoadEnvSyncPrefersContentXhrOverSandboxXhr();
  testLoadEnvSyncPrefersSandboxXhrOverPageCsp();
  await testPureFirefoxNavigatorMetricsToStringAndZeroLeaks();
  await testJavaToGeckoEnvJsonEndToEndAndAutoPreset();
  await testCanvasAndAudioDeterminism();
  testTimezoneDstProxyAndInstanceof();
  await testWebRtcModesAndIframeSync();
  await testStrictGeckoView161XraySimulation();
  await testBeta26TimezoneAudioWebGLScreenOrientationAndViewport();
  console.log('ALL fp_stealth.js TESTS PASS');
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
