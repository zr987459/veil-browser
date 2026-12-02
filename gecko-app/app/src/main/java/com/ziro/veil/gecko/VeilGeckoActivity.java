package com.ziro.veil.gecko;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.URLUtil;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.acid.browser.AboutSheet;
import com.acid.browser.AcidAsync;
import com.acid.browser.AcidContextMenu;
import com.acid.browser.AcidDialog;
import com.acid.browser.AcidDialogs;
import com.acid.browser.AcidFeedback;
import com.acid.browser.AcidIcons;
import com.acid.browser.AcidLocale;
import com.acid.browser.AcidTheme;
import com.acid.browser.AcidWidgets;
import com.acid.browser.BookmarkRepository;
import com.acid.browser.BookmarksHistorySheet;
import com.acid.browser.BrowserDataStore;
import com.acid.browser.BrowserMenuSheet;
import com.acid.browser.NetscapeBookmarkCodec;
import com.acid.browser.TabSessionRepository;
import com.acid.browser.VeilMihomoEngine;
import com.acid.browser.VeilNodeProbeManager;
import com.acid.browser.VeilProxySubscriptionManager;
import com.acid.browser.VeilProxySubscriptionSheet;

import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebResponse;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Flagship Veil Gecko browser activity (v0.2.0-beta.1) powered by Mozilla GeckoView 161.
 *
 * <p>Delivers the complete Veil UX:
 * <ul>
 *   <li>Minimal top bar with privacy shield popup, capsule URL bar + container badge, and extension hub/quick popup;</li>
 *   <li>Interactive Veil homepage served locally with custom container-bound shortcuts &amp; live bookmarks;</li>
 *   <li>29dp collapsible smart same-site filtered container strip above the 5-button bottom toolbar;</li>
 *   <li>Multi-container parallel Mihomo proxy routing (VLESS/VMess/Trojan/SS/HY2/TUIC) + HTTP/SOCKS5;</li>
 *   <li>Container-isolated bookmarks (Netscape HTML import/export), history, downloads, PWA shortcuts, find-in-page, and Firefox WebExtensions.</li>
 * </ul>
 */
public class VeilGeckoActivity extends AppCompatActivity {

    private VeilGeckoRuntime runtimeHolder;
    private GeckoRuntime runtime;
    private VeilGeckoContainerStore containerStore;
    private BrowserDataStore dataStore;
    private VeilGeckoExtensionManager extManager;
    private VeilGeckoPromptHelper promptHelper;

    private final List<VeilGeckoTab> tabs = new ArrayList<>();
    private VeilGeckoTab activeTab;
    private int tabSeq = 1;
    private boolean containerStripCollapsed = false;
    private boolean isFullscreen = false;
    private boolean isStandalonePwa = false;
    private boolean mDark = false;

    // UI Views
    private LinearLayout rootLayout;
    private LinearLayout topBar;
    private AcidIcons.SvgIconView shieldBtn;
    private LinearLayout urlCapsule;
    private LinearLayout containerChip;
    private View containerDotView;
    private TextView containerPillLabel;
    private EditText urlInput;
    private AcidIcons.SvgIconView reloadBtn;
    private LinearLayout extBtnWrap;
    private AcidIcons.SvgIconView extIconView;
    private TextView extCountView;
    private ProgressBar progressBar;

    private LinearLayout findBar;
    private EditText findInput;
    private TextView findCountView;

    private FrameLayout webContainer;
    private GeckoView geckoView;

    private LinearLayout amoBanner;
    private TextView amoBannerText;
    private String currentAmoSlug;

    private LinearLayout containerStrip;
    private LinearLayout containerPillsRow;
    private TextView stripAddBtn;
    private TextView stripCollapseBtn;
    private TextView expandStripChip;
    private View bottomDivider;

    private LinearLayout bottomBar;
    private FrameLayout backBtn;
    private FrameLayout forwardBtn;
    private FrameLayout homeBtn;
    private TextView tabsCountBtn;
    private FrameLayout menuBtn;
    private AcidIcons.SvgIconView backIcon;
    private AcidIcons.SvgIconView forwardIcon;
    private AcidIcons.SvgIconView homeIcon;
    private AcidIcons.SvgIconView menuIcon;

    private VeilGeckoPromptHelper.FileCallback pendingFileCallback;

    // Reusable Veil Sheets
    private VeilProxySubscriptionSheet proxySheet;
    private BookmarksHistorySheet bookmarksHistorySheet;

    private final ActivityResultLauncher<String[]> xpiPickerLauncher =
        registerForActivityResult(
            new ActivityResultContracts.OpenDocument(),
            uri -> {
                if (uri != null && extManager != null) {
                    extManager.installFromContentUri(uri, null);
                }
            });

    private final ActivityResultLauncher<String[]> webSingleFileLauncher =
        registerForActivityResult(
            new ActivityResultContracts.OpenDocument(),
            uri -> {
                VeilGeckoPromptHelper.FileCallback cb = pendingFileCallback;
                pendingFileCallback = null;
                if (cb != null) {
                    cb.onFilesSelected(uri != null ? new Uri[] { uri } : null);
                }
            });

    private final ActivityResultLauncher<String[]> webMultiFileLauncher =
        registerForActivityResult(
            new ActivityResultContracts.OpenMultipleDocuments(),
            uris -> {
                VeilGeckoPromptHelper.FileCallback cb = pendingFileCallback;
                pendingFileCallback = null;
                if (cb != null) {
                    if (uris == null || uris.isEmpty()) {
                        cb.onFilesSelected(null);
                    } else {
                        cb.onFilesSelected(uris.toArray(new Uri[0]));
                    }
                }
            });

    private final ActivityResultLauncher<String[]> bookmarkImportLauncher =
        registerForActivityResult(
            new ActivityResultContracts.OpenDocument(),
            uri -> {
                if (uri != null) {
                    importNetscapeBookmarksFromUri(uri);
                }
            });

    private final ActivityResultLauncher<String> bookmarkExportLauncher =
        registerForActivityResult(
            new ActivityResultContracts.CreateDocument("text/html"),
            uri -> {
                if (uri != null) {
                    exportNetscapeBookmarksToUri(uri);
                }
            });

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        runtimeHolder = VeilGeckoRuntime.getInstance(this);
        runtime = runtimeHolder.getRuntime();
        containerStore = runtimeHolder.getContainerStore();
        dataStore = runtimeHolder.getDataStore();

        mDark = dataStore.isDarkMode();
        containerStripCollapsed = dataStore.isAccountStripCollapsed();

        promptHelper =
            new VeilGeckoPromptHelper(
                this,
                (mimeTypes, allowMultiple, callback) -> {
                    pendingFileCallback = callback;
                    String[] types =
                        (mimeTypes != null && mimeTypes.length > 0)
                            ? mimeTypes
                            : new String[] { "*/*" };
                    if (allowMultiple) {
                        webMultiFileLauncher.launch(types);
                    } else {
                        webSingleFileLauncher.launch(types);
                    }
                });

        extManager =
            new VeilGeckoExtensionManager(
                this,
                runtime,
                (url, cookieStoreId, active) -> {
                    String containerId = resolveContainerIdForExtension(cookieStoreId);
                    VeilGeckoTab newTab = createTab(containerId, url, active);
                    return newTab.session;
                });
        extManager.addListener(this::updateExtensionBadge);

        buildContentView();
        applyThemeColors();
        setupBackHandler();

