package com.acid.browser;

import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Handles cross-origin {@code GM_xmlhttpRequest} requests on background threads,
 * bypassing WebView CORS restrictions and supporting text, JSON, and binary (Blob/ArrayBuffer)
 * response transformations.
 */
public class UserscriptHttpHandler {

    private static final String TAG = "AcidUserscriptHttp";
    private static final int DEFAULT_TIMEOUT_MS = 15000;
    private static final int MAX_RESPONSE_BYTES = 10 * 1024 * 1024; // 10 MB safe cap for JS evaluation

    public interface ProxyPortProvider {
        int getActiveLocalProxyPort();
    }

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private volatile ProxyPortProvider mProxyPortProvider;

    public void setProxyPortProvider(ProxyPortProvider provider) {
        mProxyPortProvider = provider;
    }

    /** In-flight requests by script-chosen id, so GM_xmlhttpRequest(...).abort() works. */
    private final java.util.concurrent.ConcurrentHashMap<String, Inflight> mInflight =
        new java.util.concurrent.ConcurrentHashMap<String, Inflight>();

    private static final class Inflight {
        volatile boolean aborted = false;
        volatile JSONObject details;
        volatile HttpURLConnection conn;
        volatile AcidAsync.Handle handle;
    }

    public void executeRequest(final WebView webView, final JSONObject details) {
        executeRequest(webView, details, VeilContainerManager.DEFAULT_CONTAINER_ID);
    }

