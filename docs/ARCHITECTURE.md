# wCam 架构与流程文档

本文档描述当前代码的真实结构、数据流与已知边界，对应版本 **1.1.2**。旧版 `docs/` 分析稿已移除；如与代码冲突，以代码与本文档为准。

> 项目定位：**个人玩具项目**，非成熟产品；只针对当前这一台手机及其当前系统软件版本做过开发验证——vivo V2509A，`PD2509E_A_16.0.30.28.W10`（Android 16 / Funtouch OS 16.0，构建时间 2026-10-20 20:52:37 CST）。**连这套组合也不保证一定能用**，系统更新后也可能失效；其他机型/系统版本上能用但不一定好用。

## 1. 总体结构

- 单模块 Android 应用：`app`
- UI/业务：Kotlin（ViewBinding），`MainActivity` 仍是主要编排中心（偏大，暂不做重构）
- 相机与图像处理：Kotlin + C++ NDK（JNI + OpenMP）
- 原生库：`libwcam.so`（依赖 `libomp.so`），ABI：`arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64`
- 机型参数：`app/src/main/assets/configs.json`

```
app/src/main/java/com/example/wcam/
├── MainActivity.kt              界面、权限、手势、生命周期编排
├── PreferenceManager.kt         SharedPreferences 封装与所有设置键
├── camera/
│   ├── CameraCoordinator.kt     Camera2 总协调（打开/关闭、会话、拍摄、自动拍摄、补光时序）
│   ├── CameraManager.kt         CameraDevice 生命周期 + RAW/JPEG(YUV)/P010 ImageReader
│   ├── CaptureSessionManager.kt 会话创建（SessionConfiguration）、对焦测光、代际控制
│   ├── CaptureManager.kt        拍摄请求、RAW/直出双队列、连拍、任务分发
│   ├── CaptureProcessor.kt      旋转、裁剪、水印、EXIF、JPG/HEIF/DNG 落盘
│   ├── DemosaicEngine.kt        JNI 封装（RAW 处理、YUV→Bitmap、JPEG 编码）
│   ├── RawMediaStore.kt         DNG 写入 MediaStore
│   ├── CameraStreamMonitor.kt   预览冻结看门狗 + 直方图定时采样
│   ├── CameraDebugger.kt        相机能力/参数调试导出
│   ├── AutoCaptureManager.kt    间隔/连续自动拍摄
│   ├── CountdownManager.kt      倒计时
│   ├── PhotoParamMapper.kt      Camera2 参数映射与字符串解析
│   ├── WatermarkProcessor.kt    内部/外部水印绘制
│   └── ...
├── ui/
│   ├── SettingsActivity.kt      设置页（格式/质量/色度采样/降噪/算法/水印等）
│   ├── PreviewGlRenderer.kt     自定义 EGL + OES 预览渲染
│   ├── CameraUiController.kt    UI 控件交互
│   ├── ManualParamController.kt 手动参数条
│   ├── AspectRatioController.kt 比例/裁剪
│   ├── HistogramView.kt         直方图控件
│   ├── LensController.kt        镜头切换按钮
│   └── ...
├── util/                        ConfigManager / FileLogger / PermissionHelper
└── viewmodel/CameraViewModel.kt 少量 UI 状态（StateFlow）

app/src/main/cpp/
├── native-lib.cpp               JNI：nativeProcess / nativeYuvToBitmap / 直方图
├── jpeg_encoder.cpp             自研 baseline JPEG 编码器 + nativeEncodeJpeg
├── histogram.cpp
└── demosaic/                    10 个去马赛克实现 + 公共头文件
```

## 2. 启动到预览

