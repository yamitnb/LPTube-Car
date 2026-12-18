package com.lptube.car.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

/**
 * 36-bar Automotive Waveform Scrubber:
 * - Zero object allocations inside onDraw() for rock-solid 60fps on Android 6.0 head units.
 * - Large vertical touch target so drivers can tap or drag effortlessly.
 */
class WaveformSeekView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barHeights = floatArrayOf(
        0.30f, 0.48f, 0.65f, 0.40f, 0.82f, 0.96f, 0.56f, 0.44f, 0.72f,
        0.90f, 0.66f, 0.52f, 0.94f, 0.78f, 0.46f, 0.62f, 0.86f, 1.00f,
        0.74f, 0.58f, 0.42f, 0.70f, 0.88f, 0.76f, 0.54f, 0.92f, 0.68f,
        0.50f, 0.80f, 0.62f, 0.46f, 0.74f, 0.60f, 0.44f, 0.52f, 0.36f
    )

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFF43F5E.toInt() // Sport Red default
    }

    private val inactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x240F172A // Crisp Daylight Slate bars on white card
    }

    private val barRect = RectF()
    private var progress: Float = 0f
    private var isUserScrubbing = false
    var onSeekFractionListener: ((Float) -> Unit)? = null

    fun setAccentColor(color: Int) {
        if (activePaint.color != color) {
            activePaint.color = color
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
        if (kotlin.math.abs(clamped - progress) >= 0.004f) {
            progress = clamped
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = (width - paddingLeft - paddingRight).toFloat()
        val h = (height - paddingTop - paddingBottom).toFloat()
        if (w <= 0f || h <= 0f) return

        val count = barHeights.size
        val gap = (w * 0.011f).coerceAtLeast(2f)
        val totalGaps = gap * (count - 1)
        val barWidth = max(2f, (w - totalGaps) / count)
        val corner = barWidth * 0.5f
        val activeThreshold = (progress * count).toInt()

        var x = paddingLeft.toFloat()
        val centerY = paddingTop + h * 0.5f

        for (i in 0 until count) {
            val barH = max(barWidth * 1.4f, h * barHeights[i])
            val top = centerY - barH * 0.5f
            val bottom = centerY + barH * 0.5f
            barRect.set(x, top, x + barWidth, bottom)
            canvas.drawRoundRect(
                barRect,
                corner,
                corner,
                if (i <= activeThreshold) activePaint else inactivePaint
            )
            x += barWidth + gap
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

    override fun performClick(): Boolean {
        return super.performClick()
    }
}
