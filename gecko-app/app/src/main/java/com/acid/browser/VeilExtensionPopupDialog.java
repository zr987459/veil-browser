package com.acid.browser;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;
import java.util.List;

/**
 * Renders an installed extension's Popup ({@code default_popup}) or Options page inside a
 * rounded bottom-sheet dialog backed by an isolated {@link WebView} serving
 * {@code https://veil-ext.local/<extId>/...} via {@link VeilExtensionRuntime#interceptExtensionRequest(Uri)}.
 *
 * <p>For pure content-script extensions without a Popup/Options HTML page, presents a crisp
 * extension detail &amp; controls modal instead.
 */
public final class VeilExtensionPopupDialog {

    public interface ExtensionActionCallbacks {
        void onOpenUrlInContainer(String url, String containerId);
        void onExtensionStateChanged();
    }

    public static boolean isProtectedTabUrl(String url) {
        if (url == null) return false;
        String trimmed = url.trim();
        if (trimmed.isEmpty()) return false;
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("acid://")
            || lower.startsWith("about:")
            || lower.startsWith("data:")
            || lower.startsWith("javascript:")) {
            return true;
        }
        if (VeilContainerEnv.isSensitiveAuthUrl(trimmed)) {
            return true;
        }
        String host = VeilContainerEnv.extractHttpHost(trimmed);
        return "chromewebstore.google.com".equals(host)
            || host.endsWith(".chromewebstore.google.com")
            || "microsoftedge.microsoft.com".equals(host)
            || host.endsWith(".microsoftedge.microsoft.com")
            || ("chrome.google.com".equals(host) && lower.contains("/webstore"));
    }

    private VeilExtensionPopupDialog() {}

    public static void show(
        Context context,
        VeilExtensionManager manager,
        VeilExtensionRuntime runtime,
        VeilContainerManager containerManager,
        VeilExtensionManager.ExtensionRecord rec,
        String containerId,
        boolean isDarkMode,
        ExtensionActionCallbacks callbacks
    ) {
        if (context == null || manager == null || rec == null) return;
        String targetPage = !TextUtils.isEmpty(rec.defaultPopup) ? rec.defaultPopup : rec.optionsPage;
        if (!TextUtils.isEmpty(targetPage) && runtime != null) {
            File pageFile = manager.resolveExtensionAssetFile(rec.id, targetPage);
            if (pageFile != null && pageFile.isFile()) {
                showHtmlPopup(context, manager, runtime, containerManager, rec, targetPage, containerId, isDarkMode, callbacks);
                return;
            }
        }
        showDetailDialog(context, manager, rec, isDarkMode, callbacks);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private static void showHtmlPopup(
        final Context context,
        final VeilExtensionManager manager,
        final VeilExtensionRuntime runtime,
        final VeilContainerManager containerManager,
        final VeilExtensionManager.ExtensionRecord rec,
        final String relPage,
        final String containerId,
        final boolean isDarkMode,
        final ExtensionActionCallbacks callbacks
    ) {
        final String normCid = VeilContainerManager.normalizeContainerId(containerId);
        final Dialog dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(AcidTheme.sheetBg(isDarkMode));
        float r = AcidTheme.dp(context, 18);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        root.setBackground(bg);

        // Header bar
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(AcidTheme.dp(context, 16), AcidTheme.dp(context, 12), AcidTheme.dp(context, 12), AcidTheme.dp(context, 10));

        View iconView = buildExtensionIconView(context, manager, rec, 26, isDarkMode);
        header.addView(iconView);

        LinearLayout titleCol = new LinearLayout(context);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tLp.leftMargin = AcidTheme.dp(context, 10);
        header.addView(titleCol, tLp);

        TextView tvTitle = new TextView(context);
        tvTitle.setText(rec.name);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_DIALOG_TITLE);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(AcidTheme.text(isDarkMode));
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(tvTitle);

        TextView tvSub = new TextView(context);
        String cLabel = containerManager != null
            ? containerManager.resolveContainer(normCid).label
            : normCid;
        String subText = "v" + rec.version + " · " + cLabel;
        boolean protectedPage = isProtectedTabUrl(runtime.getActiveTabUrl());
        if (protectedPage) {
            subText += AcidLocale.tr(" · 当前为受保护页面，请在普通网页使用");
        }
        tvSub.setText(subText);
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_MICRO);
        tvSub.setTextColor(protectedPage ? AcidTheme.COLOR_ORANGE : AcidTheme.muted(isDarkMode));
        tvSub.setMaxLines(2);
        tvSub.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(tvSub);

        AcidIcons.SvgIconView btnInfo = new AcidIcons.SvgIconView(context, AcidIcons.ICON_INFO, AcidTheme.icon(isDarkMode), 18);
        int infoPad = AcidTheme.dp(context, 8);
        btnInfo.setPadding(infoPad, infoPad, infoPad, infoPad);
        btnInfo.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDetailDialog(context, manager, rec, isDarkMode, callbacks);
            }
        });
        header.addView(btnInfo);

        AcidIcons.SvgIconView btnClose = new AcidIcons.SvgIconView(context, AcidIcons.ICON_CLOSE, AcidTheme.icon(isDarkMode), 18);
        btnClose.setPadding(infoPad, infoPad, infoPad, infoPad);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        header.addView(btnClose);
        root.addView(header);

        View divider = new View(context);
        divider.setBackgroundColor(AcidTheme.border(isDarkMode));
        root.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AcidTheme.dp(context, 1)));

        // WebView container
        int screenH = context.getResources().getDisplayMetrics().heightPixels;
        int webH = Math.round(screenH * 0.62f);

        final WebView popupWv = new WebView(context);
        if (containerManager != null) {
            containerManager.applyProfileToWebView(popupWv, normCid);
        }
        WebSettings ws = popupWv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        if (Build.VERSION.SDK_INT >= 21) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        }

        runtime.attachPopupWebView(popupWv, rec.id, normCid);

        popupWv.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request != null && request.getUrl() != null) {
                    Uri u = request.getUrl();
                    if (VeilExtensionRuntime.EXT_HOST.equalsIgnoreCase(u.getHost())) {
                        return runtime.interceptExtensionRequest(u);
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }

            @SuppressWarnings("deprecation")
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
                if (url != null) {
                    Uri u = Uri.parse(url);
                    if (VeilExtensionRuntime.EXT_HOST.equalsIgnoreCase(u.getHost())) {
                        return runtime.interceptExtensionRequest(u);
                    }
                }
                return super.shouldInterceptRequest(view, url);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (Build.VERSION.SDK_INT >= 21 && request != null && request.getUrl() != null) {
                    String u = request.getUrl().toString();
                    if ((u.startsWith("http://") || u.startsWith("https://"))
                        && !u.contains("://" + VeilExtensionRuntime.EXT_HOST)) {
                        if (callbacks != null) callbacks.onOpenUrlInContainer(u, normCid);
                        dialog.dismiss();
                        return true;
                    }
                }
                return false;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                runtime.injectPopupPolyfill(view, rec);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                runtime.injectPopupPolyfill(view, rec);
            }
        });
        popupWv.setWebChromeClient(new WebChromeClient());

        FrameLayout wvFrame = new FrameLayout(context);
        wvFrame.addView(popupWv, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));
        root.addView(wvFrame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, webH));

        dialog.setContentView(root);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            win.setGravity(Gravity.BOTTOM);
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                runtime.detachPopupWebView(rec.id, popupWv);
                try {
                    popupWv.loadUrl("about:blank");
                    popupWv.destroy();
                } catch (Throwable ignored) {}
            }
        });

        String cleanRel = VeilExtensionManager.cleanRelPath(relPage);
        String popupUrl = "https://" + VeilExtensionRuntime.EXT_HOST + "/" + rec.id + "/" + cleanRel;
        dialog.show();
        popupWv.loadUrl(popupUrl);
    }

    public static void showDetailDialog(
        final Context context,
        final VeilExtensionManager manager,
        final VeilExtensionManager.ExtensionRecord rec,
        final boolean isDarkMode,
        final ExtensionActionCallbacks callbacks
    ) {
        if (context == null || manager == null || rec == null) return;
        final boolean en = AcidLocale.isEn();

        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(context);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(buildExtensionIconView(context, manager, rec, 38, isDarkMode));

        LinearLayout metaCol = new LinearLayout(context);
        metaCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mLp.leftMargin = AcidTheme.dp(context, 12);
        top.addView(metaCol, mLp);

        TextView tvName = new TextView(context);
        tvName.setText(rec.name + " v" + rec.version);
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_DIALOG_TITLE);
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        tvName.setTextColor(AcidTheme.text(isDarkMode));
        metaCol.addView(tvName);

        TextView tvCompat = new TextView(context);
        tvCompat.setText(compatBadgeLabel(rec.compatLevel) + " · MV" + rec.manifestVersion);
        tvCompat.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvCompat.setTextColor(compatBadgeColor(rec.compatLevel, isDarkMode));
        metaCol.addView(tvCompat);
        box.addView(top);

        if (!TextUtils.isEmpty(rec.description)) {
            TextView tvDesc = new TextView(context);
            tvDesc.setText(rec.description);
            tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
            tvDesc.setTextColor(AcidTheme.text(isDarkMode));
            tvDesc.setPadding(0, AcidTheme.dp(context, 10), 0, 0);
            box.addView(tvDesc);
        }

        if (!TextUtils.isEmpty(rec.compatSummary)) {
            TextView tvSummary = new TextView(context);
            tvSummary.setText(rec.compatSummary);
            tvSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
            tvSummary.setTextColor(AcidTheme.muted(isDarkMode));
            tvSummary.setPadding(0, AcidTheme.dp(context, 8), 0, 0);
            box.addView(tvSummary);
        }

        StringBuilder info = new StringBuilder();
        info.append("ID: ").append(rec.id).append('\n');
        info.append(en ? "Store: " : "来源: ").append(storeLabel(rec.store)).append('\n');
        if (!rec.permissions.isEmpty()) {
            info.append(en ? "Permissions: " : "声明权限: ");
            for (int i = 0; i < rec.permissions.size(); i++) {
                if (i > 0) info.append(", ");
                info.append(rec.permissions.get(i));
            }
            info.append('\n');
        }
        info.append(en ? "Content Scripts: " : "内容脚本规则: ").append(rec.contentScripts.size());

        TextView tvInfo = new TextView(context);
        tvInfo.setText(info.toString());
        tvInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvInfo.setTextColor(AcidTheme.muted(isDarkMode));
        tvInfo.setPadding(0, AcidTheme.dp(context, 8), 0, AcidTheme.dp(context, 8));
        box.addView(tvInfo);

        // Enabled switch row
        final Switch swEnabled = new Switch(context);
        swEnabled.setChecked(rec.enabled);
        AcidWidgets.styleSwitch(swEnabled, isDarkMode, rec.enabled);
        swEnabled.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                AcidWidgets.styleSwitch(swEnabled, isDarkMode, isChecked);
                manager.setExtensionEnabled(rec.id, isChecked);
                if (callbacks != null) callbacks.onExtensionStateChanged();
            }
        });
        box.addView(new AcidWidgets.ListRow()
            .title(en ? "Enable Extension" : "启用此扩展")
            .trailingView(swEnabled)
            .build(context, isDarkMode));

        // Stealth container switch row
        final Switch swStealth = new Switch(context);
        swStealth.setChecked(rec.allowInStealth);
        AcidWidgets.styleSwitch(swStealth, isDarkMode, rec.allowInStealth);
        swStealth.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                AcidWidgets.styleSwitch(swStealth, isDarkMode, isChecked);
                manager.setExtensionAllowInStealth(rec.id, isChecked);
                if (callbacks != null) callbacks.onExtensionStateChanged();
            }
        });
        box.addView(new AcidWidgets.ListRow()
            .title(en ? "Allow in Stealth Containers" : "允许在隐私/隐身容器运行")
            .trailingView(swStealth)
            .build(context, isDarkMode));

        ScrollView scroller = new ScrollView(context);
        scroller.addView(box);

        new AcidDialog(context, isDarkMode)
            .setTitle(rec.name)
            .setCustomView(scroller)
            .setPositiveButton(en ? "Close" : "关闭", null)
            .setNegativeButton(en ? "Uninstall" : "卸载", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    manager.uninstallExtension(rec.id);
                    AcidFeedback.info(context, (en ? "Uninstalled " : "已卸载「") + rec.name + (en ? "" : "」"));
                    if (callbacks != null) callbacks.onExtensionStateChanged();
                    return true;
                }
            })
            .show();
    }

    public static View buildExtensionIconView(
        Context context,
        VeilExtensionManager manager,
        VeilExtensionManager.ExtensionRecord rec,
        int sizeDp,
        boolean isDarkMode
    ) {
        int px = AcidTheme.dp(context, sizeDp);
        if (manager != null && rec != null && !TextUtils.isEmpty(rec.iconPath)) {
            File f = manager.resolveExtensionAssetFile(rec.id, rec.iconPath);
            if (f != null && f.isFile()) {
                try {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = 1;
                    Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
                    if (bmp != null) {
                        ImageView iv = new ImageView(context);
                        iv.setImageBitmap(bmp);
                        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        iv.setLayoutParams(new LinearLayout.LayoutParams(px, px));
                        return iv;
                    }
                } catch (Throwable ignored) {}
            }
        }
        int bg = AcidTheme.softTint(AcidTheme.accent(isDarkMode), isDarkMode ? 40 : 28);
        return AcidIcons.createLetterAvatar(
            context,
            rec != null ? rec.name : "E",
            rec != null ? rec.id : "",
            sizeDp,
            bg,
            AcidTheme.accent(isDarkMode)
        );
    }

    public static String compatBadgeLabel(String level) {
        boolean en = AcidLocale.isEn();
        if (VeilExtensionManager.COMPAT_FULL.equals(level)) {
            return en ? "✅ Compatible" : "✅ 良好兼容";
        }
        if (VeilExtensionManager.COMPAT_NATIVE_ALT.equals(level)) {
            return en ? "💡 Veil Built-in Alt" : "💡 推荐用 Veil 内置能力";
        }
        return en ? "⚠️ Partial Support" : "⚠️ 部分兼容";
    }

    public static int compatBadgeColor(String level, boolean dark) {
        if (VeilExtensionManager.COMPAT_FULL.equals(level)) {
            return AcidTheme.COLOR_GREEN;
        }
        if (VeilExtensionManager.COMPAT_NATIVE_ALT.equals(level)) {
            return AcidTheme.accent(dark);
        }
        return AcidTheme.COLOR_AMBER;
    }

    public static String storeLabel(String store) {
        if (VeilExtensionManager.STORE_CHROME.equalsIgnoreCase(store)) return "Chrome Web Store";
        if (VeilExtensionManager.STORE_EDGE.equalsIgnoreCase(store)) return "Edge Add-ons";
        return AcidLocale.isEn() ? "Local Package" : "本地导入";
    }
}
