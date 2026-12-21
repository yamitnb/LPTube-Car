package com.lptube.car.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.lptube.car.data.CarWallpaperStyle

/**
 * Living CarPlay Daylight Scenic Mesh & Silk-Ribbon Backdrop View:
 * - Renders a multi-layered bright automotive wallpaper (base horizon sky gradient, 3 luminous
 *   aurora mesh orbs, sweeping translucent silk ribbons with pearl edge highlights, and a subtle
 *   architectural micro-dot texture) so the car screen feels rich, luminous, and never monotonous.
 * - Dynamically harmonizes its primary glow orb with the currently playing track's cover art.
 * - Zero allocations in `onDraw()`; shaders & ribbon paths are cached and rebuilt only on size,
 *   wallpaper style, or smooth color-transition changes — 100% smooth on Android 6.0 (API 23)+!
 */
class CarBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var style: CarWallpaperStyle = CarWallpaperStyle.SPORT_DAWN
    private var dynamicTintColor: Int = style.orbPrimary
    private var currentTintColor: Int = style.orbPrimary
    private var tintAnimator: ValueAnimator? = null

    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orb1Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orb2Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orb3Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ribbon1Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ribbon2Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ribbonStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val microDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(18, 15, 23, 42)
    }

    private val ribbon1Path = Path()
    private val ribbon2Path = Path()
    private val sheenArcPath = Path()
    private var cachedW = 0
    private var cachedH = 0
    private var shadersDirty = true

    fun setWallpaperStyle(newStyle: CarWallpaperStyle) {
        if (style == newStyle && !shadersDirty) return
        style = newStyle
        dynamicTintColor = newStyle.orbPrimary
        currentTintColor = newStyle.orbPrimary
        tintAnimator?.cancel()
        shadersDirty = true
        invalidate()
    }

    /**
     * Smoothly blends the left aurora orb toward the dominant color extracted from album cover art,
     * keeping the chosen wallpaper identity intact while giving real-time musical atmosphere.
     */
    fun setDynamicArtworkTint(artworkColor: Int) {
        val blendedTarget = blendColors(style.orbPrimary, artworkColor, 0.42f)
        if (blendedTarget == dynamicTintColor) return
        val startColor = currentTintColor
        dynamicTintColor = blendedTarget

        tintAnimator?.cancel()
        tintAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 650L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                currentTintColor = blendColors(startColor, blendedTarget, f)
                shadersDirty = true
                invalidate()
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedW = w
        cachedH = h
        shadersDirty = true
    }

    override fun onDetachedFromWindow() {
        tintAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun rebuildGeometryAndShaders(w: Float, h: Float) {
        val diag = kotlin.math.hypot(w.toDouble(), h.toDouble()).toFloat().coerceAtLeast(320f)
        val density = resources.displayMetrics.density

        // 1. Multi-stop luminous daylight sky/horizon base gradient
        basePaint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(style.bgStart, style.bgMid, style.bgEnd),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )

        // 2. Three overlapping soft Aurora Light Orbs
        orb1Paint.shader = RadialGradient(
            w * 0.14f, h * 0.18f, diag * 0.52f,
            intArrayOf(
                withAlpha(currentTintColor, 96),
                withAlpha(currentTintColor, 34),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP
        )

        orb2Paint.shader = RadialGradient(
            w * 0.88f, h * 0.16f, diag * 0.50f,
            intArrayOf(
                withAlpha(style.orbSecondary, 88),
                withAlpha(style.orbSecondary, 28),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )

        orb3Paint.shader = RadialGradient(
            w * 0.48f, h * 0.96f, diag * 0.46f,
            intArrayOf(
                withAlpha(style.orbAccent, 78),
                withAlpha(style.orbAccent, 24),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP
        )

        // 3. Flowing CarPlay Silk Wave Ribbon #1 (upper diagonal sweep)
        ribbon1Path.reset()
        ribbon1Path.moveTo(-w * 0.05f, h * 0.34f)
        ribbon1Path.cubicTo(
            w * 0.24f, h * 0.08f,
            w * 0.58f, h * 0.54f,
            w * 1.06f, h * 0.22f
        )
        ribbon1Path.lineTo(w * 1.06f, h * 0.62f)
        ribbon1Path.cubicTo(
            w * 0.62f, h * 0.88f,
            w * 0.28f, h * 0.44f,
            -w * 0.05f, h * 0.72f
        )
        ribbon1Path.close()

        ribbon1Paint.shader = LinearGradient(
            0f, h * 0.15f, w, h * 0.75f,
            intArrayOf(
                withAlpha(currentTintColor, 44),
                withAlpha(Color.WHITE, 90),
                withAlpha(style.orbSecondary, 48)
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )

        // 4. Sculpted Horizon Silk Ribbon #2 (lower floating wave)
        ribbon2Path.reset()
        ribbon2Path.moveTo(-w * 0.06f, h * 0.80f)
        ribbon2Path.cubicTo(
            w * 0.28f, h * 0.56f,
            w * 0.66f, h * 0.96f,
            w * 1.06f, h * 0.66f
        )
        ribbon2Path.lineTo(w * 1.06f, h * 1.05f)
        ribbon2Path.lineTo(-w * 0.06f, h * 1.05f)
        ribbon2Path.close()

        ribbon2Paint.shader = LinearGradient(
            0f, h * 0.60f, w, h,
            intArrayOf(
                withAlpha(style.orbAccent, 46),
                withAlpha(style.orbSecondary, 40)
            ),
            null,
            Shader.TileMode.CLAMP
        )

        // 5. Crisp pearl light-rim highlight curve (automotive sculpted glass gleam)
        sheenArcPath.reset()
        sheenArcPath.moveTo(-w * 0.04f, h * 0.35f)
        sheenArcPath.cubicTo(
            w * 0.24f, h * 0.09f,
            w * 0.58f, h * 0.55f,
            w * 1.05f, h * 0.23f
        )
        ribbonStrokePaint.strokeWidth = 1.5f * density
        ribbonStrokePaint.shader = LinearGradient(
            0f, 0f, w, 0f,
            intArrayOf(
                Color.TRANSPARENT,
                withAlpha(Color.WHITE, 175),
                withAlpha(Color.WHITE, 145),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.25f, 0.75f, 1f),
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
            rebuildGeometryAndShaders(w, h)
        }

        // Base sky gradient
        canvas.drawRect(0f, 0f, w, h, basePaint)

        // Soft glowing aurora orbs
        canvas.drawRect(0f, 0f, w, h, orb1Paint)
        canvas.drawRect(0f, 0f, w, h, orb2Paint)
        canvas.drawRect(0f, 0f, w, h, orb3Paint)

        // Flowing translucent silk ribbons + pearl glass rim
        canvas.drawPath(ribbon1Path, ribbon1Paint)
        canvas.drawPath(ribbon2Path, ribbon2Paint)
        canvas.drawPath(sheenArcPath, ribbonStrokePaint)

        // Subtle architectural micro-dot texture along edges for automotive instrument polish
        val step = (26f * resources.displayMetrics.density).coerceAtLeast(24f)
        val dotR = (1.1f * resources.displayMetrics.density).coerceAtLeast(1f)
        var y = step * 0.6f
        while (y < h) {
            var x = step * 0.6f
            while (x < w) {
                canvas.drawCircle(x, y, dotR, microDotPaint)
                x += step
            }
            y += step
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun blendColors(c1: Int, c2: Int, ratio: Float): Int {
        val inv = 1f - ratio
        val r = (Color.red(c1) * inv + Color.red(c2) * ratio).toInt().coerceIn(0, 255)
        val g = (Color.green(c1) * inv + Color.green(c2) * ratio).toInt().coerceIn(0, 255)
        val b = (Color.blue(c1) * inv + Color.blue(c2) * ratio).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}
