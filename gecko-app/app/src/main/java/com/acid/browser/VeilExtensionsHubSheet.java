package com.acid.browser;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Space;
import android.widget.Switch;
import android.widget.TextView;

import com.ziro.veil.gecko.VeilGeckoExtensionManager;
import com.ziro.veil.gecko.VeilGeckoUrlUtils;

import org.mozilla.geckoview.WebExtension;

import java.util.ArrayList;
import java.util.List;

/**
 * High-polish Extensions Hub &amp; Tools Center ("扩展应用中心") built on {@link AcidBottomSheetView}.
 *
 * <p>Organized into three clean sections:
 * <ol>
 *   <li>Top: Installed Chrome/Edge extensions grid + active-page userscripts &amp; GM menu command capsules;</li>
 *   <li>Middle: 4-column Quick Tools grid (Extension Manager, Userscripts, Find in Page, Add to Home,
 *       Containers, Privacy &amp; Perms, Proxy Subscriptions, Zero-CDN DevTools);</li>
 *   <li>Bottom: Extension &amp; Userscript Stores (Chrome Web Store, Edge Add-ons, Greasy Fork, ScriptCat).</li>
 * </ol>
 */
public class VeilExtensionsHubSheet extends AcidBottomSheetView {

    public interface HubActionListener {
        String getCurrentUrl();
        String getCurrentContainerId();
        boolean isCurrentStealth();
        void onOpenUrl(String url);
        void onOpenUrlInContainer(String url, String containerId);
        void onOpenUserscripts();
        void onRunUserscript(UserscriptMeta meta);
        void onQueryUserscriptCommands(UserscriptManager.MenuCommandsCallback cb);
        void onRunUserscriptCommand(UserscriptManager.MenuCommand cmd);
        void onFindInPage();
        void onAddToHomeScreen();
        void onOpenContainers();
        void onOpenPrivacyCenter();
        void onOpenProxySubscriptions();
        void onToggleDevTools();
        void onRequestImportLocalExtension();
        void onExtensionsChanged();
    }

    private final VeilExtensionManager mExtManager;
    private final VeilExtensionRuntime mExtRuntime;
    private final UserscriptManager mUserscriptManager;
    private final VeilContainerManager mContainerManager;
    private final HubActionListener mListener;
    private VeilGeckoExtensionManager mGeckoExtManager;

    public void setGeckoExtensionManager(VeilGeckoExtensionManager geckoExtManager) {
        mGeckoExtManager = geckoExtManager;
        if (mGeckoExtManager != null) {
            mGeckoExtManager.addListener(new VeilGeckoExtensionManager.Listener() {
                @Override
                public void onExtensionsChanged() {
                    if (isShowing()) {
                        refreshActivePage();
                    }
                }
            });
        }
    }

    public VeilExtensionsHubSheet(
        Context context,
        VeilExtensionManager extManager,
        VeilExtensionRuntime extRuntime,
        UserscriptManager userscriptManager,
        VeilContainerManager containerManager,
        HubActionListener listener
    ) {
        super(context);
        mExtManager = extManager;
        mExtRuntime = extRuntime;
        mUserscriptManager = userscriptManager;
        mContainerManager = containerManager;
        mListener = listener;
        setRootPage(buildHubPage());
    }

    @Override
    protected void onResetToRootPage() {
        setRootPage(buildHubPage());
    }

    @Override
    public void show() {
        if (getPageDepth() == 0) {
            setRootPage(buildHubPage());
        } else {
            refreshActivePage();
        }
        super.show();
    }

    public void renderContent() {
        setRootPage(buildHubPage());
    }

    // =========================================================================
    // LEVEL 1: Extensions Hub Root Page
    // =========================================================================

