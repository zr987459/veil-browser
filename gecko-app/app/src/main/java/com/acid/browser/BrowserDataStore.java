package com.acid.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.FileObserver;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import com.acid.browser.download.DownloadItem;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Data repository for browser bookmarks, browsing history, and global user preferences.
 *
 * Parsing policy: one corrupt record must never invalidate the whole collection. Every
 * element is decoded inside its own try/catch and skipped (with a log line) when it is
 * unreadable, so a single bad entry cannot silently wipe or freeze user data.
 */
public class BrowserDataStore {

    private static final String TAG = "AcidDataStore";

    public static final String PREF_NAME = "acid_browser_data";
    public static final String PREF_BOOKMARKS = BookmarkRepository.PREF_BOOKMARKS;
    public static final String PREF_HISTORY = HistoryRepository.PREF_HISTORY;
    public static final String PREF_DOWNLOADS = "downloads";
    public static final String PREF_SAVED_TABS = TabSessionRepository.PREF_SAVED_TABS;
    public static final String PREF_PAGE_ZOOM_HOSTS = "page_zoom_hosts";
    public static final String PREF_CONTAINER_PINNED_TARGETS = "container_pinned_targets";
    private static final String PREF_SETTINGS_PENDING_SYNC = "settings_pending_json_sync";
    private static final String LEGACY_PREF_ACTIVITY = "acid_browser_prefs";

    public static final int SEARCH_GOOGLE = 0;
    public static final int SEARCH_BAIDU = 1;
    public static final int SEARCH_BING = 2;
    public static final int SEARCH_DUCKDUCKGO = 3;
    public static final int SEARCH_CUSTOM = 4;

    public static final String[] SEARCH_ENGINE_NAMES = new String[] {
        "Google", "百度 (Baidu)", "必应 (Bing)", "DuckDuckGo", "自定义"
    };

    public static final String[] SEARCH_ENGINE_URLS = new String[] {
        "https://www.google.com/search?q=%s",
        "https://www.baidu.com/s?wd=%s",
        "https://www.bing.com/search?q=%s",
        "https://duckduckgo.com/?q=%s",
        ""
    };

    public static final int HOME_ACID = 0;
    public static final int HOME_BLANK = 1;
    public static final int HOME_CUSTOM = 2;

    public static final String[] HOME_TYPE_NAMES = new String[] {
        "Acid 默认首页", "空白页 (about:blank)", "自定义网址"
    };

    public static class EntryItem {
        public final String title;
        public final String url;
        public final long time;
        public final String folder;
        public final String containerId;

        public EntryItem(String title, String url) {
            this(title, url, 0L, "", "");
        }

        public EntryItem(String title, String url, long time) {
            this(title, url, time, "", "");
        }

        public EntryItem(String title, String url, String folder) {
            this(title, url, 0L, folder, "");
        }

        public EntryItem(String title, String url, long time, String folder) {
            this(title, url, time, folder, "");
        }

        public EntryItem(String title, String url, long time, String folder, String containerId) {
            this.title = title != null ? title : "";
            this.url = url != null ? url : "";
            this.time = time;
            this.folder = NetscapeBookmarkCodec.normalizeFolderPath(folder);
            this.containerId = containerId != null ? containerId.trim() : "";
        }
    }

    public interface OnSettingsChangedListener {
        void onSettingsChanged();
    }

    public interface OnBookmarksChangedListener {
        void onBookmarksChanged();
    }

    public interface OnHistoryChangedListener {
        void onHistoryChanged();
    }

    public interface CallbackDispatcher {
        void dispatch(Runnable action);
    }

    private final Context mContext;
    private final SharedPreferences mPrimaryPrefsOverride;
    private final SharedPreferences mLegacyPrefsOverride;
    private final Map<AcidSettings.SettingKey<?>, CopyOnWriteArrayList<AcidSettings.KeyObserver<?>>> mKeyObservers =
        new ConcurrentHashMap<AcidSettings.SettingKey<?>, CopyOnWriteArrayList<AcidSettings.KeyObserver<?>>>();
    private final Map<AcidSettings.BoolKey, StateSource.BoolState> mBoolStateCache =
        new ConcurrentHashMap<AcidSettings.BoolKey, StateSource.BoolState>();
    private File mSettingsJsonFile = null;
    private File mBookmarksJsonFile = null;
    private File mHistoryJsonFile = null;
    private File mWorkspaceDir = null;
    private final BookmarkRepository mBookmarkRepo;
    private final HistoryRepository mHistoryRepo;
    private final TabSessionRepository mTabSessionRepo;
    private OnSettingsChangedListener mSettingsChangedListener = null;
    private CallbackDispatcher mDispatcher = null;
    private FileObserver mFileObserver = null;
    private volatile long mLastSelfSaveTime = 0;
    private volatile String mLastSyncedSettingsJson = null;
    private final AtomicLong mSettingsRevision = new AtomicLong(0);
    private final Object mSettingsFileLock = new Object();
    private final Object mSettingsStateLock = new Object();
    private final Object mDownloadsLock = new Object();
    private final Object mPinnedTargetsLock = new Object();

    public BrowserDataStore(Context context) {
        mContext = context.getApplicationContext();
        mPrimaryPrefsOverride = null;
        mLegacyPrefsOverride = null;
        mBookmarkRepo = new BookmarkRepository(mContext, null, null);
        mHistoryRepo = new HistoryRepository(mContext, null, null);
        mTabSessionRepo = new TabSessionRepository(mContext, null);
    }

    BrowserDataStore(SharedPreferences primary, SharedPreferences legacy, File settingsJsonFile) {
        this(primary, legacy, settingsJsonFile, null, null);
    }

    BrowserDataStore(SharedPreferences primary, SharedPreferences legacy, File settingsJsonFile, File bookmarksJsonFile) {
        this(primary, legacy, settingsJsonFile, bookmarksJsonFile, null);
    }

    BrowserDataStore(SharedPreferences primary, SharedPreferences legacy, File settingsJsonFile, File bookmarksJsonFile, File historyJsonFile) {
        mContext = null;
        mPrimaryPrefsOverride = primary;
        mLegacyPrefsOverride = legacy;
        mSettingsJsonFile = settingsJsonFile;
        mBookmarksJsonFile = bookmarksJsonFile;
        mHistoryJsonFile = historyJsonFile;
        mBookmarkRepo = new BookmarkRepository(null, primary, bookmarksJsonFile);
        mHistoryRepo = new HistoryRepository(null, primary, historyJsonFile);
        mTabSessionRepo = new TabSessionRepository(null, primary);
    }

