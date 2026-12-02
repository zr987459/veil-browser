# Veil Browser 演进路线图 (`ROADMAP.md`)

---

## Phase 0：基础设施搭建与云端 CI 首次出包（当前阶段）
- [x] 创建公开仓库 `zr987459/veil-browser`，保留上游 `AcidGr/Acid-Browser` MIT LICENSE 与归属声明
- [x] 建立永久发布签名体系（本地密钥库隔离保存 + GitHub Secrets 注入）
- [x] 完成独立包名 `com.ziro.veil`、`FileProvider` authority `com.ziro.veil.fileprovider` 与应用名 `Veil` 适配（与原版零冲突并存）
- [x] 打通 `build.sh` / `test.sh` 对本地 Debian SDK 与 GitHub Ubuntu Runner SDK（`dx`/`d8`）的双环境兼容
- [x] 建立 `.github/workflows/build-apk.yml` 云端 CI 自动测试、编译、签名与产物归档流水线

---

## Phase 1：双指缩放防溢出 + 网页安装到桌面 + 基础防泄漏（当前阶段）
- [x] 构建管线升级至 `compileSdk = android-34`，接入按需缓存的 `androidx.webkit:webkit:1.12.1` + `d8 --min-api 24` 无冲突打包
- [x] 双指缩放全场景修复（`VeilPinchZoom`）：布局重排缩放（25%–300%）、防横向溢出 CSS 与 `MutationObserver`、桌面视口协同共存、按 Tab 记忆缩放与点击重置胶囊
- [x] 缩放状态下原生触摸坐标与 DOM `agent_bridge` 几何坐标对齐校验
- [x] 网页安装到桌面（`WebAppShortcutManager`）：探测 Manifest / 图标并异步缩放、支持 `ShortcutManager` (API 26+) 与 `INSTALL_SHORTCUT` (API 24–25) 固定桌面，支持 Standalone PWA 独立窗口模式
- [x] 基础防泄漏加固：`X-Requested-With` 头清除（`WebSettingsCompat`）、UA `; wv` / `Version/x.x` 净化、非脚本页免注入 `page_bootstrap.js` 与 `__acid_gm_host__` 原生桥、外部 Intent URI Scheme 白名单收紧

---

## Phase 2：无指纹确定性引擎 + WebRTC 防泄漏 + 隐身控制台（当前阶段）
- [x] 容器级指纹配置模型（`VeilContainerEnv`）：9 套区域预设（`native` / `auto` / `cn-zh` / `us-en` / `us-west` / `uk-en` / `jp-ja` / `ca-en` / `au-en`）、32-bit Seed 确定性设备映射、JSON 持久化与 `UserAgentMetadata` / `Accept-Language` 请求头对齐
- [x] Document-Start 注入管线（`VeilAntiDetectJs` + `BrowserController`）：基于 `addDocumentStartJavaScript`（`TabSession` 管理 `ScriptHandler` + 老版本 `onPageStarted` 回退），覆盖 `iframe` 与 Blob `Worker` 边界，隐身模式彻底隐藏 `__acid_gm_host__`
- [x] `navigator.*`、DST 精确 `Date`/`Intl` 时区、Canvas 2D / WebGL / AudioContext 确定性微扰动、`Screen`/DPR 与 `Function.prototype.toString` 原生签名伪装
- [x] WebRTC 防泄漏开关（`sanitize` 中继隔离与 SDP/ICE 过滤 / `block` 彻底禁用 / `off` 原机直连）
- [x] 隐身防指纹控制台（`VeilFingerprintSheet`）：状态总览卡、区域预设胶囊、WebRTC 切换、一键轮换指纹与 BrowserLeaks / PixelScan 检测页直达

---

