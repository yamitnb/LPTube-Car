package com.lptube.car.data

import org.json.JSONObject

enum class SourceType {
    LOCAL_AUDIO,
    LOCAL_VIDEO,
    YOUTUBE_VIDEO,
    YOUTUBE_PLAYLIST,
    BLUETOOTH_PHONE
}

enum class StorageOrigin {
    INTERNAL,
    USB_DRIVE,
    SD_CARD,
    EXTERNAL_URI,
    YOUTUBE,
    BLUETOOTH
}

data class MediaTrack(
    val id: String,
    val title: String,
    val subtitle: String,
    val durationText: String,
    val durationSec: Long,
    val uriOrVideoId: String,
    val thumbnailUrl: String = "",
    val sourceType: SourceType,
    val storageOrigin: StorageOrigin,
    val folderPath: String = "",
    val isLive: Boolean = false
) {
    val badgeLabel: String
        get() = when (sourceType) {
            SourceType.LOCAL_AUDIO -> if (storageOrigin == StorageOrigin.USB_DRIVE) "USB · MP3" else "MÁY · MP3"
            SourceType.LOCAL_VIDEO -> if (storageOrigin == StorageOrigin.USB_DRIVE) "USB · MP4" else "MÁY · MP4"
            SourceType.YOUTUBE_VIDEO -> if (isLive) "YT · LIVE" else "YOUTUBE"
            SourceType.YOUTUBE_PLAYLIST -> "PLAYLIST"
            SourceType.BLUETOOTH_PHONE -> "BT"
        }

    val isVideoCapable: Boolean
        get() = sourceType == SourceType.LOCAL_VIDEO || sourceType == SourceType.YOUTUBE_VIDEO

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("subtitle", subtitle)
        put("durationText", durationText)
        put("durationSec", durationSec)
        put("uriOrVideoId", uriOrVideoId)
        put("thumbnailUrl", thumbnailUrl)
        put("sourceType", sourceType.name)
        put("storageOrigin", storageOrigin.name)
        put("folderPath", folderPath)
        put("isLive", isLive)
    }

    companion object {
        fun fromJson(obj: JSONObject): MediaTrack {
            val srcName = obj.optString("sourceType", SourceType.LOCAL_AUDIO.name)
            val origName = obj.optString("storageOrigin", StorageOrigin.INTERNAL.name)
            return MediaTrack(
                id = obj.optString("id"),
                title = obj.optString("title", "Không rõ tiêu đề"),
                subtitle = obj.optString("subtitle"),
                durationText = obj.optString("durationText", "00:00"),
                durationSec = obj.optLong("durationSec", 0L),
                uriOrVideoId = obj.optString("uriOrVideoId"),
                thumbnailUrl = obj.optString("thumbnailUrl"),
                sourceType = runCatching { SourceType.valueOf(srcName) }.getOrDefault(SourceType.LOCAL_AUDIO),
                storageOrigin = runCatching { StorageOrigin.valueOf(origName) }.getOrDefault(StorageOrigin.INTERNAL),
                folderPath = obj.optString("folderPath"),
                isLive = obj.optBoolean("isLive", false)
            )
        }
    }
}
