package com.lptube.car.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View

/**
 * Generates an OLED Ambient Cockpit Glow background from any track thumbnail or theme accent
 * using pure Android GradientDrawable layers (0% GPU blur shader overhead, runs smoothly on Android 6.0).
 */
object AmbientGlowHelper {

    private const val OBSIDIAN_BG = 0xFF080B12.toInt()

    fun applyCockpitGlow(targetView: View, primaryColor: Int, secondaryAccent: Int) {
        val base = ColorDrawable(OBSIDIAN_BG)

        val primaryAlpha = Color.argb(
            68,
            Color.red(primaryColor),
            Color.green(primaryColor),
            Color.blue(primaryColor)
        )
        val radialLeft = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(primaryAlpha, Color.TRANSPARENT)
        ).apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = (targetView.width.coerceAtLeast(720) * 0.62f)
            setGradientCenter(0.28f, 0.35f)
        }

        val secondaryAlpha = Color.argb(
            44,
            Color.red(secondaryAccent),
            Color.green(secondaryAccent),
            Color.blue(secondaryAccent)
        )
        val radialRight = GradientDrawable(
            GradientDrawable.Orientation.TR_BL,
            intArrayOf(secondaryAlpha, Color.TRANSPARENT)
        ).apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = (targetView.width.coerceAtLeast(720) * 0.50f)
            setGradientCenter(0.85f, 0.18f)
        }

        targetView.background = LayerDrawable(arrayOf(base, radialLeft, radialRight))
    }

    /**
     * Samples a tiny 8x8 downscaled bitmap to extract a vibrant dominant color in < 0.2 ms.
     */
    fun extractDominantColor(bitmap: Bitmap?, fallbackColor: Int): Int {
        if (bitmap == null || bitmap.isRecycled) return fallbackColor
        return runCatching {
            val tiny = Bitmap.createScaledBitmap(bitmap, 8, 8, false)
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var weightSum = 0L

            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val px = tiny.getPixel(x, y)
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    val maxC = maxOf(r, g, b)
                    val minC = minOf(r, g, b)
                    val saturationWeight = ((maxC - minC) + 24).toLong()
                    // Ignore near-black letterbox bars on YouTube 16:9 thumbnails
                    if (maxC > 32) {
                        rSum += r * saturationWeight
                        gSum += g * saturationWeight
                        bSum += b * saturationWeight
                        weightSum += saturationWeight
                    }
                }
            }
            if (tiny !== bitmap) tiny.recycle()

            if (weightSum == 0L) {
                fallbackColor
            } else {
                Color.rgb(
                    (rSum / weightSum).toInt().coerceIn(0, 255),
                    (gSum / weightSum).toInt().coerceIn(0, 255),
                    (bSum / weightSum).toInt().coerceIn(0, 255)
                )
            }
        }.getOrDefault(fallbackColor)
    }
}
