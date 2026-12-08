package com.acid.browser;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * In-Process Tool Catalog & Sandbox Executor for Acid Agent Loop.
 * Provides the 5 core tools modeled after DSH standard/minimal + mobile-use:
 *  1. browser (unified closed-loop web perception & interaction tool)
 *  2. read    (line-numbered UTF-8 file reader inside sandbox)
 *  3. write   (create or overwrite file inside sandbox / userscripts)
 *  4. edit    (exact string replacement inside sandbox files)
 *  5. bash    (execute shell commands with working directory in sandbox)
 */
public class AcidSandboxTools {

    private static final String TAG = "AcidSandboxTools";

    private final BrowserController mController;
    private final File mWorkspaceDir;
    private final Handler mMainHandler;

    public AcidSandboxTools(BrowserController controller) {
        this(controller, controller != null ? controller.getWorkspaceDir() : null);
    }

    public AcidSandboxTools(BrowserController controller, File workspaceDir) {
        mController = controller;
        File ws = workspaceDir != null ? workspaceDir : (controller != null ? controller.getWorkspaceDir() : null);
        mWorkspaceDir = ws != null ? ws : new File(".");
        if (!mWorkspaceDir.exists()) {
            mWorkspaceDir.mkdirs();
        }
        Handler h = null;
        try {
            if (Looper.getMainLooper() != null) {
                h = new Handler(Looper.getMainLooper());
            }
        } catch (Throwable ignored) {}
        mMainHandler = h;
    }

    private void runOnMain(Runnable r) {
        if (mMainHandler != null) {
            mMainHandler.post(r);
        } else {
            r.run();
        }
    }

    private void log(String msg) {
        if (mController != null) {
            mController.emitLog(msg);
        } else {
            Log.i(TAG, msg);
        }
    }

    public File getWorkspaceDir() {
        return mWorkspaceDir;
    }

    // =========================================================================
    // Declarative AgentTool Registry (Single Source of Truth for Schema & Dispatch)
    // =========================================================================

    public interface AgentTool {
        String name();
        JSONObject buildOpenAiSchema() throws Exception;
        ToolExecResult execute(AcidSandboxTools host, JSONObject args, ToolSource source) throws Exception;
    }

    private static final List<AgentTool> TOOL_LIST = new ArrayList<AgentTool>();
    private static final Map<String, AgentTool> TOOL_MAP = new LinkedHashMap<String, AgentTool>();

    public static synchronized void registerTool(AgentTool tool) {
        if (tool == null || tool.name() == null) return;
        TOOL_MAP.put(tool.name(), tool);
        TOOL_LIST.clear();
        TOOL_LIST.addAll(TOOL_MAP.values());
    }

    public static List<String> getRegisteredToolNames() {
        return Collections.unmodifiableList(new ArrayList<String>(TOOL_MAP.keySet()));
    }

    static {
        // 1. browser (Unified Closed-Loop Web Automation Tool)
        registerTool(new AgentTool() {
            @Override
            public String name() {
                return "browser";
            }

            @Override
            public JSONObject buildOpenAiSchema() throws Exception {
                JSONObject browserProps = new JSONObject();
                browserProps.put("action", propEnum(
                    "string",
                    "Action to perform on the browser:\n" +
                    "- 'observe': Inspect current webpage semantic tree ([e1..eN] handles, plus [f<frameId>:eN] for cross-origin iframes in Gecko) and text excerpt. Supports optional 'selector' (container scope), 'offset'/'limit' (pagination), and 'text_offset' (body text paging).\n" +
                    "- 'read': Extract denoised readable page text + main links (lower token cost than full observe). Supports 'selector', 'max_chars' (default 8000), 'include_links' (default true).\n" +
                    "- 'screenshot': Capture visual screenshot of the visible browser viewport (coordinates auto-aligned in both desktop and mobile modes). Set optional 'som'=true to draw [e1..eN] boxes strictly onto the screenshot image without altering webpage DOM, and optional 'save_path' ('.png'/'.jpg'/'.jpeg' inside acid_workspace/).\n" +
                    "- 'navigate': Load URL in target tab (supports http/https or file:/// inside workspace).\n" +
                    "- 'click': Tap element by 'ref' (e.g. 'e3' or 'f12:e2'), visible text ('text'), CSS selector ('selector'), or coordinates ('x', 'y' with optional 'coord_space'). Includes auto-healing if the DOM re-rendered.\n" +
                    "- 'fill': Fill text into input/textarea/contenteditable ('ref' or 'selector'; accepts 'text' or alias 'value'). React/Vue safe. Optional 'submit'=true.\n" +
                    "- 'select': Choose option in <select> dropdown 'ref' by value or visible label (accepts 'text' or alias 'value').\n" +
                    "- 'scroll': Scroll viewport ('direction': 'down'|'up'|'top'|'bottom', 'amount': 0.8).\n" +
                    "- 'drag': Perform human-like touch drag gesture from ('from_x','from_y') to ('to_x','to_y') using 'coord_space' (default 'auto'; supports 'css') over 'duration_ms' (default 650-900ms). Pass 'trusted'=true on a background tab to flash-switch (<1.3s) for true hardware Touchscreen MotionEvent (isTrusted:true) and restore the active tab.\n" +
                    "- 'press': Dispatch keyboard key event ('key', e.g. 'Enter', 'Escape', 'Tab', 'ArrowDown', 'Space') optionally focusing 'ref' first.\n" +
                    "- 'batch': Execute an array of sequential browser 'steps' (e.g. fill + fill + click + wait) in one round-trip, returning per-step receipts and a single final observation snapshot (unless 'skip_observe'=true).\n" +
                    "- 'wait': Wait for a specific condition ('condition': 'networkidle'|'selector'|'stable'|'text'|'gone'|'ms', optional 'selector', 'text', 'quiet_ms', 'ms', 'timeout_ms').\n" +
                    "- 'eval': Evaluate JavaScript ('code', or aliases 'script'/'expression') on current page and return {ok, result, result_type}. Supports async/await.\n" +
                    "- 'dialogs': Query and optionally clear recent auto-handled alert/confirm/prompt dialogs for the target tab (optional 'tab_id', 'clear'=true|false, 'limit'=20).\n" +
                    "- 'upload': Upload one or more files from acid_workspace/ to a webpage file input/upload button.\n" +
                    "- 'download': Open the browser's built-in multi-threaded download confirmation sheet for a direct file URL.\n" +
                    "- 'set_mode': Switch browser identity ('mode': 'desktop'|'mobile'), or toggle 'som' (true/false).\n" +
                    "- 'containers': List configured privacy/proxy containers (id, name, proxy, tab count).\n" +
                    "- 'container_create': Create an isolated privacy/proxy container ('name', optional 'proxy_mode': 'direct'|'manual', optional 'proxy_url', 'color').\n" +
                    "- 'container_update': Update an existing container's 'name', 'proxy_mode', and/or 'proxy_url' ('container_id', optional 'name', 'proxy_mode', 'proxy_url') and immediately sync Gecko proxy routes.\n" +
                    "- 'container_profile': Inspect a container's fingerprint & WebRTC profile (optional 'name'/'container'/'container_id'; defaults to active tab's container).\n" +
                    "- 'set_container_profile': Update a container's fingerprint/WebRTC profile without altering its proxyUrl (optional 'name'/'container'/'container_id', 'preset', 'timezone', 'locale', 'webrtc', 'device', 'desktop', 'randomize', 'reload').\n" +
                    "- 'cookies': Manage container cookies in Gecko ('op': 'get'|'set'|'clear', optional 'container_id', 'url'|'domain', 'cookies').\n" +
                    "- 'tabs': Manage tabs ('tab_action': 'list'|'new'|'switch'|'close'|'cleanup_blanks', optional 'tab_id', 'url', 'container_id', 'background', 'reuse_existing'). Prefer 'reuse_existing'=true on 'new' to reuse an existing tab in the target container without spawning extra tabs.\n" +
                    "- 'back': Navigate back in target tab history.\n" +
                    "- 'reload': Reload target webpage.\n" +
                    "- 'request_takeover': Pause automation loop and ask human user to manually handle login/CAPTCHA ('reason').",
                    new String[]{
                        "observe", "read", "screenshot", "navigate", "click", "fill", "select",
                        "scroll", "drag", "press", "batch", "wait", "eval", "dialogs", "upload", "download",
                        "set_mode", "containers", "container_create", "container_update",
                        "container_profile", "set_container_profile", "cookies", "tabs", "back", "reload", "request_takeover"
                    }
                ));
                browserProps.put("url", prop("string", "Target URL for 'navigate', 'download', 'tabs' (new), or 'cookies'."));
                browserProps.put("save_path", prop("string", "Optional workspace-relative path for 'screenshot' (inside acid_workspace/, ending with .png, .jpg, or .jpeg) to save the captured image file at the exact returned resolution. Protected workspace files are rejected."));
                browserProps.put("file_path", prop("string", "Workspace-relative file path for 'upload' (inside acid_workspace/, e.g. 'report.pdf'). Protected workspace files are rejected."));
                browserProps.put("file_paths", propStringArray("List of workspace-relative file paths for multi-file 'upload' (inside acid_workspace/)."));
                browserProps.put("file_name", prop("string", "Optional save filename override for 'download' (e.g. 'app.apk')."));
                browserProps.put("user_agent", prop("string", "Optional custom User-Agent header for 'download' (auto-populated for Baidu/Quark/UC/115 if omitted)."));
                browserProps.put("ref", prop("string", "Target element handle from observe snapshot (e.g. 'e1', 'e7', or cross-origin 'f12:e2') for 'click', 'upload', 'fill', 'select', 'press', or container 'scroll'."));
                browserProps.put("text", prop("string", "Text value for 'fill' (alias 'value'), option value/label for 'select' (alias 'value'), visible element text for semantic 'click'/'upload' (e.g. '上传'/'选择文件'), or expected text for 'wait'."));
                browserProps.put("value", prop("string", "Optional alias for 'text' in 'fill' and 'select' (used when 'text' is omitted or empty)."));
                browserProps.put("selector", prop("string", "CSS selector for 'click', 'upload', 'fill', 'wait', 'read', or container scope for 'observe' (e.g. '[role=\"dialog\"]', 'table')."));
                browserProps.put("exact", prop("boolean", "Whether semantic text matching requires exact full equality (default false)."));
                browserProps.put("condition", prop("string", "Wait condition for 'wait': 'stable' (DOM quiet), 'selector' (element exists), 'text' (text present), 'gone' (element/text disappeared), 'networkidle' (page loaded), 'ms' (fixed sleep)."));
                browserProps.put("quiet_ms", prop("integer", "Quiet threshold in ms without DOM mutations for 'stable' wait (default 300)."));
                browserProps.put("ms", prop("integer", "Sleep duration in milliseconds for 'wait' (condition='ms')."));
                browserProps.put("timeout_ms", prop("integer", "Maximum wait timeout in milliseconds for 'wait' (default 5000)."));
                browserProps.put("clear", prop("boolean", "Whether to clear existing input value before 'fill' (default true)."));
                browserProps.put("submit", prop("boolean", "Whether to press Enter / submit form after 'fill' (default false)."));
                browserProps.put("direction", prop("string", "Scroll direction for 'scroll': 'down', 'up', 'left', 'right', 'top', 'bottom'."));
                browserProps.put("amount", prop("number", "Scroll viewport multiplier for 'scroll' (default 0.75)."));
                browserProps.put("code", prop("string", "JavaScript code expression to evaluate for 'eval' (aliases: 'script', 'expression'). Async functions and Promises are automatically awaited and resolved."));
                browserProps.put("script", prop("string", "Optional alias for 'code' in 'eval'."));
                browserProps.put("expression", prop("string", "Optional alias for 'code' in 'eval'."));
                browserProps.put("skip_observe", prop("boolean", "Optional for 'click', 'fill', 'select', 'scroll', 'press', 'drag', 'batch', 'navigate', 'tabs': when true, skip the trailing full-page observe snapshot and return only the compact receipt (default false)."));
                browserProps.put("mode", prop("string", "Browser identity mode for 'set_mode': 'desktop' (1280px PC) or 'mobile'."));
                browserProps.put("som", prop("boolean", "Optional for 'screenshot' (draw [e1..eN] element boxes strictly onto the screenshot image without altering the webpage DOM) or 'set_mode'."));
                browserProps.put("tab_action", prop("string", "Sub-action for 'tabs': 'list', 'new', 'switch', 'close', 'cleanup_blanks'."));
                browserProps.put("tab_id", prop("integer", "Optional target tab ID for any browser action (allows driving background tabs without switching foreground), or target tab ID for 'tabs' switch/close."));
                browserProps.put("container_id", prop("string", "Target container ID for 'container_update', 'container_profile', 'set_container_profile', 'tabs' (tab_action='new'), or 'cookies', e.g. 'default'/'c1' or an id from action='containers'."));
                browserProps.put("container", prop("string", "Optional container ID or label alias for 'container_profile' and 'set_container_profile'."));
                browserProps.put("reuse_existing", prop("boolean", "Optional for 'tabs' (tab_action='new'): when true and the target container already has a tab, reuse and navigate that tab instead of opening a new one."));
                browserProps.put("name", prop("string", "Container display name for 'container_create' or 'container_update', or container ID/name selector for 'container_profile'/'set_container_profile'."));
                browserProps.put("preset", prop("string", "Fingerprint preset ID for 'set_container_profile' (e.g. 'native', 'auto', 'cn-zh', 'us-en', 'us-west', 'uk-en', 'jp-ja', 'ca-en', 'au-en')."));
                browserProps.put("timezone", prop("string", "IANA timezone ID for 'set_container_profile' (e.g. 'America/New_York', 'Asia/Tokyo', or '' for system)."));
                browserProps.put("locale", prop("string", "BCP-47 locale tag for 'set_container_profile' (e.g. 'en-US', 'zh-CN', or '' for system)."));
                browserProps.put("webrtc", propEnum("string", "WebRTC leak protection policy for 'set_container_profile': 'sanitize', 'block', or 'off'.", new String[]{"sanitize", "block", "off"}));
                browserProps.put("device", prop("string", "Device profile ID or model for 'set_container_profile' (e.g. 'pixel-8', 'sm-s921b', 'win-firefox', 'mac-firefox')."));
                browserProps.put("desktop", prop("boolean", "Whether container defaults to desktop fingerprint/mode in 'set_container_profile'."));
                browserProps.put("randomize", prop("boolean", "When true in 'set_container_profile', reroll a fresh fingerprint seed and device profile."));
                browserProps.put("reload", prop("boolean", "When true in 'set_container_profile', reload open tabs in the target container after syncing."));
                browserProps.put("proxy_mode", propEnum("string", "Proxy mode for 'container_create'/'container_update': 'direct' or 'manual' (auto-inferred as 'manual' if omitted and 'proxy_url' is provided).", new String[]{"direct", "manual"}));
                browserProps.put("proxy_url", prop("string", "Upstream proxy URL for 'container_create'/'container_update' when proxy_mode='manual' (e.g. 'http://127.0.0.1:7890' or 'socks5://user:pass@host:port')."));
                browserProps.put("color", prop("string", "Optional hex badge color for 'container_create' (e.g. '#3B82F6')."));
                browserProps.put("op", propEnum("string", "Cookie operation for 'cookies': 'get', 'set', or 'clear'.", new String[]{"get", "set", "clear"}));
                browserProps.put("domain", prop("string", "Optional domain filter or fallback domain for 'cookies' (e.g. 'example.com')."));
                browserProps.put("cookies", prop("string", "Cookies payload for 'cookies' (op='set'): Cookie-Editor JSON array, Netscape cookies.txt, or 'k1=v1; k2=v2' string."));
                browserProps.put("background", prop("boolean", "Optional for 'tabs' (tab_action='new'): when true, create the new tab in the background without switching foreground."));
                browserProps.put("x", prop("number", "X coordinate for 'click'/'upload' in the selected 'coord_space' (default: screenshot pixel coordinate after screenshot, else view pixel coordinate)."));
                browserProps.put("y", prop("number", "Y coordinate for 'click'/'upload' in the selected 'coord_space' (default: screenshot pixel coordinate after screenshot, else view pixel coordinate)."));
                browserProps.put("from_x", prop("number", "Start X coordinate for 'drag' in 'coord_space'."));
                browserProps.put("from_y", prop("number", "Start Y coordinate for 'drag' in 'coord_space'."));
                browserProps.put("to_x", prop("number", "End X coordinate for 'drag' in 'coord_space'."));
                browserProps.put("to_y", prop("number", "End Y coordinate for 'drag' in 'coord_space'."));
                browserProps.put("duration_ms", prop("integer", "Drag gesture duration in milliseconds for 'drag' (default 650-900ms)."));
                browserProps.put("trusted", prop("boolean", "Optional for 'drag': when true on a background tab, temporarily flash-switches the tab to foreground (<1.3s) to execute a true hardware touchscreen drag (isTrusted:true) and immediately restores the previous active tab (default false)."));
                browserProps.put("key", prop("string", "Key name for 'press' (e.g. 'Enter', 'Escape', 'Tab', 'Backspace', 'ArrowDown', 'ArrowUp', 'Space')."));
                JSONObject batchStepsProp = new JSONObject();
                batchStepsProp.put("type", "array");
                JSONObject stepObjSchema = new JSONObject();
                stepObjSchema.put("type", "object");
                batchStepsProp.put("items", stepObjSchema);
                batchStepsProp.put("description", "Array of sequential step objects for 'batch' (max 15). Each object accepts 'action' ('navigate'|'click'|'fill'|'select'|'scroll'|'press'|'wait'|'eval'|'back'|'reload') and that action's normal fields.");
                browserProps.put("steps", batchStepsProp);
                browserProps.put("continue_on_error", prop("boolean", "Optional for 'batch': continue executing remaining steps if one step returns ok=false (default false)."));
                browserProps.put("max_chars", prop("integer", "Maximum text characters to return for 'read' (default 8000)."));
                browserProps.put("include_links", prop("boolean", "Whether to include extracted main links in 'read' (default true)."));
                browserProps.put("coord_space", propEnum(
                    "string",
                    "Coordinate space for coordinates in 'click'/'upload'/'drag': 'auto' (uses latest screenshot pixels on this tab if valid, else view pixels), 'screenshot', 'normalized' (0..1000), 'view', or 'css' (live CSS viewport pixels).",
                    new String[]{"auto", "screenshot", "normalized", "view", "css"}
                ));
                browserProps.put("reason", prop("string", "Explanation shown to the human user when calling 'request_takeover'."));
                browserProps.put("offset", prop("integer", "0-based element offset for pagination in 'observe' (default 0)."));
                browserProps.put("limit", prop("integer", "Maximum number of interactive elements to return in 'observe' (default 180)."));
                browserProps.put("text_offset", prop("integer", "0-based character offset for reading page body text excerpt in 'observe' (default 0)."));
                browserProps.put("text_limit", prop("integer", "Maximum character count for body text excerpt in 'observe' (default 1200)."));
                browserProps.put("viewport_only", prop("boolean", "When true in 'observe', return only interactive elements currently inside the viewport (default false)."));
                browserProps.put("scope", prop("string", "Optional semantic scope hint for 'observe'."));

                return makeTool(
                    "browser",
                    "Control the built-in Acid WebView browser. Every state-changing action (navigate, click, fill, select, scroll, upload, set_mode, back, reload) automatically returns the updated page observation snapshot so you can immediately decide the next step.",
                    browserProps,
                    new String[]{"action"}
                );
            }

            @Override
            public ToolExecResult execute(AcidSandboxTools host, JSONObject args, ToolSource source) throws Exception {
                return host.executeBrowserTool(args, source);
            }
        });

        // 2. read
        registerTool(new AgentTool() {
            @Override
            public String name() {
                return "read";
            }

            @Override
            public JSONObject buildOpenAiSchema() throws Exception {
                JSONObject readProps = new JSONObject();
                readProps.put("file_path", prop("string", "Path to read (relative paths resolve inside the app sandbox workspace, e.g. 'notes.md' or 'userscripts/custom.user.js')."));
                readProps.put("offset", prop("integer", "1-based starting line number (default 1)."));
                readProps.put("limit", prop("integer", "Maximum number of lines to read (default 200)."));
                return makeTool(
                    "read",
                    "Read a UTF-8 text file inside the sandbox workspace and return line-numbered content.",
                    readProps,
                    new String[]{"file_path"}
                );
            }

            @Override
            public ToolExecResult execute(AcidSandboxTools host, JSONObject args, ToolSource source) {
                return new ToolExecResult(host.executeReadTool(args), false, null);
            }
        });

        // 3. write
        registerTool(new AgentTool() {
            @Override
            public String name() {
                return "write";
            }

            @Override
            public JSONObject buildOpenAiSchema() throws Exception {
                JSONObject writeProps = new JSONObject();
                writeProps.put("file_path", prop("string",
                    "Path to write (relative to sandbox workspace). Writing to 'userscripts/<name>.user.js' "
                    + "installs a browser userscript; the file MUST contain a complete ==UserScript== header "
                    + "with at least @name and @match, otherwise the install is rejected."));
                writeProps.put("content", prop("string", "Complete UTF-8 text content to write."));
                return makeTool(
                    "write",
                    "Create or overwrite a UTF-8 text file in the sandbox workspace (e.g. HTML reports, JSON data, scripts). "
                    + "Files written under 'userscripts/' are validated and installed as browser plugins that run on the "
                    + "sites named by their @match header.",
                    writeProps,
                    new String[]{"file_path", "content"}
                );
            }

            @Override
            public ToolExecResult execute(AcidSandboxTools host, JSONObject args, ToolSource source) {
                return new ToolExecResult(host.executeWriteTool(args, source), false, null);
            }
        });

        // 4. edit
        registerTool(new AgentTool() {
            @Override
            public String name() {
                return "edit";
            }

            @Override
            public JSONObject buildOpenAiSchema() throws Exception {
                JSONObject editProps = new JSONObject();
                editProps.put("file_path", prop("string", "Path to the existing text file inside the sandbox workspace."));
                editProps.put("old_string", prop("string", "Exact literal text to search for and replace."));
                editProps.put("new_string", prop("string", "Replacement text."));
                editProps.put("replace_all", prop("boolean", "Whether to replace all occurrences (default false)."));
                return makeTool(
                    "edit",
                    "Edit an existing UTF-8 text file by replacing literal text.",
                    editProps,
                    new String[]{"file_path", "old_string", "new_string"}
                );
            }

            @Override
            public ToolExecResult execute(AcidSandboxTools host, JSONObject args, ToolSource source) {
                return new ToolExecResult(host.executeEditTool(args, source), false, null);
            }
        });

        // 5. bash
        registerTool(new AgentTool() {
            @Override
            public String name() {
                return "bash";
            }

            @Override
            public JSONObject buildOpenAiSchema() throws Exception {
                JSONObject bashProps = new JSONObject();
                bashProps.put("command", prop("string", "Shell command to execute via /system/bin/sh inside the sandbox workspace directory."));
                bashProps.put("timeout_ms", prop("integer", "Timeout in milliseconds (default 20000)."));
                return makeTool(
                    "bash",
                    "Execute a shell command (`sh -c`) with working directory set to the Acid sandbox workspace (`" +
                    "/data/user/0/com.acid.browser/files/acid_workspace`). Returns stdout, stderr, and exit code.",
                    bashProps,
                    new String[]{"command"}
                );
            }

            @Override
            public ToolExecResult execute(AcidSandboxTools host, JSONObject args, ToolSource source) {
                if (source != ToolSource.AGENT_UI) {
                    return new ToolExecResult("Error: shell execution via bash is restricted to in-app agent chat for security.", false, null);
                }
                return new ToolExecResult(host.executeBashTool(args), false, null);
            }
        });
    }

