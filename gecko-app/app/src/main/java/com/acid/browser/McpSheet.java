package com.acid.browser;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/**
 * Model Context Protocol (MCP) Control Gateway, Remote Relay & Authentication Sheet
 * built on {@link AcidBottomSheetView}'s {@link SheetPage} template and {@link AcidWidgets}.
 */
public class McpSheet extends AcidBottomSheetView {

    public interface OnMcpActionListener {
        void onToggleMcpServer(boolean enable);
        void onRestartMcpServer();
        void onStartMcpRelay(String url, String token, String proxyMode, String proxyUrl);
        void onStopMcpRelay();
    }

    private static final String[] PROXY_MODES = new String[]{
        VeilMcpRelayClient.PROXY_MODE_AUTO,
        VeilMcpRelayClient.PROXY_MODE_CUSTOM,
        VeilMcpRelayClient.PROXY_MODE_DIRECT
    };

    private static final String[] PROXY_MODE_LABELS = new String[]{
        "自动",
        "自定义代理",
        "直连"
    };

    private final BrowserDataStore mDataStore;
    private final HttpControlServer mServer;
    private final VeilMcpRelayClient mRelayClient;
    private final OnMcpActionListener mListener;

    // Draft form state preserved across in-sheet refreshes
    private String mDraftRelayUrl;
    private String mDraftRelayToken;
    private String mDraftProxyMode;
    private String mDraftProxyUrl;
    private boolean mTokenVisible = false;
    private boolean mDraftInitialized = false;

    // Live views for in-place relay status updates without stealing EditText focus
    private View mRelayStatusDot;
    private TextView mRelayStatusText;
    private Switch mRelaySwitch;
    private boolean mUpdatingRelaySwitch = false;
    private boolean mRelayListenerRegistered = false;

