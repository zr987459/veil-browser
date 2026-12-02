package com.ziro.veil.gecko;

import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.URLUtil;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebResponse;

/**
 * Main browser host activity for Veil Gecko (v0.2.0-alpha.1).
 * Powered by Mozilla GeckoView 161 with multi-container contextId isolation,
 * per-container proxy routing, and official WebExtensionController support.
 */
public class VeilGeckoActivity extends AppCompatActivity {
  private VeilGeckoRuntime runtimeHolder;
  private GeckoRuntime runtime;
  private VeilGeckoContainerStore containerStore;
  private VeilGeckoExtensionManager extManager;
  private VeilGeckoPromptHelper promptHelper;

  private final List<VeilGeckoTab> tabs = new ArrayList<>();
  private VeilGeckoTab activeTab;
  private int tabSeq = 1;
  private boolean containerStripCollapsed = false;
  private boolean isFullscreen = false;

  // UI views
  private LinearLayout topBar;
  private View containerDotView;
  private TextView containerPillLabel;
  private TextView lockView;
  private EditText urlInput;
  private TextView reloadBtn;
  private TextView extBadgeBtn;
  private ProgressBar progressBar;

  private FrameLayout webContainer;
  private GeckoView geckoView;

  private LinearLayout amoBanner;
  private TextView amoBannerText;
  private String currentAmoSlug;

  private LinearLayout containerStrip;
  private LinearLayout containerPillsRow;
  private TextView expandStripChip;

  private LinearLayout bottomBar;
  private TextView backBtn;
  private TextView forwardBtn;
  private TextView tabsCountBtn;

  private float density;
  private VeilGeckoPromptHelper.FileCallback pendingFileCallback;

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
              cb.onFilesSelected(uri != null ? new Uri[] {uri} : null);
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

  @Override
  protected void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    density = getResources().getDisplayMetrics().density;

    runtimeHolder = VeilGeckoRuntime.getInstance(this);
    runtime = runtimeHolder.getRuntime();
    containerStore = runtimeHolder.getContainerStore();

