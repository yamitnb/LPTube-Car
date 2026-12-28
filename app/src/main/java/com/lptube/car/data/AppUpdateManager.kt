package com.lptube.car.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.lptube.car.BuildConfig
import com.lptube.car.player.CarNetworkHelper
import com.lptube.car.rust.GitHubReleaseInfo
import com.lptube.car.rust.RustBridge
import com.lptube.car.rust.UpdateApkAsset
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
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

data class AppUpdateCheckResult(
    val currentVersion: String,
    val latestTag: String,
    val releaseName: String,
    val releaseNotes: String,
    val publishedAt: String,
    val htmlUrl: String,
    val selectedAsset: UpdateApkAsset?,
    val selectedAbiLabel: String,
    val isUpdateAvailable: Boolean
)

enum class InstallApkStatus {
    LAUNCHED,
    NEED_UNKNOWN_SOURCES_PERMISSION,
    FAILED
}

data class AppUpdateUiState(
    val isChecking: Boolean = false,
    val isDownloading: Boolean = false,
    val progressPercent: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val updateInfo: AppUpdateCheckResult? = null,
    val downloadedApkPath: String? = null,
    val statusMessage: String = "",
    val errorMessage: String? = null
)

/**
 * In-App OTA Updater powered by GitHub Releases + Rust TLS (`rustls` works reliably even on
 * Android 6.0 API 23 head units with outdated system Root CAs, with automatic Kotlin fallback).
 *
 * - Auto-selects the smallest ABI-specific APK (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`)
 *   with `universal` fallback (~5 MB on 4G).
 * - Uses `FileProvider` on Android 7.0+ (API 24+) and world-readable external cache `file://`
 *   on Android 6.0 (API 23) so PackageInstaller works cleanly on every Android Car Head Unit.
 */
object AppUpdateManager {

    const val GITHUB_REPO_SLUG = "yamitnb/LPTube-Car"
    private const val PREFS_NAME = "lptube_update_prefs"
    private const val KEY_DISMISSED_TAG = "dismissed_update_tag"
    private const val KEY_LAST_CHECK_MS = "last_auto_check_ms"
    private const val AUTO_CHECK_COOLDOWN_MS = 30 * 60 * 1000L // 30 min between auto popups

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloadJob: Job? = null
    private var progressJob: Job? = null
    @Volatile
    private var kotlinDownloadCancelled = false

    private val _state = MutableStateFlow(AppUpdateUiState())
    val state: StateFlow<AppUpdateUiState> = _state.asStateFlow()

    fun cleanupOldUpdateApks(context: Context) {
        scope.launch {
            val dirs = listOfNotNull(
                File(context.cacheDir, "updates"),
                context.externalCacheDir?.let { File(it, "updates") }
            )
            val currentTag = "v${BuildConfig.VERSION_NAME}"
            dirs.forEach { dir ->
                if (!dir.exists()) return@forEach
                dir.listFiles()?.forEach { f ->
                    // Keep only an APK newer than currentVersion if just downloaded; wipe old ones
                    if (f.name.endsWith(".apk", ignoreCase = true) &&
                        (f.name.contains(currentTag, ignoreCase = true) ||
                            System.currentTimeMillis() - f.lastModified() > 24 * 60 * 60 * 1000L)
                    ) {
                        runCatching { f.delete() }
                    }
                }
            }
        }
    }

