package com.jinbit.fastvideo.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.jinbit.fastvideo.R
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.download.DownloadService
import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.model.MediaVariant
import com.jinbit.fastvideo.model.SniffedMediaGroup
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.net.HttpClients
import com.jinbit.fastvideo.sniffer.HlsSniffer
import com.jinbit.fastvideo.subtitle.SubtitleDownloader
import com.jinbit.fastvideo.subtitle.SubtitleTrackSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.UUID

class SniffBottomSheet(
    private val context: Context,
    private val groupsProvider: () -> List<SniffedMediaGroup>,
    private val onBeforePlay: () -> Unit,
    private val onDownloadEnqueued: () -> Unit,
    private val onRenameGroup: (String, String) -> Unit = { _, _ -> },
    private val onDismissed: (SniffBottomSheet) -> Unit = {},
    private val isEncryptedPageProvider: () -> Boolean = { false }
) {
    private var dialog: BottomSheetDialog? = null
    private var rootContainer: LinearLayout? = null
    private var groupIndex: Int = 0
    private var selectedGroupId: String? = null
    private var userManuallySelectedGroup: Boolean = false
    private var selectedVariantIndex: Int = 0
    // -1 = embed ALL detected subtitle tracks (default); -2 = do NOT download subtitles; >= 0 = embed single track index
    private val subtitleChoiceByGroupId = HashMap<String, Int>()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun show() {
        if (!context.isUiContextAlive()) {
            uiScope.cancel()
            onDismissed(this)
            return
        }
        val groups = groupsProvider()
        if (groups.isEmpty()) {
            val msg = if (isEncryptedPageProvider()) {
                tr("当前视频受站点加密保护，暂不支持嗅探下载", "This video is encrypted by the site and cannot be downloaded")
            } else {
                tr("当前页面暂未嗅探到视频，请先点击网页播放按钮触发加载", "No video detected yet · Tap play on the webpage first")
            }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            uiScope.cancel()
            onDismissed(this)
            return
        }
        groupIndex = 0
        selectedGroupId = groups[0].id
        userManuallySelectedGroup = false
        selectedVariantIndex = defaultVariantIndex(groups[0])

        val sheetDialog = BottomSheetDialog(context, R.style.SniffBottomSheetDialog)
        dialog = sheetDialog
        val lifecycleOwner = (context.findHostActivity() as? LifecycleOwner) ?: (context as? LifecycleOwner)
        val destroyObserver = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                dismissQuietly()
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(destroyObserver)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_sniff_sheet)
            setPadding(0, dp(14), 0, dp(18))
        }
        rootContainer = container

        ViewCompat.setOnApplyWindowInsetsListener(container) { v, insets ->
            val navBottom = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(0, dp(14), 0, maxOf(navBottom + dp(8), dp(18)))
            insets
        }

        renderInto(container)
        sheetDialog.setContentView(container)
        sheetDialog.setOnDismissListener {
            lifecycleOwner?.lifecycle?.removeObserver(destroyObserver)
            uiScope.cancel()
            rootContainer = null
            onDismissed(this)
        }
        sheetDialog.setOnShowListener {
            sheetDialog.window?.navigationBarColor = Color.WHITE
            val bottomSheet = sheetDialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            if (bottomSheet != null) {
                bottomSheet.setBackgroundColor(Color.TRANSPARENT)
                BottomSheetBehavior.from(bottomSheet).state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
        if (context.isUiContextAlive()) {
            runCatching { sheetDialog.show() }
        } else {
            lifecycleOwner?.lifecycle?.removeObserver(destroyObserver)
            uiScope.cancel()
            onDismissed(this)
        }
    }

    fun dismissQuietly() {
        try {
            if (dialog?.isShowing == true) {
                dialog?.dismiss()
            }
        } catch (_: Exception) {
        }
    }

    fun onGroupsUpdated() {
        val d = dialog ?: return
        val container = rootContainer ?: return
        if (!d.isShowing) return
        val groups = groupsProvider()
        if (groups.isEmpty()) {
            d.dismiss()
            return
        }
        if (!userManuallySelectedGroup) {
            if (groups[0].id != selectedGroupId) {
                groupIndex = 0
                selectedGroupId = groups[0].id
                selectedVariantIndex = defaultVariantIndex(groups[0])
            } else {
                groupIndex = 0
            }
        } else {
            val idx = groups.indexOfFirst { it.id == selectedGroupId }
            if (idx >= 0) {
                groupIndex = idx
            } else {
                userManuallySelectedGroup = false
                groupIndex = 0
                selectedGroupId = groups[0].id
                selectedVariantIndex = defaultVariantIndex(groups[0])
            }
        }
        renderInto(container)
    }

    private fun defaultVariantIndex(group: SniffedMediaGroup): Int {
        if (group.variants.isEmpty()) return 0
        val firstNotDl = group.variants.indexOfFirst {
            StoragePaths.findExistingDownloadedFile(group.displayTitle, it.label) == null
        }
        return if (firstNotDl >= 0) firstNotDl else 0
    }

    private fun renderInto(container: LinearLayout) {
        container.removeAllViews()
        val groups = groupsProvider()
        if (groups.isEmpty()) {
            dialog?.dismiss()
            return
        }
        groupIndex = groupIndex.coerceIn(0, groups.lastIndex)
        val group = groups[groupIndex]
        selectedGroupId = group.id
        val variants = group.variants.toList()
        val subtitles = group.subtitles.toList()
        if (variants.isEmpty()) return
        selectedVariantIndex = selectedVariantIndex.coerceIn(0, variants.lastIndex)
        val selectedVariant = variants[selectedVariantIndex]

        // 1. Header Row: 网络 + Custom Vector Wi-Fi icon (no broken emoji glyph!) + multi-stream switcher
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(2), dp(20), dp(10))
        }
        val netLeft = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvNet = TextView(context).apply {
            text = tr("网络", "Stream")
            setTextColor(Color.parseColor("#828785"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val ivWifi = ImageView(context).apply {
            setImageDrawable(createWifiDrawable(Color.parseColor("#828785")))
        }
        netLeft.addView(tvNet)
        netLeft.addView(ivWifi, LinearLayout.LayoutParams(dp(18), dp(18)).apply { leftMargin = dp(6) })
        headerRow.addView(netLeft, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        if (groups.size > 1) {
            val switchBtn = TextView(context).apply {
                val curDur = if (group.durationSec > 0L) "${StoragePaths.formatDurationSec(group.durationSec)} · " else ""
                text = tr("${curDur}视频源 ${groupIndex + 1}/${groups.size} ▾", "${curDur}Source ${groupIndex + 1}/${groups.size} ▾")
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = roundedStrokeBg("#E8F8F0", "#18B368", 12f, 1)
                setOnClickListener {
                    val items = groups.map { g ->
                        val durPart = when {
                            g.durationSec > 0L -> StoragePaths.formatDurationSec(g.durationSec)
                            g.maxEstimatedBytes > 0L -> tr("直链", "Direct")
                            else -> "--:--"
                        }
                        val resPart = g.bestResolutionLabel.ifBlank { tr("${g.variants.size}清晰度", "${g.variants.size}Q") }
                        val sizePart = if (g.maxEstimatedBytes > 0L) " · ${StoragePaths.formatBytes(g.maxEstimatedBytes)}" else ""
                        "[$durPart · $resPart$sizePart] ${g.displayTitle.take(24)}"
                    }
                    BrowserSheets.showSingleChoicePopover(
                        context = context,
                        anchorView = this,
                        title = tr("切换视频源", "Select Video Stream"),
                        options = items,
                        selectedIndex = groupIndex,
                        widthDp = 340
                    ) { which ->
                        groupIndex = which
                        selectedGroupId = groups[which].id
                        userManuallySelectedGroup = (which != 0)
                        selectedVariantIndex = defaultVariantIndex(groups[which])
                        renderInto(container)
                    }
                }
            }
            headerRow.addView(switchBtn)
        }
        container.addView(headerRow)

        // 2. Thumbnail (Real Cover Image + Clickable -> Play!) + Title Row
        val mediaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(14))
        }

        val thumbBox = FrameLayout(context).apply {
            clipToOutline = true
            background = roundedStrokeBg("#EEF1F4", "#E0E4E8", 10f, 1)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                triggerSmartPlay(group, selectedVariant)
            }
        }
        val ivCover = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        thumbBox.addView(ivCover, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        loadCoverImage(group.thumbnailUrl, group.headers, ivCover)

        val playBadge = TextView(context).apply {
            text = "▶"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            background = roundedStrokeBg("#BB18B368", "#18B368", 8f, 0)
            setPadding(dp(11), dp(4), dp(9), dp(4))
        }
        thumbBox.addView(playBadge, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))

        val tvDur = TextView(context).apply {
            text = StoragePaths.formatDurationSec(group.durationSec)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = roundedStrokeBg("#BB1A1E22", "#00000000", 5f, 0)
        }
        thumbBox.addView(
            tvDur,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(5)
                bottomMargin = dp(5)
            }
        )
        mediaRow.addView(thumbBox, LinearLayout.LayoutParams(dp(112), dp(74)))

        val tvTitle = TextView(context).apply {
            text = group.displayTitle
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), 0, 0, 0)
        }
        mediaRow.addView(tvTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        container.addView(mediaRow)

        // 3. 3-Column Resolution Grid inside CappedScrollView (never clips CC row or bottom action bar!)
        val maxGridHeight = (context.resources.displayMetrics.heightPixels * 0.36f).toInt().coerceAtLeast(dp(136))
        val scroll = CappedScrollView(context, maxGridHeight)
        val grid = GridLayout(context).apply {
            columnCount = 3
            setPadding(dp(14), dp(4), dp(14), dp(12))
        }

        variants.forEachIndexed { index, variant ->
            val isSelected = index == selectedVariantIndex
            val existingFile = StoragePaths.findExistingDownloadedFile(group.displayTitle, variant.label)
            val isDownloaded = existingFile != null

            val cardFrame = FrameLayout(context).apply {
                setPadding(dp(5), dp(5), dp(5), dp(5))
            }

            val cardInner = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(12), dp(6), dp(12))
                background = if (isSelected) {
                    roundedStrokeBg("#F3FCF7", "#18B368", 10f, dp(2))
                } else {
                    roundedStrokeBg("#FFFFFF", "#DCE1E7", 10f, dp(1))
                }
                setOnClickListener {
                    userManuallySelectedGroup = true
                    selectedVariantIndex = index
                    renderInto(container)
                }
            }

            val tvRes = TextView(context).apply {
                text = variant.label
                setTextColor(Color.parseColor("#1A1D1F"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }
            val tvSub = TextView(context).apply {
                if (isDownloaded) {
                    text = tr("✓✓ 已下载", "✓✓ Saved")
                    setTextColor(Color.parseColor("#18B368"))
                    typeface = Typeface.DEFAULT_BOLD
                } else {
                    text = if (variant.estimatedBytes > 0L) {
                        StoragePaths.formatBytes(variant.estimatedBytes)
                    } else if (variant.isHls) {
                        tr("HLS 流媒体", "HLS Stream")
                    } else {
                        tr("直链视频", "Direct MP4")
                    }
                    setTextColor(Color.parseColor("#8A9099"))
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                gravity = Gravity.CENTER
                setPadding(0, dp(3), 0, 0)
            }

            cardInner.addView(tvRes)
            cardInner.addView(tvSub)
            cardFrame.addView(cardInner, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            if (isSelected) {
                val checkBadge = TextView(context).apply {
                    text = "✓"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#18B368"))
                    }
                }
                cardFrame.addView(
                    checkBadge,
                    FrameLayout.LayoutParams(dp(20), dp(20), Gravity.TOP or Gravity.END)
                )
            }

            val glParams = GridLayout.LayoutParams().apply {
                width = 0
                height = WRAP_CONTENT
                columnSpec = GridLayout.spec(index % 3, 1f)
            }
            grid.addView(cardFrame, glParams)
        }

        scroll.addView(grid, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        container.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        if (subtitles.isNotEmpty()) {
            val orderedSubs = SubtitleTrackSpec.sortPreferredFirst(subtitles)
            val rawChoice = subtitleChoiceByGroupId[group.id] ?: SUB_CHOICE_ALL
            val effectiveChoice = when {
                rawChoice == SUB_CHOICE_NONE -> SUB_CHOICE_NONE
                orderedSubs.size == 1 -> 0
                rawChoice in orderedSubs.indices -> rawChoice
                else -> SUB_CHOICE_ALL
            }

            val subRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(0), dp(20), dp(12))
            }

            val bestLabel = orderedSubs.first().displayLabel(preferEnglishUi = tr("zh", "en") == "en")
            val capsuleText = when {
                effectiveChoice == SUB_CHOICE_NONE ->
                    tr("CC 字幕：不下载字幕 ▾", "CC Subtitles: None ▾")
                orderedSubs.size == 1 ->
                    tr("CC 字幕：$bestLabel（内封 MP4）▾", "CC: $bestLabel (Embed MP4) ▾")
                effectiveChoice == SUB_CHOICE_ALL ->
                    tr("CC 字幕：$bestLabel 等 ${orderedSubs.size} 语全封入 ▾", "CC: $bestLabel +${orderedSubs.size - 1} (Embed All) ▾")
                else -> {
                    val chosenLabel = orderedSubs[effectiveChoice].displayLabel(preferEnglishUi = tr("zh", "en") == "en")
                    tr("CC 字幕：仅封入 $chosenLabel ▾", "CC: Embed $chosenLabel ▾")
                }
            }
            val subEnabled = effectiveChoice != SUB_CHOICE_NONE
            val subCapsule = TextView(context).apply {
                text = capsuleText
                setTextColor(Color.parseColor(if (subEnabled) "#138A4E" else "#7A828A"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = if (subEnabled) {
                    roundedStrokeBg("#EDFBF3", "#18B368", 14f, dp(1))
                } else {
                    roundedStrokeBg("#F4F6F8", "#D5DCE3", 14f, dp(1))
                }
                setOnClickListener {
                    userManuallySelectedGroup = true
                    showSubtitleChoicePopover(this, group, orderedSubs, effectiveChoice) {
                        renderInto(container)
                    }
                }
            }
            subRow.addView(subCapsule, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            container.addView(subRow)
        }

        container.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#EEF0F4"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))

        // 4. 4-Column Bottom Action Bar: 关闭 | 重命名 | 播放 | 下载
        val bottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(10), dp(4), dp(4))
        }

        val localReady = StoragePaths.findExistingDownloadedFile(group.displayTitle, selectedVariant.label) != null

        bottomRow.addView(
            actionTabItem("✕", tr("关闭", "Close"), "#595F5C", false) {
                dismissQuietly()
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        bottomRow.addView(
            actionTabItem("✎", tr("重命名", "Rename"), "#595F5C", false) {
                userManuallySelectedGroup = true
                showRenameDialog(group) {
                    if (dialog?.isShowing == true) {
                        renderInto(container)
                    }
                }
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        bottomRow.addView(
            actionTabItem("▶", if (localReady) tr("播放本地", "Play Local") else tr("播放", "Play"), "#18B368", true) {
                triggerSmartPlay(group, selectedVariant)
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        bottomRow.addView(
            actionTabItem("⬇", tr("下载", "Download"), "#1A1D1F", true) {
                enqueueDownload(group, selectedVariant)
                if (dialog?.isShowing == true) {
                    renderInto(container)
                }
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )

        container.addView(bottomRow)
    }

    private fun triggerSmartPlay(group: SniffedMediaGroup, variant: MediaVariant) {
        // Pause HTML5 web player first so there is ZERO double overlapping audio!
        onBeforePlay()
        val existingFile = StoragePaths.findExistingDownloadedFile(group.displayTitle, variant.label)
        if (existingFile != null) {
            Toast.makeText(context, tr("已下载完成，直接打开本地文件", "Already downloaded · Playing local file"), Toast.LENGTH_SHORT).show()
            PlayerActivity.launchLocal(context, existingFile)
        } else {
            PlayerActivity.launchOnline(
                context = context,
                url = variant.url,
                audioUrl = variant.audioUrl,
                title = "${group.displayTitle} (${variant.label})",
                isHls = variant.isHls,
                headers = group.headers,
                subtitles = SubtitleDownloader.materializeInlineSpecs(context, group.subtitles)
            )
        }
    }

    private fun enqueueDownload(group: SniffedMediaGroup, variant: MediaVariant) {
        val existingFile = StoragePaths.findExistingDownloadedFile(group.displayTitle, variant.label)
        if (existingFile != null) {
            BrowserSheets.showExistingDownloadPopover(
                context = context,
                anchorView = null,
                fileName = existingFile.name,
                onPlayExisting = {
                    onBeforePlay()
                    PlayerActivity.launchLocal(context, existingFile)
                },
                onRedownload = {
                    doStartDownload(group, variant, forceRedownload = true)
                }
            )
            return
        }
        doStartDownload(group, variant, forceRedownload = false)
    }

    private fun selectedSubtitlesForDownload(group: SniffedMediaGroup): List<SubtitleTrackSpec> {
        if (group.subtitles.isEmpty()) return emptyList()
        val ordered = SubtitleTrackSpec.sortPreferredFirst(group.subtitles)
        val choice = subtitleChoiceByGroupId[group.id] ?: SUB_CHOICE_ALL
        val chosen = when {
            choice == SUB_CHOICE_NONE -> emptyList()
            ordered.size == 1 -> ordered
            choice in ordered.indices -> listOf(ordered[choice])
            else -> ordered
        }
        return SubtitleDownloader.materializeInlineSpecs(context, chosen)
    }

    private fun showSubtitleChoicePopover(
        anchor: View,
        group: SniffedMediaGroup,
        orderedSubs: List<SubtitleTrackSpec>,
        currentChoice: Int,
        onChanged: () -> Unit
    ) {
        val isEn = tr("zh", "en") == "en"
        val options = ArrayList<String>()
        val choiceValues = ArrayList<Int>()

        if (orderedSubs.size > 1) {
            val bestLabel = orderedSubs.first().displayLabel(preferEnglishUi = isEn)
            options.add(
                tr(
                    "全部封入 MP4（共 ${orderedSubs.size} 语，默认开启$bestLabel）",
                    "Embed all ${orderedSubs.size} tracks (default: $bestLabel)"
                )
            )
            choiceValues.add(SUB_CHOICE_ALL)
            orderedSubs.forEachIndexed { idx, spec ->
                val lbl = spec.displayLabel(preferEnglishUi = isEn)
                options.add(tr("仅封入：$lbl", "Embed only: $lbl"))
                choiceValues.add(idx)
            }
        } else {
            val lbl = orderedSubs.first().displayLabel(preferEnglishUi = isEn)
            options.add(tr("封入 MP4 软字幕：$lbl", "Embed into MP4: $lbl"))
            choiceValues.add(0)
        }
        options.add(tr("不下载字幕", "Do not download subtitles"))
        choiceValues.add(SUB_CHOICE_NONE)

        val selectedIdx = choiceValues.indexOf(currentChoice).coerceAtLeast(0)
        BrowserSheets.showSingleChoicePopover(
            context = context,
            anchorView = anchor,
            title = tr("字幕下载与内封设置", "Subtitle Download Options"),
            options = options,
            selectedIndex = selectedIdx,
            widthDp = 310
        ) { which ->
            subtitleChoiceByGroupId[group.id] = choiceValues[which]
            onChanged()
        }
    }

    private fun doStartDownload(
        group: SniffedMediaGroup,
        variant: MediaVariant,
        forceRedownload: Boolean = false
    ) {
        val targetFile = StoragePaths.targetVideoFile(
            title = group.displayTitle,
            resolutionLabel = variant.label,
            isHls = variant.isHls,
            sourceUrl = variant.url
        )
        val userChoseNoSubs = (subtitleChoiceByGroupId[group.id] == SUB_CHOICE_NONE)
        val selectedSubs = selectedSubtitlesForDownload(group)
        val variantIdentityKey = HlsSniffer.pageIdentityKey(variant.url)
        val existingTask = DownloadRepository.tasks.value.firstOrNull {
            it.targetPath == targetFile.absolutePath ||
                (variantIdentityKey.isNotBlank() && HlsSniffer.pageIdentityKey(it.sourceUrl) == variantIdentityKey)
        }
        if (forceRedownload) {
            StoragePaths.findExistingDownloadedFile(group.displayTitle, variant.label)?.delete()
            targetFile.delete()
            if (existingTask != null) {
                DownloadRepository.deleteTaskFilesOnDisk(existingTask, deleteOutputFile = true)
            }
        }
        val hasSavedProgress = !forceRedownload &&
            existingTask != null &&
            existingTask.status != com.jinbit.fastvideo.model.TaskStatus.COMPLETED &&
            (existingTask.completedSegments > 0 || existingTask.downloadedBytes > 0L)

        val task = if (existingTask != null && hasSavedProgress) {
            existingTask.copy(
                title = group.displayTitle,
                resolutionLabel = variant.label,
                sourceUrl = variant.url,
                audioUrl = variant.audioUrl ?: existingTask.audioUrl,
                pageUrl = group.pageUrl.ifBlank { existingTask.pageUrl },
                isHls = variant.isHls,
                headers = group.headers,
                subtitles = if (userChoseNoSubs) emptyList() else selectedSubs.ifEmpty { existingTask.subtitles },
                targetPath = targetFile.absolutePath,
                totalBytes = if (variant.estimatedBytes > 0L) variant.estimatedBytes else existingTask.totalBytes
            )
        } else {
            DownloadTask(
                id = existingTask?.id ?: UUID.randomUUID().toString(),
                title = group.displayTitle,
                resolutionLabel = variant.label,
                sourceUrl = variant.url,
                audioUrl = variant.audioUrl,
                pageUrl = group.pageUrl,
                isHls = variant.isHls,
                headers = group.headers,
                subtitles = if (userChoseNoSubs) emptyList() else selectedSubs,
                targetPath = targetFile.absolutePath,
                totalBytes = variant.estimatedBytes
            )
        }
        val activeDownloadingBefore = DownloadRepository.tasks.value.count {
            it.status == com.jinbit.fastvideo.model.TaskStatus.DOWNLOADING && it.id != task.id
        }
        val maxConcurrent = DownloadRepository.maxConcurrentDownloads.value
        DownloadService.enqueueAndStart(context, task, forceRestart = hasSavedProgress || forceRedownload)
        if (hasSavedProgress) {
            Toast.makeText(
                context,
                tr("已更新视频源链接，从 ${existingTask!!.progressPercent}% 断点继续下载", "Refreshed stream link · Resuming from ${existingTask!!.progressPercent}%"),
                Toast.LENGTH_SHORT
            ).show()
        } else if (activeDownloadingBefore >= maxConcurrent) {
            Toast.makeText(
                context,
                tr("已满 $maxConcurrent 个同时下载，已加入排队等待：${variant.label}", "Queue full ($maxConcurrent active) · Queued: ${variant.label}"),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            val threads = DownloadRepository.threadCount.value
            Toast.makeText(
                context,
                tr("已加入下载（${threads} 线程）：${variant.label}", "Added to downloads (${threads}T): ${variant.label}"),
                Toast.LENGTH_SHORT
            ).show()
        }
        onDownloadEnqueued()
        dismissQuietly()
    }

    private fun showRenameDialog(group: SniffedMediaGroup, onRenamed: () -> Unit) {
        BrowserSheets.showRenamePopover(
            context = context,
            anchorView = null,
            title = tr("重命名视频", "Rename Video"),
            initialValue = group.displayTitle
        ) { newName ->
            if (newName.isNotBlank()) {
                group.customTitle = newName
                onRenameGroup(group.id, newName)
                onRenamed()
            }
        }
    }

    private fun loadCoverImage(url: String?, headers: Map<String, String>, target: ImageView) {
        if (url.isNullOrBlank()) return
        val cached = coverCache.get(url)
        if (cached != null) {
            target.setImageBitmap(cached)
            return
        }
        uiScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                try {
                    val req = Request.Builder().url(url).get()
                    HttpClients.applyHeaders(req, headers, url)
                    HttpClients.shared.newCall(req.build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val bytes = resp.body?.bytes() ?: return@use null
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }
                } catch (_: Exception) {
                    null
                }
            }
            if (bmp != null) {
                coverCache.put(url, bmp)
                target.setImageBitmap(bmp)
            }
        }
    }

    private fun createWifiDrawable(color: Int): Drawable {
        return object : Drawable() {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                style = Paint.Style.STROKE
                strokeWidth = dp(2).coerceAtLeast(3).toFloat()
                strokeCap = Paint.Cap.ROUND
            }
            private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                style = Paint.Style.FILL
            }

            override fun draw(canvas: Canvas) {
                val b = bounds
                val cx = b.exactCenterX()
                val cy = b.bottom - b.height() * 0.18f
                canvas.drawCircle(cx, cy, b.width() * 0.08f, dotPaint)
                for (rFactor in floatArrayOf(0.32f, 0.56f, 0.80f)) {
                    val r = b.width() * rFactor
                    val rect = RectF(cx - r, cy - r, cx + r, cy + r)
                    canvas.drawArc(rect, 222f, 96f, false, paint)
                }
            }

            override fun setAlpha(alpha: Int) {
                paint.alpha = alpha
                dotPaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                paint.colorFilter = colorFilter
                dotPaint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun actionTabItem(
        iconText: String,
        label: String,
        colorHex: String,
        bold: Boolean,
        onClick: () -> Unit
    ): LinearLayout {
        val c = Color.parseColor(colorHex)
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(6), dp(6), dp(6))
            isClickable = true
            isFocusable = true
            val outVal = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)
            setBackgroundResource(outVal.resourceId)
            setOnClickListener { onClick() }

            val tvIcon = TextView(context).apply {
                text = iconText
                setTextColor(c)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            val tvLabel = TextView(context).apply {
                text = label
                setTextColor(c)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                if (bold) typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(0, dp(2), 0, 0)
            }
            addView(tvIcon)
            addView(tvLabel)
        }
    }

    private fun roundedStrokeBg(fillHex: String, strokeHex: String, radiusDp: Float, strokePx: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            if (strokePx > 0) {
                setStroke(strokePx, Color.parseColor(strokeHex))
            }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    companion object {
        private const val SUB_CHOICE_ALL = -1
        private const val SUB_CHOICE_NONE = -2

        private val coverCache = object : LruCache<String, Bitmap>(8 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }
}
