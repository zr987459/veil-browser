package com.ziro.veil.gecko;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebExtensionController;

/**
 * Manages GeckoView WebExtensionController: install (AMO/URL/local .xpi),
 * PromptDelegate, ActionDelegate (popup sheet), TabDelegate, enable/disable, uninstall.
 */
public class VeilGeckoExtensionManager {
  private static final String TAG = "VeilGeckoExtMgr";

  public interface Listener {
    void onExtensionsChanged();
  }

  public interface TabOpener {
    @Nullable
    GeckoSession openExtensionTab(@Nullable String url, @Nullable String cookieStoreId, boolean active);
  }

  public static class FeaturedAddon {
    public final String slug;
    public final String title;
    public final String description;
    public final String badge;

    public FeaturedAddon(String slug, String title, String description, String badge) {
      this.slug = slug;
      this.title = title;
      this.description = description;
      this.badge = badge;
    }

    public String getXpiUrl() {
      return VeilGeckoUrlUtils.buildAmoLatestXpiUrl(slug);
    }
  }

  public static final List<FeaturedAddon> FEATURED_ADDONS =
      Collections.unmodifiableList(
          new ArrayList<FeaturedAddon>() {
            {
              add(
                  new FeaturedAddon(
                      "immersive-translate",
                      "沉浸式翻译",
                      "双语对照网页翻译、PDF/字幕翻译",
                      "译"));
              add(
                  new FeaturedAddon(
                      "ublock-origin",
                      "uBlock Origin",
                      "高效拦截广告、弹窗与追踪器",
                      "盾"));
              add(
                  new FeaturedAddon(
                      "tampermonkey",
                      "Tampermonkey",
                      "运行油猴用户脚本（GreasyFork）",
                      "油"));
              add(
                  new FeaturedAddon(
                      "darkreader",
                      "Dark Reader",
                      "全网页智能深色护眼模式",
                      "暗"));
              add(
                  new FeaturedAddon(
                      "cookie-editor",
                      "Cookie-Editor",
                      "查看、编辑、导入导出当前容器 Cookie",
                      "饼"));
            }
          });

  public interface ContextIdProvider {
    @Nullable String getActiveContextId();
    default boolean isIncognitoMode() { return false; }
  }

  public interface DarkModeProvider {
    boolean isDarkMode();
  }

  private final Activity activity;
  private final GeckoRuntime runtime;
  private final WebExtensionController controller;
  private final TabOpener tabOpener;
  private final List<Listener> listeners = new CopyOnWriteArrayList<>();

  private final List<WebExtension> userExtensions = new ArrayList<>();
  private final Map<String, WebExtension.Action> defaultActions = new HashMap<>();
  private int autoApproveCount = 0;
  private Dialog activePopupDialog;
  @Nullable private ContextIdProvider contextIdProvider;
  @Nullable private DarkModeProvider darkModeProvider;
  @Nullable private VeilGeckoPromptHelper promptHelper;

  public VeilGeckoExtensionManager(
      @NonNull Activity activity,
      @NonNull GeckoRuntime runtime,
      @NonNull TabOpener tabOpener) {
    this.activity = activity;
    this.runtime = runtime;
    this.controller = runtime.getWebExtensionController();
    this.tabOpener = tabOpener;
    setupPromptDelegate();
    refreshExtensions();
  }

  public void setContextIdProvider(@Nullable ContextIdProvider provider) {
    this.contextIdProvider = provider;
  }

  public void setDarkModeProvider(@Nullable DarkModeProvider provider) {
    this.darkModeProvider = provider;
  }

  public void setPromptHelper(@Nullable VeilGeckoPromptHelper helper) {
    this.promptHelper = helper;
  }

  public int getAutoApproveCount() {
    return autoApproveCount;
  }

  public void destroy() {
    if (activePopupDialog != null) {
      try {
        if (activePopupDialog.isShowing()) {
          activePopupDialog.dismiss();
        }
      } catch (Throwable ignored) {}
      activePopupDialog = null;
    }
    listeners.clear();
    defaultActions.clear();
    userExtensions.clear();
  }

  public void addListener(@NonNull Listener listener) {
    if (!listeners.contains(listener)) {
      listeners.add(listener);
    }
  }

