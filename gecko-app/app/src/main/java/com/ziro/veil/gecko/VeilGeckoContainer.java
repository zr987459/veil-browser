package com.ziro.veil.gecko;

import com.acid.browser.VeilProxySubscriptionManager;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Isolated browser container profile backed by GeckoView's native contextId,
 * per-container proxy / Mihomo node routing, and smart same-site host tracking.
 */
public class VeilGeckoContainer {
  public static final String DEFAULT_ID = "default";
  public static final String PROXY_DIRECT = "direct";
  public static final String PROXY_HTTP = "http";
  public static final String PROXY_SOCKS5 = "socks5";
  public static final String PROXY_MIHOMO = "mihomo";

  public static final int MAX_KNOWN_SITE_HOSTS = 256;

  public static final int[] PALETTE = new int[] {
    0xFF0F766E, // Teal
    0xFF2563EB, // Blue
    0xFF7C3AED, // Purple
    0xFFD97706, // Amber
    0xFFDC2626, // Red
    0xFFDB2777, // Pink
    0xFF0891B2, // Cyan
    0xFF65A30D  // Lime
  };

  public final String id;
  public String name;
  public int color;
  public String proxyType;
  public String proxyHost;
  public int proxyPort;
  public String proxyUser;
  public String proxyPass;
  public String proxyUri;
  public String proxyNodeName;
  public boolean desktopMode;
  public boolean trackingProtection;
  private final Set<String> knownSiteHosts = new LinkedHashSet<>();

  public VeilGeckoContainer(String id, String name, int color) {
    this.id = sanitizeId(id);
    this.name = (name == null || name.trim().isEmpty()) ? "容器" : name.trim();
    this.color = color;
    this.proxyType = PROXY_DIRECT;
    this.proxyHost = "";
    this.proxyPort = 0;
    this.proxyUser = "";
    this.proxyPass = "";
    this.proxyUri = "";
    this.proxyNodeName = "";
    this.desktopMode = false;
    this.trackingProtection = true;
  }

  public static String sanitizeId(String raw) {
    if (raw == null) return DEFAULT_ID;
    String cleaned = raw.trim().replaceAll("[^a-zA-Z0-9_-]", "");
    return cleaned.isEmpty() ? DEFAULT_ID : cleaned;
  }

  public boolean isDefault() {
    return DEFAULT_ID.equals(id);
  }

  public String getContextId() {
    return "veil_" + id;
  }

  /**
   * Matches org.mozilla.geckoview.StorageController.createSafeSessionContextId(contextId).
   */
  public String getSafeContextId() {
    return computeSafeSessionContextId(getContextId());
  }

  public static String computeSafeSessionContextId(String contextId) {
    if (contextId == null) return null;
    if (contextId.isEmpty()) return "gvctxempty";
    return String.format("gvctx%x", new BigInteger(contextId.getBytes(StandardCharsets.UTF_8)))
        .toLowerCase(Locale.ROOT);
  }

  public boolean isMihomoNodeBound() {
    return PROXY_MIHOMO.equalsIgnoreCase(proxyType)
        || (proxyUri != null && VeilProxySubscriptionManager.isVeilNodeUri(proxyUri));
  }

  public boolean hasActiveProxy() {
    if (isMihomoNodeBound()) {
      return proxyUri != null && !proxyUri.trim().isEmpty();
    }
    return !PROXY_DIRECT.equalsIgnoreCase(proxyType)
        && proxyHost != null
        && !proxyHost.trim().isEmpty()
        && proxyPort > 0
        && proxyPort <= 65535;
  }

  public String getMaskedProxyLabel() {
    if (!hasActiveProxy()) {
      return "直连";
    }
    if (isMihomoNodeBound()) {
      if (proxyNodeName != null && !proxyNodeName.trim().isEmpty()) {
        return proxyNodeName.trim();
      }
      return VeilProxySubscriptionManager.resolveMaskedDisplay(proxyUri);
    }
    String scheme = PROXY_SOCKS5.equalsIgnoreCase(proxyType) ? "socks5" : "http";
    return scheme + "://" + proxyHost.trim() + ":" + proxyPort;
  }

