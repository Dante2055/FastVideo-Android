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
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale

/**
 * Full-window immersive HTML5 fullscreen host for [MainActivity].
 *
 * Design invariants to prevent SPA fullscreen bounce ("点全屏跳出"):
 * 1. `MainActivity` stays permanently in edge-to-edge (`decorFitsSystemWindows = false`) and its
 *    `chromeRoot` / `WebView` dimensions are NOT mutated when entering or exiting fullscreen;
 *    instead, [containerView] overlays `windowRoot` opaque edge-to-edge on top of all chrome.
 *    This avoids firing synthetic `window.resize` events that cause responsive React/Modern.js SPAs
 *    (such as `hongguoduanju.com`) to unmount `document.fullscreenElement`.
 * 2. Video orientation uses pre-cached `<video>` dimensions (`videoWidth` x `videoHeight`) at `0ms`
 *    when available, falling back to an async DOM/ShadowDOM/iframe probe. Vertical (`9:16`) videos
 *    stay in portrait (`SCREEN_ORIENTATION_PORTRAIT`), confirmed horizontal (`16:9`) videos and
 *    cross-origin `<iframe allowfullscreen>` players rotate to `SCREEN_ORIENTATION_SENSOR_LANDSCAPE`,
 *    and unknown/timed-out main-frame elements leave orientation untouched instead of forcing a
 *    destructive rotation.
 */
class WebFullscreenHost(
    private val activity: AppCompatActivity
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
    private var savedCutoutMode: Int = 0

    fun enter(
        customView: View,
        sourceWebView: WebView?,
        knownOrientationHint: String? = null
    ) {
        val window = activity.window
        val enteringFresh = !isActive
        if (enteringFresh) {
            savedRequestedOrientation = activity.requestedOrientation
            savedKeepScreenOn =
                (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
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

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        reassertImmersiveBars()

        val fastTarget = resolveFullscreenOrientationOrNull(knownOrientationHint)
        if (fastTarget != null) {
            if (activity.requestedOrientation != fastTarget) {
                activity.requestedOrientation = fastTarget
            }
        } else {
            probeAndApplyOrientation(sourceWebView, token)
        }
    }

    fun reassertImmersiveBars() {
        if (!isActive) return
        val window = activity.window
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
        WindowInsetsControllerCompat(window, window.decorView).apply {
            show(WindowInsetsCompat.Type.systemBars())
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
    }

    private fun cancelOrientationProbe() {
        orientationFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        orientationFallbackRunnable = null
    }

    private fun probeAndApplyOrientation(webView: WebView?, token: Int) {
        if (webView == null) return
        var completed = false
        val fallback = Runnable {
            if (!completed && isActive && sessionToken == token) {
                completed = true
                // Timed out while main thread/Blink is busy: never force an unverified rotation.
            }
        }
        orientationFallbackRunnable = fallback
        mainHandler.postDelayed(fallback, ORIENTATION_PROBE_TIMEOUT_MS)

        try {
            webView.evaluateJavascript(DETECT_VIDEO_ORIENTATION_JS) { raw ->
                if (!completed && isActive && sessionToken == token) {
                    completed = true
                    cancelOrientationProbe()
                    applyResolvedOrientation(token, raw)
                }
            }
        } catch (_: Exception) {
            completed = true
            cancelOrientationProbe()
        }
    }

    private fun applyResolvedOrientation(token: Int, rawJsResult: String?) {
        if (!isActive || sessionToken != token) return
        val target = resolveFullscreenOrientationOrNull(rawJsResult) ?: return
        if (activity.requestedOrientation != target) {
            activity.requestedOrientation = target
        }
    }

    companion object {
        private const val ORIENTATION_PROBE_TIMEOUT_MS = 600L

        /**
         * Inspects the fullscreen element, main document, open ShadowRoots, and same-origin iframes:
         * - `'P'` : confirmed vertical (`9:16`, `videoHeight > videoWidth`) video
         * - `'L'` : confirmed horizontal (`16:9` / `1:1`, `videoWidth >= videoHeight`) video
         * - `'I'` : cross-origin `<iframe allowfullscreen>` video player (e.g. MacCMS drama sites)
         * - `'U'` : unknown / metadata not yet decoded on a main-frame element (keep current orientation)
         */
        internal val DETECT_VIDEO_ORIENTATION_JS = """
            (function(){
                function collectVideos(root, out) {
                    if (!root || !root.querySelectorAll) return;
                    var list = root.querySelectorAll('video');
                    for (var i = 0; i < list.length; i++) out.push(list[i]);
                    var all = root.querySelectorAll('*');
                    for (var k = 0; k < all.length && k < 600; k++) {
                        if (all[k].shadowRoot) collectVideos(all[k].shadowRoot, out);
                    }
                }
                function pickBestOrientation(root) {
                    var vids = [];
                    collectVideos(root, vids);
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
                    return best ? (best.videoHeight > best.videoWidth ? 'P' : 'L') : null;
                }
                function inspectDoc(d) {
                    if (!d) return null;
                    var fs = d.fullscreenElement || d.webkitFullscreenElement;
                    if (fs) {
                        if (fs.tagName === 'VIDEO' && fs.videoWidth > 0 && fs.videoHeight > 0) {
                            return fs.videoHeight > fs.videoWidth ? 'P' : 'L';
                        }
                        var fsRes = pickBestOrientation(fs);
                        if (fsRes) return fsRes;
                        if (fs.shadowRoot) {
                            var srRes = pickBestOrientation(fs.shadowRoot);
                            if (srRes) return srRes;
                        }
                    }
                    var docRes = pickBestOrientation(d);
                    if (docRes) return docRes;
                    if (fs && fs.tagName === 'IFRAME') {
                        try {
                            var sameOriginRes = inspectDoc(fs.contentDocument);
                            if (sameOriginRes) return sameOriginRes;
                        } catch (e) {}
                        return 'I';
                    }
                    var frames = d.querySelectorAll ? d.querySelectorAll('iframe') : [];
                    var sawCrossOriginPlayerFrame = false;
                    for (var j = 0; j < frames.length; j++) {
                        var f = frames[j];
                        try {
                            var sub = inspectDoc(f.contentDocument);
                            if (sub) return sub;
                        } catch (e) {
                            if (f.hasAttribute('allowfullscreen') || f.hasAttribute('webkitallowfullscreen')) {
                                sawCrossOriginPlayerFrame = true;
                            }
                        }
                    }
                    return sawCrossOriginPlayerFrame ? 'I' : null;
                }
                return inspectDoc(document) || 'U';
            })();
        """.trimIndent()

        fun classifyVideoDimensions(videoWidth: Int, videoHeight: Int): String {
            if (videoWidth <= 0 || videoHeight <= 0) return "U"
            return if (videoHeight > videoWidth) "P" else "L"
        }

        fun resolveFullscreenOrientationOrNull(rawJsResult: String?): Int? {
            return when (rawJsResult?.trim()?.trim('"', '\'')?.uppercase(Locale.US)) {
                "P" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                "L", "I" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else -> null
            }
        }
    }
}
