package com.ziro.veil.gecko;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.acid.browser.VeilContainerManager;
import com.acid.browser.VeilCookieManager;
import com.acid.browser.VeilMihomoEngine;
import com.acid.browser.VeilProxySubscriptionManager;
import com.acid.browser.VeilProxyTunnel;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.ContentBlocking;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.WebExtension;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Singleton manager for {@link GeckoRuntime} and the built-in {@code veil-proxy-router}
 * WebExtension (handling per-container SOCKS5/HTTP proxy routing and full-scope HttpOnly
 * {@code browser.cookies} RPC).
 */
public final class VeilGeckoRuntime {

    private static final String TAG = "VeilGeckoRuntime";
    public static final String PROXY_ROUTER_ID = "veil-proxy-router@ziro.veil";
    private static final String PROXY_ROUTER_URI = "resource://android/assets/extensions/veil-proxy-router/";
    private static final String PROXY_NATIVE_APP = "veilProxyRouter";

    public interface CookieExportCallback {
        void onComplete(boolean ok, @NonNull List<VeilCookieManager.CookieEntry> cookies, @Nullable String error);
    }

    public interface CookieOpCallback {
        void onComplete(boolean ok, int count, @Nullable String error);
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
    private volatile JSONObject mLastSyncPayload;
    private volatile String mActiveContextId = "veil_default";

    private final ConcurrentHashMap<String, Integer> mContainerMihomoPorts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PendingCookieReq> mPendingCookieReqs = new ConcurrentHashMap<>();
    private final List<Runnable> mPendingReadyCallbacks = new ArrayList<>();

    private static final class PendingCookieReq {
        final CookieExportCallback exportCb;
        final CookieOpCallback opCb;
        final Runnable timeoutTask;

        PendingCookieReq(CookieExportCallback exportCb, CookieOpCallback opCb, Runnable timeoutTask) {
            this.exportCb = exportCb;
            this.opCb = opCb;
            this.timeoutTask = timeoutTask;
        }
    }

    private VeilGeckoRuntime(@NonNull Context context) {
        mAppContext = context.getApplicationContext();

        ContentBlocking.Settings cbSettings = new ContentBlocking.Settings.Builder()
            .antiTracking(ContentBlocking.AntiTracking.AD | ContentBlocking.AntiTracking.SOCIAL | ContentBlocking.AntiTracking.CRYPTOMINING | ContentBlocking.AntiTracking.FINGERPRINTING)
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

    public void setActiveContextId(@Nullable String contextId) {
        mActiveContextId = (contextId == null || contextId.trim().isEmpty()) ? "veil_default" : contextId.trim();
        sendLastSyncWithUpdates(null);
    }

    public void expectNextSessionContext(@Nullable String contextId) {
        String ctx = (contextId == null || contextId.trim().isEmpty()) ? "veil_default" : contextId.trim();
        WebExtension.Port port = mRouterPort;
        if (port == null) return;
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "expectSession");
            msg.put("contextId", ctx);
            port.postMessage(msg);
        } catch (Throwable ignored) {}
    }

    public int getResolvedLocalMixedPort(@Nullable String containerId) {
        if (containerId == null) return 0;
        Integer p = mContainerMihomoPorts.get(containerId.trim());
        return p != null ? p : 0;
    }