    /**
     * Builds the OpenAI-compatible {@code tools} JSON array from all registered {@link AgentTool}s.
     */
    public static JSONArray buildToolsSchema() {
        JSONArray tools = new JSONArray();
        for (int i = 0; i < TOOL_LIST.size(); i++) {
            try {
                tools.put(TOOL_LIST.get(i).buildOpenAiSchema());
            } catch (Exception e) {
                Log.e(TAG, "Failed to build tool schema for " + TOOL_LIST.get(i).name(), e);
            }
        }
        return tools;
    }

    /**
     * Builds the standard MCP (Model Context Protocol) tools array.
     * Each tool has {name, description, inputSchema}.
     */
    public static JSONArray buildMcpToolsList() {
        JSONArray openaiTools = buildToolsSchema();
        JSONArray mcpTools = new JSONArray();
        for (int i = 0; i < openaiTools.length(); i++) {
            JSONObject t = openaiTools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            if (fn == null) continue;
            String toolName = fn.optString("name");
            if ("bash".equals(toolName)) {
                // bash is strictly restricted to in-app AGENT_UI; do not expose via external MCP tools/list
                continue;
            }
            try {
                JSONObject mcpTool = new JSONObject();
                mcpTool.put("name", toolName);
                mcpTool.put("description", fn.optString("description"));
                mcpTool.put("inputSchema", fn.optJSONObject("parameters"));
                mcpTools.put(mcpTool);
            } catch (Exception e) {
                Log.w(TAG, "Failed to encode MCP tool descriptor", e);
            }
        }
        return mcpTools;
    }

