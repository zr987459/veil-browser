# Veil Browser 演进路线图 (`ROADMAP.md`)

---

## Phase 0：基础设施搭建与云端 CI 首次出包（当前阶段）
- [x] 创建公开仓库 `zr987459/veil-browser`，保留上游 `AcidGr/Acid-Browser` MIT LICENSE 与归属声明
- [x] 建立永久发布签名体系（本地密钥库隔离保存 + GitHub Secrets 注入）
- [x] 完成独立包名 `com.ziro.veil`、`FileProvider` authority `com.ziro.veil.fileprovider` 与应用名 `Veil` 适配（与原版零冲突并存）
- [x] 打通 `build.sh` / `test.sh` 对本地 Debian SDK 与 GitHub Ubuntu Runner SDK（`dx`/`d8`）的双环境兼容
- [x] 建立 `.github/workflows/build-apk.yml` 云端 CI 自动测试、编译、签名与产物归档流水线

---

## Phase 1：双指缩放防溢出 + 网页安装到桌面 + 基础防泄漏
- [ ] 双指缩放全场景修复：覆盖 `user-scalable=no` 强制解锁、嵌套滚动与组件防横向溢出
- [ ] 缩放状态下原生触摸坐标与 DOM `agent_bridge` 几何坐标对齐校验
- [ ] 网页安装到桌面（PWA Shortcut）：解析 Web App Manifest / 图标并调用 `ShortcutManager` 创建独立桌面入口
- [ ] 基础防泄漏加固：移除 `WebView` `X-Requested-With` 包名泄漏、收紧外部 URI/Clipboard/传感器访问边界

---

## Phase 2：无指纹确定性引擎 + WebRTC 防泄漏
- [ ] 容器级指纹配置模型（Profile Seed）：确定性生成 UA / Platform / HardwareConcurrency / DeviceMemory / Screen / Locale / Timezone
- [ ] Early-Injection 注入管线：确保所有指纹 Hook 在页面首行脚本执行前生效并覆盖 iframe/Worker 边界
- [ ] Canvas / WebGL / AudioContext / FontMetrics / ClientRects 确定性微扰动算法与自检页验证
- [ ] WebRTC 防泄漏开关与 ICE 候选过滤策略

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
