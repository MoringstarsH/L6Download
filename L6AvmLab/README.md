# L6 AVM Lab v0.4.3

面向吉利银河 L6 的独立四路环视实验工程（`cn.l6.avmlab`，`versionCode=7`，`minSdkVersion=30`、`targetSdkVersion=34`）。本目录为独立子项目，**不接入根目录 Gradle 构建**，不影响 `:app` / `:car-helper` / `:shared`。

> **安全提示**：本工程为**实验版本**，静态参考线未经实车校准，无动态轨迹与雷达叠加。**仅限驻车 P 挡静止测试，请勿替代原厂倒车影像或用于驾驶。**

## 功能概览

- **四路实时影像**：通过 Camera2 并发开启 Camera ID `0–3`（`1280×800`，分别对应左、右、前、后），使用 OpenGL ES 2.0 实时渲染。
- **原厂标定鱼眼校正与 360° 拼接**：基于 `assets/params.json` 与四组 `assets/*.mesh` 网格完成去畸变与俯视鸟瞰拼接。
- **多视角切换**：点击画面下区切换左视 / 后视 / 右视，点击上区切换前视 / 后视，或通过顶部下拉菜单选择。
- **左右后轮视角**：左侧与右侧画面支持「轮侧 / 平视」切换。
- **三档视角与 140° 超广角**：前后主画面支持「标准 / 广角 / 超广角」（名义水平半角 51° / 65° / 70°，对应全视场约 102° / 130° / 140°），后视支持「镜像 / 原向」切换。
- **静态黄色参考线**：前后主画面与俯视图支持开关静态黄色参考线（尺寸仅作示意，未经实车校准）。
- **自动进入与后台释放**：打开应用自动进入实时影像（首次按需申请相机权限）；退到后台（`onPause`）立即停止预览并释放全部摄像头与渲染资源；无帧或断流自动停止。
- **离线样片与诊断页**：支持「样片」模式加载 `assets/*.jpg` 检查标定拼接；「诊断」页（`Main.java` / `Modes.java`）支持单/双/四路 Camera ID 探测、跳转原厂全景入口（`com.ecarx.parking`）及离线 QNX 日志 `setAVMViewMode`（39 / 40）核对。

## 目录结构

- `AndroidManifest.xml`：应用清单（`cn.l6.avmlab` / `0.4.3` / `versionCode=7`）
- `build.ps1`：独立 PowerShell 构建脚本（`aapt2` + `javac --release 11` + `d8` + `zipalign` + `apksigner`）
- `Main.java`、`Modes.java`、`Surround.java`：诊断页、日志分析与四路环视主界面源码
- `assets/`：四路鱼眼标定参数（`params.json`）、鸟瞰拼接网格（`*.mesh`）与离线样片（`*.jpg`）

## 本地构建

环境要求：Windows PowerShell、JDK 11+、Android SDK Platform `android-34`、Build Tools `34.0.0`，以及本机调试密钥库 `$HOME\.android\debug.keystore`。

```powershell
# 可选：若 SDK 不在 D:\Android\Sdk，请先设置环境变量
# $env:ANDROID_HOME = 'C:\path\to\Android\Sdk'   # 或 $env:ANDROID_SDK_ROOT
cd L6AvmLab
.\build.ps1
```

脚本优先读取 `$env:ANDROID_HOME`，其次 `$env:ANDROID_SDK_ROOT`，均未设置时默认回退至 `D:\Android\Sdk`。构建产物 `obj/` 与 `L6-AVM-Lab-v0.4.3.apk` 已通过 `.gitignore` 排除，不会纳入版本控制。
