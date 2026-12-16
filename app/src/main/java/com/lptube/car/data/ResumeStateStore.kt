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

class ResumeStateStore(context: Context) {
    private val prefs = context.getSharedPreferences("lptube_car_state", Context.MODE_PRIVATE)

    var audioOnlyMode: Boolean
        get() = prefs.getBoolean("audio_only", false)
        set(value) = prefs.edit().putBoolean("audio_only", value).apply()

    var maxVideoHeight: Int
        get() = prefs.getInt("max_video_height", 720)
        set(value) = prefs.edit().putInt("max_video_height", value).apply()

    var autoResumeOnBoot: Boolean
        get() = prefs.getBoolean("auto_resume_boot", true)
        set(value) = prefs.edit().putBoolean("auto_resume_boot", value).apply()

    var themePalette: CarThemePalette
        get() = CarThemePalette.fromKey(prefs.getString("car_theme", CarThemePalette.SPORT_RED.key))
        set(value) = prefs.edit().putString("car_theme", value.key).apply()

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