    promptHelper =
        new VeilGeckoPromptHelper(
            this,
            (mimeTypes, allowMultiple, callback) -> {
              pendingFileCallback = callback;
              String[] types =
                  (mimeTypes != null && mimeTypes.length > 0)
                      ? mimeTypes
                      : new String[] {"*/*"};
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
    setupBackHandler();

    String initialUrl = extractIntentUrl(getIntent());
    if (initialUrl == null) {
      initialUrl = VeilGeckoUrlUtils.HOME_ASSET_URL;
    }
    createTab(VeilGeckoContainer.DEFAULT_ID, initialUrl, true);
    renderContainerStrip();
    updateExtensionBadge();
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    String url = extractIntentUrl(intent);
    if (url != null) {
      String cId =
          activeTab != null ? activeTab.containerId : VeilGeckoContainer.DEFAULT_ID;
      createTab(cId, url, true);
    }
  }

  @Override
  protected void onDestroy() {
    super.onDestroy();
    if (geckoView != null) {
      geckoView.releaseSession();
    }
    for (VeilGeckoTab tab : tabs) {
      tab.session.close();
    }
    tabs.clear();
  }

  private int dp(int v) {
    return Math.round(v * density);
  }

  private GradientDrawable roundedBg(int fill, int stroke, int radiusDp) {
    GradientDrawable gd = new GradientDrawable();
    gd.setColor(fill);
    gd.setCornerRadius(dp(radiusDp));
    if (stroke != 0) {
      gd.setStroke(dp(1), stroke);
    }
    return gd;
  }

  private void buildContentView() {
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(Color.WHITE);

    // 1. Top address bar
    topBar = new LinearLayout(this);
    topBar.setOrientation(LinearLayout.HORIZONTAL);
    topBar.setGravity(Gravity.CENTER_VERTICAL);
    topBar.setBackgroundColor(Color.WHITE);
    topBar.setPadding(dp(8), dp(6), dp(8), dp(6));

    // Container pill inside top bar
    LinearLayout containerChip = new LinearLayout(this);
    containerChip.setOrientation(LinearLayout.HORIZONTAL);
    containerChip.setGravity(Gravity.CENTER_VERTICAL);
    containerChip.setBackground(roundedBg(0xFFF3F4F6, 0xFFE5E7EB, 14));
    containerChip.setPadding(dp(8), dp(5), dp(8), dp(5));
    containerChip.setOnClickListener(v -> showContainerQuickMenu());

    containerDotView = new View(this);
    LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
    dotLp.rightMargin = dp(5);
    containerChip.addView(containerDotView, dotLp);

    containerPillLabel = new TextView(this);
    containerPillLabel.setText("默认");
    containerPillLabel.setTextSize(11);
    containerPillLabel.setTypeface(null, Typeface.BOLD);
    containerPillLabel.setTextColor(0xFF1F2937);
    containerPillLabel.setMaxWidth(dp(56));
    containerPillLabel.setSingleLine(true);
    containerPillLabel.setEllipsize(TextUtils.TruncateAt.END);
    containerChip.addView(containerPillLabel);

    LinearLayout.LayoutParams chipLp =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    chipLp.rightMargin = dp(6);
    topBar.addView(containerChip, chipLp);

    // URL pill box
    LinearLayout urlBox = new LinearLayout(this);
    urlBox.setOrientation(LinearLayout.HORIZONTAL);
    urlBox.setGravity(Gravity.CENTER_VERTICAL);
    urlBox.setBackground(roundedBg(0xFFF3F4F6, 0xFFE5E7EB, 18));
    urlBox.setPadding(dp(10), dp(2), dp(6), dp(2));

    lockView = new TextView(this);
    lockView.setText("🔒");
    lockView.setTextSize(12);
    lockView.setPadding(0, 0, dp(4), 0);
    urlBox.addView(lockView);

    urlInput = new EditText(this);
    urlInput.setHint("搜索或输入网址...");
    urlInput.setTextSize(13);
    urlInput.setTextColor(0xFF111827);
    urlInput.setHintTextColor(0xFF9CA3AF);
    urlInput.setBackground(null);
    urlInput.setSingleLine(true);
    urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
    urlInput.setSelectAllOnFocus(true);
    urlInput.setPadding(0, dp(6), dp(4), dp(6));
    urlInput.setOnEditorActionListener(
        (v, actionId, event) -> {
          if (actionId == EditorInfo.IME_ACTION_GO
              || (event != null
                  && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                  && event.getAction() == KeyEvent.ACTION_DOWN)) {
            navigateFromInput();
            return true;
          }
          return false;
        });
    urlBox.addView(
        urlInput,
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    reloadBtn = new TextView(this);
    reloadBtn.setText("↻");
    reloadBtn.setTextSize(16);
    reloadBtn.setTextColor(0xFF4B5563);
    reloadBtn.setPadding(dp(6), dp(4), dp(6), dp(4));
    reloadBtn.setOnClickListener(
        v -> {
          if (activeTab == null) return;
          if (activeTab.isLoading) {
            activeTab.session.stop();
          } else {
            activeTab.session.reload();
          }
        });
    urlBox.addView(reloadBtn);

    topBar.addView(
        urlBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    // Extension entry button
    extBadgeBtn = new TextView(this);
    extBadgeBtn.setText("🧩");
    extBadgeBtn.setTextSize(13);
    extBadgeBtn.setTypeface(null, Typeface.BOLD);
    extBadgeBtn.setTextColor(0xFF0F766E);
    extBadgeBtn.setBackground(roundedBg(0xFFECFDF5, 0xFFA7F3D0, 14));
    extBadgeBtn.setPadding(dp(9), dp(6), dp(9), dp(6));
    extBadgeBtn.setOnClickListener(v -> openExtensionsSheet());
    LinearLayout.LayoutParams extLp =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    extLp.leftMargin = dp(6);
    topBar.addView(extBadgeBtn, extLp);

    root.addView(
        topBar,
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    // Progress bar
    progressBar =
        new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
    progressBar.setMax(100);
    progressBar.setVisibility(View.GONE);
    root.addView(
        progressBar,
        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

    // 2. Center GeckoView + AMO banner + collapsed strip chip
    webContainer = new FrameLayout(this);
    webContainer.setBackgroundColor(0xFFF6F8FA);

    geckoView = new GeckoView(this);
    webContainer.addView(
        geckoView,
        new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

    // AMO install banner
    amoBanner = new LinearLayout(this);
    amoBanner.setOrientation(LinearLayout.HORIZONTAL);
    amoBanner.setGravity(Gravity.CENTER_VERTICAL);
    amoBanner.setBackground(roundedBg(0xFF065F46, 0xFF10B981, 14));
    amoBanner.setPadding(dp(12), dp(9), dp(10), dp(9));
    amoBanner.setVisibility(View.GONE);

    amoBannerText = new TextView(this);
    amoBannerText.setText("🧩 检测到 Firefox 扩展 · 一键安装到 Veil Gecko");
    amoBannerText.setTextSize(12);
    amoBannerText.setTextColor(Color.WHITE);
    amoBannerText.setTypeface(null, Typeface.BOLD);
    amoBanner.addView(
        amoBannerText,
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    TextView amoInstallBtn = new TextView(this);
    amoInstallBtn.setText("安装");
    amoInstallBtn.setTextSize(12);
    amoInstallBtn.setTypeface(null, Typeface.BOLD);
    amoInstallBtn.setTextColor(0xFF065F46);
    amoInstallBtn.setBackground(roundedBg(Color.WHITE, 0, 10));
    amoInstallBtn.setPadding(dp(12), dp(5), dp(12), dp(5));
    amoInstallBtn.setOnClickListener(
        v -> {
          if (currentAmoSlug != null) {
            extManager.installFromUrl(
                VeilGeckoUrlUtils.buildAmoLatestXpiUrl(currentAmoSlug),
                currentAmoSlug,
                true,
                null);
          }
        });
    amoBanner.addView(amoInstallBtn);

    FrameLayout.LayoutParams amoLp =
        new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    amoLp.gravity = Gravity.BOTTOM;
    amoLp.setMargins(dp(10), 0, dp(10), dp(10));
    webContainer.addView(amoBanner, amoLp);

    // Floating chip to re-expand collapsed container strip
    expandStripChip = new TextView(this);
    expandStripChip.setText("⌃ 容器");
    expandStripChip.setTextSize(11);
    expandStripChip.setTextColor(0xFF0F766E);
    expandStripChip.setTypeface(null, Typeface.BOLD);
    expandStripChip.setBackground(roundedBg(0xEEFFFFFF, 0xFFA7F3D0, 12));
    expandStripChip.setPadding(dp(10), dp(4), dp(10), dp(4));
    expandStripChip.setVisibility(View.GONE);
    expandStripChip.setOnClickListener(
        v -> {
          containerStripCollapsed = false;
          updateContainerStripVisibility();
        });
    FrameLayout.LayoutParams expLp =
        new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    expLp.gravity = Gravity.BOTTOM | Gravity.END;
    expLp.setMargins(0, 0, dp(10), dp(8));
    webContainer.addView(expandStripChip, expLp);

    root.addView(
        webContainer,
        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

    // 3. Collapsible 29dp Container Strip above bottom bar
    containerStrip = new LinearLayout(this);
    containerStrip.setOrientation(LinearLayout.HORIZONTAL);
    containerStrip.setGravity(Gravity.CENTER_VERTICAL);
    containerStrip.setBackgroundColor(0xFFF9FAFB);
    containerStrip.setPadding(dp(8), 0, dp(6), 0);

    HorizontalScrollView stripScroll = new HorizontalScrollView(this);
    stripScroll.setHorizontalScrollBarEnabled(false);
    containerPillsRow = new LinearLayout(this);
    containerPillsRow.setOrientation(LinearLayout.HORIZONTAL);
    containerPillsRow.setGravity(Gravity.CENTER_VERTICAL);
    stripScroll.addView(containerPillsRow);

    containerStrip.addView(
        stripScroll,
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

    TextView addContainerBtn = new TextView(this);
    addContainerBtn.setText("+");
    addContainerBtn.setTextSize(16);
    addContainerBtn.setTypeface(null, Typeface.BOLD);
    addContainerBtn.setTextColor(0xFF0F766E);
    addContainerBtn.setGravity(Gravity.CENTER);
    addContainerBtn.setPadding(dp(8), 0, dp(8), 0);
    addContainerBtn.setOnClickListener(v -> showCreateContainerDialog());
    containerStrip.addView(addContainerBtn);

    TextView collapseBtn = new TextView(this);
    collapseBtn.setText("⌄");
    collapseBtn.setTextSize(15);
    collapseBtn.setTextColor(0xFF6B7280);
    collapseBtn.setGravity(Gravity.CENTER);
    collapseBtn.setPadding(dp(6), 0, dp(6), 0);
    collapseBtn.setOnClickListener(
        v -> {
          containerStripCollapsed = true;
          updateContainerStripVisibility();
        });
    containerStrip.addView(collapseBtn);

    root.addView(
        containerStrip,
        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(29)));

    // Divider
    View divider = new View(this);
    divider.setBackgroundColor(0xFFE5E7EB);
    root.addView(
        divider,
        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

    // 4. Minimal bottom bar
    bottomBar = new LinearLayout(this);
    bottomBar.setOrientation(LinearLayout.HORIZONTAL);
    bottomBar.setGravity(Gravity.CENTER_VERTICAL);
    bottomBar.setBackgroundColor(Color.WHITE);
    bottomBar.setPadding(dp(4), dp(4), dp(4), dp(4));

    backBtn = makeBottomBtn("‹", v -> {
      if (activeTab != null && activeTab.canGoBack) activeTab.session.goBack();
    });
    forwardBtn = makeBottomBtn("›", v -> {
      if (activeTab != null && activeTab.canGoForward) activeTab.session.goForward();
    });
    TextView homeBtn = makeBottomBtn("⌂", v -> {
      if (activeTab != null) activeTab.session.loadUri(VeilGeckoUrlUtils.HOME_ASSET_URL);
    });
    tabsCountBtn = makeBottomBtn("[1]", v -> showTabSwitcherSheet());
    tabsCountBtn.setTextSize(13);
    tabsCountBtn.setTypeface(null, Typeface.BOLD);
    TextView menuBtn = makeBottomBtn("☰", v -> showMainMenu());
    menuBtn.setTextSize(17);

    bottomBar.addView(backBtn);
    bottomBar.addView(forwardBtn);
    bottomBar.addView(homeBtn);
    bottomBar.addView(tabsCountBtn);
    bottomBar.addView(menuBtn);

    root.addView(
        bottomBar,
        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));

    setContentView(root);
  }

  private TextView makeBottomBtn(String label, View.OnClickListener listener) {
    TextView tv = new TextView(this);
    tv.setText(label);
    tv.setTextSize(21);
    tv.setTextColor(0xFF1F2937);
    tv.setGravity(Gravity.CENTER);
    tv.setOnClickListener(listener);
    tv.setLayoutParams(
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
    return tv;
  }

  private void setupBackHandler() {
    getOnBackPressedDispatcher()
        .addCallback(
            this,
            new OnBackPressedCallback(true) {
              @Override
              public void handleOnBackPressed() {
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
    String raw = urlInput.getText().toString();
    String target = VeilGeckoUrlUtils.resolveInputToUrl(raw);
    hideKeyboard();
    urlInput.clearFocus();
    if (activeTab != null) {
      activeTab.session.loadUri(target);
    } else {
      createTab(VeilGeckoContainer.DEFAULT_ID, target, true);
    }
  }

  private void hideKeyboard() {
    InputMethodManager imm =
        (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
    if (imm != null && urlInput != null) {
      imm.hideSoftInputFromWindow(urlInput.getWindowToken(), 0);
    }
  }

  private VeilGeckoTab createTab(
      @NonNull String containerId, @Nullable String initialUrl, boolean select) {
    VeilGeckoContainer container = containerStore.findById(containerId);
    if (container == null) {
      container = containerStore.getDefault();
    }
    String tabId = "t" + (tabSeq++);
    GeckoSession session = buildConfiguredSession(container);
    VeilGeckoTab tab = new VeilGeckoTab(tabId, container.id, session, container.desktopMode);
    if (initialUrl != null && !initialUrl.isEmpty()) {
      tab.url = initialUrl;
    }
    attachSessionDelegates(tab);

    // Inform veil-proxy-router before opening session so tabs.onCreated binds cookieStoreId -> contextId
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
            .useTrackingProtection(true)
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
      createTab(VeilGeckoContainer.DEFAULT_ID, VeilGeckoUrlUtils.HOME_ASSET_URL, true);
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

    session.setProgressDelegate(
        new GeckoSession.ProgressDelegate() {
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
            if (tab == activeTab) updateNavigationUi();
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
          public void onSecurityChange(
              @NonNull GeckoSession s, @NonNull SecurityInformation securityInfo) {
            tab.isSecure = securityInfo.isSecure;
            if (tab == activeTab) updateNavigationUi();
          }
        });

    session.setNavigationDelegate(
        new GeckoSession.NavigationDelegate() {
          @Override
          public void onLocationChange(
              @NonNull GeckoSession s,
              @Nullable String url,
              @NonNull List<GeckoSession.PermissionDelegate.ContentPermission> perms,
              @NonNull Boolean hasUserGesture) {
            if (url != null) {
              tab.url = url;
            }
            if (tab == activeTab) updateNavigationUi();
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
              @NonNull GeckoSession s, @NonNull LoadRequest request) {
            String uri = request.uri;
            String lower = uri.toLowerCase(Locale.ROOT);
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
              Toast.makeText(
                      VeilGeckoActivity.this,
                      "无法打开外部链接: " + uri,
                      Toast.LENGTH_SHORT)
                  .show();
            }
            return GeckoResult.fromValue(AllowOrDeny.DENY);
          }

          @Override
          @Nullable
          public GeckoResult<GeckoSession> onNewSession(
              @NonNull GeckoSession s, @NonNull String uri) {
            VeilGeckoTab popupTab = createTab(tab.containerId, null, true);
            return GeckoResult.fromValue(popupTab.session);
          }
        });

    session.setContentDelegate(
        new GeckoSession.ContentDelegate() {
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
          public void onExternalResponse(
              @NonNull GeckoSession s, @NonNull WebResponse response) {
            enqueueSystemDownload(response);
          }
        });
  }

  private void setFullscreenState(boolean fullScreen) {
    isFullscreen = fullScreen;
    int vis = fullScreen ? View.GONE : View.VISIBLE;
    topBar.setVisibility(vis);
    bottomBar.setVisibility(vis);
    if (fullScreen) {
      containerStrip.setVisibility(View.GONE);
      expandStripChip.setVisibility(View.GONE);
    } else {
      updateContainerStripVisibility();
    }
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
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

  private void enqueueSystemDownload(@NonNull WebResponse response) {
    try {
      String url = response.uri;
      if (!url.startsWith("http://") && !url.startsWith("https://")) {
        return;
      }
      String contentDisposition = response.headers.get("Content-Disposition");
      if (contentDisposition == null) {
        contentDisposition = response.headers.get("content-disposition");
      }
      String mime = response.headers.get("Content-Type");
      if (mime == null) {
        mime = response.headers.get("content-type");
      }
      String filename = URLUtil.guessFileName(url, contentDisposition, mime);
      DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
      req.setNotificationVisibility(
          DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
      req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename);
      if (mime != null && !mime.isEmpty()) {
        req.setMimeType(mime);
      }
      DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
      if (dm != null) {
        dm.enqueue(req);
        Toast.makeText(this, "开始下载：" + filename, Toast.LENGTH_SHORT).show();
      }
    } catch (Exception e) {
      Toast.makeText(this, "下载失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
    }
  }

  private void updateNavigationUi() {
    if (activeTab == null) return;

    VeilGeckoContainer container = containerStore.findById(activeTab.containerId);
    if (container == null) container = containerStore.getDefault();

    GradientDrawable dotBg = new GradientDrawable();
    dotBg.setShape(GradientDrawable.OVAL);
    dotBg.setColor(container.color);
    containerDotView.setBackground(dotBg);
    containerPillLabel.setText(container.name);

    if (!urlInput.hasFocus()) {
      if (VeilGeckoUrlUtils.HOME_ASSET_URL.equals(activeTab.url)) {
        urlInput.setText("");
      } else {
        urlInput.setText(activeTab.url);
      }
    }

    if (activeTab.url != null && activeTab.url.startsWith("https://")) {
      lockView.setText(activeTab.isSecure ? "🔒" : "ⓘ");
    } else if (VeilGeckoUrlUtils.HOME_ASSET_URL.equals(activeTab.url)) {
      lockView.setText("🏠");
    } else {
      lockView.setText("ⓘ");
    }

    reloadBtn.setText(activeTab.isLoading ? "✕" : "↻");
    progressBar.setVisibility(
        activeTab.isLoading && activeTab.progress < 100 ? View.VISIBLE : View.GONE);
    progressBar.setProgress(activeTab.progress);

    backBtn.setAlpha(activeTab.canGoBack ? 1.0f : 0.3f);
    forwardBtn.setAlpha(activeTab.canGoForward ? 1.0f : 0.3f);
    tabsCountBtn.setText("[" + tabs.size() + "]");

    String slug = VeilGeckoUrlUtils.extractAmoSlug(activeTab.url);
    currentAmoSlug = slug;
    if (slug != null) {
      amoBannerText.setText("🧩 检测到扩展 " + slug + " · 一键安装到 Veil Gecko");
      amoBanner.setVisibility(View.VISIBLE);
    } else {
      amoBanner.setVisibility(View.GONE);
    }
  }

  private void updateExtensionBadge() {
    if (extBadgeBtn == null || extManager == null) return;
    int count = extManager.getEnabledCount();
    extBadgeBtn.setText(count > 0 ? ("🧩 " + count) : "🧩");
  }

  private void updateContainerStripVisibility() {
    if (isFullscreen) return;
    containerStrip.setVisibility(containerStripCollapsed ? View.GONE : View.VISIBLE);
    expandStripChip.setVisibility(containerStripCollapsed ? View.VISIBLE : View.GONE);
  }

  private void renderContainerStrip() {
    if (containerPillsRow == null) return;
    containerPillsRow.removeAllViews();
    String currentContainerId =
        activeTab != null ? activeTab.containerId : VeilGeckoContainer.DEFAULT_ID;

    for (VeilGeckoContainer c : containerStore.getAll()) {
      boolean isCurrent = c.id.equals(currentContainerId);
      LinearLayout pill = new LinearLayout(this);
      pill.setOrientation(LinearLayout.HORIZONTAL);
      pill.setGravity(Gravity.CENTER_VERTICAL);
      pill.setBackground(
          roundedBg(
              isCurrent ? 0xFFECFDF5 : Color.WHITE,
              isCurrent ? c.color : 0xFFE5E7EB,
              11));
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
      label.setTextSize(11);
      label.setTypeface(null, isCurrent ? Typeface.BOLD : Typeface.NORMAL);
      label.setTextColor(isCurrent ? 0xFF065F46 : 0xFF374151);
      pill.addView(label);

      pill.setOnClickListener(v -> switchToContainer(c));
      pill.setOnLongClickListener(
          v -> {
            showEditContainerDialog(c);
            return true;
          });

      LinearLayout.LayoutParams lp =
          new LinearLayout.LayoutParams(
              ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
      lp.rightMargin = dp(6);
      containerPillsRow.addView(pill, lp);
    }
  }

  private void switchToContainer(@NonNull VeilGeckoContainer container) {
    for (int i = tabs.size() - 1; i >= 0; i--) {
      if (tabs.get(i).containerId.equals(container.id)) {
        selectTab(tabs.get(i));
        return;
      }
    }
    createTab(container.id, VeilGeckoUrlUtils.HOME_ASSET_URL, true);
  }

  private void showCreateContainerDialog() {
    VeilGeckoContainerDialog.showCreateDialog(
        this,
        containerStore,
        new VeilGeckoContainerDialog.Callback() {
          @Override
          public void onContainerCreated(@NonNull VeilGeckoContainer container) {
            runtimeHolder.saveContainers();
            renderContainerStrip();
            createTab(container.id, VeilGeckoUrlUtils.HOME_ASSET_URL, true);
          }

          @Override
          public void onContainerUpdated(@NonNull VeilGeckoContainer container) {}

          @Override
          public void onClearContainerData(@NonNull VeilGeckoContainer container) {}

          @Override
          public void onDeleteContainer(@NonNull VeilGeckoContainer container) {}
        });
  }

  private void showEditContainerDialog(@NonNull VeilGeckoContainer container) {
    VeilGeckoContainerDialog.showEditDialog(
        this,
        container,
        new VeilGeckoContainerDialog.Callback() {
          @Override
          public void onContainerCreated(@NonNull VeilGeckoContainer c) {}

          @Override
          public void onContainerUpdated(@NonNull VeilGeckoContainer c) {
            containerStore.updateContainer(c);
            runtimeHolder.saveContainers();
            for (VeilGeckoTab tab : tabs) {
              if (tab.containerId.equals(c.id)) {
                tab.isDesktopMode = c.desktopMode;
                tab.session
                    .getSettings()
                    .setUserAgentMode(
                        c.desktopMode
                            ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                            : GeckoSessionSettings.USER_AGENT_MODE_MOBILE);
                tab.session
                    .getSettings()
                    .setViewportMode(
                        c.desktopMode
                            ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                            : GeckoSessionSettings.VIEWPORT_MODE_MOBILE);
              }
            }
            updateNavigationUi();
            renderContainerStrip();
            Toast.makeText(
                    VeilGeckoActivity.this,
                    "容器已更新：" + c.name + " (" + c.getMaskedProxyLabel() + ")",
                    Toast.LENGTH_SHORT)
                .show();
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
            for (VeilGeckoTab tab : toClose) {
              closeTab(tab);
            }
            runtime.getStorageController().clearDataForSessionContext(c.getContextId());
            containerStore.deleteContainer(c.id);
            runtimeHolder.saveContainers();
            renderContainerStrip();
            Toast.makeText(VeilGeckoActivity.this, "已删除容器: " + c.name, Toast.LENGTH_SHORT)
                .show();
          }
        });
  }

  private void clearContainerData(@NonNull VeilGeckoContainer c) {
    List<VeilGeckoTab> toClose = new ArrayList<>();
    for (VeilGeckoTab tab : tabs) {
      if (tab.containerId.equals(c.id)) toClose.add(tab);
    }
    for (VeilGeckoTab tab : toClose) {
      closeTab(tab);
    }
    runtime.getStorageController().clearDataForSessionContext(c.getContextId());
    Toast.makeText(this, "已清除容器「" + c.name + "」全部站点数据", Toast.LENGTH_SHORT).show();
  }

  private void showContainerQuickMenu() {
    List<VeilGeckoContainer> all = containerStore.getAll();
    String[] items = new String[all.size() + 1];
    for (int i = 0; i < all.size(); i++) {
      VeilGeckoContainer c = all.get(i);
      items[i] = c.name + "  (" + c.getMaskedProxyLabel() + ")";
    }
    items[all.size()] = "+ 新建隔离容器";

    new MaterialAlertDialogBuilder(this)
        .setTitle("切换或配置容器（长按底部胶囊可编辑）")
        .setItems(
            items,
            (d, which) -> {
              if (which == all.size()) {
                showCreateContainerDialog();
              } else {
                switchToContainer(all.get(which));
              }
            })
        .show();
  }

  private void openExtensionsSheet() {
    new VeilGeckoExtensionsSheet(
            this,
            extManager,
            new VeilGeckoExtensionsSheet.Actions() {
              @Override
              public void onPickLocalXpi() {
                xpiPickerLauncher.launch(new String[] {"*/*"});
              }

              @Override
              public void onOpenAmoStore() {
                String cId =
                    activeTab != null ? activeTab.containerId : VeilGeckoContainer.DEFAULT_ID;
                createTab(cId, "https://addons.mozilla.org/zh-CN/firefox/", true);
              }
            })
        .show();
  }

  private void showTabSwitcherSheet() {
    BottomSheetDialog dialog = new BottomSheetDialog(this);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(0xFFF6F8FA);

    LinearLayout header = new LinearLayout(this);
    header.setOrientation(LinearLayout.HORIZONTAL);
    header.setGravity(Gravity.CENTER_VERTICAL);
    header.setPadding(dp(16), dp(14), dp(16), dp(12));
    header.setBackgroundColor(Color.WHITE);

    TextView title = new TextView(this);
    title.setText("标签页 (" + tabs.size() + ")");
    title.setTextSize(16);
    title.setTypeface(null, Typeface.BOLD);
    title.setTextColor(0xFF111827);
    header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    TextView newTabBtn = new TextView(this);
    newTabBtn.setText("+ 新建标签");
    newTabBtn.setTextSize(13);
    newTabBtn.setTypeface(null, Typeface.BOLD);
    newTabBtn.setTextColor(Color.WHITE);
    newTabBtn.setBackground(roundedBg(0xFF0F766E, 0, 10));
    newTabBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
    newTabBtn.setOnClickListener(
        v -> {
          dialog.dismiss();
          String cId =
              activeTab != null ? activeTab.containerId : VeilGeckoContainer.DEFAULT_ID;
          createTab(cId, VeilGeckoUrlUtils.HOME_ASSET_URL, true);
        });
    header.addView(newTabBtn);
    root.addView(header);

    ScrollView scroll = new ScrollView(this);
    LinearLayout list = new LinearLayout(this);
    list.setOrientation(LinearLayout.VERTICAL);
    list.setPadding(dp(12), dp(10), dp(12), dp(20));

    for (VeilGeckoTab tab : new ArrayList<>(tabs)) {
      VeilGeckoContainer c = containerStore.findById(tab.containerId);
      if (c == null) c = containerStore.getDefault();
      boolean isCurrent = (tab == activeTab);

      LinearLayout card = new LinearLayout(this);
      card.setOrientation(LinearLayout.HORIZONTAL);
      card.setGravity(Gravity.CENTER_VERTICAL);
      card.setBackground(
          roundedBg(
              isCurrent ? 0xFFECFDF5 : Color.WHITE,
              isCurrent ? c.color : 0xFFE5E7EB,
              12));
      card.setPadding(dp(12), dp(10), dp(10), dp(10));

      TextView badge = new TextView(this);
      badge.setText(c.name);
      badge.setTextSize(10);
      badge.setTypeface(null, Typeface.BOLD);
      badge.setTextColor(Color.WHITE);
      badge.setBackground(roundedBg(c.color, 0, 8));
      badge.setPadding(dp(7), dp(3), dp(7), dp(3));
      LinearLayout.LayoutParams bLp =
          new LinearLayout.LayoutParams(
              ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
      bLp.rightMargin = dp(10);
      card.addView(badge, bLp);

      LinearLayout info = new LinearLayout(this);
      info.setOrientation(LinearLayout.VERTICAL);
      TextView tTitle = new TextView(this);
      tTitle.setText(tab.title != null && !tab.title.isEmpty() ? tab.title : "新标签页");
      tTitle.setTextSize(14);
      tTitle.setTypeface(null, Typeface.BOLD);
      tTitle.setTextColor(0xFF111827);
      tTitle.setMaxLines(1);
      tTitle.setEllipsize(TextUtils.TruncateAt.END);
      info.addView(tTitle);

      TextView tUrl = new TextView(this);
      tUrl.setText(
          VeilGeckoUrlUtils.HOME_ASSET_URL.equals(tab.url) ? "Veil Gecko 主页" : tab.url);
      tUrl.setTextSize(11);
      tUrl.setTextColor(0xFF6B7280);
      tUrl.setMaxLines(1);
      tUrl.setEllipsize(TextUtils.TruncateAt.END);
      info.addView(tUrl);

      card.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

      TextView closeBtn = new TextView(this);
      closeBtn.setText("✕");
      closeBtn.setTextSize(15);
      closeBtn.setTextColor(0xFF6B7280);
      closeBtn.setPadding(dp(10), dp(6), dp(6), dp(6));
      closeBtn.setOnClickListener(
          v -> {
            closeTab(tab);
            dialog.dismiss();
          });
      card.addView(closeBtn);

      card.setOnClickListener(
          v -> {
            selectTab(tab);
            dialog.dismiss();
          });

      LinearLayout.LayoutParams cLp =
          new LinearLayout.LayoutParams(
              ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
      cLp.bottomMargin = dp(8);
      list.addView(card, cLp);
    }

    scroll.addView(list);
    root.addView(
        scroll,
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (int) (getResources().getDisplayMetrics().heightPixels * 0.65f)));

    dialog.setContentView(root);
    BottomSheetBehavior<?> behavior = dialog.getBehavior();
    behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
    dialog.show();
  }

  private void showMainMenu() {
    boolean desktop = activeTab != null && activeTab.isDesktopMode;
    VeilGeckoContainer cur =
        activeTab != null ? containerStore.findById(activeTab.containerId) : null;
    if (cur == null) cur = containerStore.getDefault();
    final VeilGeckoContainer currentContainer = cur;

    String[] options =
        new String[] {
          "🧩 Firefox 扩展中心 (" + extManager.getEnabledCount() + ")",
          "📦 配置当前容器与代理 (" + currentContainer.name + " · " + currentContainer.getMaskedProxyLabel() + ")",
          "➕ 新建隔离容器",
          desktop ? "📱 切换回移动版网页" : "🖥 切换为桌面版网页",
          containerStripCollapsed ? "⌃ 展开底部容器条" : "⌄ 折叠底部容器条",
          "🧹 清除当前容器数据 (" + currentContainer.name + ")",
          "ℹ️ 关于 Veil Gecko v0.2.0-alpha.1"
        };

    new MaterialAlertDialogBuilder(this)
        .setTitle("Veil Gecko 菜单")
        .setItems(
            options,
            (d, which) -> {
              switch (which) {
                case 0:
                  openExtensionsSheet();
                  break;
                case 1:
                  showEditContainerDialog(currentContainer);
                  break;
                case 2:
                  showCreateContainerDialog();
                  break;
                case 3:
                  if (activeTab != null) {
                    activeTab.isDesktopMode = !activeTab.isDesktopMode;
                    activeTab.session
                        .getSettings()
                        .setUserAgentMode(
                            activeTab.isDesktopMode
                                ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                                : GeckoSessionSettings.USER_AGENT_MODE_MOBILE);
                    activeTab.session
                        .getSettings()
                        .setViewportMode(
                            activeTab.isDesktopMode
                                ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                                : GeckoSessionSettings.VIEWPORT_MODE_MOBILE);
                    activeTab.session.reload();
                  }
                  break;
                case 4:
                  containerStripCollapsed = !containerStripCollapsed;
                  updateContainerStripVisibility();
                  break;
                case 5:
                  clearContainerData(currentContainer);
                  break;
                case 6:
                  new MaterialAlertDialogBuilder(this)
                      .setTitle("Veil Gecko v0.2.0-alpha.1")
                      .setMessage(
                          "包名：com.ziro.veil.gecko\n"
                              + "内核：Mozilla GeckoView 161 (arm64-v8a)\n"
                              + "特性：原生多容器 contextId 隔离 · 每容器独立代理并行 · 官方 WebExtensionController 扩展中心")
                      .setPositiveButton("确定", null)
                      .show();
                  break;
              }
            })
        .show();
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
