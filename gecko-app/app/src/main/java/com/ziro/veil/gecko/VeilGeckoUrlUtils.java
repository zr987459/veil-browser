package com.ziro.veil.gecko;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.acid.browser.BrowserDataStore;

/**
 * URL normalization, search fallback, and Mozilla AMO addon URL parsing utilities.
 */
public final class VeilGeckoUrlUtils {
  public static final String HOME_ASSET_URL = "resource://android/assets/home.html";

  private static final Pattern AMO_ADDON_PATTERN =
      Pattern.compile(
          "^https?://addons\\.mozilla\\.org/(?:[^/]+/)?(?:firefox|android)/addon/([A-Za-z0-9._-]+)(?:/.*)?$",
          Pattern.CASE_INSENSITIVE);

  private static final Pattern SCHEME_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*://.*");
  private static final Pattern LOCAL_HOST_PATTERN =
      Pattern.compile("^(localhost|127\\.0\\.0\\.1|10\\.\\d+\\.\\d+\\.\\d+|192\\.168\\.\\d+\\.\\d+)(:\\d+)?(/.*)?$",
          Pattern.CASE_INSENSITIVE);

  private VeilGeckoUrlUtils() {}

  public static String resolveInputToUrl(String raw) {
    return resolveInputToUrl(raw, null);
  }

  public static String resolveInputToUrl(String raw, BrowserDataStore dataStore) {
    if (raw == null) return HOME_ASSET_URL;
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) return HOME_ASSET_URL;

    String lower = trimmed.toLowerCase(Locale.ROOT);
    if (lower.startsWith("about:")
        || lower.startsWith("resource:")
        || lower.startsWith("file:")
        || lower.startsWith("data:")
        || SCHEME_PATTERN.matcher(trimmed).matches()) {
      return trimmed;
    }

    if (!trimmed.contains(" ")) {
      if (LOCAL_HOST_PATTERN.matcher(trimmed).matches()) {
        return "http://" + trimmed;
      }
      if (trimmed.contains(".")) {
        return "https://" + trimmed;
      }
    }

    if (dataStore != null) {
      return dataStore.buildSearchUrl(trimmed);
    }
    try {
      return "https://www.google.com/search?q="
          + URLEncoder.encode(trimmed, StandardCharsets.UTF_8.name());
    } catch (Exception e) {
      return "https://www.google.com/search?q=" + trimmed.replace(" ", "+");
    }
  }

  public static String extractDisplayHost(String url) {
    if (url == null || url.trim().isEmpty()) return "";
    try {
      URI u = URI.create(url.trim());
      String host = u.getHost();
      if (host != null && !host.isEmpty()) return host;
    } catch (Throwable ignored) {}
    return url.trim();
  }

  public static String extractAmoSlug(String url) {
    if (url == null) return null;
    String trimmed = url.trim();
    int q = trimmed.indexOf('?');
    if (q >= 0) trimmed = trimmed.substring(0, q);
    int h = trimmed.indexOf('#');
    if (h >= 0) trimmed = trimmed.substring(0, h);
    Matcher m = AMO_ADDON_PATTERN.matcher(trimmed);
    if (m.matches()) {
      return m.group(1);
    }
    return null;
  }

  public static String buildAmoLatestXpiUrl(String slug) {
    if (slug == null || slug.trim().isEmpty()) {
      throw new IllegalArgumentException("Empty AMO slug");
    }
    return "https://addons.mozilla.org/firefox/downloads/latest/" + slug.trim() + "/latest.xpi";
  }
}
