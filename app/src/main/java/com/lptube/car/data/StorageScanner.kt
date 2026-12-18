package com.lptube.car.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

object StorageScanner {

    private val AUDIO_EXTS = setOf(
        "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma", "amr", "mp2", "mpga", "aiff"
    )
    private val VIDEO_EXTS = setOf(
        "mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v", "ts", "flv", "mpg", "mpeg"
    )

    private val KNOWN_STORAGE_ROOTS = listOf(
        "/storage/emulated/0",
        "/storage/emulated/legacy",
        "/mnt/shell/emulated/0",
        "/sdcard",
        "/mnt/sdcard",
        "/storage/sdcard0",
        "/storage/sdcard1",
        "/mnt/sdcard2",
        "/mnt/ext_sdcard",
        "/storage/extsd",
        "/storage/udisk",
        "/storage/udisk0",
        "/storage/udisk1",
        "/storage/udisk2",
        "/storage/udisk3",
        "/storage/usb0",
        "/storage/usb1",
        "/storage/usb2",
        "/storage/USB0",
        "/storage/USB1",
        "/storage/USB2",
        "/storage/usb_storage",
        "/storage/usbotg",
        "/storage/usbdisk",
        "/mnt/usb_storage",
        "/mnt/usb_storage/USB_DISK0",
        "/mnt/usb_storage/USB_DISK1",
        "/mnt/udisk"
    )

    private val SKIP_DIRS = setOf(
        "android", "lost.dir", ".thumbnails", "thumbnails",
        "cache", "temp", "tmp", "system", "obb"
    )

    fun isSupportedMediaFile(file: File): Boolean {
        val ext = file.extension.lowercase(Locale.ROOT)
        return AUDIO_EXTS.contains(ext) || VIDEO_EXTS.contains(ext)
    }

    fun buildTrackFromFile(f: File): MediaTrack? {
        if (!f.exists() || !f.isFile) return null
        val ext = f.extension.lowercase(Locale.ROOT)
        val srcType = when {
            AUDIO_EXTS.contains(ext) -> SourceType.LOCAL_AUDIO
            VIDEO_EXTS.contains(ext) -> SourceType.LOCAL_VIDEO
            else -> return null
        }
        val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
        val origin = detectOrigin("", canon)
        val folder = f.parentFile?.name?.let { "/$it" } ?: "/Bộ nhớ"
        return MediaTrack(
            id = "file_${canon.hashCode()}",
            title = f.nameWithoutExtension,
            subtitle = "$folder · ${formatSizeMb(f.length())}",
            durationText = ext.uppercase(Locale.ROOT),
            durationSec = 0L,
            uriOrVideoId = Uri.fromFile(f).toString(),
            sourceType = srcType,
            storageOrigin = origin,
            folderPath = folder
        )
    }

    fun saveCustomDirectoryPath(context: Context, dirPath: String) {
        val prefs = context.getSharedPreferences("lptube_folders", Context.MODE_PRIVATE)
        val set = LinkedHashSet(prefs.getStringSet("raw_dir_paths", emptySet()) ?: emptySet())
        set.add(dirPath)
        prefs.edit().putStringSet("raw_dir_paths", set).apply()
    }

    private fun getSavedCustomDirectoryPaths(context: Context): Set<String> {
        val prefs = context.getSharedPreferences("lptube_folders", Context.MODE_PRIVATE)
        return prefs.getStringSet("raw_dir_paths", emptySet()) ?: emptySet()
    }

    fun saveCustomFolderTreeUri(context: Context, treeUri: Uri) {
        val prefs = context.getSharedPreferences("lptube_folders", Context.MODE_PRIVATE)
        val set = LinkedHashSet(prefs.getStringSet("tree_uris", emptySet()) ?: emptySet())
        set.add(treeUri.toString())
        prefs.edit().putStringSet("tree_uris", set).apply()
    }

    private fun getSavedFolderTreeUris(context: Context): Set<String> {
        val prefs = context.getSharedPreferences("lptube_folders", Context.MODE_PRIVATE)
        return prefs.getStringSet("tree_uris", emptySet()) ?: emptySet()
    }

