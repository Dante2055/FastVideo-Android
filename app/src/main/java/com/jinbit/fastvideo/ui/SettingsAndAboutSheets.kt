package com.jinbit.fastvideo.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.jinbit.fastvideo.R
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.net.AppUpdater
import com.jinbit.fastvideo.sniffer.AdBlocker
import com.jinbit.fastvideo.ui.PopoverHost.buildActionRow
import com.jinbit.fastvideo.ui.PopoverHost.buildCardContainer
import com.jinbit.fastvideo.ui.PopoverHost.buildDivider
import com.jinbit.fastvideo.ui.PopoverHost.buildPillButton
import com.jinbit.fastvideo.ui.PopoverHost.buildPopoverHeader
import com.jinbit.fastvideo.ui.PopoverHost.buildSegmentedCapsuleRow
import com.jinbit.fastvideo.ui.PopoverHost.buildSwitchRow
import com.jinbit.fastvideo.ui.PopoverHost.createSheetVectorDrawable
import com.jinbit.fastvideo.ui.PopoverHost.dp
import com.jinbit.fastvideo.ui.PopoverHost.openPopoverSession
import com.jinbit.fastvideo.ui.PopoverHost.sectionHeader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal object SettingsAndAboutSheets {

    fun showBrowserMenuSheet(
        context: Context,
        anchorView: View,
        sniffCount: Int,
        sniffSubtitle: String,
        isWebPageActive: Boolean,
        isDesktopSite: Boolean,
        onDesktopSiteToggled: (Boolean) -> Unit,
        onOpenSniffSheet: () -> Unit,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit,
        onAdBlockToggled: (Boolean) -> Unit,
        onClearWebCache: () -> Unit,
        onClearWebCacheQuietly: () -> Unit,
        onLanguageChanged: () -> Unit = {},
        onOpenAboutUrl: (String) -> Unit = onOpenUrl
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 316) { session ->
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6, context), 0, dp(6, context))
            }

            val bookmarkCount = DownloadRepository.getBookmarks().size
            val hasSniff = sniffCount > 0

            col.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.SNIFF_BULB,
                    iconTint = if (hasSniff) "#18B368" else "#64748B",
                    iconBg = if (hasSniff) "#E6F8EE" else "#F1F5F9",
                    title = tr("视频嗅探列表", "Sniffed Videos"),
                    subtitle = sniffSubtitle,
                    trailingValue = if (hasSniff) tr("$sniffCount 个", "$sniffCount") else null
                ) {
                    session.dismiss()
                    onOpenSniffSheet()
                }
            )
            col.addView(buildDivider(context))

            col.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.BOOKMARKS,
                    iconTint = "#3B82F6",
                    iconBg = "#DBEAFE",
                    title = tr("管理书签与排序", "Manage Bookmarks"),
                    subtitle = tr("拖拽排序、置顶、编辑或删除", "Reorder, pin, edit, or delete"),
                    trailingValue = tr("$bookmarkCount 个", "$bookmarkCount")
                ) {
                    session.push(366) { sub ->
                        BookmarkSheets.buildBookmarkManagerView(
                            session = sub,
                            onOpenUrl = onOpenUrl,
                            onBookmarksChanged = onBookmarksChanged
                        )
                    }
                }
            )
            col.addView(buildDivider(context))

            col.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.DESKTOP_MONITOR,
                    iconTint = if (isDesktopSite) "#0284C7" else "#64748B",
                    iconBg = if (isDesktopSite) "#E0F2FE" else "#F1F5F9",
                    title = tr("电脑版网站", "Desktop Site"),
                    subtitle = when {
                        !isWebPageActive -> tr("先打开一个网页即可切换为电脑宽屏排版", "Open a webpage first to switch to PC view")
                        isDesktopSite -> tr("已启用 1280px 电脑宽屏（该网站自动记忆）", "1280px PC view active (remembered for site)")
                        else -> tr("模拟电脑浏览器并按宽屏缩放排版", "Request PC version with 1280px layout")
                    },
                    checked = isDesktopSite
                ) { enabled ->
                    if (!isWebPageActive) {
                        Toast.makeText(
                            context,
                            tr("请先打开需要切换电脑版的网页", "Open a webpage first"),
                            Toast.LENGTH_SHORT
                        ).show()
                        session.refreshCurrent()
                    } else {
                        session.dismiss()
                        onDesktopSiteToggled(enabled)
                    }
                }
            )
            col.addView(buildDivider(context))

            col.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.SHIELD,
                    iconTint = "#18B368",
                    iconBg = "#E6F8EE",
                    title = tr("广告与弹窗拦截", "Block Ads & Popups"),
                    subtitle = tr("屏蔽悬浮遮罩与诱导跳转", "Block floating overlays and redirects"),
                    checked = AdBlocker.enabled
                ) { enabled ->
                    DownloadRepository.setAdBlockEnabled(enabled)
                    onAdBlockToggled(enabled)
                }
            )
            col.addView(buildDivider(context))

            col.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.BROOM,
                    iconTint = "#0EA5E9",
                    iconBg = "#E0F2FE",
                    title = tr("清除网页缓存", "Clear Web Cache"),
                    subtitle = tr("释放图片与脚本缓存（保留视频）", "Free cached web data (keeps videos)"),
                    trailingValue = null
                ) {
                    session.dismiss()
                    onClearWebCache()
                }
            )

            col.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#EEF2F6"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(5, context)))

            val decLabel = if (DownloadRepository.isDefaultSoftwareDecoder()) tr("软解", "SW") else tr("硬解", "HW")
            val muxLabel = if (DownloadRepository.isStreamDirectMuxEnabled()) tr("流式直写", "Direct") else tr("合卷保断点", "Resumable")
            val maxTasks = DownloadRepository.maxConcurrentDownloads.value
            val thCount = DownloadRepository.threadCount.value
            col.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.SETTINGS,
                    iconTint = "#475569",
                    iconBg = "#F1F5F9",
                    title = tr("设置中心", "Settings"),
                    subtitle = tr("队列${maxTasks} · ${thCount}线程 · $muxLabel · $decLabel", "Queue $maxTasks · ${thCount}T · $muxLabel · $decLabel"),
                    trailingValue = null
                ) {
                    session.dismiss()
                    showSettingsPage(
                        context = context,
                        onAdBlockChanged = onAdBlockToggled,
                        onClearWebCacheQuietly = onClearWebCacheQuietly,
                        onLanguageChanged = onLanguageChanged,
                        onOpenUrl = onOpenAboutUrl
                    )
                }
            )
            col.addView(buildDivider(context))

            val cachedUpd = AppUpdater.availableUpdate.value
            val curVer = AppUpdater.getCurrentVersionName(context)
            val aboutTrailing = if (cachedUpd != null) {
                tr("有新版 ${cachedUpd.tagName}", "New ${cachedUpd.tagName}")
            } else {
                "v$curVer"
            }
            col.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.INFO_CIRCLE,
                    iconTint = "#18B368",
                    iconBg = "#E6F8EE",
                    title = tr("关于 FastVideo", "About FastVideo"),
                    subtitle = tr("版本更新与推荐给朋友", "Auto-update & recommend to friends"),
                    trailingValue = aboutTrailing,
                    onTrailingViewCreated = { tv ->
                        if (cachedUpd == null) {
                            tv.setTextColor(Color.parseColor("#7A828C"))
                            tv.typeface = Typeface.DEFAULT
                        }
                    }
                ) {
                    session.push(342) { sub ->
                        buildAboutFastVideoView(
                            session = sub,
                            onOpenUrl = onOpenAboutUrl
                        )
                    }
                }
            )
            col
        }
    }

    fun showSettingsPage(
        context: Context,
        onAdBlockChanged: (Boolean) -> Unit,
        onClearWebCacheQuietly: () -> Unit,
        onLanguageChanged: () -> Unit = {},
        onOpenUrl: (String) -> Unit = {}
    ) {
        if (!context.isUiContextAlive()) return
        val pageDialog = Dialog(context, R.style.Theme_FastVideo)
        pageDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F5F7FA"))
        }

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16, context), dp(10, context), dp(12, context), dp(10, context))
        }

        val tvPageTitle = TextView(context).apply {
            text = tr("设置中心", "Settings")
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        }
        topBar.addView(tvPageTitle, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        topBar.addView(View(context), LinearLayout.LayoutParams(0, dp(1, context), 1f))

        val btnClose = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EEF2F6"))
                cornerRadius = dp(18, context).toFloat()
            }
            contentDescription = tr("关闭", "Close")
            isClickable = true
            isFocusable = true
            setOnClickListener { runCatching { if (pageDialog.isShowing) pageDialog.dismiss() } }
            addView(
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER
                    setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CLOSE_X, Color.parseColor("#475569")))
                },
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            )
        }
        topBar.addView(btnClose, LinearLayout.LayoutParams(dp(36, context), dp(36, context)))

        root.addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#EAECEF"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(Color.parseColor("#F5F7FA"))
        }

        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14, context), dp(6, context), dp(14, context), dp(28, context))
        }

        fun rebuildSettingsContent() {
            val savedScrollY = scroll.scrollY
            tvPageTitle.text = tr("设置中心", "Settings")
            btnClose.contentDescription = tr("关闭", "Close")
            contentCol.removeAllViews()

            // Section 1: Download Engine
            contentCol.addView(sectionHeader(context, tr("下载引擎", "Download Engine")))
            val dlCard = buildCardContainer(context)

            val queueOpts = (1..10).toList()
            val queueLabels = queueOpts.map { "$it" }
            val curQueueIdx = (DownloadRepository.maxConcurrentDownloads.value - 1).coerceIn(0, queueOpts.lastIndex)
            dlCard.addView(
                buildSegmentedCapsuleRow(
                    context = context,
                    iconKind = SheetIconKind.QUEUE_LIST,
                    iconTint = "#0284C7",
                    iconBg = "#E0F2FE",
                    title = tr("同时下载任务数", "Max Concurrent Downloads"),
                    subtitle = tr("默认同时下载 5 个 · 超出自动排队等待（最多 10 个）", "Default 5 active tasks · excess queue automatically (max 10)"),
                    options = queueLabels,
                    initialIndex = curQueueIdx
                ) { which ->
                    val chosen = queueOpts[which]
                    DownloadRepository.setMaxConcurrentDownloads(chosen)
                    com.jinbit.fastvideo.download.DownloadService.onMaxConcurrentChanged(context, chosen)
                }
            )
            dlCard.addView(buildDivider(context))

            val threadOpts = intArrayOf(1, 4, 8, 16, 24, 32)
            val threadLabels = threadOpts.map { "$it" }
            val curThreadIdx = threadOpts.indexOf(DownloadRepository.threadCount.value).let { if (it >= 0) it else 4 }
            dlCard.addView(
                buildSegmentedCapsuleRow(
                    context = context,
                    iconKind = SheetIconKind.THREADS,
                    iconTint = "#18B368",
                    iconBg = "#E6F8EE",
                    title = tr("并发下载线程数", "Concurrent Threads"),
                    subtitle = tr("日常推荐 24 线程 · 遇到网站限流可调至 1 线程", "24 recommended · switch to 1 if throttled"),
                    options = threadLabels,
                    initialIndex = curThreadIdx
                ) { which ->
                    DownloadRepository.setThreadCount(threadOpts[which])
                }
            )
            dlCard.addView(buildDivider(context))

            dlCard.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.STREAM_MUX,
                    iconTint = "#2563EB",
                    iconBg = "#DBEAFE",
                    title = tr("流式直写封装", "Direct Stream Muxing"),
                    subtitle = tr("开启：边下边写 MP4，下完直接出片（不保断点）；关闭：每 64 片打包暂存，支持断点续传", "On: write MP4 on the fly (no resume); Off: pack every 64 segments for pause/resume"),
                    checked = DownloadRepository.isStreamDirectMuxEnabled()
                ) { enabled ->
                    DownloadRepository.setStreamDirectMuxEnabled(enabled)
                }
            )
            dlCard.addView(buildDivider(context))

            dlCard.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.SELF_HEAL,
                    iconTint = "#D97706",
                    iconBg = "#FEF3C7",
                    title = tr("限流自动降速重试", "Rate-Limit Auto Retry"),
                    subtitle = tr("遇到 HTTP 403/429 自动等待并降为 1~2 线程继续下载", "Cool down and retry with 1–2 threads on HTTP 403/429"),
                    checked = DownloadRepository.isAutoRateLimitHealEnabled()
                ) { enabled ->
                    DownloadRepository.setAutoRateLimitHealEnabled(enabled)
                }
            )
            contentCol.addView(dlCard)

            // Section 2: Player Settings
            contentCol.addView(sectionHeader(context, tr("播放器", "Player")))
            val playerCard = buildCardContainer(context)

            val isSwInit = DownloadRepository.isDefaultSoftwareDecoder()
            playerCard.addView(
                buildSegmentedCapsuleRow(
                    context = context,
                    iconKind = SheetIconKind.CHIP_DECODER,
                    iconTint = "#7C3AED",
                    iconBg = "#EDE9FE",
                    title = tr("默认解码方式", "Default Decoder"),
                    subtitle = tr("默认硬解更省电，遇到特殊编码画面异常时可切软解", "Hardware saves power; switch to software for unusual codecs"),
                    options = listOf(tr("硬件解码", "Hardware"), tr("CPU 软解", "Software")),
                    initialIndex = if (isSwInit) 1 else 0
                ) { which ->
                    DownloadRepository.setDefaultSoftwareDecoder(which == 1)
                }
            )
            playerCard.addView(buildDivider(context))

            val curLoopInit = DownloadRepository.getPlayerLoopMode().coerceIn(0, 2)
            playerCard.addView(
                buildSegmentedCapsuleRow(
                    context = context,
                    iconKind = SheetIconKind.LOOP,
                    iconTint = "#0891B2",
                    iconBg = "#CFFAFE",
                    title = tr("默认连播模式", "Default Loop Mode"),
                    subtitle = tr("本地视频播放结束后的衔接方式", "Playback behavior when a local video finishes"),
                    options = listOf(tr("单循环", "Single"), tr("列表循环", "List Loop"), tr("随机循环", "Shuffle")),
                    initialIndex = curLoopInit
                ) { which ->
                    DownloadRepository.setPlayerLoopMode(which)
                }
            )
            playerCard.addView(buildDivider(context))

            val lpSpeeds = intArrayOf(2, 3, 4, 6)
            val curLpIdx = lpSpeeds.indexOf(DownloadRepository.getLongPressSpeed()).let { if (it >= 0) it else 1 }
            playerCard.addView(
                buildSegmentedCapsuleRow(
                    context = context,
                    iconKind = SheetIconKind.SPEED_BOLT,
                    iconTint = "#EA580C",
                    iconBg = "#FFEDD5",
                    title = tr("长按屏幕快进倍速", "Hold-to-Boost Speed"),
                    subtitle = tr("播放时按住画面触发的临时加速档位（默认 3x）", "Temporary speed while holding the screen (default 3x)"),
                    options = lpSpeeds.map { "${it}x" },
                    initialIndex = curLpIdx
                ) { which ->
                    DownloadRepository.setLongPressSpeed(lpSpeeds[which])
                }
            )
            contentCol.addView(playerCard)

            // Section 3: Browsing & Storage
            contentCol.addView(sectionHeader(context, tr("浏览嗅探与存储", "Browser & Storage")))
            val webCard = buildCardContainer(context)

            webCard.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.SHIELD,
                    iconTint = "#18B368",
                    iconBg = "#E6F8EE",
                    title = tr("网页广告与弹窗拦截", "Ad & Overlay Blocker"),
                    subtitle = tr("拦截广告域名、悬浮遮罩与恶意跳转弹窗", "Block ad domains, floating overlays, and redirect popups"),
                    checked = AdBlocker.enabled
                ) { enabled ->
                    DownloadRepository.setAdBlockEnabled(enabled)
                    onAdBlockChanged(enabled)
                }
            )
            webCard.addView(buildDivider(context))

            webCard.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.FILTER,
                    iconTint = "#0D9488",
                    iconBg = "#CCFBF1",
                    title = tr("过滤贴片短流", "Filter Short Promo Clips"),
                    subtitle = tr("识别到正片后自动隐藏 ≤15 秒的预览短流", "Hide ≤15s preview streams once main video is detected"),
                    checked = DownloadRepository.isShortClipFilterEnabled()
                ) { enabled ->
                    DownloadRepository.setShortClipFilterEnabled(enabled)
                }
            )
            webCard.addView(buildDivider(context))

            webCard.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.FOLDER,
                    iconTint = "#3B82F6",
                    iconBg = "#DBEAFE",
                    title = tr("扫描隐藏与 .nomedia 目录", "Scan Hidden & .nomedia Folders"),
                    subtitle = tr("在「所有视频」中收录隐藏目录与 .nomedia 文件夹", "Include hidden and .nomedia folders in All Videos"),
                    checked = DownloadRepository.isScanHiddenDirsEnabled()
                ) { enabled ->
                    DownloadRepository.setScanHiddenDirsEnabled(enabled)
                }
            )
            webCard.addView(buildDivider(context))

            val cacheBytes = DownloadRepository.calculateReclaimableCacheBytes()
            val cacheStrInit = if (cacheBytes > 1024L) StoragePaths.formatBytes(cacheBytes) else "0 KB"
            var tvCacheTrailing: TextView? = null
            val clearCacheRow = buildActionRow(
                context = context,
                iconKind = SheetIconKind.BROOM,
                iconTint = "#E11D48",
                iconBg = "#FFE4E6",
                title = tr("清理临时缓存", "Clear Temporary Cache"),
                subtitle = tr("清理废弃分片与网页缓存（保留断点与已下载视频）", "Remove stale cache files (keeps videos & checkpoints)"),
                trailingValue = cacheStrInit,
                onTrailingViewCreated = { tvCacheTrailing = it }
            ) {
                val freed = DownloadRepository.clearReclaimableCache()
                onClearWebCacheQuietly()
                tvCacheTrailing?.text = "0 KB"
                val msg = if (freed > 1024L) {
                    tr("已清理缓存，释放 ${StoragePaths.formatBytes(freed)}", "Cleared ${StoragePaths.formatBytes(freed)} cache")
                } else {
                    tr("已清理网页与临时缓存", "Cache cleared")
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
            webCard.addView(clearCacheRow)
            contentCol.addView(webCard)

            // Section 4: General & About
            contentCol.addView(sectionHeader(context, tr("通用与关于", "General & About")))
            val genCard = buildCardContainer(context)

            val langModes = arrayOf(I18n.LANG_SYSTEM, I18n.LANG_ZH, I18n.LANG_EN)
            val curLangIdx = langModes.indexOf(DownloadRepository.getAppLanguage()).let { if (it >= 0) it else 0 }
            genCard.addView(
                buildSegmentedCapsuleRow(
                    context = context,
                    iconKind = SheetIconKind.GLOBE_LANG,
                    iconTint = "#0284C7",
                    iconBg = "#E0F2FE",
                    title = tr("界面语言", "App Language"),
                    subtitle = tr("默认跟随系统语言，也可手动指定中文或英文界面", "Follow system language or choose Chinese / English"),
                    options = listOf(tr("跟随系统", "Auto"), "中文", "English"),
                    initialIndex = curLangIdx
                ) { which ->
                    DownloadRepository.setAppLanguage(langModes[which])
                    onLanguageChanged()
                    rebuildSettingsContent()
                }
            )
            genCard.addView(buildDivider(context))

            val cachedUpd = AppUpdater.availableUpdate.value
            val curVer = AppUpdater.getCurrentVersionName(context)
            val aboutBadge = if (cachedUpd != null) {
                tr("有新版 ${cachedUpd.tagName}", "New ${cachedUpd.tagName}")
            } else {
                "v$curVer"
            }
            genCard.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.INFO_CIRCLE,
                    iconTint = "#18B368",
                    iconBg = "#E6F8EE",
                    title = tr("关于 FastVideo", "About FastVideo"),
                    subtitle = tr("版本更新与推荐给朋友", "Check updates & recommend to friends"),
                    trailingValue = aboutBadge,
                    onTrailingViewCreated = { tv ->
                        if (cachedUpd == null) {
                            tv.setTextColor(Color.parseColor("#7A828C"))
                            tv.typeface = Typeface.DEFAULT
                        }
                    }
                ) {
                    showAboutPopover(
                        context = context,
                        anchorView = null,
                        onOpenUrl = { url ->
                            runCatching { if (pageDialog.isShowing) pageDialog.dismiss() }
                            onOpenUrl(url)
                        }
                    )
                }
            )
            contentCol.addView(genCard)

            scroll.post { scroll.scrollTo(0, savedScrollY) }
        }

        rebuildSettingsContent()
        scroll.addView(contentCol, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val topSys = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val navBars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars())
            val loc = IntArray(2)
            v.getLocationInWindow(loc)
            val topPad = if (Build.VERSION.SDK_INT >= 35 || loc[1] == 0) topSys.top else 0
            topBar.setPadding(dp(16, context), topPad + dp(10, context), dp(12, context), dp(10, context))
            v.setPadding(navBars.left, 0, navBars.right, 0)
            contentCol.setPadding(
                dp(14, context),
                dp(6, context),
                dp(14, context),
                maxOf(navBars.bottom + dp(20, context), dp(28, context))
            )
            insets
        }

        val lifecycleOwner = (context.findHostActivity() as? LifecycleOwner) ?: (context as? LifecycleOwner)
        val destroyObserver = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                runCatching { if (pageDialog.isShowing) pageDialog.dismiss() }
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(destroyObserver)
        pageDialog.setOnDismissListener {
            lifecycleOwner?.lifecycle?.removeObserver(destroyObserver)
        }
        pageDialog.setContentView(root, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        pageDialog.window?.let { win ->
            win.setLayout(MATCH_PARENT, MATCH_PARENT)
            win.statusBarColor = Color.WHITE
            win.navigationBarColor = Color.parseColor("#F5F7FA")
            WindowCompat.getInsetsController(win, root).apply {
                isAppearanceLightStatusBars = true
                isAppearanceLightNavigationBars = true
            }
        }
        if (context.isUiContextAlive()) {
            runCatching { pageDialog.show() }
        } else {
            lifecycleOwner?.lifecycle?.removeObserver(destroyObserver)
        }
    }

    fun showAboutPopover(
        context: Context,
        anchorView: View?,
        onOpenUrl: (String) -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 342) { session ->
            buildAboutFastVideoView(session, onOpenUrl)
        }
    }

    fun showUpdatePromptPopover(
        context: Context,
        info: AppUpdater.ReleaseInfo,
        onOpenUrl: (String) -> Unit
    ) {
        openPopoverSession(context, null, initialWidthDp = 342) { session ->
            val fallbackScope = if (context is LifecycleOwner) null else CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val scope = (context as? LifecycleOwner)?.lifecycleScope ?: fallbackScope!!
            var activeJob: Job? = null
            session.addCleanupHook {
                activeJob?.cancel()
                fallbackScope?.cancel()
            }

            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(12, context))
            }
            outer.addView(
                buildPopoverHeader(
                    context = context,
                    session = session,
                    title = tr("发现新版本 ${info.tagName}", "New Version ${info.tagName}")
                )
            )
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14, context), dp(12, context), dp(14, context), 0)
            }
            val notesText = info.localizedNotes().ifBlank {
                tr("包含性能优化与体验改进。", "Includes performance improvements and bug fixes.")
            }
            body.addView(TextView(context).apply {
                text = notesText
                setTextColor(Color.parseColor("#334155"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.8f)
                maxLines = 7
                ellipsize = TextUtils.TruncateAt.END
            })

            val progressWrap = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding(0, dp(10, context), 0, 0)
            }
            val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
            }
            val tvProg = TextView(context).apply {
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, dp(4, context), 0, 0)
            }
            progressWrap.addView(progressBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            progressWrap.addView(tvProg)
            body.addView(progressWrap)

            val sizeTag = if (info.apkSizeBytes > 0L) " (${StoragePaths.formatBytes(info.apkSizeBytes)})" else ""
            lateinit var btnUpdateNow: TextView
            btnUpdateNow = buildPillButton(
                context,
                tr("立即下载更新$sizeTag", "Update Now$sizeTag"),
                bgHex = "#18B368",
                textHex = "#FFFFFF"
            ) {
                if (activeJob?.isActive == true) return@buildPillButton
                progressWrap.visibility = View.VISIBLE
                btnUpdateNow.isEnabled = false
                btnUpdateNow.alpha = 0.65f
                tvProg.text = tr("正在连接下载...", "Connecting...")
                activeJob = scope.launch {
                    val res = AppUpdater.downloadUpdateApk(context, info) { dl, total ->
                        launch(Dispatchers.Main) {
                            val pct = if (total > 0L) ((dl * 100L) / total).toInt().coerceIn(0, 100) else 0
                            progressBar.progress = pct
                            val totalStr = if (total > 0L) " / ${StoragePaths.formatBytes(total)}" else ""
                            tvProg.text = "$pct% · ${StoragePaths.formatBytes(dl)}$totalStr"
                        }
                    }
                    btnUpdateNow.isEnabled = true
                    btnUpdateNow.alpha = 1f
                    res.onSuccess { apkFile ->
                        session.dismiss()
                        AppUpdater.installApk(context, apkFile)
                    }.onFailure { err ->
                        tvProg.setTextColor(Color.parseColor("#D9383A"))
                        tvProg.text = tr("下载失败：${err.message}，可点击下方去网页下载", "Download failed: ${err.message}")
                        btnUpdateNow.text = tr("在浏览器打开下载页", "Open Releases in Browser")
                        btnUpdateNow.setOnClickListener {
                            session.dismiss()
                            onOpenUrl(info.browserFallbackUrl())
                        }
                    }
                }
            }
            body.addView(btnUpdateNow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(12, context)
            })

            val btnLater = buildPillButton(
                context,
                tr("稍后提醒", "Later"),
                bgHex = "#F1F3F6",
                textHex = "#475569"
            ) {
                AppUpdater.markPromptDismissed(info.tagName)
                session.dismiss()
            }
            body.addView(btnLater, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(8, context)
            })

            outer.addView(body)
            outer
        }
    }

    fun buildAboutFastVideoView(
        session: PopoverSession,
        onOpenUrl: (String) -> Unit
    ): View {
        val context = session.context
        val fallbackScope = if (context is LifecycleOwner) null else CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val scope = (context as? LifecycleOwner)?.lifecycleScope ?: fallbackScope!!
        var activeJob: Job? = null
        session.addCleanupHook {
            activeJob?.cancel()
            fallbackScope?.cancel()
        }
        val curVer = AppUpdater.getCurrentVersionName(context)

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 0)
        }
        outer.addView(buildPopoverHeader(context, session, title = tr("关于 FastVideo", "About FastVideo")))
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        val heroBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14, context), dp(12, context), dp(14, context), dp(10, context))
        }
        val iconFrame = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D1B14"))
                cornerRadius = dp(12, context).toFloat()
            }
            clipToOutline = true
            addView(
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageResource(R.drawable.brand_hero_icon)
                },
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            )
        }
        heroBox.addView(iconFrame, LinearLayout.LayoutParams(dp(46, context), dp(46, context)))

        val heroTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12, context), 0, 0, 0)
        }
        val nameRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        nameRow.addView(TextView(context).apply {
            text = "FastVideo"
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        })
        nameRow.addView(TextView(context).apply {
            text = "v$curVer"
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(7, context), dp(1, context), dp(7, context), dp(1, context))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6F8EE"))
                cornerRadius = dp(8, context).toFloat()
            }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            leftMargin = dp(8, context)
        })
        heroTextCol.addView(nameRow)
        heroTextCol.addView(TextView(context).apply {
            text = tr("去广告视频嗅探 · 多线程下载 · 高倍速播放", "Ad-free sniffer · Multi-thread downloader · 8x player")
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            setPadding(0, dp(2, context), 0, 0)
        })
        heroBox.addView(heroTextCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        outer.addView(heroBox)

        val updateCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12, context), dp(10, context), dp(12, context), dp(10, context))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2FBF6"))
                cornerRadius = dp(12, context).toFloat()
                setStroke(dp(1, context), Color.parseColor("#9CE5BF"))
            }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                leftMargin = dp(12, context)
                rightMargin = dp(12, context)
                bottomMargin = dp(6, context)
            }
        }
        val tvUpdTitle = TextView(context).apply {
            setTextColor(Color.parseColor("#138A4E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val tvUpdNotes = TextView(context).apply {
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.6f)
            maxLines = 5
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4, context), 0, 0)
        }
        val updProgressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        val tvUpdProg = TextView(context).apply {
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            visibility = View.GONE
            setPadding(0, dp(3, context), 0, 0)
        }
        var boundRelease: AppUpdater.ReleaseInfo? = null
        lateinit var btnInstallUpdate: TextView
        btnInstallUpdate = buildPillButton(
            context,
            tr("立即下载更新", "Download & Install"),
            bgHex = "#18B368",
            textHex = "#FFFFFF"
        ) {
            val info = boundRelease ?: return@buildPillButton
            if (activeJob?.isActive == true) return@buildPillButton
            updProgressBar.visibility = View.VISIBLE
            tvUpdProg.visibility = View.VISIBLE
            tvUpdProg.setTextColor(Color.parseColor("#18B368"))
            tvUpdProg.text = tr("正在下载更新包...", "Downloading update...")
            btnInstallUpdate.isEnabled = false
            btnInstallUpdate.alpha = 0.65f
            activeJob = scope.launch {
                val res = AppUpdater.downloadUpdateApk(context, info) { dl, total ->
                    launch(Dispatchers.Main) {
                        val pct = if (total > 0L) ((dl * 100L) / total).toInt().coerceIn(0, 100) else 0
                        updProgressBar.progress = pct
                        val totStr = if (total > 0L) " / ${StoragePaths.formatBytes(total)}" else ""
                        tvUpdProg.text = "$pct% · ${StoragePaths.formatBytes(dl)}$totStr"
                    }
                }
                btnInstallUpdate.isEnabled = true
                btnInstallUpdate.alpha = 1f
                res.onSuccess { apkFile ->
                    session.dismiss()
                    AppUpdater.installApk(context, apkFile)
                }.onFailure { err ->
                    tvUpdProg.setTextColor(Color.parseColor("#D9383A"))
                    tvUpdProg.text = tr("下载失败 (${err.message})", "Download failed (${err.message})")
                    btnInstallUpdate.text = tr("在浏览器打开下载页", "Open Releases in Browser")
                    btnInstallUpdate.setOnClickListener {
                        session.dismiss()
                        onOpenUrl(info.browserFallbackUrl())
                    }
                }
            }
        }

        updateCard.addView(tvUpdTitle)
        updateCard.addView(tvUpdNotes)
        updateCard.addView(updProgressBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(8, context)
        })
        updateCard.addView(tvUpdProg)
        updateCard.addView(btnInstallUpdate, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(8, context)
        })
        outer.addView(updateCard)

        fun bindAvailableRelease(info: AppUpdater.ReleaseInfo) {
            boundRelease = info
            val sz = if (info.apkSizeBytes > 0L) " (${StoragePaths.formatBytes(info.apkSizeBytes)})" else ""
            tvUpdTitle.text = tr("发现新版本 ${info.tagName}", "New version ${info.tagName} available")
            tvUpdNotes.text = info.localizedNotes().ifBlank { tr("包含性能优化与问题修复。", "Performance improvements and fixes.") }
            btnInstallUpdate.text = tr("立即下载更新$sz", "Update Now$sz")
            updateCard.visibility = View.VISIBLE
        }

        AppUpdater.availableUpdate.value?.let { bindAvailableRelease(it) }

        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        var tvCheckTrailing: TextView? = null
        val checkRow = buildActionRow(
            context = context,
            iconKind = SheetIconKind.UPDATE_SYNC,
            iconTint = "#18B368",
            iconBg = "#E6F8EE",
            title = tr("检查版本更新", "Check for Updates"),
            subtitle = tr("连接 GitHub 获取最新正式版安装包", "Fetch latest signed APK from GitHub Releases"),
            trailingValue = if (AppUpdater.availableUpdate.value != null) {
                AppUpdater.availableUpdate.value!!.tagName
            } else {
                tr("检查", "Check")
            },
            onTrailingViewCreated = { tvCheckTrailing = it }
        ) {
            if (activeJob?.isActive == true) return@buildActionRow
            tvCheckTrailing?.text = "..."
            activeJob = scope.launch {
                when (val res = AppUpdater.checkLatestRelease(context)) {
                    is AppUpdater.CheckResult.UpdateAvailable -> {
                        tvCheckTrailing?.text = res.info.tagName
                        bindAvailableRelease(res.info)
                    }
                    is AppUpdater.CheckResult.UpToDate -> {
                        tvCheckTrailing?.text = tr("已是最新", "Latest")
                        Toast.makeText(
                            context,
                            tr("当前已是最新版本 (v${res.currentVersion})", "You're on the latest version (v${res.currentVersion})"),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    is AppUpdater.CheckResult.Error -> {
                        tvCheckTrailing?.text = tr("重试", "Retry")
                        Toast.makeText(
                            context,
                            tr("检查更新失败：${res.message}", "Update check failed: ${res.message}"),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
        outer.addView(checkRow)
        outer.addView(buildDivider(context))

        outer.addView(
            buildSwitchRow(
                context = context,
                iconKind = SheetIconKind.SELF_HEAL,
                iconTint = "#0D9488",
                iconBg = "#CCFBF1",
                title = tr("启动时自动检查更新", "Auto-Check Updates"),
                subtitle = tr("有新版本时自动弹窗提醒，平时不打扰", "Prompt automatically when a new release is out"),
                checked = DownloadRepository.isAutoCheckUpdateEnabled()
            ) { enabled ->
                DownloadRepository.setAutoCheckUpdateEnabled(enabled)
            }
        )
        outer.addView(buildDivider(context))

        outer.addView(
            buildActionRow(
                context = context,
                iconKind = SheetIconKind.HOME_TAB,
                iconTint = "#475569",
                iconBg = "#F1F5F9",
                title = tr("GitHub 开源主页", "GitHub Repository"),
                subtitle = "Dante2055/FastVideo-Android",
                trailingValue = null
            ) {
                session.dismiss()
                onOpenUrl(AppUpdater.GITHUB_REPO_URL)
            }
        )
        outer.addView(buildDivider(context))

        outer.addView(
            buildActionRow(
                context = context,
                iconKind = SheetIconKind.SHARE_NODES,
                iconTint = "#2563EB",
                iconBg = "#DBEAFE",
                title = tr("推荐给朋友", "Recommend to Friends"),
                subtitle = tr("分享项目链接给朋友", "Share project link with friends"),
                trailingValue = null
            ) {
                session.dismiss()
                AppUpdater.shareAppLink(context)
            }
        )

        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        val domainAtom = "taojinniang\u2060.\u2060cn"
        val sponsorText = SpannableStringBuilder().apply {
            if (I18n.isEnglish()) {
                append("Free forever · Exclusively sponsored by\n")
                val hlStart = length
                append("Taojinniang Douchi ($domainAtom)")
                setSpan(
                    ForegroundColorSpan(Color.parseColor("#18B368")),
                    hlStart,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                setSpan(
                    StyleSpan(Typeface.BOLD),
                    hlStart,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            } else {
                append("本软件永久免费 · 由")
                val hlStart = length
                append("桃金娘豆豉 ($domainAtom)")
                setSpan(
                    ForegroundColorSpan(Color.parseColor("#18B368")),
                    hlStart,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                setSpan(
                    StyleSpan(Typeface.BOLD),
                    hlStart,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                append("独家赞助")
            }
        }

        val botRad = dp(18, context).toFloat()
        val sponsorFooter = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10, context), dp(10, context), dp(10, context), dp(11, context))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FAFBFD"))
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, botRad, botRad, botRad, botRad)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                session.dismiss()
                onOpenUrl(if (I18n.isEnglish()) AppUpdater.SPONSOR_URL_EN else AppUpdater.SPONSOR_URL_ZH)
            }
        }
        sponsorFooter.addView(TextView(context).apply {
            text = sponsorText
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
            setLineSpacing(dp(2, context).toFloat(), 1f)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        outer.addView(sponsorFooter, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        return outer
    }
}
