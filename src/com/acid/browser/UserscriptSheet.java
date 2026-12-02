package com.acid.browser;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Full-Power Userscript Management Sheet &amp; Installer Coordinator.
 *
 * <p>Features:
 * <ul>
 *   <li>Top action bar: New Script (template editor), URL Install, Script Markets (Greasy Fork / ScriptCat / OpenUserJS), Check All Updates;</li>
 *   <li>Per-script {@code allowInStealth} toggle chip so custom userscripts run cleanly in stealth containers while keeping default anti-hijack scripts isolated;</li>
 *   <li>Quick Edit / Run / Menu Command / Delete actions directly on script cards;</li>
 *   <li>Large monospace source editor and {@code .user.js} install confirmation preview dialog.</li>
 * </ul>
 */
public class UserscriptSheet extends AcidBottomSheetView {

    public interface OnScriptActionListener {
        void onRunScript(UserscriptMeta meta);
        void onScriptsChanged();
        void onQueryCommands(UserscriptManager.MenuCommandsCallback cb);
        void onRunCommand(UserscriptManager.MenuCommand cmd);
        void onOpenMarketUrl(String url);
    }

    private final UserscriptManager mManager;
    private final OnScriptActionListener mActionListener;

    public UserscriptSheet(
        Context context,
        UserscriptManager manager,
        OnScriptActionListener listener
    ) {
        super(context);
        mManager = manager;
        mActionListener = listener;
        setRootPage(buildScriptsListPage());
    }

    @Override
    protected void onResetToRootPage() {
        setRootPage(buildScriptsListPage());
    }

    @Override
    public void show() {
        if (getPageDepth() == 0) {
            setRootPage(buildScriptsListPage());
        } else {
            refreshActivePage();
        }
        super.show();
    }

    public void renderScripts() {
        setRootPage(buildScriptsListPage());
    }

    // =========================================================================
    // LEVEL 1: Installed Scripts List Page
    // =========================================================================