1. `MainActivity.onCreate`：检查权限；无权限则请求，有权限则 `initApp()`。
2. `initApp()`：加载 `PreferenceManager` / `ConfigManager`，初始化控制器，`coordinator.start()` 开启后台 HandlerThread，提前 `openCamera()` 抢跑；`setupLifecycleObserver()` 注册 `CameraLifecycleObserver`。
3. 授权回调（首次启动）：只调用 `initApp()`；不再重复 `openCamera()`。
4. `handleOnResume`：重载设置、启动采样监控、绑定预览 Surface；冷启动已由 `initApp` 打开相机，热启动在此重开。
5. `onSurfaceTextureAvailable`：创建 `PreviewGlRenderer`，自己创建 OES `SurfaceTexture` 作为相机会话的预览输出，并将其 `Surface` 作为 EGL 输出表面绘制到 `TextureView` 的 SurfaceTexture。
6. `CameraCoordinator.createPreviewSession`：在 `sessionLock` 下串行执行，并用 `sessionCreateInFlight` 合并重复请求（`onCameraOpened` / `onResume` / `onSurfaceTextureAvailable` 都可能触发）。
   - 预览尺寸优先取 `configs.json` 的 `preview_size`（如 `1920x1440@30`），否则自动选择。
   - 输出 Surface：预览 +（非 Direct 模式）RAW ImageReader + JPEG/Reader；`OutputConfiguration` **不设置 `physicalCameraId`**。
7. `CaptureSessionManager`：每次建会话递增 `sessionGeneration`，只接受当前代际的 `onConfigured`，过期回调直接关闭并忽略。
8. `CameraCoordinator.onSessionConfigured`：在 `sessionLock` 内保存 session 并通知 `MainActivity.resumePreview` → `setRepeatingRequest(TEMPLATE_PREVIEW)`；请求上应用当前 EV/WB/ISO/快门/AF/闪光灯/变焦/目标帧率。
9. 预览每帧 `CaptureCallback`：更新自动参数显示、通知 `CameraStreamMonitor.notifyFrameReceived()`；Render 侧 `PreviewGlRenderer.onFrameAvailable` 每帧用 `eglQuerySurface` 取真实表面宽高设置 GL 视口并交换缓冲。
10. 冻结恢复：`CameraStreamMonitor` 连续 2s 未收帧时回调 `onStreamFrozen`（仅在 RESUMED 且无待处理恢复任务时生效），`closeCamera()` 后延迟 500ms 重开；`onPause` 会停止监控并清理恢复任务。

## 3. 拍照流程

### 3.1 RAW 管线（RAW 拍摄模式，或任何选择 RAW/HEIF 的场景）

- `CaptureManager.buildCaptureRequest()`：`TEMPLATE_STILL_CAPTURE`，targets 为 RAW ImageReader 表面 + JPEG/Reader 表面 + 预览表面；应用当前手动参数、闪光灯、变焦、JPEG 方向、`NOISE_REDUCTION_MODE_OFF`、`EDGE_MODE_OFF`、OIS。
- 单拍：`stopRepeating()` → `session.capture()`；连拍：`setRepeatingRequest()` 由 `burstRepeatingCallback` 持续取帧。
- 匹配：以 `SENSOR_TIMESTAMP` 对齐 RAW/JPEG `Image` 与 `TotalCaptureResult`、请求 tag（wall time）。
- `dispatchRawCaptureTask` 根据 `KEY_OUTPUT_FORMAT`（逗号分隔，多选）：
  - `RAW`：`RawMediaStore.saveRawImage()` 用 `DngCreator` 写 DNG 到 `DCIM/<folder>/`。
  - `JPG` / `HEIF`：交给 `executeCaptureTask()`。
- 解拜耳：`DemosaicEngine.processFromBuffer()` → JNI `nativeProcess`：
  - 参数：Bayer 排列、黑/白电平、白平衡增益、CCM（合成 Bradford + XYZ→sRGB/P3）、Shading Map 与 LSC 强度、裁剪框、旋转、线性/伽马模式、高光恢复、全动态范围等。
  - 8-bit（JPG）：`ARGB_8888`，sRGB。
  - 16-bit（HEIF）：`RGBA_F16`，Display P3；`HeifWriter` 写入 HEIC（EXIF 通过临时 1x1 JPEG 生成再嵌入）。
- 输出：
  - JPG：`CaptureProcessor.writeJpeg()` → `DemosaicEngine.encodeJpeg()`（自研 JPEG 编码器）→ MediaStore，随后用 `ExifInterface` 写 EXIF（方向归一化为 1）。
  - HEIF：`saveHeifBitmap()` → `HeifWriter`。
- 水印：`WatermarkProcessor` 在保存前绘制（内部/外部位置、时间/参数/算法/自定义文本）。

