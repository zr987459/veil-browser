package com.ziro.veil.gecko;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;

import com.acid.browser.AboutSheet;
import com.acid.browser.AcidBottomSheetView;
import com.acid.browser.AcidDialogs;
import com.acid.browser.AcidFeedback;
import com.acid.browser.AcidIcons;
import com.acid.browser.AcidLocale;
import com.acid.browser.AcidSettings;
import com.acid.browser.AcidTheme;
import com.acid.browser.AcidWidgets;
import com.acid.browser.AppUpdateChecker;
import com.acid.browser.BrowserDataStore;
import com.acid.browser.BuildInfo;

/**
 * Veil-styled Browser Settings Sheet for GeckoView.
 */
public class VeilGeckoSettingsSheet extends AcidBottomSheetView {

    public interface Host {
        void onThemeOrLanguageChanged();
        void onContainerStripVisibilityChanged(boolean show);
        void onEngineSettingsChanged();
        void onOpenUrl(String url);
    }

    private final BrowserDataStore mDataStore;
    private final Host mHost;

    public VeilGeckoSettingsSheet(Context context, BrowserDataStore dataStore, Host host) {
        super(context);
        mDataStore = dataStore;
        mHost = host;
        setRootPage(buildRootPage());
    }

    @Override
    protected void onResetToRootPage() {
        setRootPage(buildRootPage());
    }

    @Override
    public void show() {
        setRootPage(buildRootPage());
        super.show();
    }

    private SheetPage buildRootPage() {
        return new SheetPage("浏览器设置", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                if (mDataStore == null) return;
                final Context ctx = getContext();
                final boolean dark = mIsDarkMode;
                final int accent = AcidTheme.accent(dark);

                // 1. 外观与界面
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "外观与交互"));
                LinearLayout uiCard = AcidWidgets.contentCard(ctx, dark);

                uiCard.addView(AcidWidgets.switchRow(
                    ctx, dark, AcidIcons.ICON_MOON, accent,
                    "深色模式", "暗色护眼界面与主页自适应主题",
                    mDataStore.isDarkMode(),
                    new AcidWidgets.OnToggleListener() {
                        @Override
                        public void onToggle(boolean isChecked) {
                            mDataStore.setDarkMode(isChecked);
                            setDarkMode(isChecked);
                            if (mHost != null) mHost.onThemeOrLanguageChanged();
                            refreshActivePage();
                        }
                    }
                ));
                uiCard.addView(AcidWidgets.divider(ctx, dark));

