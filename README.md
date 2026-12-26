# L6Download v1.5.1 & L6Helper v1.0.1

面向吉利银河 L6（G733 / Android 11 / Flyme Auto 2.3.1）的**双端局域网协同工具套件**。请在驻车时操作，仅连接本人管理的车机，并确保处于可信局域网或手机热点环境。

---

## 双模块架构

| 模块 | 应用名 | 包名 | 版本 | 运行位置 | 职责 |
|---|---|---|---|---|---|
| `:app` | **L6Download** | `com.flymeauto.apkinstaller` | `1.5.1` (`versionCode=11`) | 手机端 | 支持三通道（车机插件 / Telnet / 无线 ADB）推送安装 APK、部署并拉起车机插件、管理悬浮窗权限、监控车机本机无线 ADB Shell 状态 |
| `:car-helper` | **L6Helper** | `com.flymeauto.carhelper` | `1.0.1` (`versionCode=2`) | 车机端 | 经 `[::1]:23` 自举本机受控 `RootService`、实现本机无线调试 TLS ADB Shell (`uid=0`)、提供受控局域网 HTTP/JSON API（默认端口 `18623`）与车机本地悬浮窗管理界面 |

---

## 本机无线 ADB Shell 原理（免远程 5555 ADB）

在无对公 USB 且不开放远程 TCP 5555 的车机环境中，`:car-helper`（L6Helper）在车机**本机独立自洽**完成提权与调试通道建立：

1. **本机 RootService 自举**：显式连接车机 IPv6 回环 `[::1]:23`（`busybox telnetd`，注：`127.0.0.1:23` 受 `iptables` 限制不通），执行专属目录 `starter.sh`，以 `setsid nohup /system/bin/app_process /system/bin com.flymeauto.carhelper.root.RootServiceMain` 拉起本机 `uid=0` 受控守护进程；通过抽象 Unix 域套接字 `l6helper_rootsvc` + `LocalSocket.getPeerCredentials()` 仅放行 `uid=0` 或本应用同 `appId`，不改动 SELinux，不暴露无限制任意 Shell。
2. **开启本机无线调试与发现活跃随机 TLS 端口**：经 RootService 启用 `adb_enabled=1`、`adb_wifi_enabled=1`、`persist.adb.tls_server.enable=1`；优先读 `getprop service.adb.tls.port` 并强制执行明文 ADB `CNXN → A_STLS` 握手确认（绝不采纳已过期端口），未通过时扫描 `/proc/net/tcp` 与 `/proc/net/tcp6` 候选端口逐个做 `A_STLS` 校验并退避轮询。
3. **持久密钥 + 原子写入 `adb_keys` + `root:` 提权与全新实例重连**：在 `noBackupFilesDir` 生成同源持久 RSA-2048 密钥与自签 X.509 证书，每次连接均创建全新底层 TLS 客户端实例连接 `127.0.0.1:<tls_port>`；未授权时经 RootService 原子备份并写入 `<base64 pubkey> l6helper@adb` 至 `/data/misc/adb/adb_keys`（去重旧条目、`0640`、`1000:2000 system:shell`、`restorecon`、回读校验），重启 `adbd` 后重连并发送 `root:` 获取 `uid=0` 本机 ADB Shell（提权后强制销毁旧连接、等待 3s 并执行最多 5 次重新发现端口与全新实例重连校验）；若本机 TLS 临时异常，受控白名单 RootService 兜底核心权限与安装操作。
4. **防公网 IPv6 裸奔与强鉴权**：车机端局域网 HTTP API（默认 `18623`）强制限制仅允许**私网 IPv4** 或 **与车机同 `/64` 前缀的 IPv6** 访问；除 `/api/v1/health` 与 `/api/v1/pair` 外全部强制 256-bit Bearer Token 鉴权，首次配对使用带有效期与防爆破限频的一次性 6 位数字配对码，支持一键撤销全部已配对设备。

---

## 首次部署与配对流程

1. **安装车机端插件**：
   - 在手机端 L6Download 1.5.1 首页填写或扫描车机地址（保持 Telnet 端口 `23`）；
   - 进入「车机插件（L6Helper）」面板，点击「选择插件 APK」选中 `:car-helper` 编译出的 APK（自动核对包名 `com.flymeauto.carhelper` 与版本，防误装普通包）；
   - 点击「Telnet 安装插件」推送安装至车机。
2. **一键拉起与 6 位码配对**：
   - 点击「一键拉起车机插件界面」（经 Telnet 执行 `am start -n com.flymeauto.carhelper/.MainActivity`），车机屏幕将自动展示局域网地址、端口（默认 `18623`）与 6 位配对码；
   - 在手机端输入 6 位配对码点击「配对绑定」，手机端将持久化保存 Bearer Token 至 `noBackupFilesDir`（禁云备份）并自动拉取车机本机无线 ADB Shell 状态。
3. **日常使用（车机插件通道，推荐）**：
   - 点击「切换首页为『车机插件（推荐）』通道」；
   - **安装 APK**：直接流式上传至 `/api/v1/install`，带进度显示与强制 SHA-256 摘要校验，安装后自动清理车机临时文件；
   - **悬浮窗权限**：实时拉取 `/api/v1/apps` 展示车机第三方应用名称、版本与当前悬浮窗状态，一键开关经 `/api/v1/overlay/set` 单包写入（仅 user 0）并独立回读校验；
   - **保留兜底通道**：首页与悬浮窗页继续完整保留「Telnet」与「无线 ADB」通道。

---

## 编译与单元测试（云端 / Gradle 双模块命令）

需要 JDK 17、Android SDK Platform 34、Build Tools 34.0.0 与项目自带 Gradle 8.5 Wrapper：

```bash
# 运行双模块全部 JVM 单元测试 + 编译双模块 Debug APK
./gradlew :app:testDebugUnitTest :car-helper:testDebugUnitTest :app:assembleDebug :car-helper:assembleDebug --stacktrace
```

Windows PowerShell：

```powershell
.\gradlew.bat :app:testDebugUnitTest :car-helper:testDebugUnitTest :app:assembleDebug :car-helper:assembleDebug
```

输出产物路径（供云端 CI / 构建环境使用）：
- 手机端 L6Download v1.5.1：`app/build/outputs/apk/debug/app-debug.apk`
- 车机端 L6Helper v1.0.1：`car-helper/build/outputs/apk/debug/car-helper-debug.apk`
- 正式签名包需显式提供 `RELEASE_STORE_FILE`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 环境变量或 Gradle 属性，严禁将密钥提交进仓库。