    suspend fun scanAllLocalAndUsb(context: Context): List<MediaTrack> = withContext(Dispatchers.IO) {
        val result = ArrayList<MediaTrack>()
        val seenUris = HashSet<String>()
        val seenCanonicalPaths = HashSet<String>()

        // 1. Scan MediaStore WITHOUT restrictive DURATION filters (many Car Head Units store duration=0 for MP3s!)
        val audioCollections = LinkedHashSet<Pair<Uri, String>>()
        val videoCollections = LinkedHashSet<Pair<Uri, String>>()

        audioCollections.add(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "external")
        videoCollections.add(MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "external")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                for (vol in MediaStore.getExternalVolumeNames(context)) {
                    audioCollections.add(MediaStore.Audio.Media.getContentUri(vol) to vol)
                    videoCollections.add(MediaStore.Video.Media.getContentUri(vol) to vol)
                }
            }
        }

        for ((uri, vol) in audioCollections) {
            queryMediaStoreSafe(context, uri, vol, isVideo = false, result, seenUris, seenCanonicalPaths)
        }
        for ((uri, vol) in videoCollections) {
            queryMediaStoreSafe(context, uri, vol, isVideo = true, result, seenUris, seenCanonicalPaths)
        }

        // 2. Direct Filesystem Scan across BOTH Internal Storage (/sdcard, /storage/emulated/0) AND ALL USB/SD Drives!
        // Essential on Car Head Units where Android's background MediaScanner is disabled by factory firmware.
        val candidateRoots = discoverAllReadableStorageRoots(context)
        for (root in candidateRoots) {
            scanDirectoryRecursive(
                dir = root,
                depth = 0,
                result = result,
                seenPaths = seenCanonicalPaths
            )
        }

        // 3. Scan any user-selected SAF folders ("Chọn Thư Mục" - works with zero storage permissions!)
        for (uriStr in getSavedFolderTreeUris(context)) {
            runCatching {
                val treeDoc = DocumentFile.fromTreeUri(context, Uri.parse(uriStr))
                if (treeDoc != null && treeDoc.exists()) {
                    scanDocumentTreeRecursive(treeDoc, depth = 0, result = result, seenUris = seenUris)
                }
            }
        }

        result.sortBy { it.title.lowercase(Locale.ROOT) }
        result
    }

    fun discoverAllReadableStorageRoots(context: Context): List<File> {
        val roots = LinkedHashSet<File>()
        val seenCanonical = HashSet<String>()

        fun tryAddRoot(dir: File?) {
            if (dir == null) return
            runCatching {
                if (dir.exists() && dir.isDirectory && dir.canRead()) {
                    val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
                    // Avoid scanning root "/" or "/system"
                    if (canon != "/" && !canon.startsWith("/system") && !canon.startsWith("/proc")) {
                        if (seenCanonical.add(canon)) {
                            roots.add(dir)
                        }
                    }
                }
            }
        }

        // App's own offline download directory (always readable without any permission!)
        tryAddRoot(File(context.getExternalFilesDir(null) ?: context.filesDir, "LPTubeCar"))

        // Primary internal shared storage (/storage/emulated/0)
        @Suppress("DEPRECATION")
        tryAddRoot(Environment.getExternalStorageDirectory())
        @Suppress("DEPRECATION")
        tryAddRoot(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC))
        @Suppress("DEPRECATION")
        tryAddRoot(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
        @Suppress("DEPRECATION")
        tryAddRoot(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES))

        // ALL volumes reported by getExternalFilesDirs(null), STARTING FROM INDEX 0 (Internal + SD + USB)!
        runCatching {
            context.getExternalFilesDirs(null)?.forEach { appDir ->
                if (appDir != null) {
                    tryAddRoot(extractVolumeRoot(appDir))
                }
            }
        }

        // StorageManager volumes (Android 7.0+ / Android 11+ getDirectory())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    sm?.storageVolumes?.forEach { sv ->
                        tryAddRoot(sv.directory)
                    }
                }
            }
        }

        // Enumerate children of /storage and /mnt/media_rw (catches UUID USB drives like /storage/1A2B-3C4D!)
        for (parentPath in listOf("/storage", "/mnt/media_rw", "/mnt")) {
            runCatching {
                File(parentPath).listFiles()?.forEach { child ->
                    if (!child.name.equals("self", ignoreCase = true) &&
                        !child.name.equals("emulated", ignoreCase = true)
                    ) {
                        tryAddRoot(child)
                    } else if (child.name.equals("emulated", ignoreCase = true)) {
                        tryAddRoot(File(child, "0"))
                    }
                }
            }
        }

        // Parse /proc/mounts for any vfat / exfat / ntfs / sdfat / fuse USB & SD mounts
        runCatching {
            val mountsFile = File("/proc/mounts")
            if (mountsFile.canRead()) {
                mountsFile.forEachLine { line ->
                    val parts = line.split(' ')
                    if (parts.size >= 3) {
                        val mountPoint = parts[1]
                        val fsType = parts[2].lowercase(Locale.ROOT)
                        if ((mountPoint.startsWith("/storage/") || mountPoint.startsWith("/mnt/")) &&
                            (fsType.contains("fat") || fsType.contains("ntfs") ||
                                fsType.contains("fuse") || fsType.contains("sdcardfs"))
                        ) {
                            tryAddRoot(File(mountPoint))
                        }
                    }
                }
            }
        }

        for (known in KNOWN_STORAGE_ROOTS) {
            tryAddRoot(File(known))
        }

        for (savedPath in getSavedCustomDirectoryPaths(context)) {
            tryAddRoot(File(savedPath))
        }

        return roots.toList()
    }

    private fun queryMediaStoreSafe(
        context: Context,
        collection: Uri,
        volumeName: String,
        isVideo: Boolean,
        out: MutableList<MediaTrack>,
        seenUris: MutableSet<String>,
        seenPaths: MutableSet<String>
    ) {
        // Use null projection & null selection so custom Car Head Unit MediaProviders never fail on missing columns or duration=0!
        runCatching {
            context.contentResolver.query(collection, null, null, null, null)?.use { c ->
                val idCol = c.getColumnIndex(MediaStore.MediaColumns._ID)
                if (idCol < 0) return
                val titleCol = c.getColumnIndex(MediaStore.MediaColumns.TITLE)
                val nameCol = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val durCol = c.getColumnIndex("duration")
                val sizeCol = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dataCol = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                val artistCol = c.getColumnIndex("artist")

                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(collection, id).toString()

                    val rawPath = if (dataCol >= 0) c.getString(dataCol) ?: "" else ""
                    val rawFile = if (rawPath.isNotBlank()) File(rawPath) else null
                    // Skip stale/deleted ghost rows left behind by broken Car Head Unit MediaScanners
                    if (rawFile != null && rawFile.parentFile?.canRead() == true && !rawFile.exists()) {
                        continue
                    }
                    val directFileReadable = rawFile != null && rawFile.exists() && rawFile.isFile && rawFile.canRead()
                    val playableUri = if (directFileReadable && rawFile != null) {
                        Uri.fromFile(rawFile).toString()
                    } else {
                        contentUri
                    }

                    val canonPath = if (rawFile != null) {
                        runCatching { rawFile.canonicalPath }.getOrDefault(rawPath)
                    } else {
                        ""
                    }

                    val displayName = if (nameCol >= 0) c.getString(nameCol) ?: "" else ""
                    val ext = displayName.substringAfterLast('.', rawPath.substringAfterLast('.', ""))
                        .lowercase(Locale.ROOT)

                    // Skip tiny system ringtones / UI click sounds (< 8 KB) while keeping all real MP3/MP4 files
                    val sizeBytes = if (sizeCol >= 0) c.getLong(sizeCol) else 0L
                    if (sizeBytes in 1..8191) continue
                    if (rawPath.startsWith("/system/")) continue

                    // Verify extension if available
                    if (ext.isNotEmpty() && !AUDIO_EXTS.contains(ext) && !VIDEO_EXTS.contains(ext)) {
                        continue
                    }

                    if (!seenUris.add(contentUri)) continue
                    if (canonPath.isNotEmpty() && !seenPaths.add(canonPath)) continue

                    val rawTitle = if (titleCol >= 0) c.getString(titleCol) ?: "" else ""
                    val fallbackName = if (rawPath.isNotBlank()) File(rawPath).nameWithoutExtension else ""
                    val title = displayName.substringBeforeLast('.').ifBlank {
                        rawTitle.ifBlank { fallbackName.ifBlank { "Media #$id" } }
                    }

                    val artist = (if (artistCol >= 0) c.getString(artistCol) else null)
                        ?.takeIf { it.isNotBlank() && it != "<unknown>" }
                        ?: ""
                    val durMs = if (durCol >= 0) c.getLong(durCol) else 0L

                    val origin = detectOrigin(volumeName, rawPath)
                    val folder = extractFolderLabel(rawPath, volumeName)
                    val subParts = ArrayList<String>(3)
                    if (artist.isNotEmpty()) subParts.add(artist)
                    subParts.add(folder)
                    if (sizeBytes > 0) subParts.add(formatSizeMb(sizeBytes))

                    val actualIsVideo = isVideo || VIDEO_EXTS.contains(ext)
                    val durLabel = if (durMs > 0L) {
                        formatDurationMs(durMs)
                    } else {
                        ext.uppercase(Locale.ROOT).ifBlank { if (actualIsVideo) "MP4" else "MP3" }
                    }

                    out.add(
                        MediaTrack(
                            id = "ms_${if (actualIsVideo) "vid" else "aud"}_${volumeName}_$id",
                            title = title,
                            subtitle = subParts.joinToString(" · "),
                            durationText = durLabel,
                            durationSec = (durMs / 1000L).coerceAtLeast(0L),
                            uriOrVideoId = playableUri,
                            sourceType = if (actualIsVideo) SourceType.LOCAL_VIDEO else SourceType.LOCAL_AUDIO,
                            storageOrigin = origin,
                            folderPath = folder
                        )
                    )
                }
            }
        }
    }

    private fun scanDirectoryRecursive(
        dir: File,
        depth: Int,
        result: MutableList<MediaTrack>,
        seenPaths: MutableSet<String>
    ) {
        if (depth > 6 || result.size > 3000) return
        val files = runCatching { dir.listFiles() }.getOrNull() ?: return

        for (f in files) {
            val name = f.name
            if (name.startsWith(".")) continue
            if (f.isDirectory) {
                // Allow scanning LPTubeCar offline dir, skip Android/obb/cache system folders
                if (SKIP_DIRS.contains(name.lowercase(Locale.ROOT))) continue
                scanDirectoryRecursive(f, depth + 1, result, seenPaths)
            } else if (f.isFile && f.length() > 512) {
                val ext = f.extension.lowercase(Locale.ROOT)
                val srcType = when {
                    AUDIO_EXTS.contains(ext) -> SourceType.LOCAL_AUDIO
                    VIDEO_EXTS.contains(ext) -> SourceType.LOCAL_VIDEO
                    else -> null
                } ?: continue

                val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                if (!seenPaths.add(canon)) continue

                val origin = detectOrigin("", canon)
                val folder = f.parentFile?.name?.let { "/$it" } ?: "/Bộ nhớ"
                val safeFileUri = Uri.fromFile(f).toString()

                result.add(
                    MediaTrack(
                        id = "file_${canon.hashCode()}",
                        title = f.nameWithoutExtension,
                        subtitle = "$folder · ${formatSizeMb(f.length())}",
                        durationText = ext.uppercase(Locale.ROOT),
                        durationSec = 0L,
                        uriOrVideoId = safeFileUri,
                        sourceType = srcType,
                        storageOrigin = origin,
                        folderPath = folder
                    )
                )
            }
        }
    }

    private fun scanDocumentTreeRecursive(
        folder: DocumentFile,
        depth: Int,
        result: MutableList<MediaTrack>,
        seenUris: MutableSet<String>
    ) {
        if (depth > 5 || result.size > 3000) return
        val children = runCatching { folder.listFiles() }.getOrNull() ?: return
        val folderLabel = "/${folder.name ?: "Thư mục"}"

        for (doc in children) {
            val name = doc.name ?: continue
            if (name.startsWith(".")) continue
            if (doc.isDirectory) {
                scanDocumentTreeRecursive(doc, depth + 1, result, seenUris)
            } else if (doc.isFile) {
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val mime = doc.type ?: ""
                val srcType = when {
                    AUDIO_EXTS.contains(ext) || mime.startsWith("audio/") -> SourceType.LOCAL_AUDIO
                    VIDEO_EXTS.contains(ext) || mime.startsWith("video/") -> SourceType.LOCAL_VIDEO
                    else -> null
                } ?: continue

                val uStr = doc.uri.toString()
                if (!seenUris.add(uStr)) continue
                val len = doc.length()

                result.add(
                    MediaTrack(
                        id = "saf_${uStr.hashCode()}",
                        title = name.substringBeforeLast('.'),
                        subtitle = listOfNotNull(
                            folderLabel,
                            len.takeIf { it > 0 }?.let(::formatSizeMb)
                        ).joinToString(" · "),
                        durationText = ext.uppercase(Locale.ROOT).ifBlank { "MEDIA" },
                        durationSec = 0L,
                        uriOrVideoId = uStr,
                        sourceType = srcType,
                        storageOrigin = StorageOrigin.USB_DRIVE,
                        folderPath = folderLabel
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
            lowerPath.contains("usb") || lowerPath.contains("udisk") || lowerPath.contains("otg") ||
                lowerPath.contains("media_rw") -> StorageOrigin.USB_DRIVE
            lowerVol.isNotEmpty() && lowerVol != "external" && lowerVol != "external_primary" && lowerVol != "internal" ->
                StorageOrigin.USB_DRIVE
            lowerPath.contains("sdcard1") || lowerPath.contains("extsd") ->
                StorageOrigin.SD_CARD
            lowerPath.startsWith("/storage/") &&
                !lowerPath.startsWith("/storage/emulated") &&
                !lowerPath.startsWith("/storage/sdcard0") &&
                !lowerPath.startsWith("/storage/self") ->
                StorageOrigin.USB_DRIVE
            else -> StorageOrigin.INTERNAL
        }
    }

    private fun extractFolderLabel(rawPath: String, volumeName: String): String {
        if (rawPath.isNotBlank()) {
            val parent = File(rawPath).parentFile?.name
            if (!parent.isNullOrBlank()) return "/$parent"
        }
        return if (volumeName.isEmpty() || volumeName == "external" || volumeName == "external_primary") {
            "/Bộ nhớ xe"
        } else {
            "/USB ($volumeName)"
        }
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
