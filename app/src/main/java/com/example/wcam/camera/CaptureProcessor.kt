package com.example.wcam.camera

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.example.wcam.PreferenceManager
import com.example.wcam.util.FileLogger
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.content.ContentResolver
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.content.Context
import android.media.MediaScannerConnection
import androidx.heifwriter.HeifWriter

/**
 * Handles image processing, metadata writing, and saving to MediaStore.
 */
class CaptureProcessor(
    private val context: Context,
    private val rawMediaStore: RawMediaStore,
    private val config: com.example.wcam.util.ConfigManager,
    private val preferenceManager: com.example.wcam.PreferenceManager
) {
    private val contentResolver = context.contentResolver
    private var softwareName: String = "wCam"

    init {
        try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            val appLabel = context.applicationInfo.loadLabel(context.packageManager).toString()
            softwareName = "$appLabel ${pInfo.versionName}"
        } catch (e: Exception) {
            FileLogger.e("CaptureProcessor", "Failed to get version info", e)
        }
    }

    fun saveRawImage(image: Image, chars: CameraCharacteristics, result: TotalCaptureResult, exifOrientation: Int, location: android.location.Location?, wallTime: Long): Uri {
        return rawMediaStore.saveRawImage(image, chars, result, exifOrientation, location, wallTime)
    }

    /**
     * Save a hardware-direct JPEG bitmap with rotation, watermark, and crop already applied.
     * The bitmap is already in its final form; this method handles MediaStore insertion,
     * EXIF writing, and compression.
     */
    fun saveDirectJpeg(
        bitmap: Bitmap,
        rotationDegrees: Int,
        timestamp: Long,
        quality: Int,
        characteristics: CameraCharacteristics?,
        captureResult: TotalCaptureResult?,
        location: android.location.Location? = null,
        wmConfig: WatermarkProcessor.WatermarkConfig? = null,
        useNanoTime: Boolean = false
    ): Uri {
        val folderName = config.getString("default_storage_folder", "wCam")
        
        // Apply rotation (JPEG from ISP already has correct orientation in EXIF,
        // but we rotate the bitmap for consistent watermark placement)
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotatedBitmap = if (rotationDegrees != 0) {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } else {
            bitmap
        }
        
        // Apply watermark
        val finalBitmap = if (wmConfig != null && wmConfig.type != "None") {
            WatermarkProcessor().applyWatermark(rotatedBitmap, wmConfig, characteristics, captureResult, 0, config)
        } else {
            rotatedBitmap
        }

        val fileName = if (useNanoTime) createBurstDisplayName(timestamp, "jpg") else this.createPhotoDisplayName(timestamp, "jpg")
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + folderName + "/")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            } else {
                val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), folderName)
                if (!folder.exists()) folder.mkdirs()
                val file = File(folder, fileName)
                put(MediaStore.Images.Media.DATA, file.absolutePath)
            }
        }

        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Failed to create MediaStore entry")

        contentResolver.openOutputStream(uri)?.use { os ->
            writeJpeg(finalBitmap, quality, os)
        } ?: throw IOException("Failed to open output stream")

        try {
            contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                writeExifMetadata(exif, characteristics, captureResult, isWideGamut = false)
                
                exif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, finalBitmap.width.toString())
                exif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, finalBitmap.height.toString())
                exif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, finalBitmap.width.toString())
                exif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, finalBitmap.height.toString())
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                
                if (preferenceManager.getBoolean("save_location", true)) {
                    location?.let { exif.setGpsInfo(it) }
                }
                
                exif.saveAttributes()
            }
        } catch (e: Exception) {
            FileLogger.e("CaptureProcessor", "Failed to write EXIF", e)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val publishValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            contentResolver.update(uri, publishValues, null, null)
        } else {
            val path = values.getAsString(MediaStore.Images.Media.DATA)
            if (path != null) {
                MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf("image/jpeg"), null)
            }
        }
        
        if (finalBitmap != rotatedBitmap) finalBitmap.recycle()
        if (rotatedBitmap != bitmap) rotatedBitmap.recycle()
        return uri
    }

    fun saveJpegBitmap(
        bitmap: Bitmap, 
        rotationDegrees: Int, 
        timestamp: Long, 
        quality: Int,
        characteristics: CameraCharacteristics?,
        captureResult: TotalCaptureResult?,
        location: android.location.Location? = null,
        wmConfig: WatermarkProcessor.WatermarkConfig? = null,
        useNanoTime: Boolean = false
    ): Uri {
        val folderName = config.getString("default_storage_folder", "wCam")
        
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotatedBitmap = if (rotationDegrees != 0) {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } else {
            bitmap
        }
        
        val finalBitmap = if (wmConfig != null && wmConfig.type != "None") {
            WatermarkProcessor().applyWatermark(rotatedBitmap, wmConfig, characteristics, captureResult, 0, config)
        } else {
            rotatedBitmap
        }

        val fileName = this.createPhotoDisplayName(timestamp, "jpg")
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + folderName + "/")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            } else {
                val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), folderName)
                if (!folder.exists()) folder.mkdirs()
                val file = File(folder, fileName)
                put(MediaStore.Images.Media.DATA, file.absolutePath)
            }
        }

        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Failed to create MediaStore entry")

        contentResolver.openOutputStream(uri)?.use { os ->
            writeJpeg(finalBitmap, quality, os)
        } ?: throw IOException("Failed to open output stream")

        try {
            contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                writeExifMetadata(exif, characteristics, captureResult, isWideGamut = false)
                
                // 显式写入分辨率，防止扫描器识别延迟
                exif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, finalBitmap.width.toString())
                exif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, finalBitmap.height.toString())
                exif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, finalBitmap.width.toString())
                exif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, finalBitmap.height.toString())
                
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                
                if (preferenceManager.getBoolean("save_location", true)) {
                    location?.let { exif.setGpsInfo(it) }
                }
                
                exif.saveAttributes()
            }
        } catch (e: Exception) {
            FileLogger.e("CaptureProcessor", "Failed to write EXIF metadata", e)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val publishValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            contentResolver.update(uri, publishValues, null, null)
        } else {
            val path = values.getAsString(MediaStore.Images.Media.DATA)
            if (path != null) {
                MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf("image/jpeg"), null)
            }
        }
        
        if (finalBitmap != rotatedBitmap) finalBitmap.recycle()
        if (rotatedBitmap != bitmap) rotatedBitmap.recycle()
        return uri
    }

    fun saveHeifBitmap(
        bitmap: Bitmap,
        rotationDegrees: Int,
        timestamp: Long,
        quality: Int,
        characteristics: CameraCharacteristics?,
        captureResult: TotalCaptureResult?,
        location: android.location.Location? = null,
        wmConfig: WatermarkProcessor.WatermarkConfig? = null,
        useNanoTime: Boolean = false
    ): Uri {
        val folderName = config.getString("default_storage_folder", "wCam")
        
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotatedBitmap = if (rotationDegrees != 0) {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } else {
            bitmap
        }
        
        val finalBitmap = if (wmConfig != null && wmConfig.type != "None") {
            WatermarkProcessor().applyWatermark(rotatedBitmap, wmConfig, characteristics, captureResult, 0, config)
        } else {
            rotatedBitmap
        }

        val fileName = this.createPhotoDisplayName(timestamp, "heic")
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/heic")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + folderName + "/")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            } else {
                val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), folderName)
                if (!folder.exists()) folder.mkdirs()
                val file = File(folder, fileName)
                put(MediaStore.Images.Media.DATA, file.absolutePath)
            }
        }

        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Failed to create MediaStore entry")
        
        try {
            val exifBytes = extractExifBytes(finalBitmap.width, finalBitmap.height, characteristics, captureResult, location)
            
            contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                // Boost HEIF quality by 5% over the UI slider to counter HEVC's aggressive smoothing.
                val heifQuality = (quality + 5).coerceAtMost(100)

                val builder = HeifWriter.Builder(pfd.fileDescriptor, finalBitmap.width, finalBitmap.height, HeifWriter.INPUT_MODE_BITMAP)
                    .setQuality(heifQuality)
                    .setMaxImages(1)
                
                // If the bitmap is RGBA_F16, HeifWriter will attempt to use Main10/Main12 profile 
                // if the hardware encoder supports it.
                val writer = builder.build()
                writer.start()
                writer.addBitmap(finalBitmap)
                
                if (exifBytes != null) {
                    writer.addExifData(0, exifBytes, 0, exifBytes.size)
                    FileLogger.d("CaptureProcessor", "EXIF data added to HEIF")
                }

                writer.stop(5000)
                
                try {
                    val closeMethod = writer.javaClass.getMethod("close")
                    closeMethod.invoke(writer)
                } catch (e: Exception) {
                    // Ignore close restriction
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val publishValues = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                contentResolver.update(uri, publishValues, null, null)
            } else {
                val path = values.getAsString(MediaStore.Images.Media.DATA)
                if (path != null) {
                    MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf("image/heic"), null)
                }
            }
        } catch (e: Exception) {
            FileLogger.e("CaptureProcessor", "Failed to save HEIF image", e)
            contentResolver.delete(uri, null, null)
            throw e
        }
        
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val path = values.getAsString(MediaStore.Images.Media.DATA)
            if (path != null) {
                MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf("image/heic"), null)
            }
        }
        
        if (finalBitmap != rotatedBitmap) finalBitmap.recycle()
        if (rotatedBitmap != bitmap) rotatedBitmap.recycle()
        return uri
    }

    private fun writeJpeg(bitmap: Bitmap, quality: Int, os: java.io.OutputStream) {
        val subsampling = preferenceManager.getString(PreferenceManager.KEY_CHROMA_SUBSAMPLING, "444")
        val denoise = preferenceManager.getInt(PreferenceManager.KEY_CHROMA_DENOISE, 10)
        val bytes = try {
            DemosaicEngine.encodeJpeg(bitmap, quality, subsampling, denoise)
        } catch (e: Exception) {
            FileLogger.e("CaptureProcessor", "Native JPEG encode failed", e)
            null
        }
        if (bytes != null && bytes.isNotEmpty()) {
            os.write(bytes)
            os.flush()
        } else {
            // Fallback to platform encoder if native encoding failed.
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, os)
            os.flush()
        }
    }

    private fun extractExifBytes(width: Int, height: Int, characteristics: CameraCharacteristics?, result: TotalCaptureResult?, location: android.location.Location?): ByteArray? {
        if (characteristics == null || result == null) return null
        
        val tempFile = File(context.cacheDir, "temp_exif_${System.currentTimeMillis()}.jpg")
        try {
            val dummy = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            FileOutputStream(tempFile).use { dummy.compress(Bitmap.CompressFormat.JPEG, 10, it) }
            dummy.recycle()
            
            val exif = ExifInterface(tempFile.absolutePath)
            writeExifMetadata(exif, characteristics, result, isWideGamut = true)
            
            // Set actual dimensions to fix "1x1px" identification issue in gallery
            exif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, width.toString())
            exif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, height.toString())
            exif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, width.toString())
            exif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, height.toString())

            if (preferenceManager.getBoolean("save_location", true)) {
                location?.let { exif.setGpsInfo(it) }
            }
            exif.saveAttributes()
            
            val bytes = tempFile.readBytes()
            var i = 0
            while (i < bytes.size - 3) {
                if ((bytes[i].toInt() and 0xFF) == 0xFF && (bytes[i+1].toInt() and 0xFF) == 0xE1) {
                    val length = ((bytes[i+2].toInt() and 0xFF) shl 8) or (bytes[i+3].toInt() and 0xFF)
                    val exifPayload = ByteArray(length - 2)
                    System.arraycopy(bytes, i + 4, exifPayload, 0, length - 2)
                    return exifPayload
                }
                i++
            }
        } catch (e: Exception) {
            FileLogger.e("CaptureProcessor", "Failed to extract EXIF bytes", e)
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
        return null
    }

    private fun writeExifMetadata(exif: ExifInterface, characteristics: CameraCharacteristics?, result: TotalCaptureResult?, isWideGamut: Boolean) {
        if (result == null || characteristics == null) return

        exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, softwareName)
        
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
        val exposureTime = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val aperture = result.get(CaptureResult.LENS_APERTURE) ?: characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
        val focalLength = result.get(CaptureResult.LENS_FOCAL_LENGTH) ?: characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val evIndex = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)
        val evStep = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()
        val flashState = result.get(CaptureResult.FLASH_STATE)

        iso?.let {
            val isoStr = it.toString()
            exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, isoStr)
            @Suppress("DEPRECATION")
            exif.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, isoStr)
        }
        
        exposureTime?.let {
            if (it > 0) {
                val exposureInSeconds = it / 1_000_000_000.0
                exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.6f", exposureInSeconds))
                
                // APEX ShutterSpeedValue: Tv = -log2(t)
                val tv = -(Math.log(exposureInSeconds) / Math.log(2.0))
                exif.setAttribute(ExifInterface.TAG_SHUTTER_SPEED_VALUE, String.format(Locale.US, "%.4f", tv))
            }
        }
        
        aperture?.let { 
            exif.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString())
            // APEX ApertureValue: Av = 2 * log2(FNumber)
            val av = 2.0 * (Math.log(it.toDouble()) / Math.log(2.0))
            exif.setAttribute(ExifInterface.TAG_APERTURE_VALUE, String.format(Locale.US, "%.4f", av))
        }
        focalLength?.let { exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, it.toString()) }
        
        // 35mm Equivalent Focal Length
        val sensorSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (sensorSize != null && focalLength != null) {
            val diagonal = Math.sqrt((sensorSize.width * sensorSize.width + sensorSize.height * sensorSize.height).toDouble())
            if (diagonal > 0) {
                val focal35mm = (focalLength * (43.27 / diagonal) + 0.5).toInt()
                exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, focal35mm.toString())
            }
        }

        if (evIndex != null && evStep != null) {
            val ev = evIndex * evStep
            exif.setAttribute(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, String.format(Locale.US, "%.1f", ev))
        }

        val flashFired = if (flashState != null) {
            flashState == CaptureResult.FLASH_STATE_FIRED || flashState == CaptureResult.FLASH_STATE_PARTIAL
        } else {
            false
        }
        exif.setAttribute(ExifInterface.TAG_FLASH, if (flashFired) "1" else "0")

        // Metadata Richness Improvements
        
        // White Balance (0 = Auto, 1 = Manual)
        val awbMode = result.get(CaptureResult.CONTROL_AWB_MODE)
        exif.setAttribute(ExifInterface.TAG_WHITE_BALANCE, 
            if (awbMode == CaptureResult.CONTROL_AWB_MODE_OFF) "1" else "0")

        // Exposure Mode & Program
        val aeMode = result.get(CaptureResult.CONTROL_AE_MODE)
        val isManual = aeMode == CaptureResult.CONTROL_AE_MODE_OFF
        exif.setAttribute(ExifInterface.TAG_EXPOSURE_MODE, if (isManual) "1" else "0")
        exif.setAttribute(ExifInterface.TAG_EXPOSURE_PROGRAM, if (isManual) "1" else "2")

        // Sensing Method
        exif.setAttribute(ExifInterface.TAG_SENSING_METHOD, "2") // One-chip color area sensor

        // Metering Mode (2 = Center-weighted average as default)
        exif.setAttribute(ExifInterface.TAG_METERING_MODE, "2")
        
        // Color Space (1 = sRGB, 65535 = Uncalibrated/Wide Gamut)
        exif.setAttribute(ExifInterface.TAG_COLOR_SPACE, if (isWideGamut) "65535" else "1")

        val sdf = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
        val now = Date()
        val dateStr = sdf.format(now)
        exif.setAttribute(ExifInterface.TAG_DATETIME, dateStr)
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dateStr)
        exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, dateStr)

        // SubSecTime for high precision
        val subSec = String.format(Locale.US, "%03d", System.currentTimeMillis() % 1000)
        exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME, subSec)
        exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, subSec)
        exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED, subSec)
    }

    private var burstSeq = 0L

    private fun createBurstDisplayName(timestampMillis: Long, extension: String): String {
        val formatter = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
        val seq = (++burstSeq).toString().padStart(4, '0')
        return "${formatter.format(Date())}_$seq.$extension"
    }

    private fun createPhotoDisplayName(timestampMillis: Long, extension: String): String {
        val formatter = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
        return "${formatter.format(Date(timestampMillis))}.$extension"
    }
}
