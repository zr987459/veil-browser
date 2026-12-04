package com.ziro.veil.gecko;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.acid.browser.VeilContainerEnv;
import com.acid.browser.VeilContainerManager;
import com.acid.browser.VeilCookieManager;
import com.acid.browser.VeilMihomoEngine;
import com.acid.browser.VeilPinchZoom;
import com.acid.browser.VeilProxySubscriptionManager;
import com.acid.browser.VeilProxyTunnel;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.ContentBlocking;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.StorageController;
import org.mozilla.geckoview.WebExtension;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Singleton manager for {@link GeckoRuntime} and the built-in {@code veil-proxy-router}
 * WebExtension (handling per-container SOCKS5/HTTP proxy routing, zero-race session context
 * expectation, and full-scope HttpOnly {@code browser.cookies} RPC).
 */
public final class VeilGeckoRuntime {

    private static final String TAG = "VeilGeckoRuntime";
    public static final String PROXY_ROUTER_ID = "veil-proxy-router@ziro.veil";
    private static final String PROXY_ROUTER_URI = "resource://android/assets/extensions/veil-proxy-router/";
    private static final String PROXY_NATIVE_APP = "veilProxyRouter";
    private static final long ROUTER_READY_TIMEOUT_MS = 4000L;
    private static final long EXPECT_ACK_TIMEOUT_MS = 1200L;
    private static final long SYNC_ACK_TIMEOUT_MS = 2500L;

    public interface CookieExportCallback {
        void onComplete(boolean ok, @NonNull List<VeilCookieManager.CookieEntry> cookies, @Nullable String error);
    }

    public interface CookieOpCallback {
        void onComplete(boolean ok, int count, @Nullable String error);
    }

    public static final class CookieHostStats {
        public final int totalCount;
        public final int meaningfulCount;
        public final List<String> previewNames;
        public final long updatedAtMs;

        public CookieHostStats(int totalCount, int meaningfulCount, List<String> previewNames, long updatedAtMs) {
            this.totalCount = totalCount;
            this.meaningfulCount = meaningfulCount;
            this.previewNames = previewNames != null
                ? Collections.unmodifiableList(new ArrayList<>(previewNames))
                : Collections.<String>emptyList();
            this.updatedAtMs = updatedAtMs;
        }
    }

    private static final class PendingCookieReq {
        final CookieExportCallback exportCb;
        final CookieOpCallback opCb;
        final Runnable timeoutTask;
        final String contextId;
        final String domain;

        PendingCookieReq(
            CookieExportCallback exportCb,
            CookieOpCallback opCb,
            Runnable timeoutTask,
            String contextId,
            String domain
        ) {
            this.exportCb = exportCb;
            this.opCb = opCb;
            this.timeoutTask = timeoutTask;
            this.contextId = contextId;
            this.domain = domain;
        }
    }

    private static final class PendingExpectation {
        final long seq;
        final String contextId;
        final Runnable onAck;
        final Runnable timeoutTask;

        PendingExpectation(long seq, String contextId, Runnable onAck, Runnable timeoutTask) {
            this.seq = seq;
            this.contextId = contextId;
            this.onAck = onAck;
            this.timeoutTask = timeoutTask;
        }
    }

    private static final class PendingSyncCallback {
        final Runnable callback;
        final Runnable timeoutTask;

        PendingSyncCallback(Runnable callback, Runnable timeoutTask) {
            this.callback = callback;
            this.timeoutTask = timeoutTask;
        }
    }

    private static final class PendingJsonRpc {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<JSONObject> result = new AtomicReference<>();
    }

    private static volatile VeilGeckoRuntime sInstance;

