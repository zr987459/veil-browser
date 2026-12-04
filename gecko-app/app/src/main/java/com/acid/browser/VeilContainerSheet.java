package com.acid.browser;

import android.app.Dialog;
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
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.ziro.veil.gecko.VeilGeckoRuntime;

import java.util.List;
import java.util.Locale;

/**
 * Multi-Container &amp; Per-Container Proxy Management Sheet built on {@link AcidBottomSheetView}.
 *
 * <p>Provides:
 * <ul>
 *   <li>Active container &amp; WebView proxy status capsule;</li>
 *   <li>Container cards (color dot, label, fingerprint summary, masked proxy, open tab count, keep status);</li>
 *   <li>One-tap "Open Tab in Container", Container Editor (preset / WebRTC / seed rotation / proxy / keep / 6s proxy test), and Delete with confirmation;</li>
 *   <li>"+ New Container" creation workflow.</li>
 * </ul>
 */
public class VeilContainerSheet extends AcidBottomSheetView {

    public interface OnContainerSheetActionListener {
        void onContainersChanged();
        void onOpenProxySubscriptions();
        void onPickProxyNode(String currentProxyUri, VeilProxySubscriptionSheet.OnNodeSelectedListener listener);
    }

    private final BrowserController mController;
    private final OnContainerSheetActionListener mListener;

    public VeilContainerSheet(
        Context context,
        BrowserController controller,
        OnContainerSheetActionListener listener
    ) {
        super(context);
        mController = controller;
        mListener = listener;
        setRootPage(buildListPage());
    }

    @Override
    protected void onResetToRootPage() {
        setRootPage(buildListPage());
    }

    @Override
    public void show() {
        if (getPageDepth() == 0) {
            setRootPage(buildListPage());
        } else {
            refreshActivePage();
        }
        super.show();
    }

    public void renderContent() {
        setRootPage(buildListPage());
    }

    public void openEditorForContainer(String containerId) {
        setRootPage(buildListPage());
        if (containerId != null && !VeilContainerManager.DEFAULT_CONTAINER_ID.equals(containerId)) {
            pushPage(buildEditorPage(containerId));
        }
    }