  public void clearProxy() {
    proxyType = PROXY_DIRECT;
    proxyHost = "";
    proxyPort = 0;
    proxyUser = "";
    proxyPass = "";
    proxyUri = "";
    proxyNodeName = "";
  }

  public void bindSubscriptionNode(VeilProxySubscriptionManager.ProxyNode node) {
    if (node == null) {
      clearProxy();
      return;
    }
    if (node.isDirectTunnelSupported() && node.directProxyUri != null && !node.directProxyUri.isEmpty()) {
      applyProxyUrl(node.directProxyUri);
      proxyNodeName = node.name != null ? node.name : "";
    } else {
      proxyType = PROXY_MIHOMO;
      proxyHost = "";
      proxyPort = 0;
      proxyUser = "";
      proxyPass = "";
      proxyUri = node.toVeilNodeUri();
      proxyNodeName = node.name != null ? node.name : VeilProxySubscriptionManager.resolveMaskedDisplay(proxyUri);
    }
  }

  public void applyProxyUrl(String rawUrl) {
    if (rawUrl == null || rawUrl.trim().isEmpty()) {
      clearProxy();
      return;
    }
    String trimmed = rawUrl.trim();
    if ("direct".equalsIgnoreCase(trimmed)) {
      clearProxy();
      return;
    }
    if (VeilProxySubscriptionManager.isVeilNodeUri(trimmed)) {
      proxyType = PROXY_MIHOMO;
      proxyHost = "";
      proxyPort = 0;
      proxyUser = "";
      proxyPass = "";
      proxyUri = trimmed;
      proxyNodeName = VeilProxySubscriptionManager.resolveMaskedDisplay(trimmed);
      return;
    }
    if (!trimmed.contains("://")) {
      trimmed = "http://" + trimmed;
    }
    URI uri = URI.create(trimmed);
    String scheme = uri.getScheme() == null ? "http" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (scheme.startsWith("socks")) {
      proxyType = PROXY_SOCKS5;
    } else if ("http".equals(scheme) || "https".equals(scheme)) {
      proxyType = PROXY_HTTP;
    } else {
      throw new IllegalArgumentException("Unsupported proxy scheme: " + scheme);
    }
    String host = uri.getHost();
    int port = uri.getPort();
    if (host == null || host.trim().isEmpty() || port <= 0 || port > 65535) {
      throw new IllegalArgumentException("Invalid proxy host or port");
    }
    proxyHost = host.trim();
    proxyPort = port;
    proxyUri = trimmed;
    proxyNodeName = "";
    String userInfo = uri.getRawUserInfo();
    if (userInfo != null && !userInfo.isEmpty()) {
      int colon = userInfo.indexOf(':');
      if (colon >= 0) {
        proxyUser = urlDecode(userInfo.substring(0, colon));
        proxyPass = urlDecode(userInfo.substring(colon + 1));
      } else {
        proxyUser = urlDecode(userInfo);
        proxyPass = "";
      }
    } else {
      proxyUser = "";
      proxyPass = "";
    }
  }

  private static String urlDecode(String s) {
    try {
      return URLDecoder.decode(s, StandardCharsets.UTF_8.name());
    } catch (Exception e) {
      return s;
    }
  }

  public synchronized void addKnownSiteHost(String host) {
    if (host == null) return;
    String norm = host.trim().toLowerCase(Locale.ROOT);
    if (norm.isEmpty()) return;
    if (knownSiteHosts.size() >= MAX_KNOWN_SITE_HOSTS && !knownSiteHosts.contains(norm)) {
      String first = knownSiteHosts.iterator().next();
      knownSiteHosts.remove(first);
    }
    knownSiteHosts.add(norm);
  }

  public synchronized void removeKnownSiteHost(String host) {
    if (host == null) return;
    knownSiteHosts.remove(host.trim().toLowerCase(Locale.ROOT));
  }

  public synchronized void clearKnownSiteHosts() {
    knownSiteHosts.clear();
  }

  public synchronized boolean hasKnownSiteHost(String host) {
    if (host == null || knownSiteHosts.isEmpty()) return false;
    return knownSiteHosts.contains(host.trim().toLowerCase(Locale.ROOT));
  }

  public synchronized Set<String> getKnownSiteHosts() {
    return Collections.unmodifiableSet(new LinkedHashSet<>(knownSiteHosts));
  }

