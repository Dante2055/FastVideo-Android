package com.jinbit.fastvideo.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.LocalVideoItem
import com.jinbit.fastvideo.model.LocalVideoScanner
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.model.StorageVolumeRoot
import com.jinbit.fastvideo.model.VideoFolderBucket
import com.jinbit.fastvideo.model.VideoLibraryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class VideosViewController(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val MODE_DOWNLOADED = "downloaded"
        private const val MODE_ALL_ENABLED = "all_enabled"
        private const val MODE_SINGLE_FOLDER = "single_folder"
        private const val PAYLOAD_META_ONLY = "meta_only"
    }

    private enum class SortMode { NEWEST, LARGEST, NAME }

    private data class VideoRowSnapshot(
        val item: LocalVideoItem,
        val path: String,
        val sizeBytes: Long,
        val lastModified: Long,
        val resumeSec: Long,
        val durationSec: Long,
        val resolution: String,
        val folderLabel: String
    )

    val rootView: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#F5F7FA"))
    }

    private val tvHeaderTitle: TextView
    private val tvSummary: TextView
    private val searchInput: EditText
    private val btnScopeFilter: FrameLayout
    private val ivScopeFilter: ImageView
    private val btnSort: TextView
    private val btnRefresh: TextView
    private val tvPermMsg: TextView
    private val btnPermGrant: TextView
    private val emptyView: TextView
    private val permBanner: LinearLayout
    private val rv: RecyclerView
    private val gridManager: GridLayoutManager
    private val adapter = VideoAdapter()

    private var currentMode: String = DownloadRepository.getVideoLibraryMode()
    private var selectedFolderCanon: String = DownloadRepository.getSelectedVideoFolder()
    private var hiddenFolders: Set<String> = DownloadRepository.getHiddenVideoFolders()
    private var sortMode: SortMode = SortMode.entries[DownloadRepository.getVideoLibrarySortField()]
    private var sortAscending: Boolean = DownloadRepository.isVideoLibrarySortAscending()
    private var filterQuery: String = ""

    private var downloadedVideos: List<LocalVideoItem> = emptyList()
    private var allDeviceVideos: List<LocalVideoItem> = emptyList()
    private var folderBuckets: List<VideoFolderBucket> = emptyList()
    private var storageRoots: List<StorageVolumeRoot> = emptyList()
    private var hasScannedAllOnce: Boolean = false
    private var hasRenderedOnce: Boolean = false
    private var activeSnapshot: VideoLibraryStore.PersistedLibrarySnapshot? = null
    private var lastIncrementalCheckAtMs: Long = 0L
    private var lastExistenceVerifyAtMs: Long = 0L
    private var cachedFreeBytes: Long = -1L
    private var cachedFreeBytesAtMs: Long = 0L

    private var reloadJob: Job? = null
    private var renderJob: Job? = null
    private var prewarmedPool: Boolean = false

    private val thumbDir: File by lazy {
        File(context.cacheDir, "video_thumbs").apply { mkdirs() }
    }

    private val memCache = VideoLibraryStore.sharedThumbCache
    private val durationCache = VideoLibraryStore.sharedDurationCache
    private val probedZeroDurPaths = HashSet<String>()
    private val metaDecodeSemaphore = Semaphore(3)

    init {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(12), dp(16), dp(10))
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        tvHeaderTitle = TextView(context).apply {
            text = resolveHeaderTitle()
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(tvHeaderTitle)
        tvSummary = TextView(context).apply {
            text = tr("正在扫描视频...", "Scanning videos...")
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(tvSummary)

        btnSort = chipBtn(sortChipText()) {
            BrowserSheets.showVideoSortPopover(
                context = context,
                anchorView = btnSort,
                selectedField = sortMode.ordinal,
                isAscending = sortAscending
            ) { fieldIdx, asc ->
                sortMode = SortMode.entries[fieldIdx]
                sortAscending = asc
                DownloadRepository.setVideoLibrarySort(fieldIdx, asc)
                btnSort.text = sortChipText()
                scheduleFilterAndSort(scrollToTop = true)
            }
        }
        btnRefresh = chipBtn(tr("↻ 刷新", "↻ Refresh")) { reloadVideos(forceFullRescan = true) }

        titleRow.addView(
            titleCol,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        )
        titleRow.addView(btnSort)
        titleRow.addView(btnRefresh, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) })
        header.addView(titleRow)

        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }

        searchInput = EditText(context).apply {
            hint = tr("🔍 搜索视频名称...", "🔍 Search video name...")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.parseColor("#1A1D1F"))
            setHintTextColor(Color.parseColor("#8A9099"))
            isSingleLine = true
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F1F3F6"))
                cornerRadius = dp(18).toFloat()
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    filterQuery = s?.toString()?.trim().orEmpty()
                    scheduleFilterAndSort()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }

        ivScopeFilter = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
        }
        btnScopeFilter = FrameLayout(context).apply {
            contentDescription = tr("切换视频目录范围", "Switch video folder scope")
            isClickable = true
            isFocusable = true
            addView(ivScopeFilter, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            setOnClickListener { openScopePopover() }
        }
        syncScopeFilterButtonUi()

        searchRow.addView(searchInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        searchRow.addView(
            btnScopeFilter,
            LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                leftMargin = dp(8)
            }
        )
        header.addView(searchRow)

        rootView.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        permBanner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FEF3C7"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#FDE68A"))
            }
            visibility = View.GONE
            tvPermMsg = TextView(context).apply {
                text = tr("未开启所有文件访问权限，部分目录及外接 U 盘视频可能无法显示", "All-files access not granted; some folders or USB drives may be hidden")
                setTextColor(Color.parseColor("#92400E"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            }
            btnPermGrant = TextView(context).apply {
                text = tr("去开启", "Grant")
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#D97706"))
                    cornerRadius = dp(12).toFloat()
                }
                setOnClickListener { openAllFilesAccessSettings() }
            }
            addView(tvPermMsg, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            addView(btnPermGrant)
        }
        rootView.addView(permBanner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            leftMargin = dp(12)
            rightMargin = dp(12)
            topMargin = dp(8)
        })

        val bodyFrame = FrameLayout(context)
        gridManager = GridLayoutManager(context, computeSpanCount())
        rv = RecyclerView(context).apply {
            layoutManager = gridManager
            adapter = this@VideosViewController.adapter
            setHasFixedSize(true)
            setItemViewCacheSize(10)
            recycledViewPool.setMaxRecycledViews(0, 16)
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
            itemAnimator = null
            setPadding(dp(8), dp(8), dp(8), dp(16))
            clipToPadding = false
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(
                    outRect: Rect,
                    view: View,
                    parent: RecyclerView,
                    state: RecyclerView.State
                ) {
                    val gap = dp(4)
                    outRect.left = gap
                    outRect.right = gap
                    outRect.top = gap
                    outRect.bottom = gap
                }
            })
        }

        rootView.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val wPx = right - left
            if (wPx > 0 && wPx != (oldRight - oldLeft)) {
                val wDp = wPx / context.resources.displayMetrics.density
                val desiredSpans = if (wDp >= 600f) 2 else 1
                if (gridManager.spanCount != desiredSpans) {
                    gridManager.spanCount = desiredSpans
                    adapter.notifyItemRangeChanged(0, adapter.itemCount, PAYLOAD_META_ONLY)
                }
            }
        }

        emptyView = TextView(context).apply {
            text = tr("目录中暂无视频文件", "No videos in this folder")
            setTextColor(Color.parseColor("#8A9099"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = View.GONE
        }
        bodyFrame.addView(rv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(emptyView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootView.addView(bodyFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    }

    /**
     * Quietly pre-inflates ViewHolders, scans videos on IO, and warms disk-cached thumbnails
     * shortly after app launch so the very first tap on 'Library' renders in <1ms.
     */
    fun prewarmInBackground() {
        if (!prewarmedPool) {
            prewarmedPool = true
            scope.launch {
                val targetHolders = if (computeSpanCount() >= 2) 10 else 8
                repeat(targetHolders) {
                    val vh = adapter.createViewHolder(rv, 0)
                    rv.recycledViewPool.putRecycledView(vh)
                    delay(12L)
                }
            }
        }
        if (!hasRenderedOnce && reloadJob == null) {
            reloadVideos(forceFullRescan = false, prewarmThumbnails = true)
        }
    }

    /**
     * Invoked when the user switches to the Video Library tab.
     * Avoids all main-thread IO and skips full rescans unless the storage signature actually changed.
     */
    fun onTabSelected() {
        val latestHidden = DownloadRepository.getHiddenVideoFolders()
        val hiddenChanged = (latestHidden != hiddenFolders)
        hiddenFolders = latestHidden

        if (!hasRenderedOnce) {
            if (reloadJob?.isActive != true) {
                reloadVideos(forceFullRescan = false, prewarmThumbnails = false)
            }
            return
        }

        if (hiddenChanged) {
            scheduleFilterAndSort()
        } else {
            adapter.refreshResumePositionsIfChanged()
        }

        scheduleIncrementalReconcile(forceExistenceVerify = false, bypassThrottle = false)
    }

    /**
     * Invoked when MainActivity resumes while already on the Video Library tab (e.g. returning from PlayerActivity or system Gallery).
     */
    fun onHostResume() {
        if (!hasRenderedOnce) {
            if (reloadJob?.isActive != true) {
                reloadVideos(forceFullRescan = false)
            }
            return
        }
        adapter.refreshResumePositionsIfChanged()
        scheduleIncrementalReconcile(forceExistenceVerify = true, bypassThrottle = false)
    }

    private fun scheduleIncrementalReconcile(
        forceExistenceVerify: Boolean,
        bypassThrottle: Boolean
    ) {
        if (reloadJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if (!bypassThrottle && now - lastIncrementalCheckAtMs < 1_500L) return
        val snap = activeSnapshot
        val includeHidden = DownloadRepository.isScanHiddenDirsEnabled()
        if (snap == null || snap.includeHiddenAndNomedia != includeHidden) {
            reloadVideos(forceFullRescan = true, prewarmThumbnails = false)
            return
        }
        val shouldVerifyExists = forceExistenceVerify || (now - lastExistenceVerifyAtMs >= 10_000L)
        reloadJob = scope.launch {
            lastIncrementalCheckAtMs = System.currentTimeMillis()
            val outcome = withContext(Dispatchers.IO) {
                val sync = LocalVideoScanner.syncSnapshotIncrementally(
                    context = context,
                    snapshot = snap,
                    includeHiddenAndNomedia = includeHidden,
                    verifyFileExistence = shouldVerifyExists,
                    durationFallback = durationCache
                ) ?: return@withContext null

                if (!sync.changed) {
                    return@withContext IncrementalUiUpdate(changed = false, roots = sync.roots, dl = emptyList(), all = emptyList(), buckets = emptyList(), newSnap = snap)
                }

                VideoLibraryStore.save(
                    context = context,
                    includeHiddenAndNomedia = includeHidden,
                    maxMediaStoreDateAddedSec = sync.maxMediaStoreDateAddedSec,
                    roots = sync.roots,
                    videos = sync.allVideos
                )
                val updatedSnap = VideoLibraryStore.load(context) ?: VideoLibraryStore.PersistedLibrarySnapshot(
                    includeHiddenAndNomedia = includeHidden,
                    savedAtMs = System.currentTimeMillis(),
                    maxMediaStoreDateAddedSec = sync.maxMediaStoreDateAddedSec,
                    knownDirMtimes = snap.knownDirMtimes,
                    knownRootPaths = sync.roots.mapTo(HashSet()) { it.canonicalRoot },
                    videos = sync.allVideos
                )
                val dl = LocalVideoScanner.scanDownloadedVideos(durationCache)
                val bkts = LocalVideoScanner.groupVideosByFolder(sync.allVideos, sync.roots)
                IncrementalUiUpdate(
                    changed = true,
                    roots = sync.roots,
                    dl = dl,
                    all = sync.allVideos,
                    buckets = bkts,
                    newSnap = updatedSnap
                )
            }

            if (shouldVerifyExists) {
                lastExistenceVerifyAtMs = System.currentTimeMillis()
            }

            if (outcome == null) {
                reloadJob = null
                reloadVideos(forceFullRescan = true)
                return@launch
            }
            if (outcome.changed) {
                storageRoots = outcome.roots
                downloadedVideos = outcome.dl
                allDeviceVideos = outcome.all
                folderBuckets = outcome.buckets
                activeSnapshot = outcome.newSnap
                hasScannedAllOnce = true
                invalidateFreeSpaceCache()
                scheduleFilterAndSort()
            }
        }
    }

    private data class IncrementalUiUpdate(
        val changed: Boolean,
        val roots: List<StorageVolumeRoot>,
        val dl: List<LocalVideoItem>,
        val all: List<LocalVideoItem>,
        val buckets: List<VideoFolderBucket>,
        val newSnap: VideoLibraryStore.PersistedLibrarySnapshot
    )

    fun handleBackPressed(): Boolean {
        if (currentMode == MODE_SINGLE_FOLDER) {
            currentMode = MODE_ALL_ENABLED
            selectedFolderCanon = ""
            DownloadRepository.setVideoLibraryMode(currentMode, "")
            syncScopeFilterButtonUi()
            scheduleFilterAndSort()
            return true
        }
        return false
    }

    private fun computeSpanCount(): Int {
        return if (context.resources.configuration.screenWidthDp >= 600) 2 else 1
    }

    private fun sortChipText(): String = when (sortMode) {
        SortMode.NEWEST -> if (sortAscending) tr("日期 ↑", "Date ↑") else tr("日期 ↓", "Date ↓")
        SortMode.LARGEST -> if (sortAscending) tr("大小 ↑", "Size ↑") else tr("大小 ↓", "Size ↓")
        SortMode.NAME -> if (sortAscending) tr("名称 ↑", "Name ↑") else tr("名称 ↓", "Name ↓")
    }

    fun refreshLanguageTexts() {
        btnSort.text = sortChipText()
        btnRefresh.text = tr("↻ 刷新", "↻ Refresh")
        searchInput.hint = tr("🔍 搜索视频名称...", "🔍 Search video name...")
        btnScopeFilter.contentDescription = tr("切换视频目录范围", "Switch video folder scope")
        tvPermMsg.text = tr("未开启所有文件访问权限，部分目录及外接 U 盘视频可能无法显示", "All-files access not granted; some folders or USB drives may be hidden")
        btnPermGrant.text = tr("去开启", "Grant")
        scheduleFilterAndSort(forceMetaRefresh = true)
    }

    private fun resolveHeaderTitle(): String {
        return when (currentMode) {
            MODE_DOWNLOADED -> tr("FastVideo 下载", "FastVideo Downloads")
            MODE_SINGLE_FOLDER -> {
                val bucketName = folderBuckets.firstOrNull { it.canonicalPath == selectedFolderCanon }?.folderName
                bucketName?.takeIf { it.isNotBlank() }
                    ?: File(selectedFolderCanon).name.ifBlank { tr("所有视频", "All Videos") }
            }
            else -> tr("所有视频", "All Videos")
        }
    }

    private fun syncScopeFilterButtonUi() {
        val isCustom = (currentMode != MODE_DOWNLOADED)
        val tint = Color.parseColor(if (isCustom) "#18B368" else "#475569")
        ivScopeFilter.setImageDrawable(createFolderFilterIconDrawable(tint))
        btnScopeFilter.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (isCustom) "#E6F8EE" else "#F1F3F6"))
            cornerRadius = dp(12).toFloat()
            if (isCustom) {
                setStroke(dp(1), Color.parseColor("#9CE5BF"))
            }
        }
    }

    private fun openScopePopover() {
        if (!hasScannedAllOnce) {
            scope.launch {
                val (roots, full, buckets) = withContext(Dispatchers.IO) {
                    val rts = LocalVideoScanner.discoverStorageRoots(context)
                    val list = LocalVideoScanner.scanAllDeviceVideos(
                        context = context,
                        includeHiddenAndNomedia = DownloadRepository.isScanHiddenDirsEnabled(),
                        durationFallback = durationCache
                    )
                    val bkts = LocalVideoScanner.groupVideosByFolder(list, rts)
                    Triple(rts, list, bkts)
                }
                storageRoots = roots
                allDeviceVideos = full
                folderBuckets = buckets
                hasScannedAllOnce = true
                showScopePopoverInternal()
            }
        } else {
            showScopePopoverInternal()
        }
    }

    private fun showScopePopoverInternal() {
        BrowserSheets.showVideoLibraryScopePopover(
            context = context,
            anchorView = btnScopeFilter,
            currentModeProvider = { currentMode },
            selectedFolderProvider = { selectedFolderCanon },
            allBucketsProvider = { folderBuckets },
            hiddenFoldersProvider = { hiddenFolders },
            onSelectDownloaded = {
                currentMode = MODE_DOWNLOADED
                selectedFolderCanon = ""
                DownloadRepository.setVideoLibraryMode(currentMode, "")
                syncScopeFilterButtonUi()
                scheduleFilterAndSort()
            },
            onSelectAllEnabled = {
                currentMode = MODE_ALL_ENABLED
                selectedFolderCanon = ""
                DownloadRepository.setVideoLibraryMode(currentMode, "")
                syncScopeFilterButtonUi()
                scheduleFilterAndSort()
            },
            onSelectSingleFolder = { bucket ->
                currentMode = MODE_SINGLE_FOLDER
                selectedFolderCanon = bucket.canonicalPath
                DownloadRepository.setVideoLibraryMode(currentMode, selectedFolderCanon)
                syncScopeFilterButtonUi()
                scheduleFilterAndSort()
            },
            onSaveHiddenFolders = { updatedHidden ->
                hiddenFolders = updatedHidden
                DownloadRepository.setHiddenVideoFolders(updatedHidden)
                if (currentMode == MODE_DOWNLOADED ||
                    (currentMode == MODE_SINGLE_FOLDER && selectedFolderCanon in updatedHidden)
                ) {
                    currentMode = MODE_ALL_ENABLED
                    selectedFolderCanon = ""
                    DownloadRepository.setVideoLibraryMode(currentMode, "")
                }
                syncScopeFilterButtonUi()
                scheduleFilterAndSort()
            }
        )
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    )
                )
            } catch (_: Exception) {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
        }
    }

    private fun invalidateFreeSpaceCache() {
        cachedFreeBytesAtMs = 0L
    }

    fun reloadVideos(forceFullRescan: Boolean = false, prewarmThumbnails: Boolean = false) {
        reloadJob?.cancel()
        hiddenFolders = DownloadRepository.getHiddenVideoFolders()
        tvHeaderTitle.text = resolveHeaderTitle()
        invalidateFreeSpaceCache()

        reloadJob = scope.launch {
            val includeHidden = DownloadRepository.isScanHiddenDirsEnabled()

            // Fast path: load persisted binary index from disk in ~1-2ms without walking device storage!
            if (!forceFullRescan) {
                val cachedBundle = withContext(Dispatchers.IO) {
                    val snap = VideoLibraryStore.load(context)
                    if (snap != null && snap.includeHiddenAndNomedia == includeHidden) {
                        val rts = LocalVideoScanner.discoverStorageRoots(context)
                        val dl = LocalVideoScanner.scanDownloadedVideos(durationCache)
                        val bkts = LocalVideoScanner.groupVideosByFolder(snap.videos, rts)
                        if (prewarmThumbnails) {
                            val topItems = if (currentMode == MODE_DOWNLOADED) {
                                dl.sortedByDescending { it.lastModified }.take(12)
                            } else {
                                snap.videos.sortedByDescending { it.lastModified }.take(12)
                            }
                            warmDiskCachedThumbs(topItems)
                        }
                        PersistedBootstrap(snap, rts, dl, bkts)
                    } else null
                }

                if (cachedBundle != null) {
                    activeSnapshot = cachedBundle.snap
                    storageRoots = cachedBundle.roots
                    downloadedVideos = cachedBundle.dl
                    allDeviceVideos = cachedBundle.snap.videos
                    folderBuckets = cachedBundle.buckets
                    hasScannedAllOnce = true
                    scheduleFilterAndSort()
                    // Quietly reconcile any external additions/deletions in ~5-10ms on IO, then stop
                    reloadJob = null
                    scheduleIncrementalReconcile(forceExistenceVerify = true, bypassThrottle = true)
                    return@launch
                }
            }

            // Full scan path: runs ONLY on first-ever bootstrap (before snapshot file exists) or manual '↻ 刷新' tap
            if (forceFullRescan && hasRenderedOnce) {
                tvSummary.text = tr("正在刷新全盘视频...", "Refreshing device videos...")
            } else if (!hasRenderedOnce && downloadedVideos.isEmpty() && allDeviceVideos.isEmpty()) {
                tvSummary.text = tr("正在建立视频索引...", "Building video index...")
            }

            performFullIoScanAndPersist(
                includeHidden = includeHidden,
                prewarmThumbnails = prewarmThumbnails
            )
        }
    }

    private data class PersistedBootstrap(
        val snap: VideoLibraryStore.PersistedLibrarySnapshot,
        val roots: List<StorageVolumeRoot>,
        val dl: List<LocalVideoItem>,
        val buckets: List<VideoFolderBucket>
    )

    private suspend fun performFullIoScanAndPersist(
        includeHidden: Boolean,
        prewarmThumbnails: Boolean = false
    ) {
        if (currentMode == MODE_DOWNLOADED && !hasRenderedOnce) {
            val dlFast = withContext(Dispatchers.IO) {
                val d = LocalVideoScanner.scanDownloadedVideos(durationCache)
                if (prewarmThumbnails) warmDiskCachedThumbs(d.take(12))
                d
            }
            downloadedVideos = dlFast
            scheduleFilterAndSort()
        }

        val (dl, roots, full, buckets, savedSnap) = withContext(Dispatchers.IO) {
            val d = LocalVideoScanner.scanDownloadedVideos(durationCache)
            val rts = LocalVideoScanner.discoverStorageRoots(context)
            val list = LocalVideoScanner.scanAllDeviceVideos(
                context = context,
                includeHiddenAndNomedia = includeHidden,
                durationFallback = durationCache
            )
            val maxAdded = VideoLibraryStore.queryCurrentMaxMediaStoreDateAdded(context)
            VideoLibraryStore.save(
                context = context,
                includeHiddenAndNomedia = includeHidden,
                maxMediaStoreDateAddedSec = maxAdded,
                roots = rts,
                videos = list
            )
            val snap = VideoLibraryStore.load(context)
            val bkts = LocalVideoScanner.groupVideosByFolder(list, rts)
            if (prewarmThumbnails) {
                warmDiskCachedThumbs(list.sortedByDescending { it.lastModified }.take(12))
            }
            Quint(d, rts, list, bkts, snap)
        }
        downloadedVideos = dl
        storageRoots = roots
        allDeviceVideos = full
        folderBuckets = buckets
        activeSnapshot = savedSnap
        hasScannedAllOnce = true
        lastIncrementalCheckAtMs = System.currentTimeMillis()
        lastExistenceVerifyAtMs = System.currentTimeMillis()
        scheduleFilterAndSort()
    }

    private data class Quint<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)

    private fun warmDiskCachedThumbs(candidates: List<LocalVideoItem>) {
        for (item in candidates) {
            val path = item.file.absolutePath
            if (memCache.get(path) != null) continue
            val cacheFile = File(thumbDir, "th_${path.hashCode()}_${item.sizeBytes}.jpg")
            if (cacheFile.exists()) {
                val bmp = BitmapFactory.decodeFile(cacheFile.absolutePath)
                if (bmp != null) {
                    bmp.prepareToDraw()
                    memCache.put(path, bmp)
                }
            }
        }
    }

    private data class ComputedUiModel(
        val resolvedMode: String,
        val resolvedFolderCanon: String,
        val headerTitle: String,
        val summaryText: String,
        val emptyText: String,
        val showPermBanner: Boolean,
        val showFolderTag: Boolean,
        val rows: List<VideoRowSnapshot>,
        val diffResult: DiffUtil.DiffResult?
    )

    private fun scheduleFilterAndSort(
        forceMetaRefresh: Boolean = false,
        scrollToTop: Boolean = false
    ) {
        renderJob?.cancel()
        val modeSnap = currentMode
        val folderSnap = selectedFolderCanon
        val hiddenSnap = hiddenFolders
        val sortSnap = sortMode
        val ascSnap = sortAscending
        val querySnap = filterQuery
        val dlSnap = downloadedVideos
        val bucketsSnap = folderBuckets
        val prevRows = adapter.currentRowsSnapshot()
        val prevShowFolder = adapter.currentShowFolderTag()

        renderJob = scope.launch {
            val model = withContext(Dispatchers.Default) {
                val hasFullPerm = LocalVideoScanner.hasAllFilesAccess(context)
                var effectiveMode = modeSnap
                var effectiveFolder = folderSnap

                var activeBucket: VideoFolderBucket? = null
                if (effectiveMode == MODE_SINGLE_FOLDER) {
                    activeBucket = bucketsSnap.firstOrNull {
                        it.canonicalPath == effectiveFolder && it.canonicalPath !in hiddenSnap
                    }
                    if (activeBucket == null) {
                        effectiveMode = MODE_ALL_ENABLED
                        effectiveFolder = ""
                    }
                }

                val now = System.currentTimeMillis()
                val freeBytes = if (cachedFreeBytes >= 0L && now - cachedFreeBytesAtMs < 8_000L && effectiveMode != MODE_SINGLE_FOLDER) {
                    cachedFreeBytes
                } else {
                    val statPath = if (effectiveMode == MODE_SINGLE_FOLDER && effectiveFolder.isNotBlank()) {
                        effectiveFolder
                    } else {
                        Environment.getExternalStorageDirectory().path
                    }
                    val b = try {
                        StatFs(statPath).availableBytes
                    } catch (_: Exception) {
                        0L
                    }
                    if (effectiveMode != MODE_SINGLE_FOLDER) {
                        cachedFreeBytes = b
                        cachedFreeBytesAtMs = now
                    }
                    b
                }

                val q = querySnap.lowercase(Locale.ROOT)
                val showFolderTag: Boolean
                val headerTitle: String
                val emptyText: String
                val summaryText: String
                val rawSource: List<LocalVideoItem>

                when (effectiveMode) {
                    MODE_DOWNLOADED -> {
                        showFolderTag = false
                        headerTitle = tr("FastVideo 下载", "FastVideo Downloads")
                        rawSource = if (q.isEmpty()) dlSnap else dlSnap.filter { it.name.lowercase(Locale.ROOT).contains(q) }
                        emptyText = if (q.isNotEmpty()) {
                            tr("未找到匹配「$querySnap」的视频", "No videos matching \"$querySnap\"")
                        } else {
                            tr("FastVideo 下载目录暂无视频\n点击搜索框右侧目录图标可切换查看全机与外接 U 盘视频", "No downloaded videos yet\nTap the folder icon on the right to view all device & USB videos")
                        }
                        val totalBytes = dlSnap.sumOf { it.sizeBytes }
                        summaryText = tr(
                            "共 ${dlSnap.size} 部 (${StoragePaths.formatBytes(totalBytes)}) · 剩余 ${StoragePaths.formatBytes(freeBytes)}",
                            "${dlSnap.size} videos (${StoragePaths.formatBytes(totalBytes)}) · Free ${StoragePaths.formatBytes(freeBytes)}"
                        )
                    }

                    MODE_SINGLE_FOLDER -> {
                        val bkt = activeBucket!!
                        showFolderTag = false
                        headerTitle = bkt.folderName
                        rawSource = if (q.isEmpty()) bkt.videos else bkt.videos.filter { it.name.lowercase(Locale.ROOT).contains(q) }
                        emptyText = if (q.isNotEmpty()) {
                            tr("该目录下未找到匹配视频", "No matching videos in this folder")
                        } else {
                            tr("该目录暂无视频", "No videos in this folder")
                        }
                        summaryText = tr(
                            "共 ${bkt.videos.size} 部 (${StoragePaths.formatBytes(bkt.totalBytes)}) · 剩余 ${StoragePaths.formatBytes(freeBytes)}",
                            "${bkt.videos.size} videos (${StoragePaths.formatBytes(bkt.totalBytes)}) · Free ${StoragePaths.formatBytes(freeBytes)}"
                        )
                    }

                    else -> {
                        showFolderTag = true
                        headerTitle = tr("所有视频", "All Videos")
                        val enabledBuckets = bucketsSnap.filter { it.canonicalPath !in hiddenSnap }
                        val enabledCount = enabledBuckets.sumOf { it.videos.size }
                        val enabledRaw = ArrayList<LocalVideoItem>(enabledCount)
                        var totalBytes = 0L
                        for (b in enabledBuckets) {
                            enabledRaw.addAll(b.videos)
                            totalBytes += b.totalBytes
                        }
                        rawSource = if (q.isEmpty()) {
                            enabledRaw
                        } else {
                            enabledRaw.filter {
                                it.name.lowercase(Locale.ROOT).contains(q) || it.folderLabel.lowercase(Locale.ROOT).contains(q)
                            }
                        }
                        emptyText = when {
                            q.isNotEmpty() -> tr("未找到匹配「$querySnap」的视频", "No videos matching \"$querySnap\"")
                            bucketsSnap.isNotEmpty() && enabledBuckets.isEmpty() ->
                                tr("所有目录均已被隐藏\n点击搜索框右侧目录按钮可重新勾选要显示的文件夹", "All folders are hidden\nTap the folder filter icon to re-enable folders")
                            else -> tr("设备中暂无可播放的视频文件", "No playable video files on device")
                        }
                        summaryText = tr(
                            "共 ${enabledRaw.size} 部 (${StoragePaths.formatBytes(totalBytes)}) · 剩余 ${StoragePaths.formatBytes(freeBytes)}",
                            "${enabledRaw.size} videos (${StoragePaths.formatBytes(totalBytes)}) · Free ${StoragePaths.formatBytes(freeBytes)}"
                        )
                    }
                }

                val sorted = sortVideosFast(rawSource, sortSnap, ascSnap)
                val newRows = ArrayList<VideoRowSnapshot>(sorted.size)
                for (v in sorted) {
                    val p = v.file.absolutePath
                    val cachedMeta = DownloadRepository.getCachedVideoMeta(p, v.sizeBytes)
                    val durMs = cachedMeta?.durationMs?.takeIf { it > 0L }
                        ?: durationCache[p]?.takeIf { it > 0L }
                        ?: v.durationMs
                    val res = cachedMeta?.resolution?.takeIf { it.isNotBlank() } ?: v.resolution
                    val resumeSec = DownloadRepository.getResumePosition(p) / 1000L
                    newRows.add(
                        VideoRowSnapshot(
                            item = v,
                            path = p,
                            sizeBytes = v.sizeBytes,
                            lastModified = v.lastModified,
                            resumeSec = if (resumeSec >= 5L) resumeSec else 0L,
                            durationSec = if (durMs > 0L) durMs / 1000L else -1L,
                            resolution = res,
                            folderLabel = v.folderLabel
                        )
                    )
                }

                val identical = !forceMetaRefresh &&
                    prevShowFolder == showFolderTag &&
                    prevRows.size == newRows.size &&
                    prevRows.indices.all { i ->
                        val a = prevRows[i]
                        val b = newRows[i]
                        a.path == b.path &&
                            a.sizeBytes == b.sizeBytes &&
                            a.lastModified == b.lastModified &&
                            a.resumeSec == b.resumeSec &&
                            a.durationSec == b.durationSec &&
                            a.resolution == b.resolution &&
                            (!showFolderTag || a.folderLabel == b.folderLabel)
                    }

                val diff = if (identical) {
                    null
                } else {
                    DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                        override fun getOldListSize(): Int = prevRows.size
                        override fun getNewListSize(): Int = newRows.size

                        override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                            return prevRows[oldItemPosition].path == newRows[newItemPosition].path
                        }

                        override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                            if (forceMetaRefresh || prevShowFolder != showFolderTag) return false
                            val a = prevRows[oldItemPosition]
                            val b = newRows[newItemPosition]
                            return a.sizeBytes == b.sizeBytes &&
                                a.lastModified == b.lastModified &&
                                a.resumeSec == b.resumeSec &&
                                a.durationSec == b.durationSec &&
                                a.resolution == b.resolution &&
                                (!showFolderTag || a.folderLabel == b.folderLabel) &&
                                a.item.name == b.item.name
                        }

                        override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any? {
                            val a = prevRows[oldItemPosition]
                            val b = newRows[newItemPosition]
                            if (a.sizeBytes == b.sizeBytes && a.lastModified == b.lastModified) {
                                return PAYLOAD_META_ONLY
                            }
                            return null
                        }
                    }, false)
                }

                ComputedUiModel(
                    resolvedMode = effectiveMode,
                    resolvedFolderCanon = effectiveFolder,
                    headerTitle = headerTitle,
                    summaryText = summaryText,
                    emptyText = emptyText,
                    showPermBanner = (effectiveMode != MODE_DOWNLOADED && !hasFullPerm),
                    showFolderTag = showFolderTag,
                    rows = newRows,
                    diffResult = diff
                )
            }

            if (model.resolvedMode != currentMode || model.resolvedFolderCanon != selectedFolderCanon) {
                currentMode = model.resolvedMode
                selectedFolderCanon = model.resolvedFolderCanon
                DownloadRepository.setVideoLibraryMode(currentMode, selectedFolderCanon)
                syncScopeFilterButtonUi()
            }

            permBanner.visibility = if (model.showPermBanner) View.VISIBLE else View.GONE
            tvHeaderTitle.text = model.headerTitle
            tvSummary.text = model.summaryText
            emptyView.text = model.emptyText
            emptyView.visibility = if (model.rows.isEmpty()) View.VISIBLE else View.GONE
            hasRenderedOnce = true

            if (model.diffResult != null) {
                adapter.applyDiff(model.rows, model.showFolderTag, model.diffResult)
            }
            if (scrollToTop && model.rows.isNotEmpty()) {
                rv.scrollToPosition(0)
            }
        }
    }

    private fun sortVideosFast(
        input: List<LocalVideoItem>,
        mode: SortMode,
        ascending: Boolean
    ): List<LocalVideoItem> {
        if (input.size <= 1) return input
        return when (mode) {
            SortMode.NEWEST -> if (ascending) input.sortedBy { it.lastModified } else input.sortedByDescending { it.lastModified }
            SortMode.LARGEST -> if (ascending) input.sortedBy { it.sizeBytes } else input.sortedByDescending { it.sizeBytes }
            SortMode.NAME -> input.sortedWith { a, b ->
                val cmp = LocalVideoScanner.compareNaturalNames(a.name, b.name)
                if (ascending) cmp else -cmp
            }
        }
    }

    private fun launchVideoWithCurrentScope(item: LocalVideoItem) {
        when (currentMode) {
            MODE_DOWNLOADED -> {
                PlayerActivity.launchLocal(
                    context = context,
                    file = item.file,
                    playlistMode = PlayerActivity.PLAYLIST_MODE_DOWNLOADED
                )
            }
            MODE_SINGLE_FOLDER -> {
                PlayerActivity.launchLocal(
                    context = context,
                    file = item.file,
                    playlistMode = PlayerActivity.PLAYLIST_MODE_FOLDER,
                    playlistFolder = item.file.parentFile?.absolutePath
                )
            }
            else -> {
                PlayerActivity.launchLocal(
                    context = context,
                    file = item.file,
                    playlistMode = PlayerActivity.PLAYLIST_MODE_FOLDER,
                    playlistFolder = item.file.parentFile?.absolutePath
                )
            }
        }
    }

    private inner class VideoAdapter : RecyclerView.Adapter<VideoVH>() {
        private var rows: MutableList<VideoRowSnapshot> = ArrayList()
        private var showFolder: Boolean = false

        fun currentRowsSnapshot(): List<VideoRowSnapshot> = ArrayList(rows)
        fun currentShowFolderTag(): Boolean = showFolder

        fun applyDiff(
            newRows: List<VideoRowSnapshot>,
            showFolderTag: Boolean,
            diffResult: DiffUtil.DiffResult
        ) {
            rows = ArrayList(newRows)
            showFolder = showFolderTag
            diffResult.dispatchUpdatesTo(this)
        }

        /**
         * O(N) in-memory check (no IO!) when returning from PlayerActivity or re-selecting tab:
         * updates ONLY the specific item whose watched resume position changed, zero thumbnail rebind!
         */
        fun refreshResumePositionsIfChanged() {
            for (i in rows.indices) {
                val old = rows[i]
                val rawSec = DownloadRepository.getResumePosition(old.path) / 1000L
                val normSec = if (rawSec >= 5L) rawSec else 0L
                if (normSec != old.resumeSec) {
                    rows[i] = old.copy(resumeSec = normSec)
                    notifyItemChanged(i, PAYLOAD_META_ONLY)
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoVH {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.parseColor("#ECEFF3"))
                }
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            }
            return VideoVH(row)
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: VideoVH, position: Int) {
            holder.bind(rows[position], showFolder, metaOnly = false)
        }

        override fun onBindViewHolder(holder: VideoVH, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_META_ONLY }) {
                holder.bind(rows[position], showFolder, metaOnly = true)
            } else {
                holder.bind(rows[position], showFolder, metaOnly = false)
            }
        }
    }

    private inner class VideoVH(val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        private val ivThumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.parseColor("#1E2228"))
        }
        private val resBadgeBg = GradientDrawable().apply {
            cornerRadius = dp(4).toFloat()
        }
        private val tvResBadge = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.6f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(dp(5), dp(2), dp(5), dp(2))
            background = resBadgeBg
            visibility = View.GONE
        }
        private val tvDurBadge = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(dp(5), dp(1), dp(5), dp(1))
            background = GradientDrawable().apply {
                setColor(0xAA000000.toInt())
                cornerRadius = dp(4).toFloat()
            }
            visibility = View.GONE
        }
        private val tvName = TextView(context).apply {
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val tvMeta = TextView(context).apply {
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        private val btnMore = TextView(context).apply {
            text = "⋮"
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(10), dp(6), dp(6), dp(6))
        }
        private var boundPath: String = ""
        private var thumbJob: Job? = null

        init {
            val thumbWrap = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1E2228"))
                    cornerRadius = dp(8).toFloat()
                }
                clipToOutline = true
            }
            thumbWrap.addView(ivThumb, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            thumbWrap.addView(
                tvResBadge,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    leftMargin = dp(5)
                    topMargin = dp(5)
                }
            )
            thumbWrap.addView(
                tvDurBadge,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    rightMargin = dp(5)
                    bottomMargin = dp(5)
                }
            )

            val infoCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(6), 0)
            }
            infoCol.addView(tvName)
            infoCol.addView(tvMeta)

            row.addView(thumbWrap, LinearLayout.LayoutParams(dp(132), dp(76)))
            row.addView(infoCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(btnMore)
        }

        fun bind(snap: VideoRowSnapshot, showFolderTag: Boolean, metaOnly: Boolean) {
            val item = snap.item
            val path = snap.path
            val samePath = (boundPath == path)
            boundPath = path

            tvName.text = item.name
            val resumeText = if (snap.resumeSec >= 5L) {
                tr(" · 上次看到 ${StoragePaths.formatDurationSec(snap.resumeSec)}", " · Watched ${StoragePaths.formatDurationSec(snap.resumeSec)}")
            } else ""
            val folderPart = if (showFolderTag && snap.folderLabel.isNotBlank()) {
                " · ${snap.folderLabel}"
            } else ""
            val extLabel = item.file.name.substringAfterLast('.', "").uppercase(Locale.ROOT)
            tvMeta.text = "${StoragePaths.formatBytes(snap.sizeBytes)} · $extLabel$folderPart$resumeText"

            val cachedMeta = DownloadRepository.getCachedVideoMeta(path, snap.sizeBytes)
            val cachedDur = cachedMeta?.durationMs?.takeIf { it > 0L }
                ?: durationCache[path]?.takeIf { it > 0L }
                ?: item.durationMs
            val resLabel = cachedMeta?.resolution?.takeIf { it.isNotBlank() } ?: snap.resolution

            bindResolutionBadge(resLabel)
            if (cachedDur > 0L) {
                tvDurBadge.text = StoragePaths.formatDurationSec(cachedDur / 1000L)
                tvDurBadge.visibility = View.VISIBLE
            } else {
                tvDurBadge.visibility = View.GONE
            }

            row.setOnClickListener {
                launchVideoWithCurrentScope(item)
            }
            btnMore.setOnClickListener {
                showVideoMenu(item, btnMore)
            }

            if (metaOnly && samePath) {
                return
            }

            val cachedBmp = memCache.get(path)
            val hasFullMeta = cachedMeta != null && (cachedMeta.durationMs > 0L || cachedMeta.resolution.isNotBlank())
            val alreadyProbed = cachedDur > 0L || hasFullMeta || path in probedZeroDurPaths
            thumbJob?.cancel()
            thumbJob = null
            if (cachedBmp != null && alreadyProbed) {
                ivThumb.setImageBitmap(cachedBmp)
            } else {
                if (cachedBmp != null) {
                    ivThumb.setImageBitmap(cachedBmp)
                } else if (!samePath) {
                    ivThumb.setImageDrawable(null)
                }
                thumbJob = decodeThumbnailForView(item, path) { bmp, durMs, decodedRes ->
                    if (boundPath == path) {
                        if (bmp != null) ivThumb.setImageBitmap(bmp)
                        bindResolutionBadge(item.resolution.ifBlank { decodedRes })
                        if (durMs > 0L) {
                            tvDurBadge.text = StoragePaths.formatDurationSec(durMs / 1000L)
                            tvDurBadge.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }

        private fun bindResolutionBadge(res: String) {
            if (res.isBlank()) {
                tvResBadge.visibility = View.GONE
                return
            }
            tvResBadge.text = res
            val strokePx = dp(1).coerceAtLeast(1)
            val (textColor, fillColor, strokeColor) = when (res) {
                "4K", "2K" -> Triple(0xFFFFD166.toInt(), 0xCC0D1117.toInt(), 0x55FFD166)
                "1080P" -> Triple(0xFF38F29B.toInt(), 0xCC0B1411.toInt(), 0x5022E58A)
                else -> Triple(0xFFE6ECF2.toInt(), 0xC80E1318.toInt(), 0x36FFFFFF)
            }
            tvResBadge.setTextColor(textColor)
            resBadgeBg.setColor(fillColor)
            resBadgeBg.setStroke(strokePx, strokeColor)
            tvResBadge.visibility = View.VISIBLE
        }
    }

    private fun decodeThumbnailForView(
        item: LocalVideoItem,
        path: String,
        onReady: (Bitmap?, Long, String) -> Unit
    ): Job {
        return scope.launch {
            val (bmp, durMs, resLabel) = withContext(Dispatchers.IO) {
                val cacheFile = File(thumbDir, "th_${path.hashCode()}_${item.sizeBytes}.jpg")
                val cachedMeta = DownloadRepository.getCachedVideoMeta(path, item.sizeBytes)
                var dur = cachedMeta?.durationMs?.takeIf { it > 0L }
                    ?: durationCache[path]?.takeIf { it > 0L }
                    ?: item.durationMs
                var res = cachedMeta?.resolution?.takeIf { it.isNotBlank() } ?: item.resolution
                var bitmap: Bitmap? = memCache.get(path) ?: if (cacheFile.exists()) {
                    BitmapFactory.decodeFile(cacheFile.absolutePath)
                } else null

                val hasFullMeta = cachedMeta != null && (cachedMeta.durationMs > 0L || cachedMeta.resolution.isNotBlank())
                var probedLandscape: Boolean? = cachedMeta?.isLandscape
                if (bitmap == null || (dur <= 0L && !hasFullMeta)) {
                    metaDecodeSemaphore.withPermit {
                        val mmr = MediaMetadataRetriever()
                        try {
                            mmr.setDataSource(path)
                            if (dur <= 0L) {
                                dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                            }
                            var vw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                            var vh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                            val vrot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                            val rotNorm = ((vrot % 360) + 360) % 360
                            val swapAxes = (rotNorm == 90 || rotNorm == 270)
                            if ( bitmap == null || vw <= 0 || vh <= 0) {
                                val frameAt = if (dur > 20_000L) 10_000_000L else 1_000_000L
                                val dispW0 = if (swapAxes) vh else vw
                                val dispH0 = if (swapAxes) vw else vh
                                val targetW = 320
                                val targetH = if (dispW0 > 0 && dispH0 > 0) {
                                    ((dispH0.toFloat() / dispW0) * targetW).toInt().coerceAtLeast(180)
                                } else 180
                                val scaled = if (dispW0 > 0 && dispH0 > 0) {
                                    mmr.getScaledFrameAtTime(frameAt, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetW, targetH)
                                } else {
                                    val raw = mmr.getFrameAtTime(frameAt, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                                    if (raw != null) {
                                        vw = raw.width
                                        vh = raw.height
                                        val h2 = ((vh.toFloat() / vw.coerceAtLeast(1)) * targetW).toInt().coerceAtLeast(180)
                                        val s = Bitmap.createScaledBitmap(raw, targetW, h2, true)
                                        if (s !== raw) raw.recycle()
                                        s
                                    } else null
                                }
                                if (scaled != null && bitmap == null) {
                                    bitmap = scaled
                                    FileOutputStream(cacheFile).use { fos ->
                                        scaled.compress(Bitmap.CompressFormat.JPEG, 78, fos)
                                    }
                                }
                            }
                            val dispW = if (swapAxes) vh else vw
                            val dispH = if (swapAxes) vw else vh
                            if (dispW > 0 && dispH > 0) {
                                probedLandscape = dispW > dispH
                            }
                            val computedRes = StoragePaths.resolutionLabelOf(vw, vh)
                            if (computedRes.isNotBlank()) {
                                res = computedRes
                            }
                        } catch (_: Exception) {
                        } finally {
                            try { mmr.release() } catch (_: Exception) {}
                        }
                    }
                }
                if (res.isBlank()) {
                    res = StoragePaths.guessResolutionFromName(item.name)
                }
                bitmap?.prepareToDraw()
                DownloadRepository.putCachedVideoMeta(path, item.sizeBytes, dur.coerceAtLeast(0L), res, probedLandscape)
                Triple(bitmap, dur, res)
            }
            if (bmp != null) memCache.put(path, bmp)
            if (durMs > 0L) {
                durationCache[path] = durMs
            } else {
                probedZeroDurPaths.add(path)
            }
            item.durationMs = durMs
            if (resLabel.isNotBlank()) item.resolution = resLabel
            onReady(bmp, durMs, resLabel)
        }
    }

    private fun showVideoMenu(item: LocalVideoItem, anchorView: View) {
        BrowserSheets.showVideoItemActionsPopover(
            context = context,
            anchorView = anchorView,
            videoName = item.name,
            fileDisplayName = item.file.name,
            fileSizeLabel = StoragePaths.formatBytes(item.sizeBytes),
            onPlay = {
                launchVideoWithCurrentScope(item)
            },
            onRename = { rawName ->
                val newBase = StoragePaths.sanitizeFileName(rawName)
                val dest = File(item.file.parentFile, "$newBase.${item.file.extension}")
                if (item.file.renameTo(dest)) {
                    scheduleIncrementalReconcile(forceExistenceVerify = true, bypassThrottle = true)
                } else {
                    Toast.makeText(context, tr("重命名失败", "Rename failed"), Toast.LENGTH_SHORT).show()
                }
            },
            onDelete = {
                val srt = File(item.file.parentFile, "${item.file.nameWithoutExtension}.srt")
                if (srt.exists()) srt.delete()
                if (item.file.delete()) {
                    Toast.makeText(context, tr("已删除并释放空间", "File deleted"), Toast.LENGTH_SHORT).show()
                    scheduleIncrementalReconcile(forceExistenceVerify = true, bypassThrottle = true)
                } else {
                    Toast.makeText(context, tr("删除失败，请检查所有文件管理权限", "Delete failed · Check storage permission"), Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    private fun createFolderFilterIconDrawable(color: Int): Drawable {
        val density = context.resources.displayMetrics.density
        fun dpF(v: Float) = v * density
        return object : Drawable() {
            private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(1.7f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                this.color = color
            }
            private val path = Path()

            override fun getIntrinsicWidth(): Int = (20 * density).toInt()
            override fun getIntrinsicHeight(): Int = (20 * density).toInt()

            override fun draw(canvas: Canvas) {
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                path.reset()
                path.moveTo(cx - dpF(6.8f), cy - dpF(5.2f))
                path.lineTo(cx - dpF(1.8f), cy - dpF(5.2f))
                path.lineTo(cx + dpF(0.2f), cy - dpF(3.2f))
                path.lineTo(cx + dpF(6.8f), cy - dpF(3.2f))
                path.lineTo(cx + dpF(6.8f), cy + dpF(5.4f))
                path.lineTo(cx - dpF(6.8f), cy + dpF(5.4f))
                path.close()
                canvas.drawPath(path, stroke)

                canvas.drawLine(cx - dpF(3.4f), cy + dpF(0.2f), cx + dpF(3.4f), cy + dpF(0.2f), stroke)
                canvas.drawLine(cx - dpF(3.4f), cy + dpF(2.8f), cx + dpF(1.4f), cy + dpF(2.8f), stroke)
            }

            override fun setAlpha(alpha: Int) {
                stroke.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                stroke.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun chipBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(5), dp(11), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E8F8F0"))
                cornerRadius = dp(14).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
