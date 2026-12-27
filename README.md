# L6Download v1.7.1 & L6Helper v1.1.1

面向吉利银河 L6（G733 / Android 11 / Flyme Auto 2.3.1）的**双端局域网协同工具套件**。请在驻车时操作，仅连接本人管理的车机，并确保处于可信局域网或手机热点环境。

---

## v1.7.1 / v1.1.1 核心升级与安全加固

1. **不可变 APK 快照、严格 AXML 解析与安装后实装核验**：
   - 手机端选包时生成一次性只读私有快照并绑定 SHA-256 摘要，消除预览与推送之间的 TOCTOU；
   - 手机与车机共享 `shared/` 严格二进制 AXML 解析器与授权校验逻辑（按需解码防字符串池 OOM、校验层级与命名空间、严禁单组件混入 `:` 或双引号 Shell 二次展开）；
   - 安装成功后严格核对车机实际安装包名、版本码、APK SHA-256、请求权限与已注册服务，任一不符即停止高级赋权；
   - 手机端显式区分「解析中 / 解析失败 / 解析完成」状态，切换 APK 自动重置「赋予全部权限」开关（不跨包静默持久化），解析失败时禁用全权勾选并仅执行 `-g` 基础安装；直连通道装完后若赋权阶段断线或异常，仍保留「安装已成功」事实并在 `finally` 中核实临时包清理。
2. **异步串行安装队列可靠性与资源配额加固**：
   - `InstallJobManager` 提升由 `CarHelperRuntime` 长期持有，跨 HTTP 端口切换/重启复用并延续不确定安装阻断状态；停服关闭时终结未启动排队任务、真实核实删除其 staging 文件并保留终态回执；
   - 读取上传体前原子预占队列槽位与分区双份磁盘配额（含 staging + `/data/local/tmp` 副本及余量，`usableSpace <= 0` 未知空间立即拒收）；
   - 手机上传前附带 `X-Install-Request-Id` 支持服务端请求去重；上传后丢 `HTTP 202` 或轮询遇 `401/403/404` 一律判 `UNCERTAIN`（`401` 并行触发重配），终态严格校验 `jobId` / `sha256` / `bytesReceived`，缺失 `status` 绝不默认 `FAILED`；
   - `/api/v1/status` 与 `/api/v1/health` 显式协商 `apiVersion` 与能力集（`asyncInstall` / `grantAllPermissions` / `requestDedup`），任何缺失合法 `jobId` 的 `202` 响应均判异常，仅 `SUCCEEDED` 返回成功；
   - 队列入队记录与派发同锁保严格 FIFO、动态更新排位，轮询区分排队时限与执行时限；Shell 输出改为增量 `O(N)` marker 扫描并对 Shell 流、权限明细条目与作业历史总字节施加硬上限。
3. **配对安全边界、撤销代次与运维体验加固**：
   - **安全边界说明**：为保持局域网无缝升级兼容，手机与车机插件之间当前采用**可信局域网明文 HTTP 通信（非 TLS 加密）**，因此严禁在公网或不可信共享网络下使用。系统在协议层实施多层防线：仅放行私网 IPv4 或与车机同 `/64` IPv6 来源、禁用 HTTP 跨源重定向、彻底移除无配对裸 Token 发送路径、配对凭证强绑定 `host + port + deviceId + carAndroidId/serverIdentity`（发送 Bearer Token 前先经无鉴权 `/health` 复核目标身份，且在响应头与 `status` 中持续核验）、首次配对遇 `401` 原子回滚不落盘、`CarHelperStore.clear()` 失败显式报错并阻断复用；
   - **撤销配对代次贯穿全链路**：`PairingAuthManager` 维护单调递增 `revocationEpoch`，长上传结束入队前、队列派发安装前、开始执行高级赋权前均复核代次，已撤销则取消未启动任务并核实清理；车机端撤销写盘失败时在 UI 明示失败并允许重试；
   - 独立 `/api/v1/permission/grant` 接口复用 `AppPermissionGrantEngine` 白名单、APK `<uses-permission>` 声明与用户 0 校验；
   - `TaskCoordinator` 按 `taskId` 严格隔离每个任务的资源与 `Job`（先关资源、更新终态，最后释放单飞锁；已取消状态下新登记句柄立即关闭；连接测试与摘要读取流纳入同一取消范围）；
   - `AdbKeysUpdater` 仅允许同目录 `ATOMIC_MOVE`（不支持时保留原件报错不降级）、严格校验 `chmod`/`chown`/`restorecon` 及超额备份删除退出码、核对原有公钥无丢失且备份数 ≤ 5；RootService 升级自动校验协议/构建版本并替换旧进程；IP 校验在 `trim`/去括号前拒绝单边括号与控制字符。

---

## 双模块架构

