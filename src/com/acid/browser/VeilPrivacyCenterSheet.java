package com.acid.browser;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Veil Privacy, Site Permissions (Mic / Camera / Location / Protected Media) & Site Data Center.
 *
 * <p>Provides 3 sub-tabs on {@link AcidBottomSheetView}:
 * <ul>
 *   <li>Tab 0: Current Site permissions & one-tap data clear (strictly isolated by container)</li>
 *   <li>Tab 1: Global anti-tracking switches (3rd-party cookies, GPC, autoplay, default blocks)</li>
 *   <li>Tab 2: Per-container site cookies & storage inspection / cleanup</li>
 * </ul>
 */
public class VeilPrivacyCenterSheet extends AcidBottomSheetView {

    public interface OnPrivacyActionListener {
        void onSiteDataCleared(String containerId, String host);
        void onOpenCookieKeepAliveRequested();
    }

    public static final int TAB_CURRENT_SITE = 0;
    public static final int TAB_PRIVACY_SWITCHES = 1;
    public static final int TAB_SITE_DATA = 2;

    private final BrowserController mController;
    private final OnPrivacyActionListener mActionListener;

    private int mActiveTab = TAB_CURRENT_SITE;
    private String mSelectedContainerId = VeilContainerManager.DEFAULT_CONTAINER_ID;
    private String mInspectedUrl = "";

    public VeilPrivacyCenterSheet(
        Context context,
        BrowserController controller,
        OnPrivacyActionListener listener
    ) {
        super(context);
        mController = controller;
        mActionListener = listener;
        setRootPage(buildRootPage());
    }

    public void prepareDefault() {
        BrowserController.TabSession active = mController != null ? mController.getActiveTab() : null;
        String cid = active != null ? active.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;
        String url = active != null ? active.url : "";
        prepareForSite(cid, url, TAB_CURRENT_SITE);
    }

    public void prepareForSite(String containerId, String currentUrl, int tab) {
        mSelectedContainerId = VeilContainerManager.normalizeContainerId(containerId);
        mInspectedUrl = currentUrl != null ? currentUrl : "";
        mActiveTab = tab;
    }

