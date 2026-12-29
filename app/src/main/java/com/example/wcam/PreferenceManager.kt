package com.example.wcam

import android.content.Context
import android.content.SharedPreferences

class PreferenceManager(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("wcam_prefs", Context.MODE_PRIVATE)

    init {
        migratePngToHeif()
    }

    private fun migratePngToHeif() {
        val formats = getString(KEY_OUTPUT_FORMAT, "JPG")
        if (formats.contains("PNG")) {
            val newFormats = formats.replace("PNG", "HEIF")
            saveString(KEY_OUTPUT_FORMAT, newFormats)
        }
    }

    companion object {
        const val KEY_LENS_ID = "lens_id"
        const val KEY_PHYSICAL_LENS_ID = "physical_lens_id"
        const val KEY_OUTPUT_FORMAT = "output_format"
        const val KEY_GRID_VISIBLE = "grid_visible"
        const val KEY_HISTOGRAM_VISIBLE = "histogram_visible"
        const val KEY_IMAGE_QUALITY = "image_quality"
        const val KEY_CHROMA_SUBSAMPLING = "chroma_subsampling" // "444"(default), "422", "420"
        const val KEY_CHROMA_DENOISE = "chroma_denoise" // 0..100, default 10
        const val KEY_DEMOSAIC_ALGO = "demosaic_algo"
        const val KEY_IS_PHOTO_MODE = "is_photo_mode"
        const val KEY_PHOTO_RATIO = "photo_ratio"
        const val KEY_PHOTO_RATIO_STR = "photo_ratio_str"
        const val KEY_VIDEO_RATIO = "video_ratio"
        const val KEY_VIDEO_RESOLUTION = "video_resolution"
        const val KEY_VIDEO_FPS = "video_fps"
        const val KEY_VIDEO_BITRATE = "video_bitrate"
        const val KEY_AE_AF_LOCKED = "ae_af_locked"
        const val KEY_ZOOM_SCALE = "zoom_scale"
        const val KEY_AUTO_BLACK_SCREEN = "auto_black_screen"
        const val KEY_ENCODING_MODE = "settings_encoding_mode" // "Linear" or "Gamma"
        const val KEY_DYNAMIC_RANGE = "settings_dynamic_range" // "Limited" or "Full"
        const val KEY_OIS_ENABLED = "settings_ois_enabled"
        const val KEY_JPEG_SOURCE = "settings_jpeg_source" // "Demosaic" or "Direct"
        const val KEY_BURST_FORMAT = "burst_format" // "JPG" or "RAW"
        const val KEY_BURST_ENABLED = "burst_enabled"
        const val KEY_CURRENT_MODE = "current_mode_index"

        // Manual Param Keys
        const val KEY_PARAM_EV_AUTO = "param_ev_auto"
        const val KEY_PARAM_EV_VAL = "param_ev_val"
        const val KEY_PARAM_WB_AUTO = "param_wb_auto"
        const val KEY_PARAM_WB_VAL = "param_wb_val"
        const val KEY_PARAM_ISO_AUTO = "param_iso_auto"
        const val KEY_PARAM_ISO_VAL = "param_iso_val"
        const val KEY_PARAM_S_AUTO = "param_s_auto"
        const val KEY_PARAM_S_VAL = "param_s_val"
        const val KEY_PARAM_AF_AUTO = "param_af_auto"
        const val KEY_PARAM_AF_VAL = "param_af_val"
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    fun saveString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    fun getString(key: String, defaultValue: String): String {
        return prefs.getString(key, defaultValue) ?: defaultValue
    }

    fun saveBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    fun getBoolean(key: String, defaultValue: Boolean): Boolean {
        return prefs.getBoolean(key, defaultValue)
    }

    fun saveInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }

    fun getInt(key: String, defaultValue: Int): Int {
        return prefs.getInt(key, defaultValue)
    }

    fun saveFloat(key: String, value: Float) {
        prefs.edit().putFloat(key, value).apply()
    }

    fun getFloat(key: String, defaultValue: Float): Float {
        return prefs.getFloat(key, defaultValue)
    }
}
