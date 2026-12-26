# L6Download v1.7.0 & L6Helper v1.1.0

面向吉利银河 L6（G733 / Android 11 / Flyme Auto 2.3.1）的**双端局域网协同工具套件**。请在驻车时操作，仅连接本人管理的车机，并确保处于可信局域网或手机热点环境。

---

## v1.7.0 / v1.1.0 核心升级

1. **通用「安装时可选赋予应用全部权限」+ 逐项写后回读校验**：
   - **默认关闭**：所有通道统一带 `-g`（`pm install --user 0 -r -t -g`），仅授予基础运行时权限，不触碰任何高级 `appops`、无障碍、电池优化白名单或 ADB 特殊权限；
   - **开启后全自动 5 类分类赋权**（完全基于目标 APK 自身 `AndroidManifest.xml` 声明，不硬编码包名）：
     1. 运行时危险权限（`RUNTIME`）：自动按车机当前系统 API 级别过滤不支持的 Android 12+/13+ 权限（如 `READ_MEDIA_VIDEO`、`BLUETOOTH_SCAN`）标 `SKIPPED_UNSUPPORTED` 不报错；
     2. 高级 `appops`（`APPOPS`）：悬浮窗、所有文件访问、修改系统设置、使用情况、安装未知应用、通知权限、精确闹钟；
     3. 受控特殊 `development` 权限（`SPECIAL_ADB`）：严格白名单 `READ_LOGS` / `WRITE_SECURE_SETTINGS` / `DUMP`（仅限 `<uses-permission>` 显式声明，绝不误授组件 `android:permission="DUMP"`，严禁破坏性系统权限）；
     4. 电池优化白名单（`BATTERY_WHITELIST`）：自动加入 `deviceidle whitelist` 并回读验证；
     5. 无障碍与通知监听服务（`ACCESSIBILITY` / `NOTIFICATION_LISTENER`）：安全追加并完整保留原有已启用服务，双回读确认；高危组件（设备管理员 / VPN / 输入法）严禁自动启用，仅标 `MANUAL_REQUIRED` 提示手动前往系统设置开启；
   - 三通道协同（车机插件主推 + Telnet / 无线 ADB 兜底一致），手机首页实时展示所选 APK 的权限摘要。
2. **车机插件重构为「异步串行安装队列 + 轮询终态」并修复 P0-02**：
   - `POST /api/v1/install` 校验空间、配额与 SHA-256 后立刻入单线程串行队列并返回 `HTTP 202` + `jobId`，新增 `GET /api/v1/install/jobs/<jobId>` 轮询终态；
   - 大包安装超时放宽至 **900,000ms（15 分钟）**，根治 258MB+ 大包触发超时假失败；
   - 彻底修复 `LocalTlsAdbShellEngine` 中安装命令内层 `exit` 跳过外层 marker 帧与缺失 rc 默认当 0 的问题；严格区分 `NOT_DISPATCHED` 与 `DISPATCHED_UNCERTAIN`，已派发 `pm install` 绝不允许二次重复安装。
3. **全面安全与体验加固**：
   - **凭证强绑定目标车机身份（P0-01）**：配对凭证绑定 `host` + `port` + `deviceId`，切换目标车机地址/端口后立即禁止携带旧 Bearer Token 发请求，并禁用 HTTP 跨源重定向；
   - **车机端运行日志彻底不跳底（P2-01）**：`onStop()` 停止倒计时刷新，仅日志版本号变化时更新文本并保留用户滚动位置，增加 32,000 字符硬上限；
   - **401 自动切回重配、取消任务防锁死、清晰 `INSTALL_FAILED_*` 人话提示**，以及升级清理时机调整、RootService 对端 `uid == 0` 校验、`adb_keys` 同目录原子替换与备份数限制（最多 5 份）、RSA 密钥对同源签名校验、配对写盘错误显式回报、手机回传纯数字 IP 校验与 AGP `BuiltArtifactsLoader` 确定性内嵌校验。

---

## 双模块架构

| 模块 | 应用名 | 包名 | 版本 | 运行位置 | 职责 |
|---|---|---|---|---|---|
| `:app` | **L6Download** | `com.flymeauto.apkinstaller` | `1.7.0` (`versionCode=14`) | 手机端 | 内置 `L6Helper 1.1.0` 一键部署/升级，支持三通道装包、APK 清单解析与可选全量权限授予、异步轮询进度展示、悬浮窗权限与本机无线 ADB 状态管理 |
| `:car-helper` | **L6Helper** | `com.flymeauto.carhelper` | `1.1.0` (`versionCode=4`) | 车机端 | 经 `[::1]:23` 自举本机受控 `RootService`、本机无线调试 TLS ADB Shell (`uid=0`)、单线程异步串行安装队列、通用 5 类权限授予与回读引擎、受控局域网 API（默认端口 `18623`） |

