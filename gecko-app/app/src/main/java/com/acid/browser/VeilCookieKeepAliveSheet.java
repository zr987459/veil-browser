package com.acid.browser;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ValueCallback;
import android.webkit.WebView;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import com.ziro.veil.gecko.VeilGeckoRuntime;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Dual-Tab Modal Sheet for Isolated Container Cookie Extraction/Import/Vault Snapshots
 * and Two-Layer Login Session Keep-Alive Management.
 */
public class VeilCookieKeepAliveSheet extends AcidBottomSheetView {

    public static final int TAB_COOKIE = 0;
    public static final int TAB_KEEPALIVE = 1;

    private final BrowserController mController;
    private int mActiveTab = TAB_COOKIE;
    private String mTargetContainerId = null;

    private final VeilKeepAliveManager.OnKeepAliveChangedListener mKeepAliveListener =
        new VeilKeepAliveManager.OnKeepAliveChangedListener() {
            @Override
            public void onKeepAliveStateChanged() {
                if (isShowing() && mActiveTab == TAB_KEEPALIVE) {
                    refreshActivePage();
                }
            }
        };

    public VeilCookieKeepAliveSheet(Context context, BrowserController controller) {
        super(context);
        mController = controller;
        if (mController != null && mController.getKeepAliveManager() != null) {
            mController.getKeepAliveManager().addListener(mKeepAliveListener);
        }
        setRootPage(buildRootPage());
    }

    public void prepare(int tabIndex, String containerId) {
        mActiveTab = (tabIndex == TAB_KEEPALIVE) ? TAB_KEEPALIVE : TAB_COOKIE;
        mTargetContainerId = (containerId != null && !containerId.trim().isEmpty())
            ? VeilContainerManager.normalizeContainerId(containerId)
            : null;
        setRootPage(buildRootPage());
    }

    public void renderContent() {
        setRootPage(buildRootPage());
    }

    @Override
    protected void onResetToRootPage() {
        setRootPage(buildRootPage());
    }

    @Override
    public void show() {
        if (getPageDepth() == 0) {
            setRootPage(buildRootPage());
        } else {
            refreshActivePage();
        }
        super.show();
    }

    public void detach() {
        if (mController != null && mController.getKeepAliveManager() != null) {
            mController.getKeepAliveManager().removeListener(mKeepAliveListener);
        }
    }

    private String resolveEffectiveContainerId() {
        if (mTargetContainerId != null && mController != null && mController.getContainerManager() != null) {
            if (mController.getContainerManager().hasContainer(mTargetContainerId)) {
                return mTargetContainerId;
            }
        }
        VeilContainerManager.Container active = mController != null ? mController.getActiveContainer() : null;
        return active != null ? active.id : VeilContainerManager.DEFAULT_CONTAINER_ID;
    }

    private String resolveCurrentPageUrl() {
        if (mController == null) return "";
        BrowserController.TabSession tab = mController.getActiveTab();
        if (tab == null || tab.url == null) return "";
        if (mController.isHomeUrl(tab.url) || "about:blank".equalsIgnoreCase(tab.url.trim())) {
            return "";
        }
        String host = VeilCookieManager.extractRawHost(tab.url);
        return host.isEmpty() ? "" : tab.url;
    }

