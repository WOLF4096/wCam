# wCam

<img src="docs/LOGO.png" width="120" align="right" alt="wCam logo">

基于 Android Camera2 与 NDK 的 RAW 摄影工具：直接把传感器 RAW 流抓进自研的去马赛克/色彩管线，输出 DNG、JPG 或 HEIF；同时保留一条绕过软件解拜耳的 ISP YUV 直出通路。

- 当前版本：**1.1.2**（versionCode 10102）
- 平台：Android 9+（minSdk 28，targetSdk 35，compileSdk 37）
- 包名：`com.example.wcam`
- 语言：Kotlin + C++（NDK / OpenMP）

> **项目定位：个人玩具项目。** 这是作者自用的个人实验/玩具项目，不是面向大众的成熟产品，不承诺稳定性、兼容性或持续维护。
>
> **适配范围：只针对当前这一台手机及其当前系统软件版本做过开发验证——vivo V2509A，系统版本 `PD2509E_A_16.0.30.28.W10`（Android 16 / Funtouch OS 16.0，系统构建时间 2026-10-20 20:52:37 CST）。** 这是个人自用项目，**连这套「当前手机 + 当前系统版本」组合也不保证一定能用**；系统更新（升级或降级）后同样可能用不了。其他机型或其他系统版本上可能可以安装、启动甚至拍照，但**能用不代表好用**——预览、镜头切换、厂商 HAL 兼容性、画质等均不保证，遇到黑屏、闪退、功能失效属正常现象，需要自行排查或补充配置。

---

## 当前状态

| 模块 | 状态 |
| --- | --- |
| RAW 拍摄（保存 DNG） | 可用 |
| RAW → 去马赛克 → JPG / HEIF | 可用（JPG 管线已在 vivo V2509A 真机验证；HEIF 走系统 `HeifWriter`，未逐项回归） |
| JPG 直出（ISP YUV/P010 → JPG，跳过去马赛克） | 可用 |
| 高速连拍 | 可用 |
| RAW 录制 / 视频录制 / 高速视频 | **占位**：模式面板里有入口并标注「开发中」，没有录制实现（无 MediaRecorder / MediaCodec 代码） |
| 设置：RAW/JPG/HEIF 多选、JPG 质量、色度采样 444/422/420、色域降噪 0–100 | 可用 |
| 单元测试 | 16 个 JVM 单元测试，仅覆盖纯函数工具（文件名、方向、参数解析、格式判断）；采集链路与 native 代码无自动化测试 |

---

## 功能概览

### 拍摄模式

1. **RAW 拍摄**：Camera2 RAW_SENSOR 流 → 自研色彩管线（黑电平、白平衡、CCM/色域映射、镜头阴影、高光恢复、色调映射等）→ JPG / HEIF；同时可用 `DngCreator` 保存原始 DNG。
2. **JPG 直出**：不请求 RAW；ImageReader 接收 ISP 输出的 `YCBCR_P010`（10-bit YUV，设备支持时优先）或 `YUV_420_888`，NDK 转 RGB 后保存 JPG。
3. **高速连拍**：使用 repeating still-capture request 连续取帧。
4. **RAW 录制 / 视频录制 / 高速视频**：仅界面占位，未实现。

### 拍摄与交互

- 手动参数条：EV、白平衡（开尔文）、ISO、快门速度、手动对焦；支持自动/手动切换。
- 手势：点击对焦/测光、长按 AE/AF 锁定、双指缩放、参数条滑动调整。
- 闪光灯（关闭/单次/常亮）、构图网格、裁剪比例框（4:3 等）、变焦。
- 直方图（GPU/CPU 采样显示）、水印（内部/外部、时间/参数/算法/自定义文本）。
- 定时拍摄、间隔拍摄、连续自动拍摄、长时间拍摄黑屏防烧屏。
- 多镜头切换（按机型配置）。

### 设置项（默认值以 `PreferenceManager` 与 `SettingsActivity` 为准）