---

## 本机无线 ADB Shell 原理（免远程 5555 ADB）

在无对公 USB 且不开放远程 TCP 5555 的车机环境中，`:car-helper`（L6Helper）在车机**本机独立自洽**完成提权与调试通道建立：

1. **本机 RootService 自举**：显式连接车机 IPv6 回环 `[::1]:23`（`busybox telnetd`），以 `app_process` 拉起本机 `uid=0` 受控守护进程；服务端与客户端双向校验 `LocalSocket.getPeerCredentials()`（客户端要求服务端 `uid == 0`，服务端仅放行 `uid == 0` 或同 `appId`），不改动 SELinux，不暴露无限制任意 Shell。
2. **开启本机无线调试与发现活跃随机 TLS 端口**：经 RootService 启用 `adb_enabled=1`、`adb_wifi_enabled=1`、`persist.adb.tls_server.enable=1`；优先读取 `service.adb.tls.port` 并强制执行明文 ADB `CNXN → A_STLS` 握手确认，未通过时扫描 `/proc/net/tcp` 与 `/proc/net/tcp6` 候选端口逐个校验并退避轮询。
3. **持久密钥 + 原子写入 `adb_keys` + `root:` 提权与全新实例重连**：在 `noBackupFilesDir` 生成同源持久 RSA-2048 密钥与自签 X.509 证书（重载时校验私钥与证书公钥同源签名匹配），每次连接均创建全新底层 TLS 客户端实例连接 `127.0.0.1:<tls_port>`；未授权时经 RootService 同目录原子替换 `/data/misc/adb/adb_keys`（最多保留 5 份旧备份、去重旧条目、`0640`、`1000:2000`、`restorecon`、回读校验），重启 `adbd` 后重连并发送 `root:` 获取 `uid=0` 本机 ADB Shell。
4. **防公网 IPv6 裸奔与强鉴权**：车机端局域网 API（默认 `18623`）强制限制仅允许**私网 IPv4** 或 **与车机同 `/64` 前缀的 IPv6** 访问；除健康检查与首次 6 位码配对外全部强制 256-bit Bearer Token 鉴权，支持一键撤销全部已配对设备。

---

## 首次一键部署与配对流程

1. **选择车机**：在手机端 L6Download 1.7.0 首页点击银河车机卡片，输入或扫描车机地址。
2. **一键部署车机插件**：
   - 切至「更多能力」→ 点击顶部 **「车机插件（L6Helper）」** 主入口卡片；
   - 点击 **「一键部署车机插件」**，手机端自动校验内置 `L6Helper v1.1.0`、推送安装到车机，并在安装完成后自动清理旧守护进程并拉起新版配对界面。
3. **输入 6 位配对码**：
   - 查看车机屏幕显示的 6 位数字配对码，在手机端输入并点击 **「配对连接」**；
   - 配对完成后可直接开启 **「设为首页默认通道」**，后续装包（可选开启「安装时赋予应用全部权限」）与悬浮窗授权一键直达。

---

## 编译与单元测试（云端 / Gradle 构建命令）

需要 JDK 17、Android SDK Platform 34、Build Tools 34.0.0 与项目自带 Gradle 8.5 Wrapper：

```bash
# 单跑 :app:assembleDebug 也会自动先编译 :car-helper:assembleDebug 并确定性内嵌至 assets/embedded/l6helper.apk
./gradlew :app:assembleDebug --stacktrace

# 运行双模块全部 JVM 单元测试 + 编译双模块 Debug APK
./gradlew :app:testDebugUnitTest :car-helper:testDebugUnitTest :app:assembleDebug :car-helper:assembleDebug --stacktrace
```

Windows PowerShell：

```powershell
.\gradlew.bat :app:testDebugUnitTest :car-helper:testDebugUnitTest :app:assembleDebug :car-helper:assembleDebug
```

输出产物路径（供云端 CI / 构建环境使用）：
- 手机端 L6Download v1.7.0（已内嵌 `L6Helper v1.1.0`）：`app/build/outputs/apk/debug/app-debug.apk`
- 车机端 L6Helper v1.1.0：`car-helper/build/outputs/apk/debug/car-helper-debug.apk`
- 正式签名包需显式提供 `RELEASE_STORE_FILE`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 环境变量或 Gradle 属性（支持统一基于工程根目录解析相对路径），严禁将密钥提交进仓库。
