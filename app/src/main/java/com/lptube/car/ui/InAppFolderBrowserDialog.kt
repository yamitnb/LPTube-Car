package com.lptube.car.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.lptube.car.R
import com.lptube.car.data.MediaTrack
import com.lptube.car.data.StorageScanner
import java.io.File
import java.util.Locale

/**
 * Built-in In-App Storage & USB Folder Explorer:
 * Works 100% independently even on Chinese Android Car Head Units where Google's `DocumentsUI`
 * system file picker has been stripped from the ROM.
 */
class InAppFolderBrowserDialog(
    context: Context,
    private val onFolderChosenForScan: (File) -> Unit,
    private val onDirectFileSelected: (MediaTrack, List<MediaTrack>) -> Unit,
    private val onOpenSystemSafRequested: () -> Unit,
    private val onGrantAllFilesRequested: () -> Unit
) : Dialog(context) {

    private data class BrowserEntry(
        val file: File,
        val isDirectory: Boolean,
        val label: String,
        val detail: String
    )

    private lateinit var txtCurrentPath: TextView
    private lateinit var txtFolderHint: TextView
    private lateinit var listEntries: ListView
    private lateinit var volumeContainer: LinearLayout

    private var currentDir: File =
        @Suppress("DEPRECATION")
        Environment.getExternalStorageDirectory()

    private val entries = ArrayList<BrowserEntry>()
    private lateinit var listAdapter: BaseAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.dialog_folder_browser)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        DialogResponsiveHelper.applyResponsiveWindow(window, context, maxWidthDp = 560)

        txtCurrentPath = findViewById(R.id.txtCurrentFolderPath)
        txtFolderHint = findViewById(R.id.txtFolderHint)
        listEntries = findViewById(R.id.listFolderEntries)
        volumeContainer = findViewById(R.id.volumeChipsContainer)

        val dm = context.resources.displayMetrics
        val listHeightPx = (dm.heightPixels * 0.42f).toInt()
            .coerceIn((110 * dm.density).toInt(), (290 * dm.density).toInt())
        listEntries.layoutParams = listEntries.layoutParams.apply { height = listHeightPx }

        findViewById<View>(R.id.btnCloseFolderBrowser).setOnClickListener { dismiss() }
        findViewById<View>(R.id.btnSystemSafFallback).setOnClickListener {
            dismiss()
            onOpenSystemSafRequested()
        }

        findViewById<View>(R.id.btnFolderUp).setOnClickListener {
            val parent = currentDir.parentFile
            if (parent != null && parent.canRead()) {
                openDirectory(parent)
            }
        }

        findViewById<View>(R.id.btnSelectThisFolder).setOnClickListener {
            onFolderChosenForScan(currentDir)
            dismiss()
        }

        listAdapter = object : BaseAdapter() {
            override fun getCount(): Int = entries.size
            override fun getItem(position: Int): Any = entries[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val row = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    val padH = (12 * context.resources.displayMetrics.density).toInt()
                    val padV = (10 * context.resources.displayMetrics.density).toInt()
                    setPadding(padH, padV, padH, padV)

                    val titleTv = TextView(context).apply {
                        id = android.R.id.text1
                        textSize = 13f
                        setTextColor(ContextCompat.getColor(context, R.color.car_text_primary))
                        isSingleLine = true
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val detailTv = TextView(context).apply {
                        id = android.R.id.text2
                        textSize = 11f
                        setTextColor(ContextCompat.getColor(context, R.color.car_text_secondary))
                        isSingleLine = true
                    }
                    addView(titleTv)
                    addView(detailTv)
                }

                val item = entries[position]
                row.findViewById<TextView>(android.R.id.text1).text = item.label
                row.findViewById<TextView>(android.R.id.text2).text = item.detail
                return row
            }
        }
        listEntries.adapter = listAdapter

        listEntries.setOnItemClickListener { _, _, position, _ ->
            val item = entries.getOrNull(position) ?: return@setOnItemClickListener
            if (item.file.path == "__GRANT_PERMISSION__") {
                dismiss()
                onGrantAllFilesRequested()
                return@setOnItemClickListener
            }
            if (item.isDirectory) {
                openDirectory(item.file)
            } else {
                // Build track for tapped file + all sibling MP3/MP4 files in this directory!
                val siblingTracks = entries
                    .filter { !it.isDirectory }
                    .mapNotNull { StorageScanner.buildTrackFromFile(it.file) }
                val tappedTrack = StorageScanner.buildTrackFromFile(item.file)
                if (tappedTrack != null) {
                    StorageScanner.saveCustomDirectoryPath(context, currentDir.absolutePath)
                    onDirectFileSelected(tappedTrack, siblingTracks)
                    dismiss()
                }
            }
        }

        populateVolumeShortcuts()
        val roots = StorageScanner.discoverAllReadableStorageRoots(context)
        val startRoot = roots.firstOrNull { it.absolutePath.contains("emulated/0") || it.absolutePath == "/sdcard" }
            ?: roots.firstOrNull()
            ?: currentDir
        openDirectory(startRoot)
    }

    private fun populateVolumeShortcuts() {
        volumeContainer.removeAllViews()
        val roots = StorageScanner.discoverAllReadableStorageRoots(context)
        val density = context.resources.displayMetrics.density

        roots.take(6).forEachIndexed { idx, dir ->
            val chip = TextView(context).apply {
                val label = when {
                    dir.absolutePath.contains("emulated/0") || dir.absolutePath == "/sdcard" -> "Bộ nhớ xe"
                    dir.name.equals("Music", true) -> "Thư mục Music"
                    dir.name.equals("Download", true) -> "Download"
                    dir.name.equals("Movies", true) -> "Movies"
                    else -> "USB (${dir.name})"
                }
                text = label
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.car_text_primary))
                setBackgroundResource(R.drawable.bg_tactile_button)
                val padH = (10 * density).toInt()
                val padV = (5 * density).toInt()
                setPadding(padH, padV, padH, padV)
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                if (idx > 0) lp.marginStart = (6 * density).toInt()
                layoutParams = lp
                setOnClickListener { openDirectory(dir) }
            }
            volumeContainer.addView(chip)
        }
    }

    private fun openDirectory(dir: File) {
        currentDir = dir
        txtCurrentPath.text = dir.absolutePath
        entries.clear()

        val rawList = runCatching { dir.listFiles() }.getOrNull()
        if (rawList == null) {
            entries.add(
                BrowserEntry(
                    file = File("__GRANT_PERMISSION__"),
                    isDirectory = false,
                    label = "[Chạm vào đây để bật Quyền đọc toàn bộ Bộ nhớ xe]",
                    detail = "Cấp quyền"
                )
            )
            txtFolderHint.text = "Chưa có quyền liệt kê trực tiếp thư mục này — chạm dòng trên hoặc dùng 'Trình chọn Hệ thống'."
            listAdapter.notifyDataSetChanged()
            return
        }

        val sorted = rawList
            .filter { !it.name.startsWith(".") }
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))

        var mediaCount = 0
        for (f in sorted) {
            if (f.isDirectory) {
                entries.add(
                    BrowserEntry(
                        file = f,
                        isDirectory = true,
                        label = "[Thư mục] ${f.name}",
                        detail = "Mở ›"
                    )
                )
            } else if (f.isFile && StorageScanner.isSupportedMediaFile(f)) {
                mediaCount++
                val mb = String.format(Locale.US, "%.1f MB", f.length().toDouble() / (1024.0 * 1024.0))
                entries.add(
                    BrowserEntry(
                        file = f,
                        isDirectory = false,
                        label = f.name,
                        detail = "${f.extension.uppercase(Locale.ROOT)} · $mb"
                    )
                )
            }
        }

        if (entries.isEmpty()) {
            txtFolderHint.text = "Thư mục này không có thư mục con hay file MP3/MP4 nào."
        } else {
            txtFolderHint.text = "Có $mediaCount file MP3/MP4 tại đây · Bấm 'Quét Thư Mục Này' để nạp cả thư mục con."
        }
        listAdapter.notifyDataSetChanged()
    }
}
