package com.example.wcam.camera

import android.graphics.Bitmap
import android.media.Image
import android.util.Log
import com.example.wcam.util.FileLogger
import java.nio.ByteBuffer

object DemosaicEngine {
    init {
        System.loadLibrary("wcam")
    }

    private external fun nativeProcess(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        outputBuffer: ByteBuffer, 
        algorithm: String,
        wbGainsArray: FloatArray,
        ccmArray: FloatArray,
        shadingMap: FloatArray?,
        smWidth: Int,
        smHeight: Int,
        bayerPattern: Int,
        blackLevel: Int,
        whiteLevel: Int,
        lscStrength: Float,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
        rotation: Int,
        highBitDepth: Boolean,
        useLinear: Boolean,
        useNRLab: Boolean,
        useFullDynamicRange: Boolean
    )

    private external fun nativeYuvToBitmap(
        yBuffer: ByteBuffer, yStride: Int,
        uBuffer: ByteBuffer, uStride: Int,
        vBuffer: ByteBuffer, vStride: Int,
        width: Int, height: Int, format: Int,
        outputBuffer: ByteBuffer
    )

    private external fun nativeEncodeJpeg(
        pixels: IntArray, width: Int, height: Int,
        quality: Int, subsampling: Int, denoise: Int
    ): ByteArray?

    /**
     * Encode an ARGB_8888 bitmap as baseline JPEG with explicit chroma subsampling.
     * subsampling: "444" (default), "422", "420".
     * denoise: 0..100 chroma noise reduction strength.
     */
    fun encodeJpeg(bitmap: Bitmap, quality: Int, subsampling: String, denoise: Int): ByteArray? {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val ss = when (subsampling) {
            "420" -> 2
            "422" -> 1
            else -> 0
        }
        return nativeEncodeJpeg(pixels, w, h, quality.coerceIn(1, 100), ss, denoise.coerceIn(0, 100))
    }

    fun processFromBuffer(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        algorithm: String,
        wbGains: FloatArray,
        ccm: FloatArray,
        shadingMap: FloatArray? = null,
        shadingMapSize: android.util.Size? = null,
        bayerPattern: Int,
        blackLevel: Int,
        whiteLevel: Int,
        lscStrength: Float = 0.0f,
        cropRect: android.graphics.Rect? = null,
        rotation: Int = 0,
        highBitDepth: Boolean = false,
        useLinear: Boolean = false,
        useNRLab: Boolean = false,
        useFullDynamicRange: Boolean = false
    ): Bitmap {
        val cRect = cropRect ?: android.graphics.Rect(0, 0, width, height)
        val left = (cRect.left.coerceIn(0, width - 2) / 2) * 2
        val top = (cRect.top.coerceIn(0, height - 2) / 2) * 2
        
        var step = 1
        when (algorithm) {
            "Bin4", "LumaSum", "Mono" -> step = 2
            "Bin9" -> step = 3
            "Bin16", "Bright4" -> step = 4
        }
        
        val rawCropW = (cRect.width().coerceAtMost(width - left) / (2 * step)) * (2 * step)
        val rawCropH = (cRect.height().coerceAtMost(height - top) / (2 * step)) * (2 * step)
        
        var outW = rawCropW / step
        var outH = rawCropH / step

        val resW = if (rotation % 180 == 0) outW else outH
        val resH = if (rotation % 180 == 0) outH else outW
        
        val config = if (highBitDepth) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888
        
        // Use Display P3 for high bit depth (HEIF), sRGB for standard (JPG)
        val colorSpace = if (highBitDepth) {
            android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.DISPLAY_P3)
        } else {
            android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
        }
        val bitmap = Bitmap.createBitmap(resW, resH, config, true, colorSpace)
        
        val pixelSize = if (highBitDepth) 8 else 4
        val outputBuffer = ByteBuffer.allocateDirect(resW * resH * pixelSize)
        outputBuffer.order(java.nio.ByteOrder.nativeOrder())
        
        try {
            nativeProcess(
                buffer, width, height, rowStride, pixelStride,
                outputBuffer, algorithm, wbGains, ccm, 
                shadingMap, shadingMapSize?.width ?: 0, shadingMapSize?.height ?: 0,
                bayerPattern, blackLevel, whiteLevel,
                lscStrength,
                left, top, rawCropW, rawCropH, rotation,
                highBitDepth, useLinear, useNRLab, useFullDynamicRange
            )
            outputBuffer.rewind()
            bitmap.copyPixelsFromBuffer(outputBuffer)
        } catch (e: Exception) {
            FileLogger.e("DemosaicEngine", "Native process failed", e)
            throw e
        }
        
        return bitmap
    }

    fun yuvToBitmap(image: Image): Bitmap {
        val width = image.width
        val height = image.height
        val format = image.format
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val outputBuffer = ByteBuffer.allocateDirect(width * height * 4)
        outputBuffer.order(java.nio.ByteOrder.nativeOrder())

        val planes = image.planes
        nativeYuvToBitmap(
            planes[0].buffer, planes[0].rowStride,
            planes[1].buffer, planes[1].rowStride,
            planes[2].buffer, planes[2].rowStride,
            width, height, format,
            outputBuffer
        )
        outputBuffer.rewind()
        bitmap.copyPixelsFromBuffer(outputBuffer)
        return bitmap
    }
}