    private SheetPage buildHubPage() {
        final boolean en = AcidLocale.isEn();
        return new SheetPage(en ? "Extensions Hub" : "扩展应用中心", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                final Context ctx = getContext();

                // -----------------------------------------------------------------
                // Section 1: Installed Extensions + Active Page Userscript Pills
                // -----------------------------------------------------------------
                container.addView(AcidWidgets.sectionHeader(
                    ctx, mIsDarkMode, en ? "Extensions" : "扩展应用"
                ));

                List<WebExtension> geckoExts = mGeckoExtManager != null
                    ? mGeckoExtManager.getUserExtensions()
                    : new ArrayList<WebExtension>();
                List<VeilExtensionManager.ExtensionRecord> exts = mExtManager != null
                    ? mExtManager.listExtensions()
                    : new ArrayList<VeilExtensionManager.ExtensionRecord>();

                if (!geckoExts.isEmpty()) {
                    buildGeckoExtensionsGrid(ctx, container, geckoExts, en);
                }
                if (!exts.isEmpty()) {
                    buildInstalledExtensionsGrid(ctx, container, exts);
                }
                if (geckoExts.isEmpty() && exts.isEmpty()) {
                    container.addView(buildEmptyExtensionsCard(ctx, en));
                }
                if (mGeckoExtManager != null) {
                    buildFeaturedGeckoAddonsStrip(ctx, container, en);
                }

                // Active-page running userscripts & GM_registerMenuCommand pills
                final LinearLayout usStripHost = new LinearLayout(ctx);
                usStripHost.setOrientation(LinearLayout.VERTICAL);
                container.addView(usStripHost);
                populateActiveUserscriptPills(ctx, usStripHost, en);

                // -----------------------------------------------------------------
                // Section 2: Quick Tools (4-column grid, 8 tools)
                // -----------------------------------------------------------------
                container.addView(AcidWidgets.sectionHeader(
                    ctx, mIsDarkMode, en ? "Quick Tools" : "常用工具"
                ));
                buildQuickToolsGrid(ctx, container, en);

                // -----------------------------------------------------------------
                // Section 3: Extension Stores (4-column store cards)
                // -----------------------------------------------------------------
                container.addView(AcidWidgets.sectionHeader(
                    ctx, mIsDarkMode, en ? "Extension Stores" : "扩展商店"
                ));
                buildStoresGrid(ctx, container, en);
            }
        }).withAction(AcidIcons.ICON_PLUS, en ? "Install" : "安装", new OnClickListener() {
            @Override
            public void onClick(View v) {
                showStoreUrlInstallDialog();
            }
        });
    }

    private View buildEmptyExtensionsCard(Context ctx, boolean en) {
        LinearLayout card = AcidWidgets.contentCard(ctx, mIsDarkMode);
        TextView hint = new TextView(ctx);
        if (mGeckoExtManager != null) {
            hint.setText(en
                ? "No Firefox extensions installed yet. Browse Firefox AMO or import a local .xpi package."
                : "暂未安装 Firefox 扩展，可从下方 Firefox 商店一键安装或导入本地 .xpi 扩展包");
        } else {
            hint.setText(en
                ? "No extensions installed yet. Browse a store or import a local extension package."
                : "暂未安装扩展，可从下方商店安装或导入本地扩展包");
        }
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        hint.setTextColor(AcidTheme.muted(mIsDarkMode));
        card.addView(hint);

        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, AcidTheme.dp(ctx, 10), 0, 0);

        row.addView(buildPillBtn(ctx, en ? "Firefox AMO" : "Firefox 商店", true, new OnClickListener() {
            @Override
            public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onOpenUrl("https://addons.mozilla.org/firefox/");
            }
        }));
        row.addView(buildPillBtn(ctx, en ? "Import .xpi" : "导入本地 .xpi", false, new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mListener != null) mListener.onRequestImportLocalExtension();
            }
        }));
        row.addView(buildPillBtn(ctx, en ? "Userscripts" : "装油猴脚本", false, new OnClickListener() {
            @Override
            public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onOpenUserscripts();
            }
        }));

        hsv.addView(row);
        card.addView(hsv);
        return card;
    }

    private void buildGeckoExtensionsGrid(
        final Context ctx,
        LinearLayout container,
        List<WebExtension> exts,
        final boolean en
    ) {
        int cols = 4;
        int rows = (exts.size() + cols - 1) / cols;
        for (int r = 0; r < rows; r++) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, AcidTheme.dp(ctx, 4), 0, AcidTheme.dp(ctx, 4));
            for (int c = 0; c < cols; c++) {
                int idx = r * cols + c;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (c > 0) lp.leftMargin = AcidTheme.dp(ctx, 6);
                if (idx < exts.size()) {
                    row.addView(buildGeckoExtensionTile(ctx, exts.get(idx), en), lp);
                } else {
                    row.addView(new Space(ctx), lp);
                }
            }
            container.addView(row);
        }
    }

    private View buildGeckoExtensionTile(final Context ctx, final WebExtension ext, final boolean en) {
        final LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setPadding(AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 8));
        tile.setBackground(AcidTheme.interactiveBg(
            ctx,
            AcidTheme.menuItemBg(mIsDarkMode),
            AcidTheme.rowPressed(mIsDarkMode),
            AcidTheme.border(mIsDarkMode),
            AcidTheme.RADIUS_CONTROL
        ));
        boolean enabled = ext.metaData != null && ext.metaData.enabled;
        tile.setAlpha(enabled ? 1f : 0.52f);

        ImageView iv = new ImageView(ctx);
        int iconPx = AcidTheme.dp(ctx, 34);
        iv.setLayoutParams(new LinearLayout.LayoutParams(iconPx, iconPx));
        VeilGeckoExtensionManager.loadExtensionIcon(ext, iv, iconPx);
        tile.addView(iv);

        TextView label = new TextView(ctx);
        String extName = (ext.metaData != null && ext.metaData.name != null) ? ext.metaData.name : ext.id;
        label.setText(extName);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_MICRO);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setTextColor(AcidTheme.text(mIsDarkMode));
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lLp.topMargin = AcidTheme.dp(ctx, 6);
        tile.addView(label, lLp);

        tile.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                closeEntireModalFlow();
                if (mGeckoExtManager != null) {
                    mGeckoExtManager.triggerExtension(ext);
                }
            }
        });
        tile.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (mGeckoExtManager == null) return true;
                List<AcidContextMenu.ActionItem> items = new ArrayList<AcidContextMenu.ActionItem>();
                final boolean curEnabled = ext.metaData != null && ext.metaData.enabled;
                items.add(new AcidContextMenu.ActionItem(
                    AcidIcons.ICON_CHECK,
                    curEnabled ? (en ? "Disable" : "停用扩展") : (en ? "Enable" : "启用扩展"),
                    new Runnable() {
                        @Override
                        public void run() {
                            mGeckoExtManager.setExtensionEnabled(ext, !curEnabled);
                        }
                    }
                ));
                items.add(new AcidContextMenu.ActionItem(
                    AcidIcons.ICON_TRASH,
                    en ? "Uninstall" : "卸载扩展",
                    true,
                    new Runnable() {
                        @Override
                        public void run() {
                            mGeckoExtManager.uninstallExtension(ext);
                        }
                    }
                ));
                AcidContextMenu.showForAnchor(ctx, tile, mIsDarkMode, extName, items);
                return true;
            }
        });
        return tile;
    }

    private void buildFeaturedGeckoAddonsStrip(final Context ctx, LinearLayout container, boolean en) {
        if (mGeckoExtManager == null) return;
        List<VeilGeckoExtensionManager.FeaturedAddon> missing = new ArrayList<VeilGeckoExtensionManager.FeaturedAddon>();
        for (VeilGeckoExtensionManager.FeaturedAddon addon : VeilGeckoExtensionManager.FEATURED_ADDONS) {
            if (!mGeckoExtManager.isSlugInstalled(addon.slug)) {
                missing.add(addon);
            }
        }
        if (missing.isEmpty()) return;

        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, AcidTheme.dp(ctx, 6), 0, AcidTheme.dp(ctx, 2));
        for (final VeilGeckoExtensionManager.FeaturedAddon addon : missing) {
            row.addView(buildPillBtn(ctx, "+ " + addon.title, false, new OnClickListener() {
                @Override
                public void onClick(View v) {
                    mGeckoExtManager.installFromUrl(addon.getXpiUrl(), addon.title, true, new Runnable() {
                        @Override
                        public void run() {
                            if (isShowing()) refreshActivePage();
                        }
                    });
                }
            }));
        }
        hsv.addView(row);
        container.addView(hsv);
    }

    private void buildInstalledExtensionsGrid(
        final Context ctx,
        LinearLayout container,
        List<VeilExtensionManager.ExtensionRecord> exts
    ) {
        int cols = 4;
        int rows = (exts.size() + cols - 1) / cols;
        for (int r = 0; r < rows; r++) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, AcidTheme.dp(ctx, 4), 0, AcidTheme.dp(ctx, 4));
            for (int c = 0; c < cols; c++) {
                int idx = r * cols + c;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (c > 0) lp.leftMargin = AcidTheme.dp(ctx, 6);
                if (idx < exts.size()) {
                    row.addView(buildExtensionAppTile(ctx, exts.get(idx)), lp);
                } else {
                    row.addView(new Space(ctx), lp);
                }
            }
            container.addView(row);
        }
    }

    private View buildExtensionAppTile(final Context ctx, final VeilExtensionManager.ExtensionRecord rec) {
        final LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setPadding(AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 8));
        tile.setBackground(AcidTheme.interactiveBg(
            ctx,
            AcidTheme.menuItemBg(mIsDarkMode),
            AcidTheme.rowPressed(mIsDarkMode),
            AcidTheme.border(mIsDarkMode),
            AcidTheme.RADIUS_CONTROL
        ));
        tile.setAlpha(rec.enabled ? 1f : 0.52f);

        View icon = VeilExtensionPopupDialog.buildExtensionIconView(ctx, mExtManager, rec, 34, mIsDarkMode);
        tile.addView(icon);

        TextView label = new TextView(ctx);
        label.setText(rec.name);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_MICRO);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setTextColor(AcidTheme.text(mIsDarkMode));
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lLp.topMargin = AcidTheme.dp(ctx, 6);
        tile.addView(label, lLp);

        tile.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                openExtensionPopup(rec);
            }
        });
        tile.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                showExtensionContextMenu(tile, rec);
                return true;
            }
        });
        return tile;
    }

    private void openExtensionPopup(VeilExtensionManager.ExtensionRecord rec) {
        String cid = mListener != null ? mListener.getCurrentContainerId() : VeilContainerManager.DEFAULT_CONTAINER_ID;
        VeilExtensionPopupDialog.show(
            getContext(),
            mExtManager,
            mExtRuntime,
            mContainerManager,
            rec,
            cid,
            mIsDarkMode,
            new VeilExtensionPopupDialog.ExtensionActionCallbacks() {
                @Override
                public void onOpenUrlInContainer(String url, String containerId) {
                    closeEntireModalFlow();
                    if (mListener != null) mListener.onOpenUrlInContainer(url, containerId);
                }

                @Override
                public void onExtensionStateChanged() {
                    refreshActivePage();
                    if (mListener != null) mListener.onExtensionsChanged();
                }
            }
        );
    }

    private void showExtensionContextMenu(View anchor, final VeilExtensionManager.ExtensionRecord rec) {
        final Context ctx = getContext();
        final boolean en = AcidLocale.isEn();
        List<AcidContextMenu.ActionItem> items = new ArrayList<AcidContextMenu.ActionItem>();
        items.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_INFO, en ? "Details & Compatibility" : "详情与兼容性", new Runnable() {
            @Override
            public void run() {
                VeilExtensionPopupDialog.showDetailDialog(ctx, mExtManager, rec, mIsDarkMode,
                    new VeilExtensionPopupDialog.ExtensionActionCallbacks() {
                        @Override public void onOpenUrlInContainer(String url, String cid) {}
                        @Override public void onExtensionStateChanged() {
                            refreshActivePage();
                            if (mListener != null) mListener.onExtensionsChanged();
                        }
                    });
            }
        }));
        items.add(new AcidContextMenu.ActionItem(
            AcidIcons.ICON_CHECK,
            rec.enabled ? (en ? "Disable" : "停用扩展") : (en ? "Enable" : "启用扩展"),
            new Runnable() {
                @Override
                public void run() {
                    mExtManager.setExtensionEnabled(rec.id, !rec.enabled);
                    refreshActivePage();
                    if (mListener != null) mListener.onExtensionsChanged();
                }
            }
        ));
        items.add(new AcidContextMenu.ActionItem(
            AcidIcons.ICON_STEALTH,
            rec.allowInStealth
                ? (en ? "Disallow in Stealth" : "设为隐身容器隔离")
                : (en ? "Allow in Stealth" : "允许隐身容器运行"),
            new Runnable() {
                @Override
                public void run() {
                    mExtManager.setExtensionAllowInStealth(rec.id, !rec.allowInStealth);
                    refreshActivePage();
                    if (mListener != null) mListener.onExtensionsChanged();
                }
            }
        ));
        items.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_TRASH, en ? "Uninstall" : "卸载扩展", true, new Runnable() {
            @Override
            public void run() {
                mExtManager.uninstallExtension(rec.id);
                AcidFeedback.info(ctx, (en ? "Uninstalled " : "已卸载「") + rec.name + (en ? "" : "」"));
                refreshActivePage();
                if (mListener != null) mListener.onExtensionsChanged();
            }
        }));
        AcidContextMenu.showForAnchor(ctx, anchor, mIsDarkMode, rec.name, items);
    }

    private void populateActiveUserscriptPills(final Context ctx, final LinearLayout host, final boolean en) {
        if (mUserscriptManager == null || mListener == null) return;
        final String curUrl = mListener.getCurrentUrl();
        final boolean stealth = mListener.isCurrentStealth();
        final List<UserscriptMeta> activeScripts = mUserscriptManager.getApplicableScripts(curUrl, stealth);

        mListener.onQueryUserscriptCommands(new UserscriptManager.MenuCommandsCallback() {
            @Override
            public void onCommands(List<UserscriptManager.MenuCommand> commands) {
                boolean hasCmds = commands != null && !commands.isEmpty();
                if (activeScripts.isEmpty() && !hasCmds) return;

                host.removeAllViews();
                TextView sub = new TextView(ctx);
                sub.setText(en ? "Active Userscripts & Commands on This Page" : "当前页运行中的油猴脚本与菜单命令");
                sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_MICRO);
                sub.setTypeface(Typeface.DEFAULT_BOLD);
                sub.setTextColor(AcidTheme.muted(mIsDarkMode));
                sub.setPadding(AcidTheme.dp(ctx, 2), AcidTheme.dp(ctx, 10), 0, AcidTheme.dp(ctx, 4));
                host.addView(sub);

                HorizontalScrollView hsv = new HorizontalScrollView(ctx);
                hsv.setHorizontalScrollBarEnabled(false);
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);

                if (hasCmds) {
                    for (final UserscriptManager.MenuCommand cmd : commands) {
                        row.addView(buildPillBtn(ctx, "⚡ " + cmd.title, true, new OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                closeEntireModalFlow();
                                mListener.onRunUserscriptCommand(cmd);
                            }
                        }));
                    }
                }
                for (final UserscriptMeta meta : activeScripts) {
                    row.addView(buildPillBtn(ctx, "🐒 " + meta.name, false, new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            closeEntireModalFlow();
                            mListener.onRunUserscript(meta);
                        }
                    }));
                }
                hsv.addView(row);
                host.addView(hsv);
            }
        });
    }

    private void buildQuickToolsGrid(Context ctx, LinearLayout container, final boolean en) {
        final List<ToolItem> tools = new ArrayList<ToolItem>();
        tools.add(new ToolItem(AcidIcons.ICON_EXTENSION, en ? "Manage" : "扩展管理", new OnClickListener() {
            @Override public void onClick(View v) { pushPage(buildManageExtensionsPage()); }
        }));
        tools.add(new ToolItem(AcidIcons.ICON_FILE, en ? "Userscripts" : "油猴脚本", new OnClickListener() {
            @Override public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onOpenUserscripts();
            }
        }));
        tools.add(new ToolItem(AcidIcons.ICON_SEARCH, en ? "Find in Page" : "网页查找", new OnClickListener() {
            @Override public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onFindInPage();
            }
        }));
        tools.add(new ToolItem(AcidIcons.ICON_ADD_TO_HOME, en ? "Add to Home" : "添加到主屏幕", new OnClickListener() {
            @Override public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onAddToHomeScreen();
            }
        }));
        tools.add(new ToolItem(AcidIcons.ICON_CONTAINER, en ? "Containers" : "容器管理", new OnClickListener() {
            @Override public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onOpenContainers();
            }
        }));
        tools.add(new ToolItem(AcidIcons.ICON_PRIVACY, en ? "Privacy" : "隐私与权限", new OnClickListener() {
            @Override public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onOpenPrivacyCenter();
            }
        }));
        tools.add(new ToolItem(AcidIcons.ICON_PROXY_SUB, en ? "Proxy Nodes" : "代理订阅", new OnClickListener() {
            @Override public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onOpenProxySubscriptions();
            }
        }));
        tools.add(new ToolItem(AcidIcons.ICON_DEVTOOLS, "DevTools", new OnClickListener() {
            @Override public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onToggleDevTools();
            }
        }));

        renderToolGridRows(ctx, container, tools, AcidTheme.icon(mIsDarkMode));
    }

    private void buildStoresGrid(final Context ctx, LinearLayout container, boolean en) {
        List<ToolItem> stores = new ArrayList<ToolItem>();
        stores.add(new ToolItem(AcidIcons.ICON_EXTENSION, en ? "Firefox AMO" : "Firefox 商店", 0xFFFF7139, new OnClickListener() {
            @Override public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onOpenUrl("https://addons.mozilla.org/firefox/");
            }
        }));
        stores.add(new ToolItem(AcidIcons.ICON_STORE, "Greasy Fork", 0xFF10B981, new OnClickListener() {
            @Override public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onOpenUrl(AcidLocale.isEn() ? "https://greasyfork.org/en" : "https://greasyfork.org/zh-CN");
            }
        }));
        stores.add(new ToolItem(AcidIcons.ICON_STORE, "ScriptCat", 0xFF6366F1, new OnClickListener() {
            @Override public void onClick(View v) {
                closeEntireModalFlow();
                if (mListener != null) mListener.onOpenUrl("https://scriptcat.org/");
            }
        }));
        stores.add(new ToolItem(AcidIcons.ICON_FILE_APK, en ? "Import .xpi" : "导入 .xpi", 0xFF0EA5E9, new OnClickListener() {
            @Override public void onClick(View v) {
                if (mListener != null) mListener.onRequestImportLocalExtension();
            }
        }));

        renderToolGridRows(ctx, container, stores, 0);
    }

    private static final class ToolItem {
        final int iconId;
        final String title;
        final int customColor;
        final OnClickListener listener;

        ToolItem(int iconId, String title, OnClickListener listener) {
            this(iconId, title, 0, listener);
        }

        ToolItem(int iconId, String title, int customColor, OnClickListener listener) {
            this.iconId = iconId;
            this.title = title;
            this.customColor = customColor;
            this.listener = listener;
        }
    }

    private void renderToolGridRows(Context ctx, LinearLayout container, List<ToolItem> items, int defaultIconColor) {
        int cols = 4;
        int rows = (items.size() + cols - 1) / cols;
        for (int r = 0; r < rows; r++) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, AcidTheme.dp(ctx, 4), 0, AcidTheme.dp(ctx, 4));
            for (int c = 0; c < cols; c++) {
                int idx = r * cols + c;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (c > 0) lp.leftMargin = AcidTheme.dp(ctx, 6);
                if (idx < items.size()) {
                    ToolItem item = items.get(idx);
                    int col = item.customColor != 0 ? item.customColor : defaultIconColor;
                    row.addView(new BrowserMenuSheet.MenuCardItem(
                        ctx, item.iconId, item.title, col, AcidTheme.text(mIsDarkMode), mIsDarkMode, item.listener
                    ), lp);
                } else {
                    row.addView(new Space(ctx), lp);
                }
            }
            container.addView(row);
        }
    }

    private View buildPillBtn(Context ctx, String text, boolean accentStyle, OnClickListener listener) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        int accent = AcidTheme.accent(mIsDarkMode);
        tv.setTextColor(accentStyle ? 0xFFFFFFFF : AcidTheme.text(mIsDarkMode));
        tv.setPadding(AcidTheme.dp(ctx, 11), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 11), AcidTheme.dp(ctx, 6));
        int fill = accentStyle ? accent : AcidTheme.menuItemBg(mIsDarkMode);
        int pressed = accentStyle ? AcidTheme.softTint(accent, 210) : AcidTheme.rowPressed(mIsDarkMode);
        int stroke = accentStyle ? accent : AcidTheme.border(mIsDarkMode);
        tv.setBackground(AcidTheme.interactiveBg(ctx, fill, pressed, stroke, AcidTheme.RADIUS_PILL));
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.rightMargin = AcidTheme.dp(ctx, 8);
        tv.setLayoutParams(lp);
        return tv;
    }

    // =========================================================================
    // LEVEL 2: Extension Management Page
    // =========================================================================

    private SheetPage buildManageExtensionsPage() {
        final boolean en = AcidLocale.isEn();
        return new SheetPage(en ? "Extension Manager" : "扩展管理", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                final Context ctx = getContext();

                HorizontalScrollView bar = new HorizontalScrollView(ctx);
                bar.setHorizontalScrollBarEnabled(false);
                LinearLayout actions = new LinearLayout(ctx);
                actions.setOrientation(LinearLayout.HORIZONTAL);
                actions.setPadding(0, AcidTheme.dp(ctx, 2), 0, AcidTheme.dp(ctx, 6));

                actions.addView(buildPillBtn(ctx, en ? "🔗 Store URL / ID" : "🔗 粘贴商店链接 / ID", true, new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showStoreUrlInstallDialog();
                    }
                }));
                actions.addView(buildPillBtn(ctx, en ? "📁 Import .xpi" : "📁 导入本地 .xpi", false, new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (mListener != null) mListener.onRequestImportLocalExtension();
                    }
                }));
                bar.addView(actions);
                pinned.addView(bar);

                List<VeilExtensionManager.ExtensionRecord> exts = mExtManager != null
                    ? mExtManager.listExtensions()
                    : new ArrayList<VeilExtensionManager.ExtensionRecord>();

                if (exts.isEmpty()) {
                    container.addView(AcidWidgets.emptyState(
                        ctx, mIsDarkMode, AcidIcons.ICON_EXTENSION,
                        en ? "No extensions installed" : "暂未安装扩展"
                    ));
                    return;
                }

                container.addView(AcidWidgets.sectionHeader(
                    ctx, mIsDarkMode, (en ? "Installed (" : "已安装扩展 (") + exts.size() + ")"
                ));
                for (VeilExtensionManager.ExtensionRecord rec : exts) {
                    container.addView(buildManageExtensionCard(ctx, rec, en));
                }
            }
        });
    }

    private View buildManageExtensionCard(
        final Context ctx,
        final VeilExtensionManager.ExtensionRecord rec,
        final boolean en
    ) {
        final LinearLayout card = AcidWidgets.contentCard(ctx, mIsDarkMode);
        card.setAlpha(rec.enabled ? 1f : 0.78f);

        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(VeilExtensionPopupDialog.buildExtensionIconView(ctx, mExtManager, rec, 30, mIsDarkMode));

        LinearLayout infoCol = new LinearLayout(ctx);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        iLp.leftMargin = AcidTheme.dp(ctx, 10);
        iLp.rightMargin = AcidTheme.dp(ctx, 8);
        top.addView(infoCol, iLp);

        TextView tvName = new TextView(ctx);
        tvName.setText(rec.name + " v" + rec.version);
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        tvName.setTextColor(AcidTheme.text(mIsDarkMode));
        tvName.setSingleLine(true);
        tvName.setEllipsize(TextUtils.TruncateAt.END);
        infoCol.addView(tvName);

        TextView tvCompat = new TextView(ctx);
        tvCompat.setText(VeilExtensionPopupDialog.compatBadgeLabel(rec.compatLevel)
            + " · " + VeilExtensionPopupDialog.storeLabel(rec.store));
        tvCompat.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_MICRO);
        tvCompat.setTextColor(VeilExtensionPopupDialog.compatBadgeColor(rec.compatLevel, mIsDarkMode));
        infoCol.addView(tvCompat);

        final Switch sw = new Switch(ctx);
        sw.setChecked(rec.enabled);
        AcidWidgets.styleSwitch(sw, mIsDarkMode, rec.enabled);
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                AcidWidgets.styleSwitch(sw, mIsDarkMode, isChecked);
                mExtManager.setExtensionEnabled(rec.id, isChecked);
                rec.enabled = isChecked;
                card.setAlpha(isChecked ? 1f : 0.78f);
                if (mListener != null) mListener.onExtensionsChanged();
            }
        });
        top.addView(sw);
        card.addView(top);

        if (!TextUtils.isEmpty(rec.description)) {
            TextView tvDesc = new TextView(ctx);
            tvDesc.setText(rec.description);
            tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
            tvDesc.setTextColor(AcidTheme.muted(mIsDarkMode));
            tvDesc.setMaxLines(2);
            tvDesc.setEllipsize(TextUtils.TruncateAt.END);
            tvDesc.setPadding(0, AcidTheme.dp(ctx, 6), 0, 0);
            card.addView(tvDesc);
        }

        LinearLayout bottom = new LinearLayout(ctx);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        bLp.topMargin = AcidTheme.dp(ctx, 8);
        card.addView(bottom, bLp);

        final TextView stealthBtn = new TextView(ctx);
        styleStealthPill(ctx, stealthBtn, rec.allowInStealth, en);
        stealthBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean next = !rec.allowInStealth;
                mExtManager.setExtensionAllowInStealth(rec.id, next);
                rec.allowInStealth = next;
                styleStealthPill(ctx, stealthBtn, next, en);
                if (mListener != null) mListener.onExtensionsChanged();
            }
        });
        bottom.addView(stealthBtn);

        View sp = new View(ctx);
        bottom.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView btnOpen = new TextView(ctx);
        btnOpen.setText(en ? "Open" : "打开");
        btnOpen.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_MICRO);
        btnOpen.setTypeface(Typeface.DEFAULT_BOLD);
        btnOpen.setTextColor(AcidTheme.accent(mIsDarkMode));
        btnOpen.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 5), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 5));
        btnOpen.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                openExtensionPopup(rec);
            }
        });
        bottom.addView(btnOpen);

        TextView btnDel = new TextView(ctx);
        btnDel.setText(en ? "Uninstall" : "卸载");
        btnDel.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_MICRO);
        btnDel.setTypeface(Typeface.DEFAULT_BOLD);
        btnDel.setTextColor(AcidTheme.COLOR_RED);
        btnDel.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 5), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 5));
        btnDel.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                mExtManager.uninstallExtension(rec.id);
                AcidFeedback.info(ctx, (en ? "Uninstalled " : "已卸载「") + rec.name + (en ? "" : "」"));
                refreshActivePage();
                if (mListener != null) mListener.onExtensionsChanged();
            }
        });
        bottom.addView(btnDel);

        return card;
    }

    private void styleStealthPill(Context ctx, TextView tv, boolean allow, boolean en) {
        tv.setText(allow
            ? (en ? "🛡️ Stealth: Allowed" : "🛡️ 隐身容器允许")
            : (en ? "🛡️ Stealth: Isolated" : "🛡️ 隐身容器隔离"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_MICRO);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        int col = allow ? AcidTheme.COLOR_GREEN : AcidTheme.muted(mIsDarkMode);
        int fill = allow ? AcidTheme.softTint(AcidTheme.COLOR_GREEN, mIsDarkMode ? 36 : 24) : AcidTheme.menuItemBg(mIsDarkMode);
        int stroke = allow ? AcidTheme.softTint(AcidTheme.COLOR_GREEN, 120) : AcidTheme.border(mIsDarkMode);
        tv.setTextColor(col);
        tv.setPadding(AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 4), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 4));
        tv.setBackground(AcidTheme.interactiveBg(ctx, fill, AcidTheme.rowPressed(mIsDarkMode), stroke, AcidTheme.RADIUS_PILL));
    }

    // =========================================================================
    // Store URL / ID Install & Confirmation Preview Flow
    // =========================================================================

    public void showStoreUrlInstallDialog() {
        final Context ctx = getContext();
        final boolean en = AcidLocale.isEn();
        AcidDialogs.inputSingleLine(
            ctx, mIsDarkMode,
            en ? "Install Firefox / Gecko Extension" : "安装 Firefox / Gecko 扩展",
            en ? "Paste Firefox AMO URL, slug, or direct .xpi URL" : "请输入 Firefox AMO 商店链接、插件 Slug 或 .xpi 下载地址",
            "",
            "https://addons.mozilla.org/firefox/addon/...",
            android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI,
            en ? "Install" : "下载安装",
            en ? "Please paste a valid AMO or .xpi URL" : "请输入有效的 Firefox AMO 链接或 .xpi 地址",
            new AcidDialogs.InputSubmitListener() {
                @Override
                public boolean onSubmit(String input) {
                    String trimmed = input != null ? input.trim() : "";
                    String amoSlug = VeilGeckoUrlUtils.extractAmoSlug(trimmed);
                    if (amoSlug != null && mGeckoExtManager != null) {
                        mGeckoExtManager.installFromUrl(
                            VeilGeckoUrlUtils.buildAmoLatestXpiUrl(amoSlug), amoSlug, true, null
                        );
                        return true;
                    }
                    if (trimmed.toLowerCase(java.util.Locale.ROOT).contains(".xpi") && mGeckoExtManager != null) {
                        mGeckoExtManager.installFromUrl(trimmed, null, true, null);
                        return true;
                    }
                    VeilExtensionManager.ParsedStoreRef ref = VeilExtensionManager.parseStoreInput(trimmed);
                    if (ref == null) {
                        AcidFeedback.warn(ctx, en
                            ? "Could not recognize Firefox AMO / .xpi URL"
                            : "未能识别 Firefox AMO 链接或 .xpi 下载地址");
                        return false;
                    }
                    startStoreInstall(ref.store, ref.extensionId);
                    return true;
                }
            }
        );
    }

    public void startStoreInstall(final String store, final String extId) {
        final Context ctx = getContext();
        if (mExtManager == null) return;
        final boolean en = AcidLocale.isEn();
        int proxyPort = mExtManager.resolveActiveProxyPort();
        AcidFeedback.info(ctx, (en ? "Downloading CRX" : "正在拉取扩展 CRX")
            + (proxyPort > 0 ? (en ? " (via container proxy)..." : "（走容器代理）...") : "..."));

        AcidAsync.run(new AcidAsync.Task<VeilExtensionManager.PreparedInstall>() {
            @Override
            public VeilExtensionManager.PreparedInstall execute() throws Exception {
                return mExtManager.prepareFromStore(store, extId);
            }
        }, new AcidAsync.Callback<VeilExtensionManager.PreparedInstall>() {
            @Override
            public void onSuccess(VeilExtensionManager.PreparedInstall prepared) {
                showInstallConfirmDialog(prepared);
            }

            @Override
            public void onError(Exception error) {
                String msg = error != null && error.getMessage() != null ? error.getMessage() : "Network error";
                AcidFeedback.error(ctx, (en ? "Extension download failed: " : "扩展下载/解析失败: ") + msg);
            }
        });
    }

    public void startLocalArchiveInstall(final String fileNameHint, final byte[] bytes) {
        final Context ctx = getContext();
        if (mExtManager == null) return;
        final boolean en = AcidLocale.isEn();
        AcidFeedback.info(ctx, en ? "Unpacking extension archive..." : "正在解包扩展文件...");
        AcidAsync.run(new AcidAsync.Task<VeilExtensionManager.PreparedInstall>() {
            @Override
            public VeilExtensionManager.PreparedInstall execute() throws Exception {
                return mExtManager.prepareFromLocalArchive(fileNameHint, bytes);
            }
        }, new AcidAsync.Callback<VeilExtensionManager.PreparedInstall>() {
            @Override
            public void onSuccess(VeilExtensionManager.PreparedInstall prepared) {
                showInstallConfirmDialog(prepared);
            }

            @Override
            public void onError(Exception error) {
                String msg = error != null && error.getMessage() != null ? error.getMessage() : "Invalid package";
                AcidFeedback.error(ctx, (en ? "Unpack failed: " : "解包失败: ") + msg);
            }
        });
    }

    public void startLocalArchiveUriInstall(final String fileNameHint, final android.net.Uri uri) {
        final Context ctx = getContext();
        if (mExtManager == null || uri == null) return;
        final boolean en = AcidLocale.isEn();
        AcidFeedback.info(ctx, en ? "Unpacking extension archive..." : "正在流式解包扩展文件...");
        AcidAsync.run(new AcidAsync.Task<VeilExtensionManager.PreparedInstall>() {
            @Override
            public VeilExtensionManager.PreparedInstall execute() throws Exception {
                java.io.InputStream is = ctx.getContentResolver().openInputStream(uri);
                if (is == null) {
                    throw new java.io.IOException("Cannot open file");
                }
                try {
                    return mExtManager.prepareFromLocalStream(fileNameHint, is);
                } finally {
                    is.close();
                }
            }
        }, new AcidAsync.Callback<VeilExtensionManager.PreparedInstall>() {
            @Override
            public void onSuccess(VeilExtensionManager.PreparedInstall prepared) {
                showInstallConfirmDialog(prepared);
            }

            @Override
            public void onError(Exception error) {
                String msg = error != null && error.getMessage() != null ? error.getMessage() : "Invalid package";
                AcidFeedback.error(ctx, (en ? "Unpack failed: " : "解包失败: ") + msg);
            }
        });
    }

    public void showInstallConfirmDialog(final VeilExtensionManager.PreparedInstall prepared) {
        final Context ctx = getContext();
        if (prepared == null || mExtManager == null) return;
        final boolean en = AcidLocale.isEn();
        final VeilExtensionManager.ManifestInfo m = prepared.manifest;
        final VeilExtensionManager.CompatReport c = prepared.compat;

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        // Preview icon from staging directory
        VeilExtensionManager.ExtensionRecord previewRec = new VeilExtensionManager.ExtensionRecord(
            prepared.extId, m.name, m.description, m.version, m.manifestVersion, prepared.store,
            0L, true, true, c.level, c.summary, m.iconPath, m.defaultPopup, m.optionsPage,
            m.permissions, m.contentScripts, m.localeMessages, m.rawManifest
        );
        java.io.File stagingIcon = !TextUtils.isEmpty(m.iconPath)
            ? VeilExtensionManager.safeChildFile(prepared.stagingDir, m.iconPath)
            : null;
        View iconView = null;
        if (stagingIcon != null && stagingIcon.isFile()) {
            try {
                android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(stagingIcon.getAbsolutePath());
                if (bmp != null) {
                    android.widget.ImageView iv = new android.widget.ImageView(ctx);
                    iv.setImageBitmap(bmp);
                    int px = AcidTheme.dp(ctx, 40);
                    iv.setLayoutParams(new LinearLayout.LayoutParams(px, px));
                    iconView = iv;
                }
            } catch (Throwable ignored) {}
        }
        if (iconView == null) {
            iconView = VeilExtensionPopupDialog.buildExtensionIconView(ctx, null, previewRec, 40, mIsDarkMode);
        }
        header.addView(iconView);

        LinearLayout titleCol = new LinearLayout(ctx);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tLp.leftMargin = AcidTheme.dp(ctx, 12);
        header.addView(titleCol, tLp);

        TextView tvName = new TextView(ctx);
        tvName.setText(m.name + " v" + m.version);
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_DIALOG_TITLE);
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        tvName.setTextColor(AcidTheme.text(mIsDarkMode));
        titleCol.addView(tvName);

        TextView tvCompat = new TextView(ctx);
        tvCompat.setText(c.badge + " · MV" + m.manifestVersion);
        tvCompat.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvCompat.setTypeface(Typeface.DEFAULT_BOLD);
        tvCompat.setTextColor(VeilExtensionPopupDialog.compatBadgeColor(c.level, mIsDarkMode));
        titleCol.addView(tvCompat);
        box.addView(header);

        if (!TextUtils.isEmpty(m.description)) {
            TextView tvDesc = new TextView(ctx);
            tvDesc.setText(m.description);
            tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
            tvDesc.setTextColor(AcidTheme.text(mIsDarkMode));
            tvDesc.setPadding(0, AcidTheme.dp(ctx, 10), 0, 0);
            box.addView(tvDesc);
        }

        TextView tvCompatNote = new TextView(ctx);
        tvCompatNote.setText(c.summary);
        tvCompatNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvCompatNote.setTextColor(VeilExtensionPopupDialog.compatBadgeColor(c.level, mIsDarkMode));
        tvCompatNote.setPadding(0, AcidTheme.dp(ctx, 8), 0, 0);
        box.addView(tvCompatNote);

        StringBuilder perms = new StringBuilder();
        perms.append(en ? "Source: " : "来源: ").append(VeilExtensionPopupDialog.storeLabel(prepared.store)).append('\n');
        perms.append("ID: ").append(prepared.extId).append('\n');
        if (!m.permissions.isEmpty()) {
            perms.append(en ? "Permissions: " : "权限声明: ");
            for (int i = 0; i < m.permissions.size(); i++) {
                if (i > 0) perms.append(", ");
                perms.append(m.permissions.get(i));
            }
            perms.append('\n');
        }
        perms.append(en ? "Content Scripts: " : "内容脚本: ").append(m.contentScripts.size());
        if (!TextUtils.isEmpty(m.defaultPopup)) {
            perms.append(" · Popup: ").append(m.defaultPopup);
        }

        TextView tvMeta = new TextView(ctx);
        tvMeta.setText(perms.toString());
        tvMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvMeta.setTextColor(AcidTheme.muted(mIsDarkMode));
        tvMeta.setPadding(0, AcidTheme.dp(ctx, 8), 0, 0);
        box.addView(tvMeta);

        new AcidDialog(ctx, mIsDarkMode)
            .setTitle(en ? "🧩 Install Extension" : "🧩 安装扩展到 Veil")
            .setCustomView(box)
            .setPositiveButton(en ? "Install" : "确认安装", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    try {
                        VeilExtensionManager.ExtensionRecord rec = mExtManager.commitPreparedInstall(prepared);
                        AcidFeedback.ok(ctx, (en ? "Installed " : "已安装「") + rec.name + (en ? "" : "」"));
                        if (isShowing()) refreshActivePage();
                        if (mListener != null) mListener.onExtensionsChanged();
                    } catch (Exception e) {
                        AcidFeedback.error(ctx, (en ? "Install failed: " : "安装失败: ") + e.getMessage());
                    }
                    return true;
                }
            })
            .setNegativeButton(en ? "Cancel" : "取消", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    mExtManager.discardPreparedInstall(prepared);
                    return true;
                }
            })
            .show();
    }
}
