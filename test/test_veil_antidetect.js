'use strict';

const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');

const javaPath = path.join(__dirname, '..', 'src', 'com', 'acid', 'browser', 'VeilAntiDetectJs.java');
const src = fs.readFileSync(javaPath, 'utf8');

assert(!/pimet/i.test(src), 'VeilAntiDetectJs.java must contain zero pimet references');

const match = src.match(/return String\.join\("\\n",\s*([\s\S]*?)\n\s*\);/);
assert(match, 'Could not locate JS template in VeilAntiDetectJs.java');

const rawLines = match[1].split('\n');
const out = [];
for (const rl of rawLines) {
  const t = rl.trim().replace(/,$/, '');
  if (t.includes('cfgJson')) {
    out.push('})(__CFG__);');
  } else if (t.startsWith('"')) {
    out.push(JSON.parse(t));
  } else if (t.startsWith('+ "')) {
    out[out.length - 1] += JSON.parse(t.slice(2).trim());
  }
}
const tmpl = out.join('\n');

function makeRealm(href) {
  function Navigator() {}
  Object.defineProperty(Navigator.prototype, 'userAgent', { get: () => 'OrigUA', configurable: true });
  Object.defineProperty(Navigator.prototype, 'webdriver', { get: () => true, configurable: true });
  Object.defineProperty(Navigator.prototype, 'platform', { get: () => 'Linux armv8l', configurable: true });
  function Screen() {}
  function HTMLIFrameElement() {}
  const childRealm = {
    location: { href: 'about:blank', hostname: '' },
    Navigator: function ChildNavigator() {},
    Screen: function ChildScreen() {},
    HTMLIFrameElement: function ChildIFrame() {},
    Date, Intl, Function, Object, Promise, Array, WeakMap, WeakSet, Map, Set, Number, Math, String, TypeError, Error, JSON, Reflect,
    innerWidth: 390, innerHeight: 844
  };
  childRealm.navigator = Object.create(childRealm.Navigator.prototype);
  childRealm.screen = Object.create(childRealm.Screen.prototype);
  childRealm.window = childRealm;

  Object.defineProperty(HTMLIFrameElement.prototype, 'contentWindow', {
    get: function () { return childRealm; },
    configurable: true
  });

  const ctx = {
    location: { href: href || 'https://example.com/', hostname: 'example.com' },
    Navigator,
    navigator: Object.create(Navigator.prototype),
    Screen,
    screen: Object.create(Screen.prototype),
    HTMLIFrameElement,
    _iframe: Object.create(HTMLIFrameElement.prototype),
    innerWidth: 400, innerHeight: 800,
    Date, Intl, Function, Object, Promise, Array, WeakMap, WeakSet, Map, Set, Number, Math, String, TypeError, Error, JSON, Reflect,
    DOMException: class DOMException extends Error {
      constructor(msg, name) { super(msg); this.name = name; }
    },
    RTCPeerConnection: function (c) {
      this.cfg = c;
      this._listeners = {};
      this.addEventListener = (type, fn) => {
        if (!this._listeners[type]) this._listeners[type] = [];
        this._listeners[type].push(fn);
      };
      this.emitIce = (cand) => {
        for (const fn of (this._listeners.icecandidate || [])) {
          fn({ candidate: cand });
        }
      };
    },
    webkitRTCPeerConnection: function (c) { this.cfg = c; this.addEventListener = function () {}; }
  };
  ctx.RTCPeerConnection.prototype.createOffer = function () {
    return Promise.resolve({
      type: 'offer',
      sdp: 'v=0\r\na=candidate:1 1 udp 2122260223 192.168.1.10 5000 typ host\r\na=candidate:2 1 udp 1686052607 1.2.3.4 6000 typ relay\r\n'
    });
  };
  ctx.window = ctx;
  ctx.globalThis = ctx;
  return ctx;
}