  public void removeListener(@NonNull Listener listener) {
    listeners.remove(listener);
  }

  private void notifyListeners() {
    for (Listener l : listeners) {
      l.onExtensionsChanged();
    }
  }

  public List<WebExtension> getUserExtensions() {
    return Collections.unmodifiableList(new ArrayList<>(userExtensions));
  }

  public int getEnabledCount() {
    int count = 0;
    for (WebExtension ext : userExtensions) {
      if (ext.metaData.enabled) count++;
    }
    return count;
  }

  @Nullable
  public WebExtension.Action getDefaultAction(@NonNull String extensionId) {
    return defaultActions.get(extensionId);
  }

  private void setupPromptDelegate() {
    controller.setPromptDelegate(
        new WebExtensionController.PromptDelegate() {
          @Override
          @Nullable
          public GeckoResult<WebExtension.PermissionPromptResponse> onInstallPromptRequest(
              @NonNull WebExtension extension,
              @NonNull String[] permissions,
              @NonNull String[] origins,
              @NonNull String[] dataCollectionPermissions) {
            if (autoApproveCount > 0) {
              autoApproveCount--;
              return GeckoResult.fromValue(
                  new WebExtension.PermissionPromptResponse(true, true, true));
            }
            GeckoResult<WebExtension.PermissionPromptResponse> result = new GeckoResult<>();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
              result.complete(new WebExtension.PermissionPromptResponse(false, false, false));
              return result;
            }
            java.util.concurrent.atomic.AtomicBoolean completed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
            Runnable denyOnce =
                () -> {
                  if (completed.compareAndSet(false, true)) {
                    try {
                      result.complete(
                          new WebExtension.PermissionPromptResponse(false, false, false));
                    } catch (Throwable ignored) {}
                  }
                };
            String name =
                extension.metaData.name != null ? extension.metaData.name : extension.id;
            int permCount = permissions.length + origins.length;
            try {
              new AlertDialog.Builder(activity)
                  .setTitle("安装 Firefox 扩展")
                  .setMessage(
                      "确认将「"
                          + name
                          + "」("
                          + extension.metaData.version
                          + ") 安装到 Veil Gecko？\n申请权限数量："
                          + permCount)
                  .setPositiveButton(
                      "安装",
                      (d, w) -> {
                        if (completed.compareAndSet(false, true)) {
                          try {
                            result.complete(
                                new WebExtension.PermissionPromptResponse(true, true, true));
                          } catch (Throwable ignored) {}
                        }
                      })
                  .setNegativeButton("取消", (d, w) -> denyOnce.run())
                  .setOnCancelListener(d -> denyOnce.run())
                  .setOnDismissListener(d -> denyOnce.run())
                  .show();
            } catch (Throwable t) {
              denyOnce.run();
            }
            return result;
          }

          @Override
          @Nullable
          public GeckoResult<AllowOrDeny> onUpdatePrompt(
              @NonNull WebExtension extension,
              @NonNull String[] newPermissions,
              @NonNull String[] newOrigins,
              @NonNull String[] newDataCollectionPermissions) {
            return GeckoResult.fromValue(AllowOrDeny.ALLOW);
          }

          @Override
          @Nullable
          public GeckoResult<AllowOrDeny> onOptionalPrompt(
              @NonNull WebExtension extension,
              @NonNull String[] permissions,
              @NonNull String[] origins,
              @NonNull String[] dataCollectionPermissions) {
            return GeckoResult.fromValue(AllowOrDeny.ALLOW);
          }
        });
  }

  public void refreshExtensions() {
    controller
        .list()
        .accept(
            list -> {
              userExtensions.clear();
              if (list != null) {
                for (WebExtension ext : list) {
                  if (ext == null || ext.isBuiltIn || VeilGeckoRuntime.PROXY_ROUTER_ID.equals(ext.id)) {
                    continue;
                  }
                  attachDelegates(ext);
                  userExtensions.add(ext);
                }
              }
              notifyListeners();
            },
            err -> Log.e(TAG, "Failed to list extensions", err));
  }

  private void attachDelegates(@NonNull WebExtension ext) {
    ext.setActionDelegate(
        new WebExtension.ActionDelegate() {
          @Override
          public void onBrowserAction(
              @NonNull WebExtension extension,
              @Nullable GeckoSession session,
              @NonNull WebExtension.Action action) {
            if (session == null) {
              defaultActions.put(extension.id, action);
              notifyListeners();
            }
          }

          @Override
          public void onPageAction(
              @NonNull WebExtension extension,
              @Nullable GeckoSession session,
              @NonNull WebExtension.Action action) {
            if (session == null && !defaultActions.containsKey(extension.id)) {
              defaultActions.put(extension.id, action);
              notifyListeners();
            }
          }

          @Override
          @Nullable
          public GeckoResult<GeckoSession> onTogglePopup(
              @NonNull WebExtension extension, @NonNull WebExtension.Action action) {
            return openExtensionPopupSheet(extension, action);
          }

          @Override
          @Nullable
          public GeckoResult<GeckoSession> onOpenPopup(
              @NonNull WebExtension extension, @NonNull WebExtension.Action action) {
            return openExtensionPopupSheet(extension, action);
          }
        });

    ext.setTabDelegate(
        new WebExtension.TabDelegate() {
          @Override
          @Nullable
          public GeckoResult<GeckoSession> onNewTab(
              @NonNull WebExtension source,
              @NonNull WebExtension.CreateTabDetails createDetails) {
            boolean active = createDetails.active == null || createDetails.active;
            GeckoSession s =
                tabOpener.openExtensionTab(
                    createDetails.url, createDetails.cookieStoreId, active);
            return s != null ? GeckoResult.fromValue(s) : null;
          }

          @Override
          public void onOpenOptionsPage(@NonNull WebExtension source) {
            if (source.metaData.optionsPageUrl != null) {
              tabOpener.openExtensionTab(source.metaData.optionsPageUrl, null, true);
            }
          }
        });
  }

  public void setTabActive(@Nullable GeckoSession session, boolean active) {
    if (session == null) return;
    try {
      controller.setTabActive(session, active);
    } catch (Throwable ignored) {}
  }

  public boolean hasExtensionAction(@Nullable String extensionId) {
    return extensionId != null && defaultActions.containsKey(extensionId);
  }

  private GeckoResult<GeckoSession> openExtensionPopupSheet(
      @NonNull WebExtension extension, @NonNull WebExtension.Action action) {
    if (activePopupDialog != null && activePopupDialog.isShowing()) {
      activePopupDialog.dismiss();
    }

    boolean incognito = contextIdProvider != null && contextIdProvider.isIncognitoMode();
    String activeCtxId = contextIdProvider != null ? contextIdProvider.getActiveContextId() : null;
    GeckoSessionSettings.Builder sb = new GeckoSessionSettings.Builder().useTrackingProtection(true);
    if (incognito) {
      sb.usePrivateMode(true);
    } else if (activeCtxId != null && !activeCtxId.trim().isEmpty()) {
      sb.contextId(activeCtxId.trim());
    }
    GeckoSession popupSession = new GeckoSession(sb.build());
    if (promptHelper != null) {
      popupSession.setPromptDelegate(promptHelper);
    }
    popupSession.open(runtime);

    Dialog dialog = new Dialog(activity);
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
    activePopupDialog = dialog;

    float density = activity.getResources().getDisplayMetrics().density;
    boolean dark = darkModeProvider != null
        ? darkModeProvider.isDarkMode()
        : (activity.getResources().getConfiguration().uiMode
            & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            == android.content.res.Configuration.UI_MODE_NIGHT_YES;

    LinearLayout root = new LinearLayout(activity);
    root.setOrientation(LinearLayout.VERTICAL);
    GradientDrawable sheetBg = new GradientDrawable();
    sheetBg.setColor(dark ? 0xFF1E222A : Color.WHITE);
    float r = 16f * density;
    sheetBg.setCornerRadii(new float[] {r, r, r, r, 0f, 0f, 0f, 0f});
    root.setBackground(sheetBg);

    int padH = (int) (16 * density);
    int padV = (int) (12 * density);

    LinearLayout header = new LinearLayout(activity);
    header.setOrientation(LinearLayout.HORIZONTAL);
    header.setGravity(Gravity.CENTER_VERTICAL);
    header.setPadding(padH, padV, padH, padV);
    header.setBackgroundColor(dark ? 0xFF252A34 : 0xFFF9FAFB);

    TextView titleView = new TextView(activity);
    String titleText =
        extension.metaData.name != null ? extension.metaData.name : extension.id;
    titleView.setText("🧩 " + titleText);
    titleView.setTextSize(15);
    titleView.setTypeface(null, Typeface.BOLD);
    titleView.setTextColor(dark ? 0xFFF3F4F6 : 0xFF111827);
    LinearLayout.LayoutParams titleLp =
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    header.addView(titleView, titleLp);

    TextView closeBtn = new TextView(activity);
    closeBtn.setText("关闭");
    closeBtn.setTextSize(13);
    closeBtn.setTextColor(0xFF0F766E);
    closeBtn.setTypeface(null, Typeface.BOLD);
    closeBtn.setPadding((int) (12 * density), (int) (6 * density), (int) (4 * density), (int) (6 * density));
    closeBtn.setOnClickListener(v -> dialog.dismiss());
    header.addView(closeBtn);

    root.addView(
        header,
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    DisplayMetrics dm = activity.getResources().getDisplayMetrics();
    int maxPopupHeight = (int) (dm.heightPixels * 0.82f);
    int popupHeight = Math.min((int) (dm.heightPixels * 0.78f), maxPopupHeight);

    GeckoView geckoView = new GeckoView(activity);
    geckoView.setSession(popupSession);
    FrameLayout container = new FrameLayout(activity);
    container.addView(
        geckoView,
        new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    root.addView(
        container,
        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, popupHeight));

    popupSession.setContentDelegate(
        new GeckoSession.ContentDelegate() {
          @Override
          public void onCloseRequest(@NonNull GeckoSession session) {
            dialog.dismiss();
          }
        });

    dialog.setContentView(root);
    Window w = dialog.getWindow();
    if (w != null) {
      w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
      w.setGravity(Gravity.BOTTOM);
      w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
      w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }
    dialog.setOnDismissListener(
        d -> {
          geckoView.releaseSession();
          popupSession.close();
          if (activePopupDialog == dialog) {
            activePopupDialog = null;
          }
        });

    dialog.show();
    return GeckoResult.fromValue(popupSession);
  }

  public void triggerExtension(@NonNull WebExtension ext) {
    WebExtension.Action action = defaultActions.get(ext.id);
    if (action != null) {
      action.click();
      return;
    }
    if (ext.metaData.optionsPageUrl != null && !ext.metaData.optionsPageUrl.isEmpty()) {
      tabOpener.openExtensionTab(ext.metaData.optionsPageUrl, null, true);
      return;
    }
    Toast.makeText(activity, "该扩展暂无可打开的弹窗面板", Toast.LENGTH_SHORT).show();
  }

  public void installFromUrl(
      @NonNull String url,
      @Nullable String displayName,
      boolean autoApprove,
      @Nullable Runnable onDone) {
    if (autoApprove) {
      autoApproveCount++;
    }
    Toast.makeText(
            activity,
            "正在下载并安装 " + (displayName != null ? displayName : "扩展") + "...",
            Toast.LENGTH_SHORT)
        .show();

    controller
        .install(url, WebExtensionController.INSTALLATION_METHOD_MANAGER)
        .accept(
            ext -> {
              if (ext != null) {
                attachDelegates(ext);
                Toast.makeText(
                        activity,
                        "已安装：" + (ext.metaData.name != null ? ext.metaData.name : ext.id),
                        Toast.LENGTH_SHORT)
                    .show();
              }
              refreshExtensions();
              if (onDone != null) onDone.run();
            },
            err -> {
              if (autoApprove && autoApproveCount > 0) autoApproveCount--;
              Log.e(TAG, "Extension install failed for " + url, err);
              String reason = err != null && err.getMessage() != null ? err.getMessage() : "安装失败";
              Toast.makeText(activity, "扩展安装失败: " + reason, Toast.LENGTH_LONG).show();
              if (onDone != null) onDone.run();
            });
  }

  public void installFromContentUri(@NonNull Uri uri, @Nullable Runnable onDone) {
    new Thread(
            () -> {
              File cached =
                  new File(
                      activity.getCacheDir(),
                      "import_" + System.currentTimeMillis() + ".xpi");
              try (InputStream is = activity.getContentResolver().openInputStream(uri);
                  FileOutputStream fos = new FileOutputStream(cached)) {
                if (is == null) throw new IllegalStateException("无法读取文件");
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                  fos.write(buf, 0, n);
                }
                String fileUrl = "file://" + cached.getAbsolutePath();
                activity.runOnUiThread(
                    () -> {
                      autoApproveCount++;
                      try {
                        controller
                            .install(fileUrl, WebExtensionController.INSTALLATION_METHOD_FROM_FILE)
                            .accept(
                                ext -> {
                                  cached.delete();
                                  if (ext != null) {
                                    attachDelegates(ext);
                                    Toast.makeText(
                                            activity,
                                            "已安装："
                                                + (ext.metaData.name != null
                                                    ? ext.metaData.name
                                                    : ext.id),
                                            Toast.LENGTH_SHORT)
                                        .show();
                                  }
                                  refreshExtensions();
                                  if (onDone != null) onDone.run();
                                },
                                err -> {
                                  if (autoApproveCount > 0) autoApproveCount--;
                                  cached.delete();
                                  Toast.makeText(
                                          activity,
                                          "本地 XPI 安装失败: "
                                              + (err != null ? err.getMessage() : ""),
                                          Toast.LENGTH_LONG)
                                      .show();
                                  if (onDone != null) onDone.run();
                                });
                      } catch (Throwable t) {
                        if (autoApproveCount > 0) autoApproveCount--;
                        cached.delete();
                        Toast.makeText(activity, "本地 XPI 安装异常: " + t.getMessage(), Toast.LENGTH_LONG).show();
                        if (onDone != null) onDone.run();
                      }
                    });
              } catch (Exception e) {
                cached.delete();
                activity.runOnUiThread(
                    () -> {
                      Toast.makeText(
                              activity, "读取 XPI 失败: " + e.getMessage(), Toast.LENGTH_LONG)
                          .show();
                      if (onDone != null) onDone.run();
                    });
              }
            })
        .start();
  }

  public void setExtensionEnabled(@NonNull WebExtension ext, boolean enable) {
    GeckoResult<WebExtension> res =
        enable
            ? controller.enable(ext, WebExtensionController.EnableSource.USER)
            : controller.disable(ext, WebExtensionController.EnableSource.USER);
    res.accept(
        updated -> refreshExtensions(),
        err -> {
          Toast.makeText(activity, "切换扩展状态失败", Toast.LENGTH_SHORT).show();
          refreshExtensions();
        });
  }

  public void uninstallExtension(@NonNull WebExtension ext) {
    controller
        .uninstall(ext)
        .accept(
            v -> {
              defaultActions.remove(ext.id);
              Toast.makeText(activity, "已卸载扩展", Toast.LENGTH_SHORT).show();
              refreshExtensions();
            },
            err -> Toast.makeText(activity, "卸载扩展失败", Toast.LENGTH_SHORT).show());
  }

  public boolean isSlugInstalled(@NonNull String slug) {
    for (WebExtension ext : userExtensions) {
      String idLower = ext.id.toLowerCase();
      String nameLower = ext.metaData.name != null ? ext.metaData.name.toLowerCase() : "";
      String slugClean = slug.toLowerCase().replace("-", "");
      if (idLower.contains(slugClean)
          || nameLower.replace(" ", "").contains(slugClean)
          || (slug.equals("immersive-translate") && nameLower.contains("immersive"))
          || (slug.equals("ublock-origin") && nameLower.contains("ublock"))) {
        return true;
      }
    }
    return false;
  }

  public static void loadExtensionIcon(
      @Nullable WebExtension ext, @NonNull android.widget.ImageView target, int sizePx) {
    if (ext == null || ext.metaData.icon == null) return;
    ext.metaData
        .icon
        .getBitmap(sizePx)
        .accept(
            bmp -> {
              if (bmp != null) {
                target.setImageBitmap(bmp);
              }
            },
            err -> {});
  }

  public static Context safeAppContext(@NonNull Context ctx) {
    return ctx.getApplicationContext();
  }
}
