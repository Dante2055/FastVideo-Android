package com.jinbit.fastvideo

import com.jinbit.fastvideo.download.DownloadQueueScheduler
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.download.HlsMuxDownloader
import com.jinbit.fastvideo.download.InProcessTsMuxSession
import androidx.media3.common.Format
import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.model.LocalVideoScanner
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.model.TaskStatus
import com.jinbit.fastvideo.net.AdtsAacSanitizer
import com.jinbit.fastvideo.net.AppUpdater
import com.jinbit.fastvideo.net.DesktopSitePolicy
import com.jinbit.fastvideo.net.MpegTsSanitizer
import com.jinbit.fastvideo.sniffer.AdBlocker
import com.jinbit.fastvideo.sniffer.HlsSniffer
import com.jinbit.fastvideo.sniffer.MediaRequestPolicy
import com.jinbit.fastvideo.subtitle.Mp4Tx3gMuxer
import com.jinbit.fastvideo.subtitle.ResolvedSubtitleTrack
import com.jinbit.fastvideo.subtitle.SubtitleCue
import com.jinbit.fastvideo.subtitle.SubtitleParser
import com.jinbit.fastvideo.subtitle.SubtitleTrackSpec
import com.jinbit.fastvideo.ui.PlayerPlaybackPolicy
import com.jinbit.fastvideo.ui.PlayerStatusCluster
import android.os.BatteryManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray

class CoreProtocolAndQueueTest {

    private fun buildValidTsPacket(pid: Int, pusi: Boolean, payload: ByteArray): ByteArray {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        val b1 = ((if (pusi) 0x40 else 0x00) or ((pid ushr 8) and 0x1F))
        pkt[1] = b1.toByte()
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = 0x10 // adaptation_field_control = 01 (payload only)
        val copyLen = minOf(payload.size, 184)
        System.arraycopy(payload, 0, pkt, 4, copyLen)
        return pkt
    }

    private fun encodePesWithPts(streamId: Int, pts90k: Long): ByteArray {
        val pes = ByteArray(19)
        pes[0] = 0x00
        pes[1] = 0x00
        pes[2] = 0x01
        pes[3] = streamId.toByte()
        pes[4] = 0x00
        pes[5] = 0x0D
        pes[6] = 0x80.toByte()
        pes[7] = 0x80.toByte() // PTS present
        pes[8] = 0x05
        pes[9] = (0x20 or (((pts90k ushr 30) and 0x07L).toInt() shl 1) or 0x01).toByte()
        pes[10] = ((pts90k ushr 22) and 0xFFL).toByte()
        pes[11] = ((((pts90k ushr 15) and 0x7FL).toInt() shl 1) or 0x01).toByte()
        pes[12] = ((pts90k ushr 7) and 0xFFL).toByte()
        pes[13] = (((pts90k and 0x7FL).toInt() shl 1) or 0x01).toByte()
        return pes
    }

    @Test
    fun mpegTsSanitizer_stripsFakeImageHeaderAndExtracts33BitPts() {
        val fakePngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x11, 0x22)
        // High 33-bit PTS > 2^32 to verify zero 32-bit truncation
        val targetVideoPts90k = 5_400_000_000L // 60,000 seconds in 90kHz
        val targetAudioPts90k = 5_400_004_500L // 60,000.05 seconds in 90kHz
        val p0 = buildValidTsPacket(0x100, pusi = true, encodePesWithPts(0xE0, targetVideoPts90k))
        val p1 = buildValidTsPacket(0x101, pusi = true, encodePesWithPts(0xC0, targetAudioPts90k))
        val p2 = buildValidTsPacket(0x100, pusi = false, ByteArray(32))

        val disguised = fakePngHeader + p0 + p1 + p2
        val startOffset = MpegTsSanitizer.findTsStartOffset(disguised)
        assertEquals(fakePngHeader.size, startOffset)

        val verdict = MpegTsSanitizer.inspectSegmentPayload(disguised, startOffset, isFmp4 = false, isAudioOnly = false)
        assertEquals(MpegTsSanitizer.PayloadVerdict.VALID, verdict)

