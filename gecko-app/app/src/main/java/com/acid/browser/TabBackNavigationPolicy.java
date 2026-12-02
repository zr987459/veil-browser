package com.acid.browser;

import java.util.List;

/**
 * Pure back-navigation decision logic independent of Android UI/WebView instances.
 * Evaluates whether a tab has real non-home history entries and determines the resulting
 * back action (WebView history go-back, tab close, agent tab switch, or app exit).
 */
public final class TabBackNavigationPolicy {

    public enum Decision {
        WEBVIEW_GO_BACK,
        CLOSE_TAB,
        SWITCH_FROM_AGENT_TAB,
        EXIT_APP
    }

    private TabBackNavigationPolicy() {}

    /**
     * Returns {@code true} only when at least one history entry strictly preceding the current
     * page represents a real non-home URL. Leading homepage or blank entries never count as
     * navigable back history.
     */
    public static boolean hasRealBackHistory(List<String> backUrls, String effectiveHomeUrl) {
        if (backUrls == null || backUrls.isEmpty()) {
            return false;
        }
        for (int i = 0; i < backUrls.size(); i++) {
            String url = backUrls.get(i);
            if (url == null || url.trim().isEmpty()) {
                continue;
            }
            if (!BrowserController.isHomeUrl(url, effectiveHomeUrl)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves the back navigation action for the active tab state.
     */
    public static Decision resolve(
        boolean hasActiveTab,
        boolean canWebViewGoBack,
        int tabCount,
        boolean isHomePage,
        boolean isTabDrivenByAgent
    ) {
        if (!hasActiveTab) {
            return Decision.EXIT_APP;
        }
        if (canWebViewGoBack) {
            return Decision.WEBVIEW_GO_BACK;
        }
        if (isTabDrivenByAgent) {
            return tabCount > 1
                ? Decision.SWITCH_FROM_AGENT_TAB
                : Decision.EXIT_APP;
        }
        if (tabCount <= 1 && isHomePage) {
            return Decision.EXIT_APP;
        }
        return Decision.CLOSE_TAB;
    }
}