| 设置项 | 取值 / 默认 | 说明 |
| --- | --- | --- |
| 保存格式 | RAW / JPG / HEIF 多选，默认 JPG | 选择 RAW 或 HEIF 时会自动退出「JPG 直出」与「连拍」模式 |
| 图像质量 | 0–100，默认 95 | 同时用于 JPG 与 HEIF 编码 |
| 色度采样 | 444 / 422 / 420，默认 **444** | 仅作用于 JPG，由自研 JPEG 编码器实现 |
| 色域降噪 | 0–100，默认 **10** | 仅作用于 JPG：驱动前对 Cb/Cr 色度平面做盒式模糊降噪 |
| 相机直出 JPG | 开关，默认关 | 打开后强制输出格式为 JPG（ISP 直出） |
| 保存地理位置 | 开关，默认开 | 写入 EXIF GPS |
| 光学防抖（OIS） | 开关，默认**开** | 在 RAW / JPG 直出模式下按设备能力下发（设备不支持时自动忽略） |
| 处理方式 | 简单处理 / 去马赛克 | 简单处理：RGB通道、原始拜尔、灰度、亮度、4合1、9合1、16合1、4倍亮度；去马赛克：AMaZE、RCD、DCB、LMMSE、EAHD、AHD、VNG4、IGV、HPHD、Fast |
| 编码方式 | 线性 / 伽马，默认伽马 | 预览着色器与 RAW 出图的高光/线性化路径 |
| 动态范围 | 有限 / 全部，默认有限 | RAW 管线归一化策略 |
| 直方图 | 开关，默认关 | 主界面悬浮直方图 |
| 水印 | 无 / 内部 / 外部，默认无 | 内部/外部水印位置与文本选项 |
| 相机详细参数 | 按钮 | 读取设备各相机 ID 的完整特性并保存为 TXT |

---

## 设备支持

> **再次强调：本项目只针对当前这一台手机 + 当前系统软件版本做过开发验证：vivo V2509A，系统版本 `PD2509E_A_16.0.30.28.W10`（Android 16 / Funtouch OS 16.0），系统构建时间 2026-10-20 20:52:37 CST。**
> 这是个人玩具项目，**连这套组合也不保证一定能用**；**更新手机系统（升级或降级）后也可能用不了**。其他机型或其他系统版本上可能装得上、跑得起来，但**能用不一定好用**。

设备差异配置在 `app/src/main/assets/configs.json` 中：

| 机型 | 系统软件版本 / 时间 | 适配 / 验证状态 | 镜头与说明 |
| --- | --- | --- | --- |
| `V2509A`（vivo） | 版本号 **`PD2509E_A_16.0.30.28.W10`**（Android 16 / Funtouch OS 16.0，SDK 36）；构建时间 **2026-10-20 20:52:37 CST**（incremental `compiler261020205104`） | 唯一适配对象（开发机）；曾在该版本上验证启动、预览、拍照、广角/长焦切换、JPG 色度采样（444/422/420），但**不保证始终可用** | 前置 / 广角 / 主摄 / 长焦；vivo 把物理镜头同时暴露为独立相机 ID（2=主摄、3=长焦≈2x、4=广角），这些镜头直接用各自相机 ID 打开 |

**未适配的机型/系统版本**：其他品牌、其他型号，以及同型号但系统软件版本不同的情况（含系统更新后的新版），均未验证，只是回退到 `default_config`；能不能用取决于厂商 HAL 与系统实现，属于「能用但不一定好用」。

**vivo / MTK 注意点**：向 `OutputConfiguration` 写入 `physicalCameraId` 会触发厂商 `camerahalserver` 在 MTK featurepipe 中 SIGSEGV，因此当前代码不设置物理流 ID，只按逻辑/独立相机 ID 打开。镜头切换依赖当前机型把物理相机作为独立 ID 暴露。

---

## 架构概览

详细流程见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。核心链路：

```
Camera2 (CameraDevice / CaptureSession)
  ├─ 预览：PreviewGlRenderer（OES 纹理 + GL 视口 → TextureView）
  └─ 拍照：
       ├─ RAW 流 → CaptureManager → CaptureProcessor / DemosaicEngine(JNI)
       │        └─ demosaic C++ → 8-bit ARGB (JPG) / RGBA_F16 P3 (HEIF)
       │        └─ 自研 baseline JPEG 编码器（444/422/420 + 色度降噪）
       └─ JPG 直出：ISP YUV/P010 → nativeYuvToBitmap → JPG
```

源码目录：

```
app/src/main/java/com/example/wcam/
├── MainActivity.kt          主界面与交互编排（仍偏大，暂不做重构）
├── PreferenceManager.kt     设置持久化
├── camera/                  Camera2 协调、会话、采集、处理、原生引擎封装
├── ui/                      各类控制器、设置页、预览渲染、直方图
├── util/                    配置读取、权限、文件日志
└── viewmodel/CameraViewModel.kt
app/src/main/cpp/
├── native-lib.cpp           JNI 入口：RAW 处理、YUV→Bitmap、直方图
├── jpeg_encoder.cpp         自研 baseline JPEG 编码器（色度采样 + 降噪）
├── histogram.cpp
└── demosaic/                去马赛克与简单处理算法实现（简化版本，见下）
app/src/main/assets/configs.json
```

---

## 已知限制（如实说明）

