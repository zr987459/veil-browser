package com.acid.browser;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.webkit.WebChromeClient;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.ziro.veil.gecko.VeilGeckoExtensionManager;
import com.ziro.veil.gecko.VeilGeckoUrlUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thin Browser Activity Orchestrator:
 * - Manages Android lifecycle, top address bar, takeover banner, and 6-button bottom toolbar
 * - Coordinates all Tier-0 viewport overlays and Tier-1/2 modal sheets via {@link OverlayStackManager}
 * - Delegates all modal UI rendering, storage persistence, and script/OTA I/O to dedicated components
 */
public class BrowserActivity extends Activity implements BrowserController.BrowserStateListener {

    private static final String TAG = "BrowserActivity";
    public static final int REQUEST_CODE_AGENT_ATTACH = 0x4644;
    public static final int REQUEST_CODE_IMPORT_BOOKMARKS = 0x4645;
    public static final int REQUEST_CODE_IMPORT_BACKUP_ZIP = 0x4646;
    public static final int REQUEST_CODE_IMPORT_EXTENSION = 0x4647;

    private BrowserDataStore mDataStore;
    private BrowserController mController;
    private HttpControlServer mHttpServer;
    private VeilMcpRelayClient mMcpRelayClient;
    private AcidAgentLoop mAgentLoop;
    private final OverlayStackManager mOverlayStack = new OverlayStackManager();

    private boolean mIsDarkMode = false;
    private boolean mIncognitoMode = false;
    private boolean mPendingZipRestoreOverwrite = false;

    // Root Containers
    private WindowPixelCopyCapturer.MaskingFrameLayout mRootContainer;
    private LinearLayout mMainContentLayout;
    private WindowPixelCopyCapturer mWindowPixelCopyCapturer;

    // Top Bar
    private LinearLayout mTopBar;
    private View mTopBarDivider;
    private LinearLayout mShieldBox;
    private AcidIcons.SvgIconView mBtnShield;
    private LinearLayout mSearchContainer;
    private AcidIcons.SvgIconView mSearchIcon;
    private EditText mEtUrl;
    private TextView mContainerBadge;
    private LinearLayout mReloadBox;
    private AcidIcons.SvgIconView mBtnReload;
    private FrameLayout mBtnTopAgent;
    private AcidIcons.SvgIconView mIconTopAgent;
    private TextView mAgentUnreadBadge;
    private View mProgressBar;

    // Center Viewport
    private WindowPixelCopyCapturer.MaskingFrameLayout mCenterFrame;
    private FrameLayout mWebViewContainer;
    private AgentOverlayView mOverlayView;
    private AgentLockChromeOverlay mLockBorderOverlay;

    // Takeover Bar
    private AgentBannerView mTakeoverBar;

    // Bottom Same-Site Multi-Account Quick-Switch Strip
    private View mAccountStripDivider;
    private HorizontalScrollView mAccountStripScroll;
    private LinearLayout mAccountStripRow;

    // Bottom 6-Button Toolbar
    private View mBottomDivider;
    private LinearLayout mBottomBar;
    private LinearLayout mBtnBack;
    private AcidIcons.SvgIconView mIconBack;
    private LinearLayout mBtnForward;
    private AcidIcons.SvgIconView mIconForward;
    private LinearLayout mBtnHome;
    private AcidIcons.SvgIconView mIconHome;
    private LinearLayout mBtnTabs;
    private AcidIcons.TabBoxView mIconTabs;
    private LinearLayout mBtnToolbox;
    private AcidIcons.SvgIconView mIconToolbox;
    private LinearLayout mBtnMenu;
    private AcidIcons.SvgIconView mIconMenu;

    // Tier-0 Viewport Overlays
    private TabsOverviewView mTabsOverview;
    private AgentFloatingView mAgentFloatingView;

    // Tier-1 / Tier-2 Modal Sheets
    private BrowserMenuSheet mMenuSheet;
    private BookmarksHistorySheet mBookmarksHistorySheet;
    private DownloadsSheet mDownloadsSheet;
    private AgentSessionsSheet mSessionsSheet;
    private AgentModelSelectorSheet mModelSelectorSheet;
    private ModelProviderConfigSheet mProviderConfigSheet;
    private UserscriptSheet mUserscriptSheet;
    private SkillSheet mSkillSheet;
    private AdBlockSheet mAdBlockSheet;
    private VeilFingerprintSheet mStealthSheet;
    private VeilContainerSheet mVeilContainerSheet;
    private VeilCookieKeepAliveSheet mCookieKeepAliveSheet;
    private VeilProxySubscriptionSheet mProxySubSheet;
    private VeilPrivacyCenterSheet mVeilPrivacyCenterSheet;
    private VeilExtensionsHubSheet mExtensionsHubSheet;
    private BrowserSettingsSheet mSettingsSheet;
    private AboutSheet mAboutSheet;
    private McpSheet mMcpSheet;
    private DownloadConfirmSheet mDownloadConfirmSheet;

    // Fullscreen, PWA Standalone Shell, and CustomView Video
    private FrameLayout mCustomViewContainer;
    private int mOriginalOrientation;
    private boolean mIsFullscreenMode = false;
    private FrameLayout mBtnExitFullscreen;
    private boolean mIsPwaStandalone = false;
    private String mPwaEntryUrl = null;
    private String mPwaTitle = null;
    private String mPwaContainerId = null;
    private FrameLayout mPwaMiniPill;
    private AcidIcons.SvgIconView mPwaMiniIcon;
    private LinearLayout mPwaMenuCard;
    private TextView mPwaMenuHeader;
    private TextView mPwaActionRefresh;
    private TextView mPwaActionOpenInVeil;
    private TextView mPwaActionHide;
    private TextView mPwaActionExit;
    private boolean mPwaMenuExpanded = false;
    private boolean mPwaPillTemporarilyHidden = false;
    private String mPwaPillEdgeSide = PWA_EDGE_RIGHT;
    private float mPwaPillYRatio = PWA_DEFAULT_Y_RATIO;
    private boolean mPwaPillDragging = false;
    private final Handler mPwaIdleHandler = new Handler(Looper.getMainLooper());
    private final Runnable mPwaIdleDimRunnable = new Runnable() {
        @Override
        public void run() {
            if (mIsPwaStandalone && !mPwaMenuExpanded && !mPwaPillDragging && !mPwaPillTemporarilyHidden
                && mPwaMiniPill != null) {
                mPwaMiniPill.animate().alpha(PWA_ALPHA_IDLE).setDuration(260L).start();
            }
        }
    };
    private boolean mSyncingHotReload = false;
    private boolean mUrlBarFocused = false;
    private boolean mAgentInputFocused = false;
    private TextView mInAppToastView;
    private int mInAppToastLevel = AcidFeedback.LEVEL_INFO;
    private LinearLayout mFindInPageBar;
    private EditText mFindInPageInput;
    private LinearLayout mStoreDetectBar;
    private TextView mStoreDetectLabel;
    private TextView mStoreDetectActionBtn;
    private String mDetectedStoreType = null;
    private String mDetectedStoreExtId = null;
    private String mDismissedStoreExtId = null;
    private static final int REQUEST_CODE_SITE_PERMISSIONS = 102;
    private static final int REQUEST_CODE_POST_NOTIFICATIONS = 103;
    private static final String PREF_UI_FLAGS = "veil_ui_flags";
    private static final String PREF_MCP_NOTIF_PROMPTED = "mcp_notif_prompted_v1";
    private static final String PREF_PWA_EDGE_SIDE = "pwa_pill_edge_side";
    private static final String PREF_PWA_Y_RATIO = "pwa_pill_y_ratio";

    public static final String PWA_EDGE_LEFT = "left";
    public static final String PWA_EDGE_RIGHT = "right";
    public static final float PWA_DEFAULT_Y_RATIO = 0.68f;
    public static final float PWA_MIN_Y_RATIO = 0.12f;
    public static final float PWA_MAX_Y_RATIO = 0.88f;
    public static final float PWA_ALPHA_ACTIVE = 0.88f;
    public static final float PWA_ALPHA_IDLE = 0.38f;
    public static final long PWA_IDLE_DIM_DELAY_MS = 2500L;

    public static final class PwaPillPosition {
        public final String edgeSide;
        public final float yRatio;
        public final float x;
        public final float y;

        public PwaPillPosition(String edgeSide, float yRatio, float x, float y) {
            this.edgeSide = edgeSide;
            this.yRatio = yRatio;
            this.x = x;
            this.y = y;
        }
    }

    public static final class PwaMenuCardPosition {
        public final float x;
        public final float y;
        public final boolean openAbove;

        public PwaMenuCardPosition(float x, float y, boolean openAbove) {
            this.x = x;
            this.y = y;
            this.openAbove = openAbove;
        }
    }

    public static float clampPwaYRatio(float yRatio) {
        if (Float.isNaN(yRatio) || Float.isInfinite(yRatio)) {
            return PWA_DEFAULT_Y_RATIO;
        }
        return Math.max(PWA_MIN_Y_RATIO, Math.min(PWA_MAX_Y_RATIO, yRatio));
    }

    public static String normalizePwaEdgeSide(String edgeSide) {
        return PWA_EDGE_LEFT.equals(edgeSide) ? PWA_EDGE_LEFT : PWA_EDGE_RIGHT;
    }

    public static PwaPillPosition resolvePwaPillCoordinates(
        int containerWidth,
        int containerHeight,
        int pillWidth,
        int pillHeight,
        String edgeSide,
        float yRatio,
        int edgeMarginPx
    ) {
        String side = normalizePwaEdgeSide(edgeSide);
        float clampedRatio = clampPwaYRatio(yRatio);
        int margin = Math.max(0, edgeMarginPx);
        int maxX = Math.max(margin, containerWidth - pillWidth - margin);
        int maxY = Math.max(margin, containerHeight - pillHeight - margin);
        float x = PWA_EDGE_LEFT.equals(side) ? (float) margin : (float) maxX;
        float rawY = containerHeight > 0
            ? (containerHeight * clampedRatio) - (pillHeight / 2f)
            : (float) margin;
        float y = Math.max((float) margin, Math.min((float) maxY, rawY));
        return new PwaPillPosition(side, clampedRatio, x, y);
    }

    public static PwaPillPosition computePwaPillSnapPosition(
        int containerWidth,
        int containerHeight,
        int pillWidth,
        int pillHeight,
        float currentCenterX,
        float currentCenterY,
        int edgeMarginPx
    ) {
        String side = (containerWidth > 0 && currentCenterX < (containerWidth / 2f))
            ? PWA_EDGE_LEFT
            : PWA_EDGE_RIGHT;
        float rawRatio = containerHeight > 0
            ? (currentCenterY / (float) containerHeight)
            : PWA_DEFAULT_Y_RATIO;
        float clampedRatio = clampPwaYRatio(rawRatio);
        return resolvePwaPillCoordinates(
            containerWidth, containerHeight, pillWidth, pillHeight, side, clampedRatio, edgeMarginPx
        );
    }

    public static PwaMenuCardPosition computePwaMenuCardPosition(
        int containerWidth,
        int containerHeight,
        float pillX,
        float pillY,
        int pillWidth,
        int pillHeight,
        int cardWidth,
        int cardHeight,
        String edgeSide,
        int edgeMarginPx,
        int gapPx
    ) {
        String side = normalizePwaEdgeSide(edgeSide);
        int margin = Math.max(0, edgeMarginPx);
        int gap = Math.max(0, gapPx);
        float pillCenterY = pillY + (pillHeight / 2f);
        boolean openAbove = containerHeight <= 0 || pillCenterY > (containerHeight / 2f);

        float rawYAbove = pillY - gap - cardHeight;
        float rawYBelow = pillY + pillHeight + gap;
        if (openAbove && rawYAbove < margin && (containerHeight - rawYBelow - margin) >= cardHeight) {
            openAbove = false;
        } else if (!openAbove && (rawYBelow + cardHeight) > (containerHeight - margin)
            && (pillY - gap - margin) >= cardHeight) {
            openAbove = true;
        }

        float rawX = PWA_EDGE_LEFT.equals(side)
            ? pillX
            : (pillX + pillWidth - cardWidth);
        float rawY = openAbove ? rawYAbove : rawYBelow;

        int maxX = Math.max(margin, containerWidth - cardWidth - margin);
        int maxY = Math.max(margin, containerHeight - cardHeight - margin);
        float x = Math.max((float) margin, Math.min((float) maxX, rawX));
        float y = Math.max((float) margin, Math.min((float) maxY, rawY));
        return new PwaMenuCardPosition(x, y, openAbove);
    }

    public static String formatAccountStripCapsuleLabel(
        String translatedLabel,
        boolean hasProxy,
        boolean hasPinnedTab,
        boolean isActive,
        boolean hasSameSiteTab
    ) {
        StringBuilder sb = new StringBuilder(translatedLabel != null ? translatedLabel : "");
        if (hasProxy) {
            sb.append(" · P");
        }
        if (hasPinnedTab) {
            sb.append(" · 📌");
        }
        if (!isActive && hasSameSiteTab) {
            sb.append(" •");
        }
        return sb.toString();
    }
    private BroadcastReceiver mMcpStopReceiver;
    private final Runnable mMcpStopHandler = new Runnable() {
        @Override
        public void run() {
            if (!isFinishing() && !isDestroyed()) {
                stopMcpServerInternal();
            }
        }
    };
    private BrowserController.RuntimePermissionCallback mPendingRuntimePermissionCallback = null;
    private String[] mPendingRuntimePermissions = null;
    private android.app.Dialog mActiveSitePermissionDialog = null;
    private String mActiveSitePermissionRequestId = null;
    private final Runnable mHideInAppToastRunnable = new Runnable() {
        @Override
        public void run() {
            hideInAppToastAnimated();
        }
    };
    private final AcidFeedback.InAppToastHost mInAppToastHost = new AcidFeedback.InAppToastHost() {
        @Override
        public boolean showInAppToast(String translatedMessage, int level, long durationMs) {
            return renderInAppToast(translatedMessage, level, durationMs);
        }

        @Override
        public void dismissInAppToast() {
            hideInAppToastImmediately();
        }
    };

    /**
     * Pure placement policy: keep in-app notifications at the top whenever the floating Agent
     * drawer or a text input bar is active so the pill stays well clear of the IME &amp; input bar.
     */
    public static boolean shouldPlaceInAppToastAtTop(
        boolean floatingShowing,
        boolean agentInputFocused,
        boolean urlBarFocused
    ) {
        return floatingShowing || agentInputFocused || urlBarFocused;
    }

    private void syncHumanUiInputFocus() {
        if (mController != null) {
            mController.setHumanUiInputFocused(mUrlBarFocused || mAgentInputFocused);
        }
    }

    private boolean isChromeLockedByAgent() {
        return mController != null && mController.isAgentControllingVisibleTab();
    }

    private boolean blockIfChromeLocked() {
        if (!isChromeLockedByAgent()) return false;
        AgentLockChromeOverlay.showLockedHint(this);
        return true;
    }

    private void navigateFromSecondaryUi(String url) {
        if (mController == null) return;
        if (isChromeLockedByAgent()) {
            mController.createNewTab(url, true);
        } else {
            mController.loadUrl(url);
        }
    }

    private void navigateBookmarkFromSecondaryUi(String url, String containerId) {
        if (mController == null) return;
        if (isChromeLockedByAgent()) {
            VeilContainerManager mgr = mController.getContainerManager();
            String cid = (containerId != null && !containerId.trim().isEmpty()
                    && mgr != null && mgr.hasContainer(containerId.trim()))
                ? containerId.trim()
                : (mController.getActiveTab() != null
                    ? mController.getActiveTab().containerId
                    : VeilContainerManager.DEFAULT_CONTAINER_ID);
            mController.openNewTabInContainer(url, cid, true);
        } else {
            mController.openBookmarkUrl(url, containerId);
        }
    }

    private void navigateHistoryFromSecondaryUi(String url, String containerId) {
        if (mController == null) return;
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        if (mController.getContainerManager() != null && !mController.getContainerManager().hasContainer(cid)) {
            cid = VeilContainerManager.DEFAULT_CONTAINER_ID;
        }
        if (isChromeLockedByAgent()) {
            mController.openNewTabInContainer(url, cid, true);
        } else {
            mController.openHistoryUrl(url, cid);
        }
    }

    private void syncChromeLockUi() {
        if (mController == null || mBottomBar == null) return;
        boolean locked = isChromeLockedByAgent();
        boolean overviewOpen = (mTabsOverview != null && mTabsOverview.isShowing());

        if (locked && mEtUrl != null && mEtUrl.hasFocus()) {
            if (mMainContentLayout != null) {
                mMainContentLayout.requestFocus();
            } else {
                mEtUrl.clearFocus();
            }
            AcidTheme.hideKeyboard(this);
        }

        if (mLockBorderOverlay != null) {
            mLockBorderOverlay.setLockBorderVisible(false);
        }

        AgentLockChromeOverlay.applyUrlBarLockStyle(
            mSearchContainer, mSearchIcon, mEtUrl, locked, mIsDarkMode, mIncognitoMode
        );
        updateShieldVisual();

        int muted = AcidTheme.muted(mIsDarkMode);
        int icon = AcidTheme.icon(mIsDarkMode);
        AgentLockChromeOverlay.applyIconButtonLockStyle(
            mReloadBox, mBtnReload, locked, true, mIsDarkMode, muted, AcidTheme.RADIUS_PILL
        );
        updateNavButtons();
        AgentLockChromeOverlay.applyIconButtonLockStyle(
            mBtnHome, mIconHome, locked, true, mIsDarkMode, icon, AcidTheme.RADIUS_CONTROL
        );
        AgentLockChromeOverlay.applyIconButtonLockStyle(
            mBtnToolbox, mIconToolbox, locked, true, mIsDarkMode, icon, AcidTheme.RADIUS_CONTROL
        );
        AgentLockChromeOverlay.applyIconButtonLockStyle(
            mBtnMenu, mIconMenu, locked, true, mIsDarkMode, icon, AcidTheme.RADIUS_CONTROL
        );
    }

    private BroadcastReceiver mDownloadReceiver;
    private static final AtomicBoolean sCrashRecorderInstalled = new AtomicBoolean(false);
    private static final int MAX_CRASH_LOG_BYTES = 16 * 1024;

    private static void writeCrashLog(Context context, String tag, Thread thread, Throwable throwable) {
        if (context == null || throwable == null) return;
        try {
            File out = new File(context.getApplicationContext().getFilesDir(), "last_crash.txt");
            StringBuilder sb = new StringBuilder();
            sb.append("ts=").append(System.currentTimeMillis())
              .append(" sdk=").append(Build.VERSION.SDK_INT)
              .append(" ver=").append(BuildInfo.VERSION_NAME);
            if (tag != null && !tag.isEmpty()) {
                sb.append(" tag=").append(tag);
            }
            sb.append(" thread=").append(thread != null ? thread.getName() : "unknown")
              .append('\n')
              .append(Log.getStackTraceString(throwable));
            byte[] raw = sb.toString().getBytes(StandardCharsets.UTF_8);
            int len = Math.min(raw.length, MAX_CRASH_LOG_BYTES);
            try (FileOutputStream fos = new FileOutputStream(out, false)) {
                fos.write(raw, 0, len);
            }
        } catch (Throwable ignored) {}
    }

    public static void recordNonFatalCrash(Context context, String tag, Throwable throwable) {
        writeCrashLog(context, tag, Thread.currentThread(), throwable);
    }

    private static void installCrashRecorder(Context context) {
        if (context == null || !sCrashRecorderInstalled.compareAndSet(false, true)) return;
        final Context appCtx = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable throwable) {
                try {
                    writeCrashLog(appCtx, "uncaught", thread, throwable);
                } catch (Throwable ignored) {
                } finally {
                    if (prev != null) {
                        prev.uncaughtException(thread, throwable);
                    }
                }
            }
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        installCrashRecorder(this);
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        mDataStore = new BrowserDataStore(this);
        AcidLocale.syncFromDataStore(this, mDataStore);
        mDataStore.setCallbackDispatcher(new BrowserDataStore.CallbackDispatcher() {
            @Override
            public void dispatch(Runnable action) {
                runOnUiThread(action);
            }
        });
        mIsDarkMode = mDataStore.isDarkMode();
        getWindow().setBackgroundDrawable(new ColorDrawable(AcidTheme.bg(mIsDarkMode)));

        setContentView(buildContentView());

        mController = new BrowserController(this, mWebViewContainer, mOverlayView, this, mDataStore, mIsDarkMode);
        mDataStore.setOnSettingsChangedListener(new BrowserDataStore.OnSettingsChangedListener() {
            @Override
            public void onSettingsChanged() {
                syncFromHotReloadedSettings();
            }
        });
        mDataStore.setOnBookmarksChangedListener(new BrowserDataStore.OnBookmarksChangedListener() {
            @Override
            public void onBookmarksChanged() {
                if (mBookmarksHistorySheet != null && mBookmarksHistorySheet.isShowing()) {
                    mBookmarksHistorySheet.onBookmarksStoreChanged();
                }
                if (mController != null) {
                    mController.pushBookmarksToActiveHomeTabs();
                }
            }
        });
        mDataStore.setOnHistoryChangedListener(new BrowserDataStore.OnHistoryChangedListener() {
            @Override
            public void onHistoryChanged() {
                if (mBookmarksHistorySheet != null && mBookmarksHistorySheet.isShowing()) {
                    mBookmarksHistorySheet.onHistoryStoreChanged();
                }
            }
        });

