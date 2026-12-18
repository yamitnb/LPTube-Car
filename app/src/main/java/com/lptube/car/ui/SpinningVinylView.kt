package com.lptube.car.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Lightweight Canvas Vinyl Disc for Audio Cockpit Mode:
 * Draws a sleek grooved vinyl record with center Sport Red label and rotation marker.
 */
class SpinningVinylView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF1E293B.toInt()
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = 0x330F172A
    }
    private val groovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = 0x26FFFFFF
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFF43F5E.toInt()
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCCFFFFFF.toInt()
    }

    private var angleDeg = 0f
    private var spinning = false

    private val animator = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 12_000L
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            angleDeg = it.animatedValue as Float
            invalidate()
        }
    }

    fun setAccentColor(color: Int) {
        labelPaint.color = color
        invalidate()
    }

    fun setSpinning(active: Boolean) {
        if (spinning == active) return
        spinning = active
        if (active && isAttachedToWindow) {
            if (!animator.isStarted) animator.start() else animator.resume()
        } else {
            if (animator.isRunning) animator.pause()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (spinning && !animator.isStarted) {
            animator.start()
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val radius = min(width, height) * 0.47f
        if (radius <= 6f) return

        canvas.drawCircle(cx, cy, radius, discPaint)
        canvas.drawCircle(cx, cy, radius, rimPaint)
        canvas.drawCircle(cx, cy, radius * 0.78f, groovePaint)
        canvas.drawCircle(cx, cy, radius * 0.58f, groovePaint)

        // Center Sport Red Label
        val labelR = radius * 0.36f
        canvas.drawCircle(cx, cy, labelR, labelPaint)

        // Rotating glint dot on label so driver sees smooth rotation without heavy bitmaps
        val rad = Math.toRadians(angleDeg.toDouble())
        val dotX = cx + (cos(rad) * labelR * 0.62f).toFloat()
        val dotY = cy + (sin(rad) * labelR * 0.62f).toFloat()
        canvas.drawCircle(dotX, dotY, (radius * 0.045f).coerceAtLeast(2f), markerPaint)

        // Spindle hole
        canvas.drawCircle(cx, cy, radius * 0.09f, discPaint)
    }
}
