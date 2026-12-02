# Veil Browser 架构设计 (`ARCHITECTURE.md`)

> **Veil Browser** (`com.ziro.veil`) 基于开源项目 [`AcidGr/Acid-Browser`](https://github.com/AcidGr/Acid-Browser)（MIT License）二次开发，延续其「零重型框架 / 原生 `aapt + javac + d8` 极速构建（仅按需缓存轻量 `androidx.webkit` 等精简字节码依赖）、WebView + DOM 语义桥接自动化」的技术底座，面向隐私隔离、指纹抗检测与多账号并行自动化场景演进。

---

## 核心定位

- **独立包名与并存能力**：通过 `aapt --rename-manifest-package com.ziro.veil` 与独立 `FileProvider` authority（`com.ziro.veil.fileprovider`），在不入侵改造原 Java 包结构的前提下与原版 Acid Browser 同机并存。
- **极简轻量构建**：以 `compileSdk = android-34`（`minSdk = 24`、`targetSdk = 28`）构建，通过 `scripts/fetch-deps.sh` 按需从 Google Maven 缓存 `androidx.webkit:webkit:1.12.1` 及最小编译/运行依赖至 `.gitignore` 忽略的 `libs/cache/`，并通过 `scripts/fetch-mihomo.sh` 按需拉取 `MetaCubeX/mihomo v1.19.34` ARM64 原生内核至 `native-libs/arm64-v8a/libmihomo.so`（均不入库），保持源码仓库零大体积二进制提交与按需内置内核交付形态。
- **云端 CI 签发**：全量编译、回归测试与永久正式 keystore 签名由 GitHub Actions 完成，保证多端升级签名一致性。

---

## 四大核心模块架构

### 模块一：双指缩放与组件防溢出引擎 (`VeilPinchZoom`)
- **目标**：解决 Android `WebView` 在复杂移动端/桌面端网页切换、局部可滚动容器与固定浮层下出现的双指缩放失灵、横向溢出与布局撕裂问题。
- **设计要点**：
  - **布局级重排缩放**：`VeilPinchZoom` 仅在双指 `ACTION_POINTER_DOWN` 时接管手势，绝不拦截单指触摸或长按上下文菜单；支持 25%–300%（5% 步进、±4% 磁吸回 100%）实时缩放，动态重算布局视口宽度 `layoutW = baseCssW * 100 / pct` 并注入 `<meta id="__veil_vp">` 与防溢出 CSS（`__veil_zoom_css`）及限频 `MutationObserver`。
  - **与桌面模式共存**：`DesktopViewportManager` 与 `agent_bridge.js` 在 `window.__veilZoomVp` 生效期间自动让渡并保护 `__veil_vp`，缩放回 100% 时自动清理并恢复桌面/移动端视口；同时按 Tab 记住缩放比例并在标签切换与 `onPageFinished` 自动同步。
  - **悬浮缩放胶囊**：右上角半透明胶囊实时展示缩放比例，松手 1.2s 后淡出，点击胶囊可一键重置为 100%。
  - **自动化坐标对齐**：缩放后 `agent_bridge.js` 与 `WebAutomationDriver` 基于 `visualViewport` 与 `getBoundingClientRect` 保持点击坐标精确对齐。

### 模块二：网页安装到桌面 PWA 快捷方式 (`WebAppShortcutManager`)
- **目标**：支持将任意常用网页或 Web 应用一键安装为 Android 桌面快捷方式（PWA / WebAPK 轻量替代方案）。
- **设计要点**：
  - 主菜单新增「添加到桌面」入口，探测当前网页 `<title>`、`<link rel="manifest">`（`short_name`/`name`/`display`/`icons`/`theme_color`）、`<link rel*="icon">` 与 `WebView.getFavicon()`。
  - 后台线程限时抓取并解码缩放（3 秒超时、字节上限、192×192 圆角裁切或确定性首字母彩色图标），配合确认弹窗支持自定义名称与默认勾选「以独立全屏应用打开 (PWA 模式)」。
  - 兼容 Android 8.0+ `ShortcutManager.requestPinShortcut()` 与 API 24–25 `INSTALL_SHORTCUT` 广播，携带 `EXTRA_VEIL_SHORTCUT_URL`、`EXTRA_VEIL_PWA_STANDALONE`、`EXTRA_VEIL_SHORTCUT_TITLE` 与 Phase 2 预留 `EXTRA_VEIL_CONTAINER_ID`。
  - `BrowserActivity` 支持 Standalone PWA 模式：隐藏浏览器顶/底栏并提供低调右上角折叠胶囊菜单（刷新页面 / 在 Veil 中打开 / 退出应用模式）。

### 模块三：无指纹与防泄漏内核
- **目标**：构建确定性、可复现的浏览器指纹伪装与底层网络/硬件特征防泄漏层。
- **设计要点**：
  - **基础防泄漏（Phase 1 已落地）**：通过 `androidx.webkit` (`WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST` + `WebSettingsCompat.setRequestedWithHeaderOriginAllowList(..., emptySet())`) 移除 WebView 默认携带的 `X-Requested-With` 应用包名头；`BrowserController.sanitizeDefaultUserAgent` 彻底清理默认 UA 中的 `; wv` 与 `Version/x.x` 标识；`UserscriptManager` 在无启用脚本或非匹配域名页面上禁止注入 `page_bootstrap.js` 与 `__acid_gm_host__` 原生桥，并确保 `agent_bridge.js` 仅在 Agent/MCP 激活时按需注入。
  - **WebRTC 防泄漏（Phase 2 已落地）**：支持 `sanitize`（强制 `iceTransportPolicy: 'relay'`、过滤 `host`/`srflx`/`prflx`/内网与 `.local` ICE 候选并清洗 SDP）、`block`（拦截 `RTCPeerConnection` 构造抛出 `NotAllowedError`）与 `off` 三档策略。
  - **确定性指纹引擎与隐身控制台（Phase 2 已落地）**：
    - `VeilContainerEnv` 提供 9 套预设（`native` / `auto` / `cn-zh` / `us-en` / `us-west` / `uk-en` / `jp-ja` / `ca-en` / `au-en`）、32-bit 种子确定性设备映射（12 款主流移动端与 Win/Mac 桌面 Profile）、JSON 私有目录持久化（`veil_container_env.json`，预留 `containerId` 与 Phase 3 `proxyUrl`）、纯净 Chrome UA 生成、`UserAgentMetadata` Client Hints 与 `Accept-Language` 请求头对齐。
    - `VeilAntiDetectJs` 经 `WebViewCompat.addDocumentStartJavaScript`（`TabSession` 持有 `ScriptHandler` 生命周期并在低版本 WebView 自动回退至 `onPageStarted`）在页面首行脚本前注入全闭包防指纹脚本：覆盖 `Navigator` / `UserAgentData`、DST 精确 `Date` / `Intl` 时区与语言、`hash32` 确定性 Canvas 2D / WebGL / AudioContext 噪点、`Screen` / `devicePixelRatio`、`Function.prototype.toString` 原生签名伪装、同源 `iframe` 同步注入与 Blob `Worker` CSP 自动回退垫片，并在隐身模式下彻底卸载 `__acid_gm_host__` 原生桥。
    - `VeilFingerprintSheet` 提供状态总览卡、3×3 区域预设胶囊、WebRTC 三态切换、一键轮换新指纹以及 BrowserLeaks WebRTC / PixelScan 一键直达检测。

### 模块四：多容器独立存储、本地代理隧道 + MCP/Bridge 平替 Pi 浏览器
- **目标**：实现真正物理隔离的多身份工作空间，并对外提供标准化的 MCP / HTTP Bridge 自动化能力以平替 Pi 浏览器。
- **设计要点**：
  - **多容器数据层与 `ProfileStore` 隔离（Phase 3A 已落地）**：
    - `VeilContainerManager` 管理内置 `"default"` 容器与自定义容器（`"c1"`, `"c2"`, ...，8 色高对比度轮转色标、`keep` 生命周期策略、独立 `VeilContainerEnv.Profile` 指纹与 `proxyUrl`），持久化至应用私有目录 `veil_containers.json`（首次启动自动迁移 Phase 2 的 `veil_container_env.json` 至 `"default"` 容器）。
    - 非 `"default"` 容器在创建 WebView 后、`loadUrl` 前通过 `WebViewFeature.MULTI_PROFILE` + `WebViewCompat.setProfile(webView, "veil_" + containerId)` 绑定独立 `ProfileStore` Profile，实现 `CookieManager`、`WebStorage`、`IndexedDB` 与 HTTP Cache 彻底隔离；删除容器或清理未使用的 `keep=false` 临时容器时同步调用 `ProfileStore.deleteProfile()` 清除隔离数据。
    - `BrowserController.TabSession` 与 `TabSessionRepository` 持久化每标签 `containerId`，`onCreateWindow()` 弹窗自动继承源标签容器；`WebAppShortcutManager` 支持将 PWA 桌面快捷方式绑定到指定 `containerId` 并通过 `EXTRA_VEIL_CONTAINER_ID` 路由启动。
    - `VeilContainerSheet` 提供当前容器与代理状态胶囊、容器卡片（创建/打开标签/编辑预设与 WebRTC/轮换指纹/配置代理/6s 连通性探测/删除保护），主地址栏与标签总览页展示可点击彩色容器角标；`VeilFingerprintSheet` 同步支持编辑当前激活标签所属容器的指纹配置。
  - **HTTP / SOCKS5 远程 DNS 本地代理隧道与热切换（Phase 3A 已落地）**：
    - `VeilProxyTunnel` 仅监听 `127.0.0.1` 随机回环端口接收 WebView 无认证 HTTP/`CONNECT` 请求，转发至上游 HTTP（UTF-8 Basic 认证）或 SOCKS5（RFC 1928/1929 UTF-8 认证）代理；对非 IP 域名严格使用 `ATYP=0x03` 交由上游远程 DNS 解析，永不向 WebView 回传 `407`。
    - `VeilProxyManager` 基于 `WebViewFeature.PROXY_OVERRIDE` + `ProxyController.setProxyOverride` 指向 `http://127.0.0.1:<port>`，严格绕过 `127.0.0.1`、`localhost`、`::1`、`<local>`（保障端口 `3090` 的 `HttpControlServer` 本地通信不受影响）；切换时先启新端口隧道再热更新 `ProxyController` 并异步关闭旧隧道，切换期间对不匹配标签执行 `webView.onPause()` 与 `shouldInterceptRequest` 503 熔断防止代理串线（直连时调用 `clearProxyOverride`），并提供 6 秒超时的独立临时隧道代理探测 `testProxyAsync`。
  - **同站多账号快捷切换条、隔离 Cookie 提取/保险箱与双层登录态保活引擎（Phase 3A.2 已落地）**：
    - `BrowserActivity` 在保持底部 5 键主工具栏简洁克制的前提下，于工具栏上方提供可开关的同站多账号快捷切换条（`mAccountStrip`，`AcidSettings.SHOW_ACCOUNT_STRIP` 默认开启；全屏/PWA/视频全屏自动隐藏）：以 eTLD+1 可注册域名高亮当前容器与已打开同站标签的容器胶囊，支持单击秒切同站标签或跨容器带当前 URL 新建打开、长按弹出快捷菜单（Cookie 提取/保活/编辑容器代理与指纹）、右侧 `＋` 一键创建随机指纹新账号容器。
    - `VeilCookieManager` 严格通过 `VeilContainerManager.getCookieManagerForContainer(containerId)` 路由至对应容器隔离 `ProfileStore`（严禁非默认容器回退至全局 `CookieManager`），支持含 `HttpOnly` 的 Cookie Header 与 Cookie-Editor JSON 双向解析格式化、页面 `localStorage` 提取及应用私有 `veil_cookie_vault.json` 保险箱快照保存/还原。
    - `VeilKeepAliveManager` + `VeilKeepAliveService` 实现双层保活：Layer 1 在页面加载完成、标签切换与 `onPause`/`onStop` 对容器隔离 `CookieManager` 及时 `flush()`；Layer 2 按 `containerId × host` 规则（`veil_keepalive.json`，支持 `5/15/30/60` 分钟 ±15% 抖动）优先经对应容器 `VeilProxyTunnel` 发送轻量 GET 心跳（10s 超时、16KB 截断、≤3 跳同源重定向、`Set-Cookie` 写回隔离容器并检测 `401/403` 或登录跳转），并支持开关可控的低打扰前台常驻服务（关闭即 `stopSelf()`）。
    - `VeilCookieKeepAliveSheet` 收纳于底部菜单 `BrowserMenuSheet` 磁贴网格与账号胶囊长按快捷菜单，整合 Cookie 预览/导出/注入/保险箱与保活规则调度控制台。
  - **内置 Mihomo 多协议代理订阅引擎与 IP 纯净度检测（Phase 3A.3 已落地）**：
    - `scripts/fetch-mihomo.sh` 与 `build.sh` / CI 在构建期按需缓存并打包 `MetaCubeX/mihomo v1.19.34` ARM64 原生二进制至 `lib/arm64-v8a/libmihomo.so`（开启 `android:extractNativeLibs="true"`，仓库零二进制提交）。
    - `VeilMihomoEngine` 采用按需最小化运行策略：纯直连与标准 `http://` / `socks5://` 节点零额外进程开销；仅在使用或探测 `vless`（含 Reality）、`vmess`、`trojan`、`ss`、`hysteria2`/`hy2`、`tuic` 等协议时生成极简 `config.yaml`（`log-level: silent`、`geodata-mode: false`、`dns: {enable: false}`、`find-process-mode: off`、严格绑定 `127.0.0.1`），支持单节点常驻实例及单进程最多 24 端口并发批测的 `BatchProbeSession`。
    - `VeilProxySubscriptionManager` 持久化至 `veil_proxy_subscriptions.json`，支持 Clash/Mihomo YAML（flow 与 block 风格）、Base64 与明文 URI 列表解析、`clash.meta/v1.19.34` UA 拉取（支持直连或经当前活跃代理拉取）及 `Subscription-Userinfo` 流量/到期解析；`VeilNodeProbeManager` 通过节点实际本地端口完成 4 并发端到端延迟探测（`cp.cloudflare.com` / `gstatic` 204）与双源 IP 纯净度评分（`ipquery.io` 主通道 + `ip-api.com` 回退，0–100 分与原生住宅/移动/商宽/机房/高危分级）。
    - 全链路统一以 `veil-node://<nodeId>` 路由，贯穿 `VeilProxyManager`、`VeilKeepAliveManager`（保活严格走对应节点隔离出口，禁止泄漏真实 IP）、`VeilContainerSheet`（一键选节点并自动对齐地区/时区指纹预设）与 `VeilProxySubscriptionSheet`（订阅胶囊、搜索排序、单/批量延迟与纯净度探测、导入导出及中英双语）。
  - **真机站点感知优化与隐私权限中心（Phase 3A.4–3A.5 已落地）**：
    - **书签容器绑定与底部条精简过滤**：`BrowserDataStore` / `NetscapeBookmarkCodec` 支持书签可选绑定 `containerId`；`BrowserController.resolveVisibleStripContainers` 在真实网页仅展示当前容器与同站相关容器（同站打开标签 / 有效会话 Cookie / 绑定书签 / Cookie 快照 / 保活规则），并通过 `VeilCookieManager.hasMeaningfulSessionCookie` 过滤 Cloudflare / GA / UI 偏好 / CSRF 等匿名噪声 Cookie 与惰性清理陈旧 `knownSiteHosts`，彻底消除真实网页下幽灵 `default` 容器残留，同时支持胶囊长按「清除本网站数据并移出」。
    - **按容器隔离的浏览历史**：`HistoryRepository` 与 `BrowserDataStore` 持久化并按 `(url, containerId)` 独立去重存储历史记录（老记录默认归入 `"default"`），`BookmarksHistorySheet` 历史标签提供横向容器过滤胶囊条（默认自动定位当前容器，支持切换「全部」查看容器角标、按容器安全路由及独立清空当前容器历史），删除容器时同步清理对应历史与权限规则。
    - **站点权限、反追踪开关与隐私数据中心**：`VeilSitePrivacyManager`（`veil_site_privacy.json`）按 `containerId|normalizedOrigin` 隔离持久化麦克风、摄像头、地理位置与 DRM（Protected Media）三态策略（`ask` / `allow` / `deny`），配合 `BrowserController` 的 `WebChromeClient.onPermissionRequest` / `onGeolocationPermissionsShowPrompt` 原生三选弹窗（「仅本次允许」/「始终允许此容器」/「拒绝」）串联 `BrowserActivity` 动态申请 Android 运行时权限（启动时不预申请）；同时提供第三方 Cookie 拦截、Global Privacy Control（`Sec-GPC: 1` 请求头 + `navigator.globalPrivacyControl`）、禁止媒体自动播放与默认拒绝定位/摄像头策略，并统一收口于 `VeilPrivacyCenterSheet`（支持功能菜单、拦截盾牌长按与容器胶囊长按三入口）。
  - **Chrome / Edge 双商店 CRX 扩展中心、轻量扩展运行时与增强油猴脚本（Phase 3A.6–3A.7 已落地）**：
    - `VeilExtensionManager` 支持解析 `chromewebstore.google.com`、`chrome.google.com/webstore`、`microsoftedge.microsoft.com/addons` 详情页与 32 位 `[a-p]` 扩展 ID，经 `VeilProxyManager` 活跃本地代理端口流式下载至临时文件（80 MB 下载上限、45s 超时）或直接流式导入本地 `.crx`/`.zip` 包，执行流式 CRX2/CRX3 头跳过与直落盘解压（`openZipStreamFromCrx` / `unpackCrxFileSafely` 避免大包 OOM）、Zip-Slip 路径规范化校验、10,000 文件与 200 MB 解压限流、MV2/MV3 `manifest.json` 与 `_locales`（`__MSG_*__`）本地化解析、三级兼容性评级（完整兼容 / 部分兼容 / 推荐原生替代），并持久化至 `veil_extensions.json`（含 `enabled`、`allowInStealth`）。
    - `VeilExtensionRuntime` + `VeilExtensionPopupDialog` 在 `onPageStarted`/`onPageFinished` 精确匹配 `<all_urls>` / 通配符 / `exclude_matches` 规则注入内容脚本与 CSS，按需挂载 `__veil_ext_host__`（无匹配扩展或敏感认证页自动卸载），提供轻量 MV3 `chrome.*` / `browser.*` API 垫片（`runtime.sendMessage`/`onMessage` 异步 `sendResponse` + `Promise` + `lastError` + `getPlatformInfo`、`storage.local/sync`、`i18n.getMessage`/`getUILanguage`、`tabs.query`/`get`/`sendMessage`、`windows.getCurrent` 及按容器 `ProfileStore` 隔离的 `cookies`）与本地拦截 `https://veil-ext.local/<extId>/...` 的独立 Popup/Options 弹窗 WebView（在受保护页面自动提示）。
    - `VeilExtensionsHubSheet` 统一收纳「已安装扩展 + 当前页生效油猴脚本与菜单命令」、「8 项快捷工具（含零 CDN 依赖本地 `VeilDevToolsJs` 与页内查找）」及「4 大扩展/脚本商店」，配合 `BrowserActivity` 浏览商店详情页自动弹出的底部一键安装横幅；同时升级 `UserscriptManager`（`userscripts_meta.json` 持久化 `allowInStealth` 实现隐身模式按脚本精确放行，`GM_xmlhttpRequest` 自动走容器代理端口并读写隔离容器 Cookie）与 `UserscriptSheet`（新建脚本模板编辑、URL 安装、脚本市场与一键检查更新）。
  - **Google 登录防「浏览器不安全」三档同源兼容模式与全容器 Client Hints 净化（Phase 3A.7–3A.8 已落地）**：
    - `VeilContainerEnv.buildSanitizedMobileMetadata` 在默认容器手机模式下也清除 `UserAgentMetadata` 中的 `"Android WebView"` 品牌，替换为 `"Google Chrome"` 同时保留真实设备硬件与 GREASE 字段；`VeilContainerEnv.isGoogleAuthUrl` / `isSensitiveAuthUrl` 精确识别 `accounts.google.com`、`*.accounts.google.com`、`accounts.youtube.com` 与 `consent.google.com`。
    - `VeilSitePrivacyManager` 与 `VeilPrivacyCenterSheet` 提供持久化的三档 Google 登录兼容策略（`"edge"` Edge 兼容默认推荐 / `"clean_chrome"` 纯净 Chrome / `"off"` 关闭，兼容旧版布尔迁移），并在切换策略时通过 `BrowserController.syncPrivacySettingsToTabs()` 对已打开标签页实时热生效与刷新当前认证页。
    - `BrowserController` 在访问 Google 认证域名时（经 `shouldOverrideUrlLoading`、`loadUrlWithTab`、`ensureTabLoaded`、`onCreateWindow` 与 `onPageStarted` 302 跳转回退）按当前策略切入同源 Chromium 身份：`Edge` 模式使用 `buildEdgeMobileUserAgent`（追加 `EdgA/<fullVer>`）与 `buildEdgeMobileMetadata`（`[GREASE, "Chromium", "Microsoft Edge"]` 保留真实设备/平台信息并剥离 `"Android WebView"` 与 `X-Requested-With`）；`Clean Chrome` 模式使用净化 Chrome Mobile UA 与 `[GREASE, "Chromium", "Google Chrome"]`；期间暂停 `VeilAntiDetectJs` 文档初始 Hook（`removeVeilScriptHandler`）并强制卸载 `__acid_gm_host__` 与 `__veil_ext_host__` 原生桥，离开认证域后自动无缝恢复原容器指纹与扩展/脚本桥。
  - **MCP / Bridge 自动化平替（Phase 4 规划）**：在现有 `HttpControlServer` + `agent_bridge.js` + `WebAutomationDriver` 基础上扩展容器路由参数（`containerId`）、多容器并发调度与抗风控事件派发，无缝对接外部 Agent 控制面。
