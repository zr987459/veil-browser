package com.acid.browser;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Parsed `==UserScript==` metadata block plus URL scoping rules.
 *
 * <p>The engine previously ignored the metadata block entirely: every script was injected
 * into every page regardless of what its {@code @match} said, and {@code @run-at} had no
 * effect. This class makes the header authoritative.
 *
 * <p>Parsing is deliberately forgiving. A malformed header must never stop the script from
 * running, so a file with no usable metadata falls back to "inject everywhere, run at idle"
 * — the behaviour every existing script already relied on.
 */
public class UserscriptMeta {

    private static final String TAG = "AcidUserscriptMeta";

    public static final String RUN_AT_START = "document-start";
    public static final String RUN_AT_END = "document-end";
    public static final String RUN_AT_IDLE = "document-idle";

    /** Compiled URL patterns, keyed by their glob source. Glob matching runs per page load. */
    private static final ConcurrentHashMap<String, Pattern> REGEX_CACHE =
        new ConcurrentHashMap<String, Pattern>();

    public String fileName = "";
    public String name = "";
    public String namespace = "";
    public String version = "";
    public String description = "";
    public final List<String> matches = new ArrayList<String>();
    public final List<String> includes = new ArrayList<String>();
    public final List<String> excludes = new ArrayList<String>();
    public final List<String> requires = new ArrayList<String>();
    public final List<String> resources = new ArrayList<String>();
    public final List<String> grants = new ArrayList<String>();
    public boolean noFrames = false;
    /** {@code @unwrap}: run the body without the protective IIFE wrapper. */
    public boolean unwrap = false;
    public String author = "";
    public String homepageUrl = "";
    public String supportUrl = "";
    public String updateUrl = "";
    public String downloadUrl = "";
    public String iconUrl = "";
    public String runAt = RUN_AT_IDLE;
    /** Whether this script is active. Can be toggled on/off in the userscripts sheet. */
    public boolean enabled = true;
    /** Whether this script is allowed to run inside isolated stealth containers. */
    public boolean allowInStealth = true;
    /** Explicit header override if {@code @acid-stealth} was declared. */
    public Boolean explicitAllowInStealth = null;

    /** Script source with the metadata block stripped. */
    public String body = "";
    /** False when the file had no parseable header; defaults were applied instead. */
    public boolean hasMetadata = false;

    private UserscriptMeta() {}

    /**
     * Parses a userscript file. Never throws: on any problem the returned object still
     * carries a usable body and permissive defaults.
     */
    public static UserscriptMeta parse(String fileName, String content) {
        UserscriptMeta meta = new UserscriptMeta();
        meta.fileName = fileName != null ? fileName : "";
        String src = content != null ? content : "";

        try {
            int blockStart = src.indexOf("==UserScript==");
            int blockEnd = src.indexOf("==/UserScript==");

            if (blockStart >= 0 && blockEnd > blockStart) {
                meta.hasMetadata = true;
                String header = src.substring(blockStart + "==UserScript==".length(), blockEnd);
                meta.parseHeaderLines(header);
                // Body is everything after the closing marker.
                meta.body = src.substring(blockEnd + "==/UserScript==".length());
            } else {
                meta.body = src;
            }
        } catch (Exception e) {
            Log.w(TAG, "Malformed userscript header in " + fileName + "; falling back to defaults", e);
            meta.hasMetadata = false;
            meta.body = src;
        }

        if (meta.name.isEmpty()) {
            meta.name = stripExtension(meta.fileName);
        }
        if (meta.runAt == null || meta.runAt.isEmpty()) {
            meta.runAt = RUN_AT_IDLE;
        }
        meta.body = meta.body.trim();
        return meta;
    }

    private void parseHeaderLines(String header) {
        String[] lines = header.split("\n");
        for (String raw : lines) {
            String line = raw.trim();
            // Accept "// @key value", "/// @key value" and "@key value".
            while (line.startsWith("//")) {
                line = line.substring(2).trim();
            }
            if (!line.startsWith("@")) continue;

            int space = indexOfWhitespace(line);
            String key;
            String value;
            if (space < 0) {
                key = line.substring(1);
                value = "";
            } else {
                key = line.substring(1, space);
                value = line.substring(space + 1).trim();
            }
            applyKey(key, value);
        }
    }

