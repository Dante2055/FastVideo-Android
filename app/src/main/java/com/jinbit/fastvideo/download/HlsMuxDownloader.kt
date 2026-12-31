package com.jinbit.fastvideo.download

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.os.StatFs
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.net.AdtsAacSanitizer
import com.jinbit.fastvideo.net.HttpClients
import com.jinbit.fastvideo.net.MpegTsSanitizer
import com.jinbit.fastvideo.sniffer.HlsSniffer
import com.jinbit.fastvideo.subtitle.ResolvedSubtitleTrack
import com.jinbit.fastvideo.subtitle.SubtitleDownloader
import com.jinbit.fastvideo.ui.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * True breakpoint-resumable HLS & HTTP downloader with:
 * - Two-phase segment persistence: 100% of fetched `.ts` segments stay on disk until final MP4 mux succeeds
 *   (any pause / HTTP 403 / network drop / app restart resumes from the exact breakpoint without restarting from 0%).
 * - Shared task-level 403/429/503 cooldown barrier (5s -> 15s -> 30s) + single-worker probe + steady 1~2 thread post-heal mode
 *   (never overwrites global thread preference for subsequent tasks).
 * - Automatic 1x-disk progressive cleanup during muxing when free storage is tight.
 */
@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
object HlsMuxDownloader {

    private val aesCbcCipher = object : ThreadLocal<Cipher>() {
        override fun initialValue(): Cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    }

