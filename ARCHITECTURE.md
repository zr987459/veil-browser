# Veil Browser 架构设计 (`ARCHITECTURE.md`)

> **Veil Browser** (`com.ziro.veil`) 基于开源项目 [`AcidGr/Acid-Browser`](https://github.com/AcidGr/Acid-Browser)（MIT License）二次开发，延续其「零重型框架 / 原生 `aapt + javac + d8` 极速构建（仅按需缓存轻量 `androidx.webkit` 等精简字节码依赖）、WebView + DOM 语义桥接自动化」的技术底座，面向隐私隔离、指纹抗检测与多账号并行自动化场景演进。

---

## 核心定位

- **独立包名与并存能力**：通过 `aapt --rename-manifest-package com.ziro.veil` 与独立 `FileProvider` authority（`com.ziro.veil.fileprovider`），在不入侵改造原 Java 包结构的前提下与原版 Acid Browser 同机并存。
- **极简轻量构建**：以 `compileSdk = android-34`（`minSdk = 24`、`targetSdk = 28`）构建，通过 `scripts/fetch-deps.sh` 按需从 Google Maven 缓存 `androidx.webkit:webkit:1.12.1` 及最小编译/运行依赖至 `.gitignore` 忽略的 `libs/cache/`，保持源码仓库零大体积二进制提交与 < 2MB 交付形态。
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

### 模块四：多容器与多进程独立代理 + MCP/Bridge 平替 Pi 浏览器
- **目标**：实现真正物理隔离的多身份工作空间，并对外提供标准化的 MCP / HTTP Bridge 自动化能力以平替 Pi 浏览器。
- **设计要点**：
  - **多容器隔离**：每个容器拥有独立的 `WebView.setDataDirectorySuffix()`（Android 9+）或独立存储目录、CookieJar、LocalStorage/IndexedDB、User-Agent 与指纹种子。
  - **多进程独立代理**：按容器或进程维度绑定独立 HTTP/SOCKS5 代理（基于本地代理转发网关或 Chromium Proxy Override），实现同机多标签/多容器同时使用不同出口 IP 且互不串线。
  - **MCP / Bridge 自动化平替**：在现有 `HttpControlServer` + `agent_bridge.js` + `WebAutomationDriver` 基础上扩展容器路由参数（`containerId`）、标签隔离、元素定位/填表/原生触摸闭环与状态自检接口，无缝对接外部 Agent 控制面。
