package com.lptube.car.data

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.lptube.car.rust.KotlinYouTubeFallback
import com.lptube.car.rust.RustBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue

enum class DownloadPreset(
    val label: String,
    val audioOnly: Boolean,
    val maxHeight: Int
) {
    AUDIO_M4A("Nhạc M4A (Chỉ Âm Thanh · ~4 MB)", audioOnly = true, maxHeight = 360),
    VIDEO_360P("Video MP4 360p (Nhẹ · Mượt mọi đầu xe)", audioOnly = false, maxHeight = 360),
    VIDEO_720P("Video MP4 720p HD (Sắc nét + Ghép âm thanh)", audioOnly = false, maxHeight = 720)
}

data class DownloadRequest(
    val track: MediaTrack,
    val preset: DownloadPreset
)

data class DownloadUiState(
    val isDownloading: Boolean = false,
    val activeTitle: String = "",
    val percent: Int = 0,
    val queuedCount: Int = 0,
    val statusBadge: String = "",
    val lastCompletedMessage: String? = null,
    val lastErrorMessage: String? = null
)

object OfflineDownloadManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val pendingQueue = ConcurrentLinkedQueue<DownloadRequest>()
    private var workerJob: Job? = null

    private val _state = MutableStateFlow(DownloadUiState())
    val state: StateFlow<DownloadUiState> = _state.asStateFlow()

    @Volatile
    private var cancelledByUser = false

    var onLibraryUpdated: (() -> Unit)? = null

    fun enqueue(context: Context, track: MediaTrack, preset: DownloadPreset) {
        cancelledByUser = false
        val appCtx = context.applicationContext
        RustBridge.ensureInitialized(appCtx)
        pendingQueue.add(DownloadRequest(track, preset))
        _state.update {
            it.copy(
                queuedCount = pendingQueue.size,
                lastErrorMessage = null,
                statusBadge = if (it.isDownloading) {
                    it.statusBadge
                } else {
                    "Đang chuẩn bị tải: ${track.title}"
                }
            )
        }
        startWorkerIfIdle(appCtx)
    }

    fun cancelCurrentAndClear() {
        cancelledByUser = true
        pendingQueue.clear()
        RustBridge.cancelActiveDownload()
        _state.update {
            DownloadUiState(lastErrorMessage = "Đã hủy tải xuống")
        }
    }

    private fun startWorkerIfIdle(appCtx: Context) {
        if (workerJob?.isActive == true) return
        workerJob = scope.launch {
            while (isActive) {
                val nextReq = pendingQueue.poll() ?: break
                processSingleDownload(appCtx, nextReq)
            }
            _state.update {
                it.copy(
                    isDownloading = false,
                    queuedCount = 0,
                    activeTitle = "",
                    percent = 0
                )
            }
        }
    }

    private suspend fun processSingleDownload(context: Context, req: DownloadRequest) {
        val shortTitle = req.track.title.take(26)
        _state.update {
            it.copy(
                isDownloading = true,
                activeTitle = req.track.title,
                percent = 0,
                queuedCount = pendingQueue.size,
                statusBadge = "Đang lấy luồng: $shortTitle...",
                lastErrorMessage = null
            )
        }

        val resolvedRes = RustBridge.resolveDownloadStream(
            videoId = req.track.uriOrVideoId,
            audioOnly = req.preset.audioOnly,
            maxHeight = req.preset.maxHeight
        )

        val resolved = resolvedRes.getOrElse { err ->
            _state.update {
                it.copy(
                    statusBadge = "Lỗi tải",
                    lastErrorMessage = err.message ?: "Không lấy được link tải YouTube"
                )
            }
            return
        }

        val tempDir = File(context.cacheDir, "yt_dl_tmp").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val isAudioFile = resolved.isAudioOnly || resolved.mimeType.startsWith("audio/")
        val ext = when {
            isAudioFile && resolved.mimeType.contains("webm") -> "webm"
            isAudioFile -> "m4a"
            else -> "mp4"
        }

        val tempPrimary = File(tempDir, "primary_$stamp.$ext")
        val tempAudio = File(tempDir, "audio_$stamp.m4a")
        val tempMuxed = File(tempDir, "muxed_$stamp.mp4")

        // Background ticker reading atomic progress from Rust
        val ticker = scope.launch {
            while (isActive) {
                val prog = RustBridge.getDownloadProgress()
                _state.update {
                    it.copy(
                        percent = prog.percent,
                        statusBadge = "Đang tải ${prog.percent}% · $shortTitle"
                    )
                }
                delay(400L)
            }
        }

        try {
            val dlPrimary = RustBridge.downloadToFile(
                url = resolved.primaryUrl,
                userAgent = resolved.userAgent,
                destPath = tempPrimary.absolutePath,
                resetProgress = true
            )
            if (dlPrimary.isFailure) {
                KotlinYouTubeFallback.downloadToFileChunked(
                    urlStr = resolved.primaryUrl,
                    userAgent = resolved.userAgent,
                    destFile = tempPrimary,
                    onProgress = { pct ->
                        _state.update { it.copy(percent = pct, statusBadge = "Đang tải $pct% · $shortTitle") }
                    },
                    isCancelled = { cancelledByUser }
                ).getOrThrow()
            }

            val finalTempFile: File = if (!isAudioFile && resolved.secondaryAudioUrl != null) {
                // Download companion AAC audio track and losslessly mux into standard MP4 container
                val dlAudio = RustBridge.downloadToFile(
                    url = resolved.secondaryAudioUrl,
                    userAgent = resolved.userAgent,
                    destPath = tempAudio.absolutePath,
                    resetProgress = false
                )
                if (dlAudio.isFailure) {
                    KotlinYouTubeFallback.downloadToFileChunked(
                        urlStr = resolved.secondaryAudioUrl,
                        userAgent = resolved.userAgent,
                        destFile = tempAudio,
                        onProgress = { pct ->
                            _state.update { it.copy(percent = pct, statusBadge = "Đang tải âm thanh $pct%...") }
                        },
                        isCancelled = { cancelledByUser }
                    ).getOrThrow()
                }

                ticker.cancel()
                _state.update {
                    it.copy(percent = 99, statusBadge = "Đang ghép hình & tiếng HD...")
                }

                withContext(Dispatchers.IO) {
                    muxMp4VideoAndAudioLossless(tempPrimary, tempAudio, tempMuxed)
                }
                tempMuxed
            } else {
                ticker.cancel()
                tempPrimary
            }

            val cleanName = sanitizeFileName(req.track.title.ifBlank { resolved.title })
            val finalFileName = "$cleanName.$ext"
            val finalMime = when (ext) {
                "m4a" -> "audio/mp4"
                "webm" -> "audio/webm"
                else -> "video/mp4"
            }

            val savedLocation = withContext(Dispatchers.IO) {
                exportToOfflineStorage(context, finalTempFile, finalFileName, finalMime, isAudioFile)
            }

            _state.update {
                it.copy(
                    percent = 100,
                    statusBadge = "Đã lưu: $shortTitle",
                    lastCompletedMessage = "Đã tải xong '$cleanName.$ext' ($savedLocation)"
                )
            }
            onLibraryUpdated?.invoke()
        } catch (t: Throwable) {
            ticker.cancel()
            _state.update {
                it.copy(
                    statusBadge = "Tải thất bại",
                    lastErrorMessage = t.message ?: "Lỗi khi tải file offline"
                )
            }
        } finally {
            ticker.cancel()
            tempPrimary.delete()
            tempAudio.delete()
            tempMuxed.delete()
        }
    }

    /**
     * Lossless MP4 packet muxer using Android's built-in MediaExtractor + MediaMuxer (API 18+).
     * Uses the String path constructor so Android 6.0 (API 23) is 100% supported without API 26 FileDescriptor!
     */
    @SuppressLint("WrongConstant")
    private fun muxMp4VideoAndAudioLossless(videoFile: File, audioFile: File, outFile: File) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoInTrack = findTrackIndexByPrefix(videoExtractor, "video/")
                ?: throw IllegalStateException("Không tìm thấy luồng hình H.264")
            val audioInTrack = findTrackIndexByPrefix(audioExtractor, "audio/")
                ?: throw IllegalStateException("Không tìm thấy luồng tiếng AAC")

            videoExtractor.selectTrack(videoInTrack)
            audioExtractor.selectTrack(audioInTrack)

            val videoFormat = videoExtractor.getTrackFormat(videoInTrack)
            val audioFormat = audioExtractor.getTrackFormat(audioInTrack)

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxVideoTrack = muxer.addTrack(videoFormat)
            val muxAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()

            val bufSize = maxOf(
                videoFormat.getIntegerOrDefault(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024),
                512 * 1024
            )
            val buffer = ByteBuffer.allocate(bufSize)
            val info = MediaCodec.BufferInfo()

            // Copy video packets
            while (true) {
                info.offset = 0
                info.size = videoExtractor.readSampleData(buffer, 0)
                if (info.size < 0) break
                info.presentationTimeUs = videoExtractor.sampleTime
                info.flags = videoExtractor.sampleFlags
                muxer.writeSampleData(muxVideoTrack, buffer, info)
                videoExtractor.advance()
            }

            // Copy audio packets
            while (true) {
                info.offset = 0
                info.size = audioExtractor.readSampleData(buffer, 0)
                if (info.size < 0) break
                info.presentationTimeUs = audioExtractor.sampleTime
                info.flags = audioExtractor.sampleFlags
                muxer.writeSampleData(muxAudioTrack, buffer, info)
                audioExtractor.advance()
            }

            muxer.stop()
        } finally {
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
            runCatching { muxer?.release() }
        }
    }

    private fun findTrackIndexByPrefix(extractor: MediaExtractor, mimePrefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return null
    }

    private fun MediaFormat.getIntegerOrDefault(key: String, fallback: Int): Int =
        if (containsKey(key)) getInteger(key) else fallback

    private fun exportToOfflineStorage(
        context: Context,
        sourceFile: File,
        fileName: String,
        mimeType: String,
        isAudio: Boolean
    ): String {
        // 1. Android 10+ (API 29+): Public MediaStore Music/LPTubeCar or Movies/LPTubeCar
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relDir = if (isAudio) {
                "${Environment.DIRECTORY_MUSIC}/LPTubeCar"
            } else {
                "${Environment.DIRECTORY_MOVIES}/LPTubeCar"
            }
            val collection = if (isAudio) {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val insertedUri = runCatching { resolver.insert(collection, values) }.getOrNull()
            if (insertedUri != null) {
                val copiedOk = runCatching {
                    resolver.openOutputStream(insertedUri)?.use { out ->
                        sourceFile.inputStream().use { input -> input.copyTo(out, 64 * 1024) }
                    } ?: throw IllegalStateException("Null OutputStream")
                    val doneValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    resolver.update(insertedUri, doneValues, null, null)
                }.isSuccess

                if (copiedOk) {
                    return "/$relDir"
                } else {
                    runCatching { resolver.delete(insertedUri, null, null) }
                }
            }
        } else {
            // 2. Android 6.0 - 9.0 (API 23-28): Public Music/LPTubeCar or Movies/LPTubeCar
            @Suppress("DEPRECATION")
            val pubBase = Environment.getExternalStoragePublicDirectory(
                if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            )
            val targetDir = File(pubBase, "LPTubeCar")
            val savedPublic = runCatching {
                if (!targetDir.exists()) targetDir.mkdirs()
                val dst = uniqueDestinationFile(targetDir, fileName)
                sourceFile.copyTo(dst, overwrite = true)
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(dst.absolutePath),
                    arrayOf(mimeType),
                    null
                )
                dst
            }.getOrNull()

            if (savedPublic != null && savedPublic.exists()) {
                return "/${pubBase.name}/LPTubeCar"
            }
        }

        // 3. Universal Fallback (guaranteed writable without permissions on every car head unit ROM!)
        val appOfflineDir = File(
            context.getExternalFilesDir(null) ?: context.filesDir,
            "LPTubeCar"
        ).apply { mkdirs() }
        val dst = uniqueDestinationFile(appOfflineDir, fileName)
        sourceFile.copyTo(dst, overwrite = true)
        MediaScannerConnection.scanFile(context, arrayOf(dst.absolutePath), arrayOf(mimeType), null)
        return "/LPTubeCar Offline"
    }

    private fun uniqueDestinationFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val base = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "mp4")
        var idx = 2
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$idx.$ext")
            idx++
        }
        return candidate
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(80)
        return cleaned.ifBlank { "LPTube_Offline_${System.currentTimeMillis()}" }
    }
}
