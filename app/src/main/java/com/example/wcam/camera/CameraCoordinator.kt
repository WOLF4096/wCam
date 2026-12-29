package com.example.wcam.camera

import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.location.Location
import android.media.Image
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.TextView
import com.example.wcam.PreferenceManager
import com.example.wcam.ui.ManualParamController
import com.example.wcam.viewmodel.CameraViewModel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Coordinates the interactions between different camera components.
 * This class takes over the complex logic from MainActivity.
 */
class CameraCoordinator(
    private val context: Context,
    private val viewModel: CameraViewModel,
    private val preferenceManager: PreferenceManager,
    private val captureProcessor: CaptureProcessor,
    private val config: com.example.wcam.util.ConfigManager,
    private val listener: CoordinatorListener
) : CameraManager.CameraListener, CaptureSessionManager.SessionListener, CaptureManager.CaptureListener, AutoCaptureManager.Listener {

    interface CoordinatorListener {
        fun onCameraOpened(characteristics: CameraCharacteristics)
        fun onSessionConfigured()
        fun onPreviewReady(size: Size)
        fun onCaptureStarted(shutterNanos: Long)
        fun onCaptureCompleted(uri: Uri?)
        fun onCaptureFailed(message: String)
        fun onReadyToResumePreview()
        fun onError(message: String)
        fun getPreviewTexture(): TextureView
        fun getPreviewSurfaceTexture(): android.graphics.SurfaceTexture?
        fun getCountdownTextView(): TextView?
        
        // Auto Capture UI callbacks
        fun onAutoCaptureStarted(mode: String)
        fun onAutoCaptureIntervalUpdate(elapsedMs: Long, totalMs: Long, nextCaptureInMs: Long, intervalMs: Long)
        fun onAutoCaptureContinuousUpdate(current: Int, total: Int)
        fun onAutoCaptureStopped()

        // State getters that remain in Activity for now (UI related or calculated)
        fun getDeviceRotationDegrees(): Int
        fun getSensorOrientation(): Int
        fun getLensFacing(): Int?
        fun getCurrentCropRect(): Rect?
        fun getImageQuality(): Int
        fun getCameraCapabilities(): CameraCapabilities
        fun getLocation(): Location?
        fun getPreviewAutoValues(): ManualParamController.PreviewAutoValues
    }

    private var cameraManager: CameraManager = CameraManager(context, this)
    private var sessionManager: CaptureSessionManager = CaptureSessionManager(this)
    private var captureManager: CaptureManager? = null
    
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var captureExecutor: ExecutorService? = null

    private var activeCharacteristics: CameraCharacteristics? = null
    private var currentLogicalId = ""
    private var currentPhysicalId: String? = null
    private var coordinatorCaptureLock = false
    private var currentZoomRatio = 1.0f
    private val sessionLock = Any()
    private var sessionCreateInFlight = false

    private var countdownManager: CountdownManager? = null
    private var autoCaptureManager: AutoCaptureManager? = null

    fun start() {
        startBackgroundThread()
    }

    fun stop() {
        countdownManager?.cancel()
        autoCaptureManager?.stop()
        autoCaptureManager = null
        closeCamera()
        stopBackgroundThread()
    }

    fun openCamera(logicalId: String, physicalId: String? = null) {
        currentLogicalId = logicalId
        currentPhysicalId = physicalId
        
        Log.d("PerfLog", "openCamera called for logical=$logicalId, physical=$physicalId")
        val handler = backgroundHandler ?: return
        try {
            cameraManager.openCamera(logicalId, handler)
        } catch (e: Exception) {
            Log.e("CameraCoordinator", "Failed to open camera $logicalId", e)
        }
    }

    fun closeCamera() {
        synchronized(sessionLock) {
            try {
                captureSession?.close()
            } catch (e: Exception) {
                Log.w("CameraCoordinator", "close captureSession failed", e)
            }
            captureSession = null
            sessionCreateInFlight = false
            cameraManager.closeCamera()
            cameraDevice = null
        }
    }

    private fun startBackgroundThread() {
        if (backgroundThread == null) {
            backgroundThread = HandlerThread("CameraCoordinatorBackground").also { it.start() }
            val handler = Handler(backgroundThread!!.looper)
            backgroundHandler = handler
            
            val executor = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())
            captureExecutor = executor
            
            captureManager = CaptureManager(
                cameraManager,
                captureProcessor,
                preferenceManager,
                executor,
                handler,
                this
            ).apply { setConfig(config) }

            autoCaptureManager = AutoCaptureManager(handler) {
                executeCaptureAction()
            }
            autoCaptureManager?.setListener(this)
        }
    }

    private fun stopBackgroundThread() {
        captureManager?.release()
        captureManager = null
        
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join()
            backgroundThread = null
            backgroundHandler = null
            captureExecutor?.shutdown()
            captureExecutor = null
        } catch (e: InterruptedException) {
            Log.e("CameraCoordinator", "Interrupted while stopping background thread", e)
        }
    }

    // CameraManager.CameraListener implementation
    override fun onCameraOpened(camera: CameraDevice) {
        val startTime = System.currentTimeMillis()
        Log.d("PerfLog", "onCameraOpened received")
        cameraDevice = camera
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        
        // Use currentPhysicalId if available for characteristics and readers
        val charId = currentPhysicalId ?: currentLogicalId
        val characteristics = manager.getCameraCharacteristics(charId)
        activeCharacteristics = characteristics
        
        val handler = backgroundHandler ?: return
        // Re-configure readers to match the current lens's capabilities
        val isDirectMode = preferenceManager.getString(PreferenceManager.KEY_JPEG_SOURCE, "Demosaic") == "Direct"
        val isBurst = preferenceManager.getBoolean(PreferenceManager.KEY_BURST_ENABLED, false)
        cameraManager.configureImageReaders(characteristics, handler, isDirectMode, isBurst)
        
        listener.onCameraOpened(characteristics)
        createPreviewSession()
        Log.d("PerfLog", "onCameraOpened handling finished, took ${System.currentTimeMillis() - startTime}ms")
    }

    override fun onCameraDisconnected() {
        cameraDevice = null
    }

    override fun onCameraError(error: Int) {
        cameraDevice = null
        listener.onError("Camera error: $error")
    }

    override fun onRawImageAvailable(image: Image) {
        captureManager?.onRawImageAvailable(image)
    }

    override fun onJpegImageAvailable(image: Image) {
        captureManager?.onJpegImageAvailable(image)
    }

    // CaptureSessionManager.SessionListener implementation
    override fun onSessionConfigured(session: CameraCaptureSession) {
        synchronized(sessionLock) {
            sessionCreateInFlight = false
            captureSession = session
            listener.onSessionConfigured()
        }
    }

    override fun onSessionConfigureFailed() {
        synchronized(sessionLock) {
            sessionCreateInFlight = false
        }
        listener.onError("Session configuration failed")
    }

    fun createPreviewSession() {
      synchronized(sessionLock) {
        val startTime = System.currentTimeMillis()
        Log.d("PerfLog", "createPreviewSession started")
        val cam = cameraDevice ?: return
        val raw = cameraManager.rawImageReader  // nullable: null in Direct JPG mode
        val handler = backgroundHandler ?: return
        val characteristics = activeCharacteristics ?: return
        val texture = listener.getPreviewSurfaceTexture() ?: return

        // Coalesce duplicate requests (onCameraOpened / onResume / onSurfaceTextureAvailable):
        // two concurrent createCaptureSession calls on the same preview Surface fail with
        // "SurfaceTexture connect: already connected" and leave the preview black.
        if (sessionCreateInFlight) {
            Log.d("PerfLog", "createPreviewSession ignored: session creation already in flight")
            return
        }
        sessionCreateInFlight = true

        try {
            captureSession?.close()
            
            // Try to get size and FPS from JSON config
            val targetId = currentPhysicalId ?: currentLogicalId
            val camConfig = config.getCameraConfig(targetId)
            var previewSize: Size? = null
            var targetFps: Int? = null

            camConfig?.previewSize?.let { sizeStr ->
                try {
                    val parts = sizeStr.split("@")
                    val res = parts[0].split("x")
                    previewSize = Size(res[0].toInt(), res[1].toInt())
                    if (parts.size > 1) targetFps = parts[1].toInt()
                } catch (e: Exception) {
                    Log.e("CameraCoordinator", "Invalid preview_size format in JSON: $sizeStr")
                }
            }

            // Fallback to automatic finding if not in config
            if (previewSize == null) {
                val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val maxWidth = config.getInt("preview_max_width", 2500)
                val preferredRatio = config.getFloat("preferred_aspect_ratio", 1.333f)

                previewSize = if (viewModel.isPhotoMode.value) {
                    map?.getOutputSizes(SurfaceTexture::class.java)
                        ?.filter { Math.abs(it.width.toFloat() / it.height - preferredRatio) < 0.1 }
                        ?.sortedByDescending { it.width * it.height }
                        ?.find { it.width <= maxWidth } ?: Size(1440, 1080)
                } else {
                    // Capping preview size by the maximum physical capability of the sensor.
                    // This prevents "Failed to allocate" errors on small sensors like Macro (2MP).
                    val maxSupported = map?.getOutputSizes(SurfaceTexture::class.java)
                        ?.maxByOrNull { it.width * it.height } ?: Size(1920, 1440)
                    
                    if (maxSupported.width < 1920 || maxSupported.height < 1440) {
                        maxSupported
                    } else {
                        Size(1920, 1440)
                    }
                }
            }

            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            listener.onPreviewReady(previewSize)

            previewSurface = Surface(texture)
            val surf = previewSurface ?: return

            previewRequestBuilder = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surf)
                
                // 强制：在创建预览请求时立即应用手动参数，解决切换镜头后参数丢失的问题
                PhotoParamMapper.applyPhotoParamsToRequest(
                    builder = this,
                    state = viewModel.photoParamState.value,
                    capabilities = getCameraCapabilities(),
                    fallbackAutoIso = listener.getPreviewAutoValues().iso,
                    fallbackAutoShutterNanos = listener.getPreviewAutoValues().shutterNanos,
                    isStream = true
                )
                
                viewModel.currentFlashMode.value.applyToRequest(this, false)

                // Apply current digital zoom
                applyZoomToRequest(this, currentZoomRatio)
                
                // Apply target FPS if specified in JSON
                targetFps?.let { fps ->
                    val ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    val bestRange = ranges?.find { it.upper == fps && it.lower == fps }
                        ?: ranges?.find { it.upper == fps }
                    bestRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                }
            }

            // Do not attach physicalCameraId to OutputConfiguration.
            // On vivo/MTK (e.g. V2509A) requesting physical streams on the logical camera
            // crashes camerahalserver in MTK featurepipe streaming (SIGSEGV in TPINode),
            // leaving the preview permanently black. Logical camera open handles lens switching.
            val effectivePhysicalId: String? = null

            val isDirectMode = preferenceManager.getString(PreferenceManager.KEY_JPEG_SOURCE, "Demosaic") == "Direct"
            val jpegSurf = cameraManager.jpegImageReader?.surface
            val surfaces = mutableListOf<Surface>(surf)
            // Only add RAW surface in normal mode; Direct mode skips RAW entirely
            if (!isDirectMode) {
                raw?.surface?.let { surfaces.add(it) }
            }
            jpegSurf?.let { surfaces.add(it) }

            sessionManager.createSession(
                cam,
                surfaces,
                effectivePhysicalId,
                previewRequestBuilder!!.build(),
                handler,
                // Only pass RAW surface as special OutputConfig in normal mode
                if (!isDirectMode) raw?.surface else null
            )
            Log.d("PerfLog", "createPreviewSession call finished, took ${System.currentTimeMillis() - startTime}ms")
        } catch (e: Exception) {
            sessionCreateInFlight = false
            Log.e("CameraCoordinator", "Failed to create preview session", e)
            listener.onError("Preview error: ${e.message}")
        }
      }
    }

    fun pausePreview() {
        try {
            captureSession?.stopRepeating()
        } catch (e: Exception) {
            Log.e("CameraCoordinator", "Failed to pause preview", e)
        }
    }

    fun resumePreview(callback: CameraCaptureSession.CaptureCallback) {
      synchronized(sessionLock) {
        val session = captureSession ?: return
        val request = previewRequestBuilder ?: return
        val handler = backgroundHandler ?: return
        
        try {
            Log.d("PerfLog", "resumePreview (setRepeatingRequest) start")
            session.setRepeatingRequest(request.build(), callback, handler)
        } catch (e: Exception) {
            Log.e("CameraCoordinator", "Failed to resume preview", e)
        }
      }
    }

    fun setZoom(ratio: Float) {
        currentZoomRatio = ratio
        val builder = previewRequestBuilder ?: return
        
        try {
            applyZoomToRequest(builder, ratio)
        } catch (e: Exception) {
            Log.e("CameraCoordinator", "zoom=${ratio}异常", e)
        }
    }

    private fun applyZoomToRequest(builder: CaptureRequest.Builder, ratio: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
        } else {
            activeCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { rect ->
                val cropW = (rect.width() / ratio).toInt()
                val cropH = (rect.height() / ratio).toInt()
                val left = (rect.width() - cropW) / 2
                val top = (rect.height() - cropH) / 2
                builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
            }
        }
    }

    fun capturePhoto() {
        if (isCaptureInProgress() || coordinatorCaptureLock) return
        coordinatorCaptureLock = true

        val countdownX10 = preferenceManager.getInt("countdown_val_x10", 0)

        val onTrigger = {
            val autoMode = preferenceManager.getString("auto_capture_mode", "None")
            if (autoCaptureManager != null && autoMode != "None") {
                if (autoMode == "Interval") {
                    val interval = preferenceManager.getString("auto_interval_sec", "5").toIntOrNull() ?: 5
                    val duration = preferenceManager.getString("auto_interval_duration", "60").toIntOrNull() ?: 60
                    autoCaptureManager?.startInterval(interval, duration)
                } else if (autoMode == "Continuous") {
                    val count = preferenceManager.getString("auto_continuous_count", "10").toIntOrNull() ?: 10
                    autoCaptureManager?.startContinuous(count)
                }
            } else {
                executeCaptureAction()
            }
        }

        listener.getCountdownTextView()?.let { tv ->
            if (countdownManager == null) {
                countdownManager = CountdownManager(Handler(android.os.Looper.getMainLooper()), tv) {
                    onTrigger()
                }
            } else {
                // Update callback in case it captured previous context
                countdownManager = CountdownManager(Handler(android.os.Looper.getMainLooper()), tv) {
                    onTrigger()
                }
            }
            countdownManager?.start(countdownX10)
        } ?: run {
            onTrigger()
        }
    }

    fun stopAutoCapture() {
        autoCaptureManager?.stop()
    }

    private fun executeCaptureAction() {
        val cam = cameraDevice ?: run { coordinatorCaptureLock = false; return }
        val session = captureSession ?: run { coordinatorCaptureLock = false; return }
        val surf = previewSurface ?: run { coordinatorCaptureLock = false; return }
        val handler = backgroundHandler ?: run { coordinatorCaptureLock = false; return }
        val isBurst = preferenceManager.getBoolean(PreferenceManager.KEY_BURST_ENABLED, false)

        if (viewModel.currentFlashMode.value == FlashMode.SINGLE) {
            previewRequestBuilder?.let { b -> b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                try { session.setRepeatingRequest(b.build(), null, handler) } catch (e: Exception) {} }
            handler.postDelayed({
                if (isBurst) captureManager?.startContinuousBurst(cam, session, surf)
                else captureManager?.capturePhoto(cam, session, surf)
            }, 10)
        } else {
            if (isBurst) captureManager?.startContinuousBurst(cam, session, surf)
            else captureManager?.capturePhoto(cam, session, surf)
        }
    }

    /** Start burst immediately (bypasses countdown, for hold-to-burst) */
    fun startBurst() {
        if (isCaptureInProgress() || coordinatorCaptureLock) return
        coordinatorCaptureLock = true
        executeCaptureAction()
    }

    /** Stop burst (called on shutter release) */
    fun stopBurst() {
        captureManager?.stopContinuousBurst(captureSession, previewRequestBuilder, backgroundHandler)
        coordinatorCaptureLock = false
    }

    fun triggerFocus(x: Float, y: Float, textureView: TextureView, callback: CameraCaptureSession.CaptureCallback) {
        val chars = activeCharacteristics ?: return
        val builder = previewRequestBuilder ?: return
        val handler = backgroundHandler ?: return
        
        sessionManager.triggerFocusAndMetering(x, y, textureView, chars, builder, handler, callback)
    }

    fun toggleAeAfLock(locked: Boolean) {
        val builder = previewRequestBuilder ?: return
        sessionManager.toggleAeAfLock(locked, builder)
    }

    // CaptureManager.CaptureListener implementation
    override fun onCaptureStarted(shutterNanos: Long) {
        listener.onCaptureStarted(shutterNanos)
    }

    override fun onHardwareExposureStarted(exposureMs: Long) {
        if (viewModel.currentFlashMode.value == FlashMode.SINGLE) {
            // The exposure has JUST started on the sensor.
            // We need to keep the LED on for exactly the exposure duration.
            // We add a tiny 5ms margin to ensure the flash covers the entire rolling shutter period if applicable.
            backgroundHandler?.postDelayed({
                stopFlashPulse()
            }, exposureMs + 5)
        }
    }

    override fun onCaptureCompleted(uri: Uri?) {
        coordinatorCaptureLock = false
        listener.onCaptureCompleted(uri)
        autoCaptureManager?.onFrameProcessed()
    }

    override fun onCaptureFailed(message: String) {
        coordinatorCaptureLock = false
        if (viewModel.currentFlashMode.value == FlashMode.SINGLE) {
            stopFlashPulse()
        }
        listener.onCaptureFailed(message)
    }

    private fun stopFlashPulse() {
        val session = captureSession ?: return
        val handler = backgroundHandler ?: return
        previewRequestBuilder?.let { builder ->
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            try {
                session.setRepeatingRequest(builder.build(), null, handler)
            } catch (e: Exception) {
                Log.e("CameraCoordinator", "Failed to stop flash pulse", e)
            }
        }
    }

    override fun onReadyToResumePreview() {
        coordinatorCaptureLock = false
        listener.onReadyToResumePreview()
    }

    // AutoCaptureManager.Listener implementation
    override fun onIntervalUpdate(elapsedMs: Long, totalMs: Long, nextCaptureInMs: Long, intervalMs: Long) {
        listener.onAutoCaptureIntervalUpdate(elapsedMs, totalMs, nextCaptureInMs, intervalMs)
    }

    override fun onContinuousUpdate(current: Int, total: Int) {
        listener.onAutoCaptureContinuousUpdate(current, total)
    }

    override fun onStarted(mode: String) {
        listener.onAutoCaptureStarted(mode)
    }

    override fun onStopped() {
        coordinatorCaptureLock = false
        listener.onAutoCaptureStopped()
    }

    // State getters for Coordinator
    override fun getActiveCameraCharacteristics(): CameraCharacteristics? = activeCharacteristics
    override fun getPhotoParamState(): PhotoParamState = viewModel.photoParamState.value
    override fun getPreviewAutoValues(): ManualParamController.PreviewAutoValues = listener.getPreviewAutoValues()
    override fun getFlashMode(): FlashMode = viewModel.currentFlashMode.value
    override fun getZoomRatio(): Float = viewModel.zoomRatio.value
    override fun getDeviceRotationDegrees(): Int = listener.getDeviceRotationDegrees()
    override fun getSensorOrientation(): Int = listener.getSensorOrientation()
    override fun getLensFacing(): Int? = listener.getLensFacing()
    override fun getCurrentCropRect(): Rect? = listener.getCurrentCropRect()
    override fun getImageQuality(): Int = listener.getImageQuality()
    override fun getCameraCapabilities(): CameraCapabilities = listener.getCameraCapabilities()
    override fun getLocation(): Location? = listener.getLocation()
    
    fun getActiveCharacteristics(): CameraCharacteristics? = activeCharacteristics
    fun getBackgroundHandler(): Handler? = backgroundHandler
    fun getPreviewRequestBuilder(): CaptureRequest.Builder? = previewRequestBuilder
    fun isCaptureInProgress(): Boolean = captureManager?.isCaptureInProgress ?: false
    fun isAutoCaptureRunning(): Boolean = autoCaptureManager?.isRunning() ?: false
}
