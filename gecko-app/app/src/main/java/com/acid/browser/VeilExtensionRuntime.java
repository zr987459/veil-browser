package com.acid.browser;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Lightweight WebView Extension Runtime &amp; {@code chrome.*} / {@code browser.*} Polyfill Engine.
 *
 * <p>Provides Chrome Match Pattern matching, CSS/JS content script injection at
 * {@code document_start}/{@code document_end}/{@code document_idle}, isolated
 * {@code chrome.storage}, {@code chrome.i18n}, {@code chrome.runtime}, {@code chrome.tabs},
 * container-isolated {@code chrome.cookies}, and {@code https://veil-ext.local/<extId>/...}
 * local asset serving for extension Popups &amp; Options pages.
 */
public final class VeilExtensionRuntime {

    private static final String TAG = "VeilExtRuntime";
    public static final String JS_INTERFACE_NAME = "__veil_ext_host__";
    public static final String EXT_HOST = "veil-ext.local";

    public interface BrowserHost {
        TabSnapshot getActiveTabSnapshot();
        void openTabInContainer(String url, String containerId);
        void navigateActiveTab(String url);
        WebView getActiveWebView();
    }

    public static final class TabSnapshot {
        public final int id;
        public final String url;
        public final String title;
        public final String containerId;

        public TabSnapshot(int id, String url, String title, String containerId) {
            this.id = id;
            this.url = url != null ? url : "";
            this.title = title != null ? title : "";
            this.containerId = VeilContainerManager.normalizeContainerId(containerId);
        }
    }

    private static final ConcurrentHashMap<String, Pattern> PATTERN_CACHE =
        new ConcurrentHashMap<String, Pattern>();

    private final Context mContext;
    private final VeilExtensionManager mManager;
    private final Handler mMainHandler;
    private final String mSecretSeed;
    private BrowserHost mBrowserHost;

    static final class AsyncMessageWaiter {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<String>(null);

        void complete(String jsonPayload) {
            result.compareAndSet(null, jsonPayload);
            latch.countDown();
        }
    }

    private final Map<WebView, ExtNativeBridge> mPageBridges =
        Collections.synchronizedMap(new WeakHashMap<WebView, ExtNativeBridge>());
    private final Map<String, WeakReference<WebView>> mActivePopups =
        new ConcurrentHashMap<String, WeakReference<WebView>>();
    private final Map<String, Object> mStorageLocks = new ConcurrentHashMap<String, Object>();
    private final ConcurrentHashMap<String, AsyncMessageWaiter> mPendingMessageReplies =
        new ConcurrentHashMap<String, AsyncMessageWaiter>();
    private final AtomicInteger mMsgSeq = new AtomicInteger(1);

    public VeilExtensionRuntime(Context context, VeilExtensionManager manager) {
        mContext = context != null ? context.getApplicationContext() : null;
        mManager = manager;
        Handler h = null;
        try {
            Looper l = Looper.getMainLooper();
            if (l != null) h = new Handler(l);
        } catch (Throwable ignored) {}
        mMainHandler = h;
        mSecretSeed = newSecret();
    }

    public void setBrowserHost(BrowserHost host) {
        mBrowserHost = host;
    }

    public VeilExtensionManager getManager() {
        return mManager;
    }

    public String getActiveTabUrl() {
        TabSnapshot snap = getActiveTabSync();
        return snap != null ? snap.url : "";
    }

    private static String newSecret() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(32);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        return sb.toString();
    }

    public String secretFor(String extId) {
        return deriveExtSecret(mSecretSeed, extId);
    }

    public static String deriveExtSecret(String seed, String extId) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((seed != null ? seed : "").getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update((extId != null ? extId : "").getBytes(StandardCharsets.UTF_8));
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) sb.append(String.format(Locale.ROOT, "%02x", d[i] & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    // =========================================================================
    // 1. Standard Chrome Match Pattern Matcher (Pure Static Testable)
    // =========================================================================

    // Evaluates whether url matches a standard Chrome extension match pattern
    // (<all_urls>, *://*/*, https://*.example.com/*, http://host/path*).
    public static boolean matchesPattern(String pattern, String url) {
        if (pattern == null || url == null) return false;
        String p = pattern.trim();
        String u = url.trim();
        if (p.isEmpty() || u.isEmpty()) return false;

        URI uri;
        try {
            uri = URI.create(u);
        } catch (Exception e) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null) return false;
        scheme = scheme.toLowerCase(Locale.ROOT);

        if ("<all_urls>".equals(p)) {
            return "http".equals(scheme) || "https".equals(scheme)
                || "file".equals(scheme) || "ftp".equals(scheme);
        }

        int schemeIdx = p.indexOf("://");
        if (schemeIdx <= 0) return false;
        String pScheme = p.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
        String rest = p.substring(schemeIdx + 3);

        if ("*".equals(pScheme)) {
            if (!"http".equals(scheme) && !"https".equals(scheme)) return false;
        } else if (!pScheme.equals(scheme)) {
            return false;
        }

        int slashIdx = rest.indexOf('/');
        if (slashIdx < 0) return false;
        String pHost = rest.substring(0, slashIdx).toLowerCase(Locale.ROOT);
        String pPath = rest.substring(slashIdx); // starts with '/'

        String uHost = uri.getHost();
        if (uHost == null) {
            if (!"file".equals(scheme)) return false;
            uHost = "";
        }
        uHost = uHost.toLowerCase(Locale.ROOT);

        if ("file".equals(scheme)) {
            if (!pHost.isEmpty() && !"*".equals(pHost) && !pHost.equals(uHost)) {
                return false;
            }
        } else {
            if (uHost.isEmpty()) return false;
            if (!"*".equals(pHost)) {
                if (pHost.startsWith("*.")) {
                    String baseDomain = pHost.substring(2);
                    if (baseDomain.isEmpty()) return false;
                    if (!uHost.equals(baseDomain) && !uHost.endsWith("." + baseDomain)) {
                        return false;
                    }
                } else {
                    if (!uHost.equals(pHost)) return false;
                }
            }
        }

        String uPath = uri.getRawPath();
        if (uPath == null || uPath.isEmpty()) uPath = "/";
        String uQuery = uri.getRawQuery();
        String uFullPath = (uQuery != null && !uQuery.isEmpty()) ? (uPath + "?" + uQuery) : uPath;

        if ("/*".equals(pPath)) return true;

        Pattern compiled = PATTERN_CACHE.get(pPath);
        if (compiled == null) {
            StringBuilder regex = new StringBuilder("^");
            for (int i = 0; i < pPath.length(); i++) {
                char c = pPath.charAt(i);
                if (c == '*') {
                    regex.append(".*");
                } else if (c == '?') {
                    regex.append('.');
                } else if ("()+[]{}^$|\\.".indexOf(c) >= 0) {
                    regex.append('\\').append(c);
                } else {
                    regex.append(c);
                }
            }
            regex.append("$");
            compiled = Pattern.compile(regex.toString());
            PATTERN_CACHE.put(pPath, compiled);
        }
        return compiled.matcher(uFullPath).matches();
    }

    public static boolean matchesContentScript(VeilExtensionManager.ContentScriptRule rule, String url) {
        if (rule == null || url == null || url.isEmpty()) return false;
        for (String ex : rule.excludeMatches) {
            if (matchesPattern(ex, url)) return false;
        }
        for (String m : rule.matches) {
            if (matchesPattern(m, url)) return true;
        }
        return false;
    }

    // =========================================================================
    // 2. Page Content Script & CSS Injection
    // =========================================================================

    public boolean hasMatchingExtensions(String url, boolean isStealth) {
        if (mManager == null || url == null || isInternalBlockedUrl(url)
            || VeilContainerEnv.isSensitiveAuthUrl(url)) {
            return false;
        }
        for (VeilExtensionManager.ExtensionRecord rec : mManager.listExtensions()) {
            if (!rec.enabled) continue;
            if (isStealth && !rec.allowInStealth) continue;
            for (VeilExtensionManager.ContentScriptRule rule : rec.contentScripts) {
                if (matchesContentScript(rule, url)) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean shouldAttachBridgeForPage(String url, boolean isStealth) {
        return hasMatchingExtensions(url, isStealth);
    }

    public void syncPageBridge(WebView wv, String url, String containerId, boolean isStealth) {
        if (wv == null) return;
        if (!hasMatchingExtensions(url, isStealth)) {
            detachFromWebView(wv);
            return;
        }
        attachBridge(wv, containerId, false);
    }

    public void detachFromWebView(WebView wv) {
        if (wv == null) return;
        try {
            wv.removeJavascriptInterface(JS_INTERFACE_NAME);
        } catch (Exception ignored) {}
        synchronized (mPageBridges) {
            mPageBridges.remove(wv);
        }
    }

    public void injectMatchingExtensions(
        WebView wv,
        String url,
        String containerId,
        boolean isStealth,
        String runAt
    ) {
        if (wv == null) return;
        if (mManager == null || url == null || isInternalBlockedUrl(url)
            || VeilContainerEnv.isSensitiveAuthUrl(url)) {
            detachFromWebView(wv);
            return;
        }
        List<VeilExtensionManager.ExtensionRecord> records = mManager.listExtensions();
        boolean anyMatched = false;

        for (VeilExtensionManager.ExtensionRecord rec : records) {
            if (!rec.enabled) continue;
            if (isStealth && !rec.allowInStealth) continue;

            for (int rIdx = 0; rIdx < rec.contentScripts.size(); rIdx++) {
                VeilExtensionManager.ContentScriptRule rule = rec.contentScripts.get(rIdx);
                if (!matchesContentScript(rule, url)) continue;
                anyMatched = true;

                // Always inject CSS as early as possible (idempotent)
                if (!rule.css.isEmpty() && ("document_start".equals(runAt) || "document_idle".equals(runAt))) {
                    injectRuleCss(wv, rec, rule);
                }

                // Match runAt (document_idle also acts as catch-up for document_end/start if missed)
                boolean shouldRunJs = runAt.equals(rule.runAt)
                    || ("document_idle".equals(runAt) && !"document_idle".equals(rule.runAt));
                if (shouldRunJs && !rule.js.isEmpty()) {
                    attachBridge(wv, containerId, false);
                    injectRuleJs(wv, rec, rule, rIdx);
                }
            }
        }

        if (!anyMatched) {
            detachFromWebView(wv);
        }
    }

    private void injectRuleCss(WebView wv, VeilExtensionManager.ExtensionRecord rec, VeilExtensionManager.ContentScriptRule rule) {
        StringBuilder cssBuf = new StringBuilder();
        for (String rel : rule.css) {
            File f = mManager.resolveExtensionAssetFile(rec.id, rel);
            if (f != null && f.isFile()) {
                String content = AcidIo.readFileUtf8OrEmpty(f, 2 * 1024 * 1024);
                if (!content.isEmpty()) {
                    cssBuf.append(content).append('\n');
                }
            }
        }
        if (cssBuf.length() == 0) return;
        String js = "(function(){try{"
            + "var id='veil-ext-css-'+" + JSONObject.quote(rec.id) + ";"
            + "var s=document.getElementById(id);"
            + "if(!s){s=document.createElement('style');s.id=id;s.setAttribute('data-veil-ext',"
            + JSONObject.quote(rec.id) + ");(document.head||document.documentElement).appendChild(s);}"
            + "s.textContent=" + JSONObject.quote(cssBuf.toString()) + ";"
            + "}catch(e){}})();";
        try {
            wv.evaluateJavascript(js, null);
        } catch (Exception e) {
            Log.w(TAG, "Failed to inject CSS for " + rec.id, e);
        }
    }

    private void injectRuleJs(
        WebView wv,
        VeilExtensionManager.ExtensionRecord rec,
        VeilExtensionManager.ContentScriptRule rule,
        int ruleIdx
    ) {
        StringBuilder body = new StringBuilder();
        for (String rel : rule.js) {
            File f = mManager.resolveExtensionAssetFile(rec.id, rel);
            if (f != null && f.isFile()) {
                String code = AcidIo.readFileUtf8OrEmpty(f, 4 * 1024 * 1024);
                if (!code.isEmpty()) {
                    body.append("\n// ").append(rel).append('\n').append(code).append(";\n");
                }
            }
        }
        if (body.length() == 0) return;

        String guardKey = rec.id + ":" + ruleIdx + ":" + rule.runAt;
        String chromeSetup = buildChromePolyfillJs(rec, false);
        String wrapped = "(function(){try{"
            + "window.__veilExtRan=window.__veilExtRan||{};"
            + "if(window.__veilExtRan[" + JSONObject.quote(guardKey) + "])return;"
            + "window.__veilExtRan[" + JSONObject.quote(guardKey) + "]=true;"
            + "var _vc=" + chromeSetup + ";"
            + "(function(chrome,browser){"
            + body.toString()
            + "\n})(_vc,_vc);"
            + "}catch(e){console.error('[VeilExt:" + rec.id + "]',e);}})();";
        try {
            wv.evaluateJavascript(wrapped, null);
        } catch (Exception e) {
            Log.w(TAG, "Failed to inject JS for " + rec.id, e);
        }
    }

    private static boolean isInternalBlockedUrl(String url) {
        if (url == null || url.isEmpty()) return true;
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.startsWith("about:")
            || lower.startsWith("data:")
            || lower.startsWith("javascript:")
            || lower.startsWith("acid:")
            || lower.contains("://" + EXT_HOST);
    }

    // =========================================================================
    // 3. Popup & Options Page WebView Support + veil-ext.local Intercept
    // =========================================================================

    public void attachPopupWebView(WebView popupWv, String extId, String containerId) {
        if (popupWv == null || extId == null) return;
        mActivePopups.put(extId, new WeakReference<WebView>(popupWv));
        attachBridge(popupWv, containerId, true);
    }

    public void detachPopupWebView(String extId, WebView popupWv) {
        if (extId != null) {
            WeakReference<WebView> ref = mActivePopups.get(extId);
            if (ref != null && (popupWv == null || ref.get() == popupWv)) {
                mActivePopups.remove(extId);
            }
        }
        if (popupWv != null) {
            detachFromWebView(popupWv);
        }
    }

    public void injectPopupPolyfill(WebView popupWv, VeilExtensionManager.ExtensionRecord rec) {
        if (popupWv == null || rec == null) return;
        String polyfill = buildChromePolyfillJs(rec, true);
        String js = "(function(){try{"
            + "var _vc=" + polyfill + ";"
            + "window.chrome=_vc;window.browser=_vc;"
            + "}catch(e){console.error('[VeilExtPopupPolyfill]',e);}})();";
        try {
            popupWv.evaluateJavascript(js, null);
        } catch (Exception e) {
            Log.w(TAG, "Failed to inject popup polyfill", e);
        }
    }

    public WebResourceResponse interceptExtensionRequest(Uri uri) {
        if (uri == null || mManager == null) return null;
        if (!EXT_HOST.equalsIgnoreCase(uri.getHost())) return null;
        String path = uri.getPath();
        if (path == null || path.length() < 2) return build404Response();

        String clean = path.startsWith("/") ? path.substring(1) : path;
        int slash = clean.indexOf('/');
        if (slash <= 0) return build404Response();
        String extId = clean.substring(0, slash);
        String relPath = clean.substring(slash + 1);
        if (relPath.isEmpty()) relPath = "index.html";

        File asset = mManager.resolveExtensionAssetFile(extId, relPath);
        if (asset == null || !asset.isFile()) {
            return build404Response();
        }
        String mime = guessMimeType(relPath);
        String encoding = isTextMime(mime) ? "UTF-8" : null;
        try {
            InputStream is = new FileInputStream(asset);
            return new WebResourceResponse(mime, encoding, is);
        } catch (Exception e) {
            return build404Response();
        }
    }

    private static WebResourceResponse build404Response() {
        return new WebResourceResponse(
            "text/plain",
            "UTF-8",
            404,
            "Not Found",
            Collections.<String, String>emptyMap(),
            new ByteArrayInputStream(new byte[0])
        );
    }

    public static String guessMimeType(String path) {
        String lower = path != null ? path.toLowerCase(Locale.ROOT) : "";
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".ico")) return "image/x-icon";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".woff")) return "font/woff";
        if (lower.endsWith(".ttf")) return "font/ttf";
        return "application/octet-stream";
    }

    private static boolean isTextMime(String mime) {
        return mime.startsWith("text/")
            || "application/javascript".equals(mime)
            || "application/json".equals(mime)
            || "image/svg+xml".equals(mime);
    }

    // =========================================================================
    // 4. chrome.* / browser.* JS Polyfill Builder
    // =========================================================================

    String buildChromePolyfillJs(VeilExtensionManager.ExtensionRecord rec, boolean isPopup) {
        String uiLang = AcidLocale.isEn() ? "en" : "zh-CN";
        JSONObject messagesJson = new JSONObject();
        try {
            for (Map.Entry<String, String> e : rec.localeMessages.entrySet()) {
                messagesJson.put(e.getKey(), e.getValue());
            }
        } catch (Exception ignored) {}

        String extIdQuoted = JSONObject.quote(rec.id);
        String secretQuoted = JSONObject.quote(secretFor(rec.id));
        String manifestJsonStr = rec.rawManifest != null ? rec.rawManifest.toString() : "{}";
        String baseUrlQuoted = JSONObject.quote("https://" + EXT_HOST + "/" + rec.id + "/");

        return "(function(){"
            + "var _id=" + extIdQuoted + ";"
            + "var _sec=" + secretQuoted + ";"
            + "var _base=" + baseUrlQuoted + ";"
            + "var _manifest=" + manifestJsonStr + ";"
            + "var _msgs=" + messagesJson.toString() + ";"
            + "var _lang=" + JSONObject.quote(uiLang) + ";"
            + "var _isPopup=" + (isPopup ? "true" : "false") + ";"
            + "var _msgListeners=[];"
            + "var _storageListeners=[];"
            + "function _call(act,args){"
            + "  try{var b=window['" + JS_INTERFACE_NAME + "'];if(!b)return null;"
            + "  var p=Object.assign({extId:_id,secret:_sec},args||{});"
            + "  var raw=b.call(act,JSON.stringify(p));"
            + "  return raw?JSON.parse(raw):null;"
            + "  }catch(e){return null;}"
            + "}"
            + "function _wrapAsync(res,cb,errMsg){"
            + "  if(errMsg){"
            + "    if(typeof cb==='function'){"
            + "      api.runtime.lastError={message:String(errMsg)};"
            + "      try{cb(undefined);}catch(e){}finally{api.runtime.lastError=null;}"
            + "      return Promise.resolve(undefined);"
            + "    }"
            + "    api.runtime.lastError=null;"
            + "    return Promise.reject(new Error(String(errMsg)));"
            + "  }"
            + "  api.runtime.lastError=null;"
            + "  if(typeof cb==='function'){try{cb(res);}catch(e){}}"
            + "  return Promise.resolve(res);"
            + "}"
            + "function _mkStorageArea(area){"
            + "  return {"
            + "    get:function(keys,cb){"
            + "      if(typeof keys==='function'){cb=keys;keys=null;}"
            + "      var res=_call('storageGet',{area:area,keys:keys});"
            + "      return _wrapAsync(res||{},cb);"
            + "    },"
            + "    set:function(items,cb){"
            + "      _call('storageSet',{area:area,items:items||{}});"
            + "      return _wrapAsync(undefined,cb);"
            + "    },"
            + "    remove:function(keys,cb){"
            + "      _call('storageRemove',{area:area,keys:keys});"
            + "      return _wrapAsync(undefined,cb);"
            + "    },"
            + "    clear:function(cb){"
            + "      _call('storageClear',{area:area});"
            + "      return _wrapAsync(undefined,cb);"
            + "    }"
            + "  };"
            + "}"
            + "window.__veilExtDispatch=window.__veilExtDispatch||{};"
            + "window.__veilExtReplies=window.__veilExtReplies||{};"
            + "window.__veilExtDispatch[_id]={"
            + "  onMessage:function(msg,sender){"
            + "    var reply=undefined;"
            + "    for(var i=0;i<_msgListeners.length;i++){"
            + "      try{var r=_msgListeners[i](msg,sender,function(resp){reply=resp;});"
            + "      if(r!==undefined&&reply===undefined)reply=r;}catch(e){}"
            + "    }"
            + "    return reply;"
            + "  },"
            + "  onMessageAsync:function(reqId,msg,sender){"
            + "    if(!_msgListeners.length)return JSON.stringify({status:'no_listener'});"
            + "    var settled=false,asyncWait=false,syncPayload=null;"
            + "    function finish(hasReply,val){"
            + "      if(settled)return;"
            + "      settled=true;"
            + "      var payload=JSON.stringify(hasReply?{status:'settled',hasReply:true,reply:val}:{status:'done',hasReply:false});"
            + "      if(syncPayload===null)syncPayload=payload;"
            + "      window.__veilExtReplies[reqId]=payload;"
            + "    }"
            + "    for(var i=0;i<_msgListeners.length;i++){"
            + "      try{"
            + "        var r=_msgListeners[i](msg,sender,function(resp){finish(true,resp);});"
            + "        if(settled)break;"
            + "        if(r&&typeof r.then==='function'){"
            + "          asyncWait=true;"
            + "          r.then(function(val){finish(val!==undefined,val);},function(){finish(false,undefined);});"
            + "        }else if(r===true){"
            + "          asyncWait=true;"
            + "        }"
            + "      }catch(e){}"
            + "    }"
            + "    if(settled){delete window.__veilExtReplies[reqId];return syncPayload;}"
            + "    if(!asyncWait){return JSON.stringify({status:'done',hasReply:false});}"
            + "    setTimeout(function(){if(!settled)finish(false,undefined);},1600);"
            + "    return JSON.stringify({status:'pending'});"
            + "  },"
            + "  onStorageChanged:function(changes,area){"
            + "    for(var i=0;i<_storageListeners.length;i++){"
            + "      try{_storageListeners[i](changes,area);}catch(e){}"
            + "    }"
            + "  }"
            + "};"
            + "var api={"
            + "  runtime:{"
            + "    id:_id,"
            + "    lastError:null,"
            + "    getManifest:function(){return _manifest;},"
            + "    getURL:function(p){p=String(p||'').replace(/^\\/+/,'');return _base+p;},"
            + "    getPlatformInfo:function(cb){"
            + "      return _wrapAsync({os:'android',arch:'arm',nacl_arch:'arm'},cb);"
            + "    },"
            + "    sendMessage:function(arg1,arg2,arg3){"
            + "      var msg=arg1,cb=typeof arg2==='function'?arg2:(typeof arg3==='function'?arg3:null);"
            + "      var r=_call('runtimeSendMessage',{message:msg,fromPopup:_isPopup});"
            + "      return _wrapAsync(r?r.reply:undefined,cb,r&&r.error?r.error:null);"
            + "    },"
            + "    onMessage:{"
            + "      addListener:function(fn){if(typeof fn==='function'&&_msgListeners.indexOf(fn)<0)_msgListeners.push(fn);},"
            + "      removeListener:function(fn){var i=_msgListeners.indexOf(fn);if(i>=0)_msgListeners.splice(i,1);},"
            + "      hasListener:function(fn){return _msgListeners.indexOf(fn)>=0;}"
            + "    }"
            + "  },"
            + "  storage:{"
            + "    local:_mkStorageArea('local'),"
            + "    sync:_mkStorageArea('sync'),"
            + "    onChanged:{"
            + "      addListener:function(fn){if(typeof fn==='function'&&_storageListeners.indexOf(fn)<0)_storageListeners.push(fn);},"
            + "      removeListener:function(fn){var i=_storageListeners.indexOf(fn);if(i>=0)_storageListeners.splice(i,1);}"
            + "    }"
            + "  },"
            + "  i18n:{"
            + "    getUILanguage:function(){return _lang;},"
            + "    getMessage:function(key,subs){"
            + "      if(key==='@@extension_id')return _id;"
            + "      if(key==='@@ui_locale')return _lang;"
            + "      if(key==='@@bidi_dir')return 'ltr';"
            + "      var v=_msgs[String(key||'').toLowerCase()];"
            + "      if(!v)return '';"
            + "      if(subs!==undefined){"
            + "        var arr=Array.isArray(subs)?subs:[subs];"
            + "        for(var i=0;i<arr.length;i++){v=v.split('$'+(i+1)).join(String(arr[i]));}"
            + "      }"
            + "      return v;"
            + "    }"
            + "  },"
            + "  tabs:{"
            + "    query:function(q,cb){"
            + "      if(typeof q==='function'){cb=q;q={};}"
            + "      var r=_call('tabsQuery',{query:q||{}});"
            + "      return _wrapAsync(Array.isArray(r)?r:[],cb);"
            + "    },"
            + "    get:function(tabId,cb){"
            + "      var r=_call('tabsGet',{tabId:tabId});"
            + "      return _wrapAsync(r||null,cb);"
            + "    },"
            + "    create:function(props,cb){"
            + "      var r=_call('tabsCreate',props||{});"
            + "      return _wrapAsync(r||{},cb);"
            + "    },"
            + "    update:function(tabId,props,cb){"
            + "      if(typeof tabId==='object'){cb=props;props=tabId;tabId=null;}"
            + "      var r=_call('tabsUpdate',Object.assign({tabId:tabId},props||{}));"
            + "      return _wrapAsync(r||{},cb);"
            + "    },"
            + "    sendMessage:function(tabId,msg,optOrCb,cb){"
            + "      var fn=typeof optOrCb==='function'?optOrCb:(typeof cb==='function'?cb:null);"
            + "      var r=_call('tabsSendMessage',{tabId:tabId,message:msg});"
            + "      return _wrapAsync(r?r.reply:undefined,fn,r&&r.error?r.error:null);"
            + "    }"
            + "  },"
            + "  windows:{"
            + "    WINDOW_ID_CURRENT:-2,"
            + "    getCurrent:function(getInfo,cb){"
            + "      if(typeof getInfo==='function'){cb=getInfo;getInfo={};}"
            + "      var populate=!!(getInfo&&getInfo.populate);"
            + "      var tabs=populate?_call('tabsQuery',{query:{}}):undefined;"
            + "      var win={id:1,focused:true,type:'normal',state:'normal',incognito:false};"
            + "      if(populate)win.tabs=Array.isArray(tabs)?tabs:[];"
            + "      return _wrapAsync(win,cb);"
            + "    }"
            + "  },"
            + "  cookies:{"
            + "    getAll:function(details,cb){"
            + "      if(typeof details==='function'){cb=details;details={};}"
            + "      var r=_call('cookiesGetAll',details||{});"
            + "      return _wrapAsync(Array.isArray(r)?r:[],cb);"
            + "    },"
            + "    get:function(details,cb){"
            + "      var r=_call('cookiesGet',details||{});"
            + "      return _wrapAsync(r&&r.cookie?r.cookie:null,cb);"
            + "    },"
            + "    set:function(details,cb){"
            + "      var r=_call('cookiesSet',details||{});"
            + "      return _wrapAsync(r&&r.cookie?r.cookie:null,cb);"
            + "    },"
            + "    remove:function(details,cb){"
            + "      var r=_call('cookiesRemove',details||{});"
            + "      return _wrapAsync(r||null,cb);"
            + "    }"
            + "  }"
            + "};"
            + "api.extension={getURL:api.runtime.getURL};"
            + "return api;"
            + "})()";
    }

    // =========================================================================
    // 5. Native Bridge & Storage / Container-Isolated Cookies Implementation
    // =========================================================================

    private void attachBridge(WebView wv, String containerId, boolean isPopup) {
        if (wv == null) return;
        if (!isPopup) {
            String curUrl = null;
            try { curUrl = wv.getUrl(); } catch (Exception ignored) {}
            if (VeilContainerEnv.isSensitiveAuthUrl(curUrl)) {
                detachFromWebView(wv);
                return;
            }
        }
        String normCid = VeilContainerManager.normalizeContainerId(containerId);
        synchronized (mPageBridges) {
            ExtNativeBridge existing = mPageBridges.get(wv);
            if (existing != null) {
                existing.setContainerId(normCid);
                return;
            }
            ExtNativeBridge bridge = new ExtNativeBridge(wv, normCid, isPopup);
            mPageBridges.put(wv, bridge);
            try {
                wv.addJavascriptInterface(bridge, JS_INTERFACE_NAME);
            } catch (Exception e) {
                Log.w(TAG, "Failed to attach VeilExtensionRuntime bridge", e);
            }
        }
    }

    private Object lockForStorage(String extId) {
        Object l = mStorageLocks.get(extId);
        if (l == null) {
            Object created = new Object();
            Object prev = mStorageLocks.putIfAbsent(extId, created);
            l = prev != null ? prev : created;
        }
        return l;
    }

    private JSONObject readStorageRoot(String extId) {
        File f = mManager != null ? mManager.getStorageFile(extId) : null;
        if (f == null || !f.isFile()) return new JSONObject();
        String raw = AcidIo.readFileUtf8OrEmpty(f, 4 * 1024 * 1024);
        if (raw.trim().isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void writeStorageRoot(String extId, JSONObject root) {
        File f = mManager != null ? mManager.getStorageFile(extId) : null;
        if (f == null) return;
        AcidIo.writeFileUtf8Safe(f, root.toString());
    }

    JSONObject handleStorageGet(String extId, String area, Object keysObj) {
        synchronized (lockForStorage(extId)) {
            JSONObject root = readStorageRoot(extId);
            JSONObject areaObj = root.optJSONObject(area);
            if (areaObj == null) areaObj = new JSONObject();
            JSONObject result = new JSONObject();
            try {
                if (keysObj == null || keysObj == JSONObject.NULL) {
                    Iterator<?> it = areaObj.keys();
                    while (it.hasNext()) {
                        String k = String.valueOf(it.next());
                        result.put(k, areaObj.opt(k));
                    }
                } else if (keysObj instanceof String) {
                    String k = (String) keysObj;
                    if (areaObj.has(k)) result.put(k, areaObj.opt(k));
                } else if (keysObj instanceof JSONArray) {
                    JSONArray arr = (JSONArray) keysObj;
                    for (int i = 0; i < arr.length(); i++) {
                        String k = arr.optString(i, "");
                        if (!k.isEmpty() && areaObj.has(k)) result.put(k, areaObj.opt(k));
                    }
                } else if (keysObj instanceof JSONObject) {
                    JSONObject defaults = (JSONObject) keysObj;
                    Iterator<?> it = defaults.keys();
                    while (it.hasNext()) {
                        String k = String.valueOf(it.next());
                        result.put(k, areaObj.has(k) ? areaObj.opt(k) : defaults.opt(k));
                    }
                }
            } catch (Exception ignored) {}
            return result;
        }
    }

    JSONObject handleStorageSet(String extId, String area, JSONObject items) {
        JSONObject changes = new JSONObject();
        if (items == null) return changes;
        synchronized (lockForStorage(extId)) {
            JSONObject root = readStorageRoot(extId);
            JSONObject areaObj = root.optJSONObject(area);
            if (areaObj == null) areaObj = new JSONObject();
            try {
                Iterator<?> it = items.keys();
                while (it.hasNext()) {
                    String k = String.valueOf(it.next());
                    Object newVal = items.opt(k);
                    Object oldVal = areaObj.has(k) ? areaObj.opt(k) : null;
                    areaObj.put(k, newVal);
                    JSONObject ch = new JSONObject();
                    if (oldVal != null) ch.put("oldValue", oldVal);
                    ch.put("newValue", newVal);
                    changes.put(k, ch);
                }
                root.put(area, areaObj);
                writeStorageRoot(extId, root);
            } catch (Exception ignored) {}
        }
        return changes;
    }

    JSONObject handleStorageRemove(String extId, String area, Object keysObj) {
        JSONObject changes = new JSONObject();
        synchronized (lockForStorage(extId)) {
            JSONObject root = readStorageRoot(extId);
            JSONObject areaObj = root.optJSONObject(area);
            if (areaObj == null) return changes;
            List<String> keys = new ArrayList<String>();
            if (keysObj instanceof String) {
                keys.add((String) keysObj);
            } else if (keysObj instanceof JSONArray) {
                JSONArray arr = (JSONArray) keysObj;
                for (int i = 0; i < arr.length(); i++) {
                    String k = arr.optString(i, "");
                    if (!k.isEmpty()) keys.add(k);
                }
            }
            try {
                for (String k : keys) {
                    if (areaObj.has(k)) {
                        JSONObject ch = new JSONObject();
                        ch.put("oldValue", areaObj.opt(k));
                        changes.put(k, ch);
                        areaObj.remove(k);
                    }
                }
                root.put(area, areaObj);
                writeStorageRoot(extId, root);
            } catch (Exception ignored) {}
        }
        return changes;
    }

    void handleStorageClear(String extId, String area) {
        synchronized (lockForStorage(extId)) {
            JSONObject root = readStorageRoot(extId);
            try {
                root.put(area, new JSONObject());
                writeStorageRoot(extId, root);
            } catch (Exception ignored) {}
        }
    }

    private void broadcastStorageChange(final String extId, final String area, final JSONObject changes) {
        if (changes == null || changes.length() == 0 || mMainHandler == null) return;
        final String js = "try{var d=window.__veilExtDispatch&&window.__veilExtDispatch["
            + JSONObject.quote(extId) + "];if(d&&d.onStorageChanged)d.onStorageChanged("
            + changes.toString() + "," + JSONObject.quote(area) + ");}catch(e){}";
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                WeakReference<WebView> popRef = mActivePopups.get(extId);
                WebView popWv = popRef != null ? popRef.get() : null;
                if (popWv != null) {
                    try { popWv.evaluateJavascript(js, null); } catch (Exception ignored) {}
                }
                WebView activeWv = mBrowserHost != null ? mBrowserHost.getActiveWebView() : null;
                if (activeWv != null) {
                    try { activeWv.evaluateJavascript(js, null); } catch (Exception ignored) {}
                }
            }
        });
    }

    private String resolveTargetUrlForCookies(JSONObject details) {
        String url = details.optString("url", "").trim();
        if (!url.isEmpty()) return url;
        String domain = details.optString("domain", "").trim();
        if (!domain.isEmpty()) {
            while (domain.startsWith(".")) domain = domain.substring(1);
            String path = details.optString("path", "/");
            if (!path.startsWith("/")) path = "/" + path;
            return "https://" + domain + path;
        }
        TabSnapshot snap = getActiveTabSync();
        return snap != null ? snap.url : "";
    }

    private JSONArray cookiesGetAll(String containerId, JSONObject details) {
        JSONArray arr = new JSONArray();
        String url = resolveTargetUrlForCookies(details);
        if (url.isEmpty()) return arr;
        CookieManager cm = VeilContainerManager.getCookieManagerForContainer(containerId);
        if (cm == null) return arr;
        String rawCookie = null;
        try {
            rawCookie = cm.getCookie(url);
        } catch (Throwable ignored) {}
        if (rawCookie == null || rawCookie.trim().isEmpty()) return arr;

        String filterName = details.optString("name", "");
        String host = "";
        try { host = URI.create(url).getHost(); } catch (Exception ignored) {}
        if (host == null) host = "";
        boolean isHttps = url.toLowerCase(Locale.ROOT).startsWith("https://");

        String[] pairs = rawCookie.split(";");
        for (String p : pairs) {
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            String name = p.substring(0, eq).trim();
            String val = p.substring(eq + 1).trim();
            if (!filterName.isEmpty() && !filterName.equals(name)) continue;
            try {
                JSONObject c = new JSONObject();
                c.put("name", name);
                c.put("value", val);
                c.put("domain", host);
                c.put("path", "/");
                c.put("secure", isHttps);
                c.put("httpOnly", false);
                c.put("storeId", containerId);
                arr.put(c);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    private JSONObject cookiesSet(String containerId, JSONObject details) {
        String url = resolveTargetUrlForCookies(details);
        String name = details.optString("name", "").trim();
        if (url.isEmpty() || name.isEmpty()) return null;
        String value = details.optString("value", "");
        String path = details.optString("path", "/");
        if (path.isEmpty()) path = "/";
        String domain = details.optString("domain", "").trim();
        boolean secure = details.optBoolean("secure", url.toLowerCase(Locale.ROOT).startsWith("https://"));
        boolean httpOnly = details.optBoolean("httpOnly", false);

        StringBuilder sb = new StringBuilder();
        sb.append(name).append('=').append(value).append("; Path=").append(path);
        if (!domain.isEmpty()) sb.append("; Domain=").append(domain);
        if (secure) sb.append("; Secure");
        if (httpOnly) sb.append("; HttpOnly");

        CookieManager cm = VeilContainerManager.getCookieManagerForContainer(containerId);
        if (cm == null) return null;
        try {
            cm.setCookie(url, sb.toString());
            cm.flush();
            JSONObject c = new JSONObject();
            c.put("name", name);
            c.put("value", value);
            c.put("domain", domain);
            c.put("path", path);
            c.put("secure", secure);
            c.put("httpOnly", httpOnly);
            c.put("storeId", containerId);
            return c;
        } catch (Throwable t) {
            return null;
        }
    }

    private JSONObject cookiesRemove(String containerId, JSONObject details) {
        String url = resolveTargetUrlForCookies(details);
        String name = details.optString("name", "").trim();
        if (url.isEmpty() || name.isEmpty()) return null;
        CookieManager cm = VeilContainerManager.getCookieManagerForContainer(containerId);
        if (cm == null) return null;
        try {
            cm.setCookie(url, name + "=; Path=/; Max-Age=0");
            cm.flush();
            JSONObject r = new JSONObject();
            r.put("url", url);
            r.put("name", name);
            r.put("storeId", containerId);
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    private TabSnapshot getActiveTabSync() {
        final BrowserHost host = mBrowserHost;
        if (host == null) return null;
        if (mMainHandler == null || Looper.myLooper() == Looper.getMainLooper()) {
            return host.getActiveTabSnapshot();
        }
        final TabSnapshot[] box = new TabSnapshot[1];
        final CountDownLatch latch = new CountDownLatch(1);
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    box[0] = host.getActiveTabSnapshot();
                } finally {
                    latch.countDown();
                }
            }
        });
        try { latch.await(1500, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        return box[0];
    }

    void registerPendingMessageWaiter(String reqId, AsyncMessageWaiter waiter) {
        if (reqId != null && waiter != null) {
            mPendingMessageReplies.put(reqId, waiter);
        }
    }

    boolean completePendingMessageReply(String reqId, JSONObject payload) {
        if (reqId == null || reqId.isEmpty()) return false;
        AsyncMessageWaiter waiter = mPendingMessageReplies.remove(reqId);
        if (waiter == null) return false;
        waiter.complete(payload != null ? payload.toString() : "{}");
        return true;
    }

    private static String unwrapEvaluateJsString(String raw) {
        if (raw == null || "null".equals(raw) || raw.isEmpty()) return null;
        try {
            if (raw.startsWith("\"")) {
                Object parsed = new JSONTokener(raw).nextValue();
                return parsed instanceof String ? (String) parsed : raw;
            }
            return raw;
        } catch (Exception e) {
            return null;
        }
    }

    private void scheduleAsyncReplyPoll(
        final WebView targetWv,
        final String reqId,
        final AsyncMessageWaiter waiter,
        final long deadlineMs,
        final long delayMs
    ) {
        if (waiter.latch.getCount() == 0 || mMainHandler == null) return;
        mMainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (waiter.latch.getCount() == 0) return;
                if (System.currentTimeMillis() >= deadlineMs) {
                    waiter.complete("{\"hasReply\":false}");
                    return;
                }
                try {
                    String pollJs = "(function(){try{var m=window.__veilExtReplies;if(!m)return null;"
                        + "var v=m[" + JSONObject.quote(reqId) + "];if(v===undefined)return null;"
                        + "delete m[" + JSONObject.quote(reqId) + "];return v;}catch(e){return null;}})()";
                    targetWv.evaluateJavascript(pollJs, new ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String value) {
                            if (waiter.latch.getCount() == 0) return;
                            String unwrapped = unwrapEvaluateJsString(value);
                            if (unwrapped != null && !unwrapped.isEmpty()) {
                                waiter.complete(unwrapped);
                            } else if (System.currentTimeMillis() >= deadlineMs) {
                                waiter.complete("{\"hasReply\":false}");
                            } else {
                                long nextDelay = Math.min(50L, delayMs + 10L);
                                scheduleAsyncReplyPoll(targetWv, reqId, waiter, deadlineMs, nextDelay);
                            }
                        }
                    });
                } catch (Throwable t) {
                    waiter.complete("{\"hasReply\":false}");
                }
            }
        }, delayMs);
    }

    private String dispatchJsMessageSync(final WebView targetWv, final String extId, final Object message, final boolean fromPopup) {
        if (targetWv == null || mMainHandler == null) {
            return "{\"error\":\"Could not establish connection. Receiving end does not exist.\"}";
        }
        final String reqId = "msg_" + mMsgSeq.getAndIncrement();
        final AsyncMessageWaiter waiter = new AsyncMessageWaiter();
        mPendingMessageReplies.put(reqId, waiter);
        final TabSnapshot snap = getActiveTabSync();

        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    String msgJson = JSONObject.wrap(message) != null ? String.valueOf(JSONObject.wrap(message)) : "null";
                    if (message instanceof String) msgJson = JSONObject.quote((String) message);
                    else if (message instanceof JSONObject || message instanceof JSONArray) msgJson = message.toString();

                    JSONObject senderObj = new JSONObject();
                    senderObj.put("id", extId);
                    senderObj.put("fromPopup", fromPopup);
                    if (!fromPopup && snap != null) {
                        JSONObject tabObj = new JSONObject();
                        tabObj.put("id", snap.id);
                        tabObj.put("url", snap.url);
                        tabObj.put("title", snap.title);
                        tabObj.put("active", true);
                        tabObj.put("windowId", 1);
                        senderObj.put("tab", tabObj);
                        senderObj.put("url", snap.url);
                    }
                    String senderJson = senderObj.toString();

                    String js = "(function(){try{var d=window.__veilExtDispatch&&window.__veilExtDispatch["
                        + JSONObject.quote(extId) + "];"
                        + "if(!d){return JSON.stringify({status:'no_listener'});}"
                        + "if(typeof d.onMessageAsync==='function'){return d.onMessageAsync("
                        + JSONObject.quote(reqId) + "," + msgJson + "," + senderJson + ");}"
                        + "if(typeof d.onMessage==='function'){var r=d.onMessage(" + msgJson + "," + senderJson + ");"
                        + "return JSON.stringify(r===undefined?{status:'done',hasReply:false}:{status:'settled',hasReply:true,reply:r});}"
                        + "return JSON.stringify({status:'no_listener'});}catch(e){return JSON.stringify({status:'done',hasReply:false});}})()";
                    targetWv.evaluateJavascript(js, new ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String value) {
                            String unwrapped = unwrapEvaluateJsString(value);
                            if (unwrapped == null || unwrapped.isEmpty()) {
                                waiter.complete("{\"noListener\":true}");
                                return;
                            }
                            try {
                                JSONObject obj = new JSONObject(unwrapped);
                                String status = obj.optString("status", "");
                                if ("pending".equals(status)) {
                                    scheduleAsyncReplyPoll(targetWv, reqId, waiter, System.currentTimeMillis() + 1700L, 15L);
                                } else if ("no_listener".equals(status)) {
                                    waiter.complete("{\"noListener\":true}");
                                } else {
                                    waiter.complete(obj.toString());
                                }
                            } catch (Exception e) {
                                waiter.complete("{\"hasReply\":false}");
                            }
                        }
                    });
                } catch (Throwable t) {
                    waiter.complete("{\"hasReply\":false}");
                }
            }
        });
        try {
            waiter.latch.await(1800, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        } finally {
            mPendingMessageReplies.remove(reqId);
        }
        String result = waiter.result.get();
        if (result == null || result.isEmpty()) {
            return "{\"hasReply\":false}";
        }
        try {
            JSONObject obj = new JSONObject(result);
            if (obj.optBoolean("noListener", false)) {
                return "{\"error\":\"Could not establish connection. Receiving end does not exist.\"}";
            }
            return result;
        } catch (Exception e) {
            return "{\"hasReply\":false}";
        }
    }

    private final class ExtNativeBridge {
        private final WeakReference<WebView> mWvRef;
        private volatile String mContainerId;
        private final boolean mIsPopup;

        ExtNativeBridge(WebView wv, String containerId, boolean isPopup) {
            mWvRef = new WeakReference<WebView>(wv);
            mContainerId = containerId;
            mIsPopup = isPopup;
        }

        void setContainerId(String cid) {
            mContainerId = cid;
        }

        @JavascriptInterface
        public String call(String action, String jsonArgs) {
            if (action == null) return "";
            try {
                JSONObject args = jsonArgs != null && !jsonArgs.isEmpty()
                    ? new JSONObject(jsonArgs)
                    : new JSONObject();
                final String extId = args.optString("extId", "");
                String secret = args.optString("secret", "");
                if (extId.isEmpty() || !secretFor(extId).equals(secret)) {
                    Log.w(TAG, "Rejected extension bridge call '" + action + "' for " + extId);
                    return "";
                }

                if ("storageGet".equals(action)) {
                    String area = "sync".equals(args.optString("area")) ? "sync" : "local";
                    return handleStorageGet(extId, area, args.opt("keys")).toString();
                }
                if ("storageSet".equals(action)) {
                    String area = "sync".equals(args.optString("area")) ? "sync" : "local";
                    JSONObject ch = handleStorageSet(extId, area, args.optJSONObject("items"));
                    broadcastStorageChange(extId, area, ch);
                    return "{}";
                }
                if ("storageRemove".equals(action)) {
                    String area = "sync".equals(args.optString("area")) ? "sync" : "local";
                    JSONObject ch = handleStorageRemove(extId, area, args.opt("keys"));
                    broadcastStorageChange(extId, area, ch);
                    return "{}";
                }
                if ("storageClear".equals(action)) {
                    String area = "sync".equals(args.optString("area")) ? "sync" : "local";
                    handleStorageClear(extId, area);
                    return "{}";
                }

                if ("tabsQuery".equals(action)) {
                    TabSnapshot snap = getActiveTabSync();
                    JSONArray arr = new JSONArray();
                    if (snap != null) {
                        JSONObject t = new JSONObject();
                        t.put("id", snap.id);
                        t.put("url", snap.url);
                        t.put("title", snap.title);
                        t.put("active", true);
                        t.put("windowId", 1);
                        arr.put(t);
                    }
                    return arr.toString();
                }
                if ("tabsGet".equals(action)) {
                    TabSnapshot snap = getActiveTabSync();
                    if (snap != null) {
                        JSONObject t = new JSONObject();
                        t.put("id", snap.id);
                        t.put("url", snap.url);
                        t.put("title", snap.title);
                        t.put("active", true);
                        t.put("windowId", 1);
                        return t.toString();
                    }
                    return "null";
                }
                if ("messageReply".equals(action)) {
                    String reqId = args.optString("reqId", "");
                    if (!reqId.isEmpty()) {
                        completePendingMessageReply(reqId, args);
                    }
                    return "{}";
                }
                if ("tabsCreate".equals(action)) {
                    final String url = args.optString("url", "").trim();
                    final String targetCid = mContainerId;
                    if (!url.isEmpty() && (url.startsWith("http://") || url.startsWith("https://"))
                        && mBrowserHost != null && mMainHandler != null) {
                        mMainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                mBrowserHost.openTabInContainer(url, targetCid);
                            }
                        });
                    }
                    JSONObject r = new JSONObject();
                    r.put("url", url);
                    return r.toString();
                }
                if ("tabsUpdate".equals(action)) {
                    final String url = args.optString("url", "").trim();
                    if (!url.isEmpty() && (url.startsWith("http://") || url.startsWith("https://"))
                        && mBrowserHost != null && mMainHandler != null) {
                        mMainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                mBrowserHost.navigateActiveTab(url);
                            }
                        });
                    }
                    JSONObject r = new JSONObject();
                    r.put("url", url);
                    return r.toString();
                }
                if ("tabsSendMessage".equals(action)) {
                    WebView activeWv = mBrowserHost != null ? mBrowserHost.getActiveWebView() : null;
                    String res = dispatchJsMessageSync(activeWv, extId, args.opt("message"), true);
                    return res != null ? res : "{}";
                }
                if ("runtimeSendMessage".equals(action)) {
                    boolean fromPopup = args.optBoolean("fromPopup", mIsPopup);
                    WebView target = null;
                    if (fromPopup) {
                        target = mBrowserHost != null ? mBrowserHost.getActiveWebView() : null;
                    } else {
                        WeakReference<WebView> ref = mActivePopups.get(extId);
                        target = ref != null ? ref.get() : null;
                    }
                    String res = dispatchJsMessageSync(target, extId, args.opt("message"), fromPopup);
                    return res != null ? res : "{}";
                }

                if ("cookiesGetAll".equals(action)) {
                    return cookiesGetAll(mContainerId, args).toString();
                }
                if ("cookiesGet".equals(action)) {
                    JSONArray all = cookiesGetAll(mContainerId, args);
                    JSONObject res = new JSONObject();
                    res.put("cookie", all.length() > 0 ? all.optJSONObject(0) : JSONObject.NULL);
                    return res.toString();
                }
                if ("cookiesSet".equals(action)) {
                    JSONObject c = cookiesSet(mContainerId, args);
                    JSONObject res = new JSONObject();
                    res.put("cookie", c != null ? c : JSONObject.NULL);
                    return res.toString();
                }
                if ("cookiesRemove".equals(action)) {
                    JSONObject r = cookiesRemove(mContainerId, args);
                    return r != null ? r.toString() : "null";
                }
            } catch (Exception e) {
                Log.w(TAG, "Bridge call failed: " + action, e);
            }
            return "";
        }
    }
}
