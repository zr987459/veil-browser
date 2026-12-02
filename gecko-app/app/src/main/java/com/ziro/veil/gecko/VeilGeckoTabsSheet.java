package com.ziro.veil.gecko;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.acid.browser.AcidBottomSheetView;
import com.acid.browser.AcidDialogs;
import com.acid.browser.AcidIcons;
import com.acid.browser.AcidLocale;
import com.acid.browser.AcidTheme;
import com.acid.browser.AcidWidgets;

import java.util.List;

/**
 * Veil-styled Multi-Tab Card Drawer built on {@link AcidBottomSheetView}.
 */
public class VeilGeckoTabsSheet extends AcidBottomSheetView {

    public interface Host {
        List<VeilGeckoTab> getTabs();
        VeilGeckoTab getActiveTab();
        VeilGeckoContainer getContainer(String containerId);
        boolean isHomeUrl(String url);
        void onSelectTab(VeilGeckoTab tab);
        void onCloseTab(VeilGeckoTab tab);
        void onCloseAllTabs();
        void onNewTab();
    }

    private final Host mHost;

    public VeilGeckoTabsSheet(Context context, Host host) {
        super(context);
        mHost = host;
        setRootPage(buildPage());
    }

    @Override
    protected void onResetToRootPage() {
        setRootPage(buildPage());
    }

    @Override
    public void show() {
        setRootPage(buildPage());
        super.show();
    }

