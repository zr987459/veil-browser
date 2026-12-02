package com.ziro.veil.gecko;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.widget.SwitchCompat;

import com.acid.browser.AcidBottomSheetView;
import com.acid.browser.AcidFeedback;
import com.acid.browser.AcidIcons;
import com.acid.browser.AcidLocale;
import com.acid.browser.AcidTheme;
import com.acid.browser.AcidWidgets;

import org.mozilla.geckoview.WebExtension;

import java.util.List;

/**
 * Veil-styled Extension Center built on {@link AcidBottomSheetView} for GeckoView:
 * - Installed WebExtensions (popup/options action, enable/disable, uninstall)
 * - Curated Featured Add-ons 1-click XPI install
 * - Local .xpi file import & custom .xpi URL install
 */
public class VeilGeckoExtensionsSheet extends AcidBottomSheetView {

    public interface Actions {
        void onPickLocalXpi();
        void onOpenAmoStore();
    }

    private final VeilGeckoExtensionManager extManager;
    private final Actions actions;

    private final VeilGeckoExtensionManager.Listener extListener = new VeilGeckoExtensionManager.Listener() {
        @Override
        public void onExtensionsChanged() {
            if (isShowing()) {
                refreshActivePage();
            }
        }
    };

    public VeilGeckoExtensionsSheet(
        @NonNull Context context,
        @NonNull VeilGeckoExtensionManager extManager,
        @NonNull Actions actions
    ) {
        super(context);
        this.extManager = extManager;
        this.actions = actions;
        setRootPage(buildRootPage());
    }

    @Override
    protected void onResetToRootPage() {
        setRootPage(buildRootPage());
    }

    @Override
    public void show() {
        extManager.addListener(extListener);
        setRootPage(buildRootPage());
        super.show();
    }

    @Override
    public void dismiss() {
        extManager.removeListener(extListener);
        super.dismiss();
    }

    private SheetPage buildRootPage() {
        return new SheetPage("Firefox 扩展中心", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                final Context ctx = getContext();
                final boolean dark = mIsDarkMode;
                final int accent = AcidTheme.accent(dark);

                // Hero Card
                LinearLayout hero = AcidWidgets.heroCard(ctx, dark, accent);
                LinearLayout heroRow = new LinearLayout(ctx);
                heroRow.setOrientation(LinearLayout.HORIZONTAL);
                heroRow.setGravity(Gravity.CENTER_VERTICAL);

                TextView heroTitle = new TextView(ctx);
                heroTitle.setText(AcidLocale.tr("GeckoView 原生 WebExtension 引擎"));
                heroTitle.setTextColor(AcidTheme.text(dark));
                heroTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_HERO);
                heroTitle.setTypeface(Typeface.DEFAULT_BOLD);
                heroRow.addView(heroTitle, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ));

