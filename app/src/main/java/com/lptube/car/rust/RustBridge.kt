package com.lptube.car.rust

import android.content.Context
import com.lptube.car.data.MediaTrack
import com.lptube.car.data.SourceType
import com.lptube.car.data.StorageOrigin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.nio.ByteBuffer

data class GoogleAuthStatus(
    val signedIn: Boolean,
    val status: String,
    val accountName: String,
    val accountEmail: String,
    val accountAvatarUrl: String = "",
    val message: String
)

data class GoogleDeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val expiresIn: Int,
    val intervalSec: Int,
    val qrSize: Int,
    val qrBits: String
)

data class ResolvedYtStream(
    val videoId: String,
    val title: String,
    val author: String,
    val durationSec: Long,
    val primaryUrl: String,
    val secondaryAudioUrl: String?,
    val mimeType: String,
    val userAgent: String,
    val qualityLabel: String,
    val isHls: Boolean,
    val isAudioOnly: Boolean
)

data class NativeStreamHandle(
    val handle: Long,
    val remainingLength: Long
)

data class NativeDownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val percent: Int
)

data class UpdateApkAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long
)

data class GitHubReleaseInfo(
    val tagName: String,
    val releaseName: String,
    val notes: String,
    val publishedAt: String,
    val htmlUrl: String,
    val assets: List<UpdateApkAsset>
)

object RustBridge {
    @Volatile
    private var libraryLoaded = false

    @Volatile
    private var initialized = false

    var loadErrorMessage: String? = null
        private set

    private fun loadLibraryIfNeeded(): Boolean {
        if (libraryLoaded) return true
        synchronized(this) {
            if (libraryLoaded) return true
            return try {
                System.loadLibrary("lptube_core")
                libraryLoaded = true
                true
            } catch (t: Throwable) {
                loadErrorMessage = t.message ?: "Không thể nạp thư viện liblptube_core.so"
                false
            }
        }
    }

    fun ensureInitialized(context: Context): Boolean {
        if (initialized) return true
        if (!loadLibraryIfNeeded()) return false
        synchronized(this) {
            if (initialized) return true
            return try {
                val raw = jniInit(context.filesDir.absolutePath)
                val root = JSONObject(raw)
                if (root.optBoolean("ok", false)) {
                    initialized = true
                    true
                } else {
                    loadErrorMessage = root.optString("error", "Không thể khởi tạo Rust Core")
                    false
                }
            } catch (t: Throwable) {
                loadErrorMessage = t.message
                false
            }
        }
    }

    val isAvailable: Boolean
        get() = initialized

    // ========================================================================
    // Coroutine Safe API Wrappers
    // ========================================================================

    suspend fun getAuthStatus(): Result<GoogleAuthStatus> = withContext(Dispatchers.IO) {
        if (!initialized) return@withContext Result.failure(IllegalStateException(notReadyMsg()))
        parseEnvelope(jniGetAuthStatus()) { data -> parseAuthStatus(data) }
    }

    suspend fun setCustomOAuth(clientId: String, clientSecret: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            if (!initialized) return@withContext Result.failure(IllegalStateException(notReadyMsg()))
            parseEnvelope(jniSetCustomOAuth(clientId, clientSecret)) { true }
        }

    suspend fun startGoogleLogin(): Result<GoogleDeviceCode> = withContext(Dispatchers.IO) {
        if (!initialized) return@withContext Result.failure(IllegalStateException(notReadyMsg()))
        parseEnvelope(jniStartGoogleLogin()) { d ->
            GoogleDeviceCode(
                deviceCode = d.getString("deviceCode"),
                userCode = d.getString("userCode"),
                verificationUrl = d.optString("verificationUrl", "https://www.google.com/device"),
                expiresIn = d.optInt("expiresIn", 900),
                intervalSec = d.optInt("interval", 5).coerceAtLeast(3),
                qrSize = d.getInt("qrSize"),
                qrBits = d.getString("qrBits")
            )
        }
    }

    suspend fun pollGoogleLogin(deviceCode: String): Result<GoogleAuthStatus> =
        withContext(Dispatchers.IO) {
            if (!initialized) return@withContext Result.failure(IllegalStateException(notReadyMsg()))
            parseEnvelope(jniPollGoogleLogin(deviceCode)) { data -> parseAuthStatus(data) }
        }

    suspend fun logoutGoogle(): Result<GoogleAuthStatus> = withContext(Dispatchers.IO) {
        if (!initialized) return@withContext Result.failure(IllegalStateException(notReadyMsg()))
        parseEnvelope(jniLogoutGoogle()) { data -> parseAuthStatus(data) }
    }

