package com.acid.browser;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/**
 * Proxy Subscription &amp; IP Purity Console built on {@link AcidBottomSheetView}.
 *
 * <p>Supports:
 * <ul>
 *   <li>Multi-format subscription import (Clash/Mihomo YAML, Base64, plaintext URI lists);</li>
 *   <li>Subscription management (traffic/expiry capsules, direct or proxy-assisted refresh, delete);</li>
 *   <li>Real-time node search &amp; sorting (Default / Latency / IP Purity Score);</li>
 *   <li>Batch latency probing (4-way) and IP purity probing (ipquery.io + ip-api fallback);</li>
 *   <li>Dual mode: direct application to active container OR node-picker callback for {@link VeilContainerSheet}.</li>
 * </ul>
 */
public class VeilProxySubscriptionSheet extends AcidBottomSheetView {

    public interface OnNodeSelectedListener {
        void onNodeSelected(VeilProxySubscriptionManager.ProxyNode node);
    }

    private final BrowserController mController;
    private String mSelectedSubId = "";
    private String mSearchQuery = "";
    private int mSortMode = VeilProxySubscriptionManager.SORT_DEFAULT;

    private boolean mPickerMode = false;
    private String mPickerCurrentProxyUri = "";
    private OnNodeSelectedListener mPickerListener = null;

    private static final long PROGRESS_UI_THROTTLE_MS = 280L;

    private String mProbeProgressText = "";
    private boolean mProbeCancelledOrDone = false;
    private boolean mFetchingSubscription = false;

    private LinearLayout mNodeListHost = null;
    private TextView mProbeProgressView = null;
    private long mLastNodeListUiRefreshMs = 0L;

    private final VeilProxySubscriptionManager.OnSubscriptionsChangedListener mSubListener =
        new VeilProxySubscriptionManager.OnSubscriptionsChangedListener() {
            @Override
            public void onSubscriptionsChanged() {
                if (isShowing() && getPageDepth() == 0) {
                    VeilNodeProbeManager probeMgr = mController != null ? mController.getNodeProbeManager() : null;
                    if (probeMgr != null && probeMgr.isProbing()) {
                        long now = System.currentTimeMillis();
                        if (now - mLastNodeListUiRefreshMs < PROGRESS_UI_THROTTLE_MS) {
                            return;
                        }
                        mLastNodeListUiRefreshMs = now;
                    }
                    refreshNodeListInPlaceOrFull();
                }
            }
        };

    public VeilProxySubscriptionSheet(Context context, BrowserController controller) {
        super(context);
        mController = controller;
        if (mController != null && mController.getSubscriptionManager() != null) {
            mController.getSubscriptionManager().addListener(mSubListener);
        }
        setRootPage(buildRootPage());
    }

    public void prepareBrowseMode() {
        mPickerMode = false;
        mPickerCurrentProxyUri = "";
        mPickerListener = null;
        setRootPage(buildRootPage());
    }

