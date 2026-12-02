package com.acid.browser.download;

import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.MimeTypeMap;
import android.webkit.URLUtil;

import com.acid.browser.AcidAsync;
import com.acid.browser.AcidFeedback;
import com.acid.browser.AcidFileProvider;
import com.acid.browser.AcidIo;
import com.acid.browser.AcidLocale;
import com.acid.browser.AcidSettings;
import com.acid.browser.BrowserDataStore;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates browser downloads across the built-in multi-threaded {@link AcidDownloader}
 * and Android's system {@link DownloadManager}, handling status synchronization, persistence,
 * MIME/filename deduction, and file/folder Intent launching.
 */
public class DownloadCoordinator {

    private static final String TAG = "AcidDownloadCoord";

    /** Result callback for {@link #syncDownloadStatusAsync(DownloadSyncCallback)}. */
    public interface DownloadSyncCallback {
        void onDownloadSyncDone(boolean anyActive);
    }

    private final Context mContext;
    private final File mDownloadDirOverride;
    private final AcidDownloader mDownloader;
    private final AcidDownloader.DownloaderListener mDownloaderListener;
    private final List<DownloadItem> mDownloads = new ArrayList<DownloadItem>();
    private final Handler mMainHandler;
    private BrowserDataStore mDataStore;
    /** Guards against stacking overlapping DownloadManager passes. */
    private final AtomicBoolean mSyncInFlight = new AtomicBoolean(false);
    private static final long PERSIST_THROTTLE_MS = 1500L;
    private long mLastPersistTimeMs = 0L;

    public DownloadCoordinator(Context context, BrowserDataStore dataStore) {
        this(context, dataStore, null);
    }

    public DownloadCoordinator(Context context, BrowserDataStore dataStore, File downloadDirOverride) {
        Context appCtx = (context != null) ? context.getApplicationContext() : null;
        mContext = (appCtx != null) ? appCtx : context;
        mDownloadDirOverride = downloadDirOverride;
        mDataStore = dataStore;
        Handler h = null;
        try {
            if (Looper.getMainLooper() != null) {
                h = new Handler(Looper.getMainLooper());
            }
        } catch (Throwable ignored) {}
        mMainHandler = h;

        mDownloader = AcidDownloader.getInstance();
        mDownloaderListener = new AcidDownloader.DownloaderListener() {
            @Override
            public void onTaskStarted(DownloadTask task) {
                updateDownloadItemFromTask(task, true);
            }

            @Override
            public void onTaskProgress(DownloadTask task) {
                updateDownloadItemFromTask(task, false);
            }

            @Override
            public void onTaskPaused(DownloadTask task) {
                updateDownloadItemFromTask(task, true);
            }

            @Override
            public void onTaskCompleted(DownloadTask task) {
                updateDownloadItemFromTask(task, true);
                Log.i(TAG, "[DOWNLOAD] Complete: " + task.fileName);
            }

            @Override
            public void onTaskFailed(DownloadTask task, String error) {
                updateDownloadItemFromTask(task, true);
            }
        };
        mDownloader.addListener(mDownloaderListener);

        reloadSavedDownloads();
    }

    public void destroy() {
        mDownloader.removeListener(mDownloaderListener);
    }

    public void setDataStore(BrowserDataStore dataStore) {
        mDataStore = dataStore;
        reloadSavedDownloads();
    }

    public BrowserDataStore getDataStore() {
        return mDataStore;
    }

    public int getDownloaderEngine() {
        return (mDataStore != null) ? mDataStore.getDownloaderEngine() : AcidSettings.DOWNLOADER_BUILTIN;
    }

    private void reloadSavedDownloads() {
        if (mDataStore != null) {
            List<DownloadItem> saved = mDataStore.loadDownloads();
            boolean changed = false;
            for (DownloadItem it : saved) {
                // If app process was terminated while a builtin task was RUNNING or PENDING, reset to PAUSED
                // so the user can cleanly resume from where it left off instead of being stuck in RUNNING.
                // System DownloadManager tasks live out-of-process and are polled on sync.
                if (!it.isSystemDownload
                    && (it.status == DownloadTask.STATUS_RUNNING || it.status == DownloadTask.STATUS_PENDING)) {
                    it.status = DownloadTask.STATUS_PAUSED;
                    it.speedBytesPerSec = 0;
                    it.formattedSpeed = "";
                    it.remainingTime = "";
                    changed = true;
                }
            }
            synchronized (mDownloads) {
                mDownloads.clear();
                mDownloads.addAll(saved);
                if (changed) {
                    mDataStore.saveDownloads(mDownloads);
                }
            }
        }
    }

    public static String smartGuessFileName(String url, String contentDisposition, String mimeType) {
        String effectiveMime = mimeType;
        if (effectiveMime != null) {
            String lower = effectiveMime.trim().toLowerCase();
            if (lower.equals("application/octet-stream") ||
                lower.equals("binary/octet-stream") ||
                lower.equals("application/force-download") ||
                lower.equals("*/*") ||
                lower.isEmpty()) {
                effectiveMime = null;
            }
        }

        // 1. Priority: RFC 5987 / 6266 Content-Disposition header (handles filename*=UTF-8'' and percent-encoded UTF-8)
        String fromDisposition = HttpProbe.parseFileNameFromDisposition(contentDisposition);
        if (fromDisposition != null && !fromDisposition.isEmpty()) {
            return ensureExtensionIfMissing(fromDisposition, url, effectiveMime);
        }

        // 2. Check common filename query parameters in URL (e.g. UC/Quark &filename=, Baidu PCS &fin=, OSS &response-content-disposition=)
        String fromUrlQuery = extractFileNameFromUrlQuery(url);
        if (fromUrlQuery != null && !fromUrlQuery.isEmpty()) {
            return ensureExtensionIfMissing(fromUrlQuery, url, effectiveMime);
        }

        // 3. Fallback to Android URLUtil + percent-decoding & sanitization
        String guessed = null;
        try {
            guessed = URLUtil.guessFileName(url, contentDisposition, effectiveMime);
        } catch (Throwable ignored) {}

        guessed = HttpProbe.decodeAndSanitizeFileName(guessed);
        if (guessed == null || guessed.isEmpty()) {
            guessed = extractFileNameFromUrlPath(url);
        }
        if (guessed == null || guessed.isEmpty()) {
            guessed = "download";
        }

        // Extra guard: If URL path or contentDisposition has an explicit known extension,
        // but URLUtil forced a .bin extension, restore the original extension.
        if (guessed.toLowerCase().endsWith(".bin")) {
            String candidate = extractFileNameFromUrlPath(url);
            if (candidate != null) {
                int dot = candidate.lastIndexOf('.');
                if (dot >= 0 && dot < candidate.length() - 1) {
                    String ext = candidate.substring(dot).toLowerCase();
                    if (!ext.equals(".bin")) {
                        if (guessed.toLowerCase().endsWith(ext + ".bin")) {
                            guessed = guessed.substring(0, guessed.length() - 4);
                        } else {
                            guessed = guessed.substring(0, guessed.length() - 4) + ext;
                        }
                    }
                }
            }
        }

        return ensureExtensionIfMissing(guessed, url, effectiveMime);
    }

