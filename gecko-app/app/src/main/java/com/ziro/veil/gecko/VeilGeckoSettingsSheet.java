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
                String[] langs = new String[] { "简体中文", "English" };
                int langIdx = mDataStore.getLanguageIndex();
                String langSub = (langIdx >= 0 && langIdx < langs.length) ? langs[langIdx] : langs[0];

                container.addView(AcidWidgets.groupCard(
                    ctx, dark,
                    AcidWidgets.switchRow(
                        ctx, dark, AcidIcons.ICON_MOON, accent,
                        "深色模式", "暗色护眼界面与主页自适应主题",
                        mDataStore.isDarkMode(),
                        new AcidWidgets.OnToggleListener() {
                            @Override
                            public void onToggle(boolean isChecked) {
                                mDataStore.setDarkMode(isChecked);
                                applyTheme(isChecked);
                                if (mHost != null) mHost.onThemeOrLanguageChanged();
                                refreshActivePage();
                            }
                        }
                    ),
                    new AcidWidgets.ListRow()
                        .title("界面语言")
                        .subtitle(langSub)
                        .leadingIcon(AcidIcons.ICON_GLOBE, AcidTheme.COLOR_BLUE)
                        .onClick(new OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                AcidDialogs.chooseSingle(
                                    ctx, dark, "界面语言",
                                    new String[] { "简体中文", "English" },
                                    mDataStore.getLanguageIndex(),
                                    new AcidDialogs.SingleChoiceCallback() {
                                        @Override
                                        public void onSelected(int which) {
                                            mDataStore.setLanguageIndex(which);
                                            AcidLocale.applyLanguageIndex(ctx, which);
                                            if (mHost != null) mHost.onThemeOrLanguageChanged();
                                            refreshActivePage();
                                        }
                                    }
                                );
                            }
                        })
                        .build(ctx, dark),
                    AcidWidgets.switchRow(
                        ctx, dark, AcidIcons.ICON_CONTAINER, AcidTheme.COLOR_GREEN,
                        "显示容器快速切换条", "工具栏上方 29dp 智能同站过滤容器切换条",
                        mDataStore.isShowAccountStrip(),
                        new AcidWidgets.OnToggleListener() {
                            @Override
                            public void onToggle(boolean isChecked) {
                                mDataStore.setShowAccountStrip(isChecked);
                                if (mHost != null) mHost.onContainerStripVisibilityChanged(isChecked);
                            }
                        }
                    ),
                    AcidWidgets.switchRow(
                        ctx, dark, AcidIcons.ICON_TABS, AcidTheme.COLOR_PURPLE,
                        "启动时恢复标签页", "保留上次浏览的所有容器标签页会话",
                        mDataStore.isRestoreTabsOnStartup(),
                        new AcidWidgets.OnToggleListener() {
                            @Override
                            public void onToggle(boolean isChecked) {
                                mDataStore.setRestoreTabsOnStartup(isChecked);
                            }
                        }
                    )
                ));

                // 2. 搜索与主页
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "搜索与主页"));
                final String[] engineNames = new String[] {
                    "Bing", "Google", "Baidu", "DuckDuckGo", "Yandex", "自定义引擎"
                };
                int engIdx = mDataStore.getSearchEngineIndex();
                String engName = (engIdx >= 0 && engIdx < engineNames.length) ? engineNames[engIdx] : "Bing";

                final String[] homeNames = new String[] {
                    "Veil 导航主页", "空白页 (about:blank)", "自定义网址"
                };
                int homeType = mDataStore.getHomeType();
                String homeDesc = (homeType >= 0 && homeType < homeNames.length) ? homeNames[homeType] : homeNames[0];

                container.addView(AcidWidgets.groupCard(
                    ctx, dark,
                    new AcidWidgets.ListRow()
                        .title("默认搜索引擎")
                        .subtitle(engName)
                        .leadingIcon(AcidIcons.ICON_SEARCH, AcidTheme.COLOR_BLUE)
                        .onClick(new OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                AcidDialogs.chooseSingle(
                                    ctx, dark, "选择搜索引擎",
                                    engineNames, mDataStore.getSearchEngineIndex(),
                                    new AcidDialogs.SingleChoiceCallback() {
                                        @Override
                                        public void onSelected(int which) {
                                            mDataStore.setSearchEngineIndex(which);
                                            if (which == BrowserDataStore.SEARCH_CUSTOM) {
                                                AcidDialogs.inputSingleLine(
                                                    ctx, dark, "自定义搜索引擎",
                                                    "支持 %s 占位符，例如 https://www.google.com/search?q=%s",
                                                    mDataStore.getCustomSearchEngineUrl(), "https://...",
                                                    0, "保存", "请输入搜索 URL 模板",
                                                    new AcidDialogs.InputSubmitListener() {
                                                        @Override
                                                        public boolean onSubmit(String text) {
                                                            mDataStore.setCustomSearchEngineUrl(text);
                                                            refreshActivePage();
                                                            return true;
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
                        .build(ctx, dark),
                    new AcidWidgets.ListRow()
                        .title("主页设置")
                        .subtitle(homeDesc)
                        .leadingIcon(AcidIcons.ICON_HOME, accent)
                        .onClick(new OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                AcidDialogs.chooseSingle(
                                    ctx, dark, "主页类型",
                                    homeNames, mDataStore.getHomeType(),
                                    new AcidDialogs.SingleChoiceCallback() {
                                        @Override
                                        public void onSelected(int which) {
                                            mDataStore.setHomeType(which);
                                            if (which == BrowserDataStore.HOME_CUSTOM) {
                                                AcidDialogs.inputSingleLine(
                                                    ctx, dark, "自定义主页网址",
                                                    "请输入完整网址", mDataStore.getCustomHomeUrl(),
                                                    "https://...", 0, "保存", "请输入主页地址",
                                                    new AcidDialogs.InputSubmitListener() {
                                                        @Override
                                                        public boolean onSubmit(String text) {
                                                            mDataStore.setCustomHomeUrl(text);
                                                            refreshActivePage();
                                                            return true;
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
                        .build(ctx, dark)
                ));

                // 3. 隐私与内核
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "隐私与 GeckoView 内核"));
                container.addView(AcidWidgets.groupCard(
                    ctx, dark,
                    AcidWidgets.switchRow(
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
                    ),
                    AcidWidgets.switchRow(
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
                    ),
                    AcidWidgets.switchRow(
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
                    ),
                    AcidWidgets.switchRow(
                        ctx, dark, AcidIcons.ICON_TRASH, AcidTheme.COLOR_RED,
                        "退出时清理历史与缓存", "关闭应用时自动清除浏览历史记录",
                        mDataStore.isClearOnExit(),
                        new AcidWidgets.OnToggleListener() {
                            @Override
                            public void onToggle(boolean isChecked) {
                                mDataStore.setClearOnExit(isChecked);
                            }
                        }
                    )
                ));

                // 4. 关于与更新
                container.addView(AcidWidgets.sectionHeader(ctx, dark, "关于 Veil"));
                container.addView(AcidWidgets.groupCard(
                    ctx, dark,
                    new AcidWidgets.ListRow()
                        .title("检查应用更新")
                        .subtitle("当前版本 v" + BuildInfo.VERSION_NAME + " (GeckoView 161)")
                        .leadingIcon(AcidIcons.ICON_DOWNLOAD, accent)
                        .onClick(new OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                AcidFeedback.info(ctx, AcidLocale.tr("正在检查更新..."));
                                AppUpdateChecker.checkAsync(ctx, new AppUpdateChecker.Callback() {
                                    @Override
                                    public void onResult(AppUpdateChecker.UpdateInfo info) {
                                        if (info != null && info.hasUpdate) {
                                            AcidDialogs.confirm(
                                                ctx, dark,
                                                "发现新版本 v" + info.remoteVersionName,
                                                info.changelog != null && !info.changelog.isEmpty()
                                                    ? info.changelog
                                                    : ("最新版本: v" + info.remoteVersionName),
                                                "前往下载",
                                                new Runnable() {
                                                    @Override
                                                    public void run() {
                                                        dismiss();
                                                        if (mHost != null) {
                                                            mHost.onOpenUrl(
                                                                info.downloadUrl != null && !info.downloadUrl.isEmpty()
                                                                    ? info.downloadUrl
                                                                    : AppUpdateChecker.GITHUB_RELEASES_PAGE_URL
                                                            );
                                                        }
                                                    }
                                                }
                                            );
                                        } else {
                                            AcidFeedback.info(ctx, AcidLocale.tr("当前已是最新版本"));
                                        }
                                    }
                                    @Override
                                    public void onError(String message) {
                                        AcidFeedback.error(ctx, message);
                                    }
                                });
                            }
                        })
                        .build(ctx, dark),
                    new AcidWidgets.ListRow()
                        .title("关于 Veil 浏览器")
                        .subtitle("版本说明、开源许可与致谢")
                        .leadingIcon(AcidIcons.ICON_INFO, AcidTheme.COLOR_PURPLE)
                        .onClick(new OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                AboutSheet sheet = new AboutSheet(ctx, new AboutSheet.OnAboutActionListener() {
                                    @Override
                                    public void onNavigateToUrl(String url) {
                                        dismiss();
                                        if (mHost != null) mHost.onOpenUrl(url);
                                    }
                                    @Override
                                    public void onStartApkDownload(String url, String fileName) {
                                        VeilGeckoDownloadsSheet.enqueueDownload(ctx, mDataStore, url, null, null, null, fileName);
                                        AcidFeedback.info(ctx, AcidLocale.tr("开始下载: ") + fileName);
                                    }
                                });
                                sheet.applyTheme(dark);
                                sheet.show();
                            }
                        })
                        .build(ctx, dark)
                ));
            }
        });
    }
}