    public void executeRequest(final WebView webView, final JSONObject details, final String containerId) {
        if (details == null) return;

        final String reqId = details.optString("id", "");
        final Inflight flight = new Inflight();
        flight.details = details;
        if (!reqId.isEmpty()) mInflight.put(reqId, flight);

        // Fire-and-forget lifecycle events the script may listen to.
        dispatchCallback(webView, details, startedObject(), "onloadstart");

        flight.handle = AcidAsync.run(new AcidAsync.Task<JSONObject>() {
            @Override
            public JSONObject execute() throws Exception {
                return doHttpRequest(details, flight, null, containerId);
            }
        }, new AcidAsync.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject responseObj) {
                if (!reqId.isEmpty()) mInflight.remove(reqId);
                if (flight.aborted) return;
                dispatchCallback(webView, details, responseObj, "onreadystatechange");
                dispatchCallback(webView, details, responseObj, "onload");
            }

            @Override
            public void onError(Exception error) {
                if (!reqId.isEmpty()) mInflight.remove(reqId);
                if (flight.aborted) return;
                boolean timedOut = error instanceof java.net.SocketTimeoutException;
                Log.w(TAG, "GM_xmlhttpRequest " + (timedOut ? "timed out" : "failed"), error);
                JSONObject errObj = new JSONObject();
                try {
                    errObj.put("error", error.getMessage() != null ? error.getMessage() : "Network error");
                    errObj.put("status", 0);
                    errObj.put("statusText", timedOut ? "Timeout" : "Error");
                    errObj.put("readyState", 4);
                    errObj.put("finalUrl", details.optString("url", ""));
                } catch (Exception ignored) {}
                dispatchCallback(webView, details, errObj, timedOut ? "ontimeout" : "onerror");
            }
        });
    }

    /** Cancels a request started by {@link #executeRequest}; the script's onabort fires. */
    public void abort(WebView webView, String reqId) {
        if (reqId == null || reqId.isEmpty()) return;
        Inflight flight = mInflight.remove(reqId);
        if (flight == null) return;
        flight.aborted = true;
        try {
            if (flight.handle != null) flight.handle.cancel();
            if (flight.conn != null) flight.conn.disconnect();
        } catch (Exception ignored) {}
        JSONObject o = new JSONObject();
        try {
            o.put("readyState", 4);
            o.put("status", 0);
            o.put("statusText", "abort");
            o.put("finalUrl", flight.details != null ? flight.details.optString("url", "") : "");
        } catch (Exception ignored) {}
        if (flight.details != null) dispatchCallback(webView, flight.details, o, "onabort");
    }

    private static JSONObject startedObject() {
        JSONObject o = new JSONObject();
        try {
            o.put("readyState", 1);
            o.put("status", 0);
            o.put("statusText", "");
        } catch (Exception ignored) {}
        return o;
    }

    JSONObject executeRequestForTest(JSONObject details, AcidHttp.UrlValidator validator) throws Exception {
        return doHttpRequest(details, new Inflight(), validator, null);
    }

    private JSONObject doHttpRequest(
        JSONObject details,
        Inflight flight,
        AcidHttp.UrlValidator validatorOverride,
        String containerId
    ) throws Exception {
        String urlStr = details.optString("url", "").trim();
        if (urlStr.isEmpty()) {
            throw new IllegalArgumentException("Missing request url");
        }

        String method = details.optString("method", "GET").toUpperCase();
        int timeout = details.optInt("timeout", DEFAULT_TIMEOUT_MS);
        if (timeout <= 0) timeout = DEFAULT_TIMEOUT_MS;

        String responseType = details.optString("responseType", "text").toLowerCase();
        boolean isBinary = "blob".equals(responseType) || "arraybuffer".equals(responseType) || "stream".equals(responseType);

        String ua = details.optString("v_ua", "");
        if (ua.isEmpty()) {
            ua = AcidHttp.userAgent();
        }

        JSONObject headers = details.optJSONObject("headers");
        String data = details.optString("data", null);

        Map<String, String> customHeaders = new java.util.LinkedHashMap<String, String>();
        if (headers != null) {
            Iterator<?> keys = headers.keys();
            while (keys.hasNext()) {
                String key = (String) keys.next();
                customHeaders.put(key, headers.optString(key));
            }
        }

        String currentUrl = urlStr;
        HttpURLConnection conn = null;
        int statusCode = 0;
        String statusText = "";
        Map<String, List<String>> headerFields = null;

        int localProxyPort = mProxyPortProvider != null ? mProxyPortProvider.getActiveLocalProxyPort() : 0;
        Proxy proxy = localProxyPort > 0
            ? new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", localProxyPort))
            : Proxy.NO_PROXY;
        CookieManager cookieMgr = resolveCookieManager(containerId);

        boolean connected = false;
        for (int redirects = 0; redirects <= AcidHttp.MAX_REDIRECTS; redirects++) {
            URL url = new URL(currentUrl);
            if (validatorOverride != null) {
                validatorOverride.validate(url);
            } else {
                validateAllowedHttpTarget(url);
            }
            HttpURLConnection nextConn = (HttpURLConnection) url.openConnection(proxy);
            conn = nextConn;
            flight.conn = nextConn;
            boolean transferOwnership = false;
            try {
                nextConn.setRequestMethod(method);
                nextConn.setConnectTimeout(timeout);
                nextConn.setReadTimeout(timeout);
                nextConn.setInstanceFollowRedirects(false); // Manually handle redirects to enforce security policy and sync cookies
                nextConn.setRequestProperty("User-Agent", ua);

                // Inject site cookies if available (isolated to the tab's container)
                try {
                    if (cookieMgr != null) {
                        String cookie = cookieMgr.getCookie(currentUrl);
                        if (cookie != null && !cookie.isEmpty()) {
                            nextConn.setRequestProperty("Cookie", cookie);
                        }
                    }
                } catch (Throwable ignored) {}

                // Apply custom headers
                for (Map.Entry<String, String> entry : customHeaders.entrySet()) {
                    nextConn.setRequestProperty(entry.getKey(), entry.getValue());
                }

                // Request body for POST / PUT / PATCH
                if (data != null && ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method))) {
                    nextConn.setDoOutput(true);
                    byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
                    nextConn.setFixedLengthStreamingMode(bytes.length);
                    OutputStream out = nextConn.getOutputStream();
                    try {
                        out.write(bytes);
                        out.flush();
                    } finally {
                        out.close();
                    }
                }

                statusCode = nextConn.getResponseCode();
                statusText = nextConn.getResponseMessage();
                if (statusText == null) statusText = "";

                // Synchronize Set-Cookie headers back to isolated container CookieManager
                headerFields = nextConn.getHeaderFields();
                if (headerFields != null) {
                    for (Map.Entry<String, List<String>> entry : headerFields.entrySet()) {
                        String key = entry.getKey();
                        if (key != null && "set-cookie".equalsIgnoreCase(key)) {
                            for (String val : entry.getValue()) {
                                try {
                                    if (cookieMgr != null && val != null) {
                                        cookieMgr.setCookie(currentUrl, val);
                                    }
                                } catch (Throwable ignored) {}
                            }
                        }
                    }
                }

                // Handle cross-protocol/cross-origin redirects according to RFC 7235 & Fetch standard
                if (AcidHttp.isRedirectStatus(statusCode)) {
                    String loc = nextConn.getHeaderField("Location");
                    if (loc != null && !loc.trim().isEmpty()) {
                        URL nextUrl = new URL(new URL(currentUrl), loc.trim());
                        validateAllowedHttpTarget(nextUrl);
                        if (!AcidHttp.isSameOrigin(new URL(currentUrl), nextUrl)) {
                            AcidHttp.stripSensitiveHeaders(customHeaders);
                        }
                        currentUrl = nextUrl.toString();
                        if (statusCode == HttpURLConnection.HTTP_SEE_OTHER
                            || statusCode == HttpURLConnection.HTTP_MOVED_PERM
                            || statusCode == HttpURLConnection.HTTP_MOVED_TEMP) {
                            method = "GET";
                            data = null;
                            stripBodyHeadersForGet(customHeaders);
                        }
                        continue;
                    }
                }
                connected = true;
                transferOwnership = true;
                break;
            } finally {
                if (!transferOwnership) {
                    if (flight.conn == nextConn) {
                        flight.conn = null;
                    }
                    try {
                        nextConn.disconnect();
                    } catch (Throwable ignored) {}
                }
            }
        }

        if (!connected || conn == null) {
            throw new java.io.IOException("Too many redirects (max 5)");
        }

        try {
            if (cookieMgr != null) {
                cookieMgr.flush();
            }
        } catch (Throwable ignored) {}

        // Extract response headers
        StringBuilder rawHeaders = new StringBuilder();
        headerFields = conn.getHeaderFields();
        String contentType = "application/octet-stream";
        if (headerFields != null) {
            for (Map.Entry<String, List<String>> entry : headerFields.entrySet()) {
                String key = entry.getKey();
                if (key != null) {
                    for (String val : entry.getValue()) {
                        rawHeaders.append(key).append(": ").append(val).append("\r\n");
                        if ("content-type".equalsIgnoreCase(key) && val != null) {
                            contentType = val;
                        }
                    }
                }
            }
        }

        // Read response body safely with guaranteed resource cleanup
        byte[] bodyBytes = new byte[0];
        String finalUrl = conn.getURL().toString();
        InputStream in = null;
        try {
            if (statusCode >= 200 && statusCode < 400) {
                in = conn.getInputStream();
            } else {
                in = conn.getErrorStream();
            }

            if (in != null) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (bos.size() + n > MAX_RESPONSE_BYTES) {
                        throw new java.io.IOException("Response body exceeds " + MAX_RESPONSE_BYTES + " byte limit");
                    }
                    bos.write(buf, 0, n);
                }
                bodyBytes = bos.toByteArray();
            }
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) {}
            }
            conn.disconnect();
        }

        JSONObject resp = new JSONObject();
        resp.put("status", statusCode);
        resp.put("statusText", statusText);
        resp.put("readyState", 4);
        resp.put("responseHeaders", rawHeaders.toString());
        resp.put("finalUrl", finalUrl);
        resp.put("responseType", responseType);

        if (isBinary) {
            String base64 = Base64.encodeToString(bodyBytes, Base64.NO_WRAP);
            resp.put("responseDataUrl", "data:" + contentType + ";base64," + base64);
            resp.put("responseText", "");
        } else {
            resp.put("responseText", decodeTextBody(bodyBytes, contentType));
        }

        return resp;
    }

    /**
     * Accurately resolves response text charset following HTTP header specifications
     * and HTML in-band meta charset declarations before falling back to UTF-8.
     */
    public static String decodeTextBody(byte[] bodyBytes, String contentType) {
        if (bodyBytes == null || bodyBytes.length == 0) return "";
        Charset cs = resolveCharset(contentType, bodyBytes);
        return new String(bodyBytes, cs);
    }

    public static Charset resolveCharset(String contentType, byte[] bodyBytes) {
        if (contentType != null) {
            String lower = contentType.toLowerCase(java.util.Locale.ROOT);
            int idx = lower.indexOf("charset=");
            if (idx >= 0) {
                String csStr = lower.substring(idx + 8).trim();
                int semi = csStr.indexOf(';');
                if (semi >= 0) csStr = csStr.substring(0, semi).trim();
                csStr = csStr.replace("\"", "").replace("'", "").trim();
                if (!csStr.isEmpty()) {
                    try {
                        if (Charset.isSupported(csStr)) {
                            return Charset.forName(csStr);
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }

        // Sniff HTML meta charset in the first 1024 bytes if Content-Type is text/html or unspecified
        if (bodyBytes != null && bodyBytes.length > 0) {
            int inspectLen = Math.min(bodyBytes.length, 1024);
            String snippet = new String(bodyBytes, 0, inspectLen, StandardCharsets.US_ASCII).toLowerCase(java.util.Locale.ROOT);
            if (snippet.contains("<html") || snippet.contains("<!doctype")) {
                int metaCharsetIdx = snippet.indexOf("charset=");
                if (metaCharsetIdx >= 0) {
                    String after = snippet.substring(metaCharsetIdx + 8).trim();
                    after = after.replace("\"", "").replace("'", "").replace("/>", "").replace(">", "");
                    int end = 0;
                    while (end < after.length() && (Character.isLetterOrDigit(after.charAt(end)) || after.charAt(end) == '-' || after.charAt(end) == '_')) {
                        end++;
                    }
                    if (end > 0) {
                        String csStr = after.substring(0, end).trim();
                        try {
                            if (Charset.isSupported(csStr)) {
                                return Charset.forName(csStr);
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            }
        }

        return StandardCharsets.UTF_8;
    }

    /**
     * Calls the page-side callback registered under {@code event} ({@code onload}, ...). The
     * names are random per request and were published by the injected closure.
     */
    private void dispatchCallback(
        final WebView webView,
        final JSONObject details,
        final JSONObject responseObj,
        final String event
    ) {
        if (webView == null || details == null || responseObj == null) return;
        final String cbName = details.optString(event, "");
        if (cbName.isEmpty()) return;

        final boolean last = !"onloadstart".equals(event) && !"onreadystatechange".equals(event)
            && !"onprogress".equals(event);

        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    String name = JSONObject.quote(cbName);
                    String js = "try{if(window.__acid_dispatch_http_cb){window.__acid_dispatch_http_cb("
                        + name + "," + responseObj.toString() + "," + last + ");}else{var _f=window["
                        + name + "];if(typeof _f==='function'){" + (last ? "delete window[" + name + "];" : "")
                        + "_f(" + responseObj.toString() + ");}}}catch(e){console.error('[AcidUserscriptHttpCallbackError]',e);}";
                    webView.evaluateJavascript(js, null);
                } catch (Exception e) {
                    Log.w(TAG, "Failed to dispatch userscript HTTP callback", e);
                }
            }
        });
    }

    private static CookieManager resolveCookieManager(String containerId) {
        try {
            if (containerId != null && !containerId.trim().isEmpty()) {
                return VeilContainerManager.getCookieManagerForContainer(containerId);
            }
            return CookieManager.getInstance();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Enforces HTTP(S)-only transport and blocks SSRF attempts against the local Acid MCP control port.
     */
    public static void validateAllowedHttpTarget(URL url) throws SecurityException {
        AcidHttp.validateHttpTargetForSsrf(url, false, "GM_xmlhttpRequest");
    }

    private static void stripBodyHeadersForGet(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) return;
        java.util.Iterator<Map.Entry<String, String>> it = headers.entrySet().iterator();
        while (it.hasNext()) {
            String k = it.next().getKey();
            if (k == null) continue;
            String lower = k.trim().toLowerCase(java.util.Locale.ROOT);
            if ("content-type".equals(lower)
                || "content-length".equals(lower)
                || "transfer-encoding".equals(lower)) {
                it.remove();
            }
        }
    }
}
