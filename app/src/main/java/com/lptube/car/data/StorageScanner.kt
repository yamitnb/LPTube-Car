package com.lptube.car.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

object StorageScanner {

    private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus")
    private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "3gp", "mov")

    // Typical USB / SD mount points on MTK, Allwinner, Rockchip, UIS7862 & FYT Android Car Head Units
    private val CAR_USB_MOUNT_ROOTS = listOf(
        "/storage/udisk",
        "/storage/udisk0",
        "/storage/udisk1",
        "/storage/udisk2",
        "/storage/usb0",
        "/storage/usb1",
        "/storage/usb2",
        "/storage/usbotg",
        "/storage/usbdisk",
        "/mnt/usb_storage",
        "/mnt/udisk"
    )

    suspend fun scanAllLocalAndUsb(context: Context): List<MediaTrack> = withContext(Dispatchers.IO) {
        val result = ArrayList<MediaTrack>()
        val seenUris = HashSet<String>()
        val seenPaths = HashSet<String>()

        // 1. Scan MediaStore across all mounted volumes (Android 6 API 23 -> Android 15 API 35)
        val volumeNames: Set<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { MediaStore.getExternalVolumeNames(context) }
                .getOrDefault(setOf(MediaStore.VOLUME_EXTERNAL))
        } else {
            setOf("external")
        }

        for (vol in volumeNames) {
            val audioUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Audio.Media.getContentUri(vol)
            } else {
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            }
            queryAudioCollection(context, audioUri, vol, result, seenUris, seenPaths)

            val videoUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Video.Media.getContentUri(vol)
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
            queryVideoCollection(context, videoUri, vol, result, seenUris, seenPaths)
        }

        // 2. Direct Car USB / Secondary Volume directory scan fallback:
        // Many Android 6-9 car head units mount FAT32/exFAT USB sticks without indexing them into MediaStore.
        val candidateDirs = LinkedHashSet<File>()
        for (path in CAR_USB_MOUNT_ROOTS) {
            val dir = File(path)
            if (dir.exists() && dir.isDirectory && dir.canRead()) {
                candidateDirs.add(dir)
            }
        }

        // Also inspect LPTubeCar offline download directories so newly downloaded YouTube songs/videos
        // show up 100% instantaneously even before Android's background MediaScanner runs!
        runCatching {
            val appOffline = File(context.getExternalFilesDir(null) ?: context.filesDir, "LPTubeCar")
            if (appOffline.exists()) candidateDirs.add(appOffline)
            @Suppress("DEPRECATION")
            val pubMusic = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "LPTubeCar")
            if (pubMusic.exists() && pubMusic.canRead()) candidateDirs.add(pubMusic)
            @Suppress("DEPRECATION")
            val pubMovies = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "LPTubeCar")
            if (pubMovies.exists() && pubMovies.canRead()) candidateDirs.add(pubMovies)
        }

        // Also inspect secondary removable volumes reported by getExternalFilesDirs
        runCatching {
            val appDirs = context.getExternalFilesDirs(null)
            if (appDirs != null && appDirs.size > 1) {
                for (i in 1 until appDirs.size) {
                    val d = appDirs[i] ?: continue
                    val root = extractVolumeRoot(d)
                    if (root != null && root.exists() && root.canRead()) {
                        candidateDirs.add(root)
                    }
                }
            }
        }

        for (usbRoot in candidateDirs) {
            scanUsbDirectoryRecursive(usbRoot, depth = 0, result = result, seenPaths = seenPaths)
        }

        result.sortBy { it.title.lowercase(Locale.ROOT) }
        result
    }

    private fun queryAudioCollection(
        context: Context,
        collection: Uri,
        volumeName: String,
        out: MutableList<MediaTrack>,
        seenUris: MutableSet<String>,
        seenPaths: MutableSet<String>
    ) {
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATA
        )
        val selection = "${MediaStore.Audio.Media.DURATION} >= 3000 OR ${MediaStore.Audio.Media.DURATION} IS NULL"

        runCatching {
            context.contentResolver.query(collection, projection, selection, null, null)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val nameCol = c.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                val artistCol = c.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val durCol = c.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val sizeCol = c.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val dataCol = c.getColumnIndex(MediaStore.Audio.Media.DATA)

                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(collection, id).toString()
                    if (!seenUris.add(contentUri)) continue

                    val rawPath = if (dataCol >= 0) c.getString(dataCol) ?: "" else ""
                    if (rawPath.isNotEmpty()) seenPaths.add(rawPath)

                    val displayName = if (nameCol >= 0) c.getString(nameCol) ?: "" else ""
                    val rawTitle = if (titleCol >= 0) c.getString(titleCol) ?: "" else ""
                    val title = displayName.substringBeforeLast('.').ifBlank {
                        rawTitle.ifBlank { "Bản nhạc #$id" }
                    }

                    val artist = (if (artistCol >= 0) c.getString(artistCol) else null)
                        ?.takeIf { it.isNotBlank() && it != "<unknown>" }
                        ?: ""
                    val sizeBytes = if (sizeCol >= 0) c.getLong(sizeCol) else 0L
                    val durMs = if (durCol >= 0) c.getLong(durCol) else 0L

                    val origin = detectOrigin(volumeName, rawPath)
                    val folder = extractFolderLabel(rawPath, volumeName)
                    val subParts = ArrayList<String>(3)
                    if (artist.isNotEmpty()) subParts.add(artist)
                    subParts.add(folder)
                    if (sizeBytes > 0) subParts.add(formatSizeMb(sizeBytes))

                    out.add(
                        MediaTrack(
                            id = "loc_aud_${volumeName}_$id",
                            title = title,
                            subtitle = subParts.joinToString(" · "),
                            durationText = formatDurationMs(durMs),
                            durationSec = (durMs / 1000L).coerceAtLeast(0L),
                            uriOrVideoId = contentUri,
                            sourceType = SourceType.LOCAL_AUDIO,
                            storageOrigin = origin,
                            folderPath = folder
                        )
                    )
                }
            }
        }
    }

    private fun queryVideoCollection(
        context: Context,
        collection: Uri,
        volumeName: String,
        out: MutableList<MediaTrack>,
        seenUris: MutableSet<String>,
        seenPaths: MutableSet<String>
    ) {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.TITLE,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATA
        )

        runCatching {
            context.contentResolver.query(collection, projection, null, null, null)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val titleCol = c.getColumnIndex(MediaStore.Video.Media.TITLE)
                val nameCol = c.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = c.getColumnIndex(MediaStore.Video.Media.DURATION)
                val sizeCol = c.getColumnIndex(MediaStore.Video.Media.SIZE)
                val dataCol = c.getColumnIndex(MediaStore.Video.Media.DATA)

                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(collection, id).toString()
                    if (!seenUris.add(contentUri)) continue

                    val rawPath = if (dataCol >= 0) c.getString(dataCol) ?: "" else ""
                    if (rawPath.isNotEmpty()) seenPaths.add(rawPath)

                    val displayName = if (nameCol >= 0) c.getString(nameCol) ?: "" else ""
                    val rawTitle = if (titleCol >= 0) c.getString(titleCol) ?: "" else ""
                    val title = displayName.substringBeforeLast('.').ifBlank {
                        rawTitle.ifBlank { "Video #$id" }
                    }

                    val sizeBytes = if (sizeCol >= 0) c.getLong(sizeCol) else 0L
                    val durMs = if (durCol >= 0) c.getLong(durCol) else 0L
                    val origin = detectOrigin(volumeName, rawPath)
                    val folder = extractFolderLabel(rawPath, volumeName)

                    out.add(
                        MediaTrack(
                            id = "loc_vid_${volumeName}_$id",
                            title = title,
                            subtitle = listOfNotNull(
                                folder,
                                sizeBytes.takeIf { it > 0 }?.let(::formatSizeMb)
                            ).joinToString(" · "),
                            durationText = formatDurationMs(durMs),
                            durationSec = (durMs / 1000L).coerceAtLeast(0L),
                            uriOrVideoId = contentUri,
                            sourceType = SourceType.LOCAL_VIDEO,
                            storageOrigin = origin,
                            folderPath = folder
                        )
                    )
                }
            }
        }
    }

    private fun scanUsbDirectoryRecursive(
        dir: File,
        depth: Int,
        result: MutableList<MediaTrack>,
        seenPaths: MutableSet<String>
    ) {
        if (depth > 5 || result.size > 2500) return
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) {
                if (!f.name.equals("Android", ignoreCase = true) &&
                    !f.name.equals("LOST.DIR", ignoreCase = true)
                ) {
                    scanUsbDirectoryRecursive(f, depth + 1, result, seenPaths)
                }
            } else if (f.isFile && f.length() > 16 * 1024) {
                val abs = f.absolutePath
                if (seenPaths.contains(abs)) continue
                val ext = f.extension.lowercase(Locale.ROOT)
                val srcType = when {
                    AUDIO_EXTS.contains(ext) -> SourceType.LOCAL_AUDIO
                    VIDEO_EXTS.contains(ext) -> SourceType.LOCAL_VIDEO
                    else -> null
                } ?: continue

                seenPaths.add(abs)
                val origin = detectOrigin("", abs)
                val folder = f.parentFile?.name?.let { "/$it" } ?: "/USB"

                result.add(
                    MediaTrack(
                        id = "usb_file_${abs.hashCode()}",
                        title = f.nameWithoutExtension,
                        subtitle = "$folder · ${formatSizeMb(f.length())}",
                        durationText = ext.uppercase(Locale.ROOT),
                        durationSec = 0L,
                        uriOrVideoId = Uri.fromFile(f).toString(),
                        sourceType = srcType,
                        storageOrigin = origin,
                        folderPath = folder
                    )
                )
            }
        }
    }

    fun buildTrackFromPickedUri(context: Context, uri: Uri): MediaTrack {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "File đã chọn"
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst()) {
                    if (nameIdx >= 0) name = c.getString(nameIdx) ?: name
                    if (sizeIdx >= 0) size = c.getLong(sizeIdx)
                }
            }
        }
        val mime = context.contentResolver.getType(uri) ?: ""
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val isVideo = mime.startsWith("video/") || VIDEO_EXTS.contains(ext)

        return MediaTrack(
            id = "picked_${uri.toString().hashCode()}",
            title = name.substringBeforeLast('.'),
            subtitle = if (size > 0) "Mở trực tiếp · ${formatSizeMb(size)}" else "Mở trực tiếp từ bộ nhớ/USB",
            durationText = if (isVideo) "MP4" else "MP3",
            durationSec = 0L,
            uriOrVideoId = uri.toString(),
            sourceType = if (isVideo) SourceType.LOCAL_VIDEO else SourceType.LOCAL_AUDIO,
            storageOrigin = StorageOrigin.EXTERNAL_URI,
            folderPath = "/Trực tiếp"
        )
    }

    private fun extractVolumeRoot(appExternalDir: File): File? {
        var cur: File? = appExternalDir
        while (cur != null) {
            if (cur.parentFile?.name.equals("Android", ignoreCase = true)) {
                return cur.parentFile?.parentFile
            }
            cur = cur.parentFile
        }
        return null
    }

    private fun detectOrigin(volumeName: String, path: String): StorageOrigin {
        val lowerPath = path.lowercase(Locale.ROOT)
        val lowerVol = volumeName.lowercase(Locale.ROOT)
        return when {
            lowerPath.contains("usb") || lowerPath.contains("udisk") || lowerPath.contains("otg") ->
                StorageOrigin.USB_DRIVE
            lowerVol != "external" && lowerVol != "external_primary" && lowerVol.isNotEmpty() ->
                StorageOrigin.USB_DRIVE
            lowerPath.contains("sdcard1") || lowerPath.contains("extsd") ->
                StorageOrigin.SD_CARD
            !lowerPath.contains("/emulated/") && lowerPath.startsWith("/storage/") && lowerPath.length > 10 ->
                StorageOrigin.USB_DRIVE
            else -> StorageOrigin.INTERNAL
        }
    }

    private fun extractFolderLabel(rawPath: String, volumeName: String): String {
        if (rawPath.isNotBlank()) {
            val parent = File(rawPath).parentFile?.name
            if (!parent.isNullOrBlank()) return "/$parent"
        }
        return if (volumeName == "external" || volumeName == "external_primary") "/Bộ nhớ xe" else "/USB ($volumeName)"
    }

    private fun formatSizeMb(bytes: Long): String {
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }

    fun formatDurationMs(ms: Long): String {
        if (ms <= 0L) return "00:00"
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }
}
