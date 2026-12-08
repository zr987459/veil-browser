package com.acid.browser;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.ValueCallback;
import android.webkit.WebView;

import com.ziro.veil.gecko.VeilGeckoRuntime;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Synchronous thread-safe Web Automation Driver.
 * Provides Puppeteer/CDP-like atomic automation operations for LLM Agent Loops and HTTP control gateways.
 */
public class WebAutomationDriver {

    private static final String TAG = "WebAutomationDriver";

    public interface AutomationHost {
        BrowserController.TabSession getActiveTab();
        BrowserController.TabSession getTargetTab();
        boolean isTargetTabActive();
        AgentOverlayView getOverlayView();
        UserscriptManager getUserscriptManager();
        void loadUrl(String url);
        void emitLog(String log);
        boolean isSomEnabled();
        boolean isDesktopMode();
        default boolean isTargetDesktopMode() {
            BrowserController.TabSession t = getTargetTab();
            return t != null ? t.isDesktopMode : isDesktopMode();
        }
        int getBlockedDeepLinksCount();
        String getLastBlockedDeepLink();
        int getTriggeredDownloadsCount();
        String getLastTriggeredDownloadInfo();

        /** Normalises a user/LLM-supplied URL (adds https://, resolves acid:// aliases).
         *  Default keeps the raw value so existing test hosts stay valid. */
        default String normalizeUrl(String url) { return url; }

        /**
         * Attempts hardware-composited viewport capture on the UI thread via {@code PixelCopy}.
         * Default implementation yields {@code (null, null)} so test hosts and software-only
         * contexts fall back cleanly to {@link WebView#draw}.
         */
        default void captureHardwareViewportBitmapOnUiThread(
            BrowserController.TabSession targetTab,
            boolean calledOnMainLooper,
            WindowPixelCopyCapturer.BitmapCaptureCallback callback
        ) {
            if (callback != null) {
                callback.onCaptureComplete(null, null);
            }
        }

        default View getGeckoTouchView(BrowserController.TabSession targetTab) {
            return null;
        }

        default VeilGeckoRuntime getGeckoRuntime() {
            return null;
        }

        default void captureGeckoViewportBitmapOnUiThread(
            BrowserController.TabSession targetTab,
            WindowPixelCopyCapturer.BitmapCaptureCallback callback
        ) {
            if (callback != null) {
                callback.onCaptureComplete(null, null);
            }
        }

        default void performTabNavigation(BrowserController.TabSession targetTab, String url) {
            if (targetTab != null) {
                targetTab.url = url;
                if (targetTab.webView != null) {
                    targetTab.webView.loadUrl(url);
                }
            }
        }

        default int getTabCount() { return 0; }
        default int getNewestTabId() { return -1; }
        default List<Integer> getTabIds() { return java.util.Collections.emptyList(); }
        default boolean recoverGeckoTabSession(int tabId) { return false; }
        default boolean isGeckoSessionOpen(BrowserController.TabSession tab) {
            return tab != null && tab.geckoSessionOpen;
        }
        default void notifyAiSyntheticClick() {}
        default boolean switchToTabForAutomation(int tabId) { return false; }
    }

    /** Outcome of {@link #resolveNavigationTarget}. */
    public static final int NAV_ACTIVE_TAB = 0;
    public static final int NAV_BOUND_TAB = 1;
    public static final int NAV_NO_TARGET = 2;

    /**
     * Pure decision function for where a navigation should land.
     *
     * <p>Extracted so the contract is testable on the host JVM, mirroring
     * {@code BrowserController.resolveAgentTargetState}. Returning {@link #NAV_NO_TARGET}
     * instead of silently falling back to the active tab is the whole point: when the agent's
     * tab is gone the user's current page must not be hijacked.
     *
     * <p>Only one input is needed because {@code BrowserController.getTargetTab()} already
     * resolves the three-state contract and never returns a tab with a null WebView.
     *
     * @param targetResolved whether {@code getTargetTab()} returned a tab at all
     */
    public static int resolveNavigationTarget(boolean targetResolved) {
        return targetResolved ? NAV_BOUND_TAB : NAV_NO_TARGET;
    }

    /**
     * Performs the actual navigation on a resolved tab.
     *
     * <p>A {@code WebView} cannot be instantiated on the host JVM ({@code android.jar} stubs throw
     * {@code RuntimeException: Stub!}), so calling {@code target.webView.loadUrl} directly would
     * leave the only behaviour that matters permanently untested. This seam lets the regression
     * suite observe exactly which tab received which URL without a device.
     */
    void performNavigation(BrowserController.TabSession target, String url) {
        if (mHost != null) {
            mHost.performTabNavigation(target, url);
            return;
        }
        target.url = url;
        target.webView.loadUrl(url);
    }

    private final Context mContext;
    private final AutomationHost mHost;
    private final Handler mMainHandler;
    private final ScreenshotCaptureHelper mScreenshotHelper = new ScreenshotCaptureHelper();
    private final RendererSingleFlightGate mRenderGate = new RendererSingleFlightGate();
    private final java.util.concurrent.ConcurrentHashMap<Integer, Integer> mGeckoConsecutiveTimeouts =
        new java.util.concurrent.ConcurrentHashMap<Integer, Integer>();
    private final ThreadLocal<BrowserController.TabSession> mTargetTabOverride =
        new ThreadLocal<BrowserController.TabSession>();
    private static final Pattern CROSS_FRAME_REF_PATTERN = Pattern.compile("^f(\\d+):(e\\d+)$");

    public void setTargetTabOverride(BrowserController.TabSession tab) {
        if (tab == null) {
            mTargetTabOverride.remove();
        } else {
            mTargetTabOverride.set(tab);
        }
    }

    public void clearTargetTabOverride() {
        mTargetTabOverride.remove();
    }

    private BrowserController.TabSession resolveTargetTab() {
        BrowserController.TabSession ov = mTargetTabOverride.get();
        if (ov != null) return ov;
        return mHost != null ? mHost.getTargetTab() : null;
    }

    private boolean isEffectiveTargetTabActive() {
        BrowserController.TabSession ov = mTargetTabOverride.get();
        if (ov != null) {
            BrowserController.TabSession active = mHost != null ? mHost.getActiveTab() : null;
            return active != null && active.id == ov.id;
        }
        return mHost != null && mHost.isTargetTabActive();
    }

    private boolean isEffectiveTargetDesktopMode() {
        BrowserController.TabSession ov = mTargetTabOverride.get();
        if (ov != null) return ov.isDesktopMode;
        return mHost != null && mHost.isTargetDesktopMode();
    }

