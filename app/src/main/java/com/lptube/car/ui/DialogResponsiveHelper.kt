package com.lptube.car.ui

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import kotlin.math.roundToInt

/**
 * Ensures every Car Dialog (Google QR, Offline Download, Folder Explorer) fits comfortably inside
 * ANY screen size — from narrow 320dp portrait phones and 50/50 split-screen windows up to 2K
 * 1333dp QLED car head units — without ever clipping off-screen.
 */
object DialogResponsiveHelper {

    fun applyResponsiveWindow(
        window: Window?,
        context: Context,
        maxWidthDp: Int,
        maxHeightFraction: Float = 0.90f
    ) {
        if (window == null) return
        val dm = context.resources.displayMetrics
        val maxWidthPx = (maxWidthDp * dm.density).roundToInt()
        val targetWidth = minOf((dm.widthPixels * 0.92f).roundToInt(), maxWidthPx)
        val maxHeightPx = (dm.heightPixels * maxHeightFraction).roundToInt()
        window.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        window.setGravity(Gravity.CENTER)
        // Ensure decor view never exceeds available screen height on short 360dp car displays
        window.decorView.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
            if (bottom - top > maxHeightPx) {
                window.setLayout(targetWidth, maxHeightPx)
            }
        }
    }

    fun screenWidthDp(context: Context): Float {
        val dm = context.resources.displayMetrics
        return dm.widthPixels / dm.density
    }

    fun screenHeightDp(context: Context): Float {
        val dm = context.resources.displayMetrics
        return dm.heightPixels / dm.density
    }
}
