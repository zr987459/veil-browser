package com.acid.browser;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Local unauthenticated HTTP/CONNECT loopback proxy tunnel (bound strictly to {@code 127.0.0.1}
 * on an ephemeral random port).
 *
 * <ul>
 *   <li>Accepts local unauthenticated HTTP and {@code CONNECT} traffic from WebView / {@link java.net.HttpURLConnection};</li>
 *   <li>Forwards to upstream HTTP (Basic UTF-8 auth) or SOCKS5 (RFC 1928/1929 UTF-8 auth) proxies;</li>
 *   <li>Enforces SOCKS5 {@code ATYP=0x03} remote DNS resolution for domain targets (never resolving target domains locally);</li>
 *   <li>Never returns {@code 407 Proxy Authentication Required} to WebView (returns {@code 502}/{@code 503} on error).</li>
 * </ul>
 */
public final class VeilProxyTunnel implements AutoCloseable {

    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int HANDSHAKE_SO_TIMEOUT_MS = 15_000;
    private static final int PLAIN_HTTP_SO_TIMEOUT_MS = 60_000;
    private static final int RELAY_BUF_SIZE = 16 * 1024;

    public static final class ProxyEndpoint {
        public final String type; // "http" or "socks5"
        public final String host;
        public final int port;
        public final String username;
        public final String password;
        public final String rawNormalized;

        public ProxyEndpoint(
            String type,
            String host,
            int port,
            String username,
            String password
        ) {
            this.type = "socks5".equalsIgnoreCase(type) ? "socks5" : "http";
            this.host = host == null ? "" : host.trim();
            this.port = port;
            this.username = username == null ? "" : username;
            this.password = password == null ? "" : password;
            String auth = hasAuth() ? (this.username + ":" + this.password + "@") : "";
            this.rawNormalized = this.type + "://" + auth + formatHostPort(this.host, this.port);
        }

        public boolean hasAuth() {
            return !username.isEmpty() || !password.isEmpty();
        }

        public boolean isSocks5() {
            return "socks5".equals(type);
        }

        public String signature() {
            return rawNormalized;
        }

        public String toMaskedDisplay() {
            String hostPort = formatHostPort(host, port);
            if (hasAuth()) {
                return type + "://***@" + hostPort;
            }
            return type + "://" + hostPort;
        }

        public static final String NODE_URI_PREFIX = "veil-node://";

        public static boolean isVeilNodeUri(String raw) {
            return raw != null && raw.trim().toLowerCase(Locale.ROOT).startsWith(NODE_URI_PREFIX);
        }

        public static String formatMaskedDisplay(String raw) {
            if (isVeilNodeUri(raw)) {
                return VeilProxySubscriptionManager.resolveMaskedDisplay(raw);
            }
            ProxyEndpoint ep = parse(raw);
            return ep != null ? ep.toMaskedDisplay() : "***";
        }

        /**
         * Parses an upstream proxy URL such as:
         * <ul>
         *   <li>{@code http://host:port} or {@code http://user:pass@host:port}</li>
         *   <li>{@code socks5://host:port}, {@code socks5h://user:pass@host:port}, {@code socks://host:port}</li>
         *   <li>{@code host:port} (defaults to {@code http})</li>
         * </ul>
         * Returns {@code null} for empty/{@code "direct"} or invalid input.
         */
        public static ProxyEndpoint parse(String raw) {
            if (raw == null) return null;
            String s = raw.trim();
            if (s.isEmpty() || "direct".equalsIgnoreCase(s)) {
                return null;
            }

            String type;
            String rest;
            int schemeIdx = s.indexOf("://");
            if (schemeIdx >= 0) {
                String scheme = s.substring(0, schemeIdx).trim().toLowerCase(Locale.ROOT);
                rest = s.substring(schemeIdx + 3).trim();
                if ("http".equals(scheme)) {
                    type = "http";
                } else if ("socks5".equals(scheme) || "socks5h".equals(scheme) || "socks".equals(scheme)) {
                    type = "socks5";
                } else {
                    return null;
                }
            } else {
                type = "http";
                rest = s;
            }

            if (rest.isEmpty()) return null;
            // Strip trailing path/slash if present (e.g., http://1.2.3.4:8080/)
            int slash = rest.indexOf('/');
            if (slash >= 0) {
                String after = rest.substring(slash);
                if (!"/".equals(after)) return null;
                rest = rest.substring(0, slash);
            }

            String username = "";
            String password = "";
            String hostPortPart = rest;
            int at = rest.lastIndexOf('@');
            if (at >= 0) {
                String userInfo = rest.substring(0, at);
                hostPortPart = rest.substring(at + 1);
                if (hostPortPart.isEmpty()) return null;
                int colon = userInfo.indexOf(':');
                if (colon >= 0) {
                    username = decodeCredentialPart(userInfo.substring(0, colon));
                    password = decodeCredentialPart(userInfo.substring(colon + 1));
                } else {
                    username = decodeCredentialPart(userInfo);
                }
            }

            String host;
            int port;
            if (hostPortPart.startsWith("[")) {
                int close = hostPortPart.indexOf(']');
                if (close <= 1) return null;
                host = hostPortPart.substring(1, close).trim();
                String tail = hostPortPart.substring(close + 1).trim();
                if (!tail.startsWith(":")) return null;
                port = parseValidPort(tail.substring(1));
                if (port < 1) return null;
            } else {
                int colon = hostPortPart.lastIndexOf(':');
                if (colon <= 0 || hostPortPart.indexOf(':') != colon) return null;
                host = hostPortPart.substring(0, colon).trim();
                port = parseValidPort(hostPortPart.substring(colon + 1).trim());
                if (port < 1) return null;
            }

            if (host.isEmpty() || containsWhitespaceOrControl(host)) {
                return null;
            }
            return new ProxyEndpoint(type, host, port, username, password);
        }

