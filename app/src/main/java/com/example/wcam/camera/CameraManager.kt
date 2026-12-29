package com.example.wcam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager as AndroidCameraManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.util.Log
import com.example.wcam.util.FileLogger

/**
 * Manages the CameraDevice lifecycle and ImageReaders.
 */
class CameraManager(
    private val context: Context,
    private val listener: CameraListener
) {

    interface CameraListener {
        fun onCameraOpened(camera: CameraDevice)
        fun onCameraDisconnected()
        fun onCameraError(error: Int)
        fun onRawImageAvailable(image: Image)
        fun onJpegImageAvailable(image: Image)
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as AndroidCameraManager
    private var cameraDevice: CameraDevice? = null
    
    var rawImageReader: ImageReader? = null
        private set

    var jpegImageReader: ImageReader? = null
        private set

    @SuppressLint("MissingPermission")
    fun openCamera(logicalId: String, backgroundHandler: Handler) {
        try {
            Log.d("PerfLog", "manager.openCamera start for $logicalId")
            manager.openCamera(logicalId, stateCallback, backgroundHandler)
        } catch (e: Exception) {
            // Some devices (e.g. vivo) throw IllegalArgumentException when the camera
            // service is still tearing down a previous session. Never let that kill the app.
            FileLogger.e("CameraManager", "Failed to open camera $logicalId", e)
        }
    }

    fun closeCamera() {
        cameraDevice?.close()
        cameraDevice = null
        releaseReaders()
    }

    fun releaseReaders() {
        rawImageReader?.close()
        rawImageReader = null
        jpegImageReader?.close()
        jpegImageReader = null
    }

    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            Log.d("PerfLog", "CameraDevice.StateCallback.onOpened")
            cameraDevice = camera
            listener.onCameraOpened(camera)
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            cameraDevice = null
            listener.onCameraDisconnected()
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            cameraDevice = null
            listener.onCameraError(error)
        }
    }

    fun configureImageReaders(characteristics: CameraCharacteristics, backgroundHandler: Handler, isDirectJpegMode: Boolean = false, isBurstMode: Boolean = false): Boolean {
        val streamMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return false
        
        val largestRawSize = streamMap.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height.toLong() }
        val rawWidth = largestRawSize?.width ?: 4080
        val rawHeight = largestRawSize?.height ?: 3072
        val burstFormat = if (isBurstMode) "RAW" else "" // placeholder, caller overrides via skip mechanism

        // JPEG/YUV ImageReader (skip if RAW-only burst)
        val jpegSizes = streamMap.getOutputSizes(ImageFormat.JPEG)
        val largestJpegSize = jpegSizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }
        val jpegWidth = largestJpegSize?.width ?: rawWidth
        val jpegHeight = largestJpegSize?.height ?: rawHeight
        val jpegMax = if (isBurstMode) 30 else 8

        val targetFormat = if (isDirectJpegMode) {
            // Check if YCBCR_P010 (0x36) is supported
            val yuvSizes = streamMap.getOutputSizes(0x36)
            if (yuvSizes != null && yuvSizes.any { it.width == jpegWidth && it.height == jpegHeight }) {
                Log.d("CameraManager", "Direct mode: Using YCBCR_P010 (10-bit YUV)")
                0x36
            } else {
                Log.d("CameraManager", "Direct mode: YCBCR_P010 not found, falling back to YUV_420_888")
                ImageFormat.YUV_420_888
            }
        } else {
            ImageFormat.JPEG
        }

        if (jpegImageReader == null || jpegImageReader!!.width != jpegWidth || jpegImageReader!!.height != jpegHeight || jpegImageReader!!.imageFormat != targetFormat) {
            jpegImageReader?.close()
            jpegImageReader = ImageReader.newInstance(jpegWidth, jpegHeight, targetFormat, jpegMax)
        }
        jpegImageReader?.setOnImageAvailableListener({ reader ->
            try { reader.acquireNextImage()?.let { listener.onJpegImageAvailable(it) } }
            catch (e: IllegalStateException) { Log.w("CameraManager", "JPEG buffer full") }
        }, backgroundHandler)

        // RAW ImageReader
        if (!isDirectJpegMode) {
            val rawMax = if (isBurstMode) 60 else 30
            if (rawImageReader == null || rawImageReader!!.width != rawWidth || rawImageReader!!.height != rawHeight) {
                rawImageReader?.close()
                rawImageReader = ImageReader.newInstance(rawWidth, rawHeight, ImageFormat.RAW_SENSOR, rawMax)
            }
            rawImageReader?.setOnImageAvailableListener({ reader ->
                try { reader.acquireNextImage()?.let { listener.onRawImageAvailable(it) } }
                catch (e: IllegalStateException) { Log.w("CameraManager", "RAW buffer full") }
            }, backgroundHandler)
        } else {
            rawImageReader?.close(); rawImageReader = null
        }
        return true
    }
}