    private final VeilMcpRelayClient.StatusListener mRelayStatusListener =
        new VeilMcpRelayClient.StatusListener() {
            @Override
            public void onStatusChanged(final VeilMcpRelayClient.StatusSnapshot snapshot) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        updateRelayStatus(snapshot);
                    }
                });
            }
        };

    public McpSheet(
        Context context,
        BrowserDataStore dataStore,
        HttpControlServer server,
        OnMcpActionListener listener
    ) {
        this(context, dataStore, server, null, listener);
    }

    public McpSheet(
        Context context,
        BrowserDataStore dataStore,
        HttpControlServer server,
        VeilMcpRelayClient relayClient,
        OnMcpActionListener listener
    ) {
        super(context);
        mDataStore = dataStore;
        mServer = server;
        mRelayClient = relayClient;
        mListener = listener;
        syncDraftFromStoreIfNeeded();
        setRootPage(buildMcpPage());
    }

    private void syncDraftFromStoreIfNeeded() {
        if (mDraftInitialized) return;
        mDraftRelayUrl = mDataStore != null ? mDataStore.getMcpRelayUrl() : "";
        mDraftRelayToken = mDataStore != null ? mDataStore.getMcpRelayToken() : "";
        mDraftProxyMode = mDataStore != null
            ? mDataStore.getMcpRelayProxyMode()
            : VeilMcpRelayClient.PROXY_MODE_AUTO;
        mDraftProxyUrl = mDataStore != null ? mDataStore.getMcpRelayProxyUrl() : "";
        mDraftInitialized = true;
    }

    @Override
    protected void onResetToRootPage() {
        setRootPage(buildMcpPage());
    }

    @Override
    public void show() {
        registerRelayListener();
        if (getPageDepth() == 0) {
            setRootPage(buildMcpPage());
        } else {
            refreshActivePage();
        }
        super.show();
        if (mRelayClient != null) {
            updateRelayStatus(mRelayClient.getStatusSnapshot());
        }
    }

    @Override
    public void dismiss() {
        unregisterRelayListener();
        super.dismiss();
    }

    public void detach() {
        unregisterRelayListener();
    }

    private void registerRelayListener() {
        if (mRelayClient != null && !mRelayListenerRegistered) {
            mRelayClient.addStatusListener(mRelayStatusListener);
            mRelayListenerRegistered = true;
        }
    }

    private void unregisterRelayListener() {
        if (mRelayClient != null && mRelayListenerRegistered) {
            mRelayClient.removeStatusListener(mRelayStatusListener);
            mRelayListenerRegistered = false;
        }
    }

    public void renderContent() {
        setRootPage(buildMcpPage());
    }

    private SheetPage buildMcpPage() {
        return new SheetPage("MCP 服务", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                syncDraftFromStoreIfNeeded();
                final Context ctx = getContext();
                final int textColor = AcidTheme.text(mIsDarkMode);
                final int mutedColor = AcidTheme.muted(mIsDarkMode);
                final int accentColor = AcidTheme.accent(mIsDarkMode);

                final boolean isRunning = mServer != null && mServer.isRunning();
                final int port = mServer != null ? mServer.getPort() : HttpControlServer.DEFAULT_PORT;
                final boolean lanEnabled = mDataStore != null && mDataStore.isMcpLanEnabled();
                final boolean authEnabled = mDataStore != null && mDataStore.isMcpAuthEnabled();
                final String token = mDataStore != null ? mDataStore.getOrCreateMcpToken() : "";
                final String lanIp = HttpControlServer.getLocalIpAddress();

                // 1. Hero Status Card (SP_HERO = 15sp Bold)
                LinearLayout hero = AcidWidgets.heroCard(
                    ctx, mIsDarkMode,
                    isRunning ? accentColor : AcidTheme.border(mIsDarkMode)
                );

                LinearLayout topRow = new LinearLayout(ctx);
                topRow.setOrientation(LinearLayout.HORIZONTAL);
                topRow.setGravity(Gravity.CENTER_VERTICAL);

                AcidIcons.SvgIconView iconView = new AcidIcons.SvgIconView(
                    ctx, AcidIcons.ICON_TERMINAL, isRunning ? accentColor : mutedColor, 28
                );
                topRow.addView(iconView);

                LinearLayout titleCol = new LinearLayout(ctx);
                titleCol.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                );
                tLp.leftMargin = AcidTheme.dp(ctx, 10);
                tLp.rightMargin = AcidTheme.dp(ctx, 8);

                TextView tvTitle = new TextView(ctx);
                tvTitle.setText(AcidLocale.tr(isRunning ? "MCP 服务运行中" : "MCP 服务已停止"));
                tvTitle.setTextColor(textColor);
                tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_HERO);
                tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
                titleCol.addView(tvTitle);

                TextView tvDesc = new TextView(ctx);
                tvDesc.setText(AcidLocale.tr("允许外部 AI 客户端控制浏览器"));
                tvDesc.setTextColor(mutedColor);
                tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                tvDesc.setPadding(0, AcidTheme.dp(ctx, 3), 0, 0);
                titleCol.addView(tvDesc);

                topRow.addView(titleCol, tLp);

                final Switch sw = new Switch(ctx);
                sw.setChecked(isRunning);
                AcidWidgets.styleSwitch(sw, mIsDarkMode, isRunning);
                sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                        if (mListener != null) {
                            mListener.onToggleMcpServer(isChecked);
                        }
                        post(new Runnable() {
                            @Override public void run() { refreshActivePage(); }
                        });
                    }
                });
                topRow.addView(sw);
                hero.addView(topRow);
                hero.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        sw.setChecked(!sw.isChecked());
                    }
                });
                container.addView(hero);

                // 2. Remote Relay Section (远程中继 · 云端连控)
                container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "远程中继 (云端连控)"));
                container.addView(buildRemoteRelayCard(ctx, textColor, mutedColor, accentColor));

                // 3. Connection Endpoints Section
                container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "连接地址"));

                final String localUrl = "http://127.0.0.1:" + port + "/mcp";
                final String lanUrl = (lanIp != null) ? ("http://" + lanIp + ":" + port + "/mcp") : null;

                String lanSub = (isRunning && lanEnabled && lanIp == null) ? "未连接 Wi-Fi" : null;

                container.addView(AcidWidgets.groupCard(
                    ctx, mIsDarkMode,
                    AcidWidgets.navRow(
                        ctx, mIsDarkMode, AcidIcons.ICON_MOBILE, accentColor,
                        "本机地址", null, isRunning ? localUrl : "未启动", false,
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                if (isRunning) {
                                    copyToClipboard(ctx, localUrl, "本机地址");
                                } else {
                                    AcidFeedback.info(ctx, "请先启动 MCP 服务");
                                }
                            }
                        }
                    ),
                    AcidWidgets.navRow(
                        ctx, mIsDarkMode, AcidIcons.ICON_GLOBE, lanEnabled ? accentColor : mutedColor,
                        "局域网地址", lanSub,
                        (isRunning && lanEnabled && lanUrl != null) ? lanUrl : (lanEnabled ? "未就绪" : "未开启"), false,
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                if (!isRunning) {
                                    AcidFeedback.info(ctx, "请先启动 MCP 服务");
                                } else if (!lanEnabled) {
                                    AcidFeedback.info(ctx, "请先开启局域网访问");
                                } else if (lanUrl != null) {
                                    copyToClipboard(ctx, lanUrl, "局域网地址");
                                } else {
                                    AcidFeedback.warn(ctx, "当前未检测到局域网 IP，请确认已连接 Wi-Fi");
                                }
                            }
                        }
                    ),
                    AcidWidgets.valueRow(
                        ctx, mIsDarkMode, AcidIcons.ICON_TERMINAL, mutedColor,
                        "服务端口", String.valueOf(port), null
                    )
                ));

                // 4. Security & Bearer Token Authentication Section
                container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "Token 认证"));

                String maskedToken = (token.length() > 16)
                    ? (token.substring(0, 8) + "••••••••" + token.substring(token.length() - 8))
                    : token;

                container.addView(AcidWidgets.groupCard(
                    ctx, mIsDarkMode,
                    AcidWidgets.switchRow(
                        ctx, mIsDarkMode, AcidIcons.ICON_SHIELD, accentColor,
                        "启用 Token 认证",
                        null,
                        authEnabled,
                        new AcidWidgets.OnToggleListener() {
                            @Override
                            public void onToggle(boolean isChecked) {
                                if (mDataStore != null) {
                                    mDataStore.setMcpAuthEnabled(isChecked);
                                }
                                AcidFeedback.info(ctx, isChecked ? "已启用 MCP Token 认证" : "已停用 Token 认证");
                                refreshActivePage();
                            }
                        }
                    ),
                    AcidWidgets.navRow(
                        ctx, mIsDarkMode, AcidIcons.ICON_EDIT, accentColor,
                        "访问 Token", null, maskedToken, true,
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                copyToClipboard(ctx, token, "Token");
                                showTokenDetailDialog(ctx, token);
                            }
                        }
                    ),
                    AcidWidgets.navRow(
                        ctx, mIsDarkMode, AcidIcons.ICON_RELOAD, mutedColor,
                        "重置 Token", null, null, true,
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                AcidDialogs.confirm(
                                    ctx, mIsDarkMode, "重置 Token",
                                    "重置后旧 Token 立即失效，客户端需更新。",
                                    "重置",
                                    new Runnable() {
                                        @Override
                                        public void run() {
                                            if (mDataStore != null) {
                                                String newToken = mDataStore.generateNewMcpToken();
                                                copyToClipboard(ctx, newToken, "Token");
                                                AcidFeedback.ok(ctx, "新令牌已生成并复制到剪贴板");
                                            }
                                            refreshActivePage();
                                        }
                                    }
                                );
                            }
                        }
                    )
                ));

                // 5. Network Exposure Policy Section
                container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "网络访问控制"));

                container.addView(AcidWidgets.groupCard(
                    ctx, mIsDarkMode,
                    AcidWidgets.switchRow(
                        ctx, mIsDarkMode, AcidIcons.ICON_GLOBE, accentColor,
                        "允许局域网连接",
                        "同一 Wi-Fi 设备可访问",
                        lanEnabled,
                        new AcidWidgets.OnToggleListener() {
                            @Override
                            public void onToggle(boolean isChecked) {
                                if (mDataStore != null) {
                                    mDataStore.setMcpLanEnabled(isChecked);
                                }
                                if (isChecked && !authEnabled) {
                                    AcidFeedback.warn(ctx, "已允许局域网连接，建议开启上方令牌认证以保安全");
                                } else {
                                    AcidFeedback.info(ctx, isChecked ? "已允许局域网连接" : "已限制仅本机回环访问");
                                }
                                if (mServer != null && mServer.isRunning() && mListener != null) {
                                    mListener.onRestartMcpServer();
                                }
                                refreshActivePage();
                            }
                        }
                    )
                ));

                // 6. Instruction & Usage Guidance Card
                container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "使用说明"));

                LinearLayout tipCard = AcidWidgets.contentCard(ctx, mIsDarkMode);
                TextView tvTip = new TextView(ctx);
                tvTip.setTextColor(mutedColor);
                tvTip.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                tvTip.setLineSpacing(AcidTheme.dp(ctx, 3), 1.0f);
                tvTip.setText(AcidLocale.tr(
                    "请求头携带 Authorization: Bearer <Token> 或参数 ?token=<Token>。\n"
                    + "局域网通信未加密，请仅在可信 Wi-Fi 开启。"
                ));
                tipCard.addView(tvTip);
                container.addView(tipCard);
            }
        });
    }

    private LinearLayout buildRemoteRelayCard(
        final Context ctx,
        final int textColor,
        final int mutedColor,
        final int accentColor
    ) {
        final boolean dark = mIsDarkMode;
        LinearLayout card = AcidWidgets.contentCard(ctx, dark);

        // Top row: Title + Status Badge + Native Switch
        LinearLayout headerRow = new LinearLayout(ctx);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(ctx);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        );
        titleLp.rightMargin = AcidTheme.dp(ctx, 8);

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText(AcidLocale.tr("远程中继"));
        tvTitle.setTextColor(textColor);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_ITEM);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(tvTitle);

        LinearLayout statusRow = new LinearLayout(ctx);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(0, AcidTheme.dp(ctx, 4), 0, 0);

        mRelayStatusDot = new View(ctx);
        int dotSize = AcidTheme.dp(ctx, 8);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dotSize, dotSize);
        dotLp.rightMargin = AcidTheme.dp(ctx, 6);
        statusRow.addView(mRelayStatusDot, dotLp);

        mRelayStatusText = new TextView(ctx);
        mRelayStatusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        mRelayStatusText.setSingleLine(true);
        mRelayStatusText.setEllipsize(TextUtils.TruncateAt.END);
        statusRow.addView(mRelayStatusText, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        titleCol.addView(statusRow);
        headerRow.addView(titleCol, titleLp);

        boolean relayStarted = mRelayClient != null && mRelayClient.isStarted();
        mRelaySwitch = new Switch(ctx);
        mUpdatingRelaySwitch = true;
        mRelaySwitch.setChecked(relayStarted);
        AcidWidgets.styleSwitch(mRelaySwitch, dark, relayStarted);
        mUpdatingRelaySwitch = false;
        headerRow.addView(mRelaySwitch);
        card.addView(headerRow);

        // Divider
        View div = new View(ctx);
        div.setBackgroundColor(AcidTheme.border(dark));
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, AcidTheme.dp(ctx, 1))
        );
        divLp.topMargin = AcidTheme.dp(ctx, 10);
        divLp.bottomMargin = AcidTheme.dp(ctx, 10);
        card.addView(div, divLp);

        // Relay URL Input
        card.addView(buildFieldLabel(ctx, dark, "中继地址"));
        final EditText etUrl = new EditText(ctx);
        styleRelayEditText(etUrl, ctx, dark, "wss://relay.example.com/_veil_mcp_agent");
        etUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        etUrl.setText(mDraftRelayUrl != null ? mDraftRelayUrl : "");
        etUrl.addTextChangedListener(new SimpleTextWatcher() {
            @Override
            public void onChanged(String text) {
                mDraftRelayUrl = text;
            }
        });
        card.addView(etUrl);

        // Relay Token Input (masked + eye toggle)
        card.addView(buildFieldLabel(ctx, dark, "访问令牌"));
        LinearLayout tokenBox = new LinearLayout(ctx);
        tokenBox.setOrientation(LinearLayout.HORIZONTAL);
        tokenBox.setGravity(Gravity.CENTER_VERTICAL);
        tokenBox.setBackground(AcidTheme.pillBg(
            ctx, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL
        ));
        LinearLayout.LayoutParams tokenBoxLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        tokenBoxLp.bottomMargin = AcidTheme.dp(ctx, 8);

        final EditText etToken = new EditText(ctx);
        etToken.setSingleLine(true);
        etToken.setHint(AcidLocale.tr("输入 Relay Token"));
        etToken.setHintTextColor(mutedColor);
        etToken.setTextColor(textColor);
        etToken.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        etToken.setBackground(null);
        etToken.setPadding(
            AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 4), AcidTheme.dp(ctx, 8)
        );
        applyTokenInputVisibility(etToken, mTokenVisible);
        etToken.setText(mDraftRelayToken != null ? mDraftRelayToken : "");
        etToken.addTextChangedListener(new SimpleTextWatcher() {
            @Override
            public void onChanged(String text) {
                mDraftRelayToken = text;
            }
        });
        tokenBox.addView(etToken, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ));

        final LinearLayout eyeBtn = new LinearLayout(ctx);
        eyeBtn.setGravity(Gravity.CENTER);
        int eyeSize = AcidTheme.dp(ctx, 36);
        eyeBtn.setLayoutParams(new LinearLayout.LayoutParams(eyeSize, eyeSize));
        eyeBtn.setClickable(true);
        eyeBtn.setFocusable(true);
        eyeBtn.setBackground(AcidTheme.interactiveBg(
            ctx, Color.TRANSPARENT, AcidTheme.rowPressed(dark), 0, AcidTheme.RADIUS_CONTROL
        ));
        final AcidIcons.SvgIconView eyeIcon = new AcidIcons.SvgIconView(
            ctx, AcidIcons.ICON_EYE, mTokenVisible ? accentColor : mutedColor, 16
        );
        eyeBtn.addView(eyeIcon);
        eyeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                mTokenVisible = !mTokenVisible;
                applyTokenInputVisibility(etToken, mTokenVisible);
                eyeIcon.setColor(mTokenVisible ? accentColor : mutedColor);
            }
        });
        tokenBox.addView(eyeBtn);
        card.addView(tokenBox, tokenBoxLp);

        // Exit Proxy Mode Selector (自动 / 自定义代理 / 直连)
        card.addView(buildFieldLabel(ctx, dark, "出口通道"));

        final LinearLayout customProxyWrap = new LinearLayout(ctx);
        customProxyWrap.setOrientation(LinearLayout.VERTICAL);

        final EditText etProxyUrl = new EditText(ctx);
        styleRelayEditText(etProxyUrl, ctx, dark, "http://127.0.0.1:7890");
        etProxyUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        etProxyUrl.setText(mDraftProxyUrl != null ? mDraftProxyUrl : "");
        etProxyUrl.addTextChangedListener(new SimpleTextWatcher() {
            @Override
            public void onChanged(String text) {
                mDraftProxyUrl = text;
            }
        });
        customProxyWrap.addView(etProxyUrl);

        final LinearLayout pillBar = new LinearLayout(ctx);
        pillBar.setOrientation(LinearLayout.HORIZONTAL);
        int barPad = AcidTheme.dp(ctx, 3);
        pillBar.setPadding(barPad, barPad, barPad, barPad);
        pillBar.setBackground(AcidTheme.pillBg(
            ctx, AcidTheme.searchBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL
        ));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        barLp.bottomMargin = AcidTheme.dp(ctx, 8);

        final TextView[] modeTabs = new TextView[PROXY_MODES.length];
        final Runnable updateModePills = new Runnable() {
            @Override
            public void run() {
                String activeMode = VeilMcpRelayClient.normalizeProxyMode(mDraftProxyMode);
                for (int i = 0; i < PROXY_MODES.length; i++) {
                    boolean active = PROXY_MODES[i].equals(activeMode);
                    TextView tab = modeTabs[i];
                    if (tab == null) continue;
                    tab.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                    if (active) {
                        tab.setTextColor(AcidTheme.onColor(accentColor));
                        tab.setBackground(AcidTheme.pillBg(ctx, accentColor, 0, AcidTheme.RADIUS_BADGE));
                    } else {
                        tab.setTextColor(mutedColor);
                        tab.setBackground(AcidTheme.interactiveBg(
                            ctx, Color.TRANSPARENT, AcidTheme.rowPressed(dark), 0, AcidTheme.RADIUS_BADGE
                        ));
                    }
                }
                customProxyWrap.setVisibility(
                    VeilMcpRelayClient.PROXY_MODE_CUSTOM.equals(activeMode) ? View.VISIBLE : View.GONE
                );
            }
        };

        for (int i = 0; i < PROXY_MODES.length; i++) {
            final int idx = i;
            TextView tab = new TextView(ctx);
            tab.setText(AcidLocale.tr(PROXY_MODE_LABELS[i]));
            tab.setGravity(Gravity.CENTER);
            tab.setSingleLine(true);
            tab.setEllipsize(TextUtils.TruncateAt.END);
            tab.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_FIELD_LABEL);
            tab.setPadding(AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 6));
            tab.setClickable(true);
            tab.setFocusable(true);
            tab.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    mDraftProxyMode = PROXY_MODES[idx];
                    updateModePills.run();
                }
            });
            modeTabs[i] = tab;
            pillBar.addView(tab, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ));
        }
        updateModePills.run();
        card.addView(pillBar, barLp);
        card.addView(customProxyWrap);

        // Save & Connect Action Button
        final Runnable triggerConnect = new Runnable() {
            @Override
            public void run() {
                String url = etUrl.getText() != null ? etUrl.getText().toString().trim() : "";
                String tok = etToken.getText() != null ? etToken.getText().toString().trim() : "";
                String mode = VeilMcpRelayClient.normalizeProxyMode(mDraftProxyMode);
                String pUrl = etProxyUrl.getText() != null ? etProxyUrl.getText().toString().trim() : "";

                if (VeilMcpRelayClient.normalizeRelayUrl(url) == null) {
                    AcidFeedback.warn(ctx, "请填写有效的中继地址 (wss:// 或 ws://)");
                    revertRelaySwitch();
                    return;
                }
                if (tok.isEmpty()) {
                    AcidFeedback.warn(ctx, "请填写远程中继访问令牌");
                    revertRelaySwitch();
                    return;
                }
                if (VeilMcpRelayClient.PROXY_MODE_CUSTOM.equals(mode)
                    && VeilMcpRelayClient.parseCustomProxy(pUrl) == null) {
                    AcidFeedback.warn(ctx, "请填写有效的自定义代理地址 (如 http://127.0.0.1:7890)");
                    revertRelaySwitch();
                    return;
                }

                AcidTheme.hideKeyboard(McpSheet.this);
                if (mListener != null) {
                    mListener.onStartMcpRelay(url, tok, mode, pUrl);
                }
            }
        };

        mRelaySwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (mUpdatingRelaySwitch) return;
                AcidWidgets.styleSwitch(mRelaySwitch, dark, isChecked);
                if (isChecked) {
                    triggerConnect.run();
                } else if (mListener != null) {
                    mListener.onStopMcpRelay();
                }
            }
        });

        TextView btnSaveAndConnect = AcidWidgets.primaryButton(
            ctx, dark, "保存并连接", accentColor,
            new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    triggerConnect.run();
                }
            }
        );
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        btnLp.topMargin = AcidTheme.dp(ctx, 2);
        card.addView(btnSaveAndConnect, btnLp);

        if (mRelayClient != null) {
            updateRelayStatus(mRelayClient.getStatusSnapshot());
        } else {
            updateRelayStatus(new VeilMcpRelayClient.StatusSnapshot(
                VeilMcpRelayClient.Status.STOPPED, "", "", 0L, 0L
            ));
        }

        return card;
    }

    private void revertRelaySwitch() {
        if (mRelaySwitch == null) return;
        mUpdatingRelaySwitch = true;
        mRelaySwitch.setChecked(false);
        AcidWidgets.styleSwitch(mRelaySwitch, mIsDarkMode, false);
        mUpdatingRelaySwitch = false;
    }

    public void updateRelayStatus(VeilMcpRelayClient.StatusSnapshot snapshot) {
        if (mRelayStatusDot == null || mRelayStatusText == null || snapshot == null) return;
        final boolean dark = mIsDarkMode;
        final int dotColor;
        final String label;

        switch (snapshot.status) {
            case CONNECTED:
                dotColor = AcidTheme.COLOR_GREEN;
                String via = !TextUtils.isEmpty(snapshot.viaProxyLabel)
                    ? (" (" + AcidLocale.tr("经 ") + AcidLocale.tr(snapshot.viaProxyLabel) + ")")
                    : "";
                String reqs = snapshot.handledRequests > 0
                    ? (" · " + snapshot.handledRequests + AcidLocale.tr(" 次请求"))
                    : "";
                label = AcidLocale.tr("已连接") + via + reqs;
                break;
            case CONNECTING:
                dotColor = AcidTheme.COLOR_AMBER;
                label = AcidLocale.tr("连接中...");
                break;
            case RECONNECTING:
                dotColor = AcidTheme.COLOR_AMBER;
                label = TextUtils.isEmpty(snapshot.lastError)
                    ? AcidLocale.tr("重连中...")
                    : (AcidLocale.tr("重连中: ") + snapshot.lastError);
                break;
            case ERROR:
                dotColor = AcidTheme.COLOR_RED;
                label = TextUtils.isEmpty(snapshot.lastError)
                    ? AcidLocale.tr("连接错误")
                    : snapshot.lastError;
                break;
            case STOPPED:
            default:
                dotColor = AcidTheme.muted(dark);
                label = AcidLocale.tr("未开启");
                break;
        }

        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(dotColor);
        mRelayStatusDot.setBackground(dotBg);
        mRelayStatusText.setText(label);
        mRelayStatusText.setTextColor(
            snapshot.status == VeilMcpRelayClient.Status.STOPPED
                ? AcidTheme.muted(dark)
                : dotColor
        );

        if (mRelaySwitch != null) {
            boolean shouldBeChecked = mRelayClient != null && mRelayClient.isStarted();
            if (mRelaySwitch.isChecked() != shouldBeChecked) {
                mUpdatingRelaySwitch = true;
                mRelaySwitch.setChecked(shouldBeChecked);
                AcidWidgets.styleSwitch(mRelaySwitch, dark, shouldBeChecked);
                mUpdatingRelaySwitch = false;
            }
        }
    }

    private static TextView buildFieldLabel(Context ctx, boolean dark, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(AcidLocale.tr(text));
        tv.setTextColor(AcidTheme.muted(dark));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_FIELD_LABEL);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = AcidTheme.dp(ctx, 4);
        tv.setLayoutParams(lp);
        return tv;
    }

    private static void styleRelayEditText(EditText et, Context ctx, boolean dark, String hint) {
        et.setSingleLine(true);
        et.setHint(AcidLocale.tr(hint));
        et.setHintTextColor(AcidTheme.muted(dark));
        et.setTextColor(AcidTheme.text(dark));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        et.setPadding(
            AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8)
        );
        et.setBackground(AcidTheme.pillBg(
            ctx, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL
        ));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = AcidTheme.dp(ctx, 8);
        et.setLayoutParams(lp);
    }

    private static void applyTokenInputVisibility(EditText et, boolean visible) {
        int pos = et.getText() != null ? et.getText().length() : 0;
        et.setInputType(
            InputType.TYPE_CLASS_TEXT
                | (visible
                    ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    : InputType.TYPE_TEXT_VARIATION_PASSWORD)
        );
        et.setTypeface(Typeface.DEFAULT);
        if (pos > 0 && pos <= et.getText().length()) {
            et.setSelection(pos);
        }
    }

    private abstract static class SimpleTextWatcher implements TextWatcher {
        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
        @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
        @Override public void afterTextChanged(Editable s) {
            onChanged(s != null ? s.toString() : "");
        }
        abstract void onChanged(String text);
    }

    private void showTokenDetailDialog(final Context ctx, final String token) {
        new AcidDialog(ctx, mIsDarkMode)
            .setTitle("Access Token")
            .setRawMessage(token)
            .setPositiveButton("复制 Token", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    copyToClipboard(ctx, token, "Token");
                    return true;
                }
            })
            .setNegativeButton("关闭", null)
            .show();
    }

    private static void copyToClipboard(Context context, String content, String label) {
        AcidIo.copyToClipboard(context, "mcp_" + label, content, "已复制" + label + "到剪贴板");
    }
}