        val pts = MpegTsSanitizer.extractFirstPtsUs(disguised, startOffset, disguised.size)
        assertEquals(60_000_000_000L, pts.firstVideoPtsUs)
        assertEquals(60_000_050_000L, pts.firstAudioPtsUs)
    }

    @Test
    fun mpegTsSanitizer_detectsWafHtmlAndValidatesFmp4Boxes() {
        val wafHtml = "  <!DOCTYPE html><html><body>403 Forbidden</body></html>".toByteArray()
        assertEquals(
            MpegTsSanitizer.PayloadVerdict.FAKE_TEXT_OR_WAF,
            MpegTsSanitizer.inspectSegmentPayload(wafHtml, 0, isFmp4 = false, isAudioOnly = false)
        )

        val fmp4Chunk = ByteArray(32)
        fmp4Chunk[3] = 32
        "moof".toByteArray().copyInto(fmp4Chunk, 4)
        assertEquals(0, MpegTsSanitizer.findTsStartOffset(fmp4Chunk))
        assertEquals(
            MpegTsSanitizer.PayloadVerdict.VALID,
            MpegTsSanitizer.inspectSegmentPayload(fmp4Chunk, 0, isFmp4 = true, isAudioOnly = false)
        )
    }

    @Test
    fun packCompaction_preservesExactBytesAndRejectsCorruptedTrailer() {
        val tmpDir = Files.createTempDirectory("fv_pack_test").toFile()
        try {
            val count = 10
            val expectedPayloads = Array(count) { idx ->
                ByteArray(120 + idx * 17) { b -> ((idx * 31 + b) and 0xFF).toByte() }
            }
            for (i in 0 until count) {
                File(tmpDir, String.format("seg_%05d.ts", i)).writeBytes(expectedPayloads[i])
            }
            val bucketState = AtomicIntegerArray(1)
            val ok = HlsMuxDownloader.compactBucketIntoPack(tmpDir, "seg", "ts", 0, count, bucketState)
            assertTrue(ok)
            assertEquals(2, bucketState.get(0))
            assertFalse(File(tmpDir, "seg_00000.ts").exists())

            val packFile = HlsMuxDownloader.packFileOf(tmpDir, "seg", 0)
            val meta = HlsMuxDownloader.readValidPackMeta(packFile, 0, count)
            assertNotNull(meta)
            assertEquals(expectedPayloads.sumOf { it.size.toLong() }, meta!!.totalPayloadBytes)

            RandomAccessFile(packFile, "rw").use { raf ->
                for (i in 0 until count) {
                    val entry = meta.entries[i]
                    val actual = ByteArray(entry.length)
                    raf.seek(entry.offset)
                    raf.readFully(actual)
                    assertArrayEquals(expectedPayloads[i], actual)
                }
                // Corrupt 1 byte in trailer -> must fail integrity check
                raf.seek(raf.length() - 1)
                val last = raf.read()
                raf.seek(raf.length() - 1)
                raf.write(last xor 0xFF)
            }
            assertNull(HlsMuxDownloader.readValidPackMeta(packFile, 0, count))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun mediaPlaylistParser_parsesMapAesKeyDiscontinuityAndSequence() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-KEY:METHOD=AES-128,URI="keys/k.key",IV=0x0000000000000000000000000000002A
            #EXTINF:4.500,
            seg_100.m4s
            #EXT-X-DISCONTINUITY
            #EXTINF:3.250,
            https://cdn.example.com/seg_101.m4s
        """.trimIndent()

        val (initUrl, segs) = HlsMuxDownloader.parseMediaPlaylist("https://video.example.com/hls/index.m3u8", m3u8)
        assertEquals("https://video.example.com/hls/init.mp4", initUrl)
        assertEquals(2, segs.size)

        val s0 = segs[0]
        assertEquals("https://video.example.com/hls/seg_100.m4s", s0.url)
        assertEquals(4_500_000L, s0.durationUs)
        assertEquals(false, s0.discontinuity)
        assertEquals("https://video.example.com/hls/keys/k.key", s0.keyUri)
        assertEquals(0x2A.toByte(), s0.keyIv!!.last())
        assertEquals(100L, s0.mediaSequence)

        val s1 = segs[1]
        assertEquals("https://cdn.example.com/seg_101.m4s", s1.url)
        assertEquals(3_250_000L, s1.durationUs)
        assertEquals(true, s1.discontinuity)
        assertEquals(101L, s1.mediaSequence)
    }

    @Test
    fun naturalSortAndVersionComparison_handleMultiDigitNumbersCorrectly() {
        assertTrue(LocalVideoScanner.compareNaturalNames("第2集", "第10集") < 0)
        assertTrue(LocalVideoScanner.compareNaturalNames("EP09.mp4", "EP10.mp4") < 0)
        assertTrue(AppUpdater.isNewerVersion("1.4.10", "1.4.3"))
        assertFalse(AppUpdater.isNewerVersion("v1.4.4", "1.4.4"))
    }

    @Test
    fun masterPlaylist_scoresVerticalStreamByShortSideAndPairsSeparateAudio() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud-low",NAME="English",DEFAULT=YES,URI="audio/64k/index.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud-hi",NAME="English",DEFAULT=YES,URI="audio/192k/index.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=720x1280,CODECS="avc1.64001f",AUDIO="aud-low"
            video/720p_vertical.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4200000,RESOLUTION=1920x1080,CODECS="avc1.640028",AUDIO="aud-hi"
            video/1080p_landscape.m3u8
        """.trimIndent()

        val (bestVideo, bestAudio) = HlsMuxDownloader.pickBestVariantAndAudioUrl(
            "https://cdn.example.com/vod/master.m3u8",
            master
        )
        // Before fix, 720x1280 was mis-scored as 1280P > 1080P! With shortSide fix, 1920x1080 (1080P) wins.
        assertEquals("https://cdn.example.com/vod/video/1080p_landscape.m3u8", bestVideo)
        assertEquals("https://cdn.example.com/vod/audio/192k/index.m3u8", bestAudio)

        assertEquals(
            "https://newcntv.qcloudcdn.com/asp/hls/2000/0303000a/3/default/abcd/2000.m3u8",
            HlsSniffer.sanitizeLegacyStreamUrl("https://dh5.cntv.qcloudcdn.com/asp/h5e/hls/2000/0303000a/3/default/abcd/2000.m3u8?wsSecret=123")
        )
    }

    @Test
    fun slidingWindowWorkerEngine_neverDeadlocksWhenSegZeroRateLimitsWithFullWindow() = runBlocking {
        withTimeout(4_000L) {
            val totalSegs = 120
            val windowSize = HlsMuxDownloader.STREAM_WINDOW_SEGMENTS // 48
            val doneSignal = CompletableDeferred<Unit>()
            val queue = HlsMuxDownloader.SegmentWorkQueue((0 until totalSegs).toList(), doneSignal, windowSize = windowSize)
            val coordinator = HlsMuxDownloader.RateLimitCoordinator(
                userConcurrencyProvider = { 24 },
                onCooldownHint = {},
                roundWaitMs = longArrayOf(15L, 25L, 35L)
            )
            val waiters = Array(totalSegs) { CompletableDeferred<Int>() }
            val seg0Attempts = AtomicInteger(0)
            val bufferedInMemory = AtomicInteger(0)
            val peakBuffered = AtomicInteger(0)

            val workerJob = async(Dispatchers.IO) {
                HlsMuxDownloader.runSegmentWorkers(
                    totalSegments = totalSegs,
                    workQueue = queue,
                    doneSignal = doneSignal,
                    coordinator = coordinator,
                    pauseGate = null,
                    autoRateLimitHeal = true,
                    fetchAndTransform = { idx ->
                        if (idx == 0) {
                            val attempt = seg0Attempts.incrementAndGet()
                            // Delay seg #0 so workers fill #1..#47 out-of-order first, then hit HTTP 429 twice!
                            delay(25L)
                            if (attempt <= 2) {
                                throw HlsMuxDownloader.HttpStatusException(429, 10L, "HTTP 429 on #0")
                            }
                        } else if (idx < windowSize) {
                            delay(1L)
                        }
                        idx * 10
                    },
                    onSegmentReady = { idx, payload ->
                        val cur = bufferedInMemory.incrementAndGet()
                        peakBuffered.updateAndGet { prev -> maxOf(prev, cur) }
                        waiters[idx].complete(payload)
                    },
                    onFatalError = { idx, err ->
                        waiters[idx].completeExceptionally(err)
                    }
                )
            }

            val consumed = ArrayList<Int>(totalSegs)
            val consumerJob = async(Dispatchers.IO) {
                for (idx in 0 until totalSegs) {
                    val v = waiters[idx].await()
                    assertEquals(idx * 10, v)
                    consumed.add(idx)
                    bufferedInMemory.decrementAndGet()
                    queue.advanceConsumer(idx + 1)
                }
            }

            workerJob.await()
            consumerJob.await()

            assertEquals(totalSegs, consumed.size)
            assertEquals(3, seg0Attempts.get())
            assertTrue("Buffered segments exceeded windowSize: ${peakBuffered.get()}", peakBuffered.get() <= windowSize)
        }
    }

    @Test
    fun taskPauseGate_suspendsWorkersInPlaceAndResumesWithoutDataLoss() = runBlocking {
        withTimeout(4_000L) {
            val totalSegs = 40
            val doneSignal = CompletableDeferred<Unit>()
            val queue = HlsMuxDownloader.SegmentWorkQueue((0 until totalSegs).toList(), doneSignal)
            val coordinator = HlsMuxDownloader.RateLimitCoordinator(
                userConcurrencyProvider = { 4 },
                onCooldownHint = {}
            )
            val gate = HlsMuxDownloader.TaskPauseGate()
            val completedCount = AtomicInteger(0)

            val workerJob = async(Dispatchers.IO) {
                HlsMuxDownloader.runSegmentWorkers(
                    totalSegments = totalSegs,
                    workQueue = queue,
                    doneSignal = doneSignal,
                    coordinator = coordinator,
                    pauseGate = gate,
                    autoRateLimitHeal = true,
                    fetchAndTransform = { idx ->
                        delay(8L)
                        if (idx == 8) {
                            gate.pause()
                        }
                        idx
                    },
                    onSegmentReady = { _, _ ->
                        completedCount.incrementAndGet()
                    }
                )
            }

            while (!gate.isPaused) {
                delay(5L)
            }
            // Wait for any already-in-flight segments (<= 4 workers) to settle
            delay(40L)
            val snapshotWhilePaused = completedCount.get()
            assertTrue(snapshotWhilePaused in 1 until totalSegs)
            delay(60L)
            assertEquals("Workers must stay suspended while paused", snapshotWhilePaused, completedCount.get())

            gate.resume()
            workerJob.await()
            assertEquals(totalSegs, completedCount.get())
        }
    }

    @Test
    fun atomicFilePersistenceAndSha256Validator_recoverTmpAndRejectEmptyDigest() {
        val tmpDir = Files.createTempDirectory("fv_atomic_test").toFile()
        try {
            val target = File(tmpDir, "download_tasks.json")
            DownloadRepository.writeTextAtomically(target, "[{\"id\":\"t1\"}]")
            assertEquals("[{\"id\":\"t1\"}]", DownloadRepository.readTextWithAtomicFallback(target))
            assertFalse(File(tmpDir, "download_tasks.json.tmp").exists())

            // Simulate power loss where primary file is 0B and .tmp holds complete snapshot
            target.writeBytes(ByteArray(0))
            File(tmpDir, "download_tasks.json.tmp").writeText("[{\"id\":\"t2\"}]")
            assertEquals("[{\"id\":\"t2\"}]", DownloadRepository.readTextWithAtomicFallback(target))
        } finally {
            tmpDir.deleteRecursively()
        }

        assertFalse(AppUpdater.isValidSha256Hex(""))
        assertFalse(AppUpdater.isValidSha256Hex("b04ccc686c"))
        assertTrue(AppUpdater.isValidSha256Hex("b04ccc686c2c674223bfb5baa4f142efb0fd0e362e6e7851d3090acaf900179a"))

        val adJsRegex = Regex(AdBlocker.jsAdRegexPattern.replace("\\/", "/"), RegexOption.IGNORE_CASE)
        assertTrue(adJsRegex.containsMatchIn("https://cdn.tsyndicate.com/sdk/v1/ad.js"))
        assertTrue(adJsRegex.containsMatchIn("https://track.jads.co/click?spot_id=99"))
        assertTrue(adJsRegex.containsMatchIn("https://example.com/api/cams?iframeId=42"))
        assertFalse(adJsRegex.containsMatchIn("https://surrit.com/vod/1080p/playlist.m3u8"))
    }

    @Test
    fun mediaRequestPolicy_respectsNoReferrerWireHeadersAndBuildsFallbacks() {
        // 1. Cross-origin iframe with <meta name="referrer" content="no-referrer">:
        //    Chromium sends Origin without Referer. Primary candidate MUST NOT inject Referer!
        val wireNoReferer = mapOf(
            "User-Agent" to "TestUA/1.0",
            "Origin" to "https://player-frame.example.cn",
            "Accept" to "*/*"
        )
        val candidatesFromWire = MediaRequestPolicy.buildHeaderCandidates(
            pageUrl = "https://portal.example.me/vodplay/100-1-1/",
            reqHeaders = wireNoReferer,
            mediaCookie = null
        )
        assertEquals(3, candidatesFromWire.size)
        assertNull("Primary candidate must honor no-referrer policy", candidatesFromWire[0]["Referer"])
        assertEquals("https://player-frame.example.cn", candidatesFromWire[0]["Origin"])
        // Fallback #1: pure bare UA (no Referer, no Origin)
        assertNull(candidatesFromWire[1]["Referer"])
        assertNull(candidatesFromWire[1]["Origin"])
        // Fallback #2: page Referer in case native WebView omitted Referer on a referer-whitelist CDN
        assertEquals("https://portal.example.me/vodplay/100-1-1/", candidatesFromWire[2]["Referer"])
        assertEquals("https://portal.example.me", candidatesFromWire[2]["Origin"])

        // 2. Wire request with explicit Referer (standard referer-protected stream)
        val wireWithReferer = mapOf(
            "User-Agent" to "TestUA/1.0",
            "Referer" to "https://player.example.com/embed/42"
        )
        val refCandidates = MediaRequestPolicy.buildHeaderCandidates(
            pageUrl = "https://portal.example.com/watch/42",
            reqHeaders = wireWithReferer,
            mediaCookie = "sid=abc"
        )
        assertEquals("https://player.example.com/embed/42", refCandidates[0]["Referer"])
        assertEquals("https://player.example.com", refCandidates[0]["Origin"])
        assertEquals("sid=abc", refCandidates[0]["Cookie"])
        assertNull("Second candidate must provide bare no-referer fallback", refCandidates[1]["Referer"])

        // 3. JS hook detection (reqHeaders == null): tries pageUrl Referer first, then bare no-referer fallback
        val jsCandidates = MediaRequestPolicy.buildHeaderCandidates(
            pageUrl = "https://portal.example.me/vodplay/100-1-1/",
            reqHeaders = null,
            mediaCookie = null
        )
        assertEquals(2, jsCandidates.size)
        assertEquals("https://portal.example.me/vodplay/100-1-1/", jsCandidates[0]["Referer"])
        assertNull(jsCandidates[1]["Referer"])
        assertNull(jsCandidates[1]["Origin"])
    }

    @Test
    fun mediaRequestPolicy_classifiesHlsProxyExtensionlessVideoAndSkipsIframeHtmlWrappers() {
        // Iframe HTML wrapper whose query string embeds an .m3u8 URL must NOT be probed as HLS itself
        assertEquals(
            MediaRequestPolicy.CandidateKind.NONE,
            MediaRequestPolicy.classifyRequest(
                "https://player.example.cn/?url=https%3A%2F%2Fcdn.example.com%2Fvod%2Findex.m3u8",
                mapOf("Sec-Fetch-Dest" to "iframe", "Accept" to "text/html")
            )
        )
        // XHR HLS proxy inside iframe (Sec-Fetch-Dest: empty) MUST be classified as HLS
        assertEquals(
            MediaRequestPolicy.CandidateKind.HLS,
            MediaRequestPolicy.classifyRequest(
                "https://player.example.cn/api.php?action=ad_filter_proxy&video_url=https%3A%2F%2Fcdn.example.com%2Findex.m3u8",
                mapOf("Sec-Fetch-Dest" to "empty", "Accept" to "*/*")
            )
        )
        // Extensionless <video> element stream via Sec-Fetch-Dest: video
        assertEquals(
            MediaRequestPolicy.CandidateKind.HINTED_MEDIA,
            MediaRequestPolicy.classifyRequest(
                "https://cdn.example.com/v2/play/stream998877?token=xyz",
                mapOf("Sec-Fetch-Dest" to "video", "Range" to "bytes=0-")
            )
        )
        // Individual TS/M4S segments and 300x250 banner ad MP4s must never trigger candidate probes
        assertEquals(
            MediaRequestPolicy.CandidateKind.NONE,
            MediaRequestPolicy.classifyRequest(
                "https://cdn.example.com/splitOut/index0.ts?auth_key=123",
                mapOf("Sec-Fetch-Dest" to "empty")
            )
        )
        assertTrue(AdBlocker.isAdUrl("https://cdn.storagexhd.com/files/video/9653-0-300x250.low.mp4"))
        assertEquals(
            MediaRequestPolicy.CandidateKind.NONE,
            MediaRequestPolicy.classifyRequest("https://cdn.example.com/ads/banner_300x250.low.mp4")
        )

        // Binary video container magic signature verification
        val mp4Ftyp = byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        val webmEbml = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0, 0, 0, 0)
        val flvHdr = byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 0x01)
        val htmlErr = "<!DOCTYPE html><html>403</html>".toByteArray()
        assertTrue(MediaRequestPolicy.hasVideoContainerSignature(mp4Ftyp, mp4Ftyp.size))
        assertTrue(MediaRequestPolicy.hasVideoContainerSignature(webmEbml, webmEbml.size))
        assertTrue(MediaRequestPolicy.hasVideoContainerSignature(flvHdr, flvHdr.size))
        assertFalse(MediaRequestPolicy.hasVideoContainerSignature(htmlErr, htmlErr.size))
    }

    @Test
    fun adtsAacSanitizer_splitsConcatenatedAdtsBlobAndPreservesBFramePts() {
        // Real 3-frame ADTS PES prefix captured from MPEG2TSExtractor (28B + 13B + 13B, 44.1kHz stereo AAC-LC)
        val hex = "fff15080039ffcdc004c61766336312e332e31303000422008c11838" +
            "fff1508001bffc211004608c1c" +
            "fff1508001bffc211004608c1c"
        val adtsBlob = ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }

        val split = AdtsAacSanitizer.splitAdtsFrames(adtsBlob, 0, adtsBlob.size, basePtsUs = 100_000L)
        assertNotNull(split)
        assertEquals(44100, split!!.config.sampleRate)
        assertEquals(2, split.config.channelCount)
        assertEquals(2, split.config.audioObjectType)
        assertArrayEquals(byteArrayOf(0x12, 0x10), split.config.csd0)

        assertEquals(3, split.frames.size)
        assertEquals(7, split.frames[0].offset)
        assertEquals(21, split.frames[0].length)
        assertEquals(100_000L, split.frames[0].ptsUs)

        assertEquals(28 + 7, split.frames[1].offset)
        assertEquals(6, split.frames[1].length)
        assertEquals(100_000L + (1024L * 1_000_000L) / 44100L, split.frames[1].ptsUs)

        assertEquals(28 + 13 + 7, split.frames[2].offset)
        assertEquals(6, split.frames[2].length)
        assertEquals(100_000L + (2048L * 1_000_000L) / 44100L, split.frames[2].ptsUs)

        // Raw non-ADTS AAC access unit must pass through as null
        val rawAac = byteArrayOf(0x21, 0x10, 0x04, 0x60, 0x8C.toByte(), 0x1C, 0x00, 0x00)
        assertNull(AdtsAacSanitizer.splitAdtsFrames(rawAac, 0, rawAac.size, 0L))

        // B-frame GOP in decode order: I0(0), P4(160ms), B1(40ms), B2(80ms), B3(120ms)
        val ptsSanitizer = AdtsAacSanitizer.VideoPtsSanitizer()
        ptsSanitizer.beginSegment()
        assertEquals(0L, ptsSanitizer.sanitize(0L))
        assertEquals(160_000L, ptsSanitizer.sanitize(160_000L))
        assertEquals(40_000L, ptsSanitizer.sanitize(40_000L))
        assertEquals(80_000L, ptsSanitizer.sanitize(80_000L))
        assertEquals(120_000L, ptsSanitizer.sanitize(120_000L))
        // Exact duplicate within same segment gets +1000us collision nudge
        assertEquals(121_000L, ptsSanitizer.sanitize(120_000L))
        assertEquals(160_000L, ptsSanitizer.maxEmittedPtsUs)

        // Next HLS segment must floor strictly above previous segment's maxEmittedPtsUs (160_000us)
        ptsSanitizer.beginSegment()
        assertEquals(161_000L, ptsSanitizer.sanitize(150_000L))
    }

    @Test
    fun playerStatusCluster_resolvesBatteryPercentChargingAndWarningColors() {
        val normal = PlayerStatusCluster.resolveBatteryVisualState(
            level = 76,
            scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING,
            plugged = 0
        )
        assertEquals(76, normal.percent)
        assertFalse(normal.isCharging)
        assertEquals(PlayerStatusCluster.COLOR_NORMAL_GREEN, normal.fillColorHex)

        val low = PlayerStatusCluster.resolveBatteryVisualState(
            level = 18,
            scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING,
            plugged = 0
        )
        assertEquals(18, low.percent)
        assertFalse(low.isCharging)
        assertEquals(PlayerStatusCluster.COLOR_LOW_AMBER, low.fillColorHex)

        val critical = PlayerStatusCluster.resolveBatteryVisualState(
            level = 8,
            scale = 100,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING,
            plugged = 0
        )
        assertEquals(8, critical.percent)
        assertEquals(PlayerStatusCluster.COLOR_CRITICAL_RED, critical.fillColorHex)

        // Charging at low percent must show green + charging bolt
        val chargingLow = PlayerStatusCluster.resolveBatteryVisualState(
            level = 9,
            scale = 100,
            status = BatteryManager.BATTERY_STATUS_CHARGING,
            plugged = BatteryManager.BATTERY_PLUGGED_USB
        )
        assertEquals(9, chargingLow.percent)
        assertTrue(chargingLow.isCharging)
        assertEquals(PlayerStatusCluster.COLOR_NORMAL_GREEN, chargingLow.fillColorHex)
    }

    @Test
    fun subtitleParser_parsesVttSrtAssRejectsSeekSpritesAndRanksChineseFirst() {
        // 1. MediaRequestPolicy must classify real dialogue .vtt/.srt as SUBTITLE, while skipping seek sprites & segments
        assertEquals(
            MediaRequestPolicy.CandidateKind.SUBTITLE,
            MediaRequestPolicy.classifyRequest("https://cdn.example.com/subs/movie_zh.vtt")
        )
        assertEquals(
            MediaRequestPolicy.CandidateKind.NONE,
            MediaRequestPolicy.classifyRequest("https://cdn.example.com/vod/thumbnails.vtt")
        )
        assertEquals(
            MediaRequestPolicy.CandidateKind.NONE,
            MediaRequestPolicy.classifyRequest("https://cdn.example.com/subs/seg_00012.vtt")
        )

        // 2. Seekbar thumbnail sprite WebVTT, Cloudflare 404 HTML pages, and empty 0-cue WEBVTT headers must all return emptyList()
        val cf404Html = "<!doctype html><html lang=\"en\"><head><title>Not Found</title></head><body>404</body></html>"
        assertTrue(SubtitleParser.parseSubtitleText(cf404Html).isEmpty())
        assertTrue(SubtitleParser.parseSubtitleText("WEBVTT\n\n").isEmpty())

        val spriteVtt = """
            WEBVTT

            00:00.000 --> 00:05.000
            https://cdn.example.com/sprite_0.jpg#xywh=0,0,160,90

            00:05.000 --> 00:10.000
            sprite_0.jpg#xywh=160,0,160,90
        """.trimIndent()
        assertTrue(SubtitleParser.parseSubtitleText(spriteVtt).isEmpty())

        // 3. WebVTT with STYLE/NOTE, MM:SS.mmm timestamps, inline tags, HTML entities, and HLS duplicate boundary cue
        val dialogueVtt = """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:90000,LOCAL:00:00:00.000

            NOTE comment block

            STYLE
            ::cue { color: yellow; }

            00:01.500 --> 00:04.200 align:center position:50%
            <c.yellow><b>你好 &amp; 欢迎</b></c>

            00:01.500 --> 00:04.500
            你好 & 欢迎

            00:04.000 --> 00:07.000
            第二句中文字幕
        """.trimIndent()
        assertEquals(1_000L, SubtitleParser.parseHlsTimestampMapOffsetMs(dialogueVtt))
        val cues = SubtitleParser.parseSubtitleText(dialogueVtt)
        assertEquals(2, cues.size)
        assertEquals(1_500L, cues[0].startMs)
        // Trimmed to cue[1].startMs (4000ms) so timeline is strictly non-overlapping for MP4 stts
        assertEquals(4_000L, cues[0].endMs)
        assertEquals("你好 & 欢迎", cues[0].text)
        assertEquals(4_000L, cues[1].startMs)
        assertEquals(7_000L, cues[1].endMs)
        assertEquals("第二句中文字幕", cues[1].text)

        // 4. ASS dialogue parsing with override tag stripping and \N line break
        val ass = """
            [Script Info]
            Title: Demo

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:10.05,0:00:12.80,Default,,0,0,0,,{\an8\fad(100,100)}第一行\N第二行
        """.trimIndent()
        val assCues = SubtitleParser.parseSubtitleText(ass)
        assertEquals(1, assCues.size)
        assertEquals(10_050L, assCues[0].startMs)
        assertEquals(12_800L, assCues[0].endMs)
        assertEquals("第一行\n第二行", assCues[0].text)

        // 5. HLS Master Playlist #EXT-X-MEDIA:TYPE=SUBTITLES parsing & Chinese priority sorting
        val masterM3u8 = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",LANGUAGE="en",DEFAULT=YES,URI="subs/en.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="Forced EN",LANGUAGE="en",FORCED=YES,URI="subs/en_forced.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="中文字幕",LANGUAGE="zh",DEFAULT=NO,URI="subs/zh.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080,SUBTITLES="subs"
            1080p/index.m3u8
        """.trimIndent()
        val parsedMaster = HlsSniffer.parseMasterPlaylist("https://vod.example.com/master.m3u8", masterM3u8)
        assertEquals(2, parsedMaster.subtitles.size)
        assertEquals("中文字幕", parsedMaster.subtitles[0].displayLabel())
        assertEquals("https://vod.example.com/subs/zh.m3u8", parsedMaster.subtitles[0].url)
        assertTrue(parsedMaster.subtitles[0].isHlsPlaylist)
        assertEquals("English", parsedMaster.subtitles[1].displayLabel())
    }

    private fun buildMinimalSyntheticMp4(moovBeforeMdat: Boolean, videoPayload: ByteArray): Pair<ByteArray, Long> {
        fun box(type: String, payload: ByteArray): ByteArray {
            val out = java.io.ByteArrayOutputStream(8 + payload.size)
            val dos = java.io.DataOutputStream(out)
            dos.writeInt(8 + payload.size)
            dos.write(type.toByteArray(Charsets.ISO_8859_1))
            dos.write(payload)
            return out.toByteArray()
        }

        val ftyp = box("ftyp", "isom\u0000\u0000\u0002\u0000isommp42".toByteArray(Charsets.ISO_8859_1))

        val mvhdBody = java.io.ByteArrayOutputStream().also { baos ->
            val dos = java.io.DataOutputStream(baos)
            dos.writeInt(0) // v0 + flags
            dos.writeInt(0) // creation
            dos.writeInt(0) // mod
            dos.writeInt(1000) // timescale = 1000
            dos.writeInt(60_000) // duration = 60s
            dos.writeInt(0x00010000) // rate 1.0
            dos.writeShort(0x0100) // volume 1.0
            dos.write(ByteArray(10)) // reserved
            // identity matrix (36 bytes)
            intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach { dos.writeInt(it) }
            dos.write(ByteArray(24)) // pre_defined
            dos.writeInt(3) // next_track_ID = 3 (tracks 1 & 2 exist)
        }.toByteArray()

        val tkhdBody = java.io.ByteArrayOutputStream().also { baos ->
            val dos = java.io.DataOutputStream(baos)
            dos.writeInt(0x00000003) // v0 + enabled/in_movie
            dos.writeInt(0)
            dos.writeInt(0)
            dos.writeInt(1) // track_ID = 1
            dos.writeInt(0)
            dos.writeInt(60_000)
            dos.writeInt(0)
            dos.writeInt(0)
            dos.writeShort(0)
            dos.writeShort(0)
            dos.writeShort(0)
            dos.writeShort(0)
            intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach { dos.writeInt(it) }
            dos.writeInt(1920 shl 16)
            dos.writeInt(1080 shl 16)
        }.toByteArray()

        val moov = box("moov", box("mvhd", mvhdBody) + box("trak", box("tkhd", tkhdBody)))
        val mdat = box("mdat", videoPayload)

        return if (moovBeforeMdat) {
            val bytes = ftyp + moov + mdat
            val videoDataOffset = (ftyp.size + moov.size + 8).toLong()
            bytes to videoDataOffset
        } else {
            val bytes = ftyp + mdat + moov
            val videoDataOffset = (ftyp.size + 8).toLong()
            bytes to videoDataOffset
        }
    }

    @Test
    fun mp4Tx3gMuxer_embedsMultiLanguageSoftSubtitlesIntoTailMoovAndFastStartMp4Losslessly() {
        val dummyVideoBytes = ByteArray(512) { idx -> ((idx * 13 + 7) and 0xFF).toByte() }
        val enTrack = ResolvedSubtitleTrack(
            spec = SubtitleTrackSpec(url = "https://example.com/en.vtt", label = "English", language = "en", isDefault = true),
            cues = listOf(SubtitleCue(1_000L, 3_500L, "Hello world"))
        )
        val zhTrack = ResolvedSubtitleTrack(
            spec = SubtitleTrackSpec(url = "https://example.com/zh.vtt", label = "中文字幕", language = "zh", isDefault = false),
            cues = listOf(
                SubtitleCue(1_000L, 3_500L, "你好世界"),
                SubtitleCue(5_000L, 8_000L, "第二行对白")
            )
        )

        val tmpDir = Files.createTempDirectory("fv_tx3g_test").toFile()
        try {
            for (fastStart in listOf(false, true)) {
                val (mp4Bytes, origVideoPayloadOffset) = buildMinimalSyntheticMp4(
                    moovBeforeMdat = fastStart,
                    videoPayload = dummyVideoBytes
                )
                val f = File(tmpDir, if (fastStart) "faststart.mp4" else "mediamuxer.mp4")
                f.writeBytes(mp4Bytes)

                val ok = Mp4Tx3gMuxer.injectSubtitles(f, listOf(enTrack, zhTrack))
                assertTrue("injectSubtitles failed for fastStart=$fastStart", ok)

                // 1. Original video mdat payload MUST sit at the EXACT same byte offset untouched!
                RandomAccessFile(f, "r").use { raf ->
                    val verifyVideo = ByteArray(dummyVideoBytes.size)
                    raf.seek(origVideoPayloadOffset)
                    raf.readFully(verifyVideo)
                    assertArrayEquals(dummyVideoBytes, verifyVideo)

                    if (fastStart) {
                        // Old head moov header must be converted to `free`
                        val headType = ByteArray(4)
                        raf.seek(24L + 4L) // ftyp is 24 bytes
                        raf.readFully(headType)
                        assertEquals("free", String(headType, Charsets.ISO_8859_1))
                    }
                }

                // 2. Inspect injected subtitle tracks
                val subTracks = Mp4Tx3gMuxer.inspectMp4SubtitleTracks(f)
                assertEquals(2, subTracks.size)

                val enSummary = subTracks.first { it.languageIso639_2 == "eng" }
                val zhSummary = subTracks.first { it.languageIso639_2 == "zho" }

                assertEquals("sbtl", zhSummary.handlerType)
                assertEquals("tx3g", zhSummary.sampleEntryType)
                assertEquals("中文字幕", zhSummary.trackName)
                assertTrue("Chinese track must be auto-flagged as default enabled", zhSummary.isEnabledDefault)
                assertFalse("Secondary English track must not remain simultaneously default-enabled", enSummary.isEnabledDefault)
                // zhTrack has: [0..1000 gap] + [1000..3500 cue1] + [3500..5000 gap] + [5000..8000 cue2] + [1ms clear] = 5 samples
                assertEquals(5, zhSummary.sampleCount)

                // 3. Verify raw tx3g sample payload bytes at co64 chunk offset
                RandomAccessFile(f, "r").use { raf ->
                    raf.seek(zhSummary.firstChunkOffset)
                    // Sample 0: 2-byte zero length empty gap
                    assertEquals(0, raf.readUnsignedShort())
                    // Sample 1: UTF-8 length + "你好世界"
                    val cue1Len = raf.readUnsignedShort()
                    val cue1Bytes = ByteArray(cue1Len)
                    raf.readFully(cue1Bytes)
                    assertEquals("你好世界", String(cue1Bytes, Charsets.UTF_8))
                    // Sample 2: 2-byte zero length empty gap between 3.5s and 5.0s
                    assertEquals(0, raf.readUnsignedShort())
                    // Sample 3: UTF-8 length + "第二行对白"
                    val cue2Len = raf.readUnsignedShort()
                    val cue2Bytes = ByteArray(cue2Len)
                    raf.readFully(cue2Bytes)
                    assertEquals("第二行对白", String(cue2Bytes, Charsets.UTF_8))
                }
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun sniffedMediaGroup_snapshotCopyIsolatesUiIterationFromConcurrentSnifferMutations() = runBlocking {
        val liveSnapshots = java.util.concurrent.atomic.AtomicReference<List<com.jinbit.fastvideo.model.SniffedMediaGroup>>(emptyList())
        val sniffer = HlsSniffer { groups, _ ->
            liveSnapshots.set(groups)
        }
        try {
            val masterM3u8 = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080
                1080p/video.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720
                720p/video.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=640x360
                360p/video.m3u8
            """.trimIndent()
            val childM3u8 = """
                #EXTM3U
                #EXTINF:10.0,
                seg0.ts
                #EXTINF:10.0,
                seg1.ts
                #EXT-X-ENDLIST
            """.trimIndent()
            val inlineVtt = "WEBVTT\n\n00:01.000 --> 00:03.000\n测试字幕\n"

            val writer = async(Dispatchers.Default) {
                repeat(150) { round ->
                    sniffer.onInlineHlsManifest(
                        manifestUrl = "https://cdn.example.com/v/playlist.m3u8",
                        manifestText = masterM3u8,
                        pageUrl = "https://site.example.com/watch/1",
                        pageTitle = "Movie $round"
                    )
                    sniffer.onInlineHlsManifest(
                        manifestUrl = "https://cdn.example.com/v/1080p/video.m3u8",
                        manifestText = childM3u8,
                        pageUrl = "https://site.example.com/watch/1",
                        pageTitle = "Movie $round"
                    )
                    sniffer.onDomSubtitleDetected(
                        subUrl = "inline://sub/$round",
                        label = "中文字幕",
                        language = "zh",
                        isDefault = true,
                        inlineText = inlineVtt,
                        pageUrl = "https://site.example.com/watch/1"
                    )
                }
            }

            val reader = async(Dispatchers.Default) {
                var totalIterated = 0
                repeat(600) {
                    for (source in listOf(sniffer.getGroups(), liveSnapshots.get())) {
                        for (g in source) {
                            g.variants.forEachIndexed { _, v ->
                                if (v.label.isNotEmpty()) totalIterated++
                            }
                            g.subtitles.forEachIndexed { _, s ->
                                if (s.url.isNotEmpty()) totalIterated++
                            }
                        }
                    }
                    kotlinx.coroutines.yield()
                }
                totalIterated
            }

            writer.await()
            val count = reader.await()
            assertTrue(count >= 0)
        } finally {
            sniffer.close()
        }
    }

    @Test
    fun desktopSitePolicy_normalizesDomainsRecoversH5TipRedirectsAndBuildsDesktopEnv() {
        // 1. Registrable domain normalization (including 2-part .gov.cn / .com.cn suffixes)
        assertEquals("gdcic.net", DesktopSitePolicy.domainKeyOf("https://gdagrykh.gdcic.net/zjtKsgl/public/index"))
        assertEquals("ejkedu.com", DesktopSitePolicy.domainKeyOf("https://agzx.ejkedu.com/agryjxjy/h5-tip"))
        assertEquals("gd.gov.cn", DesktopSitePolicy.domainKeyOf("https://zjt.gd.gov.cn/portal/login"))
        assertEquals("example.com.cn", DesktopSitePolicy.domainKeyOf("https://m.example.com.cn/h5/index"))

        // 2. Domain memory & cross-domain jump inheritance
        val saved = setOf("gdcic.net")
        assertTrue(DesktopSitePolicy.shouldUseDesktopMode("https://gdagrykh.gdcic.net/zjtKsgl/public/index", saved, false))
        assertTrue(
            "Cross-domain OAuth jump from an active Desktop Mode tab must inherit Desktop Mode",
            DesktopSitePolicy.shouldUseDesktopMode("https://agzx.ejkedu.com/agryjxjy/", saved, inheritFromActiveDesktopTab = true)
        )
        assertFalse(DesktopSitePolicy.shouldUseDesktopMode("https://other-video.example.org/watch/1", saved, false))

        // 3. Smart escape from /h5-tip, DOM block notices, SPA #/mobileTip, and 302 mobile redirects
        assertEquals(
            "https://agzx.ejkedu.com/agryjxjy/",
            DesktopSitePolicy.resolveDesktopReloadUrl(
                currentUrl = "https://agzx.ejkedu.com/agryjxjy/h5-tip",
                lastRequestedEntryUrl = null,
                domNoticeText = "请到电脑端打开网页学习\nhttps://agzx.ejkedu.com/agryjxjy/"
            )
        )
        assertEquals(
            "https://agzx.ejkedu.com/agryjxjy/",
            DesktopSitePolicy.resolveDesktopReloadUrl("https://agzx.ejkedu.com/agryjxjy/h5-tip")
        )
        assertEquals(
            "https://exam.example.cn/app/#/",
            DesktopSitePolicy.resolveDesktopReloadUrl("https://exam.example.cn/app/#/mobileTip")
        )
        assertEquals(
            "https://www.portal.com/course/42",
            DesktopSitePolicy.resolveDesktopReloadUrl(
                currentUrl = "https://m.portal.com/wap/index",
                lastRequestedEntryUrl = "https://www.portal.com/course/42"
            )
        )
        assertEquals(
            "https://gdagrykh.gdcic.net/zjtKsgl/public/index",
            DesktopSitePolicy.resolveDesktopReloadUrl("https://gdagrykh.gdcic.net/zjtKsgl/public/index")
        )

        // 4. Desktop environment JS includes 1280px viewport, Win32 platform, and mobile:false UA-CH
        val js = DesktopSitePolicy.buildDesktopEnvironmentJs(1280)
        assertTrue(js.contains("width=1280, user-scalable=yes"))
        assertTrue(js.contains("'Win32'"))
        assertTrue(js.contains("mobile: false"))
    }

    @Test
    fun verticalDesktopFilter_extensionlessClearVod_andCencDetectionWorkCleanly() {
        // 1. DOM <video> rect classification across 1280px PC mode and 390px mobile mode
        assertTrue(
            "9:16 vertical short-drama player in 1280px PC mode must pass",
            MediaRequestPolicy.isMainCandidateVideoRect(420, 746, 1280)
        )
        assertTrue(
            "Centered 16:9 main player in 1280px PC mode must pass",
            MediaRequestPolicy.isMainCandidateVideoRect(640, 360, 1280)
        )
        assertFalse(
            "300x250 banner ad video in 1280px PC mode must be rejected",
            MediaRequestPolicy.isMainCandidateVideoRect(300, 250, 1280)
        )
        assertFalse(
            "2-column grid thumbnail on 390px mobile screen must be rejected",
            MediaRequestPolicy.isMainCandidateVideoRect(185, 260, 390)
        )
        assertTrue(
            "Main 9:16 or 16:9 player on 390px mobile screen must pass",
            MediaRequestPolicy.isMainCandidateVideoRect(390, 220, 390)
        )

        // 2. Extensionless clear VOD URLs vs encrypted DASH / CENC URLs
        val clearExtensionlessVod =
            "https://v26-vod.examplecdn.com/2dda7e/6b34be4b/video/tos/cn/tos-cn-v-1/clipA/?a=8662&er=0&bt=1021&mime_type=video_mp4&qs=0"
        assertFalse(MediaRequestPolicy.isLikelyEncryptedMediaRequest(clearExtensionlessVod))
        assertEquals(
            MediaRequestPolicy.CandidateKind.HINTED_MEDIA,
            MediaRequestPolicy.classifyRequest(
                clearExtensionlessVod,
                mapOf("Sec-Fetch-Dest" to "empty", "Accept" to "*/*")
            )
        )

        val encryptedDashVideo =
            "https://v11-vod.examplecdn.com/837472/6b34c051/video/tos/cn/tos-cn-v-1/clipA/media-video-avc1/?a=8662&er=1&mime_type=video_mp4"
        assertTrue(MediaRequestPolicy.isLikelyEncryptedMediaRequest(encryptedDashVideo))
        assertEquals(
            MediaRequestPolicy.CandidateKind.NONE,
            MediaRequestPolicy.classifyRequest(encryptedDashVideo, mapOf("Accept" to "*/*"))
        )

        // 3. Structured ISO-BMFF box inspection: clear avc1 vs CENC encv / senc
        fun box(type: String, payload: ByteArray): ByteArray {
            val total = 8 + payload.size
            val out = ByteArray(total)
            out[0] = ((total ushr 24) and 0xFF).toByte()
            out[1] = ((total ushr 16) and 0xFF).toByte()
            out[2] = ((total ushr 8) and 0xFF).toByte()
            out[3] = (total and 0xFF).toByte()
            type.toByteArray(Charsets.ISO_8859_1).copyInto(out, 4)
            payload.copyInto(out, 8)
            return out
        }

        fun stsdWithSampleEntry(sampleType: String): ByteArray {
            val headerAndCount = ByteArray(8).apply { this[7] = 1 } // version/flags(4) + entry_count=1(4)
            val entry = box(sampleType, ByteArray(78))
            return box("stsd", headerAndCount + entry)
        }

        val ftyp = box("ftyp", "isom\u0000\u0000\u0002\u0000".toByteArray(Charsets.ISO_8859_1))
        val clearMoov = box("moov", box("trak", box("mdia", box("minf", box("stbl", stsdWithSampleEntry("avc1"))))))
        // Put literal "encv" and "pssh" bytes inside mdat payload to verify zero false-positive substring hits!
        val mdatWithCoincidentalAscii = box("mdat", "random_bytes_encv_pssh_tenc".toByteArray(Charsets.ISO_8859_1))
        val clearMp4 = ftyp + clearMoov + mdatWithCoincidentalAscii
        assertTrue(MediaRequestPolicy.hasVideoContainerSignature(clearMp4, clearMp4.size))
        assertFalse(
            "Clear MP4 must not trigger encrypted detection even when mdat contains coincidental ASCII",
            MediaRequestPolicy.hasEncryptedMp4Signature(clearMp4, clearMp4.size)
        )

        val encryptedMoov = box("moov", box("trak", box("mdia", box("minf", box("stbl", stsdWithSampleEntry("encv"))))))
        val cencMp4 = ftyp + encryptedMoov
        assertTrue(MediaRequestPolicy.hasEncryptedMp4Signature(cencMp4, cencMp4.size))

        val encryptedMoof = ftyp + box("moof", box("traf", box("senc", ByteArray(16))))
        assertTrue(MediaRequestPolicy.hasEncryptedMp4Signature(encryptedMoof, encryptedMoof.size))

        // 4. HlsSniffer encrypted stream state tracking and navigation reset
        val encryptedCallbacks = AtomicInteger(0)
        val sniffer = HlsSniffer(
            onEncryptedStreamDetected = { encryptedCallbacks.incrementAndGet() },
            onGroupsUpdated = { _, _ -> }
        )
        try {
            sniffer.onPageReset("https://drama.example.com/player/100/ep16")
            assertFalse(sniffer.isEncryptedStreamDetected())
            sniffer.inspectCandidateUrl(
                candidateUrl = encryptedDashVideo,
                pageUrl = "https://drama.example.com/player/100/ep16",
                pageTitle = "第16集",
                requestHeaders = null
            )
            assertTrue(sniffer.isEncryptedStreamDetected())
            assertEquals(1, encryptedCallbacks.get())
            assertTrue(sniffer.getGroups().isEmpty())

            sniffer.onPageReset("https://normal.example.com/watch/1")
            assertFalse(sniffer.isEncryptedStreamDetected())
        } finally {
            sniffer.close()
        }
    }

    @Test
    fun inProcessTsMuxSession_enforcesAllFourStreamingMuxGuardrails() {
        fun fmt(mime: String, w: Int = -1, h: Int = -1, sr: Int = -1, ch: Int = -1): Format {
            val b = Format.Builder().setSampleMimeType(mime)
            if (w > 0) b.setWidth(w)
            if (h > 0) b.setHeight(h)
            if (sr > 0) b.setSampleRate(sr)
            if (ch > 0) b.setChannelCount(ch)
            return b.build()
        }

        data class Emitted(val isVideo: Boolean, val ptsUs: Long, val size: Int)

        class FakeSink(private val acceptAudioMime: (String?) -> Boolean = { true }) :
            InProcessTsMuxSession.Mp4SampleSink {
            var configuredV: Format? = null
            var configuredA: Format? = null
            val samples = ArrayList<Emitted>()
            override fun configureAndStart(videoFormat: Format, audioFormat: Format?): Boolean {
                if (audioFormat != null && !acceptAudioMime(audioFormat.sampleMimeType)) {
                    return false
                }
                configuredV = videoFormat
                configuredA = audioFormat
                return true
            }
            override fun writeVideoSample(data: ByteArray, offset: Int, size: Int, ptsUs: Long, isKeyFrame: Boolean) {
                samples.add(Emitted(true, ptsUs, size))
            }
            override fun writeAudioSample(data: ByteArray, offset: Int, size: Int, ptsUs: Long, isKeyFrame: Boolean) {
                samples.add(Emitted(false, ptsUs, size))
            }
            override fun stopAndRelease() {}
            override fun abortAndDelete() {}
            override fun safeClose() {}
        }

        fun dummyAvcFrame(totalSize: Int): ByteArray = ByteArray(totalSize).also {
            it[3] = 0x01
            it[4] = 0x65
            it[totalSize - 1] = 0x80.toByte()
        }

        // Guardrail #3: Audio frames arriving BEFORE video SPS/PPS format must be buffered & preserved
        // with exact A/V offset (0 opening audio/video drops!)
        run {
            val sink = FakeSink()
            val session = InProcessTsMuxSession(sink)
            val run0 = session.createRunCoordinator(baseTimelineUs = 0L)
            run0.declarePmtTrack(isVideo = true)
            run0.declarePmtTrack(isVideo = false)
            run0.beginRangeCall()

            val aacFmt = fmt("audio/mp4a-latm", sr = 48_000, ch = 2)
            val h264Fmt = fmt("video/avc", w = 1920, h = 1080)
            run0.onTrackFormat(isVideo = false, aacFmt)
            // Two early audio frames arrive at 10.000s and 10.021s BEFORE video SPS/PPS arrives at 10.020s
            run0.onDecodedSample(false, ByteArray(128), 0, 128, 10_000_000L, true)
            run0.onDecodedSample(false, ByteArray(128), 0, 128, 10_021_333L, true)
            assertFalse("Muxer must wait for video format before starting", session.muxerStarted)

            run0.onTrackFormat(isVideo = true, h264Fmt)
            run0.onDecodedSample(true, dummyAvcFrame(4096), 0, 4096, 10_020_000L, true)
            assertEquals(InProcessTsMuxSession.Outcome.OK, run0.finishRangeCall(4_000_000L, true, 0L))
            assertTrue(session.muxerStarted)
            assertEquals(3, sink.samples.size)
            // Audio #0 was earliest (10.000s -> 0us), Audio #1 -> 21,333us, Video #0 (10.020s) -> 20,000us!
            assertEquals(Emitted(false, 0L, 128), sink.samples[0])
            assertEquals(Emitted(false, 21_333L, 128), sink.samples[1])
            assertEquals(Emitted(true, 20_000L, 4096), sink.samples[2])
        }

        // Guardrail #1: Short heterogeneous pre-roll ad (12s 720p/44.1kHz) before 2h main movie (1080p/48kHz)
        run {
            val specs = buildList {
                // 3 x 4s pre-roll ad segments, then #EXT-X-DISCONTINUITY + 30 x 4s main feature segments
                for (i in 0 until 33) {
                    add(
                        HlsMuxDownloader.HlsSegmentSpec(
                            index = i,
                            url = "https://cdn.example.com/$i.ts",
                            durationUs = 4_000_000L,
                            discontinuity = (i == 3),
                            keyUri = null,
                            keyIv = null,
                            mediaSequence = i.toLong()
                        )
                    )
                }
            }
            assertEquals(3, InProcessTsMuxSession.findCleanFormatProbeIndex(specs))

            val sink = FakeSink()
            val session = InProcessTsMuxSession(sink)
            val mainV = fmt("video/avc", w = 1920, h = 1080)
            val mainA = fmt("audio/mp4a-latm", sr = 48_000, ch = 2)
            session.lockPrimaryFormatsDirect(mainV, mainA)

            // Feed 720p/44.1kHz heterogeneous pre-roll ad -> cleanly skipped without poisoning MP4 header!
            val adRun = session.createRunCoordinator(baseTimelineUs = 0L)
            adRun.declarePmtTrack(true)
            adRun.declarePmtTrack(false)
            adRun.beginRangeCall()
            adRun.onTrackFormat(true, fmt("video/avc", w = 1280, h = 720))
            adRun.onTrackFormat(false, fmt("audio/mp4a-latm", sr = 44_100, ch = 1))
            adRun.onDecodedSample(true, ByteArray(1000), 0, 1000, 0L, true)
            adRun.onDecodedSample(false, ByteArray(100), 0, 100, 0L, true)
            assertEquals(InProcessTsMuxSession.Outcome.OK, adRun.finishRangeCall(12_000_000L, true, 0L))
            assertEquals("Heterogeneous pre-roll ad must not emit corrupt frames", 0, sink.samples.size)
            assertEquals("Timeline must remain at 00:00 for main movie", 0L, session.prevSegEndUs)

            // Now feed main 1080p/48kHz feature after discontinuity -> starts cleanly at 00:00 with 1080p header!
            val mainRun = session.createRunCoordinator(baseTimelineUs = session.prevSegEndUs)
            mainRun.declarePmtTrack(true)
            mainRun.declarePmtTrack(false)
            mainRun.beginRangeCall()
            mainRun.onTrackFormat(true, mainV)
            mainRun.onTrackFormat(false, mainA)
            mainRun.onDecodedSample(true, dummyAvcFrame(8000), 0, 8000, 500_000L, true)
            mainRun.onDecodedSample(false, ByteArray(200), 0, 200, 500_000L, true)
            assertEquals(InProcessTsMuxSession.Outcome.OK, mainRun.finishRangeCall(4_000_000L, false, 0L))
            assertEquals(1920, sink.configuredV?.width)
            assertEquals(48_000, sink.configuredA?.sampleRate)
            assertEquals(2, sink.samples.size)
            assertEquals(0L, sink.samples[0].ptsUs)
        }

        // Guardrail #2: 33-bit PTS wrap-around (~95,443.717s -> 0s) stays one fast contiguous PackSubRun,
        // whereas an unmarked mid-pack PTS reset (600s -> 0s) splits cleanly into 2 contiguous sub-runs!
        run {
            val wrapUs = InProcessTsMuxSession.PTS_WRAP_US
            val segCount = 6
            val specs = (0 until segCount).map { idx ->
                HlsMuxDownloader.HlsSegmentSpec(idx, "u/$idx.ts", 4_000_000L, false, null, null, idx.toLong())
            }
            val entries = (0 until segCount).map { idx ->
                HlsMuxDownloader.PackEntry(idx, 100L + idx * 1000L, 1000)
            }
            // Natural 33-bit rollover between segment #1 and #2
            val rolloverPtsByIdx = mapOf(
                0 to (wrapUs - 6_000_000L),
                1 to (wrapUs - 2_000_000L),
                2 to 2_000_000L,
                3 to 6_000_000L,
                4 to 10_000_000L,
                5 to 14_000_000L
            )
            val rolloverRuns = InProcessTsMuxSession.planPackSubRuns(entries, specs) { e ->
                MpegTsSanitizer.SegmentFirstPts(rolloverPtsByIdx[e.segIdx], rolloverPtsByIdx[e.segIdx])
            }
            assertEquals("Natural 33-bit PTS rollover must stay a single contiguous pack run", 1, rolloverRuns.size)
            assertEquals(6000L, rolloverRuns[0].byteLength)

            // Unmarked ad/encoder reset from 600s back to 0s at segment #3 (even without #EXT-X-DISCONTINUITY)
            val unmarkedJumpPtsByIdx = mapOf(
                0 to 588_000_000L,
                1 to 592_000_000L,
                2 to 596_000_000L,
                3 to 0L,
                4 to 4_000_000L,
                5 to 8_000_000L
            )
            val splitRuns = InProcessTsMuxSession.planPackSubRuns(entries, specs) { e ->
                MpegTsSanitizer.SegmentFirstPts(unmarkedJumpPtsByIdx[e.segIdx], unmarkedJumpPtsByIdx[e.segIdx])
            }
            assertEquals("Unmarked PTS reset must split strictly at segment #3 into 2 contiguous runs", 2, splitRuns.size)
            assertEquals(0, splitRuns[0].firstSegIdx)
            assertEquals(2, splitRuns[0].lastSegIdx)
            assertEquals(3000L, splitRuns[0].byteLength)
            assertEquals(3, splitRuns[1].firstSegIdx)
            assertEquals(5, splitRuns[1].lastSegIdx)
            assertEquals(3000L, splitRuns[1].byteLength)
            assertTrue(splitRuns[1].forceDiscontinuity)
        }

        // Guardrail #4: Unsupported audio codec (e.g. MP3/AC-3 in TS) must return INIT_MUXER_FAILED
        // for lossless .ts fallback rather than silently dropping audio into a mute MP4!
        run {
            val mp4OnlyAacSink = FakeSink(acceptAudioMime = { it == "audio/mp4a-latm" })
            val session = InProcessTsMuxSession(mp4OnlyAacSink)
            val run0 = session.createRunCoordinator(baseTimelineUs = 0L)
            run0.declarePmtTrack(true)
            run0.declarePmtTrack(false)
            run0.beginRangeCall()
            run0.onTrackFormat(true, fmt("video/avc", w = 1920, h = 1080))
            run0.onTrackFormat(false, fmt("audio/mpeg", sr = 44_100, ch = 2))
            run0.onDecodedSample(true, ByteArray(2048), 0, 2048, 0L, true)
            run0.onDecodedSample(false, ByteArray(256), 0, 256, 0L, true)
            assertEquals(
                InProcessTsMuxSession.Outcome.INIT_MUXER_FAILED,
                run0.finishRangeCall(4_000_000L, isFirstOverall = true, segStartFloorUs = 0L)
            )
            assertFalse(session.muxerStarted)
        }
    }

    @Test
    fun downloadQueueScheduler_enforcesDefault5CapClamps1To10AndDrainsFifo() {
        assertEquals(1, DownloadQueueScheduler.clampConcurrency(0))
        assertEquals(1, DownloadQueueScheduler.clampConcurrency(-5))
        assertEquals(5, DownloadQueueScheduler.DEFAULT_CONCURRENT_DOWNLOADS)
        assertEquals(10, DownloadQueueScheduler.clampConcurrency(10))
        assertEquals(10, DownloadQueueScheduler.clampConcurrency(42))

        val scheduler = DownloadQueueScheduler()
        assertEquals(5, scheduler.getMaxConcurrent())

        for (i in 1..5) {
            val diff = scheduler.enqueue("T$i")
            assertEquals(listOf("T$i"), diff.toStartOrResume)
            assertTrue(diff.queuedSnapshot.isEmpty())
        }
        for (i in 6..8) {
            val diff = scheduler.enqueue("T$i")
            assertTrue(diff.toStartOrResume.isEmpty())
        }
        assertEquals(5, scheduler.activeDownloadCount())
        assertEquals(listOf("T6", "T7", "T8"), scheduler.snapshot().queuedSnapshot)
        assertEquals(1, scheduler.queuePositionOf("T6"))
        assertEquals(2, scheduler.queuePositionOf("T7"))
        assertEquals(3, scheduler.queuePositionOf("T8"))

        // Completing T2 promotes T6 in strict FIFO order
        val afterT2 = scheduler.onTaskStopped("T2")
        assertEquals(listOf("T6"), afterT2.toStartOrResume)
        assertEquals(listOf("T7", "T8"), afterT2.queuedSnapshot)
        assertEquals(5, afterT2.activeDownloadCount)
        assertEquals(1, scheduler.queuePositionOf("T7"))
    }

    @Test
    fun downloadQueueScheduler_releasesNetworkSlotImmediatelyOnMuxingAndHandlesJumpAndResize() {
        val scheduler = DownloadQueueScheduler(initialMaxConcurrent = 5)
        (1..8).forEach { scheduler.enqueue("T$it") }
        assertEquals(listOf("T6", "T7", "T8"), scheduler.snapshot().queuedSnapshot)

        // 1. T1 finishes network segments and enters offline disk MUXING -> immediately promotes T6!
        val muxDiff = scheduler.onTaskEnteredMuxing("T1")
        assertNotNull(muxDiff)
        assertEquals(listOf("T6"), muxDiff!!.toStartOrResume)
        assertEquals(5, muxDiff.activeDownloadCount)
        assertEquals(1, muxDiff.activeMuxingCount)
        assertEquals(listOf("T7", "T8"), muxDiff.queuedSnapshot)
        // Subsequent mux progress ticks on T1 must be fast idempotent null
        assertNull(scheduler.onTaskEnteredMuxing("T1"))

        // When T1 later finishes muxing, activeMuxingCount drops to 0 without exceeding maxConcurrent=5
        val muxDoneDiff = scheduler.onTaskStopped("T1")
        assertTrue(muxDoneDiff.toStartOrResume.isEmpty())
        assertEquals(5, muxDoneDiff.activeDownloadCount)
        assertEquals(0, muxDoneDiff.activeMuxingCount)

        // Active downloads in start order are now [T2, T3, T4, T5, T6]; queue is [T7, T8].
        // 2. Prioritize T8 ("优先下载（插队）") -> starts T8 immediately and demotes newest active T6 to #1!
        val jumpDiff = scheduler.prioritize("T8")
        assertEquals(listOf("T8"), jumpDiff.toStartOrResume)
        assertEquals(listOf("T6"), jumpDiff.toDemoteToQueued)
        assertEquals(listOf("T6", "T7"), jumpDiff.queuedSnapshot)
        assertEquals(5, jumpDiff.activeDownloadCount)

        // Active downloads in start order are now [T2, T3, T4, T5, T8]; queue is [T6, T7].
        // 3. Dynamically shrink concurrency limit from 5 -> 2 -> immediately demotes [T4, T5, T8] to front of queue!
        val shrinkDiff = scheduler.setMaxConcurrent(2)
        assertTrue(shrinkDiff.toStartOrResume.isEmpty())
        assertEquals(listOf("T4", "T5", "T8"), shrinkDiff.toDemoteToQueued)
        assertEquals(listOf("T4", "T5", "T8", "T6", "T7"), shrinkDiff.queuedSnapshot)
        assertEquals(2, shrinkDiff.activeDownloadCount)

        // 4. Dynamically expand concurrency limit from 2 -> 4 -> immediately promotes [T4, T5]!
        val expandDiff = scheduler.setMaxConcurrent(4)
        assertEquals(listOf("T4", "T5"), expandDiff.toStartOrResume)
        assertTrue(expandDiff.toDemoteToQueued.isEmpty())
        assertEquals(listOf("T8", "T6", "T7"), expandDiff.queuedSnapshot)
        assertEquals(4, expandDiff.activeDownloadCount)
    }

    @Test
    fun downloadQueueScheduler_pauseAllKeepsMuxersAndResumeAllPrioritizesPartialProgress() = runBlocking {
        val scheduler = DownloadQueueScheduler(initialMaxConcurrent = 3)
        (1..5).forEach { scheduler.enqueue("T$it") }
        // T1 enters muxing -> T4 starts downloading; active=[T2, T3, T4], muxing=[T1], queued=[T5]
        scheduler.onTaskEnteredMuxing("T1")
        val (pausedIds, pauseDiff) = scheduler.pauseAllNetworkAndQueued()
        assertEquals(listOf("T2", "T3", "T4", "T5"), pausedIds)
        assertEquals(0, pauseDiff.activeDownloadCount)
        assertEquals(1, pauseDiff.activeMuxingCount)
        assertTrue(pauseDiff.queuedSnapshot.isEmpty())
        assertTrue(scheduler.isMuxing("T1"))

        fun dummyTask(id: String, createdAt: Long, completedSegs: Int, status: TaskStatus) = DownloadTask(
            id = id,
            title = id,
            resolutionLabel = "1080P",
            sourceUrl = "https://example.com/$id.m3u8",
            isHls = true,
            headers = emptyMap(),
            targetPath = "/tmp/$id.mp4",
            status = status,
            totalSegments = 100,
            completedSegments = completedSegs,
            createdAt = createdAt
        )

        val candidates = listOf(
            dummyTask("Ep4_zero", createdAt = 400L, completedSegs = 0, status = TaskStatus.PAUSED),
            dummyTask("Ep2_partial", createdAt = 200L, completedSegs = 45, status = TaskStatus.PAUSED),
            dummyTask("Ep1_done", createdAt = 100L, completedSegs = 100, status = TaskStatus.COMPLETED),
            dummyTask("Ep3_zero", createdAt = 300L, completedSegs = 0, status = TaskStatus.FAILED),
            dummyTask("Ep1_partial", createdAt = 150L, completedSegs = 80, status = TaskStatus.FAILED)
        )
        val resumeOrder = DownloadQueueScheduler.planResumeAllOrder(candidates).map { it.id }
        assertEquals(listOf("Ep1_partial", "Ep2_partial", "Ep3_zero", "Ep4_zero"), resumeOrder)

        // Also verify single-writer MuxPermitHolder serialization + idempotent re-entry
        withTimeout(2_000L) {
            val sem = Semaphore(1)
            val holder1 = HlsMuxDownloader.MuxPermitHolder(sem)
            val holder2 = HlsMuxDownloader.MuxPermitHolder(sem)
            val events = ArrayList<String>()

            holder1.ensureAcquired { events.add("h1_waited") }
            // Idempotent re-entry (e.g. TS mux followed by subtitle embed in same task) must not deadlock
            holder1.ensureAcquired { events.add("h1_waited_again") }
            events.add("h1_acquired")

            val h2EnteredGate = CompletableDeferred<Unit>()
            val job2 = async {
                holder2.ensureAcquired {
                    events.add("h2_waiting")
                    h2EnteredGate.complete(Unit)
                }
                events.add("h2_acquired")
                holder2.releaseIfHeld()
            }
            h2EnteredGate.await()
            assertEquals(listOf("h1_acquired", "h2_waiting"), events)
            holder1.releaseIfHeld()
            job2.await()
            assertEquals(listOf("h1_acquired", "h2_waiting", "h2_acquired"), events)
        }
    }

    @Test
    fun annexBNalNormalizer_preventsMpeg4Writer3ByteStartCodeUnderflowAndPreservesCanonicalZeroCopy() {
        val normalizer = AdtsAacSanitizer.AnnexBNalNormalizer()
        assertNull("All-zero corrupt payload must be safely dropped before MPEG4Writer", normalizer.normalizeSample(ByteArray(128), 0, 128))

        // 1. Canonical 4-byte Annex-B VCL multi-NAL sample (SEI + IDR, no AUD) -> must take zero-copy fast path!
        val canonical = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x06, 0x05, 0x04, 0x80.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21
        )
        val fastSlice = normalizer.normalizeSample(canonical, 0, canonical.size)
        assertNotNull(fastSlice)
        assertTrue("Already canonical 4-byte Annex-B VCL sample must return zero-copy reference", fastSlice!!.bytes === canonical)
        assertEquals(0, fastSlice.offset)
        assertEquals(canonical.size, fastSlice.length)
        assertTrue(fastSlice.isKeyframeVcl)

        // 2. Exact Media3 TsExtractor H264Reader Frame #1 reproduction:
        //    - Starts with 3-byte 00 00 01 AUD (AUD must be stripped!)
        //    - Empty consecutive start code 00 00 01 00 00 01 + 3-byte SC SEI + 5-byte SC IDR + trailing 0x00 + trailing empty SC
        val rawMedia3Frame = byteArrayOf(
            0x00, 0x00, 0x01, 0x09, 0xF0.toByte(),                         // 3-byte SC + 2-byte AUD (stripped!)
            0x00, 0x00, 0x01,                                              // empty start-code gap
            0x00, 0x00, 0x01, 0x06, 0x05, 0x04, 0x80.toByte(),             // 3-byte SC + 4-byte SEI
            0x00, 0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x00, // 5-byte SC + 3-byte IDR + trailing 0x00
            0x00, 0x00, 0x01                                               // trailing empty 3-byte SC
        )
        val norm = normalizer.normalizeSample(rawMedia3Frame, 0, rawMedia3Frame.size)
        assertNotNull(norm)
        val expected = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x06, 0x05, 0x04, 0x80.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte()
        )
        assertArrayEquals(expected, norm!!.bytes.copyOfRange(norm.offset, norm.offset + norm.length))
        assertTrue(norm.isKeyframeVcl)

        // 2b. Exact reproduction of Media3 H264Reader's FLAG_DETECT_ACCESS_UNITS + AUD double-split bug
        //     that caused Qualcomm hardware decoder macroblock smearing ("花屏"):
        //     - Packet A1: standalone 6-byte AUD [00 00 01 09 F0] -> MUST return null (0 bogus MP4 samples!)
        //     - Packet A2: P-slice [00 00 01 41 9A 24] -> emitted cleanly as 1 non-keyframe VCL sample
        //     - Packet B1: non-VCL prefix [00 00 01 09 F0 + 00 00 01 67 4D 40 + 00 00 01 68 EA E3] -> buffered (returns null)
        //     - Packet B2: IDR slice [00 00 01 65 88 84] -> coalesced into [SPS + PPS + IDR] single keyframe sample!
        assertNull(
            "Standalone AUD packet must never produce a VCL-less MP4 sample",
            normalizer.normalizeSample(byteArrayOf(0x00, 0x00, 0x01, 0x09, 0xF0.toByte()), 0, 5)
        )
        val pFrame = normalizer.normalizeSample(byteArrayOf(0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x24), 0, 6)
        assertNotNull(pFrame)
        assertFalse(pFrame!!.isKeyframeVcl)
        assertArrayEquals(
            byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x24),
            pFrame.bytes.copyOfRange(pFrame.offset, pFrame.offset + pFrame.length)
        )

        val nonVclPrefix = byteArrayOf(
            0x00, 0x00, 0x01, 0x09, 0xF0.toByte(),
            0x00, 0x00, 0x01, 0x67, 0x4D, 0x40,
            0x00, 0x00, 0x01, 0x68, 0xEA.toByte(), 0xE3.toByte()
        )
        assertNull("Non-VCL SPS/PPS prefix must buffer until its VCL slice arrives", normalizer.normalizeSample(nonVclPrefix, 0, nonVclPrefix.size))
        val coalescedIdr = normalizer.normalizeSample(byteArrayOf(0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte()), 0, 6)
        assertNotNull(coalescedIdr)
        assertTrue(coalescedIdr!!.isKeyframeVcl)
        assertArrayEquals(
            byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x67, 0x4D, 0x40,
                0x00, 0x00, 0x00, 0x01, 0x68, 0xEA.toByte(), 0xE3.toByte(),
                0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte()
            ),
            coalescedIdr.bytes.copyOfRange(coalescedIdr.offset, coalescedIdr.offset + coalescedIdr.length)
        )

        // 3. End-to-end through InProcessTsMuxSession: standalone AUD packets must not increment sample count or shift PTS!
        val capturedVideoPayloads = ArrayList<ByteArray>()
        val capturedPts = ArrayList<Long>()
        val sink = object : InProcessTsMuxSession.Mp4SampleSink {
            override fun configureAndStart(videoFormat: Format, audioFormat: Format?): Boolean = true
            override fun writeVideoSample(data: ByteArray, offset: Int, size: Int, ptsUs: Long, isKeyFrame: Boolean) {
                capturedVideoPayloads.add(data.copyOfRange(offset, offset + size))
                capturedPts.add(ptsUs)
            }
            override fun writeAudioSample(data: ByteArray, offset: Int, size: Int, ptsUs: Long, isKeyFrame: Boolean) {}
            override fun stopAndRelease() {}
            override fun abortAndDelete() {}
            override fun safeClose() {}
        }
        val session = InProcessTsMuxSession(sink)
        val vFmt = Format.Builder()
            .setSampleMimeType("video/avc")
            .setWidth(1280)
            .setHeight(720)
            .build()
        session.lockPrimaryFormatsDirect(vFmt, null)
        val run = session.createRunCoordinator(baseTimelineUs = 0L)
        run.declarePmtTrack(true)
        run.beginRangeCall()
        run.onTrackFormat(true, vFmt)
        run.onDecodedSample(true, byteArrayOf(0x00, 0x00, 0x01, 0x09, 0xF0.toByte()), 0, 5, 0L, false)
        run.onDecodedSample(true, rawMedia3Frame, 0, rawMedia3Frame.size, 0L, true)
        run.onDecodedSample(true, byteArrayOf(0x00, 0x00, 0x01, 0x09, 0xF0.toByte()), 0, 5, 40_000L, false)
        run.onDecodedSample(true, byteArrayOf(0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x24), 0, 6, 40_000L, false)
        assertEquals(InProcessTsMuxSession.Outcome.OK, run.finishRangeCall(4_000_000L, true, 0L))
        assertEquals("Standalone AUD packets must be dropped, leaving strictly 2 true VCL frames", 2, capturedVideoPayloads.size)
        assertArrayEquals(expected, capturedVideoPayloads[0])
        assertEquals(listOf(0L, 40_000L), capturedPts)

        // 4. CSD normalization handles raw NAL, 3-byte SC, and multi-NAL HEVC VPS+SPS+PPS with 3-byte SCs
        assertArrayEquals(
            byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E),
            AdtsAacSanitizer.normalizeCsdToAnnexB4(byteArrayOf(0x67, 0x42, 0x00, 0x1E))
        )
        assertArrayEquals(
            byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x0C,
                0x00, 0x00, 0x00, 0x01, 0x42, 0x01, 0x01,
                0x00, 0x00, 0x00, 0x01, 0x44, 0x01, 0xC0.toByte()
            ),
            AdtsAacSanitizer.normalizeCsdToAnnexB4(
                byteArrayOf(
                    0x00, 0x00, 0x01, 0x40, 0x01, 0x0C,
                    0x00, 0x00, 0x01, 0x42, 0x01, 0x01,
                    0x00, 0x00, 0x01, 0x44, 0x01, 0xC0.toByte()
                )
            )
        )
    }

    @Test
    fun mp4Tx3gMuxer_patchesZeroSizedFastStartMdatAndSupports64BitVersion1MvhdMdhd() {
        fun box(type: String, payload: ByteArray): ByteArray {
            val out = java.io.ByteArrayOutputStream(8 + payload.size)
            val dos = java.io.DataOutputStream(out)
            dos.writeInt(8 + payload.size)
            dos.write(type.toByteArray(Charsets.ISO_8859_1))
            dos.write(payload)
            return out.toByteArray()
        }

        val ftyp = box("ftyp", "isom\u0000\u0000\u0002\u0000isommp42".toByteArray(Charsets.ISO_8859_1))
        // Version-1 (64-bit) mvhd: creation(8), mod(8), timescale(4), duration(8), rate..pre_defined(76), next_track_ID(4) at +108
        val v1MvhdBody = java.io.ByteArrayOutputStream().also { baos ->
            val dos = java.io.DataOutputStream(baos)
            dos.writeInt(0x01000000) // version = 1
            dos.writeLong(0L) // creation_time (64-bit)
            dos.writeLong(0L) // modification_time (64-bit)
            dos.writeInt(1000) // timescale = 1000
            dos.writeLong(120_000L) // duration = 120s (64-bit)
            dos.writeInt(0x00010000)
            dos.writeShort(0x0100)
            dos.write(ByteArray(10))
            intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach { dos.writeInt(it) }
            dos.write(ByteArray(24))
            dos.writeInt(5) // next_track_ID = 5
        }.toByteArray()

        val tkhdBody = java.io.ByteArrayOutputStream().also { baos ->
            val dos = java.io.DataOutputStream(baos)
            dos.writeInt(0x00000003)
            dos.writeInt(0)
            dos.writeInt(0)
            dos.writeInt(2) // track_ID = 2
            dos.writeInt(0)
            dos.writeInt(120_000)
            dos.writeInt(0)
            dos.writeInt(0)
            dos.writeShort(0)
            dos.writeShort(0)
            dos.writeShort(0)
            dos.writeShort(0)
            intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach { dos.writeInt(it) }
            dos.writeInt(1920 shl 16)
            dos.writeInt(1080 shl 16)
        }.toByteArray()

        // Version-1 (64-bit) mdhd inside existing trak (language at body+24 -> box+32)
        val v1MdhdBody = java.io.ByteArrayOutputStream().also { baos ->
            val dos = java.io.DataOutputStream(baos)
            dos.writeInt(0x01000000) // version = 1
            dos.writeLong(0L)
            dos.writeLong(0L)
            dos.writeInt(1000)
            dos.writeLong(120_000L)
            val packedEng = ((('e' - '`') and 0x1F) shl 10) or ((('n' - '`') and 0x1F) shl 5) or (('g' - '`') and 0x1F)
            dos.writeShort(packedEng)
            dos.writeShort(0)
        }.toByteArray()

        val moov = box("moov", box("mvhd", v1MvhdBody) + box("trak", box("tkhd", tkhdBody) + box("mdia", box("mdhd", v1MdhdBody))))
        val videoPayload = ByteArray(256) { (it * 7 + 3).toByte() }
        // ISO-14496-12 size == 0 ("extends to EOF") trailing mdat on faststart progressive MP4!
        val zeroSizeMdatHeader = byteArrayOf(0, 0, 0, 0, 'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte())
        val mp4Bytes = ftyp + moov + zeroSizeMdatHeader + videoPayload
        val mdatHeaderOffset = (ftyp.size + moov.size).toLong()

        val tmpDir = Files.createTempDirectory("fv_zero_mdat_test").toFile()
        try {
            val mp4File = File(tmpDir, "faststart_zero_mdat.mp4")
            mp4File.writeBytes(mp4Bytes)
            val zhTrack = ResolvedSubtitleTrack(
                spec = SubtitleTrackSpec(url = "https://example.com/sub.vtt?lang=zh", label = "简体中文", language = "zh"),
                cues = listOf(SubtitleCue(500L, 2_500L, "零长度mdat修复验证"))
            )
            assertTrue(Mp4Tx3gMuxer.injectSubtitles(mp4File, listOf(zhTrack)))

            RandomAccessFile(mp4File, "r").use { raf ->
                // Trailing mdat size==0 header MUST have been patched to exact byte size (8 + 256 = 264)
                raf.seek(mdatHeaderOffset)
                assertEquals(8 + videoPayload.size, raf.readInt())
                val actualVideo = ByteArray(videoPayload.size)
                raf.seek(mdatHeaderOffset + 8L)
                raf.readFully(actualVideo)
                assertArrayEquals(videoPayload, actualVideo)
            }

            val tracks = Mp4Tx3gMuxer.inspectMp4SubtitleTracks(mp4File)
            assertEquals(1, tracks.size)
            // v1 mvhd had next_track_ID=5 (maxTrackId = max(2, 5-1) = 4), so injected track must be ID 5!
            assertEquals(5, tracks[0].trackId)
            assertEquals("zho", tracks[0].languageIso639_2)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun subtitleParserAndCanonicalKey_preserveMultiLangQueryTracksAndCleanHtmlBrAndAssDrawings() {
        val zhUrl1 = SubtitleTrackSpec(url = "https://api.example.com/v1/subtitle?vid=88&lang=zh&token=tok111")
        val zhUrl2 = SubtitleTrackSpec(url = "https://api.example.com/v1/subtitle?token=tok222&lang=zh&vid=88")
        val enUrl = SubtitleTrackSpec(url = "https://api.example.com/v1/subtitle?vid=88&lang=en&token=tok111")
        assertEquals("Refreshed volatile token for same lang=zh must deduplicate", zhUrl1.canonicalKey, zhUrl2.canonicalKey)
        assertTrue("Different ?lang= query tracks on same endpoint must NOT collide", zhUrl1.canonicalKey != enUrl.canonicalKey)
        assertTrue("?lang=zh query hint must auto-score as Chinese", zhUrl1.isChinese)
        assertFalse(enUrl.isChinese)

        // WebVTT cue identifier starting with "Note-1" must NOT be swallowed as a NOTE comment block, and <br/> becomes \n
        val vttWithNoteIdAndBr = """
            WEBVTT

            NOTE This is a real comment block

            Note-1
            00:01.000 --> 00:03.000
            第一行<br/>第二行<br>第三行
        """.trimIndent()
        val vttCues = SubtitleParser.parseSubtitleText(vttWithNoteIdAndBr)
        assertEquals(1, vttCues.size)
        assertEquals("第一行\n第二行\n第三行", vttCues[0].text)

        // ASS vector drawing commands (\p1) must be dropped while keeping dialogue cues
        val assWithDrawing = """
            [Script Info]
            Title: Test

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:04.00,Sign,,0,0,0,,{\pos(200,100)\p1}m 0 0 l 100 0 100 100 0 100{\p0}
            Dialogue: 0,0:00:02.00,0:00:05.00,Default,,0,0,0,,正常字幕对白
        """.trimIndent()
        val assCues = SubtitleParser.parseSubtitleText(assWithDrawing)
        assertEquals(1, assCues.size)
        assertEquals("正常字幕对白", assCues[0].text)
    }

    @Test
    fun hlsByteRangeAesIvAndGifDisguiseSanitizer_handleSubRangesAndGif89aCleanly() {
        val byteRangeM3u8 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA-SEQUENCE:7
            #EXT-X-MAP:URI="main.mp4",BYTERANGE="812@0"
            #EXTINF:4.000,
            #EXT-X-BYTERANGE:1000@812
            main.mp4
            #EXTINF:4.000,
            #EXT-X-BYTERANGE:1500
            main.mp4
        """.trimIndent()
        val (initUrl, segs) = HlsMuxDownloader.parseMediaPlaylist("https://cdn.example.com/vod/index.m3u8", byteRangeM3u8)
        assertEquals("https://cdn.example.com/vod/main.mp4", initUrl)
        assertEquals(2, segs.size)
        assertEquals(0L, segs[0].initMapByteRangeOffset)
        assertEquals(812L, segs[0].initMapByteRangeLength)
        assertEquals(812L, segs[0].byteRangeOffset)
        assertEquals(1000L, segs[0].byteRangeLength)
        // Implicit #EXT-X-BYTERANGE:1500 must continue right after previous range (812 + 1000 = 1812)
        assertEquals(1812L, segs[1].byteRangeOffset)
        assertEquals(1500L, segs[1].byteRangeLength)

        val iv = HlsMuxDownloader.resolveAes128Iv(null, 0x0102030405L)
        assertEquals(16, iv.size)
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5),
            iv
        )

        // GIF89a starts with 'G' == 0x47! Must NOT false-align at byte 0; must locate real 188B TS sync triad
        val fakeGifHeader = "GIF89a\u0001\u0000\u0001\u0000\u0080\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        val p0 = buildValidTsPacket(0x100, pusi = true, encodePesWithPts(0xE0, 90_000L))
        val p1 = buildValidTsPacket(0x100, pusi = false, ByteArray(32))
        val p2 = buildValidTsPacket(0x100, pusi = false, ByteArray(32))
        val trailingGarbage = ByteArray(37) { 0xAA.toByte() }
        val disguisedGifTs = fakeGifHeader + p0 + p1 + p2 + trailingGarbage

        val tsStart = MpegTsSanitizer.findTsStartOffset(disguisedGifTs)
        assertEquals(fakeGifHeader.size, tsStart)
        val alignedLen = MpegTsSanitizer.alignedSegmentLength(disguisedGifTs, tsStart)
        assertEquals(188 * 3, alignedLen)
    }

    @Test
    fun snifferDesktopHeadersUrlResolutionAndAudioOnlyStreamInf_workWithoutRegression() {
        // 1. Desktop Mode JS hook (reqHeaders == null) MUST preserve Referer & Origin in primary candidate!
        val desktopJsCandidates = MediaRequestPolicy.buildHeaderCandidates(
            pageUrl = "https://course.example.cn/study/lesson/12",
            reqHeaders = null,
            mediaCookie = "sid=xyz",
            defaultUserAgent = DesktopSitePolicy.DESKTOP_UA
        )
        assertEquals(DesktopSitePolicy.DESKTOP_UA, desktopJsCandidates[0]["User-Agent"])
        assertEquals("https://course.example.cn/study/lesson/12", desktopJsCandidates[0]["Referer"])
        assertEquals("https://course.example.cn", desktopJsCandidates[0]["Origin"])

        // 2. pageIdentityKey distinguishes query-param videos & SPA hash routes while ignoring volatile tokens
        val keyEp1A = HlsSniffer.pageIdentityKey("https://site.example.com/watch?v=ep01&token=aaa&utm_source=share")
        val keyEp1B = HlsSniffer.pageIdentityKey("https://site.example.com/watch?token=bbb&v=ep01")
        val keyEp2 = HlsSniffer.pageIdentityKey("https://site.example.com/watch?v=ep02&token=aaa")
        assertEquals(keyEp1A, keyEp1B)
        assertTrue(keyEp1A != keyEp2)
        assertTrue(
            HlsSniffer.pageIdentityKey("https://spa.example.com/app/#/play/101") !=
                HlsSniffer.pageIdentityKey("https://spa.example.com/app/#/play/102")
        )

        // 3. resolveUrl handles unescaped brackets/pipes in CDN tokens without crashing java.net.URI
        assertEquals(
            "https://cdn.example.com/hls/seg01.ts?policy=a|b&acl=[0]",
            HlsSniffer.resolveUrl("https://cdn.example.com/hls/index.m3u8?token=1", "seg01.ts?policy=a|b&acl=[0]")
        )

        // 4. Master playlist with audio-only #EXT-X-STREAM-INF must NOT expose audio-only stream as video quality
        val masterWithAudioStreamInf = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS="mp4a.40.2"
            audio_only_64k.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2"
            video_1080p.m3u8
        """.trimIndent()
        val parsed = HlsSniffer.parseMasterPlaylist("https://cdn.example.com/live/master.m3u8", masterWithAudioStreamInf)
        assertEquals(1, parsed.variants.size)
        assertEquals("https://cdn.example.com/live/video_1080p.m3u8", parsed.variants[0].url)

        // 5. RFC 6454 extractOrigin normalizes default ports and uppercase hosts
        assertEquals("https://video.example.com", MediaRequestPolicy.extractOrigin("https://VIDEO.EXAMPLE.COM:443/path/a?b=[1]"))
        assertEquals("http://video.example.com:8080", MediaRequestPolicy.extractOrigin("http://video.example.com:8080/play"))
    }

    @Test
    fun storagePathsAndUpdater_preventEpisodePrefixCollisionsAndParseReleaseNotes() {
        val tmpDir = Files.createTempDirectory("fv_ep_boundary_test").toFile()
        try {
            val ep100 = File(tmpDir, "EP-100 第百集_1080P.mp4").apply { writeBytes(ByteArray(64) { 1 }) }
            File(tmpDir, "EP-10 第十集.srt").writeText("1\n00:00:01,000 --> 00:00:02,000\nhi\n")

            // Searching for EP-10 MUST NOT false-match EP-100 or .srt sidecar!
            assertNull(StoragePaths.findExistingDownloadedFile("EP-10 第十集", "1080P", tmpDir))
            assertEquals(ep100, StoragePaths.findExistingDownloadedFile("EP-100", "1080P", tmpDir))

            val ep10Webm = File(tmpDir, "EP-10 第十集.webm").apply { writeBytes(ByteArray(64) { 2 }) }
            assertEquals(ep10Webm, StoragePaths.findExistingDownloadedFile("EP-10 第十集", "Source", tmpDir))

            val directWebmTarget = StoragePaths.targetVideoFile(
                title = "Demo Clip",
                resolutionLabel = "Source",
                isHls = false,
                sourceUrl = "https://cdn.example.com/media/clip.webm?token=xyz",
                targetDir = tmpDir
            )
            assertEquals("Demo Clip.webm", directWebmTarget.name)
        } finally {
            tmpDir.deleteRecursively()
        }

        assertTrue(AppUpdater.isNewerVersion("1.5.4", "1.5.4-rc1"))
        assertFalse(AppUpdater.isNewerVersion("1.5.4-beta1", "1.5.4"))
        assertFalse(AppUpdater.isNewerVersion("1.5.4+build99", "1.5.4"))
        assertEquals("evil.apk", AppUpdater.sanitizeApkFileName("../../evil.apk"))
    }

    @Test
    fun playerPlaybackPolicy_hidesLocalBufferBarUsesLowLatencyThresholdsAndAvoidsRedundantDoubleSeek() {
        // Local files must NEVER render a fake "buffering/downloading" grey bar on the SeekBar
        assertEquals(0, PlayerPlaybackPolicy.computeSecondaryProgressPermille(isLocalFile = true, bufferedPositionMs = 90_000L, durationMs = 1_800_000L))
        // Online streams continue displaying real network buffered progress
        assertEquals(250, PlayerPlaybackPolicy.computeSecondaryProgressPermille(isLocalFile = false, bufferedPositionMs = 450_000L, durationMs = 1_800_000L))

        val localSpec = PlayerPlaybackPolicy.bufferSpecFor(isLocalFile = true)
        val onlineSpec = PlayerPlaybackPolicy.bufferSpecFor(isLocalFile = false)
        assertTrue("Local playback start threshold must be <= 100ms for instant post-seek start", localSpec.bufferForPlaybackMs <= 100)
        assertTrue("Online stream keeps anti-jitter start threshold >= 500ms", onlineSpec.bufferForPlaybackMs >= 500)

        // Directional seek parameters cover full 10.0s (250-frame) GOPs (span >= 10.0s) while keeping monotonic direction (< 10s counter-tolerance)
        val fwdStep = PlayerPlaybackPolicy.seekParametersForRelativeStep(10_000L)
        assertTrue(fwdStep.toleranceBeforeUs in 0L..3_000_000L)
        assertTrue(fwdStep.toleranceBeforeUs + fwdStep.toleranceAfterUs >= 10_000_000L)

        val bwdStep = PlayerPlaybackPolicy.seekParametersForRelativeStep(-10_000L)
        assertTrue(bwdStep.toleranceAfterUs in 0L..3_000_000L)
        assertTrue(bwdStep.toleranceBeforeUs + bwdStep.toleranceAfterUs >= 10_000_000L)

        val bigJump = PlayerPlaybackPolicy.seekParametersForRelativeStep(60_000L)
        assertEquals(10_000_000L, bigJump.toleranceBeforeUs)
        assertEquals(10_000_000L, bigJump.toleranceAfterUs)

        // Lifting finger on SeekBar after a live preview at the same target must NOT trigger a second MediaCodec flush
        assertFalse(PlayerPlaybackPolicy.shouldDispatchFinalReleaseSeek(targetMs = 600_000L, lastDispatchedMs = 600_050L))
        assertTrue(PlayerPlaybackPolicy.shouldDispatchFinalReleaseSeek(targetMs = 605_000L, lastDispatchedMs = 600_000L))
        assertTrue(PlayerPlaybackPolicy.shouldDispatchFinalReleaseSeek(targetMs = 0L, lastDispatchedMs = -1L))
    }
}