    public void preparePickerMode(String currentProxyUri, OnNodeSelectedListener listener) {
        mPickerMode = true;
        mPickerCurrentProxyUri = currentProxyUri == null ? "" : currentProxyUri.trim();
        mPickerListener = listener;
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

    @Override
    public void dismiss() {
        boolean wasShowing = isShowing();
        super.dismiss();
        if (wasShowing) {
            mPickerMode = false;
            mPickerListener = null;
            mPickerCurrentProxyUri = "";
        }
    }

    public void detach() {
        if (mController != null && mController.getSubscriptionManager() != null) {
            mController.getSubscriptionManager().removeListener(mSubListener);
        }
        if (mController != null && mController.getNodeProbeManager() != null) {
            mController.getNodeProbeManager().cancelCurrentProbe();
        }
    }

    private void refreshNodeListInPlaceOrFull() {
        if (mNodeListHost != null && mNodeListHost.isAttachedToWindow()) {
            populateNodeList(mNodeListHost);
        } else {
            refreshActivePage();
        }
    }

    private SheetPage buildRootPage() {
        final String title = mPickerMode ? "选择代理节点" : "代理订阅与节点纯净度";
        return new SheetPage(title, new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                if (mController == null || mController.getSubscriptionManager() == null) return;
                final Context ctx = getContext();
                final boolean dark = mIsDarkMode;
                final int textColor = AcidTheme.text(dark);
                final int mutedColor = AcidTheme.muted(dark);
                final int accentColor = AcidTheme.accent(dark);

                final VeilProxySubscriptionManager subMgr = mController.getSubscriptionManager();
                final VeilMihomoEngine mihomo = mController.getMihomoEngine();
                final VeilNodeProbeManager probeMgr = mController.getNodeProbeManager();

                // 1. Engine Status & Active Node Capsule
                LinearLayout hero = AcidWidgets.heroCard(ctx, dark, accentColor);
                LinearLayout heroTop = new LinearLayout(ctx);
                heroTop.setOrientation(LinearLayout.HORIZONTAL);
                heroTop.setGravity(Gravity.CENTER_VERTICAL);

                TextView tvCoreTitle = new TextView(ctx);
                tvCoreTitle.setText(AcidLocale.tr("Mihomo 内核 v1.19.34"));
                tvCoreTitle.setTextColor(textColor);
                tvCoreTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_HERO);
                tvCoreTitle.setTypeface(Typeface.DEFAULT_BOLD);
                heroTop.addView(tvCoreTitle, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ));

                boolean coreReady = mihomo != null && mihomo.isBinaryAvailable();
                heroTop.addView(AcidWidgets.statusTag(
                    ctx,
                    dark,
                    AcidLocale.tr(coreReady ? "内核就绪" : "仅 HTTP/SOCKS5"),
                    coreReady ? AcidTheme.COLOR_GREEN : AcidTheme.COLOR_AMBER
                ));
                hero.addView(heroTop);

                VeilContainerManager.Container activeC = mController.getActiveContainer();
                String activeProxyDesc;
                if (activeC != null && activeC.hasProxy()) {
                    activeProxyDesc = AcidLocale.tr("当前容器 (") + AcidLocale.tr(activeC.label) + "): "
                        + activeC.maskedProxyDisplay();
                } else {
                    activeProxyDesc = AcidLocale.tr("当前容器: 直连 (无订阅节点)");
                }
                TextView tvActiveLine = new TextView(ctx);
                tvActiveLine.setText(activeProxyDesc);
                tvActiveLine.setTextColor(mutedColor);
                tvActiveLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                tvActiveLine.setPadding(0, AcidTheme.dp(ctx, 4), 0, 0);
                hero.addView(tvActiveLine);

                if (!coreReady) {
                    TextView tvWarn = new TextView(ctx);
                    tvWarn.setText(AcidLocale.tr("未检测到 libmihomo.so，VLESS/VMess/Trojan/SS/HY2/TUIC 将不可用，HTTP/SOCKS5 仍可直通。"));
                    tvWarn.setTextColor(AcidTheme.COLOR_AMBER);
                    tvWarn.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                    tvWarn.setPadding(0, AcidTheme.dp(ctx, 4), 0, 0);
                    hero.addView(tvWarn);
                }

                TextView tvProg = new TextView(ctx);
                tvProg.setText(mProbeProgressText);
                tvProg.setTextColor(mProbeCancelledOrDone ? accentColor : AcidTheme.COLOR_AMBER);
                tvProg.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                tvProg.setPadding(0, AcidTheme.dp(ctx, 5), 0, 0);
                tvProg.setVisibility(mProbeProgressText.isEmpty() ? View.GONE : View.VISIBLE);
                mProbeProgressView = tvProg;
                hero.addView(tvProg);
                container.addView(hero);

                // 2. Subscriptions Capsule Strip + Selected Subscription Info
                final List<VeilProxySubscriptionManager.Subscription> subs = subMgr.listSubscriptions();
                if (!mSelectedSubId.isEmpty() && subMgr.getSubscription(mSelectedSubId) == null) {
                    mSelectedSubId = "";
                }
                int allNodeCount = subMgr.listNodes(null, "", VeilProxySubscriptionManager.SORT_DEFAULT).size();

                HorizontalScrollView hsv = new HorizontalScrollView(ctx);
                hsv.setHorizontalScrollBarEnabled(false);
                LinearLayout capRow = new LinearLayout(ctx);
                capRow.setOrientation(LinearLayout.HORIZONTAL);
                capRow.setGravity(Gravity.CENTER_VERTICAL);
                capRow.setPadding(0, AcidTheme.dp(ctx, 2), 0, AcidTheme.dp(ctx, 6));

                capRow.addView(buildSubCapsule(
                    ctx, dark,
                    AcidLocale.tr("全部节点") + " (" + allNodeCount + ")",
                    mSelectedSubId.isEmpty(),
                    accentColor,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            mSelectedSubId = "";
                            refreshActivePage();
                        }
                    }
                ));

                for (final VeilProxySubscriptionManager.Subscription sub : subs) {
                    int cnt = subMgr.countNodesForSubscription(sub.id);
                    capRow.addView(buildSubCapsule(
                        ctx, dark,
                        sub.name + " (" + cnt + ")",
                        sub.id.equals(mSelectedSubId),
                        accentColor,
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                mSelectedSubId = sub.id;
                                refreshActivePage();
                            }
                        }
                    ));
                }

                capRow.addView(buildSubCapsule(
                    ctx, dark,
                    AcidLocale.tr("+ 添加订阅"),
                    false,
                    AcidTheme.COLOR_GREEN,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            pushPage(buildAddSubscriptionPage());
                        }
                    }
                ));

                hsv.addView(capRow);
                container.addView(hsv);

                // Selected subscription detail bar (traffic/expiry/refresh/delete)
                if (!mSelectedSubId.isEmpty()) {
                    final VeilProxySubscriptionManager.Subscription selSub = subMgr.getSubscription(mSelectedSubId);
                    if (selSub != null) {
                        LinearLayout subBar = AcidWidgets.contentCard(ctx, dark);
                        String traffic = selSub.formatTrafficSummary();
                        if (!traffic.isEmpty() || !selSub.lastError.isEmpty()) {
                            TextView tvMeta = new TextView(ctx);
                            String meta = traffic;
                            if (!selSub.lastError.isEmpty()) {
                                meta = (meta.isEmpty() ? "" : meta + " · ") + AcidLocale.tr("异常: ") + selSub.lastError;
                            }
                            tvMeta.setText(meta);
                            tvMeta.setTextColor(!selSub.lastError.isEmpty() ? AcidTheme.COLOR_RED : mutedColor);
                            tvMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                            tvMeta.setPadding(0, 0, 0, AcidTheme.dp(ctx, 6));
                            subBar.addView(tvMeta);
                        }

                        LinearLayout subActions = new LinearLayout(ctx);
                        subActions.setOrientation(LinearLayout.HORIZONTAL);
                        final int livePort = mController.getLiveLocalProxyPort();
                        if (!selSub.url.isEmpty()) {
                            TextView btnRefresh = buildActionBtn(
                                ctx, dark,
                                AcidLocale.tr(mFetchingSubscription ? "正在拉取..." : "刷新订阅"),
                                accentColor, false,
                                new View.OnClickListener() {
                                    @Override
                                    public void onClick(View v) {
                                        triggerRefreshSubscription(selSub, false);
                                    }
                                }
                            );
                            btnRefresh.setEnabled(!mFetchingSubscription);
                            subActions.addView(btnRefresh, new LinearLayout.LayoutParams(
                                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                            ));
                            if (livePort > 0) {
                                TextView btnProxyRefresh = buildActionBtn(
                                    ctx, dark,
                                    AcidLocale.tr(mFetchingSubscription ? "正在拉取..." : "代理刷新"),
                                    accentColor, false,
                                    new View.OnClickListener() {
                                        @Override
                                        public void onClick(View v) {
                                            triggerRefreshSubscription(selSub, true);
                                        }
                                    }
                                );
                                btnProxyRefresh.setEnabled(!mFetchingSubscription);
                                LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(
                                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                                );
                                prLp.leftMargin = AcidTheme.dp(ctx, 6);
                                subActions.addView(btnProxyRefresh, prLp);
                            }
                        }
                        TextView btnDelSub = buildActionBtn(
                            ctx, dark, AcidLocale.tr("删除订阅"), AcidTheme.COLOR_RED, false,
                            new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    confirmDeleteSubscription(selSub);
                                }
                            }
                        );
                        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f
                        );
                        if (subActions.getChildCount() > 0) dLp.leftMargin = AcidTheme.dp(ctx, 6);
                        subActions.addView(btnDelSub, dLp);
                        subBar.addView(subActions);
                        container.addView(subBar);
                    }
                }

                // 3. Search Box + Sort Tabs + Batch Probe Buttons
                LinearLayout filterCard = AcidWidgets.contentCard(ctx, dark);
                final EditText etSearch = new EditText(ctx);
                etSearch.setSingleLine(true);
                etSearch.setText(mSearchQuery);
                etSearch.setSelection(mSearchQuery.length());
                etSearch.setHint(AcidLocale.tr("搜索节点名 / 国家代码 / 协议 / ISP..."));
                etSearch.setHintTextColor(mutedColor);
                etSearch.setTextColor(textColor);
                etSearch.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
                etSearch.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8));
                etSearch.setBackground(AcidTheme.pillBg(
                    ctx, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL
                ));
                filterCard.addView(etSearch);

                LinearLayout sortWrap = new LinearLayout(ctx);
                sortWrap.setOrientation(LinearLayout.VERTICAL);
                sortWrap.setPadding(0, AcidTheme.dp(ctx, 8), 0, AcidTheme.dp(ctx, 8));
                sortWrap.addView(AcidWidgets.segmentedTabs(
                    ctx,
                    dark,
                    new String[] { "默认排序", "延迟排序", "纯净度排序" },
                    mSortMode,
                    accentColor,
                    new AcidWidgets.OnTabSelectedListener() {
                        @Override
                        public void onTabSelected(int index) {
                            mSortMode = index;
                            refreshNodeListInPlaceOrFull();
                        }
                    }
                ));
                filterCard.addView(sortWrap);

                LinearLayout probeRow = new LinearLayout(ctx);
                probeRow.setOrientation(LinearLayout.HORIZONTAL);
                boolean probing = probeMgr != null && probeMgr.isProbing();
                if (probing) {
                    TextView btnStop = buildActionBtn(
                        ctx, dark, AcidLocale.tr("停止探测"), AcidTheme.COLOR_RED, true,
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                if (probeMgr != null) probeMgr.cancelCurrentProbe();
                            }
                        }
                    );
                    probeRow.addView(btnStop, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ));
                } else {
                    TextView btnLatAll = buildActionBtn(
                        ctx, dark, AcidLocale.tr("批量测延迟"), accentColor, false,
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                startBatchProbe(false);
                            }
                        }
                    );
                    probeRow.addView(btnLatAll, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ));

                    TextView btnPurAll = buildActionBtn(
                        ctx, dark, AcidLocale.tr("批量测纯净度"), AcidTheme.COLOR_GREEN, false,
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                startBatchProbe(true);
                            }
                        }
                    );
                    LinearLayout.LayoutParams p2Lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    );
                    p2Lp.leftMargin = AcidTheme.dp(ctx, 8);
                    probeRow.addView(btnPurAll, p2Lp);
                }
                filterCard.addView(probeRow);
                container.addView(filterCard);

                // 4. Node Cards List
                LinearLayout listHost = new LinearLayout(ctx);
                listHost.setOrientation(LinearLayout.VERTICAL);
                mNodeListHost = listHost;
                container.addView(listHost);
                populateNodeList(listHost);

                etSearch.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                    @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                    @Override
                    public void afterTextChanged(Editable s) {
                        mSearchQuery = s != null ? s.toString() : "";
                        populateNodeList(listHost);
                    }
                });
            }
        });
    }

    private void populateNodeList(LinearLayout listHost) {
        if (listHost == null || mController == null || mController.getSubscriptionManager() == null) return;
        listHost.removeAllViews();
        final Context ctx = getContext();
        final boolean dark = mIsDarkMode;
        final int mutedColor = AcidTheme.muted(dark);

        List<VeilProxySubscriptionManager.ProxyNode> nodes = mController.getSubscriptionManager().listNodes(
            mSelectedSubId.isEmpty() ? null : mSelectedSubId,
            mSearchQuery,
            mSortMode
        );
        if (nodes.isEmpty()) {
            LinearLayout emptyCard = AcidWidgets.contentCard(ctx, dark);
            TextView tvEmpty = new TextView(ctx);
            tvEmpty.setText(AcidLocale.tr(
                mSearchQuery.trim().isEmpty()
                    ? "暂无节点。点击上方「+ 添加订阅」导入 Clash YAML、Base64 或单条代理链接。"
                    : "未匹配到符合条件的节点。"
            ));
            tvEmpty.setTextColor(mutedColor);
            tvEmpty.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
            emptyCard.addView(tvEmpty);
            listHost.addView(emptyCard);
            return;
        }

        String activeUri = "";
        if (mPickerMode) {
            activeUri = mPickerCurrentProxyUri;
        } else {
            VeilContainerManager.Container activeC = mController.getActiveContainer();
            if (activeC != null) activeUri = activeC.proxyUrl;
        }

        for (VeilProxySubscriptionManager.ProxyNode node : nodes) {
            boolean isSelected = node.toVeilNodeUri().equals(activeUri);
            listHost.addView(buildNodeCard(ctx, dark, node, isSelected));
        }
    }

    private LinearLayout buildNodeCard(
        final Context ctx,
        final boolean dark,
        final VeilProxySubscriptionManager.ProxyNode node,
        final boolean isSelected
    ) {
        final int textColor = AcidTheme.text(dark);
        final int mutedColor = AcidTheme.muted(dark);
        final int accentColor = AcidTheme.accent(dark);

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        int padH = AcidTheme.dp(ctx, AcidTheme.CARD_PAD_H_DP);
        int padV = AcidTheme.dp(ctx, AcidTheme.CARD_PAD_V_DP);
        card.setPadding(padH, padV, padH, padV);
        card.setBackground(AcidTheme.cardBorderBg(
            ctx,
            AcidTheme.cardSurface(dark),
            isSelected ? accentColor : AcidTheme.border(dark),
            isSelected ? 1.5f : 1f,
            AcidTheme.RADIUS_CARD
        ));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = AcidTheme.dp(ctx, 8);
        card.setLayoutParams(lp);

        // Top row: Flag + Name + Protocol Tag
        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        String flag = VeilNodeProbeManager.countryFlagEmoji(node.countryCode);
        String displayTitle = (flag.isEmpty() ? "" : (flag + " ")) + node.name;
        TextView tvName = new TextView(ctx);
        tvName.setText(displayTitle);
        tvName.setTextColor(textColor);
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_ITEM);
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        tvName.setSingleLine(true);
        tvName.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(tvName, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String protoLabel = node.type.toUpperCase(Locale.ROOT);
        if ("HYSTERIA2".equals(protoLabel)) protoLabel = "HY2";
        top.addView(AcidWidgets.statusTag(ctx, dark, protoLabel, accentColor));
        card.addView(top);

        // Metrics row: server:port + Latency badge + Purity badge
        LinearLayout metrics = new LinearLayout(ctx);
        metrics.setOrientation(LinearLayout.HORIZONTAL);
        metrics.setGravity(Gravity.CENTER_VERTICAL);
        metrics.setPadding(0, AcidTheme.dp(ctx, 5), 0, AcidTheme.dp(ctx, 4));

        TextView tvEndpoint = new TextView(ctx);
        tvEndpoint.setText(node.server + ":" + node.port);
        tvEndpoint.setTextColor(mutedColor);
        tvEndpoint.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvEndpoint.setSingleLine(true);
        tvEndpoint.setEllipsize(TextUtils.TruncateAt.END);
        metrics.addView(tvEndpoint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Latency tag
        String latText;
        int latColor;
        if (node.latencyMs >= 0) {
            latText = node.latencyMs + "ms";
            latColor = node.latencyMs < 250 ? AcidTheme.COLOR_GREEN
                : (node.latencyMs < 650 ? AcidTheme.COLOR_AMBER : AcidTheme.COLOR_RED);
        } else if (node.latencyMs == VeilProxySubscriptionManager.LATENCY_FAILED) {
            latText = AcidLocale.tr("超时");
            latColor = AcidTheme.COLOR_RED;
        } else {
            latText = AcidLocale.tr("未测");
            latColor = mutedColor;
        }
        metrics.addView(AcidWidgets.statusTag(ctx, dark, latText, latColor));

        // Purity tag
        String purText;
        int purColor;
        if (node.purityScore >= 0) {
            purText = AcidLocale.tr(node.purityLabel) + " " + node.purityScore;
            if (node.purityScore >= 90) purColor = AcidTheme.COLOR_GREEN;
            else if (node.purityScore >= 65) purColor = accentColor;
            else if (node.purityScore >= 35) purColor = AcidTheme.COLOR_AMBER;
            else purColor = AcidTheme.COLOR_RED;
        } else {
            purText = AcidLocale.tr("未检纯净");
            purColor = mutedColor;
        }
        TextView purTag = AcidWidgets.statusTag(ctx, dark, purText, purColor);
        LinearLayout.LayoutParams ptLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        ptLp.leftMargin = AcidTheme.dp(ctx, 5);
        metrics.addView(purTag, ptLp);
        card.addView(metrics);

        // Exit IP / Geo / ISP summary (if probed)
        if (!node.exitIp.isEmpty() || !node.isp.isEmpty() || !node.riskSummary.isEmpty()) {
            StringBuilder info = new StringBuilder();
            if (!node.exitIp.isEmpty()) info.append(node.exitIp);
            if (!node.countryCode.isEmpty() || !node.city.isEmpty()) {
                if (info.length() > 0) info.append(" · ");
                if (!node.countryCode.isEmpty()) info.append(node.countryCode);
                if (!node.city.isEmpty()) info.append(' ').append(node.city);
            }
            if (!node.isp.isEmpty()) {
                if (info.length() > 0) info.append(" · ");
                info.append(node.isp);
            }
            if (!node.riskSummary.isEmpty()) {
                if (info.length() > 0) info.append(" · ");
                info.append(node.riskSummary);
            }
            TextView tvGeo = new TextView(ctx);
            tvGeo.setText(info.toString());
            tvGeo.setTextColor(mutedColor);
            tvGeo.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
            tvGeo.setPadding(0, 0, 0, AcidTheme.dp(ctx, 6));
            card.addView(tvGeo);
        }

        // Action row
        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        TextView btnProbe = buildActionBtn(
            ctx, dark, AcidLocale.tr("测纯净度"), accentColor, false,
            new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    startSinglePurityProbe(node);
                }
            }
        );
        actions.addView(btnProbe, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));

        String selectLabel = mPickerMode
            ? (isSelected ? AcidLocale.tr("已选中 (点击确认)") : AcidLocale.tr("选择此节点"))
            : (isSelected ? AcidLocale.tr("当前已应用") : AcidLocale.tr("应用到当前容器"));
        TextView btnSelect = buildActionBtn(
            ctx, dark, selectLabel, isSelected ? AcidTheme.COLOR_GREEN : accentColor, !isSelected || mPickerMode,
            new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    handleNodeChosen(node);
                }
            }
        );
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f);
        sLp.leftMargin = AcidTheme.dp(ctx, 8);
        actions.addView(btnSelect, sLp);

        card.addView(actions);
        return card;
    }

    private void handleNodeChosen(VeilProxySubscriptionManager.ProxyNode node) {
        if (node == null) return;
        Context ctx = getContext();
        if (mPickerMode && mPickerListener != null) {
            final OnNodeSelectedListener l = mPickerListener;
            mPickerMode = false;
            mPickerListener = null;
            mPickerCurrentProxyUri = "";
            l.onNodeSelected(node);
            if (!handleBackPressed()) {
                dismiss();
            }
            return;
        }
        if (mController == null) return;
        if (!node.isDirectTunnelSupported()) {
            if (node.clashYamlBlock == null || node.clashYamlBlock.trim().isEmpty()) {
                AcidFeedback.error(ctx, AcidLocale.tr("节点配置不完整，无法启用"));
                return;
            }
            if (mController.getMihomoEngine() == null || !mController.getMihomoEngine().isBinaryAvailable()) {
                AcidFeedback.error(ctx, AcidLocale.tr("Mihomo 内核不可用，无法启用该协议节点"));
                return;
            }
        }
        VeilContainerManager.Container activeC = mController.getActiveContainer();
        if (activeC == null) return;
        mController.updateContainerAndSync(
            activeC.id,
            activeC.label,
            activeC.profile,
            node.toVeilNodeUri(),
            activeC.keep,
            true
        );
        AcidFeedback.info(ctx, AcidLocale.tr("已切换当前容器代理为: ") + node.name);
        refreshNodeListInPlaceOrFull();
    }

    private void startSinglePurityProbe(final VeilProxySubscriptionManager.ProxyNode node) {
        if (mController == null || mController.getNodeProbeManager() == null || node == null) return;
        mProbeCancelledOrDone = false;
        mProbeProgressText = AcidLocale.tr("正在探测节点: ") + node.name + " ...";
        refreshActivePage();
        mController.getNodeProbeManager().probeSingleNodeAsync(node, true, new VeilNodeProbeManager.ProbeProgressListener() {
            @Override
            public void onProgress(int completed, int total, VeilProxySubscriptionManager.ProxyNode latestNode) {
                refreshNodeListInPlaceOrFull();
            }

            @Override
            public void onFinished(boolean cancelled, String summaryMessage) {
                mProbeCancelledOrDone = true;
                mProbeProgressText = summaryMessage;
                refreshActivePage();
            }
        });
    }

    private void startBatchProbe(boolean includePurity) {
        if (mController == null || mController.getSubscriptionManager() == null
            || mController.getNodeProbeManager() == null) return;
        List<VeilProxySubscriptionManager.ProxyNode> targets = mController.getSubscriptionManager().listNodes(
            mSelectedSubId.isEmpty() ? null : mSelectedSubId,
            mSearchQuery,
            mSortMode
        );
        if (targets.isEmpty()) {
            AcidFeedback.info(getContext(), AcidLocale.tr("当前列表没有可探测的节点"));
            return;
        }
        mProbeCancelledOrDone = false;
        mLastNodeListUiRefreshMs = 0L;
        mProbeProgressText = AcidLocale.tr(includePurity ? "正在批量检测 IP 纯净度: 0/" : "正在批量测速: 0/") + targets.size();
        refreshActivePage();

        VeilNodeProbeManager.ProbeProgressListener listener = new VeilNodeProbeManager.ProbeProgressListener() {
            @Override
            public void onProgress(int completed, int total, VeilProxySubscriptionManager.ProxyNode latestNode) {
                mProbeProgressText = AcidLocale.tr("探测进度: ") + completed + "/" + total
                    + (latestNode != null ? (" · " + latestNode.name) : "");
                if (!isShowing() || getPageDepth() != 0) return;
                if (mProbeProgressView != null && mProbeProgressView.isAttachedToWindow()) {
                    mProbeProgressView.setText(mProbeProgressText);
                    if (mProbeProgressView.getVisibility() != View.VISIBLE) {
                        mProbeProgressView.setVisibility(View.VISIBLE);
                    }
                }
                long now = System.currentTimeMillis();
                if (now - mLastNodeListUiRefreshMs >= PROGRESS_UI_THROTTLE_MS) {
                    mLastNodeListUiRefreshMs = now;
                    refreshNodeListInPlaceOrFull();
                }
            }

            @Override
            public void onFinished(boolean cancelled, String summaryMessage) {
                mProbeCancelledOrDone = true;
                mProbeProgressText = summaryMessage;
                mLastNodeListUiRefreshMs = 0L;
                if (isShowing() && getPageDepth() == 0) {
                    refreshActivePage();
                }
            }
        };
        if (includePurity) {
            mController.getNodeProbeManager().probePurityBatchAsync(targets, listener);
        } else {
            mController.getNodeProbeManager().probeLatencyBatchAsync(targets, listener);
        }
    }

    private void triggerRefreshSubscription(
        final VeilProxySubscriptionManager.Subscription sub,
        boolean viaActiveProxy
    ) {
        if (sub == null || mController == null || mController.getSubscriptionManager() == null) return;
        if (mFetchingSubscription) return;
        int livePort = mController.getLiveLocalProxyPort();
        int primaryPort = viaActiveProxy ? livePort : 0;
        int fallbackPort = viaActiveProxy ? 0 : livePort;

        mFetchingSubscription = true;
        mProbeCancelledOrDone = false;
        mProbeProgressText = AcidLocale.tr("正在拉取订阅: ") + sub.name + " ...";
        refreshActivePage();
        try {
            mController.getSubscriptionManager().fetchSubscriptionAsync(
                sub.id, sub.name, sub.url, primaryPort, fallbackPort,
                new VeilProxySubscriptionManager.FetchCallback() {
                    @Override
                    public void onComplete(VeilProxySubscriptionManager.FetchResult result) {
                        try {
                            mProbeCancelledOrDone = true;
                            if (result != null && result.ok) {
                                mProbeProgressText = AcidLocale.tr("订阅已更新: ")
                                    + result.nodeCount + AcidLocale.tr(" 个节点");
                                AcidFeedback.info(getContext(), mProbeProgressText);
                            } else {
                                mProbeProgressText = result != null ? result.error : AcidLocale.tr("订阅更新失败");
                                AcidFeedback.error(getContext(), mProbeProgressText);
                            }
                        } finally {
                            mFetchingSubscription = false;
                            refreshActivePage();
                        }
                    }
                }
            );
        } catch (Throwable t) {
            mFetchingSubscription = false;
            mProbeCancelledOrDone = true;
            mProbeProgressText = AcidLocale.tr("订阅更新失败: ") + t.getMessage();
            AcidFeedback.error(getContext(), mProbeProgressText);
            refreshActivePage();
        }
    }

    private void confirmDeleteSubscription(final VeilProxySubscriptionManager.Subscription sub) {
        final Context ctx = getContext();
        new AcidDialog(ctx, mIsDarkMode)
            .setTitle("删除订阅")
            .setMessage(AcidLocale.tr("确定删除订阅") + " \"" + sub.name + "\" " + AcidLocale.tr("及其全部节点？"))
            .setNegativeButton("取消", null)
            .setDangerButton("删除", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    if (mController != null && mController.getSubscriptionManager() != null) {
                        mController.getSubscriptionManager().deleteSubscription(sub.id);
                        if (sub.id.equals(mSelectedSubId)) mSelectedSubId = "";
                    }
                    AcidFeedback.info(ctx, AcidLocale.tr("已删除订阅"));
                    refreshActivePage();
                    return true;
                }
            })
            .show();
    }

    private SheetPage buildAddSubscriptionPage() {
        final int[] importMode = new int[] { 0 }; // 0 = URL, 1 = Raw Text/YAML
        final boolean[] useProxyFetch = new boolean[] { false };
        final String[] draftName = new String[] { "" };
        final String[] draftUrl = new String[] { "" };
        final String[] draftContent = new String[] { "" };

        return new SheetPage("导入代理订阅", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                final Context ctx = getContext();
                final boolean dark = mIsDarkMode;
                final int textColor = AcidTheme.text(dark);
                final int mutedColor = AcidTheme.muted(dark);
                final int accentColor = AcidTheme.accent(dark);

                LinearLayout modeCard = AcidWidgets.contentCard(ctx, dark);
                modeCard.addView(AcidWidgets.segmentedTabs(
                    ctx,
                    dark,
                    new String[] { "订阅链接", "粘贴节点 / YAML" },
                    importMode[0],
                    accentColor,
                    new AcidWidgets.OnTabSelectedListener() {
                        @Override
                        public void onTabSelected(int index) {
                            importMode[0] = index;
                            refreshActivePage();
                        }
                    }
                ));
                container.addView(modeCard);

                container.addView(AcidWidgets.sectionHeader(ctx, dark, "订阅名称 (可选)"));
                LinearLayout nameCard = AcidWidgets.contentCard(ctx, dark);
                final EditText etName = new EditText(ctx);
                etName.setSingleLine(true);
                etName.setText(draftName[0]);
                etName.setHint(AcidLocale.tr("例如: 自建机场 / 住宅专线"));
                etName.setHintTextColor(mutedColor);
                etName.setTextColor(textColor);
                etName.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
                etName.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8));
                etName.setBackground(AcidTheme.pillBg(
                    ctx, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL
                ));
                nameCard.addView(etName);
                container.addView(nameCard);

                if (importMode[0] == 0) {
                    container.addView(AcidWidgets.sectionHeader(ctx, dark, "订阅地址 (Clash / Base64 / URI)"));
                    LinearLayout urlCard = AcidWidgets.contentCard(ctx, dark);
                    final EditText etUrl = new EditText(ctx);
                    etUrl.setSingleLine(true);
                    etUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
                    etUrl.setText(draftUrl[0]);
                    etUrl.setHint("https://example.com/sub?token=...");
                    etUrl.setHintTextColor(mutedColor);
                    etUrl.setTextColor(textColor);
                    etUrl.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
                    etUrl.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8));
                    etUrl.setBackground(AcidTheme.pillBg(
                        ctx, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL
                    ));
                    urlCard.addView(etUrl);

                    boolean hasActiveProxy = mController != null && mController.getLiveLocalProxyPort() > 0;
                    if (hasActiveProxy) {
                        LinearLayout swWrap = new LinearLayout(ctx);
                        swWrap.setOrientation(LinearLayout.VERTICAL);
                        swWrap.setPadding(0, AcidTheme.dp(ctx, 8), 0, 0);
                        swWrap.addView(AcidWidgets.switchRow(
                            ctx,
                            dark,
                            AcidIcons.ICON_PROXY_SUB,
                            accentColor,
                            "优先通过活跃代理拉取订阅",
                            "适用于被屏蔽或需代理访问的机场订阅链接（失败自动回退直连）",
                            useProxyFetch[0],
                            new AcidWidgets.OnToggleListener() {
                                @Override
                                public void onToggle(boolean isChecked) {
                                    useProxyFetch[0] = isChecked;
                                }
                            }
                        ));
                        urlCard.addView(swWrap);
                    }
                    container.addView(urlCard);

                    LinearLayout btnWrap = new LinearLayout(ctx);
                    btnWrap.setOrientation(LinearLayout.HORIZONTAL);
                    btnWrap.setPadding(0, AcidTheme.dp(ctx, 8), 0, AcidTheme.dp(ctx, 6));
                    final TextView btnFetch = buildActionBtn(
                        ctx, dark,
                        AcidLocale.tr(mFetchingSubscription ? "正在拉取订阅..." : "拉取并解析节点"),
                        accentColor, true, null
                    );
                    btnFetch.setEnabled(!mFetchingSubscription);
                    btnFetch.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            if (mFetchingSubscription || mController == null || mController.getSubscriptionManager() == null) {
                                return;
                            }
                            draftName[0] = etName.getText() != null ? etName.getText().toString().trim() : "";
                            draftUrl[0] = etUrl.getText() != null ? etUrl.getText().toString().trim() : "";
                            if (draftUrl[0].isEmpty()) {
                                AcidFeedback.error(ctx, AcidLocale.tr("请输入订阅链接"));
                                return;
                            }
                            AcidTheme.hideKeyboard(VeilProxySubscriptionSheet.this);
                            mFetchingSubscription = true;
                            btnFetch.setEnabled(false);
                            btnFetch.setText(AcidLocale.tr("正在拉取订阅..."));
                            int livePort = mController.getLiveLocalProxyPort();
                            int primaryPort = useProxyFetch[0] ? livePort : 0;
                            int fallbackPort = useProxyFetch[0] ? 0 : livePort;
                            try {
                                mController.getSubscriptionManager().fetchSubscriptionAsync(
                                    null, draftName[0], draftUrl[0], primaryPort, fallbackPort,
                                    new VeilProxySubscriptionManager.FetchCallback() {
                                        @Override
                                        public void onComplete(VeilProxySubscriptionManager.FetchResult result) {
                                            try {
                                                if (result != null && result.ok) {
                                                    mSelectedSubId = result.subscription != null ? result.subscription.id : "";
                                                    AcidFeedback.info(ctx, AcidLocale.tr("成功导入 ") + result.nodeCount + AcidLocale.tr(" 个节点"));
                                                    popPage();
                                                } else {
                                                    AcidFeedback.error(ctx, result != null ? result.error : AcidLocale.tr("拉取订阅失败"));
                                                }
                                            } finally {
                                                mFetchingSubscription = false;
                                                btnFetch.setEnabled(true);
                                                btnFetch.setText(AcidLocale.tr("拉取并解析节点"));
                                            }
                                        }
                                    }
                                );
                            } catch (Throwable t) {
                                mFetchingSubscription = false;
                                btnFetch.setEnabled(true);
                                btnFetch.setText(AcidLocale.tr("拉取并解析节点"));
                                AcidFeedback.error(ctx, AcidLocale.tr("拉取订阅失败: ") + t.getMessage());
                            }
                        }
                    });
                    btnWrap.addView(btnFetch, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ));
                    container.addView(btnWrap);
                } else {
                    container.addView(AcidWidgets.sectionHeader(ctx, dark, "粘贴 Clash YAML / Base64 / 代理链接"));
                    LinearLayout bodyCard = AcidWidgets.contentCard(ctx, dark);
                    final EditText etBody = new EditText(ctx);
                    etBody.setMinLines(5);
                    etBody.setMaxLines(10);
                    etBody.setGravity(Gravity.TOP | Gravity.START);
                    etBody.setText(draftContent[0]);
                    etBody.setHint("vless://... / vmess://... / ss://... / trojan://... / hy2://... / tuic://... / proxies:");
                    etBody.setHintTextColor(mutedColor);
                    etBody.setTextColor(textColor);
                    etBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                    etBody.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8));
                    etBody.setBackground(AcidTheme.pillBg(
                        ctx, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL
                    ));
                    bodyCard.addView(etBody);
                    container.addView(bodyCard);

                    LinearLayout btnWrap = new LinearLayout(ctx);
                    btnWrap.setOrientation(LinearLayout.HORIZONTAL);
                    btnWrap.setPadding(0, AcidTheme.dp(ctx, 8), 0, AcidTheme.dp(ctx, 6));
                    TextView btnImport = buildActionBtn(
                        ctx, dark, AcidLocale.tr("解析并导入节点"), accentColor, true,
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                draftName[0] = etName.getText() != null ? etName.getText().toString().trim() : "";
                                draftContent[0] = etBody.getText() != null ? etBody.getText().toString().trim() : "";
                                if (draftContent[0].isEmpty()) {
                                    AcidFeedback.error(ctx, AcidLocale.tr("请粘贴节点内容"));
                                    return;
                                }
                                AcidTheme.hideKeyboard(VeilProxySubscriptionSheet.this);
                                VeilProxySubscriptionManager.FetchResult res =
                                    mController.getSubscriptionManager().addManualSubscription(draftName[0], draftContent[0]);
                                if (res.ok) {
                                    mSelectedSubId = res.subscription != null ? res.subscription.id : "";
                                    AcidFeedback.info(ctx, AcidLocale.tr("成功导入 ") + res.nodeCount + AcidLocale.tr(" 个节点"));
                                    popPage();
                                } else {
                                    AcidFeedback.error(ctx, res.error);
                                }
                            }
                        }
                    );
                    btnWrap.addView(btnImport, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ));
                    container.addView(btnWrap);
                }
            }
        });
    }

    private static TextView buildSubCapsule(
        Context ctx,
        boolean dark,
        String label,
        boolean active,
        int accent,
        View.OnClickListener listener
    ) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tv.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tv.setTextColor(active ? AcidTheme.onColor(accent) : AcidTheme.text(dark));
        tv.setSingleLine(true);
        tv.setPadding(AcidTheme.dp(ctx, 11), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 11), AcidTheme.dp(ctx, 6));
        if (active) {
            tv.setBackground(AcidTheme.interactiveBg(
                ctx, accent, AcidTheme.adjustPressFill(accent, dark), 0, AcidTheme.RADIUS_PILL
            ));
        } else {
            tv.setBackground(AcidTheme.interactiveBg(
                ctx, AcidTheme.subtle(dark), AcidTheme.rowPressed(dark), AcidTheme.border(dark), AcidTheme.RADIUS_PILL
            ));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.rightMargin = AcidTheme.dp(ctx, 6);
        tv.setLayoutParams(lp);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(listener);
        return tv;
    }

    private static TextView buildActionBtn(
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
        if (listener != null) btn.setOnClickListener(listener);
        return btn;
    }
}
