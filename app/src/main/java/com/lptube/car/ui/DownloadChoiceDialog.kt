package com.lptube.car.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.Window
import android.widget.TextView
import com.lptube.car.R
import com.lptube.car.data.DownloadPreset
import com.lptube.car.data.MediaTrack
import com.lptube.car.data.OfflineDownloadManager

class DownloadChoiceDialog(
    context: Context,
    private val track: MediaTrack,
    private val onChosen: (DownloadPreset) -> Unit
) : Dialog(context) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.dialog_download_choice)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        DialogResponsiveHelper.applyResponsiveWindow(window, context, maxWidthDp = 480)

        findViewById<TextView>(R.id.txtDlTrackTitle).text = track.title

        findViewById<View>(R.id.btnDlAudioM4a).setOnClickListener {
            onChosen(DownloadPreset.AUDIO_M4A)
            dismiss()
        }
        findViewById<View>(R.id.btnDlVideo360).setOnClickListener {
            onChosen(DownloadPreset.VIDEO_360P)
            dismiss()
        }
        findViewById<View>(R.id.btnDlVideo720).setOnClickListener {
            onChosen(DownloadPreset.VIDEO_720P)
            dismiss()
        }

        val cancelBtn = findViewById<View>(R.id.btnCancelActiveDl)
        if (OfflineDownloadManager.state.value.isDownloading) {
            cancelBtn.visibility = View.VISIBLE
            cancelBtn.setOnClickListener {
                OfflineDownloadManager.cancelCurrentAndClear()
                dismiss()
            }
        }

        findViewById<View>(R.id.btnCloseDlDialog).setOnClickListener { dismiss() }
    }
}