    private static String extractFileNameFromUrlQuery(String url) {
        if (url == null || url.isEmpty()) return null;
        int qIdx = url.indexOf('?');
        if (qIdx < 0 || qIdx >= url.length() - 1) return null;
        String query = url.substring(qIdx + 1);
        int hashIdx = query.indexOf('#');
        if (hashIdx >= 0) query = query.substring(0, hashIdx);

        String[] pairs = query.split("&");
        for (int i = 0; i < pairs.length; i++) {
            String p = pairs[i];
            int eq = p.indexOf('=');
            if (eq <= 0 || eq >= p.length() - 1) continue;
            String key = p.substring(0, eq).trim().toLowerCase();
            String val = p.substring(eq + 1).trim();
            if ("filename".equals(key) || "fin".equals(key) || "file_name".equals(key) || "attname".equals(key)) {
                String decoded = HttpProbe.decodeAndSanitizeFileName(val);
                if (decoded != null && !decoded.isEmpty()) return decoded;
            } else if ("response-content-disposition".equals(key)) {
                String urlDecoded = val;
                try {
                    urlDecoded = java.net.URLDecoder.decode(val, "UTF-8");
                } catch (Exception ignored) {}
                String parsed = HttpProbe.parseFileNameFromDisposition(urlDecoded);
                if (parsed == null || parsed.isEmpty()) {
                    parsed = HttpProbe.parseFileNameFromDisposition(val);
                }
                if (parsed != null && !parsed.isEmpty()) {
                    return sanitizeDownloadFileName(parsed);
                }
            }
        }
        return null;
    }

    public static long extractContentLengthFromUrlQuery(String url) {
        if (url == null || url.isEmpty()) return -1;
        int qIdx = url.indexOf('?');
        if (qIdx < 0 || qIdx >= url.length() - 1) return -1;
        String query = url.substring(qIdx + 1);
        int hashIdx = query.indexOf('#');
        if (hashIdx >= 0) query = query.substring(0, hashIdx);

        String[] pairs = query.split("&");
        for (int i = 0; i < pairs.length; i++) {
            String p = pairs[i];
            int eq = p.indexOf('=');
            if (eq <= 0 || eq >= p.length() - 1) continue;
            String key = p.substring(0, eq).trim().toLowerCase();
            String val = p.substring(eq + 1).trim();
            if ("size".equals(key) || "sta_dx".equals(key) || "filesize".equals(key)) {
                try {
                    long parsed = Long.parseLong(val);
                    if (parsed > 0) return parsed;
                } catch (NumberFormatException ignored) {}
            }
        }
        return -1;
    }

    private static String extractFileNameFromUrlPath(String url) {
        if (url == null || url.isEmpty()) return null;
        try {
            String clean = url;
            int q = clean.indexOf('?');
            if (q >= 0) clean = clean.substring(0, q);
            int h = clean.indexOf('#');
            if (h >= 0) clean = clean.substring(0, h);
            int slash = clean.lastIndexOf('/');
            if (slash >= 0 && slash < clean.length() - 1) {
                return HttpProbe.decodeAndSanitizeFileName(clean.substring(slash + 1));
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String ensureExtensionIfMissing(String fileName, String url, String effectiveMime) {
        if (fileName == null || fileName.isEmpty()) return "download";
        int dot = fileName.lastIndexOf('.');
        if (dot > 0 && dot < fileName.length() - 1) {
            return fileName;
        }
        // Try extension from URL path
        String pathName = extractFileNameFromUrlPath(url);
        if (pathName != null) {
            int pDot = pathName.lastIndexOf('.');
            if (pDot > 0 && pDot < pathName.length() - 1) {
                String ext = pathName.substring(pDot);
                if (ext.length() <= 8) {
                    return fileName + ext;
                }
            }
        }
        // Try extension from MIME type
        if (effectiveMime != null && !effectiveMime.isEmpty()) {
            try {
                String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(effectiveMime);
                if (ext != null && !ext.isEmpty()) {
                    return fileName + "." + ext;
                }
            } catch (Throwable ignored) {}
        }
        return fileName;
    }

    public static String resolveMimeType(String fileName, String mimeType) {
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0 && dot < fileName.length() - 1) {
                String ext = fileName.substring(dot + 1).toLowerCase();
                if ("apk".equals(ext)) {
                    return "application/vnd.android.package-archive";
                }
                String guessed = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                if (guessed != null && !guessed.isEmpty()) {
                    return guessed;
                }
            }
        }
        if (mimeType != null && !mimeType.isEmpty() && !"*/*".equals(mimeType) && !"application/octet-stream".equals(mimeType)) {
            return mimeType;
        }
        return "*/*";
    }

    public interface FilenameConflictChecker {
        boolean isBusy(File destDir, String candidate);
    }

    public File getDownloadDestinationDir() {
        if (mDownloadDirOverride != null) {
            if (!mDownloadDirOverride.exists()) {
                mDownloadDirOverride.mkdirs();
            }
            return mDownloadDirOverride;
        }
        File publicDir = null;
        try {
            publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        } catch (Throwable ignored) {}
        if (publicDir != null && (publicDir.exists() || publicDir.mkdirs()) && publicDir.canWrite()) {
            return publicDir;
        }
        File extFiles = null;
        try {
            if (mContext != null) {
                extFiles = mContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            }
        } catch (Throwable ignored) {}
        if (extFiles != null && (extFiles.exists() || extFiles.mkdirs()) && extFiles.canWrite()) {
            return extFiles;
        }
        File base = (mContext != null && mContext.getFilesDir() != null) ? mContext.getFilesDir() : new File(".");
        File internalDir = new File(base, Environment.DIRECTORY_DOWNLOADS);
        internalDir.mkdirs();
        return internalDir;
    }

    public static String[] splitBaseNameAndExtension(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return new String[]{"download", ""};
        }
        String lower = fileName.toLowerCase(Locale.US);
        if (lower.endsWith(".tar.gz")) {
            return new String[]{fileName.substring(0, fileName.length() - 7), ".tar.gz"};
        } else if (lower.endsWith(".tar.bz2")) {
            return new String[]{fileName.substring(0, fileName.length() - 8), ".tar.bz2"};
        } else if (lower.endsWith(".tar.xz")) {
            return new String[]{fileName.substring(0, fileName.length() - 7), ".tar.xz"};
        }
        int dot = fileName.lastIndexOf('.');
        if (dot > 0 && dot < fileName.length() - 1) {
            return new String[]{fileName.substring(0, dot), fileName.substring(dot)};
        }
        return new String[]{fileName, ""};
    }

    public static boolean isPhysicalFileBusy(File destDir, String candidateFileName) {
        if (destDir == null || candidateFileName == null || candidateFileName.trim().isEmpty()) return false;
        String name = candidateFileName.trim();
        File target = new File(destDir, name);
        if (target.exists()) return true;
        File cfg = new File(destDir, name + ".part.cfg");
        return cfg.exists();
    }

