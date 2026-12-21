package com.lptube.car.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Smooth LP Brand Gradient Pill Progress Scrubber:
 * - Renders a sleek rounded pill track filled with the LP signature Cyan -> Electric Blue -> Violet
 *   gradient sweep while keeping a generous driver touch zone (20-26dp).
 */
class WaveformSeekView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var gradientStart = 0xFF14D8C4.toInt()
    private var gradientMid = 0xFF3B82F6.toInt()
    private var gradientEnd = 0xFFA855F7.toInt()
    private var shaderDirty = true

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF3B82F6.toInt()
    }

    private val inactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFE2E8F0.toInt()
    }

    private val trackRect = RectF()
    private val fillRect = RectF()
    private var progress: Float = 0f
    private var isUserScrubbing = false
    var onSeekFractionListener: ((Float) -> Unit)? = null

    fun setAccentColor(color: Int) {
        if (gradientMid != color) {
            gradientMid = color
            activePaint.color = color
            shaderDirty = true
            invalidate()
        }
    }

    fun setGradientColors(start: Int, mid: Int, end: Int) {
        if (gradientStart != start || gradientMid != mid || gradientEnd != end) {
            gradientStart = start
            gradientMid = mid
            gradientEnd = end
            shaderDirty = true
            invalidate()
        }
    }

    fun setInactiveColor(color: Int) {
        if (inactivePaint.color != color) {
            inactivePaint.color = color
            invalidate()
        }
    }

    fun setProgressFraction(fraction: Float) {
        if (isUserScrubbing) return
        val clamped = fraction.coerceIn(0f, 1f)
        if (kotlin.math.abs(clamped - progress) >= 0.002f) {
            progress = clamped
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        shaderDirty = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = paddingLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val usableW = right - left
        val h = height.toFloat()
        if (usableW <= 0f || h <= 0f) return

        if (shaderDirty) {
            activePaint.shader = LinearGradient(
                left, 0f, right, 0f,
                intArrayOf(gradientStart, gradientMid, gradientEnd),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            shaderDirty = false
        }

        val density = resources.displayMetrics.density
        val barH = (if (isUserScrubbing) 11.5f else 9.5f) * density
        val clampedBarH = barH.coerceAtMost(h)
        val top = (h - clampedBarH) * 0.5f
        val bottom = top + clampedBarH
        val radius = clampedBarH * 0.5f

        trackRect.set(left, top, right, bottom)
        canvas.drawRoundRect(trackRect, radius, radius, inactivePaint)

        if (progress > 0.001f) {
            val fillRight = (left + usableW * progress).coerceAtLeast(left + clampedBarH.coerceAtMost(usableW))
            fillRect.set(left, top, fillRight.coerceAtMost(right), bottom)
            canvas.drawRoundRect(fillRect, radius, radius, activePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val usableW = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)
        val frac = ((event.x - paddingLeft) / usableW).coerceIn(0f, 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isUserScrubbing = true
                progress = frac
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                progress = frac
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                progress = frac
                isUserScrubbing = false
                invalidate()
                onSeekFractionListener?.invoke(frac)
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()
}
