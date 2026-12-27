package com.lptube.car.player

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.lptube.car.MainActivity
import com.lptube.car.data.MediaTrack
import com.lptube.car.data.ResumeStateStore
import com.lptube.car.data.SourceType
import com.lptube.car.rust.RustBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class ActiveFeatureMode {
    LOCAL_STORAGE,
    YOUTUBE,
    BLUETOOTH
}

data class PlaybackUiState(
    val currentTrack: MediaTrack? = null,
    val queue: List<MediaTrack> = emptyList(),
    val currentIndex: Int = 0,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val audioOnly: Boolean = true,
    val maxVideoHeight: Int = 360,
    val qualityLabel: String = "Sẵn sàng",
    val isDuckedByNav: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val errorMessage: String? = null
)

object PlaybackCoordinator {
    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    @Volatile
    var bluetoothExclusiveMode: Boolean = false
        private set

    @Volatile
    var serviceInstance: CarPlaybackService? = null
        internal set

    val exoPlayer: ExoPlayer?
        get() = serviceInstance?.exoPlayer

    internal fun updateState(reducer: (PlaybackUiState) -> PlaybackUiState) {
        _state.update(reducer)
    }

    fun setBluetoothExclusiveMode(enabled: Boolean) {
        bluetoothExclusiveMode = enabled
    }

    /**
     * Stops ExoPlayer completely, cancels any pending YouTube stream resolution, optionally clears
     * the loaded track/queue and abandons Android AudioFocus so Bluetooth A2DP or another exclusive
     * feature can run with zero overlap or 1-second focus cutoffs.
     */
    fun stopAndReleaseForModeSwitch(
        clearCurrentTrack: Boolean = true,
        releaseAudioFocus: Boolean = true
    ) {
        serviceInstance?.stopAndReleaseAudio(clearCurrentTrack, releaseAudioFocus)
        if (clearCurrentTrack) {
            updateState {
                it.copy(
                    currentTrack = null,
                    queue = emptyList(),
                    currentIndex = 0,
                    isPlaying = false,
                    isBuffering = false,
                    isDuckedByNav = false,
                    positionMs = 0L,
                    durationMs = 0L,
                    errorMessage = null,
                    qualityLabel = "Sẵn sàng"
                )
            }
        } else {
            updateState {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    isDuckedByNav = false
                )
            }
        }
    }

    fun startAndPlay(context: Context, track: MediaTrack, queueContext: List<MediaTrack>) {
        bluetoothExclusiveMode = false
        CarNetworkHelper.ensureInternetNetworkBound(context)
        val idx = queueContext.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        val finalQueue = if (queueContext.isEmpty()) listOf(track) else queueContext
        updateState {
            it.copy(
                currentTrack = track,
                queue = finalQueue,
                currentIndex = idx,
                isBuffering = true,
                errorMessage = null,
                qualityLabel = "Đang mở..."
            )
        }

        val svc = serviceInstance
        if (svc != null) {
            svc.playTrackFromQueue(track, finalQueue)
        } else {
            ResumeStateStore(context).savePlaybackSnapshot(finalQueue, idx, 0L)
            val intent = Intent(context, CarPlaybackService::class.java).apply {
                action = CarPlaybackService.ACTION_PLAY_SAVED_IMMEDIATELY
            }
            try {
                // Foreground Activity is allowed to call startService directly on API 23-35 without
                // triggering Android 8-14's 5-second ForegroundServiceDidNotStartInTimeException on slow 4G!
                context.startService(intent)
            } catch (_: Throwable) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching { context.startForegroundService(intent) }
                }
            }
        }
    }

    fun ensureServiceStarted(context: Context) {
        if (serviceInstance == null) {
            val intent = Intent(context, CarPlaybackService::class.java)
            runCatching { context.startService(intent) }
        }
    }

    fun togglePlayPause() = serviceInstance?.togglePlayPause()
    fun skipNext() = serviceInstance?.skipRelative(1)
    fun skipPrevious() = serviceInstance?.skipRelative(-1)
    fun seekToFraction(fraction: Float) = serviceInstance?.seekToFraction(fraction)
    fun nudgeSeconds(deltaSec: Int) = serviceInstance?.nudgeMs(deltaSec * 1000L)
    fun setAudioOnly(enabled: Boolean) = serviceInstance?.setAudioOnlyMode(enabled)
    fun cycleResolution() = serviceInstance?.cycleMaxVideoHeight()
}

