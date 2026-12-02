package com.acid.browser;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.WebStorage;
import android.webkit.WebView;

import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Phase 3A Multi-Container Data Layer &amp; AndroidX WebView {@link ProfileStore} Isolation.
 *
 * <p>Manages isolated browser containers ({@code "default"}, {@code "c1"}, {@code "c2"}, ...),
 * persisting each container's metadata, {@link VeilContainerEnv.Profile} fingerprint identity,
 * and upstream proxy URL to app-private {@code veil_containers.json} (migrating Phase 2's
 * {@code veil_container_env.json} into the {@code "default"} container on first launch).
 *
 * <p>For non-{@code "default"} containers, binds WebViews via
 * {@link WebViewCompat#setProfile(WebView, String)} with profile name {@code "veil_<containerId>"}
 * before {@code loadUrl}, isolating {@code CookieManager}, {@code WebStorage}, {@code IndexedDB},
 * and HTTP cache per container.
 */
public final class VeilContainerManager {

    private static final String TAG = "VeilContainerMgr";

    public static final String DEFAULT_CONTAINER_ID = "default";
    public static final String DEFAULT_CONTAINER_LABEL = "默认容器";
    public static final String DEFAULT_COLOR_HEX = "#64748B";
    public static final String CONTAINERS_FILE = "veil_containers.json";
    public static final String LEGACY_ENV_FILE = "veil_container_env.json";
    public static final String PROFILE_PREFIX = "veil_";

    /** 8 high-contrast rotating container badge colors. */
    public static final String[] COLOR_HEXES = new String[] {
        "#2563EB", // Blue
        "#10B981", // Emerald
        "#F59E0B", // Amber
        "#EF4444", // Red
        "#8B5CF6", // Violet
        "#EC4899", // Pink
        "#06B6D4", // Cyan
        "#84CC16"  // Lime
    };

    public static final int MAX_KNOWN_SITE_HOSTS_PER_CONTAINER = 256;

    public static final class Container {
        public final String id;
        public final String label;
        public final String color;
        public final boolean keep;
        public final long createdAt;
        public final VeilContainerEnv.Profile profile;
        public final String proxyUrl;
        public final Set<String> knownSiteHosts;

        public Container(
            String id,
            String label,
            String color,
            boolean keep,
            long createdAt,
            VeilContainerEnv.Profile profile,
            String proxyUrl
        ) {
            this(id, label, color, keep, createdAt, profile, proxyUrl, null);
        }

        public Container(
            String id,
            String label,
            String color,
            boolean keep,
            long createdAt,
            VeilContainerEnv.Profile profile,
            String proxyUrl,
            Collection<String> knownSiteHosts
        ) {
            String normId = normalizeContainerId(id);
            this.id = normId;
            String defLabel = DEFAULT_CONTAINER_ID.equals(normId) ? DEFAULT_CONTAINER_LABEL : normId;
            this.label = (label == null || label.trim().isEmpty()) ? defLabel : label.trim();
            this.color = normalizeColorHex(color, DEFAULT_CONTAINER_ID.equals(normId) ? DEFAULT_COLOR_HEX : COLOR_HEXES[0]);
            this.keep = DEFAULT_CONTAINER_ID.equals(normId) || keep;
            this.createdAt = createdAt > 0L ? createdAt : System.currentTimeMillis();
            String normProxy = proxyUrl != null
                ? proxyUrl.trim()
                : (profile != null && profile.proxyUrl != null ? profile.proxyUrl.trim() : "");
            this.proxyUrl = normProxy;
            VeilContainerEnv.Profile baseProfile = profile != null ? profile : VeilContainerEnv.createAuto();
            this.profile = VeilContainerEnv.withContainerAndProxy(baseProfile, normId, normProxy);
            this.knownSiteHosts = normalizeKnownSiteHosts(knownSiteHosts);
        }

        private static Set<String> normalizeKnownSiteHosts(Collection<String> hosts) {
            if (hosts == null || hosts.isEmpty()) {
                return Collections.emptySet();
            }
            Set<String> set = new LinkedHashSet<String>();
            for (String h : hosts) {
                if (h == null) continue;
                String s = h.trim().toLowerCase(Locale.ROOT);
                if (!s.isEmpty()) {
                    set.add(s);
                    if (set.size() >= MAX_KNOWN_SITE_HOSTS_PER_CONTAINER) {
                        break;
                    }
                }
            }
            return set.isEmpty() ? Collections.<String>emptySet() : Collections.unmodifiableSet(set);
        }

        public boolean hasKnownSiteHost(String urlOrHost) {
            if (urlOrHost == null || knownSiteHosts.isEmpty()) return false;
            String trimmed = urlOrHost.trim();
            if (trimmed.isEmpty()) return false;
            String reg = VeilCookieManager.extractRegistrableHost(trimmed);
            if (!reg.isEmpty() && knownSiteHosts.contains(reg)) {
                return true;
            }
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (knownSiteHosts.contains(lower)) {
                return true;
            }
            String raw = VeilCookieManager.extractRawHost(trimmed);
            return !raw.isEmpty() && knownSiteHosts.contains(raw);
        }

        public boolean isDefault() {
            return DEFAULT_CONTAINER_ID.equals(id);
        }

        public String profileName() {
            return profileNameForContainer(id);
        }

        public boolean hasProxy() {
            return proxyUrl != null && !proxyUrl.trim().isEmpty()
                && !"direct".equalsIgnoreCase(proxyUrl.trim());
        }

        public String maskedProxyDisplay() {
            if (!hasProxy()) return "";
            if (VeilProxySubscriptionManager.isVeilNodeUri(proxyUrl)) {
                return VeilProxySubscriptionManager.resolveMaskedDisplay(proxyUrl);
            }
            VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(proxyUrl);
            return ep != null ? ep.toMaskedDisplay() : "***";
        }

        public Container withUpdated(String newLabel, VeilContainerEnv.Profile newProfile, String newProxyUrl, boolean newKeep) {
            return new Container(
                id,
                newLabel != null ? newLabel : label,
                color,
                isDefault() || newKeep,
                createdAt,
                newProfile != null ? newProfile : profile,
                newProxyUrl != null ? newProxyUrl : proxyUrl,
                knownSiteHosts
            );
        }

        public Container withKnownSiteHosts(Collection<String> nextHosts) {
            return new Container(
                id,
                label,
                color,
                keep,
                createdAt,
                profile,
                proxyUrl,
                nextHosts
            );
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("label", label);
                o.put("color", color);
                o.put("keep", keep);
                o.put("createdAt", createdAt);
                o.put("proxyUrl", proxyUrl);
                o.put("profile", VeilContainerEnv.toJson(profile));
                if (!knownSiteHosts.isEmpty()) {
                    JSONArray hostsArr = new JSONArray();
                    for (String h : knownSiteHosts) {
                        hostsArr.put(h);
                    }
                    o.put("knownSiteHosts", hostsArr);
                }
            } catch (Exception ignored) {}
            return o;
        }

        public static Container fromJson(JSONObject o) {
            if (o == null) return null;
            String id = normalizeContainerId(o.optString("id", DEFAULT_CONTAINER_ID));
            String label = o.optString("label", "");
            String color = o.optString("color", DEFAULT_CONTAINER_ID.equals(id) ? DEFAULT_COLOR_HEX : COLOR_HEXES[0]);
            boolean keep = o.optBoolean("keep", true);
            long createdAt = o.optLong("createdAt", System.currentTimeMillis());
            String proxyUrl = o.optString("proxyUrl", "");
            JSONObject profObj = o.optJSONObject("profile");
            VeilContainerEnv.Profile profile = profObj != null
                ? VeilContainerEnv.fromJson(profObj)
                : VeilContainerEnv.createAuto();
            if (proxyUrl.isEmpty() && profile.proxyUrl != null && !profile.proxyUrl.isEmpty()) {
                proxyUrl = profile.proxyUrl;
            }
            Set<String> knownHosts = null;
            JSONArray hostsArr = o.optJSONArray("knownSiteHosts");
            if (hostsArr != null && hostsArr.length() > 0) {
                knownHosts = new LinkedHashSet<String>();
                for (int i = 0; i < hostsArr.length(); i++) {
                    String h = hostsArr.optString(i, "");
                    if (h != null && !h.trim().isEmpty()) {
                        knownHosts.add(h.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
            return new Container(id, label, color, keep, createdAt, profile, proxyUrl, knownHosts);
        }
    }

    public interface OnContainersMutatedListener {
        void onContainersMutated();
    }

    private final File mContainersFile;
    private final File mLegacyEnvFile;
    private final Object mLock = new Object();
    private final Object mWriteLock = new Object();
    private final Map<String, Container> mContainers = new LinkedHashMap<String, Container>();
    private final ExecutorService mIoExecutor = Executors.newSingleThreadExecutor();
    private volatile OnContainersMutatedListener mContainersMutatedListener;

    public void setOnContainersMutatedListener(OnContainersMutatedListener listener) {
        mContainersMutatedListener = listener;
    }

    private void notifyContainersMutated() {
        OnContainersMutatedListener l = mContainersMutatedListener;
        if (l != null) {
            try {
                l.onContainersMutated();
            } catch (Throwable ignored) {}
        }
    }
    private int mNextIndex = 1;

    public VeilContainerManager(Context context) {
        this(
            new File(context.getFilesDir(), CONTAINERS_FILE),
            new File(context.getFilesDir(), LEGACY_ENV_FILE)
        );
    }

    /** Pure-Java testable constructor taking explicit storage files. */
    public VeilContainerManager(File containersFile, File legacyEnvFile) {
        mContainersFile = containersFile;
        mLegacyEnvFile = legacyEnvFile;
        loadOrMigrate();
    }

    // ------------------------------------------------------------------ Normalization & Helpers

    public static String normalizeContainerId(String raw) {
        if (raw == null) return DEFAULT_CONTAINER_ID;
        String s = raw.trim();
        if (s.isEmpty() || DEFAULT_CONTAINER_ID.equalsIgnoreCase(s)) {
            return DEFAULT_CONTAINER_ID;
        }
        return s;
    }

    public static String normalizeColorHex(String raw, String fallback) {
        if (raw != null) {
            String s = raw.trim();
            if (s.matches("^#[0-9a-fA-F]{6}$") || s.matches("^#[0-9a-fA-F]{8}$")) {
                return s.toUpperCase(Locale.ROOT);
            }
        }
        return fallback != null ? fallback : COLOR_HEXES[0];
    }

    public static String nextColorHex(int index) {
        int idx = Math.abs(index) % COLOR_HEXES.length;
        return COLOR_HEXES[idx];
    }

    public static String profileNameForContainer(String containerId) {
        String id = normalizeContainerId(containerId);
        if (DEFAULT_CONTAINER_ID.equals(id)) return null;
        String safe = id.replaceAll("[^a-zA-Z0-9._-]", "_");
        return PROFILE_PREFIX + safe;
    }

    public static boolean isMultiProfileSupported() {
        try {
            return WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE);
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ------------------------------------------------------------------ Load & Phase 2 Migration

    private void loadOrMigrate() {
        boolean needsSave = false;
        synchronized (mLock) {
            mContainers.clear();
            mNextIndex = 1;

            if (mContainersFile != null && mContainersFile.exists()) {
                try {
                    String raw = AcidIo.readFileUtf8(mContainersFile);
                    if (raw != null && !raw.trim().isEmpty()) {
                        JSONObject root = new JSONObject(raw);
                        int savedNext = root.optInt("nextIndex", 1);
                        if (savedNext > mNextIndex) mNextIndex = savedNext;
                        JSONArray arr = root.optJSONArray("containers");
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject item = arr.optJSONObject(i);
                                Container c = Container.fromJson(item);
                                if (c != null) {
                                    mContainers.put(c.id, c);
                                    updateNextIndexFromId(c.id);
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to read veil_containers.json; recreating defaults", t);
                }
            } else {
                // Phase 2 -> Phase 3A migration: preserve veil_container_env.json inside "default"
                VeilContainerEnv.Profile migrated = null;
                if (mLegacyEnvFile != null && mLegacyEnvFile.exists()) {
                    try {
                        String rawLegacy = AcidIo.readFileUtf8(mLegacyEnvFile);
                        if (rawLegacy != null && !rawLegacy.trim().isEmpty()) {
                            migrated = VeilContainerEnv.fromJson(new JSONObject(rawLegacy));
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Failed to migrate legacy veil_container_env.json", t);
                    }
                }
                if (migrated == null) {
                    migrated = VeilContainerEnv.createAuto();
                }
                Container def = new Container(
                    DEFAULT_CONTAINER_ID,
                    DEFAULT_CONTAINER_LABEL,
                    DEFAULT_COLOR_HEX,
                    true,
                    System.currentTimeMillis(),
                    migrated,
                    migrated.proxyUrl
                );
                mContainers.put(DEFAULT_CONTAINER_ID, def);
                needsSave = true;
            }

            if (!mContainers.containsKey(DEFAULT_CONTAINER_ID)) {
                VeilContainerEnv.Profile defProf = VeilContainerEnv.createAuto();
                mContainers.put(DEFAULT_CONTAINER_ID, new Container(
                    DEFAULT_CONTAINER_ID,
                    DEFAULT_CONTAINER_LABEL,
                    DEFAULT_COLOR_HEX,
                    true,
                    System.currentTimeMillis(),
                    defProf,
                    ""
                ));
                needsSave = true;
            }
        }
        if (needsSave) {
            saveSync();
        }
    }

    private void updateNextIndexFromId(String id) {
        if (id != null && id.startsWith("c") && id.length() > 1) {
            try {
                int num = Integer.parseInt(id.substring(1));
                if (num >= mNextIndex) {
                    mNextIndex = num + 1;
                }
            } catch (NumberFormatException ignored) {}
        }
    }

    // ------------------------------------------------------------------ Query & Mutation

    public List<Container> listContainers() {
        synchronized (mLock) {
            List<Container> list = new ArrayList<Container>(mContainers.values());
            Collections.sort(list, new Comparator<Container>() {
                @Override
                public int compare(Container a, Container b) {
                    if (a.isDefault() && !b.isDefault()) return -1;
                    if (!a.isDefault() && b.isDefault()) return 1;
                    int na = parseNumericId(a.id);
                    int nb = parseNumericId(b.id);
                    if (na >= 0 && nb >= 0 && na != nb) {
                        return Integer.compare(na, nb);
                    }
                    return Long.compare(a.createdAt, b.createdAt);
                }
            });
            return list;
        }
    }

    private static int parseNumericId(String id) {
        if (id != null && id.startsWith("c") && id.length() > 1) {
            try {
                return Integer.parseInt(id.substring(1));
            } catch (NumberFormatException ignored) {}
        }
        return -1;
    }

    public Container getDefaultContainer() {
        synchronized (mLock) {
            return mContainers.get(DEFAULT_CONTAINER_ID);
        }
    }

    public Container getContainer(String containerId) {
        String id = normalizeContainerId(containerId);
        synchronized (mLock) {
            return mContainers.get(id);
        }
    }

    public Container resolveContainer(String containerId) {
        String id = normalizeContainerId(containerId);
        synchronized (mLock) {
            Container c = mContainers.get(id);
            return c != null ? c : mContainers.get(DEFAULT_CONTAINER_ID);
        }
    }

    public VeilContainerEnv.Profile getProfileOrDefault(String containerId) {
        Container c = resolveContainer(containerId);
        return c != null ? c.profile : VeilContainerEnv.NATIVE;
    }

    public boolean hasContainer(String containerId) {
        String id = normalizeContainerId(containerId);
        synchronized (mLock) {
            return mContainers.containsKey(id);
        }
    }

    public Container createContainer(String label, String presetId, String proxyUrl, boolean keep) {
        VeilContainerEnv.Profile base = VeilContainerEnv.createPreset(
            presetId != null && !presetId.trim().isEmpty() ? presetId : VeilContainerEnv.PRESET_AUTO
        );
        return createContainerWithProfile(label, base, proxyUrl, keep);
    }

    public Container createContainerWithProfile(
        String label,
        VeilContainerEnv.Profile profile,
        String proxyUrl,
        boolean keep
    ) {
        return createContainerWithProfileAndColor(label, null, profile, proxyUrl, keep);
    }

    public Container createContainerWithProfileAndColor(
        String label,
        String preferredColorHex,
        VeilContainerEnv.Profile profile,
        String proxyUrl,
        boolean keep
    ) {
        Container created;
        synchronized (mLock) {
            int seq = mNextIndex++;
            String id = "c" + seq;
            while (mContainers.containsKey(id)) {
                seq = mNextIndex++;
                id = "c" + seq;
            }
            String finalLabel = (label == null || label.trim().isEmpty())
                ? ("容器 " + seq)
                : label.trim();
            String colorHex = (preferredColorHex != null && !preferredColorHex.trim().isEmpty())
                ? normalizeColorHex(preferredColorHex, nextColorHex(seq - 1))
                : nextColorHex(seq - 1);
            VeilContainerEnv.Profile prof = profile != null ? profile : VeilContainerEnv.createAuto();
            String cleanProxy = proxyUrl != null ? proxyUrl.trim() : "";
            created = new Container(
                id,
                finalLabel,
                colorHex,
                keep,
                System.currentTimeMillis(),
                prof,
                cleanProxy
            );
            mContainers.put(id, created);
        }
        saveAsync();
        notifyContainersMutated();
        return created;
    }

    public Container updateContainer(
        String containerId,
        String label,
        VeilContainerEnv.Profile profile,
        String proxyUrl,
        boolean keep
    ) {
        Container updated;
        synchronized (mLock) {
            String id = normalizeContainerId(containerId);
            Container existing = mContainers.get(id);
            if (existing == null) return null;
            updated = existing.withUpdated(label, profile, proxyUrl, keep);
            mContainers.put(id, updated);
        }
        saveAsync();
        notifyContainersMutated();
        return updated;
    }

    public Container setContainerProfile(String containerId, VeilContainerEnv.Profile profile) {
        Container updated;
        synchronized (mLock) {
            String id = normalizeContainerId(containerId);
            Container existing = mContainers.get(id);
            if (existing == null) return null;
            String proxy = profile != null && profile.proxyUrl != null && !profile.proxyUrl.isEmpty()
                ? profile.proxyUrl
                : existing.proxyUrl;
            updated = existing.withUpdated(existing.label, profile, proxy, existing.keep);
            mContainers.put(id, updated);
        }
        saveAsync();
        notifyContainersMutated();
        return updated;
    }

    public Container setContainerProxy(String containerId, String proxyUrl) {
        Container updated;
        synchronized (mLock) {
            String id = normalizeContainerId(containerId);
            Container existing = mContainers.get(id);
            if (existing == null) return null;
            String cleanProxy = proxyUrl == null ? "" : proxyUrl.trim();
            updated = existing.withUpdated(existing.label, existing.profile, cleanProxy, existing.keep);
            mContainers.put(id, updated);
        }
        saveAsync();
        notifyContainersMutated();
        return updated;
    }

    public Container randomizeContainerFingerprint(String containerId) {
        Container updated;
        synchronized (mLock) {
            String id = normalizeContainerId(containerId);
            Container existing = mContainers.get(id);
            if (existing == null) return null;
            VeilContainerEnv.Profile rerolled = VeilContainerEnv.randomize(existing.profile);
            updated = existing.withUpdated(existing.label, rerolled, existing.proxyUrl, existing.keep);
            mContainers.put(id, updated);
        }
        saveAsync();
        return updated;
    }

    public boolean deleteContainer(String containerId) {
        String id = normalizeContainerId(containerId);
        if (DEFAULT_CONTAINER_ID.equals(id)) {
            return false;
        }
        Container removed;
        synchronized (mLock) {
            removed = mContainers.remove(id);
        }
        if (removed == null) {
            return false;
        }
        saveAsync();
        deleteWebViewProfileAsync(id);
        notifyContainersMutated();
        return true;
    }

    /**
     * Deletes containers with {@code keep == false} that are not bound to any currently open tab.
     */
    public int cleanupUnusedNonKeptContainers(Collection<String> activeContainerIds) {
        return cleanupUnusedNonKeptContainersReturningIds(activeContainerIds).size();
    }

    public List<String> cleanupUnusedNonKeptContainersReturningIds(Collection<String> activeContainerIds) {
        Set<String> active = new HashSet<String>();
        if (activeContainerIds != null) {
            for (String s : activeContainerIds) {
                active.add(normalizeContainerId(s));
            }
        }
        List<String> toDelete = new ArrayList<String>();
        synchronized (mLock) {
            for (Container c : mContainers.values()) {
                if (!c.isDefault() && !c.keep && !active.contains(c.id)) {
                    toDelete.add(c.id);
                }
            }
            for (String id : toDelete) {
                mContainers.remove(id);
            }
        }
        if (!toDelete.isEmpty()) {
            saveAsync();
            for (String id : toDelete) {
                deleteWebViewProfileAsync(id);
            }
            notifyContainersMutated();
        }
        return toDelete;
    }

    public boolean recordKnownSiteHost(String containerId, String urlOrHost) {
        if (urlOrHost == null || urlOrHost.trim().isEmpty()) return false;
        String reg = VeilCookieManager.extractRegistrableHost(urlOrHost);
        if (reg.isEmpty()) {
            reg = VeilCookieManager.extractRawHost(urlOrHost);
        }
        if (reg.isEmpty()) {
            String trimmed = urlOrHost.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.contains("://") && !trimmed.contains("/") && trimmed.contains(".")) {
                reg = trimmed;
            }
        }
        if (reg.isEmpty()) return false;

        String id = normalizeContainerId(containerId);
        boolean added = false;
        synchronized (mLock) {
            Container existing = mContainers.get(id);
            if (existing == null || existing.knownSiteHosts.contains(reg)) {
                return false;
            }
            LinkedHashSet<String> nextHosts = new LinkedHashSet<String>(existing.knownSiteHosts);
            if (nextHosts.size() >= MAX_KNOWN_SITE_HOSTS_PER_CONTAINER) {
                String oldest = nextHosts.iterator().next();
                nextHosts.remove(oldest);
            }
            nextHosts.add(reg);
            mContainers.put(id, existing.withKnownSiteHosts(nextHosts));
            added = true;
        }
        if (added) {
            saveAsync();
        }
        return added;
    }

    public boolean clearKnownSiteHosts(String containerId) {
        String id = normalizeContainerId(containerId);
        boolean cleared = false;
        synchronized (mLock) {
            Container existing = mContainers.get(id);
            if (existing != null && !existing.knownSiteHosts.isEmpty()) {
                mContainers.put(id, existing.withKnownSiteHosts(Collections.<String>emptySet()));
                cleared = true;
            }
        }
        if (cleared) {
            saveAsync();
        }
        return cleared;
    }

    public boolean removeKnownSiteHost(String containerId, String urlOrHost) {
        if (urlOrHost == null || urlOrHost.trim().isEmpty()) return false;
        String reg = VeilCookieManager.extractRegistrableHost(urlOrHost);
        String raw = VeilCookieManager.extractRawHost(urlOrHost);
        String trimmed = urlOrHost.trim().toLowerCase(Locale.ROOT);
        String id = normalizeContainerId(containerId);
        boolean removed = false;
        synchronized (mLock) {
            Container existing = mContainers.get(id);
            if (existing == null || existing.knownSiteHosts.isEmpty()) {
                return false;
            }
            LinkedHashSet<String> nextHosts = new LinkedHashSet<String>(existing.knownSiteHosts);
            if (!reg.isEmpty() && nextHosts.remove(reg)) removed = true;
            if (!raw.isEmpty() && nextHosts.remove(raw)) removed = true;
            if (!trimmed.isEmpty() && nextHosts.remove(trimmed)) removed = true;
            if (removed) {
                mContainers.put(id, existing.withKnownSiteHosts(nextHosts));
            }
        }
        if (removed) {
            saveAsync();
        }
        return removed;
    }

    // ------------------------------------------------------------------ WebView ProfileStore Isolation

    /**
     * Applies {@link ProfileStore} isolation to a newly created {@link WebView} before {@code loadUrl}.
     * No-ops for the {@code "default"} container.
     *
     * @return {@code true} if no isolation was needed or isolation succeeded.
     */
    public boolean applyProfileToWebView(WebView webView, String containerId) {
        if (webView == null) return false;
        String id = normalizeContainerId(containerId);
        if (DEFAULT_CONTAINER_ID.equals(id)) {
            return true;
        }
        String profileName = profileNameForContainer(id);
        if (profileName == null) return true;
        if (!isMultiProfileSupported()) {
            Log.w(TAG, "WebViewFeature.MULTI_PROFILE not supported; container " + id + " shares WebView storage");
            return false;
        }
        try {
            ProfileStore store = ProfileStore.getInstance();
            store.getOrCreateProfile(profileName);
            WebViewCompat.setProfile(webView, profileName);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to bind WebView ProfileStore profile " + profileName, t);
            return false;
        }
    }

    /**
     * Resolves the strictly isolated {@link CookieManager} for {@code containerId}.
     *
     * <p>Isolation invariant:
     * <ul>
     *   <li>{@code "default"} or devices without {@code WebViewFeature.MULTI_PROFILE} -> {@link CookieManager#getInstance()}</li>
     *   <li>Non-default container with {@code MULTI_PROFILE} -> {@code ProfileStore.getInstance().getOrCreateProfile("veil_" + id).getCookieManager()}</li>
     * </ul>
     * Never falls back to the default {@link CookieManager} when {@code MULTI_PROFILE} is supported
     * for a non-default container, preventing cross-container cookie leakage.
     */
    public static CookieManager getCookieManagerForContainer(String containerId) {
        String id = normalizeContainerId(containerId);
        if (DEFAULT_CONTAINER_ID.equals(id) || !isMultiProfileSupported()) {
            return CookieManager.getInstance();
        }
        try {
            String profileName = profileNameForContainer(id);
            if (profileName == null) {
                return CookieManager.getInstance();
            }
            Profile profile = ProfileStore.getInstance().getOrCreateProfile(profileName);
            if (profile == null) {
                Log.e(TAG, "ProfileStore returned null profile for isolated container " + id);
                return null;
            }
            CookieManager cm = profile.getCookieManager();
            if (cm == null) {
                Log.e(TAG, "Profile.getCookieManager() returned null for isolated container " + id);
            }
            return cm;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to resolve isolated profile CookieManager for " + id, t);
            return null;
        }
    }

    public CookieManager getCookieManager(String containerId) {
        return getCookieManagerForContainer(containerId);
    }

    public static WebStorage getWebStorageForContainer(String containerId) {
        String id = normalizeContainerId(containerId);
        if (DEFAULT_CONTAINER_ID.equals(id) || !isMultiProfileSupported()) {
            try {
                return WebStorage.getInstance();
            } catch (Throwable t) {
                return null;
            }
        }
        try {
            String profileName = profileNameForContainer(id);
            if (profileName == null) return WebStorage.getInstance();
            Profile profile = ProfileStore.getInstance().getOrCreateProfile(profileName);
            return profile != null ? profile.getWebStorage() : null;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to resolve isolated WebStorage for " + id, t);
            return null;
        }
    }

    public static GeolocationPermissions getGeolocationPermissionsForContainer(String containerId) {
        String id = normalizeContainerId(containerId);
        if (DEFAULT_CONTAINER_ID.equals(id) || !isMultiProfileSupported()) {
            try {
                return GeolocationPermissions.getInstance();
            } catch (Throwable t) {
                return null;
            }
        }
        try {
            String profileName = profileNameForContainer(id);
            if (profileName == null) return GeolocationPermissions.getInstance();
            Profile profile = ProfileStore.getInstance().getOrCreateProfile(profileName);
            return profile != null ? profile.getGeolocationPermissions() : null;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to resolve isolated GeolocationPermissions for " + id, t);
            return null;
        }
    }

    private void deleteWebViewProfileAsync(final String containerId) {
        final String profileName = profileNameForContainer(containerId);
        if (profileName == null || !isMultiProfileSupported()) return;
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    ProfileStore.getInstance().deleteProfile(profileName);
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to delete WebView ProfileStore profile " + profileName, t);
                }
            }
        };
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper != null && Looper.myLooper() != mainLooper) {
                new Handler(mainLooper).post(task);
                return;
            }
        } catch (Throwable ignored) {
            // Host JVM stub environment without Android Looper
            return;
        }
        task.run();
    }

    // ------------------------------------------------------------------ Serialization

    public String serializeJsonString() {
        JSONObject root = new JSONObject();
        try {
            List<Container> list = listContainers();
            int nextIdx;
            synchronized (mLock) {
                nextIdx = mNextIndex;
            }
            root.put("version", 1);
            root.put("nextIndex", nextIdx);
            JSONArray arr = new JSONArray();
            for (Container c : list) {
                arr.put(c.toJson());
            }
            root.put("containers", arr);
        } catch (Exception ignored) {}
        return root.toString();
    }

    public void saveAsync() {
        mIoExecutor.execute(new Runnable() {
            @Override
            public void run() {
                synchronized (mWriteLock) {
                    writePayload(serializeJsonString());
                }
            }
        });
    }

    public boolean saveSync() {
        synchronized (mWriteLock) {
            return writePayload(serializeJsonString());
        }
    }

    private boolean writePayload(String payload) {
        if (mContainersFile == null) return false;
        try {
            File parent = mContainersFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            File tmp = new File(mContainersFile.getAbsolutePath() + ".tmp");
            AcidIo.writeFileUtf8(tmp, payload);
            if (!tmp.renameTo(mContainersFile)) {
                AcidIo.writeFileUtf8(mContainersFile, payload);
                tmp.delete();
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to persist veil_containers.json", t);
            return false;
        }
    }

    public void shutdown() {
        mIoExecutor.shutdown();
    }
}
