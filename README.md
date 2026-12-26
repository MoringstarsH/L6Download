# L6Download

专为 **2023 款吉利银河 L6（Flyme Auto 2.3.1 / Android 11）** 打造的极简手机端无线 APK 推送安装工具。支持通过同一局域网（手机热点或车机 Wi-Fi）直接从手机本地选择 `.apk` 推送并安装到车机。

## 核心特性（v1.3.1）

- **双通道支持（IPv6 / IPv4 双栈）**：
  - **Telnet + 手机本地 HTTP 传包（默认端口 23，免 ADB 授权弹窗）**：安装时在手机端临时启动双栈 HTTP 服务（`[::]:8088`），车机通过 `curl -g -fSL` / `wget` 高速拉包，传完自动关闭服务。
  - **无线 ADB 模式（默认端口 5555）**：集成纯 Kotlin/Java 库 `dev.mobile:dadb`，自动生成并持久化本地 RSA 密钥，通过 ADB sync 流式推送 APK。
- **内置免装 Shizuku 本机无线调试 + 热点设备分组弹窗**：
  - 集成 `libadb-android` + Conscrypt TLS 1.3，直接通过 Android 11+ 系统自带「开发者选项 → 无线调试」获取 `shell` 权限读取热点邻居表（无需额外安装 Shizuku、无需 Root）。
  - 弹窗按设备 MAC（附带局域网 IPv4 和网口名）分组展示全部**公网 IPv6（自动过滤 `fe80::`）**并并发探测目标端口延迟；点选后自动填入车机 IP、刷新本机 IPv6 并立即自动测试连接。
- **Flyme Auto 专属安装绕过与防翻车校验**：
  - 安装前校验车机端 `/data/local/tmp/target.apk` 是否存在且 `>= 100KB`。
  - 使用 shell 变量拼接绕过车机关键字拦截：`a=in; b=stall; /system/bin/pm ${a}${b} [--user N] -r -t /data/local/tmp/target.apk`。
  - 针对车机 80 列 Telnet PTY 回显折行与大小写转换做了专项修复，支持可选 `--user` 参数与安装后自动清理临时文件。
- **现代 Android 存储适配**：使用系统 SAF (`ACTION_OPEN_DOCUMENT`) + `ContentResolver` 流式读取，适配 Android 11+ 分区存储。

## 本地编译

环境要求：JDK 17 + Android SDK（`compileSdk 34` / `build-tools 34.0.0`）。

```bash
# 在项目根目录配置 local.properties（或直接用 Android Studio 打开）
echo "sdk.dir=/path/to/your/Android/Sdk" > local.properties

# 编译 Debug APK
./gradlew assembleDebug
```

产物位于 `app/build/outputs/apk/debug/app-debug.apk`。