async function runTests() {
  // 1. Compile check
  const sampleCode = tmpl.replace('__CFG__', JSON.stringify({ seed: 1, webrtc: 'sanitize' }));
  new vm.Script(sampleCode, { filename: 'veil_antidetect_generated.js' });

  // 2. US-EN Desktop + WebRTC Block + DST + ToString + Same-Origin Iframe
  const c1 = makeRealm('https://example.com/');
  vm.runInNewContext(tmpl.replace('__CFG__', JSON.stringify({
    internalPrefix: 'acid://',
    seed: 424242,
    ua: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0.0.0 Safari/537.36',
    appVersion: '5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0.0.0 Safari/537.36',
    platform: 'Win32',
    vendor: 'Google Inc.',
    hw: 8, mem: 8, touch: 0, mobile: false, desktop: true,
    fullVer: '131.0.0.0', majorVer: '131',
    greaseBrand: 'Not(A:Brand', greaseMajor: '99', greaseFull: '99.0.0.0',
    chPlatform: 'Windows', chPlatformVer: '15.0.0', chArch: 'x86', chBitness: '64', model: '',
    timezone: 'America/New_York', locale: 'en-US', languages: ['en-US', 'en'],
    acceptLanguage: 'en-US,en;q=0.9', screenW: 1920, screenH: 1080, dpr: 1,
    glVendor: 'Google Inc. (NVIDIA)', glRenderer: 'ANGLE (NVIDIA)', webrtc: 'block'
  })), c1);

  assert.strictEqual(c1.navigator.platform, 'Win32');
  assert.strictEqual(c1.navigator.webdriver, false);
  assert.strictEqual(c1.navigator.language, 'en-US');
  assert.strictEqual(c1.navigator.languages.join(','), 'en-US,en');
  assert.strictEqual(new c1.Date('2025-07-15T12:00:00Z').getTimezoneOffset(), 240);
  assert.strictEqual(new c1.Date('2025-01-15T12:00:00Z').getTimezoneOffset(), 300);
  assert.strictEqual(new c1.Intl.DateTimeFormat().resolvedOptions().timeZone, 'America/New_York');
  const uaGetter = Object.getOwnPropertyDescriptor(c1.Navigator.prototype, 'userAgent').get;
  assert.strictEqual(c1.Function.prototype.toString.call(uaGetter), 'function get userAgent() { [native code] }');
  assert.throws(() => new c1.RTCPeerConnection(), /blocked/);

  const he = await c1.navigator.userAgentData.getHighEntropyValues(['platformVersion', 'architecture', 'bitness']);
  assert.strictEqual(he.platformVersion, '15.0.0');
  assert.strictEqual(he.architecture, 'x86');
  assert.strictEqual(he.bitness, '64');

  // Same-origin iframe gets patched synchronously on contentWindow access
  const cw = c1._iframe.contentWindow;
  assert.strictEqual(cw.navigator.platform, 'Win32');
  assert.strictEqual(new cw.Date('2025-07-15T12:00:00Z').getTimezoneOffset(), 240);

  // 3. JP-JA Mobile + WebRTC Sanitize
  const c2 = makeRealm('https://browserleaks.com/webrtc');
  vm.runInNewContext(tmpl.replace('__CFG__', JSON.stringify({
    internalPrefix: 'acid://',
    seed: 1337,
    ua: 'Mozilla/5.0 (Linux; Android 14; Pixel 8) Chrome/131.0.0.0 Mobile Safari/537.36',
    appVersion: '5.0 (Linux; Android 14; Pixel 8) Chrome/131.0.0.0 Mobile Safari/537.36',
    platform: 'Linux armv8l',
    vendor: 'Google Inc.',
    hw: 8, mem: 8, touch: 5, mobile: true, desktop: false,
    fullVer: '131.0.0.0', majorVer: '131',
    greaseBrand: 'Not(A:Brand', greaseMajor: '99', greaseFull: '99.0.0.0',
    chPlatform: 'Android', chPlatformVer: '14.0.0', chArch: 'arm', chBitness: '64', model: 'Pixel 8',
    timezone: 'Asia/Tokyo', locale: 'ja-JP', languages: ['ja-JP', 'ja', 'en-US'],
    acceptLanguage: 'ja-JP,ja;q=0.9,en-US;q=0.8', screenW: 412, screenH: 915, dpr: 2.625,
    glVendor: 'Google Inc. (ARM)', glRenderer: 'Mali-G715', webrtc: 'sanitize'
  })), c2);

  const pc = new c2.RTCPeerConnection({ iceServers: [] });
  assert.strictEqual(pc.cfg.iceTransportPolicy, 'relay');
  const seenCands = [];
  pc.addEventListener('icecandidate', (ev) => seenCands.push(ev.candidate.candidate));
  pc.emitIce({ candidate: 'candidate:1 1 udp 2122260223 192.168.1.22 5000 typ host' });
  pc.emitIce({ candidate: 'candidate:2 1 udp 2122260223 abc.local 5000 typ host' });
  pc.emitIce({ candidate: 'candidate:3 1 udp 1686052607 198.51.100.2 6000 typ relay' });
  assert.strictEqual(seenCands.length, 1);
  assert(seenCands[0].includes('typ relay'), 'Only relay candidate survives filter');

  const offer = await pc.createOffer();
  assert(!offer.sdp.includes('192.168.1.10'), 'Host candidate stripped from SDP');
  assert(offer.sdp.includes('typ relay'), 'Relay candidate preserved in SDP');

  // 4. Google Auth Compat JS checks (extracted from buildGoogleAuthCompatScript)
  const compatMatch = src.match(/buildGoogleAuthCompatScript\(\)\s*\{[\s\S]*?return String\.join\("\\n",\s*([\s\S]*?)\n\s*\);/);
  assert(compatMatch, 'Could not locate buildGoogleAuthCompatScript in VeilAntiDetectJs.java');
  const compatJs = compatMatch[1].split('\n').map((l) => {
    const t = l.trim().replace(/,$/, '');
    return t.startsWith('"') ? JSON.parse(t) : '';
  }).join('\n');
  new vm.Script(compatJs, { filename: 'veil_google_auth_compat.js' });
  const cAuth = makeRealm('https://accounts.google.com/v3/signin');
  const origUad = { brands: [{ brand: 'Microsoft Edge', version: '131' }] };
  Object.defineProperty(cAuth.Navigator.prototype, 'userAgentData', { get: () => origUad, configurable: true });
  const origChrome = { runtime: {} };
  cAuth.chrome = origChrome;
  vm.runInNewContext(compatJs, cAuth);
  assert.strictEqual(cAuth.navigator.userAgentData, origUad, 'userAgentData preserved untouched in Google auth compat');
  assert.strictEqual(cAuth.navigator.webdriver, false, 'webdriver hidden in Google auth compat');
  assert.strictEqual(cAuth.chrome, origChrome, 'window.chrome preserved untouched in Google auth compat');

  console.log('[VeilTests] VeilAntiDetectJs VM behavioral checks passed!');
}

runTests().catch((err) => {
  console.error(err);
  process.exit(1);
});