    private SheetPage buildScriptsListPage() {
        return new SheetPage("脚本管理", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                if (mManager == null) return;
                mManager.invalidateCache();

                final Context ctx = getContext();
                final boolean en = AcidLocale.isEn();

                // Pinned top 4-action quick bar
                HorizontalScrollView actionScroll = new HorizontalScrollView(ctx);
                actionScroll.setHorizontalScrollBarEnabled(false);
                LinearLayout actionRow = new LinearLayout(ctx);
                actionRow.setOrientation(LinearLayout.HORIZONTAL);
                actionRow.setPadding(0, AcidTheme.dp(ctx, 2), 0, AcidTheme.dp(ctx, 6));

                actionRow.addView(buildActionChip(ctx, en ? "＋ New Script" : "＋ 新建脚本", true, new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showCreateScriptEditor();
                    }
                }));
                actionRow.addView(buildActionChip(ctx, en ? "🔗 URL Install" : "🔗 URL 安装", false, new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showImportDialog();
                    }
                }));
                actionRow.addView(buildActionChip(ctx, en ? "🛒 Markets" : "🛒 脚本市场", false, new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showScriptMarketDialog();
                    }
                }));
                actionRow.addView(buildActionChip(ctx, en ? "↻ Check Updates" : "↻ 全部检查更新", false, new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        checkAllUpdates();
                    }
                }));

                actionScroll.addView(actionRow);
                pinned.addView(actionScroll);

                final LinearLayout commandBox = new LinearLayout(ctx);
                commandBox.setOrientation(LinearLayout.VERTICAL);
                container.addView(commandBox);
                loadCommands(ctx, commandBox);

                List<UserscriptMeta> scripts = mManager.getScripts();
                if (scripts.isEmpty()) {
                    container.addView(AcidWidgets.emptyState(
                        ctx, mIsDarkMode, AcidIcons.ICON_FILE, "暂无用户脚本"
                    ));
                    return;
                }

                container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "已安装脚本 (" + scripts.size() + ")"));
                for (int i = 0; i < scripts.size(); i++) {
                    container.addView(buildScriptCard(ctx, scripts.get(i)));
                }
            }
        }).withAction(AcidIcons.ICON_PLUS, "新建脚本", new OnClickListener() {
            @Override
            public void onClick(View v) {
                showCreateScriptEditor();
            }
        });
    }

    private View buildActionChip(Context ctx, String text, boolean accentStyle, OnClickListener listener) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        int accent = AcidTheme.accent(mIsDarkMode);
        tv.setTextColor(accentStyle ? 0xFFFFFFFF : AcidTheme.text(mIsDarkMode));
        tv.setPadding(AcidTheme.dp(ctx, 11), AcidTheme.dp(ctx, 7), AcidTheme.dp(ctx, 11), AcidTheme.dp(ctx, 7));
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

    /** Fills {@code box} with the commands scripts registered on the page behind this sheet. */
    private void loadCommands(final Context ctx, final LinearLayout box) {
        if (mActionListener == null) return;
        mActionListener.onQueryCommands(new UserscriptManager.MenuCommandsCallback() {
            @Override
            public void onCommands(List<UserscriptManager.MenuCommand> commands) {
                if (commands == null || commands.isEmpty()) return;
                box.removeAllViews();
                box.addView(AcidWidgets.sectionHeader(
                    ctx, mIsDarkMode, "当前页面的脚本命令 (" + commands.size() + ")"));
                for (final UserscriptManager.MenuCommand cmd : commands) {
                    LinearLayout row = new AcidWidgets.ListRow()
                        .leadingIcon(AcidIcons.ICON_CLICK, AcidTheme.accent(mIsDarkMode), 19)
                        .title(cmd.title)
                        .subtitle(cmd.scriptName)
                        .build(ctx, mIsDarkMode);
                    row.setOnClickListener(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            closeEntireModalFlow();
                            mActionListener.onRunCommand(cmd);
                        }
                    });
                    box.addView(row);
                }
            }
        });
    }

    private static String formatScriptSubtitle(UserscriptMeta meta) {
        StringBuilder sb = new StringBuilder();
        if (!meta.enabled) sb.append(AcidLocale.isEn() ? "Disabled · " : "已停用 · ");
        sb.append(AcidLocale.tr(meta.describeScope()));
        if (!TextUtils.isEmpty(meta.version)) sb.append(" · v").append(meta.version);
        sb.append(" · ").append(meta.runAt);
        return sb.toString();
    }

    private View buildScriptCard(final Context ctx, final UserscriptMeta meta) {
        final boolean en = AcidLocale.isEn();
        final LinearLayout card = AcidWidgets.contentCard(ctx, mIsDarkMode);
        card.setAlpha(meta.enabled ? 1f : 0.78f);

        // Top row: icon + title/subtitle + switch
        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        final AcidIcons.SvgIconView iconView = new AcidIcons.SvgIconView(
            ctx, AcidIcons.ICON_FILE,
            meta.enabled ? AcidTheme.accent(mIsDarkMode) : AcidTheme.iconDisabled(mIsDarkMode),
            20
        );
        top.addView(iconView);

        LinearLayout textCol = new LinearLayout(ctx);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tLp.leftMargin = AcidTheme.dp(ctx, 10);
        tLp.rightMargin = AcidTheme.dp(ctx, 8);
        top.addView(textCol, tLp);

        final TextView tvTitle = new TextView(ctx);
        tvTitle.setText(meta.name + (!TextUtils.isEmpty(meta.version) ? " v" + meta.version : ""));
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        tvTitle.setTypeface(meta.enabled ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tvTitle.setTextColor(meta.enabled ? AcidTheme.text(mIsDarkMode) : AcidTheme.muted(mIsDarkMode));
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(tvTitle);

        final TextView tvSub = new TextView(ctx);
        tvSub.setText(formatScriptSubtitle(meta));
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvSub.setTextColor(AcidTheme.muted(mIsDarkMode));
        tvSub.setMaxLines(2);
        tvSub.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(tvSub);

        final Switch sw = new Switch(ctx);
        sw.setChecked(meta.enabled);
        AcidWidgets.styleSwitch(sw, mIsDarkMode, meta.enabled);
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                AcidWidgets.styleSwitch(sw, mIsDarkMode, isChecked);
                if (mManager != null && meta.enabled != isChecked) {
                    mManager.setScriptEnabled(meta.fileName, isChecked);
                    meta.enabled = isChecked;
                    iconView.setColor(isChecked ? AcidTheme.accent(mIsDarkMode) : AcidTheme.iconDisabled(mIsDarkMode));
                    tvTitle.setTextColor(isChecked ? AcidTheme.text(mIsDarkMode) : AcidTheme.muted(mIsDarkMode));
                    tvTitle.setTypeface(isChecked ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                    tvSub.setText(formatScriptSubtitle(meta));
                    card.setAlpha(isChecked ? 1f : 0.78f);
                    AcidFeedback.info(ctx, (isChecked ? "已启用「" : "已停用「") + meta.name + "」");
                    if (mActionListener != null) mActionListener.onScriptsChanged();
                }
            }
        });
        top.addView(sw);
        card.addView(top);

        // Bottom row: Stealth toggle chip + quick Edit / Run / Delete buttons
        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        actLp.topMargin = AcidTheme.dp(ctx, 10);
        card.addView(actions, actLp);

        final TextView stealthChip = new TextView(ctx);
        updateStealthChipStyle(ctx, stealthChip, meta.allowInStealth, en);
        stealthChip.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean next = !meta.allowInStealth;
                if (mManager != null) {
                    mManager.setScriptAllowInStealth(meta.fileName, next);
                }
                meta.allowInStealth = next;
                updateStealthChipStyle(ctx, stealthChip, next, en);
                AcidFeedback.info(
                    ctx,
                    next
                        ? (en ? "Allowed in stealth containers" : "已允许「" + meta.name + "」在隐身容器运行")
                        : (en ? "Blocked in stealth containers" : "已设为隐身容器静默隔离")
                );
                if (mActionListener != null) mActionListener.onScriptsChanged();
            }
        });
        actions.addView(stealthChip);

        View spacer = new View(ctx);
        actions.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        actions.addView(buildCardMiniIcon(ctx, AcidIcons.ICON_EDIT, AcidTheme.icon(mIsDarkMode), new OnClickListener() {
            @Override
            public void onClick(View v) {
                showEditor(meta);
            }
        }));
        actions.addView(buildCardMiniIcon(ctx, AcidIcons.ICON_CLICK, AcidTheme.accent(mIsDarkMode), new OnClickListener() {
            @Override
            public void onClick(View v) {
                closeEntireModalFlow();
                if (mActionListener != null) mActionListener.onRunScript(meta);
            }
        }));
        actions.addView(buildCardMiniIcon(ctx, AcidIcons.ICON_TRASH, AcidTheme.COLOR_RED, new OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmDelete(meta);
            }
        }));

        card.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                pushPage(buildScriptDetailPage(meta));
            }
        });

        card.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                showScriptContextMenu(card, meta);
                return true;
            }
        });

        return card;
    }

    private void updateStealthChipStyle(Context ctx, TextView tv, boolean allowed, boolean en) {
        tv.setText(allowed
            ? (en ? "🛡️ Stealth: Allowed" : "🛡️ 隐身容器允许")
            : (en ? "🛡️ Stealth: Isolated" : "🛡️ 隐身容器隔离"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_MICRO);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        int col = allowed ? AcidTheme.COLOR_GREEN : AcidTheme.muted(mIsDarkMode);
        int fill = allowed ? AcidTheme.softTint(AcidTheme.COLOR_GREEN, mIsDarkMode ? 36 : 24) : AcidTheme.menuItemBg(mIsDarkMode);
        int stroke = allowed ? AcidTheme.softTint(AcidTheme.COLOR_GREEN, 120) : AcidTheme.border(mIsDarkMode);
        tv.setTextColor(col);
        tv.setPadding(AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 4), AcidTheme.dp(ctx, 8), AcidTheme.dp(ctx, 4));
        tv.setBackground(AcidTheme.interactiveBg(ctx, fill, AcidTheme.rowPressed(mIsDarkMode), stroke, AcidTheme.RADIUS_PILL));
    }

    private View buildCardMiniIcon(Context ctx, int iconId, int color, OnClickListener listener) {
        AcidIcons.SvgIconView btn = new AcidIcons.SvgIconView(ctx, iconId, color, 17);
        int pad = AcidTheme.dp(ctx, 7);
        btn.setPadding(pad, pad, pad, pad);
        btn.setBackground(AcidTheme.interactiveBg(
            ctx, 0x00000000, AcidTheme.rowPressed(mIsDarkMode), 0, AcidTheme.RADIUS_CONTROL
        ));
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.leftMargin = AcidTheme.dp(ctx, 2);
        btn.setLayoutParams(lp);
        return btn;
    }

    private void showScriptContextMenu(View anchor, final UserscriptMeta meta) {
        final Context ctx = getContext();
        List<AcidContextMenu.ActionItem> actions = new ArrayList<AcidContextMenu.ActionItem>();
        actions.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_CLICK, "在当前页运行一次", new Runnable() {
            @Override
            public void run() {
                closeEntireModalFlow();
                if (mActionListener != null) mActionListener.onRunScript(meta);
            }
        }));
        actions.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_EDIT, "编辑源码", new Runnable() {
            @Override
            public void run() {
                showEditor(meta);
            }
        }));
        actions.add(new AcidContextMenu.ActionItem(
            AcidIcons.ICON_STEALTH,
            meta.allowInStealth ? "设为隐身容器隔离" : "允许在隐身容器运行",
            new Runnable() {
                @Override
                public void run() {
                    boolean next = !meta.allowInStealth;
                    mManager.setScriptAllowInStealth(meta.fileName, next);
                    meta.allowInStealth = next;
                    refreshActivePage();
                    if (mActionListener != null) mActionListener.onScriptsChanged();
                }
            }
        ));
        actions.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_RELOAD, "检查更新", new Runnable() {
            @Override
            public void run() {
                checkUpdate(meta);
            }
        }));
        actions.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_INFO, "查看脚本详情", new Runnable() {
            @Override
            public void run() {
                pushPage(buildScriptDetailPage(meta));
            }
        }));
        actions.add(new AcidContextMenu.ActionItem(
            AcidIcons.ICON_CHECK,
            meta.enabled ? "停用脚本" : "启用脚本",
            new Runnable() {
                @Override
                public void run() {
                    boolean next = !meta.enabled;
                    mManager.setScriptEnabled(meta.fileName, next);
                    meta.enabled = next;
                    refreshActivePage();
                    if (mActionListener != null) mActionListener.onScriptsChanged();
                }
            }
        ));
        actions.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_TRASH, "删除脚本", true, new Runnable() {
            @Override
            public void run() {
                confirmDelete(meta);
            }
        }));
        AcidContextMenu.showForAnchor(ctx, anchor, mIsDarkMode, meta.name, actions);
    }

    // =========================================================================
    // LEVEL 2: Script Detail Page
    // =========================================================================

    private UserscriptMeta findScriptMetaByFileName(String fileName) {
        if (mManager == null || fileName == null) return null;
        List<UserscriptMeta> list = mManager.getScripts();
        for (int i = 0; i < list.size(); i++) {
            UserscriptMeta m = list.get(i);
            if (fileName.equals(m.fileName)) return m;
        }
        return null;
    }

    private SheetPage buildScriptDetailPage(final UserscriptMeta initialMeta) {
        return new SheetPage(initialMeta.name, new FullPageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container, LinearLayout footer) {
                UserscriptMeta latest = findScriptMetaByFileName(initialMeta.fileName);
                final UserscriptMeta meta = (latest != null) ? latest : initialMeta;
                final Context ctx = getContext();
                int accent = AcidTheme.accent(mIsDarkMode);
                boolean en = AcidLocale.isEn();

                container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "基本信息"));
                LinearLayout infoCard = AcidWidgets.contentCard(ctx, mIsDarkMode);

                if (!TextUtils.isEmpty(meta.description)) {
                    TextView desc = new TextView(ctx);
                    desc.setText(meta.description);
                    desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
                    desc.setTextColor(AcidTheme.text(mIsDarkMode));
                    desc.setPadding(0, 0, 0, AcidTheme.dp(ctx, 8));
                    infoCard.addView(desc);
                }

                TextView info = new TextView(ctx);
                StringBuilder sb = new StringBuilder();
                sb.append(en ? "Status: " : "状态: ").append(meta.enabled
                    ? (en ? "Enabled" : "已启用")
                    : (en ? "Disabled" : "已停用")).append("\n");
                sb.append(en ? "Stealth Containers: " : "隐身容器: ").append(meta.allowInStealth
                    ? (en ? "Allowed" : "允许运行")
                    : (en ? "Isolated (Blocked)" : "静默隔离（不注入）")).append("\n");
                sb.append(en ? "Scope: " : "生效范围: ").append(AcidLocale.tr(meta.describeScope())).append("\n");
                sb.append(en ? "Run At: " : "注入时机: ").append(meta.runAt).append("\n");
                if (!meta.requires.isEmpty()) {
                    sb.append(en ? "Requires: " : "依赖脚本: ").append(meta.requires.size())
                      .append(en ? " external libraries\n" : " 个外部库\n");
                }
                if (!meta.grants.isEmpty()) {
                    sb.append(en ? "Grants: " : "权限声明: ");
                    for (int i = 0; i < meta.grants.size(); i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(meta.grants.get(i));
                    }
                    sb.append("\n");
                }
                if (!TextUtils.isEmpty(meta.author)) sb.append(en ? "Author: " : "作者: ").append(meta.author).append("\n");
                if (!TextUtils.isEmpty(meta.version)) sb.append(en ? "Version: v" : "版本: v").append(meta.version).append("\n");
                if (!TextUtils.isEmpty(meta.homepageUrl)) sb.append(en ? "Homepage: " : "主页: ").append(meta.homepageUrl).append("\n");
                if (!TextUtils.isEmpty(meta.supportUrl)) sb.append(en ? "Support: " : "反馈: ").append(meta.supportUrl).append("\n");
                if (!TextUtils.isEmpty(UserscriptManager.updateUrlOf(meta))) {
                    sb.append(en ? "Update URL: " : "更新源: ").append(UserscriptManager.updateUrlOf(meta)).append("\n");
                }
                if (meta.unwrap) sb.append(en ? "Execution: @unwrap (Page Scope)\n" : "运行方式: @unwrap（页面作用域）\n");
                sb.append(en ? "File: " : "文件名: ").append(meta.fileName);
                info.setText(sb.toString());
                info.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                info.setTextColor(AcidTheme.muted(mIsDarkMode));
                info.setLineSpacing(AcidTheme.dp(ctx, 2.5f), 1f);
                infoCard.addView(info);
                container.addView(infoCard);

                container.addView(AcidWidgets.sectionHeader(ctx, mIsDarkMode, "源码预览"));
                container.addView(AcidWidgets.codePreviewBox(ctx, mIsDarkMode, meta.body, 2400));

                TextView btnToggle = AcidWidgets.secondaryButton(
                    ctx, mIsDarkMode,
                    meta.enabled ? "停用脚本" : "启用脚本",
                    AcidTheme.text(mIsDarkMode),
                    new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            boolean next = !meta.enabled;
                            mManager.setScriptEnabled(meta.fileName, next);
                            meta.enabled = next;
                            AcidFeedback.info(ctx, (next ? "已启用「" : "已停用「") + meta.name + "」");
                            if (mActionListener != null) mActionListener.onScriptsChanged();
                            refreshActivePage();
                        }
                    }
                );
                TextView btnRun = AcidWidgets.primaryButton(
                    ctx, mIsDarkMode, "在当前页运行", accent,
                    new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            closeEntireModalFlow();
                            if (mActionListener != null) mActionListener.onRunScript(meta);
                        }
                    }
                );
                footer.addView(AcidWidgets.buttonRow(ctx, btnToggle, btnRun));

                TextView btnEdit = AcidWidgets.secondaryButton(
                    ctx, mIsDarkMode, "编辑源码", AcidTheme.text(mIsDarkMode),
                    new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            showEditor(meta);
                        }
                    }
                );
                TextView btnStealth = AcidWidgets.secondaryButton(
                    ctx, mIsDarkMode,
                    meta.allowInStealth
                        ? (en ? "Stealth: Allowed" : "隐身容器: 允许")
                        : (en ? "Stealth: Isolated" : "隐身容器: 隔离"),
                    meta.allowInStealth ? AcidTheme.COLOR_GREEN : AcidTheme.text(mIsDarkMode),
                    new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            boolean next = !meta.allowInStealth;
                            mManager.setScriptAllowInStealth(meta.fileName, next);
                            meta.allowInStealth = next;
                            if (mActionListener != null) mActionListener.onScriptsChanged();
                            refreshActivePage();
                        }
                    }
                );
                View secondRow = AcidWidgets.buttonRow(ctx, btnEdit, btnStealth);
                LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                editLp.topMargin = AcidTheme.dp(ctx, 10);
                footer.addView(secondRow, editLp);
            }
        }).withRawTitle().withAction(AcidIcons.ICON_TRASH, "删除", AcidTheme.COLOR_RED, new OnClickListener() {
            @Override
            public void onClick(View v) {
                UserscriptMeta cur = findScriptMetaByFileName(initialMeta.fileName);
                confirmDelete(cur != null ? cur : initialMeta);
            }
        });
    }

    // =========================================================================
    // Create New Script & Monospace Source Editor
    // =========================================================================

    public void showCreateScriptEditor() {
        String template =
            "// ==UserScript==\n"
            + "// @name         我的自定义脚本\n"
            + "// @namespace    https://veil.browser/scripts\n"
            + "// @version      1.0.0\n"
            + "// @description  自定义网页增强脚本\n"
            + "// @author       Veil User\n"
            + "// @match        *://*/*\n"
            + "// @grant        GM_setValue\n"
            + "// @grant        GM_getValue\n"
            + "// @grant        GM_xmlhttpRequest\n"
            + "// @grant        GM_registerMenuCommand\n"
            + "// @run-at       document-idle\n"
            + "// ==/UserScript==\n\n"
            + "(function() {\n"
            + "    'use strict';\n"
            + "    console.log('[Veil Userscript] Loaded on', location.href);\n"
            + "})();\n";

        final String fileName = "custom_" + (System.currentTimeMillis() % 100000) + ".user.js";
        showMonospaceCodeDialog(
            AcidLocale.isEn() ? "New Userscript" : "新建油猴脚本",
            template,
            AcidLocale.isEn() ? "Create & Enable" : "保存并启用",
            new AcidDialogs.InputSubmitListener() {
                @Override
                public boolean onSubmit(String input) {
                    UserscriptMeta fresh = UserscriptMeta.parse(fileName, input);
                    if (!fresh.hasMetadata) {
                        AcidFeedback.warn(getContext(), "缺少 ==UserScript== 元数据块");
                        return false;
                    }
                    String targetFile = UserscriptManager.safeFileName(
                        !TextUtils.isEmpty(fresh.name) ? fresh.name + "_" + (System.currentTimeMillis() % 10000) : fileName
                    );
                    String err = mManager.installUserscript(targetFile, input);
                    if (err != null) {
                        AcidFeedback.error(getContext(), "保存失败: " + err);
                        return false;
                    }
                    mManager.setScriptAllowInStealth(targetFile, true);
                    AcidFeedback.ok(getContext(), "已创建并启用「" + fresh.name + "」");
                    if (mActionListener != null) mActionListener.onScriptsChanged();
                    setRootPage(buildScriptsListPage());
                    return true;
                }
            }
        );
    }

    /** Full-screen monospace source editor; saves back to the same file and reloads the engine. */
    private void showEditor(final UserscriptMeta meta) {
        final Context ctx = getContext();
        final String original = readScriptSource(meta);
        if (original == null) {
            AcidFeedback.error(ctx, "无法读取脚本文件");
            return;
        }
        showMonospaceCodeDialog(
            (AcidLocale.isEn() ? "Edit " : "编辑「") + meta.name + (AcidLocale.isEn() ? "" : "」"),
            original,
            AcidLocale.isEn() ? "Save" : "保存",
            new AcidDialogs.InputSubmitListener() {
                @Override
                public boolean onSubmit(String input) {
                    if (input.equals(original.trim())) return true;
                    UserscriptMeta fresh = UserscriptMeta.parse(meta.fileName, input);
                    if (!fresh.hasMetadata) {
                        AcidFeedback.warn(ctx, "缺少 ==UserScript== 元数据块");
                        return false;
                    }
                    String err = mManager.installUserscript(meta.fileName, input);
                    if (err != null) {
                        AcidFeedback.error(ctx, "保存失败: " + err);
                        return false;
                    }
                    AcidFeedback.ok(ctx, "已保存「" + fresh.name + "」");
                    if (mActionListener != null) mActionListener.onScriptsChanged();
                    refreshActivePage();
                    return true;
                }
            }
        );
    }

    private void showMonospaceCodeDialog(
        String title,
        String initialCode,
        String positiveLabel,
        final AcidDialogs.InputSubmitListener listener
    ) {
        final Context ctx = getContext();
        LinearLayout form = new LinearLayout(ctx);
        form.setOrientation(LinearLayout.VERTICAL);

        final EditText et = new EditText(ctx);
        et.setText(initialCode);
        et.setHint("// ==UserScript== ...");
        et.setTypeface(Typeface.MONOSPACE);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        et.setTextColor(AcidTheme.text(mIsDarkMode));
        et.setHintTextColor(AcidTheme.muted(mIsDarkMode));
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        et.setMinLines(14);
        et.setMaxLines(26);
        et.setGravity(Gravity.TOP | Gravity.START);
        et.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 10));
        et.setBackground(AcidTheme.pillBg(ctx, AcidTheme.menuItemBg(mIsDarkMode), AcidTheme.border(mIsDarkMode), AcidTheme.RADIUS_CONTROL));
        form.addView(et);

        new AcidDialog(ctx, mIsDarkMode)
            .setTitle(title)
            .setCustomView(form)
            .setPositiveButton(positiveLabel, new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    String val = et.getText() != null ? et.getText().toString().trim() : "";
                    if (val.isEmpty()) {
                        AcidFeedback.warn(ctx, "脚本内容不能为空");
                        return false;
                    }
                    return listener == null || listener.onSubmit(val);
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private String readScriptSource(UserscriptMeta meta) {
        java.io.File f = new java.io.File(mManager.getUserscriptsDir(), meta.fileName);
        if (!f.exists()) return null;
        String src = AcidIo.readFileUtf8OrEmpty(f, UserscriptManager.MAX_SCRIPT_BYTES);
        return src.isEmpty() ? null : src;
    }

    // =========================================================================
    // Script Markets & Update Checking
    // =========================================================================

    public void showScriptMarketDialog() {
        final Context ctx = getContext();
        final boolean en = AcidLocale.isEn();
        String[] markets = new String[]{
            "Greasy Fork (greasyfork.org)",
            "ScriptCat (scriptcat.org)",
            "OpenUserJS (openuserjs.org)"
        };
        final String[] urls = new String[]{
            en ? "https://greasyfork.org/en" : "https://greasyfork.org/zh-CN",
            "https://scriptcat.org/",
            "https://openuserjs.org/"
        };
        AcidDialogs.chooseSingle(
            ctx, mIsDarkMode,
            en ? "Open Userscript Market" : "选择脚本市场（点击脚本即可一键安装）",
            markets, -1,
            new AcidDialogs.SingleChoiceCallback() {
                @Override
                public void onSelected(int index) {
                    if (index >= 0 && index < urls.length) {
                        closeEntireModalFlow();
                        if (mActionListener != null) {
                            mActionListener.onOpenMarketUrl(urls[index]);
                        }
                    }
                }
            }
        );
    }

    private void checkAllUpdates() {
        final Context ctx = getContext();
        if (mManager == null) return;
        final List<UserscriptMeta> candidates = new ArrayList<UserscriptMeta>();
        for (UserscriptMeta m : mManager.getScripts()) {
            if (!UserscriptManager.updateUrlOf(m).isEmpty()) {
                candidates.add(m);
            }
        }
        if (candidates.isEmpty()) {
            AcidFeedback.info(ctx, "暂无配置 @updateURL / @downloadURL 的脚本");
            return;
        }
        AcidFeedback.info(ctx, "正在检查 " + candidates.size() + " 个脚本更新...");
        AcidAsync.run(new AcidAsync.Task<List<UserscriptManager.UpdateInfo>>() {
            @Override
            public List<UserscriptManager.UpdateInfo> execute() {
                List<UserscriptManager.UpdateInfo> updates = new ArrayList<UserscriptManager.UpdateInfo>();
                for (UserscriptMeta m : candidates) {
                    UserscriptManager.UpdateInfo info = mManager.checkForUpdate(m);
                    if (info != null && info.newer) {
                        updates.add(info);
                    }
                }
                return updates;
            }
        }, new AcidAsync.Callback<List<UserscriptManager.UpdateInfo>>() {
            @Override
            public void onSuccess(List<UserscriptManager.UpdateInfo> updates) {
                if (updates == null || updates.isEmpty()) {
                    AcidFeedback.ok(ctx, "全部脚本均为最新版本");
                    return;
                }
                int updatedCount = 0;
                for (UserscriptManager.UpdateInfo info : updates) {
                    String err = mManager.applyUpdate(info.script, info.remoteContent);
                    if (err == null) updatedCount++;
                }
                AcidFeedback.ok(ctx, "已更新 " + updatedCount + " 个脚本");
                if (mActionListener != null) mActionListener.onScriptsChanged();
                if (isShowing()) setRootPage(buildScriptsListPage());
            }

            @Override
            public void onError(Exception error) {
                AcidFeedback.error(ctx, "检查更新失败");
            }
        });
    }

    /** Checks {@code @updateURL} in the background and offers to install a newer version. */
    private void checkUpdate(final UserscriptMeta meta) {
        final Context ctx = getContext();
        if (UserscriptManager.updateUrlOf(meta).isEmpty()) {
            AcidFeedback.warn(ctx, "该脚本未声明 @updateURL / @downloadURL");
            return;
        }
        AcidFeedback.info(ctx, "正在检查更新...");
        AcidAsync.run(new AcidAsync.Task<UserscriptManager.UpdateInfo>() {
            @Override
            public UserscriptManager.UpdateInfo execute() {
                return mManager.checkForUpdate(meta);
            }
        }, new AcidAsync.Callback<UserscriptManager.UpdateInfo>() {
            @Override
            public void onSuccess(final UserscriptManager.UpdateInfo info) {
                if (info == null) {
                    AcidFeedback.warn(ctx, "检查更新失败，请检查网络或更新源");
                    return;
                }
                if (!info.newer) {
                    AcidFeedback.ok(ctx, "已是最新版本 v" + meta.version);
                    return;
                }
                AcidDialogs.confirmDanger(
                    ctx, mIsDarkMode,
                    "发现新版本",
                    "「" + meta.name + "」v" + meta.version + " → v" + info.remoteVersion + "，是否更新？",
                    "更新",
                    new Runnable() {
                        @Override
                        public void run() {
                            String err = mManager.applyUpdate(meta, info.remoteContent);
                            if (err == null) {
                                AcidFeedback.ok(ctx, "已更新到 v" + info.remoteVersion);
                                if (mActionListener != null) mActionListener.onScriptsChanged();
                                setRootPage(buildScriptsListPage());
                            } else {
                                AcidFeedback.error(ctx, "更新失败: " + err);
                            }
                        }
                    }
                );
            }

            @Override
            public void onError(Exception error) {
                AcidFeedback.error(ctx, "检查更新失败");
            }
        });
    }

    private void confirmDelete(final UserscriptMeta meta) {
        final Context ctx = getContext();
        AcidDialogs.confirmDanger(
            ctx, mIsDarkMode,
            "删除脚本",
            "确定删除用户脚本「" + meta.name + "」(" + meta.fileName + ") 吗？",
            "删除",
            new Runnable() {
                @Override
                public void run() {
                    boolean ok = mManager != null && mManager.deleteUserscript(meta.fileName);
                    AcidFeedback.info(ctx, ok ? "已删除「" + meta.name + "」" : "删除失败");
                    if (isShowing()) {
                        setRootPage(buildScriptsListPage());
                    }
                    if (mActionListener != null) {
                        mActionListener.onScriptsChanged();
                    }
                }
            }
        );
    }

    // =========================================================================
    // Script Import & Remote .user.js Installer
    // =========================================================================

    public void showImportDialog() {
        final Context ctx = getContext();
        AcidDialogs.inputMultiLine(
            ctx, mIsDarkMode,
            "导入用户脚本",
            "脚本 URL 或源码",
            "",
            "https://.../script.user.js",
            4, 8,
            "安装",
            "请输入脚本链接或源码",
            new AcidDialogs.InputSubmitListener() {
                @Override
                public boolean onSubmit(String input) {
                    if (input.startsWith("http://") || input.startsWith("https://")) {
                        requestInstallFromUrl(input, "script.user.js");
                        return true;
                    } else if (input.contains("==UserScript==")) {
                        showInstallConfirmDialog(
                            "手动导入",
                            "custom_" + (System.currentTimeMillis() % 10000) + ".user.js",
                            input
                        );
                        return true;
                    } else {
                        AcidFeedback.warn(ctx, "未检测到有效 URL 或 ==UserScript== 元数据头");
                        return false;
                    }
                }
            }
        );
    }

    public void requestInstallFromUrl(final String url, final String fileName) {
        final Context ctx = getContext();
        AcidFeedback.info(ctx, "正在拉取脚本: " + fileName + "...");
        AcidAsync.run(new AcidAsync.Task<String>() {
            @Override
            public String execute() throws Exception {
                return AcidHttp.fetchText(url, 8000, 12000, UserscriptManager.MAX_SCRIPT_BYTES);
            }
        }, new AcidAsync.Callback<String>() {
            @Override
            public void onSuccess(String scriptContent) {
                if (scriptContent == null || scriptContent.trim().isEmpty()) {
                    AcidFeedback.warn(ctx, "获取脚本失败，内容为空");
                    return;
                }
                showInstallConfirmDialog(url, fileName, scriptContent);
            }

            @Override
            public void onError(Exception error) {
                AcidFeedback.error(ctx, "获取脚本失败，请检查网络连接");
            }
        });
    }

    public void showInstallConfirmDialog(
        String sourceLabel,
        final String fileName,
        final String content
    ) {
        final Context ctx = getContext();
        final UserscriptMeta meta = UserscriptMeta.parse(fileName, content);

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView tvName = new TextView(ctx);
        tvName.setText(meta.name + (!TextUtils.isEmpty(meta.version) ? " v" + meta.version : ""));
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_HERO);
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        tvName.setTextColor(AcidTheme.text(mIsDarkMode));
        box.addView(tvName);

        if (!TextUtils.isEmpty(meta.description)) {
            TextView tvDesc = new TextView(ctx);
            tvDesc.setText(meta.description);
            tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
            tvDesc.setTextColor(AcidTheme.text(mIsDarkMode));
            tvDesc.setPadding(0, AcidTheme.dp(ctx, 4), 0, 0);
            box.addView(tvDesc);
        }

        boolean en = AcidLocale.isEn();
        StringBuilder scopeSb = new StringBuilder();
        if (!TextUtils.isEmpty(meta.author)) {
            scopeSb.append(en ? "Author: " : "作者: ").append(meta.author).append('\n');
        }
        scopeSb.append(en ? "Scope: " : "生效范围: ").append(AcidLocale.tr(meta.describeScope()))
            .append(en ? "\nRun At: " : "\n注入时机: ").append(meta.runAt);
        if (!meta.requires.isEmpty()) {
            scopeSb.append(en ? "\nRequires: " : "\n外部依赖: ").append(meta.requires.size())
                .append(en ? " libraries" : " 个库");
        }
        if (!meta.grants.isEmpty()) {
            scopeSb.append(en ? "\nGrants: " : "\n权限声明: ");
            for (int i = 0; i < meta.grants.size(); i++) {
                if (i > 0) scopeSb.append(", ");
                scopeSb.append(meta.grants.get(i));
            }
        }
        scopeSb.append(en ? "\nSource: " : "\n脚本来源: ").append(AcidLocale.tr(sourceLabel));

        TextView tvScope = new TextView(ctx);
        tvScope.setText(scopeSb.toString());
        tvScope.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tvScope.setTextColor(AcidTheme.muted(mIsDarkMode));
        tvScope.setLineSpacing(AcidTheme.dp(ctx, 2.5f), 1f);
        tvScope.setPadding(0, AcidTheme.dp(ctx, 8), 0, AcidTheme.dp(ctx, 10));
        box.addView(tvScope);

        box.addView(AcidWidgets.codePreviewBox(ctx, mIsDarkMode, content, 360));

        new AcidDialog(ctx, mIsDarkMode)
            .setTitle(en ? "🐒 Install Userscript" : "🐒 安装油猴脚本")
            .setCustomView(box)
            .setPositiveButton("安装", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    if (mManager == null) return true;
                    String err = mManager.installUserscript(fileName, content);
                    if (err == null) {
                        AcidFeedback.ok(ctx, "已成功安装脚本「" + meta.name + "」");
                        if (isShowing()) {
                            setRootPage(buildScriptsListPage());
                        }
                        if (mActionListener != null) {
                            mActionListener.onScriptsChanged();
                        }
                        return true;
                    } else {
                        AcidFeedback.error(ctx, "安装失败: " + err);
                        return false;
                    }
                }
            })
            .setNegativeButton("取消", null)
            .show();
    }
}
