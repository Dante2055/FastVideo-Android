package com.jinbit.fastvideo.net

/**
 * Pure JVM-testable sanitizer for two critical MPEG-TS -> MP4 muxing & playback invariants:
 *
 * 1. **ADTS-to-Raw AAC Unpacking ([splitAdtsFrames])**:
 *    Android's platform `MediaExtractor` (`MPEG2TSExtractor`) emits raw PES audio payloads containing
 *    10–16 concatenated ADTS AAC frames (`0xFFF1` / `0xFFF9` headers intact) as a single sample.
 *    Writing multi-frame ADTS blobs directly into an MP4 `mp4a` track violates ISO/IEC 14496-14 and
 *    deadlocks hardware C2 AAC decoders with small fixed output pools (e.g. Qualcomm `c2.qti.aac.hw.decoder`
 *    4-buffer `pipelineFull` stall). [splitAdtsFrames] validates, strips 7/9-byte ADTS headers, derives
 *    the 2-byte ISO 14496-3 `AudioSpecificConfig` (`csd-0`), and splits each PES payload into individual
 *    1024-sample raw AAC access units with exact microsecond timestamps.
 *
 * 2. **B-Frame Composition Timestamp (`ctts`) Preservation ([VideoPtsSanitizer])**:
 *    H.264/HEVC streams with B-frames arrive in decode order (`I0, P4, B1, B2, B3`), where B-frames
 *    legitimately have `PTS < previous P-frame PTS`. Clamping `pts <= lastPts` to `lastPts + 1000us`
 *    corrupts B-frame display order and produces artificial `1000 fps` spikes. [VideoPtsSanitizer]
 *    enforces monotonic floors strictly across HLS segment boundaries while preserving true out-of-order
 *    B-frame PTS within each segment (nudging only exact duplicate timestamps for `MPEG4Writer` safety).
 */
internal object AdtsAacSanitizer {