    public boolean isFileNameBusy(File destDir, String candidateFileName) {
        if (candidateFileName == null || candidateFileName.trim().isEmpty()) return false;
        String name = candidateFileName.trim();
        if (isPhysicalFileBusy(destDir, name)) return true;
        if (mDownloader != null && mDownloader.isFileNameActive(name)) {
            return true;
        }
        synchronized (mDownloads) {
            for (DownloadItem item : mDownloads) {
                if (name.equalsIgnoreCase(item.fileName)) {
                    if (item.status == DownloadTask.STATUS_RUNNING || item.status == DownloadTask.STATUS_PENDING) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static String resolveUniqueFileName(File destDir, String rawFileName, FilenameConflictChecker checker) {
        if (rawFileName == null || rawFileName.trim().isEmpty()) {
            rawFileName = "download";
        }
        rawFileName = rawFileName.trim();
        boolean busy = (checker != null) ? checker.isBusy(destDir, rawFileName) : isPhysicalFileBusy(destDir, rawFileName);
        if (!busy) {
            return rawFileName;
        }

        String[] parts = splitBaseNameAndExtension(rawFileName);
        String base = parts[0];
        String ext = parts[1];

        int openParen = base.lastIndexOf(" (");
        if (openParen > 0 && base.endsWith(")")) {
            String numStr = base.substring(openParen + 2, base.length() - 1);
            try {
                int n = Integer.parseInt(numStr);
                if (n > 0) {
                    base = base.substring(0, openParen);
                }
            } catch (NumberFormatException ignored) {}
        }

        for (int i = 1; i < 10000; i++) {
            String candidate = base + " (" + i + ")" + ext;
            boolean candBusy = (checker != null) ? checker.isBusy(destDir, candidate) : isPhysicalFileBusy(destDir, candidate);
            if (!candBusy) {
                return candidate;
            }
        }
        return base + "_" + System.currentTimeMillis() + ext;
    }

    public static String resolveUniqueFileName(File destDir, String rawFileName) {
        return resolveUniqueFileName(destDir, rawFileName, null);
    }

    public synchronized String generateUniqueFileName(File destDir, final String rawFileName) {
        if (destDir == null) {
            destDir = getDownloadDestinationDir();
        }
        final File finalDir = destDir;
        return resolveUniqueFileName(destDir, rawFileName, new FilenameConflictChecker() {
            @Override
            public boolean isBusy(File dir, String candidate) {
                return isFileNameBusy(finalDir, candidate);
            }
        });
    }

    public List<DownloadItem> getDownloads() {
        synchronized (mDownloads) {
            return new ArrayList<DownloadItem>(mDownloads);
        }
    }

    public AcidDownloader getDownloader() {
        return mDownloader;
    }

    private void updateDownloadItemFromTask(DownloadTask task, boolean forcePersist) {
        if (task == null) return;
        boolean changed = false;
        boolean statusChanged = false;
        synchronized (mDownloads) {
            for (DownloadItem it : mDownloads) {
                if (it.downloadId == task.id) {
                    if (task.fileName != null && !task.fileName.isEmpty() && !task.fileName.equals(it.fileName)) {
                        it.fileName = task.fileName;
                        statusChanged = true;
                    }
                    if (task.mimeType != null && !task.mimeType.isEmpty() && !"*/*".equals(task.mimeType) && !task.mimeType.equals(it.mimeType)) {
                        it.mimeType = task.mimeType;
                    }
                    it.downloadedBytes = task.downloadedBytes;
                    if (task.contentLength > 0) it.contentLength = task.contentLength;
                    if (it.status != task.status) {
                        it.status = task.status;
                        statusChanged = true;
                    }
                    it.speedBytesPerSec = task.currentSpeedBytesPerSec;
                    it.formattedSpeed = task.getFormattedSpeed();
                    it.remainingTime = task.getEstimatedRemainingTime();
                    changed = true;
                    break;
                }
            }
            if (changed && mDataStore != null) {
                long now = System.currentTimeMillis();
                if (forcePersist || statusChanged || (now - mLastPersistTimeMs >= PERSIST_THROTTLE_MS)) {
                    mLastPersistTimeMs = now;
                    mDataStore.saveDownloads(mDownloads);
                }
            }
        }
    }

    public static final String UA_BAIDU_NETDISK =
        "netdisk;12.24.6;piano;android-android;16;JSbridge4.4.0;jointBridge;1.1.0";
    public static final String UA_QUARK_CLIENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.12-a038f7b798 Safari/537.36 Channel/pckk_other_ch";
    public static final String UA_UC_CLIENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) uc-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch";
    public static final String UA_115_CLIENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36 115Browser/27.0.5.7";

    public static final int CLOUD_DRIVE_NONE = 0;
    public static final int CLOUD_DRIVE_QUARK = 1;
    public static final int CLOUD_DRIVE_UC = 2;
    public static final int CLOUD_DRIVE_BAIDU = 3;
    public static final int CLOUD_DRIVE_115 = 4;

    /**
     * Classifies whether {@code url} is an authentic HTTPS endpoint of a supported cloud drive
     * by parsing the URL scheme and exact domain boundary (never raw substring matching).
     */
    public static int classifyCloudDriveUrl(String url) {
        if (url == null || url.isEmpty()) return CLOUD_DRIVE_NONE;
        try {
            java.net.URL parsed = new java.net.URL(url.trim());
            String proto = parsed.getProtocol();
            if (proto == null || !"https".equalsIgnoreCase(proto)) {
                return CLOUD_DRIVE_NONE; // Never attach master cloud-drive cookies over cleartext HTTP
            }
            String host = parsed.getHost();
            if (host == null) return CLOUD_DRIVE_NONE;
            host = host.trim().toLowerCase(Locale.ROOT);
            while (host.endsWith(".")) {
                host = host.substring(0, host.length() - 1).trim();
            }
            if (host.isEmpty()) return CLOUD_DRIVE_NONE;

            if (isHostOrSubdomain(host, "quark.cn")) {
                return CLOUD_DRIVE_QUARK;
            }
            if (isHostOrSubdomain(host, "uc.cn")) {
                return CLOUD_DRIVE_UC;
            }
            if (isHostOrSubdomain(host, "baidupcs.com")
                || isHostOrSubdomain(host, "pcs.baidu.com")
                || isHostOrSubdomain(host, "d2-ant.baidu.com")) {
                return CLOUD_DRIVE_BAIDU;
            }
            if (isHostOrSubdomain(host, "115.com")
                || isHostOrSubdomain(host, "115cdn.com")
                || isHostOrSubdomain(host, "115cdn.net")) {
                return CLOUD_DRIVE_115;
            }
        } catch (Exception ignored) {}
        return CLOUD_DRIVE_NONE;
    }

    private static boolean isHostOrSubdomain(String host, String rootDomain) {
        return host.equals(rootDomain) || host.endsWith("." + rootDomain);
    }

    private static final ConcurrentHashMap<String, String> sExternalCookieCache =
        new ConcurrentHashMap<String, String>();

    public static void cacheExternalCookieHeader(String url, String cookieHeader) {
        if (url == null || url.trim().isEmpty()) return;
        if (cookieHeader == null || cookieHeader.trim().isEmpty()) {
            sExternalCookieCache.remove(url);
        } else {
            if (sExternalCookieCache.size() > 64) {
                sExternalCookieCache.clear();
            }
            sExternalCookieCache.put(url, cookieHeader);
        }
    }

    public static String resolveExternalCookieHeader(String url) {
        if (url == null) return null;
        return sExternalCookieCache.get(url);
    }

    public static Map<String, String> buildCloudDriveAwareHeaders(String url, String userAgent) {
        Map<String, String> headers = new HashMap<String, String>();

        String cookie = null;
        try {
            cookie = CookieManager.getInstance().getCookie(url);
        } catch (Throwable ignored) {}
        String geckoCookie = resolveExternalCookieHeader(url);
        if (geckoCookie != null && !geckoCookie.isEmpty()) {
            cookie = mergeCookies(geckoCookie, cookie);
        }

        // Enrich cross-subdomain cookies & Referer/UA strictly for verified HTTPS cloud-drive hosts
        int driveType = classifyCloudDriveUrl(url);
        if (driveType == CLOUD_DRIVE_QUARK) {
            String mainCookie = safeGetCookie("https://pan.quark.cn");
            cookie = mergeCookies(cookie, mainCookie);
            headers.put("Referer", "https://pan.quark.cn/");
            if (userAgent == null || !userAgent.contains("quark-cloud-drive")) {
                userAgent = UA_QUARK_CLIENT;
            }
        } else if (driveType == CLOUD_DRIVE_UC) {
            String mainCookie = safeGetCookie("https://drive.uc.cn");
            cookie = mergeCookies(cookie, mainCookie);
            headers.put("Referer", "https://drive.uc.cn/");
            if (userAgent == null || !userAgent.contains("uc-cloud-drive")) {
                userAgent = UA_UC_CLIENT;
            }
        } else if (driveType == CLOUD_DRIVE_BAIDU) {
            String mainCookie = safeGetCookie("https://pan.baidu.com");
            cookie = mergeCookies(cookie, mainCookie);
            headers.put("Referer", "https://pan.baidu.com/");
            if (userAgent == null || !userAgent.contains("netdisk;")) {
                userAgent = UA_BAIDU_NETDISK;
            }
        } else if (driveType == CLOUD_DRIVE_115) {
            String mainCookie = safeGetCookie("https://115.com");
            cookie = mergeCookies(cookie, mainCookie);
            headers.put("Referer", "https://115.com/");
            if (userAgent == null || !userAgent.contains("115Browser")) {
                userAgent = UA_115_CLIENT;
            }
        }

        if (cookie != null && !cookie.isEmpty()) {
            headers.put("Cookie", cookie);
        }
        if (userAgent != null && !userAgent.isEmpty()) {
            headers.put("User-Agent", userAgent);
        }
        return headers;
    }

    /**
     * Returns true when a navigation URL is a known cloud-drive direct CDN file stream that
     * would return HTTP 403 if loaded directly by WebView with a standard browser User-Agent.
     */
    public static boolean isCloudDriveDirectStreamUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            java.net.URL parsed = new java.net.URL(url.trim());
            String proto = parsed.getProtocol();
            if (proto == null || (!"http".equalsIgnoreCase(proto) && !"https".equalsIgnoreCase(proto))) {
                return false;
            }
            String host = parsed.getHost();
            if (host == null) return false;
            host = host.trim().toLowerCase(Locale.ROOT);
            while (host.endsWith(".")) {
                host = host.substring(0, host.length() - 1).trim();
            }
            String path = parsed.getPath() != null ? parsed.getPath().toLowerCase(Locale.ROOT) : "";
            String query = parsed.getQuery() != null ? parsed.getQuery().toLowerCase(Locale.ROOT) : "";

            if ((host.endsWith(".baidupcs.com") || "d.pcs.baidu.com".equals(host)) && path.startsWith("/file/")) {
                return true;
            }
            if ("dl-pc-zb.drive.uc.cn".equals(host) && path.length() > 1) {
                return true;
            }
            if (host.endsWith(".quark.cn") && !"pan.quark.cn".equals(host) && !"drive-pc.quark.cn".equals(host)
                && query.contains("auth_key=")) {
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static String safeGetCookie(String domainUrl) {
        try {
            return CookieManager.getInstance().getCookie(domainUrl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String mergeCookies(String primary, String secondary) {
        if (primary == null || primary.isEmpty()) return secondary;
        if (secondary == null || secondary.isEmpty()) return primary;
        if (primary.equals(secondary) || primary.contains(secondary)) return primary;
        return primary + "; " + secondary;
    }

    /**
     * Saves a download item in {@link DownloadItem#STATUS_SAVED} ("待下载") state when the user
     * collapses the confirmation sheet, allowing on-demand download later from DownloadsSheet.
     */
    public DownloadItem saveDownloadForLater(
        String url,
        String fileName,
        String userAgent,
        String contentDisposition,
        String mimeType,
        long contentLength
    ) {
        if (url == null || url.isEmpty()) return null;
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null;

        if (fileName == null || fileName.trim().isEmpty()) {
            fileName = smartGuessFileName(url, contentDisposition, mimeType);
        }
        fileName = sanitizeDownloadFileName(fileName);
        File destDir = getDownloadDestinationDir();
        fileName = generateUniqueFileName(destDir, fileName);
        String effectiveMime = resolveMimeType(fileName, mimeType);
        long now = System.currentTimeMillis();

        DownloadItem savedItem = null;
        synchronized (mDownloads) {
            // If an unstarted/failed entry with the same URL already exists, update and promote it
            for (int i = 0; i < mDownloads.size(); i++) {
                DownloadItem existing = mDownloads.get(i);
                if (url.equals(existing.url) &&
                    (existing.status == DownloadItem.STATUS_SAVED || existing.status == DownloadTask.STATUS_FAILED)) {
                    mDownloads.remove(i);
                    savedItem = new DownloadItem(
                        existing.downloadId > 0 ? existing.downloadId : now,
                        fileName,
                        url,
                        effectiveMime,
                        contentLength > 0 ? contentLength : existing.contentLength,
                        0,
                        DownloadItem.STATUS_SAVED,
                        now
                    );
                    break;
                }
            }
            if (savedItem == null) {
                savedItem = new DownloadItem(
                    now,
                    fileName,
                    url,
                    effectiveMime,
                    contentLength,
                    0,
                    DownloadItem.STATUS_SAVED,
                    now
                );
            }
            mDownloads.add(0, savedItem);
            if (mDataStore != null) {
                mDataStore.saveDownloads(mDownloads);
            }
        }

        Log.i(TAG, "[DOWNLOAD] Saved for later: " + fileName + " (id=" + savedItem.downloadId + ")");
        AcidFeedback.info(mContext, "已暂存至下载管理: " + fileName + "\n可在「下载管理」中随时点击下载");
        return savedItem;
    }

    private void purgeSavedOrFailedDuplicatesForUrl(String url, File destDir) {
        if (url == null || url.isEmpty()) return;
        List<DownloadItem> removedItems = new ArrayList<DownloadItem>();
        synchronized (mDownloads) {
            for (int i = mDownloads.size() - 1; i >= 0; i--) {
                DownloadItem existing = mDownloads.get(i);
                if (url.equals(existing.url) &&
                    (existing.status == DownloadItem.STATUS_SAVED || existing.status == DownloadTask.STATUS_FAILED)) {
                    removedItems.add(mDownloads.remove(i));
                }
            }
        }
        for (DownloadItem old : removedItems) {
            if (mDownloader != null && old.downloadId > 0) {
                mDownloader.cancel(old.downloadId, false);
            }
            if (destDir != null && old.fileName != null && !old.fileName.isEmpty()) {
                File cfg = new File(destDir, old.fileName + ".part.cfg");
                if (cfg.exists() && isCheckpointMatchingUrl(cfg, url)) {
                    try { cfg.delete(); } catch (Exception ignored) {}
                    File partial = new File(destDir, old.fileName);
                    if (partial.exists()) {
                        try { partial.delete(); } catch (Exception ignored) {}
                    }
                }
            }
        }
    }

    public void startDownload(
        String url,
        String fileName,
        String userAgent,
        String contentDisposition,
        String mimeType,
        long contentLength
    ) {
        if (url == null || url.isEmpty()) return;
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            AcidFeedback.warn(mContext, "当前暂不支持下载此协议资源: " + url);
            return;
        }

        // Guess filename from URL / Content-Disposition / MIME first when omitted, then sanitize
        // into a safe leaf name so `new File(destDir, name)` can never escape Download/.
        if (fileName == null || fileName.trim().isEmpty()) {
            fileName = smartGuessFileName(url, contentDisposition, mimeType);
        }
        fileName = sanitizeDownloadFileName(fileName);

        if (getDownloaderEngine() == AcidSettings.DOWNLOADER_SYSTEM) {
            startDownloadWithSystem(url, fileName, userAgent, contentDisposition, mimeType, contentLength);
        } else {
            startDownloadWithBuiltin(url, fileName, userAgent, contentDisposition, mimeType, contentLength);
        }
    }

    /**
     * Normalises a caller-supplied filename into a safe leaf name.
     *
     * <p>{@link HttpProbe#decodeAndSanitizeFileName} already strips directory components, but it
     * happily returns {@code ".."} or {@code "."} unchanged (no slash to cut, no reserved char to
     * replace) — both of which resolve to a directory, not a file. Anything empty or dot-only
     * therefore falls back to a neutral default.
     *
     * @return a non-empty leaf name that cannot escape the destination directory
     */
    public static String sanitizeDownloadFileName(String raw) {
        String cleaned = HttpProbe.decodeAndSanitizeFileName(raw);
        if (cleaned == null) return "download";
        cleaned = cleaned.trim();
        if (cleaned.isEmpty()) return "download";
        // Reject pure dot sequences: ".", "..", "..." all resolve to a directory entry.
        if (cleaned.replace(".", "").isEmpty()) return "download";
        return cleaned;
    }

    public void startDownloadWithBuiltin(
        String url,
        String fileName,
        String userAgent,
        String contentDisposition,
        String mimeType,
        long contentLength
    ) {
        try {
            if (fileName == null || fileName.trim().isEmpty()) {
                fileName = smartGuessFileName(url, contentDisposition, mimeType);
            }
            fileName = sanitizeDownloadFileName(fileName);
            File publicDir = null;
            try {
                publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            } catch (Throwable ignored) {}
            File destDir = (publicDir != null && publicDir.exists() && publicDir.isDirectory())
                ? publicDir
                : getDownloadDestinationDir();
            purgeSavedOrFailedDuplicatesForUrl(url, destDir);
            String safeFileName = generateUniqueFileName(destDir, fileName);
            String effectiveMime = resolveMimeType(safeFileName, mimeType);

            Map<String, String> headers = buildCloudDriveAwareHeaders(url, userAgent);

            long taskId = mDownloader.allocateTaskId();
            long now = System.currentTimeMillis();
            DownloadItem item = new DownloadItem(
                taskId,
                safeFileName,
                url,
                effectiveMime,
                contentLength,
                0,
                DownloadTask.STATUS_RUNNING,
                now
            );

            synchronized (mDownloads) {
                mDownloads.add(0, item);
                if (mDataStore != null) {
                    mDataStore.saveDownloads(mDownloads);
                }
            }

            final DownloadTask task;
            try {
                task = mDownloader.enqueue(taskId, url, safeFileName, effectiveMime, destDir, headers);
            } catch (Exception enqueueErr) {
                synchronized (mDownloads) {
                    mDownloads.remove(item);
                    if (mDataStore != null) {
                        mDataStore.saveDownloads(mDownloads);
                    }
                }
                throw enqueueErr;
            }

            Log.i(TAG, "[DOWNLOAD] Enqueued multi-thread task: " + safeFileName + " (id=" + task.id + ") -> " + destDir.getAbsolutePath());
            boolean isPublicDir = false;
            try {
                File pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                isPublicDir = pub != null && pub.getCanonicalPath().equals(destDir.getCanonicalPath());
            } catch (Throwable ignored) {}
            String locHint = isPublicDir ? "保存至手机 Download 目录" : "保存至应用专属 Download 目录（可在下载管理中直接打开或分享）";
            AcidFeedback.ok(mContext, "已开始内置下载: " + safeFileName + "\n" + locHint);
        } catch (Exception e) {
            Log.e(TAG, "[DOWNLOAD] Failed to enqueue builtin: " + e.getMessage(), e);
            AcidFeedback.error(mContext, "内置下载发起失败: " + e.getMessage());
        }
    }

    public void startDownloadWithSystem(
        String url,
        String fileName,
        String userAgent,
        String contentDisposition,
        String mimeType,
        long contentLength
    ) {
        try {
            DownloadManager dm = (DownloadManager) mContext.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                AcidFeedback.warn(mContext, "系统下载器不可用，自动转为内置下载");
                startDownloadWithBuiltin(url, fileName, userAgent, contentDisposition, mimeType, contentLength);
                return;
            }

            if (fileName == null || fileName.trim().isEmpty()) {
                fileName = smartGuessFileName(url, contentDisposition, mimeType);
            }
            fileName = sanitizeDownloadFileName(fileName);
            File publicDir = null;
            try {
                publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            } catch (Throwable ignored) {}
            File destDir = (publicDir != null && publicDir.exists() && publicDir.isDirectory())
                ? publicDir
                : getDownloadDestinationDir();
            purgeSavedOrFailedDuplicatesForUrl(url, destDir);
            String safeFileName = generateUniqueFileName(destDir, fileName);
            String effectiveMime = resolveMimeType(safeFileName, mimeType);

            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            if (effectiveMime != null && !effectiveMime.isEmpty() && !"*/*".equals(effectiveMime)) {
                request.setMimeType(effectiveMime);
            }

            String cookie = null;
            try {
                cookie = CookieManager.getInstance().getCookie(url);
            } catch (Exception ignored) {}
            String geckoCookie = resolveExternalCookieHeader(url);
            if (geckoCookie != null && !geckoCookie.isEmpty()) {
                cookie = mergeCookies(geckoCookie, cookie);
            }
            if (cookie != null && !cookie.isEmpty()) {
                request.addRequestHeader("Cookie", cookie);
            }
            if (userAgent != null && !userAgent.isEmpty()) {
                request.addRequestHeader("User-Agent", userAgent);
            }

            request.allowScanningByMediaScanner();
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setTitle(safeFileName);
            request.setDescription("Acid Browser 系统下载");
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeFileName);

            long downloadId = dm.enqueue(request);

            DownloadItem item = new DownloadItem(
                downloadId,
                safeFileName,
                url,
                effectiveMime,
                contentLength,
                0,
                DownloadManager.STATUS_RUNNING,
                System.currentTimeMillis()
            );
            item.isSystemDownload = true;

            synchronized (mDownloads) {
                mDownloads.add(0, item);
                if (mDataStore != null) {
                    mDataStore.saveDownloads(mDownloads);
                }
            }

            Log.i(TAG, "[DOWNLOAD] Enqueued system task: " + safeFileName + " (id=" + downloadId + ") -> /Download/");
            AcidFeedback.ok(mContext, "已通过系统下载器开始下载: " + safeFileName);
        } catch (Exception e) {
            Log.w(TAG, "[DOWNLOAD] System download enqueue failed: " + e.getMessage() + ", falling back to builtin");
            startDownloadWithBuiltin(url, fileName, userAgent, contentDisposition, mimeType, contentLength);
        }
    }

    public boolean pauseDownload(long downloadId) {
        return mDownloader.pause(downloadId);
    }

    private int querySystemDownloadStatus(long downloadId) {
        if (mContext == null || downloadId <= 0) return -1;
        DownloadManager dm = null;
        try {
            dm = (DownloadManager) mContext.getSystemService(Context.DOWNLOAD_SERVICE);
        } catch (Exception ignored) {}
        if (dm == null) return -1;
        Cursor c = null;
        try {
            DownloadManager.Query q = new DownloadManager.Query();
            q.setFilterById(downloadId);
            c = dm.query(q);
            if (c != null && c.moveToFirst()) {
                int col = c.getColumnIndex(DownloadManager.COLUMN_STATUS);
                if (col != -1) {
                    return c.getInt(col);
                }
            }
        } catch (Exception ignored) {
        } finally {
            AcidIo.closeQuietly(c);
        }
        return -1;
    }

    private void removeSystemDownloadQuietly(long downloadId) {
        if (mContext == null || downloadId <= 0) return;
        try {
            DownloadManager dm = (DownloadManager) mContext.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm != null) {
                dm.remove(downloadId);
            }
        } catch (Exception ignored) {}
    }

    public boolean resumeDownload(long downloadId) {
        DownloadTask task = mDownloader.getTask(downloadId);
        if (task != null) {
            if (task.status == DownloadTask.STATUS_FAILED) {
                // If range is supported and checkpoint exists, resume without redownloading from 0%
                if (task.supportsRange && task.checkpointFile != null && task.checkpointFile.exists()) {
                    return mDownloader.resume(downloadId);
                }
                // Non-range download or missing checkpoint: cancel stale task without deleting physical files
                String retryUrl = task.url;
                String retryFileName = task.fileName;
                String retryMime = task.mimeType;
                long retryContentLength = task.contentLength;
                mDownloader.cancel(downloadId, false);
                startDownload(retryUrl, retryFileName, null, null, retryMime, retryContentLength);
                return true;
            }
            return mDownloader.resume(downloadId);
        }

        int sysStatus = querySystemDownloadStatus(downloadId);
        if (sysStatus == DownloadManager.STATUS_RUNNING
            || sysStatus == DownloadManager.STATUS_PENDING
            || sysStatus == DownloadManager.STATUS_PAUSED) {
            // Still owned by system DownloadManager; do not spawn a duplicate builtin download
            return false;
        }
        if (sysStatus == DownloadManager.STATUS_SUCCESSFUL) {
            syncDownloadStatusAsync(null);
            return false;
        }
        if (sysStatus == DownloadManager.STATUS_FAILED) {
            removeSystemDownloadQuietly(downloadId);
        }

        synchronized (mDownloads) {
            for (DownloadItem it : mDownloads) {
                if (it.downloadId == downloadId) {
                    return resumeSavedDownload(it);
                }
            }
        }
        return false;
    }

    public static boolean isCheckpointMatchingUrl(File checkpointFile, String expectedUrl) {
        if (checkpointFile == null || !checkpointFile.exists() || checkpointFile.length() == 0 || expectedUrl == null) {
            return false;
        }
        try {
            String content = AcidIo.readFileUtf8OrEmpty(checkpointFile, 65536);
            if (content == null || content.isEmpty()) return false;
            JSONObject root = new JSONObject(content);
            String savedUrl = root.optString("url", "");
            return !savedUrl.isEmpty() && savedUrl.equals(expectedUrl);
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Resumes a previously saved download record (e.g. after process restart).
     * Verifies file ownership: if the target file on disk already exists without a valid matching
     * checkpoint (e.g. taken by another completed download), it automatically re-allocates a unique
     * file name to prevent truncating or overwriting foreign files.
     */
    public boolean resumeSavedDownload(DownloadItem it) {
        if (it == null || it.url == null || it.url.isEmpty()) return false;
        try {
            File destDir = getDownloadDestinationDir();
            it.fileName = sanitizeDownloadFileName(it.fileName);

            // Ownership & collision verification:
            File targetFile = new File(destDir, it.fileName);
            boolean hasValidMatchingCheckpoint = false;
            File cfgFile = new File(destDir, it.fileName + ".part.cfg");
            if (cfgFile.exists() && cfgFile.length() > 0) {
                hasValidMatchingCheckpoint = isCheckpointMatchingUrl(cfgFile, it.url);
            }

            // If target file already exists on disk, but does NOT have our matching checkpoint
            // (or if another active in-memory task is already using it.fileName):
            // The file name is occupied! Re-allocate a unique file name.
            if ((targetFile.exists() && !hasValidMatchingCheckpoint) ||
                (mDownloader != null && mDownloader.isFileNameActive(it.fileName))) {
                String safeName = generateUniqueFileName(destDir, it.fileName);
                it.fileName = safeName;
                it.downloadedBytes = 0;
            }

            Map<String, String> headers = buildCloudDriveAwareHeaders(it.url, null);
            final boolean prevSystemDownload = it.isSystemDownload;
            final int prevStatus = it.status;
            synchronized (mDownloads) {
                it.isSystemDownload = false;
                it.status = DownloadTask.STATUS_RUNNING;
                if (mDataStore != null) {
                    mDataStore.saveDownloads(mDownloads);
                }
            }
            try {
                mDownloader.enqueue(
                    it.downloadId,
                    it.url,
                    it.fileName,
                    it.mimeType,
                    destDir,
                    headers
                );
            } catch (Exception enqueueErr) {
                synchronized (mDownloads) {
                    it.isSystemDownload = prevSystemDownload;
                    it.status = prevStatus;
                    if (mDataStore != null) {
                        mDataStore.saveDownloads(mDownloads);
                    }
                }
                throw enqueueErr;
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to resume saved download: " + it.fileName, e);
            return false;
        }
    }

    /**
     * Completely redownloads a task from scratch (cleans previous dirty checkpoints and partial files).
     * Immediately purges the old record from mDownloads so it does not linger as a ghost duplicate.
     */
    public void redownload(long downloadId) {
        DownloadItem target = null;
        synchronized (mDownloads) {
            for (int i = 0; i < mDownloads.size(); i++) {
                DownloadItem it = mDownloads.get(i);
                if (it.downloadId == downloadId) {
                    target = it;
                    mDownloads.remove(i);
                    break;
                }
            }
            if (mDataStore != null) {
                mDataStore.saveDownloads(mDownloads);
            }
        }
        if (target == null) return;

        // 1. Inspect task & checkpoint ownership before cancelling (cancel removes task & deletes .part.cfg)
        DownloadTask activeTask = mDownloader.getTask(downloadId);
        boolean ownsActiveUnfinished = (activeTask != null && activeTask.status != DownloadTask.STATUS_SUCCESSFUL);
        File activeDestFile = (activeTask != null) ? activeTask.destinationFile : null;
        File destDir = getDownloadDestinationDir();
        File cfg = new File(destDir, target.fileName + ".part.cfg");
        boolean ownsCheckpoint = isCheckpointMatchingUrl(cfg, target.url);

        if (activeTask != null) {
            mDownloader.cancel(downloadId, false);
        }
        if (target.isSystemDownload
            && target.status != DownloadManager.STATUS_SUCCESSFUL
            && target.status != DownloadItem.STATUS_SAVED) {
            removeSystemDownloadQuietly(downloadId);
        }

        if (ownsCheckpoint) {
            try { cfg.delete(); } catch (Exception ignored) {}
        }

        // 2. Purge dirty incomplete partial file belonging to this unfinished task so redownload starts clean
        if ((ownsCheckpoint || ownsActiveUnfinished)
            && target.status != DownloadTask.STATUS_SUCCESSFUL
            && target.status != DownloadItem.STATUS_SAVED) {
            File partial = (activeDestFile != null) ? activeDestFile : new File(destDir, target.fileName);
            if (partial.exists()) {
                try { partial.delete(); } catch (Exception ignored) {}
            }
        }

        // 3. Start fresh download (obsolete record was already removed from mDownloads above)
        startDownload(target.url, target.fileName, null, null, target.mimeType, target.contentLength);
    }

    public void onDownloadCompleted(long downloadId) {
        if (mDownloader.getTask(downloadId) == null) {
            syncDownloadStatusAsync(null);
        }
        synchronized (mDownloads) {
            for (DownloadItem it : mDownloads) {
                if (it.downloadId == downloadId) {
                    Log.i(TAG, "[DOWNLOAD] Complete: " + it.fileName);
                    break;
                }
            }
        }
    }

    public void syncDownloadStatusAsync(final DownloadSyncCallback callback) {
        if (!mSyncInFlight.compareAndSet(false, true)) return;

        AcidAsync.run(new Runnable() {
            @Override
            public void run() {
                boolean anyActive = false;
                try {
                    anyActive = syncDownloadStatusOffMainThread();
                } catch (Exception e) {
                    Log.w(TAG, "Background download status sync failed", e);
                } finally {
                    mSyncInFlight.set(false);
                }

                final boolean result = anyActive;
                if (mMainHandler != null) {
                    mMainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (callback != null) {
                                callback.onDownloadSyncDone(result);
                            }
                        }
                    });
                } else if (callback != null) {
                    callback.onDownloadSyncDone(result);
                }
            }
        });
    }

    private boolean syncDownloadStatusOffMainThread() {
        DownloadManager dm = null;
        try {
            dm = (DownloadManager) mContext.getSystemService(Context.DOWNLOAD_SERVICE);
        } catch (Exception ignored) {}

        boolean changed = false;
        boolean anyActive = false;

        synchronized (mDownloads) {
            for (DownloadItem it : mDownloads) {
                if (it.downloadId <= 0 || it.status == DownloadItem.STATUS_SAVED) {
                    continue;
                }

                DownloadTask task = mDownloader.getTask(it.downloadId);
                if (task != null) {
                    if (it.downloadedBytes != task.downloadedBytes) {
                        it.downloadedBytes = task.downloadedBytes;
                        changed = true;
                    }
                    if (task.contentLength > 0 && it.contentLength != task.contentLength) {
                        it.contentLength = task.contentLength;
                        changed = true;
                    }
                    if (it.status != task.status) {
                        it.status = task.status;
                        changed = true;
                    }
                    it.speedBytesPerSec = task.currentSpeedBytesPerSec;
                    it.formattedSpeed = task.getFormattedSpeed();
                    it.remainingTime = task.getEstimatedRemainingTime();
                    if (it.status == DownloadTask.STATUS_RUNNING || it.status == DownloadTask.STATUS_PENDING) {
                        anyActive = true;
                    }
                    continue;
                }

                boolean activeStatus = it.status == DownloadManager.STATUS_RUNNING
                    || it.status == DownloadManager.STATUS_PENDING
                    || it.status == DownloadManager.STATUS_PAUSED;
                boolean isPausedBuiltinTask = !it.isSystemDownload && it.status == DownloadTask.STATUS_PAUSED;
                if (dm == null || (!it.isSystemDownload && !activeStatus) || isPausedBuiltinTask) {
                    continue;
                }
                DownloadManager.Query q = new DownloadManager.Query();
                q.setFilterById(it.downloadId);
                Cursor c = null;
                try {
                    c = dm.query(q);
                    if (c != null && c.moveToFirst()) {
                        it.isSystemDownload = true;
                        int statusCol = c.getColumnIndex(DownloadManager.COLUMN_STATUS);
                        int bytesCol = c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR);
                        int totalCol = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES);

                        if (statusCol != -1) {
                            int status = c.getInt(statusCol);
                            if (it.status != status) {
                                it.status = status;
                                changed = true;
                            }
                        }
                        if (bytesCol != -1) {
                            long bytes = c.getLong(bytesCol);
                            if (it.downloadedBytes != bytes) {
                                it.downloadedBytes = bytes;
                                changed = true;
                            }
                        }
                        if (totalCol != -1) {
                            long total = c.getLong(totalCol);
                            if (total > 0 && (it.contentLength <= 0 || it.contentLength != total)) {
                                it.contentLength = total;
                                changed = true;
                            }
                        }
                    } else if (c != null
                        && ((it.isSystemDownload && activeStatus)
                            || it.status == DownloadManager.STATUS_RUNNING
                            || it.status == DownloadManager.STATUS_PENDING)) {
                        // System download was cancelled/removed outside the app (including previously paused system tasks)
                        it.status = DownloadManager.STATUS_FAILED;
                        changed = true;
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed to read download status for id " + it.downloadId, e);
                } finally {
                    if (c != null) {
                        try {
                            c.close();
                        } catch (Exception e) {
                            Log.w(TAG, "Failed to close download-status cursor", e);
                        }
                    }
                }

                if (it.status == DownloadManager.STATUS_RUNNING
                    || it.status == DownloadManager.STATUS_PENDING) {
                    anyActive = true;
                }
            }

            if (changed && mDataStore != null) {
                mDataStore.saveDownloads(mDownloads);
            }
        }

        return anyActive;
    }

    public void openDownloadedFile(DownloadItem it) {
        openDownloadedFile(it, false);
    }

    public void openDownloadedFile(DownloadItem it, boolean forceChooser) {
        if (it == null) return;
        try {
            Uri uri = null;
            DownloadManager dm = (mContext != null)
                ? (DownloadManager) mContext.getSystemService(Context.DOWNLOAD_SERVICE)
                : null;

            if (it.isSystemDownload && dm != null && it.downloadId > 0) {
                uri = dm.getUriForDownloadedFile(it.downloadId);
            }

            if (uri == null) {
                File publicCandidate = null;
                if (it.isSystemDownload) {
                    try {
                        File publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                        if (publicDir != null) {
                            File candidate = new File(publicDir, it.fileName);
                            if (candidate.exists()) {
                                publicCandidate = candidate;
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                File file = resolveExistingDownloadFile(it.fileName, publicCandidate);
                if (file != null && file.exists()) {
                    uri = AcidFileProvider.getUriForFile(file);
                }
            }

            if (uri == null && dm != null && it.downloadId > 0) {
                uri = dm.getUriForDownloadedFile(it.downloadId);
            }

            if (uri == null) {
                AcidFeedback.warn(mContext, "未找到下载文件: " + it.fileName);
                return;
            }

            String mime = it.mimeType;
            String lower = it.fileName != null ? it.fileName.toLowerCase() : "";
            if (lower.endsWith(".apk")) {
                mime = "application/vnd.android.package-archive";
            } else if (mime == null || mime.isEmpty() || "*/*".equals(mime) || "application/octet-stream".equals(mime)) {
                int dot = lower.lastIndexOf('.');
                if (dot >= 0 && dot < lower.length() - 1) {
                    String ext = lower.substring(dot + 1);
                    String guessed = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                    if (guessed != null) {
                        mime = guessed;
                    }
                }
            }
            if (mime == null || mime.isEmpty()) {
                mime = "*/*";
            }

            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, mime);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

            if (forceChooser) {
                Intent chooser = Intent.createChooser(intent, AcidLocale.tr("选择打开方式: " + it.fileName));
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                mContext.startActivity(chooser);
            } else {
                mContext.startActivity(intent);
            }
        } catch (ActivityNotFoundException anfe) {
            AcidFeedback.warn(mContext, "系统未找到可打开此类型文件的应用 (" + it.fileName + ")");
        } catch (Exception e) {
            AcidFeedback.error(mContext, "无法打开文件: " + e.getMessage());
        }
    }

    public void openDownloadFolder() {
        try {
            Intent intent = new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            mContext.startActivity(intent);
        } catch (Exception e1) {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW);
                Uri uri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload");
                intent.setDataAndType(uri, "vnd.android.document/directory");
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                mContext.startActivity(intent);
            } catch (Exception e2) {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                AcidFeedback.info(mContext, "存储目录: " + dir.getAbsolutePath());
            }
        }
    }

    public void copyUrlToClipboard(String url) {
        AcidIo.copyToClipboard(mContext, "download_url", url, "已复制到剪贴板");
    }

    private File resolveExistingDownloadFile(String fileName, File preferredFile) {
        if (preferredFile != null && preferredFile.exists()) {
            return preferredFile;
        }
        File dir = getDownloadDestinationDir();
        File file = new File(dir, fileName);
        if (!file.exists()) {
            try {
                File publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (publicDir != null) {
                    File publicFile = new File(publicDir, fileName);
                    if (publicFile.exists()) return publicFile;
                }
            } catch (Throwable ignored) {}
        }
        if (!file.exists() && mContext != null) {
            File extFiles = mContext.getExternalFilesDir(null);
            if (extFiles != null) {
                File fallbackFile = new File(new File(extFiles, "Download"), fileName);
                if (fallbackFile.exists()) return fallbackFile;
            }
            if (mContext.getFilesDir() != null) {
                File internalFile = new File(new File(mContext.getFilesDir(), "Download"), fileName);
                if (internalFile.exists()) return internalFile;
            }
        }
        return file;
    }

    public boolean deleteDownload(long downloadId, boolean deletePhysicalFile) {
        return deleteDownloads(Collections.singletonList(Long.valueOf(downloadId)), deletePhysicalFile) > 0;
    }

    /**
     * Deletes multiple download records in one batch lock/persist transaction, optionally removing
     * physical files that are no longer referenced by any surviving record.
     */
    public int deleteDownloads(Collection<Long> downloadIds, boolean deletePhysicalFile) {
        if (downloadIds == null || downloadIds.isEmpty()) return 0;
        Set<Long> idSet = new HashSet<Long>();
        for (Long id : downloadIds) {
            if (id != null) {
                idSet.add(id);
            }
        }
        if (idSet.isEmpty()) return 0;

        // Inspect live builtin task ownership and .part.cfg BEFORE cancelling (cancel removes task & .part.cfg)
        Map<Long, DownloadTask> activeTasks = new HashMap<Long, DownloadTask>();
        for (Long id : idSet) {
            DownloadTask task = mDownloader.getTask(id.longValue());
            if (task != null) {
                activeTasks.put(id, task);
            }
        }

        List<DownloadItem> removedItems = new ArrayList<DownloadItem>();
        synchronized (mDownloads) {
            List<DownloadItem> remaining = new ArrayList<DownloadItem>(mDownloads.size());
            for (int i = 0; i < mDownloads.size(); i++) {
                DownloadItem it = mDownloads.get(i);
                if (it != null && idSet.contains(Long.valueOf(it.downloadId))) {
                    removedItems.add(it);
                } else {
                    remaining.add(it);
                }
            }
            if (removedItems.isEmpty()) {
                return 0;
            }
            mDownloads.clear();
            mDownloads.addAll(remaining);
        }

        for (int i = 0; i < removedItems.size(); i++) {
            DownloadItem target = removedItems.get(i);
            DownloadTask activeTask = activeTasks.get(Long.valueOf(target.downloadId));
            boolean ownsActiveTask = (activeTask != null);
            boolean ownsActiveUnfinished = (activeTask != null && activeTask.status != DownloadTask.STATUS_SUCCESSFUL);
            File activeDestFile = (activeTask != null) ? activeTask.destinationFile : null;

            File resolvedFile = resolveExistingDownloadFile(target.fileName, activeDestFile);
            File cfg = null;
            boolean hasMatchingCheckpoint = false;
            File cfgParent = resolvedFile.getParentFile();
            if (cfgParent != null && target.fileName != null && !target.fileName.isEmpty()) {
                cfg = new File(cfgParent, target.fileName + ".part.cfg");
                hasMatchingCheckpoint = cfg.exists() && isCheckpointMatchingUrl(cfg, target.url);
            }

            // Cancel active builtin task without delegating physical file deletion to AcidDownloader
            mDownloader.cancel(target.downloadId, false);

            boolean wasSuccessful = (target.status == DownloadTask.STATUS_SUCCESSFUL
                || target.status == DownloadManager.STATUS_SUCCESSFUL
                || (activeTask != null && activeTask.status == DownloadTask.STATUS_SUCCESSFUL));
            if (deletePhysicalFile) {
                try {
                    boolean otherRecordReferencesFileName = false;
                    if (target.fileName != null && !target.fileName.isEmpty()) {
                        synchronized (mDownloads) {
                            for (DownloadItem it : mDownloads) {
                                if (it != null && target.fileName.equalsIgnoreCase(it.fileName)) {
                                    otherRecordReferencesFileName = true;
                                    break;
                                }
                            }
                        }
                    }
                    if (wasSuccessful) {
                        if (!otherRecordReferencesFileName && resolvedFile != null && resolvedFile.exists()) {
                            resolvedFile.delete();
                        }
                    } else if (ownsActiveUnfinished || hasMatchingCheckpoint) {
                        if (cfg != null && cfg.exists()) {
                            cfg.delete();
                        }
                        if (!otherRecordReferencesFileName && resolvedFile != null && resolvedFile.exists()) {
                            resolvedFile.delete();
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed to delete downloaded file for id " + target.downloadId, e);
                }
            }

            boolean unfinished = !wasSuccessful && target.status != DownloadItem.STATUS_SAVED;
            if ((deletePhysicalFile || unfinished)
                && mContext != null && target.downloadId > 0
                && (target.isSystemDownload || (!ownsActiveTask && querySystemDownloadStatus(target.downloadId) != -1))) {
                removeSystemDownloadQuietly(target.downloadId);
            }
        }

        synchronized (mDownloads) {
            if (mDataStore != null) {
                mDataStore.saveDownloads(mDownloads);
            }
        }
        return removedItems.size();
    }

    public void clearDownloads() {
        final List<DownloadItem> snapshot;
        synchronized (mDownloads) {
            snapshot = new ArrayList<DownloadItem>(mDownloads);
            mDownloads.clear();
        }
        if (mDataStore != null) {
            mDataStore.clearDownloads();
        }
        if (!snapshot.isEmpty()) {
            AcidAsync.run(new Runnable() {
                @Override
                public void run() {
                    DownloadManager dm = null;
                    try {
                        if (mContext != null) {
                            dm = (DownloadManager) mContext.getSystemService(Context.DOWNLOAD_SERVICE);
                        }
                    } catch (Exception ignored) {}
                    File destDir = getDownloadDestinationDir();
                    for (DownloadItem it : snapshot) {
                        if (it == null || it.downloadId <= 0) continue;
                        DownloadTask t = mDownloader.getTask(it.downloadId);
                        if (t != null) {
                            boolean unfinished = t.status != DownloadTask.STATUS_SUCCESSFUL;
                            mDownloader.cancel(it.downloadId, unfinished);
                        } else {
                            if (!it.isSystemDownload
                                && it.status != DownloadManager.STATUS_SUCCESSFUL
                                && it.status != DownloadItem.STATUS_SAVED
                                && destDir != null && it.fileName != null && !it.fileName.isEmpty()) {
                                String cleanName = sanitizeDownloadFileName(it.fileName);
                                File cfg = new File(destDir, cleanName + ".part.cfg");
                                if (cfg.exists() && isCheckpointMatchingUrl(cfg, it.url)) {
                                    try { cfg.delete(); } catch (Exception ignored) {}
                                    File partial = new File(destDir, cleanName);
                                    if (partial.exists()) {
                                        try { partial.delete(); } catch (Exception ignored) {}
                                    }
                                }
                            }
                            if (dm != null
                                && it.status != DownloadManager.STATUS_SUCCESSFUL
                                && it.status != DownloadItem.STATUS_SAVED
                                && (it.isSystemDownload || querySystemDownloadStatus(it.downloadId) != -1)) {
                                try {
                                    dm.remove(it.downloadId);
                                } catch (Exception ignored) {}
                            }
                        }
                    }
                }
            });
        }
    }
}
