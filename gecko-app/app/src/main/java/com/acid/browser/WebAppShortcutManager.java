package com.acid.browser;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ValueCallback;
import android.webkit.WebView;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages "Add to Home Screen" / PWA desktop shortcut creation and metadata probing.
 *
 * <p>Probes page {@code <title>}, {@code <link rel="manifest">}, {@code <link rel*="icon">}, and
 * {@code WebView.getFavicon()}, displays a confirmation dialog with editable name and standalone
 * PWA toggle, fetches and scales the best icon off the main thread (with 3s timeout and byte cap),
 * and pins the shortcut via {@code ShortcutManager} (API 26+) or {@code INSTALL_SHORTCUT} (API 24-25).
 */
public final class WebAppShortcutManager {

    public static final String EXTRA_VEIL_SHORTCUT_URL = "com.acid.browser.extra.SHORTCUT_URL";
    public static final String EXTRA_VEIL_PWA_STANDALONE = "com.acid.browser.extra.PWA_STANDALONE";
    public static final String EXTRA_VEIL_SHORTCUT_TITLE = "com.acid.browser.extra.SHORTCUT_TITLE";
    /** Reserved for Phase 2 multi-container / isolated profile launch routing. */
    public static final String EXTRA_VEIL_CONTAINER_ID = "com.acid.browser.extra.CONTAINER_ID";

    public static final int ICON_SIZE_PX = 192;
    public static final int NETWORK_TIMEOUT_MS = 3000;
    public static final int MAX_MANIFEST_BYTES = 256 * 1024;
    public static final int MAX_ICON_BYTES = 1024 * 1024;
    private static final int MAX_REDIRECTS = 3;
    private static final String ACTION_INSTALL_SHORTCUT = "com.android.launcher.action.INSTALL_SHORTCUT";

    private static final int[] MONOGRAM_PALETTE = {
        Color.parseColor("#2563EB"),
        Color.parseColor("#0D9488"),
        Color.parseColor("#4F46E5"),
        Color.parseColor("#DB2777"),
        Color.parseColor("#D97706"),
        Color.parseColor("#059669"),
        Color.parseColor("#7C3AED"),
        Color.parseColor("#E11D48")
    };

    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
    private static volatile Handler sMainHandler;

    private static Handler getMainHandler() {
        if (sMainHandler == null) {
            sMainHandler = new Handler(Looper.getMainLooper());
        }
        return sMainHandler;
    }

    private WebAppShortcutManager() {}

    public static final class IconCandidate {
        public final String url;
        public final int sizePx;

        public IconCandidate(String url, int sizePx) {
            this.url = url;
            this.sizePx = sizePx;
        }
    }

    public static final class ManifestMeta {
        public final String shortName;
        public final String name;
        public final String display;
        public final String bestIconUrl;
        public final String themeColor;

        public ManifestMeta(
            String shortName,
            String name,
            String display,
            String bestIconUrl,
            String themeColor
        ) {
            this.shortName = shortName;
            this.name = name;
            this.display = display;
            this.bestIconUrl = bestIconUrl;
            this.themeColor = themeColor;
        }
    }

    private static final String PROBE_JS = "(function(){try{" +
        "var r={title:document.title||'',manifest:'',theme:'',icons:[]};" +
        "var ml=document.querySelector('link[rel=\"manifest\"],link[rel~=\"manifest\"]');" +
        "if(ml&&ml.href)r.manifest=ml.href;" +
        "var tc=document.querySelector('meta[name=\"theme-color\"]');" +
        "if(tc&&tc.content)r.theme=tc.content;" +
        "var ls=document.querySelectorAll('link[rel~=\"icon\"],link[rel=\"apple-touch-icon\"],link[rel=\"apple-touch-icon-precomposed\"]');" +
        "for(var i=0;i<ls.length;i++){" +
        " var l=ls[i];if(!l.href)continue;" +
        " var rel=(l.getAttribute('rel')||'').toLowerCase();" +
        " var sz=l.getAttribute('sizes')||'';" +
        " if(rel.indexOf('apple-touch-icon')>=0&&!sz)sz='180x180';" +
        " r.icons.push({href:l.href,sizes:sz});" +
        "}" +
        "return JSON.stringify(r);" +
        "}catch(e){return JSON.stringify({title:document.title||'',manifest:'',theme:'',icons:[]});}})();";

