package com.acid.browser;

import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * Veil Stealth & Anti-Detect Console Sheet built on {@link AcidBottomSheetView} and {@link AcidWidgets}.
 *
 * <p>Provides:
 * <ul>
 *   <li>Live Stealth Summary Hero Card (Preset, Device Model, Timezone/Locale, Seed, Leak Guard)</li>
 *   <li>3x3 Region &amp; Locale Preset Pills ({@code native | auto | cn-zh | us-en | us-west | uk-en | jp-ja | ca-en | au-en})</li>
 *   <li>3-Mode WebRTC Leak Guard Selector ({@code sanitize | block | off})</li>
 *   <li>One-tap Deterministic Fingerprint Rotation &amp; Live Detection Page Launchers</li>
 * </ul>
 */
public class VeilFingerprintSheet extends AcidBottomSheetView {

    public static final String TEST_URL_BROWSERLEAKS_WEBRTC = "https://browserleaks.com/webrtc";
    public static final String TEST_URL_PIXELSCAN = "https://pixelscan.net";

    public interface OnStealthStateChangeListener {
        void onStealthStateChanged(VeilContainerEnv.Profile profile);
    }

    private final BrowserController mController;
    private final OnStealthStateChangeListener mStateListener;

    public VeilFingerprintSheet(
        Context context,
        BrowserController controller,
        OnStealthStateChangeListener listener
    ) {
        super(context);
        mController = controller;
        mStateListener = listener;
        setRootPage(buildPage());
    }

    @Override
    protected void onResetToRootPage() {
        setRootPage(buildPage());
    }

    @Override
    public void show() {
        if (getPageDepth() == 0) {
            setRootPage(buildPage());
        } else {
            refreshActivePage();
        }
        super.show();
    }

    public void renderContent() {
        setRootPage(buildPage());
    }

    private SheetPage buildPage() {
        return new SheetPage("隐身防指纹控制台", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                if (mController == null) return;
                final Context ctx = getContext();
                final boolean dark = mIsDarkMode;
                final int textColor = AcidTheme.text(dark);
                final int mutedColor = AcidTheme.muted(dark);
                final int accentColor = AcidTheme.accent(dark);

                final VeilContainerManager.Container activeContainer = mController.getActiveContainer();
                final VeilContainerEnv.Profile env = mController.getContainerEnv();
                final boolean isolated = env.isIsolated();
                final boolean effectiveDesktop = mController.isDesktopMode() || env.desktop;
                final VeilContainerEnv.DeviceSpec dev = VeilContainerEnv.resolveEffectiveDevice(env, effectiveDesktop);

                // 1. Stealth Summary Hero Card
                LinearLayout heroCard = AcidWidgets.heroCard(
                    ctx, dark,
                    isolated ? accentColor : AcidTheme.border(dark)
                );

                LinearLayout topRow = new LinearLayout(ctx);
                topRow.setOrientation(LinearLayout.HORIZONTAL);
                topRow.setGravity(Gravity.CENTER_VERTICAL);

                AcidIcons.SvgIconView shieldIcon = new AcidIcons.SvgIconView(
                    ctx, AcidIcons.ICON_STEALTH, isolated ? accentColor : mutedColor, 26
                );
                topRow.addView(shieldIcon);

                LinearLayout titleCol = new LinearLayout(ctx);
                titleCol.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                );
                tLp.leftMargin = AcidTheme.dp(ctx, 10);
                tLp.rightMargin = AcidTheme.dp(ctx, 8);

                TextView tvStatus = new TextView(ctx);
                tvStatus.setText(AcidLocale.tr(isolated ? "防指纹隐身已激活" : "原机直出模式（未隔离）"));
                tvStatus.setTextColor(textColor);
                tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_HERO);
                tvStatus.setTypeface(Typeface.DEFAULT_BOLD);
                titleCol.addView(tvStatus);

                TextView tvSub = new TextView(ctx);
                String leakDesc = isolated
                    ? "已剥离 X-Requested-With · 隐身桥接已隔离"
                    : "已剥离 X-Requested-With · 标准模式";
                tvSub.setText(AcidLocale.tr(leakDesc));
                tvSub.setTextColor(mutedColor);
                tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                tvSub.setPadding(0, AcidTheme.dp(ctx, 2), 0, 0);
                titleCol.addView(tvSub);

                topRow.addView(titleCol, tLp);
                topRow.addView(AcidWidgets.statusTag(
                    ctx,
                    dark,
                    isolated ? env.preset.toUpperCase(java.util.Locale.ROOT) : "NATIVE",
                    isolated ? accentColor : mutedColor
                ));
                heroCard.addView(topRow);

                // Summary key-value rows
                LinearLayout metaBox = new LinearLayout(ctx);
                metaBox.setOrientation(LinearLayout.VERTICAL);
                metaBox.setPadding(0, AcidTheme.dp(ctx, 10), 0, 0);

