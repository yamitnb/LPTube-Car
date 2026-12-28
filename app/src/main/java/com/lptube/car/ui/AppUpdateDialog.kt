package com.lptube.car.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.Window
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.lptube.car.BuildConfig
import com.lptube.car.R
import com.lptube.car.data.AppUpdateManager
import com.lptube.car.data.AppUpdateUiState
import com.lptube.car.data.InstallApkStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File

class AppUpdateDialog(
    context: Context,
    private val autoCheckOnOpen: Boolean = false
) : Dialog(context) {

    private val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null

    private lateinit var txtTitle: TextView
    private lateinit var txtVersionPair: TextView
    private lateinit var txtAbiBadge: TextView
    private lateinit var txtNotes: TextView
    private lateinit var progressGroup: View
    private lateinit var progressBar: ProgressBar
    private lateinit var txtProgressDetail: TextView
    private lateinit var txtStatus: TextView
    private lateinit var btnPrimary: View
    private lateinit var txtPrimaryLabel: TextView
    private lateinit var btnSecondary: TextView
    private lateinit var btnClose: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.dialog_app_update)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        DialogResponsiveHelper.applyResponsiveWindow(window, context, maxWidthDp = 480)

        txtTitle = findViewById(R.id.txtUpdateTitle)
        txtVersionPair = findViewById(R.id.txtUpdateVersionPair)
        txtAbiBadge = findViewById(R.id.txtUpdateAbiBadge)
        txtNotes = findViewById(R.id.txtUpdateNotes)
        progressGroup = findViewById(R.id.updateProgressGroup)
        progressBar = findViewById(R.id.progressAppUpdate)
        txtProgressDetail = findViewById(R.id.txtUpdateProgressDetail)
        txtStatus = findViewById(R.id.txtUpdateStatus)
        btnPrimary = findViewById(R.id.btnUpdatePrimary)
        txtPrimaryLabel = findViewById(R.id.txtUpdatePrimaryLabel)
        btnSecondary = findViewById(R.id.btnUpdateSecondary)
        btnClose = findViewById(R.id.btnCloseUpdateDialog)

        btnClose.setOnClickListener {
            val info = AppUpdateManager.state.value.updateInfo
            if (info != null && info.isUpdateAvailable && !AppUpdateManager.state.value.isDownloading) {
                AppUpdateManager.markVersionDismissed(context, info.latestTag)
            }
            dismiss()
        }

        collectJob = dialogScope.launch {
            AppUpdateManager.state.collectLatest { st ->
                renderState(st)
            }
        }

        if (autoCheckOnOpen || AppUpdateManager.state.value.updateInfo == null) {
            triggerCheck()
        }
    }

    private fun triggerCheck() {
        dialogScope.launch {
            AppUpdateManager.checkForUpdate(context, silent = false)
        }
    }

    private fun renderState(st: AppUpdateUiState) {
        val info = st.updateInfo
        val currentVer = "v${BuildConfig.VERSION_NAME}"

        if (st.isChecking) {
            txtTitle.text = "Đang kiểm tra bản mới..."
            txtVersionPair.text = "Phiên bản hiện tại: $currentVer"
            txtAbiBadge.text = "GitHub"
            txtNotes.text = "Đang kết nối GitHub Releases qua Rust TLS để kiểm tra phiên bản mới nhất..."
            progressGroup.visibility = View.VISIBLE
            progressBar.isIndeterminate = true
            txtProgressDetail.text = "Đang kiểm tra..."
            txtStatus.visibility = View.GONE
            btnPrimary.isEnabled = false
            txtPrimaryLabel.text = "Đang kiểm tra..."
            btnSecondary.visibility = View.GONE
            return
        }

        progressBar.isIndeterminate = false
        btnPrimary.isEnabled = true

        if (info == null) {
            txtTitle.text = "Cập Nhật LPTube Car"
            txtVersionPair.text = "Phiên bản hiện tại: $currentVer"
            txtAbiBadge.text = "GitHub"
            txtNotes.text = st.errorMessage ?: "Chưa kiểm tra được bản phát hành mới. Hãy bấm nút dưới để thử lại."
            progressGroup.visibility = View.GONE
            txtStatus.visibility = if (st.errorMessage != null) View.VISIBLE else View.GONE
            txtStatus.text = st.errorMessage.orEmpty()
            txtPrimaryLabel.text = "Kiểm Tra Cập Nhật"
            btnPrimary.setOnClickListener { triggerCheck() }
            btnSecondary.visibility = View.GONE
            btnClose.text = "Đóng"
            return
        }

        if (!info.isUpdateAvailable) {
            txtTitle.text = "LPTube Car đã mới nhất"
            txtVersionPair.text = "Hiện tại: $currentVer · Mới nhất trên GitHub: ${info.latestTag}"
            txtAbiBadge.text = "Mới nhất"
            txtNotes.text = "Bạn đang sử dụng phiên bản mới nhất của LPTube Car.\n\n${info.releaseNotes}"
            progressGroup.visibility = View.GONE
            txtStatus.visibility = View.GONE
            txtPrimaryLabel.text = "Kiểm Tra Lại"
            btnPrimary.setOnClickListener { triggerCheck() }
            btnSecondary.visibility = View.GONE
            btnClose.text = "Đóng"
            return
        }

        // Update IS available!
        val asset = info.selectedAsset
        val sizeText = asset?.let { AppUpdateManager.formatMegabytes(it.sizeBytes) }.orEmpty()
        txtTitle.text = "Có bản cập nhật mới ${info.latestTag}"
        txtVersionPair.text = "Hiện tại: $currentVer → Mới: ${info.latestTag} ($sizeText)"
        txtAbiBadge.text = info.selectedAbiLabel.uppercase()
        txtNotes.text = buildString {
            append(info.releaseNotes)
            if (asset != null) {
                append("\n\nGói APK tự chọn cho đầu xe: ")
                append(asset.name)
            }
        }

        val readyApk = st.downloadedApkPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 512 * 1024 }

        when {
            st.isDownloading -> {
                progressGroup.visibility = View.VISIBLE
                progressBar.progress = st.progressPercent
                val dlStr = AppUpdateManager.formatMegabytes(st.downloadedBytes)
                val totStr = AppUpdateManager.formatMegabytes(st.totalBytes.coerceAtLeast(asset?.sizeBytes ?: 0L))
                txtProgressDetail.text = "$dlStr / $totStr · ${st.progressPercent}%"
                txtStatus.visibility = View.VISIBLE
                txtStatus.text = "Đang tải gói cập nhật APK... Có thể bấm 'Để sau' để tiếp tục nghe nhạc."
                txtPrimaryLabel.text = "Đang tải ${st.progressPercent}%..."
                btnPrimary.isEnabled = false
                btnSecondary.visibility = View.VISIBLE
                btnSecondary.text = "Hủy tải"
                btnSecondary.setOnClickListener { AppUpdateManager.cancelDownload() }
                btnClose.text = "Ẩn"
            }
            readyApk != null -> {
                progressGroup.visibility = View.VISIBLE
                progressBar.progress = 100
                txtProgressDetail.text = "Đã tải xong (${AppUpdateManager.formatMegabytes(readyApk.length())}) · 100%"
                txtStatus.visibility = View.VISIBLE
                txtStatus.text = st.errorMessage ?: "Đã tải xong APK! Bấm 'Cài Đặt Ngay' để nâng cấp."
                txtPrimaryLabel.text = "Cài Đặt Ngay (${info.latestTag})"
                btnPrimary.setOnClickListener { launchInstaller(readyApk) }
                btnSecondary.visibility = View.VISIBLE
                btnSecondary.text = "Kiểm tra lại"
                btnSecondary.setOnClickListener { triggerCheck() }
                btnClose.text = "Để sau"
            }
            else -> {
                progressGroup.visibility = View.GONE
                txtStatus.visibility = if (st.errorMessage != null) View.VISIBLE else View.GONE
                txtStatus.text = st.errorMessage.orEmpty()
                txtPrimaryLabel.text = "Tải & Cập Nhật Ngay ($sizeText)"
                btnPrimary.setOnClickListener {
                    AppUpdateManager.startDownload(context, info) { apkFile ->
                        launchInstaller(apkFile)
                    }
                }
                btnSecondary.visibility = View.VISIBLE
                btnSecondary.text = "Kiểm tra lại"
                btnSecondary.setOnClickListener { triggerCheck() }
                btnClose.text = "Để sau"
            }
        }
    }

    private fun launchInstaller(apkFile: File) {
        when (AppUpdateManager.installDownloadedApk(context, apkFile)) {
            InstallApkStatus.LAUNCHED -> {
                Toast.makeText(
                    context,
                    "Đang mở trình cài đặt cập nhật LPTube Car...",
                    Toast.LENGTH_SHORT
                ).show()
            }
            InstallApkStatus.NEED_UNKNOWN_SOURCES_PERMISSION -> {
                txtStatus.visibility = View.VISIBLE
                txtStatus.text = "Cần bật quyền 'Cho phép cài từ nguồn này' cho LPTube Car rồi quay lại bấm Cài Đặt Ngay."
                Toast.makeText(
                    context,
                    "Hãy bật 'Cho phép từ nguồn này' cho LPTube Car rồi quay lại!",
                    Toast.LENGTH_LONG
                ).show()
                AppUpdateManager.openUnknownSourcesPermissionSettings(context)
            }
            InstallApkStatus.FAILED -> {
                txtStatus.visibility = View.VISIBLE
                txtStatus.text = "Không mở được trình cài đặt trên đầu xe này. Hãy kiểm tra lại quyền cài đặt APK."
                Toast.makeText(context, "Không thể mở trình cài đặt APK", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun dismiss() {
        collectJob?.cancel()
        dialogScope.cancel()
        super.dismiss()
    }
}
