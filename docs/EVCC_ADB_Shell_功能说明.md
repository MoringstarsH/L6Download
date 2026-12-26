# EVCC「ADB Shell」本机无线调试 ADB 通道 — 功能说明

> 分析依据：EVCC v3.4.29 反编译源码（`D:\RPA\evcc_src`，与截图版本一致）；已核对下载的 `EVCC_v3.6.12.apk` 的 DEX 字符串仍包含同一套实现（`evcc@kadb`、`service.adb.tls.port`、`adb_wifi_enabled`、`AdbTcpEnsurer`、`KadbAdbShell` 等）。
>
> 适用设备：吉利银河 L6（G733，Flyme Auto 2.3.1，Android 11）。

---

## 目录

1. [功能概述](#1-功能概述)
2. [前置条件](#2-前置条件)
3. [相关配置项](#3-相关配置项)
4. [整体流程](#4-整体流程)
5. [界面状态说明](#5-界面状态说明)
6. [失败处理与降级](#6-失败处理与降级)
7. [与 5555 端口监听的关系：AdbTcpEnsurer](#7-与-5555-端口监听的关系adbtcpensurer)
8. [权限与安全影响](#8-权限与安全影响)
9. [限制](#9-限制)
10. [关键类与源码位置](#10-关键类与源码位置)

---

## 1. 功能概述

「ADB Shell」是 EVCC 在**车机本机**提供的一条 ADB 调试通道。它不依赖 USB 线，也不需要电脑端 ADB 或手动输入无线调试配对码，而是：

1. 利用 Android 11 系统自带的「无线调试」TLS 服务（adbd 的随机 TLS 端口）；
2. 由 EVCC 本机作为客户端连接 `127.0.0.1:<TLS端口>`；
3. 借助 RootService 把 EVCC 自己的 RSA 公钥写入 `/data/misc/adb/adb_keys`，实现自动授权；
4. 连接成功后通过 adbd 的 `root:` 服务将 adbd 重启为 root，从而获得 `uid=0` 的 root ADB shell。

该通道用于在车机上直接执行通常需要 `adb shell` 才能完成的操作，如安装 APK、授权、修改系统设置、执行 shell 脚本/命令等。

> 注意：截图中的 `127.0.0.1:40707 TLS` 是 adbd 的**无线调试 TLS 端口**，不是传统 5555 端口；TLS 端口每次 adbd 重启都可能变化。

---

## 2. 前置条件

- 车机为 Android 11 及以上，adbd 支持无线调试 TLS 服务；
- 车机已 root，且 EVCC 的 RootService（root 常驻服务）已连接，用于写 `adb_keys`、改 Settings（截图状态为「RootService 已连接 / UID 0/root / Permissive / u:r:su:s0」）；
- `evcc_adb_config` 中已开启无线调试模式（默认首次配置时开启）；
- 设备允许运行 root 版 adbd（本车 `ro.debuggable=1`，vendor adbd 启动参数带 `--root_seclabel=u:r:su:s0`）。

---

## 3. 相关配置项

配置保存在 SharedPreferences `evcc_adb_config`：

| 配置键 | 默认值 | 说明 |
|---|---|---|
| `adb_host` | `127.0.0.1` | ADB 连接主机 |
| `adb_port` | `5555` | ADB 连接端口（无线调试模式下实际使用动态发现的 TLS 端口） |
| `adb_wireless_debug` | false（向导会置 true） | 是否启用「无线调试 TLS」通道 |
| `adb_direct_connect` | false | 直连模式：跳过 5555 自动拉起逻辑，直接连接配置的 `host:port` |
| `adb_wireless_pairing` | false | 是否改为弹出系统配对码进行人工授权（默认关闭，走自动注入 `adb_keys`） |
| `auto_selinux_permissive` | true | 是否允许通过 RootService 将 SELinux 设为 Permissive |

界面连接配置对话框对应字段：主机、端口、无线调试、直连模式、请求配对、自动 SELinux Permissive。

---

## 4. 整体流程

### 4.1 开启无线调试

通过 RootService shell 或已授予的 `WRITE_SECURE_SETTINGS` 执行：

```sh
settings put global adb_enabled 1          # 原值不为 1 时执行
settings put global adb_wifi_enabled 1
setprop persist.adb.tls_server.enable 1
```

使 adbd 启动/开放无线调试 TLS 监听。

### 4.2 发现 TLS 端口

1. 优先读取 `getprop service.adb.tls.port`（同时用 `SystemProperties.get` 反射兜底）；
2. 未取到则扫描 `/proc/net/tcp`、`/proc/net/tcp6`，筛选大于 10000 的监听端口；
3. 对候选端口发送明文 ADB `CNXN` 探测包，若响应为 `A_STLS`（TLS 升级应答）则确认为 adbd 的无线调试 TLS 端口；
4. 轮询直到超时（约 12~15 秒）。截图中的 `40707` 即由此发现。

### 4.3 持久密钥与 TLS 客户端证书

- 首次使用生成 **RSA-2048 持久密钥对**，保存在应用私有目录；之后复用，UI 显示为「持久密钥」；
- 使用 BouncyCastle 生成自签 X.509 客户端证书（`CN=EVCC ADB Client`，基于公钥签名）；
- 通过内置 `Kadb` 库以 TLS 1.3（Conscrypt / AndroidOpenSSL）连接 `host:tls_port`，然后走标准 ADB 协议（`shell:`、`shell,v2,raw:` 等）。

### 4.4 自动授权（写 adb_keys 并重启 adbd）

若 TLS 连接被拒绝，且未开启「请求配对」模式：

1. 通过 RootService 执行：

   ```sh
   cp /data/misc/adb/adb_keys /data/misc/adb/adb_keys.bak.<timestamp> 2>/dev/null
   [ -f /data/misc/adb/adb_keys ] || (
     touch /data/misc/adb/adb_keys &&
     chmod 640 /data/misc/adb/adb_keys &&
     chown system:shell /data/misc/adb/adb_keys &&
     restorecon /data/misc/adb/adb_keys 2>/dev/null
   )
   sed -i '/evcc@kadb$/d' /data/misc/adb/adb_keys 2>/dev/null
   echo '<base64 RSA 公钥> evcc@kadb' >> /data/misc/adb/adb_keys
   grep -qF '<base64 RSA 公钥> evcc@kadb' /data/misc/adb/adb_keys && echo OK || echo FAIL
   ```

2. `kill -9 $(pidof adbd)` 使 init 重启 adbd，以加载新的信任公钥；
3. 等待约 3 秒，重新发现 TLS 端口（`j95.lIlI(15000, host)`），使用新端口重连；
4. 若发现失败则沿用旧端口重试。

UI 的「已注入 adb_keys」由内存标志（`w73.O0/OO`）反映：未尝试时显示「待检测 adb_keys」，确认写入后显示「已注入 adb_keys」，失败显示「未注入 adb_keys」。

### 4.5 提权到 root

- 连接建立后，可发送 adbd 的 `root:` 服务请求（等价 `adb root`）；
- adbd 的 `restart_root_service` 检查系统可调试性（本车 `ro.debuggable=1`），设置 `service.adb.root=1` 并重启 adbd；
- 本车 vendor adbd 启动参数为 `--root_seclabel=u:r:su:s0`，配合 Permissive SELinux，重启后的 adbd 以 root 运行，后续 shell 命令返回 `uid=0`；
- 可选执行 `remount:` 重新挂载系统分区；EVCC 的「Root」开关即表示启用该 root 流程。

### 4.6 命令执行

- 通过 `shell:` / `shell,v2,raw:` 打开 shell 流执行命令并返回 stdout/stderr/exit code；
- 支持同步推送文件（ADB sync：`push`）与 `pm install-write` 等安装流程；
- 对外暴露的「终端」即基于这条已连接的 ADB 会话。

### 4.7 流程时序（简图）

```
EVCC App
  │
  ├─ settings: adb_enabled=1 / adb_wifi_enabled=1
  ├─ setprop persist.adb.tls_server.enable 1
  │
  ├─ 发现 service.adb.tls.port（或扫描 /proc/net/tcp{,6} + STLS 探测）
  │
  ├─ 生成/读取持久 RSA-2048 密钥 + 自签 X.509 证书
  │
  ├─ Kadb(TLS 1.3) 连接 127.0.0.1:<tls_port>
  │     │
  │     ├─ 授权失败 ──► RootService 写 adb_keys → kill -9 adbd
  │     │               → 等 3s → 重新发现 TLS 端口 → 重连
  │     │
  │     └─ 授权成功
  │
  ├─ 发送 root: 服务 ──► adbd 设置 service.adb.root=1 并重启
  │                       → vendor adbd(--root_seclabel=u:r:su:s0)
  │                       → shell uid=0(root)
  │
  └─ shell:/shell,v2 执行命令、push 文件、pm install 等
```

---

## 5. 界面状态说明

截图对应卡片由 `d31.S()` 等代码渲染，展示内容与来源：

| 显示内容 | 含义/来源 |
|---|---|
| `ADB Shell` | 通道名称（`conn_adb_channel`） |
| `127.0.0.1:40707 TLS` | 当前连接的 `host:port` + 无线调试模式标记；若勾选直连模式会追加「直连」；否则可能显示「标准」 |
| `已连接 / 未连接` | 当前 ADB 会话是否可用 |
| `uid=0 (root)` | 通过该通道执行 `id -u` 的结果 |
| `持久密钥` | 应用私有目录中已存在持久 RSA 密钥对；否则显示「临时密钥」 |
| `已注入 adb_keys` / `未注入` / `待检测` | 本会话内公钥写入 `adb_keys` 的状态标志 |
| 右侧开关 | 通道总开关（`ADB Shell` 启用/禁用） |

---

## 6. 失败处理与降级

1. **TLS 连接失败**：若未启用配对模式，自动触发 `adb_keys` 注入 → 杀 adbd → 等 3 秒 → 重新发现端口并重连；若连接仍失败则向 UI 报错。
2. **开启配对模式**（`adb_wireless_pairing=true`）：不复用自动注入，改为显示「请求配对」按钮，由用户输入系统无线调试配对码完成授权；已信任的密钥直接复用。
3. **非无线调试模式 / 直连模式**：使用普通 ADB TCP 通道连接配置的 `host:port`（默认 `127.0.0.1:5555`）；在此之前会调用 `AdbTcpEnsurer` 尝试让 adbd 在 5555 上监听（详见第 7 节）。
4. **防抖**：`AdbTcpEnsurer` 失败后设置 30 秒冷却时间，避免频繁重启 adbd。

---

## 7. 与 5555 端口监听的关系：AdbTcpEnsurer

「ADB Shell」界面里连接的 TLS 端口不是 5555；EVCC 另有一套逻辑专门负责让传统 ADB TCP 5555 进入监听状态，供直连模式、RootService 的 ADB 兜底启动和 ADB 安装回退使用（类 `defpackage.n02`，日志 Tag `AdbTcpEnsurer`）：

1. 探测 `127.0.0.1:5555`（必要时 `::1:5555`）是否已可连接；
2. 写入 `Settings.Global adb_enabled=1`；
3. 同时写 `service.adb.tcp.port=5555` 与 `persist.adb.tcp.port=5555` 并回读校验，二者不一致则拒绝重启 adbd；
4. 重启 adbd：先 `setprop ctl.restart adbd`，失败则 `stop adbd; sleep 1; start adbd`，等待 5 秒后探测；
5. 仍失败则切换 `adb_enabled=0`，等 2 秒再置 `1`，等 2 秒后最多等待 12 秒探测端口；
6. 输出诊断信息（SELinux 状态、两个端口属性、`persist.sys.usb.config`、`init.svc.adbd`、监听端口）。

> 补充：adbd 收到 `tcpip:5555` 服务请求时会执行 `restart_tcp_service`，设置 `service.adb.tcp.port=5555`（即 PC 端 `adb tcpip 5555` 的底层行为）。EVCC 本机 TLS ADB 会话理论上也可以发送该服务请求作为另一条开启路径。

---

## 8. 权限与安全影响

- 会在 `/data/misc/adb/adb_keys` 中持久写入一条标识为 `evcc@kadb` 的 RSA 公钥；写入前备份原文件；
- 会开启 adbd 无线调试 TLS 监听（`adb_wifi_enabled=1`、`persist.adb.tls_server.enable=1`），并在授权后把 adbd 以 root 运行；
- 可选把 SELinux 设为 Permissive（`auto_selinux_permissive` 默认开启）；
- 该通道具备 root 权限，可执行任意车机 shell 命令，使用与授权范围应受控。

---

## 9. 限制

- 这是**车机本机 ADB 通道**，不等于电脑可 `adb connect 车机IP:5555`；后者仍需 5555 监听（见第 7 节）；
- 依赖 RootService 处于运行状态；RootService 未连接时无法写 `adb_keys`，自动授权与 root 能力受限；
- TLS 端口每次 adbd 重启可能变化，需重新发现；
- 需要设备本身允许 adbd 无线调试与 root 运行，不同车型/固件支持情况不同。

---

## 10. 关键类与源码位置

以下均位于 `D:\RPA\evcc_src\sources`（v3.4.29 反编译源码）：

| 功能 | 类/文件 | 说明 |
|---|---|---|
| TLS ADB 会话封装 | `defpackage/w73.java` | 连接、证书加载、`root:`、shell、文件推送、`adb_keys` 注入触发 |
| ADB 自动授权与密钥 | `defpackage/nj0.java` | 密钥生成/读取、`adb_keys` 写入与校验、Shell 结果封装 |
| 无线调试开启与端口发现 | `defpackage/j95.java`（`lIlI`/`II1I`/`III1`）、`defpackage/uz6.java` | 设置 `adb_enabled`/`adb_wifi_enabled`/`persist.adb.tls_server.enable`，读 `service.adb.tls.port`，扫描探测 TLS 端口 |
| 5555 监听保障 | `defpackage/n02.java`（`lI1I`、`E`、`h`、`r`、`lII1`） | `AdbTcpEnsurer` 完整启停与回读校验流程 |
| ADB 配置读写 | `defpackage/g4.java` | `evcc_adb_config` SharedPreferences 读写 |
| 明文 ADB 客户端（5555 直连） | `defpackage/n6.java`、`defpackage/r5.java`、`defpackage/i4.java` | 标准 ADB 协议直连 5555、root/unroot/remount 等 |
| Kadb 库（TLS ADB 实现） | `com/flyfishxu/kadb/*`（`Kadb`、`core/AdbConnection`、`core/AdbProtocol`、`cert/KadbCert`、`pair/SslUtils`、`transport/TlsNioChannel`） | TLS 1.3 握手、`A_STLS`、ADB 帧编解码、shell/sync/install |
| UI 状态渲染 | `defpackage/d31.java`（`S()`、连接配置对话框逻辑） | 「ADB Shell」卡片状态、模式/密钥/adb_keys 状态 |
| RootService 启动与提权 | `defpackage/vm5.java`、`defpackage/eg5.java`、`defpackage/a21.java` | 经 TLS ADB 启动 RootService、`adb root` 请求与验证 |
