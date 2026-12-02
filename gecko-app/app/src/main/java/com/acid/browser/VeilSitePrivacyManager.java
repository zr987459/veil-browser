package com.acid.browser;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Container-isolated Site Permissions & Anti-Tracking Privacy Manager.
 *
 * <p>Persists per-(containerId, normalizedOrigin) permission policies
 * ({@link #PERM_MICROPHONE}, {@link #PERM_CAMERA}, {@link #PERM_GEOLOCATION},
 * {@link #PERM_PROTECTED_MEDIA}) and global privacy switches
 * ({@code blockThirdPartyCookies}, {@code gpcEnabled}, {@code blockAutoplayMedia},
 * {@code defaultBlockLocation}, {@code defaultBlockCamera}) into {@value #FILE_NAME}.
 */
public final class VeilSitePrivacyManager {

    private static final String TAG = "VeilSitePrivacy";
    public static final String FILE_NAME = "veil_site_privacy.json";

    public static final String PERM_MICROPHONE = "microphone";
    public static final String PERM_CAMERA = "camera";
    public static final String PERM_GEOLOCATION = "geolocation";
    public static final String PERM_PROTECTED_MEDIA = "protected_media";
    public static final String PERM_NOTIFICATIONS = "notifications";

    public static final String[] ALL_PERMISSIONS = new String[]{
        PERM_MICROPHONE,
        PERM_CAMERA,
        PERM_GEOLOCATION,
        PERM_PROTECTED_MEDIA
    };

    public static final String POLICY_ASK = "ask";
    public static final String POLICY_ALLOW = "allow";
    public static final String POLICY_DENY = "deny";

    public static final String GOOGLE_SIGNIN_MODE_EDGE = "edge";
    public static final String GOOGLE_SIGNIN_MODE_CLEAN_CHROME = "clean_chrome";
    public static final String GOOGLE_SIGNIN_MODE_OFF = "off";

    public static final class SiteRule {
        public final String containerId;
        public final String origin;
        public final Map<String, String> permissions;

        public SiteRule(String containerId, String origin, Map<String, String> permissions) {
            this.containerId = VeilContainerManager.normalizeContainerId(containerId);
            this.origin = origin != null ? origin : "";
            this.permissions = permissions != null
                ? Collections.unmodifiableMap(new LinkedHashMap<String, String>(permissions))
                : Collections.<String, String>emptyMap();
        }
    }

    private final File mFile;
    private final Object mLock = new Object();
    private final Object mWriteLock = new Object();

    // Key: containerId + "|" + normalizedOrigin
    private final Map<String, Map<String, String>> mSitePolicies =
        new LinkedHashMap<String, Map<String, String>>();

    private boolean mAntiTrackingEnabled = true;
    private boolean mBlockThirdPartyCookies = false;
    private boolean mGpcEnabled = true;
    private boolean mBlockAutoplayMedia = false;
    private boolean mDefaultBlockLocation = false;
    private boolean mDefaultBlockCamera = false;
    private String mGoogleSignInMode = GOOGLE_SIGNIN_MODE_EDGE;
    private boolean mGoogleSignInCompatEnabled = true;

    public VeilSitePrivacyManager(Context context) {
        this(context != null ? new File(context.getFilesDir(), FILE_NAME) : null);
    }

    /** Pure-Java testable constructor taking an explicit JSON file. */
    public VeilSitePrivacyManager(File file) {
        mFile = file;
        load();
    }

    // ------------------------------------------------------------------ Normalization Helpers

    public static String normalizePermissionType(String permType) {
        if (permType == null) return "";
        String s = permType.trim().toLowerCase(Locale.ROOT);
        if (PERM_MICROPHONE.equals(s) || "mic".equals(s) || "audio".equals(s)) return PERM_MICROPHONE;
        if (PERM_CAMERA.equals(s) || "video".equals(s)) return PERM_CAMERA;
        if (PERM_GEOLOCATION.equals(s) || "location".equals(s) || "geo".equals(s)) return PERM_GEOLOCATION;
        if (PERM_PROTECTED_MEDIA.equals(s) || "drm".equals(s) || "protectedmedia".equals(s)) {
            return PERM_PROTECTED_MEDIA;
        }
        if (PERM_NOTIFICATIONS.equals(s) || "notification".equals(s)) {
            return PERM_NOTIFICATIONS;
        }
        return "";
    }

    public static String normalizePolicy(String policy) {
        if (policy == null) return POLICY_ASK;
        String s = policy.trim().toLowerCase(Locale.ROOT);
        if (POLICY_ALLOW.equals(s)) return POLICY_ALLOW;
        if (POLICY_DENY.equals(s)) return POLICY_DENY;
        return POLICY_ASK;
    }

    /**
     * Normalizes an origin/URL to {@code scheme://host[:port]} (omitting default ports 80/443).
     * Returns {@code ""} for non-web schemes ({@code about:}, {@code file:}, {@code acid:}, etc.).
     */
    public static String normalizeOrigin(String urlOrOrigin) {
        if (urlOrOrigin == null) return "";
        String s = urlOrOrigin.trim();
        if (s.isEmpty()) return "";
        String low = s.toLowerCase(Locale.ROOT);
        if (low.startsWith("about:")
            || low.startsWith("file:")
            || low.startsWith("data:")
            || low.startsWith("javascript:")
            || low.startsWith("blob:")
            || low.startsWith("acid:")) {
            return "";
        }

        String scheme = "https";
        int schemeIdx = s.indexOf("://");
        if (schemeIdx >= 0) {
            scheme = s.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return "";
            }
            s = s.substring(schemeIdx + 3);
        } else if (s.contains(":")) {
            // Non-http scheme like intent:, tel:, mailto: unless host:port
            int colon = s.indexOf(':');
            String prefix = s.substring(0, colon);
            if (!prefix.contains(".") && !"localhost".equalsIgnoreCase(prefix) && !prefix.startsWith("[")) {
                return "";
            }
        }

        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        int at = s.lastIndexOf('@');
        if (at >= 0) s = s.substring(at + 1);
        s = s.trim();
        if (s.isEmpty()) return "";

        String host;
        String portPart = "";
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close <= 1) return "";
            host = s.substring(0, close + 1).toLowerCase(Locale.ROOT);
            if (close + 1 < s.length() && s.charAt(close + 1) == ':') {
                portPart = sanitizePort(s.substring(close + 2));
            }
        } else {
            int colon = s.lastIndexOf(':');
            if (colon > 0 && s.indexOf(':') == colon) {
                host = s.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                portPart = sanitizePort(s.substring(colon + 1));
            } else {
                host = s.toLowerCase(Locale.ROOT);
            }
        }
        while (host.startsWith(".")) host = host.substring(1);
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty()) return "";

        if (("http".equals(scheme) && "80".equals(portPart))
            || ("https".equals(scheme) && "443".equals(portPart))) {
            portPart = "";
        }
        return scheme + "://" + host + (portPart.isEmpty() ? "" : (":" + portPart));
    }

    private static String sanitizePort(String rawPort) {
        if (rawPort == null) return "";
        String p = rawPort.trim();
        if (p.isEmpty()) return "";
        for (int i = 0; i < p.length(); i++) {
            if (!Character.isDigit(p.charAt(i))) return "";
        }
        try {
            int v = Integer.parseInt(p);
            if (v > 0 && v <= 65535) return String.valueOf(v);
        } catch (NumberFormatException ignored) {}
        return "";
    }

    public static String buildScopeKey(String containerId, String originOrUrl) {
        String normOrigin = normalizeOrigin(originOrUrl);
        if (normOrigin.isEmpty()) return "";
        return VeilContainerManager.normalizeContainerId(containerId) + "|" + normOrigin;
    }

    // ------------------------------------------------------------------ Site Permissions API

    /** Returns the explicit stored policy for {@code (containerId, origin, permType)}, or {@link #POLICY_ASK}. */
    public String getSitePermission(String containerId, String originOrUrl, String permType) {
        String key = buildScopeKey(containerId, originOrUrl);
        String perm = normalizePermissionType(permType);
        if (key.isEmpty() || perm.isEmpty()) return POLICY_ASK;
        synchronized (mLock) {
            Map<String, String> map = mSitePolicies.get(key);
            if (map == null) return POLICY_ASK;
            String val = map.get(perm);
            return val != null ? normalizePolicy(val) : POLICY_ASK;
        }
    }

    /**
     * Resolves the effective permission policy considering both explicit per-container site rules
     * and global default-block switches ({@code defaultBlockLocation}, {@code defaultBlockCamera}).
     * Site-specific {@code allow} / {@code deny} overrides always take precedence.
     */
    public String resolveEffectivePolicy(String containerId, String originOrUrl, String permType) {
        String perm = normalizePermissionType(permType);
        if (perm.isEmpty()) return POLICY_DENY;
        String explicit = getSitePermission(containerId, originOrUrl, perm);
        if (!POLICY_ASK.equals(explicit)) {
            return explicit;
        }
        synchronized (mLock) {
            if (PERM_GEOLOCATION.equals(perm) && mDefaultBlockLocation) {
                return POLICY_DENY;
            }
            if (PERM_CAMERA.equals(perm) && mDefaultBlockCamera) {
                return POLICY_DENY;
            }
        }
        return POLICY_ASK;
    }

    public void setSitePermission(String containerId, String originOrUrl, String permType, String policy) {
        String key = buildScopeKey(containerId, originOrUrl);
        String perm = normalizePermissionType(permType);
        if (key.isEmpty() || perm.isEmpty()) return;
        String normPolicy = normalizePolicy(policy);
        boolean changed = false;
        synchronized (mLock) {
            Map<String, String> map = mSitePolicies.get(key);
            if (POLICY_ASK.equals(normPolicy)) {
                if (map != null && map.remove(perm) != null) {
                    if (map.isEmpty()) {
                        mSitePolicies.remove(key);
                    }
                    changed = true;
                }
            } else {
                if (map == null) {
                    map = new LinkedHashMap<String, String>();
                    mSitePolicies.put(key, map);
                }
                String prev = map.get(perm);
                if (!normPolicy.equals(prev)) {
                    map.put(perm, normPolicy);
                    changed = true;
                }
            }
        }
        if (changed) {
            saveSync();
        }
    }

    public Map<String, String> getSitePermissions(String containerId, String originOrUrl) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (int i = 0; i < ALL_PERMISSIONS.length; i++) {
            String perm = ALL_PERMISSIONS[i];
            out.put(perm, getSitePermission(containerId, originOrUrl, perm));
        }
        return out;
    }

    public boolean clearSitePermissions(String containerId, String originOrUrl) {
        String key = buildScopeKey(containerId, originOrUrl);
        if (key.isEmpty()) return false;
        boolean removed;
        synchronized (mLock) {
            removed = mSitePolicies.remove(key) != null;
        }
        if (removed) {
            saveSync();
        }
        return removed;
    }

    public int deleteRulesForContainer(String containerId) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        String prefix = cid + "|";
        int removed = 0;
        synchronized (mLock) {
            List<String> keys = new ArrayList<String>(mSitePolicies.keySet());
            for (int i = 0; i < keys.size(); i++) {
                String k = keys.get(i);
                if (k.startsWith(prefix)) {
                    mSitePolicies.remove(k);
                    removed++;
                }
            }
        }
        if (removed > 0) {
            saveSync();
        }
        return removed;
    }

    public List<SiteRule> listRulesForContainer(String containerId) {
        String cid = VeilContainerManager.normalizeContainerId(containerId);
        String prefix = cid + "|";
        List<SiteRule> out = new ArrayList<SiteRule>();
        synchronized (mLock) {
            for (Map.Entry<String, Map<String, String>> entry : mSitePolicies.entrySet()) {
                String key = entry.getKey();
                if (key.startsWith(prefix)) {
                    String origin = key.substring(prefix.length());
                    out.add(new SiteRule(cid, origin, entry.getValue()));
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ Global Privacy Switches

    public boolean isBlockThirdPartyCookies() {
        synchronized (mLock) { return mBlockThirdPartyCookies; }
    }

    public void setBlockThirdPartyCookies(boolean block) {
        boolean changed;
        synchronized (mLock) {
            changed = mBlockThirdPartyCookies != block;
            mBlockThirdPartyCookies = block;
        }
        if (changed) saveSync();
    }

    public boolean isAntiTrackingEnabled() {
        synchronized (mLock) { return mAntiTrackingEnabled; }
    }

    public void setAntiTrackingEnabled(boolean enabled) {
        boolean changed;
        synchronized (mLock) {
            changed = mAntiTrackingEnabled != enabled;
            mAntiTrackingEnabled = enabled;
        }
        if (changed) saveSync();
    }

    public boolean isGpcEnabled() {
        synchronized (mLock) { return mGpcEnabled; }
    }

    public void setGpcEnabled(boolean enabled) {
        boolean changed;
        synchronized (mLock) {
            changed = mGpcEnabled != enabled;
            mGpcEnabled = enabled;
        }
        if (changed) saveSync();
    }

    public boolean isBlockAutoplayMedia() {
        synchronized (mLock) { return mBlockAutoplayMedia; }
    }

    public void setBlockAutoplayMedia(boolean block) {
        boolean changed;
        synchronized (mLock) {
            changed = mBlockAutoplayMedia != block;
            mBlockAutoplayMedia = block;
        }
        if (changed) saveSync();
    }

    public boolean isDefaultBlockLocation() {
        synchronized (mLock) { return mDefaultBlockLocation; }
    }

    public void setDefaultBlockLocation(boolean block) {
        boolean changed;
        synchronized (mLock) {
            changed = mDefaultBlockLocation != block;
            mDefaultBlockLocation = block;
        }
        if (changed) saveSync();
    }

    public boolean isDefaultBlockCamera() {
        synchronized (mLock) { return mDefaultBlockCamera; }
    }

    public void setDefaultBlockCamera(boolean block) {
        boolean changed;
        synchronized (mLock) {
            changed = mDefaultBlockCamera != block;
            mDefaultBlockCamera = block;
        }
        if (changed) saveSync();
    }

    public static String normalizeGoogleSignInMode(String mode) {
        if (mode == null) return GOOGLE_SIGNIN_MODE_EDGE;
        String s = mode.trim().toLowerCase(Locale.ROOT);
        if (GOOGLE_SIGNIN_MODE_CLEAN_CHROME.equals(s)) return GOOGLE_SIGNIN_MODE_CLEAN_CHROME;
        if (GOOGLE_SIGNIN_MODE_OFF.equals(s)) return GOOGLE_SIGNIN_MODE_OFF;
        return GOOGLE_SIGNIN_MODE_EDGE;
    }

    public String getGoogleSignInMode() {
        synchronized (mLock) { return mGoogleSignInMode; }
    }

    public void setGoogleSignInMode(String mode) {
        String norm = normalizeGoogleSignInMode(mode);
        boolean compatEnabled = !GOOGLE_SIGNIN_MODE_OFF.equals(norm);
        boolean changed;
        synchronized (mLock) {
            changed = !norm.equals(mGoogleSignInMode) || mGoogleSignInCompatEnabled != compatEnabled;
            mGoogleSignInMode = norm;
            mGoogleSignInCompatEnabled = compatEnabled;
        }
        if (changed) saveSync();
    }

    public boolean isGoogleSignInCompatEnabled() {
        synchronized (mLock) { return !GOOGLE_SIGNIN_MODE_OFF.equals(mGoogleSignInMode); }
    }

    public void setGoogleSignInCompatEnabled(boolean enabled) {
        String target;
        synchronized (mLock) {
            if (!enabled) {
                target = GOOGLE_SIGNIN_MODE_OFF;
            } else {
                target = GOOGLE_SIGNIN_MODE_OFF.equals(mGoogleSignInMode)
                    ? GOOGLE_SIGNIN_MODE_EDGE
                    : mGoogleSignInMode;
            }
        }
        setGoogleSignInMode(target);
    }

    // ------------------------------------------------------------------ Persistence

    private void load() {
        synchronized (mLock) {
            mSitePolicies.clear();
            mAntiTrackingEnabled = true;
            mBlockThirdPartyCookies = false;
            mGpcEnabled = true;
            mBlockAutoplayMedia = false;
            mDefaultBlockLocation = false;
            mDefaultBlockCamera = false;
            mGoogleSignInMode = GOOGLE_SIGNIN_MODE_EDGE;
            mGoogleSignInCompatEnabled = true;

            if (mFile == null || !mFile.exists() || !mFile.isFile()) return;
            try {
                String raw = AcidIo.readFileUtf8(mFile);
                if (raw == null || raw.trim().isEmpty()) return;
                JSONObject root = new JSONObject(raw);
                mAntiTrackingEnabled = root.optBoolean("antiTrackingEnabled", true);
                mBlockThirdPartyCookies = root.optBoolean("blockThirdPartyCookies", false);
                mGpcEnabled = root.optBoolean("gpcEnabled", true);
                mBlockAutoplayMedia = root.optBoolean("blockAutoplayMedia", false);
                mDefaultBlockLocation = root.optBoolean("defaultBlockLocation", false);
                mDefaultBlockCamera = root.optBoolean("defaultBlockCamera", false);
                boolean legacyCompat = root.optBoolean("googleSignInCompatEnabled", true);
                if (root.has("googleSignInMode") && !root.isNull("googleSignInMode")) {
                    mGoogleSignInMode = normalizeGoogleSignInMode(root.optString("googleSignInMode", GOOGLE_SIGNIN_MODE_EDGE));
                } else {
                    mGoogleSignInMode = legacyCompat ? GOOGLE_SIGNIN_MODE_EDGE : GOOGLE_SIGNIN_MODE_OFF;
                }
                mGoogleSignInCompatEnabled = !GOOGLE_SIGNIN_MODE_OFF.equals(mGoogleSignInMode);

                JSONObject sitesObj = root.optJSONObject("sitePermissions");
                if (sitesObj != null) {
                    Iterator<String> names = sitesObj.keys();
                    while (names != null && names.hasNext()) {
                        String rawKey = names.next();
                        if (rawKey == null) continue;
                        int bar = rawKey.indexOf('|');
                        if (bar <= 0) continue;
                        String cid = VeilContainerManager.normalizeContainerId(rawKey.substring(0, bar));
                        String origin = normalizeOrigin(rawKey.substring(bar + 1));
                        if (origin.isEmpty()) continue;
                        String normKey = cid + "|" + origin;

                        JSONObject permObj = sitesObj.optJSONObject(rawKey);
                        if (permObj == null) continue;
                        Map<String, String> perms = new LinkedHashMap<String, String>();
                        for (int p = 0; p < ALL_PERMISSIONS.length; p++) {
                            String permType = ALL_PERMISSIONS[p];
                            if (permObj.has(permType)) {
                                String pol = normalizePolicy(permObj.optString(permType, POLICY_ASK));
                                if (!POLICY_ASK.equals(pol)) {
                                    perms.put(permType, pol);
                                }
                            }
                        }
                        if (!perms.isEmpty()) {
                            mSitePolicies.put(normKey, perms);
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed to load veil_site_privacy.json", t);
            }
        }
    }

    public boolean saveSync() {
        if (mFile == null) return false;
        String payload;
        synchronized (mLock) {
            JSONObject root = new JSONObject();
            try {
                root.put("version", 1);
                root.put("antiTrackingEnabled", mAntiTrackingEnabled);
                root.put("blockThirdPartyCookies", mBlockThirdPartyCookies);
                root.put("gpcEnabled", mGpcEnabled);
                root.put("blockAutoplayMedia", mBlockAutoplayMedia);
                root.put("defaultBlockLocation", mDefaultBlockLocation);
                root.put("defaultBlockCamera", mDefaultBlockCamera);
                root.put("googleSignInMode", mGoogleSignInMode);
                root.put("googleSignInCompatEnabled", !GOOGLE_SIGNIN_MODE_OFF.equals(mGoogleSignInMode));

                JSONObject sitesObj = new JSONObject();
                for (Map.Entry<String, Map<String, String>> entry : mSitePolicies.entrySet()) {
                    Map<String, String> map = entry.getValue();
                    if (map == null || map.isEmpty()) continue;
                    JSONObject permObj = new JSONObject();
                    for (Map.Entry<String, String> p : map.entrySet()) {
                        if (!POLICY_ASK.equals(p.getValue())) {
                            permObj.put(p.getKey(), p.getValue());
                        }
                    }
                    if (permObj.length() > 0) {
                        sitesObj.put(entry.getKey(), permObj);
                    }
                }
                root.put("sitePermissions", sitesObj);
            } catch (Exception ignored) {}
            payload = root.toString();
        }
        synchronized (mWriteLock) {
            try {
                File parent = mFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                File tmp = new File(mFile.getAbsolutePath() + ".tmp");
                AcidIo.writeFileUtf8(tmp, payload);
                if (!tmp.renameTo(mFile)) {
                    AcidIo.writeFileUtf8(mFile, payload);
                    tmp.delete();
                }
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to persist veil_site_privacy.json", t);
                return false;
            }
        }
    }
}