    suspend fun searchYouTube(query: String): Result<List<MediaTrack>> =
        withContext(Dispatchers.IO) {
            if (initialized) {
                val rustRes = parseArrayEnvelope(jniSearchYouTube(query))
                if (rustRes.isSuccess && rustRes.getOrNull()?.isNotEmpty() == true) {
                    return@withContext rustRes
                }
                // Automatic fallback to Android Java network stack (e.g. dual Wi-Fi Dashcam + 4G SIM routing)
                val ktRes = KotlinYouTubeFallback.searchYouTube(query)
                if (ktRes.isSuccess) return@withContext ktRes
                return@withContext rustRes
            }
            KotlinYouTubeFallback.searchYouTube(query)
        }

    suspend fun fetchYouTubeFeed(feedKind: String): Result<List<MediaTrack>> =
        withContext(Dispatchers.IO) {
            if (initialized) {
                val rustRes = parseArrayEnvelope(jniFetchYouTubeFeed(feedKind))
                if (rustRes.isSuccess && rustRes.getOrNull()?.isNotEmpty() == true) {
                    return@withContext rustRes
                }
                if (feedKind == "home") {
                    val ktRes = KotlinYouTubeFallback.fetchHomeFeed()
                    if (ktRes.isSuccess) return@withContext ktRes
                } else if (!feedKind.startsWith("playlist:") &&
                    feedKind != "subscriptions" &&
                    feedKind != "playlists" &&
                    feedKind != "liked" &&
                    feedKind != "history"
                ) {
                    val ktRes = KotlinYouTubeFallback.searchYouTube(feedKind)
                    if (ktRes.isSuccess) return@withContext ktRes
                }
                return@withContext rustRes
            }
            if (feedKind == "home") {
                KotlinYouTubeFallback.fetchHomeFeed()
            } else {
                Result.failure(IllegalStateException(notReadyMsg()))
            }
        }

    suspend fun resolveStream(
        videoId: String,
        audioOnly: Boolean,
        maxHeight: Int
    ): Result<ResolvedYtStream> = withContext(Dispatchers.IO) {
        if (initialized) {
            val rustRes = parseEnvelope(jniResolveStream(videoId, audioOnly, maxHeight)) { d ->
                val secUrl = d.optString("secondaryAudioUrl", "")
                ResolvedYtStream(
                    videoId = d.optString("videoId", videoId),
                    title = d.optString("title", "YouTube"),
                    author = d.optString("author", "YouTube"),
                    durationSec = d.optLong("durationSec", 0L),
                    primaryUrl = d.getString("primaryUrl"),
                    secondaryAudioUrl = secUrl.takeIf { it.isNotBlank() && it != "null" },
                    mimeType = d.optString("mimeType", "audio/mp4"),
                    userAgent = d.optString("userAgent", "Mozilla/5.0"),
                    qualityLabel = d.optString("qualityLabel", "YT"),
                    isHls = d.optBoolean("isHls", false),
                    isAudioOnly = d.optBoolean("isAudioOnly", audioOnly)
                )
            }
            if (rustRes.isSuccess) return@withContext rustRes
            val ktRes = KotlinYouTubeFallback.resolveStream(videoId, audioOnly, maxHeight, forDownload = false)
            if (ktRes.isSuccess) return@withContext ktRes
            return@withContext rustRes
        }
        KotlinYouTubeFallback.resolveStream(videoId, audioOnly, maxHeight, forDownload = false)
    }

    suspend fun resolveDownloadStream(
        videoId: String,
        audioOnly: Boolean,
        maxHeight: Int
    ): Result<ResolvedYtStream> = withContext(Dispatchers.IO) {
        if (initialized) {
            val rustRes = parseEnvelope(jniResolveDownloadStream(videoId, audioOnly, maxHeight)) { d ->
                val secUrl = d.optString("secondaryAudioUrl", "")
                ResolvedYtStream(
                    videoId = d.optString("videoId", videoId),
                    title = d.optString("title", "YouTube"),
                    author = d.optString("author", "YouTube"),
                    durationSec = d.optLong("durationSec", 0L),
                    primaryUrl = d.getString("primaryUrl"),
                    secondaryAudioUrl = secUrl.takeIf { it.isNotBlank() && it != "null" },
                    mimeType = d.optString("mimeType", "audio/mp4"),
                    userAgent = d.optString("userAgent", "Mozilla/5.0"),
                    qualityLabel = d.optString("qualityLabel", "YT"),
                    isHls = d.optBoolean("isHls", false),
                    isAudioOnly = d.optBoolean("isAudioOnly", audioOnly)
                )
            }
            if (rustRes.isSuccess) return@withContext rustRes
            val ktRes = KotlinYouTubeFallback.resolveStream(videoId, audioOnly, maxHeight, forDownload = true)
            if (ktRes.isSuccess) return@withContext ktRes
            return@withContext rustRes
        }
        KotlinYouTubeFallback.resolveStream(videoId, audioOnly, maxHeight, forDownload = true)
    }

