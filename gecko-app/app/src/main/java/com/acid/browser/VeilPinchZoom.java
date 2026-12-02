package com.acid.browser;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Locale;

/**
 * Veil Browser layout-reflow pinch-zoom engine ported from Pi Browser's {@code WebPinchZoom}.
 *
 * <p>Unlike Chromium's native magnifying-glass zoom (which causes text and containers to overflow
 * horizontally off-screen), this engine dynamically recalculates the CSS layout viewport width
 * ({@code layoutW = baseCssW * 100 / pct}) and pairs it with anti-overflow CSS so zoomed pages
 * reflow cleanly within the screen width.
 *
 * <p>Single-finger touch events are never consumed, preserving page scrolling, taps, and long-press
 * hit-testing. Two-finger pinch gestures are intercepted on {@code ACTION_POINTER_DOWN}, and
 * viewport mutations are coordinated with {@link DesktopViewportManager} to prevent observer loops.
 */
public final class VeilPinchZoom {

    public static final int MIN_ZOOM = 25;
    public static final int MAX_ZOOM = 300;
    public static final long INDICATOR_HIDE_DELAY_MS = 1200L;
    public static final String VEIL_VIEWPORT_ID = "__veil_vp";
    public static final String VEIL_ZOOM_CSS_ID = "__veil_zoom_css";

    public interface Listener {
        void onZoomChanged(int percent, boolean committed);
    }

    public interface UrlProvider {
        String getCurrentUrl();
    }

    public interface GeckoZoomApplier {
        void applyViewportSpec(String url, ViewportSpec spec, boolean desktopMode, boolean committed);
    }

    public interface Store {
        int get(String url);
        void set(String url, int pct);
        default boolean isDesktop(String url) {
            return false;
        }
    }

    /** Immutable viewport calculation result for testing and JS injection. */
    public static final class ViewportSpec {
        public final int percent;
        public final int layoutWidth;
        public final float scale;
        public final String viewportContent;
        public final String overflowCss;

        public ViewportSpec(int percent, int layoutWidth, float scale, String viewportContent, String overflowCss) {
            this.percent = percent;
            this.layoutWidth = layoutWidth;
            this.scale = scale;
            this.viewportContent = viewportContent;
            this.overflowCss = overflowCss;
        }
    }

    private static final String FIX_JS = "(function(){try{" +
        "if(!window.__veilZoomFix){" +
        " window.__veilZoomFix=function(force){" +
        "  var h=document.head||document.getElementsByTagName('head')[0]||document.documentElement; if(!h) return;" +
        "  var mine=document.getElementById('" + VEIL_VIEWPORT_ID + "');" +
        "  var ms=h.querySelectorAll('meta[name=\"viewport\"]');" +
        "  var orig=null;" +
        "  for(var i=0;i<ms.length;i++){" +
        "   if(ms[i]!==mine && ms[i].getAttribute('" + DesktopViewportManager.VIEWPORT_TAG_ATTR + "')!=='desktop') orig=ms[i];" +
        "  }" +
        "  var oc=orig?(orig.getAttribute('content')||''):'width=device-width, initial-scale=1';" +
        "  var C=window.__veilZoomVp;" +
        "  if(!C){ if(mine&&mine.parentNode) mine.parentNode.removeChild(mine); return; }" +
        "  else { var keep=oc.split(',').map(function(x){return x.trim();}).filter(function(x){" +
        "    var k=x.split('=')[0].trim().toLowerCase();" +
        "    return k==='viewport-fit'||k==='interactive-widget'; });" +
        "    if(keep.length) C=C+','+keep.join(','); }" +
        "  if(!mine){ mine=document.createElement('meta'); mine.id='" + VEIL_VIEWPORT_ID + "'; mine.setAttribute('name','viewport'); }" +
        "  if(mine.getAttribute('content')!==C) mine.setAttribute('content',C);" +
        "  if(!mine.parentNode || ms[ms.length-1]!==mine || force){ if(mine.parentNode) mine.parentNode.removeChild(mine); h.appendChild(mine); }" +
        "  var st=document.getElementById('" + VEIL_ZOOM_CSS_ID + "');" +
        "  var cs=window.__veilZoomStyle;" +
        "  if(cs){" +
        "   if(!st){ st=document.createElement('style'); st.id='" + VEIL_ZOOM_CSS_ID + "'; (h||document.documentElement).appendChild(st); }" +
        "   if(st.textContent!==cs) st.textContent=cs;" +
        "  }else if(st && st.parentNode){ st.parentNode.removeChild(st); }" +
        " };" +
        " if(window.MutationObserver && document.head){" +
        "  var n=0,t0=Date.now();" +
        "  new MutationObserver(function(list){" +
        "   if(!window.__veilZoomVp) return;" +
        "   var hit=false;" +
        "   for(var i=0;i<list.length;i++){ var m=list[i];" +
        "    if(m.type==='attributes'){" +
        "     if(m.target && m.target.id!=='" + VEIL_VIEWPORT_ID + "' && m.target.getAttribute('" + DesktopViewportManager.VIEWPORT_TAG_ATTR + "')!=='desktop' && m.target.getAttribute('name')==='viewport') hit=true;" +
        "    } else {" +
        "     for(var j=0;j<m.addedNodes.length;j++){ var a=m.addedNodes[j];" +
        "      if(a && a.nodeName==='META' && a.id!=='" + VEIL_VIEWPORT_ID + "' && a.getAttribute && a.getAttribute('" + DesktopViewportManager.VIEWPORT_TAG_ATTR + "')!=='desktop' && a.getAttribute('name')==='viewport') hit=true; }" +
        "    }" +
        "   }" +
        "   if(!hit) return;" +
        "   var now=Date.now(); if(now-t0>1000){t0=now;n=0;} if(++n>20) return;" +
        "   window.__veilZoomFix(true);" +
        "  }).observe(document.head,{childList:true,subtree:true,attributes:true,attributeFilter:['content']});" +
        " }" +
        "}" +
        "window.__veilZoomFix();" +
        "}catch(e){}})();";

