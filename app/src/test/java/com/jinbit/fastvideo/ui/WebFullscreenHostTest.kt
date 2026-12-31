package com.jinbit.fastvideo.ui

import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebFullscreenHostTest {

    @Test
    fun `resolveFullscreenOrientation maps JSON quoted portrait to portrait`() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            WebFullscreenHost.resolveFullscreenOrientation("\"P\"")
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            WebFullscreenHost.resolveFullscreenOrientation("p")
        )
    }

    @Test
    fun `resolveFullscreenOrientation maps landscape and cross-origin unknown to sensor landscape`() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            WebFullscreenHost.resolveFullscreenOrientation("\"L\"")
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            WebFullscreenHost.resolveFullscreenOrientation("\"U\"")
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            WebFullscreenHost.resolveFullscreenOrientation("null")
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            WebFullscreenHost.resolveFullscreenOrientation(null)
        )
    }

    @Test
    fun `classifyVideoDimensions distinguishes vertical short dramas from horizontal and square videos`() {
        assertEquals("P", WebFullscreenHost.classifyVideoDimensions(720, 1280))
        assertEquals("P", WebFullscreenHost.classifyVideoDimensions(1080, 1920))
        assertEquals("L", WebFullscreenHost.classifyVideoDimensions(1920, 1080))
        assertEquals("L", WebFullscreenHost.classifyVideoDimensions(1080, 1080))
        assertEquals("U", WebFullscreenHost.classifyVideoDimensions(0, 0))
    }

    @Test
    fun `orientation detection JS script checks fullscreenElement video dimensions and iframe traversal`() {
        val js = WebFullscreenHost.DETECT_VIDEO_ORIENTATION_JS
        assertTrue(js.contains("fullscreenElement"))
        assertTrue(js.contains("videoWidth"))
        assertTrue(js.contains("videoHeight"))
        assertTrue(js.contains("contentDocument"))
    }
}