### 3.2 JPG 直出管线（Direct 模式）

- 仅当 `KEY_JPEG_SOURCE == "Direct"`（主界面 JPG 直出模式或设置开关打开）：
  - `CameraManager.configureImageReaders` 不创建 RAW Reader；主 Reader 格式优先 `0x36`（`YCBCR_P010`，10-bit，按最大 JPEG 尺寸匹配）否则 `YUV_420_888`。
  - `buildCaptureRequest()` 不加 RAW target。
- 取帧：`dispatchDirectJpegTask`：
  - `format == 0x36 || YUV_420_888` → `DemosaicEngine.yuvToBitmap()` → JNI `nativeYuvToBitmap`（当前按 BT.601 转 RGB；P010 取高 8 位）。
  - （若 Reader 实际返回 `JPEG`，则直接解码，但当前 Direct Reader 配置为 YUV/P010。）
  - 应用当前裁剪框 → 旋转 → 水印 → `writeJpeg()` 保存。
- 注意：Direct 模式下「保存格式」会被 `SettingsActivity` 限制为 JPG；点击 RAW/HEIF 会自动退出 Direct。

### 3.3 文件与元数据

- 目录：`DCIM/<default_storage_folder>/`（默认 `wCam`）。
- 命名：`yyyyMMdd_HHmmss_SSS.<ext>`（单拍）/ 连拍使用 `createBurstDisplayName`。
- JPG EXIF：宽高、方向 NORMAL（像素已旋转）、机型/软件、曝光参数、GPS 等，由 `CaptureProcessor.writeExifMetadata` 写入。

## 4. Native 模块

### 4.1 去马赛克（`app/src/main/cpp/demosaic/`）

支持算法：`Fast(Bilinear)`、`AHD`、`EAHD`、`HPHD`、`VNG4`、`RCD`、`AMaZE`、`LMMSE`、`DCB`、`IGV`，另有 `None/Mono/LumaSum/RgbCh/Bin4/Bin9/Bin16/Bright4` 等简单模式。

**如实说明**：这些命名算法是移动端简化实现，共享「方向性绿插值 + 色差/比值恢复及局部加权」的基本结构，部分（AMaZE/HPHD/RCD/AHD/VNG4）与同名参考算法差距较大；不要以名称推断画质或完整性。`nativeProcess` 负责参数解析、CCM 合成、完整动态范围归一化、算法分发、裁剪/旋转与输出像素格式封装。

### 4.2 JPEG 编码器（`jpeg_encoder.cpp`）

- 目的：Android `Bitmap.compress` 无法指定色度采样，故自研 baseline JPEG 编码。
- 流程：ARGB 像素 → YCbCr 8-bit 转换 → 按采样因子构建 Y/Cb/Cr 平面（444:1×1；422:2×1；420:2×2，色度取平均）→ （可选）Cb/Cr 盒式模糊降噪 → 8×8 二维 DCT → 标准量化表（按质量缩放）→ zigzag → 标准 Huffman 表 → 位流（0xFF 字节填充）。
- 参数：`quality` 1–100；`subsampling` 0=444 / 1=422 / 2=420；`denoise` 0–100（radius=1+strength*3/100，mix=min(1, strength/70)，在色度平面执行）。
- 输出可由标准 JPEG 解码器读取，EXIF 由 Java 侧 `ExifInterface` 追加。DHT/DQT/SOF0/SOS 均写入标准表；SOF0 中的 sampling factor 与请求的 444/422/420 一致。

### 4.3 其他 JNI

- `nativeYuvToBitmap`：`YUV_420_888` / `YCBCR_P010` → ARGB_8888（当前实现简化，假定平面排布简单、P010 直接右移 8 位）。
- `nativeCalculateHistogram`（histogram.cpp）：直方图采样统计（由 `CameraStreamMonitor` 调用）。

## 5. 设置与持久化

`PreferenceManager` 的键（节选，全部默认值与界面以代码为准）：