    private SheetPage buildRootPage() {
        return new SheetPage("Cookie 与登录态保活", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                final Context ctx = getContext();
                final boolean dark = mIsDarkMode;
                final int accent = AcidTheme.accent(dark);

                pinned.addView(AcidWidgets.segmentedTabs(
                    ctx,
                    dark,
                    new String[] { "Cookie 提取与导入", "登录态保活" },
                    mActiveTab,
                    AcidTheme.COLOR_BLUE,
                    new AcidWidgets.OnTabSelectedListener() {
                        @Override
                        public void onTabSelected(int index) {
                            if (mActiveTab != index) {
                                mActiveTab = index;
                                refreshActivePage();
                            }
                        }
                    }
                ));

                if (mActiveTab == TAB_COOKIE) {
                    renderCookieTab(ctx, dark, accent, container);
                } else {
                    renderKeepAliveTab(ctx, dark, accent, container);
                }
            }
        });
    }

    // =========================================================================
    // Tab 1: Cookie Extraction, Import, localStorage & Local Vault Snapshots
    // =========================================================================

    private void renderCookieTab(
        final Context ctx,
        final boolean dark,
        final int accent,
        LinearLayout container
    ) {
        if (mController == null || mController.getContainerManager() == null) return;
        final VeilContainerManager containerMgr = mController.getContainerManager();
        final VeilCookieManager cookieMgr = mController.getVeilCookieManager();
        final String cid = resolveEffectiveContainerId();
        final VeilContainerManager.Container targetC = containerMgr.resolveContainer(cid);
        final int cColor = parseColorSafe(targetC != null ? targetC.color : null, AcidTheme.COLOR_BLUE);
        final String currentUrl = resolveCurrentPageUrl();
        final String rawHost = VeilCookieManager.extractRawHost(currentUrl);
        final String baseHost = VeilCookieManager.extractRegistrableHost(currentUrl);
        final boolean isHttps = currentUrl.toLowerCase(Locale.ROOT).startsWith("https://");

        // 1. Hero Card: Target Container + Current URL + Cookie Count
        LinearLayout hero = AcidWidgets.heroCard(ctx, dark, cColor);
        LinearLayout topRow = new LinearLayout(ctx);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        View dot = buildColorDot(ctx, cColor, 11);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
            AcidTheme.dp(ctx, 11), AcidTheme.dp(ctx, 11)
        );
        dotLp.rightMargin = AcidTheme.dp(ctx, 8);
        topRow.addView(dot, dotLp);

        TextView tvContainer = new TextView(ctx);
        String cName = targetC != null ? AcidLocale.tr(targetC.label) : AcidLocale.tr("默认容器");
        tvContainer.setText(cName);
        tvContainer.setTextColor(AcidTheme.text(dark));
        tvContainer.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_HERO);
        tvContainer.setTypeface(Typeface.DEFAULT_BOLD);
        tvContainer.setSingleLine(true);
        tvContainer.setEllipsize(TextUtils.TruncateAt.END);
        topRow.addView(tvContainer, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView btnSwitchC = buildActionButton(ctx, dark, AcidLocale.tr("切换容器"), cColor, false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showContainerPickerDialog(ctx, dark, containerMgr, cid);
            }
        });
        btnSwitchC.setPadding(AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 4), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 4));
        btnSwitchC.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        topRow.addView(btnSwitchC);
        hero.addView(topRow);

        final List<VeilCookieManager.CookieEntry> entries = new ArrayList<VeilCookieManager.CookieEntry>();
        if (!currentUrl.isEmpty()) {
            List<VeilCookieManager.CookieEntry> fallback = VeilCookieManager.readEntriesFromContainer(cid, currentUrl);
            if (fallback != null) entries.addAll(fallback);
        }

        LinearLayout metaRow = new LinearLayout(ctx);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        metaRow.setPadding(0, AcidTheme.dp(ctx, 8), 0, 0);

        TextView tvDomain = new TextView(ctx);
        tvDomain.setText(!rawHost.isEmpty() ? rawHost : AcidLocale.tr("未打开网页 (可导入至当前容器)"));
        tvDomain.setTextColor(AcidTheme.muted(dark));
        tvDomain.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvDomain.setSingleLine(true);
        tvDomain.setEllipsize(TextUtils.TruncateAt.END);
        metaRow.addView(tvDomain, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView tvCountBadge = AcidWidgets.statusTag(
            ctx, dark, entries.size() + " " + AcidLocale.tr("条 Cookie"),
            entries.isEmpty() ? AcidTheme.muted(dark) : AcidTheme.COLOR_BLUE
        );
        metaRow.addView(tvCountBadge);
        hero.addView(metaRow);

        if (targetC != null && targetC.hasProxy()) {
            TextView tvProxy = new TextView(ctx);
            tvProxy.setText(AcidLocale.tr("容器代理: ") + targetC.maskedProxyDisplay());
            tvProxy.setTextColor(AcidTheme.muted(dark));
            tvProxy.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
            tvProxy.setPadding(0, AcidTheme.dp(ctx, 4), 0, 0);
            hero.addView(tvProxy);
        }
        container.addView(hero);

        // 2. Cookie Preview Card
        LinearLayout previewHeaderRow = AcidWidgets.sectionHeaderRow(
            ctx,
            dark,
            "当前站点 Cookie 预览 (含 HttpOnly)",
            entries.isEmpty() ? AcidLocale.tr("空") : (entries.size() + " items"),
            entries.isEmpty() ? AcidTheme.muted(dark) : AcidTheme.COLOR_GREEN
        );
        container.addView(previewHeaderRow);
        final TextView tvHeaderBadge = previewHeaderRow.getChildCount() > 1 && previewHeaderRow.getChildAt(1) instanceof TextView
            ? (TextView) previewHeaderRow.getChildAt(1) : null;

        LinearLayout previewCard = AcidWidgets.contentCard(ctx, dark);
        final TextView tvPreview = new TextView(ctx);
        tvPreview.setTypeface(Typeface.MONOSPACE);
        tvPreview.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
        tvPreview.setMaxLines(6);
        tvPreview.setEllipsize(TextUtils.TruncateAt.END);
        final Runnable bindPreviewUi = new Runnable() {
            @Override
            public void run() {
                tvCountBadge.setText(entries.size() + " " + AcidLocale.tr("条 Cookie"));
                if (tvHeaderBadge != null) {
                    tvHeaderBadge.setText(entries.isEmpty() ? AcidLocale.tr("空") : (entries.size() + " items"));
                }
                if (currentUrl.isEmpty() && entries.isEmpty()) {
                    tvPreview.setText(AcidLocale.tr("请先在浏览器打开目标网页，或直接点击下方「导入 / 注入 Cookie」。"));
                    tvPreview.setTextColor(AcidTheme.muted(dark));
                } else if (entries.isEmpty()) {
                    tvPreview.setText(AcidLocale.tr("当前容器在该域名下暂无 Cookie。"));
                    tvPreview.setTextColor(AcidTheme.muted(dark));
                } else {
                    StringBuilder sb = new StringBuilder();
                    int showCount = Math.min(entries.size(), 12);
                    for (int i = 0; i < showCount; i++) {
                        VeilCookieManager.CookieEntry e = entries.get(i);
                        if (i > 0) sb.append('\n');
                        String valPreview = e.value.length() > 44 ? (e.value.substring(0, 44) + "…") : e.value;
                        sb.append(e.name).append(" = ").append(valPreview);
                        if (e.httpOnly) sb.append(" [HttpOnly]");
                    }
                    if (entries.size() > showCount) {
                        sb.append("\n... (+").append(entries.size() - showCount).append(")");
                    }
                    tvPreview.setText(sb.toString());
                    tvPreview.setTextColor(AcidTheme.text(dark));
                }
            }
        };
        bindPreviewUi.run();
        previewCard.addView(tvPreview);
        container.addView(previewCard);

        // Fetch full-scope GeckoView cookies (including HttpOnly) asynchronously
        VeilGeckoRuntime geckoRuntime = mController.getGeckoRuntime();
        if (geckoRuntime != null) {
            geckoRuntime.exportCookiesAsync(cid, baseHost, new VeilGeckoRuntime.CookieExportCallback() {
                @Override
                public void onComplete(boolean ok, List<VeilCookieManager.CookieEntry> cookies, String error) {
                    if (ok && cookies != null) {
                        entries.clear();
                        entries.addAll(cookies);
                        bindPreviewUi.run();
                    }
                }
            });
        }

        // 3. Extract & Inject Action Grid
        container.addView(AcidWidgets.sectionHeader(ctx, dark, "一键提取与注入"));
        LinearLayout actionsCard = AcidWidgets.contentCard(ctx, dark);

        LinearLayout row1 = new LinearLayout(ctx);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        TextView btnCopyHeader = buildActionButton(
            ctx, dark, AcidLocale.tr("复制 Header"), AcidTheme.COLOR_BLUE, true,
            new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (currentUrl.isEmpty() && entries.isEmpty()) {
                        AcidFeedback.warn(ctx, AcidLocale.tr("请先打开一个网页"));
                        return;
                    }
                    String hdr = VeilCookieManager.formatCookieHeader(entries);
                    if (hdr.isEmpty()) {
                        AcidFeedback.warn(ctx, AcidLocale.tr("当前页面暂无 Cookie"));
                        return;
                    }
                    copyToClipboard(ctx, "Veil Cookie Header", hdr);
                    AcidFeedback.ok(ctx, AcidLocale.tr("已复制 Cookie Header (") + entries.size() + AcidLocale.tr(" 条)"));
                }
            }
        );
        row1.addView(btnCopyHeader, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView btnCopyJson = buildActionButton(
            ctx, dark, AcidLocale.tr("复制 JSON"), AcidTheme.COLOR_BLUE, false,
            new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (currentUrl.isEmpty() && entries.isEmpty()) {
                        AcidFeedback.warn(ctx, AcidLocale.tr("请先打开一个网页"));
                        return;
                    }
                    if (entries.isEmpty()) {
                        AcidFeedback.warn(ctx, AcidLocale.tr("当前页面暂无 Cookie"));
                        return;
                    }
                    String json = VeilCookieManager.formatCookieEditorJson(entries, rawHost, isHttps);
                    copyToClipboard(ctx, "Veil Cookie JSON", json);
                    AcidFeedback.ok(ctx, AcidLocale.tr("已复制 Cookie-Editor JSON (") + entries.size() + AcidLocale.tr(" 条)"));
                }
            }
        );
        LinearLayout.LayoutParams r1b2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        r1b2.leftMargin = AcidTheme.dp(ctx, 8);
        row1.addView(btnCopyJson, r1b2);
        actionsCard.addView(row1);

        LinearLayout row2 = new LinearLayout(ctx);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(0, AcidTheme.dp(ctx, 8), 0, 0);

        TextView btnClearDomain = buildActionButton(
            ctx, dark, AcidLocale.tr("清空站点 Cookie"), AcidTheme.COLOR_RED, false,
            new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (baseHost.isEmpty()) {
                        AcidFeedback.warn(ctx, AcidLocale.tr("请先打开一个网页"));
                        return;
                    }
                    VeilGeckoRuntime rt = mController.getGeckoRuntime();
                    if (rt != null) {
                        rt.clearCookiesAsync(cid, baseHost, new VeilGeckoRuntime.CookieOpCallback() {
                            @Override
                            public void onComplete(boolean ok, int count, String error) {
                                entries.clear();
                                bindPreviewUi.run();
                                reloadActiveTabIfMatchingContainer(cid);
                                AcidFeedback.ok(ctx, AcidLocale.tr("已清空 ") + baseHost + " Cookie (" + count + ")");
                            }
                        });
                    }
                }
            }
        );
        row2.addView(btnClearDomain, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView btnImport = buildActionButton(
            ctx, dark, AcidLocale.tr("导入 / 注入 Cookie"), AcidTheme.COLOR_PURPLE, false,
            new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showImportCookieDialog(ctx, dark, cid, currentUrl, rawHost);
                }
            }
        );
        LinearLayout.LayoutParams r2b2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        r2b2.leftMargin = AcidTheme.dp(ctx, 8);
        row2.addView(btnImport, r2b2);
        actionsCard.addView(row2);
        container.addView(actionsCard);

        // 4. Local Private Cookie Vault Snapshots
        container.addView(AcidWidgets.sectionHeaderRow(
            ctx, dark, "本地 Cookie 保险箱快照", null, 0
        ));

        TextView btnSaveSnap = buildActionButton(
            ctx, dark, AcidLocale.tr("+ 保存当前容器站点快照"), accent, false,
            new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String snapHost = !baseHost.isEmpty() ? baseHost : extractPrimaryDomain(entries, "");
                    if (entries.isEmpty() || snapHost.isEmpty()) {
                        AcidFeedback.warn(ctx, AcidLocale.tr("当前网页无可用 Cookie 可保存"));
                        return;
                    }
                    promptSaveSnapshotDialog(ctx, dark, cookieMgr, cid, snapHost, entries, isHttps || currentUrl.isEmpty());
                }
            }
        );
        LinearLayout.LayoutParams snapBtnLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        snapBtnLp.bottomMargin = AcidTheme.dp(ctx, 8);
        container.addView(btnSaveSnap, snapBtnLp);

        if (cookieMgr != null) {
            List<VeilCookieManager.CookieSnapshot> hostSnaps = !baseHost.isEmpty()
                ? cookieMgr.listSnapshots(cid, baseHost)
                : cookieMgr.listSnapshots(cid, null);
            List<VeilCookieManager.CookieSnapshot> allContainerSnaps = cookieMgr.listSnapshots(cid, null);
            List<VeilCookieManager.CookieSnapshot> displaySnaps = !hostSnaps.isEmpty() ? hostSnaps : allContainerSnaps;

            if (displaySnaps.isEmpty()) {
                LinearLayout emptyCard = AcidWidgets.contentCard(ctx, dark);
                TextView tvEmpty = new TextView(ctx);
                tvEmpty.setText(AcidLocale.tr("当前容器暂无保存的 Cookie 快照。"));
                tvEmpty.setTextColor(AcidTheme.muted(dark));
                tvEmpty.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                emptyCard.addView(tvEmpty);
                container.addView(emptyCard);
            } else {
                SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm", Locale.US);
                for (final VeilCookieManager.CookieSnapshot snap : displaySnaps) {
                    LinearLayout snapCard = AcidWidgets.contentCard(ctx, dark);

                    LinearLayout head = new LinearLayout(ctx);
                    head.setOrientation(LinearLayout.HORIZONTAL);
                    head.setGravity(Gravity.CENTER_VERTICAL);

                    TextView tvSnapTitle = new TextView(ctx);
                    tvSnapTitle.setText(snap.label);
                    tvSnapTitle.setTextColor(AcidTheme.text(dark));
                    tvSnapTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_ITEM);
                    tvSnapTitle.setTypeface(Typeface.DEFAULT_BOLD);
                    tvSnapTitle.setSingleLine(true);
                    tvSnapTitle.setEllipsize(TextUtils.TruncateAt.END);
                    head.addView(tvSnapTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    head.addView(AcidWidgets.statusTag(
                        ctx, dark, snap.cookieCount + " " + AcidLocale.tr("条"), cColor
                    ));
                    snapCard.addView(head);

                    TextView tvSnapMeta = new TextView(ctx);
                    tvSnapMeta.setText(snap.host + " · " + sdf.format(new Date(snap.savedAt)));
                    tvSnapMeta.setTextColor(AcidTheme.muted(dark));
                    tvSnapMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                    tvSnapMeta.setPadding(0, AcidTheme.dp(ctx, 3), 0, AcidTheme.dp(ctx, 8));
                    snapCard.addView(tvSnapMeta);

                    LinearLayout snapBtns = new LinearLayout(ctx);
                    snapBtns.setOrientation(LinearLayout.HORIZONTAL);
                    TextView btnRestore = buildActionButton(
                        ctx, dark, AcidLocale.tr("还原注入并刷新"), AcidTheme.COLOR_BLUE, false,
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                VeilCookieManager.ImportResult res = cookieMgr.restoreSnapshot(snap.id, currentUrl);
                                VeilGeckoRuntime rt = mController != null ? mController.getGeckoRuntime() : null;
                                List<VeilCookieManager.CookieEntry> snapEntries =
                                    VeilCookieManager.parseImportedCookies(snap.cookiesJson, snap.host);
                                if (snapEntries.isEmpty()) {
                                    snapEntries = VeilCookieManager.parseImportedCookies(snap.cookieHeader, snap.host);
                                }
                                final String targetUrl = !currentUrl.isEmpty()
                                    ? currentUrl
                                    : (!snap.host.isEmpty() ? ("https://" + snap.host + "/") : "");
                                if (rt != null && !snapEntries.isEmpty()) {
                                    rt.importCookiesAsync(cid, targetUrl, snap.host, snapEntries,
                                        new VeilGeckoRuntime.CookieOpCallback() {
                                            @Override
                                            public void onComplete(boolean ok, int count, String error) {
                                                if (ok) {
                                                    if (mController != null) {
                                                        mController.notifyCookieInjectionCompleted(
                                                            cid, !targetUrl.isEmpty() ? targetUrl : snap.host
                                                        );
                                                    }
                                                    reloadOrNavigateForInjectedContainer(cid, targetUrl);
                                                    AcidFeedback.ok(ctx, AcidLocale.tr("已还原 ") + count + AcidLocale.tr(" 条 Cookie 到当前容器，正在刷新登录..."));
                                                    refreshActivePage();
                                                } else {
                                                    AcidFeedback.error(ctx, error != null ? error : AcidLocale.tr("Cookie 还原失败"));
                                                }
                                            }
                                        });
                                } else if (res.ok) {
                                    if (mController != null) {
                                        mController.notifyCookieInjectionCompleted(
                                            cid, !targetUrl.isEmpty() ? targetUrl : snap.host
                                        );
                                    }
                                    reloadOrNavigateForInjectedContainer(cid, targetUrl);
                                    AcidFeedback.ok(ctx, AcidLocale.tr(res.message));
                                    refreshActivePage();
                                } else {
                                    AcidFeedback.error(ctx, AcidLocale.tr(res.message));
                                }
                            }
                        }
                    );
                    snapBtns.addView(btnRestore, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    TextView btnDelSnap = buildActionButton(
                        ctx, dark, AcidLocale.tr("删除"), AcidTheme.COLOR_RED, false,
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                cookieMgr.deleteSnapshot(snap.id);
                                AcidFeedback.info(ctx, AcidLocale.tr("已删除快照"));
                                refreshActivePage();
                            }
                        }
                    );
                    LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    delLp.leftMargin = AcidTheme.dp(ctx, 8);
                    snapBtns.addView(btnDelSnap, delLp);

                    snapCard.addView(snapBtns);
                    container.addView(snapCard);
                }
            }
        }
    }

    // =========================================================================
    // Tab 2: Session Keep-Alive Engine
    // =========================================================================

    private void renderKeepAliveTab(
        final Context ctx,
        final boolean dark,
        final int accent,
        LinearLayout container
    ) {
        if (mController == null || mController.getKeepAliveManager() == null) return;
        final VeilKeepAliveManager keepAliveMgr = mController.getKeepAliveManager();
        final VeilContainerManager containerMgr = mController.getContainerManager();
        final String cid = resolveEffectiveContainerId();
        final VeilContainerManager.Container targetC = containerMgr != null ? containerMgr.resolveContainer(cid) : null;
        final String currentUrl = resolveCurrentPageUrl();
        final String baseHost = VeilCookieManager.extractRegistrableHost(currentUrl);

        // 1. Top Control Card
        LinearLayout topCard = AcidWidgets.heroCard(ctx, dark, AcidTheme.COLOR_BLUE);
        TextView tvExplain = new TextView(ctx);
        tvExplain.setText(AcidLocale.tr("按「容器 × 站点」独立代理隧道定时发送轻量心跳，捕获 Set-Cookie 自动写回隔离容器并刷盘。"));
        tvExplain.setTextColor(AcidTheme.muted(dark));
        tvExplain.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvExplain.setPadding(0, 0, 0, AcidTheme.dp(ctx, 10));
        topCard.addView(tvExplain);

        LinearLayout btnRow = new LinearLayout(ctx);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        String addBtnLabel = !baseHost.isEmpty()
            ? (AcidLocale.tr("+ 加入当前站点 (") + baseHost + ")")
            : AcidLocale.tr("+ 将当前站点加入保活");
        TextView btnAddSite = buildActionButton(ctx, dark, addBtnLabel, AcidTheme.COLOR_BLUE, true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (currentUrl.isEmpty()) {
                    AcidFeedback.warn(ctx, AcidLocale.tr("请先打开一个网页再加入保活"));
                    return;
                }
                VeilKeepAliveManager.KeepAliveRule rule = keepAliveMgr.addOrUpdateRule(
                    cid, currentUrl, VeilKeepAliveManager.DEFAULT_INTERVAL_MINUTES
                );
                if (rule != null) {
                    String label = targetC != null ? targetC.label : cid;
                    AcidFeedback.ok(ctx, AcidLocale.tr("已加入保活: ") + label + " · " + rule.host);
                    refreshActivePage();
                } else {
                    AcidFeedback.error(ctx, AcidLocale.tr("无法识别当前网址"));
                }
            }
        });
        btnRow.addView(btnAddSite, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f));

        TextView btnRunAll = buildActionButton(ctx, dark, AcidLocale.tr("立即保活全部"), accent, false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (keepAliveMgr.countEnabledRules() == 0) {
                    AcidFeedback.warn(ctx, AcidLocale.tr("暂无已启用的保活规则"));
                    return;
                }
                AcidFeedback.info(ctx, AcidLocale.tr("正在执行全部保活心跳..."));
                keepAliveMgr.runAllEnabledNowAsync(new Runnable() {
                    @Override
                    public void run() {
                        AcidFeedback.ok(ctx, AcidLocale.tr("全部保活心跳执行完成"));
                        if (isShowing()) refreshActivePage();
                    }
                });
            }
        });
        LinearLayout.LayoutParams rAllLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f);
        rAllLp.leftMargin = AcidTheme.dp(ctx, 8);
        btnRow.addView(btnRunAll, rAllLp);
        topCard.addView(btnRow);
        container.addView(topCard);

        // 2. Background / Lock-screen Foreground Service Toggle
        container.addView(AcidWidgets.sectionHeader(ctx, dark, "后台调度策略"));
        LinearLayout bgCard = AcidWidgets.groupCard(
            ctx,
            dark,
            AcidWidgets.switchRow(
                ctx,
                dark,
                AcidIcons.ICON_HEARTBEAT,
                AcidTheme.COLOR_BLUE,
                "后台锁屏持续保活",
                "开启后启用低打扰常驻通知保持锁屏心跳；关闭立即停止服务不耗电",
                keepAliveMgr.isBackgroundServiceEnabled(),
                new AcidWidgets.OnToggleListener() {
                    @Override
                    public void onToggle(boolean isChecked) {
                        keepAliveMgr.setBackgroundServiceEnabled(isChecked);
                        AcidFeedback.info(
                            ctx,
                            isChecked
                                ? AcidLocale.tr("已开启后台锁屏持续保活服务")
                                : AcidLocale.tr("已关闭后台保活服务并释放通知")
                        );
                    }
                }
            )
        );
        container.addView(bgCard);

        // 3. Keep-Alive Rules List
        List<VeilKeepAliveManager.KeepAliveRule> rules = keepAliveMgr.listRules();
        container.addView(AcidWidgets.sectionHeaderRow(
            ctx, dark, "站点保活规则", rules.size() + " " + AcidLocale.tr("条"),
            rules.isEmpty() ? AcidTheme.muted(dark) : AcidTheme.COLOR_BLUE
        ));

        if (rules.isEmpty()) {
            LinearLayout empty = AcidWidgets.contentCard(ctx, dark);
            TextView tvEmpty = new TextView(ctx);
            tvEmpty.setText(AcidLocale.tr("暂无保活规则。打开目标网站并点击上方「+ 加入当前站点」即可按 15m 间隔自动保活。"));
            tvEmpty.setTextColor(AcidTheme.muted(dark));
            tvEmpty.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
            empty.addView(tvEmpty);
            container.addView(empty);
            return;
        }

        SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
        for (final VeilKeepAliveManager.KeepAliveRule rule : rules) {
            VeilContainerManager.Container ruleC = containerMgr != null ? containerMgr.getContainer(rule.containerId) : null;
            int rColor = parseColorSafe(ruleC != null ? ruleC.color : null, AcidTheme.muted(dark));
            String rContainerName = ruleC != null ? AcidLocale.tr(ruleC.label) : rule.containerId;

            LinearLayout rCard = AcidWidgets.contentCard(ctx, dark);

            // Row 1: Color dot + container + host + enabled switch
            LinearLayout head = new LinearLayout(ctx);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);

            View rDot = buildColorDot(ctx, rColor, 10);
            LinearLayout.LayoutParams rdLp = new LinearLayout.LayoutParams(
                AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 10)
            );
            rdLp.rightMargin = AcidTheme.dp(ctx, 8);
            head.addView(rDot, rdLp);

            LinearLayout titleCol = new LinearLayout(ctx);
            titleCol.setOrientation(LinearLayout.VERTICAL);

            TextView tvTitle = new TextView(ctx);
            tvTitle.setText(rContainerName + " · " + rule.host);
            tvTitle.setTextColor(AcidTheme.text(dark));
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_ITEM);
            tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
            tvTitle.setSingleLine(true);
            tvTitle.setEllipsize(TextUtils.TruncateAt.END);
            titleCol.addView(tvTitle);

            TextView tvUrl = new TextView(ctx);
            String proxyMark = (ruleC != null && ruleC.hasProxy())
                ? ("[" + ruleC.maskedProxyDisplay() + "] ")
                : "";
            tvUrl.setText(proxyMark + rule.url);
            tvUrl.setTextColor(AcidTheme.muted(dark));
            tvUrl.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
            tvUrl.setSingleLine(true);
            tvUrl.setEllipsize(TextUtils.TruncateAt.END);
            titleCol.addView(tvUrl);

            head.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            final Switch sw = new Switch(ctx);
            sw.setChecked(rule.enabled);
            AcidWidgets.styleSwitch(sw, dark, rule.enabled);
            sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    AcidWidgets.styleSwitch(sw, dark, isChecked);
                    keepAliveMgr.setRuleEnabled(rule.id, isChecked);
                }
            });
            head.addView(sw);
            rCard.addView(head);

            // Row 2: Status badge + last run time
            LinearLayout statusRow = new LinearLayout(ctx);
            statusRow.setOrientation(LinearLayout.HORIZONTAL);
            statusRow.setGravity(Gravity.CENTER_VERTICAL);
            statusRow.setPadding(0, AcidTheme.dp(ctx, 8), 0, AcidTheme.dp(ctx, 8));

            String statusLabel;
            int statusColor;
            if (rule.lastRunAt <= 0L) {
                statusLabel = AcidLocale.tr("等待首次执行");
                statusColor = AcidTheme.muted(dark);
            } else if (rule.lastSuccess) {
                statusLabel = rule.lastMessage.isEmpty() ? "200 OK" : rule.lastMessage;
                statusColor = AcidTheme.COLOR_GREEN;
            } else {
                statusLabel = rule.lastMessage.isEmpty() ? AcidLocale.tr("心跳异常") : rule.lastMessage;
                statusColor = AcidTheme.COLOR_AMBER;
            }
            statusRow.addView(AcidWidgets.statusTag(ctx, dark, statusLabel, statusColor));

            if (rule.lastRunAt > 0L) {
                TextView tvTime = new TextView(ctx);
                tvTime.setText("  " + timeFmt.format(new Date(rule.lastRunAt)));
                tvTime.setTextColor(AcidTheme.muted(dark));
                tvTime.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
                statusRow.addView(tvTime);
            }
            rCard.addView(statusRow);

            // Row 3: Interval selector (5m / 15m / 30m / 60m)
            LinearLayout intervalRow = new LinearLayout(ctx);
            intervalRow.setOrientation(LinearLayout.HORIZONTAL);
            intervalRow.setGravity(Gravity.CENTER_VERTICAL);
            intervalRow.setPadding(0, 0, 0, AcidTheme.dp(ctx, 8));

            for (int i = 0; i < VeilKeepAliveManager.ALLOWED_INTERVALS.length; i++) {
                final int mins = VeilKeepAliveManager.ALLOWED_INTERVALS[i];
                boolean selected = (rule.intervalMinutes == mins);
                TextView pill = buildIntervalPill(ctx, dark, mins + "m", selected, AcidTheme.COLOR_BLUE, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        keepAliveMgr.setRuleInterval(rule.id, mins);
                        refreshActivePage();
                    }
                });
                LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) pLp.leftMargin = AcidTheme.dp(ctx, 6);
                intervalRow.addView(pill, pLp);
            }
            rCard.addView(intervalRow);

            // Row 4: Test now + Delete
            LinearLayout ruleActions = new LinearLayout(ctx);
            ruleActions.setOrientation(LinearLayout.HORIZONTAL);

            TextView btnTest = buildActionButton(ctx, dark, AcidLocale.tr("立即测试保活"), AcidTheme.COLOR_BLUE, false, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    AcidFeedback.info(ctx, AcidLocale.tr("正在发送保活心跳..."));
                    keepAliveMgr.runRuleNowAsync(rule.id, new Runnable() {
                        @Override
                        public void run() {
                            VeilKeepAliveManager.KeepAliveRule updated = keepAliveMgr.getRule(rule.id);
                            if (updated != null) {
                                if (updated.lastSuccess) {
                                    AcidFeedback.ok(ctx, updated.lastMessage);
                                } else {
                                    AcidFeedback.warn(ctx, updated.lastMessage);
                                }
                            }
                            if (isShowing()) refreshActivePage();
                        }
                    });
                }
            });
            ruleActions.addView(btnTest, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView btnDel = buildActionButton(ctx, dark, AcidLocale.tr("删除"), AcidTheme.COLOR_RED, false, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    keepAliveMgr.deleteRule(rule.id);
                    AcidFeedback.info(ctx, AcidLocale.tr("已删除保活规则"));
                    refreshActivePage();
                }
            });
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            dLp.leftMargin = AcidTheme.dp(ctx, 8);
            ruleActions.addView(btnDel, dLp);
            rCard.addView(ruleActions);

            container.addView(rCard);
        }
    }

    // =========================================================================
    // Dialogs & Helpers
    // =========================================================================

    private void showContainerPickerDialog(
        final Context ctx,
        final boolean dark,
        VeilContainerManager mgr,
        String currentCid
    ) {
        final List<VeilContainerManager.Container> all = mgr.listContainers();
        String[] labels = new String[all.size()];
        int checked = 0;
        for (int i = 0; i < all.size(); i++) {
            VeilContainerManager.Container c = all.get(i);
            labels[i] = AcidLocale.tr(c.label) + (c.hasProxy() ? " (" + c.maskedProxyDisplay() + ")" : "");
            if (c.id.equals(currentCid)) checked = i;
        }
        new AcidDialog(ctx, dark)
            .setTitle("选择目标容器")
            .setSingleChoiceItems(labels, checked, new AcidDialog.OnSingleChoiceListener() {
                @Override
                public void onItemSelected(Dialog dialog, int which) {
                    if (which >= 0 && which < all.size()) {
                        mTargetContainerId = all.get(which).id;
                        dialog.dismiss();
                        refreshActivePage();
                    }
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void showImportCookieDialog(
        final Context ctx,
        final boolean dark,
        final String containerId,
        final String currentUrl,
        final String rawHost
    ) {
        final EditText input = new EditText(ctx);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(5);
        input.setMaxLines(10);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setHint(AcidLocale.tr("粘贴 Cookie-Editor JSON、Netscape cookies.txt 或 k1=v1; k2=v2 Header"));
        input.setHintTextColor(AcidTheme.muted(dark));
        input.setTextColor(AcidTheme.text(dark));
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        input.setTypeface(Typeface.MONOSPACE);
        input.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8));
        input.setBackground(AcidTheme.pillBg(ctx, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL));

        new AcidDialog(ctx, dark)
            .setTitle("导入 / 注入 Cookie")
            .setMessage(rawHost.isEmpty()
                ? "自动识别 JSON / Netscape cookies.txt / Header (k=v; ...) 格式（支持 HttpOnly）。"
                : ("将注入到当前容器 (" + rawHost + ") 并自动刷新页面（支持 HttpOnly）。"))
            .setCustomView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("注入并刷新", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    String raw = input.getText() != null ? input.getText().toString() : "";
                    final List<VeilCookieManager.CookieEntry> parsed = VeilCookieManager.parseImportedCookies(raw, rawHost);
                    if (parsed.isEmpty()) {
                        AcidFeedback.error(ctx, AcidLocale.tr("未识别到有效的 Cookie 格式"));
                        return false;
                    }
                    final String targetHost = extractPrimaryDomain(parsed, rawHost);
                    final String targetUrl = !currentUrl.isEmpty()
                        ? currentUrl
                        : (!targetHost.isEmpty() ? ("https://" + targetHost + "/") : "");
                    VeilCookieManager.importCookiesToContainer(containerId, targetUrl, parsed);
                    VeilGeckoRuntime rt = mController != null ? mController.getGeckoRuntime() : null;
                    if (rt != null) {
                        rt.importCookiesAsync(containerId, targetUrl, targetHost, parsed,
                            new VeilGeckoRuntime.CookieOpCallback() {
                                @Override
                                public void onComplete(boolean ok, int count, String error) {
                                    if (ok) {
                                        if (mController != null) {
                                            mController.notifyCookieInjectionCompleted(
                                                containerId, !targetUrl.isEmpty() ? targetUrl : targetHost
                                            );
                                        }
                                        reloadOrNavigateForInjectedContainer(containerId, targetUrl);
                                        AcidFeedback.ok(ctx, AcidLocale.tr("已注入 ") + count + AcidLocale.tr(" 条 Cookie 到当前容器，正在刷新登录..."));
                                        refreshActivePage();
                                    } else {
                                        AcidFeedback.error(ctx, error != null ? error : AcidLocale.tr("Cookie 注入失败"));
                                    }
                                }
                            });
                        return true;
                    }
                    if (mController != null) {
                        mController.notifyCookieInjectionCompleted(
                            containerId, !targetUrl.isEmpty() ? targetUrl : targetHost
                        );
                    }
                    reloadOrNavigateForInjectedContainer(containerId, targetUrl);
                    AcidFeedback.ok(ctx, AcidLocale.tr("已注入 ") + parsed.size() + AcidLocale.tr(" 条 Cookie 到当前容器，正在刷新登录..."));
                    refreshActivePage();
                    return true;
                }
            })
            .show();
    }

    private void promptSaveSnapshotDialog(
        final Context ctx,
        final boolean dark,
        final VeilCookieManager cookieMgr,
        final String containerId,
        final String host,
        final List<VeilCookieManager.CookieEntry> entries,
        final boolean isHttps
    ) {
        if (cookieMgr == null) return;
        final EditText et = AcidWidgets.inputField(
            ctx,
            dark,
            host + " (" + entries.size() + ")",
            "输入快照备注名",
            true
        );
        new AcidDialog(ctx, dark)
            .setTitle("保存 Cookie 快照")
            .setCustomView(et)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    String label = et.getText() != null ? et.getText().toString().trim() : "";
                    cookieMgr.saveSnapshot(containerId, host, label, entries, isHttps);
                    if (mController != null && mController.getContainerManager() != null) {
                        mController.getContainerManager().recordKnownSiteHost(containerId, host);
                    }
                    AcidFeedback.ok(ctx, AcidLocale.tr("已保存 Cookie 快照到保险箱"));
                    refreshActivePage();
                    return true;
                }
            })
            .show();
    }

    private void extractAndCopyLocalStorage(final Context ctx) {
        if (mController == null) return;
        BrowserController.TabSession tab = mController.getActiveTab();
        if (tab != null && tab.usingGecko) {
            AcidFeedback.warn(ctx, AcidLocale.tr("Gecko 引擎网页暂不支持直接提取 localStorage，请使用 Cookie 导入/导出"));
            return;
        }
        if (tab == null || tab.webView == null || resolveCurrentPageUrl().isEmpty()) {
            AcidFeedback.warn(ctx, AcidLocale.tr("请先打开一个网页"));
            return;
        }
        final WebView wv = tab.webView;
        wv.evaluateJavascript(VeilCookieManager.buildLocalStorageExtractJs(), new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                String decoded = decodeJsStringResult(value);
                if (decoded == null || decoded.trim().isEmpty() || "{}".equals(decoded.trim())) {
                    AcidFeedback.warn(ctx, AcidLocale.tr("当前页面 localStorage 为空"));
                    return;
                }
                copyToClipboard(ctx, "Veil localStorage", decoded);
                AcidFeedback.ok(ctx, AcidLocale.tr("已复制当前页面 localStorage JSON"));
            }
        });
    }

    private static String decodeJsStringResult(String raw) {
        if (raw == null || "null".equals(raw)) return "";
        String s = raw.trim();
        if (s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray("[" + s + "]");
                return arr.optString(0, s);
            } catch (Throwable ignored) {}
        }
        return s;
    }

    private static String extractPrimaryDomain(List<VeilCookieManager.CookieEntry> entries, String fallbackHost) {
        if (fallbackHost != null && !fallbackHost.trim().isEmpty()) {
            String clean = fallbackHost.trim().toLowerCase(Locale.ROOT);
            while (clean.startsWith(".")) clean = clean.substring(1);
            if (!clean.isEmpty()) return clean;
        }
        if (entries != null) {
            for (VeilCookieManager.CookieEntry e : entries) {
                if (e == null || e.domain == null) continue;
                String d = e.domain.trim().toLowerCase(Locale.ROOT);
                while (d.startsWith(".")) d = d.substring(1);
                if (!d.isEmpty()) return d;
            }
        }
        return "";
    }

    private boolean isBlankOrHomeTab(BrowserController.TabSession tab) {
        if (tab == null || tab.url == null) return true;
        String u = tab.url.trim();
        if (u.isEmpty() || "about:blank".equalsIgnoreCase(u) || "acid://home".equalsIgnoreCase(u)) {
            return true;
        }
        if (mController != null && mController.isHomeUrl(u)) {
            return true;
        }
        return VeilCookieManager.extractRawHost(u).isEmpty();
    }

    private void reloadOrNavigateForInjectedContainer(String containerId, String fallbackNavUrl) {
        if (mController == null) return;
        String normCid = VeilContainerManager.normalizeContainerId(containerId);
        BrowserController.TabSession active = mController.getActiveTab();
        if (active != null && normCid.equals(active.containerId)) {
            if (!isBlankOrHomeTab(active)) {
                mController.reloadActiveTabBypassCache();
            } else if (fallbackNavUrl != null && !fallbackNavUrl.trim().isEmpty()) {
                mController.loadUrl(fallbackNavUrl);
            }
            return;
        }
        List<BrowserController.TabSession> tabs = mController.getTabs();
        if (tabs != null) {
            for (BrowserController.TabSession t : tabs) {
                if (t != null && normCid.equals(t.containerId)) {
                    mController.switchToTab(t.id);
                    if (!isBlankOrHomeTab(t)) {
                        mController.reloadActiveTabBypassCache();
                    } else if (fallbackNavUrl != null && !fallbackNavUrl.trim().isEmpty()) {
                        mController.loadUrl(fallbackNavUrl);
                    }
                    return;
                }
            }
        }
        if (fallbackNavUrl != null && !fallbackNavUrl.trim().isEmpty()) {
            mController.openNewTabInContainer(fallbackNavUrl, normCid, true);
        }
    }

    private void reloadActiveTabIfMatchingContainer(String containerId) {
        if (mController == null) return;
        BrowserController.TabSession tab = mController.getActiveTab();
        if (tab != null
            && VeilContainerManager.normalizeContainerId(containerId).equals(tab.containerId)
            && !resolveCurrentPageUrl().isEmpty()) {
            mController.reloadActiveTabBypassCache();
        }
    }

    public static void copyToClipboard(Context ctx, String label, String text) {
        if (ctx == null || text == null) return;
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(label, text));
            }
        } catch (Throwable ignored) {}
    }

    private static View buildColorDot(Context ctx, int color, int sizeDp) {
        View v = new View(ctx);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(color);
        v.setBackground(gd);
        int px = AcidTheme.dp(ctx, sizeDp);
        v.setLayoutParams(new LinearLayout.LayoutParams(px, px));
        return v;
    }

    private static TextView buildActionButton(
        Context ctx,
        boolean dark,
        String label,
        int accent,
        boolean filled,
        View.OnClickListener listener
    ) {
        TextView btn = new TextView(ctx);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8));
        if (filled) {
            btn.setTextColor(AcidTheme.onColor(accent));
            btn.setBackground(AcidTheme.interactiveBg(
                ctx, accent, AcidTheme.adjustPressFill(accent, dark), 0, AcidTheme.RADIUS_CONTROL
            ));
        } else {
            btn.setTextColor(accent);
            btn.setBackground(AcidTheme.interactiveBg(
                ctx,
                AcidTheme.softTint(accent, dark ? 30 : 20),
                AcidTheme.rowPressed(dark),
                AcidTheme.softTint(accent, 90),
                AcidTheme.RADIUS_CONTROL
            ));
        }
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setOnClickListener(listener);
        return btn;
    }

    private static TextView buildIntervalPill(
        Context ctx,
        boolean dark,
        String text,
        boolean active,
        int accentColor,
        View.OnClickListener listener
    ) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tv.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tv.setTextColor(active ? AcidTheme.onColor(accentColor) : AcidTheme.muted(dark));
        tv.setPadding(AcidTheme.dp(ctx, 4), AcidTheme.dp(ctx, 5), AcidTheme.dp(ctx, 4), AcidTheme.dp(ctx, 5));
        if (active) {
            tv.setBackground(AcidTheme.interactiveBg(
                ctx, accentColor, AcidTheme.adjustPressFill(accentColor, dark), 0, AcidTheme.RADIUS_BADGE
            ));
        } else {
            tv.setBackground(AcidTheme.interactiveBg(
                ctx, AcidTheme.subtle(dark), AcidTheme.rowPressed(dark), AcidTheme.border(dark), AcidTheme.RADIUS_BADGE
            ));
        }
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(listener);
        return tv;
    }

    private static int parseColorSafe(String hex, int fallback) {
        if (hex == null || hex.trim().isEmpty()) return fallback;
        try {
            return Color.parseColor(hex.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }
}