| 模块 | 应用名 | 包名 | 版本 | 运行位置 | 职责 |
|---|---|---|---|---|---|
| `:app` | **L6Download** | `com.flymeauto.apkinstaller` | `1.7.1` (`versionCode=15`) | 手机端 | 内置 `L6Helper 1.1.1` 一键部署/升级，支持三通道装包、不可变快照与清单解析、可选全量权限授予、异步轮询进度展示、悬浮窗权限与本机无线 ADB 状态管理 |
| `:car-helper` | **L6Helper** | `com.flymeauto.carhelper` | `1.1.1` (`versionCode=5`) | 车机端 | 经 `[::1]:23` 自举本机受控 `RootService`、本机无线调试 TLS ADB Shell (`uid=0`)、单线程异步串行安装队列、通用 5 类权限授予与回读引擎、受控局域网 API（默认端口 `18623`） |

---

## 本机无线 ADB Shell 原理（免远程 5555 ADB）

在无对公 USB 且不开放远程 TCP 5555 的车机环境中，`:car-helper`（L6Helper）在车机**本机独立自洽**完成提权与调试通道建立：

1. **本机 RootService 自举**：显式连接车机 IPv6 回环 `[::1]:23`（`busybox telnetd`），以 `app_process` 拉起本机 `uid=0` 受控守护进程；服务端与客户端双向校验 `LocalSocket.getPeerCredentials()`（客户端要求服务端 `uid == 0`，服务端仅放行 `uid == 0` 或同 `appId`）并校验协议与构建版本，不改动 SELinux，不暴露无限制任意 Shell。
2. **开启本机无线调试与发现活跃随机 TLS 端口**：经 RootService 启用 `adb_enabled=1`、`adb_wifi_enabled=1`、`persist.adb.tls_server.enable=1`；优先读取 `service.adb.tls.port` 并强制执行明文 ADB `CNXN → A_STLS` 握手确认，未通过时扫描 `/proc/net/tcp` 与 `/proc/net/tcp6` 候选端口逐个校验并退避轮询。
3. **持久密钥 + 严格原子写入 `adb_keys` + `root:` 提权与全新实例重连**：在 `noBackupFilesDir` 生成同源持久 RSA-2048 密钥与自签 X.509 证书（重载时校验私钥与证书公钥同源签名匹配），每次连接均创建全新底层 TLS 客户端实例连接 `127.0.0.1:<tls_port>`；未授权时经 RootService 仅以同目录 `ATOMIC_MOVE` 替换 `/data/misc/adb/adb_keys`（最多保留 5 份旧备份、去重旧条目、保留其他信任公钥、严格检查 `0640`/`1000:2000`/`restorecon` 退出码并回读校验），重启 `adbd` 后重连并发送 `root:` 获取 `uid=0` 本机 ADB Shell。
4. **局域网访问边界与强鉴权**：车机端局域网 HTTP API（默认 `18623`，运行于可信局域网/手机热点环境）强制限制仅允许**私网 IPv4** 或 **与车机同 `/64` 前缀的 IPv6** 访问；除健康检查与首次 6 位码配对外全部强制 256-bit Bearer Token 鉴权并核验车机设备身份与撤销代次，支持一键撤销全部已配对设备。

---

## 首次一键部署与配对流程

1. **选择车机**：在手机端 L6Download 1.7.1 首页点击银河车机卡片，输入或扫描车机地址。
2. **一键部署车机插件**：
   - 切至「更多能力」→ 点击顶部 **「车机插件（L6Helper）」** 主入口卡片；
   - 点击 **「一键部署车机插件」**，手机端自动校验内置 `L6Helper v1.1.1`、推送安装到车机，并在安装完成后自动清理旧守护进程并拉起新版配对界面。
3. **输入 6 位配对码**：
   - 查看车机屏幕显示的 6 位数字配对码，在手机端输入并点击 **「配对连接」**；
   - 配对完成后可直接开启 **「设为首页默认通道」**，后续装包（按需对单个安装包开启「安装时赋予应用全部权限」）与悬浮窗授权一键直达。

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
- 手机端 L6Download v1.7.1（已内嵌 `L6Helper v1.1.1`）：`app/build/outputs/apk/debug/app-debug.apk`
- 车机端 L6Helper v1.1.1：`car-helper/build/outputs/apk/debug/car-helper-debug.apk`
- 正式签名包需显式提供 `RELEASE_STORE_FILE`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 环境变量或 Gradle 属性（支持统一基于工程根目录解析相对路径），严禁将密钥提交进仓库。

---

## 独立子项目：`L6AvmLab/`

仓库内另包含独立子项目 [`L6AvmLab/`](L6AvmLab/README.md)（**L6 AVM v1.0.0-RC**，`cn.l6.avm`，`versionCode=10`），用于吉利银河 L6 四路摄像头实时影像、原厂标定鱼眼校正、7 轴调参、360° 拼接与动态轨迹/雷达联动预览。该目录不接入根 Gradle 构建，使用其自带的 `build.ps1` 单独编译；静态与动态辅助线未经实车校准，请始终保留原厂倒车影像兜底。
