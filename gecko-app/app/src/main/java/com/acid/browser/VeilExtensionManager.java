package com.acid.browser;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Chrome &amp; Edge Dual-Store CRX/ZIP Extension Manager for Veil Browser.
 *
 * <p>Handles store URL &amp; 32-char extension ID recognition, proxy-aware CRX downloads,
 * pure-Java CRX2/CRX3/ZIP unpacking with strict Zip-Slip protection, MV2/MV3
 * {@code manifest.json} + {@code _locales} i18n parsing, honest WebView compatibility
 * evaluation, and persistent metadata storage in {@code veil_extensions.json}.
 */
public final class VeilExtensionManager {

    private static final String TAG = "VeilExtensionMgr";

    public static final String STORE_CHROME = "chrome";
    public static final String STORE_EDGE = "edge";
    public static final String STORE_LOCAL = "local";

    public static final String COMPAT_FULL = "full";
    public static final String COMPAT_PARTIAL = "partial";
    public static final String COMPAT_NATIVE_ALT = "native_alt";

    public static final String METADATA_FILE = "veil_extensions.json";
    public static final String EXTENSIONS_DIR_NAME = "extensions";

    public static final int DOWNLOAD_TIMEOUT_MS = 45_000;
    public static final int MAX_CRX_DOWNLOAD_BYTES = 80 * 1024 * 1024; // 80 MB
    public static final int MAX_ZIP_ENTRIES = 10_000;
    public static final long MAX_UNPACKED_BYTES = 200L * 1024L * 1024L; // 200 MB

    private static final Pattern EXT_ID_PATTERN = Pattern.compile("^[a-p]{32}$");
    private static final Pattern EXT_ID_SEARCH_PATTERN = Pattern.compile("(?<![a-z0-9])([a-p]{32})(?![a-z0-9])");
    private static final Pattern MSG_PLACEHOLDER_PATTERN = Pattern.compile("__MSG_([A-Za-z0-9_@]+)__");

    /** Known heavy native-equivalent extensions (AdBlockers & Userscript managers). */
    private static final Set<String> KNOWN_ADBLOCK_EXT_IDS = new HashSet<String>(Arrays.asList(
        "bgnkhhnnamicmpeenaelnjfhikgbkllg", // AdGuard
        "cjpalhdlnbpafiamejdnhcphjbkeiagm", // uBlock Origin
        "ddkjiahejlhfcafbddmgiahcphecmpfh", // uBlock Origin Lite
        "cfhdojbkjhnklbpkdaibdccddilifddb", // Adblock Plus
        "gighmmpiobklfepjocnamgkkbiglidom"  // AdBlock
    ));

    private static final Set<String> KNOWN_USERSCRIPT_EXT_IDS = new HashSet<String>(Arrays.asList(
        "dhdgffkkebhmkfjojejmpbldmpobfkfo", // Tampermonkey (Chrome)
        "iikmkjmpaadaobahmlepeloendndfphd", // Tampermonkey (Edge)
        "jinjaccalgkegednnccohejagnlnfdag", // Violentmonkey
        "ndcooeababalnlpkfedmmbbbgkljhpjf"  // ScriptCat
    ));

    public static final class ParsedStoreRef {
        public final String store;
        public final String extensionId;
        public final String rawInput;

        public ParsedStoreRef(String store, String extensionId, String rawInput) {
            this.store = store;
            this.extensionId = extensionId;
            this.rawInput = rawInput != null ? rawInput : "";
        }
    }

    public static final class ContentScriptRule {
        public final List<String> matches;
        public final List<String> excludeMatches;
        public final List<String> js;
        public final List<String> css;
        public final String runAt;
        public final boolean allFrames;

        public ContentScriptRule(
            List<String> matches,
            List<String> excludeMatches,
            List<String> js,
            List<String> css,
            String runAt,
            boolean allFrames
        ) {
            this.matches = matches != null ? Collections.unmodifiableList(matches) : Collections.<String>emptyList();
            this.excludeMatches = excludeMatches != null ? Collections.unmodifiableList(excludeMatches) : Collections.<String>emptyList();
            this.js = js != null ? Collections.unmodifiableList(js) : Collections.<String>emptyList();
            this.css = css != null ? Collections.unmodifiableList(css) : Collections.<String>emptyList();
            this.runAt = normalizeRunAt(runAt);
            this.allFrames = allFrames;
        }

        private static String normalizeRunAt(String v) {
            if ("document_start".equalsIgnoreCase(v)) return "document_start";
            if ("document_end".equalsIgnoreCase(v)) return "document_end";
            return "document_idle";
        }
    }

    public static final class CompatReport {
        public final String level;
        public final String badge;
        public final String summary;

        public CompatReport(String level, String badge, String summary) {
            this.level = level;
            this.badge = badge;
            this.summary = summary;
        }
    }

    public static final class ManifestInfo {
        public final String id;
        public final String name;
        public final String description;
        public final String version;
        public final int manifestVersion;
        public final String defaultLocale;
        public final String iconPath;
        public final String defaultPopup;
        public final String optionsPage;
        public final List<ContentScriptRule> contentScripts;
        public final List<String> permissions;
        public final List<String> hostPermissions;
        public final boolean hasBackground;
        public final Map<String, String> localeMessages;
        public final JSONObject rawManifest;

        public ManifestInfo(
            String id,
            String name,
            String description,
            String version,
            int manifestVersion,
            String defaultLocale,
            String iconPath,
            String defaultPopup,
            String optionsPage,
            List<ContentScriptRule> contentScripts,
            List<String> permissions,
            List<String> hostPermissions,
            boolean hasBackground,
            Map<String, String> localeMessages,
            JSONObject rawManifest
        ) {
            this.id = id;
            this.name = name;
            this.description = description;
            this.version = version;
            this.manifestVersion = manifestVersion;
            this.defaultLocale = defaultLocale;
            this.iconPath = iconPath;
            this.defaultPopup = defaultPopup;
            this.optionsPage = optionsPage;
            this.contentScripts = contentScripts != null ? Collections.unmodifiableList(contentScripts) : Collections.<ContentScriptRule>emptyList();
            this.permissions = permissions != null ? Collections.unmodifiableList(permissions) : Collections.<String>emptyList();
            this.hostPermissions = hostPermissions != null ? Collections.unmodifiableList(hostPermissions) : Collections.<String>emptyList();
            this.hasBackground = hasBackground;
            this.localeMessages = localeMessages != null ? Collections.unmodifiableMap(localeMessages) : Collections.<String, String>emptyMap();
            this.rawManifest = rawManifest != null ? rawManifest : new JSONObject();
        }
    }