    private SheetPage buildPage() {
        return new SheetPage("标签页管理", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                if (mHost == null) return;
                final Context ctx = getContext();
                final boolean dark = mIsDarkMode;
                final int accent = AcidTheme.accent(dark);
                final List<VeilGeckoTab> tabs = mHost.getTabs();
                final VeilGeckoTab active = mHost.getActiveTab();

                // Pinned Action Row
                LinearLayout topRow = new LinearLayout(ctx);
                topRow.setOrientation(LinearLayout.HORIZONTAL);
                topRow.setGravity(Gravity.CENTER_VERTICAL);

                TextView tvCount = new TextView(ctx);
                tvCount.setText(AcidLocale.tr("共 ") + tabs.size() + AcidLocale.tr(" 个标签页"));
                tvCount.setTextColor(AcidTheme.muted(dark));
                tvCount.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                topRow.addView(tvCount, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ));

                if (tabs.size() > 1) {
                    TextView clearBtn = new TextView(ctx);
                    clearBtn.setText(AcidLocale.tr("全部关闭"));
                    clearBtn.setTextColor(AcidTheme.COLOR_RED);
                    clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                    clearBtn.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 5), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 5));
                    clearBtn.setOnClickListener(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            AcidDialogs.confirmDanger(
                                ctx, dark, "关闭全部标签页",
                                "确定关闭全部 " + tabs.size() + " 个标签页并回到主页吗？",
                                "全部关闭",
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        dismiss();
                                        mHost.onCloseAllTabs();
                                    }
                                }
                            );
                        }
                    });
                    topRow.addView(clearBtn);
                }

                TextView newTabBtn = new TextView(ctx);
                newTabBtn.setText("+ " + AcidLocale.tr("新建标签"));
                newTabBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                newTabBtn.setTypeface(Typeface.DEFAULT_BOLD);
                newTabBtn.setTextColor(AcidTheme.onColor(accent));
                newTabBtn.setBackground(AcidTheme.interactiveBg(
                    ctx, accent, AcidTheme.adjustPressFill(accent, dark), 0, AcidTheme.RADIUS_PILL
                ));
                newTabBtn.setPadding(AcidTheme.dp(ctx, 12), AcidTheme.dp(ctx, 6), AcidTheme.dp(ctx, 12), AcidTheme.dp(ctx, 6));
                newTabBtn.setOnClickListener(new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dismiss();
                        mHost.onNewTab();
                    }
                });
                LinearLayout.LayoutParams ntLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                ntLp.leftMargin = AcidTheme.dp(ctx, 6);
                topRow.addView(newTabBtn, ntLp);
                pinned.addView(topRow);

                // Tab Cards
                for (int i = 0; i < tabs.size(); i++) {
                    final VeilGeckoTab tab = tabs.get(i);
                    VeilGeckoContainer c = mHost.getContainer(tab.containerId);
                    int cColor = c != null ? c.color : accent;
                    String cName = c != null ? c.name : "默认";
                    boolean isCurrent = (tab == active);

                    LinearLayout card = new LinearLayout(ctx);
                    card.setOrientation(LinearLayout.HORIZONTAL);
                    card.setGravity(Gravity.CENTER_VERTICAL);
                    card.setPadding(AcidTheme.dp(ctx, 12), AcidTheme.dp(ctx, 11), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 11));
                    card.setBackground(AcidTheme.interactiveBg(
                        ctx,
                        isCurrent ? AcidTheme.softTint(cColor, dark ? 38 : 20) : AcidTheme.menuItemBg(dark),
                        AcidTheme.rowPressed(dark),
                        isCurrent ? cColor : AcidTheme.border(dark),
                        AcidTheme.RADIUS_CARD
                    ));

                    // Container color badge
                    LinearLayout badge = new LinearLayout(ctx);
                    badge.setOrientation(LinearLayout.HORIZONTAL);
                    badge.setGravity(Gravity.CENTER_VERTICAL);
                    badge.setPadding(AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 4), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 4));
                    badge.setBackground(AcidTheme.pillBg(
                        ctx, AcidTheme.softTint(cColor, dark ? 44 : 26), cColor, AcidTheme.RADIUS_PILL
                    ));
                    View dot = new View(ctx);
                    GradientDrawable dBg = new GradientDrawable();
                    dBg.setShape(GradientDrawable.OVAL);
                    dBg.setColor(cColor);
                    dot.setBackground(dBg);
                    LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(AcidTheme.dp(ctx, 7), AcidTheme.dp(ctx, 7));
                    dLp.rightMargin = AcidTheme.dp(ctx, 4);
                    badge.addView(dot, dLp);
                    TextView tvBadge = new TextView(ctx);
                    tvBadge.setText(cName);
                    tvBadge.setTextColor(cColor);
                    tvBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BADGE);
                    tvBadge.setTypeface(Typeface.DEFAULT_BOLD);
                    tvBadge.setMaxWidth(AcidTheme.dp(ctx, 68));
                    tvBadge.setSingleLine(true);
                    tvBadge.setEllipsize(TextUtils.TruncateAt.END);
                    badge.addView(tvBadge);

                    LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    bLp.rightMargin = AcidTheme.dp(ctx, 10);
                    card.addView(badge, bLp);

                    // Title & URL
                    LinearLayout info = new LinearLayout(ctx);
                    info.setOrientation(LinearLayout.VERTICAL);
                    TextView tTitle = new TextView(ctx);
                    String titleStr = !TextUtils.isEmpty(tab.title) ? tab.title : AcidLocale.tr("新标签页");
                    tTitle.setText(titleStr);
                    tTitle.setTextColor(AcidTheme.text(dark));
                    tTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
                    tTitle.setTypeface(isCurrent ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                    tTitle.setMaxLines(1);
                    tTitle.setEllipsize(TextUtils.TruncateAt.END);
                    info.addView(tTitle);

                    TextView tUrl = new TextView(ctx);
                    String sub = mHost.isHomeUrl(tab.url)
                        ? AcidLocale.tr("Veil 主页")
                        : (tab.url != null ? tab.url : "");
                    tUrl.setText(sub);
                    tUrl.setTextColor(AcidTheme.muted(dark));
                    tUrl.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                    tUrl.setMaxLines(1);
                    tUrl.setEllipsize(TextUtils.TruncateAt.END);
                    info.addView(tUrl);
                    card.addView(info, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ));

                    // Close button
                    AcidIcons.SvgIconView closeIv = new AcidIcons.SvgIconView(
                        ctx, AcidIcons.ICON_CLOSE, AcidTheme.muted(dark), 16
                    );
                    closeIv.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 8));
                    closeIv.setOnClickListener(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            mHost.onCloseTab(tab);
                            if (mHost.getTabs().isEmpty()) {
                                dismiss();
                            } else {
                                refreshActivePage();
                            }
                        }
                    });
                    card.addView(closeIv);

                    card.setOnClickListener(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            dismiss();
                            mHost.onSelectTab(tab);
                        }
                    });

                    LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    cLp.bottomMargin = AcidTheme.dp(ctx, 8);
                    container.addView(card, cLp);
                }
            }
        });
    }
}