    public static boolean isShortcutSupportedUrl(String url) {
        if (url == null) return false;
        String trimmed = url.trim();
        if (trimmed.isEmpty()) return false;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (BrowserController.isLocalHomeUrl(trimmed)) return false;
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    public static String resolveShortcutUrl(boolean usingGecko, String tabUrl, String webViewUrl) {
        if (usingGecko) {
            return tabUrl;
        }
        if (webViewUrl != null && !webViewUrl.trim().isEmpty()) {
            return webViewUrl;
        }
        return tabUrl;
    }

    public static void promptInstallCurrentTab(
        final Activity activity,
        final BrowserController controller,
        final boolean isDarkMode
    ) {
        if (activity == null || controller == null) return;
        final BrowserController.TabSession tab = controller.getActiveTab();
        final WebView wv = tab != null ? tab.webView : null;
        final boolean usingGecko = tab != null && tab.usingGecko;
        final String rawUrl = tab != null ? tab.url : null;
        final String url = resolveShortcutUrl(usingGecko, rawUrl, wv != null ? wv.getUrl() : null);
        if (!isShortcutSupportedUrl(url)) {
            Toast.makeText(activity, AcidLocale.tr("请先打开一个网页再添加到桌面"), Toast.LENGTH_SHORT).show();
            return;
        }

        final String fallbackTitle = tab != null ? tab.title : "";
        final VeilContainerManager.Container activeContainer = controller.getActiveContainer();
        if (usingGecko) {
            showShortcutDialog(activity, url, fallbackTitle, null, null, isDarkMode, activeContainer);
            return;
        }
        final Bitmap webViewFavicon = (wv != null) ? safeCopyBitmap(wv.getFavicon()) : null;

        if (wv != null) {
            wv.evaluateJavascript(PROBE_JS, new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    showShortcutDialog(activity, url, fallbackTitle, value, webViewFavicon, isDarkMode, activeContainer);
                }
            });
        } else {
            showShortcutDialog(activity, url, fallbackTitle, null, webViewFavicon, isDarkMode, activeContainer);
        }
    }

    private static void showShortcutDialog(
        final Activity activity,
        final String url,
        final String fallbackTitle,
        String probeJsonQuoted,
        final Bitmap webViewFavicon,
        final boolean isDarkMode,
        final VeilContainerManager.Container activeContainer
    ) {
        String probeTitle = fallbackTitle;
        String manifestUrl = "";
        String themeColor = "";
        final List<IconCandidate> pageIcons = new ArrayList<>();

        String probeRaw = unquoteEvaluateResult(probeJsonQuoted);
        if (!TextUtils.isEmpty(probeRaw)) {
            try {
                JSONObject obj = new JSONObject(probeRaw);
                String t = obj.optString("title", "").trim();
                if (!t.isEmpty()) probeTitle = t;
                manifestUrl = obj.optString("manifest", "").trim();
                themeColor = obj.optString("theme", "").trim();
                JSONArray arr = obj.optJSONArray("icons");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject item = arr.optJSONObject(i);
                        if (item == null) continue;
                        String href = item.optString("href", "").trim();
                        String sizes = item.optString("sizes", "").trim();
                        if (!href.isEmpty()) {
                            pageIcons.add(new IconCandidate(href, parseIconSize(sizes)));
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        final String initialLabel = resolveShortcutLabel(null, null, probeTitle, url);
        final Bitmap[] activeBitmap = new Bitmap[1];
        activeBitmap[0] = (webViewFavicon != null)
            ? createRoundedShortcutBitmap(webViewFavicon, ICON_SIZE_PX)
            : createMonogramIcon(initialLabel, url, themeColor, ICON_SIZE_PX);

        final AtomicBoolean dialogDismissed = new AtomicBoolean(false);
        final AtomicBoolean labelEdited = new AtomicBoolean(false);

        int pad = AcidTheme.dp(activity, 14);
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);

        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hrLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        hrLp.bottomMargin = AcidTheme.dp(activity, 12);

        final ImageView previewIcon = new ImageView(activity);
        int iconPreviewSize = AcidTheme.dp(activity, 48);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(iconPreviewSize, iconPreviewSize);
        iconLp.rightMargin = AcidTheme.dp(activity, 12);
        previewIcon.setScaleType(ImageView.ScaleType.CENTER_CROP);
        previewIcon.setImageBitmap(activeBitmap[0]);
        headerRow.addView(previewIcon, iconLp);

        LinearLayout infoCol = new LinearLayout(activity);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        TextView hostTv = new TextView(activity);
        hostTv.setText(extractHost(url));
        hostTv.setTextColor(AcidTheme.muted(isDarkMode));
        hostTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        hostTv.setSingleLine(true);
        hostTv.setEllipsize(TextUtils.TruncateAt.END);
        infoCol.addView(hostTv);

        final TextView statusTv = new TextView(activity);
        statusTv.setText(url);
        statusTv.setTextColor(AcidTheme.muted(isDarkMode));
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        statusTv.setSingleLine(true);
        statusTv.setEllipsize(TextUtils.TruncateAt.END);
        infoCol.addView(statusTv);

        headerRow.addView(infoCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(headerRow, hrLp);

        final EditText nameInput = new EditText(activity);
        nameInput.setText(initialLabel);
        nameInput.setSelection(initialLabel.length());
        nameInput.setHint(AcidLocale.tr("快捷方式名称"));
        nameInput.setHintTextColor(AcidTheme.muted(isDarkMode));
        nameInput.setTextColor(AcidTheme.text(isDarkMode));
        nameInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        nameInput.setSingleLine(true);
        nameInput.setPadding(pad, AcidTheme.dp(activity, 10), pad, AcidTheme.dp(activity, 10));
        nameInput.setBackground(AcidTheme.pillBg(
            activity,
            AcidTheme.formInputBg(isDarkMode),
            AcidTheme.border(isDarkMode),
            AcidTheme.RADIUS_CONTROL
        ));
        nameInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (nameInput.hasFocus()) {
                    labelEdited.set(true);
                }
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });
        body.addView(nameInput);

        final CheckBox standaloneBox = new CheckBox(activity);
        standaloneBox.setText(AcidLocale.tr("以独立全屏应用打开 (PWA 模式)"));
        standaloneBox.setChecked(true);
        standaloneBox.setTextColor(AcidTheme.text(isDarkMode));
        standaloneBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        cbLp.topMargin = AcidTheme.dp(activity, 12);
        body.addView(standaloneBox, cbLp);

        final boolean hasCustomContainer = activeContainer != null && !activeContainer.isDefault();
        final CheckBox bindContainerBox;
        if (hasCustomContainer) {
            bindContainerBox = new CheckBox(activity);
            bindContainerBox.setText(
                AcidLocale.tr("绑定当前容器") + ": " + AcidLocale.tr(activeContainer.label)
            );
            bindContainerBox.setChecked(true);
            bindContainerBox.setTextColor(AcidTheme.text(isDarkMode));
            bindContainerBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            LinearLayout.LayoutParams ccbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            ccbLp.topMargin = AcidTheme.dp(activity, 6);
            body.addView(bindContainerBox, ccbLp);
        } else {
            bindContainerBox = null;
            TextView containerHintTv = new TextView(activity);
            containerHintTv.setText(AcidLocale.tr("绑定容器: 默认容器"));
            containerHintTv.setTextColor(AcidTheme.muted(isDarkMode));
            containerHintTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            chLp.topMargin = AcidTheme.dp(activity, 8);
            body.addView(containerHintTv, chLp);
        }

        final String finalManifestUrl = manifestUrl;
        final String finalThemeColor = themeColor;
        EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                ManifestMeta manifest = null;
                if (!TextUtils.isEmpty(finalManifestUrl)) {
                    String jsonText = fetchTextWithLimit(finalManifestUrl, MAX_MANIFEST_BYTES);
                    if (!TextUtils.isEmpty(jsonText)) {
                        manifest = parseManifestJson(jsonText, finalManifestUrl);
                    }
                }

                String bestLabel = null;
                String bestTheme = finalThemeColor;
                List<String> iconCandidates = new ArrayList<>();
                if (manifest != null) {
                    bestLabel = !TextUtils.isEmpty(manifest.shortName) ? manifest.shortName : manifest.name;
                    if (!TextUtils.isEmpty(manifest.themeColor)) bestTheme = manifest.themeColor;
                    if (!TextUtils.isEmpty(manifest.bestIconUrl)) {
                        iconCandidates.add(manifest.bestIconUrl);
                    }
                }
                String pageBestIcon = selectBestIconUrl(pageIcons, url);
                if (!TextUtils.isEmpty(pageBestIcon) && !iconCandidates.contains(pageBestIcon)) {
                    iconCandidates.add(pageBestIcon);
                }
                String rootFavicon = resolveRelativeUrl(url, "/favicon.ico");
                if (!TextUtils.isEmpty(rootFavicon) && !iconCandidates.contains(rootFavicon)) {
                    iconCandidates.add(rootFavicon);
                }

                Bitmap downloaded = null;
                for (String candidateUrl : iconCandidates) {
                    if (dialogDismissed.get()) return;
                    downloaded = fetchAndScaleBitmap(candidateUrl, ICON_SIZE_PX);
                    if (downloaded != null) break;
                }

                final String resolvedLabel = bestLabel;
                final Bitmap resolvedIcon = downloaded;
                final String resolvedTheme = bestTheme;
                final ManifestMeta resolvedManifest = manifest;

                getMainHandler().post(new Runnable() {
                    @Override
                    public void run() {
                        if (dialogDismissed.get() || activity.isFinishing()) return;
                        if (!labelEdited.get() && !TextUtils.isEmpty(resolvedLabel)) {
                            nameInput.setText(resolvedLabel);
                            nameInput.setSelection(resolvedLabel.length());
                        }
                        if (resolvedIcon != null) {
                            activeBitmap[0] = resolvedIcon;
                            previewIcon.setImageBitmap(resolvedIcon);
                        } else if (webViewFavicon == null && (!TextUtils.isEmpty(resolvedLabel) || !TextUtils.isEmpty(resolvedTheme))) {
                            String curText = nameInput.getText() != null ? nameInput.getText().toString() : initialLabel;
                            activeBitmap[0] = createMonogramIcon(curText, url, resolvedTheme, ICON_SIZE_PX);
                            previewIcon.setImageBitmap(activeBitmap[0]);
                        }
                        if (resolvedManifest != null && !TextUtils.isEmpty(resolvedManifest.display)) {
                            // Keep user-controlled default checked, unless manifest explicitly asks for browser mode
                            if ("browser".equalsIgnoreCase(resolvedManifest.display)) {
                                standaloneBox.setChecked(false);
                            }
                        }
                    }
                });
            }
        });

        new AcidDialog(activity, isDarkMode)
            .setTitle("添加到桌面")
            .setCustomView(body)
            .setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                @Override
                public void onDismiss(android.content.DialogInterface d) {
                    dialogDismissed.set(true);
                }
            })
            .setNegativeButton("取消", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(android.app.Dialog d) {
                    dialogDismissed.set(true);
                    return true;
                }
            })
            .setPositiveButton("添加", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(android.app.Dialog d) {
                    dialogDismissed.set(true);
                    String chosen = nameInput.getText() != null ? nameInput.getText().toString().trim() : "";
                    if (chosen.isEmpty()) chosen = initialLabel;
                    boolean standalone = standaloneBox.isChecked();
                    String bindCid = (hasCustomContainer && bindContainerBox != null && bindContainerBox.isChecked())
                        ? activeContainer.id
                        : null;
                    Bitmap iconBmp = activeBitmap[0];
                    if (iconBmp == null) {
                        iconBmp = createMonogramIcon(chosen, url, finalThemeColor, ICON_SIZE_PX);
                    }
                    boolean ok = pinShortcut(activity, url, chosen, iconBmp, standalone, bindCid);
                    Toast.makeText(
                        activity,
                        AcidLocale.tr(ok ? "已请求系统创建桌面快捷方式" : "创建桌面快捷方式失败"),
                        Toast.LENGTH_SHORT
                    ).show();
                    return true;
                }
            })
            .show();
    }

    public static boolean pinShortcut(
        Context context,
        String url,
        String label,
        Bitmap iconBitmap,
        boolean standalone
    ) {
        return pinShortcut(context, url, label, iconBitmap, standalone, null);
    }

    public static boolean pinShortcut(
        Context context,
        String url,
        String label,
        Bitmap iconBitmap,
        boolean standalone,
        String containerId
    ) {
        if (context == null || !isShortcutSupportedUrl(url)) return false;
        String normContainerId = (containerId != null && !containerId.trim().isEmpty()
            && !VeilContainerManager.DEFAULT_CONTAINER_ID.equalsIgnoreCase(containerId.trim()))
            ? containerId.trim()
            : null;
        String safeLabel = !TextUtils.isEmpty(label) ? label.trim() : resolveShortcutLabel(null, null, null, url);
        Bitmap safeBitmap = (iconBitmap != null)
            ? createRoundedShortcutBitmap(iconBitmap, ICON_SIZE_PX)
            : createMonogramIcon(safeLabel, url, null, ICON_SIZE_PX);
        Intent launchIntent = buildLaunchIntent(context, url, safeLabel, standalone, normContainerId);

        if (Build.VERSION.SDK_INT >= 26) {
            try {
                ShortcutManager sm = context.getSystemService(ShortcutManager.class);
                if (sm != null && sm.isRequestPinShortcutSupported()) {
                    String id = buildDeterministicShortcutId(url, standalone, normContainerId);
                    ShortcutInfo info = new ShortcutInfo.Builder(context, id)
                        .setShortLabel(safeLabel)
                        .setLongLabel(safeLabel)
                        .setIcon(Icon.createWithBitmap(safeBitmap))
                        .setIntent(launchIntent)
                        .build();
                    return sm.requestPinShortcut(info, null);
                }
            } catch (Throwable ignored) {}
        }

        // API 24-25 legacy launcher broadcast fallback
        try {
            Intent installIntent = new Intent(ACTION_INSTALL_SHORTCUT);
            installIntent.putExtra(Intent.EXTRA_SHORTCUT_INTENT, launchIntent);
            installIntent.putExtra(Intent.EXTRA_SHORTCUT_NAME, safeLabel);
            installIntent.putExtra(Intent.EXTRA_SHORTCUT_ICON, safeBitmap);
            installIntent.putExtra("duplicate", false);
            context.sendBroadcast(installIntent);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static Intent buildLaunchIntent(
        Context context,
        String url,
        String title,
        boolean standalone,
        String containerId
    ) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        if (context != null) {
            intent.setClass(context, BrowserActivity.class);
            intent.setPackage(context.getPackageName());
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra(EXTRA_VEIL_SHORTCUT_URL, url);
        intent.putExtra(EXTRA_VEIL_PWA_STANDALONE, standalone);
        if (!TextUtils.isEmpty(title)) {
            intent.putExtra(EXTRA_VEIL_SHORTCUT_TITLE, title);
        }
        if (!TextUtils.isEmpty(containerId)) {
            intent.putExtra(EXTRA_VEIL_CONTAINER_ID, containerId);
        }
        return intent;
    }

    public static String buildDeterministicShortcutId(String url, boolean standalone) {
        return buildDeterministicShortcutId(url, standalone, null);
    }

    public static String buildDeterministicShortcutId(String url, boolean standalone, String containerId) {
        String cidPrefix = "";
        if (containerId != null) {
            String trimmedCid = containerId.trim();
            if (!trimmedCid.isEmpty() && !VeilContainerManager.DEFAULT_CONTAINER_ID.equalsIgnoreCase(trimmedCid)) {
                cidPrefix = trimmedCid + ":";
            }
        }
        String key = (standalone ? "pwa:" : "web:") + cidPrefix + (url == null ? "" : url.trim());
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("veil_");
            for (int i = 0; i < 10 && i < digest.length; i++) {
                sb.append(String.format(Locale.US, "%02x", digest[i] & 0xff));
            }
            return sb.toString();
        } catch (Throwable e) {
            return "veil_" + Math.abs(key.hashCode());
        }
    }

    public static ManifestMeta parseManifestJson(String jsonText, String manifestUrl) {
        if (jsonText == null || jsonText.trim().isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(jsonText);
            String shortName = obj.optString("short_name", "").trim();
            String name = obj.optString("name", "").trim();
            String display = obj.optString("display", "").trim();
            String themeColor = obj.optString("theme_color", "").trim();
            List<IconCandidate> list = new ArrayList<>();
            JSONArray icons = obj.optJSONArray("icons");
            if (icons != null) {
                for (int i = 0; i < icons.length(); i++) {
                    JSONObject icon = icons.optJSONObject(i);
                    if (icon == null) continue;
                    String src = icon.optString("src", "").trim();
                    if (src.isEmpty()) continue;
                    String sizes = icon.optString("sizes", "").trim();
                    String type = icon.optString("type", "").trim().toLowerCase(Locale.ROOT);
                    if (type.contains("svg")) continue;
                    list.add(new IconCandidate(src, parseIconSize(sizes)));
                }
            }
            String bestIcon = selectBestIconUrl(list, manifestUrl);
            return new ManifestMeta(shortName, name, display, bestIcon, themeColor);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String selectBestIconUrl(List<IconCandidate> candidates, String baseUrl) {
        if (candidates == null || candidates.isEmpty()) return null;
        String bestUrl = null;
        int bestScore = Integer.MIN_VALUE;
        for (IconCandidate c : candidates) {
            if (c == null || c.url == null || c.url.trim().isEmpty()) continue;
            String resolved = resolveRelativeUrl(baseUrl, c.url.trim());
            if (resolved == null) continue;
            String lower = resolved.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".svg") || lower.contains(".svg?") || lower.startsWith("data:image/svg")) {
                continue;
            }
            int size = c.sizePx;
            int score;
            if (size == 0) {
                score = 50;
            } else if (size >= ICON_SIZE_PX) {
                score = 1000 - Math.min(500, size - ICON_SIZE_PX);
            } else {
                score = 500 + size;
            }
            if (lower.endsWith(".png") || lower.contains(".png?")) {
                score += 20;
            }
            if (score > bestScore) {
                bestScore = score;
                bestUrl = resolved;
            }
        }
        return bestUrl;
    }

    public static int parseIconSize(String sizesAttr) {
        if (sizesAttr == null || sizesAttr.trim().isEmpty()) return 0;
        String[] tokens = sizesAttr.trim().toLowerCase(Locale.ROOT).split("\\s+");
        int best = 0;
        for (String token : tokens) {
            int xIdx = token.indexOf('x');
            if (xIdx > 0) {
                try {
                    int w = Integer.parseInt(token.substring(0, xIdx).trim());
                    if (w > best) best = w;
                } catch (NumberFormatException ignored) {}
            }
        }
        return best;
    }

    public static String resolveShortcutLabel(
        String manifestShortName,
        String manifestName,
        String pageTitle,
        String url
    ) {
        if (manifestShortName != null && !manifestShortName.trim().isEmpty()) {
            return manifestShortName.trim();
        }
        if (manifestName != null && !manifestName.trim().isEmpty()) {
            return manifestName.trim();
        }
        if (pageTitle != null && !pageTitle.trim().isEmpty()) {
            String trimmed = pageTitle.trim();
            if (trimmed.length() > 32) {
                int sep = trimmed.indexOf(" - ");
                if (sep > 2 && sep <= 24) trimmed = trimmed.substring(0, sep).trim();
            }
            return trimmed;
        }
        String host = extractHost(url);
        return host.isEmpty() ? "Web App" : host;
    }

    public static String extractInitialChar(String label, String url) {
        String source = (label != null && !label.trim().isEmpty()) ? label.trim() : extractHost(url);
        if (source == null || source.isEmpty()) return "V";
        for (int i = 0; i < source.length(); i++) {
            char ch = source.charAt(i);
            if (Character.isLetterOrDigit(ch)) {
                return String.valueOf(Character.toUpperCase(ch));
            }
        }
        return String.valueOf(Character.toUpperCase(source.charAt(0)));
    }

    public static boolean isStandaloneDisplayMode(String display) {
        if (display == null) return false;
        String d = display.trim().toLowerCase(Locale.ROOT);
        return "standalone".equals(d) || "fullscreen".equals(d) || "minimal-ui".equals(d);
    }

    public static String resolveRelativeUrl(String baseUrl, String relative) {
        if (relative == null || relative.trim().isEmpty()) return null;
        String trimmed = relative.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed;
        }
        if (baseUrl == null || baseUrl.trim().isEmpty()) return null;
        try {
            URI resolved = new URI(baseUrl.trim()).resolve(trimmed);
            String out = resolved.toString();
            return (out.startsWith("http://") || out.startsWith("https://")) ? out : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String extractHost(String url) {
        if (url == null) return "";
        try {
            URI uri = new URI(url.trim());
            String host = uri.getHost();
            if (host != null && host.startsWith("www.") && host.length() > 4) {
                host = host.substring(4);
            }
            return host == null ? "" : host;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static Bitmap createRoundedShortcutBitmap(Bitmap source, int targetSize) {
        Bitmap scaled = Bitmap.createScaledBitmap(source, targetSize, targetSize, true);
        Bitmap output = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Rect rect = new Rect(0, 0, targetSize, targetSize);
        RectF rectF = new RectF(rect);
        float radius = targetSize * 0.22f;
        canvas.drawARGB(0, 0, 0, 0);
        paint.setColor(Color.WHITE);
        canvas.drawRoundRect(rectF, radius, radius, paint);
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
        canvas.drawBitmap(scaled, rect, rect, paint);
        if (scaled != source && !scaled.isRecycled()) {
            scaled.recycle();
        }
        return output;
    }

    private static Bitmap createMonogramIcon(String label, String url, String themeColor, int size) {
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        int bgColor = parseThemeColorOrFallback(themeColor, url);

        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setColor(bgColor);
        float radius = size * 0.22f;
        canvas.drawRoundRect(new RectF(0, 0, size, size), radius, radius, bgPaint);

        String glyph = extractInitialChar(label, url);
        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(isColorLight(bgColor) ? Color.parseColor("#111827") : Color.WHITE);
        textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        textPaint.setTextSize(size * 0.48f);
        textPaint.setTextAlign(Paint.Align.CENTER);
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baseline = size / 2f - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(glyph, size / 2f, baseline, textPaint);
        return bmp;
    }

    private static int parseThemeColorOrFallback(String themeColor, String url) {
        if (themeColor != null && !themeColor.trim().isEmpty()) {
            try {
                return Color.parseColor(themeColor.trim());
            } catch (Throwable ignored) {}
        }
        String host = extractHost(url);
        int idx = Math.abs(host.hashCode()) % MONOGRAM_PALETTE.length;
        return MONOGRAM_PALETTE[idx];
    }

    private static boolean isColorLight(int color) {
        double luma = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0;
        return luma > 0.72;
    }

    private static Bitmap safeCopyBitmap(Bitmap bmp) {
        if (bmp == null || bmp.isRecycled()) return null;
        try {
            Bitmap.Config cfg = bmp.getConfig() != null ? bmp.getConfig() : Bitmap.Config.ARGB_8888;
            return bmp.copy(cfg, false);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String unquoteEvaluateResult(String quoted) {
        if (quoted == null || "null".equals(quoted) || quoted.isEmpty()) return null;
        try {
            return new JSONObject("{\"v\":" + quoted + "}").optString("v", null);
        } catch (Throwable ignored) {
            return quoted;
        }
    }

    private static byte[] fetchBytesWithLimit(String urlStr, int maxBytes) {
        String current = urlStr;
        for (int redirect = 0; redirect <= MAX_REDIRECTS; redirect++) {
            HttpURLConnection conn = null;
            try {
                URL u = new URL(current);
                String proto = u.getProtocol().toLowerCase(Locale.ROOT);
                if (!"http".equals(proto) && !"https".equals(proto)) return null;
                conn = (HttpURLConnection) u.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(NETWORK_TIMEOUT_MS);
                conn.setReadTimeout(NETWORK_TIMEOUT_MS);
                conn.setRequestProperty("Accept", "*/*");
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) return null;
                    current = resolveRelativeUrl(current, loc);
                    if (current == null) return null;
                    continue;
                }
                if (code < 200 || code >= 300) return null;
                int contentLen = conn.getContentLength();
                if (contentLen > maxBytes) return null;
                try (InputStream is = conn.getInputStream();
                     ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[4096];
                    int total = 0;
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        total += n;
                        if (total > maxBytes) return null;
                        baos.write(buf, 0, n);
                    }
                    return baos.toByteArray();
                }
            } catch (Throwable ignored) {
                return null;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    private static String fetchTextWithLimit(String urlStr, int maxBytes) {
        byte[] data = fetchBytesWithLimit(urlStr, maxBytes);
        if (data == null || data.length == 0) return null;
        return new String(data, StandardCharsets.UTF_8);
    }

    private static Bitmap fetchAndScaleBitmap(String urlStr, int targetSize) {
        byte[] bytes = fetchBytesWithLimit(urlStr, MAX_ICON_BYTES);
        if (bytes == null || bytes.length == 0) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            int sample = 1;
            int halfW = bounds.outWidth / 2;
            int halfH = bounds.outHeight / 2;
            while ((halfW / sample) >= targetSize && (halfH / sample) >= targetSize) {
                sample *= 2;
            }

            BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
            decodeOpts.inSampleSize = sample;
            Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, decodeOpts);
            if (decoded == null) return null;
            Bitmap rounded = createRoundedShortcutBitmap(decoded, targetSize);
            if (rounded != decoded && !decoded.isRecycled()) {
                decoded.recycle();
            }
            return rounded;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