  public synchronized void setKnownSiteHosts(Collection<String> hosts) {
    knownSiteHosts.clear();
    if (hosts != null) {
      for (String h : hosts) {
        addKnownSiteHost(h);
      }
    }
  }

  public JSONObject toProxyRouterSpec() throws JSONException {
    return toProxyRouterSpec(null);
  }

  public JSONObject toProxyRouterSpec(Map<String, Integer> mihomoContainerPorts) throws JSONException {
    JSONObject obj = new JSONObject();
    if (mihomoContainerPorts != null) {
      Integer mihomoPort = mihomoContainerPorts.get(id);
      if (mihomoPort != null && mihomoPort > 0 && mihomoPort <= 65535) {
        obj.put("type", "http");
        obj.put("host", "127.0.0.1");
        obj.put("port", mihomoPort.intValue());
        return obj;
      }
    }
    if (!hasActiveProxy() || isMihomoNodeBound()) {
      obj.put("type", "direct");
      return obj;
    }
    String routerType = PROXY_SOCKS5.equalsIgnoreCase(proxyType) ? "socks" : "http";
    obj.put("type", routerType);
    obj.put("host", proxyHost.trim());
    obj.put("port", proxyPort);
    obj.put("proxyDNS", true);
    if (proxyUser != null && !proxyUser.isEmpty()) {
      obj.put("username", proxyUser);
    }
    if (proxyPass != null && !proxyPass.isEmpty()) {
      obj.put("password", proxyPass);
    }
    return obj;
  }

  public JSONObject toJson() throws JSONException {
    JSONObject obj = new JSONObject();
    obj.put("id", id);
    obj.put("name", name);
    obj.put("color", color);
    obj.put("proxyType", proxyType == null ? PROXY_DIRECT : proxyType);
    obj.put("proxyHost", proxyHost == null ? "" : proxyHost);
    obj.put("proxyPort", proxyPort);
    obj.put("proxyUser", proxyUser == null ? "" : proxyUser);
    obj.put("proxyPass", proxyPass == null ? "" : proxyPass);
    obj.put("proxyUri", proxyUri == null ? "" : proxyUri);
    obj.put("proxyNodeName", proxyNodeName == null ? "" : proxyNodeName);
    obj.put("desktopMode", desktopMode);
    obj.put("trackingProtection", trackingProtection);
    synchronized (this) {
      if (!knownSiteHosts.isEmpty()) {
        JSONArray arr = new JSONArray();
        for (String h : knownSiteHosts) {
          arr.put(h);
        }
        obj.put("knownSiteHosts", arr);
      }
    }
    return obj;
  }

  public static VeilGeckoContainer fromJson(JSONObject obj) {
    String id = obj.optString("id", DEFAULT_ID);
    String name = obj.optString("name", "默认");
    int color = obj.optInt("color", PALETTE[0]);
    VeilGeckoContainer c = new VeilGeckoContainer(id, name, color);
    String pt = obj.optString("proxyType", PROXY_DIRECT);
    if (PROXY_SOCKS5.equalsIgnoreCase(pt)) {
      c.proxyType = PROXY_SOCKS5;
    } else if (PROXY_HTTP.equalsIgnoreCase(pt)) {
      c.proxyType = PROXY_HTTP;
    } else if (PROXY_MIHOMO.equalsIgnoreCase(pt)) {
      c.proxyType = PROXY_MIHOMO;
    } else {
      c.proxyType = PROXY_DIRECT;
    }
    c.proxyHost = obj.optString("proxyHost", "");
    c.proxyPort = obj.optInt("proxyPort", 0);
    c.proxyUser = obj.optString("proxyUser", "");
    c.proxyPass = obj.optString("proxyPass", "");
    c.proxyUri = obj.optString("proxyUri", "");
    c.proxyNodeName = obj.optString("proxyNodeName", "");
    c.desktopMode = obj.optBoolean("desktopMode", false);
    c.trackingProtection = obj.optBoolean("trackingProtection", true);
    JSONArray arr = obj.optJSONArray("knownSiteHosts");
    if (arr != null) {
      for (int i = 0; i < arr.length(); i++) {
        c.addKnownSiteHost(arr.optString(i, ""));
      }
    }
    return c;
  }
}
