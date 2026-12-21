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
    SPORT_RED(
        key = "sport_red",
        displayName = "Sport Red",
        accentColor = 0xFFF43F5E.toInt(),
        accentDarkColor = 0xFFE11D48.toInt(),
        glowColor = 0x55F43F5E
    ),
    AMBER_GT(
        key = "amber_gt",
        displayName = "Amber GT",
        accentColor = 0xFFF59E0B.toInt(),
        accentDarkColor = 0xFFEA580C.toInt(),
        glowColor = 0x55F59E0B
    ),
    CYAN_EV(
        key = "cyan_ev",
        displayName = "Cyan EV",
        accentColor = 0xFF06B6D4.toInt(),
        accentDarkColor = 0xFF0EA5E9.toInt(),
        glowColor = 0x5506B6D4
    );

    companion object {
        fun fromKey(key: String?): CarThemePalette =
            entries.firstOrNull { it.key == key } ?: SPORT_RED
    }
}

/**
 * Built-in Bright CarPlay Scenic Mesh Wallpapers so the automotive display always looks
 * luminous, dimensional, and engaging across every driving condition.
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
    SPORT_DAWN(
        key = "sport_dawn",
        displayName = "Bình Minh Sport Red",
        bgStart = 0xFFFFF1F4.toInt(),
        bgMid = 0xFFEDF2FA.toInt(),
        bgEnd = 0xFFE6EEFA.toInt(),
        orbPrimary = 0xFFF43F5E.toInt(),
        orbSecondary = 0xFF38BDF8.toInt(),
        orbAccent = 0xFFFB923C.toInt()
    ),
    OCEAN_CARPLAY(
        key = "ocean_carplay",
        displayName = "Đại Dương CarPlay",
        bgStart = 0xFFE6F4FF.toInt(),
        bgMid = 0xFFEBF5FF.toInt(),
        bgEnd = 0xFFE4E9FA.toInt(),
        orbPrimary = 0xFF0EA5E9.toInt(),
        orbSecondary = 0xFF6366F1.toInt(),
        orbAccent = 0xFF2DD4BF.toInt()
    ),
    SUNSET_GT(
        key = "sunset_gt",
        displayName = "Hoàng Hôn GT",
        bgStart = 0xFFFFF3E6.toInt(),
        bgMid = 0xFFFCEEF5.toInt(),
        bgEnd = 0xFFEDE9FE.toInt(),
        orbPrimary = 0xFFF97316.toInt(),
        orbSecondary = 0xFFEC4899.toInt(),
        orbAccent = 0xFF8B5CF6.toInt()
    ),
    AURORA_MINT(
        key = "aurora_mint",
        displayName = "Cực Quang Bạc Hà",
        bgStart = 0xFFE6FAF5.toInt(),
        bgMid = 0xFFECF6FB.toInt(),
        bgEnd = 0xFFEDF0FA.toInt(),
        orbPrimary = 0xFF10B981.toInt(),
        orbSecondary = 0xFF0EA5E9.toInt(),
        orbAccent = 0xFFA855F7.toInt()
    );

    fun next(): CarWallpaperStyle {
        val list = entries
        return list[(ordinal + 1) % list.size]
    }

    companion object {
        fun fromKey(key: String?): CarWallpaperStyle =
            entries.firstOrNull { it.key == key } ?: SPORT_DAWN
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
        get() = CarThemePalette.fromKey(prefs.getString("car_theme", CarThemePalette.SPORT_RED.key))
        set(value) = prefs.edit().putString("car_theme", value.key).apply()

    var wallpaperStyle: CarWallpaperStyle
        get() = CarWallpaperStyle.fromKey(prefs.getString("car_wallpaper", CarWallpaperStyle.SPORT_DAWN.key))
        set(value) = prefs.edit().putString("car_wallpaper", value.key).apply()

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
