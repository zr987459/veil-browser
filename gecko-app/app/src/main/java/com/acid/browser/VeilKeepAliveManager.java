package com.acid.browser;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.CookieManager;

import com.ziro.veil.gecko.VeilGeckoRuntime;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Layer-2 Session Keep-Alive Engine ("Container x Site" Scheduled Heartbeat).
 *
 * <p>Persists per-container, per-site heartbeat rules to {@code veil_keepalive.json} and runs a
 * low-power daemon scheduler with ±15% randomized jitter. Each heartbeat:
 * <ol>
 *   <li>Reads cookies strictly from the target container's isolated {@link CookieManager};</li>
 *   <li>Uses the container's {@link VeilContainerEnv.Profile} User-Agent &amp; Accept-Language;</li>
 *   <li>Routes traffic strictly through the container's proxy via {@link VeilProxyTunnel}
 *       (never leaking real IP on invalid/configured proxy);</li>
 *   <li>Performs a lightweight GET (max 16KB body, 10s timeout, same-origin redirects only up to 3 hops,
 *       refusing blind redirects to login pages);</li>
 *   <li>Writes all {@code Set-Cookie} response headers back to the container's isolated
 *       {@link CookieManager} and flushes to disk.</li>
 * </ol>
 */
public final class VeilKeepAliveManager {

    private static final String TAG = "VeilKeepAliveMgr";
    public static final String KEEPALIVE_FILE = "veil_keepalive.json";
    public static final int DEFAULT_INTERVAL_MINUTES = 15;
    public static final int[] ALLOWED_INTERVALS = new int[] { 5, 15, 30, 60 };
    public static final int CONNECT_TIMEOUT_MS = 10_000;
    public static final int READ_TIMEOUT_MS = 10_000;
    public static final int MAX_REDIRECT_HOPS = 3;
    public static final int MAX_BODY_BYTES = 16 * 1024;
    private static final long TICK_INTERVAL_SECONDS = 30L;
    private static final SecureRandom RNG = new SecureRandom();

    public static final class KeepAliveRule {
        public final String id;
        public final String containerId;
        public final String url;
        public final String host;
        public int intervalMinutes;
        public boolean enabled;
        public long lastRunAt;
        public int lastStatusCode;
        public String lastMessage;
        public boolean lastSuccess;
        public long nextRunAt;

        public KeepAliveRule(
            String id,
            String containerId,
            String url,
            String host,
            int intervalMinutes,
            boolean enabled,
            long lastRunAt,
            int lastStatusCode,
            String lastMessage,
            boolean lastSuccess,
            long nextRunAt
        ) {
            this.id = (id == null || id.trim().isEmpty()) ? UUID.randomUUID().toString() : id.trim();
            this.containerId = VeilContainerManager.normalizeContainerId(containerId);
            this.url = url == null ? "" : url.trim();
            String resolvedHost = (host == null || host.trim().isEmpty())
                ? VeilCookieManager.extractRegistrableHost(this.url)
                : host.trim().toLowerCase(Locale.ROOT);
            this.host = resolvedHost;
            this.intervalMinutes = normalizeIntervalMinutes(intervalMinutes);
            this.enabled = enabled;
            this.lastRunAt = Math.max(0L, lastRunAt);
            this.lastStatusCode = lastStatusCode;
            this.lastMessage = lastMessage == null ? "" : lastMessage;
            this.lastSuccess = lastSuccess;
            this.nextRunAt = nextRunAt > 0L ? nextRunAt : (System.currentTimeMillis() + computeJitteredIntervalMs(this.intervalMinutes, RNG.nextDouble()));
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("containerId", containerId);
                o.put("url", url);
                o.put("host", host);
                o.put("intervalMinutes", intervalMinutes);
                o.put("enabled", enabled);
                o.put("lastRunAt", lastRunAt);
                o.put("lastStatusCode", lastStatusCode);
                o.put("lastMessage", lastMessage);
                o.put("lastSuccess", lastSuccess);
                o.put("nextRunAt", nextRunAt);
            } catch (Exception ignored) {}
            return o;
        }