    suspend fun downloadToFile(
        url: String,
        userAgent: String,
        destPath: String,
        resetProgress: Boolean
    ): Result<Long> = withContext(Dispatchers.IO) {
        if (!initialized) return@withContext Result.failure(IllegalStateException(notReadyMsg()))
        parseEnvelope(jniDownloadToFile(url, userAgent, destPath, resetProgress)) { d ->
            d.optLong("bytes", 0L)
        }
    }

    fun getDownloadProgress(): NativeDownloadProgress {
        if (!initialized) return NativeDownloadProgress(0L, 0L, 0)
        return parseEnvelope(jniGetDownloadProgress()) { d ->
            NativeDownloadProgress(
                downloadedBytes = d.optLong("downloadedBytes", 0L),
                totalBytes = d.optLong("totalBytes", 0L),
                percent = d.optInt("percent", 0)
            )
        }.getOrDefault(NativeDownloadProgress(0L, 0L, 0))
    }

    fun cancelActiveDownload() {
        if (initialized) {
            jniCancelDownload()
        }
    }

    suspend fun checkAppUpdate(repoSlug: String): Result<GitHubReleaseInfo> =
        withContext(Dispatchers.IO) {
            if (!initialized) return@withContext Result.failure(IllegalStateException(notReadyMsg()))
            parseEnvelope(jniCheckAppUpdate(repoSlug)) { d ->
                val assetsArr = d.optJSONArray("assets")
                val assets = ArrayList<UpdateApkAsset>()
                if (assetsArr != null) {
                    for (i in 0 until assetsArr.length()) {
                        val a = assetsArr.optJSONObject(i) ?: continue
                        val name = a.optString("name", "")
                        val url = a.optString("downloadUrl", "")
                        if (name.isNotBlank() && url.isNotBlank()) {
                            assets.add(
                                UpdateApkAsset(
                                    name = name,
                                    downloadUrl = url,
                                    sizeBytes = a.optLong("size", 0L)
                                )
                            )
                        }
                    }
                }
                GitHubReleaseInfo(
                    tagName = d.optString("tagName", ""),
                    releaseName = d.optString("releaseName", ""),
                    notes = d.optString("notes", ""),
                    publishedAt = d.optString("publishedAt", ""),
                    htmlUrl = d.optString("htmlUrl", ""),
                    assets = assets
                )
            }
        }

    suspend fun downloadAppUpdate(url: String, destPath: String): Result<Long> =
        withContext(Dispatchers.IO) {
            if (!initialized) return@withContext Result.failure(IllegalStateException(notReadyMsg()))
            parseEnvelope(jniDownloadAppUpdate(url, destPath)) { d ->
                d.optLong("bytes", 0L)
            }
        }

    fun getUpdateDownloadProgress(): NativeDownloadProgress {
        if (!initialized) return NativeDownloadProgress(0L, 0L, 0)
        return parseEnvelope(jniGetUpdateProgress()) { d ->
            NativeDownloadProgress(
                downloadedBytes = d.optLong("downloadedBytes", 0L),
                totalBytes = d.optLong("totalBytes", 0L),
                percent = d.optInt("percent", 0)
            )
        }.getOrDefault(NativeDownloadProgress(0L, 0L, 0))
    }

    fun cancelAppUpdateDownload() {
        if (initialized) {
            jniCancelAppUpdate()
        }
    }

    fun openNativeStream(
        url: String,
        userAgent: String,
        startOffset: Long,
        requestedLength: Long
    ): NativeStreamHandle {
        check(initialized) { notReadyMsg() }
        val res = parseEnvelope(jniStreamOpen(url, userAgent, startOffset, requestedLength)) { d ->
            NativeStreamHandle(
                handle = d.getLong("handle"),
                remainingLength = d.getLong("length")
            )
        }
        return res.getOrThrow()
    }

    fun readNativeStream(handle: Long, directBuf: ByteBuffer, offset: Int, length: Int): Int {
        if (!initialized) return -2
        return jniStreamReadDirect(handle, directBuf, offset, length)
    }

    fun closeNativeStream(handle: Long) {
        if (initialized && handle > 0L) {
            jniStreamClose(handle)
        }
    }

