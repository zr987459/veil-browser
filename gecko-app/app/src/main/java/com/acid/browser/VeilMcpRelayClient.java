package com.acid.browser;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Pure Java RFC6455 WebSocket Remote MCP Relay Client with zero third-party dependencies.
 *
 * <p>Wire-compatible with {@code /opt/veil-mcp-relay/server.py} and {@code veil-mcp-bridge.mjs}:
 * <ul>
 *   <li>Authenticates via {@code X-Relay-Token} on HTTP/1.1 Upgrade handshake;</li>
 *   <li>Supports {@code wss://} (TLS + explicit SNI even across HTTP CONNECT tunnels) and {@code ws://};</li>
 *   <li>Implements RFC6455 client masking, 126/127 payload lengths (up to 16 MB), PING/PONG,
 *       CLOSE, and fragmented continuation frame reassembly;</li>
 *   <li>Auto-routes outbound connections through Veil's built-in proxy port, local {@code 127.0.0.1:7890},
 *       or direct TCP depending on configured mode ({@code auto} / {@code custom} / {@code direct});</li>
 *   <li>Forwards inbound {@code http_req} envelopes to local {@code 127.0.0.1:<mcpPort>} over a
 *       bounded 8-thread pool and streams back {@code http_res} responses.</li>
 * </ul>
 */
public final class VeilMcpRelayClient {

    private static final String TAG = "VeilMcpRelay";

    public static final String WS_GUID = "258EAFA5-E914-47DA-95CE-C5AB0C5B11DC";
    public static final String USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 VeilGeckoRelay/1.0";

    public static final String PROXY_MODE_AUTO = "auto";
    public static final String PROXY_MODE_CUSTOM = "custom";
    public static final String PROXY_MODE_DIRECT = "direct";

    public static final int DEFAULT_CLASH_PORT = 7890;
    public static final int LOCAL_PROBE_TIMEOUT_MS = 600;
    public static final int CONNECT_TIMEOUT_MS = 10_000;
    public static final int SOCKET_READ_TIMEOUT_MS = 30_000;
    public static final int MAX_WS_FRAME_BYTES = 16 * 1024 * 1024;
    public static final int MAX_HTTP_BODY_BYTES = 12 * 1024 * 1024;
    public static final int MAX_HANDSHAKE_BYTES = 32 * 1024;
    public static final long HEARTBEAT_INTERVAL_MS = 25_000L;
    public static final long STALE_TIMEOUT_MS = 65_000L;
    public static final long[] BACKOFF_MS = new long[]{1000L, 2000L, 5000L, 10_000L, 15_000L};

    public enum Status {
        STOPPED,
        CONNECTING,
        CONNECTED,
        RECONNECTING,
        ERROR
    }

    public interface LocalProxyPortProvider {
        int getActiveProxyPort();
    }

    public static final class StatusSnapshot {
        public final Status status;
        public final String viaProxyLabel;
        public final String lastError;
        public final long connectedSinceMs;
        public final long handledRequests;

        public StatusSnapshot(
            Status status,
            String viaProxyLabel,
            String lastError,
            long connectedSinceMs,
            long handledRequests
        ) {
            this.status = status != null ? status : Status.STOPPED;
            this.viaProxyLabel = viaProxyLabel != null ? viaProxyLabel : "";
            this.lastError = lastError != null ? lastError : "";
            this.connectedSinceMs = connectedSinceMs;
            this.handledRequests = handledRequests;
        }
    }

    public interface StatusListener {
        void onStatusChanged(StatusSnapshot snapshot);
    }

    public static final class WsFrame {
        public final boolean fin;
        public final int opcode;
        public final boolean masked;
        public final byte[] payload;

        public WsFrame(boolean fin, int opcode, boolean masked, byte[] payload) {
            this.fin = fin;
            this.opcode = opcode;
            this.masked = masked;
            this.payload = payload != null ? payload : new byte[0];
        }
    }

    public static final class ProxyTarget {
        public final String mode; // PROXY_MODE_AUTO / PROXY_MODE_CUSTOM / PROXY_MODE_DIRECT
        public final String host;
        public final int port;
        public final String username;
        public final String password;
        public final String label;

        public ProxyTarget(
            String mode,
            String host,
            int port,
            String username,
            String password,
            String label
        ) {
            this.mode = mode;
            this.host = host != null ? host : "";
            this.port = port;
            this.username = username != null ? username : "";
            this.password = password != null ? password : "";
            this.label = label != null ? label : "";
        }

        public boolean isDirect() {
            return PROXY_MODE_DIRECT.equals(mode);
        }
    }

    private static final SecureRandom RNG = new SecureRandom();

    private final LocalProxyPortProvider mProxyPortProvider;
    private final CopyOnWriteArrayList<StatusListener> mListeners =
        new CopyOnWriteArrayList<StatusListener>();
    private final Object mWriteLock = new Object();
    private final Object mLifecycleLock = new Object();
    private final AtomicInteger mGeneration = new AtomicInteger(0);
    private final AtomicLong mHandledRequests = new AtomicLong(0);

    private ExecutorService mForwardPool;
    private volatile boolean mRunning = false;
    private volatile String mRelayUrl = "";
    private volatile String mToken = "";
    private volatile String mProxyMode = PROXY_MODE_AUTO;
    private volatile String mCustomProxyUrl = "";
    private volatile int mFallbackLocalMcpPort = HttpControlServer.DEFAULT_PORT;

    private volatile Thread mLoopThread = null;
    private volatile Socket mConnectingSocket = null;
    private volatile Socket mActiveSocket = null;
    private volatile OutputStream mActiveOut = null;
    private volatile ScheduledExecutorService mHeartbeatExec = null;
    private volatile boolean mHandshaked = false;
    private volatile long mLastRxAt = 0L;

    private volatile StatusSnapshot mSnapshot = new StatusSnapshot(Status.STOPPED, "", "", 0L, 0L);

    public VeilMcpRelayClient() {
        this(null);
    }

    public VeilMcpRelayClient(LocalProxyPortProvider proxyPortProvider) {
        mProxyPortProvider = proxyPortProvider;
    }

    public void addStatusListener(StatusListener listener) {
        if (listener != null) {
            mListeners.addIfAbsent(listener);
        }
    }

    public void removeStatusListener(StatusListener listener) {
        if (listener != null) {
            mListeners.remove(listener);
        }
    }

    public StatusSnapshot getStatusSnapshot() {
        return mSnapshot;
    }

    public boolean isStarted() {
        return mRunning;
    }

    public boolean isConnected() {
        return mRunning && mSnapshot.status == Status.CONNECTED;
    }

    public void start(
        String relayUrl,
        String token,
        String proxyMode,
        String customProxyUrl,
        int localMcpPort
    ) {
        String cleanUrl = normalizeRelayUrl(relayUrl);
        String cleanToken = token != null ? token.trim() : "";
        String cleanMode = normalizeProxyMode(proxyMode);
        String cleanCustomProxy = customProxyUrl != null ? customProxyUrl.trim() : "";
        int resolvedPort = localMcpPort > 0 ? localMcpPort : HttpControlServer.DEFAULT_PORT;

        if (cleanUrl == null) {
            stopWithError("中继地址无效，需以 wss:// 或 ws:// 开头");
            return;
        }
        if (cleanToken.isEmpty()) {
            stopWithError("访问令牌不能为空");
            return;
        }
        if (PROXY_MODE_CUSTOM.equals(cleanMode) && parseCustomProxy(cleanCustomProxy) == null) {
            stopWithError("自定义代理格式无效，例如 http://127.0.0.1:7890");
            return;
        }

        synchronized (mLifecycleLock) {
            stopInternalLocked(false);
            final int gen = mGeneration.incrementAndGet();
            mRelayUrl = cleanUrl;
            mToken = cleanToken;
            mProxyMode = cleanMode;
            mCustomProxyUrl = cleanCustomProxy;
            mFallbackLocalMcpPort = resolvedPort;
            mHandledRequests.set(0L);
            mRunning = true;

            ensureForwardPoolLocked();
            updateStatus(Status.CONNECTING, "", "", 0L);

            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    runConnectionLoop(gen);
                }
            }, "VeilMcpRelayLoop-" + gen);
            t.setDaemon(true);
            mLoopThread = t;
            t.start();
        }
    }

    public void stop() {
        synchronized (mLifecycleLock) {
            stopInternalLocked(true);
        }
    }

    public void shutdown() {
        synchronized (mLifecycleLock) {
            stopInternalLocked(true);
            if (mForwardPool != null) {
                try {
                    mForwardPool.shutdownNow();
                } catch (Throwable ignored) {}
                mForwardPool = null;
            }
        }
        mListeners.clear();
    }

    private void stopWithError(String errMsg) {
        synchronized (mLifecycleLock) {
            stopInternalLocked(false);
            updateStatus(Status.ERROR, "", sanitizeText(errMsg, mToken), 0L);
        }
    }

    private void stopInternalLocked(boolean emitStoppedStatus) {
        mRunning = false;
        mGeneration.incrementAndGet();
        mHandshaked = false;
        closeActiveTransportQuietly();
        Thread prev = mLoopThread;
        mLoopThread = null;
        if (prev != null && prev != Thread.currentThread()) {
            try {
                prev.interrupt();
            } catch (Throwable ignored) {}
        }
        if (emitStoppedStatus) {
            updateStatus(Status.STOPPED, "", "", 0L);
        }
    }

    private void ensureForwardPoolLocked() {
        if (mForwardPool == null || mForwardPool.isShutdown() || mForwardPool.isTerminated()) {
            final AtomicInteger idx = new AtomicInteger(1);
            ThreadPoolExecutor tpe = new ThreadPoolExecutor(
                2,
                8,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(64),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "VeilMcpRelayWorker-" + idx.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.CallerRunsPolicy()
            );
            tpe.allowCoreThreadTimeOut(true);
            mForwardPool = tpe;
        }
    }

    private void runConnectionLoop(int gen) {
        int backoffIdx = 0;
        while (mRunning && mGeneration.get() == gen) {
            String viaLabel = "";
            long openedAt = 0L;
            try {
                URI wsUri = URI.create(mRelayUrl);
                List<ProxyTarget> candidates = buildProxyCandidates(
                    mProxyMode,
                    mCustomProxyUrl,
                    mProxyPortProvider != null ? mProxyPortProvider.getActiveProxyPort() : 0
                );
                if (candidates.isEmpty()) {
                    throw new IOException("无可用出口通道");
                }

                TransportConnection conn = connectFirstAvailable(wsUri, candidates, gen);
                if (!mRunning || mGeneration.get() != gen) {
                    closeQuietly(conn.socket);
                    break;
                }

                viaLabel = conn.viaLabel;
                mActiveSocket = conn.socket;
                mActiveOut = conn.out;
                mHandshaked = true;
                mLastRxAt = System.currentTimeMillis();
                openedAt = mLastRxAt;

                updateStatus(Status.CONNECTED, viaLabel, "", openedAt);
                startHeartbeat(gen, conn.socket);

                // Initial application heartbeat matching veil-mcp-bridge.mjs
                sendJson(new JSONObject().put("type", "ping").put("ts", System.currentTimeMillis()));

                readLoop(gen, conn.socket, conn.in);
            } catch (Throwable err) {
                if (!mRunning || mGeneration.get() != gen) {
                    break;
                }
                String safeErr = sanitizeText(
                    err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName(),
                    mToken
                );
                if (openedAt > 0L && (System.currentTimeMillis() - openedAt) > 10_000L) {
                    backoffIdx = 0;
                }
                updateStatus(Status.RECONNECTING, viaLabel, safeErr, 0L);
            } finally {
                closeActiveTransportQuietly();
            }

            if (!mRunning || mGeneration.get() != gen) {
                break;
            }
            long waitMs = BACKOFF_MS[Math.min(backoffIdx, BACKOFF_MS.length - 1)];
            backoffIdx = Math.min(backoffIdx + 1, BACKOFF_MS.length - 1);
            try {
                Thread.sleep(waitMs);
            } catch (InterruptedException ie) {
                break;
            }
        }
    }

    private static final class TransportConnection {
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        final String viaLabel;

        TransportConnection(Socket socket, InputStream in, OutputStream out, String viaLabel) {
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.viaLabel = viaLabel;
        }
    }

    private TransportConnection connectFirstAvailable(
        URI wsUri,
        List<ProxyTarget> candidates,
        int gen
    ) throws IOException {
        boolean isTls = "wss".equalsIgnoreCase(wsUri.getScheme());
        String host = wsUri.getHost();
        int port = wsUri.getPort() > 0 ? wsUri.getPort() : (isTls ? 443 : 80);
        IOException lastErr = null;

        for (int i = 0; i < candidates.size(); i++) {
            if (!mRunning || mGeneration.get() != gen) {
                throw new IOException("已停止");
            }
            ProxyTarget candidate = candidates.get(i);
            Socket sock = null;
            try {
                if (candidate.isDirect()) {
                    sock = new Socket();
                    mConnectingSocket = sock;
                    sock.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
                    sock.setSoTimeout(CONNECT_TIMEOUT_MS);
                } else {
                    if (PROXY_MODE_AUTO.equals(mProxyMode)
                        && !isTcpReachable("127.0.0.1", candidate.port, LOCAL_PROBE_TIMEOUT_MS)) {
                        continue;
                    }
                    sock = openSocketViaHttpConnect(
                        candidate.host,
                        candidate.port,
                        candidate.username,
                        candidate.password,
                        host,
                        port,
                        CONNECT_TIMEOUT_MS
                    );
                    mConnectingSocket = sock;
                }

                if (isTls) {
                    sock = upgradeToTlsWithSni(sock, host, port, CONNECT_TIMEOUT_MS);
                    mConnectingSocket = sock;
                }
                sock.setTcpNoDelay(true);
                sock.setSoTimeout(CONNECT_TIMEOUT_MS);

                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();
                performWebSocketHandshake(wsUri, host, port, isTls, mToken, in, out);
                sock.setSoTimeout(SOCKET_READ_TIMEOUT_MS);
                mConnectingSocket = null;
                return new TransportConnection(sock, in, out, candidate.label);
            } catch (IOException e) {
                mConnectingSocket = null;
                closeQuietly(sock);
                lastErr = e;
            } catch (Throwable t) {
                mConnectingSocket = null;
                closeQuietly(sock);
                lastErr = new IOException(t.getMessage(), t);
            }
        }
        throw lastErr != null ? lastErr : new IOException("连接失败");
    }

    private void startHeartbeat(final int gen, final Socket socket) {
        stopHeartbeatQuietly();
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "VeilMcpRelayHb-" + gen);
                t.setDaemon(true);
                return t;
            }
        });
        mHeartbeatExec = exec;
        exec.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                if (!mRunning || mGeneration.get() != gen || socket.isClosed()) {
                    return;
                }
                long idleMs = System.currentTimeMillis() - mLastRxAt;
                if (idleMs > STALE_TIMEOUT_MS) {
                    Log.w(TAG, "Relay connection stale (" + (idleMs / 1000L) + "s idle), closing");
                    closeWithFrameQuietly(1001);
                    return;
                }
                try {
                    sendFrame(0x9, "hb".getBytes(StandardCharsets.UTF_8));
                    sendJson(new JSONObject().put("type", "ping").put("ts", System.currentTimeMillis()));
                } catch (Throwable ignored) {}
            }
        }, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private void stopHeartbeatQuietly() {
        ScheduledExecutorService exec = mHeartbeatExec;
        mHeartbeatExec = null;
        if (exec != null) {
            try {
                exec.shutdownNow();
            } catch (Throwable ignored) {}
        }
    }

    private void readLoop(int gen, Socket socket, InputStream in) throws IOException {
        int fragOpcode = -1;
        ByteArrayOutputStream fragBuf = new ByteArrayOutputStream();

        while (mRunning && mGeneration.get() == gen && !socket.isClosed()) {
            final WsFrame frame;
            try {
                frame = readFrame(in, MAX_WS_FRAME_BYTES);
            } catch (SocketTimeoutException timeout) {
                long idleMs = System.currentTimeMillis() - mLastRxAt;
                if (idleMs > STALE_TIMEOUT_MS) {
                    throw new IOException("中继心跳超时");
                }
                continue;
            }

            mLastRxAt = System.currentTimeMillis();
            int op = frame.opcode;

            if (op == 0x8) {
                throw new EOFException("服务端关闭连接");
            }
            if (op == 0x9) {
                byte[] pongPayload = frame.payload.length > 125
                    ? java.util.Arrays.copyOf(frame.payload, 125)
                    : frame.payload;
                sendFrame(0xA, pongPayload);
                continue;
            }
            if (op == 0xA) {
                continue;
            }

            if (op == 0x1 || op == 0x2) {
                if (frame.fin) {
                    if (op == 0x1) {
                        handleTextMessage(gen, new String(frame.payload, StandardCharsets.UTF_8));
                    }
                } else {
                    fragOpcode = op;
                    fragBuf.reset();
                    fragBuf.write(frame.payload);
                }
                continue;
            }

            if (op == 0x0) {
                if (fragOpcode < 0) {
                    throw new IOException("收到未预期的 WebSocket 续传帧");
                }
                if (fragBuf.size() + frame.payload.length > MAX_WS_FRAME_BYTES) {
                    throw new IOException("分片消息超过 16MB 限制");
                }
                fragBuf.write(frame.payload);
                if (frame.fin) {
                    int completedOp = fragOpcode;
                    byte[] full = fragBuf.toByteArray();
                    fragOpcode = -1;
                    fragBuf.reset();
                    if (completedOp == 0x1) {
                        handleTextMessage(gen, new String(full, StandardCharsets.UTF_8));
                    }
                }
            }
        }
    }

    private void handleTextMessage(final int gen, String text) {
        if (text == null || text.isEmpty()) return;
        final JSONObject msg;
        try {
            msg = new JSONObject(text);
        } catch (Throwable ignored) {
            return;
        }
        String type = msg.optString("type", "");
        if ("pong".equals(type)) {
            return;
        }
        if ("http_req".equals(type)) {
            ExecutorService pool = mForwardPool;
            if (pool == null || pool.isShutdown()) return;
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    if (!mRunning || mGeneration.get() != gen) return;
                    handleHttpReq(msg);
                }
            });
        }
    }

    private void handleHttpReq(JSONObject msg) {
        String reqId = msg.optString("id", "");
        if (reqId.isEmpty()) return;

        String method = msg.optString("method", "POST").trim().toUpperCase(Locale.ROOT);
        if (method.isEmpty()) method = "POST";
        String rawPath = msg.optString("path", "/mcp");
        String reqPath = sanitizeLocalPath(rawPath);
        int localPort = resolveLocalMcpPort();

        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:" + localPort + reqPath);
            conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            conn.setRequestMethod(method);
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(85_000);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);

            JSONObject reqHeaders = msg.optJSONObject("headers");
            if (reqHeaders != null) {
                Iterator<String> keys = reqHeaders.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    if (k == null) continue;
                    String kl = k.toLowerCase(Locale.ROOT);
                    if (isHopByHopHeader(kl) || "host".equals(kl) || "content-length".equals(kl)) {
                        continue;
                    }
                    Object val = reqHeaders.opt(k);
                    if (val != null) {
                        conn.setRequestProperty(k, String.valueOf(val));
                    }
                }
            }

            String bodyB64 = msg.optString("bodyB64", "");
            if (!"GET".equals(method) && !"HEAD".equals(method) && !bodyB64.isEmpty()) {
                byte[] bodyBytes = Base64.getDecoder().decode(bodyB64);
                if (bodyBytes.length > 0) {
                    conn.setDoOutput(true);
                    conn.setFixedLengthStreamingMode(bodyBytes.length);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(bodyBytes);
                        os.flush();
                    }
                }
            }

            int status = conn.getResponseCode();
            InputStream respStream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (respStream == null && status < 400) {
                respStream = conn.getErrorStream();
            }
            byte[] respBody = respStream != null ? readUpTo(respStream, MAX_HTTP_BODY_BYTES) : new byte[0];

            JSONObject resHeaders = new JSONObject();
            Map<String, List<String>> hdrMap = conn.getHeaderFields();
            if (hdrMap != null) {
                for (Map.Entry<String, List<String>> entry : hdrMap.entrySet()) {
                    String k = entry.getKey();
                    if (k == null) continue;
                    String kl = k.toLowerCase(Locale.ROOT);
                    if (isHopByHopHeader(kl) || "content-length".equals(kl) || "content-encoding".equals(kl)) {
                        continue;
                    }
                    List<String> vals = entry.getValue();
                    if (vals == null || vals.isEmpty()) continue;
                    StringBuilder joined = new StringBuilder();
                    for (int i = 0; i < vals.size(); i++) {
                        if (i > 0) joined.append(", ");
                        joined.append(vals.get(i));
                    }
                    resHeaders.put(k, joined.toString());
                }
            }

            JSONObject out = new JSONObject();
            out.put("type", "http_res");
            out.put("id", reqId);
            out.put("status", status);
            out.put("headers", resHeaders);
            out.put("bodyB64", Base64.getEncoder().encodeToString(respBody));
            if (sendJson(out)) {
                long total = mHandledRequests.incrementAndGet();
                StatusSnapshot cur = mSnapshot;
                if (cur.status == Status.CONNECTED) {
                    updateStatus(Status.CONNECTED, cur.viaProxyLabel, "", cur.connectedSinceMs, total);
                }
            }
        } catch (Throwable t) {
            try {
                JSONObject errJson = new JSONObject();
                errJson.put("error", "LOCAL_MCP_UNREACHABLE");
                errJson.put("detail", sanitizeText(t.getMessage(), mToken));
                byte[] errBytes = errJson.toString().getBytes(StandardCharsets.UTF_8);

                JSONObject errHeaders = new JSONObject();
                errHeaders.put("content-type", "application/json; charset=utf-8");

                JSONObject out = new JSONObject();
                out.put("type", "http_res");
                out.put("id", reqId);
                out.put("status", 502);
                out.put("headers", errHeaders);
                out.put("bodyB64", Base64.getEncoder().encodeToString(errBytes));
                sendJson(out);
            } catch (Throwable ignored) {}
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {}
            }
        }
    }

    private int resolveLocalMcpPort() {
        int active = HttpControlServer.getActiveMcpPort();
        if (active > 0) return active;
        return mFallbackLocalMcpPort > 0 ? mFallbackLocalMcpPort : HttpControlServer.DEFAULT_PORT;
    }

    private boolean sendJson(JSONObject obj) {
        if (obj == null) return false;
        return sendFrame(0x1, obj.toString().getBytes(StandardCharsets.UTF_8));
    }

    private boolean sendFrame(int opcode, byte[] payload) {
        synchronized (mWriteLock) {
            OutputStream out = mActiveOut;
            if (!mHandshaked || out == null) return false;
            try {
                byte[] frame = encodeClientFrame(opcode, payload);
                out.write(frame);
                out.flush();
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }

    private void closeWithFrameQuietly(int closeCode) {
        try {
            byte[] payload = new byte[]{
                (byte) ((closeCode >> 8) & 0xFF),
                (byte) (closeCode & 0xFF)
            };
            sendFrame(0x8, payload);
        } catch (Throwable ignored) {}
        closeActiveTransportQuietly();
    }

    private void closeActiveTransportQuietly() {
        stopHeartbeatQuietly();
        mHandshaked = false;
        Socket cs = mConnectingSocket;
        mConnectingSocket = null;
        closeQuietly(cs);
        Socket s = mActiveSocket;
        mActiveSocket = null;
        mActiveOut = null;
        closeQuietly(s);
    }

    private void updateStatus(Status status, String viaLabel, String lastError, long connectedSinceMs) {
        updateStatus(status, viaLabel, lastError, connectedSinceMs, mHandledRequests.get());
    }

    private void updateStatus(
        Status status,
        String viaLabel,
        String lastError,
        long connectedSinceMs,
        long handledRequests
    ) {
        final StatusSnapshot snap = new StatusSnapshot(
            status,
            viaLabel,
            sanitizeText(lastError, mToken),
            connectedSinceMs,
            handledRequests
        );
        mSnapshot = snap;
        if (mListeners.isEmpty()) return;
        dispatchCallback(new Runnable() {
            @Override
            public void run() {
                for (StatusListener listener : mListeners) {
                    try {
                        listener.onStatusChanged(snap);
                    } catch (Throwable ignored) {}
                }
            }
        });
    }

    private static void dispatchCallback(Runnable action) {
        try {
            Looper main = Looper.getMainLooper();
            if (main != null && Looper.myLooper() != main) {
                new Handler(main).post(action);
                return;
            }
        } catch (Throwable ignored) {}
        action.run();
    }

    // =========================================================================
    // Static Protocol, Framing & Proxy Helpers (Directly Unit-Testable)
    // =========================================================================

    public static byte[] encodeClientFrame(int opcode, byte[] payload) {
        byte[] data = payload != null ? payload : new byte[0];
        int len = data.length;
        byte[] mask = new byte[4];
        RNG.nextBytes(mask);

        int headerLen = len < 126 ? 2 : (len <= 0xFFFF ? 4 : 10);
        byte[] out = new byte[headerLen + 4 + len];
        out[0] = (byte) (0x80 | (opcode & 0x0F));
        if (len < 126) {
            out[1] = (byte) (0x80 | len);
        } else if (len <= 0xFFFF) {
            out[1] = (byte) (0x80 | 126);
            out[2] = (byte) ((len >>> 8) & 0xFF);
            out[3] = (byte) (len & 0xFF);
        } else {
            out[1] = (byte) (0x80 | 127);
            long bigLen = len & 0xFFFFFFFFL;
            for (int i = 0; i < 8; i++) {
                out[2 + i] = (byte) ((bigLen >>> ((7 - i) * 8)) & 0xFF);
            }
        }

        System.arraycopy(mask, 0, out, headerLen, 4);
        int payloadOffset = headerLen + 4;
        for (int i = 0; i < len; i++) {
            out[payloadOffset + i] = (byte) (data[i] ^ mask[i & 3]);
        }
        return out;
    }

    public static WsFrame readFrame(InputStream in, int maxPayloadBytes) throws IOException {
        byte[] hdr = readFully(in, 2);
        int b0 = hdr[0] & 0xFF;
        int b1 = hdr[1] & 0xFF;

        boolean fin = (b0 & 0x80) != 0;
        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        int lenIndicator = b1 & 0x7F;

        long len;
        if (lenIndicator < 126) {
            len = lenIndicator;
        } else if (lenIndicator == 126) {
            byte[] ext = readFully(in, 2);
            len = ((ext[0] & 0xFF) << 8) | (ext[1] & 0xFF);
        } else {
            byte[] ext = readFully(in, 8);
            long v = 0L;
            for (int i = 0; i < 8; i++) {
                v = (v << 8) | (ext[i] & 0xFFL);
            }
            len = v;
        }

        if (len < 0 || len > maxPayloadBytes) {
            throw new IOException("WebSocket frame too large: " + len);
        }

        byte[] mask = masked ? readFully(in, 4) : null;
        byte[] payload = len > 0 ? readFully(in, (int) len) : new byte[0];
        if (masked) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) (payload[i] ^ mask[i & 3]);
            }
        }
        return new WsFrame(fin, opcode, masked, payload);
    }

    public static Socket openSocketViaHttpConnect(
        String proxyHost,
        int proxyPort,
        String proxyUser,
        String proxyPass,
        String targetHost,
        int targetPort,
        int connectTimeoutMs
    ) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(proxyHost, proxyPort), connectTimeoutMs);
            socket.setSoTimeout(connectTimeoutMs);
            socket.setTcpNoDelay(true);

            String authority = formatAuthority(targetHost, targetPort);
            StringBuilder req = new StringBuilder();
            req.append("CONNECT ").append(authority).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(authority).append("\r\n");
            req.append("Proxy-Connection: keep-alive\r\n");
            if (proxyUser != null && !proxyUser.isEmpty()) {
                String creds = proxyUser + ":" + (proxyPass != null ? proxyPass : "");
                String b64 = Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8));
                req.append("Proxy-Authorization: Basic ").append(b64).append("\r\n");
            }
            req.append("\r\n");

            OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            String headerBlock = readHttpHeaderBlock(socket.getInputStream(), MAX_HANDSHAKE_BYTES);
            String[] lines = headerBlock.split("\r\n");
            String statusLine = lines.length > 0 ? lines[0] : "";
            int statusCode = parseHttpStatusCode(statusLine);
            if (statusCode != 200) {
                throw new IOException("代理 CONNECT 失败 (HTTP " + statusCode + ")");
            }
            return socket;
        } catch (IOException e) {
            closeQuietly(socket);
            throw e;
        } catch (Throwable t) {
            closeQuietly(socket);
            throw new IOException("代理 CONNECT 失败: " + t.getMessage(), t);
        }
    }

    private static SSLSocket upgradeToTlsWithSni(
        Socket rawSocket,
        String targetHost,
        int targetPort,
        int timeoutMs
    ) throws IOException {
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket ssl = (SSLSocket) factory.createSocket(rawSocket, targetHost, targetPort, true);
        try {
            SSLParameters params = ssl.getSSLParameters();
            try {
                params.setEndpointIdentificationAlgorithm("HTTPS");
            } catch (Throwable ignored) {}
            if (!isIpLiteral(targetHost)) {
                try {
                    params.setServerNames(Collections.singletonList(new SNIHostName(targetHost)));
                } catch (Throwable ignored) {}
            }
            try {
                java.lang.reflect.Method setAlpn =
                    SSLParameters.class.getMethod("setApplicationProtocols", String[].class);
                setAlpn.invoke(params, (Object) new String[]{"http/1.1"});
            } catch (Throwable ignored) {}
            ssl.setSSLParameters(params);
            ssl.setSoTimeout(timeoutMs);
            ssl.startHandshake();
            if (!isIpLiteral(targetHost)) {
                try {
                    if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(targetHost, ssl.getSession())) {
                        throw new IOException("TLS 主机名校验失败");
                    }
                } catch (IOException ioe) {
                    throw ioe;
                } catch (Throwable ignored) {}
            }
            return ssl;
        } catch (IOException ioe) {
            closeQuietly(ssl);
            throw ioe;
        }
    }

    private static void performWebSocketHandshake(
        URI wsUri,
        String host,
        int port,
        boolean isTls,
        String token,
        InputStream in,
        OutputStream out
    ) throws IOException {
        byte[] keyBytes = new byte[16];
        RNG.nextBytes(keyBytes);
        String wsKey = Base64.getEncoder().encodeToString(keyBytes);
        String expectedAccept = computeWebSocketAccept(wsKey);

        String path = wsUri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        String query = wsUri.getRawQuery();
        String pathAndQuery = (query != null && !query.isEmpty()) ? (path + "?" + query) : path;

        boolean defaultPort = (isTls && port == 443) || (!isTls && port == 80);
        String hostHeader = defaultPort ? host : formatAuthority(host, port);

        StringBuilder req = new StringBuilder();
        req.append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(hostHeader).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        req.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        req.append("X-Relay-Token: ").append(token).append("\r\n\r\n");

        out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        String headerBlock = readHttpHeaderBlock(in, MAX_HANDSHAKE_BYTES);
        String[] lines = headerBlock.split("\r\n");
        String statusLine = lines.length > 0 ? lines[0] : "";
        int code = parseHttpStatusCode(statusLine);
        if (code != 101) {
            throw new IOException("WebSocket 握手被拒绝 (HTTP " + code + ")");
        }

        String acceptVal = null;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                if ("sec-websocket-accept".equals(name)) {
                    acceptVal = lines[i].substring(colon + 1).trim();
                    break;
                }
            }
        }
        if (!expectedAccept.equals(acceptVal)) {
            throw new IOException("Sec-WebSocket-Accept 校验失败");
        }
    }

    public static String computeWebSocketAccept(String wsKey) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((wsKey + WS_GUID).getBytes(StandardCharsets.ISO_8859_1));
            return Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }

    public static String normalizeProxyMode(String rawMode) {
        if (rawMode == null) return PROXY_MODE_AUTO;
        String m = rawMode.trim().toLowerCase(Locale.ROOT);
        if (PROXY_MODE_CUSTOM.equals(m) || PROXY_MODE_DIRECT.equals(m) || PROXY_MODE_AUTO.equals(m)) {
            return m;
        }
        return PROXY_MODE_AUTO;
    }

    public static String normalizeRelayUrl(String rawUrl) {
        if (rawUrl == null) return null;
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.regionMatches(true, 0, "https://", 0, 8)) {
            trimmed = "wss://" + trimmed.substring(8);
        } else if (trimmed.regionMatches(true, 0, "http://", 0, 7)) {
            trimmed = "ws://" + trimmed.substring(7);
        }
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.trim().isEmpty()) {
                return null;
            }
            String sl = scheme.toLowerCase(Locale.ROOT);
            if (!"wss".equals(sl) && !"ws".equals(sl)) {
                return null;
            }
            return trimmed;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static ProxyTarget parseCustomProxy(String rawProxyUrl) {
        if (rawProxyUrl == null) return null;
        String s = rawProxyUrl.trim();
        if (s.isEmpty()) return null;
        if (!s.contains("://")) {
            s = "http://" + s;
        }
        try {
            URI uri = URI.create(s);
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "http";
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return null;
            }
            String host = uri.getHost();
            int port = uri.getPort();
            if (host == null || host.trim().isEmpty() || port <= 0 || port > 65535) {
                return null;
            }
            if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
                host = host.substring(1, host.length() - 1);
            }
            String user = "";
            String pass = "";
            String userInfo = uri.getRawUserInfo();
            if (userInfo != null && !userInfo.isEmpty()) {
                int colon = userInfo.indexOf(':');
                if (colon >= 0) {
                    user = URLDecoder.decode(userInfo.substring(0, colon), "UTF-8");
                    pass = URLDecoder.decode(userInfo.substring(colon + 1), "UTF-8");
                } else {
                    user = URLDecoder.decode(userInfo, "UTF-8");
                }
            }
            return new ProxyTarget(PROXY_MODE_CUSTOM, host, port, user, pass, "自定义代理");
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static List<ProxyTarget> buildProxyCandidates(
        String proxyMode,
        String customProxyUrl,
        int builtinLocalPort
    ) {
        String mode = normalizeProxyMode(proxyMode);
        List<ProxyTarget> out = new ArrayList<ProxyTarget>();
        if (PROXY_MODE_DIRECT.equals(mode)) {
            out.add(new ProxyTarget(PROXY_MODE_DIRECT, "", 0, "", "", "直连"));
            return out;
        }
        if (PROXY_MODE_CUSTOM.equals(mode)) {
            ProxyTarget custom = parseCustomProxy(customProxyUrl);
            if (custom != null) {
                out.add(custom);
            }
            return out;
        }
        // AUTO mode: 1) Veil built-in proxy -> 2) 127.0.0.1:7890 -> 3) Direct
        if (builtinLocalPort > 0) {
            out.add(new ProxyTarget(
                PROXY_MODE_CUSTOM,
                "127.0.0.1",
                builtinLocalPort,
                "",
                "",
                "内置代理 :" + builtinLocalPort
            ));
        }
        if (builtinLocalPort != DEFAULT_CLASH_PORT) {
            out.add(new ProxyTarget(
                PROXY_MODE_CUSTOM,
                "127.0.0.1",
                DEFAULT_CLASH_PORT,
                "",
                "",
                "7890"
            ));
        }
        out.add(new ProxyTarget(PROXY_MODE_DIRECT, "", 0, "", "", "直连"));
        return out;
    }

    public static String sanitizeText(String msg, String token) {
        if (msg == null) return "";
        String s = msg;
        if (token != null && !token.isEmpty()) {
            s = s.replace(token, "***");
        }
        return s;
    }

    private static String sanitizeLocalPath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return "/mcp";
        if (rawPath.indexOf('\r') >= 0 || rawPath.indexOf('\n') >= 0) return "/mcp";
        return rawPath.startsWith("/") ? rawPath : "/mcp";
    }

    private static boolean isHopByHopHeader(String lowerName) {
        return "connection".equals(lowerName)
            || "transfer-encoding".equals(lowerName)
            || "keep-alive".equals(lowerName)
            || "upgrade".equals(lowerName)
            || "proxy-connection".equals(lowerName)
            || "te".equals(lowerName)
            || "trailer".equals(lowerName);
    }

    private static boolean isTcpReachable(String host, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            closeQuietly(s);
        }
    }

    private static boolean isIpLiteral(String host) {
        if (host == null || host.isEmpty()) return false;
        if (host.indexOf(':') >= 0) return true;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if ((c < '0' || c > '9') && c != '.') return false;
        }
        try {
            InetAddress.getByName(host);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String formatAuthority(String host, int port) {
        if (host != null && host.indexOf(':') >= 0 && !host.startsWith("[")) {
            return "[" + host + "]:" + port;
        }
        return host + ":" + port;
    }

    private static String readHttpHeaderBlock(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        int state = 0; // tracks \r\n\r\n
        while (baos.size() < maxBytes) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("HTTP 响应提前结束");
            }
            baos.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') {
                return new String(baos.toByteArray(), 0, baos.size() - 4, StandardCharsets.ISO_8859_1);
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
        throw new IOException("HTTP 响应头过大");
    }

    private static int parseHttpStatusCode(String statusLine) {
        if (statusLine == null) return -1;
        String[] parts = statusLine.trim().split("\\s+");
        if (parts.length < 2) return -1;
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new EOFException("流意外结束 (" + off + "/" + len + ")");
            }
            off += n;
        }
        return buf;
    }

    private static byte[] readUpTo(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (total + n > maxBytes) {
                throw new IOException("本地 MCP 响应体超过 " + (maxBytes / (1024 * 1024)) + "MB 限制");
            }
            baos.write(buf, 0, n);
            total += n;
        }
        return baos.toByteArray();
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {}
        }
    }
}
