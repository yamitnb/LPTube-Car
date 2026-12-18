package com.lptube.car.ui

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
import android.util.LruCache
import android.widget.ImageView
import com.lptube.car.data.MediaTrack
import com.lptube.car.rust.RustBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * CarPlay Daylight Rounded Cover & Thumbnail Loader (matching Demo Concept 1 100%):
 * - Renders vibrant diagonal gradient rounded tiles with crisp bold white labels (MP3, MP4, M4A, FLAC, YT)
 *   for offline files, matching Demo Concept 1's colorful album tiles.
 * - Center-crops and clips YouTube HTTPS thumbnails into true rounded-corner square bitmaps (`ARGB_8888`
 *   alpha corners) so `ImageView` never renders harsh 90-degree sharp corners on Android 6-15!
 */
object ThumbnailLoader {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val cache = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    // Exact vibrant CarPlay Daylight tile gradients from Demo Concept 1
    private val daylightGradients = arrayOf(
        intArrayOf(0xFFFB7185.toInt(), 0xFFE11D48.toInt()), // Rose -> Sport Red
        intArrayOf(0xFFF59E0B.toInt(), 0xFFEA580C.toInt()), // Amber -> Orange
        intArrayOf(0xFF6366F1.toInt(), 0xFF4338CA.toInt()), // Indigo -> Deep Royal
        intArrayOf(0xFF10B981.toInt(), 0xFF047857.toInt()), // Emerald -> Forest
        intArrayOf(0xFF0EA5E9.toInt(), 0xFF0369A1.toInt()), // Sky -> Ocean Blue
        intArrayOf(0xFFEC4899.toInt(), 0xFFBE185D.toInt())  // Pink -> Berry
    )

    fun loadInto(
        imageView: ImageView,
        track: MediaTrack,
        onBitmapReady: ((Bitmap) -> Unit)? = null
    ) {
        (imageView.tag as? Job)?.cancel()
        val cacheKey = track.thumbnailUrl.ifBlank { "tile_${track.id}_${track.badgeLabel}" }

        cache.get(cacheKey)?.let { cached ->
            imageView.setImageBitmap(cached)
            onBitmapReady?.invoke(cached)
            return
        }

        val placeholder = buildDaylightRoundedTile(track.title, track.badgeLabel)
        imageView.setImageBitmap(placeholder)

        if (track.thumbnailUrl.isBlank()) {
            cache.put(cacheKey, placeholder)
            onBitmapReady?.invoke(placeholder)
            return
        }

        val job = scope.launch {
            val bytes = RustBridge.fetchImageBytes(track.thumbnailUrl)
            val roundedThumb = if (bytes != null) {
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

            val finalBmp = roundedThumb ?: placeholder
            cache.put(cacheKey, finalBmp)
            imageView.setImageBitmap(finalBmp)
            onBitmapReady?.invoke(finalBmp)
        }
        imageView.tag = job
    }

    private fun buildDaylightRoundedTile(seedTitle: String, badgeText: String): Bitmap {
        val size = 128
        val radius = 26f
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pair = daylightGradients[abs(seedTitle.hashCode()) % daylightGradients.size]

        val rect = RectF(0f, 0f, size.toFloat(), size.toFloat())
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                pair[0], pair[1],
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(rect, radius, radius, bgPaint)

        val cleanLabel = badgeText.trim().uppercase().take(4).ifBlank { "MP3" }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = if (cleanLabel.length >= 4) 28f else 33f
        }
        val textY = size * 0.5f - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(cleanLabel, size * 0.5f, textY, textPaint)
        return bmp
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
        canvas.drawRoundRect(RectF(0f, 0f, outSize.toFloat(), outSize.toFloat()), cornerRadius, cornerRadius, paint)
        return out
    }
}
