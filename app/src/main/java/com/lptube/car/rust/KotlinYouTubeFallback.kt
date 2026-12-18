package com.lptube.car.rust

import com.lptube.car.data.MediaTrack
import com.lptube.car.data.SourceType
import com.lptube.car.data.StorageOrigin
import com.lptube.car.player.CarNetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pure-Kotlin YouTube InnerTube & Chunked Downloader Fallback Engine:
 * Automatically activates if:
 * 1. The Car Head Unit is simultaneously connected to a no-internet Wi-Fi Dashcam/CarPlay dongle
 *    AND a 4G SIM card (where Android routes Java HttpsURLConnection over the verified 4G `netId`
 *    while native C `getaddrinfo` may hit the no-internet Wi-Fi interface), OR
 * 2. An exotic car CPU architecture blocks native JNI loading.
 */
object KotlinYouTubeFallback {

    private const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val IOS_UA =
        "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
    private const val ANDROID_UA =
        "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip"
    private const val ANDROID_VR_UA =
        "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"

    private data class FmtCandidate(
        val url: String,
        val mimeBase: String,
        val codecs: String,
        val bitrate: Long,
        val shortEdge: Int,
        val hasVideo: Boolean,
        val hasAudio: Boolean
    )

    suspend fun fetchHomeFeed(): Result<List<MediaTrack>> =
        searchYouTube("tuyển tập nhạc acoustic lofi lái xe đường dài")

    suspend fun searchYouTube(query: String): Result<List<MediaTrack>> = withContext(Dispatchers.IO) {
        runCatching {
            val q = query.trim().ifEmpty { "nhạc trẻ acoustic lái xe hay nhất" }
            val payload = JSONObject().apply {
                put(
                    "context",
                    JSONObject().put(
                        "client",
                        JSONObject()
                            .put("clientName", "WEB")
                            .put("clientVersion", "2.20250120.01.00")
                            .put("hl", "vi")
                            .put("gl", "VN")
                    )
                )
                put("query", q)
            }

            val respText = httpPostJson(
                urlStr = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false",
                userAgent = WEB_UA,
                body = payload.toString(),
                extraHeaders = mapOf("Cookie" to "SOCS=CAISAiAD")
            )

            val root = JSONObject(respText)
            val collected = ArrayList<MediaTrack>()
            val seen = HashSet<String>()
            collectMediaItemsRecursive(root, collected, seen)
            collected
        }
    }

    @Volatile
    private var cachedVisitorData: String = ""
    @Volatile
    private var visitorDataExpiresMs: Long = 0L

