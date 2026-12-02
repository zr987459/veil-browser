package com.acid.browser;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-Format Proxy Subscription Parser, Fetcher &amp; Node Repository for Veil Browser Phase 3A.3.
 *
 * <p>Persists subscriptions and parsed nodes to {@code veil_proxy_subscriptions.json} and supports:
 * <ul>
 *   <li>Clash / Mihomo YAML subscriptions (both flow-style {@code - {name: ...}} and block-style);</li>
 *   <li>Base64-encoded and plaintext multi-line node URI lists;</li>
 *   <li>Full protocol support: {@code http}, {@code https}, {@code socks5}/{@code socks5h}/{@code socks},
 *       {@code ss} (SIP002 &amp; legacy), {@code vmess}, {@code vless} (incl. Reality/WS/gRPC),
 *       {@code trojan}, {@code hysteria2}/{@code hy2}, {@code tuic};</li>
 *   <li>{@code Subscription-Userinfo} traffic/expiry header parsing and optional proxy-assisted fetching.</li>
 * </ul>
 */
public final class VeilProxySubscriptionManager {

    private static final String TAG = "VeilProxySubMgr";
    public static final String SUBSCRIPTIONS_FILE = "veil_proxy_subscriptions.json";
    public static final String SCHEME_VEIL_NODE = "veil-node://";
    public static final String MIHOMO_USER_AGENT = "clash.meta/v1.19.34";

    public static final int SORT_DEFAULT = 0;
    public static final int SORT_LATENCY = 1;
    public static final int SORT_PURITY = 2;

    public static final int LATENCY_UNTESTED = -1;
    public static final int LATENCY_FAILED = -2;

    private static final int FETCH_CONNECT_TIMEOUT_MS = 8_000;
    private static final int FETCH_READ_TIMEOUT_MS = 12_000;
    private static final int MAX_FETCH_REDIRECTS = 5;
    private static final int MAX_FETCH_BYTES = 8 * 1024 * 1024;
    private static final Pattern SAFE_HOST_SPLIT = Pattern.compile("^\\[(.+)]:(\\d+)$");
    private static final Pattern CLASH_PROXIES_KEY_PATTERN = Pattern.compile("(?m)^\\s*proxies\\s*:");
    private static final Pattern CLASH_FLOW_OR_BLOCK_ITEM_PATTERN =
        Pattern.compile("(?m)^\\s*-\\s*(\\{.*(?:name|type)\\s*:|(?:name|type)\\s*:)");

    private static volatile VeilProxySubscriptionManager sDefaultInstance = null;

    public static final class Subscription {
        public final String id;
        public String name;
        public String url;
        public long updatedAt;
        public long uploadBytes;
        public long downloadBytes;
        public long totalBytes;
        public long expireEpochSec;
        public String lastError;

        public Subscription(
            String id,
            String name,
            String url,
            long updatedAt,
            long uploadBytes,
            long downloadBytes,
            long totalBytes,
            long expireEpochSec,
            String lastError
        ) {
            this.id = (id == null || id.trim().isEmpty()) ? UUID.randomUUID().toString() : id.trim();
            this.name = (name == null || name.trim().isEmpty()) ? "订阅" : name.trim();
            this.url = url == null ? "" : url.trim();
            this.updatedAt = Math.max(0L, updatedAt);
            this.uploadBytes = uploadBytes;
            this.downloadBytes = downloadBytes;
            this.totalBytes = totalBytes;
            this.expireEpochSec = expireEpochSec;
            this.lastError = lastError == null ? "" : lastError;
        }

        public boolean hasTrafficInfo() {
            return totalBytes > 0L;
        }

        public long remainingBytes() {
            if (totalBytes <= 0L) return -1L;
            long used = Math.max(0L, uploadBytes) + Math.max(0L, downloadBytes);
            return Math.max(0L, totalBytes - used);
        }

        public String formatTrafficSummary() {
            StringBuilder sb = new StringBuilder();
            if (totalBytes > 0L) {
                sb.append(AcidLocale.tr("余 ")).append(formatBytesCompact(remainingBytes()));
            }
            if (expireEpochSec > 0L) {
                long daysLeft = (expireEpochSec * 1000L - System.currentTimeMillis()) / 86_400_000L;
                if (sb.length() > 0) sb.append(" · ");
                if (daysLeft < 0) {
                    sb.append(AcidLocale.tr("已过期"));
                } else if (daysLeft == 0) {
                    sb.append(AcidLocale.tr("今日到期"));
                } else {
                    sb.append(daysLeft).append(AcidLocale.tr("天后到期"));
                }
            }
            return sb.toString();
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("name", name);
                o.put("url", url);
                o.put("updatedAt", updatedAt);
                o.put("uploadBytes", uploadBytes);
                o.put("downloadBytes", downloadBytes);
                o.put("totalBytes", totalBytes);
                o.put("expireEpochSec", expireEpochSec);
                o.put("lastError", lastError);
            } catch (Exception ignored) {}
            return o;
        }

