package com.lptube.car

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lptube.car.data.CarThemePalette
import com.lptube.car.data.MediaTrack
import com.lptube.car.data.OfflineDownloadManager
import com.lptube.car.data.ResumeStateStore
import com.lptube.car.data.SourceType
import com.lptube.car.data.StorageOrigin
import com.lptube.car.data.StorageScanner
import com.lptube.car.player.CarNetworkHelper
import com.lptube.car.player.PlaybackCoordinator
import com.lptube.car.player.PlaybackUiState
import com.lptube.car.rust.GoogleAuthStatus
import com.lptube.car.rust.RustBridge
import com.lptube.car.ui.AmbientGlowHelper
import com.lptube.car.ui.DownloadChoiceDialog
import com.lptube.car.ui.GoogleLoginDialog
import com.lptube.car.ui.InAppFolderBrowserDialog
import com.lptube.car.ui.MediaListAdapter
import com.lptube.car.ui.SpinningVinylView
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

    private enum class NavTab { USB_LOCAL, YT_HOME, YT_SUBS, YT_PLAYLISTS }
    private enum class LocalFilter { ALL, USB_ONLY, INTERNAL_ONLY, MP3_ONLY, MP4_ONLY, DOWNLOADED_ONLY }

    companion object {
        private const val REQ_STORAGE_PERMS = 1001
        private const val REQ_VOICE_SEARCH = 1002
        private const val REQ_OPEN_DOCUMENT = 1003
        private const val REQ_OPEN_FOLDER_TREE = 1004
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var feedLoadJob: Job? = null

    private lateinit var stateStore: ResumeStateStore
    private lateinit var adapter: MediaListAdapter

    private var currentTab = NavTab.USB_LOCAL
    private var localFilter = LocalFilter.ALL
    private var activeYtPresetIdx = 0
    private val ytDrivingPresets = listOf(
        "Tất cả" to "home",
        "Lái xe" to "tuyển tập nhạc acoustic lofi chill lái xe đường dài",
        "V-Pop" to "tuyển tập nhạc trẻ vpop mới nhất hay nhất",
        "Bolero" to "liên khúc nhạc vàng bolero trữ tình lái xe",
        "Remix" to "nonstop remix nhạc trẻ bass căng lái xe",
        "Tin tức" to "bản tin thời sự giao thông hôm nay"
    )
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
    private var permissionRequestedOnce = false

    // UI References
    private lateinit var rootAmbient: View
    private lateinit var topHudBar: View
    private lateinit var dockPanel: View
    private lateinit var browserPanel: View
    private lateinit var txtAppBrand: TextView
    private lateinit var txtUsbBadge: TextView
    private lateinit var txtDuckAlert: TextView
    private lateinit var txtDownloadHud: TextView
    private lateinit var txtCodecHud: TextView
    private lateinit var txtAccountLabel: TextView

    private lateinit var navUsb: View
    private lateinit var navYtHome: View
    private lateinit var navYtSubs: View
    private lateinit var navYtPlaylists: View
    private lateinit var icNavUsb: ImageView
    private lateinit var txtNavUsb: TextView
    private lateinit var icNavYtHome: ImageView
    private lateinit var txtNavYtHome: TextView
    private lateinit var icNavYtSubs: ImageView
    private lateinit var txtNavYtSubs: TextView
    private lateinit var icNavYtPlaylists: ImageView
    private lateinit var txtNavYtPlaylists: TextView

    private lateinit var txtStageBadge: TextView
    private lateinit var btnModeAudio: View
    private lateinit var btnModeVideo: View
    private lateinit var txtModeAudio: TextView
    private lateinit var txtModeVideo: TextView
    private lateinit var playerView: PlayerView
    private lateinit var audioCockpitGroup: View
    private lateinit var vinylStageView: SpinningVinylView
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
    private lateinit var btnPlayPause: ImageButton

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
        PlaybackCoordinator.ensureServiceStarted(this)

        bindViews()
        setupInteractions()
        applyActiveCarTheme()

        checkAndLoadStorage()
        syncGoogleAuthBadge()
        observePlaybackState()
        observeDownloadState()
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
    }

    override fun onResume() {
        super.onResume()
        // Automatically rescan if user just returned from Android Settings after granting storage access
        if (allLocalTracks.isEmpty() && hasStoragePermission()) {
            refreshLocalAndUsbMedia(showToast = false)
        }
    }

    override fun onStop() {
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
    private fun bindViews() {
        rootAmbient = findViewById(R.id.rootAmbientContainer)
        topHudBar = findViewById(R.id.topHudBar)
        dockPanel = findViewById(R.id.dockPanel)
        browserPanel = findViewById(R.id.browserPanel)
        txtAppBrand = findViewById(R.id.txtAppBrand)
        txtUsbBadge = findViewById(R.id.txtUsbBadge)
        txtDuckAlert = findViewById(R.id.txtDuckAlert)
        txtDownloadHud = findViewById(R.id.txtDownloadHud)
        txtCodecHud = findViewById(R.id.txtCodecHud)
        txtAccountLabel = findViewById(R.id.txtAccountLabel)

        navUsb = findViewById(R.id.navUsb)
        navYtHome = findViewById(R.id.navYtHome)
        navYtSubs = findViewById(R.id.navYtSubs)
        navYtPlaylists = findViewById(R.id.navYtPlaylists)
        icNavUsb = findViewById(R.id.icNavUsb)
        txtNavUsb = findViewById(R.id.txtNavUsb)
        icNavYtHome = findViewById(R.id.icNavYtHome)
        txtNavYtHome = findViewById(R.id.txtNavYtHome)
        icNavYtSubs = findViewById(R.id.icNavYtSubs)
        txtNavYtSubs = findViewById(R.id.txtNavYtSubs)
        icNavYtPlaylists = findViewById(R.id.icNavYtPlaylists)
        txtNavYtPlaylists = findViewById(R.id.txtNavYtPlaylists)

        txtStageBadge = findViewById(R.id.txtStageBadge)
        btnModeAudio = findViewById(R.id.btnModeAudio)
        btnModeVideo = findViewById(R.id.btnModeVideo)
        txtModeAudio = findViewById(R.id.txtModeAudio)
        txtModeVideo = findViewById(R.id.txtModeVideo)
        playerView = findViewById(R.id.playerView)
        playerView.useController = false
        audioCockpitGroup = findViewById(R.id.audioCockpitGroup)
        vinylStageView = findViewById(R.id.vinylStageView)
        imgStageCover = findViewById(R.id.imgStageCover)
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

        editSearch = findViewById(R.id.editSearch)
        chips = listOf(
            findViewById(R.id.chipFilter1),
            findViewById(R.id.chipFilter2),
            findViewById(R.id.chipFilter3),
            findViewById(R.id.chipFilter4),
            findViewById(R.id.chipFilter5),
            findViewById(R.id.chipFilter6)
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
            onDownloadClicked = { track -> promptOfflineDownload(track) }
        )
        recyclerTracks.layoutManager = LinearLayoutManager(this)
        recyclerTracks.adapter = adapter
    }

    private fun setupInteractions() {
        navUsb.setOnClickListener { switchTab(NavTab.USB_LOCAL) }
        navYtHome.setOnClickListener { switchTab(NavTab.YT_HOME) }
        navYtSubs.setOnClickListener { switchTab(NavTab.YT_SUBS) }
        navYtPlaylists.setOnClickListener { switchTab(NavTab.YT_PLAYLISTS) }

        findViewById<View>(R.id.btnGoogleAccount).setOnClickListener { openGoogleQrDialog() }

        findViewById<View>(R.id.btnRescanStorage).setOnClickListener {
            triggerManualOfflineScan()
        }
        findViewById<View>(R.id.btnPickFolder).setOnClickListener { openInAppFolderBrowser() }
        findViewById<View>(R.id.btnOpenFile).setOnClickListener { launchExternalFilePicker() }

        findViewById<View>(R.id.btnThemeCycle).setOnClickListener {
            val next = when (stateStore.themePalette) {
                CarThemePalette.SPORT_RED -> CarThemePalette.AMBER_GT
                CarThemePalette.AMBER_GT -> CarThemePalette.CYAN_EV
                CarThemePalette.CYAN_EV -> CarThemePalette.SPORT_RED
            }
            stateStore.themePalette = next
            applyActiveCarTheme()
            Toast.makeText(this, "Đèn nội thất: ${next.displayName}", Toast.LENGTH_SHORT).show()
        }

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

        findViewById<View>(R.id.btnRewind10).setOnClickListener { PlaybackCoordinator.nudgeSeconds(-10) }
        findViewById<View>(R.id.btnPrev).setOnClickListener { PlaybackCoordinator.skipPrevious() }
        btnPlayPause.setOnClickListener { PlaybackCoordinator.togglePlayPause() }
        findViewById<View>(R.id.btnNext).setOnClickListener { PlaybackCoordinator.skipNext() }
        findViewById<View>(R.id.btnForward10).setOnClickListener { PlaybackCoordinator.nudgeSeconds(10) }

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
                if (currentTab == NavTab.USB_LOCAL) {
                    applyLocalFiltersAndDisplay()
                }
            }
        })

        val filterValues = LocalFilter.entries
        chips.forEachIndexed { idx, chipView ->
            chipView.setOnClickListener {
                if (currentTab == NavTab.USB_LOCAL) {
                    localFilter = filterValues[idx]
                    updateFilterChipVisuals()
                    applyLocalFiltersAndDisplay()
                } else if (idx == 0 && openedPlaylistTitle != null) {
                    // Return back to Playlists overview
                    openedPlaylistTitle = null
                    loadYouTubeSection(NavTab.YT_PLAYLISTS)
                } else if (currentTab == NavTab.YT_HOME && openedPlaylistTitle == null && idx < ytDrivingPresets.size) {
                    activeYtPresetIdx = idx
                    val (_, feedQuery) = ytDrivingPresets[idx]
                    loadYouTubeSection(NavTab.YT_HOME, customFeedKind = feedQuery)
                }
            }
        }
    }

    private fun applyActiveCarTheme() {
        val palette = stateStore.themePalette
        txtAppBrand.setTextColor(palette.accentColor)
        waveformSeekView.setAccentColor(palette.accentColor)
        fsWaveformSeekView.setAccentColor(palette.accentColor)
        vinylStageView.setAccentColor(palette.accentColor)
        adapter.setAccentColor(palette.accentColor)
        rootAmbient.post {
            AmbientGlowHelper.applyCockpitGlow(
                rootAmbient,
                palette.accentColor,
                palette.accentDarkColor
            )
        }
    }

    private fun switchTab(tab: NavTab) {
        currentTab = tab
        openedPlaylistTitle = null
        if (tab == NavTab.YT_HOME) {
            activeYtPresetIdx = 0
        }

        val onAccent = ContextCompat.getColor(this, R.color.car_text_on_accent)
        val idleColor = ContextCompat.getColor(this, R.color.car_text_primary)
        val dockItems = listOf(
            Triple(NavTab.USB_LOCAL, navUsb, Pair(icNavUsb, txtNavUsb)),
            Triple(NavTab.YT_HOME, navYtHome, Pair(icNavYtHome, txtNavYtHome)),
            Triple(NavTab.YT_SUBS, navYtSubs, Pair(icNavYtSubs, txtNavYtSubs)),
            Triple(NavTab.YT_PLAYLISTS, navYtPlaylists, Pair(icNavYtPlaylists, txtNavYtPlaylists))
        )
        dockItems.forEach { (k, container, pair) ->
            val selected = (k == tab)
            container.setBackgroundResource(
                if (selected) R.drawable.bg_dock_item_active else R.drawable.bg_dock_item_idle
            )
            val fg = if (selected) onAccent else idleColor
            pair.first.setColorFilter(fg)
            pair.second.setTextColor(fg)
        }

        if (tab == NavTab.USB_LOCAL) {
            editSearch.setHint(R.string.search_hint_usb)
            updateFilterChipVisuals()
            applyLocalFiltersAndDisplay()
        } else {
            editSearch.setHint(R.string.search_hint_yt)
            loadYouTubeSection(tab)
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
            "Bộ nhớ xe ($intCount)",
            "Chỉ MP3",
            "Chỉ MP4",
            "Đã tải ($dlCount)"
        )
        val activeIdx = localFilter.ordinal
        chips.forEachIndexed { i, tv ->
            tv.visibility = View.VISIBLE
            tv.text = labels[i]
            tv.setBackgroundResource(
                if (i == activeIdx) R.drawable.bg_chip_selected else R.drawable.bg_chip_idle
            )
            tv.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (i == activeIdx) R.color.car_text_on_accent else R.color.car_text_secondary
                )
            )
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

    private fun loadYouTubeSection(tab: NavTab, customFeedKind: String? = null) {
        feedLoadJob?.cancel()

        // Configure CarPlay Daylight chips: 1-tap driving genre presets on YouTube Home, or back/account pill
        if (tab == NavTab.YT_HOME && openedPlaylistTitle == null) {
            chips.forEachIndexed { index, tv ->
                if (index < ytDrivingPresets.size) {
                    val selected = (index == activeYtPresetIdx)
                    tv.visibility = View.VISIBLE
                    tv.text = ytDrivingPresets[index].first
                    tv.setBackgroundResource(
                        if (selected) R.drawable.bg_dock_item_active else R.drawable.bg_chip_idle
                    )
                    tv.setTextColor(
                        ContextCompat.getColor(
                            this,
                            if (selected) R.color.car_text_on_accent else R.color.car_text_secondary
                        )
                    )
                } else {
                    tv.visibility = View.GONE
                }
            }
        } else {
            chips.forEachIndexed { index, tv ->
                if (index == 0) {
                    tv.visibility = View.VISIBLE
                    tv.setBackgroundResource(R.drawable.bg_chip_selected)
                    tv.setTextColor(ContextCompat.getColor(this, R.color.car_text_on_accent))
                    tv.text = when {
                        openedPlaylistTitle != null -> "← Quay lại Playlist ($openedPlaylistTitle)"
                        authStatus?.signedIn == true -> "Đã đồng bộ: ${authStatus?.accountName}"
                        else -> "Chế độ Khách · Bấm Google QR ở thanh dưới"
                    }
                } else {
                    tv.visibility = View.GONE
                }
            }
        }

        val signedIn = authStatus?.signedIn == true
        if ((tab == NavTab.YT_SUBS || tab == NavTab.YT_PLAYLISTS) && !signedIn && customFeedKind == null) {
            adapter.submitList(emptyList())
            recyclerTracks.visibility = View.GONE
            emptyStateGroup.visibility = View.VISIBLE
            txtEmptyMessage.text =
                "Quét Mã QR bằng điện thoại để mở khóa Kênh đăng ký và Playlist YouTube cá nhân trên màn hình ô tô."
            btnEmptyAction.text = "Mở Mã QR Đăng Nhập Google"
            btnEmptyAction.visibility = View.VISIBLE
            btnEmptyAction.setOnClickListener { openGoogleQrDialog() }
            return
        }

        val feedKey = customFeedKind ?: when (tab) {
            NavTab.YT_HOME -> "home"
            NavTab.YT_SUBS -> "subscriptions"
            NavTab.YT_PLAYLISTS -> "playlists"
            NavTab.USB_LOCAL -> "home"
        }

        recyclerTracks.visibility = View.GONE
        emptyStateGroup.visibility = View.VISIBLE
        txtEmptyMessage.text = "Đang tải dữ liệu YouTube qua Rust TLS..."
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
        if (item.sourceType == SourceType.YOUTUBE_PLAYLIST) {
            openedPlaylistTitle = item.title
            loadYouTubeSection(currentTab, customFeedKind = "playlist:${item.uriOrVideoId}")
            return
        }
        Toast.makeText(this, "Đang phát: ${item.title}", Toast.LENGTH_SHORT).show()
        val playableQueue = adapter.currentItems().filter { it.sourceType != SourceType.YOUTUBE_PLAYLIST }
        PlaybackCoordinator.startAndPlay(this, item, playableQueue)
    }

    @OptIn(UnstableApi::class)
    private fun observePlaybackState() {
        uiScope.launch {
            PlaybackCoordinator.state.collectLatest { st ->
                renderPlaybackUi(st)
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun renderPlaybackUi(st: PlaybackUiState) {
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
        btnPlayPause.setImageResource(playIconRes)
        btnFsPlayPause.setImageResource(playIconRes)
        txtCodecHud.text = st.qualityLabel
        val qualityLabel = if (st.audioOnly) "Audio Pure" else "${st.maxVideoHeight}p"
        btnQualityCycle.text = qualityLabel
        btnFsQuality.text = qualityLabel

        val track = st.currentTrack
        adapter.setActiveTrack(track?.id)
        val canDownloadCurrent =
            track != null && track.sourceType == SourceType.YOUTUBE_VIDEO && !track.isLive
        btnDownloadCurrent.visibility = if (canDownloadCurrent) View.VISIBLE else View.GONE

        if (track != null) {
            txtStageBadge.text = track.badgeLabel
            txtNowTitle.text = track.title
            txtFsTitle.text = track.title
            txtNowSubtitle.text = st.errorMessage ?: track.subtitle

            val showVideoSurface = !st.audioOnly && track.isVideoCapable
            playerView.visibility = if (showVideoSurface && !isVideoFullscreen) View.VISIBLE else View.GONE
            audioCockpitGroup.visibility = if (showVideoSurface) View.GONE else View.VISIBLE
            vinylStageView.setSpinning(st.isPlaying && !showVideoSurface)

            txtAudioCockpitStatus.text = st.errorMessage ?: when {
                track.sourceType == SourceType.YOUTUBE_VIDEO && st.audioOnly ->
                    "Chế độ Chỉ Nhạc YouTube (${st.qualityLabel}) · Tiết kiệm 85% Data 4G & mát đầu xe"
                track.sourceType == SourceType.LOCAL_VIDEO && st.audioOnly ->
                    "Đã tắt bộ giải mã hình MP4 · Phát nền tiết kiệm RAM"
                else ->
                    "Phát nhạc Offline trực tiếp · Hỗ trợ phím bấm Vô lăng (SWC)"
            }

            if (lastLoadedStageTrackId != track.id) {
                lastLoadedStageTrackId = track.id
                val palette = stateStore.themePalette
                ThumbnailLoader.loadInto(imgStageCover, track) { bmp ->
                    val dominant = AmbientGlowHelper.extractDominantColor(bmp, palette.accentColor)
                    AmbientGlowHelper.applyCockpitGlow(rootAmbient, dominant, palette.accentColor)
                }
            }
        } else {
            vinylStageView.setSpinning(false)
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
            if (currentTab != NavTab.USB_LOCAL) {
                loadYouTubeSection(currentTab)
            }
        }.show()
    }

    private fun syncGoogleAuthBadge() {
        uiScope.launch {
            RustBridge.getAuthStatus().onSuccess { st ->
                authStatus = st
                updateAccountButtonText(st)
            }
        }
    }

    private fun updateAccountButtonText(st: GoogleAuthStatus) {
        txtAccountLabel.text = if (st.signedIn) {
            st.accountName.ifBlank { "Đã đăng nhập" }
        } else {
            "Google QR"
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
            txtUsbBadge.text = "Đang quét MP3/MP4..."
            val scanned = StorageScanner.scanAllLocalAndUsb(this@MainActivity)
            allLocalTracks = scanned
            val mp3Count = scanned.count { it.sourceType == SourceType.LOCAL_AUDIO }
            val mp4Count = scanned.count { it.sourceType == SourceType.LOCAL_VIDEO }
            txtUsbBadge.text = "Offline: ${scanned.size} file ($mp3Count MP3 · $mp4Count MP4)"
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
            val track = StorageScanner.buildTrackFromPickedUri(this, uri)
            PlaybackCoordinator.startAndPlay(this, track, listOf(track))
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
    }
}
