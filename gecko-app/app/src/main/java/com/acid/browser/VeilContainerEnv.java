package com.acid.browser;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.util.Log;
import android.webkit.WebSettings;

import androidx.webkit.UserAgentMetadata;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stealth container environment, deterministic device/seed profile, persistence,
 * and UA / Client Hints / X-Requested-With configuration for Veil Browser.
 *
 * <p>Data model is designed to align cleanly with Phase 3 multi-container isolation
 * (including {@code containerId} and reserved {@code proxyUrl}).
 */
public final class VeilContainerEnv {

    private static final String TAG = "VeilContainerEnv";
    private static final String DEFAULT_ENV_FILE_NAME = "veil_container_env.json";
    public static final String FALLBACK_FIREFOX_MAJOR = "161";
    private static final SecureRandom RNG = new SecureRandom();
    private static final Pattern CHROME_VER_RE = Pattern.compile("Chrome/([\\d.]+)");
    private static final Pattern FIREFOX_RV_RE = Pattern.compile("rv:(\\d+)\\.0");
    private static final Pattern PKG_VER_RE = Pattern.compile("(\\d+)(?:\\.\\d+){1,3}");
    private static final Pattern TZ_CHARS_RE = Pattern.compile("^[A-Za-z][A-Za-z0-9_+.-]*(?:/[A-Za-z0-9_+.-]+)*$");

    private static final Map<String, String> VALID_TIMEZONES;
    static {
        Map<String, String> tzMap = new HashMap<String, String>();
        for (String id : TimeZone.getAvailableIDs()) {
            if (id != null && !id.isEmpty()) {
                tzMap.put(id.toLowerCase(Locale.ROOT), id);
            }
        }
        VALID_TIMEZONES = Collections.unmodifiableMap(tzMap);
    }

    public static final String PRESET_NATIVE = "native";
    public static final String PRESET_AUTO = "auto";
    public static final String PRESET_CN_ZH = "cn-zh";
    public static final String PRESET_US_EN = "us-en";
    public static final String PRESET_US_WEST = "us-west";
    public static final String PRESET_UK_EN = "uk-en";
    public static final String PRESET_CA_EN = "ca-en";
    public static final String PRESET_AU_EN = "au-en";
    public static final String PRESET_JP_JA = "jp-ja";
    public static final String PRESET_CUSTOM = "custom";

    public static final String WEBRTC_SANITIZE = "sanitize";
    public static final String WEBRTC_BLOCK = "block";
    public static final String WEBRTC_OFF = "off";

    public static final int MOBILE_VIEWPORT_W = 390;
    public static final int MOBILE_VIEWPORT_H = 844;
    public static final int DESKTOP_VIEWPORT_W = 1280;
    public static final int DESKTOP_VIEWPORT_H = 800;

    /** Realistic mobile & desktop device profiles for deterministic spoofing. */
    public static final class DeviceSpec {
        public final String id;
        public final String model;
        public final String androidVer;
        public final int screenW;
        public final int screenH;
        public final double dpr;
        public final int hardwareConcurrency;
        public final int deviceMemory;
        public final String glVendor;
        public final String glRenderer;
        public final String platform;
        public final String chPlatform;
        public final String chPlatformVer;
        public final String chArch;
        public final int chBitness;
        public final boolean mobile;

        public DeviceSpec(
            String id,
            String model,
            String androidVer,
            int screenW,
            int screenH,
            double dpr,
            int hardwareConcurrency,
            int deviceMemory,
            String glVendor,
            String glRenderer,
            String platform,
            String chPlatform,
            String chPlatformVer,
            String chArch,
            int chBitness,
            boolean mobile
        ) {
            this.id = id;
            this.model = model;
            this.androidVer = androidVer;
            this.screenW = screenW;
            this.screenH = screenH;
            this.dpr = dpr;
            this.hardwareConcurrency = hardwareConcurrency;
            this.deviceMemory = Math.min(8, Math.max(2, deviceMemory));
            this.glVendor = glVendor;
            this.glRenderer = glRenderer;
            this.platform = platform;
            this.chPlatform = chPlatform;
            this.chPlatformVer = chPlatformVer;
            this.chArch = chArch;
            this.chBitness = chBitness;
            this.mobile = mobile;
        }
    }

    /** Immutable stealth container environment profile. */
    public static final class Profile {
        public final String containerId;
        public final String preset;
        public final String timezone;
        public final String locale;
        public final List<String> languages;
        public final String acceptLanguage;
        public final String device;
        public final long seed;
        public final String webrtcMode;
        public final boolean desktop;
        public final String proxyUrl;

        public Profile(
            String preset,
            String timezone,
            String locale,
            List<String> languages,
            String acceptLanguage,
            String device,
            long seed,
            String webrtcMode,
            boolean desktop,
            String proxyUrl
        ) {
            this("default", preset, timezone, locale, languages, acceptLanguage, device, seed, webrtcMode, desktop, proxyUrl);
        }

        public Profile(
            String containerId,
            String preset,
            String timezone,
            String locale,
            List<String> languages,
            String acceptLanguage,
            String device,
            long seed,
            String webrtcMode,
            boolean desktop,
            String proxyUrl
        ) {
            this.containerId = (containerId == null || containerId.trim().isEmpty()) ? "default" : containerId.trim();
            this.preset = normalizePreset(preset);
            this.timezone = timezone == null ? "" : timezone;
            this.locale = locale == null ? "" : locale;
            this.languages = languages == null
                ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<String>(languages));
            String resolvedAl = acceptLanguage == null ? "" : acceptLanguage.trim();
            if (resolvedAl.isEmpty() && !this.languages.isEmpty()) {
                resolvedAl = buildAcceptLanguage(this.languages);
            }
            this.acceptLanguage = resolvedAl;
            this.device = device == null ? "" : device;
            this.seed = PRESET_NATIVE.equals(this.preset) ? 0L : normalizeSeed(seed);
            String normRtc = normalizeWebrtcMode(webrtcMode, PRESET_NATIVE.equals(this.preset));
            this.webrtcMode = normRtc;
            this.desktop = desktop;
            this.proxyUrl = proxyUrl == null ? "" : proxyUrl.trim();
        }

        public boolean isIsolated() {
            return !PRESET_NATIVE.equals(preset);
        }

        public boolean isStealth() {
            return isIsolated();
        }

        public int seed32() {
            return (int) (seed & 0xffffffffL);
        }

        public Profile withWebrtcMode(String nextMode) {
            return new Profile(
                containerId, preset, timezone, locale, languages, acceptLanguage,
                device, seed, nextMode, desktop, proxyUrl
            );
        }

        public Profile withDesktop(boolean nextDesktop) {
            return new Profile(
                containerId, preset, timezone, locale, languages, acceptLanguage,
                device, seed, webrtcMode, nextDesktop, proxyUrl
            );
        }

        public Profile withProxyUrl(String nextProxyUrl) {
            return new Profile(
                containerId, preset, timezone, locale, languages, acceptLanguage,
                device, seed, webrtcMode, desktop, nextProxyUrl
            );
        }

        public Profile withTimezone(String nextTimezone) {
            String tz = nextTimezone == null ? "" : nextTimezone.trim();
            String nextPreset = (PRESET_NATIVE.equals(preset) && !tz.isEmpty()) ? PRESET_CUSTOM : preset;
            long nextSeedVal = PRESET_NATIVE.equals(nextPreset) ? 0L : (seed != 0L ? seed : nextSeed());
            String nextRtc = (PRESET_NATIVE.equals(preset) && PRESET_CUSTOM.equals(nextPreset) && WEBRTC_OFF.equals(webrtcMode))
                ? WEBRTC_SANITIZE : webrtcMode;
            String nextDev = (!PRESET_NATIVE.equals(nextPreset) && (device == null || device.isEmpty()))
                ? deviceForSeed(nextSeedVal).id : device;
            return new Profile(
                containerId, nextPreset, tz, locale, languages, acceptLanguage,
                nextDev, nextSeedVal, nextRtc, desktop, proxyUrl
            );
        }

