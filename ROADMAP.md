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

## Phase 3：多容器多进程独立代理
- [ ] 容器管理器 UI 与数据结构：支持新建、切换、克隆、清除容器配置与独立数据目录
- [ ] Android 多进程/独立 `DataDirectorySuffix` Cookie 与 WebStorage 彻底隔离
- [ ] 单容器级 HTTP / SOCKS5 独立代理通道与认证支持（本地轻量化代理转发与连接池隔离）
- [ ] `AboutSheet` / `AppUpdateChecker` 切换至 `zr987459/veil-browser` Releases 源

---

## Phase 4：对齐 Pi 浏览器自动化平替
- [ ] `HttpControlServer` / MCP 网关支持 `containerId` 参数与跨容器并发调度
- [ ] 增强 `agent_bridge.js` DOM 语义蒸馏、Shadow DOM / 同源 iframe 穿透与抗风控事件派发
- [ ] 对齐 Pi 浏览器控制协议（Open/Read/Run/Batch/Upload/Download/Container 管理），实现低延迟全自动平替
