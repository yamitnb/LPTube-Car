package com.lptube.car.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import android.widget.ImageView
import com.lptube.car.R
import com.lptube.car.data.MediaTrack
import com.lptube.car.data.SourceType
import com.lptube.car.rust.RustBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * LPTube Car Artwork & App-Logo Fallback Loader:
 * - For YouTube tracks: downloads the video's real thumbnail and crops it into a crisp rounded square.
 * - For Offline MP3/M4A/FLAC/MP4 files: extracts real embedded ID3 album art (`embeddedPicture`) or
 *   a video preview frame (`getFrameAtTime`) asynchronously on `Dispatchers.IO`.
 * - Whenever a track has NO image (or while loading / on idle welcome state): displays the official
 *   LP Brand App Logo (`ic_brand_mascot`) cleanly rounded!
 */
object ThumbnailLoader {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    @Volatile
    private var appLogoBitmap: Bitmap? = null

    fun getAppLogoRounded(context: Context): Bitmap {
        appLogoBitmap?.let { if (!it.isRecycled) return it }
        val decoded = BitmapFactory.decodeResource(context.resources, R.drawable.ic_brand_mascot)
            ?: BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher)
        val rounded = if (decoded != null) {
            val out = createRoundedSquareBitmap(decoded, outSize = 144, cornerRadius = 28f)
            if (out !== decoded) decoded.recycle()
            out
        } else {
            Bitmap.createBitmap(144, 144, Bitmap.Config.ARGB_8888)
        }
        appLogoBitmap = rounded
        return rounded
    }

    fun loadAppLogoInto(imageView: ImageView) {
        (imageView.tag as? Job)?.cancel()
        imageView.setImageBitmap(getAppLogoRounded(imageView.context))
    }

    /**
     * Loads the signed-in Google account's profile photo into a crisp circular bitmap.
     * Falls back immediately to an LP Brand Gradient circular initials avatar if offline or URL empty.
     */
    fun loadCircularAvatar(
        imageView: ImageView,
        avatarUrl: String,
        accountName: String
    ) {
        (imageView.tag as? Job)?.cancel()
        val fallbackCircle = buildCircularInitialsAvatar(accountName)
        if (avatarUrl.isBlank()) {
            imageView.clearColorFilter()
            imageView.setImageBitmap(fallbackCircle)
            return
        }

        val cacheKey = "avatar_circle_$avatarUrl"
        cache.get(cacheKey)?.let { cached ->
            imageView.clearColorFilter()
            imageView.setImageBitmap(cached)
            return
        }

        imageView.clearColorFilter()
        imageView.setImageBitmap(fallbackCircle)

        val job = scope.launch {
            val bytes = RustBridge.fetchImageBytes(avatarUrl)
            val circleBmp = if (bytes != null) {
                withContext(Dispatchers.Default) {
                    val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (raw != null) {
                        val out = createCircularBitmap(raw, outSize = 128)
                        if (out !== raw) raw.recycle()
                        out
                    } else {
                        null
                    }
                }
            } else {
                null
            }
            val finalBmp = circleBmp ?: fallbackCircle
            cache.put(cacheKey, finalBmp)
            imageView.clearColorFilter()
            imageView.setImageBitmap(finalBmp)
        }
        imageView.tag = job
    }

    private fun buildCircularInitialsAvatar(accountName: String): Bitmap {
        val size = 128
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                intArrayOf(0xFF14D8C4.toInt(), 0xFF3B82F6.toInt(), 0xFFA855F7.toInt()),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(size * 0.5f, size * 0.5f, size * 0.5f, bgPaint)

        val initial = accountName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "G"
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 56f
        }
        val textY = size * 0.5f - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(initial, size * 0.5f, textY, textPaint)
        return bmp
    }

    private fun createCircularBitmap(src: Bitmap, outSize: Int): Bitmap {
        val out = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val scale: Float
        val dx: Float
        val dy: Float
        if (src.width > src.height) {
            scale = outSize.toFloat() / src.height.toFloat()
            dx = (outSize - src.width * scale) * 0.5f
            dy = 0f
        } else {
            scale = outSize.toFloat() / src.width.toFloat()
            dx = 0f
            dy = (outSize - src.height * scale) * 0.5f
        }
        val shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        shader.setLocalMatrix(matrix)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader }
        canvas.drawCircle(outSize * 0.5f, outSize * 0.5f, outSize * 0.5f, paint)
        return out
    }

    fun loadInto(
        imageView: ImageView,
        track: MediaTrack,
        onBitmapReady: ((Bitmap) -> Unit)? = null
    ) {
        (imageView.tag as? Job)?.cancel()
        val appContext = imageView.context.applicationContext
        val fallbackLogo = getAppLogoRounded(appContext)

        val cacheKey = when {
            track.thumbnailUrl.isNotBlank() -> "url_${track.thumbnailUrl}"
            track.sourceType == SourceType.LOCAL_AUDIO || track.sourceType == SourceType.LOCAL_VIDEO ->
                "local_${track.uriOrVideoId}"
            else -> "logo_only"
        }

        if (cacheKey == "logo_only") {
            imageView.setImageBitmap(fallbackLogo)
            onBitmapReady?.invoke(fallbackLogo)
            return
        }

        cache.get(cacheKey)?.let { cached ->
            imageView.setImageBitmap(cached)
            onBitmapReady?.invoke(cached)
            return
        }

        // Show official LP App Logo cleanly while extracting/fetching real track artwork
        imageView.setImageBitmap(fallbackLogo)

        val job = scope.launch {
            val resolved: Bitmap? = when {
                track.thumbnailUrl.isNotBlank() -> {
                    val bytes = RustBridge.fetchImageBytes(track.thumbnailUrl)
                    if (bytes != null) {
                        withContext(Dispatchers.Default) {
                            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (raw != null) {
                                val out = createRoundedSquareBitmap(raw, outSize = 144, cornerRadius = 28f)
                                if (out !== raw) raw.recycle()
                                out
                            } else {
                                null
                            }
                        }
                    } else {
                        null
                    }
                }
                track.sourceType == SourceType.LOCAL_AUDIO || track.sourceType == SourceType.LOCAL_VIDEO -> {
                    withContext(Dispatchers.IO) {
                        extractLocalArtworkRounded(appContext, track)
                    }
                }
                else -> null
            }

            val finalBmp = resolved ?: fallbackLogo
            cache.put(cacheKey, finalBmp)
            imageView.setImageBitmap(finalBmp)
            onBitmapReady?.invoke(finalBmp)
        }
        imageView.tag = job
    }

    private fun extractLocalArtworkRounded(context: Context, track: MediaTrack): Bitmap? {
        val src = track.uriOrVideoId.trim()
        if (src.isEmpty()) return null
        val retriever = MediaMetadataRetriever()
        return try {
            if (src.startsWith("content://") || src.startsWith("file://")) {
                retriever.setDataSource(context, Uri.parse(src))
            } else {
                retriever.setDataSource(src)
            }
            val rawBmp: Bitmap? = if (track.sourceType == SourceType.LOCAL_VIDEO) {
                retriever.embeddedPicture?.let { pic ->
                    BitmapFactory.decodeByteArray(pic, 0, pic.size)
                } ?: retriever.getFrameAtTime(1_500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } else {
                retriever.embeddedPicture?.let { pic ->
                    BitmapFactory.decodeByteArray(pic, 0, pic.size)
                }
            }
            if (rawBmp != null) {
                val out = createRoundedSquareBitmap(rawBmp, outSize = 144, cornerRadius = 28f)
                if (out !== rawBmp) rawBmp.recycle()
                out
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun createRoundedSquareBitmap(src: Bitmap, outSize: Int, cornerRadius: Float): Bitmap {
        val out = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val scale: Float
        val dx: Float
        val dy: Float
        if (src.width > src.height) {
            scale = outSize.toFloat() / src.height.toFloat()
            dx = (outSize - src.width * scale) * 0.5f
            dy = 0f
        } else {
            scale = outSize.toFloat() / src.width.toFloat()
            dx = 0f
            dy = (outSize - src.height * scale) * 0.5f
        }

        val shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        shader.setLocalMatrix(matrix)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.shader = shader
        }
        canvas.drawRoundRect(
            RectF(0f, 0f, outSize.toFloat(), outSize.toFloat()),
            cornerRadius,
            cornerRadius,
            paint
        )
        return out
    }
}