    private void applyKey(String key, String value) {
        if (key == null || value == null) return;
        // Tampermonkey keys are case-insensitive (@homepageURL == @homepageurl).
        key = key.toLowerCase(java.util.Locale.ROOT);

        if ("name".equals(key)) {
            name = value;
        } else if ("namespace".equals(key)) {
            namespace = value;
        } else if ("version".equals(key)) {
            version = value;
        } else if ("description".equals(key)) {
            description = value;
        } else if ("match".equals(key)) {
            if (!value.isEmpty()) matches.add(value);
        } else if ("include".equals(key)) {
            if (!value.isEmpty()) includes.add(value);
        } else if ("exclude".equals(key) || "exclude-match".equals(key)) {
            if (!value.isEmpty()) excludes.add(value);
        } else if ("require".equals(key)) {
            if (!value.isEmpty()) requires.add(value);
        } else if ("resource".equals(key)) {
            if (!value.isEmpty()) resources.add(value);
        } else if ("grant".equals(key)) {
            if (!value.isEmpty()) grants.add(value);
        } else if ("noframes".equals(key)) {
            noFrames = true;
        } else if ("unwrap".equals(key)) {
            unwrap = true;
        } else if ("author".equals(key)) {
            author = value;
        } else if ("homepageurl".equals(key)) {
            homepageUrl = value;
        } else if ("supporturl".equals(key)) {
            supportUrl = value;
        } else if ("updateurl".equals(key)) {
            updateUrl = value;
        } else if ("downloadurl".equals(key)) {
            downloadUrl = value;
        } else if ("icon".equals(key) || "iconurl".equals(key)) {
            iconUrl = value;
        } else if ("run-at".equals(key)) {
            String v = value.toLowerCase();
            if (RUN_AT_START.equals(v) || RUN_AT_END.equals(v) || RUN_AT_IDLE.equals(v)) {
                runAt = v;
            }
        } else if ("acid-enabled".equals(key) || "enabled".equals(key)) {
            enabled = !"false".equalsIgnoreCase(value) && !"0".equals(value);
        } else if ("acid-stealth".equals(key)) {
            boolean allow = !"false".equalsIgnoreCase(value) && !"0".equals(value);
            allowInStealth = allow;
            explicitAllowInStealth = Boolean.valueOf(allow);
        }
    }

    // =========================================================================
    // @grant enforcement & @resource lookup
    // =========================================================================

    /** Canonical lower-case grant name; {@code GM.foo} and {@code GM_foo} compare equal. */
    public static String normalizeGrant(String g) {
        if (g == null) return "";
        String n = g.trim().toLowerCase(java.util.Locale.ROOT);
        if (n.startsWith("gm.")) n = "gm_" + n.substring(3);
        return n;
    }

    /**
     * True when this script may use any of the given GM APIs.
     *
     * <p>A script with no {@code @grant} line at all stays unrestricted: scripts written by
     * the agent follow a template without one, and that legacy behaviour is kept. As soon as a
     * script declares grants, only those APIs are available ({@code @grant none} = none).
     */
    public boolean isGranted(String... apis) {
        if (grants.isEmpty()) {
            // @unwrap scripts without an explicit @grant opt out of privileged bridge APIs
            // so secrets are never exposed to page scope and @unwrap works as authored.
            return !unwrap;
        }
        for (String api : apis) {
            String want = normalizeGrant(api);
            for (String g : grants) {
                String have = normalizeGrant(g);
                if (!"none".equals(have) && have.equals(want)) return true;
            }
        }
        return false;
    }

    /** Name part of a {@code @resource name url} declaration. */
    public static String resourceName(String decl) {
        if (decl == null) return "";
        String t = decl.trim();
        int sp = indexOfWhitespace(t);
        return sp < 0 ? "" : t.substring(0, sp);
    }

    /** URL of the named {@code @resource}, or empty when the script declares no such name. */
    public String findResourceUrl(String name) {
        if (name == null) return "";
        for (String decl : resources) {
            if (name.equals(resourceName(decl))) {
                return UserscriptDependencyResolver.extractResourceUrl(decl);
            }
        }
        return "";
    }

