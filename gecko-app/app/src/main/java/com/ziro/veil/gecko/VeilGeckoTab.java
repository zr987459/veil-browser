package com.ziro.veil.gecko;

import androidx.annotation.NonNull;
import org.mozilla.geckoview.GeckoSession;

/**
 * Represents a browser tab bound to a specific container and GeckoSession.
 */
public class VeilGeckoTab {
  public final String tabId;
  public String containerId;
  public GeckoSession session;
  public String url = VeilGeckoUrlUtils.HOME_ASSET_URL;
  public String title = "新标签页";
  public boolean isLoading = false;
  public int progress = 0;
  public boolean canGoBack = false;
  public boolean canGoForward = false;
  public boolean isSecure = false;
  public boolean isDesktopMode = false;

  public VeilGeckoTab(
      @NonNull String tabId,
      @NonNull String containerId,
      @NonNull GeckoSession session,
      boolean isDesktopMode) {
    this.tabId = tabId;
    this.containerId = containerId;
    this.session = session;
    this.isDesktopMode = isDesktopMode;
  }
}
