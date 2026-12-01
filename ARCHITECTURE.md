# Veil Browser 架构设计 (`ARCHITECTURE.md`)

> **Veil Browser** (`com.ziro.veil`) 基于开源项目 [`AcidGr/Acid-Browser`](https://github.com/AcidGr/Acid-Browser)（MIT License）二次开发，延续其「零 AndroidX / 零重型第三方 SDK 依赖、原生 `aapt + javac + dx/d8` 极速构建、WebView + DOM 语义桥接自动化」的技术底座，面向隐私隔离、指纹抗检测与多账号并行自动化场景演进。

---

## 核心定位

- **独立包名与并存能力**：通过 `aapt --rename-manifest-package com.ziro.veil` 与独立 `FileProvider` authority（`com.ziro.veil.fileprovider`），在不入侵改造原 Java 包结构的前提下与原版 Acid Browser 同机并存。
- **极简轻量体积**：坚持纯 Android SDK 原生编译，不引入第三方膨胀框架，保持 APK < 2MB 的轻量级交付形态。
- **云端 CI 签发**：全量编译、回归测试与永久正式 keystore 签名由 GitHub Actions 完成，保证多端升级签名一致性。

---

## 四大核心模块架构

### 模块一：双指缩放与组件防溢出引擎
- **目标**：解决 Android `WebView` 在复杂移动端/桌面端网页切换、局部可滚动容器与固定浮层（`position: fixed` / `sticky`）下出现的双指缩放失灵、横向溢出与布局撕裂问题。
- **设计要点**：
  - 统一 `WebSettings` 缩放管线（`setSupportZoom` / `setBuiltInZoomControls` / `setDisplayZoomControls(false)` / `useWideViewPort` / `loadWithOverviewMode`）与手势透传边界。
  - 页面级防溢出 CSS/DOM 守护（针对 `overflow-x`、`viewport` meta 被强锁 `user-scalable=no` 时的受控解锁策略）。
  - 与桌面/手机视口模式（`DesktopViewportManager`）协同，确保缩放后截图坐标、DOM 几何回读（`getBoundingClientRect`）与原生 `MotionEvent` 点击坐标精确对齐。

### 模块二：网页安装到桌面 PWA 快捷方式
- **目标**：支持将任意常用网页或 Web 应用一键安装为 Android 桌面快捷方式（PWA / WebAPK 轻量替代方案）。
- **设计要点**：
  - 解析页面 `<link rel="manifest">`（`manifest.json` / `manifest.webmanifest`）、`theme_color`、`display: standalone`、`apple-touch-icon` 与 Favicon。
  - 兼容 Android 8.0+ `ShortcutManager.requestPinShortcut()` 与低版本桌面快捷方式广播，生成带目标图标与独立启动 Intent 的桌面图标。
  - 启动时支持独立容器标签/无地址栏沉浸模式（Standalone Shell），并支持与指定隔离容器绑定。

### 模块三：无指纹与防泄漏内核
- **目标**：构建确定性、可复现的浏览器指纹伪装与底层网络/硬件特征防泄漏层。
- **设计要点**：
  - **基础防泄漏**：清理/隔离 `X-Requested-With` WebView 特征头、屏蔽非授权 `Intent` / `file://` / `content://` 探测、限制敏感传感器与剪贴板静默读取。
  - **WebRTC 防泄漏**：拦截 `RTCPeerConnection` / `enumerateDevices` 防止通过 STUN/TURN 暴露真实局域网或出口 IP。
  - **确定性指纹引擎**：基于容器种子（Seeded PRNG）在文档早期（`PageStarted` / `WebResourceResponse` 注入时机）统一重写 Canvas 2D / WebGL / AudioContext / ClientRects / `navigator` / `screen` / 时区与语言指纹，确保同容器内稳定一致、跨容器互不关联。

### 模块四：多容器与多进程独立代理 + MCP/Bridge 平替 Pi 浏览器
- **目标**：实现真正物理隔离的多身份工作空间，并对外提供标准化的 MCP / HTTP Bridge 自动化能力以平替 Pi 浏览器。
- **设计要点**：
  - **多容器隔离**：每个容器拥有独立的 `WebView.setDataDirectorySuffix()`（Android 9+）或独立存储目录、CookieJar、LocalStorage/IndexedDB、User-Agent 与指纹种子。
  - **多进程独立代理**：按容器或进程维度绑定独立 HTTP/SOCKS5 代理（基于本地代理转发网关或 Chromium Proxy Override），实现同机多标签/多容器同时使用不同出口 IP 且互不串线。
  - **MCP / Bridge 自动化平替**：在现有 `HttpControlServer` + `agent_bridge.js` + `WebAutomationDriver` 基础上扩展容器路由参数（`containerId`）、标签隔离、元素定位/填表/原生触摸闭环与状态自检接口，无缝对接外部 Agent 控制面。
