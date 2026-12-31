package com.jinbit.fastvideo.ui

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.SeekParameters
import kotlin.math.abs

/**
 * Pure, unit-testable playback & seek tuning policy separating zero-jitter local storage files
 * from jittery online network streams:
 * 1. **Local Low-Latency Buffer (`50ms` start threshold vs `800ms` online)**: avoids artificial
 *    post-seek waiting and `90s` RAM over-buffering when reading straight from UFS flash storage.
 * 2. **No Fake Buffering Bar on Local Files**: suppresses `SeekBar.secondaryProgress` on local files
 *    so ExoPlayer's in-memory decode ring never looks like an incomplete network download.
 * 3. **Keyframe-Aligned Instant Seeking (`<= 10s` GOPs)**: web/VOD encoders frequently use `250`-frame
 *    (`10s`) keyframe intervals; `SeekParameters.EXACT` forces hardware decoders to silently decode up
 *    to 249 frames (`0.8s ~ 2.3s` freeze) on every SeekBar tap. Bounded keyframe tolerances snap in
 *    `< 20ms` while directional short-step tolerances (`+10s`/`-10s`) guarantee monotonic stepping.
 */
@OptIn(UnstableApi::class)
internal object PlayerPlaybackPolicy {

    const val LOCAL_BUFFERING_SPINNER_DELAY_MS = 350L
    const val SCRUB_PREVIEW_THROTTLE_MS = 65L
    const val REDUNDANT_RELEASE_SEEK_EPSILON_MS = 250L

    private const val SCRUB_KEYFRAME_TOLERANCE_US = 10_000_000L
    private const val SHORT_STEP_PRIMARY_TOLERANCE_US = 8_000_000L
    private const val SHORT_STEP_COUNTER_TOLERANCE_US = 2_500_000L

    data class BufferDurationsSpec(
        val minBufferMs: Int,
        val maxBufferMs: Int,
        val bufferForPlaybackMs: Int,
        val bufferForPlaybackAfterRebufferMs: Int,
        val targetBufferBytes: Int
    )

    val SCRUB_SEEK_PARAMETERS = SeekParameters(
        SCRUB_KEYFRAME_TOLERANCE_US,
        SCRUB_KEYFRAME_TOLERANCE_US
    )
    // 10.5s total window ([target - 2.5s, target + 8.0s] for +10s/+15s) guarantees hitting a keyframe
    // even on 250-frame (10.0s) GOP streams while always advancing >= +7.5s monotonically forward.
    val FORWARD_SHORT_STEP_SEEK_PARAMETERS = SeekParameters(
        SHORT_STEP_COUNTER_TOLERANCE_US,
        SHORT_STEP_PRIMARY_TOLERANCE_US
    )
    val BACKWARD_SHORT_STEP_SEEK_PARAMETERS = SeekParameters(
        SHORT_STEP_PRIMARY_TOLERANCE_US,
        SHORT_STEP_COUNTER_TOLERANCE_US
    )

    fun bufferSpecFor(isLocalFile: Boolean): BufferDurationsSpec {
        return if (isLocalFile) {
            BufferDurationsSpec(
                minBufferMs = 6_000,
                maxBufferMs = 18_000,
                bufferForPlaybackMs = 50,
                bufferForPlaybackAfterRebufferMs = 100,
                targetBufferBytes = 24 * 1024 * 1024
            )
        } else {
            BufferDurationsSpec(
                minBufferMs = 25_000,
                maxBufferMs = 90_000,
                bufferForPlaybackMs = 800,
                bufferForPlaybackAfterRebufferMs = 1_800,
                targetBufferBytes = 64 * 1024 * 1024
            )
        }
    }

    fun buildLoadControl(isLocalFile: Boolean): DefaultLoadControl {
        val spec = bufferSpecFor(isLocalFile)
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                spec.minBufferMs,
                spec.maxBufferMs,
                spec.bufferForPlaybackMs,
                spec.bufferForPlaybackAfterRebufferMs
            )
            .setTargetBufferBytes(spec.targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
    }

    fun computeSecondaryProgressPermille(
        isLocalFile: Boolean,
        bufferedPositionMs: Long,
        durationMs: Long
    ): Int {
        if (isLocalFile || durationMs <= 0L) return 0
        return ((bufferedPositionMs.coerceAtLeast(0L) * 1000L) / durationMs).toInt().coerceIn(0, 1000)
    }

    fun seekParametersForRelativeStep(deltaMs: Long): SeekParameters {
        return when {
            abs(deltaMs) >= 45_000L -> SCRUB_SEEK_PARAMETERS
            deltaMs >= 0L -> FORWARD_SHORT_STEP_SEEK_PARAMETERS
            else -> BACKWARD_SHORT_STEP_SEEK_PARAMETERS
        }
    }

    fun shouldDispatchFinalReleaseSeek(targetMs: Long, lastDispatchedMs: Long): Boolean {
        if (lastDispatchedMs < 0L) return true
        return abs(targetMs - lastDispatchedMs) >= REDUNDANT_RELEASE_SEEK_EPSILON_MS
    }
}