        private static int parseValidPort(String s) {
            if (s == null || s.isEmpty()) return -1;
            try {
                int p = Integer.parseInt(s);
                return (p >= 1 && p <= 65535) ? p : -1;
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }

        private static boolean containsWhitespaceOrControl(String s) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c <= 0x20 || c == 0x7F) return true;
            }
            return false;
        }

        private static String decodeCredentialPart(String raw) {
            if (raw == null || raw.isEmpty()) return "";
            try {
                // Preserve literal '+' characters when URL-decoding credentials
                return URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8");
            } catch (Throwable ignored) {
                return raw;
            }
        }

        @Override
        public String toString() {
            return toMaskedDisplay();
        }
    }

    private final ProxyEndpoint endpoint;
    private final ServerSocket server;
    private final int port;
    private final ThreadPoolExecutor pool;
    private final ThreadPoolExecutor relayPool;
    private final Thread acceptThread;
    private final AtomicBoolean open = new AtomicBoolean(true);
    private final Set<Socket> activeSockets = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private volatile String lastHandshakeError = "";

    public VeilProxyTunnel(ProxyEndpoint endpoint) throws IOException {
        if (endpoint == null) {
            throw new IllegalArgumentException("ProxyEndpoint must not be null");
        }
        this.endpoint = endpoint;
        this.server = new ServerSocket(0, 64, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
        this.port = this.server.getLocalPort();
        this.pool = new ThreadPoolExecutor(
            4,
            96,
            30L,
            TimeUnit.SECONDS,
            new SynchronousQueue<Runnable>(),
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "veil-proxy-worker-" + port);
                    t.setDaemon(true);
                    return t;
                }
            }
        );
        this.relayPool = new ThreadPoolExecutor(
            0,
            96,
            30L,
            TimeUnit.SECONDS,
            new SynchronousQueue<Runnable>(),
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "veil-proxy-pump-" + port);
                    t.setDaemon(true);
                    return t;
                }
            }
        );
        this.acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "veil-proxy-accept-" + this.port);
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    public ProxyEndpoint getEndpoint() {
        return endpoint;
    }

    public int getPort() {
        return port;
    }

    public boolean isOpen() {
        return open.get() && !server.isClosed();
    }

    public int activeSocketCount() {
        return activeSockets.size();
    }

    public String getLastHandshakeError() {
        return lastHandshakeError;
    }

    @Override
    public void close() {
        if (!open.compareAndSet(true, false)) return;
        try {
            server.close();
        } catch (Throwable ignored) {}
        for (Socket s : activeSockets) {
            closeQuietly(s);
        }
        activeSockets.clear();
        try {
            pool.shutdownNow();
        } catch (Throwable ignored) {}
        try {
            relayPool.shutdownNow();
        } catch (Throwable ignored) {}
        try {
            acceptThread.interrupt();
        } catch (Throwable ignored) {}
    }

    private void acceptLoop() {
        while (open.get() && !server.isClosed()) {
            Socket client = null;
            try {
                client = server.accept();
                if (!open.get()) {
                    closeQuietly(client);
                    break;
                }
                activeSockets.add(client);
                final Socket c = client;
                try {
                    pool.execute(new Runnable() {
                        @Override
                        public void run() {
                            handleClient(c);
                        }
                    });
                } catch (RejectedExecutionException rex) {
                    try {
                        writeSimpleResponse(c.getOutputStream(), "503 Service Unavailable");
                    } catch (Throwable ignored) {}
                    closeAndUntrack(c);
                }
            } catch (Throwable t) {
                if (client != null) closeAndUntrack(client);
                if (!open.get() || server.isClosed()) break;
            }
        }
    }

    private void handleClient(Socket client) {
        Socket remote = null;
        boolean responseStarted = false;
        try {
            client.setSoTimeout(HANDSHAKE_SO_TIMEOUT_MS);
            client.setTcpNoDelay(true);
            InputStream cin = client.getInputStream();
            OutputStream cout = client.getOutputStream();

            byte[] rawHdr = readHttpHeaderBlock(cin);
            if (rawHdr == null || rawHdr.length == 0) {
                return;
            }
            String hdrText = new String(rawHdr, StandardCharsets.ISO_8859_1);
            String[] lines = splitHttpLines(hdrText);
            if (lines.length == 0 || lines[0].trim().isEmpty()) {
                writeSimpleResponse(cout, "400 Bad Request");
                return;
            }

            String[] reqParts = lines[0].trim().split("\\s+", 3);
            if (reqParts.length < 2) {
                writeSimpleResponse(cout, "400 Bad Request");
                return;
            }
            String method = reqParts[0].toUpperCase(Locale.ROOT);
            String rawTarget = reqParts[1];
            List<String> rawHeaders = new ArrayList<String>();
            for (int i = 1; i < lines.length; i++) {
                if (!lines[i].isEmpty()) rawHeaders.add(lines[i]);
            }

            if ("CONNECT".equals(method)) {
                HostPort hp = parseConnectTarget(rawTarget);
                remote = openTargetViaProxy(hp.host, hp.port);
                cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                cout.flush();
                responseStarted = true;

                client.setSoTimeout(0);
                remote.setSoTimeout(0);
                relay(client, remote, true);
            } else {
                ParsedHttpTarget target = parseHttpRequestTarget(rawTarget, rawHeaders);
                if (!endpoint.isSocks5()) {
                    remote = openUpstreamWithError(target.host, target.port);
                    String reqLine = method + " http://" + formatHostPort(target.host, target.port)
                        + target.pathAndQuery + " HTTP/1.1\r\n";
                    byte[] outHdr = buildForwardHeaders(
                        reqLine,
                        rawHeaders,
                        target,
                        true,
                        endpoint.hasAuth() ? basicAuthHeader(endpoint.username, endpoint.password) : null
                    );
                    OutputStream rout = remote.getOutputStream();
                    rout.write(outHdr);
                    rout.flush();

                    client.setSoTimeout(PLAIN_HTTP_SO_TIMEOUT_MS);
                    remote.setSoTimeout(PLAIN_HTTP_SO_TIMEOUT_MS);
                    final Socket cRef = client;
                    final Socket rRef = remote;
                    relayPool.submit(new Runnable() {
                        @Override
                        public void run() {
                            pump(cRef, rRef);
                        }
                    });

                    byte[] respHdr = readHttpHeaderBlock(remote.getInputStream());
                    if (respHdr == null || respHdr.length == 0) {
                        throw new EOFException("Upstream HTTP proxy closed without response");
                    }
                    String firstLine = extractFirstHttpLine(respHdr);
                    int code = parseHttpStatusCode(firstLine);
                    if (code == 407) {
                        recordHandshakeError(target.host, target.port, "HTTP upstream failed: " + firstLine);
                        throw new IOException("HTTP upstream failed: " + firstLine);
                    }
                    cout.write(respHdr);
                    cout.flush();
                    responseStarted = true;
                    pump(remote, client);
                } else {
                    remote = openTargetViaProxy(target.host, target.port);
                    String reqLine = method + " " + target.pathAndQuery + " HTTP/1.1\r\n";
                    byte[] outHdr = buildForwardHeaders(reqLine, rawHeaders, target, false, null);
                    OutputStream rout = remote.getOutputStream();
                    rout.write(outHdr);
                    rout.flush();

                    responseStarted = true;
                    client.setSoTimeout(PLAIN_HTTP_SO_TIMEOUT_MS);
                    remote.setSoTimeout(PLAIN_HTTP_SO_TIMEOUT_MS);
                    relay(client, remote, false);
                }
            }
        } catch (Throwable t) {
            if (!responseStarted && !client.isClosed()) {
                try {
                    writeSimpleResponse(client.getOutputStream(), "502 Bad Gateway");
                } catch (Throwable ignored) {}
            }
        } finally {
            closeAndUntrack(remote);
            closeAndUntrack(client);
        }
    }

    private Socket openUpstreamWithError(String targetHost, int targetPort) throws IOException {
        try {
            return connectSocket(endpoint.host, endpoint.port);
        } catch (Throwable t) {
            recordHandshakeError(targetHost, targetPort, describeError(t));
            throw asIOException(t);
        }
    }

    private Socket openTargetViaProxy(String targetHost, int targetPort) throws IOException {
        Socket remote = openUpstreamWithError(targetHost, targetPort);
        try {
            if (!endpoint.isSocks5()) {
                sendHttpConnect(remote, targetHost, targetPort, endpoint.username, endpoint.password);
            } else {
                socks5Connect(remote, endpoint.username, endpoint.password, targetHost, targetPort);
            }
            return remote;
        } catch (Throwable t) {
            closeAndUntrack(remote);
            recordHandshakeError(targetHost, targetPort, describeError(t));
            throw asIOException(t);
        }
    }

    private Socket connectSocket(String host, int port) throws IOException {
        if (!open.get()) throw new IOException("Tunnel closed");
        Socket s = new Socket();
        activeSockets.add(s);
        try {
            s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            s.setSoTimeout(HANDSHAKE_SO_TIMEOUT_MS);
            s.setTcpNoDelay(true);
            return s;
        } catch (Throwable t) {
            closeAndUntrack(s);
            if (t instanceof IOException) throw (IOException) t;
            throw new IOException(t.getMessage(), t);
        }
    }

    private static void sendHttpConnect(
        Socket remote,
        String targetHost,
        int targetPort,
        String user,
        String pass
    ) throws IOException {
        String authority = formatHostPort(targetHost, targetPort);
        StringBuilder sb = new StringBuilder();
        sb.append("CONNECT ").append(authority).append(" HTTP/1.1\r\n");
        sb.append("Host: ").append(authority).append("\r\n");
        if ((user != null && !user.isEmpty()) || (pass != null && !pass.isEmpty())) {
            sb.append("Proxy-Authorization: ").append(basicAuthHeader(user, pass)).append("\r\n");
        }
        sb.append("\r\n");
        OutputStream out = remote.getOutputStream();
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        byte[] respHdr = readHttpHeaderBlock(remote.getInputStream());
        if (respHdr == null || respHdr.length == 0) {
            throw new EOFException("HTTP CONNECT upstream closed without response");
        }
        String firstLine = extractFirstHttpLine(respHdr);
        if (firstLine == null) {
            throw new IOException("Invalid HTTP CONNECT response");
        }
        int code = parseHttpStatusCode(firstLine);
        if (code < 200 || code >= 300) {
            throw new IOException("HTTP CONNECT failed: " + firstLine);
        }
    }

    private static String extractFirstHttpLine(byte[] respHdr) {
        if (respHdr == null || respHdr.length == 0) return null;
        String respText = new String(respHdr, StandardCharsets.ISO_8859_1);
        String[] lines = splitHttpLines(respText);
        return lines.length == 0 ? null : lines[0];
    }

    private static int parseHttpStatusCode(String statusLine) {
        if (statusLine == null || statusLine.isEmpty()) return -1;
        String[] parts = statusLine.trim().split("\\s+", 3);
        if (parts.length < 2) return -1;
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /**
     * RFC 1928 / RFC 1929 SOCKS5 handshake strictly enforcing remote DNS ({@code ATYP=0x03})
     * for non-IP domain targets, and pure-string literal parsing for IPv4 ({@code 0x01}) / IPv6 ({@code 0x04}).
     */
    static byte socks5Connect(
        Socket s,
        String user,
        String pass,
        String targetHost,
        int targetPort
    ) throws IOException {
        if (targetHost == null || targetHost.isEmpty()) {
            throw new IOException("SOCKS5 target host is empty");
        }
        String cleanHost = unwrapBrackets(targetHost);
        if (cleanHost.isEmpty()) {
            throw new IOException("SOCKS5 target host is empty");
        }

        byte atypByte;
        byte[] addrPayload;
        byte[] literalIp = parseIpLiteral(cleanHost);
        if (literalIp != null) {
            atypByte = (literalIp.length == 16) ? (byte) 0x04 : (byte) 0x01;
            addrPayload = literalIp;
        } else {
            byte[] hostBytes = cleanHost.getBytes(StandardCharsets.UTF_8);
            if (hostBytes.length < 1 || hostBytes.length > 255) {
                throw new IOException("SOCKS5 domain length invalid: " + hostBytes.length);
            }
            atypByte = 0x03;
            addrPayload = new byte[1 + hostBytes.length];
            addrPayload[0] = (byte) hostBytes.length;
            System.arraycopy(hostBytes, 0, addrPayload, 1, hostBytes.length);
        }

        boolean hasAuth = (user != null && !user.isEmpty()) || (pass != null && !pass.isEmpty());
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();

        if (hasAuth) {
            out.write(new byte[] {0x05, 0x02, 0x00, 0x02});
        } else {
            out.write(new byte[] {0x05, 0x01, 0x00});
        }
        out.flush();

        byte[] methodResp = readFully(in, 2);
        if ((methodResp[0] & 0xFF) != 0x05) {
            throw new IOException("SOCKS5 unexpected version: " + (methodResp[0] & 0xFF));
        }
        int chosen = methodResp[1] & 0xFF;
        if (chosen == 0x02) {
            if (!hasAuth) throw new IOException("SOCKS5 requires auth but no credentials supplied");
            byte[] ub = (user == null ? "" : user).getBytes(StandardCharsets.UTF_8);
            byte[] pb = (pass == null ? "" : pass).getBytes(StandardCharsets.UTF_8);
            if (ub.length > 255 || pb.length > 255) {
                throw new IOException("SOCKS5 username/password exceeds 255 bytes");
            }
            byte[] authReq = new byte[3 + ub.length + pb.length];
            authReq[0] = 0x01;
            authReq[1] = (byte) ub.length;
            System.arraycopy(ub, 0, authReq, 2, ub.length);
            authReq[2 + ub.length] = (byte) pb.length;
            System.arraycopy(pb, 0, authReq, 3 + ub.length, pb.length);
            out.write(authReq);
            out.flush();

            byte[] authResp = readFully(in, 2);
            if ((authResp[0] & 0xFF) != 0x01 || (authResp[1] & 0xFF) != 0x00) {
                throw new IOException("SOCKS5 auth failed: status=" + (authResp[1] & 0xFF));
            }
        } else if (chosen != 0x00) {
            throw new IOException("SOCKS5 unsupported auth method: " + chosen);
        }

        byte[] req = new byte[4 + addrPayload.length + 2];
        req[0] = 0x05;
        req[1] = 0x01; // CONNECT
        req[2] = 0x00; // RSV
        req[3] = atypByte;
        System.arraycopy(addrPayload, 0, req, 4, addrPayload.length);
        req[4 + addrPayload.length] = (byte) ((targetPort >> 8) & 0xFF);
        req[5 + addrPayload.length] = (byte) (targetPort & 0xFF);
        out.write(req);
        out.flush();

        byte[] repHdr = readFully(in, 4);
        if ((repHdr[0] & 0xFF) != 0x05) {
            throw new IOException("SOCKS5 unexpected reply version: " + (repHdr[0] & 0xFF));
        }
        int rep = repHdr[1] & 0xFF;
        if (rep != 0x00) {
            throw new IOException("SOCKS5 CONNECT failed: rep=" + rep);
        }
        int atyp = repHdr[3] & 0xFF;
        if (atyp == 0x01) {
            readFully(in, 6);
        } else if (atyp == 0x03) {
            int len = readUnsignedByte(in);
            readFully(in, len + 2);
        } else if (atyp == 0x04) {
            readFully(in, 18);
        } else {
            throw new IOException("SOCKS5 invalid reply ATYP: " + atyp);
        }
        return atypByte;
    }

    private static String unwrapBrackets(String host) {
        if (host == null) return "";
        String h = host.trim();
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            return h.substring(1, h.length() - 1).trim();
        }
        return h;
    }

    static byte[] parseIpLiteral(String host) {
        if (host == null || host.isEmpty()) return null;
        String clean = unwrapBrackets(host);
        byte[] v4 = parseIpv4Literal(clean);
        if (v4 != null) return v4;
        if (clean.indexOf(':') >= 0) {
            return parseIpv6Literal(clean);
        }
        return null;
    }

    static byte[] parseIpv4Literal(String s) {
        if (s == null || s.isEmpty() || s.length() > 15) return null;
        byte[] out = new byte[4];
        int part = 0;
        int val = 0;
        int digits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                if (digits == 1 && val == 0) return null;
                val = val * 10 + (c - '0');
                if (val > 255) return null;
                digits++;
            } else if (c == '.') {
                if (digits == 0 || part >= 3) return null;
                out[part++] = (byte) val;
                val = 0;
                digits = 0;
            } else {
                return null;
            }
        }
        if (part != 3 || digits == 0) return null;
        out[3] = (byte) val;
        return out;
    }

    static byte[] parseIpv6Literal(String s) {
        if (s == null || s.length() < 2 || s.length() > 45) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F')
                || c == ':' || c == '.';
            if (!ok) return null;
        }
        int dbl = s.indexOf("::");
        if (dbl >= 0 && s.indexOf("::", dbl + 2) >= 0) return null;

        List<Integer> left = new ArrayList<Integer>();
        List<Integer> right = new ArrayList<Integer>();
        byte[] v4 = null;

        if (dbl < 0) {
            String[] parts = s.split(":", -1);
            for (int i = 0; i < parts.length; i++) {
                String p = parts[i];
                if (p.indexOf('.') >= 0) {
                    if (i != parts.length - 1) return null;
                    v4 = parseIpv4Literal(p);
                    if (v4 == null) return null;
                } else {
                    Integer g = parseHexGroup(p);
                    if (g == null) return null;
                    left.add(g);
                }
            }
        } else {
            String lStr = s.substring(0, dbl);
            String rStr = s.substring(dbl + 2);
            if (!lStr.isEmpty()) {
                if (lStr.indexOf('.') >= 0) return null;
                String[] parts = lStr.split(":", -1);
                for (String p : parts) {
                    Integer g = parseHexGroup(p);
                    if (g == null) return null;
                    left.add(g);
                }
            }
            if (!rStr.isEmpty()) {
                String[] parts = rStr.split(":", -1);
                for (int i = 0; i < parts.length; i++) {
                    String p = parts[i];
                    if (p.indexOf('.') >= 0) {
                        if (i != parts.length - 1) return null;
                        v4 = parseIpv4Literal(p);
                        if (v4 == null) return null;
                    } else {
                        Integer g = parseHexGroup(p);
                        if (g == null) return null;
                        right.add(g);
                    }
                }
            }
        }

        int v4Groups = v4 != null ? 2 : 0;
        int total = left.size() + right.size() + v4Groups;
        if (dbl < 0) {
            if (total != 8) return null;
        } else {
            if (total >= 8) return null;
        }

        byte[] out = new byte[16];
        int idx = 0;
        for (int g : left) {
            out[idx++] = (byte) ((g >> 8) & 0xFF);
            out[idx++] = (byte) (g & 0xFF);
        }
        int zeros = 8 - total;
        for (int z = 0; z < zeros; z++) {
            out[idx++] = 0;
            out[idx++] = 0;
        }
        for (int g : right) {
            out[idx++] = (byte) ((g >> 8) & 0xFF);
            out[idx++] = (byte) (g & 0xFF);
        }
        if (v4 != null) {
            out[idx++] = v4[0];
            out[idx++] = v4[1];
            out[idx++] = v4[2];
            out[idx++] = v4[3];
        }
        return out;
    }

    private static Integer parseHexGroup(String p) {
        if (p == null || p.isEmpty() || p.length() > 4) return null;
        int val = 0;
        for (int i = 0; i < p.length(); i++) {
            int d = Character.digit(p.charAt(i), 16);
            if (d < 0) return null;
            val = (val << 4) | d;
        }
        return val;
    }

    private void recordHandshakeError(String targetHost, int targetPort, String detail) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        String ts = sdf.format(new Date());
        String cleanHost = targetHost == null ? "" : sanitizeSecrets(targetHost);
        String cleanDetail = detail == null ? "" : sanitizeSecrets(detail);
        String target = cleanHost.isEmpty() ? "" : (formatHostPort(cleanHost, targetPort) + " ");
        lastHandshakeError = "[" + ts + "] " + target + cleanDetail;
    }

    private String sanitizeSecrets(String s) {
        if (s == null || s.isEmpty()) return "";
        String out = s.replaceAll("(://)[^/@\\s]+@", "$1***@");
        out = scrubSecret(out, endpoint.password, 2);
        out = scrubSecret(out, endpoint.username, 3);
        return out;
    }

    private static String scrubSecret(String text, String secret, int minLen) {
        if (text == null || secret == null || secret.length() < minLen) return text;
        return text.replace(secret, "***");
    }

    private static String describeError(Throwable t) {
        if (t == null) return "unknown error";
        String msg = t.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            return t.getClass().getSimpleName();
        }
        return msg.trim();
    }

    private static IOException asIOException(Throwable t) {
        if (t instanceof IOException) return (IOException) t;
        return new IOException(t == null ? "Proxy handshake failed" : t.getMessage(), t);
    }

    static byte[] readHttpHeaderBlock(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
        int state = 0;
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if (buf.size() > MAX_HEADER_BYTES) {
                throw new IOException("HTTP header too large (>64KB)");
            }
            if (state == 0) {
                state = (b == '\r') ? 1 : 0;
            } else if (state == 1) {
                state = (b == '\n') ? 2 : (b == '\r' ? 1 : 0);
            } else if (state == 2) {
                state = (b == '\r') ? 3 : 0;
            } else {
                if (b == '\n') {
                    return buf.toByteArray();
                }
                state = (b == '\r') ? 1 : 0;
            }
        }
        return buf.size() == 0 ? null : throwEof();
    }

    private static byte[] throwEof() throws IOException {
        throw new EOFException("Unexpected EOF before end of HTTP headers");
    }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] b = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) throw new EOFException("SOCKS5 stream closed prematurely");
            off += n;
        }
        return b;
    }

    private static int readUnsignedByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("SOCKS5 stream closed prematurely");
        return b;
    }

    private void relay(final Socket client, final Socket remote, boolean isConnect) {
        try {
            Future<?> upFuture = relayPool.submit(new Runnable() {
                @Override
                public void run() {
                    pump(client, remote);
                }
            });
            pump(remote, client);
            if (!isConnect) {
                closeAndUntrack(remote);
                closeAndUntrack(client);
            } else {
                try {
                    upFuture.get(1000, TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
            closeAndUntrack(remote);
            closeAndUntrack(client);
        } finally {
            closeAndUntrack(remote);
            closeAndUntrack(client);
        }
    }

    private static void pump(Socket src, Socket dst) {
        byte[] buf = new byte[RELAY_BUF_SIZE];
        try {
            InputStream in = src.getInputStream();
            OutputStream out = dst.getOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
            try {
                dst.shutdownOutput();
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {
            try {
                dst.shutdownOutput();
            } catch (Throwable ignored2) {}
        }
    }

    private static byte[] buildForwardHeaders(
        String reqLine,
        List<String> rawHeaders,
        ParsedHttpTarget target,
        boolean viaHttpProxy,
        String proxyAuthHeader
    ) {
        StringBuilder sb = new StringBuilder(512);
        sb.append(reqLine);
        boolean hasHost = false;
        for (String h : rawHeaders) {
            int colon = h.indexOf(':');
            if (colon <= 0) continue;
            String name = h.substring(0, colon).trim();
            String low = name.toLowerCase(Locale.ROOT);
            if ("proxy-authorization".equals(low)
                || "proxy-connection".equals(low)
                || "connection".equals(low)
                || "keep-alive".equals(low)) {
                continue;
            }
            if (!viaHttpProxy && low.startsWith("proxy-")) {
                continue;
            }
            if ("host".equals(low)) hasHost = true;
            sb.append(h).append("\r\n");
        }
        if (!hasHost) {
            sb.append("Host: ").append(formatHostPort(target.host, target.port)).append("\r\n");
        }
        sb.append("Connection: close\r\n");
        if (viaHttpProxy) {
            sb.append("Proxy-Connection: close\r\n");
            if (proxyAuthHeader != null && !proxyAuthHeader.isEmpty()) {
                sb.append("Proxy-Authorization: ").append(proxyAuthHeader).append("\r\n");
            }
        }
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String basicAuthHeader(String user, String pass) {
        String raw = (user == null ? "" : user) + ":" + (pass == null ? "" : pass);
        return "Basic " + Base64.encodeToString(raw.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    private static String[] splitHttpLines(String headerBlock) {
        String trimmed = headerBlock;
        while (trimmed.endsWith("\r\n")) {
            trimmed = trimmed.substring(0, trimmed.length() - 2);
        }
        return trimmed.split("\r\n");
    }

    private static final class HostPort {
        final String host;
        final int port;
        HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    private static final class ParsedHttpTarget {
        final String host;
        final int port;
        final String pathAndQuery;
        ParsedHttpTarget(String host, int port, String pathAndQuery) {
            this.host = host;
            this.port = port;
            this.pathAndQuery = pathAndQuery;
        }
    }

    private static HostPort parseConnectTarget(String authority) throws IOException {
        return parseAuthority(authority, 443);
    }

    private static ParsedHttpTarget parseHttpRequestTarget(String rawTarget, List<String> rawHeaders) throws IOException {
        String t = rawTarget == null ? "" : rawTarget.trim();
        int hash = t.indexOf('#');
        if (hash >= 0) t = t.substring(0, hash);

        if (t.regionMatches(true, 0, "http://", 0, 7)) {
            String rest = t.substring(7);
            int slash = rest.indexOf('/');
            int q = rest.indexOf('?');
            int pathStart = (slash >= 0 && q >= 0) ? Math.min(slash, q) : Math.max(slash, q);
            String authority = pathStart >= 0 ? rest.substring(0, pathStart) : rest;
            String pathAndQuery = pathStart >= 0 ? rest.substring(pathStart) : "/";
            if (pathAndQuery.startsWith("?")) pathAndQuery = "/" + pathAndQuery;
            HostPort hp = parseAuthority(authority, 80);
            return new ParsedHttpTarget(hp.host, hp.port, pathAndQuery);
        }

        String hostHdr = null;
        for (String h : rawHeaders) {
            int c = h.indexOf(':');
            if (c > 0 && "host".equalsIgnoreCase(h.substring(0, c).trim())) {
                hostHdr = h.substring(c + 1).trim();
                break;
            }
        }
        if (hostHdr == null || hostHdr.isEmpty()) {
            throw new IOException("Plain HTTP request missing absolute URI and Host header: " + rawTarget);
        }
        HostPort hp = parseAuthority(hostHdr, 80);
        String pq = t.isEmpty() ? "/" : (t.startsWith("/") ? t : "/" + t);
        return new ParsedHttpTarget(hp.host, hp.port, pq);
    }

    private static HostPort parseAuthority(String authority, int defaultPort) throws IOException {
        String a = authority == null ? "" : authority.trim();
        if (a.isEmpty()) throw new IOException("Target authority is empty");
        if (a.startsWith("[")) {
            int close = a.indexOf(']');
            if (close <= 1) throw new IOException("Invalid IPv6 authority: " + authority);
            String host = a.substring(1, close).trim();
            String tail = a.substring(close + 1).trim();
            int port = defaultPort;
            if (tail.startsWith(":")) {
                port = parsePort(tail.substring(1), authority);
            } else if (!tail.isEmpty()) {
                throw new IOException("Invalid target port: " + authority);
            }
            return new HostPort(host, port);
        }
        int colon = a.lastIndexOf(':');
        if (colon > 0 && a.indexOf(':') == colon) {
            String host = a.substring(0, colon).trim();
            int port = parsePort(a.substring(colon + 1).trim(), authority);
            return new HostPort(host, port);
        }
        return new HostPort(a, defaultPort);
    }

    private static int parsePort(String s, String raw) throws IOException {
        try {
            int p = Integer.parseInt(s);
            if (p >= 1 && p <= 65535) return p;
        } catch (NumberFormatException ignored) {}
        throw new IOException("Invalid port: " + raw);
    }

    private static String formatHostPort(String host, int port) {
        if (host.contains(":") && !host.startsWith("[")) {
            return "[" + host + "]:" + port;
        }
        return host + ":" + port;
    }

    private static void writeSimpleResponse(OutputStream out, String status) throws IOException {
        String resp = "HTTP/1.1 " + status + "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private void closeAndUntrack(Socket s) {
        if (s == null) return;
        activeSockets.remove(s);
        closeQuietly(s);
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Throwable ignored) {}
    }
}
