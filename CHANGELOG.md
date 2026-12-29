# Changelog

版本号规则见 [README.md](README.md#版本号规则)。这里只记录面向交付的版本变更，逐条开发记录请使用 `git log`。

## [1.1.2] - 2026-12-29

### Changed
- 文档进一步明确：只针对当前手机 vivo V2509A + 当前系统软件版本做过开发验证，**连这套组合也不保证一定能用**，系统更新（升级/降级）后也可能用不了。
- 文档补全系统软件版本号与构建时间：版本号 `PD2509E_A_16.0.30.28.W10`（Android 16 / Funtouch OS 16.0，SDK 36），构建时间 `2026-10-20 20:52:37 CST`（incremental `compiler261020205104`）。

## [1.1.1] - 2026-12-29

### Changed
- 文档明确项目定位为**个人玩具项目**：只针对当前手机 vivo V2509A + 当前系统软件版本做过开发验证，连这套组合也不保证一定能用，系统更新后可能用不了；其他机型/系统版本上能用但不一定好用。
- 设置项「光学防抖（OIS）」默认值由关改为**开**（设备不支持 OIS 时自动忽略）。

### Fixed
- 修正 README 中设备适配范围与 OIS 默认值的描述，消除歧义。

## [1.1.0] - 2026-12-29

### Added
- 设置页新增 **色度采样**（444 / 422 / 420，默认 444），位于 JPG 图像质量下方。
- 设置页新增 **色域降噪** 滑块（0–100，默认 10），作用于 JPG 的 Cb/Cr 色度平面。
- 自研 C++ baseline JPEG 编码器（`app/src/main/cpp/jpeg_encoder.cpp` + JNI `nativeEncodeJpeg`），支持三种色度采样与色度降噪，替代无法控制采样的 `Bitmap.compress`（失败时仍回退系统编码）。
- 根目录新增 `README.md`、`CHANGELOG.md`，新增 `docs/ARCHITECTURE.md`；确立 `MAJOR.MINOR.PATCH` 版本号规则。

### Fixed
- 修复启动闪退：`CameraCoordinator` 会话创建/恢复并发导致 `CameraCaptureSession` 被关闭后仍调用 `setRepeatingRequest`。
- 修复切后台/锁屏再回来时的崩溃：给 `CameraStreamMonitor` 增加 `stop()`，冻结恢复加防重入与前台 RESUMED 判断；`openCamera` 异常兜底。
- 修复 vivo V2509A 预览黑屏与相机 HAL 崩溃：
  - 不再向 `OutputConfiguration` 写 `physicalCameraId`（避免 MTK featurepipe `camerahalserver` SIGSEGV）；
  - 合并重复的 `createPreviewSession()` 调用，避免同一 Surface 二次连接导致会话配置失败；
  - `PreviewGlRenderer` 每帧用 `eglQuerySurface` 获取真实表面尺寸，修复预览只占左侧约 2/3、右侧黑边。
- 修复 vivo V2509A 广角/长焦无法切换：`configs.json` 中 V2509A 的镜头改用独立相机 ID（2=主摄、3=长焦、4=广角），默认逻辑相机设为 `2`。
- 修复设置页 RAW / HEIF 格式芯片被禁用无法点击：格式芯片始终可选；选中 RAW/HEIF 时自动退出「JPG 直出」/「连拍」模式；打开「相机直出 JPG」时强制格式回到 JPG。

### Changed
- 版本体系调整为 `1.1.0` / `versionCode 10100`（新规则计算，兼容原 `versionName 1.0`）。
- 项目目录与文档整理：移除历史分析稿、归档文档、临时产物与无用草稿；`.gitignore` 排除 `.workbuddy/`、`.artifacts/`、`.agents/`、`.idea/`、`.vscode/`、`.kotlin/`、构建产物、APK 与 keystore 等。
- JPG 保存改走自研编码器后，EXIF 写入流程保持不变；色度采样与色域降噪在真机导出的 JPEG 上验证通过。

## [1.0.0] - 2026-08-13

该版本为仓库历史基线（旧 `versionName` 为 `1.0` / `versionCode 1`），包含以下已落地能力：

### Added
- Camera2 RAW 拍摄与 DNG 保存（`DngCreator` + MediaStore）。
- 自研 RAW → 位图管线：黑电平、白平衡、CCM 合成（Bradford + XYZ→sRGB/P3）、Shading/LSC、高光恢复、8-bit ARGB / 16-bit RGBA_F16（Display P3）输出。
- 去马赛克算法集合：Bilinear / AHD / EAHD / HPHD / VNG4 / RCD / AMaZE / LMMSE / DCB / IGV，以及简单处理模式（RGB通道、原始拜耳、灰度、亮度、4合1/9合1/16合1、4倍亮度）。均为面向移动端的简化实现，不等同于同名参考算法。
- JPG 直出（ISP YUV/YCBCR_P010 → Bitmap → JPG，跳过解拜耳）。
- 高速连拍、间隔拍摄、连续自动拍摄、倒计时、长时间拍摄息屏防烧屏。
- 手动 EV / WB / ISO / 快门 / 对焦、触摸对焦测光、AE/AF 锁定、双指变焦。
- 直方图、构图网格、裁剪比例框、水印（内部/外部）、闪光灯模式、OIS 开关。
- 设置页：格式多选、JPG 质量、编码方式（线性/伽马）、动态范围、直方图、OIS、水印、相机参数导出；JPG 直出与去马赛克切换、格式芯片可见性随模式变化。
- 机型配置 `configs.json`（当前适配机型 vivo `V2509A`，另有历史遗留配置条目）与相机信息调试输出。
- 预览 OpenGL 渲染器（OES 纹理、线性/伽马预览）、直方图 native 采样。
- 16 个 JVM 单元测试（文件名、拍摄方向、参数解析与映射、格式判断）。

### Known limitations（基线时已存在）
- RAW 录制、视频录制、高速视频仅为模式占位。
- 仅针对 vivo V2509A + 系统 `PD2509E_A_16.0.30.28.W10` 做过验证，其余机型/系统版本回退默认配置，不保证可用。
- 采集链路与 native 代码缺少自动化测试。

---

更早的逐条提交请查看 `git log`（仓库首个提交为 2026-06-28）。
