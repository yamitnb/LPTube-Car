package com.lptube.car.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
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
 * Ultra-lightweight Thumbnail & Procedural Cover Art Manager:
 * - Fetches HTTPS YouTube thumbnails through Rust `rustls` (works on Android 6.0 with expired CAs).
 * - Decodes using `RGB_565` (50% less RAM than ARGB_8888).
 * - Generates sleek Sport Red / Obsidian gradient cover art for offline MP3/MP4 files.
 */
object ThumbnailLoader {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // Capped at 5 MB RAM so 1 GB Android 6 car head units never suffer OOM
    private val cache = object : LruCache<String, Bitmap>(5 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val palettePairs = arrayOf(
        intArrayOf(0xFFF43F5E.toInt(), 0xFF4C0519.toInt()), // Sport Red -> Crimson Deep
        intArrayOf(0xFFE11D48.toInt(), 0xFF1E1B4B.toInt()), // Ruby -> Midnight Indigo
        intArrayOf(0xFFF59E0B.toInt(), 0xFF7C2D12.toInt()), // Amber -> Burnt Sienna
        intArrayOf(0xFF06B6D4.toInt(), 0xFF0F172A.toInt()), // Cyan -> Deep Slate
        intArrayOf(0xFFEC4899.toInt(), 0xFF3B0764.toInt())  // Rose -> Velvet Purple
    )

    fun loadInto(
        imageView: ImageView,
        track: MediaTrack,
        onBitmapReady: ((Bitmap) -> Unit)? = null
    ) {
        (imageView.tag as? Job)?.cancel()
        val cacheKey = track.thumbnailUrl.ifBlank { "proc_${track.id}" }

        cache.get(cacheKey)?.let { cached ->
            imageView.setImageBitmap(cached)
            onBitmapReady?.invoke(cached)
            return
        }

        // Immediately display procedural cover so list scrolling never flashes blank boxes
        val placeholder = buildProceduralCover(track.title)
        imageView.setImageBitmap(placeholder)

        if (track.thumbnailUrl.isBlank()) {
            cache.put(cacheKey, placeholder)
            onBitmapReady?.invoke(placeholder)
            return
        }

        val job = scope.launch {
            val bytes = RustBridge.fetchImageBytes(track.thumbnailUrl)
            val decoded = if (bytes != null) {
                withContext(Dispatchers.Default) {
                    val opts = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                }
            } else {
                null
            }

            val finalBmp = decoded ?: placeholder
            cache.put(cacheKey, finalBmp)
            imageView.setImageBitmap(finalBmp)
            onBitmapReady?.invoke(finalBmp)
        }
        imageView.tag = job
    }

    private fun buildProceduralCover(seedTitle: String): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        val canvas = Canvas(bmp)
        val pair = palettePairs[abs(seedTitle.hashCode()) % palettePairs.size]

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                pair[0], pair[1],
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)

        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
            color = 0x44FFFFFF
        }
        canvas.drawCircle(size * 0.5f, size * 0.5f, size * 0.28f, ringPaint)

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xCCFFFFFF.toInt()
        }
        canvas.drawCircle(size * 0.5f, size * 0.5f, size * 0.08f, dotPaint)
        return bmp
    }
}
