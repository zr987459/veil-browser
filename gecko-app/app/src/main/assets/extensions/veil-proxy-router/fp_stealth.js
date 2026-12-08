(function () {
  "use strict";

  var EXEMPT_PREFIXES = [
    "moz-extension:",
    "resource:",
    "chrome:",
    "data:",
    "blob:",
    "javascript:"
  ];

  function extractHostname(href) {
    try {
      var m = /^https?:\/\/([^/:?#]+)/i.exec(String(href).trim());
      return m ? m[1].toLowerCase() : "";
    } catch (e) {
      return "";
    }
  }

  function isExemptHref(href, win) {
    if (!href || typeof href !== "string") return true;
    var low = href.trim().toLowerCase();
    for (var i = 0; i < EXEMPT_PREFIXES.length; i++) {
      if (low.indexOf(EXEMPT_PREFIXES[i]) === 0) return true;
    }
    if (low.indexOf("about:") === 0) {
      var isBlankOrSrcdoc =
        low === "about:blank" ||
        low === "about:srcdoc" ||
        low.indexOf("about:blank#") === 0 ||
        low.indexOf("about:blank?") === 0 ||
        low.indexOf("about:srcdoc#") === 0 ||
        low.indexOf("about:srcdoc?") === 0;
      if (!isBlankOrSrcdoc) return true;
      var hasParentOrOpener = false;
      if (win) {
        try {
          if (win.top && win !== win.top) hasParentOrOpener = true;
        } catch (e) {
          hasParentOrOpener = true;
        }
        try {
          if (win.opener) hasParentOrOpener = true;
        } catch (e2) {
          hasParentOrOpener = true;
        }
      }
      return !hasParentOrOpener;
    }
    var host = "";
    try {
      if (win && win.location && win.location.hostname) {
        host = String(win.location.hostname).toLowerCase();
      }
    } catch (e3) {}
    if (!host) host = extractHostname(low);
    var TURNSTILE_SUFFIX = ".challenges.cloudflare.com";
    if (
      host === "challenges.cloudflare.com" ||
      (host.length > TURNSTILE_SUFFIX.length && host.slice(-TURNSTILE_SUFFIX.length) === TURNSTILE_SUFFIX)
    ) {
      return true;
    }
    return false;
  }

  function decodeBase64UrlUtf8(b64) {
    if (!b64 || typeof b64 !== "string") return "";
    var s = b64.replace(/-/g, "+").replace(/_/g, "/");
    while (s.length % 4 !== 0) s += "=";
    var bin = typeof atob === "function"
      ? atob(s)
      : Buffer.from(s, "base64").toString("binary");
    var bytes = [];
    for (var i = 0; i < bin.length; i++) {
      bytes.push(bin.charCodeAt(i) & 0xff);
    }
    if (typeof TextDecoder === "function") {
      return new TextDecoder("utf-8").decode(new Uint8Array(bytes));
    }
    var out = "";
    for (var j = 0; j < bytes.length; j++) {
      var b0 = bytes[j];
      if (b0 < 0x80) {
        out += String.fromCharCode(b0);
      } else if ((b0 & 0xe0) === 0xc0 && j + 1 < bytes.length) {
        out += String.fromCharCode(((b0 & 0x1f) << 6) | (bytes[++j] & 0x3f));
      } else if ((b0 & 0xf0) === 0xe0 && j + 2 < bytes.length) {
        out += String.fromCharCode(((b0 & 0x0f) << 12) | ((bytes[++j] & 0x3f) << 6) | (bytes[++j] & 0x3f));
      } else if ((b0 & 0xf8) === 0xf0 && j + 3 < bytes.length) {
        var cp = ((b0 & 0x07) << 18) | ((bytes[++j] & 0x3f) << 12) | ((bytes[++j] & 0x3f) << 6) | (bytes[++j] & 0x3f);
        cp -= 0x10000;
        out += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff));
      }
    }
    return out;
  }

  function decodeEnvFromUrl(url) {
    try {
      if (!url || typeof url !== "string") return null;
      var qIdx = url.indexOf("?p=");
      if (qIdx < 0) qIdx = url.indexOf("&p=");
      if (qIdx < 0) return null;
      var pVal = url.slice(qIdx + 3);
      var amp = pVal.indexOf("&");
      if (amp >= 0) pVal = pVal.slice(0, amp);
      if (!pVal) return null;
      var json = decodeBase64UrlUtf8(pVal);
      var parsed = JSON.parse(json);
      return parsed && typeof parsed === "object" ? parsed : null;
    } catch (e) {
      return null;
    }
  }

  function tryXhrEnv(XhrCtor) {
    if (typeof XhrCtor !== "function") return null;
    try {
      var xhr = new XhrCtor();
      xhr.open("GET", "https://__veil_fp__.invalid/cfg?t=" + Date.now(), false);
      xhr.send(null);
      var fromUrl = xhr.responseURL ? decodeEnvFromUrl(xhr.responseURL) : null;
      if (fromUrl) return fromUrl;
      if (xhr.responseText) {
        var parsed = JSON.parse(xhr.responseText);
        if (
          parsed &&
          typeof parsed === "object" &&
          (
            "isolated" in parsed ||
            "seed" in parsed ||
            "preset" in parsed ||
            "webrtc" in parsed ||
            "webrtcMode" in parsed ||
            "gpc" in parsed
          )
        ) {
          return parsed;
        }
      }
    } catch (e) {}
    return null;
  }

  function loadEnvSync(win) {
    var candidates = [];
    try {
      if (typeof content !== "undefined" && content && typeof content.XMLHttpRequest === "function") {
        candidates.push(content.XMLHttpRequest);
      }
    } catch (e) {}
    if (typeof XMLHttpRequest === "function") {
      candidates.push(XMLHttpRequest);
    }
    try {
      if (win && typeof win.XMLHttpRequest === "function") {
        candidates.push(win.XMLHttpRequest);
      }
    } catch (e2) {}
    for (var i = 0; i < candidates.length; i++) {
      var res = tryXhrEnv(candidates[i]);
      if (res) return res;
    }
    return { isolated: false };
  }

  function createStealthEngine() {
    var _sandboxApply = Function.prototype.apply;
    var _sandboxCall = Function.prototype.call;
    function safeApply(fn, thisArg, argsLike) {
      return _sandboxCall.call(_sandboxApply, fn, thisArg, argsLike || []);
    }
    function makePageArray(items, W) {
      var ArrCtor = (W && W.Array) || Array;
      var pa = new ArrCtor();
      if (items && items.length) {
        for (var i = 0; i < items.length; i++) {
          pa[i] = items[i];
        }
      }
      return pa;
    }

    var patchedWindows = new WeakSet();
    var nativeSpoofTemplates = new WeakMap();
    var processedAudioArrays = new WeakSet();
    var rtcListenerWrappers = new WeakMap();

    function getPageWin(win) {
      try {
        if (win && win.wrappedJSObject) return win.wrappedJSObject;
      } catch (e) {}
      return win;
    }

    function getXrayWin(win) {
      try {
        if (win && win.wrappedJSObject && win.wrappedJSObject !== win) return win;
      } catch (e) {}
      return null;
    }

    function makePageObj(obj, W, cloneFuncs) {
      if (typeof cloneInto === "function") {
        try {
          return cloneInto(obj, W, cloneFuncs ? { cloneFunctions: true } : undefined);
        } catch (e) {}
      }
      return obj;
    }

    function exportFn(fn, W) {
      if (typeof exportFunction === "function") {
        try {
          return exportFunction(fn, W);
        } catch (e) {}
      }
      if (fn && typeof fn === "function" && W && W.Function && W.Function.prototype) {
        try {
          if (Object.getPrototypeOf(fn) !== W.Function.prototype) {
            Object.setPrototypeOf(fn, W.Function.prototype);
          }
        } catch (e) {}
      }
      return fn;
    }

    function computeNativeBody(W, origToString) {
      try {
        var sample = _sandboxCall.call(origToString, W.Object || Object);
        var rp = sample.indexOf(")");
        if (rp >= 0) {
          return sample.slice(rp + 1);
        }
      } catch (e) {}
      return " {\n    [native code]\n}";
    }

    function registerNativeTemplate(fn, name, origFn, origToString, nativeBody) {
      if (!fn) return;
      if (origFn && typeof origFn === "function") {
        try {
          var origStr = _sandboxCall.call(origToString, origFn);
          if (origStr && origStr.indexOf("[native code]") >= 0) {
            nativeSpoofTemplates.set(fn, origStr);
            return;
          }
        } catch (e) {}
      }
      nativeSpoofTemplates.set(fn, "function " + (name || "") + "()" + nativeBody);
    }

    function defineProp(W, target, prop, desc, origToString, nativeBody, spoofName) {
      if (!target) return false;
      try {
        var Obj = (W && W.Object) || Object;
        var prevDesc = null;
        try {
          prevDesc = Obj.getOwnPropertyDescriptor(target, prop);
        } catch (e) {}

        if (desc && desc.isPageValue) {
          var pageDesc = new Obj();
          pageDesc.value = desc.value;
          if ("writable" in desc) pageDesc.writable = !!desc.writable;
          if ("enumerable" in desc) pageDesc.enumerable = !!desc.enumerable;
          if ("configurable" in desc) pageDesc.configurable = !!desc.configurable;
          Obj.defineProperty(target, prop, pageDesc);
          return true;
        }

        var d = {};
        if ("value" in desc) {
          if (typeof desc.value === "function") {
            var expVal = exportFn(desc.value, W);
            registerNativeTemplate(
              expVal,
              spoofName || prop,
              prevDesc && typeof prevDesc.value === "function" ? prevDesc.value : null,
              origToString,
              nativeBody
            );
            d.value = expVal;
          } else {
            d.value = desc.value;
          }
        }
        if ("writable" in desc) d.writable = !!desc.writable;
        if ("get" in desc) {
          if (desc.get) {
            var expGet = exportFn(desc.get, W);
            registerNativeTemplate(
              expGet,
              "get " + (spoofName || prop),
              prevDesc && typeof prevDesc.get === "function" ? prevDesc.get : null,
              origToString,
              nativeBody
            );
            d.get = expGet;
          } else {
            d.get = undefined;
          }
        }
        if ("set" in desc) {
          if (desc.set) {
            var expSet = exportFn(desc.set, W);
            registerNativeTemplate(
              expSet,
              "set " + (spoofName || prop),
              prevDesc && typeof prevDesc.set === "function" ? prevDesc.set : null,
              origToString,
              nativeBody
            );
            d.set = expSet;
          } else {
            d.set = undefined;
          }
        }
        if ("enumerable" in desc) d.enumerable = !!desc.enumerable;
        if ("configurable" in desc) d.configurable = !!desc.configurable;
        Obj.defineProperty(target, prop, makePageObj(d, W, true));
        return true;
      } catch (e) {
        return false;
      }
    }

    function isAlreadyPatchedAcrossSandboxes(win, W, env) {
      if (patchedWindows.has(W)) return true;
      var xray = getXrayWin(win);
      if (xray) {
        try {
          if (xray.__veilFpStealthDone === true) return true;
        } catch (e) {}
      }
      try {
        var ObjW = (W && W.Object) || Object;
        var navProto = W && W.Navigator && W.Navigator.prototype;
        if (navProto && ObjW && typeof ObjW.getOwnPropertyDescriptor === "function") {
          var checkProp = (env && env.isolated) ? "hardwareConcurrency" : (env && env.gpc ? "globalPrivacyControl" : "");
          if (checkProp) {
            var pDesc = ObjW.getOwnPropertyDescriptor(navProto, checkProp);
            if (
              pDesc &&
              typeof pDesc.get === "function" &&
              pDesc.get.name !== ("get " + checkProp) &&
              _sandboxCall.call(Function.prototype.toString, pDesc.get).indexOf("[native code]") >= 0
            ) {
              return true;
            }
          }
        }
      } catch (e) {}
      return false;
    }

    function deriveSeed32(baseSeed, mul, xorVal, fallback) {
      var s = (Number(baseSeed) || 0) & 0x7fffffff;
      if (!s) s = 1337;
      var v = (Math.imul(s, mul) ^ xorVal) >>> 0;
      return v === 0 ? fallback : v;
    }

    function resolveEffectiveSpec(W, env) {
      var nativeUa = "";
      try {
        nativeUa = W.navigator && W.navigator.userAgent ? String(W.navigator.userAgent) : "";
      } catch (e) {}

      var uaIndicatesWindows = nativeUa.indexOf("Windows NT") >= 0;
      var uaIndicatesMac = nativeUa.indexOf("Macintosh") >= 0;
      var wantDesktop = !!(env.desktop || env.mobile === false || uaIndicatesWindows || uaIndicatesMac);
      var spec = wantDesktop
        ? (env.desktopSpec && typeof env.desktopSpec === "object" ? env.desktopSpec : null)
        : (env.mobileSpec && typeof env.mobileSpec === "object" ? env.mobileSpec : null);
      var allowFlatFallback = !wantDesktop || env.mobile === false;

      var ua = (spec && spec.ua) || (allowFlatFallback ? env.ua : "") || nativeUa;
      var platform = (spec && spec.platform) || (allowFlatFallback ? env.platform : "");
      var oscpu = (spec && spec.oscpu) || (allowFlatFallback ? env.oscpu : "");
      var screenW = (spec && typeof spec.screenW === "number" && spec.screenW > 0) ? spec.screenW : (allowFlatFallback && typeof env.screenW === "number" && env.screenW > 0 ? env.screenW : 0);
      var screenH = (spec && typeof spec.screenH === "number" && spec.screenH > 0) ? spec.screenH : (allowFlatFallback && typeof env.screenH === "number" && env.screenH > 0 ? env.screenH : 0);
      var availW = (spec && typeof spec.availW === "number" && spec.availW > 0) ? spec.availW : (allowFlatFallback && typeof env.availW === "number" && env.availW > 0 ? env.availW : 0);
      var availH = (spec && typeof spec.availH === "number" && spec.availH > 0) ? spec.availH : (allowFlatFallback && typeof env.availH === "number" && env.availH > 0 ? env.availH : 0);
      var dpr = (spec && typeof spec.dpr === "number" && spec.dpr > 0) ? spec.dpr : (allowFlatFallback && typeof env.dpr === "number" && env.dpr > 0 ? env.dpr : 0);
      var maxTouchPoints = (spec && typeof spec.maxTouchPoints === "number") ? spec.maxTouchPoints : (allowFlatFallback && typeof env.maxTouchPoints === "number" ? env.maxTouchPoints : (wantDesktop ? 0 : 5));
      var hardwareConcurrency = (spec && typeof spec.hardwareConcurrency === "number" && spec.hardwareConcurrency > 0) ? spec.hardwareConcurrency : (typeof env.hardwareConcurrency === "number" && env.hardwareConcurrency > 0 ? env.hardwareConcurrency : 8);
      var glVendor = (spec && spec.glVendor) || (allowFlatFallback ? env.glVendor : "");
      var glRenderer = (spec && spec.glRenderer) || (allowFlatFallback ? env.glRenderer : "");
      var appVersion = (spec && spec.appVersion) || "";

      if (wantDesktop) {
        if (!platform) platform = uaIndicatesMac ? "MacIntel" : "Win32";
        var isMac = platform === "MacIntel";
        if (!oscpu) oscpu = isMac ? "Intel Mac OS X 10.15" : "Windows NT 10.0; Win64; x64";
        if (!screenW) screenW = isMac ? 1440 : 1920;
        if (!screenH) screenH = isMac ? 900 : 1080;
        if (!availW) availW = screenW;
        if (!availH) availH = screenH - (isMac ? 25 : 40);
        if (!dpr) dpr = isMac ? 2 : 1;
        if (!glVendor) glVendor = isMac ? "Apple" : "Google Inc. (NVIDIA)";
        if (!glRenderer) glRenderer = isMac ? "Apple M2" : "ANGLE (NVIDIA, NVIDIA GeForce RTX 3060 Direct3D11 vs_5_0 ps_5_0, D3D11)";
        maxTouchPoints = 0;

        // Align only if a per-tab desktop UA explicitly conflicts with desktopSpec OS
        if (uaIndicatesMac && platform !== "MacIntel") {
          ua = nativeUa || ua;
          platform = "MacIntel";
          oscpu = "Intel Mac OS X 10.15";
          appVersion = "5.0 (Macintosh)";
          screenW = 1440;
          screenH = 900;
          availW = 1440;
          availH = 875;
          dpr = 2;
          glVendor = "Apple";
          glRenderer = "Apple M2";
          maxTouchPoints = 0;
        } else if (uaIndicatesWindows && platform !== "Win32") {
          ua = nativeUa || ua;
          platform = "Win32";
          oscpu = "Windows NT 10.0; Win64; x64";
          appVersion = "5.0 (Windows)";
          screenW = 1920;
          screenH = 1080;
          availW = 1920;
          availH = 1040;
          dpr = 1;
          glVendor = "Google Inc. (NVIDIA)";
          glRenderer = "ANGLE (NVIDIA, NVIDIA GeForce RTX 3060 Direct3D11 vs_5_0 ps_5_0, D3D11)";
          maxTouchPoints = 0;
        }
      } else {
        if (!platform) platform = "Linux aarch64";
        if (!oscpu) oscpu = "Linux aarch64";
        if (!screenW) screenW = 412;
        if (!screenH) screenH = 915;
        if (!availW) availW = screenW;
        if (!availH) availH = screenH;
        if (!dpr) dpr = 2.625;
        if (!glVendor) glVendor = "ARM";
        if (!glRenderer) glRenderer = "Mali-G715";
      }

      var langs = Array.isArray(env.languages) && env.languages.length > 0 ? env.languages.slice() : null;
      var language = (typeof env.language === "string" && env.language.trim())
        ? env.language.trim()
        : (langs ? langs[0] : "");
      var colorDepth = (spec && typeof spec.colorDepth === "number" && spec.colorDepth > 0)
        ? spec.colorDepth
        : (typeof env.colorDepth === "number" && env.colorDepth > 0 ? env.colorDepth : 24);

      if (!appVersion) {
        if (platform === "Win32") {
          appVersion = "5.0 (Windows)";
        } else if (platform === "MacIntel") {
          appVersion = "5.0 (Macintosh)";
        } else if (ua && ua.indexOf("Mozilla/") === 0) {
          var semi = ua.indexOf(")");
          appVersion = semi > 8 ? ua.slice(8, semi + 1) : ua.slice(8);
        } else {
          appVersion = "5.0 (Android 10)";
        }
      }

      var tz = (typeof env.timezone === "string" && env.timezone.trim()) ? env.timezone.trim() : "";
      var canvasSeed = (env.canvasSeed >>> 0) || (env.isolated ? deriveSeed32(env.seed, 0x45d9f3b, 0x9e3779b9, 1337) : 0);
      var audioSeed = (env.audioSeed >>> 0) || (env.isolated ? deriveSeed32(env.seed, 0x27d4eb2d, 0x85ebca6b, 7331) : 0);

      return {
        mobile: !wantDesktop,
        ua: ua,
        appVersion: appVersion,
        platform: platform,
        oscpu: oscpu,
        languages: langs,
        language: language,
        hardwareConcurrency: hardwareConcurrency,
        maxTouchPoints: maxTouchPoints,
        screenW: screenW,
        screenH: screenH,
        availW: availW,
        availH: availH,
        dpr: dpr,
        colorDepth: colorDepth,
        glVendor: glVendor,
        glRenderer: glRenderer,
        timezone: tz,
        timezoneOffsetMin: (typeof env.timezoneOffsetMin === "number" && isFinite(env.timezoneOffsetMin)) ? env.timezoneOffsetMin : null,
        canvasSeed: canvasSeed,
        audioSeed: audioSeed
      };
    }

    function installToStringHook(W, origToString, nativeBody) {
      if (!W.Function || !W.Function.prototype) return;
      defineProp(
        W,
        W.Function.prototype,
        "toString",
        {
          value: function toString() {
            if (nativeSpoofTemplates.has(this)) {
              return nativeSpoofTemplates.get(this);
            }
            return _sandboxCall.call(origToString, this);
          },
          writable: true,
          enumerable: false,
          configurable: true
        },
        origToString,
        nativeBody,
        "toString"
      );
    }

    function patchNavigator(W, env, eff, origToString, nativeBody) {
      var navProto = W.Navigator && W.Navigator.prototype;
      var navTarget = navProto || W.navigator;
      if (!navTarget) return;

      if ("globalPrivacyControl" in navTarget || env.gpc) {
        defineProp(W, navTarget, "globalPrivacyControl", {
          get: function globalPrivacyControl() { return !!env.gpc; },
          enumerable: true,
          configurable: true
        }, origToString, nativeBody, "globalPrivacyControl");
      }

      if (!env.isolated) return;

      var navGetters = {
        appVersion: function () { return eff.appVersion; },
        platform: function () { return eff.platform; },
        oscpu: function () { return eff.oscpu; },
        vendor: function () { return ""; },
        product: function () { return "Gecko"; },
        productSub: function () { return "20100101"; },
        hardwareConcurrency: function hardwareConcurrency() { return eff.hardwareConcurrency; },
        maxTouchPoints: function () { return eff.maxTouchPoints; },
        webdriver: function () { return false; }
      };
      if (eff.ua) {
        navGetters.userAgent = function () { return eff.ua; };
      }
      if (eff.language) {
        navGetters.language = function () { return eff.language; };
      }
      if (eff.languages && eff.languages.length > 0) {
        var frozenLangs = makePageObj(eff.languages.slice(), W, false);
        try {
          (W.Object || Object).freeze(frozenLangs);
        } catch (e) {}
        navGetters.languages = function () { return frozenLangs; };
      }

      var keys = Object.keys(navGetters);
      for (var i = 0; i < keys.length; i++) {
        var k = keys[i];
        defineProp(W, navTarget, k, {
          get: navGetters[k],
          enumerable: true,
          configurable: true
        }, origToString, nativeBody, k);
      }
    }

    function evaluateSingleMediaQuery(cond, eff) {
      var c = cond.trim().toLowerCase();
      if (!c) return null;
      var negated = false;
      if (c.indexOf("not ") === 0) {
        negated = true;
        c = c.slice(4).trim();
      }
      if (c.indexOf("only ") === 0) {
        c = c.slice(5).trim();
      }
      if (c === "all" || c === "screen") return negated ? false : true;
      if (c === "print") return negated ? true : false;

      var parts = c.split(/\s+and\s+/);
      var touched = false;
      var matched = true;

      for (var i = 0; i < parts.length; i++) {
        var p = parts[i].trim();
        if (!p || p === "screen" || p === "all") continue;
        if (p.charAt(0) === "(" && p.charAt(p.length - 1) === ")") {
          p = p.slice(1, -1).trim();
        }
        var colon = p.indexOf(":");
        if (colon < 0) {
          if (p === "hover") {
            touched = true;
            if (eff.mobile) matched = false;
          }
          continue;
        }
        var feat = p.slice(0, colon).trim();
        var val = p.slice(colon + 1).trim();
        var num = parseFloat(val);

        if (feat === "device-width") {
          touched = true;
          if (eff.screenW !== num) matched = false;
        } else if (feat === "min-device-width") {
          touched = true;
          if (eff.screenW < num) matched = false;
        } else if (feat === "max-device-width") {
          touched = true;
          if (eff.screenW > num) matched = false;
        } else if (feat === "device-height") {
          touched = true;
          if (eff.screenH !== num) matched = false;
        } else if (feat === "min-device-height") {
          touched = true;
          if (eff.screenH < num) matched = false;
        } else if (feat === "max-device-height") {
          touched = true;
          if (eff.screenH > num) matched = false;
        } else if (
          feat === "-webkit-device-pixel-ratio" ||
          feat === "min--webkit-device-pixel-ratio" ||
          feat === "max--webkit-device-pixel-ratio" ||
          feat === "resolution" ||
          feat === "min-resolution" ||
          feat === "max-resolution"
        ) {
          var targetDpr = eff.dpr;
          var cmp = num;
          if (val.indexOf("dpi") >= 0 && val.indexOf("dppx") < 0) {
            cmp = num / 96;
          } else if (val.indexOf("dpcm") >= 0) {
            cmp = num / (96 / 2.54);
          }
          touched = true;
          if (feat.indexOf("min-") === 0) {
            if (targetDpr < cmp - 1e-6) matched = false;
          } else if (feat.indexOf("max-") === 0) {
            if (targetDpr > cmp + 1e-6) matched = false;
          } else {
            if (Math.abs(targetDpr - cmp) > 1e-3) matched = false;
          }
        } else if (feat === "pointer" || feat === "any-pointer") {
          touched = true;
          var wantPtr = eff.mobile ? "coarse" : "fine";
          if (val !== wantPtr) matched = false;
        } else if (feat === "hover" || feat === "any-hover") {
          touched = true;
          var wantHover = eff.mobile ? "none" : "hover";
          if (val !== wantHover) matched = false;
        } else if (feat === "color") {
          touched = true;
          if (eff.colorDepth / 3 !== num && num !== 8) matched = false;
        } else if (feat === "min-color") {
          touched = true;
          if (8 < num) matched = false;
        } else if (feat === "max-color") {
          touched = true;
          if (8 > num) matched = false;
        } else if (feat === "orientation") {
          touched = true;
          var orient = eff.screenW >= eff.screenH ? "landscape" : "portrait";
          if (val !== orient) matched = false;
        }
      }

      if (!touched) return null;
      return negated ? !matched : matched;
    }

    function evaluateMediaQueryList(query, eff) {
      if (!query || typeof query !== "string") return null;
      var list = query.split(",");
      var anyTouched = false;
      var anyMatch = false;
      for (var i = 0; i < list.length; i++) {
        var r = evaluateSingleMediaQuery(list[i], eff);
        if (r !== null) {
          anyTouched = true;
          if (r) anyMatch = true;
        }
      }
      return anyTouched ? anyMatch : null;
    }

    function patchScreenAndMetrics(W, eff, origToString, nativeBody) {
      var Obj = (W && W.Object) || Object;
      var scrTarget = (W.Screen && W.Screen.prototype) || W.screen;
      if (scrTarget) {
        var scrGetters = {
          width: function () { return eff.screenW; },
          height: function () { return eff.screenH; },
          availWidth: function () { return eff.availW; },
          availHeight: function () { return eff.availH; },
          colorDepth: function () { return eff.colorDepth; },
          pixelDepth: function () { return eff.colorDepth; }
        };
        var sKeys = Object.keys(scrGetters);
        for (var i = 0; i < sKeys.length; i++) {
          defineProp(W, scrTarget, sKeys[i], {
            get: scrGetters[sKeys[i]],
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, sKeys[i]);
        }
      }

      var wantOrientType = eff.screenH > eff.screenW ? "portrait-primary" : "landscape-primary";
      var wantOrientAngle = 0;
      var orientProto = W.ScreenOrientation && W.ScreenOrientation.prototype;
      var orientInst = W.screen && W.screen.orientation;
      var orientTargets = [];
      if (orientProto) orientTargets.push(orientProto);
      if (orientInst && orientInst !== orientProto) orientTargets.push(orientInst);
      for (var oi = 0; oi < orientTargets.length; oi++) {
        var ot = orientTargets[oi];
        if (ot === orientInst && orientProto) {
          try {
            var ownT = Obj.getOwnPropertyDescriptor(ot, "type");
            var ownA = Obj.getOwnPropertyDescriptor(ot, "angle");
            if (!ownT && !ownA) continue;
          } catch (e) {}
        }
        defineProp(W, ot, "type", {
          get: function () { return wantOrientType; },
          enumerable: true,
          configurable: true
        }, origToString, nativeBody, "type");
        defineProp(W, ot, "angle", {
          get: function () { return wantOrientAngle; },
          enumerable: true,
          configurable: true
        }, origToString, nativeBody, "angle");
      }

      var fallbackVpW = eff.mobile
        ? eff.screenW
        : Math.min(eff.availW || eff.screenW || 1280, 1280);
      var fallbackVpH = eff.mobile
        ? Math.max(320, eff.screenH - 96)
        : Math.min(eff.availH || eff.screenH || 800, 800);

      function isAnomalousViewport(rawW, rawH) {
        if (typeof rawW !== "number" || typeof rawH !== "number" || !isFinite(rawW) || !isFinite(rawH)) {
          return true;
        }
        if (rawW <= 0 || rawH <= 0) return true;
        if (eff.mobile && eff.screenW > 0 && rawW > eff.screenW * 1.3) return true;
        return false;
      }

      var winProto = (W.Window && W.Window.prototype) || W;

      function readWinMetricDesc(propName) {
        var d = null;
        try { d = Obj.getOwnPropertyDescriptor(W, propName); } catch (e) {}
        if (!d && winProto !== W) {
          try { d = Obj.getOwnPropertyDescriptor(winProto, propName); } catch (e2) {}
        }
        return d;
      }

      var origInnerWDesc = readWinMetricDesc("innerWidth");
      var origInnerHDesc = readWinMetricDesc("innerHeight");

      function readNativeMetric(desc) {
        if (!desc) return 0;
        try {
          if (typeof desc.get === "function") {
            return _sandboxCall.call(desc.get, W);
          }
          if ("value" in desc) {
            return Number(desc.value);
          }
        } catch (e) {}
        return 0;
      }

      var winGetters = {
        devicePixelRatio: function () { return eff.dpr; },
        outerWidth: function () { return eff.screenW; },
        outerHeight: function () { return eff.availH; },
        screenX: function () { return 0; },
        screenY: function () { return 0; },
        screenLeft: function () { return 0; },
        screenTop: function () { return 0; }
      };
      if (origInnerWDesc || origInnerHDesc) {
        winGetters.innerWidth = function () {
          var rw = readNativeMetric(origInnerWDesc);
          var rh = readNativeMetric(origInnerHDesc);
          return isAnomalousViewport(rw, rh) ? fallbackVpW : rw;
        };
        winGetters.innerHeight = function () {
          var rw = readNativeMetric(origInnerWDesc);
          var rh = readNativeMetric(origInnerHDesc);
          return isAnomalousViewport(rw, rh) ? fallbackVpH : rh;
        };
      }
      var wKeys = Object.keys(winGetters);
      for (var j = 0; j < wKeys.length; j++) {
        defineProp(W, winProto, wKeys[j], {
          get: winGetters[wKeys[j]],
          enumerable: true,
          configurable: true
        }, origToString, nativeBody, wKeys[j]);
        if (winProto !== W) {
          try {
            var ownDesc = Obj.getOwnPropertyDescriptor(W, wKeys[j]);
            if (ownDesc && ownDesc.configurable) {
              defineProp(W, W, wKeys[j], {
                get: winGetters[wKeys[j]],
                enumerable: true,
                configurable: true
              }, origToString, nativeBody, wKeys[j]);
            }
          } catch (e) {}
        }
      }

      var elemProto = W.Element && W.Element.prototype;
      if (elemProto) {
        var origCwDesc = null;
        var origChDesc = null;
        try { origCwDesc = Obj.getOwnPropertyDescriptor(elemProto, "clientWidth"); } catch (e) {}
        try { origChDesc = Obj.getOwnPropertyDescriptor(elemProto, "clientHeight"); } catch (e) {}
        if (origCwDesc && typeof origCwDesc.get === "function" && origChDesc && typeof origChDesc.get === "function") {
          var baseCwGet = origCwDesc.get;
          var baseChGet = origChDesc.get;
          function isDocElement(el) {
            if (!el) return false;
            try {
              var doc = W.document;
              if (!doc) return false;
              var docEl = doc.documentElement;
              if (docEl) {
                var rawEl = el.wrappedJSObject || el;
                var rawDocEl = docEl.wrappedJSObject || docEl;
                if (el === docEl || rawEl === rawDocEl || rawEl === docEl || el === rawDocEl) {
                  return true;
                }
              }
              if (el.nodeType === 1 && el.tagName === "HTML") {
                var p = el.parentNode;
                var rawP = p && (p.wrappedJSObject || p);
                var rawDoc = doc.wrappedJSObject || doc;
                if (p === doc || rawP === rawDoc) {
                  return true;
                }
              }
            } catch (e) {}
            return false;
          }
          defineProp(W, elemProto, "clientWidth", {
            get: function () {
              var rw = _sandboxCall.call(baseCwGet, this);
              if (isDocElement(this)) {
                var rh = _sandboxCall.call(baseChGet, this);
                if (isAnomalousViewport(rw, rh)) return fallbackVpW;
              }
              return rw;
            },
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "clientWidth");
          defineProp(W, elemProto, "clientHeight", {
            get: function () {
              var rh = _sandboxCall.call(baseChGet, this);
              if (isDocElement(this)) {
                var rw = _sandboxCall.call(baseCwGet, this);
                if (isAnomalousViewport(rw, rh)) return fallbackVpH;
              }
              return rh;
            },
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "clientHeight");
        }
      }

      var vvProto = W.VisualViewport && W.VisualViewport.prototype;
      var vvInst = W.visualViewport;
      var vvTarget = vvProto || vvInst;
      if (vvTarget) {
        var origVvWDesc = null;
        var origVvHDesc = null;
        try { origVvWDesc = Obj.getOwnPropertyDescriptor(vvTarget, "width"); } catch (e) {}
        try { origVvHDesc = Obj.getOwnPropertyDescriptor(vvTarget, "height"); } catch (e) {}
        if (origVvWDesc && origVvHDesc && typeof origVvWDesc.get === "function" && typeof origVvHDesc.get === "function") {
          var baseVvWGet = origVvWDesc.get;
          var baseVvHGet = origVvHDesc.get;
          defineProp(W, vvTarget, "width", {
            get: function () {
              var rw = _sandboxCall.call(baseVvWGet, this);
              var rh = _sandboxCall.call(baseVvHGet, this);
              return isAnomalousViewport(rw, rh) ? fallbackVpW : rw;
            },
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "width");
          defineProp(W, vvTarget, "height", {
            get: function () {
              var rw = _sandboxCall.call(baseVvWGet, this);
              var rh = _sandboxCall.call(baseVvHGet, this);
              return isAnomalousViewport(rw, rh) ? fallbackVpH : rh;
            },
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "height");
        }
      }

      var origMatchMedia = W.matchMedia;
      if (typeof origMatchMedia === "function") {
        var ProxyCtor = (W && W.Proxy) || Proxy;
        var wrappedMatchMedia = function matchMedia(query) {
          var mql = _sandboxCall.call(origMatchMedia, W, query);
          var override = evaluateMediaQueryList(query, eff);
          if (override === null || !mql || typeof ProxyCtor !== "function") {
            return mql;
          }
          try {
            return new ProxyCtor(mql, makePageObj({
              get: exportFn(function (target, prop) {
                if (prop === "matches") return override;
                var val = target[prop];
                return typeof val === "function"
                  ? exportFn(function () { return safeApply(val, target, arguments); }, W)
                  : val;
              }, W)
            }, W, true));
          } catch (e) {
            return mql;
          }
        };
        defineProp(W, winProto, "matchMedia", {
          value: wrappedMatchMedia,
          writable: true,
          enumerable: true,
          configurable: true
        }, origToString, nativeBody, "matchMedia");
        if (winProto !== W) {
          defineProp(W, W, "matchMedia", {
            value: wrappedMatchMedia,
            writable: true,
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "matchMedia");
        }
      }
    }

    function patchWebGL(W, eff, origToString, nativeBody) {
      var ctors = [W.WebGLRenderingContext, W.WebGL2RenderingContext];
      for (var i = 0; i < ctors.length; i++) {
        var Ctor = ctors[i];
        if (!Ctor || !Ctor.prototype) continue;
        var proto = Ctor.prototype;
        var origGetParam = proto.getParameter;
        if (typeof origGetParam === "function") {
          (function (baseFn) {
            defineProp(W, proto, "getParameter", {
              value: function getParameter(pname) {
                if (pname === 0x1F00) return "Mozilla";
                if (pname === 0x1F01) return eff.glRenderer;
                if (pname === 0x9245) return eff.glVendor;
                if (pname === 0x9246) return eff.glRenderer;
                return safeApply(baseFn, this, arguments);
              },
              writable: true,
              enumerable: true,
              configurable: true
            }, origToString, nativeBody, "getParameter");
          })(origGetParam);
        }
        var origGetExt = proto.getExtension;
        if (typeof origGetExt === "function") {
          (function (baseExt) {
            defineProp(W, proto, "getExtension", {
              value: function getExtension(name) {
                var res = safeApply(baseExt, this, arguments);
                if (!res && name === "WEBGL_debug_renderer_info") {
                  return makePageObj({
                    UNMASKED_VENDOR_WEBGL: 0x9245,
                    UNMASKED_RENDERER_WEBGL: 0x9246
                  }, W, false);
                }
                return res;
              },
              writable: true,
              enumerable: true,
              configurable: true
            }, origToString, nativeBody, "getExtension");
          })(origGetExt);
        }
      }
    }

    function mulberry32(seed) {
      var a = seed >>> 0;
      return function () {
        a |= 0;
        a = (a + 0x6d2b79f5) | 0;
        var t = Math.imul(a ^ (a >>> 15), 1 | a);
        t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
        return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
      };
    }

    function applyDeterministicImageNoise(data, w, h, seed) {
      if (!data || !data.length || w <= 0 || h <= 0 || !seed) return false;
      var rng = mulberry32((seed ^ ((w & 0xffff) << 16) ^ (h & 0xffff)) >>> 0);
      var totalPixels = Math.floor(data.length / 4);
      if (totalPixels <= 0) return false;

      var modified = false;
      var samples = Math.min(8, totalPixels);
      for (var s = 0; s < samples; s++) {
        var idx = Math.floor(rng() * totalPixels) * 4;
        var alpha = data[idx + 3];
        if (alpha === 0 && data[idx] === 0 && data[idx + 1] === 0 && data[idx + 2] === 0) {
          continue;
        }
        var ch = Math.floor(rng() * 3);
        var delta = rng() < 0.5 ? -1 : 1;
        var v = data[idx + ch] + delta;
        if (v < 0) v = 1;
        if (v > 255) v = 254;
        data[idx + ch] = v;
        modified = true;
      }
      if (!modified) {
        var fbIdx = Math.floor(rng() * totalPixels) * 4;
        var fbCh = Math.floor(rng() * 3);
        var cur = data[fbIdx + fbCh];
        data[fbIdx + fbCh] = cur < 255 ? cur + 1 : 254;
      }
      return true;
    }

    function patchCanvas(W, eff, origToString, nativeBody) {
      var seed = eff.canvasSeed;
      if (!seed) return;

      var ctxProto = W.CanvasRenderingContext2D && W.CanvasRenderingContext2D.prototype;
      var origGetImageData = ctxProto && ctxProto.getImageData;
      if (ctxProto && typeof origGetImageData === "function") {
        defineProp(W, ctxProto, "getImageData", {
          value: function getImageData() {
            var imgData = safeApply(origGetImageData, this, arguments);
            try {
              if (imgData && imgData.data) {
                applyDeterministicImageNoise(imgData.data, imgData.width || 0, imgData.height || 0, seed);
              }
            } catch (e) {}
            return imgData;
          },
          writable: true,
          enumerable: true,
          configurable: true
        }, origToString, nativeBody, "getImageData");
      }

      function cloneCanvasWithNoise(srcCanvas) {
        if (!srcCanvas || !origGetImageData) return null;
        var w = srcCanvas.width | 0;
        var h = srcCanvas.height | 0;
        if (w <= 0 || h <= 0) return null;
        var origGetCtx = W.HTMLCanvasElement && W.HTMLCanvasElement.prototype && W.HTMLCanvasElement.prototype.getContext;
        var ctx = null;
        try {
          ctx = origGetCtx ? _sandboxCall.call(origGetCtx, srcCanvas, "2d") : srcCanvas.getContext("2d");
        } catch (e) {
          return null;
        }
        if (!ctx) return null;
        var imgData = null;
        try {
          imgData = _sandboxCall.call(origGetImageData, ctx, 0, 0, w, h);
        } catch (e) {
          return null;
        }
        if (!imgData || !imgData.data) return null;
        applyDeterministicImageNoise(imgData.data, w, h, seed);

        if (W.document && typeof W.document.createElement === "function") {
          try {
            var tmp = W.document.createElement("canvas");
            if (tmp) {
              tmp.width = w;
              tmp.height = h;
              var tCtx = origGetCtx ? _sandboxCall.call(origGetCtx, tmp, "2d") : tmp.getContext("2d");
              if (tCtx && typeof tCtx.putImageData === "function") {
                tCtx.putImageData(imgData, 0, 0);
                return tmp;
              }
            }
          } catch (e) {}
        }
        return null;
      }

      var htmlCanvasProto = W.HTMLCanvasElement && W.HTMLCanvasElement.prototype;
      if (htmlCanvasProto) {
        var origToDataURL = htmlCanvasProto.toDataURL;
        if (typeof origToDataURL === "function") {
          defineProp(W, htmlCanvasProto, "toDataURL", {
            value: function toDataURL() {
              var clone = cloneCanvasWithNoise(this);
              if (clone) {
                return safeApply(origToDataURL, clone, arguments);
              }
              return safeApply(origToDataURL, this, arguments);
            },
            writable: true,
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "toDataURL");
        }

        var origToBlob = htmlCanvasProto.toBlob;
        if (typeof origToBlob === "function") {
          defineProp(W, htmlCanvasProto, "toBlob", {
            value: function toBlob() {
              var clone = cloneCanvasWithNoise(this);
              if (clone) {
                return safeApply(origToBlob, clone, arguments);
              }
              return safeApply(origToBlob, this, arguments);
            },
            writable: true,
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "toBlob");
        }
      }

      var offProto = W.OffscreenCanvas && W.OffscreenCanvas.prototype;
      if (offProto) {
        var origConvertToBlob = offProto.convertToBlob;
        if (typeof origConvertToBlob === "function") {
          defineProp(W, offProto, "convertToBlob", {
            value: function convertToBlob() {
              try {
                var w = this.width | 0;
                var h = this.height | 0;
                if (w > 0 && h > 0 && origGetImageData) {
                  var ctx = this.getContext("2d");
                  if (ctx) {
                    var imgData = _sandboxCall.call(origGetImageData, ctx, 0, 0, w, h);
                    if (imgData && imgData.data) {
                      applyDeterministicImageNoise(imgData.data, w, h, seed);
                      var tmp = new W.OffscreenCanvas(w, h);
                      var tCtx = tmp.getContext("2d");
                      if (tCtx && typeof tCtx.putImageData === "function") {
                        tCtx.putImageData(imgData, 0, 0);
                        return safeApply(origConvertToBlob, tmp, arguments);
                      }
                    }
                  }
                }
              } catch (e) {}
              return safeApply(origConvertToBlob, this, arguments);
            },
            writable: true,
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "convertToBlob");
        }
      }
    }

    function applyDeterministicAudioNoise(arr, channelNum, seed) {
      if (!arr || !arr.length || !seed || processedAudioArrays.has(arr)) return;
      processedAudioArrays.add(arr);
      var rng = mulberry32((seed ^ ((channelNum + 1) * 0x9e3779b1)) >>> 0);
      var step = arr.length <= 256 ? 1 : 16;
      var hasNonZero = false;
      for (var k = 0; k < arr.length; k += step) {
        if (arr[k] !== 0) {
          hasNonZero = true;
          break;
        }
      }
      for (var i = 0; i < arr.length; i += step) {
        var delta = (rng() - 0.5) * 2e-6;
        if (!hasNonZero || arr[i] !== 0) {
          arr[i] = arr[i] + delta;
        }
      }
    }

    function patchAudio(W, eff, origToString, nativeBody) {
      var seed = eff.audioSeed;
      if (!seed) return;

      var abProto = W.AudioBuffer && W.AudioBuffer.prototype;
      if (abProto) {
        var origGetChannelData = abProto.getChannelData;
        if (typeof origGetChannelData === "function") {
          defineProp(W, abProto, "getChannelData", {
            value: function getChannelData(ch) {
              var arr = safeApply(origGetChannelData, this, arguments);
              applyDeterministicAudioNoise(arr, ch | 0, seed);
              return arr;
            },
            writable: true,
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "getChannelData");
        }

        var origCopyFromChannel = abProto.copyFromChannel;
        if (typeof origCopyFromChannel === "function") {
          defineProp(W, abProto, "copyFromChannel", {
            value: function copyFromChannel(dest, ch) {
              if (typeof origGetChannelData === "function") {
                try {
                  var src = _sandboxCall.call(origGetChannelData, this, ch | 0);
                  applyDeterministicAudioNoise(src, ch | 0, seed);
                } catch (e) {}
              }
              return safeApply(origCopyFromChannel, this, arguments);
            },
            writable: true,
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "copyFromChannel");
        }
      }

      var offCtxctors = [W.OfflineAudioContext, W.webkitOfflineAudioContext];
      for (var i = 0; i < offCtxctors.length; i++) {
        var Ctor = offCtxctors[i];
        if (!Ctor || !Ctor.prototype) continue;
        var origStartRendering = Ctor.prototype.startRendering;
        if (typeof origStartRendering === "function") {
          (function (baseStart, proto) {
            defineProp(W, proto, "startRendering", {
              value: function startRendering() {
                var p = safeApply(baseStart, this, arguments);
                if (p && typeof p.then === "function") {
                  return p.then(exportFn(function (buf) {
                    try {
                      if (buf && typeof buf.numberOfChannels === "number" && typeof buf.getChannelData === "function") {
                        for (var c = 0; c < buf.numberOfChannels; c++) {
                          var chData = buf.getChannelData(c);
                          applyDeterministicAudioNoise(chData, c, seed);
                        }
                      }
                    } catch (e) {}
                    return buf;
                  }, W));
                }
                return p;
              },
              writable: true,
              enumerable: true,
              configurable: true
            }, origToString, nativeBody, "startRendering");
          })(origStartRendering, Ctor.prototype);
        }
      }
    }

    function patchTimezone(W, eff, origToString, nativeBody, nativeOffsetAtMs) {
      var targetTz = eff.timezone;
      if (!targetTz) return;

      var OrigDate = W.Date;
      var OrigDTF = W.Intl && W.Intl.DateTimeFormat;
      var ProxyCtor = W.Proxy;
      if (!OrigDate || typeof ProxyCtor !== "function") return;

      var partsFmt = null;
      var shortOffsetFmt = null;
      var longTzFmt = null;
      var localeStrFmt = null;
      var localeDateFmt = null;
      var localeTimeFmt = null;
      if (typeof OrigDTF === "function") {
        try {
          partsFmt = new OrigDTF("en-US", makePageObj({
            timeZone: targetTz,
            year: "numeric",
            month: "2-digit",
            day: "2-digit",
            hour: "2-digit",
            minute: "2-digit",
            second: "2-digit",
            hour12: false,
            hourCycle: "h23"
          }, W, false));
          if (typeof partsFmt.resolvedOptions === "function") {
            var resolvedTz = partsFmt.resolvedOptions().timeZone;
            var lowTarget = String(targetTz).toLowerCase();
            if (resolvedTz === "UTC" && lowTarget !== "utc" && lowTarget !== "etc/utc" && lowTarget !== "gmt") {
              partsFmt = null;
            }
          }
        } catch (e) {
          partsFmt = null;
        }
        try {
          shortOffsetFmt = new OrigDTF("en-US", makePageObj({
            timeZone: targetTz,
            timeZoneName: "shortOffset"
          }, W, false));
        } catch (e2) {
          shortOffsetFmt = null;
        }
        try {
          longTzFmt = new OrigDTF("en-US", makePageObj({
            timeZone: targetTz,
            timeZoneName: "long"
          }, W, false));
        } catch (e3) {
          longTzFmt = null;
        }
        try {
          localeStrFmt = new OrigDTF(eff.language || undefined, makePageObj({
            timeZone: targetTz,
            year: "numeric",
            month: "numeric",
            day: "numeric",
            hour: "numeric",
            minute: "2-digit",
            second: "2-digit"
          }, W, false));
          localeDateFmt = new OrigDTF(eff.language || undefined, makePageObj({
            timeZone: targetTz,
            year: "numeric",
            month: "numeric",
            day: "numeric"
          }, W, false));
          localeTimeFmt = new OrigDTF(eff.language || undefined, makePageObj({
            timeZone: targetTz,
            hour: "numeric",
            minute: "2-digit",
            second: "2-digit"
          }, W, false));
        } catch (e4) {}
      }

      function getTargetOffsetMinutes(timestampMs) {
        if (typeof timestampMs !== "number" || !isFinite(timestampMs)) return NaN;
        if (partsFmt && typeof partsFmt.formatToParts === "function") {
          try {
            var utcSecMs = Math.floor(timestampMs / 1000) * 1000;
            var parts = partsFmt.formatToParts(new OrigDate(utcSecMs));
            var y = 0, m = 1, d = 1, hh = 0, mm = 0, ss = 0;
            for (var i = 0; i < parts.length; i++) {
              var p = parts[i];
              if (p.type === "year") y = parseInt(p.value, 10);
              else if (p.type === "month") m = parseInt(p.value, 10);
              else if (p.type === "day") d = parseInt(p.value, 10);
              else if (p.type === "hour") hh = parseInt(p.value, 10) % 24;
              else if (p.type === "minute") mm = parseInt(p.value, 10);
              else if (p.type === "second") ss = parseInt(p.value, 10);
            }
            var wallMs = OrigDate.UTC(y, m - 1, d, hh, mm, ss);
            var off = Math.round((utcSecMs - wallMs) / 60000);
            return off === 0 ? 0 : off;
          } catch (e) {}
        }
        if (shortOffsetFmt && typeof shortOffsetFmt.formatToParts === "function") {
          try {
            var soParts = shortOffsetFmt.formatToParts(new OrigDate(timestampMs));
            for (var j = 0; j < soParts.length; j++) {
              if (soParts[j].type === "timeZoneName") {
                var val = String(soParts[j].value || "");
                var match = /^GMT([+-])(\d{1,2})(?::?(\d{2}))?$/.exec(val);
                if (match) {
                  var sign = match[1] === "+" ? -1 : 1;
                  var mins = parseInt(match[2], 10) * 60 + (match[3] ? parseInt(match[3], 10) : 0);
                  var parsedOff = sign * mins;
                  return parsedOff === 0 ? 0 : parsedOff;
                }
                if (val === "GMT" || val === "UTC") return 0;
              }
            }
          } catch (e2) {}
        }
        if (typeof eff.timezoneOffsetMin === "number" && isFinite(eff.timezoneOffsetMin)) {
          return eff.timezoneOffsetMin === 0 ? 0 : eff.timezoneOffsetMin;
        }
        return 0;
      }

      function toShiftedUtcDate(timestampMs) {
        var off = getTargetOffsetMinutes(timestampMs);
        if (!isFinite(off)) return null;
        return new OrigDate(timestampMs - off * 60000);
      }

      function resolveWallToUtcMs(y, m, d, hh, mm, ss, ms) {
        var wallMs = OrigDate.UTC(y, m, d, hh, mm, ss, ms);
        if (!isFinite(wallMs)) return NaN;
        var off1 = getTargetOffsetMinutes(wallMs);
        var est = wallMs + off1 * 60000;
        var off2 = getTargetOffsetMinutes(est);
        return wallMs + off2 * 60000;
      }

      var DAYS = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];
      var MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
      function pad2(n) { return n < 10 ? "0" + n : String(n); }
      function pad4(n) {
        if (n < 0) return "-" + String(-n).padStart(4, "0");
        var s = String(n);
        while (s.length < 4) s = "0" + s;
        return s;
      }

      function getLongTzName(ms) {
        if (longTzFmt && typeof longTzFmt.formatToParts === "function") {
          try {
            var parts = longTzFmt.formatToParts(new OrigDate(ms));
            for (var i = 0; i < parts.length; i++) {
              if (parts[i].type === "timeZoneName") return parts[i].value;
            }
          } catch (e) {}
        }
        return targetTz;
      }

      function formatGmtPart(offMin) {
        var sign = offMin <= 0 ? "+" : "-";
        var abs = Math.abs(offMin);
        var hh = Math.floor(abs / 60);
        var mm = abs % 60;
        return "GMT" + sign + pad2(hh) + pad2(mm);
      }

      function formatFullDateString(ms) {
        if (!isFinite(ms)) return "Invalid Date";
        var off = getTargetOffsetMinutes(ms);
        var s = new OrigDate(ms - off * 60000);
        return (
          DAYS[s.getUTCDay()] + " " +
          MONTHS[s.getUTCMonth()] + " " +
          pad2(s.getUTCDate()) + " " +
          pad4(s.getUTCFullYear()) + " " +
          pad2(s.getUTCHours()) + ":" +
          pad2(s.getUTCMinutes()) + ":" +
          pad2(s.getUTCSeconds()) + " " +
          formatGmtPart(off) + " (" + getLongTzName(ms) + ")"
        );
      }

      // 1. Wrap Intl.DateTimeFormat
      if (typeof OrigDTF === "function") {
        var dtfHandler = makePageObj({
          apply: exportFn(function (target, thisArg, args) {
            var ObjCtor = (W && W.Object) || Object;
            var loc = args.length > 0 && args[0] !== undefined ? args[0] : (eff.language || undefined);
            var opts = new ObjCtor();
            if (args.length > 1 && args[1] && typeof args[1] === "object") {
              try { ObjCtor.assign(opts, args[1]); } catch (e) {}
            }
            if (!opts.timeZone) opts.timeZone = targetTz;
            return new target(loc, opts);
          }, W),
          construct: exportFn(function (target, args, newTarget) {
            var ObjCtor = (W && W.Object) || Object;
            var loc = args.length > 0 && args[0] !== undefined ? args[0] : (eff.language || undefined);
            var opts = new ObjCtor();
            if (args.length > 1 && args[1] && typeof args[1] === "object") {
              try { ObjCtor.assign(opts, args[1]); } catch (e) {}
            }
            if (!opts.timeZone) opts.timeZone = targetTz;
            var ReflectObj = W.Reflect || Reflect;
            if (newTarget && newTarget !== proxiedDTF && newTarget !== target && ReflectObj && typeof ReflectObj.construct === "function") {
              return ReflectObj.construct(target, makePageArray([loc, opts], W), newTarget);
            }
            return new target(loc, opts);
          }, W)
        }, W, true);
        var proxiedDTF = new ProxyCtor(OrigDTF, dtfHandler);
        registerNativeTemplate(proxiedDTF, "DateTimeFormat", OrigDTF, origToString, nativeBody);
        defineProp(W, W.Intl, "DateTimeFormat", {
          value: proxiedDTF,
          isPageValue: true,
          writable: true,
          enumerable: false,
          configurable: true
        }, origToString, nativeBody, "DateTimeFormat");
      }

      // 2. Patch Date.prototype methods
      var dp = OrigDate.prototype;
      var origGetTime = dp.getTime;
      var origSetTime = dp.setTime;
      var origDateToString = dp.toString;
      var origToLocaleString = dp.toLocaleString;
      var origToLocaleDateString = dp.toLocaleDateString;
      var origToLocaleTimeString = dp.toLocaleTimeString;

      defineProp(W, dp, "getTimezoneOffset", {
        value: function getTimezoneOffset() {
          return getTargetOffsetMinutes(origGetTime.call(this));
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "getTimezoneOffset");

      var localGetters = {
        getFullYear: function () { var d = toShiftedUtcDate(origGetTime.call(this)); return d ? d.getUTCFullYear() : NaN; },
        getYear: function () { var d = toShiftedUtcDate(origGetTime.call(this)); return d ? d.getUTCFullYear() - 1900 : NaN; },
        getMonth: function () { var d = toShiftedUtcDate(origGetTime.call(this)); return d ? d.getUTCMonth() : NaN; },
        getDate: function () { var d = toShiftedUtcDate(origGetTime.call(this)); return d ? d.getUTCDate() : NaN; },
        getDay: function () { var d = toShiftedUtcDate(origGetTime.call(this)); return d ? d.getUTCDay() : NaN; },
        getHours: function () { var d = toShiftedUtcDate(origGetTime.call(this)); return d ? d.getUTCHours() : NaN; },
        getMinutes: function () { var d = toShiftedUtcDate(origGetTime.call(this)); return d ? d.getUTCMinutes() : NaN; },
        getSeconds: function () { var d = toShiftedUtcDate(origGetTime.call(this)); return d ? d.getUTCSeconds() : NaN; }
      };
      var lgKeys = Object.keys(localGetters);
      for (var i = 0; i < lgKeys.length; i++) {
        defineProp(W, dp, lgKeys[i], {
          value: localGetters[lgKeys[i]],
          writable: true,
          enumerable: false,
          configurable: true
        }, origToString, nativeBody, lgKeys[i]);
      }

      defineProp(W, dp, "setFullYear", {
        value: function setFullYear(y, m, d) {
          var t = origGetTime.call(this);
          var s = isFinite(t) ? toShiftedUtcDate(t) : new OrigDate(0);
          var yy = Number(y);
          var mm = arguments.length >= 2 ? Number(m) : (isFinite(t) ? s.getUTCMonth() : 0);
          var dd = arguments.length >= 3 ? Number(d) : (isFinite(t) ? s.getUTCDate() : 1);
          var hh = isFinite(t) ? s.getUTCHours() : 0;
          var mi = isFinite(t) ? s.getUTCMinutes() : 0;
          var ss = isFinite(t) ? s.getUTCSeconds() : 0;
          var ms = isFinite(t) ? s.getUTCMilliseconds() : 0;
          return origSetTime.call(this, resolveWallToUtcMs(yy, mm, dd, hh, mi, ss, ms));
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "setFullYear");

      defineProp(W, dp, "setMonth", {
        value: function setMonth(m, d) {
          var t = origGetTime.call(this);
          if (!isFinite(t)) return NaN;
          var s = toShiftedUtcDate(t);
          var dd = arguments.length >= 2 ? Number(d) : s.getUTCDate();
          return origSetTime.call(this, resolveWallToUtcMs(s.getUTCFullYear(), Number(m), dd, s.getUTCHours(), s.getUTCMinutes(), s.getUTCSeconds(), s.getUTCMilliseconds()));
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "setMonth");

      defineProp(W, dp, "setDate", {
        value: function setDate(d) {
          var t = origGetTime.call(this);
          if (!isFinite(t)) return NaN;
          var s = toShiftedUtcDate(t);
          return origSetTime.call(this, resolveWallToUtcMs(s.getUTCFullYear(), s.getUTCMonth(), Number(d), s.getUTCHours(), s.getUTCMinutes(), s.getUTCSeconds(), s.getUTCMilliseconds()));
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "setDate");

      defineProp(W, dp, "setHours", {
        value: function setHours(h, m, sVal, msVal) {
          var t = origGetTime.call(this);
          if (!isFinite(t)) return NaN;
          var s = toShiftedUtcDate(t);
          var hh = Number(h);
          var mm = arguments.length >= 2 ? Number(m) : s.getUTCMinutes();
          var ss = arguments.length >= 3 ? Number(sVal) : s.getUTCSeconds();
          var ms = arguments.length >= 4 ? Number(msVal) : s.getUTCMilliseconds();
          return origSetTime.call(this, resolveWallToUtcMs(s.getUTCFullYear(), s.getUTCMonth(), s.getUTCDate(), hh, mm, ss, ms));
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "setHours");

      defineProp(W, dp, "setMinutes", {
        value: function setMinutes(m, sVal, msVal) {
          var t = origGetTime.call(this);
          if (!isFinite(t)) return NaN;
          var s = toShiftedUtcDate(t);
          var mm = Number(m);
          var ss = arguments.length >= 2 ? Number(sVal) : s.getUTCSeconds();
          var ms = arguments.length >= 3 ? Number(msVal) : s.getUTCMilliseconds();
          return origSetTime.call(this, resolveWallToUtcMs(s.getUTCFullYear(), s.getUTCMonth(), s.getUTCDate(), s.getUTCHours(), mm, ss, ms));
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "setMinutes");

      defineProp(W, dp, "setSeconds", {
        value: function setSeconds(sVal, msVal) {
          var t = origGetTime.call(this);
          if (!isFinite(t)) return NaN;
          var s = toShiftedUtcDate(t);
          var ss = Number(sVal);
          var ms = arguments.length >= 2 ? Number(msVal) : s.getUTCMilliseconds();
          return origSetTime.call(this, resolveWallToUtcMs(s.getUTCFullYear(), s.getUTCMonth(), s.getUTCDate(), s.getUTCHours(), s.getUTCMinutes(), ss, ms));
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "setSeconds");

      defineProp(W, dp, "toString", {
        value: function toString() {
          return formatFullDateString(origGetTime.call(this));
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "toString");

      defineProp(W, dp, "toDateString", {
        value: function toDateString() {
          var t = origGetTime.call(this);
          if (!isFinite(t)) return "Invalid Date";
          var s = toShiftedUtcDate(t);
          return DAYS[s.getUTCDay()] + " " + MONTHS[s.getUTCMonth()] + " " + pad2(s.getUTCDate()) + " " + pad4(s.getUTCFullYear());
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "toDateString");

      defineProp(W, dp, "toTimeString", {
        value: function toTimeString() {
          var t = origGetTime.call(this);
          if (!isFinite(t)) return "Invalid Date";
          var off = getTargetOffsetMinutes(t);
          var s = new OrigDate(t - off * 60000);
          return pad2(s.getUTCHours()) + ":" + pad2(s.getUTCMinutes()) + ":" + pad2(s.getUTCSeconds()) + " " + formatGmtPart(off) + " (" + getLongTzName(t) + ")";
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "toTimeString");

      defineProp(W, dp, "toLocaleString", {
        value: function toLocaleString(loc, opts) {
          var t = origGetTime.call(this);
          if (!isFinite(t)) return "Invalid Date";
          if (arguments.length === 0 && localeStrFmt) {
            return localeStrFmt.format(this);
          }
          var ObjCtor = (W && W.Object) || Object;
          var l = loc !== undefined ? loc : (eff.language || undefined);
          var o = new ObjCtor();
          if (opts && typeof opts === "object") {
            try { ObjCtor.assign(o, opts); } catch (e) {}
          }
          if (!o.timeZone) o.timeZone = targetTz;
          return origToLocaleString.call(this, l, o);
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "toLocaleString");

      defineProp(W, dp, "toLocaleDateString", {
        value: function toLocaleDateString(loc, opts) {
          var t = origGetTime.call(this);
          if (!isFinite(t)) return "Invalid Date";
          if (arguments.length === 0 && localeDateFmt) {
            return localeDateFmt.format(this);
          }
          var ObjCtor = (W && W.Object) || Object;
          var l = loc !== undefined ? loc : (eff.language || undefined);
          var o = new ObjCtor();
          if (opts && typeof opts === "object") {
            try { ObjCtor.assign(o, opts); } catch (e) {}
          }
          if (!o.timeZone) o.timeZone = targetTz;
          return origToLocaleDateString.call(this, l, o);
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "toLocaleDateString");

      defineProp(W, dp, "toLocaleTimeString", {
        value: function toLocaleTimeString(loc, opts) {
          var t = origGetTime.call(this);
          if (!isFinite(t)) return "Invalid Date";
          if (arguments.length === 0 && localeTimeFmt) {
            return localeTimeFmt.format(this);
          }
          var ObjCtor = (W && W.Object) || Object;
          var l = loc !== undefined ? loc : (eff.language || undefined);
          var o = new ObjCtor();
          if (opts && typeof opts === "object") {
            try { ObjCtor.assign(o, opts); } catch (e) {}
          }
          if (!o.timeZone) o.timeZone = targetTz;
          return origToLocaleTimeString.call(this, l, o);
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "toLocaleTimeString");

      // 3. Wrap Date constructor via Proxy (preserves instanceof Date & static methods)
      function isExplicitUtcOrOffsetStr(str) {
        var trimmed = String(str).trim();
        if (/^\d{4}(-\d{2}(-\d{2})?)?$/.test(trimmed)) return true; // ISO date-only -> UTC per ES spec
        if (/(Z|GMT|UTC|[+-]\d{2}:?\d{2})$/i.test(trimmed)) return true;
        return false;
      }

      var dateHandler = makePageObj({
        apply: exportFn(function () {
          return formatFullDateString(OrigDate.now());
        }, W),
        construct: exportFn(function (target, args, newTarget) {
          var ReflectObj = W.Reflect || Reflect;
          var makeInst = function (cArgs) {
            if (newTarget && newTarget !== proxiedDate && newTarget !== target && ReflectObj && typeof ReflectObj.construct === "function") {
              return ReflectObj.construct(target, makePageArray(cArgs, W), newTarget);
            }
            if (cArgs.length === 0) return new target();
            return new target(cArgs[0]);
          };
          if (args.length === 0) {
            return makeInst([]);
          }
          if (args.length === 1) {
            var v = args[0];
            if (typeof v === "string" && !isExplicitUtcOrOffsetStr(v) && typeof nativeOffsetAtMs === "function") {
              var parsed = new target(v);
              var ms = origGetTime.call(parsed);
              if (isFinite(ms)) {
                var sysOffMin = nativeOffsetAtMs(ms);
                var wallMs = ms - sysOffMin * 60000;
                var off1 = getTargetOffsetMinutes(wallMs);
                var off2 = getTargetOffsetMinutes(wallMs + off1 * 60000);
                return makeInst([wallMs + off2 * 60000]);
              }
            }
            return makeInst([v]);
          }
          var y = Number(args[0]);
          if (y >= 0 && y <= 99) y += 1900;
          var m = Number(args[1]);
          var d = args.length > 2 ? Number(args[2]) : 1;
          var hh = args.length > 3 ? Number(args[3]) : 0;
          var mm = args.length > 4 ? Number(args[4]) : 0;
          var ss = args.length > 5 ? Number(args[5]) : 0;
          var ms2 = args.length > 6 ? Number(args[6]) : 0;
          return makeInst([resolveWallToUtcMs(y, m, d, hh, mm, ss, ms2)]);
        }, W)
      }, W, true);

      var origParse = OrigDate.parse;
      defineProp(W, OrigDate, "parse", {
        value: function parse(v) {
          var ms = origParse.call(OrigDate, v);
          if (typeof v === "string" && isFinite(ms) && !isExplicitUtcOrOffsetStr(v) && typeof nativeOffsetAtMs === "function") {
            var sysOffMin = nativeOffsetAtMs(ms);
            var wallMs = ms - sysOffMin * 60000;
            var off1 = getTargetOffsetMinutes(wallMs);
            var off2 = getTargetOffsetMinutes(wallMs + off1 * 60000);
            return wallMs + off2 * 60000;
          }
          return ms;
        },
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "parse");

      var proxiedDate = new ProxyCtor(OrigDate, dateHandler);
      registerNativeTemplate(proxiedDate, "Date", OrigDate, origToString, nativeBody);
      defineProp(W, W, "Date", {
        value: proxiedDate,
        isPageValue: true,
        writable: true,
        enumerable: false,
        configurable: true
      }, origToString, nativeBody, "Date");
    }

    function isPrivateIpOrMdns(addr) {
      if (!addr || typeof addr !== "string") return false;
      var low = addr.trim().toLowerCase();
      if (!low) return false;
      if (low.indexOf(".local") >= 0) return true;
      // IPv4 private / loopback / link-local / CGNAT / unspecified
      if (/^(?:127\.|10\.|192\.168\.|169\.254\.|0\.0\.0\.0$|172\.(?:1[6-9]|2\d|3[01])\.|100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.)/.test(low)) {
        return true;
      }
      // IPv6 loopback / link-local / ULA / unspecified
      if (/^(?:fe80:|fc[0-9a-f]{2}:|fd[0-9a-f]{2}:|::1$|::$)/.test(low)) {
        return true;
      }
      return false;
    }

    function isPrivateOrHostCandidate(cand) {
      if (!cand || typeof cand !== "string") return false;
      var low = cand.trim().toLowerCase();
      if (!low) return false;
      if (/\btyp\s+(host|srflx|prflx)\b/.test(low)) return true;

      // Parse SDP candidate: [a=]candidate:<foundation> <component> <proto> <priority> <ip> <port> typ <type> ...
      if (low.indexOf("candidate:") >= 0 || /\btyp\s+/.test(low)) {
        if (!/\btyp\s+relay\b/.test(low)) return true;
        var tokens = low.split(/\s+/);
        if (tokens.length >= 5) {
          return isPrivateIpOrMdns(tokens[4]);
        }
      }
      return isPrivateIpOrMdns(low);
    }

    function stripPrivateCandidatesFromSdp(sdp) {
      if (!sdp || typeof sdp !== "string") return sdp;
      var lines = sdp.split(/\r?\n/);
      var sep = sdp.indexOf("\r\n") >= 0 ? "\r\n" : "\n";
      var out = [];
      for (var i = 0; i < lines.length; i++) {
        var line = lines[i];
        if (line.indexOf("a=candidate:") === 0 && isPrivateOrHostCandidate(line)) {
          continue;
        }
        out.push(line);
      }
      return out.join(sep);
    }

    function buildSanitizedRtcConfig(rawCfg, W) {
      var ObjCtor = (W && W.Object) || Object;
      var out = new ObjCtor();
      if (rawCfg && typeof rawCfg === "object") {
        var keys = typeof ObjCtor.keys === "function" ? ObjCtor.keys(rawCfg) : Object.keys(rawCfg);
        for (var i = 0; i < keys.length; i++) {
          var k = keys[i];
          try {
            out[k] = rawCfg[k];
          } catch (e) {}
        }
      }
      out.iceTransportPolicy = "relay";
      return out;
    }

    function patchWebRTC(W, env, origToString, nativeBody) {
      var rawMode = env.webrtcMode || env.webrtc;
      var mode = rawMode ? String(rawMode).toLowerCase() : "off";
      if (mode !== "block" && mode !== "sanitize") return;

      var ProxyCtor = W.Proxy;
      var rtcNames = ["RTCPeerConnection", "webkitRTCPeerConnection", "mozRTCPeerConnection"];

      if (mode === "block") {
        for (var i = 0; i < rtcNames.length; i++) {
          var rName = rtcNames[i];
          var OrigRTC = W[rName];
          if (typeof OrigRTC !== "function" || typeof ProxyCtor !== "function") continue;
          var blockProxy = new ProxyCtor(OrigRTC, makePageObj({
            construct: exportFn(function () {
              if (typeof W.DOMException === "function") {
                throw new W.DOMException("RTCPeerConnection is disabled", "NotAllowedError");
              }
              throw new W.Error("RTCPeerConnection is disabled");
            }, W),
            apply: exportFn(function () {
              if (typeof W.DOMException === "function") {
                throw new W.DOMException("RTCPeerConnection is disabled", "NotAllowedError");
              }
              throw new W.Error("RTCPeerConnection is disabled");
            }, W)
          }, W, true));
          registerNativeTemplate(blockProxy, rName, OrigRTC, origToString, nativeBody);
          defineProp(W, W, rName, {
            value: blockProxy,
            isPageValue: true,
            writable: true,
            enumerable: false,
            configurable: true
          }, origToString, nativeBody, rName);
        }

        if (W.navigator && W.navigator.mediaDevices) {
          var mdProto = (W.MediaDevices && W.MediaDevices.prototype) || W.navigator.mediaDevices;
          var PromiseCtor = W.Promise || Promise;
          if (typeof mdProto.enumerateDevices === "function") {
            defineProp(W, mdProto, "enumerateDevices", {
              value: function enumerateDevices() {
                return PromiseCtor.resolve(makePageObj([], W, false));
              },
              writable: true,
              enumerable: true,
              configurable: true
            }, origToString, nativeBody, "enumerateDevices");
          }
          if (typeof mdProto.getUserMedia === "function") {
            defineProp(W, mdProto, "getUserMedia", {
              value: function getUserMedia() {
                var err = typeof W.DOMException === "function"
                  ? new W.DOMException("Permission denied", "NotAllowedError")
                  : new W.Error("Permission denied");
                return PromiseCtor.reject(err);
              },
              writable: true,
              enumerable: true,
              configurable: true
            }, origToString, nativeBody, "getUserMedia");
          }
          if (typeof mdProto.getDisplayMedia === "function") {
            defineProp(W, mdProto, "getDisplayMedia", {
              value: function getDisplayMedia() {
                var err = typeof W.DOMException === "function"
                  ? new W.DOMException("Permission denied", "NotAllowedError")
                  : new W.Error("Permission denied");
                return PromiseCtor.reject(err);
              },
              writable: true,
              enumerable: true,
              configurable: true
            }, origToString, nativeBody, "getDisplayMedia");
          }
        }
        return;
      }

      // mode === "sanitize"
      var BaseRTC = W.RTCPeerConnection || W.webkitRTCPeerConnection || W.mozRTCPeerConnection;
      if (BaseRTC && BaseRTC.prototype) {
        var proto = BaseRTC.prototype;
        var Obj = W.Object || Object;

        var origAddEvt = proto.addEventListener;
        var origRemEvt = proto.removeEventListener;
        if (typeof origAddEvt === "function") {
          defineProp(W, proto, "addEventListener", {
            value: function addEventListener(type, listener, opts) {
              if (type === "icecandidate" && typeof listener === "function") {
                var wrapped = rtcListenerWrappers.get(listener);
                if (!wrapped) {
                  wrapped = exportFn(function (ev) {
                    if (ev && ev.candidate && ev.candidate.candidate && isPrivateOrHostCandidate(ev.candidate.candidate)) {
                      return;
                    }
                    return _sandboxCall.call(listener, this, ev);
                  }, W);
                  rtcListenerWrappers.set(listener, wrapped);
                }
                return arguments.length >= 3
                  ? _sandboxCall.call(origAddEvt, this, type, wrapped, opts)
                  : _sandboxCall.call(origAddEvt, this, type, wrapped);
              }
              return safeApply(origAddEvt, this, arguments);
            },
            writable: true,
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "addEventListener");
        }
        if (typeof origRemEvt === "function") {
          defineProp(W, proto, "removeEventListener", {
            value: function removeEventListener(type, listener, opts) {
              if (type === "icecandidate" && typeof listener === "function" && rtcListenerWrappers.has(listener)) {
                return arguments.length >= 3
                  ? _sandboxCall.call(origRemEvt, this, type, rtcListenerWrappers.get(listener), opts)
                  : _sandboxCall.call(origRemEvt, this, type, rtcListenerWrappers.get(listener));
              }
              return safeApply(origRemEvt, this, arguments);
            },
            writable: true,
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "removeEventListener");
        }

        var onIceDesc = Obj.getOwnPropertyDescriptor(proto, "onicecandidate");
        if (onIceDesc && typeof onIceDesc.set === "function") {
          var origOnIceGet = onIceDesc.get;
          var origOnIceSet = onIceDesc.set;
          defineProp(W, proto, "onicecandidate", {
            get: function () {
              return origOnIceGet ? _sandboxCall.call(origOnIceGet, this) : null;
            },
            set: function (handler) {
              if (typeof handler === "function") {
                var wrapped = exportFn(function (ev) {
                  if (ev && ev.candidate && ev.candidate.candidate && isPrivateOrHostCandidate(ev.candidate.candidate)) {
                    return;
                  }
                  return _sandboxCall.call(handler, this, ev);
                }, W);
                return _sandboxCall.call(origOnIceSet, this, wrapped);
              }
              return _sandboxCall.call(origOnIceSet, this, handler);
            },
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "onicecandidate");
        }

        var sdpMethods = ["createOffer", "createAnswer"];
        for (var m = 0; m < sdpMethods.length; m++) {
          var mName = sdpMethods[m];
          var origSdpFn = proto[mName];
          if (typeof origSdpFn === "function") {
            (function (baseFn, fnName) {
              defineProp(W, proto, fnName, {
                value: function () {
                  var p = safeApply(baseFn, this, arguments);
                  if (p && typeof p.then === "function") {
                    return p.then(exportFn(function (desc) {
                      if (desc && typeof desc.sdp === "string") {
                        return makePageObj({
                          type: desc.type,
                          sdp: stripPrivateCandidatesFromSdp(desc.sdp)
                        }, W, false);
                      }
                      return desc;
                    }, W));
                  }
                  return p;
                },
                writable: true,
                enumerable: true,
                configurable: true
              }, origToString, nativeBody, fnName);
            })(origSdpFn, mName);
          }
        }

        var descProps = ["localDescription", "currentLocalDescription", "pendingLocalDescription"];
        for (var dpIdx = 0; dpIdx < descProps.length; dpIdx++) {
          var dProp = descProps[dpIdx];
          var dDesc = Obj.getOwnPropertyDescriptor(proto, dProp);
          if (dDesc && typeof dDesc.get === "function") {
            (function (origGet, propName) {
              defineProp(W, proto, propName, {
                get: function () {
                  var desc = _sandboxCall.call(origGet, this);
                  if (desc && typeof desc.sdp === "string") {
                    return makePageObj({
                      type: desc.type,
                      sdp: stripPrivateCandidatesFromSdp(desc.sdp)
                    }, W, false);
                  }
                  return desc;
                },
                enumerable: true,
                configurable: true
              }, origToString, nativeBody, propName);
            })(dDesc.get, dProp);
          }
        }

        var origSetConfig = proto.setConfiguration;
        if (typeof origSetConfig === "function") {
          defineProp(W, proto, "setConfiguration", {
            value: function setConfiguration(cfg) {
              return _sandboxCall.call(origSetConfig, this, buildSanitizedRtcConfig(cfg, W));
            },
            writable: true,
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "setConfiguration");
        }

        var origGetStats = proto.getStats;
        if (typeof origGetStats === "function") {
          defineProp(W, proto, "getStats", {
            value: function getStats() {
              var p = safeApply(origGetStats, this, arguments);
              if (p && typeof p.then === "function") {
                return p.then(exportFn(function (report) {
                  if (!report || typeof report.forEach !== "function") return report;
                  var MapCtor = W.Map || Map;
                  var filtered = new MapCtor();
                  report.forEach(exportFn(function (stat, id) {
                    if (stat && stat.type === "local-candidate") {
                      if (stat.candidateType !== "relay") return;
                      var addr = stat.address || stat.ip || "";
                      if (addr && isPrivateIpOrMdns(addr)) return;
                    }
                    filtered.set(id, stat);
                  }, W));
                  return filtered;
                }, W));
              }
              return p;
            },
            writable: true,
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "getStats");
        }
      }

      if (typeof ProxyCtor === "function") {
        for (var j = 0; j < rtcNames.length; j++) {
          var name = rtcNames[j];
          var Ctor = W[name];
          if (typeof Ctor !== "function") continue;
          (function (rName, BaseCtor) {
            var sanProxy = new ProxyCtor(BaseCtor, makePageObj({
              construct: exportFn(function (target, args, newTarget) {
                var sanCfg = buildSanitizedRtcConfig(args && args[0], W);
                var ReflectObj = W.Reflect || Reflect;
                if (newTarget && newTarget !== sanProxy && newTarget !== target && ReflectObj && typeof ReflectObj.construct === "function") {
                  var cArgs = makePageArray(args && args.length > 1 ? [sanCfg, args[1]] : [sanCfg], W);
                  return ReflectObj.construct(target, cArgs, newTarget);
                }
                return args && args.length > 1 ? new target(sanCfg, args[1]) : new target(sanCfg);
              }, W)
            }, W, true));
            registerNativeTemplate(sanProxy, rName, BaseCtor, origToString, nativeBody);
            defineProp(W, W, rName, {
              value: sanProxy,
              isPageValue: true,
              writable: true,
              enumerable: false,
              configurable: true
            }, origToString, nativeBody, rName);
          })(name, Ctor);
        }
      }
    }

    function patchIframeSyncHooks(win, W, env, origToString, nativeBody) {
      function patchChildFromElement(el) {
        if (!el) return;
        try {
          var tag = el.tagName ? String(el.tagName).toUpperCase() : "";
          if (tag === "IFRAME") {
            try {
              var cw = el.contentWindow;
              if (cw) patchWindow(cw, env);
            } catch (e) {}
          } else if (typeof el.querySelectorAll === "function") {
            var frames = el.querySelectorAll("iframe");
            for (var i = 0; i < frames.length; i++) {
              try {
                var fcw = frames[i].contentWindow;
                if (fcw) patchWindow(fcw, env);
              } catch (e2) {}
            }
          }
        } catch (e3) {}
      }

      var nodeProto = W.Node && W.Node.prototype;
      if (nodeProto) {
        var mutMethods = ["appendChild", "insertBefore", "replaceChild"];
        for (var i = 0; i < mutMethods.length; i++) {
          var mName = mutMethods[i];
          var origMut = nodeProto[mName];
          if (typeof origMut === "function") {
            (function (baseFn, fnName) {
              defineProp(W, nodeProto, fnName, {
                value: function () {
                  var res = safeApply(baseFn, this, arguments);
                  if (arguments.length > 0) patchChildFromElement(arguments[0]);
                  return res;
                },
                writable: true,
                enumerable: true,
                configurable: true
              }, origToString, nativeBody, fnName);
            })(origMut, mName);
          }
        }
      }

      var elemProto = W.Element && W.Element.prototype;
      if (elemProto) {
        var elemMutMethods = ["append", "prepend"];
        for (var em = 0; em < elemMutMethods.length; em++) {
          var emName = elemMutMethods[em];
          var origElemMut = elemProto[emName];
          if (typeof origElemMut === "function") {
            (function (baseFn, fnName) {
              defineProp(W, elemProto, fnName, {
                value: function () {
                  var res = safeApply(baseFn, this, arguments);
                  for (var a = 0; a < arguments.length; a++) {
                    patchChildFromElement(arguments[a]);
                  }
                  return res;
                },
                writable: true,
                enumerable: true,
                configurable: true
              }, origToString, nativeBody, fnName);
            })(origElemMut, emName);
          }
        }
      }

      var xwin = getXrayWin(win);
      var xIframeProto = null;
      try {
        xIframeProto = xwin && xwin.HTMLIFrameElement && xwin.HTMLIFrameElement.prototype;
      } catch (e) {}
      var iframeProto = W.HTMLIFrameElement && W.HTMLIFrameElement.prototype;
      if (iframeProto) {
        var Obj = (W && W.Object) || Object;
        var cwDesc = null;
        if (xIframeProto) {
          try {
            cwDesc = Object.getOwnPropertyDescriptor(xIframeProto, "contentWindow");
          } catch (e) {}
        }
        if (!cwDesc || typeof cwDesc.get !== "function") {
          cwDesc = Obj.getOwnPropertyDescriptor(iframeProto, "contentWindow");
        }
        if (cwDesc && typeof cwDesc.get === "function") {
          var origCwGet = cwDesc.get;
          defineProp(W, iframeProto, "contentWindow", {
            get: function () {
              var cw = _sandboxCall.call(origCwGet, this);
              if (cw) {
                try { patchWindow(cw, env); } catch (e) {}
              }
              return cw;
            },
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "contentWindow");
        }

        var cdDesc = null;
        if (xIframeProto) {
          try {
            cdDesc = Object.getOwnPropertyDescriptor(xIframeProto, "contentDocument");
          } catch (e) {}
        }
        if (!cdDesc || typeof cdDesc.get !== "function") {
          cdDesc = Obj.getOwnPropertyDescriptor(iframeProto, "contentDocument");
        }
        if (cdDesc && typeof cdDesc.get === "function") {
          var origCdGet = cdDesc.get;
          defineProp(W, iframeProto, "contentDocument", {
            get: function () {
              var cd = _sandboxCall.call(origCdGet, this);
              if (cd && cd.defaultView) {
                try { patchWindow(cd.defaultView, env); } catch (e) {}
              }
              return cd;
            },
            enumerable: true,
            configurable: true
          }, origToString, nativeBody, "contentDocument");
        }
      }
    }

    function patchWindow(win, env) {
      if (!win || !env || typeof env !== "object") return false;
      var W = getPageWin(win);
      if (!W) return false;
      try {
        if (!W.Object) return false;
      } catch (e) {
        return false;
      }
      if (isAlreadyPatchedAcrossSandboxes(win, W, env)) return false;
      patchedWindows.add(W);
      var xray = getXrayWin(win);
      if (xray) {
        try {
          xray.__veilFpStealthDone = true;
        } catch (e) {}
      }

      var origToString = (W.Function && W.Function.prototype && W.Function.prototype.toString) || Function.prototype.toString;
      var nativeBody = computeNativeBody(W, origToString);

      installToStringHook(W, origToString, nativeBody);

      var eff = resolveEffectiveSpec(W, env);

      // Capture native Date timezone offset BEFORE patching Date.prototype
      var nativeOffsetAtMs = null;
      if (env.isolated && eff.timezone && W.Date && typeof W.Date.prototype.getTimezoneOffset === "function") {
        var capturedOrigGTO = W.Date.prototype.getTimezoneOffset;
        var CapturedOrigDate = W.Date;
        nativeOffsetAtMs = function (ms) {
          return _sandboxCall.call(capturedOrigGTO, new CapturedOrigDate(ms));
        };
      }

      patchNavigator(W, env, eff, origToString, nativeBody);

      if (env.isolated) {
        patchScreenAndMetrics(W, eff, origToString, nativeBody);
        patchWebGL(W, eff, origToString, nativeBody);
        patchCanvas(W, eff, origToString, nativeBody);
        patchAudio(W, eff, origToString, nativeBody);
        if (eff.timezone) {
          patchTimezone(W, eff, origToString, nativeBody, nativeOffsetAtMs);
        }
      }

      patchWebRTC(W, env, origToString, nativeBody);
      patchIframeSyncHooks(win, W, env, origToString, nativeBody);

      return true;
    }

    return {
      patchWindow: patchWindow,
      isPrivateOrHostCandidate: isPrivateOrHostCandidate,
      stripPrivateCandidatesFromSdp: stripPrivateCandidatesFromSdp,
      evaluateMediaQueryList: evaluateMediaQueryList,
      applyDeterministicImageNoise: applyDeterministicImageNoise,
      applyDeterministicAudioNoise: applyDeterministicAudioNoise
    };
  }

  // Note: check Date(str) nativeOffsetAtMs integration cleanly
  if (typeof module !== "undefined" && module.exports) {
    module.exports = {
      isExemptHref: isExemptHref,
      decodeBase64UrlUtf8: decodeBase64UrlUtf8,
      decodeEnvFromUrl: decodeEnvFromUrl,
      loadEnvSync: loadEnvSync,
      createStealthEngine: createStealthEngine
    };
    return;
  }

  if (typeof globalThis !== "undefined" && globalThis.__VEIL_FP_TEST_HOOKS__) {
    globalThis.__VEIL_FP_TEST_HOOKS__.exports = {
      isExemptHref: isExemptHref,
      decodeBase64UrlUtf8: decodeBase64UrlUtf8,
      decodeEnvFromUrl: decodeEnvFromUrl,
      loadEnvSync: loadEnvSync,
      createStealthEngine: createStealthEngine
    };
    return;
  }

  var curWin = typeof window !== "undefined" ? window : null;
  var href = "";
  try {
    href = typeof location !== "undefined" && location && location.href ? String(location.href) : "";
  } catch (e) {}

  if (isExemptHref(href, curWin)) return;
  if (!curWin) return;

  var env = loadEnvSync(curWin);
  var rtcMode = env ? String(env.webrtcMode || env.webrtc || "off").toLowerCase() : "off";
  if (!env || (!env.isolated && !env.gpc && rtcMode !== "block" && rtcMode !== "sanitize")) {
    return;
  }

  var engine = createStealthEngine();
  engine.patchWindow(curWin, env);
})();
