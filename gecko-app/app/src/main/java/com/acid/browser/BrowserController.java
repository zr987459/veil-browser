package com.acid.browser;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.GeolocationPermissions;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebHistoryItem;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.webkit.ScriptHandler;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.acid.browser.download.DownloadCoordinator;
import com.ziro.veil.gecko.VeilGeckoExtensionManager;
import com.ziro.veil.gecko.VeilGeckoPromptHelper;
import com.ziro.veil.gecko.VeilGeckoRuntime;
import com.ziro.veil.gecko.VeilGeckoUrlUtils;

import org.json.JSONObject;
import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.BasicSelectionActionDelegate;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebResponse;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Core controller managing Tab sessions, WebView lifecycle, Mobile/Desktop identity,
 * DeepLink hijack blocking, and coordinating with {@link UserscriptManager},
 * {@link WebAutomationDriver}, and {@link DownloadCoordinator}.
 */
public class BrowserController implements WebAutomationDriver.AutomationHost {
    private static final String TAG = "AcidBrowserCtrl";

    public static final String HOME_URL = "file:///android_asset/homepage/index.html";

    public static final String UA_MOBILE =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    public static final String UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    /**
     * Ceiling on how many tabs a web page may open through {@code window.open()} /
     * {@code target="_blank"}.
     *
     * <p>{@code setJavaScriptCanOpenWindowsAutomatically(true)} lets a script call
     * {@code window.open()} without a user gesture, and every tab is a full WebView with its own
     * Chromium render context. A page running {@code while(1) window.open()} therefore exhausts
     * the heap within seconds. Capping the total keeps the browser usable while leaving normal
     * OAuth popups and {@code target="_blank"} links untouched.
     */
    public static final int MAX_TABS = 24;

    public interface RuntimePermissionCallback {
        void onResult(boolean granted);
    }

    public static final class SitePermissionPrompt {
        public final String requestId;
        public final String origin;
        public final String containerId;
        public final List<String> permTypes;
        public final Runnable onAllowOnce;
        public final Runnable onAlwaysAllow;
        public final Runnable onDeny;

        public SitePermissionPrompt(
            String requestId,
            String origin,
            String containerId,
            List<String> permTypes,
            Runnable onAllowOnce,
            Runnable onAlwaysAllow,
            Runnable onDeny
        ) {
            this.requestId = requestId;
            this.origin = origin;
            this.containerId = containerId;
            this.permTypes = permTypes;
            this.onAllowOnce = onAllowOnce;
            this.onAlwaysAllow = onAlwaysAllow;
            this.onDeny = onDeny;
        }
    }

    public interface BrowserStateListener {
        void onUrlChanged(String url, String title);
        void onVisitHistoryUpdated(String url, String title, String containerId);
        void onProgressChanged(int progress, boolean isLoading);
        void onModeChanged(boolean isDesktopMode, int controlMode, boolean somEnabled);
        void onDeepLinkBlocked(String blockedUri, int totalBlocked);
        void onAppLaunchConfirmRequested(String url, String appName, Intent launchIntent);
        void onTabsChanged(int tabCount, int activeTabId);
        void onDownloadRequested(String url, String fileName, String userAgent, String contentDisposition, String mimeType, long contentLength);
        void onUserscriptInstallRequested(String url, String fileName);
        void onSettingsReloaded();
        void onShowCustomView(View view, WebChromeClient.CustomViewCallback callback);
        void onHideCustomView();
        /** 网页(input type=file)请求选文件：宿主 Activity 负责 startActivityForResult。 */
        void onFileChooserRequested(Intent intent, int requestCode);
        void onActiveContainerChanged(VeilContainerManager.Container container);
        void onSitePermissionPromptRequested(SitePermissionPrompt prompt);
        void onSitePermissionPromptCanceled(String requestId);
        void onRuntimePermissionsRequested(String[] permissions, RuntimePermissionCallback callback);
    }

    public static class TabSession {
        public final int id;
        public final WebView webView;
        public final String containerId;
        public volatile String title = "New Tab";
        public volatile String url = HOME_URL;
        public volatile int progress = 0;
        public volatile boolean isLoading = false;
        public volatile String lastHistoryUrl = "";
        public volatile String lastHistoryTitle = "";
        public volatile boolean isDesktopMode = false;
        public volatile boolean pendingLazyLoad = false;
        public volatile boolean proxyFrozen = false;
        public volatile int zoomPercent = 100;
        public volatile long lastActiveAt = 0L;
        public VeilPinchZoom pinchZoom = null;
        public ScriptHandler veilScriptHandler = null;
        public String lastAppliedVeilKey = "";
        public volatile String activeGoogleAuthMode = "";
        public volatile int googleAuthReloadGuard = 0;
        public volatile String googleAuthLastRedirectUrl = "";
        public Bitmap snapshot = null;
        public volatile GeckoSession geckoSession = null;
        public volatile boolean usingGecko = false;
        public volatile boolean geckoSessionOpen = false;
        public volatile boolean geckoCanGoBack = false;
        public volatile boolean geckoCanGoForward = false;
        public volatile boolean geckoIsSecure = false;
        public volatile boolean geckoNeedsRevive = false;
        public volatile boolean geckoFirstPaintDone = false;
        public volatile boolean geckoReviving = false;
        public volatile GeckoSession.SessionState geckoSessionState = null;
        public final List<Runnable> pendingPermissionCancels = new ArrayList<Runnable>();

        public boolean isGoogleAuthCompatActive() {
            String m = activeGoogleAuthMode;
            return m != null && !m.isEmpty();
        }

        public TabSession(int id, WebView webView) {
            this(id, webView, VeilContainerManager.DEFAULT_CONTAINER_ID);
        }

        public TabSession(int id, WebView webView, String containerId) {
            this.id = id;
            this.webView = webView;
            this.containerId = VeilContainerManager.normalizeContainerId(containerId);
        }
    }

    private final Context mContext;
    private final FrameLayout mWebViewContainer;
    private final AgentOverlayView mOverlayView;
    private final BrowserStateListener mListener;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    private final UserscriptManager mUserscriptManager;
    private final VeilExtensionManager mExtensionManager;
    private final VeilExtensionRuntime mExtensionRuntime;
    private final SkillManager mSkillManager;
    private final WebAutomationDriver mAutomationDriver;
    private final DownloadCoordinator mDownloadCoordinator;
    private final AgentUploadManager mUploadManager = new AgentUploadManager();

    private final List<TabSession> mTabs = new CopyOnWriteArrayList<TabSession>();
    private final List<Integer> mTabHistory = new CopyOnWriteArrayList<Integer>();
    private final Map<String, Integer> mContainerPinnedTabIds = new ConcurrentHashMap<String, Integer>();
    private final Map<String, PinnedTabTarget> mContainerPinnedTargets =
        new ConcurrentHashMap<String, PinnedTabTarget>();
    private int mNextTabId = 1;
    private volatile TabSession mActiveTab = null;
    private volatile int mAgentBoundTabId = -1;
    /**
     * True when the agent had a target tab but it disappeared (the user closed it).
     *
     * <p>{@code mAgentBoundTabId == -1} alone is ambiguous: it means both "no task running"
     * and "task running, but its tab is gone". Only the latter must stop {@link #getTargetTab()}
     * from silently falling back to {@link #mActiveTab} — otherwise closing a tab while the
     * agent runs would hand the agent the page the user is currently reading.
     */
    private volatile boolean mAgentTargetLost = false;
    private boolean mOverviewShowing = false;
    private final AtomicInteger mExternalAiActiveCount = new AtomicInteger(0);
    private final ConcurrentHashMap<Integer, AtomicInteger> mExternalAiTabCounts = new ConcurrentHashMap<Integer, AtomicInteger>();
    public static final long AI_CLICK_SELECTION_SUPPRESS_WINDOW_MS = 1200L;
    private volatile long mLastAiClickTimestampMs = 0L;
    private GeckoSession.SelectionActionDelegate mGeckoSelectionActionDelegate = null;

    private boolean mIsDesktopMode = false;
    private boolean mIncognitoMode = false;
    private boolean mSomEnabled = false;
    private boolean mDarkMode = false;
    private String mTakeoverReason = "";
    private boolean mHumanUiInputFocused = false;
    private int mBlockedDeepLinks = 0;
    private String mLastBlockedDeepLink = "";
    private String mLastAskedAppLaunchUrl = "";
    private long mLastAskedAppLaunchTimeMs = 0L;
    private volatile int mTriggeredDownloads = 0;
    private volatile String mLastTriggeredDownloadInfo = "";
    private View mCustomView = null;
    private WebChromeClient.CustomViewCallback mCustomViewCallback = null;
    private WindowPixelCopyCapturer mWindowPixelCopyCapturer = null;

    /** 文件选择器请求码：宿主 Activity 用它把结果路由回 onFileChooserResult。 */
    public static final int REQUEST_CODE_FILE_CHOOSER = 0x4643;
    /** WebView 的未决文件选择回调：同一时刻只能有一个，旧的必须收到 null 否则页面永久挂起。 */
    private ValueCallback<Uri[]> mFileChooserCallback = null;
    private VeilGeckoPromptHelper.FileCallback mGeckoFileCallback = null;
    private boolean mFileChooserAllowMultiple = false;
    private int mFileChooserTabId = -1;
    private GeckoView mGeckoView = null;
    private VeilPinchZoom mGeckoPinchZoom = null;
    private VeilGeckoRuntime mGeckoRuntime = null;
    private VeilGeckoExtensionManager mGeckoExtManager = null;
    private VeilGeckoPromptHelper mGeckoPromptHelper = null;
    public static final long TAB_AUTOMATED_WINDOW_MS = 30_000L;
    private final ConcurrentHashMap<Integer, Long> mAutomatedTabTimestamps =
        new ConcurrentHashMap<Integer, Long>();
    private volatile boolean mGeckoFullscreen = false;
    private volatile boolean mPausedWhileGeckoVisible = false;
    private volatile boolean mInBackground = false;
    private BrowserDataStore mDataStore = null;
    private VeilContainerManager mContainerManager = null;
    private VeilProxyManager mProxyManager = null;
    private VeilCookieManager mVeilCookieManager = null;
    private VeilKeepAliveManager mKeepAliveManager = null;
    private VeilProxySubscriptionManager mSubscriptionManager = null;
    private VeilMihomoEngine mMihomoEngine = null;
    private VeilNodeProbeManager mNodeProbeManager = null;
    private VeilSitePrivacyManager mSitePrivacyManager = null;
    private final Map<PermissionRequest, PendingPermissionState> mPendingWebPermissions =
        new java.util.IdentityHashMap<PermissionRequest, PendingPermissionState>();
    private PendingPermissionState mActiveGeoPromptState = null;

    private static final class PendingPermissionState {
        final String requestId = java.util.UUID.randomUUID().toString();
        volatile boolean canceled = false;
    }
    private VeilContainerEnv.Profile mContainerEnv = VeilContainerEnv.NATIVE;
    private boolean mApplyingHotReload = false;
    private static final long TAB_SESSION_SAVE_DEBOUNCE_MS = 350L;
    private volatile boolean mSuppressTabSessionPersistence = false;
    private long mLastTouchMs = 0L;
    private final Runnable mPersistTabSessionRunnable = new Runnable() {
        @Override
        public void run() {
            persistTabSessionNow();
        }
    };
    private final AcidSettings.KeyObserver<Boolean> mRestoreTabsObserver = new AcidSettings.KeyObserver<Boolean>() {
        @Override
        public void onSettingChanged(Boolean newValue) {
            if (Boolean.TRUE.equals(newValue)) {
                persistTabSessionNow();
            } else {
                mMainHandler.removeCallbacks(mPersistTabSessionRunnable);
                if (mDataStore != null) {
                    mDataStore.clearTabSession();
                }
            }
        }
    };
    /**
     * Minimum spacing between cookie flushes triggered by page loads.
     *
     * <p>{@code CookieManager.flush()} writes the whole cookie jar synchronously and is called
     * on the UI thread from {@code onPageFinished}. Flushing on every single page load stalls
     * the main thread on the storage write for no benefit, so page loads coalesce onto one
     * flush per window; {@link #flushCookies()} is also called from {@code onPause} and at
     * teardown so a process death cannot lose cookies that were never flushed.
     */
    public static final long COOKIE_FLUSH_THROTTLE_MS = 5000L;
    private long mLastCookieFlushMs = 0L;

    public void setDataStore(BrowserDataStore dataStore) {
        if (mDataStore != null && mDataStore != dataStore) {
            mDataStore.unobserve(AcidSettings.RESTORE_TABS_ON_STARTUP, mRestoreTabsObserver);
        }
        mDataStore = dataStore;
        if (mDownloadCoordinator != null) {
            mDownloadCoordinator.setDataStore(dataStore);
        }
        bindDataStoreSideEffects(dataStore);
    }

    private void bindDataStoreSideEffects(BrowserDataStore dataStore) {
        if (dataStore == null) return;
        dataStore.observe(AcidSettings.RESTORE_TABS_ON_STARTUP, mRestoreTabsObserver);
        dataStore.setOnBookmarksMutatedListener(new Runnable() {
            @Override
            public void run() {
                pushBookmarksToActiveHomeTabs();
            }
        });
        if (Build.VERSION.SDK_INT >= 19) {
            try {
                WebView.setWebContentsDebuggingEnabled(dataStore.isWebDebuggingEnabled());
            } catch (Exception e) {
                Log.w(TAG, "Failed to set web contents debugging", e);
            }
        }
        loadPersistedPinnedTargets();
        rebindPinnedTabsFromPersistedTargets();
    }

    public BrowserController(
        Context context,
        FrameLayout webViewContainer,
        AgentOverlayView overlayView,
        BrowserStateListener listener
    ) {
        this(context, webViewContainer, overlayView, listener, null, false);
    }

    public BrowserController(
        Context context,
        FrameLayout webViewContainer,
        AgentOverlayView overlayView,
        BrowserStateListener listener,
        boolean isDarkMode
    ) {
        this(context, webViewContainer, overlayView, listener, null, isDarkMode);
    }

    public BrowserController(
        Context context,
        FrameLayout webViewContainer,
        AgentOverlayView overlayView,
        BrowserStateListener listener,
        BrowserDataStore dataStore,
        boolean isDarkMode
    ) {
        mContext = context;
        mWebViewContainer = webViewContainer;
        mOverlayView = overlayView;
        mListener = listener;
        mDarkMode = isDarkMode;
        mDataStore = dataStore;

        mUserscriptManager = new UserscriptManager(context);
        mUserscriptManager.setHost(new UserscriptHostBridge(this, mUserscriptManager, mMainHandler, context));
        mContainerManager = new VeilContainerManager(context);
        mContainerManager.setOnContainersMutatedListener(new VeilContainerManager.OnContainersMutatedListener() {
            @Override
            public void onContainersMutated() {
                syncGeckoProxyRoutesAsync(null);
            }
        });
        mSubscriptionManager = new VeilProxySubscriptionManager(context);
        mMihomoEngine = new VeilMihomoEngine(context);
        mNodeProbeManager = new VeilNodeProbeManager(mSubscriptionManager, mMihomoEngine);
        mProxyManager = new VeilProxyManager(context, new Runnable() {
            @Override
            public void run() {
                notifyActiveContainerChanged();
            }
        });
        mProxyManager.setSubscriptionRuntime(mSubscriptionManager, mMihomoEngine);
        mUserscriptManager.setProxyPortProvider(new UserscriptHttpHandler.ProxyPortProvider() {
            @Override
            public int getActiveLocalProxyPort() {
                return getLiveLocalProxyPort();
            }
        });
        mExtensionManager = new VeilExtensionManager(context);
        mExtensionManager.setProxyManager(mProxyManager);
        mExtensionRuntime = new VeilExtensionRuntime(context, mExtensionManager);
        mExtensionRuntime.setBrowserHost(new VeilExtensionRuntime.BrowserHost() {
            @Override
            public VeilExtensionRuntime.TabSnapshot getActiveTabSnapshot() {
                TabSession active = mActiveTab;
                if (active == null) return null;
                return new VeilExtensionRuntime.TabSnapshot(active.id, active.url, active.title, active.containerId);
            }

            @Override
            public void openTabInContainer(String url, String containerId) {
                openNewTabInContainer(url, containerId, true);
            }

            @Override
            public void navigateActiveTab(String url) {
                loadUrl(url, true);
            }

            @Override
            public WebView getActiveWebView() {
                TabSession active = mActiveTab;
                return active != null ? active.webView : null;
            }
        });
        mVeilCookieManager = new VeilCookieManager(context);
        mSitePrivacyManager = new VeilSitePrivacyManager(context);
        mKeepAliveManager = new VeilKeepAliveManager(context, mContainerManager, mProxyManager);
        mKeepAliveManager.setSubscriptionRuntime(mSubscriptionManager, mMihomoEngine);
        VeilContainerManager.Container defContainer = mContainerManager.getDefaultContainer();
        mContainerEnv = defContainer != null ? defContainer.profile : VeilContainerEnv.createAuto();
        mIsDesktopMode = mContainerEnv.desktop;
        mUserscriptManager.setStealthHideBridge(mContainerEnv.isIsolated());
        mSkillManager = new SkillManager(context, getWorkspaceDir());
        if (mDataStore != null) {
            mDataStore.setWorkspaceDir(getWorkspaceDir());
        }
        AdBlockManager.init(context, getWorkspaceDir(), mDataStore);
        mAutomationDriver = new WebAutomationDriver(context, this);
        mDownloadCoordinator = new DownloadCoordinator(context, mDataStore);
        bindDataStoreSideEffects(mDataStore);

        if (mOverlayView != null) {
            mOverlayView.setTabStateProvider(new AgentOverlayView.TabStateProvider() {
                @Override
                public boolean isAgentDrivingCurrentTab() {
                    return BrowserController.this.isAgentDrivingCurrentTab();
                }

                @Override
                public boolean isOverviewShowing() {
                    return BrowserController.this.isOverviewShowing();
                }
            });
        }

        if (mDataStore != null && Build.VERSION.SDK_INT >= 19) {
            try {
                WebView.setWebContentsDebuggingEnabled(mDataStore.isWebDebuggingEnabled());
            } catch (Exception e) {
                Log.w(TAG, "Failed to set web contents debugging", e);
            }
        }

        initGeckoEngine();
        initInitialTabs();
        rebindPinnedTabsFromPersistedTargets();
    }

    private void initGeckoEngine() {
        try {
            mGeckoRuntime = VeilGeckoRuntime.getInstance(mContext);
            if (mProxyManager != null) {
                mProxyManager.setGeckoBypassMode(true);
            }
            if (mKeepAliveManager != null) {
                mKeepAliveManager.setGeckoRuntime(mGeckoRuntime);
            }
            mGeckoRuntime.applyPreferredColorScheme(mDarkMode);
            if (mSitePrivacyManager != null) {
                mGeckoRuntime.applyPrivacySettings(
                    mSitePrivacyManager.isAntiTrackingEnabled(),
                    mSitePrivacyManager.isBlockThirdPartyCookies()
                );
                mGeckoRuntime.setGpcEnabled(mSitePrivacyManager.isGpcEnabled());
            }
            if (mDataStore != null) {
                mGeckoRuntime.setFontSizeFactor(
                    AcidSettings.WEB_TEXT_ZOOM.sanitize(Integer.valueOf(mDataStore.getWebTextZoom())).intValue() / 100f
                );
            }
            mGeckoRuntime.ensureRouterInstalled(null);
            mGeckoRuntime.syncProxyRoutesAsync(mContainerManager, mSubscriptionManager, mMihomoEngine, null);
            if (mWebViewContainer != null) {
                mGeckoView = new GeckoView(mContext);
                mGeckoView.setVisibility(View.GONE);
                mWebViewContainer.addView(mGeckoView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                ));
                mGeckoPinchZoom = VeilPinchZoom.attachToGeckoView(
                    mGeckoView,
                    null,
                    new VeilPinchZoom.Store() {
                        @Override
                        public int get(String url) {
                            return getPageZoomPercentForTab(mActiveTab, url);
                        }

                        @Override
                        public void set(String url, int pct) {
                            setPageZoomPercentForTab(mActiveTab, url, pct);
                        }

                        @Override
                        public boolean isDesktop(String url) {
                            TabSession active = mActiveTab;
                            return active != null && active.isDesktopMode && DesktopViewportManager.isEligibleUrl(url);
                        }
                    },
                    new VeilPinchZoom.UrlProvider() {
                        @Override
                        public String getCurrentUrl() {
                            TabSession active = mActiveTab;
                            if (active == null || !active.usingGecko) return "";
                            return active.url != null ? active.url : "";
                        }
                    },
                    new VeilPinchZoom.GeckoZoomApplier() {
                        @Override
                        public void applyViewportSpec(
                            String url,
                            VeilPinchZoom.ViewportSpec spec,
                            boolean desktopMode,
                            boolean committed
                        ) {
                            if (mGeckoRuntime != null && spec != null && VeilPinchZoom.isEligibleZoomUrl(url)) {
                                mGeckoRuntime.applyPageReflowZoom(url, spec, !committed);
                            }
                        }
                    }
                );
            }
            if (mContext instanceof Activity) {
                final Activity act = (Activity) mContext;
                mGeckoPromptHelper = new VeilGeckoPromptHelper(
                    act,
                    new VeilGeckoPromptHelper.FilePickerLauncher() {
                        @Override
                        public void launchFilePicker(
                            String[] mimeTypes,
                            boolean allowMultiple,
                            VeilGeckoPromptHelper.FileCallback callback
                        ) {
                            if (callback == null) return;
                            cancelPendingFileChooser("gecko-superseded");
                            mGeckoFileCallback = callback;
                            mFileChooserAllowMultiple = allowMultiple;
                            mFileChooserTabId = mActiveTab != null ? mActiveTab.id : -1;
                            Intent intent = buildGeckoFilePickerIntent(mimeTypes, allowMultiple);
                            emitLog("[FILE_CHOOSER] GeckoView 网页请求选择文件 -> 打开系统文件选择器");
                            if (mListener != null) {
                                try {
                                    mListener.onFileChooserRequested(intent, REQUEST_CODE_FILE_CHOOSER);
                                } catch (Exception e) {
                                    Log.w(TAG, "Failed to launch GeckoView file chooser", e);
                                    cancelPendingFileChooser("launch-failed");
                                }
                            } else {
                                cancelPendingFileChooser("no-listener");
                            }
                        }
                    }
                );
                mGeckoPromptHelper.setAutoPromptPolicy(new VeilGeckoPromptHelper.AutoPromptPolicy() {
                    @Override
                    public boolean shouldAutoHandle(
                        @androidx.annotation.NonNull GeckoSession session,
                        @androidx.annotation.NonNull String promptType
                    ) {
                        return shouldAutoHandleGeckoPrompt(session);
                    }
                });
                mGeckoExtManager = new VeilGeckoExtensionManager(
                    act,
                    mGeckoRuntime.getRuntime(),
                    new VeilGeckoExtensionManager.TabOpener() {
                        @Override
                        public GeckoSession openExtensionTab(String url, String cookieStoreId, boolean active) {
                            String cid = resolveContainerIdFromExtensionStoreId(cookieStoreId);
                            return createExtensionGeckoTab(url, cid, active);
                        }
                    }
                );
                mGeckoExtManager.setPromptHelper(mGeckoPromptHelper);
                mGeckoExtManager.setDarkModeProvider(new VeilGeckoExtensionManager.DarkModeProvider() {
                    @Override
                    public boolean isDarkMode() {
                        return mDarkMode;
                    }
                });
                mGeckoExtManager.setContextIdProvider(new VeilGeckoExtensionManager.ContextIdProvider() {
                    @Override
                    public String getActiveContextId() {
                        TabSession active = mActiveTab;
                        return VeilGeckoRuntime.contextIdForContainer(
                            active != null ? active.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID
                        );
                    }

                    @Override
                    public boolean isIncognitoMode() {
                        return mIncognitoMode;
                    }
                });
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to initialize GeckoView engine", t);
        }
    }

    private String resolveContainerIdFromExtensionStoreId(String cookieStoreId) {
        if (cookieStoreId != null && cookieStoreId.startsWith("veil_")) {
            String raw = cookieStoreId.substring("veil_".length());
            if ("default".equals(raw)) return VeilContainerManager.DEFAULT_CONTAINER_ID;
            if (mContainerManager != null && mContainerManager.hasContainer(raw)) return raw;
        }
        return mActiveTab != null ? mActiveTab.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;
    }

