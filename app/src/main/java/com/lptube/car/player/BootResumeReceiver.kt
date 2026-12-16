package com.lptube.car.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.lptube.car.data.ResumeStateStore

/**
 * Automatically resumes the last playing song/playlist when the car ignition turns on
 * (supports both standard Android BOOT_COMPLETED and Car Head Unit ACC QUICKBOOT_POWERON).
 */
class BootResumeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }

        val store = ResumeStateStore(context)
        if (!store.autoResumeOnBoot) return
        if (store.loadPlaybackSnapshot() == null) return

        val svcIntent = Intent(context, CarPlaybackService::class.java).apply {
            this.action = CarPlaybackService.ACTION_AUTO_RESUME
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svcIntent)
            } else {
                context.startService(svcIntent)
            }
        }
    }
}