@OptIn(UnstableApi::class)
class CarPlaybackService : MediaSessionService() {

    companion object {
        const val ACTION_AUTO_RESUME = "com.lptube.car.action.AUTO_RESUME"
        const val ACTION_PLAY_SAVED_IMMEDIATELY = "com.lptube.car.action.PLAY_SAVED_IMMEDIATELY"
        private const val NAV_DUCK_VOLUME = 0.25f
        private const val NORMAL_VOLUME = 1.0f
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var resolveJob: Job? = null
    private var progressJob: Job? = null

    internal var exoPlayer: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private lateinit var stateStore: ResumeStateStore
    private lateinit var audioManager: AudioManager

    private var audioFocusRequestOreo: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var resumeAfterTransientFocusLoss = false

    private var queue: MutableList<MediaTrack> = ArrayList()
    private var currentIndex: Int = 0
    private var autoRecoveredVideoToAudio: Boolean = false
    private var autoRefreshedExpiredStream: Boolean = false
    @Volatile
    private var activeUserAgent: String = "Mozilla/5.0"

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // VietMap / Google Maps voice alert: smoothly duck music to 25% without stopping!
                exoPlayer?.volume = NAV_DUCK_VOLUME
                PlaybackCoordinator.updateState { it.copy(isDuckedByNav = true) }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                exoPlayer?.volume = NORMAL_VOLUME
                PlaybackCoordinator.updateState { it.copy(isDuckedByNav = false) }
                if (resumeAfterTransientFocusLoss) {
                    resumeAfterTransientFocusLoss = false
                    exoPlayer?.play()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Bluetooth hands-free phone call in car: pause and auto-resume after call ends
                resumeAfterTransientFocusLoss = exoPlayer?.isPlaying == true
                exoPlayer?.pause()
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeAfterTransientFocusLoss = false
                hasAudioFocus = false
                exoPlayer?.pause()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        RustBridge.ensureInitialized(this)
        stateStore = ResumeStateStore(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val player = buildCarOptimizedExoPlayer()
        exoPlayer = player

        // Wrap ExoPlayer so Steering Wheel Controls (Next / Previous) always dispatch to our unified queue,
        // while yielding completely during exclusive Bluetooth mode so LPTube Car never hijacks BT AVRCP keys!
        val steeringWheelForwarder = object : ForwardingPlayer(player) {
            override fun getAvailableCommands(): Player.Commands {
                if (PlaybackCoordinator.bluetoothExclusiveMode) {
                    return Player.Commands.EMPTY
                }
                return super.getAvailableCommands()
                    .buildUpon()
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                if (PlaybackCoordinator.bluetoothExclusiveMode) return false
                if (command == Player.COMMAND_SEEK_TO_NEXT ||
                    command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ||
                    command == Player.COMMAND_SEEK_TO_PREVIOUS ||
                    command == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
                ) {
                    return queue.isNotEmpty()
                }
                return super.isCommandAvailable(command)
            }

            override fun play() {
                if (PlaybackCoordinator.bluetoothExclusiveMode) return
                super.play()
            }

            override fun pause() {
                if (PlaybackCoordinator.bluetoothExclusiveMode) return
                super.pause()
            }

            override fun seekToNext() {
                if (PlaybackCoordinator.bluetoothExclusiveMode) return
                skipRelative(1)
            }

            override fun seekToNextMediaItem() {
                if (PlaybackCoordinator.bluetoothExclusiveMode) return
                skipRelative(1)
            }

            override fun seekToPrevious() {
                if (PlaybackCoordinator.bluetoothExclusiveMode) return
                skipRelative(-1)
            }

            override fun seekToPreviousMediaItem() {
                if (PlaybackCoordinator.bluetoothExclusiveMode) return
                skipRelative(-1)
            }
        }

        val sessionActivityPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        mediaSession = MediaSession.Builder(this, steeringWheelForwarder)
            .setSessionActivity(sessionActivityPi)
            .build()

        PlaybackCoordinator.serviceInstance = this
        PlaybackCoordinator.updateState {
            it.copy(
                audioOnly = stateStore.audioOnlyMode,
                maxVideoHeight = stateStore.maxVideoHeight
            )
        }

        // Restore last saved queue without auto-playing unless requested by intent
        stateStore.loadPlaybackSnapshot()?.let { (savedQueue, idx, pos) ->
            queue.clear()
            queue.addAll(savedQueue)
            currentIndex = idx
            PlaybackCoordinator.updateState {
                it.copy(
                    queue = queue.toList(),
                    currentIndex = currentIndex,
                    currentTrack = queue.getOrNull(currentIndex),
                    positionMs = pos
                )
            }
        }

        startProgressTicker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_AUTO_RESUME -> {
                stateStore.loadPlaybackSnapshot()?.let { (savedQueue, idx, pos) ->
                    queue.clear()
                    queue.addAll(savedQueue)
                    currentIndex = idx
                    loadCurrentTrack(startPositionMs = pos, autoPlay = true)
                }
            }
            ACTION_PLAY_SAVED_IMMEDIATELY -> {
                stateStore.loadPlaybackSnapshot()?.let { (savedQueue, idx, _) ->
                    queue.clear()
                    queue.addAll(savedQueue)
                    currentIndex = idx
                    loadCurrentTrack(startPositionMs = 0L, autoPlay = true)
                }
            }
        }
        return START_STICKY
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    private fun buildCarOptimizedExoPlayer(): ExoPlayer {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val isLowRamHeadUnit = am.isLowRamDevice || memInfo.totalMem <= 2_200_000_000L

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ if (isLowRamHeadUnit) 10_000 else 15_000,
                /* maxBufferMs = */ if (isLowRamHeadUnit) 22_000 else 35_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 3_000
            )
            .setTargetBufferBytes(if (isLowRamHeadUnit) 8 * 1024 * 1024 else 16 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        return ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            // Keep false on Car Head Units: BT A2DP/HFP route transitions frequently broadcast
            // AUDIO_BECOMING_NOISY which would otherwise stop local/YouTube music after 1 second.
            .setHandleAudioBecomingNoisy(false)
            .build()
            .apply {
                applyVideoTrackDisableState(this, stateStore.audioOnlyMode)
                addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        PlaybackCoordinator.updateState { it.copy(isPlaying = isPlaying) }
                        if (isPlaying) {
                            requestCarAudioFocus()
                        } else {
                            persistSnapshotNow()
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        val buffering = playbackState == Player.STATE_BUFFERING
                        PlaybackCoordinator.updateState {
                            it.copy(
                                isBuffering = buffering,
                                durationMs = duration.coerceAtLeast(0L)
                            )
                        }
                        if (playbackState == Player.STATE_ENDED) {
                            skipRelative(1)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val activeTrack = queue.getOrNull(currentIndex)
                        val resumePos = currentPosition.coerceAtLeast(0L)
                        // 1. If a Car Head Unit's hardware video decoder fails in Video mode, switch to Audio-Only
                        if (activeTrack?.sourceType == SourceType.YOUTUBE_VIDEO &&
                            !stateStore.audioOnlyMode &&
                            !autoRecoveredVideoToAudio
                        ) {
                            autoRecoveredVideoToAudio = true
                            stateStore.audioOnlyMode = true
                            applyVideoTrackDisableState(this@apply, true)
                            PlaybackCoordinator.updateState {
                                it.copy(
                                    audioOnly = true,
                                    qualityLabel = "Tự chuyển Chỉ Nhạc..."
                                )
                            }
                            loadCurrentTrack(startPositionMs = resumePos, autoPlay = true, isAutoRecovery = true)
                            return
                        }

                        // 2. If a paused YouTube stream URL expired or dropped on 4G, re-resolve fresh URL once!
                        if (activeTrack?.sourceType == SourceType.YOUTUBE_VIDEO &&
                            !autoRefreshedExpiredStream
                        ) {
                            autoRefreshedExpiredStream = true
                            PlaybackCoordinator.updateState {
                                it.copy(qualityLabel = "Đang làm mới luồng...")
                            }
                            loadCurrentTrack(startPositionMs = resumePos, autoPlay = true, isAutoRecovery = true)
                            return
                        }

                        PlaybackCoordinator.updateState {
                            it.copy(
                                isBuffering = false,
                                errorMessage = "Lỗi phát: ${error.localizedMessage ?: error.errorCodeName}"
                            )
                        }
                    }
                })
            }
    }

    fun stopAndReleaseAudio(clearCurrentTrack: Boolean, releaseAudioFocus: Boolean) {
        resolveJob?.cancel()
        resolveJob = null
        resumeAfterTransientFocusLoss = false

        exoPlayer?.let { player ->
            player.playWhenReady = false
            player.pause()
            player.stop()
            if (clearCurrentTrack) {
                player.clearMediaItems()
            }
        }
        if (clearCurrentTrack) {
            queue.clear()
            currentIndex = 0
        }
        if (releaseAudioFocus) {
            abandonCarAudioFocus()
        }
        PlaybackCoordinator.updateState {
            if (clearCurrentTrack) {
                it.copy(
                    currentTrack = null,
                    queue = emptyList(),
                    currentIndex = 0,
                    isPlaying = false,
                    isBuffering = false,
                    isDuckedByNav = false,
                    positionMs = 0L,
                    durationMs = 0L,
                    errorMessage = null,
                    qualityLabel = "Sẵn sàng"
                )
            } else {
                it.copy(isPlaying = false, isBuffering = false, isDuckedByNav = false)
            }
        }
    }

    fun playTrackFromQueue(track: MediaTrack, queueContext: List<MediaTrack>) {
        PlaybackCoordinator.setBluetoothExclusiveMode(false)
        queue.clear()
        if (queueContext.isEmpty()) {
            queue.add(track)
            currentIndex = 0
        } else {
            queue.addAll(queueContext)
            val found = queue.indexOfFirst { it.id == track.id }
            if (found >= 0) {
                currentIndex = found
            } else {
                queue.add(0, track)
                currentIndex = 0
            }
        }
        loadCurrentTrack(startPositionMs = 0L, autoPlay = true)
    }

    fun togglePlayPause() {
        if (PlaybackCoordinator.bluetoothExclusiveMode) return
        val player = exoPlayer ?: return
        if (player.isPlaying) {
            player.pause()
        } else {
            if (player.playbackState == Player.STATE_IDLE && queue.isNotEmpty()) {
                loadCurrentTrack(startPositionMs = PlaybackCoordinator.state.value.positionMs, autoPlay = true)
            } else if (queue.isNotEmpty()) {
                requestCarAudioFocus()
                player.play()
            }
        }
    }

    fun skipRelative(delta: Int) {
        if (queue.isEmpty()) return
        currentIndex = (currentIndex + delta + queue.size) % queue.size
        loadCurrentTrack(startPositionMs = 0L, autoPlay = true)
    }

    fun seekToFraction(fraction: Float) {
        val player = exoPlayer ?: return
        val dur = player.duration
        if (dur > 0L && dur != C.TIME_UNSET) {
            val target = (dur * fraction.coerceIn(0f, 1f)).toLong()
            player.seekTo(target)
            PlaybackCoordinator.updateState { it.copy(positionMs = target) }
        }
    }

    fun nudgeMs(deltaMs: Long) {
        val player = exoPlayer ?: return
        val dur = player.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: Long.MAX_VALUE
        val target = (player.currentPosition + deltaMs).coerceIn(0L, dur)
        player.seekTo(target)
        PlaybackCoordinator.updateState { it.copy(positionMs = target) }
    }

    fun setAudioOnlyMode(enabled: Boolean) {
        if (stateStore.audioOnlyMode == enabled) return
        stateStore.audioOnlyMode = enabled
        val player = exoPlayer
        if (player != null) {
            applyVideoTrackDisableState(player, enabled)
        }

        val current = queue.getOrNull(currentIndex)
        PlaybackCoordinator.updateState {
            it.copy(
                audioOnly = enabled,
                qualityLabel = if (enabled && current?.sourceType == SourceType.LOCAL_VIDEO) {
                    "MP4 Audio-Only"
                } else {
                    it.qualityLabel
                }
            )
        }

        // For YouTube, seamlessly switch between pure M4A audio stream and H.264 video stream at current position!
        if (current?.sourceType == SourceType.YOUTUBE_VIDEO && player != null) {
            val resumePos = player.currentPosition.coerceAtLeast(0L)
            val wasPlaying = player.isPlaying
            loadCurrentTrack(startPositionMs = resumePos, autoPlay = wasPlaying)
        }
    }

    fun cycleMaxVideoHeight() {
        val nextHeight = when (stateStore.maxVideoHeight) {
            360 -> 480
            480 -> 720
            else -> 360
        }
        stateStore.maxVideoHeight = nextHeight
        PlaybackCoordinator.updateState { it.copy(maxVideoHeight = nextHeight) }

        val current = queue.getOrNull(currentIndex)
        val player = exoPlayer
        if (!stateStore.audioOnlyMode && current?.sourceType == SourceType.YOUTUBE_VIDEO && player != null) {
            val resumePos = player.currentPosition.coerceAtLeast(0L)
            val wasPlaying = player.isPlaying
            loadCurrentTrack(startPositionMs = resumePos, autoPlay = wasPlaying)
        }
    }

    private fun applyVideoTrackDisableState(player: ExoPlayer, disableVideo: Boolean) {
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, disableVideo)
            .build()
    }

