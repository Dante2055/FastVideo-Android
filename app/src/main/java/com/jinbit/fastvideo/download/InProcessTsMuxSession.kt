package com.jinbit.fastvideo.download

import android.media.MediaCodec
import android.media.MediaMuxer
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import com.jinbit.fastvideo.net.AdtsAacSanitizer
import com.jinbit.fastvideo.net.MpegTsSanitizer
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * High-throughput, zero-Binder-IPC in-process HLS MPEG-TS -> MP4 muxing engine built on Media3
 * [TsExtractor] (`MODE_HLS`).
 *
 * Built-in safeguards against all four streaming remux hazards:
 * 1. **Continuous-Run Streaming & Spliced-Ad Guard**: feeds contiguous clean segments through a single
 *    live [TsExtractor] with a 512 KB sequential buffer (zero tail seeks, zero repeated init), while
 *    flushing & resetting cleanly at `#EXT-X-DISCONTINUITY` or unmarked PTS jumps; protects the main
 *    feature header from short heterogeneous pre-roll ads and skips incompatible mid-roll spliced tracks.
 * 2. **33-Bit PTS Wrap-Around vs. Discontinuity Separation**: uses `TimestampAdjuster(MODE_NO_OFFSET)`
 *    within each continuous run so natural 26.5-hour (`2^33`) PTS rollovers unwrap seamlessly, while
 *    spliced segments starting at `PTS = 0` get an isolated run anchored to `prevSegEndUs`.
 * 3. **Pre-Start Sample Queue**: buffers early packets arriving between PMT `endTracks()` and video
 *    `SPS/PPS` format extraction so `0` opening audio/video frames are ever dropped before `MediaMuxer.start()`.
 * 4. **No Silent Mute-MP4 Degradation**: if the source TS declares an audio track whose codec (e.g. MP3
 *    or AC-3) is rejected by Android's MP4 `MediaMuxer`, returns [Outcome.INIT_MUXER_FAILED] immediately
 *    so the caller preserves 100% lossless audio via `.ts` direct output instead of producing a silent MP4.
 */