    private SheetPage buildListPage() {
        return new SheetPage("多容器与代理隔离", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                if (mController == null || mController.getContainerManager() == null) return;
                final Context ctx = getContext();
                final boolean dark = mIsDarkMode;
                final int textColor = AcidTheme.text(dark);
                final int mutedColor = AcidTheme.muted(dark);
                final int accentColor = AcidTheme.accent(dark);

                final VeilContainerManager mgr = mController.getContainerManager();
                final VeilProxyManager proxyMgr = mController.getProxyManager();
                final VeilGeckoRuntime geckoRuntime = mController.getGeckoRuntime();
                final VeilContainerManager.Container activeC = mController.getActiveContainer();
                final boolean geckoMode = geckoRuntime != null || (proxyMgr != null && proxyMgr.isGeckoBypassMode());

                // 1. Current Container & Proxy Status Capsule
                int activeColor = parseColorSafe(activeC != null ? activeC.color : null, accentColor);
                LinearLayout heroCard = AcidWidgets.heroCard(ctx, dark, activeColor);

                LinearLayout statusTop = new LinearLayout(ctx);
                statusTop.setOrientation(LinearLayout.HORIZONTAL);
                statusTop.setGravity(Gravity.CENTER_VERTICAL);

                View dot = buildColorDot(ctx, activeColor, 12);
                LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                    AcidTheme.dp(ctx, 12), AcidTheme.dp(ctx, 12)
                );
                dLp.rightMargin = AcidTheme.dp(ctx, 8);
                statusTop.addView(dot, dLp);

                TextView tvActiveTitle = new TextView(ctx);
                String activeName = activeC != null ? AcidLocale.tr(activeC.label) : AcidLocale.tr("默认容器");
                tvActiveTitle.setText(AcidLocale.tr("当前容器: ") + activeName);
                tvActiveTitle.setTextColor(textColor);
                tvActiveTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_HERO);
                tvActiveTitle.setTypeface(Typeface.DEFAULT_BOLD);
                tvActiveTitle.setSingleLine(true);
                tvActiveTitle.setEllipsize(TextUtils.TruncateAt.END);
                statusTop.addView(tvActiveTitle, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ));

                String geckoErr = (geckoRuntime != null && activeC != null)
                    ? geckoRuntime.getContainerProxyError(activeC.id)
                    : "";
                String mgrErr = proxyMgr != null ? proxyMgr.getLastError() : "";
                String combinedErr = !geckoErr.isEmpty() ? geckoErr : mgrErr;

                int activeLocalPort = 0;
                if (geckoRuntime != null && activeC != null) {
                    activeLocalPort = geckoRuntime.getResolvedLocalMixedPort(activeC.id);
                }
                if (activeLocalPort <= 0 && proxyMgr != null) {
                    activeLocalPort = proxyMgr.getActiveLocalPort();
                }

                boolean hasActiveProxy = (proxyMgr != null && !proxyMgr.isDirect())
                    || (geckoMode && activeC != null && activeC.hasProxy() && combinedErr.isEmpty());

                String proxyBadgeText;
                int proxyBadgeColor;
                if (proxyMgr != null && proxyMgr.isSwitching()) {
                    proxyBadgeText = AcidLocale.tr("切换中...");
                    proxyBadgeColor = AcidTheme.COLOR_AMBER;
                } else if (!combinedErr.isEmpty() && activeC != null && activeC.hasProxy()) {
                    proxyBadgeText = AcidLocale.tr("代理异常");
                    proxyBadgeColor = AcidTheme.COLOR_RED;
                } else if (hasActiveProxy) {
                    proxyBadgeText = AcidLocale.tr("代理已激活");
                    proxyBadgeColor = accentColor;
                } else {
                    proxyBadgeText = AcidLocale.tr("直连");
                    proxyBadgeColor = mutedColor;
                }
                statusTop.addView(AcidWidgets.statusTag(ctx, dark, proxyBadgeText, proxyBadgeColor));
                heroCard.addView(statusTop);

                TextView tvProxyLine = new TextView(ctx);
                String proxyLine;
                if (hasActiveProxy) {
                    String masked = (proxyMgr != null && !proxyMgr.getActiveMaskedDisplay().isEmpty())
                        ? proxyMgr.getActiveMaskedDisplay()
                        : (activeC != null ? activeC.maskedProxyDisplay() : "");
                    if (activeLocalPort > 0) {
                        proxyLine = masked + " (127.0.0.1:" + activeLocalPort + ")";
                    } else if (geckoMode) {
                        proxyLine = masked + AcidLocale.tr(" (Gecko 隔离隧道)");
                    } else {
                        proxyLine = masked;
                    }
                } else if (activeC != null && activeC.hasProxy()) {
                    proxyLine = activeC.maskedProxyDisplay();
                } else {
                    proxyLine = AcidLocale.tr("网络出口: 直连 (无上游代理)");
                }
                tvProxyLine.setText(proxyLine);
                tvProxyLine.setTextColor(mutedColor);
                tvProxyLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                tvProxyLine.setPadding(0, AcidTheme.dp(ctx, 6), 0, 0);
                heroCard.addView(tvProxyLine);

                if (!combinedErr.isEmpty()) {
                    TextView tvErr = new TextView(ctx);
                    tvErr.setText(combinedErr);
                    tvErr.setTextColor(AcidTheme.COLOR_RED);
                    tvErr.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                    tvErr.setPadding(0, AcidTheme.dp(ctx, 4), 0, 0);
                    heroCard.addView(tvErr);
                }

                if (!geckoMode && !VeilContainerManager.isMultiProfileSupported()) {
                    TextView tvWarn = new TextView(ctx);
                    tvWarn.setText(AcidLocale.tr("提示: 当前系统 WebView 不支持多 Profile 存储隔离"));
                    tvWarn.setTextColor(AcidTheme.COLOR_AMBER);
                    tvWarn.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                    tvWarn.setPadding(0, AcidTheme.dp(ctx, 4), 0, 0);
                    heroCard.addView(tvWarn);
                }
                container.addView(heroCard);

                final BrowserDataStore dataStore = mController != null ? mController.getDataStore() : null;
                if (dataStore != null) {
                    boolean stripVisible = dataStore.isShowAccountStrip() && !dataStore.isAccountStripCollapsed();
                    LinearLayout stripSwitchCard = AcidWidgets.groupCard(
                        ctx,
                        dark,
                        AcidWidgets.switchRow(
                            ctx,
                            dark,
                            AcidIcons.ICON_CONTAINER,
                            accentColor,
                            "显示底部容器条",
                            null,
                            stripVisible,
                            new AcidWidgets.OnToggleListener() {
                                @Override
                                public void onToggle(boolean isChecked) {
                                    if (isChecked) {
                                        dataStore.setShowAccountStrip(true);
                                        dataStore.setAccountStripCollapsed(false);
                                    } else {
                                        dataStore.setAccountStripCollapsed(true);
                                    }
                                    notifyContainersChanged();
                                }
                            }
                        )
                    );
                    LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    swLp.topMargin = AcidTheme.dp(ctx, 8);
                    container.addView(stripSwitchCard, swLp);
                }

                // 2. Container Cards
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "容器列表"));
                List<VeilContainerManager.Container> all = mgr.listContainers();
                for (int i = 0; i < all.size(); i++) {
                    final VeilContainerManager.Container c = all.get(i);
                    final boolean isCurrent = activeC != null && c.id.equals(activeC.id);
                    container.addView(buildContainerCard(ctx, dark, c, isCurrent));
                }

                // 3. + New Container & Proxy Subscriptions Buttons
                LinearLayout addBtnRow = new LinearLayout(ctx);
                addBtnRow.setOrientation(LinearLayout.HORIZONTAL);
                addBtnRow.setPadding(0, AcidTheme.dp(ctx, 8), 0, AcidTheme.dp(ctx, 6));
                TextView btnNew = buildActionButton(ctx, dark, AcidLocale.tr("+ 新建容器"), accentColor, true, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        pushPage(buildEditorPage(null));
                    }
                });
                addBtnRow.addView(btnNew, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ));

                TextView btnSubs = buildActionButton(ctx, dark, AcidLocale.tr("订阅节点与纯净度"), accentColor, false, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (mListener != null) {
                            mListener.onOpenProxySubscriptions();
                        }
                    }
                });
                LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                );
                subLp.leftMargin = AcidTheme.dp(ctx, 8);
                addBtnRow.addView(btnSubs, subLp);
                container.addView(addBtnRow);
            }
        });
    }

    private LinearLayout buildContainerCard(
        final Context ctx,
        final boolean dark,
        final VeilContainerManager.Container c,
        final boolean isCurrent
    ) {
        final int textColor = AcidTheme.text(dark);
        final int mutedColor = AcidTheme.muted(dark);
        final int accentColor = AcidTheme.accent(dark);
        final int badgeColor = parseColorSafe(c.color, accentColor);

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        int padH = AcidTheme.dp(ctx, AcidTheme.CARD_PAD_H_DP);
        int padV = AcidTheme.dp(ctx, AcidTheme.CARD_PAD_V_DP);
        card.setPadding(padH, padV, padH, padV);
        card.setBackground(AcidTheme.cardBorderBg(
            ctx,
            AcidTheme.cardSurface(dark),
            isCurrent ? badgeColor : AcidTheme.border(dark),
            isCurrent ? 1.5f : 1f,
            AcidTheme.RADIUS_CARD
        ));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        cardLp.bottomMargin = AcidTheme.dp(ctx, 8);
        card.setLayoutParams(cardLp);

        // Header row: color dot + name + tags
        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        View dot = buildColorDot(ctx, badgeColor, 10);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
            AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 10)
        );
        dotLp.rightMargin = AcidTheme.dp(ctx, 8);
        head.addView(dot, dotLp);

        TextView tvName = new TextView(ctx);
        tvName.setText(AcidLocale.tr(c.label));
        tvName.setTextColor(textColor);
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_ITEM);
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        tvName.setSingleLine(true);
        tvName.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(tvName, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        int tabCount = mController.countTabsInContainer(c.id);
        TextView tvTabCount = AcidWidgets.statusTag(
            ctx,
            dark,
            tabCount + " " + AcidLocale.tr("标签"),
            tabCount > 0 ? badgeColor : mutedColor
        );
        head.addView(tvTabCount);

        if (!c.isDefault()) {
            TextView tvKeep = AcidWidgets.statusTag(
                ctx,
                dark,
                AcidLocale.tr(c.keep ? "常驻" : "临时"),
                c.keep ? accentColor : AcidTheme.COLOR_AMBER
            );
            LinearLayout.LayoutParams kLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            kLp.leftMargin = AcidTheme.dp(ctx, 4);
            head.addView(tvKeep, kLp);
        }
        card.addView(head);

        // Fingerprint + Proxy summary
        TextView tvSummary = new TextView(ctx);
        tvSummary.setText(buildFingerprintSummary(c));
        tvSummary.setTextColor(mutedColor);
        tvSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvSummary.setPadding(0, AcidTheme.dp(ctx, 5), 0, 0);
        card.addView(tvSummary);

        TextView tvProxy = new TextView(ctx);
        String proxyText = c.hasProxy()
            ? (AcidLocale.tr("代理: ") + c.maskedProxyDisplay())
            : AcidLocale.tr("代理: 直连");
        tvProxy.setText(proxyText);
        tvProxy.setTextColor(c.hasProxy() ? badgeColor : mutedColor);
        tvProxy.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvProxy.setPadding(0, AcidTheme.dp(ctx, 2), 0, AcidTheme.dp(ctx, 8));
        card.addView(tvProxy);

        // Actions row
        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        TextView btnOpen = buildActionButton(ctx, dark, AcidLocale.tr("新标签打开"), badgeColor, false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                mController.openNewTabInContainer(null, c.id, true);
                dismiss();
            }
        });
        LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        actions.addView(btnOpen, b1Lp);

        TextView btnEdit = buildActionButton(ctx, dark, AcidLocale.tr("编辑"), textColor, false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pushPage(buildEditorPage(c.id));
            }
        });
        LinearLayout.LayoutParams b2Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f);
        b2Lp.leftMargin = AcidTheme.dp(ctx, 6);
        actions.addView(btnEdit, b2Lp);

        if (!c.isDefault()) {
            TextView btnDel = buildActionButton(ctx, dark, AcidLocale.tr("删除"), AcidTheme.COLOR_RED, false, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    confirmDeleteContainer(c);
                }
            });
            LinearLayout.LayoutParams b3Lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f);
            b3Lp.leftMargin = AcidTheme.dp(ctx, 6);
            actions.addView(btnDel, b3Lp);
        }

        card.addView(actions);
        return card;
    }

    private void confirmDeleteContainer(final VeilContainerManager.Container c) {
        final Context ctx = getContext();
        int openTabs = mController.countTabsInContainer(c.id);
        String msg = AcidLocale.tr("确定要删除容器") + " \"" + AcidLocale.tr(c.label) + "\"？\n"
            + (openTabs > 0
                ? (AcidLocale.tr("将关闭该容器下的 ") + openTabs + AcidLocale.tr(" 个标签并清除其 Cookie/存储隔离数据。"))
                : AcidLocale.tr("将永久清除该容器的 Cookie、缓存与本地存储。"));

        new AcidDialog(ctx, mIsDarkMode)
            .setTitle("删除容器")
            .setMessage(msg)
            .setNegativeButton("取消", null)
            .setDangerButton("删除", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    mController.deleteContainerAndTabs(c.id);
                    notifyContainersChanged();
                    AcidFeedback.info(ctx, AcidLocale.tr("已删除容器"));
                    refreshActivePage();
                    return true;
                }
            })
            .show();
    }

    private SheetPage buildEditorPage(final String editContainerId) {
        final boolean isNew = (editContainerId == null);
        final String pageTitle = isNew ? "新建隔离容器" : "编辑容器配置";

        final VeilContainerManager mgr = mController.getContainerManager();
        final VeilContainerManager.Container initialC = isNew ? null : mgr.getContainer(editContainerId);
        final VeilContainerEnv.Profile[] draftProfile = new VeilContainerEnv.Profile[] {
            initialC != null ? initialC.profile : VeilContainerEnv.createAuto()
        };
        final String[] draftLabel = new String[] {
            initialC != null ? initialC.label : ""
        };
        final String[] draftProxy = new String[] {
            initialC != null ? initialC.proxyUrl : ""
        };
        final boolean[] draftKeep = new boolean[] {
            initialC == null || initialC.keep
        };
        final boolean[] autoSyncPresetFromNode = new boolean[] { true };
        final String[] testResultText = new String[] { "" };
        final int[] testResultColor = new int[] { 0 };

        return new SheetPage(pageTitle, new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                final Context ctx = getContext();
                final boolean dark = mIsDarkMode;
                final int textColor = AcidTheme.text(dark);
                final int mutedColor = AcidTheme.muted(dark);
                final int accentColor = AcidTheme.accent(dark);
                final boolean isDefaultContainer = initialC != null && initialC.isDefault();

                // 1. Label Input
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "容器名称"));
                LinearLayout nameCard = AcidWidgets.contentCard(ctx, dark);
                final EditText etLabel = new EditText(ctx);
                etLabel.setSingleLine(true);
                etLabel.setText(draftLabel[0]);
                etLabel.setHint(AcidLocale.tr("例如: 工作号 / 美区调研"));
                etLabel.setHintTextColor(mutedColor);
                etLabel.setTextColor(textColor);
                etLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
                etLabel.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8));
                etLabel.setBackground(AcidTheme.pillBg(ctx, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL));
                if (isDefaultContainer) {
                    etLabel.setEnabled(false);
                    etLabel.setAlpha(0.7f);
                }
                nameCard.addView(etLabel);
                container.addView(nameCard);

                // 2. Fingerprint Preset Grid
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "指纹环境预设"));
                LinearLayout presetCard = AcidWidgets.contentCard(ctx, dark);
                List<VeilContainerEnv.PresetDef> presets = VeilContainerEnv.allPresets();
                final int cols = 3;
                for (int i = 0; i < presets.size(); i += cols) {
                    LinearLayout row = new LinearLayout(ctx);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    if (i > 0) row.setPadding(0, AcidTheme.dp(ctx, 6), 0, 0);
                    for (int c = 0; c < cols; c++) {
                        int idx = i + c;
                        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                        );
                        if (c > 0) pLp.leftMargin = AcidTheme.dp(ctx, 6);
                        if (idx < presets.size()) {
                            final VeilContainerEnv.PresetDef def = presets.get(idx);
                            boolean selected = def.id.equals(draftProfile[0].preset);
                            TextView pill = buildSelectablePill(ctx, dark, def.shortLabel, selected, accentColor, new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    draftLabel[0] = etLabel.getText() != null ? etLabel.getText().toString() : "";
                                    draftProfile[0] = VeilContainerEnv.switchPreset(draftProfile[0], def.id);
                                    refreshActivePage();
                                }
                            });
                            row.addView(pill, pLp);
                        } else {
                            row.addView(new View(ctx), pLp);
                        }
                    }
                    presetCard.addView(row);
                }

                // Seed + Rotate button
                LinearLayout seedRow = new LinearLayout(ctx);
                seedRow.setOrientation(LinearLayout.HORIZONTAL);
                seedRow.setGravity(Gravity.CENTER_VERTICAL);
                seedRow.setPadding(0, AcidTheme.dp(ctx, 10), 0, 0);

                TextView tvSeed = new TextView(ctx);
                String seedInfo = draftProfile[0].isIsolated()
                    ? (AcidLocale.tr("指纹种子: #") + (draftProfile[0].seed32() & 0x7fffffffL))
                    : AcidLocale.tr("原机模式 (不伪造指纹)");
                tvSeed.setText(seedInfo);
                tvSeed.setTextColor(mutedColor);
                tvSeed.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                seedRow.addView(tvSeed, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView btnRotate = buildActionButton(ctx, dark, AcidLocale.tr("轮换指纹"), accentColor, false, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        draftLabel[0] = etLabel.getText() != null ? etLabel.getText().toString() : "";
                        draftProfile[0] = VeilContainerEnv.randomize(draftProfile[0]);
                        refreshActivePage();
                    }
                });
                seedRow.addView(btnRotate);
                presetCard.addView(seedRow);
                container.addView(presetCard);

                // 3. WebRTC Mode
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "WebRTC 泄漏防护"));
                LinearLayout rtcCard = AcidWidgets.contentCard(ctx, dark);
                final String[] rtcLabels = new String[] {"仅中继 (防泄漏)", "彻底禁用", "原机直连"};
                final String[] rtcModes = new String[] {
                    VeilContainerEnv.WEBRTC_SANITIZE,
                    VeilContainerEnv.WEBRTC_BLOCK,
                    VeilContainerEnv.WEBRTC_OFF
                };
                int rtcIndex = 2;
                if (VeilContainerEnv.WEBRTC_SANITIZE.equals(draftProfile[0].webrtcMode)) {
                    rtcIndex = 0;
                } else if (VeilContainerEnv.WEBRTC_BLOCK.equals(draftProfile[0].webrtcMode)) {
                    rtcIndex = 1;
                }
                rtcCard.addView(AcidWidgets.segmentedTabs(
                    ctx,
                    dark,
                    rtcLabels,
                    rtcIndex,
                    accentColor,
                    new AcidWidgets.OnTabSelectedListener() {
                        @Override
                        public void onTabSelected(int index) {
                            draftLabel[0] = etLabel.getText() != null ? etLabel.getText().toString() : "";
                            draftProfile[0] = draftProfile[0].withWebrtcMode(rtcModes[index]);
                            refreshActivePage();
                        }
                    }
                ));
                container.addView(rtcCard);

                // 4. Upstream Proxy Configuration + Subscription Node Picker + Live 6s Test
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "独立代理隧道 (HTTP / SOCKS5 / 订阅节点)"));
                LinearLayout proxyCard = AcidWidgets.contentCard(ctx, dark);

                final EditText etProxy = new EditText(ctx);
                etProxy.setSingleLine(true);
                etProxy.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
                etProxy.setText(draftProxy[0]);
                etProxy.setHint("socks5://user:pass@host:port");
                etProxy.setHintTextColor(mutedColor);
                etProxy.setTextColor(textColor);
                etProxy.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
                etProxy.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8));
                etProxy.setBackground(AcidTheme.pillBg(ctx, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL));
                proxyCard.addView(etProxy);

                if (VeilProxySubscriptionManager.isVeilNodeUri(draftProxy[0])) {
                    String nodeDisplay = VeilProxySubscriptionManager.resolveMaskedDisplay(draftProxy[0]);
                    VeilProxySubscriptionManager subMgr = mController.getSubscriptionManager();
                    if (subMgr != null) {
                        VeilProxySubscriptionManager.ProxyNode resolved = subMgr.getNode(
                            VeilProxySubscriptionManager.extractNodeId(draftProxy[0])
                        );
                        if (resolved != null) {
                            String proto = resolved.type.toUpperCase(Locale.ROOT);
                            if ("HYSTERIA2".equals(proto)) proto = "HY2";
                            nodeDisplay = resolved.toFriendlyDisplay()
                                + " · " + proto + " · " + resolved.server + ":" + resolved.port;
                        }
                    }
                    TextView tvResolvedNode = new TextView(ctx);
                    tvResolvedNode.setText(nodeDisplay);
                    tvResolvedNode.setTextColor(accentColor);
                    tvResolvedNode.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                    tvResolvedNode.setTypeface(Typeface.DEFAULT_BOLD);
                    tvResolvedNode.setPadding(0, AcidTheme.dp(ctx, 6), 0, 0);
                    proxyCard.addView(tvResolvedNode);
                }

                TextView tvProxyHint = new TextView(ctx);
                tvProxyHint.setText(AcidLocale.tr("支持 http://、socks5:// 或通过下方按钮选择订阅节点，留空即直连。"));
                tvProxyHint.setTextColor(mutedColor);
                tvProxyHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                tvProxyHint.setPadding(0, AcidTheme.dp(ctx, 6), 0, AcidTheme.dp(ctx, 8));
                proxyCard.addView(tvProxyHint);

                LinearLayout syncRowWrap = new LinearLayout(ctx);
                syncRowWrap.setOrientation(LinearLayout.VERTICAL);
                syncRowWrap.setPadding(0, 0, 0, AcidTheme.dp(ctx, 8));
                syncRowWrap.addView(AcidWidgets.switchRow(
                    ctx,
                    dark,
                    AcidIcons.ICON_PROXY_SUB,
                    accentColor,
                    "自动同步节点地区指纹预设",
                    "匹配已探测出口国家/时区，避免 IP 与指纹地区错位",
                    autoSyncPresetFromNode[0],
                    new AcidWidgets.OnToggleListener() {
                        @Override
                        public void onToggle(boolean isChecked) {
                            autoSyncPresetFromNode[0] = isChecked;
                        }
                    }
                ));
                proxyCard.addView(syncRowWrap);

                final TextView tvTestStatus = new TextView(ctx);
                tvTestStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                if (!testResultText[0].isEmpty()) {
                    tvTestStatus.setText(testResultText[0]);
                    tvTestStatus.setTextColor(testResultColor[0] != 0 ? testResultColor[0] : mutedColor);
                    tvTestStatus.setPadding(0, 0, 0, AcidTheme.dp(ctx, 8));
                    tvTestStatus.setVisibility(View.VISIBLE);
                } else {
                    tvTestStatus.setVisibility(View.GONE);
                }
                proxyCard.addView(tvTestStatus);

                TextView btnPickNode = buildActionButton(ctx, dark, AcidLocale.tr("从订阅选择节点"), accentColor, false, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        draftLabel[0] = etLabel.getText() != null ? etLabel.getText().toString() : "";
                        final String curRaw = etProxy.getText() != null ? etProxy.getText().toString().trim() : "";
                        draftProxy[0] = curRaw;
                        if (mListener != null) {
                            mListener.onPickProxyNode(curRaw, new VeilProxySubscriptionSheet.OnNodeSelectedListener() {
                                @Override
                                public void onNodeSelected(VeilProxySubscriptionManager.ProxyNode node) {
                                    if (node == null) return;
                                    draftProxy[0] = node.toVeilNodeUri();
                                    testResultText[0] = "";
                                    testResultColor[0] = 0;
                                    if (autoSyncPresetFromNode[0]) {
                                        String presetId = VeilNodeProbeManager.suggestPresetForCountry(
                                            node.countryCode, node.timezone
                                        );
                                        if (presetId != null) {
                                            draftProfile[0] = VeilContainerEnv.switchPreset(draftProfile[0], presetId);
                                            AcidFeedback.info(ctx, AcidLocale.tr("已同步指纹预设: ") + presetId.toUpperCase(Locale.ROOT));
                                        }
                                    }
                                    refreshActivePage();
                                }
                            });
                        }
                    }
                });
                LinearLayout.LayoutParams pickLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                pickLp.bottomMargin = AcidTheme.dp(ctx, 8);
                proxyCard.addView(btnPickNode, pickLp);

                LinearLayout proxyBtns = new LinearLayout(ctx);
                proxyBtns.setOrientation(LinearLayout.HORIZONTAL);

                TextView btnTestProxy = buildActionButton(ctx, dark, AcidLocale.tr("测试代理连通性 (6s)"), accentColor, false, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        String raw = etProxy.getText() != null ? etProxy.getText().toString().trim() : "";
                        draftProxy[0] = raw;
                        boolean validInput = VeilProxySubscriptionManager.isVeilNodeUri(raw)
                            || VeilProxyTunnel.ProxyEndpoint.parse(raw) != null;
                        if (!validInput) {
                            testResultText[0] = AcidLocale.tr("代理格式无效，请填写 http:// 或 socks5://host:port");
                            testResultColor[0] = AcidTheme.COLOR_RED;
                            tvTestStatus.setText(testResultText[0]);
                            tvTestStatus.setTextColor(testResultColor[0]);
                            tvTestStatus.setPadding(0, 0, 0, AcidTheme.dp(ctx, 8));
                            tvTestStatus.setVisibility(View.VISIBLE);
                            return;
                        }
                        tvTestStatus.setText(AcidLocale.tr("正在通过隔离隧道探测出口 IP..."));
                        tvTestStatus.setTextColor(AcidTheme.COLOR_AMBER);
                        tvTestStatus.setPadding(0, 0, 0, AcidTheme.dp(ctx, 8));
                        tvTestStatus.setVisibility(View.VISIBLE);

                        mController.getProxyManager().testProxyAsync(raw, new VeilProxyManager.TestCallback() {
                            @Override
                            public void onResult(VeilProxyManager.TestResult result) {
                                if (result.ok) {
                                    String ipPart = !result.exitIp.isEmpty()
                                        ? (result.exitIp + (result.country.isEmpty() ? "" : (" (" + result.country + ")")))
                                        : (!result.error.isEmpty() ? AcidLocale.tr(result.error) : ("HTTP " + result.statusCode));
                                    testResultText[0] = AcidLocale.tr("代理可用 · 出口: ") + ipPart + " · " + result.latencyMs + "ms";
                                    testResultColor[0] = AcidTheme.COLOR_GREEN;
                                } else {
                                    testResultText[0] = AcidLocale.tr("探测失败: ") + result.error + " (" + result.latencyMs + "ms)";
                                    testResultColor[0] = AcidTheme.COLOR_RED;
                                }
                                tvTestStatus.setText(testResultText[0]);
                                tvTestStatus.setTextColor(testResultColor[0]);
                            }
                        });
                    }
                });
                proxyBtns.addView(btnTestProxy, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView btnClearProxy = buildActionButton(ctx, dark, AcidLocale.tr("清空直连"), mutedColor, false, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        etProxy.setText("");
                        draftProxy[0] = "";
                        testResultText[0] = "";
                        tvTestStatus.setVisibility(View.GONE);
                    }
                });
                LinearLayout.LayoutParams clrLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                clrLp.leftMargin = AcidTheme.dp(ctx, 8);
                proxyBtns.addView(btnClearProxy, clrLp);

                proxyCard.addView(proxyBtns);
                container.addView(proxyCard);

                // 5. Keep toggle (non-default only)
                if (!isDefaultContainer) {
                    container.addView(AcidWidgets.sectionHeader(ctx, dark, "生命周期"));
                    LinearLayout keepCard = AcidWidgets.contentCard(ctx, dark);
                    keepCard.addView(AcidWidgets.switchRow(
                        ctx,
                        dark,
                        AcidIcons.ICON_SHIELD,
                        accentColor,
                        "关闭所有标签后保留容器",
                        "关闭后再次打开时将自动清理临时容器的隔离数据",
                        draftKeep[0],
                        new AcidWidgets.OnToggleListener() {
                            @Override
                            public void onToggle(boolean isChecked) {
                                draftKeep[0] = isChecked;
                            }
                        }
                    ));
                    container.addView(keepCard);
                }

                // 6. Save & Apply CTA
                LinearLayout saveRow = new LinearLayout(ctx);
                saveRow.setOrientation(LinearLayout.HORIZONTAL);
                saveRow.setPadding(0, AcidTheme.dp(ctx, 10), 0, AcidTheme.dp(ctx, 8));

                TextView btnSave = buildActionButton(
                    ctx,
                    dark,
                    AcidLocale.tr(isNew ? "创建并打开标签" : "保存并应用"),
                    accentColor,
                    true,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            String label = etLabel.getText() != null ? etLabel.getText().toString().trim() : "";
                            String rawProxy = etProxy.getText() != null ? etProxy.getText().toString().trim() : "";
                            if (!rawProxy.isEmpty() && !"direct".equalsIgnoreCase(rawProxy)
                                && !VeilProxySubscriptionManager.isVeilNodeUri(rawProxy)
                                && VeilProxyTunnel.ProxyEndpoint.parse(rawProxy) == null) {
                                AcidFeedback.error(ctx, AcidLocale.tr("代理地址格式无效，请修正或清空"));
                                return;
                            }
                            if ("direct".equalsIgnoreCase(rawProxy)) rawProxy = "";
                            AcidTheme.hideKeyboard(VeilContainerSheet.this);
                            if (isNew) {
                                VeilContainerManager.Container created = mgr.createContainerWithProfile(
                                    label, draftProfile[0], rawProxy, draftKeep[0]
                                );
                                mController.syncGeckoProxyRoutesAsync();
                                mController.openNewTabInContainer(null, created.id, true);
                                notifyContainersChanged();
                                AcidFeedback.info(ctx, AcidLocale.tr("已创建并切换到容器: ") + created.label);
                                popPage();
                                dismiss();
                            } else {
                                mController.updateContainerAndSync(
                                    editContainerId,
                                    isDefaultContainer ? initialC.label : (label.isEmpty() ? initialC.label : label),
                                    draftProfile[0],
                                    rawProxy,
                                    isDefaultContainer || draftKeep[0],
                                    true
                                );
                                notifyContainersChanged();
                                AcidFeedback.info(ctx, AcidLocale.tr("容器配置已保存并生效"));
                                popPage();
                            }
                        }
                    }
                );
                saveRow.addView(btnSave, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ));
                container.addView(saveRow);
            }
        });
    }

    private void notifyContainersChanged() {
        if (mListener != null) {
            mListener.onContainersChanged();
        }
    }

    private static String buildFingerprintSummary(VeilContainerManager.Container c) {
        if (c == null || c.profile == null || !c.profile.isIsolated()) {
            return AcidLocale.tr("原生 Firefox · 标准指纹");
        }
        VeilContainerEnv.Profile p = c.profile;
        String preset = p.preset.toUpperCase(Locale.ROOT);
        VeilContainerEnv.DeviceSpec dev = VeilContainerEnv.resolveEffectiveDevice(p, p.desktop);
        String devName;
        if (dev == null) {
            devName = "Pixel 8";
        } else if (!dev.mobile) {
            devName = (VeilContainerEnv.MAC_FIREFOX.id.equals(dev.id) || "mac-chrome".equalsIgnoreCase(dev.id))
                ? "macOS Firefox"
                : "Windows Firefox";
        } else {
            devName = dev.model;
        }
        String rtc;
        if (VeilContainerEnv.WEBRTC_BLOCK.equals(p.webrtcMode)) {
            rtc = AcidLocale.tr("WebRTC禁用");
        } else if (VeilContainerEnv.WEBRTC_SANITIZE.equals(p.webrtcMode)) {
            rtc = AcidLocale.tr("WebRTC中继");
        } else {
            rtc = AcidLocale.tr("WebRTC直连");
        }
        return preset + " · " + devName + " · " + rtc + " · #" + (p.seed32() & 0x7fffffffL);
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

    private static TextView buildSelectablePill(
        Context ctx,
        boolean dark,
        String text,
        boolean active,
        int accentColor,
        View.OnClickListener listener
    ) {
        TextView tv = new TextView(ctx);
        tv.setText(AcidLocale.tr(text));
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tv.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tv.setTextColor(active ? AcidTheme.onColor(accentColor) : AcidTheme.text(dark));
        int padH = AcidTheme.dp(ctx, 6);
        int padV = AcidTheme.dp(ctx, 8);
        tv.setPadding(padH, padV, padH, padV);
        if (active) {
            tv.setBackground(AcidTheme.interactiveBg(
                ctx, accentColor, AcidTheme.adjustPressFill(accentColor, dark), 0, AcidTheme.RADIUS_CONTROL
            ));
        } else {
            tv.setBackground(AcidTheme.interactiveBg(
                ctx, AcidTheme.subtle(dark), AcidTheme.rowPressed(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL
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