    public static final class ExtensionRecord {
        public final String id;
        public final String name;
        public final String description;
        public final String version;
        public final int manifestVersion;
        public final String store;
        public final long installTime;
        public boolean enabled;
        public boolean allowInStealth;
        public final String compatLevel;
        public final String compatSummary;
        public final String iconPath;
        public final String defaultPopup;
        public final String optionsPage;
        public final List<String> permissions;
        public final List<ContentScriptRule> contentScripts;
        public final Map<String, String> localeMessages;
        public final JSONObject rawManifest;

        public ExtensionRecord(
            String id,
            String name,
            String description,
            String version,
            int manifestVersion,
            String store,
            long installTime,
            boolean enabled,
            boolean allowInStealth,
            String compatLevel,
            String compatSummary,
            String iconPath,
            String defaultPopup,
            String optionsPage,
            List<String> permissions,
            List<ContentScriptRule> contentScripts,
            Map<String, String> localeMessages,
            JSONObject rawManifest
        ) {
            this.id = id;
            this.name = name;
            this.description = description;
            this.version = version;
            this.manifestVersion = manifestVersion;
            this.store = store;
            this.installTime = installTime;
            this.enabled = enabled;
            this.allowInStealth = allowInStealth;
            this.compatLevel = compatLevel;
            this.compatSummary = compatSummary;
            this.iconPath = iconPath != null ? iconPath : "";
            this.defaultPopup = defaultPopup != null ? defaultPopup : "";
            this.optionsPage = optionsPage != null ? optionsPage : "";
            this.permissions = permissions != null ? permissions : Collections.<String>emptyList();
            this.contentScripts = contentScripts != null ? contentScripts : Collections.<ContentScriptRule>emptyList();
            this.localeMessages = localeMessages != null ? localeMessages : Collections.<String, String>emptyMap();
            this.rawManifest = rawManifest != null ? rawManifest : new JSONObject();
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("name", name);
                o.put("description", description);
                o.put("version", version);
                o.put("manifestVersion", manifestVersion);
                o.put("store", store);
                o.put("installTime", installTime);
                o.put("enabled", enabled);
                o.put("allowInStealth", allowInStealth);
                o.put("compatLevel", compatLevel);
                o.put("compatSummary", compatSummary);
                o.put("iconPath", iconPath);
                o.put("defaultPopup", defaultPopup);
                o.put("optionsPage", optionsPage);
            } catch (Exception ignored) {}
            return o;
        }
    }

    /** Staged extension awaiting user confirmation before moving into permanent extensions dir. */
    public static final class PreparedInstall {
        public final String extId;
        public final String store;
        public final File stagingDir;
        public final ManifestInfo manifest;
        public final CompatReport compat;

        public PreparedInstall(
            String extId,
            String store,
            File stagingDir,
            ManifestInfo manifest,
            CompatReport compat
        ) {
            this.extId = extId;
            this.store = store;
            this.stagingDir = stagingDir;
            this.manifest = manifest;
            this.compat = compat;
        }
    }

    private final Context mContext;
    private final File mFilesDir;
    private final File mExtensionsDir;
    private final File mStagingRootDir;
    private final File mMetadataFile;
    private final Object mLock = new Object();
    private final Map<String, ExtensionRecord> mRecords = new LinkedHashMap<String, ExtensionRecord>();
    private VeilProxyManager mProxyManager;

    public VeilExtensionManager(Context context) {
        mContext = context != null ? context.getApplicationContext() : null;
        mFilesDir = mContext != null ? mContext.getFilesDir() : new File(".");
        mExtensionsDir = new File(mFilesDir, EXTENSIONS_DIR_NAME);
        mStagingRootDir = new File(mFilesDir, "extensions_staging");
        mMetadataFile = new File(mFilesDir, METADATA_FILE);
        ensureDirs();
        loadFromDisk();
    }

    /** Headless constructor for JVM regression tests. */
    VeilExtensionManager(File filesDir) {
        mContext = null;
        mFilesDir = filesDir != null ? filesDir : new File(".");
        mExtensionsDir = new File(mFilesDir, EXTENSIONS_DIR_NAME);
        mStagingRootDir = new File(mFilesDir, "extensions_staging");
        mMetadataFile = new File(mFilesDir, METADATA_FILE);
        ensureDirs();
        loadFromDisk();
    }

    public void setProxyManager(VeilProxyManager proxyManager) {
        mProxyManager = proxyManager;
    }

    public File getExtensionsDir() {
        return mExtensionsDir;
    }

    public File getExtensionDir(String extId) {
        if (extId == null || extId.trim().isEmpty()) return null;
        return safeChildFile(mExtensionsDir, extId.trim());
    }

    private void ensureDirs() {
        if (!mExtensionsDir.exists()) mExtensionsDir.mkdirs();
        if (!mStagingRootDir.exists()) mStagingRootDir.mkdirs();
    }

    // =========================================================================
    // 1. Store URL & Extension ID Extraction (Pure Static Testable)
    // =========================================================================

    public static boolean isValidExtensionId(String id) {
        if (id == null) return false;
        return EXT_ID_PATTERN.matcher(id.trim().toLowerCase(Locale.ROOT)).matches();
    }

    /**
     * Parses a Chrome Web Store URL, Edge Add-ons URL, or bare 32-char extension ID.
     *
     * @return parsed reference, or null when input does not contain a valid extension ID.
     */
    public static ParsedStoreRef parseStoreInput(String input) {
        if (input == null) return null;
        String trimmed = input.trim();
        if (trimmed.isEmpty()) return null;

        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (isValidExtensionId(lower)) {
            return new ParsedStoreRef(STORE_CHROME, lower, trimmed);
        }

        boolean isEdge = lower.contains("microsoftedge.microsoft.com/addons/");
        boolean isChrome = lower.contains("chromewebstore.google.com/detail/")
            || lower.contains("chrome.google.com/webstore/detail/");

        if (!isEdge && !isChrome) {
            return null;
        }

        String pathOnly = lower;
        int q = pathOnly.indexOf('?');
        if (q >= 0) pathOnly = pathOnly.substring(0, q);
        int hash = pathOnly.indexOf('#');
        if (hash >= 0) pathOnly = pathOnly.substring(0, hash);

        Matcher m = EXT_ID_SEARCH_PATTERN.matcher(pathOnly);
        String lastMatch = null;
        while (m.find()) {
            lastMatch = m.group(1);
        }
        if (lastMatch != null && isValidExtensionId(lastMatch)) {
            return new ParsedStoreRef(isEdge ? STORE_EDGE : STORE_CHROME, lastMatch, trimmed);
        }
        return null;
    }

    public static String buildCrxDownloadUrl(String store, String extId) {
        if (!isValidExtensionId(extId)) {
            throw new IllegalArgumentException("Invalid extension id: " + extId);
        }
        String normId = extId.trim().toLowerCase(Locale.ROOT);
        if (STORE_EDGE.equalsIgnoreCase(store)) {
            return "https://edge.microsoft.com/extensionwebstorebase/v1/crx?response=redirect"
                + "&x=id%3D" + normId + "%26installsource%3Dondemand%26uc";
        }
        return "https://clients2.google.com/service/update2/crx?response=redirect"
            + "&prodversion=131.0.0.0&acceptformat=crx2,crx3"
            + "&x=id%3D" + normId + "%26uc";
    }

    // =========================================================================
    // 2. Proxy-Aware Official CRX Downloader
    // =========================================================================

    public int resolveActiveProxyPort() {
        VeilProxyManager pm = mProxyManager;
        if (pm != null && !pm.isDirect() && pm.getActiveLocalPort() > 0) {
            return pm.getActiveLocalPort();
        }
        return 0;
    }

    public byte[] downloadCrxBytes(String store, String extId) throws IOException {
        return downloadCrxBytes(store, extId, resolveActiveProxyPort());
    }

    public void downloadCrxToFile(String store, String extId, File targetFile) throws IOException {
        downloadCrxToFile(store, extId, resolveActiveProxyPort(), targetFile);
    }

    public static byte[] downloadCrxBytes(String store, String extId, int localProxyPort) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        downloadCrxToOutputStream(store, extId, localProxyPort, bos);
        return bos.toByteArray();
    }

    public static void downloadCrxToFile(String store, String extId, int localProxyPort, File targetFile) throws IOException {
        if (targetFile == null) {
            throw new IOException("Target CRX file is null");
        }
        File parent = targetFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        FileOutputStream fos = new FileOutputStream(targetFile);
        boolean ok = false;
        try {
            downloadCrxToOutputStream(store, extId, localProxyPort, fos);
            ok = true;
        } finally {
            try { fos.close(); } catch (IOException ignored) {}
            if (!ok && targetFile.exists()) {
                targetFile.delete();
            }
        }
    }

    private static void downloadCrxToOutputStream(
        String store,
        String extId,
        int localProxyPort,
        java.io.OutputStream out
    ) throws IOException {
        String currentUrl = buildCrxDownloadUrl(store, extId);
        Proxy proxy = localProxyPort > 0
            ? new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", localProxyPort))
            : Proxy.NO_PROXY;

        for (int redirects = 0; redirects <= AcidHttp.MAX_REDIRECTS; redirects++) {
            URL url = new URL(currentUrl);
            AcidHttp.validateHttpTargetForSsrf(url, false, "CRXDownload");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection(proxy);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(DOWNLOAD_TIMEOUT_MS);
            conn.setReadTimeout(DOWNLOAD_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
            try {
                int code = conn.getResponseCode();
                if (AcidHttp.isRedirectStatus(code)) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        throw new IOException("Redirect without Location header (HTTP " + code + ")");
                    }
                    URL nextUrl = new URL(url, loc.trim());
                    currentUrl = nextUrl.toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    throw new IOException("CRX download failed: HTTP " + code);
                }
                long contentLen = conn.getContentLengthLong();
                if (contentLen > MAX_CRX_DOWNLOAD_BYTES) {
                    throw new IOException("Extension package exceeds "
                        + (MAX_CRX_DOWNLOAD_BYTES / (1024 * 1024)) + " MB limit");
                }
                InputStream in = conn.getInputStream();
                try {
                    byte[] buf = new byte[16384];
                    long total = 0L;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        total += n;
                        if (total > MAX_CRX_DOWNLOAD_BYTES) {
                            throw new IOException("Extension package exceeds "
                                + (MAX_CRX_DOWNLOAD_BYTES / (1024 * 1024)) + " MB limit");
                        }
                        out.write(buf, 0, n);
                    }
                    return;
                } finally {
                    in.close();
                }
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Too many redirects while downloading CRX");
    }

    // =========================================================================
    // 3. CRX2 / CRX3 / ZIP Extraction & Zip-Slip Safe Unpack
    // =========================================================================

    /**
     * Extracts raw ZIP payload bytes from a CRX2, CRX3, or plain ZIP byte array.
     */
    public static byte[] extractZipPayloadFromCrx(byte[] crxBytes) {
        if (crxBytes == null || crxBytes.length < 4) {
            throw new IllegalArgumentException("Empty extension archive");
        }
        // Standard ZIP: PK\x03\x04
        if (crxBytes[0] == 0x50 && crxBytes[1] == 0x4B && crxBytes[2] == 0x03 && crxBytes[3] == 0x04) {
            return crxBytes;
        }
        // CRX magic: "Cr24" (0x43, 0x72, 0x32, 0x34)
        if (crxBytes[0] != 0x43 || crxBytes[1] != 0x72 || crxBytes[2] != 0x32 || crxBytes[3] != 0x34) {
            throw new IllegalArgumentException("Invalid CRX/ZIP header magic");
        }
        if (crxBytes.length < 12) {
            throw new IllegalArgumentException("Truncated CRX header");
        }
        long version = readUint32LE(crxBytes, 4);
        long zipOffset;
        if (version == 2L) {
            if (crxBytes.length < 16) {
                throw new IllegalArgumentException("Truncated CRX2 header");
            }
            long pubKeyLen = readUint32LE(crxBytes, 8);
            long sigLen = readUint32LE(crxBytes, 12);
            zipOffset = 16L + pubKeyLen + sigLen;
        } else if (version == 3L) {
            long headerSize = readUint32LE(crxBytes, 8);
            zipOffset = 12L + headerSize;
        } else {
            throw new IllegalArgumentException("Unsupported CRX version: " + version);
        }

        if (zipOffset < 12L || zipOffset + 4L > crxBytes.length) {
            throw new IllegalArgumentException("Invalid CRX ZIP offset: " + zipOffset);
        }
        int off = (int) zipOffset;
        if (crxBytes[off] != 0x50 || crxBytes[off + 1] != 0x4B) {
            throw new IllegalArgumentException("CRX payload is not a valid ZIP archive");
        }
        return Arrays.copyOfRange(crxBytes, off, crxBytes.length);
    }

    private static long readUint32LE(byte[] buf, int offset) {
        return ((long) (buf[offset] & 0xFF))
            | (((long) (buf[offset + 1] & 0xFF)) << 8)
            | (((long) (buf[offset + 2] & 0xFF)) << 16)
            | (((long) (buf[offset + 3] & 0xFF)) << 24);
    }

    /**
     * Streaming CRX2/CRX3/ZIP header skipper: returns an {@link InputStream} positioned at the
     * first byte of the embedded ZIP archive without buffering the full CRX payload in memory.
     */
    public static InputStream openZipStreamFromCrx(InputStream in) throws IOException {
        if (in == null) {
            throw new IllegalArgumentException("Empty extension archive stream");
        }
        byte[] magic = new byte[4];
        readFully(in, magic, 0, 4);
        // Standard ZIP: PK\x03\x04
        if (magic[0] == 0x50 && magic[1] == 0x4B && magic[2] == 0x03 && magic[3] == 0x04) {
            PushbackInputStream pbis = new PushbackInputStream(in, 4);
            pbis.unread(magic, 0, 4);
            return pbis;
        }
        // CRX magic: "Cr24"
        if (magic[0] != 0x43 || magic[1] != 0x72 || magic[2] != 0x32 || magic[3] != 0x34) {
            throw new IllegalArgumentException("Invalid CRX/ZIP header magic");
        }
        byte[] hdr8 = new byte[8];
        readFully(in, hdr8, 0, 8);
        long version = readUint32LE(hdr8, 0);
        long skipBytes;
        if (version == 2L) {
            long pubKeyLen = readUint32LE(hdr8, 4);
            byte[] sigBuf = new byte[4];
            readFully(in, sigBuf, 0, 4);
            long sigLen = readUint32LE(sigBuf, 0);
            skipBytes = pubKeyLen + sigLen;
        } else if (version == 3L) {
            skipBytes = readUint32LE(hdr8, 4);
        } else {
            throw new IllegalArgumentException("Unsupported CRX version: " + version);
        }

        if (skipBytes < 0L || skipBytes > 16L * 1024L * 1024L) {
            throw new IllegalArgumentException("Invalid CRX header length: " + skipBytes);
        }
        skipFully(in, skipBytes);

        byte[] zipSig = new byte[2];
        readFully(in, zipSig, 0, 2);
        if (zipSig[0] != 0x50 || zipSig[1] != 0x4B) {
            throw new IllegalArgumentException("CRX payload is not a valid ZIP archive");
        }
        PushbackInputStream pbis = new PushbackInputStream(in, 4);
        pbis.unread(zipSig, 0, 2);
        return pbis;
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int n = in.read(buf, off + read, len - read);
            if (n < 0) {
                throw new IllegalArgumentException("Truncated CRX/ZIP header");
            }
            read += n;
        }
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        long remaining = n;
        byte[] skipBuf = new byte[4096];
        while (remaining > 0) {
            int toRead = (int) Math.min(skipBuf.length, remaining);
            int r = in.read(skipBuf, 0, toRead);
            if (r < 0) {
                throw new IllegalArgumentException("Truncated CRX archive before ZIP payload");
            }
            remaining -= r;
        }
    }

    /**
     * Unpacks a CRX2, CRX3, or plain ZIP file directly to {@code targetDir} via streaming I/O
     * without allocating the archive as a single byte array.
     */
    public static void unpackCrxFileSafely(File crxOrZipFile, File targetDir) throws IOException {
        if (crxOrZipFile == null || !crxOrZipFile.isFile() || crxOrZipFile.length() < 4L) {
            throw new IOException("Extension archive file is missing or empty");
        }
        FileInputStream fis = new FileInputStream(crxOrZipFile);
        try {
            InputStream zipStream = openZipStreamFromCrx(fis);
            unpackZipStreamSafely(zipStream, targetDir);
        } finally {
            try { fis.close(); } catch (IOException ignored) {}
        }
    }

    /**
     * Unpacks a ZIP archive into {@code targetDir} with strict Zip-Slip, entry count,
     * and decompressed byte ceiling protections.
     */
    public static void unpackZipSafely(byte[] zipBytes, File targetDir) throws IOException {
        if (zipBytes == null || zipBytes.length == 0) {
            throw new IOException("Empty ZIP payload");
        }
        unpackZipStreamSafely(new ByteArrayInputStream(zipBytes), targetDir);
    }

    /**
     * Streaming version of {@link #unpackZipSafely(byte[], File)} avoiding large heap buffers.
     */
    public static void unpackZipStreamSafely(InputStream zipStream, File targetDir) throws IOException {
        if (zipStream == null) {
            throw new IOException("Empty ZIP stream");
        }
        if (targetDir == null) {
            throw new IOException("Target directory is null");
        }
        if (targetDir.exists()) {
            deleteRecursive(targetDir);
        }
        if (!targetDir.mkdirs() && !targetDir.isDirectory()) {
            throw new IOException("Cannot create extension directory: " + targetDir.getAbsolutePath());
        }

        String canonRoot = targetDir.getCanonicalPath();
        String canonRootPrefix = canonRoot.endsWith(File.separator) ? canonRoot : canonRoot + File.separator;

        int entryCount = 0;
        long totalBytes = 0L;

        ZipInputStream zis = new ZipInputStream(zipStream);
        try {
            ZipEntry entry;
            byte[] buf = new byte[16384];
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw new SecurityException("Extension archive exceeds " + MAX_ZIP_ENTRIES + " file entries");
                }
                String rawName = entry.getName();
                if (isUnsafeZipEntryName(rawName)) {
                    throw new SecurityException("Zip-Slip blocked unsafe entry: " + rawName);
                }

                File outFile = new File(targetDir, rawName);
                String canonOut = outFile.getCanonicalPath();
                if (entry.isDirectory()) {
                    if (!canonOut.equals(canonRoot) && !canonOut.startsWith(canonRootPrefix)) {
                        throw new SecurityException("Zip-Slip blocked directory entry: " + rawName);
                    }
                    if (!outFile.exists() && !outFile.mkdirs()) {
                        throw new IOException("Failed to create directory: " + rawName);
                    }
                    continue;
                }

                if (!canonOut.startsWith(canonRootPrefix)) {
                    throw new SecurityException("Zip-Slip blocked file entry: " + rawName);
                }
                File parent = outFile.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("Failed to create parent directory for: " + rawName);
                }

                FileOutputStream fos = new FileOutputStream(outFile);
                try {
                    int n;
                    while ((n = zis.read(buf)) != -1) {
                        totalBytes += n;
                        if (totalBytes > MAX_UNPACKED_BYTES) {
                            throw new IOException("Unpacked extension exceeds "
                                + (MAX_UNPACKED_BYTES / (1024L * 1024L)) + " MB size limit");
                        }
                        fos.write(buf, 0, n);
                    }
                } finally {
                    fos.close();
                }
                zis.closeEntry();
            }
        } catch (IOException | RuntimeException e) {
            deleteRecursive(targetDir);
            throw e;
        } finally {
            zis.close();
        }
    }

    private static boolean isUnsafeZipEntryName(String name) {
        if (name == null || name.isEmpty()) return true;
        if (name.indexOf('\0') >= 0) return true;
        if (name.startsWith("/") || name.startsWith("\\")) return true;
        if (name.length() >= 2 && Character.isLetter(name.charAt(0)) && name.charAt(1) == ':') return true;
        String normalized = name.replace('\\', '/');
        String[] parts = normalized.split("/");
        for (String part : parts) {
            if ("..".equals(part)) return true;
        }
        return false;
    }

    // =========================================================================
    // 4. manifest.json + _locales i18n Parsing & Compatibility Evaluation
    // =========================================================================

    public static ManifestInfo parseManifestAndLocales(File extDir, String extId) throws IOException {
        if (extDir == null || !extDir.isDirectory()) {
            throw new IOException("Extension directory missing");
        }
        File manifestFile = new File(extDir, "manifest.json");
        if (!manifestFile.isFile()) {
            throw new IOException("manifest.json not found in archive");
        }
        String rawText = AcidIo.readFileUtf8OrEmpty(manifestFile, 2 * 1024 * 1024);
        if (rawText.trim().isEmpty()) {
            throw new IOException("manifest.json is empty");
        }
        // Strip UTF-8 BOM if present
        if (rawText.startsWith("\uFEFF")) {
            rawText = rawText.substring(1);
        }
        JSONObject manifest;
        try {
            manifest = new JSONObject(rawText);
        } catch (Exception e) {
            throw new IOException("Invalid manifest.json: " + e.getMessage(), e);
        }

        String defaultLocale = manifest.optString("default_locale", "").trim();
        Map<String, String> localeMessages = loadBestLocaleMessages(extDir, defaultLocale);

        String rawName = manifest.optString("name", "").trim();
        String name = resolveI18nPlaceholders(rawName, localeMessages);
        if (name.isEmpty()) name = extId;

        String rawDesc = manifest.optString("description", "").trim();
        String description = resolveI18nPlaceholders(rawDesc, localeMessages);

        String version = manifest.optString("version", "1.0").trim();
        int manifestVersion = manifest.optInt("manifest_version", 2);

        String iconPath = extractBestIconPath(manifest);
        String defaultPopup = extractDefaultPopup(manifest);
        String optionsPage = extractOptionsPage(manifest);
        List<ContentScriptRule> contentScripts = extractContentScripts(manifest);
        List<String> permissions = extractStringList(manifest.optJSONArray("permissions"));
        List<String> hostPermissions = extractStringList(manifest.optJSONArray("host_permissions"));
        boolean hasBackground = detectHasBackground(manifest);

        return new ManifestInfo(
            extId,
            name,
            description,
            version,
            manifestVersion,
            defaultLocale,
            iconPath,
            defaultPopup,
            optionsPage,
            contentScripts,
            permissions,
            hostPermissions,
            hasBackground,
            localeMessages,
            manifest
        );
    }

    public static Map<String, String> loadBestLocaleMessages(File extDir, String defaultLocale) {
        File localesDir = new File(extDir, "_locales");
        if (!localesDir.isDirectory()) return Collections.emptyMap();

        List<String> candidates = new ArrayList<String>();
        candidates.add("zh_CN");
        candidates.add("zh-CN");
        candidates.add("zh");
        if (defaultLocale != null && !defaultLocale.isEmpty()) {
            candidates.add(defaultLocale);
        }
        candidates.add("en");
        candidates.add("en_US");

        File chosenMessages = null;
        for (String loc : candidates) {
            File f = safeChildFile(localesDir, loc);
            if (f != null && f.isDirectory()) {
                File msg = new File(f, "messages.json");
                if (msg.isFile()) {
                    chosenMessages = msg;
                    break;
                }
            }
        }
        if (chosenMessages == null) {
            File[] children = localesDir.listFiles();
            if (children != null) {
                Arrays.sort(children, new Comparator<File>() {
                    @Override
                    public int compare(File a, File b) {
                        return a.getName().compareToIgnoreCase(b.getName());
                    }
                });
                for (File c : children) {
                    if (c.isDirectory()) {
                        File msg = new File(c, "messages.json");
                        if (msg.isFile()) {
                            chosenMessages = msg;
                            break;
                        }
                    }
                }
            }
        }
        if (chosenMessages == null) return Collections.emptyMap();

        String jsonStr = AcidIo.readFileUtf8OrEmpty(chosenMessages, 2 * 1024 * 1024);
        if (jsonStr.startsWith("\uFEFF")) jsonStr = jsonStr.substring(1);
        if (jsonStr.trim().isEmpty()) return Collections.emptyMap();

        Map<String, String> map = new LinkedHashMap<String, String>();
        try {
            JSONObject obj = new JSONObject(jsonStr);
            Iterator<?> keys = obj.keys();
            while (keys.hasNext()) {
                String k = String.valueOf(keys.next());
                JSONObject entry = obj.optJSONObject(k);
                if (entry != null) {
                    String msg = entry.optString("message", "");
                    if (!msg.isEmpty()) {
                        map.put(k.toLowerCase(Locale.ROOT), msg);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to parse locale messages.json", e);
        }
        return map;
    }

    public static String resolveI18nPlaceholders(String input, Map<String, String> localeMessages) {
        if (input == null || input.isEmpty()) return "";
        if (localeMessages == null || localeMessages.isEmpty() || !input.contains("__MSG_")) {
            return input;
        }
        Matcher m = MSG_PLACEHOLDER_PATTERN.matcher(input);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1);
            String val = key != null ? localeMessages.get(key.toLowerCase(Locale.ROOT)) : null;
            if (val != null) {
                m.appendReplacement(sb, Matcher.quoteReplacement(val));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String extractBestIconPath(JSONObject manifest) {
        String best = pickLargestIconFromObject(manifest.optJSONObject("icons"));
        if (!best.isEmpty()) return best;
        JSONObject action = manifest.optJSONObject("action");
        if (action == null) action = manifest.optJSONObject("browser_action");
        if (action == null) action = manifest.optJSONObject("page_action");
        if (action != null) {
            Object di = action.opt("default_icon");
            if (di instanceof String) {
                return cleanRelPath((String) di);
            } else if (di instanceof JSONObject) {
                return pickLargestIconFromObject((JSONObject) di);
            }
        }
        return "";
    }

    private static String pickLargestIconFromObject(JSONObject icons) {
        if (icons == null) return "";
        int bestSize = -1;
        String bestPath = "";
        Iterator<?> keys = icons.keys();
        while (keys.hasNext()) {
            String k = String.valueOf(keys.next());
            String path = cleanRelPath(icons.optString(k, ""));
            if (path.isEmpty()) continue;
            int size = 0;
            try {
                size = Integer.parseInt(k.trim());
            } catch (Exception ignored) {}
            if (size >= bestSize) {
                bestSize = size;
                bestPath = path;
            }
        }
        return bestPath;
    }

    private static String extractDefaultPopup(JSONObject manifest) {
        JSONObject action = manifest.optJSONObject("action");
        if (action != null) {
            String p = cleanRelPath(action.optString("default_popup", ""));
            if (!p.isEmpty()) return p;
        }
        JSONObject browserAction = manifest.optJSONObject("browser_action");
        if (browserAction != null) {
            String p = cleanRelPath(browserAction.optString("default_popup", ""));
            if (!p.isEmpty()) return p;
        }
        JSONObject pageAction = manifest.optJSONObject("page_action");
        if (pageAction != null) {
            String p = cleanRelPath(pageAction.optString("default_popup", ""));
            if (!p.isEmpty()) return p;
        }
        return "";
    }

    private static String extractOptionsPage(JSONObject manifest) {
        String opt = cleanRelPath(manifest.optString("options_page", ""));
        if (!opt.isEmpty()) return opt;
        JSONObject optUi = manifest.optJSONObject("options_ui");
        if (optUi != null) {
            return cleanRelPath(optUi.optString("page", ""));
        }
        return "";
    }

    private static List<ContentScriptRule> extractContentScripts(JSONObject manifest) {
        JSONArray arr = manifest.optJSONArray("content_scripts");
        if (arr == null || arr.length() == 0) return Collections.emptyList();
        List<ContentScriptRule> rules = new ArrayList<ContentScriptRule>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) continue;
            List<String> matches = extractStringList(item.optJSONArray("matches"));
            List<String> excludes = extractStringList(item.optJSONArray("exclude_matches"));
            List<String> js = extractCleanPathList(item.optJSONArray("js"));
            List<String> css = extractCleanPathList(item.optJSONArray("css"));
            String runAt = item.optString("run_at", "document_idle");
            boolean allFrames = item.optBoolean("all_frames", false);
            rules.add(new ContentScriptRule(matches, excludes, js, css, runAt, allFrames));
        }
        return rules;
    }

    private static List<String> extractStringList(JSONArray arr) {
        if (arr == null || arr.length() == 0) return Collections.emptyList();
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "").trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private static List<String> extractCleanPathList(JSONArray arr) {
        if (arr == null || arr.length() == 0) return Collections.emptyList();
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < arr.length(); i++) {
            String s = cleanRelPath(arr.optString(i, ""));
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private static boolean detectHasBackground(JSONObject manifest) {
        JSONObject bg = manifest.optJSONObject("background");
        if (bg == null) return false;
        if (!bg.optString("service_worker", "").trim().isEmpty()) return true;
        if (!bg.optString("page", "").trim().isEmpty()) return true;
        JSONArray scripts = bg.optJSONArray("scripts");
        return scripts != null && scripts.length() > 0;
    }

    public static String cleanRelPath(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replace('\\', '/');
        while (s.startsWith("/")) s = s.substring(1);
        while (s.startsWith("./")) s = s.substring(2);
        return s;
    }

    /**
     * Evaluates compatibility of a parsed extension against Veil's WebView extension runtime.
     */
    public static CompatReport evaluateCompatibility(ManifestInfo info, String extId) {
        String idLower = extId != null ? extId.trim().toLowerCase(Locale.ROOT) : "";
        String nameLower = info != null && info.name != null ? info.name.toLowerCase(Locale.ROOT) : "";

        boolean isAdBlockAlt = KNOWN_ADBLOCK_EXT_IDS.contains(idLower)
            || nameLower.contains("ublock")
            || nameLower.contains("adguard")
            || nameLower.contains("adblock");
        if (isAdBlockAlt) {
            return new CompatReport(
                COMPAT_NATIVE_ALT,
                "💡 推荐用 Veil 内置能力",
                "Veil 已内置 ABP 原生级广告拦截（shouldInterceptRequest + 元素隐藏），WebView 无法运行浏览器底层网络过滤扩展，建议直接使用 Veil 内置广告拦截。"
            );
        }

        boolean isUserscriptAlt = KNOWN_USERSCRIPT_EXT_IDS.contains(idLower)
            || nameLower.contains("tampermonkey")
            || nameLower.contains("violentmonkey")
            || nameLower.contains("scriptcat")
            || nameLower.contains("篡改猴");
        if (isUserscriptAlt) {
            return new CompatReport(
                COMPAT_NATIVE_ALT,
                "💡 推荐用 Veil 内置能力",
                "Veil 已内置满血油猴脚本引擎（支持 @grant / GM_xmlhttpRequest 代理联动 / 隐身容器放行 / Greasy Fork 一键安装），无需额外安装脚本管理器扩展。"
            );
        }

        if (info == null) {
            return new CompatReport(COMPAT_PARTIAL, "⚠️ 部分兼容", "无法读取 manifest 详情");
        }

        List<String> heavyPerms = new ArrayList<String>();
        for (String p : info.permissions) {
            String pl = p.toLowerCase(Locale.ROOT);
            if (pl.contains("declarativenetrequest")
                || "webrequest".equals(pl)
                || "webrequestblocking".equals(pl)
                || "debugger".equals(pl)
                || "proxy".equals(pl)
                || "vpnprovider".equals(pl)
                || "nativemessaging".equals(pl)
                || "offscreen".equals(pl)) {
                heavyPerms.add(p);
            }
        }

        if (!heavyPerms.isEmpty()) {
            return new CompatReport(
                COMPAT_PARTIAL,
                "⚠️ 部分兼容",
                "包含底层 Chrome API (" + TextJoinHelper.join(", ", heavyPerms) + ")；内容脚本、Popup 弹窗与 Storage/Cookies 可用，但底层网络拦截与持久后台 Service Worker 受 Android WebView 边界限制。"
            );
        }

        if (info.hasBackground && info.contentScripts.isEmpty() && info.defaultPopup.isEmpty()) {
            return new CompatReport(
                COMPAT_PARTIAL,
                "⚠️ 部分兼容",
                "该扩展主要依赖后台 Service Worker，不包含页面内容脚本或 Popup 界面，在移动端 WebView 下仅提供有限支持。"
            );
        }

        if (info.hasBackground) {
            return new CompatReport(
                COMPAT_FULL,
                "✅ 良好兼容",
                "内容脚本 / CSS 注入 / Popup / chrome.storage / chrome.cookies 均可正常运行（注：后台 Service Worker 仅以轻量兼容模式服务页面逻辑）。"
            );
        }

        return new CompatReport(
            COMPAT_FULL,
            "✅ 良好兼容",
            "基于内容脚本 / CSS / Popup / Storage / Cookies，与 Veil 轻量扩展引擎完全兼容。"
        );
    }

    private static final class TextJoinHelper {
        static String join(String sep, List<String> items) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) sb.append(sep);
                sb.append(items.get(i));
            }
            return sb.toString();
        }
    }

    // =========================================================================
    // 5. Staging, Install, Persistence & Query
    // =========================================================================

    public PreparedInstall prepareFromStore(String store, String extId) throws IOException {
        if (!isValidExtensionId(extId)) {
            throw new IllegalArgumentException("无效的 32 位扩展 ID");
        }
        ensureDirs();
        String normId = extId.trim().toLowerCase(Locale.ROOT);
        File tempArchive = new File(mStagingRootDir, normId + "_" + System.currentTimeMillis() + ".crx.tmp");
        try {
            downloadCrxToFile(store, normId, tempArchive);
            return prepareFromArchiveFile(normId, store, tempArchive);
        } finally {
            if (tempArchive.exists()) {
                tempArchive.delete();
            }
        }
    }

    public PreparedInstall prepareFromLocalArchive(String fileNameHint, byte[] archiveBytes) throws IOException {
        if (archiveBytes == null || archiveBytes.length == 0) {
            throw new IOException("扩展文件为空");
        }
        String extId = deriveLocalExtensionId(fileNameHint, archiveBytes);
        return prepareFromArchiveBytes(extId, STORE_LOCAL, archiveBytes);
    }

    public PreparedInstall prepareFromLocalStream(String fileNameHint, InputStream in) throws IOException {
        if (in == null) {
            throw new IOException("扩展文件流为空");
        }
        ensureDirs();
        File tempArchive = new File(mStagingRootDir, "local_" + System.currentTimeMillis() + ".crx.tmp");
        try {
            FileOutputStream fos = new FileOutputStream(tempArchive);
            try {
                byte[] buf = new byte[16384];
                long total = 0L;
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_CRX_DOWNLOAD_BYTES) {
                        throw new IOException("Extension package exceeds "
                            + (MAX_CRX_DOWNLOAD_BYTES / (1024 * 1024)) + " MB limit");
                    }
                    fos.write(buf, 0, n);
                }
            } finally {
                fos.close();
            }
            if (tempArchive.length() == 0L) {
                throw new IOException("扩展文件为空");
            }
            String extId = deriveLocalExtensionId(fileNameHint, tempArchive);
            return prepareFromArchiveFile(extId, STORE_LOCAL, tempArchive);
        } finally {
            if (tempArchive.exists()) {
                tempArchive.delete();
            }
        }
    }

    public PreparedInstall prepareFromArchiveFile(String extId, String store, File archiveFile) throws IOException {
        ensureDirs();
        File stagingDir = new File(mStagingRootDir, extId + "_" + System.currentTimeMillis());
        try {
            unpackCrxFileSafely(archiveFile, stagingDir);
            ManifestInfo manifest = parseManifestAndLocales(stagingDir, extId);
            CompatReport compat = evaluateCompatibility(manifest, extId);
            return new PreparedInstall(extId, store != null ? store : STORE_LOCAL, stagingDir, manifest, compat);
        } catch (IOException | RuntimeException e) {
            deleteRecursive(stagingDir);
            throw e;
        }
    }

    public PreparedInstall prepareFromArchiveBytes(String extId, String store, byte[] archiveBytes) throws IOException {
        ensureDirs();
        byte[] zipBytes = extractZipPayloadFromCrx(archiveBytes);
        File stagingDir = new File(mStagingRootDir, extId + "_" + System.currentTimeMillis());
        try {
            unpackZipSafely(zipBytes, stagingDir);
            ManifestInfo manifest = parseManifestAndLocales(stagingDir, extId);
            CompatReport compat = evaluateCompatibility(manifest, extId);
            return new PreparedInstall(extId, store != null ? store : STORE_LOCAL, stagingDir, manifest, compat);
        } catch (IOException | RuntimeException e) {
            deleteRecursive(stagingDir);
            throw e;
        }
    }

    public ExtensionRecord commitPreparedInstall(PreparedInstall prepared) throws IOException {
        if (prepared == null || prepared.stagingDir == null || !prepared.stagingDir.isDirectory()) {
            throw new IOException("暂存扩展包不存在");
        }
        ensureDirs();
        File finalDir = getExtensionDir(prepared.extId);
        if (finalDir == null) {
            throw new IOException("非法扩展 ID");
        }
        if (finalDir.exists()) {
            deleteRecursive(finalDir);
        }
        if (!prepared.stagingDir.renameTo(finalDir)) {
            copyRecursive(prepared.stagingDir, finalDir);
            deleteRecursive(prepared.stagingDir);
        }

        ManifestInfo m = prepared.manifest;
        CompatReport c = prepared.compat;
        ExtensionRecord rec = new ExtensionRecord(
            prepared.extId,
            m.name,
            m.description,
            m.version,
            m.manifestVersion,
            prepared.store,
            System.currentTimeMillis(),
            true,
            true, // allowInStealth defaults to true for user-installed extensions; toggleable per extension
            c.level,
            c.summary,
            m.iconPath,
            m.defaultPopup,
            m.optionsPage,
            m.permissions,
            m.contentScripts,
            m.localeMessages,
            m.rawManifest
        );
        synchronized (mLock) {
            mRecords.put(rec.id, rec);
        }
        saveToDisk();
        return rec;
    }

    public void discardPreparedInstall(PreparedInstall prepared) {
        if (prepared != null && prepared.stagingDir != null) {
            deleteRecursive(prepared.stagingDir);
        }
    }

    public static String deriveLocalExtensionId(String fileNameHint, File archiveFile) {
        byte[] prefix = null;
        if (archiveFile != null && archiveFile.isFile()) {
            try {
                FileInputStream fis = new FileInputStream(archiveFile);
                try {
                    byte[] buf = new byte[4096];
                    int read = 0;
                    while (read < buf.length) {
                        int n = fis.read(buf, read, buf.length - read);
                        if (n <= 0) break;
                        read += n;
                    }
                    prefix = Arrays.copyOf(buf, read);
                } finally {
                    fis.close();
                }
            } catch (Exception ignored) {}
        }
        return deriveLocalExtensionId(fileNameHint, prefix);
    }

    public static String deriveLocalExtensionId(String fileNameHint, byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            if (fileNameHint != null) {
                md.update(fileNameHint.getBytes(StandardCharsets.UTF_8));
            }
            if (bytes != null) {
                md.update(bytes, 0, Math.min(bytes.length, 4096));
            }
            byte[] digest = md.digest();
            // Encode 16 bytes into 32 Chrome-compatible [a-p] chars
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                int b = digest[i] & 0xFF;
                sb.append((char) ('a' + ((b >> 4) & 0x0F)));
                sb.append((char) ('a' + (b & 0x0F)));
            }
            return sb.toString();
        } catch (Exception e) {
            return "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        }
    }

    public List<ExtensionRecord> listExtensions() {
        synchronized (mLock) {
            return new ArrayList<ExtensionRecord>(mRecords.values());
        }
    }

    public ExtensionRecord getExtension(String extId) {
        if (extId == null) return null;
        synchronized (mLock) {
            return mRecords.get(extId.trim());
        }
    }

    public boolean setExtensionEnabled(String extId, boolean enabled) {
        ExtensionRecord rec;
        synchronized (mLock) {
            rec = mRecords.get(extId);
            if (rec == null) return false;
            rec.enabled = enabled;
        }
        saveToDisk();
        return true;
    }

    public boolean setExtensionAllowInStealth(String extId, boolean allow) {
        ExtensionRecord rec;
        synchronized (mLock) {
            rec = mRecords.get(extId);
            if (rec == null) return false;
            rec.allowInStealth = allow;
        }
        saveToDisk();
        return true;
    }

    public boolean uninstallExtension(String extId) {
        if (extId == null || extId.trim().isEmpty()) return false;
        ExtensionRecord removed;
        synchronized (mLock) {
            removed = mRecords.remove(extId.trim());
        }
        File dir = getExtensionDir(extId);
        if (dir != null && dir.exists()) {
            deleteRecursive(dir);
        }
        if (removed != null) {
            saveToDisk();
            return true;
        }
        return false;
    }

    public File resolveExtensionAssetFile(String extId, String relPath) {
        File extDir = getExtensionDir(extId);
        if (extDir == null || !extDir.isDirectory()) return null;
        String clean = cleanRelPath(relPath);
        if (clean.isEmpty()) return null;
        return safeChildFile(extDir, clean);
    }

    public File getStorageFile(String extId) {
        File extDir = getExtensionDir(extId);
        if (extDir == null) return null;
        return new File(extDir, "storage.json");
    }

    public void loadFromDisk() {
        synchronized (mLock) {
            mRecords.clear();
            if (!mMetadataFile.isFile()) return;
            String raw = AcidIo.readFileUtf8OrEmpty(mMetadataFile, 4 * 1024 * 1024);
            if (raw.trim().isEmpty()) return;
            try {
                JSONObject root = new JSONObject(raw);
                JSONArray arr = root.optJSONArray("extensions");
                if (arr == null) return;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String id = o.optString("id", "").trim();
                    if (id.isEmpty()) continue;
                    File extDir = getExtensionDir(id);
                    if (extDir == null || !extDir.isDirectory()) continue;
                    try {
                        ManifestInfo m = parseManifestAndLocales(extDir, id);
                        CompatReport c = evaluateCompatibility(m, id);
                        ExtensionRecord rec = new ExtensionRecord(
                            id,
                            o.optString("name", m.name),
                            o.optString("description", m.description),
                            o.optString("version", m.version),
                            o.optInt("manifestVersion", m.manifestVersion),
                            o.optString("store", STORE_CHROME),
                            o.optLong("installTime", System.currentTimeMillis()),
                            o.optBoolean("enabled", true),
                            o.optBoolean("allowInStealth", true),
                            o.optString("compatLevel", c.level),
                            o.optString("compatSummary", c.summary),
                            m.iconPath,
                            m.defaultPopup,
                            m.optionsPage,
                            m.permissions,
                            m.contentScripts,
                            m.localeMessages,
                            m.rawManifest
                        );
                        mRecords.put(id, rec);
                    } catch (Exception e) {
                        Log.w(TAG, "Skipping broken extension dir: " + id, e);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to load veil_extensions.json", e);
            }
        }
    }

    public boolean saveToDisk() {
        JSONObject root = new JSONObject();
        try {
            root.put("version", 1);
            JSONArray arr = new JSONArray();
            synchronized (mLock) {
                for (ExtensionRecord rec : mRecords.values()) {
                    arr.put(rec.toJson());
                }
            }
            root.put("extensions", arr);
            return AcidIo.writeFileUtf8Safe(mMetadataFile, root.toString());
        } catch (Exception e) {
            Log.w(TAG, "Failed to save veil_extensions.json", e);
            return false;
        }
    }

    // =========================================================================
    // File Safety Helpers
    // =========================================================================

    static File safeChildFile(File rootDir, String relPath) {
        if (rootDir == null || relPath == null || relPath.isEmpty()) return null;
        if (relPath.indexOf('\0') >= 0) return null;
        try {
            String canonRoot = rootDir.getCanonicalPath();
            String prefix = canonRoot.endsWith(File.separator) ? canonRoot : canonRoot + File.separator;
            File candidate = new File(rootDir, relPath);
            String canonCandidate = candidate.getCanonicalPath();
            if (canonCandidate.startsWith(prefix)) {
                return candidate;
            }
        } catch (Exception ignored) {}
        return null;
    }

    static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        f.delete();
    }

    private static void copyRecursive(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) {
                throw new IOException("Cannot create dir: " + dst);
            }
            File[] children = src.listFiles();
            if (children != null) {
                for (File c : children) {
                    copyRecursive(c, new File(dst, c.getName()));
                }
            }
        } else {
            FileInputStreamBridge.copyFile(src, dst);
        }
    }

    private static final class FileInputStreamBridge {
        static void copyFile(File src, File dst) throws IOException {
            java.io.FileInputStream in = new java.io.FileInputStream(src);
            try {
                FileOutputStream out = new FileOutputStream(dst);
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
        }
    }
}
