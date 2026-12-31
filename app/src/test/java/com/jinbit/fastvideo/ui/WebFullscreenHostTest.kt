package com.jinbit.fastvideo.ui

import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebFullscreenHostTest {

    @Test
    fun `resolveFullscreenOrientationOrNull maps JSON quoted portrait to portrait`() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            WebFullscreenHost.resolveFullscreenOrientationOrNull("\"P\"")
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            WebFullscreenHost.resolveFullscreenOrientationOrNull("p")
        )
    }

    @Test
    fun `resolveFullscreenOrientationOrNull maps landscape and cross-origin iframe to sensor landscape`() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            WebFullscreenHost.resolveFullscreenOrientationOrNull("\"L\"")
        )
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            WebFullscreenHost.resolveFullscreenOrientationOrNull("\"I\"")
        )
    }

    @Test
    fun `resolveFullscreenOrientationOrNull leaves unknown or timed-out main-frame elements unrotated`() {
        assertNull(WebFullscreenHost.resolveFullscreenOrientationOrNull("\"U\""))
        assertNull(WebFullscreenHost.resolveFullscreenOrientationOrNull("null"))
        assertNull(WebFullscreenHost.resolveFullscreenOrientationOrNull(null))
        assertNull(WebFullscreenHost.resolveFullscreenOrientationOrNull(""))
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
    fun `orientation detection JS script traverses fullscreenElement document shadowRoot and iframes`() {
        val js = WebFullscreenHost.DETECT_VIDEO_ORIENTATION_JS
        assertTrue(js.contains("fullscreenElement"))
        assertTrue(js.contains("shadowRoot"))
        assertTrue(js.contains("videoWidth"))
        assertTrue(js.contains("videoHeight"))
        assertTrue(js.contains("contentDocument"))
    }
}