    public synchronized void ensureRouterInstalled(@Nullable Runnable onReady) {
        if (mRouterPort != null) {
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
                                }
                            }
                        });
                        JSONObject cached = mLastSyncPayload;
                        if (cached != null) {
                            try {
                                port.postMessage(cached);
                            } catch (Throwable ignored) {}
                        }
                        flushReadyCallbacks();
                    }
                }, PROXY_NATIVE_APP);
            }, err -> {
                Log.w(TAG, "Failed to install built-in proxy router", err);
                flushReadyCallbacks();
            });
        });
    }

    private synchronized void flushReadyCallbacks() {
        List<Runnable> cbs = new ArrayList<>(mPendingReadyCallbacks);
        mPendingReadyCallbacks.clear();
        for (Runnable r : cbs) {
            mMainHandler.post(r);
        }
    }

    private void handlePortMessage(@NonNull Object message) {
        if (!(message instanceof JSONObject)) return;
        JSONObject obj = (JSONObject) message;
        String type = obj.optString("type", "");
        if ("ready".equals(type)) {
            JSONObject cached = mLastSyncPayload;
            WebExtension.Port p = mRouterPort;
            if (cached != null && p != null) {
                try {
                    p.postMessage(cached);
                } catch (Throwable ignored) {}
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
                mMainHandler.post(() -> pending.exportCb.onComplete(ok, list, err.isEmpty() ? null : err));
            } else if (pending.opCb != null) {
                int count = obj.has("importedCount")
                    ? obj.optInt("importedCount", 0)
                    : obj.optInt("removedCount", 0);
                mMainHandler.post(() -> pending.opCb.onComplete(ok, count, err.isEmpty() ? null : err));
            }
        }
    }

    /**
     * Resolves all container proxy routes (Mihomo multi-port listeners for subscription nodes
     * and direct {@code http://}/{@code socks5://} endpoints) and pushes the full map into
     * {@code veil-proxy-router} so every container runs in parallel without global proxy conflicts.
     */
    public void syncProxyRoutesAsync(
        @Nullable VeilContainerManager containerManager,
        @Nullable VeilProxySubscriptionManager subManager,
        @Nullable VeilMihomoEngine mihomoEngine,
        @Nullable Runnable onSynced
    ) {
        ensureRouterInstalled(null);
        mRouteExecutor.execute(() -> {
            try {
                List<VeilContainerManager.Container> containers = containerManager != null
                    ? containerManager.listContainers()
                    : Collections.emptyList();

                Map<String, VeilProxySubscriptionManager.ProxyNode> mihomoNodes = new LinkedHashMap<>();
                Map<String, JSONObject> directSpecs = new LinkedHashMap<>();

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
                                    directSpecs.put(c.id, buildEndpointSpec(ep));
                                    continue;
                                }
                            }
                            if (node.clashYamlBlock != null && !node.clashYamlBlock.trim().isEmpty()) {
                                mihomoNodes.put(c.id, node);
                                continue;
                            }
                        }
                        directSpecs.put(c.id, buildDirectSpec());
                        continue;
                    }
                    VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(rawProxy);
                    if (ep != null) {
                        directSpecs.put(c.id, buildEndpointSpec(ep));
                    } else {
                        directSpecs.put(c.id, buildDirectSpec());
                    }
                }

                Map<String, Integer> portMap = Collections.emptyMap();
                if (mihomoEngine != null) {
                    if (!mihomoNodes.isEmpty()) {
                        try {
                            portMap = mihomoEngine.startMultiContainerRouting(mihomoNodes);
                        } catch (Throwable t) {
                            Log.w(TAG, "startMultiContainerRouting failed", t);
                        }
                    } else {
                        mihomoEngine.stopMultiContainerRouting();
                    }
                }

                mContainerMihomoPorts.clear();
                if (portMap != null) {
                    mContainerMihomoPorts.putAll(portMap);
                }

                JSONObject containerProxies = new JSONObject();
                JSONObject contextAliases = new JSONObject();

                for (VeilContainerManager.Container c : containers) {
                    if (c == null || c.id == null) continue;
                    String ctxKey = VeilContainerManager.DEFAULT_CONTAINER_ID.equals(c.id)
                        ? "veil_default"
                        : ("veil_" + c.id);
                    contextAliases.put("veil_" + c.id, ctxKey);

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
                    } else {
                        containerProxies.put(ctxKey, buildDirectSpec());
                    }
                }

                JSONObject payload = new JSONObject();
                payload.put("type", "syncRoutes");
                payload.put("containerProxies", containerProxies);
                payload.put("contextAliases", contextAliases);
                payload.put("activeContextId", mActiveContextId);
                mLastSyncPayload = payload;

                WebExtension.Port port = mRouterPort;
                if (port != null) {
                    mMainHandler.post(() -> {
                        try {
                            port.postMessage(payload);
                        } catch (Throwable ignored) {}
                    });
                }
            } catch (Throwable t) {
                Log.w(TAG, "syncProxyRoutesAsync failed", t);
            } finally {
                if (onSynced != null) {
                    mMainHandler.post(onSynced);
                }
            }
        });
    }

    private void sendLastSyncWithUpdates(@Nullable String expectedContextId) {
        JSONObject base = mLastSyncPayload;
        WebExtension.Port port = mRouterPort;
        if (base == null || port == null) return;
        try {
            JSONObject copy = new JSONObject(base.toString());
            copy.put("activeContextId", mActiveContextId);
            if (expectedContextId != null) {
                copy.put("expectedContextId", expectedContextId);
            }
            mLastSyncPayload = copy;
            port.postMessage(copy);
        } catch (Throwable ignored) {}
    }

    private static JSONObject buildDirectSpec() throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", "direct");
        return o;
    }

    private static JSONObject buildEndpointSpec(@NonNull VeilProxyTunnel.ProxyEndpoint ep) throws Exception {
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
        if (containerId == null || containerId.trim().isEmpty()
            || VeilContainerManager.DEFAULT_CONTAINER_ID.equals(containerId.trim())) {
            return "veil_default";
        }
        return "veil_" + containerId.trim();
    }

    // ------------------------------------------------------------------ Full-scope Cookie RPC

    public void exportCookiesAsync(
        @Nullable String containerId,
        @Nullable String domain,
        @NonNull CookieExportCallback cb
    ) {
        ensureRouterInstalled(() -> {
            WebExtension.Port port = mRouterPort;
            if (port == null) {
                cb.onComplete(false, Collections.emptyList(), "Proxy/Cookie bridge not ready");
                return;
            }
            String reqId = UUID.randomUUID().toString();
            Runnable timeout = () -> {
                PendingCookieReq r = mPendingCookieReqs.remove(reqId);
                if (r != null && r.exportCb != null) {
                    r.exportCb.onComplete(false, Collections.emptyList(), "Cookie export timeout");
                }
            };
            mPendingCookieReqs.put(reqId, new PendingCookieReq(cb, null, timeout));
            mMainHandler.postDelayed(timeout, 8000);
            try {
                JSONObject msg = new JSONObject();
                msg.put("type", "cookies_export");
                msg.put("reqId", reqId);
                msg.put("contextId", contextIdForContainer(containerId));
                msg.put("domain", domain == null ? "" : domain.trim().toLowerCase(Locale.ROOT));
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
        ensureRouterInstalled(() -> {
            WebExtension.Port port = mRouterPort;
            if (port == null) {
                cb.onComplete(false, 0, "Proxy/Cookie bridge not ready");
                return;
            }
            String reqId = UUID.randomUUID().toString();
            Runnable timeout = () -> {
                PendingCookieReq r = mPendingCookieReqs.remove(reqId);
                if (r != null && r.opCb != null) {
                    r.opCb.onComplete(false, 0, "Cookie import timeout");
                }
            };
            mPendingCookieReqs.put(reqId, new PendingCookieReq(null, cb, timeout));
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
                msg.put("contextId", contextIdForContainer(containerId));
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
        ensureRouterInstalled(() -> {
            WebExtension.Port port = mRouterPort;
            if (port == null) {
                cb.onComplete(false, 0, "Proxy/Cookie bridge not ready");
                return;
            }
            String reqId = UUID.randomUUID().toString();
            Runnable timeout = () -> {
                PendingCookieReq r = mPendingCookieReqs.remove(reqId);
                if (r != null && r.opCb != null) {
                    r.opCb.onComplete(false, 0, "Cookie clear timeout");
                }
            };
            mPendingCookieReqs.put(reqId, new PendingCookieReq(null, cb, timeout));
            mMainHandler.postDelayed(timeout, 8000);
            try {
                JSONObject msg = new JSONObject();
                msg.put("type", "cookies_clear");
                msg.put("reqId", reqId);
                msg.put("contextId", contextIdForContainer(containerId));
                msg.put("domain", domain == null ? "" : domain.trim().toLowerCase(Locale.ROOT));
                port.postMessage(msg);
            } catch (Throwable t) {
                mPendingCookieReqs.remove(reqId);
                mMainHandler.removeCallbacks(timeout);
                cb.onComplete(false, 0, t.getMessage());
            }
        });
    }
}
