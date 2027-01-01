package com.jinbit.fastvideo.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Environment
import android.os.StatFs
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.download.DownloadService
import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.model.TaskStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.hypot

class DownloadsViewController(
    private val context: Context,
    scope: CoroutineScope,
    onSelectionChanged: () -> Unit,
    private val onOpenPageUrl: (String) -> Unit
) {
    val rootView: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#F5F7FA"))
    }

    private val tvHeaderTitle: TextView
    private val tvFreeSpace: TextView
    private val btnThreads: TextView
    private val emptyView: TextView
    private val rv: RecyclerView
    private val adapter = TaskAdapter()
    internal val selection: MultiSelectBar<DownloadTask>
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var cachedStorageText: String = ""
    private var lastStorageQueryAtMs: Long = 0L

    init {
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        tvHeaderTitle = TextView(context).apply {
            text = tr("高速下载管理", "Downloads")
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        }
        titleCol.addView(tvHeaderTitle)
        tvFreeSpace = TextView(context).apply {
            text = formatStorageLine()
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(tvFreeSpace)

        btnThreads = TextView(context).apply {
            val th = DownloadRepository.threadCount.value
            text = tr("⚡ $th 线程 ▾", "⚡ $th Threads ▾")
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E8F8F0"))
                cornerRadius = dp(16).toFloat()
            }
            setOnClickListener { showThreadDialog() }
        }

        topBar.addView(titleCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        topBar.addView(btnThreads)
        rootView.addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        selection = MultiSelectBar(
            context, library = false,
            keyOf = DownloadTask::id,
            summarize = ::selectedDownloads,
            onModeChanged = { enabled ->
                topBar.visibility = if (enabled) View.GONE else View.VISIBLE
                onSelectionChanged()
            },
            rebindRows = { adapter.notifyItemRangeChanged(0, adapter.itemCount) },
            confirm = ::confirmSelectedDownloads
        )
        rootView.addView(selection.header)

        val bodyFrame = FrameLayout(context)
        rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@DownloadsViewController.adapter
            itemAnimator = null
            setPadding(dp(12), dp(10), dp(12), dp(16))
            clipToPadding = false
        }
        emptyView = TextView(context).apply {
            text = tr("暂无下载任务\n在浏览器嗅探面板点击「下载」即可开始", "No download tasks\nTap Download in the browser sniff sheet to start")
            setTextColor(Color.parseColor("#8A9099"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(dp(24), 0, dp(24), 0)
        }
        bodyFrame.addView(rv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(emptyView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootView.addView(bodyFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        scope.launch {
            combine(DownloadRepository.tasks, DownloadRepository.queuedOrder) { list, qOrder ->
                list to qOrder
            }.collectLatest { (list, qOrder) ->
                adapter.submit(list, qOrder)
                selection.update(list)
                emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                tvFreeSpace.text = formatStorageLine()
            }
        }
        scope.launch {
            DownloadRepository.threadCount.collectLatest { c ->
                btnThreads.text = tr("⚡ $c 线程 ▾", "⚡ $c Threads ▾")
            }
        }
    }

    private fun confirmSelectedDownloads(anchor: View, tasks: List<DownloadTask>) {
        val info = selectedDownloads(tasks)
        fun remove(deleteFiles: Boolean) {
            selection.update(DownloadRepository.tasks.value)
            if (!selection.checkConfirmation(tasks, ::sameDownload)) return
            DownloadService.cancelBatch(context, tasks.map { it.id }, deleteFiles)
            selection.finish()
        }
        BrowserSheets.showDeleteDownloadTaskPopover(
            context = context,
            anchorView = anchor,
            taskTitle = tr(
                "已选 ${tasks.size} 项 · 已下载 ${info.sizeText}",
                "${tasks.size} selected · Downloaded ${info.sizeText}"
            ),
            onDeleteWithFile = { remove(true) },
            onRemoveRecordOnly = { remove(false) },
            unfinishedCount = info.unfinished
        )
    }

    fun refreshStorageLabel() {
        tvFreeSpace.text = formatStorageLine(force = true)
    }

    fun refreshLanguageTexts() {
        tvHeaderTitle.text = tr("高速下载管理", "Downloads")
        val c = DownloadRepository.threadCount.value
        btnThreads.text = tr("⚡ $c 线程 ▾", "⚡ $c Threads ▾")
        tvFreeSpace.text = formatStorageLine(force = true)
        emptyView.text = tr("暂无下载任务\n在浏览器嗅探面板点击「下载」即可开始", "No download tasks\nTap Download in the browser sniff sheet to start")
        adapter.notifyDataSetChanged()
    }

    private fun showThreadDialog() {
        BrowserSheets.showThreadPickerPopover(context, anchorView = btnThreads)
    }

    private fun formatStorageLine(force: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!force && cachedStorageText.isNotEmpty() && now - lastStorageQueryAtMs < 3_000L) {
            return cachedStorageText
        }
        return try {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            val free = StoragePaths.formatBytes(stat.availableBytes)
            tr("Download/FastVideo · 剩余 $free", "Download/FastVideo · Free $free").also {
                cachedStorageText = it
                lastStorageQueryAtMs = now
            }
        } catch (_: Exception) {
            "Download/FastVideo"
        }
    }

    private fun expectedCardTitleWidth(): Int {
        val listW = rv.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        return (listW - dp(12) * 2 - dp(14) * 2).coerceAtLeast(dp(120))
    }

    private inner class TaskAdapter : RecyclerView.Adapter<TaskViewHolder>() {
        private var items: List<DownloadTask> = emptyList()
        private var queuedRankById: Map<String, Int> = emptyMap()

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long {
            val s = items[position].id
            var h = -3750763034362895579L // 64-bit FNV-1a offset basis
            for (i in s.indices) {
                h = (h xor s[i].code.toLong()) * 1099511628211L
            }
            return h
        }

        fun submit(newItems: List<DownloadTask>, queuedOrder: List<String>) {
            items = newItems
            val rankMap = HashMap<String, Int>()
            queuedOrder.forEachIndexed { idx, id ->
                rankMap[id] = idx + 1
            }
            // Fallback rank for newly-inserted QUEUED tasks in the brief window before Service diff emits
            val unrankedQueued = newItems
                .filter { it.status == TaskStatus.QUEUED && !rankMap.containsKey(it.id) }
                .sortedBy { it.createdAt }
            var nextRank = rankMap.size + 1
            for (t in unrankedQueued) {
                rankMap[t.id] = nextRank++
            }
            queuedRankById = rankMap
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TaskViewHolder {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(14).toFloat()
                }
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            }
            return TaskViewHolder(card)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: TaskViewHolder, position: Int) {
            val task = items[position]
            holder.bind(task, queuedRank = queuedRankById[task.id] ?: 1)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class TaskViewHolder(val card: LinearLayout) : RecyclerView.ViewHolder(card) {
        private val tvTitle = TextView(context).apply {
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            setLineSpacing(dp(2).toFloat(), 1f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
        }
        private val tvStatus = TextView(context).apply {
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        private val btnPrimary = smallActionBtn("#18B368", Color.WHITE)
        private val indicator = SelectionIndicator(card, library = false)
        private val btnDelete = smallActionBtn("#F1F3F6", Color.parseColor("#D9383A")).apply {
            text = tr("删除", "Delete")
        }

        private var currentBaseTitle: String = ""
        private var currentRenderedPrefix: String = ""
        private var currentOriginUrl: String = ""
        private var lastLangEn: Boolean = I18n.isEnglish()
        private var suffixVisibleStart: Int = -1
        private var lastFormattedWidth: Int = 0
        private var trackingSuffixTap: Boolean = false
        private var downX: Float = 0f
        private var downY: Float = 0f

        init {
            card.addView(tvTitle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            card.addView(progressBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(8)
                bottomMargin = dp(6)
            })
            val bottomRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            bottomRow.addView(tvStatus, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            bottomRow.addView(btnPrimary)
            bottomRow.addView(btnDelete, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                leftMargin = dp(8)
            })
            bottomRow.addView(indicator)
            card.addView(bottomRow)

            tvTitle.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
                val w = right - left
                if (w > 0 && w != lastFormattedWidth) {
                    applyFormattedTitle(w)
                }
            }

            tvTitle.setOnTouchListener { v, event ->
                if (selection.active) return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (isTouchOnOriginSuffix(event.x, event.y)) {
                            trackingSuffixTap = true
                            downX = event.x
                            downY = event.y
                            renderSuffixSpan(pressed = true)
                            true
                        } else {
                            trackingSuffixTap = false
                            false
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (trackingSuffixTap) {
                            if (hypot(event.x - downX, event.y - downY) > touchSlop * 1.5f) {
                                trackingSuffixTap = false
                                renderSuffixSpan(pressed = false)
                            }
                            true
                        } else {
                            false
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (trackingSuffixTap) {
                            trackingSuffixTap = false
                            renderSuffixSpan(pressed = false)
                            val heldMs = event.eventTime - event.downTime
                            if (heldMs >= ViewConfiguration.getLongPressTimeout()) {
                                card.performLongClick()
                            } else if (isTouchOnOriginSuffix(event.x, event.y)) {
                                v.playSoundEffect(SoundEffectConstants.CLICK)
                                val url = currentOriginUrl
                                if (url.isNotBlank()) {
                                    onOpenPageUrl(url)
                                }
                            }
                            true
                        } else {
                            false
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (trackingSuffixTap) {
                            trackingSuffixTap = false
                            renderSuffixSpan(pressed = false)
                        }
                        false
                    }
                    else -> trackingSuffixTap
                }
            }
        }

        private fun applyFormattedTitle(availWidth: Int) {
            lastFormattedWidth = availWidth
            if (currentOriginUrl.isBlank()) {
                suffixVisibleStart = -1
                currentRenderedPrefix = currentBaseTitle
                tvTitle.maxLines = 2
                tvTitle.ellipsize = TextUtils.TruncateAt.END
                tvTitle.text = currentBaseTitle
                return
            }

            val measureW = (availWidth - dp(2)).coerceAtLeast(dp(80))
            val fullCandidate = buildSuffixSpannable(currentBaseTitle, pressed = false)
            if (measureTitleLines(fullCandidate, measureW) <= 2) {
                currentRenderedPrefix = currentBaseTitle
                suffixVisibleStart = currentBaseTitle.length + 2
                tvTitle.ellipsize = null
                tvTitle.maxLines = 2
                tvTitle.text = fullCandidate
                return
            }

            var lo = 1
            var hi = currentBaseTitle.length
            var best = 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val prefix = currentBaseTitle.substring(0, mid).trimEnd() + "…"
                val candidate = buildSuffixSpannable(prefix, pressed = false)
                if (measureTitleLines(candidate, measureW) <= 2) {
                    best = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            val finalPrefix = currentBaseTitle.substring(0, best).trimEnd() + "…"
            currentRenderedPrefix = finalPrefix
            suffixVisibleStart = finalPrefix.length + 2
            tvTitle.ellipsize = null
            tvTitle.maxLines = 2
            tvTitle.text = buildSuffixSpannable(finalPrefix, pressed = false)
        }

        private fun renderSuffixSpan(pressed: Boolean) {
            if (currentOriginUrl.isBlank() || suffixVisibleStart < 0) return
            tvTitle.text = buildSuffixSpannable(currentRenderedPrefix, pressed = pressed)
        }

        private fun buildSuffixSpannable(prefix: String, pressed: Boolean): SpannableStringBuilder {
            // U+2060 WORD JOINER + U+00A0 NBSP keeps "来源 ›" / "Source ›" atomic so it never breaks across lines
            val suffix = tr("  来\u2060源\u00A0›", "  Source\u00A0›")
            val sb = SpannableStringBuilder(prefix)
            val start = sb.length
            sb.append(suffix)
            val end = sb.length
            val color = Color.parseColor(if (pressed) "#0F7A47" else "#18B368")
            sb.setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(AbsoluteSizeSpan(13, true), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return sb
        }

        private fun measureTitleLines(cs: CharSequence, widthPx: Int): Int {
            return StaticLayout.Builder.obtain(cs, 0, cs.length, tvTitle.paint, widthPx)
                .setIncludePad(tvTitle.includeFontPadding)
                .setLineSpacing(tvTitle.lineSpacingExtra, tvTitle.lineSpacingMultiplier)
                .build()
                .lineCount
        }

        private fun isTouchOnOriginSuffix(x: Float, y: Float): Boolean {
            if (currentOriginUrl.isBlank() || suffixVisibleStart < 0) return false
            val layout = tvTitle.layout ?: return false
            val textLen = tvTitle.text?.length ?: return false
            if (suffixVisibleStart >= textLen) return false
            val line = layout.getLineForOffset(suffixVisibleStart)
            val lx = x - tvTitle.totalPaddingLeft + tvTitle.scrollX
            val ly = y - tvTitle.totalPaddingTop + tvTitle.scrollY
            val top = layout.getLineTop(line) - dp(10)
            val bottom = layout.getLineBottom(line) + dp(10)
            if (ly < top || ly > bottom) return false
            val startX = layout.getPrimaryHorizontal(suffixVisibleStart) - dp(10)
            val endX = layout.getLineRight(line) + dp(16)
            return lx in startX..endX
        }

        private fun stylePrimaryButton(bgHex: String, textColor: Int, enabled: Boolean = true) {
            btnPrimary.isEnabled = enabled
            btnPrimary.isClickable = enabled
            btnPrimary.setTextColor(textColor)
            (btnPrimary.background as? GradientDrawable)?.setColor(Color.parseColor(bgHex))
                ?: run {
                    btnPrimary.background = GradientDrawable().apply {
                        setColor(Color.parseColor(bgHex))
                        cornerRadius = dp(8).toFloat()
                    }
                }
        }

        fun bind(task: DownloadTask, queuedRank: Int) {
            btnDelete.text = tr("删除", "Delete")
            val baseTitle = "[${task.resolutionLabel}] ${task.title}"
            val selecting = selection.active
            val originUrl = if (selecting) "" else task.effectivePageUrl
            if (selecting) trackingSuffixTap = false
            indicator.bind(selecting, selection.isChecked(task.id))
            btnPrimary.visibility = if (selecting) View.GONE else View.VISIBLE
            btnDelete.visibility = btnPrimary.visibility
            val targetW = tvTitle.width.takeIf { it > 0 } ?: expectedCardTitleWidth()
            val langEn = I18n.isEnglish()
            if (baseTitle != currentBaseTitle || originUrl != currentOriginUrl || targetW != lastFormattedWidth || langEn != lastLangEn) {
                currentBaseTitle = baseTitle
                currentOriginUrl = originUrl
                lastLangEn = langEn
                applyFormattedTitle(targetW)
            }
            progressBar.progress = task.progressPercent

            card.isLongClickable = true
            card.setOnLongClickListener {
                if (selection.active) return@setOnLongClickListener true
                val snapshot = DownloadRepository.tasks.value
                val activeDlCount = snapshot.count { it.status == TaskStatus.DOWNLOADING }
                val maxAllowed = DownloadRepository.maxConcurrentDownloads.value
                val canJumpQueue = task.status == TaskStatus.QUEUED ||
                    ((task.status == TaskStatus.PAUSED || task.status == TaskStatus.FAILED) && activeDlCount >= maxAllowed)
                val resumableCnt = snapshot.count { it.status == TaskStatus.PAUSED || it.status == TaskStatus.FAILED }
                val pausableCnt = snapshot.count { it.status == TaskStatus.DOWNLOADING || it.status == TaskStatus.QUEUED }

                BrowserSheets.showDownloadTaskActionsPopover(
                    context = context,
                    anchorView = tvTitle,
                    taskTitle = task.title,
                    originUrl = originUrl,
                    onSelect = { selection.begin(task.id, DownloadRepository.tasks.value) },
                    onOpenOrigin = {
                        if (originUrl.isNotBlank()) onOpenPageUrl(originUrl)
                    },
                    onPrioritize = if (canJumpQueue) {
                        {
                            DownloadService.prioritizeById(context, task.id)
                            Toast.makeText(
                                context,
                                tr("已插队优先下载", "Prioritized download"),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } else null,
                    resumableCount = resumableCnt,
                    onResumeAll = {
                        DownloadService.resumeAll(context)
                        Toast.makeText(
                            context,
                            tr("已恢复 $resumableCnt 个任务至下载队列", "Resumed $resumableCnt tasks"),
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    pausableCount = pausableCnt,
                    onPauseAll = {
                        DownloadService.pauseAll(context)
                        Toast.makeText(
                            context,
                            tr("已暂停全部 $pausableCnt 个下载与排队任务", "Paused all $pausableCnt tasks"),
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    onDeleteWithFile = {
                        DownloadService.cancel(context, task.id, deleteFile = true)
                    },
                    onRemoveRecordOnly = {
                        DownloadService.cancel(context, task.id, deleteFile = false)
                    }
                )
                true
            }

            when (task.status) {
                TaskStatus.QUEUED -> {
                    val hasProgress = task.completedSegments > 0 || task.downloadedBytes > 0L
                    if (hasProgress) {
                        val segStr = when {
                            task.totalSegments > 0 ->
                                tr("已存 ${task.completedSegments}/${task.totalSegments}片 · ", "Saved ${task.completedSegments}/${task.totalSegments} · ")
                            task.downloadedBytes > 0L ->
                                tr("已存 ${StoragePaths.formatBytes(task.downloadedBytes)} · ", "Saved ${StoragePaths.formatBytes(task.downloadedBytes)} · ")
                            else -> ""
                        }
                        tvStatus.text = tr(
                            "${task.progressPercent}% · ${segStr}排队等待中 (#$queuedRank)",
                            "${task.progressPercent}% · ${segStr}Queued (#$queuedRank)"
                        )
                    } else {
                        tvStatus.text = tr(
                            "排队等待中 (#$queuedRank) · 前序任务完成后自动开始",
                            "Queued (#$queuedRank) · Waiting for free slot"
                        )
                    }
                    tvStatus.setTextColor(Color.parseColor("#0284C7"))
                    stylePrimaryButton("#18B368", Color.WHITE, enabled = true)
                    btnPrimary.text = tr("暂停", "Pause")
                    btnPrimary.setOnClickListener { DownloadService.pause(context, task.id) }
                    card.setOnClickListener(null)
                    card.isClickable = false
                }
                TaskStatus.DOWNLOADING -> {
                    val segStr = if (task.totalSegments > 0) {
                        tr("${task.completedSegments}/${task.totalSegments}片 · ", "${task.completedSegments}/${task.totalSegments} · ")
                    } else ""
                    val dlStr = if (task.downloadedBytes > 0L) StoragePaths.formatBytes(task.downloadedBytes) + " · " else ""
                    if (task.statusHint.isNotBlank()) {
                        tvStatus.text = "${task.progressPercent}% · $segStr${task.statusHint}"
                        tvStatus.setTextColor(
                            if (task.statusHint.startsWith("触发") ||
                                task.statusHint.startsWith("连接受限") ||
                                task.statusHint.startsWith("Rate") ||
                                task.statusHint.startsWith("Throttled")
                            ) {
                                Color.parseColor("#E08A1E")
                            } else {
                                Color.parseColor("#18B368")
                            }
                        )
                    } else {
                        val spd = if (task.speedBytesPerSec > 0L) {
                            StoragePaths.formatBytes(task.speedBytesPerSec) + "/s"
                        } else {
                            tr("连接续传中...", "Connecting...")
                        }
                        tvStatus.text = "${task.progressPercent}% · $segStr$dlStr$spd"
                        tvStatus.setTextColor(Color.parseColor("#18B368"))
                    }
                    stylePrimaryButton("#18B368", Color.WHITE, enabled = true)
                    btnPrimary.text = tr("暂停", "Pause")
                    btnPrimary.setOnClickListener { DownloadService.pause(context, task.id) }
                    card.setOnClickListener(null)
                    card.isClickable = false
                }
                TaskStatus.MUXING -> {
                    val segStr = if (task.totalSegments > 0) {
                        tr("${task.completedSegments}/${task.totalSegments}片 · ", "${task.completedSegments}/${task.totalSegments} · ")
                    } else ""
                    val hint = task.statusHint.ifBlank { tr("混流封装 MP4 中...", "Muxing MP4...") }
                    tvStatus.text = "${task.progressPercent}% · $segStr$hint"
                    tvStatus.setTextColor(Color.parseColor("#18B368"))
                    btnPrimary.setOnClickListener(null)
                    stylePrimaryButton("#E2E8F0", Color.parseColor("#64748B"), enabled = false)
                    btnPrimary.text = tr("封装中", "Muxing")
                    card.setOnClickListener(null)
                    card.isClickable = false
                }
                TaskStatus.PAUSED -> {
                    val segStr = if (task.totalSegments > 0) {
                        tr("${task.completedSegments}/${task.totalSegments}片 · ", "${task.completedSegments}/${task.totalSegments} · ")
                    } else ""
                    tvStatus.text = tr(
                        "已暂停 (${task.progressPercent}%) · ${segStr}已存 ${StoragePaths.formatBytes(task.downloadedBytes)}",
                        "Paused (${task.progressPercent}%) · ${segStr}${StoragePaths.formatBytes(task.downloadedBytes)}"
                    )
                    tvStatus.setTextColor(Color.parseColor("#E08A1E"))
                    stylePrimaryButton("#18B368", Color.WHITE, enabled = true)
                    btnPrimary.text = tr("继续", "Resume")
                    btnPrimary.setOnClickListener { DownloadService.resumeById(context, task.id) }
                    card.setOnClickListener(null)
                    card.isClickable = false
                }
                TaskStatus.FAILED -> {
                    val hasProgress = task.completedSegments > 0 || task.downloadedBytes > 0L
                    if (hasProgress) {
                        val saved = if (task.totalSegments > 0) {
                            tr("已存 ${task.completedSegments}/${task.totalSegments}片", "Saved ${task.completedSegments}/${task.totalSegments}")
                        } else {
                            tr("已存 ${StoragePaths.formatBytes(task.downloadedBytes)}", "Saved ${StoragePaths.formatBytes(task.downloadedBytes)}")
                        }
                        tvStatus.text = "$saved · ${task.errorMessage.take(28)}"
                        btnPrimary.text = tr("继续", "Resume")
                    } else {
                        tvStatus.text = tr("失败: ${task.errorMessage.take(36)}", "Failed: ${task.errorMessage.take(36)}")
                        btnPrimary.text = tr("重试", "Retry")
                    }
                    tvStatus.setTextColor(Color.parseColor("#D9383A"))
                    stylePrimaryButton("#18B368", Color.WHITE, enabled = true)
                    btnPrimary.setOnClickListener { DownloadService.resumeById(context, task.id) }
                    card.setOnClickListener(null)
                    card.isClickable = false
                }
                TaskStatus.COMPLETED -> {
                    val f = File(task.targetPath)
                    val sz = StoragePaths.formatBytes(if (f.exists()) f.length() else task.downloadedBytes)
                    tvStatus.text = tr("✓ 已完成 · $sz", "✓ Done · $sz")
                    tvStatus.setTextColor(Color.parseColor("#18B368"))
                    stylePrimaryButton("#18B368", Color.WHITE, enabled = true)
                    btnPrimary.text = tr("▶ 播放", "▶ Play")
                    val playAction = View.OnClickListener {
                        if (f.exists()) {
                            PlayerActivity.launchLocal(context, f)
                        } else {
                            Toast.makeText(context, tr("本地文件已被移动或删除", "File was moved or deleted"), Toast.LENGTH_SHORT).show()
                        }
                    }
                    btnPrimary.setOnClickListener(playAction)
                    card.setOnClickListener(playAction)
                }
            }

            if (selecting) {
                card.setOnClickListener { selection.toggle(task.id) }
                return
            }
            btnDelete.setOnClickListener {
                BrowserSheets.showDeleteDownloadTaskPopover(
                    context = context,
                    anchorView = btnDelete,
                    taskTitle = task.title,
                    onDeleteWithFile = {
                        DownloadService.cancel(context, task.id, deleteFile = true)
                    },
                    onRemoveRecordOnly = {
                        DownloadService.cancel(context, task.id, deleteFile = false)
                    }
                )
            }
        }
    }

    private fun smallActionBtn(bgHex: String, textColor: Int): TextView {
        return TextView(context).apply {
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(8).toFloat()
            }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