    private fun loadCurrentTrack(
        startPositionMs: Long,
        autoPlay: Boolean,
        isAutoRecovery: Boolean = false
    ) {
        val track = queue.getOrNull(currentIndex) ?: return
        val player = exoPlayer ?: return
        resolveJob?.cancel()
        if (!isAutoRecovery) {
            autoRecoveredVideoToAudio = false
            autoRefreshedExpiredStream = false
        }
        CarNetworkHelper.ensureInternetNetworkBound(this)

        val audioOnly = stateStore.audioOnlyMode
        applyVideoTrackDisableState(player, audioOnly)

        PlaybackCoordinator.updateState {
            it.copy(
                currentTrack = track,
                queue = queue.toList(),
                currentIndex = currentIndex,
                isBuffering = true,
                errorMessage = null,
                positionMs = startPositionMs,
                qualityLabel = when (track.sourceType) {
                    SourceType.LOCAL_AUDIO -> "Offline Audio"
                    SourceType.LOCAL_VIDEO -> if (audioOnly) "MP4 Audio-Only" else "Offline MP4"
                    else -> "Đang kết nối..."
                }
            )
        }
        stateStore.savePlaybackSnapshot(queue, currentIndex, startPositionMs)

        if (track.sourceType == SourceType.LOCAL_AUDIO || track.sourceType == SourceType.LOCAL_VIDEO) {
            val metadata = MediaMetadata.Builder()
                .setTitle(track.title)
                .setArtist(track.subtitle)
                .build()

            val item = MediaItem.Builder()
                .setMediaId(track.id)
                .setUri(Uri.parse(track.uriOrVideoId))
                .setMediaMetadata(metadata)
                .build()

            val extractors = DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true)
                .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)