    private val ATTR_URI_REGEX = Regex("URI=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val ATTR_METHOD_REGEX = Regex("METHOD=([^,\\s]+)", RegexOption.IGNORE_CASE)
    private val ATTR_IV_HEX_REGEX = Regex("IV=0[xX]([0-9a-fA-F]+)", RegexOption.IGNORE_CASE)
    private val ATTR_BYTERANGE_QUOTED_REGEX = Regex("BYTERANGE=\"(\\d+)(?:@(\\d+))?\"", RegexOption.IGNORE_CASE)
    private val EXT_X_BYTERANGE_VALUE_REGEX = Regex("^(\\d+)(?:@(\\d+))?$")

    private fun shouldDeletePacksProgressivelyDuringMux(workDir: File, totalPayloadBytes: Long): Boolean {
        return try {
            val avail = StatFs(workDir.absolutePath).availableBytes
            val safetyFloor = maxOf(totalPayloadBytes * 2L, 512L * 1024L * 1024L)
            avail in 1L until safetyFloor
        } catch (_: Throwable) {
            false
        }
    }

    internal const val STREAM_WINDOW_SEGMENTS = 48

    private val segmentNetworkDispatcher = Dispatchers.IO.limitedParallelism(96)
    private val offlineDiskMuxSemaphore = Semaphore(1)

    internal class MuxPermitHolder(private val semaphore: Semaphore) {
        private var acquired = false

        suspend fun ensureAcquired(onWaitingForMuxSlot: () -> Unit) {
            if (acquired) return
            if (semaphore.tryAcquire()) {
                acquired = true
                return
            }
            onWaitingForMuxSlot()
            semaphore.acquire()
            acquired = true
        }

        fun releaseIfHeld() {
            if (acquired) {
                acquired = false
                semaphore.release()
            }
        }
    }

    private val segmentHttpClient by lazy {
        HttpClients.shared.newBuilder()
            .callTimeout(35, TimeUnit.SECONDS)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private const val PACK_SIZE = 64
    private const val PACK_MAGIC = 0x46565031 // "FVP1"
    private const val PACK_TRAILER_XOR = 0x46565031454E4421L

    internal data class PackEntry(
        val segIdx: Int,
        val offset: Long,
        val length: Int
    )

    internal data class PackMeta(
        val startSegIdx: Int,
        val entries: List<PackEntry>,
        val totalPayloadBytes: Long
    )

    private data class ValidatedSegmentBytes(
        val rawBytes: ByteArray,
        val offset: Int,
        val length: Int
    )

    internal fun packFileOf(workDir: File, prefix: String, packIdx: Int): File =
        File(workDir, String.format("%s_pack_%04d.pack", prefix, packIdx))

    private fun packTmpFileOf(workDir: File, prefix: String, packIdx: Int): File =
        File(workDir, String.format("%s_pack_%04d.pack.tmp", prefix, packIdx))

    internal fun readValidPackMeta(packFile: File, expectedStartIdx: Int, expectedCount: Int): PackMeta? {
        val headerBytes = 16L + expectedCount * 12L
        if (!packFile.exists() || packFile.length() < headerBytes + 8L) return null
        return try {
            RandomAccessFile(packFile, "r").use { raf ->
                val fileLen = raf.length()
                val magic = raf.readInt()
                val startIdx = raf.readInt()
                val count = raf.readInt()
                raf.readInt() // reserved flags
                if (magic != PACK_MAGIC || startIdx != expectedStartIdx || count != expectedCount) {
                    return null
                }
                val tableBytes = ByteArray(count * 12)
                raf.readFully(tableBytes)
                val bb = ByteBuffer.wrap(tableBytes)
                val entries = ArrayList<PackEntry>(count)
                var expectedOffset = headerBytes
                var payloadSum = 0L
                for (k in 0 until count) {
                    val off = bb.long
                    val len = bb.int
                    if (off != expectedOffset || len <= 0) return null
                    entries.add(PackEntry(startIdx + k, off, len))
                    expectedOffset += len.toLong()
                    payloadSum += len.toLong()
                }
                if (fileLen != headerBytes + payloadSum + 8L) return null
                raf.seek(fileLen - 8L)
                val trailer = raf.readLong()
                if (trailer != (payloadSum xor PACK_TRAILER_XOR)) return null
                PackMeta(startIdx, entries, payloadSum)
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Crash-safe atomic compaction of [expectedCount] consecutive segment files (`startIdx .. startIdx + expectedCount - 1`)
     * into a single indexed volume (`<prefix>_pack_XXXX.pack`):
     * 1. Writes header + contiguous payload + integrity trailer into `.pack.tmp` and fsyncs descriptor;
     * 2. Atomically renames `.pack.tmp` -> `.pack` and verifies header+trailer;
     * 3. Only AFTER verification deletes the 64 scattered segment & `.done` files (0 data loss on kill/power-off).
     */
    internal fun compactBucketIntoPack(
        workDir: File,
        prefix: String,
        segExt: String,
        packIdx: Int,
        totalSegs: Int,
        bucketState: AtomicIntegerArray
    ): Boolean {
        if (!bucketState.compareAndSet(packIdx, 0, 1)) {
            return bucketState.get(packIdx) == 2
        }
        val startIdx = packIdx * PACK_SIZE
        val endIdx = minOf(totalSegs, startIdx + PACK_SIZE)
        val count = endIdx - startIdx
        if (count <= 0) {
            bucketState.set(packIdx, 2)
            return true
        }
        val packFile = packFileOf(workDir, prefix, packIdx)
        val tmpPack = packTmpFileOf(workDir, prefix, packIdx)

        try {
            if (readValidPackMeta(packFile, startIdx, count) != null) {
                deleteScatteredBucketFiles(workDir, prefix, segExt, startIdx, endIdx)
                bucketState.set(packIdx, 2)
                return true
            }

            val segFiles = Array(count) { k ->
                File(workDir, String.format("%s_%05d.%s", prefix, startIdx + k, segExt))
            }
            val lengths = IntArray(count)
            val offsets = LongArray(count)
            val headerBytes = 16L + count * 12L
            var runningOffset = headerBytes
            for (k in 0 until count) {
                val sf = segFiles[k]
                val len = if (sf.exists()) sf.length() else 0L
                if (len <= 0L || len > Int.MAX_VALUE) {
                    bucketState.set(packIdx, 0)
                    return false
                }
                offsets[k] = runningOffset
                lengths[k] = len.toInt()
                runningOffset += len
            }
            val totalPayload = runningOffset - headerBytes

            tmpPack.delete()
            FileOutputStream(tmpPack).use { fos ->
                val dos = DataOutputStream(BufferedOutputStream(fos, 256 * 1024))
                dos.writeInt(PACK_MAGIC)
                dos.writeInt(startIdx)
                dos.writeInt(count)
                dos.writeInt(0)
                for (k in 0 until count) {
                    dos.writeLong(offsets[k])
                    dos.writeInt(lengths[k])
                }
                val copyBuf = ByteArray(128 * 1024)
                for (k in 0 until count) {
                    var copied = 0
                    FileInputStream(segFiles[k]).use { ins ->
                        while (true) {
                            val r = ins.read(copyBuf)
                            if (r < 0) break
                            if (r > 0) {
                                dos.write(copyBuf, 0, r)
                                copied += r
                            }
                        }
                    }
                    if (copied != lengths[k]) {
                        throw IllegalStateException("合卷长度校验不匹配 ($copied != ${lengths[k]})")
                    }
                }
                dos.writeLong(totalPayload xor PACK_TRAILER_XOR)
                dos.flush()
                runCatching { fos.fd.sync() }
            }

            packFile.delete()
            if (!tmpPack.renameTo(packFile)) {
                tmpPack.copyTo(packFile, overwrite = true)
                tmpPack.delete()
            }

            if (readValidPackMeta(packFile, startIdx, count) == null) {
                packFile.delete()
                bucketState.set(packIdx, 0)
                return false
            }

            deleteScatteredBucketFiles(workDir, prefix, segExt, startIdx, endIdx)
            bucketState.set(packIdx, 2)
            return true
        } catch (_: Throwable) {
            tmpPack.delete()
            if (bucketState.get(packIdx) == 1) {
                bucketState.set(packIdx, 0)
            }
            return false
        }
    }

    private fun deleteScatteredBucketFiles(workDir: File, prefix: String, segExt: String, startIdx: Int, endIdx: Int) {
        for (i in startIdx until endIdx) {
            File(workDir, String.format("%s_%05d.%s", prefix, i, segExt)).delete()
            File(workDir, String.format("%s_%05d.done", prefix, i)).delete()
            File(workDir, String.format("%s_%05d.tmp", prefix, i)).delete()
        }
    }

    private suspend fun fetchValidatedSegmentPayload(
        spec: HlsSegmentSpec,
        headers: Map<String, String>,
        keyCache: ConcurrentHashMap<String, ByteArray>,
        isFmp4: Boolean,
        isAudioOnly: Boolean,
        allowRateLimitThrow: Boolean
    ): ValidatedSegmentBytes {
        val retryDelays = longArrayOf(700L, 1500L)
        var lastErr: Throwable? = null
        for (attempt in 0..retryDelays.size) {
            try {
                var bytes = fetchBytesWithRetry(
                    url = spec.url,
                    headers = headers,
                    allowRateLimitThrow = allowRateLimitThrow,
                    byteRangeOffset = spec.byteRangeOffset,
                    byteRangeLength = spec.byteRangeLength
                )
                if (spec.keyUri != null) {
                    val key = keyCache[spec.keyUri] ?: run {
                        val fetchedKey = fetchBytesWithRetry(
                            url = spec.keyUri,
                            headers = headers,
                            allowRateLimitThrow = allowRateLimitThrow
                        )
                        if (fetchedKey.size != 16) {
                            throw HttpStatusException(403, 5_000L, "AES-128 密钥响应异常 (${fetchedKey.size}B)")
                        }
                        keyCache.putIfAbsent(spec.keyUri, fetchedKey) ?: fetchedKey
                    }
                    bytes = decryptAes128(bytes, key, spec.keyIv, spec.mediaSequence)
                }
                val off = if (isFmp4) 0 else MpegTsSanitizer.findTsStartOffset(bytes)
                val len = if (isFmp4) bytes.size - off else MpegTsSanitizer.alignedSegmentLength(bytes, off)
                when (MpegTsSanitizer.inspectSegmentPayload(bytes, off, isFmp4 = isFmp4, isAudioOnly = isAudioOnly)) {
                    MpegTsSanitizer.PayloadVerdict.VALID -> {
                        return ValidatedSegmentBytes(bytes, off, len)
                    }
                    MpegTsSanitizer.PayloadVerdict.FAKE_TEXT_OR_WAF -> {
                        throw HttpStatusException(403, 5_000L, "分片返回防盗链伪装页 (#${spec.index})")
                    }
                    MpegTsSanitizer.PayloadVerdict.CORRUPT_BINARY -> {
                        throw IllegalStateException("分片包头校验未通过 (#${spec.index}, ${bytes.size}B)")
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (rle: HttpStatusException) {
                if (allowRateLimitThrow && (rle.code == 403 || rle.code == 429 || rle.code == 503)) {
                    throw rle
                }
                lastErr = rle
                if (attempt < retryDelays.size) delay(retryDelays[attempt])
            } catch (t: Throwable) {
                lastErr = t
                if (attempt < retryDelays.size) delay(retryDelays[attempt])
            }
        }
        throw lastErr ?: IllegalStateException("分片 #${spec.index} 下载校验失败")
    }

    internal data class HlsSegmentSpec(
        val index: Int,
        val url: String,
        val durationUs: Long,
        val discontinuity: Boolean,
        val keyUri: String?,
        val keyIv: ByteArray?,
        val mediaSequence: Long,
        val byteRangeOffset: Long? = null,
        val byteRangeLength: Long? = null,
        val initMapByteRangeOffset: Long? = null,
        val initMapByteRangeLength: Long? = null
    )

    private class ReadySegment(
        val rawBytes: ByteArray,
        val offset: Int,
        val byteLen: Int,
        val firstVideoPtsUs: Long?,
        val firstAudioPtsUs: Long?,
        val spec: HlsSegmentSpec
    )

    interface ProgressCallback {
        fun onProgress(
            completedSegs: Int,
            totalSegs: Int,
            downloadedBytes: Long,
            totalBytes: Long,
            networkDeltaBytes: Long,
            statusHint: String = "",
            isMuxing: Boolean = false
        )
    }

    class TaskPauseGate {
        private val lock = Any()

        @Volatile
        var isPaused: Boolean = false
            private set

        private var resumeSignal: CompletableDeferred<Unit>? = null

        fun pause() {
            synchronized(lock) {
                if (!isPaused) {
                    isPaused = true
                    resumeSignal = CompletableDeferred()
                }
            }
        }

        fun resume() {
            val sig: CompletableDeferred<Unit>?
            synchronized(lock) {
                isPaused = false
                sig = resumeSignal
                resumeSignal = null
            }
            sig?.complete(Unit)
        }

        suspend fun awaitIfPaused() {
            while (isPaused) {
                currentCoroutineContext().ensureActive()
                val sig = synchronized(lock) { if (isPaused) resumeSignal else null } ?: break
                sig.await()
            }
        }
    }

    internal enum class ClaimResultType {
        CLAIMED,
        WINDOW_FULL,
        QUEUE_EMPTY
    }

    internal data class ClaimResult(
        val type: ClaimResultType,
        val index: Int = -1,
        val waitSignal: CompletableDeferred<Unit>? = null
    )

    internal class SegmentWorkQueue(
        missingIndices: Collection<Int>,
        private val doneSignal: CompletableDeferred<Unit>,
        private val windowSize: Int = Int.MAX_VALUE
    ) {
        private val pending = TreeSet(missingIndices)
        private var inFlight = 0
        private var consumerCursor = 0
        private var windowWaiter = CompletableDeferred<Unit>()

        init {
            if (pending.isEmpty()) {
                doneSignal.complete(Unit)
            }
        }

        @Synchronized
        fun claimNext(): ClaimResult {
            val first = pending.firstOrNull() ?: return ClaimResult(ClaimResultType.QUEUE_EMPTY)
            if (windowSize < Int.MAX_VALUE) {
                val upperExclusive = consumerCursor.toLong() + windowSize.toLong()
                if (first.toLong() >= upperExclusive) {
                    return ClaimResult(ClaimResultType.WINDOW_FULL, waitSignal = windowWaiter)
                }
            }
            pending.remove(first)
            inFlight++
            return ClaimResult(ClaimResultType.CLAIMED, index = first)
        }

        @Synchronized
        fun advanceConsumer(newCursor: Int) {
            if (newCursor > consumerCursor) {
                consumerCursor = newCursor
                val prev = windowWaiter
                windowWaiter = CompletableDeferred()
                prev.complete(Unit)
            }
        }

        @Synchronized
        fun requeue(idx: Int) {
            pending.add(idx)
            if (inFlight > 0) inFlight--
            val prev = windowWaiter
            windowWaiter = CompletableDeferred()
            prev.complete(Unit)
        }

        @Synchronized
        fun markCompleted() {
            if (inFlight > 0) inFlight--
            if (pending.isEmpty() && inFlight == 0) {
                doneSignal.complete(Unit)
                windowWaiter.complete(Unit)
            }
        }
    }

    /**
     * Coordinates rate-limit cooldowns across all workers of a single download task so 24 threads
     * never stampede the CDN simultaneously after an HTTP 403/429, probes with 1 thread, and stays
     * at a safe 1~2 thread ceiling for the rest of this task after healing.
     */
    internal class RateLimitCoordinator(
        private val userConcurrencyProvider: () -> Int,
        private val onCooldownHint: (String) -> Unit,
        private val roundWaitMs: LongArray = longArrayOf(5_000L, 15_000L, 30_000L)
    ) {
        private val lock = Any()
        private var epoch = 0
        private var cooldownUntilMs = 0L
        private var failedRounds = 0
        private var healedOnce = false
        private var cleanPostHealSegs = 0
        private val taskCap = AtomicInteger(32)

        private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

        fun effectiveConcurrency(totalSegs: Int): Int {
            val userLimit = userConcurrencyProvider().coerceIn(1, 32)
            return minOf(userLimit, taskCap.get()).coerceIn(1, 32).coerceAtMost(totalSegs.coerceAtLeast(1))
        }

        suspend fun awaitTurnAndGetEpoch(pauseGate: TaskPauseGate? = null): Int {
            while (true) {
                currentCoroutineContext().ensureActive()
                pauseGate?.awaitIfPaused()
                val now = monotonicMs()
                val (until, curEpoch, round) = synchronized(lock) {
                    Triple(cooldownUntilMs, epoch, failedRounds)
                }
                val remain = until - now
                if (remain <= 0L) {
                    return curEpoch
                }
                val sec = ((remain + 999L) / 1000L).coerceAtLeast(1L)
                onCooldownHint(tr("触发风控，${sec}秒后自动 1 线程探路续传 (第${round}/3轮)...", "Rate limited, retrying in ${sec}s (${round}/3)..."))
                delay(minOf(500L, remain))
            }
        }

        /**
         * Returns true if the caller should re-queue the segment and continue (cooldown scheduled or already active);
         * returns false when all 3 cooldown rounds have failed consecutively.
         */
        fun onRateLimited(requestEpoch: Int, retryAfterMs: Long?): Boolean {
            synchronized(lock) {
                if (requestEpoch < epoch) {
                    return failedRounds <= roundWaitMs.size
                }
                epoch++
                healedOnce = true
                cleanPostHealSegs = 0
                taskCap.set(1)
                failedRounds++
                if (failedRounds > roundWaitMs.size) {
                    onCooldownHint("")
                    return false
                }
                val baseWait = roundWaitMs[failedRounds - 1]
                val waitMs = maxOf(baseWait, retryAfterMs ?: 0L)
                cooldownUntilMs = monotonicMs() + waitMs
                val sec = (waitMs / 1000L).coerceAtLeast(1L)
                onCooldownHint(tr("触发风控，${sec}秒后自动 1 线程探路续传 (第${failedRounds}/3轮)...", "Rate limited, retrying in ${sec}s (${failedRounds}/3)..."))
                return true
            }
        }

        fun onSegmentSuccess() {
            var clearHint = false
            synchronized(lock) {
                if (failedRounds > 0) {
                    failedRounds = 0
                    clearHint = true
                }
                if (healedOnce) {
                    cleanPostHealSegs++
                    if (cleanPostHealSegs >= 6 && taskCap.get() < 2) {
                        taskCap.set(minOf(2, userConcurrencyProvider().coerceIn(1, 32)))
                    }
                }
            }
            if (clearHint) {
                onCooldownHint(if (healedOnce) tr("已自愈恢复 · 稳妥低并发续传中", "Recovered · resuming at low concurrency") else "")
            }
        }
    }

    internal suspend fun <T> runSegmentWorkers(
        totalSegments: Int,
        workQueue: SegmentWorkQueue,
        doneSignal: CompletableDeferred<Unit>,
        coordinator: RateLimitCoordinator,
        pauseGate: TaskPauseGate?,
        autoRateLimitHeal: Boolean,
        fetchAndTransform: suspend (idx: Int) -> T,
        onSegmentReady: suspend (idx: Int, item: T) -> Unit,
        onFatalError: ((idx: Int, error: Throwable) -> Unit)? = null
    ) = coroutineScope {
        if (doneSignal.isCompleted || totalSegments <= 0) return@coroutineScope
        val poolSize = 32.coerceAtMost(totalSegments)
        val workers = (0 until poolSize).map { workerId ->
            async(segmentNetworkDispatcher) {
                while (!doneSignal.isCompleted) {
                    ensureActive()
                    pauseGate?.awaitIfPaused()
                    if (doneSignal.isCompleted) break

                    if (workerId >= coordinator.effectiveConcurrency(totalSegments)) {
                        withTimeoutOrNull(250L) { doneSignal.await() }
                        continue
                    }
                    val reqEpoch = coordinator.awaitTurnAndGetEpoch(pauseGate)
                    pauseGate?.awaitIfPaused()
                    if (doneSignal.isCompleted) break
                    if (workerId >= coordinator.effectiveConcurrency(totalSegments)) {
                        continue
                    }

                    val claim = workQueue.claimNext()
                    when (claim.type) {
                        ClaimResultType.QUEUE_EMPTY -> {
                            withTimeoutOrNull(200L) { doneSignal.await() }
                            continue
                        }
                        ClaimResultType.WINDOW_FULL -> {
                            val sig = claim.waitSignal
                            if (sig != null) {
                                withTimeoutOrNull(250L) { sig.await() }
                            } else {
                                withTimeoutOrNull(200L) { doneSignal.await() }
                            }
                            continue
                        }
                        ClaimResultType.CLAIMED -> {}
                    }

                    val idx = claim.index
                    try {
                        val item = fetchAndTransform(idx)
                        onSegmentReady(idx, item)
                        coordinator.onSegmentSuccess()
                        workQueue.markCompleted()
                    } catch (ce: CancellationException) {
                        workQueue.requeue(idx)
                        throw ce
                    } catch (rle: HttpStatusException) {
                        workQueue.requeue(idx)
                        if (autoRateLimitHeal &&
                            (rle.code == 403 || rle.code == 429 || rle.code == 503) &&
                            coordinator.onRateLimited(reqEpoch, rle.retryAfterMs)
                        ) {
                            continue
                        }
                        onFatalError?.invoke(idx, rle)
                        throw rle
                    } catch (t: Throwable) {
                        workQueue.requeue(idx)
                        onFatalError?.invoke(idx, t)
                        throw t
                    }
                }
            }
        }
        workers.awaitAll()
    }

    private data class PackResumeScanResult(
        val packCount: Int,
        val bucketReady: AtomicIntegerArray,
        val bucketState: AtomicIntegerArray,
        val missingIndices: List<Int>,
        val cachedSegs: Int,
        val cachedBytes: Long
    )

    private fun scanExistingPacksAndSegments(
        workDir: File,
        prefix: String,
        segExt: String,
        totalSegs: Int
    ): PackResumeScanResult {
        val packCount = (totalSegs + PACK_SIZE - 1) / PACK_SIZE
        val bucketReady = AtomicIntegerArray(packCount)
        val bucketState = AtomicIntegerArray(packCount)
        val missing = ArrayList<Int>(totalSegs)
        var cachedSegs = 0
        var cachedBytes = 0L

        workDir.listFiles()?.forEach { f ->
            if (f.name.startsWith("${prefix}_") && f.name.endsWith(".tmp")) f.delete()
        }

        for (p in 0 until packCount) {
            val pStart = p * PACK_SIZE
            val pEnd = minOf(totalSegs, pStart + PACK_SIZE)
            val pExpected = pEnd - pStart
            val packFile = packFileOf(workDir, prefix, p)
            val meta = readValidPackMeta(packFile, pStart, pExpected)
            if (meta != null) {
                bucketReady.set(p, pExpected)
                bucketState.set(p, 2)
                deleteScatteredBucketFiles(workDir, prefix, segExt, pStart, pEnd)
                cachedSegs += pExpected
                cachedBytes += meta.totalPayloadBytes
            } else {
                packFile.delete()
                var readyInBucket = 0
                for (i in pStart until pEnd) {
                    val segFile = File(workDir, String.format("%s_%05d.%s", prefix, i, segExt))
                    val len = if (segFile.exists()) segFile.length() else 0L
                    if (len > 0L) {
                        readyInBucket++
                        cachedSegs++
                        cachedBytes += len
                    } else {
                        missing.add(i)
                    }
                }
                bucketReady.set(p, readyInBucket)
                if (readyInBucket == pExpected) {
                    compactBucketIntoPack(workDir, prefix, segExt, p, totalSegs, bucketState)
                }
            }
        }
        return PackResumeScanResult(packCount, bucketReady, bucketState, missing, cachedSegs, cachedBytes)
    }

    private suspend fun persistValidatedSegmentToBucket(
        workDir: File,
        prefix: String,
        segExt: String,
        idx: Int,
        totalSegs: Int,
        initPrefixBytes: ByteArray?,
        validated: ValidatedSegmentBytes,
        bucketReady: AtomicIntegerArray,
        bucketState: AtomicIntegerArray
    ): Int {
        val segFile = File(workDir, String.format("%s_%05d.%s", prefix, idx, segExt))
        val tmpFile = File(workDir, String.format("%s_%05d.tmp", prefix, idx))
        val writtenLen = validated.length
        FileOutputStream(tmpFile).use { fos ->
            if (initPrefixBytes != null) {
                fos.write(initPrefixBytes)
            }
            fos.write(validated.rawBytes, validated.offset, writtenLen)
        }
        segFile.delete()
        if (!tmpFile.renameTo(segFile)) {
            tmpFile.copyTo(segFile, overwrite = true)
            tmpFile.delete()
        }
        val p = idx / PACK_SIZE
        val pExpected = minOf(totalSegs, (p + 1) * PACK_SIZE) - p * PACK_SIZE
        if (bucketReady.incrementAndGet(p) == pExpected) {
            withContext(NonCancellable) {
                compactBucketIntoPack(workDir, prefix, segExt, p, totalSegs, bucketState)
            }
        }
        return writtenLen
    }

    fun taskCacheDir(context: Context, taskId: String): File {
        return File(context.cacheDir, "hls_work_$taskId")
    }

    fun hasResumableCacheOnDisk(context: Context, task: DownloadTask): Boolean {
        val isHlsTask = task.isHls || task.sourceUrl.lowercase().contains(".m3u8")
        if (!isHlsTask) {
            val part = File("${task.targetPath}.part")
            return part.exists() && part.length() > 0L
        }
        val dir = taskCacheDir(context, task.id)
        val files = dir.listFiles() ?: return false
        val hasResumableSegments = files.any { f ->
            f.isFile && f.length() > 0L && (
                f.name.endsWith(".pack") ||
                    (f.name.startsWith("seg_") && f.name.endsWith(".ts")) ||
                    (f.name.startsWith("vseg_") && f.name.endsWith(".bin")) ||
                    (f.name.startsWith("aseg_") && f.name.endsWith(".bin")) ||
                    (f.name == "video_raw.done" && files.any {
                        it.name.startsWith("video_raw.") && !it.name.endsWith(".done") && it.length() > 0L
                    })
                )
        }
        if (!hasResumableSegments) {
            // Clean up any orphaned unfinalized MediaMuxer .part file from a killed stream-direct process
            File("${task.targetPath}.part").delete()
        }
        return hasResumableSegments
    }

    suspend fun execute(
        context: Context,
        task: DownloadTask,
        concurrency: Int,
        concurrencyProvider: () -> Int = { concurrency },
        pauseGate: TaskPauseGate? = null,
        streamDirectMux: Boolean = DownloadRepository.isStreamDirectMuxEnabled(),
        autoRateLimitHeal: Boolean = DownloadRepository.isAutoRateLimitHealEnabled(),
        callback: ProgressCallback
    ): File = withContext(Dispatchers.IO) {
        val muxPermit = MuxPermitHolder(offlineDiskMuxSemaphore)
        try {
            val subtitleDeferred: Deferred<List<ResolvedSubtitleTrack>>? = if (task.subtitles.isNotEmpty()) {
                async<List<ResolvedSubtitleTrack>> {
                    runCatching {
                        SubtitleDownloader.resolveSubtitleTracks(
                            specs = task.subtitles,
                            baseHeaders = task.headers,
                            pageUrl = task.effectivePageUrl
                        )
                    }.getOrDefault(emptyList())
                }
            } else null

            val outFile = if (task.isHls || task.sourceUrl.lowercase().contains(".m3u8")) {
                val headers = task.headers
                var videoPlaylistUrl = HlsSniffer.sanitizeLegacyStreamUrl(task.sourceUrl)
                var videoPlaylistText = fetchStringWithRetry(videoPlaylistUrl, headers)
                var inferredAudioUrl: String? = null

                if (videoPlaylistText.contains("#EXT-X-STREAM-INF")) {
                    val (bestV, bestA) = pickBestVariantAndAudioUrl(videoPlaylistUrl, videoPlaylistText)
                    videoPlaylistUrl = HlsSniffer.sanitizeLegacyStreamUrl(bestV)
                    inferredAudioUrl = bestA
                    videoPlaylistText = fetchStringWithRetry(videoPlaylistUrl, headers)
                }

                val effectiveAudioUrl = task.audioUrl?.takeIf { it.isNotBlank() } ?: inferredAudioUrl
                val (videoInitUrl, videoSegments) = parseMediaPlaylist(videoPlaylistUrl, videoPlaylistText)
                if (videoSegments.isEmpty()) {
                    throw IllegalStateException("未在 M3U8 中解析到有效视频分片")
                }

                if (!effectiveAudioUrl.isNullOrBlank() || videoInitUrl != null) {
                    downloadDemuxedOrFmp4Hls(
                        context = context,
                        task = task,
                        videoInitUrl = videoInitUrl,
                        videoSegments = videoSegments,
                        audioPlaylistUrl = effectiveAudioUrl,
                        concurrencyProvider = concurrencyProvider,
                        pauseGate = pauseGate,
                        streamDirectMux = streamDirectMux,
                        autoRateLimitHeal = autoRateLimitHeal,
                        muxPermit = muxPermit,
                        subtitleDeferred = subtitleDeferred,
                        callback = callback
                    )
                } else if (streamDirectMux) {
                    downloadHlsStreamDirectMp4(
                        context = context,
                        task = task,
                        initMapUrl = videoInitUrl,
                        segments = videoSegments,
                        concurrencyProvider = concurrencyProvider,
                        pauseGate = pauseGate,
                        autoRateLimitHeal = autoRateLimitHeal,
                        muxPermit = muxPermit,
                        subtitleDeferred = subtitleDeferred,
                        callback = callback
                    )
                } else {
                    downloadHlsSlidingWindowMp4(
                        context = context,
                        task = task,
                        initMapUrl = videoInitUrl,
                        segments = videoSegments,
                        concurrencyProvider = concurrencyProvider,
                        pauseGate = pauseGate,
                        autoRateLimitHeal = autoRateLimitHeal,
                        muxPermit = muxPermit,
                        subtitleDeferred = subtitleDeferred,
                        callback = callback
                    )
                }
            } else {
                downloadDirectFile(
                    context = context,
                    task = task,
                    pauseGate = pauseGate,
                    autoRateLimitHeal = autoRateLimitHeal,
                    muxPermit = muxPermit,
                    subtitleDeferred = subtitleDeferred,
                    callback = callback
                )
            }
            outFile
        } finally {
            muxPermit.releaseIfHeld()
        }
    }

    /**
     * Injects resolved subtitles into [stagingFile] (e.g. `.mp4.part`) BEFORE atomic rename to
     * [finalTarget] so [finalTarget] is never visible on disk without its subtitle tracks and
     * `completedSegs` / `totalSegs` never reset to `task.totalSegments == 0`.
     */
    private suspend fun publishFinalVideoWithSubtitles(
        context: Context,
        stagingFile: File,
        finalTarget: File,
        completedSegs: Int,
        totalSegs: Int,
        muxPermit: MuxPermitHolder,
        subtitleDeferred: Deferred<List<ResolvedSubtitleTrack>>?,
        callback: ProgressCallback
    ): File {
        var wroteSidecarSrt = false
        if (subtitleDeferred != null) {
            val resolvedSubs = subtitleDeferred.await()
            if (resolvedSubs.isNotEmpty()) {
                val curLen = stagingFile.length()
                callback.onProgress(
                    completedSegs = completedSegs,
                    totalSegs = totalSegs,
                    downloadedBytes = curLen,
                    totalBytes = curLen,
                    networkDeltaBytes = 0L,
                    statusHint = tr("正在无损封入字幕轨...", "Embedding subtitles..."),
                    isMuxing = true
                )
                muxPermit.ensureAcquired {
                    callback.onProgress(
                        completedSegs = completedSegs,
                        totalSegs = totalSegs,
                        downloadedBytes = curLen,
                        totalBytes = curLen,
                        networkDeltaBytes = 0L,
                        statusHint = tr("等待前序任务封装完后写入字幕...", "Queued for disk muxer (subtitles)..."),
                        isMuxing = true
                    )
                }
                callback.onProgress(
                    completedSegs = completedSegs,
                    totalSegs = totalSegs,
                    downloadedBytes = curLen,
                    totalBytes = curLen,
                    networkDeltaBytes = 0L,
                    statusHint = tr("正在无损封入字幕轨...", "Embedding subtitles..."),
                    isMuxing = true
                )
                val attached = SubtitleDownloader.attachToStagingOrFinalVideo(
                    targetFileForMp4Inject = stagingFile,
                    finalVideoPathForSidecar = finalTarget,
                    tracks = resolvedSubs
                )
                val ext = finalTarget.extension
                val isMp4 = ext.equals("mp4", true) || ext.equals("m4v", true) || ext.equals("mov", true)
                wroteSidecarSrt = attached && !isMp4
            }
        }
        finalTarget.delete()
        if (!stagingFile.renameTo(finalTarget)) {
            stagingFile.copyTo(finalTarget, overwrite = true)
            stagingFile.delete()
        }
        scanMedia(context, finalTarget)
        if (wroteSidecarSrt) {
            val srt = File(finalTarget.parentFile, "${finalTarget.nameWithoutExtension}.srt")
            if (srt.exists()) {
                runCatching {
                    MediaScannerConnection.scanFile(context, arrayOf(srt.absolutePath), arrayOf("application/x-subrip"), null)
                }
            }
        }
        return finalTarget
    }

    /**
     * Handles modern CMAF / fMP4 (`#EXT-X-MAP:URI="init.mp4"` + `.m4s`) streams AND demuxed
     * HLS streams with separate `#EXT-X-MEDIA:TYPE=AUDIO` tracks (such as X/Twitter, Vimeo, Reddit),
     * merging video + separate audio losslessly into one standard `.mp4` with full A/V sync.
     */
    private suspend fun downloadDemuxedOrFmp4Hls(
        context: Context,
        task: DownloadTask,
        videoInitUrl: String?,
        videoSegments: List<HlsSegmentSpec>,
        audioPlaylistUrl: String?,
        concurrencyProvider: () -> Int,
        pauseGate: TaskPauseGate?,
        streamDirectMux: Boolean,
        autoRateLimitHeal: Boolean,
        muxPermit: MuxPermitHolder,
        subtitleDeferred: Deferred<List<ResolvedSubtitleTrack>>?,
        callback: ProgressCallback
    ): File = coroutineScope {
        val headers = task.headers
        var audioInitUrl: String? = null
        var audioSegments: List<HlsSegmentSpec> = emptyList()
        if (!audioPlaylistUrl.isNullOrBlank()) {
            val cleanAudioUrl = HlsSniffer.sanitizeLegacyStreamUrl(audioPlaylistUrl)
            val audioText = fetchStringWithRetry(cleanAudioUrl, headers)
            val parsed = parseMediaPlaylist(cleanAudioUrl, audioText)
            if (parsed.second.isEmpty()) {
                throw IllegalStateException("独立音频流 M3U8 未解析到有效分片")
            }
            audioInitUrl = parsed.first
            audioSegments = parsed.second
        }

        val totalVideoSegs = videoSegments.size
        val totalAudioSegs = audioSegments.size
        val totalSegs = totalVideoSegs + totalAudioSegs

        val workDir = taskCacheDir(context, task.id)
        if (!workDir.exists()) workDir.mkdirs()

        val finalTarget = File(task.targetPath)
        finalTarget.parentFile?.mkdirs()
        val partMp4 = File("${finalTarget.absolutePath}.part")
        val staleSiblingTs = File(finalTarget.parentFile, "${finalTarget.nameWithoutExtension}.ts")
        partMp4.delete()

        val videoRawExt = if (videoInitUrl != null) "mp4" else "ts"
        val audioRawExt = if (audioInitUrl != null) "m4a" else "aac"
        val videoRawFile = File(workDir, "video_raw.$videoRawExt")
        val videoRawDone = File(workDir, "video_raw.done")
        val audioRawFile = if (totalAudioSegs > 0) File(workDir, "audio_raw.$audioRawExt") else null
        val audioRawDone = File(workDir, "audio_raw.done")

        val completedSegs = AtomicInteger(0)
        val downloadedBytes = AtomicLong(0L)
        val activeHint = AtomicReference("")

        fun emitProgress(netDelta: Long, isMuxing: Boolean = false) {
            val done = completedSegs.get()
            val dl = downloadedBytes.get()
            val estTotal = when {
                done >= totalSegs && totalSegs > 0 -> dl
                done >= 4 && totalSegs > 0 -> (dl * totalSegs) / done.coerceAtLeast(1)
                else -> task.totalBytes
            }
            callback.onProgress(done, totalSegs, dl, estTotal, netDelta, activeHint.get(), isMuxing)
        }

        val coordinator = RateLimitCoordinator(
            userConcurrencyProvider = concurrencyProvider,
            onCooldownHint = { hint ->
                activeHint.set(hint)
                emitProgress(0L, isMuxing = false)
            }
        )
        val keyCache = ConcurrentHashMap<String, ByteArray>()

        suspend fun fetchTrackToContinuousContainer(
            prefix: String,
            initUrl: String?,
            segs: List<HlsSegmentSpec>,
            outContainer: File
        ) {
            if (segs.isEmpty()) return
            val isFmp4 = initUrl != null
            val firstSeg = segs.first()
            val initBytes = if (initUrl != null) {
                fetchBytesWithRetry(
                    url = initUrl,
                    headers = headers,
                    allowRateLimitThrow = false,
                    byteRangeOffset = firstSeg.initMapByteRangeOffset,
                    byteRangeLength = firstSeg.initMapByteRangeLength
                )
            } else null

            if (streamDirectMux) {
                // Bounded sliding-window stream write directly into continuous container (zero Semaphore deadlock!)
                outContainer.delete()
                val trackDone = CompletableDeferred<Unit>()
                val waiters = arrayOfNulls<CompletableDeferred<ByteArray>>(segs.size).also { arr ->
                    for (i in segs.indices) arr[i] = CompletableDeferred()
                }
                val queue = SegmentWorkQueue(segs.indices.toList(), trackDone, windowSize = STREAM_WINDOW_SEGMENTS)

                val workerJob = async(Dispatchers.IO) {
                    runSegmentWorkers(
                        totalSegments = segs.size,
                        workQueue = queue,
                        doneSignal = trackDone,
                        coordinator = coordinator,
                        pauseGate = pauseGate,
                        autoRateLimitHeal = autoRateLimitHeal,
                        fetchAndTransform = { idx ->
                            val validated = fetchValidatedSegmentPayload(
                                spec = segs[idx],
                                headers = headers,
                                keyCache = keyCache,
                                isFmp4 = isFmp4,
                                isAudioOnly = (prefix == "aseg"),
                                allowRateLimitThrow = true
                            )
                            if (validated.offset == 0 && validated.length == validated.rawBytes.size) {
                                validated.rawBytes
                            } else {
                                validated.rawBytes.copyOfRange(validated.offset, validated.offset + validated.length)
                            }
                        },
                        onSegmentReady = { idx, payload ->
                            downloadedBytes.addAndGet(payload.size.toLong())
                            emitProgress(payload.size.toLong(), isMuxing = false)
                            waiters[idx]?.complete(payload)
                        },
                        onFatalError = { idx, err ->
                            waiters[idx]?.completeExceptionally(err)
                        }
                    )
                }

                val writer = async(Dispatchers.IO) {
                    BufferedOutputStream(FileOutputStream(outContainer), 256 * 1024).use { bos ->
                        if (initBytes != null) {
                            bos.write(initBytes)
                        }
                        for (idx in segs.indices) {
                            ensureActive()
                            val chunk = waiters[idx]!!.await()
                            waiters[idx] = null
                            bos.write(chunk)
                            queue.advanceConsumer(idx + 1)
                            completedSegs.incrementAndGet()
                            emitProgress(0L, isMuxing = false)
                        }
                        bos.flush()
                    }
                }
                workerJob.await()
                writer.await()
            } else {
                // 64-segment indexed pack resumable mode: <2% file count + crash-safe atomic compaction + progressive release
                val scan = scanExistingPacksAndSegments(workDir, prefix, "bin", segs.size)
                completedSegs.addAndGet(scan.cachedSegs)
                downloadedBytes.addAndGet(scan.cachedBytes)
                emitProgress(0L, isMuxing = false)

                val trackDone = CompletableDeferred<Unit>()
                val queue = SegmentWorkQueue(scan.missingIndices, trackDone)
                runSegmentWorkers(
                    totalSegments = segs.size,
                    workQueue = queue,
                    doneSignal = trackDone,
                    coordinator = coordinator,
                    pauseGate = pauseGate,
                    autoRateLimitHeal = autoRateLimitHeal,
                    fetchAndTransform = { idx ->
                        fetchValidatedSegmentPayload(
                            spec = segs[idx],
                            headers = headers,
                            keyCache = keyCache,
                            isFmp4 = isFmp4,
                            isAudioOnly = (prefix == "aseg"),
                            allowRateLimitThrow = true
                        )
                    },
                    onSegmentReady = { idx, validated ->
                        val len = persistValidatedSegmentToBucket(
                            workDir = workDir,
                            prefix = prefix,
                            segExt = "bin",
                            idx = idx,
                            totalSegs = segs.size,
                            initPrefixBytes = null,
                            validated = validated,
                            bucketReady = scan.bucketReady,
                            bucketState = scan.bucketState
                        )
                        completedSegs.incrementAndGet()
                        downloadedBytes.addAndGet(len.toLong())
                        emitProgress(len.toLong(), isMuxing = false)
                    }
                )

                outContainer.delete()
                BufferedOutputStream(FileOutputStream(outContainer), 256 * 1024).use { bos ->
                    if (initBytes != null) {
                        bos.write(initBytes)
                    }
                    val copyBuf = ByteArray(128 * 1024)
                    for (p in 0 until scan.packCount) {
                        ensureActive()
                        val pStart = p * PACK_SIZE
                        val pEnd = minOf(segs.size, pStart + PACK_SIZE)
                        val pExpected = pEnd - pStart
                        if (scan.bucketState.get(p) != 2) {
                            compactBucketIntoPack(workDir, prefix, "bin", p, segs.size, scan.bucketState)
                        }
                        val packFile = packFileOf(workDir, prefix, p)
                        val meta = readValidPackMeta(packFile, pStart, pExpected)
                        if (meta != null) {
                            RandomAccessFile(packFile, "r").use { raf ->
                                raf.seek(meta.entries.first().offset)
                                var rem = meta.totalPayloadBytes
                                while (rem > 0L) {
                                    val r = raf.read(copyBuf, 0, minOf(copyBuf.size.toLong(), rem).toInt())
                                    if (r <= 0) break
                                    bos.write(copyBuf, 0, r)
                                    rem -= r.toLong()
                                }
                            }
                            packFile.delete()
                        } else {
                            for (i in pStart until pEnd) {
                                val segFile = File(workDir, String.format("%s_%05d.bin", prefix, i))
                                segFile.inputStream().use { it.copyTo(bos, 128 * 1024) }
                                segFile.delete()
                                File(workDir, String.format("%s_%05d.done", prefix, i)).delete()
                            }
                        }
                    }
                    bos.flush()
                }
            }
        }

        var completedCleanly = false
        try {
            emitProgress(0L, isMuxing = false)
            if (videoRawDone.exists() && videoRawFile.exists() && videoRawFile.length() > 0L) {
                completedSegs.addAndGet(totalVideoSegs)
                downloadedBytes.addAndGet(videoRawFile.length())
                emitProgress(0L, isMuxing = false)
            } else {
                videoRawDone.delete()
                fetchTrackToContinuousContainer("vseg", videoInitUrl, videoSegments, videoRawFile)
                videoRawDone.writeText("1")
            }

            if (audioRawFile != null && totalAudioSegs > 0) {
                if (audioRawDone.exists() && audioRawFile.exists() && audioRawFile.length() > 0L) {
                    completedSegs.addAndGet(totalAudioSegs)
                    downloadedBytes.addAndGet(audioRawFile.length())
                    emitProgress(0L, isMuxing = false)
                } else {
                    audioRawDone.delete()
                    activeHint.set(tr("正在同步独立音频流...", "Syncing separate audio track..."))
                    emitProgress(0L, isMuxing = false)
                    fetchTrackToContinuousContainer("aseg", audioInitUrl, audioSegments, audioRawFile)
                    audioRawDone.writeText("1")
                }
            }

            // Immediately signal MUXING so DownloadService frees this task's network download slot,
            // then serialize offline disk remuxing so two large files never thrash flash storage simultaneously.
            activeHint.set(tr("正在无损混流封装音视频 MP4...", "Remuxing audio & video into MP4..."))
            emitProgress(0L, isMuxing = true)
            muxPermit.ensureAcquired {
                activeHint.set(tr("分片已下完，等待前序任务封装完写盘...", "Segments ready · queued for disk muxer..."))
                emitProgress(0L, isMuxing = true)
            }
            activeHint.set(tr("正在无损混流封装音视频 MP4...", "Remuxing audio & video into MP4..."))
            emitProgress(0L, isMuxing = true)

            remuxTracksToStandardMp4(
                videoFile = videoRawFile,
                videoIsFmp4 = (videoInitUrl != null),
                audioFile = audioRawFile,
                outputMp4 = partMp4
            )

            publishFinalVideoWithSubtitles(
                context = context,
                stagingFile = partMp4,
                finalTarget = finalTarget,
                completedSegs = totalSegs,
                totalSegs = totalSegs,
                muxPermit = muxPermit,
                subtitleDeferred = subtitleDeferred,
                callback = callback
            )
            if (staleSiblingTs.exists() && finalTarget.extension.equals("mp4", ignoreCase = true)) {
                staleSiblingTs.delete()
            }
            completedCleanly = true
            finalTarget
        } catch (ce: CancellationException) {
            partMp4.delete()
            throw ce
        } catch (t: Throwable) {
            partMp4.delete()
            throw t
        } finally {
            if (completedCleanly) {
                workDir.deleteRecursively()
            }
        }
    }

    private data class ProbedMedia3Track(
        val trackId: Int,
        val format: Format,
        val minPtsUs: Long
    )

    private object NoOpTrackOutput : TrackOutput {
        private val scratch = ByteArray(16 * 1024)
        override fun format(format: Format) {}
        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int
        ): Int {
            val toRead = minOf(length, scratch.size)
            val r = input.read(scratch, 0, toRead)
            if (r == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw EOFException()
            }
            return r
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            data.skipBytes(length)
        }
        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?
        ) {}
    }

    private class BufferedRafDataReader(
        private val raf: RandomAccessFile,
        bufSize: Int = 256 * 1024
    ) : DataReader {
        private val buf = ByteArray(bufSize)
        private var bufStartOffset = 0L
        private var bufPos = 0
        private var bufLen = 0
        private var logicalPos = 0L
        private var rafPos = -1L

        fun seek(newPos: Long) {
            val bufEnd = bufStartOffset + bufLen
            if (bufLen > 0 && newPos >= bufStartOffset && newPos <= bufEnd) {
                bufPos = (newPos - bufStartOffset).toInt()
                logicalPos = newPos
            } else {
                bufPos = 0
                bufLen = 0
                logicalPos = newPos
            }
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length <= 0) return 0
            if (bufPos >= bufLen) {
                if (length >= buf.size) {
                    if (rafPos != logicalPos) {
                        raf.seek(logicalPos)
                    }
                    val direct = raf.read(target, offset, length)
                    if (direct <= 0) return C.RESULT_END_OF_INPUT
                    logicalPos += direct
                    rafPos = logicalPos
                    return direct
                }
                if (rafPos != logicalPos) {
                    raf.seek(logicalPos)
                }
                val filled = raf.read(buf, 0, buf.size)
                if (filled <= 0) return C.RESULT_END_OF_INPUT
                bufStartOffset = logicalPos
                bufPos = 0
                bufLen = filled
                rafPos = logicalPos + filled
            }
            val toCopy = minOf(length, bufLen - bufPos)
            System.arraycopy(buf, bufPos, target, offset, toCopy)
            bufPos += toCopy
            logicalPos += toCopy
            return toCopy
        }
    }

    private data class TrackMuxSpec(
        val sourceTrackId: Int,
        val muxTrackIndex: Int,
        val minPtsUs: Long,
        val isAudioTrack: Boolean,
        val videoMime: String? = null
    )

    private class MuxingTrackOutput(
        private val muxer: MediaMuxer,
        private val muxTrackIndex: Int,
        private val minPtsUs: Long,
        private val isAudioTrack: Boolean,
        private val videoMime: String? = null
    ) : TrackOutput {
        private var pending = ByteArray(512 * 1024)
        private var pendingBuf = ByteBuffer.wrap(pending)
        private var pendingLen = 0
        private val bufferInfo = MediaCodec.BufferInfo()
        private var lastPtsUs = -1L
        private val videoPtsSanitizer = AdtsAacSanitizer.VideoPtsSanitizer()
        private val annexBNormalizer = if (AdtsAacSanitizer.isAnnexBVideoMime(videoMime)) AdtsAacSanitizer.AnnexBNalNormalizer() else null
        private var cachedNormArr: ByteArray? = null
        private var cachedNormBuf: ByteBuffer? = null
        var writtenSamples = 0
            private set

        private fun ensureCapacity(extra: Int) {
            val needed = pendingLen + extra
            if (needed <= pending.size) return
            var newCap = pending.size * 2
            while (newCap < needed) newCap *= 2
            pending = pending.copyOf(newCap)
            pendingBuf = ByteBuffer.wrap(pending)
        }

        override fun format(format: Format) {}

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
                var rawPtsUs = if (timeUs != C.TIME_UNSET) {
                    (timeUs - minPtsUs).coerceAtLeast(0L)
                } else {
                    (lastPtsUs + 33_333L).coerceAtLeast(0L)
                }
                val normalizer = annexBNormalizer
                if (normalizer != null) {
                    val norm = normalizer.normalizeSample(pending, sampleStart, safeSize, mime = videoMime ?: "video/avc")
                    if (norm != null) {
                        val ptsUs = videoPtsSanitizer.sanitize(rawPtsUs)
                        lastPtsUs = videoPtsSanitizer.maxEmittedPtsUs
                        val isKey = ((flags and C.BUFFER_FLAG_KEY_FRAME) != 0) || norm.isKeyframeVcl
                        val muxFlags = if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        val targetBuf = if (norm.bytes === pending) {
                            pendingBuf.clear()
                            pendingBuf
                        } else {
                            var nb = cachedNormBuf
                            if (nb == null || cachedNormArr !== norm.bytes) {
                                cachedNormArr = norm.bytes
                                nb = ByteBuffer.wrap(norm.bytes)
                                cachedNormBuf = nb
                            }
                            nb.clear()
                            nb
                        }
                        bufferInfo.set(norm.offset, norm.length, ptsUs, muxFlags)
                        muxer.writeSampleData(muxTrackIndex, targetBuf, bufferInfo)
                        writtenSamples++
                    }
                } else {
                    val ptsUs = if (isAudioTrack) {
                        if (rawPtsUs <= lastPtsUs) rawPtsUs = lastPtsUs + 1000L
                        lastPtsUs = rawPtsUs
                        rawPtsUs
                    } else {
                        val s = videoPtsSanitizer.sanitize(rawPtsUs)
                        lastPtsUs = videoPtsSanitizer.maxEmittedPtsUs
                        s
                    }
                    val muxFlags = if ((flags and C.BUFFER_FLAG_KEY_FRAME) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    pendingBuf.clear()
                    bufferInfo.set(sampleStart, safeSize, ptsUs, muxFlags)
                    muxer.writeSampleData(muxTrackIndex, pendingBuf, bufferInfo)
                    writtenSamples++
                }
            }

            if (offset > 0 && pendingLen >= offset) {
                System.arraycopy(pending, pendingLen - offset, pending, 0, offset)
                pendingLen = offset
            } else {
                pendingLen = 0
            }
        }
    }

    private fun openSniffedMedia3Extractor(
        reader: BufferedRafDataReader,
        fileLen: Long
    ): Pair<Extractor, DefaultExtractorInput> {
        reader.seek(0L)
        val input = DefaultExtractorInput(reader, 0L, fileLen)
        val candidates = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .createExtractors()
        for (ext in candidates) {
            input.resetPeekPosition()
            val ok = try {
                ext.sniff(input)
            } catch (_: Throwable) {
                false
            }
            if (ok) {
                input.resetPeekPosition()
                return ext to input
            } else {
                try { ext.release() } catch (_: Throwable) {}
            }
        }
        throw IllegalStateException("未识别的流媒体容器格式 ($fileLen bytes)")
    }

    private fun probeMedia3AllTracks(file: File, maxSamplesPerTrack: Int = 24): List<ProbedMedia3Track> {
        if (!file.exists() || file.length() <= 0L) return emptyList()
        var extractor: Extractor? = null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                val reader = BufferedRafDataReader(raf)
                val (ext, initialInput) = openSniffedMedia3Extractor(reader, fileLen)
                extractor = ext

                val formats = LinkedHashMap<Int, Format>()
                val sampleTimesByTrack = HashMap<Int, MutableList<Long>>()
                var tracksEnded = false

                ext.init(object : ExtractorOutput {
                    override fun track(id: Int, type: Int): TrackOutput {
                        return object : TrackOutput {
                            private val scratch = ByteArray(32 * 1024)
                            override fun format(format: Format) {
                                formats[id] = format
                            }
                            override fun sampleData(
                                input: DataReader,
                                length: Int,
                                allowEndOfInput: Boolean,
                                sampleDataPart: Int
                            ): Int {
                                val r = input.read(scratch, 0, minOf(length, scratch.size))
                                if (r == C.RESULT_END_OF_INPUT) {
                                    if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                                    throw EOFException()
                                }
                                return r
                            }
                            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                                data.skipBytes(length)
                            }
                            override fun sampleMetadata(
                                timeUs: Long,
                                flags: Int,
                                size: Int,
                                offset: Int,
                                cryptoData: TrackOutput.CryptoData?
                            ) {
                                if (timeUs != C.TIME_UNSET) {
                                    sampleTimesByTrack.getOrPut(id) { ArrayList() }.add(timeUs)
                                }
                            }
                        }
                    }
                    override fun endTracks() {
                        tracksEnded = true
                    }
                    override fun seekMap(seekMap: SeekMap) {}
                })

                var curInput = initialInput
                val posHolder = PositionHolder()
                var steps = 0
                while (steps < 600) {
                    val res = ext.read(curInput, posHolder)
                    if (res == Extractor.RESULT_SEEK) {
                        reader.seek(posHolder.position)
                        curInput = DefaultExtractorInput(reader, posHolder.position, fileLen)
                    } else if (res == Extractor.RESULT_END_OF_INPUT) {
                        break
                    }
                    if (tracksEnded && formats.isNotEmpty()) {
                        val allCollected = formats.keys.all { tid ->
                            val mime = formats[tid]?.sampleMimeType.orEmpty()
                            (!mime.startsWith("video/") && !mime.startsWith("audio/")) ||
                                (sampleTimesByTrack[tid]?.size ?: 0) >= maxSamplesPerTrack
                        }
                        if (allCollected) break
                    }
                    steps++
                }

                formats.entries.map { (tid, fmt) ->
                    val minPts = sampleTimesByTrack[tid]?.minOrNull() ?: 0L
                    ProbedMedia3Track(tid, fmt, minPts)
                }
            }
        } catch (_: Throwable) {
            emptyList()
        } finally {
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    internal fun buildMuxerMediaFormat(format: Format, isVideo: Boolean): MediaFormat {
        val mime = format.sampleMimeType ?: throw IllegalStateException("缺失轨道编码格式")
        return if (isVideo) {
            val w = if (format.width > 0) format.width else 1280
            val h = if (format.height > 0) format.height else 720
            MediaFormat.createVideoFormat(mime, w, h).apply {
                val fps = if (format.frameRate > 0f) format.frameRate.toInt().coerceIn(1, 240) else 30
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                if (format.bitrate > 0) setInteger(MediaFormat.KEY_BIT_RATE, format.bitrate)
                if (format.rotationDegrees > 0) setInteger(MediaFormat.KEY_ROTATION, format.rotationDegrees)
                format.initializationData.forEachIndexed { idx, raw ->
                    if (raw.isNotEmpty()) {
                        val csd = if (AdtsAacSanitizer.isAnnexBVideoMime(mime)) {
                            AdtsAacSanitizer.normalizeCsdToAnnexB4(raw)
                        } else {
                            raw
                        }
                        if (csd.isNotEmpty()) {
                            setByteBuffer("csd-$idx", ByteBuffer.wrap(csd))
                        }
                    }
                }
            }
        } else {
            val sr = if (format.sampleRate > 0) format.sampleRate else 44100
            val ch = if (format.channelCount > 0) format.channelCount else 2
            MediaFormat.createAudioFormat(mime, sr, ch).apply {
                if (format.bitrate > 0) setInteger(MediaFormat.KEY_BIT_RATE, format.bitrate)
                if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    val csd0 = format.initializationData.firstOrNull()
                    val aot = if (csd0 != null && csd0.isNotEmpty()) {
                        val rawAot = (csd0[0].toInt() and 0xF8) ushr 3
                        if (rawAot == 31 && csd0.size >= 2) {
                            32 + (((csd0[0].toInt() and 0x07) shl 3) or ((csd0[1].toInt() and 0xE0) ushr 5))
                        } else {
                            rawAot
                        }
                    } else 2
                    val profile = when (aot) {
                        5 -> MediaCodecInfo.CodecProfileLevel.AACObjectHE
                        29 -> MediaCodecInfo.CodecProfileLevel.AACObjectHE_PS
                        23 -> MediaCodecInfo.CodecProfileLevel.AACObjectLD
                        39 -> MediaCodecInfo.CodecProfileLevel.AACObjectELD
                        else -> MediaCodecInfo.CodecProfileLevel.AACObjectLC
                    }
                    setInteger(MediaFormat.KEY_AAC_PROFILE, profile)
                }
                format.initializationData.forEachIndexed { idx, raw ->
                    if (raw.isNotEmpty()) {
                        setByteBuffer("csd-$idx", ByteBuffer.wrap(raw))
                    }
                }
            }
        }
    }

    private fun copyMedia3TracksToMuxer(
        sourceFile: File,
        specs: List<TrackMuxSpec>,
        muxer: MediaMuxer
    ): Map<Int, Int> {
        if (specs.isEmpty()) return emptyMap()
        var extractor: Extractor? = null
        return try {
            RandomAccessFile(sourceFile, "r").use { raf ->
                val fileLen = raf.length()
                val reader = BufferedRafDataReader(raf)
                val (ext, initialInput) = openSniffedMedia3Extractor(reader, fileLen)
                extractor = ext
                val outputsByTrackId = HashMap<Int, MuxingTrackOutput>(specs.size)
                for (spec in specs) {
                    outputsByTrackId[spec.sourceTrackId] = MuxingTrackOutput(
                        muxer = muxer,
                        muxTrackIndex = spec.muxTrackIndex,
                        minPtsUs = spec.minPtsUs,
                        isAudioTrack = spec.isAudioTrack,
                        videoMime = spec.videoMime
                    )
                }

                ext.init(object : ExtractorOutput {
                    override fun track(id: Int, type: Int): TrackOutput {
                        return outputsByTrackId[id] ?: NoOpTrackOutput
                    }
                    override fun endTracks() {}
                    override fun seekMap(seekMap: SeekMap) {}
                })

                var curInput = initialInput
                val posHolder = PositionHolder()
                while (true) {
                    val res = ext.read(curInput, posHolder)
                    if (res == Extractor.RESULT_SEEK) {
                        reader.seek(posHolder.position)
                        curInput = DefaultExtractorInput(reader, posHolder.position, fileLen)
                    } else if (res == Extractor.RESULT_END_OF_INPUT) {
                        break
                    }
                }
                outputsByTrackId.mapValues { it.value.writtenSamples }
            }
        } finally {
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    /**
     * In-process Media3 Extractor -> MediaMuxer lossless remuxer.
     * Completely bypasses Android OS `MediaExtractor` (`libmp4extractor.so`), avoiding native
     * `MPEG4Source::fragmentedRead` SIGABRT crashes on Twitter/X GPAC CMAF (`iso6`/`cmf2`) streams!
     */
    private fun remuxTracksToStandardMp4(
        videoFile: File,
        videoIsFmp4: Boolean,
        audioFile: File?,
        outputMp4: File
    ) {
        val videoContainerTracks = probeMedia3AllTracks(videoFile)
        val videoProbed = videoContainerTracks.firstOrNull { it.format.sampleMimeType?.startsWith("video/") == true }
            ?: throw IllegalStateException("视频轨道解析失败 (${videoFile.length()}B)")

        val externalAudioProbed = if (audioFile != null && audioFile.exists() && audioFile.length() > 0L) {
            probeMedia3AllTracks(audioFile).firstOrNull { it.format.sampleMimeType?.startsWith("audio/") == true }
                ?: throw IllegalStateException("独立音频轨道解析失败 (${audioFile.length()}B)")
        } else null

        val audioSourceFile: File?
        val audioProbed: ProbedMedia3Track?
        if (externalAudioProbed != null && audioFile != null) {
            audioSourceFile = audioFile
            audioProbed = externalAudioProbed
        } else {
            val embedded = videoContainerTracks.firstOrNull { it.format.sampleMimeType?.startsWith("audio/") == true }
            audioSourceFile = if (embedded != null) videoFile else null
            audioProbed = embedded
        }

        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val m = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val muxV = m.addTrack(buildMuxerMediaFormat(videoProbed.format, isVideo = true))
            val muxA = if (audioProbed != null) {
                m.addTrack(buildMuxerMediaFormat(audioProbed.format, isVideo = false))
            } else -1

            m.start()
            muxerStarted = true

            val sameContainerAudio = muxA >= 0 && audioProbed != null && audioSourceFile == videoFile
            val vMime = videoProbed.format.sampleMimeType
            val primarySpecs = buildList {
                add(TrackMuxSpec(videoProbed.trackId, muxV, videoProbed.minPtsUs, isAudioTrack = false, videoMime = vMime))
                if (sameContainerAudio) {
                    val ap = audioProbed!!
                    add(TrackMuxSpec(ap.trackId, muxA, ap.minPtsUs, isAudioTrack = true))
                }
            }
            val primaryWritten = copyMedia3TracksToMuxer(videoFile, primarySpecs, m)
            if ((primaryWritten[videoProbed.trackId] ?: 0) <= 0) {
                throw IllegalStateException("未读取到有效视频帧")
            }

            if (!sameContainerAudio && muxA >= 0 && audioProbed != null && audioSourceFile != null) {
                copyMedia3TracksToMuxer(
                    sourceFile = audioSourceFile,
                    specs = listOf(TrackMuxSpec(audioProbed.trackId, muxA, audioProbed.minPtsUs, isAudioTrack = true)),
                    muxer = m
                )
            }

            m.stop()
            muxerStarted = false
            m.release()
            muxer = null
        } finally {
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    private suspend fun downloadHlsSlidingWindowMp4(
        context: Context,
        task: DownloadTask,
        initMapUrl: String?,
        segments: List<HlsSegmentSpec>,
        concurrencyProvider: () -> Int,
        pauseGate: TaskPauseGate?,
        autoRateLimitHeal: Boolean,
        muxPermit: MuxPermitHolder,
        subtitleDeferred: Deferred<List<ResolvedSubtitleTrack>>?,
        callback: ProgressCallback
    ): File = coroutineScope {
        val headers = task.headers
        val totalSegs = segments.size

        val workDir = taskCacheDir(context, task.id)
        if (!workDir.exists()) workDir.mkdirs()
        workDir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".tmp")) f.delete()
        }

        val finalTarget = File(task.targetPath)
        finalTarget.parentFile?.mkdirs()
        val partMp4 = File("${finalTarget.absolutePath}.part")
        val fallbackTs = File(finalTarget.parentFile, "${finalTarget.nameWithoutExtension}.ts.part")
        partMp4.delete()
        fallbackTs.delete()

        val scan = scanExistingPacksAndSegments(workDir, "seg", "ts", totalSegs)
        val packCount = scan.packCount
        val bucketReady = scan.bucketReady
        val bucketState = scan.bucketState

        val completedSegs = AtomicInteger(scan.cachedSegs)
        val downloadedBytes = AtomicLong(scan.cachedBytes)
        val activeHint = AtomicReference("")

        fun emitProgress(netDelta: Long, isMuxing: Boolean = false) {
            val done = completedSegs.get()
            val dl = downloadedBytes.get()
            val estTotal = when {
                done >= totalSegs -> dl
                done >= 3 -> (dl * totalSegs) / done.coerceAtLeast(1)
                else -> task.totalBytes
            }
            callback.onProgress(done, totalSegs, dl, estTotal, netDelta, activeHint.get(), isMuxing)
        }

        emitProgress(0L, isMuxing = false)

        val allDownloaded = CompletableDeferred<Unit>()
        val workQueue = SegmentWorkQueue(scan.missingIndices, allDownloaded)
        val coordinator = RateLimitCoordinator(
            userConcurrencyProvider = concurrencyProvider,
            onCooldownHint = { hint ->
                activeHint.set(hint)
                emitProgress(0L, isMuxing = false)
            }
        )
        val keyCache = ConcurrentHashMap<String, ByteArray>()

        var completedCleanly = false
        try {
            val firstSeg = segments.first()
            val initMapBytes: ByteArray? = if (initMapUrl != null) {
                fetchBytesWithRetry(
                    url = initMapUrl,
                    headers = headers,
                    allowRateLimitThrow = false,
                    byteRangeOffset = firstSeg.initMapByteRangeOffset,
                    byteRangeLength = firstSeg.initMapByteRangeLength
                )
            } else null

            runSegmentWorkers(
                totalSegments = totalSegs,
                workQueue = workQueue,
                doneSignal = allDownloaded,
                coordinator = coordinator,
                pauseGate = pauseGate,
                autoRateLimitHeal = autoRateLimitHeal,
                fetchAndTransform = { idx ->
                    fetchValidatedSegmentPayload(
                        spec = segments[idx],
                        headers = headers,
                        keyCache = keyCache,
                        isFmp4 = (initMapBytes != null),
                        isAudioOnly = false,
                        allowRateLimitThrow = true
                    )
                },
                onSegmentReady = { idx, validated ->
                    val writtenLen = persistValidatedSegmentToBucket(
                        workDir = workDir,
                        prefix = "seg",
                        segExt = "ts",
                        idx = idx,
                        totalSegs = totalSegs,
                        initPrefixBytes = initMapBytes,
                        validated = validated,
                        bucketReady = bucketReady,
                        bucketState = bucketState
                    )
                    completedSegs.incrementAndGet()
                    downloadedBytes.addAndGet(writtenLen.toLong())
                    emitProgress(writtenLen.toLong(), isMuxing = false)
                }
            )

            // Phase 2: All 64-segment packs are ready! Immediately report isMuxing=true so DownloadService
            // hands off our network download slot to the next queued task, then acquire the single-writer
            // disk mux permit so multiple multi-GB videos never thrash UFS storage at the same time.
            activeHint.set(tr("分卷已全部就绪，正在按卷高速合成 MP4...", "Muxing packed segments into MP4..."))
            emitProgress(0L, isMuxing = true)
            muxPermit.ensureAcquired {
                activeHint.set(tr("分片已下完，等待前序任务封装完写盘...", "Segments ready · queued for disk muxer..."))
                emitProgress(0L, isMuxing = true)
            }
            activeHint.set(tr("分卷已全部就绪，正在按卷高速合成 MP4...", "Muxing packed segments into MP4..."))
            emitProgress(0L, isMuxing = true)

            val resultFile = withContext(Dispatchers.IO) {
                val muxSession = InProcessTsMuxSession(partMp4)
                var useFallbackTs = false
                var fallbackOut: BufferedOutputStream? = null
                val ptsScratch = ByteArray(64 * 1024)
                val copyBuf = ByteArray(256 * 1024)
                val cleanFormatProbeIdx = if (initMapBytes == null) {
                    InProcessTsMuxSession.findCleanFormatProbeIndex(segments)
                } else -1

                fun readPtsFromRaf(raf: RandomAccessFile, offset: Long, length: Int): MpegTsSanitizer.SegmentFirstPts {
                    if (initMapBytes != null) return MpegTsSanitizer.SegmentFirstPts(null, null)
                    val toRead = minOf(length, ptsScratch.size)
                    if (toRead <= 0) return MpegTsSanitizer.SegmentFirstPts(null, null)
                    raf.seek(offset)
                    var total = 0
                    while (total < toRead) {
                        val r = raf.read(ptsScratch, total, toRead - total)
                        if (r <= 0) break
                        total += r
                    }
                    return MpegTsSanitizer.extractFirstPtsUs(ptsScratch, 0, total)
                }

                suspend fun rescueAndMuxSingleSegment(
                    segIdx: Int,
                    isFirstOverall: Boolean
                ): InProcessTsMuxSession.Outcome {
                    val spec = segments[segIdx]
                    activeHint.set(tr("分片 #$segIdx 损坏，正在定点重拉补救...", "Repairing segment #$segIdx..."))
                    emitProgress(0L, isMuxing = true)
                    val rescueFile = File(workDir, "rescue_$segIdx.ts")
                    return try {
                        val validated = fetchValidatedSegmentPayload(
                            spec = spec,
                            headers = headers,
                            keyCache = keyCache,
                            isFmp4 = (initMapBytes != null),
                            isAudioOnly = false,
                            allowRateLimitThrow = false
                        )
                        FileOutputStream(rescueFile).use { fos ->
                            if (initMapBytes != null) fos.write(initMapBytes)
                            fos.write(validated.rawBytes, validated.offset, validated.length)
                        }
                        val ptsInfo = if (initMapBytes != null) {
                            MpegTsSanitizer.SegmentFirstPts(null, null)
                        } else {
                            MpegTsSanitizer.extractFirstPtsUs(
                                validated.rawBytes,
                                validated.offset,
                                validated.offset + validated.length
                            )
                        }
                        muxSession.muxFile(
                            file = rescueFile,
                            firstVideoPtsUs = ptsInfo.firstVideoPtsUs,
                            firstAudioPtsUs = ptsInfo.firstAudioPtsUs,
                            expectedDurationUs = spec.durationUs,
                            forceDiscontinuity = spec.discontinuity,
                            isFirstOverall = isFirstOverall
                        )
                    } catch (_: Throwable) {
                        InProcessTsMuxSession.Outcome.CORRUPT_OR_EMPTY
                    } finally {
                        rescueFile.delete()
                    }
                }

                try {
                    for (p in 0 until packCount) {
                        ensureActive()
                        val pStart = p * PACK_SIZE
                        val pEnd = minOf(totalSegs, pStart + PACK_SIZE)
                        val pExpected = pEnd - pStart
                        if (bucketState.get(p) != 2) {
                            compactBucketIntoPack(workDir, "seg", "ts", p, totalSegs, bucketState)
                        }
                        val packFile = packFileOf(workDir, "seg", p)
                        val meta = readValidPackMeta(packFile, pStart, pExpected)

                        if (meta != null) {
                            RandomAccessFile(packFile, "r").use { raf ->
                                if (!useFallbackTs) {
                                    if (p == 0 && !muxSession.muxerStarted && cleanFormatProbeIdx in pStart until pEnd) {
                                        val cleanEntry = meta.entries[cleanFormatProbeIdx - pStart]
                                        muxSession.probeAndLockPrimaryFormats(raf, cleanEntry.offset, cleanEntry.length.toLong())
                                    }

                                    val subRuns = if (initMapBytes != null) {
                                        meta.entries.map { e ->
                                            val sp = segments[e.segIdx]
                                            InProcessTsMuxSession.PackSubRun(
                                                firstSegIdx = e.segIdx,
                                                lastSegIdx = e.segIdx,
                                                startOffset = e.offset,
                                                byteLength = e.length.toLong(),
                                                expectedDurationUs = sp.durationUs,
                                                firstPts = MpegTsSanitizer.SegmentFirstPts(null, null),
                                                forceDiscontinuity = sp.discontinuity
                                            )
                                        }
                                    } else {
                                        InProcessTsMuxSession.planPackSubRuns(meta.entries, segments) { entry ->
                                            readPtsFromRaf(raf, entry.offset, entry.length)
                                        }
                                    }

                                    for (subRun in subRuns) {
                                        ensureActive()
                                        val outcome = muxSession.muxRafRange(
                                            raf = raf,
                                            startOffset = subRun.startOffset,
                                            byteLength = subRun.byteLength,
                                            firstVideoPtsUs = subRun.firstPts.firstVideoPtsUs,
                                            firstAudioPtsUs = subRun.firstPts.firstAudioPtsUs,
                                            expectedDurationUs = subRun.expectedDurationUs,
                                            forceDiscontinuity = subRun.forceDiscontinuity,
                                            isFirstOverall = (subRun.firstSegIdx == 0 && !muxSession.muxerStarted)
                                        )

                                        if (outcome == InProcessTsMuxSession.Outcome.INIT_MUXER_FAILED && !muxSession.muxerStarted) {
                                            val rescued = if (subRun.firstSegIdx == subRun.lastSegIdx) {
                                                rescueAndMuxSingleSegment(subRun.firstSegIdx, isFirstOverall = true)
                                            } else {
                                                outcome
                                            }
                                            if (rescued == InProcessTsMuxSession.Outcome.INIT_MUXER_FAILED && !muxSession.muxerStarted) {
                                                useFallbackTs = true
                                                muxSession.abortAndDelete()
                                                fallbackOut = BufferedOutputStream(FileOutputStream(fallbackTs), 256 * 1024)
                                                break
                                            }
                                        } else if (outcome == InProcessTsMuxSession.Outcome.CORRUPT_OR_EMPTY) {
                                            if (subRun.firstSegIdx == subRun.lastSegIdx) {
                                                val rescued = rescueAndMuxSingleSegment(subRun.firstSegIdx, !muxSession.muxerStarted)
                                                if (rescued == InProcessTsMuxSession.Outcome.INIT_MUXER_FAILED && !muxSession.muxerStarted) {
                                                    useFallbackTs = true
                                                    muxSession.abortAndDelete()
                                                    fallbackOut = BufferedOutputStream(FileOutputStream(fallbackTs), 256 * 1024)
                                                    break
                                                } else if (rescued != InProcessTsMuxSession.Outcome.OK) {
                                                    muxSession.advanceOnBrokenSegment(subRun.expectedDurationUs)
                                                }
                                            } else {
                                                // Isolate the exact bad segment inside this multi-segment subRun without losing valid neighbors
                                                for (segIdx in subRun.firstSegIdx..subRun.lastSegIdx) {
                                                    ensureActive()
                                                    val e = meta.entries[segIdx - pStart]
                                                    val sp = segments[segIdx]
                                                    val pts = readPtsFromRaf(raf, e.offset, e.length)
                                                    var segOut = muxSession.muxRafRange(
                                                        raf = raf,
                                                        startOffset = e.offset,
                                                        byteLength = e.length.toLong(),
                                                        firstVideoPtsUs = pts.firstVideoPtsUs,
                                                        firstAudioPtsUs = pts.firstAudioPtsUs,
                                                        expectedDurationUs = sp.durationUs,
                                                        forceDiscontinuity = sp.discontinuity,
                                                        isFirstOverall = (segIdx == 0 && !muxSession.muxerStarted)
                                                    )
                                                    if (segOut != InProcessTsMuxSession.Outcome.OK) {
                                                        segOut = rescueAndMuxSingleSegment(segIdx, segIdx == 0 && !muxSession.muxerStarted)
                                                    }
                                                    if (segOut == InProcessTsMuxSession.Outcome.INIT_MUXER_FAILED && !muxSession.muxerStarted) {
                                                        useFallbackTs = true
                                                        muxSession.abortAndDelete()
                                                        fallbackOut = BufferedOutputStream(FileOutputStream(fallbackTs), 256 * 1024)
                                                        break
                                                    } else if (segOut == InProcessTsMuxSession.Outcome.CORRUPT_OR_EMPTY) {
                                                        muxSession.advanceOnBrokenSegment(sp.durationUs)
                                                    }
                                                }
                                                if (useFallbackTs) break
                                            }
                                        }
                                    }

                                    // Never delete Pack #0 before MediaMuxer has started or fallbackTs has copied Pack #0!
                                    if (!useFallbackTs && p == 0 && !muxSession.muxerStarted) {
                                        useFallbackTs = true
                                        muxSession.abortAndDelete()
                                        fallbackOut = BufferedOutputStream(FileOutputStream(fallbackTs), 256 * 1024)
                                    }
                                }

                                if (useFallbackTs) {
                                    raf.seek(meta.entries.first().offset)
                                    var rem = meta.totalPayloadBytes
                                    while (rem > 0L) {
                                        val r = raf.read(copyBuf, 0, minOf(copyBuf.size.toLong(), rem).toInt())
                                        if (r <= 0) break
                                        fallbackOut!!.write(copyBuf, 0, r)
                                        rem -= r.toLong()
                                    }
                                }
                            }
                            if (shouldDeletePacksProgressivelyDuringMux(workDir, downloadedBytes.get())) {
                                packFile.delete()
                            }
                        } else {
                            if (!useFallbackTs && p == 0 && !muxSession.muxerStarted && cleanFormatProbeIdx in pStart until pEnd) {
                                val probeSegFile = File(workDir, String.format("seg_%05d.ts", cleanFormatProbeIdx))
                                if (probeSegFile.exists() && probeSegFile.length() > 0L) {
                                    RandomAccessFile(probeSegFile, "r").use { praf ->
                                        muxSession.probeAndLockPrimaryFormats(praf, 0L, praf.length())
                                    }
                                }
                            }
                            for (idx in pStart until pEnd) {
                                ensureActive()
                                val spec = segments[idx]
                                val segFile = File(workDir, String.format("seg_%05d.ts", idx))
                                if (!segFile.exists() || segFile.length() <= 0L) {
                                    File(workDir, String.format("seg_%05d.done", idx)).delete()
                                    val rescued = rescueAndMuxSingleSegment(idx, idx == 0 && !muxSession.muxerStarted)
                                    if (rescued == InProcessTsMuxSession.Outcome.CORRUPT_OR_EMPTY && idx > 0) {
                                        muxSession.advanceOnBrokenSegment(spec.durationUs)
                                        continue
                                    } else if (rescued != InProcessTsMuxSession.Outcome.OK) {
                                        throw IllegalStateException("分片 #$idx 缓存缺失，请点继续补齐")
                                    }
                                    continue
                                }

                                if (!useFallbackTs) {
                                    val ptsInfo = if (initMapBytes != null) {
                                        MpegTsSanitizer.SegmentFirstPts(null, null)
                                    } else {
                                        var readTotal = 0
                                        segFile.inputStream().use { ins ->
                                            while (readTotal < ptsScratch.size) {
                                                val r = ins.read(ptsScratch, readTotal, ptsScratch.size - readTotal)
                                                if (r <= 0) break
                                                readTotal += r
                                            }
                                        }
                                        MpegTsSanitizer.extractFirstPtsUs(ptsScratch, 0, readTotal)
                                    }
                                    var outcome = muxSession.muxFile(
                                        file = segFile,
                                        firstVideoPtsUs = ptsInfo.firstVideoPtsUs,
                                        firstAudioPtsUs = ptsInfo.firstAudioPtsUs,
                                        expectedDurationUs = spec.durationUs,
                                        forceDiscontinuity = spec.discontinuity,
                                        isFirstOverall = (idx == 0 && !muxSession.muxerStarted)
                                    )
                                    if (outcome != InProcessTsMuxSession.Outcome.OK) {
                                        outcome = rescueAndMuxSingleSegment(idx, idx == 0 && !muxSession.muxerStarted)
                                    }
                                    if (outcome == InProcessTsMuxSession.Outcome.INIT_MUXER_FAILED && !muxSession.muxerStarted) {
                                        useFallbackTs = true
                                        muxSession.abortAndDelete()
                                        fallbackOut = BufferedOutputStream(FileOutputStream(fallbackTs), 256 * 1024)
                                    } else if (outcome == InProcessTsMuxSession.Outcome.CORRUPT_OR_EMPTY) {
                                        muxSession.advanceOnBrokenSegment(spec.durationUs)
                                    }
                                }
                                if (useFallbackTs) {
                                    segFile.inputStream().use { input ->
                                        input.copyTo(fallbackOut!!, 128 * 1024)
                                    }
                                }
                                if (shouldDeletePacksProgressivelyDuringMux(workDir, downloadedBytes.get())) {
                                    segFile.delete()
                                    File(workDir, String.format("seg_%05d.done", idx)).delete()
                                }
                            }
                        }

                        val muxPct = ((pEnd) * 100) / totalSegs
                        activeHint.set(tr("正在按卷高速封装 MP4 ($muxPct%)...", "Muxing MP4 ($muxPct%)..."))
                        emitProgress(0L, isMuxing = true)
                    }

                    val out = if (useFallbackTs) {
                        fallbackOut?.flush()
                        fallbackOut?.close()
                        fallbackOut = null
                        val finalTs = File(finalTarget.parentFile, "${finalTarget.nameWithoutExtension}.ts")
                        publishFinalVideoWithSubtitles(
                            context = context,
                            stagingFile = fallbackTs,
                            finalTarget = finalTs,
                            completedSegs = totalSegs,
                            totalSegs = totalSegs,
                            muxPermit = muxPermit,
                            subtitleDeferred = subtitleDeferred,
                            callback = callback
                        )
                    } else {
                        muxSession.stopAndRelease()
                        publishFinalVideoWithSubtitles(
                            context = context,
                            stagingFile = partMp4,
                            finalTarget = finalTarget,
                            completedSegs = totalSegs,
                            totalSegs = totalSegs,
                            muxPermit = muxPermit,
                            subtitleDeferred = subtitleDeferred,
                            callback = callback
                        )
                    }
                    completedCleanly = true
                    out
                } catch (t: Throwable) {
                    try { fallbackOut?.close() } catch (_: Exception) {}
                    muxSession.safeClose()
                    throw t
                }
            }
            resultFile
        } catch (ce: CancellationException) {
            partMp4.delete()
            fallbackTs.delete()
            throw ce
        } catch (t: Throwable) {
            partMp4.delete()
            fallbackTs.delete()
            throw t
        } finally {
            if (completedCleanly) {
                workDir.deleteRecursively()
            }
        }
    }

    /**
     * Stream-Direct Mux Mode ("流式直写封装"):
     * Bounded sliding-window fetch + simultaneous MediaMuxer write + immediate memory release.
     * Uses SegmentWorkQueue(windowSize = 48) instead of pre-claim Semaphore(48) so low-index
     * rate-limited segments can NEVER be deadlocked by out-of-order higher segments.
     */
    private suspend fun downloadHlsStreamDirectMp4(
        context: Context,
        task: DownloadTask,
        initMapUrl: String?,
        segments: List<HlsSegmentSpec>,
        concurrencyProvider: () -> Int,
        pauseGate: TaskPauseGate?,
        autoRateLimitHeal: Boolean,
        muxPermit: MuxPermitHolder,
        subtitleDeferred: Deferred<List<ResolvedSubtitleTrack>>?,
        callback: ProgressCallback
    ): File = coroutineScope {
        val headers = task.headers
        val totalSegs = segments.size
        val workDir = taskCacheDir(context, task.id)
        if (!workDir.exists()) workDir.mkdirs()

        val finalTarget = File(task.targetPath)
        finalTarget.parentFile?.mkdirs()
        val partMp4 = File("${finalTarget.absolutePath}.part")
        val fallbackTs = File(finalTarget.parentFile, "${finalTarget.nameWithoutExtension}.ts.part")
        partMp4.delete()
        fallbackTs.delete()

        val allDownloaded = CompletableDeferred<Unit>()
        val readyWaiters = arrayOfNulls<CompletableDeferred<ReadySegment>>(totalSegs).also { arr ->
            for (i in 0 until totalSegs) arr[i] = CompletableDeferred()
        }
        val workQueue = SegmentWorkQueue((0 until totalSegs).toList(), allDownloaded, windowSize = STREAM_WINDOW_SEGMENTS)
        val activeHint = AtomicReference("")
        val downloadedBytes = AtomicLong(0L)
        val muxedCount = AtomicInteger(0)

        fun emitStreamProgress(netDelta: Long) {
            val done = muxedCount.get()
            val dl = downloadedBytes.get()
            val estTotal = if (done >= 3) (dl * totalSegs) / done.coerceAtLeast(1) else task.totalBytes
            callback.onProgress(done, totalSegs, dl, estTotal, netDelta, activeHint.get(), false)
        }

        val coordinator = RateLimitCoordinator(
            userConcurrencyProvider = concurrencyProvider,
            onCooldownHint = { hint ->
                activeHint.set(hint)
                emitStreamProgress(0L)
            }
        )
        val keyCache = ConcurrentHashMap<String, ByteArray>()

        var completedCleanly = false
        try {
            val firstSeg = segments.first()
            val initMapBytes: ByteArray? = if (initMapUrl != null) {
                fetchBytesWithRetry(
                    url = initMapUrl,
                    headers = headers,
                    allowRateLimitThrow = false,
                    byteRangeOffset = firstSeg.initMapByteRangeOffset,
                    byteRangeLength = firstSeg.initMapByteRangeLength
                )
            } else null

            val workerJob = async(Dispatchers.IO) {
                runSegmentWorkers(
                    totalSegments = totalSegs,
                    workQueue = workQueue,
                    doneSignal = allDownloaded,
                    coordinator = coordinator,
                    pauseGate = pauseGate,
                    autoRateLimitHeal = autoRateLimitHeal,
                    fetchAndTransform = { idx ->
                        val spec = segments[idx]
                        val validated = fetchValidatedSegmentPayload(
                            spec = spec,
                            headers = headers,
                            keyCache = keyCache,
                            isFmp4 = (initMapBytes != null),
                            isAudioOnly = false,
                            allowRateLimitThrow = true
                        )
                        val payloadBytes: ByteArray
                        val payloadOffset: Int
                        val payloadLen: Int
                        val ptsInfo: MpegTsSanitizer.SegmentFirstPts
                        if (initMapBytes != null) {
                            val combined = ByteArray(initMapBytes.size + validated.length)
                            System.arraycopy(initMapBytes, 0, combined, 0, initMapBytes.size)
                            System.arraycopy(validated.rawBytes, validated.offset, combined, initMapBytes.size, validated.length)
                            payloadBytes = combined
                            payloadOffset = 0
                            payloadLen = combined.size
                            ptsInfo = MpegTsSanitizer.SegmentFirstPts(null, null)
                        } else {
                            payloadBytes = validated.rawBytes
                            payloadOffset = validated.offset
                            payloadLen = validated.length
                            ptsInfo = MpegTsSanitizer.extractFirstPtsUs(
                                validated.rawBytes,
                                validated.offset,
                                validated.offset + validated.length
                            )
                        }
                        ReadySegment(
                            rawBytes = payloadBytes,
                            offset = payloadOffset,
                            byteLen = payloadLen,
                            firstVideoPtsUs = ptsInfo.firstVideoPtsUs,
                            firstAudioPtsUs = ptsInfo.firstAudioPtsUs,
                            spec = spec
                        ) to validated.length
                    },
                    onSegmentReady = { idx, (readySeg, netLen) ->
                        downloadedBytes.addAndGet(netLen.toLong())
                        emitStreamProgress(netLen.toLong())
                        readyWaiters[idx]?.complete(readySeg)
                    },
                    onFatalError = { idx, err ->
                        readyWaiters[idx]?.completeExceptionally(err)
                    }
                )
            }

            val muxJob = async(Dispatchers.IO) {
                val muxSession = InProcessTsMuxSession(partMp4)
                var useFallbackTs = false
                var fallbackOut: BufferedOutputStream? = null
                val batch = ArrayList<ReadySegment>(64)
                val cleanFormatProbeIdx = if (initMapBytes == null) {
                    InProcessTsMuxSession.findCleanFormatProbeIndex(segments)
                } else -1

                try {
                    var idx = 0
                    while (idx < totalSegs) {
                        ensureActive()
                        batch.clear()
                        if (idx == 0 && cleanFormatProbeIdx in 1 until minOf(totalSegs, STREAM_WINDOW_SEGMENTS)) {
                            val cleanSeg = try {
                                readyWaiters[cleanFormatProbeIdx]?.await()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                null
                            }
                            if (cleanSeg != null) {
                                muxSession.probeAndLockPrimaryFormatsFromBytes(
                                    cleanSeg.rawBytes,
                                    cleanSeg.offset,
                                    cleanSeg.byteLen
                                )
                            }
                        }
                        val firstSeg = readyWaiters[idx]!!.await()
                        readyWaiters[idx] = null
                        batch.add(firstSeg)

                        if (idx == 0 && totalSegs > 1 && readyWaiters[1]?.isCompleted == false) {
                            withTimeoutOrNull(150L) { readyWaiters[1]?.await() }
                        }

                        val batchFirstFv = firstSeg.firstVideoPtsUs ?: firstSeg.firstAudioPtsUs
                        if (!useFallbackTs && initMapBytes == null && !firstSeg.spec.discontinuity && batchFirstFv != null) {
                            var prevFv: Long = batchFirstFv
                            var look = idx + 1
                            while (look < totalSegs && batch.size < STREAM_WINDOW_SEGMENTS) {
                                val def = readyWaiters[look] ?: break
                                if (!def.isCompleted) break
                                val cand = try {
                                    def.getCompleted()
                                } catch (_: Throwable) {
                                    break
                                }
                                val nextFv = cand.firstVideoPtsUs ?: cand.firstAudioPtsUs
                                if (cand.spec.discontinuity || nextFv == null) break
                                val stepDelta = InProcessTsMuxSession.unwrapPtsDeltaUs(prevFv, nextFv)
                                if (stepDelta < -2_000_000L || stepDelta > 30_000_000L) break
                                readyWaiters[look] = null
                                batch.add(cand)
                                prevFv = nextFv
                                look++
                            }
                        }

                        val batchStartIdx = idx
                        val batchCount = batch.size
                        try {
                            if (!useFallbackTs) {
                                val slices = batch.map {
                                    InProcessTsMuxSession.ByteSlice(it.rawBytes, it.offset, it.byteLen)
                                }
                                val batchDurationUs = batch.sumOf { it.spec.durationUs }
                                val outcome = muxSession.muxMemorySlices(
                                    slices = slices,
                                    firstVideoPtsUs = firstSeg.firstVideoPtsUs,
                                    firstAudioPtsUs = firstSeg.firstAudioPtsUs,
                                    expectedDurationUs = batchDurationUs,
                                    forceDiscontinuity = firstSeg.spec.discontinuity,
                                    isFirstOverall = (batchStartIdx == 0 && !muxSession.muxerStarted)
                                )
                                if (outcome == InProcessTsMuxSession.Outcome.INIT_MUXER_FAILED && !muxSession.muxerStarted) {
                                    useFallbackTs = true
                                    muxSession.abortAndDelete()
                                    fallbackOut = BufferedOutputStream(FileOutputStream(fallbackTs), 256 * 1024)
                                } else if (outcome == InProcessTsMuxSession.Outcome.CORRUPT_OR_EMPTY) {
                                    if (batchCount == 1) {
                                        muxSession.advanceOnBrokenSegment(firstSeg.spec.durationUs)
                                    } else {
                                        for (bPos in 0 until batchCount) {
                                            val s = batch[bPos]
                                            val curSegIdx = batchStartIdx + bPos
                                            val singleOut = muxSession.muxMemorySlices(
                                                slices = listOf(InProcessTsMuxSession.ByteSlice(s.rawBytes, s.offset, s.byteLen)),
                                                firstVideoPtsUs = s.firstVideoPtsUs,
                                                firstAudioPtsUs = s.firstAudioPtsUs,
                                                expectedDurationUs = s.spec.durationUs,
                                                forceDiscontinuity = s.spec.discontinuity,
                                                isFirstOverall = (curSegIdx == 0 && !muxSession.muxerStarted)
                                            )
                                            if (singleOut == InProcessTsMuxSession.Outcome.INIT_MUXER_FAILED && !muxSession.muxerStarted) {
                                                useFallbackTs = true
                                                muxSession.abortAndDelete()
                                                fallbackOut = BufferedOutputStream(FileOutputStream(fallbackTs), 256 * 1024)
                                                break
                                            } else if (singleOut == InProcessTsMuxSession.Outcome.CORRUPT_OR_EMPTY) {
                                                muxSession.advanceOnBrokenSegment(s.spec.durationUs)
                                            }
                                        }
                                    }
                                }
                            }
                            if (useFallbackTs) {
                                for (s in batch) {
                                    fallbackOut!!.write(s.rawBytes, s.offset, s.byteLen)
                                }
                            }
                        } finally {
                            batch.clear()
                            workQueue.advanceConsumer(batchStartIdx + batchCount)
                        }
                        idx += batchCount
                        muxedCount.addAndGet(batchCount)
                        emitStreamProgress(0L)
                    }

                    val out = if (useFallbackTs) {
                        fallbackOut?.flush()
                        fallbackOut?.close()
                        fallbackOut = null
                        val finalTs = File(finalTarget.parentFile, "${finalTarget.nameWithoutExtension}.ts")
                        publishFinalVideoWithSubtitles(
                            context = context,
                            stagingFile = fallbackTs,
                            finalTarget = finalTs,
                            completedSegs = totalSegs,
                            totalSegs = totalSegs,
                            muxPermit = muxPermit,
                            subtitleDeferred = subtitleDeferred,
                            callback = callback
                        )
                    } else {
                        muxSession.stopAndRelease()
                        publishFinalVideoWithSubtitles(
                            context = context,
                            stagingFile = partMp4,
                            finalTarget = finalTarget,
                            completedSegs = totalSegs,
                            totalSegs = totalSegs,
                            muxPermit = muxPermit,
                            subtitleDeferred = subtitleDeferred,
                            callback = callback
                        )
                    }
                    completedCleanly = true
                    out
                } catch (t: Throwable) {
                    try { fallbackOut?.close() } catch (_: Exception) {}
                    muxSession.safeClose()
                    throw t
                }
            }

            workerJob.await()
            muxJob.await()
        } catch (ce: CancellationException) {
            partMp4.delete()
            fallbackTs.delete()
            workDir.deleteRecursively()
            throw ce
        } catch (t: Throwable) {
            partMp4.delete()
            fallbackTs.delete()
            workDir.deleteRecursively()
            throw t
        } finally {
            if (completedCleanly) {
                workDir.deleteRecursively()
            }
        }
    }

    private suspend fun downloadDirectFile(
        context: Context,
        task: DownloadTask,
        pauseGate: TaskPauseGate?,
        autoRateLimitHeal: Boolean,
        muxPermit: MuxPermitHolder,
        subtitleDeferred: Deferred<List<ResolvedSubtitleTrack>>?,
        callback: ProgressCallback
    ): File = withContext(Dispatchers.IO) {
        val target = File(task.targetPath)
        target.parentFile?.mkdirs()
        val part = File("${target.absolutePath}.part")
        val cooldownWaits = longArrayOf(5_000L, 15_000L, 30_000L)
        var round = 0
        val cleanUrl = HlsSniffer.sanitizeLegacyStreamUrl(task.sourceUrl)

        while (true) {
            currentCoroutineContext().ensureActive()
            pauseGate?.awaitIfPaused()
            val existing = if (part.exists()) part.length() else 0L
            var resumedFromPauseInThisStream = false
            var restartFromZeroOn416 = false
            try {
                val reqBuilder = Request.Builder().url(cleanUrl).get()
                HttpClients.applyHeaders(reqBuilder, task.headers, cleanUrl)
                if (existing > 0L) {
                    reqBuilder.header("Range", "bytes=$existing-")
                }

                HttpClients.shared.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 416 && existing > 0L) {
                        val cr = resp.header("Content-Range").orEmpty()
                        val remoteTotal = cr.substringAfter('/', "").trim().toLongOrNull()
                        if (remoteTotal != null && remoteTotal == existing) {
                            return@use
                        }
                        part.delete()
                        restartFromZeroOn416 = true
                        return@use
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()
                        val retryMs = retrySec?.coerceIn(1L, 30L)?.times(1000L)
                        throw HttpStatusException(resp.code, retryMs, "HTTP ${resp.code}")
                    }
                    val contentType = resp.header("Content-Type")?.lowercase().orEmpty()
                    if (contentType.startsWith("text/html") || contentType.contains("application/xhtml")) {
                        throw HttpStatusException(403, 5_000L, "直链返回防盗链网页而非视频数据")
                    }
                    val append = resp.code == 206 && existing > 0L
                    val contentLen = resp.body?.contentLength() ?: -1L
                    val total = if (contentLen > 0L) {
                        if (append) existing + contentLen else contentLen
                    } else task.totalBytes

                    var written = if (append) existing else 0L
                    val body = resp.body ?: throw IllegalStateException("空响应体")
                    FileOutputStream(part, append).use { fos ->
                        val buf = ByteArray(128 * 1024)
                        val ins = body.byteStream()
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (pauseGate?.isPaused == true) {
                                fos.flush()
                                pauseGate.awaitIfPaused()
                                resumedFromPauseInThisStream = true
                            }
                            val r = ins.read(buf)
                            if (r < 0) break
                            fos.write(buf, 0, r)
                            written += r
                            round = 0
                            resumedFromPauseInThisStream = false
                            callback.onProgress(0, 0, written, total, r.toLong(), "")
                        }
                        fos.flush()
                    }
                }
                if (restartFromZeroOn416) {
                    continue
                }
                break
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val afterLen = if (part.exists()) part.length() else 0L
                if (resumedFromPauseInThisStream && afterLen > 0L) {
                    continue
                }
                val isRateLimit = t is HttpStatusException && (t.code == 403 || t.code == 429 || t.code == 503)
                if (autoRateLimitHeal && round < cooldownWaits.size && (isRateLimit || afterLen > 0L)) {
                    val baseWait = cooldownWaits[round]
                    val waitMs = if (t is HttpStatusException && t.retryAfterMs != null) {
                        maxOf(baseWait, t.retryAfterMs)
                    } else baseWait
                    round++
                    var remain = waitMs
                    while (remain > 0L) {
                        currentCoroutineContext().ensureActive()
                        pauseGate?.awaitIfPaused()
                        val sec = ((remain + 999L) / 1000L).coerceAtLeast(1L)
                        callback.onProgress(0, 0, afterLen, task.totalBytes, 0L, tr("连接受限，${sec}秒后断点续传 (${round}/3)...", "Throttled, resuming in ${sec}s (${round}/3)..."))
                        val step = minOf(500L, remain)
                        delay(step)
                        remain -= step
                    }
                    continue
                }
                throw t
            }
        }
        publishFinalVideoWithSubtitles(
            context = context,
            stagingFile = part,
            finalTarget = target,
            completedSegs = 0,
            totalSegs = 0,
            muxPermit = muxPermit,
            subtitleDeferred = subtitleDeferred,
            callback = callback
        )
    }

    internal fun pickBestVariantAndAudioUrl(masterUrl: String, text: String): Pair<String, String?> {
        val parsed = HlsSniffer.parseMasterPlaylist(masterUrl, text)
        val best = parsed.variants.firstOrNull() ?: return masterUrl to null
        return best.url to best.audioUrl
    }

    internal fun parseMediaPlaylist(playlistUrl: String, text: String): Pair<String?, List<HlsSegmentSpec>> {
        var initMapUrl: String? = null
        var initMapRangeOffset: Long? = null
        var initMapRangeLength: Long? = null
        var mediaSeq = 0L
        var curKeyUri: String? = null
        var curKeyIv: ByteArray? = null
        var curDurUs = 4_000_000L
        var pendingDiscontinuity = false
        var pendingByteRangeLength: Long? = null
        var pendingByteRangeExplicitOffset: Long? = null
        val nextImplicitByteRangeOffsetByUrl = HashMap<String, Long>()
        val list = ArrayList<HlsSegmentSpec>()

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true) -> {
                    mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                    val uri = ATTR_URI_REGEX.find(line)?.groupValues?.get(1)
                    if (!uri.isNullOrBlank()) {
                        initMapUrl = HlsSniffer.resolveUrl(playlistUrl, uri)
                        val brMatch = ATTR_BYTERANGE_QUOTED_REGEX.find(line)
                        val brLen = brMatch?.groupValues?.getOrNull(1)?.toLongOrNull()
                        val brOff = brMatch?.groupValues?.getOrNull(2)?.takeIf { it.isNotEmpty() }?.toLongOrNull()
                        if (brLen != null && brLen > 0L) {
                            initMapRangeLength = brLen
                            initMapRangeOffset = brOff ?: 0L
                        } else {
                            initMapRangeLength = null
                            initMapRangeOffset = null
                        }
                    }
                }
                line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                    val method = ATTR_METHOD_REGEX.find(line)?.groupValues?.get(1)?.trim()?.trim('"')
                    if (method.equals("AES-128", ignoreCase = true)) {
                        val uri = ATTR_URI_REGEX.find(line)?.groupValues?.get(1)
                        curKeyUri = if (!uri.isNullOrBlank()) HlsSniffer.resolveUrl(playlistUrl, uri) else null
                        val ivHex = ATTR_IV_HEX_REGEX.find(line)?.groupValues?.get(1)
                        curKeyIv = ivHex?.let { hexToBytes16(it) }
                    } else {
                        curKeyUri = null
                        curKeyIv = null
                    }
                }
                line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) -> {
                    val spec = line.substringAfter(':').trim()
                    val m = EXT_X_BYTERANGE_VALUE_REGEX.find(spec)
                    if (m != null) {
                        pendingByteRangeLength = m.groupValues[1].toLongOrNull()
                        pendingByteRangeExplicitOffset = m.groupValues.getOrNull(2)?.takeIf { it.isNotEmpty() }?.toLongOrNull()
                    }
                }
                line.startsWith("#EXT-X-DISCONTINUITY", ignoreCase = true) -> {
                    pendingDiscontinuity = true
                }
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val sec = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 4.0
                    curDurUs = (sec * 1_000_000.0).toLong()
                }
                !line.startsWith("#") -> {
                    val segIdx = list.size
                    val resolvedSegUrl = HlsSniffer.resolveUrl(playlistUrl, line)
                    var segRangeOffset: Long? = null
                    var segRangeLength: Long? = null
                    val rangeLen = pendingByteRangeLength
                    if (rangeLen != null && rangeLen > 0L) {
                        val resolvedOff = pendingByteRangeExplicitOffset
                            ?: nextImplicitByteRangeOffsetByUrl[resolvedSegUrl]
                            ?: 0L
                        segRangeOffset = resolvedOff
                        segRangeLength = rangeLen
                        nextImplicitByteRangeOffsetByUrl[resolvedSegUrl] = resolvedOff + rangeLen
                    }
                    pendingByteRangeLength = null
                    pendingByteRangeExplicitOffset = null
                    list.add(
                        HlsSegmentSpec(
                            index = segIdx,
                            url = resolvedSegUrl,
                            durationUs = curDurUs,
                            discontinuity = pendingDiscontinuity,
                            keyUri = curKeyUri,
                            keyIv = curKeyIv,
                            mediaSequence = mediaSeq + segIdx,
                            byteRangeOffset = segRangeOffset,
                            byteRangeLength = segRangeLength,
                            initMapByteRangeOffset = initMapRangeOffset,
                            initMapByteRangeLength = initMapRangeLength
                        )
                    )
                    pendingDiscontinuity = false
                }
            }
        }
        return initMapUrl to list
    }

    internal fun resolveAes128Iv(explicitIv: ByteArray?, seq: Long): ByteArray {
        if (explicitIv != null) {
            return if (explicitIv.size == 16) explicitIv else explicitIv.copyOf(16)
        }
        return ByteArray(16).also { buf ->
            var v = seq
            for (i in 15 downTo 8) {
                buf[i] = (v and 0xFFL).toByte()
                v = v ushr 8
            }
        }
    }

    private fun decryptAes128(cipherBytes: ByteArray, key: ByteArray, explicitIv: ByteArray?, seq: Long): ByteArray {
        val iv = resolveAes128Iv(explicitIv, seq)
        val cipher = aesCbcCipher.get()!!
        val keyBytes = if (key.size == 16) key else key.copyOf(16)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(cipherBytes)
    }

    private fun hexToBytes16(hex: String): ByteArray {
        val padded = hex.padStart(32, '0').takeLast(32)
        return ByteArray(16) { i ->
            padded.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private suspend fun fetchStringWithRetry(url: String, headers: Map<String, String>): String {
        val bytes = fetchBytesWithRetry(url, headers, allowRateLimitThrow = false)
        return String(bytes, Charsets.UTF_8)
    }

    internal class HttpStatusException(val code: Int, val retryAfterMs: Long?, message: String) :
        IllegalStateException(message)

    private suspend fun fetchBytesWithRetry(
        url: String,
        headers: Map<String, String>,
        allowRateLimitThrow: Boolean = true,
        byteRangeOffset: Long? = null,
        byteRangeLength: Long? = null
    ): ByteArray {
        var lastErr: Throwable? = null
        val delays = longArrayOf(600L, 1500L, 3000L)
        val hasByteRange = byteRangeOffset != null && byteRangeLength != null && byteRangeOffset >= 0L && byteRangeLength > 0L
        for (attempt in 0..delays.size) {
            try {
                val reqBuilder = Request.Builder().url(url).get()
                HttpClients.applyHeaders(reqBuilder, headers, url)
                if (hasByteRange) {
                    val endInclusive = byteRangeOffset!! + byteRangeLength!! - 1L
                    reqBuilder.header("Range", "bytes=$byteRangeOffset-$endInclusive")
                }
                segmentHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()
                        val retryMs = retrySec?.coerceIn(1L, 30L)?.times(1000L)
                        throw HttpStatusException(resp.code, retryMs, "HTTP ${resp.code} (${url.takeLast(32)})")
                    }
                    val contentEnc = resp.header("Content-Encoding")?.lowercase().orEmpty()
                    val declaredLen = if (contentEnc.isEmpty() || contentEnc == "identity") {
                        resp.body?.contentLength() ?: -1L
                    } else -1L
                    var bytes = resp.body?.bytes() ?: throw IllegalStateException("空分片数据")
                    if (declaredLen > 0L && bytes.size.toLong() != declaredLen) {
                        throw IllegalStateException("分片传输截断 (${bytes.size}/$declaredLen)")
                    }
                    if (hasByteRange && resp.code == 200) {
                        val start = byteRangeOffset!!
                        val endExclusive = start + byteRangeLength!!
                        if (endExclusive > bytes.size.toLong() || endExclusive > Int.MAX_VALUE) {
                            throw IllegalStateException("分片 Range 越界 ($start..$endExclusive / ${bytes.size})")
                        }
                        bytes = bytes.copyOfRange(start.toInt(), endExclusive.toInt())
                    }
                    return bytes
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                // Hand 403 / 429 / 503 immediately to task-level RateLimitCoordinator so all workers pause together!
                if (allowRateLimitThrow && t is HttpStatusException && (t.code == 403 || t.code == 429 || t.code == 503)) {
                    throw t
                }
                if (attempt < delays.size) {
                    val waitMs = if (t is HttpStatusException && t.retryAfterMs != null) {
                        maxOf(delays[attempt], t.retryAfterMs)
                    } else {
                        delays[attempt]
                    }
                    delay(waitMs)
                }
            }
        }
        throw lastErr ?: IllegalStateException("下载请求失败")
    }

    private fun scanMedia(context: Context, file: File) {
        try {
            val mime = when (file.extension.lowercase()) {
                "webm" -> "video/webm"
                "mkv" -> "video/x-matroska"
                "ts" -> "video/mp2t"
                "mov" -> "video/quicktime"
                "flv" -> "video/x-flv"
                else -> "video/mp4"
            }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mime), null)
        } catch (_: Exception) {
        }
    }
}