                String devName;
                if (!isolated) {
                    devName = AcidLocale.tr("原生 Firefox");
                } else if (dev == null) {
                    devName = "Pixel 8";
                } else if (!dev.mobile) {
                    devName = (VeilContainerEnv.MAC_FIREFOX.id.equals(dev.id) || "mac-chrome".equalsIgnoreCase(dev.id))
                        ? "macOS Firefox (1440×900)"
                        : "Windows Firefox (1920×1080)";
                } else {
                    devName = dev.model + " (" + dev.screenW + "×" + dev.screenH + ")";
                }

                String tzLabel = env.timezone.isEmpty() ? AcidLocale.tr("跟随系统") : env.timezone;
                String locLabel = env.locale.isEmpty() ? AcidLocale.tr("跟随系统") : env.locale;
                String seedLabel = isolated ? ("#" + (env.seed32() & 0x7fffffffL)) : "—";
                String containerLabel = activeContainer != null
                    ? (AcidLocale.tr(activeContainer.label) + " (" + activeContainer.id + ")")
                    : AcidLocale.tr("默认容器");
                String proxyLabel = (activeContainer != null && activeContainer.hasProxy())
                    ? activeContainer.maskedProxyDisplay()
                    : AcidLocale.tr("直连");

                addSummaryLine(ctx, dark, metaBox, AcidLocale.tr("所属容器"), containerLabel);
                addSummaryLine(ctx, dark, metaBox, AcidLocale.tr("上游代理"), proxyLabel);
                addSummaryLine(ctx, dark, metaBox, AcidLocale.tr("环境预设"), AcidLocale.tr(VeilContainerEnv.presetDisplayLabel(env.preset)));
                addSummaryLine(ctx, dark, metaBox, AcidLocale.tr("设备模型"), devName);
                addSummaryLine(ctx, dark, metaBox, AcidLocale.tr("时区 / 语言"), tzLabel + " · " + locLabel);
                addSummaryLine(ctx, dark, metaBox, AcidLocale.tr("指纹种子"), seedLabel);
                heroCard.addView(metaBox);

                container.addView(heroCard);