        if (Build.VERSION.SDK_INT >= 23 && Build.VERSION.SDK_INT <= 32) {
            if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    android.Manifest.permission.READ_EXTERNAL_STORAGE
                }, 101);
            }
        }

        initViewportOverlays();
        mHttpServer = new HttpControlServer(mController, HttpControlServer.DEFAULT_PORT);
        mMcpRelayClient = new VeilMcpRelayClient(new VeilMcpRelayClient.LocalProxyPortProvider() {
            @Override
            public int getActiveProxyPort() {
                return mController != null ? mController.getLiveLocalProxyPort() : 0;
            }
        });
        mMcpRelayClient.addStatusListener(new VeilMcpRelayClient.StatusListener() {
            @Override
            public void onStatusChanged(final VeilMcpRelayClient.StatusSnapshot snapshot) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        boolean relayActive = mMcpRelayClient != null && mMcpRelayClient.isStarted();
                        boolean relayConn = snapshot != null
                            && snapshot.status == VeilMcpRelayClient.Status.CONNECTED;
                        VeilKeepAliveService.syncMcpRelayState(
                            BrowserActivity.this, relayActive, relayConn
                        );
                    }
                });
            }
        });
        initModalSheets();
        updateContainerBadge();

        mWindowPixelCopyCapturer = new WindowPixelCopyCapturer(
            this,
            new WindowPixelCopyCapturer.OverlayMaskController() {
                @Override
                public boolean hasVisibleOverlays() {
                    return (mRootContainer != null && mRootContainer.hasVisibleNonPrimaryChild())
                        || (mCenterFrame != null && mCenterFrame.hasVisibleNonPrimaryChild());
                }

                @Override
                public void setOverlaysMasked(boolean masked) {
                    if (mRootContainer != null) mRootContainer.setMaskOverlays(masked);
                    if (mCenterFrame != null) mCenterFrame.setMaskOverlays(masked);
                }

                @Override
                public boolean hasRecordedMaskedFrame() {
                    return (mRootContainer == null || mRootContainer.hasRecordedMaskedDraw())
                        && (mCenterFrame == null || mCenterFrame.hasRecordedMaskedDraw());
                }
            }
        );
        mController.setWindowPixelCopyCapturer(mWindowPixelCopyCapturer);

        VeilKeepAliveService.setMcpStopHandler(mMcpStopHandler);
        mMcpStopReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (VeilKeepAliveService.ACTION_BROADCAST_STOP_MCP.equals(intent != null ? intent.getAction() : null)) {
                    stopMcpServerInternal();
                }
            }
        };
        IntentFilter mcpStopFilter = new IntentFilter(VeilKeepAliveService.ACTION_BROADCAST_STOP_MCP);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mMcpStopReceiver, mcpStopFilter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(mMcpStopReceiver, mcpStopFilter);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to register MCP stop receiver", t);
        }

        if (mDataStore.isMcpServerEnabled()) {
            maybeRequestPostNotificationsForMcp();
            mHttpServer.start(new HttpControlServer.StartCallback() {
                @Override
                public void onStartResult(boolean success, String errorMessage) {
                    if (!isFinishing() && !isDestroyed()) {
                        updateMenuSheetCards();
                        if (mSettingsSheet != null) {
                            mSettingsSheet.setMcpRunning(success);
                        }
                        if (success) {
                            maybeAutoStartMcpRelay();
                        }
                    }
                }
            });
        }

        mDownloadReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction())) {
                    long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                    if (mController != null) {
                        mController.getDownloadCoordinator().onDownloadCompleted(id);
                    }
                    if (mDownloadsSheet != null && mDownloadsSheet.isShowing()) {
                        mDownloadsSheet.refreshDownloads();
                    }
                }
            }
        };
        IntentFilter dlFilter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mDownloadReceiver, dlFilter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(mDownloadReceiver, dlFilter);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to register download receiver", t);
        }

        applyTheme(mIsDarkMode);
        if (mDataStore != null && mDataStore.isFullscreenEnabled()) {
            setFullscreenMode(true);
        }
        if (mAgentLoop != null && mAgentFloatingView != null) {
            mAgentFloatingView.renderSessionChatStream(mAgentLoop.getActiveSession());
        }
        if (savedInstanceState == null) {
            handleIncomingIntent(getIntent());
        }
    }

    private void initViewportOverlays() {
        // 1. Tabs Overview (Tier 0)
        mTabsOverview = new TabsOverviewView(this, mController);
        mTabsOverview.setOnTabsOverviewListener(new TabsOverviewView.OnTabsOverviewListener() {
            @Override
            public void onOverviewShown() {
                mOverlayStack.notifyViewportShown(mTabsOverview);
                syncChromeLockUi();
            }

            @Override
            public void onOverviewClosed() {
                syncChromeLockUi();
            }
        });
        mCenterFrame.addView(mTabsOverview, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));
        mOverlayStack.registerViewport(mTabsOverview);

        // 2. Agent Loop & Floating Drawer (Tier 0)
        mAgentLoop = new AcidAgentLoop(this, mController, new AcidAgentLoop.AgentLoopListener() {
            private boolean mWasRunning = false;

            @Override
            public void onLoopStateChanged(boolean running, boolean pausedForTakeover, int step) {
                if (mAgentFloatingView != null) {
                    mAgentFloatingView.onLoopStateChanged(running, pausedForTakeover, step);
                }
                if (mWasRunning && !running && !pausedForTakeover) {
                    if (mAgentLoop != null && !mAgentLoop.isStopRequested()) {
                        if (mAgentFloatingView != null && !mAgentFloatingView.isShowing()) {
                            mAgentFloatingView.setHasUnread(true);
                        }
                    }
                }
                boolean startedNewRun = !mWasRunning && running;
                mWasRunning = running;
                if ((!running || startedNewRun) && mTakeoverBar != null) {
                    mTakeoverBar.clearActivitySummary();
                }
                if (mController != null) {
                    onModeChanged(mController.isDesktopMode(), mController.getControlMode(), mController.isSomEnabled());
                } else {
                    updateTopAgentButton(running, pausedForTakeover);
                }
            }

            @Override
            public void onSessionLoaded(AcidSessionStore.AgentSession session) {
                if (mAgentFloatingView != null) {
                    mAgentFloatingView.renderSessionChatStream(session);
                }
            }

            @Override
            public void onUiItemAdded(AcidSessionStore.UiMessageItem item) {
                if (mAgentFloatingView != null) {
                    mAgentFloatingView.appendUiMessageItemView(item, true);
                }
                if (mTakeoverBar != null && mTakeoverBar.onActivityItemAdded(item)) {
                    syncAgentBanner();
                }
            }

            @Override
            public void onUiItemUpdated(AcidSessionStore.UiMessageItem item) {
                if (mAgentFloatingView != null) {
                    mAgentFloatingView.updateUiMessageItem(item);
                }
                if (mTakeoverBar != null && mTakeoverBar.onActivityItemUpdated(item)) {
                    syncAgentBanner();
                }
            }

            @Override
            public void onContextUsageUpdated(int totalTokens, int promptTokens, int cachedTokens) {
                if (mAgentFloatingView != null) {
                    mAgentFloatingView.updateContextUsage(totalTokens, promptTokens, cachedTokens);
                }
            }
        });

        mAgentFloatingView = new AgentFloatingView(this, mAgentLoop, new AgentFloatingView.AgentHostCallback() {
            @Override
            public void onUnreadStateChanged(boolean hasUnread, boolean running, boolean pausedForTakeover) {
                updateTopAgentButton(running, pausedForTakeover);
            }

            @Override
            public void onOpenModelSelector() {
                if (mModelSelectorSheet != null) {
                    mOverlayStack.openRootModal(mModelSelectorSheet);
                }
            }

            @Override
            public void onOpenSessionsSheet() {
                if (mSessionsSheet != null) {
                    mOverlayStack.openRootModal(mSessionsSheet);
                }
            }

            @Override
            public void onFloatingShown() {
                mOverlayStack.notifyViewportShown(mAgentFloatingView);
                hideInAppToastImmediately();
            }

            @Override
            public void onPickAgentAttachments(int currentPendingCount) {
                if (currentPendingCount >= AgentAttachmentHelper.MAX_ATTACHMENTS) {
                    AcidFeedback.warn(BrowserActivity.this, "单次最多上传 " + AgentAttachmentHelper.MAX_ATTACHMENTS + " 个附件");
                    return;
                }
                try {
                    startActivityForResult(
                        AgentAttachmentHelper.buildAttachmentPickerIntent(true),
                        REQUEST_CODE_AGENT_ATTACH
                    );
                } catch (Exception e) {
                    try {
                        startActivityForResult(
                            AgentAttachmentHelper.buildAttachmentPickerIntent(false),
                            REQUEST_CODE_AGENT_ATTACH
                        );
                    } catch (Exception e2) {
                        Log.w(TAG, "No activity can handle agent attachment picker", e2);
                        AcidFeedback.warn(BrowserActivity.this, "没有找到可用的文件选择器");
                    }
                }
            }

            @Override
            public void onAgentInputFocusChanged(boolean focused) {
                mAgentInputFocused = focused;
                if (focused) {
                    hideInAppToastImmediately();
                }
                syncHumanUiInputFocus();
            }
        });
        mAgentFloatingView.setHeightProvider(new AgentFloatingView.HeightProvider() {
            @Override
            public int getAvailableHeight() {
                return mCenterFrame != null ? mCenterFrame.getHeight() : 0;
            }
        });
        mCenterFrame.addView(mAgentFloatingView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));
        mOverlayStack.registerViewport(mAgentFloatingView);
    }

    private void initModalSheets() {
        // 1. Agent Sessions
        mSessionsSheet = new AgentSessionsSheet(this, mAgentLoop, new AgentSessionsSheet.OnSessionActionListener() {
            @Override
            public void onSessionSwitched(String sessionId) {
                if (mAgentFloatingView != null && mAgentLoop != null) {
                    mAgentFloatingView.clearPendingAttachments(true);
                    mAgentFloatingView.renderSessionChatStream(mAgentLoop.getActiveSession());
                }
            }

            @Override
            public void onSessionCreated() {
                if (mAgentFloatingView != null && mAgentLoop != null) {
                    mAgentFloatingView.clearPendingAttachments(true);
                    mAgentFloatingView.renderSessionChatStream(mAgentLoop.getActiveSession());
                }
            }
        });
        attachModalSheet(mSessionsSheet);

        // 2. Bookmarks & History
        mBookmarksHistorySheet = new BookmarksHistorySheet(
            this, mDataStore, mController,
            new BookmarksHistorySheet.OnNavigateListener() {
                @Override
                public void onNavigateUrl(String url) {
                    mOverlayStack.dismissAllModals();
                    navigateFromSecondaryUi(url);
                }

                @Override
                public void onNavigateBookmark(String url, String containerId) {
                    mOverlayStack.dismissAllModals();
                    navigateBookmarkFromSecondaryUi(url, containerId);
                }

                @Override
                public void onNavigateHistory(String url, String containerId) {
                    mOverlayStack.dismissAllModals();
                    navigateHistoryFromSecondaryUi(url, containerId);
                }
            }
        );
        mBookmarksHistorySheet.setBookmarkIoListener(new BookmarksHistorySheet.BookmarkIoListener() {
            @Override
            public void onImportBookmarksRequested() {
                requestBookmarkImportPicker();
            }

            @Override
            public void onExportBookmarksRequested() {
                exportBookmarksToHtml();
            }
        });
        attachModalSheet(mBookmarksHistorySheet);

        // 3. Downloads Manager
        mDownloadsSheet = new DownloadsSheet(this, mController.getDownloadCoordinator());
        attachModalSheet(mDownloadsSheet);

        // 4. Download Confirmation
        mDownloadConfirmSheet = new DownloadConfirmSheet(this, mController.getDownloadCoordinator());
        attachModalSheet(mDownloadConfirmSheet);

        // 5. About & OTA Update
        mAboutSheet = new AboutSheet(this, new AboutSheet.OnAboutActionListener() {
            @Override
            public void onNavigateToUrl(String url) {
                mOverlayStack.dismissAllModals();
                navigateFromSecondaryUi(url);
            }

            @Override
            public void onStartApkDownload(String url, String fileName) {
                mOverlayStack.dismissAllModals();
                if (mController != null) {
                    mController.getDownloadCoordinator().startDownload(
                        url, fileName, null, null,
                        "application/vnd.android.package-archive", 0
                    );
                }
            }
        });
        attachModalSheet(mAboutSheet);

        // 6. Userscripts Manager & Installer
        mUserscriptSheet = new UserscriptSheet(
            this, mController.getUserscriptManager(),
            new UserscriptSheet.OnScriptActionListener() {
                @Override
                public void onRunScript(UserscriptMeta meta) {
                    if (mController != null) {
                        boolean ok = mController.runUserscriptNow(meta);
                        if (ok) {
                            AcidFeedback.ok(BrowserActivity.this, "已执行「" + meta.name + "」");
                        } else {
                            AcidFeedback.warn(
                                BrowserActivity.this,
                                "「" + meta.name + "」不适用于当前页面 (" + meta.describeScope() + ")"
                            );
                        }
                    }
                }

                @Override
                public void onScriptsChanged() {
                    updateMenuSheetCards();
                }

                @Override
                public void onQueryCommands(UserscriptManager.MenuCommandsCallback cb) {
                    if (mController != null) mController.queryUserscriptCommands(cb);
                }

                @Override
                public void onRunCommand(UserscriptManager.MenuCommand cmd) {
                    if (mController != null) mController.runUserscriptCommand(cmd);
                }

                @Override
                public void onOpenMarketUrl(String url) {
                    if (mController != null && url != null) {
                        mController.loadUrl(url, true);
                    }
                }
            }
        );
        attachModalSheet(mUserscriptSheet);

        mSkillSheet = new SkillSheet(this, mController != null ? mController.getSkillManager() : null);
        attachModalSheet(mSkillSheet);

        // 7. AdBlock Engine
        mAdBlockSheet = new AdBlockSheet(
            this,
            AdBlockManager.getInstance(this),
            new AdBlockSheet.OnAdBlockStateChangeListener() {
                @Override
                public void onAdBlockStateChanged(boolean enabled) {
                    updateShieldVisual();
                    updateMenuSheetCards();
                    if (mSettingsSheet != null) {
                        mSettingsSheet.refresh();
                    }
                }
            }
        );
        mAdBlockSheet.setOnOpenPrivacyCenterListener(new Runnable() {
            @Override
            public void run() {
                if (mVeilPrivacyCenterSheet == null) return;
                mVeilPrivacyCenterSheet.prepareDefault();
                if (mAdBlockSheet != null && mAdBlockSheet.isShowing()) {
                    mOverlayStack.pushModal(mAdBlockSheet, mVeilPrivacyCenterSheet);
                } else {
                    mOverlayStack.openRootModal(mVeilPrivacyCenterSheet);
                }
            }
        });
        attachModalSheet(mAdBlockSheet);

        // 7b. Veil Stealth & Anti-Detect Console
        mStealthSheet = new VeilFingerprintSheet(
            this,
            mController,
            new VeilFingerprintSheet.OnStealthStateChangeListener() {
                @Override
                public void onStealthStateChanged(VeilContainerEnv.Profile profile) {
                    updateShieldVisual();
                    updateMenuSheetCards();
                    updateContainerBadge();
                }
            }
        );
        attachModalSheet(mStealthSheet);

        // 7c. Veil Multi-Container & Proxy Isolation Console
        mVeilContainerSheet = new VeilContainerSheet(
            this,
            mController,
            new VeilContainerSheet.OnContainerSheetActionListener() {
                @Override
                public void onContainersChanged() {
                    updateShieldVisual();
                    updateMenuSheetCards();
                    updateContainerBadge();
                    updateAccountStrip();
                    if (mTabsOverview != null && mTabsOverview.isShowing()) {
                        mTabsOverview.renderTabsGrid();
                    }
                }

                @Override
                public void onOpenProxySubscriptions() {
                    if (mProxySubSheet == null) return;
                    mProxySubSheet.prepareBrowseMode();
                    if (mVeilContainerSheet != null && mVeilContainerSheet.isShowing()) {
                        mOverlayStack.pushModal(mVeilContainerSheet, mProxySubSheet);
                    } else {
                        mOverlayStack.openRootModal(mProxySubSheet);
                    }
                }

                @Override
                public void onPickProxyNode(
                    String currentProxyUri,
                    VeilProxySubscriptionSheet.OnNodeSelectedListener listener
                ) {
                    if (mProxySubSheet == null) return;
                    mProxySubSheet.preparePickerMode(currentProxyUri, listener);
                    if (mVeilContainerSheet != null && mVeilContainerSheet.isShowing()) {
                        mOverlayStack.pushModal(mVeilContainerSheet, mProxySubSheet);
                    } else {
                        mOverlayStack.openRootModal(mProxySubSheet);
                    }
                }
            }
        );
        attachModalSheet(mVeilContainerSheet);

        // 7d. Veil Isolated Container Cookie & Keep-Alive Console
        mCookieKeepAliveSheet = new VeilCookieKeepAliveSheet(this, mController);
        attachModalSheet(mCookieKeepAliveSheet);

        // 7e. Veil Proxy Subscriptions & IP Purity Console
        mProxySubSheet = new VeilProxySubscriptionSheet(this, mController);
        attachModalSheet(mProxySubSheet);

        // 7f. Veil Privacy, Permissions & Site Data Center
        mVeilPrivacyCenterSheet = new VeilPrivacyCenterSheet(
            this,
            mController,
            new VeilPrivacyCenterSheet.OnPrivacyActionListener() {
                @Override
                public void onSiteDataCleared(String containerId, String host) {
                    updateAccountStrip();
                    updateContainerBadge();
                }

                @Override
                public void onOpenCookieKeepAliveRequested() {
                    if (mCookieKeepAliveSheet == null) return;
                    BrowserController.TabSession cur = mController != null ? mController.getActiveTab() : null;
                    String cid = cur != null ? cur.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;
                    mCookieKeepAliveSheet.prepare(VeilCookieKeepAliveSheet.TAB_COOKIE, cid);
                    if (mVeilPrivacyCenterSheet != null && mVeilPrivacyCenterSheet.isShowing()) {
                        mOverlayStack.pushModal(mVeilPrivacyCenterSheet, mCookieKeepAliveSheet);
                    } else {
                        mOverlayStack.openRootModal(mCookieKeepAliveSheet);
                    }
                }
            }
        );
        attachModalSheet(mVeilPrivacyCenterSheet);

        // 7b. Extensions Hub & Tools Center
        mExtensionsHubSheet = new VeilExtensionsHubSheet(
            this,
            mController.getExtensionManager(),
            mController.getExtensionRuntime(),
            mController.getUserscriptManager(),
            mController.getContainerManager(),
            new VeilExtensionsHubSheet.HubActionListener() {
                @Override
                public String getCurrentUrl() {
                    BrowserController.TabSession cur = mController.getActiveTab();
                    return cur != null ? cur.url : "";
                }

                @Override
                public String getCurrentContainerId() {
                    VeilContainerManager.Container c = mController.getActiveContainer();
                    return c != null ? c.id : VeilContainerManager.DEFAULT_CONTAINER_ID;
                }

                @Override
                public boolean isCurrentStealth() {
                    VeilContainerEnv.Profile p = mController.getContainerEnv();
                    return p != null && p.isIsolated();
                }

                @Override
                public void onOpenUrl(String url) {
                    if (url != null) mController.loadUrl(url, true);
                }

                @Override
                public void onOpenUrlInContainer(String url, String containerId) {
                    if (url != null) mController.openNewTabInContainer(url, containerId, true);
                }

                @Override
                public void onOpenUserscripts() {
                    mUserscriptSheet.renderScripts();
                    mOverlayStack.openRootModal(mUserscriptSheet);
                }

                @Override
                public void onRunUserscript(UserscriptMeta meta) {
                    boolean ok = mController.runUserscriptNow(meta);
                    if (ok) {
                        AcidFeedback.ok(BrowserActivity.this, "已执行「" + meta.name + "」");
                    } else {
                        AcidFeedback.warn(BrowserActivity.this, "「" + meta.name + "」当前不可执行");
                    }
                }

                @Override
                public void onQueryUserscriptCommands(UserscriptManager.MenuCommandsCallback cb) {
                    mController.queryUserscriptCommands(cb);
                }

                @Override
                public void onRunUserscriptCommand(UserscriptManager.MenuCommand cmd) {
                    mController.runUserscriptCommand(cmd);
                }

                @Override
                public void onFindInPage() {
                    showFindInPageBar();
                }

                @Override
                public void onAddToHomeScreen() {
                    WebAppShortcutManager.promptInstallCurrentTab(BrowserActivity.this, mController, mIsDarkMode);
                }

                @Override
                public void onOpenContainers() {
                    if (mVeilContainerSheet != null) {
                        mVeilContainerSheet.renderContent();
                        mOverlayStack.openRootModal(mVeilContainerSheet);
                    }
                }

                @Override
                public void onOpenPrivacyCenter() {
                    openPrivacyCenterSheet(null, null, VeilPrivacyCenterSheet.TAB_CURRENT_SITE);
                }

                @Override
                public void onOpenProxySubscriptions() {
                    if (mProxySubSheet != null) {
                        mProxySubSheet.prepareBrowseMode();
                        mOverlayStack.openRootModal(mProxySubSheet);
                    }
                }

                @Override
                public void onToggleDevTools() {
                    mController.toggleDevToolsOnActiveTab();
                }

                @Override
                public void onRequestImportLocalExtension() {
                    requestLocalExtensionImportPicker();
                }

                @Override
                public void onExtensionsChanged() {
                    updateStoreDetectBanner();
                }
            }
        );
        attachModalSheet(mExtensionsHubSheet);
        if (mController.getGeckoExtensionManager() != null) {
            mExtensionsHubSheet.setGeckoExtensionManager(mController.getGeckoExtensionManager());
        }

        // 8. Model Provider Configuration
        mProviderConfigSheet = new ModelProviderConfigSheet(
            this, mAgentLoop.getModelStore(),
            new ModelProviderConfigSheet.OnConfigChangeListener() {
                @Override
                public void onProviderConfigChanged() {
                    if (mAgentFloatingView != null) {
                        mAgentFloatingView.refreshAgentStatusLabel();
                    }
                    updateMenuSheetCards();
                }
            }
        );
        attachModalSheet(mProviderConfigSheet);

        // 9. Session Model & Reasoning Effort Selector
        mModelSelectorSheet = new AgentModelSelectorSheet(
            this, mAgentLoop.getModelStore(),
            new AgentModelSelectorSheet.ModelSelectorListener() {
                @Override
                public void onOpenModelProviderConfig() {
                    mOverlayStack.pushModal(mModelSelectorSheet, mProviderConfigSheet);
                }

                @Override
                public void onModelConfigChanged() {
                    if (mAgentFloatingView != null) {
                        mAgentFloatingView.refreshAgentStatusLabel();
                    }
                    updateMenuSheetCards();
                }
            }
        );
        attachModalSheet(mModelSelectorSheet);

        // 10. MCP Control Gateway & Security Sheet
        mMcpSheet = new McpSheet(
            this, mDataStore, mHttpServer, mMcpRelayClient,
            new McpSheet.OnMcpActionListener() {
                @Override
                public void onToggleMcpServer(boolean enable) {
                    if (enable) {
                        startMcpServerInternal();
                    } else {
                        stopMcpServerInternal();
                    }
                }

                @Override
                public void onRestartMcpServer() {
                    restartMcpServerInternal();
                }

                @Override
                public void onStartMcpRelay(String url, String token, String proxyMode, String proxyUrl) {
                    startMcpRelayInternal(url, token, proxyMode, proxyUrl, true);
                }

                @Override
                public void onStopMcpRelay() {
                    if (mDataStore != null) {
                        mDataStore.setMcpRelayEnabled(false);
                    }
                    stopMcpRelayInternal();
                    AcidFeedback.info(BrowserActivity.this, "已停止远程中继");
                }
            }
        );
        attachModalSheet(mMcpSheet);

        // 11. Settings Center (Hierarchical L1/L2)
        mSettingsSheet = new BrowserSettingsSheet(
            this, mDataStore,
            new BrowserSettingsSheet.OnSettingsActionListener() {
                @Override
                public void onOpenModelConfig() {
                    mOverlayStack.pushModal(mSettingsSheet, mProviderConfigSheet);
                }

                @Override
                public void onOpenMcp() {
                    mMcpSheet.renderContent();
                    mOverlayStack.pushModal(mSettingsSheet, mMcpSheet);
                }

                @Override
                public void onOpenAgentFloatingWindow() {
                    mOverlayStack.dismissAllModals();
                    mAgentFloatingView.show();
                }

                @Override
                public void onOpenAdBlock() {
                    mAdBlockSheet.renderContent();
                    mOverlayStack.pushModal(mSettingsSheet, mAdBlockSheet);
                }

                @Override
                public void onOpenUserscripts() {
                    mUserscriptSheet.renderScripts();
                    mOverlayStack.pushModal(mSettingsSheet, mUserscriptSheet);
                }

                @Override
                public void onOpenSkills() {
                    mSkillSheet.renderContent();
                    mOverlayStack.pushModal(mSettingsSheet, mSkillSheet);
                }

                @Override
                public void onOpenAbout() {
                    mOverlayStack.pushModal(mSettingsSheet, mAboutSheet);
                }

                @Override
                public void onClearDataRequested(
                    boolean clearCache,
                    boolean clearCookies,
                    boolean clearHistory,
                    boolean clearStorage,
                    boolean clearWorkspace
                ) {
                    int wsDeleted = 0;
                    if (clearWorkspace && mController != null) {
                        wsDeleted = mDataStore.clearWorkspaceTempFiles(mController.getWorkspaceDir());
                    }
                    int cleaned = mDataStore.clearBrowsingData(
                        mController, clearCache, clearCookies, clearHistory, clearStorage, false
                    );
                    if (clearWorkspace && mController != null) {
                        cleaned++;
                    }
                    if (mSettingsSheet != null) mSettingsSheet.refresh();
                    String msg;
                    if (clearWorkspace) {
                        String wsDetail = wsDeleted > 0
                            ? ("清理 " + wsDeleted + " 个工作区临时项")
                            : "工作区无临时残留";
                        msg = "已清除 " + cleaned + " 类数据 (" + wsDetail + "，配置与脚本已保留)";
                    } else {
                        msg = "已清除所选浏览数据 (" + cleaned + " 类)";
                    }
                    AcidFeedback.ok(BrowserActivity.this, msg);
                }

                @Override
                public void onClearWorkspaceOnlyRequested() {
                    int cleaned = mDataStore.clearWorkspaceTempFiles(mController.getWorkspaceDir());
                    String msg = cleaned > 0
                        ? ("已清理 AI 工作区 (" + cleaned + " 个临时项，settings.json 与脚本已保留)")
                        : "AI 工作区当前无临时残留 (settings.json 与脚本已安全保留)";
                    AcidFeedback.ok(BrowserActivity.this, msg);
                }

                @Override
                public void onHomeUrlChanged(int type, String customUrl) {
                    if (mController != null) {
                        mController.loadUrl(mController.getHomeUrl());
                    }
                }

                @Override
                public void onWebDebuggingChanged(boolean enabled) {
                    if (mController != null) {
                        mController.setWebDebuggingEnabled(enabled);
                    }
                    AcidFeedback.info(
                        BrowserActivity.this,
                        enabled ? "已开启网页远程调试" : "已关闭网页远程调试"
                    );
                }

                @Override
                public void onDoNotTrackChanged(boolean enabled) {
                    AcidFeedback.info(
                        BrowserActivity.this,
                        enabled ? "已开启 DNT 请求" : "已关闭 DNT 请求"
                    );
                }

                @Override
                public void onBlockImagesChanged(boolean enabled) {
                    if (mController != null) {
                        mController.setBlockImages(enabled);
                    }
                    AcidFeedback.info(
                        BrowserActivity.this,
                        enabled ? "已开启无图省流模式" : "已恢复正常图片加载"
                    );
                }

                @Override
                public void onLanguageChanged(int langIndex) {
                    applyLanguageHotSwitch();
                }

                @Override
                public void onWebTextZoomChanged(int zoom) {
                    if (mController != null) {
                        mController.setWebTextZoom(zoom);
                    }
                }

                @Override
                public void onShowAccountStripChanged(boolean enabled) {
                    updateAccountStrip();
                }

                @Override
                public void onImportBookmarksRequested() {
                    requestBookmarkImportPicker();
                }

                @Override
                public void onExportBookmarksRequested() {
                    exportBookmarksToHtml();
                }

                @Override
                public void onTestWebDavRequested(
                    WebDavClient.WebDavConfig config,
                    BrowserBackupManager.BackupResultCallback callback
                ) {
                    BrowserBackupManager.testConnectionAsync(BrowserActivity.this, config, callback);
                }

                @Override
                public void onWebDavUploadRequested(BrowserBackupManager.BackupResultCallback callback) {
                    BrowserBackupManager.uploadToWebDavAsync(
                        BrowserActivity.this,
                        createBackupWorkspaceTarget(),
                        WebDavClient.loadConfig(BrowserActivity.this),
                        WebDavClient.loadSyncSelection(BrowserActivity.this),
                        callback
                    );
                }

                @Override
                public void onWebDavRestoreRequested(
                    boolean overwriteMode,
                    BrowserBackupManager.BackupResultCallback callback
                ) {
                    BrowserBackupManager.restoreFromWebDavAsync(
                        BrowserActivity.this,
                        createBackupWorkspaceTarget(),
                        WebDavClient.loadConfig(BrowserActivity.this),
                        WebDavClient.loadSyncSelection(BrowserActivity.this),
                        overwriteMode,
                        new Runnable() {
                            @Override
                            public void run() {
                                applyFullBackupRestoreUiRefresh();
                            }
                        },
                        callback
                    );
                }

                @Override
                public void onExportLocalBackupZipRequested(BrowserBackupManager.BackupResultCallback callback) {
                    BrowserBackupManager.exportLocalZipAndShare(
                        BrowserActivity.this,
                        mController,
                        createBackupWorkspaceTarget(),
                        WebDavClient.loadSyncSelection(BrowserActivity.this),
                        mIsDarkMode,
                        callback
                    );
                }

                @Override
                public void onImportLocalBackupZipRequested(boolean overwriteMode) {
                    mPendingZipRestoreOverwrite = overwriteMode;
                    BrowserBackupManager.startZipImportPicker(BrowserActivity.this, REQUEST_CODE_IMPORT_BACKUP_ZIP);
                }
            }
        );
        attachModalSheet(mSettingsSheet);

        // 11. Bottom Main Menu Sheet
        mMenuSheet = new BrowserMenuSheet(this, new BrowserMenuSheet.MenuActionListener() {
            @Override
            public void onToggleDarkMode() {
                toggleDarkMode();
            }

            @Override
            public void onToggleIncognitoMode() {
                toggleIncognitoMode();
            }

            @Override
            public void onOpenBookmarks() {
                BrowserController.TabSession cur = mController.getActiveTab();
                mBookmarksHistorySheet.prepareTab(
                    BookmarksHistorySheet.TAB_BOOKMARKS,
                    cur != null ? cur.title : "",
                    cur != null ? cur.url : ""
                );
                mOverlayStack.openRootModal(mBookmarksHistorySheet);
            }

            @Override
            public void onOpenHistory() {
                BrowserController.TabSession cur = mController.getActiveTab();
                mBookmarksHistorySheet.prepareTab(
                    BookmarksHistorySheet.TAB_HISTORY,
                    cur != null ? cur.title : "",
                    cur != null ? cur.url : ""
                );
                mOverlayStack.openRootModal(mBookmarksHistorySheet);
            }

            @Override
            public void onToggleDesktopMode() {
                boolean nextDesktop = !mController.isDesktopMode();
                mController.setDesktopMode(nextDesktop, true);
                updateMenuSheetCards();
                AcidFeedback.info(
                    BrowserActivity.this,
                    nextDesktop ? "已切换为电脑端视口 (1280px)" : "已切换为移动端视口"
                );
            }

            @Override
            public void onOpenDownloads() {
                mOverlayStack.openRootModal(mDownloadsSheet);
            }

            @Override
            public void onOpenAgentFloatingWindow() {
                mAgentFloatingView.toggle();
            }

            @Override
            public void onOpenModelProviderConfig() {
                mOverlayStack.openRootModal(mProviderConfigSheet);
            }

            @Override
            public void onOpenAbout() {
                mOverlayStack.openRootModal(mAboutSheet);
            }

            @Override
            public void onOpenMcp() {
                if (mMcpSheet != null) {
                    mMcpSheet.renderContent();
                    mOverlayStack.openRootModal(mMcpSheet);
                }
            }

            @Override
            public void onOpenExtensionsHub() {
                if (mExtensionsHubSheet != null) {
                    mExtensionsHubSheet.renderContent();
                    mOverlayStack.openRootModal(mExtensionsHubSheet);
                }
            }

            @Override
            public void onOpenUserscripts() {
                mUserscriptSheet.renderScripts();
                mOverlayStack.openRootModal(mUserscriptSheet);
            }

            @Override
            public void onOpenSkills() {
                mSkillSheet.renderContent();
                mOverlayStack.openRootModal(mSkillSheet);
            }

            @Override
            public void onOpenAdBlock() {
                mAdBlockSheet.renderContent();
                mOverlayStack.openRootModal(mAdBlockSheet);
            }

            @Override
            public void onOpenStealth() {
                if (mStealthSheet != null) {
                    mStealthSheet.renderContent();
                    mOverlayStack.openRootModal(mStealthSheet);
                }
            }

            @Override
            public void onOpenContainers() {
                if (mVeilContainerSheet != null) {
                    mVeilContainerSheet.renderContent();
                    mOverlayStack.openRootModal(mVeilContainerSheet);
                }
            }

            @Override
            public void onOpenProxySubscriptions() {
                if (mProxySubSheet != null) {
                    mProxySubSheet.prepareBrowseMode();
                    mOverlayStack.openRootModal(mProxySubSheet);
                }
            }

            @Override
            public void onOpenCookieKeepAlive() {
                openCookieKeepAliveSheet(VeilCookieKeepAliveSheet.TAB_COOKIE, null);
            }

            @Override
            public void onOpenPrivacyCenter() {
                openPrivacyCenterSheet(null, null, VeilPrivacyCenterSheet.TAB_CURRENT_SITE);
            }

            @Override
            public void onOpenSettings() {
                mSettingsSheet.setMcpRunning(mHttpServer != null && mHttpServer.isRunning());
                mOverlayStack.openRootModal(mSettingsSheet);
            }

            @Override
            public void onToggleFullscreenMode() {
                toggleFullscreenMode();
            }

            @Override
            public void onAddToHomeScreen() {
                WebAppShortcutManager.promptInstallCurrentTab(
                    BrowserActivity.this, mController, mIsDarkMode
                );
            }
        }, mDataStore);
        attachModalSheet(mMenuSheet);
    }

    private void attachModalSheet(AcidBottomSheetView sheet) {
        mRootContainer.addView(sheet, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));
        mOverlayStack.registerModal(sheet);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    /**
     * Enforces HTTP(S)-only scheme allowlist for external {@code ACTION_VIEW} Intents so exported
     * explicit Intents can never inject {@code javascript:}, {@code file://}, or {@code data:} URIs.
     */
    public static boolean isSafeExternalViewUri(String rawUri) {
        if (rawUri == null) return false;
        String trimmed = rawUri.trim();
        if (trimmed.isEmpty()) return false;
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    public static boolean shouldEnterPwaStandalone(Intent intent) {
        if (intent == null) return false;
        return intent.getBooleanExtra(WebAppShortcutManager.EXTRA_VEIL_PWA_STANDALONE, false);
    }

    public static String extractShortcutTargetUrl(Intent intent) {
        if (intent == null) return null;
        String extraUrl = intent.getStringExtra(WebAppShortcutManager.EXTRA_VEIL_SHORTCUT_URL);
        if (extraUrl != null && !extraUrl.trim().isEmpty()) {
            return extraUrl.trim();
        }
        Uri data = intent.getData();
        return data != null ? data.toString() : null;
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null || (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
            return;
        }
        boolean standalone = shouldEnterPwaStandalone(intent);
        String targetUrl = extractShortcutTargetUrl(intent);
        String shortcutTitle = intent.getStringExtra(WebAppShortcutManager.EXTRA_VEIL_SHORTCUT_TITLE);
        String containerId = intent.getStringExtra(WebAppShortcutManager.EXTRA_VEIL_CONTAINER_ID);

        if (Intent.ACTION_VIEW.equals(intent.getAction()) || (targetUrl != null && !targetUrl.isEmpty())) {
            if (targetUrl != null && mController != null) {
                if (!isSafeExternalViewUri(targetUrl)) {
                    android.util.Log.w("AcidBrowserAct", "Blocked unsafe external Intent URI scheme: " + targetUrl);
                    return;
                }
                BrowserController.TabSession active = mController.getActiveTab();
                String resolvedCid = (containerId != null && !containerId.trim().isEmpty())
                    ? VeilContainerManager.normalizeContainerId(containerId)
                    : null;
                boolean reuseInitialHome = !isChromeLockedByAgent()
                    && active != null
                    && mController.getTabs().size() == 1
                    && mController.isHomeUrl(active.url)
                    && (resolvedCid == null || resolvedCid.equals(active.containerId));
                if (resolvedCid != null && !VeilContainerManager.DEFAULT_CONTAINER_ID.equals(resolvedCid)) {
                    if (reuseInitialHome) {
                        mController.loadUrl(targetUrl);
                    } else {
                        mController.openNewTabInContainer(targetUrl, resolvedCid, true);
                    }
                } else if (reuseInitialHome || (!isChromeLockedByAgent() && !BrowserController.canOpenScriptedTab(mController.getTabs().size()))) {
                    mController.loadUrl(targetUrl);
                } else {
                    mController.createNewTab(targetUrl, true);
                }
                setPwaStandaloneMode(standalone, targetUrl, shortcutTitle, containerId);
            }
        } else if (Intent.ACTION_MAIN.equals(intent.getAction()) && mIsPwaStandalone) {
            setPwaStandaloneMode(false, null, null, null);
        }
    }

    private int dp(float v) {
        return AcidTheme.dp(this, v);
    }

    // =========================================================================
    // Browser Chrome Construction (Top Bar, Viewport, Takeover Banner, Toolbar)
    // =========================================================================

    private View buildContentView() {
        mRootContainer = new WindowPixelCopyCapturer.MaskingFrameLayout(this);
        mRootContainer.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        mMainContentLayout = new LinearLayout(this);
        mMainContentLayout.setOrientation(LinearLayout.VERTICAL);
        mMainContentLayout.setBackgroundColor(AcidTheme.LIGHT_BG);
        // Act as non-editor focus sink so clearFocus()/GONE never bounces into mEtUrl or WebView
        mMainContentLayout.setFocusable(true);
        mMainContentLayout.setFocusableInTouchMode(true);
        mMainContentLayout.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);

        // --- Top Bar ---
        mTopBar = new LinearLayout(this);
        mTopBar.setOrientation(LinearLayout.HORIZONTAL);
        mTopBar.setGravity(Gravity.CENTER_VERTICAL);
        mTopBar.setPadding(dp(8), dp(6), dp(8), dp(6));

        mShieldBox = new LinearLayout(this);
        mShieldBox.setGravity(Gravity.CENTER);
        mShieldBox.setPadding(dp(6), dp(6), dp(6), dp(6));
        mShieldBox.setClickable(true);
        mShieldBox.setFocusable(true);
        mBtnShield = new AcidIcons.SvgIconView(this, AcidIcons.ICON_SHIELD, AcidTheme.LIGHT_ACCENT, 18);
        mShieldBox.addView(mBtnShield);
        mShieldBox.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (blockIfChromeLocked()) return;
                if (mAdBlockSheet != null) {
                    mAdBlockSheet.renderContent();
                    mOverlayStack.openRootModal(mAdBlockSheet);
                }
            }
        });
        mShieldBox.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (blockIfChromeLocked()) return true;
                openPrivacyCenterSheet(null, null, VeilPrivacyCenterSheet.TAB_CURRENT_SITE);
                return true;
            }
        });
        mTopBar.addView(mShieldBox);

        mSearchContainer = new LinearLayout(this);
        mSearchContainer.setOrientation(LinearLayout.HORIZONTAL);
        mSearchContainer.setGravity(Gravity.CENTER_VERTICAL);
        mSearchContainer.setPadding(dp(10), dp(2), dp(4), dp(2));

        mSearchIcon = new AcidIcons.SvgIconView(this, AcidIcons.ICON_SEARCH, AcidTheme.LIGHT_MUTED, 14);
        mSearchContainer.addView(mSearchIcon);

        mEtUrl = new EditText(this);
        mEtUrl.setSingleLine(true);
        mEtUrl.setHint(AcidLocale.tr("搜索或输入网址..."));
        mEtUrl.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        mEtUrl.setBackgroundColor(Color.TRANSPARENT);
        mEtUrl.setPadding(dp(6), dp(4), dp(6), dp(4));
        mEtUrl.setImeOptions(EditorInfo.IME_ACTION_GO);
        mEtUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        mEtUrl.setSelectAllOnFocus(true);
        View.OnClickListener lockedUrlClickGuard = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                blockIfChromeLocked();
            }
        };
        mSearchContainer.setOnClickListener(lockedUrlClickGuard);
        mEtUrl.setOnClickListener(lockedUrlClickGuard);
        mEtUrl.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                mUrlBarFocused = hasFocus;
                if (hasFocus) {
                    hideInAppToastImmediately();
                }
                syncHumanUiInputFocus();
            }
        });
        mEtUrl.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE ||
                    (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
                    if (blockIfChromeLocked()) return true;
                    AcidTheme.hideKeyboard(BrowserActivity.this);
                    if (mTabsOverview != null && mTabsOverview.isShowing()) {
                        mTabsOverview.dismiss();
                    }
                    mController.loadUrl(mEtUrl.getText().toString());
                    BrowserController.TabSession tab = mController.getActiveTab();
                    if (tab != null && tab.usingGecko && mController.getGeckoView() != null) {
                        mController.getGeckoView().requestFocus();
                    } else if (tab != null && tab.webView != null && tab.webView.isFocusable()) {
                        tab.webView.requestFocus();
                    } else if (mMainContentLayout != null) {
                        mMainContentLayout.requestFocus();
                    } else {
                        mEtUrl.clearFocus();
                    }
                    return true;
                }
                return false;
            }
        });
        mSearchContainer.addView(mEtUrl, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));

        mContainerBadge = new TextView(this);
        mContainerBadge.setSingleLine(true);
        mContainerBadge.setEllipsize(TextUtils.TruncateAt.END);
        mContainerBadge.setMaxWidth(dp(96));
        mContainerBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
        mContainerBadge.setTypeface(Typeface.DEFAULT_BOLD);
        mContainerBadge.setGravity(Gravity.CENTER_VERTICAL);
        mContainerBadge.setPadding(dp(7), dp(3), dp(7), dp(3));
        mContainerBadge.setClickable(true);
        mContainerBadge.setFocusable(true);
        mContainerBadge.setVisibility(View.GONE);
        mContainerBadge.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (blockIfChromeLocked()) return;
                if (mVeilContainerSheet != null) {
                    mVeilContainerSheet.renderContent();
                    mOverlayStack.openRootModal(mVeilContainerSheet);
                }
            }
        });
        mContainerBadge.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (blockIfChromeLocked()) return true;
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                toggleAccountStripCollapsed();
                return true;
            }
        });
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        badgeLp.leftMargin = dp(4);
        badgeLp.rightMargin = dp(2);
        mSearchContainer.addView(mContainerBadge, badgeLp);

        mReloadBox = new LinearLayout(this);
        mReloadBox.setGravity(Gravity.CENTER);
        mReloadBox.setClickable(true);
        mReloadBox.setFocusable(true);
        mBtnReload = new AcidIcons.SvgIconView(this, AcidIcons.ICON_RELOAD, AcidTheme.LIGHT_MUTED, 17);
        mBtnReload.setStrokeWidthDp(1.5f);
        mReloadBox.addView(mBtnReload);
        mReloadBox.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (blockIfChromeLocked()) return;
                BrowserController.TabSession tab = mController.getActiveTab();
                if (tab != null) {
                    if (tab.isLoading) {
                        mController.stopLoadingActiveTab();
                    } else {
                        mController.reloadActiveTab();
                    }
                }
            }
        });
        mSearchContainer.addView(mReloadBox, new LinearLayout.LayoutParams(dp(36), dp(32)));

        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        );
        searchLp.setMargins(dp(4), 0, dp(4), 0);
        mTopBar.addView(mSearchContainer, searchLp);

        // Agent Trigger Button
        mBtnTopAgent = new FrameLayout(this);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        btnLp.gravity = Gravity.CENTER_VERTICAL;
        btnLp.leftMargin = dp(2);
        mBtnTopAgent.setLayoutParams(btnLp);
        mBtnTopAgent.setClickable(true);
        mBtnTopAgent.setFocusable(true);

        int iconSize = dp(19);
        mIconTopAgent = new AcidIcons.SvgIconView(this, AcidIcons.ICON_AGENT, AcidTheme.LIGHT_ICON, 19);
        mBtnTopAgent.addView(mIconTopAgent, new FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER));

        mAgentUnreadBadge = new TextView(this);
        mAgentUnreadBadge.setText("!");
        mAgentUnreadBadge.setTextColor(Color.WHITE);
        mAgentUnreadBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_MICRO);
        mAgentUnreadBadge.setTypeface(Typeface.DEFAULT_BOLD);
        mAgentUnreadBadge.setGravity(Gravity.CENTER);
        int badgeSize = dp(13);
        mAgentUnreadBadge.setBackground(AcidTheme.pillBg(this, AcidTheme.COLOR_RED, Color.WHITE, AcidTheme.RADIUS_PILL));
        mAgentUnreadBadge.setLayoutParams(new FrameLayout.LayoutParams(
            badgeSize, badgeSize, Gravity.TOP | Gravity.END
        ));
        mAgentUnreadBadge.setVisibility(View.GONE);
        mBtnTopAgent.addView(mAgentUnreadBadge);

        mBtnTopAgent.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mAgentFloatingView != null) {
                    mAgentFloatingView.toggle();
                }
            }
        });
        mTopBar.addView(mBtnTopAgent);

        mMainContentLayout.addView(mTopBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        mTopBarDivider = new View(this);
        mMainContentLayout.addView(mTopBarDivider, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
        ));

        mProgressBar = new View(this);
        mProgressBar.setVisibility(View.INVISIBLE);
        mProgressBar.setPivotX(0f);
        mProgressBar.setScaleX(0f);
        mMainContentLayout.addView(mProgressBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(2)
        ));

        mTakeoverBar = new AgentBannerView(this, new AgentBannerView.OnBannerActionListener() {
            @Override
            public void onBannerActionClicked() {
                handleTakeoverBannerAction();
            }
        });
        mMainContentLayout.addView(mTakeoverBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        mFindInPageBar = buildFindInPageBar();
        mFindInPageBar.setVisibility(View.GONE);
        mMainContentLayout.addView(mFindInPageBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        // --- Center Viewport ---
        mCenterFrame = new WindowPixelCopyCapturer.MaskingFrameLayout(this);
        mWebViewContainer = new FrameLayout(this);
        mOverlayView = new AgentOverlayView(this);
        mOverlayView.setDelegateAgentBorderToChromeOverlay(false);
        mCenterFrame.addView(mWebViewContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));
        mCenterFrame.setPrimaryChild(mWebViewContainer);
        mCenterFrame.addView(mOverlayView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        mCenterFrame.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                int oldH = oldBottom - oldTop;
                int newH = bottom - top;
                if (newH > 0 && newH != oldH && mAgentFloatingView != null && mAgentFloatingView.isShowing()) {
                    mAgentFloatingView.updateFloatingWindowPosition(oldH > 0);
                }
            }
        });

        mMainContentLayout.addView(mCenterFrame, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));

        // --- Chrome / Edge Store Auto-Detect Extension Install Banner ---
        mStoreDetectBar = buildStoreDetectBar();
        mStoreDetectBar.setVisibility(View.GONE);
        mMainContentLayout.addView(mStoreDetectBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        // --- Bottom Same-Site Multi-Account Quick-Switch Strip ---
        mAccountStripDivider = new View(this);
        mMainContentLayout.addView(mAccountStripDivider, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(0.5f * getResources().getDisplayMetrics().density))
        ));

        mAccountStripScroll = buildAccountStrip();
        mMainContentLayout.addView(mAccountStripScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(29)
        ));

        // --- Bottom 5-Button Toolbar ---
        mBottomDivider = new View(this);
        mMainContentLayout.addView(mBottomDivider, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
        ));

        mBottomBar = buildBottomToolbar();
        mMainContentLayout.addView(mBottomBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
        ));

        mRootContainer.addView(mMainContentLayout, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));
        mRootContainer.setPrimaryChild(mMainContentLayout);

        mLockBorderOverlay = new AgentLockChromeOverlay(this);
        mLockBorderOverlay.attachTrackedViews(
            mRootContainer,
            mMainContentLayout,
            mTopBar,
            mSearchContainer,
            mBtnTopAgent,
            mTakeoverBar,
            mCenterFrame,
            mBottomBar,
            mBtnTabs
        );
        mRootContainer.addView(mLockBorderOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));
        View.OnLayoutChangeListener lockOutlineSyncListener = new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                if (mLockBorderOverlay != null) {
                    mLockBorderOverlay.invalidateOutlineGeometry();
                }
            }
        };
        mMainContentLayout.addOnLayoutChangeListener(lockOutlineSyncListener);
        mTopBar.addOnLayoutChangeListener(lockOutlineSyncListener);
        mTakeoverBar.addOnLayoutChangeListener(lockOutlineSyncListener);
        mCenterFrame.addOnLayoutChangeListener(lockOutlineSyncListener);
        mBottomBar.addOnLayoutChangeListener(lockOutlineSyncListener);

        // Video / CustomView Fullscreen layer
        mCustomViewContainer = new FrameLayout(this);
        mCustomViewContainer.setBackgroundColor(Color.BLACK);
        mCustomViewContainer.setVisibility(View.GONE);
        mRootContainer.addView(mCustomViewContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // Floating Exit Fullscreen pill button
        mBtnExitFullscreen = buildExitFullscreenButton();
        mBtnExitFullscreen.setVisibility(View.GONE);
        FrameLayout.LayoutParams exitLp = new FrameLayout.LayoutParams(
            dp(42), dp(42), Gravity.BOTTOM | Gravity.END
        );
        exitLp.rightMargin = dp(16);
        exitLp.bottomMargin = dp(24);
        mRootContainer.addView(mBtnExitFullscreen, exitLp);

        // Standalone PWA discreet floating trigger + menu card
        initPwaStandaloneOverlay();

        mInAppToastView = buildInAppToastView();
        mInAppToastView.setVisibility(View.GONE);
        FrameLayout.LayoutParams toastLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
        );
        toastLp.leftMargin = dp(20);
        toastLp.rightMargin = dp(20);
        toastLp.bottomMargin = dp(60);
        mRootContainer.addView(mInAppToastView, toastLp);

        if (Build.VERSION.SDK_INT >= 30) {
            mRootContainer.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                    boolean activeFullscreen = mIsFullscreenMode
                        || (mController != null && mController.isCustomViewShowing());
                    int leftPad = 0;
                    int topPad = 0;
                    int rightPad = 0;
                    int bottomPad = 0;
                    if (activeFullscreen) {
                        if (mCustomViewContainer.getVisibility() != View.VISIBLE) {
                            bottomPad = extractImeBottomInset(insets);
                        }
                    } else {
                        android.graphics.Insets sys = insets.getInsets(
                            android.view.WindowInsets.Type.systemBars()
                                | android.view.WindowInsets.Type.displayCutout()
                        );
                        android.graphics.Insets ime = insets.getInsets(
                            android.view.WindowInsets.Type.ime()
                        );
                        leftPad = sys.left;
                        topPad = sys.top;
                        rightPad = sys.right;
                        bottomPad = Math.max(sys.bottom, ime.bottom);
                    }
                    if (v.getPaddingLeft() != leftPad
                        || v.getPaddingTop() != topPad
                        || v.getPaddingRight() != rightPad
                        || v.getPaddingBottom() != bottomPad) {
                        v.setPadding(leftPad, topPad, rightPad, bottomPad);
                    }
                    return v.onApplyWindowInsets(
                        insets.inset(leftPad, topPad, rightPad, bottomPad)
                    );
                }
            });
        }

        return mRootContainer;
    }

    private FrameLayout buildExitFullscreenButton() {
        FrameLayout btn = new FrameLayout(this);
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setBackground(AcidTheme.pillBg(this, Color.parseColor("#99000000"), Color.parseColor("#44FFFFFF"), dp(21)));
        AcidIcons.SvgIconView icon = new AcidIcons.SvgIconView(this, AcidIcons.ICON_FULLSCREEN_EXIT, Color.WHITE, 20);
        btn.addView(icon, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        btn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setFullscreenMode(false);
            }
        });
        return btn;
    }

    private TextView buildInAppToastView() {
        TextView tv = new TextView(this) {
            @Override
            public boolean onTouchEvent(android.view.MotionEvent event) {
                return false; // Strictly touch-transparent so underlying controls/inputs are never blocked
            }
        };
        tv.setClickable(false);
        tv.setFocusable(false);
        tv.setFocusableInTouchMode(false);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setMaxLines(4);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(14), dp(9), dp(14), dp(9));
        if (Build.VERSION.SDK_INT >= 21) {
            tv.setElevation(dp(8));
        }
        styleInAppToastView(tv, AcidFeedback.LEVEL_INFO);
        return tv;
    }

    private void styleInAppToastView(TextView tv, int level) {
        if (tv == null) return;
        int bg = mIsDarkMode ? Color.parseColor("#EE16161C") : Color.parseColor("#F01E293B");
        int stroke;
        if (level == AcidFeedback.LEVEL_OK) {
            stroke = AcidTheme.COLOR_GREEN;
        } else if (level == AcidFeedback.LEVEL_WARN) {
            stroke = AcidTheme.COLOR_AMBER;
        } else if (level == AcidFeedback.LEVEL_ERROR) {
            stroke = AcidTheme.COLOR_RED;
        } else {
            stroke = mIsDarkMode ? Color.parseColor("#334155") : Color.parseColor("#475569");
        }
        tv.setBackground(AcidTheme.cardBorderBg(this, bg, stroke, 1, AcidTheme.RADIUS_CARD));
        tv.setTextColor(Color.parseColor("#F8FAFC"));
    }

    private boolean renderInAppToast(String translatedMessage, int level, long durationMs) {
        if (mInAppToastView == null || mRootContainer == null) return false;
        boolean destroyed = Build.VERSION.SDK_INT >= 17 && isDestroyed();
        if (!AcidFeedback.isInAppHostEligible(isFinishing(), destroyed, hasWindowFocus())) {
            return false;
        }
        mInAppToastLevel = level;
        styleInAppToastView(mInAppToastView, level);
        mInAppToastView.setText(translatedMessage);

        boolean placeAtTop = shouldPlaceInAppToastAtTop(
            mAgentFloatingView != null && mAgentFloatingView.isShowing(),
            mAgentInputFocused,
            mUrlBarFocused
        );
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) mInAppToastView.getLayoutParams();
        if (lp != null) {
            int desiredGravity = (placeAtTop ? Gravity.TOP : Gravity.BOTTOM) | Gravity.CENTER_HORIZONTAL;
            int desiredTop = placeAtTop ? dp(56) : 0;
            boolean stripVisible = mAccountStripScroll != null && mAccountStripScroll.getVisibility() == View.VISIBLE;
            int desiredBottom = placeAtTop ? 0 : dp(stripVisible ? 90 : 60);
            if (lp.gravity != desiredGravity || lp.topMargin != desiredTop || lp.bottomMargin != desiredBottom) {
                lp.gravity = desiredGravity;
                lp.topMargin = desiredTop;
                lp.bottomMargin = desiredBottom;
                mInAppToastView.setLayoutParams(lp);
            }
        }

        mInAppToastView.removeCallbacks(mHideInAppToastRunnable);
        mInAppToastView.animate().cancel();
        mInAppToastView.setAlpha(0f);
        mInAppToastView.setVisibility(View.VISIBLE);
        mInAppToastView.bringToFront();
        mInAppToastView.animate().alpha(1f).setDuration(120L).start();
        mInAppToastView.postDelayed(mHideInAppToastRunnable, Math.max(800L, durationMs));
        return true;
    }

    private void hideInAppToastAnimated() {
        if (mInAppToastView == null || mInAppToastView.getVisibility() != View.VISIBLE) return;
        mInAppToastView.animate().cancel();
        mInAppToastView.animate()
            .alpha(0f)
            .setDuration(120L)
            .withEndAction(new Runnable() {
                @Override
                public void run() {
                    if (mInAppToastView != null) {
                        mInAppToastView.setVisibility(View.GONE);
                    }
                }
            })
            .start();
    }

    private void hideInAppToastImmediately() {
        if (mInAppToastView == null) return;
        mInAppToastView.removeCallbacks(mHideInAppToastRunnable);
        mInAppToastView.animate().cancel();
        mInAppToastView.setAlpha(1f);
        mInAppToastView.setVisibility(View.GONE);
    }

    private void handleTakeoverBannerAction() {
        if (mController == null) return;
        int cur = mController.getControlMode();
        if (cur == AgentOverlayView.MODE_TAKEOVER_REQUESTED) {
            if (mAgentLoop != null && mAgentLoop.isPausedForTakeover()) {
                mAgentLoop.resumeFromTakeover();
            } else if (mAgentLoop == null || !mAgentLoop.isRunning()) {
                mController.setControlMode(AgentOverlayView.MODE_HUMAN, "");
            }
            return;
        }
        if (cur == AgentOverlayView.MODE_AGENT) {
            boolean isDrivingCurrent = mController.isAgentDrivingCurrentTab();
            if (!isDrivingCurrent) {
                int boundTabId = mController.getAgentBoundTabId();
                if (boundTabId > 0) {
                    mController.switchToTab(boundTabId);
                }
                return;
            }
            if (mAgentLoop != null && mAgentLoop.isRunning()) {
                mAgentLoop.pauseForTakeover("用户主动接管");
            } else {
                mController.setControlMode(AgentOverlayView.MODE_HUMAN, "");
            }
            return;
        }
        if (mAgentLoop != null && mAgentLoop.isRunning()) {
            if (!mController.isAgentDrivingCurrentTab()) {
                int boundTabId = mController.getAgentBoundTabId();
                if (boundTabId > 0) {
                    mController.switchToTab(boundTabId);
                    return;
                }
            }
            if (mAgentFloatingView != null) {
                mAgentFloatingView.toggle();
            }
            return;
        }
        boolean hasActiveAutomation = (mHttpServer != null && mHttpServer.isRunning());
        mController.setControlMode(
            hasActiveAutomation ? AgentOverlayView.MODE_AGENT : AgentOverlayView.MODE_HUMAN,
            ""
        );
    }

    private LinearLayout buildBottomToolbar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        mBtnBack = createBottomTabItem();
        mIconBack = new AcidIcons.SvgIconView(this, AcidIcons.ICON_BACK, AcidTheme.LIGHT_ICON_DISABLED, 20);
        mBtnBack.addView(mIconBack);
        mBtnBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mTabsOverview != null && mTabsOverview.isShowing()) {
                    mTabsOverview.dismiss();
                    return;
                }
                if (blockIfChromeLocked()) return;
                BrowserController.TabSession tab = mController != null ? mController.getActiveTab() : null;
                if (mController != null && mController.canTabGoBack(tab)) {
                    mController.goBackActiveTab();
                }
            }
        });
        bar.addView(mBtnBack, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        mBtnForward = createBottomTabItem();
        mIconForward = new AcidIcons.SvgIconView(this, AcidIcons.ICON_FORWARD, AcidTheme.LIGHT_ICON_DISABLED, 20);
        mBtnForward.addView(mIconForward);
        mBtnForward.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mTabsOverview != null && mTabsOverview.isShowing()) {
                    mTabsOverview.dismiss();
                    return;
                }
                if (blockIfChromeLocked()) return;
                if (mController != null && mController.canActiveTabGoForward()) {
                    mController.goForwardActiveTab();
                }
            }
        });
        bar.addView(mBtnForward, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        mBtnHome = createBottomTabItem();
        mIconHome = new AcidIcons.SvgIconView(this, AcidIcons.ICON_HOME, AcidTheme.LIGHT_ICON, 21);
        mBtnHome.addView(mIconHome);
        mBtnHome.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mTabsOverview != null && mTabsOverview.isShowing()) {
                    mTabsOverview.dismiss();
                    return;
                }
                if (blockIfChromeLocked()) return;
                mController.loadUrl(mController.getHomeUrl());
            }
        });
        bar.addView(mBtnHome, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        mBtnTabs = createBottomTabItem();
        mIconTabs = new AcidIcons.TabBoxView(this, AcidTheme.LIGHT_ICON, 18);
        mBtnTabs.addView(mIconTabs);
        mBtnTabs.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mTabsOverview != null) {
                    mTabsOverview.toggle();
                }
            }
        });
        mBtnTabs.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (blockIfChromeLocked()) return true;
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                toggleAccountStripCollapsed();
                return true;
            }
        });
        bar.addView(mBtnTabs, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        mBtnToolbox = createBottomTabItem();
        mBtnToolbox.setContentDescription(AcidLocale.tr("工具箱"));
        mIconToolbox = new AcidIcons.SvgIconView(this, AcidIcons.ICON_TOOLBOX, AcidTheme.LIGHT_ICON, 20);
        mBtnToolbox.addView(mIconToolbox);
        mBtnToolbox.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (blockIfChromeLocked()) return;
                if (mMenuSheet != null) {
                    if (mMenuSheet.isShowing()
                        && mMenuSheet.getActiveGroup() == BrowserMenuSheet.GROUP_TOOLBOX) {
                        mMenuSheet.dismiss();
                    } else {
                        mMenuSheet.setActiveGroup(BrowserMenuSheet.GROUP_TOOLBOX);
                        updateMenuSheetCards();
                        mOverlayStack.openRootModal(mMenuSheet);
                    }
                }
            }
        });
        bar.addView(mBtnToolbox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        mBtnMenu = createBottomTabItem();
        mBtnMenu.setContentDescription(AcidLocale.tr("菜单"));
        mIconMenu = new AcidIcons.SvgIconView(this, AcidIcons.ICON_MENU, AcidTheme.LIGHT_ICON, 20);
        mBtnMenu.addView(mIconMenu);
        mBtnMenu.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (blockIfChromeLocked()) return;
                if (mMenuSheet != null) {
                    if (mMenuSheet.isShowing()
                        && mMenuSheet.getActiveGroup() == BrowserMenuSheet.GROUP_GENERAL) {
                        mMenuSheet.dismiss();
                    } else {
                        mMenuSheet.setActiveGroup(BrowserMenuSheet.GROUP_GENERAL);
                        updateMenuSheetCards();
                        mOverlayStack.openRootModal(mMenuSheet);
                    }
                }
            }
        });
        bar.addView(mBtnMenu, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        return bar;
    }

    private LinearLayout createBottomTabItem() {
        LinearLayout item = new LinearLayout(this);
        item.setGravity(Gravity.CENTER);
        item.setClickable(true);
        item.setFocusable(true);
        return item;
    }

    // =========================================================================
    // Mode Switches & Theme Propagation
    // =========================================================================

    private boolean syncFromHotReloadedSettings() {
        if (mSyncingHotReload) return false;
        mSyncingHotReload = true;
        try {
            boolean langChanged = AcidLocale.syncFromDataStore(this, mDataStore);
            if (mController != null) {
                mController.applySettingsHotReload();
            }
            boolean storeDark = mDataStore.isDarkMode();
            if (mIsDarkMode != storeDark) {
                mIsDarkMode = storeDark;
                applyTheme(mIsDarkMode);
            }
            boolean storeFullscreen = mDataStore.isFullscreenEnabled();
            if (mIsFullscreenMode != storeFullscreen) {
                setFullscreenMode(storeFullscreen);
            }
            if (mHttpServer != null) {
                boolean wantMcp = mDataStore.isMcpServerEnabled();
                boolean wantLan = mDataStore.isMcpLanEnabled();
                if (wantMcp) {
                    if (!mHttpServer.isRunning()) {
                        mHttpServer.start();
                    } else if (mHttpServer.isLanBound() != wantLan) {
                        mHttpServer.stop();
                        mHttpServer.start();
                    }
                } else if (mHttpServer.isRunning()) {
                    mHttpServer.stop();
                }
            }
            updateShieldVisual();
            updateAccountStrip();
            if (mSettingsSheet != null) {
                mSettingsSheet.setMcpRunning(mHttpServer != null && mHttpServer.isRunning());
            }
            if (langChanged) {
                applyLanguageHotSwitch();
                return true;
            } else {
                updateMenuSheetCards();
                if (mSettingsSheet != null) {
                    mSettingsSheet.refresh();
                }
                return false;
            }
        } finally {
            mSyncingHotReload = false;
        }
    }

    private void applyLanguageHotSwitch() {
        AcidLocale.syncFromDataStore(this, mDataStore);
        updateAddressBarVisual();
        syncAgentBanner();
        refreshPwaOverlayTheme();
        if (mOverlayView != null) {
            mOverlayView.postInvalidate();
        }
        if (mMenuSheet != null) {
            mMenuSheet.refreshLanguage();
            updateMenuSheetCards();
        }
        if (mBtnToolbox != null) {
            mBtnToolbox.setContentDescription(AcidLocale.tr("工具箱"));
        }
        if (mBtnMenu != null) {
            mBtnMenu.setContentDescription(AcidLocale.tr("菜单"));
        }
        if (mAgentFloatingView != null) {
            mAgentFloatingView.refreshLanguage();
        }
        if (mTabsOverview != null && mTabsOverview.isShowing()) {
            mTabsOverview.renderTabsGrid();
        }
        AcidBottomSheetView[] allSheets = new AcidBottomSheetView[]{
            mSettingsSheet, mAboutSheet, mMcpSheet, mAdBlockSheet, mStealthSheet,
            mVeilContainerSheet, mCookieKeepAliveSheet, mProxySubSheet, mVeilPrivacyCenterSheet,
            mExtensionsHubSheet, mUserscriptSheet, mSkillSheet, mBookmarksHistorySheet,
            mDownloadsSheet, mDownloadConfirmSheet, mSessionsSheet,
            mModelSelectorSheet, mProviderConfigSheet
        };
        updateContainerBadge();
        updateAccountStrip();
        updateStoreDetectBanner();
        for (AcidBottomSheetView s : allSheets) {
            if (s == null) continue;
            if (s.isShowing()) {
                s.refreshActivePage();
            } else {
                s.markNeedsRenderOnShow();
            }
        }
        if (mController != null) {
            mController.pushLanguageToActiveHomeTabs();
        }
    }

    private void toggleDarkMode() {
        mIsDarkMode = !mIsDarkMode;
        mDataStore.setDarkMode(mIsDarkMode);
        if (mController != null) {
            mController.setDarkMode(mIsDarkMode);
        }
        applyTheme(mIsDarkMode);
        updateMenuSheetCards();
    }

    private void toggleIncognitoMode() {
        mIncognitoMode = !mIncognitoMode;
        if (mController != null) {
            mController.setIncognitoMode(mIncognitoMode);
        }
        updateAddressBarVisual();
        updateMenuSheetCards();
        AcidFeedback.info(
            this,
            mIncognitoMode
                ? "已开启无痕模式 (禁用历史记录、表单保存与磁盘缓存)"
                : "已退出无痕模式 (已自动清理临时缓存与会话 Cookie)"
        );
    }

    public void setFullscreenMode(boolean enabled) {
        mIsFullscreenMode = enabled;
        if (mDataStore != null && mDataStore.isFullscreenEnabled() != enabled) {
            mDataStore.setFullscreenEnabled(enabled);
        }
        applyFullscreenWindowFlags(enabled);

        if (mIsPwaStandalone) {
            mTopBar.setVisibility(View.GONE);
            mTopBarDivider.setVisibility(View.GONE);
            mBottomBar.setVisibility(View.GONE);
            mBottomDivider.setVisibility(View.GONE);
            if (mAccountStripScroll != null) mAccountStripScroll.setVisibility(View.GONE);
            if (mAccountStripDivider != null) mAccountStripDivider.setVisibility(View.GONE);
            if (mBtnExitFullscreen != null) {
                mBtnExitFullscreen.setVisibility(View.GONE);
            }
            updateMenuSheetCards();
            syncChromeLockUi();
            return;
        }

        mTopBar.setVisibility(View.VISIBLE);
        if (enabled) {
            mTopBar.setPadding(dp(10), dp(3), dp(10), dp(3));
        } else {
            mTopBar.setPadding(dp(8), dp(6), dp(8), dp(6));
        }
        mTopBarDivider.setVisibility(View.VISIBLE);
        if (mProgressBar != null && mProgressBar.getVisibility() == View.GONE) {
            mProgressBar.setVisibility(View.INVISIBLE);
        }
        mBottomBar.setVisibility(enabled ? View.GONE : View.VISIBLE);
        mBottomDivider.setVisibility(enabled ? View.GONE : View.VISIBLE);
        updateAccountStrip();

        if (mBtnExitFullscreen != null) {
            mBtnExitFullscreen.setVisibility(enabled ? View.VISIBLE : View.GONE);
        }
        updateMenuSheetCards();
        syncChromeLockUi();
    }

    private void initPwaStandaloneOverlay() {
        android.content.SharedPreferences uiPrefs = getSharedPreferences(PREF_UI_FLAGS, MODE_PRIVATE);
        mPwaPillEdgeSide = normalizePwaEdgeSide(uiPrefs.getString(PREF_PWA_EDGE_SIDE, PWA_EDGE_RIGHT));
        mPwaPillYRatio = clampPwaYRatio(uiPrefs.getFloat(PREF_PWA_Y_RATIO, PWA_DEFAULT_Y_RATIO));

        mPwaMiniPill = new FrameLayout(this);
        mPwaMiniPill.setClickable(true);
        mPwaMiniPill.setFocusable(true);
        mPwaMiniPill.setAlpha(PWA_ALPHA_ACTIVE);
        mPwaMiniPill.setVisibility(View.GONE);
        if (Build.VERSION.SDK_INT >= 21) {
            mPwaMiniPill.setElevation(dp(6));
        }
        mPwaMiniIcon = new AcidIcons.SvgIconView(this, AcidIcons.ICON_MENU, Color.WHITE, 15);
        mPwaMiniPill.addView(mPwaMiniIcon, new FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER));

        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        mPwaMiniPill.setOnTouchListener(new View.OnTouchListener() {
            private float downRawX;
            private float downRawY;
            private float startX;
            private float startY;
            private boolean dragging;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        cancelPwaPillIdleDim();
                        v.animate().cancel();
                        v.setAlpha(PWA_ALPHA_ACTIVE);
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        startX = v.getX();
                        startY = v.getY();
                        dragging = false;
                        mPwaPillDragging = false;
                        return true;

                    case MotionEvent.ACTION_MOVE: {
                        float dx = event.getRawX() - downRawX;
                        float dy = event.getRawY() - downRawY;
                        if (!dragging && Math.hypot(dx, dy) > touchSlop) {
                            dragging = true;
                            mPwaPillDragging = true;
                            if (mPwaMenuExpanded) {
                                setPwaMenuExpanded(false);
                            }
                        }
                        if (dragging) {
                            int cw = mRootContainer != null ? mRootContainer.getWidth() : 0;
                            int ch = mRootContainer != null ? mRootContainer.getHeight() : 0;
                            int pw = v.getWidth() > 0 ? v.getWidth() : dp(36);
                            int ph = v.getHeight() > 0 ? v.getHeight() : dp(28);
                            int margin = dp(10);
                            float minX = margin;
                            float maxX = Math.max(margin, cw - pw - margin);
                            float minY = Math.max(margin, ch * PWA_MIN_Y_RATIO - ph / 2f);
                            float maxY = Math.max(minY, Math.min(ch - ph - margin, ch * PWA_MAX_Y_RATIO - ph / 2f));
                            float nextX = Math.max(minX, Math.min(maxX, startX + dx));
                            float nextY = Math.max(minY, Math.min(maxY, startY + dy));
                            v.setX(nextX);
                            v.setY(nextY);
                        }
                        return true;
                    }

                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: {
                        boolean wasDragging = dragging;
                        dragging = false;
                        mPwaPillDragging = false;
                        if (!wasDragging) {
                            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                                setPwaMenuExpanded(!mPwaMenuExpanded);
                            }
                            if (!mPwaMenuExpanded) {
                                schedulePwaPillDim();
                            }
                            return true;
                        }
                        int cw = mRootContainer != null ? mRootContainer.getWidth() : 0;
                        int ch = mRootContainer != null ? mRootContainer.getHeight() : 0;
                        int pw = v.getWidth() > 0 ? v.getWidth() : dp(36);
                        int ph = v.getHeight() > 0 ? v.getHeight() : dp(28);
                        PwaPillPosition snap = computePwaPillSnapPosition(
                            cw, ch, pw, ph, v.getX() + (pw / 2f), v.getY() + (ph / 2f), dp(10)
                        );
                        mPwaPillEdgeSide = snap.edgeSide;
                        mPwaPillYRatio = snap.yRatio;
                        savePwaPillPreferences();
                        v.animate()
                            .x(snap.x)
                            .y(snap.y)
                            .setDuration(220L)
                            .setInterpolator(new DecelerateInterpolator())
                            .start();
                        schedulePwaPillDim();
                        return true;
                    }
                    default:
                        return false;
                }
            }
        });

        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(
            dp(36), dp(28), Gravity.TOP | Gravity.START
        );
        mRootContainer.addView(mPwaMiniPill, pillLp);

        mPwaMenuCard = new LinearLayout(this);
        mPwaMenuCard.setOrientation(LinearLayout.VERTICAL);
        mPwaMenuCard.setVisibility(View.GONE);
        mPwaMenuCard.setPadding(dp(6), dp(6), dp(6), dp(6));
        if (Build.VERSION.SDK_INT >= 21) {
            mPwaMenuCard.setElevation(dp(8));
        }

        mPwaMenuHeader = new TextView(this);
        mPwaMenuHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mPwaMenuHeader.setTypeface(Typeface.DEFAULT_BOLD);
        mPwaMenuHeader.setSingleLine(true);
        mPwaMenuHeader.setEllipsize(TextUtils.TruncateAt.END);
        mPwaMenuHeader.setPadding(dp(10), dp(6), dp(10), dp(6));
        mPwaMenuCard.addView(mPwaMenuHeader);

        mPwaActionRefresh = buildPwaActionItem("刷新页面", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setPwaMenuExpanded(false);
                if (mController != null) {
                    mController.reloadActiveTab();
                }
            }
        });
        mPwaMenuCard.addView(mPwaActionRefresh);

        mPwaActionOpenInVeil = buildPwaActionItem("在 Veil 中打开", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setPwaStandaloneMode(false, null, null, null);
                AcidFeedback.info(BrowserActivity.this, "已切换回 Veil 浏览器模式");
            }
        });
        mPwaMenuCard.addView(mPwaActionOpenInVeil);

        mPwaActionHide = buildPwaActionItem("隐藏悬浮球", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setPwaMenuExpanded(false);
                mPwaPillTemporarilyHidden = true;
                cancelPwaPillIdleDim();
                if (mPwaMiniPill != null) {
                    mPwaMiniPill.animate().cancel();
                    mPwaMiniPill.setVisibility(View.GONE);
                }
                AcidFeedback.info(BrowserActivity.this, "已暂时隐藏悬浮球，按返回键可重新显示");
            }
        });
        mPwaMenuCard.addView(mPwaActionHide);

        mPwaActionExit = buildPwaActionItem("退出应用模式", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setPwaStandaloneMode(false, null, null, null);
                finish();
            }
        });
        mPwaMenuCard.addView(mPwaActionExit);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
            dp(176), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START
        );
        mRootContainer.addView(mPwaMenuCard, cardLp);

        mRootContainer.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(
                View v, int left, int top, int right, int bottom,
                int oldLeft, int oldTop, int oldRight, int oldBottom
            ) {
                if (mIsPwaStandalone && !mPwaPillDragging) {
                    applyPwaPillPositionImmediate();
                    if (mPwaMenuExpanded) {
                        positionPwaMenuCard();
                    }
                }
            }
        });

        refreshPwaOverlayTheme();
    }

    private void savePwaPillPreferences() {
        try {
            getSharedPreferences(PREF_UI_FLAGS, MODE_PRIVATE)
                .edit()
                .putString(PREF_PWA_EDGE_SIDE, mPwaPillEdgeSide)
                .putFloat(PREF_PWA_Y_RATIO, mPwaPillYRatio)
                .apply();
        } catch (Throwable ignored) {}
    }

    private void cancelPwaPillIdleDim() {
        mPwaIdleHandler.removeCallbacks(mPwaIdleDimRunnable);
    }

    private void schedulePwaPillDim() {
        cancelPwaPillIdleDim();
        if (mIsPwaStandalone && !mPwaMenuExpanded && !mPwaPillDragging && !mPwaPillTemporarilyHidden) {
            mPwaIdleHandler.postDelayed(mPwaIdleDimRunnable, PWA_IDLE_DIM_DELAY_MS);
        }
    }

    private void applyPwaPillPositionImmediate() {
        if (mPwaMiniPill == null || mRootContainer == null) return;
        int cw = mRootContainer.getWidth();
        int ch = mRootContainer.getHeight();
        if (cw <= 0 || ch <= 0) {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            cw = dm.widthPixels;
            ch = dm.heightPixels;
        }
        int pw = mPwaMiniPill.getWidth() > 0 ? mPwaMiniPill.getWidth() : dp(36);
        int ph = mPwaMiniPill.getHeight() > 0 ? mPwaMiniPill.getHeight() : dp(28);
        PwaPillPosition pos = resolvePwaPillCoordinates(
            cw, ch, pw, ph, mPwaPillEdgeSide, mPwaPillYRatio, dp(10)
        );
        mPwaMiniPill.setX(pos.x);
        mPwaMiniPill.setY(pos.y);
    }

    private void positionPwaMenuCard() {
        if (mPwaMenuCard == null || mPwaMiniPill == null || mRootContainer == null) return;
        int cw = mRootContainer.getWidth();
        int ch = mRootContainer.getHeight();
        if (cw <= 0 || ch <= 0) {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            cw = dm.widthPixels;
            ch = dm.heightPixels;
        }
        int pw = mPwaMiniPill.getWidth() > 0 ? mPwaMiniPill.getWidth() : dp(36);
        int ph = mPwaMiniPill.getHeight() > 0 ? mPwaMiniPill.getHeight() : dp(28);
        int cardW = mPwaMenuCard.getWidth();
        int cardH = mPwaMenuCard.getHeight();
        if (cardW <= 0 || cardH <= 0) {
            mPwaMenuCard.measure(
                View.MeasureSpec.makeMeasureSpec(dp(176), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(Math.max(ch, dp(320)), View.MeasureSpec.AT_MOST)
            );
            cardW = mPwaMenuCard.getMeasuredWidth();
            cardH = mPwaMenuCard.getMeasuredHeight();
        }
        PwaMenuCardPosition cardPos = computePwaMenuCardPosition(
            cw, ch,
            mPwaMiniPill.getX(), mPwaMiniPill.getY(), pw, ph,
            cardW, cardH,
            mPwaPillEdgeSide, dp(10), dp(8)
        );
        mPwaMenuCard.setX(cardPos.x);
        mPwaMenuCard.setY(cardPos.y);
    }

    private TextView buildPwaActionItem(String label, View.OnClickListener onClick) {
        TextView tv = new TextView(this);
        tv.setText(AcidLocale.tr(label));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setPadding(dp(10), dp(9), dp(10), dp(9));
        tv.setSingleLine(true);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(onClick);
        return tv;
    }

    private void refreshPwaOverlayTheme() {
        if (mPwaMiniPill != null) {
            int pillBg = mIsDarkMode ? Color.parseColor("#B3181920") : Color.parseColor("#B81E293B");
            int pillStroke = mIsDarkMode ? Color.parseColor("#44FFFFFF") : Color.parseColor("#33FFFFFF");
            mPwaMiniPill.setBackground(AcidTheme.pillBg(this, pillBg, pillStroke, dp(14)));
            if (mPwaMiniIcon != null) {
                mPwaMiniIcon.setColor(Color.WHITE);
            }
        }
        if (mPwaMenuCard != null) {
            mPwaMenuCard.setBackground(AcidTheme.pillBg(
                this,
                AcidTheme.raised(mIsDarkMode),
                AcidTheme.border(mIsDarkMode),
                AcidTheme.RADIUS_CONTROL
            ));
            if (mPwaMenuHeader != null) {
                mPwaMenuHeader.setTextColor(AcidTheme.muted(mIsDarkMode));
                String headerText = !TextUtils.isEmpty(mPwaTitle) ? mPwaTitle : mPwaEntryUrl;
                mPwaMenuHeader.setText(headerText != null ? headerText : "PWA");
                mPwaMenuHeader.setVisibility(TextUtils.isEmpty(headerText) ? View.GONE : View.VISIBLE);
            }
            int itemColor = AcidTheme.text(mIsDarkMode);
            if (mPwaActionRefresh != null) {
                mPwaActionRefresh.setText(AcidLocale.tr("刷新页面"));
                mPwaActionRefresh.setTextColor(itemColor);
            }
            if (mPwaActionOpenInVeil != null) {
                mPwaActionOpenInVeil.setText(AcidLocale.tr("在 Veil 中打开"));
                mPwaActionOpenInVeil.setTextColor(itemColor);
            }
            if (mPwaActionHide != null) {
                mPwaActionHide.setText(AcidLocale.tr("隐藏悬浮球"));
                mPwaActionHide.setTextColor(itemColor);
            }
            if (mPwaActionExit != null) {
                mPwaActionExit.setText(AcidLocale.tr("退出应用模式"));
                mPwaActionExit.setTextColor(AcidTheme.COLOR_RED);
            }
        }
    }

    private void setPwaMenuExpanded(boolean expanded) {
        mPwaMenuExpanded = expanded && mIsPwaStandalone;
        if (mPwaMenuCard != null) {
            mPwaMenuCard.setVisibility(mPwaMenuExpanded ? View.VISIBLE : View.GONE);
            if (mPwaMenuExpanded) {
                cancelPwaPillIdleDim();
                if (mPwaMiniPill != null) {
                    mPwaMiniPill.animate().cancel();
                    mPwaMiniPill.setAlpha(PWA_ALPHA_ACTIVE);
                }
                positionPwaMenuCard();
                mPwaMenuCard.bringToFront();
                if (mPwaMiniPill != null) mPwaMiniPill.bringToFront();
            } else {
                schedulePwaPillDim();
            }
        }
    }

    public void setPwaStandaloneMode(boolean enabled, String entryUrl, String title, String containerId) {
        mIsPwaStandalone = enabled;
        mPwaEntryUrl = entryUrl;
        mPwaTitle = title;
        mPwaContainerId = containerId;
        mPwaPillTemporarilyHidden = false;
        setPwaMenuExpanded(false);

        if (mPwaMiniPill != null) {
            mPwaMiniPill.animate().cancel();
            mPwaMiniPill.setVisibility(enabled ? View.VISIBLE : View.GONE);
            if (enabled) {
                mPwaMiniPill.setAlpha(PWA_ALPHA_ACTIVE);
                applyPwaPillPositionImmediate();
                mPwaMiniPill.bringToFront();
                mPwaMiniPill.post(new Runnable() {
                    @Override
                    public void run() {
                        if (mIsPwaStandalone && !mPwaPillDragging) {
                            applyPwaPillPositionImmediate();
                        }
                    }
                });
                schedulePwaPillDim();
            } else {
                cancelPwaPillIdleDim();
            }
        }
        refreshPwaOverlayTheme();

        if (enabled) {
            mTopBar.setVisibility(View.GONE);
            mTopBarDivider.setVisibility(View.GONE);
            mBottomBar.setVisibility(View.GONE);
            mBottomDivider.setVisibility(View.GONE);
            if (mAccountStripScroll != null) mAccountStripScroll.setVisibility(View.GONE);
            if (mAccountStripDivider != null) mAccountStripDivider.setVisibility(View.GONE);
            if (mBtnExitFullscreen != null) {
                mBtnExitFullscreen.setVisibility(View.GONE);
            }
            if (mProgressBar != null) {
                mProgressBar.setVisibility(View.GONE);
            }
        } else {
            boolean savedFullscreen = mDataStore != null && mDataStore.isFullscreenEnabled();
            setFullscreenMode(savedFullscreen);
        }
        updateAccountStrip();
        syncChromeLockUi();
    }

    public void toggleFullscreenMode() {
        setFullscreenMode(!mIsFullscreenMode);
        AcidFeedback.info(
            this,
            mIsFullscreenMode ? "已开启全屏模式 (按返回键或点右下角退出)" : "已退出全屏模式"
        );
    }

    private static int extractImeBottomInset(android.view.WindowInsets insets) {
        if (insets == null || Build.VERSION.SDK_INT < 30) return 0;
        try {
            // WindowInsets.Type.ime() == 8 (1 << 3)
            java.lang.reflect.Method getInsets = insets.getClass().getMethod("getInsets", int.class);
            Object imeInsets = getInsets.invoke(insets, 8);
            if (imeInsets != null) {
                int bottom = imeInsets.getClass().getField("bottom").getInt(imeInsets);
                return Math.max(0, bottom);
            }
        } catch (Exception ignored) {}
        return 0;
    }

    private void applyFullscreenWindowFlags(boolean fullscreen) {
        Window window = getWindow();
        if (window == null) return;
        View decorView = window.getDecorView();

        // Android 9+ (API 28): permit window & top search bar into display cutout band (eliminates black letterbox bar)
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                WindowManager.LayoutParams lp = window.getAttributes();
                if (lp != null) {
                    java.lang.reflect.Field cutoutField = lp.getClass().getField("layoutInDisplayCutoutMode");
                    // 3 = ALWAYS (API 30+), 1 = SHORT_EDGES (API 28-29), 0 = DEFAULT
                    int targetMode = fullscreen ? (Build.VERSION.SDK_INT >= 30 ? 3 : 1) : 0;
                    if (cutoutField.getInt(lp) != targetMode) {
                        cutoutField.setInt(lp, targetMode);
                        window.setAttributes(lp);
                    }
                }
            } catch (Exception ignored) {}
        }

        if (Build.VERSION.SDK_INT >= 30) {
            try {
                // Release decor insets pinning so top bar sits cleanly at physical y=0
                java.lang.reflect.Method setDecorFits = window.getClass().getMethod("setDecorFitsSystemWindows", boolean.class);
                setDecorFits.invoke(window, !fullscreen);

                java.lang.reflect.Method getInsetsController = window.getClass().getMethod("getInsetsController");
                Object controller = getInsetsController.invoke(window);
                if (controller != null) {
                    Class<?> insetsClass = controller.getClass();
                    if (fullscreen) {
                        java.lang.reflect.Method setBehavior = insetsClass.getMethod("setSystemBarsBehavior", int.class);
                        setBehavior.invoke(controller, 2); // BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE = 2
                        java.lang.reflect.Method hide = insetsClass.getMethod("hide", int.class);
                        hide.invoke(controller, 7); // Type.systemBars() = 7
                    } else {
                        java.lang.reflect.Method show = insetsClass.getMethod("show", int.class);
                        show.invoke(controller, 7);
                    }
                }
            } catch (Exception ignored) {}
        }

        int flags = decorView.getSystemUiVisibility();
        final int FULLSCREEN_FLAGS = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE;

        if (fullscreen) {
            flags |= FULLSCREEN_FLAGS;
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        } else {
            flags &= ~FULLSCREEN_FLAGS;
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        }
        decorView.setSystemUiVisibility(flags);
        if (mRootContainer != null) {
            if (!fullscreen && (mRootContainer.getPaddingBottom() != 0 || mRootContainer.getPaddingTop() != 0)) {
                mRootContainer.setPadding(0, 0, 0, 0);
            }
            mRootContainer.requestApplyInsets();
        }
    }

    private void maybeRequestPostNotificationsForMcp() {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return;
            }
            android.content.SharedPreferences prefs = getSharedPreferences(PREF_UI_FLAGS, MODE_PRIVATE);
            if (prefs.getBoolean(PREF_MCP_NOTIF_PROMPTED, false)) {
                return;
            }
            prefs.edit().putBoolean(PREF_MCP_NOTIF_PROMPTED, true).apply();
            requestPermissions(
                new String[]{ android.Manifest.permission.POST_NOTIFICATIONS },
                REQUEST_CODE_POST_NOTIFICATIONS
            );
        } catch (Throwable t) {
            Log.w(TAG, "Failed requesting POST_NOTIFICATIONS permission", t);
        }
    }

    private void startMcpServerInternal() {
        if (mHttpServer == null) return;
        maybeRequestPostNotificationsForMcp();
        final boolean lan = mDataStore.isMcpLanEnabled();
        mHttpServer.start(new HttpControlServer.StartCallback() {
            @Override
            public void onStartResult(boolean success, String errorMessage) {
                if (isFinishing() || isDestroyed()) return;
                if (success) {
                    mDataStore.setMcpServerEnabled(true);
                    AcidFeedback.ok(BrowserActivity.this,
                        "MCP 服务已启动 (" + (lan ? "0.0.0.0:3090 局域网模式" : "127.0.0.1:3090 本机模式") + ")");
                    maybeAutoStartMcpRelay();
                } else {
                    mDataStore.setMcpServerEnabled(false);
                    AcidFeedback.error(BrowserActivity.this,
                        "MCP 服务启动失败" + (errorMessage != null && !errorMessage.isEmpty() ? ": " + errorMessage : ""));
                }
                updateMenuSheetCards();
                if (mSettingsSheet != null) {
                    mSettingsSheet.setMcpRunning(success);
                    mSettingsSheet.refresh();
                }
                if (mMcpSheet != null) {
                    mMcpSheet.renderContent();
                }
            }
        });
    }

    private void stopMcpServerInternal() {
        stopMcpRelayInternal();
        if (mHttpServer == null) return;
        if (mHttpServer.isRunning()) {
            mHttpServer.stop();
        }
        mDataStore.setMcpServerEnabled(false);
        AcidFeedback.info(this, "MCP 服务已停止 (3090 端口已释放)");
        updateMenuSheetCards();
        if (mSettingsSheet != null) {
            mSettingsSheet.setMcpRunning(false);
            mSettingsSheet.refresh();
        }
        if (mMcpSheet != null) {
            mMcpSheet.renderContent();
        }
    }

    private void maybeAutoStartMcpRelay() {
        if (mDataStore == null || mMcpRelayClient == null) return;
        if (!mDataStore.isMcpRelayEnabled()) return;
        String url = mDataStore.getMcpRelayUrl();
        String token = mDataStore.getMcpRelayToken();
        if (VeilMcpRelayClient.normalizeRelayUrl(url) == null || token == null || token.trim().isEmpty()) {
            return;
        }
        startMcpRelayInternal(
            url,
            token,
            mDataStore.getMcpRelayProxyMode(),
            mDataStore.getMcpRelayProxyUrl(),
            false
        );
    }

    private void startMcpRelayInternal(
        final String url,
        final String token,
        final String proxyMode,
        final String proxyUrl,
        final boolean userInitiated
    ) {
        if (mMcpRelayClient == null || mDataStore == null) return;
        final String cleanMode = VeilMcpRelayClient.normalizeProxyMode(proxyMode);
        mDataStore.setMcpRelayUrl(url);
        mDataStore.setMcpRelayToken(token);
        mDataStore.setMcpRelayProxyMode(cleanMode);
        mDataStore.setMcpRelayProxyUrl(proxyUrl);
        mDataStore.setMcpRelayEnabled(true);

        if (mHttpServer != null && !mHttpServer.isRunning()) {
            maybeRequestPostNotificationsForMcp();
            final boolean lan = mDataStore.isMcpLanEnabled();
            mHttpServer.start(new HttpControlServer.StartCallback() {
                @Override
                public void onStartResult(boolean success, String errorMessage) {
                    if (isFinishing() || isDestroyed()) return;
                    if (success) {
                        mDataStore.setMcpServerEnabled(true);
                        updateMenuSheetCards();
                        if (mSettingsSheet != null) {
                            mSettingsSheet.setMcpRunning(true);
                            mSettingsSheet.refresh();
                        }
                        mMcpRelayClient.start(
                            url, token, cleanMode, proxyUrl, mHttpServer.getPort()
                        );
                        VeilKeepAliveService.syncMcpRelayState(
                            BrowserActivity.this, true, mMcpRelayClient.isConnected()
                        );
                        if (mMcpSheet != null) {
                            mMcpSheet.renderContent();
                        }
                        if (userInitiated) {
                            AcidFeedback.ok(BrowserActivity.this,
                                "MCP 服务已启动 (" + (lan ? "0.0.0.0:3090 局域网模式" : "127.0.0.1:3090 本机模式") + ")");
                        }
                    } else {
                        mDataStore.setMcpServerEnabled(false);
                        mDataStore.setMcpRelayEnabled(false);
                        VeilKeepAliveService.syncMcpRelayState(BrowserActivity.this, false, false);
                        if (mMcpSheet != null) {
                            mMcpSheet.renderContent();
                        }
                        AcidFeedback.error(BrowserActivity.this,
                            "MCP 服务启动失败" + (errorMessage != null && !errorMessage.isEmpty() ? ": " + errorMessage : ""));
                    }
                }
            });
            return;
        }

        int port = mHttpServer != null ? mHttpServer.getPort() : HttpControlServer.DEFAULT_PORT;
        mMcpRelayClient.start(url, token, cleanMode, proxyUrl, port);
        VeilKeepAliveService.syncMcpRelayState(this, true, mMcpRelayClient.isConnected());
        if (userInitiated) {
            AcidFeedback.info(this, "远程中继正在连接...");
        }
    }

    private void stopMcpRelayInternal() {
        if (mMcpRelayClient != null) {
            mMcpRelayClient.stop();
        }
        VeilKeepAliveService.syncMcpRelayState(this, false, false);
    }

    private void restartMcpServerInternal() {
        if (mHttpServer == null) return;
        if (mHttpServer.isRunning()) {
            mHttpServer.stop();
            final boolean lan = mDataStore.isMcpLanEnabled();
            mHttpServer.start(new HttpControlServer.StartCallback() {
                @Override
                public void onStartResult(boolean success, String errorMessage) {
                    if (isFinishing() || isDestroyed()) return;
                    if (success) {
                        AcidFeedback.ok(BrowserActivity.this,
                            "MCP 服务已重启 (" + (lan ? "0.0.0.0:3090 局域网模式" : "127.0.0.1:3090 本机模式") + ")");
                    } else {
                        mDataStore.setMcpServerEnabled(false);
                        AcidFeedback.error(BrowserActivity.this,
                            "MCP 服务重启失败" + (errorMessage != null && !errorMessage.isEmpty() ? ": " + errorMessage : ""));
                    }
                    updateMenuSheetCards();
                    if (mSettingsSheet != null) {
                        mSettingsSheet.setMcpRunning(success);
                        mSettingsSheet.refresh();
                    }
                    if (mMcpSheet != null) {
                        mMcpSheet.renderContent();
                    }
                }
            });
        } else {
            updateMenuSheetCards();
            if (mMcpSheet != null) {
                mMcpSheet.renderContent();
            }
        }
    }

    private void updateMenuSheetCards() {
        if (mMenuSheet == null) return;
        int providerCount = (mAgentLoop != null && mAgentLoop.getModelStore() != null)
            ? mAgentLoop.getModelStore().getProviders().size() : 1;
        int modelCount = (mAgentLoop != null && mAgentLoop.getModelStore() != null)
            ? mAgentLoop.getModelStore().getTotalLoadedModelsCount() : 1;
        VeilContainerManager.Container activeC = mController != null ? mController.getActiveContainer() : null;
        boolean containerHighlight = activeC != null && (!activeC.isDefault() || activeC.hasProxy());
        mMenuSheet.updateCards(
            mIsDarkMode,
            mIncognitoMode,
            mController != null && mController.isDesktopMode(),
            mIsFullscreenMode,
            mHttpServer != null && mHttpServer.isRunning(),
            mController != null && mController.getContainerEnv().isIsolated(),
            containerHighlight,
            providerCount,
            modelCount
        );
    }

    private void updateShieldVisual() {
        if (mBtnShield == null) return;
        boolean adBlockEnabled = AdBlockManager.getInstance(this).isEnabled();
        boolean stealthEnabled = mController != null && mController.getContainerEnv().isIsolated();
        int normalColor = (adBlockEnabled || stealthEnabled)
            ? AcidTheme.accent(mIsDarkMode)
            : AcidTheme.muted(mIsDarkMode);
        AgentLockChromeOverlay.applyIconButtonLockStyle(
            mShieldBox, mBtnShield, isChromeLockedByAgent(), true,
            mIsDarkMode, normalColor, AcidTheme.RADIUS_CONTROL
        );
    }

    private void updateAddressBarVisual() {
        if (mSearchContainer == null || mSearchIcon == null || mEtUrl == null) return;
        int searchBg = AcidTheme.searchBg(mIsDarkMode);
        int searchBorder = mIncognitoMode
            ? AcidTheme.COLOR_PURPLE
            : AcidTheme.searchBorder(mIsDarkMode);
        mSearchContainer.setBackground(AcidTheme.pillBg(this, searchBg, searchBorder, AcidTheme.RADIUS_PILL));
        mSearchIcon.setIcon(mIncognitoMode ? AcidIcons.ICON_INCOGNITO : AcidIcons.ICON_SEARCH);
        mEtUrl.setHint(AcidLocale.tr(mIncognitoMode ? "无痕模式 · 搜索或输入网址..." : "搜索或输入网址..."));
        mEtUrl.setTextColor(AcidTheme.text(mIsDarkMode));
        mEtUrl.setHintTextColor(AcidTheme.muted(mIsDarkMode));
        AgentLockChromeOverlay.applyUrlBarLockStyle(
            mSearchContainer, mSearchIcon, mEtUrl, isChromeLockedByAgent(), mIsDarkMode, mIncognitoMode
        );
    }

    private void applyTheme(boolean dark) {
        int bg = AcidTheme.bg(dark);
        int bar = AcidTheme.bar(dark);
        int border = AcidTheme.border(dark);
        int muted = AcidTheme.muted(dark);
        int icon = AcidTheme.icon(dark);
        int accent = AcidTheme.accent(dark);
        int pressed = AcidTheme.rowPressed(dark);

        if (Build.VERSION.SDK_INT >= 21) {
            Window window = getWindow();
            window.setStatusBarColor(bar);
            window.setNavigationBarColor(bar);
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    android.view.WindowInsetsController ic = window.getInsetsController();
                    if (ic != null) {
                        int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                        ic.setSystemBarsAppearance(dark ? 0 : mask, mask);
                    }
                } catch (Throwable ignored) {}
            }
            if (Build.VERSION.SDK_INT >= 23) {
                int flags = window.getDecorView().getSystemUiVisibility();
                if (!dark) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                } else {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    final int FLAG_LIGHT_NAV = 0x00000010;
                    if (!dark) {
                        flags |= FLAG_LIGHT_NAV;
                    } else {
                        flags &= ~FLAG_LIGHT_NAV;
                    }
                }
                window.getDecorView().setSystemUiVisibility(flags);
            }
        }

        getWindow().setBackgroundDrawable(new ColorDrawable(bar));
        if (mRootContainer != null) mRootContainer.setBackgroundColor(bar);
        mMainContentLayout.setBackgroundColor(bg);
        if (mCenterFrame != null) mCenterFrame.setBackgroundColor(bg);
        if (mWebViewContainer != null) mWebViewContainer.setBackgroundColor(bg);
        mTopBar.setBackgroundColor(bar);
        mTopBarDivider.setBackgroundColor(border);
        mBottomBar.setBackgroundColor(bar);
        mBottomDivider.setBackgroundColor(border);
        if (mAccountStripScroll != null) {
            mAccountStripScroll.setBackgroundColor(bar);
        }
        if (mAccountStripDivider != null) {
            mAccountStripDivider.setBackgroundColor(border);
        }
        refreshPwaOverlayTheme();
        if (mTakeoverBar != null) {
            mTakeoverBar.applyTheme(dark);
            syncAgentBanner();
        }

        updateAddressBarVisual();
        updateContainerBadge();
        updateAccountStrip();
        styleFindInPageBar();
        styleStoreDetectBar();
        mProgressBar.setBackgroundColor(accent);

        if (mBtnTabs != null) {
            mBtnTabs.setBackground(AcidTheme.interactiveBg(this, Color.TRANSPARENT, pressed, 0, AcidTheme.RADIUS_CONTROL));
        }
        if (mIconTabs != null) {
            mIconTabs.setColor(icon);
        }
        syncChromeLockUi();

        updateTopAgentButton(
            mAgentLoop != null && mAgentLoop.isRunning(),
            mAgentLoop != null && mAgentLoop.isPausedForTakeover()
        );

        mOverlayStack.applyTheme(dark);
        if (mInAppToastView != null && mInAppToastView.getVisibility() == View.VISIBLE) {
            styleInAppToastView(mInAppToastView, mInAppToastLevel);
        }

        if (mIsFullscreenMode || (mController != null && mController.isCustomViewShowing())) {
            applyFullscreenWindowFlags(true);
        }
    }

    private void updateTopAgentButton(boolean running, boolean pausedForTakeover) {
        if (mIconTopAgent == null || mBtnTopAgent == null) return;
        if (running) {
            int yellow = AcidTheme.COLOR_AMBER;
            mIconTopAgent.setColor(yellow);
            mBtnTopAgent.setBackground(AcidTheme.interactiveBg(
                this, AcidTheme.softTint(yellow, 32), AcidTheme.softTint(yellow, 64), yellow, AcidTheme.RADIUS_CARD
            ));
        } else if (pausedForTakeover) {
            int orange = AcidTheme.COLOR_ORANGE;
            mIconTopAgent.setColor(orange);
            mBtnTopAgent.setBackground(AcidTheme.interactiveBg(
                this, AcidTheme.softTint(orange, 32), AcidTheme.softTint(orange, 64), orange, AcidTheme.RADIUS_CARD
            ));
        } else {
            mIconTopAgent.setColor(AcidTheme.icon(mIsDarkMode));
            mBtnTopAgent.setBackground(AcidTheme.interactiveBg(
                this, Color.TRANSPARENT, AcidTheme.rowPressed(mIsDarkMode), 0, AcidTheme.RADIUS_CONTROL
            ));
        }

        if (mAgentUnreadBadge != null) {
            boolean hasUnread = mAgentFloatingView != null && mAgentFloatingView.hasUnread();
            boolean showBadge = hasUnread && (mAgentFloatingView == null || !mAgentFloatingView.isShowing());
            mAgentUnreadBadge.setVisibility(showBadge ? View.VISIBLE : View.GONE);
        }
    }

    private void updateNavButtons() {
        BrowserController.TabSession tab = mController != null ? mController.getActiveTab() : null;
        boolean canBack = mController != null && mController.canTabGoBack(tab);
        boolean canForward = mController != null && mController.canTabGoForward(tab);
        boolean locked = isChromeLockedByAgent();
        int activeIcon = AcidTheme.icon(mIsDarkMode);
        AgentLockChromeOverlay.applyIconButtonLockStyle(
            mBtnBack, mIconBack, locked, canBack, mIsDarkMode, activeIcon, AcidTheme.RADIUS_CONTROL
        );
        AgentLockChromeOverlay.applyIconButtonLockStyle(
            mBtnForward, mIconForward, locked, canForward, mIsDarkMode, activeIcon, AcidTheme.RADIUS_CONTROL
        );
    }

    // =========================================================================
    // BrowserController.BrowserStateListener Callbacks
    // =========================================================================

    @Override
    public void onUrlChanged(final String url, final String title) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!mEtUrl.hasFocus()) {
                    mEtUrl.setText(mController != null && mController.isHomeUrl(url) ? "acid://home" : url);
                }
                updateNavButtons();
                updateAccountStrip();
                updateStoreDetectBanner();
            }
        });
    }

    @Override
    public void onVisitHistoryUpdated(final String url, final String title, final String containerId) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mDataStore != null) {
                    mDataStore.recordHistory(url, title, mIncognitoMode, containerId);
                }
            }
        });
    }

    @Override
    public void onProgressChanged(final int progress, final boolean isLoading) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mProgressBar != null) {
                    if (isLoading) {
                        mProgressBar.setPivotX(0f);
                        float scale = Math.max(0.06f, Math.min(1.0f, progress / 100f));
                        mProgressBar.setScaleX(scale);
                        mProgressBar.setVisibility(View.VISIBLE);
                    } else {
                        mProgressBar.setScaleX(1.0f);
                        mProgressBar.setVisibility(View.INVISIBLE);
                    }
                }
                mBtnReload.setIcon(isLoading ? AcidIcons.ICON_CLOSE : AcidIcons.ICON_RELOAD);
                updateNavButtons();
            }
        });
    }

    private void syncAgentBanner() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mController == null || mTakeoverBar == null) return;
                boolean agentRunning = mAgentLoop != null && mAgentLoop.isRunning();
                boolean visibilityChanged = mTakeoverBar.render(
                    mController.getControlMode(),
                    agentRunning,
                    mController.isAgentDrivingCurrentTab(),
                    mController.getTakeoverReason(),
                    mIsDarkMode
                );
                if (visibilityChanged && mLockBorderOverlay != null) {
                    mLockBorderOverlay.invalidateOutlineGeometry();
                }
            }
        });
    }

    @Override
    public void onModeChanged(final boolean isDesktopMode, final int controlMode, final boolean somEnabled) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mController == null) return;
                updateTopAgentButton(
                    mAgentLoop != null && mAgentLoop.isRunning(),
                    mAgentLoop != null && mAgentLoop.isPausedForTakeover()
                );
                syncAgentBanner();
                syncChromeLockUi();
                updateMenuSheetCards();
            }
        });
    }

    @Override
    public void onDeepLinkBlocked(final String blockedUri, final int totalBlocked) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!isChromeLockedByAgent() && mBtnShield != null) {
                    mBtnShield.setColor(AcidTheme.COLOR_AMBER);
                }
                AcidFeedback.info(BrowserActivity.this, "已拦截 App 唤端跳转 (共 " + totalBlocked + " 次)");
            }
        });
    }

    @Override
    public void onAppLaunchConfirmRequested(final String url, final String appName, final Intent launchIntent) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (isFinishing()) return;
                String shortUrl = url != null && url.length() > 90 ? url.substring(0, 90) + "..." : (url != null ? url : "");
                new AcidDialog(BrowserActivity.this, mIsDarkMode)
                    .setTitle("允许打开第三方应用？")
                    .setMessage("当前网页请求唤起外部应用「" + appName + "」\n\n目标链接: " + shortUrl)
                    .setPositiveButton("确定", new AcidDialog.OnActionListener() {
                        @Override
                        public boolean onAction(android.app.Dialog dialog) {
                            try {
                                startActivity(launchIntent);
                            } catch (Exception e) {
                                AcidFeedback.warn(BrowserActivity.this, "无法启动应用: " + appName);
                            }
                            return true;
                        }
                    })
                    .setNegativeButton("取消", new AcidDialog.OnActionListener() {
                        @Override
                        public boolean onAction(android.app.Dialog dialog) {
                            if (mController != null) {
                                mController.recordBlockedDeepLink(url);
                            }
                            return true;
                        }
                    })
                    .show();
            }
        });
    }

    @Override
    public void onTabsChanged(final int tabCount, final int activeTabId) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                mIconTabs.setCount(tabCount);
                updateNavButtons();
                updateAccountStrip();
                updateStoreDetectBanner();
                if (mTabsOverview != null && mTabsOverview.isShowing()) {
                    mTabsOverview.renderTabsGrid();
                }
                if (mController != null) {
                    onModeChanged(mController.isDesktopMode(), mController.getControlMode(), mController.isSomEnabled());
                }
            }
        });
    }

    @Override
    public void onDownloadRequested(
        final String url,
        final String fileName,
        final String userAgent,
        final String contentDisposition,
        final String mimeType,
        final long contentLength
    ) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mDownloadConfirmSheet != null) {
                    mDownloadConfirmSheet.prepareConfirm(
                        url, fileName, userAgent, contentDisposition, mimeType, contentLength
                    );
                    mOverlayStack.openRootModal(mDownloadConfirmSheet);
                }
            }
        });
    }

    @Override
    public void onUserscriptInstallRequested(final String url, final String fileName) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mUserscriptSheet != null) {
                    mUserscriptSheet.requestInstallFromUrl(url, fileName);
                }
            }
        });
    }

    @Override
    public void onSettingsReloaded() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                syncFromHotReloadedSettings();
            }
        });
    }

    @Override
    public void onShowCustomView(final View view, final WebChromeClient.CustomViewCallback callback) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (view == null) return;
                mOriginalOrientation = getRequestedOrientation();
                mCustomViewContainer.removeAllViews();
                mCustomViewContainer.addView(view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                ));
                mCustomViewContainer.setVisibility(View.VISIBLE);
                mMainContentLayout.setVisibility(View.INVISIBLE);
                applyFullscreenWindowFlags(true);
                updateAccountStrip();
                view.setKeepScreenOn(true);
            }
        });
    }

    @Override
    public void onHideCustomView() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                mCustomViewContainer.setVisibility(View.GONE);
                mCustomViewContainer.removeAllViews();
                mMainContentLayout.setVisibility(View.VISIBLE);
                setRequestedOrientation(mOriginalOrientation);
                applyFullscreenWindowFlags(mIsFullscreenMode);
                updateAccountStrip();
            }
        });
    }

    /**
     * 网页 <input type="file"> 落到这里：拉起系统文件选择器（SAF），结果在 onActivityResult 交回 controller。
     */
    @Override
    public void onFileChooserRequested(final Intent intent, final int requestCode) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    startActivityForResult(intent, requestCode);
                } catch (Exception e) {
                    Log.w(TAG, "Primary file chooser failed, falling back to ACTION_OPEN_DOCUMENT", e);
                    try {
                        Intent fallback = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        fallback.addCategory(Intent.CATEGORY_OPENABLE);
                        fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        String type = (intent != null && intent.getType() != null && !intent.getType().isEmpty())
                            ? intent.getType() : "*/*";
                        fallback.setType(type);
                        if (intent != null && intent.hasExtra(Intent.EXTRA_MIME_TYPES)) {
                            fallback.putExtra(Intent.EXTRA_MIME_TYPES, intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES));
                        }
                        if (intent != null && intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)) {
                            fallback.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                        }
                        startActivityForResult(fallback, requestCode);
                    } catch (Exception e2) {
                        Log.w(TAG, "No activity can handle the file chooser intent", e2);
                        AcidFeedback.warn(BrowserActivity.this, "没有找到可用的文件选择器");
                        if (mController != null) {
                            mController.onFileChooserResult(requestCode, RESULT_CANCELED, null);
                        }
                    }
                }
            }
        });
    }

    @Override
    public void onActiveContainerChanged(final VeilContainerManager.Container container) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                updateContainerBadge();
                updateAccountStrip();
                updateShieldVisual();
                updateMenuSheetCards();
                if (mVeilContainerSheet != null && mVeilContainerSheet.isShowing()
                    && mVeilContainerSheet.getPageDepth() == 0) {
                    mVeilContainerSheet.renderContent();
                }
                if (mCookieKeepAliveSheet != null && mCookieKeepAliveSheet.isShowing()
                    && mCookieKeepAliveSheet.getPageDepth() == 0) {
                    mCookieKeepAliveSheet.renderContent();
                }
                if (mVeilPrivacyCenterSheet != null && mVeilPrivacyCenterSheet.isShowing()
                    && mVeilPrivacyCenterSheet.getPageDepth() == 0) {
                    mVeilPrivacyCenterSheet.renderContent();
                }
            }
        });
    }

    @Override
    public void onSitePermissionPromptRequested(final BrowserController.SitePermissionPrompt prompt) {
        if (prompt == null) return;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (isFinishing()) {
                    prompt.onDeny.run();
                    return;
                }
                dismissActiveSitePermissionDialogSilently();

                String containerLabel = prompt.containerId;
                if (mController != null && mController.getContainerManager() != null) {
                    VeilContainerManager.Container c = mController.getContainerManager().getContainer(prompt.containerId);
                    if (c != null) containerLabel = AcidLocale.tr(c.label);
                }
                StringBuilder permNames = new StringBuilder();
                for (int i = 0; i < prompt.permTypes.size(); i++) {
                    if (i > 0) permNames.append("、");
                    permNames.append(AcidLocale.tr(VeilPrivacyCenterSheet.labelForPermission(prompt.permTypes.get(i))));
                }
                String msg = prompt.origin + "\n"
                    + AcidLocale.tr("请求使用：") + permNames.toString() + "\n"
                    + AcidLocale.tr("所属容器：") + containerLabel;

                final boolean[] handled = new boolean[]{false};
                LinearLayout choices = new LinearLayout(BrowserActivity.this);
                choices.setOrientation(LinearLayout.VERTICAL);
                choices.setPadding(0, dp(4), 0, 0);

                final android.app.Dialog[] dlgRef = new android.app.Dialog[1];
                int accent = AcidTheme.accent(mIsDarkMode);

                TextView btnOnce = AcidWidgets.secondaryButton(
                    BrowserActivity.this, mIsDarkMode, "仅本次允许", AcidTheme.text(mIsDarkMode),
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            handled[0] = true;
                            if (dlgRef[0] != null) dlgRef[0].dismiss();
                            prompt.onAllowOnce.run();
                        }
                    }
                );
                LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                lp1.bottomMargin = dp(8);
                choices.addView(btnOnce, lp1);

                TextView btnAlways = AcidWidgets.primaryButton(
                    BrowserActivity.this, mIsDarkMode, "始终允许此容器", accent,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            handled[0] = true;
                            if (dlgRef[0] != null) dlgRef[0].dismiss();
                            prompt.onAlwaysAllow.run();
                        }
                    }
                );
                LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                lp2.bottomMargin = dp(8);
                choices.addView(btnAlways, lp2);

                TextView btnDeny = AcidWidgets.secondaryButton(
                    BrowserActivity.this, mIsDarkMode, "拒绝", AcidTheme.COLOR_RED,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            handled[0] = true;
                            if (dlgRef[0] != null) dlgRef[0].dismiss();
                            prompt.onDeny.run();
                        }
                    }
                );
                choices.addView(btnDeny, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ));

                mActiveSitePermissionRequestId = prompt.requestId;
                dlgRef[0] = new AcidDialog(BrowserActivity.this, mIsDarkMode)
                    .setTitle("网站权限请求")
                    .setRawMessage(msg)
                    .setCustomView(choices)
                    .setCancelable(true)
                    .setOnCancelListener(new android.content.DialogInterface.OnCancelListener() {
                        @Override
                        public void onCancel(android.content.DialogInterface dialog) {
                            if (!handled[0]) {
                                handled[0] = true;
                                prompt.onDeny.run();
                            }
                        }
                    })
                    .setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                        @Override
                        public void onDismiss(android.content.DialogInterface dialog) {
                            if (mActiveSitePermissionDialog == dialog) {
                                mActiveSitePermissionDialog = null;
                                mActiveSitePermissionRequestId = null;
                            }
                        }
                    })
                    .show();
                mActiveSitePermissionDialog = dlgRef[0];
            }
        });
    }

    @Override
    public void onSitePermissionPromptCanceled(final String requestId) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (requestId != null && requestId.equals(mActiveSitePermissionRequestId)) {
                    dismissActiveSitePermissionDialogSilently();
                }
            }
        });
    }

    private void dismissActiveSitePermissionDialogSilently() {
        if (mActiveSitePermissionDialog != null) {
            try {
                mActiveSitePermissionDialog.setOnCancelListener(null);
                mActiveSitePermissionDialog.dismiss();
            } catch (Throwable ignored) {}
            mActiveSitePermissionDialog = null;
        }
        mActiveSitePermissionRequestId = null;
    }

    @Override
    public void onRuntimePermissionsRequested(
        final String[] permissions,
        final BrowserController.RuntimePermissionCallback callback
    ) {
        if (callback == null) return;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (Build.VERSION.SDK_INT < 23 || permissions == null || permissions.length == 0) {
                    callback.onResult(true);
                    return;
                }
                if (mPendingRuntimePermissionCallback != null) {
                    try {
                        mPendingRuntimePermissionCallback.onResult(false);
                    } catch (Throwable ignored) {}
                }
                mPendingRuntimePermissionCallback = callback;
                mPendingRuntimePermissions = permissions;
                try {
                    requestPermissions(permissions, REQUEST_CODE_SITE_PERMISSIONS);
                } catch (Throwable t) {
                    mPendingRuntimePermissionCallback = null;
                    mPendingRuntimePermissions = null;
                    callback.onResult(false);
                }
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_CODE_SITE_PERMISSIONS) {
            BrowserController.RuntimePermissionCallback cb = mPendingRuntimePermissionCallback;
            String[] requested = mPendingRuntimePermissions;
            mPendingRuntimePermissionCallback = null;
            mPendingRuntimePermissions = null;
            if (cb == null) return;

            boolean granted = true;
            boolean needMic = false, gotMic = false;
            boolean needCam = false, gotCam = false;
            boolean needLoc = false, gotLoc = false;

            if (requested != null) {
                for (String p : requested) {
                    if (android.Manifest.permission.RECORD_AUDIO.equals(p)) needMic = true;
                    if (android.Manifest.permission.CAMERA.equals(p)) needCam = true;
                    if (android.Manifest.permission.ACCESS_FINE_LOCATION.equals(p)
                        || android.Manifest.permission.ACCESS_COARSE_LOCATION.equals(p)) needLoc = true;
                }
            }
            if (permissions != null && grantResults != null) {
                for (int i = 0; i < permissions.length && i < grantResults.length; i++) {
                    if (grantResults[i] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        String p = permissions[i];
                        if (android.Manifest.permission.RECORD_AUDIO.equals(p)) gotMic = true;
                        if (android.Manifest.permission.CAMERA.equals(p)) gotCam = true;
                        if (android.Manifest.permission.ACCESS_FINE_LOCATION.equals(p)
                            || android.Manifest.permission.ACCESS_COARSE_LOCATION.equals(p)) gotLoc = true;
                    }
                }
            }
            if (needMic && !gotMic) granted = false;
            if (needCam && !gotCam) granted = false;
            if (needLoc && !gotLoc) granted = false;
            if (!needMic && !needCam && !needLoc) {
                granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            }
            if (!granted) {
                AcidFeedback.warn(this, "系统权限未授予，已拒绝本次网站请求");
            }
            cb.onResult(granted);
        } else if (requestCode == REQUEST_CODE_POST_NOTIFICATIONS) {
            boolean granted = grantResults != null && grantResults.length > 0
                && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (granted) {
                if (mHttpServer != null && mHttpServer.isRunning()) {
                    VeilKeepAliveService.syncMcpState(
                        this,
                        true,
                        mHttpServer.getPort(),
                        mHttpServer.isLanBound() ? "0.0.0.0" : "127.0.0.1"
                    );
                }
                if (mMcpRelayClient != null && mMcpRelayClient.isStarted()) {
                    VeilKeepAliveService.syncMcpRelayState(
                        this, true, mMcpRelayClient.isConnected()
                    );
                }
            } else {
                AcidFeedback.info(this, "未授予通知权限，保活通知将不显示（MCP 服务仍正常运行）");
            }
        }
    }

    private HorizontalScrollView buildAccountStrip() {
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        hsv.setFillViewport(false);

        mAccountStripRow = new LinearLayout(this);
        mAccountStripRow.setOrientation(LinearLayout.HORIZONTAL);
        mAccountStripRow.setGravity(Gravity.CENTER_VERTICAL);
        mAccountStripRow.setPadding(dp(6), dp(2), dp(6), dp(2));
        hsv.addView(mAccountStripRow, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));
        return hsv;
    }

    private void toggleAccountStripCollapsed() {
        if (mDataStore == null) return;
        boolean currentlyVisible = mDataStore.isShowAccountStrip() && !mDataStore.isAccountStripCollapsed();
        if (currentlyVisible) {
            mDataStore.setAccountStripCollapsed(true);
            updateAccountStrip();
            AcidFeedback.info(this, "已收起底部容器条，长按地址栏容器角标或标签键可随时展开");
        } else {
            mDataStore.setShowAccountStrip(true);
            mDataStore.setAccountStripCollapsed(false);
            updateAccountStrip();
            AcidFeedback.info(this, "已展开底部容器条");
        }
    }

    private void updateAccountStrip() {
        if (mAccountStripScroll == null || mAccountStripRow == null) return;
        boolean showSetting = mDataStore == null
            || (mDataStore.isShowAccountStrip() && !mDataStore.isAccountStripCollapsed());
        boolean videoFullscreen = mController != null && mController.isCustomViewShowing();
        boolean shouldShow = showSetting && !mIsPwaStandalone && !mIsFullscreenMode && !videoFullscreen;

        if (!shouldShow) {
            mAccountStripScroll.setVisibility(View.GONE);
            if (mAccountStripDivider != null) mAccountStripDivider.setVisibility(View.GONE);
            return;
        }
        mAccountStripScroll.setVisibility(View.VISIBLE);
        if (mAccountStripDivider != null) mAccountStripDivider.setVisibility(View.VISIBLE);

        if (mController == null || mController.getContainerManager() == null) return;
        mAccountStripRow.removeAllViews();

        final boolean dark = mIsDarkMode;

        // Leftmost slim "⌄" collapse button (24dp x 22dp)
        LinearLayout collapseBtn = new LinearLayout(this);
        collapseBtn.setGravity(Gravity.CENTER);
        collapseBtn.setClickable(true);
        collapseBtn.setFocusable(true);
        collapseBtn.setBackground(AcidTheme.interactiveBg(
            this, AcidTheme.subtle(dark), AcidTheme.rowPressed(dark), AcidTheme.border(dark), 11
        ));
        collapseBtn.addView(new AcidIcons.SvgIconView(
            this, AcidIcons.ICON_CHEVRON_DOWN, AcidTheme.muted(dark), 13
        ));
        collapseBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (blockIfChromeLocked()) return;
                if (mDataStore != null) {
                    mDataStore.setAccountStripCollapsed(true);
                }
                updateAccountStrip();
                AcidFeedback.info(BrowserActivity.this, "已收起底部容器条，长按地址栏容器角标或标签键可随时展开");
            }
        });
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(dp(24), dp(22));
        colLp.rightMargin = dp(5);
        mAccountStripRow.addView(collapseBtn, colLp);

        final List<VeilContainerManager.Container> ordered = mController.getVisibleAccountStripContainers();
        final VeilContainerManager.Container active = mController.getActiveContainer();
        final String activeId = active != null ? active.id : VeilContainerManager.DEFAULT_CONTAINER_ID;
        final String currentHost = mController.getCurrentRegistrableHost();
        final boolean hasSite = currentHost != null && !currentHost.isEmpty();
        final java.util.Map<String, Integer> pinnedMap = mController.getValidPinnedTabIdSnapshot();
        final java.util.Map<String, BrowserController.PinnedTabTarget> pinnedTargetMap =
            mController.getPinnedTargetSnapshot();

        for (final VeilContainerManager.Container c : ordered) {
            final boolean isActive = c.id.equals(activeId);
            final boolean hasSameSiteTab = hasSite && mController.hasTabInContainerForHost(c.id, currentHost);
            final String normCid = VeilContainerManager.normalizeContainerId(c.id);
            final boolean hasPinnedTab = pinnedMap.containsKey(normCid) || pinnedTargetMap.containsKey(normCid);
            int cColor;
            try {
                cColor = Color.parseColor(c.color);
            } catch (Throwable ignored) {
                cColor = AcidTheme.accent(dark);
            }

            LinearLayout capsule = new LinearLayout(this);
            capsule.setOrientation(LinearLayout.HORIZONTAL);
            capsule.setGravity(Gravity.CENTER_VERTICAL);
            capsule.setPadding(dp(8), dp(2), dp(8), dp(2));

            int fill;
            int stroke;
            if (isActive) {
                fill = AcidTheme.softTint(cColor, dark ? 44 : 26);
                stroke = cColor;
            } else if (hasSameSiteTab) {
                fill = AcidTheme.softTint(cColor, dark ? 22 : 12);
                stroke = AcidTheme.softTint(cColor, dark ? 140 : 120);
            } else {
                fill = AcidTheme.subtle(dark);
                stroke = AcidTheme.border(dark);
            }
            capsule.setBackground(AcidTheme.interactiveBg(
                this, fill, AcidTheme.rowPressed(dark), stroke, 11
            ));
            capsule.setClickable(true);
            capsule.setFocusable(true);

            View dot = new View(this);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(cColor);
            dot.setBackground(dotBg);
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dp(6), dp(6));
            dLp.rightMargin = dp(4);
            capsule.addView(dot, dLp);

            TextView tv = new TextView(this);
            tv.setText(formatAccountStripCapsuleLabel(
                AcidLocale.tr(c.label), c.hasProxy(), hasPinnedTab, isActive, hasSameSiteTab
            ));
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setMaxWidth(hasPinnedTab ? dp(164) : dp(124));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            tv.setTypeface(isActive ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tv.setTextColor(isActive ? cColor : (hasSameSiteTab ? AcidTheme.text(dark) : AcidTheme.muted(dark)));
            capsule.addView(tv);

            capsule.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (blockIfChromeLocked()) return;
                    handleAccountCapsuleClick(c, currentHost);
                }
            });
            capsule.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    if (blockIfChromeLocked()) return true;
                    showContainerPinnedTabDialog(v, c);
                    return true;
                }
            });

            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)
            );
            cLp.rightMargin = dp(5);
            mAccountStripRow.addView(capsule, cLp);
        }

        // Rightmost "+" quick-create container capsule (compact 24dp x 24dp)
        LinearLayout addBtn = new LinearLayout(this);
        addBtn.setGravity(Gravity.CENTER);
        addBtn.setBackground(AcidTheme.interactiveBg(
            this, AcidTheme.subtle(dark), AcidTheme.rowPressed(dark), AcidTheme.border(dark), 11
        ));
        addBtn.setClickable(true);
        addBtn.setFocusable(true);
        addBtn.addView(new AcidIcons.SvgIconView(
            this, AcidIcons.ICON_PLUS, AcidTheme.text(dark), 12
        ));
        addBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (blockIfChromeLocked()) return;
                handleAccountStripPlusClick();
            }
        });
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(dp(24), dp(24));
        mAccountStripRow.addView(addBtn, addLp);
    }

    private void handleAccountStripPlusClick() {
        if (mController == null || mController.getContainerManager() == null) return;
        BrowserController.TabSession currentTab = mController.getActiveTab();
        final String curUrl = (currentTab != null && mController.isRealWebPageUrl(currentTab.url))
            ? currentTab.url
            : null;
        if (curUrl != null) {
            List<VeilContainerManager.Container> hidden = mController.getHiddenAccountStripContainers();
            if (hidden != null && !hidden.isEmpty()) {
                showPickHiddenContainerOrNewDialog(curUrl, hidden);
                return;
            }
        }
        promptQuickCreateAccountContainer();
    }

    private void showPickHiddenContainerOrNewDialog(
        final String curUrl,
        final List<VeilContainerManager.Container> hiddenContainers
    ) {
        final boolean dark = mIsDarkMode;
        LinearLayout listLayout = new LinearLayout(this);
        listLayout.setOrientation(LinearLayout.VERTICAL);

        final android.app.Dialog[] holder = new android.app.Dialog[1];

        for (int i = 0; i < hiddenContainers.size(); i++) {
            final VeilContainerManager.Container c = hiddenContainers.get(i);
            int cColor;
            try {
                cColor = Color.parseColor(c.color);
            } catch (Throwable ignored) {
                cColor = AcidTheme.accent(dark);
            }

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setBackground(AcidTheme.interactiveBg(
                this, AcidTheme.subtle(dark), AcidTheme.rowPressed(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL
            ));
            row.setClickable(true);
            row.setFocusable(true);

            View dot = new View(this);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(cColor);
            dot.setBackground(dotBg);
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dp(9), dp(9));
            dLp.rightMargin = dp(8);
            row.addView(dot, dLp);

            TextView tv = new TextView(this);
            StringBuilder sb = new StringBuilder(AcidLocale.tr(c.label));
            if (c.hasProxy()) {
                sb.append(" · ").append(c.maskedProxyDisplay());
            }
            tv.setText(sb.toString());
            tv.setTextColor(AcidTheme.text(dark));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView actionTag = AcidWidgets.statusTag(this, dark, AcidLocale.tr("打开"), cColor);
            row.addView(actionTag);

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (holder[0] != null) holder[0].dismiss();
                    mController.openNewTabInContainer(curUrl, c.id, true);
                    updateAccountStrip();
                    AcidFeedback.info(
                        BrowserActivity.this,
                        AcidLocale.tr("已在「") + AcidLocale.tr(c.label) + AcidLocale.tr("」打开")
                    );
                }
            });

            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            rLp.bottomMargin = dp(6);
            listLayout.addView(row, rLp);
        }

        LinearLayout createRow = new LinearLayout(this);
        createRow.setOrientation(LinearLayout.HORIZONTAL);
        createRow.setGravity(Gravity.CENTER);
        createRow.setPadding(dp(12), dp(11), dp(12), dp(11));
        int accent = AcidTheme.accent(dark);
        createRow.setBackground(AcidTheme.interactiveBg(
            this,
            AcidTheme.softTint(accent, dark ? 36 : 22),
            AcidTheme.rowPressed(dark),
            accent,
            AcidTheme.RADIUS_CONTROL
        ));
        createRow.setClickable(true);
        createRow.setFocusable(true);
        TextView tvCreate = new TextView(this);
        tvCreate.setText(AcidLocale.tr("＋ 新建独立隔离容器"));
        tvCreate.setTextColor(accent);
        tvCreate.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        tvCreate.setTypeface(Typeface.DEFAULT_BOLD);
        createRow.addView(tvCreate);
        createRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (holder[0] != null) holder[0].dismiss();
                promptQuickCreateAccountContainer();
            }
        });
        LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        crLp.topMargin = dp(4);
        listLayout.addView(createRow, crLp);

        holder[0] = new AcidDialog(this, dark)
            .setTitle("在容器打开当前网站")
            .setMessage("选择已有容器直接登录此站，或新建独立隔离容器")
            .setCustomView(listLayout)
            .setNegativeButton("取消", null)
            .show();
    }

    private void handleAccountCapsuleClick(VeilContainerManager.Container target, String currentHost) {
        if (mController == null || target == null) return;
        BrowserController.ContainerCapsuleClickPlan plan =
            BrowserController.resolveContainerCapsuleClickPlan(
                mController.getTabs(),
                mController.getActiveTab(),
                target.id,
                currentHost,
                mController.getHomeUrl(),
                mController.getValidPinnedTabIdSnapshot(),
                mController.getPinnedTargetSnapshot()
            );
        switch (plan.action) {
            case ALREADY_ACTIVE:
                AcidFeedback.info(this, AcidLocale.tr("当前已处于「") + AcidLocale.tr(target.label) + AcidLocale.tr("」"));
                break;
            case SWITCH_PINNED_TAB:
                mController.ensureLivePinnedTabBound(target.id, plan.targetTabId);
                mController.switchToTab(plan.targetTabId);
                updateAccountStrip();
                AcidFeedback.info(this, AcidLocale.tr("已切换到 ") + AcidLocale.tr(target.label));
                break;
            case OPEN_PINNED_URL_NEW_TAB:
                mController.openPinnedUrlInContainer(target.id, plan.targetUrl);
                updateAccountStrip();
                AcidFeedback.info(this, AcidLocale.tr("已打开「") + AcidLocale.tr(target.label) + AcidLocale.tr("」指定标签页"));
                break;
            case SWITCH_SAME_SITE_TAB:
            case SWITCH_EXISTING_TAB:
                mController.switchToTab(plan.targetTabId);
                AcidFeedback.info(this, AcidLocale.tr("已切换到 ") + AcidLocale.tr(target.label));
                break;
            case OPEN_CURRENT_PAGE_IN_CONTAINER: {
                BrowserController.TabSession currentTab = mController.getActiveTab();
                String targetUrl = (currentTab != null && mController.isRealWebPageUrl(currentTab.url))
                    ? currentTab.url
                    : mController.getHomeUrl();
                mController.openNewTabInContainer(targetUrl, target.id, true);
                AcidFeedback.info(this, AcidLocale.tr("已在「") + AcidLocale.tr(target.label) + AcidLocale.tr("」打开"));
                break;
            }
            case OPEN_CONTAINER_HOME:
            default:
                mController.openNewTabInContainer(mController.getHomeUrl(), target.id, true);
                AcidFeedback.info(this, AcidLocale.tr("已在「") + AcidLocale.tr(target.label) + AcidLocale.tr("」打开主页"));
                break;
        }
    }

    private void showContainerPinnedTabDialog(final View anchor, final VeilContainerManager.Container target) {
        if (mController == null || target == null) return;
        final boolean dark = mIsDarkMode;
        final int accent = AcidTheme.accent(dark);
        int containerColor;
        try {
            containerColor = Color.parseColor(target.color);
        } catch (Throwable ignored) {
            containerColor = accent;
        }

        final List<BrowserController.TabSession> containerTabs = mController.getTabsInContainer(target.id);
        final Integer pinnedIdObj = mController.getPinnedTabIdForContainer(target.id);
        final int pinnedTabId = pinnedIdObj != null ? pinnedIdObj.intValue() : -1;
        final BrowserController.PinnedTabTarget pinnedTarget = mController.getPinnedTargetForContainer(target.id);
        final boolean hasPersistedTarget = pinnedTarget != null && pinnedTarget.hasValidUrl();
        final boolean hasAnyPin = (pinnedIdObj != null) || hasPersistedTarget;
        final BrowserController.TabSession activeTab = mController.getActiveTab();
        final int activeTabId = activeTab != null ? activeTab.id : -1;

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        final android.app.Dialog[] holder = new android.app.Dialog[1];

        if (pinnedIdObj == null && hasPersistedTarget) {
            LinearLayout pinnedCard = new LinearLayout(this);
            pinnedCard.setOrientation(LinearLayout.HORIZONTAL);
            pinnedCard.setGravity(Gravity.CENTER_VERTICAL);
            pinnedCard.setPadding(dp(12), dp(9), dp(12), dp(9));
            pinnedCard.setBackground(AcidTheme.interactiveBg(
                this,
                AcidTheme.softTint(containerColor, dark ? 38 : 22),
                AcidTheme.rowPressed(dark),
                containerColor,
                AcidTheme.RADIUS_CONTROL
            ));
            pinnedCard.setClickable(true);
            pinnedCard.setFocusable(true);

            LinearLayout cardTextCol = new LinearLayout(this);
            cardTextCol.setOrientation(LinearLayout.VERTICAL);

            TextView cardTitleTv = new TextView(this);
            String targetDisplay = !TextUtils.isEmpty(pinnedTarget.title)
                ? pinnedTarget.title
                : pinnedTarget.url;
            cardTitleTv.setText(AcidLocale.tr("📌 当前已指定：") + targetDisplay);
            cardTitleTv.setTextColor(AcidTheme.text(dark));
            cardTitleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
            cardTitleTv.setTypeface(Typeface.DEFAULT_BOLD);
            cardTitleTv.setSingleLine(true);
            cardTitleTv.setEllipsize(TextUtils.TruncateAt.END);
            cardTextCol.addView(cardTitleTv);

            TextView cardSubTv = new TextView(this);
            cardSubTv.setText(pinnedTarget.url);
            cardSubTv.setTextColor(AcidTheme.muted(dark));
            cardSubTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
            cardSubTv.setSingleLine(true);
            cardSubTv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams csLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            csLp.topMargin = dp(2);
            cardTextCol.addView(cardSubTv, csLp);

            pinnedCard.addView(cardTextCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ));

            TextView openBadge = AcidWidgets.statusTag(
                this, dark, AcidLocale.tr("打开"), containerColor
            );
            LinearLayout.LayoutParams obLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            obLp.leftMargin = dp(8);
            pinnedCard.addView(openBadge, obLp);

            pinnedCard.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (holder[0] != null) holder[0].dismiss();
                    mController.openPinnedUrlInContainer(target.id, pinnedTarget.url);
                    updateAccountStrip();
                    AcidFeedback.ok(
                        BrowserActivity.this,
                        AcidLocale.tr("已打开「") + AcidLocale.tr(target.label) + AcidLocale.tr("」指定标签页")
                    );
                }
            });

            LinearLayout.LayoutParams pcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            pcLp.bottomMargin = dp(8);
            content.addView(pinnedCard, pcLp);
        }

        if (containerTabs.isEmpty() && !hasPersistedTarget) {
            TextView emptyTv = new TextView(this);
            emptyTv.setText(AcidLocale.tr("该容器暂无已打开标签页"));
            emptyTv.setTextColor(AcidTheme.muted(dark));
            emptyTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
            emptyTv.setPadding(dp(4), dp(4), dp(4), dp(10));
            content.addView(emptyTv);
        } else if (!containerTabs.isEmpty()) {
            for (final BrowserController.TabSession tab : containerTabs) {
                final boolean isPinned = tab.id == pinnedTabId;
                final boolean isTabActive = tab.id == activeTabId;

                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(12), dp(9), dp(12), dp(9));
                int rowFill = isPinned
                    ? AcidTheme.softTint(containerColor, dark ? 38 : 22)
                    : AcidTheme.subtle(dark);
                int rowStroke = isPinned
                    ? containerColor
                    : (isTabActive ? AcidTheme.softTint(accent, 140) : AcidTheme.border(dark));
                row.setBackground(AcidTheme.interactiveBg(
                    this, rowFill, AcidTheme.rowPressed(dark), rowStroke, AcidTheme.RADIUS_CONTROL
                ));
                row.setClickable(true);
                row.setFocusable(true);

                LinearLayout textCol = new LinearLayout(this);
                textCol.setOrientation(LinearLayout.VERTICAL);

                TextView titleTv = new TextView(this);
                String titleStr = !TextUtils.isEmpty(tab.title)
                    ? tab.title
                    : (!TextUtils.isEmpty(tab.url) ? tab.url : AcidLocale.tr("新标签页"));
                titleTv.setText(titleStr);
                titleTv.setTextColor(AcidTheme.text(dark));
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
                titleTv.setTypeface(isPinned || isTabActive ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                titleTv.setSingleLine(true);
                titleTv.setEllipsize(TextUtils.TruncateAt.END);
                textCol.addView(titleTv);

                String rawHost = VeilCookieManager.extractRawHost(tab.url);
                String subStr = !rawHost.isEmpty() ? rawHost : (tab.url != null ? tab.url : "");
                if (!subStr.isEmpty()) {
                    TextView subTv = new TextView(this);
                    subTv.setText(subStr);
                    subTv.setTextColor(AcidTheme.muted(dark));
                    subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                    subTv.setSingleLine(true);
                    subTv.setEllipsize(TextUtils.TruncateAt.END);
                    LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    sLp.topMargin = dp(2);
                    textCol.addView(subTv, sLp);
                }

                row.addView(textCol, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ));

                if (isPinned) {
                    TextView pinBadge = AcidWidgets.statusTag(
                        this, dark, AcidLocale.tr("📌 已指定"), containerColor
                    );
                    LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    bLp.leftMargin = dp(8);
                    row.addView(pinBadge, bLp);
                } else if (isTabActive) {
                    TextView activeBadge = AcidWidgets.statusTag(
                        this, dark, AcidLocale.tr("当前"), accent
                    );
                    LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    bLp.leftMargin = dp(8);
                    row.addView(activeBadge, bLp);
                }

                row.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (holder[0] != null) holder[0].dismiss();
                        mController.pinTabForContainer(target.id, tab.id);
                        mController.switchToTab(tab.id);
                        updateAccountStrip();
                        AcidFeedback.ok(
                            BrowserActivity.this,
                            AcidLocale.tr("已指定并切换到 ") + AcidLocale.tr(target.label)
                        );
                    }
                });

                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                rLp.bottomMargin = dp(6);
                content.addView(row, rLp);
            }
        }

        final String targetCid = VeilContainerManager.normalizeContainerId(target.id);
        final boolean canPinCurrent = activeTab != null
            && targetCid.equals(activeTab.containerId)
            && activeTab.id != pinnedTabId;

        if (canPinCurrent) {
            content.addView(buildContainerQuickOptionRow(
                dark,
                AcidLocale.tr("📌 指定当前标签页"),
                containerColor,
                true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (holder[0] != null) holder[0].dismiss();
                        mController.pinTabForContainer(target.id, activeTab.id);
                        updateAccountStrip();
                        AcidFeedback.ok(BrowserActivity.this, AcidLocale.tr("已指定当前标签页"));
                    }
                }
            ));
        }

        if (hasAnyPin) {
            content.addView(buildContainerQuickOptionRow(
                dark,
                AcidLocale.tr("取消指定标签页"),
                AcidTheme.muted(dark),
                false,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (holder[0] != null) holder[0].dismiss();
                        mController.unpinTabForContainer(target.id);
                        updateAccountStrip();
                        AcidFeedback.info(BrowserActivity.this, AcidLocale.tr("已取消指定标签页"));
                    }
                }
            ));
        }

        content.addView(buildContainerQuickOptionRow(
            dark,
            AcidLocale.tr("＋ 在此容器新建标签页"),
            accent,
            false,
            new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (holder[0] != null) holder[0].dismiss();
                    mController.openNewTabInContainer(mController.getHomeUrl(), target.id, true);
                    updateAccountStrip();
                }
            }
        ));

        content.addView(buildContainerQuickOptionRow(
            dark,
            AcidLocale.tr("容器管理与 Cookie / 代理设置…"),
            AcidTheme.text(dark),
            false,
            new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (holder[0] != null) holder[0].dismiss();
                    showAccountCapsuleMenu(anchor, target);
                }
            }
        ));

        holder[0] = new AcidDialog(this, dark)
            .setRawTitle(AcidLocale.tr(target.label) + (target.hasProxy() ? " · " + target.maskedProxyDisplay() : ""))
            .setCustomView(content)
            .setNegativeButton("关闭", null)
            .show();
    }

    private LinearLayout buildContainerQuickOptionRow(
        boolean dark,
        String label,
        int textColor,
        boolean highlighted,
        View.OnClickListener onClick
    ) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        int fill = highlighted ? AcidTheme.softTint(textColor, dark ? 30 : 18) : AcidTheme.subtle(dark);
        int stroke = highlighted ? textColor : AcidTheme.border(dark);
        row.setBackground(AcidTheme.interactiveBg(
            this, fill, AcidTheme.rowPressed(dark), stroke, AcidTheme.RADIUS_CONTROL
        ));
        row.setClickable(true);
        row.setFocusable(true);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(tv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        row.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.topMargin = dp(4);
        return assignLayoutParams(row, lp);
    }

    private static <T extends View> T assignLayoutParams(T view, ViewGroup.LayoutParams lp) {
        view.setLayoutParams(lp);
        return view;
    }

    private void showAccountCapsuleMenu(View anchor, final VeilContainerManager.Container target) {
        if (target == null) return;
        List<AcidContextMenu.ActionItem> items = new java.util.ArrayList<AcidContextMenu.ActionItem>();
        VeilContainerManager.Container active = mController != null ? mController.getActiveContainer() : null;
        BrowserController.TabSession currentTab = mController != null ? mController.getActiveTab() : null;
        final String curUrl = (currentTab != null && mController.isRealWebPageUrl(currentTab.url))
            ? currentTab.url
            : null;
        if (curUrl != null && (active == null || !active.id.equals(target.id))) {
            items.add(new AcidContextMenu.ActionItem(
                AcidIcons.ICON_TABS,
                "在此容器打开当前网页",
                new Runnable() {
                    @Override
                    public void run() {
                        mController.openNewTabInContainer(curUrl, target.id, true);
                        AcidFeedback.info(BrowserActivity.this, AcidLocale.tr("已在「") + AcidLocale.tr(target.label) + AcidLocale.tr("」打开"));
                    }
                }
            ));
        }
        items.add(new AcidContextMenu.ActionItem(
            AcidIcons.ICON_COOKIE,
            "Cookie 提取与登录态",
            new Runnable() {
                @Override
                public void run() {
                    openCookieKeepAliveSheet(VeilCookieKeepAliveSheet.TAB_COOKIE, target.id);
                }
            }
        ));
        items.add(new AcidContextMenu.ActionItem(
            AcidIcons.ICON_HEARTBEAT,
            "登录态定时保活",
            new Runnable() {
                @Override
                public void run() {
                    openCookieKeepAliveSheet(VeilCookieKeepAliveSheet.TAB_KEEPALIVE, target.id);
                }
            }
        ));
        items.add(new AcidContextMenu.ActionItem(
            AcidIcons.ICON_PRIVACY,
            "隐私与权限",
            new Runnable() {
                @Override
                public void run() {
                    openPrivacyCenterSheet(target.id, curUrl, VeilPrivacyCenterSheet.TAB_CURRENT_SITE);
                }
            }
        ));
        if (curUrl != null) {
            final String regHost = VeilCookieManager.extractRegistrableHost(curUrl);
            final String displayHost = !regHost.isEmpty() ? regHost : VeilCookieManager.extractRawHost(curUrl);
            if (!displayHost.isEmpty()) {
                final boolean isNonActive = (active == null || !active.id.equals(target.id));
                items.add(new AcidContextMenu.ActionItem(
                    AcidIcons.ICON_TRASH,
                    isNonActive ? "清除本网站数据并移出" : "清除本网站数据",
                    true,
                    new Runnable() {
                        @Override
                        public void run() {
                            confirmClearCapsuleSiteData(target, curUrl, displayHost, isNonActive);
                        }
                    }
                ));
            }
        }
        if (!target.isDefault()) {
            items.add(new AcidContextMenu.ActionItem(
                AcidIcons.ICON_EDIT,
                "编辑容器 / 代理 / 指纹",
                new Runnable() {
                    @Override
                    public void run() {
                        if (mVeilContainerSheet != null) {
                            mVeilContainerSheet.openEditorForContainer(target.id);
                            mOverlayStack.openRootModal(mVeilContainerSheet);
                        }
                    }
                }
            ));
        }
        items.add(new AcidContextMenu.ActionItem(
            AcidIcons.ICON_CONTAINER,
            "多容器管理",
            new Runnable() {
                @Override
                public void run() {
                    if (mVeilContainerSheet != null) {
                        mVeilContainerSheet.renderContent();
                        mOverlayStack.openRootModal(mVeilContainerSheet);
                    }
                }
            }
        ));
        AcidContextMenu.showForAnchor(this, anchor, mIsDarkMode, AcidLocale.tr(target.label), items);
    }

    private void promptQuickCreateAccountContainer() {
        if (mController == null || mController.getContainerManager() == null) return;
        final VeilContainerManager mgr = mController.getContainerManager();
        final List<VeilContainerManager.Container> existing = mgr.listContainers();
        int nextNum = existing.size();
        final String suggestedName = AcidLocale.tr("账号 ") + nextNum;
        final String nextColor = VeilContainerManager.nextColorHex(existing.size());

        final EditText input = AcidWidgets.inputField(
            this, mIsDarkMode, suggestedName, "输入新账号容器名称", true
        );
        new AcidDialog(this, mIsDarkMode)
            .setTitle("新建账号容器")
            .setMessage("将自动分配独立指纹与隔离 Cookie，并立即在此容器打开当前网页。")
            .setCustomView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建并打开", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(android.app.Dialog dialog) {
                    String name = input.getText() != null ? input.getText().toString().trim() : "";
                    if (name.isEmpty()) name = suggestedName;
                    VeilContainerEnv.Profile randomFp = VeilContainerEnv.randomize(VeilContainerEnv.createAuto());
                    VeilContainerManager.Container created = mgr.createContainerWithProfileAndColor(
                        name, nextColor, randomFp, "", true
                    );
                    if (created != null) {
                        BrowserController.TabSession currentTab = mController.getActiveTab();
                        String url = (currentTab != null && currentTab.url != null
                            && !mController.isHomeUrl(currentTab.url)
                            && !VeilCookieManager.extractRawHost(currentTab.url).isEmpty())
                            ? currentTab.url
                            : mController.getHomeUrl();
                        mController.openNewTabInContainer(url, created.id, true);
                        updateAccountStrip();
                        AcidFeedback.ok(BrowserActivity.this, AcidLocale.tr("已创建并切换到「") + created.label + "」");
                    }
                    return true;
                }
            })
            .show();
    }

    private void openCookieKeepAliveSheet(int tabIndex, String containerId) {
        if (mCookieKeepAliveSheet == null) return;
        mCookieKeepAliveSheet.prepare(tabIndex, containerId);
        mOverlayStack.openRootModal(mCookieKeepAliveSheet);
    }

    private void openPrivacyCenterSheet(String containerId, String currentUrl, int tabIndex) {
        if (mVeilPrivacyCenterSheet == null) return;
        if (containerId == null || containerId.trim().isEmpty()) {
            mVeilPrivacyCenterSheet.prepareDefault();
            if (tabIndex != VeilPrivacyCenterSheet.TAB_CURRENT_SITE) {
                BrowserController.TabSession cur = mController != null ? mController.getActiveTab() : null;
                mVeilPrivacyCenterSheet.prepareForSite(
                    cur != null ? cur.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID,
                    cur != null ? cur.url : "",
                    tabIndex
                );
            }
        } else {
            mVeilPrivacyCenterSheet.prepareForSite(containerId, currentUrl, tabIndex);
        }
        mOverlayStack.openRootModal(mVeilPrivacyCenterSheet);
    }

    private void confirmClearCapsuleSiteData(
        final VeilContainerManager.Container target,
        final String url,
        final String host,
        final boolean removeFromStrip
    ) {
        if (mController == null || target == null) return;
        final int kaCount = mController.countKeepAliveRulesForHost(target.id, host);
        final Runnable executeClear = new Runnable() {
            @Override
            public void run() {
                int cleared = mController.clearSiteDataForContainerHost(target.id, url, host, false);
                updateAccountStrip();
                AcidFeedback.ok(
                    BrowserActivity.this,
                    AcidLocale.tr("已清除「") + host + AcidLocale.tr("」数据 (") + cleared + AcidLocale.tr(" 条 Cookie)")
                );
            }
        };
        if (kaCount > 0) {
            new AcidDialog(this, mIsDarkMode)
                .setTitle(removeFromStrip ? "清除本网站数据并移出" : "清除本网站数据")
                .setRawMessage(
                    AcidLocale.tr("将清除「") + host + AcidLocale.tr("」在容器「") + AcidLocale.tr(target.label)
                        + AcidLocale.tr("」的 Cookie 与本地存储。\n\n检测到 ") + kaCount
                        + AcidLocale.tr(" 条同域名保活规则，是否一并移除？")
                )
                .setNeutralButton("保留保活规则", false, new AcidDialog.OnActionListener() {
                    @Override
                    public boolean onAction(android.app.Dialog dialog) {
                        executeClear.run();
                        return true;
                    }
                })
                .setNegativeButton("取消", null)
                .setDangerButton("一并移除", new AcidDialog.OnActionListener() {
                    @Override
                    public boolean onAction(android.app.Dialog dialog) {
                        int cleared = mController.clearSiteDataForContainerHost(target.id, url, host, true);
                        updateAccountStrip();
                        AcidFeedback.ok(
                            BrowserActivity.this,
                            AcidLocale.tr("已清除数据与保活规则 (") + cleared + AcidLocale.tr(" 条 Cookie)")
                        );
                        return true;
                    }
                })
                .show();
        } else {
            executeClear.run();
        }
    }

    private void updateContainerBadge() {
        if (mContainerBadge == null) return;
        VeilContainerManager.Container active = mController != null ? mController.getActiveContainer() : null;
        if (active == null || active.isDefault()) {
            mContainerBadge.setVisibility(View.GONE);
            return;
        }
        int color;
        try {
            color = Color.parseColor(active.color);
        } catch (Throwable ignored) {
            color = AcidTheme.accent(mIsDarkMode);
        }
        VeilProxyManager proxyMgr = mController.getProxyManager();
        String proxySuffix = "";
        if (proxyMgr != null && proxyMgr.isSwitching()) {
            proxySuffix = " · …";
        } else if (active.hasProxy()) {
            proxySuffix = " · P";
        }
        mContainerBadge.setText("● " + AcidLocale.tr(active.label) + proxySuffix);
        mContainerBadge.setTextColor(color);
        mContainerBadge.setBackground(AcidTheme.interactiveBg(
            this,
            AcidTheme.softTint(color, mIsDarkMode ? 36 : 24),
            AcidTheme.rowPressed(mIsDarkMode),
            AcidTheme.softTint(color, 130),
            AcidTheme.RADIUS_PILL
        ));
        mContainerBadge.setVisibility(View.VISIBLE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (mController != null && requestCode == BrowserController.REQUEST_CODE_FILE_CHOOSER) {
            mController.onFileChooserResult(requestCode, resultCode, data);
            return;
        }
        if (mAgentFloatingView != null && requestCode == REQUEST_CODE_AGENT_ATTACH) {
            mAgentFloatingView.handleAttachmentPickerResult(resultCode, data);
            return;
        }
        if (requestCode == REQUEST_CODE_IMPORT_BOOKMARKS) {
            handleBookmarkImportResult(resultCode, data);
            return;
        }
        if (requestCode == REQUEST_CODE_IMPORT_BACKUP_ZIP) {
            handleBackupZipImportResult(resultCode, data);
            return;
        }
        if (requestCode == REQUEST_CODE_IMPORT_EXTENSION) {
            handleLocalExtensionImportResult(resultCode, data);
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void requestLocalExtensionImportPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQUEST_CODE_IMPORT_EXTENSION);
        } catch (Throwable t) {
            AcidFeedback.error(this, "无法打开文件选择器");
        }
    }

    private void handleLocalExtensionImportResult(int resultCode, Intent data) {
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        final Uri uri = data.getData();
        String hint = uri.getLastPathSegment();
        String lowerHint = hint != null ? hint.toLowerCase(java.util.Locale.ROOT) : "";
        String mime = null;
        try {
            mime = getContentResolver().getType(uri);
        } catch (Throwable ignored) {}
        boolean isXpi = lowerHint.endsWith(".xpi")
            || "application/x-xpinstall".equalsIgnoreCase(mime);
        if (isXpi && mController != null && mController.getGeckoExtensionManager() != null) {
            mController.getGeckoExtensionManager().installFromContentUri(uri, new Runnable() {
                @Override
                public void run() {
                    if (mExtensionsHubSheet != null && mExtensionsHubSheet.isShowing()) {
                        mExtensionsHubSheet.renderContent();
                    }
                }
            });
            return;
        }
        if (mExtensionsHubSheet != null) {
            mExtensionsHubSheet.startLocalArchiveUriInstall(hint != null ? hint : "extension.crx", uri);
        }
    }

    private LinearLayout buildFindInPageBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(10), dp(6), dp(8), dp(6));

        mFindInPageInput = new EditText(this);
        mFindInPageInput.setHint(AcidLocale.isEn() ? "Find in page..." : "在当前网页中查找...");
        mFindInPageInput.setSingleLine(true);
        mFindInPageInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        mFindInPageInput.setPadding(dp(10), dp(6), dp(10), dp(6));
        mFindInPageInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (mController != null) mController.findAllInActivePage(s != null ? s.toString() : "");
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });
        bar.addView(mFindInPageInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        AcidIcons.SvgIconView btnPrev = new AcidIcons.SvgIconView(this, AcidIcons.ICON_CHEVRON_UP, AcidTheme.icon(mIsDarkMode), 18);
        btnPrev.setPadding(dp(8), dp(8), dp(8), dp(8));
        btnPrev.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (mController != null) mController.findNextInActivePage(false); }
        });
        bar.addView(btnPrev);

        AcidIcons.SvgIconView btnNext = new AcidIcons.SvgIconView(this, AcidIcons.ICON_CHEVRON_DOWN, AcidTheme.icon(mIsDarkMode), 18);
        btnNext.setPadding(dp(8), dp(8), dp(8), dp(8));
        btnNext.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (mController != null) mController.findNextInActivePage(true); }
        });
        bar.addView(btnNext);

        AcidIcons.SvgIconView btnClose = new AcidIcons.SvgIconView(this, AcidIcons.ICON_CLOSE, AcidTheme.icon(mIsDarkMode), 18);
        btnClose.setPadding(dp(8), dp(8), dp(8), dp(8));
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { hideFindInPageBar(); }
        });
        bar.addView(btnClose);
        return bar;
    }

    private void styleFindInPageBar() {
        if (mFindInPageBar == null) return;
        mFindInPageBar.setBackgroundColor(AcidTheme.bar(mIsDarkMode));
        if (mFindInPageInput != null) {
            mFindInPageInput.setTextColor(AcidTheme.text(mIsDarkMode));
            mFindInPageInput.setHintTextColor(AcidTheme.muted(mIsDarkMode));
            mFindInPageInput.setBackground(AcidTheme.pillBg(
                this, AcidTheme.menuItemBg(mIsDarkMode), AcidTheme.border(mIsDarkMode), AcidTheme.RADIUS_CONTROL
            ));
        }
    }

    private void showFindInPageBar() {
        if (mFindInPageBar == null) return;
        styleFindInPageBar();
        mFindInPageBar.setVisibility(View.VISIBLE);
        if (mFindInPageInput != null) {
            mFindInPageInput.requestFocus();
            android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(mFindInPageInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        }
    }

    private void hideFindInPageBar() {
        if (mFindInPageBar != null) mFindInPageBar.setVisibility(View.GONE);
        if (mFindInPageInput != null) mFindInPageInput.setText("");
        if (mController != null) mController.clearFindInActivePage();
    }

    private LinearLayout buildStoreDetectBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(7), dp(8), dp(7));

        mStoreDetectLabel = new TextView(this);
        mStoreDetectLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        mStoreDetectLabel.setTypeface(Typeface.DEFAULT_BOLD);
        mStoreDetectLabel.setSingleLine(true);
        mStoreDetectLabel.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(mStoreDetectLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mStoreDetectActionBtn = new TextView(this);
        mStoreDetectActionBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        mStoreDetectActionBtn.setTypeface(Typeface.DEFAULT_BOLD);
        mStoreDetectActionBtn.setTextColor(Color.WHITE);
        mStoreDetectActionBtn.setPadding(dp(11), dp(5), dp(11), dp(5));
        mStoreDetectActionBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if ("amo".equals(mDetectedStoreType) && mDetectedStoreExtId != null
                    && mController != null && mController.getGeckoExtensionManager() != null) {
                    mController.getGeckoExtensionManager().installFromUrl(
                        VeilGeckoUrlUtils.buildAmoLatestXpiUrl(mDetectedStoreExtId),
                        mDetectedStoreExtId,
                        true,
                        null
                    );
                    return;
                }
                if (mExtensionsHubSheet != null && mDetectedStoreType != null && mDetectedStoreExtId != null) {
                    mExtensionsHubSheet.startStoreInstall(mDetectedStoreType, mDetectedStoreExtId);
                }
            }
        });
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        aLp.leftMargin = dp(8);
        bar.addView(mStoreDetectActionBtn, aLp);

        AcidIcons.SvgIconView btnDismiss = new AcidIcons.SvgIconView(this, AcidIcons.ICON_CLOSE, AcidTheme.muted(mIsDarkMode), 16);
        btnDismiss.setPadding(dp(8), dp(6), dp(6), dp(6));
        btnDismiss.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                mDismissedStoreExtId = mDetectedStoreExtId;
                if (mStoreDetectBar != null) mStoreDetectBar.setVisibility(View.GONE);
            }
        });
        bar.addView(btnDismiss);
        return bar;
    }

    private void styleStoreDetectBar() {
        if (mStoreDetectBar == null) return;
        int accent = AcidTheme.accent(mIsDarkMode);
        mStoreDetectBar.setBackgroundColor(AcidTheme.softTint(accent, mIsDarkMode ? 38 : 22));
        if (mStoreDetectLabel != null) mStoreDetectLabel.setTextColor(AcidTheme.text(mIsDarkMode));
        if (mStoreDetectActionBtn != null) {
            mStoreDetectActionBtn.setBackground(AcidTheme.pillBg(this, accent, 0, AcidTheme.RADIUS_PILL));
        }
    }

    private void updateStoreDetectBanner() {
        if (mStoreDetectBar == null || mController == null) return;
        if (mIsFullscreenMode || mIsPwaStandalone || isChromeLockedByAgent()) {
            mStoreDetectBar.setVisibility(View.GONE);
            return;
        }
        BrowserController.TabSession tab = mController.getActiveTab();
        String url = tab != null ? tab.url : "";
        boolean en = AcidLocale.isEn();

        String amoSlug = VeilGeckoUrlUtils.extractAmoSlug(url);
        if (amoSlug != null && !amoSlug.equals(mDismissedStoreExtId)) {
            mDetectedStoreType = "amo";
            mDetectedStoreExtId = amoSlug;
            VeilGeckoExtensionManager gm = mController.getGeckoExtensionManager();
            boolean installed = gm != null && gm.isSlugInstalled(amoSlug);
            if (installed) {
                mStoreDetectLabel.setText(en
                    ? "🧩 Firefox Add-on already installed"
                    : "🧩 检测到 Firefox 扩展（已安装，可重新安装更新）");
                mStoreDetectActionBtn.setText(en ? "Reinstall" : "更新安装");
            } else {
                mStoreDetectLabel.setText(en
                    ? "🧩 Firefox Add-on detected · One-tap install"
                    : "🧩 检测到 Firefox 扩展 · 一键安装到 Veil Gecko");
                mStoreDetectActionBtn.setText(en ? "Install" : "安装");
            }
            styleStoreDetectBar();
            mStoreDetectBar.setVisibility(View.VISIBLE);
            return;
        }

        VeilExtensionManager.ParsedStoreRef ref = VeilExtensionManager.parseStoreInput(url);
        if (ref == null || ref.extensionId.equals(mDismissedStoreExtId)) {
            mDetectedStoreType = null;
            mDetectedStoreExtId = null;
            mStoreDetectBar.setVisibility(View.GONE);
            return;
        }
        mDetectedStoreType = ref.store;
        mDetectedStoreExtId = ref.extensionId;
        boolean installed = mController.getExtensionManager() != null
            && mController.getExtensionManager().getExtension(ref.extensionId) != null;
        String storeName = VeilExtensionManager.STORE_EDGE.equals(ref.store) ? "Edge" : "Chrome";
        if (installed) {
            mStoreDetectLabel.setText(en
                ? ("🧩 " + storeName + " extension already installed")
                : ("🧩 检测到 " + storeName + " 扩展（已安装，可重新安装更新）"));
            mStoreDetectActionBtn.setText(en ? "Reinstall" : "更新安装");
        } else {
            mStoreDetectLabel.setText(en
                ? ("🧩 " + storeName + " extension detected · One-tap install")
                : ("🧩 检测到 " + storeName + " 扩展 · 一键安装到 Veil"));
            mStoreDetectActionBtn.setText(en ? "Install" : "安装");
        }
        styleStoreDetectBar();
        mStoreDetectBar.setVisibility(View.VISIBLE);
    }

    private BrowserBackupManager.WorkspaceTarget createBackupWorkspaceTarget() {
        return BrowserBackupManager.WorkspaceTarget.from(this, mController, mDataStore);
    }

    private void handleBackupZipImportResult(int resultCode, Intent data) {
        BrowserBackupManager.handleZipImportResult(
            this,
            createBackupWorkspaceTarget(),
            WebDavClient.loadSyncSelection(this),
            mPendingZipRestoreOverwrite,
            resultCode,
            data,
            new Runnable() {
                @Override
                public void run() {
                    applyFullBackupRestoreUiRefresh();
                }
            },
            new BrowserBackupManager.BackupResultCallback() {
                @Override
                public void onResult(boolean ok, BrowserBackupManager.SyncSummary summary, String message) {
                    if (ok) {
                        AcidFeedback.ok(BrowserActivity.this, message);
                    } else {
                        AcidFeedback.error(BrowserActivity.this, message);
                    }
                }
            }
        );
    }

    private void applyFullBackupRestoreUiRefresh() {
        boolean allSheetsRefreshed = syncFromHotReloadedSettings();
        if (!allSheetsRefreshed) {
            AcidBottomSheetView[] moduleSheets = new AcidBottomSheetView[]{
                mBookmarksHistorySheet, mUserscriptSheet, mSkillSheet, mAdBlockSheet
            };
            for (AcidBottomSheetView s : moduleSheets) {
                if (s == null) continue;
                if (s.isShowing()) {
                    s.refreshActivePage();
                } else {
                    s.markNeedsRenderOnShow();
                }
            }
        }
        if (mController != null) {
            mController.reloadLocalHomeTabs();
        }
    }

    private void requestBookmarkImportPicker() {
        BookmarkTransferHelper.startImportPicker(this, REQUEST_CODE_IMPORT_BOOKMARKS);
    }

    private void handleBookmarkImportResult(int resultCode, Intent data) {
        BookmarkTransferHelper.handleImportResult(this, mDataStore, resultCode, data, new Runnable() {
            @Override
            public void run() {
                if (mBookmarksHistorySheet != null) {
                    if (mBookmarksHistorySheet.isShowing()) {
                        mBookmarksHistorySheet.refreshActivePage();
                    } else {
                        mBookmarksHistorySheet.markNeedsRenderOnShow();
                    }
                }
            }
        });
    }

    private void exportBookmarksToHtml() {
        BookmarkTransferHelper.exportAndPromptShare(this, mDataStore, mController, mIsDarkMode);
    }

    @Override
    public void onBackPressed() {
        if (mController != null && mController.isCustomViewShowing()) {
            mController.hideCustomView();
            return;
        }
        if (mOverlayStack.handleBackPressed()) {
            return;
        }
        if (mPwaMenuExpanded) {
            setPwaMenuExpanded(false);
            return;
        }
        if (mIsPwaStandalone && mPwaPillTemporarilyHidden) {
            mPwaPillTemporarilyHidden = false;
            if (mPwaMiniPill != null) {
                mPwaMiniPill.animate().cancel();
                mPwaMiniPill.setVisibility(View.VISIBLE);
                mPwaMiniPill.setAlpha(PWA_ALPHA_ACTIVE);
                applyPwaPillPositionImmediate();
                mPwaMiniPill.bringToFront();
            }
            schedulePwaPillDim();
            AcidFeedback.info(this, "已重新显示悬浮球");
            return;
        }
        if (mIsPwaStandalone) {
            if (mController != null) {
                BrowserController.BackNavigationResult result = mController.handleActiveTabBackNavigation();
                if (result == BrowserController.BackNavigationResult.HANDLED) {
                    return;
                }
            }
            setPwaStandaloneMode(false, null, null, null);
            super.onBackPressed();
            return;
        }
        if (mIsFullscreenMode) {
            setFullscreenMode(false);
            return;
        }
        if (blockIfChromeLocked()) {
            return;
        }
        if (mController != null) {
            BrowserController.BackNavigationResult result = mController.handleActiveTabBackNavigation();
            if (result == BrowserController.BackNavigationResult.HANDLED) {
                return;
            }
            if (result == BrowserController.BackNavigationResult.SWITCHED_AWAY_FROM_AGENT_TAB) {
                AcidFeedback.info(this, "Agent 仍在后台继续操作原标签页");
                return;
            }
        }
        super.onBackPressed();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (mController != null) {
            mController.onStart();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        AcidFeedback.registerHost(mInAppToastHost);
        if (mController != null) {
            mController.onResume();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && (mIsFullscreenMode || (mController != null && mController.isCustomViewShowing()))) {
            applyFullscreenWindowFlags(true);
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (AcidLocale.onSystemConfigurationChanged(this, newConfig, mDataStore)) {
            applyLanguageHotSwitch();
        }
        if (mIsFullscreenMode) {
            applyFullscreenWindowFlags(true);
        }
        if (mAgentFloatingView != null && mAgentFloatingView.isShowing()) {
            mAgentFloatingView.post(new Runnable() {
                @Override
                public void run() {
                    mAgentFloatingView.requestLayout();
                }
            });
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        hideInAppToastImmediately();
        AcidFeedback.unregisterHost(mInAppToastHost);
        if (mController != null) {
            mController.onPause();
        }
        if (mController != null && mController.getUserscriptManager() != null) {
            try {
                mController.getUserscriptManager().getStorage().flushSync();
            } catch (Exception ignored) {}
        }
        // Unconditional: the throttled page-load flush may have skipped recent cookies, and
        // this is the last reliable point before the process can be killed in the background.
        if (mController != null) {
            mController.flushCookiesNow();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (mController != null) {
            mController.onStop();
            mController.flushTabSessionNow();
            mController.flushCookiesNow();
        }
    }

    @Override
    protected void onDestroy() {
        cancelPwaPillIdleDim();
        mPwaIdleHandler.removeCallbacksAndMessages(null);
        dismissActiveSitePermissionDialogSilently();
        mPendingRuntimePermissionCallback = null;
        mPendingRuntimePermissions = null;
        hideInAppToastImmediately();
        AcidFeedback.unregisterHost(mInAppToastHost);
        if (mController != null && mController.getUserscriptManager() != null) {
            try {
                mController.getUserscriptManager().getStorage().flushSync();
            } catch (Exception ignored) {}
        }
        if (mController != null) {
            mController.flushCookiesNow();
        }
        if (isFinishing() && mDataStore != null && mDataStore.isClearOnExit()) {
            if (mController != null) {
                mController.suppressTabSessionPersistence();
            }
            mDataStore.clearBrowsingData(mController, true, true, false, true, false);
            mDataStore.clearTabSession();
        }
        VeilKeepAliveService.setMcpStopHandler(null);
        if (mMcpStopReceiver != null) {
            try {
                unregisterReceiver(mMcpStopReceiver);
            } catch (Exception e) {
                Log.w(TAG, "MCP stop receiver was not registered at teardown", e);
            }
            mMcpStopReceiver = null;
        }
        if (mDownloadReceiver != null) {
            try {
                unregisterReceiver(mDownloadReceiver);
            } catch (Exception e) {
                Log.w(TAG, "Download receiver was not registered at teardown", e);
            }
        }
        if (mAgentLoop != null) {
            mAgentLoop.stopLoop();
        }
        if (mMcpRelayClient != null) {
            mMcpRelayClient.shutdown();
        }
        if (mHttpServer != null) {
            mHttpServer.stop();
        }
        if (mMcpSheet != null) {
            mMcpSheet.detach();
        }
        if (mWindowPixelCopyCapturer != null) {
            mWindowPixelCopyCapturer.shutdown();
            mWindowPixelCopyCapturer = null;
        }
        if (mController != null) {
            mController.setWindowPixelCopyCapturer(null);
            mController.destroy();
        }
        if (mCookieKeepAliveSheet != null) {
            mCookieKeepAliveSheet.detach();
        }
        if (mProxySubSheet != null) {
            mProxySubSheet.detach();
        }
        if (mDataStore != null) {
            mDataStore.setOnSettingsChangedListener(null);
            mDataStore.setOnBookmarksChangedListener(null);
            mDataStore.setOnHistoryChangedListener(null);
            mDataStore.setCallbackDispatcher(null);
            mDataStore.stopWatchingSettingsFile();
        }
        AdBlockManager.getInstance(this).flushBlockedCount();
        super.onDestroy();
    }
}
