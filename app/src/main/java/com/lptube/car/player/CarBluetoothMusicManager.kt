package com.lptube.car.player

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BtPhoneDevice(
    val name: String,
    val address: String,
    val isConnected: Boolean
)

data class BluetoothMusicState(
    val bluetoothSupported: Boolean = true,
    val bluetoothEnabled: Boolean = false,
    val permissionGranted: Boolean = true,
    val a2dpSinkSupported: Boolean = false,
    val connectedDeviceName: String? = null,
    val connectedDeviceAddress: String? = null,
    val pairedDevices: List<BtPhoneDevice> = emptyList(),
    val trackTitle: String = "",
    val trackArtist: String = "",
    val isRemotePlaying: Boolean = false,
    val statusHint: String = "Kết nối điện thoại qua Bluetooth để phát nhạc lên loa ô tô"
)

/**
 * Automotive Bluetooth A2DP Sink + AVRCP Controller Bridge (Android 6.0 API 23 -> Android 15 API 35):
 * - Discovers paired phones & detects live A2DP Sink (profile 11 on Android Car Head Units)
 *   as well as standard A2DP / Headset connections via safe reflection.
 * - Captures live Now-Playing track title & artist pushed over AVRCP / Car OEM BT broadcasts.
 * - Sends Play/Pause, Next, Previous commands back to the connected phone via AVRCP / MediaKey
 *   and offers 1-tap launch into the car head unit's hardware Bluetooth DSP audio channel (FYT/SYU,
 *   Topway TS10, XYAuto, MTK, Allwinner) or system Bluetooth pairing settings.
 */
class CarBluetoothMusicManager(private val context: Context) {