    @Override
    protected void onResetToRootPage() {
        BrowserController.TabSession active = mController != null ? mController.getActiveTab() : null;
        mSelectedContainerId = active != null
            ? VeilContainerManager.normalizeContainerId(active.containerId)
            : VeilContainerManager.DEFAULT_CONTAINER_ID;
        mInspectedUrl = active != null && active.url != null ? active.url : "";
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

    public void renderContent() {
        setRootPage(buildRootPage());
    }

    private SheetPage buildRootPage() {
        return new SheetPage("隐私与权限中心", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                if (mController == null) return;
                final Context ctx = getContext();
                int accent = AcidTheme.accent(mIsDarkMode);

                // Ensure selected container still exists
                VeilContainerManager cm = mController.getContainerManager();
                if (cm != null && !cm.hasContainer(mSelectedContainerId)) {
                    mSelectedContainerId = VeilContainerManager.DEFAULT_CONTAINER_ID;
                }

                // Segmented Sub-Tab Bar
                pinned.addView(AcidWidgets.segmentedTabs(
                    ctx,
                    mIsDarkMode,
                    new String[]{"当前网站", "权限与开关", "网站数据"},
                    mActiveTab,
                    accent,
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

                if (mActiveTab == TAB_CURRENT_SITE) {
                    renderCurrentSiteTab(ctx, container);
                } else if (mActiveTab == TAB_PRIVACY_SWITCHES) {
                    renderPrivacySwitchesTab(ctx, container);
                } else {
                    renderSiteDataTab(ctx, container);
                }
            }
        });
    }

    // ------------------------------------------------------------------ Tab 0: Current Site

    private void renderCurrentSiteTab(final Context ctx, LinearLayout container) {
        final VeilSitePrivacyManager pm = mController.getSitePrivacyManager();
        VeilContainerManager cm = mController.getContainerManager();
        if (pm == null || cm == null) return;

        renderContainerSelectorStrip(ctx, container);

        final VeilContainerManager.Container curC = cm.resolveContainer(mSelectedContainerId);
        final String cid = curC.id;
        String currentUrl = mInspectedUrl;
        if (TextUtils.isEmpty(currentUrl)) {
            BrowserController.TabSession active = mController.getActiveTab();
            if (active != null && active.url != null) currentUrl = active.url;
        }
        final String normOrigin = VeilSitePrivacyManager.normalizeOrigin(currentUrl);
        final String regHost = VeilCookieManager.extractRegistrableHost(currentUrl);
        int accent = AcidTheme.accent(mIsDarkMode);
        int cColor = parseColorSafe(curC.color, accent);

        if (!normOrigin.isEmpty()) {
            List<VeilCookieManager.CookieEntry> entries =
                VeilCookieManager.readEntriesForUrlAndHost(cid, currentUrl, regHost);
            int totalCookies = entries.size();
            int sessionCookies = 0;
            for (int i = 0; i < entries.size(); i++) {
                VeilCookieManager.CookieEntry e = entries.get(i);
                if (e != null && !VeilCookieManager.isAnonymousNoiseCookieName(e.name)) {
                    sessionCookies++;
                }
            }

            // Site Hero Card
            LinearLayout hero = AcidWidgets.heroCard(ctx, mIsDarkMode, cColor);
            LinearLayout topRow = new LinearLayout(ctx);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            AcidIcons.SvgIconView iconView = new AcidIcons.SvgIconView(
                ctx, AcidIcons.ICON_PRIVACY, cColor, 24
            );
            topRow.addView(iconView);

            LinearLayout col = new LinearLayout(ctx);
            col.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            );
            colLp.leftMargin = AcidTheme.dp(ctx, 10);
            colLp.rightMargin = AcidTheme.dp(ctx, 8);

            TextView tvOrigin = new TextView(ctx);
            tvOrigin.setText(normOrigin);
            tvOrigin.setTextColor(AcidTheme.text(mIsDarkMode));
            tvOrigin.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_HERO);
            tvOrigin.setTypeface(Typeface.DEFAULT_BOLD);
            tvOrigin.setSingleLine(true);
            tvOrigin.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            col.addView(tvOrigin);

            TextView tvSub = new TextView(ctx);
            tvSub.setText(AcidLocale.tr("会话 Cookie: ") + sessionCookies
                + AcidLocale.tr(" · 全部 Cookie: ") + totalCookies);
            tvSub.setTextColor(AcidTheme.muted(mIsDarkMode));
            tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
            col.addView(tvSub);

            topRow.addView(col, colLp);
            topRow.addView(AcidWidgets.statusTag(
                ctx, mIsDarkMode, "● " + AcidLocale.tr(curC.label), cColor
            ));
            hero.addView(topRow);
            container.addView(hero);

            // Per-site Permissions Card
            container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "站点权限（按容器隔离）"));

            View[] permRows = new View[VeilSitePrivacyManager.ALL_PERMISSIONS.length];
            for (int i = 0; i < VeilSitePrivacyManager.ALL_PERMISSIONS.length; i++) {
                final String permType = VeilSitePrivacyManager.ALL_PERMISSIONS[i];
                final String explicitPolicy = pm.getSitePermission(cid, normOrigin, permType);
                final String effectivePolicy = pm.resolveEffectivePolicy(cid, normOrigin, permType);
                String badgeText = formatPolicyLabel(explicitPolicy, effectivePolicy);
                permRows[i] = AcidWidgets.navRow(
                    ctx,
                    mIsDarkMode,
                    iconForPermission(permType),
                    colorForPolicy(effectivePolicy, accent),
                    labelForPermission(permType),
                    subtitleForPermission(permType),
                    badgeText,
                    true,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            showSitePermissionPickerDialog(ctx, pm, cid, curC.label, normOrigin, permType);
                        }
                    }
                );
            }
            container.addView(AcidWidgets.groupCard(ctx, mIsDarkMode, permRows));

            // Quick Actions for Current Site
            final String finalUrl = currentUrl;
            container.addView(AcidWidgets.groupCard(
                ctx,
                mIsDarkMode,
                AcidWidgets.navRow(
                    ctx,
                    mIsDarkMode,
                    AcidIcons.ICON_RELOAD,
                    accent,
                    "重置当前网站权限为默认",
                    "",
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            pm.clearSitePermissions(cid, normOrigin);
                            AcidFeedback.ok(ctx, "已重置当前网站权限");
                            refreshActivePage();
                        }
                    }
                ),
                AcidWidgets.dangerRow(
                    ctx,
                    mIsDarkMode,
                    AcidIcons.ICON_TRASH,
                    "清除当前网站 Cookie 与存储",
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            confirmClearSiteData(ctx, cid, curC.label, finalUrl, regHost);
                        }
                    }
                )
            ));

            if (VeilContainerEnv.isGoogleAuthUrl(finalUrl)) {
                container.addView(AcidWidgets.descriptionText(
                    ctx,
                    mIsDarkMode,
                    "提示：若之前旧版曾在 Google 登录失败并被种下风控 Cookie，请先点击上方「清除当前网站 Cookie 与存储」后再重新登录。"
                ));
            }
        } else {
            LinearLayout infoCard = AcidWidgets.contentCard(ctx, mIsDarkMode);
            TextView tvInfo = new TextView(ctx);
            tvInfo.setText(AcidLocale.tr("当前不在真实网页（如主页或空白页）。打开任意网页后，可在此管理该站点的麦克风、摄像头、位置、DRM 权限及 Cookie 数据。"));
            tvInfo.setTextColor(AcidTheme.muted(mIsDarkMode));
            tvInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
            tvInfo.setLineSpacing(AcidTheme.dp(ctx, 2.5f), 1f);
            infoCard.addView(tvInfo);
            container.addView(infoCard);
        }

        // Configured Site Rules in this Container
        List<VeilSitePrivacyManager.SiteRule> rules = pm.listRulesForContainer(cid);
        container.addView(AcidWidgets.sectionHeaderRow(
            ctx,
            mIsDarkMode,
            "当前容器已配置站点",
            rules.size() + " 个",
            accent
        ));
        if (rules.isEmpty()) {
            container.addView(AcidWidgets.descriptionText(
                ctx, mIsDarkMode, "当前容器尚无自定义站点权限规则。"
            ));
        } else {
            for (int i = 0; i < rules.size(); i++) {
                final VeilSitePrivacyManager.SiteRule rule = rules.get(i);
                String summary = buildRuleSummary(rule);
                container.addView(new AcidWidgets.ListRow()
                    .leadingIcon(AcidIcons.ICON_GLOBE, cColor)
                    .title(rule.origin)
                    .subtitle(summary)
                    .trailingText(ctx, mIsDarkMode, AcidLocale.tr("管理"))
                    .onClick(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            mInspectedUrl = rule.origin;
                            refreshActivePage();
                        }
                    })
                    .onLongClick(new View.OnLongClickListener() {
                        @Override
                        public boolean onLongClick(View v) {
                            AcidDialogs.confirmDanger(
                                ctx,
                                mIsDarkMode,
                                "清除站点权限规则",
                                "确定清除「" + rule.origin + "」在当前容器中的全部权限规则吗？",
                                "清除",
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        pm.clearSitePermissions(cid, rule.origin);
                                        refreshActivePage();
                                        AcidFeedback.info(ctx, "已清除站点权限规则");
                                    }
                                }
                            );
                            return true;
                        }
                    })
                    .build(ctx, mIsDarkMode));
            }
        }
    }

    // ------------------------------------------------------------------ Tab 1: Privacy Switches

    private void renderPrivacySwitchesTab(final Context ctx, LinearLayout container) {
        final VeilSitePrivacyManager pm = mController.getSitePrivacyManager();
        if (pm == null) return;
        int accent = AcidTheme.accent(mIsDarkMode);

        container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "反追踪与全局隐私开关"));
        container.addView(AcidWidgets.groupCard(
            ctx,
            mIsDarkMode,
            AcidWidgets.switchRow(
                ctx,
                mIsDarkMode,
                AcidIcons.ICON_COOKIE,
                accent,
                "阻止第三方 Cookie",
                "禁用跨站第三方追踪 Cookie（可能影响部分三方登录弹窗）",
                pm.isBlockThirdPartyCookies(),
                new AcidWidgets.OnToggleListener() {
                    @Override
                    public void onToggle(boolean isChecked) {
                        pm.setBlockThirdPartyCookies(isChecked);
                        mController.syncPrivacySettingsToTabs();
                        AcidFeedback.info(ctx, isChecked ? "已开启阻止第三方 Cookie" : "已允许第三方 Cookie");
                    }
                }
            ),
            AcidWidgets.switchRow(
                ctx,
                mIsDarkMode,
                AcidIcons.ICON_PRIVACY,
                accent,
                "发送 GPC 隐私信号",
                "向网站发送 Sec-GPC: 1 请求头与 navigator.globalPrivacyControl",
                pm.isGpcEnabled(),
                new AcidWidgets.OnToggleListener() {
                    @Override
                    public void onToggle(boolean isChecked) {
                        pm.setGpcEnabled(isChecked);
                        mController.syncPrivacySettingsToTabs();
                        AcidFeedback.info(ctx, isChecked ? "已开启 GPC 信号" : "已关闭 GPC 信号");
                    }
                }
            ),
            AcidWidgets.switchRow(
                ctx,
                mIsDarkMode,
                AcidIcons.ICON_FILE_VIDEO,
                accent,
                "阻止媒体自动播放",
                "要求有声视频/音频必须由用户手势触发播放",
                pm.isBlockAutoplayMedia(),
                new AcidWidgets.OnToggleListener() {
                    @Override
                    public void onToggle(boolean isChecked) {
                        pm.setBlockAutoplayMedia(isChecked);
                        mController.syncPrivacySettingsToTabs();
                        AcidFeedback.info(ctx, isChecked ? "已开启阻止媒体自动播放" : "已允许媒体自动播放");
                    }
                }
            )
        ));

        container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "Google 登录兼容模式"));
        LinearLayout googleCard = AcidWidgets.contentCard(ctx, mIsDarkMode);
        LinearLayout gHeader = new LinearLayout(ctx);
        gHeader.setOrientation(LinearLayout.HORIZONTAL);
        gHeader.setGravity(Gravity.CENTER_VERTICAL);
        gHeader.addView(new AcidIcons.SvgIconView(ctx, AcidIcons.ICON_SHIELD, AcidTheme.COLOR_GREEN, 18));
        TextView gTitle = new TextView(ctx);
        gTitle.setText(AcidLocale.tr("登录 accounts.google.com 兼容策略"));
        gTitle.setTextColor(AcidTheme.text(mIsDarkMode));
        gTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        gTitle.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams gtLp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        );
        gtLp.leftMargin = AcidTheme.dp(ctx, 8);
        gHeader.addView(gTitle, gtLp);
        googleCard.addView(gHeader);

        TextView gDesc = new TextView(ctx);
        gDesc.setText(AcidLocale.tr("登录期间自动切换真实同源 Chromium 身份并暂停隔离 JS Hook，离开后自动恢复原容器指纹"));
        gDesc.setTextColor(AcidTheme.muted(mIsDarkMode));
        gDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        gDesc.setLineSpacing(AcidTheme.dp(ctx, 2f), 1f);
        LinearLayout.LayoutParams gdLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        gdLp.topMargin = AcidTheme.dp(ctx, 4);
        gdLp.bottomMargin = AcidTheme.dp(ctx, 10);
        googleCard.addView(gDesc, gdLp);

        final String curGoogleMode = pm.getGoogleSignInMode();
        int modeIdx = 0;
        if (VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_CLEAN_CHROME.equals(curGoogleMode)) {
            modeIdx = 1;
        } else if (VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_OFF.equals(curGoogleMode)) {
            modeIdx = 2;
        }
        final String[] modeValues = new String[]{
            VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_EDGE,
            VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_CLEAN_CHROME,
            VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_OFF
        };
        LinearLayout modeBar = AcidWidgets.segmentedTabs(
            ctx,
            mIsDarkMode,
            new String[]{"Edge 兼容(推荐)", "纯净 Chrome", "关闭"},
            modeIdx,
            AcidTheme.COLOR_GREEN,
            new AcidWidgets.OnTabSelectedListener() {
                @Override
                public void onTabSelected(int index) {
                    if (index < 0 || index >= modeValues.length) return;
                    String nextMode = modeValues[index];
                    if (nextMode.equals(pm.getGoogleSignInMode())) return;
                    pm.setGoogleSignInMode(nextMode);
                    mController.syncPrivacySettingsToTabs();
                    if (VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_OFF.equals(nextMode)) {
                        AcidFeedback.info(ctx, "已关闭 Google 登录兼容模式");
                    } else if (VeilSitePrivacyManager.GOOGLE_SIGNIN_MODE_CLEAN_CHROME.equals(nextMode)) {
                        AcidFeedback.info(ctx, "已切换为纯净 Chrome 登录模式");
                    } else {
                        AcidFeedback.info(ctx, "已切换为 Edge 兼容登录模式");
                    }
                    refreshActivePage();
                }
            }
        );
        ((LinearLayout.LayoutParams) modeBar.getLayoutParams()).bottomMargin = 0;
        googleCard.addView(modeBar);
        container.addView(googleCard);

        container.addView(AcidWidgets.descriptionText(
            ctx,
            mIsDarkMode,
            "共享高风险 IP 易触发 Google 异常验证，建议优先切换干净住宅/低风险代理节点并先清一次 accounts.google.com 数据"
        ));

        container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "默认硬件权限策略"));
        container.addView(AcidWidgets.groupCard(
            ctx,
            mIsDarkMode,
            AcidWidgets.switchRow(
                ctx,
                mIsDarkMode,
                AcidIcons.ICON_GLOBE,
                AcidTheme.COLOR_ORANGE,
                "默认拒绝位置权限请求",
                "未单独授权的网站请求定位时直接拒绝，不再弹窗",
                pm.isDefaultBlockLocation(),
                new AcidWidgets.OnToggleListener() {
                    @Override
                    public void onToggle(boolean isChecked) {
                        pm.setDefaultBlockLocation(isChecked);
                        AcidFeedback.info(ctx, isChecked ? "已默认拒绝位置请求" : "已恢复位置请求询问");
                    }
                }
            ),
            AcidWidgets.switchRow(
                ctx,
                mIsDarkMode,
                AcidIcons.ICON_EYE,
                AcidTheme.COLOR_ORANGE,
                "默认拒绝摄像头权限请求",
                "未单独授权的网站请求摄像头时直接拒绝，不再弹窗",
                pm.isDefaultBlockCamera(),
                new AcidWidgets.OnToggleListener() {
                    @Override
                    public void onToggle(boolean isChecked) {
                        pm.setDefaultBlockCamera(isChecked);
                        AcidFeedback.info(ctx, isChecked ? "已默认拒绝摄像头请求" : "已恢复摄像头请求询问");
                    }
                }
            )
        ));

        container.addView(AcidWidgets.descriptionText(
            ctx,
            mIsDarkMode,
            "说明：单站点在某个容器中明确设置为「允许」或「拒绝」时，优先级高于全局默认拒绝开关；Android 系统运行时权限仅在您同意网页授权后才会向系统申请。"
        ));
    }

    // ------------------------------------------------------------------ Tab 2: Site Data & Cookies

    private void renderSiteDataTab(final Context ctx, LinearLayout container) {
        VeilContainerManager cm = mController.getContainerManager();
        if (cm == null) return;

        renderContainerSelectorStrip(ctx, container);

        final VeilContainerManager.Container curC = cm.resolveContainer(mSelectedContainerId);
        final String cid = curC.id;
        int accent = AcidTheme.accent(mIsDarkMode);
        int cColor = parseColorSafe(curC.color, accent);

        Set<String> hosts = new LinkedHashSet<String>();
        String tmpActiveUrl = mInspectedUrl;
        if (TextUtils.isEmpty(tmpActiveUrl)) {
            BrowserController.TabSession active = mController.getActiveTab();
            if (active != null && active.url != null) tmpActiveUrl = active.url;
        }
        final String activeUrl = tmpActiveUrl != null ? tmpActiveUrl : "";
        final String currentRegHost = VeilCookieManager.extractRegistrableHost(activeUrl);
        if (!currentRegHost.isEmpty()) {
            hosts.add(currentRegHost);
        }
        if (curC.knownSiteHosts != null) {
            hosts.addAll(curC.knownSiteHosts);
        }

        container.addView(AcidWidgets.sectionHeaderRow(
            ctx,
            mIsDarkMode,
            "网站数据与 Cookie（" + AcidLocale.tr(curC.label) + "）",
            hosts.size() + " 个站点",
            cColor
        ));

        if (hosts.isEmpty()) {
            container.addView(AcidWidgets.emptyState(
                ctx, mIsDarkMode, AcidIcons.ICON_COOKIE, "当前容器暂无已记录的站点 Cookie 数据"
            ));
        } else {
            for (final String host : hosts) {
                final String probeUrl = (!currentRegHost.isEmpty() && host.equals(currentRegHost)
                    && activeUrl != null && activeUrl.startsWith("http"))
                    ? activeUrl
                    : ("https://" + host + "/");
                List<VeilCookieManager.CookieEntry> entries =
                    VeilCookieManager.readEntriesForUrlAndHost(cid, probeUrl, host);
                int total = entries.size();
                int meaningful = 0;
                StringBuilder keyPreview = new StringBuilder();
                for (int i = 0; i < entries.size(); i++) {
                    VeilCookieManager.CookieEntry e = entries.get(i);
                    if (e == null || e.name.isEmpty()) continue;
                    if (!VeilCookieManager.isAnonymousNoiseCookieName(e.name)) {
                        meaningful++;
                    }
                    if (keyPreview.length() > 0 && i < 4) keyPreview.append(", ");
                    if (i < 4) keyPreview.append(e.name);
                }
                if (entries.size() > 4) keyPreview.append(" ...");

                int kaCount = mController.countKeepAliveRulesForHost(cid, host);
                String sub = AcidLocale.tr("会话 Cookie: ") + meaningful
                    + AcidLocale.tr(" · 全部: ") + total
                    + (kaCount > 0 ? AcidLocale.tr(" · 已绑定保活") : "");
                if (keyPreview.length() > 0) {
                    sub = sub + "\n" + keyPreview.toString();
                }

                LinearLayout row = new AcidWidgets.ListRow()
                    .leadingIcon(AcidIcons.ICON_COOKIE, meaningful > 0 ? cColor : AcidTheme.muted(mIsDarkMode))
                    .title(host)
                    .subtitle(sub)
                    .trailingText(ctx, mIsDarkMode, AcidLocale.tr("清除"))
                    .onClick(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            confirmClearSiteData(ctx, cid, curC.label, probeUrl, host);
                        }
                    })
                    .build(ctx, mIsDarkMode);
                container.addView(row);
            }
        }

        // Actions Card
        container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "快捷操作"));
        container.addView(AcidWidgets.groupCard(
            ctx,
            mIsDarkMode,
            mActionListener != null ? AcidWidgets.navRow(
                ctx,
                mIsDarkMode,
                AcidIcons.ICON_HEARTBEAT,
                accent,
                "打开 Cookie 与保活控制台",
                "导入导出 Cookie 快照 · 自动保活调度",
                "",
                true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (mActionListener != null) {
                            mActionListener.onOpenCookieKeepAliveRequested();
                        }
                    }
                }
            ) : null,
            !hosts.isEmpty() ? AcidWidgets.dangerRow(
                ctx,
                mIsDarkMode,
                AcidIcons.ICON_TRASH,
                "清除当前容器全部已知站点 Cookie",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        AcidDialogs.confirmDanger(
                            ctx,
                            mIsDarkMode,
                            "清除容器站点数据",
                            "确定清除容器「" + AcidLocale.tr(curC.label) + "」下全部已知站点的 Cookie 与存储数据吗？（保活规则将保留）",
                            "全部清除",
                            new Runnable() {
                                @Override
                                public void run() {
                                    int cleared = 0;
                                    for (String h : new ArrayList<String>(curC.knownSiteHosts)) {
                                        cleared += mController.clearSiteDataForContainerHost(cid, "https://" + h + "/", h, false);
                                    }
                                    if (!currentRegHost.isEmpty()) {
                                        cleared += mController.clearSiteDataForContainerHost(cid, activeUrl, currentRegHost, false);
                                    }
                                    if (mActionListener != null) {
                                        mActionListener.onSiteDataCleared(cid, currentRegHost);
                                    }
                                    refreshActivePage();
                                    AcidFeedback.ok(ctx, "已清除容器站点数据 (" + cleared + " 条 Cookie)");
                                }
                            }
                        );
                    }
                }
            ) : null
        ));
    }

    // ------------------------------------------------------------------ Helpers

    private void renderContainerSelectorStrip(final Context ctx, LinearLayout container) {
        VeilContainerManager cm = mController.getContainerManager();
        if (cm == null) return;
        List<VeilContainerManager.Container> all = cm.listContainers();
        if (all == null || all.isEmpty()) return;

        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout.LayoutParams hsvLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        hsvLp.bottomMargin = AcidTheme.dp(ctx, 10);

        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);

        for (int i = 0; i < all.size(); i++) {
            final VeilContainerManager.Container c = all.get(i);
            if (c == null) continue;
            boolean sel = c.id.equals(mSelectedContainerId);
            int cColor = parseColorSafe(c.color, AcidTheme.accent(mIsDarkMode));

            LinearLayout chip = new LinearLayout(ctx);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            int pH = AcidTheme.dp(ctx, 10);
            int pV = AcidTheme.dp(ctx, 5);
            chip.setPadding(pH, pV, pH, pV);
            chip.setClickable(true);
            chip.setFocusable(true);
            if (sel) {
                chip.setBackground(AcidTheme.interactiveBg(
                    ctx, cColor, AcidTheme.adjustPressFill(cColor, mIsDarkMode), 0, AcidTheme.RADIUS_PILL
                ));
            } else {
                chip.setBackground(AcidTheme.interactiveBg(
                    ctx, AcidTheme.menuItemBg(mIsDarkMode), AcidTheme.rowPressed(mIsDarkMode),
                    AcidTheme.border(mIsDarkMode), AcidTheme.RADIUS_PILL
                ));
            }

            View dot = new View(ctx);
            GradientDrawable gd = new GradientDrawable();
            gd.setShape(GradientDrawable.OVAL);
            gd.setColor(cColor);
            gd.setStroke(AcidTheme.dp(ctx, 1), Color.argb(90, 255, 255, 255));
            dot.setBackground(gd);
            int dotPx = AcidTheme.dp(ctx, 7);
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dotPx, dotPx);
            dLp.rightMargin = AcidTheme.dp(ctx, 5);
            chip.addView(dot, dLp);

            TextView tv = new TextView(ctx);
            tv.setText(AcidLocale.tr(c.label));
            tv.setTextColor(sel ? AcidTheme.onColor(cColor) : AcidTheme.muted(mIsDarkMode));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setSingleLine(true);
            chip.addView(tv);

            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (!c.id.equals(mSelectedContainerId)) {
                        mSelectedContainerId = c.id;
                        refreshActivePage();
                    }
                }
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            if (i > 0) lp.leftMargin = AcidTheme.dp(ctx, 6);
            bar.addView(chip, lp);
        }

        hsv.addView(bar);
        container.addView(hsv, hsvLp);
    }

    private void showSitePermissionPickerDialog(
        final Context ctx,
        final VeilSitePrivacyManager pm,
        final String containerId,
        String containerLabel,
        final String origin,
        final String permType
    ) {
        String current = pm.getSitePermission(containerId, origin, permType);
        final String[] policies = new String[]{
            VeilSitePrivacyManager.POLICY_ASK,
            VeilSitePrivacyManager.POLICY_ALLOW,
            VeilSitePrivacyManager.POLICY_DENY
        };
        String[] labels = new String[]{
            AcidLocale.tr("询问 (默认)"),
            AcidLocale.tr("始终允许"),
            AcidLocale.tr("拒绝")
        };
        int checked = 0;
        for (int i = 0; i < policies.length; i++) {
            if (policies[i].equals(current)) {
                checked = i;
                break;
            }
        }
        new AcidDialog(ctx, mIsDarkMode)
            .setRawTitle(AcidLocale.tr(labelForPermission(permType)) + " · " + AcidLocale.tr(containerLabel))
            .setRawMessage(origin)
            .setSingleChoiceItems(labels, checked, new AcidDialog.OnSingleChoiceListener() {
                @Override
                public void onItemSelected(Dialog dialog, int which) {
                    if (which >= 0 && which < policies.length) {
                        pm.setSitePermission(containerId, origin, permType, policies[which]);
                        dialog.dismiss();
                        refreshActivePage();
                    }
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void confirmClearSiteData(
        final Context ctx,
        final String containerId,
        final String containerLabel,
        final String url,
        final String regHost
    ) {
        final String displayHost = !regHost.isEmpty() ? regHost : VeilCookieManager.extractRawHost(url);
        final int kaCount = mController.countKeepAliveRulesForHost(containerId, displayHost);
        String msg = "确定清除「" + displayHost + "」在容器「" + AcidLocale.tr(containerLabel) + "」中的 Cookie、本地存储及站点记录吗？";
        if (kaCount > 0) {
            msg = msg + "\n\n检测到该站点有 " + kaCount + " 条自动保活规则，是否同时移除保活规则？";
            new AcidDialog(ctx, mIsDarkMode)
                .setTitle("清除网站数据")
                .setRawMessage(msg)
                .setNeutralButton("仅清数据", false, new AcidDialog.OnActionListener() {
                    @Override
                    public boolean onAction(Dialog dialog) {
                        performClearSiteData(ctx, containerId, url, displayHost, false);
                        return true;
                    }
                })
                .setNegativeButton("取消", null)
                .setDangerButton("一并移除", new AcidDialog.OnActionListener() {
                    @Override
                    public boolean onAction(Dialog dialog) {
                        performClearSiteData(ctx, containerId, url, displayHost, true);
                        return true;
                    }
                })
                .show();
        } else {
            AcidDialogs.confirmDanger(
                ctx,
                mIsDarkMode,
                "清除网站数据",
                msg,
                "清除",
                new Runnable() {
                    @Override
                    public void run() {
                        performClearSiteData(ctx, containerId, url, displayHost, false);
                    }
                }
            );
        }
    }

    private void performClearSiteData(
        Context ctx,
        String containerId,
        String url,
        String host,
        boolean removeKeepAlive
    ) {
        int cleared = mController.clearSiteDataForContainerHost(containerId, url, host, removeKeepAlive);
        if (mActionListener != null) {
            mActionListener.onSiteDataCleared(containerId, host);
        }
        refreshActivePage();
        AcidFeedback.ok(ctx, "已清除「" + host + "」网站数据 (" + cleared + " 条 Cookie)");
    }

    private static int iconForPermission(String permType) {
        if (VeilSitePrivacyManager.PERM_MICROPHONE.equals(permType)) return AcidIcons.ICON_HEARTBEAT;
        if (VeilSitePrivacyManager.PERM_CAMERA.equals(permType)) return AcidIcons.ICON_EYE;
        if (VeilSitePrivacyManager.PERM_GEOLOCATION.equals(permType)) return AcidIcons.ICON_GLOBE;
        return AcidIcons.ICON_SHIELD;
    }

    public static String labelForPermission(String permType) {
        if (VeilSitePrivacyManager.PERM_MICROPHONE.equals(permType)) return "麦克风";
        if (VeilSitePrivacyManager.PERM_CAMERA.equals(permType)) return "摄像头";
        if (VeilSitePrivacyManager.PERM_GEOLOCATION.equals(permType)) return "位置信息";
        if (VeilSitePrivacyManager.PERM_PROTECTED_MEDIA.equals(permType)) return "受保护媒体 (DRM)";
        return permType;
    }

    private static String subtitleForPermission(String permType) {
        if (VeilSitePrivacyManager.PERM_MICROPHONE.equals(permType)) return "语音通话与音频录制";
        if (VeilSitePrivacyManager.PERM_CAMERA.equals(permType)) return "视频通话与拍照扫码";
        if (VeilSitePrivacyManager.PERM_GEOLOCATION.equals(permType)) return "精确与粗略地理位置";
        if (VeilSitePrivacyManager.PERM_PROTECTED_MEDIA.equals(permType)) return "加密流媒体播放标识 (Widevine)";
        return "";
    }

    private static String formatPolicyLabel(String explicitPolicy, String effectivePolicy) {
        if (VeilSitePrivacyManager.POLICY_ALLOW.equals(explicitPolicy)) return "允许";
        if (VeilSitePrivacyManager.POLICY_DENY.equals(explicitPolicy)) return "拒绝";
        if (VeilSitePrivacyManager.POLICY_DENY.equals(effectivePolicy)) return "默认拒绝";
        return "询问";
    }

    private int colorForPolicy(String effectivePolicy, int accent) {
        if (VeilSitePrivacyManager.POLICY_ALLOW.equals(effectivePolicy)) return AcidTheme.COLOR_GREEN;
        if (VeilSitePrivacyManager.POLICY_DENY.equals(effectivePolicy)) return AcidTheme.COLOR_RED;
        return accent;
    }

    private static String buildRuleSummary(VeilSitePrivacyManager.SiteRule rule) {
        if (rule == null || rule.permissions.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String perm : VeilSitePrivacyManager.ALL_PERMISSIONS) {
            String pol = rule.permissions.get(perm);
            if (pol == null || VeilSitePrivacyManager.POLICY_ASK.equals(pol)) continue;
            if (sb.length() > 0) sb.append(" · ");
            sb.append(AcidLocale.tr(labelForPermission(perm)))
                .append(": ")
                .append(AcidLocale.tr(VeilSitePrivacyManager.POLICY_ALLOW.equals(pol) ? "允许" : "拒绝"));
        }
        return sb.toString();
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
