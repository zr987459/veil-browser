package com.acid.browser;

import android.content.Context;
import android.util.Log;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.regex.Pattern;

/**
 * Manages the embedded agent_bridge.js runtime and the userscript filesystem/injection.
 *
 * <p>Scripts are real userscripts: the {@code ==UserScript==} header is parsed and honoured,
 * so {@code @match} decides which sites a script runs on and {@code @run-at} decides when.
 * Before this the header was decorative — every script ran everywhere, at one fixed moment.
 *
 * <p>Write policy: every write reports success honestly. A failed write returns false and
 * logs, instead of being swallowed and reported as success to the caller.
 */
public class UserscriptManager {

    private static final String TAG = "AcidUserscripts";

    /**
     * Hard ceiling of 20 MB so complex web-app userscripts (like Immersive Translate ~5.6MB)
     * install smoothly, while guarding against Android Dalvik/ART OutOfMemory crashes.
     */
    public static final int MAX_SCRIPT_BYTES = 20 * 1024 * 1024; // 20 MB

    private final Context mContext;
    private final File mWorkspaceDir;
    private final File mUserscriptsDir;
    private final File mStealthMetaFile;
    private final UserscriptStorage mStorage;
    private final UserscriptHttpHandler mHttpHandler;
    private final Map<String, Boolean> mStealthPolicyMap = new java.util.HashMap<String, Boolean>();
    private boolean mStealthMetaLoaded = false;
    private final Map<WebView, String> mWebViewContainerIds =
        java.util.Collections.synchronizedMap(new WeakHashMap<WebView, String>());
    /** One bridge per WebView so HTTP callbacks return to the tab that asked. */
    private final java.util.Map<WebView, UserscriptNativeBridge> mBridges =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<WebView, UserscriptNativeBridge>());
    /**
     * Per-process seed used to derive a distinct bridge token for every script.
     *
     * <p>Previously this WAS the token, shared by every script. Since
     * {@link UserscriptShaper#shape} embeds the token inside the same closure as the script
     * body, any installed script could read {@code _secret} and then impersonate another
     * script by passing that script's id — defeating {@code @grant} isolation entirely
     * (e.g. a script with no grant could borrow another script's {@code GM_xmlhttpRequest}
     * and make credentialed cross-origin requests).
     *
     * <p>Tokens are now derived per script id, so a token is only ever valid for the script
     * it was minted for.
     */
    private final String mSecretSeed = newSecret();
    private UserscriptNativeBridge.Host mHost;
    private final UserscriptDependencyResolver mDepResolver;
    private String mBridgeJs = "";
    private volatile boolean mStealthHideBridge = false;
    private final Map<WebView, Boolean> mPerWebViewStealthHide = new WeakHashMap<WebView, Boolean>();

    /**
     * Parsed scripts, refreshed from disk when the directory changes. Guarded by itself
     * because injection happens on the UI thread while saves may arrive from the agent.
     */
    private final List<UserscriptMeta> mScripts = new ArrayList<UserscriptMeta>();
    private boolean mCacheLoaded = false;

    public UserscriptManager(Context context) {
        mContext = context.getApplicationContext();
        UserscriptShaper.init(mContext);
        mWorkspaceDir = new File(mContext.getFilesDir(), "acid_workspace");
        if (!mWorkspaceDir.exists()) {
            mWorkspaceDir.mkdirs();
        }
        mUserscriptsDir = new File(mWorkspaceDir, "userscripts");
        if (!mUserscriptsDir.exists()) {
            mUserscriptsDir.mkdirs();
        }
        mStealthMetaFile = new File(mUserscriptsDir, "userscripts_meta.json");
        mStorage = new UserscriptStorage(mWorkspaceDir);
        mHttpHandler = new UserscriptHttpHandler();
        mDepResolver = new UserscriptDependencyResolver(mUserscriptsDir);
        loadBridgeAndDefaultUserscripts();
    }

    /** Headless package-private constructor for isolated backup/sync unit tests. */
    UserscriptManager(File workspaceDir) {
        mContext = null;
        mWorkspaceDir = workspaceDir;
        if (mWorkspaceDir != null && !mWorkspaceDir.exists()) {
            mWorkspaceDir.mkdirs();
        }
        mUserscriptsDir = new File(mWorkspaceDir, "userscripts");
        if (!mUserscriptsDir.exists()) {
            mUserscriptsDir.mkdirs();
        }
        mStealthMetaFile = new File(mUserscriptsDir, "userscripts_meta.json");
        mStorage = new UserscriptStorage(mWorkspaceDir);
        mHttpHandler = new UserscriptHttpHandler();
        mDepResolver = new UserscriptDependencyResolver(mUserscriptsDir);
    }

    public void setProxyPortProvider(UserscriptHttpHandler.ProxyPortProvider provider) {
        if (mHttpHandler != null) {
            mHttpHandler.setProxyPortProvider(provider);
        }
    }

    public void setContainerIdForWebView(WebView wv, String containerId) {
        if (wv == null) return;
        String norm = VeilContainerManager.normalizeContainerId(containerId);
        mWebViewContainerIds.put(wv, norm);
        synchronized (mBridges) {
            UserscriptNativeBridge b = mBridges.get(wv);
            if (b != null) b.setContainerId(norm);
        }
    }

    public File getWorkspaceDir() {
        return mWorkspaceDir;
    }

    public File getUserscriptsDir() {
        return mUserscriptsDir;
    }

    public UserscriptStorage getStorage() {
        return mStorage;
    }

    public UserscriptDependencyResolver getDependencyResolver() {
        return mDepResolver;
    }

    /** Hosts that get the {@code window.external.Tampermonkey} facade (same list as Via). */
    private static final String[] SCRIPT_SITES = {
        "greasyfork.org", "userscript.zone", "openuserjs.org", "sleazyfork.org", "scriptcat.org"
    };

    public static boolean isScriptSite(String url) {
        if (url == null || url.isEmpty()) return false;
        String u = url.toLowerCase(java.util.Locale.ROOT);
        int scheme = u.indexOf("://");
        int start = scheme < 0 ? 0 : scheme + 3;
        int slash = u.indexOf('/', start);
        String hostPart = slash < 0 ? u.substring(start) : u.substring(start, slash);
        for (String site : SCRIPT_SITES) {
            if (hostPart.equals(site) || hostPart.endsWith("." + site)) return true;
        }
        return false;
    }

    /**
     * Installs the phase bootstrap (and the Tampermonkey facade on script sites) as early as
     * the WebView allows. Safe to call more than once per navigation; the JS is guarded.
     */
    public boolean hasAnyEnabledScript() {
        for (UserscriptMeta m : loadedScripts()) {
            if (m.enabled) return true;
        }
        return false;
    }

    public boolean hasApplicableEnabledScripts(String url) {
        return hasApplicableEnabledScripts(url, false);
    }

    public boolean hasApplicableEnabledScripts(String url, boolean isStealth) {
        if (url == null || url.isEmpty() || VeilContainerEnv.isSensitiveAuthUrl(url)) return false;
        for (UserscriptMeta m : loadedScripts()) {
            if (!m.enabled) continue;
            if (isStealth && !m.allowInStealth) continue;
            if (m.appliesTo(url)) return true;
        }
        return false;
    }

    public List<UserscriptMeta> getApplicableScripts(String url, boolean isStealth) {
        List<UserscriptMeta> out = new ArrayList<UserscriptMeta>();
        if (url == null || url.isEmpty() || VeilContainerEnv.isSensitiveAuthUrl(url)) return out;
        for (UserscriptMeta m : loadedScripts()) {
            if (!m.enabled) continue;
            if (isStealth && !m.allowInStealth) continue;
            if (m.appliesTo(url)) out.add(m);
        }
        return out;
    }

    /**
     * Pure-testable gatekeeper deciding whether the native GM bridge should be mounted on {@code url}.
     * Always returns {@code false} on Google/sensitive auth URLs.
     * In stealth mode, mounts ONLY when at least 1 enabled &amp; {@code allowInStealth=true} script matches.
     */
    public boolean shouldAttachBridgeForPage(String url, boolean isStealth) {
        if (VeilContainerEnv.isSensitiveAuthUrl(url)) {
            return false;
        }
        if (isStealth) {
            return hasApplicableEnabledScripts(url, true);
        }
        return hasApplicableEnabledScripts(url, false) || isScriptSite(url);
    }

    public boolean shouldAttachBridgeForPage(WebView wv, String url) {
        return shouldAttachBridgeForPage(url, isStealthHideBridge(wv));
    }

    public void setStealthHideBridge(boolean hide) {
        mStealthHideBridge = hide;
    }

    public boolean isStealthHideBridge() {
        return mStealthHideBridge;
    }

    public void setStealthHideBridgeForWebView(WebView wv, boolean hide) {
        if (wv == null) return;
        synchronized (mPerWebViewStealthHide) {
            if (hide) {
                mPerWebViewStealthHide.put(wv, Boolean.TRUE);
            } else {
                mPerWebViewStealthHide.put(wv, Boolean.FALSE);
            }
        }
    }

    public boolean isStealthHideBridge(WebView wv) {
        if (wv != null) {
            synchronized (mPerWebViewStealthHide) {
                Boolean b = mPerWebViewStealthHide.get(wv);
                if (b != null) return b.booleanValue();
            }
        }
        return mStealthHideBridge;
    }

    public void syncBridgeAttachment(WebView wv, String url) {
        if (wv == null) return;
        if (VeilContainerEnv.isSensitiveAuthUrl(url) || !shouldAttachBridgeForPage(wv, url)) {
            detachFromWebView(wv);
            return;
        }
        attachToWebViewInternal(wv);
    }

    public void detachFromWebView(WebView wv) {
        if (wv == null) return;
        try {
            wv.removeJavascriptInterface(UserscriptNativeBridge.JS_INTERFACE_NAME);
        } catch (Exception ignored) {}
        synchronized (mBridges) {
            mBridges.remove(wv);
        }
    }

    public void injectBootstrap(WebView wv, String url) {
        if (wv == null || url == null || url.isEmpty()) return;
        if (url.startsWith("about:") || url.startsWith("data:") || url.startsWith("file://")) return;
        if (VeilContainerEnv.isSensitiveAuthUrl(url)) {
            detachFromWebView(wv);
            return;
        }
        boolean stealth = isStealthHideBridge(wv);
        boolean scriptSite = !stealth && isScriptSite(url);
        boolean applicable = hasApplicableEnabledScripts(url, stealth);

        if (stealth && !applicable) {
            // Strictly remove __acid_gm_host__ when no allowInStealth script applies to this page.
            detachFromWebView(wv);
            return;
        }

        UserscriptNativeBridge existing;
        synchronized (mBridges) {
            existing = mBridges.get(wv);
        }
        if (existing != null) {
            existing.setAllowIsInstalledProbe(scriptSite);
        }
        if (!scriptSite && !applicable) {
            // Do not leak __acid_bootstrapped or native bridge onto ordinary pages when no script applies.
            detachFromWebView(wv);
            return;
        }
        attachToWebViewInternal(wv);
        UserscriptNativeBridge bridge;
        synchronized (mBridges) {
            bridge = mBridges.get(wv);
        }
        if (bridge != null) {
            bridge.setAllowIsInstalledProbe(scriptSite);
        }
        try {
            wv.evaluateJavascript(UserscriptShaper.bootstrap(), null);
            if (scriptSite) {
                wv.evaluateJavascript(UserscriptShaper.tampermonkeyFacade(), null);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to inject bootstrap", e);
        }
    }

    /** Finds an installed, enabled script by {@code @name} + {@code @namespace}. */
    public UserscriptMeta findInstalled(String name, String namespace) {
        if (name == null || name.isEmpty()) return null;
        for (UserscriptMeta m : loadedScripts()) {
            if (!m.enabled) continue;
            if (!m.name.equals(name)) continue;
            if (namespace == null || namespace.isEmpty() || m.namespace.equals(namespace)) return m;
        }
        return null;
    }

    /** Runs every script scheduled for one bootstrap phase (1 start, 2 end, 4 idle). */
    public void injectPhase(WebView wv, String url, int phase) {
        String runAt = phase == 1 ? UserscriptMeta.RUN_AT_START
            : phase == 2 ? UserscriptMeta.RUN_AT_END
            : UserscriptMeta.RUN_AT_IDLE;
        injectRuntimeAndUserscripts(wv, url, runAt);
    }

    /** Browser-side actions (open tab, download, notify) a script may trigger. */
    public void setHost(UserscriptNativeBridge.Host host) {
        mHost = host;
        synchronized (mBridges) {
            for (UserscriptNativeBridge b : mBridges.values()) configureBridge(b);
        }
    }

    private static String newSecret() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    /**
     * Bridge token for one script, derived from the per-process seed.
     *
     * <p>Derivation (rather than a stored field) keeps the token stable across
     * {@link #invalidateCache()} reloads: every script is re-parsed from disk on install,
     * delete, or enable-toggle, and a freshly generated random token would invalidate the
     * tokens already living inside pages that are still open. Deriving from an immutable
     * seed means the token for a given script id never changes until the process restarts.
     *
     * @param scriptId the script's file name, as used by {@code ScriptResolver}
     * @return a 32-hex-char token unique to this script id
     */
    public String secretFor(String scriptId) {
        return deriveScriptSecret(mSecretSeed, scriptId);
    }

    /**
     * Derives one script's bridge token from the process seed. Pure and static so the
     * derivation contract can be tested without an Android {@code Context}.
     *
     * <p>The {@code 0x00} separator prevents ambiguity between seed/id concatenations.
     *
     * @param seed     per-process random seed
     * @param scriptId the script's file name; {@code null} is treated as the empty id
     * @return 32 lowercase hex chars, deterministic for a given seed and id
     */
    public static String deriveScriptSecret(String seed, String scriptId) {
        String id = scriptId != null ? scriptId : "";
        String base = seed != null ? seed : "";
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            md.update(base.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) sb.append(String.format("%02x", digest[i] & 0xff));
            return sb.toString();
        } catch (Exception e) {
            Log.w(TAG, "Failed to derive a bridge token for " + id, e);
            return "";
        }
    }

    private UserscriptNativeBridge.ScriptResolver resolver() {
        return new UserscriptNativeBridge.ScriptResolver() {
            @Override
            public UserscriptMeta findScript(String scriptId) {
                for (UserscriptMeta m : loadedScripts()) {
                    if (m.fileName.equals(scriptId)) return m;
                }
                return null;
            }
        };
    }

    private void configureBridge(UserscriptNativeBridge bridge) {
        bridge.configure(resolver(), mDepResolver, mHost, new UserscriptNativeBridge.ValueChangeSink() {
            @Override
            public void onValueChanged(UserscriptNativeBridge origin, String scriptId, String name,
                                       Object oldValue, Object newValue) {
                broadcastValueChange(origin, scriptId, name, oldValue, newValue);
            }
        });
    }

    private UserscriptMeta findScriptByFileName(String fileName) {
        if (fileName == null || fileName.isEmpty()) return null;
        for (UserscriptMeta m : loadedScripts()) {
            if (fileName.equals(m.fileName)) return m;
        }
        return null;
    }

    /** Tells every tab's listeners about a write; the writing tab sees remote=false. */
    private void broadcastValueChange(final UserscriptNativeBridge origin, final String scriptId,
                                      final String name, final Object oldValue, final Object newValue) {
        final java.util.List<UserscriptNativeBridge> all;
        synchronized (mBridges) {
            all = new ArrayList<UserscriptNativeBridge>(mBridges.values());
        }
        final UserscriptMeta targetMeta = findScriptByFileName(scriptId);
        if (targetMeta == null) return;
        final String oldJs = jsLiteral(oldValue);
        final String newJs = jsLiteral(newValue);
        AcidAsync.postToMain(new Runnable() {
            @Override
            public void run() {
                for (UserscriptNativeBridge b : all) {
                    WebView wv = b.getWebView();
                    if (wv == null) continue;
                    String wvUrl = null;
                    try {
                        wvUrl = wv.getUrl();
                    } catch (Exception ignored) {}
                    if (wvUrl == null || !targetMeta.appliesTo(wvUrl)) {
                        continue;
                    }
                    String js = "try{var f=window.__acid_gm_vc&&window.__acid_gm_vc["
                        + JSONObject.quote(scriptId) + "];if(f)f(" + JSONObject.quote(name) + ","
                        + oldJs + "," + newJs + "," + (b != origin) + ");}catch(e){}";
                    try {
                        wv.evaluateJavascript(js, null);
                    } catch (Exception ignored) {}
                }
            }
        });
    }

    private static String jsLiteral(Object v) {
        if (v == null || v == JSONObject.NULL) return "undefined";
        if (v instanceof String) return JSONObject.quote((String) v);
        return String.valueOf(v);
    }

    public void attachToWebView(WebView wv) {
        if (wv == null) return;
        String url = null;
        try { url = wv.getUrl(); } catch (Exception ignored) {}
        if (VeilContainerEnv.isSensitiveAuthUrl(url)) {
            detachFromWebView(wv);
            return;
        }
        if (isStealthHideBridge(wv)) {
            if (!hasApplicableEnabledScripts(url, true)) {
                detachFromWebView(wv);
                return;
            }
        }
        attachToWebViewInternal(wv);
    }

    private void attachToWebViewInternal(WebView wv) {
        if (wv == null) return;
        try {
            synchronized (mBridges) {
                UserscriptNativeBridge bridge = mBridges.get(wv);
                if (bridge == null) {
                    bridge = new UserscriptNativeBridge(mContext, mStorage, mHttpHandler, null);
                    String cid = mWebViewContainerIds.get(wv);
                    if (cid != null) bridge.setContainerId(cid);
                    bridge.setTokenProvider(new UserscriptNativeBridge.TokenProvider() {
                        @Override
                        public String tokenFor(String scriptId) {
                            return secretFor(scriptId);
                        }
                    });
                    configureBridge(bridge);
                    mBridges.put(wv, bridge);
                    bridge.attachWebView(wv);
                    wv.addJavascriptInterface(bridge, UserscriptNativeBridge.JS_INTERFACE_NAME);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to attach UserscriptNativeBridge to WebView", e);
        }
    }

    private void loadBridgeAndDefaultUserscripts() {
        mBridgeJs = AcidIo.readAssetUtf8OrEmpty(mContext, "agent_bridge.js");
        if (mBridgeJs.isEmpty()) {
            Log.e(TAG, "agent_bridge.js asset is missing or empty; page automation will be unavailable");
        }

        File defaultScript = new File(mUserscriptsDir, "anti_app_hijack.user.js");
        if (!defaultScript.exists()) {
            String src = AcidIo.readAssetUtf8OrEmpty(mContext, "userscripts/anti_app_hijack.user.js");
            if (src.isEmpty()) {
                Log.w(TAG, "Bundled userscript asset missing; skipping default install");
            } else if (!AcidIo.writeFileUtf8Safe(defaultScript, src)) {
                Log.w(TAG, "Could not install default userscript to " + defaultScript.getAbsolutePath());
            }
        } else {
            String existing = AcidIo.readFileUtf8OrEmpty(defaultScript, 64 * 1024);
            if (existing.contains("https://acid.browser/userscripts") && !existing.contains("@grant")) {
                String src = AcidIo.readAssetUtf8OrEmpty(mContext, "userscripts/anti_app_hijack.user.js");
                if (!src.isEmpty()) {
                    AcidIo.writeFileUtf8Safe(defaultScript, src);
                }
            }
        }
    }

    public String getBridgeJs() {
        return mBridgeJs;
    }

    // =========================================================================
    // Script discovery
    // =========================================================================

    /** Drops the parsed cache so the next injection re-reads the directory. */
    public void invalidateCache() {
        synchronized (mScripts) {
            mCacheLoaded = false;
        }
    }

    /**
     * Reloads persistent {@code GM_*} storage and drops the parsed script cache so backup/sync
     * restorations take effect immediately without restarting the browser.
     */
    public void reloadFromDisk() {
        if (mStorage != null) {
            mStorage.load();
        }
        invalidateCache();
    }

    private void ensureStealthMetaLoaded() {
        if (mStealthMetaLoaded) return;
        mStealthMetaLoaded = true;
        mStealthPolicyMap.clear();
        if (mStealthMetaFile != null && mStealthMetaFile.isFile()) {
            String raw = AcidIo.readFileUtf8OrEmpty(mStealthMetaFile, 512 * 1024);
            if (!raw.trim().isEmpty()) {
                try {
                    JSONObject obj = new JSONObject(raw);
                    JSONObject stealthObj = obj.optJSONObject("allowInStealth");
                    if (stealthObj != null) {
                        java.util.Iterator<?> keys = stealthObj.keys();
                        while (keys.hasNext()) {
                            String k = String.valueOf(keys.next());
                            mStealthPolicyMap.put(k, Boolean.valueOf(stealthObj.optBoolean(k, true)));
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed to parse userscripts_meta.json", e);
                }
            }
        }
    }

    private void saveStealthMeta() {
        if (mStealthMetaFile == null) return;
        try {
            JSONObject root = new JSONObject();
            JSONObject stealthObj = new JSONObject();
            for (Map.Entry<String, Boolean> e : mStealthPolicyMap.entrySet()) {
                stealthObj.put(e.getKey(), e.getValue() != null && e.getValue().booleanValue());
            }
            root.put("version", 1);
            root.put("allowInStealth", stealthObj);
            AcidIo.writeFileUtf8Safe(mStealthMetaFile, root.toString());
        } catch (Exception e) {
            Log.w(TAG, "Failed to save userscripts_meta.json", e);
        }
    }

    public static boolean defaultAllowInStealthForFile(String fileName) {
        if ("anti_app_hijack.user.js".equals(fileName)) {
            return false;
        }
        return true;
    }

    private boolean resolveAllowInStealth(UserscriptMeta meta) {
        ensureStealthMetaLoaded();
        Boolean stored = mStealthPolicyMap.get(meta.fileName);
        if (stored != null) return stored.booleanValue();
        if (meta.explicitAllowInStealth != null) return meta.explicitAllowInStealth.booleanValue();
        return defaultAllowInStealthForFile(meta.fileName);
    }

    public boolean setScriptAllowInStealth(String fileName, boolean allow) {
        if (fileName == null || fileName.trim().isEmpty()) return false;
        synchronized (mScripts) {
            ensureStealthMetaLoaded();
            mStealthPolicyMap.put(fileName, Boolean.valueOf(allow));
            saveStealthMeta();
            for (UserscriptMeta m : mScripts) {
                if (fileName.equals(m.fileName)) {
                    m.allowInStealth = allow;
                }
            }
        }
        return true;
    }

    public boolean isScriptAllowedInStealth(String fileName) {
        synchronized (mScripts) {
            ensureStealthMetaLoaded();
            Boolean stored = mStealthPolicyMap.get(fileName);
            if (stored != null) return stored.booleanValue();
            return defaultAllowInStealthForFile(fileName);
        }
    }

    private List<UserscriptMeta> loadedScripts() {
        synchronized (mScripts) {
            if (!mCacheLoaded) {
                ensureStealthMetaLoaded();
                mScripts.clear();
                File[] files = mUserscriptsDir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (!f.isFile() || !f.getName().endsWith(".js")) continue;
                        String code = AcidIo.readFileUtf8OrEmpty(f, MAX_SCRIPT_BYTES);
                        if (code.isEmpty()) continue;
                        UserscriptMeta meta = UserscriptMeta.parse(f.getName(), code);
                        meta.allowInStealth = resolveAllowInStealth(meta);
                        mScripts.add(meta);
                    }
                }
                Collections.sort(mScripts, new Comparator<UserscriptMeta>() {
                    @Override
                    public int compare(UserscriptMeta a, UserscriptMeta b) {
                        return a.fileName.compareTo(b.fileName);
                    }
                });
                mCacheLoaded = true;
            }
            return new ArrayList<UserscriptMeta>(mScripts);
        }
    }

    /** Every parsed script, for the management sheet and the agent. */
    public List<UserscriptMeta> getScripts() {
        return loadedScripts();
    }

    // =========================================================================
    // Injection
    // =========================================================================

    /**
     * Injects the bridge plus every script scheduled for this phase.
     *
     * @param runAt one of the {@link UserscriptMeta#RUN_AT_START} / {@code END} / {@code IDLE}
     *              constants. Scripts declared for other phases are skipped.
     */
    public void injectRuntimeAndUserscripts(WebView wv, String url, String runAt) {
        if (wv == null) return;
        if (VeilContainerEnv.isSensitiveAuthUrl(url)) {
            detachFromWebView(wv);
            return;
        }
        boolean stealth = isStealthHideBridge(wv);
        try {
            for (UserscriptMeta meta : loadedScripts()) {
                if (!meta.enabled) continue;
                if (stealth && !meta.allowInStealth) continue;
                if (!runAt.equals(meta.runAt)) continue;
                if (!meta.appliesTo(url)) continue;
                injectOne(wv, meta);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to inject userscripts at " + runAt, e);
        }
    }

    /**
     * Runs a single script on demand, ignoring its {@code @run-at} phase but still honouring
     * its {@code @match} and stealth container policy. Used by the menu buttons and by the agent's preview action.
     */
    public boolean runScriptNow(WebView wv, UserscriptMeta meta) {
        if (wv == null || meta == null) return false;
        if (isStealthHideBridge(wv) && !meta.allowInStealth) {
            Log.i(TAG, "Script " + meta.fileName + " is disallowed in stealth containers");
            return false;
        }
        String url = null;
        try {
            url = wv.getUrl();
        } catch (Exception e) {
            Log.w(TAG, "Could not read the current URL before running " + meta.fileName, e);
        }
        if (VeilContainerEnv.isSensitiveAuthUrl(url)) {
            detachFromWebView(wv);
            Log.i(TAG, "Refusing to run userscript " + meta.fileName + " on sensitive auth page");
            return false;
        }
        if (!meta.appliesTo(url)) {
            Log.i(TAG, "Script " + meta.fileName + " does not apply to " + url);
            return false;
        }
        injectOne(wv, meta);
        return true;
    }

    /**
     * Wraps the script body in an IIFE with a per-file guard so repeated injections on the
     * same page do not run the body twice.
     *
     * <p>The body is passed through {@code evaluateJavascript} rather than appended as a
     * {@code <script>} element, which keeps working on pages with a strict CSP.
     */
    private void injectOne(final WebView wv, final UserscriptMeta meta) {
        if (wv == null || meta == null || meta.body == null || meta.body.trim().isEmpty()) return;
        if (isStealthHideBridge(wv) && !meta.allowInStealth) return;
        attachToWebViewInternal(wv);

        List<String> cached = mDepResolver.loadRequiresCachedOnly(meta);
        if (cached != null) {
            evaluate(wv, meta, cached);
            return;
        }

        String urlBeforeFetch = null;
        try {
            urlBeforeFetch = wv.getUrl();
        } catch (Exception ignored) {}
        final String originUrl = urlBeforeFetch;

        // Some @require is not on disk yet: fetch off the UI thread, then inject.
        AcidAsync.run(new AcidAsync.Task<List<String>>() {
            @Override
            public List<String> execute() {
                return mDepResolver.loadRequiresForScript(meta);
            }
        }, new AcidAsync.Callback<List<String>>() {
            @Override
            public void onSuccess(List<String> requires) {
                if (!isPageStillValid(wv, meta, originUrl)) return;
                evaluate(wv, meta, requires);
            }

            @Override
            public void onError(Exception error) {
                Log.w(TAG, "Dependency fetch failed for " + meta.fileName, error);
                if (!isPageStillValid(wv, meta, originUrl)) return;
                evaluate(wv, meta, new ArrayList<String>());
            }
        });
    }

    private boolean isPageStillValid(WebView wv, UserscriptMeta meta, String originUrl) {
        if (wv == null) return false;
        String currentUrl = null;
        try {
            currentUrl = wv.getUrl();
        } catch (Exception ignored) {}
        if (currentUrl == null || currentUrl.isEmpty()) return false;
        if (!samePageIgnoringFragment(originUrl, currentUrl)) {
            Log.i(TAG, "Aborted async userscript injection for " + meta.fileName
                + ": page navigated from " + originUrl + " to " + currentUrl);
            return false;
        }
        if (!meta.appliesTo(currentUrl)) {
            Log.i(TAG, "Aborted async userscript injection for " + meta.fileName
                + ": page drifted from " + originUrl + " to " + currentUrl);
            return false;
        }
        return true;
    }

    private static boolean samePageIgnoringFragment(String a, String b) {
        if (a == null || b == null) return false;
        return stripUrlFragment(a).equals(stripUrlFragment(b));
    }

    private static String stripUrlFragment(String url) {
        int hash = url.indexOf('#');
        return hash >= 0 ? url.substring(0, hash) : url;
    }

    private void evaluate(WebView wv, UserscriptMeta meta, List<String> requires) {
        String shapedJs = UserscriptShaper.shape(meta, requires, secretFor(meta.fileName));
        try {
            wv.evaluateJavascript(shapedJs, null);
        } catch (Exception e) {
            Log.w(TAG, "Failed to inject " + meta.fileName, e);
        }
    }

    // =========================================================================
    // GM_registerMenuCommand surface
    // =========================================================================

    /** One command a script registered on the current page. */
    public static final class MenuCommand {
        public final String scriptId;
        public final String scriptName;
        public final String title;

        MenuCommand(String scriptId, String scriptName, String title) {
            this.scriptId = scriptId;
            this.scriptName = scriptName;
            this.title = title;
        }
    }

    public interface MenuCommandsCallback {
        void onCommands(List<MenuCommand> commands);
    }

    /** Asks the page which commands its scripts registered. Callback runs on the UI thread. */
    public void queryMenuCommands(WebView wv, final MenuCommandsCallback cb) {
        if (cb == null) return;
        if (wv == null) {
            cb.onCommands(new ArrayList<MenuCommand>());
            return;
        }
        String js = "(function(){try{var r={},m=window.__acid_gm_menus||{};"
            + "for(var k in m){r[k]=Object.keys(m[k]);}return JSON.stringify(r);}catch(e){return '{}';}})()";
        try {
            wv.evaluateJavascript(js, new android.webkit.ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                    cb.onCommands(parseMenuCommands(value));
                }
            });
        } catch (Exception e) {
            cb.onCommands(new ArrayList<MenuCommand>());
        }
    }

    private List<MenuCommand> parseMenuCommands(String raw) {
        List<MenuCommand> out = new ArrayList<MenuCommand>();
        if (raw == null || raw.isEmpty() || "null".equals(raw)) return out;
        try {
            // evaluateJavascript returns the JSON string itself JSON-encoded.
            String json = raw;
            if (json.startsWith("\"")) {
                json = (String) new org.json.JSONTokener(json).nextValue();
            }
            JSONObject root = new JSONObject(json);
            java.util.Iterator<?> keys = root.keys();
            while (keys.hasNext()) {
                String sid = (String) keys.next();
                org.json.JSONArray names = root.optJSONArray(sid);
                if (names == null) continue;
                String label = sid;
                for (UserscriptMeta m : loadedScripts()) {
                    if (m.fileName.equals(sid)) {
                        label = m.name;
                        if (!m.enabled) label = null;
                        break;
                    }
                }
                if (label == null) continue;
                for (int i = 0; i < names.length(); i++) {
                    out.add(new MenuCommand(sid, label, names.optString(i)));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not parse menu commands: " + raw, e);
        }
        return out;
    }

    /** Invokes a registered command inside the page. */
    public void runMenuCommand(WebView wv, MenuCommand cmd) {
        if (wv == null || cmd == null) return;
        String js = "try{var f=window.__acid_gm_menus[" + JSONObject.quote(cmd.scriptId) + "]["
            + JSONObject.quote(cmd.title) + "];if(typeof f==='function')f();}catch(e){console.error(e);}";
        try {
            wv.evaluateJavascript(js, null);
        } catch (Exception e) {
            Log.w(TAG, "Failed to run menu command " + cmd.title, e);
        }
    }

    // =========================================================================
    // Management
    // =========================================================================

    /**
     * Installs a script after validating it.
     *
     * @return null on success, or a human-readable error explaining why it was rejected.
     */
    public String installUserscript(String fileName, String content) {
        if (content == null || content.trim().isEmpty()) {
            return "脚本内容为空";
        }
        if (content.length() > MAX_SCRIPT_BYTES) {
            return "脚本超过 " + (MAX_SCRIPT_BYTES / (1024 * 1024)) + " MB 上限";
        }

        UserscriptMeta meta = UserscriptMeta.parse(fileName, content);
        if (!meta.hasMetadata) {
            return "缺少 ==UserScript== 元数据块，无法确定生效范围";
        }
        if (meta.matches.isEmpty() && meta.includes.isEmpty()) {
            return "缺少 @match 或 @include，无法确定生效范围";
        }

        String safeName = safeFileName(fileName);
        File f = new File(mUserscriptsDir, safeName);
        if (!AcidIo.writeFileUtf8Safe(f, content)) {
            return "写入文件失败: " + f.getAbsolutePath();
        }
        synchronized (mScripts) {
            ensureStealthMetaLoaded();
            if (!mStealthPolicyMap.containsKey(safeName)) {
                boolean allow = meta.explicitAllowInStealth != null
                    ? meta.explicitAllowInStealth.booleanValue()
                    : defaultAllowInStealthForFile(safeName);
                mStealthPolicyMap.put(safeName, Boolean.valueOf(allow));
                saveStealthMeta();
            }
        }
        mDepResolver.prefetchDependenciesAsync(meta, null);
        invalidateCache();
        Log.i(TAG, "Installed " + safeName + " (" + meta.describeScope() + ")");
        return null;
    }

    /** Outcome of checking one script against its {@code @updateURL}. */
    public static final class UpdateInfo {
        public final UserscriptMeta script;
        public final String remoteVersion;
        public final String remoteContent;
        public final boolean newer;

        UpdateInfo(UserscriptMeta s, String v, String c, boolean n) {
            script = s; remoteVersion = v; remoteContent = c; newer = n;
        }
    }

    /** URL a script should be re-fetched from, or empty when it declares none. */
    public static String updateUrlOf(UserscriptMeta meta) {
        if (meta == null) return "";
        if (!meta.updateUrl.isEmpty()) return meta.updateUrl;
        return meta.downloadUrl;
    }

    /** Numeric-aware version compare: true when {@code remote} is newer than {@code local}. */
    public static boolean isNewerVersion(String remote, String local) {
        if (remote == null || remote.trim().isEmpty()) return false;
        if (local == null || local.trim().isEmpty()) return true;
        String[] a = remote.trim().split("[.\\-+]");
        String[] b = local.trim().split("[.\\-+]");
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = i < a.length ? leadingInt(a[i]) : 0;
            int y = i < b.length ? leadingInt(b[i]) : 0;
            if (x != y) return x > y;
        }
        return false;
    }

    private static int leadingInt(String s) {
        int end = 0;
        while (end < s.length() && Character.isDigit(s.charAt(end))) end++;
        if (end == 0) return 0;
        try {
            return Integer.parseInt(s.substring(0, end));
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Fetches a script's {@code @updateURL} and parses its version. Blocking: call off the UI
     * thread. Returns null when the script declares no update source or the fetch fails.
     */
    public UpdateInfo checkForUpdate(UserscriptMeta meta) {
        String url = updateUrlOf(meta);
        if (url.isEmpty()) return null;
        try {
            String content = AcidHttp.fetchText(url, 8000, 15000, MAX_SCRIPT_BYTES);
            if (content == null || content.trim().isEmpty()) return null;
            UserscriptMeta remote = UserscriptMeta.parse(meta.fileName, content);
            if (!remote.hasMetadata) return null;
            boolean newer = isNewerVersion(remote.version, meta.version);
            return new UpdateInfo(meta, remote.version, content, newer);
        } catch (Exception e) {
            Log.w(TAG, "Update check failed for " + meta.fileName, e);
            return null;
        }
    }

    /** Overwrites a script with new source, keeping the user's enabled state. */
    public String applyUpdate(UserscriptMeta meta, String content) {
        if (meta == null || content == null || content.trim().isEmpty()) return "更新内容为空";
        boolean wasEnabled = meta.enabled;
        UserscriptMeta fresh = UserscriptMeta.parse(meta.fileName, content);
        if (!fresh.hasMetadata) return "更新内容缺少元数据块";
        String finalContent = wasEnabled ? content : setAcidEnabledDirective(content, false);
        return installUserscript(meta.fileName, finalContent);
    }

    private File resolveScriptFile(String name) {
        return resolveScriptFile(mUserscriptsDir, name);
    }

    static File resolveScriptFile(File userscriptsDir, String name) {
        if (userscriptsDir == null || name == null || name.trim().isEmpty()) return null;
        try {
            File dirCanon = userscriptsDir.getCanonicalFile();
            File f = new File(userscriptsDir, name).getCanonicalFile();
            File parent = f.getParentFile();
            if (parent != null && parent.equals(dirCanon)) {
                return f;
            }
        } catch (Exception ignored) {}
        return null;
    }

    public boolean deleteUserscript(String name) {
        File f = resolveScriptFile(name);
        if (f != null && f.exists() && f.isFile()) {
            boolean ok = f.delete();
            if (ok) {
                mStorage.clear(f.getName());
                synchronized (mScripts) {
                    ensureStealthMetaLoaded();
                    if (mStealthPolicyMap.remove(f.getName()) != null) {
                        saveStealthMeta();
                    }
                }
                invalidateCache();
            }
            return ok;
        }
        return false;
    }

    public boolean setScriptEnabled(String fileName, boolean enabled) {
        File f = resolveScriptFile(fileName);
        if (f == null || !f.exists() || !f.isFile()) return false;
        String content = AcidIo.readFileUtf8OrEmpty(f, MAX_SCRIPT_BYTES);
        if (content.isEmpty()) return false;

        String newContent = setAcidEnabledDirective(content, enabled);
        boolean ok = AcidIo.writeFileUtf8Safe(f, newContent);
        if (ok) invalidateCache();
        return ok;
    }

    static String setAcidEnabledDirective(String content, boolean enabled) {
        if (content == null) return "";
        String directive = "// @acid-enabled  " + enabled;
        int metaStart = content.indexOf("==UserScript==");
        int metaEnd = content.indexOf("==/UserScript==");
        if (metaStart >= 0 && metaEnd > metaStart) {
            String before = content.substring(0, metaStart);
            String header = content.substring(metaStart, metaEnd);
            String after = content.substring(metaEnd);
            String pattern = "(?m)^\\s*//+\\s*@acid-enabled\\s+.*$";
            if (Pattern.compile(pattern).matcher(header).find()) {
                header = header.replaceAll(pattern, directive);
                return before + header + after;
            }
            int lineStart = content.lastIndexOf('\n', metaEnd);
            if (lineStart >= metaStart) {
                return content.substring(0, lineStart + 1) + directive + "\n" + content.substring(lineStart + 1);
            }
            return before + header + "\n" + directive + "\n" + after;
        }
        return directive + "\n" + content;
    }

    public static String safeFileName(String name) {
        String base = name != null ? name.trim() : "";
        if (base.isEmpty()) base = "script";
        base = base.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (!base.endsWith(".js")) base += ".user.js";
        return base;
    }
}