                String[] langs = new String[] { "简体中文", "English" };
                int langIdx = mDataStore.getLanguageIndex();
                String langSub = (langIdx >= 0 && langIdx < langs.length) ? langs[langIdx] : langs[0];
                uiCard.addView(new AcidWidgets.ListRow()
                    .title("界面语言")
                    .subtitle(langSub)
                    .icon(AcidIcons.ICON_GLOBE, AcidTheme.COLOR_BLUE)
                    .showChevron(true)
                    .onClick(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            AcidDialogs.singleChoice(
                                ctx, dark, "界面语言",
                                new String[] { "简体中文", "English" },
                                mDataStore.getLanguageIndex(),
                                new AcidDialogs.OnChoiceListener() {
                                    @Override
                                    public void onSelect(int which) {
                                        mDataStore.setLanguageIndex(which);
                                        AcidLocale.setEnglish(which == 1);
                                        if (mHost != null) mHost.onThemeOrLanguageChanged();
                                        refreshActivePage();
                                    }
                                }
                            );
                        }
                    })
                    .build(ctx, dark));
                uiCard.addView(AcidWidgets.divider(ctx, dark));

                uiCard.addView(AcidWidgets.switchRow(
                    ctx, dark, AcidIcons.ICON_CONTAINER, AcidTheme.COLOR_TEAL,
                    "显示容器快速切换条", "工具栏上方 29dp 智能同站过滤容器切换条",
                    mDataStore.isShowAccountStrip(),
                    new AcidWidgets.OnToggleListener() {
                        @Override
                        public void onToggle(boolean isChecked) {
                            mDataStore.setShowAccountStrip(isChecked);
                            if (mHost != null) mHost.onContainerStripVisibilityChanged(isChecked);
                        }
                    }
                ));
                uiCard.addView(AcidWidgets.divider(ctx, dark));

                uiCard.addView(AcidWidgets.switchRow(
                    ctx, dark, AcidIcons.ICON_TABS, AcidTheme.COLOR_PURPLE,
                    "启动时恢复标签页", "保留上次浏览的所有容器标签页会话",
                    mDataStore.isRestoreTabsOnStartup(),
                    new AcidWidgets.OnToggleListener() {
                        @Override
                        public void onToggle(boolean isChecked) {
                            mDataStore.setRestoreTabsOnStartup(isChecked);
                        }
                    }
                ));
                container.addView(uiCard);

                // 2. 搜索与主页
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "搜索与主页"));
                LinearLayout navCard = AcidWidgets.contentCard(ctx, dark);

                final String[] engineNames = new String[] {
                    "Bing", "Google", "Baidu", "DuckDuckGo", "Yandex", "自定义引擎"
                };
                int engIdx = mDataStore.getSearchEngineIndex();
                String engName = (engIdx >= 0 && engIdx < engineNames.length) ? engineNames[engIdx] : "Bing";
                navCard.addView(new AcidWidgets.ListRow()
                    .title("默认搜索引擎")
                    .subtitle(engName)
                    .icon(AcidIcons.ICON_SEARCH, AcidTheme.COLOR_BLUE)
                    .showChevron(true)
                    .onClick(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            AcidDialogs.singleChoice(
                                ctx, dark, "选择搜索引擎",
                                engineNames, mDataStore.getSearchEngineIndex(),
                                new AcidDialogs.OnChoiceListener() {
                                    @Override
                                    public void onSelect(int which) {
                                        mDataStore.setSearchEngineIndex(which);
                                        if (which == BrowserDataStore.SEARCH_CUSTOM) {
                                            AcidDialogs.promptInput(
                                                ctx, dark, "自定义搜索引擎",
                                                "支持 %s 占位符，例如 https://www.google.com/search?q=%s",
                                                "https://...", mDataStore.getCustomSearchEngineUrl(), "保存",
                                                new AcidDialogs.OnInputListener() {
                                                    @Override
                                                    public void onSubmit(String text) {
                                                        mDataStore.setCustomSearchEngineUrl(text);
                                                        refreshActivePage();
                                                    }
                                                }
                                            );
                                        } else {
                                            refreshActivePage();
                                        }
                                    }
                                }
                            );
                        }
                    })
                    .build(ctx, dark));
                navCard.addView(AcidWidgets.divider(ctx, dark));

                final String[] homeNames = new String[] {
                    "Veil 导航主页", "空白页 (about:blank)", "自定义网址"
                };
                int homeType = mDataStore.getHomeType();
                String homeDesc = (homeType >= 0 && homeType < homeNames.length) ? homeNames[homeType] : homeNames[0];
                navCard.addView(new AcidWidgets.ListRow()
                    .title("主页设置")
                    .subtitle(homeDesc)
                    .icon(AcidIcons.ICON_HOME, accent)
                    .showChevron(true)
                    .onClick(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            AcidDialogs.singleChoice(
                                ctx, dark, "主页类型",
                                homeNames, mDataStore.getHomeType(),
                                new AcidDialogs.OnChoiceListener() {
                                    @Override
                                    public void onSelect(int which) {
                                        mDataStore.setHomeType(which);
                                        if (which == BrowserDataStore.HOME_CUSTOM) {
                                            AcidDialogs.promptInput(
                                                ctx, dark, "自定义主页网址",
                                                "请输入完整网址", "https://...",
                                                mDataStore.getCustomHomeUrl(), "保存",
                                                new AcidDialogs.OnInputListener() {
                                                    @Override
                                                    public void onSubmit(String text) {
                                                        mDataStore.setCustomHomeUrl(text);
                                                        refreshActivePage();
                                                    }
                                                }
                                            );
                                        } else {
                                            refreshActivePage();
                                        }
                                    }
                                }
                            );
                        }
                    })
                    .build(ctx, dark));
                container.addView(navCard);

                // 3. 隐私与内核
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "隐私与 GeckoView 内核"));
                LinearLayout privCard = AcidWidgets.contentCard(ctx, dark);

                privCard.addView(AcidWidgets.switchRow(
                    ctx, dark, AcidIcons.ICON_SHIELD, AcidTheme.COLOR_GREEN,
                    "增强追踪保护与广告拦截", "GeckoView 原生追踪器拦截与反指纹",
                    mDataStore.isAdBlockEnabled(),
                    new AcidWidgets.OnToggleListener() {
                        @Override
                        public void onToggle(boolean isChecked) {
                            mDataStore.setAdBlockEnabled(isChecked);
                            if (mHost != null) mHost.onEngineSettingsChanged();
                        }
                    }
                ));
                privCard.addView(AcidWidgets.divider(ctx, dark));

                privCard.addView(AcidWidgets.switchRow(
                    ctx, dark, AcidIcons.ICON_PRIVACY, AcidTheme.COLOR_AMBER,
                    "Do Not Track (请勿追踪)", "向站点发送 DNT: 1 请求头",
                    mDataStore.isDoNotTrackEnabled(),
                    new AcidWidgets.OnToggleListener() {
                        @Override
                        public void onToggle(boolean isChecked) {
                            mDataStore.setDoNotTrackEnabled(isChecked);
                            if (mHost != null) mHost.onEngineSettingsChanged();
                        }
                    }
                ));
                privCard.addView(AcidWidgets.divider(ctx, dark));

                privCard.addView(AcidWidgets.switchRow(
                    ctx, dark, AcidIcons.ICON_DEVTOOLS, AcidTheme.COLOR_BLUE,
                    "远程调试 (USB DevTools)", "允许 Firefox Desktop about:debugging 连接调试",
                    mDataStore.isWebDebuggingEnabled(),
                    new AcidWidgets.OnToggleListener() {
                        @Override
                        public void onToggle(boolean isChecked) {
                            mDataStore.setWebDebuggingEnabled(isChecked);
                            if (mHost != null) mHost.onEngineSettingsChanged();
                        }
                    }
                ));
                privCard.addView(AcidWidgets.divider(ctx, dark));

                privCard.addView(AcidWidgets.switchRow(
                    ctx, dark, AcidIcons.ICON_TRASH, AcidTheme.COLOR_RED,
                    "退出时清理历史与缓存", "关闭应用时自动清除浏览历史记录",
                    mDataStore.isClearOnExit(),
                    new AcidWidgets.OnToggleListener() {
                        @Override
                        public void onToggle(boolean isChecked) {
                            mDataStore.setClearOnExit(isChecked);
                        }
                    }
                ));
                container.addView(privCard);

                // 4. 关于与更新
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "关于 Veil"));
                LinearLayout aboutCard = AcidWidgets.contentCard(ctx, dark);
                aboutCard.addView(new AcidWidgets.ListRow()
                    .title("检查应用更新")
                    .subtitle("当前版本 v" + BuildInfo.VERSION_NAME + " (GeckoView 161)")
                    .icon(AcidIcons.ICON_DOWNLOAD, accent)
                    .showChevron(true)
                    .onClick(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            AppUpdateChecker.check(ctx, dark, true);
                        }
                    })
                    .build(ctx, dark));
                aboutCard.addView(AcidWidgets.divider(ctx, dark));
                aboutCard.addView(new AcidWidgets.ListRow()
                    .title("关于 Veil 浏览器")
                    .subtitle("版本说明、开源许可与致谢")
                    .icon(AcidIcons.ICON_INFO, AcidTheme.COLOR_PURPLE)
                    .showChevron(true)
                    .onClick(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            AboutSheet sheet = new AboutSheet(ctx, new AboutSheet.Host() {
                                @Override
                                public void onOpenUrl(String url) {
                                    dismiss();
                                    if (mHost != null) mHost.onOpenUrl(url);
                                }
                            });
                            sheet.setDarkMode(dark);
                            sheet.show();
                        }
                    })
                    .build(ctx, dark));
                container.addView(aboutCard);
            }
        });
    }
}
