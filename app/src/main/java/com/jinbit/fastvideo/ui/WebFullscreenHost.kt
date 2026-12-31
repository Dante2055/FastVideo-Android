package com.jinbit.fastvideo.ui

import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale

/**
 * Full-window immersive HTML5 fullscreen host for [MainActivity].
 *
 * Mounts `WebChromeClient.onShowCustomView` directly at the Activity root above all app chrome
 * (`topBar`, `bottomNav`, dividers), hides system status/navigation bars edge-to-edge, auto-selects
 * landscape (`16:9` / cross-origin iframe players) or portrait (`9:16` vertical videos), and
 * restores exact window & inset state upon exit.
 */
class WebFullscreenHost(
    private val activity: AppCompatActivity,
    private val onFullscreenStateChanged: (Boolean) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    val containerView: FrameLayout = FrameLayout(activity).apply {
        setBackgroundColor(Color.BLACK)
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
            v.setPadding(0, 0, 0, 0)
            insets
        }
    }

    var isActive: Boolean = false
        private set

    private var activeCustomView: View? = null
    private var sessionToken: Int = 0
    private var orientationFallbackRunnable: Runnable? = null

    private var savedRequestedOrientation: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var savedKeepScreenOn: Boolean = false
    private var savedStatusBarColor: Int = Color.WHITE
    private var savedNavigationBarColor: Int = Color.WHITE
    private var savedCutoutMode: Int = 0

    fun isHosting(view: View?): Boolean = view != null && activeCustomView === view

    fun enter(customView: View, sourceWebView: WebView?) {
        val window = activity.window
        val enteringFresh = !isActive
        if (enteringFresh) {
            savedRequestedOrientation = activity.requestedOrientation
            savedKeepScreenOn =
                (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
            savedStatusBarColor = window.statusBarColor
            savedNavigationBarColor = window.navigationBarColor
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                savedCutoutMode = window.attributes.layoutInDisplayCutoutMode
            }
            isActive = true
        }

        cancelOrientationProbe()
        val token = ++sessionToken

        (customView.parent as? ViewGroup)?.removeView(customView)
        containerView.removeAllViews()
        containerView.addView(customView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        containerView.visibility = View.VISIBLE
        containerView.bringToFront()
        activeCustomView = customView

        if (enteringFresh) {
            onFullscreenStateChanged(true)
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        reassertImmersiveBars()
        probeAndApplyOrientation(sourceWebView, token)
    }

    fun reassertImmersiveBars() {
        if (!isActive) return
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    fun exit(expectedView: View? = null) {
        if (expectedView != null && activeCustomView != null && activeCustomView !== expectedView) {
            return
        }
        cancelOrientationProbe()
        sessionToken++

        activeCustomView?.let { v ->
            (v.parent as? ViewGroup)?.removeView(v)
        }
        activeCustomView = null
        containerView.removeAllViews()
        containerView.visibility = View.GONE

        if (!isActive) return
        isActive = false

        val window = activity.window
        if (!savedKeepScreenOn) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = savedCutoutMode
            }
        }
        if (activity.requestedOrientation != savedRequestedOrientation) {
            activity.requestedOrientation = savedRequestedOrientation
        }
        if (Build.VERSION.SDK_INT < 35) {
            WindowCompat.setDecorFitsSystemWindows(window, true)
        }
        window.statusBarColor = savedStatusBarColor
        window.navigationBarColor = savedNavigationBarColor
        WindowInsetsControllerCompat(window, window.decorView).apply {
            show(WindowInsetsCompat.Type.systemBars())
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        onFullscreenStateChanged(false)
    }

    private fun cancelOrientationProbe() {
        orientationFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        orientationFallbackRunnable = null
    }

    private fun probeAndApplyOrientation(webView: WebView?, token: Int) {
        if (webView == null) {
            applyResolvedOrientation(token, null)
            return
        }
        var applied = false
        val fallback = Runnable {
            if (!applied && isActive && sessionToken == token) {
                applied = true
                applyResolvedOrientation(token, null)
            }
        }
        orientationFallbackRunnable = fallback
        mainHandler.postDelayed(fallback, ORIENTATION_PROBE_TIMEOUT_MS)

        try {
            webView.evaluateJavascript(DETECT_VIDEO_ORIENTATION_JS) { raw ->
                if (!applied && isActive && sessionToken == token) {
                    applied = true
                    cancelOrientationProbe()
                    applyResolvedOrientation(token, raw)
                }
            }
        } catch (_: Exception) {
            if (!applied && isActive && sessionToken == token) {
                applied = true
                cancelOrientationProbe()
                applyResolvedOrientation(token, null)
            }
        }
    }

    private fun applyResolvedOrientation(token: Int, rawJsResult: String?) {
        if (!isActive || sessionToken != token) return
        val target = resolveFullscreenOrientation(rawJsResult)
        if (activity.requestedOrientation != target) {
            activity.requestedOrientation = target
        }
    }

    companion object {
        private const val ORIENTATION_PROBE_TIMEOUT_MS = 120L

        /**
         * Inspects the fullscreen element or active `<video>` across the main document and any
         * accessible same-origin iframes. Returns `'P'` for vertical (`9:16`) videos, `'L'` for
         * horizontal (`16:9`) videos, or `'U'` when inside an inaccessible cross-origin iframe.
         */
        internal val DETECT_VIDEO_ORIENTATION_JS = """
            (function(){
                function inspectDoc(d) {
                    if (!d) return null;
                    var fs = d.fullscreenElement || d.webkitFullscreenElement;
                    if (fs && fs.tagName === 'VIDEO' && fs.videoWidth > 0 && fs.videoHeight > 0) {
                        return fs.videoHeight > fs.videoWidth ? 'P' : 'L';
                    }
                    var scope = fs || d;
                    var vids = scope.querySelectorAll ? scope.querySelectorAll('video') : [];
                    var best = null, bestScore = 0;
                    for (var i = 0; i < vids.length; i++) {
                        var v = vids[i];
                        if (v.videoWidth > 0 && v.videoHeight > 0) {
                            var score = ((v.offsetWidth || 1) * (v.offsetHeight || 1)) * (!v.paused ? 10 : 1);
                            if (score > bestScore) {
                                bestScore = score;
                                best = v;
                            }
                        }
                    }
                    if (best) {
                        return best.videoHeight > best.videoWidth ? 'P' : 'L';
                    }
                    var frames = (fs && fs.tagName === 'IFRAME')
                        ? [fs]
                        : (d.querySelectorAll ? d.querySelectorAll('iframe') : []);
                    for (var j = 0; j < frames.length; j++) {
                        try {
                            var res = inspectDoc(frames[j].contentDocument);
                            if (res) return res;
                        } catch (e) {}
                    }
                    return null;
                }
                return inspectDoc(document) || 'U';
            })();
        """.trimIndent()

        fun classifyVideoDimensions(videoWidth: Int, videoHeight: Int): String {
            if (videoWidth <= 0 || videoHeight <= 0) return "U"
            return if (videoHeight > videoWidth) "P" else "L"
        }

        fun resolveFullscreenOrientation(rawJsResult: String?): Int {
            val normalized = rawJsResult
                ?.trim()
                ?.trim('"', '\'')
                ?.uppercase(Locale.US)
                .orEmpty()
            return if (normalized == "P") {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }
    }
}