1. **个人玩具项目**：只针对当前手机 vivo V2509A + 当前系统软件版本 `PD2509E_A_16.0.30.28.W10`（Android 16，构建时间 2026-10-20 20:52:37 CST）做过开发验证；**连这套组合也不保证一定能用**，系统更新后也可能用不了。其他机型/系统版本上能用但不保证好用，遇到问题不承诺修复。
2. **去马赛克算法是简化实现**：`native-lib.cpp` 中 10 个去马赛克选项共享同一套简化结构（方向性绿插值 + 色差/比值恢复及局部加权变体），`AMaZE/RCD/AHD/VNG4/HPHD` 等是精简版，不等同于同名的完整参考算法；画质和抗伪色能力以真机样张为准。
3. **视频/录像未实现**：三个录制模式只是占位。
4. **色域降噪与色度采样只作用于 JPG**；HEIF 由系统 `HeifWriter` 编码，不受这两个选项影响。JPG 色度采样由自研编码器实现，而不是 Skia `Bitmap.compress`。
5. **内存占用较高**：RAW 管线一次处理整幅 12MP 图像，并对部分算法额外分配临时缓冲；依赖 `largeHeap` 与手机内存。
6. **测试覆盖薄**：目前只有 16 个纯函数单元测试，不覆盖 Camera2 会话、采集队列、native 算法与 JPEG 编码器；改动这些路径需要真机回归。
7. **构建环境依赖本机 Android SDK/NDK/CMake**：若 SDK 路径含非 ASCII 字符，本机 CMake 配置阶段可能异常；详见「构建」一节。
8. 项目当前未声明开源许可证，请以仓库所有者的授权为准。

---

## 构建与打包

### 环境要求

- JDK 21（推荐 Android Studio 自带 JBR）
- Android SDK：`compileSdk 37`，`minSdk 28`，`targetSdk 35`
- NDK `28.2.13676358`，CMake `3.22.1`
- Gradle Wrapper `9.4.1`，Android Gradle Plugin `9.2.1`

### 常规命令

```bash
# Debug APK
./gradlew :app:assembleDebug

# Release APK（默认未签名）
./gradlew :app:assembleRelease
```

`app/build.gradle.kts` 的 Release 构建未配置 `signingConfig`，因此 `assembleRelease` 产出的是未签名包。对外分发时需使用自己的 keystore 签名（示例）：

```bash
zipalign -p -f 4 app-release-unsigned.apk aligned.apk
apksigner sign --ks <keystore.jks> --ks-key-alias <alias> \
  --out wcam-1.1.2-release-signed.apk aligned.apk
apksigner verify --print-certs wcam-1.1.2-release-signed.apk
```

- 签名 keystore 与 APK 产物不入库：`apk/` 已加入 `.gitignore`，签名密钥由维护者本地保管。
- 产物建议按 `wcam-<versionName>-release-signed.apk` 命名。

### 本机环境备注

当前开发机曾遇到 CMake 3.22.1 在含非 ASCII 字符的 SDK 路径下配置阶段崩溃（`0xC0000409`），与项目源码无关。可把工程复制到纯 ASCII 路径构建，或用 NDK clang++ 手工编译 `app/src/main/cpp` 下全部源文件后用预编译 `jniLibs` 打包；正常环境直接用 Gradle 即可。

### 测试

```bash
./gradlew :app:testDebugUnitTest
```

---

## 版本号规则

采用 **SemVer 风格** 的三段式版本：`MAJOR.MINOR.PATCH`

- `versionName = "${MAJOR}.${MINOR}.${PATCH}"`
- `versionCode = MAJOR * 10000 + MINOR * 100 + PATCH`

递增规则：

| 段 | 何时递增 | 示例 |
| --- | --- | --- |
| MAJOR | 不兼容变更、核心数据/接口大改或里程碑级产品形态 | 1.x.x → 2.0.0 |
| MINOR | 向下兼容的新功能、新设置项、新机型适配 | 1.0.0 → 1.1.0 |
| PATCH | 纯问题修复、默认值/构建/文档/打包调整 | 1.1.0 → 1.1.1 |

- `versionName` 与 `versionCode` 以 `app/build.gradle.kts` 为唯一来源，必须同时修改。
- 预发布版本可以在 `versionName` 追加 `-rc.N` / `-beta.N`，但 `versionCode` 仍按上面的公式计算并在同段内不大于正式发布。
- 每次发布：更新 `versionCode`/`versionName` → 更新 [CHANGELOG.md](CHANGELOG.md) → 同步签名打包 → 验证 `aapt2 dump badging` 的版本号。
- **1.1.0** 是首个按该规则发布的版本；**1.1.1 / 10101** 为 OIS 默认值调整（PATCH 级）；当前 **1.1.2 / 10102** 为文档措辞修订（PATCH 级）。

---

## 历史记录

- 逐条提交历史见 `git log`。
- 面向用户的版本记录见 [CHANGELOG.md](CHANGELOG.md)。
- 技术架构与流程见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。
