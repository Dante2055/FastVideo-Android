package com.jinbit.fastvideo.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.Keep
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlin.math.abs
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.BookmarkItem
import com.jinbit.fastvideo.model.SniffedMediaGroup
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.net.HttpClients
import com.jinbit.fastvideo.sniffer.AdBlocker
import com.jinbit.fastvideo.sniffer.HlsSniffer
import com.jinbit.fastvideo.sniffer.MediaRequestPolicy

class BrowserViewController(
    private val context: Context,
    private val onLanguageChanged: () -> Unit = {},
    private val onDownloadEnqueued: () -> Unit
) {

    @Keep
    private inner class FastVideoJsBridge(
        private val sniffer: HlsSniffer,
        private val tabProvider: () -> TabSession
    ) {
        @JavascriptInterface
        fun onMediaDetected(mediaUrl: String?, pageUrl: String?, pageTitle: String?) {
            if (mediaUrl.isNullOrBlank()) return
            sniffer.inspectCandidateUrl(
                candidateUrl = mediaUrl,
                pageUrl = pageUrl.orEmpty(),
                pageTitle = pageTitle,
                requestHeaders = null
            )
        }

        @JavascriptInterface
        fun onPageMeta(pageUrl: String?, pageTitle: String?, thumbUrl: String?, cctvGuid: String?) {
            val tabRef = tabProvider()
            val u = pageUrl.orEmpty()
            if (u.isNotBlank()) {
                mainHandler.post {
                    if (u != tabRef.currentUrl) {
                        val nextKey = pageDismissKey(u)
                        if (nextKey != tabRef.lastSniffPageKey) {
                            tabRef.lastSniffPageKey = nextKey
                            tabRef.isSniffBarDismissed = false
                        }
                        tabRef.currentUrl = u
                        sniffer.onPageReset(u)
                        if (currentTab()?.id == tabRef.id) {
                            if (!urlInput.hasFocus()) {
                                urlInput.setText(u)
                            }
                            updateBookmarkStarUi()
                        }
                    }
                }
            }
            sniffer.updatePageMetadata(u, pageTitle, thumbUrl)
            if (!cctvGuid.isNullOrBlank()) {
                sniffer.inspectCctvPid(cctvGuid, u, pageTitle)
            }
        }
    }

    private inner class TabSession(
        val id: Int,
        val webView: WebView,
        val sniffer: HlsSniffer,
        var isHomeVisible: Boolean = true,
        var isLoading: Boolean = false,
        var currentUrl: String = "",
        var currentTitle: String = tr("起始页", "Start Page"),
        var pendingLoadUrl: String = "",
        var pageStartedForLoad: Boolean = false,
        var autoRetryCount: Int = 0,
        var connectWatchdog: Runnable? = null,
        var isSniffBarDismissed: Boolean = false,
        var lastSniffPageKey: String = ""
    )

    private enum class AddressActionState { RELOAD, STOP, GO }
    private enum class ToolbarIconKind { HOME, MORE_VERT, CLEAR_INPUT, STAR_OUTLINE, STAR_FILLED }

    /**
     * Pull-to-refresh wrapper tailored for video WebViews:
     * never steals multi-touch pinch-zoom or horizontal `<video>` progress scrubbing.
     */
    private inner class SmartWebSwipeRefreshLayout(ctx: Context) : SwipeRefreshLayout(ctx) {
        private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var disallowThisGesture = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (ev.pointerCount > 1) {
                disallowThisGesture = true
                return false
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    disallowThisGesture = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    disallowThisGesture = true
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (disallowThisGesture) return false
                    val dx = abs(ev.x - downX)
                    val dy = abs(ev.y - downY)
                    if (dx > touchSlop && dx * 1.15f > dy) {
                        disallowThisGesture = true
                        return false
                    }
                }
            }
            if (disallowThisGesture) return false
            return super.onInterceptTouchEvent(ev)
        }
    }

    val rootView: FrameLayout = FrameLayout(context)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tabs = ArrayList<TabSession>()
    private var activeTabIndex = 0
    private var tabIdSeq = 1
    private var isActivityResumed: Boolean = true
    private var isBrowserNavSelected: Boolean = true

    private lateinit var topBar: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var btnClearUrl: ImageView
    private lateinit var btnReload: ImageView
    private var currentActionState: AddressActionState = AddressActionState.RELOAD
    private lateinit var btnBookmark: ImageView
    private var lastBookmarkIconKind: ToolbarIconKind? = null
    private lateinit var btnTabCount: TextView
    private lateinit var menuWrap: FrameLayout
    private lateinit var btnMenu: ImageView
    private lateinit var dotMenuSniff: View
    private lateinit var webProgressBar: ProgressBar
    private lateinit var swipeRefresh: SmartWebSwipeRefreshLayout
    private lateinit var webContainer: FrameLayout
    private lateinit var startPageOverlay: ScrollView
    private lateinit var bookmarksGrid: GridLayout
    private lateinit var tvHomeSubtitle: TextView
    private lateinit var tvHomeBmTitle: TextView
    private lateinit var tvHomeReorder: TextView
    private lateinit var tvHomeAddBm: TextView
    private lateinit var floatingSniffBar: LinearLayout
    private lateinit var tvFloatingSniffText: TextView
    private var activeSniffSheet: SniffBottomSheet? = null
    private val stopRefreshSpinnerRunnable = Runnable {
        if (::swipeRefresh.isInitialized && swipeRefresh.isRefreshing) {
            swipeRefresh.isRefreshing = false
        }
    }

    fun refreshLanguageTexts() {
        urlInput.hint = tr("搜索或输入网址", "Search or enter URL")
        tvHomeSubtitle.text = tr("网页视频嗅探 · 在线直接播放 · 多线程下载", "Ad-free video sniffer · Instant stream · Multi-thread download")
        tvHomeBmTitle.text = tr("常用书签", "Bookmarks")
        tvHomeReorder.text = tr("⇅ 排序管理", "⇅ Reorder")
        tvHomeAddBm.text = tr("+ 添加书签", "+ Add")
        syncActiveTabUi()
    }

    init {
        buildBrowserLayout()
        createNewTab(initialUrl = null, switchToIt = true)
    }

    private fun buildBrowserLayout() {
        val pageCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }

        // Focus-sink topBar: uniform 44dp vertical alignment across all controls!
        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setBackgroundColor(Color.WHITE)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val btnHome = toolbarVectorBtn(ToolbarIconKind.HOME, widthDp = 42, contentDesc = tr("主页", "Home")) {
            dismissUrlInputAndKeyboard()
            val tab = currentTab() ?: return@toolbarVectorBtn
            tab.connectWatchdog?.let { mainHandler.removeCallbacks(it) }
            tab.pendingLoadUrl = ""
            tab.webView.stopLoading()
            tab.isLoading = false
            webProgressBar.visibility = View.GONE
            pauseWebViewMedia(tab.webView)
            tab.isHomeVisible = true
            syncActiveTabUi()
        }

        val addressBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F1F3F6"))
                cornerRadius = dp(22).toFloat()
            }
            setPadding(dp(14), 0, dp(2), 0)
        }

        urlInput = EditText(context).apply {
            hint = tr("搜索或输入网址", "Search or enter URL")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(Color.parseColor("#1A1D1F"))
            setHintTextColor(Color.parseColor("#8A9099"))
            background = null
            isSingleLine = true
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, dp(4), 0)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
            setOnFocusChangeListener { _, hasFocus ->
                updateUrlActionIcons(hasFocus)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    updateUrlActionIcons(hasFocus())
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    val textNow = text?.toString().orEmpty()
                    dismissUrlInputAndKeyboard()
                    loadFromInput(textNow)
                    true
                } else {
                    false
                }
            }
        }

        btnClearUrl = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(createToolbarVectorDrawable(ToolbarIconKind.CLEAR_INPUT))
            contentDescription = tr("清空网址", "Clear URL")
            visibility = View.GONE
            applyBorderlessRipple()
            setOnClickListener {
                urlInput.setText("")
                urlInput.requestFocus()
            }
        }

        btnReload = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(createAddressActionDrawable(AddressActionState.RELOAD))
            contentDescription = tr("刷新网页", "Reload")
            applyBorderlessRipple()
            setOnClickListener {
                when {
                    urlInput.hasFocus() -> {
                        val typed = urlInput.text?.toString().orEmpty()
                        dismissUrlInputAndKeyboard()
                        loadFromInput(typed)
                    }
                    else -> {
                        val tab = currentTab() ?: return@setOnClickListener
                        if (tab.isHomeVisible) return@setOnClickListener
                        if (tab.isLoading) {
                            tab.connectWatchdog?.let { mainHandler.removeCallbacks(it) }
                            tab.pendingLoadUrl = ""
                            tab.webView.stopLoading()
                            tab.isLoading = false
                            webProgressBar.visibility = View.GONE
                            swipeRefresh.isRefreshing = false
                            updateUrlActionIcons(false)
                        } else {
                            animate().rotationBy(360f).setDuration(420L).start()
                            triggerReloadActiveTab(showSwipeSpinner = false)
                        }
                    }
                }
            }
        }

        addressBox.addView(urlInput, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        addressBox.addView(btnClearUrl, LinearLayout.LayoutParams(dp(34), dp(42)))
        addressBox.addView(btnReload, LinearLayout.LayoutParams(dp(42), dp(42)))

        btnBookmark = toolbarVectorBtn(
            ToolbarIconKind.STAR_OUTLINE,
            widthDp = 42,
            contentDesc = tr("收藏当前网页", "Bookmark this page")
        ) {
            onBookmarkStarClicked()
        }
        lastBookmarkIconKind = ToolbarIconKind.STAR_OUTLINE

        btnTabCount = TextView(context).apply {
            text = "1"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setTextColor(Color.parseColor("#1A1D1F"))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dpF(5.5f)
                setStroke(dpF(2.0f).toInt().coerceAtLeast(2), Color.parseColor("#22262A"))
            }
            setOnClickListener { showTabsDialog() }
        }
        val tabWrap = FrameLayout(context).apply {
            applyBorderlessRipple()
            setOnClickListener { showTabsDialog() }
            addView(btnTabCount, FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER))
        }

        btnMenu = toolbarVectorBtn(ToolbarIconKind.MORE_VERT, widthDp = 36, contentDesc = tr("更多菜单", "More menu")) {
            showBrowserMenu()
        }
        dotMenuSniff = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#18B368"))
                setStroke(dp(1).coerceAtLeast(2), Color.WHITE)
            }
            visibility = View.GONE
        }
        menuWrap = FrameLayout(context).apply {
            addView(btnMenu, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(
                dotMenuSniff,
                FrameLayout.LayoutParams(dp(9), dp(9), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(8)
                    rightMargin = dp(4)
                }
            )
        }

        topBar.addView(btnHome, LinearLayout.LayoutParams(dp(42), dp(44)))
        topBar.addView(addressBox, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
            leftMargin = dp(2)
            rightMargin = dp(2)
        })
        topBar.addView(btnBookmark, LinearLayout.LayoutParams(dp(42), dp(44)))
        topBar.addView(tabWrap, LinearLayout.LayoutParams(dp(40), dp(44)))
        topBar.addView(menuWrap, LinearLayout.LayoutParams(dp(36), dp(44)))

        pageCol.addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        webProgressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            val bg = ColorDrawable(Color.parseColor("#E8EEF3"))
            val fg = ClipDrawable(ColorDrawable(Color.parseColor("#18B368")), Gravity.START, ClipDrawable.HORIZONTAL)
            progressDrawable = LayerDrawable(arrayOf(bg, fg)).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            visibility = View.GONE
        }
        pageCol.addView(webProgressBar, LinearLayout.LayoutParams(MATCH_PARENT, dp(3)))

        val contentStack = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#F5F7FA"))
        }
        webContainer = FrameLayout(context)
        swipeRefresh = SmartWebSwipeRefreshLayout(context).apply {
            setColorSchemeColors(Color.parseColor("#18B368"))
            setProgressBackgroundColorSchemeColor(Color.WHITE)
            setDistanceToTriggerSync(dp(105))
            setOnChildScrollUpCallback { _, _ ->
                val tab = currentTab()
                if (tab == null || tab.isHomeVisible || tab.currentUrl.isBlank()) {
                    true
                } else {
                    tab.webView.scrollY > 0 || tab.webView.canScrollVertically(-1)
                }
            }
            setOnRefreshListener {
                dismissUrlInputAndKeyboard()
                triggerReloadActiveTab(showSwipeSpinner = true)
            }
            addView(webContainer, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        contentStack.addView(swipeRefresh, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        startPageOverlay = buildStartPage()
        contentStack.addView(startPageOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        floatingSniffBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EE18B368"))
                cornerRadius = dp(24).toFloat()
            }
            elevation = dp(6).toFloat()
            visibility = View.GONE
            setOnClickListener { openSniffSheet() }
        }
        tvFloatingSniffText = TextView(context).apply {
            text = tr("▶ 已嗅探到视频 · 点击选择清晰度播放 / 下载", "▶ Video detected · Tap to play or download")
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val btnDismissPill = TextView(context).apply {
            text = "✕"
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(10), dp(2), dp(4), dp(2))
            setOnClickListener {
                val tab = currentTab()
                if (tab != null) {
                    tab.isSniffBarDismissed = true
                    updateSniffIndicators(tab.sniffer.getGroups(), false)
                } else {
                    floatingSniffBar.visibility = View.GONE
                }
            }
        }
        floatingSniffBar.addView(tvFloatingSniffText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        floatingSniffBar.addView(btnDismissPill)

        contentStack.addView(
            floatingSniffBar,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
                leftMargin = dp(16)
                rightMargin = dp(16)
                bottomMargin = dp(14)
            }
        )

        pageCol.addView(contentStack, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        rootView.addView(pageCol, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun triggerReloadActiveTab(showSwipeSpinner: Boolean) {
        val tab = currentTab() ?: run {
            swipeRefresh.isRefreshing = false
            return
        }
        if (tab.isHomeVisible || tab.currentUrl.isBlank()) {
            swipeRefresh.isRefreshing = false
            return
        }
        mainHandler.removeCallbacks(stopRefreshSpinnerRunnable)
        tab.connectWatchdog?.let { mainHandler.removeCallbacks(it) }
        tab.isLoading = true
        tab.pendingLoadUrl = tab.currentUrl
        tab.pageStartedForLoad = false
        tab.autoRetryCount = 0
        if (showSwipeSpinner) {
            swipeRefresh.isRefreshing = true
            mainHandler.postDelayed(stopRefreshSpinnerRunnable, 6000L)
        }
        if (currentTab()?.id == tab.id) {
            webProgressBar.progress = 15
            webProgressBar.visibility = View.VISIBLE
            updateUrlActionIcons(false)
        }
        tab.webView.reload()
    }

    private fun updateUrlActionIcons(hasFocus: Boolean) {
        val hasText = !urlInput.text.isNullOrEmpty()
        btnClearUrl.visibility = if (hasFocus && hasText) View.VISIBLE else View.GONE

        val tab = currentTab()
        val nextState = when {
            hasFocus -> AddressActionState.GO
            tab != null && !tab.isHomeVisible && tab.isLoading -> AddressActionState.STOP
            else -> AddressActionState.RELOAD
        }
        btnReload.visibility = if (!hasFocus && tab?.isHomeVisible == true) View.INVISIBLE else View.VISIBLE
        if (nextState != currentActionState) {
            currentActionState = nextState
            btnReload.rotation = 0f
            btnReload.setImageDrawable(createAddressActionDrawable(nextState))
            btnReload.contentDescription = when (nextState) {
                AddressActionState.GO -> tr("前往网址", "Go")
                AddressActionState.STOP -> tr("停止加载", "Stop")
                AddressActionState.RELOAD -> tr("刷新网页", "Reload")
            }
        }
    }

    private fun buildStartPage(): ScrollView {
        val sv = ScrollView(context).apply {
            setBackgroundColor(Color.parseColor("#F5F7FA"))
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(42), dp(20), dp(28))
        }

        val heroIcon = android.widget.ImageView(context).apply {
            setImageResource(com.jinbit.fastvideo.R.drawable.brand_hero_icon)
            clipToOutline = true
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
            }
        }
        col.addView(heroIcon, LinearLayout.LayoutParams(dp(76), dp(76)).apply {
            bottomMargin = dp(12)
        })

        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val logoTitle = TextView(context).apply {
            text = "FastVideo"
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val verName = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        titleRow.addView(logoTitle)
        if (verName.isNotBlank()) {
            val verBadge = TextView(context).apply {
                text = "v$verName"
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#E8F8F0"))
                    cornerRadius = dp(10).toFloat()
                }
            }
            titleRow.addView(verBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                leftMargin = dp(8)
            })
        }
        val sub = TextView(context).apply {
            text = tr("网页视频嗅探 · 在线直接播放 · 多线程下载", "Ad-free video sniffer · Instant stream · Multi-thread download")
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(6), 0, dp(28))
        }.also { tvHomeSubtitle = it }
        col.addView(titleRow)
        col.addView(sub)

        val bmHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(10))
        }
        bmHeader.addView(TextView(context).apply {
            text = tr("常用书签", "Bookmarks")
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        }.also { tvHomeBmTitle = it }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        bmHeader.addView(TextView(context).apply {
            text = tr("⇅ 排序管理", "⇅ Reorder")
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.8f)
            setPadding(dp(8), dp(4), dp(12), dp(4))
            setOnClickListener { showBookmarksListDialog() }
        }.also { tvHomeReorder = it })

        bmHeader.addView(TextView(context).apply {
            text = tr("+ 添加书签", "+ Add")
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(4), dp(2), dp(4))
            setOnClickListener { showAddBookmarkDialog("", "") }
        }.also { tvHomeAddBm = it })
        col.addView(bmHeader, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        bookmarksGrid = GridLayout(context).apply {
            columnCount = 4
        }
        col.addView(bookmarksGrid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sv.addView(col, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        refreshBookmarksGrid()
        return sv
    }

    private fun refreshBookmarksGrid() {
        bookmarksGrid.removeAllViews()
        val items = DownloadRepository.getBookmarks()
        items.forEachIndexed { idx, item ->
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(6), dp(14), dp(6), dp(12))
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(1), Color.parseColor("#EAEFF4"))
                }
                elevation = dp(1).toFloat()
                isClickable = true
                isFocusable = true
                setOnClickListener { loadUrlInActiveTab(item.url) }
                setOnLongClickListener { v ->
                    BrowserSheets.showBookmarkQuickActionsPopover(
                        context = context,
                        anchorView = v,
                        items = items,
                        idx = idx,
                        onOpenUrl = { url -> loadUrlInActiveTab(url) },
                        onBookmarksChanged = { refreshBookmarksGrid() }
                    )
                    true
                }
            }
            val badgeHex = BrowserSheets.bookmarkBadgeHex(item.url)
            val badge = TextView(context).apply {
                text = item.title.trim().take(1).uppercase()
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor(badgeHex))
                }
            }
            val tvName = TextView(context).apply {
                text = item.title
                setTextColor(Color.parseColor("#1F2429"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                textAlignment = View.TEXT_ALIGNMENT_CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(2), dp(9), dp(2), 0)
            }
            card.addView(badge, LinearLayout.LayoutParams(dp(44), dp(44)))
            card.addView(tvName, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = WRAP_CONTENT
                columnSpec = GridLayout.spec(idx % 4, 1f)
                setMargins(dp(5), dp(5), dp(5), dp(5))
            }
            bookmarksGrid.addView(card, lp)
        }
        if (::btnBookmark.isInitialized) {
            updateBookmarkStarUi()
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createNewTab(initialUrl: String?, switchToIt: Boolean) {
        lateinit var tabRef: TabSession
        val sniffer = HlsSniffer { groups, latest ->
            mainHandler.post {
                if (currentTab()?.id == tabRef.id) {
                    updateSniffIndicators(groups, latest != null)
                    activeSniffSheet?.onGroupsUpdated()
                }
            }
        }

        val wv = WebView(context)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

        // Touching the webpage automatically dismisses address bar editing & keyboard!
        wv.setOnTouchListener { _, _ ->
            if (urlInput.hasFocus()) {
                dismissUrlInputAndKeyboard()
                if (!tabRef.isHomeVisible) {
                    urlInput.setText(tabRef.currentUrl)
                }
            }
            false
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            userAgentString = HttpClients.DEFAULT_UA
        }

        wv.addJavascriptInterface(FastVideoJsBridge(sniffer) { tabRef }, "FastVideoBridge")

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val target = request.url?.toString().orEmpty()
                if (AdBlocker.shouldBlockNavigation(tabRef.currentUrl, target)) {
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                val reqUrl = uri?.toString().orEmpty()
                if (AdBlocker.isAdUri(uri, reqUrl)) {
                    return AdBlocker.emptyResponse(reqUrl)
                }
                val reqHeaders = request.requestHeaders
                if (MediaRequestPolicy.classifyRequest(reqUrl, reqHeaders) != MediaRequestPolicy.CandidateKind.NONE) {
                    sniffer.inspectCandidateUrl(
                        candidateUrl = reqUrl,
                        pageUrl = tabRef.currentUrl,
                        pageTitle = tabRef.currentTitle,
                        requestHeaders = reqHeaders
                    )
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                val u = url.orEmpty()
                if (u == "about:blank" && tabRef.pendingLoadUrl.isNotBlank() && !tabRef.pageStartedForLoad) {
                    return
                }
                tabRef.connectWatchdog?.let { mainHandler.removeCallbacks(it) }
                if ((u.startsWith("http://") || u.startsWith("https://")) && u != tabRef.currentUrl) {
                    tabRef.currentTitle = ""
                }
                val nextKey = pageDismissKey(u)
                if (nextKey != tabRef.lastSniffPageKey) {
                    tabRef.lastSniffPageKey = nextKey
                    tabRef.isSniffBarDismissed = false
                }
                tabRef.pageStartedForLoad = true
                tabRef.currentUrl = u
                tabRef.isLoading = true
                sniffer.onPageReset(u)
                if (currentTab()?.id == tabRef.id) {
                    dismissUrlInputAndKeyboard()
                    urlInput.setText(u)
                    if (webProgressBar.progress < 18) webProgressBar.progress = 18
                    webProgressBar.visibility = View.VISIBLE
                    updateUrlActionIcons(false)
                    updateBookmarkStarUi()
                }
                injectMediaHookJs(view, runInitialSweep = false)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                super.onReceivedError(view, request, error)
                if (!request.isForMainFrame) return
                val failedUrl = request.url?.toString().orEmpty()
                val transient = when (error.errorCode) {
                    ERROR_HOST_LOOKUP,
                    ERROR_CONNECT,
                    ERROR_IO,
                    ERROR_TIMEOUT,
                    ERROR_UNKNOWN -> true
                    else -> false
                }
                if (transient &&
                    (failedUrl.startsWith("http://") || failedUrl.startsWith("https://")) &&
                    tabRef.autoRetryCount < 1
                ) {
                    tabRef.autoRetryCount++
                    mainHandler.postDelayed({
                        if (!tabRef.isHomeVisible) {
                            loadUrlInTab(tabRef, failedUrl, resetRetry = false)
                        }
                    }, 350L)
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                val u = url.orEmpty()
                if (u == "about:blank" && tabRef.pendingLoadUrl.isNotBlank() && !tabRef.pageStartedForLoad) {
                    return
                }
                tabRef.connectWatchdog?.let { mainHandler.removeCallbacks(it) }
                tabRef.pendingLoadUrl = ""
                tabRef.currentUrl = u
                tabRef.isLoading = false
                tabRef.currentTitle = view.title.orEmpty().ifBlank { u }
                sniffer.updatePageMetadata(u, view.title)
                if (currentTab()?.id == tabRef.id) {
                    if (!urlInput.hasFocus()) {
                        urlInput.setText(u)
                    }
                    webProgressBar.visibility = View.GONE
                    mainHandler.removeCallbacks(stopRefreshSpinnerRunnable)
                    swipeRefresh.isRefreshing = false
                    updateUrlActionIcons(urlInput.hasFocus())
                    updateBookmarkStarUi()
                }
                injectMediaHookJs(view, runInitialSweep = true)
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                val vUrl = view?.url.orEmpty()
                if (!tabRef.pageStartedForLoad && tabRef.pendingLoadUrl.isNotBlank() &&
                    newProgress == 100 && (vUrl.isBlank() || vUrl == "about:blank")
                ) {
                    return
                }
                val loadingNow = newProgress in 1..99 || (!tabRef.pageStartedForLoad && tabRef.pendingLoadUrl.isNotBlank())
                val stateFlipped = (tabRef.isLoading != loadingNow)
                tabRef.isLoading = loadingNow
                if (currentTab()?.id == tabRef.id) {
                    webProgressBar.progress = if (loadingNow) newProgress.coerceAtLeast(15) else newProgress
                    webProgressBar.visibility = if (loadingNow) View.VISIBLE else View.GONE
                    if (newProgress >= 85 && swipeRefresh.isRefreshing) {
                        mainHandler.removeCallbacks(stopRefreshSpinnerRunnable)
                        swipeRefresh.isRefreshing = false
                    }
                    if (stateFlipped) {
                        updateUrlActionIcons(urlInput.hasFocus())
                    }
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) {
                    tabRef.currentTitle = title
                    sniffer.updatePageMetadata(tabRef.currentUrl, title)
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                if (!isUserGesture || view == null) return false
                val hit = view.hitTestResult
                if (hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                    hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
                ) {
                    val target = hit.extra.orEmpty()
                    if (target.startsWith("http://") || target.startsWith("https://")) {
                        if (!AdBlocker.shouldBlockNavigation(tabRef.currentUrl, target)) {
                            loadUrlInTab(tabRef, target)
                        }
                        return false
                    }
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val tempWv = WebView(context)
                var handled = false
                fun cleanupTemp() {
                    try {
                        tempWv.stopLoading()
                        tempWv.webViewClient = WebViewClient()
                        tempWv.destroy()
                    } catch (_: Exception) {
                    }
                }
                fun routePopupUrl(rawUrl: String?) {
                    if (handled) return
                    val target = rawUrl.orEmpty()
                    if (target.isBlank() || target == "about:blank") return
                    handled = true
                    cleanupTemp()
                    if ((target.startsWith("http://") || target.startsWith("https://")) &&
                        !AdBlocker.shouldBlockNavigation(tabRef.currentUrl, target)
                    ) {
                        loadUrlInTab(tabRef, target)
                    }
                }
                tempWv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                        routePopupUrl(request.url?.toString())
                        return true
                    }

                    override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) {
                        routePopupUrl(url)
                    }
                }
                transport.webView = tempWv
                resultMsg.sendToTarget()
                mainHandler.postDelayed({
                    if (!handled) {
                        handled = true
                        cleanupTemp()
                    }
                }, 4000L)
                return true
            }
        }

        tabRef = TabSession(
            id = tabIdSeq++,
            webView = wv,
            sniffer = sniffer,
            isHomeVisible = initialUrl.isNullOrBlank()
        )
        tabs.add(tabRef)
        if (switchToIt) {
            activeTabIndex = tabs.lastIndex
            syncActiveTabUi()
        } else {
            btnTabCount.text = tabs.size.toString()
        }
        if (!initialUrl.isNullOrBlank()) {
            loadUrlInTab(tabRef, initialUrl)
        }
    }

    private fun injectMediaHookJs(view: WebView, runInitialSweep: Boolean = true) {
        val adEnabled = if (AdBlocker.enabled) "true" else "false"
        val doSweep = if (runInitialSweep) "true" else "false"
        val js = """
            (function() {
                var AD_RE = /${AdBlocker.jsAdRegexPattern}/i;
                var NAV_AD_RE = /\/out\/|aff_id=|popunder=|utm_medium=cams|utm_campaign=cams/i;

                try {
                    window.open = function(u) {
                        if (!u || typeof u !== 'string') return null;
                        if ($adEnabled && navigator.userActivation && !navigator.userActivation.isActive) return null;
                        var abs = '';
                        try { abs = new URL(u, location.href).href; } catch(e) { return null; }
                        if (abs.indexOf('http://') !== 0 && abs.indexOf('https://') !== 0) return null;
                        if ($adEnabled && (AD_RE.test(abs) || NAV_AD_RE.test(abs))) return null;
                        location.href = abs;
                        return null;
                    };
                } catch(e) {}

                function injectCssInto(root) {
                    if (!$adEnabled || !root) return;
                    var target = null;
                    if (root.nodeType === 9) {
                        target = root.head || (root.documentElement && root.documentElement.tagName === 'HTML' ? root.documentElement : null);
                    } else if (root.nodeType === 11) {
                        target = root;
                    }
                    if (!target || !target.appendChild) return;
                    if ((root.getElementById && root.getElementById('__fv_adblock_style')) ||
                        (root.querySelector && root.querySelector('#__fv_adblock_style'))) {
                        return;
                    }
                    var st = document.createElement('style');
                    st.id = '__fv_adblock_style';
                    st.textContent = [
                        'iframe[src*="xlivrdr"], iframe[src*="myavlive"], iframe[src*="rmhfrtnd"], iframe[src*="mnaspm"],',
                        'iframe[src*="doppio"], iframe[src*="strpst"], iframe[src*="stripchat"], iframe[src*="chaturbate"],',
                        'iframe[src*="tsyndicate"], iframe[src*="tscprts"], iframe[src*="exoclick"], iframe[src*="magsrv"], iframe[src*="realsrv"],',
                        'iframe[src*="juicyads"], iframe[src*="adsterra"], iframe[src*="clickadilla"], iframe[src*="traffic"],',
                        'iframe[src*="lovense"], iframe[src*="bongacams"], iframe[src*="livejasmin"], iframe[src*="spot_id="],',
                        'img[src*="doppiocdn"], img[src*="strpst"], img[src*="bcrncdn"], video[src*="doppiocdn"], video[src*="bcrncdn"],',
                        '[id*="exo_"], [class*="exo-native"], [id*="ts_ad"], [class*="ts-outstream"], [class*="popunder"] {',
                        '  display: none !important; visibility: hidden !important; height: 0 !important; max-height: 0 !important; overflow: hidden !important; pointer-events: none !important;',
                        '}'
                    ].join('\n');
                    target.appendChild(st);
                }
                injectCssInto(document);

                function killNode(el) {
                    if (!el) return;
                    try {
                        var vids = el.querySelectorAll ? el.querySelectorAll('video, audio') : [];
                        for (var k = 0; k < vids.length; k++) {
                            try { vids[k].pause(); vids[k].removeAttribute('src'); vids[k].load(); } catch(e) {}
                        }
                        el.remove();
                    } catch(e) {}
                }

                function isSiteNavigationOrUi(el) {
                    if (!el || !el.querySelectorAll) return false;
                    if (el.closest && el.closest('header, nav, form, [role="navigation"], [role="menu"], [role="dialog"], [aria-modal="true"]')) {
                        return true;
                    }
                    if (el.querySelector('header, nav, form, input, select, textarea, [role="navigation"], [role="menu"], [role="dialog"]')) {
                        return true;
                    }
                    var links = el.querySelectorAll('a[href]');
                    for (var i = 0; i < links.length; i++) {
                        var h = (links[i].getAttribute('href') || '').trim();
                        if (!h || h === '#' || h.indexOf('javascript:') === 0) continue;
                        if (h.charAt(0) === '/' && h.indexOf('//') !== 0 && h.indexOf('/out/') === -1) return true;
                        if (location.hostname && h.indexOf(location.hostname) !== -1 && h.indexOf('/out/') === -1) return true;
                    }
                    return false;
                }

                function isProtectedMoviePlayer(el) {
                    if (!el || !el.querySelector) return false;
                    if (el.id === 'player' || (el.classList && el.classList.contains('plyr'))) return true;
                    if (el.querySelector('.plyr, #player, video#player, .video-js, .jwplayer, .dplayer, .artplayer-app')) return true;
                    var pfs = el.querySelectorAll('iframe[allowfullscreen]');
                    for (var i = 0; i < pfs.length; i++) {
                        var psrc = pfs[i].getAttribute('src') || pfs[i].getAttribute('data-src') || '';
                        if (psrc && !AD_RE.test(psrc) && pfs[i].offsetWidth >= window.innerWidth * 0.7) return true;
                    }
                    var vs = el.querySelectorAll('video');
                    for (var j = 0; j < vs.length; j++) {
                        var v = vs[j];
                        var vsrc = v.currentSrc || v.getAttribute('src') || '';
                        if (AD_RE.test(vsrc)) continue;
                        if (v.closest && v.closest('a[href]')) continue;
                        if (v.offsetWidth >= window.innerWidth * 0.72) return true;
                    }
                    return false;
                }

                function isCamCardText(txt) {
                    if (!txt || txt.length > 420) return false;
                    var hasLive = txt.indexOf('LIVE') !== -1 || txt.indexOf('直播') !== -1;
                    if (!hasLive) return false;
                    if (txt.indexOf('♀') !== -1 || txt.indexOf('⚤') !== -1 || txt.indexOf('♂') !== -1 ||
                        txt.toLowerCase().indexOf('lovense') !== -1) {
                        return true;
                    }
                    // Catch dual/multi live-cam strip ("直播 ... 直播" + close ×/✕)
                    var liveMatches = txt.match(/直播|\bLIVE\b/g);
                    if (liveMatches && liveMatches.length >= 2) return true;
                    if (/[×✕✖]/.test(txt) && txt.length < 180) return true;
                    return false;
                }

                function isDualLiveCamBanner(el) {
                    if (!el || !el.querySelectorAll) return false;
                    var badges = 0;
                    var hasClose = false;
                    var sub = el.querySelectorAll('span, div, b, i, button, svg');
                    for (var s = 0; s < sub.length && s < 60; s++) {
                        var t = (sub[s].textContent || '').trim();
                        if (t === '直播' || t === 'LIVE') badges++;
                        if (t === '×' || t === '✕' || t === '✖' || t.toLowerCase() === 'close') hasClose = true;
                    }
                    if (badges >= 2) return true;
                    if (badges >= 1 && (hasClose || el.querySelectorAll('video').length >= 2)) return true;
                    return false;
                }

                function hasCamVisualMedia(el) {
                    if (!el || !el.querySelector) return false;
                    if (el.querySelector('video, iframe, canvas')) return true;
                    var imgs = el.querySelectorAll('img');
                    for (var m = 0; m < imgs.length; m++) {
                        if (imgs[m].offsetWidth >= 88 || imgs[m].offsetHeight >= 68) return true;
                    }
                    return false;
                }

                var cleanSeen = window.__fvCleanSeen || (window.__fvCleanSeen = typeof WeakSet !== 'undefined' ? new WeakSet() : null);

                function sweepRoot(root) {
                    if (!$adEnabled || !root || !root.querySelectorAll) return;
                    injectCssInto(root);

                    var iframes = root.querySelectorAll('iframe');
                    for (var i = 0; i < iframes.length; i++) {
                        var f = iframes[i];
                        if (f.closest && f.closest('.plyr, #player, .MacPlayer, .myui-player__item')) continue;
                        var src = f.getAttribute('src') || f.getAttribute('data-src') || '';
                        var idCls = (f.id || '') + ' ' + (f.className || '');
                        var h = f.offsetHeight || parseInt(f.getAttribute('height') || '0', 10);
                        var allowFs = f.hasAttribute('allowfullscreen') || f.hasAttribute('webkitallowfullscreen');
                        var fcs = (!allowFs && (!src || src === 'about:blank')) ? window.getComputedStyle(f) : null;
                        var isBlankOverlay = fcs &&
                            (fcs.position === 'fixed' || fcs.position === 'absolute') &&
                            parseInt(fcs.zIndex || '0', 10) >= 9999;
                        if (AD_RE.test(src) || AD_RE.test(idCls) || isBlankOverlay ||
                            (!allowFs && (!src || src === 'about:blank') && h > 0 && h <= 320)) {
                            killNode(f);
                        }
                    }

                    var nodes = root.querySelectorAll('div, aside, section, ins, a');
                    for (var j = 0; j < nodes.length; j++) {
                        var el = nodes[j];
                        if (!el.isConnected || el.hidden) continue;
                        if (el.closest && el.closest('[hidden], template')) continue;
                        if (el.shadowRoot) sweepRoot(el.shadowRoot);
                        if (cleanSeen && cleanSeen.has(el)) continue;

                        if (el.tagName === 'A') {
                            var href = el.getAttribute('href') || '';
                            if (href && (AD_RE.test(href) || href.indexOf('/out/') !== -1) && el.querySelector('img, video, picture, canvas')) {
                                killNode(el);
                            } else if (cleanSeen) {
                                cleanSeen.add(el);
                            }
                            continue;
                        }

                        if (el.childElementCount > 28) continue;

                        var cs = window.getComputedStyle(el);
                        if (!el.id && !el.className &&
                            (cs.position === 'fixed' || cs.position === 'absolute') &&
                            parseInt(cs.zIndex || '0', 10) >= 900) {
                            var r0 = el.getBoundingClientRect();
                            var isInvisible = parseFloat(cs.opacity || '1') < 0.05 ||
                                cs.backgroundColor === 'transparent' || cs.backgroundColor === 'rgba(0, 0, 0, 0)';
                            if (isInvisible && r0.width >= window.innerWidth * 0.5 && r0.height >= window.innerHeight * 0.4 &&
                                (el.textContent || '').trim() === '' &&
                                !el.querySelector('video, iframe, input, button, img, canvas, svg')) {
                                killNode(el);
                                continue;
                            }
                        }

                        var isFixed = cs.position === 'fixed' || cs.position === 'sticky';
                        var h2 = el.offsetHeight;
                        if (!isFixed && (h2 <= 40 || h2 >= 460)) {
                            if (cleanSeen && h2 > 0) cleanSeen.add(el);
                            continue;
                        }

                        var rawTxt = (el.textContent || '').trim();
                        var explicitCamToken = rawTxt.indexOf('♀') !== -1 || rawTxt.indexOf('⚤') !== -1 ||
                            rawTxt.indexOf('♂') !== -1 || rawTxt.toLowerCase().indexOf('lovense') !== -1;
                        var camVisual = explicitCamToken || hasCamVisualMedia(el);
                        var hasSuspiciousSignal = (camVisual && (isCamCardText(rawTxt) || isDualLiveCamBanner(el))) ||
                            (isFixed && camVisual && (rawTxt.indexOf('直播') !== -1 || /\bLIVE\b/.test(rawTxt) || el.querySelector('video') !== null));
                        if (!hasSuspiciousSignal) {
                            if (cleanSeen && h2 > 0) cleanSeen.add(el);
                            continue;
                        }

                        if (isProtectedMoviePlayer(el) || isSiteNavigationOrUi(el)) {
                            if (cleanSeen) cleanSeen.add(el);
                            continue;
                        }

                        if (isFixed && camVisual) {
                            var rect = el.getBoundingClientRect();
                            if (rect.height > 30 && rect.height < 380 && rect.top > window.innerHeight * 0.35) {
                                killNode(el);
                                continue;
                            }
                        }
                        if (h2 > 40 && h2 < 460 && camVisual && (isCamCardText(rawTxt) || isDualLiveCamBanner(el))) {
                            killNode(el);
                        }
                    }
                }

                function extractMetaAndReport() {
                    try {
                        var og = document.querySelector('meta[property="og:image"], meta[name="twitter:image"]');
                        var posterEl = document.querySelector('video[poster]');
                        var thumb = (posterEl && posterEl.getAttribute('poster')) || (og && og.getAttribute('content')) || '';
                        if (thumb) {
                            try { thumb = new URL(thumb, location.href).href; } catch(e) {}
                        }
                        var cGuid = '';
                        if (typeof window.guid === 'string' && /^[0-9a-f]{32}$/i.test(window.guid)) {
                            cGuid = window.guid;
                        }
                        var metaKey = location.href + '|' + (document.title || '') + '|' + thumb + '|' + cGuid;
                        if (window.__fvLastMeta !== metaKey) {
                            window.__fvLastMeta = metaKey;
                            FastVideoBridge.onPageMeta(location.href, document.title || '', thumb, cGuid);
                        }
                    } catch(e) {}
                }

                function sweepAds() {
                    if (!$adEnabled) return;
                    try { sweepRoot(document); } catch(e) {}
                }

                if (!window.__fvHooked) {
                    window.__fvHooked = true;
                    function report(u) {
                        if (!u || typeof u !== 'string' || AD_RE.test(u) || /\/preview\.mp4(\?|$)/i.test(u)) return;
                        if (u.indexOf('getHttpVideoInfo.do') !== -1 || u.indexOf('.m3u8') !== -1 || /\.(mp4|webm|mkv|mov|m4v|flv)(\?|$)/i.test(u)) {
                            try {
                                var abs = new URL(u, location.href).href;
                                if (!AD_RE.test(abs)) {
                                    FastVideoBridge.onMediaDetected(abs, location.href, document.title || '');
                                }
                            } catch(e) {}
                        }
                    }
                    var origOpen = XMLHttpRequest.prototype.open;
                    XMLHttpRequest.prototype.open = function(m, u) {
                        report(u);
                        return origOpen.apply(this, arguments);
                    };
                    if (window.fetch) {
                        var origFetch = window.fetch;
                        window.fetch = function(input) {
                            try { report(typeof input === 'string' ? input : (input && input.url)); } catch(e) {}
                            return origFetch.apply(this, arguments);
                        };
                    }
                    // Hook SPA history navigation (e.g. playlist auto-next!)
                    try {
                        var origPush = history.pushState;
                        history.pushState = function() {
                            var r = origPush.apply(this, arguments);
                            setTimeout(extractMetaAndReport, 120);
                            return r;
                        };
                        var origReplace = history.replaceState;
                        history.replaceState = function() {
                            var r = origReplace.apply(this, arguments);
                            setTimeout(extractMetaAndReport, 120);
                            return r;
                        };
                        window.addEventListener('popstate', function() {
                            setTimeout(extractMetaAndReport, 120);
                        });
                    } catch(e) {}

                    function isAdOrThumbVideo(v) {
                        if (!v) return true;
                        if (v.closest && v.closest('a[href]')) return true;
                        var w = v.offsetWidth || 0;
                        if (w > 0 && w < window.innerWidth * 0.54) return true;
                        var p = v.parentElement;
                        for (var d = 0; d < 4 && p; d++) {
                            var t = (p.textContent || '').trim();
                            if (t.length > 0 && t.length < 200 && (t.indexOf('直播') !== -1 || /\bLIVE\b/.test(t))) {
                                return true;
                            }
                            p = p.parentElement;
                        }
                        return false;
                    }

                    document.addEventListener('click', function(e) {
                        if (e.defaultPrevented) return;
                        var rawTarget = e.target;
                        var elem = (rawTarget && rawTarget.nodeType === 1) ? rawTarget : (rawTarget && rawTarget.parentElement);
                        if (!elem || !elem.closest) return;
                        var a = elem.closest('a[href]');
                        if (!a) return;
                        var tgt = (a.getAttribute('target') || '').toLowerCase();
                        if (tgt !== '_blank') return;
                        var rawHref = (a.getAttribute('href') || '').trim();
                        if (!rawHref || rawHref === '#' || rawHref.indexOf('javascript:') === 0) return;
                        var absHref = '';
                        try { absHref = new URL(rawHref, location.href).href; } catch(err) { return; }
                        if (absHref.indexOf('http://') !== 0 && absHref.indexOf('https://') !== 0) return;
                        e.preventDefault();
                        if ($adEnabled && (AD_RE.test(absHref) || NAV_AD_RE.test(absHref))) return;
                        location.href = absHref;
                    }, false);

                    document.addEventListener('loadedmetadata', function(e) {
                        if (e.target && e.target.currentSrc) {
                            if (isAdOrThumbVideo(e.target)) return;
                            report(e.target.currentSrc);
                        }
                    }, true);
                    var sweepTimer = null;
                    try {
                        var mo = new MutationObserver(function() {
                            if (document.head && !document.getElementById('__fv_adblock_style')) {
                                injectCssInto(document);
                            }
                            if (document.readyState === 'loading') return;
                            if (sweepTimer) return;
                            sweepTimer = setTimeout(function() {
                                sweepTimer = null;
                                sweepAds();
                            }, 280);
                        });
                        mo.observe(document, { childList: true, subtree: true });
                    } catch(e) {}
                    document.addEventListener('DOMContentLoaded', function() {
                        injectCssInto(document);
                        extractMetaAndReport();
                        setTimeout(sweepAds, 80);
                    });
                    setInterval(function() {
                        extractMetaAndReport();
                        var vids = document.querySelectorAll('video, source');
                        for (var i = 0; i < vids.length; i++) {
                            var v = vids[i];
                            var ownerVid = v.tagName === 'SOURCE' ? v.parentElement : v;
                            if (isAdOrThumbVideo(ownerVid)) continue;
                            report(v.currentSrc || v.src);
                        }
                    }, 2000);
                }
                if ($doSweep) {
                    extractMetaAndReport();
                    sweepAds();
                }
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    fun pauseAllWebMedia(asyncPost: Boolean = false) {
        for (t in tabs) {
            if (t.isHomeVisible) continue
            if (asyncPost) {
                t.webView.post { pauseWebViewMedia(t.webView) }
            } else {
                pauseWebViewMedia(t.webView)
            }
        }
    }

    fun onHostPause() {
        isActivityResumed = false
        pauseAllWebMedia()
        syncTabWebViewLifecycles()
    }

    fun onHostResume(isBrowserSelected: Boolean) {
        isActivityResumed = true
        isBrowserNavSelected = isBrowserSelected
        syncTabWebViewLifecycles()
    }

    fun setBrowserTabSelected(selected: Boolean) {
        isBrowserNavSelected = selected
        syncTabWebViewLifecycles()
    }

    private fun syncTabWebViewLifecycles() {
        tabs.forEachIndexed { idx, t ->
            val isActiveTab = (idx == activeTabIndex) && !t.isHomeVisible
            val shouldRun = isActivityResumed && isActiveTab && (isBrowserNavSelected || t.isLoading)
            if (shouldRun) {
                t.webView.onResume()
            } else {
                t.webView.onPause()
            }
        }
    }

    private fun pauseWebViewMedia(wv: WebView) {
        try {
            wv.evaluateJavascript(
                "(function(){var m=document.querySelectorAll('video,audio');for(var i=0;i<m.length;i++){try{m[i].pause();}catch(e){}}})();",
                null
            )
        } catch (_: Exception) {
        }
    }

    fun dismissUrlInputAndKeyboard() {
        if (!urlInput.hasFocus()) return
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(urlInput.windowToken, 0)
        urlInput.clearFocus()
        topBar.requestFocus()
        updateUrlActionIcons(false)
    }

    fun openExternalUrl(url: String) {
        dismissUrlInputAndKeyboard()
        loadUrlInActiveTab(url)
    }

    fun openOrFocusOriginUrl(url: String) {
        dismissUrlInputAndKeyboard()
        val existingIdx = tabs.indexOfFirst { !it.isHomeVisible && it.currentUrl == url }
        if (existingIdx >= 0) {
            if (existingIdx != activeTabIndex) {
                currentTab()?.let { pauseWebViewMedia(it.webView) }
                activeTabIndex = existingIdx
                syncActiveTabUi()
            }
            return
        }
        val active = currentTab()
        if (active == null || active.isHomeVisible) {
            loadUrlInActiveTab(url)
        } else {
            pauseWebViewMedia(active.webView)
            createNewTab(initialUrl = url, switchToIt = true)
        }
    }

    private fun loadFromInput(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        val url = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
            else -> "https://duckduckgo.com/?q=${android.net.Uri.encode(trimmed)}"
        }
        loadUrlInActiveTab(url)
    }

    private fun loadUrlInActiveTab(url: String) {
        val tab = currentTab() ?: return
        loadUrlInTab(tab, url)
    }

    private fun loadUrlInTab(tab: TabSession, url: String, resetRetry: Boolean = true) {
        dismissUrlInputAndKeyboard()
        tab.connectWatchdog?.let { mainHandler.removeCallbacks(it) }
        tab.isHomeVisible = false
        tab.isLoading = true
        tab.currentUrl = url
        tab.pendingLoadUrl = url
        tab.pageStartedForLoad = false
        if (resetRetry) {
            tab.autoRetryCount = 0
        }
        syncActiveTabUi()
        tab.webView.onResume()
        tab.webView.resumeTimers()
        if (currentTab()?.id == tab.id) {
            urlInput.setText(url)
            webProgressBar.progress = 15
            webProgressBar.visibility = View.VISIBLE
            updateUrlActionIcons(false)
        }
        val watchdog = Runnable {
            if (!tab.isHomeVisible && tab.isLoading && !tab.pageStartedForLoad &&
                tab.pendingLoadUrl == url && tab.autoRetryCount < 1
            ) {
                tab.autoRetryCount++
                tab.webView.stopLoading()
                tab.webView.loadUrl(url)
            }
        }
        tab.connectWatchdog = watchdog
        mainHandler.postDelayed(watchdog, 5500L)
        tab.webView.loadUrl(url)
    }

    private fun syncActiveTabUi() {
        val tab = currentTab() ?: return
        btnTabCount.text = tabs.size.toString()
        if (webContainer.childCount != 1 || webContainer.getChildAt(0) !== tab.webView) {
            webContainer.removeAllViews()
            webContainer.addView(tab.webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        if (tab.isHomeVisible) {
            startPageOverlay.visibility = View.VISIBLE
            swipeRefresh.isRefreshing = false
            swipeRefresh.isEnabled = false
            urlInput.setText("")
            floatingSniffBar.visibility = View.GONE
            updateSniffIndicators(emptyList(), false)
            updateUrlActionIcons(urlInput.hasFocus())
            refreshBookmarksGrid()
        } else {
            startPageOverlay.visibility = View.GONE
            swipeRefresh.isEnabled = true
            if (!urlInput.hasFocus()) {
                urlInput.setText(tab.currentUrl)
            }
            updateUrlActionIcons(urlInput.hasFocus())
            updateSniffIndicators(tab.sniffer.getGroups(), false)
        }
        updateBookmarkStarUi()
        syncTabWebViewLifecycles()
    }

    private fun formatTopSniffMeta(top: SniffedMediaGroup): Pair<String, String> {
        val durOrSize = when {
            top.durationSec > 0L -> StoragePaths.formatDurationSec(top.durationSec)
            top.maxEstimatedBytes > 0L -> StoragePaths.formatBytes(top.maxEstimatedBytes)
            else -> ""
        }
        val bestRes = top.bestResolutionLabel
        val metaParts = buildList {
            if (durOrSize.isNotBlank()) add(durOrSize)
            if (bestRes.isNotBlank()) add(bestRes)
        }.joinToString(" · ")
        val varSuffix = if (top.variants.size > 1) {
            tr(" (${top.variants.size}清晰度)", " (${top.variants.size} qualities)")
        } else ""
        return metaParts to varSuffix
    }

    private fun updateSniffIndicators(groups: List<SniffedMediaGroup>, newlyFound: Boolean) {
        val tab = currentTab()
        val isWebPage = tab != null && !tab.isHomeVisible
        val count = groups.size
        if (count > 0 && isWebPage) {
            val top = groups.first()
            val (metaParts, varSuffix) = formatTopSniffMeta(top)
            tvFloatingSniffText.text = if (metaParts.isNotBlank()) {
                tr("▶ 已嗅探 [$metaParts]$varSuffix · 播放/下载", "▶ Detected [$metaParts]$varSuffix · Play/Save")
            } else {
                tr("▶ 已嗅探到视频$varSuffix · 点击播放/下载", "▶ Video detected$varSuffix · Tap to Play/Save")
            }
            val dismissed = tab!!.isSniffBarDismissed
            floatingSniffBar.visibility = if (dismissed) View.GONE else View.VISIBLE
            dotMenuSniff.visibility = if (dismissed) View.VISIBLE else View.GONE
        } else {
            floatingSniffBar.visibility = View.GONE
            dotMenuSniff.visibility = View.GONE
        }
    }

    private fun openSniffSheet() {
        dismissUrlInputAndKeyboard()
        val tab = currentTab() ?: return
        activeSniffSheet?.dismissQuietly()
        val sheet = SniffBottomSheet(
            context = context,
            groupsProvider = { tab.sniffer.getGroups() },
            onBeforePlay = { pauseAllWebMedia() },
            onDownloadEnqueued = onDownloadEnqueued,
            onDismissed = {
                if (activeSniffSheet === it) {
                    activeSniffSheet = null
                }
            }
        )
        activeSniffSheet = sheet
        sheet.show()
    }

    private fun showTabsDialog() {
        dismissUrlInputAndKeyboard()
        BrowserSheets.showTabsSheet(
            context = context,
            anchorView = btnTabCount,
            entriesProvider = {
                tabs.mapIndexed { idx, t ->
                    BrowserSheets.TabUiEntry(
                        id = t.id,
                        title = t.currentTitle,
                        url = t.currentUrl,
                        isHome = t.isHomeVisible,
                        isActive = (idx == activeTabIndex),
                        sniffCount = if (t.isHomeVisible) 0 else t.sniffer.getGroups().size
                    )
                }
            },
            onSelectTab = { which ->
                if (which in tabs.indices) {
                    if (which != activeTabIndex) {
                        currentTab()?.let { pauseWebViewMedia(it.webView) }
                    }
                    activeTabIndex = which
                    syncActiveTabUi()
                }
            },
            onCloseTab = { which ->
                if (which !in tabs.indices) return@showTabsSheet false
                if (tabs.size == 1) {
                    // Reset single tab cleanly back to Start Page
                    val only = tabs[0]
                    only.connectWatchdog?.let { mainHandler.removeCallbacks(it) }
                    only.pendingLoadUrl = ""
                    only.webView.stopLoading()
                    pauseWebViewMedia(only.webView)
                    only.isLoading = false
                    only.isHomeVisible = true
                    only.currentUrl = ""
                    only.currentTitle = tr("起始页", "Start Page")
                    only.sniffer.onPageReset("")
                    webProgressBar.visibility = View.GONE
                    syncActiveTabUi()
                    false
                } else {
                    val removed = tabs.removeAt(which)
                    removed.connectWatchdog?.let { mainHandler.removeCallbacks(it) }
                    pauseWebViewMedia(removed.webView)
                    removed.sniffer.close()
                    removed.webView.destroy()
                    if (which < activeTabIndex) {
                        activeTabIndex--
                    } else if (activeTabIndex >= tabs.size) {
                        activeTabIndex = tabs.lastIndex
                    }
                    syncActiveTabUi()
                    true
                }
            },
            onCloseOtherTabs = {
                val keep = currentTab() ?: return@showTabsSheet
                val iter = tabs.iterator()
                while (iter.hasNext()) {
                    val t = iter.next()
                    if (t.id != keep.id) {
                        t.connectWatchdog?.let { mainHandler.removeCallbacks(it) }
                        pauseWebViewMedia(t.webView)
                        t.sniffer.close()
                        t.webView.destroy()
                        iter.remove()
                    }
                }
                activeTabIndex = 0
                syncActiveTabUi()
            },
            onNewTab = {
                currentTab()?.let { pauseWebViewMedia(it.webView) }
                createNewTab(initialUrl = null, switchToIt = true)
            }
        )
    }

    private fun pageDismissKey(url: String): String =
        url.substringBefore('#').substringBefore('?').trimEnd('/')

    private fun normalizeBookmarkMatchKey(rawUrl: String): String {
        val trimmed = rawUrl.trim().substringBefore('#')
        if (trimmed.isEmpty()) return ""
        return trimmed.trimEnd('/').lowercase()
    }

    private fun updateBookmarkStarUi() {
        val tab = currentTab()
        val url = tab?.currentUrl?.trim().orEmpty()
        val isValidPage = tab != null && !tab.isHomeVisible &&
            (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))

        if (!isValidPage) {
            setBookmarkStarIcon(ToolbarIconKind.STAR_OUTLINE)
            btnBookmark.alpha = 0.32f
            btnBookmark.isEnabled = false
            btnBookmark.contentDescription = tr("打开网页后可一键收藏", "Open a webpage to bookmark")
            return
        }

        val matchKey = normalizeBookmarkMatchKey(url)
        val isSaved = matchKey.isNotEmpty() &&
            DownloadRepository.getBookmarks().any { normalizeBookmarkMatchKey(it.url) == matchKey }

        btnBookmark.isEnabled = true
        btnBookmark.alpha = 1.0f
        if (isSaved) {
            setBookmarkStarIcon(ToolbarIconKind.STAR_FILLED)
            btnBookmark.contentDescription = tr("已收藏（点击编辑或移除）", "Bookmarked (tap to edit or remove)")
        } else {
            setBookmarkStarIcon(ToolbarIconKind.STAR_OUTLINE)
            btnBookmark.contentDescription = tr("收藏当前网页", "Bookmark this page")
        }
    }

    private fun setBookmarkStarIcon(kind: ToolbarIconKind) {
        if (lastBookmarkIconKind != kind) {
            lastBookmarkIconKind = kind
            btnBookmark.setImageDrawable(createToolbarVectorDrawable(kind))
        }
    }

    private fun deriveBookmarkTitle(rawTitle: String, url: String): String {
        val cleaned = rawTitle.trim()
            .replace(Regex("^(?:正在播放|在线播放)\\s*[:：]?\\s*"), "")
            .trim()
        if (cleaned.isNotBlank() && !cleaned.startsWith("http://", true) && !cleaned.startsWith("https://", true)) {
            return cleaned
        }
        return runCatching {
            android.net.Uri.parse(url).host?.removePrefix("www.").orEmpty()
        }.getOrDefault("").ifBlank { url }
    }

    private fun onBookmarkStarClicked() {
        dismissUrlInputAndKeyboard()
        val tab = currentTab() ?: return
        val url = tab.currentUrl.trim()
        if (tab.isHomeVisible || (!url.startsWith("http://", true) && !url.startsWith("https://", true))) {
            return
        }

        val matchKey = normalizeBookmarkMatchKey(url)
        val list = DownloadRepository.getBookmarks().toMutableList()
        val existingIdx = list.indexOfFirst { normalizeBookmarkMatchKey(it.url) == matchKey }

        if (existingIdx < 0) {
            val title = deriveBookmarkTitle(tab.currentTitle, url)
            list.add(BookmarkItem(title, url))
            DownloadRepository.saveBookmarks(list)
            refreshBookmarksGrid()
            btnBookmark.animate().cancel()
            btnBookmark.scaleX = 0.85f
            btnBookmark.scaleY = 0.85f
            btnBookmark.animate()
                .scaleX(1.18f)
                .scaleY(1.18f)
                .setDuration(110L)
                .withEndAction {
                    btnBookmark.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                }
                .start()
            Toast.makeText(context, tr("已收藏：$title", "Bookmarked: $title"), Toast.LENGTH_SHORT).show()
        } else {
            val existing = list[existingIdx]
            BrowserSheets.showEditBookmarkDialog(
                context = context,
                anchorView = btnBookmark,
                initial = existing,
                dialogTitle = tr("已收藏网页", "Bookmarked Page"),
                onRemove = {
                    val currentList = DownloadRepository.getBookmarks().toMutableList()
                    val removeIdx = currentList.indexOfFirst { normalizeBookmarkMatchKey(it.url) == matchKey }
                        .takeIf { it >= 0 } ?: existingIdx.takeIf { it in currentList.indices }
                    if (removeIdx != null) {
                        currentList.removeAt(removeIdx)
                        DownloadRepository.saveBookmarks(currentList)
                        refreshBookmarksGrid()
                        Toast.makeText(context, tr("已取消收藏", "Bookmark removed"), Toast.LENGTH_SHORT).show()
                    }
                }
            ) { updated ->
                val currentList = DownloadRepository.getBookmarks().toMutableList()
                val updateIdx = currentList.indexOfFirst { normalizeBookmarkMatchKey(it.url) == matchKey }
                    .takeIf { it >= 0 } ?: existingIdx.takeIf { it in currentList.indices }
                if (updateIdx != null) {
                    currentList[updateIdx] = updated
                } else {
                    currentList.add(updated)
                }
                DownloadRepository.saveBookmarks(currentList)
                refreshBookmarksGrid()
                Toast.makeText(context, tr("书签已更新", "Bookmark updated"), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showBrowserMenu() {
        dismissUrlInputAndKeyboard()
        val tab = currentTab()
        val groups = if (tab != null && !tab.isHomeVisible) tab.sniffer.getGroups() else emptyList()
        val sniffSubtitle = if (groups.isNotEmpty()) {
            val (metaParts, varSuffix) = formatTopSniffMeta(groups.first())
            if (metaParts.isNotBlank()) {
                tr("已嗅探：$metaParts$varSuffix", "Detected: $metaParts$varSuffix")
            } else {
                tr("点击选择清晰度播放或下载", "Tap to play or download")
            }
        } else {
            tr("当前网页暂未嗅探到视频", "No video detected on this page")
        }
        BrowserSheets.showBrowserMenuSheet(
            context = context,
            anchorView = menuWrap,
            sniffCount = groups.size,
            sniffSubtitle = sniffSubtitle,
            onOpenSniffSheet = { openSniffSheet() },
            onOpenUrl = { url -> loadUrlInActiveTab(url) },
            onBookmarksChanged = { refreshBookmarksGrid() },
            onAdBlockToggled = { enabled ->
                if (tab != null && !tab.isHomeVisible) {
                    tab.webView.reload()
                }
                Toast.makeText(
                    context,
                    if (enabled) tr("已开启广告与弹窗拦截", "Ad blocker enabled") else tr("已关闭广告拦截", "Ad blocker disabled"),
                    Toast.LENGTH_SHORT
                ).show()
            },
            onClearWebCache = {
                for (t in tabs) {
                    t.webView.clearCache(true)
                }
                Toast.makeText(context, tr("已清除网页缓存", "Web cache cleared"), Toast.LENGTH_SHORT).show()
            },
            onClearWebCacheQuietly = {
                for (t in tabs) {
                    t.webView.clearCache(true)
                }
            },
            onLanguageChanged = onLanguageChanged,
            onOpenAboutUrl = { url -> openOrFocusOriginUrl(url) }
        )
    }

    private fun showAddBookmarkDialog(defaultTitle: String, defaultUrl: String) {
        BrowserSheets.showEditBookmarkDialog(
            context = context,
            anchorView = topBar,
            initial = null,
            dialogTitle = tr("添加书签", "Add Bookmark"),
            defaultTitle = defaultTitle,
            defaultUrl = defaultUrl
        ) { created ->
            val list = DownloadRepository.getBookmarks().toMutableList()
            list.add(created)
            DownloadRepository.saveBookmarks(list)
            refreshBookmarksGrid()
            Toast.makeText(context, tr("书签已保存", "Bookmark saved"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showBookmarksListDialog() {
        BrowserSheets.showBookmarkManagerSheet(
            context = context,
            anchorView = topBar,
            onOpenUrl = { url -> loadUrlInActiveTab(url) },
            onBookmarksChanged = { refreshBookmarksGrid() }
        )
    }

    fun handleBackPressed(): Boolean {
        if (urlInput.hasFocus()) {
            dismissUrlInputAndKeyboard()
            currentTab()?.let { if (!it.isHomeVisible) urlInput.setText(it.currentUrl) }
            return true
        }
        val tab = currentTab() ?: return false
        if (!tab.isHomeVisible) {
            if (tab.webView.canGoBack()) {
                tab.webView.goBack()
                return true
            } else {
                pauseWebViewMedia(tab.webView)
                tab.isHomeVisible = true
                syncActiveTabUi()
                return true
            }
        }
        return false
    }

    private fun currentTab(): TabSession? = tabs.getOrNull(activeTabIndex)

    private fun View.applyBorderlessRipple() {
        isClickable = true
        isFocusable = true
        val outVal = TypedValue()
        if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outVal, true)) {
            setBackgroundResource(outVal.resourceId)
        }
    }

    private fun toolbarVectorBtn(kind: ToolbarIconKind, widthDp: Int, contentDesc: String, onClick: () -> Unit): ImageView {
        return ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(createToolbarVectorDrawable(kind))
            contentDescription = contentDesc
            applyBorderlessRipple()
            layoutParams = LinearLayout.LayoutParams(dp(widthDp), dp(44))
            setOnClickListener { onClick() }
        }
    }

    private fun createAddressActionDrawable(state: AddressActionState): Drawable {
        return object : Drawable() {
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(2.25f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                color = when (state) {
                    AddressActionState.GO -> Color.parseColor("#18B368")
                    AddressActionState.STOP -> Color.parseColor("#4E555B")
                    AddressActionState.RELOAD -> Color.parseColor("#262B30")
                }
            }
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = strokePaint.color
                pathEffect = CornerPathEffect(dpF(0.75f))
            }
            private val goBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#E3F7EC")
            }
            private val path = Path()
            private val arcRect = RectF()

            override fun getIntrinsicWidth(): Int = dp(24)
            override fun getIntrinsicHeight(): Int = dp(24)

            override fun draw(canvas: Canvas) {
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                when (state) {
                    AddressActionState.RELOAD -> {
                        // Crisp 22dp bold circular refresh icon centered at (cx, cy)
                        val r = dpF(7.8f)
                        arcRect.set(cx - r, cy - r, cx + r, cy + r)
                        canvas.drawArc(arcRect, 42f, 273f, false, strokePaint)

                        // Arrowhead at -45 deg (315 deg) pointing clockwise (+0.7071, +0.7071)
                        val k = 0.70710677f
                        val px = cx + r * k
                        val py = cy - r * k
                        val tx = k
                        val ty = k
                        val nx = k
                        val ny = -k

                        val tipX = px + tx * dpF(2.9f)
                        val tipY = py + ty * dpF(2.9f)
                        val backX = px - tx * dpF(1.6f)
                        val backY = py - ty * dpF(1.6f)
                        val wing = dpF(3.5f)

                        path.reset()
                        path.moveTo(tipX, tipY)
                        path.lineTo(backX + nx * wing, backY + ny * wing)
                        path.lineTo(backX - nx * wing, backY - ny * wing)
                        path.close()
                        canvas.drawPath(path, fillPaint)
                    }
                    AddressActionState.STOP -> {
                        val half = dpF(6.4f)
                        canvas.drawLine(cx - half, cy - half, cx + half, cy + half, strokePaint)
                        canvas.drawLine(cx + half, cy - half, cx - half, cy + half, strokePaint)
                    }
                    AddressActionState.GO -> {
                        canvas.drawCircle(cx, cy, dpF(14f), goBgPaint)
                        val len = dpF(6.8f)
                        val head = dpF(4.8f)
                        canvas.drawLine(cx - len, cy, cx + len, cy, strokePaint)
                        path.reset()
                        path.moveTo(cx + len - head, cy - head)
                        path.lineTo(cx + len + dpF(0.6f), cy)
                        path.lineTo(cx + len - head, cy + head)
                        canvas.drawPath(path, strokePaint)
                    }
                }
            }

            override fun setAlpha(alpha: Int) {
                strokePaint.alpha = alpha
                fillPaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                strokePaint.colorFilter = colorFilter
                fillPaint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun createToolbarVectorDrawable(kind: ToolbarIconKind): Drawable {
        return object : Drawable() {
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(2.0f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                color = Color.parseColor("#22262A")
            }
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#22262A")
            }
            private val clearBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#B6BDC6")
            }
            private val clearCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(1.7f)
                strokeCap = Paint.Cap.ROUND
                color = Color.WHITE
            }
            private val starFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL_AND_STROKE
                strokeWidth = dpF(2.0f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                color = Color.parseColor("#F59E0B")
            }
            private val path = Path()

            override fun getIntrinsicWidth(): Int = dp(24)
            override fun getIntrinsicHeight(): Int = dp(24)

            override fun draw(canvas: Canvas) {
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                when (kind) {
                    ToolbarIconKind.HOME -> {
                        val roofHalfW = dpF(9.2f)
                        val bodyHalfW = dpF(6.8f)
                        val topY = cy - dpF(8.2f)
                        val eaveY = cy - dpF(0.8f)
                        val botY = cy + dpF(8.0f)
                        path.reset()
                        path.moveTo(cx - roofHalfW, eaveY)
                        path.lineTo(cx, topY)
                        path.lineTo(cx + roofHalfW, eaveY)
                        canvas.drawPath(path, strokePaint)

                        path.reset()
                        path.moveTo(cx - bodyHalfW, eaveY - dpF(1.2f))
                        path.lineTo(cx - bodyHalfW, botY)
                        path.lineTo(cx + bodyHalfW, botY)
                        path.lineTo(cx + bodyHalfW, eaveY - dpF(1.2f))
                        canvas.drawPath(path, strokePaint)
                    }
                    ToolbarIconKind.MORE_VERT -> {
                        val r = dpF(1.9f)
                        val gap = dpF(6.2f)
                        canvas.drawCircle(cx, cy - gap, r, fillPaint)
                        canvas.drawCircle(cx, cy, r, fillPaint)
                        canvas.drawCircle(cx, cy + gap, r, fillPaint)
                    }
                    ToolbarIconKind.CLEAR_INPUT -> {
                        canvas.drawCircle(cx, cy, dpF(8.2f), clearBgPaint)
                        val d = dpF(3.3f)
                        canvas.drawLine(cx - d, cy - d, cx + d, cy + d, clearCrossPaint)
                        canvas.drawLine(cx + d, cy - d, cx - d, cy + d, clearCrossPaint)
                    }
                    ToolbarIconKind.STAR_OUTLINE, ToolbarIconKind.STAR_FILLED -> {
                        path.reset()
                        val outerR = dpF(10.0f)
                        val innerR = dpF(4.55f)
                        // Shift geometric center down by +0.95dp so top vertex and bottom two legs center symmetrically
                        val starCy = cy + dpF(0.95f)
                        for (i in 0 until 10) {
                            val r = if (i % 2 == 0) outerR else innerR
                            val rad = Math.toRadians(-90.0 + i * 36.0)
                            val x = cx + (r * Math.cos(rad)).toFloat()
                            val y = starCy + (r * Math.sin(rad)).toFloat()
                            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        path.close()
                        canvas.drawPath(
                            path,
                            if (kind == ToolbarIconKind.STAR_FILLED) starFillPaint else strokePaint
                        )
                    }
                }
            }

            override fun setAlpha(alpha: Int) {
                strokePaint.alpha = alpha
                fillPaint.alpha = alpha
                starFillPaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                strokePaint.colorFilter = colorFilter
                fillPaint.colorFilter = colorFilter
                starFillPaint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
    private fun dpF(v: Float): Float = v * context.resources.displayMetrics.density
}
