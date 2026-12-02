# Veil Gecko Roadmap (v0.2.x)

Veil Gecko (`com.ziro.veil.gecko`) 是基于 **Mozilla GeckoView 161** 真内核的下一代多容器隔离与官方 WebExtension 浏览器，与轻量版 Veil (`com.ziro.veil`) 和平并存。

## 里程碑进度

### Milestone 1 · v0.2.0-alpha.1（已完成）
- **独立 Gradle 8 工程 (`gecko-app/`)**：AGP `8.7.3` + Gradle `8.11.1` + `geckoview-arm64-v8a:161.0.20261118180411`。
- **真 GeckoView 161 浏览器宿主**：地址栏、安全状态锁、搜索智能识别、加载进度条、多标签抽屉、全屏视频、下载接管、Web Prompt（alert/confirm/prompt/select/file）。
- **原生多容器强隔离**：基于 `GeckoSessionSettings.Builder.contextId("veil_" + id)` 实现内核级 Cookie / DOM Storage / IndexedDB / ServiceWorker 隔离，支持一键清除容器存储 (`StorageController.clearDataForSessionContext`)。
- **每容器独立代理真并行**：内置系统 WebExtension `veil-proxy-router@ziro.veil`，通过 `browser.proxy.onRequest` + `webRequest.onAuthRequired` + `runtime.connectNative` 实现多容器同时并行不同 HTTP / SOCKS5 代理。
- **官方 `WebExtensionController` 插件中心**：支持 `PromptDelegate`、`ActionDelegate` / `TabDelegate`、精选 XPI 一键直装、AMO 嗅探横幅、本地 `.xpi` 导入。

### Milestone 2 · v0.2.0-beta.1（已完成）
- **完整 Veil UI & 交互体验移植**：
  - 极简顶部地址栏（隐私盾牌弹窗、胶囊地址框+容器角标+刷新/停止、扩展徽标+快捷弹窗菜单、细进度条）；
  - 自适应明暗主题 Veil 交互主页（`home.html` + `VeilHomeServer` 本地服务，支持自定义容器绑定快捷方式、长按编辑、最近书签与常用站点）；
  - 底部 5 键工具栏上方 **29dp 可折叠智能同站过滤容器切换条**、多标签页卡片抽屉、4×2 分页 `BrowserMenuSheet` 菜单；
  - 完整深色/浅色模式与双语（简体中文 / English）实时切换、页内查找 (`getFinder()`)、桌面模式、全屏沉浸式浏览、标签会话持久化恢复。
- **Mihomo 全协议订阅与多容器真并行代理**：
  - 集成 `MetaCubeX/mihomo v1.19.34` (`libmihomo.so`)，支持 Clash YAML / Base64 / VLESS / VMess / Trojan / SS / Hysteria2 / TUIC 订阅解析；
  - 批量 4 路测速 + `ipquery.io` / `ip-api` 双源 IP 纯净度检测；
  - `VeilMihomoEngine.startMultiContainerRouting` 为每个绑定节点的容器分配独立 `127.0.0.1:<port>` listener，并通过 `veil-proxy-router` 同步实现多容器并发不同节点。
- **完整浏览器生产力套件**：
  - 容器隔离书签（含 Netscape HTML 导入/导出）、按容器过滤历史记录；
  - 下载管理 (`VeilGeckoDownloadsSheet` + `DownloadManager`)、容器绑定 + 独立 PWA 模式桌面快捷方式；
  - APK 体积压缩优化（`useLegacyPackaging = true` + `extractNativeLibs="true"`）。

### Milestone 3 · v0.2.0-rc / 正式版（计划中）
- 扩展按容器启用策略与图标缓存优化；
- 每容器时区/语言/User-Agent 细粒度指纹面板；
- 自动化 UI/Instrumentation 回归测试覆盖。
