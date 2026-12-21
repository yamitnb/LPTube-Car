package com.lptube.car.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin

/**
 * Lightweight 18-Bar Musical Spectrum Ribbon for the Hero Audio Stage:
 * - Brings the Now-Playing audio card to life so spacious car head units never look empty or static.
 * - Zero per-frame allocations, pauses cleanly on stop/detach, and renders a symmetrical resting
 *   acoustic silhouette when paused.
 */
class SpectrumVisualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barCount = 18
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private var accentColor = 0xFFF43F5E.toInt()
    private var secondaryColor = 0xFFFB7185.toInt()
    private var phase = 0f
    private var active = false
    private var shaderDirty = true

    private val restPattern = floatArrayOf(
        0.22f, 0.34f, 0.48f, 0.38f, 0.62f, 0.78f,
        0.54f, 0.88f, 0.96f, 0.84f, 0.66f, 0.74f,
        0.52f, 0.64f, 0.44f, 0.36f, 0.28f, 0.20f
    )

    private val animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
        duration = 1600L
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    fun setPaletteColors(primary: Int, secondary: Int) {
        if (accentColor != primary || secondaryColor != secondary) {
            accentColor = primary
            secondaryColor = secondary
            shaderDirty = true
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

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        shaderDirty = true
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

        if (shaderDirty) {
            barPaint.shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(
                    Color.argb(145, Color.red(secondaryColor), Color.green(secondaryColor), Color.blue(secondaryColor)),
                    Color.argb(235, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)),
                    Color.argb(150, Color.red(secondaryColor), Color.green(secondaryColor), Color.blue(secondaryColor))
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            shaderDirty = false
        }

        val gap = (w / (barCount * 2.15f)).coerceAtLeast(2.5f)
        val barW = ((w - gap * (barCount - 1)) / barCount).coerceAtLeast(3f)
        val radius = barW * 0.5f
        val centerY = h * 0.5f

        var x = 0f
        for (i in 0 until barCount) {
            val baseEnvelope = restPattern[i]
            val amplitude = if (active) {
                val wave1 = 0.5f + 0.5f * sin(phase * 1.0 + i * 0.68).toFloat()
                val wave2 = 0.5f + 0.5f * sin(phase * 2.0 - i * 0.42 + 1.3).toFloat()
                (0.20f + 0.78f * baseEnvelope * (0.45f + 0.35f * wave1 + 0.20f * wave2))
                    .coerceIn(0.18f, 1.0f)
            } else {
                (baseEnvelope * 0.48f).coerceAtLeast(0.16f)
            }

            val barH = (h * amplitude).coerceAtLeast(barW)
            val top = centerY - barH * 0.5f
            rect.set(x, top, x + barW, top + barH)
            canvas.drawRoundRect(rect, radius, radius, barPaint)
            x += barW + gap
        }
    }
}