        public Profile withLocale(String nextLocale, List<String> nextLanguages, String nextAcceptLanguage) {
            String loc = nextLocale == null ? "" : nextLocale.trim();
            List<String> langs = nextLanguages != null
                ? nextLanguages
                : deriveLanguagesForLocale(loc);
            String al = nextAcceptLanguage != null
                ? nextAcceptLanguage.trim()
                : buildAcceptLanguage(langs);
            String nextPreset = (PRESET_NATIVE.equals(preset) && !loc.isEmpty()) ? PRESET_CUSTOM : preset;
            long nextSeedVal = PRESET_NATIVE.equals(nextPreset) ? 0L : (seed != 0L ? seed : nextSeed());
            String nextRtc = (PRESET_NATIVE.equals(preset) && PRESET_CUSTOM.equals(nextPreset) && WEBRTC_OFF.equals(webrtcMode))
                ? WEBRTC_SANITIZE : webrtcMode;
            String nextDev = (!PRESET_NATIVE.equals(nextPreset) && (device == null || device.isEmpty()))
                ? deviceForSeed(nextSeedVal).id : device;
            return new Profile(
                containerId, nextPreset, timezone, loc, langs, al,
                nextDev, nextSeedVal, nextRtc, desktop, proxyUrl
            );
        }

        public Profile withDevice(String nextDevice) {
            String dev = nextDevice == null ? "" : nextDevice.trim();
            String nextPreset = (PRESET_NATIVE.equals(preset) && !dev.isEmpty()) ? PRESET_CUSTOM : preset;
            long nextSeedVal = PRESET_NATIVE.equals(nextPreset) ? 0L : (seed != 0L ? seed : nextSeed());
            String nextRtc = (PRESET_NATIVE.equals(preset) && PRESET_CUSTOM.equals(nextPreset) && WEBRTC_OFF.equals(webrtcMode))
                ? WEBRTC_SANITIZE : webrtcMode;
            return new Profile(
                containerId, nextPreset, timezone, locale, languages, acceptLanguage,
                dev, nextSeedVal, nextRtc, desktop, proxyUrl
            );
        }

