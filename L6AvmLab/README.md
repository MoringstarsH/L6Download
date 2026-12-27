# L6 AVM v0.5.0

独立 Android 应用 `cn.l6.avm`，使用 Camera2 和 OpenGL ES 2.0，不接入根项目 Gradle。仅限驻车检查，静态参考线未经校准，无法测距。请保留原厂倒车影像。

- 打开后尝试连接左、右、前、后 0–3 四路 1280×800 流。缺少设备、权限、超时或断流时释放全部相机，显示明确标识的离线样片。返回前台或从设置重试连接。
- 上半屏下滑看前、上滑看后、右滑看左、左滑看右，也可按 2D 圆盘或下方轮侧。调镜头期间改为单指俯仰与偏航、双指变焦。各路单独记忆。设置的启动视野选「记忆」可恢复自定义 FOV。
- `src/camera` 负责取流，`src/render` 负责网格、参考线及 GL 绘制，`src/tuning` 为纯 Java 投影模型，`src/ui` 负责浮层及手势。四张样片和相机帧共用外部纹理渲染路径。前视与侧视在原厂实拍参考基础上调整，后视保留 130° 与 140° 抬头参数。
- PowerShell 7 + JDK 17，执行 `./build.ps1 -TestsOnly` 跑 JVM 测试。完整构建用 `./build.ps1`，需 Android SDK 34、Build Tools 34.0.0 与本机调试密钥。默认输出到仓库外的 `../../L6AvmLab/staging-builds`，可用 `-OutputDirectory` 指定。