        public static KeepAliveRule fromJson(JSONObject o) {
            if (o == null) return null;
            String url = o.optString("url", "").trim();
            if (url.isEmpty()) return null;
            return new KeepAliveRule(
                o.optString("id", ""),
                o.optString("containerId", VeilContainerManager.DEFAULT_CONTAINER_ID),
                url,
                o.optString("host", ""),
                o.optInt("intervalMinutes", DEFAULT_INTERVAL_MINUTES),
                o.optBoolean("enabled", true),
                o.optLong("lastRunAt", 0L),
                o.optInt("lastStatusCode", 0),
                o.optString("lastMessage", ""),
                o.optBoolean("lastSuccess", false),
                o.optLong("nextRunAt", 0L)
            );
        }
    }

    public static final class HttpKeepAliveResult {
        public final boolean success;
        public final int statusCode;
        public final String finalUrl;
        public final List<String> setCookies;
        public final boolean maybeLoggedOut;
        public final String message;
        public final String error;

        public HttpKeepAliveResult(
            boolean success,
            int statusCode,
            String finalUrl,
            List<String> setCookies,
            boolean maybeLoggedOut,
            String message,
            String error
        ) {
            this.success = success;
            this.statusCode = statusCode;
            this.finalUrl = finalUrl == null ? "" : finalUrl;
            this.setCookies = setCookies == null
                ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<String>(setCookies));
            this.maybeLoggedOut = maybeLoggedOut;
            this.message = message == null ? "" : message;
            this.error = error == null ? "" : error;
        }
    }

    public interface OnKeepAliveChangedListener {
        void onKeepAliveStateChanged();
    }

    private final Context mAppContext;
    private final File mConfigFile;
    private final VeilContainerManager mContainerManager;
    private final VeilProxyManager mProxyManager;
    private volatile VeilProxySubscriptionManager mSubManager;
    private volatile VeilMihomoEngine mMihomoEngine;
    private volatile VeilGeckoRuntime mGeckoRuntime;
    private final Handler mMainHandler;
    private final Object mLock = new Object();
    private final List<KeepAliveRule> mRules = new ArrayList<KeepAliveRule>();
    private final List<OnKeepAliveChangedListener> mListeners = new CopyOnWriteArrayList<OnKeepAliveChangedListener>();
    private final ExecutorService mWorkerExecutor;
    private final ScheduledExecutorService mScheduler;
    private volatile boolean mBackgroundServiceEnabled = false;
    private volatile boolean mShutDown = false;

    public VeilKeepAliveManager(
        Context context,
        VeilContainerManager containerManager,
        VeilProxyManager proxyManager
    ) {
        this(
            context != null ? context.getApplicationContext() : null,
            context != null ? new File(context.getFilesDir(), KEEPALIVE_FILE) : null,
            containerManager,
            proxyManager
        );
    }

    /** Pure-Java testable constructor taking explicit config file. */
    public VeilKeepAliveManager(File configFile, VeilContainerManager containerManager) {
        this(null, configFile, containerManager, null);
    }

    private VeilKeepAliveManager(
        Context appContext,
        File configFile,
        VeilContainerManager containerManager,
        VeilProxyManager proxyManager
    ) {
        mAppContext = appContext;
        mConfigFile = configFile;
        mContainerManager = containerManager;
        mProxyManager = proxyManager;

        Handler h = null;
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) h = new Handler(looper);
        } catch (Throwable ignored) {}
        mMainHandler = h;

        mWorkerExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "veil-keepalive-worker");
                t.setDaemon(true);
                return t;
            }
        });
        mScheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "veil-keepalive-timer");
                t.setDaemon(true);
                return t;
            }
        });

        loadConfig();
        startTimerLoop();
        syncForegroundServiceIfContextAvailable();
    }

    public void setSubscriptionRuntime(
        VeilProxySubscriptionManager subManager,
        VeilMihomoEngine mihomoEngine
    ) {
        mSubManager = subManager;
        mMihomoEngine = mihomoEngine;
    }

    public void setGeckoRuntime(VeilGeckoRuntime geckoRuntime) {
        mGeckoRuntime = geckoRuntime;
    }

    public static String buildCookieHeaderForUrl(
        List<VeilCookieManager.CookieEntry> entries,
        String url
    ) {
        if (entries == null || entries.isEmpty() || url == null || url.trim().isEmpty()) {
            return "";
        }
        String host = "";
        String path = "/";
        boolean isHttps = url.toLowerCase(Locale.ROOT).startsWith("https://");
        try {
            URL u = new URL(url);
            host = u.getHost() != null ? u.getHost().toLowerCase(Locale.ROOT) : "";
            path = (u.getPath() == null || u.getPath().isEmpty()) ? "/" : u.getPath();
        } catch (Throwable t) {
            host = VeilCookieManager.extractRawHost(url);
        }
        if (host.isEmpty()) return "";
        long nowSec = System.currentTimeMillis() / 1000L;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < entries.size(); i++) {
            VeilCookieManager.CookieEntry e = entries.get(i);
            if (e == null || e.name.isEmpty()) continue;
            if (e.secure && !isHttps) continue;
            if (e.expirationDate > 0.0 && e.expirationDate < nowSec) continue;
            String cd = e.domain != null ? e.domain.trim().toLowerCase(Locale.ROOT) : "";
            if (cd.startsWith(".")) cd = cd.substring(1);
            if (!cd.isEmpty() && !host.equals(cd) && !host.endsWith("." + cd)) continue;
            String cp = (e.path != null && !e.path.isEmpty()) ? e.path : "/";
            if (!path.startsWith(cp)) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.name).append('=').append(e.value);
        }
        return sb.toString();
    }

    public static VeilCookieManager.CookieEntry parseSetCookieHeader(String setCookie, String requestUrl) {
        if (setCookie == null || setCookie.trim().isEmpty()) return null;
        String[] parts = setCookie.split(";");
        String nv = parts[0].trim();
        int eq = nv.indexOf('=');
        if (eq <= 0) return null;
        String name = nv.substring(0, eq).trim();
        String value = nv.substring(eq + 1).trim();
        if (name.isEmpty()) return null;

        String defaultHost = VeilCookieManager.extractRawHost(requestUrl);
        String domain = defaultHost;
        String path = "/";
        boolean secure = false;
        boolean httpOnly = false;
        String sameSite = "";
        double expirationDate = 0.0;

        for (int i = 1; i < parts.length; i++) {
            String attr = parts[i].trim();
            if (attr.isEmpty()) continue;
            int aEq = attr.indexOf('=');
            String k = (aEq >= 0 ? attr.substring(0, aEq) : attr).trim().toLowerCase(Locale.ROOT);
            String v = aEq >= 0 ? attr.substring(aEq + 1).trim() : "";
            if ("domain".equals(k) && !v.isEmpty()) {
                domain = v;
            } else if ("path".equals(k) && !v.isEmpty()) {
                path = v;
            } else if ("secure".equals(k)) {
                secure = true;
            } else if ("httponly".equals(k)) {
                httpOnly = true;
            } else if ("samesite".equals(k) && !v.isEmpty()) {
                sameSite = v.toLowerCase(Locale.ROOT);
            } else if ("max-age".equals(k) && !v.isEmpty()) {
                try {
                    long sec = Long.parseLong(v);
                    expirationDate = sec <= 0 ? 1.0 : ((System.currentTimeMillis() / 1000.0) + sec);
                } catch (NumberFormatException ignored) {}
            }
        }
        return new VeilCookieManager.CookieEntry(
            name, value, domain, path, secure, httpOnly, sameSite, expirationDate
        );
    }

    // ------------------------------------------------------------------ Pure Static Helpers

    public static int normalizeIntervalMinutes(int minutes) {
        for (int allowed : ALLOWED_INTERVALS) {
            if (allowed == minutes) return allowed;
        }
        if (minutes <= 7) return 5;
        if (minutes <= 22) return 15;
        if (minutes <= 45) return 30;
        if (minutes >= 46) return 60;
        return DEFAULT_INTERVAL_MINUTES;
    }

    /**
     * Computes a ±15% randomized jitter interval in milliseconds.
     *
     * @param intervalMinutes configured rule interval (5 / 15 / 30 / 60)
     * @param randomZeroToOne uniform value in [0.0, 1.0]
     */
    public static long computeJitteredIntervalMs(int intervalMinutes, double randomZeroToOne) {
        int normMin = normalizeIntervalMinutes(intervalMinutes);
        double clamped = Math.max(0.0, Math.min(1.0, randomZeroToOne));
        double factor = 0.85 + clamped * 0.30; // [0.85, 1.15]
        return Math.round(normMin * 60_000.0 * factor);
    }

    public static boolean isLoginRedirectUrl(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        String lower = url.trim().toLowerCase(Locale.ROOT);
        int scheme = lower.indexOf("://");
        String afterScheme = scheme >= 0 ? lower.substring(scheme + 3) : lower;
        int slash = afterScheme.indexOf('/');
        String host = slash >= 0 ? afterScheme.substring(0, slash) : afterScheme;
        String pathAndQuery = slash >= 0 ? afterScheme.substring(slash) : "";
        if (host.startsWith("login.") || host.startsWith("signin.") || host.startsWith("passport.") || host.startsWith("sso.")) {
            return true;
        }
        return pathAndQuery.contains("/login")
            || pathAndQuery.contains("/signin")
            || pathAndQuery.contains("/sign-in")
            || pathAndQuery.contains("/auth/login")
            || pathAndQuery.contains("/account/login")
            || pathAndQuery.contains("/user/login")
            || pathAndQuery.contains("/sso/login");
    }

    private static boolean isSameOrigin(URL a, URL b) {
        if (a == null || b == null) return false;
        String sa = a.getProtocol() != null ? a.getProtocol().toLowerCase(Locale.ROOT) : "";
        String sb = b.getProtocol() != null ? b.getProtocol().toLowerCase(Locale.ROOT) : "";
        if (!sa.equals(sb)) return false;
        String ha = a.getHost() != null ? a.getHost().toLowerCase(Locale.ROOT) : "";
        String hb = b.getHost() != null ? b.getHost().toLowerCase(Locale.ROOT) : "";
        if (!ha.equals(hb)) return false;
        int pa = a.getPort() > 0 ? a.getPort() : a.getDefaultPort();
        int pb = b.getPort() > 0 ? b.getPort() : b.getDefaultPort();
        return pa == pb;
    }

    /**
     * Pure HTTP heartbeat executor usable directly in JVM unit tests against a local mock server.
     */
    public static HttpKeepAliveResult executeKeepAliveHttp(
        String urlStr,
        String cookieHeader,
        String userAgent,
        String acceptLanguage,
        Proxy proxy
    ) {
        if (urlStr == null || urlStr.trim().isEmpty()) {
            return new HttpKeepAliveResult(false, 0, "", Collections.<String>emptyList(), false, "保活网址为空", "Empty URL");
        }
        String currentUrl = urlStr.trim();
        Proxy useProxy = proxy != null ? proxy : Proxy.NO_PROXY;
        List<String> capturedSetCookies = new ArrayList<String>();
        int lastStatus = 0;

        for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
            HttpURLConnection conn = null;
            try {
                URL parsed = new URL(currentUrl);
                String proto = parsed.getProtocol() != null ? parsed.getProtocol().toLowerCase(Locale.ROOT) : "";
                if (!"http".equals(proto) && !"https".equals(proto)) {
                    return new HttpKeepAliveResult(false, 0, currentUrl, capturedSetCookies, false, "不支持的协议: " + proto, "Unsupported scheme");
                }
                conn = (HttpURLConnection) parsed.openConnection(useProxy);
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestMethod("GET");
                conn.setUseCaches(false);
                if (userAgent != null && !userAgent.trim().isEmpty()) {
                    conn.setRequestProperty("User-Agent", userAgent.trim());
                }
                if (acceptLanguage != null && !acceptLanguage.trim().isEmpty()) {
                    conn.setRequestProperty("Accept-Language", acceptLanguage.trim());
                }
                if (cookieHeader != null && !cookieHeader.trim().isEmpty()) {
                    conn.setRequestProperty("Cookie", cookieHeader.trim());
                }
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8");
                conn.setRequestProperty("Connection", "close");

                lastStatus = conn.getResponseCode();
                collectSetCookies(conn, capturedSetCookies);
                drainLimitedBody(lastStatus >= 400 ? conn.getErrorStream() : conn.getInputStream());

                if (lastStatus >= 300 && lastStatus < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        return new HttpKeepAliveResult(
                            true, lastStatus, currentUrl, capturedSetCookies, false,
                            buildOkMessage(lastStatus, capturedSetCookies.size(), cookieHeader), ""
                        );
                    }
                    URL nextUrl = new URL(parsed, loc.trim());
                    String nextStr = nextUrl.toString();
                    if (isLoginRedirectUrl(nextStr)) {
                        return new HttpKeepAliveResult(
                            false, lastStatus, nextStr, capturedSetCookies, true,
                            "跳转登录页，登录态可能失效", "Redirected to login: " + nextStr
                        );
                    }
                    if (!isSameOrigin(parsed, nextUrl)) {
                        return new HttpKeepAliveResult(
                            false, lastStatus, nextStr, capturedSetCookies, false,
                            "跨域重定向已拦截 (" + nextUrl.getHost() + ")", "Cross-origin redirect blocked"
                        );
                    }
                    if (hop == MAX_REDIRECT_HOPS) {
                        return new HttpKeepAliveResult(
                            false, lastStatus, nextStr, capturedSetCookies, false,
                            "重定向次数过多 (>" + MAX_REDIRECT_HOPS + ")", "Too many redirects"
                        );
                    }
                    currentUrl = nextStr;
                    continue;
                }

                if (lastStatus == 401 || lastStatus == 403) {
                    return new HttpKeepAliveResult(
                        false, lastStatus, currentUrl, capturedSetCookies, true,
                        "HTTP " + lastStatus + " · 登录态可能已失效", "HTTP " + lastStatus
                    );
                }
                if (lastStatus >= 200 && lastStatus < 300) {
                    if (isLoginRedirectUrl(currentUrl)) {
                        return new HttpKeepAliveResult(
                            false, lastStatus, currentUrl, capturedSetCookies, true,
                            "当前页疑似登录页，请确认登录态", "Login page"
                        );
                    }
                    return new HttpKeepAliveResult(
                        true, lastStatus, currentUrl, capturedSetCookies, false,
                        buildOkMessage(lastStatus, capturedSetCookies.size(), cookieHeader), ""
                    );
                }
                return new HttpKeepAliveResult(
                    false, lastStatus, currentUrl, capturedSetCookies, false,
                    "HTTP " + lastStatus, "HTTP " + lastStatus
                );
            } catch (Throwable t) {
                String err = describeThrowable(t);
                return new HttpKeepAliveResult(
                    false, lastStatus, currentUrl, capturedSetCookies, false,
                    "请求异常: " + err, err
                );
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }
        return new HttpKeepAliveResult(false, lastStatus, currentUrl, capturedSetCookies, false, "心跳未完成", "Incomplete");
    }

    private static String buildOkMessage(int statusCode, int setCookieCount, String sentCookieHeader) {
        StringBuilder sb = new StringBuilder();
        sb.append(statusCode).append(" OK");
        if (setCookieCount > 0) {
            sb.append(" · 更新 ").append(setCookieCount).append(" Cookie");
        }
        if (sentCookieHeader == null || sentCookieHeader.trim().isEmpty()) {
            sb.append(" (无Cookie)");
        }
        return sb.toString();
    }

    private static void collectSetCookies(HttpURLConnection conn, List<String> out) {
        if (conn == null || out == null) return;
        try {
            Map<String, List<String>> fields = conn.getHeaderFields();
            if (fields == null) return;
            for (Map.Entry<String, List<String>> entry : fields.entrySet()) {
                String k = entry.getKey();
                if (k != null && "set-cookie".equalsIgnoreCase(k.trim()) && entry.getValue() != null) {
                    for (String val : entry.getValue()) {
                        if (val != null && !val.trim().isEmpty()) {
                            out.add(val.trim());
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void drainLimitedBody(InputStream in) {
        if (in == null) return;
        try {
            byte[] buf = new byte[1024];
            int total = 0;
            int n;
            while (total < MAX_BODY_BYTES && (n = in.read(buf)) != -1) {
                total += n;
            }
        } catch (Throwable ignored) {
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }

    // ------------------------------------------------------------------ Listeners & Config Persistence

    public void addListener(OnKeepAliveChangedListener listener) {
        if (listener != null && !mListeners.contains(listener)) {
            mListeners.add(listener);
        }
    }

    public void removeListener(OnKeepAliveChangedListener listener) {
        if (listener != null) {
            mListeners.remove(listener);
        }
    }

    private void notifyChanged() {
        Runnable task = new Runnable() {
            @Override
            public void run() {
                for (OnKeepAliveChangedListener l : mListeners) {
                    try { l.onKeepAliveStateChanged(); } catch (Throwable ignored) {}
                }
            }
        };
        if (mMainHandler != null) {
            try {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    task.run();
                } else {
                    mMainHandler.post(task);
                }
                return;
            } catch (Throwable ignored) {}
        }
        task.run();
    }

    private void loadConfig() {
        synchronized (mLock) {
            mRules.clear();
            mBackgroundServiceEnabled = false;
            if (mConfigFile == null || !mConfigFile.exists()) return;
            try {
                String raw = AcidIo.readFileUtf8(mConfigFile);
                if (raw == null || raw.trim().isEmpty()) return;
                JSONObject root = new JSONObject(raw);
                mBackgroundServiceEnabled = root.optBoolean("backgroundServiceEnabled", false);
                JSONArray arr = root.optJSONArray("rules");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        KeepAliveRule r = KeepAliveRule.fromJson(arr.optJSONObject(i));
                        if (r != null) {
                            mRules.add(r);
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed to read veil_keepalive.json", t);
            }
        }
    }

    public boolean saveSync() {
        if (mConfigFile == null) return false;
        String payload;
        synchronized (mLock) {
            JSONObject root = new JSONObject();
            try {
                root.put("version", 1);
                root.put("backgroundServiceEnabled", mBackgroundServiceEnabled);
                JSONArray arr = new JSONArray();
                for (KeepAliveRule r : mRules) {
                    arr.put(r.toJson());
                }
                root.put("rules", arr);
            } catch (Exception ignored) {}
            payload = root.toString();
        }
        try {
            File parent = mConfigFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            File tmp = new File(mConfigFile.getAbsolutePath() + ".tmp");
            AcidIo.writeFileUtf8(tmp, payload);
            if (!tmp.renameTo(mConfigFile)) {
                AcidIo.writeFileUtf8(mConfigFile, payload);
                tmp.delete();
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to persist veil_keepalive.json", t);
            return false;
        }
    }

    // ------------------------------------------------------------------ Rule CRUD

    public List<KeepAliveRule> listRules() {
        synchronized (mLock) {
            return new ArrayList<KeepAliveRule>(mRules);
        }
    }

    public KeepAliveRule getRule(String ruleId) {
        if (ruleId == null) return null;
        synchronized (mLock) {
            for (KeepAliveRule r : mRules) {
                if (ruleId.equals(r.id)) return r;
            }
        }
        return null;
    }

    public KeepAliveRule addOrUpdateRule(String containerId, String url, int intervalMinutes) {
        if (url == null || url.trim().isEmpty()) return null;
        String cleanUrl = url.trim();
        String host = VeilCookieManager.extractRegistrableHost(cleanUrl);
        if (host.isEmpty()) host = VeilCookieManager.extractRawHost(cleanUrl);
        if (host.isEmpty()) return null;

        String cid = VeilContainerManager.normalizeContainerId(containerId);
        int interval = normalizeIntervalMinutes(intervalMinutes);
        long nextAt = System.currentTimeMillis() + computeJitteredIntervalMs(interval, RNG.nextDouble());
        KeepAliveRule target = null;

        synchronized (mLock) {
            for (KeepAliveRule existing : mRules) {
                if (cid.equals(existing.containerId) && host.equals(existing.host)) {
                    mRules.remove(existing);
                    target = new KeepAliveRule(
                        existing.id,
                        cid,
                        cleanUrl,
                        host,
                        interval,
                        true,
                        existing.lastRunAt,
                        existing.lastStatusCode,
                        existing.lastMessage,
                        existing.lastSuccess,
                        nextAt
                    );
                    mRules.add(0, target);
                    break;
                }
            }
            if (target == null) {
                target = new KeepAliveRule(
                    UUID.randomUUID().toString(),
                    cid,
                    cleanUrl,
                    host,
                    interval,
                    true,
                    0L,
                    0,
                    "",
                    false,
                    nextAt
                );
                mRules.add(0, target);
            }
        }
        if (mContainerManager != null) {
            mContainerManager.recordKnownSiteHost(cid, host);
        }
        saveSync();
        syncForegroundServiceIfContextAvailable();
        notifyChanged();
        return target;
    }

    public boolean setRuleEnabled(String ruleId, boolean enabled) {
        boolean found = false;
        synchronized (mLock) {
            for (KeepAliveRule r : mRules) {
                if (r.id.equals(ruleId)) {
                    r.enabled = enabled;
                    if (enabled) {
                        r.nextRunAt = System.currentTimeMillis() + computeJitteredIntervalMs(r.intervalMinutes, RNG.nextDouble());
                    }
                    found = true;
                    break;
                }
            }
        }
        if (found) {
            saveSync();
            syncForegroundServiceIfContextAvailable();
            notifyChanged();
        }
        return found;
    }

    public boolean setRuleInterval(String ruleId, int intervalMinutes) {
        boolean found = false;
        int norm = normalizeIntervalMinutes(intervalMinutes);
        synchronized (mLock) {
            for (KeepAliveRule r : mRules) {
                if (r.id.equals(ruleId)) {
                    r.intervalMinutes = norm;
                    r.nextRunAt = System.currentTimeMillis() + computeJitteredIntervalMs(norm, RNG.nextDouble());
                    found = true;
                    break;
                }
            }
        }
        if (found) {
            saveSync();
            notifyChanged();
        }
        return found;
    }

    public boolean deleteRule(String ruleId) {
        if (ruleId == null) return false;
        boolean removed = false;
        synchronized (mLock) {
            for (int i = 0; i < mRules.size(); i++) {
                if (ruleId.equals(mRules.get(i).id)) {
                    mRules.remove(i);
                    removed = true;
                    break;
                }
            }
        }
        if (removed) {
            saveSync();
            syncForegroundServiceIfContextAvailable();
            notifyChanged();
        }
        return removed;
    }

    public int deleteRulesForContainer(String containerId) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        int count = 0;
        synchronized (mLock) {
            for (int i = mRules.size() - 1; i >= 0; i--) {
                if (cid.equals(mRules.get(i).containerId)) {
                    mRules.remove(i);
                    count++;
                }
            }
        }
        if (count > 0) {
            saveSync();
            syncForegroundServiceIfContextAvailable();
            notifyChanged();
        }
        return count;
    }

    public boolean isBackgroundServiceEnabled() {
        synchronized (mLock) {
            return mBackgroundServiceEnabled;
        }
    }

    public void setBackgroundServiceEnabled(boolean enabled) {
        synchronized (mLock) {
            mBackgroundServiceEnabled = enabled;
        }
        saveSync();
        syncForegroundServiceIfContextAvailable();
        notifyChanged();
    }

    public int countEnabledRules() {
        int c = 0;
        synchronized (mLock) {
            for (KeepAliveRule r : mRules) {
                if (r.enabled) c++;
            }
        }
        return c;
    }

    private void syncForegroundServiceIfContextAvailable() {
        if (mAppContext == null) return;
        VeilKeepAliveService.syncServiceState(mAppContext, isBackgroundServiceEnabled(), countEnabledRules());
    }

    // ------------------------------------------------------------------ Execution & Proxy Enforcement

    /**
     * Synchronously executes a single keep-alive heartbeat rule, strictly enforcing:
     * <ul>
     *   <li>Container-isolated {@link CookieManager} read &amp; Set-Cookie write-back + flush;</li>
     *   <li>Container {@link VeilContainerEnv.Profile} User-Agent &amp; Accept-Language;</li>
     *   <li>Container proxy tunnel routing (aborts immediately rather than leaking real IP if proxy is invalid).</li>
     * </ul>
     */
    public HttpKeepAliveResult runRuleSync(KeepAliveRule rule) {
        if (rule == null) {
            return new HttpKeepAliveResult(false, 0, "", Collections.<String>emptyList(), false, "规则无效", "Null rule");
        }
        VeilContainerManager.Container container = mContainerManager != null
            ? mContainerManager.getContainer(rule.containerId)
            : null;
        if (mContainerManager != null && container == null) {
            HttpKeepAliveResult fail = new HttpKeepAliveResult(
                false, 0, rule.url, Collections.<String>emptyList(), false,
                "关联容器已不存在", "Missing container " + rule.containerId
            );
            recordRuleOutcome(rule.id, rule.intervalMinutes, fail);
            return fail;
        }

        final VeilGeckoRuntime geckoRuntime = mGeckoRuntime;
        CookieManager cm = null;
        String cookieHeader = "";
        if (geckoRuntime != null) {
            try {
                String regHost = VeilCookieManager.extractRegistrableHost(rule.url);
                List<VeilCookieManager.CookieEntry> geckoCookies =
                    geckoRuntime.exportCookiesSync(rule.containerId, regHost, 6000L);
                cookieHeader = buildCookieHeaderForUrl(geckoCookies, rule.url);
            } catch (Throwable t) {
                Log.w(TAG, "Gecko exportCookiesSync failed during keepalive", t);
            }
        } else {
            cm = VeilContainerManager.getCookieManagerForContainer(rule.containerId);
            if (cm == null) {
                HttpKeepAliveResult fail = new HttpKeepAliveResult(
                    false, 0, rule.url, Collections.<String>emptyList(), false,
                    "隔离 Cookie 存储不可用", "Isolated CookieManager unavailable"
                );
                recordRuleOutcome(rule.id, rule.intervalMinutes, fail);
                return fail;
            }
            try {
                String rawCookie = cm.getCookie(rule.url);
                if (rawCookie != null) cookieHeader = rawCookie;
            } catch (Throwable t) {
                Log.w(TAG, "getCookie failed during keepalive", t);
            }
        }

        VeilContainerEnv.Profile prof = container != null ? container.profile : VeilContainerEnv.NATIVE;
        String ua = VeilContainerEnv.buildEffectiveUa(mAppContext, prof, prof != null && prof.desktop);
        String acceptLang = prof != null ? prof.acceptLanguage : "";

        VeilProxyTunnel tempTunnel = null;
        VeilMihomoEngine.BatchProbeSession tempMihomoSession = null;
        Proxy proxyToUse = Proxy.NO_PROXY;
        try {
            if (container != null && container.hasProxy()) {
                int geckoPort = geckoRuntime != null ? geckoRuntime.getResolvedLocalMixedPort(container.id) : 0;
                if (geckoPort > 0) {
                    proxyToUse = new Proxy(
                        Proxy.Type.HTTP,
                        new InetSocketAddress("127.0.0.1", geckoPort)
                    );
                } else if (mProxyManager != null
                    && !mProxyManager.isGeckoBypassMode()
                    && !mProxyManager.isSwitching()
                    && mProxyManager.matchesActiveSignature(container.proxyUrl)
                    && mProxyManager.getActiveLocalPort() > 0) {
                    proxyToUse = new Proxy(
                        Proxy.Type.HTTP,
                        new InetSocketAddress("127.0.0.1", mProxyManager.getActiveLocalPort())
                    );
                } else if (VeilProxySubscriptionManager.isVeilNodeUri(container.proxyUrl)) {
                    String nodeId = VeilProxySubscriptionManager.extractNodeId(container.proxyUrl);
                    VeilProxySubscriptionManager sm = mSubManager;
                    VeilProxySubscriptionManager.ProxyNode node = sm != null ? sm.getNode(nodeId) : null;
                    if (node == null) {
                        HttpKeepAliveResult fail = new HttpKeepAliveResult(
                            false, 0, rule.url, Collections.<String>emptyList(), false,
                            "订阅节点不存在，已中止以防真实 IP 泄漏", "Missing veil-node " + nodeId
                        );
                        recordRuleOutcome(rule.id, rule.intervalMinutes, fail);
                        return fail;
                    }
                    if (node.isDirectTunnelSupported()) {
                        VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(node.rawProxyUrl);
                        if (ep == null) {
                            HttpKeepAliveResult fail = new HttpKeepAliveResult(
                                false, 0, rule.url, Collections.<String>emptyList(), false,
                                "订阅节点配置无效，已中止以防真实 IP 泄漏", "Invalid direct node"
                            );
                            recordRuleOutcome(rule.id, rule.intervalMinutes, fail);
                            return fail;
                        }
                        try {
                            tempTunnel = new VeilProxyTunnel(ep);
                            proxyToUse = new Proxy(
                                Proxy.Type.HTTP,
                                new InetSocketAddress("127.0.0.1", tempTunnel.getPort())
                            );
                        } catch (IOException ioe) {
                            HttpKeepAliveResult fail = new HttpKeepAliveResult(
                                false, 0, rule.url, Collections.<String>emptyList(), false,
                                "代理隧道启动失败，已中止保活: " + describeThrowable(ioe), describeThrowable(ioe)
                            );
                            recordRuleOutcome(rule.id, rule.intervalMinutes, fail);
                            return fail;
                        }
                    } else {
                        VeilMihomoEngine eng = mMihomoEngine;
                        if (eng == null || !eng.isBinaryAvailable()) {
                            HttpKeepAliveResult fail = new HttpKeepAliveResult(
                                false, 0, rule.url, Collections.<String>emptyList(), false,
                                "Mihomo 内核不可用，已中止以防真实 IP 泄漏", "Mihomo unavailable"
                            );
                            recordRuleOutcome(rule.id, rule.intervalMinutes, fail);
                            return fail;
                        }
                        try {
                            tempMihomoSession = eng.startBatchProbeSession(Collections.singletonList(node));
                            int localPort = tempMihomoSession.getPortForNode(node.id);
                            proxyToUse = new Proxy(
                                Proxy.Type.HTTP,
                                new InetSocketAddress("127.0.0.1", localPort)
                            );
                        } catch (IOException ioe) {
                            HttpKeepAliveResult fail = new HttpKeepAliveResult(
                                false, 0, rule.url, Collections.<String>emptyList(), false,
                                "Mihomo 代理启动失败，已中止保活: " + describeThrowable(ioe), describeThrowable(ioe)
                            );
                            recordRuleOutcome(rule.id, rule.intervalMinutes, fail);
                            return fail;
                        }
                    }
                } else {
                    VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(container.proxyUrl);
                    if (ep == null) {
                        HttpKeepAliveResult fail = new HttpKeepAliveResult(
                            false, 0, rule.url, Collections.<String>emptyList(), false,
                            "代理配置无效，已中止以防真实 IP 泄漏", "Invalid container proxy"
                        );
                        recordRuleOutcome(rule.id, rule.intervalMinutes, fail);
                        return fail;
                    }
                    try {
                        tempTunnel = new VeilProxyTunnel(ep);
                        proxyToUse = new Proxy(
                            Proxy.Type.HTTP,
                            new InetSocketAddress("127.0.0.1", tempTunnel.getPort())
                        );
                    } catch (IOException ioe) {
                        HttpKeepAliveResult fail = new HttpKeepAliveResult(
                            false, 0, rule.url, Collections.<String>emptyList(), false,
                            "代理隧道启动失败，已中止保活: " + describeThrowable(ioe), describeThrowable(ioe)
                        );
                        recordRuleOutcome(rule.id, rule.intervalMinutes, fail);
                        return fail;
                    }
                }
            }

            HttpKeepAliveResult result = executeKeepAliveHttp(rule.url, cookieHeader, ua, acceptLang, proxyToUse);
            if (!result.setCookies.isEmpty()) {
                String writeUrl = !result.finalUrl.isEmpty() ? result.finalUrl : rule.url;
                if (geckoRuntime != null) {
                    List<VeilCookieManager.CookieEntry> parsed = new ArrayList<VeilCookieManager.CookieEntry>();
                    for (String sc : result.setCookies) {
                        VeilCookieManager.CookieEntry entry = parseSetCookieHeader(sc, writeUrl);
                        if (entry != null) {
                            parsed.add(entry);
                        }
                    }
                    if (!parsed.isEmpty()) {
                        geckoRuntime.importCookiesSync(
                            rule.containerId,
                            writeUrl,
                            VeilCookieManager.extractRegistrableHost(writeUrl),
                            parsed,
                            6000L
                        );
                    }
                } else if (cm != null) {
                    try {
                        cm.setAcceptCookie(true);
                        for (String sc : result.setCookies) {
                            cm.setCookie(writeUrl, sc);
                        }
                        VeilCookieManager.flushQuietly(cm);
                    } catch (Throwable t) {
                        Log.w(TAG, "Failed writing Set-Cookie back to isolated container", t);
                    }
                }
                if (mContainerManager != null) {
                    mContainerManager.recordKnownSiteHost(rule.containerId, writeUrl);
                }
            }
            recordRuleOutcome(rule.id, rule.intervalMinutes, result);
            return result;
        } finally {
            if (tempMihomoSession != null) {
                tempMihomoSession.close();
            }
            if (tempTunnel != null) {
                tempTunnel.close();
            }
        }
    }

    private void recordRuleOutcome(String ruleId, int intervalMinutes, HttpKeepAliveResult result) {
        long now = System.currentTimeMillis();
        long next = now + computeJitteredIntervalMs(intervalMinutes, RNG.nextDouble());
        synchronized (mLock) {
            for (KeepAliveRule r : mRules) {
                if (r.id.equals(ruleId)) {
                    r.lastRunAt = now;
                    r.lastStatusCode = result.statusCode;
                    r.lastMessage = result.message;
                    r.lastSuccess = result.success;
                    r.nextRunAt = next;
                    break;
                }
            }
        }
        saveSync();
        notifyChanged();
    }

    public void runRuleNowAsync(final String ruleId, final Runnable onDone) {
        if (mShutDown || ruleId == null) {
            if (onDone != null) postMain(onDone);
            return;
        }
        try {
            mWorkerExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    KeepAliveRule rule = getRule(ruleId);
                    if (rule != null) {
                        runRuleSync(rule);
                    }
                    if (onDone != null) postMain(onDone);
                }
            });
        } catch (Throwable ignored) {
            if (onDone != null) postMain(onDone);
        }
    }

    public void runAllEnabledNowAsync(final Runnable onDone) {
        if (mShutDown) {
            if (onDone != null) postMain(onDone);
            return;
        }
        try {
            mWorkerExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    List<KeepAliveRule> snapshot = listRules();
                    for (KeepAliveRule r : snapshot) {
                        if (mShutDown) break;
                        if (r.enabled) {
                            runRuleSync(r);
                        }
                    }
                    if (onDone != null) postMain(onDone);
                }
            });
        } catch (Throwable ignored) {
            if (onDone != null) postMain(onDone);
        }
    }

    private void startTimerLoop() {
        try {
            mScheduler.scheduleWithFixedDelay(new Runnable() {
                @Override
                public void run() {
                    if (mShutDown) return;
                    long now = System.currentTimeMillis();
                    List<KeepAliveRule> due = new ArrayList<KeepAliveRule>();
                    synchronized (mLock) {
                        for (KeepAliveRule r : mRules) {
                            if (r.enabled && now >= r.nextRunAt) {
                                // Advance tentatively so concurrent ticks won't double-enqueue
                                r.nextRunAt = now + computeJitteredIntervalMs(r.intervalMinutes, RNG.nextDouble());
                                due.add(r);
                            }
                        }
                    }
                    if (due.isEmpty()) return;
                    for (final KeepAliveRule r : due) {
                        if (mShutDown) break;
                        try {
                            mWorkerExecutor.execute(new Runnable() {
                                @Override
                                public void run() {
                                    if (!mShutDown) {
                                        runRuleSync(r);
                                    }
                                }
                            });
                        } catch (Throwable ignored) {}
                    }
                }
            }, TICK_INTERVAL_SECONDS, TICK_INTERVAL_SECONDS, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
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
        String msg = t.getMessage();
        return (msg == null || msg.trim().isEmpty()) ? t.getClass().getSimpleName() : msg.trim();
    }

    public void shutdown(boolean stopBackgroundService) {
        mShutDown = true;
        try { mScheduler.shutdownNow(); } catch (Throwable ignored) {}
        try { mWorkerExecutor.shutdownNow(); } catch (Throwable ignored) {}
        if (stopBackgroundService && mAppContext != null) {
            VeilKeepAliveService.stopServiceNow(mAppContext);
        }
    }
}