        public void applyToWebSettings(WebSettings ws, boolean desktopMode) {
            VeilContainerEnv.applyToWebSettings(null, ws, this, desktopMode, null);
        }
    }

    public static final class PresetDef {
        public final String id;
        public final String shortLabel;
        public final String displayLabel;
        public final String timezone;
        public final String locale;
        public final List<String> languages;
        public final String acceptLanguage;

        PresetDef(
            String id,
            String shortLabel,
            String displayLabel,
            String timezone,
            String locale,
            List<String> languages,
            String acceptLanguage
        ) {
            this.id = id;
            this.shortLabel = shortLabel;
            this.displayLabel = displayLabel;
            this.timezone = timezone;
            this.locale = locale;
            this.languages = Collections.unmodifiableList(languages);
            this.acceptLanguage = acceptLanguage;
        }
    }

    private static final Map<String, PresetDef> PRESETS = new LinkedHashMap<String, PresetDef>();
    static {
        addPreset(new PresetDef(PRESET_NATIVE, "原机直出 (Native)", "原机直出 (Native)", "", "",
            Collections.<String>emptyList(), ""));
        addPreset(new PresetDef(PRESET_AUTO, "自动防指纹 (Auto)", "自动防指纹 (Auto)", "", "",
            Collections.<String>emptyList(), ""));
        addPreset(new PresetDef(PRESET_CN_ZH, "中国 (cn-zh)", "中国 (cn-zh · Asia/Shanghai)", "Asia/Shanghai", "zh-CN",
            Arrays.asList("zh-CN", "zh", "en-US"), "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7"));
        addPreset(new PresetDef(PRESET_US_EN, "美国 (us-en)", "美国 (us-en · America/New_York)", "America/New_York", "en-US",
            Arrays.asList("en-US", "en"), "en-US,en;q=0.9"));
        addPreset(new PresetDef(PRESET_US_WEST, "美西 (us-west)", "美西 (us-west · America/Los_Angeles)", "America/Los_Angeles", "en-US",
            Arrays.asList("en-US", "en"), "en-US,en;q=0.9"));
        addPreset(new PresetDef(PRESET_UK_EN, "英国 (uk-en)", "英国 (uk-en · Europe/London)", "Europe/London", "en-GB",
            Arrays.asList("en-GB", "en-US", "en"), "en-GB,en-US;q=0.9,en;q=0.8"));
        addPreset(new PresetDef(PRESET_JP_JA, "日本 (jp-ja)", "日本 (jp-ja · Asia/Tokyo)", "Asia/Tokyo", "ja-JP",
            Arrays.asList("ja-JP", "ja", "en-US"), "ja-JP,ja;q=0.9,en-US;q=0.8,en;q=0.7"));
        addPreset(new PresetDef(PRESET_CA_EN, "加拿大 (ca-en)", "加拿大 (ca-en · America/Toronto)", "America/Toronto", "en-CA",
            Arrays.asList("en-CA", "en-US", "en"), "en-CA,en-US;q=0.9,en;q=0.8"));
        addPreset(new PresetDef(PRESET_AU_EN, "澳洲 (au-en)", "澳洲 (au-en · Australia/Sydney)", "Australia/Sydney", "en-AU",
            Arrays.asList("en-AU", "en-GB", "en"), "en-AU,en-GB;q=0.9,en;q=0.8"));
    }

    private static void addPreset(PresetDef def) {
        PRESETS.put(def.id, def);
    }

    public static final Profile NATIVE = new Profile(
        "default", PRESET_NATIVE, "", "", Collections.<String>emptyList(), "", "", 0L, WEBRTC_OFF, false, ""
    );

    public static final DeviceSpec[] MOBILE_DEVICES = {
        new DeviceSpec("pixel-8", "Pixel 8", "14", 412, 915, 2.625, 8, 8,
            "ARM", "Mali-G715", "Linux aarch64",
            "Android", "14.0.0", "arm", 64, true),
        new DeviceSpec("pixel-8-pro", "Pixel 8 Pro", "14", 448, 998, 3.0, 8, 8,
            "ARM", "Mali-G715", "Linux aarch64",
            "Android", "14.0.0", "arm", 64, true),
        new DeviceSpec("pixel-7a", "Pixel 7a", "14", 412, 915, 2.625, 8, 8,
            "ARM", "Mali-G710", "Linux aarch64",
            "Android", "14.0.0", "arm", 64, true),
        new DeviceSpec("sm-s921b", "SM-S921B", "14", 360, 780, 3.0, 8, 8,
            "Qualcomm", "Adreno (TM) 750", "Linux aarch64",
            "Android", "14.0.0", "arm", 64, true),
        new DeviceSpec("sm-s918b", "SM-S918B", "14", 384, 824, 3.75, 8, 8,
            "Qualcomm", "Adreno (TM) 740", "Linux aarch64",
            "Android", "14.0.0", "arm", 64, true),
        new DeviceSpec("sm-a546b", "SM-A546B", "14", 384, 854, 2.8125, 8, 6,
            "ARM", "Mali-G68", "Linux aarch64",
            "Android", "14.0.0", "arm", 64, true),
        new DeviceSpec("sm-a356e", "SM-A356E", "14", 384, 854, 2.8125, 8, 6,
            "ARM", "Mali-G68", "Linux aarch64",
            "Android", "14.0.0", "arm", 64, true),
        new DeviceSpec("cph2581", "CPH2581", "14", 360, 804, 3.0, 8, 8,
            "Qualcomm", "Adreno (TM) 750", "Linux aarch64",
            "Android", "14.0.0", "arm", 64, true),
        new DeviceSpec("cph2449", "CPH2449", "13", 360, 804, 3.0, 8, 8,
            "Qualcomm", "Adreno (TM) 740", "Linux aarch64",
            "Android", "13.0.0", "arm", 64, true),
        new DeviceSpec("23127pn0cg", "23127PN0CG", "14", 400, 889, 3.0, 8, 8,
            "Qualcomm", "Adreno (TM) 750", "Linux aarch64",
            "Android", "14.0.0", "arm", 64, true),
        new DeviceSpec("moto-edge-40", "motorola edge 40", "13", 412, 915, 2.625, 8, 8,
            "ARM", "Mali-G77 MC9", "Linux aarch64",
            "Android", "13.0.0", "arm", 64, true),
        new DeviceSpec("moto-g84", "moto g84 5G", "13", 412, 915, 2.625, 8, 8,
            "Qualcomm", "Adreno (TM) 619", "Linux aarch64",
            "Android", "13.0.0", "arm", 64, true)
    };

    public static final DeviceSpec WIN_FIREFOX = new DeviceSpec(
        "win-firefox", "", "", 1920, 1080, 1.0, 8, 8,
        "Google Inc. (NVIDIA)",
        "ANGLE (NVIDIA, NVIDIA GeForce RTX 3060 Direct3D11 vs_5_0 ps_5_0, D3D11)",
        "Win32", "Windows", "15.0.0", "x86", 64, false
    );

    public static final DeviceSpec MAC_FIREFOX = new DeviceSpec(
        "mac-firefox", "", "", 1440, 900, 2.0, 8, 8,
        "Apple",
        "Apple M2",
        "MacIntel", "macOS", "14.5.0", "arm", 64, false
    );

    public static final DeviceSpec WIN_CHROME = WIN_FIREFOX;
    public static final DeviceSpec MAC_CHROME = MAC_FIREFOX;

    private static volatile String sFirefoxMajorVer;
    private static volatile String sChromeFullVer;
    private static volatile String sChromeMajorVer;
    private static volatile String sGreaseBrand;
    private static volatile String sGreaseMajor;
    private static volatile String sGreaseFull;
    private static volatile UserAgentMetadata sDefaultUserAgentMetadata;
    private static volatile boolean sCapturedDefaultMetadata = false;

    private VeilContainerEnv() {}

    // ------------------------------------------------------------------ Normalization & Validation

    public static String normalizePreset(String raw) {
        if (raw == null) return PRESET_NATIVE;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return PRESET_NATIVE;
        if (PRESETS.containsKey(s) || PRESET_CUSTOM.equals(s)) return s;
        return PRESET_AUTO;
    }

    public static String normalizeWebrtcMode(String raw, boolean isNative) {
        if (raw == null || raw.trim().isEmpty()) {
            return isNative ? WEBRTC_OFF : WEBRTC_SANITIZE;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (WEBRTC_SANITIZE.equals(s)) return WEBRTC_SANITIZE;
        if (WEBRTC_BLOCK.equals(s) || "disabled".equals(s)) return WEBRTC_BLOCK;
        if (WEBRTC_OFF.equals(s) || "native".equals(s)) return WEBRTC_OFF;
        return isNative ? WEBRTC_OFF : WEBRTC_SANITIZE;
    }

    /** Validates and normalizes IANA timezone ID; empty string is valid, invalid returns null. */
    public static String normalizeTimezone(String raw) {
        if (raw == null) return "";
        String tz = raw.trim();
        if (tz.isEmpty()) return "";
        if (!TZ_CHARS_RE.matcher(tz).matches() || tz.contains("..")) return null;
        return VALID_TIMEZONES.get(tz.toLowerCase(Locale.ROOT));
    }

    public static long normalizeSeed(long rawSeed) {
        long s = rawSeed & 0x7fffffffL;
        return s == 0L ? 1337L : s;
    }

    public static long nextSeed() {
        long s = RNG.nextInt() & 0x7fffffffL;
        return s == 0L ? 1337L : s;
    }

    public static List<PresetDef> allPresets() {
        return new ArrayList<PresetDef>(PRESETS.values());
    }

    public static PresetDef getPresetDef(String presetId) {
        return PRESETS.get(normalizePreset(presetId));
    }

    public static String presetDisplayLabel(String presetId) {
        PresetDef d = PRESETS.get(presetId);
        return d != null ? d.displayLabel : "自定义环境 (Custom)";
    }

    // ------------------------------------------------------------------ Deterministic Derivation

    /** Deterministically selects a mobile device profile from the 32-bit seed. */
    public static DeviceSpec deviceForSeed(long seed) {
        int h = (int) (normalizeSeed(seed) ^ (normalizeSeed(seed) >>> 16));
        h = h * 0x45d9f3b;
        h = h ^ (h >>> 16);
        int idx = Math.abs(h) % MOBILE_DEVICES.length;
        return MOBILE_DEVICES[idx];
    }

    public static DeviceSpec findDevice(String idOrModel) {
        if (idOrModel == null || idOrModel.trim().isEmpty()) return null;
        String q = idOrModel.trim();
        if (WIN_FIREFOX.id.equalsIgnoreCase(q) || "win-chrome".equalsIgnoreCase(q)) return WIN_FIREFOX;
        if (MAC_FIREFOX.id.equalsIgnoreCase(q) || "mac-chrome".equalsIgnoreCase(q)) return MAC_FIREFOX;
        for (DeviceSpec d : MOBILE_DEVICES) {
            if (d.id.equalsIgnoreCase(q) || d.model.equalsIgnoreCase(q)) {
                return d;
            }
        }
        return null;
    }

    public static DeviceSpec resolveEffectiveDevice(Profile p, boolean effectiveDesktop) {
        if (p == null || !p.isIsolated()) return null;
        if (effectiveDesktop || p.desktop) {
            if (MAC_FIREFOX.id.equalsIgnoreCase(p.device) || "mac-chrome".equalsIgnoreCase(p.device)) return MAC_FIREFOX;
            if (WIN_FIREFOX.id.equalsIgnoreCase(p.device) || "win-chrome".equalsIgnoreCase(p.device)) return WIN_FIREFOX;
            return ((p.seed & 1L) == 0L) ? WIN_FIREFOX : MAC_FIREFOX;
        }
        DeviceSpec d = findDevice(p.device);
        if (d != null && d.mobile) return d;
        return deviceForSeed(p.seed);
    }

    public static Profile createAuto() {
        return createPreset(PRESET_AUTO, nextSeed());
    }

    public static Profile createAuto(long seed) {
        return createPreset(PRESET_AUTO, seed);
    }

    public static Profile createPreset(String presetId) {
        return createPreset(presetId, nextSeed());
    }

    /** Creates a 100% deterministic profile for the given preset and seed. */
    public static Profile createPreset(String presetId, long seed) {
        String id = presetId == null ? PRESET_AUTO : presetId.trim().toLowerCase(Locale.ROOT);
        if (PRESET_NATIVE.equals(id)) {
            return NATIVE;
        }
        PresetDef def = PRESETS.get(id);
        if (def == null) {
            throw new IllegalArgumentException("Unknown preset: " + presetId);
        }
        long normSeed = normalizeSeed(seed);
        DeviceSpec dev = deviceForSeed(normSeed);
        return new Profile(
            "default",
            def.id,
            def.timezone,
            def.locale,
            def.languages,
            def.acceptLanguage,
            dev.id,
            normSeed,
            WEBRTC_SANITIZE,
            false,
            ""
        );
    }

    /** Switches preset while preserving existing seed/device/webrtcMode/desktop/proxyUrl when already isolated. */
    public static Profile switchPreset(Profile base, String targetPresetId) {
        String id = targetPresetId == null ? PRESET_AUTO : targetPresetId.trim().toLowerCase(Locale.ROOT);
        if (PRESET_NATIVE.equals(id)) {
            String proxy = base != null ? base.proxyUrl : "";
            boolean desktop = base != null && base.desktop;
            if (proxy.isEmpty() && !desktop) return NATIVE;
            return new Profile(
                base != null ? base.containerId : "default",
                PRESET_NATIVE, "", "", Collections.<String>emptyList(), "", "", 0L,
                WEBRTC_OFF, desktop, proxy
            );
        }
        PresetDef def = PRESETS.get(id);
        if (def == null) {
            throw new IllegalArgumentException("Unknown preset: " + targetPresetId);
        }
        long seed = (base != null && base.seed != 0L) ? base.seed : nextSeed();
        String dev = (base != null && !base.device.isEmpty() && findDevice(base.device) != null)
            ? base.device
            : deviceForSeed(seed).id;
        String webrtc = (base != null && base.isIsolated())
            ? normalizeWebrtcMode(base.webrtcMode, false)
            : WEBRTC_SANITIZE;
        boolean desktop = base != null && base.desktop;
        String proxy = base != null ? base.proxyUrl : "";
        String cid = base != null ? base.containerId : "default";
        return new Profile(
            cid, def.id, def.timezone, def.locale, def.languages, def.acceptLanguage,
            dev, seed, webrtc, desktop, proxy
        );
    }

    /** Rerolls a fresh seed and distinct mobile device while keeping region & policy. */
    public static Profile randomize(Profile base) {
        Profile b = (base == null || !base.isIsolated()) ? createAuto() : base;
        long newSeed = nextSeed();
        if (newSeed == b.seed) {
            newSeed = normalizeSeed(b.seed + 7919L);
        }
        DeviceSpec prevDev = findDevice(b.device);
        DeviceSpec nextDev = deviceForSeed(newSeed);
        if (MOBILE_DEVICES.length > 1 && prevDev != null && prevDev.id.equals(nextDev.id)) {
            int idx = 0;
            for (int i = 0; i < MOBILE_DEVICES.length; i++) {
                if (MOBILE_DEVICES[i].id.equals(prevDev.id)) {
                    idx = (i + 1 + (int) (newSeed % (MOBILE_DEVICES.length - 1))) % MOBILE_DEVICES.length;
                    break;
                }
            }
            nextDev = MOBILE_DEVICES[idx];
        }
        String webrtc = normalizeWebrtcMode(b.webrtcMode, false);
        return new Profile(
            b.containerId, b.preset, b.timezone, b.locale, b.languages, b.acceptLanguage,
            nextDev.id, newSeed, webrtc, b.desktop, b.proxyUrl
        );
    }

    /** Returns a copy of {@code base} bound to {@code containerId} and {@code proxyUrl}. */
    public static Profile withContainerAndProxy(Profile base, String containerId, String proxyUrl) {
        Profile b = base != null ? base : createAuto();
        String cid = (containerId == null || containerId.trim().isEmpty()) ? "default" : containerId.trim();
        String proxy = proxyUrl == null ? "" : proxyUrl.trim();
        if (cid.equals(b.containerId) && proxy.equals(b.proxyUrl)) {
            return b;
        }
        return new Profile(
            cid, b.preset, b.timezone, b.locale, b.languages, b.acceptLanguage,
            b.device, b.seed, b.webrtcMode, b.desktop, proxy
        );
    }

    public static List<String> deriveLanguagesForLocale(String locale) {
        if (locale == null || locale.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String norm = locale.trim().replace('_', '-');
        for (PresetDef def : PRESETS.values()) {
            if (def.locale != null && !def.locale.isEmpty() && def.locale.equalsIgnoreCase(norm)) {
                return def.languages;
            }
        }
        List<String> out = new ArrayList<String>();
        out.add(norm);
        int dash = norm.indexOf('-');
        String base = dash > 0 ? norm.substring(0, dash).toLowerCase(Locale.ROOT) : norm.toLowerCase(Locale.ROOT);
        if (!base.isEmpty() && !base.equalsIgnoreCase(norm)) {
            out.add(base);
        }
        if (!"en".equalsIgnoreCase(base)) {
            out.add("en-US");
        }
        return Collections.unmodifiableList(out);
    }

    private static String buildAcceptLanguage(List<String> langs) {
        if (langs == null || langs.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < langs.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(langs.get(i));
            if (i > 0) {
                double q = Math.max(0.5, 1.0 - i * 0.1);
                sb.append(String.format(Locale.US, ";q=%.1f", q));
            }
        }
        return sb.toString();
    }

    private static List<String> parseLanguages(Object raw) {
        List<String> out = new ArrayList<String>();
        if (raw instanceof JSONArray) {
            JSONArray a = (JSONArray) raw;
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i, "").trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        } else if (raw instanceof String) {
            for (String s : ((String) raw).split("[,\\s]+")) {
                String t = s.trim();
                if (!t.isEmpty() && !out.contains(t)) out.add(t);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ JSON & Persistence

    public static JSONObject toJson(Profile p) {
        Profile prof = p == null ? NATIVE : p;
        JSONObject o = new JSONObject();
        try {
            o.put("containerId", prof.containerId);
            o.put("preset", prof.preset);
            o.put("timezone", prof.timezone);
            o.put("locale", prof.locale);
            JSONArray langArr = new JSONArray();
            for (String lang : prof.languages) {
                langArr.put(lang);
            }
            o.put("languages", langArr);
            o.put("acceptLanguage", prof.acceptLanguage);
            o.put("device", prof.device);
            o.put("seed", prof.seed);
            o.put("webrtcMode", prof.webrtcMode);
            o.put("desktop", prof.desktop);
            o.put("proxyUrl", prof.proxyUrl);
        } catch (Exception ignored) {}
        return o;
    }

    public static Profile fromJson(JSONObject o) {
        if (o == null) return NATIVE;
        String containerId = o.optString("containerId", "default");
        String rawPreset = o.optString("preset", PRESET_NATIVE);
        String preset = normalizePreset(rawPreset);
        boolean desktop = o.optBoolean("desktop", false);
        String proxyUrl = o.optString("proxyUrl", "");

        if (PRESET_NATIVE.equals(preset)) {
            if (!desktop && (proxyUrl == null || proxyUrl.trim().isEmpty())) {
                return NATIVE;
            }
            return new Profile(
                containerId, PRESET_NATIVE, "", "", Collections.<String>emptyList(), "", "", 0L,
                WEBRTC_OFF, desktop, proxyUrl
            );
        }

        PresetDef def = PRESETS.get(preset);
        long seed = normalizeSeed(o.optLong("seed", 0L));

        String tz;
        if (o.has("timezone") && !o.isNull("timezone")) {
            String normTz = normalizeTimezone(o.optString("timezone", ""));
            tz = normTz != null ? normTz : (def != null ? def.timezone : "");
        } else {
            tz = def != null ? def.timezone : "";
        }

        String loc = o.has("locale") && !o.isNull("locale")
            ? o.optString("locale", "").trim()
            : (def != null ? def.locale : "");

        List<String> langs;
        if (o.has("languages") && !o.isNull("languages")) {
            langs = parseLanguages(o.opt("languages"));
        } else {
            langs = def != null ? def.languages : Collections.<String>emptyList();
        }

        String al;
        if (o.has("acceptLanguage") && !o.isNull("acceptLanguage")) {
            al = o.optString("acceptLanguage", "").trim();
        } else if (def != null && !def.acceptLanguage.isEmpty() && langs.equals(def.languages)) {
            al = def.acceptLanguage;
        } else {
            al = buildAcceptLanguage(langs);
        }

        String dev = o.optString("device", "").trim();
        if (dev.isEmpty() || findDevice(dev) == null) {
            dev = deviceForSeed(seed).id;
        }

        String rawRtc = o.has("webrtcMode")
            ? o.optString("webrtcMode", WEBRTC_SANITIZE)
            : o.optString("webrtc", WEBRTC_SANITIZE);
        String webrtcMode = normalizeWebrtcMode(rawRtc, false);

        return new Profile(containerId, preset, tz, loc, langs, al, dev, seed, webrtcMode, desktop, proxyUrl);
    }

    public static File getDefaultEnvFile(Context ctx) {
        if (ctx == null) return null;
        return new File(ctx.getFilesDir(), DEFAULT_ENV_FILE_NAME);
    }

    public static boolean saveProfile(File file, Profile p) {
        if (file == null) return false;
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File tmp = new File(parent, file.getName() + ".tmp");
        try {
            byte[] bytes = toJson(p).toString(2).getBytes(StandardCharsets.UTF_8);
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(bytes);
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Throwable ignored) {}
            } finally {
                fos.close();
            }
            if (file.exists() && !tmp.renameTo(file)) {
                FileOutputStream direct = new FileOutputStream(file);
                try {
                    direct.write(bytes);
                    direct.flush();
                } finally {
                    direct.close();
                }
                tmp.delete();
            } else if (!file.exists()) {
                tmp.renameTo(file);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to save profile to " + file, t);
            if (tmp.exists()) tmp.delete();
            return false;
        }
    }

    public static Profile loadProfile(File file) {
        if (file == null || !file.exists() || !file.isFile()) return null;
        try {
            FileInputStream fis = new FileInputStream(file);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try {
                byte[] buf = new byte[4096];
                int n;
                while ((n = fis.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 512 * 1024) {
                        return null;
                    }
                }
            } finally {
                fis.close();
            }
            String text = new String(bos.toByteArray(), StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) return null;
            return fromJson(new JSONObject(text));
        } catch (Throwable t) {
            Log.w(TAG, "Failed to load profile from " + file, t);
            return null;
        }
    }

    /**
     * Loads the persisted default stealth profile from app private storage.
     * On first launch, creates an {@code auto} stealth profile with a deterministic seed
     * and persists it immediately so fingerprints stay stable across app restarts.
     */
    public static synchronized Profile loadDefaultProfile(Context ctx) {
        File file = getDefaultEnvFile(ctx);
        Profile loaded = loadProfile(file);
        if (loaded != null) {
            return loaded;
        }
        Profile initial = createAuto();
        if (file != null) {
            saveProfile(file, initial);
        }
        return initial;
    }

    public static synchronized boolean saveDefaultProfile(Context ctx, Profile p) {
        File file = getDefaultEnvFile(ctx);
        return saveProfile(file, p);
    }

    // ------------------------------------------------------------------ Headers & Summary

    public static Map<String, String> extraHeaders(Profile p) {
        return extraHeaders(p, false);
    }

    public static Map<String, String> extraHeaders(Profile p, boolean gpcEnabled) {
        Map<String, String> out = null;
        if (p != null && p.isIsolated() && p.acceptLanguage != null && !p.acceptLanguage.isEmpty()) {
            out = new LinkedHashMap<String, String>();
            out.put("Accept-Language", p.acceptLanguage);
        }
        if (gpcEnabled) {
            if (out == null) {
                out = new LinkedHashMap<String, String>();
            }
            out.put("Sec-GPC", "1");
        }
        return out;
    }

    public static String summary(Profile p) {
        if (p == null || !p.isIsolated()) {
            return "原机直出 (Native)";
        }
        DeviceSpec dev = resolveEffectiveDevice(p, p.desktop);
        String devName = dev == null
            ? "Firefox"
            : (!dev.mobile ? (MAC_FIREFOX.id.equals(dev.id) ? "macOS" : "Windows") : dev.model);
        String tz = p.timezone.isEmpty() ? "跟随系统" : p.timezone;
        return presetDisplayLabel(p.preset) + " · " + devName + " · " + tz;
    }

    // ------------------------------------------------------------------ Firefox Version & Gecko Env

    public static String resolveFirefoxMajorFromUa(String ua) {
        if (ua != null && !ua.isEmpty()) {
            Matcher m = FIREFOX_RV_RE.matcher(ua);
            if (m.find()) {
                return m.group(1);
            }
        }
        return FALLBACK_FIREFOX_MAJOR;
    }

    public static String resolveFirefoxMajor(Context ctx) {
        String cached = sFirefoxMajorVer;
        if (cached != null) return cached;

        String major = null;
        if (ctx != null) {
            try {
                String defUa = WebSettings.getDefaultUserAgent(ctx);
                if (defUa != null) {
                    Matcher m = FIREFOX_RV_RE.matcher(defUa);
                    if (m.find()) {
                        major = m.group(1);
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (major == null || major.isEmpty()) {
            major = FALLBACK_FIREFOX_MAJOR;
        } else if (ctx != null) {
            sFirefoxMajorVer = major;
        }
        return major;
    }

    public static String buildGeckoSessionUaOverride(Context ctx, Profile profile, boolean desktop) {
        boolean effectiveDesktop = desktop || (profile != null && profile.desktop);
        if ((profile == null || !profile.isIsolated()) && !effectiveDesktop) {
            return null;
        }
        return buildEffectiveUa(ctx, profile, effectiveDesktop, null);
    }

    public static JSONObject toGeckoEnvJson(Context ctx, Profile profile, boolean gpcEnabled) {
        Profile p = profile != null ? profile : NATIVE;
        boolean isolated = p.isIsolated();
        JSONObject out = new JSONObject();
        try {
            out.put("isolated", isolated);
            out.put("preset", p.preset);
            long normSeed = isolated ? normalizeSeed(p.seed) : 0L;
            long canvasSeed = 0L;
            long audioSeed = 0L;
            if (isolated) {
                canvasSeed = ((normSeed * 0x45d9f3bL) ^ 0x9e3779b9L) & 0xffffffffL;
                if (canvasSeed == 0L) canvasSeed = 1337L;
                audioSeed = ((normSeed * 0x27d4eb2dL) ^ 0x85ebca6bL) & 0xffffffffL;
                if (audioSeed == 0L) audioSeed = 7331L;
            }
            out.put("seed", normSeed);
            out.put("canvasSeed", canvasSeed);
            out.put("audioSeed", audioSeed);
            String tzId = p.timezone != null ? p.timezone.trim() : "";
            out.put("timezone", tzId);
            if (!tzId.isEmpty()) {
                TimeZone tz = TimeZone.getTimeZone(tzId);
                int tzOffsetMin = -(tz.getOffset(System.currentTimeMillis()) / 60000);
                out.put("timezoneOffsetMin", tzOffsetMin);
            }
            out.put("locale", p.locale != null ? p.locale : "");
            JSONArray langs = new JSONArray();
            String primaryLang = "";
            if (p.languages != null) {
                for (String lang : p.languages) {
                    if (lang != null && !lang.isEmpty()) {
                        if (primaryLang.isEmpty()) primaryLang = lang;
                        langs.put(lang);
                    }
                }
            }
            out.put("languages", langs);
            out.put("language", primaryLang);
            out.put("acceptLanguage", p.acceptLanguage != null ? p.acceptLanguage : "");
            String rtc = p.webrtcMode != null && !p.webrtcMode.isEmpty()
                ? p.webrtcMode
                : (isolated ? WEBRTC_SANITIZE : WEBRTC_OFF);
            out.put("webrtc", rtc);
            out.put("webrtcMode", rtc);
            out.put("gpc", gpcEnabled);
            out.put("desktop", p.desktop);

            if (isolated) {
                DeviceSpec found = findDevice(p.device);
                DeviceSpec mob = (found != null && found.mobile) ? found : deviceForSeed(p.seed);
                JSONObject mobSpec = new JSONObject();
                mobSpec.put("screenW", mob.screenW);
                mobSpec.put("screenH", mob.screenH);
                mobSpec.put("availW", mob.screenW);
                mobSpec.put("availH", mob.screenH);
                mobSpec.put("dpr", mob.dpr);
                mobSpec.put("colorDepth", 24);
                mobSpec.put("hardwareConcurrency", mob.hardwareConcurrency);
                mobSpec.put("glVendor", mob.glVendor);
                mobSpec.put("glRenderer", mob.glRenderer);
                mobSpec.put("platform", "Linux aarch64");
                mobSpec.put("oscpu", "Linux aarch64");
                mobSpec.put("appVersion", "5.0 (Android 10)");
                mobSpec.put("maxTouchPoints", 5);
                mobSpec.put("ua", buildEffectiveUa(ctx, p, false, null));
                out.put("mobileSpec", mobSpec);

                DeviceSpec desk;
                if (MAC_FIREFOX.id.equalsIgnoreCase(p.device) || "mac-chrome".equalsIgnoreCase(p.device)) {
                    desk = MAC_FIREFOX;
                } else if (WIN_FIREFOX.id.equalsIgnoreCase(p.device) || "win-chrome".equalsIgnoreCase(p.device)) {
                    desk = WIN_FIREFOX;
                } else {
                    desk = ((p.seed & 1L) == 0L) ? WIN_FIREFOX : MAC_FIREFOX;
                }
                boolean isMac = MAC_FIREFOX.id.equals(desk.id);
                JSONObject deskSpec = new JSONObject();
                deskSpec.put("screenW", desk.screenW);
                deskSpec.put("screenH", desk.screenH);
                deskSpec.put("availW", desk.screenW);
                deskSpec.put("availH", desk.screenH - (isMac ? 25 : 40));
                deskSpec.put("dpr", desk.dpr);
                deskSpec.put("colorDepth", 24);
                deskSpec.put("hardwareConcurrency", desk.hardwareConcurrency);
                deskSpec.put("glVendor", desk.glVendor);
                deskSpec.put("glRenderer", desk.glRenderer);
                deskSpec.put("platform", isMac ? "MacIntel" : "Win32");
                deskSpec.put("oscpu", isMac ? "Intel Mac OS X 10.15" : "Windows NT 10.0; Win64; x64");
                deskSpec.put("appVersion", isMac ? "5.0 (Macintosh)" : "5.0 (Windows)");
                deskSpec.put("maxTouchPoints", 0);
                deskSpec.put("ua", buildEffectiveUa(ctx, p, true, null));
                out.put("desktopSpec", deskSpec);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    // ------------------------------------------------------------------ Chromium Version & GREASE Brand

    public static String[] resolveChromeVersion(Context ctx) {
        String f = sChromeFullVer;
        String m = sChromeMajorVer;
        if (f != null && m != null) return new String[]{f, m};

        String full = null;
        if (ctx != null) {
            try {
                PackageInfo pkg = WebViewCompat.getCurrentWebViewPackage(ctx);
                if (pkg != null && pkg.versionName != null) {
                    Matcher pm = PKG_VER_RE.matcher(pkg.versionName.trim());
                    if (pm.find()) {
                        full = pm.group(0);
                    }
                }
            } catch (Throwable ignored) {}
            if (full == null) {
                try {
                    String defUa = WebSettings.getDefaultUserAgent(ctx);
                    if (defUa != null) {
                        Matcher um = CHROME_VER_RE.matcher(defUa);
                        if (um.find()) full = um.group(1);
                    }
                } catch (Throwable ignored) {}
            }
        }
        if (full == null || full.isEmpty()) full = "131.0.0.0";
        int dot = full.indexOf('.');
        String major = dot > 0 ? full.substring(0, dot) : full;
        if (ctx != null) {
            sChromeFullVer = full;
            sChromeMajorVer = major;
        }
        return new String[]{full, major};
    }

    @SuppressLint("RequiresFeature")
    public static String[] resolveGreaseBrand(WebSettings ws) {
        String gb = sGreaseBrand, gm = sGreaseMajor, gf = sGreaseFull;
        if (gb != null && gm != null && gf != null) return new String[]{gb, gm, gf};

        String brand = "Not(A:Brand";
        String major = "99";
        String full = "99.0.0.0";
        if (ws != null) {
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                    UserAgentMetadata meta = WebSettingsCompat.getUserAgentMetadata(ws);
                    if (meta != null) {
                        if (!sCapturedDefaultMetadata) {
                            sDefaultUserAgentMetadata = meta;
                            sCapturedDefaultMetadata = true;
                        }
                        if (meta.getBrandVersionList() != null) {
                            for (UserAgentMetadata.BrandVersion bv : meta.getBrandVersionList()) {
                                if (bv == null || bv.getBrand() == null) continue;
                                String b = bv.getBrand();
                                if (!"Android WebView".equalsIgnoreCase(b)
                                    && !"Chromium".equalsIgnoreCase(b)
                                    && !"Google Chrome".equalsIgnoreCase(b)
                                    && !"Microsoft Edge".equalsIgnoreCase(b)) {
                                    brand = b;
                                    major = bv.getMajorVersion() != null && !bv.getMajorVersion().isEmpty()
                                        ? bv.getMajorVersion() : "99";
                                    full = bv.getFullVersion() != null && !bv.getFullVersion().isEmpty()
                                        ? bv.getFullVersion() : (major + ".0.0.0");
                                    break;
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        sGreaseBrand = brand;
        sGreaseMajor = major;
        sGreaseFull = full;
        return new String[]{brand, major, full};
    }

    // ------------------------------------------------------------------ Google Sign-In & Sensitive Auth Matching

    public static String extractHttpHost(String url) {
        if (url == null) return "";
        String s = url.trim();
        if (s.isEmpty()) return "";
        int schemeIdx = s.indexOf("://");
        if (schemeIdx <= 0) return "";
        String scheme = s.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return "";
        }
        String rest = s.substring(schemeIdx + 3);
        int slash = rest.indexOf('/');
        if (slash >= 0) rest = rest.substring(0, slash);
        int bs = rest.indexOf('\\');
        if (bs >= 0) rest = rest.substring(0, bs);
        int q = rest.indexOf('?');
        if (q >= 0) rest = rest.substring(0, q);
        int hash = rest.indexOf('#');
        if (hash >= 0) rest = rest.substring(0, hash);
        int at = rest.lastIndexOf('@');
        if (at >= 0) rest = rest.substring(at + 1);
        rest = rest.trim();
        if (rest.isEmpty()) return "";
        if (rest.startsWith("[")) {
            int close = rest.indexOf(']');
            if (close <= 1) return "";
            rest = rest.substring(0, close + 1);
        } else {
            int colon = rest.lastIndexOf(':');
            if (colon > 0 && rest.indexOf(':') == colon) {
                rest = rest.substring(0, colon);
            }
        }
        rest = rest.toLowerCase(Locale.ROOT);
        while (rest.endsWith(".")) rest = rest.substring(0, rest.length() - 1);
        return rest;
    }

    public static boolean isGoogleAuthUrl(String url) {
        String host = extractHttpHost(url);
        if (host.isEmpty()) return false;
        return "accounts.google.com".equals(host)
            || host.endsWith(".accounts.google.com")
            || "accounts.youtube.com".equals(host)
            || host.endsWith(".accounts.youtube.com")
            || "consent.google.com".equals(host)
            || host.endsWith(".consent.google.com");
    }

    public static boolean isSensitiveAuthUrl(String url) {
        return isGoogleAuthUrl(url);
    }

    /**
     * Builds mobile {@link UserAgentMetadata} preserving real device platform/arch/model
     * and GREASE brand while forcefully replacing any {@code "Android WebView"} brand
     * with {@code "Google Chrome"} so default/native containers never expose WebView in
     * {@code Sec-CH-UA} or {@code navigator.userAgentData.brands}.
     */
    public static UserAgentMetadata buildSanitizedMobileMetadata(
        UserAgentMetadata baseMeta,
        String fullVer
    ) {
        return buildSanitizedMobileMetadata(baseMeta, null, null, fullVer);
    }

    public static UserAgentMetadata buildSanitizedMobileMetadata(
        UserAgentMetadata baseMeta,
        String[] grease,
        String majorVer,
        String fullVer
    ) {
        String gBrand = (grease != null && grease.length > 0 && grease[0] != null && !grease[0].trim().isEmpty())
            ? grease[0] : "Not(A:Brand";
        String gMajor = (grease != null && grease.length > 1 && grease[1] != null && !grease[1].trim().isEmpty())
            ? grease[1] : "99";
        String gFull = (grease != null && grease.length > 2 && grease[2] != null && !grease[2].trim().isEmpty())
            ? grease[2] : (gMajor + ".0.0.0");

        String resolvedFull = (baseMeta != null && baseMeta.getFullVersion() != null && !baseMeta.getFullVersion().trim().isEmpty())
            ? baseMeta.getFullVersion().trim()
            : ((fullVer != null && !fullVer.trim().isEmpty()) ? fullVer.trim() : "131.0.0.0");
        int dot = resolvedFull.indexOf('.');
        String resolvedMajor = (majorVer != null && !majorVer.trim().isEmpty())
            ? majorVer.trim()
            : (dot > 0 ? resolvedFull.substring(0, dot) : resolvedFull);

        List<UserAgentMetadata.BrandVersion> sanitizedBrands = new ArrayList<UserAgentMetadata.BrandVersion>();
        boolean hasGoogleChrome = false;
        boolean hasChromium = false;
        if (baseMeta != null && baseMeta.getBrandVersionList() != null) {
            for (UserAgentMetadata.BrandVersion bv : baseMeta.getBrandVersionList()) {
                if (bv == null || bv.getBrand() == null || bv.getBrand().trim().isEmpty()) continue;
                String b = bv.getBrand().trim();
                String bMaj = (bv.getMajorVersion() != null && !bv.getMajorVersion().trim().isEmpty())
                    ? bv.getMajorVersion().trim() : resolvedMajor;
                String bFull = (bv.getFullVersion() != null && !bv.getFullVersion().trim().isEmpty())
                    ? bv.getFullVersion().trim() : resolvedFull;

                if ("Android WebView".equalsIgnoreCase(b) || "Google Chrome".equalsIgnoreCase(b)) {
                    if (!hasGoogleChrome) {
                        sanitizedBrands.add(new UserAgentMetadata.BrandVersion.Builder()
                            .setBrand("Google Chrome")
                            .setMajorVersion(bMaj)
                            .setFullVersion(bFull)
                            .build());
                        hasGoogleChrome = true;
                    }
                } else {
                    if ("Chromium".equalsIgnoreCase(b)) {
                        hasChromium = true;
                    }
                    sanitizedBrands.add(new UserAgentMetadata.BrandVersion.Builder()
                        .setBrand(b)
                        .setMajorVersion(bMaj)
                        .setFullVersion(bFull)
                        .build());
                }
            }
        }
        if (sanitizedBrands.isEmpty()) {
            sanitizedBrands.add(new UserAgentMetadata.BrandVersion.Builder()
                .setBrand(gBrand).setMajorVersion(gMajor).setFullVersion(gFull).build());
        }
        if (!hasChromium) {
            sanitizedBrands.add(new UserAgentMetadata.BrandVersion.Builder()
                .setBrand("Chromium").setMajorVersion(resolvedMajor).setFullVersion(resolvedFull).build());
        }
        if (!hasGoogleChrome) {
            sanitizedBrands.add(new UserAgentMetadata.BrandVersion.Builder()
                .setBrand("Google Chrome").setMajorVersion(resolvedMajor).setFullVersion(resolvedFull).build());
        }

        String platform = (baseMeta != null && baseMeta.getPlatform() != null && !baseMeta.getPlatform().trim().isEmpty())
            ? baseMeta.getPlatform().trim() : "Android";
        String platformVer = (baseMeta != null && baseMeta.getPlatformVersion() != null && !baseMeta.getPlatformVersion().trim().isEmpty())
            ? baseMeta.getPlatformVersion().trim() : "14.0.0";
        String arch = (baseMeta != null && baseMeta.getArchitecture() != null && !baseMeta.getArchitecture().trim().isEmpty())
            ? baseMeta.getArchitecture().trim() : "arm";
        int bitness = (baseMeta != null && baseMeta.getBitness() > 0) ? baseMeta.getBitness() : 64;
        String model = (baseMeta != null && baseMeta.getModel() != null) ? baseMeta.getModel() : "";

        return new UserAgentMetadata.Builder()
            .setBrandVersionList(sanitizedBrands)
            .setFullVersion(resolvedFull)
            .setPlatform(platform)
            .setPlatformVersion(platformVer)
            .setArchitecture(arch)
            .setBitness(bitness)
            .setModel(model)
            .setMobile(true)
            .setWow64(false)
            .build();
    }

    public static String buildEdgeMobileUserAgent(String sanitizedChromeUa, String fullVer) {
        String resolvedVer = (fullVer != null && !fullVer.trim().isEmpty()) ? fullVer.trim() : "";
        String base = BrowserController.sanitizeDefaultUserAgent(sanitizedChromeUa);
        if (sanitizedChromeUa == null || sanitizedChromeUa.trim().isEmpty()) {
            String v = !resolvedVer.isEmpty() ? resolvedVer : "131.0.0.0";
            base = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/"
                + v + " Mobile Safari/537.36";
        }
        if (base.contains("EdgA/")) {
            return base;
        }
        if (resolvedVer.isEmpty()) {
            Matcher m = CHROME_VER_RE.matcher(base);
            resolvedVer = m.find() ? m.group(1) : "131.0.0.0";
        }
        return base + " EdgA/" + resolvedVer;
    }

    public static UserAgentMetadata buildEdgeMobileMetadata(
        UserAgentMetadata baseMeta,
        String[] grease,
        String majorVer,
        String fullVer
    ) {
        String gBrand = (grease != null && grease.length > 0 && grease[0] != null && !grease[0].trim().isEmpty())
            ? grease[0].trim() : null;
        String gMajor = (grease != null && grease.length > 1 && grease[1] != null && !grease[1].trim().isEmpty())
            ? grease[1].trim() : null;
        String gFull = (grease != null && grease.length > 2 && grease[2] != null && !grease[2].trim().isEmpty())
            ? grease[2].trim() : null;

        if ((gBrand == null || gMajor == null || gFull == null)
            && baseMeta != null && baseMeta.getBrandVersionList() != null) {
            for (UserAgentMetadata.BrandVersion bv : baseMeta.getBrandVersionList()) {
                if (bv == null || bv.getBrand() == null || bv.getBrand().trim().isEmpty()) continue;
                String b = bv.getBrand().trim();
                if (!"Android WebView".equalsIgnoreCase(b)
                    && !"Chromium".equalsIgnoreCase(b)
                    && !"Google Chrome".equalsIgnoreCase(b)
                    && !"Microsoft Edge".equalsIgnoreCase(b)) {
                    gBrand = b;
                    gMajor = (bv.getMajorVersion() != null && !bv.getMajorVersion().trim().isEmpty())
                        ? bv.getMajorVersion().trim() : "99";
                    gFull = (bv.getFullVersion() != null && !bv.getFullVersion().trim().isEmpty())
                        ? bv.getFullVersion().trim() : (gMajor + ".0.0.0");
                    break;
                }
            }
        }
        if (gBrand == null) gBrand = "Not(A:Brand";
        if (gMajor == null) gMajor = "99";
        if (gFull == null) gFull = gMajor + ".0.0.0";

        String resolvedFull = (fullVer != null && !fullVer.trim().isEmpty())
            ? fullVer.trim()
            : ((baseMeta != null && baseMeta.getFullVersion() != null && !baseMeta.getFullVersion().trim().isEmpty())
                ? baseMeta.getFullVersion().trim() : "131.0.0.0");
        int dot = resolvedFull.indexOf('.');
        String resolvedMajor = (majorVer != null && !majorVer.trim().isEmpty())
            ? majorVer.trim()
            : (dot > 0 ? resolvedFull.substring(0, dot) : resolvedFull);

        List<UserAgentMetadata.BrandVersion> edgeBrands = Arrays.asList(
            new UserAgentMetadata.BrandVersion.Builder()
                .setBrand(gBrand).setMajorVersion(gMajor).setFullVersion(gFull).build(),
            new UserAgentMetadata.BrandVersion.Builder()
                .setBrand("Chromium").setMajorVersion(resolvedMajor).setFullVersion(resolvedFull).build(),
            new UserAgentMetadata.BrandVersion.Builder()
                .setBrand("Microsoft Edge").setMajorVersion(resolvedMajor).setFullVersion(resolvedFull).build()
        );

        String platform = (baseMeta != null && baseMeta.getPlatform() != null && !baseMeta.getPlatform().trim().isEmpty())
            ? baseMeta.getPlatform().trim() : "Android";
        String platformVer = (baseMeta != null && baseMeta.getPlatformVersion() != null && !baseMeta.getPlatformVersion().trim().isEmpty())
            ? baseMeta.getPlatformVersion().trim() : "14.0.0";
        String arch = (baseMeta != null && baseMeta.getArchitecture() != null && !baseMeta.getArchitecture().trim().isEmpty())
            ? baseMeta.getArchitecture().trim() : "arm";
        int bitness = (baseMeta != null && baseMeta.getBitness() > 0) ? baseMeta.getBitness() : 64;
        String model = (baseMeta != null && baseMeta.getModel() != null) ? baseMeta.getModel() : "";

        return new UserAgentMetadata.Builder()
            .setBrandVersionList(edgeBrands)
            .setFullVersion(resolvedFull)
            .setPlatform(platform)
            .setPlatformVersion(platformVer)
            .setArchitecture(arch)
            .setBitness(bitness)
            .setModel(model)
            .setMobile(true)
            .setWow64(false)
            .build();
    }

    private static String resolveSanitizedBaseMobileChromeUa(Context ctx, String fullVer) {
        if (ctx != null) {
            try {
                String defUa = WebSettings.getDefaultUserAgent(ctx);
                if (defUa != null && !defUa.trim().isEmpty()) {
                    return BrowserController.sanitizeDefaultUserAgent(defUa);
                }
            } catch (Throwable ignored) {}
        }
        String v = (fullVer != null && !fullVer.trim().isEmpty()) ? fullVer.trim() : "131.0.0.0";
        return "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/"
            + v + " Mobile Safari/537.36";
    }

    @SuppressLint("RequiresFeature")
    public static void applyGoogleSignInEdgeToWebSettings(Context ctx, WebSettings ws) {
        if (ws == null) return;
        try {
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                    WebSettingsCompat.setRequestedWithHeaderOriginAllowList(ws, Collections.<String>emptySet());
                }
            } catch (Throwable ignored) {}

            String[] grease = resolveGreaseBrand(ws);
            String[] ver = resolveChromeVersion(ctx);
            String fullVer = ver[0];
            String majorVer = ver[1];

            String baseChromeUa = resolveSanitizedBaseMobileChromeUa(ctx, fullVer);
            String edgeUa = buildEdgeMobileUserAgent(baseChromeUa, fullVer);
            ws.setUseWideViewPort(true);
            ws.setLoadWithOverviewMode(false);
            ws.setUserAgentString(edgeUa);

            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                    UserAgentMetadata edgeMeta = buildEdgeMobileMetadata(
                        sDefaultUserAgentMetadata, grease, majorVer, fullVer
                    );
                    WebSettingsCompat.setUserAgentMetadata(ws, edgeMeta);
                }
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            Log.w(TAG, "applyGoogleSignInEdgeToWebSettings failed", t);
        }
    }

    @SuppressLint("RequiresFeature")
    public static void applyGoogleSignInCleanChromeToWebSettings(Context ctx, WebSettings ws) {
        if (ws == null) return;
        try {
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                    WebSettingsCompat.setRequestedWithHeaderOriginAllowList(ws, Collections.<String>emptySet());
                }
            } catch (Throwable ignored) {}

            String[] grease = resolveGreaseBrand(ws);
            String[] ver = resolveChromeVersion(ctx);
            String fullVer = ver[0];
            String majorVer = ver[1];

            String cleanChromeUa = resolveSanitizedBaseMobileChromeUa(ctx, fullVer);
            ws.setUseWideViewPort(true);
            ws.setLoadWithOverviewMode(false);
            ws.setUserAgentString(cleanChromeUa);

            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                    UserAgentMetadata chromeMeta = buildSanitizedMobileMetadata(
                        sDefaultUserAgentMetadata, grease, majorVer, fullVer
                    );
                    WebSettingsCompat.setUserAgentMetadata(ws, chromeMeta);
                }
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            Log.w(TAG, "applyGoogleSignInCleanChromeToWebSettings failed", t);
        }
    }

    @SuppressLint("RequiresFeature")
    public static void applyGoogleSignInCompatToWebSettings(WebSettings ws) {
        applyGoogleSignInEdgeToWebSettings(null, ws);
    }

    // ------------------------------------------------------------------ UA & WebSettings Application

    public static String buildEffectiveUa(Context ctx, Profile p, boolean desktopMode) {
        return buildEffectiveUa(ctx, p, desktopMode, null);
    }

    public static String buildEffectiveUa(Context ctx, Profile p, boolean desktopMode, String overrideUa) {
        if (overrideUa != null && !overrideUa.trim().isEmpty()) {
            return overrideUa.trim();
        }
        boolean effectiveDesktop = desktopMode || (p != null && p.desktop);
        String ver = resolveFirefoxMajor(ctx);
        if (effectiveDesktop) {
            DeviceSpec dev = resolveEffectiveDevice(p, true);
            if (dev != null && MAC_FIREFOX.id.equals(dev.id)) {
                return "Mozilla/5.0 (Macintosh; Intel Mac OS X 10.15; rv:" + ver + ".0) Gecko/20100101 Firefox/" + ver + ".0";
            }
            return "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:" + ver + ".0) Gecko/20100101 Firefox/" + ver + ".0";
        }
        return "Mozilla/5.0 (Android 10; Mobile; rv:" + ver + ".0) Gecko/" + ver + ".0 Firefox/" + ver + ".0";
    }

    public static void applyToWebSettings(WebSettings ws, Profile p, boolean desktopMode) {
        applyToWebSettings(null, ws, p, desktopMode, null);
    }

    public static void applyToWebSettings(Context ctx, WebSettings ws, Profile p, boolean desktopMode) {
        applyToWebSettings(ctx, ws, p, desktopMode, null);
    }

    @SuppressLint("RequiresFeature")
    public static void applyToWebSettings(Context ctx, WebSettings ws, Profile p, boolean desktopMode, String overrideUa) {
        if (ws == null) return;
        try {
            // Always strip X-Requested-With package header across all modes (Phase 1+2 Leak Guard)
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                    WebSettingsCompat.setRequestedWithHeaderOriginAllowList(ws, Collections.<String>emptySet());
                }
            } catch (Throwable ignored) {}

            // Capture default GREASE brand & metadata before overwriting
            String[] grease = resolveGreaseBrand(ws);
            String[] ver = resolveChromeVersion(ctx);
            String fullVer = ver[0];
            String majorVer = ver[1];

            boolean effectiveDesktop = desktopMode || (p != null && p.desktop);
            ws.setUseWideViewPort(true);
            ws.setLoadWithOverviewMode(effectiveDesktop);

            if (p == null || !p.isIsolated()) {
                String ua = buildEffectiveUa(ctx, p, effectiveDesktop, overrideUa);
                ws.setUserAgentString(ua);
                if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                    if (!effectiveDesktop) {
                        UserAgentMetadata sanitizedMobileMeta = buildSanitizedMobileMetadata(
                            sDefaultUserAgentMetadata, grease, majorVer, fullVer
                        );
                        WebSettingsCompat.setUserAgentMetadata(ws, sanitizedMobileMeta);
                    } else {
                        List<UserAgentMetadata.BrandVersion> brands = Arrays.asList(
                            new UserAgentMetadata.BrandVersion.Builder()
                                .setBrand(grease[0]).setMajorVersion(grease[1]).setFullVersion(grease[2]).build(),
                            new UserAgentMetadata.BrandVersion.Builder()
                                .setBrand("Chromium").setMajorVersion(majorVer).setFullVersion(fullVer).build(),
                            new UserAgentMetadata.BrandVersion.Builder()
                                .setBrand("Google Chrome").setMajorVersion(majorVer).setFullVersion(fullVer).build()
                        );
                        UserAgentMetadata desktopMeta = new UserAgentMetadata.Builder()
                            .setBrandVersionList(brands)
                            .setFullVersion(fullVer)
                            .setPlatform("Windows")
                            .setPlatformVersion("15.0.0")
                            .setArchitecture("x86")
                            .setBitness(64)
                            .setModel("")
                            .setMobile(false)
                            .setWow64(false)
                            .build();
                        WebSettingsCompat.setUserAgentMetadata(ws, desktopMeta);
                    }
                }
                return;
            }

            String effectiveUa = buildEffectiveUa(ctx, p, effectiveDesktop, overrideUa);
            ws.setUserAgentString(effectiveUa);

            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                DeviceSpec dev = resolveEffectiveDevice(p, effectiveDesktop);
                boolean mobile = dev == null || dev.mobile;
                String chPlatform = dev != null ? dev.chPlatform : "Android";
                String chPlatformVer = dev != null ? dev.chPlatformVer : "14.0.0";
                String chArch = dev != null ? dev.chArch : "arm";
                int chBitness = dev != null ? dev.chBitness : 64;
                String model = dev != null ? dev.model : "Pixel 8";

                if (overrideUa != null && !overrideUa.trim().isEmpty()) {
                    String low = overrideUa.toLowerCase(Locale.ROOT);
                    if (low.contains("windows")) {
                        mobile = false; chPlatform = "Windows"; chPlatformVer = "15.0.0"; chArch = "x86"; model = "";
                    } else if (low.contains("macintosh") || low.contains("mac os x")) {
                        mobile = false; chPlatform = "macOS"; chPlatformVer = "14.5.0"; chArch = "arm"; model = "";
                    } else if (low.contains("x11; linux") || low.contains("x86_64")) {
                        mobile = false; chPlatform = "Linux"; chPlatformVer = "6.5.0"; chArch = "x86"; model = "";
                    } else if (low.contains("android")) {
                        mobile = true; chPlatform = "Android";
                    }
                }

                List<UserAgentMetadata.BrandVersion> brands = Arrays.asList(
                    new UserAgentMetadata.BrandVersion.Builder()
                        .setBrand(grease[0]).setMajorVersion(grease[1]).setFullVersion(grease[2]).build(),
                    new UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Chromium").setMajorVersion(majorVer).setFullVersion(fullVer).build(),
                    new UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Google Chrome").setMajorVersion(majorVer).setFullVersion(fullVer).build()
                );

                UserAgentMetadata meta = new UserAgentMetadata.Builder()
                    .setBrandVersionList(brands)
                    .setFullVersion(fullVer)
                    .setPlatform(chPlatform)
                    .setPlatformVersion(chPlatformVer)
                    .setArchitecture(chArch)
                    .setBitness(chBitness)
                    .setModel(model)
                    .setMobile(mobile)
                    .setWow64(false)
                    .build();
                WebSettingsCompat.setUserAgentMetadata(ws, meta);
            }
        } catch (Throwable t) {
            Log.w(TAG, "applyToWebSettings failed", t);
        }
    }
}