    private val SAMPLE_RATES = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000,
        24000, 22050, 16000, 12000, 11025, 8000, 7350
    )

    data class AudioConfig(
        val audioObjectType: Int,
        val sampleRate: Int,
        val freqIndex: Int,
        val channelCount: Int,
        val csd0: ByteArray
    )

    data class RawAacFrame(
        val offset: Int,
        val length: Int,
        val ptsUs: Long
    )

    data class AdtsSplitResult(
        val config: AudioConfig,
        val frames: List<RawAacFrame>
    )

    fun buildAudioSpecificConfig(audioObjectType: Int, freqIndex: Int, channelConfig: Int): ByteArray {
        val b0 = ((audioObjectType and 0x1F) shl 3) or ((freqIndex ushr 1) and 0x07)
        val b1 = ((freqIndex and 0x01) shl 7) or ((channelConfig and 0x0F) shl 3)
        return byteArrayOf(b0.toByte(), b1.toByte())
    }

    /**
     * Returns an [AdtsSplitResult] if `[offset, offset + length)` in [data] is a valid sequence of
     * one or more ADTS AAC frames; returns `null` if [data] is already raw non-ADTS AAC or another codec.
     */
    fun splitAdtsFrames(
        data: ByteArray,
        offset: Int,
        length: Int,
        basePtsUs: Long
    ): AdtsSplitResult? {
        if (length < 7 || offset < 0 || offset + length > data.size) return null
        val end = offset + length
        if (!hasAdtsSyncWord(data, offset, end)) return null

        var pos = offset
        var firstConfig: AudioConfig? = null
        var accumulatedSamples = 0L
        val frames = ArrayList<RawAacFrame>(16)

        while (pos < end) {
            val rem = end - pos
            if (rem < 7) {
                if (frames.isNotEmpty() && isAllZeroPadding(data, pos, end)) break
                return null
            }
            if (!hasAdtsSyncWord(data, pos, end)) {
                if (frames.isNotEmpty() && isAllZeroPadding(data, pos, end)) break
                return null
            }

            val b1 = data[pos + 1].toInt() and 0xFF
            val b2 = data[pos + 2].toInt() and 0xFF
            val b3 = data[pos + 3].toInt() and 0xFF
            val b4 = data[pos + 4].toInt() and 0xFF
            val b5 = data[pos + 5].toInt() and 0xFF
            val b6 = data[pos + 6].toInt() and 0xFF

            val protectionAbsent = b1 and 0x01
            val headerLen = if (protectionAbsent == 1) 7 else 9
            val audioObjectType = ((b2 ushr 6) and 0x03) + 1
            val freqIndex = (b2 ushr 2) and 0x0F
            if (freqIndex !in SAMPLE_RATES.indices) return null
            val sampleRate = SAMPLE_RATES[freqIndex]
            val channelConfig = ((b2 and 0x01) shl 2) or ((b3 ushr 6) and 0x03)
            if (channelConfig !in 1..7) return null

            val frameLen = ((b3 and 0x03) shl 11) or (b4 shl 3) or ((b5 ushr 5) and 0x07)
            if (frameLen <= headerLen || pos + frameLen > end) return null

            // If another frame follows, verify it starts with an ADTS syncword or trailing zero padding
            val nextPos = pos + frameLen
            if (nextPos < end && !hasAdtsSyncWord(data, nextPos, end) && !isAllZeroPadding(data, nextPos, end)) {
                return null
            }

            if (firstConfig == null) {
                firstConfig = AudioConfig(
                    audioObjectType = audioObjectType,
                    sampleRate = sampleRate,
                    freqIndex = freqIndex,
                    channelCount = channelConfig,
                    csd0 = buildAudioSpecificConfig(audioObjectType, freqIndex, channelConfig)
                )
            }

            val rawOffset = pos + headerLen
            val rawLen = frameLen - headerLen
            val framePtsUs = (basePtsUs + (accumulatedSamples * 1_000_000L) / sampleRate).coerceAtLeast(0L)
            frames.add(RawAacFrame(rawOffset, rawLen, framePtsUs))

            val rawBlocks = (b6 and 0x03) + 1
            accumulatedSamples += rawBlocks * 1024L
            pos = nextPos
        }

        val cfg = firstConfig ?: return null
        if (frames.isEmpty()) return null
        return AdtsSplitResult(cfg, frames)
    }

    private fun hasAdtsSyncWord(data: ByteArray, pos: Int, end: Int): Boolean {
        if (pos + 2 > end) return false
        val b0 = data[pos].toInt() and 0xFF
        val b1 = data[pos + 1].toInt() and 0xFF
        // 12-bit syncword 0xFFF + layer bits (2..1) == 00
        return b0 == 0xFF && (b1 and 0xF6) == 0xF0
    }

    private fun isAllZeroPadding(data: ByteArray, from: Int, to: Int): Boolean {
        if (to - from > 8) return false
        for (i in from until to) {
            if (data[i].toInt() != 0) return false
        }
        return true
    }

    /**
     * Preserves genuine out-of-order B-frame presentation timestamps within each segment while
     * preventing cross-segment backward jumps and exact duplicate PTS collisions in `MPEG4Writer`.
     */
    class VideoPtsSanitizer {
        private var segmentFloorUs: Long = 0L
        var maxEmittedPtsUs: Long = -1L
            private set

        private val recentRing = LongArray(64) { Long.MIN_VALUE }
        private var ringCursor = 0

        fun beginSegment(minFloorUs: Long = if (maxEmittedPtsUs >= 0L) maxEmittedPtsUs + 1_000L else 0L) {
            if (minFloorUs > segmentFloorUs) {
                segmentFloorUs = minFloorUs
            }
        }

        fun resetTo(maxPtsUs: Long, floorUs: Long) {
            maxEmittedPtsUs = maxPtsUs
            segmentFloorUs = floorUs.coerceAtLeast(0L)
            recentRing.fill(Long.MIN_VALUE)
            ringCursor = 0
        }

        fun sanitize(rawPtsUs: Long): Long {
            var pts = rawPtsUs.coerceAtLeast(segmentFloorUs).coerceAtLeast(0L)
            while (containsRecent(pts)) {
                pts += 1_000L
            }
            recentRing[ringCursor] = pts
            ringCursor = (ringCursor + 1) and (recentRing.size - 1)
            if (pts > maxEmittedPtsUs) {
                maxEmittedPtsUs = pts
            }
            return pts
        }

        private fun containsRecent(pts: Long): Boolean {
            for (v in recentRing) {
                if (v == pts) return true
            }
            return false
        }
    }
}