    private GeckoSession createExtensionGeckoTab(String url, String containerId, boolean active) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        VeilContainerManager.Container container = mContainerManager != null
            ? mContainerManager.resolveContainer(cid)
            : null;
        boolean desktop = (container != null && container.profile != null && container.profile.desktop) || mIsDesktopMode;
        final TabSession tab = allocateTab(url != null ? url : "", url != null ? url : "Extension", desktop, false, cid);
        tab.usingGecko = true;
        final String targetUrl = url;
        openGeckoTabSession(tab, new Runnable() {
            @Override
            public void run() {
                if (targetUrl != null && !targetUrl.isEmpty() && tab.geckoSession != null) {
                    tab.geckoSession.loadUri(targetUrl);
                }
            }
        });
        if (active || mActiveTab == null) {
            switchToTabInternal(tab.id, null);
        } else if (mListener != null) {
            mListener.onTabsChanged(mTabs.size(), mActiveTab != null ? mActiveTab.id : -1);
        }
        schedulePersistTabSession();
        return tab.geckoSession;
    }

    private void initInitialTabs() {
        if (mDataStore != null && mDataStore.isRestoreTabsOnStartup()) {
            TabSessionRepository.SavedTabSession session = mDataStore.loadTabSession();
            if (session != null && !session.tabs.isEmpty()) {
                List<TabSession> restoredTabs = new ArrayList<TabSession>(session.tabs.size());
                mSuppressTabSessionPersistence = true;
                try {
                    for (TabSessionRepository.SavedTabEntry entry : session.tabs) {
                        String title = !entry.title.isEmpty() ? entry.title : entry.url;
                        String cid = mContainerManager.hasContainer(entry.containerId)
                            ? entry.containerId
                            : VeilContainerManager.DEFAULT_CONTAINER_ID;
                        restoredTabs.add(allocateTab(entry.url, title, entry.isDesktopMode, true, cid));
                    }
                    TabSession activeTarget = restoredTabs.get(session.activeIndex);
                    mIsDesktopMode = activeTarget.isDesktopMode;
                    switchToTab(activeTarget.id);
                } finally {
                    mSuppressTabSessionPersistence = false;
                }
                persistTabSessionNow();
                return;
            }
        } else if (mDataStore != null) {
            mDataStore.clearTabSession();
        }
        createNewTab(getHomeUrl(), true);
    }

    public Context getContext() {
        return mContext;
    }

    @Override
    public UserscriptManager getUserscriptManager() {
        return mUserscriptManager;
    }

    public WebAutomationDriver getAutomationDriver() {
        return mAutomationDriver;
    }

    public DownloadCoordinator getDownloadCoordinator() {
        return mDownloadCoordinator;
    }

    public File getWorkspaceDir() {
        return mUserscriptManager.getWorkspaceDir();
    }

    public AgentUploadManager getUploadManager() {
        return mUploadManager;
    }

    @Override
    public AgentOverlayView getOverlayView() {
        return mOverlayView;
    }

    @Override
    public void emitLog(final String msg) {
        Log.i(TAG, msg);
    }

    public VeilContainerManager getContainerManager() {
        return mContainerManager;
    }

    public VeilProxyManager getProxyManager() {
        return mProxyManager;
    }

    public VeilCookieManager getVeilCookieManager() {
        return mVeilCookieManager;
    }

    public VeilKeepAliveManager getKeepAliveManager() {
        return mKeepAliveManager;
    }

    public VeilProxySubscriptionManager getSubscriptionManager() {
        return mSubscriptionManager;
    }

    public VeilMihomoEngine getMihomoEngine() {
        return mMihomoEngine;
    }

    public VeilExtensionManager getExtensionManager() {
        return mExtensionManager;
    }

    public VeilExtensionRuntime getExtensionRuntime() {
        return mExtensionRuntime;
    }

    public VeilNodeProbeManager getNodeProbeManager() {
        return mNodeProbeManager;
    }

    public VeilGeckoRuntime getGeckoRuntime() {
        return mGeckoRuntime;
    }

    public VeilGeckoExtensionManager getGeckoExtensionManager() {
        return mGeckoExtManager;
    }

    public GeckoView getGeckoView() {
        return mGeckoView;
    }

    public int getLiveLocalProxyPort() {
        VeilContainerManager.Container activeC = getActiveContainer();
        String activeCid = activeC != null ? activeC.id : null;
        if (mGeckoRuntime != null) {
            int p = mGeckoRuntime.getAnyResolvedLocalMixedPort(activeCid);
            if (p > 0) return p;
        }
        if (mMihomoEngine != null) {
            if (mMihomoEngine.isMultiContainerRunning()) {
                java.util.Map<String, Integer> ports = mMihomoEngine.getMultiContainerPorts();
                if (activeCid != null) {
                    Integer p = ports.get(activeCid);
                    if (p != null && p > 0) return p;
                }
                for (Integer p : ports.values()) {
                    if (p != null && p > 0) return p;
                }
            }
            if (mMihomoEngine.isActiveRunning() && mMihomoEngine.getActivePort() > 0) {
                return mMihomoEngine.getActivePort();
            }
        }
        return (mProxyManager != null && !mProxyManager.isDirect()) ? mProxyManager.getActiveLocalPort() : 0;
    }

    public void syncGeckoProxyRoutesAsync() {
        syncGeckoProxyRoutesAsync(null);
    }

    public void syncGeckoProxyRoutesAsync(final Runnable onSynced) {
        if (mGeckoRuntime != null) {
            mGeckoRuntime.syncProxyRoutesAsync(mContainerManager, mSubscriptionManager, mMihomoEngine, new Runnable() {
                @Override
                public void run() {
                    if (mProxyManager != null && mProxyManager.isGeckoBypassMode()) {
                        VeilContainerManager.Container activeC = getActiveContainer();
                        int port = activeC != null ? mGeckoRuntime.getResolvedLocalMixedPort(activeC.id) : 0;
                        mProxyManager.syncMetadataForGeckoContainer(activeC, mTabs, port);
                    }
                    if (onSynced != null) onSynced.run();
                }
            });
        } else if (onSynced != null) {
            onSynced.run();
        }
    }

    private static String getHeaderIgnoreCase(Map<String, String> headers, String name) {
        if (headers == null || name == null) return null;
        String direct = headers.get(name);
        if (direct != null) return direct;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                return e.getValue();
            }
        }
        return null;
    }

    private GeckoSession buildGeckoSessionForTab(final TabSession tab) {
        if (tab == null || mGeckoRuntime == null) return null;
        String ctxId = VeilGeckoRuntime.contextIdForContainer(tab.containerId);
        boolean trackProt = (mDataStore == null || mDataStore.isAdBlockEnabled());
        GeckoSessionSettings.Builder sb = new GeckoSessionSettings.Builder()
            .useTrackingProtection(trackProt)
            .userAgentMode(tab.isDesktopMode
                ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                : GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
            .viewportMode(tab.isDesktopMode
                ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                : GeckoSessionSettings.VIEWPORT_MODE_MOBILE);
        try {
            sb.getClass().getMethod("suspendMediaWhenInactive", boolean.class).invoke(sb, Boolean.FALSE);
        } catch (Throwable ignored) {}
        if (mIncognitoMode) {
            sb.usePrivateMode(true);
        } else {
            sb.contextId(ctxId);
        }
        VeilContainerEnv.Profile tabEnv = getProfileForTab(tab);
        String uaOverride = VeilContainerEnv.buildGeckoSessionUaOverride(mContext, tabEnv, tab.isDesktopMode);
        if (uaOverride != null) {
            sb.userAgentOverride(uaOverride);
        }
        GeckoSession session = new GeckoSession(sb.build());
        tab.geckoSession = session;
        tab.geckoSessionOpen = false;
        attachGeckoSessionDelegates(tab, session);
        return session;
    }

    private void openGeckoTabSession(final TabSession tab, final Runnable onReady) {
        if (tab == null || mGeckoRuntime == null) {
            if (onReady != null) onReady.run();
            return;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    openGeckoTabSession(tab, onReady);
                }
            });
            return;
        }
        if (tab.geckoSession == null) {
            buildGeckoSessionForTab(tab);
        }
        final GeckoSession session = tab.geckoSession;
        if (session == null) {
            tab.geckoSessionOpen = false;
            if (onReady != null) onReady.run();
            return;
        }
        if (session.isOpen()) {
            tab.geckoSessionOpen = true;
            if (mGeckoRuntime.isContainerRouteSynced(tab.containerId)) {
                if (onReady != null) onReady.run();
                return;
            }
            mGeckoRuntime.syncProxyRoutesAsync(mContainerManager, mSubscriptionManager, mMihomoEngine, onReady);
            return;
        }
        final String ctxId = VeilGeckoRuntime.contextIdForContainer(tab.containerId);
        mGeckoRuntime.syncProxyRoutesAsync(mContainerManager, mSubscriptionManager, mMihomoEngine, new Runnable() {
            @Override
            public void run() {
                if (tab.geckoSession != session) {
                    if (onReady != null) onReady.run();
                    return;
                }
                mGeckoRuntime.openSessionForContext(session, ctxId, new Runnable() {
                    @Override
                    public void run() {
                        try {
                            tab.geckoSessionOpen = (tab.geckoSession == session && session.isOpen());
                        } catch (Throwable ignored) {}
                        if (onReady != null) onReady.run();
                    }
                });
            }
        });
    }

    private void ensureGeckoSession(final TabSession tab) {
        openGeckoTabSession(tab, null);
    }

    /**
     * Pure decision helper for whether to suppress GeckoView's text selection floating toolbar
     * (`[复制 | 全选 | 翻译 | 朗读 | 问AI]`) and selection handles.
     */
    public static boolean shouldSuppressSelectionActionBar(
        boolean aiActiveOrRecentlyClicked,
        boolean isEditableTarget
    ) {
        return aiActiveOrRecentlyClicked && !isEditableTarget;
    }

    public boolean isExternalAiActive() {
        return mExternalAiActiveCount.get() > 0;
    }

    public boolean isAiActiveOrRecentlyClicked(long nowMs) {
        if (isExternalAiActive() || getControlMode() == AgentOverlayView.MODE_AGENT) {
            return true;
        }
        long lastClick = mLastAiClickTimestampMs;
        return lastClick > 0L && nowMs >= lastClick && (nowMs - lastClick) < AI_CLICK_SELECTION_SUPPRESS_WINDOW_MS;
    }

    @Override
    public void notifyAiSyntheticClick() {
        mLastAiClickTimestampMs = System.currentTimeMillis();
    }

    @Override
    public boolean isGeckoSessionOpen(TabSession tab) {
        return isGeckoSessionOpenSync(tab);
    }

    public boolean isGeckoSessionOpenSync(final TabSession tab) {
        if (tab == null || !tab.usingGecko || tab.geckoSession == null) {
            return false;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            boolean open = false;
            try {
                open = tab.geckoSession.isOpen();
            } catch (Throwable ignored) {}
            tab.geckoSessionOpen = open;
            return open;
        }
        if (tab.geckoSessionOpen && !tab.geckoNeedsRevive) {
            return true;
        }
        final boolean[] openRef = new boolean[] { tab.geckoSessionOpen };
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    GeckoSession s = tab.geckoSession;
                    boolean open = s != null && s.isOpen();
                    tab.geckoSessionOpen = open;
                    openRef[0] = open;
                } catch (Throwable ignored) {
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(1000L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return openRef[0];
    }

    private GeckoSession.SelectionActionDelegate getOrCreateGeckoSelectionActionDelegate() {
        if (mGeckoSelectionActionDelegate != null) {
            return mGeckoSelectionActionDelegate;
        }
        if (mContext instanceof Activity) {
            mGeckoSelectionActionDelegate = new BasicSelectionActionDelegate((Activity) mContext) {
                @Override
                public void onShowActionRequest(GeckoSession session, Selection selection) {
                    boolean editable = selection != null
                        && (selection.flags & GeckoSession.SelectionActionDelegate.FLAG_IS_EDITABLE) != 0;
                    if (shouldSuppressSelectionActionBar(
                        isAiActiveOrRecentlyClicked(System.currentTimeMillis()),
                        editable
                    )) {
                        suppressSelectionActionPopup(selection);
                        return;
                    }
                    super.onShowActionRequest(session, selection);
                }

                private void suppressSelectionActionPopup(Selection selection) {
                    if (mActionMode != null) {
                        try { mActionMode.finish(); } catch (Throwable ignored) {}
                        mActionMode = null;
                    }
                    if (selection != null) {
                        try {
                            if (selection.isActionAvailable(ACTION_UNSELECT)) {
                                selection.unselect();
                            } else if (selection.isActionAvailable(ACTION_COLLAPSE_TO_END)) {
                                selection.collapseToEnd();
                            }
                        } catch (Throwable ignored) {}
                        try {
                            if (selection.isActionAvailable(ACTION_HIDE)) {
                                selection.hide();
                            }
                        } catch (Throwable ignored) {}
                    }
                    mSelection = null;
                }
            };
        } else {
            mGeckoSelectionActionDelegate = new GeckoSession.SelectionActionDelegate() {
                @Override
                public void onShowActionRequest(GeckoSession session, Selection selection) {
                    boolean editable = selection != null
                        && (selection.flags & GeckoSession.SelectionActionDelegate.FLAG_IS_EDITABLE) != 0;
                    if (shouldSuppressSelectionActionBar(
                        isAiActiveOrRecentlyClicked(System.currentTimeMillis()),
                        editable
                    ) && selection != null) {
                        try {
                            if (selection.isActionAvailable(ACTION_UNSELECT)) {
                                selection.unselect();
                            } else if (selection.isActionAvailable(ACTION_COLLAPSE_TO_END)) {
                                selection.collapseToEnd();
                            }
                        } catch (Throwable ignored) {}
                        try {
                            if (selection.isActionAvailable(ACTION_HIDE)) {
                                selection.hide();
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            };
        }
        return mGeckoSelectionActionDelegate;
    }

    private void attachGeckoSessionDelegates(final TabSession tab, final GeckoSession session) {
        if (mGeckoPromptHelper != null) {
            session.setPromptDelegate(mGeckoPromptHelper);
        }
        session.setSelectionActionDelegate(getOrCreateGeckoSelectionActionDelegate());
        session.setPermissionDelegate(new GeckoSession.PermissionDelegate() {
            @Override
            public void onAndroidPermissionsRequest(
                GeckoSession s,
                String[] permissions,
                final Callback callback
            ) {
                if (callback == null) return;
                if (permissions == null || permissions.length == 0) {
                    callback.grant();
                    return;
                }
                if (mListener == null) {
                    callback.reject();
                    return;
                }
                final java.util.concurrent.atomic.AtomicBoolean settled = new java.util.concurrent.atomic.AtomicBoolean(false);
                final Runnable cancelHook = new Runnable() {
                    @Override
                    public void run() {
                        if (settled.compareAndSet(false, true)) {
                            try { callback.reject(); } catch (Throwable ignored) {}
                        }
                    }
                };
                synchronized (tab.pendingPermissionCancels) {
                    tab.pendingPermissionCancels.add(cancelHook);
                }
                mListener.onRuntimePermissionsRequested(permissions, new RuntimePermissionCallback() {
                    @Override
                    public void onResult(boolean granted) {
                        synchronized (tab.pendingPermissionCancels) {
                            tab.pendingPermissionCancels.remove(cancelHook);
                        }
                        if (!settled.compareAndSet(false, true)) return;
                        try {
                            if (granted) {
                                callback.grant();
                            } else {
                                callback.reject();
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            }

            @Override
            public GeckoResult<Integer> onContentPermissionRequest(
                GeckoSession s,
                final ContentPermission perm
            ) {
                if (perm == null) {
                    return GeckoResult.fromValue(ContentPermission.VALUE_DENY);
                }
                if (perm.permission == PERMISSION_MEDIA_KEY_SYSTEM_ACCESS) {
                    // Silently grant DRM/EME by default unless explicitly denied in site privacy settings
                    String drmOrigin = VeilSitePrivacyManager.normalizeOrigin(perm.uri);
                    if (drmOrigin.isEmpty()) drmOrigin = VeilSitePrivacyManager.normalizeOrigin(tab.url);
                    if (mSitePrivacyManager != null && !drmOrigin.isEmpty()) {
                        String pol = mSitePrivacyManager.resolveEffectivePolicy(
                            tab.containerId, drmOrigin, VeilSitePrivacyManager.PERM_PROTECTED_MEDIA);
                        if (VeilSitePrivacyManager.POLICY_DENY.equals(pol)) {
                            return GeckoResult.fromValue(ContentPermission.VALUE_DENY);
                        }
                    }
                    return GeckoResult.fromValue(ContentPermission.VALUE_ALLOW);
                }
                if (perm.permission == PERMISSION_AUTOPLAY_INAUDIBLE
                    || perm.permission == PERMISSION_AUTOPLAY_AUDIBLE) {
                    boolean blockAutoplay = mSitePrivacyManager != null && mSitePrivacyManager.isBlockAutoplayMedia();
                    return GeckoResult.fromValue(blockAutoplay ? ContentPermission.VALUE_DENY : ContentPermission.VALUE_ALLOW);
                }
                if (perm.permission == PERMISSION_TRACKING) {
                    return GeckoResult.fromValue(ContentPermission.VALUE_DENY);
                }
                if (perm.permission == PERMISSION_STORAGE_ACCESS) {
                    boolean block3p = mSitePrivacyManager != null && mSitePrivacyManager.isBlockThirdPartyCookies();
                    return GeckoResult.fromValue(block3p ? ContentPermission.VALUE_DENY : ContentPermission.VALUE_ALLOW);
                }
                if (getControlMode() == AgentOverlayView.MODE_AGENT) {
                    return GeckoResult.fromValue(ContentPermission.VALUE_DENY);
                }
                final String permType;
                if (perm.permission == PERMISSION_GEOLOCATION) {
                    permType = VeilSitePrivacyManager.PERM_GEOLOCATION;
                } else if (perm.permission == PERMISSION_DESKTOP_NOTIFICATION) {
                    permType = VeilSitePrivacyManager.PERM_NOTIFICATIONS;
                } else {
                    permType = null;
                }

                String normOrigin = VeilSitePrivacyManager.normalizeOrigin(perm.uri);
                if (normOrigin.isEmpty()) {
                    normOrigin = VeilSitePrivacyManager.normalizeOrigin(tab.url);
                }
                final String origin = normOrigin;
                final String cid = tab.containerId;
                if (permType != null && mSitePrivacyManager != null && !origin.isEmpty()) {
                    String policy = mSitePrivacyManager.resolveEffectivePolicy(cid, origin, permType);
                    if (VeilSitePrivacyManager.POLICY_ALLOW.equals(policy)) {
                        final GeckoResult<Integer> res = new GeckoResult<Integer>();
                        final java.util.concurrent.atomic.AtomicBoolean settled = new java.util.concurrent.atomic.AtomicBoolean(false);
                        final Runnable cancelHook = new Runnable() {
                            @Override
                            public void run() {
                                if (settled.compareAndSet(false, true)) {
                                    try { res.complete(ContentPermission.VALUE_DENY); } catch (Throwable ignored) {}
                                }
                            }
                        };
                        synchronized (tab.pendingPermissionCancels) {
                            tab.pendingPermissionCancels.add(cancelHook);
                        }
                        ensureRuntimePermissionsForTypes(Collections.singletonList(permType), null, new RuntimePermissionCallback() {
                            @Override
                            public void onResult(boolean granted) {
                                synchronized (tab.pendingPermissionCancels) {
                                    tab.pendingPermissionCancels.remove(cancelHook);
                                }
                                if (settled.compareAndSet(false, true)) {
                                    res.complete(granted ? ContentPermission.VALUE_ALLOW : ContentPermission.VALUE_DENY);
                                }
                            }
                        });
                        return res;
                    }
                    if (VeilSitePrivacyManager.POLICY_DENY.equals(policy)) {
                        return GeckoResult.fromValue(ContentPermission.VALUE_DENY);
                    }
                }

                if (mListener == null || permType == null) {
                    return GeckoResult.fromValue(ContentPermission.VALUE_DENY);
                }
                final GeckoResult<Integer> result = new GeckoResult<Integer>();
                final PendingPermissionState state = new PendingPermissionState();
                final java.util.concurrent.atomic.AtomicBoolean settled = new java.util.concurrent.atomic.AtomicBoolean(false);
                final Runnable cancelHook = new Runnable() {
                    @Override
                    public void run() {
                        state.canceled = true;
                        if (mListener != null) {
                            try { mListener.onSitePermissionPromptCanceled(state.requestId); } catch (Throwable ignored) {}
                        }
                        if (settled.compareAndSet(false, true)) {
                            try { result.complete(ContentPermission.VALUE_DENY); } catch (Throwable ignored) {}
                        }
                    }
                };
                synchronized (tab.pendingPermissionCancels) {
                    tab.pendingPermissionCancels.add(cancelHook);
                }
                final List<String> permTypes = Collections.singletonList(permType);
                SitePermissionPrompt prompt = new SitePermissionPrompt(
                    state.requestId,
                    origin.isEmpty() ? (perm.uri != null ? perm.uri : tab.url) : origin,
                    cid,
                    permTypes,
                    new Runnable() {
                        @Override
                        public void run() {
                            if (state.canceled) {
                                synchronized (tab.pendingPermissionCancels) { tab.pendingPermissionCancels.remove(cancelHook); }
                                if (settled.compareAndSet(false, true)) result.complete(ContentPermission.VALUE_DENY);
                                return;
                            }
                            ensureRuntimePermissionsForTypes(permTypes, state, new RuntimePermissionCallback() {
                                @Override
                                public void onResult(boolean granted) {
                                    synchronized (tab.pendingPermissionCancels) { tab.pendingPermissionCancels.remove(cancelHook); }
                                    if (settled.compareAndSet(false, true)) {
                                        result.complete(granted ? ContentPermission.VALUE_ALLOW : ContentPermission.VALUE_DENY);
                                    }
                                }
                            });
                        }
                    },
                    new Runnable() {
                        @Override
                        public void run() {
                            if (state.canceled) {
                                synchronized (tab.pendingPermissionCancels) { tab.pendingPermissionCancels.remove(cancelHook); }
                                if (settled.compareAndSet(false, true)) result.complete(ContentPermission.VALUE_DENY);
                                return;
                            }
                            if (mSitePrivacyManager != null && !origin.isEmpty()) {
                                mSitePrivacyManager.setSitePermission(cid, origin, permType, VeilSitePrivacyManager.POLICY_ALLOW);
                            }
                            ensureRuntimePermissionsForTypes(permTypes, state, new RuntimePermissionCallback() {
                                @Override
                                public void onResult(boolean granted) {
                                    synchronized (tab.pendingPermissionCancels) { tab.pendingPermissionCancels.remove(cancelHook); }
                                    if (settled.compareAndSet(false, true)) {
                                        result.complete(granted ? ContentPermission.VALUE_ALLOW : ContentPermission.VALUE_DENY);
                                    }
                                }
                            });
                        }
                    },
                    new Runnable() {
                        @Override
                        public void run() {
                            synchronized (tab.pendingPermissionCancels) { tab.pendingPermissionCancels.remove(cancelHook); }
                            if (mSitePrivacyManager != null && !origin.isEmpty()) {
                                mSitePrivacyManager.setSitePermission(cid, origin, permType, VeilSitePrivacyManager.POLICY_DENY);
                            }
                            if (settled.compareAndSet(false, true)) {
                                result.complete(ContentPermission.VALUE_DENY);
                            }
                        }
                    }
                );
                mListener.onSitePermissionPromptRequested(prompt);
                return result;
            }

            @Override
            public void onMediaPermissionRequest(
                GeckoSession s,
                String uri,
                final MediaSource[] video,
                final MediaSource[] audio,
                final MediaCallback callback
            ) {
                if (callback == null) return;
                if (getControlMode() == AgentOverlayView.MODE_AGENT) {
                    callback.reject();
                    return;
                }
                final MediaSource chosenVideo = (video != null && video.length > 0) ? video[0] : null;
                final MediaSource chosenAudio = (audio != null && audio.length > 0) ? audio[0] : null;
                final List<String> permTypes = new ArrayList<String>(2);
                if (chosenVideo != null) permTypes.add(VeilSitePrivacyManager.PERM_CAMERA);
                if (chosenAudio != null) permTypes.add(VeilSitePrivacyManager.PERM_MICROPHONE);
                if (permTypes.isEmpty()) {
                    callback.reject();
                    return;
                }
                String normOrigin = VeilSitePrivacyManager.normalizeOrigin(uri);
                if (normOrigin.isEmpty()) normOrigin = VeilSitePrivacyManager.normalizeOrigin(tab.url);
                final String origin = normOrigin;
                final String cid = tab.containerId;

                boolean allAllow = true;
                boolean anyDeny = false;
                if (mSitePrivacyManager != null && !origin.isEmpty()) {
                    for (int i = 0; i < permTypes.size(); i++) {
                        String p = mSitePrivacyManager.resolveEffectivePolicy(cid, origin, permTypes.get(i));
                        if (VeilSitePrivacyManager.POLICY_DENY.equals(p)) anyDeny = true;
                        if (!VeilSitePrivacyManager.POLICY_ALLOW.equals(p)) allAllow = false;
                    }
                } else {
                    allAllow = false;
                }
                if (anyDeny) {
                    callback.reject();
                    return;
                }
                final java.util.concurrent.atomic.AtomicBoolean settled = new java.util.concurrent.atomic.AtomicBoolean(false);
                if (allAllow) {
                    final Runnable cancelHook = new Runnable() {
                        @Override
                        public void run() {
                            if (settled.compareAndSet(false, true)) {
                                try { callback.reject(); } catch (Throwable ignored) {}
                            }
                        }
                    };
                    synchronized (tab.pendingPermissionCancels) {
                        tab.pendingPermissionCancels.add(cancelHook);
                    }
                    ensureRuntimePermissionsForTypes(permTypes, null, new RuntimePermissionCallback() {
                        @Override
                        public void onResult(boolean granted) {
                            synchronized (tab.pendingPermissionCancels) { tab.pendingPermissionCancels.remove(cancelHook); }
                            if (!settled.compareAndSet(false, true)) return;
                            try {
                                if (granted) callback.grant(chosenVideo, chosenAudio);
                                else callback.reject();
                            } catch (Throwable ignored) {}
                        }
                    });
                    return;
                }
                if (mListener == null) {
                    callback.reject();
                    return;
                }
                final PendingPermissionState state = new PendingPermissionState();
                final Runnable cancelHook = new Runnable() {
                    @Override
                    public void run() {
                        state.canceled = true;
                        if (mListener != null) {
                            try { mListener.onSitePermissionPromptCanceled(state.requestId); } catch (Throwable ignored) {}
                        }
                        if (settled.compareAndSet(false, true)) {
                            try { callback.reject(); } catch (Throwable ignored) {}
                        }
                    }
                };
                synchronized (tab.pendingPermissionCancels) {
                    tab.pendingPermissionCancels.add(cancelHook);
                }
                SitePermissionPrompt prompt = new SitePermissionPrompt(
                    state.requestId,
                    origin.isEmpty() ? (uri != null ? uri : tab.url) : origin,
                    cid,
                    Collections.unmodifiableList(permTypes),
                    new Runnable() {
                        @Override
                        public void run() {
                            if (state.canceled) {
                                synchronized (tab.pendingPermissionCancels) { tab.pendingPermissionCancels.remove(cancelHook); }
                                if (settled.compareAndSet(false, true)) callback.reject();
                                return;
                            }
                            ensureRuntimePermissionsForTypes(permTypes, state, new RuntimePermissionCallback() {
                                @Override
                                public void onResult(boolean granted) {
                                    synchronized (tab.pendingPermissionCancels) { tab.pendingPermissionCancels.remove(cancelHook); }
                                    if (!settled.compareAndSet(false, true)) return;
                                    if (granted) callback.grant(chosenVideo, chosenAudio);
                                    else callback.reject();
                                }
                            });
                        }
                    },
                    new Runnable() {
                        @Override
                        public void run() {
                            if (state.canceled) {
                                synchronized (tab.pendingPermissionCancels) { tab.pendingPermissionCancels.remove(cancelHook); }
                                if (settled.compareAndSet(false, true)) callback.reject();
                                return;
                            }
                            if (mSitePrivacyManager != null && !origin.isEmpty()) {
                                for (int i = 0; i < permTypes.size(); i++) {
                                    mSitePrivacyManager.setSitePermission(cid, origin, permTypes.get(i), VeilSitePrivacyManager.POLICY_ALLOW);
                                }
                            }
                            ensureRuntimePermissionsForTypes(permTypes, state, new RuntimePermissionCallback() {
                                @Override
                                public void onResult(boolean granted) {
                                    synchronized (tab.pendingPermissionCancels) { tab.pendingPermissionCancels.remove(cancelHook); }
                                    if (!settled.compareAndSet(false, true)) return;
                                    if (granted) callback.grant(chosenVideo, chosenAudio);
                                    else callback.reject();
                                }
                            });
                        }
                    },
                    new Runnable() {
                        @Override
                        public void run() {
                            synchronized (tab.pendingPermissionCancels) { tab.pendingPermissionCancels.remove(cancelHook); }
                            if (mSitePrivacyManager != null && !origin.isEmpty()) {
                                for (int i = 0; i < permTypes.size(); i++) {
                                    mSitePrivacyManager.setSitePermission(cid, origin, permTypes.get(i), VeilSitePrivacyManager.POLICY_DENY);
                                }
                            }
                            if (settled.compareAndSet(false, true)) callback.reject();
                        }
                    }
                );
                mListener.onSitePermissionPromptRequested(prompt);
            }
        });
        session.setProgressDelegate(new GeckoSession.ProgressDelegate() {
            @Override
            public void onPageStart(GeckoSession s, String url) {
                tab.isLoading = true;
                if (url != null && !url.isEmpty()) {
                    tab.url = url;
                }
                tab.progress = 10;
                syncGeckoPageZoomForTab(tab);
                if (tab == mActiveTab && mListener != null) {
                    mListener.onProgressChanged(10, true);
                    mListener.onUrlChanged(tab.url, tab.title);
                }
            }

            @Override
            public void onPageStop(GeckoSession s, boolean success) {
                tab.isLoading = false;
                tab.progress = 100;
                if (success) {
                    if (tab == mActiveTab || (mGeckoView != null && mGeckoView.getSession() == s)) {
                        tab.geckoFirstPaintDone = true;
                    }
                    tab.geckoNeedsRevive = false;
                    syncGeckoPageZoomForTab(tab);
                }
                if (success && isRealWebPageUrl(tab.url)) {
                    if (!mIncognitoMode && mDataStore != null) {
                        mDataStore.recordHistory(tab.url, tab.title, false, tab.containerId);
                    }
                    if (mContainerManager != null) {
                        mContainerManager.recordKnownSiteHost(tab.containerId, tab.url);
                    }
                    if (mGeckoRuntime != null && !mIncognitoMode) {
                        mGeckoRuntime.refreshContainerCookieStatsAsync(tab.containerId, tab.url, new Runnable() {
                            @Override
                            public void run() {
                                if (mListener != null && mActiveTab != null) {
                                    mListener.onUrlChanged(mActiveTab.url, mActiveTab.title);
                                }
                            }
                        });
                    }
                    if (mListener != null) {
                        mListener.onVisitHistoryUpdated(tab.url, tab.title, tab.containerId);
                    }
                }
                if (tab == mActiveTab && mListener != null) {
                    mListener.onProgressChanged(100, false);
                    mListener.onUrlChanged(tab.url, tab.title);
                }
                syncPinnedTargetIfTabBound(tab);
                schedulePersistTabSession();
            }

            @Override
            public void onProgressChange(GeckoSession s, int progress) {
                tab.progress = progress;
                if (tab == mActiveTab && mListener != null) {
                    mListener.onProgressChanged(progress, progress > 0 && progress < 100);
                }
            }

            @Override
            public void onSecurityChange(GeckoSession s, SecurityInformation securityInfo) {
                tab.geckoIsSecure = securityInfo != null && securityInfo.isSecure;
            }

            @Override
            public void onSessionStateChange(GeckoSession s, GeckoSession.SessionState sessionState) {
                if (sessionState != null) {
                    tab.geckoSessionState = sessionState;
                }
            }
        });

        session.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override
            public void onLocationChange(
                GeckoSession s,
                String url,
                List<GeckoSession.PermissionDelegate.ContentPermission> perms,
                Boolean hasUserGesture
            ) {
                if (url != null && !url.isEmpty()) {
                    tab.url = url;
                }
                syncGeckoPageZoomForTab(tab);
                syncPinnedTargetIfTabBound(tab);
                if (tab == mActiveTab && mListener != null) {
                    mListener.onUrlChanged(tab.url, tab.title);
                }
            }

            @Override
            public void onCanGoBack(GeckoSession s, boolean canGoBack) {
                tab.geckoCanGoBack = canGoBack;
                if (tab == mActiveTab && mListener != null) {
                    mListener.onUrlChanged(tab.url, tab.title);
                }
            }

            @Override
            public void onCanGoForward(GeckoSession s, boolean canGoForward) {
                tab.geckoCanGoForward = canGoForward;
                if (tab == mActiveTab && mListener != null) {
                    mListener.onUrlChanged(tab.url, tab.title);
                }
            }

            @Override
            public GeckoResult<AllowOrDeny> onLoadRequest(GeckoSession s, LoadRequest request) {
                if (request == null || request.uri == null) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW);
                }
                String uri = request.uri;
                String lower = uri.toLowerCase(Locale.ROOT);
                if (lower.startsWith("http://")
                    || lower.startsWith("https://")
                    || lower.startsWith("about:")
                    || lower.startsWith("moz-extension:")
                    || lower.startsWith("data:")
                    || lower.startsWith("blob:")) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW);
                }
                if (lower.startsWith("acid://") || lower.startsWith("file://")) {
                    if (isHomeUrl(uri)) {
                        mMainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                loadUrlWithTab(tab, getHomeUrl(), true);
                            }
                        });
                        return GeckoResult.fromValue(AllowOrDeny.DENY);
                    }
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW);
                }
                final boolean blocked = handleUrlIntercept(tab, uri);
                return GeckoResult.fromValue(blocked ? AllowOrDeny.DENY : AllowOrDeny.ALLOW);
            }

            @Override
            public GeckoResult<GeckoSession> onNewSession(GeckoSession s, String uri) {
                if (mTabs.size() >= MAX_TABS || mGeckoRuntime == null) {
                    return null;
                }
                final TabSession prevActive = mActiveTab;
                final TabSession popupTab = createEmptyGeckoPopupTab(tab.containerId, true);
                if (popupTab == null) return null;
                if (uri != null && !uri.trim().isEmpty()) {
                    popupTab.url = uri.trim();
                }
                final GeckoSession popupSession = buildGeckoSessionForTab(popupTab);
                if (popupSession == null) {
                    rollbackFailedTabCreation(popupTab, prevActive);
                    return null;
                }
                syncActiveRenderSurface();
                final GeckoResult<GeckoSession> res = new GeckoResult<GeckoSession>();
                final String ctxId = VeilGeckoRuntime.contextIdForContainer(popupTab.containerId);
                mGeckoRuntime.syncProxyRoutesAsync(mContainerManager, mSubscriptionManager, mMihomoEngine, new Runnable() {
                    @Override
                    public void run() {
                        mGeckoRuntime.whenRouterReady(new Runnable() {
                            @Override
                            public void run() {
                                mGeckoRuntime.expectNextSessionContext(ctxId);
                                popupTab.geckoSessionOpen = true;
                                res.complete(popupSession);
                            }
                        });
                    }
                });
                return res;
            }
        });

        session.setContentDelegate(new GeckoSession.ContentDelegate() {
            @Override
            public void onTitleChange(GeckoSession s, String title) {
                if (title != null && !title.trim().isEmpty()) {
                    tab.title = title.trim();
                    syncPinnedTargetIfTabBound(tab);
                    if (tab == mActiveTab && mListener != null) {
                        mListener.onUrlChanged(tab.url, tab.title);
                    }
                }
            }

            @Override
            public void onCloseRequest(GeckoSession s) {
                closeTab(tab.id);
            }

            @Override
            public void onKill(GeckoSession s) {
                handleGeckoProcessTerminated(tab, s, false);
            }

            @Override
            public void onCrash(GeckoSession s) {
                handleGeckoProcessTerminated(tab, s, true);
            }

            @Override
            public void onFirstContentfulPaint(GeckoSession s) {
                tab.geckoFirstPaintDone = true;
                tab.geckoNeedsRevive = false;
            }

            @Override
            public void onFullScreen(GeckoSession s, boolean fullScreen) {
                if (tab != mActiveTab) return;
                mGeckoFullscreen = fullScreen;
                if (mListener != null) {
                    if (fullScreen) {
                        mListener.onShowCustomView(mGeckoView, null);
                    } else {
                        mListener.onHideCustomView();
                    }
                }
            }

            @Override
            public void onContextMenu(
                GeckoSession s,
                int screenX,
                int screenY,
                ContextElement element
            ) {
                if (element == null || mGeckoView == null) return;
                String linkUrl = (element.linkUri != null && !element.linkUri.trim().isEmpty())
                    ? element.linkUri.trim() : null;
                String imageUrl = null;
                if ((element.type == ContextElement.TYPE_IMAGE || element.type == ContextElement.TYPE_VIDEO)
                    && element.srcUri != null && !element.srcUri.trim().isEmpty()) {
                    imageUrl = element.srcUri.trim();
                }
                if (linkUrl == null && imageUrl == null) return;
                try {
                    mGeckoView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                } catch (Throwable ignored) {}
                ElementContextMenu.show(
                    mContext,
                    BrowserController.this,
                    mGeckoView,
                    screenX,
                    screenY,
                    linkUrl,
                    imageUrl,
                    tab.containerId,
                    mDarkMode
                );
            }

            @Override
            public void onExternalResponse(GeckoSession s, WebResponse response) {
                if (response == null || response.uri == null) return;
                final String url = response.uri;
                final String cd = getHeaderIgnoreCase(response.headers, "Content-Disposition");
                final String mime = getHeaderIgnoreCase(response.headers, "Content-Type");
                final String ua = getHeaderIgnoreCase(response.headers, "User-Agent");
                String lenStr = getHeaderIgnoreCase(response.headers, "Content-Length");
                long parsedLen = -1L;
                if (lenStr != null) {
                    try { parsedLen = Long.parseLong(lenStr.trim()); } catch (Throwable ignored) {}
                }
                final long contentLength = parsedLen;
                String respCookie = getHeaderIgnoreCase(response.headers, "Cookie");
                if (respCookie != null && !respCookie.trim().isEmpty()) {
                    DownloadCoordinator.cacheExternalCookieHeader(url, respCookie);
                }
                String lower = url.toLowerCase(Locale.ROOT);
                if ((lower.contains(".xpi") || "application/x-xpinstall".equalsIgnoreCase(mime)) && mGeckoExtManager != null) {
                    mMainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            mGeckoExtManager.installFromUrl(url, null, false, null);
                        }
                    });
                    return;
                }
                if (mGeckoRuntime != null && !mIncognitoMode && (respCookie == null || respCookie.trim().isEmpty())) {
                    mGeckoRuntime.exportCookiesAsync(tab.containerId, url, new VeilGeckoRuntime.CookieExportCallback() {
                        @Override
                        public void onComplete(boolean ok, List<VeilCookieManager.CookieEntry> cookies, String error) {
                            if (ok && cookies != null && !cookies.isEmpty()) {
                                String header = VeilKeepAliveManager.buildCookieHeaderForUrl(cookies, url);
                                if (!header.isEmpty()) {
                                    DownloadCoordinator.cacheExternalCookieHeader(url, header);
                                }
                            }
                            requestDownload(url, null, ua, cd, mime, contentLength);
                        }
                    });
                    return;
                }
                requestDownload(url, null, ua, cd, mime, contentLength);
            }
        });
    }

    private void syncActiveRenderSurface() {
        TabSession active = mActiveTab;
        if (active == null) return;
        for (TabSession t : mTabs) {
            if (t == null) continue;
            if (t.webView != null) {
                boolean showWebView = (t == active && !active.usingGecko);
                t.webView.setVisibility(showWebView ? View.VISIBLE : View.INVISIBLE);
                if (showWebView) {
                    t.webView.bringToFront();
                }
            }
            if (t.geckoSession != null) {
                boolean isActiveGecko = (t == active && active.usingGecko);
                try {
                    t.geckoSession.setActive(isActiveGecko || t.isLoading);
                } catch (Throwable ignored) {}
                if (mGeckoExtManager != null) {
                    mGeckoExtManager.setTabActive(t.geckoSession, isActiveGecko);
                }
            }
        }
        if (mGeckoView != null) {
            if (active.usingGecko && active.geckoSession != null) {
                if (!active.geckoFirstPaintDone) {
                    mGeckoView.coverUntilFirstPaint(AcidTheme.bg(mDarkMode));
                } else {
                    mGeckoView.setBackgroundColor(AcidTheme.bg(mDarkMode));
                }
                if (mGeckoView.getSession() != active.geckoSession) {
                    mGeckoView.releaseSession();
                    mGeckoView.setSession(active.geckoSession);
                }
                mGeckoView.setVisibility(View.VISIBLE);
                mGeckoView.bringToFront();
                mGeckoView.requestLayout();
                mGeckoView.invalidate();
            } else {
                mGeckoView.releaseSession();
                mGeckoView.setVisibility(View.GONE);
            }
        }
        if (mGeckoRuntime != null) {
            mGeckoRuntime.setActiveContextId(VeilGeckoRuntime.contextIdForContainer(active.containerId));
        }
    }

    public VeilSitePrivacyManager getSitePrivacyManager() {
        return mSitePrivacyManager;
    }

    public String getCurrentRegistrableHost() {
        TabSession active = mActiveTab;
        if (active == null || active.url == null) return "";
        return VeilCookieManager.extractRegistrableHost(active.url);
    }

    private synchronized long nextTouchTimestamp() {
        long now = System.currentTimeMillis();
        if (now <= mLastTouchMs) {
            now = mLastTouchMs + 1L;
        }
        mLastTouchMs = now;
        return now;
    }

    public static boolean isRealWebPageUrl(String url, String effectiveHomeUrl) {
        if (url == null) return false;
        String trimmed = url.trim();
        if (trimmed.isEmpty()) return false;
        if (isHomeUrl(trimmed, effectiveHomeUrl)) return false;
        if ("about:blank".equalsIgnoreCase(trimmed)) return false;
        return true;
    }

    public boolean isRealWebPageUrl(String url) {
        return isRealWebPageUrl(url, getHomeUrl());
    }

    public static String normalizeUrlForBookmarkMatch(String rawUrl) {
        if (rawUrl == null) return "";
        String s = rawUrl.trim();
        if (s.isEmpty()) return "";
        int hash = s.indexOf('#');
        if (hash >= 0) {
            s = s.substring(0, hash);
        }
        int schemeIdx = s.indexOf("://");
        if (schemeIdx > 0) {
            String scheme = s.substring(0, schemeIdx).toLowerCase(java.util.Locale.ROOT);
            String rest = s.substring(schemeIdx + 3);
            int qIdx = rest.indexOf('?');
            String authAndPath = qIdx >= 0 ? rest.substring(0, qIdx) : rest;
            String query = qIdx >= 0 ? rest.substring(qIdx) : "";
            int slashIdx = authAndPath.indexOf('/');
            String authority = (slashIdx >= 0 ? authAndPath.substring(0, slashIdx) : authAndPath)
                .toLowerCase(java.util.Locale.ROOT);
            String path = slashIdx >= 0 ? authAndPath.substring(slashIdx) : "";
            while (path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            return scheme + "://" + authority + path + query;
        }
        while (s.length() > 1 && s.endsWith("/") && !s.endsWith("://")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    public static boolean urlsMatchForBookmark(String a, String b) {
        String na = normalizeUrlForBookmarkMatch(a);
        String nb = normalizeUrlForBookmarkMatch(b);
        return !na.isEmpty() && na.equals(nb);
    }

    public static TabSession selectBestTabForContainer(
        List<TabSession> tabs,
        String containerId,
        String effectiveHomeUrl
    ) {
        if (tabs == null || tabs.isEmpty()) return null;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        TabSession bestReal = null;
        TabSession bestHomeOrBlank = null;
        for (int i = 0; i < tabs.size(); i++) {
            TabSession t = tabs.get(i);
            if (t == null || !cid.equals(t.containerId)) continue;
            if (isRealWebPageUrl(t.url, effectiveHomeUrl)) {
                if (bestReal == null || t.lastActiveAt >= bestReal.lastActiveAt) {
                    bestReal = t;
                }
            } else {
                if (bestHomeOrBlank == null || t.lastActiveAt >= bestHomeOrBlank.lastActiveAt) {
                    bestHomeOrBlank = t;
                }
            }
        }
        return bestReal != null ? bestReal : bestHomeOrBlank;
    }

    public TabSession findBestExistingTabForContainer(String containerId) {
        return selectBestTabForContainer(mTabs, containerId, getHomeUrl());
    }

    public static final class PinnedTabTarget {
        public final String url;
        public final String title;

        public PinnedTabTarget(String url, String title) {
            this.url = url != null ? url.trim() : "";
            this.title = title != null ? title.trim() : "";
        }

        public boolean hasValidUrl() {
            return isValidPinnedTargetUrl(this.url);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PinnedTabTarget)) return false;
            PinnedTabTarget that = (PinnedTabTarget) o;
            return url.equals(that.url) && title.equals(that.title);
        }

        @Override
        public int hashCode() {
            return 31 * url.hashCode() + title.hashCode();
        }
    }

    public static final class ContainerCapsuleClickPlan {
        public enum Action {
            ALREADY_ACTIVE,
            SWITCH_PINNED_TAB,
            OPEN_PINNED_URL_NEW_TAB,
            SWITCH_SAME_SITE_TAB,
            OPEN_CURRENT_PAGE_IN_CONTAINER,
            SWITCH_EXISTING_TAB,
            OPEN_CONTAINER_HOME
        }
        public final Action action;
        public final int targetTabId;
        public final String targetUrl;

        public ContainerCapsuleClickPlan(Action action, int targetTabId) {
            this(action, targetTabId, null);
        }

        public ContainerCapsuleClickPlan(Action action, int targetTabId, String targetUrl) {
            this.action = action;
            this.targetTabId = targetTabId;
            this.targetUrl = targetUrl;
        }
    }

    public static boolean isValidPinnedTargetUrl(String url) {
        if (url == null) return false;
        String trimmed = url.trim();
        if (trimmed.isEmpty() || trimmed.indexOf('\0') >= 0) return false;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if ("about:blank".equals(lower)
            || lower.startsWith("javascript:")
            || lower.startsWith("data:")
            || lower.startsWith("blob:")
            || lower.startsWith("vbscript:")
            || lower.startsWith("intent:")
            || lower.startsWith("content:")) {
            return false;
        }
        return lower.startsWith("http://")
            || lower.startsWith("https://")
            || lower.startsWith("file://")
            || lower.startsWith("acid://");
    }

    public static String serializePinnedTargetsJson(Map<String, PinnedTabTarget> targets) {
        JSONObject root = new JSONObject();
        if (targets != null && !targets.isEmpty()) {
            for (Map.Entry<String, PinnedTabTarget> entry : targets.entrySet()) {
                if (entry == null || entry.getValue() == null) continue;
                PinnedTabTarget target = entry.getValue();
                if (!target.hasValidUrl()) continue;
                String cid = VeilContainerManager.normalizeContainerId(entry.getKey());
                try {
                    JSONObject item = new JSONObject();
                    item.put("url", target.url);
                    item.put("title", target.title);
                    root.put(cid, item);
                } catch (Exception ignored) {}
            }
        }
        return root.toString();
    }

    public static Map<String, PinnedTabTarget> parsePinnedTargetsJson(String json) {
        Map<String, PinnedTabTarget> result = new LinkedHashMap<String, PinnedTabTarget>();
        if (json == null || json.trim().isEmpty()) {
            return result;
        }
        try {
            JSONObject root = new JSONObject(json);
            Iterator<String> keys = root.keys();
            while (keys != null && keys.hasNext()) {
                String rawCid = keys.next();
                if (rawCid == null || rawCid.trim().isEmpty()) continue;
                try {
                    JSONObject obj = root.optJSONObject(rawCid);
                    if (obj == null) continue;
                    PinnedTabTarget target = new PinnedTabTarget(
                        obj.optString("url", ""),
                        obj.optString("title", "")
                    );
                    if (target.hasValidUrl()) {
                        result.put(VeilContainerManager.normalizeContainerId(rawCid), target);
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to parse persisted pinned targets JSON", e);
        }
        return result;
    }

    public static TabSession findMatchingTabForPinnedTarget(
        List<TabSession> tabs,
        String containerId,
        PinnedTabTarget target
    ) {
        if (tabs == null || tabs.isEmpty() || target == null || !target.hasValidUrl()) return null;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        String targetUrl = target.url.trim();
        String targetHost = VeilCookieManager.extractRawHost(targetUrl);

        TabSession exactMatch = null;
        TabSession normalizedMatch = null;
        TabSession sameHostMatch = null;

        for (int i = 0; i < tabs.size(); i++) {
            TabSession t = tabs.get(i);
            if (t == null || !cid.equals(t.containerId)) continue;
            String tabUrl = t.url != null ? t.url.trim() : "";
            if (tabUrl.isEmpty()) continue;

            if (targetUrl.equals(tabUrl)) {
                if (exactMatch == null || t.lastActiveAt >= exactMatch.lastActiveAt) {
                    exactMatch = t;
                }
            } else if (urlsMatchForBookmark(tabUrl, targetUrl)) {
                if (normalizedMatch == null || t.lastActiveAt >= normalizedMatch.lastActiveAt) {
                    normalizedMatch = t;
                }
            } else if (!targetHost.isEmpty() && targetHost.equals(VeilCookieManager.extractRawHost(tabUrl))) {
                if (sameHostMatch == null || t.lastActiveAt >= sameHostMatch.lastActiveAt) {
                    sameHostMatch = t;
                }
            }
        }

        if (exactMatch != null) return exactMatch;
        if (normalizedMatch != null) return normalizedMatch;
        return sameHostMatch;
    }

    public static void rebindPinnedTabsFromPersistedTargets(
        List<TabSession> tabs,
        Map<String, PinnedTabTarget> pinnedTargets,
        Map<String, Integer> pinnedTabIds
    ) {
        if (pinnedTargets == null || pinnedTargets.isEmpty() || pinnedTabIds == null) return;
        for (Map.Entry<String, PinnedTabTarget> entry : pinnedTargets.entrySet()) {
            if (entry == null) continue;
            String cid = VeilContainerManager.normalizeContainerId(entry.getKey());
            if (resolveValidPinnedTab(tabs, cid, pinnedTabIds) != null) {
                continue;
            }
            TabSession matched = findMatchingTabForPinnedTarget(tabs, cid, entry.getValue());
            if (matched != null) {
                pinnedTabIds.put(cid, Integer.valueOf(matched.id));
            }
        }
    }

    public static TabSession resolveValidPinnedTab(
        List<TabSession> tabs,
        String containerId,
        Map<String, Integer> pinnedTabIds
    ) {
        if (tabs == null || pinnedTabIds == null || pinnedTabIds.isEmpty()) return null;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        Integer pinnedId = pinnedTabIds.get(cid);
        if (pinnedId == null) return null;
        int targetId = pinnedId.intValue();
        for (int i = 0; i < tabs.size(); i++) {
            TabSession t = tabs.get(i);
            if (t != null && t.id == targetId && cid.equals(t.containerId)) {
                return t;
            }
        }
        return null;
    }

    public static boolean removePinnedTabById(Map<String, Integer> pinnedTabIds, int tabId) {
        if (pinnedTabIds == null || pinnedTabIds.isEmpty()) return false;
        boolean removed = false;
        java.util.Iterator<Map.Entry<String, Integer>> it = pinnedTabIds.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Integer> entry = it.next();
            Integer val = entry.getValue();
            if (val != null && val.intValue() == tabId) {
                it.remove();
                removed = true;
            }
        }
        return removed;
    }

    public static List<TabSession> filterTabsInContainer(List<TabSession> tabs, String containerId) {
        List<TabSession> out = new ArrayList<TabSession>();
        if (tabs == null || tabs.isEmpty()) return out;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        for (int i = 0; i < tabs.size(); i++) {
            TabSession t = tabs.get(i);
            if (t != null && cid.equals(t.containerId)) {
                out.add(t);
            }
        }
        return out;
    }

    public List<TabSession> getTabsInContainer(String containerId) {
        return filterTabsInContainer(mTabs, containerId);
    }

    private void loadPersistedPinnedTargets() {
        if (mDataStore == null) return;
        Map<String, PinnedTabTarget> loaded = parsePinnedTargetsJson(
            mDataStore.getContainerPinnedTargetsJson()
        );
        mContainerPinnedTargets.clear();
        mContainerPinnedTargets.putAll(loaded);
    }

    private void savePersistedPinnedTargets() {
        if (mDataStore == null) return;
        mDataStore.saveContainerPinnedTargetsJson(serializePinnedTargetsJson(mContainerPinnedTargets));
    }

    public void rebindPinnedTabsFromPersistedTargets() {
        rebindPinnedTabsFromPersistedTargets(mTabs, mContainerPinnedTargets, mContainerPinnedTabIds);
    }

    public Integer getPinnedTabIdForContainer(String containerId) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        Integer pinnedId = mContainerPinnedTabIds.get(cid);
        if (pinnedId == null) return null;
        TabSession valid = resolveValidPinnedTab(mTabs, cid, mContainerPinnedTabIds);
        if (valid == null) {
            mContainerPinnedTabIds.remove(cid);
            return null;
        }
        return valid.id;
    }

    public boolean hasValidPinnedTabForContainer(String containerId) {
        return getPinnedTabIdForContainer(containerId) != null;
    }

    public PinnedTabTarget getPinnedTargetForContainer(String containerId) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        PinnedTabTarget t = mContainerPinnedTargets.get(cid);
        return (t != null && t.hasValidUrl()) ? t : null;
    }

    public boolean hasPinnedTargetForContainer(String containerId) {
        return getPinnedTargetForContainer(containerId) != null;
    }

    public Map<String, Integer> getValidPinnedTabIdSnapshot() {
        Map<String, Integer> out = new java.util.HashMap<String, Integer>();
        for (String cid : new ArrayList<String>(mContainerPinnedTabIds.keySet())) {
            Integer validId = getPinnedTabIdForContainer(cid);
            if (validId != null) {
                out.put(cid, validId);
            }
        }
        return out;
    }

    public Map<String, PinnedTabTarget> getPinnedTargetSnapshot() {
        Map<String, PinnedTabTarget> out = new LinkedHashMap<String, PinnedTabTarget>();
        for (Map.Entry<String, PinnedTabTarget> entry : mContainerPinnedTargets.entrySet()) {
            if (entry != null && entry.getValue() != null && entry.getValue().hasValidUrl()) {
                out.put(VeilContainerManager.normalizeContainerId(entry.getKey()), entry.getValue());
            }
        }
        return out;
    }

    public boolean ensureLivePinnedTabBound(String containerId, int tabId) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        for (TabSession t : mTabs) {
            if (t != null && t.id == tabId && cid.equals(t.containerId)) {
                mContainerPinnedTabIds.put(cid, Integer.valueOf(tabId));
                return true;
            }
        }
        return false;
    }

    public TabSession openPinnedUrlInContainer(String containerId, String url) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        PinnedTabTarget persisted = mContainerPinnedTargets.get(cid);
        String targetUrl = (url != null && !url.trim().isEmpty())
            ? url.trim()
            : (persisted != null ? persisted.url : "");
        if (!isValidPinnedTargetUrl(targetUrl)) {
            targetUrl = getHomeUrl();
        }
        TabSession tab = openNewTabInContainer(targetUrl, cid, true);
        if (tab != null) {
            mContainerPinnedTabIds.put(cid, Integer.valueOf(tab.id));
            if ((persisted == null || !persisted.hasValidUrl()) && isValidPinnedTargetUrl(tab.url)) {
                mContainerPinnedTargets.put(cid, new PinnedTabTarget(tab.url, tab.title));
                savePersistedPinnedTargets();
            }
        }
        return tab;
    }

    private void syncPinnedTargetIfTabBound(TabSession tab) {
        if (tab == null) return;
        String cid = VeilContainerManager.normalizeContainerId(tab.containerId);
        Integer boundId = mContainerPinnedTabIds.get(cid);
        if (boundId == null || boundId.intValue() != tab.id) return;
        if (!isValidPinnedTargetUrl(tab.url)) return;

        PinnedTabTarget existing = mContainerPinnedTargets.get(cid);
        String candidateUrl = tab.url.trim();
        if (!isRealWebPageUrl(candidateUrl) && existing != null && isRealWebPageUrl(existing.url)) {
            return;
        }
        String candidateTitle = (tab.title != null && !tab.title.trim().isEmpty())
            ? tab.title.trim()
            : (existing != null && urlsMatchForBookmark(existing.url, candidateUrl) ? existing.title : "");
        PinnedTabTarget next = new PinnedTabTarget(candidateUrl, candidateTitle);
        if (!next.equals(existing)) {
            mContainerPinnedTargets.put(cid, next);
            savePersistedPinnedTargets();
        }
    }

    public boolean pinTabForContainer(String containerId, int tabId) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        for (TabSession t : mTabs) {
            if (t != null && t.id == tabId && cid.equals(t.containerId)) {
                mContainerPinnedTabIds.put(cid, Integer.valueOf(tabId));
                if (isValidPinnedTargetUrl(t.url)) {
                    mContainerPinnedTargets.put(cid, new PinnedTabTarget(t.url, t.title));
                    savePersistedPinnedTargets();
                }
                return true;
            }
        }
        return false;
    }

    public boolean unpinTabForContainer(String containerId) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        boolean removedId = mContainerPinnedTabIds.remove(cid) != null;
        boolean removedTarget = mContainerPinnedTargets.remove(cid) != null;
        if (removedTarget) {
            savePersistedPinnedTargets();
        }
        return removedId || removedTarget;
    }

    public static ContainerCapsuleClickPlan resolveContainerCapsuleClickPlan(
        List<TabSession> tabs,
        TabSession activeTab,
        String targetContainerId,
        String currentHost,
        String effectiveHomeUrl
    ) {
        return resolveContainerCapsuleClickPlan(
            tabs, activeTab, targetContainerId, currentHost, effectiveHomeUrl, null, null
        );
    }

    public static ContainerCapsuleClickPlan resolveContainerCapsuleClickPlan(
        List<TabSession> tabs,
        TabSession activeTab,
        String targetContainerId,
        String currentHost,
        String effectiveHomeUrl,
        Map<String, Integer> pinnedTabIds
    ) {
        return resolveContainerCapsuleClickPlan(
            tabs, activeTab, targetContainerId, currentHost, effectiveHomeUrl, pinnedTabIds, null
        );
    }

    public static ContainerCapsuleClickPlan resolveContainerCapsuleClickPlan(
        List<TabSession> tabs,
        TabSession activeTab,
        String targetContainerId,
        String currentHost,
        String effectiveHomeUrl,
        Map<String, Integer> pinnedTabIds,
        Map<String, PinnedTabTarget> pinnedTargets
    ) {
        String targetCid = VeilContainerManager.normalizeContainerId(targetContainerId);
        // Priority 1: Live bound pinned tab in memory
        TabSession pinnedTab = resolveValidPinnedTab(tabs, targetCid, pinnedTabIds);
        if (pinnedTab != null) {
            if (activeTab != null && activeTab.id == pinnedTab.id) {
                return new ContainerCapsuleClickPlan(
                    ContainerCapsuleClickPlan.Action.ALREADY_ACTIVE,
                    pinnedTab.id
                );
            }
            return new ContainerCapsuleClickPlan(
                ContainerCapsuleClickPlan.Action.SWITCH_PINNED_TAB,
                pinnedTab.id
            );
        }
        // Priority 2: Persisted pinned target (re-match open tab by URL/host, or open target URL in new tab)
        PinnedTabTarget persistedTarget = pinnedTargets != null ? pinnedTargets.get(targetCid) : null;
        if (persistedTarget != null && persistedTarget.hasValidUrl()) {
            TabSession matched = findMatchingTabForPinnedTarget(tabs, targetCid, persistedTarget);
            if (matched != null) {
                if (activeTab != null && activeTab.id == matched.id) {
                    return new ContainerCapsuleClickPlan(
                        ContainerCapsuleClickPlan.Action.ALREADY_ACTIVE,
                        matched.id
                    );
                }
                return new ContainerCapsuleClickPlan(
                    ContainerCapsuleClickPlan.Action.SWITCH_PINNED_TAB,
                    matched.id
                );
            }
            return new ContainerCapsuleClickPlan(
                ContainerCapsuleClickPlan.Action.OPEN_PINNED_URL_NEW_TAB,
                -1,
                persistedTarget.url
            );
        }
        // Priority 3: Standard smart container switching
        String activeCid = activeTab != null ? activeTab.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;
        if (targetCid.equals(activeCid)) {
            return new ContainerCapsuleClickPlan(
                ContainerCapsuleClickPlan.Action.ALREADY_ACTIVE,
                activeTab != null ? activeTab.id : -1
            );
        }
        boolean currentIsReal = activeTab != null && isRealWebPageUrl(activeTab.url, effectiveHomeUrl);
        String normHost = currentHost != null ? currentHost.trim().toLowerCase(java.util.Locale.ROOT) : "";
        if (currentIsReal && !normHost.isEmpty()) {
            if (tabs != null) {
                TabSession bestSameSite = null;
                for (int i = 0; i < tabs.size(); i++) {
                    TabSession t = tabs.get(i);
                    if (t != null && targetCid.equals(t.containerId)
                        && normHost.equals(VeilCookieManager.extractRegistrableHost(t.url))) {
                        if (bestSameSite == null || t.lastActiveAt >= bestSameSite.lastActiveAt) {
                            bestSameSite = t;
                        }
                    }
                }
                if (bestSameSite != null) {
                    return new ContainerCapsuleClickPlan(
                        ContainerCapsuleClickPlan.Action.SWITCH_SAME_SITE_TAB,
                        bestSameSite.id
                    );
                }
            }
            return new ContainerCapsuleClickPlan(
                ContainerCapsuleClickPlan.Action.OPEN_CURRENT_PAGE_IN_CONTAINER,
                -1
            );
        }
        TabSession bestExisting = selectBestTabForContainer(tabs, targetCid, effectiveHomeUrl);
        if (bestExisting != null) {
            return new ContainerCapsuleClickPlan(
                ContainerCapsuleClickPlan.Action.SWITCH_EXISTING_TAB,
                bestExisting.id
            );
        }
        return new ContainerCapsuleClickPlan(
            ContainerCapsuleClickPlan.Action.OPEN_CONTAINER_HOME,
            -1
        );
    }

    public boolean containerHasLiveCookiesForUrl(String containerId, String url, String registrableHost) {
        if (mContainerManager == null) return false;
        if (mGeckoRuntime != null && registrableHost != null && !registrableHost.trim().isEmpty()) {
            if (mGeckoRuntime.hasCachedMeaningfulCookies(containerId, registrableHost)) {
                return true;
            }
        }
        try {
            CookieManager cm = VeilContainerManager.getCookieManagerForContainer(containerId);
            if (cm == null) return false;
            if (url != null && !url.trim().isEmpty()) {
                String c1 = cm.getCookie(url);
                if (VeilCookieManager.hasMeaningfulSessionCookie(c1)) return true;
            }
            if (registrableHost != null && !registrableHost.trim().isEmpty()) {
                String c2 = cm.getCookie("https://" + registrableHost.trim() + "/");
                if (VeilCookieManager.hasMeaningfulSessionCookie(c2)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static List<VeilContainerManager.Container> resolveVisibleStripContainers(
        List<VeilContainerManager.Container> allContainers,
        List<TabSession> tabs,
        String activeContainerId,
        String currentUrl,
        String currentHost,
        String effectiveHomeUrl,
        List<BrowserDataStore.EntryItem> bookmarks,
        VeilCookieManager cookieManager,
        VeilKeepAliveManager keepAliveManager,
        Set<String> liveCookieContainerIds
    ) {
        if (allContainers == null || allContainers.isEmpty()) {
            return Collections.emptyList();
        }
        String normActiveId = VeilContainerManager.normalizeContainerId(activeContainerId);
        boolean isRealPage = isRealWebPageUrl(currentUrl, effectiveHomeUrl);
        String normHost = currentHost != null ? currentHost.trim().toLowerCase(Locale.ROOT) : "";

        if (!isRealPage || normHost.isEmpty()) {
            // Homepage / blank page: show ALL containers (active container first, then remaining)
            List<VeilContainerManager.Container> prioritized = new ArrayList<VeilContainerManager.Container>();
            List<VeilContainerManager.Container> others = new ArrayList<VeilContainerManager.Container>();
            for (int i = 0; i < allContainers.size(); i++) {
                VeilContainerManager.Container c = allContainers.get(i);
                if (c == null) continue;
                if (normActiveId.equals(c.id)) {
                    prioritized.add(c);
                } else {
                    others.add(c);
                }
            }
            List<VeilContainerManager.Container> out = new ArrayList<VeilContainerManager.Container>(allContainers.size());
            out.addAll(prioritized);
            out.addAll(others);
            return out;
        }

        // Real webpage: ONLY show active container + containers having an account/record for normHost
        Set<String> openSameSiteCids = new HashSet<String>();
        if (tabs != null) {
            for (int i = 0; i < tabs.size(); i++) {
                TabSession t = tabs.get(i);
                if (t != null && normHost.equals(VeilCookieManager.extractRegistrableHost(t.url))) {
                    openSameSiteCids.add(t.containerId);
                }
            }
        }

        Set<String> bookmarkBoundCids = new HashSet<String>();
        if (bookmarks != null) {
            for (int i = 0; i < bookmarks.size(); i++) {
                BrowserDataStore.EntryItem bm = bookmarks.get(i);
                if (bm != null && bm.containerId != null && !bm.containerId.trim().isEmpty()
                        && normHost.equals(VeilCookieManager.extractRegistrableHost(bm.url))) {
                    bookmarkBoundCids.add(VeilContainerManager.normalizeContainerId(bm.containerId));
                }
            }
        }

        Set<String> keepAliveCids = new HashSet<String>();
        if (keepAliveManager != null) {
            List<VeilKeepAliveManager.KeepAliveRule> rules = keepAliveManager.listRules();
            if (rules != null) {
                for (int i = 0; i < rules.size(); i++) {
                    VeilKeepAliveManager.KeepAliveRule r = rules.get(i);
                    if (r != null && normHost.equals(r.host)) {
                        keepAliveCids.add(r.containerId);
                    }
                }
            }
        }

        boolean liveCookiesProbed = (liveCookieContainerIds != null);
        List<VeilContainerManager.Container> prioritized = new ArrayList<VeilContainerManager.Container>();
        List<VeilContainerManager.Container> others = new ArrayList<VeilContainerManager.Container>();
        for (int i = 0; i < allContainers.size(); i++) {
            VeilContainerManager.Container c = allContainers.get(i);
            if (c == null) continue;
            boolean isActive = normActiveId.equals(c.id);
            boolean hasOpenTab = openSameSiteCids.contains(c.id);
            boolean hasLiveCookie = liveCookiesProbed && liveCookieContainerIds.contains(c.id);
            boolean hasBookmark = bookmarkBoundCids.contains(c.id);
            boolean hasKeepAlive = keepAliveCids.contains(c.id);
            boolean hasSnapshot = !hasOpenTab && !hasLiveCookie && !hasBookmark && !hasKeepAlive
                && cookieManager != null && !cookieManager.listSnapshots(c.id, normHost).isEmpty();
            // Self-healing: when live cookies were probed and no tab/bookmark/keep-alive/snapshot/liveCookie
            // exists, stale knownSiteHosts alone must NOT keep a non-active container visible.
            boolean hasKnownHostFallback = !liveCookiesProbed && c.hasKnownSiteHost(normHost);

            if (isActive || hasOpenTab || hasLiveCookie || hasBookmark || hasKeepAlive || hasSnapshot || hasKnownHostFallback) {
                if (isActive || hasOpenTab) {
                    prioritized.add(c);
                } else {
                    others.add(c);
                }
            }
        }

        List<VeilContainerManager.Container> out = new ArrayList<VeilContainerManager.Container>(prioritized.size() + others.size());
        out.addAll(prioritized);
        out.addAll(others);
        return out;
    }

    public List<VeilContainerManager.Container> getVisibleAccountStripContainers() {
        if (mContainerManager == null) return Collections.emptyList();
        List<VeilContainerManager.Container> all = mContainerManager.listContainers();
        TabSession active = mActiveTab;
        String activeId = active != null ? active.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;
        String currentUrl = active != null ? active.url : "";
        String currentHost = getCurrentRegistrableHost();
        Set<String> liveCookieCids = null;
        if (isRealWebPageUrl(currentUrl) && currentHost != null && !currentHost.isEmpty()) {
            liveCookieCids = new HashSet<String>();
            for (int i = 0; i < all.size(); i++) {
                VeilContainerManager.Container c = all.get(i);
                if (c != null && containerHasLiveCookiesForUrl(c.id, currentUrl, currentHost)) {
                    liveCookieCids.add(c.id);
                }
            }
        }
        List<BrowserDataStore.EntryItem> bookmarks = mDataStore != null ? mDataStore.loadBookmarks() : null;
        // Lazily prune stale knownSiteHosts on containers that no longer hold live meaningful cookies,
        // bookmarks, keep-alive rules, or cookie snapshots for currentHost.
        if (liveCookieCids != null && currentHost != null && !currentHost.isEmpty()) {
            for (int i = 0; i < all.size(); i++) {
                VeilContainerManager.Container c = all.get(i);
                if (c == null || !c.hasKnownSiteHost(currentHost)) continue;
                if (liveCookieCids.contains(c.id)) continue;
                boolean hasStrongBinding = false;
                if (bookmarks != null) {
                    for (int b = 0; b < bookmarks.size(); b++) {
                        BrowserDataStore.EntryItem bm = bookmarks.get(b);
                        if (bm != null && c.id.equals(VeilContainerManager.normalizeContainerId(bm.containerId))
                            && currentHost.equals(VeilCookieManager.extractRegistrableHost(bm.url))) {
                            hasStrongBinding = true;
                            break;
                        }
                    }
                }
                if (!hasStrongBinding && mKeepAliveManager != null) {
                    List<VeilKeepAliveManager.KeepAliveRule> rules = mKeepAliveManager.listRules();
                    if (rules != null) {
                        for (int r = 0; r < rules.size(); r++) {
                            VeilKeepAliveManager.KeepAliveRule rule = rules.get(r);
                            if (rule != null && c.id.equals(rule.containerId) && currentHost.equals(rule.host)) {
                                hasStrongBinding = true;
                                break;
                            }
                        }
                    }
                }
                if (!hasStrongBinding && mVeilCookieManager != null
                    && !mVeilCookieManager.listSnapshots(c.id, currentHost).isEmpty()) {
                    hasStrongBinding = true;
                }
                if (!hasStrongBinding) {
                    mContainerManager.removeKnownSiteHost(c.id, currentHost);
                }
            }
            all = mContainerManager.listContainers();
        }
        return resolveVisibleStripContainers(
            all,
            mTabs,
            activeId,
            currentUrl,
            currentHost,
            getHomeUrl(),
            bookmarks,
            mVeilCookieManager,
            mKeepAliveManager,
            liveCookieCids
        );
    }

    public int countKeepAliveRulesForHost(String containerId, String urlOrHost) {
        if (mKeepAliveManager == null) return 0;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        String reg = VeilCookieManager.extractRegistrableHost(urlOrHost);
        if (reg.isEmpty() && urlOrHost != null) {
            reg = urlOrHost.trim().toLowerCase(Locale.ROOT);
        }
        if (reg.isEmpty()) return 0;
        int count = 0;
        List<VeilKeepAliveManager.KeepAliveRule> rules = mKeepAliveManager.listRules();
        if (rules != null) {
            for (int i = 0; i < rules.size(); i++) {
                VeilKeepAliveManager.KeepAliveRule r = rules.get(i);
                if (r != null && cid.equals(r.containerId) && reg.equals(r.host)) {
                    count++;
                }
            }
        }
        return count;
    }

    public int clearSiteDataForContainerHost(
        String containerId,
        String url,
        String registrableHost,
        boolean removeKeepAliveRules
    ) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        String reg = (registrableHost != null && !registrableHost.trim().isEmpty())
            ? registrableHost.trim().toLowerCase(Locale.ROOT)
            : VeilCookieManager.extractRegistrableHost(url);
        int clearedCookies = VeilCookieManager.clearSiteCookies(cid, url, reg);
        VeilCookieManager.clearSiteWebStorage(cid, url, reg);
        if (mGeckoRuntime != null) {
            if (!reg.isEmpty()) {
                mGeckoRuntime.clearCookiesAsync(cid, reg, new VeilGeckoRuntime.CookieOpCallback() {
                    @Override
                    public void onComplete(boolean ok, int count, String error) {}
                });
                mGeckoRuntime.clearSiteStorageFromHost(reg);
            }
        }
        if (mContainerManager != null) {
            if (!reg.isEmpty()) mContainerManager.removeKnownSiteHost(cid, reg);
            if (url != null && !url.isEmpty()) mContainerManager.removeKnownSiteHost(cid, url);
        }
        if (removeKeepAliveRules && mKeepAliveManager != null && !reg.isEmpty()) {
            List<VeilKeepAliveManager.KeepAliveRule> rules = mKeepAliveManager.listRules();
            if (rules != null) {
                for (int i = 0; i < rules.size(); i++) {
                    VeilKeepAliveManager.KeepAliveRule r = rules.get(i);
                    if (r != null && cid.equals(r.containerId) && reg.equals(r.host)) {
                        mKeepAliveManager.deleteRule(r.id);
                    }
                }
            }
        }
        return clearedCookies;
    }

    /**
     * Records {@code urlOrHost} as a known site host for {@code containerId}, refreshes
     * {@link VeilGeckoRuntime}'s live cookie stats cache, and notifies the UI strip to update.
     */
    public void notifyCookieInjectionCompleted(String containerId, String urlOrHost) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        if (mContainerManager != null && urlOrHost != null && !urlOrHost.trim().isEmpty()) {
            mContainerManager.recordKnownSiteHost(cid, urlOrHost);
        }
        if (mGeckoRuntime != null && !mIncognitoMode && urlOrHost != null && !urlOrHost.trim().isEmpty()) {
            mGeckoRuntime.refreshContainerCookieStatsAsync(cid, urlOrHost, new Runnable() {
                @Override
                public void run() {
                    if (mListener != null && mActiveTab != null) {
                        mListener.onUrlChanged(mActiveTab.url, mActiveTab.title);
                    }
                }
            });
        } else if (mListener != null && mActiveTab != null) {
            mListener.onUrlChanged(mActiveTab.url, mActiveTab.title);
        }
    }

    public List<VeilContainerManager.Container> getHiddenAccountStripContainers() {
        if (mContainerManager == null) return Collections.emptyList();
        List<VeilContainerManager.Container> all = mContainerManager.listContainers();
        List<VeilContainerManager.Container> visible = getVisibleAccountStripContainers();
        if (visible.size() >= all.size()) {
            return Collections.emptyList();
        }
        Set<String> visibleIds = new HashSet<String>(visible.size());
        for (int i = 0; i < visible.size(); i++) {
            visibleIds.add(visible.get(i).id);
        }
        List<VeilContainerManager.Container> hidden = new ArrayList<VeilContainerManager.Container>();
        for (int i = 0; i < all.size(); i++) {
            VeilContainerManager.Container c = all.get(i);
            if (c != null && !visibleIds.contains(c.id)) {
                hidden.add(c);
            }
        }
        return hidden;
    }

    public static final class BookmarkOpenPlan {
        public enum Action {
            SWITCH_EXISTING_TAB,
            LOAD_IN_CURRENT_TAB,
            REUSE_CONTAINER_HOME_TAB,
            OPEN_NEW_TAB_IN_CONTAINER
        }
        public final Action action;
        public final int targetTabId;
        public final String targetContainerId;

        public BookmarkOpenPlan(Action action, int targetTabId, String targetContainerId) {
            this.action = action;
            this.targetTabId = targetTabId;
            this.targetContainerId = targetContainerId != null ? targetContainerId : "";
        }
    }

    public static BookmarkOpenPlan resolveBookmarkOpenPlan(
        List<TabSession> tabs,
        TabSession activeTab,
        String url,
        String boundContainerId,
        boolean boundContainerExists,
        boolean chromeLockedByAgent,
        int agentBoundTabId,
        String effectiveHomeUrl
    ) {
        String cid = boundContainerId != null ? boundContainerId.trim() : "";
        if (!cid.isEmpty() && boundContainerExists) {
            if (tabs != null) {
                TabSession matched = null;
                for (int i = 0; i < tabs.size(); i++) {
                    TabSession t = tabs.get(i);
                    if (t != null && cid.equals(t.containerId) && urlsMatchForBookmark(t.url, url)) {
                        if (matched == null || t.lastActiveAt >= matched.lastActiveAt) {
                            matched = t;
                        }
                    }
                }
                if (matched != null) {
                    return new BookmarkOpenPlan(BookmarkOpenPlan.Action.SWITCH_EXISTING_TAB, matched.id, cid);
                }
            }
            if (activeTab != null && cid.equals(activeTab.containerId) && !chromeLockedByAgent) {
                return new BookmarkOpenPlan(BookmarkOpenPlan.Action.LOAD_IN_CURRENT_TAB, activeTab.id, cid);
            }
            if (tabs != null) {
                TabSession reuseHome = null;
                for (int i = 0; i < tabs.size(); i++) {
                    TabSession t = tabs.get(i);
                    if (t != null && cid.equals(t.containerId)
                        && t.id != agentBoundTabId
                        && !isRealWebPageUrl(t.url, effectiveHomeUrl)) {
                        if (reuseHome == null || t.lastActiveAt >= reuseHome.lastActiveAt) {
                            reuseHome = t;
                        }
                    }
                }
                if (reuseHome != null) {
                    return new BookmarkOpenPlan(BookmarkOpenPlan.Action.REUSE_CONTAINER_HOME_TAB, reuseHome.id, cid);
                }
            }
            return new BookmarkOpenPlan(BookmarkOpenPlan.Action.OPEN_NEW_TAB_IN_CONTAINER, -1, cid);
        }

        String curCid = activeTab != null ? activeTab.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;
        if (activeTab != null && !chromeLockedByAgent) {
            return new BookmarkOpenPlan(BookmarkOpenPlan.Action.LOAD_IN_CURRENT_TAB, activeTab.id, curCid);
        }
        return new BookmarkOpenPlan(BookmarkOpenPlan.Action.OPEN_NEW_TAB_IN_CONTAINER, -1, curCid);
    }

    public void openBookmarkUrl(String url, String containerId) {
        if (url == null || url.trim().isEmpty()) return;
        final String finalUrl = normalizeUrl(url);
        String cid = containerId != null ? containerId.trim() : "";
        boolean exists = !cid.isEmpty() && mContainerManager != null && mContainerManager.hasContainer(cid);
        boolean chromeLocked = getControlMode() != AgentOverlayView.MODE_HUMAN
            && mActiveTab != null && isTabDrivenByAgent(mActiveTab.id);
        BookmarkOpenPlan plan = resolveBookmarkOpenPlan(
            mTabs,
            mActiveTab,
            finalUrl,
            cid,
            exists,
            chromeLocked,
            mAgentBoundTabId,
            getHomeUrl()
        );
        switch (plan.action) {
            case SWITCH_EXISTING_TAB:
                switchToTab(plan.targetTabId);
                break;
            case LOAD_IN_CURRENT_TAB:
                loadUrl(finalUrl, true);
                break;
            case REUSE_CONTAINER_HOME_TAB: {
                final TabSession reuseTab = getTabById(plan.targetTabId);
                if (reuseTab != null) {
                    if (reuseTab.pendingLazyLoad) {
                        reuseTab.pendingLazyLoad = false;
                        reuseTab.url = finalUrl;
                        reuseTab.title = finalUrl;
                    }
                    switchToTabInternal(reuseTab.id, new Runnable() {
                        @Override
                        public void run() {
                            loadUrlWithTab(reuseTab, finalUrl, true);
                        }
                    });
                } else {
                    openNewTabInContainer(finalUrl, plan.targetContainerId, true);
                }
                break;
            }
            case OPEN_NEW_TAB_IN_CONTAINER:
            default:
                openNewTabInContainer(finalUrl, plan.targetContainerId, true);
                break;
        }
    }

    public TabSession findTabByContainerAndHost(String containerId, String registrableHost) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        if (registrableHost == null || registrableHost.trim().isEmpty()) {
            return null;
        }
        String normHost = registrableHost.trim().toLowerCase(java.util.Locale.ROOT);
        // Prefer active tab if it already matches, then most recently visited in mTabHistory
        if (mActiveTab != null && cid.equals(mActiveTab.containerId)
            && normHost.equals(VeilCookieManager.extractRegistrableHost(mActiveTab.url))) {
            return mActiveTab;
        }
        for (int i = mTabHistory.size() - 1; i >= 0; i--) {
            int tid = mTabHistory.get(i);
            for (TabSession t : mTabs) {
                if (t != null && t.id == tid && cid.equals(t.containerId)
                    && normHost.equals(VeilCookieManager.extractRegistrableHost(t.url))) {
                    return t;
                }
            }
        }
        for (TabSession t : mTabs) {
            if (t != null && cid.equals(t.containerId)
                && normHost.equals(VeilCookieManager.extractRegistrableHost(t.url))) {
                return t;
            }
        }
        return null;
    }

    public boolean hasTabInContainerForHost(String containerId, String registrableHost) {
        return findTabByContainerAndHost(containerId, registrableHost) != null;
    }

    public VeilContainerManager.Container getActiveContainer() {
        String cid = mActiveTab != null ? mActiveTab.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;
        return mContainerManager != null ? mContainerManager.resolveContainer(cid) : null;
    }

    public VeilContainerManager.Container getContainerForTab(TabSession tab) {
        String cid = tab != null ? tab.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;
        return mContainerManager != null ? mContainerManager.resolveContainer(cid) : null;
    }

    public VeilContainerEnv.Profile getProfileForTab(TabSession tab) {
        if (mContainerManager != null) {
            return mContainerManager.getProfileOrDefault(tab != null ? tab.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID);
        }
        return mContainerEnv != null ? mContainerEnv : VeilContainerEnv.NATIVE;
    }

    public int countTabsInContainer(String containerId) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        int count = 0;
        for (TabSession t : mTabs) {
            if (t != null && cid.equals(t.containerId)) {
                count++;
            }
        }
        return count;
    }

    private void notifyActiveContainerChanged() {
        if (mListener != null) {
            mListener.onActiveContainerChanged(getActiveContainer());
        }
    }

    // =========================================================================
    // Tab Management
    // =========================================================================

    public TabSession createNewTab(String initialUrl, boolean switchToIt) {
        return createTabInternal(initialUrl, switchToIt, true, mIsDesktopMode, VeilContainerManager.DEFAULT_CONTAINER_ID);
    }

    public TabSession createNewTabBlank(boolean switchToIt) {
        return createTabInternal(null, switchToIt, false, mIsDesktopMode, VeilContainerManager.DEFAULT_CONTAINER_ID);
    }

    public TabSession openNewTabInContainer(String initialUrl, String containerId) {
        return openNewTabInContainer(initialUrl, containerId, true);
    }

    public TabSession openNewTabInContainer(String initialUrl, String containerId, boolean switchToIt) {
        return openNewTabInContainerEager(initialUrl, containerId, switchToIt);
    }

    public TabSession openNewTabInContainerEager(final String initialUrl, final String containerId, final boolean switchToIt) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final TabSession[] resultRef = new TabSession[1];
            final RuntimeException[] errRef = new RuntimeException[1];
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        resultRef[0] = openNewTabInContainerEagerOnMain(initialUrl, containerId, switchToIt);
                    } catch (RuntimeException re) {
                        errRef[0] = re;
                    } catch (Throwable t) {
                        errRef[0] = new RuntimeException(t);
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try {
                latch.await(2500L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (errRef[0] != null) {
                throw errRef[0];
            }
            return resultRef[0];
        }
        return openNewTabInContainerEagerOnMain(initialUrl, containerId, switchToIt);
    }

    private TabSession openNewTabInContainerEagerOnMain(String initialUrl, String containerId, boolean switchToIt) {
        VeilContainerManager.Container container = mContainerManager != null
            ? mContainerManager.resolveContainer(containerId)
            : null;
        String resolvedId = container != null ? container.id : VeilContainerManager.DEFAULT_CONTAINER_ID;
        boolean desktop = (container != null && container.profile != null && container.profile.desktop)
            || mIsDesktopMode;
        String raw = initialUrl != null ? initialUrl.trim() : "";
        String targetUrl;
        if (raw.isEmpty()) {
            targetUrl = getHomeUrl();
        } else if ("about:blank".equalsIgnoreCase(raw)) {
            targetUrl = "about:blank";
        } else {
            targetUrl = normalizeUrl(raw);
        }
        return createTabInternal(targetUrl, switchToIt, true, desktop, resolvedId);
    }

    private TabSession allocateTab(
        String initialUrl,
        String initialTitle,
        boolean desktopMode,
        boolean pendingLazyLoad,
        String containerId
    ) {
        int tabId = mNextTabId++;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        WebView wv = new AcidWebView(mContext);
        if (mContainerManager != null) {
            mContainerManager.applyProfileToWebView(wv, cid);
        }
        TabSession tab = new TabSession(tabId, wv, cid);
        tab.isDesktopMode = desktopMode;
        tab.lastActiveAt = nextTouchTimestamp();
        if (initialUrl != null) {
            tab.url = initialUrl;
        }
        if (initialTitle != null) {
            tab.title = initialTitle;
        }
        tab.pendingLazyLoad = pendingLazyLoad;
        configureWebView(tab);

        mTabs.add(tab);
        mWebViewContainer.addView(wv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));
        wv.setVisibility(android.view.View.INVISIBLE);
        return tab;
    }

    private TabSession createEmptyGeckoPopupTab(String containerId, boolean switchToIt) {
        VeilContainerManager.Container container = mContainerManager != null
            ? mContainerManager.resolveContainer(containerId)
            : null;
        String resolvedId = container != null ? container.id : VeilContainerManager.DEFAULT_CONTAINER_ID;
        boolean desktop = (container != null && container.profile != null && container.profile.desktop)
            || mIsDesktopMode;
        TabSession tab = createTabInternal("about:blank", switchToIt, false, desktop, resolvedId);
        if (tab != null) {
            tab.usingGecko = true;
            tab.url = "";
        }
        return tab;
    }

    private TabSession createTabInternal(
        final String initialUrl,
        boolean switchToIt,
        final boolean loadInitialPage,
        boolean initialDesktopMode,
        String containerId
    ) {
        final TabSession prevActive = mActiveTab;
        final TabSession tab = allocateTab(
            !loadInitialPage ? "about:blank" : null,
            null,
            initialDesktopMode,
            false,
            containerId
        );
        final int tabId = tab.id;
        final WebView wv = tab.webView;

        try {
            final Runnable loadAction = new Runnable() {
                @Override
                public void run() {
                    if (!loadInitialPage) return;
                    String targetUrl = (initialUrl != null && !initialUrl.isEmpty()) ? initialUrl : getHomeUrl();
                    tab.url = targetUrl;
                    if (initialUrl != null && !initialUrl.isEmpty()) {
                        loadUrlWithTab(tab, targetUrl, true);
                    } else {
                        loadWebViewUrlWithVeilHeaders(tab, wv, targetUrl);
                    }
                }
            };

            if (switchToIt || mActiveTab == null) {
                switchToTabInternal(tabId, loadAction);
            } else {
                syncAllTabWebViewPolicies();
                loadAction.run();
            }

            if (mListener != null) {
                mListener.onTabsChanged(mTabs.size(), mActiveTab != null ? mActiveTab.id : -1);
            }
            schedulePersistTabSession();
            return tab;
        } catch (Throwable t) {
            rollbackFailedTabCreation(tab, prevActive);
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            throw new RuntimeException("Failed to create tab", t);
        }
    }

    private void rollbackFailedTabCreation(TabSession failedTab, TabSession prevActive) {
        if (failedTab == null) return;
        try {
            if (mAgentBoundTabId == failedTab.id) {
                mAgentBoundTabId = -1;
            }
            if (failedTab.pinchZoom != null) {
                failedTab.pinchZoom.detach();
                failedTab.pinchZoom = null;
            }
            removeVeilScriptHandler(failedTab);
            if (mUserscriptManager != null && failedTab.webView != null) {
                mUserscriptManager.detachFromWebView(failedTab.webView);
            }
            if (mExtensionRuntime != null && failedTab.webView != null) {
                mExtensionRuntime.detachFromWebView(failedTab.webView);
            }
            cancelPendingPermissionsForTab(failedTab);
            if (failedTab.geckoSession != null) {
                if (mGeckoPromptHelper != null) {
                    mGeckoPromptHelper.dismissPromptsForSession(failedTab.geckoSession);
                }
                if (mGeckoView != null && mGeckoView.getSession() == failedTab.geckoSession) {
                    try { mGeckoView.releaseSession(); } catch (Throwable ignored) {}
                }
                if (mGeckoExtManager != null) {
                    mGeckoExtManager.setTabActive(failedTab.geckoSession, false);
                }
                try { failedTab.geckoSession.close(); } catch (Throwable ignored) {}
                failedTab.geckoSession = null;
            }
            failedTab.geckoSessionOpen = false;
            if (failedTab.webView != null) {
                if (mWebViewContainer != null) {
                    mWebViewContainer.removeView(failedTab.webView);
                }
                failedTab.webView.stopLoading();
                failedTab.webView.destroy();
            }
            mTabs.remove(failedTab);
            mTabHistory.remove(Integer.valueOf(failedTab.id));
            removePinnedTabById(mContainerPinnedTabIds, failedTab.id);
            if (mActiveTab == failedTab) {
                TabSession fallback = (prevActive != null && mTabs.contains(prevActive))
                    ? prevActive
                    : (!mTabs.isEmpty() ? mTabs.get(0) : null);
                mActiveTab = fallback;
                syncActiveRenderSurface();
            }
            if (mListener != null) {
                mListener.onTabsChanged(mTabs.size(), mActiveTab != null ? mActiveTab.id : -1);
            }
        } catch (Throwable ignored) {}
    }

    public static boolean isBlankTabUrl(String url) {
        if (url == null) return true;
        String trimmed = url.trim();
        return trimmed.isEmpty() || "about:blank".equalsIgnoreCase(trimmed);
    }

    public static boolean isBlankZombieTabCandidate(
        TabSession tab,
        int activeTabId,
        int agentBoundTabId,
        int totalTabCount
    ) {
        if (tab == null || totalTabCount <= 1) return false;
        if (tab.id == activeTabId || tab.id == agentBoundTabId) return false;
        if (tab.isLoading) return false;
        return isBlankTabUrl(tab.url);
    }

    public List<Integer> cleanupBlankZombieTabs() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final List<Integer>[] resRef = new List[1];
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        resRef[0] = cleanupBlankZombieTabsOnMain();
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try {
                latch.await(2000L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return resRef[0] != null ? resRef[0] : Collections.<Integer>emptyList();
        }
        return cleanupBlankZombieTabsOnMain();
    }

    private List<Integer> cleanupBlankZombieTabsOnMain() {
        List<Integer> closedIds = new ArrayList<Integer>();
        List<TabSession> snapshot = new ArrayList<TabSession>(mTabs);
        int activeId = mActiveTab != null ? mActiveTab.id : -1;
        for (TabSession t : snapshot) {
            if (isBlankZombieTabCandidate(t, activeId, mAgentBoundTabId, mTabs.size())) {
                if (closeTab(t.id)) {
                    closedIds.add(t.id);
                }
            }
        }
        return closedIds;
    }

    public static TabSession findReusableTabInContainer(
        List<TabSession> tabs,
        TabSession activeTab,
        String containerId,
        int agentBoundTabId,
        Map<String, Integer> pinnedTabIds
    ) {
        if (tabs == null || tabs.isEmpty()) return null;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        if (activeTab != null && cid.equals(VeilContainerManager.normalizeContainerId(activeTab.containerId))) {
            return activeTab;
        }
        if (agentBoundTabId > 0) {
            for (TabSession t : tabs) {
                if (t != null && t.id == agentBoundTabId
                    && cid.equals(VeilContainerManager.normalizeContainerId(t.containerId))) {
                    return t;
                }
            }
        }
        TabSession pinned = resolveValidPinnedTab(tabs, cid, pinnedTabIds);
        if (pinned != null) {
            return pinned;
        }
        TabSession bestNonBlank = null;
        TabSession bestFallback = null;
        for (TabSession t : tabs) {
            if (t == null || !cid.equals(VeilContainerManager.normalizeContainerId(t.containerId))) continue;
            if (!isBlankTabUrl(t.url)) {
                if (bestNonBlank == null || t.lastActiveAt >= bestNonBlank.lastActiveAt) {
                    bestNonBlank = t;
                }
            } else if (bestFallback == null || t.lastActiveAt >= bestFallback.lastActiveAt) {
                bestFallback = t;
            }
        }
        return bestNonBlank != null ? bestNonBlank : bestFallback;
    }

    public TabSession findReusableTabInContainer(String containerId) {
        return findReusableTabInContainer(mTabs, mActiveTab, containerId, mAgentBoundTabId, mContainerPinnedTabIds);
    }

    private void ensureTabLoaded(final TabSession tab) {
        if (tab == null || !tab.pendingLazyLoad || tab.webView == null) return;
        tab.pendingLazyLoad = false;
        final String targetUrl = (tab.url != null && !tab.url.isEmpty()) ? tab.url : getHomeUrl();
        tab.url = targetUrl;
        if (tab.title == null || tab.title.isEmpty()) {
            tab.title = targetUrl;
        }
        if (shouldRenderInGecko(targetUrl)) {
            tab.usingGecko = true;
            if (tab == mActiveTab) {
                syncActiveRenderSurface();
            }
            openGeckoTabSession(tab, new Runnable() {
                @Override
                public void run() {
                    if (tab == mActiveTab) {
                        syncActiveRenderSurface();
                    }
                    if (tab.geckoSession != null && targetUrl.equals(tab.url)) {
                        tab.geckoSession.loadUri(targetUrl);
                    }
                }
            });
            return;
        }
        tab.usingGecko = false;
        if (tab == mActiveTab) {
            syncActiveRenderSurface();
        }
        syncGoogleAuthCompatForTargetUrl(tab, targetUrl);
        loadWebViewUrlWithVeilHeaders(tab, tab.webView, targetUrl);
    }

    private boolean shouldRenderInGecko(String url) {
        if (url == null) return false;
        String u = url.trim();
        if (u.isEmpty() || "about:blank".equalsIgnoreCase(u) || isHomeUrl(u)) {
            return false;
        }
        String lower = u.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://")
            || lower.startsWith("https://")
            || lower.startsWith("moz-extension:");
    }

    public void suppressTabSessionPersistence() {
        mSuppressTabSessionPersistence = true;
        mMainHandler.removeCallbacks(mPersistTabSessionRunnable);
    }

    private void schedulePersistTabSession() {
        if (mSuppressTabSessionPersistence || mIncognitoMode || mDataStore == null || !mDataStore.isRestoreTabsOnStartup()) {
            return;
        }
        mMainHandler.removeCallbacks(mPersistTabSessionRunnable);
        mMainHandler.postDelayed(mPersistTabSessionRunnable, TAB_SESSION_SAVE_DEBOUNCE_MS);
    }

    public void flushTabSessionNow() {
        mMainHandler.removeCallbacks(mPersistTabSessionRunnable);
        persistTabSessionNow();
    }

    private void persistTabSessionNow() {
        if (mSuppressTabSessionPersistence || mIncognitoMode || mDataStore == null || !mDataStore.isRestoreTabsOnStartup()) {
            return;
        }
        List<TabSession> snapshotTabs = new ArrayList<TabSession>(mTabs);
        if (snapshotTabs.isEmpty()) {
            return;
        }
        TabSession active = mActiveTab;
        int activeId = active != null ? active.id : -1;
        int activeIndex = 0;
        List<TabSessionRepository.SavedTabEntry> entries =
            new ArrayList<TabSessionRepository.SavedTabEntry>(snapshotTabs.size());
        for (int i = 0; i < snapshotTabs.size(); i++) {
            TabSession t = snapshotTabs.get(i);
            if (t == null) continue;
            if (t.id == activeId) {
                activeIndex = entries.size();
            }
            entries.add(new TabSessionRepository.SavedTabEntry(t.url, t.title, t.isDesktopMode, t.containerId));
        }
        mDataStore.saveTabSession(entries, activeIndex);
    }

    public void captureActiveTabSnapshot() {
        if (mActiveTab == null) return;
        final TabSession snapTarget = mActiveTab;
        if (snapTarget.usingGecko && mGeckoView != null) {
            try {
                mGeckoView.capturePixels().accept(new GeckoResult.Consumer<Bitmap>() {
                    @Override
                    public void accept(Bitmap bmp) {
                        if (bmp == null) return;
                        try {
                            float density = mContext.getResources().getDisplayMetrics().density;
                            int thumbW = Math.round(180 * density);
                            int thumbH = Math.round(240 * density);
                            Bitmap thumb = Bitmap.createScaledBitmap(bmp, Math.max(1, thumbW), Math.max(1, thumbH), true);
                            Bitmap prev = snapTarget.snapshot;
                            snapTarget.snapshot = thumb;
                            if (prev != null && prev != thumb && !prev.isRecycled()) {
                                try { prev.recycle(); } catch (Throwable ignored) {}
                            }
                            if (!bmp.isRecycled() && bmp != thumb) {
                                try { bmp.recycle(); } catch (Throwable ignored) {}
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable ignored) {}
            return;
        }
        if (snapTarget.webView == null) return;
        try {
            WebView wv = snapTarget.webView;
            int w = wv.getWidth();
            int h = wv.getHeight();
            if (w > 0 && h > 0) {
                float density = mContext.getResources().getDisplayMetrics().density;
                int thumbW = Math.round(180 * density);
                int thumbH = Math.round(240 * density);
                Bitmap thumb = Bitmap.createBitmap(thumbW, thumbH, Bitmap.Config.RGB_565);
                Canvas canvas = new Canvas(thumb);
                float scale = Math.max((float) thumbW / w, (float) thumbH / h);
                canvas.scale(scale, scale);
                wv.draw(canvas);
                Bitmap prev = snapTarget.snapshot;
                snapTarget.snapshot = thumb;
                if (prev != null && prev != thumb && !prev.isRecycled()) {
                    try { prev.recycle(); } catch (Throwable ignored) {}
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to capture tab thumbnail", e);
        }
    }

    @Override
    public boolean switchToTabForAutomation(int tabId) {
        return switchToTab(tabId);
    }

    public void markTabAutomated(int tabId) {
        if (tabId > 0) {
            mAutomatedTabTimestamps.put(tabId, System.currentTimeMillis());
        }
    }

    public static boolean shouldAutoHandlePromptForTab(
        boolean isForegroundActive,
        long lastAutomatedMs,
        long nowMs
    ) {
        if (!isForegroundActive) {
            return true;
        }
        return lastAutomatedMs > 0L && (nowMs - lastAutomatedMs) <= TAB_AUTOMATED_WINDOW_MS;
    }

    public TabSession findTabByGeckoSession(GeckoSession session) {
        if (session == null) return null;
        for (TabSession t : mTabs) {
            if (t != null && t.geckoSession == session) {
                return t;
            }
        }
        return null;
    }

    public boolean shouldAutoHandleGeckoPrompt(GeckoSession session) {
        if (session == null) return false;
        TabSession tab = findTabByGeckoSession(session);
        if (tab == null) {
            return mActiveTab == null || mActiveTab.geckoSession != session;
        }
        boolean isForeground = (mActiveTab != null && mActiveTab.id == tab.id);
        Long ts = mAutomatedTabTimestamps.get(tab.id);
        return shouldAutoHandlePromptForTab(
            isForeground,
            ts != null ? ts.longValue() : 0L,
            System.currentTimeMillis()
        );
    }

    public VeilGeckoPromptHelper getGeckoPromptHelper() {
        return mGeckoPromptHelper;
    }

    public boolean switchToTab(final int tabId) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final boolean[] okRef = new boolean[] { false };
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        okRef[0] = switchToTabInternal(tabId, null);
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try {
                latch.await(2000L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return okRef[0];
        }
        return switchToTabInternal(tabId, null);
    }

    private boolean switchToTabInternal(int tabId, final Runnable onProxyReady) {
        if (mActiveTab != null && mActiveTab.id == tabId) {
            final TabSession cur = mActiveTab;
            cur.lastActiveAt = nextTouchTimestamp();
            VeilContainerManager.Container c = getContainerForTab(cur);
            if (mProxyManager != null && c != null) {
                mProxyManager.applyForContainer(c, mContainerManager, mTabs, new Runnable() {
                    @Override
                    public void run() {
                        boolean wasPending = cur.pendingLazyLoad;
                        ensureTabLoaded(cur);
                        if (wasPending) {
                            schedulePersistTabSession();
                        }
                        if (onProxyReady != null) onProxyReady.run();
                    }
                });
            } else {
                boolean wasPending = cur.pendingLazyLoad;
                ensureTabLoaded(cur);
                if (wasPending) {
                    schedulePersistTabSession();
                }
                if (onProxyReady != null) onProxyReady.run();
            }
            return true;
        }
        TabSession target = null;
        for (TabSession t : mTabs) {
            if (t.id == tabId) {
                target = t;
                break;
            }
        }
        if (target == null) return false;

        if (isCustomViewShowing()) {
            hideCustomView();
        }

        if (mActiveTab != null) {
            flushContainerCookiesNow(mActiveTab.containerId);
            if (mContainerManager != null && mActiveTab.url != null
                    && (mActiveTab.url.startsWith("http://") || mActiveTab.url.startsWith("https://"))
                    && containerHasLiveCookiesForUrl(
                        mActiveTab.containerId,
                        mActiveTab.url,
                        VeilCookieManager.extractRegistrableHost(mActiveTab.url)
                    )) {
                mContainerManager.recordKnownSiteHost(mActiveTab.containerId, mActiveTab.url);
            }
            if (mActiveTab.pinchZoom != null) {
                mActiveTab.pinchZoom.hideIndicatorNow();
            }
            if (mGeckoPinchZoom != null) {
                mGeckoPinchZoom.hideIndicatorNow();
            }
        }

        captureActiveTabSnapshot();

        try {
            target.webView.onResume();
        } catch (Throwable ignored) {}
        target.lastActiveAt = nextTouchTimestamp();
        mActiveTab = target;
        final TabSession activeTarget = target;
        VeilContainerManager.Container targetContainer = getContainerForTab(activeTarget);
        mContainerEnv = targetContainer != null ? targetContainer.profile : VeilContainerEnv.NATIVE;
        syncAllTabWebViewPolicies();
        syncActiveRenderSurface();
        syncGeckoProxyRoutesAsync();

        if (shouldRenderInGecko(activeTarget.url) || activeTarget.usingGecko) {
            if (mProxyManager != null && targetContainer != null) {
                int localPort = mGeckoRuntime != null
                    ? mGeckoRuntime.getResolvedLocalMixedPort(targetContainer.id)
                    : 0;
                mProxyManager.syncMetadataForGeckoContainer(targetContainer, mTabs, localPort);
            }
            ensureTabLoaded(activeTarget);
            if (activeTarget.usingGecko && !activeTarget.pendingLazyLoad
                && (activeTarget.geckoNeedsRevive
                    || activeTarget.geckoSession == null
                    || !activeTarget.geckoSession.isOpen())) {
                reviveGeckoTabSession(activeTarget, true);
            }
            if (onProxyReady != null) onProxyReady.run();
        } else if (mProxyManager != null && targetContainer != null) {
            mProxyManager.applyForContainer(targetContainer, mContainerManager, mTabs, new Runnable() {
                @Override
                public void run() {
                    ensureTabLoaded(activeTarget);
                    if (onProxyReady != null) onProxyReady.run();
                }
            });
        } else {
            ensureTabLoaded(activeTarget);
            if (onProxyReady != null) onProxyReady.run();
        }

        if (target.usingGecko) {
            syncGeckoPageZoomForTab(target);
        } else if (target.pinchZoom != null && getPageZoomPercentForTab(target, target.url) != 100
            && VeilPinchZoom.isEligibleZoomUrl(target.url)) {
            target.pinchZoom.syncCurrentZoom();
        }

        mTabHistory.remove(Integer.valueOf(tabId));
        mTabHistory.add(tabId);

        if (mOverlayView != null) {
            // mOverlayView sits permanently right above mWebViewContainer and below Tier-0
            // overlays (TabsOverviewView, AgentFloatingView) in mCenterFrame; never bringToFront()
            // here or tab switches will hoist the lock overlay on top of the open Agent drawer.
            mOverlayView.postInvalidateOnAnimation();
        }
        syncExternalAiGlowOnMain();

        if (mListener != null) {
            mListener.onTabsChanged(mTabs.size(), mActiveTab.id);
            mListener.onUrlChanged(mActiveTab.url, mActiveTab.title);
            mListener.onProgressChanged(mActiveTab.progress, mActiveTab.isLoading);
            mListener.onActiveContainerChanged(targetContainer);
        }
        schedulePersistTabSession();
        return true;
    }

    public enum BackNavigationResult {
        HANDLED,
        SWITCHED_AWAY_FROM_AGENT_TAB,
        EXIT_APP
    }

    /**
     * Returns true only when {@code tab} has at least one real non-home page before the current
     * history entry. Leading homepage/blank stack entries never count as navigable Back history.
     */
    public boolean canTabGoBack(TabSession tab) {
        if (tab == null) {
            return false;
        }
        if (tab.usingGecko && tab.geckoSession != null) {
            return tab.geckoCanGoBack;
        }
        if (tab.webView == null || !tab.webView.canGoBack()) {
            return false;
        }
        try {
            WebBackForwardList list = tab.webView.copyBackForwardList();
            if (list == null) {
                return true;
            }
            int limit = Math.min(list.getCurrentIndex(), list.getSize());
            if (limit <= 0) {
                return false;
            }
            List<String> backUrls = new ArrayList<String>(limit);
            for (int i = 0; i < limit; i++) {
                WebHistoryItem item = list.getItemAtIndex(i);
                backUrls.add(item != null ? item.getUrl() : null);
            }
            return TabBackNavigationPolicy.hasRealBackHistory(backUrls, getHomeUrl());
        } catch (Throwable ignored) {
            return true;
        }
    }

    public boolean canTabGoForward(TabSession tab) {
        if (tab == null) return false;
        if (tab.usingGecko && tab.geckoSession != null) {
            return tab.geckoCanGoForward;
        }
        return tab.webView != null && tab.webView.canGoForward();
    }

    public boolean canActiveTabGoForward() {
        return canTabGoForward(mActiveTab);
    }

    public boolean goBackInTab(TabSession tab) {
        if (tab == null) return false;
        if (tab.usingGecko && tab.geckoSession != null) {
            if (tab.geckoCanGoBack) {
                tab.geckoSession.goBack();
                return true;
            }
            return false;
        }
        if (tab.webView != null && canTabGoBack(tab)) {
            tab.webView.goBack();
            return true;
        }
        return false;
    }

    public boolean reloadTab(TabSession tab) {
        if (tab == null) return false;
        if (tab.pendingLazyLoad) {
            ensureTabLoaded(tab);
            return true;
        }
        if (tab.usingGecko) {
            if (tab.geckoNeedsRevive || tab.geckoSession == null || !tab.geckoSession.isOpen()) {
                reviveGeckoTabSession(tab, tab == mActiveTab);
            } else {
                tab.geckoSession.reload();
            }
            return true;
        }
        if (tab.webView != null) {
            tab.webView.reload();
            return true;
        }
        return false;
    }

    public void goBackActiveTab() {
        TabSession tab = mActiveTab;
        if (tab == null) return;
        if (tab.usingGecko && tab.geckoSession != null) {
            if (tab.geckoCanGoBack) {
                tab.geckoSession.goBack();
            }
        } else if (tab.webView != null && tab.webView.canGoBack()) {
            tab.webView.goBack();
        }
    }

    public void goForwardActiveTab() {
        TabSession tab = mActiveTab;
        if (tab == null) return;
        if (tab.usingGecko && tab.geckoSession != null) {
            if (tab.geckoCanGoForward) {
                tab.geckoSession.goForward();
            }
        } else if (tab.webView != null && tab.webView.canGoForward()) {
            tab.webView.goForward();
        }
    }

    public void reloadActiveTab() {
        TabSession tab = mActiveTab;
        if (tab == null) return;
        if (tab.pendingLazyLoad) {
            ensureTabLoaded(tab);
            return;
        }
        if (tab.usingGecko) {
            if (tab.geckoNeedsRevive || tab.geckoSession == null || !tab.geckoSession.isOpen()) {
                reviveGeckoTabSession(tab, false);
            } else {
                tab.geckoSession.reload();
            }
        } else if (tab.webView != null) {
            tab.webView.reload();
        }
    }

    public void reloadActiveTabBypassCache() {
        TabSession tab = mActiveTab;
        if (tab == null) return;
        if (tab.pendingLazyLoad) {
            ensureTabLoaded(tab);
            return;
        }
        if (tab.usingGecko) {
            if (tab.geckoNeedsRevive || tab.geckoSession == null || !tab.geckoSession.isOpen()) {
                reviveGeckoTabSession(tab, false);
            } else {
                tab.geckoSession.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE);
            }
        } else if (tab.webView != null) {
            tab.webView.reload();
        }
    }

    public void stopLoadingActiveTab() {
        TabSession tab = mActiveTab;
        if (tab == null) return;
        if (tab.usingGecko && tab.geckoSession != null) {
            tab.geckoSession.stop();
        } else if (tab.webView != null) {
            tab.webView.stopLoading();
        }
    }

    /**
     * Resolves and executes system Back navigation for the active tab: WebView history first,
     * otherwise switching away from an agent-driven tab when siblings exist, exiting on the last
     * home/agent-driven tab, or closing the tab (which recreates a fresh home tab on the last tab).
     */
    public BackNavigationResult handleActiveTabBackNavigation() {
        TabSession tab = mActiveTab;
        if (mGeckoFullscreen && tab != null && tab.geckoSession != null) {
            tab.geckoSession.exitFullScreen();
            mGeckoFullscreen = false;
            return BackNavigationResult.HANDLED;
        }
        boolean canWebViewGoBack = canTabGoBack(tab);
        TabBackNavigationPolicy.Decision decision = TabBackNavigationPolicy.resolve(
            tab != null,
            canWebViewGoBack,
            mTabs.size(),
            tab != null && isHomeUrl(tab.url),
            tab != null && isTabDrivenByAgent(tab.id)
        );
        switch (decision) {
            case WEBVIEW_GO_BACK:
                if (tab.usingGecko && tab.geckoSession != null) {
                    tab.geckoSession.goBack();
                } else if (tab.webView != null) {
                    tab.webView.goBack();
                }
                return BackNavigationResult.HANDLED;
            case SWITCH_FROM_AGENT_TAB:
                return switchToPreviousTab(tab.id)
                    ? BackNavigationResult.SWITCHED_AWAY_FROM_AGENT_TAB
                    : BackNavigationResult.EXIT_APP;
            case CLOSE_TAB:
                closeTab(tab.id);
                return BackNavigationResult.HANDLED;
            case EXIT_APP:
            default:
                return BackNavigationResult.EXIT_APP;
        }
    }

    /**
     * Switches away from {@code currentTabId} to the most recently visited remaining tab
     * without closing {@code currentTabId}.
     */
    public boolean switchToPreviousTab(int currentTabId) {
        int targetTabId = -1;
        for (int i = mTabHistory.size() - 1; i >= 0; i--) {
            int id = mTabHistory.get(i);
            if (id == currentTabId) continue;
            for (TabSession t : mTabs) {
                if (t.id == id) {
                    targetTabId = id;
                    break;
                }
            }
            if (targetTabId != -1) break;
        }
        if (targetTabId == -1) {
            for (int i = mTabs.size() - 1; i >= 0; i--) {
                TabSession t = mTabs.get(i);
                if (t.id != currentTabId) {
                    targetTabId = t.id;
                    break;
                }
            }
        }
        if (targetTabId == -1) return false;
        mTabHistory.remove(Integer.valueOf(currentTabId));
        return switchToTab(targetTabId);
    }

    public boolean closeTab(final int tabId) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final boolean[] okRef = new boolean[] { false };
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        okRef[0] = closeTabOnMain(tabId);
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try {
                latch.await(2000L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return okRef[0];
        }
        return closeTabOnMain(tabId);
    }

    private boolean closeTabOnMain(int tabId) {
        TabSession toRemove = null;
        int removeIndex = -1;
        for (int i = 0; i < mTabs.size(); i++) {
            if (mTabs.get(i).id == tabId) {
                toRemove = mTabs.get(i);
                removeIndex = i;
                break;
            }
        }
        if (toRemove == null) return false;

        if (mFileChooserTabId == tabId) {
            cancelPendingFileChooser("tab-closed");
        }
        mUploadManager.cancelForTab(tabId, "tab-closed");
        mAutomationDriver.onTabClosed(tabId);
        if (mAgentBoundTabId == tabId) {
            // The agent's target is gone when actively driving. Mark it lost rather than merely unbinding:
            // without the flag, getTargetTab() would fall back to mActiveTab and the agent would silently
            // start driving whatever page the user switched to. In human mode, unbind without locking out.
            mAgentBoundTabId = -1;
            mAgentTargetLost = (getControlMode() != AgentOverlayView.MODE_HUMAN);
        }

        boolean wasActive = mActiveTab != null && mActiveTab.id == tabId;
        if (isCustomViewShowing() && (wasActive || mTabs.size() <= 1)) {
            hideCustomView();
        }
        if (wasActive) {
            // The WebView is about to be destroyed: never snapshot / switch away from it.
            mActiveTab = null;
        }

        if (toRemove.pinchZoom != null) {
            toRemove.pinchZoom.detach();
            toRemove.pinchZoom = null;
        }
        removeVeilScriptHandler(toRemove);
        if (mUserscriptManager != null) {
            mUserscriptManager.detachFromWebView(toRemove.webView);
        }
        if (mExtensionRuntime != null) {
            mExtensionRuntime.detachFromWebView(toRemove.webView);
        }
        if (toRemove.snapshot != null && !toRemove.snapshot.isRecycled()) {
            try { toRemove.snapshot.recycle(); } catch (Throwable ignored) {}
            toRemove.snapshot = null;
        }
        cancelPendingPermissionsForTab(toRemove);
        if (toRemove.geckoSession != null) {
            if (mGeckoPromptHelper != null) {
                mGeckoPromptHelper.dismissPromptsForSession(toRemove.geckoSession);
            }
            if (mGeckoView != null && (wasActive || mGeckoView.getSession() == toRemove.geckoSession)) {
                try { mGeckoView.releaseSession(); } catch (Throwable ignored) {}
            }
            if (mGeckoExtManager != null) {
                mGeckoExtManager.setTabActive(toRemove.geckoSession, false);
            }
            try { toRemove.geckoSession.close(); } catch (Throwable ignored) {}
            toRemove.geckoSession = null;
            toRemove.geckoSessionOpen = false;
        }
        mWebViewContainer.removeView(toRemove.webView);
        toRemove.webView.stopLoading();
        toRemove.webView.destroy();
        mTabs.remove(removeIndex);
        mTabHistory.remove(Integer.valueOf(tabId));
        removePinnedTabById(mContainerPinnedTabIds, tabId);
        cleanupUnusedNonKeptContainers();

        if (mTabs.isEmpty()) {
            // Fallback: the browser must always own one tab. Closing the last tab destroys it completely
            // (history included) and a brand-new Home tab takes over, so Back can never return to the old page.
            createNewTab(getHomeUrl(), true);
            return true;
        }

        if (wasActive) {
            int targetTabId = -1;
            for (int i = mTabHistory.size() - 1; i >= 0; i--) {
                int id = mTabHistory.get(i);
                for (TabSession t : mTabs) {
                    if (t.id == id) {
                        targetTabId = id;
                        break;
                    }
                }
                if (targetTabId != -1) {
                    break;
                }
            }
            if (targetTabId != -1) {
                switchToTab(targetTabId);
            } else {
                int newActiveIndex = Math.max(0, Math.min(removeIndex - 1, mTabs.size() - 1));
                switchToTab(mTabs.get(newActiveIndex).id);
            }
        } else {
            syncActiveRenderSurface();
            if (mListener != null) {
                mListener.onTabsChanged(mTabs.size(), mActiveTab != null ? mActiveTab.id : -1);
            }
            schedulePersistTabSession();
        }
        return true;
    }

    public void closeOtherTabs(int keepTabId) {
        if (mFileChooserTabId > 0 && mFileChooserTabId != keepTabId && !isTabDrivenByAgent(mFileChooserTabId)) {
            cancelPendingFileChooser("tab-closed");
        }
        if (mAgentBoundTabId > 0 && mAgentBoundTabId != keepTabId && !isTabDrivenByAgent(mAgentBoundTabId)) {
            mAgentBoundTabId = -1;
            mAgentTargetLost = (getControlMode() != AgentOverlayView.MODE_HUMAN);
        }
        if (isCustomViewShowing() && mActiveTab != null && mActiveTab.id != keepTabId) {
            hideCustomView();
        }
        for (int i = mTabs.size() - 1; i >= 0; i--) {
            TabSession t = mTabs.get(i);
            if (t.id != keepTabId) {
                if (isTabDrivenByAgent(t.id)) {
                    continue; // Preserve and protect the active agent-driven tab
                }
                mUploadManager.cancelForTab(t.id, "tab-closed");
                mAutomationDriver.onTabClosed(t.id);
                if (t.pinchZoom != null) {
                    t.pinchZoom.detach();
                    t.pinchZoom = null;
                }
                removeVeilScriptHandler(t);
                if (mUserscriptManager != null) {
                    mUserscriptManager.detachFromWebView(t.webView);
                }
                if (mExtensionRuntime != null) {
                    mExtensionRuntime.detachFromWebView(t.webView);
                }
                if (t.snapshot != null && !t.snapshot.isRecycled()) {
                    try { t.snapshot.recycle(); } catch (Throwable ignored) {}
                    t.snapshot = null;
                }
                if (t.geckoSession != null) {
                    if (mGeckoPromptHelper != null) {
                        mGeckoPromptHelper.dismissPromptsForSession(t.geckoSession);
                    }
                    if (mGeckoExtManager != null) {
                        mGeckoExtManager.setTabActive(t.geckoSession, false);
                    }
                    try { t.geckoSession.close(); } catch (Throwable ignored) {}
                    t.geckoSession = null;
                }
                mWebViewContainer.removeView(t.webView);
                t.webView.stopLoading();
                t.webView.destroy();
                mTabs.remove(i);
                mTabHistory.remove(Integer.valueOf(t.id));
                removePinnedTabById(mContainerPinnedTabIds, t.id);
            }
        }
        switchToTab(keepTabId);
        cleanupUnusedNonKeptContainers();
        if (mListener != null) {
            mListener.onTabsChanged(mTabs.size(), mActiveTab != null ? mActiveTab.id : -1);
        }
        schedulePersistTabSession();
    }

    private void cleanupUnusedNonKeptContainers() {
        if (mContainerManager == null) return;
        List<String> activeIds = new ArrayList<String>(mTabs.size());
        for (TabSession t : mTabs) {
            if (t != null) activeIds.add(t.containerId);
        }
        List<String> removedIds = mContainerManager.cleanupUnusedNonKeptContainersReturningIds(activeIds);
        if (removedIds != null && !removedIds.isEmpty()) {
            boolean removedPersistedTarget = false;
            for (String cid : removedIds) {
                String normCid = VeilContainerManager.normalizeContainerId(cid);
                mContainerPinnedTabIds.remove(normCid);
                if (mContainerPinnedTargets.remove(normCid) != null) {
                    removedPersistedTarget = true;
                }
                if (mGeckoRuntime != null) {
                    mGeckoRuntime.clearCookiesAsync(cid, "", new VeilGeckoRuntime.CookieOpCallback() {
                        @Override
                        public void onComplete(boolean ok, int count, String error) {}
                    });
                    mGeckoRuntime.clearSessionContextData(cid);
                }
            }
            if (removedPersistedTarget) {
                savePersistedPinnedTargets();
            }
        }
    }

    public List<TabSession> getTabs() {
        return new ArrayList<TabSession>(mTabs);
    }

    @Override
    public TabSession getActiveTab() {
        return mActiveTab;
    }

    /**
     * Binds (or unbinds with a value {@code <= 0}) the tab the agent operates on.
     *
     * <p>Any explicit bind clears {@link #mAgentTargetLost}: the caller is deliberately
     * choosing a target, so a previous "target vanished" state no longer applies. This is
     * also what lets the agent recover on its own through {@code browser(action='tabs',
     * tab_action='switch'|'new')} after the user closed the tab it was driving.
     */
    public void setAgentBoundTabId(final int tabId) {
        boolean changed = (mAgentBoundTabId != tabId) || mAgentTargetLost;
        mAgentBoundTabId = tabId;
        mAgentTargetLost = false;
        if (tabId > 0) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                ensureTabLoaded(getTabById(tabId));
            } else {
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        ensureTabLoaded(getTabById(tabId));
                    }
                });
            }
        }
        syncAllTabWebViewPolicies();
        if (mOverlayView != null) {
            mOverlayView.postInvalidateOnAnimation();
        }
        if (changed && mListener != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                mListener.onModeChanged(isDesktopMode(), getControlMode(), mSomEnabled);
            } else {
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (mListener != null) {
                            mListener.onModeChanged(isDesktopMode(), getControlMode(), mSomEnabled);
                        }
                    }
                });
            }
        }
    }

    public void setHumanUiInputFocused(boolean focused) {
        if (mHumanUiInputFocused == focused) return;
        mHumanUiInputFocused = focused;
        syncAllTabWebViewPolicies();
    }

    private TabSession findTabByWebView(WebView view) {
        if (view == null) return null;
        for (TabSession t : mTabs) {
            if (t.webView == view) return t;
        }
        return null;
    }

    private void syncAllTabWebViewPolicies() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    applyAllTabWebViewPoliciesOnMain();
                }
            });
            return;
        }
        applyAllTabWebViewPoliciesOnMain();
    }

    private void applyAllTabWebViewPoliciesOnMain() {
        int activeId = (mActiveTab != null) ? mActiveTab.id : -1;
        int controlMode = (mOverlayView != null) ? mOverlayView.getControlMode() : AgentOverlayView.MODE_HUMAN;
        for (TabSession t : mTabs) {
            if (t.webView == null) continue;
            boolean isActive = (t.id == activeId);
            // Keep inactive tabs and Gecko-rendered tabs INVISIBLE (not GONE) so background automation retains layout metrics
            t.webView.setVisibility((isActive && !t.usingGecko) ? android.view.View.VISIBLE : android.view.View.INVISIBLE);
            if (t.webView instanceof AcidWebView) {
                boolean isDriven = (mAgentBoundTabId > 0)
                    ? (t.id == mAgentBoundTabId)
                    : (isActive && controlMode == AgentOverlayView.MODE_AGENT);
                AcidWebView.IsolationPolicy policy = AcidWebView.resolveIsolationPolicy(
                    isActive, controlMode, isDriven, mHumanUiInputFocused
                );
                ((AcidWebView) t.webView).applyIsolationPolicy(policy);
            }
        }
    }

    public int getAgentBoundTabId() {
        return mAgentBoundTabId;
    }

    /** True when the agent's tab was closed out from under it and no new target was chosen yet. */
    public boolean isAgentTargetLost() {
        return mAgentTargetLost;
    }

    public TabSession getTabById(int tabId) {
        for (TabSession t : mTabs) {
            if (t.id == tabId) return t;
        }
        return null;
    }

    /**
     * Evaluates whether the current tab URL/title represents a new history commit or title upgrade
     * for the active navigation (preventing duplicate writes and stale-title overwrites).
     */
    public static boolean prepareHistoryCommit(TabSession tab) {
        if (tab == null || tab.url == null || tab.url.isEmpty() || isLocalHomeUrl(tab.url)) {
            return false;
        }
        String url = tab.url;
        String lowerUrl = url.toLowerCase(java.util.Locale.ROOT);
        if (!lowerUrl.startsWith("http://") && !lowerUrl.startsWith("https://") && !lowerUrl.startsWith("file://")) {
            return false;
        }
        String effectiveTitle = (tab.title != null && !tab.title.isEmpty()) ? tab.title : url;
        if (url.equals(tab.lastHistoryUrl) && effectiveTitle.equals(tab.lastHistoryTitle)) {
            return false;
        }
        if (url.equals(tab.lastHistoryUrl) && effectiveTitle.equals(url)) {
            return false;
        }
        tab.lastHistoryUrl = url;
        tab.lastHistoryTitle = effectiveTitle;
        return true;
    }

    private void commitHistoryVisit(TabSession tab) {
        if (tab == null || mListener == null || isHomeUrl(tab.url)) {
            return;
        }
        if (prepareHistoryCommit(tab)) {
            mListener.onVisitHistoryUpdated(tab.url, tab.lastHistoryTitle, tab.containerId);
        }
    }

    /**
     * Resolves which tab a tool call should act on.
     *
     * <p>Three states, matching {@link #resolveAgentTargetState}:
     * <ul>
     *   <li>no binding ({@code boundTabId <= 0}, not lost) — human browsing, fall back to the
     *       active tab;</li>
     *   <li>bound to a live tab — use it;</li>
     *   <li>binding exists but no longer resolves (tab closed, or bound to an id that never
     *       existed) — return {@code null} so tools answer {@code NO_TARGET_TAB} instead of
     *       silently hijacking whatever the user is looking at.</li>
     * </ul>
     */
    public void setWindowPixelCopyCapturer(WindowPixelCopyCapturer capturer) {
        mWindowPixelCopyCapturer = capturer;
    }

    @Override
    public void captureHardwareViewportBitmapOnUiThread(
        TabSession targetTab,
        boolean calledOnMainLooper,
        WindowPixelCopyCapturer.BitmapCaptureCallback callback
    ) {
        if (callback == null) return;
        WindowPixelCopyCapturer capturer = mWindowPixelCopyCapturer;
        if (capturer == null || targetTab == null || targetTab.webView == null
            || findTabByWebView(targetTab.webView) != targetTab) {
            callback.onCaptureComplete(null, null);
            return;
        }
        boolean isForegroundTab = (mActiveTab != null && mActiveTab.id == targetTab.id);
        capturer.captureViewportOnUiThread(
            targetTab.webView,
            isForegroundTab,
            isCustomViewShowing(),
            calledOnMainLooper,
            callback
        );
    }

    @Override
    public View getGeckoTouchView(TabSession targetTab) {
        if (targetTab == null || !targetTab.usingGecko || targetTab != mActiveTab) {
            return null;
        }
        return mGeckoView;
    }

    @Override
    public void captureGeckoViewportBitmapOnUiThread(
        TabSession targetTab,
        final WindowPixelCopyCapturer.BitmapCaptureCallback callback
    ) {
        if (callback == null) return;
        if (targetTab == null || !targetTab.usingGecko || targetTab != mActiveTab || mGeckoView == null) {
            callback.onCaptureComplete(null, null);
            return;
        }
        try {
            mGeckoView.capturePixels().accept(
                new GeckoResult.Consumer<Bitmap>() {
                    @Override
                    public void accept(Bitmap bmp) {
                        callback.onCaptureComplete(bmp, null);
                    }
                },
                new GeckoResult.Consumer<Throwable>() {
                    @Override
                    public void accept(Throwable err) {
                        callback.onCaptureComplete(null, null);
                    }
                }
            );
        } catch (Throwable t) {
            callback.onCaptureComplete(null, null);
        }
    }

    @Override
    public void performTabNavigation(TabSession targetTab, String url) {
        if (targetTab == null || url == null) return;
        loadUrlWithTab(targetTab, url, true);
    }

    @Override
    public TabSession getTargetTab() {
        TabSession bound = mAgentBoundTabId > 0 ? getTabById(mAgentBoundTabId) : null;
        boolean boundUsable = bound != null && bound.webView != null;
        switch (resolveAgentTargetState(mAgentBoundTabId, mAgentTargetLost, boundUsable)) {
            case TARGET_BOUND_TAB:
                return bound;
            case TARGET_LOST:
                return null;
            default:
                return mActiveTab;
        }
    }

    /** Target-state codes returned by {@link #resolveAgentTargetState}. */
    public static final int TARGET_ACTIVE_TAB = 0;
    public static final int TARGET_BOUND_TAB = 1;
    public static final int TARGET_LOST = 2;

    /**
     * Pure decision function behind {@link #getTargetTab()}, extracted so the three-state
     * contract can be unit-tested on the host JVM (a real {@link BrowserController} needs a
     * WebView and cannot be constructed there).
     *
     * @param boundTabId     current {@code mAgentBoundTabId}
     * @param targetLost     current {@code mAgentTargetLost}
     * @param boundTabExists whether a live tab with that id is present right now
     */
    public static int resolveAgentTargetState(int boundTabId, boolean targetLost, boolean boundTabExists) {
        if (targetLost) return TARGET_LOST;
        if (boundTabId > 0) return boundTabExists ? TARGET_BOUND_TAB : TARGET_LOST;
        return TARGET_ACTIVE_TAB;
    }

    public void setOverviewShowing(boolean showing) {
        mOverviewShowing = showing;
        syncExternalAiGlowOnMain();
        if (mOverlayView != null) {
            mOverlayView.postInvalidateOnAnimation();
        }
    }

    public boolean isOverviewShowing() {
        return mOverviewShowing;
    }

    public boolean isTabDrivenByAgent(int tabId) {
        int mode = getControlMode();
        return (mAgentBoundTabId > 0 && mAgentBoundTabId == tabId)
            && (mode == AgentOverlayView.MODE_AGENT || mode == AgentOverlayView.MODE_TAKEOVER_REQUESTED);
    }

    public boolean isAgentDrivingCurrentTab() {
        if (mOverviewShowing) return false;
        // A lost target means the agent has nothing to drive: report false so the overlay stops
        // showing the "AI is driving this page" lock on a page the agent can no longer touch.
        if (mAgentTargetLost) return false;
        if (mAgentBoundTabId <= 0) return true;
        return mActiveTab != null && mActiveTab.id == mAgentBoundTabId;
    }

    /**
     * Returns true when browser Chrome navigation/menu controls on the active visible tab
     * must be locked against human interference (unaffected by tabs overview visibility).
     */
    public boolean isAgentControllingVisibleTab() {
        int activeId = (mActiveTab != null) ? mActiveTab.id : -1;
        return AgentLockChromeOverlay.isChromeLocked(
            getControlMode(), mAgentTargetLost, mAgentBoundTabId, activeId
        );
    }

    private void cancelPendingPermissionsForTab(TabSession tab) {
        if (tab == null) return;
        List<Runnable> cancels;
        synchronized (tab.pendingPermissionCancels) {
            if (tab.pendingPermissionCancels.isEmpty()) return;
            cancels = new ArrayList<Runnable>(tab.pendingPermissionCancels);
            tab.pendingPermissionCancels.clear();
        }
        for (Runnable r : cancels) {
            if (r != null) {
                try { r.run(); } catch (Throwable ignored) {}
            }
        }
    }

    @Override
    public int getTabCount() {
        return mTabs.size();
    }

    @Override
    public int getNewestTabId() {
        return mTabs.isEmpty() ? -1 : mTabs.get(mTabs.size() - 1).id;
    }

    @Override
    public List<Integer> getTabIds() {
        List<Integer> ids = new ArrayList<Integer>(mTabs.size());
        for (TabSession t : mTabs) {
            if (t != null) ids.add(t.id);
        }
        return ids;
    }

    @Override
    public boolean recoverGeckoTabSession(final int tabId) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return recoverGeckoTabSessionOnMain(tabId);
        }
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final boolean[] ok = new boolean[] { false };
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    ok[0] = recoverGeckoTabSessionOnMain(tabId);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return ok[0];
    }

    private boolean recoverGeckoTabSessionOnMain(int tabId) {
        TabSession tab = getTabById(tabId);
        if (tab == null || !tab.usingGecko) return false;
        boolean sessionDead = tab.geckoSession == null || !tab.geckoSession.isOpen() || tab.geckoNeedsRevive;
        tab.geckoSessionOpen = !sessionDead;
        if (sessionDead) {
            reviveGeckoTabSession(tab, false);
            return true;
        }
        if (tab == mActiveTab) {
            syncActiveRenderSurface();
        } else {
            try {
                tab.geckoSession.setActive(tab.isLoading);
            } catch (Throwable ignored) {}
            if (mGeckoExtManager != null) {
                mGeckoExtManager.setTabActive(tab.geckoSession, false);
            }
        }
        return true;
    }

    @Override
    public boolean isTargetTabActive() {
        return isAgentDrivingCurrentTab();
    }

    // =========================================================================
    // WebView Configuration & Callbacks
    // =========================================================================

    private void configureWebView(final TabSession tab) {
        final WebView wv = tab.webView;
        wv.setBackgroundColor(AcidTheme.bg(mDarkMode));
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setSupportMultipleWindows(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);

        CookieManager cm = mContainerManager != null
            ? mContainerManager.getCookieManager(tab.containerId)
            : CookieManager.getInstance();
        if (cm != null) {
            cm.setAcceptCookie(true);
            if (Build.VERSION.SDK_INT >= 21) {
                boolean allowThirdParty = mSitePrivacyManager == null || !mSitePrivacyManager.isBlockThirdPartyCookies();
                cm.setAcceptThirdPartyCookies(wv, allowThirdParty);
            }
        }
        if (Build.VERSION.SDK_INT >= 17) {
            boolean blockAutoplay = mSitePrivacyManager != null && mSitePrivacyManager.isBlockAutoplayMedia();
            s.setMediaPlaybackRequiresUserGesture(blockAutoplay);
        }
        if (Build.VERSION.SDK_INT >= 21) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        }

        VeilContainerEnv.Profile tabEnv = getProfileForTab(tab);
        applyIdentityToSettings(tab, tab.isDesktopMode);
        installVeilDocumentStartScript(tab, false);
        applyDarkModeToSettings(wv, mDarkMode);
        applyIncognitoToSettings(wv, mIncognitoMode);
        int textZoom = mDataStore != null ? mDataStore.getWebTextZoom() : AcidSettings.WEB_TEXT_ZOOM_DEFAULT;
        applyTextZoomToSettings(wv, textZoom);
        boolean blockImages = mDataStore != null && mDataStore.isBlockImagesEnabled();
        s.setLoadsImagesAutomatically(!blockImages);
        s.setBlockNetworkImage(blockImages);

        // Attach Userscript & Extension Native Bridges according to per-script/per-extension stealth policy
        if (mUserscriptManager != null) {
            mUserscriptManager.setContainerIdForWebView(wv, tab.containerId);
            mUserscriptManager.setStealthHideBridgeForWebView(wv, tabEnv != null && tabEnv.isIsolated());
            mUserscriptManager.syncBridgeAttachment(wv, tab.url);
        }
        if (mExtensionRuntime != null) {
            mExtensionRuntime.syncPageBridge(wv, tab.url, tab.containerId, tabEnv != null && tabEnv.isIsolated());
        }

        // Track touch coordinates for floating element context menu (PopupWindow) and attach VeilPinchZoom
        final float[] lastTouch = new float[2];
        View.OnTouchListener touchTracker = new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event.getAction() == MotionEvent.ACTION_DOWN || event.getAction() == MotionEvent.ACTION_MOVE) {
                    lastTouch[0] = event.getRawX();
                    lastTouch[1] = event.getRawY();
                }
                return false;
            }
        };
        tab.pinchZoom = VeilPinchZoom.attach(
            wv,
            null,
            new VeilPinchZoom.Store() {
                @Override
                public int get(String url) {
                    return getPageZoomPercentForTab(tab, url);
                }

                @Override
                public void set(String url, int pct) {
                    setPageZoomPercentForTab(tab, url, pct);
                }

                @Override
                public boolean isDesktop(String url) {
                    return tab.isDesktopMode && DesktopViewportManager.isEligibleUrl(url);
                }
            },
            touchTracker
        );

        // Long-click context menu near touch point without emojis (links, images)
        wv.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(final View v) {
                final WebView.HitTestResult result = wv.getHitTestResult();
                if (result == null) return false;
                int type = result.getType();
                if (type == WebView.HitTestResult.UNKNOWN_TYPE || type == WebView.HitTestResult.EDIT_TEXT_TYPE) {
                    return false;
                }

                final int touchX = Math.round(lastTouch[0]);
                final int touchY = Math.round(lastTouch[1]);
                final String extra = result.getExtra();

                if (type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                    Message msg = mMainHandler.obtainMessage();
                    msg.setTarget(new Handler(Looper.getMainLooper()) {
                        @Override
                        public void handleMessage(Message m) {
                            String linkUrl = null;
                            String imageUrl = null;
                            if (m.getData() != null) {
                                linkUrl = m.getData().getString("url");
                                imageUrl = m.getData().getString("src");
                            }
                            if (imageUrl == null || imageUrl.isEmpty()) {
                                imageUrl = extra;
                            }
                            ElementContextMenu.show(mContext, BrowserController.this, v, touchX, touchY, linkUrl, imageUrl, mDarkMode);
                        }
                    });
                    wv.requestFocusNodeHref(msg);
                    v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    return true;
                }

                String linkUrl = null;
                String imageUrl = null;

                if (type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
                    linkUrl = extra;
                } else if (type == WebView.HitTestResult.IMAGE_TYPE) {
                    imageUrl = extra;
                } else if (type == WebView.HitTestResult.PHONE_TYPE || type == WebView.HitTestResult.EMAIL_TYPE) {
                    linkUrl = extra;
                } else {
                    return false;
                }

                ElementContextMenu.show(mContext, BrowserController.this, v, touchX, touchY, linkUrl, imageUrl, mDarkMode);
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                return true;
            }
        });

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request != null && request.getUrl() != null) {
                    Uri u = request.getUrl();
                    if (isBlockedByProxyFreeze(tab, u)) {
                        return buildProxyFrozen503Response();
                    }
                    if ("acid-favicon.local".equalsIgnoreCase(u.getHost())) {
                        boolean refererTrusted = false;
                        if (Build.VERSION.SDK_INT >= 21) {
                            if (request.isForMainFrame()) {
                                return FaviconManager.buildEmpty404Response();
                            }
                            Map<String, String> reqHeaders = request.getRequestHeaders();
                            if (!isAllowedLocalHomeRequestHeaders(reqHeaders)) {
                                return FaviconManager.buildEmpty404Response();
                            }
                            if (reqHeaders != null) {
                                for (Map.Entry<String, String> e : reqHeaders.entrySet()) {
                                    if ("referer".equalsIgnoreCase(e.getKey())
                                            && isTrustedLocalHomepageFileUrl(e.getValue(), getWorkspaceDir())) {
                                        refererTrusted = true;
                                        break;
                                    }
                                }
                            }
                        }
                        if (!refererTrusted && !isTrustedLocalHomepageFileUrl(tab.url, getWorkspaceDir())) {
                            return FaviconManager.buildEmpty404Response();
                        }
                        return interceptFaviconRequest(u);
                    }
                    if (mExtensionRuntime != null && VeilExtensionRuntime.EXT_HOST.equalsIgnoreCase(u.getHost())) {
                        return mExtensionRuntime.interceptExtensionRequest(u);
                    }
                    WebResourceResponse resp = AdBlockManager.getInstance(mContext).shouldIntercept(u);
                    if (resp != null) {
                        return resp;
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }

            @SuppressWarnings("deprecation")
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
                if (url != null) {
                    Uri u = Uri.parse(url);
                    if (isBlockedByProxyFreeze(tab, u)) {
                        return buildProxyFrozen503Response();
                    }
                    if ("acid-favicon.local".equalsIgnoreCase(u.getHost())) {
                        if (!isTrustedLocalHomepageFileUrl(tab.url, getWorkspaceDir())) {
                            return FaviconManager.buildEmpty404Response();
                        }
                        return interceptFaviconRequest(u);
                    }
                    if (mExtensionRuntime != null && VeilExtensionRuntime.EXT_HOST.equalsIgnoreCase(u.getHost())) {
                        return mExtensionRuntime.interceptExtensionRequest(u);
                    }
                    WebResourceResponse resp = AdBlockManager.getInstance(mContext).shouldIntercept(u);
                    if (resp != null) {
                        return resp;
                    }
                }
                return super.shouldInterceptRequest(view, url);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (isUserscriptUrl(url)) {
                    String guessName = DownloadCoordinator.smartGuessFileName(url, null, "application/javascript");
                    if (mListener != null) {
                        mListener.onUserscriptInstallRequested(url, guessName);
                    }
                    return true;
                }
                if (url != null && url.toLowerCase(java.util.Locale.ROOT).startsWith("acid://open-bookmark")
                        && (isTrustedLocalHomepageFileUrl(view != null ? view.getUrl() : null, getWorkspaceDir())
                            || isTrustedLocalHomepageFileUrl(tab.url, getWorkspaceDir()))) {
                    handleTrustedHomepageOpenBookmark(url);
                    return true;
                }
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))
                        && (isTrustedLocalHomepageFileUrl(view != null ? view.getUrl() : null, getWorkspaceDir())
                            || isTrustedLocalHomepageFileUrl(tab.url, getWorkspaceDir()))) {
                    final String targetUrl = url;
                    mMainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (tab != null && tab.webView != null) {
                                loadUrlWithTab(tab, targetUrl, true);
                            }
                        }
                    });
                    return true;
                }
                if (handleGoogleAuthNavigationPreIntercept(tab, view, url)) {
                    return true;
                }
                return handleUrlIntercept(tab, url);
            }

            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (Build.VERSION.SDK_INT >= 24 && request != null && request.getUrl() != null) {
                    if (!request.isForMainFrame()) {
                        return false;
                    }
                    String u = request.getUrl().toString();
                    if (isUserscriptUrl(u)) {
                        String guessName = DownloadCoordinator.smartGuessFileName(u, null, "application/javascript");
                        if (mListener != null) {
                            mListener.onUserscriptInstallRequested(u, guessName);
                        }
                        return true;
                    }
                    if (u.toLowerCase(java.util.Locale.ROOT).startsWith("acid://open-bookmark")
                            && (isTrustedLocalHomepageFileUrl(view != null ? view.getUrl() : null, getWorkspaceDir())
                                || isTrustedLocalHomepageFileUrl(tab.url, getWorkspaceDir()))) {
                        handleTrustedHomepageOpenBookmark(u);
                        return true;
                    }
                    if ((u.startsWith("http://") || u.startsWith("https://"))
                            && (isTrustedLocalHomepageFileUrl(view != null ? view.getUrl() : null, getWorkspaceDir())
                                || isTrustedLocalHomepageFileUrl(tab.url, getWorkspaceDir()))) {
                        final String targetUrl = u;
                        mMainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (tab != null && tab.webView != null) {
                                    loadUrlWithTab(tab, targetUrl, true);
                                }
                            }
                        });
                        return true;
                    }
                    if (handleGoogleAuthNavigationPreIntercept(tab, view, u)) {
                        return true;
                    }
                    return handleUrlIntercept(tab, u);
                }
                return false;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                tab.isLoading = true;
                mAutomationDriver.onTabNavigated(tab.id);
                String prevUrl = tab.url;
                tab.url = url;
                if (url != null && !url.equals(prevUrl)) {
                    tab.title = url;
                }
                tab.lastHistoryUrl = "";
                tab.lastHistoryTitle = "";
                if (mFileChooserTabId == tab.id) {
                    cancelPendingFileChooser("navigated");
                }
                mUploadManager.cancelForTab(tab.id, "navigated");

                // 302 server-side redirect fallback: switch into/out of Google Sign-In compat mode immediately
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    String googleMode = getGoogleSignInMode();
                    boolean googleEnabled = !VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_OFF.equals(googleMode);
                    if (googleEnabled && VeilContainerEnv.isGoogleAuthUrl(url)) {
                        if (!googleMode.equals(tab.activeGoogleAuthMode)) {
                            enterGoogleAuthCompatMode(tab, googleMode);
                            if (tab.googleAuthReloadGuard < 1) {
                                tab.googleAuthReloadGuard++;
                                tab.googleAuthLastRedirectUrl = url;
                                view.stopLoading();
                                loadWebViewUrlWithVeilHeaders(tab, view, url);
                                return;
                            }
                        }
                    } else if (tab.isGoogleAuthCompatActive() && !VeilContainerEnv.isGoogleAuthUrl(url)) {
                        exitGoogleAuthCompatMode(tab);
                    }
                }

                VeilContainerEnv.Profile tabEnv = getProfileForTab(tab);
                boolean authCompatActive = tab.isGoogleAuthCompatActive() && isGoogleSignInCompatEnabled();
                if (authCompatActive) {
                    if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                        view.evaluateJavascript(VeilAntiDetectJs.buildGoogleAuthCompatScript(), null);
                    }
                    if (mUserscriptManager != null) {
                        mUserscriptManager.detachFromWebView(view);
                    }
                    if (mExtensionRuntime != null) {
                        mExtensionRuntime.detachFromWebView(view);
                    }
                } else {
                    // Fallback for older WebViews lacking DOCUMENT_START_SCRIPT support
                    if (tabEnv != null && tabEnv.isIsolated() && tab.veilScriptHandler == null
                        && url != null && !url.startsWith("file://") && !url.startsWith("about:")
                        && !url.startsWith("data:") && !url.startsWith("acid://")) {
                        String effectiveUa = VeilContainerEnv.buildEffectiveUa(mContext, tabEnv, tab.isDesktopMode, null);
                        String fallbackJs = VeilAntiDetectJs.build(mContext, tabEnv, tab.isDesktopMode, effectiveUa, "acid://");
                        if (fallbackJs != null && !fallbackJs.isEmpty()) {
                            view.evaluateJavascript(fallbackJs, null);
                        }
                    }
                    // Install the phase bootstrap first; it reports document-start / end / idle
                    // back to us when the page really reaches them.
                    mUserscriptManager.injectBootstrap(view, url);
                    if (mExtensionRuntime != null) {
                        mExtensionRuntime.injectMatchingExtensions(
                            view, url, tab.containerId, tabEnv != null && tabEnv.isIsolated(), "document_start"
                        );
                    }
                }
                AdBlockManager.getInstance(mContext).injectElementHidingCss(view, url);
                if (!authCompatActive && mDataStore != null && mDataStore.isDoNotTrackEnabled()) {
                    view.evaluateJavascript("try{Object.defineProperty(navigator,'doNotTrack',{get:function(){return'1';},configurable:true,enumerable:true});}catch(e){}", null);
                }
                if (!authCompatActive && mSitePrivacyManager != null && mSitePrivacyManager.isGpcEnabled() && tab.veilScriptHandler == null) {
                    view.evaluateJavascript("try{Object.defineProperty(navigator,'globalPrivacyControl',{get:function(){return true;},configurable:true,enumerable:true});}catch(e){}", null);
                }
                if (tab.isDesktopMode && DesktopViewportManager.isEligibleUrl(url)) {
                    DesktopViewportManager.applyDesktopViewport(view, true);
                }
                if (mActiveTab != null && mActiveTab.id == tab.id && mListener != null) {
                    mListener.onUrlChanged(url, tab.title);
                    mListener.onProgressChanged(0, true);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                tab.isLoading = false;
                tab.url = url;
                if (tab.isGoogleAuthCompatActive() || VeilContainerEnv.isGoogleAuthUrl(url)) {
                    if (mUserscriptManager != null) {
                        mUserscriptManager.detachFromWebView(view);
                    }
                    if (mExtensionRuntime != null) {
                        mExtensionRuntime.detachFromWebView(view);
                    }
                } else {
                    // Userscript phases are driven by the page bootstrap now; onPageFinished is
                    // only a safety net for pages whose bootstrap never fired (e.g. JS disabled).
                    mUserscriptManager.injectBootstrap(view, url);
                    if (mExtensionRuntime != null) {
                        VeilContainerEnv.Profile finEnv = getProfileForTab(tab);
                        mExtensionRuntime.injectMatchingExtensions(
                            view, url, tab.containerId, finEnv != null && finEnv.isIsolated(), "document_idle"
                        );
                    }
                }
                AdBlockManager.getInstance(mContext).injectElementHidingCss(view, url);
                if (tab.isDesktopMode && DesktopViewportManager.isEligibleUrl(url)) {
                    DesktopViewportManager.applyDesktopViewport(view, true);
                }
                if (tab.pinchZoom != null && getPageZoomPercentForTab(tab, url) != 100
                    && VeilPinchZoom.isEligibleZoomUrl(url)) {
                    tab.pinchZoom.syncCurrentZoom();
                }

                flushContainerCookiesNow(tab.containerId);
                if (mContainerManager != null && url != null
                        && (url.startsWith("http://") || url.startsWith("https://"))) {
                    String regHost = VeilCookieManager.extractRegistrableHost(url);
                    if (containerHasLiveCookiesForUrl(tab.containerId, url, regHost)) {
                        mContainerManager.recordKnownSiteHost(tab.containerId, url);
                    } else if (!regHost.isEmpty()) {
                        mContainerManager.removeKnownSiteHost(tab.containerId, regHost);
                    }
                }

                if (mDarkMode) {
                    injectDarkModeCss(view);
                }

                if (isTrustedLocalHomepageFileUrl(url, getWorkspaceDir())) {
                    pushBookmarksToActiveHomeTabs();
                }

                commitHistoryVisit(tab);
                syncPinnedTargetIfTabBound(tab);
                schedulePersistTabSession();
                if (mActiveTab != null && mActiveTab.id == tab.id && mListener != null) {
                    mListener.onUrlChanged(url, tab.title);
                    mListener.onProgressChanged(100, false);
                }
                mMainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (mActiveTab != null && mActiveTab.id == tab.id
                            && getControlMode() != AgentOverlayView.MODE_AGENT) {
                            captureActiveTabSnapshot();
                        }
                    }
                }, 800);
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                String mainUrl = (view != null && view.getUrl() != null && !view.getUrl().isEmpty())
                    ? view.getUrl()
                    : url;
                if (mainUrl != null && !mainUrl.isEmpty() && !mainUrl.equals(tab.url)) {
                    tab.url = mainUrl;
                    commitHistoryVisit(tab);
                    syncPinnedTargetIfTabBound(tab);
                    schedulePersistTabSession();
                    if (mActiveTab != null && mActiveTab.id == tab.id && mListener != null) {
                        mListener.onUrlChanged(tab.url, tab.title);
                    }
                }
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                tab.progress = newProgress;
                tab.isLoading = (newProgress < 100);
                if (tab.isDesktopMode && newProgress >= 15 && DesktopViewportManager.isEligibleUrl(view.getUrl())) {
                    DesktopViewportManager.applyDesktopViewport(view, true);
                }
                if (mActiveTab != null && mActiveTab.id == tab.id && mListener != null) {
                    mListener.onProgressChanged(newProgress, tab.isLoading);
                }
            }

            @Override
            public void onReceivedTitle(WebView view, String title) {
                tab.title = (title != null && !title.isEmpty()) ? title : tab.url;
                commitHistoryVisit(tab);
                syncPinnedTargetIfTabBound(tab);
                schedulePersistTabSession();
                if (mActiveTab != null && mActiveTab.id == tab.id && mListener != null) {
                    mListener.onUrlChanged(tab.url, tab.title);
                }
            }

            @Override
            public void onReceivedIcon(WebView view, Bitmap icon) {
                super.onReceivedIcon(view, icon);
                if (icon != null && view != null && view.getUrl() != null && !mIncognitoMode) {
                    FaviconManager.getInstance(mContext).cacheVisitedFavicon(view.getUrl(), icon);
                }
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, final JsResult result) {
                emitLog("[JS_ALERT] " + message);
                if (getControlMode() == AgentOverlayView.MODE_AGENT) {
                    result.confirm();
                    return true;
                }
                showHumanJsAlert(url, message, result);
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, final JsResult result) {
                if (getControlMode() == AgentOverlayView.MODE_AGENT) {
                    emitLog("[JS_CONFIRM] " + message + " -> AUTO_CONFIRM");
                    result.confirm();
                    return true;
                }
                emitLog("[JS_CONFIRM] " + message);
                showHumanJsConfirm(url, message, result);
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, final JsPromptResult result) {
                if (getControlMode() == AgentOverlayView.MODE_AGENT) {
                    emitLog("[JS_PROMPT] " + message + " -> CONFIRM(" + defaultValue + ")");
                    result.confirm(defaultValue != null ? defaultValue : "");
                    return true;
                }
                emitLog("[JS_PROMPT] " + message);
                showHumanJsPrompt(url, message, defaultValue, result);
                return true;
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                if (resultMsg == null || !(resultMsg.obj instanceof WebView.WebViewTransport)) return false;
                // Checked before allocating anything: refusing after createNewTabBlank() would
                // already have built the WebView we are trying to avoid.
                if (!canOpenScriptedTab(mTabs.size())) {
                    Log.w(TAG, "Refused window.open(): tab limit " + MAX_TABS + " reached");
                    return false;
                }
                try {
                    WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                    TabSession sourceTab = findTabByWebView(view);
                    boolean switchToNew = AcidWebView.shouldSwitchToNewWindow(
                        sourceTab == null || sourceTab == mActiveTab
                    );
                    boolean transferBinding = AcidWebView.shouldTransferAgentBindingToNewWindow(
                        sourceTab != null && sourceTab.id == mAgentBoundTabId,
                        getControlMode(),
                        mAgentBoundTabId,
                        sourceTab == mActiveTab
                    );
                    boolean initialDesktop = sourceTab != null ? sourceTab.isDesktopMode : mIsDesktopMode;
                    String targetContainerId = sourceTab != null
                        ? sourceTab.containerId
                        : VeilContainerManager.DEFAULT_CONTAINER_ID;
                    TabSession newTab = createTabInternal(null, switchToNew, false, initialDesktop, targetContainerId);
                    if (sourceTab != null && sourceTab.isGoogleAuthCompatActive() && isGoogleSignInCompatEnabled()) {
                        enterGoogleAuthCompatMode(newTab, getGoogleSignInMode());
                    }
                    if (transferBinding) {
                        setAgentBoundTabId(newTab.id);
                    }
                    transport.setWebView(newTab.webView);
                    resultMsg.sendToTarget();
                    return true;
                } catch (Exception e) {
                    Log.w(TAG, "Failed to handle onCreateWindow", e);
                }
                return false;
            }

            @Override
            public void onCloseWindow(WebView window) {
                if (window == null) return;
                for (TabSession t : mTabs) {
                    if (t.webView == window) {
                        closeTab(t.id);
                        break;
                    }
                }
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (mCustomView != null) {
                    if (callback != null) {
                        try {
                            callback.onCustomViewHidden();
                        } catch (Exception ignored) {}
                    }
                    return;
                }
                mCustomView = view;
                mCustomViewCallback = callback;
                if (mListener != null) {
                    mListener.onShowCustomView(view, callback);
                }
            }

            @Override
            public void onHideCustomView() {
                hideCustomView();
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                return handleFileChooserRequest(view, filePathCallback, fileChooserParams);
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                if (request == null) return;
                if (Build.VERSION.SDK_INT < 21) return;
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        handleWebPermissionRequest(tab, request);
                    }
                });
            }

            @Override
            public void onPermissionRequestCanceled(final PermissionRequest request) {
                if (request == null) return;
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        handleWebPermissionRequestCanceled(request);
                    }
                });
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(final String origin, final GeolocationPermissions.Callback callback) {
                if (callback == null) return;
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        handleGeolocationPrompt(tab, origin, callback);
                    }
                });
            }

            @Override
            public void onGeolocationPermissionsHidePrompt() {
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        handleGeolocationPromptHide();
                    }
                });
            }
        });

        wv.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(final String url, final String userAgent, final String contentDisposition, final String mimeType, final long contentLength) {
                requestDownload(url, null, userAgent, contentDisposition, mimeType, contentLength);
            }
        });
    }

    /**
     * Unified download entry point: guesses clean UTF-8 filename/size/MIME, records trigger receipt
     * for Agent perception, releases anti-touch lock, and opens the DownloadConfirmSheet.
     */
    public void triggerGeckoAwareDownload(
        final String url,
        final String customFileName,
        final String contentDisposition,
        final String mimeType,
        final long contentLength,
        final String containerId
    ) {
        if (url == null || url.trim().isEmpty()) return;
        final String resolvedCid = (containerId != null && !containerId.trim().isEmpty())
            ? VeilContainerManager.normalizeContainerId(containerId)
            : (mActiveTab != null ? mActiveTab.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID);
        if (mGeckoRuntime != null && !mIncognitoMode) {
            mGeckoRuntime.exportCookiesAsync(resolvedCid, url, new VeilGeckoRuntime.CookieExportCallback() {
                @Override
                public void onComplete(boolean ok, List<VeilCookieManager.CookieEntry> cookies, String error) {
                    if (ok && cookies != null && !cookies.isEmpty()) {
                        String header = VeilKeepAliveManager.buildCookieHeaderForUrl(cookies, url);
                        if (!header.isEmpty()) {
                            DownloadCoordinator.cacheExternalCookieHeader(url, header);
                        }
                    }
                    requestDownload(url, customFileName, null, contentDisposition, mimeType, contentLength);
                }
            });
            return;
        }
        requestDownload(url, customFileName, null, contentDisposition, mimeType, contentLength);
    }

    public String requestDownload(
        final String url,
        final String customFileName,
        final String userAgent,
        final String contentDisposition,
        final String mimeType,
        final long contentLength
    ) {
        final String fileName = (customFileName != null && !customFileName.trim().isEmpty())
            ? com.acid.browser.download.HttpProbe.decodeAndSanitizeFileName(customFileName.trim())
            : DownloadCoordinator.smartGuessFileName(url, contentDisposition, mimeType);
        final String resolvedMime = DownloadCoordinator.resolveMimeType(fileName, mimeType);
        final long resolvedLength = contentLength > 0
            ? contentLength
            : DownloadCoordinator.extractContentLengthFromUrlQuery(url);
        emitLog("[DOWNLOAD] Triggered: " + fileName + " (" + resolvedLength + " B, " + resolvedMime + ")");

        // Intercept userscript downloads directly into the script installer.
        if ((fileName != null && fileName.toLowerCase().endsWith(".user.js")) || isUserscriptUrl(url)) {
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (mListener != null) {
                        mListener.onUserscriptInstallRequested(url, fileName);
                    }
                }
            });
            return fileName + " (userscript installer)";
        }

        mTriggeredDownloads++;
        mLastTriggeredDownloadInfo = fileName + " ("
            + com.acid.browser.download.DownloadItem.formatSize(resolvedLength)
            + ", " + resolvedMime + ")";

        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (getControlMode() == AgentOverlayView.MODE_AGENT) {
                    setControlMode(AgentOverlayView.MODE_HUMAN, "");
                }
                if (mListener != null) {
                    mListener.onDownloadRequested(url, fileName, userAgent, contentDisposition, resolvedMime, resolvedLength);
                } else {
                    mDownloadCoordinator.startDownload(url, fileName, userAgent, contentDisposition, resolvedMime, resolvedLength);
                }
            }
        });
        return mLastTriggeredDownloadInfo;
    }

    public static int resolveEffectiveAppLaunchPolicy(int configuredPolicy, int controlMode, int agentBoundTabId) {
        if (controlMode == AgentOverlayView.MODE_AGENT) {
            return AcidSettings.APP_LAUNCH_BLOCK;
        }
        if (configuredPolicy < AcidSettings.APP_LAUNCH_BLOCK || configuredPolicy > AcidSettings.APP_LAUNCH_ALLOW) {
            return AcidSettings.APP_LAUNCH_BLOCK;
        }
        return configuredPolicy;
    }

    /**
     * Decides whether a page-initiated {@code window.open()} may create a tab.
     *
     * <p>Only the total is capped — user-gesture and script-initiated popups are treated alike,
     * because {@code isUserGesture} is unreliable on WebView (form-submit-driven popups report
     * false) and rejecting on it would swallow legitimate OAuth windows. Under the cap a page can
     * still open as many tabs as it wants; past it, every further request is refused.
     *
     * <p>Extracted as a pure function so the boundary can be unit-tested without a WebView.
     *
     * @param currentTabCount number of tabs currently open
     * @return true when one more tab may be created
     */
    public static boolean canOpenScriptedTab(int currentTabCount) {
        return currentTabCount < MAX_TABS;
    }

    public int getEffectiveAppLaunchPolicy() {
        int configured = mDataStore != null ? mDataStore.getAppLaunchPolicy() : AcidSettings.APP_LAUNCH_BLOCK;
        int controlMode = mOverlayView != null ? mOverlayView.getControlMode() : AgentOverlayView.MODE_HUMAN;
        return resolveEffectiveAppLaunchPolicy(configured, controlMode, mAgentBoundTabId);
    }

    public void recordBlockedDeepLink(String url) {
        mBlockedDeepLinks++;
        mLastBlockedDeepLink = url != null ? url : "";
        emitLog("[HIJACK_SHIELD] Blocked DeepLink -> " + url + " (Total: " + mBlockedDeepLinks + ")");
        if (mListener != null) {
            mListener.onDeepLinkBlocked(url, mBlockedDeepLinks);
        }
    }

    private void handleTrustedHomepageOpenBookmark(String rawUri) {
        if (rawUri == null) return;
        try {
            Uri parsed = Uri.parse(rawUri);
            final String targetUrl = parsed.getQueryParameter("url");
            final String containerId = parsed.getQueryParameter("containerId");
            if (targetUrl != null && !targetUrl.trim().isEmpty()) {
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        openBookmarkUrl(targetUrl, containerId);
                    }
                });
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to parse homepage bookmark link: " + rawUri, e);
        }
    }

    private boolean handleUrlIntercept(final TabSession tab, String url) {
        if (url == null) return false;
        String lower = url.toLowerCase();
        if (lower.startsWith("acid://open-bookmark")) {
            return true;
        }
        if (lower.startsWith("acid://")) {
            final String normalized = normalizeUrl(url);
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    TabSession target = tab != null ? tab : mActiveTab;
                    if (target != null) {
                        loadUrlWithTab(target, normalized, true);
                    }
                }
            });
            return true;
        }
        // Intercept known cloud-drive direct CDN file streams before WebView sends Chrome UA (which gets HTTP 403)
        if (DownloadCoordinator.isCloudDriveDirectStreamUrl(url)) {
            requestDownload(url, null, null, null, null, -1);
            return true;
        }
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("file://")
                || lower.startsWith("about:") || lower.startsWith("javascript:")
                || lower.startsWith("data:") || lower.startsWith("blob:")) {
            return false;
        }

        // Parse external app Intent (supports both intent:// URI_INTENT_SCHEME and custom schemes like bilibili://, bdnetdisk://, etc.)
        Intent intent = null;
        String fallbackUrl = null;
        try {
            if (lower.startsWith("intent:")) {
                intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                if (intent != null) {
                    fallbackUrl = intent.getStringExtra("browser_fallback_url");
                }
            } else {
                intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            }
            if (intent != null) {
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
                intent.setComponent(null);
                if (Build.VERSION.SDK_INT >= 15) {
                    intent.setSelector(null);
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to parse external app URI: " + url, e);
        }

        int policy = getEffectiveAppLaunchPolicy();

        // Level 1: Complete Block (also enforced automatically whenever Agent mode is active)
        if (policy == AcidSettings.APP_LAUNCH_BLOCK) {
            recordBlockedDeepLink(url);
            return true;
        }

        // Check if an installed app on the device can handle this Intent
        PackageManager pm = mContext != null ? mContext.getPackageManager() : null;
        android.content.pm.ResolveInfo ri = (intent != null && pm != null) ? pm.resolveActivity(intent, 0) : null;
        if (ri == null) {
            if (fallbackUrl != null && (fallbackUrl.startsWith("http://") || fallbackUrl.startsWith("https://"))) {
                final String fb = fallbackUrl;
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        TabSession target = tab != null ? tab : mActiveTab;
                        if (target != null) {
                            loadUrlWithTab(target, fb, false);
                        }
                    }
                });
                return true;
            }
            recordBlockedDeepLink(url);
            return true;
        }

        String appName = "";
        try {
            CharSequence label = ri.loadLabel(pm);
            if (label != null) appName = label.toString().trim();
        } catch (Exception ignored) {}
        if (appName.isEmpty()) {
            String scheme = Uri.parse(url).getScheme();
            appName = scheme != null ? scheme : "第三方应用";
        }

        // Level 3: Allow Without Blocking
        if (policy == AcidSettings.APP_LAUNCH_ALLOW) {
            try {
                mContext.startActivity(intent);
                emitLog("[HIJACK_SHIELD] Allowed launching external app (" + appName + ") -> " + url);
            } catch (Exception e) {
                Log.w(TAG, "Failed to launch external app: " + url, e);
            }
            return true;
        }

        // Level 2: Ask Confirmation Dialog ("确定" / "取消")
        long now = System.currentTimeMillis();
        if (url.equals(mLastAskedAppLaunchUrl) && (now - mLastAskedAppLaunchTimeMs) < 1500) {
            return true;
        }
        mLastAskedAppLaunchUrl = url;
        mLastAskedAppLaunchTimeMs = now;
        if (mListener != null) {
            mListener.onAppLaunchConfirmRequested(url, appName, intent);
        } else {
            recordBlockedDeepLink(url);
        }
        return true;
    }

    private String mDefaultUserAgent = null;

    public static String sanitizeDefaultUserAgent(String raw) {
        if (raw == null || raw.isEmpty()) return UA_MOBILE;
        // Standardize to standalone Chrome: strip embedded WebView markers "; wv", "(wv; ", and "Version/X.X"
        String cleaned = raw
            .replaceAll(";\\s*wv(?=\\s*[;)])", "")
            .replaceAll("\\(\\s*wv\\s*;\\s*", "(")
            .replaceAll("\\bVersion/\\d+(?:\\.\\d+)*\\s*", "");
        cleaned = cleaned.replaceAll("\\s{2,}", " ").replace("( ", "(").trim();
        return cleaned.isEmpty() ? UA_MOBILE : cleaned;
    }

    public String getDefaultUserAgent() {
        if (mDefaultUserAgent == null && mContext != null) {
            try {
                mDefaultUserAgent = sanitizeDefaultUserAgent(WebSettings.getDefaultUserAgent(mContext));
            } catch (Exception e) {
                mDefaultUserAgent = UA_MOBILE;
            }
        }
        return mDefaultUserAgent != null ? mDefaultUserAgent : UA_MOBILE;
    }

    private boolean isBlockedByProxyFreeze(TabSession tab, Uri uri) {
        if (mGeckoRuntime != null) return false;
        if (tab == null || !tab.proxyFrozen || uri == null) return false;
        String scheme = uri.getScheme();
        if (scheme == null) return false;
        String low = scheme.toLowerCase(java.util.Locale.ROOT);
        if (!"http".equals(low) && !"https".equals(low)) return false;
        String host = uri.getHost();
        if (host != null) {
            String h = host.toLowerCase(java.util.Locale.ROOT);
            if ("127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h)) {
                return false;
            }
        }
        return true;
    }

    private static WebResourceResponse buildProxyFrozen503Response() {
        return new WebResourceResponse(
            "text/plain",
            "UTF-8",
            503,
            "Proxy Switching",
            Collections.<String, String>emptyMap(),
            new java.io.ByteArrayInputStream(new byte[0])
        );
    }

    private String getGoogleSignInMode() {
        return mSitePrivacyManager != null
            ? mSitePrivacyManager.getGoogleSignInMode()
            : VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_EDGE;
    }

    private boolean isGoogleSignInCompatEnabled() {
        return !VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_OFF.equals(getGoogleSignInMode());
    }

    private void syncGoogleAuthCompatForTargetUrl(TabSession tab, String url) {
        if (tab == null || tab.webView == null) return;
        String mode = getGoogleSignInMode();
        if (!VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_OFF.equals(mode) && VeilContainerEnv.isGoogleAuthUrl(url)) {
            if (!mode.equals(tab.activeGoogleAuthMode)) {
                enterGoogleAuthCompatMode(tab, mode);
            }
        } else if (tab.isGoogleAuthCompatActive() && !VeilContainerEnv.isGoogleAuthUrl(url)) {
            exitGoogleAuthCompatMode(tab);
        } else if (!VeilContainerEnv.isGoogleAuthUrl(url)) {
            tab.googleAuthReloadGuard = 0;
            tab.googleAuthLastRedirectUrl = "";
        }
    }

    private boolean handleGoogleAuthNavigationPreIntercept(TabSession tab, WebView view, String url) {
        if (tab == null || tab.webView == null || url == null) return false;
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false;
        String mode = getGoogleSignInMode();
        if (!VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_OFF.equals(mode) && VeilContainerEnv.isGoogleAuthUrl(url)) {
            if (!mode.equals(tab.activeGoogleAuthMode)) {
                enterGoogleAuthCompatMode(tab, mode);
                if (tab.googleAuthReloadGuard < 1) {
                    tab.googleAuthReloadGuard++;
                    tab.googleAuthLastRedirectUrl = url;
                    loadWebViewUrlWithVeilHeaders(tab, view != null ? view : tab.webView, url);
                    return true;
                }
            }
            return false;
        }
        if (tab.isGoogleAuthCompatActive() && !VeilContainerEnv.isGoogleAuthUrl(url)) {
            exitGoogleAuthCompatMode(tab);
        }
        return false;
    }

    private void enterGoogleAuthCompatMode(TabSession tab, String mode) {
        if (tab == null || tab.webView == null) return;
        String normMode = VeilSitePrivacyManager.normalizeGoogleSignInMode(mode);
        if (VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_OFF.equals(normMode)) {
            exitGoogleAuthCompatMode(tab);
            return;
        }
        tab.activeGoogleAuthMode = normMode;
        if (VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_CLEAN_CHROME.equals(normMode)) {
            VeilContainerEnv.applyGoogleSignInCleanChromeToWebSettings(mContext, tab.webView.getSettings());
        } else {
            VeilContainerEnv.applyGoogleSignInEdgeToWebSettings(mContext, tab.webView.getSettings());
        }
        if (mUserscriptManager != null) {
            mUserscriptManager.detachFromWebView(tab.webView);
        }
        if (mExtensionRuntime != null) {
            mExtensionRuntime.detachFromWebView(tab.webView);
        }
        // Pause all VeilAntiDetectJs prototype-chain hooks during Google Auth so BotGuard sees clean native Chromium
        removeVeilScriptHandler(tab);
    }

    private void exitGoogleAuthCompatMode(TabSession tab) {
        if (tab == null || tab.webView == null) return;
        if (!tab.isGoogleAuthCompatActive()) return;
        tab.activeGoogleAuthMode = "";
        tab.googleAuthReloadGuard = 0;
        tab.googleAuthLastRedirectUrl = "";
        applyIdentityToSettings(tab, tab.isDesktopMode);
        installVeilDocumentStartScript(tab, true);
        VeilContainerEnv.Profile tabEnv = getProfileForTab(tab);
        if (mUserscriptManager != null) {
            mUserscriptManager.syncBridgeAttachment(tab.webView, tab.url);
        }
        if (mExtensionRuntime != null) {
            mExtensionRuntime.syncPageBridge(tab.webView, tab.url, tab.containerId, tabEnv != null && tabEnv.isIsolated());
        }
    }

    private void applyIdentityToSettings(TabSession tab, boolean desktopMode) {
        if (tab == null || tab.webView == null) return;
        String mode = getGoogleSignInMode();
        if (tab.isGoogleAuthCompatActive() && !VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_OFF.equals(mode)) {
            if (VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_CLEAN_CHROME.equals(mode)) {
                VeilContainerEnv.applyGoogleSignInCleanChromeToWebSettings(mContext, tab.webView.getSettings());
            } else {
                VeilContainerEnv.applyGoogleSignInEdgeToWebSettings(mContext, tab.webView.getSettings());
            }
            return;
        }
        VeilContainerEnv.Profile env = getProfileForTab(tab);
        VeilContainerEnv.applyToWebSettings(mContext, tab.webView.getSettings(), env, desktopMode, null);
    }

    private void removeVeilScriptHandler(TabSession tab) {
        if (tab == null) return;
        if (tab.veilScriptHandler != null) {
            try {
                tab.veilScriptHandler.remove();
            } catch (Throwable ignored) {}
            tab.veilScriptHandler = null;
        }
        tab.lastAppliedVeilKey = "";
    }

    private void installVeilDocumentStartScript(TabSession tab, boolean forceReinstall) {
        if (tab == null || tab.webView == null) return;
        if (tab.isGoogleAuthCompatActive() && isGoogleSignInCompatEnabled()) {
            removeVeilScriptHandler(tab);
            return;
        }
        VeilContainerEnv.Profile env = getProfileForTab(tab);
        boolean gpcEnabled = mSitePrivacyManager != null && mSitePrivacyManager.isGpcEnabled();
        if (env == null || !env.isIsolated()) {
            String key = tab.containerId + "|native|gpc=" + gpcEnabled;
            if (!gpcEnabled) {
                removeVeilScriptHandler(tab);
                return;
            }
            if (!forceReinstall && tab.veilScriptHandler != null && key.equals(tab.lastAppliedVeilKey)) {
                return;
            }
            removeVeilScriptHandler(tab);
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    String gpcJs = "(function(){try{if(typeof Navigator!=='undefined'&&Navigator.prototype){Object.defineProperty(Navigator.prototype,'globalPrivacyControl',{get:function(){return true;},configurable:true,enumerable:true});}}catch(e){}})();";
                    tab.veilScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                        tab.webView, gpcJs, Collections.singleton("*")
                    );
                }
            } catch (Throwable t) {
                tab.veilScriptHandler = null;
            }
            tab.lastAppliedVeilKey = key;
            return;
        }
        boolean effectiveDesktop = tab.isDesktopMode || env.desktop;
        String effectiveUa = VeilContainerEnv.buildEffectiveUa(mContext, env, effectiveDesktop, null);
        String key = tab.containerId + "|" + env.preset + "|" + env.timezone + "|" + env.locale + "|" + env.acceptLanguage
            + "|" + env.device + "|" + effectiveDesktop + "|" + env.seed + "|" + env.webrtcMode + "|" + effectiveUa
            + "|gpc=" + gpcEnabled;
        if (!forceReinstall && tab.veilScriptHandler != null && key.equals(tab.lastAppliedVeilKey)) {
            return;
        }
        removeVeilScriptHandler(tab);
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                String antiJs = VeilAntiDetectJs.build(mContext, env, effectiveDesktop, effectiveUa, "acid://", gpcEnabled);
                if (antiJs != null && !antiJs.isEmpty()) {
                    tab.veilScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                        tab.webView, antiJs, Collections.singleton("*")
                    );
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "addDocumentStartJavaScript failed, using onPageStarted fallback", t);
            tab.veilScriptHandler = null;
        }
        tab.lastAppliedVeilKey = key;
    }

    private void loadWebViewUrlWithVeilHeaders(TabSession tab, WebView wv, String url) {
        if (wv == null || url == null) return;
        if (url.startsWith("http://") || url.startsWith("https://")) {
            VeilContainerEnv.Profile env = getProfileForTab(tab);
            boolean gpcEnabled = mSitePrivacyManager != null && mSitePrivacyManager.isGpcEnabled();
            Map<String, String> headers = VeilContainerEnv.extraHeaders(env, gpcEnabled);
            if (headers != null && !headers.isEmpty()) {
                wv.loadUrl(url, headers);
                return;
            }
        }
        wv.loadUrl(url);
    }

    public void syncPrivacySettingsToTabs() {
        boolean antiTracking = mSitePrivacyManager == null || mSitePrivacyManager.isAntiTrackingEnabled();
        boolean allowThirdParty = mSitePrivacyManager == null || !mSitePrivacyManager.isBlockThirdPartyCookies();
        boolean blockAutoplay = mSitePrivacyManager != null && mSitePrivacyManager.isBlockAutoplayMedia();
        boolean gpcEnabled = mSitePrivacyManager != null && mSitePrivacyManager.isGpcEnabled();
        if (mGeckoRuntime != null) {
            mGeckoRuntime.applyPrivacySettings(antiTracking, !allowThirdParty);
            if (mGeckoRuntime.setGpcEnabled(gpcEnabled)) {
                mGeckoRuntime.syncProxyRoutesAsync(mContainerManager, mSubscriptionManager, mMihomoEngine, null);
            }
        }
        String latestGoogleMode = getGoogleSignInMode();
        boolean googleCompatEnabled = !VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_OFF.equals(latestGoogleMode);
        for (TabSession t : mTabs) {
            if (t == null) continue;
            if (t.geckoSession != null) {
                try {
                    t.geckoSession.getSettings().setUseTrackingProtection(
                        antiTracking || (mDataStore == null || mDataStore.isAdBlockEnabled())
                    );
                } catch (Throwable ignored) {}
            }
            if (t.webView == null) continue;
            try {
                CookieManager cm = mContainerManager != null
                    ? mContainerManager.getCookieManager(t.containerId)
                    : CookieManager.getInstance();
                if (cm != null && Build.VERSION.SDK_INT >= 21) {
                    cm.setAcceptThirdPartyCookies(t.webView, allowThirdParty);
                }
            } catch (Throwable ignored) {}
            try {
                if (Build.VERSION.SDK_INT >= 17) {
                    t.webView.getSettings().setMediaPlaybackRequiresUserGesture(blockAutoplay);
                }
            } catch (Throwable ignored) {}
            boolean wasAuthActive = t.isGoogleAuthCompatActive();
            boolean onGoogleAuthUrl = VeilContainerEnv.isGoogleAuthUrl(t.url);
            boolean authChanged = false;
            if (wasAuthActive) {
                if (!googleCompatEnabled) {
                    exitGoogleAuthCompatMode(t);
                    authChanged = true;
                } else if (!latestGoogleMode.equals(t.activeGoogleAuthMode)) {
                    enterGoogleAuthCompatMode(t, latestGoogleMode);
                    authChanged = true;
                }
            } else if (googleCompatEnabled && onGoogleAuthUrl) {
                enterGoogleAuthCompatMode(t, latestGoogleMode);
                authChanged = true;
            } else {
                installVeilDocumentStartScript(t, true);
            }
            if (authChanged && t == mActiveTab && onGoogleAuthUrl) {
                t.webView.reload();
            }
        }
    }

    public VeilContainerEnv.Profile getContainerEnv() {
        if (mActiveTab != null) {
            return getProfileForTab(mActiveTab);
        }
        if (mContainerManager != null) {
            return mContainerManager.getProfileOrDefault(VeilContainerManager.DEFAULT_CONTAINER_ID);
        }
        return mContainerEnv != null ? mContainerEnv : VeilContainerEnv.NATIVE;
    }

    public void setContainerEnv(VeilContainerEnv.Profile profile, boolean reloadActive) {
        VeilContainerManager.Container activeC = getActiveContainer();
        String targetCid = activeC != null ? activeC.id : VeilContainerManager.DEFAULT_CONTAINER_ID;
        VeilContainerEnv.Profile prev = getContainerEnv();
        VeilContainerEnv.Profile next = profile != null ? profile : VeilContainerEnv.NATIVE;
        boolean desktopChanged = next.desktop != prev.desktop;
        if (mContainerManager != null) {
            mContainerManager.setContainerProfile(targetCid, next);
        } else {
            VeilContainerEnv.saveDefaultProfile(mContext, next);
        }
        mContainerEnv = next;
        if (desktopChanged) {
            mIsDesktopMode = next.desktop;
        }
        reapplyContainerProfileToTabs(targetCid, desktopChanged, next.desktop, reloadActive);
    }

    public void updateContainerAndSync(
        String containerId,
        String label,
        VeilContainerEnv.Profile profile,
        String proxyUrl,
        boolean keep,
        boolean reloadActiveIfBound
    ) {
        if (mContainerManager == null) return;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        VeilContainerManager.Container before = mContainerManager.getContainer(cid);
        boolean prevDesktop = before != null && before.profile != null && before.profile.desktop;
        VeilContainerManager.Container updated = mContainerManager.updateContainer(cid, label, profile, proxyUrl, keep);
        if (updated == null) return;
        boolean desktopChanged = updated.profile.desktop != prevDesktop;
        boolean isActiveContainer = mActiveTab != null && cid.equals(mActiveTab.containerId);
        if (isActiveContainer) {
            mContainerEnv = updated.profile;
            if (desktopChanged) {
                mIsDesktopMode = updated.profile.desktop;
            }
        }
        reapplyContainerProfileToTabs(cid, desktopChanged, updated.profile.desktop, isActiveContainer && reloadActiveIfBound);
    }

    private void reapplyContainerProfileToTabs(
        final String containerId,
        boolean desktopChanged,
        boolean newDesktop,
        final boolean reloadActive
    ) {
        VeilContainerManager.Container container = mContainerManager != null
            ? mContainerManager.resolveContainer(containerId)
            : null;
        VeilContainerEnv.Profile env = container != null ? container.profile : getContainerEnv();
        for (TabSession t : mTabs) {
            if (t == null || !containerId.equals(t.containerId)) continue;
            if (desktopChanged) {
                t.isDesktopMode = newDesktop;
            }
            if (t.webView != null) {
                if (mUserscriptManager != null) {
                    mUserscriptManager.setContainerIdForWebView(t.webView, containerId);
                    mUserscriptManager.setStealthHideBridgeForWebView(t.webView, env.isIsolated());
                    mUserscriptManager.syncBridgeAttachment(t.webView, t.url);
                }
                if (mExtensionRuntime != null) {
                    mExtensionRuntime.syncPageBridge(t.webView, t.url, containerId, env.isIsolated());
                }
                applyIdentityToSettings(t, t.isDesktopMode);
                installVeilDocumentStartScript(t, true);
            }
            if (t.geckoSession != null) {
                try {
                    t.geckoSession.getSettings().setUserAgentMode(t.isDesktopMode
                        ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                        : GeckoSessionSettings.USER_AGENT_MODE_MOBILE);
                    t.geckoSession.getSettings().setViewportMode(t.isDesktopMode
                        ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                        : GeckoSessionSettings.VIEWPORT_MODE_MOBILE);
                    t.geckoSession.getSettings().setUseTrackingProtection(
                        mDataStore == null || mDataStore.isAdBlockEnabled()
                    );
                    t.geckoSession.getSettings().setUserAgentOverride(
                        VeilContainerEnv.buildGeckoSessionUaOverride(mContext, env, t.isDesktopMode)
                    );
                } catch (Throwable ignored) {}
            }
        }

        final TabSession active = mActiveTab;
        final boolean activeMatches = active != null && containerId.equals(active.containerId);
        Runnable afterProxy = new Runnable() {
            @Override
            public void run() {
                if (reloadActive && activeMatches && !active.pendingLazyLoad) {
                    if (active.usingGecko && active.geckoSession != null) {
                        active.geckoSession.reload();
                    } else if (active.webView != null) {
                        String curUrl = active.url;
                        if (curUrl != null && (curUrl.startsWith("http://") || curUrl.startsWith("https://"))) {
                            loadWebViewUrlWithVeilHeaders(active, active.webView, curUrl);
                        } else {
                            active.webView.reload();
                        }
                    }
                }
            }
        };

        if (mGeckoRuntime != null) {
            mGeckoRuntime.syncProxyRoutesAsync(mContainerManager, mSubscriptionManager, mMihomoEngine, new Runnable() {
                @Override
                public void run() {
                    if (mProxyManager != null && mProxyManager.isGeckoBypassMode() && activeMatches && container != null) {
                        mProxyManager.syncMetadataForGeckoContainer(
                            container,
                            mTabs,
                            mGeckoRuntime.getResolvedLocalMixedPort(containerId)
                        );
                    }
                    String routeErr = mGeckoRuntime.getContainerProxyError(containerId);
                    if (routeErr != null && !routeErr.isEmpty() && activeMatches && mContext != null) {
                        AcidFeedback.error(mContext, AcidLocale.tr("容器代理路由异常: ") + routeErr);
                    }
                    if (activeMatches && active != null && active.usingGecko) {
                        afterProxy.run();
                    }
                }
            });
        }
        if (activeMatches && mProxyManager != null && container != null) {
            mProxyManager.applyForContainer(
                container,
                mContainerManager,
                mTabs,
                (active != null && active.usingGecko) ? null : afterProxy
            );
        } else if (mGeckoRuntime == null || !activeMatches || active == null || !active.usingGecko) {
            afterProxy.run();
        }

        if (mListener != null) {
            mListener.onModeChanged(isDesktopMode(), mOverlayView != null ? mOverlayView.getControlMode() : AgentOverlayView.MODE_HUMAN, mSomEnabled);
            mListener.onActiveContainerChanged(getActiveContainer());
        }
        schedulePersistTabSession();
    }

    public boolean deleteContainerAndTabs(String containerId) {
        if (mContainerManager == null) return false;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        if (VeilContainerManager.DEFAULT_CONTAINER_ID.equals(cid)) {
            return false;
        }
        List<TabSession> boundTabs = new ArrayList<TabSession>();
        for (TabSession t : mTabs) {
            if (t != null && cid.equals(t.containerId)) {
                boundTabs.add(t);
            }
        }
        for (TabSession t : boundTabs) {
            closeTab(t.id);
        }
        boolean deleted = mContainerManager.deleteContainer(cid);
        if (deleted) {
            mContainerPinnedTabIds.remove(cid);
            if (mContainerPinnedTargets.remove(cid) != null) {
                savePersistedPinnedTargets();
            }
            if (mGeckoRuntime != null) {
                mGeckoRuntime.clearCookiesAsync(cid, "", new VeilGeckoRuntime.CookieOpCallback() {
                    @Override
                    public void onComplete(boolean ok, int count, String error) {}
                });
                mGeckoRuntime.clearSessionContextData(cid);
            }
            if (mVeilCookieManager != null) {
                mVeilCookieManager.deleteSnapshotsForContainer(cid);
            }
            if (mKeepAliveManager != null) {
                mKeepAliveManager.deleteRulesForContainer(cid);
            }
            if (mSitePrivacyManager != null) {
                mSitePrivacyManager.deleteRulesForContainer(cid);
            }
            if (mDataStore != null) {
                mDataStore.clearHistoryForContainer(cid);
            }
        }
        if (mListener != null) {
            mListener.onTabsChanged(mTabs.size(), mActiveTab != null ? mActiveTab.id : -1);
            mListener.onActiveContainerChanged(getActiveContainer());
        }
        return deleted;
    }

    public void switchVeilPreset(String presetId, boolean reloadActive) {
        VeilContainerEnv.Profile next = VeilContainerEnv.switchPreset(getContainerEnv(), presetId);
        setContainerEnv(next, reloadActive);
    }

    public void setVeilWebrtcMode(String webrtcMode, boolean reloadActive) {
        VeilContainerEnv.Profile cur = getContainerEnv();
        if (!cur.isIsolated()) return;
        setContainerEnv(cur.withWebrtcMode(webrtcMode), reloadActive);
    }

    public void randomizeVeilFingerprint(boolean reloadActive) {
        VeilContainerEnv.Profile next = VeilContainerEnv.randomize(getContainerEnv());
        setContainerEnv(next, reloadActive);
    }

    private void applyIncognitoToSettings(WebView wv, boolean incognito) {
        if (wv == null) return;
        WebSettings s = wv.getSettings();
        s.setCacheMode(incognito ? WebSettings.LOAD_NO_CACHE : WebSettings.LOAD_DEFAULT);
        s.setSaveFormData(!incognito);
    }

    public boolean isIncognitoMode() {
        return mIncognitoMode;
    }

    /**
     * Flushes pending cookies to disk, at most once per {@link #COOKIE_FLUSH_THROTTLE_MS}.
     *
     * <p>Safe to call from the UI thread: the throttle keeps the synchronous disk write off the
     * hot page-load path, while explicit callers ({@code onPause}, teardown) can use
     * {@link #flushCookiesNow()} when the write must happen immediately.
     */
    public void flushCookies() {
        if (Build.VERSION.SDK_INT < 21) return;
        long now = System.currentTimeMillis();
        if (!shouldFlushCookies(mLastCookieFlushMs, now, COOKIE_FLUSH_THROTTLE_MS)) {
            return;
        }
        mLastCookieFlushMs = now;
        try {
            CookieManager.getInstance().flush();
            if (mContainerManager != null) {
                java.util.Set<String> seen = new java.util.HashSet<String>();
                for (TabSession t : mTabs) {
                    if (t != null && !VeilContainerManager.DEFAULT_CONTAINER_ID.equals(t.containerId) && seen.add(t.containerId)) {
                        mContainerManager.getCookieManager(t.containerId).flush();
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to flush cookies", e);
        }
    }

    /**
     * Pure throttle predicate behind {@link #flushCookies()}, extracted so the window logic is
     * testable on the host JVM (a real BrowserController needs a WebView).
     *
     * @param lastFlushMs    timestamp of the previous flush, or {@code 0} for "never flushed"
     * @param nowMs          current time
     * @param throttleMs     minimum spacing between flushes
     * @return true when a flush should happen now
     */
    public static boolean shouldFlushCookies(long lastFlushMs, long nowMs, long throttleMs) {
        if (lastFlushMs == 0L) return true;                 // never flushed: always allow
        if (nowMs < lastFlushMs) return true;               // clock went backwards: fail open
        return (nowMs - lastFlushMs) >= throttleMs;
    }

    /** Flushes cookies unconditionally for a specific container; safe for isolated profiles. */
    public void flushContainerCookiesNow(String containerId) {
        if (Build.VERSION.SDK_INT < 21) return;
        mLastCookieFlushMs = System.currentTimeMillis();
        VeilCookieManager.flushContainerCookies(containerId);
    }

    /** Flushes cookies unconditionally; use when the write must not be skipped. */
    public void flushCookiesNow() {
        if (Build.VERSION.SDK_INT < 21) return;
        mLastCookieFlushMs = System.currentTimeMillis();
        try {
            VeilCookieManager.flushContainerCookies(VeilContainerManager.DEFAULT_CONTAINER_ID);
            java.util.Set<String> seen = new java.util.HashSet<String>();
            for (TabSession t : mTabs) {
                if (t != null && !VeilContainerManager.DEFAULT_CONTAINER_ID.equals(t.containerId) && seen.add(t.containerId)) {
                    VeilCookieManager.flushContainerCookies(t.containerId);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to flush cookies", e);
        }
    }

    public void setIncognitoMode(boolean incognito) {
        boolean wasIncognito = mIncognitoMode;
        mIncognitoMode = incognito;
        if (mGeckoView != null) {
            try { mGeckoView.releaseSession(); } catch (Throwable ignored) {}
        }
        for (TabSession t : mTabs) {
            applyIncognitoToSettings(t.webView, incognito);
            if (t.geckoSession != null && wasIncognito != incognito) {
                if (mGeckoPromptHelper != null) {
                    mGeckoPromptHelper.dismissPromptsForSession(t.geckoSession);
                }
                if (mGeckoExtManager != null) {
                    mGeckoExtManager.setTabActive(t.geckoSession, false);
                }
                try { t.geckoSession.close(); } catch (Throwable ignored) {}
                t.geckoSession = null;
                if (t.usingGecko && isRealWebPageUrl(t.url)) {
                    if (t == mActiveTab) {
                        final TabSession activeGeckoTab = t;
                        final String reloadUrl = t.url;
                        openGeckoTabSession(activeGeckoTab, new Runnable() {
                            @Override
                            public void run() {
                                syncActiveRenderSurface();
                                if (activeGeckoTab.geckoSession != null && reloadUrl.equals(activeGeckoTab.url)) {
                                    activeGeckoTab.geckoSession.loadUri(reloadUrl);
                                }
                            }
                        });
                    } else {
                        t.pendingLazyLoad = true;
                    }
                }
            }
        }
        if (wasIncognito && !incognito) {
            clearAllCache();
            if (mGeckoRuntime != null) {
                mGeckoRuntime.clearPrivateData();
            }
            if (Build.VERSION.SDK_INT >= 21) {
                CookieManager.getInstance().removeSessionCookies(null);
                CookieManager.getInstance().flush();
            }
        }
    }

    private void showHumanJsAlert(String url, String message, final JsResult result) {
        JsDialogHelper.showAlert(mContext, mDarkMode, url, message, result);
    }

    private void showHumanJsConfirm(String url, String message, final JsResult result) {
        JsDialogHelper.showConfirm(mContext, mDarkMode, url, message, result);
    }

    private void showHumanJsPrompt(String url, String message, String defaultValue, final JsPromptResult result) {
        JsDialogHelper.showPrompt(mContext, mDarkMode, url, message, defaultValue, result);
    }

    private void applyDarkModeToSettings(WebView wv, boolean dark) {
        if (wv == null) return;
        wv.setBackgroundColor(AcidTheme.bg(dark));
        WebSettings s = wv.getSettings();
        if (Build.VERSION.SDK_INT >= 29) {
            // Android 10+ 原生 Force Dark (通过反射调用，兼容 SDK 23 基础编译)
            try {
                java.lang.reflect.Method setForceDark = s.getClass().getMethod("setForceDark", int.class);
                // 2 = WebSettings.FORCE_DARK_ON, 0 = WebSettings.FORCE_DARK_OFF
                setForceDark.invoke(s, dark ? 2 : 0);
            } catch (Exception e) {
                // Expected on ROMs that strip the hidden API; fall back to injected CSS.
                Log.w(TAG, "WebSettings.setForceDark unavailable; relying on injected dark CSS", e);
            }

            try {
                java.lang.reflect.Method setForceDarkStrategy = s.getClass().getMethod("setForceDarkStrategy", int.class);
                // 1 = DARK_STRATEGY_USER_AGENT_DARKENING_ONLY (智能变暗，不影响图片和原色)
                setForceDarkStrategy.invoke(s, 1);
            } catch (Exception e) {
                Log.w(TAG, "WebSettings.setForceDarkStrategy unavailable", e);
            }
        }
    }

    private void injectDarkModeCss(WebView wv) {
        if (wv == null) return;
        boolean dark = mDarkMode;
        String js = "javascript:(function(){" +
            "var dark=" + (dark ? "true" : "false") + ";" +
            "if(document.documentElement){" +
            "  document.documentElement.style.colorScheme=dark?'dark':'';" +
            "}" +
            "var meta=document.querySelector('meta[name=\"color-scheme\"]');" +
            "if(dark){" +
            "  if(!meta){" +
            "    meta=document.createElement('meta');" +
            "    meta.name='color-scheme';" +
            "    (document.head||document.documentElement).appendChild(meta);" +
            "  }" +
            "  meta.content='dark light';" +
            "  var el=document.getElementById('__acid_dark_mode');" +
            "  if(!el){" +
            "    el=document.createElement('style');" +
            "    el.id='__acid_dark_mode';" +
            "    el.textContent=':root{color-scheme:dark light!important;}html,body{background-color:#000000;color:#e5e7eb;}a{color:#60a5fa;}';" +
            "    (document.head||document.documentElement).appendChild(el);" +
            "  }" +
            "}else{" +
            "  if(meta)meta.content='light';" +
            "  var el=document.getElementById('__acid_dark_mode');" +
            "  if(el)el.remove();" +
            "}" +
            "})()";
        wv.evaluateJavascript(js, null);
    }

    public static boolean isUserscriptUrl(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        try {
            Uri uri = Uri.parse(url.trim());
            String path = uri.getPath();
            if (path != null && path.toLowerCase().endsWith(".user.js")) {
                return true;
            }
        } catch (Exception ignored) {}
        String cleanUrl = url.split("[?#]")[0].trim().toLowerCase();
        return cleanUrl.endsWith(".user.js");
    }

    @Override
    public String normalizeUrl(String raw) {
        if (raw == null) return getHomeUrl();
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return getHomeUrl();
        if ("acid://home".equalsIgnoreCase(trimmed) || "about:home".equalsIgnoreCase(trimmed)) {
            return getHomeUrl();
        }

        // Native search protocol: acid://search?q=..., about:search?q=...
        if (trimmed.startsWith("acid://search") || trimmed.startsWith("about:search")) {
            String query = "";
            try {
                int qIdx = trimmed.indexOf("?q=");
                if (qIdx < 0) qIdx = trimmed.indexOf("&q=");
                if (qIdx < 0) qIdx = trimmed.indexOf("?wd=");
                if (qIdx < 0) qIdx = trimmed.indexOf("&wd=");
                if (qIdx >= 0) {
                    int valStart = trimmed.indexOf('=', qIdx) + 1;
                    int ampIdx = trimmed.indexOf('&', valStart);
                    String rawVal = ampIdx > 0 ? trimmed.substring(valStart, ampIdx) : trimmed.substring(valStart);
                    query = java.net.URLDecoder.decode(rawVal, "UTF-8").trim();
                }
            } catch (Exception e) {
                query = "";
            }
            if (!query.isEmpty()) {
                if (mDataStore != null) {
                    return mDataStore.buildSearchUrl(query);
                }
                try {
                    return "https://www.google.com/search?q=" + java.net.URLEncoder.encode(query, "UTF-8");
                } catch (Exception e) {
                    return "https://www.google.com/search?q=" + query;
                }
            }
            return getHomeUrl();
        }

        if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("file://") || trimmed.startsWith("javascript:") || trimmed.startsWith("data:") || trimmed.startsWith("about:")) {
            return trimmed;
        }

        String lower = trimmed.toLowerCase();
        if (lower.equals("localhost") || lower.startsWith("localhost:") || lower.startsWith("localhost/")) {
            return shouldDefaultToHttp(trimmed) ? "http://" + trimmed : "https://" + trimmed;
        }

        if (trimmed.contains(" ") || !trimmed.contains(".")) {
            if (mDataStore != null) {
                return mDataStore.buildSearchUrl(trimmed);
            }
            try {
                return "https://www.google.com/search?q=" + java.net.URLEncoder.encode(trimmed, "UTF-8");
            } catch (Exception e) {
                return "https://www.google.com/search?q=" + trimmed;
            }
        }

        if (shouldDefaultToHttp(trimmed)) {
            return "http://" + trimmed;
        }
        return "https://" + trimmed;
    }

    /**
     * Determines whether an input hostname or host:port without an explicit scheme should default
     * to HTTP rather than HTTPS (e.g. localhost, loopback, private RFC 1918 LAN IPs, or non-SSL dev ports).
     */
    public static boolean shouldDefaultToHttp(String input) {
        if (input == null) return false;
        String trimmed = input.trim();
        String lower = trimmed.toLowerCase();
        int slashIdx = lower.indexOf('/');
        String hostPort = slashIdx >= 0 ? lower.substring(0, slashIdx) : lower;
        String host = hostPort;
        int port = -1;

        if (hostPort.startsWith("[")) {
            int closeBracket = hostPort.indexOf(']');
            if (closeBracket > 0) {
                host = hostPort.substring(1, closeBracket);
                if (closeBracket + 1 < hostPort.length() && hostPort.charAt(closeBracket + 1) == ':') {
                    try {
                        port = Integer.parseInt(hostPort.substring(closeBracket + 2));
                    } catch (Exception ignored) {}
                }
            }
        } else {
            int colonIdx = hostPort.lastIndexOf(':');
            if (colonIdx >= 0) {
                host = hostPort.substring(0, colonIdx);
                try {
                    port = Integer.parseInt(hostPort.substring(colonIdx + 1));
                } catch (Exception ignored) {}
            }
        }

        if ("localhost".equals(host) || "127.0.0.1".equals(host) || "0.0.0.0".equals(host) || "::1".equals(host)) {
            return port != 443;
        }
        if (isPrivateOrLocalIp(host)) {
            return port != 443;
        }
        // Explicit development ports (e.g., 3000, 3080, 5000, 8000, 8080, 8317, 9090) default to HTTP unless 443 or 8443
        if (port > 0 && port != 443 && port != 8443) {
            return true;
        }
        return false;
    }

    /**
     * Checks if a host is an IPv4 loopback, private LAN (RFC 1918), carrier-grade NAT, or link-local address.
     */
    public static boolean isPrivateOrLocalIp(String host) {
        if (host == null) return false;
        if ("127.0.0.1".equals(host) || "localhost".equals(host) || "0.0.0.0".equals(host) || "::1".equals(host)) {
            return true;
        }
        String[] parts = host.split("\\.");
        if (parts.length != 4) return false;
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            int c = Integer.parseInt(parts[2]);
            int d = Integer.parseInt(parts[3]);
            if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) return false;
            if (a == 127) return true; // 127.0.0.0/8 loopback
            if (a == 10) return true; // 10.0.0.0/8 private
            if (a == 192 && b == 168) return true; // 192.168.0.0/16 private
            if (a == 172 && (b >= 16 && b <= 31)) return true; // 172.16.0.0/12 private
            if (a == 100 && (b >= 64 && b <= 127)) return true; // 100.64.0.0/10 CGNAT / Tailscale
            if (a == 169 && b == 254) return true; // 169.254.0.0/16 Link-local
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    public static boolean isLocalHomeUrl(String url) {
        if (url == null) return false;
        String trimmed = url.trim();
        if (trimmed.isEmpty() || "acid://home".equalsIgnoreCase(trimmed) || "about:home".equalsIgnoreCase(trimmed)
                || "about:blank".equalsIgnoreCase(trimmed)) {
            return true;
        }
        if (HOME_URL.equals(trimmed)) {
            return true;
        }
        if (trimmed.startsWith("file://") && trimmed.contains("/homepage/index.html")) {
            return true;
        }
        if (trimmed.startsWith("workspace://homepage/index.html")) {
            return true;
        }
        return false;
    }

    private static String stripSingleTrailingSlash(String url) {
        if (url == null) return "";
        int len = url.length();
        if (len > 1 && url.charAt(len - 1) == '/' && !url.endsWith("://")) {
            return url.substring(0, len - 1);
        }
        return url;
    }

    static boolean isHomeUrl(String url, String effectiveHomeUrl) {
        if (isLocalHomeUrl(url)) {
            return true;
        }
        if (effectiveHomeUrl == null || url == null) {
            return false;
        }
        String trimmedUrl = url.trim();
        String trimmedHome = effectiveHomeUrl.trim();
        if (trimmedHome.isEmpty()) {
            return false;
        }
        if (trimmedHome.equals(trimmedUrl)) {
            return true;
        }
        if ((trimmedHome.startsWith("http://") || trimmedHome.startsWith("https://"))
                && stripSingleTrailingSlash(trimmedHome).equals(stripSingleTrailingSlash(trimmedUrl))) {
            return true;
        }
        return false;
    }

    public boolean isHomeUrl(String url) {
        return isHomeUrl(url, getHomeUrl());
    }

    public boolean isCustomViewShowing() {
        return mCustomView != null;
    }

    public boolean hideCustomView() {
        if (mCustomView != null) {
            if (mCustomViewCallback != null) {
                try {
                    mCustomViewCallback.onCustomViewHidden();
                } catch (Exception ignored) {}
                mCustomViewCallback = null;
            }
            mCustomView = null;
            if (mListener != null) {
                mListener.onHideCustomView();
            }
            return true;
        }
        return false;
    }

    public SkillManager getSkillManager() {
        return mSkillManager;
    }

    /**
     * Strictly verifies that {@code url} is either the bundled APK asset homepage
     * ({@code file:///android_asset/homepage/index.html}) or a canonical {@code file://} file
     * inside {@code <workspaceDir>/homepage/}. Remote HTTP(S) URLs ending in
     * {@code /homepage/index.html} and {@code about:blank} are strictly rejected.
     */
    public static boolean isTrustedLocalHomepageFileUrl(String url, File workspaceDir) {
        if (url == null) return false;
        String clean = url.trim();
        int qIdx = clean.indexOf('?');
        if (qIdx >= 0) clean = clean.substring(0, qIdx);
        int hIdx = clean.indexOf('#');
        if (hIdx >= 0) clean = clean.substring(0, hIdx);
        if (clean.isEmpty()) return false;

        if (HOME_URL.equals(clean)) {
            return true;
        }
        String lower = clean.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("file://")) {
            return false;
        }
        if (lower.startsWith("file:///android_asset/")) {
            return false;
        }
        if (workspaceDir == null) {
            return false;
        }
        try {
            String rawPath = clean.substring("file://".length());
            rawPath = java.net.URLDecoder.decode(rawPath, "UTF-8");
            File targetCanon = new File(rawPath).getCanonicalFile();
            File homeDirCanon = new File(workspaceDir, "homepage").getCanonicalFile();
            String homePrefix = homeDirCanon.getPath() + File.separator;
            return targetCanon.getPath().startsWith(homePrefix);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Rejects subresource requests to {@code acid-favicon.local} carrying an external web
     * {@code Origin} or {@code Referer} header (local {@code file://} pages send {@code Origin: null}
     * or omit {@code Origin}/{@code Referer}).
     */
    public static boolean isAllowedLocalHomeRequestHeaders(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) return true;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            String k = entry.getKey().trim().toLowerCase(java.util.Locale.ROOT);
            String v = entry.getValue().trim().toLowerCase(java.util.Locale.ROOT);
            if (v.isEmpty()) continue;
            if ("origin".equals(k)) {
                if (!"null".equals(v) && !v.startsWith("file://")) {
                    return false;
                }
            } else if ("referer".equals(k)) {
                if (!v.startsWith("file://")) {
                    return false;
                }
            }
        }
        return true;
    }

    private WebResourceResponse interceptFaviconRequest(Uri reqUri) {
        if (reqUri == null) return null;
        String path = reqUri.getPath();
        if (path != null && path.endsWith("/preload.js")) {
            String lang = AcidLocale.isEn() ? "en" : "zh";
            String js = "window.__ACID_LANG=\"" + lang + "\";window.__INITIAL_BOOKMARKS=" + buildBookmarksJsonWithCachedIcons().toString() + ";";
            byte[] jsBytes = js.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            WebResourceResponse resp = new WebResourceResponse(
                "application/javascript", "UTF-8", new java.io.ByteArrayInputStream(jsBytes)
            );
            if (Build.VERSION.SDK_INT >= 21) {
                java.util.Map<String, String> headers = new java.util.HashMap<String, String>();
                headers.put("Cache-Control", "no-store");
                headers.put("X-Content-Type-Options", "nosniff");
                resp.setResponseHeaders(headers);
            }
            return resp;
        }
        return FaviconManager.getInstance(mContext).interceptFaviconWebRequest(reqUri);
    }
    public static final int MAX_INLINE_HOMEPAGE_ICONS = 36;

    private org.json.JSONArray buildBookmarksJsonWithCachedIcons() {
        org.json.JSONArray arr = new org.json.JSONArray();
        if (mDataStore == null) return arr;
        List<BrowserDataStore.EntryItem> items = mDataStore.loadBookmarks();
        FaviconManager fm = FaviconManager.getInstance(mContext);
        if (items != null) {
            for (int i = 0; i < items.size(); i++) {
                BrowserDataStore.EntryItem it = items.get(i);
                if (it == null) continue;
                try {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("title", it.title);
                    o.put("url", it.url);
                    if (it.folder != null && !it.folder.isEmpty()) {
                        o.put("folder", it.folder);
                    }
                    if (it.containerId != null && !it.containerId.isEmpty()) {
                        o.put("containerId", it.containerId);
                        if (!VeilContainerManager.DEFAULT_CONTAINER_ID.equals(it.containerId)
                                && mContainerManager != null) {
                            VeilContainerManager.Container c = mContainerManager.getContainer(it.containerId);
                            if (c != null && c.color != null && !c.color.isEmpty()) {
                                o.put("containerColor", c.color);
                            }
                        }
                    }
                    if (i < MAX_INLINE_HOMEPAGE_ICONS) {
                        String dataUri = fm.getFaviconDataUriFast(it.url);
                        if (dataUri != null) {
                            o.put("cachedIcon", dataUri);
                        }
                    }
                    arr.put(o);
                } catch (Exception ignored) {}
            }
        }
        return arr;
    }

    public void pushBookmarksToActiveHomeTabs() {
        if (mDataStore == null) return;
        AcidAsync.run(new Runnable() {
            @Override
            public void run() {
                if (mDataStore == null) return;
                org.json.JSONArray arr = buildBookmarksJsonWithCachedIcons();
                final String lang = AcidLocale.isEn() ? "en" : "zh";
                final String js = "try{if(window.__updateAcidLanguage){window.__updateAcidLanguage('" + lang + "');}if(window.__updateAcidBookmarks){window.__updateAcidBookmarks(" + arr.toString() + ");}}catch(e){}";
                mMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        for (TabSession t : mTabs) {
                            if (t != null && t.webView != null && !t.pendingLazyLoad
                                    && isTrustedLocalHomepageFileUrl(t.url, getWorkspaceDir())) {
                                if (Build.VERSION.SDK_INT >= 19) {
                                    t.webView.evaluateJavascript(js, null);
                                } else {
                                    t.webView.loadUrl("javascript:" + js);
                                }
                            }
                        }
                    }
                });
            }
        });
    }

    public void pushLanguageToActiveHomeTabs() {
        final boolean en = AcidLocale.isEn();
        final String lang = en ? "en" : "zh";
        final String quote = en ? "Ask Agent to customize your homepage" : "你可以让Agent帮你自定义主页";
        final String ph = en ? "Search or enter URL..." : "搜索或输入网址...";
        final String js = "try{"
            + "window.__ACID_LANG='" + lang + "';"
            + "if(window.__updateAcidLanguage){window.__updateAcidLanguage('" + lang + "');}"
            + "else{"
            + "var q=document.getElementById('quote-text');if(q&&(q.textContent==='你可以让Agent帮你自定义主页'||q.textContent==='Ask Agent to customize your homepage'))q.textContent='" + quote + "';"
            + "var s=document.getElementById('search-input');if(s&&(!s.placeholder||s.placeholder==='搜索或输入网址...'||s.placeholder==='Search or enter URL...'))s.placeholder='" + ph + "';"
            + "}"
            + "}catch(e){}";
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                for (TabSession t : mTabs) {
                    if (t != null && t.webView != null && !t.pendingLazyLoad
                            && isTrustedLocalHomepageFileUrl(t.url, getWorkspaceDir())) {
                        if (Build.VERSION.SDK_INT >= 19) {
                            t.webView.evaluateJavascript(js, null);
                        } else {
                            t.webView.loadUrl("javascript:" + js);
                        }
                    }
                }
            }
        });
    }

    /** Reloads any open local homepage tabs so restored custom homepages appear immediately. */
    public void reloadLocalHomeTabs() {
        final String targetHome = getHomeUrl();
        final File wsDir = getWorkspaceDir();
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                for (TabSession t : mTabs) {
                    if (t != null && t.webView != null && isTrustedLocalHomepageFileUrl(t.url, wsDir)) {
                        if (t.pendingLazyLoad) {
                            t.url = targetHome;
                        } else {
                            t.webView.loadUrl(targetHome);
                        }
                    }
                }
            }
        });
    }

    public String getHomeUrl() {
        if (mDataStore != null) {
            return mDataStore.getEffectiveHomeUrl();
        }
        return HOME_URL;
    }

    public void clearAllCache() {
        for (TabSession t : mTabs) {
            if (t.webView != null) {
                t.webView.clearCache(true);
            }
        }
    }

    public void clearAllHistory() {
        for (TabSession t : mTabs) {
            if (t.webView != null) {
                t.webView.clearHistory();
            }
        }
    }

    public BrowserDataStore getDataStore() {
        return mDataStore;
    }

    public void setWebDebuggingEnabled(boolean enabled) {
        if (Build.VERSION.SDK_INT >= 19) {
            try {
                WebView.setWebContentsDebuggingEnabled(enabled);
            } catch (Exception e) {
                Log.w(TAG, "Failed to toggle web contents debugging", e);
            }
        }
    }

    private void applyTextZoomToSettings(WebView wv, int zoom) {
        if (wv == null) return;
        int clamped = AcidSettings.WEB_TEXT_ZOOM.sanitize(Integer.valueOf(zoom)).intValue();
        WebSettings s = wv.getSettings();
        if (s.getTextZoom() != clamped) {
            s.setTextZoom(clamped);
        }
    }

    private int getPageZoomPercentForTab(TabSession tab, String url) {
        String targetUrl = (url != null && !url.isEmpty()) ? url : (tab != null ? tab.url : "");
        if (!VeilPinchZoom.isEligibleZoomUrl(targetUrl)) {
            return 100;
        }
        if (mDataStore != null) {
            String host = VeilCookieManager.extractRawHost(targetUrl);
            if (!host.isEmpty()) {
                int saved = mDataStore.getPageZoomForHost(host);
                if (tab != null) {
                    tab.zoomPercent = saved;
                }
                return saved;
            }
        }
        return tab != null ? VeilPinchZoom.clamp(tab.zoomPercent) : 100;
    }

    private void setPageZoomPercentForTab(TabSession tab, String url, int pct) {
        int clamped = VeilPinchZoom.clamp(pct);
        if (tab != null) {
            tab.zoomPercent = clamped;
        }
        String targetUrl = (url != null && !url.isEmpty()) ? url : (tab != null ? tab.url : "");
        if (mDataStore != null && VeilPinchZoom.isEligibleZoomUrl(targetUrl)) {
            String host = VeilCookieManager.extractRawHost(targetUrl);
            if (!host.isEmpty()) {
                mDataStore.setPageZoomForHost(host, clamped);
            }
        }
    }

    private void syncGeckoPageZoomForTab(TabSession tab) {
        if (tab == null || !tab.usingGecko || mGeckoRuntime == null || mGeckoView == null) return;
        String url = tab.url;
        if (!VeilPinchZoom.isEligibleZoomUrl(url)) return;
        int pct = getPageZoomPercentForTab(tab, url);
        boolean desktop = tab.isDesktopMode && DesktopViewportManager.isEligibleUrl(url);
        int widthPx = mGeckoView.getWidth();
        if (widthPx <= 0 && mContext != null) {
            widthPx = mContext.getResources().getDisplayMetrics().widthPixels;
        }
        float density = mContext != null ? mContext.getResources().getDisplayMetrics().density : 1.0f;
        VeilPinchZoom.ViewportSpec spec = VeilPinchZoom.computeViewportSpec(pct, widthPx, density, desktop);
        mGeckoRuntime.applyPageReflowZoom(url, spec, false);
    }

    public void setWebTextZoom(int zoom) {
        int clamped = AcidSettings.WEB_TEXT_ZOOM.sanitize(Integer.valueOf(zoom)).intValue();
        if (mGeckoRuntime != null) {
            mGeckoRuntime.setFontSizeFactor(clamped / 100f);
        }
        for (TabSession t : mTabs) {
            applyTextZoomToSettings(t.webView, clamped);
        }
        if (mActiveTab != null && mActiveTab.usingGecko) {
            syncGeckoPageZoomForTab(mActiveTab);
        }
    }

    public void setBlockImages(boolean block) {
        boolean changed = false;
        for (TabSession t : mTabs) {
            if (t.webView != null) {
                WebSettings s = t.webView.getSettings();
                if (s.getBlockNetworkImage() != block) {
                    changed = true;
                }
                s.setLoadsImagesAutomatically(!block);
                s.setBlockNetworkImage(block);
            }
        }
        if (changed && mActiveTab != null && mActiveTab.webView != null) {
            mActiveTab.webView.reload();
        }
    }

    @Override
    public void loadUrl(String url) {
        loadUrl(url, true);
    }

    public void loadUrl(String url, boolean userInitiated) {
        final String finalUrl = normalizeUrl(url);
        if (mActiveTab != null && mActiveTab.webView != null) {
            loadUrlWithTab(mActiveTab, finalUrl, userInitiated);
        }
    }

    public void loadUrlWithTab(final TabSession tab, final String url, boolean userInitiated) {
        if (tab == null || tab.webView == null || url == null) return;
        tab.pendingLazyLoad = false;
        if (!url.equals(tab.url)) {
            tab.title = url;
            tab.lastHistoryUrl = "";
            tab.lastHistoryTitle = "";
        }
        tab.url = url;
        if (shouldRenderInGecko(url) && mGeckoRuntime != null) {
            tab.usingGecko = true;
            tab.isLoading = true;
            tab.progress = 10;
            if (tab == mActiveTab) {
                syncAllTabWebViewPolicies();
                syncActiveRenderSurface();
                if (mListener != null) {
                    mListener.onUrlChanged(tab.url, tab.title);
                }
            }
            openGeckoTabSession(tab, new Runnable() {
                @Override
                public void run() {
                    if (tab == mActiveTab) {
                        syncActiveRenderSurface();
                    } else if (tab.geckoSession != null) {
                        try { tab.geckoSession.setActive(true); } catch (Throwable ignored) {}
                        if (mGeckoExtManager != null) mGeckoExtManager.setTabActive(tab.geckoSession, false);
                    }
                    if (tab.geckoSession != null && url.equals(tab.url)) {
                        tab.geckoSession.loadUri(url);
                    }
                }
            });
            schedulePersistTabSession();
            return;
        }
        tab.usingGecko = false;
        if (tab == mActiveTab) {
            syncAllTabWebViewPolicies();
            syncActiveRenderSurface();
        }
        syncGoogleAuthCompatForTargetUrl(tab, url);
        if (mUserscriptManager != null) {
            mUserscriptManager.syncBridgeAttachment(tab.webView, url);
        }
        if (mExtensionRuntime != null) {
            VeilContainerEnv.Profile tabEnv = getProfileForTab(tab);
            mExtensionRuntime.syncPageBridge(tab.webView, url, tab.containerId, tabEnv != null && tabEnv.isIsolated());
        }
        loadWebViewUrlWithVeilHeaders(tab, tab.webView, url);
        schedulePersistTabSession();
    }

    public void applySettingsHotReload() {
        if (mDataStore == null || mApplyingHotReload) return;
        mApplyingHotReload = true;
        try {
            setWebDebuggingEnabled(mDataStore.isWebDebuggingEnabled());
            setBlockImages(mDataStore.isBlockImagesEnabled());
            setWebTextZoom(mDataStore.getWebTextZoom());
            AdBlockManager.getInstance(mContext).syncFromDataStore();
            if (mDarkMode != mDataStore.isDarkMode()) {
                setDarkMode(mDataStore.isDarkMode());
            }
            if (mGeckoRuntime != null && mSitePrivacyManager != null) {
                boolean gpc = mSitePrivacyManager.isGpcEnabled();
                if (mGeckoRuntime.setGpcEnabled(gpc)) {
                    mGeckoRuntime.syncProxyRoutesAsync(mContainerManager, mSubscriptionManager, mMihomoEngine, null);
                }
            }
            if (mListener != null) {
                mListener.onSettingsReloaded();
            }
        } finally {
            mApplyingHotReload = false;
        }
    }

    private void applyDesktopModeToTab(TabSession tab, boolean desktop) {
        if (tab == null) return;
        tab.isDesktopMode = desktop;
        if (tab.geckoSession != null) {
            try {
                tab.geckoSession.getSettings().setUserAgentMode(desktop
                    ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                    : GeckoSessionSettings.USER_AGENT_MODE_MOBILE);
                tab.geckoSession.getSettings().setViewportMode(desktop
                    ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                    : GeckoSessionSettings.VIEWPORT_MODE_MOBILE);
                VeilContainerEnv.Profile tabEnv = getProfileForTab(tab);
                tab.geckoSession.getSettings().setUserAgentOverride(
                    VeilContainerEnv.buildGeckoSessionUaOverride(mContext, tabEnv, desktop)
                );
            } catch (Throwable ignored) {}
            if (tab.usingGecko && !tab.pendingLazyLoad) {
                syncGeckoPageZoomForTab(tab);
            }
        }
        if (tab.webView == null) return;
        applyIdentityToSettings(tab, desktop);
        installVeilDocumentStartScript(tab, false);
        if (!tab.pendingLazyLoad && DesktopViewportManager.isEligibleUrl(tab.url)) {
            DesktopViewportManager.applyDesktopViewport(tab.webView, desktop);
            if (!tab.usingGecko && tab.pinchZoom != null && getPageZoomPercentForTab(tab, tab.url) != 100
                && VeilPinchZoom.isEligibleZoomUrl(tab.url)) {
                tab.pinchZoom.syncCurrentZoom();
            }
        }
    }

    public void setDesktopMode(boolean desktop, boolean reloadCurrent) {
        setDesktopMode(desktop, reloadCurrent, false);
    }

    public boolean setDesktopModeForTab(int tabId, boolean desktop, boolean reloadTarget) {
        TabSession target = getTabById(tabId);
        if (target == null) return false;
        mAutomationDriver.clearAllScreenshotFrames();
        applyDesktopModeToTab(target, desktop);
        if (reloadTarget) {
            reloadTab(target);
        }
        if (target == mActiveTab && mListener != null) {
            mListener.onModeChanged(isDesktopMode(), mOverlayView.getControlMode(), mSomEnabled);
        }
        schedulePersistTabSession();
        return true;
    }

    public void setDesktopMode(boolean desktop, boolean reloadTarget, boolean targetBoundOnly) {
        TabSession boundTab = mAgentBoundTabId > 0 ? getTabById(mAgentBoundTabId) : null;
        if (targetBoundOnly && boundTab != null) {
            mAutomationDriver.clearAllScreenshotFrames();
            applyDesktopModeToTab(boundTab, desktop);
            if (reloadTarget) {
                if (boundTab.usingGecko && boundTab.geckoSession != null) {
                    boundTab.geckoSession.reload();
                } else if (boundTab.webView != null) {
                    boundTab.webView.reload();
                }
            }
            if (boundTab == mActiveTab && mListener != null) {
                mListener.onModeChanged(isDesktopMode(), mOverlayView.getControlMode(), mSomEnabled);
            }
            schedulePersistTabSession();
            return;
        }

        int activeId = (mActiveTab != null) ? mActiveTab.id : -1;
        int reloadTabId = AcidWebView.resolveModeReloadTabId(
            activeId, boundTab != null ? boundTab.id : -1, false
        );

        mAutomationDriver.clearAllScreenshotFrames();
        mIsDesktopMode = desktop;
        VeilContainerEnv.Profile activeProf = getContainerEnv();
        if (activeProf != null && activeProf.desktop != desktop) {
            VeilContainerEnv.Profile updated = activeProf.withDesktop(desktop);
            mContainerEnv = updated;
            if (mContainerManager != null) {
                VeilContainerManager.Container activeC = getActiveContainer();
                if (activeC != null) {
                    mContainerManager.setContainerProfile(activeC.id, updated);
                }
            } else {
                VeilContainerEnv.saveDefaultProfile(mContext, updated);
            }
            if (mGeckoRuntime != null) {
                mGeckoRuntime.syncProxyRoutesAsync(mContainerManager, mSubscriptionManager, mMihomoEngine, null);
            }
        }
        for (TabSession t : mTabs) {
            if (t != mActiveTab && isTabDrivenByAgent(t.id)) {
                continue;
            }
            applyDesktopModeToTab(t, desktop);
        }
        if (reloadTarget) {
            TabSession reloadTab = getTabById(reloadTabId);
            if (reloadTab != null) {
                if (reloadTab.usingGecko && reloadTab.geckoSession != null) {
                    reloadTab.geckoSession.reload();
                } else if (reloadTab.webView != null) {
                    reloadTab.webView.reload();
                }
            }
        }
        if (mListener != null) {
            mListener.onModeChanged(isDesktopMode(), mOverlayView.getControlMode(), mSomEnabled);
        }
        schedulePersistTabSession();
    }

    @Override
    public boolean isDesktopMode() {
        return mActiveTab != null ? mActiveTab.isDesktopMode : mIsDesktopMode;
    }

    public void setControlMode(int mode, String reason) {
        mTakeoverReason = (reason != null) ? reason : "";
        mOverlayView.setControlMode(mode);
        syncAllTabWebViewPolicies();
        if (mListener != null) {
            mListener.onModeChanged(isDesktopMode(), mode, mSomEnabled);
        }
    }

    public int getControlMode() {
        return mOverlayView.getControlMode();
    }

    /**
     * Pure helper determining whether any active external MCP action targets the currently visible
     * foreground tab (so UI renders full foreground intensity vs gentle background edge glow).
     */
    public static boolean isForegroundExternalAiTarget(
        int activeTabId,
        Map<Integer, AtomicInteger> tabCounts
    ) {
        if (tabCounts == null || tabCounts.isEmpty()) return false;
        if (activeTabId > 0) {
            AtomicInteger cnt = tabCounts.get(activeTabId);
            if (cnt != null && cnt.get() > 0) {
                return true;
            }
        }
        AtomicInteger unknownTabCnt = tabCounts.get(-1);
        return unknownTabCnt != null && unknownTabCnt.get() > 0;
    }

    public void onExternalAiActionStart(int targetTabId, String actionName) {
        if ("click".equals(actionName) || "batch".equals(actionName)
            || "drag".equals(actionName) || "select".equals(actionName)) {
            mLastAiClickTimestampMs = System.currentTimeMillis();
        }
        int key = targetTabId == 0 ? -1 : targetTabId;
        AtomicInteger tabCounter = mExternalAiTabCounts.get(key);
        if (tabCounter == null) {
            AtomicInteger fresh = new AtomicInteger(0);
            AtomicInteger existing = mExternalAiTabCounts.putIfAbsent(key, fresh);
            tabCounter = existing != null ? existing : fresh;
        }
        tabCounter.incrementAndGet();
        mExternalAiActiveCount.incrementAndGet();
        postSyncExternalAiGlow();
    }

    public void onExternalAiActionEnd(int targetTabId) {
        int key = targetTabId == 0 ? -1 : targetTabId;
        AtomicInteger tabCounter = mExternalAiTabCounts.get(key);
        if (tabCounter != null) {
            while (true) {
                int cur = tabCounter.get();
                if (cur <= 0) break;
                if (tabCounter.compareAndSet(cur, cur - 1)) {
                    if (cur - 1 <= 0) {
                        mExternalAiTabCounts.remove(key, tabCounter);
                    }
                    break;
                }
            }
        }
        while (true) {
            int curTotal = mExternalAiActiveCount.get();
            if (curTotal <= 0) break;
            if (mExternalAiActiveCount.compareAndSet(curTotal, curTotal - 1)) break;
        }
        postSyncExternalAiGlow();
    }

    private void postSyncExternalAiGlow() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            syncExternalAiGlowOnMain();
        } else {
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    syncExternalAiGlowOnMain();
                }
            });
        }
    }

    public void syncExternalAiGlowOnMain() {
        if (mOverlayView == null) return;
        boolean active = mExternalAiActiveCount.get() > 0;
        int activeTabId = mActiveTab != null ? mActiveTab.id : -1;
        boolean onForeground = active && isForegroundExternalAiTarget(activeTabId, mExternalAiTabCounts);
        mOverlayView.setExternalAiActivity(active, onForeground);
    }

    public String getTakeoverReason() {
        return mTakeoverReason;
    }

    public void setSomEnabled(boolean enabled) {
        mSomEnabled = enabled;
        TabSession target = getTargetTab();
        if (target != null) {
            String js = "if(window.__acidBridge){window.__acidBridge.setSomEnabled(" + enabled + ");}";
            if (target.usingGecko) {
                if (mGeckoRuntime != null) {
                    mGeckoRuntime.evaluateJsInGeckoTabAsync(target.containerId, target.url, target == mActiveTab, js);
                }
            } else if (target.webView != null) {
                try {
                    target.webView.evaluateJavascript(js, null);
                } catch (Exception ignored) {}
            }
        }
        if (mListener != null) {
            mListener.onModeChanged(isDesktopMode(), mOverlayView.getControlMode(), mSomEnabled);
        }
    }

    @Override
    public boolean isSomEnabled() {
        return mSomEnabled;
    }

    public boolean isDarkMode() {
        return mDarkMode;
    }

    public void setDarkMode(boolean dark) {
        mDarkMode = dark;
        if (mGeckoRuntime != null) {
            mGeckoRuntime.applyPreferredColorScheme(dark);
        }
        if (mGeckoView != null) {
            if (mActiveTab != null && mActiveTab.usingGecko && !mActiveTab.geckoFirstPaintDone) {
                mGeckoView.coverUntilFirstPaint(AcidTheme.bg(dark));
            } else {
                mGeckoView.setBackgroundColor(AcidTheme.bg(dark));
            }
        }
        for (TabSession t : mTabs) {
            applyDarkModeToSettings(t.webView, dark);
            if (!t.pendingLazyLoad) {
                injectDarkModeCss(t.webView);
            }
        }
    }

    @Override
    public int getBlockedDeepLinksCount() {
        return mBlockedDeepLinks;
    }

    @Override
    public String getLastBlockedDeepLink() {
        return mLastBlockedDeepLink;
    }

    @Override
    public int getTriggeredDownloadsCount() {
        return mTriggeredDownloads;
    }

    @Override
    public String getLastTriggeredDownloadInfo() {
        return mLastTriggeredDownloadInfo;
    }

    /**
     * Installs a userscript after validation.
     *
     * @return null on success, otherwise a human-readable rejection reason.
     */
    public String installUserscript(String fileName, String content) {
        String error = mUserscriptManager.installUserscript(fileName, content);
        if (error == null) {
            emitLog("[PLUGIN] Userscript installed: " + fileName);
        } else {
            emitLog("[PLUGIN] Userscript rejected: " + error);
        }
        return error;
    }

    /** Runs a script immediately on the active tab, honouring its {@code @match}. */
    public boolean runUserscriptNow(UserscriptMeta meta) {
        TabSession tab = getActiveTab();
        if (tab != null && tab.usingGecko) {
            if (mContext != null) {
                AcidFeedback.info(mContext, AcidLocale.tr("Gecko 引擎网页请安装 Tampermonkey 扩展运行油猴脚本"));
            }
            return false;
        }
        if (tab == null || tab.webView == null) return false;
        boolean ok = mUserscriptManager.runScriptNow(tab.webView, meta);
        emitLog(ok
            ? "[PLUGIN] Ran " + meta.fileName
            : "[PLUGIN] " + meta.fileName + " does not apply to this page");
        return ok;
    }

    /** Menu commands registered by userscripts on the active page. */
    public void queryUserscriptCommands(UserscriptManager.MenuCommandsCallback cb) {
        TabSession tab = getActiveTab();
        mUserscriptManager.queryMenuCommands(tab != null && !tab.usingGecko ? tab.webView : null, cb);
    }

    public void runUserscriptCommand(UserscriptManager.MenuCommand cmd) {
        TabSession tab = getActiveTab();
        if (tab != null && !tab.usingGecko) mUserscriptManager.runMenuCommand(tab.webView, cmd);
    }

    public void toggleDevToolsOnActiveTab() {
        TabSession tab = getActiveTab();
        if (tab != null && tab.usingGecko) {
            if (mContext != null) {
                AcidFeedback.info(mContext, AcidLocale.tr("Gecko 引擎暂不支持内置网页 DevTools 面板"));
            }
            return;
        }
        if (tab != null && tab.webView != null) {
            VeilDevToolsJs.toggle(tab.webView, mDarkMode);
        }
    }

    private String mLastFindQuery = "";

    public void findAllInActivePage(String query) {
        mLastFindQuery = query != null ? query : "";
        TabSession tab = getActiveTab();
        if (tab == null) return;
        if (tab.usingGecko && tab.geckoSession != null) {
            try {
                if (mLastFindQuery.isEmpty()) {
                    tab.geckoSession.getFinder().clear();
                } else {
                    tab.geckoSession.getFinder().find(mLastFindQuery, 0);
                }
            } catch (Throwable ignored) {}
            return;
        }
        if (tab.webView == null) return;
        try {
            if (mLastFindQuery.isEmpty()) {
                tab.webView.clearMatches();
            } else {
                tab.webView.findAllAsync(mLastFindQuery);
            }
        } catch (Throwable ignored) {}
    }

    public void findNextInActivePage(boolean forward) {
        TabSession tab = getActiveTab();
        if (tab == null) return;
        if (tab.usingGecko && tab.geckoSession != null) {
            try {
                if (!mLastFindQuery.isEmpty()) {
                    tab.geckoSession.getFinder().find(
                        mLastFindQuery,
                        forward ? 0 : GeckoSession.FINDER_FIND_BACKWARDS
                    );
                }
            } catch (Throwable ignored) {}
            return;
        }
        if (tab.webView != null) {
            try { tab.webView.findNext(forward); } catch (Throwable ignored) {}
        }
    }

    public void clearFindInActivePage() {
        mLastFindQuery = "";
        TabSession tab = getActiveTab();
        if (tab == null) return;
        if (tab.usingGecko && tab.geckoSession != null) {
            try { tab.geckoSession.getFinder().clear(); } catch (Throwable ignored) {}
            return;
        }
        if (tab.webView != null) {
            try { tab.webView.clearMatches(); } catch (Throwable ignored) {}
        }
    }

    private boolean hasAnyMihomoBoundContainer() {
        if (mContainerManager == null || mSubscriptionManager == null) return false;
        for (VeilContainerManager.Container c : mContainerManager.listContainers()) {
            if (c == null || !c.hasProxy()) continue;
            String raw = c.proxyUrl != null ? c.proxyUrl.trim() : "";
            if (VeilProxySubscriptionManager.isVeilNodeUri(raw)) {
                String nodeId = VeilProxySubscriptionManager.extractNodeId(raw);
                VeilProxySubscriptionManager.ProxyNode node = mSubscriptionManager.getNode(nodeId);
                if (node != null
                    && !node.isDirectTunnelSupported()
                    && node.clashYamlBlock != null
                    && !node.clashYamlBlock.trim().isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    private void handleGeckoProcessTerminated(final TabSession tab, final GeckoSession session, final boolean isCrash) {
        if (tab == null) return;
        if (tab.geckoSession != null && session != null && tab.geckoSession != session) {
            return;
        }
        tab.geckoNeedsRevive = true;
        tab.geckoFirstPaintDone = false;
        tab.geckoSessionOpen = false;
        Log.w(TAG, "Gecko content process terminated (crash=" + isCrash + ") for tab=" + tab.id);
        if (tab == mActiveTab && !mInBackground && !tab.pendingLazyLoad) {
            reviveGeckoTabSession(tab, true);
        }
    }

    private void reviveGeckoTabSession(final TabSession tab, final boolean showToast) {
        if (tab == null || !tab.usingGecko || mGeckoRuntime == null || tab.geckoReviving) {
            return;
        }
        tab.geckoReviving = true;
        tab.geckoNeedsRevive = false;
        tab.geckoFirstPaintDone = false;

        final GeckoSession oldSession = tab.geckoSession;
        if (oldSession != null) {
            if (mGeckoPromptHelper != null) {
                mGeckoPromptHelper.dismissPromptsForSession(oldSession);
            }
            if (mGeckoView != null && mGeckoView.getSession() == oldSession) {
                try {
                    mGeckoView.releaseSession();
                } catch (Throwable ignored) {}
            }
            if (mGeckoExtManager != null) {
                try {
                    mGeckoExtManager.setTabActive(oldSession, false);
                } catch (Throwable ignored) {}
            }
            try {
                oldSession.close();
            } catch (Throwable ignored) {}
            tab.geckoSession = null;
            tab.geckoSessionOpen = false;
        }

        if (mGeckoView != null && tab == mActiveTab) {
            mGeckoView.coverUntilFirstPaint(AcidTheme.bg(mDarkMode));
        }

        final GeckoSession.SessionState savedState = tab.geckoSessionState;
        final String targetUrl = tab.url;
        openGeckoTabSession(tab, new Runnable() {
            @Override
            public void run() {
                tab.geckoReviving = false;
                if (tab == mActiveTab) {
                    syncActiveRenderSurface();
                }
                if (tab.geckoSession != null) {
                    if (savedState != null && !savedState.isEmpty()) {
                        try {
                            tab.geckoSession.restoreState(savedState);
                            return;
                        } catch (Throwable ignored) {}
                    }
                    if (isRealWebPageUrl(targetUrl)) {
                        try {
                            tab.geckoSession.loadUri(targetUrl);
                        } catch (Throwable ignored) {}
                    }
                }
            }
        });

        if (showToast && mContext != null && tab == mActiveTab && !mInBackground) {
            AcidFeedback.info(mContext, AcidLocale.tr("后台页面被系统回收已自动恢复"));
        }
    }

    public void onStart() {
        mInBackground = false;
    }

    public void onStop() {
        mInBackground = true;
    }

    /**
     * Resumes the active WebView timers and rendering pipeline upon app returning to foreground,
     * and silently revives the resident multi-container Mihomo core if Android reclaimed it.
     */
    public void onResume() {
        mInBackground = false;
        if (mGeckoRuntime != null
            && mMihomoEngine != null
            && !mMihomoEngine.isMultiContainerAlive()
            && hasAnyMihomoBoundContainer()) {
            syncGeckoProxyRoutesAsync(null);
        }
        if (mActiveTab != null) {
            if (mActiveTab.usingGecko) {
                if (!mActiveTab.pendingLazyLoad
                    && (mActiveTab.geckoNeedsRevive
                        || mActiveTab.geckoSession == null
                        || !mActiveTab.geckoSession.isOpen())) {
                    mPausedWhileGeckoVisible = false;
                    reviveGeckoTabSession(mActiveTab, true);
                } else if (mActiveTab.geckoSession != null) {
                    try {
                        mActiveTab.geckoSession.setActive(true);
                    } catch (Throwable ignored) {}
                    if (mPausedWhileGeckoVisible && mGeckoView != null) {
                        mPausedWhileGeckoVisible = false;
                        final TabSession resumeTab = mActiveTab;
                        mGeckoView.post(new Runnable() {
                            @Override
                            public void run() {
                                if (mInBackground || resumeTab != mActiveTab || !resumeTab.usingGecko || mGeckoView == null) {
                                    return;
                                }
                                if (resumeTab.geckoNeedsRevive
                                    || resumeTab.geckoSession == null
                                    || !resumeTab.geckoSession.isOpen()) {
                                    reviveGeckoTabSession(resumeTab, true);
                                    return;
                                }
                                try {
                                    if (!resumeTab.geckoFirstPaintDone) {
                                        mGeckoView.coverUntilFirstPaint(AcidTheme.bg(mDarkMode));
                                    } else {
                                        mGeckoView.setBackgroundColor(AcidTheme.bg(mDarkMode));
                                    }
                                    if (mGeckoView.getSession() == resumeTab.geckoSession) {
                                        mGeckoView.releaseSession();
                                    }
                                    mGeckoView.setSession(resumeTab.geckoSession);
                                    mGeckoView.setVisibility(View.VISIBLE);
                                    mGeckoView.bringToFront();
                                    mGeckoView.requestLayout();
                                    mGeckoView.invalidate();
                                } catch (Throwable ignored) {}
                            }
                        });
                    }
                }
            } else if (mActiveTab.webView != null) {
                mPausedWhileGeckoVisible = false;
                try {
                    mActiveTab.webView.onResume();
                    mActiveTab.webView.resumeTimers();
                } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Pauses active WebView execution when app transitions to background.
     */
    public void onPause() {
        mInBackground = true;
        flushTabSessionNow();
        if (mGeckoPinchZoom != null) {
            mGeckoPinchZoom.hideIndicatorImmediately();
        }
        if (mActiveTab != null && mActiveTab.pinchZoom != null) {
            mActiveTab.pinchZoom.hideIndicatorImmediately();
        }
        if (mActiveTab != null) {
            if (mActiveTab.usingGecko && mActiveTab.geckoSession != null) {
                mPausedWhileGeckoVisible = (mGeckoView != null && mGeckoView.getVisibility() == View.VISIBLE);
                try {
                    mActiveTab.geckoSession.setActive(false);
                } catch (Throwable ignored) {}
            } else {
                mPausedWhileGeckoVisible = false;
                if (mActiveTab.webView != null) {
                    try {
                        mActiveTab.webView.onPause();
                    } catch (Exception ignored) {}
                }
            }
        } else {
            mPausedWhileGeckoVisible = false;
        }
        if (mContext != null) {
            try {
                AdBlockManager.getInstance(mContext).flushBlockedCount();
            } catch (Exception ignored) {}
        }
    }

    /**
     * Cascading lifecycle teardown for all browser subsystems, WebViews, and native Chromium contexts.
     */
    // ===================== 文件选择器（网页 <input type="file">） =====================

    /**
     * 网页触发文件选择的入口：把 WebView 的请求转成系统文件选择器。
     * 返回 true 表示已接管——WebView 不会再自己尝试打开任何东西。
     */
    public boolean handleFileChooserRequest(WebView view, ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params) {
        if (callback == null) return false;
        // 上一次请求若还悬着，先给它 null 收尾，否则 WebView 会两边都不回。
        cancelPendingFileChooser("superseded");

        int tabId = -1;
        for (TabSession t : mTabs) {
            if (t.webView == view) {
                tabId = t.id;
                break;
            }
        }
        boolean allowMultiple = (params != null
            && params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE);

        AgentUploadManager.ConsumeOutcome armedOutcome = mUploadManager.consumeForTab(tabId, allowMultiple);
        if (armedOutcome != null) {
            try {
                if (armedOutcome.accepted) {
                    emitLog("[FILE_CHOOSER] Agent/MCP 自动上传 " + armedOutcome.uris.length
                        + " 个工作区文件: " + armedOutcome.summary);
                    callback.onReceiveValue(armedOutcome.uris);
                } else {
                    emitLog("[FILE_CHOOSER] 自动上传被拒绝: " + armedOutcome.errorMessage);
                    callback.onReceiveValue(null);
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to deliver armed upload files", e);
            }
            return true;
        }

        if (getControlMode() == AgentOverlayView.MODE_AGENT) {
            // Agent 无人值守地驱动页面；弹系统选择器会让它卡死在等结果那一步。
            emitLog("[FILE_CHOOSER] 网页请求选择文件，Agent 模式自动取消（需要上传请切回人工模式或使用 upload 动作）");
            try {
                callback.onReceiveValue(null);
            } catch (Exception ignored) {}
            return true;
        }

        mFileChooserCallback = callback;
        mFileChooserAllowMultiple = allowMultiple;
        mFileChooserTabId = tabId;

        Intent intent = buildFileChooserIntent(params);
        emitLog("[FILE_CHOOSER] 网页请求选择文件 -> 打开系统文件选择器");
        if (mListener == null) {
            cancelPendingFileChooser("no-listener");
            return true;
        }
        try {
            mListener.onFileChooserRequested(intent, REQUEST_CODE_FILE_CHOOSER);
        } catch (Exception e) {
            Log.w(TAG, "Failed to launch file chooser", e);
            cancelPendingFileChooser("launch-failed");
        }
        return true;
    }

    /** 宿主 Activity 在 onActivityResult 里把结果交回来。 */
    public void onFileChooserResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST_CODE_FILE_CHOOSER) return;
        ValueCallback<Uri[]> callback = mFileChooserCallback;
        VeilGeckoPromptHelper.FileCallback geckoCb = mGeckoFileCallback;
        boolean allowMultiple = mFileChooserAllowMultiple;
        int targetTabId = mFileChooserTabId;
        mFileChooserCallback = null;
        mGeckoFileCallback = null;
        mFileChooserAllowMultiple = false;
        mFileChooserTabId = -1;
        if (callback == null && geckoCb == null) return;

        Uri[] picked = null;
        if (resultCode == android.app.Activity.RESULT_OK) {
            picked = extractChosenUris(data, allowMultiple);
        }
        emitLog("[FILE_CHOOSER] 回传 " + (picked == null ? 0 : picked.length) + " 个文件给网页");
        if (geckoCb != null) {
            if (picked != null && picked.length > 0) {
                reactivateGeckoTabForFileResult(targetTabId);
            }
            try {
                geckoCb.onFilesSelected(picked);
            } catch (Exception e) {
                Log.w(TAG, "Failed to deliver gecko file chooser result", e);
            }
        }
        if (callback != null) {
            try {
                callback.onReceiveValue(picked);
            } catch (Exception e) {
                Log.w(TAG, "Failed to deliver file chooser result", e);
            }
        }
    }

    private void reactivateGeckoTabForFileResult(int targetTabId) {
        TabSession target = null;
        if (targetTabId > 0) {
            for (TabSession t : mTabs) {
                if (t != null && t.id == targetTabId) {
                    target = t;
                    break;
                }
            }
        }
        if (target == null) {
            target = mActiveTab;
        }
        if (target != null && target.usingGecko && target.geckoSession != null) {
            try {
                if (target.geckoSession.isOpen()) {
                    target.geckoSession.setActive(true);
                }
            } catch (Throwable ignored) {}
        }
    }

    /** 收尾未决请求（页面被关、Activity 销毁、被新请求顶替时）。 */
    public void cancelPendingFileChooser(String reason) {
        ValueCallback<Uri[]> callback = mFileChooserCallback;
        VeilGeckoPromptHelper.FileCallback geckoCb = mGeckoFileCallback;
        mFileChooserCallback = null;
        mGeckoFileCallback = null;
        mFileChooserAllowMultiple = false;
        mFileChooserTabId = -1;
        if (geckoCb != null) {
            try {
                geckoCb.onFilesSelected(null);
            } catch (Exception ignored) {}
        }
        if (callback == null) return;
        try {
            callback.onReceiveValue(null);
        } catch (Exception ignored) {}
        emitLog("[FILE_CHOOSER] 取消未决请求: " + reason);
    }

    private Uri[] extractChosenUris(Intent data, boolean allowMultiple) {
        if (data == null) return null;
        ArrayList<Uri> picked = new ArrayList<Uri>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                ClipData.Item item = clip.getItemAt(i);
                Uri uri = item != null ? item.getUri() : null;
                if (AcidFileProvider.isSafeFileChooserUri(mContext, uri)) {
                    picked.add(uri);
                } else if (uri != null) {
                    emitLog("[FILE_CHOOSER] 已拦截不安全的文件 URI: " + uri.getScheme());
                }
            }
        }
        if (picked.isEmpty() && data.getData() != null) {
            Uri uri = data.getData();
            if (AcidFileProvider.isSafeFileChooserUri(mContext, uri)) {
                picked.add(uri);
            } else {
                emitLog("[FILE_CHOOSER] 已拦截不安全的文件 URI: " + uri.getScheme());
            }
        }
        if (picked.isEmpty()) return null;
        if (!allowMultiple && picked.size() > 1) {
            return new Uri[] { picked.get(0) };
        }
        return picked.toArray(new Uri[picked.size()]);
    }

    public static final class FilePickerIntentSpec {
        public final String action;
        public final String type;
        public final String[] extraMimeTypes;
        public final boolean allowMultiple;
        public final boolean grantReadUriPermission;

        public FilePickerIntentSpec(
            String action,
            String type,
            String[] extraMimeTypes,
            boolean allowMultiple,
            boolean grantReadUriPermission
        ) {
            this.action = action;
            this.type = type;
            this.extraMimeTypes = extraMimeTypes;
            this.allowMultiple = allowMultiple;
            this.grantReadUriPermission = grantReadUriPermission;
        }
    }

    public static FilePickerIntentSpec resolveGeckoFilePickerSpec(String[] acceptTypes, boolean allowMultiple) {
        return resolveFilePickerSpec(Intent.ACTION_GET_CONTENT, acceptTypes, allowMultiple);
    }

    public static FilePickerIntentSpec resolveFilePickerSpec(
        String action,
        String[] acceptTypes,
        boolean allowMultiple
    ) {
        String effectiveAction = action != null ? action : Intent.ACTION_GET_CONTENT;
        List<String> mimes = AcidFileProvider.normalizeFileChooserAcceptTypes(acceptTypes, null);
        String type = "*/*";
        String[] extraMimes = null;
        if (mimes.size() == 1) {
            type = mimes.get(0);
        } else if (mimes.size() > 1) {
            type = "*/*";
            extraMimes = mimes.toArray(new String[mimes.size()]);
        }
        return new FilePickerIntentSpec(effectiveAction, type, extraMimes, allowMultiple, true);
    }

    public static Intent buildGeckoFilePickerIntent(String[] mimeTypes, boolean allowMultiple) {
        return buildFilePickerIntentWithAction(Intent.ACTION_GET_CONTENT, mimeTypes, allowMultiple);
    }

    public static Intent buildFilePickerIntentWithAction(
        String action,
        String[] acceptTypes,
        boolean allowMultiple
    ) {
        FilePickerIntentSpec spec = resolveFilePickerSpec(action, acceptTypes, allowMultiple);
        Intent intent = new Intent(spec.action);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        if (spec.grantReadUriPermission) {
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        intent.setType(spec.type);
        if (spec.extraMimeTypes != null && spec.extraMimeTypes.length > 0) {
            intent.putExtra(Intent.EXTRA_MIME_TYPES, spec.extraMimeTypes);
        }
        if (spec.allowMultiple) {
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        return intent;
    }

    private Intent buildFileChooserIntent(WebChromeClient.FileChooserParams params) {
        String[] acceptTypes = (params != null) ? params.getAcceptTypes() : null;
        boolean allowMultiple = (params != null
            && params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE);
        return buildGeckoFilePickerIntent(acceptTypes, allowMultiple);
    }

    public void openHistoryUrl(String url, String containerId) {
        if (url == null || url.trim().isEmpty()) return;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        if (mContainerManager != null && !mContainerManager.hasContainer(cid)) {
            cid = VeilContainerManager.DEFAULT_CONTAINER_ID;
        }
        openBookmarkUrl(url, cid);
    }

    private void handleWebPermissionRequest(final TabSession tab, final PermissionRequest request) {
        if (request == null || Build.VERSION.SDK_INT < 21) return;
        String[] rawResources;
        try {
            rawResources = request.getResources();
        } catch (Throwable t) {
            safeDenyPermissionRequest(request);
            return;
        }
        if (rawResources == null || rawResources.length == 0) {
            safeDenyPermissionRequest(request);
            return;
        }

        final List<String> permTypes = new ArrayList<String>(3);
        final List<String> grantResourcesList = new ArrayList<String>(3);
        for (int i = 0; i < rawResources.length; i++) {
            String res = rawResources[i];
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)) {
                if (!permTypes.contains(VeilSitePrivacyManager.PERM_MICROPHONE)) {
                    permTypes.add(VeilSitePrivacyManager.PERM_MICROPHONE);
                }
                grantResourcesList.add(res);
            } else if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)) {
                if (!permTypes.contains(VeilSitePrivacyManager.PERM_CAMERA)) {
                    permTypes.add(VeilSitePrivacyManager.PERM_CAMERA);
                }
                grantResourcesList.add(res);
            } else if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(res)) {
                if (!permTypes.contains(VeilSitePrivacyManager.PERM_PROTECTED_MEDIA)) {
                    permTypes.add(VeilSitePrivacyManager.PERM_PROTECTED_MEDIA);
                }
                grantResourcesList.add(res);
            }
        }
        if (permTypes.isEmpty() || grantResourcesList.isEmpty()) {
            safeDenyPermissionRequest(request);
            return;
        }
        final String[] grantResources = grantResourcesList.toArray(new String[grantResourcesList.size()]);

        String rawOrigin = request.getOrigin() != null ? request.getOrigin().toString() : "";
        String normOrigin = VeilSitePrivacyManager.normalizeOrigin(rawOrigin);
        if (normOrigin.isEmpty() && tab != null) {
            normOrigin = VeilSitePrivacyManager.normalizeOrigin(tab.url);
        }
        final String origin = normOrigin;
        final String cid = tab != null ? tab.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;

        if (getControlMode() == AgentOverlayView.MODE_AGENT
            && (permTypes.contains(VeilSitePrivacyManager.PERM_MICROPHONE)
                || permTypes.contains(VeilSitePrivacyManager.PERM_CAMERA))) {
            safeDenyPermissionRequest(request);
            return;
        }

        boolean anyDeny = false;
        boolean allAllow = true;
        if (mSitePrivacyManager != null && !origin.isEmpty()) {
            for (int i = 0; i < permTypes.size(); i++) {
                String pol = mSitePrivacyManager.resolveEffectivePolicy(cid, origin, permTypes.get(i));
                if (VeilSitePrivacyManager.POLICY_DENY.equals(pol)) {
                    anyDeny = true;
                    break;
                }
                if (!VeilSitePrivacyManager.POLICY_ALLOW.equals(pol)) {
                    allAllow = false;
                }
            }
        } else {
            allAllow = false;
        }

        if (anyDeny) {
            safeDenyPermissionRequest(request);
            return;
        }

        final PendingPermissionState state = new PendingPermissionState();
        mPendingWebPermissions.put(request, state);

        if (allAllow) {
            ensureRuntimePermissionsForTypes(permTypes, state, new RuntimePermissionCallback() {
                @Override
                public void onResult(boolean granted) {
                    mPendingWebPermissions.remove(request);
                    if (state.canceled) return;
                    if (granted) {
                        safeGrantPermissionRequest(request, grantResources);
                    } else {
                        safeDenyPermissionRequest(request);
                    }
                }
            });
            return;
        }

        if (mListener == null) {
            mPendingWebPermissions.remove(request);
            safeDenyPermissionRequest(request);
            return;
        }

        SitePermissionPrompt prompt = new SitePermissionPrompt(
            state.requestId,
            origin.isEmpty() ? (tab != null ? tab.url : "") : origin,
            cid,
            Collections.unmodifiableList(permTypes),
            new Runnable() {
                @Override
                public void run() {
                    if (state.canceled) {
                        mPendingWebPermissions.remove(request);
                        return;
                    }
                    ensureRuntimePermissionsForTypes(permTypes, state, new RuntimePermissionCallback() {
                        @Override
                        public void onResult(boolean granted) {
                            mPendingWebPermissions.remove(request);
                            if (state.canceled) return;
                            if (granted) {
                                safeGrantPermissionRequest(request, grantResources);
                            } else {
                                safeDenyPermissionRequest(request);
                            }
                        }
                    });
                }
            },
            new Runnable() {
                @Override
                public void run() {
                    if (state.canceled) {
                        mPendingWebPermissions.remove(request);
                        return;
                    }
                    if (mSitePrivacyManager != null && !origin.isEmpty()) {
                        for (int i = 0; i < permTypes.size(); i++) {
                            mSitePrivacyManager.setSitePermission(
                                cid, origin, permTypes.get(i), VeilSitePrivacyManager.POLICY_ALLOW
                            );
                        }
                    }
                    ensureRuntimePermissionsForTypes(permTypes, state, new RuntimePermissionCallback() {
                        @Override
                        public void onResult(boolean granted) {
                            mPendingWebPermissions.remove(request);
                            if (state.canceled) return;
                            if (granted) {
                                safeGrantPermissionRequest(request, grantResources);
                            } else {
                                safeDenyPermissionRequest(request);
                            }
                        }
                    });
                }
            },
            new Runnable() {
                @Override
                public void run() {
                    mPendingWebPermissions.remove(request);
                    if (state.canceled) return;
                    if (mSitePrivacyManager != null && !origin.isEmpty()) {
                        for (int i = 0; i < permTypes.size(); i++) {
                            mSitePrivacyManager.setSitePermission(
                                cid, origin, permTypes.get(i), VeilSitePrivacyManager.POLICY_DENY
                            );
                        }
                    }
                    safeDenyPermissionRequest(request);
                }
            }
        );
        mListener.onSitePermissionPromptRequested(prompt);
    }

    private void handleWebPermissionRequestCanceled(PermissionRequest request) {
        if (request == null) return;
        PendingPermissionState state = mPendingWebPermissions.remove(request);
        if (state != null) {
            state.canceled = true;
            if (mListener != null) {
                mListener.onSitePermissionPromptCanceled(state.requestId);
            }
        }
    }

    private void handleGeolocationPrompt(
        final TabSession tab,
        final String rawOrigin,
        final GeolocationPermissions.Callback callback
    ) {
        if (callback == null) return;
        String normOrigin = VeilSitePrivacyManager.normalizeOrigin(rawOrigin);
        if (normOrigin.isEmpty() && tab != null) {
            normOrigin = VeilSitePrivacyManager.normalizeOrigin(tab.url);
        }
        final String origin = normOrigin;
        final String cid = tab != null ? tab.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;

        if (getControlMode() == AgentOverlayView.MODE_AGENT) {
            safeInvokeGeo(callback, rawOrigin, false);
            return;
        }

        String policy = (mSitePrivacyManager != null && !origin.isEmpty())
            ? mSitePrivacyManager.resolveEffectivePolicy(cid, origin, VeilSitePrivacyManager.PERM_GEOLOCATION)
            : VeilSitePrivacyManager.POLICY_ASK;

        if (VeilSitePrivacyManager.POLICY_DENY.equals(policy)) {
            safeInvokeGeo(callback, rawOrigin, false);
            return;
        }

        final List<String> geoTypes = Collections.singletonList(VeilSitePrivacyManager.PERM_GEOLOCATION);
        if (VeilSitePrivacyManager.POLICY_ALLOW.equals(policy)) {
            ensureRuntimePermissionsForTypes(geoTypes, null, new RuntimePermissionCallback() {
                @Override
                public void onResult(boolean granted) {
                    safeInvokeGeo(callback, rawOrigin, granted);
                }
            });
            return;
        }

        if (mListener == null) {
            safeInvokeGeo(callback, rawOrigin, false);
            return;
        }

        if (mActiveGeoPromptState != null) {
            mActiveGeoPromptState.canceled = true;
            mListener.onSitePermissionPromptCanceled(mActiveGeoPromptState.requestId);
        }
        final PendingPermissionState state = new PendingPermissionState();
        mActiveGeoPromptState = state;

        SitePermissionPrompt prompt = new SitePermissionPrompt(
            state.requestId,
            origin.isEmpty() ? (rawOrigin != null ? rawOrigin : "") : origin,
            cid,
            geoTypes,
            new Runnable() {
                @Override
                public void run() {
                    if (mActiveGeoPromptState == state) mActiveGeoPromptState = null;
                    if (state.canceled) return;
                    ensureRuntimePermissionsForTypes(geoTypes, state, new RuntimePermissionCallback() {
                        @Override
                        public void onResult(boolean granted) {
                            if (!state.canceled) {
                                safeInvokeGeo(callback, rawOrigin, granted);
                            }
                        }
                    });
                }
            },
            new Runnable() {
                @Override
                public void run() {
                    if (mActiveGeoPromptState == state) mActiveGeoPromptState = null;
                    if (state.canceled) return;
                    if (mSitePrivacyManager != null && !origin.isEmpty()) {
                        mSitePrivacyManager.setSitePermission(
                            cid, origin, VeilSitePrivacyManager.PERM_GEOLOCATION, VeilSitePrivacyManager.POLICY_ALLOW
                        );
                    }
                    ensureRuntimePermissionsForTypes(geoTypes, state, new RuntimePermissionCallback() {
                        @Override
                        public void onResult(boolean granted) {
                            if (!state.canceled) {
                                safeInvokeGeo(callback, rawOrigin, granted);
                            }
                        }
                    });
                }
            },
            new Runnable() {
                @Override
                public void run() {
                    if (mActiveGeoPromptState == state) mActiveGeoPromptState = null;
                    if (state.canceled) return;
                    if (mSitePrivacyManager != null && !origin.isEmpty()) {
                        mSitePrivacyManager.setSitePermission(
                            cid, origin, VeilSitePrivacyManager.PERM_GEOLOCATION, VeilSitePrivacyManager.POLICY_DENY
                        );
                    }
                    safeInvokeGeo(callback, rawOrigin, false);
                }
            }
        );
        mListener.onSitePermissionPromptRequested(prompt);
    }

    private void handleGeolocationPromptHide() {
        if (mActiveGeoPromptState != null) {
            mActiveGeoPromptState.canceled = true;
            String id = mActiveGeoPromptState.requestId;
            mActiveGeoPromptState = null;
            if (mListener != null) {
                mListener.onSitePermissionPromptCanceled(id);
            }
        }
    }

    private void ensureRuntimePermissionsForTypes(
        List<String> permTypes,
        final PendingPermissionState state,
        final RuntimePermissionCallback callback
    ) {
        if (callback == null) return;
        if (permTypes == null || permTypes.isEmpty() || Build.VERSION.SDK_INT < 23 || mContext == null) {
            callback.onResult(true);
            return;
        }
        Set<String> needed = new LinkedHashSet<String>();
        for (int i = 0; i < permTypes.size(); i++) {
            String pt = permTypes.get(i);
            if (VeilSitePrivacyManager.PERM_MICROPHONE.equals(pt)) {
                if (mContext.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
                    needed.add(android.Manifest.permission.RECORD_AUDIO);
                }
            } else if (VeilSitePrivacyManager.PERM_CAMERA.equals(pt)) {
                if (mContext.checkSelfPermission(android.Manifest.permission.CAMERA)
                        != PackageManager.PERMISSION_GRANTED) {
                    needed.add(android.Manifest.permission.CAMERA);
                }
            } else if (VeilSitePrivacyManager.PERM_GEOLOCATION.equals(pt)) {
                boolean hasFine = mContext.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
                boolean hasCoarse = mContext.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
                if (!hasFine && !hasCoarse) {
                    needed.add(android.Manifest.permission.ACCESS_FINE_LOCATION);
                    needed.add(android.Manifest.permission.ACCESS_COARSE_LOCATION);
                }
            }
        }
        if (needed.isEmpty()) {
            callback.onResult(true);
            return;
        }
        if (mListener == null) {
            callback.onResult(false);
            return;
        }
        mListener.onRuntimePermissionsRequested(
            needed.toArray(new String[needed.size()]),
            new RuntimePermissionCallback() {
                @Override
                public void onResult(boolean granted) {
                    if (state != null && state.canceled) {
                        callback.onResult(false);
                        return;
                    }
                    callback.onResult(granted);
                }
            }
        );
    }

    private static void safeGrantPermissionRequest(PermissionRequest request, String[] resources) {
        if (request == null || Build.VERSION.SDK_INT < 21) return;
        try {
            request.grant(resources);
        } catch (Throwable ignored) {}
    }

    private static void safeDenyPermissionRequest(PermissionRequest request) {
        if (request == null || Build.VERSION.SDK_INT < 21) return;
        try {
            request.deny();
        } catch (Throwable ignored) {}
    }

    private static void safeInvokeGeo(GeolocationPermissions.Callback cb, String origin, boolean allow) {
        if (cb == null) return;
        try {
            cb.invoke(origin, allow, false);
        } catch (Throwable ignored) {}
    }

    public void destroy() {
        flushTabSessionNow();
        mSuppressTabSessionPersistence = true;
        mExternalAiActiveCount.set(0);
        mExternalAiTabCounts.clear();
        mWindowPixelCopyCapturer = null;
        cancelPendingFileChooser("destroy");
        mUploadManager.cancelAll("destroy");
        mAutomationDriver.onAllTabsDestroyed();
        if (isCustomViewShowing()) {
            hideCustomView();
        }
        mMainHandler.removeCallbacksAndMessages(null);
        if (mDataStore != null) {
            mDataStore.unobserve(AcidSettings.RESTORE_TABS_ON_STARTUP, mRestoreTabsObserver);
            mDataStore.setOnBookmarksMutatedListener(null);
        }
        if (mContext != null) {
            AdBlockManager.getInstance(mContext).flushBlockedCount();
        }
        List<TabSession> tabsCopy = new ArrayList<TabSession>(mTabs);
        mTabs.clear();
        mContainerPinnedTabIds.clear();
        mActiveTab = null;
        if (mGeckoPromptHelper != null) {
            mGeckoPromptHelper.dismissAllPrompts();
        }
        if (mGeckoPinchZoom != null) {
            try { mGeckoPinchZoom.detach(); } catch (Exception ignored) {}
            mGeckoPinchZoom = null;
        }
        if (mGeckoView != null) {
            try { mGeckoView.releaseSession(); } catch (Throwable ignored) {}
        }
        for (TabSession t : tabsCopy) {
            if (t != null) {
                cancelPendingPermissionsForTab(t);
                if (t.geckoSession != null) {
                    try { t.geckoSession.close(); } catch (Throwable ignored) {}
                    t.geckoSession = null;
                    t.geckoSessionOpen = false;
                }
                if (t.pinchZoom != null) {
                    try {
                        t.pinchZoom.detach();
                    } catch (Exception ignored) {}
                    t.pinchZoom = null;
                }
                if (t.webView != null) {
                    try {
                        removeVeilScriptHandler(t);
                        if (mWebViewContainer != null) {
                            mWebViewContainer.removeView(t.webView);
                        }
                        t.webView.stopLoading();
                        t.webView.removeAllViews();
                        t.webView.destroy();
                    } catch (Exception ignored) {}
                }
            }
        }
        if (mGeckoExtManager != null) {
            mGeckoExtManager.destroy();
            mGeckoExtManager = null;
        }
        if (mDownloadCoordinator != null) {
            mDownloadCoordinator.destroy();
        }
        if (mNodeProbeManager != null) {
            mNodeProbeManager.shutdown();
        }
        if (mKeepAliveManager != null) {
            mKeepAliveManager.shutdown(true);
        }
        if (mProxyManager != null) {
            mProxyManager.shutdown();
        }
        if (mMihomoEngine != null) {
            mMihomoEngine.destroy();
        }
        if (mSubscriptionManager != null) {
            mSubscriptionManager.shutdown();
        }
        if (mContainerManager != null) {
            mContainerManager.shutdown();
        }
    }
}