    private final View mTargetView;
    private final WebView mWebView;
    private final Listener mListener;
    private final Store mStore;
    private final UrlProvider mUrlProvider;
    private final GeckoZoomApplier mGeckoApplier;
    private final View.OnTouchListener mDelegateTouchListener;
    private final ScaleGestureDetector mDetector;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private boolean mPinching = false;
    private boolean mDetached = false;
    private float mLiveZoom;
    private int mLastAppliedPct = -1;
    private long mLastApplyAt = 0L;
    private boolean mApplyPending = false;
    private TextView mIndicator;

    private final Runnable mHideIndicatorRunnable = new Runnable() {
        @Override
        public void run() {
            if (mIndicator != null) {
                mIndicator.animate().alpha(0f).setDuration(180L).withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (mIndicator != null) {
                            mIndicator.setVisibility(View.GONE);
                        }
                    }
                }).start();
            }
        }
    };

    private final Runnable mThrottledApplyRunnable = new Runnable() {
        @Override
        public void run() {
            mApplyPending = false;
            applyLive();
        }
    };

    private VeilPinchZoom(
        View targetView,
        WebView webView,
        Listener listener,
        Store store,
        UrlProvider urlProvider,
        GeckoZoomApplier geckoApplier,
        View.OnTouchListener delegateTouchListener
    ) {
        mTargetView = targetView;
        mWebView = webView;
        mListener = listener;
        mStore = store;
        mUrlProvider = urlProvider;
        mGeckoApplier = geckoApplier;
        mDelegateTouchListener = delegateTouchListener;
        mLiveZoom = cur(currentUrl());
        mDetector = new ScaleGestureDetector(
            targetView.getContext(),
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(ScaleGestureDetector d) {
                    if (!mPinching || mDetached) return true;
                    float f = d.getScaleFactor();
                    if (Float.isNaN(f) || f <= 0f) return true;
                    mLiveZoom = clampF(mLiveZoom * f);
                    scheduleApply();
                    return true;
                }
            }
        );
        mDetector.setQuickScaleEnabled(false);
    }

    public static VeilPinchZoom attach(WebView webView, Listener listener, Store store) {
        return attach(webView, listener, store, null);
    }

    public static VeilPinchZoom attach(
        WebView webView,
        Listener listener,
        Store store,
        View.OnTouchListener delegateTouchListener
    ) {
        if (webView == null) return null;
        configure(webView);
        final VeilPinchZoom z = new VeilPinchZoom(
            webView, webView, listener, store, null, null, delegateTouchListener
        );
        webView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                return z.onTouch(v, event);
            }
        });
        webView.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (z.mDetached) return;
                String url = z.currentUrl();
                if ((r - l) != (or - ol) && (r - l) > 0 && z.isTargetEligible(url) && z.cur(url) != 100) {
                    applyPercent(webView, z.cur(url), z.isDesktop(url));
                }
            }
        });
        return z;
    }

    public static VeilPinchZoom attachToGeckoView(
        View geckoView,
        Listener listener,
        Store store,
        UrlProvider urlProvider,
        GeckoZoomApplier applier
    ) {
        return attachToGeckoView(geckoView, listener, store, urlProvider, applier, null);
    }

    public static VeilPinchZoom attachToGeckoView(
        View geckoView,
        Listener listener,
        Store store,
        UrlProvider urlProvider,
        GeckoZoomApplier applier,
        View.OnTouchListener delegateTouchListener
    ) {
        if (geckoView == null) return null;
        final VeilPinchZoom z = new VeilPinchZoom(
            geckoView, null, listener, store, urlProvider, applier, delegateTouchListener
        );
        geckoView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                return z.onTouch(v, event);
            }
        });
        geckoView.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (z.mDetached) return;
                String url = z.currentUrl();
                if ((r - l) != (or - ol) && (r - l) > 0 && z.isTargetEligible(url) && z.cur(url) != 100) {
                    z.applyForCurrentTarget(z.cur(url), z.isDesktop(url), true);
                }
            }
        });
        return z;
    }

    public static void configure(WebView webView) {
        if (webView == null) return;
        WebSettings ws = webView.getSettings();
        ws.setSupportZoom(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
    }

    public static int clamp(int pct) {
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, pct));
    }

    private static float clampF(float pct) {
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, pct));
    }

    /** Snaps raw pinch percentage to 5% increments, with a magnetic 100% deadzone (+/-4%). */
    public static int snapPercent(float rawPercent) {
        if (Float.isNaN(rawPercent)) return 100;
        int pct = Math.round(rawPercent);
        if (Math.abs(pct - 100) <= 4) {
            pct = 100;
        } else {
            pct = Math.round(pct / 5f) * 5;
        }
        return clamp(pct);
    }

    /** Rejects blank/internal pages and Veil's built-in homepage from layout zoom overrides. */
    public static boolean isEligibleZoomUrl(String url) {
        if (url == null) return false;
        String trimmed = url.trim();
        if (trimmed.isEmpty()) return false;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("about:") || lower.startsWith("javascript:") || lower.startsWith("data:")) {
            return false;
        }
        if (BrowserController.isLocalHomeUrl(trimmed)) {
            return false;
        }
        return true;
    }

    public static String buildOverflowCss(int percent) {
        if (percent > 100) {
            return "html,body{overflow-x:hidden!important;overflow-x:clip!important;max-width:100%!important;}"
                + "body,p,li,a,blockquote,td,th{overflow-wrap:anywhere!important;word-break:break-word!important;}"
                + "pre,code,kbd,samp{max-width:100%!important;white-space:pre-wrap!important;overflow-wrap:anywhere!important;word-break:break-word!important;box-sizing:border-box!important;}"
                + "img,video,svg,table{max-width:100%!important;height:auto;}"
                + "canvas{max-width:100%!important;}";
        }
        return "html,body{overflow-x:hidden!important;overflow-x:clip!important;max-width:100%!important;}";
    }

    public static ViewportSpec computeViewportSpec(
        int percent,
        int viewWidthPx,
        float density,
        boolean desktopMode
    ) {
        int rounded = clamp(percent);
        if (rounded == 100) {
            return new ViewportSpec(100, 0, 1.0f, null, "");
        }
        float effectiveDensity = density > 0f ? density : 1.0f;
        float cssW = viewWidthPx > 0 ? (viewWidthPx / effectiveDensity) : 360f;
        float baseCssW = desktopMode ? (float) DesktopViewportManager.DESKTOP_WIDTH : cssW;
        int layoutW = Math.max(1, Math.round(baseCssW * 100f / rounded));
        float scale = cssW / layoutW;
        String s = String.format(Locale.US, "%.4f", scale);
        String vp = "width=" + layoutW + ",initial-scale=" + s + ",minimum-scale=" + s
            + ",maximum-scale=" + s + ",user-scalable=no";
        String overflowCss = buildOverflowCss(rounded);
        return new ViewportSpec(rounded, layoutW, scale, vp, overflowCss);
    }

    public static void applyPercent(WebView webView, int pct) {
        applyPercent(webView, pct, false);
    }

    public static void applyPercent(WebView webView, int pct, boolean desktopMode) {
        if (webView != null) {
            applyPct(webView, clamp(pct), desktopMode);
        }
    }

    private static void applyPct(WebView webView, float pct, boolean desktopMode) {
        int rounded = Math.round(pct);
        if (rounded == 100) {
            try {
                webView.setInitialScale(0);
            } catch (Throwable ignored) {}
            String js = "(function(){try{" +
                "var d=document,h=d.head||d.getElementsByTagName('head')[0]||d.documentElement;" +
                "var st=d.getElementById('" + VEIL_ZOOM_CSS_ID + "');if(st&&st.parentNode)st.parentNode.removeChild(st);" +
                "window.__veilZoomVp=null;window.__veilZoomStyle=null;" +
                "var mine=d.getElementById('" + VEIL_VIEWPORT_ID + "');" +
                "var isDesk=!!window.__acid_desktop_observer||" + (desktopMode ? "true" : "false") + ";" +
                "if(isDesk){" +
                " if(mine&&mine.parentNode)mine.parentNode.removeChild(mine);" +
                " if(window.__acidBridge&&window.__acidBridge.enforceDesktopViewport){window.__acidBridge.enforceDesktopViewport(true);}" +
                " return;" +
                "}" +
                "var ms=h?h.querySelectorAll('meta[name=\"viewport\"]'):[];" +
                "var orig=null;for(var i=0;i<ms.length;i++){if(ms[i]!==mine)orig=ms[i];}" +
                "var oc=orig?(orig.getAttribute('content')||''):'';" +
                "var vv=window.visualViewport;" +
                "var stuck=!!(vv&&Math.abs(vv.scale-1)>0.06&&(mine||(orig&&/device-width/i.test(oc))));" +
                "if(stuck&&h){" +
                " var keep=oc.split(',').map(function(x){return x.trim();}).filter(function(x){" +
                "  var k=x.split('=')[0].trim().toLowerCase();return k==='viewport-fit'||k==='interactive-widget';});" +
                " var rst='width=device-width,initial-scale=1.0001,minimum-scale=1.0001,maximum-scale=1.0001';" +
                " if(keep.length)rst+=','+keep.join(',');" +
                " if(!mine){mine=d.createElement('meta');mine.id='" + VEIL_VIEWPORT_ID + "';mine.setAttribute('name','viewport');}" +
                " mine.setAttribute('content',rst);" +
                " if(mine.parentNode)mine.parentNode.removeChild(mine);" +
                " h.appendChild(mine);" +
                " void(d.documentElement&&d.documentElement.offsetWidth);" +
                " setTimeout(function(){try{" +
                "  if(window.__veilZoomVp)return;" +
                "  var m=d.getElementById('" + VEIL_VIEWPORT_ID + "');" +
                "  if(m&&m.parentNode)m.parentNode.removeChild(m);" +
                " }catch(e){}},60);" +
                "}else if(mine&&mine.parentNode){" +
                " mine.parentNode.removeChild(mine);" +
                "}" +
                "}catch(e){}})();";
            webView.evaluateJavascript(js, null);
            if (desktopMode) {
                DesktopViewportManager.applyDesktopViewport(webView, true);
            }
            return;
        }

        float density = webView.getResources().getDisplayMetrics().density;
        int px = webView.getWidth();
        if (px <= 0) px = webView.getResources().getDisplayMetrics().widthPixels;
        ViewportSpec spec = computeViewportSpec(rounded, px, density, desktopMode);
        if (spec.viewportContent == null) return;

        webView.evaluateJavascript(
            "window.__veilZoomVp=" + JSONObject.quote(spec.viewportContent)
                + ";window.__veilZoomStyle=" + JSONObject.quote(spec.overflowCss) + ";" + FIX_JS,
            null
        );
    }

    private String currentUrl() {
        if (mUrlProvider != null) {
            String u = mUrlProvider.getCurrentUrl();
            return u != null ? u : "";
        }
        if (mWebView != null) {
            String u = mWebView.getUrl();
            return u != null ? u : "";
        }
        return "";
    }

    private boolean handles(String url) {
        return isEligibleZoomUrl(url);
    }

    private boolean isTargetEligible(String url) {
        if (mTargetView == null || mDetached) return false;
        if (mWebView == null && mTargetView.getVisibility() != View.VISIBLE) {
            return false;
        }
        return handles(url);
    }

    private int cur(String url) {
        return mStore != null ? clamp(mStore.get(url)) : 100;
    }

    private boolean isDesktop(String url) {
        return mStore != null && mStore.isDesktop(url);
    }

    private void applyForCurrentTarget(int pct, boolean desktopMode, boolean committed) {
        String url = currentUrl();
        if (mWebView != null) {
            applyPct(mWebView, pct, desktopMode);
        } else if (mGeckoApplier != null && mTargetView != null && handles(url)) {
            float density = mTargetView.getResources().getDisplayMetrics().density;
            int px = mTargetView.getWidth();
            if (px <= 0) px = mTargetView.getResources().getDisplayMetrics().widthPixels;
            ViewportSpec spec = computeViewportSpec(pct, px, density, desktopMode);
            mGeckoApplier.applyViewportSpec(url, spec, desktopMode, committed);
        }
    }

    public void syncCurrentZoom() {
        if (mDetached) return;
        String url = currentUrl();
        if (!handles(url)) return;
        int z = cur(url);
        mLiveZoom = z;
        mLastAppliedPct = z;
        applyForCurrentTarget(z, isDesktop(url), true);
    }

    public void resetToDefault() {
        if (mDetached) return;
        String url = currentUrl();
        mLiveZoom = 100f;
        mLastAppliedPct = 100;
        if (mStore != null) {
            mStore.set(url, 100);
        }
        applyForCurrentTarget(100, isDesktop(url), true);
        if (mListener != null) {
            mListener.onZoomChanged(100, true);
        }
        if (mIndicator != null && mIndicator.getVisibility() == View.VISIBLE) {
            mIndicator.setText("100% (默认)");
            mHandler.removeCallbacks(mHideIndicatorRunnable);
            mHandler.postDelayed(mHideIndicatorRunnable, INDICATOR_HIDE_DELAY_MS);
        }
    }

    public void hideIndicatorImmediately() {
        mHandler.removeCallbacks(mHideIndicatorRunnable);
        if (mIndicator != null) {
            mIndicator.animate().cancel();
            mIndicator.setAlpha(0f);
            mIndicator.setVisibility(View.GONE);
        }
    }

    public void hideIndicatorNow() {
        hideIndicatorImmediately();
    }

    public void detach() {
        mDetached = true;
        mPinching = false;
        mHandler.removeCallbacksAndMessages(null);
        if (mIndicator != null) {
            mIndicator.animate().cancel();
            if (mIndicator.getParent() instanceof ViewGroup) {
                ((ViewGroup) mIndicator.getParent()).removeView(mIndicator);
            }
            mIndicator = null;
        }
    }

    private boolean onTouch(View v, MotionEvent e) {
        if (mDetached || e == null) return false;
        int a = e.getActionMasked();
        String url = currentUrl();
        if (a == MotionEvent.ACTION_DOWN) {
            if (mPinching) {
                mPinching = false;
                commit();
            }
            if (mDelegateTouchListener != null) {
                mDelegateTouchListener.onTouch(v, e);
            }
            if (isTargetEligible(url)) {
                mDetector.onTouchEvent(e);
            }
            return false;
        }
        if (!mPinching) {
            if (mDelegateTouchListener != null) {
                mDelegateTouchListener.onTouch(v, e);
            }
            if (!isTargetEligible(url)) return false;
            mDetector.onTouchEvent(e);
            if (a == MotionEvent.ACTION_POINTER_DOWN && e.getPointerCount() >= 2) {
                mPinching = true;
                mLiveZoom = cur(url);
                mLastAppliedPct = Math.round(mLiveZoom);
                MotionEvent cancel = MotionEvent.obtain(
                    e.getDownTime(), e.getEventTime(),
                    MotionEvent.ACTION_CANCEL, e.getX(0), e.getY(0), 0
                );
                mTargetView.onTouchEvent(cancel);
                cancel.recycle();
                showIndicator(Math.round(mLiveZoom));
                return true;
            }
            return false;
        }
        mDetector.onTouchEvent(e);
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            mPinching = false;
            commit();
        }
        return true;
    }

    private void scheduleApply() {
        int pct = Math.round(mLiveZoom);
        showIndicator(pct);
        if (mListener != null) {
            mListener.onZoomChanged(pct, false);
        }
        long now = System.currentTimeMillis();
        if (now - mLastApplyAt >= 60L) {
            mHandler.removeCallbacks(mThrottledApplyRunnable);
            mApplyPending = false;
            applyLive();
        } else if (!mApplyPending) {
            mApplyPending = true;
            mHandler.postDelayed(mThrottledApplyRunnable, 60L - (now - mLastApplyAt));
        }
    }

    private void applyLive() {
        if (mDetached) return;
        int pct = Math.round(mLiveZoom);
        mLastApplyAt = System.currentTimeMillis();
        if (pct == mLastAppliedPct) return;
        mLastAppliedPct = pct;
        String url = currentUrl();
        applyForCurrentTarget(pct, isDesktop(url), false);
    }

    private void commit() {
        mHandler.removeCallbacks(mThrottledApplyRunnable);
        mApplyPending = false;
        int pct = snapPercent(mLiveZoom);
        mLiveZoom = pct;
        String url = currentUrl();
        if (mStore != null) {
            mStore.set(url, pct);
        }
        mLastAppliedPct = pct;
        applyForCurrentTarget(pct, isDesktop(url), true);
        showIndicator(pct);
        if (mListener != null) {
            mListener.onZoomChanged(pct, true);
        }
        mHandler.removeCallbacks(mHideIndicatorRunnable);
        mHandler.postDelayed(mHideIndicatorRunnable, INDICATOR_HIDE_DELAY_MS);
    }

    private Activity resolveActivity(Context ctx) {
        Context base = ctx;
        while (base != null && !(base instanceof Activity) && base instanceof ContextWrapper) {
            Context next = ((ContextWrapper) base).getBaseContext();
            if (next == base) break;
            base = next;
        }
        return (base instanceof Activity) ? (Activity) base : null;
    }

    private void showIndicator(int pct) {
        if (mDetached || mTargetView == null) return;
        Activity hostActivity = resolveActivity(mTargetView.getContext());
        if (hostActivity == null || hostActivity.isFinishing()) return;
        if (Build.VERSION.SDK_INT >= 17 && hostActivity.isDestroyed()) return;

        if (mIndicator != null && (mIndicator.getContext() != hostActivity || !mIndicator.isAttachedToWindow())) {
            if (mIndicator.getParent() instanceof ViewGroup) {
                ((ViewGroup) mIndicator.getParent()).removeView(mIndicator);
            }
            mIndicator = null;
        }

        boolean dark = (mTargetView.getContext().getResources().getConfiguration().uiMode
            & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        // Prefer matching WebView background brightness if AcidTheme set it
        if (mIndicator == null) {
            View content = hostActivity.findViewById(android.R.id.content);
            if (!(content instanceof ViewGroup)) return;

            mIndicator = new TextView(hostActivity);
            mIndicator.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            mIndicator.setTypeface(Typeface.DEFAULT_BOLD);
            mIndicator.setSingleLine(true);
            mIndicator.setGravity(Gravity.CENTER);
            int padH = AcidTheme.dp(hostActivity, 12);
            int padV = AcidTheme.dp(hostActivity, 6);
            mIndicator.setPadding(padH, padV, padH, padV);
            if (Build.VERSION.SDK_INT >= 21) {
                mIndicator.setElevation(AcidTheme.dp(hostActivity, 6));
            }
            mIndicator.setClickable(true);
            mIndicator.setFocusable(false);
            mIndicator.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    resetToDefault();
                }
            });

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
            );
            lp.bottomMargin = AcidTheme.dp(hostActivity, 88);
            ((ViewGroup) content).addView(mIndicator, lp);
        }

        int bg = dark ? Color.parseColor("#CC141418") : Color.parseColor("#E01E293B");
        int stroke = dark ? Color.parseColor("#55FFFFFF") : Color.parseColor("#33FFFFFF");
        mIndicator.setTextColor(Color.WHITE);
        mIndicator.setBackground(AcidTheme.pillBg(hostActivity, bg, stroke, AcidTheme.RADIUS_PILL));

        mHandler.removeCallbacks(mHideIndicatorRunnable);
        mIndicator.animate().cancel();
        mIndicator.setAlpha(1f);
        mIndicator.setVisibility(View.VISIBLE);
        mIndicator.bringToFront();
        mIndicator.setText(pct == 100 ? "100% (默认)" : (pct + "% · ↺"));
    }
}