## Phase 3A：多容器存储隔离 + 单容器独立代理隧道 + 快捷方式容器绑定（当前阶段）
- [x] 多容器数据层与 `ProfileStore` 隔离（`VeilContainerManager`）：内置 `"default"` 与自定义容器 `"c1"`, `"c2"`, ...（8 色轮转色标、`keep` 生命周期策略、独立 `VeilContainerEnv.Profile` 与 `proxyUrl`），`veil_containers.json` 持久化并自动迁移 Phase 2 `veil_container_env.json`；非默认容器基于 `WebViewFeature.MULTI_PROFILE` + `WebViewCompat.setProfile(webView, "veil_" + id)` 实现 `CookieManager` / `WebStorage` / `IndexedDB` / 缓存完全隔离与 `ProfileStore.deleteProfile` 清理
- [x] HTTP / SOCKS5 远程 DNS 本地代理隧道与热切换（`VeilProxyTunnel` + `VeilProxyManager`）：`127.0.0.1` 随机端口监听本地无认证 HTTP/`CONNECT`、支持 UTF-8 账密认证与 SOCKS5 `ATYP=0x03` 远程 DNS（永不回传 `407`）；基于 `WebViewFeature.PROXY_OVERRIDE` + `ProxyController.setProxyOverride` 热切换且严格绕过 `127.0.0.1`/`localhost`/`::1`/`<local>`（保护端口 `3090` 的 `HttpControlServer`），支持 6 秒超时独立隧道出口探测 `testProxyAsync`
- [x] 每标签容器绑定与持久化（`BrowserController` + `TabSessionRepository`）：支持 `openNewTabInContainer`、`onCreateWindow` 弹窗继承容器、切换标签自动同步 `VeilProxyManager` 并冻结不匹配后台标签防串线、`VeilFingerprintSheet` 编辑当前激活标签所属容器指纹
- [x] 多容器管理控制台与界面角标（`VeilContainerSheet` + `BrowserActivity` + `TabsOverviewView`）：主菜单入口、地址栏可点击彩色容器角标、标签总览容器标签、容器创建/编辑/轮换指纹/代理探测/删除确认（保护 `"default"`）及完整中英双语适配
- [x] PWA 桌面快捷方式容器绑定（`WebAppShortcutManager` + `BrowserActivity`）：添加弹窗支持绑定当前容器、携带 `EXTRA_VEIL_CONTAINER_ID` 与按容器区分的快捷方式 ID，启动自动路由 `openNewTabInContainer`

---

## Phase 3A.2：底部同站多账号快捷切换条 + 隔离容器 Cookie 提取/保险箱 + 双层登录态保活（当前阶段）
- [x] 底部同站多账号快捷切换条（`BrowserActivity` + `AcidSettings.SHOW_ACCOUNT_STRIP`）：保持底部 5 键主工具栏简洁克制外观，在其上方提供可开关的多账号胶囊条；按 eTLD+1 高亮当前容器与同站已打开账号，支持一键秒切/跨容器新开、长按快捷菜单与 `＋` 快速新建随机指纹账号容器，全屏/PWA 模式自动隐藏
- [x] 隔离容器 Cookie 提取/注入与本地保险箱（`VeilCookieManager` + `VeilContainerManager.getCookieManagerForContainer`）：严格锁定容器 `ProfileStore` 隔离读取含 `HttpOnly` Cookie，支持 Header / Cookie-Editor JSON 双向编解码、`localStorage` 提取及 `veil_cookie_vault.json` 保险箱快照保存/还原
- [x] 双层登录态保活引擎（`VeilKeepAliveManager` + `VeilKeepAliveService`）：页面结束/切标签/退后台自动刷盘 + 按 `containerId × site` 经独立代理隧道定时轻量心跳（5/15/30/60m ±15% 抖动、多 `Set-Cookie` 写回、401/403/登录跳转感知）及可立即 `stopSelf()` 的低打扰前台服务
- [x] Cookie 与保活双标签控制台（`VeilCookieKeepAliveSheet`）：收纳于底部主菜单「Cookie 与保活」磁贴及底部账号胶囊长按菜单，不额外占用主工具栏视觉焦点；覆盖中英双语适配与 `TestRunner` 第 38 项全链路回归验证

---

