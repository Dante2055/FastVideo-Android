package com.jinbit.fastvideo

import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.download.HlsMuxDownloader
import com.jinbit.fastvideo.model.LocalVideoScanner
import com.jinbit.fastvideo.net.AdtsAacSanitizer
import com.jinbit.fastvideo.net.AppUpdater
import com.jinbit.fastvideo.net.MpegTsSanitizer
import com.jinbit.fastvideo.sniffer.AdBlocker
import com.jinbit.fastvideo.sniffer.HlsSniffer
import com.jinbit.fastvideo.sniffer.MediaRequestPolicy
import com.jinbit.fastvideo.ui.PlayerStatusCluster
import android.os.BatteryManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
        // Individual TS/M4S segments must never trigger candidate probes
        assertEquals(
            MediaRequestPolicy.CandidateKind.NONE,
            MediaRequestPolicy.classifyRequest(
                "https://cdn.example.com/splitOut/index0.ts?auth_key=123",
                mapOf("Sec-Fetch-Dest" to "empty")
            )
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
}
