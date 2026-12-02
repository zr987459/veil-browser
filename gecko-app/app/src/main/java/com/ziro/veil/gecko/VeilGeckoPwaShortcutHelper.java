package com.ziro.veil.gecko;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.acid.browser.AcidAsync;
import com.acid.browser.AcidDialog;
import com.acid.browser.AcidFeedback;
import com.acid.browser.AcidLocale;
import com.acid.browser.AcidTheme;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Container-bound PWA / WebApp desktop shortcut creator for GeckoView.
 *
 * <p>Pinned shortcuts launch {@link VeilGeckoActivity} with {@link #EXTRA_URL},
 * {@link #EXTRA_CONTAINER_ID}, and {@link #EXTRA_STANDALONE} so the site opens directly
 * inside its isolated container (with optional standalone frameless PWA mode).
 */
public final class VeilGeckoPwaShortcutHelper {

    public static final String EXTRA_URL = "veil_shortcut_url";
    public static final String EXTRA_CONTAINER_ID = "veil_shortcut_container_id";
    public static final String EXTRA_STANDALONE = "veil_shortcut_standalone";

    private VeilGeckoPwaShortcutHelper() {}

    public static void promptAndCreate(
        final Context ctx,
        final boolean dark,
        final String pageUrl,
        final String pageTitle,
        final VeilGeckoContainer container
    ) {
        if (ctx == null || TextUtils.isEmpty(pageUrl)) return;
        final String cid = container != null ? container.id : VeilGeckoContainer.DEFAULT_ID;
        final String cLabel = container != null ? container.label : "默认环境";
        final int cColor = parseColorSafe(container != null ? container.color : null, AcidTheme.accent(dark));

        String initialTitle = !TextUtils.isEmpty(pageTitle) ? pageTitle.trim() : VeilGeckoUrlUtils.extractDisplayHost(pageUrl);
        if (initialTitle.length() > 36) initialTitle = initialTitle.substring(0, 36);

        final Bitmap[] fetchedIcon = new Bitmap[] { makeFallbackIcon(initialTitle, cColor) };

        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);

        LinearLayout previewRow = new LinearLayout(ctx);
        previewRow.setOrientation(LinearLayout.HORIZONTAL);
        previewRow.setGravity(Gravity.CENTER_VERTICAL);

        final ImageView ivPreview = new ImageView(ctx);
        ivPreview.setImageBitmap(fetchedIcon[0]);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(AcidTheme.dp(ctx, 44), AcidTheme.dp(ctx, 44));
        ivLp.rightMargin = AcidTheme.dp(ctx, 12);
        previewRow.addView(ivPreview, ivLp);

        LinearLayout infoCol = new LinearLayout(ctx);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        TextView tvBind = new TextView(ctx);
        tvBind.setText(AcidLocale.tr("绑定容器: ") + AcidLocale.tr(cLabel));
        tvBind.setTextColor(cColor);
        tvBind.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        infoCol.addView(tvBind);

        TextView tvHost = new TextView(ctx);
        tvHost.setText(VeilGeckoUrlUtils.extractDisplayHost(pageUrl));
        tvHost.setTextColor(AcidTheme.muted(dark));
        tvHost.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        infoCol.addView(tvHost);
        previewRow.addView(infoCol);
        body.addView(previewRow);

        final EditText etName = new EditText(ctx);
        etName.setSingleLine(true);
        etName.setText(initialTitle);
        etName.setTextColor(AcidTheme.text(dark));
        etName.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        etName.setPadding(AcidTheme.dp(ctx, 12), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 12), AcidTheme.dp(ctx, 10));
        etName.setBackground(AcidTheme.pillBg(ctx, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL));
        LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        etLp.topMargin = AcidTheme.dp(ctx, 12);
        body.addView(etName, etLp);

        final CheckBox cbStandalone = new CheckBox(ctx);
        cbStandalone.setText(AcidLocale.tr("独立应用模式（PWA 沉浸全屏，隐藏地址栏）"));
        cbStandalone.setTextColor(AcidTheme.text(dark));
        cbStandalone.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        cbStandalone.setChecked(false);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        );
        cbLp.topMargin = AcidTheme.dp(ctx, 10);
        body.addView(cbStandalone, cbLp);

        // Background fetch favicon for crisp launcher icon
        AcidAsync.io(new Runnable() {
            @Override
            public void run() {
                final Bitmap bmp = fetchFaviconBitmap(pageUrl);
                if (bmp != null) {
                    AcidAsync.main(new Runnable() {
                        @Override
                        public void run() {
                            fetchedIcon[0] = bmp;
                            ivPreview.setImageBitmap(bmp);
                        }
                    });
                }
            }
        });

        new AcidDialog(ctx, dark)
            .setTitle("添加到桌面 (PWA)")
            .setCustomView(body)
            .setNegativeButton("取消", null)
            .setPositiveButton("添加桌面图标", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    String title = etName.getText() != null ? etName.getText().toString().trim() : "";
                    if (title.isEmpty()) title = VeilGeckoUrlUtils.extractDisplayHost(pageUrl);
                    boolean ok = pinShortcut(ctx, title, pageUrl, cid, cbStandalone.isChecked(), fetchedIcon[0]);
                    if (ok) {
                        AcidFeedback.info(ctx, AcidLocale.tr("已发送桌面快捷方式创建请求"));
                    } else {
                        AcidFeedback.error(ctx, AcidLocale.tr("当前系统桌面不支持固定快捷方式"));
                    }
                    return true;
                }
            })
            .show();
    }

    private static boolean pinShortcut(
        Context ctx,
        String title,
        String url,
        String containerId,
        boolean standalone,
        Bitmap iconBmp
    ) {
        Intent launch = new Intent(ctx, VeilGeckoActivity.class);
        launch.setAction(Intent.ACTION_VIEW);
        launch.setData(Uri.parse(url));
        launch.putExtra(EXTRA_URL, url);
        launch.putExtra(EXTRA_CONTAINER_ID, containerId);
        launch.putExtra(EXTRA_STANDALONE, standalone);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ShortcutManager sm = ctx.getSystemService(ShortcutManager.class);
            if (sm != null && sm.isRequestPinShortcutSupported()) {
                String shortcutId = "veil_pwa_" + Math.abs((url + "|" + containerId).hashCode());
                ShortcutInfo.Builder b = new ShortcutInfo.Builder(ctx, shortcutId)
                    .setShortLabel(title)
                    .setLongLabel(title)
                    .setIntent(launch);
                if (iconBmp != null) {
                    b.setIcon(Icon.createWithBitmap(iconBmp));
                }
                return sm.requestPinShortcut(b.build(), null);
            }
            return false;
        } else {
            Intent add = new Intent("com.android.launcher.action.INSTALL_SHORTCUT");
            add.putExtra(Intent.EXTRA_SHORTCUT_INTENT, launch);
            add.putExtra(Intent.EXTRA_SHORTCUT_NAME, title);
            if (iconBmp != null) {
                add.putExtra(Intent.EXTRA_SHORTCUT_ICON, Bitmap.createScaledBitmap(iconBmp, 128, 128, true));
            }
            ctx.sendBroadcast(add);
            return true;
        }
    }

    private static Bitmap fetchFaviconBitmap(String pageUrl) {
        HttpURLConnection conn = null;
        try {
            Uri u = Uri.parse(pageUrl);
            String origin = u.getScheme() + "://" + u.getAuthority();
            URL iconUrl = new URL(origin + "/favicon.ico");
            conn = (HttpURLConnection) iconUrl.openConnection();
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(3500);
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() == 200) {
                try (InputStream is = conn.getInputStream()) {
                    Bitmap bmp = BitmapFactory.decodeStream(is);
                    if (bmp != null && bmp.getWidth() >= 16) return bmp;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static Bitmap makeFallbackIcon(String title, int bgColor) {
        int size = 128;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(bgColor);
        canvas.drawRoundRect(new RectF(0, 0, size, size), 28, 28, p);
        Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        tp.setColor(Color.WHITE);
        tp.setTextSize(56f);
        tp.setTextAlign(Paint.Align.CENTER);
        String ch = (!TextUtils.isEmpty(title)) ? title.substring(0, 1).toUpperCase() : "V";
        Paint.FontMetrics fm = tp.getFontMetrics();
        float y = size / 2f - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(ch, size / 2f, y, tp);
        return bmp;
    }

    private static int parseColorSafe(String hex, int fallback) {
        if (TextUtils.isEmpty(hex)) return fallback;
        try {
            return Color.parseColor(hex.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }
}