## Phase 3A.3：内置 Mihomo 多协议代理订阅 + 批测延迟 + IP 纯净度检测（当前阶段）
- [x] 构建管线内置 Mihomo ARM64 核心（`scripts/fetch-mihomo.sh` + `build.sh` + `.github/workflows/build-apk.yml` + `AndroidManifest.xml`）：按需缓存并打包 `MetaCubeX/mihomo v1.19.34` 至 `lib/arm64-v8a/libmihomo.so`，开启 `extractNativeLibs="true"`，仓库零二进制提交并支持 `SKIP_MIHOMO=1`
- [x] 按需轻量化 Mihomo 运行时（`VeilMihomoEngine`）：纯直连与 `http`/`socks5` 节点零子进程开销；非直接协议生成极简 `127.0.0.1` 混合监听 `config.yaml`，支持单节点常驻与单进程最多 24 节点并发批测 `BatchProbeSession`，应用退出彻底强杀回收
- [x] 多格式订阅解析与持久化（`VeilProxySubscriptionManager`）：`veil_proxy_subscriptions.json` 持久化，支持 Clash YAML（flow/block 嵌套）、Base64 与明文链接（`http`/`https`/`socks5`/`ss`/`vmess`/`vless` Reality/`trojan`/`hysteria2`/`tuic`），支持 `clash.meta/v1.19.34` UA 直连/代理拉取与 `Subscription-Userinfo` 流量到期解析
- [x] 端到端延迟与双源 IP 纯净度探测（`VeilNodeProbeManager`）：经节点实际代理端口并发探测 `cp.cloudflare.com/generate_204` 延迟与 `ipquery.io` / `ip-api.com` 纯净度（0–100 分 + 原生住宅/移动/商宽/机房/高危标签 + 国家/城市/ISP/时区）
- [x] 全链路 `veil-node://<nodeId>` 路由与控制台集成（`VeilProxySubscriptionSheet` + `VeilContainerSheet` + `VeilProxyManager` + `VeilKeepAliveManager` + `BrowserMenuSheet`）：支持节点一键选入容器并自动匹配区域指纹预设、订阅管理/搜索/排序/批测、中英双语适配与 `TestRunner` 第 39 项全链路回归验证

---

## Phase 3A.4–3A.5：书签容器绑定、幽灵容器消除、容器隔离历史与隐私权限中心（当前阶段）
- [x] 书签容器绑定与智能路由（`BrowserDataStore` + `NetscapeBookmarkCodec` + `BookmarksHistorySheet` + `BrowserController`）：支持按容器绑定书签、主页/书签打开时同容器同 URL 自动复用标签、三层优先级底部容器胶囊点击与折叠状态持久化（`ACCOUNT_STRIP_COLLAPSED`）
- [x] 消除幽灵 `default` 容器（`VeilCookieManager.hasMeaningfulSessionCookie` + `BrowserController.resolveVisibleStripContainers`）：过滤 CDN/统计/UI偏好/CSRF 匿名 Cookie 门控、惰性自愈清理陈旧 `knownSiteHosts`、胶囊长按一键「清除本网站数据并移出」（Cookie + `WebStorage` + `knownSiteHosts` + 可选保活规则）
- [x] 按容器隔离的浏览历史（`HistoryRepository` + `BrowserDataStore` + `BookmarksHistorySheet`）：持久化 `containerId` 并按 `(url, containerId)` 独立去重；历史页提供容器过滤胶囊条（默认当前容器）、「全部」视图容器角标、容器安全打开路由与清空当前容器历史，删除容器同步清理对应历史
- [x] 站点权限与隐私数据中心（`VeilSitePrivacyManager` + `VeilPrivacyCenterSheet` + `BrowserController` + `BrowserActivity`）：支持麦克风/摄像头/定位/DRM 按 `containerId × origin` 独立授权、原生三选弹窗串联动态运行时权限申请、阻止第三方 Cookie、GPC（`Sec-GPC: 1` + `navigator.globalPrivacyControl`）、禁止媒体自动播放与默认拒绝定位/摄像头，提供主菜单/盾牌长按/容器胶囊三入口与 `TestRunner` 第 40–41 项回归验证

---

## Phase 3A.6：Chrome/Edge 双商店扩展中心 + 轻量 CRX 运行时 + 油猴脚本增强（当前阶段）
- [x] Chrome / Edge 双商店 CRX 解析与安全安装引擎（`VeilExtensionManager`）：支持商店详情页/裸 ID 解析、经当前容器 `VeilProxyManager` 代理拉取或本地 `.crx`/`.zip` 导入、CRX2/CRX3 头剥离、Zip-Slip/文件数/解压容量三重防线、MV2/MV3 `manifest.json` + `_locales`（`__MSG_*__`）解析、三级兼容性评级与 `veil_extensions.json` 持久化
- [x] 轻量 WebView 扩展运行时与独立 Popup（`VeilExtensionRuntime` + `VeilExtensionPopupDialog`）：支持 `<all_urls>` / 通配符 / `exclude_matches` 注入 CSS/JS、`chrome.*`/`browser.*` API 垫片（`runtime`/`storage`/`i18n`/`tabs`/容器隔离 `cookies`）及 `https://veil-ext.local/<extId>/...` 本地拦截弹窗
- [x] 统一扩展应用中心、零 CDN DevTools 与商店自动探测横幅（`VeilExtensionsHubSheet` + `VeilDevToolsJs` + `BrowserMenuSheet` + `BrowserActivity`）：收纳已安装扩展、当前页油猴脚本/命令、8 项快捷工具（含零外部 CDN 本地 DevTools 与页内查找）与 4 大商店；访问 Chrome/Edge 商店详情页自动弹出底部一键安装横幅
- [x] 油猴脚本全面升级（`UserscriptMeta` + `UserscriptManager` + `UserscriptHttpHandler` + `UserscriptSheet`）：`userscripts_meta.json` 持久化 `allowInStealth` 实现隐身模式按脚本精确放行、`GM_xmlhttpRequest` 自动经容器代理端口并读写隔离容器 Cookie、支持新建脚本模板编辑/URL 安装/脚本市场/一键检查更新及 `TestRunner` 第 42 项回归验证