    fun isVersionDismissed(context: Context, tag: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_DISMISSED_TAG, "") == tag
    }

    fun markVersionDismissed(context: Context, tag: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_DISMISSED_TAG, tag).apply()
    }

    fun shouldRunSilentStartupCheck(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        return System.currentTimeMillis() - last >= AUTO_CHECK_COOLDOWN_MS
    }

    suspend fun checkForUpdate(
        context: Context,
        silent: Boolean = false
    ): Result<AppUpdateCheckResult> = withContext(Dispatchers.IO) {
        if (_state.value.isChecking) {
            _state.value.updateInfo?.let { return@withContext Result.success(it) }
        }
        CarNetworkHelper.ensureInternetNetworkBound(context)
        if (silent) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis())
                .apply()
        }

        _state.update {
            it.copy(
                isChecking = true,
                errorMessage = null,
                statusMessage = "Đang kiểm tra phiên bản mới từ GitHub..."
            )
        }

        val releaseRes = if (RustBridge.isAvailable) {
            val rustRes = RustBridge.checkAppUpdate(GITHUB_REPO_SLUG)
            if (rustRes.isSuccess) rustRes else fetchLatestReleaseKotlin()
        } else {
            fetchLatestReleaseKotlin()
        }

        releaseRes.fold(
            onSuccess = { release ->
                val currentVer = BuildConfig.VERSION_NAME
                val hasNewer = compareVersions(release.tagName, currentVer) > 0
                val (asset, abiLabel) = selectBestApkAsset(release.assets, Build.SUPPORTED_ABIS)

                val result = AppUpdateCheckResult(
                    currentVersion = currentVer,
                    latestTag = release.tagName,
                    releaseName = release.releaseName,
                    releaseNotes = release.notes.ifBlank {
                        "Cải thiện hiệu năng, độ ổn định và tính năng mới cho LPTube Car."
                    },
                    publishedAt = release.publishedAt,
                    htmlUrl = release.htmlUrl,
                    selectedAsset = asset,
                    selectedAbiLabel = abiLabel,
                    isUpdateAvailable = hasNewer && asset != null
                )

                val existingApk = asset?.let { resolveApkTargetFile(context, release.tagName, it.name) }
                    ?.takeIf { it.exists() && it.length() > 512 * 1024 }

                _state.update {
                    it.copy(
                        isChecking = false,
                        updateInfo = result,
                        downloadedApkPath = existingApk?.absolutePath,
                        errorMessage = null,
                        statusMessage = if (result.isUpdateAvailable) {
                            "Có bản mới ${result.latestTag} (${abiLabel})"
                        } else {
                            "Bạn đang dùng phiên bản mới nhất (v$currentVer)"
                        }
                    )
                }
                Result.success(result)
            },
            onFailure = { err ->
                val msg = err.message ?: "Không thể kiểm tra cập nhật lúc này"
                _state.update {
                    it.copy(
                        isChecking = false,
                        errorMessage = if (silent) null else msg,
                        statusMessage = if (silent) "" else msg
                    )
                }
                Result.failure(err)
            }
        )
    }

    fun startDownload(
        context: Context,
        info: AppUpdateCheckResult,
        onReadyToInstall: (File) -> Unit
    ) {
        val asset = info.selectedAsset ?: return
        if (_state.value.isDownloading) return

        val appCtx = context.applicationContext
        val destFile = resolveApkTargetFile(appCtx, info.latestTag, asset.name)

        // If already downloaded & valid, launch installer immediately
        if (destFile.exists() && destFile.length() > 512 * 1024 && isValidApkHeader(destFile)) {
            _state.update {
                it.copy(
                    isDownloading = false,
                    progressPercent = 100,
                    downloadedApkPath = destFile.absolutePath,
                    errorMessage = null,
                    statusMessage = "Đã tải xong ${info.latestTag} · Sẵn sàng cài đặt"
                )
            }
            onReadyToInstall(destFile)
            return
        }

        kotlinDownloadCancelled = false
        downloadJob?.cancel()
        progressJob?.cancel()

        _state.update {
            it.copy(
                isDownloading = true,
                progressPercent = 0,
                downloadedBytes = 0L,
                totalBytes = asset.sizeBytes,
                downloadedApkPath = null,
                errorMessage = null,
                statusMessage = "Đang tải ${asset.name}..."
            )
        }

        downloadJob = scope.launch {
            CarNetworkHelper.ensureInternetNetworkBound(appCtx)
            destFile.parentFile?.mkdirs()
            if (destFile.exists()) runCatching { destFile.delete() }

            val useRust = RustBridge.isAvailable
            if (useRust) {
                progressJob = launch {
                    while (isActive) {
                        val p = RustBridge.getUpdateDownloadProgress()
                        val total = if (p.totalBytes > 0L) p.totalBytes else asset.sizeBytes
                        val pct = if (total > 0L) {
                            ((p.downloadedBytes * 100L) / total).toInt().coerceIn(0, 99)
                        } else {
                            p.percent.coerceIn(0, 99)
                        }
                        _state.update {
                            it.copy(
                                progressPercent = pct,
                                downloadedBytes = p.downloadedBytes,
                                totalBytes = total,
                                statusMessage = "Đang tải ${info.latestTag} · $pct%"
                            )
                        }
                        delay(250L)
                    }
                }
            }

            val dlResult = if (useRust) {
                val rustDl = RustBridge.downloadAppUpdate(asset.downloadUrl, destFile.absolutePath)
                progressJob?.cancel()
                if (rustDl.isSuccess || kotlinDownloadCancelled) {
                    rustDl
                } else {
                    downloadApkKotlinFallback(asset.downloadUrl, destFile, asset.sizeBytes, info.latestTag)
                }
            } else {
                downloadApkKotlinFallback(asset.downloadUrl, destFile, asset.sizeBytes, info.latestTag)
            }

            dlResult.fold(
                onSuccess = { bytes ->
                    _state.update {
                        it.copy(
                            isDownloading = false,
                            progressPercent = 100,
                            downloadedBytes = bytes,
                            totalBytes = bytes.coerceAtLeast(asset.sizeBytes),
                            downloadedApkPath = destFile.absolutePath,
                            errorMessage = null,
                            statusMessage = "Tải hoàn tất (${formatMegabytes(bytes)}) · Đang mở cài đặt..."
                        )
                    }
                    withContext(Dispatchers.Main) {
                        onReadyToInstall(destFile)
                    }
                },
                onFailure = { err ->
                    runCatching { if (destFile.exists()) destFile.delete() }
                    _state.update {
                        it.copy(
                            isDownloading = false,
                            progressPercent = 0,
                            errorMessage = err.message ?: "Tải bản cập nhật thất bại",
                            statusMessage = err.message ?: "Tải bản cập nhật thất bại"
                        )
                    }
                }
            )
        }
    }

    fun cancelDownload() {
        kotlinDownloadCancelled = true
        RustBridge.cancelAppUpdateDownload()
        progressJob?.cancel()
        downloadJob?.cancel()
        _state.update {
            it.copy(
                isDownloading = false,
                progressPercent = 0,
                statusMessage = "Đã hủy tải bản cập nhật"
            )
        }
    }

    fun installDownloadedApk(context: Context, apkFile: File): InstallApkStatus {
        if (!apkFile.exists() || apkFile.length() < 512 * 1024) {
            return InstallApkStatus.FAILED
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val canInstall = runCatching { context.packageManager.canRequestPackageInstalls() }
                .getOrDefault(true)
            if (!canInstall) {
                return InstallApkStatus.NEED_UNKNOWN_SOURCES_PERMISSION
            }
        }

        val apkUri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
        } else {
            // Android 6.0 (API 23): PackageInstaller reads file:// from externalCacheDir cleanly
            apkFile.setReadable(true, false)
            Uri.fromFile(apkFile)
        }

        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        return if (runCatching { context.startActivity(installIntent) }.isSuccess) {
            InstallApkStatus.LAUNCHED
        } else {
            @Suppress("DEPRECATION")
            val fallback = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                data = apkUri
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (runCatching { context.startActivity(fallback) }.isSuccess) {
                InstallApkStatus.LAUNCHED
            } else {
                InstallApkStatus.FAILED
            }
        }
    }

    fun openUnknownSourcesPermissionSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(intent) }.isSuccess) return true
        }
        val securityIntent = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(securityIntent) }.isSuccess
    }

    fun selectBestApkAsset(
        assets: List<UpdateApkAsset>,
        supportedAbis: Array<String>
    ): Pair<UpdateApkAsset?, String> {
        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        if (apks.isEmpty()) return null to "N/A"

        for (abi in supportedAbis) {
            val lowerAbi = abi.lowercase(Locale.ROOT)
            val matched = when (lowerAbi) {
                "arm64-v8a" -> apks.firstOrNull { it.name.contains("arm64-v8a", ignoreCase = true) }
                "armeabi-v7a" -> apks.firstOrNull { it.name.contains("armeabi-v7a", ignoreCase = true) }
                "x86_64" -> apks.firstOrNull { it.name.contains("x86_64", ignoreCase = true) }
                "x86" -> apks.firstOrNull {
                    it.name.contains("x86", ignoreCase = true) && !it.name.contains("x86_64", ignoreCase = true)
                }
                else -> null
            }
            if (matched != null) {
                return matched to lowerAbi
            }
        }

        val universal = apks.firstOrNull { it.name.contains("universal", ignoreCase = true) }
        return if (universal != null) {
            universal to "universal"
        } else {
            apks.first() to "apk"
        }
    }

    /**
     * Compares semantic version tags such as `"v1.10.0"` vs `"1.9.0"`.
     * Returns `> 0` if `latest` is newer than `current`.
     */
    fun compareVersions(latest: String, current: String): Int {
        val a = parseVersionParts(latest)
        val b = parseVersionParts(current)
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
        if (cleaned.isEmpty()) return listOf(0)
        return cleaned.split('.').map { seg ->
            seg.filter { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    fun formatMegabytes(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        return String.format(Locale.US, "%.2f MB", bytes.toDouble() / (1024.0 * 1024.0))
    }

    private fun resolveApkTargetFile(context: Context, tagName: String, assetName: String): File {
        // Android 6.0 (API 23) needs externalCacheDir so system PackageInstaller can read file:// URI.
        val baseCache = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            context.externalCacheDir ?: context.cacheDir
        } else {
            context.cacheDir
        }
        val safeTag = tagName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val safeAsset = assetName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(File(baseCache, "updates"), "${safeTag}_${safeAsset}")
    }

    private fun isValidApkHeader(file: File): Boolean = runCatching {
        file.inputStream().use { inp ->
            val hdr = ByteArray(4)
            inp.read(hdr) == 4 &&
                hdr[0] == 0x50.toByte() &&
                hdr[1] == 0x4B.toByte() &&
                hdr[2] == 0x03.toByte() &&
                hdr[3] == 0x04.toByte()
        }
    }.getOrDefault(false)

    private fun fetchLatestReleaseKotlin(): Result<GitHubReleaseInfo> = runCatching {
        val conn = (URL("https://api.github.com/repos/$GITHUB_REPO_SLUG/releases/latest")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", "LPTubeCar-Updater/1.0")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("GitHub trả về mã lỗi HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim()
            if (tag.isEmpty()) throw IllegalStateException("Không tìm thấy phiên bản mới trên GitHub")
            val assetsArr = json.optJSONArray("assets")
            val assets = ArrayList<UpdateApkAsset>()
            if (assetsArr != null) {
                for (i in 0 until assetsArr.length()) {
                    val a = assetsArr.optJSONObject(i) ?: continue
                    val name = a.optString("name", "").trim()
                    val dlUrl = a.optString("browser_download_url", "").trim()
                    if (name.isNotEmpty() && dlUrl.isNotEmpty()) {
                        assets.add(UpdateApkAsset(name, dlUrl, a.optLong("size", 0L)))
                    }
                }
            }
            GitHubReleaseInfo(
                tagName = tag,
                releaseName = json.optString("name", "LPTube Car $tag").trim(),
                notes = json.optString("body", "").trim(),
                publishedAt = json.optString("published_at", "").trim(),
                htmlUrl = json.optString("html_url", "").trim(),
                assets = assets
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadApkKotlinFallback(
        urlStr: String,
        destFile: File,
        expectedBytes: Long,
        tagLabel: String
    ): Result<Long> = runCatching {
        var currentUrl = urlStr
        var redirects = 0
        var conn: HttpURLConnection
        while (true) {
            conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 10_000
                readTimeout = 25_000
                setRequestProperty("User-Agent", "LPTubeCar-Updater/1.0")
            }
            val code = conn.responseCode
            if (code in 301..308 && redirects < 6) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Chuyển hướng tải APK không hợp lệ")
                currentUrl = loc
                redirects++
            } else {
                break
            }
        }

        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("Lỗi HTTP ${conn.responseCode} khi tải file APK")
            }
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: expectedBytes
            var downloaded = 0L
            val buf = ByteArray(64 * 1024)
            BufferedInputStream(conn.inputStream).use { inp ->
                FileOutputStream(destFile).use { out ->
                    while (true) {
                        if (kotlinDownloadCancelled) {
                            throw IllegalStateException("Đã hủy tải bản cập nhật")
                        }
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val pct = if (total > 0L) {
                            ((downloaded * 100L) / total).toInt().coerceIn(0, 99)
                        } else {
                            0
                        }
                        _state.update {
                            it.copy(
                                progressPercent = pct,
                                downloadedBytes = downloaded,
                                totalBytes = total,
                                statusMessage = "Đang tải $tagLabel · $pct%"
                            )
                        }
                    }
                    out.flush()
                }
            }
            if (downloaded < 512 * 1024 || !isValidApkHeader(destFile)) {
                throw IllegalStateException("Tệp APK tải về không hợp lệ hoặc bị gián đoạn")
            }
            downloaded
        } finally {
            conn.disconnect()
        }
    }
}