- 格式/画质：`output_format`（默认 `JPG`，可 `RAW`/`JPG`/`HEIF` 逗号组合）、`image_quality`（95）、`chroma_subsampling`（`444`）、`chroma_denoise`（10）。
- 模式：`current_mode_index`、`settings_jpeg_source`（`Demosaic`/`Direct`）、`burst_enabled`、`burst_format`。
- 镜头：`lens_id`、`physical_lens_id`。
- 手动参数：`param_ev_*`、`param_wb_*`、`param_iso_*`、`param_s_*`、`param_af_*`。
- 编码/动态范围/直方图/OIS：`settings_encoding_mode`、`settings_dynamic_range`、`histogram_visible`、`settings_ois_enabled`（默认开；设备不支持 OIS 时由 `LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION` 判断后自动忽略）。
- 水印：`wm_mode`、`wm_show_time`、`wm_show_params`、`wm_show_algo`、`wm_show_text`、`wm_custom_text`。
- 自动拍摄/定时：`countdown_val_x10`、`auto_capture_mode`、`auto_interval_sec`、`auto_interval_duration`、`auto_continuous_count`、`auto_black_screen`。

格式芯片联动规则（`SettingsActivity.setupFormatChip` / `updateVisibilityByFormats`）：
- RAW/JPG/HEIF 始终可点（至少保留一个）。
- 新增 RAW 或 HEIF 时，如当前处于 Direct 或 Burst：自动切回 `Demosaic`、关闭 Burst、模式置 0，并复位 Direct 开关。
- 打开 Direct 开关时：格式强制为 `JPG`，只显示 JPG 相关项；色度采样仅在含 JPG 时显示。

## 6. 机型适配要点

> **个人玩具项目：只针对当前这一台手机 + 当前系统软件版本做过开发验证——vivo V2509A，`PD2509E_A_16.0.30.28.W10`（Android 16 / Funtouch OS 16.0，SDK 36），系统构建时间 2026-10-20 20:52:37 CST（incremental `compiler261020205104`）。** 连这套组合也不保证一定能用；系统升级/降级后也可能用不了。其他机型或系统版本一律回退默认配置，能用但不保证好用。

- `ConfigManager` 读取 `assets/configs.json`：以 `Build.MODEL` 匹配 `device_configs`，否则用 `default_config`。
- `CameraConfig` 字段：`id`（相机 ID / 物理 ID）、`name`、`logical_id`（实际 `openCamera` 使用的 ID）、`supports_raw`、`preview_size`。
- **vivo V2509A（系统 `PD2509E_A_16.0.30.28.W10`，构建时间 2026-10-20 20:52:37 CST，唯一开发验证机型）**：所有后置物理镜头被系统暴露为独立相机 ID（2 主摄 6.25mm、3 长焦 13.3mm、4 广角 2.32mm、5 超长焦 31.25mm，均 RAW=true 且支持 1920x1440@30）。当前配置把 2/3/4 分别作为独立相机打开（`logical_id == id`），默认 `default_logical_camera_id = "2"`；相机 5 暂未放入界面。之前使用逻辑 0 + `physicalCameraId` 会令 MTK HAL 崩溃，故禁用。
- 其他机型/系统版本未适配，不要视为可用；同型号升级或降级系统后也可能失效。

## 7. 已知限制与风险

1. **个人玩具项目**：只针对当前手机 vivo V2509A + 当前系统软件版本 `PD2509E_A_16.0.30.28.W10`（Android 16，构建时间 2026-10-20 20:52:37 CST）做过开发验证；**连这套组合也不保证一定能用**，更新系统后也可能用不了，其他机型/系统版本上能用但不保证好用，兼容性与稳定性不做承诺。
2. 视频/RAW 录制/高速视频未实现，仅有模式占位。
3. 去马赛克与部分 JNI（如 P010/YUV 转换）是简化实现，未覆盖全部格式/边界条件。
4. `CaptureManager` 的待处理队列在异常丢帧时的清理、`MainActivity` 大而全的结构、状态分散在 SharedPreferences 等属于既有技术债，按当前要求不做重构。
5. 色度采样与色域降噪仅作用于 JPG；HEIF 由系统编码器决定参数。
6. 测试只有 16 个纯函数单元测试，Camera2/native/JPEG 编码器需真机回归。
7. 仅适配当前这一台机型/系统版本，其他设备需要自行补充 `configs.json` 并验证 HAL 兼容性。