    public static BrowserDataStore createInMemoryForTest(SharedPreferences primary) {
        return new BrowserDataStore(primary, primary, null);
    }

    SharedPreferences prefs() {
        return mPrimaryPrefsOverride != null
            ? mPrimaryPrefsOverride
            : mContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    SharedPreferences legacyPrefs() {
        return mLegacyPrefsOverride != null
            ? mLegacyPrefsOverride
            : mContext.getSharedPreferences(LEGACY_PREF_ACTIVITY, Context.MODE_PRIVATE);
    }

    public void setWorkspaceDir(File workspaceDir) {
        if (workspaceDir != null) {
            mWorkspaceDir = workspaceDir;
            if (!workspaceDir.exists()) {
                workspaceDir.mkdirs();
            }
            mSettingsJsonFile = new File(workspaceDir, "settings.json");
            mBookmarksJsonFile = new File(workspaceDir, "bookmarks.json");
            mHistoryJsonFile = new File(workspaceDir, "history.json");
            mBookmarkRepo.setJsonFile(mBookmarksJsonFile);
            mHistoryRepo.setJsonFile(mHistoryJsonFile);
            syncSettingsJsonFile();
            syncBookmarksJsonFile();
            syncHistoryJsonFile();
            syncDefaultHomepage();
            startWatchingSettingsFile();
        }
    }

    public File getWorkspaceDir() {
        return mWorkspaceDir;
    }

    public void syncDefaultHomepage() {
        if (mWorkspaceDir == null || mContext == null) return;
        File homepageDir = new File(mWorkspaceDir, "homepage");
        File targetIndex = new File(homepageDir, "index.html");
        boolean shouldSync = !targetIndex.exists() || targetIndex.length() == 0;
        if (!shouldSync) {
            String existing = AcidIo.readFileUtf8OrEmpty(targetIndex, 256 * 1024);
            if (existing.contains("<!-- ACID_DEFAULT_HOMEPAGE -->") || existing.contains("id=\"quote-text\">你可以让Agent帮你自定义主页</div>")) {
                shouldSync = true;
            }
        }
        if (shouldSync) {
            String html = AcidIo.readAssetUtf8OrEmpty(mContext, "homepage/index.html");
            if (!html.isEmpty()) {
                AcidIo.writeFileUtf8Safe(targetIndex, html);
            }
        }
    }

    public synchronized void startWatchingSettingsFile() {
        if (mSettingsJsonFile == null && mBookmarksJsonFile == null && mHistoryJsonFile == null) return;
        if (mFileObserver != null) {
            try { mFileObserver.stopWatching(); } catch (Exception e) {}
            mFileObserver = null;
        }
        try {
            File targetFile = mSettingsJsonFile != null ? mSettingsJsonFile
                : (mBookmarksJsonFile != null ? mBookmarksJsonFile : mHistoryJsonFile);
            File parent = targetFile.getParentFile();
            if (parent != null && parent.exists()) {
                mFileObserver = new FileObserver(parent.getAbsolutePath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
                    @Override
                    public void onEvent(int event, String path) {
                        if (path == null) return;
                        String fileName = new File(path).getName();
                        if ("settings.json".equals(fileName)) {
                            reloadSettingsFromObserver();
                        } else if ("bookmarks.json".equals(fileName)) {
                            mBookmarkRepo.reloadBookmarksFromObserver();
                        } else if ("history.json".equals(fileName)) {
                            mHistoryRepo.reloadHistoryFromObserver();
                        }
                    }
                };
                mFileObserver.startWatching();
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not start FileObserver on workspace directory", e);
        }
    }

    /**
     * Stops the inotify FileObserver and releases OS watch descriptors.
     */
    public synchronized void stopWatchingSettingsFile() {
        if (mFileObserver != null) {
            try {
                mFileObserver.stopWatching();
            } catch (Exception ignored) {}
            mFileObserver = null;
        }
    }

    public void setOnSettingsChangedListener(OnSettingsChangedListener l) {
        mSettingsChangedListener = l;
    }

    public boolean hasSettingsChangedListener() {
        return mSettingsChangedListener != null;
    }

    public void setOnBookmarksChangedListener(OnBookmarksChangedListener l) {
        mBookmarkRepo.setOnBookmarksChangedListener(l);
    }

    public void setOnBookmarksMutatedListener(Runnable l) {
        mBookmarkRepo.setOnBookmarksMutatedListener(l);
    }

    public void setOnHistoryChangedListener(OnHistoryChangedListener l) {
        mHistoryRepo.setOnHistoryChangedListener(l);
    }

    public void setCallbackDispatcher(CallbackDispatcher dispatcher) {
        mDispatcher = dispatcher;
        mBookmarkRepo.setCallbackDispatcher(dispatcher);
        mHistoryRepo.setCallbackDispatcher(dispatcher);
    }

    private void dispatchCallback(Runnable action) {
        if (mDispatcher != null) {
            mDispatcher.dispatch(action);
        } else {
            action.run();
        }
    }

    public File getSettingsJsonFile() {
        return mSettingsJsonFile;
    }

    public File getBookmarksJsonFile() {
        return mBookmarksJsonFile;
    }

    public File getHistoryJsonFile() {
        return mHistoryJsonFile;
    }

    public void syncSettingsJsonFile() {
        synchronized (mSettingsFileLock) {
            if (mSettingsJsonFile == null) return;
            boolean pending;
            synchronized (mSettingsStateLock) {
                pending = prefs().getBoolean(PREF_SETTINGS_PENDING_SYNC, false);
            }
            if (!pending && mSettingsJsonFile.exists()) {
                reloadFromJsonFile(false);
            } else {
                saveToJsonFile();
            }
        }
    }

    public void syncBookmarksJsonFile() {
        mBookmarkRepo.syncJsonFile();
    }

    public void syncHistoryJsonFile() {
        mHistoryRepo.syncJsonFile();
    }

    // =========================================================================
    // Generic Declarative Settings Accessors & Reactive State Bindings
    // =========================================================================

    public <T> T get(AcidSettings.SettingKey<T> key) {
        return key.read(prefs(), legacyPrefs());
    }

    public <T> boolean set(final AcidSettings.SettingKey<T> key, T value) {
        final T sanitized = key.sanitize(value);
        final boolean changed;
        final long rev;
        synchronized (mSettingsStateLock) {
            T previous = get(key);
            changed = (previous == null) ? (sanitized != null) : !previous.equals(sanitized);

            SharedPreferences.Editor ed = prefs().edit();
            key.write(ed, sanitized);
            if (key.exportToJson) {
                ed.putBoolean(PREF_SETTINGS_PENDING_SYNC, true);
            }
            ed.apply();
            rev = key.exportToJson ? mSettingsRevision.incrementAndGet() : 0L;
        }

        if (key.exportToJson) {
            if (AcidAsync.isMainThread()) {
                AcidAsync.runSerialized(new Runnable() {
                    @Override
                    public void run() {
                        saveToJsonFileForRevision(rev);
                    }
                });
            } else {
                saveToJsonFileForRevision(rev);
            }
        }
        if (changed) {
            notifyKeyObservers(key, sanitized);
        }
        return changed;
    }

    public <T> void observe(AcidSettings.SettingKey<T> key, AcidSettings.KeyObserver<T> observer) {
        if (key == null || observer == null) return;
        CopyOnWriteArrayList<AcidSettings.KeyObserver<?>> list = mKeyObservers.get(key);
        if (list == null) {
            CopyOnWriteArrayList<AcidSettings.KeyObserver<?>> created =
                new CopyOnWriteArrayList<AcidSettings.KeyObserver<?>>();
            CopyOnWriteArrayList<AcidSettings.KeyObserver<?>> existing = mKeyObservers.putIfAbsent(key, created);
            list = existing != null ? existing : created;
        }
        if (!list.contains(observer)) {
            list.add(observer);
        }
    }

    public <T> void unobserve(AcidSettings.SettingKey<T> key, AcidSettings.KeyObserver<T> observer) {
        if (key == null || observer == null) return;
        CopyOnWriteArrayList<AcidSettings.KeyObserver<?>> list = mKeyObservers.get(key);
        if (list != null) {
            list.remove(observer);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> void notifyKeyObservers(final AcidSettings.SettingKey<T> key, final T newVal) {
        final CopyOnWriteArrayList<AcidSettings.KeyObserver<?>> list = mKeyObservers.get(key);
        if (list == null || list.isEmpty()) return;
        dispatchCallback(new Runnable() {
            @Override
            public void run() {
                for (AcidSettings.KeyObserver<?> raw : list) {
                    ((AcidSettings.KeyObserver<T>) raw).onSettingChanged(newVal);
                }
            }
        });
    }

    /**
     * Returns a cached {@link StateSource.BoolState} view over a persisted {@link AcidSettings.BoolKey}
     * so UI switches and menu tiles bind directly to settings without manual listener glue.
     */
    public StateSource.BoolState boolState(final AcidSettings.BoolKey key) {
        StateSource.BoolState cached = mBoolStateCache.get(key);
        if (cached != null) return cached;

        final CopyOnWriteArrayList<StateSource.Observer> stateObservers =
            new CopyOnWriteArrayList<StateSource.Observer>();

        observe(key, new AcidSettings.KeyObserver<Boolean>() {
            @Override
            public void onSettingChanged(Boolean newValue) {
                boolean b = newValue != null && newValue.booleanValue();
                for (StateSource.Observer obs : stateObservers) {
                    obs.onChanged(b);
                }
            }
        });

        StateSource.BoolState created = new StateSource.BoolState() {
            @Override
            public boolean get() {
                return BrowserDataStore.this.get(key).booleanValue();
            }

            @Override
            public void set(boolean value) {
                BrowserDataStore.this.set(key, Boolean.valueOf(value));
            }

            @Override
            public void toggle() {
                set(!get());
            }

            @Override
            public void observe(StateSource.Observer observer) {
                if (observer != null && !stateObservers.contains(observer)) {
                    stateObservers.add(observer);
                }
            }

            @Override
            public void unobserve(StateSource.Observer observer) {
                if (observer != null) {
                    stateObservers.remove(observer);
                }
            }
        };
        StateSource.BoolState race = mBoolStateCache.putIfAbsent(key, created);
        return race != null ? race : created;
    }

    public static String searchEngineToString(int idx) {
        return AcidSettings.SEARCH_ENGINE.indexToCode(idx);
    }

    public static int searchEngineFromString(String str) {
        return AcidSettings.SEARCH_ENGINE.codeToIndex(str);
    }

    public static String homeTypeToString(int type) {
        return AcidSettings.HOME_TYPE.indexToCode(type);
    }

    public static int homeTypeFromString(String str) {
        return AcidSettings.HOME_TYPE.codeToIndex(str);
    }

    @SuppressWarnings("unchecked")
    private <T> void exportSingleKey(JSONObject out, AcidSettings.SettingKey<T> key) throws Exception {
        key.writeToJson(out, get(key));
    }

    public JSONObject exportToJson() {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < AcidSettings.ALL_KEYS.size(); i++) {
                AcidSettings.SettingKey<?> k = AcidSettings.ALL_KEYS.get(i);
                if (k.exportToJson) {
                    exportSingleKey(o, k);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to export settings to JSON", e);
        }
        return o;
    }

    public void saveToJsonFile() {
        saveToJsonFileForRevision(0);
    }

    private void saveToJsonFileForRevision(long expectedRevision) {
        synchronized (mSettingsFileLock) {
            if (mSettingsJsonFile == null) return;
            if (expectedRevision > 0 && expectedRevision < mSettingsRevision.get()) {
                return;
            }
            try {
                mLastSelfSaveTime = System.currentTimeMillis();
                final JSONObject o;
                synchronized (mSettingsStateLock) {
                    o = exportToJson();
                }
                String jsonText = o.toString(2);
                AcidIo.writeFileUtf8(mSettingsJsonFile, jsonText);
                mLastSyncedSettingsJson = jsonText;
                synchronized (mSettingsStateLock) {
                    if (expectedRevision <= 0 || expectedRevision == mSettingsRevision.get()) {
                        prefs().edit().putBoolean(PREF_SETTINGS_PENDING_SYNC, false).apply();
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to save settings.json", e);
            }
        }
    }

    private void reloadSettingsFromObserver() {
        reloadSettingsInternal(false, true);
    }

    private static final class ChangedKeyEntry<T> {
        final AcidSettings.SettingKey<T> key;
        final T newValue;

        ChangedKeyEntry(AcidSettings.SettingKey<T> key, T newValue) {
            this.key = key;
            this.newValue = newValue;
        }

        void notifyOn(BrowserDataStore store) {
            store.notifyKeyObservers(key, newValue);
        }
    }

    private <T> ChangedKeyEntry<T> stageKeyFromJson(
        JSONObject json,
        SharedPreferences.Editor ed,
        AcidSettings.SettingKey<T> key
    ) throws Exception {
        if (!key.exportToJson || !json.has(key.jsonKey)) return null;
        T oldVal = get(key);
        T nextVal = key.sanitize(key.parseFromJson(json.get(key.jsonKey)));
        key.write(ed, nextVal);
        boolean changed = (oldVal == null) ? (nextVal != null) : !oldVal.equals(nextVal);
        return changed ? new ChangedKeyEntry<T>(key, nextVal) : null;
    }

    public boolean reloadFromJsonFile() {
        return reloadFromJsonFile(false);
    }

    public boolean reloadFromJsonFile(boolean forceOverwritePending) {
        return reloadSettingsInternal(forceOverwritePending, false);
    }

    /**
     * Applies restored backup settings directly under {@link #mSettingsFileLock} and persists
     * the resulting normalized {@code settings.json} without triggering redundant reloads.
     */
    public void applyRestoredSettingsJson(JSONObject backupSettings, boolean overwriteMode) throws IOException {
        final List<ChangedKeyEntry<?>> changedEntries = new ArrayList<ChangedKeyEntry<?>>();
        synchronized (mSettingsFileLock) {
            try {
                synchronized (mSettingsStateLock) {
                    SharedPreferences.Editor ed = prefs().edit();
                    for (int i = 0; i < AcidSettings.ALL_KEYS.size(); i++) {
                        ChangedKeyEntry<?> diff = applyRestoredSingleKey(
                            backupSettings, overwriteMode, ed, AcidSettings.ALL_KEYS.get(i)
                        );
                        if (diff != null) {
                            changedEntries.add(diff);
                        }
                    }
                    ed.putBoolean(PREF_SETTINGS_PENDING_SYNC, false);
                    ed.apply();
                    mSettingsRevision.incrementAndGet();
                }
                if (mSettingsJsonFile != null) {
                    mLastSelfSaveTime = System.currentTimeMillis();
                    final JSONObject o;
                    synchronized (mSettingsStateLock) {
                        o = exportToJson();
                    }
                    String jsonText = o.toString(2);
                    AcidIo.writeFileUtf8(mSettingsJsonFile, jsonText);
                    mLastSyncedSettingsJson = jsonText;
                }
            } catch (IOException ioe) {
                throw ioe;
            } catch (Exception e) {
                throw new IOException("恢复浏览器设置失败: " + e.getMessage(), e);
            }
        }
        notifySettingsChangedEntries(changedEntries);
    }

    private <T> ChangedKeyEntry<T> applyRestoredSingleKey(
        JSONObject backupSettings,
        boolean overwriteMode,
        SharedPreferences.Editor ed,
        AcidSettings.SettingKey<T> key
    ) throws Exception {
        if (!key.exportToJson) return null;
        T oldVal = get(key);
        final T nextVal;
        if (backupSettings != null && backupSettings.has(key.jsonKey)) {
            nextVal = key.sanitize(key.parseFromJson(backupSettings.get(key.jsonKey)));
        } else if (overwriteMode) {
            nextVal = key.defaultValue;
        } else {
            nextVal = oldVal;
        }
        key.write(ed, nextVal);
        boolean changed = (oldVal == null) ? (nextVal != null) : !oldVal.equals(nextVal);
        return changed ? new ChangedKeyEntry<T>(key, nextVal) : null;
    }

    private void notifySettingsChangedEntries(List<ChangedKeyEntry<?>> changedEntries) {
        for (int i = 0; i < changedEntries.size(); i++) {
            changedEntries.get(i).notifyOn(this);
        }
        if (mSettingsChangedListener != null) {
            dispatchCallback(new Runnable() {
                @Override
                public void run() {
                    if (mSettingsChangedListener != null) {
                        mSettingsChangedListener.onSettingsChanged();
                    }
                }
            });
        }
    }

    private boolean reloadSettingsInternal(boolean forceOverwritePending, boolean checkObserverBaseline) {
        final List<ChangedKeyEntry<?>> changedEntries = new ArrayList<ChangedKeyEntry<?>>();
        synchronized (mSettingsFileLock) {
            if (mSettingsJsonFile == null || !mSettingsJsonFile.exists()) return false;
            if (!forceOverwritePending) {
                synchronized (mSettingsStateLock) {
                    if (prefs().getBoolean(PREF_SETTINGS_PENDING_SYNC, false)) {
                        return false;
                    }
                }
            }
            try {
                String content = AcidIo.readFileUtf8(mSettingsJsonFile);
                if (checkObserverBaseline && content.equals(mLastSyncedSettingsJson)) {
                    return false;
                }
                JSONObject o = new JSONObject(content);
                mLastSyncedSettingsJson = content;

                synchronized (mSettingsStateLock) {
                    SharedPreferences.Editor ed = prefs().edit();
                    for (int i = 0; i < AcidSettings.ALL_KEYS.size(); i++) {
                        ChangedKeyEntry<?> diff = stageKeyFromJson(o, ed, AcidSettings.ALL_KEYS.get(i));
                        if (diff != null) {
                            changedEntries.add(diff);
                        }
                    }
                    ed.putBoolean(PREF_SETTINGS_PENDING_SYNC, false);
                    ed.apply();
                    mSettingsRevision.incrementAndGet();
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to reload settings from " + mSettingsJsonFile, e);
                return false;
            }
        }
        for (int i = 0; i < changedEntries.size(); i++) {
            changedEntries.get(i).notifyOn(this);
        }
        if (mSettingsChangedListener != null) {
            dispatchCallback(new Runnable() {
                @Override
                public void run() {
                    if (mSettingsChangedListener != null) {
                        mSettingsChangedListener.onSettingsChanged();
                    }
                }
            });
        }
        return true;
    }

    // Convenience typed delegates (backed by AcidSettings registry)
    public boolean isDarkMode() { return get(AcidSettings.DARK_MODE).booleanValue(); }
    public void setDarkMode(boolean dark) { set(AcidSettings.DARK_MODE, Boolean.valueOf(dark)); }

    public boolean isFullscreenEnabled() { return get(AcidSettings.FULLSCREEN_ENABLED).booleanValue(); }
    public void setFullscreenEnabled(boolean enabled) { set(AcidSettings.FULLSCREEN_ENABLED, Boolean.valueOf(enabled)); }

    public boolean isShowAccountStrip() { return get(AcidSettings.SHOW_ACCOUNT_STRIP).booleanValue(); }
    public void setShowAccountStrip(boolean show) { set(AcidSettings.SHOW_ACCOUNT_STRIP, Boolean.valueOf(show)); }

    public boolean isAccountStripCollapsed() { return get(AcidSettings.ACCOUNT_STRIP_COLLAPSED).booleanValue(); }
    public void setAccountStripCollapsed(boolean collapsed) { set(AcidSettings.ACCOUNT_STRIP_COLLAPSED, Boolean.valueOf(collapsed)); }

    public boolean isAdBlockEnabled() { return get(AcidSettings.ADBLOCK_ENABLED).booleanValue(); }
    public void setAdBlockEnabled(boolean enabled) { set(AcidSettings.ADBLOCK_ENABLED, Boolean.valueOf(enabled)); }

    public int getAppLaunchPolicy() { return get(AcidSettings.APP_LAUNCH_POLICY).intValue(); }
    public void setAppLaunchPolicy(int policy) { set(AcidSettings.APP_LAUNCH_POLICY, Integer.valueOf(policy)); }

    public int getAdBlockBlockedCount() { return get(AcidSettings.ADBLOCK_BLOCKED_COUNT).intValue(); }
    public void setAdBlockBlockedCount(int count) { set(AcidSettings.ADBLOCK_BLOCKED_COUNT, Integer.valueOf(count)); }

    public String getAdBlockSubscriptionUrl() { return get(AcidSettings.ADBLOCK_SUBSCRIPTION_URL); }
    public void setAdBlockSubscriptionUrl(String url) { set(AcidSettings.ADBLOCK_SUBSCRIPTION_URL, url); }

    public int getSearchEngineIndex() { return get(AcidSettings.SEARCH_ENGINE).intValue(); }
    public void setSearchEngineIndex(int index) { set(AcidSettings.SEARCH_ENGINE, Integer.valueOf(index)); }

    public String getCustomSearchEngineUrl() { return get(AcidSettings.SEARCH_ENGINE_CUSTOM_URL); }
    public void setCustomSearchEngineUrl(String url) { set(AcidSettings.SEARCH_ENGINE_CUSTOM_URL, url); }

    public String buildSearchUrl(String query) {
        if (query == null) query = "";
        int idx = getSearchEngineIndex();
        String template = null;
        if (idx >= 0 && idx < SEARCH_ENGINE_URLS.length - 1) {
            template = SEARCH_ENGINE_URLS[idx];
        } else if (idx == SEARCH_CUSTOM) {
            String custom = getCustomSearchEngineUrl();
            if (!TextUtils.isEmpty(custom)) {
                template = custom;
            }
        }
        if (TextUtils.isEmpty(template)) {
            template = SEARCH_ENGINE_URLS[SEARCH_BING];
        }

        try {
            String encoded = java.net.URLEncoder.encode(query, "UTF-8");
            if (template.contains("%s")) {
                return template.replace("%s", encoded);
            } else {
                return template + encoded;
            }
        } catch (Exception e) {
            return "https://www.google.com/search?q=" + query;
        }
    }

    public int getHomeType() { return get(AcidSettings.HOME_TYPE).intValue(); }
    public void setHomeType(int type) { set(AcidSettings.HOME_TYPE, Integer.valueOf(type)); }

    public int getDownloaderEngine() { return get(AcidSettings.DOWNLOADER_ENGINE).intValue(); }
    public void setDownloaderEngine(int engine) { set(AcidSettings.DOWNLOADER_ENGINE, Integer.valueOf(engine)); }

    public int getLanguageIndex() { return get(AcidSettings.LANGUAGE).intValue(); }
    public void setLanguageIndex(int langIndex) { set(AcidSettings.LANGUAGE, Integer.valueOf(langIndex)); }

    public int getWebTextZoom() { return get(AcidSettings.WEB_TEXT_ZOOM).intValue(); }
    public void setWebTextZoom(int zoom) { set(AcidSettings.WEB_TEXT_ZOOM, Integer.valueOf(zoom)); }

    public int getPageZoomForHost(String urlOrHost) {
        String host = VeilCookieManager.extractRawHost(urlOrHost);
        if (host.isEmpty()) return 100;
        synchronized (mSettingsStateLock) {
            try {
                String raw = prefs().getString(PREF_PAGE_ZOOM_HOSTS, "");
                if (raw == null || raw.isEmpty()) return 100;
                JSONObject obj = new JSONObject(raw);
                if (!obj.has(host)) return 100;
                return VeilPinchZoom.clamp(obj.optInt(host, 100));
            } catch (Exception e) {
                return 100;
            }
        }
    }

    public void setPageZoomForHost(String urlOrHost, int percent) {
        String host = VeilCookieManager.extractRawHost(urlOrHost);
        if (host.isEmpty()) return;
        int clamped = VeilPinchZoom.clamp(percent);
        synchronized (mSettingsStateLock) {
            try {
                String raw = prefs().getString(PREF_PAGE_ZOOM_HOSTS, "");
                JSONObject obj = (raw != null && !raw.isEmpty()) ? new JSONObject(raw) : new JSONObject();
                if (clamped == 100) {
                    obj.remove(host);
                } else {
                    obj.put(host, clamped);
                }
                prefs().edit().putString(PREF_PAGE_ZOOM_HOSTS, obj.toString()).apply();
            } catch (Exception e) {
                Log.w(TAG, "Failed to persist page zoom for " + host, e);
            }
        }
    }

    public Map<String, Integer> getAllPageZoomHosts() {
        Map<String, Integer> result = new java.util.LinkedHashMap<String, Integer>();
        synchronized (mSettingsStateLock) {
            try {
                String raw = prefs().getString(PREF_PAGE_ZOOM_HOSTS, "");
                if (raw == null || raw.isEmpty()) return result;
                JSONObject obj = new JSONObject(raw);
                java.util.Iterator<String> keys = obj.keys();
                while (keys != null && keys.hasNext()) {
                    String k = keys.next();
                    if (k == null || k.trim().isEmpty()) continue;
                    int v = VeilPinchZoom.clamp(obj.optInt(k, 100));
                    if (v != 100) {
                        result.put(k.trim().toLowerCase(java.util.Locale.ROOT), v);
                    }
                }
            } catch (Exception ignored) {}
        }
        return result;
    }

    public String getContainerPinnedTargetsJson() {
        synchronized (mPinnedTargetsLock) {
            try {
                String raw = prefs().getString(PREF_CONTAINER_PINNED_TARGETS, "");
                return raw != null ? raw : "";
            } catch (Exception e) {
                Log.w(TAG, "Failed to read container pinned targets", e);
                return "";
            }
        }
    }

    public void saveContainerPinnedTargetsJson(String json) {
        String normalized = (json != null && !json.trim().isEmpty()) ? json.trim() : "{}";
        synchronized (mPinnedTargetsLock) {
            try {
                SharedPreferences p = prefs();
                String existing = p.getString(PREF_CONTAINER_PINNED_TARGETS, null);
                if (normalized.equals(existing)) {
                    return;
                }
                p.edit().putString(PREF_CONTAINER_PINNED_TARGETS, normalized).apply();
            } catch (Exception e) {
                Log.w(TAG, "Failed to persist container pinned targets", e);
            }
        }
    }

    public String getCustomHomeUrl() { return get(AcidSettings.HOME_CUSTOM_URL); }
    public void setCustomHomeUrl(String url) { set(AcidSettings.HOME_CUSTOM_URL, url); }

    public String getEffectiveHomeUrl() {
        int type = getHomeType();
        if (type == HOME_BLANK) {
            return "about:blank";
        }
        if (type == HOME_CUSTOM) {
            String custom = getCustomHomeUrl();
            if (!TextUtils.isEmpty(custom)) {
                custom = custom.trim();
                if (!custom.startsWith("http://") && !custom.startsWith("https://") && !custom.startsWith("file://") && !custom.startsWith("about:")) {
                    custom = "https://" + custom;
                }
                return custom;
            }
        }
        if (mWorkspaceDir != null) {
            File customHome = new File(new File(mWorkspaceDir, "homepage"), "index.html");
            if (customHome.exists() && customHome.isFile() && customHome.length() > 0) {
                return "file://" + customHome.getAbsolutePath();
            }
        }
        return BrowserController.HOME_URL;
    }

    public boolean isClearOnExit() { return get(AcidSettings.CLEAR_ON_EXIT).booleanValue(); }
    public void setClearOnExit(boolean val) { set(AcidSettings.CLEAR_ON_EXIT, Boolean.valueOf(val)); }

    public boolean isRestoreTabsOnStartup() { return get(AcidSettings.RESTORE_TABS_ON_STARTUP).booleanValue(); }
    public void setRestoreTabsOnStartup(boolean val) { set(AcidSettings.RESTORE_TABS_ON_STARTUP, Boolean.valueOf(val)); }

    public boolean isWebDebuggingEnabled() { return get(AcidSettings.WEB_DEBUGGING).booleanValue(); }
    public void setWebDebuggingEnabled(boolean enabled) { set(AcidSettings.WEB_DEBUGGING, Boolean.valueOf(enabled)); }

    public boolean isDoNotTrackEnabled() { return get(AcidSettings.DO_NOT_TRACK).booleanValue(); }
    public void setDoNotTrackEnabled(boolean enabled) { set(AcidSettings.DO_NOT_TRACK, Boolean.valueOf(enabled)); }

    public boolean isBlockImagesEnabled() { return get(AcidSettings.BLOCK_IMAGES).booleanValue(); }
    public void setBlockImagesEnabled(boolean enabled) { set(AcidSettings.BLOCK_IMAGES, Boolean.valueOf(enabled)); }

    public boolean isMcpServerEnabled() { return get(AcidSettings.MCP_ENABLED).booleanValue(); }
    public void setMcpServerEnabled(boolean enabled) { set(AcidSettings.MCP_ENABLED, Boolean.valueOf(enabled)); }

    public boolean isMcpAuthEnabled() { return get(AcidSettings.MCP_AUTH_ENABLED).booleanValue(); }
    public void setMcpAuthEnabled(boolean enabled) { set(AcidSettings.MCP_AUTH_ENABLED, Boolean.valueOf(enabled)); }

    public boolean isMcpLanEnabled() { return get(AcidSettings.MCP_LAN_ENABLED).booleanValue(); }
    public void setMcpLanEnabled(boolean enabled) { set(AcidSettings.MCP_LAN_ENABLED, Boolean.valueOf(enabled)); }

    public synchronized String getOrCreateMcpToken() {
        String token = get(AcidSettings.MCP_AUTH_TOKEN);
        if (token == null || token.trim().isEmpty()) {
            token = generateNewMcpToken();
        }
        return token;
    }

    public synchronized String generateNewMcpToken() {
        String token = java.util.UUID.randomUUID().toString().replace("-", "")
            + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        set(AcidSettings.MCP_AUTH_TOKEN, token);
        return token;
    }

    public void setMcpToken(String token) {
        set(AcidSettings.MCP_AUTH_TOKEN, token != null ? token.trim() : "");
    }

    public boolean isMcpRelayEnabled() {
        return get(AcidSettings.MCP_RELAY_ENABLED).booleanValue();
    }

    public void setMcpRelayEnabled(boolean enabled) {
        set(AcidSettings.MCP_RELAY_ENABLED, Boolean.valueOf(enabled));
    }

    public String getMcpRelayUrl() {
        return get(AcidSettings.MCP_RELAY_URL);
    }

    public void setMcpRelayUrl(String url) {
        set(AcidSettings.MCP_RELAY_URL, url != null ? url.trim() : "");
    }

    public String getMcpRelayToken() {
        return get(AcidSettings.MCP_RELAY_TOKEN);
    }

    public void setMcpRelayToken(String token) {
        set(AcidSettings.MCP_RELAY_TOKEN, token != null ? token.trim() : "");
    }

    public static String normalizeMcpRelayProxyMode(String mode) {
        if (mode == null) return "auto";
        String m = mode.trim().toLowerCase(java.util.Locale.ROOT);
        if ("custom".equals(m) || "direct".equals(m) || "auto".equals(m)) {
            return m;
        }
        return "auto";
    }

    public String getMcpRelayProxyMode() {
        return normalizeMcpRelayProxyMode(get(AcidSettings.MCP_RELAY_PROXY_MODE));
    }

    public void setMcpRelayProxyMode(String mode) {
        set(AcidSettings.MCP_RELAY_PROXY_MODE, normalizeMcpRelayProxyMode(mode));
    }

    public String getMcpRelayProxyUrl() {
        return get(AcidSettings.MCP_RELAY_PROXY_URL);
    }

    public void setMcpRelayProxyUrl(String proxyUrl) {
        set(AcidSettings.MCP_RELAY_PROXY_URL, proxyUrl != null ? proxyUrl.trim() : "");
    }

    // =========================================================================
    // Workspace & Browsing Data Cleanup Service
    // =========================================================================

    private static void deleteDirRecursively(File dir) {
        if (dir == null || !dir.exists()) return;
        if (dir.isDirectory()) {
            File[] children = dir.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteDirRecursively(child);
                }
            }
        }
        dir.delete();
    }

    /**
     * Removes temporary workspace files while strictly preserving user configuration,
     * userscripts, adblock rules, and bundled skills.
     */
    public int clearWorkspaceTempFiles(File workspaceDir) {
        if (workspaceDir == null || !workspaceDir.exists()) return 0;
        File[] files = workspaceDir.listFiles();
        if (files == null) return 0;

        int deletedCount = 0;
        for (File f : files) {
            String name = f.getName();
            if (AgentUploadManager.isProtectedWorkspaceName(name)) {
                continue;
            }
            if (f.isDirectory()) {
                deleteDirRecursively(f);
                deletedCount++;
            } else if (f.delete()) {
                deletedCount++;
            }
        }
        return deletedCount;
    }

    /**
     * Clears selected browser persistence categories and returns the number of categories purged.
     */
    public int clearBrowsingData(
        BrowserController controller,
        boolean clearCache,
        boolean clearCookies,
        boolean clearHistory,
        boolean clearStorage,
        boolean clearWorkspace
    ) {
        int count = 0;
        if (clearCache) {
            if (controller != null) {
                controller.clearAllCache();
            }
            try {
                FaviconManager.getInstance(mContext).clearAllCaches();
            } catch (Exception e) {
                Log.w(TAG, "Failed to clear favicon cache", e);
            }
            try {
                deleteDirRecursively(mContext.getCacheDir());
                if (android.os.Build.VERSION.SDK_INT >= 21) {
                    File codeCache = mContext.getCodeCacheDir();
                    if (codeCache != null) deleteDirRecursively(codeCache);
                }
                android.webkit.WebViewDatabase.getInstance(mContext).clearFormData();
                android.webkit.WebViewDatabase.getInstance(mContext).clearHttpAuthUsernamePassword();
            } catch (Exception e) {
                Log.w(TAG, "Failed to clear disk cache", e);
            }
            count++;
        }
        if (clearCookies) {
            try {
                android.webkit.CookieManager.getInstance().removeAllCookies(null);
                android.webkit.CookieManager.getInstance().flush();
                if (controller != null && controller.getContainerManager() != null) {
                    for (VeilContainerManager.Container c : controller.getContainerManager().listContainers()) {
                        if (c != null) {
                            controller.getContainerManager().clearKnownSiteHosts(c.id);
                        }
                    }
                }
                if (controller != null && controller.getGeckoRuntime() != null) {
                    controller.getGeckoRuntime().clearAllCachedCookieStats();
                }
                count++;
            } catch (Exception e) {
                Log.w(TAG, "Failed to clear cookies", e);
            }
        }
        if (clearHistory) {
            clearHistory();
            if (controller != null) {
                controller.clearAllHistory();
            }
            count++;
        }
        if (clearStorage) {
            try {
                android.webkit.WebStorage.getInstance().deleteAllData();
                android.webkit.GeolocationPermissions.getInstance().clearAll();
                count++;
            } catch (Exception e) {
                Log.w(TAG, "Failed to clear web storage", e);
            }
        }
        if (controller != null && controller.getGeckoRuntime() != null) {
            long geckoFlags = 0L;
            if (clearCache) {
                geckoFlags |= org.mozilla.geckoview.StorageController.ClearFlags.ALL_CACHES;
            }
            if (clearCookies) {
                geckoFlags |= org.mozilla.geckoview.StorageController.ClearFlags.COOKIES;
            }
            if (clearStorage) {
                geckoFlags |= org.mozilla.geckoview.StorageController.ClearFlags.SITE_DATA;
            }
            if (geckoFlags != 0L) {
                controller.getGeckoRuntime().clearStorageData(geckoFlags);
            }
        }
        if (clearWorkspace && controller != null) {
            clearWorkspaceTempFiles(controller.getWorkspaceDir());
            count++;
        }
        return count;
    }

    // =========================================================================
    // Bookmarks Repository Facade
    // =========================================================================

    public BookmarkRepository getBookmarkRepository() {
        return mBookmarkRepo;
    }

    public List<EntryItem> loadBookmarks() {
        return mBookmarkRepo.loadBookmarks();
    }

    public void saveBookmarks(List<EntryItem> list) {
        mBookmarkRepo.saveBookmarks(list);
    }

    public void saveBookmarks(List<EntryItem> list, boolean syncFile) {
        mBookmarkRepo.saveBookmarks(list, syncFile);
    }

    public boolean saveBookmarksToJsonFile() {
        return mBookmarkRepo.saveBookmarksToJsonFile();
    }

    public boolean saveBookmarksToJsonFile(JSONArray cachedArr) {
        return mBookmarkRepo.saveBookmarksToJsonFile(cachedArr);
    }

    public boolean reloadBookmarksFromJsonFile() {
        return mBookmarkRepo.reloadBookmarksFromJsonFile();
    }

    public boolean reloadBookmarksFromJsonFile(boolean forceOverwritePending) {
        return mBookmarkRepo.reloadBookmarksFromJsonFile(forceOverwritePending);
    }

    public static final int MAX_HISTORY_RETENTION_ENTRIES = HistoryRepository.MAX_HISTORY_RETENTION_ENTRIES;

    public void addBookmark(String title, String url) {
        mBookmarkRepo.addBookmark(title, url);
    }

    public void addBookmark(String title, String url, String folder) {
        mBookmarkRepo.addBookmark(title, url, folder);
    }

    public void addBookmark(String title, String url, String folder, String containerId) {
        mBookmarkRepo.addBookmark(title, url, folder, containerId);
    }

    public void removeBookmark(int index) {
        mBookmarkRepo.removeBookmark(index);
    }

    public int removeBookmarks(Set<Integer> indices) {
        return mBookmarkRepo.removeBookmarksByIndices(indices);
    }

    public int moveBookmarksToFolder(Set<Integer> indices, String targetFolder) {
        return mBookmarkRepo.moveBookmarksToFolder(indices, targetFolder);
    }

    public boolean updateBookmark(int index, String title, String url) {
        return mBookmarkRepo.updateBookmark(index, title, url);
    }

    public boolean updateBookmark(int index, String title, String url, String folder) {
        return mBookmarkRepo.updateBookmark(index, title, url, folder);
    }

    public boolean updateBookmark(int index, String title, String url, String folder, String containerId) {
        return mBookmarkRepo.updateBookmark(index, title, url, folder, containerId);
    }

    public BookmarkRepository.ImportSummary importBookmarks(List<EntryItem> incoming) {
        return mBookmarkRepo.importBookmarks(incoming);
    }

    public List<String> listBookmarkFolders() {
        return mBookmarkRepo.listFolders();
    }

    public int renameBookmarkFolder(String oldFolder, String newFolder) {
        return mBookmarkRepo.renameFolder(oldFolder, newFolder);
    }

    public int dissolveBookmarkFolder(String targetFolder) {
        return mBookmarkRepo.dissolveFolder(targetFolder);
    }

    public int deleteBookmarkFolder(String targetFolder) {
        return mBookmarkRepo.deleteFolderBookmarks(targetFolder);
    }

    // =========================================================================
    // History Repository Facade
    // =========================================================================

    public HistoryRepository getHistoryRepository() {
        return mHistoryRepo;
    }

    public List<EntryItem> loadHistory() {
        return mHistoryRepo.loadHistory();
    }

    public List<EntryItem> getHistoryForContainer(String containerId) {
        return mHistoryRepo.getHistoryForContainer(containerId);
    }

    public void clearHistory() {
        mHistoryRepo.clearHistory();
        clearTabSession();
    }

    public int clearHistoryForContainer(String containerId) {
        return mHistoryRepo.clearHistoryForContainer(containerId);
    }

    public boolean removeHistoryItem(String url) {
        return mHistoryRepo.removeHistoryItem(url);
    }

    public boolean removeHistoryItemForContainer(String url, String containerId) {
        return mHistoryRepo.removeHistoryItemForContainer(url, containerId);
    }

    public int removeHistoryItems(Set<String> urls) {
        return mHistoryRepo.removeHistoryByUrls(urls);
    }

    public int removeHistoryItemsForContainer(Set<String> urls, String containerId) {
        return mHistoryRepo.removeHistoryByUrlsForContainer(urls, containerId);
    }

    public boolean saveHistoryToJsonFile() {
        return mHistoryRepo.saveHistoryToJsonFile();
    }

    public boolean saveHistoryToJsonFile(JSONArray cachedArr) {
        return mHistoryRepo.saveHistoryToJsonFile(cachedArr);
    }

    public boolean reloadHistoryFromJsonFile() {
        return mHistoryRepo.reloadHistoryFromJsonFile();
    }

    public boolean reloadHistoryFromJsonFile(boolean forceOverwritePending) {
        return mHistoryRepo.reloadHistoryFromJsonFile(forceOverwritePending);
    }

    public void addHistory(String title, String url) {
        mHistoryRepo.addHistory(title, url);
    }

    public void addHistory(String title, String url, String containerId) {
        mHistoryRepo.addHistory(title, url, containerId);
    }

    public void recordHistory(String url, String title, boolean incognitoMode) {
        mHistoryRepo.recordHistory(url, title, incognitoMode);
    }

    public void recordHistory(String url, String title, boolean incognitoMode, String containerId) {
        mHistoryRepo.recordHistory(url, title, incognitoMode, containerId);
    }

    public List<DownloadItem> loadDownloads() {
        synchronized (mDownloadsLock) {
            SharedPreferences prefs = prefs();
            String raw = prefs.getString(PREF_DOWNLOADS, null);
            List<DownloadItem> list = new ArrayList<DownloadItem>();
            if (raw == null) return list;
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) {
                        Log.w(TAG, "download[" + i + "] is not a JSON object; skipped");
                        continue;
                    }
                    DownloadItem item = new DownloadItem(
                        o.optLong("downloadId", 0),
                        o.optString("fileName", "file"),
                        o.optString("url", ""),
                        o.optString("mimeType", ""),
                        o.optLong("contentLength", 0),
                        o.optLong("downloadedBytes", 0),
                        o.optInt("status", 0),
                        o.optLong("timestamp", System.currentTimeMillis())
                    );
                    item.isSystemDownload = o.optBoolean("isSystemDownload", false);
                    list.add(item);
                }
            } catch (Exception e) {
                Log.w(TAG, "Download store is unreadable; returning what could be recovered", e);
            }
            return list;
        }
    }

    public void saveDownloads(List<DownloadItem> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (DownloadItem item : list) {
                if (item == null) continue;
                JSONObject o = new JSONObject();
                try {
                    o.put("downloadId", item.downloadId);
                    o.put("fileName", item.fileName);
                    o.put("url", item.url);
                    o.put("mimeType", item.mimeType);
                    o.put("contentLength", item.contentLength);
                    o.put("downloadedBytes", item.downloadedBytes);
                    o.put("status", item.status);
                    o.put("timestamp", item.timestamp);
                    o.put("isSystemDownload", item.isSystemDownload);
                } catch (Exception e) {
                    Log.w(TAG, "Failed to encode download record: " + item.fileName, e);
                    continue;
                }
                arr.put(o);
            }
        }
        synchronized (mDownloadsLock) {
            prefs()
                .edit()
                .putString(PREF_DOWNLOADS, arr.toString())
                .apply();
        }
    }

    public void clearDownloads() {
        synchronized (mDownloadsLock) {
            prefs()
                .edit()
                .putString(PREF_DOWNLOADS, "[]")
                .apply();
        }
    }

    // =========================================================================
    // Tab Session Repository Facade (Isolated from settings.json & Backups)
    // =========================================================================

    public TabSessionRepository getTabSessionRepository() {
        return mTabSessionRepo;
    }

    public void saveTabSession(List<TabSessionRepository.SavedTabEntry> entries, int activeIndex) {
        mTabSessionRepo.saveTabSession(
            entries, activeIndex, mWorkspaceDir, getHomeType() == HOME_BLANK, getEffectiveHomeUrl()
        );
    }

    public TabSessionRepository.SavedTabSession loadTabSession() {
        return mTabSessionRepo.loadTabSession(
            mWorkspaceDir, getHomeType() == HOME_BLANK, getEffectiveHomeUrl()
        );
    }

    public void clearTabSession() {
        mTabSessionRepo.clearTabSession();
    }
}