@OptIn(UnstableApi::class)
internal class InProcessTsMuxSession(
    private val sink: Mp4SampleSink
) {
    constructor(partMp4: File) : this(AndroidMediaMuxerSink(partMp4))

    enum class Outcome {
        OK,
        CORRUPT_OR_EMPTY,
        INIT_MUXER_FAILED
    }

    data class ByteSlice(
        val bytes: ByteArray,
        val offset: Int,
        val length: Int
    )

    data class PackSubRun(
        val firstSegIdx: Int,
        val lastSegIdx: Int,
        val startOffset: Long,
        val byteLength: Long,
        val expectedDurationUs: Long,
        val firstPts: MpegTsSanitizer.SegmentFirstPts,
        val forceDiscontinuity: Boolean
    )

    internal interface Mp4SampleSink {
        fun configureAndStart(videoFormat: Format, audioFormat: Format?): Boolean
        fun writeVideoSample(data: ByteArray, offset: Int, size: Int, ptsUs: Long, isKeyFrame: Boolean)
        fun writeAudioSample(data: ByteArray, offset: Int, size: Int, ptsUs: Long, isKeyFrame: Boolean)
        fun stopAndRelease()
        fun abortAndDelete()
        fun safeClose()
    }

    private class AndroidMediaMuxerSink(private val partMp4: File) : Mp4SampleSink {
        private var muxer: MediaMuxer? = null
        private var started = false
        private var videoTrackIndex = -1
        private var audioTrackIndex = -1
        private var writtenVideoSamples = 0
        private var writtenAudioSamples = 0

        private val bufferInfo = MediaCodec.BufferInfo()
        private var cachedVideoArr: ByteArray? = null
        private var cachedVideoBuf: ByteBuffer? = null
        private var cachedAudioArr: ByteArray? = null
        private var cachedAudioBuf: ByteBuffer? = null

        override fun configureAndStart(videoFormat: Format, audioFormat: Format?): Boolean {
            var created: MediaMuxer? = null
            return try {
                val m = MediaMuxer(partMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                created = m
                val vMediaFmt = HlsMuxDownloader.buildMuxerMediaFormat(videoFormat, isVideo = true)
                val mv = m.addTrack(vMediaFmt)
                val ma = if (audioFormat != null) {
                    // Do NOT swallow audio addTrack exceptions (e.g. MP3/AC-3 in TS) into a silent MP4!
                    val aMediaFmt = HlsMuxDownloader.buildMuxerMediaFormat(audioFormat, isVideo = false)
                    m.addTrack(aMediaFmt)
                } else {
                    -1
                }
                m.start()
                muxer = m
                videoTrackIndex = mv
                audioTrackIndex = ma
                writtenVideoSamples = 0
                writtenAudioSamples = 0
                started = true
                true
            } catch (_: Throwable) {
                try { created?.release() } catch (_: Throwable) {}
                partMp4.delete()
                false
            }
        }

        override fun writeVideoSample(data: ByteArray, offset: Int, size: Int, ptsUs: Long, isKeyFrame: Boolean) {
            val m = muxer ?: return
            if (!started || videoTrackIndex < 0 || size <= 0) return
            var buf = cachedVideoBuf
            if (buf == null || cachedVideoArr !== data) {
                cachedVideoArr = data
                buf = ByteBuffer.wrap(data)
                cachedVideoBuf = buf
            }
            buf.clear()
            val flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            bufferInfo.set(offset, size, ptsUs, flags)
            m.writeSampleData(videoTrackIndex, buf, bufferInfo)
            writtenVideoSamples++
        }

        override fun writeAudioSample(data: ByteArray, offset: Int, size: Int, ptsUs: Long, isKeyFrame: Boolean) {
            val m = muxer ?: return
            if (!started || audioTrackIndex < 0 || size <= 0) return
            var buf = cachedAudioBuf
            if (buf == null || cachedAudioArr !== data) {
                cachedAudioArr = data
                buf = ByteBuffer.wrap(data)
                cachedAudioBuf = buf
            }
            buf.clear()
            val flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            bufferInfo.set(offset, size, ptsUs, flags)
            m.writeSampleData(audioTrackIndex, buf, bufferInfo)
            writtenAudioSamples++
        }

        override fun stopAndRelease() {
            val m = muxer
            muxer = null
            val wasStarted = started
            started = false
            if (!wasStarted || m == null) {
                try { m?.release() } catch (_: Throwable) {}
                partMp4.delete()
                throw IllegalStateException("MP4 混流器未写入有效视频轨道")
            }
            if (writtenVideoSamples <= 0) {
                try { m.release() } catch (_: Throwable) {}
                partMp4.delete()
                throw IllegalStateException("MP4 混流器未收到有效视频帧")
            }
            try {
                m.stop()
            } finally {
                try { m.release() } catch (_: Throwable) {}
            }
        }

        override fun abortAndDelete() {
            safeClose()
            partMp4.delete()
        }

        override fun safeClose() {
            try { if (started) muxer?.stop() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
            muxer = null
            started = false
            videoTrackIndex = -1
            audioTrackIndex = -1
        }
    }

    private val sharedIoBuf = ByteArray(IO_BUFFER_BYTES)
    private val headerPeekBuf = ByteArray(384)
    private val videoPtsSanitizer = AdtsAacSanitizer.VideoPtsSanitizer()
    private val annexBNormalizer = AdtsAacSanitizer.AnnexBNalNormalizer()

    var muxerStarted: Boolean = false
        private set
    var prevSegEndUs: Long = 0L
        private set
    private var lastWrittenAudioPtsUs: Long = -1L

    private var lockedPrimaryVideoFormat: Format? = null
    private var lockedPrimaryAudioFormat: Format? = null
    private var primaryVideoFormat: Format? = null
    private var primaryAudioFormat: Format? = null

    private var activeTsRun: TsRunState? = null

    fun advanceOnBrokenSegment(durationUs: Long) {
        activeTsRun?.close()
        activeTsRun = null
        annexBNormalizer.reset()
        prevSegEndUs += durationUs.coerceAtLeast(0L)
    }

    fun stopAndRelease() {
        activeTsRun?.close()
        activeTsRun = null
        annexBNormalizer.reset()
        sink.stopAndRelease()
        muxerStarted = false
    }

    fun abortAndDelete() {
        activeTsRun?.close()
        activeTsRun = null
        annexBNormalizer.reset()
        sink.abortAndDelete()
        muxerStarted = false
    }

    fun safeClose() {
        activeTsRun?.close()
        activeTsRun = null
        annexBNormalizer.reset()
        sink.safeClose()
        muxerStarted = false
    }

    /**
     * Probes the main feature's video/audio [Format]s from a clean post-discontinuity segment inside
     * Pack #0 (`< 1 ms` in-memory scan) so a short heterogeneous pre-roll ad cannot lock the MP4 header
     * to the wrong resolution or sample rate.
     */
    fun probeAndLockPrimaryFormats(raf: RandomAccessFile, offset: Long, maxBytes: Long) {
        if (muxerStarted || lockedPrimaryVideoFormat != null || maxBytes < MpegTsSanitizer.TS_PACKET_SIZE) return
        val probeLen = minOf(maxBytes, 512L * 1024L)
        val reader = RafRangeDataReader(raf, offset, probeLen, sharedIoBuf)
        val (vFmt, aFmt) = probeTsFormatsFromReader(reader, probeLen)
        if (vFmt != null) {
            lockedPrimaryVideoFormat = vFmt
            lockedPrimaryAudioFormat = aFmt
        }
    }

    fun probeAndLockPrimaryFormatsFromBytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        if (muxerStarted || lockedPrimaryVideoFormat != null || length < MpegTsSanitizer.TS_PACKET_SIZE) return
        val probeLen = minOf(length, 512 * 1024)
        val slice = ByteSlice(bytes, offset, probeLen)
        val reader = MemorySlicesDataReader(listOf(slice))
        val (vFmt, aFmt) = probeTsFormatsFromReader(reader, probeLen.toLong())
        if (vFmt != null) {
            lockedPrimaryVideoFormat = vFmt
            lockedPrimaryAudioFormat = aFmt
        }
    }

    internal fun lockPrimaryFormatsDirect(videoFormat: Format, audioFormat: Format?) {
        if (!muxerStarted && lockedPrimaryVideoFormat == null) {
            lockedPrimaryVideoFormat = videoFormat
            lockedPrimaryAudioFormat = audioFormat
        }
    }

    internal fun createRunCoordinator(baseTimelineUs: Long = prevSegEndUs, initialPtsHintUs: Long? = null): RunSampleCoordinator {
        return RunSampleCoordinator(baseTimelineUs, initialPtsHintUs)
    }

    fun muxFile(
        file: File,
        firstVideoPtsUs: Long?,
        firstAudioPtsUs: Long?,
        expectedDurationUs: Long,
        forceDiscontinuity: Boolean,
        isFirstOverall: Boolean
    ): Outcome {
        if (!file.exists() || file.length() <= 0L) return Outcome.CORRUPT_OR_EMPTY
        return RandomAccessFile(file, "r").use { raf ->
            muxRafRange(
                raf = raf,
                startOffset = 0L,
                byteLength = raf.length(),
                firstVideoPtsUs = firstVideoPtsUs,
                firstAudioPtsUs = firstAudioPtsUs,
                expectedDurationUs = expectedDurationUs,
                forceDiscontinuity = forceDiscontinuity,
                isFirstOverall = isFirstOverall
            )
        }
    }

    fun muxRafRange(
        raf: RandomAccessFile,
        startOffset: Long,
        byteLength: Long,
        firstVideoPtsUs: Long?,
        firstAudioPtsUs: Long?,
        expectedDurationUs: Long,
        forceDiscontinuity: Boolean,
        isFirstOverall: Boolean
    ): Outcome {
        if (byteLength <= 0L) return Outcome.CORRUPT_OR_EMPTY
        val peekLen = minOf(byteLength, headerPeekBuf.size.toLong()).toInt()
        raf.seek(startOffset)
        var got = 0
        while (got < peekLen) {
            val r = raf.read(headerPeekBuf, got, peekLen - got)
            if (r <= 0) break
            got += r
        }
        if (got <= 0) return Outcome.CORRUPT_OR_EMPTY
        val isTs = looksLikeMpegTsBytes(headerPeekBuf, 0, got)
        val reader = RafRangeDataReader(raf, startOffset, byteLength, sharedIoBuf)
        return muxFromReader(
            reader = reader,
            byteLength = byteLength,
            isMpegTs = isTs,
            firstVideoPtsUs = firstVideoPtsUs,
            firstAudioPtsUs = firstAudioPtsUs,
            expectedDurationUs = expectedDurationUs,
            forceDiscontinuity = forceDiscontinuity,
            isFirstOverall = isFirstOverall
        )
    }

    fun muxMemorySlices(
        slices: List<ByteSlice>,
        firstVideoPtsUs: Long?,
        firstAudioPtsUs: Long?,
        expectedDurationUs: Long,
        forceDiscontinuity: Boolean,
        isFirstOverall: Boolean
    ): Outcome {
        val totalLen = slices.sumOf { it.length.toLong() }
        if (totalLen <= 0L) return Outcome.CORRUPT_OR_EMPTY
        val first = slices.first()
        val isTs = looksLikeMpegTsBytes(first.bytes, first.offset, first.length)
        val reader = MemorySlicesDataReader(slices)
        return muxFromReader(
            reader = reader,
            byteLength = totalLen,
            isMpegTs = isTs,
            firstVideoPtsUs = firstVideoPtsUs,
            firstAudioPtsUs = firstAudioPtsUs,
            expectedDurationUs = expectedDurationUs,
            forceDiscontinuity = forceDiscontinuity,
            isFirstOverall = isFirstOverall
        )
    }

    private fun muxFromReader(
        reader: SeekableRangeReader,
        byteLength: Long,
        isMpegTs: Boolean,
        firstVideoPtsUs: Long?,
        firstAudioPtsUs: Long?,
        expectedDurationUs: Long,
        forceDiscontinuity: Boolean,
        isFirstOverall: Boolean
    ): Outcome {
        if (!isMpegTs) {
            activeTsRun?.close()
            activeTsRun = null
            annexBNormalizer.reset()
            return muxGenericContainerRange(
                reader = reader,
                byteLength = byteLength,
                expectedDurationUs = expectedDurationUs,
                isFirstOverall = isFirstOverall
            )
        }

        val firstRawPtsUs = minOfNullable(firstVideoPtsUs, firstAudioPtsUs)
        val existing = activeTsRun
        val canReuse = existing != null &&
            !forceDiscontinuity &&
            existing.canContinueWith(firstRawPtsUs)

        val run = if (canReuse) {
            existing!!
        } else {
            existing?.close()
            activeTsRun = null
            annexBNormalizer.reset()
            val fresh = TsRunState(
                baseTimelineUs = prevSegEndUs,
                initialPtsHintUs = firstRawPtsUs
            )
            activeTsRun = fresh
            fresh
        }

        return run.consumeRange(reader, byteLength, expectedDurationUs, isFirstOverall)
    }

    private fun emitResolvedSample(isVideo: Boolean, data: ByteArray, offset: Int, size: Int, rawTimelineUs: Long, isKeyFrame: Boolean): Boolean {
        if (size <= 0) return false
        if (isVideo) {
            val outBytes: ByteArray
            val outOffset: Int
            val outSize: Int
            val effectiveKey: Boolean
            val vMime = primaryVideoFormat?.sampleMimeType
            if (AdtsAacSanitizer.isAnnexBVideoMime(vMime)) {
                val norm = annexBNormalizer.normalizeSample(data, offset, size, mime = vMime!!) ?: return false
                outBytes = norm.bytes
                outOffset = norm.offset
                outSize = norm.length
                effectiveKey = isKeyFrame || norm.isKeyframeVcl
            } else {
                outBytes = data
                outOffset = offset
                outSize = size
                effectiveKey = isKeyFrame
            }
            val ptsUs = videoPtsSanitizer.sanitize(rawTimelineUs.coerceAtLeast(0L))
            sink.writeVideoSample(outBytes, outOffset, outSize, ptsUs, effectiveKey)
            val endEst = ptsUs + DEFAULT_VIDEO_FRAME_DURATION_US
            if (endEst > prevSegEndUs) {
                prevSegEndUs = endEst
            }
            return true
        } else {
            var ptsUs = rawTimelineUs.coerceAtLeast(0L)
            if (ptsUs <= lastWrittenAudioPtsUs) {
                ptsUs = lastWrittenAudioPtsUs + 1_000L
            }
            sink.writeAudioSample(data, offset, size, ptsUs, true)
            lastWrittenAudioPtsUs = ptsUs
            val endEst = ptsUs + DEFAULT_AUDIO_FRAME_DURATION_US
            if (endEst > prevSegEndUs) {
                prevSegEndUs = endEst
            }
            return true
        }
    }

    private class QueuedSample(
        val isVideo: Boolean,
        val payload: ByteArray,
        val unwrappedTimeUs: Long,
        val isKeyFrame: Boolean
    )

    internal inner class RunSampleCoordinator(
        private val baseTimelineUs: Long,
        private var initialPtsHintUs: Long?
    ) {
        var pmtVideoDeclared: Boolean = false
            private set
        var pmtAudioDeclared: Boolean = false
            private set

        private var runVideoFormat: Format? = null
        private var runAudioFormat: Format? = null
        private var runVideoCompatible: Boolean = true
        private var runAudioCompatible: Boolean = true

        private var runOriginUnwrappedUs: Long = C.TIME_UNSET
        var initFailed: Boolean = false
            private set
        private var preStartVideoSamples: Int = 0
        private val pendingQueue = ArrayDeque<QueuedSample>(64)

        private var samplesProcessedInCurrentCall: Int = 0
        private var skippedIncompatibleInCurrentCall: Boolean = false
        private var lastObservedUnwrappedUs: Long = C.TIME_UNSET

        init {
            videoPtsSanitizer.beginSegment(baseTimelineUs)
        }

        fun declarePmtTrack(isVideo: Boolean) {
            if (isVideo) pmtVideoDeclared = true else pmtAudioDeclared = true
        }

        fun beginRangeCall() {
            samplesProcessedInCurrentCall = 0
            skippedIncompatibleInCurrentCall = false
        }

        fun canContinueWith(nextRawPtsUs: Long?): Boolean {
            if (initFailed) return false
            if (!runVideoCompatible || (pmtAudioDeclared && primaryAudioFormat != null && !runAudioCompatible)) {
                return false
            }
            if (nextRawPtsUs == null) return true
            val anchor = lastObservedUnwrappedUs
            if (anchor == C.TIME_UNSET) return true
            val unwrappedNext = unwrapNearUs(nextRawPtsUs, anchor)
            val delta = unwrappedNext - anchor
            return delta in -2_000_000L..45_000_000L
        }

        fun onTrackFormat(isVideo: Boolean, format: Format) {
            if (isVideo) {
                runVideoFormat = format
                val refV = primaryVideoFormat ?: lockedPrimaryVideoFormat
                runVideoCompatible = refV == null || isVideoFormatCompatible(format, refV)
            } else {
                runAudioFormat = format
                val refA = if (muxerStarted) primaryAudioFormat else (lockedPrimaryAudioFormat ?: format)
                runAudioCompatible = if (muxerStarted && primaryAudioFormat == null) {
                    false
                } else if (lockedPrimaryVideoFormat != null && lockedPrimaryAudioFormat == null) {
                    false
                } else {
                    refA != null && isAudioFormatCompatible(format, refA)
                }
            }
            maybeStartSinkAndFlush()
        }

        fun onDecodedSample(
            isVideo: Boolean,
            buffer: ByteArray,
            offset: Int,
            size: Int,
            unwrappedTimeUs: Long,
            isKeyFrame: Boolean
        ) {
            if (initFailed || size <= 0) return
            if (unwrappedTimeUs != C.TIME_UNSET) {
                lastObservedUnwrappedUs = unwrappedTimeUs
            }
            if (runVideoFormat != null && !runVideoCompatible) {
                skippedIncompatibleInCurrentCall = true
                return
            }
            if (!muxerStarted || runOriginUnwrappedUs == C.TIME_UNSET || pendingQueue.isNotEmpty()) {
                val copy = buffer.copyOfRange(offset, offset + size)
                pendingQueue.addLast(QueuedSample(isVideo, copy, unwrappedTimeUs, isKeyFrame))
                if (isVideo) preStartVideoSamples++
                maybeStartSinkAndFlush()
                return
            }
            dispatchSampleToSinkOrSkip(isVideo, buffer, offset, size, unwrappedTimeUs, isKeyFrame)
        }

        fun finishRangeCall(expectedDurationUs: Long, isFirstOverall: Boolean, segStartFloorUs: Long): Outcome {
            if (!initFailed && !muxerStarted && pendingQueue.any { it.isVideo } && runVideoCompatible &&
                (lockedPrimaryVideoFormat != null || runVideoFormat != null)
            ) {
                forceStartSinkWithAvailableTracks()
            }
            if (!initFailed && muxerStarted && pendingQueue.isNotEmpty()) {
                flushPendingQueue()
            }
            if (initFailed) {
                return Outcome.INIT_MUXER_FAILED
            }
            if (skippedIncompatibleInCurrentCall && samplesProcessedInCurrentCall == 0) {
                return Outcome.OK
            }
            if (samplesProcessedInCurrentCall <= 0) {
                return if (isFirstOverall && !muxerStarted) Outcome.INIT_MUXER_FAILED else Outcome.CORRUPT_OR_EMPTY
            }
            if (expectedDurationUs > 0L && prevSegEndUs < segStartFloorUs) {
                prevSegEndUs = segStartFloorUs
            }
            return Outcome.OK
        }

        fun clear() {
            pendingQueue.clear()
        }

        private fun maybeStartSinkAndFlush() {
            if (initFailed) return
            if (!muxerStarted) {
                // Never start MediaMuxer during an incompatible pre-roll ad before a compatible video sample arrives!
                if (!runVideoCompatible || pendingQueue.none { it.isVideo }) return
                val targetV: Format
                val targetA: Format?
                if (lockedPrimaryVideoFormat != null) {
                    targetV = lockedPrimaryVideoFormat!!
                    targetA = lockedPrimaryAudioFormat
                } else {
                    val v = runVideoFormat ?: return
                    val waitingForAudio = pmtAudioDeclared &&
                        runAudioFormat == null &&
                        preStartVideoSamples < MAX_PRE_START_VIDEO_SAMPLES
                    if (waitingForAudio) return
                    targetV = v
                    targetA = runAudioFormat
                }
                startSinkWith(targetV, targetA)
                if (initFailed || !muxerStarted) return
            }
            if (pendingQueue.isNotEmpty() && isRunOriginReady()) {
                flushPendingQueue()
            }
        }

        private fun forceStartSinkWithAvailableTracks() {
            if (initFailed || muxerStarted) return
            val targetV = lockedPrimaryVideoFormat ?: runVideoFormat ?: return
            val targetA = if (lockedPrimaryVideoFormat != null) lockedPrimaryAudioFormat else runAudioFormat
            startSinkWith(targetV, targetA)
        }

        private fun startSinkWith(targetV: Format, targetA: Format?) {
            if (!sink.configureAndStart(targetV, targetA)) {
                initFailed = true
                pendingQueue.clear()
                return
            }
            muxerStarted = true
            primaryVideoFormat = targetV
            primaryAudioFormat = targetA
            runVideoFormat?.let { runVideoCompatible = isVideoFormatCompatible(it, targetV) }
            runAudioFormat?.let {
                runAudioCompatible = targetA != null && isAudioFormatCompatible(it, targetA)
            }
        }

        private fun isRunOriginReady(): Boolean {
            if (runOriginUnwrappedUs != C.TIME_UNSET) return true
            val needBothTracks = pmtVideoDeclared && pmtAudioDeclared &&
                runVideoCompatible && runAudioCompatible &&
                primaryAudioFormat != null
            var videoCount = 0
            var hasA = false
            for (q in pendingQueue) {
                if (q.isVideo) videoCount++ else hasA = true
            }
            // Buffer at least MIN_ORIGIN_VIDEO_SAMPLES (6 frames = 1 B-pyramid GOP) before locking
            // runOriginUnwrappedUs so Open-GOP leading B-frames (PTS < IDR PTS) are never clamped/inverted!
            if (videoCount >= MIN_ORIGIN_VIDEO_SAMPLES && (!needBothTracks || hasA)) {
                return true
            }
            return pendingQueue.size >= MAX_ORIGIN_ALIGN_SAMPLES
        }

        private fun ensureRunOriginInitialized() {
            if (runOriginUnwrappedUs != C.TIME_UNSET) return
            var minSampleUs = Long.MAX_VALUE
            for (q in pendingQueue) {
                val compat = if (q.isVideo) runVideoCompatible else (runAudioCompatible && primaryAudioFormat != null)
                if (compat && q.unwrappedTimeUs != C.TIME_UNSET && q.unwrappedTimeUs < minSampleUs) {
                    minSampleUs = q.unwrappedTimeUs
                }
            }
            if (minSampleUs == Long.MAX_VALUE) {
                minSampleUs = initialPtsHintUs ?: 0L
            } else {
                val hint = initialPtsHintUs
                if (hint != null) {
                    val unwrappedHint = unwrapNearUs(hint, minSampleUs)
                    if (unwrappedHint in (minSampleUs - 500_000L)..minSampleUs) {
                        minSampleUs = unwrappedHint
                    }
                }
            }
            runOriginUnwrappedUs = minSampleUs
            initialPtsHintUs = null
        }

        private fun flushPendingQueue() {
            if (pendingQueue.isEmpty()) return
            ensureRunOriginInitialized()
            while (pendingQueue.isNotEmpty()) {
                val q = pendingQueue.removeFirst()
                dispatchSampleToSinkOrSkip(
                    isVideo = q.isVideo,
                    data = q.payload,
                    offset = 0,
                    size = q.payload.size,
                    unwrappedTimeUs = q.unwrappedTimeUs,
                    isKeyFrame = q.isKeyFrame
                )
            }
        }

        private fun dispatchSampleToSinkOrSkip(
            isVideo: Boolean,
            data: ByteArray,
            offset: Int,
            size: Int,
            unwrappedTimeUs: Long,
            isKeyFrame: Boolean
        ) {
            if (!runVideoCompatible) {
                skippedIncompatibleInCurrentCall = true
                return
            }
            if (!isVideo && (!runAudioCompatible || primaryAudioFormat == null)) {
                return
            }
            val timelineUs = if (unwrappedTimeUs != C.TIME_UNSET && runOriginUnwrappedUs != C.TIME_UNSET) {
                baseTimelineUs + (unwrappedTimeUs - runOriginUnwrappedUs)
            } else {
                prevSegEndUs
            }
            if (emitResolvedSample(isVideo, data, offset, size, timelineUs, isKeyFrame)) {
                samplesProcessedInCurrentCall++
            }
        }
    }

    private inner class TsRunState(
        baseTimelineUs: Long,
        initialPtsHintUs: Long?
    ) {
        private val coordinator = RunSampleCoordinator(baseTimelineUs, initialPtsHintUs)
        private val timestampAdjuster = TimestampAdjuster(TimestampAdjuster.MODE_NO_OFFSET)
        private val extractor = createHlsTsExtractor(timestampAdjuster)

        private var pmtVideoTrackId: Int = -1
        private var pmtAudioTrackId: Int = -1
        private val videoOutput = StreamTrackOutput(isVideo = true)
        private val audioOutput = StreamTrackOutput(isVideo = false)
        private val posHolder = PositionHolder()

        init {
            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    return when (type) {
                        C.TRACK_TYPE_VIDEO -> {
                            if (pmtVideoTrackId == -1 || pmtVideoTrackId == id) {
                                pmtVideoTrackId = id
                                coordinator.declarePmtTrack(isVideo = true)
                                videoOutput
                            } else {
                                DiscardTrackOutput
                            }
                        }
                        C.TRACK_TYPE_AUDIO -> {
                            if (pmtAudioTrackId == -1 || pmtAudioTrackId == id) {
                                pmtAudioTrackId = id
                                coordinator.declarePmtTrack(isVideo = false)
                                audioOutput
                            } else {
                                DiscardTrackOutput
                            }
                        }
                        else -> DiscardTrackOutput
                    }
                }

                override fun endTracks() {}

                override fun seekMap(seekMap: SeekMap) {}
            })
        }

        fun canContinueWith(nextRawPtsUs: Long?): Boolean =
            coordinator.canContinueWith(nextRawPtsUs)

        fun consumeRange(
            reader: SeekableRangeReader,
            byteLength: Long,
            expectedDurationUs: Long,
            isFirstOverall: Boolean
        ): Outcome {
            coordinator.beginRangeCall()
            val segStartFloorUs = prevSegEndUs
            return try {
                var input = DefaultExtractorInput(reader, 0L, byteLength)
                while (!coordinator.initFailed) {
                    val res = extractor.read(input, posHolder)
                    if (res == Extractor.RESULT_SEEK) {
                        reader.seek(posHolder.position)
                        input = DefaultExtractorInput(reader, posHolder.position, byteLength)
                    } else if (res == Extractor.RESULT_END_OF_INPUT) {
                        break
                    }
                }
                coordinator.finishRangeCall(expectedDurationUs, isFirstOverall, segStartFloorUs)
            } catch (_: Throwable) {
                if (isFirstOverall && !muxerStarted) Outcome.INIT_MUXER_FAILED else Outcome.CORRUPT_OR_EMPTY
            }
        }

        fun close() {
            try { extractor.release() } catch (_: Throwable) {}
            coordinator.clear()
        }

        private inner class StreamTrackOutput(private val isVideo: Boolean) : TrackOutput {
            private var pending = ByteArray(if (isVideo) 512 * 1024 else 32 * 1024)
            private var pendingLen = 0

            private fun ensureCapacity(extra: Int) {
                val needed = pendingLen + extra
                if (needed <= pending.size) return
                var newCap = pending.size * 2
                while (newCap < needed) newCap *= 2
                pending = pending.copyOf(newCap)
            }

            override fun format(format: Format) {
                coordinator.onTrackFormat(isVideo, format)
            }

            override fun sampleData(
                input: DataReader,
                length: Int,
                allowEndOfInput: Boolean,
                sampleDataPart: Int
            ): Int {
                ensureCapacity(length)
                val r = input.read(pending, pendingLen, length)
                if (r == C.RESULT_END_OF_INPUT) {
                    if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                    throw EOFException()
                }
                pendingLen += r
                return r
            }

            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                ensureCapacity(length)
                data.readBytes(pending, pendingLen, length)
                pendingLen += length
            }

            override fun sampleMetadata(
                timeUs: Long,
                flags: Int,
                size: Int,
                offset: Int,
                cryptoData: TrackOutput.CryptoData?
            ) {
                if (size <= 0) {
                    pendingLen = offset.coerceIn(0, pendingLen)
                    return
                }
                val sampleStart = (pendingLen - size - offset).coerceAtLeast(0)
                val safeSize = size.coerceAtMost(pendingLen - sampleStart)
                if (safeSize > 0) {
                    val isKey = (flags and C.BUFFER_FLAG_KEY_FRAME) != 0
                    coordinator.onDecodedSample(isVideo, pending, sampleStart, safeSize, timeUs, isKey)
                }
                if (offset > 0 && pendingLen >= offset) {
                    System.arraycopy(pending, pendingLen - offset, pending, 0, offset)
                    pendingLen = offset
                } else {
                    pendingLen = 0
                }
            }
        }
    }

    /**
     * In-process fallback for non-TS HLS segments (e.g. self-initializing fMP4 segments without `#EXT-X-MAP`).
     */
    private fun muxGenericContainerRange(
        reader: SeekableRangeReader,
        byteLength: Long,
        expectedDurationUs: Long,
        isFirstOverall: Boolean
    ): Outcome {
        var extractor: Extractor? = null
        return try {
            reader.seek(0L)
            var input = DefaultExtractorInput(reader, 0L, byteLength)
            val candidates = DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true)
                .createExtractors()
            var chosen: Extractor? = null
            for (ext in candidates) {
                input.resetPeekPosition()
                val ok = try { ext.sniff(input) } catch (_: Throwable) { false }
                if (ok) {
                    input.resetPeekPosition()
                    chosen = ext
                    break
                } else {
                    try { ext.release() } catch (_: Throwable) {}
                }
            }
            if (chosen == null) {
                return if (isFirstOverall && !muxerStarted) Outcome.INIT_MUXER_FAILED else Outcome.CORRUPT_OR_EMPTY
            }
            extractor = chosen

            val baseUs = prevSegEndUs
            videoPtsSanitizer.beginSegment(baseUs)

            var vFmt: Format? = null
            var aFmt: Format? = null
            var vTrackId = -1
            var aTrackId = -1
            var tracksEnded = false
            var initFailed = false
            var originUs = Long.MAX_VALUE
            var writtenSamples = 0
            val queue = ArrayDeque<QueuedSample>(64)

            fun tryFlushGeneric() {
                if (initFailed) return
                if (!muxerStarted) {
                    val v = lockedPrimaryVideoFormat ?: vFmt ?: return
                    if (aTrackId != -1 && aFmt == null && queue.size < MAX_PRE_START_VIDEO_SAMPLES) return
                    val a = if (lockedPrimaryVideoFormat != null) lockedPrimaryAudioFormat else aFmt
                    if (!sink.configureAndStart(v, a)) {
                        initFailed = true
                        queue.clear()
                        return
                    }
                    muxerStarted = true
                    primaryVideoFormat = v
                    primaryAudioFormat = a
                }
                if (originUs == Long.MAX_VALUE && queue.isNotEmpty()) {
                    if (aTrackId != -1 && vTrackId != -1 && queue.size < 16) {
                        val hasBoth = queue.any { it.isVideo } && queue.any { !it.isVideo }
                        if (!hasBoth) return
                    }
                    originUs = queue.filter { it.unwrappedTimeUs != C.TIME_UNSET }
                        .minOfOrNull { it.unwrappedTimeUs } ?: 0L
                }
                if (originUs != Long.MAX_VALUE) {
                    while (queue.isNotEmpty()) {
                        val q = queue.removeFirst()
                        if (!q.isVideo && primaryAudioFormat == null) continue
                        val tUs = if (q.unwrappedTimeUs != C.TIME_UNSET) baseUs + (q.unwrappedTimeUs - originUs) else prevSegEndUs
                        if (emitResolvedSample(q.isVideo, q.payload, 0, q.payload.size, tUs, q.isKeyFrame)) {
                            writtenSamples++
                        }
                    }
                }
            }

            class GenericOut(val isVideo: Boolean) : TrackOutput {
                private var buf = ByteArray(if (isVideo) 512 * 1024 else 32 * 1024)
                private var len = 0
                override fun format(format: Format) {
                    if (isVideo) vFmt = format else aFmt = format
                    tryFlushGeneric()
                }
                override fun sampleData(inp: DataReader, length: Int, allowEndOfInput: Boolean, part: Int): Int {
                    if (len + length > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + length))
                    val r = inp.read(buf, len, length)
                    if (r == C.RESULT_END_OF_INPUT) {
                        if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                        throw EOFException()
                    }
                    len += r
                    return r
                }
                override fun sampleData(data: ParsableByteArray, length: Int, part: Int) {
                    if (len + length > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + length))
                    data.readBytes(buf, len, length)
                    len += length
                }
                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                    if (size > 0) {
                        val st = (len - size - offset).coerceAtLeast(0)
                        val sz = size.coerceAtMost(len - st)
                        if (sz > 0) {
                            val isKey = (flags and C.BUFFER_FLAG_KEY_FRAME) != 0
                            if (!muxerStarted || originUs == Long.MAX_VALUE || queue.isNotEmpty()) {
                                queue.addLast(QueuedSample(isVideo, buf.copyOfRange(st, st + sz), timeUs, isKey))
                                tryFlushGeneric()
                            } else if (isVideo || primaryAudioFormat != null) {
                                val tUs = if (timeUs != C.TIME_UNSET) baseUs + (timeUs - originUs) else prevSegEndUs
                                if (emitResolvedSample(isVideo, buf, st, sz, tUs, isKey)) {
                                    writtenSamples++
                                }
                            }
                        }
                    }
                    if (offset > 0 && len >= offset) {
                        System.arraycopy(buf, len - offset, buf, 0, offset)
                        len = offset
                    } else {
                        len = 0
                    }
                }
            }

            val vOut = GenericOut(true)
            val aOut = GenericOut(false)
            chosen.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    return when (type) {
                        C.TRACK_TYPE_VIDEO -> if (vTrackId == -1 || vTrackId == id) { vTrackId = id; vOut } else DiscardTrackOutput
                        C.TRACK_TYPE_AUDIO -> if (aTrackId == -1 || aTrackId == id) { aTrackId = id; aOut } else DiscardTrackOutput
                        else -> DiscardTrackOutput
                    }
                }
                override fun endTracks() { tracksEnded = true }
                override fun seekMap(seekMap: SeekMap) {}
            })

            val ph = PositionHolder()
            while (!initFailed) {
                val r = chosen.read(input, ph)
                if (r == Extractor.RESULT_SEEK) {
                    reader.seek(ph.position)
                    input = DefaultExtractorInput(reader, ph.position, byteLength)
                } else if (r == Extractor.RESULT_END_OF_INPUT) {
                    break
                }
            }
            if (!initFailed && queue.isNotEmpty()) {
                if (!muxerStarted && (lockedPrimaryVideoFormat != null || vFmt != null)) {
                    val v = lockedPrimaryVideoFormat ?: vFmt!!
                    val a = if (lockedPrimaryVideoFormat != null) lockedPrimaryAudioFormat else aFmt
                    if (!sink.configureAndStart(v, a)) initFailed = true else {
                        muxerStarted = true
                        primaryVideoFormat = v
                        primaryAudioFormat = a
                    }
                }
                if (!initFailed && muxerStarted) {
                    if (originUs == Long.MAX_VALUE) {
                        originUs = queue.filter { it.unwrappedTimeUs != C.TIME_UNSET }
                            .minOfOrNull { it.unwrappedTimeUs } ?: 0L
                    }
                    while (queue.isNotEmpty()) {
                        val q = queue.removeFirst()
                        if (!q.isVideo && primaryAudioFormat == null) continue
                        val tUs = if (q.unwrappedTimeUs != C.TIME_UNSET) baseUs + (q.unwrappedTimeUs - originUs) else prevSegEndUs
                        if (emitResolvedSample(q.isVideo, q.payload, 0, q.payload.size, tUs, q.isKeyFrame)) {
                            writtenSamples++
                        }
                    }
                }
            }
            if (initFailed) return Outcome.INIT_MUXER_FAILED
            if (writtenSamples <= 0) {
                return if (isFirstOverall && !muxerStarted) Outcome.INIT_MUXER_FAILED else Outcome.CORRUPT_OR_EMPTY
            }
            if (expectedDurationUs > 0L && prevSegEndUs < baseUs + expectedDurationUs / 2) {
                prevSegEndUs = maxOf(prevSegEndUs, baseUs + expectedDurationUs)
            }
            Outcome.OK
        } catch (_: Throwable) {
            if (isFirstOverall && !muxerStarted) Outcome.INIT_MUXER_FAILED else Outcome.CORRUPT_OR_EMPTY
        } finally {
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    private interface SeekableRangeReader : DataReader {
        fun seek(newPos: Long)
    }

    private class RafRangeDataReader(
        private val raf: RandomAccessFile,
        private val rangeStartOffset: Long,
        private val rangeLength: Long,
        private val buf: ByteArray
    ) : SeekableRangeReader {
        private var bufRangeRelStart = 0L
        private var bufPos = 0
        private var bufLen = 0
        private var relLogicalPos = 0L
        private var rafCursor = -1L

        override fun seek(newPos: Long) {
            val clamped = newPos.coerceIn(0L, rangeLength)
            val bufEnd = bufRangeRelStart + bufLen
            if (bufLen > 0 && clamped in bufRangeRelStart..bufEnd) {
                bufPos = (clamped - bufRangeRelStart).toInt()
                relLogicalPos = clamped
            } else {
                bufPos = 0
                bufLen = 0
                relLogicalPos = clamped
            }
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length <= 0) return 0
            val remainInRange = rangeLength - relLogicalPos
            if (remainInRange <= 0L) return C.RESULT_END_OF_INPUT
            val maxToRead = minOf(length.toLong(), remainInRange).toInt()

            if (bufPos >= bufLen) {
                val absPos = rangeStartOffset + relLogicalPos
                if (maxToRead >= buf.size) {
                    if (rafCursor != absPos) raf.seek(absPos)
                    val direct = raf.read(target, offset, maxToRead)
                    if (direct <= 0) return C.RESULT_END_OF_INPUT
                    relLogicalPos += direct.toLong()
                    rafCursor = absPos + direct.toLong()
                    return direct
                }
                if (rafCursor != absPos) raf.seek(absPos)
                val fillQuota = minOf(buf.size.toLong(), remainInRange).toInt()
                val filled = raf.read(buf, 0, fillQuota)
                if (filled <= 0) return C.RESULT_END_OF_INPUT
                bufRangeRelStart = relLogicalPos
                bufPos = 0
                bufLen = filled
                rafCursor = absPos + filled.toLong()
            }

            val toCopy = minOf(maxToRead, bufLen - bufPos)
            System.arraycopy(buf, bufPos, target, offset, toCopy)
            bufPos += toCopy
            relLogicalPos += toCopy.toLong()
            return toCopy
        }
    }

    private class MemorySlicesDataReader(
        private val slices: List<ByteSlice>
    ) : SeekableRangeReader {
        private val starts = LongArray(slices.size)
        private val totalLen: Long
        private var logicalPos = 0L
        private var sliceIdx = 0

        init {
            var acc = 0L
            for (i in slices.indices) {
                starts[i] = acc
                acc += slices[i].length.toLong()
            }
            totalLen = acc
        }

        override fun seek(newPos: Long) {
            logicalPos = newPos.coerceIn(0L, totalLen)
            var idx = starts.binarySearch(logicalPos)
            if (idx < 0) idx = (-idx - 2).coerceAtLeast(0)
            sliceIdx = idx
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length <= 0) return 0
            if (logicalPos >= totalLen) return C.RESULT_END_OF_INPUT
            val maxAvail = minOf(length.toLong(), totalLen - logicalPos).toInt()
            var dstOff = offset
            var remain = maxAvail
            while (remain > 0 && sliceIdx < slices.size) {
                val s = slices[sliceIdx]
                val sStart = starts[sliceIdx]
                val sEnd = sStart + s.length.toLong()
                if (logicalPos >= sEnd) {
                    sliceIdx++
                    continue
                }
                val rel = (logicalPos - sStart).toInt()
                val take = minOf(remain, s.length - rel)
                System.arraycopy(s.bytes, s.offset + rel, target, dstOff, take)
                logicalPos += take.toLong()
                dstOff += take
                remain -= take
                if (logicalPos >= sEnd) sliceIdx++
            }
            val copied = maxAvail - remain
            return if (copied <= 0) C.RESULT_END_OF_INPUT else copied
        }
    }

    private object DiscardTrackOutput : TrackOutput {
        private val scratch = ByteArray(8 * 1024)
        override fun format(format: Format) {}
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, part: Int): Int {
            val r = input.read(scratch, 0, minOf(length, scratch.size))
            if (r == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw EOFException()
            }
            return r
        }
        override fun sampleData(data: ParsableByteArray, length: Int, part: Int) {
            data.skipBytes(length)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {}
    }

    companion object {
        private const val IO_BUFFER_BYTES = 512 * 1024
        private const val MAX_PRE_START_VIDEO_SAMPLES = 240
        private const val MIN_ORIGIN_VIDEO_SAMPLES = 6
        private const val MAX_ORIGIN_ALIGN_SAMPLES = 96
        private const val DEFAULT_VIDEO_FRAME_DURATION_US = 33_333L
        private const val DEFAULT_AUDIO_FRAME_DURATION_US = 21_333L

        private const val PTS_MODULO_90K = 1L shl 33 // 8,589,934,592
        internal const val PTS_WRAP_US = (PTS_MODULO_90K * 1_000_000L) / 90_000L // ~95,443,717,688 us

        private const val TS_PAYLOAD_FLAGS =
            DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS or
                DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM or
                DefaultTsPayloadReaderFactory.FLAG_OVERRIDE_CAPTION_DESCRIPTORS

        private fun createHlsTsExtractor(timestampAdjuster: TimestampAdjuster): TsExtractor {
            val payloadFactory = DefaultTsPayloadReaderFactory(TS_PAYLOAD_FLAGS, emptyList())
            return TsExtractor(
                TsExtractor.MODE_HLS,
                TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                SubtitleParser.Factory.UNSUPPORTED,
                timestampAdjuster,
                payloadFactory,
                TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES
            )
        }

        internal fun looksLikeMpegTsBytes(buf: ByteArray, offset: Int, length: Int): Boolean {
            if (length < MpegTsSanitizer.TS_PACKET_SIZE || offset + length > buf.size) return false
            if (buf[offset] != 0x47.toByte()) return false
            if (length >= MpegTsSanitizer.TS_PACKET_SIZE * 2) {
                return buf[offset + MpegTsSanitizer.TS_PACKET_SIZE] == 0x47.toByte()
            }
            return true
        }

        internal fun unwrapNearUs(rawPtsUs: Long, refUnwrappedUs: Long): Long {
            val halfWrap = PTS_WRAP_US / 2L
            val wraps = (refUnwrappedUs + halfWrap) / PTS_WRAP_US
            val c0 = rawPtsUs + PTS_WRAP_US * (wraps - 1L)
            val c1 = rawPtsUs + PTS_WRAP_US * wraps
            val c2 = rawPtsUs + PTS_WRAP_US * (wraps + 1L)
            var best = c1
            if (abs(c0 - refUnwrappedUs) < abs(best - refUnwrappedUs)) best = c0
            if (abs(c2 - refUnwrappedUs) < abs(best - refUnwrappedUs)) best = c2
            return best
        }

        internal fun unwrapPtsDeltaUs(fromRawPtsUs: Long, toRawPtsUs: Long): Long {
            return unwrapNearUs(toRawPtsUs, fromRawPtsUs) - fromRawPtsUs
        }

        internal fun isVideoFormatCompatible(candidate: Format, primary: Format): Boolean {
            if (candidate.sampleMimeType != primary.sampleMimeType) return false
            if (primary.width > 0 && candidate.width > 0 && primary.height > 0 && candidate.height > 0) {
                if (candidate.width != primary.width || candidate.height != primary.height) {
                    return false
                }
            }
            return true
        }

        internal fun isAudioFormatCompatible(candidate: Format, primary: Format): Boolean {
            if (candidate.sampleMimeType != primary.sampleMimeType) return false
            if (primary.sampleRate > 0 && candidate.sampleRate > 0 && candidate.sampleRate != primary.sampleRate) {
                return false
            }
            if (primary.channelCount > 0 && candidate.channelCount > 0 && candidate.channelCount != primary.channelCount) {
                return false
            }
            return true
        }

        /**
         * If an HLS playlist starts with a short pre-roll segment block (`<= 35s`) followed by
         * `#EXT-X-DISCONTINUITY` and a substantially longer main program (`>= 60s`), returns the
         * index of the first main-program segment so its track formats can be locked upfront.
         */
        internal fun findCleanFormatProbeIndex(segments: List<HlsMuxDownloader.HlsSegmentSpec>): Int {
            if (segments.size < 3) return -1
            val searchLimit = minOf(12, segments.lastIndex)
            var preRollDurUs = 0L
            for (i in 0..searchLimit) {
                if (i > 0 && segments[i].discontinuity) {
                    if (preRollDurUs > 35_000_000L) return -1
                    val postEnd = minOf(segments.size, i + 64)
                    val postDurUs = (i until postEnd).sumOf { segments[it].durationUs }
                    return if (postDurUs >= 60_000_000L) i else -1
                }
                preRollDurUs += segments[i].durationUs
            }
            return -1
        }

        /**
         * Groups a 64-segment pack's entries into `1..K` contiguous byte runs:
         * - Inspects every segment's leading PES header (`<= 64` tiny header peeks per 160 MB pack, `< 0.5 ms`)
         *   so both natural 33-bit (`2^33`) PTS wrap-arounds stay a single zero-seek contiguous [PackSubRun]
         *   AND unmarked mid-pack spliced ads (e.g. 15s `PTS 0..15s` inserted without `#EXT-X-DISCONTINUITY`)
         *   are always split cleanly at their exact segment boundaries!
         */
        internal fun planPackSubRuns(
            entries: List<HlsMuxDownloader.PackEntry>,
            segments: List<HlsMuxDownloader.HlsSegmentSpec>,
            readFirstPts: (HlsMuxDownloader.PackEntry) -> MpegTsSanitizer.SegmentFirstPts
        ): List<PackSubRun> {
            if (entries.isEmpty()) return emptyList()
            val firstEntry = entries.first()
            val firstSpec = segments[firstEntry.segIdx]
            val firstPts = readFirstPts(firstEntry)

            if (entries.size == 1) {
                return listOf(
                    PackSubRun(
                        firstSegIdx = firstEntry.segIdx,
                        lastSegIdx = firstEntry.segIdx,
                        startOffset = firstEntry.offset,
                        byteLength = firstEntry.length.toLong(),
                        expectedDurationUs = firstSpec.durationUs,
                        firstPts = firstPts,
                        forceDiscontinuity = firstSpec.discontinuity
                    )
                )
            }

            // Precision boundary scan across all entries in the pack (<= 64 segments):
            // merges contiguous segments (including across natural 33-bit rollover) into a single run,
            // and splits strictly where an explicit #EXT-X-DISCONTINUITY or unmarked PTS reset/jump occurs.
            val runs = ArrayList<PackSubRun>(4)
            var runStartIdx = 0
            var runFirstPts = firstPts
            var runBytes = firstEntry.length.toLong()
            var runDurUs = firstSpec.durationUs
            var runForceDisc = firstSpec.discontinuity
            var prevPtsUs = minOfNullable(firstPts.firstVideoPtsUs, firstPts.firstAudioPtsUs)
            var prevDurUs = firstSpec.durationUs

            for (k in 1 until entries.size) {
                val curEntry = entries[k]
                val curSpec = segments[curEntry.segIdx]
                val curPts = readFirstPts(curEntry)
                val curPtsUs = minOfNullable(curPts.firstVideoPtsUs, curPts.firstAudioPtsUs)

                val isPtsJump = if (prevPtsUs != null && curPtsUs != null) {
                    val delta = unwrapPtsDeltaUs(prevPtsUs, curPtsUs)
                    val maxStep = maxOf(45_000_000L, prevDurUs * 4L)
                    delta < -2_000_000L || delta > maxStep
                } else {
                    false
                }

                if (curSpec.discontinuity || isPtsJump) {
                    val startEntry = entries[runStartIdx]
                    val endEntry = entries[k - 1]
                    runs.add(
                        PackSubRun(
                            firstSegIdx = startEntry.segIdx,
                            lastSegIdx = endEntry.segIdx,
                            startOffset = startEntry.offset,
                            byteLength = runBytes,
                            expectedDurationUs = runDurUs,
                            firstPts = runFirstPts,
                            forceDiscontinuity = runForceDisc
                        )
                    )
                    runStartIdx = k
                    runFirstPts = curPts
                    runBytes = curEntry.length.toLong()
                    runDurUs = curSpec.durationUs
                    runForceDisc = true
                } else {
                    runBytes += curEntry.length.toLong()
                    runDurUs += curSpec.durationUs
                }

                if (curPtsUs != null) {
                    prevPtsUs = curPtsUs
                }
                prevDurUs = curSpec.durationUs
            }

            val finalStart = entries[runStartIdx]
            val finalEnd = entries.last()
            runs.add(
                PackSubRun(
                    firstSegIdx = finalStart.segIdx,
                    lastSegIdx = finalEnd.segIdx,
                    startOffset = finalStart.offset,
                    byteLength = runBytes,
                    expectedDurationUs = runDurUs,
                    firstPts = runFirstPts,
                    forceDiscontinuity = runForceDisc
                )
            )
            return runs
        }

        private fun probeTsFormatsFromReader(
            reader: SeekableRangeReader,
            byteLength: Long
        ): Pair<Format?, Format?> {
            var extractor: TsExtractor? = null
            return try {
                val ext = createHlsTsExtractor(TimestampAdjuster(TimestampAdjuster.MODE_NO_OFFSET))
                extractor = ext
                var vFmt: Format? = null
                var aFmt: Format? = null
                var vId = -1
                var aId = -1
                var tracksEnded = false

                class FormatProbeTrack(val isVideo: Boolean) : TrackOutput {
                    private val scratch = ByteArray(16 * 1024)
                    override fun format(format: Format) {
                        if (isVideo) vFmt = format else aFmt = format
                    }
                    override fun sampleData(inp: DataReader, length: Int, allowEndOfInput: Boolean, part: Int): Int {
                        val r = inp.read(scratch, 0, minOf(length, scratch.size))
                        if (r == C.RESULT_END_OF_INPUT) {
                            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                            throw EOFException()
                        }
                        return r
                    }
                    override fun sampleData(data: ParsableByteArray, length: Int, part: Int) {
                        data.skipBytes(length)
                    }
                    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {}
                }

                val vProbe = FormatProbeTrack(true)
                val aProbe = FormatProbeTrack(false)
                ext.init(object : ExtractorOutput {
                    override fun track(id: Int, type: Int): TrackOutput {
                        return when (type) {
                            C.TRACK_TYPE_VIDEO -> if (vId == -1 || vId == id) { vId = id; vProbe } else DiscardTrackOutput
                            C.TRACK_TYPE_AUDIO -> if (aId == -1 || aId == id) { aId = id; aProbe } else DiscardTrackOutput
                            else -> DiscardTrackOutput
                        }
                    }
                    override fun endTracks() { tracksEnded = true }
                    override fun seekMap(seekMap: SeekMap) {}
                })

                val input = DefaultExtractorInput(reader, 0L, byteLength)
                val ph = PositionHolder()
                var steps = 0
                while (steps < 1200) {
                    val res = ext.read(input, ph)
                    if (res == Extractor.RESULT_END_OF_INPUT) break
                    if (tracksEnded && vFmt != null && (aId == -1 || aFmt != null)) {
                        break
                    }
                    steps++
                }
                vFmt to aFmt
            } catch (_: Throwable) {
                null to null
            } finally {
                try { extractor?.release() } catch (_: Throwable) {}
            }
        }

        private fun minOfNullable(a: Long?, b: Long?): Long? = when {
            a != null && b != null -> minOf(a, b)
            a != null -> a
            else -> b
        }
    }
}
