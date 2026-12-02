package com.acid.browser;

import android.content.Context;
import android.os.Build;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebStorage;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Isolated per-container Cookie extractor, Cookie-Editor JSON / Header codec,
 * localStorage reader helper, and local Cookie Vault snapshot store.
 *
 * <p>Strictly routes all WebView cookie reads and writes through
 * {@link VeilContainerManager#getCookieManagerForContainer(String)} so non-default
 * containers never touch the default {@link CookieManager}.
 */
public final class VeilCookieManager {

    private static final String TAG = "VeilCookieMgr";
    public static final String VAULT_FILE = "veil_cookie_vault.json";

    /** Common multi-label public suffixes for accurate eTLD+1 registrable host extraction. */
    private static final Set<String> SECOND_LEVEL_PUBLIC_SUFFIXES = new HashSet<String>(Arrays.asList(
        "co.uk", "org.uk", "ac.uk", "gov.uk", "net.uk", "me.uk",
        "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn", "ac.cn",
        "com.hk", "org.hk", "edu.hk", "gov.hk",
        "com.tw", "org.tw", "net.tw", "edu.tw", "gov.tw",
        "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp",
        "com.au", "net.au", "org.au", "edu.au", "gov.au",
        "com.sg", "org.sg", "edu.sg",
        "co.kr", "or.kr", "ne.kr", "re.kr",
        "com.br", "net.br", "org.br",
        "com.mx", "org.mx",
        "co.in", "net.in", "org.in", "gen.in",
        "co.nz", "net.nz", "org.nz",
        "com.tr", "co.za", "com.ar", "com.my", "com.ph", "co.id", "co.th", "com.vn"
    ));

    /**
     * Known anonymous/CDN/analytics/consent/UI-preference/CSRF noise cookies that do not
     * indicate an authenticated or stateful user account session.
     */
    private static final Set<String> ANONYMOUS_NOISE_COOKIE_EXACT = new HashSet<String>(Arrays.asList(
        "__cf_bm", "cf_clearance", "_cfuvid", "__cflb",
        "_ga", "_gid", "_fbp", "_fbc", "__gads", "__gpi",
        "awsalbcors",
        "theme", "color-theme", "lang", "language", "locale", "next_locale", "i18next",
        "optanonconsent", "optanonalertboxclosed",
        "__host-next-auth.csrf-token", "csrftoken", "_csrf", "xsrf-token"
    ));

    private static final String[] ANONYMOUS_NOISE_COOKIE_PREFIXES = new String[]{
        "_ga_", "_gat", "awsalb", "cookieconsent", "__utm",
        "hm_lvt_", "hm_lpvt_", "_ym_", "_hj", "intercom-device-id", "ph_"
    };

    public static final class CookieEntry {
        public final String name;
        public final String value;
        public final String domain;
        public final String path;
        public final boolean secure;
        public final boolean httpOnly;
        public final String sameSite;
        public final double expirationDate;

        public CookieEntry(
            String name,
            String value,
            String domain,
            String path,
            boolean secure,
            boolean httpOnly
        ) {
            this(name, value, domain, path, secure, httpOnly, "", 0.0);
        }

        public CookieEntry(
            String name,
            String value,
            String domain,
            String path,
            boolean secure,
            boolean httpOnly,
            String sameSite,
            double expirationDate
        ) {
            this.name = name == null ? "" : name.trim();
            this.value = value == null ? "" : value;
            this.domain = domain == null ? "" : domain.trim();
            this.path = (path == null || path.trim().isEmpty()) ? "/" : path.trim();
            this.secure = secure;
            this.httpOnly = httpOnly;
            this.sameSite = sameSite == null ? "" : sameSite.trim();
            this.expirationDate = expirationDate > 0 ? expirationDate : 0.0;
        }

        public JSONObject toJson(String fallbackDomain, boolean fallbackSecure) {
            JSONObject o = new JSONObject();
            try {
                boolean isHost = name.startsWith("__Host-");
                boolean isSecurePrefix = isHost || name.startsWith("__Secure-");
                o.put("name", name);
                o.put("value", value);
                String dom = !domain.isEmpty() ? domain : (fallbackDomain != null ? fallbackDomain : "");
                if (isHost && dom != null) {
                    dom = dom.trim();
                    while (dom.startsWith(".")) {
                        dom = dom.substring(1);
                    }
                }
                o.put("domain", dom);
                o.put("path", isHost ? "/" : path);
                o.put("secure", secure || fallbackSecure || isSecurePrefix);
                o.put("httpOnly", httpOnly);
                if (isHost) {
                    o.put("hostOnly", true);
                }
                if (!sameSite.isEmpty()) {
                    o.put("sameSite", sameSite);
                }
                if (expirationDate > 0) {
                    o.put("expirationDate", expirationDate);
                }
            } catch (Exception ignored) {}
            return o;
        }
    }

    public static final class CookieSnapshot {
        public final String id;
        public final String containerId;
        public final String host;
        public final String label;
        public final String cookieHeader;
        public final String cookiesJson;
        public final int cookieCount;
        public final long savedAt;

        public CookieSnapshot(
            String id,
            String containerId,
            String host,
            String label,
            String cookieHeader,
            String cookiesJson,
            int cookieCount,
            long savedAt
        ) {
            this.id = (id == null || id.trim().isEmpty()) ? UUID.randomUUID().toString() : id.trim();
            this.containerId = VeilContainerManager.normalizeContainerId(containerId);
            this.host = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
            this.label = label == null ? "" : label.trim();
            this.cookieHeader = cookieHeader == null ? "" : cookieHeader;
            this.cookiesJson = cookiesJson == null ? "[]" : cookiesJson;
            this.cookieCount = Math.max(0, cookieCount);
            this.savedAt = savedAt > 0L ? savedAt : System.currentTimeMillis();
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("containerId", containerId);
                o.put("host", host);
                o.put("label", label);
                o.put("cookieHeader", cookieHeader);
                o.put("cookiesJson", cookiesJson);
                o.put("cookieCount", cookieCount);
                o.put("savedAt", savedAt);
            } catch (Exception ignored) {}
            return o;
        }

        public static CookieSnapshot fromJson(JSONObject o) {
            if (o == null) return null;
            String id = o.optString("id", "");
            String containerId = o.optString("containerId", VeilContainerManager.DEFAULT_CONTAINER_ID);
            String host = o.optString("host", "");
            String label = o.optString("label", "");
            String header = o.optString("cookieHeader", "");
            String json = o.optString("cookiesJson", "[]");
            int count = o.optInt("cookieCount", 0);
            long savedAt = o.optLong("savedAt", 0L);
            if (id.isEmpty()) id = UUID.randomUUID().toString();
            return new CookieSnapshot(id, containerId, host, label, header, json, count, savedAt);
        }
    }

    public static final class ImportResult {
        public final boolean ok;
        public final int importedCount;
        public final String message;

        public ImportResult(boolean ok, int importedCount, String message) {
            this.ok = ok;
            this.importedCount = importedCount;
            this.message = message == null ? "" : message;
        }
    }

    private final File mVaultFile;
    private final Object mLock = new Object();
    private final List<CookieSnapshot> mSnapshots = new ArrayList<CookieSnapshot>();

    public VeilCookieManager(Context context) {
        this(context != null ? new File(context.getFilesDir(), VAULT_FILE) : null);
    }

    /** Pure-Java testable constructor taking an explicit vault file. */
    public VeilCookieManager(File vaultFile) {
        mVaultFile = vaultFile;
        loadVault();
    }

    // ------------------------------------------------------------------ Host & URL Helpers

    /**
     * Extracts the raw hostname (without scheme, userinfo, port, path, or IPv6 brackets)
     * in lowercase. Returns {@code ""} for non-network URLs ({@code about:}, {@code file:}, etc.).
     */
    public static String extractRawHost(String url) {
        if (url == null) return "";
        String s = url.trim();
        if (s.isEmpty()) return "";
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("about:")
            || lower.startsWith("file:")
            || lower.startsWith("data:")
            || lower.startsWith("javascript:")
            || lower.startsWith("blob:")
            || lower.startsWith("acid:")) {
            return "";
        }
        int schemeIdx = s.indexOf("://");
        if (schemeIdx >= 0) {
            String scheme = s.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme) && !"ws".equals(scheme) && !"wss".equals(scheme)) {
                return "";
            }
            s = s.substring(schemeIdx + 3);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        int at = s.lastIndexOf('@');
        if (at >= 0) s = s.substring(at + 1);

        s = s.trim();
        if (s.isEmpty()) return "";

        String host;
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close <= 1) return "";
            host = s.substring(1, close).trim();
        } else {
            int colon = s.lastIndexOf(':');
            if (colon > 0 && s.indexOf(':') == colon) {
                host = s.substring(0, colon).trim();
            } else {
                host = s;
            }
        }
        while (host.startsWith(".")) host = host.substring(1);
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        return host.toLowerCase(Locale.ROOT);
    }

    /**
     * Extracts the registrable base domain (eTLD+1), e.g.:
     * <ul>
     *   <li>{@code https://sub.hark.com/path} -> {@code hark.com}</li>
     *   <li>{@code https://a.b.co.uk:8443/x} -> {@code b.co.uk}</li>
     *   <li>{@code http://192.168.1.1:8080/} -> {@code 192.168.1.1}</li>
     *   <li>{@code http://localhost:3000/} -> {@code localhost}</li>
     * </ul>
     */
    public static String extractRegistrableHost(String url) {
        String host = extractRawHost(url);
        if (host.isEmpty()) return "";
        if ("localhost".equals(host) || host.indexOf(':') >= 0 || isIpv4Literal(host)) {
            return host;
        }
        String[] parts = host.split("\\.");
        if (parts.length <= 2) {
            return host;
        }
        String lastTwo = parts[parts.length - 2] + "." + parts[parts.length - 1];
        if (SECOND_LEVEL_PUBLIC_SUFFIXES.contains(lastTwo) && parts.length >= 3) {
            return parts[parts.length - 3] + "." + lastTwo;
        }
        return lastTwo;
    }

    private static boolean isIpv4Literal(String s) {
        return VeilProxyTunnel.parseIpv4Literal(s) != null;
    }

    public static boolean isSameSiteHost(String urlA, String urlB) {
        String a = extractRegistrableHost(urlA);
        String b = extractRegistrableHost(urlB);
        return !a.isEmpty() && a.equals(b);
    }

    // ------------------------------------------------------------------ Cookie Codecs (Pure Static)

    /**
     * Parses a standard HTTP {@code Cookie} header ({@code k1=v1; k2=v2}) into ordered entries.
     * Supports newline-separated pairs and strips optional {@code Cookie:} prefix.
     */
    public static List<CookieEntry> parseCookieHeader(String rawHeader) {
        if (rawHeader == null) return Collections.emptyList();
        String trimmed = rawHeader.trim();
        if (trimmed.isEmpty()) return Collections.emptyList();
        if (trimmed.regionMatches(true, 0, "Cookie:", 0, 7)) {
            trimmed = trimmed.substring(7).trim();
        }
        Map<String, CookieEntry> dedup = new LinkedHashMap<String, CookieEntry>();
        String[] segments = trimmed.split("[;\r\n]+");
        for (String seg : segments) {
            if (seg == null) continue;
            String item = seg.trim();
            if (item.isEmpty()) continue;
            int eq = item.indexOf('=');
            if (eq <= 0) continue;
            String name = item.substring(0, eq).trim();
            String value = item.substring(eq + 1).trim();
            if (name.isEmpty() || containsControlOrSeparator(name)) continue;
            dedup.put(name, normalizeCookiePrefixEntry(new CookieEntry(name, value, "", "/", false, false)));
        }
        return new ArrayList<CookieEntry>(dedup.values());
    }

    /** Formats cookie entries as {@code k1=v1; k2=v2}. */
    public static String formatCookieHeader(List<CookieEntry> entries) {
        if (entries == null || entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (CookieEntry e : entries) {
            if (e == null || e.name.isEmpty()) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.name).append('=').append(e.value);
        }
        return sb.toString();
    }

    /** Formats cookie entries as Cookie-Editor compatible JSON array string. */
    public static String formatCookieEditorJson(List<CookieEntry> entries, String host, boolean secure) {
        JSONArray arr = new JSONArray();
        String fallbackDomain = host == null ? "" : host.trim();
        if (entries != null) {
            for (CookieEntry e : entries) {
                if (e == null || e.name.isEmpty()) continue;
                arr.put(e.toJson(fallbackDomain, secure));
            }
        }
        try {
            return arr.toString(2);
        } catch (Exception ignored) {
            return arr.toString();
        }
    }

    /**
     * Auto-detects and parses imported cookies from either:
     * <ul>
     *   <li>Cookie-Editor JSON array ({@code [{name, value, domain, path, secure, httpOnly}, ...]}),
     *       single JSON object, or {@code {"cookies": [...]}} wrapper;</li>
     *   <li>HTTP {@code Cookie} header ({@code k1=v1; k2=v2}).</li>
     * </ul>
     * Never throws on malformed input; returns an empty list when nothing valid is parsed.
     */
    public static List<CookieEntry> parseImportedCookies(String rawInput, String defaultDomain) {
        if (rawInput == null) return Collections.emptyList();
        String s = rawInput.trim();
        if (s.isEmpty()) return Collections.emptyList();
        String cleanDefDomain = defaultDomain == null ? "" : defaultDomain.trim();

        if (s.startsWith("[")) {
            try {
                JSONArray arr = new JSONArray(s);
                return parseJsonArray(arr, cleanDefDomain);
            } catch (Throwable ignored) {
                return Collections.emptyList();
            }
        }
        if (s.startsWith("{")) {
            try {
                JSONObject obj = new JSONObject(s);
                JSONArray arr = obj.optJSONArray("cookies");
                if (arr != null) {
                    return parseJsonArray(arr, cleanDefDomain);
                }
                CookieEntry single = parseJsonEntry(obj, cleanDefDomain);
                if (single != null) {
                    return Collections.singletonList(single);
                }
                return Collections.emptyList();
            } catch (Throwable ignored) {
                return Collections.emptyList();
            }
        }

        if (isNetscapeCookieFormat(s)) {
            List<CookieEntry> netscape = parseNetscapeCookies(s, cleanDefDomain);
            if (!netscape.isEmpty()) {
                return netscape;
            }
        }

        List<CookieEntry> headerEntries = parseCookieHeader(s);
        if (cleanDefDomain.isEmpty() || headerEntries.isEmpty()) {
            return headerEntries;
        }
        List<CookieEntry> withDomain = new ArrayList<CookieEntry>(headerEntries.size());
        for (CookieEntry e : headerEntries) {
            withDomain.add(normalizeCookiePrefixEntry(
                new CookieEntry(e.name, e.value, cleanDefDomain, "/", e.secure, e.httpOnly, e.sameSite, e.expirationDate)
            ));
        }
        return withDomain;
    }

    public static boolean isNetscapeCookieFormat(String raw) {
        if (raw == null) return false;
        String[] lines = raw.split("[\r\n]+");
        for (String line : lines) {
            if (line == null) continue;
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.startsWith("# Netscape HTTP Cookie File") || trimmed.startsWith("#HttpOnly_")) {
                return true;
            }
            if (!trimmed.startsWith("#") && trimmed.split("\t", -1).length >= 7) {
                return true;
            }
        }
        return false;
    }

    public static List<CookieEntry> parseNetscapeCookies(String raw, String defaultDomain) {
        if (raw == null) return Collections.emptyList();
        String[] lines = raw.split("[\r\n]+");
        List<CookieEntry> out = new ArrayList<CookieEntry>();
        for (String line : lines) {
            if (line == null) continue;
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            boolean httpOnly = false;
            if (trimmed.startsWith("#HttpOnly_")) {
                httpOnly = true;
                trimmed = trimmed.substring("#HttpOnly_".length());
            } else if (trimmed.startsWith("#")) {
                continue;
            }
            String[] cols = trimmed.split("\t", -1);
            if (cols.length < 7) continue;
            String domain = cols[0].trim();
            if (domain.isEmpty()) domain = defaultDomain == null ? "" : defaultDomain.trim();
            String path = cols[2].trim();
            if (path.isEmpty()) path = "/";
            boolean secure = "TRUE".equalsIgnoreCase(cols[3].trim());
            double exp = 0.0;
            try {
                exp = Double.parseDouble(cols[4].trim());
            } catch (Throwable ignored) {}
            String name = cols[5].trim();
            String value = cols[6];
            if (name.isEmpty() || containsControlOrSeparator(name)) continue;
            out.add(normalizeCookiePrefixEntry(new CookieEntry(name, value, domain, path, secure, httpOnly, "", exp)));
        }
        return out;
    }

    private static List<CookieEntry> parseJsonArray(JSONArray arr, String defaultDomain) {
        if (arr == null || arr.length() == 0) return Collections.emptyList();
        List<CookieEntry> out = new ArrayList<CookieEntry>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            CookieEntry entry = parseJsonEntry(obj, defaultDomain);
            if (entry != null) {
                out.add(entry);
            }
        }
        return out;
    }

    private static CookieEntry parseJsonEntry(JSONObject obj, String defaultDomain) {
        if (obj == null) return null;
        String name = obj.optString("name", "").trim();
        if (name.isEmpty() || containsControlOrSeparator(name)) return null;
        if (!obj.has("value")) return null;
        String value = obj.isNull("value") ? "" : obj.optString("value", "");
        String domain = obj.optString("domain", "").trim();
        if (domain.isEmpty()) domain = defaultDomain;
        String path = obj.optString("path", "/").trim();
        if (path.isEmpty()) path = "/";
        boolean secure = obj.optBoolean("secure", false);
        boolean httpOnly = obj.optBoolean("httpOnly", false);
        String sameSite = obj.optString("sameSite", "").trim();
        double expirationDate = obj.optDouble("expirationDate", 0.0);
        if (Double.isNaN(expirationDate) || Double.isInfinite(expirationDate) || expirationDate < 0) {
            expirationDate = 0.0;
        }
        return normalizeCookiePrefixEntry(
            new CookieEntry(name, value, domain, path, secure, httpOnly, sameSite, expirationDate)
        );
    }

    /**
     * Enforces RFC6265bis {@code __Secure-} and {@code __Host-} cookie prefix security invariants:
     * <ul>
     *   <li>{@code __Secure-} / {@code __Host-}: forces {@code secure = true};</li>
     *   <li>{@code __Host-}: additionally forces {@code path = "/"} and strips any leading dot from {@code domain}.</li>
     * </ul>
     */
    public static CookieEntry normalizeCookiePrefixEntry(CookieEntry entry) {
        if (entry == null) return null;
        String name = entry.name;
        boolean isHost = name.startsWith("__Host-");
        boolean isSecurePrefix = isHost || name.startsWith("__Secure-");
        if (!isHost && !isSecurePrefix) {
            return entry;
        }
        boolean secure = true;
        String path = isHost ? "/" : entry.path;
        String domain = entry.domain;
        if (isHost && domain != null) {
            domain = domain.trim();
            while (domain.startsWith(".")) {
                domain = domain.substring(1);
            }
        }
        return new CookieEntry(
            name,
            entry.value,
            domain,
            path,
            secure,
            entry.httpOnly,
            entry.sameSite,
            entry.expirationDate
        );
    }

    private static boolean containsControlOrSeparator(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == ';' || c == ',' || c == '=') {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ Isolated Container Cookie Operations

    public static String readCookieHeaderFromContainer(String containerId, String url) {
        if (url == null || url.trim().isEmpty()) return "";
        CookieManager cm = VeilContainerManager.getCookieManagerForContainer(containerId);
        if (cm == null) return null;
        try {
            String raw = cm.getCookie(url);
            return raw == null ? "" : raw;
        } catch (Throwable t) {
            Log.w(TAG, "getCookie failed for container=" + containerId, t);
            return "";
        }
    }

    public static List<CookieEntry> readEntriesFromContainer(String containerId, String url) {
        String raw = readCookieHeaderFromContainer(containerId, url);
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        return parseCookieHeader(raw);
    }

    /**
     * Returns {@code true} if {@code name} matches a known anonymous/CDN/analytics/UI-preference
     * or CSRF token cookie that should not cause an unrelated container to appear as logged-in.
     */
    public static boolean isAnonymousNoiseCookieName(String name) {
        if (name == null) return true;
        String low = name.trim().toLowerCase(Locale.ROOT);
        if (low.isEmpty()) return true;
        if (ANONYMOUS_NOISE_COOKIE_EXACT.contains(low)) {
            return true;
        }
        for (int i = 0; i < ANONYMOUS_NOISE_COOKIE_PREFIXES.length; i++) {
            if (low.startsWith(ANONYMOUS_NOISE_COOKIE_PREFIXES[i])) {
                return true;
            }
        }
        return false;
    }

    /**
     * Semantic session cookie check: parses {@code rawCookieHeader} and returns {@code true}
     * only if at least 1 non-anonymous/session/business cookie exists.
     */
    public static boolean hasMeaningfulSessionCookie(String rawCookieHeader) {
        List<CookieEntry> entries = parseCookieHeader(rawCookieHeader);
        if (entries.isEmpty()) return false;
        for (int i = 0; i < entries.size(); i++) {
            CookieEntry entry = entries.get(i);
            if (entry != null && !entry.name.isEmpty() && !isAnonymousNoiseCookieName(entry.name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads deduplicated cookie entries across the page URL and registrable host roots
     * inside {@code containerId}.
     */
    public static List<CookieEntry> readEntriesForUrlAndHost(
        String containerId,
        String url,
        String registrableHost
    ) {
        Map<String, CookieEntry> combined = new LinkedHashMap<String, CookieEntry>();
        String rawHost = extractRawHost(url);
        String regHost = (registrableHost != null && !registrableHost.trim().isEmpty())
            ? registrableHost.trim().toLowerCase(Locale.ROOT)
            : extractRegistrableHost(url);
        List<String> probeUrls = new ArrayList<String>(5);
        if (url != null && !url.trim().isEmpty()) probeUrls.add(url.trim());
        if (!rawHost.isEmpty()) {
            probeUrls.add("https://" + rawHost + "/");
            probeUrls.add("http://" + rawHost + "/");
        }
        if (!regHost.isEmpty() && !regHost.equals(rawHost)) {
            probeUrls.add("https://" + regHost + "/");
            probeUrls.add("http://" + regHost + "/");
        }
        for (int i = 0; i < probeUrls.size(); i++) {
            List<CookieEntry> list = readEntriesFromContainer(containerId, probeUrls.get(i));
            if (list != null) {
                for (int j = 0; j < list.size(); j++) {
                    CookieEntry e = list.get(j);
                    if (e != null && !e.name.isEmpty() && !combined.containsKey(e.name)) {
                        combined.put(e.name, e);
                    }
                }
            }
        }
        return new ArrayList<CookieEntry>(combined.values());
    }

    /**
     * Expires and flushes all cookies for {@code containerId} on {@code url}, {@code rawHost},
     * and {@code registrableHost} (covering both host-only and domain-wide cookies).
     */
    public static int clearSiteCookies(String containerId, String url, String registrableHost) {
        CookieManager cm = VeilContainerManager.getCookieManagerForContainer(containerId);
        if (cm == null) return 0;

        String rawHost = extractRawHost(url);
        String regHost = (registrableHost != null && !registrableHost.trim().isEmpty())
            ? registrableHost.trim().toLowerCase(Locale.ROOT)
            : extractRegistrableHost(url);

        Set<String> targetUrls = new java.util.LinkedHashSet<String>();
        if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
            targetUrls.add(url);
        }
        if (!rawHost.isEmpty()) {
            targetUrls.add("https://" + rawHost + "/");
            targetUrls.add("http://" + rawHost + "/");
        }
        if (!regHost.isEmpty()) {
            targetUrls.add("https://" + regHost + "/");
            targetUrls.add("http://" + regHost + "/");
        }
        if (targetUrls.isEmpty()) return 0;

        Set<String> cookieNames = new java.util.LinkedHashSet<String>();
        for (String target : targetUrls) {
            try {
                String header = cm.getCookie(target);
                List<CookieEntry> entries = parseCookieHeader(header);
                for (CookieEntry e : entries) {
                    if (e != null && !e.name.isEmpty()) {
                        cookieNames.add(e.name);
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (cookieNames.isEmpty()) {
            flushQuietly(cm);
            return 0;
        }

        Set<String> domainCandidates = new java.util.LinkedHashSet<String>();
        domainCandidates.add("");
        if (!rawHost.isEmpty()) {
            domainCandidates.add(rawHost);
            domainCandidates.add("." + rawHost);
        }
        if (!regHost.isEmpty()) {
            domainCandidates.add(regHost);
            domainCandidates.add("." + regHost);
        }

        for (String name : cookieNames) {
            for (String target : targetUrls) {
                for (String dom : domainCandidates) {
                    String domAttr = dom.isEmpty() ? "" : ("; Domain=" + dom);
                    try {
                        cm.setCookie(target, name + "=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/" + domAttr);
                        cm.setCookie(target, name + "=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/; Secure" + domAttr);
                    } catch (Throwable ignored) {}
                }
            }
        }
        flushQuietly(cm);
        return cookieNames.size();
    }

    /**
     * Clears WebStorage (localStorage / IndexedDB) for {@code originUrl} / host in {@code containerId}.
     */
    public static void clearSiteWebStorage(String containerId, String originUrl, String registrableHost) {
        WebStorage ws = VeilContainerManager.getWebStorageForContainer(containerId);
        if (ws == null) return;
        String rawHost = extractRawHost(originUrl);
        String regHost = (registrableHost != null && !registrableHost.trim().isEmpty())
            ? registrableHost.trim().toLowerCase(Locale.ROOT)
            : extractRegistrableHost(originUrl);
        Set<String> origins = new java.util.LinkedHashSet<String>();
        String normOrigin = VeilSitePrivacyManager.normalizeOrigin(originUrl);
        if (!normOrigin.isEmpty()) origins.add(normOrigin);
        if (!rawHost.isEmpty()) {
            origins.add("https://" + rawHost);
            origins.add("http://" + rawHost);
        }
        if (!regHost.isEmpty()) {
            origins.add("https://" + regHost);
            origins.add("http://" + regHost);
        }
        for (String origin : origins) {
            try {
                ws.deleteOrigin(origin);
            } catch (Throwable ignored) {}
        }
    }

    public static ImportResult importCookiesToContainer(
        String containerId,
        String pageUrl,
        List<CookieEntry> entries
    ) {
        if (entries == null || entries.isEmpty()) {
            return new ImportResult(false, 0, "未解析到有效的 Cookie 条目");
        }
        CookieManager cm = VeilContainerManager.getCookieManagerForContainer(containerId);
        if (cm == null) {
            return new ImportResult(false, 0, "隔离容器 Cookie 存储不可用");
        }
        try {
            cm.setAcceptCookie(true);
        } catch (Throwable ignored) {}

        String pageHost = extractRawHost(pageUrl);
        boolean pageHttps = pageUrl != null && pageUrl.trim().toLowerCase(Locale.ROOT).startsWith("https://");
        int count = 0;

        for (CookieEntry rawEntry : entries) {
            CookieEntry entry = normalizeCookiePrefixEntry(rawEntry);
            if (entry == null || entry.name.isEmpty()) continue;
            String targetUrl = resolveCookieTargetUrl(pageUrl, pageHost, pageHttps, entry);
            if (targetUrl.isEmpty()) continue;

            boolean isHostPrefix = entry.name.startsWith("__Host-");
            StringBuilder setCookie = new StringBuilder();
            setCookie.append(entry.name).append('=').append(entry.value);
            String path = isHostPrefix ? "/" : (entry.path.isEmpty() ? "/" : entry.path);
            setCookie.append("; Path=").append(path);

            String entryDom = entry.domain;
            if (!isHostPrefix && !entryDom.isEmpty()) {
                String cleanDom = entryDom.startsWith(".") ? entryDom.substring(1) : entryDom;
                String targetHost = extractRawHost(targetUrl);
                if (!cleanDom.isEmpty() && hostMatchesDomain(targetHost, cleanDom)) {
                    setCookie.append("; Domain=").append(entryDom);
                }
            }
            if (entry.secure) {
                setCookie.append("; Secure");
            }
            if (entry.httpOnly) {
                setCookie.append("; HttpOnly");
            }
            try {
                cm.setCookie(targetUrl, setCookie.toString());
                count++;
            } catch (Throwable t) {
                Log.w(TAG, "setCookie failed for " + entry.name, t);
            }
        }
        flushQuietly(cm);
        return count > 0
            ? new ImportResult(true, count, "成功注入 " + count + " 条 Cookie")
            : new ImportResult(false, 0, "未能写入任何 Cookie，请检查当前网址或 Cookie 格式");
    }

    private static String resolveCookieTargetUrl(
        String pageUrl,
        String pageHost,
        boolean pageHttps,
        CookieEntry entry
    ) {
        String dom = entry.domain == null ? "" : entry.domain.trim();
        while (dom.startsWith(".")) dom = dom.substring(1);
        boolean useHttps = pageHttps || entry.secure;
        String scheme = useHttps ? "https://" : "http://";

        if (!dom.isEmpty()) {
            if (!pageHost.isEmpty() && hostMatchesDomain(pageHost, dom)) {
                if (entry.secure && !pageHttps && pageUrl != null && pageUrl.startsWith("http://")) {
                    return "https://" + pageUrl.substring(7);
                }
                return pageUrl != null && !pageUrl.isEmpty() ? pageUrl : (scheme + pageHost + "/");
            }
            return scheme + dom + (entry.path.isEmpty() ? "/" : entry.path);
        }
        if (pageUrl != null && !pageUrl.trim().isEmpty() && !pageHost.isEmpty()) {
            if (entry.secure && !pageHttps && pageUrl.startsWith("http://")) {
                return "https://" + pageUrl.substring(7);
            }
            return pageUrl;
        }
        return "";
    }

    private static boolean hostMatchesDomain(String host, String domain) {
        if (host == null || domain == null || host.isEmpty() || domain.isEmpty()) return false;
        String h = host.toLowerCase(Locale.ROOT);
        String d = domain.toLowerCase(Locale.ROOT);
        return h.equals(d) || h.endsWith("." + d);
    }

    public static void flushContainerCookies(String containerId) {
        if (Build.VERSION.SDK_INT < 21) return;
        CookieManager cm = VeilContainerManager.getCookieManagerForContainer(containerId);
        flushQuietly(cm);
    }

    public static void flushQuietly(CookieManager cm) {
        if (cm == null || Build.VERSION.SDK_INT < 21) return;
        try {
            cm.flush();
        } catch (Throwable ignored) {}
    }

    public static String buildLocalStorageExtractJs() {
        return "(function(){"
            + "try{"
            + "var out={};"
            + "for(var i=0;i<localStorage.length;i++){"
            + "var k=localStorage.key(i);"
            + "if(k!==null)out[k]=localStorage.getItem(k);"
            + "}"
            + "return JSON.stringify(out,null,2);"
            + "}catch(e){return JSON.stringify({error:String(e)});}"
            + "})();";
    }

    // ------------------------------------------------------------------ Local Cookie Vault Snapshots

    private void loadVault() {
        synchronized (mLock) {
            mSnapshots.clear();
            if (mVaultFile == null || !mVaultFile.exists()) return;
            try {
                String raw = AcidIo.readFileUtf8(mVaultFile);
                if (raw == null || raw.trim().isEmpty()) return;
                JSONObject root = new JSONObject(raw);
                JSONArray arr = root.optJSONArray("snapshots");
                if (arr == null) return;
                for (int i = 0; i < arr.length(); i++) {
                    CookieSnapshot snap = CookieSnapshot.fromJson(arr.optJSONObject(i));
                    if (snap != null) {
                        mSnapshots.add(snap);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed to read veil_cookie_vault.json", t);
            }
        }
    }

    private boolean saveVaultSync() {
        if (mVaultFile == null) return false;
        String payload;
        synchronized (mLock) {
            JSONObject root = new JSONObject();
            try {
                root.put("version", 1);
                JSONArray arr = new JSONArray();
                for (CookieSnapshot s : mSnapshots) {
                    arr.put(s.toJson());
                }
                root.put("snapshots", arr);
            } catch (Exception ignored) {}
            payload = root.toString();
        }
        try {
            File parent = mVaultFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            File tmp = new File(mVaultFile.getAbsolutePath() + ".tmp");
            AcidIo.writeFileUtf8(tmp, payload);
            if (!tmp.renameTo(mVaultFile)) {
                AcidIo.writeFileUtf8(mVaultFile, payload);
                tmp.delete();
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to persist veil_cookie_vault.json", t);
            return false;
        }
    }

    public CookieSnapshot saveSnapshot(
        String containerId,
        String host,
        String label,
        List<CookieEntry> entries,
        boolean secure
    ) {
        if (entries == null || entries.isEmpty()) return null;
        String normHost = extractRegistrableHost(host);
        if (normHost.isEmpty()) {
            normHost = extractRawHost(host);
        }
        if (normHost.isEmpty()) {
            normHost = host == null ? "unknown" : host.trim().toLowerCase(Locale.ROOT);
        }
        String header = formatCookieHeader(entries);
        String json = formatCookieEditorJson(entries, normHost, secure);
        String finalLabel = (label == null || label.trim().isEmpty()) ? normHost : label.trim();
        CookieSnapshot snap = new CookieSnapshot(
            UUID.randomUUID().toString(),
            containerId,
            normHost,
            finalLabel,
            header,
            json,
            entries.size(),
            System.currentTimeMillis()
        );
        synchronized (mLock) {
            mSnapshots.add(0, snap);
        }
        saveVaultSync();
        return snap;
    }

    public List<CookieSnapshot> listSnapshots(String containerId, String hostFilter) {
        String cid = containerId != null ? VeilContainerManager.normalizeContainerId(containerId) : null;
        String normHost = (hostFilter != null && !hostFilter.trim().isEmpty())
            ? extractRegistrableHost(hostFilter)
            : "";
        if (normHost.isEmpty() && hostFilter != null) {
            normHost = hostFilter.trim().toLowerCase(Locale.ROOT);
        }
        List<CookieSnapshot> out = new ArrayList<CookieSnapshot>();
        synchronized (mLock) {
            for (CookieSnapshot s : mSnapshots) {
                if (cid != null && !cid.equals(s.containerId)) continue;
                if (!normHost.isEmpty() && !normHost.equals(s.host)) continue;
                out.add(s);
            }
        }
        Collections.sort(out, new Comparator<CookieSnapshot>() {
            @Override
            public int compare(CookieSnapshot a, CookieSnapshot b) {
                return Long.compare(b.savedAt, a.savedAt);
            }
        });
        return out;
    }

    public CookieSnapshot getSnapshot(String snapshotId) {
        if (snapshotId == null || snapshotId.trim().isEmpty()) return null;
        synchronized (mLock) {
            for (CookieSnapshot s : mSnapshots) {
                if (snapshotId.equals(s.id)) return s;
            }
        }
        return null;
    }

    public boolean deleteSnapshot(String snapshotId) {
        if (snapshotId == null || snapshotId.trim().isEmpty()) return false;
        boolean removed = false;
        synchronized (mLock) {
            for (int i = 0; i < mSnapshots.size(); i++) {
                if (snapshotId.equals(mSnapshots.get(i).id)) {
                    mSnapshots.remove(i);
                    removed = true;
                    break;
                }
            }
        }
        if (removed) {
            saveVaultSync();
        }
        return removed;
    }

    public int deleteSnapshotsForContainer(String containerId) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        int count = 0;
        synchronized (mLock) {
            for (int i = mSnapshots.size() - 1; i >= 0; i--) {
                if (cid.equals(mSnapshots.get(i).containerId)) {
                    mSnapshots.remove(i);
                    count++;
                }
            }
        }
        if (count > 0) {
            saveVaultSync();
        }
        return count;
    }

    public ImportResult restoreSnapshot(String snapshotId, String pageUrl) {
        CookieSnapshot snap = getSnapshot(snapshotId);
        if (snap == null) {
            return new ImportResult(false, 0, "未找到对应的 Cookie 快照");
        }
        List<CookieEntry> entries = parseImportedCookies(snap.cookiesJson, snap.host);
        if (entries.isEmpty()) {
            entries = parseImportedCookies(snap.cookieHeader, snap.host);
        }
        String fallbackUrl = (pageUrl != null && !pageUrl.trim().isEmpty())
            ? pageUrl
            : ("https://" + snap.host + "/");
        return importCookiesToContainer(snap.containerId, fallbackUrl, entries);
    }
}
