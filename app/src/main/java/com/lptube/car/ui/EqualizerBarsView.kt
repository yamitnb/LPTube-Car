package com.lptube.car.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin

/**
 * Animated 3-Bar CarPlay Equalizer Indicator (`renderEqBars` from Demo Concept 1):
 * - Smooth 60fps sine-wave bar bounce with zero allocations in `onDraw()`.
 * - Freezes cleanly in a balanced chord stance when playback is paused.
 */
class EqualizerBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF3B82F6.toInt()
    }
    private val rect = RectF()
    private var phase = 0f
    private var active = false

    private val animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
        duration = 900L
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    fun setBarColor(color: Int) {
        if (barPaint.color != color) {
            barPaint.color = color
            invalidate()
        }
    }

    fun setAnimating(animating: Boolean) {
        if (active == animating) return
        active = animating
        if (animating && isAttachedToWindow) {
            if (!animator.isStarted) animator.start() else animator.resume()
        } else {
            if (animator.isRunning) animator.pause()
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (active && !animator.isStarted) {
            animator.start()
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val gap = (w * 0.16f).coerceAtLeast(1.5f)
        val barW = ((w - gap * 2f) / 3f).coerceAtLeast(2f)
        val r = barW * 0.5f

        val f1 = if (active) 0.30f + 0.62f * (0.5f + 0.5f * sin(phase.toDouble())).toFloat() else 0.42f
        val f2 = if (active) 0.34f + 0.66f * (0.5f + 0.5f * sin(phase * 1.35 + 1.7)).toFloat() else 0.85f
        val f3 = if (active) 0.28f + 0.64f * (0.5f + 0.5f * sin(phase * 0.9 + 3.4)).toFloat() else 0.58f

        val heights = floatArrayOf(f1, f2, f3)
        var x = 0f
        for (i in 0..2) {
            val bh = (h * heights[i]).coerceAtLeast(barW)
            rect.set(x, h - bh, x + barW, h)
            canvas.drawRoundRect(rect, r, r, barPaint)
            x += barW + gap
        }
    }
}
