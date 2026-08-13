package com.example.wcam.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.hardware.camera2.*
import android.media.Image
import android.os.Handler
import android.util.Log
import android.view.Surface
import com.example.wcam.PreferenceManager
import com.example.wcam.ui.ManualParamController
import java.nio.ByteBuffer
import com.example.wcam.util.FileLogger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService

/**
 * Orchestrates the high-level capture flow (RAW, JPG, burst matching).
 */
class CaptureManager(
    private val cameraManager: CameraManager,
    private val captureProcessor: CaptureProcessor,
    private val preferenceManager: PreferenceManager,
    private val captureExecutor: ExecutorService,
    private val backgroundHandler: Handler,
    private val listener: CaptureListener
) {

    interface CaptureListener {
        fun onCaptureStarted(shutterNanos: Long)
        fun onHardwareExposureStarted(exposureMs: Long)
        fun onCaptureCompleted(uri: android.net.Uri?)
        fun onCaptureFailed(message: String)
        fun onReadyToResumePreview()
        fun getActiveCameraCharacteristics(): CameraCharacteristics?
        fun getPhotoParamState(): PhotoParamState
        fun getPreviewAutoValues(): ManualParamController.PreviewAutoValues
        fun getFlashMode(): FlashMode
        fun getZoomRatio(): Float
        fun getDeviceRotationDegrees(): Int
        fun getSensorOrientation(): Int
        fun getLensFacing(): Int?
        fun getCurrentCropRect(): Rect?
        fun getImageQuality(): Int
        fun getCameraCapabilities(): CameraCapabilities
        fun getLocation(): android.location.Location?
    }

    private var config: com.example.wcam.util.ConfigManager? = null

    fun setConfig(configManager: com.example.wcam.util.ConfigManager) {
        config = configManager
    }

    private val pendingRawImages = ConcurrentHashMap<Long, Image>()
    private val pendingJpegImages = ConcurrentHashMap<Long, Image>()
    private val pendingCaptureResults = ConcurrentHashMap<Long, TotalCaptureResult>()
    private val captureStartTimeMap = ConcurrentHashMap<Long, Long>()

    @Volatile
    var isCaptureInProgress = false
        private set

    private val MAX_PENDING_TASKS = 12 // Increased for high-end devices with 16GB+ RAM
    private val pendingTaskCount = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var isContinuousBurstActive = false

    /** Build a still-capture request from shared params (used by single & burst) */
    private fun buildCaptureRequest(camera: CameraDevice, previewSurface: Surface?, tag: Long): CaptureRequest.Builder {
        return camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            val isDirectMode = preferenceManager.getString(PreferenceManager.KEY_JPEG_SOURCE, "Demosaic") == "Direct"
            if (!isDirectMode) cameraManager.rawImageReader?.surface?.let { addTarget(it) }
            cameraManager.jpegImageReader?.surface?.let { addTarget(it) }
            previewSurface?.let { addTarget(it) }
            setTag(tag)
            PhotoParamMapper.applyPhotoParamsToRequest(this,
                listener.getPhotoParamState(), listener.getCameraCapabilities(),
                listener.getPreviewAutoValues().iso, listener.getPreviewAutoValues().shutterNanos, false)
            listener.getFlashMode().applyToRequest(this, isStillCapture = true)
            val zoomRatio = listener.getZoomRatio()
            val chars = listener.getActiveCameraCharacteristics()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
            } else chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { rect ->
                val cw = (rect.width() / zoomRatio).toInt(); val ch = (rect.height() / zoomRatio).toInt()
                val l = (rect.width() - cw) / 2; val t = (rect.height() - ch) / 2
                set(CaptureRequest.SCALER_CROP_REGION, Rect(l, t, l + cw, t + ch))
            }
            set(CaptureRequest.JPEG_ORIENTATION, CaptureOrientationCalculator.captureRotation(
                listener.getSensorOrientation(), listener.getLensFacing(), listener.getDeviceRotationDegrees()).degrees)
            
            // Apply NOISE_REDUCTION_MODE_OFF as requested
            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
            // Also turn off Edge Enhancement for a more "raw" look from YUV
            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)

            // Apply OIS if enabled and in RAW or Direct JPG mode
            val isOisEnabled = preferenceManager.getBoolean(PreferenceManager.KEY_OIS_ENABLED, false)
            val currentMode = preferenceManager.getInt(PreferenceManager.KEY_CURRENT_MODE, 0)
            // 0: RAW拍摄, 1: JPG直出
            if (isOisEnabled && (currentMode == 0 || currentMode == 1)) {
                val oisModes = chars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                if (oisModes != null && oisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
                    set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }
            } else {
                set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            }
        }
    }

    fun capturePhoto(camera: CameraDevice, session: CameraCaptureSession, previewSurface: Surface?) {
        if (isCaptureInProgress) return
        if (pendingTaskCount.get() >= MAX_PENDING_TASKS) { Log.w("CaptureManager", "Too many pending tasks"); return }
        isCaptureInProgress = true
        listener.onCaptureStarted(calculateShutterNanos())
        val tag = System.currentTimeMillis()
        try {
            val builder = buildCaptureRequest(camera, previewSurface, tag)
            Log.d("CaptureTimer", "[$tag] Shutter pressed")
            session.stopRepeating()
            session.capture(builder.build(), stillCaptureCallback, backgroundHandler)
        } catch (e: Exception) { FileLogger.e("CaptureManager", "Capture failed", e); finishWithError("拍照失败") }
    }

    /** Continuous burst via setRepeatingRequest (hold-to-burst) */
    fun startContinuousBurst(camera: CameraDevice, session: CameraCaptureSession, previewSurface: Surface?) {
        if (isCaptureInProgress) return
        isCaptureInProgress = true
        isContinuousBurstActive = true
        try {
            val builder = buildCaptureRequest(camera, previewSurface, System.currentTimeMillis())
            Log.d("CaptureManager", "[BURST] Starting continuous burst")
            session.stopRepeating()
            session.setRepeatingRequest(builder.build(), burstRepeatingCallback, backgroundHandler)
        } catch (e: Exception) { FileLogger.e("CaptureManager", "Burst start failed", e); finishWithError("连拍启动失败") }
    }

    /** Stop burst and restore preview */
    fun stopContinuousBurst(session: CameraCaptureSession?, previewBuilder: CaptureRequest.Builder?, handler: Handler?) {
        Log.d("CaptureManager", "[BURST] Stopping burst")
        isContinuousBurstActive = false
        isCaptureInProgress = false
        if (session != null && previewBuilder != null && handler != null) {
            try { session.setRepeatingRequest(previewBuilder.build(), null, handler) }
            catch (e: Exception) { Log.e("CaptureManager", "Preview resume failed", e) }
        }
    }

    private val burstRepeatingCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val sensorTimestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
            pendingCaptureResults[sensorTimestamp] = result
            captureStartTimeMap[sensorTimestamp] = request.tag as? Long ?: System.currentTimeMillis()
            processPendingCaptures()
        }
        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            Log.e("CaptureManager", "Burst frame failed: ${failure.reason}")
        }
    }

    private fun calculateShutterNanos(): Long {
        val state = listener.getPhotoParamState()
        val defaultShutter = config?.getLong("default_shutter_nanos", 100_000_000L) ?: 100_000_000L
        return if (state.shutter.isAuto) {
            listener.getPreviewAutoValues().shutterNanos ?: defaultShutter
        } else {
            state.shutter.manualValue ?: defaultShutter
        }
    }

    private val stillCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
            val exposureNanos = request.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: calculateShutterNanos()
            listener.onHardwareExposureStarted(exposureNanos / 1_000_000L)
        }

        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val wallTime = request.tag as? Long ?: System.currentTimeMillis()
            Log.d("CaptureTimer", "[$wallTime] Hardware capture completed in ${System.currentTimeMillis() - wallTime}ms")
            
            val sensorTimestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
            pendingCaptureResults[sensorTimestamp] = result
            captureStartTimeMap[sensorTimestamp] = wallTime
            
            // 立即检查是否可以分发任务并恢复快门
            processPendingCaptures()
        }

        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            finishWithError("拍照失败")
        }
    }

    fun onRawImageAvailable(image: Image) {
        pendingRawImages[image.timestamp] = image
        processPendingCaptures()
    }

    fun onJpegImageAvailable(image: Image) {
        pendingJpegImages[image.timestamp] = image
        processPendingCaptures()
    }

    private fun processPendingCaptures() {
        val chars = listener.getActiveCameraCharacteristics() ?: return
        
        // Process RAW-based captures (keep existing flow)
        for (timestamp in pendingRawImages.keys()) {
            val image = pendingRawImages[timestamp]
            val result = pendingCaptureResults[timestamp]
            val wallTime = captureStartTimeMap[timestamp]
            
            if (image != null && result != null && wallTime != null) {
                pendingRawImages.remove(timestamp)
                pendingCaptureResults.remove(timestamp)
                captureStartTimeMap.remove(timestamp)
                
                dispatchRawCaptureTask(image, result, chars, wallTime)
            }
        }
        
        // Process Direct JPEG captures (separate path, uses JPEG from ISP)
        for (timestamp in pendingJpegImages.keys()) {
            val image = pendingJpegImages[timestamp]
            val result = pendingCaptureResults[timestamp]
            val wallTime = captureStartTimeMap[timestamp]
            
            if (image != null && result != null && wallTime != null) {
                pendingJpegImages.remove(timestamp)
                pendingCaptureResults.remove(timestamp)
                captureStartTimeMap.remove(timestamp)
                
                dispatchDirectJpegTask(image, result, chars, wallTime)
            }
        }
    }

    private fun dispatchRawCaptureTask(image: Image, result: TotalCaptureResult, chars: CameraCharacteristics, wallTime: Long) {
        val formatString = preferenceManager.getString(PreferenceManager.KEY_OUTPUT_FORMAT, "JPG")
        val formats = formatString.split(",").filter { it.isNotEmpty() }.toSet()
        
        // 关键点：在分发任务给线程池的一瞬间，立即释放快门锁，让用户可以进行下一次拍摄
        // (skip during continuous burst — stopBurst handles it)
        if (!isContinuousBurstActive) {
            isCaptureInProgress = false
            listener.onReadyToResumePreview()
        }
        
        val task = prepareCaptureTask(image, result, chars, formatString, wallTime)
        
        pendingTaskCount.incrementAndGet()
        captureExecutor.submit {
            try {
                if (formats.contains("RAW")) {
                    val uri = captureProcessor.saveRawImage(image, chars, result, task.exifOrientation, task.location, wallTime)
                    listener.onCaptureCompleted(uri)
                }

                // When Direct JPEG mode is active, skip demosaic-based JPG processing
                // (the JPEG path in dispatchDirectJpegTask handles JPG output)
                val jpegSource = preferenceManager.getString(PreferenceManager.KEY_JPEG_SOURCE, "Demosaic")
                val skipSoftwareJpg = jpegSource == "Direct" && formats.contains("JPG")
                val needsHeif = formats.contains("HEIF")
                
                if ((formats.contains("JPG") && !skipSoftwareJpg) || needsHeif) {
                    // When Direct mode is active, strip JPG from formats for demosaic
                    // (only HEIF needs demosaic processing)
                    val demosaicFormats = if (skipSoftwareJpg) {
                        formats.filter { it != "JPG" }.toSet()
                    } else {
                        formats
                    }
                    executeCaptureTask(task, chars, result, demosaicFormats)
                }
            } catch (e: Exception) {
                FileLogger.e("CaptureManager", "Background task failed", e)
            } finally {
                // 处理完成后释放 Image，配合 CameraManager 中 maxImages=30 的设置，
                // 即使不立即释放也能支撑大量连拍。
                image.close()
                pendingTaskCount.decrementAndGet()
            }
        }
    }

    /**
     * Hardware direct JPEG output path: uses ISP-encoded JPEG from ImageFormat.JPEG ImageReader.
     * Bypasses demosaic entirely. Applies crop (green frame) and watermark, then saves.
     */
    private fun dispatchDirectJpegTask(image: Image, result: TotalCaptureResult, chars: CameraCharacteristics, wallTime: Long) {
        // In Direct mode, we only have JPEG images and format is always "JPG"
        // This is already guaranteed by the mode toggle in MainActivity
        val jpegSource = preferenceManager.getString(PreferenceManager.KEY_JPEG_SOURCE, "Demosaic")
        if (jpegSource != "Direct") {
            image.close()  // Not in Direct mode, JPEG not needed
            return
        }
        
        // Release shutter lock (skip during continuous burst — stopBurst handles it)
        if (!isContinuousBurstActive) {
            isCaptureInProgress = false
            listener.onReadyToResumePreview()
        }
        
        pendingTaskCount.incrementAndGet()
        captureExecutor.submit {
            try {
                val format = image.format
                var bitmap: Bitmap? = null
                
                if (format == android.graphics.ImageFormat.JPEG) {
                    // Extract JPEG bytes from the Image
                    val buffer = image.planes[0].buffer
                    val jpegBytes = ByteArray(buffer.remaining())
                    buffer.get(jpegBytes)
                    
                    val startTime = System.currentTimeMillis()
                    Log.d("CaptureTimer", "[$wallTime] Direct JPEG path started, size=${jpegBytes.size} bytes")
                    
                    // Decode JPEG bytes to Bitmap for crop/watermark processing
                    val opts = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
                        ?: throw Exception("Failed to decode hardware JPEG")
                    Log.d("CaptureTimer", "[$wallTime] JPEG decode finished in ${System.currentTimeMillis() - startTime}ms, size=${bitmap.width}x${bitmap.height}")
                } else if (format == 0x36 || format == android.graphics.ImageFormat.YUV_420_888) {
                    val startTime = System.currentTimeMillis()
                    val formatName = if (format == 0x36) "P010 (10-bit)" else "YUV_420_888"
                    Log.d("CaptureTimer", "[$wallTime] Direct YUV path started ($formatName)")
                    
                    bitmap = DemosaicEngine.yuvToBitmap(image)
                    Log.d("CaptureTimer", "[$wallTime] YUV to Bitmap finished in ${System.currentTimeMillis() - startTime}ms")
                } else {
                    throw Exception("Unsupported Direct mode format: $format")
                }

                if (bitmap == null) throw Exception("Failed to obtain bitmap in Direct mode")
                
                // Apply crop (green frame) if configured
                val cropRect = listener.getCurrentCropRect()
                if (cropRect != null) {
                    val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    if (sensorSize != null) {
                        val scaleX = bitmap.width.toFloat() / sensorSize.width()
                        val scaleY = bitmap.height.toFloat() / sensorSize.height()
                        val cropLeft = (cropRect.left * scaleX).toInt().coerceAtLeast(0)
                        val cropTop = (cropRect.top * scaleY).toInt().coerceAtLeast(0)
                        val cropRight = (cropRect.right * scaleX).toInt().coerceAtMost(bitmap.width)
                        val cropBottom = (cropRect.bottom * scaleY).toInt().coerceAtMost(bitmap.height)
                        val cropWidth = cropRight - cropLeft
                        val cropHeight = cropBottom - cropTop
                        
                        if (cropWidth > 0 && cropHeight > 0 && (cropWidth != bitmap.width || cropHeight != bitmap.height)) {
                            val croppedBitmap = Bitmap.createBitmap(bitmap, cropLeft, cropTop, cropWidth, cropHeight)
                            if (croppedBitmap != bitmap) {
                                bitmap.recycle()
                                bitmap = croppedBitmap
                            }
                            Log.d("CaptureTimer", "[$wallTime] Crop applied: ${bitmap.width}x${bitmap.height}")
                        }
                    }
                }
                
                // Apply rotation
                val rotation = CaptureOrientationCalculator.captureRotation(
                    sensorOrientation = listener.getSensorOrientation(),
                    lensFacing = listener.getLensFacing(),
                    deviceRotationDegrees = listener.getDeviceRotationDegrees(),
                )
                
                // Decode from YUV implies we need to handle rotation manually if not done by ISP
                // (In YUV path, we usually need to rotate the bitmap)
                val needRotation = (format == 0x36 || format == android.graphics.ImageFormat.YUV_420_888)
                val finalRotation = if (needRotation) rotation.degrees else 0

                // Apply watermark if configured
                val wmMode = preferenceManager.getString("wm_mode", "None")
                val isDemosaicMode = preferenceManager.getBoolean("settings_algo_is_demosaic", true)
                val savedAlgo = if (isDemosaicMode) preferenceManager.getString("algo_demosaic_choice", "Fast")
                               else preferenceManager.getString("algo_simple_choice", "RGB通道")
                val algoDisplayName = savedAlgo.split('：', ':')[0].trim()
                val wmConfig = WatermarkProcessor.WatermarkConfig(
                    type = wmMode,
                    showTime = preferenceManager.getBoolean("wm_show_time", true),
                    showParams = preferenceManager.getBoolean("wm_show_params", true),
                    showAlgo = preferenceManager.getBoolean("wm_show_algo", true),
                    showText = preferenceManager.getBoolean("wm_show_text", false),
                    customText = preferenceManager.getString("wm_custom_text", "wCam"),
                    algoName = algoDisplayName
                )
                
                val isBurst = preferenceManager.getBoolean(PreferenceManager.KEY_BURST_ENABLED, false)
                val saveStart = System.currentTimeMillis()
                val uri = captureProcessor.saveDirectJpeg(
                    bitmap = bitmap,
                    rotationDegrees = finalRotation,
                    timestamp = wallTime,
                    quality = listener.getImageQuality(),
                    characteristics = chars,
                    captureResult = result,
                    location = listener.getLocation(),
                    wmConfig = wmConfig,
                    useNanoTime = isBurst
                )
                Log.d("CaptureTimer", "[$wallTime] Direct JPEG save finished in ${System.currentTimeMillis() - saveStart}ms")
                Log.d("CaptureTimer", "[$wallTime] TOTAL direct JPEG time: ${System.currentTimeMillis() - wallTime}ms")
                
                listener.onCaptureCompleted(uri)
                bitmap.recycle()
            } catch (e: Exception) {
                FileLogger.e("CaptureManager", "Direct JPEG task failed", e)
                listener.onCaptureFailed("直出JPG处理失败: ${e.message}")
            } finally {
                image.close()
                pendingTaskCount.decrementAndGet()
            }
        }
    }



    private fun prepareCaptureTask(image: Image, result: TotalCaptureResult, chars: CameraCharacteristics, format: String, timestamp: Long): CaptureTask {
        var iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
        
        // --- 核心修复：应用数字增益 (Post RAW Sensitivity Boost) ---
        // 只有应用了此增益，照片亮度才能与 ISP 生成的预览流对齐
        val boost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
        if (boost != 100) {
            iso = (iso * (boost / 100f)).toInt()
        }

        val lscStrength = config?.getFloat("lsc_strength", 1.30f) ?: 1.30f
        val currentLsc = lscStrength * (if (iso <= 100) 1.0f else if (iso >= 3200) 0.5f else 1.0f - ((iso - 100).toFloat() / 3100f * 0.5f))
        
        val algoKey = mapAlgoKey(preferenceManager.getString(PreferenceManager.KEY_DEMOSAIC_ALGO, "Fast"))
        
        val rotation = CaptureOrientationCalculator.captureRotation(
            sensorOrientation = listener.getSensorOrientation(),
            lensFacing = listener.getLensFacing(),
            deviceRotationDegrees = listener.getDeviceRotationDegrees(),
        )

        val bayerPattern = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        val blackLevelPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val defaultBlackLevel = config?.getInt("default_black_level", 64) ?: 64
        val blackLevel = if (blackLevelPattern != null) {
            (blackLevelPattern.getOffsetForIndex(0, 0) + blackLevelPattern.getOffsetForIndex(1, 0) + 
             blackLevelPattern.getOffsetForIndex(0, 1) + blackLevelPattern.getOffsetForIndex(1, 1)) / 4
        } else defaultBlackLevel
        val whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: (config?.getInt("default_white_level", 1023) ?: 1023)
        
        val wbGains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val wbArray = if (wbGains != null) floatArrayOf(wbGains.red, wbGains.greenEven, wbGains.greenOdd, wbGains.blue)
                      else floatArrayOf(1.0f, 1.0f, 1.0f, 1.0f)

        val shadingMapObj = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        val shadingMapData = if (shadingMapObj != null) {
            val data = FloatArray(shadingMapObj.rowCount * shadingMapObj.columnCount * 4)
            shadingMapObj.copyGainFactors(data, 0)
            data
        } else null
        val shadingMapSize = if (shadingMapObj != null) android.util.Size(shadingMapObj.columnCount, shadingMapObj.rowCount) else null

        val cct = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1) ?: chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
        val ccm = FloatArray(9)
        if (cct != null) {
            val rationals = arrayOfNulls<android.util.Rational>(9)
            cct.copyElements(rationals, 0)
            for (i in 0 until 9) ccm[i] = rationals[i]?.toFloat() ?: 0f
        } else {
            ccm[0] = 1f; ccm[4] = 1f; ccm[8] = 1f
        }

        val plane = image.planes[0]
        // Use the Image's buffer directly to save memory. 
        // duplicate() ensures we have an independent position/limit for this task.
        val buffer = plane.buffer.duplicate()

        return CaptureTask(
            rawBuffer = buffer,
            width = image.width, height = image.height,
            rowStride = plane.rowStride, pixelStride = plane.pixelStride,
            captureStartTime = timestamp,
            metadata = CaptureMetadata(iso, wbArray, ccm, shadingMapData, shadingMapSize, bayerPattern, blackLevel, whiteLevel, currentLsc),
            algoKey = algoKey, savedFormat = format,
            rotationDegrees = rotation.degrees, exifOrientation = rotation.exifOrientation,
            cropRect = listener.getCurrentCropRect(),
            location = listener.getLocation()
        )
    }

    private fun executeCaptureTask(task: CaptureTask, chars: CameraCharacteristics, result: TotalCaptureResult, formats: Set<String>) {
        val wallTime = task.captureStartTime
        try {
            val demosaicStart = System.currentTimeMillis()
            val useLinear = preferenceManager.getString(PreferenceManager.KEY_ENCODING_MODE, "Gamma") == "Linear"
            val useOis = preferenceManager.getBoolean(PreferenceManager.KEY_OIS_ENABLED, false)
            val useFullDR = preferenceManager.getString(PreferenceManager.KEY_DYNAMIC_RANGE, "Limited") == "Full"

            // 8-bit Bitmap for JPEG
            var bitmap8: Bitmap? = null
            if (formats.contains("JPG")) {
                bitmap8 = DemosaicEngine.processFromBuffer(
                    task.rawBuffer, task.width, task.height, task.rowStride, task.pixelStride,
                    task.algoKey, task.metadata.wbArray, task.metadata.ccm, 
                    task.metadata.shadingMap, task.metadata.shadingMapSize,
                    task.metadata.bayerPattern, task.metadata.blackLevel, task.metadata.whiteLevel, task.metadata.lscStrength,
                    task.cropRect, task.rotationDegrees,
                    highBitDepth = false,
                    useLinear = useLinear,
                    useNRLab = useOis,
                    useFullDynamicRange = useFullDR
                )
            }

            // 16-bit Bitmap for HEIF (Always 16-bit regardless of linear/gamma)
            var bitmap16: Bitmap? = null
            if (formats.contains("HEIF")) {
                bitmap16 = DemosaicEngine.processFromBuffer(
                    task.rawBuffer, task.width, task.height, task.rowStride, task.pixelStride,
                    task.algoKey, task.metadata.wbArray, task.metadata.ccm, 
                    task.metadata.shadingMap, task.metadata.shadingMapSize,
                    task.metadata.bayerPattern, task.metadata.blackLevel, task.metadata.whiteLevel, task.metadata.lscStrength,
                    task.cropRect, task.rotationDegrees,
                    highBitDepth = true,
                    useLinear = useLinear,
                    useNRLab = useOis,
                    useFullDynamicRange = useFullDR
                )
            }
            Log.d("CaptureTimer", "[$wallTime] Demosaic finished in ${System.currentTimeMillis() - demosaicStart}ms")

            val isDemosaicMode = preferenceManager.getBoolean("settings_algo_is_demosaic", true)
            val savedAlgo = if (isDemosaicMode) preferenceManager.getString("algo_demosaic_choice", "Fast") 
                           else preferenceManager.getString("algo_simple_choice", "RGB通道")
            val algoDisplayName = savedAlgo.split('：', ':')[0].trim()

            val wmMode = preferenceManager.getString("wm_mode", "None")
            val wmConfig = WatermarkProcessor.WatermarkConfig(
                type = wmMode,
                showTime = preferenceManager.getBoolean("wm_show_time", true),
                showParams = preferenceManager.getBoolean("wm_show_params", true),
                showAlgo = preferenceManager.getBoolean("wm_show_algo", true),
                showText = preferenceManager.getBoolean("wm_show_text", false),
                customText = preferenceManager.getString("wm_custom_text", "wCam"),
                algoName = algoDisplayName
            )

            if (formats.contains("JPG") && bitmap8 != null) {
                val saveStart = System.currentTimeMillis()
                val uri = captureProcessor.saveJpegBitmap(bitmap8, 0, task.captureStartTime, listener.getImageQuality(), chars, result, task.location, wmConfig)
                Log.d("CaptureTimer", "[$wallTime] JPEG save finished in ${System.currentTimeMillis() - saveStart}ms")
                listener.onCaptureCompleted(uri)
                bitmap8.recycle()
            }
            
            if (formats.contains("HEIF") && bitmap16 != null) {
                val saveStart = System.currentTimeMillis()
                val uri = captureProcessor.saveHeifBitmap(bitmap16, 0, task.captureStartTime, listener.getImageQuality(), chars, result, task.location, wmConfig)
                Log.d("CaptureTimer", "[$wallTime] HEIF save finished in ${System.currentTimeMillis() - saveStart}ms")
                listener.onCaptureCompleted(uri)
                bitmap16.recycle()
            }
            
            Log.d("CaptureTimer", "[$wallTime] TOTAL process time: ${System.currentTimeMillis() - wallTime}ms")
        } catch (e: Exception) {
            FileLogger.e("CaptureManager", "Execute task failed", e)
        }
    }

    private fun mapAlgoKey(savedAlgo: String): String {
        return when {
            savedAlgo.startsWith("RGB通道") -> "RgbCh"
            savedAlgo.startsWith("灰度") -> "Mono"
            savedAlgo.startsWith("亮度") -> "LumaSum"
            savedAlgo.startsWith("原始拜尔") || savedAlgo.startsWith("无") -> "None"
            savedAlgo.startsWith("4合1") -> "Bin4"
            savedAlgo.startsWith("9合1") -> "Bin9"
            savedAlgo.startsWith("16合1") -> "Bin16"
            savedAlgo.startsWith("4倍亮度") -> "Bright4"
            else -> savedAlgo.split('：', ':')[0].trim()
        }
    }

    private fun finishWithError(msg: String) {
        isCaptureInProgress = false
        listener.onCaptureFailed(msg)
    }

    fun release() {
        pendingRawImages.values.forEach { it.close() }
        pendingRawImages.clear()
        pendingJpegImages.values.forEach { it.close() }
        pendingJpegImages.clear()
        pendingCaptureResults.clear()
        captureStartTimeMap.clear()
    }
}
