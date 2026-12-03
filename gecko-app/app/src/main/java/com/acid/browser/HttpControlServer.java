package com.acid.browser;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure Model Context Protocol (MCP) Server on 127.0.0.1:3090.
 * Adheres strictly to the Anthropic MCP specification (JSON-RPC 2.0).
 *
 * Supported Transports:
 *  1. Server-Sent Events (SSE):
 *     - GET  /sse                 -> Establishes SSE stream and announces session endpoint
 *     - POST /message?sessionId=X -> Receives client JSON-RPC requests, pushes responses to SSE stream
 *  2. Direct Stateless HTTP:
 *     - POST /mcp                 -> Direct JSON-RPC 2.0 execution (ideal for scripts & curl)
 *     - GET  /                    -> Service discovery status summary
 *
 * Single Source of Truth (SSOT):
 *  Tool definitions and execution are 100% delegated to AcidSandboxTools (browser, read, write, edit, bash),
 *  ensuring zero discrepancy between in-app Agent and external MCP agents (Cursor, Claude Desktop, DSH).
 */
public class HttpControlServer {
    private static final String TAG = "AcidMcpServer";
    public static final int DEFAULT_PORT = 3090;
    public static final String MCP_PROTOCOL_VERSION = "2024-11-05";
    public static final String MCP_SERVER_NAME = "AcidBrowser";
    public static final String MCP_SERVER_VERSION = BuildInfo.VERSION_NAME;
    public static final int MAX_HEADER_BYTES = 64 * 1024; // 64 KB header limit
    public static final int MAX_BODY_BYTES = 10 * 1024 * 1024; // 10 MB body limit

    public static final int CORE_WORKER_THREADS = 4;
    public static final int MAX_WORKER_THREADS = 16;
    public static final int WORKER_QUEUE_CAPACITY = 64;
    public static final int MAX_SSE_SESSIONS = 16;
    private final BrowserController mController;
    private final AcidSandboxTools mSandboxTools;
    private final int mPort;
    private ExecutorService mPool = null;
    private ScheduledExecutorService mHeartbeatExecutor = null;

