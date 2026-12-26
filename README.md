# L6Download 1.4.0

Android 手机端车机 APK 安装工具。面向银河 L6 的局域网使用场景。请在驻车时操作，仅连接本人管理的车机。Telnet 和本地 HTTP 不加密，请使用可信的隔离网络。

## 安装 APK

首页默认使用 Telnet，保留上次保存的安装通道。填写车机地址或选择热点设备，测试连接后选择手机上的 APK，再点「推送并安装」。展开「传输与安装选项」可调整端口、手机地址、安装用户、临时文件清理和 ADB 备用通道。两页共用车机地址和操作记录。

## 更多能力

- 「悬浮窗权限」复用首页当前车机连接通道，默认直接走 Telnet（端口 23），无需开启车机 ADB；若首页已切换到 ADB 通道，也会跟随使用 ADB。
- 点击「选择车机应用」读取用户 0 的包名和 UID，搜索包名后点选一个应用。确认框显示完整包名、版本、UID、目标 SDK、车机地址、连接通道、Shell UID 和当前悬浮窗状态。只选择你信任的应用。
- 复用现有连接身份（Telnet root 或 ADB shell），不额外提权。确认前后核对用户、设备和包身份，要求应用声明悬浮窗权限。已允许的应用不重复写入。
- 点击「仅允许此应用」只改这个包的悬浮窗 AppOp。关闭会话并新建连接，回读为 allow 才报告成功。写后失联会标记结果未确认，不自动重试。不会修改相机或日志权限，不会强停应用。
- AppOps 回读无法证明车机实际显示效果或重启后的状态。如应用缓存了旧状态，可手动重新打开。车机 ADB 状态管理、手机本机配对和悬浮窗授权是独立操作。

## 编译及验证

使用 JDK 17、Android SDK Platform 34、Build Tools 34.0.0 和项目自带的 Gradle 8.5 Wrapper。Windows PowerShell 下执行

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

Linux 下使用 `./gradlew :app:testDebugUnitTest :app:assembleDebug`。调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。正式包需要原签名和私有的签名配置。不要把密钥或密码放入仓库。

验收时分别检查首页默认通道、展开参数、切页保留地址、文件选择、任务取消和失败提示。悬浮窗先用测试设备和测试包验证同前缀包名、用户切换、拒绝授权、断线及已允许场景。确认其他应用和其他权限保持原状。