        handleStartupOrIntent(getIntent());
        renderContainerStrip();
        updateExtensionBadge();
    }

    private void handleStartupOrIntent(@Nullable Intent intent) {
        String shortcutUrl = intent != null ? intent.getStringExtra(VeilGeckoPwaShortcutHelper.EXTRA_URL) : null;
        String shortcutCid = intent != null ? intent.getStringExtra(VeilGeckoPwaShortcutHelper.EXTRA_CONTAINER_ID) : null;
        boolean standalone = intent != null && intent.getBooleanExtra(VeilGeckoPwaShortcutHelper.EXTRA_STANDALONE, false);

        if (!TextUtils.isEmpty(shortcutUrl)) {
            isStandalonePwa = standalone;
            String cid = !TextUtils.isEmpty(shortcutCid) ? shortcutCid : VeilGeckoContainer.DEFAULT_ID;
            createTab(cid, shortcutUrl, true);
            updateChromeVisibility();
            return;
        }

        String viewUrl = extractIntentUrl(intent);
        if (viewUrl != null) {
            isStandalonePwa = false;
            String cId = activeTab != null ? activeTab.containerId : VeilGeckoContainer.DEFAULT_ID;
            createTab(cId, viewUrl, true);
            updateChromeVisibility();
            return;
        }

        if (tabs.isEmpty()) {
            if (dataStore.isRestoreTabsOnStartup()) {
                TabSessionRepository.SavedTabSession restored = dataStore.loadTabSession();
                if (restored != null && !restored.tabs.isEmpty()) {
                    int idx = 0;
                    VeilGeckoTab toSelect = null;
                    for (TabSessionRepository.SavedTabEntry entry : restored.tabs) {
                        String u = entry.url;
                        if (TabSessionRepository.HOME_URL.equals(u) || TextUtils.isEmpty(u)) {
                            u = getEffectiveHomeUrl();
                        }
                        String cid = !TextUtils.isEmpty(entry.containerId)
                            ? entry.containerId
                            : VeilGeckoContainer.DEFAULT_ID;
                        VeilGeckoTab t = createTab(cid, u, false);
                        if (!TextUtils.isEmpty(entry.title)) t.title = entry.title;
                        if (idx == restored.activeIndex) toSelect = t;
                        idx++;
                    }
                    if (toSelect == null && !tabs.isEmpty()) toSelect = tabs.get(0);
                    if (toSelect != null) selectTab(toSelect);
                    return;
                }
            }
            createTab(VeilGeckoContainer.DEFAULT_ID, getEffectiveHomeUrl(), true);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String shortcutUrl = intent != null ? intent.getStringExtra(VeilGeckoPwaShortcutHelper.EXTRA_URL) : null;
        String shortcutCid = intent != null ? intent.getStringExtra(VeilGeckoPwaShortcutHelper.EXTRA_CONTAINER_ID) : null;
        if (!TextUtils.isEmpty(shortcutUrl)) {
            isStandalonePwa = intent.getBooleanExtra(VeilGeckoPwaShortcutHelper.EXTRA_STANDALONE, false);
            String cid = !TextUtils.isEmpty(shortcutCid) ? shortcutCid : VeilGeckoContainer.DEFAULT_ID;
            createTab(cid, shortcutUrl, true);
            updateChromeVisibility();
            return;
        }
        String url = extractIntentUrl(intent);
        if (url != null) {
            isStandalonePwa = false;
            String cId = activeTab != null ? activeTab.containerId : VeilGeckoContainer.DEFAULT_ID;
            createTab(cId, url, true);
            updateChromeVisibility();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        persistTabSession();
    }

    @Override
    protected void onDestroy() {
        persistTabSession();
        if (dataStore != null && dataStore.isClearOnExit()) {
            dataStore.clearHistory();
        }
        if (proxySheet != null) {
            proxySheet.detach();
        }
        if (geckoView != null) {
            geckoView.releaseSession();
        }
        for (VeilGeckoTab tab : tabs) {
            tab.session.close();
        }
        tabs.clear();
        super.onDestroy();
    }

    private void persistTabSession() {
        if (dataStore == null || tabs.isEmpty()) return;
        List<TabSessionRepository.SavedTabEntry> entries = new ArrayList<>();
        int activeIdx = 0;
        String homeBase = getHomeBaseUrl();
        for (int i = 0; i < tabs.size(); i++) {
            VeilGeckoTab t = tabs.get(i);
            if (t == activeTab) activeIdx = i;
            String u = isLocalHomeUrl(t.url) ? TabSessionRepository.HOME_URL : t.url;
            entries.add(new TabSessionRepository.SavedTabEntry(
                u, t.title, t.isDesktopMode, t.containerId
            ));
        }
        dataStore.saveTabSession(entries, activeIdx);
    }

    private String getHomeBaseUrl() {
        return runtimeHolder.getHomeServer().getHomeUrl();
    }

    private String getEffectiveHomeUrl() {
        int type = dataStore.getHomeType();
        if (type == BrowserDataStore.HOME_BLANK) {
            return "about:blank";
        }
        if (type == BrowserDataStore.HOME_CUSTOM) {
            String custom = dataStore.getCustomHomeUrl();
            if (!TextUtils.isEmpty(custom)) {
                return VeilGeckoUrlUtils.resolveInputToUrl(custom, dataStore);
            }
        }
        return getHomeBaseUrl();
    }

    private boolean isLocalHomeUrl(@Nullable String url) {
        if (url == null) return false;
        String homeBase = getHomeBaseUrl();
        return url.startsWith(homeBase)
            || url.startsWith(VeilGeckoUrlUtils.HOME_ASSET_URL)
            || "about:home".equalsIgnoreCase(url);
    }

    private int dp(int v) {
        return AcidTheme.dp(this, v);
    }

    private void buildContentView() {
        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);

        // 1. Minimal Top Address Bar (Shield + Capsule URL Bar + Extension Hub)
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(8), dp(6), dp(8), dp(6));

        shieldBtn = new AcidIcons.SvgIconView(this, AcidIcons.ICON_SHIELD, AcidTheme.COLOR_GREEN, 18);
        FrameLayout shieldWrap = new FrameLayout(this);
        shieldWrap.setPadding(dp(8), dp(8), dp(6), dp(8));
        shieldWrap.addView(shieldBtn);
        shieldWrap.setOnClickListener(v -> showSitePrivacyPopup());
        topBar.addView(shieldWrap);

        // Capsule URL Box
        urlCapsule = new LinearLayout(this);
        urlCapsule.setOrientation(LinearLayout.HORIZONTAL);
        urlCapsule.setGravity(Gravity.CENTER_VERTICAL);
        urlCapsule.setPadding(dp(6), dp(3), dp(6), dp(3));

        // Container badge pill inside capsule
        containerChip = new LinearLayout(this);
        containerChip.setOrientation(LinearLayout.HORIZONTAL);
        containerChip.setGravity(Gravity.CENTER_VERTICAL);
        containerChip.setPadding(dp(7), dp(4), dp(7), dp(4));
        containerChip.setOnClickListener(v -> showContainerQuickMenu());
        containerChip.setOnLongClickListener(v -> {
            VeilGeckoContainer c = getActiveContainer();
            if (c != null) showEditContainerDialog(c);
            return true;
        });

        containerDotView = new View(this);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dotLp.rightMargin = dp(4);
        containerChip.addView(containerDotView, dotLp);

        containerPillLabel = new TextView(this);
        containerPillLabel.setText("默认");
        containerPillLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        containerPillLabel.setTypeface(Typeface.DEFAULT_BOLD);
        containerPillLabel.setMaxWidth(dp(58));
        containerPillLabel.setSingleLine(true);
        containerPillLabel.setEllipsize(TextUtils.TruncateAt.END);
        containerChip.addView(containerPillLabel);

        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        chipLp.rightMargin = dp(6);
        urlCapsule.addView(containerChip, chipLp);

        urlInput = new EditText(this);
        urlInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        urlInput.setBackground(null);
        urlInput.setSingleLine(true);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setSelectAllOnFocus(true);
        urlInput.setPadding(0, dp(5), dp(4), dp(5));
        urlInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                || (event != null
                && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                && event.getAction() == KeyEvent.ACTION_DOWN)) {
                navigateFromInput();
                return true;
            }
            return false;
        });
        urlCapsule.addView(urlInput, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));

        reloadBtn = new AcidIcons.SvgIconView(this, AcidIcons.ICON_RELOAD, Color.GRAY, 16);
        FrameLayout reloadWrap = new FrameLayout(this);
        reloadWrap.setPadding(dp(7), dp(6), dp(6), dp(6));
        reloadWrap.addView(reloadBtn);
        reloadWrap.setOnClickListener(v -> {
            if (activeTab == null) return;
            if (activeTab.isLoading) {
                activeTab.session.stop();
            } else {
                activeTab.session.reload();
            }
        });
        urlCapsule.addView(reloadWrap);

        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        );
        capLp.leftMargin = dp(2);
        capLp.rightMargin = dp(6);
        topBar.addView(urlCapsule, capLp);

        // Extension Hub / Quick Popup Button
        extBtnWrap = new LinearLayout(this);
        extBtnWrap.setOrientation(LinearLayout.HORIZONTAL);
        extBtnWrap.setGravity(Gravity.CENTER_VERTICAL);
        extBtnWrap.setPadding(dp(8), dp(6), dp(8), dp(6));
        extBtnWrap.setOnClickListener(v -> onTopExtensionButtonClicked());
        extBtnWrap.setOnLongClickListener(v -> {
            openExtensionsSheet();
            return true;
        });

        extIconView = new AcidIcons.SvgIconView(this, AcidIcons.ICON_EXTENSION, AcidTheme.COLOR_BLUE, 16);
        extBtnWrap.addView(extIconView);

        extCountView = new TextView(this);
        extCountView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        extCountView.setTypeface(Typeface.DEFAULT_BOLD);
        extCountView.setPadding(dp(3), 0, 0, 0);
        extBtnWrap.addView(extCountView);

        topBar.addView(extBtnWrap);
        rootLayout.addView(topBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        // Thin Progress Bar
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setVisibility(View.GONE);
        rootLayout.addView(progressBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(2)
        ));

        // Find-in-Page Bar (hidden by default)
        buildFindBar();
        rootLayout.addView(findBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        // 2. Center GeckoView + AMO Banner + Collapsed Strip Chip
        webContainer = new FrameLayout(this);

        geckoView = new GeckoView(this);
        webContainer.addView(geckoView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // AMO Install Banner
        amoBanner = new LinearLayout(this);
        amoBanner.setOrientation(LinearLayout.HORIZONTAL);
        amoBanner.setGravity(Gravity.CENTER_VERTICAL);
        amoBanner.setBackground(AcidTheme.pillBg(this, 0xFF065F46, 0xFF10B981, 14));
        amoBanner.setPadding(dp(12), dp(9), dp(10), dp(9));
        amoBanner.setVisibility(View.GONE);

        amoBannerText = new TextView(this);
        amoBannerText.setText("🧩 检测到 Firefox 扩展 · 一键安装到 Veil Gecko");
        amoBannerText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        amoBannerText.setTextColor(Color.WHITE);
        amoBannerText.setTypeface(Typeface.DEFAULT_BOLD);
        amoBanner.addView(amoBannerText, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));

        TextView amoInstallBtn = new TextView(this);
        amoInstallBtn.setText(AcidLocale.tr("安装"));
        amoInstallBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        amoInstallBtn.setTypeface(Typeface.DEFAULT_BOLD);
        amoInstallBtn.setTextColor(0xFF065F46);
        amoInstallBtn.setBackground(AcidTheme.pillBg(this, Color.WHITE, 0, 10));
        amoInstallBtn.setPadding(dp(12), dp(5), dp(12), dp(5));
        amoInstallBtn.setOnClickListener(v -> {
            if (currentAmoSlug != null) {
                extManager.installFromUrl(
                    VeilGeckoUrlUtils.buildAmoLatestXpiUrl(currentAmoSlug),
                    currentAmoSlug, true, null
                );
            }
        });
        amoBanner.addView(amoInstallBtn);

        FrameLayout.LayoutParams amoLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        amoLp.gravity = Gravity.BOTTOM;
        amoLp.setMargins(dp(10), 0, dp(10), dp(10));
        webContainer.addView(amoBanner, amoLp);

        // Floating chip when container strip is collapsed
        expandStripChip = new TextView(this);
        expandStripChip.setText("⌃ " + AcidLocale.tr("容器"));
        expandStripChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        expandStripChip.setTypeface(Typeface.DEFAULT_BOLD);
        expandStripChip.setPadding(dp(10), dp(4), dp(10), dp(4));
        expandStripChip.setVisibility(View.GONE);
        expandStripChip.setOnClickListener(v -> {
            containerStripCollapsed = false;
            dataStore.setAccountStripCollapsed(false);
            updateChromeVisibility();
        });
        FrameLayout.LayoutParams expLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        expLp.gravity = Gravity.BOTTOM | Gravity.END;
        expLp.setMargins(0, 0, dp(10), dp(8));
        webContainer.addView(expandStripChip, expLp);

        rootLayout.addView(webContainer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));

        // 3. Collapsible 29dp Smart Same-Site Container Strip
        containerStrip = new LinearLayout(this);
        containerStrip.setOrientation(LinearLayout.HORIZONTAL);
        containerStrip.setGravity(Gravity.CENTER_VERTICAL);
        containerStrip.setPadding(dp(8), 0, dp(6), 0);

        HorizontalScrollView stripScroll = new HorizontalScrollView(this);
        stripScroll.setHorizontalScrollBarEnabled(false);
        containerPillsRow = new LinearLayout(this);
        containerPillsRow.setOrientation(LinearLayout.HORIZONTAL);
        containerPillsRow.setGravity(Gravity.CENTER_VERTICAL);
        stripScroll.addView(containerPillsRow);

        containerStrip.addView(stripScroll, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
        ));

        stripAddBtn = new TextView(this);
        stripAddBtn.setText("+");
        stripAddBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        stripAddBtn.setTypeface(Typeface.DEFAULT_BOLD);
        stripAddBtn.setGravity(Gravity.CENTER);
        stripAddBtn.setPadding(dp(8), 0, dp(8), 0);
        stripAddBtn.setOnClickListener(v -> showCreateContainerDialog());
        containerStrip.addView(stripAddBtn);

        stripCollapseBtn = new TextView(this);
        stripCollapseBtn.setText("⌄");
        stripCollapseBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        stripCollapseBtn.setGravity(Gravity.CENTER);
        stripCollapseBtn.setPadding(dp(6), 0, dp(6), 0);
        stripCollapseBtn.setOnClickListener(v -> {
            containerStripCollapsed = true;
            dataStore.setAccountStripCollapsed(true);
            updateChromeVisibility();
        });
        containerStrip.addView(stripCollapseBtn);

        rootLayout.addView(containerStrip, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(29)
        ));

        bottomDivider = new View(this);
        rootLayout.addView(bottomDivider, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
        ));

        // 4. 5-Button Veil Bottom Toolbar
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setPadding(dp(4), dp(2), dp(4), dp(2));

        backIcon = new AcidIcons.SvgIconView(this, AcidIcons.ICON_BACK, AcidTheme.text(mDark), 20);
        backBtn = wrapBottomIconBtn(backIcon, v -> {
            if (activeTab != null && activeTab.canGoBack) activeTab.session.goBack();
        });
        forwardIcon = new AcidIcons.SvgIconView(this, AcidIcons.ICON_FORWARD, AcidTheme.text(mDark), 20);
        forwardBtn = wrapBottomIconBtn(forwardIcon, v -> {
            if (activeTab != null && activeTab.canGoForward) activeTab.session.goForward();
        });
        homeIcon = new AcidIcons.SvgIconView(this, AcidIcons.ICON_HOME, AcidTheme.text(mDark), 20);
        homeBtn = wrapBottomIconBtn(homeIcon, v -> {
            if (activeTab != null) activeTab.session.loadUri(getEffectiveHomeUrl());
        });

        tabsCountBtn = new TextView(this);
        tabsCountBtn.setText("1");
        tabsCountBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tabsCountBtn.setTypeface(Typeface.DEFAULT_BOLD);
        tabsCountBtn.setGravity(Gravity.CENTER);
        tabsCountBtn.setOnClickListener(v -> showTabSwitcherSheet());
        FrameLayout tabsWrap = new FrameLayout(this);
        FrameLayout.LayoutParams tcLp = new FrameLayout.LayoutParams(dp(24), dp(24));
        tcLp.gravity = Gravity.CENTER;
        tabsWrap.addView(tabsCountBtn, tcLp);
        tabsWrap.setOnClickListener(v -> showTabSwitcherSheet());
        tabsWrap.setLayoutParams(new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
        ));

        menuIcon = new AcidIcons.SvgIconView(this, AcidIcons.ICON_MENU, AcidTheme.text(mDark), 20);
        menuBtn = wrapBottomIconBtn(menuIcon, v -> showMainMenu());

        bottomBar.addView(backBtn);
        bottomBar.addView(forwardBtn);
        bottomBar.addView(homeBtn);
        bottomBar.addView(tabsWrap);
        bottomBar.addView(menuBtn);

        rootLayout.addView(bottomBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
        ));

        setContentView(rootLayout);
    }

    private void buildFindBar() {
        findBar = new LinearLayout(this);
        findBar.setOrientation(LinearLayout.HORIZONTAL);
        findBar.setGravity(Gravity.CENTER_VERTICAL);
        findBar.setPadding(dp(10), dp(6), dp(8), dp(6));
        findBar.setVisibility(View.GONE);

        findInput = new EditText(this);
        findInput.setSingleLine(true);
        findInput.setHint(AcidLocale.tr("在页面中查找..."));
        findInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        findInput.setPadding(dp(10), dp(6), dp(10), dp(6));
        findInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                runFindInPage(s != null ? s.toString() : "", 0);
            }
        });
        findBar.addView(findInput, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));

        findCountView = new TextView(this);
        findCountView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        findCountView.setPadding(dp(8), 0, dp(8), 0);
        findBar.addView(findCountView);

        TextView prevBtn = new TextView(this);
        prevBtn.setText("▲");
        prevBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        prevBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        prevBtn.setOnClickListener(v -> runFindInPage(
            findInput.getText().toString(), GeckoSession.FINDER_FIND_BACKWARDS
        ));
        findBar.addView(prevBtn);

        TextView nextBtn = new TextView(this);
        nextBtn.setText("▼");
        nextBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        nextBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        nextBtn.setOnClickListener(v -> runFindInPage(findInput.getText().toString(), 0));
        findBar.addView(nextBtn);

        TextView closeFindBtn = new TextView(this);
        closeFindBtn.setText("✕");
        closeFindBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        closeFindBtn.setPadding(dp(10), dp(6), dp(8), dp(6));
        closeFindBtn.setOnClickListener(v -> closeFindBar());
        findBar.addView(closeFindBtn);
    }

    private void openFindBar() {
        findBar.setVisibility(View.VISIBLE);
        findInput.requestFocus();
    }

    private void closeFindBar() {
        findBar.setVisibility(View.GONE);
        findCountView.setText("");
        if (activeTab != null) {
            activeTab.session.getFinder().clear();
        }
        hideKeyboard();
    }

    private void runFindInPage(String query, int flags) {
        if (activeTab == null) return;
        if (TextUtils.isEmpty(query)) {
            activeTab.session.getFinder().clear();
            findCountView.setText("");
            return;
        }
        activeTab.session.getFinder().find(query, flags).accept(result -> {
            if (result != null && findCountView != null) {
                if (result.total > 0) {
                    findCountView.setText(result.current + "/" + result.total);
                } else {
                    findCountView.setText("0/0");
                }
            }
        });
    }

    private FrameLayout wrapBottomIconBtn(AcidIcons.SvgIconView iv, View.OnClickListener listener) {
        FrameLayout wrap = new FrameLayout(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.gravity = Gravity.CENTER;
        wrap.addView(iv, lp);
        wrap.setOnClickListener(listener);
        wrap.setLayoutParams(new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
        ));
        return wrap;
    }

    private void applyThemeColors() {
        mDark = dataStore.isDarkMode();
        int bg = AcidTheme.bg(mDark);
        int text = AcidTheme.text(mDark);
        int muted = AcidTheme.muted(mDark);
        int accent = AcidTheme.accent(mDark);
        int border = AcidTheme.border(mDark);

        rootLayout.setBackgroundColor(bg);
        topBar.setBackgroundColor(bg);
        bottomBar.setBackgroundColor(bg);
        bottomDivider.setBackgroundColor(border);
        containerStrip.setBackgroundColor(AcidTheme.subtle(mDark));
        webContainer.setBackgroundColor(AcidTheme.bg(mDark));
        findBar.setBackgroundColor(AcidTheme.subtle(mDark));
        findInput.setTextColor(text);
        findInput.setHintTextColor(muted);
        findInput.setBackground(AcidTheme.pillBg(this, AcidTheme.formInputBg(mDark), border, 10));
        findCountView.setTextColor(muted);

        urlCapsule.setBackground(AcidTheme.pillBg(this, AcidTheme.subtle(mDark), border, 20));
        containerChip.setBackground(AcidTheme.pillBg(this, AcidTheme.menuItemBg(mDark), border, 14));
        containerPillLabel.setTextColor(text);
        urlInput.setTextColor(text);
        urlInput.setHintTextColor(muted);
        urlInput.setHint(AcidLocale.tr("搜索或输入网址..."));
        reloadBtn.setColor(muted);

        extBtnWrap.setBackground(AcidTheme.pillBg(
            this, AcidTheme.softTint(accent, mDark ? 36 : 20), AcidTheme.softTint(accent, 70), 14
        ));
        extIconView.setColor(accent);
        extCountView.setTextColor(accent);

        stripAddBtn.setTextColor(accent);
        stripCollapseBtn.setTextColor(muted);
        expandStripChip.setTextColor(accent);
        expandStripChip.setBackground(AcidTheme.pillBg(
            this, AcidTheme.menuItemBg(mDark), border, 12
        ));

        backIcon.setColor(text);
        forwardIcon.setColor(text);
        homeIcon.setColor(text);
        menuIcon.setColor(text);
        tabsCountBtn.setTextColor(text);
        tabsCountBtn.setBackground(AcidTheme.pillBg(this, Color.TRANSPARENT, text, 6));

        Window w = getWindow();
        if (w != null) {
            w.setStatusBarColor(bg);
            w.setNavigationBarColor(bg);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController ctrl = w.getInsetsController();
                if (ctrl != null) {
                    int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    ctrl.setSystemBarsAppearance(mDark ? 0 : mask, mask);
                }
            }
        }

        if (activeTab != null && isLocalHomeUrl(activeTab.url)) {
            activeTab.session.reload();
        }
        renderContainerStrip();
        updateNavigationUi();
    }

    private void setupBackHandler() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (findBar.getVisibility() == View.VISIBLE) {
                    closeFindBar();
                    return;
                }
                if (isFullscreen && activeTab != null) {
                    activeTab.session.exitFullScreen();
                    return;
                }
                if (activeTab != null && activeTab.canGoBack) {
                    activeTab.session.goBack();
                    return;
                }
                if (tabs.size() > 1 && activeTab != null) {
                    closeTab(activeTab);
                    return;
                }
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
            }
        });
    }

    private void navigateFromInput() {
        String raw = urlInput.getText() != null ? urlInput.getText().toString() : "";
        String target = VeilGeckoUrlUtils.resolveInputToUrl(raw, dataStore);
        hideKeyboard();
        urlInput.clearFocus();
        if (activeTab != null) {
            activeTab.session.loadUri(target);
        } else {
            createTab(VeilGeckoContainer.DEFAULT_ID, target, true);
        }
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null && urlInput != null) {
            imm.hideSoftInputFromWindow(urlInput.getWindowToken(), 0);
        }
    }

    private VeilGeckoTab createTab(
        @NonNull String containerId, @Nullable String initialUrl, boolean select
    ) {
        VeilGeckoContainer container = containerStore.findById(containerId);
        if (container == null) container = containerStore.getDefault();
        String tabId = "t" + (tabSeq++);
        GeckoSession session = buildConfiguredSession(container);
        VeilGeckoTab tab = new VeilGeckoTab(tabId, container.id, session, container.desktopMode);
        if (initialUrl != null && !initialUrl.isEmpty()) {
            tab.url = initialUrl;
        }
        attachSessionDelegates(tab);

        runtimeHolder.expectNextSessionContext(container.getContextId());
        session.open(runtime);
        tabs.add(tab);

        if (initialUrl != null && !initialUrl.isEmpty()) {
            session.loadUri(initialUrl);
        }
        if (select) {
            selectTab(tab);
        } else {
            updateNavigationUi();
        }
        return tab;
    }

    private GeckoSession buildConfiguredSession(@NonNull VeilGeckoContainer container) {
        GeckoSessionSettings settings =
            new GeckoSessionSettings.Builder()
                .contextId(container.getContextId())
                .useTrackingProtection(container.trackingProtection && dataStore.isAdBlockEnabled())
                .userAgentMode(
                    container.desktopMode
                        ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                        : GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
                .viewportMode(
                    container.desktopMode
                        ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                        : GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
                .build();
        return new GeckoSession(settings);
    }

    private void selectTab(@NonNull VeilGeckoTab tab) {
        if (activeTab == tab && geckoView.getSession() == tab.session) {
            updateNavigationUi();
            return;
        }
        if (activeTab != null) {
            activeTab.session.setActive(false);
            runtime.getWebExtensionController().setTabActive(activeTab.session, false);
        }
        geckoView.releaseSession();
        activeTab = tab;
        tab.session.setActive(true);
        geckoView.setSession(tab.session);
        runtime.getWebExtensionController().setTabActive(tab.session, true);

        VeilGeckoContainer container = containerStore.findById(tab.containerId);
        if (container != null) {
            runtimeHolder.setActiveContextId(container.getContextId());
        }
        updateNavigationUi();
        renderContainerStrip();
    }

    private void closeTab(@NonNull VeilGeckoTab tab) {
        int idx = tabs.indexOf(tab);
        if (idx < 0) return;
        boolean wasActive = (tab == activeTab);
        if (wasActive) {
            geckoView.releaseSession();
            runtime.getWebExtensionController().setTabActive(tab.session, false);
        }
        tabs.remove(idx);
        tab.session.close();

        if (tabs.isEmpty()) {
            activeTab = null;
            createTab(VeilGeckoContainer.DEFAULT_ID, getEffectiveHomeUrl(), true);
        } else if (wasActive) {
            int nextIdx = Math.min(idx, tabs.size() - 1);
            selectTab(tabs.get(nextIdx));
        } else {
            updateNavigationUi();
        }
    }

    private void attachSessionDelegates(@NonNull VeilGeckoTab tab) {
        GeckoSession session = tab.session;
        session.setPromptDelegate(promptHelper);

        session.setProgressDelegate(new GeckoSession.ProgressDelegate() {
            @Override
            public void onPageStart(@NonNull GeckoSession s, @NonNull String url) {
                tab.isLoading = true;
                tab.url = url;
                tab.progress = 10;
                if (tab == activeTab) updateNavigationUi();
            }

            @Override
            public void onPageStop(@NonNull GeckoSession s, boolean success) {
                tab.isLoading = false;
                tab.progress = 100;
                if (success && VeilGeckoHostHelper.isRealWebPageUrl(tab.url, getHomeBaseUrl())) {
                    dataStore.recordHistory(tab.url, tab.title, false, tab.containerId);
                    String host = VeilGeckoHostHelper.extractRegistrableHost(tab.url);
                    if (!host.isEmpty()) {
                        VeilGeckoContainer c = containerStore.findById(tab.containerId);
                        if (c != null && !c.hasKnownSiteHost(host)) {
                            c.addKnownSiteHost(host);
                            runtimeHolder.saveContainers();
                        }
                    }
                }
                if (tab == activeTab) {
                    updateNavigationUi();
                    renderContainerStrip();
                }
            }

            @Override
            public void onProgressChange(@NonNull GeckoSession s, int progress) {
                tab.progress = progress;
                if (tab == activeTab) {
                    progressBar.setProgress(progress);
                    progressBar.setVisibility(progress > 0 && progress < 100 ? View.VISIBLE : View.GONE);
                }
            }

            @Override
            public void onSecurityChange(@NonNull GeckoSession s, @NonNull SecurityInformation securityInfo) {
                tab.isSecure = securityInfo.isSecure;
                if (tab == activeTab) updateNavigationUi();
            }
        });

        session.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override
            public void onLocationChange(
                @NonNull GeckoSession s,
                @Nullable String url,
                @NonNull List<GeckoSession.PermissionDelegate.ContentPermission> perms,
                @NonNull Boolean hasUserGesture
            ) {
                if (url != null) {
                    tab.url = url;
                }
                if (tab == activeTab) {
                    updateNavigationUi();
                    renderContainerStrip();
                }
            }

            @Override
            public void onCanGoBack(@NonNull GeckoSession s, boolean canGoBack) {
                tab.canGoBack = canGoBack;
                if (tab == activeTab) updateNavigationUi();
            }

            @Override
            public void onCanGoForward(@NonNull GeckoSession s, boolean canGoForward) {
                tab.canGoForward = canGoForward;
                if (tab == activeTab) updateNavigationUi();
            }

            @Override
            @Nullable
            public GeckoResult<AllowOrDeny> onLoadRequest(
                @NonNull GeckoSession s, @NonNull LoadRequest request
            ) {
                String uri = request.uri;
                String lower = uri.toLowerCase(Locale.ROOT);
                if (lower.startsWith("veil-action://")) {
                    handleVeilActionUri(uri, tab);
                    return GeckoResult.fromValue(AllowOrDeny.DENY);
                }
                if (lower.startsWith("http://")
                    || lower.startsWith("https://")
                    || lower.startsWith("about:")
                    || lower.startsWith("resource:")
                    || lower.startsWith("file:")
                    || lower.startsWith("data:")
                    || lower.startsWith("blob:")
                    || lower.startsWith("moz-extension:")) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW);
                }
                try {
                    Intent intent = Intent.parseUri(uri, Intent.URI_INTENT_SCHEME);
                    intent.addCategory(Intent.CATEGORY_BROWSABLE);
                    startActivity(intent);
                } catch (Exception e) {
                    AcidFeedback.info(VeilGeckoActivity.this, AcidLocale.tr("无法打开外部链接: ") + uri);
                }
                return GeckoResult.fromValue(AllowOrDeny.DENY);
            }

            @Override
            @Nullable
            public GeckoResult<GeckoSession> onNewSession(@NonNull GeckoSession s, @NonNull String uri) {
                VeilGeckoTab popupTab = createTab(tab.containerId, null, true);
                return GeckoResult.fromValue(popupTab.session);
            }
        });

        session.setContentDelegate(new GeckoSession.ContentDelegate() {
            @Override
            public void onTitleChange(@NonNull GeckoSession s, @Nullable String title) {
                if (title != null && !title.trim().isEmpty()) {
                    tab.title = title.trim();
                }
            }

            @Override
            public void onCloseRequest(@NonNull GeckoSession s) {
                closeTab(tab);
            }

            @Override
            public void onFullScreen(@NonNull GeckoSession s, boolean fullScreen) {
                if (tab == activeTab) {
                    setFullscreenState(fullScreen);
                }
            }

            @Override
            public void onExternalResponse(@NonNull GeckoSession s, @NonNull WebResponse response) {
                enqueueSystemDownload(response);
            }
        });
    }

    private void handleVeilActionUri(@NonNull String rawUri, @NonNull VeilGeckoTab sourceTab) {
        Uri u = Uri.parse(rawUri);
        String host = u.getHost() != null ? u.getHost() : "";
        switch (host) {
            case "search": {
                String q = u.getQueryParameter("q");
                if (!TextUtils.isEmpty(q)) {
                    sourceTab.session.loadUri(VeilGeckoUrlUtils.resolveInputToUrl(q, dataStore));
                }
                break;
            }
            case "open": {
                String targetUrl = u.getQueryParameter("url");
                String cid = u.getQueryParameter("containerId");
                if (!TextUtils.isEmpty(targetUrl)) {
                    if (!TextUtils.isEmpty(cid) && containerStore.findById(cid) != null) {
                        openUrlInContainer(targetUrl, cid, true);
                    } else {
                        sourceTab.session.loadUri(targetUrl);
                    }
                }
                break;
            }
            case "add-shortcut":
                showShortcutEditorDialog(null);
                break;
            case "edit-shortcut": {
                String id = u.getQueryParameter("id");
                VeilHomeShortcutStore.Shortcut existing =
                    runtimeHolder.getHomeShortcutStore().findById(id);
                if (existing != null) showShortcutEditorDialog(existing);
                break;
            }
            case "open-bookmarks":
                openBookmarksHistorySheet(BookmarksHistorySheet.TAB_BOOKMARKS);
                break;
            case "open-history":
                openBookmarksHistorySheet(BookmarksHistorySheet.TAB_HISTORY);
                break;
            case "open-extensions":
                openExtensionsSheet();
                break;
            case "open-proxy":
                openProxySubscriptionSheet();
                break;
        }
    }

    private void showShortcutEditorDialog(@Nullable VeilHomeShortcutStore.Shortcut existing) {
        final VeilHomeShortcutStore store = runtimeHolder.getHomeShortcutStore();
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        final EditText etTitle = new EditText(this);
        etTitle.setSingleLine(true);
        etTitle.setHint(AcidLocale.tr("网站标题"));
        etTitle.setText(existing != null ? existing.title : "");
        etTitle.setTextColor(AcidTheme.text(mDark));
        etTitle.setHintTextColor(AcidTheme.muted(mDark));
        etTitle.setPadding(dp(10), dp(8), dp(10), dp(8));
        etTitle.setBackground(AcidTheme.pillBg(this, AcidTheme.formInputBg(mDark), AcidTheme.border(mDark), 10));
        body.addView(etTitle);

        final EditText etUrl = new EditText(this);
        etUrl.setSingleLine(true);
        etUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        etUrl.setHint("https://...");
        etUrl.setText(existing != null ? existing.url : "https://");
        etUrl.setTextColor(AcidTheme.text(mDark));
        etUrl.setHintTextColor(AcidTheme.muted(mDark));
        etUrl.setPadding(dp(10), dp(8), dp(10), dp(8));
        etUrl.setBackground(AcidTheme.pillBg(this, AcidTheme.formInputBg(mDark), AcidTheme.border(mDark), 10));
        LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        uLp.topMargin = dp(8);
        body.addView(etUrl, uLp);

        // Container binding chips
        final String[] selectedCid = { existing != null && existing.containerId != null ? existing.containerId : "" };
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        List<VeilGeckoContainer> allC = containerStore.getAll();
        final List<TextView> chipViews = new ArrayList<>();
        final List<String> chipIds = new ArrayList<>();
        chipIds.add("");
        for (VeilGeckoContainer c : allC) chipIds.add(c.id);

        final Runnable refreshChips = () -> {
            int accent = AcidTheme.accent(mDark);
            for (int i = 0; i < chipViews.size(); i++) {
                boolean sel = chipIds.get(i).equals(selectedCid[0]);
                TextView tv = chipViews.get(i);
                tv.setTextColor(sel ? AcidTheme.onColor(accent) : AcidTheme.muted(mDark));
                tv.setBackground(AcidTheme.pillBg(
                    this, sel ? accent : AcidTheme.subtle(mDark), sel ? 0 : AcidTheme.border(mDark), 14
                ));
            }
        };

        for (int i = 0; i < chipIds.size(); i++) {
            final String idVal = chipIds.get(i);
            TextView tv = new TextView(this);
            tv.setText(i == 0 ? AcidLocale.tr("不绑定容器") : allC.get(i - 1).name);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            tv.setPadding(dp(10), dp(5), dp(10), dp(5));
            tv.setOnClickListener(v -> {
                selectedCid[0] = idVal;
                refreshChips.run();
            });
            chipViews.add(tv);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            if (i > 0) lp.leftMargin = dp(6);
            chipRow.addView(tv, lp);
        }
        refreshChips.run();
        hsv.addView(chipRow);
        LinearLayout.LayoutParams hsvLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        hsvLp.topMargin = dp(10);
        body.addView(hsv, hsvLp);

        AcidDialog dlg = new AcidDialog(this, mDark)
            .setTitle(existing != null ? "编辑快捷方式" : "添加快捷方式")
            .setCustomView(body)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", dialog -> {
                String t = etTitle.getText() != null ? etTitle.getText().toString().trim() : "";
                String url = etUrl.getText() != null ? etUrl.getText().toString().trim() : "";
                if (url.isEmpty() || "https://".equals(url)) {
                    AcidFeedback.error(this, AcidLocale.tr("请输入有效网址"));
                    return false;
                }
                if (!url.contains("://")) url = "https://" + url;
                if (t.isEmpty()) t = VeilGeckoUrlUtils.extractDisplayHost(url);
                if (existing != null) {
                    store.updateShortcut(existing.id, t, url, selectedCid[0]);
                } else {
                    store.addShortcut(t, url, selectedCid[0], 0xFF0F766E);
                }
                if (activeTab != null && isLocalHomeUrl(activeTab.url)) {
                    activeTab.session.reload();
                }
                return true;
            });
        if (existing != null) {
            dlg.setNeutralButton("删除", true, dialog -> {
                store.deleteShortcut(existing.id);
                if (activeTab != null && isLocalHomeUrl(activeTab.url)) {
                    activeTab.session.reload();
                }
                return true;
            });
        }
        dlg.show();
    }

    private void setFullscreenState(boolean fullScreen) {
        isFullscreen = fullScreen;
        updateChromeVisibility();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController ctrl = getWindow().getInsetsController();
            if (ctrl != null) {
                if (fullScreen) {
                    ctrl.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    ctrl.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    ctrl.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            }
        }
    }

    private void updateChromeVisibility() {
        boolean hideAllChrome = isFullscreen || isStandalonePwa;
        topBar.setVisibility(hideAllChrome ? View.GONE : View.VISIBLE);
        bottomBar.setVisibility(hideAllChrome ? View.GONE : View.VISIBLE);
        bottomDivider.setVisibility(hideAllChrome ? View.GONE : View.VISIBLE);

        boolean showStripSetting = dataStore.isShowAccountStrip();
        if (hideAllChrome || !showStripSetting) {
            containerStrip.setVisibility(View.GONE);
            expandStripChip.setVisibility(View.GONE);
        } else {
            containerStrip.setVisibility(containerStripCollapsed ? View.GONE : View.VISIBLE);
            expandStripChip.setVisibility(containerStripCollapsed ? View.VISIBLE : View.GONE);
        }
    }

    private void enqueueSystemDownload(@NonNull WebResponse response) {
        try {
            String url = response.uri;
            if (!url.startsWith("http://") && !url.startsWith("https://")) return;
            String contentDisposition = response.headers.get("Content-Disposition");
            if (contentDisposition == null) contentDisposition = response.headers.get("content-disposition");
            String mime = response.headers.get("Content-Type");
            if (mime == null) mime = response.headers.get("content-type");
            String filename = URLUtil.guessFileName(url, contentDisposition, mime);
            long id = VeilGeckoDownloadsSheet.enqueueDownload(
                this, dataStore, url, null, contentDisposition, mime, filename
            );
            if (id > 0) {
                AcidFeedback.info(this, AcidLocale.tr("开始下载: ") + filename);
            } else {
                AcidFeedback.error(this, AcidLocale.tr("下载入队失败"));
            }
        } catch (Exception e) {
            AcidFeedback.error(this, AcidLocale.tr("下载失败: ") + e.getMessage());
        }
    }

    private VeilGeckoContainer getActiveContainer() {
        VeilGeckoContainer c = activeTab != null ? containerStore.findById(activeTab.containerId) : null;
        return c != null ? c : containerStore.getDefault();
    }

    private void updateNavigationUi() {
        if (activeTab == null) return;
        VeilGeckoContainer container = getActiveContainer();

        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(container.color);
        containerDotView.setBackground(dotBg);
        containerPillLabel.setText(container.name);

        if (!urlInput.hasFocus()) {
            if (isLocalHomeUrl(activeTab.url)) {
                urlInput.setText("");
            } else {
                urlInput.setText(activeTab.url);
            }
        }

        boolean isHome = isLocalHomeUrl(activeTab.url);
        if (isHome) {
            shieldBtn.setColor(AcidTheme.accent(mDark));
        } else if (activeTab.url != null && activeTab.url.startsWith("https://") && activeTab.isSecure) {
            shieldBtn.setColor(AcidTheme.COLOR_GREEN);
        } else {
            shieldBtn.setColor(AcidTheme.COLOR_AMBER);
        }

        reloadBtn.setIcon(activeTab.isLoading ? AcidIcons.ICON_CLOSE : AcidIcons.ICON_RELOAD);
        reloadBtn.setColor(AcidTheme.muted(mDark));
        progressBar.setVisibility(
            activeTab.isLoading && activeTab.progress < 100 ? View.VISIBLE : View.GONE
        );
        progressBar.setProgress(activeTab.progress);

        backBtn.setAlpha(activeTab.canGoBack ? 1.0f : 0.3f);
        forwardBtn.setAlpha(activeTab.canGoForward ? 1.0f : 0.3f);
        tabsCountBtn.setText(String.valueOf(tabs.size()));

        String slug = VeilGeckoUrlUtils.extractAmoSlug(activeTab.url);
        currentAmoSlug = slug;
        if (slug != null) {
            amoBannerText.setText("🧩 " + AcidLocale.tr("检测到扩展 ") + slug + " · " + AcidLocale.tr("一键直装"));
            amoBanner.setVisibility(View.VISIBLE);
        } else {
            amoBanner.setVisibility(View.GONE);
        }
    }

    private void updateExtensionBadge() {
        if (extCountView == null || extManager == null) return;
        int count = extManager.getEnabledCount();
        if (count > 0) {
            extCountView.setVisibility(View.VISIBLE);
            extCountView.setText(String.valueOf(count));
        } else {
            extCountView.setVisibility(View.GONE);
        }
    }

    private void renderContainerStrip() {
        if (containerPillsRow == null) return;
        containerPillsRow.removeAllViews();
        String currentCid = activeTab != null ? activeTab.containerId : VeilGeckoContainer.DEFAULT_ID;
        String currentUrl = activeTab != null ? activeTab.url : "";

        List<VeilGeckoContainer> visible = VeilGeckoHostHelper.resolveVisibleStripContainers(
            containerStore.getAll(),
            tabs,
            currentCid,
            currentUrl,
            getHomeBaseUrl(),
            dataStore.loadBookmarks(),
            dataStore.loadHistory()
        );

        for (VeilGeckoContainer c : visible) {
            boolean isCurrent = c.id.equals(currentCid);
            LinearLayout pill = new LinearLayout(this);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setBackground(AcidTheme.pillBg(
                this,
                isCurrent ? AcidTheme.softTint(c.color, mDark ? 48 : 24) : AcidTheme.menuItemBg(mDark),
                isCurrent ? c.color : AcidTheme.border(mDark),
                11
            ));
            pill.setPadding(dp(8), dp(3), dp(8), dp(3));

            View dot = new View(this);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(c.color);
            dot.setBackground(dotBg);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
            dotLp.rightMargin = dp(4);
            pill.addView(dot, dotLp);

            TextView label = new TextView(this);
            String text = c.hasActiveProxy() ? (c.name + " · 🌐") : c.name;
            label.setText(text);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            label.setTypeface(isCurrent ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            label.setTextColor(isCurrent ? c.color : AcidTheme.text(mDark));
            pill.addView(label);

            pill.setOnClickListener(v -> onContainerCapsuleClicked(c));
            pill.setOnLongClickListener(v -> {
                showEditContainerDialog(c);
                return true;
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            lp.rightMargin = dp(6);
            containerPillsRow.addView(pill, lp);
        }
    }

    private void onContainerCapsuleClicked(@NonNull VeilGeckoContainer target) {
        String currentUrl = activeTab != null ? activeTab.url : "";
        VeilGeckoHostHelper.CapsuleSwitchPlan plan = VeilGeckoHostHelper.resolveContainerSwitchPlan(
            tabs, activeTab, target.id, currentUrl, getHomeBaseUrl()
        );
        switch (plan.action) {
            case ALREADY_ACTIVE:
                break;
            case SWITCH_SAME_SITE_TAB:
            case SWITCH_EXISTING_TAB:
                if (plan.targetTab != null) selectTab(plan.targetTab);
                break;
            case OPEN_NEW_HOME_TAB:
                createTab(target.id, getEffectiveHomeUrl(), true);
                break;
        }
    }

    private void openUrlInContainer(@NonNull String url, @NonNull String containerId, boolean switchTo) {
        String targetHost = VeilGeckoHostHelper.extractRegistrableHost(url);
        for (int i = tabs.size() - 1; i >= 0; i--) {
            VeilGeckoTab t = tabs.get(i);
            if (containerId.equals(t.containerId)) {
                if (url.equals(t.url) || (!targetHost.isEmpty() && targetHost.equals(VeilGeckoHostHelper.extractRegistrableHost(t.url)))) {
                    t.session.loadUri(url);
                    if (switchTo) selectTab(t);
                    return;
                }
            }
        }
        createTab(containerId, url, switchTo);
    }

    private void showSitePrivacyPopup() {
        VeilGeckoContainer c = getActiveContainer();
        String url = activeTab != null ? activeTab.url : "";
        boolean isHttps = url != null && url.startsWith("https://") && activeTab != null && activeTab.isSecure;
        boolean etp = dataStore.isAdBlockEnabled();

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView tvConn = new TextView(this);
        tvConn.setText(isLocalHomeUrl(url)
            ? AcidLocale.tr("本地安全页面 (Veil 主页)")
            : (isHttps ? AcidLocale.tr("🔒 HTTPS 加密连接安全") : AcidLocale.tr("⚠ 非加密或未验证连接")));
        tvConn.setTextColor(isHttps ? AcidTheme.COLOR_GREEN : AcidTheme.text(mDark));
        tvConn.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        tvConn.setTypeface(Typeface.DEFAULT_BOLD);
        body.addView(tvConn);

        TextView tvContainer = new TextView(this);
        tvContainer.setText(AcidLocale.tr("当前隔离容器: ") + c.name + "  (" + c.getMaskedProxyLabel() + ")");
        tvContainer.setTextColor(AcidTheme.muted(mDark));
        tvContainer.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvContainer.setPadding(0, dp(6), 0, dp(10));
        body.addView(tvContainer);

        body.addView(AcidWidgets.switchRow(
            this, mDark, AcidIcons.ICON_SHIELD, AcidTheme.COLOR_GREEN,
            "增强追踪保护 (ETP)", "拦截第三方追踪器与跨站 Cookie",
            etp, isChecked -> {
                dataStore.setAdBlockEnabled(isChecked);
                runtimeHolder.applyEngineSettings();
                if (activeTab != null) {
                    activeTab.session.getSettings().setUseTrackingProtection(isChecked && c.trackingProtection);
                    activeTab.session.reload();
                }
            }
        ));

        new AcidDialog(this, mDark)
            .setTitle("站点隐私与容器防护")
            .setCustomView(body)
            .setNeutralButton("清理当前容器数据", true, d -> {
                clearContainerData(c);
                return true;
            })
            .setPositiveButton("确定", null)
            .show();
    }

    private void onTopExtensionButtonClicked() {
        List<WebExtension> enabled = new ArrayList<>();
        for (WebExtension ext : extManager.getUserExtensions()) {
            if (ext.metaData.enabled) enabled.add(ext);
        }
        if (enabled.isEmpty()) {
            openExtensionsSheet();
            return;
        }
        List<AcidContextMenu.ActionItem> actions = new ArrayList<>();
        for (WebExtension ext : enabled) {
            String title = ext.metaData.name != null ? ext.metaData.name : ext.id;
            actions.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_EXTENSION, title, () -> {
                extManager.triggerExtension(ext);
            }));
        }
        actions.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_SETTINGS, "管理 Firefox 扩展中心", this::openExtensionsSheet));
        AcidContextMenu.showForAnchor(this, extBtnWrap, mDark, AcidLocale.tr("已启用扩展"), actions);
    }

    private void showCreateContainerDialog() {
        VeilGeckoContainerDialog.showCreateDialog(
            this, mDark, containerStore,
            new VeilGeckoContainerDialog.Callback() {
                @Override
                public void onContainerCreated(@NonNull VeilGeckoContainer container) {
                    runtimeHolder.saveContainers();
                    renderContainerStrip();
                    createTab(container.id, getEffectiveHomeUrl(), true);
                }
                @Override public void onContainerUpdated(@NonNull VeilGeckoContainer container) {}
                @Override public void onClearContainerData(@NonNull VeilGeckoContainer container) {}
                @Override public void onDeleteContainer(@NonNull VeilGeckoContainer container) {}
                @Override
                public void onPickSubscriptionNode(String currentUri, @NonNull VeilGeckoContainerDialog.NodePickedConsumer consumer) {
                    openProxyPickerSheet(currentUri, consumer);
                }
            });
    }

    private void showEditContainerDialog(@NonNull VeilGeckoContainer container) {
        VeilGeckoContainerDialog.showEditDialog(
            this, mDark, container,
            new VeilGeckoContainerDialog.Callback() {
                @Override public void onContainerCreated(@NonNull VeilGeckoContainer c) {}
                @Override
                public void onContainerUpdated(@NonNull VeilGeckoContainer c) {
                    containerStore.updateContainer(c);
                    runtimeHolder.saveContainers();
                    for (VeilGeckoTab tab : tabs) {
                        if (tab.containerId.equals(c.id)) {
                            tab.isDesktopMode = c.desktopMode;
                            applyTabViewportAndUa(tab);
                        }
                    }
                    updateNavigationUi();
                    renderContainerStrip();
                    AcidFeedback.info(VeilGeckoActivity.this, AcidLocale.tr("容器已更新: ") + c.name + " (" + c.getMaskedProxyLabel() + ")");
                }
                @Override
                public void onClearContainerData(@NonNull VeilGeckoContainer c) {
                    clearContainerData(c);
                }
                @Override
                public void onDeleteContainer(@NonNull VeilGeckoContainer c) {
                    List<VeilGeckoTab> toClose = new ArrayList<>();
                    for (VeilGeckoTab tab : tabs) {
                        if (tab.containerId.equals(c.id)) toClose.add(tab);
                    }
                    for (VeilGeckoTab tab : toClose) closeTab(tab);
                    runtime.getStorageController().clearDataForSessionContext(c.getContextId());
                    containerStore.deleteContainer(c.id);
                    runtimeHolder.saveContainers();
                    renderContainerStrip();
                    AcidFeedback.info(VeilGeckoActivity.this, AcidLocale.tr("已删除容器: ") + c.name);
                }
                @Override
                public void onPickSubscriptionNode(String currentUri, @NonNull VeilGeckoContainerDialog.NodePickedConsumer consumer) {
                    openProxyPickerSheet(currentUri, consumer);
                }
            });
    }

    private void applyTabViewportAndUa(@NonNull VeilGeckoTab tab) {
        tab.session.getSettings().setUserAgentMode(
            tab.isDesktopMode ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP : GeckoSessionSettings.USER_AGENT_MODE_MOBILE
        );
        tab.session.getSettings().setViewportMode(
            tab.isDesktopMode ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP : GeckoSessionSettings.VIEWPORT_MODE_MOBILE
        );
    }

    private void clearContainerData(@NonNull VeilGeckoContainer c) {
        List<VeilGeckoTab> toClose = new ArrayList<>();
        for (VeilGeckoTab tab : tabs) {
            if (tab.containerId.equals(c.id)) toClose.add(tab);
        }
        for (VeilGeckoTab tab : toClose) closeTab(tab);
        runtime.getStorageController().clearDataForSessionContext(c.getContextId());
        c.clearKnownSiteHosts();
        runtimeHolder.saveContainers();
        AcidFeedback.info(this, AcidLocale.tr("已清除容器「") + c.name + AcidLocale.tr("」全部站点数据"));
    }

    private void showContainerQuickMenu() {
        List<VeilGeckoContainer> all = containerStore.getAll();
        List<AcidContextMenu.ActionItem> items = new ArrayList<>();
        for (VeilGeckoContainer c : all) {
            items.add(new AcidContextMenu.ActionItem(
                AcidIcons.ICON_CONTAINER,
                c.name + " · " + c.getMaskedProxyLabel(),
                () -> onContainerCapsuleClicked(c)
            ));
        }
        items.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_PLUS, "新建隔离容器", this::showCreateContainerDialog));
        AcidContextMenu.showForAnchor(this, containerChip, mDark, AcidLocale.tr("隔离容器（长按配置代理）"), items);
    }

    private void openExtensionsSheet() {
        VeilGeckoExtensionsSheet sheet = new VeilGeckoExtensionsSheet(
            this, extManager,
            new VeilGeckoExtensionsSheet.Actions() {
                @Override public void onPickLocalXpi() { xpiPickerLauncher.launch(new String[] { "*/*" }); }
                @Override public void onOpenAmoStore() {
                    String cId = activeTab != null ? activeTab.containerId : VeilGeckoContainer.DEFAULT_ID;
                    createTab(cId, "https://addons.mozilla.org/zh-CN/firefox/", true);
                }
            });
        sheet.applyTheme(mDark);
        sheet.show();
    }

    private VeilProxySubscriptionSheet ensureProxySheet() {
        if (proxySheet == null) {
            proxySheet = new VeilProxySubscriptionSheet(this, new VeilProxySubscriptionSheet.Host() {
                @Override public VeilProxySubscriptionManager getSubscriptionManager() { return runtimeHolder.getSubscriptionManager(); }
                @Override public VeilMihomoEngine getMihomoEngine() { return runtimeHolder.getMihomoEngine(); }
                @Override public VeilNodeProbeManager getNodeProbeManager() { return runtimeHolder.getNodeProbeManager(); }
                @Override public String getActiveContainerLabel() { return getActiveContainer().name; }
                @Override public boolean isActiveContainerProxyEnabled() { return getActiveContainer().hasActiveProxy(); }
                @Override public String getActiveContainerProxyDisplay() { return getActiveContainer().getMaskedProxyLabel(); }
                @Override public String getActiveContainerProxyUri() { return getActiveContainer().proxyUri; }
                @Override public int getActiveContainerLocalProxyPort() {
                    return runtimeHolder.getLocalProxyPortForContainer(getActiveContainer().id);
                }
                @Override
                public void onApplyNodeToActiveContainer(VeilProxySubscriptionManager.ProxyNode node) {
                    VeilGeckoContainer c = getActiveContainer();
                    c.bindSubscriptionNode(node);
                    containerStore.updateContainer(c);
                    runtimeHolder.saveContainers();
                    renderContainerStrip();
                }
            });
        }
        proxySheet.applyTheme(mDark);
        return proxySheet;
    }

    private void openProxySubscriptionSheet() {
        VeilProxySubscriptionSheet sheet = ensureProxySheet();
        sheet.prepareBrowseMode();
        sheet.show();
    }

    private void openProxyPickerSheet(String currentUri, @NonNull VeilGeckoContainerDialog.NodePickedConsumer consumer) {
        VeilProxySubscriptionSheet sheet = ensureProxySheet();
        sheet.preparePickerMode(currentUri, node -> consumer.onNodePicked(node));
        sheet.show();
    }

    private void openBookmarksHistorySheet(int tab) {
        if (bookmarksHistorySheet == null) {
            bookmarksHistorySheet = new BookmarksHistorySheet(
                this, dataStore,
                new BookmarksHistorySheet.Host() {
                    @Override
                    public String getActiveContainerId() {
                        return activeTab != null ? activeTab.containerId : VeilGeckoContainer.DEFAULT_ID;
                    }
                    @Override
                    public boolean isLocalHomeUrl(String url) {
                        return VeilGeckoActivity.this.isLocalHomeUrl(url);
                    }
                    @Override
                    public List<BookmarksHistorySheet.ContainerInfo> listContainers() {
                        List<VeilGeckoContainer> all = containerStore.getAll();
                        List<BookmarksHistorySheet.ContainerInfo> out = new ArrayList<>(all.size());
                        for (VeilGeckoContainer c : all) {
                            out.add(new BookmarksHistorySheet.ContainerInfo(
                                c.id, c.name, String.format("#%06X", (0xFFFFFF & c.color))
                            ));
                        }
                        return out;
                    }
                    @Override
                    public BookmarksHistorySheet.ContainerInfo getContainer(String containerId) {
                        VeilGeckoContainer c = containerStore.findById(containerId);
                        if (c == null) return null;
                        return new BookmarksHistorySheet.ContainerInfo(
                            c.id, c.name, String.format("#%06X", (0xFFFFFF & c.color))
                        );
                    }
                    @Override
                    public boolean hasContainer(String containerId) {
                        return containerStore.findById(containerId) != null;
                    }
                    @Override
                    public void openNewTabInContainer(String url, String containerId, boolean switchTo) {
                        openUrlInContainer(url, containerId, switchTo);
                    }
                },
                new BookmarksHistorySheet.OnNavigateListener() {
                    @Override
                    public void onNavigateUrl(String url) {
                        if (activeTab != null) activeTab.session.loadUri(url);
                    }
                    @Override
                    public void onNavigateBookmark(String url, String containerId) {
                        String cid = !TextUtils.isEmpty(containerId) ? containerId : getActiveContainer().id;
                        openUrlInContainer(url, cid, true);
                    }
                    @Override
                    public void onNavigateHistory(String url, String containerId) {
                        String cid = !TextUtils.isEmpty(containerId) ? containerId : getActiveContainer().id;
                        openUrlInContainer(url, cid, true);
                    }
                }
            );
            bookmarksHistorySheet.setBookmarkIoListener(new BookmarksHistorySheet.BookmarkIoListener() {
                @Override
                public void onImportBookmarksRequested() {
                    bookmarkImportLauncher.launch(new String[] { "text/html", "*/*" });
                }
                @Override
                public void onExportBookmarksRequested() {
                    bookmarkExportLauncher.launch("veil-bookmarks.html");
                }
            });
        }
        bookmarksHistorySheet.applyTheme(mDark);
        String curTitle = activeTab != null ? activeTab.title : "";
        String curUrl = activeTab != null ? activeTab.url : "";
        bookmarksHistorySheet.prepareTab(tab, curTitle, curUrl);
        bookmarksHistorySheet.show();
    }

    private void importNetscapeBookmarksFromUri(@NonNull Uri uri) {
        AcidAsync.run(() -> {
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                if (is == null) return;
                BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
                NetscapeBookmarkCodec.ImportParseResult parsed =
                    NetscapeBookmarkCodec.parseImportContent(sb.toString());
                if (!parsed.ok) {
                    AcidAsync.postToMain(() -> AcidFeedback.error(
                        VeilGeckoActivity.this,
                        parsed.errorMessage != null ? parsed.errorMessage : AcidLocale.tr("书签文件解析失败")
                    ));
                    return;
                }
                BookmarkRepository.ImportSummary summary = dataStore.importBookmarks(parsed.items);
                AcidAsync.postToMain(() -> AcidFeedback.info(
                    VeilGeckoActivity.this,
                    AcidLocale.tr("已导入 ") + summary.addedCount + AcidLocale.tr(" 条书签")
                ));
            } catch (Throwable t) {
                AcidAsync.postToMain(() -> AcidFeedback.error(
                    VeilGeckoActivity.this, AcidLocale.tr("导入书签失败: ") + t.getMessage()
                ));
            }
        });
    }

    private void exportNetscapeBookmarksToUri(@NonNull Uri uri) {
        AcidAsync.run(() -> {
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) return;
                List<BrowserDataStore.EntryItem> all = dataStore.loadBookmarks();
                String html = NetscapeBookmarkCodec.exportToHtml(all);
                os.write(html.getBytes(StandardCharsets.UTF_8));
                AcidAsync.postToMain(() -> AcidFeedback.info(
                    VeilGeckoActivity.this, AcidLocale.tr("已导出 ") + all.size() + AcidLocale.tr(" 条书签")
                ));
            } catch (Throwable t) {
                AcidAsync.postToMain(() -> AcidFeedback.error(
                    VeilGeckoActivity.this, AcidLocale.tr("导出书签失败: ") + t.getMessage()
                ));
            }
        });
    }

    private void showTabSwitcherSheet() {
        VeilGeckoTabsSheet sheet = new VeilGeckoTabsSheet(this, new VeilGeckoTabsSheet.Host() {
            @Override public List<VeilGeckoTab> getTabs() { return tabs; }
            @Override public VeilGeckoTab getActiveTab() { return activeTab; }
            @Override public VeilGeckoContainer getContainer(String containerId) { return containerStore.findById(containerId); }
            @Override public boolean isHomeUrl(String url) { return isLocalHomeUrl(url); }
            @Override public void onSelectTab(VeilGeckoTab tab) { selectTab(tab); }
            @Override public void onCloseTab(VeilGeckoTab tab) { closeTab(tab); }
            @Override
            public void onCloseAllTabs() {
                if (geckoView != null) geckoView.releaseSession();
                for (VeilGeckoTab t : tabs) t.session.close();
                tabs.clear();
                activeTab = null;
                createTab(VeilGeckoContainer.DEFAULT_ID, getEffectiveHomeUrl(), true);
            }
            @Override
            public void onNewTab() {
                String cId = activeTab != null ? activeTab.containerId : VeilGeckoContainer.DEFAULT_ID;
                createTab(cId, getEffectiveHomeUrl(), true);
            }
        });
        sheet.applyTheme(mDark);
        sheet.show();
    }

    private void showMainMenu() {
        BrowserMenuSheet menu = new BrowserMenuSheet(this, null, dataStore);
        menu.applyTheme(mDark);

        boolean desktop = activeTab != null && activeTab.isDesktopMode;
        VeilGeckoContainer cur = getActiveContainer();

        List<BrowserMenuSheet.TileSpec> tiles = new ArrayList<>();
        // Page 1 (4 x 2)
        tiles.add(BrowserMenuSheet.TileSpec.route(
            mDark ? AcidIcons.ICON_SUN : AcidIcons.ICON_MOON,
            mDark ? "日间模式" : "夜间模式",
            () -> {
                dataStore.setDarkMode(!dataStore.isDarkMode());
                applyThemeColors();
            }
        ));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_BOOKMARK, "书签收藏", () ->
            openBookmarksHistorySheet(BookmarksHistorySheet.TAB_BOOKMARKS)
        ));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_HISTORY, "历史浏览", () ->
            openBookmarksHistorySheet(BookmarksHistorySheet.TAB_HISTORY)
        ));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_DOWNLOAD, "下载管理", () -> {
            VeilGeckoDownloadsSheet ds = new VeilGeckoDownloadsSheet(this, dataStore);
            ds.applyTheme(mDark);
            ds.show();
        }));
        tiles.add(BrowserMenuSheet.TileSpec.route(
            desktop ? AcidIcons.ICON_MOBILE : AcidIcons.ICON_DESKTOP,
            desktop ? "手机模式" : "电脑模式",
            () -> {
                if (activeTab != null) {
                    activeTab.isDesktopMode = !activeTab.isDesktopMode;
                    applyTabViewportAndUa(activeTab);
                    activeTab.session.reload();
                }
            }
        ));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_SEARCH, "页内查找", this::openFindBar));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_EXTENSION, "扩展应用", this::openExtensionsSheet));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_SETTINGS, "设置", this::openSettingsSheet));

        // Page 2 (4 x 2)
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_CONTAINER, "容器配置", () -> showEditContainerDialog(cur)));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_PROXY_SUB, "代理订阅", this::openProxySubscriptionSheet));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_SHIELD, "隐私防护", this::showSitePrivacyPopup));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_PLUS, "新建容器", this::showCreateContainerDialog));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_FULLSCREEN, "全屏模式", () -> setFullscreenState(!isFullscreen)));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_ADD_TO_HOME, "添加到桌面", () -> {
            if (activeTab != null && !isLocalHomeUrl(activeTab.url)) {
                VeilGeckoPwaShortcutHelper.promptAndCreate(
                    this, mDark, activeTab.url, activeTab.title, cur
                );
            } else {
                AcidFeedback.info(this, AcidLocale.tr("请先打开一个网页再添加到桌面"));
            }
        }));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_RELOAD, "刷新页面", () -> {
            if (activeTab != null) activeTab.session.reload();
        }));
        tiles.add(BrowserMenuSheet.TileSpec.route(AcidIcons.ICON_INFO, "关于 Veil", () -> {
            AboutSheet about = new AboutSheet(this, new AboutSheet.OnAboutActionListener() {
                @Override
                public void onNavigateToUrl(String url) {
                    if (activeTab != null) activeTab.session.loadUri(url);
                }
                @Override
                public void onStartApkDownload(String url, String fileName) {
                    VeilGeckoDownloadsSheet.enqueueDownload(VeilGeckoActivity.this, dataStore, url, null, null, null, fileName);
                    AcidFeedback.info(VeilGeckoActivity.this, AcidLocale.tr("开始下载: ") + fileName);
                }
            });
            about.applyTheme(mDark);
            about.show();
        }));

        menu.setTiles(tiles);
        menu.show();
    }

    private void openSettingsSheet() {
        VeilGeckoSettingsSheet sheet = new VeilGeckoSettingsSheet(
            this, dataStore,
            new VeilGeckoSettingsSheet.Host() {
                @Override
                public void onThemeOrLanguageChanged() {
                    applyThemeColors();
                }
                @Override
                public void onContainerStripVisibilityChanged(boolean show) {
                    updateChromeVisibility();
                }
                @Override
                public void onEngineSettingsChanged() {
                    runtimeHolder.applyEngineSettings();
                    if (activeTab != null) activeTab.session.reload();
                }
                @Override
                public void onOpenUrl(String url) {
                    if (activeTab != null) activeTab.session.loadUri(url);
                }
            }
        );
        sheet.applyTheme(mDark);
        sheet.show();
    }

    private String resolveContainerIdForExtension(@Nullable String cookieStoreId) {
        if (cookieStoreId != null) {
            for (VeilGeckoContainer c : containerStore.getAll()) {
                if (cookieStoreId.equals(c.getContextId()) || cookieStoreId.equals(c.getSafeContextId())) {
                    return c.id;
                }
            }
        }
        return activeTab != null ? activeTab.containerId : VeilGeckoContainer.DEFAULT_ID;
    }

    @Nullable
    private String extractIntentUrl(@Nullable Intent intent) {
        if (intent == null) return null;
        if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            String s = intent.getDataString();
            if (s != null && (s.startsWith("http://") || s.startsWith("https://"))) {
                return s;
            }
        }
        return null;
    }
}
