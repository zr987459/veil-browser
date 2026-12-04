package com.acid.browser;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Unified Localization & Hot-Switch Engine for Acid Browser.
 *
 * <p>Supports three modes configured via {@link AcidSettings#LANGUAGE}:
 * <ul>
 *   <li>{@link AcidSettings#LANG_SYSTEM} (0): Follow Android OS language</li>
 *   <li>{@link AcidSettings#LANG_ZH} (1): Simplified Chinese (简体中文)</li>
 *   <li>{@link AcidSettings#LANG_EN} (2): English</li>
 * </ul>
 *
 * <p>Combines standard Android {@code res/values/strings.xml} & {@code res/values-en/strings.xml}
 * resource resolution (via {@code ConfigurationContext}) with automatic widget-level string and
 * dynamic pattern translation so the entire browser UI hot-switches in-place without destroying
 * active WebView tabs or interrupting running Agent/MCP sessions.
 */
public final class AcidLocale {

    private static volatile int sLanguageIndex = AcidSettings.LANG_SYSTEM;
    private static volatile boolean sEffectiveEnglish = false;
    private static volatile Resources sLocalizedResources = null;
    private static volatile Locale sObservedSystemLocale = null;

    private static final Map<String, String> EN_MAP = new HashMap<String, String>(512);

    static {
        initDictionary();
    }

    private AcidLocale() {}

    /**
     * Synchronizes active language from {@link BrowserDataStore} and updates the Android
     * {@link Configuration} resources context.
     *
     * @return {@code true} if the effective display language changed
     */
    public static synchronized boolean syncFromDataStore(Context context, BrowserDataStore store) {
        int idx = store != null ? store.getLanguageIndex() : AcidSettings.LANG_SYSTEM;
        return applyLanguageIndex(context, idx);
    }

    /**
     * Captures a live OS / per-app {@link Configuration} change delivered to {@code Activity.onConfigurationChanged}
     * and refreshes the effective language when {@link AcidSettings#LANG_SYSTEM} is selected.
     */
    public static synchronized boolean onSystemConfigurationChanged(
        Context context,
        Configuration newConfig,
        BrowserDataStore store
    ) {
        Locale updated = extractPrimaryLocale(newConfig);
        if (updated != null) {
            sObservedSystemLocale = updated;
        }
        if (store != null && store.getLanguageIndex() == AcidSettings.LANG_SYSTEM) {
            return applyLanguageIndex(context, AcidSettings.LANG_SYSTEM);
        }
        return false;
    }

    public static synchronized boolean applyLanguageIndex(Context context, int langIndex) {
        boolean prevEn = sEffectiveEnglish;
        int prevIdx = sLanguageIndex;
        sLanguageIndex = langIndex;

        if (context == null) {
            sObservedSystemLocale = null;
        }

        boolean nextEn;
        if (langIndex == AcidSettings.LANG_EN) {
            nextEn = true;
        } else if (langIndex == AcidSettings.LANG_ZH) {
            nextEn = false;
        } else {
            Locale sys = detectSystemLocale(context);
            String lang = sys != null && sys.getLanguage() != null ? sys.getLanguage().toLowerCase(Locale.US) : "";
            nextEn = lang.startsWith("en");
        }
        sEffectiveEnglish = nextEn;

        Locale targetLocale = nextEn ? Locale.ENGLISH : Locale.SIMPLIFIED_CHINESE;
        if (context != null) {
            try {
                Resources baseRes = context.getResources();
                if (baseRes != null) {
                    if (sObservedSystemLocale == null) {
                        Locale baseLoc = extractPrimaryLocale(baseRes.getConfiguration());
                        if (baseLoc != null) {
                            sObservedSystemLocale = baseLoc;
                        }
                    }
                    Configuration cfg = new Configuration(baseRes.getConfiguration());
                    if (Build.VERSION.SDK_INT >= 17) {
                        cfg.setLocale(targetLocale);
                        Context localizedCtx = context.createConfigurationContext(cfg);
                        sLocalizedResources = localizedCtx.getResources();
                    } else {
                        cfg.locale = targetLocale;
                        baseRes.updateConfiguration(cfg, baseRes.getDisplayMetrics());
                        sLocalizedResources = baseRes;
                    }
                }
            } catch (Throwable ignored) {
                // Safe no-op in JVM unit test stubs
            }
        }
        return (prevEn != nextEn) || (prevIdx != langIndex);
    }

    private static Locale extractPrimaryLocale(Configuration cfg) {
        if (cfg == null) return null;
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                java.lang.reflect.Method getLocales = cfg.getClass().getMethod("getLocales");
                Object localeList = getLocales.invoke(cfg);
                if (localeList != null) {
                    java.lang.reflect.Method isEmpty = localeList.getClass().getMethod("isEmpty");
                    if (!Boolean.TRUE.equals(isEmpty.invoke(localeList))) {
                        java.lang.reflect.Method get = localeList.getClass().getMethod("get", int.class);
                        Object first = get.invoke(localeList, Integer.valueOf(0));
                        if (first instanceof Locale) {
                            return (Locale) first;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        return cfg.locale;
    }

    private static Locale detectSystemLocale(Context context) {
        if (context != null) {
            if (sObservedSystemLocale != null) {
                return sObservedSystemLocale;
            }
            try {
                Resources ctxRes = context.getResources();
                if (ctxRes != null) {
                    Locale ctxLoc = extractPrimaryLocale(ctxRes.getConfiguration());
                    if (ctxLoc != null) {
                        sObservedSystemLocale = ctxLoc;
                        return ctxLoc;
                    }
                }
            } catch (Throwable ignored) {}
        }
        try {
            Resources sysRes = Resources.getSystem();
            if (sysRes != null) {
                Locale sysLoc = extractPrimaryLocale(sysRes.getConfiguration());
                if (sysLoc != null) {
                    return sysLoc;
                }
            }
        } catch (Throwable ignored) {
            // Stub environment in JVM tests: default to Chinese so legacy unit test assertions stay deterministic
            if (context == null) {
                return Locale.SIMPLIFIED_CHINESE;
            }
        }
        Locale def = Locale.getDefault();
        return def != null ? def : Locale.SIMPLIFIED_CHINESE;
    }

    public static boolean isEn() {
        return sEffectiveEnglish;
    }

    public static int getLanguageIndex() {
        return sLanguageIndex;
    }

    /**
     * Resolves an Android {@code R.string.*} resource ID using the active localized {@link Resources},
     * with a fallback for headless JVM tests.
     */
    public static String getString(int resId, String fallbackZh, String fallbackEn) {
        Resources res = sLocalizedResources;
        if (res != null && resId != 0) {
            try {
                String val = res.getString(resId);
                if (val != null && !val.isEmpty()) return val;
            } catch (Throwable ignored) {}
        }
        return sEffectiveEnglish ? fallbackEn : fallbackZh;
    }

    public static String[] trArray(String[] items) {
        if (items == null || !sEffectiveEnglish) return items;
        String[] out = new String[items.length];
        for (int i = 0; i < items.length; i++) {
            out[i] = tr(items[i]);
        }
        return out;
    }

    /**
     * Translates a UI label, sentence, or dynamic status phrase into English when {@link #isEn()}
     * is active; returns {@code text} unchanged in Simplified Chinese mode.
     */
    public static String tr(String text) {
        if (text == null || text.isEmpty() || !sEffectiveEnglish) {
            return text;
        }
        String direct = EN_MAP.get(text);
        if (direct != null) {
            return direct;
        }
        return translateDynamicPattern(text);
    }

    private static String translateDynamicPattern(String s) {
        // 1. Section headers & counts: "xxx (N)"
        if (s.endsWith(")")) {
            int open = s.lastIndexOf(" (");
            if (open > 0) {
                String prefix = s.substring(0, open);
                String tail = s.substring(open); // " (N)"
                if ("全部会话".equals(prefix)) return "All Chats" + tail;
                if ("已装载供应商".equals(prefix)) return "Configured Providers" + tail;
                if ("默认供应商目录".equals(prefix)) return "Preset Providers" + tail;
                if ("预设供应商".equals(prefix)) return "Preset Providers" + tail;
                if ("全部书签".equals(prefix)) return "All Bookmarks" + tail;
                if ("未分类".equals(prefix)) return "Uncategorized" + tail;
                if ("搜索结果".equals(prefix)) return "Search Results" + tail;
                if ("删除".equals(prefix)) return "Delete" + tail;
                if ("今天".equals(prefix)) return "Today" + tail;
                if ("昨天".equals(prefix)) return "Yesterday" + tail;
                if ("最近 7 天".equals(prefix)) return "Last 7 Days" + tail;
                if ("更早以前".equals(prefix)) return "Earlier" + tail;
                if ("内置核心技能".equals(prefix)) return "Built-in Core Skills" + tail;
                if ("自定义与导入技能".equals(prefix)) return "Custom & Imported Skills" + tail;
                if ("附属参考文档与脚本".equals(prefix)) return "Companion Docs & Scripts" + tail;
                if ("已安装脚本".equals(prefix)) return "Installed Userscripts" + tail;
                if ("当前页面的脚本命令".equals(prefix)) return "Page Script Commands" + tail;
                if ("标签页".equals(prefix)) return "Tabs" + tail;
            }
        }

        // 2. Version & status prefixes
        if (s.startsWith("版本 v") || s.startsWith("版本 ")) {
            return "Version " + s.substring(3).trim();
        }
        if (s.startsWith("发现新版本 v")) {
            return "New Version " + s.substring(6).trim();
        }
        if (s.startsWith("当前已是最新版本 (v")) {
            return "Already up to date (" + s.substring(10);
        }
        if (s.startsWith("已是最新版本 v")) {
            return "Already up to date (v" + s.substring(8) + ")";
        }
        if (s.startsWith("已更新到 v")) {
            return "Updated to v" + s.substring(6);
        }
        if (s.startsWith("安装包大小: ")) {
            String v = s.substring(7);
            return "APK Size: " + ("未知".equals(v) ? "Unknown" : v);
        }
        if (s.startsWith("运行中 · Step ")) {
            return "Running · Step " + s.substring(11);
        }
        if (s.startsWith("思考中 · ")) {
            return "Thinking · " + s.substring(6);
        }
        if (s.startsWith("思考过程 · ")) {
            return "Thought Process · " + s.substring(7);
        }
        if (s.startsWith("[工具] ")) {
            return "[Tool] " + s.substring(5);
        }
        if (s.startsWith("思考: ")) {
            return "Thinking: " + s.substring(4);
        }
        if (s.startsWith("回答: ")) {
            return "Reply: " + s.substring(4);
        }
        if (s.startsWith("异常: ")) {
            return "Error: " + s.substring(4);
        }
        if (s.startsWith("加载技能 · ")) {
            return "Load skill · " + s.substring(7);
        }
        if (s.startsWith("生成参数中 (") && s.endsWith(" 字符)")) {
            String count = s.substring(7, s.length() - 4).trim();
            return "Streaming args (" + count + " chars)";
        }
        int streamGenIdx = s.indexOf(" · 生成参数中 (");
        if (streamGenIdx > 0 && s.endsWith(" 字符)")) {
            String toolPrefix = s.substring(0, streamGenIdx);
            String count = s.substring(streamGenIdx + 10, s.length() - 4).trim();
            return toolPrefix + " · Streaming args (" + count + " chars)";
        }
        if (s.endsWith(" · 正在准备参数...")) {
            return s.substring(0, s.length() - 12) + " · Preparing arguments...";
        }
        if (s.startsWith("当前供应商 [") && s.contains("] 尚未配置 API Key！")) {
            int close = s.indexOf("] 尚未配置 API Key！");
            String pName = s.substring(7, close);
            return "Provider [" + pName + "] has no API Key configured! Please set it in [Menu -> Model Configuration] or switch to another configured model.";
        }
        if (s.startsWith("已达到单次任务最大自主执行步数上限 (") && s.contains(" 步)")) {
            int close = s.indexOf(" 步)");
            String steps = s.substring(19, close);
            return "Reached maximum autonomous step limit (" + steps + " steps). Agent paused to prevent infinite loops. Send a new message to continue.";
        }
        if (s.startsWith("请求异常: ")) {
            return "Request error: " + s.substring(6);
        }
        if (s.startsWith("请人工协助: ")) {
            String r = s.substring(7);
            if ("请完成页面操作".equals(r)) {
                return "Human Takeover: Please complete the action on page";
            }
            String mapped = EN_MAP.get(r);
            return "Human Takeover: " + (mapped != null ? mapped : r);
        }
        if (s.startsWith("容器 ") && s.length() > 3 && Character.isDigit(s.charAt(3))) {
            return "Container " + s.substring(3);
        }
        if (s.startsWith("已拦截 ") && s.endsWith(" 次")) {
            return "Blocked " + s.substring(4, s.length() - 2).trim() + " times";
        }
        if (s.endsWith(" 次") && Character.isDigit(s.charAt(0))) {
            return s.substring(0, s.length() - 2).trim() + " times";
        }
        if (s.endsWith(" 条") && Character.isDigit(s.charAt(0))) {
            return s.substring(0, s.length() - 2).trim() + " rules";
        }
        if (s.startsWith("已拦截 App 唤端跳转 (共 ") && s.endsWith(" 次)")) {
            return "Blocked external app launch (" + s.substring(16, s.length() - 3).trim() + " total)";
        }
        if (s.startsWith("当前网页请求唤起外部应用「")) {
            return s.replace("当前网页请求唤起外部应用「", "This page wants to open external app \"")
                    .replace("」\n\n目标链接: ", "\"\n\nTarget URL: ");
        }
        if (s.startsWith("无法启动应用: ")) {
            return "Cannot launch app: " + s.substring(8);
        }
        if (s.contains(" · 缓存 ")) {
            return s.replace(" · 缓存 ", " · Cache ");
        }
        if (s.startsWith("上下文窗口: ")) {
            return s.replace("上下文窗口: ", "Context Window: ")
                    .replace("提示词缓存命中: ", "Prompt Cache Hit: ");
        }
        if (s.startsWith("已折叠 ") && s.endsWith(" 条更早历史记录 · 点击加载更多")) {
            String n = s.substring(4, s.length() - 17).trim();
            return n + " earlier messages folded · Tap to load more";
        }
        if (s.endsWith(" 条消息") && s.contains(" · ")) {
            int idx = s.lastIndexOf(" · ");
            String timePart = translateYesterdayPrefix(s.substring(0, idx));
            String countPart = s.substring(idx + 3, s.length() - 4).trim();
            return timePart + " · " + countPart + " msgs";
        }
        if (s.startsWith("昨天 ")) {
            return "Yesterday " + s.substring(3);
        }
        if (s.endsWith(" (当前)")) {
            String base = s.substring(0, s.length() - 5);
            if ("新对话".equals(base)) base = "New Chat";
            return base + " (Current)";
        }
        if (s.startsWith("确定删除对话「") && s.endsWith("」吗？删除后无法恢复。")) {
            String name = s.substring(7, s.length() - 11);
            if ("新对话".equals(name)) name = "New Chat";
            return "Delete chat \"" + name + "\"? This cannot be undone.";
        }
        if (s.startsWith("默认搜索引擎已切换为: ")) {
            return "Default search engine switched to: " + tr(s.substring(12).trim());
        }
        if (s.startsWith("主页已切换为: ")) {
            return "Homepage switched to: " + tr(s.substring(8).trim());
        }
        if (s.startsWith("下载引擎已切换为: ")) {
            return "Download engine switched to: " + tr(s.substring(10).trim());
        }
        if (s.startsWith("界面语言已切换为: ")) {
            return "Language switched to: " + tr(s.substring(10).trim());
        }
        if (s.endsWith(" (标准)")) {
            return s.substring(0, s.length() - 5) + " (Default)";
        }
        if (s.startsWith("已切换模型: ")) {
            return "Switched model: " + s.substring(7);
        }
        if (s.contains(" · 思考:") || s.endsWith(" · 关闭思考")) {
            return s.replace(" · 关闭思考", " · Think:Off")
                    .replace(" · 思考:低", " · Think:Low")
                    .replace(" · 思考:中", " · Think:Med")
                    .replace(" · 思考:高", " · Think:High")
                    .replace(" · 思考:极高", " · Think:Max")
                    .replace(" · 思考:默认", " · Think:Auto");
        }
        if (s.startsWith("接口: ")) {
            return "Endpoint: " + s.substring(4).replace("(默认地址)", "(Default)");
        }
        if (s.startsWith("已装载 ") && s.contains(" 个模型: ")) {
            return s.replace("已装载 ", "Loaded ").replace(" 个模型: ", " models: ").replace(" 等", " etc.");
        }
        if (s.contains(" 个模型: ") && Character.isDigit(s.charAt(0))) {
            return s.replace(" 个模型: ", " models: ").replace(" 等", " etc.");
        }
        if (s.startsWith("连接成功！服务端返回 ") && s.endsWith(" 个可用模型")) {
            String n = s.substring(11, s.length() - 6).trim();
            return "Connected! Server returned " + n + " available models";
        }
        if (s.startsWith("连接测试失败: ")) {
            return "Connection test failed: " + s.substring(8);
        }
        if (s.startsWith("获取模型列表失败: ")) {
            return "Failed to fetch models: " + s.substring(10);
        }
        if (s.startsWith("确定删除自定义供应商「")) {
            return s.replace("确定删除自定义供应商「", "Delete custom provider \"")
                    .replace("」及其已配置的模型列表吗？", "\" and its configured models?");
        }
        if (s.startsWith("已删除供应商: ")) {
            return "Deleted provider: " + s.substring(8);
        }
        if (s.startsWith("已保存供应商: ")) {
            return "Saved provider: " + s.substring(8);
        }
        if (s.startsWith("编辑: ")) {
            return "Edit: " + s.substring(4);
        }
        if (s.startsWith("编辑 ")) {
            return "Edit " + s.substring(3);
        }
        if (s.startsWith("配置 ")) {
            return "Configure " + s.substring(3);
        }
        if (s.startsWith("输入 API Key (")) {
            return "Enter API Key (" + s.substring(12);
        }
        if (s.startsWith("选择要装载的模型 (共 ") && s.endsWith(" 个)")) {
            String n = s.substring(12, s.length() - 3).trim();
            return "Select models to load (" + n + " found)";
        }
        if (s.startsWith("已添加 ") && s.endsWith(" 个模型")) {
            String n = s.substring(4, s.length() - 4).trim();
            return "Added " + n + " models";
        }
        if (s.startsWith("未找到与 \"") && s.endsWith("\" 相关的记录")) {
            return "No records matching \"" + s.substring(6, s.length() - 7) + "\"";
        }
        if (s.startsWith("确定要删除书签「") && s.endsWith("」吗？")) {
            return "Delete bookmark \"" + s.substring(8, s.length() - 3) + "\"?";
        }
        if (s.startsWith("已导入 ") && s.contains(" 条书签")) {
            String rest = s.substring(4);
            int idx = rest.indexOf(" 条书签");
            String added = rest.substring(0, idx).trim();
            String tail = rest.substring(idx + 4);
            if (tail.startsWith("（跳过 ") && tail.endsWith(" 条重复）")) {
                String skipped = tail.substring(4, tail.length() - 5).trim();
                return "Imported " + added + " bookmarks (" + skipped + " duplicates skipped)";
            }
            return "Imported " + added + " bookmarks";
        }
        if (s.startsWith("没有新增书签（") && s.endsWith(" 条与现有书签重复）")) {
            String skipped = s.substring(7, s.length() - 10).trim();
            return "No new bookmarks (" + skipped + " duplicates skipped)";
        }
        if (s.startsWith("已重命名文件夹 (") && s.endsWith(" 条书签)")) {
            String count = s.substring(9, s.length() - 5).trim();
            return "Renamed folder (" + count + " bookmarks)";
        }
        if (s.startsWith("已解散文件夹 (") && s.endsWith(" 条书签)")) {
            String count = s.substring(8, s.length() - 5).trim();
            return "Dissolved folder (" + count + " bookmarks)";
        }
        if (s.startsWith("已删除文件夹及 ") && s.endsWith(" 条书签")) {
            String count = s.substring(8, s.length() - 4).trim();
            return "Deleted folder and " + count + " bookmarks";
        }
        if (s.startsWith("确定解散文件夹「") && s.endsWith("」吗？其中的书签将移至上级或未分类，不会被删除。")) {
            String name = s.substring(8, s.length() - 24);
            return "Dissolve folder \"" + name + "\"? Bookmarks inside will be moved up or uncategorized without being deleted.";
        }
        if (s.startsWith("解散「") && s.endsWith("」后，书签将移至未分类。")) {
            String name = s.substring(3, s.length() - 12);
            return "Dissolving \"" + name + "\" moves its bookmarks to Uncategorized.";
        }
        if (s.startsWith("确定要删除文件夹「") && s.endsWith("」及其中的全部书签吗？此操作无法撤销。")) {
            String name = s.substring(9, s.length() - 20);
            return "Delete folder \"" + name + "\" and all bookmarks inside? This cannot be undone.";
        }
        if (s.startsWith("导入书签失败: ")) {
            return "Failed to import bookmarks: " + s.substring(8);
        }
        if (s.startsWith("导出书签失败: ")) {
            return "Failed to export bookmarks: " + s.substring(8);
        }
        if (s.startsWith("无法拉起系统分享: ")) {
            return "Unable to open share sheet: " + s.substring(10);
        }
        if (s.startsWith("预估大小: ")) {
            return s.replace("预估大小: ", "Estimated Size: ").replace("未知大小", "Unknown size");
        }
        if (s.startsWith("下载引擎: ")) {
            return "Download Engine: " + tr(s.substring(6).trim());
        }
        if (s.startsWith("来源: ")) {
            return "Source: " + s.substring(4);
        }
        if (s.startsWith("确定移除下载记录「") && s.endsWith("」吗？")) {
            return "Remove download record \"" + s.substring(9, s.length() - 3) + "\"?";
        }
        if (s.startsWith("已选择 ") && s.endsWith(" 项")) {
            return "Selected " + s.substring(4, s.length() - 2).trim() + " items";
        }
        if (s.startsWith("确定要删除选中的 ") && s.endsWith(" 条书签吗？此操作无法撤销。")) {
            return "Delete " + s.substring(9, s.length() - 14).trim() + " selected bookmarks? This cannot be undone.";
        }
        if (s.startsWith("已删除 ") && s.endsWith(" 条书签")) {
            return "Deleted " + s.substring(4, s.length() - 4).trim() + " bookmarks";
        }
        if (s.startsWith("将选中的 ") && s.endsWith(" 条书签移至目标文件夹（留空则移至未分类）：")) {
            return "Move " + s.substring(5, s.length() - 22).trim() + " selected bookmarks to folder (leave empty for Uncategorized):";
        }
        if (s.startsWith("已将 ") && s.endsWith(" 条书签移至未分类")) {
            return "Moved " + s.substring(3, s.length() - 9).trim() + " bookmarks to Uncategorized";
        }
        if (s.startsWith("已将 ") && s.contains(" 条书签移至「") && s.endsWith("」")) {
            int idx = s.indexOf(" 条书签移至「");
            String n = s.substring(3, idx).trim();
            String folder = s.substring(idx + 7, s.length() - 1);
            return "Moved " + n + " bookmarks to \"" + folder + "\"";
        }
        if (s.startsWith("确定要删除选中的 ") && s.endsWith(" 条历史浏览记录吗？")) {
            return "Delete " + s.substring(9, s.length() - 10).trim() + " selected history items?";
        }
        if (s.startsWith("已删除 ") && s.endsWith(" 条历史记录")) {
            return "Deleted " + s.substring(4, s.length() - 6).trim() + " history items";
        }
        if (s.startsWith("确定移除选中的 ") && s.endsWith(" 个下载任务吗？")) {
            return "Remove " + s.substring(8, s.length() - 8).trim() + " selected download tasks?";
        }
        if (s.startsWith("已删除 ") && s.endsWith(" 个任务及本地源文件")) {
            return "Deleted " + s.substring(4, s.length() - 10).trim() + " tasks and local files";
        }
        if (s.startsWith("已移除 ") && s.endsWith(" 个下载任务记录")) {
            return "Removed " + s.substring(4, s.length() - 8).trim() + " download records";
        }
        if (s.startsWith("云端上传完成（") && s.endsWith(" 条书签）")) {
            String count = s.substring(7, s.length() - 5).trim();
            return "Cloud upload complete (" + count + " bookmarks)";
        }
        if (s.startsWith("已恢复 ") && s.contains(" 项模块数据")) {
            boolean partialArchiveNote = false;
            String core = s;
            String noteSuffix = "（云端暂无完整包，仅恢复书签）";
            if (core.endsWith(noteSuffix)) {
                partialArchiveNote = true;
                core = core.substring(0, core.length() - noteSuffix.length());
            }
            int modEnd = core.indexOf(" 项模块数据");
            String modCount = core.substring(4, modEnd).trim();
            String tail = core.substring(modEnd + 6);
            StringBuilder en = new StringBuilder("Restored ").append(modCount).append(" modules");
            if (tail.startsWith(" · 新增书签 ")) {
                en.append(" · ").append(tail.substring(8).trim()).append(" new bookmarks");
            } else if (tail.startsWith(" · 书签 ")) {
                en.append(" · ").append(tail.substring(6).trim()).append(" bookmarks");
            }
            if (partialArchiveNote) {
                en.append(" (bookmarks.html only; no full archive on server)");
            }
            return en.toString();
        }
        final String authFailPrefix = "认证失败（HTTP ";
        final String authFailSuffix = "），请检查用户名或应用专用密码";
        if (s.startsWith(authFailPrefix) && s.endsWith(authFailSuffix)) {
            String code = s.substring(authFailPrefix.length(), s.length() - authFailSuffix.length()).trim();
            return "Authentication failed (HTTP " + code + "). Check username or app password.";
        }
        final String davDirErrPrefix = "云端目录尚未创建或服务权限不足（HTTP ";
        final String davErrSuffix = "）";
        if (s.startsWith(davDirErrPrefix) && s.endsWith(davErrSuffix)) {
            String code = s.substring(davDirErrPrefix.length(), s.length() - davErrSuffix.length()).trim();
            return "Remote folder missing or insufficient permissions (HTTP " + code + ")";
        }
        final String davSpaceErrPrefix = "云端存储空间不足或单文件超出限制（HTTP ";
        if (s.startsWith(davSpaceErrPrefix) && s.endsWith(davErrSuffix)) {
            String code = s.substring(davSpaceErrPrefix.length(), s.length() - davErrSuffix.length()).trim();
            return "Insufficient cloud storage or file too large (HTTP " + code + ")";
        }
        final String sizeLimitPrefix = "文件体积超过安全限制（最大 ";
        final String sizeLimitSuffix = " MB）";
        if (s.startsWith(sizeLimitPrefix) && s.endsWith(sizeLimitSuffix)) {
            String mb = s.substring(sizeLimitPrefix.length(), s.length() - sizeLimitSuffix.length()).trim();
            return "File exceeds size limit (max " + mb + " MB)";
        }
        final String exportZipPrefix = "已导出至 Download/";
        if (s.startsWith(exportZipPrefix)) {
            return "Exported to Download/" + s.substring(exportZipPrefix.length());
        }
        final String davPolicyPrefix = "WebDAV 地址被安全策略拦截：";
        if (s.startsWith(davPolicyPrefix)) {
            return "WebDAV URL blocked by security policy: " + s.substring(davPolicyPrefix.length());
        }
        final String tlsVerifyPrefix = "TLS 主机名校验失败：";
        if (s.startsWith(tlsVerifyPrefix)) {
            return "TLS hostname verification failed: " + s.substring(tlsVerifyPrefix.length());
        }
        if (s.startsWith("最近记录：")) {
            String rest = s.substring(5);
            int sep = rest.indexOf(" · ");
            if (sep > 0) {
                return "Last activity: " + rest.substring(0, sep) + " · " + tr(rest.substring(sep + 3));
            }
            return "Last activity: " + rest;
        }
        if (s.startsWith("[") && s.contains("] ")) {
            int close = s.indexOf("] ");
            String rawCat = s.substring(1, close);
            if (isDownloadCategoryLabel(rawCat)) {
                String cat = tr(rawCat);
                return "[" + cat + "] " + translateDownloadStatusRest(s.substring(close + 2));
            }
        }
        int firstDownloadSep = s.indexOf(" · ");
        if (firstDownloadSep > 0) {
            String rawCat = s.substring(0, firstDownloadSep);
            if (isDownloadCategoryLabel(rawCat)) {
                String cat = tr(rawCat);
                return cat + " · " + translateDownloadStatusRest(s.substring(firstDownloadSep + 3));
            }
        }
        if (s.startsWith("已停用 · ") || s.startsWith("[官方核心] ") || s.startsWith("[技能包")
                || s.startsWith("所有网站 · ")) {
            String out = s;
            if (out.startsWith("已停用 · ")) {
                out = "Disabled · " + out.substring(6);
            }
            out = out.replace("[官方核心] ", "[Core] ")
                     .replace("[技能包] ", "[Package] ");
            if (out.contains("[技能包 · ") && out.contains("个文件] ")) {
                out = out.replace("[技能包 · ", "[Package · ").replace("个文件] ", " files] ");
            }
            out = out.replace("所有网站 · ", "All Sites · ");
            return out;
        }
        if (s.startsWith("安装失败: ")) {
            return "Install failed: " + s.substring(6);
        }
        if (s.startsWith("下载失败: ")) {
            return "Download failed: " + s.substring(6);
        }
        if (s.startsWith("保存失败: ")) {
            return "Save failed: " + s.substring(6);
        }
        if (s.startsWith("更新失败: ")) {
            return "Update failed: " + s.substring(6);
        }
        if (s.startsWith("复制失败: ")) {
            return "Copy failed: " + s.substring(6);
        }
        if (s.startsWith("正在拉取脚本: ")) {
            return "Fetching userscript: " + s.substring(8);
        }
        if (s.startsWith("正在多线程下载: ")) {
            return s.replace("正在多线程下载: ", "Multi-thread downloading: ").replace(" · 剩余 ", " · ETA ");
        }
        if (s.startsWith("已恢复下载: ")) return "Resumed download: " + s.substring(7);
        if (s.startsWith("正在重试下载: ")) return "Retrying download: " + s.substring(8);
        if (s.startsWith("已暂停: ")) return "Paused: " + s.substring(5);
        if (s.startsWith("已暂存至下载管理: ")) {
            return s.replace("已暂存至下载管理: ", "Saved for later: ")
                    .replace("\n可在「下载管理」中随时点击下载", "\nTap to start anytime in Downloads");
        }
        if (s.startsWith("已开始内置下载: ")) {
            return s.replace("已开始内置下载: ", "Download started: ")
                    .replace("保存至手机 Download 目录", "Saved to system Download folder")
                    .replace("保存至应用专属 Download 目录（可在下载管理中直接打开或分享）", "Saved to app Download folder");
        }
        if (s.startsWith("已通过系统下载器开始下载: ")) {
            return "Started via System Downloader: " + s.substring(14);
        }
        if (s.startsWith("当前暂不支持下载此协议资源: ")) {
            return "Unsupported download protocol: " + s.substring(15);
        }
        if (s.startsWith("内置下载发起失败: ")) {
            return "Failed to start built-in download: " + s.substring(10);
        }
        if (s.startsWith("未找到下载文件: ")) {
            return "Downloaded file not found: " + s.substring(9);
        }
        if (s.startsWith("系统未找到可打开此类型文件的应用 (") && s.endsWith(")")) {
            return "No app found to open this file (" + s.substring(18);
        }
        if (s.startsWith("无法打开文件: ")) {
            return "Cannot open file: " + s.substring(8);
        }
        if (s.startsWith("存储目录: ")) {
            return "Storage folder: " + s.substring(6);
        }
        if (s.startsWith("选择打开方式: ")) {
            return "Open with: " + s.substring(8);
        }
        if (s.startsWith("规则更新成功！当前活跃规则共 ") && s.endsWith(" 条")) {
            String n = s.substring(15, s.length() - 2).trim();
            return "Rules updated! " + n + " active rules loaded";
        }
        if (s.startsWith("已启用「") && s.endsWith("」")) {
            return "Enabled \"" + s.substring(4, s.length() - 1) + "\"";
        }
        if (s.startsWith("已停用「") && s.endsWith("」")) {
            return "Disabled \"" + s.substring(4, s.length() - 1) + "\"";
        }
        if (s.startsWith("已执行「") && s.endsWith("」")) {
            return "Executed \"" + s.substring(4, s.length() - 1) + "\"";
        }
        if (s.startsWith("已保存「") && s.endsWith("」")) {
            return "Saved \"" + s.substring(4, s.length() - 1) + "\"";
        }
        if (s.startsWith("已删除「") && s.endsWith("」")) {
            return "Deleted \"" + s.substring(4, s.length() - 1) + "\"";
        }
        if (s.startsWith("已成功安装脚本「") && s.endsWith("」")) {
            return "Installed userscript \"" + s.substring(8, s.length() - 1) + "\"";
        }
        if (s.startsWith("编辑「") && s.endsWith("」")) {
            return "Edit \"" + s.substring(3, s.length() - 1) + "\"";
        }
        if (s.startsWith("「") && s.contains("」v") && s.endsWith("，是否更新？")) {
            return "Update \"" + s.substring(1, s.length() - 6).replace("」v", "\" v") + "?";
        }
        if (s.startsWith("「") && s.contains("」不适用于当前页面 (") && s.endsWith(")")) {
            int idx = s.indexOf("」不适用于当前页面 (");
            String name = s.substring(1, idx);
            String scope = tr(s.substring(idx + 11, s.length() - 1));
            return "\"" + name + "\" does not match current page (" + scope + ")";
        }
        if (s.startsWith("确定删除用户脚本「")) {
            return s.replace("确定删除用户脚本「", "Delete userscript \"").replace("」(", "\" (").replace(") 吗？", ")?");
        }
        if (s.startsWith("已启用技能「") && s.endsWith("」")) {
            return "Enabled skill \"" + s.substring(6, s.length() - 1) + "\"";
        }
        if (s.startsWith("已停用技能「") && s.endsWith("」")) {
            return "Disabled skill \"" + s.substring(6, s.length() - 1) + "\"";
        }
        if (s.startsWith("已删除技能「") && s.endsWith("」")) {
            return "Deleted skill \"" + s.substring(6, s.length() - 1) + "\"";
        }
        if (s.startsWith("已导入技能包「") && s.endsWith(" 个文件)")) {
            return s.replace("已导入技能包「", "Imported skill package \"")
                    .replace("」(共 ", "\" (")
                    .replace(" 个文件)", " files)");
        }
        if (s.startsWith("已导入技能「") && s.endsWith("」")) {
            return "Imported skill \"" + s.substring(6, s.length() - 1) + "\"";
        }
        if (s.startsWith("技能「") && s.endsWith("」已保存")) {
            return "Skill \"" + s.substring(3, s.length() - 4) + "\" saved";
        }
        if (s.startsWith("已更新 ")) {
            return "Updated " + s.substring(4);
        }
        if (s.startsWith("确定删除技能")) {
            return s.replace("确定删除技能包「", "Delete skill package \"")
                    .replace("确定删除技能「", "Delete skill \"")
                    .replace(" 及其全部附属文件) 吗？", " and all companion files)?")
                    .replace("」(", "\" (")
                    .replace(") 吗？", ")?");
        }
        if (s.startsWith("确定将「") && s.endsWith("」恢复为初始官方版本吗？你所做的自定义修改将被覆盖。")) {
            return "Reset \"" + s.substring(4, s.length() - 26) + "\" to default? Custom edits will be overwritten.";
        }
        if (s.startsWith("已清除 ") && s.contains(" 类数据")) {
            return s.replace("已清除 ", "Cleared ")
                    .replace(" 类数据 (", " data types (")
                    .replace("清理 ", "removed ")
                    .replace(" 个工作区临时项", " temp workspace items")
                    .replace("工作区无临时残留", "no temp files")
                    .replace("，配置与脚本已保留)", ", configs & scripts kept)");
        }
        if (s.startsWith("已清理 AI 工作区 (") && s.endsWith(" 个临时项，settings.json 与脚本已保留)")) {
            String n = s.substring(12, s.length() - 27).trim();
            return "Cleaned AI workspace (" + n + " temp items removed, configs & scripts kept)";
        }
        if (s.startsWith("已清除所选浏览数据 (") && s.endsWith(" 类)")) {
            return "Cleared selected browsing data (" + s.substring(11, s.length() - 3) + " types)";
        }
        if (s.startsWith("确定关闭除当前页")) {
            return s.replace("确定关闭除当前页及运行中的 AI 标签页以外的其余 ", "Close ")
                    .replace("确定关闭除当前页以外的其余 ", "Close ")
                    .replace(" 个标签页吗？", " other tabs?");
        }
        if (s.startsWith("MCP 服务已启动 (")) {
            return s.replace("MCP 服务已启动 (", "MCP Server started (")
                    .replace("局域网模式", "LAN mode")
                    .replace("本机模式", "Localhost mode");
        }
        if (s.startsWith("MCP 服务已重启 (")) {
            return s.replace("MCP 服务已重启 (", "MCP Server restarted (")
                    .replace("局域网模式", "LAN mode")
                    .replace("本机模式", "Localhost mode");
        }
        if (s.startsWith("本地端口 ") && s.endsWith(" · 后台多容器保活中")) {
            return s.replace("本地端口 ", "Local port ")
                    .replace(" · 后台多容器保活中", " · Multi-container keep-alive");
        }
        if (s.startsWith("MCP :") && s.endsWith(" 条保活规则活跃")) {
            return s.replace("MCP :", "MCP :")
                    .replace(" 运行中 · ", " running · ")
                    .replace(" 条保活规则活跃", " keep-alive rules active");
        }
        if (s.startsWith("MCP + 远程中继在线 · 端口 ")) {
            return s.replace("MCP + 远程中继在线 · 端口 ", "MCP + Remote Relay Online · Port ")
                    .replace(" 条保活规则", " keep-alive rules");
        }
        if (s.startsWith("MCP :") && s.contains("远程中继重连中")) {
            return s.replace(" 在线 · 远程中继重连中 · ", " online · Relay reconnecting · ")
                    .replace(" 条规则", " rules");
        }
        if (s.startsWith("已复制") && s.endsWith("到剪贴板")) {
            return "Copied to clipboard";
        }
        return s;
    }

    private static String translateDownloadStatusRest(String rest) {
        return rest.replace("待下载 · ", "Saved · ")
                   .replace(" · 点击开始下载", " · Tap to start")
                   .replace("正在下载 ", "Downloading ")
                   .replace("已暂停 · ", "Paused · ")
                   .replace("排队等待下载...", "Queued...")
                   .replace("下载失败 · ", "Failed · ")
                   .replace("已完成 · ", "Completed · ")
                   .replace("未知大小", "Unknown size");
    }

    private static boolean isDownloadCategoryLabel(String cat) {
        return "全部".equals(cat) || "安装包".equals(cat) || "压缩包".equals(cat)
            || "文档".equals(cat) || "图片".equals(cat) || "视频".equals(cat)
            || "音频".equals(cat) || "其它".equals(cat);
    }

    private static String translateYesterdayPrefix(String t) {
        if (t != null && t.startsWith("昨天 ")) {
            return "Yesterday " + t.substring(3);
        }
        return t;
    }

    private static void initDictionary() {
        // Common actions & buttons
        EN_MAP.put("确定", "OK");
        EN_MAP.put("取消", "Cancel");
        EN_MAP.put("保存", "Save");
        EN_MAP.put("删除", "Delete");
        EN_MAP.put("关闭", "Close");
        EN_MAP.put("添加", "Add");
        EN_MAP.put("更新", "Update");
        EN_MAP.put("安装", "Install");
        EN_MAP.put("重置", "Reset");
        EN_MAP.put("选择", "Select");
        EN_MAP.put("下一步", "Next");
        EN_MAP.put("分享", "Share");
        EN_MAP.put("发送", "Send");
        EN_MAP.put("停止", "Stop");
        EN_MAP.put("继续", "Resume");
        EN_MAP.put("丢弃", "Discard");
        EN_MAP.put("先收起", "Save for Later");
        EN_MAP.put("立即下载", "Download Now");
        EN_MAP.put("立即更新", "Update Now");
        EN_MAP.put("稍后再说", "Later");
        EN_MAP.put("立即清理", "Clean Now");
        EN_MAP.put("立即清除", "Clear Now");
        EN_MAP.put("清空全部", "Clear All");
        EN_MAP.put("全部关闭", "Close All");
        EN_MAP.put("全部展开", "Expand All");

        // Language & Settings
        EN_MAP.put("界面语言", "Language");
        EN_MAP.put("选择界面语言", "Select Language");
        EN_MAP.put("跟随系统", "Follow System");
        EN_MAP.put("简体中文", "简体中文");
        EN_MAP.put("English", "English");
        EN_MAP.put("设置", "Settings");
        EN_MAP.put("功能", "Menu");
        EN_MAP.put("菜单", "Menu");
        EN_MAP.put("工具箱", "Toolbox");
        EN_MAP.put("菜单 ⇄", "Menu ⇄");
        EN_MAP.put("工具箱 ⇄", "Toolbox ⇄");
        EN_MAP.put("浏览与智能体", "Browsing & AI Agent");
        EN_MAP.put("通用与搜索", "General & Search");
        EN_MAP.put("AI 与自动化", "AI & Automation");
        EN_MAP.put("防护与扩展", "Protection & Extensions");
        EN_MAP.put("系统与关于", "System & About");
        EN_MAP.put("隐私与高级", "Privacy & Advanced");
        EN_MAP.put("关于 Acid Browser", "About Acid Browser");
        EN_MAP.put("关于", "About");
        EN_MAP.put("地址栏与启动", "Address Bar & Startup");
        EN_MAP.put("默认搜索引擎", "Search Engine");
        EN_MAP.put("选择默认搜索引擎", "Select Search Engine");
        EN_MAP.put("自定义搜索引擎", "Custom Search Engine");
        EN_MAP.put("自定义搜索引擎地址", "Custom Search URL");
        EN_MAP.put("自定义搜索 URL 不能为空", "Custom search URL cannot be empty");
        EN_MAP.put("已保存自定义搜索引擎", "Custom search engine saved");
        EN_MAP.put("百度 (Baidu)", "Baidu");
        EN_MAP.put("必应 (Bing)", "Bing");
        EN_MAP.put("自定义", "Custom");
        EN_MAP.put("主页设置", "Homepage");
        EN_MAP.put("选择主页类型", "Select Homepage");
        EN_MAP.put("Acid 默认首页", "Acid Default Home");
        EN_MAP.put("空白页 (about:blank)", "Blank Page (about:blank)");
        EN_MAP.put("自定义网址", "Custom URL");
        EN_MAP.put("自定义主页网址", "Custom Homepage URL");
        EN_MAP.put("主页网址", "Homepage URL");
        EN_MAP.put("主页网址不能为空", "Homepage URL cannot be empty");
        EN_MAP.put("已保存自定义主页", "Custom homepage saved");
        EN_MAP.put("保留上次未关闭的标签页", "Restore Tabs on Startup");
        EN_MAP.put("已开启保留未关闭标签页", "Restore tabs on startup enabled");
        EN_MAP.put("已关闭保留未关闭标签页", "Restore tabs on startup disabled");
        EN_MAP.put("下载引擎", "Download Engine");
        EN_MAP.put("选择默认下载引擎", "Select Download Engine");
        EN_MAP.put("内置下载器", "Built-in Downloader");
        EN_MAP.put("系统下载器", "System Downloader");
        EN_MAP.put("显示与排版", "Display & Typography");
        EN_MAP.put("网页字体大小", "Webpage Font Size");
        EN_MAP.put("实时效果预览", "Live Preview");
        EN_MAP.put("Acid Browser · 网页排版预览", "Acid Browser · Webpage Typography Preview");
        EN_MAP.put("发布于今天 · 阅读约 3 分钟 · 评论 12", "Published today · 3 min read · 12 comments");
        EN_MAP.put("字号调节", "Scale Adjustment");
        EN_MAP.put("全局网页缩放", "Global Web Text Scale");
        EN_MAP.put("100% 标准", "100% Default");
        EN_MAP.put("恢复默认 (100%)", "Reset (100%)");
        EN_MAP.put("已恢复默认网页字号 (100%)", "Webpage font size reset to default (100%)");
        EN_MAP.put("浏览数据管理", "Browsing Data");
        EN_MAP.put("清除浏览数据", "Clear Browsing Data");
        EN_MAP.put("退出时自动清理", "Clear Data on Exit");
        EN_MAP.put("历史浏览记录", "Browsing History");
        EN_MAP.put("请至少勾选一项要清除的数据", "Please select at least one item to clear");

        // AI & Automation settings
        EN_MAP.put("智能体与模型", "Agent & Models");
        EN_MAP.put("模型配置", "Model Configuration");
        EN_MAP.put("打开 Agent 对话窗", "Open Agent Chat");
        EN_MAP.put("远程网关与沙盒存储", "Remote Gateway & Sandbox");
        EN_MAP.put("MCP 运行中", "MCP Running");
        EN_MAP.put("运行中", "Running");
        EN_MAP.put("已停止", "Stopped");
        EN_MAP.put("已开启", "Enabled");
        EN_MAP.put("已暂停", "Paused");
        EN_MAP.put("清理 AI 工作区文件", "Clean AI Workspace Temp Files");
        EN_MAP.put("清理 AI 工作区", "Clean AI Workspace");
        EN_MAP.put("AI 工作区当前无临时残留 (settings.json 与脚本已安全保留)", "No temporary files in AI workspace (configs & scripts preserved)");

        // Protection & Extensions
        EN_MAP.put("内容净化与脚本引擎", "Content Filtering & Scripts");
        EN_MAP.put("广告拦截", "AdBlock");
        EN_MAP.put("脚本管理", "Userscripts");
        EN_MAP.put("技能管理 (Skills)", "Skills");
        EN_MAP.put("技能管理", "Skills");

        // Privacy & Advanced
        EN_MAP.put("隐私与省流", "Privacy & Data Saving");
        EN_MAP.put("不跟踪 (DNT)", "Do Not Track (DNT)");
        EN_MAP.put("无图省流模式", "Block Images (Data Saver)");
        EN_MAP.put("开发者与配置同步", "Developer & Config Sync");
        EN_MAP.put("网页远程调试", "WebView Remote Debugging");
        EN_MAP.put("配置文件", "Config File");
        EN_MAP.put("已关闭网页远程调试", "Disabled WebView Remote Debugging");
        EN_MAP.put("已开启无图省流模式", "Enabled Block Images mode");
        EN_MAP.put("已恢复正常图片加载", "Restored image loading");

        // Main Menu Tiles & Browser Mode Toasts
        EN_MAP.put("日间模式", "Light Mode");
        EN_MAP.put("夜间模式", "Dark Mode");
        EN_MAP.put("无痕模式", "Incognito");
        EN_MAP.put("书签收藏", "Bookmarks");
        EN_MAP.put("历史浏览", "History");
        EN_MAP.put("电脑模式", "Desktop Site");
        EN_MAP.put("手机模式", "Mobile Site");
        EN_MAP.put("下载管理", "Downloads");
        EN_MAP.put("全屏模式", "Fullscreen");
        EN_MAP.put("已切换为电脑端视口 (1280px)", "Switched to Desktop viewport (1280px)");
        EN_MAP.put("已切换为移动端视口", "Switched to Mobile viewport");
        EN_MAP.put("已开启无痕模式 (禁用历史记录、表单保存与磁盘缓存)", "Incognito enabled (history & cache disabled)");
        EN_MAP.put("已退出无痕模式 (已自动清理临时缓存与会话 Cookie)", "Incognito exited (session cache & cookies cleared)");
        EN_MAP.put("已开启全屏模式 (按返回键或点右下角退出)", "Fullscreen enabled (press Back or tap bottom-right to exit)");
        EN_MAP.put("已退出全屏模式", "Fullscreen exited");
        EN_MAP.put("MCP 服务已停止 (3090 端口已释放)", "MCP Server stopped (port 3090 released)");
        EN_MAP.put("搜索或输入网址...", "Search or enter URL...");
        EN_MAP.put("无痕模式 · 搜索或输入网址...", "Incognito · Search or enter URL...");
        EN_MAP.put("允许打开第三方应用？", "Open External App?");
        EN_MAP.put("Agent 仍在后台继续操作原标签页", "Agent continues running in the background tab");
        EN_MAP.put("该标签页正在被 Agent 使用，无法关闭。", "This tab is currently in use by Agent and cannot be closed.");

        // Takeover & Overlay
        EN_MAP.put("AI 请求接管", "AI Takeover Requested");
        EN_MAP.put("交还AI", "Return to AI");
        EN_MAP.put("点此接管", "Take Over");
        EN_MAP.put("点击查看", "View Tab");
        EN_MAP.put("自动化运行中 · 页面触控已锁定", "Agent running · Touch locked");
        EN_MAP.put("后台自动化进行中 · 当前页可自由浏览", "Agent running in background · Free to browse");
        EN_MAP.put("Agent 运行中 · 正在思考准备...", "Agent running · Preparing...");
        EN_MAP.put("查看对话", "View Chat");
        EN_MAP.put("正在准备参数...", "Preparing arguments...");
        EN_MAP.put("正在生成调用参数...", "Streaming tool arguments...");
        EN_MAP.put("[流式传输中断]", "[Stream interrupted]");
        EN_MAP.put("用户主动接管", "User took over manually");
        EN_MAP.put("需要人工协助完成当前页面操作（如登录或验证码）", "Manual action required on page (e.g. login or CAPTCHA)");
        EN_MAP.put("思考中...", "Thinking...");
        EN_MAP.put("正在回答...", "Replying...");
        EN_MAP.put("[AI LOCK] AI 正在操作此网页，如需手动操作请点击顶部 [点此接管]", "[AI LOCK] Agent is controlling this page. Tap [Take Over] at top for manual control.");
        EN_MAP.put("Agent正在操作此页面", "Agent is controlling this page");
        EN_MAP.put("请保持浏览器在前台或小窗。", "Please keep the browser in foreground.");
        EN_MAP.put("切换标签页不影响Agent继续运行。", "Switching tabs will not interrupt the Agent.");
        EN_MAP.put("● 点击关闭遮罩提示 ●", "● Tap to dismiss overlay hint ●");

        // Agent Floating View & Sessions
        EN_MAP.put("新对话", "New Chat");
        EN_MAP.put("会话", "Chats");
        EN_MAP.put("历史会话", "Chat History");
        EN_MAP.put("新建对话", "New Chat");
        EN_MAP.put("删除对话记录", "Delete Chat");
        EN_MAP.put("已删除对话", "Chat deleted");
        EN_MAP.put("💡 帮我下载网盘里的这个文件", "💡 Download this file from the cloud drive");
        EN_MAP.put("💡 帮我做一个贪吃蛇游戏并直接展示在页面上", "💡 Build a Snake game and display it on the page");
        EN_MAP.put("💡 帮我去掉当前页面上的广告", "💡 Remove ads on the current page");
        EN_MAP.put("💡 帮我下载当前页面上的媒体内容", "💡 Download media from the current page");
        EN_MAP.put("执行中", "Running");
        EN_MAP.put("失败", "Failed");
        EN_MAP.put("完成", "Done");
        EN_MAP.put("正在执行...", "Running...");
        EN_MAP.put("[任务已由用户手动停止]", "[Task stopped by user]");
        EN_MAP.put("[用户接管，任务等待]", "[Paused for user takeover]");
        EN_MAP.put("[已收到新指令]", "[New instruction received]");
        EN_MAP.put("[执行结束]", "[Execution finished]");
        EN_MAP.put("[思考结束]", "[Thinking finished]");
        EN_MAP.put("[回答结束]", "[Reply finished]");
        EN_MAP.put("Agent 正在运行中，请先点击停止按钮中断当前任务。", "Agent is already running. Please tap Stop to interrupt the current task first.");
        EN_MAP.put("尚未装载任何可用模型！请点击浏览器右下角 [功能 -> 模型配置] 添加供应商与模型。", "No model loaded! Tap [Menu -> Model Configuration] at bottom-right to add a provider and model.");
        EN_MAP.put("等待人工接管协助", "Waiting for human takeover");
        EN_MAP.put("已停止当前 Agent 任务", "Stopped current Agent task");
        EN_MAP.put("请输入要让 Agent 执行的任务指令", "Please enter a task for the Agent");
        EN_MAP.put("已复制回答内容到剪贴板", "Copied reply to clipboard");
        EN_MAP.put("已复制代码块到剪贴板", "Copied code block to clipboard");
        EN_MAP.put("已复制表格 Markdown 到剪贴板", "Copied Markdown table to clipboard");

        // Model Selector & Provider Config
        EN_MAP.put("选择模型", "Select Model");
        EN_MAP.put("● 待填 API Key", "● API Key Required");
        EN_MAP.put("添加供应商", "Add Provider");
        EN_MAP.put("内置目录", "Preset");
        EN_MAP.put("测试中...", "Testing...");
        EN_MAP.put("删除供应商", "Delete Provider");
        EN_MAP.put("添加模型供应商", "Add Model Provider");
        EN_MAP.put("创建自定义供应商", "Create Custom Provider");
        EN_MAP.put("显示密钥", "Show Key");
        EN_MAP.put("恢复默认模型", "Restore Defaults");
        EN_MAP.put("已恢复预设模型目录", "Restored preset models");
        EN_MAP.put("供应商名称不能为空", "Provider name cannot be empty");
        EN_MAP.put("+ 手动添加", "+ Add Manually");
        EN_MAP.put("获取中...", "Fetching...");
        EN_MAP.put("接口未返回任何可用模型", "Endpoint returned no available models");
        EN_MAP.put("手动添加模型", "Add Model Manually");
        EN_MAP.put("模型 ID 不能为空", "Model ID cannot be empty");
        EN_MAP.put("该模型 ID 已存在", "Model ID already exists");
        EN_MAP.put("添加所选", "Add Selected");
        EN_MAP.put("关闭思考", "Think:Off");
        EN_MAP.put("思考:低", "Think:Low");
        EN_MAP.put("思考:中", "Think:Med");
        EN_MAP.put("思考:高", "Think:High");
        EN_MAP.put("思考:极高", "Think:Max");
        EN_MAP.put("思考:默认", "Think:Auto");
        EN_MAP.put("未装载模型 · 请在功能-模型配置中添加", "No Model · Add in Menu -> Models");

        // Tabs Overview
        EN_MAP.put("其余标签页正在执行 AI 自动化任务，已受保护", "Other tabs are running AI tasks and are protected");
        EN_MAP.put("当前没有其他标签页可关闭", "No other tabs to close");
        EN_MAP.put("关闭其他标签页", "Close Other Tabs");
        EN_MAP.put("已关闭其余闲置标签页（AI 标签页已保留）", "Closed idle tabs (AI tab kept)");
        EN_MAP.put("已关闭其余标签页", "Closed other tabs");
        EN_MAP.put("● AI操作中", "● AI Active");
        EN_MAP.put("空白页面", "Blank Page");

        // Bookmarks & History
        EN_MAP.put("书签与历史", "Bookmarks & History");
        EN_MAP.put("收藏当前页", "Bookmark Page");
        EN_MAP.put("已收藏当前网页", "Page bookmarked");
        EN_MAP.put("清空历史", "Clear History");
        EN_MAP.put("暂无书签收藏", "No bookmarks yet");
        EN_MAP.put("暂无历史浏览记录", "No browsing history yet");
        EN_MAP.put("全选", "Select All");
        EN_MAP.put("取消全选", "Deselect All");
        EN_MAP.put("批量选择", "Select Multiple");
        EN_MAP.put("移至文件夹", "Move to...");
        EN_MAP.put("批量移至文件夹", "Move Bookmarks");
        EN_MAP.put("移动", "Move");
        EN_MAP.put("批量删除书签", "Delete Bookmarks");
        EN_MAP.put("批量删除历史", "Delete History");
        EN_MAP.put("删除此条记录", "Delete Record");
        EN_MAP.put("已删除历史记录", "History item deleted");
        EN_MAP.put("管理 / 清空", "Manage / Clear");
        EN_MAP.put("历史操作", "History Actions");
        EN_MAP.put("清空全部历史", "Clear All History");
        EN_MAP.put("新标签页打开", "Open in New Tab");
        EN_MAP.put("后台打开", "Open in Background Tab");
        EN_MAP.put("已在后台打开新标签", "Opened in background tab");
        EN_MAP.put("编辑书签", "Edit Bookmark");
        EN_MAP.put("删除书签", "Delete Bookmark");
        EN_MAP.put("添加到书签", "Add to Bookmarks");
        EN_MAP.put("已添加至书签收藏", "Added to bookmarks");
        EN_MAP.put("网址不能为空", "URL cannot be empty");
        EN_MAP.put("书签已更新", "Bookmark updated");
        EN_MAP.put("已删除书签", "Bookmark deleted");
        EN_MAP.put("清空历史记录", "Clear Browsing History");
        EN_MAP.put("确定要清空全部历史浏览记录吗？此操作无法撤销。", "Clear all browsing history? This cannot be undone.");
        EN_MAP.put("已清空历史浏览记录", "Browsing history cleared");
        EN_MAP.put("收藏 / 管理", "Bookmark / Manage");
        EN_MAP.put("添加 / 导入", "Add / Import");
        EN_MAP.put("书签操作", "Bookmark Actions");
        EN_MAP.put("手动添加书签", "Add Bookmark");
        EN_MAP.put("添加书签", "Add Bookmark");
        EN_MAP.put("未分类", "Uncategorized");
        EN_MAP.put("管理", "Manage");
        EN_MAP.put("重命名文件夹", "Rename Folder");
        EN_MAP.put("文件夹名称", "Folder Name");
        EN_MAP.put("文件夹名称不能为空", "Folder name cannot be empty");
        EN_MAP.put("解散", "Dissolve");
        EN_MAP.put("删除文件夹及书签", "Delete Folder & Bookmarks");
        EN_MAP.put("选择书签文件 (.html / .json)", "Select Bookmark File (.html / .json)");
        EN_MAP.put("书签导出成功", "Bookmarks Exported");
        EN_MAP.put("分享文件", "Share File");
        EN_MAP.put("已导出 ", "Exported ");
        EN_MAP.put(" 条书签至：", " bookmarks to:");
        EN_MAP.put("分享书签文件", "Share Bookmark File");
        EN_MAP.put("当前没有可导出的书签", "No bookmarks to export");
        EN_MAP.put("文件内容为空", "File is empty");
        EN_MAP.put("未在文件中识别到有效的书签记录", "No valid bookmarks found in file");
        EN_MAP.put("未在 JSON 文件中找到有效书签", "No valid bookmarks found in JSON file");
        EN_MAP.put("无法读取不受支持的文件路径", "Cannot read unsupported file path");
        EN_MAP.put("无法打开选中的书签文件", "Unable to open selected bookmark file");
        EN_MAP.put("文件过大（超过 16 MB 上限）", "File is too large (exceeds 16 MB limit)");
        EN_MAP.put("未找到可用的文件选择器", "No file picker found");
        EN_MAP.put("请输入有效的网址", "Please enter a valid URL");

        // Downloads & Download Confirm
        EN_MAP.put("全部", "All");
        EN_MAP.put("安装包", "APK");
        EN_MAP.put("压缩包", "Archive");
        EN_MAP.put("文档", "Docs");
        EN_MAP.put("图片", "Image");
        EN_MAP.put("视频", "Video");
        EN_MAP.put("音频", "Audio");
        EN_MAP.put("其它", "Other");
        EN_MAP.put("打开目录", "Open Folder");
        EN_MAP.put("暂无下载任务记录", "No download tasks yet");
        EN_MAP.put("开始下载", "Start Download");
        EN_MAP.put("暂停下载", "Pause Download");
        EN_MAP.put("继续下载", "Resume Download");
        EN_MAP.put("继续/重试下载", "Resume / Retry");
        EN_MAP.put("打开文件", "Open File");
        EN_MAP.put("其他应用打开", "Open With...");
        EN_MAP.put("打开所在目录", "Open Containing Folder");
        EN_MAP.put("复制下载链接", "Copy Download Link");
        EN_MAP.put("重新下载", "Redownload");
        EN_MAP.put("删除任务", "Delete Task");
        EN_MAP.put("同时删除本地已下载的源文件", "Also delete downloaded file from disk");
        EN_MAP.put("删除下载任务", "Delete Download Task");
        EN_MAP.put("批量删除下载任务", "Delete Download Tasks");
        EN_MAP.put("管理 / 目录", "Manage / Folder");
        EN_MAP.put("下载操作", "Download Actions");
        EN_MAP.put("打开下载目录", "Open Download Folder");
        EN_MAP.put("已删除任务及本地源文件", "Deleted task and local file");
        EN_MAP.put("已移除下载任务记录", "Removed download record");
        EN_MAP.put("新建下载", "New Download");
        EN_MAP.put("保存目录: /Download/", "Folder: /Download/");
        EN_MAP.put("浏览目录", "Browse");
        EN_MAP.put("复制链接", "Copy Link");
        EN_MAP.put("已复制到剪贴板", "Copied to clipboard");
        EN_MAP.put("系统下载器不可用，自动转为内置下载", "System downloader unavailable, switched to built-in downloader");

        // AdBlock Sheet
        EN_MAP.put("防护已开启", "Protection Active");
        EN_MAP.put("防护已暂停", "Protection Paused");
        EN_MAP.put("广告拦截已开启", "AdBlock enabled");
        EN_MAP.put("广告拦截已暂停", "AdBlock paused");
        EN_MAP.put("累计已拦截请求: ", "Total Blocked Requests: ");
        EN_MAP.put("内置规则", "Built-in");
        EN_MAP.put("订阅规则", "Subscribed");
        EN_MAP.put("自定义规则", "Custom");
        EN_MAP.put("阻止调用第三方 APP", "Block External App Launches");
        EN_MAP.put("完全拦截", "Block All");
        EN_MAP.put("弹窗询问", "Ask First");
        EN_MAP.put("完全不拦截", "Allow All");
        EN_MAP.put(
            "当前为「一级：完全拦截」—— 严禁网页自动拉起任何外部应用，强制留在浏览器内浏览。\n注：当 AI Agent 处于运行接管状态时，将自动临时锁定为「完全拦截」，任务结束后恢复您的设置。",
            "Current: Level 1 (Block All) — Prevents web pages from launching any external apps and keeps browsing inside Acid Browser.\nNote: Automatically locked to \"Block All\" while AI Agent is active, and restored when finished."
        );
        EN_MAP.put(
            "当前为「二级：弹窗询问」—— 当网页试图打开外部应用时，弹出小窗口询问，由您选择「确定」或「取消」。\n注：当 AI Agent 处于运行接管状态时，将自动临时锁定为「完全拦截」，任务结束后恢复您的设置。",
            "Current: Level 2 (Ask First) — Prompts for confirmation whenever a web page attempts to open an external app.\nNote: Automatically locked to \"Block All\" while AI Agent is active, and restored when finished."
        );
        EN_MAP.put(
            "当前为「三级：完全不拦截」—— 允许网页直接唤起手机上已安装的第三方客户端。\n注：当 AI Agent 处于运行接管状态时，将自动临时锁定为「完全拦截」，任务结束后恢复您的设置。",
            "Current: Level 3 (Allow All) — Allows web pages to directly launch installed third-party apps.\nNote: Automatically locked to \"Block All\" while AI Agent is active, and restored when finished."
        );
        EN_MAP.put("在线规则订阅", "Filter Subscription");
        EN_MAP.put("请输入有效的订阅规则 URL", "Please enter a valid subscription URL");
        EN_MAP.put("自定义拦截规则", "Custom Filter Rules");
        EN_MAP.put("自定义拦截规则已保存生效", "Custom rules saved and applied");

        // Userscripts Sheet
        EN_MAP.put("导入脚本", "Import");
        EN_MAP.put("手动导入", "Manual Import");
        EN_MAP.put("所有网站", "All Sites");
        EN_MAP.put("在当前页运行一次", "Run Once on Current Page");
        EN_MAP.put("在当前页运行", "Run on Page");
        EN_MAP.put("编辑源码", "Edit Source");
        EN_MAP.put("检查更新", "Check Update");
        EN_MAP.put("检查中...", "Checking...");
        EN_MAP.put("查看脚本详情", "Script Details");
        EN_MAP.put("停用脚本", "Disable Script");
        EN_MAP.put("启用脚本", "Enable Script");
        EN_MAP.put("删除脚本", "Delete Script");
        EN_MAP.put("基本信息", "Script Info");
        EN_MAP.put("源码预览", "Source Preview");
        EN_MAP.put("无法读取脚本文件", "Unable to read script file");
        EN_MAP.put("脚本源码", "Script Source");
        EN_MAP.put("脚本内容不能为空", "Script content cannot be empty");
        EN_MAP.put("缺少 ==UserScript== 元数据块", "Missing ==UserScript== metadata header");
        EN_MAP.put("该脚本未声明 @updateURL / @downloadURL", "No @updateURL / @downloadURL declared in script");
        EN_MAP.put("正在检查更新...", "Checking for updates...");
        EN_MAP.put("检查更新失败，请检查网络或更新源", "Update check failed. Check network or update URL.");
        EN_MAP.put("检查更新失败", "Update check failed");
        EN_MAP.put("发现新版本", "Update Available");
        EN_MAP.put("导入用户脚本", "Import Userscript");
        EN_MAP.put("请输入脚本链接或源码", "Please enter a script URL or source code");
        EN_MAP.put("未检测到有效 URL 或 ==UserScript== 元数据头", "No valid URL or ==UserScript== header detected");
        EN_MAP.put("获取脚本失败，内容为空", "Failed to fetch script: empty content");
        EN_MAP.put("获取脚本失败，请检查网络连接", "Failed to fetch script: check network");
        EN_MAP.put("安装用户脚本", "Install Userscript");

        // Skills Sheet
        EN_MAP.put("添加技能", "Add Skill");
        EN_MAP.put("查看技能详情", "Skill Details");
        EN_MAP.put("停用技能", "Disable Skill");
        EN_MAP.put("启用技能", "Enable Skill");
        EN_MAP.put("重置为官方默认", "Reset to Default");
        EN_MAP.put("重置默认", "Reset");
        EN_MAP.put("删除技能", "Delete Skill");
        EN_MAP.put("技能元数据", "Skill Metadata");
        EN_MAP.put("复制全文", "Copy Full Text");
        EN_MAP.put("已复制技能 Markdown 全文", "Copied skill Markdown to clipboard");
        EN_MAP.put("编辑修改", "Edit Skill");
        EN_MAP.put("附属文件路径", "Companion File Path");
        EN_MAP.put("文件内容", "File Content");
        EN_MAP.put("复制内容", "Copy Content");
        EN_MAP.put("已复制附属文件内容", "Copied companion file content");
        EN_MAP.put("编辑文件", "Edit File");
        EN_MAP.put("编辑文件内容...", "Edit file content...");
        EN_MAP.put("重置内置技能", "Reset Built-in Skill");
        EN_MAP.put("已重置为官方默认版本", "Reset to default version");
        EN_MAP.put("重置失败", "Reset failed");
        EN_MAP.put("删除失败", "Delete failed");
        EN_MAP.put("保存技能失败", "Failed to save skill");
        EN_MAP.put("保存失败", "Save failed");
        EN_MAP.put("添加或导入技能", "Add or Import Skill");
        EN_MAP.put("请输入有效的 GitHub 或技能文件链接", "Please enter a valid GitHub or skill URL");
        EN_MAP.put("正在从远程拉取技能及附属文件...", "Fetching skill and companion files...");
        EN_MAP.put("内容不能为空", "Content cannot be empty");
        EN_MAP.put("技能名不能为空", "Skill name cannot be empty");
        EN_MAP.put("保存修改", "Save Changes");

        // MCP Sheet
        EN_MAP.put("MCP 服务", "MCP Server");
        EN_MAP.put("MCP 服务运行中", "MCP Server Running");
        EN_MAP.put("MCP 服务已停止", "MCP Server Stopped");
        EN_MAP.put("连接地址", "Endpoints");
        EN_MAP.put("本机地址", "Localhost Endpoint");
        EN_MAP.put("局域网地址", "LAN Endpoint");
        EN_MAP.put("未启动", "Stopped");
        EN_MAP.put("未就绪", "Not Ready");
        EN_MAP.put("服务端口", "Port");
        EN_MAP.put("当前未检测到局域网 IP，请确认已连接 Wi-Fi", "No LAN IP detected. Please check your Wi-Fi connection.");
        EN_MAP.put("新令牌已生成并复制到剪贴板", "New token generated and copied to clipboard");
        EN_MAP.put("网络访问控制", "Network Access");
        EN_MAP.put("已允许局域网连接，建议开启上方令牌认证以保安全", "LAN access enabled. Keeping token auth enabled is recommended.");
        EN_MAP.put("已允许局域网连接", "LAN access enabled");
        EN_MAP.put("已限制仅本机回环访问", "Restricted to localhost (127.0.0.1) only");
        EN_MAP.put("Veil MCP 服务运行中", "Veil MCP Service Running");
        EN_MAP.put("Veil 后台保活运行中", "Veil Background Keep-Alive Running");
        EN_MAP.put("停止 MCP", "Stop MCP");
        EN_MAP.put("后台保活与 MCP 服务", "Background Keep-Alive & MCP Service");
        EN_MAP.put("用于 MCP 本地网关及锁屏/后台多容器保活心跳", "Keeps local MCP gateway and multi-container heartbeats alive in background");
        EN_MAP.put("未授予通知权限，保活通知将不显示（MCP 服务仍正常运行）", "Notification permission denied; keep-alive notification hidden (MCP still running)");

        // About & Begging Sheet
        EN_MAP.put("乞讨", "Donate");
        EN_MAP.put("开发者与开源仓库", "Developer & Repository");
        EN_MAP.put("开发者", "Developer");
        EN_MAP.put("GitHub 开源仓库", "GitHub Repository");
        EN_MAP.put("内核简介", "Architecture");
        EN_MAP.put("此为作者的乞讨页面，您可以付款但是您得不到任何好处！",
            "This is the author's begging page — you can pay, but you will get nothing in return!");
        EN_MAP.put("微信", "WeChat Pay");
        EN_MAP.put("支付宝", "Alipay");
        EN_MAP.put("推荐使用支付宝", "Alipay Recommended");
        EN_MAP.put("推荐使用微信支付", "WeChat Pay Recommended");
        EN_MAP.put("打开支付宝 [扫一扫]", "Scan with Alipay");
        EN_MAP.put("微信扫一扫向作者付款", "Scan with WeChat to pay author");
        EN_MAP.put("以后都隐藏乞讨按钮", "Hide This Button Forever");
        EN_MAP.put("已隐藏乞讨按钮", "Donate button hidden");
        EN_MAP.put("更新说明", "Release Notes");
        EN_MAP.put("修复已知问题，提升稳定性与浏览体验", "Bug fixes and stability improvements");
        EN_MAP.put("检查更新失败，请访问 GitHub Releases 查看", "Update check failed. Please check GitHub Releases.");

        // Element Context Menu & JS Dialogs
        EN_MAP.put("拨打电话", "Call Number");
        EN_MAP.put("无法拨打电话", "Cannot place call");
        EN_MAP.put("复制号码", "Copy Number");
        EN_MAP.put("号码已复制", "Phone number copied");
        EN_MAP.put("发送邮件", "Send Email");
        EN_MAP.put("无法发送邮件", "Cannot send email");
        EN_MAP.put("复制邮箱", "Copy Email");
        EN_MAP.put("邮箱已复制", "Email copied");
        EN_MAP.put("查看图片", "View Image");
        EN_MAP.put("下载图片", "Download Image");
        EN_MAP.put("链接已复制", "Link copied");
        EN_MAP.put("复制图片链接", "Copy Image Link");
        EN_MAP.put("图片链接已复制", "Image link copied");
        EN_MAP.put("分享链接", "Share Link");
        EN_MAP.put("分享图片", "Share Image");
        EN_MAP.put("无法发起分享", "Cannot share");
        EN_MAP.put("网页提示", "Page Alert");
        EN_MAP.put("网页确认", "Page Confirm");
        EN_MAP.put("网页输入", "Page Prompt");

        // Agent Chat Attachments
        EN_MAP.put("正在读取附件...", "Importing attachments...");
        EN_MAP.put("正在导入所选附件，请稍候...", "Importing selected attachments, please wait...");
        EN_MAP.put("任务执行或接管中，暂不支持添加新附件", "Cannot attach files while Agent is running or paused for takeover");
        EN_MAP.put("单次最多上传 5 个附件", "Up to 5 attachments can be added per message");
        EN_MAP.put("请输入要让 Agent 执行的任务指令，或点击左侧 + 上传附件", "Enter a task instruction or tap + on the left to attach files");
        EN_MAP.put("工作区路径: ", "Workspace path: ");
        EN_MAP.put("继续加载更多", "Load more");

        // Sync & Backup Center + WebDAV
        EN_MAP.put("同步与备份", "Sync & Backup");
        EN_MAP.put("WebDAV 云同步", "WebDAV Cloud Sync");
        EN_MAP.put("WebDAV 服务器", "WebDAV Server");
        EN_MAP.put("已配置", "Configured");
        EN_MAP.put("未配置", "Not Configured");
        EN_MAP.put("最近记录：", "Last activity: ");
        EN_MAP.put("立即上传", "Upload Now");
        EN_MAP.put("上传中...", "Uploading...");
        EN_MAP.put("从云端恢复", "Restore from Cloud");
        EN_MAP.put("恢复中...", "Restoring...");
        EN_MAP.put("请先配置 WebDAV 服务器账号", "Please configure WebDAV server credentials first");
        EN_MAP.put("请至少勾选一项要同步的内容", "Select at least one item to sync");
        EN_MAP.put("请至少勾选一项要恢复的内容", "Select at least one item to restore");
        EN_MAP.put("请至少勾选一项要导出的内容", "Select at least one item to export");
        EN_MAP.put("请至少勾选一项要备份的内容", "Select at least one item to back up");
        EN_MAP.put("选择云端恢复方式", "Cloud Restore Mode");
        EN_MAP.put("选择本地备份恢复方式", "Local Backup Restore Mode");
        EN_MAP.put("合并恢复（保留本地数据）", "Merge & Restore (Keep local data)");
        EN_MAP.put("完全覆盖", "Overwrite Local");
        EN_MAP.put("同步内容", "Sync Scope");
        EN_MAP.put("书签", "Bookmarks");
        EN_MAP.put("浏览器设置", "Browser Settings");
        EN_MAP.put("油猴脚本", "Userscripts");
        EN_MAP.put("Skills 与自定义主页", "AI Skills & Homepage");
        EN_MAP.put("本地备份", "Local Backup");
        EN_MAP.put("导出备份包", "Export Backup");
        EN_MAP.put("导入备份包", "Import Backup");
        EN_MAP.put("书签文件", "Bookmark Files");
        EN_MAP.put("导入书签", "Import Bookmarks");
        EN_MAP.put("导出书签", "Export Bookmarks");
        EN_MAP.put("不包含浏览历史、Cookie、API Key 与 Token。", "Excludes history, cookies, API Keys, and Tokens.");
        EN_MAP.put("WebDAV 配置", "WebDAV Setup");
        EN_MAP.put("WebDAV 账号配置", "WebDAV Account Setup");
        EN_MAP.put("预设", "Presets");
        EN_MAP.put("坚果云", "Jianguoyun");
        EN_MAP.put("坚果云需使用第三方应用专用密码", "Jianguoyun requires an app-specific password");
        EN_MAP.put("WebDAV URL", "WebDAV URL");
        EN_MAP.put("同步目录", "Remote Folder");
        EN_MAP.put("留空为根目录", "Blank for root");
        EN_MAP.put("用户名", "Username");
        EN_MAP.put("选填", "Optional");
        EN_MAP.put("密码", "Password");
        EN_MAP.put("显示密码", "Show Password");
        EN_MAP.put("隐藏密码", "Hide Password");
        EN_MAP.put("测试连接", "Test Connection");
        EN_MAP.put("保存配置", "Save Config");
        EN_MAP.put("WebDAV 配置已保存", "WebDAV configuration saved");
        EN_MAP.put("清空", "Clear");
        EN_MAP.put("已清除 WebDAV 服务器配置", "Cleared WebDAV server configuration");
        EN_MAP.put("本地备份导出成功", "Backup Exported");
        EN_MAP.put("已导出整套环境备份包（", "Exported full backup package (");
        EN_MAP.put("）至：", ") to:");
        EN_MAP.put("分享备份压缩包", "Share Backup Archive");
        EN_MAP.put("选择完整备份压缩包 (.zip)", "Select Full Backup Archive (.zip)");
        EN_MAP.put("云端同步上传成功", "Cloud sync upload succeeded");
        EN_MAP.put("从云端恢复完成", "Cloud restore completed");
        EN_MAP.put("本地备份包导出成功", "Local backup archive exported");
        EN_MAP.put("本地备份包恢复完成", "Local backup restore completed");
        EN_MAP.put("云端上传完成", "Cloud upload complete");
        EN_MAP.put("备份包中未包含所选模块数据", "No matching module data found in backup archive");
        EN_MAP.put("连接成功（云端同步目录将在首次上传时自动创建）",
            "Connected (remote sync folder will be created on first upload)");
        EN_MAP.put("连接成功，云端同步目录已就绪", "Connected, remote sync folder is ready");
        EN_MAP.put("连接成功，WebDAV 服务可用", "Connected, WebDAV service is available");
        EN_MAP.put("云端路径或备份文件不存在（HTTP 404）", "Remote path or backup file not found (HTTP 404)");
        EN_MAP.put("云端目录中未找到备份文件（acid_backup.zip 或 bookmarks.html）",
            "No backup files found in remote folder (acid_backup.zip or bookmarks.html)");
        EN_MAP.put("WebDAV 服务器地址格式无效", "Invalid WebDAV server URL");
        EN_MAP.put("云端备份文件体积超出安全上限", "Remote backup file exceeds size limit");
        EN_MAP.put("无效的 Acid 备份包：缺少 manifest.json", "Invalid Acid backup archive: missing manifest.json");
        EN_MAP.put("备份元数据 manifest.json 已损坏", "Corrupted backup manifest.json");
        EN_MAP.put("备份包内容为空", "Backup archive is empty");
        EN_MAP.put("无法读取选中的备份包", "Unable to read selected backup archive");
        EN_MAP.put("无法定位本地下载目录", "Unable to locate local Downloads folder");
        EN_MAP.put("操作失败，请稍后重试", "Operation failed, please try again");

        // Concise UI Labels across Settings, Models, MCP, AdBlock & Sheets
        EN_MAP.put("百度", "Baidu");
        EN_MAP.put("必应", "Bing");
        EN_MAP.put("空白页", "Blank Page");
        EN_MAP.put("允许唤起", "Allow");
        EN_MAP.put("低", "Low");
        EN_MAP.put("中", "Medium");
        EN_MAP.put("高", "High");
        EN_MAP.put("极高", "Max");
        EN_MAP.put("默认", "Default");
        EN_MAP.put("配置文件: settings.json", "Config file: settings.json");
        EN_MAP.put("拖动滑块实时调整全局网页字号。", "Drag the slider to adjust webpage text size.");
        EN_MAP.put("将清除 Agent 生成的临时文件，保留设置、书签、脚本与拦截规则。",
            "Removes temporary Agent files; keeps settings, bookmarks, scripts, and filters.");
        EN_MAP.put("网页缓存", "Web Cache");
        EN_MAP.put("Cookie 与登录状态", "Cookies & Login Data");
        EN_MAP.put("浏览历史", "Browsing History");
        EN_MAP.put("网站本地存储", "Site Storage");
        EN_MAP.put("AI 工作区临时文件", "Agent Temp Files");
        EN_MAP.put("已开启网页远程调试", "WebView remote debugging enabled");
        EN_MAP.put("当前模型", "Active Model");
        EN_MAP.put("暂无可用模型", "No models available");
        EN_MAP.put("思考深度", "Reasoning Effort");
        EN_MAP.put("搜索模型", "Search models");
        EN_MAP.put("未找到匹配模型", "No matching models");
        EN_MAP.put("配置", "Configure");
        EN_MAP.put("服务器地址", "Server URL");
        EN_MAP.put("名称", "Name");
        EN_MAP.put("如 Ollama", "e.g. Ollama");
        EN_MAP.put("恢复默认", "Reset Defaults");
        EN_MAP.put("模型列表", "Models");
        EN_MAP.put("请至少保留一个模型", "Keep at least one model");
        EN_MAP.put("暂无模型", "No models");
        EN_MAP.put("模型 ID", "Model ID");
        EN_MAP.put("如 gpt-4o", "e.g. gpt-4o");
        EN_MAP.put("显示名称", "Display Name");
        EN_MAP.put("允许外部 AI 客户端控制浏览器", "Allow external AI clients to control the browser");
        EN_MAP.put("未连接 Wi-Fi", "Wi-Fi Disconnected");
        EN_MAP.put("未开启", "Disabled");
        EN_MAP.put("请先启动 MCP 服务", "Start MCP server first");
        EN_MAP.put("请先开启局域网访问", "Enable LAN access first");
        EN_MAP.put("访问令牌", "Access Token");
        EN_MAP.put("允许局域网连接", "Allow LAN Connections");
        EN_MAP.put("同一 Wi-Fi 设备可访问", "Accessible over the same Wi-Fi");
        EN_MAP.put("使用说明", "Guide");
        EN_MAP.put("已设为完全拦截", "Set to Block All");
        EN_MAP.put("已设为弹窗询问", "Set to Ask First");
        EN_MAP.put("已设为允许唤起", "Set to Allow");
        EN_MAP.put("Agent 运行期间自动锁定为完全拦截", "Locked to Block All while Agent runs");
        EN_MAP.put("更新订阅", "Update");
        EN_MAP.put("更新中...", "Updating...");
        EN_MAP.put("规则列表（支持 ||domain^ 与 ##selector）", "Rules (||domain^ & ##selector)");
        EN_MAP.put("保存规则", "Save Rules");
        EN_MAP.put("暂无用户脚本", "No userscripts");
        EN_MAP.put("技能文档", "Skill Document");
        EN_MAP.put("手动新建", "Create Manually");
        EN_MAP.put("导入", "Import");
        EN_MAP.put("---\nname: my-skill\ndescription: 技能描述\n---\n",
            "---\nname: my-skill\ndescription: Skill description\n---\n");
        EN_MAP.put("文件名", "File Name");
        EN_MAP.put("搜索书签", "Search bookmarks");
        EN_MAP.put("搜索历史", "Search history");
        EN_MAP.put("暂无书签", "No bookmarks");
        EN_MAP.put("暂无历史记录", "No history");
        EN_MAP.put("标题", "Title");
        EN_MAP.put("网址", "URL");
        EN_MAP.put("文件夹", "Folder");
        EN_MAP.put("选填，多级用 / 分隔", "Optional, use / for nested");
        EN_MAP.put("新名称", "New name");
        EN_MAP.put("解散文件夹", "Dissolve Folder");
        EN_MAP.put("留空为未分类", "Blank for Uncategorized");
        EN_MAP.put("移至目标文件夹（留空为未分类）：", "Move to folder (blank for Uncategorized):");
        EN_MAP.put("搜索下载", "Search downloads");
        EN_MAP.put("暂无下载记录", "No downloads");
        EN_MAP.put("未找到匹配任务", "No matching downloads");
        EN_MAP.put("暂无历史对话", "No chat history");
        EN_MAP.put("输入任务指令...", "Enter task...");
        EN_MAP.put("参数", "Args");
        EN_MAP.put("结果", "Output");
        EN_MAP.put("零第三方依赖的轻量 AI 浏览器，内置自主智能体、油猴脚本、广告拦截与 MCP 服务。",
            "Lightweight, zero-dependency AI browser with an autonomous Agent, Userscripts, AdBlock, and MCP.");

        // Preserved Technical Terms (Skills / MCP / Token / URL / Key / DNT / WebDAV)
        EN_MAP.put("已开启 DNT 请求", "Do Not Track (DNT) enabled");
        EN_MAP.put("已关闭 DNT 请求", "Do Not Track (DNT) disabled");
        EN_MAP.put("搜索 URL（%s 代表搜索词）", "Search URL (%s for query)");
        EN_MAP.put("自定义主页 URL", "Custom Homepage URL");
        EN_MAP.put("主页 URL", "Homepage URL");
        EN_MAP.put("请输入有效的 http:// 或 https:// URL", "Please enter a valid http:// or https:// URL");
        EN_MAP.put("● Key 已就绪", "● Key Ready");
        EN_MAP.put("自定义 API", "Custom API");
        EN_MAP.put("sk-...（选填）", "sk-... (Optional)");
        EN_MAP.put("显示 Key", "Show Key");
        EN_MAP.put("隐藏 Key", "Hide Key");
        EN_MAP.put("API Key", "API Key");
        EN_MAP.put("Base URL", "Base URL");
        EN_MAP.put("拉取 /models", "Fetch /models");
        EN_MAP.put("请先填写有效的 Base URL", "Please enter a valid Base URL first");
        EN_MAP.put("Token 认证", "Token Auth");
        EN_MAP.put("启用 Token 认证", "Require Token Auth");
        EN_MAP.put("已启用 MCP Token 认证", "MCP Token auth enabled");
        EN_MAP.put("已停用 Token 认证", "MCP Token auth disabled");
        EN_MAP.put("访问 Token", "Access Token");
        EN_MAP.put("重置 Token", "Reset Token");
        EN_MAP.put("重置后旧 Token 立即失效，客户端需更新。",
            "Resetting invalidates the current Token for all clients.");
        EN_MAP.put("复制 Token", "Copy Token");
        EN_MAP.put("请求头携带 Authorization: Bearer <Token> 或参数 ?token=<Token>。\n局域网通信未加密，请仅在可信 Wi-Fi 开启。",
            "Use Authorization: Bearer <Token> or ?token=<Token>.\nLAN traffic is unencrypted; use on trusted Wi-Fi only.");
        EN_MAP.put("订阅 URL", "Subscription URL");
        EN_MAP.put("脚本 URL 或源码", "Script URL or source");
        EN_MAP.put("暂无 Skill", "No skills");
        EN_MAP.put("SKILL.md", "SKILL.md");
        EN_MAP.put("Markdown 内容", "Markdown Content");
        EN_MAP.put("从 URL 导入", "Import from URL");
        EN_MAP.put("从 URL 导入 Skill", "Import Skill from URL");
        EN_MAP.put("GitHub 目录、SKILL.md 或 .zip URL", "GitHub folder, SKILL.md, or .zip URL");
        EN_MAP.put("新建 Skill", "New Skill");
        EN_MAP.put("保存 Skill", "Save Skill");
        EN_MAP.put("URL", "URL");

        // PWA & Desktop Shortcuts
        EN_MAP.put("添加到桌面", "Add to Home Screen");
        EN_MAP.put("快捷方式名称", "Shortcut name");
        EN_MAP.put("以独立全屏应用打开 (PWA 模式)", "Open as standalone app (PWA mode)");
        EN_MAP.put("添加", "Add");
        EN_MAP.put("请先打开一个网页再添加到桌面", "Open a web page before adding to Home Screen");
        EN_MAP.put("已请求系统创建桌面快捷方式", "Home screen shortcut request sent");
        EN_MAP.put("创建桌面快捷方式失败", "Failed to create home screen shortcut");
        EN_MAP.put("正在读取网页信息...", "Probing page metadata...");
        EN_MAP.put("刷新页面", "Refresh");
        EN_MAP.put("在 Veil 中打开", "Open in Veil");
        EN_MAP.put("退出应用模式", "Exit App Mode");
        EN_MAP.put("隐藏悬浮球", "Hide Floating Button");
        EN_MAP.put("已暂时隐藏悬浮球，按返回键可重新显示", "Floating button hidden; press Back to restore");
        EN_MAP.put("已重新显示悬浮球", "Floating button restored");
        EN_MAP.put("已切换回 Veil 浏览器模式", "Switched to Veil Browser");
        EN_MAP.put("📌 已指定", "📌 Pinned");
        EN_MAP.put("📌 当前已指定：", "📌 Pinned: ");
        EN_MAP.put("📌 指定当前标签页", "📌 Pin Current Tab");
        EN_MAP.put("取消指定标签页", "Unpin Tab");
        EN_MAP.put("已打开「", "Opened 「");
        EN_MAP.put("」指定标签页", "」 Pinned Tab");
        EN_MAP.put("＋ 在此容器新建标签页", "+ New Tab in Container");
        EN_MAP.put("容器管理与 Cookie / 代理设置…", "Container, Cookie & Proxy Settings…");
        EN_MAP.put("该容器暂无已打开标签页", "No open tabs in this container");
        EN_MAP.put("当前", "Active");
        EN_MAP.put("操作失败，请重试", "Action failed, please try again");

        // Phase 2: Stealth & Anti-Detect Console
        EN_MAP.put("防指纹", "Stealth");
        EN_MAP.put("隐身防指纹控制台", "Stealth & Anti-Detect");
        EN_MAP.put("防指纹隐身已激活", "Stealth Protection Active");
        EN_MAP.put("原机直出模式（未隔离）", "Native Mode (Unisolated)");
        EN_MAP.put("区域与语言预设", "Region & Locale Presets");
        EN_MAP.put("WebRTC 泄漏防护", "WebRTC Leak Protection");
        EN_MAP.put("仅中继 (防泄漏)", "Relay Only (Safe)");
        EN_MAP.put("彻底禁用", "Block All");
        EN_MAP.put("原机直连", "Native");
        EN_MAP.put("一键轮换新指纹", "Randomize Fingerprint");
        EN_MAP.put("检测页验证", "Fingerprint Verification");
        EN_MAP.put("BrowserLeaks WebRTC 检测", "Test BrowserLeaks WebRTC");
        EN_MAP.put("PixelScan 全项指纹检测", "Test PixelScan Fingerprint");
        EN_MAP.put("环境预设", "Preset");
        EN_MAP.put("设备模型", "Device");
        EN_MAP.put("时区 / 语言", "Timezone / Locale");
        EN_MAP.put("指纹种子", "Seed");
        EN_MAP.put("泄漏防护", "Leak Guard");
        EN_MAP.put("已剥离 X-Requested-With · 隐身桥接已隔离", "X-Requested-With stripped · Bridge isolated");
        EN_MAP.put("已剥离 X-Requested-With · 标准模式", "X-Requested-With stripped · Standard");
        EN_MAP.put("跟随系统", "System");
        EN_MAP.put("原机直出 (Native)", "Native");
        EN_MAP.put("自动防指纹 (Auto)", "Auto Stealth");
        EN_MAP.put("中国 (cn-zh)", "China (cn-zh)");
        EN_MAP.put("美国 (us-en)", "US East (us-en)");
        EN_MAP.put("美西 (us-west)", "US West (us-west)");
        EN_MAP.put("英国 (uk-en)", "UK (uk-en)");
        EN_MAP.put("日本 (jp-ja)", "Japan (jp-ja)");
        EN_MAP.put("加拿大 (ca-en)", "Canada (ca-en)");
        EN_MAP.put("澳洲 (au-en)", "Australia (au-en)");
        EN_MAP.put("自定义环境 (Custom)", "Custom Profile");
        EN_MAP.put("原生 WebView", "Native WebView");
        EN_MAP.put("Canvas / WebGL / Audio 已绑定确定性噪点，同种子结果稳定一致。",
            "Canvas / WebGL / Audio noise is deterministically seeded for this profile.");

        // Phase 3A: Multi-Container & Proxy Isolation
        EN_MAP.put("容器隔离", "Containers");
        EN_MAP.put("多容器与代理隔离", "Containers & Proxy");
        EN_MAP.put("默认容器", "Default Container");
        EN_MAP.put("当前容器: ", "Active Container: ");
        EN_MAP.put("所属容器", "Container");
        EN_MAP.put("上游代理", "Upstream Proxy");
        EN_MAP.put("容器列表", "Containers");
        EN_MAP.put("+ 新建容器", "+ New Container");
        EN_MAP.put("新建隔离容器", "New Container");
        EN_MAP.put("编辑容器配置", "Edit Container");
        EN_MAP.put("容器名称", "Container Name");
        EN_MAP.put("例如: 工作号 / 美区调研", "e.g. Work / US Survey");
        EN_MAP.put("指纹环境预设", "Fingerprint Preset");
        EN_MAP.put("指纹种子: #", "Seed: #");
        EN_MAP.put("原机模式 (不伪造指纹)", "Native Mode (No spoofing)");
        EN_MAP.put("轮换指纹", "Rotate Seed");
        EN_MAP.put("独立代理隧道 (HTTP / SOCKS5 远程DNS)", "Proxy Tunnel (HTTP / SOCKS5 Remote DNS)");
        EN_MAP.put("支持 http:// 与 socks5:// (可选账号密码)，留空即直连。本地端口 127.0.0.1/localhost 自动绕过。",
            "Supports http:// and socks5:// (optional auth); blank for direct. 127.0.0.1/localhost bypassed.");
        EN_MAP.put("测试代理连通性 (6s)", "Test Proxy (6s)");
        EN_MAP.put("清空直连", "Clear / Direct");
        EN_MAP.put("生命周期", "Lifecycle");
        EN_MAP.put("关闭所有标签后保留容器", "Keep container after closing tabs");
        EN_MAP.put("关闭后再次打开时将自动清理临时容器的隔离数据",
            "Temporary container storage is wiped automatically when unused.");
        EN_MAP.put("创建并打开标签", "Create & Open Tab");
        EN_MAP.put("保存并应用", "Save & Apply");
        EN_MAP.put("新标签打开", "Open Tab");
        EN_MAP.put("编辑", "Edit");
        EN_MAP.put("删除容器", "Delete Container");
        EN_MAP.put("确定要删除容器", "Delete container");
        EN_MAP.put("将关闭该容器下的 ", "This will close ");
        EN_MAP.put(" 个标签并清除其 Cookie/存储隔离数据。", " open tab(s) and wipe its isolated cookies/storage.");
        EN_MAP.put("将永久清除该容器的 Cookie、缓存与本地存储。", "This will permanently wipe its isolated cookies, cache, and storage.");
        EN_MAP.put("已删除容器", "Container deleted");
        EN_MAP.put("已创建并切换到容器: ", "Created & switched to container: ");
        EN_MAP.put("容器配置已保存并生效", "Container updated & applied");
        EN_MAP.put("代理地址格式无效，请修正或清空", "Invalid proxy URL format; fix or clear");
        EN_MAP.put("代理格式无效，请填写 http:// 或 socks5://host:port", "Invalid proxy format; use http:// or socks5://host:port");
        EN_MAP.put("正在通过隔离隧道探测出口 IP...", "Probing exit IP through isolated tunnel...");
        EN_MAP.put("代理可用 · 出口: ", "Proxy OK · Exit: ");
        EN_MAP.put("探测失败: ", "Probe failed: ");
        EN_MAP.put("切换中...", "Switching...");
        EN_MAP.put("代理已激活", "Proxy Active");
        EN_MAP.put("代理异常", "Proxy Error");
        EN_MAP.put(" (Gecko 隔离隧道)", " (Gecko Isolated Tunnel)");
        EN_MAP.put("直连", "Direct");
        EN_MAP.put("网络出口: 直连 (无上游代理)", "Network: Direct (No upstream proxy)");
        EN_MAP.put("代理: ", "Proxy: ");
        EN_MAP.put("代理: 直连", "Proxy: Direct");
        EN_MAP.put("标签", "tabs");
        EN_MAP.put("常驻", "Keep");
        EN_MAP.put("临时", "Temp");
        EN_MAP.put("提示: 当前系统 WebView 不支持多 Profile 存储隔离", "Note: WebView MULTI_PROFILE not supported on this device");
        EN_MAP.put("原生 WebView · 标准指纹", "Native WebView · Standard");
        EN_MAP.put("WebRTC禁用", "WebRTC Off");
        EN_MAP.put("WebRTC中继", "WebRTC Relay");
        EN_MAP.put("WebRTC直连", "WebRTC Native");
        EN_MAP.put("绑定当前容器", "Bind to container");
        EN_MAP.put("绑定容器: 默认容器", "Container: Default Container");

        // Phase 3A.2: Account Switch Strip, Cookie Vault & Session Keep-Alive
        EN_MAP.put("显示底部账号快捷切换条", "Bottom Account Switch Strip");
        EN_MAP.put("在底部工具栏上方显示同站多账号快捷切换条",
            "Show same-site multi-account quick-switch capsules above the bottom bar");
        EN_MAP.put("账号 ", "Account ");
        EN_MAP.put("当前已处于「", "Already in \"");
        EN_MAP.put("」", "\"");
        EN_MAP.put("已切换到 ", "Switched to ");
        EN_MAP.put("已在「", "Opened in \"");
        EN_MAP.put("」打开", "\"");
        EN_MAP.put("新建账号容器", "New Account Container");
        EN_MAP.put("将自动分配独立指纹与隔离 Cookie，并立即在此容器打开当前网页。",
            "Assigns a fresh fingerprint and isolated cookies, then opens the current page inside it.");
        EN_MAP.put("输入新账号容器名称", "Enter new account container name");
        EN_MAP.put("创建并打开", "Create & Open");
        EN_MAP.put("已创建并切换到「", "Created & switched to \"");
        EN_MAP.put("Cookie 提取与登录态", "Extract & Import Cookies");
        EN_MAP.put("登录态定时保活", "Session Keep-Alive");
        EN_MAP.put("编辑容器 / 代理 / 指纹", "Edit Container / Proxy / Fingerprint");
        EN_MAP.put("多容器管理", "Manage Containers");
        EN_MAP.put("Cookie 与保活", "Cookies & Keep-Alive");
        EN_MAP.put("Cookie 与登录态保活", "Cookies & Session Keep-Alive");
        EN_MAP.put("Cookie 提取与导入", "Extract & Import");
        EN_MAP.put("登录态保活", "Keep-Alive");
        EN_MAP.put("切换容器", "Switch Container");
        EN_MAP.put("选择目标容器", "Select Target Container");
        EN_MAP.put("未打开网页 (可导入至当前容器)", "No active web page (can still import)");
        EN_MAP.put("条 Cookie", "Cookies");
        EN_MAP.put("条", "items");
        EN_MAP.put("容器代理: ", "Container Proxy: ");
        EN_MAP.put("当前站点 Cookie 预览 (含 HttpOnly)", "Site Cookie Preview (incl. HttpOnly)");
        EN_MAP.put("空", "Empty");
        EN_MAP.put("请先在浏览器打开目标网页，或直接点击下方「导入 / 注入 Cookie」。",
            "Open a target webpage first, or tap Import / Inject Cookies below.");
        EN_MAP.put("当前容器在该域名下暂无 Cookie。", "No cookies found in this container for the current domain.");
        EN_MAP.put("一键提取与注入", "Quick Extract & Inject");
        EN_MAP.put("复制 Header", "Copy Header");
        EN_MAP.put("复制 JSON", "Copy JSON");
        EN_MAP.put("复制 localStorage", "Copy localStorage");
        EN_MAP.put("导入 / 注入 Cookie", "Import / Inject Cookies");
        EN_MAP.put("请先打开一个网页", "Please open a webpage first");
        EN_MAP.put("当前页面暂无 Cookie", "No cookies available on this page");
        EN_MAP.put("已复制 Cookie Header (", "Copied Cookie Header (");
        EN_MAP.put(" 条)", " items)");
        EN_MAP.put("已复制 Cookie-Editor JSON (", "Copied Cookie-Editor JSON (");
        EN_MAP.put("当前页面 localStorage 为空", "localStorage is empty on this page");
        EN_MAP.put("已复制当前页面 localStorage JSON", "Copied page localStorage JSON");
        EN_MAP.put("粘贴 k1=v1; k2=v2 Header 或 Cookie-Editor JSON 数组 [...]",
            "Paste k1=v1; k2=v2 Header or Cookie-Editor JSON array [...]");
        EN_MAP.put("自动识别 Header (k=v; ...) 或 Cookie-Editor JSON 格式；若 JSON 不含 domain 请先打开目标网页。",
            "Auto-detects Cookie Header or Cookie-Editor JSON. Open target page first if JSON omits domain.");
        EN_MAP.put("注入并刷新", "Inject & Reload");
        EN_MAP.put("未识别到有效的 Cookie 格式", "No valid Cookie format recognized");
        EN_MAP.put("本地 Cookie 保险箱快照", "Local Cookie Vault Snapshots");
        EN_MAP.put("+ 保存当前容器站点快照", "+ Save Current Site Snapshot");
        EN_MAP.put("当前网页无可用 Cookie 可保存", "No cookies on current page to save");
        EN_MAP.put("保存 Cookie 快照", "Save Cookie Snapshot");
        EN_MAP.put("输入快照备注名", "Enter snapshot label");
        EN_MAP.put("已保存 Cookie 快照到保险箱", "Saved cookie snapshot to vault");
        EN_MAP.put("当前容器暂无保存的 Cookie 快照。", "No saved cookie snapshots for this container yet.");
        EN_MAP.put("还原注入并刷新", "Restore & Reload");
        EN_MAP.put("已删除快照", "Snapshot deleted");
        EN_MAP.put("按「容器 × 站点」独立代理隧道定时发送轻量心跳，捕获 Set-Cookie 自动写回隔离容器并刷盘。",
            "Sends lightweight heartbeats per container & site via its isolated proxy, writing back Set-Cookie updates.");
        EN_MAP.put("+ 加入当前站点 (", "+ Add Current Site (");
        EN_MAP.put("+ 将当前站点加入保活", "+ Add Current Site");
        EN_MAP.put("请先打开一个网页再加入保活", "Open a webpage before adding a keep-alive rule");
        EN_MAP.put("已加入保活: ", "Added keep-alive: ");
        EN_MAP.put("无法识别当前网址", "Unable to recognize current URL");
        EN_MAP.put("立即保活全部", "Run All Now");
        EN_MAP.put("暂无已启用的保活规则", "No enabled keep-alive rules");
        EN_MAP.put("正在执行全部保活心跳...", "Running all keep-alive heartbeats...");
        EN_MAP.put("全部保活心跳执行完成", "All keep-alive heartbeats completed");
        EN_MAP.put("后台调度策略", "Background Scheduling");
        EN_MAP.put("后台锁屏持续保活", "Background & Lock-Screen Keep-Alive");
        EN_MAP.put("开启后启用低打扰常驻通知保持锁屏心跳；关闭立即停止服务不耗电",
            "Keeps heartbeats alive when screen is locked via a quiet foreground notification; stops immediately when off.");
        EN_MAP.put("已开启后台锁屏持续保活服务", "Background keep-alive service started");
        EN_MAP.put("已关闭后台保活服务并释放通知", "Background keep-alive service stopped");
        EN_MAP.put("站点保活规则", "Site Keep-Alive Rules");
        EN_MAP.put("暂无保活规则。打开目标网站并点击上方「+ 加入当前站点」即可按 15m 间隔自动保活。",
            "No keep-alive rules yet. Open a site and tap [+ Add Current Site] above.");
        EN_MAP.put("等待首次执行", "Pending first run");
        EN_MAP.put("心跳异常", "Heartbeat warning");
        EN_MAP.put("立即测试保活", "Run Now");
        EN_MAP.put("正在发送保活心跳...", "Sending keep-alive heartbeat...");
        EN_MAP.put("已删除保活规则", "Keep-alive rule deleted");

        // Phase 3A.3: Proxy Subscriptions, Mihomo Runtime & IP Purity
        EN_MAP.put("代理订阅", "Subscriptions");
        EN_MAP.put("代理订阅与节点纯净度", "Proxy Subscriptions & Purity");
        EN_MAP.put("选择代理节点", "Select Proxy Node");
        EN_MAP.put("订阅节点与纯净度", "Node Subscriptions & Purity");
        EN_MAP.put("从订阅选择节点", "Pick from Subscription");
        EN_MAP.put("自动同步节点地区指纹预设", "Auto-sync region fingerprint preset from node");
        EN_MAP.put("匹配已探测出口国家/时区，避免 IP 与指纹地区错位",
            "Aligns locale/timezone preset with the node's probed exit region");
        EN_MAP.put("已同步指纹预设: ", "Synced fingerprint preset: ");
        EN_MAP.put("Mihomo 内核 v1.19.34", "Mihomo Core v1.19.34");
        EN_MAP.put("内核就绪", "Core Ready");
        EN_MAP.put("仅 HTTP/SOCKS5", "HTTP/SOCKS5 Only");
        EN_MAP.put("当前容器: 直连 (无订阅节点)", "Active Container: Direct (No node)");
        EN_MAP.put("当前容器 (", "Active Container (");
        EN_MAP.put("未检测到 libmihomo.so，VLESS/VMess/Trojan/SS/HY2/TUIC 将不可用，HTTP/SOCKS5 仍可直通。",
            "libmihomo.so not found; VLESS/VMess/Trojan/SS/HY2/TUIC disabled, HTTP/SOCKS5 still supported.");
        EN_MAP.put("全部节点", "All Nodes");
        EN_MAP.put("+ 添加订阅", "+ Add Sub");
        EN_MAP.put("异常: ", "Error: ");
        EN_MAP.put("刷新订阅", "Refresh");
        EN_MAP.put("代理刷新", "Proxy Refresh");
        EN_MAP.put("删除订阅", "Delete Sub");
        EN_MAP.put("搜索节点名 / 国家代码 / 协议 / ISP...", "Search name / country / protocol / ISP...");
        EN_MAP.put("默认排序", "Default");
        EN_MAP.put("延迟排序", "Latency");
        EN_MAP.put("纯净度排序", "Purity");
        EN_MAP.put("停止探测", "Stop Probe");
        EN_MAP.put("批量测延迟", "Test Latency");
        EN_MAP.put("批量测纯净度", "Test IP Purity");
        EN_MAP.put("暂无节点。点击上方「+ 添加订阅」导入 Clash YAML、Base64 或单条代理链接。",
            "No nodes yet. Tap [+ Add Sub] above to import Clash YAML, Base64, or proxy links.");
        EN_MAP.put("未匹配到符合条件的节点。", "No matching nodes found.");
        EN_MAP.put("超时", "Timeout");
        EN_MAP.put("未测", "Untested");
        EN_MAP.put("未检纯净", "Unchecked");
        EN_MAP.put("原生住宅", "Residential");
        EN_MAP.put("移动网络", "Mobile");
        EN_MAP.put("较纯净/商宽", "Clean/ISP");
        EN_MAP.put("机房IP", "Datacenter");
        EN_MAP.put("高危脏IP", "High Risk");
        EN_MAP.put("纯净", "Purity ");
        EN_MAP.put("节点", "Node");
        EN_MAP.put("订阅节点", "Sub Node");
        EN_MAP.put("测纯净度", "Check Purity");
        EN_MAP.put("已选中 (点击确认)", "Selected (Confirm)");
        EN_MAP.put("选择此节点", "Select Node");
        EN_MAP.put("当前已应用", "Active");
        EN_MAP.put("应用到当前容器", "Use in Container");
        EN_MAP.put("已切换当前容器代理为: ", "Active container proxy set to: ");
        EN_MAP.put("正在探测节点: ", "Probing node: ");
        EN_MAP.put("当前列表没有可探测的节点", "No nodes available to probe");
        EN_MAP.put("正在批量检测 IP 纯净度: 0/", "Probing IP purity: 0/");
        EN_MAP.put("正在批量测速: 0/", "Probing latency: 0/");
        EN_MAP.put("探测进度: ", "Probe progress: ");
        EN_MAP.put("正在拉取订阅: ", "Fetching subscription: ");
        EN_MAP.put("订阅已更新: ", "Subscription updated: ");
        EN_MAP.put(" 个节点", " nodes");
        EN_MAP.put("确定删除订阅", "Delete subscription");
        EN_MAP.put("及其全部节点？", "and all its nodes?");
        EN_MAP.put("已删除订阅", "Subscription deleted");
        EN_MAP.put("导入代理订阅", "Import Proxy Subscription");
        EN_MAP.put("订阅链接", "Subscription URL");
        EN_MAP.put("粘贴节点 / YAML", "Paste Links / YAML");
        EN_MAP.put("订阅名称 (可选)", "Subscription Name (Optional)");
        EN_MAP.put("例如: 自建机场 / 住宅专线", "e.g. Private Pool / Residential");
        EN_MAP.put("订阅地址 (Clash / Base64 / URI)", "Subscription URL (Clash / Base64 / URI)");
        EN_MAP.put("通过当前容器代理拉取订阅", "Fetch via active container proxy");
        EN_MAP.put("适用于被屏蔽或需代理访问的机场订阅链接",
            "Useful when the subscription endpoint requires proxy access");
        EN_MAP.put("拉取并解析节点", "Fetch & Parse Nodes");
        EN_MAP.put("请输入订阅链接", "Please enter a subscription URL");
        EN_MAP.put("正在拉取订阅...", "Fetching subscription...");
        EN_MAP.put("成功导入 ", "Imported ");
        EN_MAP.put("粘贴 Clash YAML / Base64 / 代理链接", "Paste Clash YAML / Base64 / Proxy Links");
        EN_MAP.put("解析并导入节点", "Parse & Import Nodes");
        EN_MAP.put("请粘贴节点内容", "Please paste node content");
        EN_MAP.put("余 ", "Left ");
        EN_MAP.put("已过期", "Expired");
        EN_MAP.put("今日到期", "Expires today");
        EN_MAP.put("天后到期", "d left");
        EN_MAP.put("已取消探测 (已完成 ", "Probe cancelled (completed ");
        EN_MAP.put("探测完成: ", "Probe done: ");
        EN_MAP.put(" 个节点可用", " nodes reachable");
        EN_MAP.put("支持 http://、socks5:// 或通过下方按钮选择订阅节点，留空即直连。",
            "Supports http://, socks5://, or subscription nodes via picker below. Empty = direct.");

        // Phase 3A.4: Bookmark Container Binding & Bottom Container Strip UX
        EN_MAP.put("容器绑定", "Container");
        EN_MAP.put("不绑定容器", "Unbound (Follow Current)");
        EN_MAP.put("在此容器打开当前网页", "Open Current Page in This Container");
        EN_MAP.put("」打开主页", "\" (Home)");
        EN_MAP.put("收起底部容器条", "Collapse Bottom Container Strip");
        EN_MAP.put("显示底部容器条", "Show Bottom Container Strip");
        EN_MAP.put("已收起底部容器条，长按地址栏容器角标或标签键可随时展开",
            "Container strip collapsed. Long-press the address bar container badge or Tabs button to expand.");
        EN_MAP.put("已展开底部容器条", "Container strip expanded");
        EN_MAP.put("在容器打开当前网站", "Open Site in Container");
        EN_MAP.put("选择已有容器直接登录此站，或新建独立隔离容器",
            "Pick an existing container to open this site, or create a new isolated container");
        EN_MAP.put("＋ 新建独立隔离容器", "+ New Isolated Container");
        EN_MAP.put("打开", "Open");

        // Phase 3A.5: Privacy, Permissions, Site Data & Container History
        EN_MAP.put("隐私与权限", "Privacy & Perms");
        EN_MAP.put("隐私与权限中心", "Privacy & Permissions");
        EN_MAP.put("站点权限与隐私中心", "Site Permissions & Privacy");
        EN_MAP.put("麦克风 · 摄像头 · 定位 · Cookie 数据", "Mic · Camera · Location · Cookies");
        EN_MAP.put("当前网站", "Current Site");
        EN_MAP.put("权限与开关", "Switches");
        EN_MAP.put("网站数据", "Site Data");
        EN_MAP.put("清除本网站数据并移出", "Clear Site Data & Remove");
        EN_MAP.put("清除本网站数据", "Clear Site Data");
        EN_MAP.put("清空当前容器历史", "Clear Container History");
        EN_MAP.put("清空当前容器", "Clear Container");
        EN_MAP.put("确定要清空容器「", "Clear browsing history in container \"");
        EN_MAP.put("」下的全部历史浏览记录吗？其他容器的历史记录将保留。", "\"? History in other containers will be kept.");
        EN_MAP.put("已清空当前容器历史 (", "Cleared container history (");
        EN_MAP.put("站点权限（按容器隔离）", "Site Permissions (Per-Container)");
        EN_MAP.put("当前容器已配置站点", "Configured Sites in Container");
        EN_MAP.put("当前容器尚无自定义站点权限规则。", "No custom site permission rules in this container.");
        EN_MAP.put("重置当前网站权限为默认", "Reset Site Permissions");
        EN_MAP.put("已重置当前网站权限", "Site permissions reset");
        EN_MAP.put("清除当前网站 Cookie 与存储", "Clear Site Cookies & Storage");
        EN_MAP.put("清除网站数据", "Clear Site Data");
        EN_MAP.put("清除", "Clear");
        EN_MAP.put("仅清数据", "Data Only");
        EN_MAP.put("一并移除", "Remove Both");
        EN_MAP.put("保留保活规则", "Keep Rules");
        EN_MAP.put("当前不在真实网页（如主页或空白页）。打开任意网页后，可在此管理该站点的麦克风、摄像头、位置、DRM 权限及 Cookie 数据。",
            "Not on a real webpage. Open a website to manage its mic, camera, location, DRM permissions, and cookies.");
        EN_MAP.put("清除站点权限规则", "Clear Site Permission Rules");
        EN_MAP.put("已清除站点权限规则", "Site permission rules cleared");
        EN_MAP.put("增强防追踪保护 (ETP)", "Enhanced Tracking Protection (ETP)");
        EN_MAP.put("启用 GeckoView 追踪器、指纹与挖矿脚本拦截",
            "Enables GeckoView tracker, fingerprinter, and cryptominer blocking");
        EN_MAP.put("已开启增强防追踪保护", "Enhanced tracking protection enabled");
        EN_MAP.put("已切换为标准追踪保护", "Switched to standard tracking protection");
        EN_MAP.put("通知权限", "Notifications");
        EN_MAP.put("保存图片", "Save Image");
        EN_MAP.put("Gecko 引擎网页请安装 Tampermonkey 扩展运行油猴脚本",
            "On Gecko pages, please install the Tampermonkey Firefox extension to run userscripts");
        EN_MAP.put("Gecko 引擎暂不支持内置网页 DevTools 面板",
            "Built-in DevTools overlay is not supported on Gecko pages");
        EN_MAP.put("Gecko 引擎网页暂不支持直接提取 localStorage，请使用 Cookie 导入/导出",
            "Direct localStorage extraction is unavailable on Gecko pages; please use Cookie Import/Export");
        EN_MAP.put("反追踪与全局隐私开关", "Anti-Tracking & Privacy Switches");
        EN_MAP.put("阻止第三方 Cookie", "Block Third-Party Cookies");
        EN_MAP.put("禁用跨站第三方追踪 Cookie（可能影响部分三方登录弹窗）",
            "Disables cross-site third-party tracking cookies (may affect some OAuth popups)");
        EN_MAP.put("已开启阻止第三方 Cookie", "Third-party cookie blocking enabled");
        EN_MAP.put("已允许第三方 Cookie", "Third-party cookies allowed");
        EN_MAP.put("发送 GPC 隐私信号", "Send Global Privacy Control (GPC)");
        EN_MAP.put("向网站发送 Sec-GPC: 1 请求头与 navigator.globalPrivacyControl",
            "Sends Sec-GPC: 1 header and sets navigator.globalPrivacyControl = true");
        EN_MAP.put("已开启 GPC 信号", "GPC signal enabled");
        EN_MAP.put("已关闭 GPC 信号", "GPC signal disabled");
        EN_MAP.put("阻止媒体自动播放", "Block Media Autoplay");
        EN_MAP.put("要求有声视频/音频必须由用户手势触发播放",
            "Requires a user gesture to play media with audio");
        EN_MAP.put("已开启阻止媒体自动播放", "Media autoplay blocking enabled");
        EN_MAP.put("已允许媒体自动播放", "Media autoplay allowed");
        EN_MAP.put("Google 登录兼容模式", "Google Sign-In Compatibility");
        EN_MAP.put("登录 accounts.google.com 兼容策略", "accounts.google.com Sign-In Policy");
        EN_MAP.put("登录期间自动切换真实同源 Chromium 身份并暂停隔离 JS Hook，离开后自动恢复原容器指纹",
            "Switches to native Chromium identity and pauses anti-detect JS hooks during sign-in, then restores your container profile");
        EN_MAP.put("Edge 兼容(推荐)", "Edge (Rec.)");
        EN_MAP.put("纯净 Chrome", "Clean Chrome");
        EN_MAP.put("关闭", "Off");
        EN_MAP.put("已切换为 Edge 兼容登录模式", "Switched to Edge compatibility sign-in mode");
        EN_MAP.put("已切换为纯净 Chrome 登录模式", "Switched to Clean Chrome sign-in mode");
        EN_MAP.put("共享高风险 IP 易触发 Google 异常验证，建议优先切换干净住宅/低风险代理节点并先清一次 accounts.google.com 数据",
            "Shared/high-risk IPs often trigger Google verification. Use a clean residential/low-risk proxy node and clear accounts.google.com data first if sign-in previously failed.");
        EN_MAP.put("已开启 Google 登录兼容模式", "Google Sign-In compatibility enabled");
        EN_MAP.put("已关闭 Google 登录兼容模式", "Google Sign-In compatibility disabled");
        EN_MAP.put("提示：若之前旧版曾在 Google 登录失败并被种下风控 Cookie，请先点击上方「清除当前网站 Cookie 与存储」后再重新登录。",
            "Tip: If Google sign-in previously failed on an older version, tap \"Clear Site Cookies & Storage\" above before retrying.");
        EN_MAP.put("提示：若旧版曾登录 Google 失败，建议先到「当前网站 → 清除当前网站 Cookie 与存储」清理失败缓存后再重试。",
            "Tip: If Google sign-in previously failed on an older version, clear the site cookies & storage under Current Site before retrying.");
        EN_MAP.put("默认硬件权限策略", "Default Hardware Permission Policy");
        EN_MAP.put("默认拒绝位置权限请求", "Deny Location Requests by Default");
        EN_MAP.put("未单独授权的网站请求定位时直接拒绝，不再弹窗",
            "Automatically denies geolocation requests unless explicitly allowed for the site");
        EN_MAP.put("已默认拒绝位置请求", "Default-deny location enabled");
        EN_MAP.put("已恢复位置请求询问", "Location prompts restored to Ask");
        EN_MAP.put("默认拒绝摄像头权限请求", "Deny Camera Requests by Default");
        EN_MAP.put("未单独授权的网站请求摄像头时直接拒绝，不再弹窗",
            "Automatically denies camera requests unless explicitly allowed for the site");
        EN_MAP.put("已默认拒绝摄像头请求", "Default-deny camera enabled");
        EN_MAP.put("已恢复摄像头请求询问", "Camera prompts restored to Ask");
        EN_MAP.put("说明：单站点在某个容器中明确设置为「允许」或「拒绝」时，优先级高于全局默认拒绝开关；Android 系统运行时权限仅在您同意网页授权后才会向系统申请。",
            "Per-container site Allow/Deny overrides take priority over global defaults. Android runtime permissions are requested only after you approve a site prompt.");
        EN_MAP.put("当前容器暂无已记录的站点 Cookie 数据", "No recorded site cookie data in this container");
        EN_MAP.put("快捷操作", "Quick Actions");
        EN_MAP.put("打开 Cookie 与保活控制台", "Open Cookie & Keep-Alive Console");
        EN_MAP.put("导入导出 Cookie 快照 · 自动保活调度", "Import/Export Cookie Snapshots · Keep-Alive");
        EN_MAP.put("清除当前容器全部已知站点 Cookie", "Clear All Known Site Cookies");
        EN_MAP.put("清除容器站点数据", "Clear Container Site Data");
        EN_MAP.put("全部清除", "Clear All");
        EN_MAP.put("会话 Cookie: ", "Session Cookies: ");
        EN_MAP.put(" · 全部 Cookie: ", " · Total Cookies: ");
        EN_MAP.put(" · 全部: ", " · Total: ");
        EN_MAP.put(" · 已绑定保活", " · Keep-Alive");
        EN_MAP.put("麦克风", "Microphone");
        EN_MAP.put("摄像头", "Camera");
        EN_MAP.put("位置信息", "Location");
        EN_MAP.put("受保护媒体 (DRM)", "Protected Media (DRM)");
        EN_MAP.put("语音通话与音频录制", "Voice calls & audio recording");
        EN_MAP.put("视频通话与拍照扫码", "Video calls & camera capture");
        EN_MAP.put("精确与粗略地理位置", "Precise & approximate geolocation");
        EN_MAP.put("加密流媒体播放标识 (Widevine)", "Encrypted media playback ID (Widevine)");
        EN_MAP.put("询问 (默认)", "Ask (Default)");
        EN_MAP.put("始终允许", "Always Allow");
        EN_MAP.put("询问", "Ask");
        EN_MAP.put("允许", "Allow");
        EN_MAP.put("拒绝", "Deny");
        EN_MAP.put("默认拒绝", "Default Deny");
        EN_MAP.put("网站权限请求", "Site Permission Request");
        EN_MAP.put("请求使用：", "Requests access to: ");
        EN_MAP.put("所属容器：", "Container: ");
        EN_MAP.put("仅本次允许", "Allow Once");
        EN_MAP.put("始终允许此容器", "Always Allow in Container");
        EN_MAP.put("系统权限未授予，已拒绝本次网站请求", "System permission denied; site request rejected");
        EN_MAP.put("已清除「", "Cleared \"");
        EN_MAP.put("」数据 (", "\" data (");
        EN_MAP.put(" 条 Cookie)", " cookies)");

        // Phase 3A.6: Dual-Store Extensions Hub & Userscripts
        EN_MAP.put("扩展应用", "Extensions");
        EN_MAP.put("扩展与工具", "Extensions & Tools");
        EN_MAP.put("扩展管理", "Extension Manager");
        EN_MAP.put("管理扩展", "Manage");
        EN_MAP.put("已安装扩展", "Installed Extensions");
        EN_MAP.put("快捷工具", "Quick Tools");
        EN_MAP.put("扩展商店", "Extension Stores");
        EN_MAP.put("商店下载", "Install URL");
        EN_MAP.put("本地导入", "Import File");
        EN_MAP.put("暂无已安装扩展，点击下方商店或「本地导入」安装 Chrome / Edge CRX 扩展",
            "No extensions installed. Open a store below or tap Import File to install Chrome / Edge CRX.");
        EN_MAP.put("完整兼容", "Full Compat");
        EN_MAP.put("部分兼容", "Partial Compat");
        EN_MAP.put("推荐原生替代", "Native Alt");
        EN_MAP.put("打开弹窗", "Open Popup");
        EN_MAP.put("选项页", "Options");
        EN_MAP.put("启用扩展", "Enable Extension");
        EN_MAP.put("隐身可用", "Allow in Stealth");
        EN_MAP.put("允许隐身", "Stealth");
        EN_MAP.put("卸载扩展", "Uninstall Extension");
        EN_MAP.put("确认安装扩展", "Confirm Extension Install");
        EN_MAP.put("安装扩展", "Install Extension");
        EN_MAP.put("解析扩展中...", "Parsing extension...");
        EN_MAP.put("已安装扩展「", "Installed extension \"");
        EN_MAP.put("未安装任何扩展", "No extensions installed");
        EN_MAP.put("页内查找", "Find in Page");
        EN_MAP.put("开发者工具", "DevTools");
        EN_MAP.put("多容器切换", "Containers");
        EN_MAP.put("代理订阅池", "Proxy Pool");
        EN_MAP.put("油猴脚本", "Userscripts");
        EN_MAP.put("一键清数据", "Privacy Data");
        EN_MAP.put("添加桌面App", "Add to Home");
        EN_MAP.put("Chrome 应用商店", "Chrome Web Store");
        EN_MAP.put("Edge 外接程序", "Edge Add-ons");
        EN_MAP.put("脚本猫市场", "ScriptCat");
        EN_MAP.put("当前页脚本", "Page Scripts");
        EN_MAP.put("当前页面运行脚本: ", "Scripts on page: ");
        EN_MAP.put("从商店链接 / 扩展 ID 安装", "Install from Store URL / ID");
        EN_MAP.put("输入 Chrome/Edge 扩展商店链接或 32 位扩展 ID...",
            "Paste Chrome/Edge store URL or 32-char extension ID...");
        EN_MAP.put("开始下载并解析", "Download & Parse");
        EN_MAP.put("扩展权限与兼容性声明", "Permissions & Compatibility");
        EN_MAP.put("当前版本声明权限: 无特殊权限", "Declared permissions: None");
        EN_MAP.put("+ 新建脚本", "+ New Script");
        EN_MAP.put("新建用户脚本", "New Userscript");
        EN_MAP.put("URL 安装", "URL Install");
        EN_MAP.put("脚本市场", "Markets");
        EN_MAP.put("全部更新", "Check Updates");
        EN_MAP.put("选择脚本市场", "Choose Script Market");
        EN_MAP.put("确定要卸载扩展「", "Uninstall extension \"");
        EN_MAP.put("」吗？其本地存储也会被一并删除。", "\"? Local storage will also be removed.");
        EN_MAP.put("已卸载扩展", "Extension uninstalled");
        EN_MAP.put(" · 当前为受保护页面，请在普通网页使用", " · Protected page; use on normal websites");

        // Beta.21: Native Remote MCP Relay
        EN_MAP.put("远程中继 (云端连控)", "Remote Relay (Cloud Control)");
        EN_MAP.put("远程中继", "Remote Relay");
        EN_MAP.put("中继地址", "Relay URL");
        EN_MAP.put("访问令牌", "Access Token");
        EN_MAP.put("输入 Relay Token", "Enter Relay Token");
        EN_MAP.put("出口通道", "Exit Proxy");
        EN_MAP.put("自动", "Auto");
        EN_MAP.put("自定义代理", "Custom Proxy");
        EN_MAP.put("直连", "Direct");
        EN_MAP.put("保存并连接", "Save & Connect");
        EN_MAP.put("未开启", "Off");
        EN_MAP.put("连接中...", "Connecting...");
        EN_MAP.put("重连中...", "Reconnecting...");
        EN_MAP.put("重连中: ", "Reconnecting: ");
        EN_MAP.put("连接错误", "Connection Error");
        EN_MAP.put("已连接", "Connected");
        EN_MAP.put("经 ", "via ");
        EN_MAP.put(" 次请求", " reqs");
        EN_MAP.put("远程中继正在连接...", "Connecting remote relay...");
        EN_MAP.put("已停止远程中继", "Remote relay stopped");
        EN_MAP.put("请填写有效的中继地址 (wss:// 或 ws://)", "Enter a valid relay URL (wss:// or ws://)");
        EN_MAP.put("请填写远程中继访问令牌", "Enter remote relay access token");
        EN_MAP.put("请填写有效的自定义代理地址 (如 http://127.0.0.1:7890)", "Enter a valid proxy URL (e.g. http://127.0.0.1:7890)");
        EN_MAP.put("Veil MCP + 远程中继在线", "Veil MCP + Remote Relay Online");
        EN_MAP.put("Veil 远程中继运行中", "Veil Remote Relay Running");
        EN_MAP.put("MCP 在线 · 远程中继重连中", "MCP Online · Relay Reconnecting");
        EN_MAP.put("远程中继在线 · 等待本地 MCP", "Remote Relay Online · Waiting for Local MCP");
        EN_MAP.put("远程中继重连中 · 点击返回浏览器", "Remote Relay Reconnecting · Tap to return");
    }
}
