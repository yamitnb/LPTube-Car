package com.lptube.car.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.lptube.car.data.CarWallpaperStyle

/**
 * Pure LP Brand Color Backdrop:
 * Clean, calm daylight canvas strictly locked to the LP Brand Identity palette
 * (Mint Cyan #14D8C4 -> Electric Blue #3B82F6 -> Vivid Violet #D946EF over crisp pearl-ice #F0F6FF),
 * with zero distracting wallpaper switching or clashing colors.
 */
class CarBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var style: CarWallpaperStyle = CarWallpaperStyle.LP_BRAND_AURORA
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orb1Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orb2Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orb3Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cachedW = 0
    private var cachedH = 0
    private var shadersDirty = true

    fun setWallpaperStyle(newStyle: CarWallpaperStyle) {
        if (style == newStyle && !shadersDirty) return
        style = newStyle
        shadersDirty = true
        invalidate()
    }

    fun setDynamicArtworkTint(@Suppress("UNUSED_PARAMETER") artworkColor: Int) {
        // Kept locked to pure LP Brand colors as requested by user
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedW = w
        cachedH = h
        shadersDirty = true
    }

    private fun rebuildShaders(w: Float, h: Float) {
        val diag = kotlin.math.hypot(w.toDouble(), h.toDouble()).toFloat().coerceAtLeast(320f)

        basePaint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(style.bgStart, style.bgMid, style.bgEnd),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )

        orb1Paint.shader = RadialGradient(
            w * 0.12f, h * 0.16f, diag * 0.48f,
            intArrayOf(withAlpha(style.orbPrimary, 56), withAlpha(style.orbPrimary, 16), Color.TRANSPARENT),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP
        )
        orb2Paint.shader = RadialGradient(
            w * 0.88f, h * 0.14f, diag * 0.48f,
            intArrayOf(withAlpha(style.orbSecondary, 52), withAlpha(style.orbSecondary, 14), Color.TRANSPARENT),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        orb3Paint.shader = RadialGradient(
            w * 0.52f, h * 0.96f, diag * 0.44f,
            intArrayOf(withAlpha(style.orbAccent, 46), withAlpha(style.orbAccent, 12), Color.TRANSPARENT),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP
        )
        shadersDirty = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (shadersDirty || width != cachedW || height != cachedH) {
            cachedW = width
            cachedH = height
            rebuildShaders(w, h)
        }

        canvas.drawRect(0f, 0f, w, h, basePaint)
        canvas.drawRect(0f, 0f, w, h, orb1Paint)
        canvas.drawRect(0f, 0f, w, h, orb2Paint)
        canvas.drawRect(0f, 0f, w, h, orb3Paint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }
}
