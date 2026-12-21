package com.lptube.car.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.Window
import android.widget.ImageView
import android.widget.TextView
import com.lptube.car.R
import com.lptube.car.rust.GoogleAuthStatus
import com.lptube.car.rust.RustBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class GoogleLoginDialog(
    context: Context,
    private val onAuthChanged: (GoogleAuthStatus) -> Unit
) : Dialog(context) {

    private val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pollJob: Job? = null

    private lateinit var groupQrFlow: View
    private lateinit var groupSignedIn: View
    private lateinit var imgQrBitmap: ImageView
    private lateinit var txtVerifyUrl: TextView
    private lateinit var txtUserCode: TextView
    private lateinit var txtQrStatus: TextView
    private lateinit var btnRefreshQr: TextView
    private lateinit var imgSignedAvatar: ImageView
    private lateinit var txtSignedName: TextView
    private lateinit var txtSignedEmail: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.dialog_google_qr)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        DialogResponsiveHelper.applyResponsiveWindow(window, context, maxWidthDp = 540)

        groupQrFlow = findViewById(R.id.groupQrFlow)
        val qrFlowLinear = groupQrFlow as? android.widget.LinearLayout
        val qrDetails = findViewById<View>(R.id.groupQrDetails)
        if (qrFlowLinear != null && DialogResponsiveHelper.screenWidthDp(context) < 460f) {
            qrFlowLinear.orientation = android.widget.LinearLayout.VERTICAL
            val lp = qrDetails.layoutParams as? android.widget.LinearLayout.LayoutParams
            if (lp != null) {
                lp.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
                lp.weight = 0f
                lp.marginStart = 0
                lp.topMargin = (12 * context.resources.displayMetrics.density).toInt()
                qrDetails.layoutParams = lp
            }
        }
        groupSignedIn = findViewById(R.id.groupSignedIn)
        imgQrBitmap = findViewById(R.id.imgQrBitmap)
        txtVerifyUrl = findViewById(R.id.txtVerifyUrl)
        txtUserCode = findViewById(R.id.txtUserCode)
        txtQrStatus = findViewById(R.id.txtQrStatus)
        btnRefreshQr = findViewById(R.id.btnRefreshQr)
        imgSignedAvatar = findViewById(R.id.imgSignedAvatar)
        txtSignedName = findViewById(R.id.txtSignedName)
        txtSignedEmail = findViewById(R.id.txtSignedEmail)

        findViewById<View>(R.id.btnCloseQr).setOnClickListener { dismiss() }
        btnRefreshQr.setOnClickListener { beginDeviceQrFlow() }

        findViewById<View>(R.id.btnLogoutGoogle).setOnClickListener {
            dialogScope.launch {
                RustBridge.logoutGoogle().onSuccess { status ->
                    onAuthChanged(status)
                    beginDeviceQrFlow()
                }
            }
        }

        dialogScope.launch {
            val current = RustBridge.getAuthStatus().getOrNull()
            if (current != null && current.signedIn) {
                showSignedInView(current)
            } else {
                beginDeviceQrFlow()
            }
        }
    }

    private fun showSignedInView(status: GoogleAuthStatus) {
        pollJob?.cancel()
        groupQrFlow.visibility = View.GONE
        groupSignedIn.visibility = View.VISIBLE
        val displayName = status.accountName.ifBlank { "Tài khoản Google YouTube" }
        txtSignedName.text = displayName
        txtSignedEmail.text = status.accountEmail.ifBlank { "Đã đồng bộ Kênh đăng ký & Playlist" }
        ThumbnailLoader.loadCircularAvatar(imgSignedAvatar, status.accountAvatarUrl, displayName)
    }

    private fun beginDeviceQrFlow() {
        pollJob?.cancel()
        groupSignedIn.visibility = View.GONE
        groupQrFlow.visibility = View.VISIBLE
        btnRefreshQr.visibility = View.GONE
        txtUserCode.text = "ĐANG TẠO..."
        txtQrStatus.text = "Đang lấy Mã QR đăng nhập từ Google..."

        pollJob = dialogScope.launch {
            val codeRes = RustBridge.startGoogleLogin()
            codeRes.onFailure { err ->
                txtUserCode.text = "LỖI KẾT NỐI"
                txtQrStatus.text = err.message ?: "Không thể kết nối máy chủ Google OAuth"
                btnRefreshQr.visibility = View.VISIBLE
            }.onSuccess { codeInfo ->
                txtUserCode.text = codeInfo.userCode
                txtVerifyUrl.text =
                    "1. Dùng điện thoại quét Mã QR hoặc mở ${codeInfo.verificationUrl.removePrefix("https://")}"
                txtQrStatus.text = "Đang chờ bạn bấm 'Cho phép' trên điện thoại..."
                imgQrBitmap.setImageBitmap(renderQrMatrixBitmap(codeInfo.qrSize, codeInfo.qrBits))

                val pollDelayMs = (codeInfo.intervalSec * 1000L).coerceAtLeast(3500L)
                while (isActive) {
                    delay(pollDelayMs)
                    val pollRes = RustBridge.pollGoogleLogin(codeInfo.deviceCode)
                    pollRes.onSuccess { status ->
                        when (status.status) {
                            "signed_in" -> {
                                onAuthChanged(status)
                                showSignedInView(status)
                                return@launch
                            }
                            "expired", "denied" -> {
                                txtQrStatus.text = status.message
                                btnRefreshQr.visibility = View.VISIBLE
                                return@launch
                            }
                            else -> {
                                txtQrStatus.text = status.message
                            }
                        }
                    }.onFailure { err ->
                        txtQrStatus.text = "Đang thử kết nối lại... (${err.message})"
                    }
                }
            }
        }
    }

    private fun renderQrMatrixBitmap(matrixSize: Int, bits: String): Bitmap {
        val scale = 8
        val quietZone = 2
        val totalModules = matrixSize + quietZone * 2
        val pxSize = totalModules * scale
        val bmp = Bitmap.createBitmap(pxSize, pxSize, Bitmap.Config.RGB_565)
        bmp.eraseColor(Color.WHITE)

        for (y in 0 until matrixSize) {
            for (x in 0 until matrixSize) {
                val idx = y * matrixSize + x
                if (idx < bits.length && bits[idx] == '1') {
                    val startX = (x + quietZone) * scale
                    val startY = (y + quietZone) * scale
                    for (dy in 0 until scale) {
                        for (dx in 0 until scale) {
                            bmp.setPixel(startX + dx, startY + dy, Color.BLACK)
                        }
                    }
                }
            }
        }
        return bmp
    }

    override fun onStop() {
        pollJob?.cancel()
        dialogScope.cancel()
        super.onStop()
    }
}
