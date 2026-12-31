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

    data class NormalizedAnnexBSlice(
        val bytes: ByteArray,
        val offset: Int,
        val length: Int,
        val isKeyframeVcl: Boolean = false
    )

    fun isAnnexBVideoMime(mime: String?): Boolean =
        mime == "video/avc" || mime == "video/hevc"

    /**
     * Stateless normalizer for H.264/HEVC codec-specific initialization data (`csd-0` / `csd-1`,
     * e.g. SPS, PPS, or concatenated HEVC VPS+SPS+PPS) so every parameter-set NAL unit begins with
     * an exact 4-byte `00 00 00 01` Annex-B start code.
     */
    fun normalizeCsdToAnnexB4(raw: ByteArray): ByteArray {
        if (raw.isEmpty()) return raw
        val end = raw.size
        var oneIdx = findStartCodeOneIndex(raw, 0, end)
        if (oneIdx < 0) {
            var trimmedEnd = end
            while (trimmedEnd > 0 && raw[trimmedEnd - 1] == 0.toByte()) trimmedEnd--
            if (trimmedEnd <= 0) return ByteArray(0)
            return ByteArray(4 + trimmedEnd).also { out ->
                out[3] = 1
                System.arraycopy(raw, 0, out, 4, trimmedEnd)
            }
        }
        val spans = ArrayList<Int>(8)
        var totalPayload = 0
        while (oneIdx >= 0) {
            val s = oneIdx + 1
            val nextOne = if (s < end) findStartCodeOneIndex(raw, s, end) else -1
            var e = if (nextOne >= 0) nextOne - 2 else end
            while (e > s && raw[e - 1] == 0.toByte()) e--
            if (e > s) {
                spans.add(s)
                spans.add(e)
                totalPayload += (e - s)
            }
            oneIdx = nextOne
        }
        if (spans.isEmpty()) return ByteArray(0)
        val nalCount = spans.size / 2
        val out = ByteArray(nalCount * 4 + totalPayload)
        var dst = 0
        for (k in 0 until nalCount) {
            val s = spans[k * 2]
            val e = spans[k * 2 + 1]
            val len = e - s
            out[dst + 3] = 1
            dst += 4
            System.arraycopy(raw, s, out, dst, len)
            dst += len
        }
        return out
    }

    private fun findStartCodeOneIndex(data: ByteArray, from: Int, end: Int): Int {
        var i = from + 2
        while (i < end) {
            val b = data[i].toInt()
            if (b != 1) {
                i += if (b == 0) 1 else 3
                continue
            }
            if (data[i - 1] == 0.toByte() && data[i - 2] == 0.toByte()) {
                return i
            }
            i += 3
        }
        return -1
    }

    /**
     * Returns `true` if `[offset, offset + length)` contains at least one VCL picture slice NAL unit
     * (`nal_unit_type in 1..5` for H.264, `0..31` for HEVC).
     */
    fun containsVclNalUnit(mime: String?, data: ByteArray, offset: Int, length: Int): Boolean {
        if (!isAnnexBVideoMime(mime) || length <= 0 || offset < 0 || offset + length > data.size) return true
        val isHevc = (mime == "video/hevc")
        val end = offset + length
        var oneIdx = findStartCodeOneIndex(data, offset, end)
        if (oneIdx < 0) {
            return classifyNal(isHevc, data, offset, end) == NAL_CLASS_VCL ||
                classifyNal(isHevc, data, offset, end) == NAL_CLASS_VCL_KEYFRAME
        }
        while (oneIdx >= 0) {
            val s = oneIdx + 1
            val nextOne = if (s < end) findStartCodeOneIndex(data, s, end) else -1
            var e = if (nextOne >= 0) nextOne - 2 else end
            while (e > s && data[e - 1] == 0.toByte()) e--
            if (e > s) {
                val cls = classifyNal(isHevc, data, s, e)
                if (cls == NAL_CLASS_VCL || cls == NAL_CLASS_VCL_KEYFRAME) return true
            }
            oneIdx = nextOne
        }
        return false
    }

    private const val NAL_CLASS_DROP = 0
    private const val NAL_CLASS_NON_VCL_KEEP = 1
    private const val NAL_CLASS_VCL = 2
    private const val NAL_CLASS_VCL_KEYFRAME = 3

    private fun classifyNal(isHevc: Boolean, data: ByteArray, nalStart: Int, nalEnd: Int): Int {
        val len = nalEnd - nalStart
        if (len <= 0) return NAL_CLASS_DROP
        return if (!isHevc) {
            when (data[nalStart].toInt() and 0x1F) {
                0, 9, 10, 11, 12 -> NAL_CLASS_DROP // Unspecified, AUD, EOS, EOB, Filler
                5 -> NAL_CLASS_VCL_KEYFRAME
                1, 2, 3, 4, 19, 20, 21 -> NAL_CLASS_VCL
                else -> NAL_CLASS_NON_VCL_KEEP // SPS (7), PPS (8), SEI (6), extensions
            }
        } else {
            if (len < 2) return NAL_CLASS_DROP
            when (val t = (data[nalStart].toInt() and 0x7E) ushr 1) {
                in 16..21 -> NAL_CLASS_VCL_KEYFRAME // BLA / IDR / CRA IRAP keyframes
                in 0..31 -> NAL_CLASS_VCL
                35, 36, 37, 38 -> NAL_CLASS_DROP // HEVC AUD, EOS, EOB, Filler
                else -> if (t <= 63) NAL_CLASS_NON_VCL_KEEP else NAL_CLASS_DROP // VPS, SPS, PPS, SEI
            }
        }
    }

    /**
     * Stateful, zero-per-frame-allocation H.264/HEVC Access Unit normalizer & coalescer that enforces
     * both native `MPEG4Writer` and hardware `MediaCodec` (`c2.qti.avc.decoder`) invariants:
     * 1. **4-Byte Start-Code Normalization**: rewrites 3-byte `00 00 01` start codes and strips trailing
     *    `0x00` bytes so Android `libstagefright` `MPEG4Writer::addMultipleLengthPrefixedSamples_l`
     *    never underflows `3UL - 4UL = 18446744073709551615` (`SIGABRT`) or truncates slice tails.
     * 2. **AUD / Filler Stripping & Non-VCL Prefix Coalescing**: Media3's `H264Reader` (when both
     *    `FLAG_DETECT_ACCESS_UNITS` and in-stream `AUD` `nal_type=9` are active) emits a standalone
     *    `AUD` (or `AUD+SPS+PPS+SEI`) packet ahead of every VCL slice packet. Writing VCL-less samples
     *    into an MP4 `avc1`/`hvc1` track violates ISO/IEC 14496-15 and triggers hardware error-concealment
     *    macroblock smearing ("花屏") in Qualcomm/MediaTek hardware decoders. Standalone `AUD`/`Filler`
     *    NALs are stripped, non-VCL parameter/SEI prefixes are buffered and prepended onto the next VCL
     *    picture slice, and only complete VCL-bearing access units are emitted.
     */
    class AnnexBNalNormalizer(initialScratchCapacity: Int = 512 * 1024) {
        private var scratch = ByteArray(initialScratchCapacity.coerceAtLeast(1024))
        private var nalSpans = IntArray(32)
        private var pendingPrefix = ByteArray(4096)
        private var pendingPrefixLen = 0

        fun reset() {
            pendingPrefixLen = 0
        }

        private fun recordSpan(spanCount: Int, start: Int, end: Int): Int {
            val needed = (spanCount + 1) * 2
            if (needed > nalSpans.size) {
                nalSpans = nalSpans.copyOf(nalSpans.size * 2)
            }
            nalSpans[spanCount * 2] = start
            nalSpans[spanCount * 2 + 1] = end
            return spanCount + 1
        }

        private fun ensureScratch(needed: Int) {
            if (needed <= scratch.size) return
            var cap = scratch.size * 2
            while (cap < needed) cap *= 2
            scratch = ByteArray(cap)
        }

        private fun appendToPendingPrefix(data: ByteArray, start: Int, end: Int) {
            val len = end - start
            if (len <= 0) return
            // Cap accumulated non-VCL prefix at 256 KB so malformed SEI floods cannot grow unboundedly
            if (pendingPrefixLen + 4 + len > 256 * 1024) {
                pendingPrefixLen = 0
            }
            val needed = pendingPrefixLen + 4 + len
            if (needed > pendingPrefix.size) {
                var cap = pendingPrefix.size * 2
                while (cap < needed) cap *= 2
                pendingPrefix = pendingPrefix.copyOf(cap)
            }
            pendingPrefix[pendingPrefixLen] = 0
            pendingPrefix[pendingPrefixLen + 1] = 0
            pendingPrefix[pendingPrefixLen + 2] = 0
            pendingPrefix[pendingPrefixLen + 3] = 1
            System.arraycopy(data, start, pendingPrefix, pendingPrefixLen + 4, len)
            pendingPrefixLen += 4 + len
        }

        fun normalizeSample(
            data: ByteArray,
            offset: Int,
            length: Int,
            mime: String = "video/avc"
        ): NormalizedAnnexBSlice? {
            if (length <= 0 || offset < 0 || offset + length > data.size) return null
            val isHevc = (mime == "video/hevc")
            val end = offset + length

            var oneIdx = findStartCodeOneIndex(data, offset, end)
            if (oneIdx < 0) {
                var trimmedEnd = end
                while (trimmedEnd > offset && data[trimmedEnd - 1] == 0.toByte()) trimmedEnd--
                val cls = classifyNal(isHevc, data, offset, trimmedEnd)
                if (cls == NAL_CLASS_DROP) return null
                if (cls == NAL_CLASS_NON_VCL_KEEP) {
                    appendToPendingPrefix(data, offset, trimmedEnd)
                    return null
                }
                val payloadLen = trimmedEnd - offset
                val outLen = pendingPrefixLen + 4 + payloadLen
                ensureScratch(outLen)
                var dst = 0
                if (pendingPrefixLen > 0) {
                    System.arraycopy(pendingPrefix, 0, scratch, 0, pendingPrefixLen)
                    dst = pendingPrefixLen
                    pendingPrefixLen = 0
                }
                scratch[dst] = 0
                scratch[dst + 1] = 0
                scratch[dst + 2] = 0
                scratch[dst + 3] = 1
                System.arraycopy(data, offset, scratch, dst + 4, payloadLen)
                return NormalizedAnnexBSlice(scratch, 0, outLen, isKeyframeVcl = (cls == NAL_CLASS_VCL_KEYFRAME))
            }

            var spanCount = 0
            var totalPayloadBytes = 0
            var droppedAnyNal = false
            var hasVcl = false
            var hasKeyframeVcl = false

            while (oneIdx >= 0) {
                val nalStart = oneIdx + 1
                val nextOne = if (nalStart < end) findStartCodeOneIndex(data, nalStart, end) else -1
                var nalEnd = if (nextOne >= 0) nextOne - 2 else end
                while (nalEnd > nalStart && data[nalEnd - 1] == 0.toByte()) {
                    nalEnd--
                }
                if (nalEnd > nalStart) {
                    when (classifyNal(isHevc, data, nalStart, nalEnd)) {
                        NAL_CLASS_DROP -> droppedAnyNal = true
                        NAL_CLASS_NON_VCL_KEEP -> {
                            spanCount = recordSpan(spanCount, nalStart, nalEnd)
                            totalPayloadBytes += (nalEnd - nalStart)
                        }
                        NAL_CLASS_VCL -> {
                            hasVcl = true
                            spanCount = recordSpan(spanCount, nalStart, nalEnd)
                            totalPayloadBytes += (nalEnd - nalStart)
                        }
                        NAL_CLASS_VCL_KEYFRAME -> {
                            hasVcl = true
                            hasKeyframeVcl = true
                            spanCount = recordSpan(spanCount, nalStart, nalEnd)
                            totalPayloadBytes += (nalEnd - nalStart)
                        }
                    }
                } else {
                    droppedAnyNal = true
                }
                oneIdx = nextOne
            }

            if (spanCount == 0) return null

            if (!hasVcl) {
                for (k in 0 until spanCount) {
                    appendToPendingPrefix(data, nalSpans[k * 2], nalSpans[k * 2 + 1])
                }
                return null
            }

            val firstStart = nalSpans[0]
            var alreadyCanonical = (pendingPrefixLen == 0) &&
                !droppedAnyNal &&
                (firstStart == offset + 4) &&
                data[offset] == 0.toByte() &&
                data[offset + 1] == 0.toByte() &&
                data[offset + 2] == 0.toByte() &&
                data[offset + 3] == 1.toByte() &&
                nalSpans[(spanCount - 1) * 2 + 1] == end
            if (alreadyCanonical) {
                for (k in 1 until spanCount) {
                    val prevEnd = nalSpans[(k - 1) * 2 + 1]
                    val curStart = nalSpans[k * 2]
                    if (curStart != prevEnd + 4) {
                        alreadyCanonical = false
                        break
                    }
                }
            }
            if (alreadyCanonical) {
                return NormalizedAnnexBSlice(data, offset, length, isKeyframeVcl = hasKeyframeVcl)
            }

            val outLen = pendingPrefixLen + spanCount * 4 + totalPayloadBytes
            ensureScratch(outLen)
            var dst = 0
            if (pendingPrefixLen > 0) {
                System.arraycopy(pendingPrefix, 0, scratch, 0, pendingPrefixLen)
                dst = pendingPrefixLen
                pendingPrefixLen = 0
            }
            for (k in 0 until spanCount) {
                val s = nalSpans[k * 2]
                val e = nalSpans[k * 2 + 1]
                val len = e - s
                scratch[dst] = 0
                scratch[dst + 1] = 0
                scratch[dst + 2] = 0
                scratch[dst + 3] = 1
                dst += 4
                System.arraycopy(data, s, scratch, dst, len)
                dst += len
            }
            return NormalizedAnnexBSlice(scratch, 0, outLen, isKeyframeVcl = hasKeyframeVcl)
        }
    }
}
