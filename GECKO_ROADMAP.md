# Veil Gecko Roadmap (v0.2.x)

Veil Gecko (`com.ziro.veil.gecko`) 是基于 **Mozilla GeckoView 161** 真内核的下一代多容器隔离与官方 WebExtension 浏览器，与轻量版 Veil (`com.ziro.veil`) 和平并存。

## 里程碑进度

### Milestone 1 · v0.2.0-alpha.1（已完成）
- **独立 Gradle 8 工程 (`gecko-app/`)**：AGP `8.7.3` + Gradle `8.11.1` + `geckoview-arm64-v8a:161.0.20261118180411`。
- **真 GeckoView 161 浏览器宿主**：地址栏、安全状态锁、搜索智能识别、加载进度条、多标签抽屉、全屏视频、下载接管、Web Prompt（alert/confirm/prompt/select/file）。
- **原生多容器强隔离**：基于 `GeckoSessionSettings.Builder.contextId("veil_" + id)` 实现内核级 Cookie / DOM Storage / IndexedDB / ServiceWorker 隔离，支持一键清除容器存储 (`StorageController.clearDataForSessionContext`)。
- **每容器独立代理真并行**：内置系统 WebExtension `veil-proxy-router@ziro.veil`，通过 `browser.proxy.onRequest` + `webRequest.onAuthRequired` + `runtime.connectNative` 实现多容器同时并行不同 HTTP / SOCKS5 代理。
- **官方 `WebExtensionController` 插件中心**：
  - 实现 `PromptDelegate`（`PermissionPromptResponse`）与 `ActionDelegate` / `TabDelegate`；
  - 支持精选推荐一键直装（沉浸式翻译、uBlock Origin、Tampermonkey、Dark Reader、Cookie-Editor）；
  - 支持浏览 AMO (`addons.mozilla.org/*/addon/<slug>/`) 自动嗅探底部横幅一键安装；
  - 支持本地 `.xpi` 导入、自定义 `.xpi` URL 安装、扩展 Popup 底部弹窗面板、启停与卸载。

### Milestone 2 · v0.2.0-alpha.2（计划中）
- 扩展中心图标缓存与快捷工具栏入口优化；
- 书签、历史记录持久化与容器级导出/导入；
- 代理连通性测速探针与订阅导入对接。

### Milestone 3 · v0.2.0-beta.1（计划中）
- 性能与内存优化、自定义指纹/语言/时区按容器配置；
- 完善自动化 UI/Instrumentation 测试与稳定版发布准备。
