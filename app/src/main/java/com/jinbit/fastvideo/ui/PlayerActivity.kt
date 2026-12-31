package com.jinbit.fastvideo.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.LocalVideoItem
import com.jinbit.fastvideo.model.LocalVideoScanner
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.model.VideoLibraryStore
import com.jinbit.fastvideo.net.StreamingMediaSupport
import com.jinbit.fastvideo.sniffer.HlsSniffer
import com.jinbit.fastvideo.subtitle.SubtitleTrackSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sign

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var controlsRoot: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var topActionRow: LinearLayout
    private lateinit var statusCluster: PlayerStatusCluster
    private lateinit var subtitleController: PlayerSubtitleController
    private lateinit var bottomBar: LinearLayout
    private lateinit var tvTitle: TextView
    private lateinit var tvModeBadge: TextView
    private lateinit var btnBack: TextView
    private lateinit var btnSpeed: TextView
    private lateinit var btnDecoder: TextView
    private lateinit var btnRatio: TextView
    private lateinit var btnRotate: ImageView
    private lateinit var btnLock: TextView
    private lateinit var btnPlaylist: TextView
    private lateinit var btnPlayPause: ImageView
    private lateinit var btnPrevVideo: ImageView
    private lateinit var btnNextVideo: ImageView
    private lateinit var tvTimeCurrent: TextView
    private lateinit var tvTimeTotal: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var centerHud: TextView
    private lateinit var btnErrorRetry: TextView
    private lateinit var loadingSpinner: ProgressBar

    // In-hierarchy dark speed menu overlay (no PopupWindow focus theft / no MIUI white bar flash!)
    private lateinit var speedScrim: FrameLayout
    private lateinit var speedMenuCol: LinearLayout

    // Full-height right-side translucent playlist drawer
    private enum class PlaylistSortMode { NEWEST, LARGEST, NAME }
    private enum class PlayLoopMode(
        private val labelZh: String,
        private val labelEn: String,
        private val descZh: String,
        private val descEn: String
    ) {
        SINGLE_LOOP("单循环", "Single", "单集循环播放", "Repeat current video"),
        LIST_LOOP("列表循环", "List Loop", "按列表顺序循环连播", "Play all in order"),
        SHUFFLE_LOOP("随机循环", "Shuffle", "全列表不重复随机循环", "Non-repeating shuffle");

        val label: String get() = tr(labelZh, labelEn)
        val hudDesc: String get() = tr(descZh, descEn)
    }
    private lateinit var playlistScrim: FrameLayout
    private lateinit var playlistPanel: LinearLayout
    private lateinit var tvPlaylistHeaderTitle: TextView
    private lateinit var btnLoopModeToggle: LinearLayout
    private lateinit var ivLoopModeIcon: ImageView
    private lateinit var tvLoopModeLabel: TextView
    private val sortTabViews = ArrayList<TextView>(3)
    private lateinit var playlistRv: RecyclerView
    private val playlistAdapter = PlaylistAdapter()
    private var allLocalVideos: List<LocalVideoItem> = emptyList()
    private var playlistItems: List<LocalVideoItem> = emptyList()
    private var playlistIndexByPath: Map<String, Int> = emptyMap()
    private var playlistSortMode: PlaylistSortMode = PlaylistSortMode.NEWEST
    private var playlistSortAscending: Boolean = false
    private var playLoopMode: PlayLoopMode = PlayLoopMode.LIST_LOOP
    private val shuffleHistoryPaths = LinkedHashSet<String>()
    private var currentLocalPath: String = ""
    private var currentLocalSizeBytes: Long = 0L
    private var loadPlaylistJob: Job? = null
    private var sortPlaylistJob: Job? = null
    private var pendingOpenDrawerWhenLoaded: Boolean = false
    private var prewarmedDrawerPool: Boolean = false
    private val thumbDir: File by lazy { VideoThumbLoader.thumbDirOf(this) }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isUserSeeking = false
    private var isLocked = false
    private var lastSeekBarDispatchAtMs = 0L
    private var lastSeekBarDispatchedTargetMs = -1L

    private val showBufferingSpinnerRunnable = Runnable {
        if (player?.playbackState == Player.STATE_BUFFERING) {
            loadingSpinner.visibility = View.VISIBLE
        }
    }

    private enum class TransportIconKind { PLAY, PAUSE, PREV, NEXT, ORIENTATION_COMBO }
    private var lastPlayIconIsPlaying: Boolean? = null
    private val navHistoryPaths = ArrayList<String>()
    private var navHistoryCursor: Int = -1

    private var currentUriStr: String = ""
    private var currentAudioUriStr: String? = null
    private var currentIsHls: Boolean = false
    private var currentHeaders: Map<String, String> = emptyMap()
    private var currentOnlineSubtitles: List<SubtitleTrackSpec> = emptyList()
    private var useSoftwareDecoder: Boolean = false
    private var activeDecoderName: String = ""

    @Volatile
    private var activeSpeed = 1.0f
    private var normalSpeed = 1.0f
    private var isLongPressSpeed = false
    private var isLocalFile = false
    private var resumeKey = ""
    private var playlistScopeMode: String = PLAYLIST_MODE_DOWNLOADED
    private var playlistFolderPath: String = ""
    private var currentResizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
    private var autoRetriedOnce = false
    private var userOverrodeOrientation = false

    private data class QuickJumpBtn(val view: TextView, val fullLabel: String, val compactLabel: String)
    private val quickJumpBtns = ArrayList<QuickJumpBtn>(6)

    private val speedPresets = intArrayOf(1, 2, 3, 4, 6, 8)

    private val progressTicker = object : Runnable {
        override fun run() {
            updateProgressUi()
            mainHandler.postDelayed(this, 450L)
        }
    }

    private val autoHideRunnable = Runnable {
        if (player?.isPlaying == true &&
            !isUserSeeking &&
            speedScrim.visibility != View.VISIBLE &&
            !(::subtitleController.isInitialized && subtitleController.isMenuVisible) &&
            playlistScrim.visibility != View.VISIBLE
        ) {
            setControlsVisible(false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        hideSystemBars()

        val rawUriStr = intent.getStringExtra(EXTRA_URI) ?: intent.dataString
        if (rawUriStr.isNullOrBlank()) {
            Toast.makeText(this, tr("无效的视频地址", "Invalid video URL"), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val uriStr = HlsSniffer.sanitizeLegacyStreamUrl(rawUriStr)
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank {
            Uri.parse(uriStr).lastPathSegment ?: tr("视频播放", "Video")
        }
        val isHls = intent.getBooleanExtra(EXTRA_IS_HLS, uriStr.lowercase().contains(".m3u8"))
        isLocalFile = intent.getBooleanExtra(
            EXTRA_IS_LOCAL,
            uriStr.startsWith("/") || uriStr.startsWith("file://") || uriStr.startsWith("content://")
        )
        val resolvedFile = if (isLocalFile) {
            LocalVideoScanner.resolveRealFileFromUri(this, uriStr)
        } else null

        resumeKey = resolvedFile?.absolutePath ?: uriStr
        currentLocalPath = if (isLocalFile) {
            resolvedFile?.absolutePath ?: (Uri.parse(uriStr).path ?: uriStr)
        } else ""
        currentLocalSizeBytes = if (resolvedFile != null && resolvedFile.exists()) {
            resolvedFile.length()
        } else 0L

        val explicitMode = intent.getStringExtra(EXTRA_PLAYLIST_MODE)
        val explicitFolder = intent.getStringExtra(EXTRA_PLAYLIST_FOLDER).orEmpty()
        if (!explicitMode.isNullOrBlank()) {
            playlistScopeMode = explicitMode
            playlistFolderPath = explicitFolder.ifBlank { resolvedFile?.parentFile?.absolutePath.orEmpty() }
        } else if (isLocalFile && resolvedFile?.parentFile != null) {
            // Opened directly from system file manager / USB browser -> lock playlist to that same folder!
            playlistScopeMode = PLAYLIST_MODE_FOLDER
            playlistFolderPath = resolvedFile.parentFile!!.absolutePath
        } else {
            playlistScopeMode = PLAYLIST_MODE_DOWNLOADED
            playlistFolderPath = ""
        }

        if (currentLocalPath.isNotBlank()) {
            shuffleHistoryPaths.add(currentLocalPath)
            navHistoryPaths.add(currentLocalPath)
            navHistoryCursor = 0
        }
        playLoopMode = PlayLoopMode.entries[DownloadRepository.getPlayerLoopMode()]
        playlistSortMode = PlaylistSortMode.entries[DownloadRepository.getPlayerPlaylistSort()]
        playlistSortAscending = DownloadRepository.isPlayerPlaylistSortAscending()
        useSoftwareDecoder = DownloadRepository.isDefaultSoftwareDecoder()

        val headers = parseHeadersJson(intent.getStringExtra(EXTRA_HEADERS_JSON))
        val rawAudioUri = intent.getStringExtra(EXTRA_AUDIO_URI)?.trim()?.takeIf { it.isNotBlank() }
        currentOnlineSubtitles = SubtitleTrackSpec.fromJsonArrayString(intent.getStringExtra(EXTRA_SUBTITLES_JSON))
        currentUriStr = uriStr
        currentAudioUriStr = rawAudioUri?.let { HlsSniffer.sanitizeLegacyStreamUrl(it) }
        currentIsHls = isHls
        currentHeaders = headers
        userOverrodeOrientation = false

        if (isLocalFile && resolvedFile != null) {
            probeLocalVideoIsLandscape(resolvedFile)?.let { isLand ->
                applyTargetVideoOrientation(isLand)
            }
        }

        buildPlayerUi(title)
        subtitleController.setExternalOnlineSubtitles(currentOnlineSubtitles)
        updateOrientationLayout(resources.configuration.orientation)
        initExoPlayer(uriStr, isHls, headers, overrideStartPosMs = null, playImmediately = true)
        if (isLocalFile && currentLocalPath.isNotBlank()) {
            loadPlaylistAsync()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::playlistScrim.isInitialized && playlistScrim.visibility == View.VISIBLE) {
                    closePlaylistDrawer()
                    return
                }
                if (::subtitleController.isInitialized && subtitleController.isMenuVisible) {
                    subtitleController.hideMenu()
                    scheduleAutoHide()
                    return
                }
                if (::speedScrim.isInitialized && speedScrim.visibility == View.VISIBLE) {
                    speedScrim.visibility = View.GONE
                    scheduleAutoHide()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemBars()
        updateOrientationLayout(newConfig.orientation)
        if (::controlsRoot.isInitialized) {
            ViewCompat.requestApplyInsets(controlsRoot)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (::statusCluster.isInitialized) {
            statusCluster.attach()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildPlayerUi(title: String) {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            keepScreenOn = true
        }
        root.addView(playerView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        loadingSpinner = ProgressBar(this).apply {
            visibility = if (isLocalFile) View.GONE else View.VISIBLE
        }
        root.addView(
            loadingSpinner,
            FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER)
        )

        centerHud = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = roundedBg("#CC000000", 12f)
            visibility = View.GONE
        }
        root.addView(
            centerHud,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER)
        )

        btnErrorRetry = TextView(this).apply {
            text = tr("↻ 网络波动，点击重试播放", "↻ Network error · Tap to retry")
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = roundedStrokeBg("#DD18B368", "#FFFFFF", 20f, dp(1))
            visibility = View.GONE
            setOnClickListener {
                visibility = View.GONE
                loadingSpinner.visibility = View.VISIBLE
                player?.prepare()
                player?.play()
            }
        }
        root.addView(
            btnErrorRetry,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER)
        )

        controlsRoot = FrameLayout(this)

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xD8000000.toInt(), Color.TRANSPARENT)
            )
        }
        statusCluster = PlayerStatusCluster(this)
        topBar.addView(
            statusCluster.view,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = Gravity.END
            }
        )

        topActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnBack = pillButton(tr("← 返回", "← Back")) { finish() }
        tvModeBadge = TextView(this).apply {
            text = if (isLocalFile) tr("本地秒播", "Local") else tr("在线流式", "Stream")
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = roundedBg(if (isLocalFile) "#18B368" else "#2A7DE1", 6f)
        }
        tvTitle = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(10), 0)
        }
        subtitleController = PlayerSubtitleController(
            context = this,
            playerView = playerView,
            onFlashHud = { msg -> flashHud(msg) },
            onCancelAutoHide = {
                speedScrim.visibility = View.GONE
                mainHandler.removeCallbacks(autoHideRunnable)
            },
            onScheduleAutoHide = { scheduleAutoHide() }
        )
        btnSpeed = pillButton(tr("倍速 1x", "Speed 1x")).apply {
            background = roundedStrokeBg("#B8101815", "#22E58A", 16f, dp(1))
            setOnClickListener {
                subtitleController.hideMenu()
                toggleSpeedMenu()
            }
        }
        btnDecoder = pillButton(tr("硬解", "HW")) { toggleDecoderMode() }
        syncDecoderBtnUi()
        btnRatio = pillButton(tr("比例", "Fit")).apply {
            background = roundedStrokeBg("#AA1A1F24", "#38FFFFFF", 16f, dp(1))
            setOnClickListener { toggleResizeMode() }
        }

        topActionRow.addView(btnBack)
        topActionRow.addView(tvModeBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) })
        topActionRow.addView(tvTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        topActionRow.addView(
            subtitleController.buttonView,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(6) }
        )
        topActionRow.addView(btnSpeed)
        topActionRow.addView(btnDecoder, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(6) })
        topActionRow.addView(btnRatio, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(6) })
        topBar.addView(
            topActionRow,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        )

        controlsRoot.addView(topBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        btnLock = pillButton("🔓") {
            isLocked = !isLocked
            speedScrim.visibility = View.GONE
            subtitleController.hideMenu()
            if (isLocked) closePlaylistDrawer(showControlsAfter = false)
            btnLock.text = if (isLocked) tr("🔒 已锁屏", "🔒 Locked") else "🔓"
            topBar.visibility = if (isLocked) View.GONE else View.VISIBLE
            bottomBar.visibility = if (isLocked) View.GONE else View.VISIBLE
            btnPlaylist.visibility = if (isLocked || !isLocalFile) View.GONE else View.VISIBLE
        }
        controlsRoot.addView(
            btnLock,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START).apply {
                leftMargin = dp(20)
            }
        )

        btnPlaylist = pillButton(tr("☰ 列表", "☰ List")).apply {
            background = roundedStrokeBg("#7A1C2228", "#55FFFFFF", 18f, dp(1))
            setPadding(dp(13), dp(8), dp(13), dp(8))
            visibility = if (isLocalFile) View.VISIBLE else View.GONE
            setOnClickListener { openPlaylistDrawer() }
        }
        controlsRoot.addView(
            btnPlaylist,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.END).apply {
                rightMargin = dp(20)
            }
        )

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xDD000000.toInt(), Color.TRANSPARENT)
            )
        }

        val quickJumpScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val quickJumpRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        btnPrevVideo = transportIconButton(TransportIconKind.PREV, tr("上一部", "Previous")) {
            playPrevInPlaylist()
        }.apply {
            visibility = View.GONE
        }
        btnNextVideo = transportIconButton(TransportIconKind.NEXT, tr("下一部", "Next")) {
            playNextInPlaylist(manual = true)
        }.apply {
            visibility = View.GONE
        }

        quickJumpRow.addView(
            btnPrevVideo,
            LinearLayout.LayoutParams(dp(40), dp(31)).apply {
                rightMargin = dp(6)
            }
        )

        quickJumpBtns.clear()
        val jumps = listOf(
            Triple("<< 10m", "<<10m", -600_000L),
            Triple("< 1m", "<1m", -60_000L),
            Triple("< 10s", "<10s", -10_000L),
            Triple("10s >", "10s>", 10_000L),
            Triple("1m >", "1m>", 60_000L),
            Triple("10m >>", "10m>>", 600_000L)
        )
        for ((fullLabel, compactLabel, deltaMs) in jumps) {
            val jb = pillButton(fullLabel) { seekRelative(deltaMs) }
            quickJumpBtns.add(QuickJumpBtn(jb, fullLabel, compactLabel))
            quickJumpRow.addView(
                jb,
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    leftMargin = dp(4)
                    rightMargin = dp(4)
                }
            )
        }

        quickJumpRow.addView(
            btnNextVideo,
            LinearLayout.LayoutParams(dp(40), dp(31)).apply {
                leftMargin = dp(6)
            }
        )

        quickJumpScroll.addView(quickJumpRow, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        bottomBar.addView(
            quickJumpScroll,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        )

        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        btnPlayPause = transportIconButton(TransportIconKind.PAUSE, tr("播放或暂停", "Play or pause")) {
            togglePlayPause()
        }
        tvTimeCurrent = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), 0, dp(6), 0)
        }
        seekBar = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = player?.duration?.takeIf { it > 0 } ?: return
                        val target = (dur * progress) / 1000L
                        tvTimeCurrent.text = StoragePaths.formatPositionSec(target / 1000L)
                        val now = SystemClock.uptimeMillis()
                        if (now - lastSeekBarDispatchAtMs >= PlayerPlaybackPolicy.SCRUB_PREVIEW_THROTTLE_MS) {
                            lastSeekBarDispatchAtMs = now
                            lastSeekBarDispatchedTargetMs = target
                            player?.setSeekParameters(PlayerPlaybackPolicy.SCRUB_SEEK_PARAMETERS)
                            player?.seekTo(target)
                        }
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isUserSeeking = true
                    lastSeekBarDispatchAtMs = 0L
                    lastSeekBarDispatchedTargetMs = -1L
                    mainHandler.removeCallbacks(autoHideRunnable)
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val dur = player?.duration?.takeIf { it > 0 }
                    if (dur != null && sb != null) {
                        val target = (dur * sb.progress) / 1000L
                        if (PlayerPlaybackPolicy.shouldDispatchFinalReleaseSeek(target, lastSeekBarDispatchedTargetMs)) {
                            player?.setSeekParameters(PlayerPlaybackPolicy.SCRUB_SEEK_PARAMETERS)
                            player?.seekTo(target)
                        }
                    }
                    isUserSeeking = false
                    scheduleAutoHide()
                }
            })
        }
        tvTimeTotal = TextView(this).apply {
            text = "--:--"
            setTextColor(0xFFCCCCCC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(6), 0, dp(8), 0)
        }
        btnRotate = transportIconButton(TransportIconKind.ORIENTATION_COMBO, tr("切换横竖屏", "Rotate screen")) {
            toggleOrientation()
        }

        seekRow.addView(btnPlayPause, LinearLayout.LayoutParams(dp(44), dp(36)))
        seekRow.addView(tvTimeCurrent)
        seekRow.addView(seekBar, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        seekRow.addView(tvTimeTotal)
        seekRow.addView(btnRotate, LinearLayout.LayoutParams(dp(44), dp(36)))
        bottomBar.addView(seekRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        controlsRoot.addView(bottomBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        // In-view Speed Dropdown Overlay inside controlsRoot
        speedScrim = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = true
            setOnClickListener {
                visibility = View.GONE
                scheduleAutoHide()
            }
        }
        speedMenuCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = roundedStrokeBg("#F014181C", "#44FFFFFF", 12f, dp(1))
            elevation = dp(10).toFloat()
            isClickable = true
        }
        speedScrim.addView(
            speedMenuCol,
            FrameLayout.LayoutParams(dp(146), WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(76)
                rightMargin = dp(96)
            }
        )
        controlsRoot.addView(speedScrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        controlsRoot.addView(subtitleController.menuScrimView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        root.addView(controlsRoot, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        buildPlaylistDrawerUi()
        root.addView(playlistScrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val resStatusBarHeight = resources.getIdentifier("status_bar_height", "dimen", "android")
            .takeIf { it > 0 }?.let { resources.getDimensionPixelSize(it) } ?: dp(32)
        topBar.setPadding(dp(20), dp(8), dp(20), dp(14))
        bottomBar.setPadding(dp(20), dp(14), dp(20), dp(18))

        ViewCompat.setOnApplyWindowInsetsListener(controlsRoot) { _, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val sysBars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars())
            val navBars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars())
            val isPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            val baseSide = if (isPortrait) dp(12) else dp(22)
            val safeLeft = maxOf(cutout.left + dp(6), baseSide)
            val safeRight = maxOf(cutout.right + dp(6), baseSide)

            val screenW = controlsRoot.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            val topRightCutoutBottom = insets.displayCutout?.boundingRects
                ?.filter { it.top < dp(64) && it.right > (screenW * 3) / 4 }
                ?.maxOfOrNull { it.bottom } ?: 0
            val statusTopPad = if (isPortrait) {
                maxOf(topRightCutoutBottom + dp(4), dp(10))
            } else {
                maxOf(cutout.top + dp(4), dp(7))
            }
            val minActionRowTop = if (isPortrait) {
                maxOf(cutout.top + dp(4), sysBars.top + dp(4), resStatusBarHeight + dp(6), dp(36))
            } else {
                statusTopPad + dp(22)
            }
            val actionGap = (minActionRowTop - (statusTopPad + dp(16))).coerceAtLeast(dp(6))
            val effectiveActionTop = statusTopPad + dp(16) + actionGap
            val safeBottom = maxOf(navBars.bottom, dp(16))

            topBar.setPadding(safeLeft, statusTopPad, safeRight, dp(14))
            (topActionRow.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.topMargin != actionGap) {
                    lp.topMargin = actionGap
                    topActionRow.requestLayout()
                }
            }
            bottomBar.setPadding(safeLeft, dp(12), safeRight, safeBottom)
            (btnLock.layoutParams as? FrameLayout.LayoutParams)?.leftMargin = safeLeft
            (btnPlaylist.layoutParams as? FrameLayout.LayoutParams)?.rightMargin = safeRight
            (speedMenuCol.layoutParams as? FrameLayout.LayoutParams)?.apply {
                topMargin = effectiveActionTop + dp(40)
                rightMargin = safeRight + if (isPortrait) dp(12) else dp(56)
            }
            (subtitleController.menuScrimView.getChildAt(0)?.layoutParams as? FrameLayout.LayoutParams)?.apply {
                topMargin = effectiveActionTop + dp(40)
                rightMargin = safeRight + if (isPortrait) dp(36) else dp(110)
            }
            updatePlaylistPanelBounds(isPortrait, effectiveActionTop, safeRight, safeBottom)
            insets
        }

        setupTouchGestures(playerView)
        setContentView(root)
    }

    private fun updateOrientationLayout(orientation: Int) {
        if (!::tvModeBadge.isInitialized) return
        val isPortrait = orientation == Configuration.ORIENTATION_PORTRAIT
        tvModeBadge.visibility = if (isPortrait) View.GONE else View.VISIBLE
        if (::btnBack.isInitialized) {
            btnBack.text = if (isPortrait) "←" else tr("← 返回", "← Back")
            val padH = if (isPortrait) dp(9) else dp(11)
            for (b in listOf(btnBack, btnSpeed, btnDecoder, btnRatio)) {
                b.setPadding(padH, dp(6), padH, dp(6))
            }
            if (::subtitleController.isInitialized) {
                subtitleController.updateOrientationPadding(isPortrait)
            }
        }
        if (quickJumpBtns.isNotEmpty()) {
            val jumpTextSp = if (isPortrait) 11f else 12.5f
            val jumpPadH = if (isPortrait) dp(6) else dp(11)
            val jumpPadV = if (isPortrait) dp(5) else dp(6)
            val jumpMarginH = if (isPortrait) dp(2) else dp(4)
            for (q in quickJumpBtns) {
                q.view.text = if (isPortrait) q.compactLabel else q.fullLabel
                q.view.setTextSize(TypedValue.COMPLEX_UNIT_SP, jumpTextSp)
                q.view.setPadding(jumpPadH, jumpPadV, jumpPadH, jumpPadV)
                (q.view.layoutParams as? LinearLayout.LayoutParams)?.apply {
                    leftMargin = jumpMarginH
                    rightMargin = jumpMarginH
                }
            }
            val skipW = if (isPortrait) dp(34) else dp(40)
            val skipH = if (isPortrait) dp(29) else dp(31)
            val skipMargin = if (isPortrait) dp(3) else dp(6)
            if (::btnPrevVideo.isInitialized) {
                (btnPrevVideo.layoutParams as? LinearLayout.LayoutParams)?.apply {
                    width = skipW
                    height = skipH
                    rightMargin = skipMargin
                }
            }
            if (::btnNextVideo.isInitialized) {
                (btnNextVideo.layoutParams as? LinearLayout.LayoutParams)?.apply {
                    width = skipW
                    height = skipH
                    leftMargin = skipMargin
                }
            }
            btnPrevVideo.parent?.requestLayout()
        }
        if (::playlistPanel.isInitialized) {
            val resStatusBarHeight = resources.getIdentifier("status_bar_height", "dimen", "android")
                .takeIf { it > 0 }?.let { resources.getDimensionPixelSize(it) } ?: dp(32)
            val safeTop = maxOf(resStatusBarHeight + dp(4), dp(28))
            updatePlaylistPanelBounds(isPortrait, safeTop, dp(14), dp(14))
        }
    }

    private fun togglePlayPause() {
        val p = player ?: return
        btnErrorRetry.visibility = View.GONE
        if (p.isPlaying) {
            p.pause()
        } else {
            if (p.playbackState == Player.STATE_ENDED) {
                p.seekTo(0L)
            } else if (p.playbackState == Player.STATE_IDLE) {
                p.prepare()
            }
            p.play()
        }
        updatePlayPauseLabel()
        scheduleAutoHide()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchGestures(target: View) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        var startX = 0f
        var startY = 0f
        var gestureMode = 0
        var seekStartPos = 0L
        var seekTargetPos = 0L
        var lastLivePreviewAt = 0L
        var lastLivePreviewPos = -1L
        var startBrightness = 0.5f
        var startVol = 0

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (playlistScrim.visibility == View.VISIBLE) {
                    closePlaylistDrawer()
                    return true
                }
                if (speedScrim.visibility == View.VISIBLE) {
                    speedScrim.visibility = View.GONE
                    scheduleAutoHide()
                    return true
                }
                val nowVis = controlsRoot.visibility == View.VISIBLE
                setControlsVisible(!nowVis)
                if (nowVis) hideSystemBars()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isLocked) return true
                val w = target.width.coerceAtLeast(1)
                when {
                    e.x < w * 0.33f -> seekRelative(-15_000L)
                    e.x > w * 0.67f -> seekRelative(15_000L)
                    else -> {
                        togglePlayPause()
                    }
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (isLocked) return
                val p = player ?: return
                if (p.isPlaying) {
                    isLongPressSpeed = true
                    mainHandler.removeCallbacks(autoHideRunnable)
                    val lpSpd = DownloadRepository.getLongPressSpeed().toFloat()
                    applyEffectiveSpeed(lpSpd)
                    // Never pop up centerHud! Only update top-bar btnSpeed if controls are currently visible.
                    syncSpeedBtnUi()
                }
            }
        })

        target.setOnTouchListener { v, ev ->
            detector.onTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = ev.x
                    startY = ev.y
                    gestureMode = 0
                    seekStartPos = player?.currentPosition ?: 0L
                    seekTargetPos = seekStartPos
                    lastLivePreviewAt = 0L
                    lastLivePreviewPos = seekStartPos
                    val lp = window.attributes
                    startBrightness = if (lp.screenBrightness >= 0f) lp.screenBrightness else 0.55f
                    startVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isLocked && !isLongPressSpeed &&
                        speedScrim.visibility != View.VISIBLE &&
                        playlistScrim.visibility != View.VISIBLE
                    ) {
                        val dx = ev.x - startX
                        val dy = ev.y - startY
                        val threshold = dp(14)
                        if (gestureMode == 0 && (abs(dx) > threshold || abs(dy) > threshold)) {
                            gestureMode = if (abs(dx) >= abs(dy)) {
                                isUserSeeking = true
                                player?.setSeekParameters(PlayerPlaybackPolicy.SCRUB_SEEK_PARAMETERS)
                                1
                            } else if (startX < v.width / 2f) {
                                2
                            } else {
                                3
                            }
                        }
                        when (gestureMode) {
                            1 -> {
                                val p = player
                                val dur = p?.duration?.takeIf { it > 0 } ?: 0L
                                if (p != null && dur > 0L) {
                                    // Duration-adaptive nonlinear curve:
                                    // Short videos (<5m): smooth 60% span; Medium (5..30m): 40% span; Long movies (>30m): powerful 25% (15~45m) span!
                                    val norm = (abs(dx) / (v.width.coerceAtLeast(1) * 0.82f)).coerceIn(0f, 1.30f).toDouble()
                                    val curved = norm * 0.22 + norm.pow(1.80) * 0.78
                                    val fullSwipeSpanMs = when {
                                        dur <= 300_000L -> maxOf(30_000L, (dur * 0.65).toLong())
                                        dur <= 1_800_000L -> (dur * 0.42).toLong()
                                        else -> (dur * 0.25).toLong().coerceIn(600_000L, 2_700_000L)
                                    }
                                    val rawDeltaMs = (sign(dx) * (curved * fullSwipeSpanMs).toFloat()).toLong()
                                    seekTargetPos = (seekStartPos + rawDeltaMs).coerceIn(0L, dur)
                                    val actualDeltaMs = seekTargetPos - seekStartPos

                                    val signChar = if (actualDeltaMs >= 0) "+" else "-"
                                    val absSec = abs(actualDeltaMs) / 1000L
                                    val deltaText = if (absSec >= 60L) {
                                        String.format(Locale.US, "%s%dm%02ds", signChar, absSec / 60L, absSec % 60L)
                                    } else {
                                        "${signChar}${absSec}s"
                                    }
                                    centerHud.text = "${StoragePaths.formatPositionSec(seekTargetPos / 1000L)}  ($deltaText)"
                                    centerHud.visibility = View.VISIBLE
                                    tvTimeCurrent.text = StoragePaths.formatPositionSec(seekTargetPos / 1000L)
                                    seekBar.progress = ((seekTargetPos * 1000L) / dur).toInt().coerceIn(0, 1000)

                                    val now = SystemClock.uptimeMillis()
                                    if (now - lastLivePreviewAt >= 65L && abs(seekTargetPos - lastLivePreviewPos) >= 1_200L) {
                                        lastLivePreviewAt = now
                                        lastLivePreviewPos = seekTargetPos
                                        p.seekTo(seekTargetPos)
                                    }
                                }
                            }
                            2 -> {
                                val delta = -dy / (v.height.coerceAtLeast(1) * 0.80f)
                                val nextB = (startBrightness + delta).coerceIn(0.05f, 1.0f)
                                window.attributes = window.attributes.apply { screenBrightness = nextB }
                                centerHud.text = tr("☀ 亮度 ${(nextB * 100).toInt()}%", "☀ Brightness ${(nextB * 100).toInt()}%")
                                centerHud.visibility = View.VISIBLE
                            }
                            3 -> {
                                val delta = -dy / (v.height.coerceAtLeast(1) * 0.80f)
                                val nextV = (startVol + (delta * maxVol).toInt()).coerceIn(0, maxVol)
                                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextV, 0)
                                centerHud.text = tr("🔊 音量 ${(nextV * 100) / maxVol}%", "🔊 Volume ${(nextV * 100) / maxVol}%")
                                centerHud.visibility = View.VISIBLE
                            }
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isLongPressSpeed) {
                        isLongPressSpeed = false
                        applyEffectiveSpeed(normalSpeed)
                        syncSpeedBtnUi()
                        if (controlsRoot.visibility == View.VISIBLE) {
                            scheduleAutoHide()
                        }
                    } else if (gestureMode == 1) {
                        if (PlayerPlaybackPolicy.shouldDispatchFinalReleaseSeek(seekTargetPos, lastLivePreviewPos)) {
                            player?.setSeekParameters(PlayerPlaybackPolicy.SCRUB_SEEK_PARAMETERS)
                            player?.seekTo(seekTargetPos)
                        }
                        isUserSeeking = false
                        mainHandler.postDelayed({ centerHud.visibility = View.GONE }, 350L)
                    } else if (gestureMode != 0) {
                        mainHandler.postDelayed({ centerHud.visibility = View.GONE }, 350L)
                    }
                    gestureMode = 0
                }
            }
            true
        }
    }

    private fun initExoPlayer(
        uriStr: String,
        isHls: Boolean,
        headers: Map<String, String>,
        overrideStartPosMs: Long? = null,
        playImmediately: Boolean = true,
        announceCodecOnReady: Boolean = false
    ) {
        val loadControl = PlayerPlaybackPolicy.buildLoadControl(isLocalFile)

        // Tailored for Snapdragon 750G (SM7225 / lito) Venus VPU:
        // Prefer non-secure OMX.qcom.video.decoder.* / c2.qti.* hardware decoders (100Mbps, 16 instances, 979200 mb/s),
        // skipping .secure TZ decoders (capped at 40Mbps/60fps) and SW codecs unless SW mode or AV1 fallback is needed.
        val customSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val defaultList = MediaCodecSelector.DEFAULT.getDecoderInfos(
                mimeType,
                requiresSecureDecoder,
                requiresTunnelingDecoder
            )
            val candidates = if (requiresSecureDecoder) {
                defaultList
            } else {
                defaultList.filterNot { it.name.endsWith(".secure", ignoreCase = true) }
                    .ifEmpty { defaultList }
            }

            if (!mimeType.startsWith("video/", ignoreCase = true)) {
                // Keep Android's native audio codec ranking (AOSP c2.android.aac.decoder rank=8 ahead of
                // vendor c2.qti.aac.hw.decoder rank=256, whose 4-buffer output pool stalls on multi-frame samples).
                return@MediaCodecSelector candidates
            }

            if (!useSoftwareDecoder || requiresSecureDecoder) {
                val qcomHw = candidates.filter { info ->
                    !info.softwareOnly &&
                        !info.name.endsWith("sw", ignoreCase = true) &&
                        (info.name.startsWith("OMX.qcom.", ignoreCase = true) ||
                            info.name.startsWith("c2.qti.", ignoreCase = true))
                }
                val otherHw = candidates.filter { info ->
                    info !in qcomHw && info.hardwareAccelerated && !info.softwareOnly
                }
                val swFallback = candidates.filter { info ->
                    info !in qcomHw && info !in otherHw
                }
                qcomHw + otherHw + swFallback
            } else {
                val sw = candidates.filter { info ->
                    info.softwareOnly || !info.hardwareAccelerated ||
                        info.name.startsWith("c2.android.", ignoreCase = true) ||
                        info.name.startsWith("OMX.google.", ignoreCase = true) ||
                        info.name.endsWith("sw", ignoreCase = true)
                }
                val hw = candidates.filter { it !in sw }
                sw + hw
            }
        }

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: ArrayList<Renderer>
            ) {
                val fastVideoRenderer = object : MediaCodecVideoRenderer(
                    context,
                    codecAdapterFactory,
                    mediaCodecSelector,
                    allowedVideoJoiningTimeMs,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    50
                ) {
                    override fun getMediaFormat(
                        format: Format,
                        codecMimeType: String,
                        codecMaxValues: CodecMaxValues,
                        codecOperatingRate: Float,
                        deviceNeedsNoPostProcessWorkaround: Boolean,
                        tunnelingAudioSessionId: Int
                    ): MediaFormat {
                        // Match Snapdragon 750G Venus VPU exact silicon limits (979,200 macroblocks/s):
                        // <=720p: up to 240fps; 1080p: up to 120fps; >1080p (4K): up to 60fps
                        val maxPixels = maxOf(format.width.coerceAtLeast(0) * format.height.coerceAtLeast(0),
                            codecMaxValues.width * codecMaxValues.height)
                        val maxSafeOperatingRate = when {
                            useSoftwareDecoder -> 60f
                            maxPixels in 1..(1280 * 736) -> 240f
                            maxPixels <= (1920 * 1088) -> 120f
                            else -> 60f
                        }
                        val safeRate = if (codecOperatingRate > 0f) {
                            codecOperatingRate.coerceAtMost(maxSafeOperatingRate)
                        } else {
                            codecOperatingRate
                        }
                        val mf = super.getMediaFormat(
                            format,
                            codecMimeType,
                            codecMaxValues,
                            safeRate,
                            deviceNeedsNoPostProcessWorkaround,
                            tunnelingAudioSessionId
                        )
                        // Real-time priority (0) for Venus VPU / MediaCodec scheduling
                        mf.setInteger(MediaFormat.KEY_PRIORITY, 0)
                        if (safeRate > 0f) {
                            mf.setFloat(MediaFormat.KEY_OPERATING_RATE, safeRate)
                        }
                        return mf
                    }

                    override fun shouldDropOutputBuffer(
                        earlyUs: Long,
                        elapsedRealtimeUs: Long,
                        isLastBuffer: Boolean
                    ): Boolean {
                        // Snapdragon 750G 1080p sustained decode is ~75-95fps; start trimming late frames smoothly from 3x+
                        if (activeSpeed >= 3.0f && earlyUs < -12_000L && !isLastBuffer) {
                            return true
                        }
                        return super.shouldDropOutputBuffer(earlyUs, elapsedRealtimeUs, isLastBuffer)
                    }

                    override fun shouldDropBuffersToKeyframe(
                        earlyUs: Long,
                        elapsedRealtimeUs: Long,
                        isLastBuffer: Boolean
                    ): Boolean {
                        if (activeSpeed >= 3.0f && earlyUs < -42_000L && !isLastBuffer) {
                            return true
                        }
                        return super.shouldDropBuffersToKeyframe(earlyUs, elapsedRealtimeUs, isLastBuffer)
                    }
                }
                out.add(fastVideoRenderer)
            }
        }
            // Offload OMX.qcom HIDL buffer queueing onto dedicated async HandlerThreads for zero UI/seek jank!
            .forceEnableMediaCodecAsynchronousQueueing()
            .setMediaCodecSelector(customSelector)
            .setEnableDecoderFallback(true)

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .build()
        exo.volume = 1.0f
        player = exo
        playerView.player = exo
        if (!announceCodecOnReady) {
            subtitleController.resetForNewMediaItem()
        }
        subtitleController.bindPlayer(exo)

        val uri = if (uriStr.startsWith("/")) Uri.fromFile(File(uriStr)) else Uri.parse(uriStr)
        val mediaItem = MediaItem.fromUri(uri)
        val localFileObj = if (isLocalFile) {
            if (currentLocalPath.startsWith("/")) File(currentLocalPath) else LocalVideoScanner.resolveRealFileFromUri(this, uriStr)
        } else null
        val onlineDsFactory = if (!isLocalFile) StreamingMediaSupport.buildDataSourceFactory(headers) else null

        val progressiveExtractors = StreamingMediaSupport.buildProgressiveExtractorsFactory()
        val baseMediaSource = if (isLocalFile) {
            ProgressiveMediaSource.Factory(DefaultDataSource.Factory(this), progressiveExtractors)
                .createMediaSource(mediaItem)
        } else if (isHls) {
            val hlsFactory = HlsMediaSource.Factory(onlineDsFactory!!)
                .setExtractorFactory(StreamingMediaSupport.buildHlsExtractorFactory())
                .setAllowChunklessPreparation(true)
            val videoSource = hlsFactory.createMediaSource(mediaItem)
            val separateAudio = currentAudioUriStr
            if (!separateAudio.isNullOrBlank()) {
                val audioSource = hlsFactory.createMediaSource(MediaItem.fromUri(Uri.parse(separateAudio)))
                MergingMediaSource(true, videoSource, audioSource)
            } else {
                videoSource
            }
        } else {
            ProgressiveMediaSource.Factory(onlineDsFactory!!, progressiveExtractors)
                .createMediaSource(mediaItem)
        }
        val mediaSource = subtitleController.attachSubtitlesToMediaSource(
            baseMediaSource = baseMediaSource,
            isLocalFile = isLocalFile,
            localFile = localFileObj,
            onlineDataSourceFactory = onlineDsFactory,
            isHlsBase = isHls
        )

        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                activeDecoderName = decoderName
                val isActualSw = decoderName.startsWith("c2.android.", ignoreCase = true) ||
                    decoderName.startsWith("OMX.google.", ignoreCase = true) ||
                    decoderName.endsWith("sw", ignoreCase = true)
                syncDecoderBtnUi(actualSwOverride = isActualSw)
                if (announceCodecOnReady) {
                    val shortCodec = decoderName
                        .removePrefix("OMX.qcom.video.decoder.")
                        .removePrefix("c2.android.")
                        .removeSuffix(".decoder")
                    flashHud(
                        if (isActualSw) tr("🖥 CPU 软解 ($shortCodec)", "🖥 Software ($shortCodec)")
                        else tr("⚡ 硬件解码 ($shortCodec)", "⚡ Hardware ($shortCodec)")
                    )
                }
            }
        })

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_BUFFERING) {
                    mainHandler.removeCallbacks(showBufferingSpinnerRunnable)
                    if (isLocalFile) {
                        mainHandler.postDelayed(
                            showBufferingSpinnerRunnable,
                            PlayerPlaybackPolicy.LOCAL_BUFFERING_SPINNER_DELAY_MS
                        )
                    } else {
                        loadingSpinner.visibility = View.VISIBLE
                    }
                } else {
                    mainHandler.removeCallbacks(showBufferingSpinnerRunnable)
                    loadingSpinner.visibility = View.GONE
                }
                if (playbackState == Player.STATE_READY) {
                    btnErrorRetry.visibility = View.GONE
                } else if (playbackState == Player.STATE_ENDED) {
                    if (isLocalFile) {
                        DownloadRepository.saveResumePosition(resumeKey, 0L)
                    }
                    when (playLoopMode) {
                        PlayLoopMode.SINGLE_LOOP -> {
                            exo.seekTo(0L)
                            val targetSpd = if (isLongPressSpeed) {
                                DownloadRepository.getLongPressSpeed().toFloat()
                            } else {
                                normalSpeed
                            }
                            applyEffectiveSpeed(targetSpd)
                            exo.playWhenReady = true
                            exo.play()
                            val spdNote = if (normalSpeed > 1.01f) " · ${normalSpeed.toInt()}x" else ""
                            flashHud(tr("单循环重播$spdNote", "Replaying$spdNote"))
                            return
                        }
                        PlayLoopMode.LIST_LOOP, PlayLoopMode.SHUFFLE_LOOP -> {
                            if (isLocalFile && playlistItems.size > 1) {
                                playNextInPlaylist(manual = false)
                                return
                            } else if (isLocalFile && playlistItems.size == 1) {
                                exo.seekTo(0L)
                                val targetSpd = if (isLongPressSpeed) {
                                    DownloadRepository.getLongPressSpeed().toFloat()
                                } else {
                                    normalSpeed
                                }
                                applyEffectiveSpeed(targetSpd)
                                exo.playWhenReady = true
                                exo.play()
                                return
                            }
                        }
                    }
                }
                updatePlayPauseLabel()
                updateProgressUi()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePlayPauseLabel()
                if (isPlaying) scheduleAutoHide()
            }

            override fun onTracksChanged(tracks: Tracks) {
                subtitleController.onTracksChanged(exo, tracks)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width <= 0 || videoSize.height <= 0) return
                val par = if (videoSize.pixelWidthHeightRatio > 0f) videoSize.pixelWidthHeightRatio else 1f
                val rot = ((videoSize.unappliedRotationDegrees % 360) + 360) % 360
                val swapAxes = (rot == 90 || rot == 270)
                val dispW = if (swapAxes) videoSize.height.toFloat() else videoSize.width * par
                val dispH = if (swapAxes) videoSize.width * par else videoSize.height.toFloat()
                val isLandscape = dispW > dispH
                if (isLocalFile && currentLocalPath.startsWith("/") && currentLocalSizeBytes > 0L) {
                    DownloadRepository.putCachedVideoOrientation(currentLocalPath, currentLocalSizeBytes, isLandscape)
                }
                applyTargetVideoOrientation(isLandscape)
            }

            override fun onPlayerError(error: PlaybackException) {
                loadingSpinner.visibility = View.GONE
                if (!isLocalFile && !autoRetriedOnce) {
                    autoRetriedOnce = true
                    mainHandler.postDelayed({
                        if (!isFinishing &&
                            !isDestroyed &&
                            player === exo &&
                            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                        ) {
                            exo.prepare()
                            exo.play()
                        }
                    }, 600L)
                    return
                }
                btnErrorRetry.visibility = View.VISIBLE
                setControlsVisible(true)
                Toast.makeText(
                    this@PlayerActivity,
                    tr("播放受阻 (${error.errorCodeName})，可点屏幕中间重试", "Playback error (${error.errorCodeName}) · Tap center to retry"),
                    Toast.LENGTH_SHORT
                ).show()
            }
        })

        exo.setMediaSource(mediaSource)
        if (overrideStartPosMs != null) {
            if (overrideStartPosMs > 0L) {
                exo.setSeekParameters(PlayerPlaybackPolicy.SCRUB_SEEK_PARAMETERS)
                exo.seekTo(overrideStartPosMs)
            }
        } else if (isLocalFile) {
            val resumeMs = DownloadRepository.getResumePosition(resumeKey)
            if (resumeMs > 5_000L) {
                exo.setSeekParameters(PlayerPlaybackPolicy.SCRUB_SEEK_PARAMETERS)
                exo.seekTo(resumeMs)
                flashHud(tr("已恢复上次进度 ${StoragePaths.formatDurationSec(resumeMs / 1000L)}", "Resumed at ${StoragePaths.formatDurationSec(resumeMs / 1000L)}"))
            }
        }
        exo.prepare()
        applyEffectiveSpeed(normalSpeed)
        exo.playWhenReady = playImmediately
        if (playImmediately) {
            exo.play()
        }

        mainHandler.removeCallbacks(progressTicker)
        mainHandler.post(progressTicker)
        scheduleAutoHide()
    }

    private fun syncSpeedBtnUi() {
        if (!::btnSpeed.isInitialized) return
        if (isLongPressSpeed) {
            val lpSpd = DownloadRepository.getLongPressSpeed()
            btnSpeed.text = tr("倍速 ${lpSpd}x", "Speed ${lpSpd}x")
            btnSpeed.setTextColor(Color.parseColor("#22E58A"))
            btnSpeed.background = roundedStrokeBg("#D810221A", "#22E58A", 16f, dp(1))
        } else {
            btnSpeed.text = tr("倍速 ${normalSpeed.toInt()}x", "Speed ${normalSpeed.toInt()}x")
            btnSpeed.setTextColor(Color.WHITE)
            btnSpeed.background = roundedStrokeBg("#B8101815", "#22E58A", 16f, dp(1))
        }
    }

    private fun syncDecoderBtnUi(actualSwOverride: Boolean? = null) {
        if (!::btnDecoder.isInitialized) return
        val isSw = actualSwOverride ?: useSoftwareDecoder
        if (isSw) {
            btnDecoder.text = tr("软解", "SW")
            btnDecoder.setTextColor(Color.parseColor("#FFB547"))
            btnDecoder.background = roundedStrokeBg("#C0241A0E", "#FFB547", 16f, dp(1))
        } else {
            btnDecoder.text = tr("硬解", "HW")
            btnDecoder.setTextColor(Color.parseColor("#22E58A"))
            btnDecoder.background = roundedStrokeBg("#B8101815", "#18B368", 16f, dp(1))
        }
    }

    private fun toggleDecoderMode() {
        val old = player
        val posMs = (old?.currentPosition ?: 0L).coerceAtLeast(0L)
        val wasPlaying = old?.isPlaying ?: (old?.playWhenReady ?: true)

        useSoftwareDecoder = !useSoftwareDecoder
        syncDecoderBtnUi()

        loadingSpinner.visibility = View.VISIBLE
        btnErrorRetry.visibility = View.GONE
        playerView.player = null
        old?.release()
        player = null

        initExoPlayer(
            uriStr = currentUriStr,
            isHls = currentIsHls,
            headers = currentHeaders,
            overrideStartPosMs = posMs,
            playImmediately = wasPlaying,
            announceCodecOnReady = true
        )
        scheduleAutoHide()
    }

    private fun applyEffectiveSpeed(speed: Float) {
        activeSpeed = speed
        val p = player ?: return
        p.volume = 1.0f
        p.setPlaybackSpeed(speed)
    }

    private fun toggleSpeedMenu() {
        if (speedScrim.visibility == View.VISIBLE) {
            speedScrim.visibility = View.GONE
            scheduleAutoHide()
            return
        }
        mainHandler.removeCallbacks(autoHideRunnable)
        speedMenuCol.removeAllViews()
        for (spd in speedPresets) {
            val isCur = normalSpeed.toInt() == spd
            val item = TextView(this).apply {
                text = if (isCur) tr("✓  ${spd}x 倍速", "✓  ${spd}x Speed") else tr("    ${spd}x 倍速", "    ${spd}x Speed")
                setTextColor(if (isCur) Color.parseColor("#22E58A") else Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = if (isCur) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(dp(16), dp(9), dp(16), dp(9))
                isClickable = true
                if (isCur) {
                    background = roundedBg("#2618B368", 8f)
                }
                setOnClickListener {
                    normalSpeed = spd.toFloat()
                    applyEffectiveSpeed(normalSpeed)
                    syncSpeedBtnUi()
                    speedScrim.visibility = View.GONE
                    flashHud(tr("⚡ ${spd}x 倍速播放", "⚡ ${spd}x Speed"))
                    scheduleAutoHide()
                }
            }
            speedMenuCol.addView(item, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        speedScrim.visibility = View.VISIBLE
    }

    private fun seekRelative(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = (p.currentPosition + deltaMs).coerceIn(0L, dur)
        p.setSeekParameters(PlayerPlaybackPolicy.seekParametersForRelativeStep(deltaMs))
        p.seekTo(target)
        val absSec = abs(deltaMs) / 1000L
        val signChar = if (deltaMs > 0) "+" else "-"
        val label = if (absSec >= 60L) "${signChar}${absSec / 60}m" else "${signChar}${absSec}s"
        flashHud("$label → ${StoragePaths.formatPositionSec(target / 1000L)}")
        updateProgressUi()
        scheduleAutoHide()
    }

    private fun toggleResizeMode() {
        currentResizeMode = when (currentResizeMode) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        playerView.resizeMode = currentResizeMode
        val name = when (currentResizeMode) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> tr("居中裁剪铺满", "Zoom to Crop")
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> tr("拉伸全屏", "Stretch to Fill")
            else -> tr("原始比例适应", "Fit to Screen")
        }
        flashHud(name)
    }

    private fun toggleOrientation() {
        userOverrodeOrientation = true
        requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun applyTargetVideoOrientation(isLandscape: Boolean) {
        if (userOverrodeOrientation) return
        val target = if (isLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (requestedOrientation != target) {
            requestedOrientation = target
        }
    }

    /**
     * Ultra-fast (<2ms) local header orientation pre-probe so both vertical (9:16) and
     * horizontal (16:9) local videos enter their exact target orientation on launch frame 1
     * without any intermediate rotation flash. Skips removable USB OTG paths to avoid I/O stalls.
     */
    private fun probeLocalVideoIsLandscape(file: File): Boolean? {
        if (!file.exists() || !file.isFile) return null
        val path = file.absolutePath
        val sizeBytes = file.length()
        if (sizeBytes <= 0L) return null
        DownloadRepository.getCachedVideoOrientation(path, sizeBytes)?.let { return it }

        if (!path.startsWith("/storage/emulated/") && !path.startsWith("/data/")) {
            return null
        }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)
            val trackCount = extractor.trackCount
            for (i in 0 until trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                if (w <= 0 || h <= 0) continue
                val rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                    ((fmt.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
                } else 0
                val par = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    fmt.containsKey(MediaFormat.KEY_PIXEL_ASPECT_RATIO_WIDTH) &&
                    fmt.containsKey(MediaFormat.KEY_PIXEL_ASPECT_RATIO_HEIGHT)
                ) {
                    val pw = fmt.getInteger(MediaFormat.KEY_PIXEL_ASPECT_RATIO_WIDTH)
                    val ph = fmt.getInteger(MediaFormat.KEY_PIXEL_ASPECT_RATIO_HEIGHT)
                    if (pw > 0 && ph > 0) pw.toFloat() / ph.toFloat() else 1f
                } else 1f
                val swap = (rot == 90 || rot == 270)
                val dispW = if (swap) h.toFloat() else w * par
                val dispH = if (swap) w * par else h.toFloat()
                val isLand = dispW > dispH
                DownloadRepository.putCachedVideoOrientation(path, sizeBytes, isLand)
                return isLand
            }
        } catch (_: Exception) {
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
        return null
    }

    private fun updatePlayPauseLabel() {
        if (!::btnPlayPause.isInitialized) return
        val playing = player?.isPlaying == true
        if (lastPlayIconIsPlaying != playing) {
            lastPlayIconIsPlaying = playing
            btnPlayPause.setImageDrawable(
                createTransportVectorDrawable(if (playing) TransportIconKind.PAUSE else TransportIconKind.PLAY)
            )
            btnPlayPause.contentDescription = if (playing) tr("暂停", "Pause") else tr("播放", "Play")
        }
    }

    private fun updateProgressUi() {
        val p = player ?: return
        val dur = p.duration
        val pos = p.currentPosition.coerceAtLeast(0L)
        if (!isUserSeeking) {
            tvTimeCurrent.text = StoragePaths.formatPositionSec(pos / 1000L)
            if (dur > 0L) {
                tvTimeTotal.text = StoragePaths.formatDurationSec(dur / 1000L)
                seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                seekBar.secondaryProgress = PlayerPlaybackPolicy.computeSecondaryProgressPermille(
                    isLocalFile = isLocalFile,
                    bufferedPositionMs = p.bufferedPosition,
                    durationMs = dur
                )
            }
        }
    }

    private fun setControlsVisible(visible: Boolean) {
        if (!visible) speedScrim.visibility = View.GONE
        controlsRoot.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            if (!isLocked && ::statusCluster.isInitialized) {
                statusCluster.refreshNow()
            }
            topBar.visibility = if (isLocked) View.GONE else View.VISIBLE
            bottomBar.visibility = if (isLocked) View.GONE else View.VISIBLE
            btnPlaylist.visibility = if (isLocked || !isLocalFile) View.GONE else View.VISIBLE
            scheduleAutoHide()
        } else {
            mainHandler.removeCallbacks(autoHideRunnable)
        }
    }

    private fun buildPlaylistDrawerUi() {
        playlistScrim = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(0x38000000)
            isClickable = true
            setOnClickListener { closePlaylistDrawer(showControlsAfter = false) }
        }

        playlistPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            elevation = dp(16).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EC12161B"))
                setStroke(dp(1), Color.parseColor("#2AFFFFFF"))
            }
            setPadding(dp(12), dp(24), dp(12), dp(14))
        }

        // Row 1: Title + Auto-Play Chip + Close
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvPlaylistHeaderTitle = TextView(this).apply {
            text = tr("播放列表", "Playlist")
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        ivLoopModeIcon = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        tvLoopModeLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }
        btnLoopModeToggle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(5), dp(10), dp(5))
            isClickable = true
            isFocusable = true
            addView(ivLoopModeIcon, LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                rightMargin = dp(5)
            })
            addView(tvLoopModeLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            setOnClickListener {
                // Cycle cleanly: 列表循环 -> 随机循环 -> 单循环 -> 列表循环
                playLoopMode = when (playLoopMode) {
                    PlayLoopMode.LIST_LOOP -> PlayLoopMode.SHUFFLE_LOOP
                    PlayLoopMode.SHUFFLE_LOOP -> PlayLoopMode.SINGLE_LOOP
                    PlayLoopMode.SINGLE_LOOP -> PlayLoopMode.LIST_LOOP
                }
                DownloadRepository.setPlayerLoopMode(playLoopMode.ordinal)
                syncLoopModeChipUi()
                flashHud(tr("切换模式：${playLoopMode.label}（${playLoopMode.hudDesc}）", "${playLoopMode.label} (${playLoopMode.hudDesc})"))
            }
        }
        syncLoopModeChipUi()

        val btnCloseDrawer = TextView(this).apply {
            text = "✕"
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(6), dp(4))
            setOnClickListener { closePlaylistDrawer(showControlsAfter = false) }
        }

        headerRow.addView(tvPlaylistHeaderTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        headerRow.addView(btnLoopModeToggle)
        headerRow.addView(btnCloseDrawer)
        playlistPanel.addView(headerRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Row 2: Compact Sort Tabs (最新 | 大小 | 名称)
        val sortRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        sortTabViews.clear()
        val sortLabels = listOf(tr("按最新", "Newest"), tr("按大小", "Size"), tr("按名称", "Name"))
        sortLabels.forEachIndexed { idx, label ->
            val tab = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener {
                    if (playlistSortMode.ordinal == idx) {
                        playlistSortAscending = !playlistSortAscending
                    } else {
                        playlistSortMode = PlaylistSortMode.entries[idx]
                        playlistSortAscending = (playlistSortMode == PlaylistSortMode.NAME)
                    }
                    DownloadRepository.setPlayerPlaylistSort(idx, playlistSortAscending)
                    syncSortTabsUi()
                    resortPlaylistAsync(scrollToCurrent = true)
                }
            }
            sortTabViews.add(tab)
            sortRow.addView(tab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx > 0) leftMargin = dp(6)
            })
        }
        syncSortTabsUi()
        playlistPanel.addView(sortRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        playlistRv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PlayerActivity)
            adapter = playlistAdapter
            setHasFixedSize(true)
            itemAnimator = null
            setItemViewCacheSize(12)
            clipToPadding = true
            setPadding(0, dp(2), 0, dp(8))
        }
        playlistPanel.addView(playlistRv, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        playlistScrim.addView(
            playlistPanel,
            FrameLayout.LayoutParams(dp(320), MATCH_PARENT, Gravity.END)
        )
    }

    private fun updatePlaylistPanelBounds(isPortrait: Boolean, safeTop: Int, safeRight: Int, safeBottom: Int) {
        if (!::playlistPanel.isInitialized) return
        val dm = resources.displayMetrics
        val targetW = if (isPortrait) {
            (dm.widthPixels * 0.78f).toInt().coerceIn(dp(260), dp(360))
        } else {
            (dm.widthPixels * 0.36f).toInt().coerceIn(dp(286), dp(356))
        }
        (playlistPanel.layoutParams as? FrameLayout.LayoutParams)?.width = targetW
        playlistPanel.setPadding(
            dp(12),
            maxOf(safeTop - dp(8), dp(16)),
            maxOf(safeRight, dp(12)),
            maxOf(safeBottom, dp(12))
        )
        playlistPanel.requestLayout()
    }

    private fun syncLoopModeChipUi() {
        if (!::btnLoopModeToggle.isInitialized) return
        val (textHex, fillHex, strokeHex) = when (playLoopMode) {
            PlayLoopMode.LIST_LOOP -> Triple("#22E58A", "#2618B368", "#18B368")
            PlayLoopMode.SHUFFLE_LOOP -> Triple("#5EB8FF", "#262A7DE1", "#3D94FF")
            PlayLoopMode.SINGLE_LOOP -> Triple("#FFB547", "#26E08A1E", "#FFB547")
        }
        val tint = Color.parseColor(textHex)
        ivLoopModeIcon.setImageDrawable(createLoopModeDrawable(playLoopMode, tint))
        tvLoopModeLabel.text = playLoopMode.label
        tvLoopModeLabel.setTextColor(tint)
        btnLoopModeToggle.background = roundedStrokeBg(fillHex, strokeHex, 14f, dp(1))
    }

    private fun createLoopModeDrawable(mode: PlayLoopMode, color: Int): Drawable {
        return object : Drawable() {
            private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(1.65f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                this.color = color
            }
            private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                pathEffect = CornerPathEffect(dpF(0.45f))
                this.color = color
            }
            private val path = Path()
            private val arcRect = RectF()

            override fun getIntrinsicWidth(): Int = dp(16)
            override fun getIntrinsicHeight(): Int = dp(16)

            private fun drawRightHead(canvas: Canvas, tipX: Float, tipY: Float) {
                path.reset()
                path.moveTo(tipX, tipY)
                path.lineTo(tipX - dpF(2.75f), tipY - dpF(2.15f))
                path.lineTo(tipX - dpF(2.75f), tipY + dpF(2.15f))
                path.close()
                canvas.drawPath(path, fill)
            }

            private fun drawLeftHead(canvas: Canvas, tipX: Float, tipY: Float) {
                path.reset()
                path.moveTo(tipX, tipY)
                path.lineTo(tipX + dpF(2.75f), tipY - dpF(2.15f))
                path.lineTo(tipX + dpF(2.75f), tipY + dpF(2.15f))
                path.close()
                canvas.drawPath(path, fill)
            }

            override fun draw(canvas: Canvas) {
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                when (mode) {
                    PlayLoopMode.LIST_LOOP -> {
                        path.reset()
                        path.moveTo(cx - dpF(5.2f), cy - dpF(0.3f))
                        path.quadTo(cx - dpF(5.1f), cy - dpF(2.8f), cx - dpF(2.8f), cy - dpF(2.8f))
                        path.lineTo(cx + dpF(3.2f), cy - dpF(2.8f))
                        canvas.drawPath(path, stroke)
                        drawRightHead(canvas, cx + dpF(5.5f), cy - dpF(2.8f))

                        path.reset()
                        path.moveTo(cx + dpF(5.2f), cy + dpF(0.3f))
                        path.quadTo(cx + dpF(5.1f), cy + dpF(2.8f), cx + dpF(2.8f), cy + dpF(2.8f))
                        path.lineTo(cx - dpF(3.2f), cy + dpF(2.8f))
                        canvas.drawPath(path, stroke)
                        drawLeftHead(canvas, cx - dpF(5.5f), cy + dpF(2.8f))
                    }

                    PlayLoopMode.SINGLE_LOOP -> {
                        val r = dpF(4.45f)
                        arcRect.set(cx - r, cy - r, cx + r, cy + r)
                        canvas.drawArc(arcRect, 42f, 270f, false, stroke)

                        val endRad = Math.toRadians(-48.0)
                        val bx = cx + (r * Math.cos(endRad)).toFloat()
                        val by = cy + (r * Math.sin(endRad)).toFloat()
                        val tx = (-Math.sin(endRad)).toFloat()
                        val ty = Math.cos(endRad).toFloat()
                        val nx = Math.cos(endRad).toFloat()
                        val ny = Math.sin(endRad).toFloat()

                        path.reset()
                        path.moveTo(bx + dpF(2.55f) * tx, by + dpF(2.55f) * ty)
                        path.lineTo(bx - dpF(0.6f) * tx + dpF(2.35f) * nx, by - dpF(0.6f) * ty + dpF(2.35f) * ny)
                        path.lineTo(bx - dpF(0.6f) * tx - dpF(2.35f) * nx, by - dpF(0.6f) * ty - dpF(2.35f) * ny)
                        path.close()
                        canvas.drawPath(path, fill)
                    }

                    PlayLoopMode.SHUFFLE_LOOP -> {
                        path.reset()
                        path.moveTo(cx - dpF(5.4f), cy - dpF(3.0f))
                        path.lineTo(cx - dpF(2.4f), cy - dpF(3.0f))
                        path.lineTo(cx + dpF(1.8f), cy + dpF(3.0f))
                        path.lineTo(cx + dpF(3.4f), cy + dpF(3.0f))
                        canvas.drawPath(path, stroke)
                        drawRightHead(canvas, cx + dpF(5.6f), cy + dpF(3.0f))

                        path.reset()
                        path.moveTo(cx - dpF(5.4f), cy + dpF(3.0f))
                        path.lineTo(cx - dpF(2.4f), cy + dpF(3.0f))
                        path.lineTo(cx - dpF(1.05f), cy + dpF(1.1f))
                        canvas.drawPath(path, stroke)

                        path.reset()
                        path.moveTo(cx + dpF(0.75f), cy - dpF(1.5f))
                        path.lineTo(cx + dpF(1.8f), cy - dpF(3.0f))
                        path.lineTo(cx + dpF(3.4f), cy - dpF(3.0f))
                        canvas.drawPath(path, stroke)
                        drawRightHead(canvas, cx + dpF(5.6f), cy - dpF(3.0f))
                    }
                }
            }

            override fun setAlpha(alpha: Int) {
                stroke.alpha = alpha
                fill.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                stroke.colorFilter = colorFilter
                fill.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun syncSortTabsUi() {
        sortTabViews.forEachIndexed { idx, tv ->
            val sel = idx == playlistSortMode.ordinal
            val baseLabel = when (idx) {
                0 -> if (sel) tr("日期 ${if (playlistSortAscending) "↑" else "↓"}", "Date ${if (playlistSortAscending) "↑" else "↓"}") else tr("日期", "Date")
                1 -> if (sel) tr("大小 ${if (playlistSortAscending) "↑" else "↓"}", "Size ${if (playlistSortAscending) "↑" else "↓"}") else tr("大小", "Size")
                else -> if (sel) tr("名称 ${if (playlistSortAscending) "↑" else "↓"}", "Name ${if (playlistSortAscending) "↑" else "↓"}") else tr("名称", "Name")
            }
            tv.text = baseLabel
            tv.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tv.setTextColor(if (sel) Color.WHITE else 0x99FFFFFF.toInt())
            tv.background = if (sel) {
                roundedStrokeBg("#3318B368", "#18B368", 10f, dp(1))
            } else {
                roundedBg("#16FFFFFF", 10f)
            }
        }
    }

    private fun openPlaylistDrawer() {
        if (!isLocalFile) return
        if (allLocalVideos.isEmpty()) {
            loadPlaylistAsync(openWhenLoaded = true)
            return
        }
        mainHandler.removeCallbacks(autoHideRunnable)
        speedScrim.visibility = View.GONE
        controlsRoot.visibility = View.GONE

        val curIdx = currentPlaylistIndex()
        syncPlaylistCountAndHeaderUi(curIdx)
        if (curIdx >= 0) {
            playlistAdapter.notifyItemChanged(curIdx, PAYLOAD_STATE_ONLY)
            (playlistRv.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(curIdx, dp(64))
        }

        playlistScrim.visibility = View.VISIBLE
        val w = (playlistPanel.layoutParams?.width ?: dp(320)).toFloat()
        playlistPanel.animate().cancel()
        playlistPanel.translationX = w
        playlistPanel.animate()
            .translationX(0f)
            .withLayer()
            .setDuration(175L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun closePlaylistDrawer(showControlsAfter: Boolean = false) {
        if (!::playlistScrim.isInitialized || playlistScrim.visibility != View.VISIBLE) return
        playlistPanel.animate().cancel()
        playlistScrim.visibility = View.GONE
        if (showControlsAfter) {
            setControlsVisible(true)
        }
    }

    private data class LoadedPlaylistResult(
        val rawVideos: List<LocalVideoItem>,
        val sortedVideos: List<LocalVideoItem>,
        val indexMap: Map<String, Int>,
        val reconciledCurrentPath: String?
    )

    private fun sortVideosList(
        list: List<LocalVideoItem>,
        mode: PlaylistSortMode,
        ascending: Boolean
    ): List<LocalVideoItem> {
        if (list.size <= 1) return list
        return when (mode) {
            PlaylistSortMode.NEWEST -> if (ascending) list.sortedBy { it.lastModified } else list.sortedByDescending { it.lastModified }
            PlaylistSortMode.LARGEST -> if (ascending) list.sortedBy { it.sizeBytes } else list.sortedByDescending { it.sizeBytes }
            PlaylistSortMode.NAME -> list.sortedWith { a, b ->
                val cmp = LocalVideoScanner.compareNaturalNames(a.name, b.name)
                if (ascending) cmp else -cmp
            }
        }
    }

    private fun buildPathIndexMap(list: List<LocalVideoItem>): Map<String, Int> {
        val map = HashMap<String, Int>((list.size * 4 / 3) + 4)
        for (i in list.indices) {
            map[list[i].file.absolutePath] = i
        }
        return map
    }

    private fun loadPlaylistAsync(openWhenLoaded: Boolean = false) {
        if (openWhenLoaded) {
            pendingOpenDrawerWhenLoaded = true
        }
        if (loadPlaylistJob?.isActive == true) return

        val sortSnap = playlistSortMode
        val ascSnap = playlistSortAscending
        val curPathSnap = currentLocalPath

        loadPlaylistJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val scanned = when (playlistScopeMode) {
                    PLAYLIST_MODE_FOLDER -> {
                        val folder = playlistFolderPath.takeIf { it.isNotBlank() }?.let { File(it) }
                        if (folder != null && folder.exists() && folder.isDirectory) {
                            val ensureFile = curPathSnap.takeIf { it.isNotBlank() }?.let { File(it) }
                            VideoLibraryStore.getCachedFolderVideos(this@PlayerActivity, folder, ensureFile)
                                ?: LocalVideoScanner.scanSingleFolder(
                                    folder = folder,
                                    context = this@PlayerActivity,
                                    durationFallback = VideoLibraryStore.sharedDurationCache
                                )
                        } else {
                            LocalVideoScanner.scanDownloadedVideos(VideoLibraryStore.sharedDurationCache)
                        }
                    }
                    PLAYLIST_MODE_ALL -> {
                        val incHidden = DownloadRepository.isScanHiddenDirsEnabled()
                        VideoLibraryStore.getCachedAllVideos(this@PlayerActivity, incHidden)
                            ?: LocalVideoScanner.scanAllDeviceVideos(
                                context = this@PlayerActivity,
                                includeHiddenAndNomedia = incHidden,
                                durationFallback = VideoLibraryStore.sharedDurationCache
                            )
                    }
                    else -> {
                        LocalVideoScanner.scanDownloadedVideos(VideoLibraryStore.sharedDurationCache)
                    }
                }

                // Reconcile /sdcard vs /storage/emulated/0 symlink once on IO if needed, never on UI thread
                var reconciledPath: String? = null
                if (curPathSnap.isNotBlank() && scanned.none { it.file.absolutePath == curPathSnap }) {
                    val curCanon = try { File(curPathSnap).canonicalPath } catch (_: Exception) { curPathSnap }
                    val matched = scanned.firstOrNull { item ->
                        item.file.absolutePath == curCanon ||
                            (try { item.file.canonicalPath } catch (_: Exception) { item.file.absolutePath }) == curCanon
                    }
                    if (matched != null) {
                        reconciledPath = matched.file.absolutePath
                    }
                }

                val sorted = sortVideosList(scanned, sortSnap, ascSnap)
                val idxMap = buildPathIndexMap(sorted)
                val effectivePath = reconciledPath ?: curPathSnap
                val centerIdx = idxMap[effectivePath] ?: 0
                val warmStart = (centerIdx - 5).coerceAtLeast(0)
                val warmEnd = (centerIdx + 8).coerceAtMost(sorted.lastIndex)
                if (sorted.isNotEmpty() && warmStart <= warmEnd) {
                    VideoThumbLoader.warmDiskCachedThumbs(thumbDir, sorted.subList(warmStart, warmEnd + 1))
                }

                LoadedPlaylistResult(
                    rawVideos = scanned,
                    sortedVideos = sorted,
                    indexMap = idxMap,
                    reconciledCurrentPath = reconciledPath
                )
            }

            if (result.reconciledCurrentPath != null && currentLocalPath == curPathSnap) {
                currentLocalPath = result.reconciledCurrentPath
                shuffleHistoryPaths.add(currentLocalPath)
                if (navHistoryPaths.size == 1 && navHistoryPaths[0] == curPathSnap) {
                    navHistoryPaths[0] = currentLocalPath
                }
            }
            allLocalVideos = result.rawVideos
            // If user didn't change sort while IO was running, use pre-sorted result directly
            if (playlistSortMode == sortSnap && playlistSortAscending == ascSnap) {
                playlistItems = result.sortedVideos
                playlistIndexByPath = result.indexMap
            } else {
                val resorted = withContext(Dispatchers.Default) {
                    val s = sortVideosList(result.rawVideos, playlistSortMode, playlistSortAscending)
                    s to buildPathIndexMap(s)
                }
                playlistItems = resorted.first
                playlistIndexByPath = resorted.second
            }

            syncSortTabsUi()
            syncPlaylistCountAndHeaderUi()
            playlistAdapter.notifyDataSetChanged()
            schedulePrewarmPlaylistPool()

            val shouldOpen = pendingOpenDrawerWhenLoaded
            pendingOpenDrawerWhenLoaded = false
            if (shouldOpen) {
                if (allLocalVideos.isEmpty()) {
                    Toast.makeText(this@PlayerActivity, tr("当前列表暂无本地视频", "No local videos in current list"), Toast.LENGTH_SHORT).show()
                } else {
                    openPlaylistDrawer()
                }
            }
        }
    }

    private fun schedulePrewarmPlaylistPool() {
        if (prewarmedDrawerPool || playlistItems.isEmpty()) return
        prewarmedDrawerPool = true
        mainHandler.postDelayed({
            if (isFinishing || isDestroyed || !::playlistRv.isInitialized) return@postDelayed
            val pool = playlistRv.recycledViewPool
            pool.setMaxRecycledViews(0, 12)
            val targetCount = minOf(8, playlistItems.size)
            for (i in 0 until targetCount) {
                if (pool.getRecycledViewCount(0) >= targetCount) break
                val vh = playlistAdapter.createViewHolder(playlistRv, 0)
                pool.putRecycledView(vh)
            }
        }, 320L)
    }

    private fun currentPlaylistIndex(): Int {
        if (currentLocalPath.isBlank() || playlistItems.isEmpty()) return -1
        return playlistIndexByPath[currentLocalPath] ?: playlistIndexByPath[resumeKey] ?: -1
    }

    private fun syncPlaylistCountAndHeaderUi(knownCurIdx: Int? = null) {
        if (!isLocalFile) {
            if (::btnPlaylist.isInitialized) btnPlaylist.visibility = View.GONE
            if (::btnPrevVideo.isInitialized) btnPrevVideo.visibility = View.GONE
            if (::btnNextVideo.isInitialized) btnNextVideo.visibility = View.GONE
            return
        }
        val curIdx = knownCurIdx ?: currentPlaylistIndex()
        val total = playlistItems.size
        if (::btnPlaylist.isInitialized) {
            btnPlaylist.text = if (total > 0) tr("☰ 列表 ($total)", "☰ List ($total)") else tr("☰ 列表", "☰ List")
        }
        val showSkipBtns = total > 1 || (total == 1 && curIdx < 0)
        if (::btnPrevVideo.isInitialized) {
            btnPrevVideo.visibility = if (showSkipBtns) View.VISIBLE else View.GONE
        }
        if (::btnNextVideo.isInitialized) {
            btnNextVideo.visibility = if (showSkipBtns) View.VISIBLE else View.GONE
        }
        if (::tvPlaylistHeaderTitle.isInitialized) {
            tvPlaylistHeaderTitle.text = if (curIdx >= 0) {
                tr("播放列表 (${curIdx + 1}/$total)", "Playlist (${curIdx + 1}/$total)")
            } else {
                tr("播放列表 ($total)", "Playlist ($total)")
            }
        }
    }

    private fun resortPlaylistAsync(scrollToCurrent: Boolean) {
        val rawSnap = allLocalVideos
        if (rawSnap.isEmpty()) return
        val sortSnap = playlistSortMode
        val ascSnap = playlistSortAscending
        sortPlaylistJob?.cancel()
        sortPlaylistJob = lifecycleScope.launch {
            val (sorted, idxMap) = withContext(Dispatchers.Default) {
                val s = sortVideosList(rawSnap, sortSnap, ascSnap)
                s to buildPathIndexMap(s)
            }
            playlistItems = sorted
            playlistIndexByPath = idxMap
            val curIdx = currentPlaylistIndex()
            syncPlaylistCountAndHeaderUi(curIdx)
            playlistAdapter.notifyDataSetChanged()
            if (scrollToCurrent && curIdx >= 0 && ::playlistRv.isInitialized) {
                (playlistRv.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(curIdx, dp(64))
            }
        }
    }

    private fun playPrevInPlaylist() {
        if (playlistItems.isEmpty()) {
            Toast.makeText(this, tr("播放列表暂无本地视频", "Playlist is empty"), Toast.LENGTH_SHORT).show()
            return
        }
        // In Shuffle mode, step back through actual watched history first if available!
        if (playLoopMode == PlayLoopMode.SHUFFLE_LOOP && navHistoryCursor > 0) {
            val targetPath = navHistoryPaths[navHistoryCursor - 1]
            val foundIdx = playlistIndexByPath[targetPath] ?: -1
            if (foundIdx in playlistItems.indices) {
                navHistoryCursor--
                switchToLocalVideo(playlistItems[foundIdx], prefixTag = tr("⏮ 上一部", "⏮ Prev"), recordHistory = false)
                return
            }
        }
        val curIdx = currentPlaylistIndex()
        val prevIdx = if (curIdx > 0) curIdx - 1 else playlistItems.lastIndex
        switchToLocalVideo(playlistItems[prevIdx], prefixTag = tr("⏮ 上一部", "⏮ Prev"))
    }

    private fun playNextInPlaylist(manual: Boolean) {
        if (playlistItems.isEmpty()) {
            Toast.makeText(this, tr("播放列表暂无本地视频", "Playlist is empty"), Toast.LENGTH_SHORT).show()
            return
        }
        if (manual && playLoopMode == PlayLoopMode.SHUFFLE_LOOP && navHistoryCursor in 0 until navHistoryPaths.lastIndex) {
            val forwardPath = navHistoryPaths[navHistoryCursor + 1]
            val foundIdx = playlistIndexByPath[forwardPath] ?: -1
            if (foundIdx in playlistItems.indices) {
                navHistoryCursor++
                switchToLocalVideo(playlistItems[foundIdx], prefixTag = tr("随机下一部", "Shuffle Next"), recordHistory = false)
                return
            }
        }
        val curIdx = currentPlaylistIndex()
        val nextItem: LocalVideoItem
        val tag: String

        if (playLoopMode == PlayLoopMode.SHUFFLE_LOOP && playlistItems.size > 1) {
            val unplayed = playlistItems.filter { item ->
                val p = item.file.absolutePath
                p != currentLocalPath && p !in shuffleHistoryPaths
            }
            val pool = if (unplayed.isNotEmpty()) {
                unplayed
            } else {
                // Completed a full non-repeating round across all videos; start a fresh shuffle round!
                shuffleHistoryPaths.clear()
                if (currentLocalPath.isNotBlank()) shuffleHistoryPaths.add(currentLocalPath)
                playlistItems.filter { item ->
                    item.file.absolutePath != currentLocalPath
                }.ifEmpty { playlistItems }
            }
            nextItem = pool.random()
            tag = if (manual) tr("随机下一部", "Shuffle Next") else tr("随机连播", "Shuffle")
        } else {
            val nextIdx = if (curIdx >= 0) (curIdx + 1) % playlistItems.size else 0
            nextItem = playlistItems[nextIdx]
            tag = if (manual) tr("⏭ 下一部", "⏭ Next") else tr("⇄ 列表连播", "⇄ Auto Next")
        }
        switchToLocalVideo(nextItem, prefixTag = tag)
    }

    private fun switchToLocalVideo(
        item: LocalVideoItem,
        prefixTag: String = tr("▶ 切换播放", "▶ Playing"),
        recordHistory: Boolean = true
    ) {
        val oldPlayer = player
        // Save outgoing movie's resume progress before switching!
        if (oldPlayer != null && oldPlayer.playbackState != Player.STATE_ENDED) {
            saveCurrentResumePos()
        }

        val prevIdx = currentPlaylistIndex()
        val path = item.file.absolutePath
        currentLocalPath = path
        currentLocalSizeBytes = item.sizeBytes
        shuffleHistoryPaths.add(currentLocalPath)
        if (recordHistory) {
            while (navHistoryPaths.size - 1 > navHistoryCursor && navHistoryPaths.isNotEmpty()) {
                navHistoryPaths.removeAt(navHistoryPaths.lastIndex)
            }
            if (navHistoryPaths.lastOrNull() != currentLocalPath) {
                navHistoryPaths.add(currentLocalPath)
            }
            navHistoryCursor = navHistoryPaths.lastIndex
        }
        resumeKey = path
        currentUriStr = path
        currentAudioUriStr = null
        currentIsHls = false
        currentHeaders = emptyMap()
        isLocalFile = true
        autoRetriedOnce = false
        isLongPressSpeed = false
        userOverrodeOrientation = false
        probeLocalVideoIsLandscape(item.file)?.let { isLand ->
            applyTargetVideoOrientation(isLand)
        }
        syncSpeedBtnUi()
        btnErrorRetry.visibility = View.GONE

        tvModeBadge.text = tr("本地秒播", "Local")
        tvModeBadge.background = roundedBg("#18B368", 6f)
        tvTitle.text = item.name

        val savedResumeMs = DownloadRepository.getResumePosition(resumeKey)
        val startMs = if (savedResumeMs > 5_000L) savedResumeMs else 0L

        // Automatically restore user's default decoder preference when moving to a new video!
        val defaultSw = DownloadRepository.isDefaultSoftwareDecoder()
        if (useSoftwareDecoder != defaultSw || oldPlayer == null) {
            useSoftwareDecoder = defaultSw
            syncDecoderBtnUi()
            playerView.player = null
            oldPlayer?.release()
            player = null
            initExoPlayer(
                uriStr = path,
                isHls = false,
                headers = emptyMap(),
                overrideStartPosMs = startMs,
                playImmediately = true
            )
        } else {
            subtitleController.setExternalOnlineSubtitles(emptyList())
            subtitleController.resetForNewMediaItem(oldPlayer)
            val baseSource = ProgressiveMediaSource.Factory(
                DefaultDataSource.Factory(this),
                StreamingMediaSupport.buildProgressiveExtractorsFactory()
            ).createMediaSource(MediaItem.fromUri(Uri.fromFile(item.file)))
            val mediaSource = subtitleController.attachSubtitlesToMediaSource(
                baseMediaSource = baseSource,
                isLocalFile = true,
                localFile = item.file,
                onlineDataSourceFactory = null,
                isHlsBase = false
            )
            oldPlayer.setMediaSource(mediaSource)
            oldPlayer.setSeekParameters(PlayerPlaybackPolicy.SCRUB_SEEK_PARAMETERS)
            oldPlayer.seekTo(startMs)
            oldPlayer.prepare()
            // Retain user's selected playback speed (e.g., 2x stays 2x across episodes/movies!)
            applyEffectiveSpeed(normalSpeed)
            oldPlayer.playWhenReady = true
            oldPlayer.play()
        }

        val spdNote = if (normalSpeed > 1.01f) " · ${normalSpeed.toInt()}x" else ""
        val resumeNote = if (savedResumeMs > 5_000L) " (${StoragePaths.formatDurationSec(savedResumeMs / 1000L)})" else ""
        flashHud("$prefixTag：${item.name.take(18)}$spdNote$resumeNote")

        val newIdx = currentPlaylistIndex()
        syncPlaylistCountAndHeaderUi(newIdx)
        if (prevIdx >= 0 && prevIdx in playlistItems.indices) {
            playlistAdapter.notifyItemChanged(prevIdx, PAYLOAD_STATE_ONLY)
        }
        if (newIdx >= 0 && newIdx != prevIdx && newIdx in playlistItems.indices) {
            playlistAdapter.notifyItemChanged(newIdx, PAYLOAD_STATE_ONLY)
        }
        updatePlayPauseLabel()
        updateProgressUi()
    }

    private inner class PlaylistAdapter : RecyclerView.Adapter<PlaylistVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PlaylistVH {
            val row = LinearLayout(this@PlayerActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(7), dp(8), dp(7))
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                }
            }
            return PlaylistVH(row)
        }

        override fun getItemCount(): Int = playlistItems.size

        override fun onBindViewHolder(holder: PlaylistVH, position: Int) {
            holder.bind(playlistItems[position], stateOnly = false)
        }

        override fun onBindViewHolder(holder: PlaylistVH, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_STATE_ONLY }) {
                holder.bind(playlistItems[position], stateOnly = true)
            } else {
                holder.bind(playlistItems[position], stateOnly = false)
            }
        }

        override fun onViewRecycled(holder: PlaylistVH) {
            holder.cancelThumbLoad()
            super.onViewRecycled(holder)
        }
    }

    private inner class PlaylistVH(val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        private val activeRowBg = roundedStrokeBg("#2E18B368", "#18B368", 10f, dp(1))
        private val idleRowBg = roundedBg("#14FFFFFF", 10f)
        private val resBadgeBg = GradientDrawable().apply {
            cornerRadius = dp(4).toFloat()
        }
        private val ivThumb = ImageView(this@PlayerActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF1D2228.toInt())
        }
        private val tvResBadge = TextView(this@PlayerActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.8f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(dp(4), dp(1), dp(4), dp(1))
            background = resBadgeBg
            visibility = View.GONE
        }
        private val tvDurBadge = TextView(this@PlayerActivity).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            setPadding(dp(4), dp(1), dp(4), dp(1))
            background = roundedBg("#B8000000", 4f)
            visibility = View.GONE
        }
        private val watchedBarTrack = FrameLayout(this@PlayerActivity).apply {
            setBackgroundColor(0x44FFFFFF)
            visibility = View.GONE
        }
        private val watchedBarFill = View(this@PlayerActivity).apply {
            setBackgroundColor(0xFF22E58A.toInt())
        }
        private val tvTitleItem = TextView(this@PlayerActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val tvSubItem = TextView(this@PlayerActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        }
        private var boundPath: String = ""
        private var thumbJob: Job? = null

        init {
            val thumbWrap = FrameLayout(this@PlayerActivity).apply {
                clipToOutline = true
                background = roundedBg("#1D2228", 6f)
            }
            thumbWrap.addView(ivThumb, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            thumbWrap.addView(
                tvResBadge,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    leftMargin = dp(3)
                    topMargin = dp(3)
                }
            )
            thumbWrap.addView(
                tvDurBadge,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    rightMargin = dp(3)
                    bottomMargin = dp(4)
                }
            )
            watchedBarTrack.addView(watchedBarFill, FrameLayout.LayoutParams(0, MATCH_PARENT, Gravity.START))
            thumbWrap.addView(watchedBarTrack, FrameLayout.LayoutParams(MATCH_PARENT, dp(3), Gravity.BOTTOM))

            row.addView(thumbWrap, LinearLayout.LayoutParams(dp(84), dp(50)))

            val col = LinearLayout(this@PlayerActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(9), 0, dp(2), 0)
            }
            col.addView(tvTitleItem)
            col.addView(tvSubItem)
            row.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }

        fun cancelThumbLoad() {
            thumbJob?.cancel()
            thumbJob = null
        }

        fun bind(item: LocalVideoItem, stateOnly: Boolean) {
            val path = item.file.absolutePath
            val samePath = (boundPath == path)
            boundPath = path
            val isPlayingNow = isLocalFile && (path == currentLocalPath || path == resumeKey)

            row.background = if (isPlayingNow) activeRowBg else idleRowBg

            tvTitleItem.text = if (isPlayingNow) "▶ ${item.name}" else item.name
            tvTitleItem.setTextColor(if (isPlayingNow) 0xFF22E58A.toInt() else 0xFFF2F4F7.toInt())
            tvTitleItem.typeface = if (isPlayingNow) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

            val resumeMs = if (isPlayingNow) {
                (player?.currentPosition ?: 0L).coerceAtLeast(0L)
            } else {
                DownloadRepository.getResumePosition(path)
            }
            val sizeStr = StoragePaths.formatBytes(item.sizeBytes)
            tvSubItem.text = when {
                isPlayingNow -> {
                    val spd = if (normalSpeed > 1.01f) " · ${normalSpeed.toInt()}x" else ""
                    tr("正在播放$spd · $sizeStr", "Playing$spd · $sizeStr")
                }
                resumeMs > 5_000L -> tr("$sizeStr · 已看 ${StoragePaths.formatDurationSec(resumeMs / 1000L)}", "$sizeStr · Watched ${StoragePaths.formatDurationSec(resumeMs / 1000L)}")
                else -> sizeStr
            }
            tvSubItem.setTextColor(if (isPlayingNow) 0xFF8CE8BE.toInt() else 0xFF98A1AB.toInt())

            val cachedMeta = DownloadRepository.getCachedVideoMeta(path, item.sizeBytes)
            val hasFullMeta = cachedMeta != null && (cachedMeta.durationMs > 0L || cachedMeta.resolution.isNotBlank())
            val durMs = cachedMeta?.durationMs?.takeIf { it > 0L }
                ?: VideoLibraryStore.sharedDurationCache[path]
                ?: item.durationMs
            val resLabel = cachedMeta?.resolution?.ifBlank { null } ?: item.resolution

            bindResolutionBadge(resLabel)
            bindDurationAndProgress(durMs, resumeMs)

            row.setOnClickListener {
                if (!isPlayingNow) {
                    switchToLocalVideo(item)
                }
                closePlaylistDrawer(showControlsAfter = false)
            }

            if (stateOnly && samePath) {
                return
            }

            thumbJob?.cancel()
            thumbJob = null
            val bmp = VideoLibraryStore.sharedThumbCache.get(path)
            if (bmp != null && hasFullMeta) {
                ivThumb.setImageBitmap(bmp)
            } else {
                if (bmp != null) {
                    ivThumb.setImageBitmap(bmp)
                } else if (!samePath) {
                    ivThumb.setImageDrawable(null)
                }
                thumbJob = loadDrawerThumbAsync(item)
            }
        }

        private fun bindResolutionBadge(res: String) {
            VideoThumbLoader.bindResolutionBadge(tvResBadge, resBadgeBg, res, dp(1))
        }

        private fun bindDurationAndProgress(durMs: Long, resumeMs: Long) {
            if (durMs > 0L) {
                tvDurBadge.text = StoragePaths.formatDurationSec(durMs / 1000L)
                tvDurBadge.visibility = View.VISIBLE
                if (resumeMs > 5_000L) {
                    watchedBarTrack.visibility = View.VISIBLE
                    val ratio = (resumeMs.toFloat() / durMs.toFloat()).coerceIn(0.04f, 1.0f)
                    val targetW = (dp(84) * ratio).toInt()
                    val lp = watchedBarFill.layoutParams as? FrameLayout.LayoutParams
                    if (lp != null && lp.width != targetW) {
                        lp.width = targetW
                        watchedBarFill.requestLayout()
                    }
                } else {
                    watchedBarTrack.visibility = View.GONE
                }
            } else {
                tvDurBadge.visibility = View.GONE
                watchedBarTrack.visibility = View.GONE
            }
        }

        private fun loadDrawerThumbAsync(item: LocalVideoItem): Job {
            val path = item.file.absolutePath
            return lifecycleScope.launch {
                val loaded = VideoThumbLoader.loadThumbAndMeta(thumbDir, item)
                if (boundPath == path) {
                    if (loaded.bitmap != null) ivThumb.setImageBitmap(loaded.bitmap)
                    bindResolutionBadge(item.resolution)
                    val resumeMs = DownloadRepository.getResumePosition(path)
                    bindDurationAndProgress(loaded.durationMs, resumeMs)
                }
            }
        }
    }

    private fun scheduleAutoHide() {
        mainHandler.removeCallbacks(autoHideRunnable)
        mainHandler.postDelayed(autoHideRunnable, 5500L)
    }

    private fun flashHud(msg: String) {
        centerHud.text = msg
        centerHud.visibility = View.VISIBLE
        mainHandler.removeCallbacksAndMessages("hud")
        mainHandler.postAtTime({ centerHud.visibility = View.GONE }, "hud", SystemClock.uptimeMillis() + 1000L)
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { ctrl ->
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun saveCurrentResumePos() {
        val p = player ?: return
        if (isLocalFile && p.duration > 30_000L) {
            val pos = p.currentPosition
            val saveVal = if (pos > p.duration - 15_000L) 0L else pos
            DownloadRepository.saveResumePosition(resumeKey, saveVal)
        }
    }

    override fun onPause() {
        if (::statusCluster.isInitialized) {
            statusCluster.detach()
        }
        saveCurrentResumePos()
        player?.pause()
        super.onPause()
    }

    override fun onDestroy() {
        if (::statusCluster.isInitialized) {
            statusCluster.detach()
        }
        saveCurrentResumePos()
        mainHandler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }

    private fun transportIconButton(kind: TransportIconKind, contentDesc: String, onClick: () -> Unit): ImageView {
        return ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(createTransportVectorDrawable(kind))
            contentDescription = contentDesc
            background = roundedStrokeBg("#732A2F36", "#2EFFFFFF", 18f, dp(1))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun createTransportVectorDrawable(kind: TransportIconKind): Drawable {
        return object : Drawable() {
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.WHITE
                pathEffect = CornerPathEffect(dpF(1.1f))
            }
            private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.WHITE
            }
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.WHITE
                strokeWidth = dpF(1.8f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            private val path = Path()
            private val rect = RectF()

            override fun getIntrinsicWidth(): Int = dp(22)
            override fun getIntrinsicHeight(): Int = dp(22)

            override fun draw(canvas: Canvas) {
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                when (kind) {
                    TransportIconKind.PLAY -> {
                        path.reset()
                        path.moveTo(cx - dpF(4.6f), cy - dpF(6.2f))
                        path.lineTo(cx + dpF(6.6f), cy)
                        path.lineTo(cx - dpF(4.6f), cy + dpF(6.2f))
                        path.close()
                        canvas.drawPath(path, fillPaint)
                    }
                    TransportIconKind.PAUSE -> {
                        val r = dpF(1.3f)
                        rect.set(cx - dpF(5.4f), cy - dpF(6.0f), cx - dpF(2.1f), cy + dpF(6.0f))
                        canvas.drawRoundRect(rect, r, r, barPaint)
                        rect.set(cx + dpF(2.1f), cy - dpF(6.0f), cx + dpF(5.4f), cy + dpF(6.0f))
                        canvas.drawRoundRect(rect, r, r, barPaint)
                    }
                    TransportIconKind.PREV -> {
                        val r = dpF(1.1f)
                        rect.set(cx - dpF(6.6f), cy - dpF(5.8f), cx - dpF(4.3f), cy + dpF(5.8f))
                        canvas.drawRoundRect(rect, r, r, barPaint)
                        path.reset()
                        path.moveTo(cx - dpF(3.5f), cy)
                        path.lineTo(cx + dpF(6.2f), cy - dpF(5.8f))
                        path.lineTo(cx + dpF(6.2f), cy + dpF(5.8f))
                        path.close()
                        canvas.drawPath(path, fillPaint)
                    }
                    TransportIconKind.NEXT -> {
                        path.reset()
                        path.moveTo(cx + dpF(3.5f), cy)
                        path.lineTo(cx - dpF(6.2f), cy - dpF(5.8f))
                        path.lineTo(cx - dpF(6.2f), cy + dpF(5.8f))
                        path.close()
                        canvas.drawPath(path, fillPaint)
                        val r = dpF(1.1f)
                        rect.set(cx + dpF(4.3f), cy - dpF(5.8f), cx + dpF(6.6f), cy + dpF(5.8f))
                        canvas.drawRoundRect(rect, r, r, barPaint)
                    }
                    TransportIconKind.ORIENTATION_COMBO -> {
                        // Classic Portrait + Landscape overlapping screen frames + curved rotation arrow
                        val cr = dpF(1.8f)
                        // 1. Portrait phone frame on the left
                        val pLeft = cx - dpF(7.2f)
                        val pRight = cx + dpF(1.4f)
                        val pTop = cy - dpF(6.8f)
                        val pBot = cy + dpF(6.8f)
                        rect.set(pLeft, pTop, pRight, pBot)
                        canvas.drawRoundRect(rect, cr, cr, strokePaint)

                        // 2. Landscape phone frame extending out on bottom-right (occluded cleanly by portrait frame)
                        val lRight = cx + dpF(7.4f)
                        val lTop = cy - dpF(0.8f)
                        val lBot = cy + dpF(6.8f)
                        path.reset()
                        path.moveTo(pRight + dpF(0.2f), lTop)
                        path.lineTo(lRight - cr, lTop)
                        rect.set(lRight - cr * 2f, lTop, lRight, lTop + cr * 2f)
                        path.arcTo(rect, 270f, 90f, false)
                        path.lineTo(lRight, lBot - cr)
                        rect.set(lRight - cr * 2f, lBot - cr * 2f, lRight, lBot)
                        path.arcTo(rect, 0f, 90f, false)
                        path.lineTo(pRight - dpF(0.2f), lBot)
                        canvas.drawPath(path, strokePaint)

                        // 3. Curved rotation arrow in the upper-right quadrant
                        rect.set(cx + dpF(1.2f), cy - dpF(6.2f), cx + dpF(6.4f), cy - dpF(1.0f))
                        canvas.drawArc(rect, 265f, 85f, false, strokePaint)
                        // Small arrowhead pointing down at (cx + 6.4dp, cy - 3.3dp)
                        val ax = cx + dpF(6.4f)
                        val ay = cy - dpF(3.2f)
                        path.reset()
                        path.moveTo(ax - dpF(1.6f), ay - dpF(1.3f))
                        path.lineTo(ax, ay + dpF(0.3f))
                        path.lineTo(ax + dpF(1.5f), ay - dpF(1.3f))
                        canvas.drawPath(path, strokePaint)
                    }
                }
            }

            override fun setAlpha(alpha: Int) {
                fillPaint.alpha = alpha
                barPaint.alpha = alpha
                strokePaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                fillPaint.colorFilter = colorFilter
                barPaint.colorFilter = colorFilter
                strokePaint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun pillButton(textStr: String, onClick: (() -> Unit)? = null): TextView {
        return TextView(this).apply {
            text = textStr
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = roundedBg("#66333840", 16f)
            isClickable = true
            isFocusable = true
            if (onClick != null) {
                setOnClickListener { onClick() }
            }
        }
    }

    private fun roundedBg(hex: String, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(hex))
            cornerRadius = dp(radiusDp.toInt()).toFloat()
        }
    }

    private fun roundedStrokeBg(fillHex: String, strokeHex: String, radiusDp: Float, strokePx: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setStroke(strokePx, Color.parseColor(strokeHex))
        }
    }

    private fun parseHeadersJson(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        return try {
            val obj = JSONObject(json)
            val map = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optString(k)
            }
            map
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dpF(v: Float): Float = v * resources.displayMetrics.density

    companion object {
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_AUDIO_URI = "extra_audio_uri"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_IS_HLS = "extra_is_hls"
        const val EXTRA_IS_LOCAL = "extra_is_local"
        const val EXTRA_HEADERS_JSON = "extra_headers_json"
        const val EXTRA_SUBTITLES_JSON = "extra_subtitles_json"
        const val EXTRA_PLAYLIST_MODE = "extra_playlist_mode"
        const val EXTRA_PLAYLIST_FOLDER = "extra_playlist_folder"

        const val PLAYLIST_MODE_DOWNLOADED = "downloaded"
        const val PLAYLIST_MODE_FOLDER = "folder"
        const val PLAYLIST_MODE_ALL = "all"
        private const val PAYLOAD_STATE_ONLY = "state_only"

        fun launchOnline(
            context: Context,
            url: String,
            audioUrl: String? = null,
            title: String,
            isHls: Boolean,
            headers: Map<String, String>,
            subtitles: List<SubtitleTrackSpec> = emptyList()
        ) {
            val hdrJson = JSONObject().apply {
                headers.forEach { (k, v) -> put(k, v) }
            }.toString()
            val subJson = SubtitleTrackSpec.toJsonArrayString(subtitles)
            context.startActivity(
                Intent(context, PlayerActivity::class.java).apply {
                    putExtra(EXTRA_URI, url)
                    if (!audioUrl.isNullOrBlank()) {
                        putExtra(EXTRA_AUDIO_URI, audioUrl)
                    }
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_IS_HLS, isHls)
                    putExtra(EXTRA_IS_LOCAL, false)
                    putExtra(EXTRA_HEADERS_JSON, hdrJson)
                    if (subJson.isNotEmpty()) {
                        putExtra(EXTRA_SUBTITLES_JSON, subJson)
                    }
                }
            )
        }

        fun launchLocal(
            context: Context,
            file: File,
            playlistMode: String = PLAYLIST_MODE_DOWNLOADED,
            playlistFolder: String? = null
        ) {
            context.startActivity(
                Intent(context, PlayerActivity::class.java).apply {
                    putExtra(EXTRA_URI, file.absolutePath)
                    putExtra(EXTRA_TITLE, file.nameWithoutExtension)
                    putExtra(EXTRA_IS_HLS, false)
                    putExtra(EXTRA_IS_LOCAL, true)
                    putExtra(EXTRA_PLAYLIST_MODE, playlistMode)
                    if (!playlistFolder.isNullOrBlank()) {
                        putExtra(EXTRA_PLAYLIST_FOLDER, playlistFolder)
                    }
                }
            )
        }
    }
}
