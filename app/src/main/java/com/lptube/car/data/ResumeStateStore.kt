package com.lptube.car.data

import android.content.Context
import org.json.JSONArray

enum class CarThemePalette(
    val key: String,
    val displayName: String,
    val accentColor: Int,
    val accentDarkColor: Int,
    val glowColor: Int
) {
    LP_SIGNATURE(
        key = "lp_signature",
        displayName = "Thương Hiệu LP",
        accentColor = 0xFF3B82F6.toInt(),
        accentDarkColor = 0xFF7C3AED.toInt(),
        glowColor = 0x553B82F6
    );

    companion object {
        fun fromKey(@Suppress("UNUSED_PARAMETER") key: String?): CarThemePalette = LP_SIGNATURE
    }
}

/**
 * Single Unified LP Brand Color Canvas (Mint Cyan #14D8C4 -> Electric Blue #3B82F6 -> Vivid Violet #D946EF).
 */
enum class CarWallpaperStyle(
    val key: String,
    val displayName: String,
    val bgStart: Int,
    val bgMid: Int,
    val bgEnd: Int,
    val orbPrimary: Int,
    val orbSecondary: Int,
    val orbAccent: Int
) {
    LP_BRAND_AURORA(
        key = "lp_brand_aurora",
        displayName = "Thương Hiệu LP",
        bgStart = 0xFFECFEFF.toInt(),
        bgMid = 0xFFF0F5FF.toInt(),
        bgEnd = 0xFFF8F0FF.toInt(),
        orbPrimary = 0xFF14D8C4.toInt(),
        orbSecondary = 0xFF3B82F6.toInt(),
        orbAccent = 0xFFD946EF.toInt()
    );

    companion object {
        fun fromKey(@Suppress("UNUSED_PARAMETER") key: String?): CarWallpaperStyle = LP_BRAND_AURORA
    }
}

class ResumeStateStore(context: Context) {
    private val prefs = context.getSharedPreferences("lptube_car_state", Context.MODE_PRIVATE)

    var audioOnlyMode: Boolean
        get() = prefs.getBoolean("audio_only", true)
        set(value) = prefs.edit().putBoolean("audio_only", value).apply()

    var maxVideoHeight: Int
        get() = prefs.getInt("max_video_height", 360)
        set(value) = prefs.edit().putInt("max_video_height", value).apply()

    var autoResumeOnBoot: Boolean
        get() = prefs.getBoolean("auto_resume_boot", true)
        set(value) = prefs.edit().putBoolean("auto_resume_boot", value).apply()

    var themePalette: CarThemePalette
        get() = CarThemePalette.LP_SIGNATURE
        set(_) = Unit

    var wallpaperStyle: CarWallpaperStyle
        get() = CarWallpaperStyle.LP_BRAND_AURORA
        set(_) = Unit

    fun savePlaybackSnapshot(queue: List<MediaTrack>, currentIndex: Int, positionMs: Long) {
        val arr = JSONArray()
        val capped = queue.take(80)
        for (item in capped) {
            arr.put(item.toJson())
        }
        prefs.edit()
            .putString("saved_queue", arr.toString())
            .putInt("saved_index", currentIndex.coerceIn(0, (capped.size - 1).coerceAtLeast(0)))
            .putLong("saved_position_ms", positionMs.coerceAtLeast(0L))
            .apply()
    }

    fun loadPlaybackSnapshot(): Triple<List<MediaTrack>, Int, Long>? {
        val raw = prefs.getString("saved_queue", null) ?: return null
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<MediaTrack>(arr.length())
            for (i in 0 until arr.length()) {
                list.add(MediaTrack.fromJson(arr.getJSONObject(i)))
            }
            if (list.isEmpty()) return null
            val idx = prefs.getInt("saved_index", 0).coerceIn(0, list.lastIndex)
            val pos = prefs.getLong("saved_position_ms", 0L)
            Triple(list, idx, pos)
        }.getOrNull()
    }
}