                TextView amoBtn = new TextView(ctx);
                amoBtn.setText(AcidLocale.tr("AMO 商店"));
                amoBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                amoBtn.setTypeface(Typeface.DEFAULT_BOLD);
                amoBtn.setTextColor(AcidTheme.onColor(accent));
                amoBtn.setBackground(AcidTheme.interactiveBg(
                    ctx, accent, AcidTheme.adjustPressFill(accent, dark), 0, AcidTheme.RADIUS_PILL
                ));
                amoBtn.setPadding(AcidTheme.dp(ctx, 11), AcidTheme.dp(ctx, 5), AcidTheme.dp(ctx, 11), AcidTheme.dp(ctx, 5));
                amoBtn.setOnClickListener(new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dismiss();
                        actions.onOpenAmoStore();
                    }
                });
                heroRow.addView(amoBtn);
                hero.addView(heroRow);

                TextView heroSub = new TextView(ctx);
                heroSub.setText(AcidLocale.tr("支持官方 .xpi 安装、扩展 Popup 弹窗、Tampermonkey 油猴脚本与容器上下文隔离。"));
                heroSub.setTextColor(AcidTheme.muted(dark));
                heroSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                heroSub.setPadding(0, AcidTheme.dp(ctx, 5), 0, 0);
                hero.addView(heroSub);
                container.addView(hero);

                // Installed Extensions
                List<WebExtension> installed = extManager.getUserExtensions();
                container.addView(AcidWidgets.sectionHeader(
                    ctx, dark, AcidLocale.tr("已安装扩展") + " (" + installed.size() + ")"
                ));
                if (installed.isEmpty()) {
                    LinearLayout empty = AcidWidgets.contentCard(ctx, dark);
                    TextView tv = new TextView(ctx);
                    tv.setText(AcidLocale.tr("暂无已安装扩展，点击下方精选推荐或浏览 Firefox AMO 即可一键直装。"));
                    tv.setTextColor(AcidTheme.muted(dark));
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
                    empty.addView(tv);
                    container.addView(empty);
                } else {
                    for (WebExtension ext : installed) {
                        container.addView(buildInstalledCard(ctx, dark, accent, ext));
                    }
                }

                // Featured Add-ons
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "精选推荐 · 官方 XPI 一键直装"));
                for (VeilGeckoExtensionManager.FeaturedAddon addon : VeilGeckoExtensionManager.FEATURED_ADDONS) {
                    container.addView(buildFeaturedCard(ctx, dark, accent, addon));
                }

                // Custom URL / Local .xpi import
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "本地导入 / 自定义 .xpi URL"));
                LinearLayout customCard = AcidWidgets.contentCard(ctx, dark);

                final EditText urlInput = new EditText(ctx);
                urlInput.setSingleLine(true);
                urlInput.setHint("https://addons.mozilla.org/.../latest.xpi");
                urlInput.setHintTextColor(AcidTheme.muted(dark));
                urlInput.setTextColor(AcidTheme.text(dark));
                urlInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
                urlInput.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8));
                urlInput.setBackground(AcidTheme.pillBg(
                    ctx, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL
                ));
                customCard.addView(urlInput);

                LinearLayout btnRow = new LinearLayout(ctx);
                btnRow.setOrientation(LinearLayout.HORIZONTAL);
                btnRow.setPadding(0, AcidTheme.dp(ctx, 10), 0, 0);

                TextView installUrlBtn = makePillButton(ctx, dark, "安装直链", accent, true);
                installUrlBtn.setOnClickListener(new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        String raw = urlInput.getText() != null ? urlInput.getText().toString().trim() : "";
                        if (raw.isEmpty()) {
                            AcidFeedback.error(ctx, AcidLocale.tr("请输入 .xpi 链接"));
                            return;
                        }
                        AcidTheme.hideKeyboard(VeilGeckoExtensionsSheet.this);
                        String slug = VeilGeckoUrlUtils.extractAmoSlug(raw);
                        String targetUrl = slug != null ? VeilGeckoUrlUtils.buildAmoLatestXpiUrl(slug) : raw;
                        extManager.installFromUrl(targetUrl, slug != null ? slug : "自定义扩展", true, null);
                    }
                });
                btnRow.addView(installUrlBtn, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ));

                TextView localBtn = makePillButton(ctx, dark, "导入本地 .xpi", AcidTheme.COLOR_BLUE, false);
                localBtn.setOnClickListener(new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dismiss();
                        actions.onPickLocalXpi();
                    }
                });
                LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                );
                lLp.leftMargin = AcidTheme.dp(ctx, 8);
                btnRow.addView(localBtn, lLp);
                customCard.addView(btnRow);
                container.addView(customCard);
            }
        });
    }

    private LinearLayout buildInstalledCard(
        final Context ctx,
        final boolean dark,
        final int accent,
        final WebExtension ext
    ) {
        LinearLayout card = AcidWidgets.contentCard(ctx, dark);

        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(ctx);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(AcidTheme.dp(ctx, 36), AcidTheme.dp(ctx, 36));
        iconLp.rightMargin = AcidTheme.dp(ctx, 10);
        icon.setBackground(AcidTheme.pillBg(ctx, AcidTheme.subtle(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL));
        VeilGeckoExtensionManager.loadExtensionIcon(ext, icon, AcidTheme.dp(ctx, 36));
        top.addView(icon, iconLp);

        LinearLayout info = new LinearLayout(ctx);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView nameTv = new TextView(ctx);
        String name = ext.metaData.name != null ? ext.metaData.name : ext.id;
        nameTv.setText(name + "  v" + ext.metaData.version);
        nameTv.setTextColor(AcidTheme.text(dark));
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        nameTv.setTypeface(Typeface.DEFAULT_BOLD);
        nameTv.setMaxLines(1);
        nameTv.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(nameTv);

        if (ext.metaData.description != null && !ext.metaData.description.isEmpty()) {
            TextView descTv = new TextView(ctx);
            descTv.setText(ext.metaData.description);
            descTv.setTextColor(AcidTheme.muted(dark));
            descTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
            descTv.setMaxLines(2);
            descTv.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(descTv);
        }
        top.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        SwitchCompat toggle = new SwitchCompat(ctx);
        toggle.setChecked(ext.metaData.enabled);
        toggle.setOnCheckedChangeListener((btn, checked) -> extManager.setExtensionEnabled(ext, checked));
        top.addView(toggle);
        card.addView(top);

        LinearLayout actionsRow = new LinearLayout(ctx);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.END);
        actionsRow.setPadding(0, AcidTheme.dp(ctx, 10), 0, 0);

        boolean hasActionOrOptions = extManager.getDefaultAction(ext.id) != null
            || (ext.metaData.optionsPageUrl != null && !ext.metaData.optionsPageUrl.isEmpty());
        if (ext.metaData.enabled) {
            TextView openBtn = makePillButton(
                ctx, dark, hasActionOrOptions ? "打开面板 / 设置" : "触发扩展", accent, false
            );
            openBtn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismiss();
                    extManager.triggerExtension(ext);
                }
            });
            LinearLayout.LayoutParams oLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            oLp.rightMargin = AcidTheme.dp(ctx, 8);
            actionsRow.addView(openBtn, oLp);
        }

        TextView uninstallBtn = makePillButton(ctx, dark, "卸载", AcidTheme.COLOR_RED, false);
        uninstallBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                extManager.uninstallExtension(ext);
            }
        });
        actionsRow.addView(uninstallBtn);
        card.addView(actionsRow);
        return card;
    }

    private LinearLayout buildFeaturedCard(
        final Context ctx,
        final boolean dark,
        final int accent,
        final VeilGeckoExtensionManager.FeaturedAddon addon
    ) {
        LinearLayout card = AcidWidgets.contentCard(ctx, dark);
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = new TextView(ctx);
        badge.setText(addon.badge);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(accent);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(AcidTheme.pillBg(
            ctx, AcidTheme.softTint(accent, dark ? 42 : 24), accent, AcidTheme.RADIUS_CONTROL
        ));
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(AcidTheme.dp(ctx, 38), AcidTheme.dp(ctx, 38));
        bLp.rightMargin = AcidTheme.dp(ctx, 10);
        row.addView(badge, bLp);

        LinearLayout info = new LinearLayout(ctx);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView titleTv = new TextView(ctx);
        titleTv.setText(addon.title);
        titleTv.setTextColor(AcidTheme.text(dark));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        info.addView(titleTv);

        TextView descTv = new TextView(ctx);
        descTv.setText(addon.description);
        descTv.setTextColor(AcidTheme.muted(dark));
        descTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        info.addView(descTv);
        row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final boolean installed = extManager.isSlugInstalled(addon.slug);
        final TextView btn = makePillButton(
            ctx, dark, installed ? "已安装" : "安装",
            installed ? AcidTheme.muted(dark) : accent, !installed
        );
        if (!installed) {
            btn.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    btn.setEnabled(false);
                    btn.setText(AcidLocale.tr("安装中"));
                    extManager.installFromUrl(addon.getXpiUrl(), addon.title, true, new Runnable() {
                        @Override
                        public void run() {
                            btn.setEnabled(true);
                            refreshActivePage();
                        }
                    });
                }
            });
        }
        row.addView(btn);
        card.addView(row);
        return card;
    }

    private static TextView makePillButton(
        Context ctx,
        boolean dark,
        String label,
        int color,
        boolean solid
    ) {
        TextView tv = new TextView(ctx);
        tv.setText(AcidLocale.tr(label));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(AcidTheme.dp(ctx, 12), AcidTheme.dp(ctx, 7), AcidTheme.dp(ctx, 12), AcidTheme.dp(ctx, 7));
        if (solid) {
            tv.setTextColor(AcidTheme.onColor(color));
            tv.setBackground(AcidTheme.interactiveBg(
                ctx, color, AcidTheme.adjustPressFill(color, dark), 0, AcidTheme.RADIUS_CONTROL
            ));
        } else {
            tv.setTextColor(color);
            tv.setBackground(AcidTheme.interactiveBg(
                ctx,
                AcidTheme.softTint(color, dark ? 34 : 18),
                AcidTheme.rowPressed(dark),
                AcidTheme.softTint(color, dark ? 75 : 55),
                AcidTheme.RADIUS_CONTROL
            ));
        }
        return tv;
    }
}