---

## Phase 3A.7：Google 登录兼容模式 + 零原生桥隔离 + 大型扩展流式解包（已完成）
- [x] 全容器 `UserAgentMetadata` 净化（`VeilContainerEnv`）：默认容器手机模式下消除 `"Android WebView"` 品牌标识并替换为 `"Google Chrome"`
- [x] Google 认证域精准识别与零原生桥隔离（`VeilContainerEnv.isGoogleAuthUrl` / `UserscriptManager` / `VeilExtensionRuntime`）：`accounts.google.com`、`*.accounts.google.com`、`accounts.youtube.com` 与 `consent.google.com` 强制卸载 `__acid_gm_host__` 与 `__veil_ext_host__`；`VeilExtensionRuntime` 在普通页面亦改为仅在存在匹配启用扩展时按需挂载桥
- [x] 大型扩展限额扩容与流式直落盘解包（`VeilExtensionManager` + `VeilExtensionsHubSheet` + `BrowserActivity`）：下载上限提升至 80 MB（超时 45s）、解压上限提升至 200 MB / 10,000 文件；CRX 下载与本地导入全程走临时文件 + 流式 CRX 头跳过（`openZipStreamFromCrx` / `unpackCrxFileSafely`）彻底消除大包 OOM

---

## Phase 3A.8：Google 登录三档同源兼容修复 + MV3 异步扩展消息与受保护页提示（当前阶段）
- [x] Google 登录同源 WebView 绕过与三档热切换（`VeilSitePrivacyManager` + `VeilContainerEnv` + `VeilAntiDetectJs` + `BrowserController` + `VeilPrivacyCenterSheet`）：淘汰易穿帮的 Firefox UA 与 `window.chrome` 删除补丁，提供「Edge 兼容(推荐)」(`EdgA/` + `[GREASE, Chromium, Microsoft Edge]`)、「纯净 Chrome」(`[GREASE, Chromium, Google Chrome]`) 与「关闭」三档策略（含旧版布尔配置迁移），认证期间完整暂停 `VeilAntiDetectJs` Hook 并支持已开标签页热生效与刷新
- [x] MV3 扩展异步消息通道与常用垫片补全（`VeilExtensionRuntime`）：支持 `chrome.tabs.sendMessage` / `chrome.runtime.sendMessage` ↔ `onMessageAsync` 异步 `sendResponse`、`return true` 与 `Promise` 返回（`AsyncMessageWaiter` / 1800ms 等待 + 防死锁轮询回传），补全 `chrome.i18n`、`chrome.tabs.get`、`chrome.windows.getCurrent`、`chrome.runtime.getPlatformInfo` 与 `chrome.runtime.lastError`
- [x] 扩展弹窗受保护页友好提示与回归测试（`VeilExtensionPopupDialog` + `TestRunner` + `test_veil_antidetect.js`）：在 `accounts.google.com`、`chromewebstore.google.com`、`microsoftedge.microsoft.com` 与 `acid://` 等受保护页面展示明确副标题提示，更新 Test #43 并新增 Test #44 回归验证

---

## Phase 3B：多进程 / 更新源切换（后续规划）
- [ ] 多容器并发与跨容器多进程/独立 `DataDirectorySuffix` 进一步隔离探索
- [ ] `AboutSheet` / `AppUpdateChecker` 切换至 `zr987459/veil-browser` Releases 源

---

## Phase 4：对齐 Pi 浏览器自动化平替
- [ ] `HttpControlServer` / MCP 网关支持 `containerId` 参数与跨容器并发调度
- [ ] 增强 `agent_bridge.js` DOM 语义蒸馏、Shadow DOM / 同源 iframe 穿透与抗风控事件派发
- [ ] 对齐 Pi 浏览器控制协议（Open/Read/Run/Batch/Upload/Download/Container 管理），实现低延迟全自动平替