    companion object {
        // Hidden AOSP Automotive BluetoothProfile constants for Car Head Units
        private const val PROFILE_A2DP_SINK = 11
        private const val PROFILE_AVRCP_CONTROLLER = 12

        // Known aftermarket Android Car Head Unit BT Music packages (Zestech, OledPro, Teyes, Gotech, TS10, FYT, XYAuto)
        private val CAR_OEM_BT_PACKAGES = listOf(
            "com.syu.bt",
            "com.tw.bt",
            "com.ts.bt",
            "com.qf.btmusic",
            "com.xyauto.bt",
            "com.autochips.bluetooth",
            "com.nwd.android.bt",
            "com.goodocom.gocsdk",
            "com.android.car.media"
        )
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val bluetoothAdapter: BluetoothAdapter? = runCatching {
        val mgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        mgr?.adapter ?: @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter()
    }.getOrNull()

    private var a2dpSinkProxy: BluetoothProfile? = null
    private var a2dpSourceProxy: BluetoothProfile? = null
    private var receiverRegistered = false

    private val _state = MutableStateFlow(BluetoothMusicState())
    val state: StateFlow<BluetoothMusicState> = _state.asStateFlow()

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                BluetoothAdapter.ACTION_STATE_CHANGED,
                BluetoothDevice.ACTION_ACL_CONNECTED,
                BluetoothDevice.ACTION_ACL_DISCONNECTED,
                BluetoothDevice.ACTION_BOND_STATE_CHANGED,
                "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED",
                "android.bluetooth.avrcp-controller.profile.action.CONNECTION_STATE_CHANGED" -> {
                    refreshState()
                }
                "com.android.music.metachanged",
                "com.android.music.playstatechanged",
                "android.bluetooth.avrcp-controller.profile.action.TRACK_EVENT",
                "com.syu.bt.meta",
                "com.tw.bt.meta" -> {
                    val title = intent.getStringExtra("track")
                        ?: intent.getStringExtra("title")
                        ?: intent.getStringExtra("android.media.metadata.TITLE")
                    val artist = intent.getStringExtra("artist")
                        ?: intent.getStringExtra("album")
                        ?: intent.getStringExtra("android.media.metadata.ARTIST")
                    val playing = if (intent.hasExtra("playing")) {
                        intent.getBooleanExtra("playing", _state.value.isRemotePlaying)
                    } else {
                        _state.value.isRemotePlaying
                    }
                    if (!title.isNullOrBlank() || !artist.isNullOrBlank()) {
                        _state.value = _state.value.copy(
                            trackTitle = title?.trim().orEmpty().ifBlank { _state.value.trackTitle },
                            trackArtist = artist?.trim().orEmpty().ifBlank { _state.value.trackArtist },
                            isRemotePlaying = playing
                        )
                    } else {
                        _state.value = _state.value.copy(isRemotePlaying = playing)
                    }
                }
            }
        }
    }

    fun hasBluetoothPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    fun startListening() {
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction("android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED")
                addAction("android.bluetooth.avrcp-controller.profile.action.CONNECTION_STATE_CHANGED")
                addAction("android.bluetooth.avrcp-controller.profile.action.TRACK_EVENT")
                addAction("com.android.music.metachanged")
                addAction("com.android.music.playstatechanged")
                addAction("com.syu.bt.meta")
                addAction("com.tw.bt.meta")
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(btReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    appContext.registerReceiver(btReceiver, filter)
                }
                receiverRegistered = true
            }
        }

        val adapter = bluetoothAdapter
        if (adapter != null && hasBluetoothPermission()) {
            // Probe A2DP Sink proxy (Profile 11 on Android Car Head Units)
            runCatching {
                adapter.getProfileProxy(appContext, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        a2dpSinkProxy = proxy
                        refreshState()
                    }
                    override fun onServiceDisconnected(profile: Int) {
                        a2dpSinkProxy = null
                        refreshState()
                    }
                }, PROFILE_A2DP_SINK)
            }
            // Also probe standard A2DP proxy for connected audio status
            runCatching {
                adapter.getProfileProxy(appContext, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        a2dpSourceProxy = proxy
                        refreshState()
                    }
                    override fun onServiceDisconnected(profile: Int) {
                        a2dpSourceProxy = null
                        refreshState()
                    }
                }, BluetoothProfile.A2DP)
            }
        }
        refreshState()
    }

    fun stopListening() {
        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(btReceiver) }
            receiverRegistered = false
        }
        val adapter = bluetoothAdapter ?: return
        a2dpSinkProxy?.let { proxy ->
            runCatching { adapter.closeProfileProxy(PROFILE_A2DP_SINK, proxy) }
            a2dpSinkProxy = null
        }
        a2dpSourceProxy?.let { proxy ->
            runCatching { adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy) }
            a2dpSourceProxy = null
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshState() {
        val adapter = bluetoothAdapter
        if (adapter == null) {
            _state.value = BluetoothMusicState(
                bluetoothSupported = false,
                statusHint = "Thiết bị này không có phần cứng Bluetooth (ví dụ máy ảo PC)."
            )
            return
        }
        if (!hasBluetoothPermission()) {
            _state.value = _state.value.copy(
                bluetoothSupported = true,
                permissionGranted = false,
                statusHint = "Cần cấp quyền Bluetooth (Android 12+) để đọc danh sách điện thoại đã ghép nối."
            )
            return
        }

        val enabled = runCatching { adapter.isEnabled }.getOrDefault(false)
        if (!enabled) {
            _state.value = _state.value.copy(
                bluetoothSupported = true,
                bluetoothEnabled = false,
                permissionGranted = true,
                connectedDeviceName = null,
                connectedDeviceAddress = null,
                pairedDevices = emptyList(),
                statusHint = "Bluetooth trên đầu xe đang tắt. Hãy bấm 'Mở Cài Đặt Bluetooth' để bật & ghép nối điện thoại."
            )
            return
        }

        val connectedAddresses = HashSet<String>()
        val sinkConnected = runCatching { a2dpSinkProxy?.connectedDevices.orEmpty() }.getOrDefault(emptyList())
        val a2dpConnected = runCatching { a2dpSourceProxy?.connectedDevices.orEmpty() }.getOrDefault(emptyList())
        (sinkConnected + a2dpConnected).forEach { connectedAddresses.add(it.address) }

        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        val deviceList = bonded.map { dev ->
            val isConn = connectedAddresses.contains(dev.address) || isDeviceConnectedReflect(dev)
            BtPhoneDevice(
                name = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: dev.address,
                address = dev.address,
                isConnected = isConn
            )
        }.sortedWith(compareByDescending<BtPhoneDevice> { it.isConnected }.thenBy { it.name.lowercase() })

        val primaryConn = deviceList.firstOrNull { it.isConnected }
        val statusText = when {
            primaryConn != null ->
                "Đã kết nối: ${primaryConn.name} · Bấm Phát trên điện thoại hoặc điều khiển ngay tại đây"
            deviceList.isNotEmpty() ->
                "Chạm vào điện thoại đã ghép nối để kết nối âm thanh A2DP, hoặc mở Cài đặt Bluetooth"
            else ->
                "Chưa có điện thoại nào ghép nối. Bấm 'Ghép nối điện thoại mới' để kết nối."
        }

        _state.value = _state.value.copy(
            bluetoothSupported = true,
            bluetoothEnabled = true,
            permissionGranted = true,
            a2dpSinkSupported = a2dpSinkProxy != null,
            connectedDeviceName = primaryConn?.name,
            connectedDeviceAddress = primaryConn?.address,
            pairedDevices = deviceList,
            statusHint = statusText
        )
    }

    @SuppressLint("MissingPermission")
    fun requestConnectDevice(address: String): Boolean {
        val adapter = bluetoothAdapter ?: return false
        if (!hasBluetoothPermission()) return false
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return false

        // Attempt A2DP Sink connect via reflection on Android Car Head Units
        val sinkOk = a2dpSinkProxy?.let { proxy ->
            runCatching {
                val m = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                m.isAccessible = true
                (m.invoke(proxy, device) as? Boolean) ?: true
            }.getOrDefault(false)
        } ?: false

        val a2dpOk = if (!sinkOk) {
            a2dpSourceProxy?.let { proxy ->
                runCatching {
                    val m = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                    m.isAccessible = true
                    (m.invoke(proxy, device) as? Boolean) ?: true
                }.getOrDefault(false)
            } ?: false
        } else {
            false
        }

        refreshState()
        return sinkOk || a2dpOk
    }

    fun sendPlayPause() {
        dispatchAvrcpKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        _state.value = _state.value.copy(isRemotePlaying = !_state.value.isRemotePlaying)
    }

    fun sendNext() {
        dispatchAvrcpKey(KeyEvent.KEYCODE_MEDIA_NEXT)
        _state.value = _state.value.copy(isRemotePlaying = true)
    }

    fun sendPrevious() {
        dispatchAvrcpKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        _state.value = _state.value.copy(isRemotePlaying = true)
    }

    private fun dispatchAvrcpKey(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        runCatching {
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }

    /**
     * Opens the car head unit's native Bluetooth DSP audio channel if installed (so external BT chip
     * audio routes to the car speakers on Zestech/Teyes/OledPro/FYT/TS10 units), otherwise opens
     * Android's Bluetooth Settings screen directly for 1-tap phone pairing.
     */
    fun openCarBluetoothAudioOrSettings(activityContext: Context): Boolean {
        val pm = activityContext.packageManager
        for (pkg in CAR_OEM_BT_PACKAGES) {
            val launch = pm.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { activityContext.startActivity(launch) }.isSuccess) {
                    return true
                }
            }
        }
        return openSystemBluetoothSettings(activityContext)
    }

    fun openSystemBluetoothSettings(activityContext: Context): Boolean {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { activityContext.startActivity(intent) }.isSuccess
    }

    private fun isDeviceConnectedReflect(device: BluetoothDevice): Boolean {
        return runCatching {
            val m = device.javaClass.getMethod("isConnected")
            (m.invoke(device) as? Boolean) == true
        }.getOrDefault(false)
    }
}