    private fun fetchVisitorDataIfNeeded(): String {
        val now = System.currentTimeMillis()
        if (cachedVisitorData.isNotBlank() && now < visitorDataExpiresMs) {
            return cachedVisitorData
        }
        val vd = runCatching {
            val payload = JSONObject().put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", "WEB")
                        .put("clientVersion", "2.20250120.01.00")
                        .put("hl", "vi")
                        .put("gl", "VN")
                )
            )
            val raw = httpPostJson(
                urlStr = "https://www.youtube.com/youtubei/v1/guide?prettyPrint=false",
                userAgent = WEB_UA,
                body = payload.toString(),
                extraHeaders = mapOf("Cookie" to "SOCS=CAISAiAD")
            )
            JSONObject(raw).optJSONObject("responseContext")?.optString("visitorData", "").orEmpty()
        }.getOrDefault("")

        if (vd.isNotBlank()) {
            cachedVisitorData = vd
            visitorDataExpiresMs = now + 30 * 60 * 1000L
        }
        return vd
    }

    suspend fun resolveStream(
        videoId: String,
        audioOnly: Boolean,
        maxHeight: Int,
        forDownload: Boolean
    ): Result<ResolvedYtStream> = withContext(Dispatchers.IO) {
        runCatching {
            val clampedH = maxHeight.coerceIn(240, 1080)
            val clients = listOf(
                Triple(
                    IOS_UA,
                    JSONObject()
                        .put("clientName", "IOS")
                        .put("clientVersion", "20.10.4")
                        .put("deviceMake", "Apple")
                        .put("deviceModel", "iPhone16,2")
                        .put("osName", "iPhone")
                        .put("osVersion", "18.3.2.22D82")
                        .put("hl", "vi")
                        .put("gl", "VN"),
                    "IOS"
                ),
                Triple(
                    ANDROID_UA,
                    JSONObject()
                        .put("clientName", "ANDROID")
                        .put("clientVersion", "20.10.38")
                        .put("osName", "Android")
                        .put("osVersion", "14")
                        .put("androidSdkVersion", 34)
                        .put("hl", "vi")
                        .put("gl", "VN"),
                    "ANDROID"
                ),
                Triple(
                    ANDROID_VR_UA,
                    JSONObject()
                        .put("clientName", "ANDROID_VR")
                        .put("clientVersion", "1.62.27")
                        .put("deviceMake", "Oculus")
                        .put("deviceModel", "Quest 3")
                        .put("osName", "Android")
                        .put("osVersion", "12L")
                        .put("androidSdkVersion", 32)
                        .put("hl", "vi")
                        .put("gl", "VN"),
                    "ANDROID_VR"
                )
            )

            var lastErr = "Không lấy được luồng phát YouTube"
            val visitorData = fetchVisitorDataIfNeeded()
            val extraHdrs = if (visitorData.isNotBlank()) {
                mapOf("X-Goog-Visitor-Id" to visitorData)
            } else {
                emptyMap()
            }

            for ((ua, clientObj, cname) in clients) {
                if (visitorData.isNotBlank()) {
                    clientObj.put("visitorData", visitorData)
                }
                val body = JSONObject().apply {
                    put("context", JSONObject().put("client", clientObj))
                    put("videoId", videoId)
                    if (cname == "IOS" || cname == "ANDROID") {
                        put("params", "2AMB")
                    }
                    put("contentCheckOk", true)
                    put("racyCheckOk", true)
                }
                val raw = try {
                    httpPostJson(
                        urlStr = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                        userAgent = ua,
                        body = body.toString(),
                        extraHeaders = extraHdrs
                    )
                } catch (e: Throwable) {
                    lastErr = e.message ?: "Lỗi kết nối mạng"
                    continue
                }

                val root = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                val picked = pickBestStream(videoId, root, ua, audioOnly, clampedH, forDownload)
                if (picked != null) return@runCatching picked

                val reason = root.optJSONObject("playabilityStatus")?.optString("reason")
                if (!reason.isNullOrBlank()) lastErr = reason
            }

            throw IllegalStateException(lastErr)
        }
    }

    suspend fun fetchBytes(urlStr: String): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                CarNetworkHelper.upgradeHttpsConnectionForAndroid6(this)
                connectTimeout = 8_000
                readTimeout = 12_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", WEB_UA)
            }
            try {
                if (conn.responseCode in 200..299) {
                    conn.inputStream.use { it.readBytes() }
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    suspend fun downloadToFileChunked(
        urlStr: String,
        userAgent: String,
        destFile: File,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            destFile.parentFile?.mkdirs()
            val chunkSize = 512 * 1024L
            var cursor = 0L
            var totalBytes = -1L

            BufferedOutputStream(FileOutputStream(destFile), 128 * 1024).use { out ->
                while (true) {
                    if (isCancelled()) {
                        destFile.delete()
                        throw IllegalStateException("Đã hủy tải xuống")
                    }
                    val end = if (totalBytes > 0) {
                        if (cursor >= totalBytes) break
                        minOf(cursor + chunkSize - 1, totalBytes - 1)
                    } else {
                        cursor + chunkSize - 1
                    }

                    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        CarNetworkHelper.upgradeHttpsConnectionForAndroid6(this)
                        connectTimeout = 10_000
                        readTimeout = 15_000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", userAgent)
                        setRequestProperty("Range", "bytes=$cursor-$end")
                    }

                    try {
                        val code = conn.responseCode
                        if (code !in 200..299) {
                            throw IllegalStateException("HTTP $code khi tải file")
                        }
                        if (totalBytes <= 0L) {
                            val cr = conn.getHeaderField("Content-Range")
                            totalBytes = cr?.substringAfter('/', "")?.trim()?.toLongOrNull()
                                ?: conn.contentLengthLong.takeIf { it > 0 }?.let { cursor + it }
                                ?: -1L
                        }

                        val buf = ByteArray(32 * 1024)
                        var chunkRead = 0L
                        conn.inputStream.use { input ->
                            while (true) {
                                if (isCancelled()) throw IllegalStateException("Đã hủy tải xuống")
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) {
                                    out.write(buf, 0, n)
                                    chunkRead += n
                                    cursor += n
                                    if (totalBytes > 0) {
                                        onProgress(((cursor * 100L) / totalBytes).toInt().coerceIn(0, 100))
                                    }
                                }
                            }
                        }

                        if (chunkRead == 0L) break
                        if (totalBytes > 0 && cursor >= totalBytes) break
                        if (totalBytes <= 0 && chunkRead < chunkSize) break
                    } finally {
                        conn.disconnect()
                    }
                }
                out.flush()
            }
            cursor
        }
    }

    private fun httpPostJson(
        urlStr: String,
        userAgent: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            CarNetworkHelper.upgradeHttpsConnectionForAndroid6(this)
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 18_000
            doOutput = true
            instanceFollowRedirects = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("User-Agent", userAgent)
            for ((k, v) in extraHeaders) {
                setRequestProperty(k, v)
            }
        }
        try {
            val payloadBytes = body.toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(payloadBytes) }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("YouTube HTTP $code")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun pickBestStream(
        videoId: String,
        root: JSONObject,
        ua: String,
        audioOnly: Boolean,
        maxHeight: Int,
        forDownload: Boolean
    ): ResolvedYtStream? {
        val details = root.optJSONObject("videoDetails")
        val title = details?.optString("title").orEmpty().ifBlank { "YouTube" }
        val author = details?.optString("author").orEmpty().ifBlank { "YouTube" }
        val durSec = details?.optString("lengthSeconds")?.toLongOrNull() ?: 0L

        val streaming = root.optJSONObject("streamingData") ?: return null
        val hlsUrl = streaming.optString("hlsManifestUrl", "")

        val list = ArrayList<FmtCandidate>()
        parseFmtArray(streaming.optJSONArray("formats"), isMuxed = true, out = list)
        parseFmtArray(streaming.optJSONArray("adaptiveFormats"), isMuxed = false, out = list)

        val bestAudio = list
            .filter { it.hasAudio && !it.hasVideo }
            .maxByOrNull { f ->
                val aacBonus = if (f.mimeBase == "audio/mp4" || f.codecs.contains("mp4a")) 500_000L else 0L
                aacBonus + f.bitrate.coerceAtMost(192_000L)
            }

        if (audioOnly && bestAudio != null) {
            val kb = (bestAudio.bitrate / 1000L).coerceAtLeast(64L)
            val label = if (bestAudio.mimeBase == "audio/mp4") "M4A ${kb}k" else "Opus ${kb}k"
            return ResolvedYtStream(
                videoId = videoId,
                title = title,
                author = author,
                durationSec = durSec,
                primaryUrl = bestAudio.url,
                secondaryAudioUrl = null,
                mimeType = bestAudio.mimeBase,
                userAgent = ua,
                qualityLabel = label,
                isHls = false,
                isAudioOnly = true
            )
        }

        val isH264Mp4: (FmtCandidate) -> Boolean = { f ->
            !f.codecs.contains("av01") &&
                !f.codecs.contains("vp9") &&
                !f.codecs.contains("vp09") &&
                (f.codecs.contains("avc1") || (f.codecs.isEmpty() && f.mimeBase == "video/mp4"))
        }

        val bestMuxed = list
            .filter { it.hasVideo && it.hasAudio && it.shortEdge <= maxHeight && !it.codecs.contains("av01") }
            .maxByOrNull { f ->
                val h264Bonus = if (f.codecs.contains("avc1")) 1000 else 0
                h264Bonus + f.shortEdge
            }

        val bestMp4Audio = list
            .filter { it.hasAudio && !it.hasVideo && (it.mimeBase == "audio/mp4" || it.codecs.contains("mp4a")) }
            .maxByOrNull { it.bitrate.coerceAtMost(192_000L) }

        val bestAdaptiveVideo = list
            .filter { it.hasVideo && !it.hasAudio && it.shortEdge <= maxHeight && isH264Mp4(it) }
            .maxWithOrNull(compareBy<FmtCandidate> { it.shortEdge }.thenBy { it.bitrate })
            ?: list
                .filter { it.hasVideo && !it.hasAudio && isH264Mp4(it) }
                .minByOrNull { it.shortEdge }

        val pairedAudio = if (forDownload) bestMp4Audio else (bestMp4Audio ?: bestAudio)

        if (bestMuxed != null) {
            val adaptiveH = bestAdaptiveVideo?.shortEdge ?: 0
            if (bestMuxed.shortEdge + 40 >= adaptiveH) {
                return ResolvedYtStream(
                    videoId = videoId,
                    title = title,
                    author = author,
                    durationSec = durSec,
                    primaryUrl = bestMuxed.url,
                    secondaryAudioUrl = null,
                    mimeType = bestMuxed.mimeBase,
                    userAgent = ua,
                    qualityLabel = "${bestMuxed.shortEdge.coerceAtLeast(240)}p MP4",
                    isHls = false,
                    isAudioOnly = audioOnly
                )
            }
        }

        if (bestAdaptiveVideo != null && pairedAudio != null) {
            return ResolvedYtStream(
                videoId = videoId,
                title = title,
                author = author,
                durationSec = durSec,
                primaryUrl = bestAdaptiveVideo.url,
                secondaryAudioUrl = pairedAudio.url,
                mimeType = bestAdaptiveVideo.mimeBase,
                userAgent = ua,
                qualityLabel = "${bestAdaptiveVideo.shortEdge.coerceAtLeast(240)}p H.264",
                isHls = false,
                isAudioOnly = false
            )
        }

        if (bestMuxed != null) {
            return ResolvedYtStream(
                videoId = videoId,
                title = title,
                author = author,
                durationSec = durSec,
                primaryUrl = bestMuxed.url,
                secondaryAudioUrl = null,
                mimeType = bestMuxed.mimeBase,
                userAgent = ua,
                qualityLabel = "${bestMuxed.shortEdge.coerceAtLeast(240)}p MP4",
                isHls = false,
                isAudioOnly = audioOnly
            )
        }

        if (!forDownload && hlsUrl.isNotBlank()) {
            return ResolvedYtStream(
                videoId = videoId,
                title = title,
                author = author,
                durationSec = durSec,
                primaryUrl = hlsUrl,
                secondaryAudioUrl = null,
                mimeType = "application/x-mpegURL",
                userAgent = ua,
                qualityLabel = "HLS Live",
                isHls = true,
                isAudioOnly = audioOnly
            )
        }

        return null
    }

    private fun parseFmtArray(arr: JSONArray?, isMuxed: Boolean, out: MutableList<FmtCandidate>) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val url = f.optString("url", "")
            val mimeRaw = f.optString("mimeType", "")
            if (url.isBlank() || mimeRaw.isBlank()) continue
            val mimeBase = mimeRaw.substringBefore(';').trim()
            val codecs = mimeRaw.substringAfter("codecs=\"", "").substringBefore('"')
            val bitrate = f.optLong("averageBitrate", f.optLong("bitrate", 128_000L))
            val width = f.optInt("width", 0)
            val height = f.optInt("height", 0)
            val shortEdge = if (width > 0 && height > 0) minOf(width, height) else height
            val hasVideo = mimeBase.startsWith("video/") || height > 0
            val hasAudio = mimeBase.startsWith("audio/") || isMuxed || f.has("audioQuality")
            out.add(FmtCandidate(url, mimeBase, codecs, bitrate, shortEdge, hasVideo, hasAudio))
        }
    }

    private fun collectMediaItemsRecursive(
        node: Any?,
        out: MutableList<MediaTrack>,
        seen: MutableSet<String>
    ) {
        when (node) {
            is JSONObject -> {
                for (key in listOf("videoRenderer", "compactVideoRenderer", "playlistVideoRenderer", "gridVideoRenderer")) {
                    node.optJSONObject(key)?.let { vr ->
                        parseVideoObj(vr)?.let { track ->
                            if (seen.add(track.id)) out.add(track)
                        }
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    collectMediaItemsRecursive(node.opt(k), out, seen)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectMediaItemsRecursive(node.opt(i), out, seen)
                }
            }
        }
    }

    private fun parseVideoObj(vr: JSONObject): MediaTrack? {
        val vid = vr.optString("videoId", "")
        if (vid.isBlank()) return null
        val title = extractText(vr.opt("title")).ifBlank { "Video YouTube" }
        val author = extractText(vr.opt("ownerText"))
            .ifBlank { extractText(vr.opt("longBylineText")) }
            .ifBlank { extractText(vr.opt("shortBylineText")) }
            .ifBlank { "YouTube" }
        val views = extractText(vr.opt("shortViewCountText"))
            .ifBlank { extractText(vr.opt("viewCountText")) }
        val sub = if (views.isBlank()) author else "$author · $views"
        val durText = extractText(vr.opt("lengthText")).ifBlank { "LIVE" }
        val isLive = durText == "LIVE" || !vr.has("lengthText")

        return MediaTrack(
            id = "yt_video_$vid",
            title = title,
            subtitle = sub,
            durationText = durText,
            durationSec = parseDurationSec(durText),
            uriOrVideoId = vid,
            thumbnailUrl = "https://i.ytimg.com/vi/$vid/mqdefault.jpg",
            sourceType = SourceType.YOUTUBE_VIDEO,
            storageOrigin = StorageOrigin.YOUTUBE,
            isLive = isLive
        )
    }

    private fun extractText(obj: Any?): String {
        if (obj == null) return ""
        if (obj is String) return obj
        if (obj is JSONObject) {
            val simple = obj.optString("simpleText", "")
            if (simple.isNotEmpty()) return simple
            val runs = obj.optJSONArray("runs")
            if (runs != null) {
                val sb = StringBuilder()
                for (i in 0 until runs.length()) {
                    sb.append(runs.optJSONObject(i)?.optString("text", "").orEmpty())
                }
                return sb.toString()
            }
        }
        return ""
    }

    private fun parseDurationSec(txt: String): Long {
        val parts = txt.trim().split(':').mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60L + parts[1]
            3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
            else -> 0L
        }
    }
}
