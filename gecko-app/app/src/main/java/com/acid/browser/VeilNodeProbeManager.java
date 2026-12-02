package com.acid.browser;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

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
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Real End-to-End Node Latency &amp; IP Purity Probe Engine for Veil Browser Phase 3A.3.
 *
 * <p>Routes all probe traffic strictly through each node's actual proxy port
 * ({@link VeilProxyTunnel} for {@code http}/{@code socks5}; ephemeral multi-listener
 * {@link VeilMihomoEngine.BatchProbeSession} for {@code ss}/{@code vmess}/{@code vless}/
 * {@code trojan}/{@code hysteria2}/{@code tuic}).
 *
 * <p>IP Purity Dual-Source APIs (keyless):
 * <ol>
 *   <li>Primary: {@code https://api.ipquery.io/?format=json}</li>
 *   <li>Fallback: {@code http://ip-api.com/json/?fields=status,country,countryCode,city,isp,org,as,hosting,proxy,mobile,query}</li>
 * </ol>
 */
public final class VeilNodeProbeManager {

    private static final String TAG = "VeilNodeProbe";
    public static final int LATENCY_TIMEOUT_MS = 4_500;
    public static final int PURITY_TIMEOUT_MS = 8_000;
    public static final int LATENCY_CONCURRENCY = 8;
    public static final int PURITY_CONCURRENCY = 2;
    private static final long PURITY_THROTTLE_MS = 250L;
    private static final long DELAY_TASK_HARD_TIMEOUT_MS = LATENCY_TIMEOUT_MS + 3_500L;
    private static final long DIRECT_LATENCY_TASK_HARD_TIMEOUT_MS = (LATENCY_TIMEOUT_MS * 2L) + 2_000L;
    private static final long PURITY_TASK_HARD_TIMEOUT_MS = (PURITY_TIMEOUT_MS * 2L) + 4_000L;

    public static final String URL_DELAY_TEST_204 = "http://cp.cloudflare.com/generate_204";
    public static final String URL_CF_204 = "https://cp.cloudflare.com/generate_204";
    public static final String URL_GSTATIC_204 = "https://www.gstatic.com/generate_204";
    public static final String URL_IPQUERY = "https://api.ipquery.io/?format=json";
    public static final String URL_IPAPI =
        "http://ip-api.com/json/?fields=status,country,countryCode,city,isp,org,as,hosting,proxy,mobile,query";

    public static final class PurityResult {
        public final boolean ok;
        public final int score; // 0..100, or -1 on error
        public final String label;
        public final String exitIp;
        public final String countryCode;
        public final String countryName;
        public final String city;
        public final String isp;
        public final String timezone;
        public final String riskSummary;
        public final String source;
        public final String error;

        public PurityResult(
            boolean ok,
            int score,
            String label,
            String exitIp,
            String countryCode,
            String countryName,
            String city,
            String isp,
            String timezone,
            String riskSummary,
            String source,
            String error
        ) {
            this.ok = ok;
            this.score = score;
            this.label = label == null ? "" : label;
            this.exitIp = exitIp == null ? "" : exitIp;
            this.countryCode = countryCode == null ? "" : countryCode.toUpperCase(Locale.ROOT);
            this.countryName = countryName == null ? "" : countryName;
            this.city = city == null ? "" : city;
            this.isp = isp == null ? "" : isp;
            this.timezone = timezone == null ? "" : timezone;
            this.riskSummary = riskSummary == null ? "" : riskSummary;
            this.source = source == null ? "" : source;
            this.error = error == null ? "" : error;
        }
    }

    public interface ProbeProgressListener {
        void onProgress(int completed, int total, VeilProxySubscriptionManager.ProxyNode latestNode);
        void onFinished(boolean cancelled, String summaryMessage);
    }

    private final VeilProxySubscriptionManager mSubManager;
    private final VeilMihomoEngine mMihomoEngine;
    private final Handler mMainHandler;
    private final ExecutorService mBatchExecutor;
    private volatile AtomicBoolean mCurrentCancelFlag = null;
    private volatile ExecutorService mCurrentWorkerPool = null;
    private volatile VeilMihomoEngine.BatchDelaySession mActiveDelaySession = null;
    private volatile VeilMihomoEngine.BatchProbeSession mActiveProbeSession = null;
    private final Set<VeilProxyTunnel> mActiveDirectTunnels =
        Collections.newSetFromMap(new ConcurrentHashMap<VeilProxyTunnel, Boolean>());
    private volatile boolean mShutDown = false;

    public VeilNodeProbeManager(
        VeilProxySubscriptionManager subManager,
        VeilMihomoEngine mihomoEngine
    ) {
        mSubManager = subManager;
        mMihomoEngine = mihomoEngine;
        Handler h = null;
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) h = new Handler(looper);
        } catch (Throwable ignored) {}
        mMainHandler = h;
        mBatchExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "veil-probe-coord");
                t.setDaemon(true);
                return t;
            }
        });
    }

    public void cancelCurrentProbe() {
        AtomicBoolean flag = mCurrentCancelFlag;
        if (flag != null) {
            flag.set(true);
        }
        VeilMihomoEngine.BatchDelaySession delaySess = mActiveDelaySession;
        if (delaySess != null) {
            try { delaySess.close(); } catch (Throwable ignored) {}
        }
        VeilMihomoEngine.BatchProbeSession probeSess = mActiveProbeSession;
        if (probeSess != null) {
            try { probeSess.close(); } catch (Throwable ignored) {}
        }
        for (VeilProxyTunnel t : new ArrayList<VeilProxyTunnel>(mActiveDirectTunnels)) {
            try { t.close(); } catch (Throwable ignored) {}
        }
        mActiveDirectTunnels.clear();
        ExecutorService pool = mCurrentWorkerPool;
        if (pool != null) {
            try { pool.shutdownNow(); } catch (Throwable ignored) {}
        }
    }

    public boolean isProbing() {
        AtomicBoolean flag = mCurrentCancelFlag;
        return flag != null && !flag.get();
    }

    // ------------------------------------------------------------------ Pure Static Scoring & Geo Helpers

    public static PurityResult evaluateIpQueryJson(String jsonStr) {
        if (jsonStr == null || jsonStr.trim().isEmpty()) {
            return new PurityResult(false, -1, "", "", "", "", "", "", "", "", "ipquery.io", "Empty JSON");
        }
        try {
            JSONObject root = new JSONObject(jsonStr);
            String ip = root.optString("ip", "").trim();
            if (ip.isEmpty()) {
                return new PurityResult(false, -1, "", "", "", "", "", "", "", "", "ipquery.io", "Missing ip field");
            }
            JSONObject ispObj = root.optJSONObject("isp");
            JSONObject locObj = root.optJSONObject("location");
            JSONObject riskObj = root.optJSONObject("risk");

            String ispName = ispObj != null ? ispObj.optString("isp", "").trim() : "";
            String orgName = ispObj != null ? ispObj.optString("org", "").trim() : "";
            String asn = ispObj != null ? ispObj.optString("asn", "").trim() : "";
            String finalIsp = !ispName.isEmpty() ? ispName : (!orgName.isEmpty() ? orgName : asn);

            String country = locObj != null ? locObj.optString("country", "").trim() : "";
            String cc = locObj != null ? locObj.optString("country_code", "").trim().toUpperCase(Locale.ROOT) : "";
            String city = locObj != null ? locObj.optString("city", "").trim() : "";
            String tz = locObj != null ? locObj.optString("timezone", "").trim() : "";

            boolean isMobile = riskObj != null && riskObj.optBoolean("is_mobile", false);
            boolean isVpn = riskObj != null && riskObj.optBoolean("is_vpn", false);
            boolean isTor = riskObj != null && riskObj.optBoolean("is_tor", false);
            boolean isProxy = riskObj != null && riskObj.optBoolean("is_proxy", false);
            boolean isDc = riskObj != null && riskObj.optBoolean("is_datacenter", false);
            int riskScore = riskObj != null ? Math.max(0, Math.min(100, riskObj.optInt("risk_score", 0))) : 0;

            int score = 100;
            score -= Math.round(riskScore * 0.6f);
            if (isTor) score -= 65;
            if (isProxy) score -= 25;
            if (isVpn) score -= 20;
            if (isDc) score -= 42;
            if (isMobile && !isTor && !isProxy && !isDc) score += 5;
            score = Math.max(0, Math.min(100, score));

            String label = classifyPurityLabel(score, isMobile);
            List<String> flags = new ArrayList<String>();
            if (isMobile) flags.add("Mobile");
            if (isDc) flags.add("DC");
            if (isVpn) flags.add("VPN");
            if (isProxy) flags.add("Proxy");
            if (isTor) flags.add("Tor");
            if (flags.isEmpty()) flags.add("Clean");
            String riskSummary = String.join("/", flags) + " · risk:" + riskScore + " (ipquery)";

            return new PurityResult(
                true, score, label, ip, cc, country, city, finalIsp, tz, riskSummary, "ipquery.io", ""
            );
        } catch (Throwable t) {
            return new PurityResult(false, -1, "", "", "", "", "", "", "", "", "ipquery.io", describeThrowable(t));
        }
    }

    public static PurityResult evaluateIpApiJson(String jsonStr) {
        if (jsonStr == null || jsonStr.trim().isEmpty()) {
            return new PurityResult(false, -1, "", "", "", "", "", "", "", "", "ip-api.com", "Empty JSON");
        }
        try {
            JSONObject root = new JSONObject(jsonStr);
            String status = root.optString("status", "").trim();
            if (!"success".equalsIgnoreCase(status)) {
                String msg = root.optString("message", "ip-api failed");
                return new PurityResult(false, -1, "", "", "", "", "", "", "", "", "ip-api.com", msg);
            }
            String ip = root.optString("query", "").trim();
            if (ip.isEmpty()) {
                return new PurityResult(false, -1, "", "", "", "", "", "", "", "", "ip-api.com", "Missing query IP");
            }
            String country = root.optString("country", "").trim();
            String cc = root.optString("countryCode", "").trim().toUpperCase(Locale.ROOT);
            String city = root.optString("city", "").trim();
            String ispName = root.optString("isp", "").trim();
            String orgName = root.optString("org", "").trim();
            String finalIsp = !ispName.isEmpty() ? ispName : orgName;

            boolean isMobile = root.optBoolean("mobile", false);
            boolean isProxy = root.optBoolean("proxy", false);
            boolean isHosting = root.optBoolean("hosting", false);

            int score = 95;
            if (isHosting) score -= 41;
            if (isProxy) score -= 32;
            if (isMobile && !isHosting && !isProxy) score = 96;
            if (!isHosting && !isProxy && !isMobile && looksLikeCloudOrg(finalIsp + " " + orgName)) {
                score -= 26;
            }
            score = Math.max(0, Math.min(100, score));

            String label = classifyPurityLabel(score, isMobile);
            List<String> flags = new ArrayList<String>();
            if (isMobile) flags.add("Mobile");
            if (isHosting) flags.add("Hosting");
            if (isProxy) flags.add("Proxy");
            if (flags.isEmpty()) flags.add("Clean");
            String riskSummary = String.join("/", flags) + " (ip-api)";

            return new PurityResult(
                true, score, label, ip, cc, country, city, finalIsp, "", riskSummary, "ip-api.com", ""
            );
        } catch (Throwable t) {
            return new PurityResult(false, -1, "", "", "", "", "", "", "", "", "ip-api.com", describeThrowable(t));
        }
    }

    private static boolean looksLikeCloudOrg(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String low = text.toLowerCase(Locale.ROOT);
        return low.contains("amazon") || low.contains("aws")
            || low.contains("google cloud") || low.contains("digitalocean")
            || low.contains("vultr") || low.contains("hetzner")
            || low.contains("ovh") || low.contains("linode")
            || low.contains("akamai") || low.contains("cloudflare")
            || low.contains("alibaba") || low.contains("tencent")
            || low.contains("datacenter");
    }

    public static String classifyPurityLabel(int score, boolean isMobile) {
        if (score >= 90) {
            return isMobile ? "移动网络" : "原生住宅";
        } else if (score >= 65) {
            return "较纯净/商宽";
        } else if (score >= 35) {
            return "机房IP";
        } else {
            return "高危脏IP";
        }
    }

    public static String countryFlagEmoji(String countryCode) {
        if (countryCode == null) return "";
        String cc = countryCode.trim().toUpperCase(Locale.ROOT);
        if (cc.length() != 2) return "";
        char c1 = cc.charAt(0);
        char c2 = cc.charAt(1);
        if (c1 < 'A' || c1 > 'Z' || c2 < 'A' || c2 > 'Z') return "";
        int cp1 = 0x1F1E6 + (c1 - 'A');
        int cp2 = 0x1F1E6 + (c2 - 'A');
        return new String(Character.toChars(cp1)) + new String(Character.toChars(cp2));
    }

    /**
     * Suggests a matching {@link VeilContainerEnv} preset ID based on probed country &amp; timezone.
     * Returns {@code null} when no regional preset closely matches.
     */
    public static String suggestPresetForCountry(String countryCode, String timezone) {
        String cc = countryCode == null ? "" : countryCode.trim().toUpperCase(Locale.ROOT);
        String tz = timezone == null ? "" : timezone.trim().toLowerCase(Locale.ROOT);
        if ("US".equals(cc)) {
            if (tz.contains("los_angeles") || tz.contains("phoenix") || tz.contains("denver")
                || tz.contains("anchorage") || tz.contains("pacific")) {
                return VeilContainerEnv.PRESET_US_WEST;
            }
            return VeilContainerEnv.PRESET_US_EN;
        }
        if ("GB".equals(cc) || "UK".equals(cc)) return VeilContainerEnv.PRESET_UK_EN;
        if ("JP".equals(cc)) return VeilContainerEnv.PRESET_JP_JA;
        if ("CA".equals(cc)) return VeilContainerEnv.PRESET_CA_EN;
        if ("AU".equals(cc)) return VeilContainerEnv.PRESET_AU_EN;
        if ("CN".equals(cc)) return VeilContainerEnv.PRESET_CN_ZH;
        return null;
    }

    // ------------------------------------------------------------------ Single-Node Synchronous Probes

    public static long measureLatencyThroughLocalPort(int localPort) {
        if (localPort <= 0) return VeilProxySubscriptionManager.LATENCY_FAILED;
        Proxy localProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", localPort));
        String[] urls = new String[] { URL_DELAY_TEST_204, URL_GSTATIC_204 };
        for (String u : urls) {
            HttpURLConnection conn = null;
            long t0 = System.currentTimeMillis();
            try {
                conn = (HttpURLConnection) new URL(u).openConnection(localProxy);
                conn.setConnectTimeout(LATENCY_TIMEOUT_MS);
                conn.setReadTimeout(LATENCY_TIMEOUT_MS);
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Connection", "close");
                int code = conn.getResponseCode();
                drainSmallBody(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                if (code >= 200 && code < 400) {
                    return Math.max(1L, System.currentTimeMillis() - t0);
                }
            } catch (Throwable ignored) {
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }
        return VeilProxySubscriptionManager.LATENCY_FAILED;
    }

    public static PurityResult probePurityThroughLocalPort(int localPort) {
        if (localPort <= 0) {
            return new PurityResult(false, -1, "", "", "", "", "", "", "", "", "", "Invalid proxy port");
        }
        Proxy localProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", localPort));

        String errPrimary = "";
        try {
            String body = httpGetViaProxy(URL_IPQUERY, localProxy, PURITY_TIMEOUT_MS);
            PurityResult res = evaluateIpQueryJson(body);
            if (res.ok) return res;
            errPrimary = res.error;
        } catch (Throwable t) {
            errPrimary = describeThrowable(t);
        }

        try {
            String body = httpGetViaProxy(URL_IPAPI, localProxy, PURITY_TIMEOUT_MS);
            PurityResult res = evaluateIpApiJson(body);
            if (res.ok) return res;
            return new PurityResult(
                false, -1, "", "", "", "", "", "", "", "", "ip-api.com",
                errPrimary.isEmpty() ? res.error : (errPrimary + " / " + res.error)
            );
        } catch (Throwable t) {
            return new PurityResult(
                false, -1, "", "", "", "", "", "", "", "", "ip-api.com",
                errPrimary.isEmpty() ? describeThrowable(t) : (errPrimary + " / " + describeThrowable(t))
            );
        }
    }

    private static String httpGetViaProxy(String urlStr, Proxy proxy, int timeoutMs) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection(proxy);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setUseCaches(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json,text/plain,*/*");
            conn.setRequestProperty("User-Agent", "curl/8.5.0");
            int code = conn.getResponseCode();
            String body = readSmallBody(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            return body;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    // ------------------------------------------------------------------ Single & Batch Node Probe Orchestration

    public void probeSingleNodeAsync(
        final VeilProxySubscriptionManager.ProxyNode node,
        final boolean includePurity,
        final ProbeProgressListener listener
    ) {
        if (node == null) return;
        probeNodesAsync(Collections.singletonList(node), false, includePurity, listener);
    }

    public void probeLatencyBatchAsync(
        final List<VeilProxySubscriptionManager.ProxyNode> nodes,
        final ProbeProgressListener listener
    ) {
        probeNodesAsync(nodes, true, false, listener);
    }

    public void probePurityBatchAsync(
        final List<VeilProxySubscriptionManager.ProxyNode> nodes,
        final ProbeProgressListener listener
    ) {
        probeNodesAsync(nodes, true, true, listener);
    }

    private void probeNodesAsync(
        final List<VeilProxySubscriptionManager.ProxyNode> inputNodes,
        final boolean includeLatency,
        final boolean includePurity,
        final ProbeProgressListener listener
    ) {
        if (mShutDown || inputNodes == null || inputNodes.isEmpty()) {
            if (listener != null) {
                postMain(new Runnable() {
                    @Override
                    public void run() {
                        listener.onFinished(false, "没有可探测的节点");
                    }
                });
            }
            return;
        }
        cancelCurrentProbe();
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        mCurrentCancelFlag = cancelFlag;
        final List<VeilProxySubscriptionManager.ProxyNode> nodes =
            new ArrayList<VeilProxySubscriptionManager.ProxyNode>(inputNodes);

        mBatchExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    runProbeBatchSync(nodes, includeLatency, includePurity, cancelFlag, listener);
                } finally {
                    if (mCurrentCancelFlag == cancelFlag) {
                        mCurrentCancelFlag = null;
                    }
                }
            }
        });
    }

    private void runProbeBatchSync(
        final List<VeilProxySubscriptionManager.ProxyNode> allNodes,
        final boolean includeLatency,
        final boolean includePurity,
        final AtomicBoolean cancelFlag,
        final ProbeProgressListener listener
    ) {
        final int total = allNodes.size();
        final AtomicInteger completed = new AtomicInteger(0);
        final AtomicInteger okCount = new AtomicInteger(0);

        List<VeilProxySubscriptionManager.ProxyNode> directNodes =
            new ArrayList<VeilProxySubscriptionManager.ProxyNode>();
        List<VeilProxySubscriptionManager.ProxyNode> mihomoNodes =
            new ArrayList<VeilProxySubscriptionManager.ProxyNode>();

        for (VeilProxySubscriptionManager.ProxyNode n : allNodes) {
            if (n.isDirectTunnelSupported()) directNodes.add(n);
            else mihomoNodes.add(n);
        }

        int concurrency = includePurity ? PURITY_CONCURRENCY : LATENCY_CONCURRENCY;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "veil-probe-worker");
                t.setDaemon(true);
                return t;
            }
        });
        mCurrentWorkerPool = pool;

        try {
            // 1. Direct HTTP / SOCKS5 nodes (zero Mihomo overhead)
            if (!directNodes.isEmpty() && !cancelFlag.get()) {
                List<SubmittedProbe> submitted = new ArrayList<SubmittedProbe>(directNodes.size());
                for (int i = 0; i < directNodes.size(); i++) {
                    final VeilProxySubscriptionManager.ProxyNode node = directNodes.get(i);
                    final int idx = i;
                    final AtomicBoolean finalized = new AtomicBoolean(false);
                    Future<Void> f = pool.submit(new Callable<Void>() {
                        @Override
                        public Void call() {
                            if (cancelFlag.get()) return null;
                            if (includePurity && idx > 0) {
                                sleepQuietly(PURITY_THROTTLE_MS);
                            }
                            if (cancelFlag.get()) return null;
                            VeilProxyTunnel tunnel = null;
                            try {
                                VeilProxyTunnel.ProxyEndpoint ep =
                                    VeilProxyTunnel.ProxyEndpoint.parse(node.rawProxyUrl);
                                if (ep == null) {
                                    if (includeLatency) {
                                        node.latencyMs = VeilProxySubscriptionManager.LATENCY_FAILED;
                                    }
                                    node.checkedAt = System.currentTimeMillis();
                                } else {
                                    tunnel = new VeilProxyTunnel(ep);
                                    mActiveDirectTunnels.add(tunnel);
                                    if (cancelFlag.get()) return null;
                                    boolean ok = probePortAndUpdateNode(
                                        node, tunnel.getPort(), includeLatency, includePurity
                                    );
                                    if (ok) okCount.incrementAndGet();
                                }
                            } catch (Throwable t) {
                                if (includeLatency) {
                                    node.latencyMs = VeilProxySubscriptionManager.LATENCY_FAILED;
                                }
                                node.checkedAt = System.currentTimeMillis();
                            } finally {
                                if (tunnel != null) {
                                    mActiveDirectTunnels.remove(tunnel);
                                    tunnel.close();
                                }
                            }
                            if (finalized.compareAndSet(false, true)) {
                                notifyProgress(listener, completed.incrementAndGet(), total, node);
                            }
                            return null;
                        }
                    });
                    submitted.add(new SubmittedProbe(node, f, finalized));
                }
                long directTimeout = includePurity ? PURITY_TASK_HARD_TIMEOUT_MS : DIRECT_LATENCY_TASK_HARD_TIMEOUT_MS;
                awaitFuturesWithTimeout(submitted, directTimeout, includeLatency, cancelFlag, completed, total, listener);
                if (mSubManager != null) {
                    mSubManager.updateNodesProbeResults(directNodes);
                }
            }

            // 2. Non-HTTP/SOCKS5 nodes via Mihomo
            if (!mihomoNodes.isEmpty() && !cancelFlag.get()) {
                if (!includePurity) {
                    // Fast batch latency via native Mihomo external-controller (/proxies/<name>/delay)
                    for (int offset = 0;
                         offset < mihomoNodes.size() && !cancelFlag.get();
                         offset += VeilMihomoEngine.MAX_DELAY_BATCH_NODES) {
                        int end = Math.min(mihomoNodes.size(), offset + VeilMihomoEngine.MAX_DELAY_BATCH_NODES);
                        List<VeilProxySubscriptionManager.ProxyNode> chunk =
                            new ArrayList<VeilProxySubscriptionManager.ProxyNode>(mihomoNodes.subList(offset, end));
                        probeDelayChunk(chunk, cancelFlag, pool, completed, total, okCount, listener);
                    }
                } else {
                    // Single or batch purity probe via ephemeral multi-listener BatchProbeSession
                    for (int offset = 0;
                         offset < mihomoNodes.size() && !cancelFlag.get();
                         offset += VeilMihomoEngine.MAX_BATCH_NODES) {
                        int end = Math.min(mihomoNodes.size(), offset + VeilMihomoEngine.MAX_BATCH_NODES);
                        List<VeilProxySubscriptionManager.ProxyNode> chunk =
                            new ArrayList<VeilProxySubscriptionManager.ProxyNode>(mihomoNodes.subList(offset, end));
                        probePurityChunk(chunk, includeLatency, true, cancelFlag, pool, completed, total, okCount, listener);
                    }
                }
            }
        } finally {
            if (mCurrentWorkerPool == pool) {
                mCurrentWorkerPool = null;
            }
            pool.shutdownNow();
        }

        final boolean cancelled = cancelFlag.get();
        final String msg = cancelled
            ? AcidLocale.tr("已取消探测 (已完成 ") + completed.get() + "/" + total + ")"
            : AcidLocale.tr("探测完成: ") + okCount.get() + "/" + total + AcidLocale.tr(" 个节点可用");
        if (listener != null) {
            postMain(new Runnable() {
                @Override
                public void run() {
                    listener.onFinished(cancelled, msg);
                }
            });
        }
    }

    private void probeDelayChunk(
        final List<VeilProxySubscriptionManager.ProxyNode> chunk,
        final AtomicBoolean cancelFlag,
        final ExecutorService pool,
        final AtomicInteger completed,
        final int total,
        final AtomicInteger okCount,
        final ProbeProgressListener listener
    ) {
        if (cancelFlag.get() || chunk == null || chunk.isEmpty()) return;

        if (mMihomoEngine == null || !mMihomoEngine.isBinaryAvailable()) {
            markChunkFailed(chunk, true, cancelFlag, completed, total, listener);
            return;
        }

        VeilMihomoEngine.BatchDelaySession session = null;
        try {
            session = mMihomoEngine.startBatchDelaySession(chunk);
            mActiveDelaySession = session;
            if (cancelFlag.get()) {
                session.close();
                return;
            }
        } catch (Throwable t) {
            if (cancelFlag.get()) return;
            if (chunk.size() == 1) {
                Log.w(TAG, "Broken node YAML isolated in batch delay: " + chunk.get(0).name, t);
                markChunkFailed(chunk, true, cancelFlag, completed, total, listener);
                return;
            }
            Log.w(TAG, "BatchDelaySession failed for " + chunk.size() + " nodes; binary-splitting", t);
            int mid = chunk.size() / 2;
            probeDelayChunk(
                new ArrayList<VeilProxySubscriptionManager.ProxyNode>(chunk.subList(0, mid)),
                cancelFlag, pool, completed, total, okCount, listener
            );
            probeDelayChunk(
                new ArrayList<VeilProxySubscriptionManager.ProxyNode>(chunk.subList(mid, chunk.size())),
                cancelFlag, pool, completed, total, okCount, listener
            );
            return;
        }

        final VeilMihomoEngine.BatchDelaySession activeSession = session;
        try {
            List<SubmittedProbe> submitted = new ArrayList<SubmittedProbe>(chunk.size());
            for (final VeilProxySubscriptionManager.ProxyNode node : chunk) {
                if (cancelFlag.get()) break;
                final AtomicBoolean finalized = new AtomicBoolean(false);
                Future<Void> f = pool.submit(new Callable<Void>() {
                    @Override
                    public Void call() {
                        if (cancelFlag.get()) return null;
                        long delay = activeSession.queryDelayMs(node.id, URL_DELAY_TEST_204, LATENCY_TIMEOUT_MS);
                        node.latencyMs = delay;
                        node.checkedAt = System.currentTimeMillis();
                        if (delay >= 0) {
                            okCount.incrementAndGet();
                        }
                        if (finalized.compareAndSet(false, true)) {
                            notifyProgress(listener, completed.incrementAndGet(), total, node);
                        }
                        return null;
                    }
                });
                submitted.add(new SubmittedProbe(node, f, finalized));
            }
            awaitFuturesWithTimeout(
                submitted, DELAY_TASK_HARD_TIMEOUT_MS, true, cancelFlag, completed, total, listener
            );
            if (mSubManager != null) {
                mSubManager.updateNodesProbeResults(chunk);
            }
        } finally {
            if (mActiveDelaySession == activeSession) {
                mActiveDelaySession = null;
            }
            activeSession.close();
        }
    }

    private void probePurityChunk(
        final List<VeilProxySubscriptionManager.ProxyNode> chunk,
        final boolean includeLatency,
        final boolean includePurity,
        final AtomicBoolean cancelFlag,
        final ExecutorService pool,
        final AtomicInteger completed,
        final int total,
        final AtomicInteger okCount,
        final ProbeProgressListener listener
    ) {
        if (cancelFlag.get() || chunk == null || chunk.isEmpty()) return;

        if (mMihomoEngine == null || !mMihomoEngine.isBinaryAvailable()) {
            markChunkFailed(chunk, includeLatency, cancelFlag, completed, total, listener);
            return;
        }

        VeilMihomoEngine.BatchProbeSession session = null;
        try {
            session = mMihomoEngine.startBatchProbeSession(chunk);
            mActiveProbeSession = session;
            if (cancelFlag.get()) {
                session.close();
                return;
            }
        } catch (Throwable t) {
            if (cancelFlag.get()) return;
            if (chunk.size() == 1) {
                Log.w(TAG, "Broken node YAML isolated in purity probe: " + chunk.get(0).name, t);
                markChunkFailed(chunk, includeLatency, cancelFlag, completed, total, listener);
                return;
            }
            Log.w(TAG, "BatchProbeSession failed for " + chunk.size() + " nodes; binary-splitting", t);
            int mid = chunk.size() / 2;
            probePurityChunk(
                new ArrayList<VeilProxySubscriptionManager.ProxyNode>(chunk.subList(0, mid)),
                includeLatency, includePurity, cancelFlag, pool, completed, total, okCount, listener
            );
            probePurityChunk(
                new ArrayList<VeilProxySubscriptionManager.ProxyNode>(chunk.subList(mid, chunk.size())),
                includeLatency, includePurity, cancelFlag, pool, completed, total, okCount, listener
            );
            return;
        }

        final VeilMihomoEngine.BatchProbeSession activeSession = session;
        try {
            List<SubmittedProbe> submitted = new ArrayList<SubmittedProbe>(chunk.size());
            for (int i = 0; i < chunk.size(); i++) {
                if (cancelFlag.get()) break;
                final VeilProxySubscriptionManager.ProxyNode node = chunk.get(i);
                final int idx = i;
                final int localPort = activeSession.getPortForNode(node.id);
                final AtomicBoolean finalized = new AtomicBoolean(false);
                Future<Void> f = pool.submit(new Callable<Void>() {
                    @Override
                    public Void call() {
                        if (cancelFlag.get()) return null;
                        if (includePurity && idx > 0) {
                            sleepQuietly(PURITY_THROTTLE_MS);
                        }
                        if (cancelFlag.get()) return null;
                        boolean ok = probePortAndUpdateNode(node, localPort, includeLatency, includePurity);
                        if (ok) okCount.incrementAndGet();
                        if (finalized.compareAndSet(false, true)) {
                            notifyProgress(listener, completed.incrementAndGet(), total, node);
                        }
                        return null;
                    }
                });
                submitted.add(new SubmittedProbe(node, f, finalized));
            }
            awaitFuturesWithTimeout(
                submitted, PURITY_TASK_HARD_TIMEOUT_MS, includeLatency, cancelFlag, completed, total, listener
            );
            if (mSubManager != null) {
                mSubManager.updateNodesProbeResults(chunk);
            }
        } finally {
            if (mActiveProbeSession == activeSession) {
                mActiveProbeSession = null;
            }
            activeSession.close();
        }
    }

    private void markChunkFailed(
        List<VeilProxySubscriptionManager.ProxyNode> chunk,
        boolean markLatencyFailed,
        AtomicBoolean cancelFlag,
        AtomicInteger completed,
        int total,
        ProbeProgressListener listener
    ) {
        if (chunk == null || chunk.isEmpty()) return;
        for (VeilProxySubscriptionManager.ProxyNode n : chunk) {
            if (cancelFlag.get()) break;
            if (markLatencyFailed) {
                n.latencyMs = VeilProxySubscriptionManager.LATENCY_FAILED;
            }
            n.checkedAt = System.currentTimeMillis();
            notifyProgress(listener, completed.incrementAndGet(), total, n);
        }
        if (mSubManager != null) {
            mSubManager.updateNodesProbeResults(chunk);
        }
    }

    private static final class SubmittedProbe {
        final VeilProxySubscriptionManager.ProxyNode node;
        final Future<Void> future;
        final AtomicBoolean finalized;

        SubmittedProbe(
            VeilProxySubscriptionManager.ProxyNode node,
            Future<Void> future,
            AtomicBoolean finalized
        ) {
            this.node = node;
            this.future = future;
            this.finalized = finalized;
        }
    }

    private void awaitFuturesWithTimeout(
        List<SubmittedProbe> submitted,
        long perTaskTimeoutMs,
        boolean markLatencyFailedOnTimeout,
        AtomicBoolean cancelFlag,
        AtomicInteger completed,
        int total,
        ProbeProgressListener listener
    ) {
        for (SubmittedProbe sp : submitted) {
            if (cancelFlag.get()) {
                sp.future.cancel(true);
                continue;
            }
            long deadline = System.currentTimeMillis() + perTaskTimeoutMs;
            while (!cancelFlag.get()) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0L) {
                    sp.future.cancel(true);
                    if (sp.finalized.compareAndSet(false, true)) {
                        if (markLatencyFailedOnTimeout) {
                            sp.node.latencyMs = VeilProxySubscriptionManager.LATENCY_FAILED;
                        }
                        sp.node.checkedAt = System.currentTimeMillis();
                        notifyProgress(listener, completed.incrementAndGet(), total, sp.node);
                    }
                    break;
                }
                try {
                    sp.future.get(Math.min(remaining, 250L), TimeUnit.MILLISECONDS);
                    break;
                } catch (TimeoutException te) {
                    // Re-check cancelFlag and remaining budget
                } catch (Throwable t) {
                    if (!cancelFlag.get() && sp.finalized.compareAndSet(false, true)) {
                        if (markLatencyFailedOnTimeout) {
                            sp.node.latencyMs = VeilProxySubscriptionManager.LATENCY_FAILED;
                        }
                        sp.node.checkedAt = System.currentTimeMillis();
                        notifyProgress(listener, completed.incrementAndGet(), total, sp.node);
                    }
                    break;
                }
            }
            if (cancelFlag.get() && !sp.future.isDone()) {
                sp.future.cancel(true);
            }
        }
    }

    private static boolean probePortAndUpdateNode(
        VeilProxySubscriptionManager.ProxyNode node,
        int localPort,
        boolean includeLatency,
        boolean includePurity
    ) {
        if (node == null) return false;
        boolean ok = false;
        if (includeLatency) {
            long ms = measureLatencyThroughLocalPort(localPort);
            node.latencyMs = ms;
            ok = ms >= 0;
        }
        if (includePurity) {
            long t0 = System.currentTimeMillis();
            PurityResult purity = probePurityThroughLocalPort(localPort);
            if (purity.ok) {
                ok = true;
                node.purityScore = purity.score;
                node.purityLabel = purity.label;
                node.exitIp = purity.exitIp;
                node.countryCode = purity.countryCode;
                node.city = purity.city;
                node.isp = purity.isp;
                node.timezone = purity.timezone;
                node.riskSummary = purity.riskSummary;
                if (!includeLatency && node.latencyMs < 0) {
                    node.latencyMs = Math.max(1L, System.currentTimeMillis() - t0);
                }
            } else if (!includeLatency && node.latencyMs < 0) {
                long ms = measureLatencyThroughLocalPort(localPort);
                node.latencyMs = ms;
            }
        }
        node.checkedAt = System.currentTimeMillis();
        return ok;
    }

    /**
     * Runs a synchronous connectivity &amp; exit-IP probe for a {@link VeilProxySubscriptionManager.ProxyNode},
     * used by {@link VeilProxyManager#testProxyAsync(String, VeilProxyManager.TestCallback)}.
     */
    public static VeilProxyManager.TestResult probeNodeAsProxyTestSync(
        VeilProxySubscriptionManager.ProxyNode node,
        VeilMihomoEngine engine
    ) {
        if (node == null) {
            return new VeilProxyManager.TestResult(false, 0, 0L, "", "", "", "订阅节点不存在");
        }
        if (node.isDirectTunnelSupported()) {
            VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(node.rawProxyUrl);
            return VeilProxyManager.runProxyProbeSync(ep);
        }
        if (engine == null || !engine.isBinaryAvailable()) {
            return new VeilProxyManager.TestResult(false, 0, 0L, "", "", "", "Mihomo 内核不可用");
        }
        long t0 = System.currentTimeMillis();
        try (VeilMihomoEngine.BatchProbeSession session =
                 engine.startBatchProbeSession(Collections.singletonList(node))) {
            int port = session.getPortForNode(node.id);
            PurityResult pr = probePurityThroughLocalPort(port);
            long ms = System.currentTimeMillis() - t0;
            if (pr.ok) {
                node.purityScore = pr.score;
                node.purityLabel = pr.label;
                node.exitIp = pr.exitIp;
                node.countryCode = pr.countryCode;
                node.city = pr.city;
                node.isp = pr.isp;
                node.timezone = pr.timezone;
                node.riskSummary = pr.riskSummary;
                node.latencyMs = ms;
                node.checkedAt = System.currentTimeMillis();
                return new VeilProxyManager.TestResult(true, 200, ms, pr.exitIp, pr.countryCode, URL_IPQUERY, "");
            }
            long lat = measureLatencyThroughLocalPort(port);
            if (lat >= 0) {
                node.latencyMs = lat;
                node.checkedAt = System.currentTimeMillis();
                return new VeilProxyManager.TestResult(true, 204, lat, "", "", URL_CF_204, "");
            }
            return new VeilProxyManager.TestResult(false, 0, ms, "", "", URL_IPQUERY, pr.error);
        } catch (Throwable t) {
            long ms = System.currentTimeMillis() - t0;
            return new VeilProxyManager.TestResult(false, 0, ms, "", "", "", describeThrowable(t));
        }
    }

    private void notifyProgress(
        final ProbeProgressListener listener,
        final int completed,
        final int total,
        final VeilProxySubscriptionManager.ProxyNode node
    ) {
        if (listener == null) return;
        postMain(new Runnable() {
            @Override
            public void run() {
                listener.onProgress(completed, total, node);
            }
        });
    }

    private static void drainSmallBody(InputStream in) {
        if (in == null) return;
        try {
            byte[] buf = new byte[512];
            int total = 0;
            int n;
            while (total < 4096 && (n = in.read(buf)) != -1) {
                total += n;
            }
        } catch (Throwable ignored) {
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private static String readSmallBody(InputStream in) {
        if (in == null) return "";
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
            byte[] buf = new byte[1024];
            int total = 0;
            int n;
            while (total < 64 * 1024 && (n = in.read(buf)) != -1) {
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

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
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
        cancelCurrentProbe();
        try { mBatchExecutor.shutdownNow(); } catch (Throwable ignored) {}
    }
}
