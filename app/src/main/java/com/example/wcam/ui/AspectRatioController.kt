package com.example.wcam.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.example.wcam.PreferenceManager
import java.util.Locale

/**
 * Controller for photo and video aspect ratios and crop logic.
 */
class AspectRatioController(
    private val context: Context,
    private val preferenceManager: PreferenceManager,
    private val overlayController: OverlayController,
    private val listener: AspectRatioListener
) {

    interface AspectRatioListener {
        fun onRatioChanged(ratio: Float, label: String)
        fun onVideoParamsChanged()
        fun showRatioPanel(anchor: View, options: List<String>, currentLabel: String, showCustom: Boolean, onSelected: (String) -> Unit)
        fun showStyledPopup(anchor: View, options: List<String>, onSelected: (String) -> Unit)
    }

    private var cropRatio = 4f / 3f
    private var cropScale = 1.0f
    private var customRatioW = 4
    private var customRatioH = 3

    fun getZoomRatio(): Float = 1.0f / cropScale

    fun getCropScale(): Float = cropScale

    fun setRatio(ratio: Float) {
        cropRatio = ratio
    }

    fun setInitialCropScale(scale: Float) {
        cropScale = scale.coerceIn(0.001f, 1.0f)
    }

    fun setCropScale(scale: Float) {
        // We will constrain this later in updateCropUI based on sensor size
        cropScale = (cropScale * scale).coerceIn(0.001f, 1.0f)
    }

    fun updateCropUI(isPhotoMode: Boolean, activeChars: CameraCharacteristics?, selectedVideoSize: String, selectedVideoFps: Int): Rect? {
        val chars = activeChars ?: return null
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        
        val sensorW = sensorSize.width()
        val sensorH = sensorSize.height()
        val sensorRatio = sensorW.toFloat() / sensorH

        val maxW: Float
        val maxH: Float
        if (cropRatio > sensorRatio) {
            maxW = sensorW.toFloat()
            maxH = sensorW / cropRatio
        } else {
            maxH = sensorH.toFloat()
            maxW = sensorH * cropRatio
        }

        // Constraint: Minimum long side 64px in sensor pixels
        val minScale = 64f / Math.max(maxW, maxH)
        if (cropScale < minScale) cropScale = minScale

        val currentW = maxW * cropScale
        val currentH = maxH * cropScale

        val mp = (currentW * currentH) / 1_000_000.0
        var resText = if (isPhotoMode) {
            "${currentW.toInt()}x${currentH.toInt()}@${String.format(Locale.US, "%.1f", mp)}MP"
        } else {
            "$selectedVideoSize@${selectedVideoFps}fps"
        }

        if (isPhotoMode) {
            val format = preferenceManager.getString(PreferenceManager.KEY_OUTPUT_FORMAT, "JPG")
            val quality = preferenceManager.getInt(PreferenceManager.KEY_IMAGE_QUALITY, 95)
            val fullAlgo = preferenceManager.getString(PreferenceManager.KEY_DEMOSAIC_ALGO, "Fast")
            val algo = fullAlgo.split('：', ':')[0].trim()
            
            val formatInfo = when (format) {
                "JPG" -> {
                    val jpegSrc = preferenceManager.getString(PreferenceManager.KEY_JPEG_SOURCE, "Demosaic")
                    val directTag = if (jpegSrc == "Direct") "直出" else ""
                    "JPG $directTag ${quality}%".trim()
                }
                "JPG + RAW" -> "JPG $quality% + RAW"
                "RAW" -> "RAW"
                else -> format
            }
            
            resText += " | $formatInfo"
            if (format != "RAW") {
                resText += " | $algo"
            }
        }

        overlayController.updatePhysicalResText(resText)

        val sensorLeft = (sensorW - currentW) / 2
        val sensorTop = (sensorH - currentH) / 2
        
        val viewRelW = currentH / sensorH
        val viewRelH = currentW / sensorW
        val relLeft = (1.0f - viewRelW) / 2
        val relTop = (1.0f - viewRelH) / 2
        
        overlayController.updateCrop(relLeft, relTop, relLeft + viewRelW, relTop + viewRelH)
        
        return Rect(sensorLeft.toInt(), sensorTop.toInt(), (sensorLeft + currentW).toInt(), (sensorTop + currentH).toInt())
    }

    fun showPhotoRatioPopup(anchor: View) {
        val options = listOf("1:1", "4:3", "16:9", "20:9", "2:1", "3:1", "4:1")
        val currentLabel = preferenceManager.getString(PreferenceManager.KEY_PHOTO_RATIO_STR, "4:3")
        listener.showRatioPanel(anchor, options, currentLabel, true) { selected ->
            if (selected.contains(":")) {
                val parts = selected.split(":")
                val w = parts[0].toFloatOrNull() ?: 1f
                val h = parts[1].toFloatOrNull() ?: 1f
                updateRatio(w / h, selected)
            }
        }
    }

    private fun updateRatio(ratio: Float, label: String) {
        cropRatio = ratio
        listener.onRatioChanged(ratio, label)
    }

    private fun showCustomRatioDialog() {
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(50, 40, 50, 10)
        }
        val etW = android.widget.EditText(context).apply {
            hint = "宽"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setText(customRatioW.toString())
        }
        val etH = android.widget.EditText(context).apply {
            hint = "高"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setText(customRatioH.toString())
        }
        layout.addView(etW)
        layout.addView(etH)

        AlertDialog.Builder(context)
            .setTitle("自定义比例")
            .setView(layout)
            .setPositiveButton("确定") { _, _ ->
                val w = etW.text.toString().toIntOrNull() ?: 4
                val h = etH.text.toString().toIntOrNull() ?: 3
                if (w > 0 && h > 0) {
                    customRatioW = w
                    customRatioH = h
                    updateRatio(w.toFloat() / h, "$h:$w")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