    private synchronized ExecutorService getOrCreatePool() {
        if (mPool == null || mPool.isShutdown() || mPool.isTerminated()) {
            final AtomicInteger threadIdx = new AtomicInteger(1);
            ThreadPoolExecutor tpe = new ThreadPoolExecutor(
                CORE_WORKER_THREADS, MAX_WORKER_THREADS,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(WORKER_QUEUE_CAPACITY),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "AcidMcpWorker-" + threadIdx.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                }
            );
            tpe.allowCoreThreadTimeOut(true);
            mPool = tpe;
        }
        return mPool;
    }

    private synchronized ScheduledExecutorService getOrCreateHeartbeatExecutor() {
        if (mHeartbeatExecutor == null || mHeartbeatExecutor.isShutdown() || mHeartbeatExecutor.isTerminated()) {
            mHeartbeatExecutor = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "AcidMcpSsePinger");
                    t.setDaemon(true);
                    return t;
                }
            });
            mHeartbeatExecutor.scheduleWithFixedDelay(new Runnable() {
                @Override
                public void run() {
                    sweepAndPingSseSessions();
                }
            }, 15L, 15L, TimeUnit.SECONDS);
        }
        return mHeartbeatExecutor;
    }

    private static volatile int sActiveMcpPort = -1;

    public static int getActiveMcpPort() {
        return sActiveMcpPort;
    }

    private ServerSocket mServerSocket;
    private volatile boolean mRunning = false;
    private volatile boolean mLanBound = false;
    private final java.util.concurrent.atomic.AtomicInteger mServerGeneration = new java.util.concurrent.atomic.AtomicInteger(0);

    // Active SSE client sessions
    private final ConcurrentHashMap<String, SseSession> mSseSessions = new ConcurrentHashMap<String, SseSession>();

    private static class SseSession {
        final String id;
        final OutputStream os;
        final Socket socket;
        final long createdAt;

        SseSession(String id, OutputStream os, Socket socket) {
            this.id = id;
            this.os = os;
            this.socket = socket;
            this.createdAt = System.currentTimeMillis();
        }

        synchronized boolean sendEvent(String eventName, String data) {
            try {
                StringBuilder sb = new StringBuilder();
                if (eventName != null && !eventName.isEmpty()) {
                    sb.append("event: ").append(eventName).append("\r\n");
                }
                sb.append("data: ").append(data).append("\r\n\r\n");
                os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                os.flush();
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }

    public HttpControlServer(BrowserController controller, int port) {
        mController = controller;
        mSandboxTools = new AcidSandboxTools(controller);
        mPort = port;
    }

    public HttpControlServer(BrowserController controller, AcidSandboxTools sandboxTools, int port) {
        mController = controller;
        mSandboxTools = sandboxTools != null ? sandboxTools : new AcidSandboxTools(controller);
        mPort = port;
    }

    private void syncKeepAliveNotification(boolean running, int port, String host) {
        try {
            android.content.Context ctx = mController != null ? mController.getContext() : null;
            if (ctx != null) {
                VeilKeepAliveService.syncMcpState(ctx, running, port, host);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to sync MCP keep-alive service state", t);
        }
    }

    private void emitLog(String msg) {
        if (mController != null) {
            mController.emitLog(msg);
        } else {
            Log.i(TAG, msg);
        }
    }

    public boolean isRunning() {
        return mRunning;
    }

    public boolean isLanBound() {
        return mLanBound;
    }

    public int getPort() {
        return mPort;
    }

    /**
     * Resolves the primary local IPv4 address of the device on Wi-Fi/Ethernet.
     */
    public static String getLocalIpAddress() {
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface intf : interfaces) {
                if (!intf.isUp() || intf.isLoopback()) continue;
                String name = intf.getName().toLowerCase();
                if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en") || name.startsWith("ap")) {
                    List<InetAddress> addrs = Collections.list(intf.getInetAddresses());
                    for (InetAddress addr : addrs) {
                        if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                            return addr.getHostAddress();
                        }
                    }
                }
            }
            for (NetworkInterface intf : interfaces) {
                if (!intf.isUp() || intf.isLoopback()) continue;
                List<InetAddress> addrs = Collections.list(intf.getInetAddresses());
                for (InetAddress addr : addrs) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static boolean isLoopbackOrLocalLiteralHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1);
        }
        if (h.isEmpty()) return false;
        if ("localhost".equals(h)
            || "::1".equals(h)
            || "::".equals(h)
            || "::ffff:127.0.0.1".equals(h)
            || "::ffff:0.0.0.0".equals(h)
            || isLoopbackIpv4(h)
            || "0.0.0.0".equals(h)) {
            return true;
        }
        if (isNumericIpLiteral(h)) {
            try {
                InetAddress addr = InetAddress.getByName(h);
                return addr.isLoopbackAddress() || addr.isAnyLocalAddress();
            } catch (Exception ignored) {}
        }
        return false;
    }

    private static boolean isNumericIpLiteral(String h) {
        if (h == null || h.isEmpty()) return false;
        if (h.indexOf(':') >= 0) {
            for (int i = 0; i < h.length(); i++) {
                char c = h.charAt(i);
                if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || c == ':' || c == '.') continue;
                return false;
            }
            return true;
        }
        boolean hasDot = false;
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c == '.') {
                hasDot = true;
            } else if (c < '0' || c > '9') {
                return false;
            }
        }
        return hasDot;
    }

    public static boolean isLocalOrTrustedHost(String hostHeader, boolean lanBound) {
        if (hostHeader == null) return false;
        String h = hostHeader.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty()) return false;
        if (h.startsWith("[")) {
            int close = h.indexOf(']');
            if (close < 0) return false;
            h = h.substring(1, close);
        } else {
            int colon = h.indexOf(':');
            if (colon >= 0) {
                h = h.substring(0, colon);
            }
        }
        if (isLoopbackOrLocalLiteralHost(h)) {
            return true;
        }
        if (lanBound) {
            String lanIp = getLocalIpAddress();
            if (lanIp != null && lanIp.equalsIgnoreCase(h)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLoopbackIpv4(String h) {
        if (h == null || !h.startsWith("127.")) return false;
        String[] parts = h.split("\\.", -1);
        if (parts.length != 4) return false;
        for (int i = 0; i < 4; i++) {
            String seg = parts[i];
            if (seg.isEmpty() || seg.length() > 3) return false;
            int val = 0;
            for (int j = 0; j < seg.length(); j++) {
                char c = seg.charAt(j);
                if (c < '0' || c > '9') return false;
                val = val * 10 + (c - '0');
            }
            if (val > 255) return false;
        }
        return "127".equals(parts[0]);
    }

    public static boolean isLocalOrTrustedOrigin(String origin) {
        return isLocalOrTrustedOrigin(origin, false);
    }

    public static boolean isLocalOrTrustedOrigin(String origin, boolean lanBound) {
        if (origin == null || origin.trim().isEmpty()) return true;
        String o = origin.trim().toLowerCase(Locale.ROOT);
        if ("null".equals(o)) return false;
        try {
            URI uri = URI.create(o);
            String host = uri.getHost();
            if (host == null) return false;
            if (isLoopbackOrLocalLiteralHost(host)) {
                return true;
            }
            if (lanBound) {
                String lanIp = getLocalIpAddress();
                String normalizedHost = host;
                if (normalizedHost.startsWith("[") && normalizedHost.endsWith("]") && normalizedHost.length() > 2) {
                    normalizedHost = normalizedHost.substring(1, normalizedHost.length() - 1);
                }
                if (lanIp != null && lanIp.equalsIgnoreCase(normalizedHost)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    public interface StartCallback {
        void onStartResult(boolean success, String errorMessage);
    }

    public synchronized void start() {
        start(null);
    }

    public synchronized void start(final StartCallback callback) {
        if (mRunning) {
            if (callback != null) {
                notifyStartCallback(callback, true, null);
            }
            return;
        }
        mRunning = true;
        final boolean lanEnabled = mController != null && mController.getDataStore() != null
            && mController.getDataStore().isMcpLanEnabled();
        mLanBound = lanEnabled;
        final int gen = mServerGeneration.incrementAndGet();
        final java.util.concurrent.atomic.AtomicBoolean cbFired = new java.util.concurrent.atomic.AtomicBoolean(false);
        final ExecutorService pool = getOrCreatePool();
        pool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    InetAddress bindAddr = lanEnabled ? InetAddress.getByName("0.0.0.0") : InetAddress.getByName("127.0.0.1");
                    ServerSocket ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(bindAddr, mPort), 32);
                    mServerSocket = ss;
                    sActiveMcpPort = ss.getLocalPort();
                    syncKeepAliveNotification(true, sActiveMcpPort, lanEnabled ? "0.0.0.0" : "127.0.0.1");
                    emitLog("[MCP] Acid MCP Server listening on " + (lanEnabled ? "0.0.0.0" : "127.0.0.1") + ":" + mPort
                        + (lanEnabled ? " (LAN enabled)" : " (Localhost only)"));
                    if (cbFired.compareAndSet(false, true) && callback != null) {
                        notifyStartCallback(callback, true, null);
                    }
                    while (mRunning && mServerGeneration.get() == gen) {
                        final Socket client = mServerSocket.accept();
                        try {
                            pool.execute(new Runnable() {
                                @Override
                                public void run() {
                                    handleClient(client);
                                }
                            });
                        } catch (RejectedExecutionException ree) {
                            Log.w(TAG, "MCP worker pool saturated (max " + MAX_WORKER_THREADS + "); dropping connection");
                            try { client.close(); } catch (Exception ignored) {}
                        }
                    }
                } catch (Exception e) {
                    if (mRunning && mServerGeneration.get() == gen) {
                        Log.e(TAG, "MCP Server error", e);
                    }
                    if (cbFired.compareAndSet(false, true) && callback != null) {
                        notifyStartCallback(callback, false, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                    }
                } finally {
                    if (mServerGeneration.get() == gen) {
                        mRunning = false;
                        mLanBound = false;
                        sActiveMcpPort = -1;
                        syncKeepAliveNotification(false, mPort, null);
                        if (cbFired.compareAndSet(false, true) && callback != null) {
                            notifyStartCallback(callback, false, "MCP server stopped before binding");
                        }
                    }
                }
            }
        });
    }

    private static void notifyStartCallback(final StartCallback callback, final boolean success, final String errorMessage) {
        if (callback == null) return;
        try {
            android.os.Looper mainLooper = android.os.Looper.getMainLooper();
            if (mainLooper != null) {
                new android.os.Handler(mainLooper).post(new Runnable() {
                    @Override
                    public void run() {
                        callback.onStartResult(success, errorMessage);
                    }
                });
                return;
            }
        } catch (Throwable ignored) {}
        callback.onStartResult(success, errorMessage);
    }

    public synchronized void stop() {
        mServerGeneration.incrementAndGet();
        mRunning = false;
        mLanBound = false;
        sActiveMcpPort = -1;
        syncKeepAliveNotification(false, mPort, null);
        try {
            if (mServerSocket != null) {
                mServerSocket.close();
                mServerSocket = null;
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to close the MCP server socket", e);
        }
        // Close all active SSE sessions
        for (SseSession s : mSseSessions.values()) {
            try {
                s.socket.close();
            } catch (Exception e) {
                Log.w(TAG, "Failed to close SSE session socket " + s.id, e);
            }
        }
        mSseSessions.clear();
        if (mHeartbeatExecutor != null) {
            try {
                mHeartbeatExecutor.shutdownNow();
            } catch (Exception ignored) {}
            mHeartbeatExecutor = null;
        }
        if (mPool != null) {
            try {
                mPool.shutdownNow();
            } catch (Exception ignored) {}
            mPool = null;
        }
        emitLog("[MCP] Acid MCP Server stopped (port " + mPort + " released)");
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(15000);
            InputStream is = socket.getInputStream();
            OutputStream os = socket.getOutputStream();

            ByteArrayOutputStream headerBuffer = new ByteArrayOutputStream();
            int b;
            int consecutiveNewlines = 0;
            while ((b = is.read()) != -1) {
                headerBuffer.write(b);
                if (headerBuffer.size() > MAX_HEADER_BYTES) {
                    sendJsonResponse(os, 431, new JSONObject().put("error", "Request Header Fields Too Large"));
                    socket.close();
                    return;
                }
                if (b == '\n') {
                    consecutiveNewlines++;
                    if (consecutiveNewlines == 2) break;
                } else if (b != '\r') {
                    consecutiveNewlines = 0;
                }
            }

            String headerText = new String(headerBuffer.toByteArray(), StandardCharsets.US_ASCII);
            String[] lines = headerText.split("\r?\n");
            if (lines.length == 0 || lines[0].trim().isEmpty()) {
                socket.close();
                return;
            }

            String[] reqLine = lines[0].split(" ");
            if (reqLine.length < 2) {
                socket.close();
                return;
            }
            String method = reqLine[0].toUpperCase();
            String fullPath = reqLine[1];

            Map<String, String> headers = new HashMap<String, String>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    headers.put(lines[i].substring(0, colon).trim().toLowerCase(), lines[i].substring(colon + 1).trim());
                }
            }

            // Parse path and query
            String path = fullPath;
            Map<String, String> query = new HashMap<String, String>();
            int qIdx = fullPath.indexOf('?');
            if (qIdx >= 0) {
                path = fullPath.substring(0, qIdx);
                String qStr = fullPath.substring(qIdx + 1);
                for (String part : qStr.split("&")) {
                    int eq = part.indexOf('=');
                    if (eq > 0) {
                        try {
                            query.put(java.net.URLDecoder.decode(part.substring(0, eq), "UTF-8"),
                                      java.net.URLDecoder.decode(part.substring(eq + 1), "UTF-8"));
                        } catch (Exception e) {
                            Log.w(TAG, "Skipping malformed query parameter: " + part, e);
                        }
                    }
                }
            }

            // 0. Authentication Verification
            boolean authEnabled = mController != null && mController.getDataStore() != null
                && mController.getDataStore().isMcpAuthEnabled();

            // CORS preflight
            if ("OPTIONS".equals(method)) {
                if (!authEnabled && !validateUnauthenticatedHeaders(os, headers)) {
                    socket.close();
                    return;
                }
                sendCorsPreflightResponse(os);
                socket.close();
                return;
            }

            if (authEnabled) {
                String expectedToken = mController.getDataStore().getOrCreateMcpToken();
                String clientToken = null;
                String authHeader = headers.get("authorization");
                if (authHeader != null && authHeader.toLowerCase().startsWith("bearer ")) {
                    clientToken = authHeader.substring(7).trim();
                } else if (headers.containsKey("x-acid-mcp-token")) {
                    clientToken = headers.get("x-acid-mcp-token").trim();
                } else if (query.containsKey("token")) {
                    clientToken = query.get("token").trim();
                }

                if (clientToken == null || !clientToken.equals(expectedToken)) {
                    sendUnauthorizedResponse(os);
                    socket.close();
                    return;
                }
            } else {
                if (!validateUnauthenticatedHeaders(os, headers)) {
                    socket.close();
                    return;
                }
            }

            // Read request body if Content-Length or Transfer-Encoding: chunked present
            byte[] bodyBytes = new byte[0];
            if (headers.containsKey("content-length")) {
                long parsedLen;
                try {
                    parsedLen = Long.parseLong(headers.get("content-length"));
                } catch (Exception e) {
                    parsedLen = -1;
                }
                if (parsedLen < 0) {
                    sendJsonResponse(os, 400, new JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", JSONObject.NULL)
                        .put("error", new JSONObject()
                            .put("code", -32600)
                            .put("message", "Invalid Request: Malformed negative or non-numeric Content-Length")
                        ));
                    socket.close();
                    return;
                }
                if (parsedLen > MAX_BODY_BYTES) {
                    sendJsonResponse(os, 413, new JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", JSONObject.NULL)
                        .put("error", new JSONObject()
                            .put("code", -32000)
                            .put("message", "Payload Too Large: Content-Length exceeds " + (MAX_BODY_BYTES / (1024 * 1024)) + "MB limit (" + parsedLen + " bytes)")
                        ));
                    socket.close();
                    return;
                }
                int len = (int) parsedLen;
                if (len > 0) {
                    try {
                        bodyBytes = new byte[len];
                        int readTotal = 0;
                        while (readTotal < len) {
                            int r = is.read(bodyBytes, readTotal, len - readTotal);
                            if (r < 0) break;
                            readTotal += r;
                        }
                        if (readTotal < len) {
                            byte[] truncated = new byte[readTotal];
                            System.arraycopy(bodyBytes, 0, truncated, 0, readTotal);
                            bodyBytes = truncated;
                        }
                    } catch (OutOfMemoryError oom) {
                        Log.e(TAG, "OOM while allocating " + len + " bytes for request body", oom);
                        sendJsonResponse(os, 500, new JSONObject().put("error", "Server Out of Memory"));
                        socket.close();
                        return;
                    }
                }
            } else if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
                try {
                    bodyBytes = readChunkedBody(is, MAX_BODY_BYTES);
                } catch (Exception e) {
                    Log.w(TAG, "Failed to read chunked request body: " + e.getMessage());
                    sendJsonResponse(os, 400, new JSONObject().put("error", "Malformed chunked body: " + e.getMessage()));
                    socket.close();
                    return;
                }
            }

            // 1. MCP Standard SSE Transport: GET /sse
            if ("GET".equals(method) && "/sse".equals(path)) {
                handleSseConnection(socket, os);
                return; // keep connection open, do not close socket
            }

            // 2. MCP Standard SSE Message endpoint: POST /message
            if ("POST".equals(method) && ("/message".equals(path) || path.startsWith("/message/"))) {
                handleMcpMessagePost(os, query, bodyBytes);
                socket.close();
                return;
            }

            // 3. MCP Direct Stateless RPC: POST /mcp or POST /
            if ("POST".equals(method) && ("/mcp".equals(path) || "/".equals(path))) {
                handleDirectMcpPost(os, bodyBytes);
                socket.close();
                return;
            }

            // 4. MCP Status & Service Discovery: GET / or GET /status
            if ("GET".equals(method) && ("/".equals(path) || "/status".equals(path))) {
                handleMcpStatusGet(os);
                socket.close();
                return;
            }

            // Unknown endpoint
            sendJsonResponse(os, 404, new JSONObject()
                .put("ok", false)
                .put("error", "Not Found")
                .put("hint", "Acid MCP Server endpoints: GET /sse (SSE stream), POST /message?sessionId=X (RPC via SSE), POST /mcp (Direct JSON-RPC 2.0).")
            );
            socket.close();

        } catch (Exception e) {
            Log.w(TAG, "Failed to handle MCP client request", e);
            try {
                socket.close();
            } catch (Exception ee) {
                Log.w(TAG, "Failed to close client socket after an error", ee);
            }
        }
    }

    private void sendCorsPreflightResponse(OutputStream os) throws Exception {
        String resp = "HTTP/1.1 204 No Content\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Content-Type, Authorization, Accept, X-Acid-Mcp-Token\r\n" +
            "Access-Control-Max-Age: 86400\r\n\r\n";
        os.write(resp.getBytes(StandardCharsets.US_ASCII));
        os.flush();
    }

    private void sendUnauthorizedResponse(OutputStream os) throws Exception {
        JSONObject err = new JSONObject();
        err.put("jsonrpc", "2.0");
        err.put("id", JSONObject.NULL);
        JSONObject errDetail = new JSONObject();
        errDetail.put("code", -32000);
        errDetail.put("message", "Unauthorized: Missing or invalid Bearer token. Please configure 'Authorization: Bearer <token>' header or '?token=<token>' query parameter.");
        err.put("error", errDetail);

        byte[] payload = err.toString().getBytes(StandardCharsets.UTF_8);
        String resp = "HTTP/1.1 401 Unauthorized\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: " + payload.length + "\r\n" +
            "WWW-Authenticate: Bearer realm=\"AcidMcpServer\"\r\n" +
            "Connection: close\r\n\r\n";
        os.write(resp.getBytes(StandardCharsets.US_ASCII));
        os.write(payload);
        os.flush();
    }

    private void sendJsonResponse(OutputStream os, int statusCode, JSONObject json) throws Exception {
        if (statusCode == 204 || json == null) {
            String headers = "HTTP/1.1 204 No Content\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n";
            os.write(headers.getBytes(StandardCharsets.US_ASCII));
            os.flush();
            return;
        }
        byte[] payload = json.toString().getBytes(StandardCharsets.UTF_8);
        String statusText;
        switch (statusCode) {
            case 200: statusText = "OK"; break;
            case 202: statusText = "Accepted"; break;
            case 400: statusText = "Bad Request"; break;
            case 401: statusText = "Unauthorized"; break;
            case 404: statusText = "Not Found"; break;
            case 413: statusText = "Payload Too Large"; break;
            case 431: statusText = "Request Header Fields Too Large"; break;
            default: statusText = (statusCode >= 500) ? "Internal Server Error" : "Error"; break;
        }
        String headers = "HTTP/1.1 " + statusCode + " " + statusText + "\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: " + payload.length + "\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n";
        os.write(headers.getBytes(StandardCharsets.US_ASCII));
        os.write(payload);
        os.flush();
    }

    private boolean validateUnauthenticatedHeaders(OutputStream os, Map<String, String> headers) throws Exception {
        String host = headers.get("host");
        if (!isLocalOrTrustedHost(host, mLanBound)) {
            sendJsonResponse(os, 403, new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", JSONObject.NULL)
                .put("error", new JSONObject()
                    .put("code", -32000)
                    .put("message", "Forbidden: Untrusted Host header blocked when MCP token authentication is disabled.")
                ));
            return false;
        }
        String origin = headers.get("origin");
        if (origin != null && !isLocalOrTrustedOrigin(origin, mLanBound)) {
            sendJsonResponse(os, 403, new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", JSONObject.NULL)
                .put("error", new JSONObject()
                    .put("code", -32000)
                    .put("message", "Forbidden: Cross-origin requests from external web pages are blocked when MCP token authentication is disabled.")
                ));
            return false;
        }
        return true;
    }

    private void handleMcpStatusGet(OutputStream os) throws Exception {
        JSONObject status = new JSONObject();
        status.put("ok", true);
        status.put("server", MCP_SERVER_NAME);
        status.put("version", MCP_SERVER_VERSION);
        status.put("protocol", "Model Context Protocol (MCP)");
        status.put("mcp_spec_version", MCP_PROTOCOL_VERSION);
        status.put("active_sse_sessions", mSseSessions.size());
        status.put("auth_required", mController != null && mController.getDataStore() != null && mController.getDataStore().isMcpAuthEnabled());
        status.put("lan_bound", mLanBound);

        String localEndpoint = "http://127.0.0.1:" + mPort + "/mcp";
        status.put("local_endpoint", localEndpoint);

        String lanIp = getLocalIpAddress();
        if (lanIp != null) {
            status.put("lan_ip", lanIp);
            status.put("lan_endpoint", "http://" + lanIp + ":" + mPort + "/mcp");
        }

        JSONObject endpoints = new JSONObject();
        endpoints.put("sse_transport", "GET /sse");
        endpoints.put("message_transport", "POST /message?sessionId={id}");
        endpoints.put("direct_rpc", "POST /mcp");
        status.put("endpoints", endpoints);

        JSONArray toolsList = new JSONArray();
        toolsList.put("browser (Web Automation: observe, screenshot, navigate, click, fill, select, scroll, wait, eval, upload, download, tabs)");
        toolsList.put("read (Read sandbox file)");
        toolsList.put("write (Write sandbox file)");
        toolsList.put("edit (Replace string in sandbox file)");
        toolsList.put("bash (Execute shell command)");
        status.put("tools", toolsList);

        sendJsonResponse(os, 200, status);
    }

    private void handleSseConnection(Socket socket, OutputStream os) throws Exception {
        if (!mRunning) {
            try { socket.close(); } catch (Exception ignored) {}
            return;
        }
        pruneDeadSseSessions();
        if (mSseSessions.size() >= MAX_SSE_SESSIONS) {
            // Actively probe existing SSE sockets on saturation to evict half-open zombie clients.
            sweepAndPingSseSessions();
        }
        if (mSseSessions.size() >= MAX_SSE_SESSIONS) {
            sendJsonResponse(os, 503, new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", JSONObject.NULL)
                .put("error", new JSONObject()
                    .put("code", -32000)
                    .put("message", "Service Unavailable: Too many active MCP SSE connections (limit " + MAX_SSE_SESSIONS + ").")
                ));
            socket.close();
            return;
        }
        socket.setKeepAlive(true);
        socket.setSoTimeout(0);

        String sessionId = "mcp_session_" + System.currentTimeMillis() + "_" + (int)(Math.random() * 100000);
        SseSession session = new SseSession(sessionId, os, socket);

        String sseHeaders = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-cache, no-transform\r\n" +
            "Connection: keep-alive\r\n" +
            "Access-Control-Allow-Origin: *\r\n\r\n";
        os.write(sseHeaders.getBytes(StandardCharsets.US_ASCII));
        os.flush();

        boolean ok = session.sendEvent("endpoint", "/message?sessionId=" + sessionId);
        if (!ok) {
            throw new java.io.IOException("Failed to write initial SSE endpoint event");
        }

        synchronized (this) {
            if (!mRunning) {
                try { socket.close(); } catch (Exception ignored) {}
                return;
            }
            mSseSessions.put(sessionId, session);
            emitLog("[MCP] SSE Client connected (session: " + sessionId + ")");
            getOrCreateHeartbeatExecutor();
        }
        // Return immediately: this frees the worker thread back to mPool instantly!
        // The SSE stream stays active on its socket, and dead connections / periodic pings
        // are pruned and dispatched by mHeartbeatExecutor without tying up worker threads.
    }

    private void pruneDeadSseSessions() {
        for (Map.Entry<String, SseSession> entry : mSseSessions.entrySet()) {
            String sid = entry.getKey();
            SseSession session = entry.getValue();
            if (session.socket.isClosed() || session.socket.isInputShutdown() || session.socket.isOutputShutdown()) {
                mSseSessions.remove(sid);
                try { session.socket.close(); } catch (Exception ignored) {}
            }
        }
    }

    public void sweepAndPingSseSessions() {
        if (!mRunning || mSseSessions.isEmpty()) return;
        for (Map.Entry<String, SseSession> entry : mSseSessions.entrySet()) {
            String sid = entry.getKey();
            SseSession session = entry.getValue();
            if (session.socket.isClosed() || session.socket.isInputShutdown() || session.socket.isOutputShutdown()) {
                mSseSessions.remove(sid);
                try { session.socket.close(); } catch (Exception ignored) {}
                emitLog("[MCP] SSE Client disconnected (session: " + sid + ")");
                continue;
            }
            boolean ok = session.sendEvent("ping", "{}");
            if (!ok) {
                mSseSessions.remove(sid);
                try { session.socket.close(); } catch (Exception ignored) {}
                emitLog("[MCP] SSE Client disconnected (session: " + sid + ")");
            }
        }
    }

    private void handleMcpMessagePost(OutputStream os, Map<String, String> query, byte[] bodyBytes) throws Exception {
        String sessionId = query.get("sessionId");
        if (sessionId == null || sessionId.trim().isEmpty()) {
            sendJsonResponse(os, 400, new JSONObject().put("error", "Missing sessionId query parameter"));
            return;
        }
        sessionId = sessionId.trim();
        SseSession sse = mSseSessions.get(sessionId);
        if (sse == null) {
            sendJsonResponse(os, 404, new JSONObject().put("error", "Unknown or expired SSE session: " + sessionId));
            return;
        }

        String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8).trim();
        if (bodyStr.isEmpty()) {
            sendJsonResponse(os, 400, new JSONObject().put("error", "Empty body"));
            return;
        }

        JSONObject reqJson;
        try {
            reqJson = new JSONObject(bodyStr);
        } catch (Exception e) {
            sendJsonResponse(os, 400, new JSONObject().put("error", "Invalid JSON: " + e.getMessage()));
            return;
        }

        JSONObject rpcResponse = processJsonRpc(reqJson);

        if (rpcResponse != null) {
            boolean sent = sse.sendEvent("message", rpcResponse.toString());
            if (!sent) {
                mSseSessions.remove(sessionId);
                try { sse.socket.close(); } catch (Exception ignored) {}
                emitLog("[MCP] SSE Client disconnected on send failure (session: " + sessionId + ")");
                sendJsonResponse(os, 404, new JSONObject().put("error", "SSE session closed before response delivery: " + sessionId));
                return;
            }
        }
        JSONObject ack = new JSONObject();
        ack.put("status", "accepted");
        ack.put("sessionId", sessionId);
        sendJsonResponse(os, 202, ack);
    }

    private void handleDirectMcpPost(OutputStream os, byte[] bodyBytes) throws Exception {
        String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8).trim();
        if (bodyStr.isEmpty()) {
            sendJsonResponse(os, 400, new JSONObject().put("error", "Empty JSON-RPC body"));
            return;
        }

        JSONObject reqJson;
        try {
            reqJson = new JSONObject(bodyStr);
        } catch (Exception e) {
            sendJsonResponse(os, 400, new JSONObject().put("error", "Invalid JSON: " + e.getMessage()));
            return;
        }

        JSONObject rpcResponse = processJsonRpc(reqJson);
        if (rpcResponse != null) {
            sendJsonResponse(os, 200, rpcResponse);
        } else {
            sendJsonResponse(os, 204, null);
        }
    }

    /**
     * Executes standard JSON-RPC 2.0 MCP commands:
     * - initialize
     * - notifications/initialized
     * - ping
     * - tools/list
     * - tools/call
     */
    private JSONObject processJsonRpc(JSONObject req) {
        Object id = req.opt("id");
        String method = req.optString("method", "");

        if (!req.has("id") || method.startsWith("notifications/")) {
            return null;
        }

        JSONObject resp = new JSONObject();
        try {
            resp.put("jsonrpc", "2.0");
            if (id != null) {
                resp.put("id", id);
            } else {
                resp.put("id", JSONObject.NULL);
            }

            if ("initialize".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("protocolVersion", MCP_PROTOCOL_VERSION);

                JSONObject capabilities = new JSONObject();
                JSONObject toolsCap = new JSONObject();
                toolsCap.put("listChanged", false);
                capabilities.put("tools", toolsCap);
                result.put("capabilities", capabilities);

                JSONObject serverInfo = new JSONObject();
                serverInfo.put("name", MCP_SERVER_NAME);
                serverInfo.put("version", MCP_SERVER_VERSION);
                result.put("serverInfo", serverInfo);

                resp.put("result", result);
                return resp;
            }

            if ("ping".equals(method)) {
                resp.put("result", new JSONObject());
                return resp;
            }

            if ("tools/list".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("tools", AcidSandboxTools.buildMcpToolsList());
                resp.put("result", result);
                return resp;
            }

            if ("tools/call".equals(method)) {
                JSONObject params = req.optJSONObject("params");
                String toolName = params != null ? params.optString("name", "") : "";
                JSONObject toolArgs = params != null ? params.optJSONObject("arguments") : new JSONObject();
                if (toolArgs == null) toolArgs = new JSONObject();

                // Marked as MCP so self-extension tools can refuse the call: this gateway
                // is reachable from any page on the device and must not be able to install
                // persistent scripts.
                AcidSandboxTools.ToolExecResult execRes =
                    mSandboxTools.executeTool(toolName, toolArgs, AcidSandboxTools.ToolSource.MCP);

                resp.put("result", formatMcpToolExecResult(execRes));
                return resp;
            }

            JSONObject err = new JSONObject();
            err.put("code", -32601);
            err.put("message", "Method not found: " + method);
            resp.put("error", err);
            return resp;

        } catch (Exception e) {
            Log.e(TAG, "JSON-RPC handler failed", e);
            try {
                JSONObject err = new JSONObject();
                err.put("code", -32603);
                err.put("message", "Internal JSON-RPC Error: " + e.getMessage());
                resp.put("error", err);
            } catch (Exception ee) {
                Log.w(TAG, "Failed to encode JSON-RPC internal error response", ee);
            }
            return resp;
        }
    }

    static JSONObject formatMcpToolExecResult(AcidSandboxTools.ToolExecResult execRes) throws Exception {
        JSONObject result = new JSONObject();
        JSONArray content = new JSONArray();
        String text = (execRes != null && execRes.outputText != null) ? execRes.outputText : "";
        JSONObject textItem = new JSONObject();
        textItem.put("type", "text");
        textItem.put("text", text);
        content.put(textItem);
        if (execRes != null && execRes.imageBase64 != null && !execRes.imageBase64.isEmpty()) {
            JSONObject imgItem = new JSONObject();
            imgItem.put("type", "image");
            imgItem.put("data", execRes.imageBase64);
            imgItem.put("mimeType", execRes.imageMimeType != null && !execRes.imageMimeType.isEmpty()
                ? execRes.imageMimeType
                : ScreenshotCaptureHelper.DEFAULT_MIME_TYPE);
            content.put(imgItem);
        }
        result.put("content", content);
        result.put("isError", text.startsWith("Error:"));
        return result;
    }

    public static byte[] readChunkedBody(InputStream is, int maxBytes) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        boolean sawTerminator = false;
        while (true) {
            StringBuilder hexSb = new StringBuilder();
            int b;
            while ((b = is.read()) != -1) {
                if (b == '\n') break;
                if (b != '\r') {
                    if (hexSb.length() >= 128) {
                        throw new java.io.IOException("Chunk size line too long");
                    }
                    hexSb.append((char) b);
                }
            }
            String line = hexSb.toString().trim();
            int semi = line.indexOf(';');
            if (semi >= 0) line = line.substring(0, semi).trim();
            if (line.isEmpty()) {
                throw new java.io.IOException("Premature EOF or missing chunk size in chunked body");
            }

            long parsedSize;
            try {
                parsedSize = Long.parseLong(line, 16);
            } catch (NumberFormatException nfe) {
                throw new java.io.IOException("Invalid chunk-size line: " + line);
            }
            if (parsedSize < 0) {
                throw new java.io.IOException("Invalid negative chunk size: " + line);
            }
            if (parsedSize == 0) {
                sawTerminator = true;
                while (true) {
                    StringBuilder trailerSb = new StringBuilder();
                    boolean sawLf = false;
                    while ((b = is.read()) != -1) {
                        if (b == '\n') {
                            sawLf = true;
                            break;
                        }
                        if (b != '\r') {
                            if (trailerSb.length() >= 8192) {
                                throw new java.io.IOException("Chunk trailer line too long");
                            }
                            trailerSb.append((char) b);
                        }
                    }
                    if (!sawLf) {
                        throw new java.io.IOException("Premature EOF in terminating chunk trailer");
                    }
                    if (trailerSb.length() == 0) {
                        break;
                    }
                }
                break;
            }
            if (parsedSize > maxBytes - baos.size()) {
                throw new java.io.IOException("Payload Too Large: chunked transfer exceeds limit (" + maxBytes + " bytes)");
            }
            int chunkSize = (int) parsedSize;
            byte[] chunk = new byte[chunkSize];
            int read = 0;
            while (read < chunkSize) {
                int r = is.read(chunk, read, chunkSize - read);
                if (r < 0) throw new java.io.IOException("Premature EOF inside chunk data");
                read += r;
            }
            baos.write(chunk, 0, read);
            int cr = is.read();
            if (cr == '\r') {
                int lf = is.read();
                if (lf != '\n') {
                    throw new java.io.IOException("Malformed chunk terminator: expected LF after CR");
                }
            } else if (cr != '\n') {
                throw new java.io.IOException("Malformed chunk terminator: expected CRLF");
            }
        }
        if (!sawTerminator) {
            throw new java.io.IOException("Missing terminating 0-byte chunk");
        }
        return baos.toByteArray();
    }
}
