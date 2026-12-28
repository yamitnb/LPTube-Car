package com.lptube.car

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lptube.car.data.AppUpdateManager
import com.lptube.car.data.CarThemePalette
import com.lptube.car.data.CarWallpaperStyle
import com.lptube.car.data.MediaTrack
import com.lptube.car.data.OfflineDownloadManager
import com.lptube.car.data.ResumeStateStore
import com.lptube.car.data.SourceType
import com.lptube.car.data.StorageOrigin
import com.lptube.car.data.StorageScanner
import com.lptube.car.player.ActiveFeatureMode
import com.lptube.car.player.BluetoothMusicState
import com.lptube.car.player.CarBluetoothMusicManager
import com.lptube.car.player.CarNetworkHelper
import com.lptube.car.player.PlaybackCoordinator
import com.lptube.car.player.PlaybackUiState
import com.lptube.car.rust.GoogleAuthStatus
import com.lptube.car.rust.RustBridge
import com.lptube.car.ui.AmbientGlowHelper
import com.lptube.car.ui.AppUpdateDialog
import com.lptube.car.ui.CarBackdropView
import com.lptube.car.ui.DownloadChoiceDialog
import com.lptube.car.ui.EqualizerBarsView
import com.lptube.car.ui.GoogleLoginDialog
import com.lptube.car.ui.InAppFolderBrowserDialog
import com.lptube.car.ui.MediaListAdapter
import com.lptube.car.ui.SpectrumVisualizerView
import com.lptube.car.ui.ThumbnailLoader
import com.lptube.car.ui.WaveformSeekView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private enum class NavTab { USB_LOCAL, YT_HOME, YT_SUBS, YT_PLAYLISTS, BLUETOOTH }
    private enum class LocalFilter { ALL, USB_ONLY, INTERNAL_ONLY, MP3_ONLY, MP4_ONLY, DOWNLOADED_ONLY }

    companion object {
        private const val REQ_STORAGE_PERMS = 1001
        private const val REQ_VOICE_SEARCH = 1002
        private const val REQ_OPEN_DOCUMENT = 1003
        private const val REQ_OPEN_FOLDER_TREE = 1004
        private const val REQ_BT_PERMS = 1005
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var feedLoadJob: Job? = null

    private lateinit var stateStore: ResumeStateStore
    private lateinit var btManager: CarBluetoothMusicManager
    private lateinit var adapter: MediaListAdapter

    private var currentTab = NavTab.USB_LOCAL
    private var activeFeatureMode = ActiveFeatureMode.LOCAL_STORAGE
    private var localFilter = LocalFilter.ALL
    private var activeYtPresetIdx = 0
    private val ytGuestPresets = listOf(
        "Tất cả" to "home",
        "Lái xe" to "tuyển tập nhạc acoustic lofi chill lái xe đường dài",
        "V-Pop" to "tuyển tập nhạc trẻ vpop mới nhất hay nhất",
        "Bolero" to "liên khúc nhạc vàng bolero trữ tình lái xe",
        "Remix" to "nonstop remix nhạc trẻ bass căng lái xe",
        "Tin tức" to "bản tin thời sự giao thông hôm nay",
        "Kênh ĐK" to "__SUBS__",
        "Playlist" to "__PLAYLISTS__"
    )
    private val ytSignedInPresets = listOf(
        "Dành cho bạn" to "home",
        "Kênh ĐK" to "__SUBS__",
        "Đã thích" to "__LIKED__",
        "Lịch sử" to "__HISTORY__",
        "Playlist" to "__PLAYLISTS__",
        "Lái xe" to "tuyển tập nhạc acoustic lofi chill lái xe đường dài",
        "V-Pop" to "tuyển tập nhạc trẻ vpop mới nhất hay nhất",
        "Bolero" to "liên khúc nhạc vàng bolero trữ tình lái xe"
    )

    private fun activeYtPresets(): List<Pair<String, String>> =
        if (authStatus?.signedIn == true) ytSignedInPresets else ytGuestPresets
    private var allLocalTracks: List<MediaTrack> = emptyList()
    private var currentYtTracks: List<MediaTrack> = emptyList()
    private var openedPlaylistTitle: String? = null
    private var authStatus: GoogleAuthStatus? = null
    private var isVideoFullscreen = false
    private var videoZoomModeIndex = 0 // 0 = FIT (Vừa khung), 1 = ZOOM (Tràn viền), 2 = FILL (Đầy 100%)
    private var pinchZoomScale = 1.0f
    private var fsAutoHideJob: Job? = null
    private var fsZoomBadgeJob: Job? = null
    private var lastLoadedStageTrackId: String? = null
    private var lastDominantArtColor: Int? = null
    private var permissionRequestedOnce = false
    private var suppressSearchTextWatcher = false

    // UI References
    private lateinit var carBackdropView: CarBackdropView
    private lateinit var rootAmbient: View
    private lateinit var dockPanel: View
    private lateinit var browserPanel: View
    private lateinit var stageAlertStrip: View
    private lateinit var txtAppBrand: TextView
    private lateinit var txtDuckAlert: TextView
    private lateinit var txtDownloadHud: TextView
    private lateinit var txtCodecHud: TextView
    private lateinit var imgGoogleAvatar: ImageView
    private lateinit var dotAccountSignedIn: View
    private lateinit var dotUpdateAvailable: View

    private lateinit var navUsb: View
    private lateinit var navYtHome: View
    private lateinit var navBluetooth: View
    private lateinit var icNavUsb: ImageView
    private lateinit var txtNavUsb: TextView
    private lateinit var icNavYtHome: ImageView
    private lateinit var txtNavYtHome: TextView
    private lateinit var icNavBluetooth: ImageView
    private lateinit var txtNavBluetooth: TextView

    private lateinit var txtStageBadge: TextView
    private lateinit var btnModeAudio: View
    private lateinit var btnModeVideo: View
    private lateinit var txtModeAudio: TextView
    private lateinit var txtModeVideo: TextView
    private lateinit var videoStageGroup: View
    private lateinit var playerView: PlayerView
    private lateinit var audioCockpitGroup: View
    private lateinit var stageEqView: EqualizerBarsView
    private lateinit var stageSpectrumView: SpectrumVisualizerView
    private lateinit var imgStageCover: ImageView
    private lateinit var txtAudioCockpitStatus: TextView
    private lateinit var progressBuffering: ProgressBar

    private lateinit var txtNowTitle: TextView
    private lateinit var txtNowSubtitle: TextView
    private lateinit var btnDownloadCurrent: View
    private lateinit var btnQualityCycle: TextView
    private lateinit var waveformSeekView: WaveformSeekView
    private lateinit var txtTimeElapsed: TextView
    private lateinit var txtTimeTotal: TextView
    private lateinit var btnPlayPause: View
    private lateinit var imgPlayPauseIcon: ImageView
    private lateinit var txtPlayPauseLabel: TextView

    private lateinit var editSearch: EditText
    private lateinit var chips: List<TextView>
    private lateinit var recyclerTracks: RecyclerView
    private lateinit var emptyStateGroup: View
    private lateinit var txtEmptyMessage: TextView
    private lateinit var btnEmptyAction: TextView

    // Fullscreen Video Theater & Pinch-to-Zoom Views
    private lateinit var fullscreenVideoOverlay: View
    private lateinit var fullscreenPlayerView: PlayerView
    private lateinit var fsProgressBuffering: ProgressBar
    private lateinit var txtFsZoomBadge: TextView
    private lateinit var fsControlsOverlay: View
    private lateinit var txtFsTitle: TextView
    private lateinit var btnFsQuality: TextView
    private lateinit var btnFsZoomMode: TextView
    private lateinit var fsWaveformSeekView: WaveformSeekView
    private lateinit var txtFsElapsed: TextView
    private lateinit var txtFsTotal: TextView
    private lateinit var btnFsPlayPause: ImageButton

    // Hot-plug Car USB Stick Broadcast Receiver
    private val usbMountReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshLocalAndUsbMedia()
        }
    }

    @OptIn(UnstableApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        CarNetworkHelper.ensureInternetNetworkBound(this)
        RustBridge.ensureInitialized(this)
        stateStore = ResumeStateStore(this)
        btManager = CarBluetoothMusicManager(this)
        PlaybackCoordinator.ensureServiceStarted(this)

        bindViews()
        setupInteractions()
        applyActiveCarTheme()

        checkAndLoadStorage()
        syncGoogleAuthBadge()
        observePlaybackState()
        observeBluetoothState()
        observeDownloadState()
        observeAppUpdateState()
        scheduleStartupUpdateCheck()
        OfflineDownloadManager.onLibraryUpdated = { refreshLocalAndUsbMedia() }
        handleIncomingFileIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingFileIntent(intent)
    }

    @OptIn(UnstableApi::class)
    override fun onStart() {
        super.onStart()
        // Attach active PlayerView in onStart (NOT onResume) so 50/50 Map Split-Screen keeps rendering video seamlessly!
        if (isVideoFullscreen) {
            playerView.player = null
            fullscreenPlayerView.player = PlaybackCoordinator.exoPlayer
        } else {
            fullscreenPlayerView.player = null
            playerView.player = PlaybackCoordinator.exoPlayer
        }

        val usbFilter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addDataScheme("file")
        }
        runCatching { registerReceiver(usbMountReceiver, usbFilter) }
        // Only listen to Bluetooth when the Bluetooth feature is the active exclusive mode
        if (activeFeatureMode == ActiveFeatureMode.BLUETOOTH) {
            btManager.activateBluetoothMode()
        }
    }

    override fun onResume() {
        super.onResume()
        // Automatically rescan if user just returned from Android Settings after granting storage access
        if (allLocalTracks.isEmpty() && hasStoragePermission()) {
            refreshLocalAndUsbMedia(showToast = false)
        }
        if (activeFeatureMode == ActiveFeatureMode.BLUETOOTH) {
            btManager.refreshState()
        }
    }

    override fun onStop() {
        btManager.stopListening()
        runCatching { unregisterReceiver(usbMountReceiver) }
        // Only detach video surface when completely stopped; background audio continues via CarPlaybackService
        playerView.player = null
        fullscreenPlayerView.player = null
        super.onStop()
    }

    override fun onDestroy() {
        OfflineDownloadManager.onLibraryUpdated = null
        uiScope.cancel()
        super.onDestroy()
    }

    @OptIn(UnstableApi::class)
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Re-inflate the exact responsive layout (layout-w520dp-land vs portrait/split-screen)
        // with ZERO playback interruption when rotating or toggling 50/50 split-screen!
        val savedSearch = editSearch.text?.toString().orEmpty()
        val savedItems = adapter.currentItems()
        val savedEmptyMsg = txtEmptyMessage.text?.toString().orEmpty()
        val savedEmptyVisible = emptyStateGroup.visibility == View.VISIBLE
        val savedEmptyBtnVisible = btnEmptyAction.visibility == View.VISIBLE
        val savedEmptyBtnText = btnEmptyAction.text?.toString().orEmpty()

        playerView.player = null
        fullscreenPlayerView.player = null

        setContentView(R.layout.activity_main)
        bindViews()
        setupInteractions()
        applyActiveCarTheme()

        suppressSearchTextWatcher = true
        editSearch.setText(savedSearch)
        editSearch.setSelection(savedSearch.length)
        suppressSearchTextWatcher = false

        txtNavUsb.text = if (allLocalTracks.isNotEmpty()) {
            "USB & Bộ Nhớ (${allLocalTracks.size})"
        } else {
            "USB & Bộ Nhớ"
        }
        updateDockSelectionVisuals()
        when (currentTab) {
            NavTab.USB_LOCAL -> {
                editSearch.setHint(R.string.search_hint_usb)
                updateFilterChipVisuals()
            }
            NavTab.BLUETOOTH -> {
                editSearch.setHint(R.string.search_hint_bt)
                updateBluetoothChipVisuals()
            }
            else -> {
                editSearch.setHint(R.string.search_hint_yt)
                updateYouTubeChipVisuals()
            }
        }

        adapter.submitList(savedItems)
        if (savedEmptyVisible && savedItems.isEmpty()) {
            recyclerTracks.visibility = View.GONE
            emptyStateGroup.visibility = View.VISIBLE
            txtEmptyMessage.text = savedEmptyMsg
            btnEmptyAction.text = savedEmptyBtnText
            btnEmptyAction.visibility = if (savedEmptyBtnVisible) View.VISIBLE else View.GONE
        } else {
            emptyStateGroup.visibility = View.GONE
            recyclerTracks.visibility = View.VISIBLE
        }

        authStatus?.let { updateAccountButtonText(it) }
        dotUpdateAvailable.visibility =
            if (AppUpdateManager.state.value.updateInfo?.isUpdateAvailable == true) View.VISIBLE else View.GONE
        val dl = OfflineDownloadManager.state.value
        txtDownloadHud.visibility = if (dl.isDownloading) View.VISIBLE else View.GONE
        if (dl.isDownloading) txtDownloadHud.text = dl.statusBadge
        updateStageAlertStripVisibility()

        lastLoadedStageTrackId = null
        if (isVideoFullscreen) {
            fullscreenVideoOverlay.visibility = View.VISIBLE
            fullscreenPlayerView.player = PlaybackCoordinator.exoPlayer
            applyVideoZoomTransform(showBadge = false)
            setImmersiveSystemBars(true)
        } else {
            fullscreenVideoOverlay.visibility = View.GONE
            playerView.player = PlaybackCoordinator.exoPlayer
        }
        renderPlaybackUi(PlaybackCoordinator.state.value)
    }

    @OptIn(UnstableApi::class)
    private fun bindViews() {
        carBackdropView = findViewById(R.id.carBackdropView)
        rootAmbient = findViewById(R.id.rootAmbientContainer)
        dockPanel = findViewById(R.id.dockPanel)
        browserPanel = findViewById(R.id.browserPanel)
        stageAlertStrip = findViewById(R.id.stageAlertStrip)
        txtAppBrand = findViewById(R.id.txtAppBrand)
        txtDuckAlert = findViewById(R.id.txtDuckAlert)
        txtDownloadHud = findViewById(R.id.txtDownloadHud)
        txtCodecHud = findViewById(R.id.txtCodecHud)
        imgGoogleAvatar = findViewById(R.id.imgGoogleAvatar)
        dotAccountSignedIn = findViewById(R.id.dotAccountSignedIn)
        dotUpdateAvailable = findViewById(R.id.dotUpdateAvailable)

        navUsb = findViewById(R.id.navUsb)
        navYtHome = findViewById(R.id.navYtHome)
        navBluetooth = findViewById(R.id.navBluetooth)
        icNavUsb = findViewById(R.id.icNavUsb)
        txtNavUsb = findViewById(R.id.txtNavUsb)
        icNavYtHome = findViewById(R.id.icNavYtHome)
        txtNavYtHome = findViewById(R.id.txtNavYtHome)
        icNavBluetooth = findViewById(R.id.icNavBluetooth)
        txtNavBluetooth = findViewById(R.id.txtNavBluetooth)

        txtStageBadge = findViewById(R.id.txtStageBadge)
        btnModeAudio = findViewById(R.id.btnModeAudio)
        btnModeVideo = findViewById(R.id.btnModeVideo)
        txtModeAudio = findViewById(R.id.txtModeAudio)
        txtModeVideo = findViewById(R.id.txtModeVideo)
        videoStageGroup = findViewById(R.id.videoStageGroup)
        videoStageGroup.clipToOutline = true
        playerView = findViewById(R.id.playerView)
        playerView.useController = false
        audioCockpitGroup = findViewById(R.id.audioCockpitGroup)
        stageEqView = findViewById(R.id.stageEqView)
        stageSpectrumView = findViewById(R.id.stageSpectrumView)
        imgStageCover = findViewById(R.id.imgStageCover)
        ThumbnailLoader.loadAppLogoInto(imgStageCover)
        txtAudioCockpitStatus = findViewById(R.id.txtAudioCockpitStatus)
        progressBuffering = findViewById(R.id.progressBuffering)

        txtNowTitle = findViewById(R.id.txtNowTitle)
        txtNowSubtitle = findViewById(R.id.txtNowSubtitle)
        btnDownloadCurrent = findViewById(R.id.btnDownloadCurrent)
        btnQualityCycle = findViewById(R.id.btnQualityCycle)
        waveformSeekView = findViewById(R.id.waveformSeekView)
        txtTimeElapsed = findViewById(R.id.txtTimeElapsed)
        txtTimeTotal = findViewById(R.id.txtTimeTotal)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        imgPlayPauseIcon = findViewById(R.id.imgPlayPauseIcon)
        txtPlayPauseLabel = findViewById(R.id.txtPlayPauseLabel)

        editSearch = findViewById(R.id.editSearch)
        chips = listOf(
            findViewById(R.id.chipFilter1),
            findViewById(R.id.chipFilter2),
            findViewById(R.id.chipFilter3),
            findViewById(R.id.chipFilter4),
            findViewById(R.id.chipFilter5),
            findViewById(R.id.chipFilter6),
            findViewById(R.id.chipFilter7),
            findViewById(R.id.chipFilter8)
        )
        recyclerTracks = findViewById(R.id.recyclerTracks)
        emptyStateGroup = findViewById(R.id.emptyStateGroup)
        txtEmptyMessage = findViewById(R.id.txtEmptyMessage)
        btnEmptyAction = findViewById(R.id.btnEmptyAction)

        fullscreenVideoOverlay = findViewById(R.id.fullscreenVideoOverlay)
        fullscreenPlayerView = findViewById(R.id.fullscreenPlayerView)
        fullscreenPlayerView.useController = false
        fsProgressBuffering = findViewById(R.id.fsProgressBuffering)
        txtFsZoomBadge = findViewById(R.id.txtFsZoomBadge)
        fsControlsOverlay = findViewById(R.id.fsControlsOverlay)
        txtFsTitle = findViewById(R.id.txtFsTitle)
        btnFsQuality = findViewById(R.id.btnFsQuality)
        btnFsZoomMode = findViewById(R.id.btnFsZoomMode)
        fsWaveformSeekView = findViewById(R.id.fsWaveformSeekView)
        fsWaveformSeekView.setInactiveColor(0x4DFFFFFF)
        txtFsElapsed = findViewById(R.id.txtFsElapsed)
        txtFsTotal = findViewById(R.id.txtFsTotal)
        btnFsPlayPause = findViewById(R.id.btnFsPlayPause)

        adapter = MediaListAdapter(
            onTrackClicked = { clicked -> onMediaItemTapped(clicked) },
            onDownloadClicked = { track -> promptOfflineDownload(track) },
            onDeleteClicked = { track ->
                if (track.sourceType == SourceType.BLUETOOTH_PHONE) {
                    promptRemoveBluetoothDevice(track)
                }
            }
        )
        recyclerTracks.layoutManager = LinearLayoutManager(this)
        recyclerTracks.adapter = adapter

        rootAmbient.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            applyRuntimeResponsiveGuard(v.width, v.height)
        }
        rootAmbient.post {
            applyRuntimeResponsiveGuard(rootAmbient.width, rootAmbient.height)
        }
    }

    private fun applyRuntimeResponsiveGuard(widthPx: Int, heightPx: Int) {
        if (widthPx <= 0 || heightPx <= 0) return
        val density = resources.displayMetrics.density
        val wDp = widthPx / density
        val hDp = heightPx / density
        val isTwoColumn = wDp >= 520f && wDp > hDp

        // Show live musical spectrum ribbon whenever vertical space allows, and auto-hide on
        // ultra-short car head units (< 395dp usable height) so track info & controls never clip.
        val showSpectrum = if (isTwoColumn) hDp >= 395f else hDp >= 640f
        val targetSpecVis = if (showSpectrum) View.VISIBLE else View.GONE
        if (stageSpectrumView.visibility != targetSpecVis) {
            stageSpectrumView.visibility = targetSpecVis
        }

        // On ultra-narrow 2-column screens (e.g. 800x480@240dpi = 533dp wide), show crisp icon-only
        // Play/Pause so buttons never truncate text when the Download button is also visible.
        val showPlayLabel = !isTwoColumn || wDp >= 590f
        val targetPlayLabelVis = if (showPlayLabel) View.VISIBLE else View.GONE
        if (txtPlayPauseLabel.visibility != targetPlayLabelVis) {
            txtPlayPauseLabel.visibility = targetPlayLabelVis
        }
    }

    private fun updateStageAlertStripVisibility() {
        val anyVisible = txtDownloadHud.visibility == View.VISIBLE || txtDuckAlert.visibility == View.VISIBLE
        stageAlertStrip.visibility = if (anyVisible) View.VISIBLE else View.GONE
    }

    private fun setupInteractions() {
        navUsb.setOnClickListener { switchTab(NavTab.USB_LOCAL) }
        navYtHome.setOnClickListener { switchTab(NavTab.YT_HOME) }
        navBluetooth.setOnClickListener { switchTab(NavTab.BLUETOOTH) }

        findViewById<View>(R.id.btnGoogleAccount).setOnClickListener { openGoogleQrDialog() }
        findViewById<View>(R.id.btnAppUpdate).setOnClickListener { openAppUpdateDialog(autoCheck = true) }

        findViewById<View>(R.id.btnRescanStorage).setOnClickListener {
            triggerManualOfflineScan()
        }
        findViewById<View>(R.id.btnPickFolder).setOnClickListener { openInAppFolderBrowser() }

        btnModeAudio.setOnClickListener { PlaybackCoordinator.setAudioOnly(true) }
        btnModeVideo.setOnClickListener { PlaybackCoordinator.setAudioOnly(false) }
        findViewById<View>(R.id.btnFullscreen).setOnClickListener { toggleVideoFullscreen() }
        // 1-tap directly on small video preview opens True 100% Fullscreen Video immediately!
        playerView.setOnClickListener {
            val st = PlaybackCoordinator.state.value
            if (!st.audioOnly && st.currentTrack?.isVideoCapable == true && !isVideoFullscreen) {
                toggleVideoFullscreen()
            }
        }
        setupFullscreenVideoInteractions()

        btnQualityCycle.setOnClickListener { PlaybackCoordinator.cycleResolution() }
        btnDownloadCurrent.setOnClickListener {
            val active = PlaybackCoordinator.state.value.currentTrack
            if (active != null && active.sourceType == SourceType.YOUTUBE_VIDEO && !active.isLive) {
                promptOfflineDownload(active)
            }
        }
        txtDownloadHud.setOnClickListener {
            if (OfflineDownloadManager.state.value.isDownloading) {
                OfflineDownloadManager.cancelCurrentAndClear()
                Toast.makeText(this, "Đã hủy lượt tải xuống", Toast.LENGTH_SHORT).show()
            }
        }
        waveformSeekView.onSeekFractionListener = { frac -> PlaybackCoordinator.seekToFraction(frac) }

        findViewById<View>(R.id.btnPrev).setOnClickListener {
            if (activeFeatureMode == ActiveFeatureMode.BLUETOOTH) {
                btManager.sendPrevious()
            } else {
                PlaybackCoordinator.skipPrevious()
            }
        }
        btnPlayPause.setOnClickListener {
            if (activeFeatureMode == ActiveFeatureMode.BLUETOOTH) {
                btManager.sendPlayPause()
            } else {
                val activeTrack = PlaybackCoordinator.state.value.currentTrack
                if (activeTrack == null) {
                    val playable = adapter.currentItems().filter {
                        it.sourceType != SourceType.YOUTUBE_PLAYLIST &&
                            it.sourceType != SourceType.BLUETOOTH_PHONE
                    }
                    val first = playable.firstOrNull()
                    if (first != null) {
                        onMediaItemTapped(first)
                    } else {
                        PlaybackCoordinator.togglePlayPause()
                    }
                } else {
                    PlaybackCoordinator.togglePlayPause()
                }
            }
        }
        findViewById<View>(R.id.btnNext).setOnClickListener {
            if (activeFeatureMode == ActiveFeatureMode.BLUETOOTH) {
                btManager.sendNext()
            } else {
                PlaybackCoordinator.skipNext()
            }
        }

        findViewById<View>(R.id.btnSearchSubmit).setOnClickListener {
            hideKeyboard()
            performSearchSubmit()
        }
        findViewById<View>(R.id.btnVoiceSearch).setOnClickListener { launchCarVoiceSearch() }

        editSearch.setOnEditorActionListener { _, actionId, event ->
            val isEnter = (event?.keyCode == KeyEvent.KEYCODE_ENTER ||
                event?.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
                event.action == KeyEvent.ACTION_DOWN
            val isImeSubmit = actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEND
            if (isImeSubmit || isEnter) {
                hideKeyboard()
                performSearchSubmit()
                true
            } else {
                false
            }
        }

        editSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (suppressSearchTextWatcher) return
                when (currentTab) {
                    NavTab.USB_LOCAL -> applyLocalFiltersAndDisplay()
                    NavTab.BLUETOOTH -> renderBluetoothUi(btManager.state.value)
                    else -> Unit
                }
            }
        })

        val filterValues = LocalFilter.entries
        chips.forEachIndexed { idx, chipView ->
            chipView.setOnClickListener {
                if (currentTab == NavTab.USB_LOCAL) {
                    if (idx < filterValues.size) {
                        localFilter = filterValues[idx]
                        updateFilterChipVisuals()
                        applyLocalFiltersAndDisplay()
                    }
                } else if (currentTab == NavTab.BLUETOOTH) {
                    when (idx) {
                        0 -> btManager.refreshState()
                        1 -> btManager.openSystemBluetoothSettings(this)
                        2 -> {
                            btManager.openCarBluetoothAudioOrSettings(this)
                            Toast.makeText(this, "Mở kênh âm thanh Bluetooth đầu xe", Toast.LENGTH_SHORT).show()
                        }
                        3 -> {
                            btManager.refreshState()
                            Toast.makeText(this, "Đã làm mới danh sách điện thoại Bluetooth", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else if (idx == 0 && openedPlaylistTitle != null) {
                    openedPlaylistTitle = null
                    val plIdx = activeYtPresets().indexOfFirst { it.second == "__PLAYLISTS__" }.coerceAtLeast(0)
                    activeYtPresetIdx = plIdx
                    loadYouTubeSection(NavTab.YT_PLAYLISTS)
                } else {
                    val presets = activeYtPresets()
                    if (idx < presets.size) {
                        openedPlaylistTitle = null
                        activeYtPresetIdx = idx
                        val (_, feedQuery) = presets[idx]
                        when (feedQuery) {
                            "__SUBS__" -> {
                                currentTab = NavTab.YT_SUBS
                                loadYouTubeSection(NavTab.YT_SUBS)
                            }
                            "__LIKED__" -> {
                                currentTab = NavTab.YT_HOME
                                loadYouTubeSection(NavTab.YT_HOME, customFeedKind = "liked")
                            }
                            "__HISTORY__" -> {
                                currentTab = NavTab.YT_HOME
                                loadYouTubeSection(NavTab.YT_HOME, customFeedKind = "history")
                            }
                            "__PLAYLISTS__" -> {
                                currentTab = NavTab.YT_PLAYLISTS
                                loadYouTubeSection(NavTab.YT_PLAYLISTS)
                            }
                            else -> {
                                currentTab = NavTab.YT_HOME
                                loadYouTubeSection(NavTab.YT_HOME, customFeedKind = feedQuery)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun applyActiveCarTheme() {
        val palette = CarThemePalette.LP_SIGNATURE
        val lpCanvas = CarWallpaperStyle.LP_BRAND_AURORA
        waveformSeekView.setGradientColors(lpCanvas.orbPrimary, palette.accentColor, lpCanvas.orbAccent)
        fsWaveformSeekView.setGradientColors(lpCanvas.orbPrimary, palette.accentColor, lpCanvas.orbAccent)
        stageEqView.setBarColor(palette.accentColor)
        stageSpectrumView.setPaletteColors(palette.accentColor, lpCanvas.orbPrimary)
        adapter.setAccentColor(palette.accentColor)
        carBackdropView.setWallpaperStyle(lpCanvas)
        AmbientGlowHelper.applyHeroCardAura(audioCockpitGroup, palette.accentColor, lpCanvas.orbAccent)
    }

    private fun updateDockSelectionVisuals() {
        val isOfflineTab = (currentTab == NavTab.USB_LOCAL)
        val isBtTab = (currentTab == NavTab.BLUETOOTH)
        val isYtTab = (!isOfflineTab && !isBtTab)

        navUsb.setBackgroundResource(
            if (isOfflineTab) R.drawable.bg_dock_item_active else R.drawable.bg_dock_item_idle
        )
        navYtHome.setBackgroundResource(
            if (isYtTab) R.drawable.bg_dock_item_active else R.drawable.bg_dock_item_idle
        )
        navBluetooth.setBackgroundResource(
            if (isBtTab) R.drawable.bg_dock_item_active else R.drawable.bg_dock_item_idle
        )
        val activeDockFg = 0xFFFFFFFF.toInt()
        val idleDockFg = 0xFF334155.toInt()
        icNavUsb.setColorFilter(if (isOfflineTab) activeDockFg else idleDockFg)
        txtNavUsb.setTextColor(if (isOfflineTab) activeDockFg else idleDockFg)
        icNavYtHome.setColorFilter(if (isYtTab) activeDockFg else idleDockFg)
        txtNavYtHome.setTextColor(if (isYtTab) activeDockFg else idleDockFg)
        icNavBluetooth.setColorFilter(if (isBtTab) activeDockFg else idleDockFg)
        txtNavBluetooth.setTextColor(if (isBtTab) activeDockFg else idleDockFg)
    }

    private fun navTabToFeatureMode(tab: NavTab): ActiveFeatureMode = when (tab) {
        NavTab.USB_LOCAL -> ActiveFeatureMode.LOCAL_STORAGE
        NavTab.BLUETOOTH -> ActiveFeatureMode.BLUETOOTH
        else -> ActiveFeatureMode.YOUTUBE
    }

    /**
     * Enforces strict single-feature exclusive operation:
     * - LOCAL_STORAGE active -> shuts down YouTube playback/loading AND pauses/disconnects Bluetooth music.
     * - YOUTUBE active       -> shuts down Local Storage playback AND pauses/disconnects Bluetooth music.
     * - BLUETOOTH active     -> shuts down both Local Storage & YouTube completely AND releases AudioFocus
     *                           so phone Bluetooth audio plays uninterrupted without 1-second focus cutoffs.
     */
    private fun activateExclusiveFeature(target: ActiveFeatureMode) {
        val currentTrack = PlaybackCoordinator.state.value.currentTrack
        val modeChanged = (target != activeFeatureMode)

        when (target) {
            ActiveFeatureMode.LOCAL_STORAGE -> {
                if (modeChanged) {
                    feedLoadJob?.cancel()
                    feedLoadJob = null
                }
                btManager.deactivateBluetoothMode()
                PlaybackCoordinator.setBluetoothExclusiveMode(false)

                val isForeignTrack = currentTrack != null &&
                    currentTrack.sourceType != SourceType.LOCAL_AUDIO &&
                    currentTrack.sourceType != SourceType.LOCAL_VIDEO
                if (isForeignTrack || (modeChanged && activeFeatureMode != ActiveFeatureMode.LOCAL_STORAGE)) {
                    if (isVideoFullscreen) toggleVideoFullscreen()
                    if (isForeignTrack) {
                        PlaybackCoordinator.stopAndReleaseForModeSwitch(
                            clearCurrentTrack = true,
                            releaseAudioFocus = false
                        )
                        lastLoadedStageTrackId = null
                    }
                }
            }
            ActiveFeatureMode.YOUTUBE -> {
                btManager.deactivateBluetoothMode()
                PlaybackCoordinator.setBluetoothExclusiveMode(false)

                val isForeignTrack = currentTrack != null &&
                    currentTrack.sourceType != SourceType.YOUTUBE_VIDEO
                if (isForeignTrack || (modeChanged && activeFeatureMode == ActiveFeatureMode.LOCAL_STORAGE)) {
                    if (isVideoFullscreen) toggleVideoFullscreen()
                    if (isForeignTrack) {
                        PlaybackCoordinator.stopAndReleaseForModeSwitch(
                            clearCurrentTrack = true,
                            releaseAudioFocus = false
                        )
                        lastLoadedStageTrackId = null
                    }
                }
            }
            ActiveFeatureMode.BLUETOOTH -> {
                if (isVideoFullscreen) toggleVideoFullscreen()
                feedLoadJob?.cancel()
                feedLoadJob = null

                PlaybackCoordinator.setBluetoothExclusiveMode(true)
                PlaybackCoordinator.stopAndReleaseForModeSwitch(
                    clearCurrentTrack = true,
                    releaseAudioFocus = true
                )
                lastLoadedStageTrackId = null
                btManager.activateBluetoothMode()
            }
        }
        activeFeatureMode = target
    }

    private fun switchTab(tab: NavTab) {
        val targetMode = navTabToFeatureMode(tab)
        activateExclusiveFeature(targetMode)

        currentTab = tab
        openedPlaylistTitle = null
        if (tab == NavTab.YT_HOME) {
            activeYtPresetIdx = 0
        }

        updateDockSelectionVisuals()

        when (tab) {
            NavTab.USB_LOCAL -> {
                editSearch.setHint(R.string.search_hint_usb)
                updateFilterChipVisuals()
                applyLocalFiltersAndDisplay()
                renderPlaybackUi(PlaybackCoordinator.state.value)
            }
            NavTab.BLUETOOTH -> {
                editSearch.setHint(R.string.search_hint_bt)
                requestBluetoothPermissionIfNeeded()
                btManager.refreshState()
                updateBluetoothChipVisuals()
                renderBluetoothUi(btManager.state.value)
            }
            else -> {
                editSearch.setHint(R.string.search_hint_yt)
                loadYouTubeSection(tab)
                renderPlaybackUi(PlaybackCoordinator.state.value)
            }
        }
    }

    private fun promptRemoveBluetoothDevice(deviceTrack: MediaTrack) {
        val dialog = AlertDialog.Builder(this)
            .setTitle("Xóa thiết bị Bluetooth?")
            .setMessage(
                "Xóa \"${deviceTrack.title}\" (${deviceTrack.uriOrVideoId}) khỏi danh sách đã ghép nối?\n\n" +
                    "Thiết bị sẽ bị ngắt kết nối & hủy ghép nối. Bạn có thể ghép nối lại bất cứ lúc nào."
            )
            .setPositiveButton("Xóa thiết bị") { _, _ ->
                btManager.removePairedDevice(deviceTrack.uriOrVideoId)
                Toast.makeText(
                    this,
                    "Đã xóa \"${deviceTrack.title}\" khỏi danh sách Bluetooth",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Hủy", null)
            .create()
        dialog.show()
    }

    private fun requestBluetoothPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !btManager.hasBluetoothPermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT),
                REQ_BT_PERMS
            )
        }
    }

    private fun updateBluetoothChipVisuals() {
        val btLabels = listOf(
            "Điện thoại đã ghép",
            "Ghép nối mới",
            "Kênh loa BT xe",
            "Làm mới"
        )
        chips.forEachIndexed { idx, tv ->
            if (idx < btLabels.size) {
                tv.visibility = View.VISIBLE
                tv.text = btLabels[idx]
                tv.setBackgroundResource(
                    if (idx == 0) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle
                )
                tv.setTextColor(
                    if (idx == 0) 0xFFFFFFFF.toInt()
                    else ContextCompat.getColor(this, R.color.car_text_secondary)
                )
            } else {
                tv.visibility = View.GONE
            }
        }
    }

    private fun observeBluetoothState() {
        uiScope.launch {
            btManager.state.collectLatest { bt ->
                if (currentTab == NavTab.BLUETOOTH) {
                    renderBluetoothUi(bt)
                }
            }
        }
    }

    private fun renderBluetoothUi(bt: BluetoothMusicState) {
        if (currentTab != NavTab.BLUETOOTH) return
        updateBluetoothChipVisuals()

        // Left Hero Stage mirrors live Bluetooth Phone & AVRCP track metadata
        txtStageBadge.text = "BT A2DP"
        videoStageGroup.visibility = View.GONE
        audioCockpitGroup.visibility = View.VISIBLE
        btnDownloadCurrent.visibility = View.GONE
        progressBuffering.visibility = View.GONE

        val connectedPhone = bt.connectedDeviceName
        txtAudioCockpitStatus.text = when {
            connectedPhone != null && bt.isRemotePlaying -> "Đang phát Bluetooth · $connectedPhone"
            connectedPhone != null -> "Đã kết nối Bluetooth · $connectedPhone"
            else -> "Bluetooth độc lập · Bộ nhớ & YouTube đã tắt"
        }
        txtNowTitle.text = when {
            bt.trackTitle.isNotBlank() -> bt.trackTitle
            connectedPhone != null -> "Phát nhạc từ $connectedPhone"
            else -> "Kết nối điện thoại qua Bluetooth"
        }
        txtNowSubtitle.text = when {
            bt.trackArtist.isNotBlank() -> "${bt.trackArtist} · Điều khiển AVRCP trên màn xe"
            else -> bt.statusHint
        }
        val playIconRes = if (bt.isRemotePlaying) R.drawable.ic_pause else R.drawable.ic_play
        imgPlayPauseIcon.setImageResource(playIconRes)
        txtPlayPauseLabel.text = if (bt.isRemotePlaying) "Tạm dừng" else "Phát BT"
        stageEqView.setAnimating(bt.isRemotePlaying)
        stageSpectrumView.setAnimating(bt.isRemotePlaying)
        txtTimeElapsed.text = "BT"
        txtTimeTotal.text = if (connectedPhone != null) "A2DP" else "--:--"
        waveformSeekView.setProgressFraction(if (bt.isRemotePlaying) 0.5f else 0f)

        val btTileTrack = MediaTrack(
            id = "bt_stage_${connectedPhone ?: "idle"}",
            title = connectedPhone ?: "Bluetooth Phone",
            subtitle = "",
            durationText = "BT",
            durationSec = 0L,
            uriOrVideoId = "",
            sourceType = SourceType.BLUETOOTH_PHONE,
            storageOrigin = StorageOrigin.BLUETOOTH
        )
        if (lastLoadedStageTrackId != btTileTrack.id) {
            lastLoadedStageTrackId = btTileTrack.id
            ThumbnailLoader.loadInto(imgStageCover, btTileTrack)
            val btBlue = 0xFF0EA5E9.toInt()
            carBackdropView.setDynamicArtworkTint(btBlue)
            AmbientGlowHelper.applyHeroCardAura(audioCockpitGroup, btBlue, 0xFF6366F1.toInt())
            stageSpectrumView.setPaletteColors(btBlue, 0xFF6366F1.toInt())
        }

        // Right List shows paired phones filtered by search query
        val q = editSearch.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val phoneItems = bt.pairedDevices
            .filter { q.isEmpty() || it.name.lowercase(Locale.ROOT).contains(q) }
            .map { dev ->
                MediaTrack(
                    id = "bt_${dev.address}",
                    title = dev.name,
                    subtitle = if (dev.isConnected) {
                        "Đã kết nối âm thanh A2DP · Chạm để mở kênh loa BT"
                    } else {
                        "Đã ghép nối (${dev.address}) · Chạm để kết nối"
                    },
                    durationText = if (dev.isConnected) "Đã kết nối" else "Kết nối",
                    durationSec = 0L,
                    uriOrVideoId = dev.address,
                    sourceType = SourceType.BLUETOOTH_PHONE,
                    storageOrigin = StorageOrigin.BLUETOOTH
                )
            }

        adapter.submitList(phoneItems)
        val connectedId = bt.connectedDeviceAddress?.let { "bt_$it" }
        adapter.setActiveTrack(connectedId, bt.isRemotePlaying)

        if (phoneItems.isEmpty()) {
            recyclerTracks.visibility = View.GONE
            emptyStateGroup.visibility = View.VISIBLE
            txtEmptyMessage.text = bt.statusHint
            btnEmptyAction.visibility = View.VISIBLE
            if (!bt.permissionGranted) {
                btnEmptyAction.text = "Cấp Quyền Bluetooth"
                btnEmptyAction.setOnClickListener { requestBluetoothPermissionIfNeeded() }
            } else {
                btnEmptyAction.text = "Mở Cài Đặt Bluetooth & Ghép Nối Điện Thoại"
                btnEmptyAction.setOnClickListener { btManager.openSystemBluetoothSettings(this) }
            }
        } else {
            emptyStateGroup.visibility = View.GONE
            recyclerTracks.visibility = View.VISIBLE
        }
    }

    private fun updateFilterChipVisuals() {
        if (currentTab != NavTab.USB_LOCAL) return
        val usbCount = allLocalTracks.count { it.storageOrigin == StorageOrigin.USB_DRIVE }
        val intCount = allLocalTracks.count { it.storageOrigin == StorageOrigin.INTERNAL }
        val dlCount = allLocalTracks.count { it.folderPath.contains("LPTubeCar", ignoreCase = true) }
        val labels = listOf(
            "Tất cả (${allLocalTracks.size})",
            "USB ($usbCount)",
            "Bộ nhớ ($intCount)",
            "Chỉ MP3",
            "Chỉ MP4",
            "Đã tải ($dlCount)"
        )
        val activeIdx = localFilter.ordinal
        chips.forEachIndexed { i, tv ->
            if (i < labels.size) {
                tv.visibility = View.VISIBLE
                tv.text = labels[i]
                tv.setBackgroundResource(
                    if (i == activeIdx) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle
                )
                tv.setTextColor(
                    if (i == activeIdx) 0xFFFFFFFF.toInt()
                    else ContextCompat.getColor(this, R.color.car_text_secondary)
                )
            } else {
                tv.visibility = View.GONE
            }
        }
    }

    private fun applyLocalFiltersAndDisplay() {
        val q = editSearch.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val filtered = allLocalTracks.filter { item ->
            val passFilter = when (localFilter) {
                LocalFilter.ALL -> true
                LocalFilter.USB_ONLY -> item.storageOrigin == StorageOrigin.USB_DRIVE
                LocalFilter.INTERNAL_ONLY -> item.storageOrigin == StorageOrigin.INTERNAL
                LocalFilter.MP3_ONLY -> item.sourceType == SourceType.LOCAL_AUDIO
                LocalFilter.MP4_ONLY -> item.sourceType == SourceType.LOCAL_VIDEO
                LocalFilter.DOWNLOADED_ONLY -> item.folderPath.contains("LPTubeCar", ignoreCase = true)
            }
            val passQuery = q.isEmpty() ||
                item.title.lowercase(Locale.ROOT).contains(q) ||
                item.subtitle.lowercase(Locale.ROOT).contains(q)
            passFilter && passQuery
        }

        adapter.submitList(filtered)
        if (filtered.isEmpty()) {
            recyclerTracks.visibility = View.GONE
            emptyStateGroup.visibility = View.VISIBLE
            val typedQuery = editSearch.text?.toString()?.trim().orEmpty()
            when {
                typedQuery.isNotEmpty() -> {
                    txtEmptyMessage.text = "Không có bài '$typedQuery' trong bộ nhớ xe. Bạn muốn tìm trên YouTube?"
                    btnEmptyAction.text = "Tìm '$typedQuery' trên YouTube"
                    btnEmptyAction.visibility = View.VISIBLE
                    btnEmptyAction.setOnClickListener {
                        switchTab(NavTab.YT_HOME)
                        editSearch.setText(typedQuery)
                        performSearchSubmit()
                    }
                }
                !hasStoragePermission() -> {
                    txtEmptyMessage.text =
                        "Cần cấp quyền Bộ nhớ để đọc file MP3/MP4 có sẵn trên đầu xe (hoặc bấm 'Chọn Thư Mục' ở góc trên)."
                    btnEmptyAction.text =
                        if (permissionRequestedOnce) "Mở Cài Đặt Cấp Quyền Bộ Nhớ" else "Cấp Quyền Đọc MP3 & USB"
                    btnEmptyAction.visibility = View.VISIBLE
                    btnEmptyAction.setOnClickListener {
                        if (permissionRequestedOnce &&
                            !ActivityCompat.shouldShowRequestPermissionRationale(
                                this,
                                Manifest.permission.READ_EXTERNAL_STORAGE
                            )
                        ) {
                            openSystemStoragePermissionSettings()
                        } else {
                            checkAndLoadStorage()
                        }
                    }
                }
                else -> {
                    val needAllFiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        !Environment.isExternalStorageManager()
                    if (needAllFiles) {
                        txtEmptyMessage.text =
                            "Đầu xe đang dùng Android ${Build.VERSION.RELEASE} giới hạn đọc thư mục ngoài. Hãy bấm nút dưới để bật 'Quyền đọc tất cả tệp' hoặc bấm 'Duyệt Thư Mục'."
                        btnEmptyAction.text = "Bật Quyền Đọc Toàn Bộ File MP3/MP4"
                        btnEmptyAction.visibility = View.VISIBLE
                        btnEmptyAction.setOnClickListener { openSystemStoragePermissionSettings() }
                    } else {
                        txtEmptyMessage.text =
                            "Chưa thấy file nhạc trong thư mục mặc định. Hãy bấm nút dưới để duyệt chọn thư mục chứa MP3/MP4 trên bộ nhớ xe hoặc USB."
                        btnEmptyAction.text = "Duyệt Bộ Nhớ Xe & Chọn Thư Mục"
                        btnEmptyAction.visibility = View.VISIBLE
                        btnEmptyAction.setOnClickListener { openInAppFolderBrowser() }
                    }
                }
            }
        } else {
            emptyStateGroup.visibility = View.GONE
            recyclerTracks.visibility = View.VISIBLE
        }
    }

    private fun updateYouTubeChipVisuals() {
        val presets = activeYtPresets()
        if (openedPlaylistTitle == null) {
            chips.forEachIndexed { index, tv ->
                if (index < presets.size) {
                    val selected = (index == activeYtPresetIdx)
                    tv.visibility = View.VISIBLE
                    tv.text = presets[index].first
                    tv.setBackgroundResource(
                        if (selected) R.drawable.bg_chip_rose_selected else R.drawable.bg_chip_idle
                    )
                    tv.setTextColor(
                        if (selected) 0xFFFFFFFF.toInt()
                        else ContextCompat.getColor(this, R.color.car_text_secondary)
                    )
                } else {
                    tv.visibility = View.GONE
                }
            }
        } else {
            chips.forEachIndexed { index, tv ->
                if (index == 0) {
                    tv.visibility = View.VISIBLE
                    tv.setBackgroundResource(R.drawable.bg_chip_rose_selected)
                    tv.setTextColor(0xFFFFFFFF.toInt())
                    tv.text = "← Quay lại Playlist ($openedPlaylistTitle)"
                } else {
                    tv.visibility = View.GONE
                }
            }
        }
    }

    private fun loadYouTubeSection(tab: NavTab, customFeedKind: String? = null) {
        feedLoadJob?.cancel()
        updateYouTubeChipVisuals()

        val signedIn = authStatus?.signedIn == true
        val requiresAccount = (tab == NavTab.YT_SUBS || tab == NavTab.YT_PLAYLISTS || customFeedKind == "liked" || customFeedKind == "history")
        if (requiresAccount && !signedIn) {
            adapter.submitList(emptyList())
            recyclerTracks.visibility = View.GONE
            emptyStateGroup.visibility = View.VISIBLE
            txtEmptyMessage.text =
                "Quét Mã QR bằng điện thoại để đồng bộ video đề xuất, Kênh đăng ký, Đã thích & Playlist YouTube theo tài khoản Google."
            btnEmptyAction.text = "Mở Mã QR Đăng Nhập Google"
            btnEmptyAction.visibility = View.VISIBLE
            btnEmptyAction.setOnClickListener { openGoogleQrDialog() }
            return
        }

        val feedKey = customFeedKind ?: when (tab) {
            NavTab.YT_HOME -> "home"
            NavTab.YT_SUBS -> "subscriptions"
            NavTab.YT_PLAYLISTS -> "playlists"
            else -> "home"
        }

        recyclerTracks.visibility = View.GONE
        emptyStateGroup.visibility = View.VISIBLE
        txtEmptyMessage.text = if (signedIn) {
            "Đang đồng bộ danh sách YouTube của ${authStatus?.accountName.orEmpty().ifBlank { "tài khoản Google" }}..."
        } else {
            "Đang tải dữ liệu YouTube qua Rust TLS..."
        }
        btnEmptyAction.visibility = View.GONE

        feedLoadJob = uiScope.launch {
            CarNetworkHelper.ensureInternetNetworkBound(this@MainActivity)
            val res = RustBridge.fetchYouTubeFeed(feedKey)
            res.onFailure { err ->
                txtEmptyMessage.text = err.message ?: "Không thể kết nối YouTube"
                btnEmptyAction.text = "Thử lại"
                btnEmptyAction.visibility = View.VISIBLE
                btnEmptyAction.setOnClickListener { loadYouTubeSection(tab, customFeedKind) }
            }.onSuccess { tracks ->
                currentYtTracks = tracks
                adapter.submitList(tracks)
                if (tracks.isEmpty()) {
                    txtEmptyMessage.text = "Danh sách trống."
                    btnEmptyAction.visibility = View.GONE
                } else {
                    emptyStateGroup.visibility = View.GONE
                    recyclerTracks.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun performSearchSubmit() {
        val q = editSearch.text?.toString()?.trim().orEmpty()
        if (currentTab == NavTab.USB_LOCAL) {
            applyLocalFiltersAndDisplay()
            return
        }
        if (currentTab == NavTab.BLUETOOTH) {
            renderBluetoothUi(btManager.state.value)
            return
        }
        if (q.isEmpty()) {
            loadYouTubeSection(currentTab)
            return
        }

        feedLoadJob?.cancel()
        recyclerTracks.visibility = View.GONE
        emptyStateGroup.visibility = View.VISIBLE
        txtEmptyMessage.text = "Đang tìm '$q' trên YouTube..."
        btnEmptyAction.visibility = View.GONE

        feedLoadJob = uiScope.launch {
            CarNetworkHelper.ensureInternetNetworkBound(this@MainActivity)
            RustBridge.searchYouTube(q)
                .onFailure { err ->
                    txtEmptyMessage.text = err.message ?: "Lỗi tìm kiếm YouTube"
                    btnEmptyAction.text = "Thử lại"
                    btnEmptyAction.visibility = View.VISIBLE
                    btnEmptyAction.setOnClickListener { performSearchSubmit() }
                }
                .onSuccess { list ->
                    currentYtTracks = list
                    adapter.submitList(list)
                    if (list.isEmpty()) {
                        txtEmptyMessage.text = "Không tìm thấy kết quả cho '$q'."
                    } else {
                        emptyStateGroup.visibility = View.GONE
                        recyclerTracks.visibility = View.VISIBLE
                    }
                }
        }
    }

    private fun onMediaItemTapped(item: MediaTrack) {
        if (item.sourceType == SourceType.BLUETOOTH_PHONE) {
            activateExclusiveFeature(ActiveFeatureMode.BLUETOOTH)
            val ok = btManager.requestConnectDevice(item.uriOrVideoId)
            if (ok) {
                Toast.makeText(this, "Đang kết nối Bluetooth A2DP tới ${item.title}...", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Mở kênh Bluetooth đầu xe để kết nối ${item.title}", Toast.LENGTH_SHORT).show()
                btManager.openCarBluetoothAudioOrSettings(this)
            }
            return
        }
        if (item.sourceType == SourceType.YOUTUBE_PLAYLIST) {
            activateExclusiveFeature(ActiveFeatureMode.YOUTUBE)
            openedPlaylistTitle = item.title
            loadYouTubeSection(currentTab, customFeedKind = "playlist:${item.uriOrVideoId}")
            return
        }
        val targetMode = if (item.sourceType == SourceType.YOUTUBE_VIDEO) {
            ActiveFeatureMode.YOUTUBE
        } else {
            ActiveFeatureMode.LOCAL_STORAGE
        }
        activateExclusiveFeature(targetMode)
        Toast.makeText(this, "Đang phát: ${item.title}", Toast.LENGTH_SHORT).show()
        val playableQueue = adapter.currentItems().filter {
            it.sourceType != SourceType.YOUTUBE_PLAYLIST &&
                it.sourceType != SourceType.BLUETOOTH_PHONE
        }
        PlaybackCoordinator.startAndPlay(this, item, playableQueue)
    }

    @OptIn(UnstableApi::class)
    private fun observePlaybackState() {
        uiScope.launch {
            PlaybackCoordinator.state.collectLatest { st ->
                val tr = st.currentTrack
                if (tr != null && !st.isPlaying && !st.isBuffering) {
                    val isForeign = when (activeFeatureMode) {
                        ActiveFeatureMode.LOCAL_STORAGE ->
                            tr.sourceType != SourceType.LOCAL_AUDIO && tr.sourceType != SourceType.LOCAL_VIDEO
                        ActiveFeatureMode.YOUTUBE ->
                            tr.sourceType != SourceType.YOUTUBE_VIDEO
                        ActiveFeatureMode.BLUETOOTH -> true
                    }
                    if (isForeign) {
                        PlaybackCoordinator.stopAndReleaseForModeSwitch(
                            clearCurrentTrack = true,
                            releaseAudioFocus = (activeFeatureMode == ActiveFeatureMode.BLUETOOTH)
                        )
                        return@collectLatest
                    }
                }
                renderPlaybackUi(st)
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun renderPlaybackUi(st: PlaybackUiState) {
        if (currentTab == NavTab.BLUETOOTH && !isVideoFullscreen) {
            renderBluetoothUi(btManager.state.value)
            return
        }
        val activePlayer = PlaybackCoordinator.exoPlayer
        if (activePlayer != null) {
            if (isVideoFullscreen) {
                if (fullscreenPlayerView.player !== activePlayer) {
                    playerView.player = null
                    fullscreenPlayerView.player = activePlayer
                }
            } else {
                if (playerView.player !== activePlayer) {
                    fullscreenPlayerView.player = null
                    playerView.player = activePlayer
                }
            }
        }

        txtDuckAlert.visibility = if (st.isDuckedByNav) View.VISIBLE else View.GONE
        updateStageAlertStripVisibility()
        progressBuffering.visibility = if (st.isBuffering) View.VISIBLE else View.GONE
        fsProgressBuffering.visibility = if (isVideoFullscreen && st.isBuffering) View.VISIBLE else View.GONE

        // Daylight Segmented Audio/Video Switch
        btnModeAudio.setBackgroundResource(
            if (st.audioOnly) R.drawable.bg_segmented_active else android.R.color.transparent
        )
        btnModeVideo.setBackgroundResource(
            if (!st.audioOnly) R.drawable.bg_segmented_active else android.R.color.transparent
        )
        val activeSegColor = ContextCompat.getColor(this, R.color.car_sport_red_dark)
        val idleSegColor = ContextCompat.getColor(this, R.color.car_text_secondary)
        txtModeAudio.setTextColor(if (st.audioOnly) activeSegColor else idleSegColor)
        txtModeVideo.setTextColor(if (!st.audioOnly) activeSegColor else idleSegColor)

        val playIconRes = if (st.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        imgPlayPauseIcon.setImageResource(playIconRes)
        txtPlayPauseLabel.text = if (st.isPlaying) "Tạm dừng" else "Phát nhạc"
        btnFsPlayPause.setImageResource(playIconRes)
        txtCodecHud.text = st.qualityLabel
        val qualityLabel = if (st.audioOnly) "Audio Pure" else "${st.maxVideoHeight}p"
        btnQualityCycle.text = "Đổi nét ($qualityLabel)"
        btnFsQuality.text = qualityLabel

        val track = st.currentTrack
        adapter.setActiveTrack(track?.id, st.isPlaying)
        val canDownloadCurrent =
            track != null && track.sourceType == SourceType.YOUTUBE_VIDEO && !track.isLive
        btnDownloadCurrent.visibility = if (canDownloadCurrent) View.VISIBLE else View.GONE

        if (track != null) {
            txtStageBadge.text = track.badgeLabel
            txtNowTitle.text = track.title
            txtFsTitle.text = track.title
            txtNowSubtitle.text = st.errorMessage ?: track.subtitle

            val showVideoSurface = !st.audioOnly && track.isVideoCapable
            videoStageGroup.visibility = if (showVideoSurface && !isVideoFullscreen) View.VISIBLE else View.GONE
            playerView.visibility = if (showVideoSurface && !isVideoFullscreen) View.VISIBLE else View.GONE
            audioCockpitGroup.visibility = if (showVideoSurface) View.GONE else View.VISIBLE
            stageEqView.setAnimating(st.isPlaying && !showVideoSurface)
            stageSpectrumView.setAnimating(st.isPlaying && !showVideoSurface)

            txtAudioCockpitStatus.text = st.errorMessage ?: when {
                st.isBuffering -> "Đang kết nối · ${st.qualityLabel}"
                st.isPlaying -> "Đang phát · ${st.qualityLabel}"
                else -> "Đang tạm dừng · ${st.qualityLabel}"
            }

            if (lastLoadedStageTrackId != track.id) {
                lastLoadedStageTrackId = track.id
                // Shows the track's own artwork (YouTube thumbnail or embedded MP3/MP4 cover),
                // or automatically falls back to the official LP Brand App Logo!
                ThumbnailLoader.loadInto(imgStageCover, track)
            }
        } else {
            videoStageGroup.visibility = View.GONE
            playerView.visibility = View.GONE
            audioCockpitGroup.visibility = View.VISIBLE
            stageEqView.setAnimating(false)
            stageSpectrumView.setAnimating(false)
            if (lastLoadedStageTrackId != null) {
                lastLoadedStageTrackId = null
                ThumbnailLoader.loadAppLogoInto(imgStageCover)
            }
            if (currentTab == NavTab.USB_LOCAL) {
                txtStageBadge.text = "BỘ NHỚ"
                txtNowTitle.text = "Nhạc từ Bộ nhớ & USB"
                txtNowSubtitle.text = "Chế độ độc lập · YouTube & Bluetooth đã tắt"
                txtAudioCockpitStatus.text = "Sẵn sàng · Chạm bài hát MP3/MP4 để phát"
            } else {
                txtStageBadge.text = "YOUTUBE"
                txtNowTitle.text = "YouTube trên LPTube Car"
                txtNowSubtitle.text = "Chế độ độc lập · Bộ nhớ & Bluetooth đã tắt"
                txtAudioCockpitStatus.text = "Sẵn sàng · Chạm video YouTube để phát"
            }
        }

        val elapsedText = StorageScanner.formatDurationMs(st.positionMs)
        txtTimeElapsed.text = elapsedText
        txtFsElapsed.text = elapsedText
        val totalText = when {
            track?.isLive == true -> "LIVE"
            st.durationMs > 0L -> StorageScanner.formatDurationMs(st.durationMs)
            track != null -> track.durationText
            else -> "00:00"
        }
        txtTimeTotal.text = totalText
        txtFsTotal.text = totalText

        val frac = if (st.durationMs > 0L) {
            (st.positionMs.toFloat() / st.durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        waveformSeekView.setProgressFraction(frac)
        fsWaveformSeekView.setProgressFraction(frac)
    }

    @OptIn(UnstableApi::class)
    private fun setupFullscreenVideoInteractions() {
        findViewById<View>(R.id.btnFsExit).setOnClickListener {
            if (isVideoFullscreen) toggleVideoFullscreen()
        }
        btnFsQuality.setOnClickListener {
            PlaybackCoordinator.cycleResolution()
            scheduleFsControlsAutoHide()
        }
        btnFsZoomMode.setOnClickListener {
            cycleFullscreenZoomMode()
            scheduleFsControlsAutoHide()
        }
        fsWaveformSeekView.onSeekFractionListener = { frac ->
            PlaybackCoordinator.seekToFraction(frac)
            scheduleFsControlsAutoHide()
        }
        findViewById<View>(R.id.btnFsRewind10).setOnClickListener {
            PlaybackCoordinator.nudgeSeconds(-10)
            scheduleFsControlsAutoHide()
        }
        findViewById<View>(R.id.btnFsPrev).setOnClickListener {
            PlaybackCoordinator.skipPrevious()
            scheduleFsControlsAutoHide()
        }
        btnFsPlayPause.setOnClickListener {
            PlaybackCoordinator.togglePlayPause()
            scheduleFsControlsAutoHide()
        }
        findViewById<View>(R.id.btnFsNext).setOnClickListener {
            PlaybackCoordinator.skipNext()
            scheduleFsControlsAutoHide()
        }
        findViewById<View>(R.id.btnFsForward10).setOnClickListener {
            PlaybackCoordinator.nudgeSeconds(10)
            scheduleFsControlsAutoHide()
        }

        // 2-Finger Pinch-to-Zoom (1.0x -> 2.5x) + Double-Tap Aspect Zoom + Single-Tap HUD Toggle
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val nextScale = (pinchZoomScale * detector.scaleFactor).coerceIn(1.0f, 2.5f)
                    pinchZoomScale = nextScale
                    applyVideoZoomTransform(showBadge = true)
                    return true
                }
            }
        )

        val tapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    val showNow = fsControlsOverlay.visibility != View.VISIBLE
                    fsControlsOverlay.visibility = if (showNow) View.VISIBLE else View.GONE
                    if (showNow) {
                        scheduleFsControlsAutoHide()
                    } else {
                        fsAutoHideJob?.cancel()
                    }
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (pinchZoomScale > 1.05f || videoZoomModeIndex != 0) {
                        pinchZoomScale = 1.0f
                        videoZoomModeIndex = 0
                    } else {
                        pinchZoomScale = 1.0f
                        videoZoomModeIndex = 1 // Instant Tràn viền (Crop to fill car screen)
                    }
                    applyVideoZoomTransform(showBadge = true)
                    return true
                }
            }
        )

        fullscreenPlayerView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (!scaleDetector.isInProgress) {
                tapDetector.onTouchEvent(event)
            }
            true
        }
    }

    @OptIn(UnstableApi::class)
    private fun cycleFullscreenZoomMode() {
        pinchZoomScale = 1.0f
        videoZoomModeIndex = (videoZoomModeIndex + 1) % 3
        applyVideoZoomTransform(showBadge = true)
    }

    @OptIn(UnstableApi::class)
    private fun applyVideoZoomTransform(showBadge: Boolean) {
        val (resizeMode, modeLabel, buttonLabel) = when {
            pinchZoomScale > 1.05f -> Triple(
                AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
                String.format(Locale.US, "Zoom %.1fx · Phóng to", pinchZoomScale),
                String.format(Locale.US, "Zoom %.1fx", pinchZoomScale)
            )
            videoZoomModeIndex == 1 -> Triple(
                AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
                "Phóng tràn viền (Không viền đen)",
                "Tràn viền"
            )
            videoZoomModeIndex == 2 -> Triple(
                AspectRatioFrameLayout.RESIZE_MODE_FILL,
                "Kéo đầy 100% màn hình",
                "Đầy 100%"
            )
            else -> Triple(
                AspectRatioFrameLayout.RESIZE_MODE_FIT,
                "Vừa khung gốc (1.0x)",
                "Vừa khung"
            )
        }

        fullscreenPlayerView.resizeMode = resizeMode
        fullscreenPlayerView.videoSurfaceView?.apply {
            scaleX = pinchZoomScale
            scaleY = pinchZoomScale
        }
        btnFsZoomMode.text = buttonLabel

        if (showBadge) {
            txtFsZoomBadge.text = modeLabel
            txtFsZoomBadge.visibility = View.VISIBLE
            fsZoomBadgeJob?.cancel()
            fsZoomBadgeJob = uiScope.launch {
                delay(1500L)
                txtFsZoomBadge.visibility = View.GONE
            }
        }
    }

    private fun scheduleFsControlsAutoHide() {
        fsAutoHideJob?.cancel()
        if (!isVideoFullscreen) return
        fsAutoHideJob = uiScope.launch {
            delay(3600L)
            if (isVideoFullscreen && PlaybackCoordinator.state.value.isPlaying) {
                fsControlsOverlay.visibility = View.GONE
            }
        }
    }

    private fun setImmersiveSystemBars(immersive: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val controller = window.insetsController ?: return
                if (immersive) {
                    controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    controller.systemBarsBehavior =
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                } else {
                    controller.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    controller.setSystemBarsAppearance(
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    )
                }
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (immersive) {
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            } else {
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun toggleVideoFullscreen() {
        isVideoFullscreen = !isVideoFullscreen
        val activePlayer = PlaybackCoordinator.exoPlayer

        if (isVideoFullscreen) {
            if (stateStore.audioOnlyMode) {
                PlaybackCoordinator.setAudioOnly(false)
            }
            // Instant zero-rebuffering surface handoff to full-bleed theater PlayerView
            playerView.player = null
            playerView.visibility = View.GONE
            fullscreenVideoOverlay.visibility = View.VISIBLE
            fullscreenPlayerView.player = activePlayer
            fsControlsOverlay.visibility = View.VISIBLE
            applyVideoZoomTransform(showBadge = false)
            setImmersiveSystemBars(true)
            scheduleFsControlsAutoHide()
        } else {
            fsAutoHideJob?.cancel()
            fsZoomBadgeJob?.cancel()
            txtFsZoomBadge.visibility = View.GONE
            fullscreenPlayerView.player = null
            fullscreenVideoOverlay.visibility = View.GONE
            playerView.player = activePlayer
            setImmersiveSystemBars(false)
            renderPlaybackUi(PlaybackCoordinator.state.value)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isVideoFullscreen) {
            toggleVideoFullscreen()
            return
        }
        if (currentTab != NavTab.USB_LOCAL && openedPlaylistTitle != null) {
            openedPlaylistTitle = null
            loadYouTubeSection(NavTab.YT_PLAYLISTS)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun openGoogleQrDialog() {
        GoogleLoginDialog(this) { updatedStatus ->
            authStatus = updatedStatus
            updateAccountButtonText(updatedStatus)
            if (updatedStatus.signedIn) {
                // Immediately sync and display personalized YouTube video feed for this Google account!
                Toast.makeText(
                    this,
                    "Đã đồng bộ YouTube theo tài khoản ${updatedStatus.accountName.ifBlank { "Google" }}",
                    Toast.LENGTH_SHORT
                ).show()
                switchTab(NavTab.YT_HOME)
            } else if (currentTab == NavTab.YT_HOME || currentTab == NavTab.YT_SUBS || currentTab == NavTab.YT_PLAYLISTS) {
                activeYtPresetIdx = 0
                loadYouTubeSection(NavTab.YT_HOME)
            }
        }.show()
    }

    private fun openAppUpdateDialog(autoCheck: Boolean) {
        AppUpdateDialog(this, autoCheckOnOpen = autoCheck).show()
    }

    private fun observeAppUpdateState() {
        uiScope.launch {
            AppUpdateManager.state.collectLatest { st ->
                val hasUpdate = st.updateInfo?.isUpdateAvailable == true
                dotUpdateAvailable.visibility = if (hasUpdate) View.VISIBLE else View.GONE
            }
        }
    }

    private fun scheduleStartupUpdateCheck() {
        AppUpdateManager.cleanupOldUpdateApks(this)
        if (!AppUpdateManager.shouldRunSilentStartupCheck(this)) return
        uiScope.launch {
            delay(3200L)
            if (isFinishing || isDestroyed) return@launch
            AppUpdateManager.checkForUpdate(this@MainActivity, silent = true)
                .onSuccess { info ->
                    if (info.isUpdateAvailable &&
                        !AppUpdateManager.isVersionDismissed(this@MainActivity, info.latestTag) &&
                        !isFinishing &&
                        !isDestroyed &&
                        !isVideoFullscreen
                    ) {
                        openAppUpdateDialog(autoCheck = false)
                    }
                }
        }
    }

    private fun syncGoogleAuthBadge() {
        uiScope.launch {
            RustBridge.getAuthStatus().onSuccess { st ->
                authStatus = st
                updateAccountButtonText(st)
                if (currentTab == NavTab.YT_HOME || currentTab == NavTab.YT_SUBS || currentTab == NavTab.YT_PLAYLISTS) {
                    loadYouTubeSection(currentTab)
                }
            }
        }
    }

    private fun updateAccountButtonText(st: GoogleAuthStatus) {
        if (st.signedIn) {
            dotAccountSignedIn.visibility = View.VISIBLE
            ThumbnailLoader.loadCircularAvatar(
                imgGoogleAvatar,
                st.accountAvatarUrl,
                st.accountName.ifBlank { "G" }
            )
        } else {
            dotAccountSignedIn.visibility = View.GONE
            imgGoogleAvatar.setImageResource(R.drawable.ic_account_circle)
        }
    }

    // ========================================================================
    // Storage Permissions (API 23 -> API 35), USB Scanning & Voice Search
    // ========================================================================

    private fun promptOfflineDownload(track: MediaTrack) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, requiredStoragePermissions(), REQ_STORAGE_PERMS)
        }
        DownloadChoiceDialog(this, track) { preset ->
            OfflineDownloadManager.enqueue(this, track, preset)
            Toast.makeText(
                this,
                "Đang tải '${track.title}' (${preset.label})",
                Toast.LENGTH_SHORT
            ).show()
        }.show()
    }

    private fun observeDownloadState() {
        var lastShownCompletion: String? = null
        var lastShownError: String? = null
        uiScope.launch {
            OfflineDownloadManager.state.collectLatest { dl ->
                if (dl.isDownloading) {
                    txtDownloadHud.visibility = View.VISIBLE
                    txtDownloadHud.text = dl.statusBadge
                } else {
                    txtDownloadHud.visibility = View.GONE
                }
                updateStageAlertStripVisibility()
                if (dl.lastCompletedMessage != null && dl.lastCompletedMessage != lastShownCompletion) {
                    lastShownCompletion = dl.lastCompletedMessage
                    Toast.makeText(this@MainActivity, dl.lastCompletedMessage, Toast.LENGTH_LONG).show()
                }
                if (dl.lastErrorMessage != null && dl.lastErrorMessage != lastShownError) {
                    lastShownError = dl.lastErrorMessage
                    Toast.makeText(this@MainActivity, dl.lastErrorMessage, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun requiredStoragePermissions(): Array<String> {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.READ_MEDIA_AUDIO,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.POST_NOTIFICATIONS
            )
            else -> arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
        }
    }

    private fun hasStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            return true
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            false
        }
    }

    private fun checkAndLoadStorage() {
        // Always attempt scan right away too (reads MediaStore/public dirs/saved SAF folders even before grant!)
        refreshLocalAndUsbMedia()
        if (!hasStoragePermission()) {
            permissionRequestedOnce = true
            ActivityCompat.requestPermissions(this, requiredStoragePermissions(), REQ_STORAGE_PERMS)
        }
    }

    private fun openSystemStoragePermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val perAppAllFiles = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")
            )
            if (runCatching { startActivity(perAppAllFiles) }.isSuccess) return

            val generalAllFiles = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            if (runCatching { startActivity(generalAllFiles) }.isSuccess) return
        }
        val appDetails = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(appDetails) }
            .onFailure { openInAppFolderBrowser() }
    }

    private fun launchFolderTreePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_OPEN_FOLDER_TREE)
        } catch (_: Throwable) {
            launchExternalFilePicker()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE_PERMS) {
            refreshLocalAndUsbMedia()
        } else if (requestCode == REQ_BT_PERMS) {
            if (activeFeatureMode == ActiveFeatureMode.BLUETOOTH) {
                btManager.activateBluetoothMode()
                btManager.refreshState()
            }
        }
    }

    private fun triggerManualOfflineScan() {
        currentTab = NavTab.USB_LOCAL
        localFilter = LocalFilter.ALL
        editSearch.setText("")
        switchTab(NavTab.USB_LOCAL)

        if (!hasStoragePermission()) {
            permissionRequestedOnce = true
            ActivityCompat.requestPermissions(this, requiredStoragePermissions(), REQ_STORAGE_PERMS)
        }
        refreshLocalAndUsbMedia(showToast = true)
    }

    private fun openInAppFolderBrowser() {
        InAppFolderBrowserDialog(
            context = this,
            onFolderChosenForScan = { folder ->
                StorageScanner.saveCustomDirectoryPath(this, folder.absolutePath)
                currentTab = NavTab.USB_LOCAL
                localFilter = LocalFilter.ALL
                editSearch.setText("")
                switchTab(NavTab.USB_LOCAL)
                refreshLocalAndUsbMedia(showToast = true)
            },
            onDirectFileSelected = { tapped, siblings ->
                currentTab = NavTab.USB_LOCAL
                localFilter = LocalFilter.ALL
                val queue = siblings.ifEmpty { listOf(tapped) }
                if (allLocalTracks.isEmpty()) {
                    allLocalTracks = queue
                }
                switchTab(NavTab.USB_LOCAL)
                PlaybackCoordinator.startAndPlay(this, tapped, queue)
                refreshLocalAndUsbMedia(showToast = false)
            },
            onOpenSystemSafRequested = { launchFolderTreePicker() },
            onGrantAllFilesRequested = { openSystemStoragePermissionSettings() }
        ).show()
    }

    private fun refreshLocalAndUsbMedia(showToast: Boolean = false) {
        uiScope.launch {
            val scanned = StorageScanner.scanAllLocalAndUsb(this@MainActivity)
            allLocalTracks = scanned
            val mp3Count = scanned.count { it.sourceType == SourceType.LOCAL_AUDIO }
            val mp4Count = scanned.count { it.sourceType == SourceType.LOCAL_VIDEO }
            txtNavUsb.text = "USB & Bộ Nhớ (${scanned.size})"
            if (currentTab == NavTab.USB_LOCAL) {
                updateFilterChipVisuals()
                applyLocalFiltersAndDisplay()
            }
            if (showToast) {
                if (scanned.isNotEmpty()) {
                    Toast.makeText(
                        this@MainActivity,
                        "Đã tìm thấy ${scanned.size} file ($mp3Count MP3, $mp4Count MP4). Chạm vào bài để phát!",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Chưa tìm thấy file — Hãy cấp quyền bộ nhớ hoặc chọn thư mục chứa nhạc.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun launchCarVoiceSearch() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Đọc tên bài hát bạn muốn nghe...")
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_VOICE_SEARCH)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "Đầu xe chưa cài dịch vụ nhận diện giọng nói Google/Kiki",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun launchExternalFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*"))
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_OPEN_DOCUMENT)
        } catch (_: Throwable) {
            Toast.makeText(this, "Không tìm thấy trình quản lý file trên đầu xe", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return

        when (requestCode) {
            REQ_VOICE_SEARCH -> {
                val spoken = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()
                    ?.trim()
                if (!spoken.isNullOrEmpty()) {
                    if (currentTab == NavTab.USB_LOCAL && allLocalTracks.isEmpty()) {
                        switchTab(NavTab.YT_HOME)
                    }
                    editSearch.setText(spoken)
                    editSearch.setSelection(spoken.length)
                    performSearchSubmit()
                }
            }
            REQ_OPEN_DOCUMENT -> {
                val uri = data.data ?: return
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                activateExclusiveFeature(ActiveFeatureMode.LOCAL_STORAGE)
                val track = StorageScanner.buildTrackFromPickedUri(this, uri)
                PlaybackCoordinator.startAndPlay(this, track, listOf(track))
            }
            REQ_OPEN_FOLDER_TREE -> {
                val treeUri = data.data ?: return
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                StorageScanner.saveCustomFolderTreeUri(this, treeUri)
                Toast.makeText(this, "Đang quét nhạc MP3/MP4 trong thư mục đã chọn...", Toast.LENGTH_SHORT).show()
                refreshLocalAndUsbMedia()
            }
        }
    }

    private fun handleIncomingFileIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val uri = intent.data ?: return
            activateExclusiveFeature(ActiveFeatureMode.LOCAL_STORAGE)
            val track = StorageScanner.buildTrackFromPickedUri(this, uri)
            PlaybackCoordinator.startAndPlay(this, track, listOf(track))
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
    }
}
