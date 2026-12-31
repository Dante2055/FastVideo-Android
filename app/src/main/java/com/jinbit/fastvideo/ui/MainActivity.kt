package com.jinbit.fastvideo.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.TaskStatus
import com.jinbit.fastvideo.net.AppUpdater
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var windowRoot: FrameLayout
    private lateinit var chromeRoot: LinearLayout
    private lateinit var contentFrame: FrameLayout
    private lateinit var bottomDivider: View
    private lateinit var bottomNav: LinearLayout
    private lateinit var webFullscreenHost: WebFullscreenHost
    private lateinit var browserController: BrowserViewController
    private lateinit var downloadsController: DownloadsViewController
    private lateinit var videosController: VideosViewController

    private val tabLabels = mutableListOf<TextView>()
    private val tabIcons = mutableListOf<ImageView>()
    private lateinit var tvDownloadBadge: TextView
    private var currentTab = 0
    private var tabsPromotedToResident = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNecessaryPermissionsIfNeeded()

        webFullscreenHost = WebFullscreenHost(this) { fullscreen ->
            if (::chromeRoot.isInitialized) {
                applyChromeFullscreenVisibility(fullscreen)
            }
        }
        browserController = BrowserViewController(
            context = this,
            fullscreenHost = webFullscreenHost,
            onLanguageChanged = { refreshLanguageTexts() },
            onDownloadEnqueued = {}
        )
        downloadsController = DownloadsViewController(this, lifecycleScope) { originUrl ->
            switchTab(0)
            browserController.openOrFocusOriginUrl(originUrl)
        }
        videosController = VideosViewController(this, lifecycleScope)

        buildMainLayout()
        switchTab(intent?.getIntExtra("open_tab", 0) ?: 0)
        handleIncomingIntent(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (browserController.exitFullscreenIfActive()) {
                    return
                }
                if (currentTab == 0 && browserController.handleBackPressed()) {
                    return
                }
                if (currentTab == 2 && videosController.handleBackPressed()) {
                    return
                }
                if (currentTab != 0) {
                    switchTab(0)
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })

        lifecycleScope.launch {
            DownloadRepository.tasks.collectLatest { list ->
                val activeCount = list.count {
                    it.status == TaskStatus.DOWNLOADING || it.status == TaskStatus.QUEUED || it.status == TaskStatus.MUXING
                }
                if (activeCount > 0) {
                    tvDownloadBadge.text = activeCount.toString()
                    tvDownloadBadge.visibility = View.VISIBLE
                } else {
                    tvDownloadBadge.visibility = View.GONE
                }
            }
        }

        lifecycleScope.launch {
            delay(400L)
            videosController.prewarmInBackground()
            if (!tabsPromotedToResident && !isFinishing && !isDestroyed) {
                tabsPromotedToResident = true
                syncTabVisibilities()
            }
        }

        if (DownloadRepository.isAutoCheckUpdateEnabled() && AppUpdater.shouldRunStartupAutoCheck()) {
            lifecycleScope.launch {
                delay(1200L)
                val res = AppUpdater.checkLatestRelease(this@MainActivity)
                if (res is AppUpdater.CheckResult.UpdateAvailable &&
                    !AppUpdater.wasPromptDismissed(res.info.tagName) &&
                    !isFinishing && !isDestroyed
                ) {
                    BrowserSheets.showUpdatePromptPopover(
                        context = this@MainActivity,
                        info = res.info,
                        onOpenUrl = { url ->
                            switchTab(0)
                            browserController.openOrFocusOriginUrl(url)
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra("open_tab")) {
            switchTab(intent.getIntExtra("open_tab", 0))
        }
        handleIncomingIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        // Always pause background webpage media & timers when leaving MainActivity (e.g. entering PlayerActivity!)
        browserController.onHostPause()
    }

    override fun onResume() {
        super.onResume()
        if (::webFullscreenHost.isInitialized && webFullscreenHost.isActive) {
            webFullscreenHost.reassertImmersiveBars()
        }
        browserController.onHostResume(isBrowserSelected = (currentTab == 0))
        AppUpdater.resumePendingInstallIfAllowed(this)
        if (currentTab == 1) downloadsController.refreshStorageLabel()
        if (currentTab == 2) videosController.onHostResume()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::webFullscreenHost.isInitialized && webFullscreenHost.isActive) {
            webFullscreenHost.reassertImmersiveBars()
        } else if (::chromeRoot.isInitialized) {
            chromeRoot.post {
                if (!isFinishing && !isDestroyed) {
                    ViewCompat.requestApplyInsets(chromeRoot)
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::webFullscreenHost.isInitialized && webFullscreenHost.isActive) {
            webFullscreenHost.reassertImmersiveBars()
        }
    }

    override fun onDestroy() {
        if (::browserController.isInitialized) {
            browserController.destroy()
        }
        super.onDestroy()
    }

    private fun refreshLanguageTexts() {
        val navNames = bottomNavNames()
        tabLabels.forEachIndexed { i, tv ->
            if (i in navNames.indices) tv.text = navNames[i]
        }
        browserController.refreshLanguageTexts()
        downloadsController.refreshLanguageTexts()
        videosController.refreshLanguageTexts()
    }

    private fun bottomNavNames(): List<String> = listOf(
        tr("浏览器", "Browser"),
        tr("下载队列", "Downloads"),
        tr("本地视频库", "Library")
    )

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val url = intent.dataString?.trim()
                if (!url.isNullOrBlank() &&
                    (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))
                ) {
                    switchTab(0)
                    browserController.openExternalUrl(url)
                }
            }
            Intent.ACTION_SEND -> {
                val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                val urlMatch = SHARED_HTTP_URL_REGEX.find(shared)?.value
                    ?.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '>', '"', '\'')
                if (!urlMatch.isNullOrBlank()) {
                    switchTab(0)
                    browserController.openExternalUrl(urlMatch)
                }
            }
        }
    }

    private fun buildMainLayout() {
        windowRoot = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        chromeRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }

        contentFrame = FrameLayout(this)
        contentFrame.addView(browserController.rootView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        contentFrame.addView(downloadsController.rootView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        contentFrame.addView(videosController.rootView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        chromeRoot.addView(contentFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        bottomDivider = View(this).apply {
            setBackgroundColor(Color.parseColor("#EAECEF"))
        }
        chromeRoot.addView(bottomDivider, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))

        bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(14))
        }

        ViewCompat.setOnApplyWindowInsetsListener(chromeRoot) { v, insets ->
            if (::webFullscreenHost.isInitialized && webFullscreenHost.isActive) {
                v.setPadding(0, 0, 0, 0)
                bottomDivider.visibility = View.GONE
                bottomNav.visibility = View.GONE
                return@setOnApplyWindowInsetsListener insets
            }
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val topSys = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val navBars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars())
            val loc = IntArray(2)
            v.getLocationInWindow(loc)
            // Android 15/16+ enforces mandatory edge-to-edge (loc[1] == 0); pad top & side system bars cleanly!
            val topPad = if (Build.VERSION.SDK_INT >= 35 || loc[1] == 0) topSys.top else 0
            v.setPadding(navBars.left, topPad, navBars.right, 0)

            // Hide bottomNav while soft keyboard is open so it never gets crushed into [0,0][0,0]
            val navVis = if (imeVisible) View.GONE else View.VISIBLE
            bottomDivider.visibility = navVis
            bottomNav.visibility = navVis
            bottomNav.setPadding(0, dp(8), 0, maxOf(navBars.bottom + dp(4), dp(14)))
            insets
        }

        val labels = bottomNavNames()
        labels.forEachIndexed { idx, label ->
            val wrap = FrameLayout(this).apply {
                setPadding(0, dp(2), 0, dp(2))
                setOnClickListener { switchTab(idx) }
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            val ivIcon = ImageView(this).apply {
                setImageDrawable(createTabIconDrawable(idx, Color.parseColor("#8A9099")))
            }
            val tvLabel = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                gravity = Gravity.CENTER
                setPadding(0, dp(3), 0, 0)
            }
            tabIcons.add(ivIcon)
            tabLabels.add(tvLabel)
            col.addView(ivIcon, LinearLayout.LayoutParams(dp(22), dp(22)))
            col.addView(tvLabel)
            wrap.addView(col, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))

            if (idx == 1) {
                tvDownloadBadge = TextView(this).apply {
                    text = "1"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(dp(5), 0, dp(5), 0)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#18B368"))
                        cornerRadius = dp(8).toFloat()
                    }
                    visibility = View.GONE
                }
                wrap.addView(
                    tvDownloadBadge,
                    FrameLayout.LayoutParams(WRAP_CONTENT, dp(16), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                        leftMargin = dp(16)
                    }
                )
            }
            bottomNav.addView(wrap, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }

        chromeRoot.addView(bottomNav, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        windowRoot.addView(chromeRoot, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        windowRoot.addView(webFullscreenHost.containerView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(windowRoot)
        WindowCompat.getInsetsController(window, windowRoot).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
    }

    private fun applyChromeFullscreenVisibility(fullscreen: Boolean) {
        if (fullscreen) {
            chromeRoot.setPadding(0, 0, 0, 0)
            bottomDivider.visibility = View.GONE
            bottomNav.visibility = View.GONE
        } else {
            bottomDivider.visibility = View.VISIBLE
            bottomNav.visibility = View.VISIBLE
            ViewCompat.requestApplyInsets(chromeRoot)
            chromeRoot.post {
                if (!isFinishing && !isDestroyed && !webFullscreenHost.isActive) {
                    ViewCompat.requestApplyInsets(chromeRoot)
                }
            }
        }
    }

    private fun switchTab(index: Int) {
        val next = index.coerceIn(0, 2)
        val prev = currentTab
        browserController.dismissUrlInputAndKeyboard()
        currentFocus?.let { focused ->
            if (focused is android.widget.EditText) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(focused.windowToken, 0)
                focused.clearFocus()
            }
        }
        if (prev == 0 && next != 0) {
            browserController.exitFullscreenIfActive()
            browserController.pauseAllWebMedia(asyncPost = true)
        }

        currentTab = next
        browserController.setBrowserTabSelected(next == 0)
        if (currentTab != 0) {
            tabsPromotedToResident = true
        }
        syncTabVisibilities()

        if (currentTab == 1) downloadsController.refreshStorageLabel()
        if (currentTab == 2) videosController.onTabSelected()

        val activeColor = Color.parseColor("#18B368")
        val idleColor = Color.parseColor("#8A9099")
        for (i in 0..2) {
            val sel = (i == currentTab)
            val c = if (sel) activeColor else idleColor
            tabLabels[i].setTextColor(c)
            tabLabels[i].typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tabIcons[i].setImageDrawable(createTabIconDrawable(i, c))
        }
    }

    private fun syncTabVisibilities() {
        applySingleTabState(browserController.rootView, active = (currentTab == 0))
        applySingleTabState(downloadsController.rootView, active = (currentTab == 1))
        applySingleTabState(videosController.rootView, active = (currentTab == 2))
    }

    private fun applySingleTabState(tabRoot: ViewGroup, active: Boolean) {
        if (active) {
            if (tabRoot.visibility != View.VISIBLE) {
                tabRoot.visibility = View.VISIBLE
            }
            tabRoot.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            tabRoot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        } else {
            val hiddenVis = if (tabsPromotedToResident) View.INVISIBLE else View.GONE
            if (tabRoot.visibility != hiddenVis) {
                tabRoot.visibility = hiddenVis
            }
            tabRoot.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            tabRoot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
    }

    private fun createTabIconDrawable(tabIdx: Int, color: Int): Drawable {
        return object : Drawable() {
            private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                style = Paint.Style.STROKE
                strokeWidth = dp(2).coerceAtLeast(3).toFloat()
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                style = Paint.Style.FILL
            }

            override fun draw(canvas: Canvas) {
                val b = bounds
                val w = b.width().toFloat()
                val h = b.height().toFloat()
                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                when (tabIdx) {
                    0 -> {
                        // Browser Globe
                        val r = minOf(w, h) * 0.42f
                        canvas.drawCircle(cx, cy, r, stroke)
                        canvas.drawOval(RectF(cx - r * 0.48f, cy - r, cx + r * 0.48f, cy + r), stroke)
                        canvas.drawLine(cx - r, cy, cx + r, cy, stroke)
                    }
                    1 -> {
                        // Download Arrow + Tray
                        val r = minOf(w, h) * 0.40f
                        canvas.drawLine(cx, cy - r, cx, cy + r * 0.35f, stroke)
                        canvas.drawLine(cx - r * 0.55f, cy - r * 0.15f, cx, cy + r * 0.40f, stroke)
                        canvas.drawLine(cx + r * 0.55f, cy - r * 0.15f, cx, cy + r * 0.40f, stroke)
                        canvas.drawLine(cx - r * 0.85f, cy + r * 0.85f, cx + r * 0.85f, cy + r * 0.85f, stroke)
                    }
                    else -> {
                        // Video Library Play Box
                        val r = minOf(w, h) * 0.42f
                        canvas.drawRoundRect(RectF(cx - r, cy - r * 0.82f, cx + r, cy + r * 0.82f), dp(4).toFloat(), dp(4).toFloat(), stroke)
                        val p = Path().apply {
                            moveTo(cx - r * 0.25f, cy - r * 0.38f)
                            lineTo(cx + r * 0.42f, cy)
                            lineTo(cx - r * 0.25f, cy + r * 0.38f)
                            close()
                        }
                        canvas.drawPath(p, fill)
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

    private fun requestNecessaryPermissionsIfNeeded() {
        val neededRuntimePerms = ArrayList<String>(3)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                neededRuntimePerms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                val fallbackPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Manifest.permission.READ_MEDIA_VIDEO
                } else {
                    Manifest.permission.READ_EXTERNAL_STORAGE
                }
                if (ContextCompat.checkSelfPermission(this, fallbackPerm) != PackageManager.PERMISSION_GRANTED) {
                    neededRuntimePerms.add(fallbackPerm)
                }
                val prefs = getSharedPreferences("fastvideo_prefs", Context.MODE_PRIVATE)
                if (!prefs.getBoolean("prompted_all_files_once", false)) {
                    prefs.edit().putBoolean("prompted_all_files_once", true).apply()
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (_: Exception) {
                    }
                }
            }
        } else {
            val perms = arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
            for (p in perms) {
                if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                    neededRuntimePerms.add(p)
                }
            }
        }
        if (neededRuntimePerms.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, neededRuntimePerms.toTypedArray(), 100)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private val SHARED_HTTP_URL_REGEX = Regex(
            "https?://[A-Za-z0-9\\-._~:/?#\\[\\]@!$&'()*+,;=%]+",
            RegexOption.IGNORE_CASE
        )
    }
}