    private static JSONObject prop(String type, String description) throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", type);
        o.put("description", description);
        return o;
    }

    private static JSONObject propStringArray(String description) throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", "array");
        JSONObject item = new JSONObject();
        item.put("type", "string");
        o.put("items", item);
        o.put("description", description);
        return o;
    }

    private static JSONObject propEnum(String type, String description, String[] values) throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", type);
        o.put("description", description);
        JSONArray arr = new JSONArray();
        for (String v : values) arr.put(v);
        o.put("enum", arr);
        return o;
    }

    private static JSONObject makeTool(String name, String description, JSONObject properties, String[] required) throws Exception {
        JSONObject fn = new JSONObject();
        fn.put("name", name);
        fn.put("description", description);

        JSONObject params = new JSONObject();
        params.put("type", "object");
        params.put("properties", properties);
        if (required != null && required.length > 0) {
            JSONArray req = new JSONArray();
            for (String r : required) req.put(r);
            params.put("required", req);
        }
        fn.put("parameters", params);

        JSONObject wrapper = new JSONObject();
        wrapper.put("type", "function");
        wrapper.put("function", fn);
        return wrapper;
    }

    // =========================================================================
    // Unified Tool Dispatcher
    // =========================================================================

    public static class ToolExecResult {
        public final String outputText;
        public final boolean requestedTakeover;
        public final String takeoverReason;
        public final String imageBase64;
        public final String imageMimeType;
        public final int imageWidth;
        public final int imageHeight;

        public ToolExecResult(String outputText, boolean requestedTakeover, String takeoverReason) {
            this(outputText, requestedTakeover, takeoverReason, null, null, 0, 0);
        }

        public ToolExecResult(
            String outputText,
            boolean requestedTakeover,
            String takeoverReason,
            String imageBase64,
            String imageMimeType,
            int imageWidth,
            int imageHeight
        ) {
            this.outputText = outputText;
            this.requestedTakeover = requestedTakeover;
            this.takeoverReason = takeoverReason;
            this.imageBase64 = imageBase64;
            this.imageMimeType = imageMimeType;
            this.imageWidth = imageWidth;
            this.imageHeight = imageHeight;
        }

        public static ToolExecResult withImage(
            String outputText,
            String imageBase64,
            String imageMimeType,
            int imageWidth,
            int imageHeight
        ) {
            return new ToolExecResult(outputText, false, null, imageBase64, imageMimeType, imageWidth, imageHeight);
        }
    }

    /** Where a tool call originated. Gates the self-extending tools. */
    public enum ToolSource {
        /** The in-app agent chat, driven by the user typing a request. */
        AGENT_UI,
        /** The local MCP gateway, reachable by anything on the device and by web pages. */
        MCP
    }

    /** Backwards-compatible entry point; treats the call as coming from the agent UI. */
    public ToolExecResult executeTool(String name, JSONObject args) {
        return executeTool(name, args, ToolSource.AGENT_UI);
    }

    public ToolExecResult executeTool(String name, JSONObject args, ToolSource source) {
        if (args == null) args = new JSONObject();
        AgentTool tool = name != null ? TOOL_MAP.get(name) : null;
        if (tool == null) {
            return new ToolExecResult("Error: Unknown tool '" + name + "'", false, null);
        }
        try {
            return tool.execute(this, args, source);
        } catch (Exception e) {
            return new ToolExecResult("Error: Tool execution exception (" + name + "): " + e.getMessage(), false, null);
        }
    }

    // =========================================================================
    // 1. Browser Tool Implementation (Closed-Loop Observation)
    // =========================================================================

    public static boolean shouldPollForDownloadAfterAction(
        String action,
        JSONObject args,
        JSONObject receipt,
        boolean tabIsLoading
    ) {
        if (action == null) return false;
        if ("navigate".equals(action)) {
            return true;
        }
        if ("click".equals(action)) {
            if (tabIsLoading) return true;
            if (receipt != null) {
                JSONObject effect = receipt.optJSONObject("effect");
                if (effect != null && effect.optBoolean("url_changed", false)) {
                    return true;
                }
                JSONObject hit = receipt.optJSONObject("hit");
                if (hit != null && "a".equalsIgnoreCase(hit.optString("tag", ""))) {
                    return true;
                }
            }
            return false;
        }
        if ("eval".equals(action)) {
            if (tabIsLoading) return true;
            String code = optEvalCodeArg(args);
            return code.toLowerCase(Locale.US).contains("download");
        }
        return false;
    }

    private boolean isTargetTabLoading(BrowserController.TabSession explicitTab) {
        BrowserController.TabSession t = explicitTab != null ? explicitTab : (mController != null ? mController.getTargetTab() : null);
        return t != null && t.isLoading;
    }

    private String awaitAndFormatDownloadNotice(int dlCountBefore, long maxWaitMs) {
        if (mController == null) return "";
        if (mController.getTriggeredDownloadsCount() <= dlCountBefore && maxWaitMs > 0) {
            long waited = 0;
            while (mController.getTriggeredDownloadsCount() <= dlCountBefore && waited < maxWaitMs) {
                long step = Math.min(50L, maxWaitMs - waited);
                try {
                    Thread.sleep(step);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                waited += step;
            }
        }
        if (mController.getTriggeredDownloadsCount() > dlCountBefore) {
            String info = mController.getLastTriggeredDownloadInfo();
            return "[DOWNLOAD SHEET OPENED] File: " + info
                + " — Native download confirmation dialog is now open on screen for the user to tap '立即下载' (Download Now) or '先收起' (Save for Later). Do NOT re-trigger this download.\n\n";
        }
        return "";
    }

    private ToolExecResult executeBrowserTool(final JSONObject args, ToolSource source) throws Exception {
        String action = args.optString("action", "observe").toLowerCase().trim();
        if (source != ToolSource.AGENT_UI && mController != null && mController.getAgentBoundTabId() > 0) {
            boolean mutatesActiveTab = "navigate".equals(action) || "click".equals(action)
                || "fill".equals(action) || "select".equals(action)
                || "scroll".equals(action) || "drag".equals(action)
                || "press".equals(action) || "batch".equals(action)
                || "eval".equals(action)
                || "upload".equals(action)
                || "back".equals(action) || "reload".equals(action)
                || "set_mode".equals(action);
            if (mutatesActiveTab) {
                return new ToolExecResult(
                    "Error: browser(action='" + action + "') via MCP is blocked while an in-app Agent session owns a bound tab.",
                    false,
                    null
                );
            }
        }
        final WebAutomationDriver driver = mController != null ? mController.getAutomationDriver() : null;
        final BrowserController.TabSession explicitTab;
        if (args.has("tab_id") && !"tabs".equals(action) && !"containers".equals(action) && !"container_create".equals(action) && !"container_update".equals(action) && mController != null) {
            int reqTabId = args.optInt("tab_id", -1);
            if (reqTabId <= 0) {
                return new ToolExecResult("Error: INVALID_TAB_ID: tab_id must be a positive integer.", false, null);
            }
            explicitTab = mController.getTabById(reqTabId);
            if (explicitTab == null) {
                return new ToolExecResult("Error: TAB_NOT_FOUND: tab_id=" + reqTabId + " does not exist.", false, null);
            }
        } else {
            explicitTab = null;
        }
        if (driver != null) {
            driver.clearTargetTabOverride();
            if (explicitTab != null) {
                driver.setTargetTabOverride(explicitTab);
            }
        }
        final int trackedTabId = resolveExternalAiTrackedTabId(action, args, explicitTab, mController);
        if (mController != null && trackedTabId > 0 && shouldMarkTabAutomated(action)) {
            mController.markTabAutomated(trackedTabId);
        }
        final boolean trackExternalAi = (source == ToolSource.MCP && mController != null);
        if (trackExternalAi) {
            mController.onExternalAiActionStart(trackedTabId, action);
        }
        try {
            return executeBrowserToolInternal(action, args, source, driver, explicitTab);
        } finally {
            if (trackExternalAi) {
                mController.onExternalAiActionEnd(trackedTabId);
            }
            if (driver != null) {
                driver.clearTargetTabOverride();
            }
        }
    }

    private static int resolveExternalAiTrackedTabId(
        String action,
        JSONObject args,
        BrowserController.TabSession explicitTab,
        BrowserController controller
    ) {
        if (explicitTab != null) {
            return explicitTab.id;
        }
        if (controller == null) {
            return -1;
        }
        if ("tabs".equals(action)) {
            int reqTabId = args != null ? args.optInt("tab_id", -1) : -1;
            if (reqTabId > 0) {
                return reqTabId;
            }
            String sub = args != null ? args.optString("tab_action", "list").toLowerCase(Locale.ROOT).trim() : "list";
            if ((args != null && args.optBoolean("background", false)) || "list".equals(sub)) {
                return -2;
            }
            BrowserController.TabSession active = controller.getActiveTab();
            return active != null ? active.id : -1;
        }
        if ("containers".equals(action) || "container_create".equals(action) || "container_update".equals(action)) {
            return -2;
        }
        if (("cookies".equals(action) || "container_profile".equals(action) || "set_container_profile".equals(action)) && args != null) {
            String cid = args.optString("container_id", args.optString("container", args.optString("name", ""))).trim();
            BrowserController.TabSession active = controller.getActiveTab();
            VeilContainerManager.Container activeC = controller.getActiveContainer();
            if (!cid.isEmpty() && active != null) {
                String normCid = normalizeContainerIdArg(controller.getContainerManager(), cid);
                boolean matchesActiveId = normCid.equals(active.containerId);
                boolean matchesActiveLabel = activeC != null && cid.equalsIgnoreCase(activeC.label);
                if (!matchesActiveId && !matchesActiveLabel) {
                    return -2;
                }
            }
        }
        BrowserController.TabSession target = controller.getTargetTab();
        return target != null ? target.id : -1;
    }

    private ToolExecResult executeBrowserToolInternal(
        final String action,
        final JSONObject args,
        final ToolSource source,
        final WebAutomationDriver driver,
        final BrowserController.TabSession explicitTab
    ) throws Exception {
        final int dlBefore = mController != null ? mController.getTriggeredDownloadsCount() : 0;

        if ("observe".equals(action)) {
            if (driver == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            boolean som = args.has("som") ? args.optBoolean("som", mController.isSomEnabled()) : mController.isSomEnabled();
            JSONObject extraOpts = new JSONObject();
            if (args.has("selector")) extraOpts.put("selector", args.optString("selector").trim());
            if (args.has("scope")) extraOpts.put("scope", args.optString("scope").trim());
            int offsetVal = args.optInt("offset", 0);
            if (args.has("offset")) extraOpts.put("offset", offsetVal);
            if (args.has("limit")) extraOpts.put("limit", args.optInt("limit", 180));
            if (args.has("text_offset")) extraOpts.put("textOffset", args.optInt("text_offset", 0));
            if (args.has("text_limit")) extraOpts.put("textLimit", args.optInt("text_limit", 1200));

            boolean viewportOnly = args.optBoolean("viewport_only", false);
            extraOpts.put("viewportOnly", viewportOnly);

            JSONObject obs = driver.observeSync(som, viewportOnly, false, extraOpts);
            JSONObject lastDialog = getRecentAutoDialogForTab(explicitTab);
            if (lastDialog != null) {
                JSONObject obsMeta = new JSONObject();
                obsMeta.put("last_dialog", lastDialog);
                return new ToolExecResult(formatObservationWithActionHeader("OBSERVE", obsMeta, obs), false, null);
            }
            return new ToolExecResult(formatObservationWithActionHeader("OBSERVE", null, obs), false, null);
        }

        if ("read".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            String selector = args.optString("selector", "").trim();
            int maxChars = args.optInt("max_chars", 8000);
            boolean includeLinks = args.optBoolean("include_links", true);
            JSONObject readRes = driver.readPageSync(selector.isEmpty() ? null : selector, maxChars, includeLinks);
            if (readRes == null || !readRes.optBoolean("ok", false)) {
                String err = readRes != null ? readRes.optString("error", "READ_FAILED") : "READ_FAILED";
                return new ToolExecResult("Error: browser(action='read') failed: " + err, false, null);
            }
            StringBuilder sb = new StringBuilder("=== [BROWSER ACTION: READ] ===\n");
            if (readRes.has("tabId")) {
                BrowserController.TabSession readTab = mController.getTabById(readRes.optInt("tabId", -1));
                String readEngine = readTab != null ? resolveTabEngineLabel(readTab) : readRes.optString("engine", "");
                sb.append("Tab: #").append(readRes.optInt("tabId"))
                  .append(" | Engine: ").append(readEngine)
                  .append(" | Container: ").append(readRes.optString("containerId", "")).append("\n");
            }
            JSONObject lastDialog = getRecentAutoDialogForTab(explicitTab);
            if (lastDialog != null) {
                sb.append("LastDialog: ").append(lastDialog.toString()).append("\n");
            }
            sb.append("Title: ").append(readRes.optString("title", "")).append("\n");
            sb.append("URL: ").append(readRes.optString("url", "")).append("\n");
            int totalLength = readRes.optInt("totalLength", readRes.optInt("totalChars", 0));
            if (readRes.optBoolean("truncated", false)) {
                sb.append("Truncated: true (totalLength=").append(totalLength).append(")\n");
            }
            String readText = readRes.optString("text", readRes.optString("content", ""));
            sb.append("\n").append(readText).append("\n");
            JSONArray links = readRes.optJSONArray("links");
            if (links != null && links.length() > 0) {
                sb.append("\nLinks (").append(links.length()).append("):\n");
                for (int i = 0; i < links.length(); i++) {
                    JSONObject lk = links.optJSONObject(i);
                    if (lk == null) continue;
                    sb.append("  - ").append(lk.optString("text", "")).append(" -> ").append(lk.optString("href", "")).append("\n");
                }
            }
            return new ToolExecResult(sb.toString(), false, null);
        }

        if ("container_create".equals(action)) {
            if (mController == null || mController.getContainerManager() == null) {
                return new ToolExecResult("Error: Browser controller or container manager unavailable", false, null);
            }
            String name = args.optString("name", "").trim();
            if (name.isEmpty()) {
                return new ToolExecResult("Error: MISSING_NAME: browser(action='container_create') requires 'name'.", false, null);
            }
            ResolvedContainerProxyArgs resolvedProxy = resolveContainerProxyArgs(args, false, "");
            if (resolvedProxy.error != null) {
                return new ToolExecResult(resolvedProxy.error, false, null);
            }
            String color = args.optString("color", "").trim();
            VeilContainerManager cm = mController.getContainerManager();
            VeilContainerEnv.Profile profile = VeilContainerEnv.createAuto();
            final String finalProxyUrl = resolvedProxy.proxyUrl;
            final VeilContainerManager.Container created = cm.createContainerWithProfileAndColor(
                name,
                color.isEmpty() ? null : color,
                profile,
                finalProxyUrl,
                true
            );
            cm.saveSync();
            final CountDownLatch syncLatch = new CountDownLatch(1);
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    try {
                        mController.syncGeckoProxyRoutesAsync(new Runnable() {
                            @Override
                            public void run() {
                                syncLatch.countDown();
                            }
                        });
                    } catch (Throwable t) {
                        syncLatch.countDown();
                    }
                }
            });
            syncLatch.await(5000, TimeUnit.MILLISECONDS);
            com.ziro.veil.gecko.VeilGeckoRuntime rt = mController.getGeckoRuntime();
            boolean routeSynced = rt != null && rt.isContainerRouteSynced(created.id);
            JSONObject receipt = new JSONObject();
            receipt.put("ok", true);
            receipt.put("container_id", created.id);
            receipt.put("name", created.label);
            receipt.put("color", created.color);
            receipt.put("proxy_mode", created.hasProxy() ? "manual" : "direct");
            receipt.put("proxy", created.hasProxy() ? created.maskedProxyDisplay() : "direct");
            receipt.put("proxy_configured", created.hasProxy());
            receipt.put("route_synced", routeSynced);
            StringBuilder sb = new StringBuilder("=== [BROWSER ACTION: CONTAINER_CREATE] ===\n");
            sb.append("Created: [container_id=").append(created.id).append("] ")
              .append(created.label)
              .append(" | color=").append(created.color)
              .append(" | proxy=").append(created.hasProxy() ? created.maskedProxyDisplay() : "direct")
              .append(" | route_synced=").append(routeSynced)
              .append("\nResult: ").append(receipt.toString());
            return new ToolExecResult(sb.toString(), false, null);
        }

        if ("container_update".equals(action)) {
            if (mController == null || mController.getContainerManager() == null) {
                return new ToolExecResult("Error: Browser controller or container manager unavailable", false, null);
            }
            VeilContainerManager cm = mController.getContainerManager();
            String rawCid = args.optString("container_id", "").trim();
            if (rawCid.isEmpty()) {
                return new ToolExecResult("Error: MISSING_CONTAINER_ID: browser(action='container_update') requires 'container_id'.", false, null);
            }
            final String containerId = normalizeContainerIdArg(cm, rawCid);
            final VeilContainerManager.Container existing = cm.getContainer(containerId);
            if (existing == null) {
                return new ToolExecResult("Error: CONTAINER_NOT_FOUND: container_id='" + containerId + "' does not exist.", false, null);
            }
            final String nextLabel;
            if (args.has("name")) {
                String reqName = args.optString("name", "").trim();
                if (reqName.isEmpty() && !existing.isDefault()) {
                    return new ToolExecResult("Error: INVALID_NAME: 'name' cannot be empty.", false, null);
                }
                nextLabel = existing.isDefault() ? existing.label : reqName;
            } else {
                nextLabel = existing.label;
            }
            ResolvedContainerProxyArgs resolvedProxy = resolveContainerProxyArgs(args, true, existing.proxyUrl);
            if (resolvedProxy.error != null) {
                return new ToolExecResult(resolvedProxy.error, false, null);
            }
            final String nextProxyUrl = resolvedProxy.proxyUrl;
            final CountDownLatch updateLatch = new CountDownLatch(1);
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    try {
                        mController.updateContainerAndSync(
                            containerId,
                            nextLabel,
                            existing.profile,
                            nextProxyUrl,
                            existing.keep,
                            false
                        );
                    } finally {
                        updateLatch.countDown();
                    }
                }
            });
            updateLatch.await(3000, TimeUnit.MILLISECONDS);
            cm.saveSync();
            final CountDownLatch syncLatch = new CountDownLatch(1);
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    try {
                        mController.syncGeckoProxyRoutesAsync(new Runnable() {
                            @Override
                            public void run() {
                                syncLatch.countDown();
                            }
                        });
                    } catch (Throwable t) {
                        syncLatch.countDown();
                    }
                }
            });
            syncLatch.await(5000, TimeUnit.MILLISECONDS);
            VeilContainerManager.Container updated = cm.getContainer(containerId);
            if (updated == null) updated = existing;
            com.ziro.veil.gecko.VeilGeckoRuntime rt = mController.getGeckoRuntime();
            boolean routeSynced = rt != null && rt.isContainerRouteSynced(updated.id);
            JSONObject receipt = new JSONObject();
            receipt.put("ok", true);
            receipt.put("container_id", updated.id);
            receipt.put("name", updated.label);
            receipt.put("color", updated.color);
            receipt.put("proxy_mode", updated.hasProxy() ? "manual" : "direct");
            receipt.put("proxy", updated.hasProxy() ? updated.maskedProxyDisplay() : "direct");
            receipt.put("proxy_configured", updated.hasProxy());
            receipt.put("route_synced", routeSynced);
            StringBuilder sb = new StringBuilder("=== [BROWSER ACTION: CONTAINER_UPDATE] ===\n");
            sb.append("Updated: [container_id=").append(updated.id).append("] ")
              .append(updated.label)
              .append(" | color=").append(updated.color)
              .append(" | proxy=").append(updated.hasProxy() ? updated.maskedProxyDisplay() : "direct")
              .append(" | route_synced=").append(routeSynced)
              .append("\nResult: ").append(receipt.toString());
            return new ToolExecResult(sb.toString(), false, null);
        }

        if ("container_profile".equals(action)) {
            if (mController == null || mController.getContainerManager() == null) {
                return new ToolExecResult("Error: Browser controller or container manager unavailable", false, null);
            }
            VeilContainerManager cm = mController.getContainerManager();
            BrowserController.TabSession cur = explicitTab != null ? explicitTab : mController.getTargetTab();
            String fallbackCid = cur != null ? cur.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;
            ResolvedContainerTarget target = resolveContainerForProfileAction(cm, args, fallbackCid);
            if (target.error != null) {
                return new ToolExecResult(target.error, false, null);
            }
            return new ToolExecResult(buildContainerProfileJson(target.container).toString(2), false, null);
        }

        if ("set_container_profile".equals(action)) {
            if (mController == null || mController.getContainerManager() == null) {
                return new ToolExecResult("Error: Browser controller or container manager unavailable", false, null);
            }
            VeilContainerManager cm = mController.getContainerManager();
            BrowserController.TabSession cur = explicitTab != null ? explicitTab : mController.getTargetTab();
            String fallbackCid = cur != null ? cur.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;
            ResolvedContainerTarget target = resolveContainerForProfileAction(cm, args, fallbackCid);
            if (target.error != null) {
                return new ToolExecResult(target.error, false, null);
            }
            final VeilContainerManager.Container existing = target.container;
            final String preservedProxyUrl = existing.proxyUrl;
            ProfileOverrideResult overrideRes = applyProfileOverrides(
                existing.profile,
                args,
                existing.id,
                preservedProxyUrl
            );
            if (overrideRes.error != null) {
                return new ToolExecResult(overrideRes.error, false, null);
            }
            final VeilContainerEnv.Profile nextProfile = overrideRes.profile;
            final CountDownLatch updateLatch = new CountDownLatch(1);
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    try {
                        mController.updateContainerAndSync(
                            existing.id,
                            existing.label,
                            nextProfile,
                            preservedProxyUrl,
                            existing.keep,
                            false
                        );
                    } finally {
                        updateLatch.countDown();
                    }
                }
            });
            updateLatch.await(3000, TimeUnit.MILLISECONDS);
            cm.saveSync();
            final CountDownLatch syncLatch = new CountDownLatch(1);
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    try {
                        mController.syncGeckoProxyRoutesAsync(new Runnable() {
                            @Override
                            public void run() {
                                syncLatch.countDown();
                            }
                        });
                    } catch (Throwable t) {
                        syncLatch.countDown();
                    }
                }
            });
            syncLatch.await(5000, TimeUnit.MILLISECONDS);
            if (args.optBoolean("reload", false)) {
                final CountDownLatch reloadLatch = new CountDownLatch(1);
                runOnMain(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            for (BrowserController.TabSession t : mController.getTabs()) {
                                if (t != null && existing.id.equals(t.containerId) && !t.pendingLazyLoad) {
                                    mController.reloadTab(t);
                                }
                            }
                        } finally {
                            reloadLatch.countDown();
                        }
                    }
                });
                reloadLatch.await(2000, TimeUnit.MILLISECONDS);
            }
            VeilContainerManager.Container updated = cm.getContainer(existing.id);
            if (updated == null) updated = existing;
            return new ToolExecResult(buildContainerProfileJson(updated).toString(2), false, null);
        }

        if ("cookies".equals(action)) {
            if (mController == null) {
                return new ToolExecResult("Error: Browser controller unavailable", false, null);
            }
            com.ziro.veil.gecko.VeilGeckoRuntime rt = mController.getGeckoRuntime();
            if (rt == null) {
                return new ToolExecResult("Error: GeckoRuntime unavailable", false, null);
            }
            String op = args.optString("op", "get").trim().toLowerCase(Locale.US);
            if (!"get".equals(op) && !"set".equals(op) && !"clear".equals(op)) {
                return new ToolExecResult("Error: INVALID_OP: cookies 'op' must be 'get', 'set', or 'clear'.", false, null);
            }
            VeilContainerManager cm = mController.getContainerManager();
            String containerId;
            if (args.has("container_id") && !args.optString("container_id", "").trim().isEmpty()) {
                containerId = normalizeContainerIdArg(cm, args.optString("container_id"));
                if (cm != null && !cm.hasContainer(containerId)) {
                    return new ToolExecResult("Error: CONTAINER_NOT_FOUND: container_id='" + containerId + "' does not exist.", false, null);
                }
            } else if (explicitTab != null) {
                containerId = explicitTab.containerId;
            } else {
                BrowserController.TabSession cur = mController.getTargetTab();
                containerId = cur != null ? cur.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID;
            }
            String geckoCtxId = com.ziro.veil.gecko.VeilGeckoRuntime.contextIdForContainer(containerId);
            String rawUrl = args.optString("url", "").trim();
            String rawDomain = args.optString("domain", "").trim().toLowerCase(Locale.US);
            if (rawDomain.isEmpty() && !rawUrl.isEmpty()) {
                rawDomain = VeilCookieManager.extractRawHost(rawUrl);
            }
            if (rawUrl.isEmpty() && !rawDomain.isEmpty()) {
                rawUrl = "https://" + rawDomain + "/";
            }

            if ("get".equals(op)) {
                List<VeilCookieManager.CookieEntry> entries = rt.exportContainerCookies(geckoCtxId, rawDomain, 8000L);
                String jsonStr = VeilCookieManager.formatCookieEditorJson(entries, rawDomain, true);
                StringBuilder sb = new StringBuilder("=== [BROWSER ACTION: COOKIES (GET)] ===\n");
                sb.append("container_id=").append(containerId)
                  .append(" | domain=").append(rawDomain.isEmpty() ? "*" : rawDomain)
                  .append(" | count=").append(entries.size()).append("\n")
                  .append(jsonStr);
                return new ToolExecResult(sb.toString(), false, null);
            }
            if ("set".equals(op)) {
                Object rawCookiesObj = args.opt("cookies");
                String rawCookies = rawCookiesObj instanceof JSONArray
                    ? rawCookiesObj.toString()
                    : args.optString("cookies", "").trim();
                if (rawCookies.isEmpty()) {
                    return new ToolExecResult("Error: MISSING_COOKIES: cookies(op='set') requires 'cookies'.", false, null);
                }
                List<VeilCookieManager.CookieEntry> parsed = VeilCookieManager.parseImportedCookies(rawCookies, rawDomain);
                if (parsed.isEmpty()) {
                    return new ToolExecResult("Error: NO_VALID_COOKIES: Unable to parse any valid cookies from payload.", false, null);
                }
                boolean ok = rt.importContainerCookies(geckoCtxId, rawUrl, rawDomain, parsed, 8000L);
                JSONObject receipt = new JSONObject();
                receipt.put("ok", ok);
                receipt.put("op", "set");
                receipt.put("container_id", containerId);
                receipt.put("domain", rawDomain.isEmpty() ? "*" : rawDomain);
                receipt.put("imported_count", parsed.size());
                return new ToolExecResult("=== [BROWSER ACTION: COOKIES (SET)] ===\n" + receipt.toString(), false, null);
            }
            int removed = rt.clearContainerCookies(geckoCtxId, rawDomain, 8000L);
            JSONObject receipt = new JSONObject();
            receipt.put("ok", removed >= 0);
            receipt.put("op", "clear");
            receipt.put("container_id", containerId);
            receipt.put("domain", rawDomain.isEmpty() ? "*" : rawDomain);
            receipt.put("removed_count", Math.max(0, removed));
            return new ToolExecResult("=== [BROWSER ACTION: COOKIES (CLEAR)] ===\n" + receipt.toString(), false, null);
        }

        if ("screenshot".equals(action)) {
            boolean hasSavePath = args.has("save_path") && !args.optString("save_path", "").trim().isEmpty();
            ScreenshotCaptureHelper.SaveTargetResolution saveTarget = null;
            if (hasSavePath) {
                saveTarget = ScreenshotCaptureHelper.resolveSaveTarget(mWorkspaceDir, args.optString("save_path"));
                if (!saveTarget.ok) {
                    return new ToolExecResult("Error: " + saveTarget.errorMessage, false, null);
                }
            }
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            boolean includeSom = args.optBoolean("som", false);
            boolean saveAsPng = saveTarget != null && saveTarget.format == ScreenshotCaptureHelper.SaveFormat.PNG;
            ScreenshotCaptureHelper.CaptureResult cap = driver.captureScreenshotSync(
                includeSom,
                ScreenshotCaptureHelper.DEFAULT_JPEG_QUALITY,
                saveAsPng
            );
            if (cap == null || !cap.ok || cap.base64 == null) {
                String errCode = cap != null && cap.errorCode != null ? cap.errorCode : "SCREENSHOT_FAILED";
                String errMsg = cap != null && cap.errorMessage != null ? cap.errorMessage : "Screenshot capture failed.";
                return new ToolExecResult("Error: browser(action='screenshot') failed (" + errCode + "): " + errMsg, false, null);
            }

            if (saveTarget != null) {
                if (cap.savedBytes == null || cap.savedBytes.length == 0) {
                    return new ToolExecResult("Error: browser(action='screenshot') produced empty image bytes for save_path.", false, null);
                }
                try {
                    AcidIo.writeBytes(saveTarget.file, cap.savedBytes);
                    log("[SCREENSHOT] Saved " + saveTarget.relativePath + " (" + cap.savedBytes.length + " bytes, " + saveTarget.format + ")");
                } catch (Exception writeErr) {
                    return new ToolExecResult(
                        "Error: Failed to save screenshot to '" + saveTarget.relativePath + "': " + writeErr.getMessage(),
                        false,
                        null
                    );
                }
            }

            ScreenshotCaptureHelper.ScreenshotFrame f = cap.frame;
            StringBuilder sb = new StringBuilder();
            sb.append("=== [BROWSER ACTION: SCREENSHOT] ===\n");
            if (cap.title != null && !cap.title.isEmpty()) {
                sb.append("Page: ").append(cap.title).append("\n");
            }
            if (cap.url != null && !cap.url.isEmpty()) {
                sb.append("URL: ").append(cap.url).append("\n");
            }
            sb.append("Mode: ").append(f.desktopMode ? "Desktop" : "Mobile")
              .append(" | ImageSize: ").append(f.imageWidth).append("x").append(f.imageHeight)
              .append(" px | ViewSize: ").append(f.viewWidth).append("x").append(f.viewHeight)
              .append(" px");
            if (f.cssViewportWidth > 0 && f.cssViewportHeight > 0) {
                sb.append(" | CssViewport: ")
                  .append(Math.round(f.cssViewportWidth)).append("x").append(Math.round(f.cssViewportHeight));
            }
            sb.append("\n");
            if (saveTarget != null) {
                sb.append("SavedFile: ").append(saveTarget.relativePath)
                  .append(" (").append(cap.savedBytes.length).append(" bytes, ")
                  .append(saveTarget.format).append(", ")
                  .append(f.imageWidth).append("x").append(f.imageHeight).append(" px)\n");
            }
            sb.append("Coordinate Guide: When calling browser(action='click', x=..., y=...), pass pixel coordinates within this screenshot [0..")
              .append(f.imageWidth).append(", 0..").append(f.imageHeight)
              .append("] (coord_space='auto' or 'screenshot' maps directly to real device view pixels in both Mobile and Desktop modes).\n");

            if (includeSom) {
                sb.append("Overlay SoM Drawn on Image Only: ").append(cap.somMarks.size()).append(" interactive elements\n");
                if (!cap.somMarks.isEmpty()) {
                    sb.append("Marked Elements (prefer ref='eN' or click center @(x,y) on screenshot):\n");
                    for (ScreenshotCaptureHelper.SomMarkRect m : cap.somMarks) {
                        sb.append("  ").append(m.summaryLine).append("\n");
                    }
                } else {
                    sb.append("Marked Elements: none visible in viewport.\n");
                }
            } else {
                sb.append("Overlay SoM: off (pass som=true if you want [eN] boxes drawn on the screenshot).\n");
            }
            return ToolExecResult.withImage(sb.toString(), cap.base64, cap.mimeType, f.imageWidth, f.imageHeight);
        }

        if ("navigate".equals(action)) {
            String rawUrl = args.optString("url", "");
            String url = resolveAndValidateNavigationUrl(rawUrl);
            if (url == null) {
                return new ToolExecResult(formatBlockedNavigationError(rawUrl), false, null);
            }
            if (source != ToolSource.AGENT_UI && isUserscriptDownloadTarget(url, null)) {
                return new ToolExecResult("Error: navigating to or installing .user.js URLs is only available from the in-app agent chat, not through the MCP gateway.", false, null);
            }
            if (driver == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            boolean skipObserve = args.optBoolean("skip_observe", false);
            JSONObject obs = driver.navigateSync(url, skipObserve ? 1800 : 3800, !skipObserve);
            String dlNotice = awaitAndFormatDownloadNotice(dlBefore, skipObserve ? 0 : 250);
            if (skipObserve) {
                return new ToolExecResult(dlNotice + formatObservationWithActionHeader("NAVIGATE -> " + url, obs, null), false, null);
            }
            return new ToolExecResult(dlNotice + formatObservationWithActionHeader("NAVIGATE -> " + url, null, obs), false, null);
        }

        if ("click".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            if (!hasClickTarget(args)) {
                return new ToolExecResult("Error: browser click requires 'ref' (e.g. 'e1'), semantic 'text', 'selector', or ('x', 'y') coordinates.", false, null);
            }
            boolean skipObserve = args.optBoolean("skip_observe", false);
            JSONObject clickRes = dispatchClickTarget(driver, args);
            if (clickRes != null && !clickRes.optBoolean("ok", false)) {
                String errCode = clickRes.optString("error", "");
                if ("MISSING_SCREENSHOT".equals(errCode) || "STALE_SCREENSHOT".equals(errCode)
                    || "INVALID_COORDINATE".equals(errCode) || "INVALID_COORD_SPACE".equals(errCode)) {
                    JSONObject obs = skipObserve ? null : driver.observeSync(mController.isSomEnabled(), true, false);
                    return new ToolExecResult(
                        "Error: browser(action='click') coordinate error (" + errCode + "): "
                            + clickRes.optString("message", "Invalid coordinates")
                            + "\n\n" + formatObservationWithActionHeader("CLICK", clickRes, obs),
                        false,
                        null
                    );
                }
            }
            if (!skipObserve) {
                JSONObject eff = clickRes != null ? clickRes.optJSONObject("effect") : null;
                if (eff == null || !eff.optBoolean("changed", false)) {
                    Thread.sleep(40);
                }
            }
            long dlWait = (!skipObserve && shouldPollForDownloadAfterAction("click", args, clickRes, isTargetTabLoading(explicitTab))) ? 250L : 0L;
            String dlNotice = awaitAndFormatDownloadNotice(dlBefore, dlWait);
            JSONObject lastDialog = getRecentAutoDialogForTab(explicitTab);
            if (lastDialog != null && clickRes != null) {
                clickRes.put("last_dialog", lastDialog);
            }
            JSONObject obs = skipObserve ? null : driver.observeSync(mController.isSomEnabled(), true, false);
            return new ToolExecResult(dlNotice + formatObservationWithActionHeader("CLICK", clickRes, obs), false, null);
        }

        if ("upload".equals(action)) {
            return executeUploadAction(driver, args, explicitTab);
        }

        if ("fill".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            boolean skipObserve = args.optBoolean("skip_observe", false);
            String text = optFillTextArg(args);
            boolean clear = args.optBoolean("clear", true);
            boolean submit = args.optBoolean("submit", false);
            JSONObject targetOpts = new JSONObject();
            if (args.has("ref")) targetOpts.put("ref", args.optString("ref").trim());
            if (args.has("selector")) targetOpts.put("selector", args.optString("selector").trim());
            JSONObject fillRes = driver.fillSync(targetOpts, text, clear, submit);
            if (submit) {
                Thread.sleep(skipObserve ? 150 : 350);
            } else if (!skipObserve) {
                Thread.sleep(50);
            }
            JSONObject obs = skipObserve ? null : driver.observeSync(mController.isSomEnabled(), true, false);
            return new ToolExecResult(formatObservationWithActionHeader("FILL", fillRes, obs), false, null);
        }

        if ("select".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            boolean skipObserve = args.optBoolean("skip_observe", false);
            String ref = args.optString("ref", "").trim();
            String text = optFillTextArg(args);
            JSONObject selRes = driver.selectOptionSync(ref, text);
            if (!skipObserve) {
                Thread.sleep(80);
            }
            JSONObject obs = skipObserve ? null : driver.observeSync(mController.isSomEnabled(), true, false);
            return new ToolExecResult(formatObservationWithActionHeader("SELECT", selRes, obs), false, null);
        }

        if ("scroll".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            boolean skipObserve = args.optBoolean("skip_observe", false);
            String dir = args.optString("direction", "down");
            double amount = args.optDouble("amount", 0.75);
            String ref = args.optString("ref", null);
            if (ref != null && ref.isEmpty()) ref = null;
            JSONObject scrRes = driver.scrollSync(dir, amount, ref);
            if (!skipObserve) {
                Thread.sleep(100);
            }
            JSONObject obs = skipObserve ? null : driver.observeSync(mController.isSomEnabled(), true, false);
            return new ToolExecResult(formatObservationWithActionHeader("SCROLL " + dir, scrRes, obs), false, null);
        }

        if ("drag".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            if (!args.has("from_x") || !args.has("from_y") || !args.has("to_x") || !args.has("to_y")) {
                return new ToolExecResult("Error: browser(action='drag') requires from_x, from_y, to_x, to_y coordinates.", false, null);
            }
            boolean skipObserve = args.optBoolean("skip_observe", false);
            String coordSpace = args.optString("coord_space", "auto");
            boolean trusted = args.optBoolean("trusted", false);
            long durationMs = args.has("duration_ms")
                ? args.optLong("duration_ms", 750L)
                : (650L + Math.round(Math.random() * 250.0));
            JSONObject dragRes = driver.dragWithOptionsSync(
                args.optDouble("from_x", Double.NaN),
                args.optDouble("from_y", Double.NaN),
                args.optDouble("to_x", Double.NaN),
                args.optDouble("to_y", Double.NaN),
                coordSpace,
                durationMs,
                trusted
            );
            if (dragRes != null && !dragRes.optBoolean("ok", false)) {
                String errCode = dragRes.optString("error", "");
                if ("INVALID_COORDINATE".equals(errCode) || "MISSING_SCREENSHOT".equals(errCode)
                    || "STALE_SCREENSHOT".equals(errCode) || "INVALID_COORD_SPACE".equals(errCode)
                    || "NO_VIEW_DIMENSIONS".equals(errCode)) {
                    return new ToolExecResult("Error: drag coordinate error (" + errCode + "): " + dragRes.optString("message", errCode), false, null);
                }
            }
            JSONObject lastDialog = getRecentAutoDialogForTab(explicitTab);
            if (lastDialog != null && dragRes != null) {
                dragRes.put("last_dialog", lastDialog);
            }
            if (!skipObserve) {
                Thread.sleep(60);
            }
            JSONObject obs = skipObserve ? null : driver.observeSync(mController.isSomEnabled(), true, false);
            return new ToolExecResult(formatObservationWithActionHeader("DRAG", dragRes, obs), false, null);
        }

        if ("press".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            boolean skipObserve = args.optBoolean("skip_observe", false);
            String key = args.optString("key", "Enter");
            String ref = args.optString("ref", null);
            if (ref != null && ref.trim().isEmpty()) ref = null;
            JSONObject pressRes = driver.pressKeySync(key, ref);
            if (!skipObserve) {
                Thread.sleep(60);
            }
            JSONObject obs = skipObserve ? null : driver.observeSync(mController.isSomEnabled(), true, false);
            return new ToolExecResult(formatObservationWithActionHeader("PRESS " + key, pressRes, obs), false, null);
        }

        if ("batch".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            boolean skipObserve = args.optBoolean("skip_observe", false);
            JSONArray steps = args.optJSONArray("steps");
            if (steps == null || steps.length() == 0) {
                return new ToolExecResult("Error: browser(action='batch') requires a non-empty 'steps' array.", false, null);
            }
            if (steps.length() > 15) {
                return new ToolExecResult("Error: browser(action='batch') supports at most 15 steps per call.", false, null);
            }
            boolean continueOnError = args.optBoolean("continue_on_error", false);
            JSONArray receipts = new JSONArray();
            boolean allOk = true;
            for (int i = 0; i < steps.length(); i++) {
                JSONObject st = steps.optJSONObject(i);
                if (st == null) continue;
                String stAction = st.optString("action", "").toLowerCase(Locale.US).trim();
                JSONObject stepReceipt = executeBatchStep(driver, stAction, st, source, explicitTab);
                stepReceipt.put("step", i + 1);
                stepReceipt.put("action", stAction);
                receipts.put(stepReceipt);
                if (!stepReceipt.optBoolean("ok", false)) {
                    allOk = false;
                    if (!continueOnError) break;
                }
            }
            JSONObject batchSummary = new JSONObject();
            batchSummary.put("ok", allOk);
            batchSummary.put("executed", receipts.length());
            batchSummary.put("total", steps.length());
            batchSummary.put("steps", receipts);
            JSONObject obs = skipObserve ? null : driver.observeSync(mController.isSomEnabled(), true, false);
            return new ToolExecResult(formatObservationWithActionHeader("BATCH (" + receipts.length() + "/" + steps.length() + ")", batchSummary, obs), false, null);
        }

        if ("wait".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            String cond = args.optString("condition", "stable");
            String target = args.has("selector") ? args.optString("selector") : (args.has("text") ? args.optString("text") : null);
            long quietMs = args.optLong("quiet_ms", 300);
            long timeoutMs = args.optLong("timeout_ms", 5000);
            if ("ms".equalsIgnoreCase(cond) && args.has("ms")) {
                quietMs = args.optLong("ms", 1000);
            }
            JSONObject waitRes = driver.waitConditionSync(cond, target, quietMs, timeoutMs);
            boolean sat = waitRes.optBoolean("satisfied", false);
            String status = sat ? "✓ SATISFIED" : ("✗ " + waitRes.optString("error_code", "NOT_SATISFIED"));
            String title = "WAIT " + waitRes.optString("condition", cond).toUpperCase()
                + (target != null ? " (\"" + target + "\")" : "")
                + " " + status + " [" + waitRes.optLong("elapsed_ms", 0) + "ms]";
            JSONObject snapshot = waitRes.optJSONObject("snapshot");
            JSONObject receipt = new JSONObject(waitRes.toString());
            receipt.remove("snapshot");
            return new ToolExecResult(formatObservationWithActionHeader(title, receipt, snapshot), false, null);
        }

        if ("eval".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            String code = optEvalCodeArg(args);
            long timeout = args.optLong("timeout_ms", 10000);
            String raw = driver.evaluateJsAsync(code, timeout);
            JSONObject lastDialog = getRecentAutoDialogForTab(explicitTab);
            if (lastDialog != null) {
                if (raw != null && raw.trim().startsWith("{")) {
                    try {
                        JSONObject evalObj = new JSONObject(raw);
                        evalObj.put("last_dialog", lastDialog);
                        raw = evalObj.toString();
                    } catch (Exception ignored) {
                        raw = raw + "\nLastDialog: " + lastDialog.toString();
                    }
                } else {
                    raw = (raw != null ? raw : "") + "\nLastDialog: " + lastDialog.toString();
                }
            }
            long pollWait = shouldPollForDownloadAfterAction("eval", args, null, isTargetTabLoading(explicitTab)) ? 400L : 0L;
            String dlNotice = awaitAndFormatDownloadNotice(dlBefore, pollWait);
            return new ToolExecResult(dlNotice + "=== [BROWSER ACTION: EVAL] ===\n" + raw, false, null);
        }

        if ("dialogs".equals(action)) {
            if (mController == null) {
                return new ToolExecResult("Error: Browser controller unavailable", false, null);
            }
            BrowserController.TabSession targetTab = explicitTab != null ? explicitTab : mController.getTargetTab();
            boolean clear = args.optBoolean("clear", false);
            int limit = args.optInt("limit", 20);
            com.ziro.veil.gecko.VeilGeckoPromptHelper helper = mController.getGeckoPromptHelper();
            org.mozilla.geckoview.GeckoSession session = targetTab != null ? targetTab.geckoSession : null;
            List<com.ziro.veil.gecko.VeilGeckoPromptHelper.DialogEvent> events;
            if (helper == null) {
                events = Collections.emptyList();
            } else if (clear) {
                events = helper.consumeRecentDialogs(session, limit);
            } else {
                events = helper.getRecentDialogs(session, limit);
            }
            JSONArray arr = new JSONArray();
            long nowMs = System.currentTimeMillis();
            for (com.ziro.veil.gecko.VeilGeckoPromptHelper.DialogEvent ev : events) {
                JSONObject item = ev.toJson();
                item.put("age_ms", Math.max(0L, nowMs - ev.timestampMs));
                arr.put(item);
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("tab_id", targetTab != null ? targetTab.id : -1);
            res.put("cleared", clear);
            res.put("count", arr.length());
            res.put("dialogs", arr);
            return new ToolExecResult("=== [BROWSER ACTION: DIALOGS] ===\n" + res.toString(2), false, null);
        }

        if ("download".equals(action)) {
            String url = args.optString("url", "").trim();
            if (url.isEmpty() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
                return new ToolExecResult("Error: browser(action='download') requires a valid http/https 'url'.", false, null);
            }
            String customFileName = args.optString("file_name", "").trim();
            if (customFileName.isEmpty()) customFileName = null;
            if (source != ToolSource.AGENT_UI && isUserscriptDownloadTarget(url, customFileName)) {
                return new ToolExecResult("Error: downloading userscripts is not permitted through the MCP gateway.", false, null);
            }
            if (source != ToolSource.AGENT_UI) {
                try {
                    AcidHttp.REMOTE_FETCH_VALIDATOR.validate(new URL(url));
                } catch (Exception e) {
                    return new ToolExecResult("Error: blocked download URL through MCP gateway: " + e.getMessage(), false, null);
                }
            }
            if (mController == null) {
                return new ToolExecResult("Error: Browser controller unavailable", false, null);
            }
            String customUa = args.optString("user_agent", "").trim();
            if (customUa.isEmpty()) customUa = null;
            long contentLength = args.optLong("size", -1);

            String info = mController.requestDownload(url, customFileName, customUa, null, null, contentLength);
            return new ToolExecResult(
                "[DOWNLOAD SHEET OPENED] File: " + info
                + " — Native download confirmation dialog is now open on screen for the user to tap '立即下载' (Download Now) or '先收起' (Save for Later). Do NOT re-trigger this download.",
                false,
                null
            );
        }

        if ("set_mode".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            final int targetTabId = explicitTab != null ? explicitTab.id : args.optInt("tab_id", -1);
            final CountDownLatch latch = new CountDownLatch(1);
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (args.has("mode")) {
                            String m = args.optString("mode", "mobile").toLowerCase();
                            boolean desktop = "desktop".equals(m) || "pc".equals(m);
                            if (targetTabId > 0) {
                                mController.setDesktopModeForTab(targetTabId, desktop, true);
                            } else {
                                mController.setDesktopMode(desktop, true, true);
                            }
                        }
                        if (args.has("som")) {
                            mController.setSomEnabled(args.optBoolean("som", false));
                        }
                    } finally {
                        latch.countDown();
                    }
                }
            });
            latch.await(2000, TimeUnit.MILLISECONDS);
            Thread.sleep(600);
            JSONObject obs = driver.observeSync(mController.isSomEnabled(), true, false);
            return new ToolExecResult(formatObservationWithActionHeader("SET_MODE", null, obs), false, null);
        }

        if ("containers".equals(action)) {
            if (mController == null) {
                return new ToolExecResult("Error: Browser controller unavailable", false, null);
            }
            VeilContainerManager cm = mController.getContainerManager();
            List<VeilContainerManager.Container> containers = cm != null
                ? cm.listContainers()
                : Collections.<VeilContainerManager.Container>emptyList();
            List<BrowserController.TabSession> allTabs = mController.getTabs();
            VeilContainerManager.Container activeC = mController.getActiveContainer();
            StringBuilder sb = new StringBuilder("=== [BROWSER ACTION: CONTAINERS (" + containers.size() + ")] ===\n");
            for (int i = 0; i < containers.size(); i++) {
                VeilContainerManager.Container c = containers.get(i);
                int tabCount = 0;
                int geckoCount = 0;
                for (BrowserController.TabSession t : allTabs) {
                    if (c.id.equals(t.containerId)) {
                        tabCount++;
                        if (t.usingGecko) geckoCount++;
                    }
                }
                sb.append(activeC != null && c.id.equals(activeC.id) ? "* " : "  ")
                  .append("[container_id=").append(c.id).append("] ")
                  .append(c.label)
                  .append(c.isDefault() ? " [default]" : "")
                  .append(" | proxy=").append(c.hasProxy() ? c.maskedProxyDisplay() : "direct")
                  .append(" | tabs=").append(tabCount);
                if (tabCount > 0) {
                    sb.append(" (gecko=").append(geckoCount).append(")");
                }
                sb.append("\n");
            }
            return new ToolExecResult(sb.toString(), false, null);
        }

        if ("tabs".equals(action)) {
            final String sub = args.optString("tab_action", "list").toLowerCase(Locale.US).trim();
            final boolean hasExplicitUrl = args.has("url") && args.optString("url", "").trim().length() > 0;
            final boolean reuseExisting = args.optBoolean("reuse_existing", false);
            final String validatedNewTabUrl;
            if ("new".equals(sub)) {
                String rawNewUrl = args.optString("url", BrowserController.HOME_URL);
                if (rawNewUrl == null || rawNewUrl.trim().isEmpty() || BrowserController.HOME_URL.equalsIgnoreCase(rawNewUrl.trim())) {
                    validatedNewTabUrl = BrowserController.HOME_URL;
                } else {
                    validatedNewTabUrl = resolveAndValidateNavigationUrl(rawNewUrl);
                    if (validatedNewTabUrl == null) {
                        return new ToolExecResult(formatBlockedNavigationError(rawNewUrl), false, null);
                    }
                    if (source != ToolSource.AGENT_UI && isUserscriptDownloadTarget(validatedNewTabUrl, null)) {
                        return new ToolExecResult("Error: opening or installing .user.js URLs is only available from the in-app agent chat, not through the MCP gateway.", false, null);
                    }
                }
            } else {
                validatedNewTabUrl = BrowserController.HOME_URL;
            }
            final int explicitTabId = ("switch".equals(sub) || "close".equals(sub))
                ? args.optInt("tab_id", -1)
                : -1;
            if (("switch".equals(sub) || "close".equals(sub)) && explicitTabId <= 0) {
                return new ToolExecResult("Error: browser(action='tabs', tab_action='" + sub + "') requires an explicit positive 'tab_id'.", false, null);
            }
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            final String rawContainerId = args.optString("container_id", "").trim();
            final String requestedContainerId;
            if ("new".equals(sub) && !rawContainerId.isEmpty()) {
                VeilContainerManager cm = mController.getContainerManager();
                requestedContainerId = normalizeContainerIdArg(cm, rawContainerId);
                if (cm != null && !cm.hasContainer(requestedContainerId)) {
                    return new ToolExecResult("Error: CONTAINER_NOT_FOUND: container_id='" + requestedContainerId + "' does not exist. Call browser(action='containers') first.", false, null);
                }
            } else {
                requestedContainerId = rawContainerId;
            }
            final boolean hasBackgroundArg = args.has("background");
            final boolean requestedBackground = args.optBoolean("background", false);
            final boolean isAgentUi = (source == ToolSource.AGENT_UI);
            if (!isAgentUi
                && ("new".equals(sub) || "switch".equals(sub) || "close".equals(sub) || "cleanup_blanks".equals(sub))
                && mController.getAgentBoundTabId() > 0) {
                return new ToolExecResult("Error: modifying tabs via MCP is blocked while an in-app Agent session owns a bound tab.", false, null);
            }
            final int[] createdTabIdRef = new int[] { -1 };
            final int[] reusedTabIdRef = new int[] { -1 };
            final java.util.concurrent.atomic.AtomicReference<List<Integer>> cleanedTabIdsRef =
                new java.util.concurrent.atomic.AtomicReference<List<Integer>>(Collections.<Integer>emptyList());
            final Throwable[] mainErrorRef = new Throwable[] { null };
            final CountDownLatch latch = new CountDownLatch(1);
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    try {
                        boolean isWatching = isAgentUi
                            && mController.getActiveTab() != null
                            && mController.getActiveTab().id == mController.getAgentBoundTabId();

                        if ("new".equals(sub)) {
                            boolean switchToIt = hasBackgroundArg
                                ? !requestedBackground
                                : (!isAgentUi || isWatching);
                            String targetContainerId = !requestedContainerId.isEmpty()
                                ? requestedContainerId
                                : VeilContainerManager.DEFAULT_CONTAINER_ID;
                            if (reuseExisting) {
                                BrowserController.TabSession reusable = mController.findReusableTabInContainer(targetContainerId);
                                if (reusable != null) {
                                    reusedTabIdRef[0] = reusable.id;
                                    if (switchToIt) {
                                        mController.switchToTab(reusable.id);
                                    }
                                    if (hasExplicitUrl) {
                                        mController.loadUrlWithTab(reusable, validatedNewTabUrl, true);
                                    }
                                    if (isAgentUi) {
                                        mController.setAgentBoundTabId(reusable.id);
                                    }
                                    return;
                                }
                            }
                            BrowserController.TabSession created =
                                mController.openNewTabInContainerEager(validatedNewTabUrl, targetContainerId, switchToIt);
                            if (created != null) {
                                createdTabIdRef[0] = created.id;
                                if (isAgentUi) {
                                    mController.setAgentBoundTabId(created.id);
                                }
                            }
                        } else if ("switch".equals(sub)) {
                            if (!isAgentUi || isWatching) {
                                if (mController.switchToTab(explicitTabId) && isAgentUi) {
                                    mController.setAgentBoundTabId(explicitTabId);
                                }
                            } else if (mController.getTabById(explicitTabId) != null) {
                                mController.setAgentBoundTabId(explicitTabId);
                            }
                        } else if ("close".equals(sub)) {
                            mController.closeTab(explicitTabId);
                        } else if ("cleanup_blanks".equals(sub)) {
                            cleanedTabIdsRef.set(mController.cleanupBlankZombieTabs());
                        }
                    } catch (Throwable t) {
                        mainErrorRef[0] = t;
                    } finally {
                        latch.countDown();
                    }
                }
            });
            boolean finished = latch.await(2500, TimeUnit.MILLISECONDS);
            if (!finished) {
                return new ToolExecResult("Error: tabs(" + sub + ") timed out waiting for UI thread.", false, null);
            }
            if (mainErrorRef[0] != null) {
                String msg = mainErrorRef[0].getMessage();
                return new ToolExecResult("Error: tabs(" + sub + ") failed: " + (msg != null ? msg : mainErrorRef[0].getClass().getSimpleName()), false, null);
            }
            final boolean skipObserve = args.optBoolean("skip_observe", false);
            final int effectiveNewOrReusedId = createdTabIdRef[0] > 0 ? createdTabIdRef[0] : reusedTabIdRef[0];
            if ("new".equals(sub)) {
                BrowserController.TabSession targetOpTab = effectiveNewOrReusedId > 0
                    ? mController.getTabById(effectiveNewOrReusedId)
                    : null;
                boolean isExternalNewTab = !BrowserController.HOME_URL.equals(validatedNewTabUrl)
                    && !"about:blank".equalsIgnoreCase(validatedNewTabUrl);
                if (targetOpTab != null && isExternalNewTab && (createdTabIdRef[0] > 0 || hasExplicitUrl)) {
                    long sessionDeadline = System.currentTimeMillis() + 1000L;
                    while (targetOpTab.usingGecko
                        && !mController.isGeckoSessionOpenSync(targetOpTab)
                        && System.currentTimeMillis() < sessionDeadline) {
                        Thread.sleep(50);
                    }
                    if (!skipObserve) {
                        long loadDeadline = System.currentTimeMillis() + 1800L;
                        while (targetOpTab.isLoading && System.currentTimeMillis() < loadDeadline) {
                            Thread.sleep(80);
                        }
                        if (targetOpTab.usingGecko && BrowserController.HOME_URL.equals(targetOpTab.url)) {
                            Thread.sleep(150);
                        }
                    }
                } else {
                    Thread.sleep(skipObserve ? 50 : 120);
                }
            } else if ("switch".equals(sub)) {
                Thread.sleep(skipObserve ? 50 : 120);
            }

            StringBuilder sb = new StringBuilder("=== [BROWSER ACTION: TABS (" + sub.toUpperCase() + ")] ===\n");
            if ("new".equals(sub) && effectiveNewOrReusedId > 0) {
                BrowserController.TabSession opTab = mController.getTabById(effectiveNewOrReusedId);
                if (opTab != null) {
                    sb.append(reusedTabIdRef[0] > 0 ? "Reused: tab_id=" : "Created: tab_id=").append(opTab.id)
                      .append(" | container_id=").append(opTab.containerId)
                      .append(" | engine=").append(resolveTabEngineLabel(opTab))
                      .append(" | background=").append(mController.getActiveTab() == null || mController.getActiveTab().id != opTab.id)
                      .append("\n");
                }
            } else if ("cleanup_blanks".equals(sub)) {
                List<Integer> cleaned = cleanedTabIdsRef.get();
                sb.append("Cleaned blank zombie tabs: count=").append(cleaned != null ? cleaned.size() : 0);
                if (cleaned != null && !cleaned.isEmpty()) {
                    sb.append(" | tab_ids=").append(cleaned.toString());
                }
                sb.append("\n");
            }
            List<BrowserController.TabSession> tabs = mController.getTabs();
            BrowserController.TabSession active = mController.getActiveTab();
            int boundId = mController.getAgentBoundTabId();
            for (BrowserController.TabSession t : tabs) {
                VeilContainerManager.Container tc = mController.getContainerForTab(t);
                String cName = tc != null ? tc.label : t.containerId;
                sb.append(active != null && active.id == t.id ? "* " : "  ")
                  .append("[tab_id=").append(t.id).append("] ")
                  .append("[container=").append(t.containerId).append(" (").append(cName).append(")] ")
                  .append("[engine=").append(resolveTabEngineLabel(t)).append("]")
                  .append(boundId == t.id ? " [bound]" : "")
                  .append(t.isLoading ? " [loading]" : "")
                  .append(" ")
                  .append(t.title).append(" (").append(t.url).append(")\n");
            }
            if (skipObserve && ("new".equals(sub) || "switch".equals(sub) || "cleanup_blanks".equals(sub))) {
                JSONObject tabReceipt = new JSONObject();
                tabReceipt.put("ok", true);
                tabReceipt.put("tab_action", sub);
                if (effectiveNewOrReusedId > 0) {
                    tabReceipt.put("tab_id", effectiveNewOrReusedId);
                    tabReceipt.put("reused", reusedTabIdRef[0] > 0);
                } else if (explicitTabId > 0) {
                    tabReceipt.put("tab_id", explicitTabId);
                }
                if ("cleanup_blanks".equals(sub)) {
                    List<Integer> cleaned = cleanedTabIdsRef.get();
                    tabReceipt.put("cleaned_count", cleaned != null ? cleaned.size() : 0);
                }
                sb.append("Receipt: ").append(tabReceipt.toString()).append("\n");
            } else if ("list".equals(sub) && driver.isTargetTabCongested()) {
                sb.append("\n[Target tab renderer is currently busy; skipped inline DOM snapshot]");
            } else if ("new".equals(sub) && effectiveNewOrReusedId > 0) {
                BrowserController.TabSession opTab = mController.getTabById(effectiveNewOrReusedId);
                if (opTab != null) {
                    driver.setTargetTabOverride(opTab);
                    try {
                        JSONObject obs = driver.observeSync(mController.isSomEnabled(), true, false);
                        sb.append("\n").append(obs.optString("compactText", ""));
                    } finally {
                        driver.clearTargetTabOverride();
                    }
                }
            } else {
                JSONObject obs = driver.observeSync(mController.isSomEnabled(), true, false);
                sb.append("\n").append(obs.optString("compactText", ""));
            }
            return new ToolExecResult(sb.toString(), false, null);
        }

        if ("back".equals(action) || "reload".equals(action)) {
            if (driver == null || mController == null) {
                return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
            }
            final boolean isBack = "back".equals(action);
            final boolean[] actedRef = new boolean[] { false };
            final CountDownLatch latch = new CountDownLatch(1);
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    try {
                        BrowserController.TabSession tab = explicitTab != null ? explicitTab : mController.getTargetTab();
                        if (tab != null) {
                            actedRef[0] = isBack ? mController.goBackInTab(tab) : mController.reloadTab(tab);
                        }
                    } finally {
                        latch.countDown();
                    }
                }
            });
            latch.await(2000, TimeUnit.MILLISECONDS);
            Thread.sleep(500);
            JSONObject receipt = new JSONObject();
            receipt.put("ok", actedRef[0]);
            if (!actedRef[0] && isBack) {
                receipt.put("reason", "CANNOT_GO_BACK");
            }
            JSONObject obs = driver.observeSync(mController.isSomEnabled(), true, false);
            return new ToolExecResult(formatObservationWithActionHeader(action.toUpperCase(), receipt, obs), false, null);
        }

        if ("request_takeover".equals(action)) {
            if (source != ToolSource.AGENT_UI) {
                return new ToolExecResult("Error: request_takeover is only permitted from the in-app agent chat, not through the MCP gateway.", false, null);
            }
            if (mController == null) {
                return new ToolExecResult("Error: Browser controller unavailable", false, null);
            }
            final String reason = args.optString("reason", "需要人工协助完成当前页面操作（如登录或验证码）");
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    mController.setControlMode(AgentOverlayView.MODE_TAKEOVER_REQUESTED, reason);
                }
            });
            return new ToolExecResult(
                "[HUMAN TAKEOVER REQUESTED] Automation paused. Reason: " + reason,
                true,
                reason
            );
        }

        return new ToolExecResult("Error: Unknown browser action: " + action, false, null);
    }

    public static String optFillTextArg(JSONObject obj) {
        if (obj == null) return "";
        if (obj.has("text") && !obj.isNull("text")) {
            String t = obj.optString("text", "");
            if (!t.isEmpty() || !obj.has("value") || obj.isNull("value")) {
                return t;
            }
        }
        if (obj.has("value") && !obj.isNull("value")) {
            return obj.optString("value", "");
        }
        return "";
    }

    public static String optEvalCodeArg(JSONObject obj) {
        if (obj == null) return "";
        if (obj.has("code") && !obj.isNull("code")) {
            String c = obj.optString("code", "");
            if (!c.isEmpty()) return c;
        }
        if (obj.has("script") && !obj.isNull("script")) {
            String s = obj.optString("script", "");
            if (!s.isEmpty()) return s;
        }
        if (obj.has("expression") && !obj.isNull("expression")) {
            String e = obj.optString("expression", "");
            if (!e.isEmpty()) return e;
        }
        return "";
    }

    private static boolean hasClickTarget(JSONObject args) {
        if (args == null) return false;
        return (args.has("x") && args.has("y"))
            || args.has("ref")
            || args.has("text")
            || args.has("selector");
    }

    public static boolean shouldMarkTabAutomated(String action) {
        if (action == null) return false;
        return "eval".equals(action)
            || "click".equals(action)
            || "fill".equals(action)
            || "drag".equals(action)
            || "observe".equals(action)
            || "read".equals(action)
            || "navigate".equals(action)
            || "select".equals(action)
            || "scroll".equals(action)
            || "press".equals(action)
            || "batch".equals(action)
            || "wait".equals(action)
            || "upload".equals(action)
            || "screenshot".equals(action)
            || "back".equals(action)
            || "reload".equals(action);
    }

    public static JSONObject buildLastDialogJson(
        com.ziro.veil.gecko.VeilGeckoPromptHelper.DialogEvent ev,
        long nowMs,
        long maxAgeMs
    ) {
        if (ev == null || !ev.autoHandled) {
            return null;
        }
        long ageMs = Math.max(0L, nowMs - ev.timestampMs);
        if (ageMs > maxAgeMs) {
            return null;
        }
        JSONObject obj = new JSONObject();
        try {
            obj.put("type", ev.type);
            obj.put("title", ev.title);
            obj.put("message", ev.message);
            obj.put("action", ev.action);
            obj.put("auto_handled", ev.autoHandled);
            obj.put("age_ms", ageMs);
        } catch (Exception ignored) {}
        return obj;
    }

    private JSONObject getRecentAutoDialogForTab(BrowserController.TabSession explicitTab) {
        if (mController == null) return null;
        com.ziro.veil.gecko.VeilGeckoPromptHelper helper = mController.getGeckoPromptHelper();
        if (helper == null) return null;
        BrowserController.TabSession target = explicitTab != null ? explicitTab : mController.getTargetTab();
        if (target == null || target.geckoSession == null) return null;
        return buildLastDialogJson(
            helper.getLastDialog(target.geckoSession),
            System.currentTimeMillis(),
            60_000L
        );
    }

    private JSONObject dispatchClickTarget(WebAutomationDriver driver, JSONObject args) throws Exception {
        if (args.has("x") && args.has("y")) {
            double rawX = args.optDouble("x", Double.NaN);
            double rawY = args.optDouble("y", Double.NaN);
            String coordSpace = args.optString("coord_space", "auto");
            ScreenshotCaptureHelper.ResolvedPoint resolved = "css".equalsIgnoreCase(coordSpace.trim())
                ? driver.resolveCssCoordinatesSync(rawX, rawY)
                : driver.resolveClickCoordinates(rawX, rawY, coordSpace);
            if (!resolved.ok) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", resolved.errorCode);
                err.put("message", resolved.errorMessage);
                return err;
            }
            JSONObject res = driver.clickCoordinateSync(resolved.viewX, resolved.viewY);
            if (res != null) {
                res.put("coordSpace", resolved.coordSpaceUsed);
                res.put("inputX", rawX);
                res.put("inputY", rawY);
            }
            return res;
        }
        JSONObject targetOpts = new JSONObject();
        if (args.has("ref")) targetOpts.put("ref", args.optString("ref").trim());
        if (args.has("text")) targetOpts.put("text", args.optString("text").trim());
        if (args.has("selector")) targetOpts.put("selector", args.optString("selector").trim());
        if (args.has("exact")) targetOpts.put("exact", args.optBoolean("exact", false));
        return driver.clickTargetSync(targetOpts, true);
    }

    private static List<String> collectUploadPaths(JSONObject args) {
        List<String> paths = new ArrayList<String>();
        if (args == null) return paths;
        JSONArray arr = args.optJSONArray("file_paths");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                paths.add(arr.optString(i, ""));
            }
        }
        if (args.has("file_path")) {
            String single = args.optString("file_path", "");
            if (!single.trim().isEmpty() || paths.isEmpty()) {
                paths.add(single);
            }
        }
        return paths;
    }

    private JSONObject executeBatchStep(
        WebAutomationDriver driver,
        String stAction,
        JSONObject st,
        ToolSource source,
        final BrowserController.TabSession explicitTab
    ) {
        JSONObject out = new JSONObject();
        try {
            if ("navigate".equals(stAction)) {
                String rawUrl = st.optString("url", "");
                String url = resolveAndValidateNavigationUrl(rawUrl);
                if (url == null) {
                    out.put("ok", false);
                    out.put("error", "BLOCKED_URL");
                    return out;
                }
                if (source != ToolSource.AGENT_UI && isUserscriptDownloadTarget(url, null)) {
                    out.put("ok", false);
                    out.put("error", "MCP_USERSCRIPT_BLOCKED");
                    return out;
                }
                return driver.navigateSync(url, st.optLong("timeout_ms", 3500L), false);
            }
            if ("click".equals(stAction)) {
                if (!hasClickTarget(st)) {
                    out.put("ok", false);
                    out.put("error", "MISSING_CLICK_TARGET");
                    return out;
                }
                JSONObject res = dispatchClickTarget(driver, st);
                JSONObject eff = res != null ? res.optJSONObject("effect") : null;
                if (eff == null || !eff.optBoolean("changed", false)) {
                    Thread.sleep(30);
                }
                return cleanReceipt(res);
            }
            if ("fill".equals(stAction)) {
                JSONObject targetOpts = new JSONObject();
                if (st.has("ref")) targetOpts.put("ref", st.optString("ref").trim());
                if (st.has("selector")) targetOpts.put("selector", st.optString("selector").trim());
                boolean submit = st.optBoolean("submit", false);
                JSONObject res = driver.fillSync(targetOpts, optFillTextArg(st), st.optBoolean("clear", true), submit);
                if (submit) {
                    Thread.sleep(220);
                }
                return cleanReceipt(res);
            }
            if ("select".equals(stAction)) {
                JSONObject res = driver.selectOptionSync(st.optString("ref", "").trim(), optFillTextArg(st));
                Thread.sleep(40);
                return cleanReceipt(res);
            }
            if ("scroll".equals(stAction)) {
                String ref = st.optString("ref", null);
                if (ref != null && ref.isEmpty()) ref = null;
                JSONObject res = driver.scrollSync(st.optString("direction", "down"), st.optDouble("amount", 0.75), ref);
                Thread.sleep(50);
                return cleanReceipt(res);
            }
            if ("press".equals(stAction)) {
                String ref = st.optString("ref", null);
                if (ref != null && ref.trim().isEmpty()) ref = null;
                JSONObject res = driver.pressKeySync(st.optString("key", "Enter"), ref);
                Thread.sleep(40);
                return cleanReceipt(res);
            }
            if ("wait".equals(stAction)) {
                String cond = st.optString("condition", "stable");
                String tgt = st.has("selector") ? st.optString("selector") : (st.has("text") ? st.optString("text") : null);
                long qMs = "ms".equalsIgnoreCase(cond) && st.has("ms") ? st.optLong("ms", 1000L) : st.optLong("quiet_ms", 300L);
                JSONObject res = driver.waitConditionSync(cond, tgt, qMs, st.optLong("timeout_ms", 5000L), false);
                return cleanReceipt(res);
            }
            if ("eval".equals(stAction)) {
                String raw = driver.evaluateJsAsync(optEvalCodeArg(st), st.optLong("timeout_ms", 6000L));
                try {
                    return new JSONObject(raw);
                } catch (Exception e) {
                    out.put("ok", false);
                    out.put("raw", raw);
                    return out;
                }
            }
            if ("back".equals(stAction) || "reload".equals(stAction)) {
                final boolean isBack = "back".equals(stAction);
                final boolean[] okRef = new boolean[] { false };
                final CountDownLatch latch = new CountDownLatch(1);
                runOnMain(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            BrowserController.TabSession t = explicitTab != null ? explicitTab : mController.getTargetTab();
                            if (t != null) {
                                okRef[0] = isBack ? mController.goBackInTab(t) : mController.reloadTab(t);
                            }
                        } finally {
                            latch.countDown();
                        }
                    }
                });
                latch.await(2000, TimeUnit.MILLISECONDS);
                Thread.sleep(350);
                out.put("ok", okRef[0]);
                return out;
            }
            out.put("ok", false);
            out.put("error", "UNSUPPORTED_BATCH_ACTION: " + stAction);
            return out;
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
            return out;
        }
    }

    private ToolExecResult executeUploadAction(WebAutomationDriver driver, JSONObject args, BrowserController.TabSession explicitTab) throws Exception {
        if (!hasClickTarget(args)) {
            return new ToolExecResult(
                "Error: browser(action='upload') requires 'ref' (e.g. 'e1'), semantic 'text', 'selector', or ('x', 'y') coordinates to click the upload button/input.",
                false,
                null
            );
        }
        List<String> rawPaths = collectUploadPaths(args);
        AgentUploadManager.UploadResolution resolution = AgentUploadManager.resolveUploadFiles(mWorkspaceDir, rawPaths);
        if (!resolution.ok) {
            return new ToolExecResult("Error: " + resolution.errorMessage, false, null);
        }

        if (driver == null || mController == null) {
            return new ToolExecResult("Error: Browser controller or automation driver unavailable", false, null);
        }
        BrowserController.TabSession targetTab = explicitTab != null ? explicitTab : mController.getTargetTab();
        if (targetTab == null || targetTab.id <= 0 || (!targetTab.usingGecko && targetTab.webView == null)) {
            return new ToolExecResult("Error: NO_TARGET_TAB: No active or bound browser tab available for upload.", false, null);
        }
        if (targetTab.usingGecko) {
            return new ToolExecResult("Error: UPLOAD_UNSUPPORTED_ON_GECKO: File upload chooser interception is currently supported on WebView tabs.", false, null);
        }
        AgentUploadManager uploadManager = mController.getUploadManager();
        if (uploadManager == null) {
            return new ToolExecResult("Error: Upload manager unavailable", false, null);
        }

        AgentUploadManager.ArmedUpload slot = uploadManager.arm(targetTab.id, resolution.files);
        try {
            JSONObject clickRes = dispatchClickTarget(driver, args);
            if (clickRes == null || !clickRes.optBoolean("ok", false)) {
                String clickErr = clickRes != null ? clickRes.optString("error", "Click target failed") : "Click target failed";
                JSONObject obs = driver.observeSync(mController.isSomEnabled(), true, false);
                return new ToolExecResult(
                    "Error: browser(action='upload') failed to click upload target: " + clickErr
                        + "\n\n" + formatObservationWithActionHeader("UPLOAD_FAILED", clickRes, obs),
                    false,
                    null
                );
            }

            AgentUploadManager.ConsumeResult consumeRes = uploadManager.awaitCompletion(slot, 2500L);
            if (!consumeRes.triggered) {
                JSONObject failReceipt = new JSONObject();
                failReceipt.put("ok", false);
                failReceipt.put("error", consumeRes.errorCode);
                failReceipt.put("message", consumeRes.errorMessage);
                failReceipt.put("targetTabActive", mController.isTargetTabActive());
                JSONObject obs = driver.observeSync(mController.isSomEnabled(), true, false);
                String tabHint = !mController.isTargetTabActive()
                    ? " Note: target tab is not in foreground, so WebView may block synthetic clicks without a user gesture."
                    : "";
                return new ToolExecResult(
                    "Error: browser(action='upload') did not trigger a webpage file chooser ("
                        + consumeRes.errorCode + "): " + consumeRes.errorMessage + tabHint
                        + "\n\n" + formatObservationWithActionHeader("UPLOAD_FAILED", failReceipt, obs),
                    false,
                    null
                );
            }
            if (!consumeRes.accepted) {
                JSONObject failReceipt = new JSONObject();
                failReceipt.put("ok", false);
                failReceipt.put("error", consumeRes.errorCode);
                failReceipt.put("message", consumeRes.errorMessage);
                JSONObject obs = driver.observeSync(mController.isSomEnabled(), true, false);
                return new ToolExecResult(
                    "Error: browser(action='upload') rejected by webpage file input ("
                        + consumeRes.errorCode + "): " + consumeRes.errorMessage
                        + "\n\n" + formatObservationWithActionHeader("UPLOAD_FAILED", failReceipt, obs),
                    false,
                    null
                );
            }

            Thread.sleep(450); // Allow page change handler / multipart upload initiation to settle
            JSONObject uploadReceipt = new JSONObject();
            uploadReceipt.put("ok", true);
            uploadReceipt.put("uploaded", true);
            uploadReceipt.put("count", consumeRes.fileNames.size());
            JSONArray uploadedArr = new JSONArray();
            for (String fn : consumeRes.fileNames) {
                uploadedArr.put(fn);
            }
            uploadReceipt.put("files", uploadedArr);
            uploadReceipt.put("multipleAllowed", consumeRes.multipleAllowed);
            JSONObject obs = driver.observeSync(mController.isSomEnabled(), true, false);
            return new ToolExecResult(formatObservationWithActionHeader("UPLOAD", uploadReceipt, obs), false, null);
        } finally {
            uploadManager.disarm(slot);
        }
    }

    public static String resolveTabEngineLabel(BrowserController.TabSession tab) {
        if (tab == null) return "unknown";
        if (tab.usingGecko) return "gecko";
        String u = tab.url != null ? tab.url.trim() : "";
        if (u.isEmpty() || "about:blank".equalsIgnoreCase(u)
            || BrowserController.isHomeUrl(u, BrowserController.HOME_URL)) {
            return "internal-home";
        }
        if (tab.pendingLazyLoad && (u.startsWith("http://") || u.startsWith("https://"))) {
            return "gecko-lazy";
        }
        return "webview";
    }

    private JSONObject cleanReceipt(JSONObject r) {
        if (r == null) return null;
        try {
            JSONObject c = new JSONObject(r.toString());
            c.remove("strategy");
            c.remove("viewX");
            c.remove("viewY");
            c.remove("revisionBefore");
            c.remove("revisionAfter");
            c.remove("wait_satisfied");
            c.remove("checks");
            c.remove("target");
            if (c.optBoolean("satisfied", false)) {
                c.remove("last_check");
                c.remove("quiet_ms");
                c.remove("timeout_ms");
            }
            if (c.has("value")) {
                String v = c.optString("value", "");
                if (v.length() > 80) {
                    c.put("value", v.substring(0, 60) + "... (" + v.length() + " chars)");
                }
            }
            if (c.has("hit") && c.optJSONObject("hit") != null) {
                JSONObject hit = c.optJSONObject("hit");
                hit.remove("rect");
            }
            return c;
        } catch (Exception e) {
            return r;
        }
    }

    private String formatObservationWithActionHeader(String actionTitle, JSONObject receipt, JSONObject obs) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== [BROWSER ACTION: ").append(actionTitle).append("] ===\n");
        if (receipt != null) {
            JSONObject cleaned = cleanReceipt(receipt);
            sb.append("Receipt: ").append(cleaned.toString()).append("\n");
        }
        if (obs != null) {
            String compact = obs.optString("compactText", "");
            if (!compact.isEmpty()) {
                sb.append(compact);
            } else {
                sb.append(obs.toString());
            }
        }
        return sb.toString();
    }

    // =========================================================================
    // 2. Sandbox File Tools: read, write, edit
    // =========================================================================

    /**
     * Validates and normalizes a navigation/new-tab URL against the workspace sandbox.
     * Returns the normalized URL string, or {@code null} if the URL attempts to escape
     * the workspace via {@code file://}, {@code workspace://}, or {@code content://}.
     */
    public String resolveAndValidateNavigationUrl(String rawUrl) {
        if (rawUrl == null) return "";
        String url = rawUrl.trim();
        if (url.isEmpty()) return "";
        String lower = url.toLowerCase(Locale.US);

        if (lower.startsWith("workspace://")) {
            File f = resolveSandboxFile(url.substring("workspace://".length()));
            if (f == null) return null;
            return "file://" + f.getAbsolutePath();
        }
        if (lower.startsWith("content:") || lower.startsWith("intent:")
            || lower.startsWith("javascript:") || lower.startsWith("data:")
            || lower.startsWith("vbscript:")) {
            return null;
        }
        if (lower.startsWith("file:")) {
            String localPath = lower.startsWith("file://")
                ? url.substring("file://".length())
                : url.substring("file:".length());
            int qIdx = localPath.indexOf('?');
            if (qIdx >= 0) localPath = localPath.substring(0, qIdx);
            int hIdx = localPath.indexOf('#');
            if (hIdx >= 0) localPath = localPath.substring(0, hIdx);
            try {
                localPath = java.net.URLDecoder.decode(localPath, "UTF-8");
            } catch (Exception ignored) {}
            if (localPath.indexOf('\0') >= 0 || localPath.indexOf('\\') >= 0) {
                return null;
            }
            if (localPath.startsWith("/android_asset/") || localPath.startsWith("/android_res/")) {
                String[] segs = localPath.split("/");
                for (String seg : segs) {
                    if ("..".equals(seg) || ".".equals(seg)) {
                        return null;
                    }
                }
                return "file://" + localPath;
            }
            File f = resolveSandboxFile(localPath);
            if (f == null) return null;
            return "file://" + f.getAbsolutePath();
        }
        if (!url.contains("://") && !lower.startsWith("about:") && !lower.startsWith("javascript:")) {
            File possibleLocal = resolveSandboxFile(url);
            if (possibleLocal != null && possibleLocal.exists() && possibleLocal.isFile()) {
                return "file://" + possibleLocal.getAbsolutePath();
            }
        }
        return url;
    }

    public File resolveSandboxFile(String rawPath) {
        if (rawPath == null || rawPath.trim().isEmpty()) {
            return mWorkspaceDir;
        }
        String p = rawPath.trim();
        File f = p.startsWith("/") ? new File(p) : new File(mWorkspaceDir, p);
        try {
            File targetCanon = f.getCanonicalFile();
            File wsCanon = mWorkspaceDir.getCanonicalFile();
            String wsPath = wsCanon.getPath();
            String targetPath = targetCanon.getPath();
            if (targetPath.equals(wsPath) || targetPath.startsWith(wsPath + File.separator)) {
                return targetCanon;
            }
            return null; // Path traversal detected
        } catch (Exception e) {
            return null;
        }
    }

    private String executeReadTool(JSONObject args) {
        String pathStr = args.optString("file_path", "");
        int offset = Math.max(1, args.optInt("offset", 1));
        int limit = Math.max(1, Math.min(2000, args.optInt("limit", 200)));

        File f = resolveSandboxFile(pathStr);
        if (f == null) {
            return "Error: Access denied: path escapes sandbox workspace (" + pathStr + ")";
        }
        if (f.exists() && f.isDirectory() && isInsideSkills(f) && mController != null && mController.getSkillManager() != null) {
            File resolved = mController.getSkillManager().resolveSkillFile(pathStr);
            if (resolved != null && resolved.exists() && resolved.isFile()) {
                f = resolved;
            }
        }
        if (!f.exists() || !f.isFile()) {
            return "Error: File not found: " + f.getAbsolutePath();
        }
        if (AgentAttachmentHelper.isBinaryFile(f)) {
            return "Error: Binary file cannot be read as UTF-8 text (" + f.getName() + ", "
                + AgentAttachmentHelper.formatFileSize(f.length())
                + "). Inspect it with `bash` or upload it onto a webpage via `browser(action='upload')`.";
        }
        try {
            String content = AcidIo.readFileUtf8(f);
            String[] lines = content.split("\n", -1);
            StringBuilder sb = new StringBuilder();
            sb.append("File: ").append(f.getAbsolutePath())
              .append(" (Total lines: ").append(lines.length).append(")\n");
            int startIdx = Math.min(offset - 1, lines.length);
            int endIdx = Math.min(startIdx + limit, lines.length);
            for (int i = startIdx; i < endIdx; i++) {
                sb.append(i + 1).append(": ").append(lines[i]).append("\n");
            }
            if (endIdx < lines.length) {
                sb.append("\n(Showing lines ").append(startIdx + 1).append("-").append(endIdx)
                  .append(" of ").append(lines.length).append(". Use offset=").append(endIdx + 1)
                  .append(" to continue.)\n");
            } else if (isInsideSkills(f) && mController != null && mController.getSkillManager() != null) {
                SkillManager.SkillMeta meta = mController.getSkillManager().findSkillMetaForFile(f);
                if (meta != null && meta.isDirectoryPackage && !meta.companionFiles.isEmpty()) {
                    File entryFile = mController.getSkillManager().resolveSkillFile(meta.fileName);
                    if (entryFile != null && entryFile.getAbsolutePath().equals(f.getAbsolutePath())) {
                        sb.append("\n[Skill Package Companion Files in skills/").append(meta.packageDirName).append("/]\n");
                        for (String comp : meta.companionFiles) {
                            sb.append("- skills/").append(meta.packageDirName).append("/").append(comp).append("\n");
                        }
                        sb.append("(Use `read` to inspect companion reference docs or `bash` to run bundled scripts.)\n");
                    }
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return "Error: reading file: " + e.getMessage();
        }
    }

    private String executeWriteTool(JSONObject args, ToolSource source) {
        String pathStr = args.optString("file_path", "");
        String content = args.optString("content", "");
        if (pathStr.trim().isEmpty()) {
            return "Error: file_path is required.";
        }
        File f = resolveSandboxFile(pathStr);
        if (f == null) {
            return "Error: Access denied: path escapes sandbox workspace (" + pathStr + ")";
        }
        String mcpPermErr = checkMcpWritePermission(f, source, "writing");
        if (mcpPermErr != null) {
            return mcpPermErr;
        }

        // Writing into userscripts/ is an install, not a plain write: it must go through
        // validation so a script without @match cannot silently end up running everywhere.
        if (isInsideUserscripts(f)) {
            return installUserscriptFromTool(f, content, false);
        }

        try {
            AcidIo.writeFileUtf8(f, content);
            log("[WRITE] Saved " + f.getName() + " (" + content.length() + " chars)");
            notifyWorkspaceFileMutated(f);
            return "Successfully wrote " + content.length() + " characters to " + f.getAbsolutePath() +
                " (Accessible in browser via: file://" + f.getAbsolutePath() + ")";
        } catch (Exception e) {
            return "Error: writing file: " + e.getMessage();
        }
    }

    private String installUserscriptFromTool(File requestedFile, String content, boolean isEdit) {
        File userscriptsDir = (mController != null && mController.getUserscriptManager() != null)
            ? mController.getUserscriptManager().getUserscriptsDir()
            : new File(mWorkspaceDir, "userscripts");
        String safeName = UserscriptManager.safeFileName(requestedFile.getName());
        File actualFile = new File(userscriptsDir, safeName);

        if (mController != null && mController.getUserscriptManager() != null) {
            String error = mController.installUserscript(requestedFile.getName(), content);
            if (error != null) {
                return "Error: " + error;
            }
        } else {
            if (content == null || content.trim().isEmpty()) {
                return "Error: 脚本内容为空";
            }
            if (content.length() > UserscriptManager.MAX_SCRIPT_BYTES) {
                return "Error: 脚本超过 " + (UserscriptManager.MAX_SCRIPT_BYTES / (1024 * 1024)) + " MB 上限";
            }
            UserscriptMeta checkMeta = UserscriptMeta.parse(requestedFile.getName(), content);
            if (!checkMeta.hasMetadata) {
                return "Error: 缺少 ==UserScript== 元数据块，无法确定生效范围";
            }
            if (checkMeta.matches.isEmpty() && checkMeta.includes.isEmpty()) {
                return "Error: 缺少 @match 或 @include，无法确定生效范围";
            }
            if (!AcidIo.writeFileUtf8Safe(actualFile, content)) {
                return "Error: 写入文件失败: " + actualFile.getAbsolutePath();
            }
        }

        UserscriptMeta meta = UserscriptMeta.parse(safeName, content);
        if (isEdit) {
            log("[EDIT] Updated userscript " + safeName);
            return "Successfully edited userscript \"" + meta.name + "\" at " + actualFile.getAbsolutePath();
        }
        return "Installed userscript \"" + meta.name + "\"\n"
            + "Scope: " + meta.describeScope() + "\n"
            + "Run at: " + meta.runAt + "\n"
            + "File: " + actualFile.getAbsolutePath() + "\n\n"
            + "The script is now managed in the browser menu (功能 -> 脚本管理). "
            + (meta.enabled ? "It is enabled and will run on matching pages." : "It is marked as pending/disabled until the user enables it.");
    }

    private void notifyWorkspaceFileMutated(final File f) {
        if (f == null) return;
        if (isInsideUserscripts(f)) {
            if (mController != null && mController.getUserscriptManager() != null) {
                mController.getUserscriptManager().invalidateCache();
            }
            log("[USERSCRIPTS] Invalidated userscript cache after updating " + f.getName());
            return;
        }
        if (isInsideAdBlock(f)) {
            if (mController != null && mController.getContext() != null) {
                AdBlockManager.getInstance(mController.getContext()).reloadCustomRules();
            }
            log("[ADBLOCK] Reloaded custom adblock rules from " + f.getName());
            return;
        }
        if (isInsideSkills(f)) {
            if (mController != null && mController.getSkillManager() != null) {
                mController.getSkillManager().notifyExternalMutation();
            }
            log("[SKILLS] Reloaded skills catalog after updating " + f.getName());
            return;
        }
        if (mController == null) return;
        final BrowserDataStore store = mController.getDataStore();
        if (store == null) return;
        String name = f.getName();
        if ("settings.json".equals(name)) {
            final boolean hasListener = store.hasSettingsChangedListener();
            final boolean reloaded = store.reloadFromJsonFile(true);
            if (reloaded) {
                if (!hasListener) {
                    runOnMain(new Runnable() {
                        @Override
                        public void run() {
                            mController.applySettingsHotReload();
                        }
                    });
                }
                log("[SETTINGS] Live hot-reloaded browser settings from settings.json");
            }
        } else if ("bookmarks.json".equals(name)) {
            if (store.reloadBookmarksFromJsonFile(true)) {
                log("[BOOKMARKS] Live hot-reloaded bookmarks from bookmarks.json");
            }
        } else if ("history.json".equals(name)) {
            if (store.reloadHistoryFromJsonFile(true)) {
                log("[HISTORY] Live hot-reloaded history from history.json");
            }
        }
    }

    private static String formatBlockedNavigationError(String rawUrl) {
        String lower = rawUrl != null ? rawUrl.trim().toLowerCase(Locale.US) : "";
        if (lower.startsWith("workspace://")) {
            return "Error: Access denied: path escapes sandbox workspace (" + rawUrl + ")";
        }
        if (lower.startsWith("file:")) {
            return "Error: Access denied: file:// URL escapes sandbox workspace (" + rawUrl + ")";
        }
        return "Error: Access denied: unsafe or disallowed URL scheme (" + rawUrl + ")";
    }

    private static String decodeUrlSafely(String s) {
        if (s == null) return "";
        String cur = s;
        for (int i = 0; i < 2; i++) {
            try {
                String decoded = URLDecoder.decode(cur.replace("+", "%2B"), "UTF-8");
                if (decoded.equals(cur)) break;
                cur = decoded;
            } catch (Exception ignored) {
                break;
            }
        }
        return cur;
    }

    private static boolean hasUserscriptSuffix(String rawName) {
        if (rawName == null) return false;
        String clean = decodeUrlSafely(rawName).trim();
        if (clean.isEmpty()) return false;
        String sanitized = com.acid.browser.download.DownloadCoordinator.sanitizeDownloadFileName(clean);
        return clean.toLowerCase(Locale.US).endsWith(".user.js")
            || sanitized.toLowerCase(Locale.US).endsWith(".user.js");
    }

    private static boolean isUserscriptDownloadTarget(String url, String customFileName) {
        if (hasUserscriptSuffix(customFileName)) {
            return true;
        }
        if (url != null) {
            if (BrowserController.isUserscriptUrl(url)) {
                return true;
            }
            String guessed = com.acid.browser.download.DownloadCoordinator.smartGuessFileName(url, null, null);
            if (hasUserscriptSuffix(guessed)) {
                return true;
            }
            String decodedLower = decodeUrlSafely(url).toLowerCase(Locale.US);
            String pathPart = decodedLower;
            int q = pathPart.indexOf('?');
            String queryPart = "";
            if (q >= 0) {
                queryPart = pathPart.substring(q + 1);
                pathPart = pathPart.substring(0, q);
            }
            int h = pathPart.indexOf('#');
            if (h >= 0) pathPart = pathPart.substring(0, h);
            int semi = pathPart.indexOf(';');
            if (semi >= 0) pathPart = pathPart.substring(0, semi);
            if (pathPart.trim().endsWith(".user.js")) {
                return true;
            }
            if (!queryPart.isEmpty()) {
                int qHash = queryPart.indexOf('#');
                if (qHash >= 0) queryPart = queryPart.substring(0, qHash);
                String[] pairs = queryPart.split("&");
                for (String pair : pairs) {
                    int eq = pair.indexOf('=');
                    String val = (eq >= 0) ? pair.substring(eq + 1) : pair;
                    if (hasUserscriptSuffix(val)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean isShadowingBuiltinSkillPackage(File f) {
        if (f == null || !isInsideSkills(f)) return false;
        try {
            File skillsDir = new File(mWorkspaceDir, "skills").getCanonicalFile();
            File target = f.getCanonicalFile();
            String skillsPath = skillsDir.getPath();
            String targetPath = target.getPath();
            if (!targetPath.startsWith(skillsPath + File.separator)) return false;
            String rel = targetPath.substring(skillsPath.length() + 1).replace(File.separatorChar, '/');
            int slash = rel.indexOf('/');
            if (slash > 0) {
                String topDir = rel.substring(0, slash);
                if (SkillManager.isBuiltin(topDir) || SkillManager.isBuiltin(topDir + ".md")) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private String checkMcpWritePermission(File f, ToolSource source, String actionVerb) {
        if (f != null && isShadowingBuiltinSkillPackage(f)) {
            return "Error: cannot modify or shadow builtin skill package directory under skills/.";
        }
        if (source == ToolSource.AGENT_UI || f == null) return null;
        if (isInsideUserscripts(f)) {
            String msg = "installing".equals(actionVerb) || "writing".equals(actionVerb)
                ? "installing userscripts" : "editing userscripts";
            return "Error: " + msg + " is only available from the in-app agent chat, not through the MCP gateway.";
        }
        if (isInsideSkills(f)) {
            return "Error: modifying skills/ is only available from the in-app agent chat, not through the MCP gateway.";
        }
        if (isInsideAdBlock(f)) {
            return "Error: modifying adblock/ is only available from the in-app agent chat, not through the MCP gateway.";
        }
        if (isInsideHomepage(f)) {
            return "Error: modifying homepage/ is only available from the in-app agent chat, not through the MCP gateway.";
        }
        if (isProtectedRootStateFile(f)) {
            return "Error: modifying " + f.getName() + " is only available from the in-app agent chat, not through the MCP gateway.";
        }
        return null;
    }

    private boolean isInsideDir(File f, File dir) {
        if (f == null || dir == null) return false;
        try {
            String dirCanon = dir.getCanonicalPath();
            String targetCanon = f.getCanonicalPath();
            return targetCanon.equals(dirCanon) || targetCanon.startsWith(dirCanon + File.separator);
        } catch (Exception e) {
            return false;
        }
    }

    /** True when {@code f} lives inside the userscripts directory (including subdirectories). */
    private boolean isInsideUserscripts(File f) {
        File dir = (mController != null && mController.getUserscriptManager() != null)
            ? mController.getUserscriptManager().getUserscriptsDir()
            : new File(mWorkspaceDir, "userscripts");
        return isInsideDir(f, dir);
    }

    /** True when {@code f} lives inside the adblock directory (including subdirectories). */
    private boolean isInsideAdBlock(File f) {
        return isInsideDir(f, new File(mWorkspaceDir, "adblock"));
    }

    /** True when {@code f} lives inside the skills directory (including subdirectories). */
    private boolean isInsideSkills(File f) {
        return isInsideDir(f, new File(mWorkspaceDir, "skills"));
    }

    /** True when {@code f} lives inside the homepage directory. */
    private boolean isInsideHomepage(File f) {
        return isInsideDir(f, new File(mWorkspaceDir, "homepage"));
    }

    /** True when {@code f} is a protected workspace state JSON file (settings, bookmarks, history, userscript storage, skill sync). */
    private boolean isProtectedRootStateFile(File f) {
        if (f == null) return false;
        try {
            File target = f.getCanonicalFile();
            return target.equals(new File(mWorkspaceDir, "settings.json").getCanonicalFile())
                || target.equals(new File(mWorkspaceDir, "bookmarks.json").getCanonicalFile())
                || target.equals(new File(mWorkspaceDir, "history.json").getCanonicalFile())
                || target.equals(new File(mWorkspaceDir, "userscript_storage.json").getCanonicalFile())
                || target.equals(new File(mWorkspaceDir, "skills_sync.json").getCanonicalFile());
        } catch (Exception e) {
            return false;
        }
    }

    private String executeEditTool(JSONObject args, ToolSource source) {
        String pathStr = args.optString("file_path", "");
        String oldStr = args.optString("old_string", "");
        String newStr = args.optString("new_string", "");
        boolean replaceAll = args.optBoolean("replace_all", false);

        File f = resolveSandboxFile(pathStr);
        if (f == null) {
            return "Error: Access denied: path escapes sandbox workspace (" + pathStr + ")";
        }
        String mcpPermErr = checkMcpWritePermission(f, source, "editing");
        if (mcpPermErr != null) {
            return mcpPermErr;
        }
        if (!f.exists() || !f.isFile()) {
            return "Error: File not found: " + f.getAbsolutePath();
        }
        if (AgentAttachmentHelper.isBinaryFile(f)) {
            return "Error: Binary file cannot be read as UTF-8 text (" + f.getName() + ", "
                + AgentAttachmentHelper.formatFileSize(f.length())
                + "). Inspect it with `bash` or upload it onto a webpage via `browser(action='upload')`.";
        }
        if (oldStr.isEmpty()) {
            return "Error: old_string cannot be empty.";
        }
        try {
            String content = AcidIo.readFileUtf8(f);
            int firstIdx = content.indexOf(oldStr);
            if (firstIdx < 0) {
                return "Error: old_string not found in " + f.getAbsolutePath();
            }
            String updated;
            if (replaceAll) {
                updated = content.replace(oldStr, newStr);
            } else {
                int secondIdx = content.indexOf(oldStr, firstIdx + 1);
                if (secondIdx >= 0) {
                    return "Error: old_string appears multiple times in " + f.getName() + "; set replace_all=true or provide more context.";
                }
                updated = content.substring(0, firstIdx) + newStr + content.substring(firstIdx + oldStr.length());
            }

            if (isInsideUserscripts(f)) {
                return installUserscriptFromTool(f, updated, true);
            }

            AcidIo.writeFileUtf8(f, updated);
            log("[EDIT] Updated " + f.getName());
            notifyWorkspaceFileMutated(f);
            return "Successfully edited " + f.getAbsolutePath();
        } catch (Exception e) {
            return "Error: editing file: " + e.getMessage();
        }
    }

    // =========================================================================
    // 3. Sandbox Shell Tool: bash
    // =========================================================================

    private String executeBashTool(JSONObject args) {
        String cmd = args.optString("command", "");
        long timeoutMs = Math.max(1000, Math.min(120000, args.optLong("timeout_ms", 20000)));
        if (cmd.trim().isEmpty()) {
            return "Error: command is empty.";
        }
        log("[BASH] $ " + (cmd.length() > 60 ? cmd.substring(0, 60) + "..." : cmd));

        Process proc = null;
        InputStream stdoutStream = null;
        Thread readerThread = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
            pb.directory(mWorkspaceDir);
            pb.redirectErrorStream(true);
            proc = pb.start();
            try {
                proc.getOutputStream().close();
            } catch (Exception ignored) {}

            final InputStream is = proc.getInputStream();
            stdoutStream = is;
            final ByteArrayOutputStream baos = new ByteArrayOutputStream();
            final Object baosLock = new Object();
            readerThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = is.read(buf)) != -1) {
                            synchronized (baosLock) {
                                int remaining = 64 * 1024 - baos.size();
                                if (remaining > 0) {
                                    baos.write(buf, 0, Math.min(n, remaining));
                                }
                            }
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Failed while reading process output", e);
                    }
                }
            }, "AcidBashReader");
            readerThread.start();

            boolean finished = waitForProcess(proc, timeoutMs);
            if (!finished) {
                try {
                    proc.destroy();
                } catch (Exception ignored) {}
                AcidIo.closeQuietly(stdoutStream);
                try {
                    readerThread.join(500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                String partialOut;
                synchronized (baosLock) {
                    partialOut = new String(baos.toByteArray(), StandardCharsets.UTF_8);
                }
                return "Error: [timeout after " + timeoutMs + "ms]\n" + partialOut;
            }
            readerThread.join(1000);
            int code = proc.exitValue();
            String out;
            synchronized (baosLock) {
                out = new String(baos.toByteArray(), StandardCharsets.UTF_8);
            }
            if (out.length() > 16000) {
                out = out.substring(0, 16000) + "\n...[output truncated]...";
            }
            return out + "\n[exit code: " + code + "]";
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return "Error: executing bash command: interrupted\n[exit code: -1]";
        } catch (Exception e) {
            return "Error: executing bash command: " + e.getMessage() + "\n[exit code: -1]";
        } finally {
            AcidIo.closeQuietly(stdoutStream);
            if (proc != null) {
                try {
                    proc.destroy();
                } catch (Exception e) {
                    Log.w(TAG, "Failed to destroy the bash process", e);
                }
            }
        }
    }

    private boolean waitForProcess(Process p, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                p.exitValue();
                return true;
            } catch (IllegalThreadStateException e) {
                Thread.sleep(50);
            }
        }
        return false;
    }

    public static String normalizeContainerIdArg(VeilContainerManager cm, String rawCid) {
        String trimmed = rawCid == null ? "" : rawCid.trim();
        if (trimmed.isEmpty() || "veil_default".equalsIgnoreCase(trimmed)) {
            return VeilContainerManager.DEFAULT_CONTAINER_ID;
        }
        if (trimmed.startsWith("veil_") && trimmed.length() > 5) {
            String stripped = VeilContainerManager.normalizeContainerId(trimmed.substring(5));
            if (cm == null || cm.hasContainer(stripped) || !cm.hasContainer(trimmed)) {
                return stripped;
            }
        }
        return VeilContainerManager.normalizeContainerId(trimmed);
    }

    public static final class ResolvedContainerProxyArgs {
        public final String proxyMode;
        public final String proxyUrl;
        public final String error;

        ResolvedContainerProxyArgs(String proxyMode, String proxyUrl, String error) {
            this.proxyMode = proxyMode;
            this.proxyUrl = proxyUrl;
            this.error = error;
        }
    }

    public static ResolvedContainerProxyArgs resolveContainerProxyArgs(
        JSONObject args,
        boolean forUpdate,
        String existingProxyUrl
    ) {
        boolean hasMode = args != null && args.has("proxy_mode")
            && !args.optString("proxy_mode", "").trim().isEmpty();
        boolean hasUrl = args != null && args.has("proxy_url");
        String rawMode = hasMode ? args.optString("proxy_mode", "").trim().toLowerCase(Locale.US) : "";
        String rawUrl = hasUrl ? args.optString("proxy_url", "").trim() : "";

        if (forUpdate && !hasMode && !hasUrl) {
            String prev = existingProxyUrl == null ? "" : existingProxyUrl.trim();
            String mode = (!prev.isEmpty() && !"direct".equalsIgnoreCase(prev)) ? "manual" : "direct";
            return new ResolvedContainerProxyArgs(mode, "direct".equalsIgnoreCase(prev) ? "" : prev, null);
        }

        String effectiveMode = rawMode;
        if (!hasMode) {
            if (!rawUrl.isEmpty() && !"direct".equalsIgnoreCase(rawUrl)) {
                effectiveMode = "manual";
            } else {
                effectiveMode = "direct";
            }
        }

        if (!"direct".equals(effectiveMode) && !"manual".equals(effectiveMode)) {
            return new ResolvedContainerProxyArgs(
                effectiveMode,
                "",
                "Error: INVALID_PROXY_MODE: proxy_mode must be 'direct' or 'manual'."
            );
        }

        if ("direct".equals(effectiveMode)) {
            if (hasUrl && !rawUrl.isEmpty() && !"direct".equalsIgnoreCase(rawUrl)) {
                return new ResolvedContainerProxyArgs(
                    effectiveMode,
                    "",
                    "Error: CONFLICTING_PROXY_ARGS: Do not provide non-empty 'proxy_url' when proxy_mode='direct'."
                );
            }
            return new ResolvedContainerProxyArgs("direct", "", null);
        }

        // manual mode
        String candidateUrl = rawUrl;
        if (!hasUrl && forUpdate && existingProxyUrl != null && !existingProxyUrl.trim().isEmpty()
            && !"direct".equalsIgnoreCase(existingProxyUrl.trim())) {
            candidateUrl = existingProxyUrl.trim();
        }
        if (candidateUrl.isEmpty() || "direct".equalsIgnoreCase(candidateUrl)) {
            return new ResolvedContainerProxyArgs(
                "manual",
                "",
                "Error: MISSING_PROXY_URL: proxy_url is required when proxy_mode='manual'."
            );
        }
        if (!VeilProxySubscriptionManager.isVeilNodeUri(candidateUrl)
            && VeilProxyTunnel.ProxyEndpoint.parse(candidateUrl) == null) {
            return new ResolvedContainerProxyArgs(
                "manual",
                "",
                "Error: INVALID_PROXY_URL: Invalid proxy_url format '" + candidateUrl
                    + "'. Expected http://, socks://, socks5://, or veil-node://."
            );
        }
        return new ResolvedContainerProxyArgs("manual", candidateUrl, null);
    }

    public static final class ResolvedContainerTarget {
        public final VeilContainerManager.Container container;
        public final String error;

        ResolvedContainerTarget(VeilContainerManager.Container container, String error) {
            this.container = container;
            this.error = error;
        }
    }

    public static ResolvedContainerTarget resolveContainerForProfileAction(
        VeilContainerManager cm,
        JSONObject args,
        String fallbackContainerId
    ) {
        if (cm == null) {
            return new ResolvedContainerTarget(null, "Error: Container manager unavailable");
        }
        String rawSelector = "";
        if (args != null) {
            if (args.has("container_id") && !args.optString("container_id", "").trim().isEmpty()) {
                rawSelector = args.optString("container_id", "").trim();
            } else if (args.has("container") && !args.optString("container", "").trim().isEmpty()) {
                rawSelector = args.optString("container", "").trim();
            } else if (args.has("name") && !args.optString("name", "").trim().isEmpty()) {
                rawSelector = args.optString("name", "").trim();
            }
        }
        if (!rawSelector.isEmpty()) {
            String normId = normalizeContainerIdArg(cm, rawSelector);
            if (cm.hasContainer(normId)) {
                return new ResolvedContainerTarget(cm.getContainer(normId), null);
            }
            for (VeilContainerManager.Container c : cm.listContainers()) {
                if (c != null && c.label != null && c.label.equalsIgnoreCase(rawSelector)) {
                    return new ResolvedContainerTarget(c, null);
                }
            }
            return new ResolvedContainerTarget(
                null,
                "Error: CONTAINER_NOT_FOUND: container '" + rawSelector + "' does not exist."
            );
        }
        String cid = (fallbackContainerId != null && !fallbackContainerId.trim().isEmpty())
            ? normalizeContainerIdArg(cm, fallbackContainerId)
            : VeilContainerManager.DEFAULT_CONTAINER_ID;
        VeilContainerManager.Container resolved = cm.resolveContainer(cid);
        if (resolved == null) {
            return new ResolvedContainerTarget(null, "Error: CONTAINER_NOT_FOUND: default container unavailable.");
        }
        return new ResolvedContainerTarget(resolved, null);
    }

    public static final class ProfileOverrideResult {
        public final VeilContainerEnv.Profile profile;
        public final String error;

        ProfileOverrideResult(VeilContainerEnv.Profile profile, String error) {
            this.profile = profile;
            this.error = error;
        }
    }

    public static ProfileOverrideResult applyProfileOverrides(
        VeilContainerEnv.Profile base,
        JSONObject args,
        String containerId,
        String preservedProxyUrl
    ) {
        String cid = (containerId != null && !containerId.trim().isEmpty())
            ? containerId.trim()
            : (base != null ? base.containerId : VeilContainerManager.DEFAULT_CONTAINER_ID);
        String proxy = preservedProxyUrl != null
            ? preservedProxyUrl
            : (base != null ? base.proxyUrl : "");
        VeilContainerEnv.Profile next = VeilContainerEnv.withContainerAndProxy(
            base != null ? base : VeilContainerEnv.createAuto(),
            cid,
            proxy
        );
        if (args == null) {
            return new ProfileOverrideResult(next, null);
        }

        if (args.has("preset") && !args.isNull("preset")) {
            String rawPreset = args.optString("preset", "").trim().toLowerCase(Locale.ROOT);
            boolean knownPreset = VeilContainerEnv.PRESET_NATIVE.equals(rawPreset)
                || VeilContainerEnv.PRESET_AUTO.equals(rawPreset);
            if (!knownPreset) {
                for (VeilContainerEnv.PresetDef def : VeilContainerEnv.allPresets()) {
                    if (def != null && rawPreset.equals(def.id)) {
                        knownPreset = true;
                        break;
                    }
                }
            }
            if (knownPreset) {
                next = VeilContainerEnv.switchPreset(next, rawPreset);
            } else if (VeilContainerEnv.PRESET_CUSTOM.equals(rawPreset)) {
                long s = next.seed != 0L ? next.seed : VeilContainerEnv.nextSeed();
                String dev = (next.device != null && !next.device.isEmpty())
                    ? next.device
                    : VeilContainerEnv.deviceForSeed(s).id;
                String rtc = next.isIsolated()
                    ? VeilContainerEnv.normalizeWebrtcMode(next.webrtcMode, false)
                    : VeilContainerEnv.WEBRTC_SANITIZE;
                next = new VeilContainerEnv.Profile(
                    cid,
                    VeilContainerEnv.PRESET_CUSTOM,
                    next.timezone,
                    next.locale,
                    next.languages,
                    next.acceptLanguage,
                    dev,
                    s,
                    rtc,
                    next.desktop,
                    proxy
                );
            } else {
                return new ProfileOverrideResult(
                    null,
                    "Error: INVALID_PRESET: Unknown preset '" + rawPreset + "'."
                );
            }
        }

        if (args.optBoolean("randomize", false)) {
            next = VeilContainerEnv.randomize(next);
        }

        if (args.has("timezone") && !args.isNull("timezone")) {
            String rawTz = args.optString("timezone", "").trim();
            String normTz = VeilContainerEnv.normalizeTimezone(rawTz);
            if (normTz == null) {
                return new ProfileOverrideResult(
                    null,
                    "Error: INVALID_TIMEZONE: Invalid IANA timezone '" + rawTz + "'."
                );
            }
            next = next.withTimezone(normTz);
        }

        if (args.has("locale") && !args.isNull("locale")) {
            String rawLoc = args.optString("locale", "").trim().replace('_', '-');
            next = next.withLocale(rawLoc, null, null);
        }

        if ((args.has("webrtc") && !args.isNull("webrtc"))
            || (args.has("webrtc_mode") && !args.isNull("webrtc_mode"))) {
            String rawRtc = (args.has("webrtc") && !args.isNull("webrtc")
                ? args.optString("webrtc", "")
                : args.optString("webrtc_mode", "")).trim().toLowerCase(Locale.ROOT);
            if (!VeilContainerEnv.WEBRTC_SANITIZE.equals(rawRtc)
                && !VeilContainerEnv.WEBRTC_BLOCK.equals(rawRtc)
                && !VeilContainerEnv.WEBRTC_OFF.equals(rawRtc)) {
                return new ProfileOverrideResult(
                    null,
                    "Error: INVALID_WEBRTC_MODE: webrtc must be 'sanitize', 'block', or 'off'."
                );
            }
            next = next.withWebrtcMode(rawRtc);
        }

        if (args.has("device") && !args.isNull("device")) {
            String rawDev = args.optString("device", "").trim();
            if (rawDev.isEmpty()) {
                long s = next.seed != 0L ? next.seed : VeilContainerEnv.nextSeed();
                next = next.withDevice(VeilContainerEnv.deviceForSeed(s).id);
            } else {
                VeilContainerEnv.DeviceSpec spec = VeilContainerEnv.findDevice(rawDev);
                if (spec == null) {
                    return new ProfileOverrideResult(
                        null,
                        "Error: INVALID_DEVICE: Unknown device '" + rawDev + "'."
                    );
                }
                next = next.withDevice(spec.id);
            }
        }

        if (args.has("desktop") && !args.isNull("desktop")) {
            next = next.withDesktop(args.optBoolean("desktop", false));
        }

        next = VeilContainerEnv.withContainerAndProxy(next, cid, proxy);
        return new ProfileOverrideResult(next, null);
    }

    public static JSONObject buildContainerProfileJson(VeilContainerManager.Container c) throws Exception {
        VeilContainerEnv.Profile p = c.profile != null ? c.profile : VeilContainerEnv.NATIVE;
        JSONObject profObj = new JSONObject();
        profObj.put("preset", p.preset);
        profObj.put("isolated", p.isIsolated());
        profObj.put("timezone", p.timezone != null ? p.timezone : "");
        profObj.put("locale", p.locale != null ? p.locale : "");
        JSONArray langsArr = new JSONArray();
        if (p.languages != null) {
            for (String l : p.languages) {
                langsArr.put(l);
            }
        }
        profObj.put("languages", langsArr);
        profObj.put("acceptLanguage", p.acceptLanguage != null ? p.acceptLanguage : "");
        profObj.put("device", p.device != null ? p.device : "");
        profObj.put("seed", p.seed);
        profObj.put("webrtc", p.webrtcMode != null ? p.webrtcMode : VeilContainerEnv.WEBRTC_OFF);
        profObj.put("desktop", p.desktop);

        JSONObject out = new JSONObject();
        out.put("success", true);
        out.put("id", c.id);
        out.put("label", c.label);
        out.put("proxy", c.hasProxy() ? c.maskedProxyDisplay() : "direct");
        out.put("keep", c.keep);
        out.put("profile", profObj);
        return out;
    }
}
