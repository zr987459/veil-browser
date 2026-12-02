package com.ziro.veil.gecko;

import com.acid.browser.BrowserDataStore;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure, testable helpers for registrable host parsing, smart same-site container strip filtering,
 * and intuitive container capsule switching in Veil Gecko.
 */
public final class VeilGeckoHostHelper {
  private static final Set<String> MULTI_PART_TLDS =
      new HashSet<>(
          Arrays.asList(
              "co.uk", "org.uk", "ac.uk", "gov.uk",
              "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn",
              "co.jp", "ne.jp", "or.jp", "ac.jp",
              "com.hk", "com.tw", "com.au", "co.kr", "com.sg", "com.br"));

  private VeilGeckoHostHelper() {}

  public static String extractRawHost(String urlOrHost) {
    if (urlOrHost == null) return "";
    String s = urlOrHost.trim();
    if (s.isEmpty()) return "";
    try {
      String candidate = s.contains("://") ? s : ("https://" + s);
      URI uri = URI.create(candidate);
      String host = uri.getHost();
      if (host != null && !host.trim().isEmpty()) {
        return host.trim().toLowerCase(Locale.ROOT);
      }
    } catch (Exception ignored) {
    }
    int scheme = s.indexOf("://");
    if (scheme >= 0) s = s.substring(scheme + 3);
    int slash = s.indexOf('/');
    if (slash >= 0) s = s.substring(0, slash);
    int at = s.lastIndexOf('@');
    if (at >= 0) s = s.substring(at + 1);
    int colon = s.indexOf(':');
    if (colon >= 0) s = s.substring(0, colon);
    return s.trim().toLowerCase(Locale.ROOT);
  }

  public static String extractRegistrableHost(String urlOrHost) {
    String host = extractRawHost(urlOrHost);
    if (host.isEmpty()) return "";
    if ("localhost".equals(host) || host.matches("^\\d+\\.\\d+\\.\\d+\\.\\d+$") || host.contains(":")) {
      return host;
    }
    String[] parts = host.split("\\.");
    if (parts.length <= 2) return host;
    String lastTwo = parts[parts.length - 2] + "." + parts[parts.length - 1];
    if (MULTI_PART_TLDS.contains(lastTwo) && parts.length >= 3) {
      return parts[parts.length - 3] + "." + lastTwo;
    }
    return lastTwo;
  }

  public static boolean isRealWebPageUrl(String url, String homeBaseUrl) {
    if (url == null) return false;
    String t = url.trim();
    if (t.isEmpty()) return false;
    String lower = t.toLowerCase(Locale.ROOT);
    if ("about:blank".equals(lower) || "about:home".equals(lower)) return false;
    if (lower.startsWith(VeilGeckoUrlUtils.HOME_ASSET_URL.toLowerCase(Locale.ROOT))) return false;
    if (homeBaseUrl != null && !homeBaseUrl.isEmpty() && lower.startsWith(homeBaseUrl.toLowerCase(Locale.ROOT))) {
      return false;
    }
    return lower.startsWith("http://") || lower.startsWith("https://");
  }

  /**
   * Smart same-site container strip filtering:
   * - On Home / blank page: shows ALL containers (active first).
   * - On a real webpage: ONLY shows active container + containers having an open tab, bookmark,
   *   history record, or known site record for {@code registrableHost}.
   */
  public static List<VeilGeckoContainer> resolveVisibleStripContainers(
      List<VeilGeckoContainer> allContainers,
      List<VeilGeckoTab> tabs,
      String activeContainerId,
      String currentUrl,
      String homeBaseUrl,
      List<BrowserDataStore.EntryItem> bookmarks,
      List<BrowserDataStore.EntryItem> history) {
    if (allContainers == null || allContainers.isEmpty()) {
      return Collections.emptyList();
    }
    String normActive = VeilGeckoContainer.sanitizeId(activeContainerId);
    String currentHost = extractRegistrableHost(currentUrl);
    if (!isRealWebPageUrl(currentUrl, homeBaseUrl) || currentHost.isEmpty()) {
      List<VeilGeckoContainer> prioritized = new ArrayList<>();
      List<VeilGeckoContainer> others = new ArrayList<>();
      for (VeilGeckoContainer c : allContainers) {
        if (c == null) continue;
        if (normActive.equals(c.id)) prioritized.add(c);
        else others.add(c);
      }
      List<VeilGeckoContainer> out = new ArrayList<>(allContainers.size());
      out.addAll(prioritized);
      out.addAll(others);
      return out;
    }

    Set<String> openSameSite = new HashSet<>();
    if (tabs != null) {
      for (VeilGeckoTab t : tabs) {
        if (t != null && currentHost.equals(extractRegistrableHost(t.url))) {
          openSameSite.add(VeilGeckoContainer.sanitizeId(t.containerId));
        }
      }
    }

    Set<String> bookmarkCids = new HashSet<>();
    if (bookmarks != null) {
      for (BrowserDataStore.EntryItem bm : bookmarks) {
        if (bm != null
            && bm.containerId != null
            && !bm.containerId.trim().isEmpty()
            && currentHost.equals(extractRegistrableHost(bm.url))) {
          bookmarkCids.add(VeilGeckoContainer.sanitizeId(bm.containerId));
        }
      }
    }

    Set<String> historyCids = new HashSet<>();
    if (history != null) {
      for (BrowserDataStore.EntryItem h : history) {
        if (h != null
            && h.containerId != null
            && !h.containerId.trim().isEmpty()
            && currentHost.equals(extractRegistrableHost(h.url))) {
          historyCids.add(VeilGeckoContainer.sanitizeId(h.containerId));
        }
      }
    }

    List<VeilGeckoContainer> prioritized = new ArrayList<>();
    List<VeilGeckoContainer> others = new ArrayList<>();
    for (VeilGeckoContainer c : allContainers) {
      if (c == null) continue;
      boolean isActive = normActive.equals(c.id);
      boolean hasOpenTab = openSameSite.contains(c.id);
      boolean hasBm = bookmarkCids.contains(c.id);
      boolean hasHist = historyCids.contains(c.id);
      boolean hasKnown = c.hasKnownSiteHost(currentHost);
      if (isActive || hasOpenTab || hasBm || hasHist || hasKnown) {
        if (isActive || hasOpenTab) prioritized.add(c);
        else others.add(c);
      }
    }
    List<VeilGeckoContainer> out = new ArrayList<>(prioritized.size() + others.size());
    out.addAll(prioritized);
    out.addAll(others);
    return out;
  }