    private static int parseCrossFrameId(String ref) {
        if (ref == null) return -1;
        Matcher m = CROSS_FRAME_REF_PATTERN.matcher(ref.trim());
        if (!m.matches()) return -1;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public WebAutomationDriver(Context context, AutomationHost host) {
        mContext = context;
        mHost = host;
        Handler h = null;
        try {
            if (Looper.getMainLooper() != null) {
                h = new Handler(Looper.getMainLooper());
            }
        } catch (Throwable ignored) {}
        mMainHandler = h;
    }

    private static boolean isMainLooper() {
        try {
            Looper main = Looper.getMainLooper();
            return main != null && Looper.myLooper() == main;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static long nowMs() {
        try {
            long t = SystemClock.uptimeMillis();
            if (t > 0L) return t;
        } catch (Throwable ignored) {}
        return System.nanoTime() / 1_000_000L;
    }

    private String unescapeEvaluateResult(String raw) {
        if (raw == null || "null".equals(raw)) return "";
        String trimmed = raw.trim();
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            try {
                Object val = new JSONTokener(trimmed).nextValue();
                return val != null ? val.toString() : "";
            } catch (Exception e) {
                Log.w(TAG, "evaluateJavascript result is not a JSON string literal; using raw text", e);
            }
        }
        return trimmed;
    }

    private boolean probeCongestedTabRecoverySync(final int tabId, final RendererSingleFlightGate.ProbeTicket probe) {
        if (mMainHandler == null || mHost == null || probe == null) {
            mRenderGate.onRecoveryProbeFinished(probe, false);
            return false;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean alive = new AtomicBoolean(false);
        final AtomicBoolean probeTimedOut = new AtomicBoolean(false);
        final BrowserController.TabSession tabOverride = mTargetTabOverride.get();
        boolean posted = mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (probeTimedOut.get()) {
                    mRenderGate.onRecoveryProbeFinished(probe, false);
                    latch.countDown();
                    return;
                }
                try {
                    BrowserController.TabSession targetTab = tabOverride != null ? tabOverride : mHost.getTargetTab();
                    if (targetTab == null || targetTab.id != tabId || targetTab.webView == null) {
                        mRenderGate.onRecoveryProbeFinished(probe, false);
                        latch.countDown();
                        return;
                    }
                    targetTab.webView.evaluateJavascript("1", new ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String value) {
                            boolean ok = "1".equals(unescapeEvaluateResult(value));
                            alive.set(ok);
                            mRenderGate.onRecoveryProbeFinished(probe, ok);
                            latch.countDown();
                        }
                    });
                } catch (Throwable t) {
                    mRenderGate.onRecoveryProbeFinished(probe, false);
                    latch.countDown();
                }
            }
        });
        if (!posted) {
            mRenderGate.onRecoveryProbeFinished(probe, false);
            return false;
        }
        try {
            if (!latch.await(250, TimeUnit.MILLISECONDS)) {
                // Keep activeProbe pending until V8 delivers ValueCallback (or expires),
                // so a late probe response (>250ms) still unlocks the congested tab immediately.
                probeTimedOut.set(true);
                return false;
            }
        } catch (InterruptedException e) {
            probeTimedOut.set(true);
            Thread.currentThread().interrupt();
            return false;
        }
        return alive.get();
    }

    public String evaluateJsSync(final String jsExpr, long timeoutMs) {
        // Enforce thread contract: never allow blocking latch.await on Android's UI message loop
        if (isMainLooper()) {
            Log.w(TAG, "evaluateJsSync called directly on MainLooper; dispatching asynchronously without latch await to prevent UI deadlock");
            BrowserController.TabSession targetTab = resolveTargetTab();
            if (targetTab == null || (!targetTab.usingGecko && targetTab.webView == null)) {
                return "{\"ok\":false,\"error\":\"NO_TARGET_TAB\"}";
            }
            if (targetTab.usingGecko) {
                VeilGeckoRuntime geckoRuntime = mHost != null ? mHost.getGeckoRuntime() : null;
                if (geckoRuntime == null) {
                    return "{\"ok\":false,\"error\":\"GECKO_JS_BRIDGE_UNAVAILABLE\"}";
                }
                geckoRuntime.evaluateJsInGeckoTabAsync(
                    targetTab.containerId,
                    targetTab.url,
                    isEffectiveTargetTabActive(),
                    jsExpr
                );
                return "{\"ok\":true,\"dispatched\":true}";
            }
            if (mRenderGate.isTabCongested(targetTab.id)) {
                return "{\"ok\":false,\"error\":\"RENDERER_BUSY\"}";
            }
            try {
                targetTab.webView.evaluateJavascript(jsExpr, null);
                return "{\"ok\":true,\"dispatched\":true}";
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        final BrowserController.TabSession preTab = resolveTargetTab();
        if (preTab != null && preTab.usingGecko) {
            VeilGeckoRuntime geckoRuntime = mHost != null ? mHost.getGeckoRuntime() : null;
            if (geckoRuntime == null) {
                return "{\"ok\":false,\"error\":\"GECKO_JS_BRIDGE_UNAVAILABLE\"}";
            }
            String res = geckoRuntime.evaluateJsInGeckoTabSync(
                preTab.containerId,
                preTab.url,
                isEffectiveTargetTabActive(),
                jsExpr,
                timeoutMs
            );
            if (res != null && res.contains("GECKO_TAB_NOT_FOUND")) {
                mGeckoConsecutiveTimeouts.remove(preTab.id);
                boolean recovered = mHost != null && mHost.recoverGeckoTabSession(preTab.id);
                if (recovered) {
                    try { Thread.sleep(120); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    res = geckoRuntime.evaluateJsInGeckoTabSync(
                        preTab.containerId,
                        preTab.url,
                        isEffectiveTargetTabActive(),
                        jsExpr,
                        timeoutMs
                    );
                }
            }
            if (res != null && res.contains("GECKO_TAB_NOT_FOUND")) {
                mGeckoConsecutiveTimeouts.remove(preTab.id);
            } else if (res != null && res.contains("GECKO_EVAL_TIMEOUT")) {
                Integer prev = mGeckoConsecutiveTimeouts.get(preTab.id);
                int nextCount = (prev != null ? prev : 0) + 1;
                boolean sessionBroken = preTab.geckoSession == null
                    || !(mHost != null ? mHost.isGeckoSessionOpen(preTab) : preTab.geckoSessionOpen)
                    || preTab.geckoNeedsRevive;
                if (sessionBroken || nextCount >= 2) {
                    mGeckoConsecutiveTimeouts.put(preTab.id, 0);
                    if (mHost != null) {
                        mHost.recoverGeckoTabSession(preTab.id);
                    }
                } else {
                    mGeckoConsecutiveTimeouts.put(preTab.id, nextCount);
                }
            } else {
                mGeckoConsecutiveTimeouts.remove(preTab.id);
            }
            return res;
        }

        if (mMainHandler == null) {
            return "{\"ok\":false,\"error\":\"NO_HANDLER\"}";
        }
        if (preTab != null && preTab.id > 0 && mRenderGate.isTabCongested(preTab.id)) {
            RendererSingleFlightGate.ProbeTicket probe =
                mRenderGate.tryBeginRecoveryProbe(preTab.id, nowMs());
            if (probe == null || !probeCongestedTabRecoverySync(preTab.id, probe)) {
                return "{\"ok\":false,\"error\":\"RENDERER_BUSY\"}";
            }
        }

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> ref = new AtomicReference<String>("{\"ok\":false,\"error\":\"TIMEOUT\"}");
        final AtomicReference<RendererSingleFlightGate.Ticket> ticketRef =
            new AtomicReference<RendererSingleFlightGate.Ticket>();
        final AtomicBoolean callerTimedOut = new AtomicBoolean(false);
        final BrowserController.TabSession tabOverride = mTargetTabOverride.get();

        boolean posted = mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (callerTimedOut.get()) {
                    latch.countDown();
                    return;
                }
                try {
                    BrowserController.TabSession targetTab = tabOverride != null
                        ? tabOverride
                        : (mHost != null ? mHost.getTargetTab() : null);
                    if (targetTab == null || (!targetTab.usingGecko && targetTab.webView == null)) {
                        ref.set("{\"ok\":false,\"error\":\"NO_TARGET_TAB\"}");
                        latch.countDown();
                        return;
                    }
                    if (targetTab.usingGecko) {
                        ref.set("{\"ok\":false,\"error\":\"GECKO_JS_BRIDGE_UNAVAILABLE\"}");
                        latch.countDown();
                        return;
                    }
                    final RendererSingleFlightGate.Ticket ticket = mRenderGate.tryBegin(targetTab.id);
                    if (ticket == null) {
                        ref.set("{\"ok\":false,\"error\":\"RENDERER_BUSY\"}");
                        latch.countDown();
                        return;
                    }
                    ticketRef.set(ticket);
                    if (callerTimedOut.get()) {
                        mRenderGate.onCompleted(ticket);
                        latch.countDown();
                        return;
                    }
                    targetTab.webView.evaluateJavascript(jsExpr, new ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String value) {
                            mRenderGate.onCompleted(ticket);
                            ref.set(unescapeEvaluateResult(value));
                            latch.countDown();
                        }
                    });
                } catch (Throwable t) {
                    mRenderGate.onCompleted(ticketRef.get());
                    Log.w(TAG, "evaluateJavascript crashed on UI thread: " + t.getMessage());
                    ref.set("{\"ok\":false,\"error\":" + JSONObject.quote("EVAL_EXCEPTION: " + t.getMessage()) + "}");
                    latch.countDown();
                }
            }
        });
        if (!posted) {
            return "{\"ok\":false,\"error\":\"NO_HANDLER\"}";
        }

        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                callerTimedOut.set(true);
                RendererSingleFlightGate.Ticket ticket = ticketRef.get();
                if (ticket != null) {
                    mRenderGate.onTimedOut(ticket, nowMs());
                }
            }
        } catch (InterruptedException e) {
            callerTimedOut.set(true);
            RendererSingleFlightGate.Ticket ticket = ticketRef.get();
            if (ticket != null) {
                mRenderGate.onTimedOut(ticket, nowMs());
            }
            Thread.currentThread().interrupt();   // preserve the interrupt for the caller
            Log.w(TAG, "Interrupted while waiting for a JS evaluation result", e);
        }
        return ref.get();
    }

    private static final String EVAL_PARSED_MARKER = "__acid_parsed__";

    /**
     * Shared in-page serializer: Element/NodeList/Map/Set/circular/function/BigInt/NaN safe.
     * Defines __acidSer(value, mode) -> JSON string payload.
     */
    private static final String EVAL_SERIALIZER_JS =
        "function __acidSer(v, mode){\n" +
        "  var MAXD=6, MAXN=200, MAXS=100000;\n" +
        "  var path=[];\n" +
        "  function isEl(x){ return typeof Element!=='undefined' && x instanceof Element; }\n" +
        "  function isList(x){ return (typeof NodeList!=='undefined' && x instanceof NodeList) || (typeof HTMLCollection!=='undefined' && x instanceof HTMLCollection); }\n" +
        "  function elDesc(el){\n" +
        "    var o={__type:'Element', tag:String(el.tagName||'').toLowerCase()};\n" +
        "    if (el.id) o.id=el.id;\n" +
        "    var cn=(typeof el.className==='string')?el.className:(el.getAttribute&&el.getAttribute('class'));\n" +
        "    if (cn) o.className=String(cn).substring(0,120);\n" +
        "    var t=String(el.innerText||el.textContent||'').replace(/\\s+/g,' ').trim();\n" +
        "    if (t) o.text=t.substring(0,150);\n" +
        "    if (el.getAttribute){ var h=el.getAttribute('href'); if(h) o.href=h; var nm=el.getAttribute('name'); if(nm) o.name=nm; }\n" +
        "    if ('value' in el && typeof el.value==='string' && el.value) o.value=el.value.substring(0,150);\n" +
        "    return o;\n" +
        "  }\n" +
        "  function conv(x,d){\n" +
        "    var t=typeof x;\n" +
        "    if (x===null||t==='boolean'||t==='string') return x;\n" +
        "    if (t==='number') return isFinite(x)?x:String(x);\n" +
        "    if (t==='undefined') return null;\n" +
        "    if (t==='bigint') return x.toString()+'n';\n" +
        "    if (t==='symbol') return x.toString();\n" +
        "    if (t==='function') return '[Function '+(x.name||'anonymous')+']';\n" +
        "    if (path.indexOf(x)>=0) return '[Circular]';\n" +
        "    if (d>MAXD) return '[MaxDepth]';\n" +
        "    try {\n" +
        "      if (typeof window!=='undefined' && x===window) return '[Window '+location.href+']';\n" +
        "      if (typeof document!=='undefined' && x===document) return '[Document '+location.href+']';\n" +
        "      if (isEl(x)) return elDesc(x);\n" +
        "      if (typeof Node!=='undefined' && x instanceof Node) return {__type:x.nodeName, text:String(x.textContent||'').trim().substring(0,150)};\n" +
        "      if (x instanceof Error) return {__type:'Error', name:x.name, message:x.message};\n" +
        "      if (x instanceof Date) return isNaN(x.getTime())?'Invalid Date':x.toISOString();\n" +
        "      if (x instanceof RegExp) return String(x);\n" +
        "      if (typeof Promise!=='undefined' && x instanceof Promise) return '[Promise]';\n" +
        "      path.push(x);\n" +
        "      try {\n" +
        "        var i, out, n;\n" +
        "        if (typeof Map!=='undefined' && x instanceof Map){ out={__type:'Map', size:x.size, entries:[]}; n=0; x.forEach(function(val,key){ if(n++<MAXN) out.entries.push([conv(key,d+1),conv(val,d+1)]); }); return out; }\n" +
        "        if (typeof Set!=='undefined' && x instanceof Set){ out={__type:'Set', size:x.size, values:[]}; n=0; x.forEach(function(val){ if(n++<MAXN) out.values.push(conv(val,d+1)); }); return out; }\n" +
        "        if (Array.isArray(x) || isList(x) || (typeof ArrayBuffer!=='undefined' && ArrayBuffer.isView && ArrayBuffer.isView(x))){\n" +
        "          out=[]; n=x.length;\n" +
        "          for (i=0;i<n && i<MAXN;i++) out.push(conv(x[i],d+1));\n" +
        "          if (n>MAXN) out.push('[... '+(n-MAXN)+' more]');\n" +
        "          return out;\n" +
        "        }\n" +
        "        if (typeof x.toJSON==='function'){ try { return conv(x.toJSON(),d+1); } catch(e){} }\n" +
        "        out={}; var keys=Object.keys(x);\n" +
        "        for (i=0;i<keys.length && i<MAXN;i++){\n" +
        "          var k=keys[i], val;\n" +
        "          try { val=x[k]; } catch(e){ out[k]='[Unreadable]'; continue; }\n" +
        "          if (val===undefined) continue;\n" +
        "          out[k]=conv(val,d+1);\n" +
        "        }\n" +
        "        if (keys.length>MAXN) out.__truncatedKeys=keys.length-MAXN;\n" +
        "        return out;\n" +
        "      } finally { path.pop(); }\n" +
        "    } catch(e){ return '[Unserializable: '+String(e&&e.message||e)+']'; }\n" +
        "  }\n" +
        "  var rt;\n" +
        "  if (v===undefined) rt='undefined'; else if (v===null) rt='null'; else if (Array.isArray(v)) rt='array';\n" +
        "  else if (isEl(v)) rt='element'; else if (isList(v)) rt='nodelist'; else rt=typeof v;\n" +
        "  var s;\n" +
        "  try { s=JSON.stringify({ok:true, result:conv(v,0), result_type:rt, mode:mode}); }\n" +
        "  catch(e){ s=JSON.stringify({ok:true, result:String(v), result_type:rt, mode:mode, note:'stringify fallback: '+String(e&&e.message||e)}); }\n" +
        "  if (s.length>MAXS) s=JSON.stringify({ok:true, truncated:true, original_length:s.length, result_type:rt, mode:mode, result_preview:s.substring(0,MAXS)});\n" +
        "  return s;\n" +
        "}\n";

    private static String buildEvalWrapper(String callId, String body, String mode) {
        return "(function(){\n" +
            "var __acidCid=" + JSONObject.quote(callId) + ";\n" +
            "var __acidPartial=undefined;\n" +
            "window.__partial=function(v){ __acidPartial=v; return v; };\n" +
            "if (typeof window.__veilUnwrap !== 'function') { window.__veilUnwrap = function(el){ return (el && el.wrappedJSObject) || el; }; }\n" +
            "try {\n" +
            "  (async function(){\n" + body + "\n})().then(\n" +
            "    function(v){ var p; try { p=__acidSer(v," + JSONObject.quote(mode) + "); } catch(e){ p=__acidErr(e); } __acidSend(p); },\n" +
            "    function(e){ __acidSend(__acidErr(e)); });\n" +
            "} catch(e) { __acidSend(__acidErr(e)); }\n" +
            "return " + JSONObject.quote(EVAL_PARSED_MARKER) + ";\n" +
            "function __acidSend(p){\n" +
            "  (window.__acidEvalResults = window.__acidEvalResults || {})[__acidCid] = p;\n" +
            "}\n" +
            "function __acidErr(e){\n" +
            "  var stack = String(e && e.stack || '');\n" +
            "  var m = stack.match(/<anonymous>:(\\d+):(\\d+)/);\n" +
            "  var line = m ? Math.max(1, parseInt(m[1], 10) - 6) : undefined;\n" +
            "  var o={ok:false, error_code:'JS_EXCEPTION', error:String(e&&e.message||e), mode:" + JSONObject.quote(mode) + "};\n" +
            "  if (line !== undefined) {\n" +
            "    o.error_line = line;\n" +
            "    o.error = (e && e.name ? e.name + ': ' : '') + String(e && e.message || e) + ' (line ' + line + ')';\n" +
            "  }\n" +
            "  if (typeof __acidPartial !== 'undefined') {\n" +
            "    try { o.partial_result = JSON.parse(__acidSer(__acidPartial, 'partial')).result; } catch(ex){}\n" +
            "  }\n" +
            "  if (e && e.name) o.name=e.name;\n" +
            "  if (e && e.stack) o.stack=stack.split('\\n').slice(0,4).join('\\n');\n" +
            "  return JSON.stringify(o);\n" +
            "}\n" +
            EVAL_SERIALIZER_JS +
            "})()";
    }

    private static String evalError(String code, String message, long timeoutMs) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error_code", code);
            o.put("error", message);
            if (timeoutMs > 0) o.put("timeout_ms", timeoutMs);
        } catch (Exception e) {
            Log.w(TAG, "Failed to encode eval error payload (" + code + ")", e);
        }
        return o.toString();
    }

    /**
     * Evaluates user JS (expression, statements, or function body; async/await supported) and returns
     * a JSON string: {ok, result, result_type, mode} or {ok:false, error_code, error}.
     *
     * Candidates from {@link JsEvalShaper} are injected in order. A candidate with a syntax error is
     * rejected by the JS engine before any of it runs (evaluateJavascript yields null instead of the
     * parse marker), so falling through to the next shape never duplicates side effects.
     */
    public String evaluateJsAsync(final String userCode, long timeoutMs) {
        long effTimeout = Math.max(200, timeoutMs);
        long deadline = nowMs() + effTimeout;
        List<JsEvalShaper.Candidate> candidates = JsEvalShaper.candidates(userCode);
        StringBuilder triedModes = new StringBuilder();

        for (JsEvalShaper.Candidate cand : candidates) {
            final String callId = "eval_" + System.nanoTime() + "_" + (int) (Math.random() * 100000);
            long remaining = deadline - nowMs();
            if (remaining <= 0) {
                return evalError("ASYNC_TIMEOUT", "eval timed out before code could be injected", effTimeout);
            }
            String parsed = evaluateJsSync(buildEvalWrapper(callId, cand.body, cand.mode), Math.min(remaining, 3000));
            if (parsed != null && parsed.trim().startsWith("{")) {
                try {
                    JSONObject errObj = new JSONObject(parsed);
                    if (!errObj.optBoolean("ok", true)) {
                        String errCode = errObj.optString("error", "");
                        String errMsg = errObj.optString("message", errCode);
                        if ("NO_ACTIVE_TAB".equals(errCode) || "NO_TARGET_TAB".equals(errCode)) {
                            return evalError(errCode, "no active or target tab", 0);
                        }
                        if ("RENDERER_BUSY".equals(errCode)) {
                            return evalError("RENDERER_BUSY", "renderer main thread is busy; skipped eval to prevent queue pileup", 0);
                        }
                        if ("TIMEOUT".equals(errCode) || "GECKO_EVAL_TIMEOUT".equals(errCode)) {
                            return evalError("ASYNC_TIMEOUT", "eval injection timed out; renderer may be busy", effTimeout);
                        }
                        if (!errCode.isEmpty()) {
                            return evalError(errCode, errMsg, 0);
                        }
                    }
                } catch (Exception ignored) {}
            }
            boolean parsedOk = EVAL_PARSED_MARKER.equals(parsed);
            if (!parsedOk) {
                // Syntax error for this shape: nothing executed, try the next shape.
                if (triedModes.length() > 0) triedModes.append(", ");
                triedModes.append(cand.mode);
                continue;
            }
            return pollEvalResult(callId, deadline, effTimeout);
        }

        JSONObject err = new JSONObject();
        try {
            err.put("ok", false);
            err.put("error_code", "SYNTAX_ERROR");
            err.put("error", diagnoseSyntaxError(userCode));
            err.put("tried_modes", triedModes.toString());
            err.put("hint", "Code was not executed. Pass an expression (e.g. document.title), statements whose last line is the value, or a function body with an explicit return.");
        } catch (Exception e) {
            Log.w(TAG, "Failed to encode syntax-error payload", e);
        }
        return err.toString();
    }

    private String pollEvalResult(String callId, long deadline, long effTimeout) {
        String q = JSONObject.quote(callId);
        String expr = "(function(){var m=window.__acidEvalResults; if(!m||!(" + q + " in m)) return null;" +
            " var p=m[" + q + "]; delete m[" + q + "]; return p;})()";
        while (nowMs() < deadline) {
            String r = evaluateJsSync(expr, 1000);
            if (r != null && r.contains("\"RENDERER_BUSY\"")) {
                return evalError("RENDERER_BUSY", "renderer main thread became busy while waiting for eval result", effTimeout);
            }
            if (r != null && r.startsWith("{")) {
                try {
                    JSONObject parsed = new JSONObject(r);
                    boolean isTimeoutSentinel = !parsed.optBoolean("ok", true)
                        && "TIMEOUT".equals(parsed.optString("error", ""));
                    if (!isTimeoutSentinel) {
                        return r;
                    }
                } catch (Exception e) {
                    return r;
                }
            }
            try {
                Thread.sleep(60);
            } catch (InterruptedException e) {
                return evalError("INTERRUPTED", "eval interrupted", 0);
            }
        }
        return evalError("ASYNC_TIMEOUT", "code started but its result did not settle within timeout", effTimeout);
    }

    /** Best-effort SyntaxError message via the AsyncFunction constructor (blocked on strict-CSP pages). */
    private String diagnoseSyntaxError(String userCode) {
        String code = userCode == null ? "" : userCode;
        String expr = "(function(){try{var AF=Object.getPrototypeOf(async function(){}).constructor;" +
            "new AF(" + JSONObject.quote(code) + ");return 'parse ok';}catch(e){" +
            "return (e&&e.name?e.name+': ':'')+String(e&&e.message||e);}})()";
        String r = evaluateJsSync(expr, 1500);
        if (r != null && r.contains("\"RENDERER_BUSY\"")) {
            return "SyntaxError (diagnostics skipped: renderer busy)";
        }
        if (r == null || r.isEmpty() || r.startsWith("{") || "parse ok".equals(r)) {
            return "SyntaxError (details unavailable)";
        }
        if (r.startsWith("EvalError")) {
            return "SyntaxError (details unavailable: page CSP blocks eval-based diagnostics)";
        }
        return r;
    }

    private JSONObject buildFallbackObservation(String errorCode, String message) {
        JSONObject err = new JSONObject();
        try {
            err.put("ok", false);
            err.put("error_code", errorCode);
            err.put("error", message);
            err.put("retryable", true);
            err.put("hint", "页面可能仍在加载中，请稍候重试或调用 browser(action='wait', condition='stable') 等待稳定");

            final JSONObject partial = new JSONObject();
            final BrowserController.TabSession tabOverride = mTargetTabOverride.get();
            if (isMainLooper() || mMainHandler == null) {
                try {
                    BrowserController.TabSession tab = tabOverride != null ? tabOverride : mHost.getTargetTab();
                    if (tab != null) {
                        if (tab.usingGecko) {
                            partial.put("url", tab.url != null ? tab.url : "about:blank");
                            partial.put("title", tab.title != null ? tab.title : "");
                            partial.put("progress", tab.progress);
                            partial.put("isLoading", tab.isLoading);
                            partial.put("engine", "gecko");
                        } else if (tab.webView != null) {
                            partial.put("url", tab.webView.getUrl() != null ? tab.webView.getUrl() : tab.url);
                            partial.put("title", tab.webView.getTitle() != null ? tab.webView.getTitle() : tab.title);
                            partial.put("progress", tab.webView.getProgress());
                            partial.put("isLoading", tab.isLoading);
                            partial.put("engine", "webview");
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed to collect partial page metadata while building fallback observation", e);
                }
            } else {
                final CountDownLatch latch = new CountDownLatch(1);
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            BrowserController.TabSession tab = tabOverride != null ? tabOverride : mHost.getTargetTab();
                            if (tab != null) {
                                if (tab.usingGecko) {
                                    partial.put("url", tab.url != null ? tab.url : "about:blank");
                                    partial.put("title", tab.title != null ? tab.title : "");
                                    partial.put("progress", tab.progress);
                                    partial.put("isLoading", tab.isLoading);
                                    partial.put("engine", "gecko");
                                } else if (tab.webView != null) {
                                    partial.put("url", tab.webView.getUrl() != null ? tab.webView.getUrl() : tab.url);
                                    partial.put("title", tab.webView.getTitle() != null ? tab.webView.getTitle() : tab.title);
                                    partial.put("progress", tab.webView.getProgress());
                                    partial.put("isLoading", tab.isLoading);
                                    partial.put("engine", "webview");
                                }
                            }
                        } catch (Exception e) {
                            Log.w(TAG, "Failed to collect partial page metadata while building fallback observation", e);
                        }
                        latch.countDown();
                    }
                });
                try {
                    latch.await(500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            err.put("partial", partial);

            String url = partial.optString("url", "about:blank");
            String title = partial.optString("title", "");
            String fallbackCompact = "=== [BROWSER STATE: " + errorCode + "] ===\n" +
                "Status: 页面暂时不可观测 (" + message + ")\n" +
                "URL: " + url + "\n" +
                "Title: " + title + "\n" +
                "Interactive Elements (0):\n" +
                "(暂无可用交互句柄，页面仍在渲染中，建议使用 browser(action='wait') 确认稳定)";
            err.put("compactText", fallbackCompact);
        } catch (Exception e) {
            Log.e(TAG, "Failed to build fallback observation (" + errorCode + ")", e);
        }
        return err;
    }

    protected boolean injectBridgeScriptSync() {
        UserscriptManager um = mHost != null ? mHost.getUserscriptManager() : null;
        if (um == null) return false;
        String bridgeJs = um.getBridgeJs();
        if (bridgeJs == null || bridgeJs.isEmpty()) return false;
        String suffix = isEffectiveTargetDesktopMode()
            ? "\nif(window.__acidBridge&&window.__acidBridge.enforceDesktopViewport){window.__acidBridge.enforceDesktopViewport(true);}"
            : "";
        String res = evaluateJsSync(bridgeJs + suffix, 2000);
        return res == null || !res.contains("\"error\"");
    }

    public static boolean isBridgeRecoverableError(String raw) {
        if (raw == null) return true;
        String t = raw.trim();
        if (t.isEmpty() || "null".equals(t) || "BRIDGE_MISSING".equals(t)) {
            return true;
        }
        return t.contains("__acidBridge is undefined")
            || t.contains("__acidBridge is not defined")
            || t.contains("window.__acidBridge is null")
            || t.contains("GECKO_TAB_NOT_FOUND")
            || t.contains("BRIDGE_NOT_READY");
    }

    protected String evaluateBridgeCallWithRetry(String jsExpr, long timeoutMs) {
        String raw = evaluateJsSync(jsExpr, timeoutMs);
        if (isBridgeRecoverableError(raw)) {
            if (raw != null && (raw.contains("__acidBridge")
                || "BRIDGE_MISSING".equals(raw.trim())
                || raw.contains("BRIDGE_NOT_READY"))) {
                injectBridgeScriptSync();
            } else {
                ensureBridgeInjectedSync();
            }
            raw = evaluateJsSync(jsExpr, timeoutMs);
        }
        return raw;
    }

    public void ensureBridgeInjectedSync() {
        try {
            boolean desktop = isEffectiveTargetDesktopMode();
            String checkExpr = "(function(){"
                + "if(!window.__acidBridge||!window.__acidBridge.__initialized)return 'missing';"
                + (desktop ? "if(window.__acidBridge.enforceDesktopViewport)window.__acidBridge.enforceDesktopViewport(true);" : "")
                + "return 'ok';})()";
            String check = evaluateJsSync(checkExpr, 800);
            if ("missing".equals(check)
                || (check != null && check.contains("GECKO_TAB_NOT_FOUND"))) {
                injectBridgeScriptSync();
            }
        } catch (Exception e) {
            Log.w(TAG, "Bridge re-injection failed; automation may degrade for this page", e);
        }
    }

    private JSONObject buildDegradedObservation() {
        String degradedJs = "(function(){\n" +
            "try {\n" +
            "  var refs = window.__refs || {};\n" +
            "  var nodes = document.querySelectorAll('a, button, input, select, textarea, [role=button], [role=link]');\n" +
            "  var items = [];\n" +
            "  var lines = [];\n" +
            "  lines.push('Notice: [DEGRADED_JS_CHANNEL] Full agent_bridge unavailable on this page; auto-downgraded to inline JS channel. Element refs [e1..eN] and window.__refs remain usable.');\n" +
            "  lines.push('Page: ' + (document.title || ''));\n" +
            "  lines.push('URL: ' + location.href);\n" +
            "  lines.push('Interactive Elements (' + Math.min(nodes.length, 60) + '):');\n" +
            "  var count = 0;\n" +
            "  for (var i = 0; i < nodes.length && count < 60; i++) {\n" +
            "    var el = nodes[i];\n" +
            "    var tag = el.tagName.toLowerCase();\n" +
            "    var rect = el.getBoundingClientRect();\n" +
            "    if (rect.width < 4 || rect.height < 4) continue;\n" +
            "    count++;\n" +
            "    var ref = 'e' + count;\n" +
            "    refs[ref] = el;\n" +
            "    var label = (el.textContent || el.getAttribute('aria-label') || el.name || el.value || '').replace(/\\s+/g, ' ').trim().substring(0, 60);\n" +
            "    var desc = '  [' + ref + '] ' + tag + (label ? ' \"' + label + '\"' : '');\n" +
            "    if (tag === 'a' && el.href) desc += ' -> ' + el.getAttribute('href');\n" +
            "    lines.push(desc);\n" +
            "    items.push({ ref: ref, tag: tag, label: label, inViewport: true });\n" +
            "  }\n" +
            "  window.__refs = refs;\n" +
            "  return JSON.stringify({\n" +
            "    ok: true,\n" +
            "    degraded: true,\n" +
            "    warning: 'Full agent_bridge unavailable; downgraded to basic JS extraction.',\n" +
            "    url: location.href,\n" +
            "    title: document.title || '',\n" +
            "    elementCount: items.length,\n" +
            "    elements: items,\n" +
            "    compactText: lines.join('\\n')\n" +
            "  });\n" +
            "} catch(e) { return null; }\n" +
            "})()";
        BrowserController.TabSession degradedTab = resolveTargetTab();
        long degradedTimeout = (degradedTab != null && degradedTab.isLoading) ? 900L : 2500L;
        String raw = evaluateJsSync(degradedJs, degradedTimeout);
        if (raw != null && raw.startsWith("{")) {
            try {
                JSONObject obj = new JSONObject(raw);
                if (obj.optBoolean("ok", false)) {
                    return obj;
                }
            } catch (Exception e) {
                Log.w(TAG, "Degraded observation payload is not valid JSON; discarding", e);
            }
        }
        return null;
    }

    public JSONObject observeSync(boolean includeSom, boolean viewportOnly, boolean includeScreenshot) {
        return observeSync(includeSom, viewportOnly, includeScreenshot, null);
    }

    public JSONObject observeSync(boolean includeSom, boolean viewportOnly, boolean includeScreenshot, JSONObject extraOpts) {
        ensureDesktopOverviewIfZoomedSync();
        if (isTargetTabCongested()) {
            return buildFallbackObservation(
                "RENDERER_BUSY",
                "当前页面渲染主线程正忙，已自动跳过 DOM 扫描以防页面卡死；可稍候重试、使用 screenshot 查看画面或关闭重负载标签页"
            );
        }
        try {
            BrowserController.TabSession preTarget = resolveTargetTab();
            long evalTimeoutMs = (preTarget != null && preTarget.isLoading) ? 900L : 3500L;
            JSONObject jsOpts = new JSONObject();
            if (extraOpts != null) {
                java.util.Iterator<String> keys = extraOpts.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    jsOpts.put(k, extraOpts.opt(k));
                }
            }
            jsOpts.put("includeSom", includeSom);
            jsOpts.put("viewportOnly", viewportOnly);
            boolean desktop = isEffectiveTargetDesktopMode();
            String optsStr = jsOpts.toString();
            String expr = "(function(){"
                + "if(!window.__acidBridge||!window.__acidBridge.__initialized)return 'BRIDGE_MISSING';"
                + (desktop ? "if(window.__acidBridge.enforceDesktopViewport)window.__acidBridge.enforceDesktopViewport(true);" : "")
                + "return JSON.stringify(window.__acidBridge.observe(" + optsStr + "));"
                + "})()";
            String raw = evaluateJsSync(expr, evalTimeoutMs);
            if ("BRIDGE_MISSING".equals(raw) && injectBridgeScriptSync()) {
                raw = evaluateJsSync(
                    "(function(){return (window.__acidBridge&&window.__acidBridge.observe)?JSON.stringify(window.__acidBridge.observe("
                        + optsStr + ")):'BRIDGE_MISSING';})()",
                    evalTimeoutMs
                );
            }
            if (raw != null && raw.contains("NO_TARGET_TAB")) {
                return buildFallbackObservation("NO_TARGET_TAB",
                    "智能体当前没有绑定的标签页（原标签页已被关闭）。请先调用 browser(action='tabs', tab_action='list') "
                    + "查看现有标签页，再用 tab_action='switch' 或 'new' 指定目标后继续。");
            }
            if (raw != null && (raw.contains("GECKO_JS_BRIDGE_UNAVAILABLE") || raw.contains("GECKO_TAB_NOT_FOUND"))) {
                String gCode = raw.contains("GECKO_TAB_NOT_FOUND") ? "GECKO_TAB_NOT_FOUND" : "GECKO_JS_BRIDGE_UNAVAILABLE";
                return buildFallbackObservation(gCode, "Gecko 页面自动化桥尚未就绪 (" + gCode + ")，请稍候重试或 wait(condition='stable')");
            }
            if (raw != null && raw.contains("GECKO_EVAL_TIMEOUT")) {
                return buildFallbackObservation("GECKO_EVAL_TIMEOUT", "Gecko 页面 DOM 扫描响应超时，页面可能仍在加载");
            }
            if (raw != null && (raw.contains("\"RENDERER_BUSY\"") || raw.contains("\"TIMEOUT\""))) {
                return buildFallbackObservation(
                    "RENDERER_BUSY",
                    "当前页面渲染主线程响应超时，已熔断跳过重型 DOM 扫描以防排队卡死；可稍候重试、使用 screenshot 查看画面或关闭重负载标签页"
                );
            }
            if (raw != null && !raw.trim().isEmpty() && !"null".equals(raw) && !"BRIDGE_MISSING".equals(raw)) {
                JSONObject obj = new JSONObject(raw);
                if (obj.optBoolean("ok", false)) {
                    BrowserController.TabSession curTab = resolveTargetTab();
                    if (curTab != null) {
                        obj.put("tabId", curTab.id);
                        obj.put("containerId", curTab.containerId);
                        obj.put("engine", curTab.usingGecko ? "gecko" : "webview");
                    }
                    if (curTab != null && curTab.usingGecko && mHost != null && mHost.getGeckoRuntime() != null) {
                        appendGeckoCrossOriginFrames(curTab, obj);
                    }
                    AgentOverlayView overlay = mHost.getOverlayView();
                    int cMode = overlay != null ? overlay.getControlMode() : AgentOverlayView.MODE_HUMAN;
                    obj.put("controlMode", cMode == AgentOverlayView.MODE_AGENT ? "agent" : "human");
                    obj.put("blockedDeepLinks", mHost.getBlockedDeepLinksCount());
                    String lastBlocked = mHost.getLastBlockedDeepLink();
                    if (lastBlocked != null && !lastBlocked.isEmpty()) {
                        obj.put("lastBlockedDeepLink", lastBlocked);
                    }
                    obj.put("triggeredDownloads", mHost.getTriggeredDownloadsCount());
                    String lastDl = mHost.getLastTriggeredDownloadInfo();
                    if (lastDl != null && !lastDl.isEmpty()) {
                        obj.put("lastTriggeredDownload", lastDl);
                    }
                    if (includeScreenshot) {
                        String b64 = captureScreenshotBase64Sync(75);
                        if (b64 != null) {
                            obj.put("screenshotBase64", b64);
                        }
                    }
                    return obj;
                }
            }
            if (!isTargetTabCongested()) {
                JSONObject degraded = buildDegradedObservation();
                if (degraded != null) {
                    return degraded;
                }
            }
            return buildFallbackObservation("SNAPSHOT_EMPTY_RESULT", "页面未返回有效观察数据，可能正在加载");
        } catch (Exception e) {
            if (!isTargetTabCongested()) {
                JSONObject degraded = buildDegradedObservation();
                if (degraded != null) {
                    return degraded;
                }
            }
            return buildFallbackObservation("SNAPSHOT_PARSE_ERROR", "快照解析失败: " + e.getMessage());
        }
    }

    /**
     * Waits for a condition. Returns a structured receipt:
     * {ok, satisfied, wait_satisfied, timed_out, condition, target, elapsed_ms, quiet_ms, timeout_ms,
     *  checks, last_check, error_code?, error?, hint?, url, title, snapshot}
     * ok == satisfied; a timeout is ok:false + timed_out:true + error_code WAIT_TIMEOUT.
     */
    private void appendGeckoCrossOriginFrames(BrowserController.TabSession tab, JSONObject obsObj) {
        try {
            VeilGeckoRuntime runtime = mHost.getGeckoRuntime();
            if (runtime == null) return;
            JSONObject cfRes = runtime.observeCrossOriginFramesSync(
                tab.containerId, tab.url, isEffectiveTargetTabActive(), 1800L
            );
            if (cfRes == null || !cfRes.optBoolean("ok", false)) return;
            JSONArray frames = cfRes.optJSONArray("frames");
            if (frames == null || frames.length() == 0) return;

            StringBuilder sb = new StringBuilder();
            int appendedFrames = 0;
            for (int i = 0; i < frames.length(); i++) {
                JSONObject f = frames.optJSONObject(i);
                if (f == null) continue;
                JSONArray els = f.optJSONArray("elements");
                String fText = f.optString("text", "");
                if ((els == null || els.length() == 0) && fText.isEmpty()) continue;
                appendedFrames++;
                int fid = f.optInt("frameId", 0);
                sb.append("\nCross-Origin Iframe [frameId=").append(fid)
                  .append("] URL: ").append(f.optString("url", ""));
                if (els != null && els.length() > 0) {
                    sb.append("\n  Elements (").append(els.length()).append("):");
                    for (int j = 0; j < els.length(); j++) {
                        JSONObject it = els.optJSONObject(j);
                        if (it == null) continue;
                        sb.append("\n    [").append(it.optString("ref", ""))
                          .append("] ").append(it.optString("tag", ""));
                        String type = it.optString("type", "");
                        if (!type.isEmpty()) sb.append("(").append(type).append(")");
                        String lbl = it.optString("label", "");
                        if (!lbl.isEmpty()) sb.append(" \"").append(lbl).append("\"");
                        if (it.has("value") && !it.isNull("value")) {
                            String v = it.optString("value", "");
                            if (!v.isEmpty()) sb.append(" value=\"").append(v).append("\"");
                        }
                        if (it.has("checked")) {
                            sb.append(" checked=").append(it.optBoolean("checked", false));
                        }
                        if (it.optBoolean("disabled", false)) sb.append(" [disabled]");
                    }
                }
                if (!fText.isEmpty()) {
                    sb.append("\n  Frame Text: ").append(fText);
                }
            }
            if (appendedFrames > 0) {
                obsObj.put("crossFrames", frames);
                String prevCompact = obsObj.optString("compactText", "");
                obsObj.put("compactText", prevCompact + "\n\n--- Cross-Origin Iframes (" + appendedFrames + ") ---" + sb);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to merge cross-origin iframe observations", e);
        }
    }

    public JSONObject waitConditionSync(String condition, String target, long quietMs, long timeoutMs) {
        return waitConditionSync(condition, target, quietMs, timeoutMs, true);
    }

    public JSONObject waitConditionSync(String condition, String target, long quietMs, long timeoutMs, boolean includeSnapshot) {
        ensureBridgeInjectedSync();
        long effectiveQuietMs = Math.max(50, quietMs > 0 ? quietMs : 300);
        long effectiveTimeout = Math.max(effectiveQuietMs, Math.min(30000, timeoutMs > 0 ? timeoutMs : 5000));
        long startTime = nowMs();
        long deadline = startTime + effectiveTimeout;

        String cond = (condition != null && !condition.trim().isEmpty()) ? condition.toLowerCase().trim() : "stable";
        if ("time".equals(cond) || "sleep".equals(cond)) cond = "ms";
        if ("load".equals(cond) || "complete".equals(cond)) cond = "networkidle";
        if ("visible".equals(cond)) cond = "selector";
        if ("hidden".equals(cond) || "detached".equals(cond)) cond = "gone";
        String tgt = (target != null && !target.trim().isEmpty()) ? target : null;

        boolean satisfied = false;
        String errorCode = null;
        String errorMsg = null;
        int checks = 0;
        JSONObject lastCheck = null;
        long reportedQuiet = effectiveQuietMs;
        long reportedTimeout = effectiveTimeout;

        boolean known = "stable".equals(cond) || "networkidle".equals(cond) || "selector".equals(cond)
            || "text".equals(cond) || "gone".equals(cond) || "ms".equals(cond);

        if (!known) {
            errorCode = "INVALID_ARGUMENT";
            errorMsg = "Unknown wait condition '" + cond + "'. Use one of: stable, networkidle, selector, text, gone, ms.";
        } else if (("selector".equals(cond) || "text".equals(cond) || "gone".equals(cond)) && tgt == null) {
            errorCode = "INVALID_ARGUMENT";
            errorMsg = "Condition '" + cond + "' requires " + ("text".equals(cond) ? "'text'" : "'selector' (or 'text' for gone)") + ".";
        } else if ("ms".equals(cond)) {
            long sleepTime = quietMs > 0 ? quietMs : 1000;
            if (quietMs <= 0 && tgt != null) {
                try {
                    sleepTime = Long.parseLong(tgt.trim());
                } catch (NumberFormatException e) {
                    Log.w(TAG, "wait(ms) target is not a number: " + tgt + "; using " + sleepTime + "ms", e);
                }
            }
            sleepTime = Math.max(0, Math.min(30000, sleepTime));
            try {
                Thread.sleep(sleepTime);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Log.w(TAG, "Interrupted during wait(ms)", e);
            }
            satisfied = true;
            reportedQuiet = 0;
            reportedTimeout = sleepTime;
        } else {
            boolean isFirst = true;
            while (true) {
                String checkExpr = "(function(){\n" +
                    "  if (window.__acidBridge && window.__acidBridge.checkCondition) {\n" +
                    "    return JSON.stringify(window.__acidBridge.checkCondition(" +
                    JSONObject.quote(cond) + ", " +
                    (tgt != null ? JSONObject.quote(tgt) : "null") + ", " +
                    effectiveQuietMs + ", " +
                    isFirst + "));\n" +
                    "  }\n" +
                    "  if ('stable' === " + JSONObject.quote(cond) + " && (document.readyState === 'interactive' || document.readyState === 'complete') && document.body) {\n" +
                    "    var bodyTxt = (document.body.innerText || document.body.textContent || '').trim();\n" +
                    "    if (bodyTxt.length > 0 || document.body.children.length > 0) {\n" +
                    "      var now = Date.now();\n" +
                    "      var sig = bodyTxt.length + ':' + document.body.children.length;\n" +
                    "      var p = window.__veilStableProbe;\n" +
                    "      if (!p || p.sig !== sig) {\n" +
                    "        p = window.__veilStableProbe = { start: (p ? p.start : now), lastChange: now, sig: sig };\n" +
                    "      }\n" +
                    "      var quietElapsed = now - p.lastChange;\n" +
                    "      return JSON.stringify({ ok: true, satisfied: (quietElapsed >= " + effectiveQuietMs + "), fallback: true, readyState: document.readyState, quietElapsedMs: quietElapsed });\n" +
                    "    }\n" +
                    "  }\n" +
                    "  return JSON.stringify({ok:false, error:'BRIDGE_NOT_READY'});\n" +
                    "})()";
                checks++;
                BrowserController.TabSession curWaitTab = resolveTargetTab();
                long checkTimeoutMs = (curWaitTab != null && curWaitTab.isLoading) ? 900L : 1500L;
                String raw = evaluateJsSync(checkExpr, checkTimeoutMs);
                JSONObject res = null;
                if (raw != null && raw.startsWith("{")) {
                    try {
                        res = new JSONObject(raw);
                    } catch (Exception e) {
                        Log.w(TAG, "Wait condition probe returned invalid JSON; retrying", e);
                    }
                }
                if (res != null) {
                    lastCheck = res;
                    if (res.optBoolean("ok", false)) {
                        isFirst = false; // baseline is only established once the bridge actually answered
                        if (res.optBoolean("fallback", false)) {
                            injectBridgeScriptSync();
                        }
                        if (res.optBoolean("satisfied", false)) {
                            satisfied = true;
                            break;
                        }
                    } else {
                        String e = res.optString("error", "");
                        if ("BRIDGE_NOT_READY".equals(e)) {
                            injectBridgeScriptSync();
                        }
                        if ("NO_ACTIVE_TAB".equals(e) || "NO_TARGET_TAB".equals(e)
                            || "GECKO_JS_BRIDGE_UNAVAILABLE".equals(e) || "GECKO_TAB_NOT_FOUND".equals(e)
                            || "MAIN_LOOPER_UNSUPPORTED".equals(e) || "NO_HANDLER".equals(e)) {
                            errorCode = e;
                            errorMsg = res.optString("message",
                                "NO_TARGET_TAB".equals(e) ? "no target tab" : ("NO_ACTIVE_TAB".equals(e) ? "no active tab" : e));
                            break;
                        }
                        if (!"BRIDGE_NOT_READY".equals(e) && !"TIMEOUT".equals(e)
                            && !"RENDERER_BUSY".equals(e) && !"GECKO_EVAL_TIMEOUT".equals(e)) {
                            // Deterministic failure (bad selector, unknown condition...): retrying cannot help.
                            errorCode = "selector".equals(cond) ? "INVALID_SELECTOR" : "INVALID_ARGUMENT";
                            errorMsg = e;
                            break;
                        }
                    }
                }
                if (nowMs() >= deadline) break;
                try {
                    Thread.sleep((raw != null && raw.contains("RENDERER_BUSY")) ? 250 : 150);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    Log.w(TAG, "Wait-condition poll loop interrupted; returning current result", e);
                    break;
                }
                if (nowMs() >= deadline) break;
            }
            if (!satisfied && errorCode == null) {
                if ((lastCheck == null && isTargetTabCongested())
                    || (lastCheck != null && "RENDERER_BUSY".equals(lastCheck.optString("error", "")))) {
                    errorCode = "RENDERER_BUSY";
                    errorMsg = "renderer main thread remained busy while waiting for '" + cond + "'";
                } else if (lastCheck == null || "BRIDGE_NOT_READY".equals(lastCheck.optString("error", ""))) {
                    errorCode = "BRIDGE_NOT_READY";
                    errorMsg = "agent bridge never became available on this page within " + effectiveTimeout
                        + "ms (page still loading, or its CSP blocked bridge injection); condition could not be evaluated";
                } else {
                    errorCode = "WAIT_TIMEOUT";
                    errorMsg = "condition '" + cond + "' not satisfied within " + effectiveTimeout + "ms";
                }
            }
        }

        long elapsed = nowMs() - startTime;
        JSONObject snapshot = includeSnapshot ? observeSync(mHost.isSomEnabled(), true, false) : null;
        JSONObject out = new JSONObject();
        try {
            out.put("ok", satisfied);
            out.put("satisfied", satisfied);
            out.put("wait_satisfied", satisfied); // backward-compatible alias (v0.2.7)
            out.put("timed_out", "WAIT_TIMEOUT".equals(errorCode) || "BRIDGE_NOT_READY".equals(errorCode));
            out.put("condition", cond);
            out.put("target", tgt != null ? tgt : JSONObject.NULL);
            out.put("elapsed_ms", elapsed);
            if ("stable".equals(cond) || "networkidle".equals(cond)) out.put("quiet_ms", reportedQuiet);
            out.put("timeout_ms", reportedTimeout);
            out.put("checks", checks);
            if (lastCheck != null) out.put("last_check", lastCheck);
            if (errorCode != null) {
                out.put("error_code", errorCode);
                out.put("error", errorMsg);
            }
            if ("WAIT_TIMEOUT".equals(errorCode)) {
                if ("stable".equals(cond) || "networkidle".equals(cond)) {
                    out.put("hint", "页面在超时内未能连续静默 " + effectiveQuietMs + "ms（持续有 DOM 变动），可增大 timeout_ms 或改用 selector/text 条件");
                } else {
                    out.put("hint", "超时未满足条件，可检查 selector/text 是否正确，或增大 timeout_ms");
                }
            } else if ("BRIDGE_NOT_READY".equals(errorCode)) {
                out.put("hint", "页面内的 agent bridge 未就绪（页面加载中或 CSP 拦截了注入），无法判断条件；可用 browser(action='eval') 直接检查页面状态");
            } else if ("INVALID_SELECTOR".equals(errorCode) || "INVALID_ARGUMENT".equals(errorCode)) {
                out.put("hint", "参数错误，已立即返回未等待；请修正后重试");
            }
            if (snapshot != null) {
                out.put("url", snapshot.optString("url", snapshot.optJSONObject("partial") != null
                    ? snapshot.optJSONObject("partial").optString("url", "") : ""));
                out.put("title", snapshot.optString("title", snapshot.optJSONObject("partial") != null
                    ? snapshot.optJSONObject("partial").optString("title", "") : ""));
                out.put("snapshot", snapshot);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to assemble wait receipt", e);
        }
        return out;
    }

    public JSONObject navigateSync(final String url, long waitSettleMs) {
        return navigateSync(url, waitSettleMs, true);
    }

    public JSONObject navigateSync(final String url, long waitSettleMs, final boolean includeSnapshot) {
        final String targetUrl = mHost.normalizeUrl(url);
        final BrowserController.TabSession tabOverride = mTargetTabOverride.get();

        final java.util.concurrent.atomic.AtomicInteger navState =
            new java.util.concurrent.atomic.AtomicInteger(NAV_NO_TARGET);
        Runnable navigateTask = new Runnable() {
            @Override
            public void run() {
                BrowserController.TabSession target = tabOverride != null ? tabOverride : mHost.getTargetTab();
                navState.set(resolveNavigationTarget(target != null));
                if (navState.get() == NAV_BOUND_TAB) {
                    performNavigation(target, targetUrl);
                }
            }
        };

        if (isMainLooper() || mMainHandler == null) {
            Log.w(TAG, "navigateSync called without async Looper wait; dispatching target loadUrl directly");
            navigateTask.run();
        } else {
            final CountDownLatch latch = new CountDownLatch(1);
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        navigateTask.run();
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try {
                latch.await(2000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        if (navState.get() == NAV_NO_TARGET) {
            mHost.emitLog("[NAV] Refused -> " + targetUrl + " (no bound tab)");
            return buildFallbackObservation("NO_TARGET_TAB",
                "\u667a\u80fd\u4f53\u5f53\u524d\u6ca1\u6709\u7ed1\u5b9a\u7684\u6807\u7b7e\u9875\uff08\u539f\u6807\u7b7e\u9875\u5df2\u88ab\u5173\u95ed\uff09\u3002"
                + "\u8bf7\u5148\u8c03\u7528 browser(action='tabs', tab_action='list') \u67e5\u770b\u73b0\u6709\u6807\u7b7e\u9875\uff0c"
                + "\u518d\u7528 tab_action='switch' \u6216 'new' \u6307\u5b9a\u76ee\u6807\u540e\u7ee7\u7eed\u3002");
        }

        if (!isMainLooper() && mMainHandler != null) {
            try {
                long deadline = nowMs() + Math.max(1200, waitSettleMs);
                Thread.sleep(350);
                while (nowMs() < deadline) {
                    final AtomicReference<Boolean> readyRef = new AtomicReference<Boolean>(false);
                    final AtomicReference<Boolean> geckoRef = new AtomicReference<Boolean>(false);
                    final CountDownLatch stepLatch = new CountDownLatch(1);
                    mMainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            BrowserController.TabSession t = tabOverride != null ? tabOverride : mHost.getTargetTab();
                            if (t == null) {
                                readyRef.set(true);
                            } else if (t.usingGecko) {
                                geckoRef.set(true);
                                readyRef.set(!t.isLoading || t.geckoFirstPaintDone);
                            } else {
                                readyRef.set(!t.isLoading);
                            }
                            stepLatch.countDown();
                        }
                    });
                    stepLatch.await(500, TimeUnit.MILLISECONDS);
                    if (readyRef.get()) {
                        if (geckoRef.get()) {
                            String rs = evaluateJsSync("(function(){try{return document.readyState||'';}catch(e){return '';}})()", 450);
                            if ("interactive".equals(rs) || "complete".equals(rs)) {
                                Thread.sleep(150);
                                break;
                            }
                        } else {
                            Thread.sleep(250);
                            break;
                        }
                    }
                    Thread.sleep(200);
                }
            } catch (Exception e) {
                Log.w(TAG, "Navigate settle-wait interrupted; continuing with current page state", e);
            }
        }

        mHost.emitLog("[NAV] Navigated -> " + targetUrl);
        if (!includeSnapshot) {
            JSONObject receipt = new JSONObject();
            try {
                BrowserController.TabSession cur = resolveTargetTab();
                receipt.put("ok", true);
                receipt.put("url", cur != null && cur.url != null ? cur.url : targetUrl);
                receipt.put("title", cur != null && cur.title != null ? cur.title : "");
                if (cur != null) receipt.put("tabId", cur.id);
            } catch (Exception ignored) {}
            return receipt;
        }
        return observeSync(mHost.isSomEnabled(), true, false);
    }

    public JSONObject clickRefSync(final String targetRef, final boolean useNativeMotionEvent) {
        JSONObject opts = new JSONObject();
        try {
            opts.put("ref", targetRef);
        } catch (Exception e) {
            Log.w(TAG, "Failed to encode click ref: " + targetRef, e);
        }
        return clickTargetSync(opts, useNativeMotionEvent);
    }

    private static final long ASYNC_CLICK_POLL_MAX_MS = 1400L;
    private static final long ASYNC_CLICK_POLL_INTERVAL_MS = 100L;
    public static final long HARDWARE_TAP_DURATION_MS = 28L;

    public static boolean isEditableTargetForSelection(JSONObject prep) {
        if (prep == null) return false;
        String tag = prep.optString("tag", "").toLowerCase(java.util.Locale.US).trim();
        if ("textarea".equals(tag)) return true;
        if ("input".equals(tag)) {
            String inputType = prep.optString("inputType", "text").toLowerCase(java.util.Locale.US).trim();
            return !"radio".equals(inputType)
                && !"checkbox".equals(inputType)
                && !"button".equals(inputType)
                && !"submit".equals(inputType)
                && !"reset".equals(inputType)
                && !"file".equals(inputType)
                && !"image".equals(inputType)
                && !"range".equals(inputType)
                && !"color".equals(inputType);
        }
        return false;
    }

    public static boolean isButtonLinkOrCardForAsyncPoll(JSONObject prep, JSONObject hit) {
        String tag = prep != null ? prep.optString("tag", "") : "";
        if (tag.isEmpty() && hit != null) {
            tag = hit.optString("tag", "");
        }
        tag = tag.toLowerCase(java.util.Locale.US).trim();
        if (tag.isEmpty()) {
            return true;
        }
        if ("textarea".equals(tag) || "select".equals(tag)) {
            return false;
        }
        if ("input".equals(tag)) {
            String inputType = prep != null ? prep.optString("inputType", "") : "";
            inputType = inputType.toLowerCase(java.util.Locale.US).trim();
            return "button".equals(inputType) || "submit".equals(inputType)
                || "image".equals(inputType) || "reset".equals(inputType);
        }
        return true;
    }

    static int findNewlyOpenedTabId(List<Integer> tabIdsBefore, List<Integer> tabIdsAfter) {
        if (tabIdsAfter == null || tabIdsAfter.isEmpty()) return -1;
        int opened = -1;
        for (Integer tid : tabIdsAfter) {
            if (tid != null && (tabIdsBefore == null || !tabIdsBefore.contains(tid))) {
                opened = tid;
            }
        }
        return opened;
    }

    public JSONObject clickTargetSync(final JSONObject targetOpts, final boolean useNativeMotionEvent) {
        final BrowserController.TabSession initialTab = resolveTargetTab();
        final String rawRef = targetOpts != null ? targetOpts.optString("ref", "") : "";
        final int crossFrameId = parseCrossFrameId(rawRef);
        if (crossFrameId > 0 && initialTab != null && initialTab.usingGecko && mHost != null && mHost.getGeckoRuntime() != null) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("action", "click");
                payload.put("ref", rawRef);
                JSONObject res = mHost.getGeckoRuntime().actInCrossOriginFrameSync(
                    initialTab.containerId, initialTab.url, isEffectiveTargetTabActive(), crossFrameId, payload, 3500L
                );
                mHost.emitLog("[CLICK-FRAME] [" + rawRef + "] -> " + (res.optBoolean("ok", false) ? "ok" : res.optString("error", "fail")));
                return res;
            } catch (Exception e) {
                JSONObject err = new JSONObject();
                try { err.put("ok", false); err.put("error", e.getMessage()); } catch (Exception ignored) {}
                return err;
            }
        }

        ensureDesktopOverviewIfZoomedSync();
        ensureBridgeInjectedSync();
        try {
            String prepExpr = "(function(){ return JSON.stringify(window.__acidBridge.prepareClick(" +
                (targetOpts != null ? targetOpts.toString() : "{}") + ")); })()";
            String prepRaw = evaluateBridgeCallWithRetry(prepExpr, 4000);
            JSONObject prep = new JSONObject(prepRaw);
            if (!prep.optBoolean("ok", false)) {
                return prep;
            }

            final double cssX = prep.optDouble("cssX", 0);
            final double cssY = prep.optDouble("cssY", 0);
            final double prepVvWidth = prep.optDouble("vvWidth", 0);
            final String targetRef = prep.optString("ref", "target");
            final String label = prep.optString("label", "");
            final int revBefore = prep.optInt("revisionBefore", 0);
            final String urlBefore = prep.optString("urlBefore", "");
            final String activeBefore = prep.optString("activeTagBefore", "") + "#" + prep.optString("activeIdBefore", "");
            final boolean occluded = prep.optBoolean("occluded", false);
            final boolean reResolved = prep.optBoolean("re_resolved", false);
            final String matchedBy = prep.optString("matchedBy", "ref");
            final JSONObject hit = prep.optJSONObject("hit") != null ? prep.optJSONObject("hit") : new JSONObject();
            final BrowserController.TabSession tabOverride = mTargetTabOverride.get();

            final List<Integer> tabIdsBefore = mHost != null ? mHost.getTabIds() : java.util.Collections.<Integer>emptyList();
            final BrowserController.TabSession activeTabBefore = mHost != null ? mHost.getActiveTab() : null;
            final int activeTabIdBefore = activeTabBefore != null ? activeTabBefore.id : -1;
            final String targetTabUrlBefore = initialTab != null && initialTab.url != null ? initialTab.url : "";
            final boolean targetTabLoadingBefore = initialTab != null && initialTab.isLoading;

            boolean isForeground = isEffectiveTargetTabActive();
            final boolean[] outOfViewBoundsRef = new boolean[] { false };
            if (useNativeMotionEvent && isForeground) {
                if (mHost != null) mHost.notifyAiSyntheticClick();
                final AtomicReference<Float> viewXRef = new AtomicReference<Float>(0f);
                final AtomicReference<Float> viewYRef = new AtomicReference<Float>(0f);
                final boolean[] dispatchedRef = new boolean[] { false };
                final boolean[] isGeckoTapRef = new boolean[] { false };

                Runnable tapTask = new Runnable() {
                    @Override
                    public void run() {
                        BrowserController.TabSession activeTab = tabOverride != null ? tabOverride : mHost.getTargetTab();
                        if (activeTab == null) return;
                        if (activeTab.usingGecko) {
                            View gv = mHost.getGeckoTouchView(activeTab);
                            if (gv == null) return;
                            isGeckoTapRef[0] = true;
                            float scale = (prepVvWidth > 1.0 && gv.getWidth() > 0)
                                ? (float) (gv.getWidth() / prepVvWidth)
                                : getSafeWebViewScale(null);
                            final float vx = (float) (cssX * scale);
                            final float vy = (float) (cssY * scale);
                            viewXRef.set(vx);
                            viewYRef.set(vy);
                            if (vx < 0f || vy < 0f
                                || (gv.getWidth() > 0 && vx >= gv.getWidth())
                                || (gv.getHeight() > 0 && vy >= gv.getHeight())) {
                                outOfViewBoundsRef[0] = true;
                                return;
                            }
                            AgentOverlayView overlay = mHost.getOverlayView();
                            boolean pulseForeground = isForeground && (mHost == null || mHost.getActiveTab() == activeTab);
                            if (overlay != null && pulseForeground) {
                                overlay.showClickPulse(vx, vy, "[" + targetRef + "] " + label, true);
                            }
                            dispatchHardwareMotionTap(gv, vx, vy);
                            dispatchedRef[0] = true;
                        } else if (activeTab.webView != null) {
                            WebView wv = activeTab.webView;
                            float scale = getSafeWebViewScale(wv);
                            final float vx = (float) (cssX * scale);
                            final float vy = (float) (cssY * scale);
                            viewXRef.set(vx);
                            viewYRef.set(vy);
                            if (vx < 0f || vy < 0f
                                || (wv.getWidth() > 0 && vx >= wv.getWidth())
                                || (wv.getHeight() > 0 && vy >= wv.getHeight())) {
                                outOfViewBoundsRef[0] = true;
                                return;
                            }

                            AgentOverlayView overlay = mHost.getOverlayView();
                            boolean pulseForeground = isForeground && (mHost == null || mHost.getActiveTab() == activeTab);
                            if (overlay != null && pulseForeground) {
                                overlay.showClickPulse(vx, vy, "[" + targetRef + "] " + label, true);
                            }
                            dispatchHardwareMotionTap(wv, vx, vy);
                            dispatchedRef[0] = true;
                        }
                    }
                };

                if (isMainLooper()) {
                    tapTask.run();
                } else {
                    final CountDownLatch tapLatch = new CountDownLatch(1);
                    mMainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                tapTask.run();
                            } catch (Throwable t) {
                                Log.w(TAG, "Native motion tap failed on UI thread: " + t.getMessage());
                            } finally {
                                tapLatch.countDown();
                            }
                        }
                    });
                    try {
                        tapLatch.await(2000, TimeUnit.MILLISECONDS);
                        if (dispatchedRef[0]) {
                            Thread.sleep(150);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }

                if (!dispatchedRef[0] && !outOfViewBoundsRef[0]) {
                    return new JSONObject("{\"ok\":false,\"error\":\"NO_TARGET_TAB\"}");
                }
                if (dispatchedRef[0]) {
                    ensureDesktopOverviewIfZoomedSync();

                    List<Integer> tabIdsAfter = mHost != null ? mHost.getTabIds() : java.util.Collections.<Integer>emptyList();
                    BrowserController.TabSession activeTabAfter = mHost != null ? mHost.getActiveTab() : null;
                    int activeTabIdAfter = activeTabAfter != null ? activeTabAfter.id : -1;
                    int openedTabId = findNewlyOpenedTabId(tabIdsBefore, tabIdsAfter);
                    boolean tabOpened = openedTabId > 0 || tabIdsAfter.size() > tabIdsBefore.size();
                    boolean activeTabChanged = activeTabIdBefore > 0 && activeTabIdAfter > 0 && activeTabIdAfter != activeTabIdBefore;
                    String targetTabUrlAfter = initialTab != null && initialTab.url != null ? initialTab.url : "";
                    boolean targetTabLoadingAfter = initialTab != null && initialTab.isLoading;
                    boolean tabUrlChanged = !targetTabUrlBefore.isEmpty() && !targetTabUrlAfter.isEmpty()
                        && !targetTabUrlBefore.equals(targetTabUrlAfter);
                    boolean navigationStarted = tabUrlChanged || (targetTabLoadingAfter && !targetTabLoadingBefore);

                    int revAfter = revBefore;
                    String urlAfter = urlBefore;
                    String activeAfter = activeBefore;
                    if (!tabOpened && !activeTabChanged) {
                        long stateTimeout = (initialTab != null && initialTab.isLoading) ? 900L : 2000L;
                        String clearPrefix = !isEditableTargetForSelection(prep)
                            ? "if(window.__acidBridge&&window.__acidBridge.clearAccidentalSelection){window.__acidBridge.clearAccidentalSelection({ref:" + JSONObject.quote(targetRef) + "});} "
                            : "";
                        String stateRaw = evaluateJsSync("(function(){ " + clearPrefix + "return window.__acidBridge && window.__acidBridge.getState ? JSON.stringify(window.__acidBridge.getState()) : '{}'; })()", stateTimeout);
                        JSONObject stateAfter = (stateRaw != null && stateRaw.startsWith("{"))
                            ? new JSONObject(stateRaw)
                            : new JSONObject();
                        revAfter = stateAfter.optInt("revision", revBefore);
                        urlAfter = stateAfter.optString("url", urlBefore);
                        activeAfter = stateAfter.optString("activeTag", "") + "#" + stateAfter.optString("activeId", "");
                    }

                    boolean domChanged = (revAfter > revBefore);
                    boolean urlChanged = (!urlBefore.isEmpty() && !urlBefore.equals(urlAfter)) || tabUrlChanged;
                    boolean focusChanged = !activeBefore.equals(activeAfter);
                    boolean immediateChanged = domChanged || urlChanged || focusChanged || tabOpened || activeTabChanged || navigationStarted;

                    // Only poll lightly for async window.open when target is a button/link/card and effect.changed == false.
                    if (!immediateChanged && isButtonLinkOrCardForAsyncPoll(prep, hit)
                        && !isMainLooper() && mHost != null) {
                        long pollStart = nowMs();
                        boolean checked200MsState = false;
                        while (nowMs() - pollStart < ASYNC_CLICK_POLL_MAX_MS) {
                            try {
                                Thread.sleep(ASYNC_CLICK_POLL_INTERVAL_MS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                            tabIdsAfter = mHost.getTabIds();
                            openedTabId = findNewlyOpenedTabId(tabIdsBefore, tabIdsAfter);
                            tabOpened = openedTabId > 0 || tabIdsAfter.size() > tabIdsBefore.size();
                            activeTabAfter = mHost.getActiveTab();
                            activeTabIdAfter = activeTabAfter != null ? activeTabAfter.id : -1;
                            activeTabChanged = activeTabIdBefore > 0 && activeTabIdAfter > 0 && activeTabIdAfter != activeTabIdBefore;
                            targetTabUrlAfter = initialTab != null && initialTab.url != null ? initialTab.url : "";
                            targetTabLoadingAfter = initialTab != null && initialTab.isLoading;
                            tabUrlChanged = !targetTabUrlBefore.isEmpty() && !targetTabUrlAfter.isEmpty()
                                && !targetTabUrlBefore.equals(targetTabUrlAfter);
                            navigationStarted = tabUrlChanged || (targetTabLoadingAfter && !targetTabLoadingBefore);
                            if (tabOpened || activeTabChanged || tabUrlChanged || navigationStarted) {
                                if (tabUrlChanged) urlChanged = true;
                                break;
                            }
                            if (!checked200MsState && (nowMs() - pollStart) >= 200L) {
                                checked200MsState = true;
                                long midTimeout = (initialTab != null && initialTab.isLoading) ? 400L : 800L;
                                String midRaw = evaluateJsSync("(function(){ return window.__acidBridge && window.__acidBridge.getState ? JSON.stringify(window.__acidBridge.getState()) : '{}'; })()", midTimeout);
                                if (midRaw != null && midRaw.startsWith("{")) {
                                    JSONObject midState = new JSONObject(midRaw);
                                    revAfter = midState.optInt("revision", revBefore);
                                    urlAfter = midState.optString("url", urlBefore);
                                    domChanged = (revAfter > revBefore);
                                    urlChanged = (!urlBefore.isEmpty() && !urlBefore.equals(urlAfter)) || tabUrlChanged;
                                    if (domChanged || urlChanged) {
                                        break;
                                    }
                                }
                            }
                        }
                    }

                    boolean effectChanged = domChanged || urlChanged || focusChanged || tabOpened || activeTabChanged || navigationStarted;
                    String strategy = isGeckoTapRef[0] ? "GECKOVIEW_NATIVE_MOTION_EVENT" : "ANDROID_NATIVE_MOTION_EVENT";

                    // Self-healing fallback: if hardware touch yielded effect.changed == false (e.g. wide desktop viewport offset),
                    // automatically fall back once to JS human-like event sequence click.
                    if (!effectChanged && !occluded) {
                        if (mHost != null) mHost.notifyAiSyntheticClick();
                        String fallbackRaw = evaluateBridgeCallWithRetry(
                            "(function(){ return JSON.stringify(window.__acidBridge.jsClick(" +
                            (targetOpts != null ? targetOpts.toString() : "{}") + ")); })()",
                            3000
                        );
                        if (fallbackRaw != null && fallbackRaw.startsWith("{")) {
                            JSONObject fbRes = new JSONObject(fallbackRaw);
                            JSONObject fbEff = fbRes.optJSONObject("effect");
                            int fbMutations = fbEff != null ? fbEff.optInt("dom_mutations", 0) : 0;
                            boolean fbUrlChanged = fbEff != null && fbEff.optBoolean("url_changed", false);
                            boolean fbFocusChanged = fbEff != null && fbEff.optBoolean("focus_changed", false);
                            tabIdsAfter = mHost != null ? mHost.getTabIds() : tabIdsAfter;
                            openedTabId = findNewlyOpenedTabId(tabIdsBefore, tabIdsAfter);
                            tabOpened = openedTabId > 0 || tabIdsAfter.size() > tabIdsBefore.size();
                            activeTabAfter = mHost != null ? mHost.getActiveTab() : activeTabAfter;
                            activeTabIdAfter = activeTabAfter != null ? activeTabAfter.id : -1;
                            activeTabChanged = activeTabIdBefore > 0 && activeTabIdAfter > 0 && activeTabIdAfter != activeTabIdBefore;
                            targetTabUrlAfter = initialTab != null && initialTab.url != null ? initialTab.url : "";
                            targetTabLoadingAfter = initialTab != null && initialTab.isLoading;
                            tabUrlChanged = !targetTabUrlBefore.isEmpty() && !targetTabUrlAfter.isEmpty()
                                && !targetTabUrlBefore.equals(targetTabUrlAfter);
                            navigationStarted = tabUrlChanged || (targetTabLoadingAfter && !targetTabLoadingBefore);
                            if (fbMutations > 0) {
                                domChanged = true;
                                revAfter = Math.max(revAfter, revBefore + fbMutations);
                            }
                            if (fbUrlChanged || tabUrlChanged) urlChanged = true;
                            if (fbFocusChanged) focusChanged = true;
                            if (domChanged || urlChanged || focusChanged || tabOpened || activeTabChanged || navigationStarted) {
                                effectChanged = true;
                                strategy = "DOM_SYNTHETIC_FALLBACK";
                            }
                        }
                    }

                    mHost.emitLog("[CLICK] [" + targetRef + "] \"" + label + "\" @(" +
                        Math.round(viewXRef.get()) + "," + Math.round(viewYRef.get()) + ")" +
                        (reResolved ? " (re-resolved via " + matchedBy + ")" : "") +
                        (openedTabId > 0 ? " (opened_tab_id=" + openedTabId + ")" : ""));

                    JSONObject effect = new JSONObject();
                    effect.put("changed", effectChanged);
                    effect.put("dom_mutations", Math.max(0, revAfter - revBefore));
                    effect.put("url_changed", urlChanged);
                    effect.put("focus_changed", focusChanged);
                    effect.put("tab_opened", tabOpened);
                    effect.put("active_tab_changed", activeTabChanged);
                    effect.put("navigation_started", navigationStarted);
                    if (openedTabId > 0) {
                        effect.put("opened_tab_id", openedTabId);
                    }

                    hit.put("strategy", strategy);
                    hit.put("ref", targetRef);
                    hit.put("occluded", occluded);
                    hit.put("ok", true);

                    boolean verified = effectChanged && !occluded;

                    JSONObject receipt = new JSONObject();
                    receipt.put("ok", true);
                    receipt.put("ref", targetRef);
                    receipt.put("label", label);
                    receipt.put("verified", verified);
                    receipt.put("re_resolved", reResolved);
                    receipt.put("matchedBy", matchedBy);
                    if (openedTabId > 0) {
                        receipt.put("opened_tab_id", openedTabId);
                    }
                    receipt.put("hit", hit);
                    receipt.put("effect", effect);
                    if (!verified) {
                        if (occluded) {
                            receipt.put("hint", "目标元素中心点被上层其他浮层或弹窗遮挡 (occluded=true)，请先关闭遮挡层");
                        } else {
                            receipt.put("hint", "点击已派发，但页面未检测到DOM变动、URL变化或焦点切换 (effect.changed=false)，可能该元素无动作绑定或处于禁用状态");
                        }
                    }
                    return receipt;
                }
            }
            {
                if (mHost != null) mHost.notifyAiSyntheticClick();
                String jsRaw = evaluateBridgeCallWithRetry(
                    "(function(){ return JSON.stringify(window.__acidBridge.jsClick(" +
                    (targetOpts != null ? targetOpts.toString() : "{}") + ")); })()",
                    3000
                );
                ensureDesktopOverviewIfZoomedSync();
                JSONObject jsRes = new JSONObject(jsRaw);
                if (outOfViewBoundsRef[0]) {
                    jsRes.put("outOfViewFallback", true);
                }
                List<Integer> tabIdsAfter = mHost != null ? mHost.getTabIds() : java.util.Collections.<Integer>emptyList();
                BrowserController.TabSession activeTabAfter = mHost != null ? mHost.getActiveTab() : null;
                int activeTabIdAfter = activeTabAfter != null ? activeTabAfter.id : -1;
                int openedTabId = findNewlyOpenedTabId(tabIdsBefore, tabIdsAfter);
                boolean tabOpened = openedTabId > 0 || tabIdsAfter.size() > tabIdsBefore.size();
                boolean activeTabChanged = activeTabIdBefore > 0 && activeTabIdAfter > 0 && activeTabIdAfter != activeTabIdBefore;
                String targetTabUrlAfter = initialTab != null && initialTab.url != null ? initialTab.url : "";
                boolean targetTabLoadingAfter = initialTab != null && initialTab.isLoading;
                boolean tabUrlChanged = !targetTabUrlBefore.isEmpty() && !targetTabUrlAfter.isEmpty()
                    && !targetTabUrlBefore.equals(targetTabUrlAfter);
                boolean navigationStarted = tabUrlChanged || (targetTabLoadingAfter && !targetTabLoadingBefore);

                JSONObject eff = jsRes.optJSONObject("effect");
                int jsMutations = eff != null ? eff.optInt("dom_mutations", 0) : 0;
                boolean jsUrlChanged = eff != null && eff.optBoolean("url_changed", false);
                boolean jsFocusChanged = eff != null && eff.optBoolean("focus_changed", false);
                boolean domChanged = jsMutations > 0;
                boolean urlChanged = jsUrlChanged || tabUrlChanged;
                boolean focusChanged = jsFocusChanged;
                int revAfter = revBefore + jsMutations;
                boolean immediateChanged = domChanged || urlChanged || focusChanged || tabOpened || activeTabChanged || navigationStarted;

                if (!immediateChanged && isButtonLinkOrCardForAsyncPoll(prep, hit)
                    && !isMainLooper() && mHost != null) {
                    long pollStart = nowMs();
                    boolean checked200MsState = false;
                    while (nowMs() - pollStart < ASYNC_CLICK_POLL_MAX_MS) {
                        try {
                            Thread.sleep(ASYNC_CLICK_POLL_INTERVAL_MS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        tabIdsAfter = mHost.getTabIds();
                        openedTabId = findNewlyOpenedTabId(tabIdsBefore, tabIdsAfter);
                        tabOpened = openedTabId > 0 || tabIdsAfter.size() > tabIdsBefore.size();
                        activeTabAfter = mHost.getActiveTab();
                        activeTabIdAfter = activeTabAfter != null ? activeTabAfter.id : -1;
                        activeTabChanged = activeTabIdBefore > 0 && activeTabIdAfter > 0 && activeTabIdAfter != activeTabIdBefore;
                        targetTabUrlAfter = initialTab != null && initialTab.url != null ? initialTab.url : "";
                        targetTabLoadingAfter = initialTab != null && initialTab.isLoading;
                        tabUrlChanged = !targetTabUrlBefore.isEmpty() && !targetTabUrlAfter.isEmpty()
                            && !targetTabUrlBefore.equals(targetTabUrlAfter);
                        navigationStarted = tabUrlChanged || (targetTabLoadingAfter && !targetTabLoadingBefore);
                        if (tabOpened || activeTabChanged || tabUrlChanged || navigationStarted) {
                            if (tabUrlChanged) urlChanged = true;
                            break;
                        }
                        if (!checked200MsState && (nowMs() - pollStart) >= 200L) {
                            checked200MsState = true;
                            long midTimeout = (initialTab != null && initialTab.isLoading) ? 400L : 800L;
                            String midRaw = evaluateJsSync("(function(){ return window.__acidBridge && window.__acidBridge.getState ? JSON.stringify(window.__acidBridge.getState()) : '{}'; })()", midTimeout);
                            if (midRaw != null && midRaw.startsWith("{")) {
                                JSONObject midState = new JSONObject(midRaw);
                                revAfter = midState.optInt("revision", revBefore);
                                String midUrl = midState.optString("url", urlBefore);
                                domChanged = (revAfter > revBefore);
                                urlChanged = (!urlBefore.isEmpty() && !urlBefore.equals(midUrl)) || tabUrlChanged;
                                if (domChanged || urlChanged) {
                                    break;
                                }
                            }
                        }
                    }
                }

                if (tabOpened || activeTabChanged || navigationStarted || domChanged || urlChanged || focusChanged) {
                    if (eff == null) {
                        eff = new JSONObject();
                        jsRes.put("effect", eff);
                    }
                    eff.put("changed", true);
                    eff.put("tab_opened", tabOpened);
                    eff.put("active_tab_changed", activeTabChanged);
                    eff.put("navigation_started", navigationStarted);
                    eff.put("focus_changed", focusChanged);
                    if (domChanged) {
                        eff.put("dom_mutations", Math.max(jsMutations, revAfter - revBefore));
                    }
                    if (tabUrlChanged || urlChanged) eff.put("url_changed", true);
                    if (openedTabId > 0) {
                        eff.put("opened_tab_id", openedTabId);
                        jsRes.put("opened_tab_id", openedTabId);
                    }
                    jsRes.put("verified", !occluded);
                    if (!occluded) {
                        jsRes.remove("hint");
                    }
                }
                mHost.emitLog("[CLICK] JS-Synthetic [" + targetRef + "] \"" + label + "\"" +
                    (reResolved ? " (re-resolved via " + matchedBy + ")" : "") +
                    (openedTabId > 0 ? " (opened_tab_id=" + openedTabId + ")" : ""));
                return jsRes;
            }
        } catch (Exception e) {
            Log.e(TAG, "clickTargetSync failed for " + (targetOpts != null ? targetOpts.toString() : "{}"), e);
            JSONObject err = new JSONObject();
            try {
                err.put("ok", false);
                err.put("error", e.getMessage());
            } catch (Exception ee) {
                Log.w(TAG, "Failed to encode click error payload", ee);
            }
            return err;
        }
    }

    private float getDisplayDensity() {
        float density = 0f;
        if (mContext != null && mContext.getResources() != null
            && mContext.getResources().getDisplayMetrics() != null) {
            density = mContext.getResources().getDisplayMetrics().density;
        }
        return density > 0.01f ? density : 1.0f;
    }

    private float getSafeWebViewScale(final WebView wv) {
        if (wv == null) {
            return getDisplayDensity();
        }
        float scale = 0f;
        if (isMainLooper()) {
            try {
                scale = wv.getScale();
            } catch (Throwable ignored) {}
        } else if (mMainHandler != null) {
            final float[] scaleRef = new float[] { 0f };
            final CountDownLatch latch = new CountDownLatch(1);
            boolean posted = false;
            try {
                posted = mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            scaleRef[0] = wv.getScale();
                        } catch (Throwable ignored) {
                        } finally {
                            latch.countDown();
                        }
                    }
                });
            } catch (Throwable ignored) {}
            if (posted) {
                try {
                    latch.await(1500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                scale = scaleRef[0];
            }
        }
        return scale > 0.01f ? scale : getDisplayDensity();
    }

    private int getDisplayWidthPx() {
        if (mContext != null && mContext.getResources() != null && mContext.getResources().getDisplayMetrics() != null) {
            return mContext.getResources().getDisplayMetrics().widthPixels;
        }
        return 0;
    }

    public JSONObject clickCoordinateSync(final float viewX, final float viewY) {
        if (mHost != null) mHost.notifyAiSyntheticClick();
        final boolean isForeground = isEffectiveTargetTabActive();
        final BrowserController.TabSession tabOverride = mTargetTabOverride.get();
        final float[] scaleRef = new float[] { getSafeWebViewScale(null) };
        final int[] viewWidthRef = new int[] { getDisplayWidthPx() };
        final boolean[] hasTabRef = new boolean[] { false };
        final boolean[] isGeckoRef = new boolean[] { false };
        final boolean[] geckoTappedRef = new boolean[] { false };
        if (isMainLooper() || mMainHandler == null) {
            BrowserController.TabSession targetTab = tabOverride != null ? tabOverride : mHost.getTargetTab();
            if (targetTab != null && targetTab.usingGecko) {
                hasTabRef[0] = true;
                isGeckoRef[0] = true;
                View geckoView = mHost.getGeckoTouchView(targetTab);
                if (geckoView != null && geckoView.getWidth() > 0) {
                    viewWidthRef[0] = geckoView.getWidth();
                }
                if (isForeground && geckoView != null) {
                    AgentOverlayView overlay = mHost.getOverlayView();
                    boolean pulseForeground = (mHost == null || mHost.getActiveTab() == targetTab);
                    if (overlay != null && pulseForeground) {
                        overlay.showClickPulse(viewX, viewY, "(" + Math.round(viewX) + "," + Math.round(viewY) + ")", true);
                    }
                    dispatchHardwareMotionTap(geckoView, viewX, viewY);
                    geckoTappedRef[0] = true;
                }
            } else if (targetTab != null && targetTab.webView != null) {
                hasTabRef[0] = true;
                scaleRef[0] = getSafeWebViewScale(targetTab.webView);
                if (targetTab.webView.getWidth() > 0) {
                    viewWidthRef[0] = targetTab.webView.getWidth();
                }
                if (isForeground) {
                    AgentOverlayView overlay = mHost.getOverlayView();
                    boolean pulseForeground = (mHost == null || mHost.getActiveTab() == targetTab);
                    if (overlay != null && pulseForeground) {
                        overlay.showClickPulse(viewX, viewY, "(" + Math.round(viewX) + "," + Math.round(viewY) + ")", true);
                    }
                    dispatchHardwareMotionTap(targetTab.webView, viewX, viewY);
                }
            }
        } else {
            final CountDownLatch latch = new CountDownLatch(1);
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        BrowserController.TabSession targetTab = tabOverride != null ? tabOverride : mHost.getTargetTab();
                        if (targetTab != null && targetTab.usingGecko) {
                            hasTabRef[0] = true;
                            isGeckoRef[0] = true;
                            View geckoView = mHost.getGeckoTouchView(targetTab);
                            if (geckoView != null && geckoView.getWidth() > 0) {
                                viewWidthRef[0] = geckoView.getWidth();
                            }
                            if (isForeground && geckoView != null) {
                                AgentOverlayView overlay = mHost.getOverlayView();
                                boolean pulseForeground = (mHost == null || mHost.getActiveTab() == targetTab);
                                if (overlay != null && pulseForeground) {
                                    overlay.showClickPulse(viewX, viewY, "(" + Math.round(viewX) + "," + Math.round(viewY) + ")", true);
                                }
                                dispatchHardwareMotionTap(geckoView, viewX, viewY);
                                geckoTappedRef[0] = true;
                            }
                        } else if (targetTab != null && targetTab.webView != null) {
                            hasTabRef[0] = true;
                            scaleRef[0] = getSafeWebViewScale(targetTab.webView);
                            if (targetTab.webView.getWidth() > 0) {
                                viewWidthRef[0] = targetTab.webView.getWidth();
                            }
                            if (isForeground) {
                                AgentOverlayView overlay = mHost.getOverlayView();
                                boolean pulseForeground = (mHost == null || mHost.getActiveTab() == targetTab);
                                if (overlay != null && pulseForeground) {
                                    overlay.showClickPulse(viewX, viewY, "(" + Math.round(viewX) + "," + Math.round(viewY) + ")", true);
                                }
                                dispatchHardwareMotionTap(targetTab.webView, viewX, viewY);
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Coordinate click failed on UI thread: " + t.getMessage());
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try {
                latch.await(2000, TimeUnit.MILLISECONDS);
                if (hasTabRef[0] && isForeground) {
                    Thread.sleep(100);
                }
            } catch (Exception e) {
                Log.w(TAG, "Coordinate click wait interrupted", e);
            }
        }
        if (!hasTabRef[0]) {
            JSONObject err = new JSONObject();
            try {
                err.put("ok", false);
                err.put("error", "NO_TARGET_TAB");
            } catch (Exception ignored) {}
            return err;
        }
        if (isGeckoRef[0]) {
            if (!geckoTappedRef[0]) {
                ensureBridgeInjectedSync();
                final float vwPx = viewWidthRef[0] > 0 ? (float) viewWidthRef[0] : 0f;
                final float fallbackScale = scaleRef[0];
                String bgRaw = evaluateJsSync(
                    "(function(){ var vw=" + vwPx + "; var iw=(window.visualViewport&&window.visualViewport.width)||window.innerWidth||document.documentElement.clientWidth||0; "
                    + "var sc=(vw>1&&iw>1)?(vw/iw):" + fallbackScale + "; "
                    + "var cx=" + viewX + "/sc, cy=" + viewY + "/sc; "
                    + "if (window.__acidBridge && window.__acidBridge.jsClickAt) { return JSON.stringify(window.__acidBridge.jsClickAt(cx, cy)); } "
                    + "var el=document.elementFromPoint(cx,cy); if(el&&el.click) el.click(); "
                    + "return JSON.stringify({ok:!!el,strategy:'GECKO_DOM_ELEMENT_FROM_POINT',cssX:cx,cssY:cy}); })()",
                    2500
                );
                mHost.emitLog("[CLICK] GeckoView Background Coordinate (" + Math.round(viewX) + ", " + Math.round(viewY) + ") [bg-jsClickAt]");
                try {
                    if (bgRaw != null && bgRaw.startsWith("{")) {
                        JSONObject res = new JSONObject(bgRaw);
                        res.put("viewX", Math.round(viewX));
                        res.put("viewY", Math.round(viewY));
                        return res;
                    }
                } catch (Exception ignored) {}
                JSONObject res = new JSONObject();
                try {
                    res.put("ok", true);
                    res.put("strategy", "GECKO_DOM_ELEMENT_FROM_POINT");
                    res.put("viewX", Math.round(viewX));
                    res.put("viewY", Math.round(viewY));
                } catch (Exception ignored) {}
                return res;
            }
            if (geckoTappedRef[0] && !isMainLooper()) {
                evaluateJsSync(
                    "(function(){ if(window.__acidBridge&&window.__acidBridge.clearAccidentalSelection){window.__acidBridge.clearAccidentalSelection();} return '{}'; })()",
                    450L
                );
            }
            mHost.emitLog("[CLICK] GeckoView Coordinate (" + Math.round(viewX) + ", " + Math.round(viewY) + ")");
            JSONObject res = new JSONObject();
            try {
                res.put("ok", true);
                res.put("strategy", "GECKOVIEW_RAW_COORDINATE");
                res.put("viewX", Math.round(viewX));
                res.put("viewY", Math.round(viewY));
            } catch (Exception e) {
                Log.w(TAG, "Failed to encode coordinate click receipt", e);
            }
            return res;
        }
        if (!isForeground) {
            ensureBridgeInjectedSync();
            float cssX = viewX / scaleRef[0];
            float cssY = viewY / scaleRef[0];
            evaluateJsSync(
                "(function(){ var x = " + cssX + ", y = " + cssY + "; "
                + "if (window.__acidBridge && window.__acidBridge.jsClickAt) { return JSON.stringify(window.__acidBridge.jsClickAt(x, y)); } "
                + "var doc = document; var el = doc.elementFromPoint(x, y); "
                + "while (el && el.tagName && el.tagName.toLowerCase() === 'iframe') { "
                + "  try { var r = el.getBoundingClientRect(); var idoc = el.contentDocument; "
                + "    if (!idoc) break; x -= (r.left + (el.clientLeft || 0)); y -= (r.top + (el.clientTop || 0)); "
                + "    doc = idoc; var inner = doc.elementFromPoint(x, y); if (!inner) break; el = inner; "
                + "  } catch(e){ break; } "
                + "} if (el && el.click) el.click(); return '{}'; })()",
                2000
            );
        }
        if (isForeground && !isMainLooper()) {
            evaluateJsSync(
                "(function(){ if(window.__acidBridge&&window.__acidBridge.clearAccidentalSelection){window.__acidBridge.clearAccidentalSelection();} return '{}'; })()",
                450L
            );
        }
        mHost.emitLog("[CLICK] Coordinate (" + Math.round(viewX) + ", " + Math.round(viewY) + ")" + (!isForeground ? " [bg-elementFromPoint]" : ""));
        ensureDesktopOverviewIfZoomedSync();
        JSONObject res = new JSONObject();
        try {
            res.put("ok", true);
            res.put("strategy", isForeground ? "ANDROID_RAW_COORDINATE" : "DOM_ELEMENT_FROM_POINT");
            res.put("viewX", Math.round(viewX));
            res.put("viewY", Math.round(viewY));
        } catch (Exception e) {
            Log.w(TAG, "Failed to encode coordinate click receipt", e);
        }
        return res;
    }

    private void dispatchHardwareMotionTap(final View targetView, final float x, final float y) {
        if (mHost != null) {
            mHost.notifyAiSyntheticClick();
        }
        final long upTime = nowMs();
        final long downTime = Math.max(0L, upTime - HARDWARE_TAP_DURATION_MS);
        final MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[] {
            new MotionEvent.PointerProperties()
        };
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        final MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[] {
            new MotionEvent.PointerCoords()
        };
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = 1.0f;
        coords[0].size = 0.1f;

        MotionEvent down = MotionEvent.obtain(
            downTime, downTime, MotionEvent.ACTION_DOWN,
            1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        );
        targetView.dispatchTouchEvent(down);
        down.recycle();

        MotionEvent up = MotionEvent.obtain(
            downTime, upTime, MotionEvent.ACTION_UP,
            1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        );
        targetView.dispatchTouchEvent(up);
        up.recycle();
    }

    public static final class DragStep {
        public final float x;
        public final float y;
        public final long delayMs;

        public DragStep(float x, float y, long delayMs) {
            this.x = x;
            this.y = y;
            this.delayMs = delayMs;
        }
    }

    public static final class HumanDragTrajectory {
        public final long startPauseMs;
        public final long endPauseMs;
        public final List<DragStep> steps;

        public HumanDragTrajectory(long startPauseMs, long endPauseMs, List<DragStep> steps) {
            this.startPauseMs = startPauseMs;
            this.endPauseMs = endPauseMs;
            this.steps = steps;
        }
    }

    public static double easeInOutCubic(double t) {
        if (t <= 0.0) return 0.0;
        if (t >= 1.0) return 1.0;
        return t < 0.5 ? 4.0 * t * t * t : 1.0 - Math.pow(-2.0 * t + 2.0, 3.0) / 2.0;
    }

    public static HumanDragTrajectory buildHumanDragTrajectory(
        float fromX,
        float fromY,
        float toX,
        float toY,
        long durationMs,
        Random rng
    ) {
        Random r = rng != null ? rng : new Random();
        long effDuration = Math.max(120L, Math.min(3000L, durationMs));
        int stepCount = Math.max(22, Math.min(36, (int) Math.round(effDuration / 24.0)));
        long startPauseMs = 45L + r.nextInt(41);
        long endPauseMs = 60L + r.nextInt(61);
        long moveBudget = Math.max(stepCount * 5L, effDuration - startPauseMs - endPauseMs);

        double dx = toX - fromX;
        double dy = toY - fromY;
        double dist = Math.hypot(dx, dy);
        double arcAmp = dist >= 20.0 ? ((r.nextBoolean() ? 1.0 : -1.0) * (1.2 + r.nextDouble() * 1.8)) : 0.0;
        double overshootPx = dist >= 12.0 ? (1.5 + r.nextDouble() * 1.0) : 0.0;
        double ux = dist > 0.001 ? dx / dist : 0.0;
        double uy = dist > 0.001 ? dy / dist : 0.0;

        double[] weights = new double[stepCount];
        double weightSum = 0.0;
        for (int i = 0; i < stepCount; i++) {
            weights[i] = 0.7 + r.nextDouble() * 0.65;
            weightSum += weights[i];
        }

        List<DragStep> steps = new ArrayList<DragStep>(stepCount);
        for (int i = 1; i <= stepCount; i++) {
            double t = (double) i / (double) stepCount;
            double eased = easeInOutCubic(t);
            double cx = fromX + dx * eased;
            double cy = fromY + dy * eased;
            if (i < stepCount) {
                double arc = arcAmp * Math.sin(Math.PI * t);
                double jitterY = (r.nextDouble() * 3.0) - 1.5;
                cy += arc + jitterY;
                if (overshootPx > 0.0 && t >= 0.82 && i <= stepCount - 2) {
                    double overRatio = Math.sin(((t - 0.82) / 0.18) * Math.PI);
                    cx += ux * overshootPx * overRatio;
                    cy += uy * overshootPx * overRatio;
                }
            } else {
                cx = toX;
                cy = toY;
            }
            long stepDelay = Math.max(4L, Math.round((weights[i - 1] / weightSum) * moveBudget));
            steps.add(new DragStep((float) cx, (float) cy, stepDelay));
        }
        return new HumanDragTrajectory(startPauseMs, endPauseMs, steps);
    }

    private static void dispatchHardwareFingerMotion(
        final View targetView,
        final long downTime,
        final long eventTime,
        final int action,
        final float x,
        final float y,
        final float pressure
    ) {
        final MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[] {
            new MotionEvent.PointerProperties()
        };
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        final MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[] {
            new MotionEvent.PointerCoords()
        };
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = pressure;
        coords[0].size = 0.1f;

        MotionEvent ev = MotionEvent.obtain(
            downTime, eventTime, action,
            1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        );
        targetView.dispatchTouchEvent(ev);
        ev.recycle();
    }

    public JSONObject dragCoordinateSync(
        final float fromViewX,
        final float fromViewY,
        final float toViewX,
        final float toViewY,
        long durationMs
    ) {
        if (mHost != null) mHost.notifyAiSyntheticClick();
        final long effDuration = Math.max(120L, Math.min(3000L, durationMs));
        final boolean isForeground = isEffectiveTargetTabActive();
        final BrowserController.TabSession tabOverride = mTargetTabOverride.get();
        if (!isForeground) {
            final BrowserController.TabSession bgTab = tabOverride != null ? tabOverride : (mHost != null ? mHost.getTargetTab() : null);
            if (bgTab == null || (!bgTab.usingGecko && bgTab.webView == null)) {
                JSONObject err = new JSONObject();
                try { err.put("ok", false); err.put("error", "NO_TARGET_TAB"); } catch (Exception ignored) {}
                return err;
            }
            ensureBridgeInjectedSync();
            final float fallbackScale = bgTab.usingGecko
                ? getDisplayDensity()
                : getSafeWebViewScale(bgTab.webView);
            final float viewWidthPx = getDisplayWidthPx();
            String dragScript = "var vw=" + viewWidthPx + "; var iw=(window.visualViewport&&window.visualViewport.width)||window.innerWidth||document.documentElement.clientWidth||0; "
                + "var sc=(vw>1&&iw>1)?(vw/iw):" + fallbackScale + "; "
                + "if (window.__acidBridge && typeof window.__acidBridge.jsDragAsync === 'function') { "
                + "  return await window.__acidBridge.jsDragAsync("
                + fromViewX + "/sc," + fromViewY + "/sc," + toViewX + "/sc," + toViewY + "/sc," + effDuration + "); "
                + "} "
                + "if (window.__acidBridge && typeof window.__acidBridge.jsDrag === 'function') { "
                + "  return window.__acidBridge.jsDrag("
                + fromViewX + "/sc," + fromViewY + "/sc," + toViewX + "/sc," + toViewY + "/sc," + effDuration + "); "
                + "} "
                + "return {ok:false,error:'BRIDGE_UNAVAILABLE'};";
            long evalTimeout = Math.max(4000L, effDuration + 2500L);
            String dragRaw = evaluateJsAsync(dragScript, evalTimeout);
            JSONObject parsedDrag = unwrapAsyncBridgeResult(dragRaw);
            if (parsedDrag != null && "BRIDGE_UNAVAILABLE".equals(parsedDrag.optString("error", ""))) {
                injectBridgeScriptSync();
                dragRaw = evaluateJsAsync(dragScript, evalTimeout);
                parsedDrag = unwrapAsyncBridgeResult(dragRaw);
            }
            if (mHost != null) {
                mHost.emitLog("[DRAG-BG] (" + Math.round(fromViewX) + "," + Math.round(fromViewY) + ") -> ("
                    + Math.round(toViewX) + "," + Math.round(toViewY) + ") " + effDuration + "ms");
            }
            if (parsedDrag != null) {
                try {
                    parsedDrag.put("fromViewX", Math.round(fromViewX));
                    parsedDrag.put("fromViewY", Math.round(fromViewY));
                    parsedDrag.put("toViewX", Math.round(toViewX));
                    parsedDrag.put("toViewY", Math.round(toViewY));
                    parsedDrag.put("duration_ms", effDuration);
                } catch (Exception ignored) {}
                return parsedDrag;
            }
            JSONObject fallback = new JSONObject();
            try {
                fallback.put("ok", false);
                fallback.put("error", "BG_DRAG_FAILED");
                fallback.put("raw", dragRaw);
            } catch (Exception ignored) {}
            return fallback;
        }
        if (isMainLooper() || mMainHandler == null) {
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", "MAIN_LOOPER_UNSUPPORTED"); } catch (Exception ignored) {}
            return err;
        }
        final AtomicReference<View> targetViewRef = new AtomicReference<View>(null);
        final int[] targetTabIdRef = new int[] { -1 };
        final CountDownLatch findLatch = new CountDownLatch(1);
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    BrowserController.TabSession t = tabOverride != null ? tabOverride : mHost.getTargetTab();
                    if (t != null) {
                        targetTabIdRef[0] = t.id;
                        targetViewRef.set(t.usingGecko ? mHost.getGeckoTouchView(t) : t.webView);
                    }
                } finally {
                    findLatch.countDown();
                }
            }
        });
        try {
            findLatch.await(1500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", "INTERRUPTED"); } catch (Exception ignored) {}
            return err;
        }
        final View view = targetViewRef.get();
        if (view == null) {
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", "NO_TARGET_TAB"); } catch (Exception ignored) {}
            return err;
        }

        final HumanDragTrajectory trajectory = buildHumanDragTrajectory(
            fromViewX, fromViewY, toViewX, toViewY, effDuration, new Random()
        );
        final long downTime = nowMs();
        final CountDownLatch downLatch = new CountDownLatch(1);
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    AgentOverlayView overlay = mHost.getOverlayView();
                    BrowserController.TabSession activeNow = mHost != null ? mHost.getActiveTab() : null;
                    boolean pulseForeground = isForeground && (activeNow != null && activeNow.id == targetTabIdRef[0]);
                    if (overlay != null && pulseForeground) {
                        overlay.showClickPulse(fromViewX, fromViewY, "DRAG", true);
                    }
                    dispatchHardwareFingerMotion(
                        view, downTime, downTime, MotionEvent.ACTION_DOWN, fromViewX, fromViewY, 1.0f
                    );
                } finally {
                    downLatch.countDown();
                }
            }
        });
        try {
            downLatch.await(1000, TimeUnit.MILLISECONDS);
            Thread.sleep(trajectory.startPauseMs);
            for (final DragStep step : trajectory.steps) {
                Thread.sleep(step.delayMs);
                final CountDownLatch moveLatch = new CountDownLatch(1);
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            long now = nowMs();
                            dispatchHardwareFingerMotion(
                                view, downTime, now, MotionEvent.ACTION_MOVE, step.x, step.y, 0.96f
                            );
                        } finally {
                            moveLatch.countDown();
                        }
                    }
                });
                moveLatch.await(500, TimeUnit.MILLISECONDS);
            }
            Thread.sleep(trajectory.endPauseMs);
            final CountDownLatch upLatch = new CountDownLatch(1);
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        long now = nowMs();
                        dispatchHardwareFingerMotion(
                            view, downTime, now, MotionEvent.ACTION_UP, toViewX, toViewY, 1.0f
                        );
                    } finally {
                        upLatch.countDown();
                    }
                }
            });
            upLatch.await(1000, TimeUnit.MILLISECONDS);
            Thread.sleep(80);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        mHost.emitLog("[DRAG] (" + Math.round(fromViewX) + "," + Math.round(fromViewY) + ") -> ("
            + Math.round(toViewX) + "," + Math.round(toViewY) + ") " + effDuration + "ms (" + trajectory.steps.size() + " steps)");
        JSONObject res = new JSONObject();
        try {
            res.put("ok", true);
            res.put("strategy", "ANDROID_NATIVE_DRAG");
            res.put("tool_type", "FINGER");
            res.put("source", "TOUCHSCREEN");
            res.put("steps", trajectory.steps.size());
            res.put("fromViewX", Math.round(fromViewX));
            res.put("fromViewY", Math.round(fromViewY));
            res.put("toViewX", Math.round(toViewX));
            res.put("toViewY", Math.round(toViewY));
            res.put("duration_ms", effDuration);
        } catch (Exception ignored) {}
        return res;
    }

    private static JSONObject unwrapAsyncBridgeResult(String raw) {
        if (raw == null || !raw.trim().startsWith("{")) return null;
        try {
            JSONObject outer = new JSONObject(raw);
            if (outer.has("result") && outer.opt("result") instanceof JSONObject) {
                return outer.getJSONObject("result");
            }
            if (outer.has("ok") && !outer.optBoolean("ok", true)) {
                return outer;
            }
        } catch (Exception ignored) {}
        return null;
    }

    public JSONObject pressKeySync(String key, String targetRef) {
        final BrowserController.TabSession curTab = resolveTargetTab();
        int crossFrameId = parseCrossFrameId(targetRef);
        if (crossFrameId > 0 && curTab != null && curTab.usingGecko && mHost != null && mHost.getGeckoRuntime() != null) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("action", "press");
                payload.put("ref", targetRef);
                payload.put("key", key != null ? key : "Enter");
                JSONObject res = mHost.getGeckoRuntime().actInCrossOriginFrameSync(
                    curTab.containerId, curTab.url, isEffectiveTargetTabActive(), crossFrameId, payload, 3500L
                );
                mHost.emitLog("[PRESS-FRAME] " + key + " on [" + targetRef + "]");
                return res;
            } catch (Exception e) {
                JSONObject err = new JSONObject();
                try { err.put("ok", false); err.put("error", e.getMessage()); } catch (Exception ignored) {}
                return err;
            }
        }
        ensureBridgeInjectedSync();
        try {
            String expr = "(function(){ return JSON.stringify(window.__acidBridge.pressKey("
                + JSONObject.quote(key != null ? key : "Enter") + ","
                + (targetRef == null ? "null" : JSONObject.quote(targetRef)) + ")); })()";
            String raw = evaluateBridgeCallWithRetry(expr, 3500);
            mHost.emitLog("[PRESS] " + (key != null ? key : "Enter"));
            return new JSONObject(raw);
        } catch (Exception e) {
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", e.getMessage()); } catch (Exception ignored) {}
            return err;
        }
    }

    public JSONObject readPageSync(String selector, int maxChars, boolean includeLinks) {
        ensureBridgeInjectedSync();
        try {
            JSONObject opts = new JSONObject();
            if (selector != null && !selector.trim().isEmpty()) {
                opts.put("selector", selector.trim());
            }
            opts.put("maxChars", maxChars > 0 ? maxChars : 8000);
            opts.put("includeLinks", includeLinks);
            String expr = "(function(){ return (window.__acidBridge && window.__acidBridge.readPage) ? JSON.stringify(window.__acidBridge.readPage(" + opts.toString() + ")) : JSON.stringify({ok:false, error:'BRIDGE_NOT_READY'}); })()";
            BrowserController.TabSession curPre = resolveTargetTab();
            long readTimeout = (curPre != null && curPre.isLoading) ? 1500L : 4000L;
            String raw = evaluateBridgeCallWithRetry(expr, readTimeout);
            JSONObject res = new JSONObject(raw);
            BrowserController.TabSession cur = resolveTargetTab();
            if (cur != null) {
                res.put("tabId", cur.id);
                res.put("containerId", cur.containerId);
                res.put("engine", cur.usingGecko ? "gecko" : "webview");
            }
            return res;
        } catch (Exception e) {
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", e.getMessage()); } catch (Exception ignored) {}
            return err;
        }
    }

    public JSONObject fillSync(JSONObject targetOpts, String text, boolean clear, boolean submit) {
        final BrowserController.TabSession curTab = resolveTargetTab();
        final String rawRef = targetOpts != null ? targetOpts.optString("ref", "") : "";
        final int crossFrameId = parseCrossFrameId(rawRef);
        if (crossFrameId > 0 && curTab != null && curTab.usingGecko && mHost != null && mHost.getGeckoRuntime() != null) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("action", "fill");
                payload.put("ref", rawRef);
                payload.put("value", text != null ? text : "");
                payload.put("clear", clear);
                payload.put("submit", submit);
                JSONObject res = mHost.getGeckoRuntime().actInCrossOriginFrameSync(
                    curTab.containerId, curTab.url, isEffectiveTargetTabActive(), crossFrameId, payload, 4000L
                );
                String displayText = shouldMaskFillLog(targetOpts, res) ? "***" : text;
                mHost.emitLog("[FILL-FRAME] [" + rawRef + "] -> \"" + displayText + "\"");
                return res;
            } catch (Exception e) {
                JSONObject err = new JSONObject();
                try { err.put("ok", false); err.put("error", e.getMessage()); } catch (Exception ignored) {}
                return err;
            }
        }
        ensureBridgeInjectedSync();
        try {
            String expr = "(function(){ return JSON.stringify(window.__acidBridge.fill(" +
                (targetOpts != null ? targetOpts.toString() : "{}") + "," +
                JSONObject.quote(text) + "," +
                clear + "," +
                submit + ")); })()";
            String raw = evaluateBridgeCallWithRetry(expr, 4000);
            JSONObject res = new JSONObject(raw);
            ensureDesktopOverviewIfZoomedSync();
            String ref = targetOpts != null ? targetOpts.optString("ref", targetOpts.optString("selector", targetOpts.optString("text", "field"))) : "field";
            String displayText = shouldMaskFillLog(targetOpts, res) ? "***" : text;
            mHost.emitLog("[FILL] [" + ref + "] -> \"" + displayText + "\"" + (submit ? " (submitted)" : ""));
            return res;
        } catch (Exception e) {
            Log.e(TAG, "fillSync failed", e);
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", e.getMessage()); } catch (Exception ee) {
                Log.w(TAG, "Failed to encode fill error payload", ee);
            }
            return err;
        }
    }

    static boolean shouldMaskFillLog(JSONObject targetOpts, JSONObject receipt) {
        if (receipt != null) {
            if ("***".equals(receipt.optString("value", ""))
                || "***".equals(receipt.optString("expected", ""))) {
                return true;
            }
        }
        if (targetOpts != null) {
            String combined = (targetOpts.optString("selector", "") + " "
                + targetOpts.optString("text", "") + " "
                + targetOpts.optString("ref", "")).toLowerCase(java.util.Locale.US);
            if (combined.contains("pass") || combined.contains("pwd")
                || combined.contains("secret") || combined.contains("token")
                || combined.contains("cvv") || combined.contains("cvc")
                || combined.contains("密码")) {
                return true;
            }
        }
        return false;
    }

    public JSONObject fillSync(String ref, String text, boolean clear, boolean submit) {
        JSONObject opts = new JSONObject();
        try {
            opts.put("ref", ref);
        } catch (Exception e) {
            Log.w(TAG, "Failed to encode fill ref: " + ref, e);
        }
        return fillSync(opts, text, clear, submit);
    }

    public JSONObject fillFormSync(JSONArray fields, boolean submitLast) {
        ensureBridgeInjectedSync();
        try {
            String expr = "(function(){ return JSON.stringify(window.__acidBridge.fillForm(" +
                fields.toString() + "," + submitLast + ")); })()";
            String raw = evaluateBridgeCallWithRetry(expr, 5000);
            mHost.emitLog("[FORM] Batch-filled (" + fields.length() + " fields)");
            return new JSONObject(raw);
        } catch (Exception e) {
            Log.e(TAG, "fillFormSync failed for " + fields.length() + " field(s)", e);
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", e.getMessage()); } catch (Exception ee) {
                Log.w(TAG, "Failed to encode fillForm error payload", ee);
            }
            return err;
        }
    }

    public JSONObject selectOptionSync(String ref, String valueOrLabel) {
        final BrowserController.TabSession curTab = resolveTargetTab();
        final int crossFrameId = parseCrossFrameId(ref);
        if (crossFrameId > 0 && curTab != null && curTab.usingGecko && mHost != null && mHost.getGeckoRuntime() != null) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("action", "select");
                payload.put("ref", ref);
                payload.put("value", valueOrLabel != null ? valueOrLabel : "");
                JSONObject res = mHost.getGeckoRuntime().actInCrossOriginFrameSync(
                    curTab.containerId, curTab.url, isEffectiveTargetTabActive(), crossFrameId, payload, 4000L
                );
                mHost.emitLog("[SELECT-FRAME] [" + ref + "] -> \"" + valueOrLabel + "\"");
                return res;
            } catch (Exception e) {
                JSONObject err = new JSONObject();
                try { err.put("ok", false); err.put("error", e.getMessage()); } catch (Exception ignored) {}
                return err;
            }
        }
        ensureBridgeInjectedSync();
        try {
            String expr = "(function(){ return JSON.stringify(window.__acidBridge.selectOption(" +
                JSONObject.quote(ref) + "," + JSONObject.quote(valueOrLabel) + ")); })()";
            String raw = evaluateBridgeCallWithRetry(expr, 4000);
            ensureDesktopOverviewIfZoomedSync();
            mHost.emitLog("[SELECT] [" + ref + "] -> \"" + valueOrLabel + "\"");
            return new JSONObject(raw);
        } catch (Exception e) {
            Log.e(TAG, "selectOptionSync failed for [" + ref + "]", e);
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", e.getMessage()); } catch (Exception ee) {
                Log.w(TAG, "Failed to encode select error payload", ee);
            }
            return err;
        }
    }

    public JSONObject scrollSync(String direction, double amount, String targetRef) {
        final BrowserController.TabSession curTab = resolveTargetTab();
        final int crossFrameId = parseCrossFrameId(targetRef);
        if (crossFrameId > 0 && curTab != null && curTab.usingGecko && mHost != null && mHost.getGeckoRuntime() != null) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("action", "scroll");
                payload.put("ref", targetRef);
                payload.put("direction", direction);
                payload.put("amount", amount);
                JSONObject res = mHost.getGeckoRuntime().actInCrossOriginFrameSync(
                    curTab.containerId, curTab.url, isEffectiveTargetTabActive(), crossFrameId, payload, 3500L
                );
                mHost.emitLog("[SCROLL-FRAME] " + direction + " (" + amount + ")");
                return res;
            } catch (Exception e) {
                JSONObject err = new JSONObject();
                try { err.put("ok", false); err.put("error", e.getMessage()); } catch (Exception ignored) {}
                return err;
            }
        }
        ensureBridgeInjectedSync();
        try {
            String expr = "(function(){ return JSON.stringify(window.__acidBridge.scroll(" +
                JSONObject.quote(direction) + "," + amount + "," +
                (targetRef == null ? "null" : JSONObject.quote(targetRef)) + ")); })()";
            String raw = evaluateBridgeCallWithRetry(expr, 4000);
            mHost.emitLog("[SCROLL] " + direction + " (" + amount + ")");
            return new JSONObject(raw);
        } catch (Exception e) {
            Log.e(TAG, "scrollSync failed (" + direction + ")", e);
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", e.getMessage()); } catch (Exception ee) {
                Log.w(TAG, "Failed to encode scroll error payload", ee);
            }
            return err;
        }
    }

    public boolean isTargetTabCongested() {
        BrowserController.TabSession tab = resolveTargetTab();
        return tab != null && mRenderGate.isTabCongested(tab.id);
    }

    public void onTabNavigated(int tabId) {
        mRenderGate.resetTab(tabId);
    }

    public void onTabClosed(int tabId) {
        mRenderGate.removeTab(tabId);
        mScreenshotHelper.clearTab(tabId);
    }

    public void onAllTabsDestroyed() {
        mRenderGate.clearAll();
        mScreenshotHelper.clearAll();
    }

    public void clearAllScreenshotFrames() {
        mScreenshotHelper.clearAll();
    }

    /**
     * When Agent/MCP drives a desktop-mode external page on a phone and Chromium auto-zooms in on
     * input focus, smoothly restores the WebView back to the full 1280px desktop overview without
     * reloading the page or clearing form state.
     */
    public void ensureDesktopOverviewIfZoomedSync() {
        if (mHost == null || isMainLooper() || mMainHandler == null) {
            return;
        }
        BrowserController.TabSession tab = resolveTargetTab();
        if (tab == null || !tab.isDesktopMode || tab.usingGecko || tab.webView == null || !DesktopViewportManager.isEligibleUrl(tab.url)) {
            return;
        }
        if (mRenderGate.isTabCongested(tab.id)) {
            return;
        }

        boolean restored = false;
        final int tabId = tab.id;
        for (int attempt = 0; attempt < 2; attempt++) {
            String raw = evaluateJsSync(DesktopViewportManager.buildViewportMetricsScript(), 1500);
            if (raw == null || raw.isEmpty()) {
                break;
            }
            try {
                JSONObject metrics = new JSONObject(raw);
                if (!metrics.optBoolean("ok", false)) {
                    break;
                }
                double lw = metrics.optDouble("lw", 0);
                double vvw = metrics.optDouble("vvw", 0);
                double vvol = metrics.optDouble("vvol", 0);
                final double sy = metrics.optDouble("sy", 0);
                final double factor = DesktopViewportManager.computeOverviewRestoreFactor(lw, vvw);
                final boolean needZoomOut = factor < 0.999;
                final boolean needResetPan = vvol > 2.0;
                if (!needZoomOut && !needResetPan) {
                    break;
                }
                final CountDownLatch zoomLatch = new CountDownLatch(1);
                final BrowserController.TabSession zoomTabOverride = mTargetTabOverride.get();
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            BrowserController.TabSession cur = zoomTabOverride != null ? zoomTabOverride : mHost.getTargetTab();
                            if (cur != null && cur.webView != null) {
                                if (needZoomOut) {
                                    cur.webView.zoomBy((float) factor);
                                }
                                if (needZoomOut || needResetPan) {
                                    cur.webView.evaluateJavascript(
                                        "try{window.scrollTo(0," + Math.round(sy) + ");}catch(e){}",
                                        null
                                    );
                                }
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "Desktop overview zoom restore failed: " + t.getMessage());
                        } finally {
                            zoomLatch.countDown();
                        }
                    }
                });
                zoomLatch.await(1500, TimeUnit.MILLISECONDS);
                restored = true;
                Thread.sleep(160); // Let Chromium settle page scale before observation or screenshot
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignored) {
                break;
            }
        }

        if (restored) {
            mScreenshotHelper.clearTab(tabId);
            mHost.emitLog("[VIEWPORT] Detected desktop focus auto-zoom; restored full 1280px overview");
        }
    }

    /**
     * Resolves {@code (rawX, rawY)} coordinates from {@code auto}, {@code screenshot},
     * {@code normalized}, or {@code view} space into real physical Android WebView coordinates.
     */
    public ScreenshotCaptureHelper.ResolvedPoint resolveClickCoordinates(
        final double rawX,
        final double rawY,
        final String coordSpace
    ) {
        final int[] tabIdRef = new int[] { -1 };
        final int[] dimsRef = new int[] { 0, 0 };
        final boolean[] desktopRef = new boolean[] { isEffectiveTargetDesktopMode() };
        final BrowserController.TabSession tabOverride = mTargetTabOverride.get();

        Runnable readTabMeta = new Runnable() {
            @Override
            public void run() {
                BrowserController.TabSession tab = tabOverride != null ? tabOverride : (mHost != null ? mHost.getTargetTab() : null);
                if (tab != null) {
                    tabIdRef[0] = tab.id;
                    desktopRef[0] = tab.isDesktopMode;
                    if (tab.usingGecko) {
                        View gv = mHost != null ? mHost.getGeckoTouchView(tab) : null;
                        if (gv != null) {
                            dimsRef[0] = gv.getWidth();
                            dimsRef[1] = gv.getHeight();
                        }
                    } else if (tab.webView != null) {
                        dimsRef[0] = tab.webView.getWidth();
                        dimsRef[1] = tab.webView.getHeight();
                    }
                }
            }
        };

        if (isMainLooper() || mMainHandler == null) {
            readTabMeta.run();
        } else {
            final CountDownLatch latch = new CountDownLatch(1);
            final Runnable r = readTabMeta;
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try { r.run(); } finally { latch.countDown(); }
                }
            });
            try {
                latch.await(1500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        if (tabIdRef[0] <= 0) {
            return ScreenshotCaptureHelper.ResolvedPoint.error("NO_TARGET_TAB", "Target tab is unavailable.");
        }
        ScreenshotCaptureHelper.ScreenshotFrame frame = mScreenshotHelper.getFrame(tabIdRef[0]);
        return ScreenshotCaptureHelper.resolveClickCoordinates(
            frame, rawX, rawY, coordSpace, dimsRef[0], dimsRef[1], desktopRef[0]
        );
    }

    public ScreenshotCaptureHelper.ResolvedPoint resolveCssCoordinatesSync(
        final double cssX,
        final double cssY
    ) {
        if (Double.isNaN(cssX) || Double.isInfinite(cssX) || Double.isNaN(cssY) || Double.isInfinite(cssY)) {
            return ScreenshotCaptureHelper.ResolvedPoint.error("INVALID_COORDINATE", "Coordinates must be finite numbers.");
        }
        float scale = resolveLiveCssScaleSync();
        if (scale <= 0f) {
            return ScreenshotCaptureHelper.ResolvedPoint.error("NO_TARGET_TAB", "Target tab is unavailable.");
        }
        return ScreenshotCaptureHelper.ResolvedPoint.success((float) (cssX * scale), (float) (cssY * scale), "css");
    }

    private float resolveLiveCssScaleSync() {
        final BrowserController.TabSession tabOverride = mTargetTabOverride.get();
        final int[] tabIdRef = new int[] { -1 };
        final int[] viewWidthRef = new int[] { getDisplayWidthPx() };
        final float[] fallbackScaleRef = new float[] { getSafeWebViewScale(null) };

        Runnable readViewMeta = new Runnable() {
            @Override
            public void run() {
                BrowserController.TabSession t = tabOverride != null ? tabOverride : (mHost != null ? mHost.getTargetTab() : null);
                if (t == null) return;
                tabIdRef[0] = t.id;
                if (t.usingGecko) {
                    View gv = mHost != null ? mHost.getGeckoTouchView(t) : null;
                    if (gv != null && gv.getWidth() > 0) {
                        viewWidthRef[0] = gv.getWidth();
                    }
                } else if (t.webView != null) {
                    fallbackScaleRef[0] = getSafeWebViewScale(t.webView);
                    if (t.webView.getWidth() > 0) {
                        viewWidthRef[0] = t.webView.getWidth();
                    }
                }
            }
        };

        if (isMainLooper() || mMainHandler == null) {
            readViewMeta.run();
        } else {
            final CountDownLatch latch = new CountDownLatch(1);
            final Runnable r = readViewMeta;
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try { r.run(); } finally { latch.countDown(); }
                }
            });
            try {
                latch.await(1500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (tabIdRef[0] <= 0) {
            return -1f;
        }
        double cssVw = 0.0;
        String rawVw = evaluateJsSync(
            "(function(){try{return String((window.visualViewport&&window.visualViewport.width)||window.innerWidth||document.documentElement.clientWidth||0);}catch(e){return '0';}})()",
            1000L
        );
        if (rawVw != null) {
            try {
                cssVw = Double.parseDouble(rawVw.trim());
            } catch (NumberFormatException ignored) {}
        }
        int gvWidth = viewWidthRef[0];
        if (gvWidth > 1 && cssVw > 1.0) {
            return (float) (gvWidth / cssVw);
        }
        return fallbackScaleRef[0];
    }

    public JSONObject dragWithOptionsSync(
        final double fromX,
        final double fromY,
        final double toX,
        final double toY,
        final String coordSpace,
        final long durationMs,
        final boolean trusted
    ) {
        if (Double.isNaN(fromX) || Double.isInfinite(fromX)
            || Double.isNaN(fromY) || Double.isInfinite(fromY)
            || Double.isNaN(toX) || Double.isInfinite(toX)
            || Double.isNaN(toY) || Double.isInfinite(toY)) {
            JSONObject err = new JSONObject();
            try {
                err.put("ok", false);
                err.put("error", "INVALID_COORDINATE");
                err.put("message", "Drag coordinates must be finite numbers.");
            } catch (Exception ignored) {}
            return err;
        }
        final String space = coordSpace != null ? coordSpace.trim().toLowerCase(Locale.US) : "auto";
        final BrowserController.TabSession targetTab = resolveTargetTab();
        if (targetTab == null || (!targetTab.usingGecko && targetTab.webView == null)) {
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", "NO_TARGET_TAB"); } catch (Exception ignored) {}
            return err;
        }
        final BrowserController.TabSession activeBefore = mHost != null ? mHost.getActiveTab() : null;
        final boolean alreadyForeground = activeBefore != null && activeBefore.id == targetTab.id;
        final boolean needFlash = trusted && !alreadyForeground;
        final int previousActiveTabId = activeBefore != null ? activeBefore.id : -1;

        if (needFlash) {
            if (mHost == null || !mHost.switchToTabForAutomation(targetTab.id)) {
                JSONObject err = new JSONObject();
                try {
                    err.put("ok", false);
                    err.put("error", "FLASH_SWITCH_FAILED");
                    err.put("message", "Failed to temporarily switch target tab to foreground for trusted hardware drag.");
                } catch (Exception ignored) {}
                return err;
            }
            try {
                try {
                    Thread.sleep(150L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                JSONObject dragRes = resolveAndExecuteDragInternal(
                    fromX, fromY, toX, toY, space, durationMs
                );
                try {
                    dragRes.put("mode", "hardware_trusted_flash");
                    dragRes.put("flash_switched", true);
                    if (previousActiveTabId > 0) {
                        dragRes.put("restored_tab_id", previousActiveTabId);
                    }
                } catch (Exception ignored) {}
                return dragRes;
            } finally {
                if (previousActiveTabId > 0) {
                    mHost.switchToTabForAutomation(previousActiveTabId);
                }
            }
        }

        JSONObject dragRes = resolveAndExecuteDragInternal(
            fromX, fromY, toX, toY, space, durationMs
        );
        if (trusted) {
            try {
                dragRes.put("mode", "hardware_trusted_foreground");
                dragRes.put("flash_switched", false);
            } catch (Exception ignored) {}
        }
        return dragRes;
    }

    private JSONObject dragBackgroundCssSync(
        final double fromCssX,
        final double fromCssY,
        final double toCssX,
        final double toCssY,
        long durationMs
    ) {
        if (mHost != null) mHost.notifyAiSyntheticClick();
        final long effDuration = Math.max(120L, Math.min(3000L, durationMs));
        final BrowserController.TabSession bgTab = resolveTargetTab();
        if (bgTab == null || (!bgTab.usingGecko && bgTab.webView == null)) {
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", "NO_TARGET_TAB"); } catch (Exception ignored) {}
            return err;
        }
        ensureBridgeInjectedSync();
        String dragScript = "if (window.__acidBridge && typeof window.__acidBridge.jsDragAsync === 'function') { "
            + "  return await window.__acidBridge.jsDragAsync("
            + fromCssX + "," + fromCssY + "," + toCssX + "," + toCssY + "," + effDuration + "); "
            + "} "
            + "if (window.__acidBridge && typeof window.__acidBridge.jsDrag === 'function') { "
            + "  return window.__acidBridge.jsDrag("
            + fromCssX + "," + fromCssY + "," + toCssX + "," + toCssY + "," + effDuration + "); "
            + "} "
            + "return {ok:false,error:'BRIDGE_UNAVAILABLE'};";
        long evalTimeout = Math.max(4000L, effDuration + 2500L);
        String dragRaw = evaluateJsAsync(dragScript, evalTimeout);
        JSONObject parsedDrag = unwrapAsyncBridgeResult(dragRaw);
        if (parsedDrag != null && "BRIDGE_UNAVAILABLE".equals(parsedDrag.optString("error", ""))) {
            injectBridgeScriptSync();
            dragRaw = evaluateJsAsync(dragScript, evalTimeout);
            parsedDrag = unwrapAsyncBridgeResult(dragRaw);
        }
        if (mHost != null) {
            mHost.emitLog("[DRAG-BG-CSS] (" + Math.round(fromCssX) + "," + Math.round(fromCssY) + ") -> ("
                + Math.round(toCssX) + "," + Math.round(toCssY) + ") " + effDuration + "ms");
        }
        if (parsedDrag != null) {
            try {
                if (!parsedDrag.has("duration_ms")) {
                    parsedDrag.put("duration_ms", effDuration);
                }
            } catch (Exception ignored) {}
            return parsedDrag;
        }
        JSONObject fallback = new JSONObject();
        try {
            fallback.put("ok", false);
            fallback.put("error", "BG_DRAG_FAILED");
            fallback.put("raw", dragRaw);
        } catch (Exception ignored) {}
        return fallback;
    }

    private JSONObject resolveAndExecuteDragInternal(
        final double fromX,
        final double fromY,
        final double toX,
        final double toY,
        final String space,
        final long durationMs
    ) {
        if ("css".equals(space) && !isEffectiveTargetTabActive()) {
            JSONObject dragRes = dragBackgroundCssSync(fromX, fromY, toX, toY, durationMs);
            try {
                dragRes.put("coordSpace", "css");
            } catch (Exception ignored) {}
            return dragRes;
        }
        final ScreenshotCaptureHelper.ResolvedPoint fromPt;
        final ScreenshotCaptureHelper.ResolvedPoint toPt;
        if ("css".equals(space)) {
            float scale = resolveLiveCssScaleSync();
            if (scale <= 0f) {
                JSONObject err = new JSONObject();
                try { err.put("ok", false); err.put("error", "NO_TARGET_TAB"); } catch (Exception ignored) {}
                return err;
            }
            fromPt = ScreenshotCaptureHelper.ResolvedPoint.success(
                (float) (fromX * scale), (float) (fromY * scale), "css"
            );
            toPt = ScreenshotCaptureHelper.ResolvedPoint.success(
                (float) (toX * scale), (float) (toY * scale), "css"
            );
        } else {
            fromPt = resolveClickCoordinates(fromX, fromY, space);
            if (!fromPt.ok) {
                JSONObject err = new JSONObject();
                try {
                    err.put("ok", false);
                    err.put("error", fromPt.errorCode);
                    err.put("message", fromPt.errorMessage);
                } catch (Exception ignored) {}
                return err;
            }
            toPt = resolveClickCoordinates(toX, toY, space);
            if (!toPt.ok) {
                JSONObject err = new JSONObject();
                try {
                    err.put("ok", false);
                    err.put("error", toPt.errorCode);
                    err.put("message", toPt.errorMessage);
                } catch (Exception ignored) {}
                return err;
            }
        }
        JSONObject dragRes = dragCoordinateSync(fromPt.viewX, fromPt.viewY, toPt.viewX, toPt.viewY, durationMs);
        try {
            dragRes.put("coordSpace", fromPt.coordSpaceUsed);
        } catch (Exception ignored) {}
        return dragRes;
    }

    /**
     * Captures a coordinate-aligned JPEG screenshot of the target WebView viewport. When
     * {@code drawSomOnBitmap} is true, element borders and {@code [eN]} badges are drawn strictly
     * onto the captured screenshot bitmap without modifying the webpage DOM.
     */
    public ScreenshotCaptureHelper.CaptureResult captureScreenshotSync(
        final boolean drawSomOnBitmap,
        final int jpegQuality
    ) {
        return captureScreenshotSync(drawSomOnBitmap, jpegQuality, false);
    }

    private JSONObject readViewportMetaForScreenshotSync() {
        ensureDesktopOverviewIfZoomedSync();
        if (isTargetTabCongested()) {
            return null;
        }
        String raw = evaluateJsSync(
            "(function(){try{var vv=window.visualViewport;var vw=window.innerWidth||0,vh=window.innerHeight||0;"
                + "return JSON.stringify({ok:true,url:location.href,title:document.title||'',"
                + "viewport:{width:vw,height:vh,vvWidth:(vv&&vv.width)?vv.width:vw,vvHeight:(vv&&vv.height)?vv.height:vh,"
                + "vvOffsetLeft:(vv&&typeof vv.offsetLeft==='number')?vv.offsetLeft:0,"
                + "vvOffsetTop:(vv&&typeof vv.offsetTop==='number')?vv.offsetTop:0}});}catch(e){return null;}})()",
            450
        );
        if (raw != null && raw.contains("NO_TARGET_TAB")) {
            return buildFallbackObservation("NO_TARGET_TAB", "No bound or active tab available.");
        }
        if (raw != null && raw.startsWith("{")) {
            try {
                JSONObject obj = new JSONObject(raw);
                if (obj.optBoolean("ok", false)) {
                    return obj;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    public ScreenshotCaptureHelper.CaptureResult captureScreenshotSync(
        final boolean drawSomOnBitmap,
        final int jpegQuality,
        final boolean saveAsPng
    ) {
        final BrowserController.TabSession tabOverride = mTargetTabOverride.get();
        final BrowserController.TabSession initialTab = tabOverride != null ? tabOverride : (mHost != null ? mHost.getTargetTab() : null);
        if (initialTab != null && initialTab.usingGecko) {
            if (isMainLooper() || mMainHandler == null) {
                return ScreenshotCaptureHelper.CaptureResult.error(
                    "MAIN_LOOPER_UNSUPPORTED",
                    "GeckoView screenshot capture must run off the main looper."
                );
            }
            JSONObject geckoObsJson = null;
            if (drawSomOnBitmap) {
                JSONObject extraOpts = new JSONObject();
                try {
                    extraOpts.put("limit", 260);
                    extraOpts.put("textLimit", 400);
                } catch (Exception ignored) {}
                geckoObsJson = observeSync(false, true, false, extraOpts);
            } else {
                geckoObsJson = readViewportMetaForScreenshotSync();
            }
            final JSONObject finalGeckoObs = geckoObsJson;
            final AtomicReference<ScreenshotCaptureHelper.CaptureResult> geckoResRef =
                new AtomicReference<ScreenshotCaptureHelper.CaptureResult>(
                    ScreenshotCaptureHelper.CaptureResult.error("TIMEOUT", "Timed out waiting for GeckoView screenshot capture.")
                );
            final CountDownLatch geckoLatch = new CountDownLatch(1);
            final AtomicBoolean geckoFinished = new AtomicBoolean(false);
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        final BrowserController.TabSession targetTab = tabOverride != null ? tabOverride : (mHost != null ? mHost.getTargetTab() : null);
                        if (targetTab == null || !targetTab.usingGecko) {
                            if (geckoFinished.compareAndSet(false, true)) {
                                geckoResRef.set(ScreenshotCaptureHelper.CaptureResult.error("NO_TARGET_TAB", "Gecko tab unavailable."));
                                geckoLatch.countDown();
                            }
                            return;
                        }
                        final View geckoView = mHost.getGeckoTouchView(targetTab);
                        if (geckoView == null) {
                            if (geckoFinished.compareAndSet(false, true)) {
                                geckoResRef.set(ScreenshotCaptureHelper.CaptureResult.error(
                                    "GECKO_TAB_NOT_FOREGROUND",
                                    "Switch the Gecko tab to foreground before taking a screenshot."
                                ));
                                geckoLatch.countDown();
                            }
                            return;
                        }
                        final int targetTabId = targetTab.id;
                        final boolean targetDesktop = targetTab.isDesktopMode;
                        final String targetUrl = targetTab.url;
                        final String targetTitle = targetTab.title;
                        mHost.captureGeckoViewportBitmapOnUiThread(
                            targetTab,
                            new WindowPixelCopyCapturer.BitmapCaptureCallback() {
                                @Override
                                public void onCaptureComplete(Bitmap capturedBitmap, WindowPixelCopyCapturer.CopyBounds bounds) {
                                    try {
                                        if (!geckoFinished.compareAndSet(false, true)) {
                                            recycleBitmapQuietly(capturedBitmap);
                                            return;
                                        }
                                        geckoResRef.set(mScreenshotHelper.captureGeckoBitmapOnUiThread(
                                            geckoView,
                                            targetTabId,
                                            targetDesktop,
                                            finalGeckoObs,
                                            drawSomOnBitmap,
                                            targetUrl,
                                            targetTitle,
                                            jpegQuality,
                                            saveAsPng,
                                            capturedBitmap
                                        ));
                                    } catch (Throwable t) {
                                        recycleBitmapQuietly(capturedBitmap);
                                        geckoResRef.set(ScreenshotCaptureHelper.CaptureResult.error(
                                            "SCREENSHOT_FAILED",
                                            t.getMessage() != null ? t.getMessage() : "Gecko screenshot capture failed"
                                        ));
                                    } finally {
                                        geckoLatch.countDown();
                                    }
                                }
                            }
                        );
                    } catch (Throwable t) {
                        if (geckoFinished.compareAndSet(false, true)) {
                            geckoResRef.set(ScreenshotCaptureHelper.CaptureResult.error(
                                "SCREENSHOT_FAILED",
                                t.getMessage() != null ? t.getMessage() : "Gecko screenshot dispatch failed"
                            ));
                            geckoLatch.countDown();
                        }
                    }
                }
            });
            try {
                if (!geckoLatch.await(3500, TimeUnit.MILLISECONDS)) {
                    geckoFinished.compareAndSet(false, true);
                }
            } catch (InterruptedException e) {
                geckoFinished.compareAndSet(false, true);
                Thread.currentThread().interrupt();
                return ScreenshotCaptureHelper.CaptureResult.error("INTERRUPTED", "Interrupted while waiting for Gecko screenshot.");
            }
            return geckoResRef.get();
        }

        final JSONObject obsJson;
        if (isMainLooper()) {
            obsJson = null;
        } else if (drawSomOnBitmap) {
            JSONObject extraOpts = new JSONObject();
            try {
                extraOpts.put("limit", 260);
                extraOpts.put("textLimit", 400);
            } catch (Exception ignored) {}
            obsJson = observeSync(false, true, false, extraOpts);
        } else {
            obsJson = readViewportMetaForScreenshotSync();
        }

        if (obsJson != null
            && ("NO_TARGET_TAB".equals(obsJson.optString("error_code"))
                || "NO_TARGET_TAB".equals(obsJson.optString("error")))) {
            return ScreenshotCaptureHelper.CaptureResult.error(
                "NO_TARGET_TAB",
                obsJson.optString("error", obsJson.optString("message", "No bound or active tab available."))
            );
        }

        final ScreenshotCaptureHelper.CaptureResult result;
        if (isMainLooper() || mMainHandler == null) {
            BrowserController.TabSession targetTab = tabOverride != null ? tabOverride : (mHost != null ? mHost.getTargetTab() : null);
            if (targetTab == null || targetTab.webView == null) {
                result = ScreenshotCaptureHelper.CaptureResult.error("NO_TARGET_TAB", "Target tab is unavailable.");
            } else {
                result = mScreenshotHelper.captureOnUiThread(
                    targetTab.webView,
                    targetTab.id,
                    targetTab.isDesktopMode,
                    obsJson,
                    drawSomOnBitmap,
                    jpegQuality,
                    saveAsPng
                );
            }
        } else {
            final AtomicReference<ScreenshotCaptureHelper.CaptureResult> resRef =
                new AtomicReference<ScreenshotCaptureHelper.CaptureResult>(
                    ScreenshotCaptureHelper.CaptureResult.error("TIMEOUT", "Timed out waiting for WebView screenshot capture.")
                );
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicBoolean finished = new AtomicBoolean(false);

            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        final BrowserController.TabSession targetTab = tabOverride != null ? tabOverride : (mHost != null ? mHost.getTargetTab() : null);
                        if (targetTab == null || targetTab.webView == null) {
                            if (finished.compareAndSet(false, true)) {
                                resRef.set(ScreenshotCaptureHelper.CaptureResult.error("NO_TARGET_TAB", "Target tab is unavailable."));
                                latch.countDown();
                            }
                            return;
                        }
                        final WebView targetWv = targetTab.webView;
                        final int targetTabId = targetTab.id;
                        final boolean targetDesktop = targetTab.isDesktopMode;
                        if (targetWv.getWidth() <= 0 || targetWv.getHeight() <= 0) {
                            if (finished.compareAndSet(false, true)) {
                                resRef.set(mScreenshotHelper.captureOnUiThread(
                                    targetWv, targetTabId, targetDesktop, obsJson, drawSomOnBitmap, jpegQuality, saveAsPng
                                ));
                                latch.countDown();
                            }
                            return;
                        }

                        mHost.captureHardwareViewportBitmapOnUiThread(
                            targetTab,
                            false,
                            new WindowPixelCopyCapturer.BitmapCaptureCallback() {
                                @Override
                                public void onCaptureComplete(Bitmap capturedBitmap, WindowPixelCopyCapturer.CopyBounds bounds) {
                                    try {
                                        if (!finished.compareAndSet(false, true)) {
                                            recycleBitmapQuietly(capturedBitmap);
                                            return;
                                        }
                                        BrowserController.TabSession liveTab = tabOverride != null ? tabOverride : (mHost != null ? mHost.getTargetTab() : null);
                                        if (liveTab == null || liveTab.webView != targetWv || targetWv.getParent() == null) {
                                            recycleBitmapQuietly(capturedBitmap);
                                            resRef.set(ScreenshotCaptureHelper.CaptureResult.error(
                                                "NO_TARGET_TAB",
                                                "Target tab changed or closed during screenshot."
                                            ));
                                            return;
                                        }
                                        resRef.set(mScreenshotHelper.captureFromHardwareOrSoftwareOnUiThread(
                                            targetWv,
                                            targetTabId,
                                            targetDesktop,
                                            obsJson,
                                            drawSomOnBitmap,
                                            jpegQuality,
                                            saveAsPng,
                                            capturedBitmap,
                                            bounds
                                        ));
                                    } catch (Throwable t) {
                                        recycleBitmapQuietly(capturedBitmap);
                                        resRef.set(ScreenshotCaptureHelper.CaptureResult.error(
                                            "SCREENSHOT_FAILED",
                                            t.getMessage() != null ? t.getMessage() : "Screenshot capture failed"
                                        ));
                                    } finally {
                                        latch.countDown();
                                    }
                                }
                            }
                        );
                    } catch (Throwable t) {
                        if (finished.compareAndSet(false, true)) {
                            resRef.set(ScreenshotCaptureHelper.CaptureResult.error(
                                "SCREENSHOT_FAILED",
                                t.getMessage() != null ? t.getMessage() : "Screenshot dispatch failed"
                            ));
                            latch.countDown();
                        }
                    }
                }
            });
            try {
                if (!latch.await(3500, TimeUnit.MILLISECONDS)) {
                    finished.compareAndSet(false, true);
                }
            } catch (InterruptedException e) {
                finished.compareAndSet(false, true);
                Thread.currentThread().interrupt();
                Log.w(TAG, "Interrupted while waiting for a screenshot", e);
                return ScreenshotCaptureHelper.CaptureResult.error("INTERRUPTED", "Interrupted while waiting for screenshot.");
            }
            result = resRef.get();
        }

        if (result != null && result.ok && mHost != null) {
            mHost.emitLog("[SCREENSHOT] " + result.frame.imageWidth + "x" + result.frame.imageHeight
                + " (" + (result.frame.desktopMode ? "desktop" : "mobile")
                + ", " + (result.hardwareCaptured ? "gpu" : "sw")
                + (result.somDrawn ? ", SoM=" + result.somMarks.size() : "") + ")");
        }
        return result != null
            ? result
            : ScreenshotCaptureHelper.CaptureResult.error("SCREENSHOT_FAILED", "Screenshot capture returned null.");
    }

    private static void recycleBitmapQuietly(Bitmap bmp) {
        if (bmp != null && !bmp.isRecycled()) {
            try {
                bmp.recycle();
            } catch (Throwable ignored) {}
        }
    }

    public String captureScreenshotBase64Sync(final int jpegQuality) {
        ScreenshotCaptureHelper.CaptureResult res = captureScreenshotSync(false, jpegQuality);
        return (res != null && res.ok) ? res.base64 : null;
    }
}