        public static Subscription fromJson(JSONObject o) {
            if (o == null) return null;
            String id = o.optString("id", "").trim();
            if (id.isEmpty()) return null;
            return new Subscription(
                id,
                o.optString("name", "订阅"),
                o.optString("url", ""),
                o.optLong("updatedAt", 0L),
                o.optLong("uploadBytes", -1L),
                o.optLong("downloadBytes", -1L),
                o.optLong("totalBytes", -1L),
                o.optLong("expireEpochSec", -1L),
                o.optString("lastError", "")
            );
        }
    }

    public static final class ProxyNode {
        public final String id;
        public final String subscriptionId;
        public final String name;
        public final String type;
        public final String server;
        public final int port;
        public final String rawProxyUrl;
        public final String clashYamlBlock;

        public volatile long latencyMs;
        public volatile int purityScore;
        public volatile String purityLabel;
        public volatile String exitIp;
        public volatile String countryCode;
        public volatile String city;
        public volatile String isp;
        public volatile String timezone;
        public volatile String riskSummary;
        public volatile long checkedAt;

        public ProxyNode(
            String id,
            String subscriptionId,
            String name,
            String type,
            String server,
            int port,
            String rawProxyUrl,
            String clashYamlBlock,
            long latencyMs,
            int purityScore,
            String purityLabel,
            String exitIp,
            String countryCode,
            String city,
            String isp,
            String timezone,
            String riskSummary,
            long checkedAt
        ) {
            this.id = (id == null || id.trim().isEmpty()) ? UUID.randomUUID().toString() : id.trim();
            this.subscriptionId = subscriptionId == null ? "" : subscriptionId.trim();
            this.name = (name == null || name.trim().isEmpty()) ? (server + ":" + port) : name.trim();
            this.type = normalizeProtocolType(type);
            this.server = server == null ? "" : server.trim();
            this.port = port;
            this.rawProxyUrl = rawProxyUrl == null ? "" : rawProxyUrl.trim();
            this.clashYamlBlock = clashYamlBlock == null ? "" : clashYamlBlock;
            this.latencyMs = latencyMs;
            this.purityScore = purityScore;
            this.purityLabel = purityLabel == null ? "" : purityLabel;
            this.exitIp = exitIp == null ? "" : exitIp;
            this.countryCode = countryCode == null ? "" : countryCode.toUpperCase(Locale.ROOT);
            this.city = city == null ? "" : city;
            this.isp = isp == null ? "" : isp;
            this.timezone = timezone == null ? "" : timezone;
            this.riskSummary = riskSummary == null ? "" : riskSummary;
            this.checkedAt = Math.max(0L, checkedAt);
        }

        public boolean isDirectTunnelSupported() {
            return ("http".equals(type) || "socks5".equals(type))
                && !rawProxyUrl.isEmpty()
                && VeilProxyTunnel.ProxyEndpoint.parse(rawProxyUrl) != null;
        }

        public String toVeilNodeUri() {
            return SCHEME_VEIL_NODE + id;
        }

        public String toFriendlyDisplay() {
            StringBuilder sb = new StringBuilder();
            sb.append(AcidLocale.tr("节点")).append(" · ");
            String flag = VeilNodeProbeManager.countryFlagEmoji(countryCode);
            if (!flag.isEmpty()) {
                sb.append(flag).append(' ');
            }
            sb.append(name);
            if (latencyMs >= 0 || purityScore >= 0) {
                sb.append(" (");
                boolean needSep = false;
                if (latencyMs >= 0) {
                    sb.append(latencyMs).append("ms");
                    needSep = true;
                }
                if (purityScore >= 0) {
                    if (needSep) sb.append(" · ");
                    sb.append(AcidLocale.tr("纯净")).append(purityScore);
                }
                sb.append(')');
            }
            return sb.toString();
        }

        public void copyProbeDataFrom(ProxyNode other) {
            if (other == null) return;
            this.latencyMs = other.latencyMs;
            this.purityScore = other.purityScore;
            this.purityLabel = other.purityLabel;
            this.exitIp = other.exitIp;
            this.countryCode = other.countryCode;
            this.city = other.city;
            this.isp = other.isp;
            this.timezone = other.timezone;
            this.riskSummary = other.riskSummary;
            this.checkedAt = other.checkedAt;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("subscriptionId", subscriptionId);
                o.put("name", name);
                o.put("type", type);
                o.put("server", server);
                o.put("port", port);
                o.put("rawProxyUrl", rawProxyUrl);
                o.put("clashYamlBlock", clashYamlBlock);
                o.put("latencyMs", latencyMs);
                o.put("purityScore", purityScore);
                o.put("purityLabel", purityLabel);
                o.put("exitIp", exitIp);
                o.put("countryCode", countryCode);
                o.put("city", city);
                o.put("isp", isp);
                o.put("timezone", timezone);
                o.put("riskSummary", riskSummary);
                o.put("checkedAt", checkedAt);
            } catch (Exception ignored) {}
            return o;
        }

        public static ProxyNode fromJson(JSONObject o) {
            if (o == null) return null;
            String id = o.optString("id", "").trim();
            String server = o.optString("server", "").trim();
            int port = o.optInt("port", 0);
            if (id.isEmpty() || server.isEmpty() || port < 1 || port > 65535) return null;
            return new ProxyNode(
                id,
                o.optString("subscriptionId", ""),
                o.optString("name", server + ":" + port),
                o.optString("type", ""),
                server,
                port,
                o.optString("rawProxyUrl", ""),
                o.optString("clashYamlBlock", ""),
                o.optLong("latencyMs", LATENCY_UNTESTED),
                o.optInt("purityScore", -1),
                o.optString("purityLabel", ""),
                o.optString("exitIp", ""),
                o.optString("countryCode", ""),
                o.optString("city", ""),
                o.optString("isp", ""),
                o.optString("timezone", ""),
                o.optString("riskSummary", ""),
                o.optLong("checkedAt", 0L)
            );
        }
    }

    public static final class FetchResult {
        public final boolean ok;
        public final Subscription subscription;
        public final int nodeCount;
        public final String error;

        public FetchResult(boolean ok, Subscription subscription, int nodeCount, String error) {
            this.ok = ok;
            this.subscription = subscription;
            this.nodeCount = nodeCount;
            this.error = error == null ? "" : error;
        }
    }

    public interface FetchCallback {
        void onComplete(FetchResult result);
    }

    public interface OnSubscriptionsChangedListener {
        void onSubscriptionsChanged();
    }

    private final File mStorageFile;
    private final Handler mMainHandler;
    private final Object mLock = new Object();
    private final List<Subscription> mSubscriptions = new ArrayList<Subscription>();
    private final List<ProxyNode> mNodes = new ArrayList<ProxyNode>();
    private final List<OnSubscriptionsChangedListener> mListeners = new CopyOnWriteArrayList<OnSubscriptionsChangedListener>();
    private final ExecutorService mExecutor;
    private final ScheduledExecutorService mSaveScheduler;
    private final Object mSaveDebounceLock = new Object();
    private ScheduledFuture<?> mPendingSaveTask = null;
    private volatile boolean mDirty = false;
    private static final long SAVE_DEBOUNCE_MS = 600L;
    private volatile boolean mShutDown = false;

    public VeilProxySubscriptionManager(Context context) {
        this(context != null ? new File(context.getApplicationContext().getFilesDir(), SUBSCRIPTIONS_FILE) : null);
        if (context != null) {
            sDefaultInstance = this;
        }
    }

    /** Pure-Java testable constructor taking explicit storage file. */
    public VeilProxySubscriptionManager(File storageFile) {
        mStorageFile = storageFile;
        Handler h = null;
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) h = new Handler(looper);
        } catch (Throwable ignored) {}
        mMainHandler = h;
        mExecutor = Executors.newCachedThreadPool(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "veil-sub-mgr");
                t.setDaemon(true);
                return t;
            }
        });
        mSaveScheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "veil-sub-save");
                t.setDaemon(true);
                return t;
            }
        });
        load();
    }

    public static VeilProxySubscriptionManager getDefaultInstance() {
        return sDefaultInstance;
    }

    public static void setDefaultInstance(VeilProxySubscriptionManager instance) {
        sDefaultInstance = instance;
    }

    public static boolean isVeilNodeUri(String raw) {
        return raw != null && raw.trim().toLowerCase(Locale.ROOT).startsWith(SCHEME_VEIL_NODE);
    }

    public static String extractNodeId(String raw) {
        if (!isVeilNodeUri(raw)) return "";
        return raw.trim().substring(SCHEME_VEIL_NODE.length()).trim();
    }

    public static String buildNodeUri(String nodeId) {
        return nodeId == null ? "" : (SCHEME_VEIL_NODE + nodeId.trim());
    }

    public static String resolveMaskedDisplay(String proxyUrl) {
        if (proxyUrl == null || proxyUrl.trim().isEmpty()) return "";
        if (isVeilNodeUri(proxyUrl)) {
            String nodeId = extractNodeId(proxyUrl);
            VeilProxySubscriptionManager inst = sDefaultInstance;
            if (inst != null) {
                ProxyNode node = inst.getNode(nodeId);
                if (node != null) {
                    return node.toFriendlyDisplay();
                }
            }
            return AcidLocale.tr("订阅节点") + " (" + shortId(nodeId) + ")";
        }
        VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(proxyUrl);
        return ep != null ? ep.toMaskedDisplay() : "***";
    }

    private static String shortId(String s) {
        if (s == null) return "";
        return s.length() <= 6 ? s : s.substring(0, 6);
    }

    public void addListener(OnSubscriptionsChangedListener listener) {
        if (listener != null && !mListeners.contains(listener)) {
            mListeners.add(listener);
        }
    }

    public void removeListener(OnSubscriptionsChangedListener listener) {
        if (listener != null) {
            mListeners.remove(listener);
        }
    }

    private void notifyChanged() {
        Runnable r = new Runnable() {
            @Override
            public void run() {
                for (OnSubscriptionsChangedListener l : mListeners) {
                    try { l.onSubscriptionsChanged(); } catch (Throwable ignored) {}
                }
            }
        };
        if (mMainHandler != null) {
            try {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    r.run();
                } else {
                    mMainHandler.post(r);
                }
                return;
            } catch (Throwable ignored) {}
        }
        r.run();
    }

    // ------------------------------------------------------------------ Persistence

    public void load() {
        synchronized (mLock) {
            mSubscriptions.clear();
            mNodes.clear();
            if (mStorageFile == null || !mStorageFile.exists()) return;
            try {
                String raw = AcidIo.readFileUtf8(mStorageFile);
                if (raw == null || raw.trim().isEmpty()) return;
                JSONObject root = new JSONObject(raw);
                JSONArray subArr = root.optJSONArray("subscriptions");
                if (subArr != null) {
                    for (int i = 0; i < subArr.length(); i++) {
                        Subscription s = Subscription.fromJson(subArr.optJSONObject(i));
                        if (s != null) mSubscriptions.add(s);
                    }
                }
                JSONArray nodeArr = root.optJSONArray("nodes");
                if (nodeArr != null) {
                    for (int i = 0; i < nodeArr.length(); i++) {
                        ProxyNode n = ProxyNode.fromJson(nodeArr.optJSONObject(i));
                        if (n != null) mNodes.add(n);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed to read veil_proxy_subscriptions.json", t);
            }
        }
    }

    public boolean saveSync() {
        if (mStorageFile == null) return false;
        String payload;
        synchronized (mLock) {
            JSONObject root = new JSONObject();
            try {
                root.put("version", 1);
                JSONArray subArr = new JSONArray();
                for (Subscription s : mSubscriptions) {
                    subArr.put(s.toJson());
                }
                JSONArray nodeArr = new JSONArray();
                for (ProxyNode n : mNodes) {
                    nodeArr.put(n.toJson());
                }
                root.put("subscriptions", subArr);
                root.put("nodes", nodeArr);
            } catch (Exception ignored) {}
            payload = root.toString();
        }
        try {
            File parent = mStorageFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            File tmp = new File(mStorageFile.getAbsolutePath() + ".tmp");
            AcidIo.writeFileUtf8(tmp, payload);
            if (!tmp.renameTo(mStorageFile)) {
                AcidIo.writeFileUtf8(mStorageFile, payload);
                tmp.delete();
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to persist veil_proxy_subscriptions.json", t);
            return false;
        }
    }

    // ------------------------------------------------------------------ Query & Mutation

    public List<Subscription> listSubscriptions() {
        synchronized (mLock) {
            return new ArrayList<Subscription>(mSubscriptions);
        }
    }

    public Subscription getSubscription(String subscriptionId) {
        if (subscriptionId == null) return null;
        synchronized (mLock) {
            for (Subscription s : mSubscriptions) {
                if (subscriptionId.equals(s.id)) return s;
            }
        }
        return null;
    }

    public int countNodesForSubscription(String subscriptionId) {
        if (subscriptionId == null) return 0;
        int c = 0;
        synchronized (mLock) {
            for (ProxyNode n : mNodes) {
                if (subscriptionId.equals(n.subscriptionId)) c++;
            }
        }
        return c;
    }

    public ProxyNode getNode(String nodeId) {
        if (nodeId == null || nodeId.trim().isEmpty()) return null;
        String id = nodeId.trim();
        synchronized (mLock) {
            for (ProxyNode n : mNodes) {
                if (id.equals(n.id)) return n;
            }
        }
        return null;
    }

    public List<ProxyNode> listNodes(String subscriptionIdOrNull, String searchQuery, int sortMode) {
        List<ProxyNode> out = new ArrayList<ProxyNode>();
        String subFilter = subscriptionIdOrNull == null ? "" : subscriptionIdOrNull.trim();
        String q = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);

        synchronized (mLock) {
            for (ProxyNode n : mNodes) {
                if (!subFilter.isEmpty() && !subFilter.equals(n.subscriptionId)) continue;
                if (!q.isEmpty()) {
                    boolean match = containsLower(n.name, q)
                        || containsLower(n.type, q)
                        || containsLower(n.server, q)
                        || containsLower(n.countryCode, q)
                        || containsLower(n.city, q)
                        || containsLower(n.isp, q)
                        || containsLower(n.purityLabel, q);
                    if (!match) continue;
                }
                out.add(n);
            }
        }

        if (sortMode == SORT_LATENCY) {
            Collections.sort(out, new Comparator<ProxyNode>() {
                @Override
                public int compare(ProxyNode a, ProxyNode b) {
                    int rankA = a.latencyMs >= 0 ? 0 : (a.latencyMs == LATENCY_UNTESTED ? 1 : 2);
                    int rankB = b.latencyMs >= 0 ? 0 : (b.latencyMs == LATENCY_UNTESTED ? 1 : 2);
                    if (rankA != rankB) return Integer.compare(rankA, rankB);
                    if (rankA == 0 && a.latencyMs != b.latencyMs) {
                        return Long.compare(a.latencyMs, b.latencyMs);
                    }
                    return 0;
                }
            });
        } else if (sortMode == SORT_PURITY) {
            Collections.sort(out, new Comparator<ProxyNode>() {
                @Override
                public int compare(ProxyNode a, ProxyNode b) {
                    if (a.purityScore != b.purityScore) {
                        return Integer.compare(b.purityScore, a.purityScore);
                    }
                    int rankA = a.latencyMs >= 0 ? 0 : 1;
                    int rankB = b.latencyMs >= 0 ? 0 : 1;
                    if (rankA != rankB) return Integer.compare(rankA, rankB);
                    if (rankA == 0) return Long.compare(a.latencyMs, b.latencyMs);
                    return 0;
                }
            });
        }
        return out;
    }

    private static boolean containsLower(String hay, String needleLower) {
        return hay != null && hay.toLowerCase(Locale.ROOT).contains(needleLower);
    }

    public FetchResult addManualSubscription(String name, String rawContent) {
        String subId = UUID.randomUUID().toString();
        List<ProxyNode> parsed = parseSubscriptionContent(subId, rawContent);
        if (parsed.isEmpty()) {
            return new FetchResult(false, null, 0, "未解析到有效代理节点");
        }
        String finalName = (name == null || name.trim().isEmpty())
            ? ("手动导入 (" + parsed.size() + ")")
            : name.trim();
        Subscription sub = new Subscription(
            subId, finalName, "", System.currentTimeMillis(), -1L, -1L, -1L, -1L, ""
        );
        synchronized (mLock) {
            mSubscriptions.add(0, sub);
            mNodes.addAll(0, parsed);
        }
        saveSync();
        notifyChanged();
        return new FetchResult(true, sub, parsed.size(), "");
    }

    public boolean deleteSubscription(String subscriptionId) {
        if (subscriptionId == null || subscriptionId.trim().isEmpty()) return false;
        String sid = subscriptionId.trim();
        boolean removed = false;
        synchronized (mLock) {
            for (int i = mSubscriptions.size() - 1; i >= 0; i--) {
                if (sid.equals(mSubscriptions.get(i).id)) {
                    mSubscriptions.remove(i);
                    removed = true;
                }
            }
            for (int i = mNodes.size() - 1; i >= 0; i--) {
                if (sid.equals(mNodes.get(i).subscriptionId)) {
                    mNodes.remove(i);
                }
            }
        }
        if (removed) {
            saveSync();
            notifyChanged();
        }
        return removed;
    }

    public void updateNodesProbeResults(List<ProxyNode> updated) {
        if (updated == null || updated.isEmpty()) return;
        synchronized (mLock) {
            Map<String, ProxyNode> byId = new HashMap<String, ProxyNode>();
            for (ProxyNode n : mNodes) {
                byId.put(n.id, n);
            }
            for (ProxyNode u : updated) {
                if (u == null) continue;
                ProxyNode target = byId.get(u.id);
                if (target != null && target != u) {
                    target.copyProbeDataFrom(u);
                }
            }
        }
        saveSync();
        notifyChanged();
    }

    public void updateSingleNodeProbeResult(ProxyNode updated) {
        updateSingleNodeProbeResultDeferred(updated);
    }

    /**
     * Updates a single node's probe fields in memory immediately and schedules a 600ms debounced
     * background disk save without firing {@link #notifyChanged()} on every node.
     */
    public void updateSingleNodeProbeResultDeferred(ProxyNode updated) {
        if (updated == null) return;
        synchronized (mLock) {
            for (ProxyNode n : mNodes) {
                if (updated.id.equals(n.id)) {
                    if (n != updated) {
                        n.copyProbeDataFrom(updated);
                    }
                    break;
                }
            }
        }
        mDirty = true;
        scheduleDebouncedSave();
    }

    private void scheduleDebouncedSave() {
        if (mShutDown || mStorageFile == null) return;
        synchronized (mSaveDebounceLock) {
            if (mPendingSaveTask != null) {
                mPendingSaveTask.cancel(false);
            }
            try {
                mPendingSaveTask = mSaveScheduler.schedule(new Runnable() {
                    @Override
                    public void run() {
                        if (mShutDown) return;
                        if (mDirty) {
                            mDirty = false;
                            saveSync();
                        }
                    }
                }, SAVE_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Cancels any pending debounced save and immediately persists once in the background,
     * followed by a single {@link #notifyChanged()} broadcast.
     */
    public void flushPendingSaveAsync() {
        if (mShutDown) return;
        synchronized (mSaveDebounceLock) {
            if (mPendingSaveTask != null) {
                mPendingSaveTask.cancel(false);
                mPendingSaveTask = null;
            }
        }
        try {
            mSaveScheduler.execute(new Runnable() {
                @Override
                public void run() {
                    if (mShutDown) return;
                    mDirty = false;
                    saveSync();
                    notifyChanged();
                }
            });
        } catch (Throwable ignored) {}
    }

    /** Synchronous flush helper (useful in teardown &amp; unit tests). */
    public boolean flushPendingSaveSync() {
        synchronized (mSaveDebounceLock) {
            if (mPendingSaveTask != null) {
                mPendingSaveTask.cancel(false);
                mPendingSaveTask = null;
            }
        }
        mDirty = false;
        boolean ok = saveSync();
        notifyChanged();
        return ok;
    }

    // ------------------------------------------------------------------ Subscription HTTP Fetching

    public void fetchSubscriptionAsync(
        final String existingSubId,
        final String name,
        final String url,
        final int localProxyPort,
        final FetchCallback callback
    ) {
        fetchSubscriptionAsync(existingSubId, name, url, localProxyPort, 0, callback);
    }

    public void fetchSubscriptionAsync(
        final String existingSubId,
        final String name,
        final String url,
        final int primaryProxyPort,
        final int fallbackProxyPort,
        final FetchCallback callback
    ) {
        if (mShutDown) {
            if (callback != null) {
                postMain(new Runnable() {
                    @Override
                    public void run() {
                        callback.onComplete(new FetchResult(false, null, 0, "订阅管理器已关闭"));
                    }
                });
            }
            return;
        }
        try {
            mExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    FetchResult res;
                    try {
                        res = fetchSubscriptionSync(existingSubId, name, url, primaryProxyPort, fallbackProxyPort);
                    } catch (Throwable t) {
                        res = new FetchResult(false, null, 0, "拉取异常: " + describeThrowable(t));
                    }
                    final FetchResult finalRes = res;
                    if (callback != null) {
                        postMain(new Runnable() {
                            @Override
                            public void run() {
                                callback.onComplete(finalRes);
                            }
                        });
                    }
                }
            });
        } catch (Throwable t) {
            if (callback != null) {
                final FetchResult errRes = new FetchResult(false, null, 0, "拉取调度失败: " + describeThrowable(t));
                postMain(new Runnable() {
                    @Override
                    public void run() {
                        callback.onComplete(errRes);
                    }
                });
            }
        }
    }

    public FetchResult fetchSubscriptionSync(
        String existingSubId,
        String name,
        String urlStr,
        int localProxyPort
    ) {
        return fetchSubscriptionSync(existingSubId, name, urlStr, localProxyPort, 0);
    }

    public FetchResult fetchSubscriptionSync(
        String existingSubId,
        String name,
        String urlStr,
        int primaryProxyPort,
        int fallbackProxyPort
    ) {
        String cleanUrl = urlStr == null ? "" : urlStr.trim();
        if (cleanUrl.isEmpty() || (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://"))) {
            return new FetchResult(false, null, 0, "订阅链接必须以 http:// 或 https:// 开头");
        }

        Subscription existing = (existingSubId != null && !existingSubId.trim().isEmpty())
            ? getSubscription(existingSubId)
            : null;
        String subId = existing != null ? existing.id : UUID.randomUUID().toString();

        // Dual-path fallback:
        // - If primaryProxyPort > 0: try proxy first, then fast-fallback to direct (0).
        // - Else: try direct (0) first, and if fallbackProxyPort > 0, fallback to proxy.
        int[] portAttempts = primaryProxyPort > 0
            ? new int[] { primaryProxyPort, 0 }
            : (fallbackProxyPort > 0 ? new int[] { 0, fallbackProxyPort } : new int[] { 0 });

        FetchedHttpPayload payload = null;
        String firstError = null;
        String lastError = null;
        for (int attemptIdx = 0; attemptIdx < portAttempts.length; attemptIdx++) {
            int port = portAttempts[attemptIdx];
            Proxy proxy = port > 0
                ? new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", port))
                : Proxy.NO_PROXY;
            try {
                FetchedHttpPayload candidate = executeSubscriptionHttpGet(cleanUrl, proxy);
                if (candidate.body == null || candidate.body.trim().isEmpty()) {
                    throw new IOException("订阅返回内容为空");
                }
                List<ProxyNode> probeNodes = parseSubscriptionContent(subId, candidate.body);
                if (probeNodes.isEmpty()) {
                    throw new IOException("未在订阅响应中解析到有效节点");
                }
                payload = candidate;
                break;
            } catch (Throwable t) {
                String msg = describeThrowable(t);
                if (firstError == null) firstError = msg;
                lastError = msg;
            }
        }

        if (payload == null) {
            String errSummary = (firstError != null && lastError != null && !firstError.equals(lastError))
                ? (firstError + " / 回退失败: " + lastError)
                : (lastError != null ? lastError : "未知网络错误");
            if (existing != null) {
                synchronized (mLock) {
                    existing.lastError = errSummary;
                }
                saveSync();
                notifyChanged();
            }
            return new FetchResult(false, existing, 0, "拉取失败: " + errSummary);
        }

        List<ProxyNode> parsed = parseSubscriptionContent(subId, payload.body);
        if (parsed.isEmpty()) {
            return new FetchResult(false, existing, 0, "未在订阅响应中解析到有效节点");
        }

        long[] info = parseSubscriptionUserinfo(payload.userinfoHeader);
        String resolvedName = (name != null && !name.trim().isEmpty())
            ? name.trim()
            : deriveSubscriptionName(
                existing != null ? existing.name : "",
                payload.profileTitle,
                payload.contentDisp,
                cleanUrl
            );

        Subscription savedSub;
        synchronized (mLock) {
            // Preserve previous latency/purity measurements for matching deterministic node IDs
            Map<String, ProxyNode> oldById = new HashMap<String, ProxyNode>();
            for (ProxyNode old : mNodes) {
                if (subId.equals(old.subscriptionId)) {
                    oldById.put(old.id, old);
                }
            }
            for (ProxyNode n : parsed) {
                ProxyNode prev = oldById.get(n.id);
                if (prev != null) {
                    n.copyProbeDataFrom(prev);
                }
            }

            if (existing != null) {
                existing.name = resolvedName;
                existing.url = cleanUrl;
                existing.updatedAt = System.currentTimeMillis();
                existing.uploadBytes = info[0];
                existing.downloadBytes = info[1];
                existing.totalBytes = info[2];
                existing.expireEpochSec = info[3];
                existing.lastError = "";
                savedSub = existing;
                for (int i = mNodes.size() - 1; i >= 0; i--) {
                    if (subId.equals(mNodes.get(i).subscriptionId)) {
                        mNodes.remove(i);
                    }
                }
                mNodes.addAll(parsed);
            } else {
                savedSub = new Subscription(
                    subId,
                    resolvedName,
                    cleanUrl,
                    System.currentTimeMillis(),
                    info[0],
                    info[1],
                    info[2],
                    info[3],
                    ""
                );
                mSubscriptions.add(0, savedSub);
                mNodes.addAll(0, parsed);
            }
        }
        saveSync();
        notifyChanged();
        return new FetchResult(true, savedSub, parsed.size(), "");
    }

    private static final class FetchedHttpPayload {
        final String body;
        final String userinfoHeader;
        final String contentDisp;
        final String profileTitle;

        FetchedHttpPayload(String body, String userinfoHeader, String contentDisp, String profileTitle) {
            this.body = body;
            this.userinfoHeader = userinfoHeader;
            this.contentDisp = contentDisp;
            this.profileTitle = profileTitle;
        }
    }

    private static FetchedHttpPayload executeSubscriptionHttpGet(String initialUrl, Proxy proxy) throws IOException {
        String currentUrl = initialUrl;
        for (int hop = 0; hop <= MAX_FETCH_REDIRECTS; hop++) {
            HttpURLConnection conn = null;
            try {
                URL u = new URL(currentUrl);
                conn = (HttpURLConnection) u.openConnection(proxy);
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setConnectTimeout(FETCH_CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(FETCH_READ_TIMEOUT_MS);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", MIHOMO_USER_AGENT);
                conn.setRequestProperty("Accept", "*/*");
                conn.setRequestProperty("Connection", "close");

                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    if (hop >= MAX_FETCH_REDIRECTS) {
                        throw new IOException("重定向次数超过 " + MAX_FETCH_REDIRECTS + " 次");
                    }
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        throw new IOException("HTTP " + code + " redirect without Location");
                    }
                    currentUrl = new URL(u, loc.trim()).toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code);
                }
                String userinfo = findHeaderIgnoreCase(conn, "Subscription-Userinfo");
                String contentDisp = findHeaderIgnoreCase(conn, "Content-Disposition");
                String profileTitle = findHeaderIgnoreCase(conn, "profile-title");
                String body = readBodyUtf8(conn.getInputStream(), MAX_FETCH_BYTES);
                return new FetchedHttpPayload(body, userinfo, contentDisp, profileTitle);
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }
        throw new IOException("重定向次数过多");
    }

    private static String findHeaderIgnoreCase(HttpURLConnection conn, String targetName) {
        if (conn == null || targetName == null) return null;
        try {
            Map<String, List<String>> headers = conn.getHeaderFields();
            if (headers == null) return null;
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                if (e.getKey() != null && targetName.equalsIgnoreCase(e.getKey().trim())) {
                    List<String> vals = e.getValue();
                    if (vals != null && !vals.isEmpty()) {
                        return vals.get(0);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String deriveSubscriptionName(String existingName, String profileTitle, String contentDisp, String url) {
        if (existingName != null && !existingName.trim().isEmpty()) return existingName.trim();
        if (profileTitle != null && !profileTitle.trim().isEmpty()) {
            String pt = profileTitle.trim();
            if (pt.startsWith("base64:")) {
                String dec = decodeBase64Utf8(pt.substring(7).trim());
                if (!dec.isEmpty()) return dec;
            }
            return pt;
        }
        if (contentDisp != null && contentDisp.contains("filename")) {
            Matcher m = Pattern.compile("filename\\*?=(?:UTF-8''|\"?)([^\";\r\n]+)", Pattern.CASE_INSENSITIVE).matcher(contentDisp);
            if (m.find()) {
                String fn = urlDecodeUtf8(m.group(1).trim().replace("\"", ""));
                fn = fn.replaceAll("\\.(yaml|yml|txt|conf)$", "");
                if (!fn.isEmpty()) return fn;
            }
        }
        try {
            String host = new URL(url).getHost();
            if (host != null && !host.isEmpty()) return host;
        } catch (Throwable ignored) {}
        return "订阅";
    }

    /**
     * Parses {@code Subscription-Userinfo: upload=123; download=456; total=789; expire=1700000000}.
     * Returns {@code [uploadBytes, downloadBytes, totalBytes, expireEpochSec]} with {@code -1L} for absent fields.
     */
    public static long[] parseSubscriptionUserinfo(String header) {
        long[] out = new long[] { -1L, -1L, -1L, -1L };
        if (header == null || header.trim().isEmpty()) return out;
        String[] parts = header.split("[;,]");
        for (String p : parts) {
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            String k = p.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String v = p.substring(eq + 1).trim();
            try {
                long num = Long.parseLong(v);
                if ("upload".equals(k)) out[0] = num;
                else if ("download".equals(k)) out[1] = num;
                else if ("total".equals(k)) out[2] = num;
                else if ("expire".equals(k)) out[3] = num;
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    // ------------------------------------------------------------------ Multi-Format Content Parser

    /**
     * Parses any supported subscription content (Clash/Mihomo YAML, Base64 URI list, or plaintext URI list).
     */
    public static List<ProxyNode> parseSubscriptionContent(String subscriptionId, String rawContent) {
        if (rawContent == null || rawContent.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String text = rawContent.trim();
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1).trim();
        }

        List<ProxyNode> rawNodes;
        if (looksLikeClashYaml(text)) {
            rawNodes = parseClashYamlProxies(subscriptionId, text);
        } else {
            String linesText = text;
            if (!containsSupportedScheme(text)) {
                String decoded = decodeBase64Utf8(text);
                if (containsSupportedScheme(decoded) || looksLikeClashYaml(decoded)) {
                    if (looksLikeClashYaml(decoded)) {
                        rawNodes = parseClashYamlProxies(subscriptionId, decoded);
                        return deduplicateNodeIds(rawNodes);
                    }
                    linesText = decoded;
                }
            }
            rawNodes = new ArrayList<ProxyNode>();
            String[] lines = linesText.split("\\r?\\n");
            for (String rawLine : lines) {
                String line = rawLine == null ? "" : rawLine.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue;
                ProxyNode node = parseProxyLink(subscriptionId, line);
                if (node != null) {
                    rawNodes.add(node);
                }
            }
        }
        return deduplicateNodeIds(rawNodes);
    }

    private static List<ProxyNode> deduplicateNodeIds(List<ProxyNode> nodes) {
        if (nodes == null || nodes.isEmpty()) return Collections.emptyList();
        Map<String, Integer> seen = new HashMap<String, Integer>();
        List<ProxyNode> out = new ArrayList<ProxyNode>(nodes.size());
        for (ProxyNode n : nodes) {
            if (n == null) continue;
            Integer count = seen.get(n.id);
            if (count == null) {
                seen.put(n.id, 1);
                out.add(n);
            } else {
                int next = count + 1;
                seen.put(n.id, next);
                out.add(new ProxyNode(
                    n.id + "_" + next,
                    n.subscriptionId,
                    n.name,
                    n.type,
                    n.server,
                    n.port,
                    n.rawProxyUrl,
                    n.clashYamlBlock,
                    n.latencyMs,
                    n.purityScore,
                    n.purityLabel,
                    n.exitIp,
                    n.countryCode,
                    n.city,
                    n.isp,
                    n.timezone,
                    n.riskSummary,
                    n.checkedAt
                ));
            }
        }
        return out;
    }

    private static boolean containsSupportedScheme(String s) {
        if (s == null || s.isEmpty()) return false;
        String low = s.toLowerCase(Locale.ROOT);
        return low.contains("vless://")
            || low.contains("vmess://")
            || low.contains("trojan://")
            || low.contains("ss://")
            || low.contains("hysteria2://")
            || low.contains("hy2://")
            || low.contains("tuic://")
            || low.contains("socks5://")
            || low.contains("socks5h://")
            || low.contains("socks://")
            || low.contains("http://")
            || low.contains("https://");
    }

    private static boolean looksLikeClashYaml(String s) {
        if (s == null || s.isEmpty()) return false;
        return CLASH_PROXIES_KEY_PATTERN.matcher(s).find()
            || CLASH_FLOW_OR_BLOCK_ITEM_PATTERN.matcher(s).find();
    }

    private static boolean isYamlListLine(String trimmed) {
        if (trimmed == null || trimmed.isEmpty()) return false;
        if ("---".equals(trimmed) || "...".equals(trimmed)) return false;
        if ("-".equals(trimmed)) return true;
        if (trimmed.charAt(0) != '-') return false;
        char c1 = trimmed.charAt(1);
        return c1 == ' ' || c1 == '\t' || c1 == '{';
    }

    private static boolean isProxiesKeyLine(String trimmed) {
        if (trimmed == null) return false;
        return "proxies:".equals(trimmed)
            || trimmed.startsWith("proxies: ")
            || trimmed.startsWith("proxies:\t")
            || trimmed.startsWith("proxies:#");
    }

    // ------------------------------------------------------------------ Clash / Mihomo YAML Parser

    private static List<ProxyNode> parseClashYamlProxies(String subscriptionId, String yaml) {
        List<ProxyNode> out = new ArrayList<ProxyNode>();
        String[] lines = yaml.split("\\r?\\n");
        boolean inProxies = false;
        int proxiesKeyIndent = -1;

        int i = 0;
        // If file starts directly with `- name:` or `- {`, treat whole file as proxy list
        for (String l : lines) {
            String t = l.trim();
            if (t.isEmpty() || t.startsWith("#") || "---".equals(t) || "...".equals(t)) continue;
            if (isYamlListLine(t)) {
                inProxies = true;
            }
            break;
        }

        while (i < lines.length) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || "---".equals(trimmed) || "...".equals(trimmed)) {
                i++;
                continue;
            }
            int indent = countLeadingSpaces(line);

            if (!inProxies) {
                if (isProxiesKeyLine(trimmed)) {
                    inProxies = true;
                    proxiesKeyIndent = indent;
                }
                i++;
                continue;
            }

            // Exit proxies section if a top-level non-list key appears
            if (!isYamlListLine(trimmed) && indent <= Math.max(0, proxiesKeyIndent) && trimmed.contains(":")) {
                break;
            }

            if (isYamlListLine(trimmed)) {
                String afterDash = trimmed.substring(1).trim();
                if (afterDash.startsWith("{")) {
                    // Flow-style YAML item (possibly spanning multiple lines until balanced '}')
                    StringBuilder flowBuf = new StringBuilder(stripInlineYamlComment(afterDash).trim());
                    int j = i + 1;
                    while (!isFlowBraceBalanced(flowBuf.toString()) && j < lines.length) {
                        String nextSeg = stripInlineYamlComment(lines[j]).trim();
                        if (!nextSeg.isEmpty()) {
                            flowBuf.append(' ').append(nextSeg);
                        }
                        j++;
                    }
                    ProxyNode node = buildNodeFromYamlFlow(subscriptionId, flowBuf.toString().trim());
                    if (node != null) out.add(node);
                    i = j;
                    continue;
                } else {
                    // Block-style YAML item
                    int itemDashIndent = indent;
                    List<String> blockLines = new ArrayList<String>();
                    if (!afterDash.isEmpty()) {
                        blockLines.add(afterDash);
                    }
                    int j = i + 1;
                    int baseChildIndent = -1;
                    while (j < lines.length) {
                        String nextLine = lines[j];
                        String nextTrim = nextLine.trim();
                        if (nextTrim.isEmpty() || nextTrim.startsWith("#")) {
                            j++;
                            continue;
                        }
                        int nextIndent = countLeadingSpaces(nextLine);
                        if (nextIndent <= itemDashIndent) {
                            break;
                        }
                        if (baseChildIndent < 0) {
                            baseChildIndent = nextIndent;
                        }
                        int cut = Math.min(nextIndent, baseChildIndent);
                        blockLines.add(nextLine.substring(cut));
                        j++;
                    }
                    ProxyNode node;
                    if (blockLines.size() == 1 && blockLines.get(0).trim().startsWith("{")) {
                        node = buildNodeFromYamlFlow(subscriptionId, blockLines.get(0).trim());
                    } else {
                        node = buildNodeFromYamlBlockLines(subscriptionId, blockLines);
                    }
                    if (node != null) out.add(node);
                    i = j;
                    continue;
                }
            }
            i++;
        }
        return out;
    }

    private static boolean canStartFlowQuote(String s, int i) {
        if (i <= 0) return true;
        char prev = s.charAt(i - 1);
        return Character.isWhitespace(prev) || prev == ':' || prev == ',' || prev == '[' || prev == '{';
    }

    private static boolean isFlowBraceBalanced(String s) {
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '\'') i++;
                    else inSingle = false;
                }
            } else if (inDouble) {
                if (c == '\\') i++;
                else if (c == '"') inDouble = false;
            } else {
                if (c == '\'' && canStartFlowQuote(s, i)) inSingle = true;
                else if (c == '"' && canStartFlowQuote(s, i)) inDouble = true;
                else if (c == '{') depth++;
                else if (c == '}') depth--;
            }
        }
        return depth <= 0;
    }

    private static ProxyNode buildNodeFromYamlFlow(String subscriptionId, String flowMap) {
        Map<String, String> top = parseTopLevelFlowMap(flowMap);
        String name = unquoteYaml(top.get("name"));
        String type = normalizeProtocolType(unquoteYaml(top.get("type")));
        String server = unquoteYaml(top.get("server"));
        int port = parseValidPort(unquoteYaml(top.get("port")));
        if (type.isEmpty() || isPlaceholderServer(server) || port < 1) return null;

        String rawProxyUrl = synthesizeRawProxyUrlIfSupported(
            type,
            server,
            port,
            unquoteYaml(top.get("username")),
            unquoteYaml(top.get("password")),
            isTruthy(unquoteYaml(top.get("tls")))
        );
        String id = computeDeterministicNodeId(subscriptionId, type, server, port, name);
        return new ProxyNode(
            id, subscriptionId, name, type, server, port, rawProxyUrl, flowMap,
            LATENCY_UNTESTED, -1, "", "", "", "", "", "", "", 0L
        );
    }

    private static ProxyNode buildNodeFromYamlBlockLines(String subscriptionId, List<String> lines) {
        if (lines == null || lines.isEmpty()) return null;
        String name = "";
        String type = "";
        String server = "";
        int port = -1;
        String username = "";
        String password = "";
        boolean tls = false;

        StringBuilder blockSb = new StringBuilder();
        for (String line : lines) {
            if (blockSb.length() > 0) blockSb.append('\n');
            blockSb.append(line);
            if (!line.startsWith(" ") && !line.startsWith("\t") && !line.startsWith("-")) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = unquoteYaml(line.substring(0, colon).trim()).toLowerCase(Locale.ROOT);
                    String v = stripInlineYamlComment(line.substring(colon + 1)).trim();
                    v = unquoteYaml(v);
                    if ("name".equals(k)) name = v;
                    else if ("type".equals(k)) type = normalizeProtocolType(v);
                    else if ("server".equals(k)) server = v;
                    else if ("port".equals(k)) port = parseValidPort(v);
                    else if ("username".equals(k)) username = v;
                    else if ("password".equals(k)) password = v;
                    else if ("tls".equals(k)) tls = isTruthy(v);
                }
            }
        }
        if (type.isEmpty() || isPlaceholderServer(server) || port < 1) return null;

        String rawProxyUrl = synthesizeRawProxyUrlIfSupported(type, server, port, username, password, tls);
        String id = computeDeterministicNodeId(subscriptionId, type, server, port, name);
        return new ProxyNode(
            id, subscriptionId, name, type, server, port, rawProxyUrl, blockSb.toString(),
            LATENCY_UNTESTED, -1, "", "", "", "", "", "", "", 0L
        );
    }

    private static String synthesizeRawProxyUrlIfSupported(
        String type,
        String server,
        int port,
        String username,
        String password,
        boolean tls
    ) {
        if (tls) return "";
        if (!"http".equals(type) && !"socks5".equals(type)) return "";
        return new VeilProxyTunnel.ProxyEndpoint(type, server, port, username, password).rawNormalized;
    }

    private static Map<String, String> parseTopLevelFlowMap(String flow) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (flow == null) return map;
        String s = flow.trim();
        if (s.startsWith("{")) s = s.substring(1);
        if (s.endsWith("}")) s = s.substring(0, s.length() - 1);

        List<String> entries = splitFlowCommaRespectingNesting(s);
        for (String entry : entries) {
            int colon = findTopLevelColon(entry);
            if (colon <= 0) continue;
            String k = unquoteYaml(entry.substring(0, colon).trim()).toLowerCase(Locale.ROOT);
            String v = entry.substring(colon + 1).trim();
            map.put(k, v);
        }
        return map;
    }

    private static List<String> splitFlowCommaRespectingNesting(String s) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        int brace = 0;
        int bracket = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inSingle) {
                cur.append(c);
                if (c == '\'') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '\'') {
                        cur.append('\'');
                        i++;
                    } else {
                        inSingle = false;
                    }
                }
            } else if (inDouble) {
                cur.append(c);
                if (c == '\\' && i + 1 < s.length()) {
                    cur.append(s.charAt(++i));
                } else if (c == '"') {
                    inDouble = false;
                }
            } else {
                if (c == '\'' && canStartFlowQuote(s, i)) inSingle = true;
                else if (c == '"' && canStartFlowQuote(s, i)) inDouble = true;
                else if (c == '{') brace++;
                else if (c == '}') brace = Math.max(0, brace - 1);
                else if (c == '[') bracket++;
                else if (c == ']') bracket = Math.max(0, bracket - 1);
                else if (c == ',' && brace == 0 && bracket == 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    continue;
                }
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    private static int findTopLevelColon(String s) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '\'') i++;
                    else inSingle = false;
                }
            } else if (inDouble) {
                if (c == '\\') i++;
                else if (c == '"') inDouble = false;
            } else {
                if (c == '\'' && canStartFlowQuote(s, i)) inSingle = true;
                else if (c == '"' && canStartFlowQuote(s, i)) inDouble = true;
                else if (c == ':' && (i + 1 >= s.length() || s.charAt(i + 1) == ' ' || s.charAt(i + 1) == '\t')) {
                    return i;
                }
            }
        }
        return s.indexOf(':');
    }

    /**
     * Rewrites the {@code name} field of a single proxy's YAML block (flow or block style)
     * so Mihomo listeners can reference an unambiguous ASCII identifier.
     */
    public static String rewriteClashYamlName(String clashYamlBlock, String newName) {
        String safeName = yamlQuote(newName == null ? "veil_node" : newName);
        if (clashYamlBlock == null || clashYamlBlock.trim().isEmpty()) {
            return "name: " + safeName;
        }
        String trimmed = clashYamlBlock.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            String inner = trimmed.substring(1, trimmed.length() - 1);
            List<String> entries = splitFlowCommaRespectingNesting(inner);
            StringBuilder sb = new StringBuilder("{name: ").append(safeName);
            for (String e : entries) {
                int colon = findTopLevelColon(e);
                if (colon <= 0) continue;
                String k = unquoteYaml(e.substring(0, colon).trim()).toLowerCase(Locale.ROOT);
                if ("name".equals(k)) continue;
                sb.append(", ").append(e.trim());
            }
            sb.append('}');
            return sb.toString();
        }

        String[] lines = trimmed.split("\\r?\\n");
        StringBuilder sb = new StringBuilder();
        sb.append("name: ").append(safeName);
        boolean skippingTopNameContinuation = false;
        for (String line : lines) {
            if (line.trim().isEmpty()) {
                continue;
            }
            boolean isTopLevel = !line.startsWith(" ") && !line.startsWith("\t") && !line.startsWith("-");
            if (isTopLevel) {
                skippingTopNameContinuation = false;
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = unquoteYaml(line.substring(0, colon).trim());
                    if ("name".equalsIgnoreCase(k)) {
                        String valPart = stripInlineYamlComment(line.substring(colon + 1)).trim();
                        if (valPart.isEmpty() || valPart.startsWith("|") || valPart.startsWith(">")) {
                            skippingTopNameContinuation = true;
                        }
                        continue;
                    }
                }
            } else if (skippingTopNameContinuation) {
                continue;
            }
            sb.append('\n').append(line);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ URI Scheme Parsers

    public static ProxyNode parseProxyLink(String subscriptionId, String rawLine) {
        if (rawLine == null) return null;
        String line = rawLine.trim();
        if (line.isEmpty()) return null;
        int schemeIdx = line.indexOf("://");
        if (schemeIdx <= 0) return null;
        String scheme = line.substring(0, schemeIdx).trim().toLowerCase(Locale.ROOT);
        if ("http".equals(scheme) || "https".equals(scheme)
            || "socks5".equals(scheme) || "socks5h".equals(scheme) || "socks".equals(scheme)) {
            return parseHttpOrSocksNode(subscriptionId, scheme, line);
        } else if ("ss".equals(scheme)) {
            return parseSsNode(subscriptionId, line);
        } else if ("vmess".equals(scheme)) {
            return parseVmessNode(subscriptionId, line);
        } else if ("vless".equals(scheme)) {
            return parseVlessNode(subscriptionId, line);
        } else if ("trojan".equals(scheme)) {
            return parseTrojanNode(subscriptionId, line);
        } else if ("hysteria2".equals(scheme) || "hy2".equals(scheme)) {
            return parseHysteria2Node(subscriptionId, line);
        } else if ("tuic".equals(scheme)) {
            return parseTuicNode(subscriptionId, line);
        }
        return null;
    }

    private static ProxyNode parseHttpOrSocksNode(String subscriptionId, String scheme, String line) {
        String name = "";
        String work = line;
        int hash = work.indexOf('#');
        if (hash >= 0) {
            name = urlDecodeUtf8(work.substring(hash + 1));
            work = work.substring(0, hash);
        }
        boolean isHttpsProxy = "https".equals(scheme);
        String body = work.substring(scheme.length() + 3);
        int q = body.indexOf('?');
        if (q >= 0) body = body.substring(0, q);
        int slash = body.indexOf('/');
        if (slash >= 0) body = body.substring(0, slash);

        String user = "";
        String pass = "";
        String hostPort = body;
        int at = body.lastIndexOf('@');
        if (at >= 0) {
            String ui = body.substring(0, at);
            hostPort = body.substring(at + 1);
            int c = ui.indexOf(':');
            if (c >= 0) {
                user = urlDecodeUtf8(ui.substring(0, c));
                pass = urlDecodeUtf8(ui.substring(c + 1));
            } else {
                user = urlDecodeUtf8(ui);
            }
        }
        String[] hp = splitHostPort(hostPort);
        if (hp == null) return null;
        String server = hp[0];
        int port = parseValidPort(hp[1]);
        if (isPlaceholderServer(server) || port < 1) return null;

        String normType = isHttpsProxy ? "http" : ("http".equals(scheme) ? "http" : "socks5");
        if (name.isEmpty()) name = server + ":" + port;
        String rawProxyUrl = isHttpsProxy
            ? ""
            : new VeilProxyTunnel.ProxyEndpoint(normType, server, port, user, pass).rawNormalized;

        StringBuilder yaml = new StringBuilder();
        yaml.append("name: ").append(yamlQuote(name)).append('\n');
        yaml.append("type: ").append(normType).append('\n');
        yaml.append("server: ").append(yamlQuote(server)).append('\n');
        yaml.append("port: ").append(port);
        if (!user.isEmpty()) yaml.append('\n').append("username: ").append(yamlQuote(user));
        if (!pass.isEmpty()) yaml.append('\n').append("password: ").append(yamlQuote(pass));
        if ("socks5".equals(normType)) yaml.append('\n').append("udp: true");
        if (isHttpsProxy) yaml.append('\n').append("tls: true");

        String id = computeDeterministicNodeId(subscriptionId, normType, server, port, name);
        return new ProxyNode(
            id, subscriptionId, name, normType, server, port, rawProxyUrl, yaml.toString(),
            LATENCY_UNTESTED, -1, "", "", "", "", "", "", "", 0L
        );
    }

    private static ProxyNode parseSsNode(String subscriptionId, String line) {
        String rest = line.substring("ss://".length());
        String name = "";
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            name = urlDecodeUtf8(rest.substring(hash + 1));
            rest = rest.substring(0, hash);
        }
        Map<String, String> query = Collections.emptyMap();
        int qIdx = rest.indexOf('?');
        if (qIdx >= 0) {
            query = parseQueryParams(rest.substring(qIdx + 1));
            rest = rest.substring(0, qIdx);
        }
        if (rest.endsWith("/")) {
            rest = rest.substring(0, rest.length() - 1);
        }

        String method = "";
        String password = "";
        String server = "";
        int port = -1;

        int at = rest.lastIndexOf('@');
        if (at >= 0) {
            // SIP002: base64(method:password)@host:port or plain method:password@host:port
            String userInfo = rest.substring(0, at);
            String hostPort = rest.substring(at + 1);
            String[] hp = splitHostPort(hostPort);
            if (hp == null) return null;
            server = hp[0];
            port = parseValidPort(hp[1]);

            String decodedUi = userInfo.contains(":") ? userInfo : decodeBase64Utf8(userInfo);
            if (!decodedUi.contains(":")) {
                String urlDec = urlDecodeUtf8(userInfo);
                decodedUi = urlDec.contains(":") ? urlDec : decodeBase64Utf8(urlDec);
            }
            int colon = decodedUi.indexOf(':');
            if (colon <= 0) return null;
            method = decodedUi.substring(0, colon);
            password = decodedUi.substring(colon + 1);
        } else {
            // Legacy: base64(method:password@host:port)
            String decoded = decodeBase64Utf8(rest);
            int decAt = decoded.lastIndexOf('@');
            if (decAt <= 0) return null;
            String mp = decoded.substring(0, decAt);
            String hostPort = decoded.substring(decAt + 1);
            int colon = mp.indexOf(':');
            if (colon <= 0) return null;
            method = mp.substring(0, colon);
            password = mp.substring(colon + 1);
            String[] hp = splitHostPort(hostPort);
            if (hp == null) return null;
            server = hp[0];
            port = parseValidPort(hp[1]);
        }

        if (isPlaceholderServer(server) || port < 1 || method.isEmpty()) return null;
        if (name.isEmpty()) name = server + ":" + port;

        StringBuilder yaml = new StringBuilder();
        yaml.append("name: ").append(yamlQuote(name)).append('\n');
        yaml.append("type: ss\n");
        yaml.append("server: ").append(yamlQuote(server)).append('\n');
        yaml.append("port: ").append(port).append('\n');
        yaml.append("cipher: ").append(yamlQuote(method)).append('\n');
        yaml.append("password: ").append(yamlQuote(password)).append('\n');
        yaml.append("udp: true");

        String pluginRaw = query.get("plugin");
        if (pluginRaw != null && !pluginRaw.isEmpty()) {
            String[] pluginParts = pluginRaw.split(";");
            String pluginName = pluginParts[0].trim();
            if ("obfs-local".equals(pluginName) || "simple-obfs".equals(pluginName)) {
                pluginName = "obfs";
            }
            if (!pluginName.isEmpty()) {
                yaml.append('\n').append("plugin: ").append(yamlQuote(pluginName));
                if (pluginParts.length > 1) {
                    yaml.append('\n').append("plugin-opts:");
                    for (int k = 1; k < pluginParts.length; k++) {
                        String part = pluginParts[k].trim();
                        if (part.isEmpty()) continue;
                        int eq = part.indexOf('=');
                        if (eq > 0) {
                            String pk = part.substring(0, eq).trim();
                            String pv = part.substring(eq + 1).trim();
                            if ("obfs".equals(pk)) pk = "mode";
                            if ("obfs-host".equals(pk)) pk = "host";
                            if ("tls".equalsIgnoreCase(pk) || "mux".equalsIgnoreCase(pk)) {
                                yaml.append("\n  ").append(pk.toLowerCase(Locale.ROOT)).append(": ").append(isTruthy(pv));
                            } else {
                                yaml.append("\n  ").append(pk).append(": ").append(yamlQuote(pv));
                            }
                        } else if ("tls".equalsIgnoreCase(part) || "mux".equalsIgnoreCase(part)) {
                            yaml.append("\n  ").append(part.toLowerCase(Locale.ROOT)).append(": true");
                        }
                    }
                }
            }
        }

        String id = computeDeterministicNodeId(subscriptionId, "ss", server, port, name);
        return new ProxyNode(
            id, subscriptionId, name, "ss", server, port, "", yaml.toString(),
            LATENCY_UNTESTED, -1, "", "", "", "", "", "", "", 0L
        );
    }

    private static ProxyNode parseVmessNode(String subscriptionId, String line) {
        String b64 = line.substring("vmess://".length()).trim();
        int hash = b64.indexOf('#');
        if (hash >= 0) b64 = b64.substring(0, hash);
        String jsonStr = decodeBase64Utf8(b64);
        if (jsonStr.isEmpty() || !jsonStr.trim().startsWith("{")) {
            if (line.contains("@")) {
                return parseVmessAuthorityUri(subscriptionId, line);
            }
            return null;
        }
        try {
            JSONObject obj = new JSONObject(jsonStr);
            String server = obj.optString("add", "").trim();
            int port = parseValidPort(String.valueOf(obj.opt("port")));
            String uuid = obj.optString("id", "").trim();
            if (isPlaceholderServer(server) || port < 1 || uuid.isEmpty()) return null;

            String name = obj.optString("ps", "").trim();
            if (name.isEmpty()) name = server + ":" + port;
            int aid = 0;
            try {
                aid = Integer.parseInt(String.valueOf(obj.opt("aid")).trim());
            } catch (Exception ignored) {}
            String cipher = obj.optString("scy", "").trim();
            if (cipher.isEmpty()) cipher = "auto";
            String net = obj.optString("net", "tcp").trim().toLowerCase(Locale.ROOT);
            String host = obj.optString("host", "").trim();
            String path = obj.optString("path", "").trim();
            String tls = obj.optString("tls", "").trim().toLowerCase(Locale.ROOT);
            String sni = obj.optString("sni", "").trim();
            String fp = obj.optString("fp", "").trim();
            String alpn = obj.optString("alpn", "").trim();
            boolean allowInsecure = isTruthy(String.valueOf(obj.opt("allowInsecure")))
                || isTruthy(String.valueOf(obj.opt("insecure")))
                || isTruthy(String.valueOf(obj.opt("skip-cert-verify")));

            boolean useTls = "tls".equals(tls) || "1".equals(tls) || "true".equals(tls);
            String servername = !sni.isEmpty() ? sni : host;

            StringBuilder yaml = new StringBuilder();
            yaml.append("name: ").append(yamlQuote(name)).append('\n');
            yaml.append("type: vmess\n");
            yaml.append("server: ").append(yamlQuote(server)).append('\n');
            yaml.append("port: ").append(port).append('\n');
            yaml.append("uuid: ").append(yamlQuote(uuid)).append('\n');
            yaml.append("alterId: ").append(Math.max(0, aid)).append('\n');
            yaml.append("cipher: ").append(yamlQuote(cipher)).append('\n');
            yaml.append("udp: true");
            if (useTls) {
                yaml.append("\ntls: true");
                if (!servername.isEmpty()) {
                    yaml.append("\nservername: ").append(yamlQuote(servername));
                }
                if (allowInsecure) {
                    yaml.append("\nskip-cert-verify: true");
                }
            }
            if (!fp.isEmpty()) {
                yaml.append("\nclient-fingerprint: ").append(yamlQuote(fp));
            }
            appendAlpnYaml(yaml, alpn);
            appendTransportYaml(yaml, net, path, host, "");

            String id = computeDeterministicNodeId(subscriptionId, "vmess", server, port, name);
            return new ProxyNode(
                id, subscriptionId, name, "vmess", server, port, "", yaml.toString(),
                LATENCY_UNTESTED, -1, "", "", "", "", "", "", "", 0L
            );
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static ProxyNode parseVmessAuthorityUri(String subscriptionId, String line) {
        UriParts p = parseAuthorityUri("vmess://", line);
        if (p == null || p.userInfo.isEmpty()) return null;
        String security = p.query.getOrDefault("security", "").toLowerCase(Locale.ROOT);
        String encryption = p.query.getOrDefault("encryption", "auto");
        if (encryption.isEmpty()) encryption = "auto";
        String sni = p.query.getOrDefault("sni", "");
        String fp = p.query.getOrDefault("fp", "");
        String net = p.query.getOrDefault("type", "tcp").toLowerCase(Locale.ROOT);
        String path = p.query.getOrDefault("path", "");
        String host = p.query.getOrDefault("host", "");
        String serviceName = p.query.getOrDefault("serviceName", "");
        String alpn = p.query.getOrDefault("alpn", "");
        boolean insecure = isQueryInsecure(p.query);

        StringBuilder yaml = new StringBuilder();
        yaml.append("name: ").append(yamlQuote(p.name)).append('\n');
        yaml.append("type: vmess\n");
        yaml.append("server: ").append(yamlQuote(p.server)).append('\n');
        yaml.append("port: ").append(p.port).append('\n');
        yaml.append("uuid: ").append(yamlQuote(p.userInfo)).append('\n');
        yaml.append("alterId: 0\n");
        yaml.append("cipher: ").append(yamlQuote(encryption)).append('\n');
        yaml.append("udp: true");
        if ("tls".equals(security)) {
            yaml.append("\ntls: true");
            if (!sni.isEmpty()) yaml.append("\nservername: ").append(yamlQuote(sni));
            if (insecure) yaml.append("\nskip-cert-verify: true");
        }
        if (!fp.isEmpty()) yaml.append("\nclient-fingerprint: ").append(yamlQuote(fp));
        appendAlpnYaml(yaml, alpn);
        appendTransportYaml(yaml, net, path, host, serviceName);

        String id = computeDeterministicNodeId(subscriptionId, "vmess", p.server, p.port, p.name);
        return new ProxyNode(
            id, subscriptionId, p.name, "vmess", p.server, p.port, "", yaml.toString(),
            LATENCY_UNTESTED, -1, "", "", "", "", "", "", "", 0L
        );
    }

    private static ProxyNode parseVlessNode(String subscriptionId, String line) {
        UriParts p = parseAuthorityUri("vless://", line);
        if (p == null || p.userInfo.isEmpty()) return null;

        String uuid = p.userInfo;
        String security = p.query.getOrDefault("security", "").toLowerCase(Locale.ROOT);
        String sni = p.query.getOrDefault("sni", "");
        String fp = p.query.getOrDefault("fp", "");
        String flow = p.query.getOrDefault("flow", "");
        String pbk = p.query.getOrDefault("pbk", "");
        String sid = p.query.getOrDefault("sid", "");
        String net = p.query.getOrDefault("type", "tcp").toLowerCase(Locale.ROOT);
        String path = p.query.getOrDefault("path", "");
        String host = p.query.getOrDefault("host", "");
        String serviceName = p.query.getOrDefault("serviceName", "");
        String alpn = p.query.getOrDefault("alpn", "");
        boolean insecure = isQueryInsecure(p.query);

        boolean isReality = "reality".equals(security) || !pbk.isEmpty();
        boolean useTls = "tls".equals(security) || isReality;
        if (isReality && fp.isEmpty()) {
            fp = "chrome";
        }

        StringBuilder yaml = new StringBuilder();
        yaml.append("name: ").append(yamlQuote(p.name)).append('\n');
        yaml.append("type: vless\n");
        yaml.append("server: ").append(yamlQuote(p.server)).append('\n');
        yaml.append("port: ").append(p.port).append('\n');
        yaml.append("uuid: ").append(yamlQuote(uuid)).append('\n');
        yaml.append("udp: true");
        if (useTls) {
            yaml.append("\ntls: true");
        }
        if (!flow.isEmpty()) {
            yaml.append("\nflow: ").append(yamlQuote(flow));
        }
        if (!sni.isEmpty()) {
            yaml.append("\nservername: ").append(yamlQuote(sni));
        }
        if (!fp.isEmpty()) {
            yaml.append("\nclient-fingerprint: ").append(yamlQuote(fp));
        }
        if (insecure) {
            yaml.append("\nskip-cert-verify: true");
        }
        if (isReality) {
            yaml.append("\nreality-opts:");
            yaml.append("\n  public-key: ").append(yamlQuote(pbk));
            if (!sid.isEmpty()) {
                yaml.append("\n  short-id: ").append(yamlQuote(sid));
            }
        }
        appendAlpnYaml(yaml, alpn);
        appendTransportYaml(yaml, net, path, host, serviceName);

        String id = computeDeterministicNodeId(subscriptionId, "vless", p.server, p.port, p.name);
        return new ProxyNode(
            id, subscriptionId, p.name, "vless", p.server, p.port, "", yaml.toString(),
            LATENCY_UNTESTED, -1, "", "", "", "", "", "", "", 0L
        );
    }

    private static ProxyNode parseTrojanNode(String subscriptionId, String line) {
        UriParts p = parseAuthorityUri("trojan://", line);
        if (p == null || p.userInfo.isEmpty()) return null;

        String sni = p.query.getOrDefault("sni", p.query.getOrDefault("peer", ""));
        String fp = p.query.getOrDefault("fp", "");
        String net = p.query.getOrDefault("type", "tcp").toLowerCase(Locale.ROOT);
        String path = p.query.getOrDefault("path", "");
        String host = p.query.getOrDefault("host", "");
        String serviceName = p.query.getOrDefault("serviceName", "");
        String alpn = p.query.getOrDefault("alpn", "");
        boolean insecure = isQueryInsecure(p.query);

        StringBuilder yaml = new StringBuilder();
        yaml.append("name: ").append(yamlQuote(p.name)).append('\n');
        yaml.append("type: trojan\n");
        yaml.append("server: ").append(yamlQuote(p.server)).append('\n');
        yaml.append("port: ").append(p.port).append('\n');
        yaml.append("password: ").append(yamlQuote(p.userInfo)).append('\n');
        yaml.append("udp: true");
        if (!sni.isEmpty()) {
            yaml.append("\nsni: ").append(yamlQuote(sni));
        }
        if (insecure) {
            yaml.append("\nskip-cert-verify: true");
        }
        if (!fp.isEmpty()) {
            yaml.append("\nclient-fingerprint: ").append(yamlQuote(fp));
        }
        appendAlpnYaml(yaml, alpn);
        appendTransportYaml(yaml, net, path, host, serviceName);

        String id = computeDeterministicNodeId(subscriptionId, "trojan", p.server, p.port, p.name);
        return new ProxyNode(
            id, subscriptionId, p.name, "trojan", p.server, p.port, "", yaml.toString(),
            LATENCY_UNTESTED, -1, "", "", "", "", "", "", "", 0L
        );
    }

    private static ProxyNode parseHysteria2Node(String subscriptionId, String line) {
        String prefix = line.toLowerCase(Locale.ROOT).startsWith("hy2://") ? "hy2://" : "hysteria2://";
        UriParts p = parseAuthorityUri(prefix, line);
        if (p == null || p.userInfo.isEmpty()) return null;

        String sni = p.query.getOrDefault("sni", "");
        String obfs = p.query.getOrDefault("obfs", "");
        String obfsPass = p.query.getOrDefault("obfs-password", "");
        String alpn = p.query.getOrDefault("alpn", "");
        String mport = p.query.getOrDefault("mport", p.query.getOrDefault("ports", ""));
        String pinSha256 = p.query.getOrDefault("pinSHA256", "");
        boolean insecure = isQueryInsecure(p.query);

        StringBuilder yaml = new StringBuilder();
        yaml.append("name: ").append(yamlQuote(p.name)).append('\n');
        yaml.append("type: hysteria2\n");
        yaml.append("server: ").append(yamlQuote(p.server)).append('\n');
        yaml.append("port: ").append(p.port).append('\n');
        yaml.append("password: ").append(yamlQuote(p.userInfo)).append('\n');
        yaml.append("udp: true");
        if (!sni.isEmpty()) {
            yaml.append("\nsni: ").append(yamlQuote(sni));
        }
        if (!obfs.isEmpty() && !"none".equalsIgnoreCase(obfs)) {
            yaml.append("\nobfs: ").append(yamlQuote(obfs));
            if (!obfsPass.isEmpty()) {
                yaml.append("\nobfs-password: ").append(yamlQuote(obfsPass));
            }
        }
        if (!mport.isEmpty()) {
            yaml.append("\nports: ").append(yamlQuote(mport));
        }
        if (!pinSha256.isEmpty()) {
            yaml.append("\nfingerprint: ").append(yamlQuote(pinSha256));
        }
        if (insecure) {
            yaml.append("\nskip-cert-verify: true");
        }
        appendAlpnYaml(yaml, alpn);

        String id = computeDeterministicNodeId(subscriptionId, "hysteria2", p.server, p.port, p.name);
        return new ProxyNode(
            id, subscriptionId, p.name, "hysteria2", p.server, p.port, "", yaml.toString(),
            LATENCY_UNTESTED, -1, "", "", "", "", "", "", "", 0L
        );
    }

    private static ProxyNode parseTuicNode(String subscriptionId, String line) {
        UriParts p = parseAuthorityUri("tuic://", line);
        if (p == null || p.userInfo.isEmpty()) return null;

        String uuid = p.userInfo;
        String password = "";
        int colon = p.userInfo.indexOf(':');
        if (colon > 0) {
            uuid = p.userInfo.substring(0, colon);
            password = p.userInfo.substring(colon + 1);
        }
        String sni = p.query.getOrDefault("sni", "");
        String cc = p.query.getOrDefault("congestion_control", p.query.getOrDefault("congestion-controller", ""));
        String udpRelay = p.query.getOrDefault("udp_relay_mode", p.query.getOrDefault("udp-relay-mode", ""));
        String alpn = p.query.getOrDefault("alpn", "");
        boolean disableSni = isTruthy(p.query.get("disable_sni")) || isTruthy(p.query.get("disable-sni"));
        boolean insecure = isQueryInsecure(p.query);

        StringBuilder yaml = new StringBuilder();
        yaml.append("name: ").append(yamlQuote(p.name)).append('\n');
        yaml.append("type: tuic\n");
        yaml.append("server: ").append(yamlQuote(p.server)).append('\n');
        yaml.append("port: ").append(p.port).append('\n');
        yaml.append("uuid: ").append(yamlQuote(uuid)).append('\n');
        yaml.append("udp: true");
        if (!password.isEmpty()) {
            yaml.append("\npassword: ").append(yamlQuote(password));
        }
        if (!sni.isEmpty()) {
            yaml.append("\nsni: ").append(yamlQuote(sni));
        }
        if (!cc.isEmpty()) {
            yaml.append("\ncongestion-controller: ").append(yamlQuote(cc));
        }
        if (!udpRelay.isEmpty()) {
            yaml.append("\nudp-relay-mode: ").append(yamlQuote(udpRelay));
        }
        if (disableSni) {
            yaml.append("\ndisable-sni: true");
        }
        if (insecure) {
            yaml.append("\nskip-cert-verify: true");
        }
        appendAlpnYaml(yaml, alpn);

        String id = computeDeterministicNodeId(subscriptionId, "tuic", p.server, p.port, p.name);
        return new ProxyNode(
            id, subscriptionId, p.name, "tuic", p.server, p.port, "", yaml.toString(),
            LATENCY_UNTESTED, -1, "", "", "", "", "", "", "", 0L
        );
    }

    private static boolean isQueryInsecure(Map<String, String> query) {
        if (query == null || query.isEmpty()) return false;
        return isTruthy(query.get("allowInsecure"))
            || isTruthy(query.get("allow_insecure"))
            || isTruthy(query.get("insecure"))
            || isTruthy(query.get("skip-cert-verify"));
    }

    private static void appendAlpnYaml(StringBuilder yaml, String alpn) {
        if (alpn == null || alpn.trim().isEmpty()) return;
        String[] parts = alpn.split(",");
        List<String> items = new ArrayList<String>();
        for (String part : parts) {
            String t = part.trim();
            if (!t.isEmpty()) items.add(t);
        }
        if (items.isEmpty()) return;
        yaml.append("\nalpn:");
        for (String item : items) {
            yaml.append("\n  - ").append(yamlQuote(item));
        }
    }

    private static void appendTransportYaml(
        StringBuilder yaml,
        String net,
        String path,
        String host,
        String serviceName
    ) {
        if ("ws".equals(net)) {
            yaml.append("\nnetwork: ws");
            if (!path.isEmpty() || !host.isEmpty()) {
                yaml.append("\nws-opts:");
                if (!path.isEmpty()) {
                    yaml.append("\n  path: ").append(yamlQuote(path));
                }
                if (!host.isEmpty()) {
                    yaml.append("\n  headers:");
                    yaml.append("\n    Host: ").append(yamlQuote(host));
                }
            }
        } else if ("grpc".equals(net)) {
            yaml.append("\nnetwork: grpc");
            String svc = !serviceName.isEmpty() ? serviceName : path;
            if (!svc.isEmpty()) {
                yaml.append("\ngrpc-opts:");
                yaml.append("\n  grpc-service-name: ").append(yamlQuote(svc));
            }
        } else if ("h2".equals(net)) {
            yaml.append("\nnetwork: h2");
            if (!path.isEmpty() || !host.isEmpty()) {
                yaml.append("\nh2-opts:");
                if (!path.isEmpty()) {
                    yaml.append("\n  path: ").append(yamlQuote(path));
                }
                if (!host.isEmpty()) {
                    yaml.append("\n  host:");
                    yaml.append("\n    - ").append(yamlQuote(host));
                }
            }
        } else if ("http".equals(net)) {
            yaml.append("\nnetwork: http");
            if (!path.isEmpty() || !host.isEmpty()) {
                yaml.append("\nhttp-opts:");
                if (!path.isEmpty()) {
                    yaml.append("\n  path:");
                    yaml.append("\n    - ").append(yamlQuote(path));
                }
                if (!host.isEmpty()) {
                    yaml.append("\n  headers:");
                    yaml.append("\n    Host:");
                    yaml.append("\n      - ").append(yamlQuote(host));
                }
            }
        }
    }

    private static final class UriParts {
        final String userInfo;
        final String server;
        final int port;
        final Map<String, String> query;
        final String name;

        UriParts(String userInfo, String server, int port, Map<String, String> query, String name) {
            this.userInfo = userInfo;
            this.server = server;
            this.port = port;
            this.query = query;
            this.name = name;
        }
    }

    private static UriParts parseAuthorityUri(String schemePrefix, String line) {
        if (line == null || line.length() <= schemePrefix.length()) return null;
        String rest = line.substring(schemePrefix.length());
        String name = "";
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            name = urlDecodeUtf8(rest.substring(hash + 1));
            rest = rest.substring(0, hash);
        }
        Map<String, String> query = new HashMap<String, String>();
        int qIdx = rest.indexOf('?');
        if (qIdx >= 0) {
            query = parseQueryParams(rest.substring(qIdx + 1));
            rest = rest.substring(0, qIdx);
        }
        int at = rest.lastIndexOf('@');
        if (at <= 0) return null;
        String userInfo = urlDecodeUtf8(rest.substring(0, at));
        String hostPort = rest.substring(at + 1);
        if (hostPort.endsWith("/")) hostPort = hostPort.substring(0, hostPort.length() - 1);
        String[] hp = splitHostPort(hostPort);
        if (hp == null) return null;
        String server = hp[0];
        int port = parseValidPort(hp[1]);
        if (isPlaceholderServer(server) || port < 1) return null;
        if (name.isEmpty()) name = server + ":" + port;
        return new UriParts(userInfo, server, port, query, name);
    }

    private static Map<String, String> parseQueryParams(String q) {
        Map<String, String> map = new HashMap<String, String>();
        if (q == null || q.isEmpty()) return map;
        String[] pairs = q.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = urlDecodeUtf8(pair.substring(0, eq));
                String v = urlDecodeUtf8(pair.substring(eq + 1));
                map.put(k, v);
            } else if (!pair.isEmpty()) {
                map.put(urlDecodeUtf8(pair), "");
            }
        }
        return map;
    }

    // ------------------------------------------------------------------ Helpers

    public static boolean isPlaceholderServer(String server) {
        if (server == null) return true;
        String s = server.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.isEmpty()) return true;
        if ("127.0.0.1".equals(s)
            || "0.0.0.0".equals(s)
            || "localhost".equals(s)
            || "localhost.localdomain".equals(s)
            || "::1".equals(s)
            || "::".equals(s)
            || "0:0:0:0:0:0:0:1".equals(s)
            || "0:0:0:0:0:0:0:0".equals(s)) {
            return true;
        }
        return s.startsWith("127.");
    }

    public static String normalizeProtocolType(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("hy2".equals(s)) return "hysteria2";
        if ("socks".equals(s) || "socks5h".equals(s)) return "socks5";
        return s;
    }

    private static String[] splitHostPort(String hostPort) {
        if (hostPort == null) return null;
        String s = hostPort.trim();
        Matcher m = SAFE_HOST_SPLIT.matcher(s);
        if (m.matches()) {
            return new String[] { m.group(1), m.group(2) };
        }
        int colon = s.lastIndexOf(':');
        if (colon <= 0 || s.indexOf(':') != colon) return null;
        return new String[] { s.substring(0, colon).trim(), s.substring(colon + 1).trim() };
    }

    private static int parseValidPort(String s) {
        if (s == null || s.trim().isEmpty()) return -1;
        try {
            int p = Integer.parseInt(s.trim());
            return (p >= 1 && p <= 65535) ? p : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static boolean isTruthy(String v) {
        if (v == null) return false;
        String s = v.trim().toLowerCase(Locale.ROOT);
        return "1".equals(s) || "true".equals(s) || "yes".equals(s);
    }

    private static int countLeadingSpaces(String line) {
        int c = 0;
        while (c < line.length() && (line.charAt(c) == ' ' || line.charAt(c) == '\t')) {
            c++;
        }
        return c;
    }

    private static String stripInlineYamlComment(String val) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < val.length(); i++) {
            char c = val.charAt(i);
            if (inSingle) {
                if (c == '\'') inSingle = false;
            } else if (inDouble) {
                if (c == '\\') i++;
                else if (c == '"') inDouble = false;
            } else {
                if (c == '\'') inSingle = true;
                else if (c == '"') inDouble = true;
                else if (c == '#' && (i == 0 || val.charAt(i - 1) == ' ' || val.charAt(i - 1) == '\t')) {
                    return val.substring(0, i);
                }
            }
        }
        return val;
    }

    private static String unquoteYaml(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() >= 2) {
            if (t.startsWith("\"") && t.endsWith("\"")) {
                return t.substring(1, t.length() - 1)
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\");
            }
            if (t.startsWith("'") && t.endsWith("'")) {
                return t.substring(1, t.length() - 1).replace("''", "'");
            }
        }
        return t;
    }

    public static String yamlQuote(String s) {
        String v = s == null ? "" : s;
        String escaped = v.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "")
            .replace("\n", " ");
        return "\"" + escaped + "\"";
    }

    private static String urlDecodeUtf8(String s) {
        if (s == null || s.isEmpty()) return "";
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Throwable ignored) {
            return s;
        }
    }

    public static String decodeBase64Utf8(String raw) {
        if (raw == null) return "";
        String clean = raw.replaceAll("\\s+", "")
            .replace('-', '+')
            .replace('_', '/');
        if (clean.isEmpty()) return "";
        int rem = clean.length() % 4;
        if (rem == 2) clean += "==";
        else if (rem == 3) clean += "=";
        else if (rem == 1) return "";
        try {
            byte[] bytes = java.util.Base64.getDecoder().decode(clean);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String computeDeterministicNodeId(
        String subscriptionId,
        String type,
        String server,
        int port,
        String name
    ) {
        String raw = (subscriptionId == null ? "" : subscriptionId)
            + "|" + type + "|" + server + "|" + port + "|" + (name == null ? "" : name);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(String.format(Locale.US, "%02x", digest[i] & 0xFF));
            }
            return hex.toString();
        } catch (Throwable ignored) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    public static String formatBytesCompact(long bytes) {
        if (bytes < 0L) return "-";
        double b = bytes;
        if (b < 1024) return bytes + "B";
        if (b < 1024 * 1024) return String.format(Locale.US, "%.1fKB", b / 1024.0);
        if (b < 1024.0 * 1024.0 * 1024.0) return String.format(Locale.US, "%.1fMB", b / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.1fGB", b / (1024.0 * 1024.0 * 1024.0));
    }

    private static String readBodyUtf8(InputStream in, int maxBytes) throws IOException {
        if (in == null) return "";
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                if (total + n > maxBytes) {
                    throw new IOException("订阅响应超过 " + (maxBytes / (1024 * 1024)) + "MB 安全限制");
                }
                out.write(buf, 0, n);
                total += n;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private void postMain(Runnable r) {
        if (r == null) return;
        if (mMainHandler != null) {
            try {
                mMainHandler.post(r);
                return;
            } catch (Throwable ignored) {}
        }
        r.run();
    }

    private static String describeThrowable(Throwable t) {
        if (t == null) return "unknown";
        String m = t.getMessage();
        return (m == null || m.trim().isEmpty()) ? t.getClass().getSimpleName() : m.trim();
    }

    public void shutdown() {
        mShutDown = true;
        synchronized (mSaveDebounceLock) {
            if (mPendingSaveTask != null) {
                mPendingSaveTask.cancel(false);
                mPendingSaveTask = null;
            }
        }
        if (mDirty) {
            mDirty = false;
            saveSync();
        }
        try { mSaveScheduler.shutdownNow(); } catch (Throwable ignored) {}
        try { mExecutor.shutdownNow(); } catch (Throwable ignored) {}
    }
}