  public static final class CapsuleSwitchPlan {
    public enum Action {
      ALREADY_ACTIVE,
      SWITCH_SAME_SITE_TAB,
      SWITCH_EXISTING_TAB,
      OPEN_NEW_HOME_TAB
    }

    public final Action action;
    public final VeilGeckoTab targetTab;

    public CapsuleSwitchPlan(Action action, VeilGeckoTab targetTab) {
      this.action = action;
      this.targetTab = targetTab;
    }
  }

  /**
   * Intuitive container capsule click resolution:
   * 1. Already active -> ALREADY_ACTIVE
   * 2. Target container has a tab on the same registrable host -> SWITCH_SAME_SITE_TAB
   * 3. Target container has any existing tab -> SWITCH_EXISTING_TAB
   * 4. Otherwise -> OPEN_NEW_HOME_TAB
   */
  public static CapsuleSwitchPlan resolveContainerSwitchPlan(
      List<VeilGeckoTab> tabs,
      VeilGeckoTab activeTab,
      String targetContainerId,
      String currentUrl,
      String homeBaseUrl) {
    String targetCid = VeilGeckoContainer.sanitizeId(targetContainerId);
    String activeCid =
        activeTab != null
            ? VeilGeckoContainer.sanitizeId(activeTab.containerId)
            : VeilGeckoContainer.DEFAULT_ID;
    if (targetCid.equals(activeCid)) {
      return new CapsuleSwitchPlan(CapsuleSwitchPlan.Action.ALREADY_ACTIVE, activeTab);
    }

    String currentHost = extractRegistrableHost(currentUrl);
    boolean isReal = isRealWebPageUrl(currentUrl, homeBaseUrl) && !currentHost.isEmpty();

    if (tabs != null) {
      if (isReal) {
        for (int i = tabs.size() - 1; i >= 0; i--) {
          VeilGeckoTab t = tabs.get(i);
          if (t != null
              && targetCid.equals(VeilGeckoContainer.sanitizeId(t.containerId))
              && currentHost.equals(extractRegistrableHost(t.url))) {
            return new CapsuleSwitchPlan(CapsuleSwitchPlan.Action.SWITCH_SAME_SITE_TAB, t);
          }
        }
      }
      VeilGeckoTab bestReal = null;
      VeilGeckoTab bestHome = null;
      for (int i = tabs.size() - 1; i >= 0; i--) {
        VeilGeckoTab t = tabs.get(i);
        if (t == null || !targetCid.equals(VeilGeckoContainer.sanitizeId(t.containerId))) continue;
        if (isRealWebPageUrl(t.url, homeBaseUrl)) {
          if (bestReal == null) bestReal = t;
        } else {
          if (bestHome == null) bestHome = t;
        }
      }
      VeilGeckoTab existing = bestReal != null ? bestReal : bestHome;
      if (existing != null) {
        return new CapsuleSwitchPlan(CapsuleSwitchPlan.Action.SWITCH_EXISTING_TAB, existing);
      }
    }

    return new CapsuleSwitchPlan(CapsuleSwitchPlan.Action.OPEN_NEW_HOME_TAB, null);
  }
}