    private final Context mAppContext;
    private final GeckoRuntime mRuntime;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mRouteExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "veil-gecko-route");
        t.setDaemon(true);
        return t;
    });

    private volatile WebExtension mRouterExtension;
    private volatile WebExtension.Port mRouterPort;
    private volatile boolean mRouterInstallStarted;
    private volatile boolean mFirstSyncAcked;
    private volatile JSONObject mLastSyncPayload;
    private volatile String mActiveContextId = "veil_default";
    private volatile boolean mGpcEnabled = true;

    private volatile VeilContainerManager mLastContainerManager;
    private volatile VeilProxySubscriptionManager mLastSubManager;
    private volatile VeilMihomoEngine mLastMihomoEngine;
    private final AtomicBoolean mResyncInFlight = new AtomicBoolean(false);
    private final Object mRouteSyncLock = new Object();
    private boolean mRouteSyncRunning = false;
    private boolean mRouteSyncPending = false;
    private VeilContainerManager mPendingRouteCm;
    private VeilProxySubscriptionManager mPendingRouteSm;
    private VeilMihomoEngine mPendingRouteEngine;
    private final List<Runnable> mPendingRouteWaiters = new ArrayList<>();
    private volatile String mLastMihomoSig = "";

    private final AtomicLong mExpectSeqCounter = new AtomicLong(0);
    private final AtomicLong mSyncSeqCounter = new AtomicLong(0);

    private final ConcurrentHashMap<String, Integer> mContainerMihomoPorts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, VeilProxyTunnel> mContainerManualTunnels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> mContainerManualPorts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> mContainerProxyErrors = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<String>> mPendingSyncedIdsBySeq = new ConcurrentHashMap<>();
    private final Set<String> mSyncedContainerIds = ConcurrentHashMap.newKeySet();
    private final Set<String> mMappedContexts = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, PendingCookieReq> mPendingCookieReqs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PendingJsonRpc> mPendingAutomationReqs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, PendingExpectation> mPendingExpectAcks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, PendingSyncCallback> mPendingSyncCallbacks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<Runnable>> mWarmingWaiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, CookieHostStats>> mContainerActiveCookieHosts =
        new ConcurrentHashMap<>();

    private final List<Runnable> mPendingReadyCallbacks = new ArrayList<>();
    private final List<PendingExpectation> mPendingQueueToFlush = new ArrayList<>();
    private final Map<String, JSONObject> mPendingZoomMessages = new LinkedHashMap<>();

    private VeilGeckoRuntime(@NonNull Context context) {
        mAppContext = context.getApplicationContext();
        mMappedContexts.add("veil_default");

        ContentBlocking.Settings cbSettings = new ContentBlocking.Settings.Builder()
            .antiTracking(
                ContentBlocking.AntiTracking.AD
                    | ContentBlocking.AntiTracking.SOCIAL
                    | ContentBlocking.AntiTracking.CRYPTOMINING
                    | ContentBlocking.AntiTracking.FINGERPRINTING
            )
            .cookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS)
            .cookieBehaviorPrivateMode(ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS)
            .build();

        GeckoRuntimeSettings settings = new GeckoRuntimeSettings.Builder()
            .consoleOutput(true)
            .extensionsProcessEnabled(true)
            .extensionsWebAPIEnabled(true)
            .remoteDebuggingEnabled(false)
            .contentBlocking(cbSettings)
            .build();

        mRuntime = GeckoRuntime.create(mAppContext, settings);
    }

    @NonNull
    public static VeilGeckoRuntime getInstance(@NonNull Context context) {
        if (sInstance == null) {
            synchronized (VeilGeckoRuntime.class) {
                if (sInstance == null) {
                    sInstance = new VeilGeckoRuntime(context);
                }
            }
        }
        return sInstance;
    }

    @NonNull
    public GeckoRuntime getRuntime() {
        return mRuntime;
    }

    public void applyPreferredColorScheme(boolean dark) {
        try {
            mRuntime.getSettings().setPreferredColorScheme(
                dark ? GeckoRuntimeSettings.COLOR_SCHEME_DARK : GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
            );
        } catch (Throwable t) {
            Log.w(TAG, "applyPreferredColorScheme failed", t);
        }
    }

    public void applyPrivacySettings(boolean antiTrackingEnabled, boolean blockThirdPartyCookies) {
        try {
            ContentBlocking.Settings cb = mRuntime.getSettings().getContentBlocking();
            cb.setEnhancedTrackingProtectionLevel(
                antiTrackingEnabled ? ContentBlocking.EtpLevel.STRICT : ContentBlocking.EtpLevel.DEFAULT
            );
            cb.setAntiTracking(
                antiTrackingEnabled
                    ? (ContentBlocking.AntiTracking.AD
                        | ContentBlocking.AntiTracking.SOCIAL
                        | ContentBlocking.AntiTracking.CRYPTOMINING
                        | ContentBlocking.AntiTracking.FINGERPRINTING)
                    : ContentBlocking.AntiTracking.NONE
            );
            int cookieBehavior = blockThirdPartyCookies
                ? ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY
                : (antiTrackingEnabled
                    ? ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS
                    : ContentBlocking.CookieBehavior.ACCEPT_ALL);
            cb.setCookieBehavior(cookieBehavior);
            cb.setCookieBehaviorPrivateMode(cookieBehavior);
        } catch (Throwable t) {
            Log.w(TAG, "applyPrivacySettings failed", t);
        }
    }

    public void setFontSizeFactor(float factor) {
        try {
            float clamped = Math.max(0.5f, Math.min(2.0f, factor));
            mRuntime.getSettings().setAutomaticFontSizeAdjustment(false);
            mRuntime.getSettings().setFontSizeFactor(clamped);
        } catch (Throwable t) {
            Log.w(TAG, "setFontSizeFactor failed", t);
        }
    }

    public void clearStorageData(long flags) {
        mMainHandler.post(() -> {
            try {
                mRuntime.getStorageController().clearData(flags);
            } catch (Throwable t) {
                Log.w(TAG, "clearStorageData failed", t);
            }
        });
    }

    public void clearPrivateData() {
        clearStorageData(
            StorageController.ClearFlags.ALL_CACHES
                | StorageController.ClearFlags.COOKIES
                | StorageController.ClearFlags.SITE_DATA
        );
    }

    public void clearSiteStorageFromHost(@Nullable String baseDomain) {
        if (baseDomain == null || baseDomain.trim().isEmpty()) return;
        final String clean = baseDomain.trim().toLowerCase(Locale.ROOT);
        mMainHandler.post(() -> {
            try {
                mRuntime.getStorageController().clearDataFromBaseDomain(
                    clean,
                    StorageController.ClearFlags.DOM_STORAGES | StorageController.ClearFlags.ALL_CACHES
                );
            } catch (Throwable t) {
                Log.w(TAG, "clearSiteStorageFromHost failed for " + clean, t);
            }
        });
    }

    public void clearSessionContextData(@Nullable String containerId) {
        final String ctxId = contextIdForContainer(containerId);
        mMainHandler.post(() -> {
            try {
                mRuntime.getStorageController().clearDataForSessionContext(ctxId);
            } catch (Throwable t) {
                Log.w(TAG, "clearSessionContextData failed for " + ctxId, t);
            }
        });
    }

    public void setActiveContextId(@Nullable String contextId) {
        mActiveContextId = (contextId == null || contextId.trim().isEmpty()) ? "veil_default" : contextId.trim();
    }

    public boolean isGpcEnabled() {
        return mGpcEnabled;
    }

    public boolean setGpcEnabled(boolean enabled) {
        boolean prev = mGpcEnabled;
        mGpcEnabled = enabled;
        return prev != enabled;
    }

    public boolean isRouterReady() {
        if (mRouterPort == null) return false;
        return mLastSyncPayload == null || mFirstSyncAcked;
    }

    public boolean isRouterSynced() {
        return mRouterPort != null && mFirstSyncAcked;
    }

    public boolean isContainerRouteSynced(@Nullable String containerId) {
        if (!isRouterReady()) return false;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        return mSyncedContainerIds.contains(cid);
    }

    public int getResolvedLocalMixedPort(@Nullable String containerId) {
        if (containerId == null) return 0;
        String cid = containerId.trim();
        Integer p = mContainerMihomoPorts.get(cid);
        if (p != null && p > 0) return p;
        Integer tp = mContainerManualPorts.get(cid);
        return tp != null ? tp : 0;
    }

    public int getAnyResolvedLocalMixedPort(@Nullable String preferredContainerId) {
        int preferred = getResolvedLocalMixedPort(preferredContainerId);
        if (preferred > 0) return preferred;
        for (Integer p : mContainerMihomoPorts.values()) {
            if (p != null && p > 0) return p;
        }
        for (Integer p : mContainerManualPorts.values()) {
            if (p != null && p > 0) return p;
        }
        return 0;
    }

    @NonNull
    public String getContainerProxyError(@Nullable String containerId) {
        if (containerId == null) return "";
        String err = mContainerProxyErrors.get(containerId.trim());
        return err != null ? err : "";
    }

    /**
     * Runs {@code callback} on the main thread once {@code veil-proxy-router} is installed,
     * connected via Native Messaging, and (if routes have been queued) initial {@code syncRoutes}
     * has been ACKed — capped by a {@value #ROUTER_READY_TIMEOUT_MS}ms safety timeout so UI never hangs.
     */
    public void whenRouterReady(@NonNull Runnable callback) {
        ensureRouterInstalled(null);
        final AtomicBoolean fired = new AtomicBoolean(false);
        final Runnable wrapped = () -> {
            if (fired.compareAndSet(false, true)) {
                callback.run();
            }
        };
        if (isRouterReady()) {
            mMainHandler.post(wrapped);
            return;
        }
        synchronized (this) {
            if (isRouterReady()) {
                mMainHandler.post(wrapped);
                return;
            }
            mPendingReadyCallbacks.add(wrapped);
        }
        mMainHandler.postDelayed(() -> {
            if (fired.compareAndSet(false, true)) {
                synchronized (VeilGeckoRuntime.this) {
                    mPendingReadyCallbacks.remove(wrapped);
                }
                Log.w(TAG, "whenRouterReady timed out after " + ROUTER_READY_TIMEOUT_MS + "ms; proceeding");
                callback.run();
            }
        }, ROUTER_READY_TIMEOUT_MS);
    }

    /**
     * Queues a deterministic context expectation for the next GeckoSession creation (used for
     * {@code onNewSession} where GeckoView opens the returned session internally).
     */
    public void expectNextSessionContext(@Nullable String contextId) {
        final String ctx = (contextId == null || contextId.trim().isEmpty()) ? "veil_default" : contextId.trim();
        final long seq = mExpectSeqCounter.incrementAndGet();
        WebExtension.Port port = mRouterPort;
        if (port != null) {
            try {
                JSONObject msg = new JSONObject();
                msg.put("type", "expectContext");
                msg.put("contextId", ctx);
                msg.put("seq", seq);
                port.postMessage(msg);
                return;
            } catch (Throwable ignored) {}
        }
        synchronized (this) {
            mPendingQueueToFlush.add(new PendingExpectation(seq, ctx, null, null));
        }
    }

    /**
     * Deterministically binds {@code contextId} via FIFO queue + ACK handshake in
     * {@code veil-proxy-router} before calling {@code session.open(mRuntime)} and {@code onReady}.
     */
    public void openSessionForContext(
        @NonNull GeckoSession session,
        @Nullable String contextId,
        @Nullable Runnable onReady
    ) {
        final String ctx = (contextId == null || contextId.trim().isEmpty()) ? "veil_default" : contextId.trim();
        whenRouterReady(() -> {
            if (session.isOpen()) {
                if (onReady != null) onReady.run();
                return;
            }
            WebExtension.Port port = mRouterPort;
            if (port == null) {
                try {
                    if (!session.isOpen()) session.open(mRuntime);
                } catch (Throwable ignored) {}
                if (onReady != null) onReady.run();
                return;
            }

            final long seq = mExpectSeqCounter.incrementAndGet();
            final AtomicBoolean completed = new AtomicBoolean(false);
            final Runnable openAndRun = () -> {
                if (!completed.compareAndSet(false, true)) return;
                PendingExpectation removed = mPendingExpectAcks.remove(seq);
                if (removed != null && removed.timeoutTask != null) {
                    mMainHandler.removeCallbacks(removed.timeoutTask);
                }
                try {
                    if (!session.isOpen()) {
                        session.open(mRuntime);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "session.open failed for context " + ctx, t);
                }
                if (onReady != null) {
                    onReady.run();
                }
            };

            Runnable timeoutTask = () -> {
                Log.w(TAG, "expectContextAck timeout for seq=" + seq + " ctx=" + ctx);
                openAndRun.run();
            };
            PendingExpectation exp = new PendingExpectation(seq, ctx, openAndRun, timeoutTask);
            mPendingExpectAcks.put(seq, exp);
            mMainHandler.postDelayed(timeoutTask, EXPECT_ACK_TIMEOUT_MS);

            try {
                JSONObject msg = new JSONObject();
                msg.put("type", "expectContext");
                msg.put("contextId", ctx);
                msg.put("seq", seq);
                port.postMessage(msg);
            } catch (Throwable t) {
                mMainHandler.removeCallbacks(timeoutTask);
                mPendingExpectAcks.remove(seq);
                synchronized (VeilGeckoRuntime.this) {
                    mPendingQueueToFlush.add(exp);
                }
                openAndRun.run();
            }
        });
    }

    public synchronized void ensureRouterInstalled(@Nullable Runnable onReady) {
        if (isRouterReady()) {
            if (onReady != null) mMainHandler.post(onReady);
            return;
        }
        if (onReady != null) {
            mPendingReadyCallbacks.add(onReady);
        }
        if (mRouterInstallStarted) {
            return;
        }
        mRouterInstallStarted = true;
        mMainHandler.post(() -> {
            GeckoResult<WebExtension> res = mRuntime.getWebExtensionController()
                .ensureBuiltIn(PROXY_ROUTER_URI, PROXY_ROUTER_ID);
            res.accept(ext -> {
                if (ext == null) {
                    Log.w(TAG, "Built-in proxy router returned null extension");
                    flushReadyCallbacks();
                    return;
                }
                mRouterExtension = ext;
                ext.setMessageDelegate(new WebExtension.MessageDelegate() {
                    @Override
                    public void onConnect(@NonNull WebExtension.Port port) {
                        mRouterPort = port;
                        port.setDelegate(new WebExtension.PortDelegate() {
                            @Override
                            public void onPortMessage(@NonNull Object message, @NonNull WebExtension.Port p) {
                                handlePortMessage(message);
                            }

                            @Override
                            public void onDisconnect(@NonNull WebExtension.Port p) {
                                if (mRouterPort == p) {
                                    mRouterPort = null;
                                    mFirstSyncAcked = false;
                                }
                            }
                        });
                        flushQueuedExpectationsOnPort(port);
                        flushPendingZoomMessagesOnPort(port);
                        JSONObject cached = mLastSyncPayload;
                        if (cached != null) {
                            try {
                                port.postMessage(cached);
                            } catch (Throwable ignored) {}
                        } else {
                            flushReadyCallbacks();
                        }
                    }
                }, PROXY_NATIVE_APP);
            }, err -> {
                Log.w(TAG, "Failed to install built-in proxy router", err);
                flushReadyCallbacks();
            });
        });
    }

    private void flushQueuedExpectationsOnPort(@NonNull WebExtension.Port port) {
        List<PendingExpectation> toFlush;
        synchronized (this) {
            if (mPendingQueueToFlush.isEmpty()) return;
            toFlush = new ArrayList<>(mPendingQueueToFlush);
            mPendingQueueToFlush.clear();
        }
        for (PendingExpectation exp : toFlush) {
            try {
                JSONObject msg = new JSONObject();
                msg.put("type", "expectContext");
                msg.put("contextId", exp.contextId);
                msg.put("seq", exp.seq);
                port.postMessage(msg);
            } catch (Throwable ignored) {}
        }
    }

    private void flushPendingZoomMessagesOnPort(@NonNull WebExtension.Port port) {
        List<JSONObject> toFlush;
        synchronized (this) {
            if (mPendingZoomMessages.isEmpty()) return;
            toFlush = new ArrayList<>(mPendingZoomMessages.values());
            mPendingZoomMessages.clear();
        }
        for (JSONObject msg : toFlush) {
            try {
                port.postMessage(msg);
            } catch (Throwable ignored) {}
        }
    }

    public void applyPageReflowZoom(
        @Nullable String hostOrUrl,
        @NonNull VeilPinchZoom.ViewportSpec spec,
        boolean activeOnly
    ) {
        String host = VeilCookieManager.extractRawHost(hostOrUrl);
        if (host.isEmpty()) return;
        final JSONObject msg = new JSONObject();
        try {
            msg.put("type", "setPageZoom");
            msg.put("host", host);
            msg.put("percent", spec.percent);
            msg.put("viewportContent", spec.viewportContent != null ? spec.viewportContent : "");
            msg.put("overflowCss", spec.overflowCss != null ? spec.overflowCss : "");
            msg.put("activeOnly", activeOnly);
        } catch (Throwable t) {
            return;
        }
        Runnable sendTask = () -> {
            WebExtension.Port port = mRouterPort;
            if (port != null) {
                try {
                    port.postMessage(msg);
                    return;
                } catch (Throwable ignored) {}
            }
            if (!activeOnly) {
                synchronized (VeilGeckoRuntime.this) {
                    mPendingZoomMessages.put(host, msg);
                }
                ensureRouterInstalled(null);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            sendTask.run();
        } else {
            mMainHandler.post(sendTask);
        }
    }

    private synchronized void flushReadyCallbacks() {
        List<Runnable> cbs = new ArrayList<>(mPendingReadyCallbacks);
        mPendingReadyCallbacks.clear();
        for (Runnable r : cbs) {
            mMainHandler.post(r);
        }
    }

    private void recordMappedContexts(@Nullable JSONArray arr) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            String cid = arr.optString(i, "").trim();
            if (!cid.isEmpty()) {
                mMappedContexts.add(cid);
                notifyWarmingWaiters(cid);
            }
        }
    }

    private void notifyWarmingWaiters(@NonNull String contextId) {
        List<Runnable> waiters = mWarmingWaiters.remove(contextId);
        if (waiters != null) {
            for (Runnable r : waiters) {
                mMainHandler.post(r);
            }
        }
    }

    private void handlePortMessage(@NonNull Object message) {
        if (!(message instanceof JSONObject)) return;
        JSONObject obj = (JSONObject) message;
        String type = obj.optString("type", "");
        if ("ready".equals(type) || "storeMapSnapshot".equals(type)) {
            recordMappedContexts(obj.optJSONArray("mappedContexts"));
            if ("ready".equals(type)) {
                WebExtension.Port p = mRouterPort;
                if (p != null) {
                    flushQueuedExpectationsOnPort(p);
                    JSONObject cached = mLastSyncPayload;
                    if (cached != null) {
                        try {
                            p.postMessage(cached);
                        } catch (Throwable ignored) {}
                    } else if (mLastContainerManager != null) {
                        reSyncRoutesIfAvailable();
                    } else {
                        flushReadyCallbacks();
                    }
                }
            }
            return;
        }
        if ("syncRoutesAck".equals(type)) {
            recordMappedContexts(obj.optJSONArray("mappedContexts"));
            mFirstSyncAcked = true;
            long syncSeq = obj.optLong("syncSeq", 0L);
            Set<String> ackedIds = mPendingSyncedIdsBySeq.remove(syncSeq);
            if (ackedIds != null) {
                mSyncedContainerIds.clear();
                mSyncedContainerIds.addAll(ackedIds);
            }
            flushReadyCallbacks();
            PendingSyncCallback cb = mPendingSyncCallbacks.remove(syncSeq);
            if (cb != null) {
                mMainHandler.removeCallbacks(cb.timeoutTask);
                mMainHandler.post(cb.callback);
            }
            return;
        }
        if ("expectContextAck".equals(type)) {
            long seq = obj.optLong("seq", 0L);
            PendingExpectation exp = mPendingExpectAcks.get(seq);
            if (exp != null && exp.onAck != null) {
                mMainHandler.post(exp.onAck);
            }
            return;
        }
        if ("storeMapped".equals(type)) {
            String ctxId = obj.optString("contextId", "").trim();
            if (!ctxId.isEmpty()) {
                mMappedContexts.add(ctxId);
                notifyWarmingWaiters(ctxId);
            }
            return;
        }
        if ("unmappedStore".equals(type)) {
            String storeId = obj.optString("storeId", "");
            Log.w(TAG, "Received unmappedStore alert for storeId=" + storeId + "; triggering route resync");
            reSyncRoutesIfAvailable();
            return;
        }
        if ("evalInTabResult".equals(type) || "observeCrossFramesResult".equals(type) || "actInFrameResult".equals(type)) {
            String reqId = obj.optString("reqId", "");
            PendingJsonRpc pending = mPendingAutomationReqs.remove(reqId);
            if (pending != null) {
                pending.result.set(obj);
                pending.latch.countDown();
            }
            return;
        }
        if ("cookieResult".equals(type)) {
            String reqId = obj.optString("reqId", "");
            PendingCookieReq pending = mPendingCookieReqs.remove(reqId);
            if (pending == null) return;
            mMainHandler.removeCallbacks(pending.timeoutTask);
            boolean ok = obj.optBoolean("ok", false);
            String err = obj.optString("error", "");
            if (pending.exportCb != null) {
                List<VeilCookieManager.CookieEntry> list = new ArrayList<>();
                JSONArray arr = obj.optJSONArray("cookies");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject c = arr.optJSONObject(i);
                        if (c == null) continue;
                        String name = c.optString("name", "").trim();
                        if (name.isEmpty()) continue;
                        list.add(new VeilCookieManager.CookieEntry(
                            name,
                            c.optString("value", ""),
                            c.optString("domain", ""),
                            c.optString("path", "/"),
                            c.optBoolean("secure", false),
                            c.optBoolean("httpOnly", false),
                            c.optString("sameSite", ""),
                            c.optDouble("expirationDate", 0.0)
                        ));
                    }
                }
                if (ok && pending.contextId != null) {
                    mMappedContexts.add(pending.contextId);
                    updateCookieHostStatsCache(pending.contextId, pending.domain, list);
                }
                mMainHandler.post(() -> pending.exportCb.onComplete(ok, list, err.isEmpty() ? null : err));
            } else if (pending.opCb != null) {
                int count = obj.has("count")
                    ? obj.optInt("count", 0)
                    : (obj.has("importedCount")
                        ? obj.optInt("importedCount", 0)
                        : obj.optInt("removedCount", 0));
                if (ok && pending.contextId != null) {
                    mMappedContexts.add(pending.contextId);
                }
                mMainHandler.post(() -> pending.opCb.onComplete(ok, count, err.isEmpty() ? null : err));
            }
        }
    }

    private void reSyncRoutesIfAvailable() {
        if (mLastContainerManager == null) return;
        if (!mResyncInFlight.compareAndSet(false, true)) return;
        syncProxyRoutesAsync(mLastContainerManager, mLastSubManager, mLastMihomoEngine, () -> mResyncInFlight.set(false));
    }

    /**
     * Resolves all container proxy routes (Mihomo multi-port listeners for subscription nodes
     * and direct {@code http://}/{@code socks5://} endpoints) and pushes the full map into
     * {@code veil-proxy-router} so every container runs in parallel without global proxy conflicts.
     *
     * <p>Concurrent/burst calls are coalesced so only the latest state is synced once per round,
     * and Mihomo is restarted only when the bound node signature changes or the process died.
     */
    public void syncProxyRoutesAsync(
        @Nullable VeilContainerManager containerManager,
        @Nullable VeilProxySubscriptionManager subManager,
        @Nullable VeilMihomoEngine mihomoEngine,
        @Nullable Runnable onSynced
    ) {
        if (containerManager != null) mLastContainerManager = containerManager;
        if (subManager != null) mLastSubManager = subManager;
        if (mihomoEngine != null) mLastMihomoEngine = mihomoEngine;

        ensureRouterInstalled(null);
        synchronized (mRouteSyncLock) {
            mPendingRouteCm = containerManager != null ? containerManager : mLastContainerManager;
            mPendingRouteSm = subManager != null ? subManager : mLastSubManager;
            mPendingRouteEngine = mihomoEngine != null ? mihomoEngine : mLastMihomoEngine;
            if (onSynced != null) {
                mPendingRouteWaiters.add(onSynced);
            }
            mRouteSyncPending = true;
            if (mRouteSyncRunning) {
                return;
            }
            mRouteSyncRunning = true;
        }

        mRouteExecutor.execute(() -> {
            while (true) {
                final VeilContainerManager cm;
                final VeilProxySubscriptionManager sm;
                final VeilMihomoEngine eng;
                final List<Runnable> waiters;
                synchronized (mRouteSyncLock) {
                    if (!mRouteSyncPending) {
                        mRouteSyncRunning = false;
                        break;
                    }
                    mRouteSyncPending = false;
                    cm = mPendingRouteCm;
                    sm = mPendingRouteSm;
                    eng = mPendingRouteEngine;
                    waiters = mPendingRouteWaiters.isEmpty()
                        ? Collections.<Runnable>emptyList()
                        : new ArrayList<>(mPendingRouteWaiters);
                    mPendingRouteWaiters.clear();
                }
                runSingleRouteSyncPass(cm, sm, eng, waiters);
            }
        });
    }

    private void runSingleRouteSyncPass(
        @Nullable VeilContainerManager containerManager,
        @Nullable VeilProxySubscriptionManager subManager,
        @Nullable VeilMihomoEngine mihomoEngine,
        @NonNull List<Runnable> waiters
    ) {
        final Runnable combinedOnSynced = waiters.isEmpty() ? null : () -> {
            for (Runnable w : waiters) {
                if (w != null) {
                    try {
                        w.run();
                    } catch (Throwable ignored) {}
                }
            }
        };
        try {
            List<VeilContainerManager.Container> containers = containerManager != null
                ? containerManager.listContainers()
                : Collections.emptyList();

            Map<String, VeilProxySubscriptionManager.ProxyNode> mihomoNodes = new LinkedHashMap<>();
            Map<String, JSONObject> directSpecs = new LinkedHashMap<>();
            Map<String, String> nextErrors = new LinkedHashMap<>();
            Set<String> activeTunnelContainers = new HashSet<>();

            for (VeilContainerManager.Container c : containers) {
                if (c == null || c.id == null) continue;
                String rawProxy = c.proxyUrl != null ? c.proxyUrl.trim() : "";
                if (rawProxy.isEmpty() || "direct".equalsIgnoreCase(rawProxy)) {
                    directSpecs.put(c.id, buildDirectSpec());
                    continue;
                }
                if (VeilProxyTunnel.ProxyEndpoint.isVeilNodeUri(rawProxy)) {
                    String nodeId = rawProxy.substring(VeilProxyTunnel.ProxyEndpoint.NODE_URI_PREFIX.length()).trim();
                    VeilProxySubscriptionManager.ProxyNode node = subManager != null ? subManager.getNode(nodeId) : null;
                    if (node != null) {
                        if (node.isDirectTunnelSupported()) {
                            VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(node.rawProxyUrl);
                            if (ep != null) {
                                directSpecs.put(c.id, resolveManualEndpointSpec(c.id, ep, activeTunnelContainers));
                                continue;
                            }
                        }
                        if (node.clashYamlBlock != null && !node.clashYamlBlock.trim().isEmpty()) {
                            mihomoNodes.put(c.id, node);
                            continue;
                        }
                    }
                    // Fail-closed: node missing/invalid on a proxied container must never fall back to direct
                    nextErrors.put(c.id, node == null ? "订阅节点不存在" : "节点配置不完整");
                    directSpecs.put(c.id, buildFailClosedSpec());
                    continue;
                }
                VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(rawProxy);
                if (ep != null) {
                    directSpecs.put(c.id, resolveManualEndpointSpec(c.id, ep, activeTunnelContainers));
                } else {
                    nextErrors.put(c.id, "代理地址格式无效");
                    directSpecs.put(c.id, buildFailClosedSpec());
                }
            }
            pruneInactiveManualTunnels(activeTunnelContainers);

            Map<String, Integer> portMap = Collections.emptyMap();
            if (!mihomoNodes.isEmpty()) {
                StringBuilder sigSb = new StringBuilder();
                for (Map.Entry<String, VeilProxySubscriptionManager.ProxyNode> me : mihomoNodes.entrySet()) {
                    VeilProxySubscriptionManager.ProxyNode n = me.getValue();
                    sigSb.append(me.getKey()).append('=')
                        .append(n.id).append(':')
                        .append(n.clashYamlBlock != null ? n.clashYamlBlock.hashCode() : 0)
                        .append(';');
                }
                String mihomoSig = sigSb.toString();

                if (mihomoEngine == null || !mihomoEngine.isBinaryAvailable()) {
                    mLastMihomoSig = "";
                    for (Map.Entry<String, VeilProxySubscriptionManager.ProxyNode> me : mihomoNodes.entrySet()) {
                        nextErrors.put(me.getKey(), "Mihomo 内核不可用");
                    }
                } else {
                    boolean reused = false;
                    if (mihomoSig.equals(mLastMihomoSig) && mihomoEngine.isMultiContainerAlive()) {
                        Map<String, Integer> existingPorts = mihomoEngine.getMultiContainerPorts();
                        if (existingPorts != null && !existingPorts.isEmpty()) {
                            portMap = existingPorts;
                            reused = true;
                        }
                    }
                    if (!reused) {
                        try {
                            portMap = mihomoEngine.startMultiContainerRouting(mihomoNodes);
                            mLastMihomoSig = (portMap != null && portMap.size() == mihomoNodes.size())
                                ? mihomoSig
                                : "";
                            for (Map.Entry<String, VeilProxySubscriptionManager.ProxyNode> me : mihomoNodes.entrySet()) {
                                Integer assigned = portMap != null ? portMap.get(me.getKey()) : null;
                                if (assigned == null || assigned <= 0) {
                                    nextErrors.put(me.getKey(), "节点配置异常，Mihomo 启动被跳过 (" + me.getValue().name + ")");
                                }
                            }
                        } catch (Throwable t) {
                            mLastMihomoSig = "";
                            Log.w(TAG, "startMultiContainerRouting failed", t);
                            String msg = t.getMessage() != null && !t.getMessage().trim().isEmpty()
                                ? t.getMessage().trim()
                                : t.getClass().getSimpleName();
                            for (Map.Entry<String, VeilProxySubscriptionManager.ProxyNode> me : mihomoNodes.entrySet()) {
                                nextErrors.put(me.getKey(), "Mihomo 启动失败: " + msg);
                            }
                        }
                    }
                }
            } else {
                mLastMihomoSig = "";
                if (mihomoEngine != null) {
                    mihomoEngine.stopMultiContainerRouting();
                }
            }

            mContainerProxyErrors.clear();
            mContainerProxyErrors.putAll(nextErrors);
            mContainerMihomoPorts.clear();
            if (portMap != null) {
                mContainerMihomoPorts.putAll(portMap);
            }

            JSONObject containerProxies = new JSONObject();
            JSONObject containerEnvs = new JSONObject();
            JSONObject contextAliases = new JSONObject();
            Set<String> syncedIds = new HashSet<>();
            final boolean gpcEnabled = mGpcEnabled;

            for (VeilContainerManager.Container c : containers) {
                if (c == null || c.id == null) continue;
                syncedIds.add(c.id);
                String ctxKey = VeilContainerManager.DEFAULT_CONTAINER_ID.equals(c.id)
                    ? "veil_default"
                    : ("veil_" + c.id);
                contextAliases.put("veil_" + c.id, ctxKey);
                containerEnvs.put(ctxKey, VeilContainerEnv.toGeckoEnvJson(mAppContext, c.profile, gpcEnabled));

                Integer mihomoPort = portMap != null ? portMap.get(c.id) : null;
                if (mihomoPort != null && mihomoPort > 0) {
                    JSONObject spec = new JSONObject();
                    spec.put("type", "socks");
                    spec.put("host", "127.0.0.1");
                    spec.put("port", mihomoPort.intValue());
                    spec.put("proxyDNS", true);
                    containerProxies.put(ctxKey, spec);
                } else if (directSpecs.containsKey(c.id)) {
                    containerProxies.put(ctxKey, directSpecs.get(c.id));
                } else if (c.hasProxy()) {
                    containerProxies.put(ctxKey, buildFailClosedSpec());
                } else {
                    containerProxies.put(ctxKey, buildDirectSpec());
                }
            }
            if (!containerEnvs.has("veil_default")) {
                VeilContainerEnv.Profile defProfile = containerManager != null
                    ? containerManager.getProfileOrDefault(VeilContainerManager.DEFAULT_CONTAINER_ID)
                    : VeilContainerEnv.NATIVE;
                containerEnvs.put("veil_default", VeilContainerEnv.toGeckoEnvJson(mAppContext, defProfile, gpcEnabled));
            }

            final long syncSeq = mSyncSeqCounter.incrementAndGet();
            JSONObject payload = new JSONObject();
            payload.put("type", "syncRoutes");
            payload.put("syncSeq", syncSeq);
            payload.put("containerProxies", containerProxies);
            payload.put("containerEnvs", containerEnvs);
            payload.put("gpcEnabled", gpcEnabled);
            payload.put("contextAliases", contextAliases);

            mPendingSyncedIdsBySeq.put(syncSeq, syncedIds);
            mLastSyncPayload = payload;

            mMainHandler.post(() -> {
                WebExtension.Port port = mRouterPort;
                if (port != null) {
                    if (combinedOnSynced != null) {
                        Runnable timeout = () -> {
                            mPendingSyncedIdsBySeq.remove(syncSeq);
                            PendingSyncCallback removed = mPendingSyncCallbacks.remove(syncSeq);
                            if (removed != null) {
                                removed.callback.run();
                            }
                        };
                        mPendingSyncCallbacks.put(syncSeq, new PendingSyncCallback(combinedOnSynced, timeout));
                        mMainHandler.postDelayed(timeout, SYNC_ACK_TIMEOUT_MS);
                    }
                    try {
                        port.postMessage(payload);
                    } catch (Throwable t) {
                        mPendingSyncedIdsBySeq.remove(syncSeq);
                        PendingSyncCallback removed = mPendingSyncCallbacks.remove(syncSeq);
                        if (removed != null) {
                            mMainHandler.removeCallbacks(removed.timeoutTask);
                            removed.callback.run();
                        }
                    }
                } else {
                    mSyncedContainerIds.clear();
                    mSyncedContainerIds.addAll(syncedIds);
                    if (combinedOnSynced != null) {
                        whenRouterReady(combinedOnSynced);
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "syncProxyRoutesAsync failed", t);
            if (combinedOnSynced != null) {
                mMainHandler.post(combinedOnSynced);
            }
        }
    }

    public static JSONObject buildDirectSpec() {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "direct");
        } catch (Throwable ignored) {}
        return o;
    }

    public static JSONObject buildFailClosedSpec() {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "failClosed");
        } catch (Throwable ignored) {}
        return o;
    }

    private JSONObject resolveManualEndpointSpec(
        @NonNull String containerId,
        @NonNull VeilProxyTunnel.ProxyEndpoint ep,
        @NonNull Set<String> activeTunnelContainers
    ) throws Exception {
        if (ep.hasAuth()) {
            VeilProxyTunnel tunnel = acquireManualTunnel(containerId, ep);
            if (tunnel != null && tunnel.isOpen() && tunnel.getPort() > 0) {
                activeTunnelContainers.add(containerId);
                mContainerManualPorts.put(containerId, tunnel.getPort());
                return buildLocalHttpTunnelSpec(tunnel.getPort());
            }
        }
        return buildEndpointSpec(ep);
    }

    @Nullable
    private VeilProxyTunnel acquireManualTunnel(
        @NonNull String containerId,
        @NonNull VeilProxyTunnel.ProxyEndpoint ep
    ) {
        VeilProxyTunnel existing = mContainerManualTunnels.get(containerId);
        if (existing != null && existing.isOpen()
            && existing.getEndpoint() != null
            && ep.signature().equals(existing.getEndpoint().signature())) {
            return existing;
        }
        if (existing != null) {
            mContainerManualTunnels.remove(containerId, existing);
            try { existing.close(); } catch (Throwable ignored) {}
        }
        try {
            VeilProxyTunnel created = new VeilProxyTunnel(ep);
            mContainerManualTunnels.put(containerId, created);
            return created;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to start VeilProxyTunnel for container=" + containerId, t);
            return null;
        }
    }

    private void pruneInactiveManualTunnels(@NonNull Set<String> activeTunnelContainers) {
        for (Map.Entry<String, VeilProxyTunnel> entry : mContainerManualTunnels.entrySet()) {
            String cid = entry.getKey();
            if (!activeTunnelContainers.contains(cid)) {
                VeilProxyTunnel stale = mContainerManualTunnels.remove(cid);
                mContainerManualPorts.remove(cid);
                if (stale != null) {
                    try { stale.close(); } catch (Throwable ignored) {}
                }
            }
        }
        for (String cid : mContainerManualPorts.keySet()) {
            if (!activeTunnelContainers.contains(cid)) {
                mContainerManualPorts.remove(cid);
            }
        }
    }

    public static JSONObject buildLocalHttpTunnelSpec(int localPort) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "http");
            o.put("host", "127.0.0.1");
            o.put("port", localPort);
            o.put("proxyDNS", true);
        } catch (Throwable ignored) {}
        return o;
    }

    public static JSONObject buildEndpointSpec(@NonNull VeilProxyTunnel.ProxyEndpoint ep) throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", ep.isSocks5() ? "socks" : "http");
        o.put("host", ep.host);
        o.put("port", ep.port);
        o.put("proxyDNS", true);
        if (!ep.username.isEmpty()) o.put("username", ep.username);
        if (!ep.password.isEmpty()) o.put("password", ep.password);
        return o;
    }

    @NonNull
    public static String contextIdForContainer(@Nullable String containerId) {
        if (containerId == null || containerId.trim().isEmpty()) {
            return "veil_default";
        }
        String trimmed = containerId.trim();
        if (VeilContainerManager.DEFAULT_CONTAINER_ID.equalsIgnoreCase(trimmed)
            || "veil_default".equalsIgnoreCase(trimmed)) {
            return "veil_default";
        }
        if (trimmed.startsWith("veil_")) {
            return trimmed;
        }
        return "veil_" + trimmed;
    }

    // ------------------------------------------------------------------ Cookie Host Stats Cache

    private void updateCookieHostStatsCache(
        @NonNull String contextId,
        @Nullable String queriedDomain,
        @NonNull List<VeilCookieManager.CookieEntry> entries
    ) {
        ConcurrentHashMap<String, CookieHostStats> hostMap = mContainerActiveCookieHosts.get(contextId);
        if (hostMap == null) {
            hostMap = new ConcurrentHashMap<>();
            ConcurrentHashMap<String, CookieHostStats> prev =
                mContainerActiveCookieHosts.putIfAbsent(contextId, hostMap);
            if (prev != null) hostMap = prev;
        }

        Map<String, List<VeilCookieManager.CookieEntry>> grouped = new HashMap<>();
        for (VeilCookieManager.CookieEntry e : entries) {
            if (e == null || e.name.isEmpty()) continue;
            String reg = VeilCookieManager.extractRegistrableHost(e.domain);
            if (reg.isEmpty()) {
                reg = queriedDomain != null ? VeilCookieManager.extractRegistrableHost(queriedDomain) : "";
            }
            if (reg.isEmpty()) continue;
            List<VeilCookieManager.CookieEntry> list = grouped.get(reg);
            if (list == null) {
                list = new ArrayList<>();
                grouped.put(reg, list);
            }
            list.add(e);
        }

        long now = System.currentTimeMillis();
        if (queriedDomain != null && !queriedDomain.trim().isEmpty()) {
            String normQueried = VeilCookieManager.extractRegistrableHost(queriedDomain);
            if (!normQueried.isEmpty() && !grouped.containsKey(normQueried)) {
                hostMap.remove(normQueried);
            }
        } else {
            hostMap.clear();
        }

        for (Map.Entry<String, List<VeilCookieManager.CookieEntry>> g : grouped.entrySet()) {
            List<VeilCookieManager.CookieEntry> list = g.getValue();
            int total = list.size();
            int meaningful = 0;
            List<String> preview = new ArrayList<>();
            for (VeilCookieManager.CookieEntry e : list) {
                if (!VeilCookieManager.isAnonymousNoiseCookieName(e.name)) {
                    meaningful++;
                }
                if (preview.size() < 4) {
                    preview.add(e.name);
                }
            }
            hostMap.put(g.getKey(), new CookieHostStats(total, meaningful, preview, now));
        }
    }

    public boolean hasCachedMeaningfulCookies(@Nullable String containerId, @Nullable String registrableHost) {
        CookieHostStats stats = getCachedCookieStats(containerId, registrableHost);
        return stats != null && stats.meaningfulCount > 0;
    }

    @Nullable
    public CookieHostStats getCachedCookieStats(@Nullable String containerId, @Nullable String registrableHost) {
        if (registrableHost == null || registrableHost.trim().isEmpty()) return null;
        String ctxId = contextIdForContainer(containerId);
        String reg = VeilCookieManager.extractRegistrableHost(registrableHost);
        if (reg.isEmpty()) reg = registrableHost.trim().toLowerCase(Locale.ROOT);
        ConcurrentHashMap<String, CookieHostStats> hostMap = mContainerActiveCookieHosts.get(ctxId);
        if (hostMap == null) return null;
        return hostMap.get(reg);
    }

    public void clearCachedCookieHost(@Nullable String containerId, @Nullable String registrableHost) {
        if (registrableHost == null || registrableHost.trim().isEmpty()) return;
        String ctxId = contextIdForContainer(containerId);
        String reg = VeilCookieManager.extractRegistrableHost(registrableHost);
        if (reg.isEmpty()) reg = registrableHost.trim().toLowerCase(Locale.ROOT);
        ConcurrentHashMap<String, CookieHostStats> hostMap = mContainerActiveCookieHosts.get(ctxId);
        if (hostMap != null) {
            hostMap.remove(reg);
        }
    }

    public void clearCachedCookiesForContext(@Nullable String containerId) {
        String ctxId = contextIdForContainer(containerId);
        mContainerActiveCookieHosts.remove(ctxId);
    }

    public void clearAllCachedCookieStats() {
        mContainerActiveCookieHosts.clear();
    }

    public void refreshContainerCookieStatsAsync(
        @Nullable String containerId,
        @Nullable String domainOrUrl,
        @Nullable Runnable onUpdated
    ) {
        String reg = domainOrUrl != null ? VeilCookieManager.extractRegistrableHost(domainOrUrl) : "";
        exportCookiesAsync(containerId, reg, (ok, cookies, err) -> {
            if (onUpdated != null) {
                onUpdated.run();
            }
        });
    }

    // ------------------------------------------------------------------ Auto-Warm & Full-scope Cookie RPC

    public void warmContainerStoreAsync(@Nullable String containerId, @NonNull Runnable onWarmed) {
        final String ctxId = contextIdForContainer(containerId);
        if (mMappedContexts.contains(ctxId)) {
            mMainHandler.post(onWarmed);
            return;
        }
        whenRouterReady(() -> {
            if (mMappedContexts.contains(ctxId)) {
                onWarmed.run();
                return;
            }
            List<Runnable> existing = mWarmingWaiters.get(ctxId);
            if (existing != null) {
                existing.add(onWarmed);
                return;
            }
            List<Runnable> waiters = Collections.synchronizedList(new ArrayList<>());
            waiters.add(onWarmed);
            List<Runnable> race = mWarmingWaiters.putIfAbsent(ctxId, waiters);
            if (race != null) {
                race.add(onWarmed);
                return;
            }

            final GeckoSession warmSession = new GeckoSession(
                new GeckoSessionSettings.Builder()
                    .useTrackingProtection(true)
                    .contextId(ctxId)
                    .build()
            );
            final AtomicBoolean finished = new AtomicBoolean(false);
            final Runnable finishWarm = () -> {
                if (!finished.compareAndSet(false, true)) return;
                try {
                    if (warmSession.isOpen()) {
                        warmSession.close();
                    }
                } catch (Throwable ignored) {}
                notifyWarmingWaiters(ctxId);
            };
            mMainHandler.postDelayed(finishWarm, 1200L);
            openSessionForContext(warmSession, ctxId, () -> {
                try {
                    warmSession.loadUri("about:blank");
                } catch (Throwable ignored) {}
                mMainHandler.postDelayed(finishWarm, 220L);
            });
        });
    }

    public void exportCookiesAsync(
        @Nullable String containerId,
        @Nullable String domain,
        @NonNull CookieExportCallback cb
    ) {
        exportCookiesAsyncInternal(containerId, domain, cb, false);
    }

    private void exportCookiesAsyncInternal(
        @Nullable String containerId,
        @Nullable String domain,
        @NonNull CookieExportCallback cb,
        boolean retriedAfterWarm
    ) {
        final String ctxId = contextIdForContainer(containerId);
        whenRouterReady(() -> {
            WebExtension.Port port = mRouterPort;
            if (port == null) {
                cb.onComplete(false, Collections.emptyList(), "Proxy/Cookie bridge not ready");
                return;
            }
            String reqId = UUID.randomUUID().toString();
            String normDom = domain == null ? "" : domain.trim().toLowerCase(Locale.ROOT);
            CookieExportCallback wrappedCb = (ok, cookies, err) -> {
                if (!ok && !retriedAfterWarm && "COOKIE_STORE_UNMAPPED".equals(err)) {
                    mMappedContexts.remove(ctxId);
                    warmContainerStoreAsync(containerId, () -> exportCookiesAsyncInternal(containerId, domain, cb, true));
                    return;
                }
                cb.onComplete(ok, cookies, err);
            };
            Runnable timeout = () -> {
                PendingCookieReq r = mPendingCookieReqs.remove(reqId);
                if (r != null && r.exportCb != null) {
                    r.exportCb.onComplete(false, Collections.emptyList(), "Cookie export timeout");
                }
            };
            mPendingCookieReqs.put(reqId, new PendingCookieReq(wrappedCb, null, timeout, ctxId, normDom));
            mMainHandler.postDelayed(timeout, 8000);
            try {
                JSONObject msg = new JSONObject();
                msg.put("type", "cookies_export");
                msg.put("reqId", reqId);
                msg.put("contextId", ctxId);
                msg.put("domain", normDom);
                port.postMessage(msg);
            } catch (Throwable t) {
                mPendingCookieReqs.remove(reqId);
                mMainHandler.removeCallbacks(timeout);
                cb.onComplete(false, Collections.emptyList(), t.getMessage());
            }
        });
    }

    public void importCookiesAsync(
        @Nullable String containerId,
        @Nullable String fallbackUrl,
        @Nullable String fallbackDomain,
        @NonNull List<VeilCookieManager.CookieEntry> entries,
        @NonNull CookieOpCallback cb
    ) {
        importCookiesAsyncInternal(containerId, fallbackUrl, fallbackDomain, entries, cb, false);
    }

    private void importCookiesAsyncInternal(
        @Nullable String containerId,
        @Nullable String fallbackUrl,
        @Nullable String fallbackDomain,
        @NonNull List<VeilCookieManager.CookieEntry> entries,
        @NonNull CookieOpCallback cb,
        boolean retriedAfterWarm
    ) {
        final String ctxId = contextIdForContainer(containerId);
        final String resolvedDomain;
        if (fallbackDomain != null && !fallbackDomain.trim().isEmpty()) {
            resolvedDomain = fallbackDomain.trim();
        } else if (fallbackUrl != null && !fallbackUrl.trim().isEmpty()) {
            resolvedDomain = VeilCookieManager.extractRawHost(fallbackUrl);
        } else {
            String firstDom = "";
            for (VeilCookieManager.CookieEntry e : entries) {
                if (e != null && e.domain != null && !e.domain.trim().isEmpty()) {
                    firstDom = e.domain.trim();
                    while (firstDom.startsWith(".")) firstDom = firstDom.substring(1);
                    if (!firstDom.isEmpty()) break;
                }
            }
            resolvedDomain = firstDom;
        }
        whenRouterReady(() -> {
            WebExtension.Port port = mRouterPort;
            if (port == null) {
                cb.onComplete(false, 0, "Proxy/Cookie bridge not ready");
                return;
            }
            String reqId = UUID.randomUUID().toString();
            CookieOpCallback wrappedCb = (ok, count, err) -> {
                if (!ok && !retriedAfterWarm && "COOKIE_STORE_UNMAPPED".equals(err)) {
                    mMappedContexts.remove(ctxId);
                    warmContainerStoreAsync(containerId, () ->
                        importCookiesAsyncInternal(containerId, fallbackUrl, fallbackDomain, entries, cb, true)
                    );
                    return;
                }
                if (ok) {
                    String statsHost = !resolvedDomain.isEmpty() ? resolvedDomain : fallbackUrl;
                    refreshContainerCookieStatsAsync(containerId, statsHost, null);
                }
                cb.onComplete(ok, count, err);
            };
            Runnable timeout = () -> {
                PendingCookieReq r = mPendingCookieReqs.remove(reqId);
                if (r != null && r.opCb != null) {
                    r.opCb.onComplete(false, 0, "Cookie import timeout");
                }
            };
            mPendingCookieReqs.put(reqId, new PendingCookieReq(null, wrappedCb, timeout, ctxId, fallbackDomain));
            mMainHandler.postDelayed(timeout, 8000);
            try {
                JSONArray arr = new JSONArray();
                for (VeilCookieManager.CookieEntry e : entries) {
                    if (e == null || e.name.isEmpty()) continue;
                    arr.put(e.toJson(fallbackDomain, false));
                }
                JSONObject msg = new JSONObject();
                msg.put("type", "cookies_import");
                msg.put("reqId", reqId);
                msg.put("contextId", ctxId);
                msg.put("url", fallbackUrl == null ? "" : fallbackUrl);
                msg.put("domain", fallbackDomain == null ? "" : fallbackDomain);
                msg.put("cookies", arr);
                port.postMessage(msg);
            } catch (Throwable t) {
                mPendingCookieReqs.remove(reqId);
                mMainHandler.removeCallbacks(timeout);
                cb.onComplete(false, 0, t.getMessage());
            }
        });
    }

    public void clearCookiesAsync(
        @Nullable String containerId,
        @Nullable String domain,
        @NonNull CookieOpCallback cb
    ) {
        whenRouterReady(() -> {
            WebExtension.Port port = mRouterPort;
            if (port == null) {
                cb.onComplete(false, 0, "Proxy/Cookie bridge not ready");
                return;
            }
            String reqId = UUID.randomUUID().toString();
            String ctxId = contextIdForContainer(containerId);
            String normDom = domain == null ? "" : domain.trim().toLowerCase(Locale.ROOT);
            CookieOpCallback wrappedCb = (ok, count, err) -> {
                if (ok) {
                    if (normDom.isEmpty()) {
                        clearCachedCookiesForContext(containerId);
                    } else {
                        clearCachedCookieHost(containerId, normDom);
                    }
                }
                cb.onComplete(ok, count, err);
            };
            Runnable timeout = () -> {
                PendingCookieReq r = mPendingCookieReqs.remove(reqId);
                if (r != null && r.opCb != null) {
                    r.opCb.onComplete(false, 0, "Cookie clear timeout");
                }
            };
            mPendingCookieReqs.put(reqId, new PendingCookieReq(null, wrappedCb, timeout, ctxId, normDom));
            mMainHandler.postDelayed(timeout, 8000);
            try {
                JSONObject msg = new JSONObject();
                msg.put("type", "cookies_clear");
                msg.put("reqId", reqId);
                msg.put("contextId", ctxId);
                msg.put("domain", normDom);
                port.postMessage(msg);
            } catch (Throwable t) {
                mPendingCookieReqs.remove(reqId);
                mMainHandler.removeCallbacks(timeout);
                cb.onComplete(false, 0, t.getMessage());
            }
        });
    }

    @NonNull
    public List<VeilCookieManager.CookieEntry> exportCookiesSync(
        @Nullable String containerId,
        @Nullable String domain,
        long timeoutMs
    ) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.w(TAG, "exportCookiesSync called on MainLooper; returning empty list to avoid deadlock");
            return Collections.emptyList();
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<List<VeilCookieManager.CookieEntry>> ref =
            new AtomicReference<>(Collections.emptyList());
        exportCookiesAsync(containerId, domain, (ok, cookies, error) -> {
            if (ok && cookies != null) {
                ref.set(cookies);
            }
            latch.countDown();
        });
        try {
            latch.await(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ref.get();
    }

    public boolean importCookiesSync(
        @Nullable String containerId,
        @Nullable String fallbackUrl,
        @Nullable String fallbackDomain,
        @NonNull List<VeilCookieManager.CookieEntry> entries,
        long timeoutMs
    ) {
        if (entries.isEmpty()) return true;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.w(TAG, "importCookiesSync called on MainLooper; returning false to avoid deadlock");
            return false;
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean okRef = new AtomicBoolean(false);
        importCookiesAsync(containerId, fallbackUrl, fallbackDomain, entries, (ok, count, error) -> {
            okRef.set(ok);
            latch.countDown();
        });
        try {
            latch.await(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return okRef.get();
    }

    /**
     * Synchronously clears cookies for {@code containerId} (optionally filtered by {@code domain}).
     * @return removed cookie count ({@code >= 0}) on success, or {@code -1} on timeout/failure.
     */
    public int clearCookiesSync(
        @Nullable String containerId,
        @Nullable String domain,
        long timeoutMs
    ) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.w(TAG, "clearCookiesSync called on MainLooper; returning -1 to avoid deadlock");
            return -1;
        }
        CountDownLatch latch = new CountDownLatch(1);
        final int[] countRef = new int[] { -1 };
        clearCookiesAsync(containerId, domain, (ok, count, error) -> {
            if (ok) {
                countRef[0] = Math.max(0, count);
            }
            latch.countDown();
        });
        try {
            latch.await(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return countRef[0];
    }

    @NonNull
    public List<VeilCookieManager.CookieEntry> exportContainerCookies(
        @Nullable String containerId,
        @Nullable String domain,
        long timeoutMs
    ) {
        return exportCookiesSync(containerId, domain, timeoutMs);
    }

    public boolean importContainerCookies(
        @Nullable String containerId,
        @Nullable String fallbackUrl,
        @Nullable String fallbackDomain,
        @NonNull List<VeilCookieManager.CookieEntry> entries,
        long timeoutMs
    ) {
        return importCookiesSync(containerId, fallbackUrl, fallbackDomain, entries, timeoutMs);
    }

    public int clearContainerCookies(
        @Nullable String containerId,
        @Nullable String domain,
        long timeoutMs
    ) {
        return clearCookiesSync(containerId, domain, timeoutMs);
    }

    // ------------------------------------------------------------------ Gecko Automation RPC

    public void evaluateJsInGeckoTabAsync(
        @Nullable String containerId,
        @Nullable String url,
        boolean active,
        @NonNull String jsExpr
    ) {
        final String ctxId = contextIdForContainer(containerId);
        final String reqId = UUID.randomUUID().toString();
        whenRouterReady(() -> {
            WebExtension.Port port = mRouterPort;
            if (port == null) return;
            try {
                JSONObject msg = new JSONObject();
                msg.put("type", "evalInTab");
                msg.put("reqId", reqId);
                msg.put("contextId", ctxId);
                msg.put("url", url != null ? url : "");
                msg.put("active", active);
                msg.put("code", jsExpr);
                port.postMessage(msg);
            } catch (Throwable ignored) {}
        });
    }

    @Nullable
    private JSONObject sendAutomationRpcSync(@NonNull JSONObject payload, long timeoutMs, @NonNull String timeoutErrorCode) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            JSONObject err = new JSONObject();
            try {
                err.put("ok", false);
                err.put("error", "MAIN_LOOPER_UNSUPPORTED");
                err.put("message", "Gecko automation RPC cannot block on MainLooper");
            } catch (Throwable ignored) {}
            return err;
        }
        final long effTimeout = Math.max(300L, timeoutMs);
        final String reqId = UUID.randomUUID().toString();
        final PendingJsonRpc pending = new PendingJsonRpc();
        mPendingAutomationReqs.put(reqId, pending);
        try {
            payload.put("reqId", reqId);
            final AtomicBoolean sendFailed = new AtomicBoolean(false);
            final AtomicReference<String> failReason = new AtomicReference<>("");

            whenRouterReady(() -> {
                WebExtension.Port port = mRouterPort;
                if (port == null) {
                    sendFailed.set(true);
                    failReason.set("GECKO_JS_BRIDGE_UNAVAILABLE");
                    pending.latch.countDown();
                    return;
                }
                try {
                    port.postMessage(payload);
                } catch (Throwable t) {
                    sendFailed.set(true);
                    failReason.set("GECKO_JS_BRIDGE_UNAVAILABLE");
                    pending.latch.countDown();
                }
            });

            if (!pending.latch.await(effTimeout, TimeUnit.MILLISECONDS)) {
                JSONObject timeoutObj = new JSONObject();
                timeoutObj.put("ok", false);
                timeoutObj.put("error", mRouterPort == null ? "GECKO_JS_BRIDGE_UNAVAILABLE" : timeoutErrorCode);
                timeoutObj.put("message", mRouterPort == null
                    ? "Gecko automation router port not ready within timeout"
                    : "Timed out waiting for Gecko automation response (" + effTimeout + "ms)");
                return timeoutObj;
            }
            if (sendFailed.get()) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", failReason.get().isEmpty() ? "GECKO_JS_BRIDGE_UNAVAILABLE" : failReason.get());
                err.put("message", "Gecko router port unavailable");
                return err;
            }
            return pending.result.get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            JSONObject err = new JSONObject();
            try {
                err.put("ok", false);
                err.put("error", "INTERRUPTED");
                err.put("message", "Interrupted waiting for Gecko automation RPC");
            } catch (Throwable ignored) {}
            return err;
        } catch (Throwable t) {
            JSONObject err = new JSONObject();
            try {
                err.put("ok", false);
                err.put("error", "GECKO_EVAL_FAILED");
                err.put("message", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) {}
            return err;
        } finally {
            mPendingAutomationReqs.remove(reqId);
        }
    }

    @NonNull
    public String evaluateJsInGeckoTabSync(
        @Nullable String containerId,
        @Nullable String url,
        boolean active,
        @NonNull String jsExpr,
        long timeoutMs
    ) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return "{\"ok\":false,\"error\":\"MAIN_LOOPER_UNSUPPORTED\"}";
        }
        String ctxId = contextIdForContainer(containerId);
        JSONObject msg = new JSONObject();
        try {
            msg.put("type", "evalInTab");
            msg.put("contextId", ctxId);
            msg.put("url", url != null ? url : "");
            msg.put("active", active);
            msg.put("code", jsExpr);
            msg.put("timeoutMs", timeoutMs);
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"GECKO_EVAL_FAILED\"}";
        }
        JSONObject res = sendAutomationRpcSync(msg, timeoutMs, "GECKO_EVAL_TIMEOUT");
        if (res == null) {
            return "{\"ok\":false,\"error\":\"GECKO_EVAL_TIMEOUT\"}";
        }
        if (res.optBoolean("ok", false)) {
            return res.optString("rawResult", "");
        }
        JSONObject err = new JSONObject();
        try {
            err.put("ok", false);
            err.put("error", res.optString("error", "GECKO_EVAL_FAILED"));
            String m = res.optString("message", "");
            if (!m.isEmpty()) err.put("message", m);
        } catch (Throwable ignored) {}
        return err.toString();
    }

    @NonNull
    public JSONObject observeCrossOriginFramesSync(
        @Nullable String containerId,
        @Nullable String url,
        boolean active,
        long timeoutMs
    ) {
        String ctxId = contextIdForContainer(containerId);
        JSONObject msg = new JSONObject();
        try {
            msg.put("type", "observeCrossFrames");
            msg.put("contextId", ctxId);
            msg.put("url", url != null ? url : "");
            msg.put("active", active);
        } catch (Throwable t) {
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", "OBSERVE_CROSS_FRAMES_FAILED"); } catch (Throwable ignored) {}
            return err;
        }
        JSONObject res = sendAutomationRpcSync(msg, timeoutMs, "GECKO_EVAL_TIMEOUT");
        if (res == null) {
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", "GECKO_EVAL_TIMEOUT"); } catch (Throwable ignored) {}
            return err;
        }
        return res;
    }

    @NonNull
    public JSONObject actInCrossOriginFrameSync(
        @Nullable String containerId,
        @Nullable String url,
        boolean active,
        int frameId,
        @NonNull JSONObject actionPayload,
        long timeoutMs
    ) {
        String ctxId = contextIdForContainer(containerId);
        JSONObject msg = new JSONObject();
        try {
            java.util.Iterator<String> keys = actionPayload.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                msg.put(k, actionPayload.opt(k));
            }
            msg.put("type", "actInFrame");
            msg.put("contextId", ctxId);
            msg.put("url", url != null ? url : "");
            msg.put("active", active);
            msg.put("frameId", frameId);
        } catch (Throwable t) {
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", "FRAME_ACT_FAILED"); } catch (Throwable ignored) {}
            return err;
        }
        JSONObject res = sendAutomationRpcSync(msg, timeoutMs, "GECKO_EVAL_TIMEOUT");
        if (res == null) {
            JSONObject err = new JSONObject();
            try { err.put("ok", false); err.put("error", "GECKO_EVAL_TIMEOUT"); } catch (Throwable ignored) {}
            return err;
        }
        if (res.optBoolean("ok", false) && res.optJSONObject("result") != null) {
            return res.optJSONObject("result");
        }
        return res;
    }
}
