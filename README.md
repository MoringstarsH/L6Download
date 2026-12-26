# L6Download v1.6.1 & L6Helper v1.0.2

面向吉利银河 L6（G733 / Android 11 / Flyme Auto 2.3.1）的**双端局域网协同工具套件**。请在驻车时操作，仅连接本人管理的车机，并确保处于可信局域网或手机热点环境。

---

## v1.6.1 / v1.0.2 核心升级

1. **真车实测修复本机无线 ADB Shell `Stream closed.` 竞态**：修复 `libadb-android` 在对端正常发送 `CLSE` 时抛 `IOException("Stream closed.")` 导致的误判与无效重试；改用带随机 marker 的精准收尾读取与全新 TLS 重连校验，稳定返回 `uid=0`。
2. **双保险清理升级残留旧 `RootServiceMain`**：`starter.sh` 拉起新守护进程前自动清理旧 `RootServiceMain` 并等待 `@l6helper_rootsvc` 释放；失败时附带 `rootsvc.log` 末行日志便于排错；手机端一键部署/升级前同步静默清理旧进程。
3. **内置车机插件 APK，真正一键部署**：`:app` 在 Gradle 构建阶段自动触发 `:car-helper` 编译，并将车机端 APK 与 SHA-256 元数据内嵌至 `assets/embedded/l6helper.apk` 与 `assets/embedded/l6helper-meta.json`。用户无需再手动下载或选择插件 APK，在手机端点击 **「一键部署车机插件」** 即可自动完成「准备内置包 → 推送安装 → 自动拉起车机端配对界面」三步闭环；检测到旧版插件时自动显示 **「一键升级车机插件（vX.Y.Z）」**。
4. **银河设计规范重构手机端交互**：
   - 修复顶栏裁切下方卡片问题，二级页面采用独立固定返回栏；
   - 「更多能力」恢复清爽的分组导航列表，「车机插件（L6Helper）」收口为高质感主入口卡片（含实时状态胶囊），点击进入独立二级详情页；
   - 「车机插件」二级详情页采用状态驱动渐进式引导（一键部署 → 6 位大字配对码输入 → 已连接快捷操作），移除主界面晦涩的内部技术术语，端口配置与外部插件包兜底收进可折叠的「高级设置」。

---

## 双模块架构

| 模块 | 应用名 | 包名 | 版本 | 运行位置 | 职责 |
|---|---|---|---|---|---|
| `:app` | **L6Download** | `com.flymeauto.apkinstaller` | `1.6.1` (`versionCode=13`) | 手机端 | 内置车机插件 APK 一键部署/升级，支持三通道（车机插件 / Telnet / 无线 ADB）推送安装 APK、管理车机悬浮窗权限与监控车机本机无线 ADB 状态 |
| `:car-helper` | **L6Helper** | `com.flymeauto.carhelper` | `1.0.2` (`versionCode=3`) | 车机端 | 经 `[::1]:23` 自举本机受控 `RootService`、实现本机无线调试 TLS ADB Shell (`uid=0`)、提供受控局域网 API（默认端口 `18623`）与车机本地悬浮窗管理界面 |

---

## 本机无线 ADB Shell 原理（免远程 5555 ADB）

在无对公 USB 且不开放远程 TCP 5555 的车机环境中，`:car-helper`（L6Helper）在车机**本机独立自洽**完成提权与调试通道建立：

1. **本机 RootService 自举**：显式连接车机 IPv6 回环 `[::1]:23`（`busybox telnetd`），以 `app_process` 拉起本机 `uid=0` 受控守护进程；通过抽象 Unix 域套接字 `l6helper_rootsvc` + `LocalSocket.getPeerCredentials()` 仅放行 `uid=0` 或本应用同 `appId`，不改动 SELinux，不暴露无限制任意 Shell。
2. **开启本机无线调试与发现活跃随机 TLS 端口**：经 RootService 启用 `adb_enabled=1`、`adb_wifi_enabled=1`、`persist.adb.tls_server.enable=1`；优先读取 `service.adb.tls.port` 并强制执行明文 ADB `CNXN → A_STLS` 握手确认，未通过时扫描 `/proc/net/tcp` 与 `/proc/net/tcp6` 候选端口逐个校验并退避轮询。
3. **持久密钥 + 原子写入 `adb_keys` + `root:` 提权与全新实例重连**：在 `noBackupFilesDir` 生成同源持久 RSA-2048 密钥与自签 X.509 证书，每次连接均创建全新底层 TLS 客户端实例连接 `127.0.0.1:<tls_port>`；未授权时经 RootService 原子备份并写入 `/data/misc/adb/adb_keys`（去重旧条目、`0640`、`1000:2000`、`restorecon`、回读校验），重启 `adbd` 后重连并发送 `root:` 获取 `uid=0` 本机 ADB Shell（提权后销毁旧连接、等待并重新发现端口后用全新实例重连校验）。
4. **防公网 IPv6 裸奔与强鉴权**：车机端局域网 API（默认 `18623`）强制限制仅允许**私网 IPv4** 或 **与车机同 `/64` 前缀的 IPv6** 访问；除健康检查与首次 6 位码配对外全部强制 256-bit Bearer Token 鉴权，支持一键撤销全部已配对设备。

---

## 首次一键部署与配对流程

1. **选择车机**：在手机端 L6Download 1.6.1 首页点击银河车机卡片，输入或扫描车机地址。
2. **一键部署车机插件**：
   - 切至「更多能力」→ 点击顶部 **「车机插件（L6Helper）」** 主入口卡片；
   - 点击 **「一键部署车机插件」**，手机端自动校验内置 `L6Helper v1.0.2`、推送安装到车机，并在安装完成后自动拉起车机端配对界面。
3. **输入 6 位配对码**：
   - 查看车机屏幕显示的 6 位数字配对码，在手机端输入并点击 **「配对连接」**；
   - 配对完成后可直接开启 **「设为首页默认通道」**，后续装包与悬浮窗授权一键直达。

---

## 编译与单元测试（云端 / Gradle 构建命令）

需要 JDK 17、Android SDK Platform 34、Build Tools 34.0.0 与项目自带 Gradle 8.5 Wrapper：

```bash
# 单跑 :app:assembleDebug 也会自动先编译 :car-helper:assembleDebug 并内嵌至 assets/embedded/l6helper.apk
./gradlew :app:assembleDebug --stacktrace

# 运行双模块全部 JVM 单元测试 + 编译双模块 Debug APK
./gradlew :app:testDebugUnitTest :car-helper:testDebugUnitTest :app:assembleDebug :car-helper:assembleDebug --stacktrace
```

Windows PowerShell：

```powershell
.\gradlew.bat :app:testDebugUnitTest :car-helper:testDebugUnitTest :app:assembleDebug :car-helper:assembleDebug
```

输出产物路径（供云端 CI / 构建环境使用）：
- 手机端 L6Download v1.6.1（已内嵌 `L6Helper v1.0.2`）：`app/build/outputs/apk/debug/app-debug.apk`
- 车机端 L6Helper v1.0.2：`car-helper/build/outputs/apk/debug/car-helper-debug.apk`
- 正式签名包需显式提供 `RELEASE_STORE_FILE`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 环境变量或 Gradle 属性，严禁将密钥提交进仓库。