            val localSource = ProgressiveMediaSource.Factory(
                DefaultDataSource.Factory(this),
                extractors
            ).createMediaSource(item)

            if (autoPlay) requestCarAudioFocus()
            player.setMediaSource(localSource, startPositionMs)
            player.prepare()
            player.playWhenReady = autoPlay
            return
        }

        // YouTube Video: Resolve stream via Rust Core (rustls + multi-client fallback)
        resolveJob = serviceScope.launch {
            val maxH = stateStore.maxVideoHeight
            val res = RustBridge.resolveStream(
                videoId = track.uriOrVideoId,
                audioOnly = audioOnly,
                maxHeight = maxH
            )

            res.onFailure { err ->
                PlaybackCoordinator.updateState {
                    it.copy(
                        isBuffering = false,
                        errorMessage = err.message ?: "Không thể phát video YouTube này"
                    )
                }
            }.onSuccess { resolved ->
                // Guard against race condition if user switched to Local or Bluetooth while resolving
                if (PlaybackCoordinator.bluetoothExclusiveMode ||
                    queue.getOrNull(currentIndex)?.id != track.id
                ) {
                    return@launch
                }
                activeUserAgent = resolved.userAgent
                val metadata = MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(resolved.author.ifBlank { track.subtitle })
                    .setArtworkUri(track.thumbnailUrl.takeIf { it.isNotBlank() }?.let(Uri::parse))
                    .build()

                val rustFactory = RustHttpDataSource.Factory { activeUserAgent }
                val extractors = DefaultExtractorsFactory()
                    .setConstantBitrateSeekingEnabled(true)
                    .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)

                val primaryItem = MediaItem.Builder()
                    .setMediaId(track.id)
                    .setUri(Uri.parse(resolved.primaryUrl))
                    .setMediaMetadata(metadata)
                    .build()

                val mediaSource: MediaSource = when {
                    resolved.isHls -> {
                        HlsMediaSource.Factory(rustFactory).createMediaSource(primaryItem)
                    }
                    resolved.secondaryAudioUrl != null -> {
                        val videoSrc = ProgressiveMediaSource.Factory(rustFactory, extractors)
                            .createMediaSource(primaryItem)
                        val audioItem = MediaItem.fromUri(Uri.parse(resolved.secondaryAudioUrl))
                        val audioSrc = ProgressiveMediaSource.Factory(rustFactory, extractors)
                            .createMediaSource(audioItem)
                        MergingMediaSource(videoSrc, audioSrc)
                    }
                    else -> {
                        ProgressiveMediaSource.Factory(rustFactory, extractors)
                            .createMediaSource(primaryItem)
                    }
                }

                PlaybackCoordinator.updateState {
                    it.copy(qualityLabel = resolved.qualityLabel)
                }

                if (autoPlay) requestCarAudioFocus()
                player.setMediaSource(mediaSource, startPositionMs)
                player.prepare()
                player.playWhenReady = autoPlay
            }
        }
    }

    private fun requestCarAudioFocus() {
        if (hasAudioFocus) return
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
            audioFocusRequestOreo = req
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
        hasAudioFocus = (granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    private fun abandonCarAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequestOreo?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusListener)
        }
        hasAudioFocus = false
    }

    private fun startProgressTicker() {
        progressJob?.cancel()
        progressJob = serviceScope.launch {
            var tickCount = 0
            while (isActive) {
                val p = exoPlayer
                if (p != null) {
                    val pos = p.currentPosition.coerceAtLeast(0L)
                    val dur = p.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
                    PlaybackCoordinator.updateState {
                        it.copy(positionMs = pos, durationMs = dur)
                    }
                    tickCount++
                    if (p.isPlaying && tickCount % 10 == 0) {
                        persistSnapshotNow()
                    }
                }
                delay(500L)
            }
        }
    }

    private fun persistSnapshotNow() {
        val p = exoPlayer ?: return
        if (queue.isNotEmpty()) {
            stateStore.savePlaybackSnapshot(queue, currentIndex, p.currentPosition.coerceAtLeast(0L))
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        persistSnapshotNow()
        val player = exoPlayer
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        persistSnapshotNow()
        progressJob?.cancel()
        resolveJob?.cancel()
        serviceScope.cancel()
        abandonCarAudioFocus()
        PlaybackCoordinator.serviceInstance = null
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        exoPlayer = null
        super.onDestroy()
    }
}