    private static int indexOfWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return i;
        }
        return -1;
    }

    private static String stripExtension(String fileName) {
        if (fileName == null) return "";
        String n = fileName;
        if (n.endsWith(".user.js")) return n.substring(0, n.length() - ".user.js".length());
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    /**
     * True when this script should run on {@code url}.
     *
     * <p>Precedence: any {@code @exclude} match wins, then any {@code @match}/{@code @include}
     * match. A script that declares neither is unrestricted, which keeps hand-written
     * scripts working exactly as before.
     */
    public boolean appliesTo(String url) {
        if (url == null || url.isEmpty()) return false;

        for (String p : excludes) {
            if (globMatches(p, url)) return false;
        }

        if (matches.isEmpty() && includes.isEmpty()) return true;

        for (String p : matches) {
            if (globMatches(p, url)) return true;
        }
        for (String p : includes) {
            if (globMatches(p, url)) return true;
        }
        return false;
    }

    /** Glob match where {@code *} spans anything, including path separators. */
    public static boolean globMatches(String glob, String url) {
        if (glob == null || url == null) return false;
        if ("*".equals(glob)) return true;
        if ("*://*/*".equals(glob)) {
            return url.regionMatches(true, 0, "http://", 0, 7)
                || url.regionMatches(true, 0, "https://", 0, 8);
        }

        Pattern p = REGEX_CACHE.get(glob);
        if (p == null) {
            try {
                p = Pattern.compile(globToRegex(glob), Pattern.CASE_INSENSITIVE);
            } catch (Exception e) {
                Log.w(TAG, "Bad URL pattern: " + glob, e);
                return false;
            }
            REGEX_CACHE.put(glob, p);
        }
        try {
            return p.matcher(url).matches();
        } catch (Exception e) {
            return false;
        }
    }

    private static String globToRegex(String glob) {
        if (glob == null) return "^$";
        int schemeIdx = glob.indexOf("://");
        if (schemeIdx > 0) {
            String schemePart = glob.substring(0, schemeIdx);
            String rest = glob.substring(schemeIdx + 3);
            int slashIdx = rest.indexOf('/');
            String hostPart = slashIdx >= 0 ? rest.substring(0, slashIdx) : rest;
            String pathPart = slashIdx >= 0 ? rest.substring(slashIdx) : "";

            StringBuilder sb = new StringBuilder("^");
            // 1. Scheme part: '*' strictly matches http or https, never colon or path separators
            if ("*".equals(schemePart)) {
                sb.append("https?");
            } else {
                sb.append(Pattern.quote(schemePart));
            }
            sb.append("://");

            // 2. Host part: '*' strictly matches [^/?#@]+ so subdomain globs never cross
            // path ('/'), query ('?'), fragment ('#'), or userinfo ('@') boundaries
            if ("*".equals(hostPart)) {
                sb.append("[^/?#@]+");
            } else if (hostPart.startsWith("*.")) {
                sb.append("(?:[^/?#@]+\\.)?");
                appendHostGlob(sb, hostPart.substring(2));
            } else {
                appendHostGlob(sb, hostPart);
            }

            // 3. Path part: '*' matches anything within path and query string
            if (!pathPart.isEmpty()) {
                appendGlobChars(sb, pathPart, ".*", ".");
            }
            sb.append("$");
            return sb.toString();
        }

        // Fallback for non-three-part legacy includes
        StringBuilder sb = new StringBuilder("^");
        appendGlobChars(sb, glob, ".*", ".");
        sb.append("$");
        return sb.toString();
    }

    private static void appendHostGlob(StringBuilder sb, String glob) {
        appendGlobChars(sb, glob, "[^/?#@]*", "[^/?#@]");
    }

    private static void appendGlobChars(StringBuilder sb, String glob, String starRegex, String qRegex) {
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                sb.append(starRegex);
            } else if (c == '?') {
                sb.append(qRegex);
            } else if ("()+[]{}^$|\\.".indexOf(c) >= 0) {
                sb.append('\\').append(c);
            } else {
                sb.append(c);
            }
        }
    }

    /** Human-readable scope, used by the management sheet and the install dialog. */
    public String describeScope() {
        if (matches.isEmpty() && includes.isEmpty()) return "所有网站";
        List<String> all = new ArrayList<String>();
        all.addAll(matches);
        all.addAll(includes);
        if (all.size() == 1 && "*://*/*".equals(all.get(0))) return "所有网站";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < all.size(); i++) {
            if (i > 0) sb.append("、");
            sb.append(all.get(i));
        }
        return sb.toString();
    }

    /** Serialized form for the management UI. */
    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("fileName", fileName);
            o.put("name", name);
            o.put("version", version);
            o.put("description", description);
            o.put("runAt", runAt);
            o.put("scope", describeScope());
            o.put("enabled", enabled);
            o.put("allowInStealth", allowInStealth);
            o.put("hasMetadata", hasMetadata);
            o.put("noFrames", noFrames);
            o.put("unwrap", unwrap);
            o.put("author", author);
            o.put("homepageUrl", homepageUrl);
            o.put("supportUrl", supportUrl);
            o.put("updateUrl", updateUrl);
            o.put("downloadUrl", downloadUrl);
            o.put("iconUrl", iconUrl);
            JSONArray m = new JSONArray();
            for (String s : matches) m.put(s);
            o.put("matches", m);
            JSONArray req = new JSONArray();
            for (String s : requires) req.put(s);
            o.put("requires", req);
            JSONArray res = new JSONArray();
            for (String s : resources) res.put(s);
            o.put("resources", res);
            JSONArray gr = new JSONArray();
            for (String s : grants) gr.put(s);
            o.put("grants", gr);
        } catch (Exception e) {
            Log.w(TAG, "Failed to serialize userscript metadata for " + fileName, e);
        }
        return o;
    }
}
