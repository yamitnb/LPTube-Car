package com.lptube.car.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View

/**
 * CarPlay Daylight Ambient Pearl Glow Helper:
 * Paints a crisp daylight pearl canvas (#F2F4F8) accented with soft translucent radial halos
 * sampled from track artwork / active car palette — 0% GPU blur shader overhead on Android 6.0+.
 */
object AmbientGlowHelper {

    private const val DAYLIGHT_PEARL_BG = 0xFFF2F4F8.toInt()
    private const val DAYLIGHT_SKY_TINT = 0xFF38BDF8.toInt()

    fun applyCockpitGlow(targetView: View, primaryColor: Int, secondaryAccent: Int) {
        val base = ColorDrawable(DAYLIGHT_PEARL_BG)

        val primaryPastel = Color.argb(
            30,
            Color.red(primaryColor),
            Color.green(primaryColor),
            Color.blue(primaryColor)
        )
        val radialLeft = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(primaryPastel, Color.TRANSPARENT)
        ).apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = (targetView.width.coerceAtLeast(720) * 0.56f)
            setGradientCenter(0.18f, 0.24f)
        }

        // Subtle cool daylight sky halo opposite the primary accent (CarPlay Daylight signature)
        val rightColor = if (secondaryAccent == primaryColor) DAYLIGHT_SKY_TINT else secondaryAccent
        val secondaryPastel = Color.argb(
            24,
            Color.red(rightColor),
            Color.green(rightColor),
            Color.blue(rightColor)
        )
        val radialRight = GradientDrawable(
            GradientDrawable.Orientation.TR_BL,
            intArrayOf(secondaryPastel, Color.TRANSPARENT)
        ).apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = (targetView.width.coerceAtLeast(720) * 0.52f)
            setGradientCenter(0.86f, 0.16f)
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
