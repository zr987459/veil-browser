package com.acid.browser;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Process-global WebView Proxy Manager for Veil Browser Phase 3A.
 *
 * <p>Because {@link ProxyController} applies process-wide across all WebViews, this manager ensures:
 * <ul>
 *   <li>Only one active upstream proxy (or direct connection) is active at a time;</li>
 *   <li>During switches, mismatched tabs are paused via {@code webView.onPause()} (never {@code WebView.pauseTimers()});</li>
 *   <li>Each switch starts a fresh loopback {@link VeilProxyTunnel} on a new random port before calling
 *       {@link ProxyController#setProxyOverride}, closing old tunnels asynchronously after completion;</li>
 *   <li>Loopback rules ({@code 127.0.0.1}, {@code localhost}, {@code ::1}, {@code <local>}) are strictly
 *       bypassed so {@link HttpControlServer} (port {@value HttpControlServer#DEFAULT_PORT}) stays untouched;</li>
 *   <li>{@link #testProxyAsync(String, TestCallback)} probes connectivity via an isolated temporary tunnel
 *       with a 6s timeout without disturbing the active browser proxy.</li>
 * </ul>
 */
@SuppressLint("RequiresFeature")
public final class VeilProxyManager {

    private static final String TAG = "VeilProxyMgr";
    public static final int TEST_TIMEOUT_MS = 6_000;
    public static final String DIRECT_SIGNATURE = "DIRECT";

    public static final class TestResult {
        public final boolean ok;
        public final int statusCode;
        public final long latencyMs;
        public final String exitIp;
        public final String country;
        public final String probeUrl;
        public final String error;

        public TestResult(
            boolean ok,
            int statusCode,
            long latencyMs,
            String exitIp,
            String country,
            String probeUrl,
            String error
        ) {
            this.ok = ok;
            this.statusCode = statusCode;
            this.latencyMs = latencyMs;
            this.exitIp = exitIp == null ? "" : exitIp;
            this.country = country == null ? "" : country;
            this.probeUrl = probeUrl == null ? "" : probeUrl;
            this.error = error == null ? "" : error;
        }
    }

    public interface TestCallback {
        void onResult(TestResult result);
    }

    private static final class PendingCallback {
        final Runnable target;
        final AtomicBoolean ran = new AtomicBoolean(false);

        PendingCallback(Runnable target) {
            this.target = target;
        }

        void runOnce() {
            if (target != null && ran.compareAndSet(false, true)) {
                try {
                    target.run();
                } catch (Throwable ignored) {}
            }
        }
    }

    private final Context mAppContext;
    private final Handler mMainHandler;
    private final Executor mMainExecutor;
    private final ExecutorService mBgExecutor;
    private final ExecutorService mTestExecutor;
    private final Runnable mOnStateChanged;
    private final boolean mProxySupported;

    private final Object mPendingLock = new Object();
    private final List<PendingCallback> mPendingCallbacks = new ArrayList<PendingCallback>();
    private volatile boolean mShutDown = false;
    private volatile boolean mGeckoBypassMode = false;
    private volatile VeilProxySubscriptionManager mSubManager = null;
    private volatile VeilMihomoEngine mMihomoEngine = null;
    private volatile String mActiveContainerId = VeilContainerManager.DEFAULT_CONTAINER_ID;
    private volatile String mActiveLabel = VeilContainerManager.DEFAULT_CONTAINER_LABEL;
    private volatile String mActiveSignature = DIRECT_SIGNATURE;
    private volatile String mActiveMaskedDisplay = "";
    private volatile int mActiveLocalPort = 0;
    private volatile boolean mSwitching = false;
    private volatile String mLastError = "";
    private volatile VeilProxyTunnel mActiveTunnel;
    private long mSwitchGen = 0L;

    public VeilProxyManager(Context context, Runnable onStateChanged) {
        mAppContext = context != null ? context.getApplicationContext() : null;
        mOnStateChanged = onStateChanged;

        Handler h = null;
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) {
                h = new Handler(looper);
            }
        } catch (Throwable ignored) {}
        mMainHandler = h;

        mMainExecutor = new Executor() {
            @Override
            public void execute(Runnable command) {
                if (command == null) return;
                if (mMainHandler == null) {
                    command.run();
                    return;
                }
                try {
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        command.run();
                    } else {
                        mMainHandler.post(command);
                    }
                } catch (Throwable ignored) {
                    command.run();
                }
            }
        };

        mBgExecutor = Executors.newCachedThreadPool(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "veil-proxy-mgr");
                t.setDaemon(true);
                return t;
            }
        });

        mTestExecutor = Executors.newCachedThreadPool(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "veil-proxy-test");
                t.setDaemon(true);
                return t;
            }
        });

        boolean supported = false;
        try {
            supported = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE);
        } catch (Throwable ignored) {}
        mProxySupported = supported;
    }

    public void setSubscriptionRuntime(
        VeilProxySubscriptionManager subManager,
        VeilMihomoEngine mihomoEngine
    ) {
        mSubManager = subManager;
        mMihomoEngine = mihomoEngine;
    }

    public boolean isProxySupported() {
        return mProxySupported;
    }

    public boolean hasDedicatedTestExecutor() {
        return mTestExecutor != null && mTestExecutor != mBgExecutor && !mTestExecutor.isShutdown();
    }

    public boolean isSwitching() {
        return mSwitching;
    }

    public boolean isDirect() {
        return DIRECT_SIGNATURE.equals(mActiveSignature);
    }

    public int getActiveLocalPort() {
        return mActiveLocalPort;
    }

    public String getActiveContainerId() {
        return mActiveContainerId;
    }

    public String getActiveLabel() {
        return mActiveLabel;
    }

    public String getActiveSignature() {
        return mActiveSignature;
    }

    public String getActiveMaskedDisplay() {
        return mActiveMaskedDisplay;
    }

    public String getLastError() {
        return mLastError;
    }

    public boolean matchesActiveSignature(String proxyUrl) {
        if (mSwitching) return false;
        return mActiveSignature.equals(resolveSignature(proxyUrl));
    }

    public String resolveSignature(String proxyUrl) {
        if (VeilProxySubscriptionManager.isVeilNodeUri(proxyUrl)) {
            String nodeId = VeilProxySubscriptionManager.extractNodeId(proxyUrl);
            VeilProxySubscriptionManager sm = mSubManager;
            VeilProxySubscriptionManager.ProxyNode node = sm != null ? sm.getNode(nodeId) : null;
            if (node == null) return DIRECT_SIGNATURE;
            if (node.isDirectTunnelSupported()) return "VEIL_NODE:" + node.id;
            return "VEIL_NODE:" + node.id + ":"
                + (node.clashYamlBlock != null ? node.clashYamlBlock.hashCode() : 0);
        }
        return signatureForUrl(proxyUrl);
    }

    public static String signatureForUrl(String proxyUrl) {
        if (VeilProxySubscriptionManager.isVeilNodeUri(proxyUrl)) {
            return "VEIL_NODE:" + VeilProxySubscriptionManager.extractNodeId(proxyUrl);
        }
        VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(proxyUrl);
        return ep != null ? ep.signature() : DIRECT_SIGNATURE;
    }

    public static ProxyConfig buildWebViewProxyConfig(int localPort) {
        return new ProxyConfig.Builder()
            .addProxyRule("http://127.0.0.1:" + localPort)
            .addBypassRule("127.0.0.1")
            .addBypassRule("localhost")
            .addBypassRule("::1")
            .addBypassRule("<local>")
            .build();
    }

    public void setGeckoBypassMode(boolean enabled) {
        mGeckoBypassMode = enabled;
        if (enabled) {
            mSwitching = false;
            VeilProxyTunnel t = mActiveTunnel;
            mActiveTunnel = null;
            if (t != null) t.close();
            VeilMihomoEngine eng = mMihomoEngine;
            if (eng != null) eng.stopActive();
        }
    }

    public boolean isGeckoBypassMode() {
        return mGeckoBypassMode;
    }

    /**
     * Updates active container proxy metadata in Gecko mode without invoking legacy WebView
     * ProxyController overrides, 503 tab freezes, or single-instance Mihomo processes.
     */
    public void syncMetadataForGeckoContainer(
        VeilContainerManager.Container container,
        Collection<BrowserController.TabSession> tabs,
        int geckoLocalPort
    ) {
        final String cId = container != null ? container.id : VeilContainerManager.DEFAULT_CONTAINER_ID;
        final String cLabel = container != null ? container.label : VeilContainerManager.DEFAULT_CONTAINER_LABEL;
        final String rawProxy = container != null ? container.proxyUrl : "";
        final boolean isNodeUri = VeilProxySubscriptionManager.isVeilNodeUri(rawProxy);
        String targetSig = DIRECT_SIGNATURE;
        String targetMasked = "";
        String err = "";

        if (isNodeUri) {
            String nodeId = VeilProxySubscriptionManager.extractNodeId(rawProxy);
            VeilProxySubscriptionManager sm = mSubManager;
            VeilProxySubscriptionManager.ProxyNode resolvedNode = sm != null ? sm.getNode(nodeId) : null;
            if (resolvedNode == null) {
                err = "订阅节点不存在";
            } else {
                targetSig = "VEIL_NODE:" + resolvedNode.id;
                targetMasked = resolvedNode.toFriendlyDisplay();
            }
        } else {
            VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(rawProxy);
            if (ep != null) {
                targetSig = ep.signature();
                targetMasked = ep.toMaskedDisplay();
            } else if (rawProxy != null && !rawProxy.trim().isEmpty() && !"direct".equalsIgnoreCase(rawProxy.trim())) {
                err = "代理地址格式无效";
            }
        }

        if (tabs != null) {
            for (BrowserController.TabSession t : tabs) {
                if (t != null && t.proxyFrozen) {
                    t.proxyFrozen = false;
                }
            }
        }
        mSwitching = false;
        mActiveContainerId = cId;
        mActiveLabel = cLabel;
        mActiveSignature = targetSig;
        mActiveMaskedDisplay = targetMasked;
        mActiveLocalPort = geckoLocalPort > 0 ? geckoLocalPort : 0;
        mLastError = err;
        notifyChanged();
    }

    /**
     * Applies the active container's proxy (or clears back to direct) across the process WebView
     * {@link ProxyController}. Safe to call from main thread; invokes {@code onReady} once complete.
     */
    public void applyForContainer(
        VeilContainerManager.Container container,
        VeilContainerManager containerManager,
        Collection<BrowserController.TabSession> tabs,
        Runnable onReady
    ) {
        final PendingCallback cb = onReady != null ? new PendingCallback(onReady) : null;
        if (mShutDown) {
            mLastError = "代理管理器已关闭";
            if (cb != null) mMainExecutor.execute(cb::runOnce);
            return;
        }
        if (mGeckoBypassMode) {
            syncMetadataForGeckoContainer(container, tabs, mActiveLocalPort);
            if (cb != null) mMainExecutor.execute(cb::runOnce);
            return;
        }

        final String cId = container != null ? container.id : VeilContainerManager.DEFAULT_CONTAINER_ID;
        final String cLabel = container != null ? container.label : VeilContainerManager.DEFAULT_CONTAINER_LABEL;
        final String rawProxy = container != null ? container.proxyUrl : "";
        final boolean isNodeUri = VeilProxySubscriptionManager.isVeilNodeUri(rawProxy);
        final VeilProxySubscriptionManager.ProxyNode resolvedNode;
        final VeilProxyTunnel.ProxyEndpoint endpoint;
        final boolean wantMihomo;
        final boolean wantProxy;
        final boolean invalidNonEmptyProxy;
        final String targetSig;
        final String targetMasked;

        if (isNodeUri) {
            String nodeId = VeilProxySubscriptionManager.extractNodeId(rawProxy);
            VeilProxySubscriptionManager sm = mSubManager;
            resolvedNode = sm != null ? sm.getNode(nodeId) : null;
            if (resolvedNode == null) {
                endpoint = null;
                wantMihomo = false;
                wantProxy = false;
                invalidNonEmptyProxy = true;
                targetSig = DIRECT_SIGNATURE;
                targetMasked = "";
            } else if (resolvedNode.isDirectTunnelSupported()) {
                endpoint = VeilProxyTunnel.ProxyEndpoint.parse(resolvedNode.rawProxyUrl);
                wantMihomo = false;
                wantProxy = endpoint != null;
                invalidNonEmptyProxy = !wantProxy;
                targetSig = wantProxy ? ("VEIL_NODE:" + resolvedNode.id) : DIRECT_SIGNATURE;
                targetMasked = wantProxy ? resolvedNode.toFriendlyDisplay() : "";
            } else {
                endpoint = null;
                wantMihomo = true;
                wantProxy = true;
                invalidNonEmptyProxy = false;
                targetSig = "VEIL_NODE:" + resolvedNode.id + ":"
                    + (resolvedNode.clashYamlBlock != null ? resolvedNode.clashYamlBlock.hashCode() : 0);
                targetMasked = resolvedNode.toFriendlyDisplay();
            }
        } else {
            resolvedNode = null;
            endpoint = VeilProxyTunnel.ProxyEndpoint.parse(rawProxy);
            wantMihomo = false;
            wantProxy = endpoint != null;
            invalidNonEmptyProxy = !wantProxy && rawProxy != null
                && !rawProxy.trim().isEmpty()
                && !"direct".equalsIgnoreCase(rawProxy.trim());
            targetSig = wantProxy ? endpoint.signature() : DIRECT_SIGNATURE;
            targetMasked = wantProxy ? endpoint.toMaskedDisplay() : "";
        }

        VeilProxyTunnel curTunnel = mActiveTunnel;
        VeilMihomoEngine mihomo = mMihomoEngine;
        boolean currentBackendAlive = !wantProxy
            || (wantMihomo
                ? (mihomo != null && mihomo.isActiveRunning()
                    && mActiveLocalPort > 0 && mActiveLocalPort == mihomo.getActivePort())
                : (curTunnel != null && curTunnel.isOpen() && mActiveLocalPort > 0));
        if (!mSwitching && targetSig.equals(mActiveSignature) && currentBackendAlive) {
            mActiveContainerId = cId;
            mActiveLabel = cLabel;
            mActiveMaskedDisplay = targetMasked;
            mLastError = invalidNonEmptyProxy
                ? (isNodeUri ? "订阅节点不存在，已回退直连" : "代理地址格式无效，已回退直连")
                : "";
            syncTabsFreezeState(tabs, containerManager);
            notifyChanged();
            if (cb != null) mMainExecutor.execute(cb::runOnce);
            return;
        }

        final long gen;
        final List<PendingCallback> superseded;
        synchronized (mPendingLock) {
            if (mShutDown) {
                mLastError = "代理管理器已关闭";
                if (cb != null) mMainExecutor.execute(cb::runOnce);
                return;
            }
            superseded = mPendingCallbacks.isEmpty() ? null : new ArrayList<PendingCallback>(mPendingCallbacks);
            mPendingCallbacks.clear();
            gen = ++mSwitchGen;
            mSwitching = true;
            mLastError = invalidNonEmptyProxy
                ? (isNodeUri ? "订阅节点不存在，已回退直连" : "代理地址格式无效，已回退直连")
                : "";
            if (cb != null) mPendingCallbacks.add(cb);
        }
        if (superseded != null) {
            for (final PendingCallback oldCb : superseded) {
                postMain(new Runnable() {
                    @Override
                    public void run() {
                        oldCb.runOnce();
                    }
                });
            }
        }

        freezeAllTabs(tabs);
        notifyChanged();

        if (wantProxy) {
            if (!mProxySupported) {
                if (!mShutDown && gen == mSwitchGen) {
                    mSwitching = false;
                    mLastError = "当前 WebView 不支持 PROXY_OVERRIDE";
                    syncTabsFreezeState(tabs, containerManager);
                    notifyChanged();
                }
                finishCallback(cb);
                return;
            }
            try {
                mBgExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        final VeilProxyTunnel newTunnel;
                        final int targetLocalPort;
                        try {
                            if (wantMihomo) {
                                VeilMihomoEngine engine = mMihomoEngine;
                                if (engine == null) {
                                    throw new IOException("Mihomo 引擎未初始化");
                                }
                                targetLocalPort = engine.startOrUpdateActive(resolvedNode);
                                newTunnel = null;
                            } else {
                                stopMihomoQuietly();
                                newTunnel = new VeilProxyTunnel(endpoint);
                                targetLocalPort = newTunnel.getPort();
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "Failed to start local proxy backend", t);
                            postMain(new Runnable() {
                                @Override
                                public void run() {
                                    if (!mShutDown && gen == mSwitchGen) {
                                        mSwitching = false;
                                        mLastError = (wantMihomo ? "启动 Mihomo 节点失败: " : "启动本地代理隧道失败: ")
                                            + describeThrowable(t);
                                        syncTabsFreezeState(tabs, containerManager);
                                        notifyChanged();
                                    }
                                    finishCallback(cb);
                                }
                            });
                            return;
                        }
                        postMain(new Runnable() {
                            @Override
                            public void run() {
                                if (mShutDown || gen != mSwitchGen) {
                                    closeTunnelBg(newTunnel);
                                    finishCallback(cb);
                                    return;
                                }
                                try {
                                    ProxyConfig cfg = buildWebViewProxyConfig(targetLocalPort);
                                    ProxyController.getInstance().setProxyOverride(cfg, mMainExecutor, new Runnable() {
                                        @Override
                                        public void run() {
                                            if (mShutDown || gen != mSwitchGen) {
                                                closeTunnelBg(newTunnel);
                                                finishCallback(cb);
                                                return;
                                            }
                                            VeilProxyTunnel oldTunnel = mActiveTunnel;
                                            mActiveTunnel = newTunnel;
                                            mActiveContainerId = cId;
                                            mActiveLabel = cLabel;
                                            mActiveSignature = targetSig;
                                            mActiveMaskedDisplay = targetMasked;
                                            mActiveLocalPort = targetLocalPort;
                                            mSwitching = false;
                                            mLastError = "";
                                            if (oldTunnel != null && oldTunnel != newTunnel) {
                                                closeTunnelBg(oldTunnel);
                                            }
                                            syncTabsFreezeState(tabs, containerManager);
                                            notifyChanged();
                                            finishCallback(cb);
                                        }
                                    });
                                } catch (Throwable t) {
                                    Log.w(TAG, "setProxyOverride failed", t);
                                    closeTunnelBg(newTunnel);
                                    if (!mShutDown && gen == mSwitchGen) {
                                        mSwitching = false;
                                        mLastError = "应用 WebView 代理失败: " + describeThrowable(t);
                                        syncTabsFreezeState(tabs, containerManager);
                                        notifyChanged();
                                    }
                                    finishCallback(cb);
                                }
                            }
                        });
                    }
                });
            } catch (RejectedExecutionException rex) {
                if (!mShutDown && gen == mSwitchGen) {
                    mSwitching = false;
                    mLastError = "代理管理器已关闭";
                    syncTabsFreezeState(tabs, containerManager);
                    notifyChanged();
                }
                finishCallback(cb);
            }
        } else {
            if (!mProxySupported) {
                if (!mShutDown && gen == mSwitchGen) {
                    VeilProxyTunnel oldTunnel = mActiveTunnel;
                    mActiveTunnel = null;
                    mActiveContainerId = cId;
                    mActiveLabel = cLabel;
                    mActiveSignature = DIRECT_SIGNATURE;
                    mActiveMaskedDisplay = "";
                    mActiveLocalPort = 0;
                    mSwitching = false;
                    if (oldTunnel != null) closeTunnelBg(oldTunnel);
                    stopMihomoBg();
                    syncTabsFreezeState(tabs, containerManager);
                    notifyChanged();
                }
                finishCallback(cb);
                return;
            }
            try {
                ProxyController.getInstance().clearProxyOverride(mMainExecutor, new Runnable() {
                    @Override
                    public void run() {
                        if (mShutDown || gen != mSwitchGen) {
                            finishCallback(cb);
                            return;
                        }
                        VeilProxyTunnel oldTunnel = mActiveTunnel;
                        mActiveTunnel = null;
                        mActiveContainerId = cId;
                        mActiveLabel = cLabel;
                        mActiveSignature = DIRECT_SIGNATURE;
                        mActiveMaskedDisplay = "";
                        mActiveLocalPort = 0;
                        mSwitching = false;
                        if (oldTunnel != null) closeTunnelBg(oldTunnel);
                        stopMihomoBg();
                        syncTabsFreezeState(tabs, containerManager);
                        notifyChanged();
                        finishCallback(cb);
                    }
                });
            } catch (Throwable t) {
                Log.w(TAG, "clearProxyOverride failed", t);
                if (!mShutDown && gen == mSwitchGen) {
                    VeilProxyTunnel oldTunnel = mActiveTunnel;
                    mActiveTunnel = null;
                    mActiveContainerId = cId;
                    mActiveLabel = cLabel;
                    mActiveSignature = DIRECT_SIGNATURE;
                    mActiveMaskedDisplay = "";
                    mActiveLocalPort = 0;
                    mSwitching = false;
                    if (oldTunnel != null) closeTunnelBg(oldTunnel);
                    stopMihomoBg();
                    syncTabsFreezeState(tabs, containerManager);
                    notifyChanged();
                }
                finishCallback(cb);
            }
        }
    }

    /**
     * Tests an upstream proxy URL asynchronously via a temporary isolated {@link VeilProxyTunnel}
     * with a {@value #TEST_TIMEOUT_MS}ms timeout, without touching the global {@link ProxyController}.
     */
    public void testProxyAsync(final String proxyUrl, final TestCallback callback) {
        if (callback == null) return;
        if (VeilProxySubscriptionManager.isVeilNodeUri(proxyUrl)) {
            final String nodeId = VeilProxySubscriptionManager.extractNodeId(proxyUrl);
            final VeilProxySubscriptionManager sm = mSubManager;
            final VeilProxySubscriptionManager.ProxyNode node = sm != null ? sm.getNode(nodeId) : null;
            if (node == null) {
                postMain(new Runnable() {
                    @Override
                    public void run() {
                        callback.onResult(new TestResult(false, 0, 0L, "", "", "", "订阅节点不存在"));
                    }
                });
                return;
            }
            try {
                mTestExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        final TestResult result = VeilNodeProbeManager.probeNodeAsProxyTestSync(
                            node, mMihomoEngine, mAppContext
                        );
                        if (sm != null) {
                            sm.updateSingleNodeProbeResultDeferred(node);
                        }
                        postMain(new Runnable() {
                            @Override
                            public void run() {
                                callback.onResult(result);
                            }
                        });
                    }
                });
            } catch (RejectedExecutionException rex) {
                postMain(new Runnable() {
                    @Override
                    public void run() {
                        callback.onResult(new TestResult(false, 0, 0L, "", "", "", "代理管理器已关闭"));
                    }
                });
            }
            return;
        }
        final VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(proxyUrl);
        if (ep == null) {
            postMain(new Runnable() {
                @Override
                public void run() {
                    callback.onResult(new TestResult(false, 0, 0L, "", "", "", "代理地址无效（支持 http:// 或 socks5://）"));
                }
            });
            return;
        }
        try {
            mTestExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    TestResult rawRes = runProxyProbeSync(ep);
                    if (!rawRes.ok && VeilNodeProbeManager.isSystemVpnActive(mAppContext)) {
                        rawRes = new TestResult(
                            false,
                            rawRes.statusCode,
                            rawRes.latencyMs,
                            rawRes.exitIp,
                            rawRes.country,
                            rawRes.probeUrl,
                            rawRes.error + VeilNodeProbeManager.SYSTEM_VPN_HINT
                        );
                    }
                    final TestResult result = rawRes;
                    postMain(new Runnable() {
                        @Override
                        public void run() {
                            callback.onResult(result);
                        }
                    });
                }
            });
        } catch (RejectedExecutionException rex) {
            postMain(new Runnable() {
                @Override
                public void run() {
                    callback.onResult(new TestResult(false, 0, 0L, "", "", "", "代理管理器已关闭"));
                }
            });
        }
    }

    /** Runs a synchronous 6s proxy connectivity &amp; exit-IP probe through a temporary tunnel. */
    public static TestResult runProxyProbeSync(VeilProxyTunnel.ProxyEndpoint ep) {
        if (ep == null) {
            return new TestResult(false, 0, 0L, "", "", "", "代理地址无效");
        }
        long t0 = System.currentTimeMillis();
        VeilProxyTunnel tmp = null;
        try {
            tmp = new VeilProxyTunnel(ep);
            Proxy localProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", tmp.getPort()));
            String[] probeUrls = new String[] {
                "https://api.ipify.org?format=json",
                "https://ipwho.is/",
                "https://cp.cloudflare.com/generate_204"
            };
            int lastStatus = 0;
            String lastUrl = probeUrls[0];
            Throwable lastErr = null;
            for (String u : probeUrls) {
                lastUrl = u;
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(u).openConnection(localProxy);
                    conn.setConnectTimeout(TEST_TIMEOUT_MS);
                    conn.setReadTimeout(TEST_TIMEOUT_MS);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestMethod("GET");
                    conn.setRequestProperty("Accept", "application/json,text/plain,*/*");
                    lastStatus = conn.getResponseCode();
                    String body = readSmallBody(lastStatus >= 400 ? conn.getErrorStream() : conn.getInputStream());
                    if (lastStatus >= 200 && lastStatus < 400) {
                        String exitIp = "";
                        String country = "";
                        if (!body.isEmpty() && body.trim().startsWith("{")) {
                            try {
                                JSONObject json = new JSONObject(body);
                                exitIp = json.optString("ip", "").trim();
                                country = json.optString("country_code", "").trim();
                                if (country.isEmpty()) {
                                    country = json.optString("country", "").trim();
                                }
                            } catch (Throwable ignored) {}
                        }
                        long ms = System.currentTimeMillis() - t0;
                        return new TestResult(true, lastStatus, ms, exitIp, country, u, "");
                    }
                    lastErr = new IOException("HTTP " + lastStatus);
                } catch (Throwable t) {
                    lastErr = t;
                } finally {
                    if (conn != null) {
                        try { conn.disconnect(); } catch (Throwable ignored) {}
                    }
                }
            }
            long ms = System.currentTimeMillis() - t0;
            return new TestResult(false, lastStatus, ms, "", "", lastUrl, describeThrowable(lastErr));
        } catch (Throwable t) {
            long ms = System.currentTimeMillis() - t0;
            return new TestResult(false, 0, ms, "", "", "", describeThrowable(t));
        } finally {
            if (tmp != null) {
                tmp.close();
            }
        }
    }

    private static String readSmallBody(InputStream in) {
        if (in == null) return "";
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(512);
            byte[] buf = new byte[512];
            int total = 0;
            int n;
            while (total < 16 * 1024 && (n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                total += n;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private void freezeAllTabs(Collection<BrowserController.TabSession> tabs) {
        if (tabs == null) return;
        for (BrowserController.TabSession t : new ArrayList<BrowserController.TabSession>(tabs)) {
            if (t == null || t.webView == null) continue;
            if (!t.proxyFrozen) {
                t.proxyFrozen = true;
                try { t.webView.onPause(); } catch (Throwable ignored) {}
            }
        }
    }

    private void syncTabsFreezeState(
        Collection<BrowserController.TabSession> tabs,
        VeilContainerManager containerManager
    ) {
        if (tabs == null) return;
        for (BrowserController.TabSession t : new ArrayList<BrowserController.TabSession>(tabs)) {
            if (t == null || t.webView == null) continue;
            String tabProxy = "";
            if (containerManager != null) {
                VeilContainerManager.Container c = containerManager.resolveContainer(t.containerId);
                if (c != null) tabProxy = c.proxyUrl;
            }
            boolean match = matchesActiveSignature(tabProxy);
            if (match) {
                if (t.proxyFrozen) {
                    t.proxyFrozen = false;
                    try { t.webView.onResume(); } catch (Throwable ignored) {}
                }
            } else {
                if (!t.proxyFrozen) {
                    t.proxyFrozen = true;
                    try { t.webView.onPause(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private void finishCallback(final PendingCallback cb) {
        if (cb == null) return;
        synchronized (mPendingLock) {
            mPendingCallbacks.remove(cb);
        }
        mMainExecutor.execute(new Runnable() {
            @Override
            public void run() {
                cb.runOnce();
            }
        });
    }

    private void postMain(Runnable r) {
        if (r == null) return;
        if (mMainHandler == null) {
            r.run();
            return;
        }
        try {
            mMainHandler.post(r);
        } catch (Throwable ignored) {
            r.run();
        }
    }

    private void stopMihomoQuietly() {
        VeilMihomoEngine eng = mMihomoEngine;
        if (eng != null) {
            try { eng.stopActive(); } catch (Throwable ignored) {}
        }
    }

    private void stopMihomoBg() {
        final VeilMihomoEngine eng = mMihomoEngine;
        if (eng == null) return;
        try {
            mBgExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try { eng.stopActive(); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {
            try { eng.stopActive(); } catch (Throwable ignored2) {}
        }
    }

    private void closeTunnelBg(final VeilProxyTunnel t) {
        if (t == null) return;
        try {
            mBgExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    t.close();
                }
            });
        } catch (Throwable ignored) {
            try { t.close(); } catch (Throwable ignored2) {}
        }
    }

    private void notifyChanged() {
        if (mOnStateChanged != null) {
            try { mOnStateChanged.run(); } catch (Throwable ignored) {}
        }
    }

    private static String describeThrowable(Throwable t) {
        if (t == null) return "unknown error";
        String msg = t.getMessage();
        return (msg == null || msg.trim().isEmpty()) ? t.getClass().getSimpleName() : msg.trim();
    }

    public void shutdown() {
        final List<PendingCallback> toDrain;
        synchronized (mPendingLock) {
            mShutDown = true;
            mSwitchGen++;
            mSwitching = false;
            toDrain = mPendingCallbacks.isEmpty() ? null : new ArrayList<PendingCallback>(mPendingCallbacks);
            mPendingCallbacks.clear();
        }
        final VeilProxyTunnel t = mActiveTunnel;
        mActiveTunnel = null;
        mActiveContainerId = VeilContainerManager.DEFAULT_CONTAINER_ID;
        mActiveLabel = VeilContainerManager.DEFAULT_CONTAINER_LABEL;
        mActiveLocalPort = 0;
        mActiveSignature = DIRECT_SIGNATURE;
        mActiveMaskedDisplay = "";
        mLastError = "";

        if (toDrain != null) {
            for (final PendingCallback cb : toDrain) {
                postMain(new Runnable() {
                    @Override
                    public void run() {
                        cb.runOnce();
                    }
                });
            }
        }

        final AtomicBoolean finalized = new AtomicBoolean(false);
        final Runnable[] timeoutRef = new Runnable[1];
        final Runnable finalizeResources = new Runnable() {
            @Override
            public void run() {
                if (!finalized.compareAndSet(false, true)) return;
                if (timeoutRef[0] != null && mMainHandler != null) {
                    try { mMainHandler.removeCallbacks(timeoutRef[0]); } catch (Throwable ignored) {}
                }
                if (t != null) {
                    closeTunnelBg(t);
                }
                VeilMihomoEngine eng = mMihomoEngine;
                if (eng != null) {
                    try { eng.destroy(); } catch (Throwable ignored) {}
                }
                try {
                    mBgExecutor.shutdown();
                } catch (Throwable ignored) {}
                try {
                    mTestExecutor.shutdownNow();
                } catch (Throwable ignored) {}
            }
        };
        timeoutRef[0] = finalizeResources;

        if (!mProxySupported) {
            finalizeResources.run();
            return;
        }

        try {
            if (mMainHandler != null) {
                mMainHandler.postDelayed(finalizeResources, 1500L);
            }
            mMainExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        ProxyController.getInstance().clearProxyOverride(mMainExecutor, finalizeResources);
                    } catch (Throwable ignored) {
                        finalizeResources.run();
                    }
                }
            });
        } catch (Throwable ignored) {
            finalizeResources.run();
        }
    }
}