    suspend fun fetchImageBytes(url: String): ByteArray? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        if (initialized) {
            val rustBytes = runCatching { jniFetchBytes(url) }.getOrNull()?.takeIf { it.isNotEmpty() }
            if (rustBytes != null) return@withContext rustBytes
        }
        KotlinYouTubeFallback.fetchBytes(url)
    }

    private fun notReadyMsg(): String =
        loadErrorMessage ?: "Lõi Rust chưa sẵn sàng trên thiết bị này"

    private fun parseAuthStatus(d: JSONObject): GoogleAuthStatus = GoogleAuthStatus(
        signedIn = d.optBoolean("signedIn", false),
        status = d.optString("status", "signed_out"),
        accountName = d.optString("accountName", ""),
        accountEmail = d.optString("accountEmail", ""),
        accountAvatarUrl = d.optString("accountAvatarUrl", ""),
        message = d.optString("message", "")
    )

    private inline fun <T> parseEnvelope(raw: String, mapper: (JSONObject) -> T): Result<T> =
        runCatching {
            val root = JSONObject(raw)
            if (!root.optBoolean("ok", false)) {
                throw IllegalStateException(root.optString("error", "Lỗi không xác định từ Rust"))
            }
            mapper(root.getJSONObject("data"))
        }

    private fun parseArrayEnvelope(raw: String): Result<List<MediaTrack>> = runCatching {
        val root = JSONObject(raw)
        if (!root.optBoolean("ok", false)) {
            throw IllegalStateException(root.optString("error", "Lỗi tải dữ liệu YouTube"))
        }
        val arr = root.getJSONArray("data")
        val list = ArrayList<MediaTrack>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val itemType = item.optString("itemType", "video")
            val id = item.optString("id")
            if (id.isBlank()) continue
            list.add(
                MediaTrack(
                    id = "yt_${itemType}_$id",
                    title = item.optString("title", "YouTube"),
                    subtitle = item.optString("subtitle", "YouTube"),
                    durationText = item.optString("durationText", "YT"),
                    durationSec = item.optLong("durationSec", 0L),
                    uriOrVideoId = id,
                    thumbnailUrl = item.optString("thumbnailUrl", ""),
                    sourceType = if (itemType == "playlist") {
                        SourceType.YOUTUBE_PLAYLIST
                    } else {
                        SourceType.YOUTUBE_VIDEO
                    },
                    storageOrigin = StorageOrigin.YOUTUBE,
                    isLive = item.optBoolean("isLive", false)
                )
            )
        }
        list
    }

    // ========================================================================
    // Native JNI bindings implemented in rust/src/lib.rs
    // ========================================================================
    @JvmStatic
    private external fun jniInit(storageDir: String): String

    @JvmStatic
    private external fun jniGetAuthStatus(): String

    @JvmStatic
    private external fun jniSetCustomOAuth(clientId: String, clientSecret: String): String

    @JvmStatic
    private external fun jniStartGoogleLogin(): String

    @JvmStatic
    private external fun jniPollGoogleLogin(deviceCode: String): String

    @JvmStatic
    private external fun jniLogoutGoogle(): String

    @JvmStatic
    private external fun jniSearchYouTube(query: String): String

    @JvmStatic
    private external fun jniFetchYouTubeFeed(feedKind: String): String

    @JvmStatic
    private external fun jniResolveStream(videoId: String, audioOnly: Boolean, maxHeight: Int): String

    @JvmStatic
    private external fun jniStreamOpen(
        url: String,
        userAgent: String,
        startOffset: Long,
        requestedLength: Long
    ): String

    @JvmStatic
    private external fun jniStreamReadDirect(
        handle: Long,
        directBuf: ByteBuffer,
        offset: Int,
        length: Int
    ): Int

    @JvmStatic
    private external fun jniStreamClose(handle: Long)

    @JvmStatic
    private external fun jniResolveDownloadStream(
        videoId: String,
        audioOnly: Boolean,
        maxHeight: Int
    ): String

    @JvmStatic
    private external fun jniDownloadToFile(
        url: String,
        userAgent: String,
        destPath: String,
        resetProgress: Boolean
    ): String

    @JvmStatic
    private external fun jniGetDownloadProgress(): String

    @JvmStatic
    private external fun jniCancelDownload()

    @JvmStatic
    private external fun jniCheckAppUpdate(repoSlug: String): String

    @JvmStatic
    private external fun jniDownloadAppUpdate(url: String, destPath: String): String

    @JvmStatic
    private external fun jniGetUpdateProgress(): String

    @JvmStatic
    private external fun jniCancelAppUpdate()

    @JvmStatic
    private external fun jniFetchBytes(url: String): ByteArray?
}