                // 2. Region & Locale Presets Grid (3x3 pills)
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "区域与语言预设"));
                LinearLayout presetsCard = AcidWidgets.contentCard(ctx, dark);

                List<VeilContainerEnv.PresetDef> presets = VeilContainerEnv.allPresets();
                final int cols = 3;
                for (int i = 0; i < presets.size(); i += cols) {
                    LinearLayout row = new LinearLayout(ctx);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    if (i > 0) {
                        row.setPadding(0, AcidTheme.dp(ctx, 6), 0, 0);
                    }
                    for (int c = 0; c < cols; c++) {
                        int idx = i + c;
                        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                        );
                        if (c > 0) pLp.leftMargin = AcidTheme.dp(ctx, 6);
                        if (idx < presets.size()) {
                            final VeilContainerEnv.PresetDef def = presets.get(idx);
                            final boolean active = def.id.equals(env.preset);
                            TextView pill = buildPresetPill(ctx, dark, def.shortLabel, active, accentColor, new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    if (def.id.equals(mController.getContainerEnv().preset)) return;
                                    mController.switchVeilPreset(def.id, true);
                                    VeilContainerEnv.Profile updated = mController.getContainerEnv();
                                    notifyChanged(updated);
                                    AcidFeedback.info(ctx, AcidLocale.tr(def.shortLabel));
                                    refreshActivePage();
                                }
                            });
                            row.addView(pill, pLp);
                        } else {
                            row.addView(new View(ctx), pLp);
                        }
                    }
                    presetsCard.addView(row);
                }
                container.addView(presetsCard);

                // 3. WebRTC Leak Protection Toggle
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "WebRTC 泄漏防护"));
                LinearLayout rtcCard = AcidWidgets.contentCard(ctx, dark);

                final String[] rtcLabels = new String[]{"仅中继 (防泄漏)", "彻底禁用", "原机直连"};
                final String[] rtcModes = new String[]{
                    VeilContainerEnv.WEBRTC_SANITIZE,
                    VeilContainerEnv.WEBRTC_BLOCK,
                    VeilContainerEnv.WEBRTC_OFF
                };
                int rtcIndex = 2;
                if (VeilContainerEnv.WEBRTC_SANITIZE.equals(env.webrtcMode)) {
                    rtcIndex = 0;
                } else if (VeilContainerEnv.WEBRTC_BLOCK.equals(env.webrtcMode)) {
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
                            if (index < 0 || index >= rtcModes.length) return;
                            String targetMode = rtcModes[index];
                            VeilContainerEnv.Profile cur = mController.getContainerEnv();
                            if (!cur.isIsolated()) {
                                if (VeilContainerEnv.WEBRTC_OFF.equals(targetMode)) return;
                                VeilContainerEnv.Profile auto = VeilContainerEnv.createAuto().withWebrtcMode(targetMode);
                                mController.setContainerEnv(auto, true);
                            } else {
                                if (targetMode.equals(cur.webrtcMode)) return;
                                mController.setVeilWebrtcMode(targetMode, true);
                            }
                            VeilContainerEnv.Profile updated = mController.getContainerEnv();
                            notifyChanged(updated);
                            AcidFeedback.info(ctx, rtcLabels[index]);
                            refreshActivePage();
                        }
                    }
                ));

                TextView btnRandomize = AcidWidgets.primaryButton(
                    ctx,
                    dark,
                    "一键轮换新指纹",
                    accentColor,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            mController.randomizeVeilFingerprint(true);
                            VeilContainerEnv.Profile updated = mController.getContainerEnv();
                            notifyChanged(updated);
                            VeilContainerEnv.DeviceSpec nextDev = VeilContainerEnv.resolveEffectiveDevice(
                                updated, mController.isDesktopMode() || updated.desktop
                            );
                            String label = nextDev != null ? nextDev.model : updated.device;
                            AcidFeedback.ok(ctx, label + " (#" + (updated.seed32() & 0x7fffffffL) + ")");
                            refreshActivePage();
                        }
                    }
                );
                LinearLayout.LayoutParams randLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                randLp.topMargin = AcidTheme.dp(ctx, 10);
                rtcCard.addView(btnRandomize, randLp);

                TextView tvSeedHint = AcidWidgets.descriptionText(
                    ctx, dark, "Canvas / WebGL / Audio 已绑定确定性噪点，同种子结果稳定一致。"
                );
                tvSeedHint.setPadding(0, AcidTheme.dp(ctx, 8), 0, 0);
                rtcCard.addView(tvSeedHint);

                container.addView(rtcCard);

                // 4. Fingerprint Verification Test-Site Launchers
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "检测页验证"));
                LinearLayout verifyCard = AcidWidgets.contentCard(ctx, dark);

                TextView btnBrowserLeaks = AcidWidgets.secondaryButton(
                    ctx,
                    dark,
                    "BrowserLeaks WebRTC 检测",
                    textColor,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            dismiss();
                            mController.loadUrl(TEST_URL_BROWSERLEAKS_WEBRTC);
                        }
                    }
                );
                verifyCard.addView(btnBrowserLeaks, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ));

                TextView btnPixelScan = AcidWidgets.secondaryButton(
                    ctx,
                    dark,
                    "PixelScan 全项指纹检测",
                    textColor,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            dismiss();
                            mController.loadUrl(TEST_URL_PIXELSCAN);
                        }
                    }
                );
                LinearLayout.LayoutParams psLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                psLp.topMargin = AcidTheme.dp(ctx, 8);
                verifyCard.addView(btnPixelScan, psLp);

                container.addView(verifyCard);
            }
        });
    }

    private void notifyChanged(VeilContainerEnv.Profile profile) {
        if (mStateListener != null) {
            mStateListener.onStealthStateChanged(profile);
        }
    }

    private static void addSummaryLine(
        Context ctx,
        boolean dark,
        LinearLayout parent,
        String label,
        String value
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, AcidTheme.dp(ctx, 3), 0, AcidTheme.dp(ctx, 3));

        TextView tvK = new TextView(ctx);
        tvK.setText(label);
        tvK.setTextColor(AcidTheme.muted(dark));
        tvK.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        row.addView(tvK, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.38f));

        TextView tvV = new TextView(ctx);
        tvV.setText(value);
        tvV.setTextColor(AcidTheme.text(dark));
        tvV.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvV.setTypeface(Typeface.DEFAULT_BOLD);
        tvV.setGravity(Gravity.END);
        tvV.setSingleLine(true);
        tvV.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(tvV, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.62f));

        parent.addView(row);
    }

    private static TextView buildPresetPill(
        Context ctx,
        boolean dark,
        String text,
        boolean active,
        int accentColor,
        View.OnClickListener onClick
    ) {
        TextView tv = new TextView(ctx);
        tv.setText(AcidLocale.tr(text));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER);
        int padH = AcidTheme.dp(ctx, 6);
        int padV = AcidTheme.dp(ctx, 8);
        tv.setPadding(padH, padV, padH, padV);

        int fill = active ? AcidTheme.softTint(accentColor, dark ? 36 : 24) : AcidTheme.formInputBg(dark);
        int stroke = active ? accentColor : AcidTheme.border(dark);
        tv.setTextColor(active ? accentColor : AcidTheme.text(dark));
        tv.setBackground(AcidTheme.interactiveBg(
            ctx, fill, AcidTheme.rowPressed(dark), stroke, AcidTheme.RADIUS_CONTROL
        ));
        tv.setClickable(true);
        tv.setFocusable(true);
        if (onClick != null) {
            tv.setOnClickListener(onClick);
        }
        return tv;
    }
}
