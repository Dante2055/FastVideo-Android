package com.jinbit.fastvideo.subtitle

import android.content.Context
import android.webkit.CookieManager
import com.jinbit.fastvideo.download.HlsMuxDownloader
import com.jinbit.fastvideo.net.HttpClients
import com.jinbit.fastvideo.sniffer.HlsSniffer
import com.jinbit.fastvideo.sniffer.MediaRequestPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.net.URI
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Downloads external WebVTT / SubRip / ASS subtitle files or HLS `#EXT-X-MEDIA:TYPE=SUBTITLES`
 * segmented WebVTT playlists in parallel with video download, then embeds them losslessly as
 * `tx3g` soft-subtitle tracks inside `.mp4` (or falls back to a same-name `.srt` sidecar only
 * if the output container is non-MP4, such as `.webm` / `.mkv` / `.ts`).
 */
object SubtitleDownloader {

    private const val MAX_SUBTITLE_TEXT_BYTES = 8 * 1024 * 1024
    private const val MAX_HLS_SUBTITLE_SEGMENTS = 4000

    /**
     * Spills any in-memory `inlineText` subtitle payloads (from WebView `blob:` or Chromium pre-fetched
     * tracks) into lightweight cache files (`file:///...`) so `Intent` extras and `download_tasks.json`
     * remain tiny (< 1 KB) with zero Android Binder `TransactionTooLargeException` risk.
     */
    fun materializeInlineSpecs(context: Context, specs: List<SubtitleTrackSpec>): List<SubtitleTrackSpec> {
        if (specs.isEmpty() || specs.none { !it.inlineText.isNullOrBlank() }) return specs
        val cacheDir = File(context.cacheDir, "sub_inline").apply { if (!exists()) mkdirs() }
        return specs.map { spec ->
            val inline = spec.inlineText
            if (inline.isNullOrBlank()) {
                spec
            } else {
                runCatching {
                    val digest = MessageDigest.getInstance("SHA-256")
                        .digest(inline.toByteArray(Charsets.UTF_8))
                        .take(10)
                        .joinToString("") { "%02x".format(it) }
                    val ext = if (inline.trimStart().startsWith("WEBVTT", ignoreCase = true)) "vtt" else "srt"
                    val f = File(cacheDir, "sub_$digest.$ext")
                    if (!f.exists() || f.length() == 0L) {
                        f.writeText(inline, Charsets.UTF_8)
                    }
                    spec.copy(url = f.toURI().toString(), isHlsPlaylist = false, inlineText = null)
                }.getOrDefault(spec)
            }
        }
    }

    suspend fun resolveSubtitleTracks(
        specs: List<SubtitleTrackSpec>,
        baseHeaders: Map<String, String>,
        pageUrl: String = ""
    ): List<ResolvedSubtitleTrack> = withContext(Dispatchers.IO) {
        if (specs.isEmpty()) return@withContext emptyList()
        val ordered = SubtitleTrackSpec.sortPreferredFirst(specs)
        coroutineScope {
            ordered.map { spec ->
                async {
                    runCatching { resolveSingleTrack(spec, baseHeaders, pageUrl) }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
    }

    fun attachToDownloadedVideo(videoFile: File, tracks: List<ResolvedSubtitleTrack>): Boolean {
        return attachToStagingOrFinalVideo(
            targetFileForMp4Inject = videoFile,
            finalVideoPathForSidecar = videoFile,
            tracks = tracks
        )
    }

    /**
     * Losslessly injects `tx3g` soft-subtitle tracks into [targetFileForMp4Inject] (which may be a
     * `.mp4.part` staging file BEFORE atomic rename to [finalVideoPathForSidecar]) when the final
     * output container is MP4/M4V/MOV; falls back to writing `<finalVideoName>.srt` sidecar otherwise.
     */
    fun attachToStagingOrFinalVideo(
        targetFileForMp4Inject: File,
        finalVideoPathForSidecar: File,
        tracks: List<ResolvedSubtitleTrack>
    ): Boolean {
        if (tracks.isEmpty() || !targetFileForMp4Inject.exists() || targetFileForMp4Inject.length() <= 0L) return false
        val ext = finalVideoPathForSidecar.extension
        val isMp4 = ext.equals("mp4", ignoreCase = true) ||
            ext.equals("m4v", ignoreCase = true) ||
            ext.equals("mov", ignoreCase = true)
        if (isMp4 && Mp4Tx3gMuxer.injectSubtitles(targetFileForMp4Inject, tracks)) {
            return true
        }
        // Automatic sidecar .srt fallback for non-MP4 containers (.webm, .mkv, fallback .ts)
        val bestIdx = SubtitleTrackSpec.preferredTrackIndex(tracks.map { it.spec }).coerceAtLeast(0)
        val bestTrack = tracks[bestIdx]
        val srtText = SubtitleParser.formatAsSrt(bestTrack.cues)
        if (srtText.isBlank()) return false
        return runCatching {
            val srtFile = File(finalVideoPathForSidecar.parentFile, "${finalVideoPathForSidecar.nameWithoutExtension}.srt")
            srtFile.writeText(srtText, Charsets.UTF_8)
            true
        }.getOrDefault(false)
    }

    private suspend fun resolveSingleTrack(
        spec: SubtitleTrackSpec,
        baseHeaders: Map<String, String>,
        pageUrl: String
    ): ResolvedSubtitleTrack? {
        if (!spec.inlineText.isNullOrBlank()) {
            val cues = SubtitleParser.parseSubtitleText(spec.inlineText)
            return if (cues.isNotEmpty()) ResolvedSubtitleTrack(spec, cues) else null
        }

        val rawUrl = spec.url.trim()
        if (rawUrl.startsWith("file:", ignoreCase = true)) {
            val localText = runCatching {
                val f = File(URI(rawUrl))
                if (f.exists() && f.isFile && f.length() in 1L..MAX_SUBTITLE_TEXT_BYTES.toLong()) {
                    decodeSubtitleCharset(f.readBytes())
                } else null
            }.getOrNull() ?: return null
            val cues = SubtitleParser.parseSubtitleText(localText)
            return if (cues.isNotEmpty()) ResolvedSubtitleTrack(spec, cues) else null
        }

        val url = HlsSniffer.sanitizeLegacyStreamUrl(rawUrl)
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }

        val headerCandidates = buildSubtitleHeaderCandidates(url, baseHeaders, pageUrl)
        val (workingHeaders, finalUrl, bodyText) = fetchTextWithFallback(url, headerCandidates) ?: return null

        if (spec.isHlsPlaylist || bodyText.trimStart().startsWith("#EXTM3U")) {
            val cues = downloadHlsSubtitlePlaylist(finalUrl, bodyText, workingHeaders)
            return if (cues.isNotEmpty()) ResolvedSubtitleTrack(spec, cues) else null
        }

        val cues = SubtitleParser.parseSubtitleText(bodyText)
        return if (cues.isNotEmpty()) ResolvedSubtitleTrack(spec, cues) else null
    }

    private suspend fun downloadHlsSubtitlePlaylist(
        playlistUrl: String,
        initialText: String,
        headers: Map<String, String>
    ): List<SubtitleCue> = coroutineScope {
        var mediaUrl = playlistUrl
        var mediaText = initialText
        if (mediaText.contains("#EXT-X-STREAM-INF")) {
            val childLine = mediaText.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: return@coroutineScope emptyList()
            val resolvedChild = HlsSniffer.resolveUrl(playlistUrl, childLine)
            val fetched = fetchRawBytesWithFinalUrl(resolvedChild, headers) ?: return@coroutineScope emptyList()
            mediaUrl = fetched.first
            mediaText = decodeSubtitleCharset(fetched.second)
        }

        val (_, segments) = HlsMuxDownloader.parseMediaPlaylist(mediaUrl, mediaText)
        if (segments.isEmpty()) return@coroutineScope emptyList()
        val cappedSegs = if (segments.size > MAX_HLS_SUBTITLE_SEGMENTS) {
            segments.take(MAX_HLS_SUBTITLE_SEGMENTS)
        } else segments

        val keyCache = HashMap<String, ByteArray>()
        val triedKeyUris = HashSet<String>()
        for (seg in cappedSegs) {
            val kUri = seg.keyUri
            if (!kUri.isNullOrBlank() && triedKeyUris.add(kUri)) {
                val keyBytes = fetchRawBytes(kUri, headers, seg.byteRangeOffset, seg.byteRangeLength)
                if (keyBytes != null && keyBytes.size == 16) {
                    keyCache[kUri] = keyBytes
                }
            }
        }

        val gate = Semaphore(8)
        val segTexts = cappedSegs.map { seg ->
            async {
                gate.withPermit {
                    val raw = fetchRawBytes(seg.url, headers, seg.byteRangeOffset, seg.byteRangeLength)
                        ?: return@withPermit null
                    val plain = if (!seg.keyUri.isNullOrBlank()) {
                        val key = keyCache[seg.keyUri] ?: return@withPermit null
                        val iv = HlsMuxDownloader.resolveAes128Iv(seg.keyIv, seg.mediaSequence)
                        decryptAes128Cbc(raw, key, iv) ?: return@withPermit null
                    } else raw
                    decodeSubtitleCharset(plain)
                }
            }
        }.awaitAll()

        var baseTimestampMapOffsetMs: Long? = null
        var accumulatedSegDurMs = 0L
        val mergedRaw = ArrayList<SubtitleCue>(cappedSegs.size * 3)
        for (idx in cappedSegs.indices) {
            val seg = cappedSegs[idx]
            val txt = segTexts[idx]
            if (!txt.isNullOrBlank()) {
                val segMapOffset = SubtitleParser.parseHlsTimestampMapOffsetMs(txt)
                val effectiveOffsetMs = if (segMapOffset != null) {
                    if (baseTimestampMapOffsetMs == null) {
                        // Video MP4 output is zero-based at Segment #0 (PTS origin -> 00:00.000).
                        // Subtract `(segMapOffset - accumulatedSegDurMs)` so non-zero MPEG-TS epochs
                        // (e.g. 10s, 01:00:00 SMPTE, or >24h live clocks) align accurately with 00:00.000!
                        baseTimestampMapOffsetMs = segMapOffset - accumulatedSegDurMs
                    }
                    (segMapOffset - (baseTimestampMapOffsetMs ?: 0L)).coerceAtLeast(0L)
                } else 0L
                mergedRaw.addAll(SubtitleParser.parseSubtitleText(txt, effectiveOffsetMs))
            }
            accumulatedSegDurMs += (seg.durationUs / 1_000L).coerceAtLeast(0L)
        }
        SubtitleParser.normalizeCuesForTimeline(mergedRaw)
    }

    private fun buildSubtitleHeaderCandidates(
        subUrl: String,
        baseHeaders: Map<String, String>,
        pageUrl: String
    ): List<Map<String, String>> {
        val cookie = runCatching {
            CookieManager.getInstance().getCookie(subUrl)?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: MediaRequestPolicy.findHeader(baseHeaders, "Cookie")

        val effPage = pageUrl.ifBlank {
            MediaRequestPolicy.findHeader(baseHeaders, "Referer").orEmpty()
        }
        val list = ArrayList<Map<String, String>>(3)
        if (baseHeaders.isNotEmpty()) {
            val enriched = LinkedHashMap(baseHeaders)
            if (!cookie.isNullOrBlank() && MediaRequestPolicy.findHeader(enriched, "Cookie") == null) {
                enriched["Cookie"] = cookie
            }
            list.add(enriched)
        }
        for (cand in MediaRequestPolicy.buildHeaderCandidates(effPage, baseHeaders.takeIf { it.isNotEmpty() }, cookie)) {
            if (list.none { it == cand }) {
                list.add(cand)
            }
        }
        return list
    }

    private fun fetchTextWithFallback(
        url: String,
        headerCandidates: List<Map<String, String>>
    ): Triple<Map<String, String>, String, String>? {
        for (headers in headerCandidates) {
            val (finalUrl, bytes) = fetchRawBytesWithFinalUrl(url, headers) ?: continue
            val text = decodeSubtitleCharset(bytes)
            if (text.isNotBlank() &&
                !text.trimStart().startsWith("<!DOCTYPE", ignoreCase = true) &&
                !text.trimStart().startsWith("<html", ignoreCase = true)
            ) {
                return Triple(headers, finalUrl, text)
            }
        }
        return null
    }

    private fun fetchRawBytes(
        url: String,
        headers: Map<String, String>,
        byteRangeOffset: Long? = null,
        byteRangeLength: Long? = null
    ): ByteArray? = fetchRawBytesWithFinalUrl(url, headers, byteRangeOffset, byteRangeLength)?.second

    private fun fetchRawBytesWithFinalUrl(
        url: String,
        headers: Map<String, String>,
        byteRangeOffset: Long? = null,
        byteRangeLength: Long? = null
    ): Pair<String, ByteArray>? {
        return try {
            val req = Request.Builder().url(url).get()
            HttpClients.applyHeaders(req, headers, url)
            if (byteRangeOffset != null && byteRangeLength != null && byteRangeLength > 0L) {
                req.header("Range", "bytes=$byteRangeOffset-${byteRangeOffset + byteRangeLength - 1L}")
            }
            HttpClients.shared.newCall(req.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return null
                val body = resp.body ?: return null
                val cl = body.contentLength()
                if (cl > MAX_SUBTITLE_TEXT_BYTES) return null
                val bytes = body.bytes()
                if (bytes.isEmpty() || bytes.size > MAX_SUBTITLE_TEXT_BYTES) {
                    null
                } else {
                    resp.request.url.toString() to bytes
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Handles UTF-8 (with or without BOM), UTF-16LE/BE BOM, and GB18030/GBK fallback for legacy Chinese `.srt` files.
     */
    internal fun decodeSubtitleCharset(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            }
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            }
        }
        val utf8 = String(bytes, Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) {
            return utf8
        }
        return runCatching {
            String(bytes, java.nio.charset.Charset.forName("GB18030"))
        }.getOrDefault(utf8)
    }

    private fun decryptAes128Cbc(cipherBytes: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? {
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            cipher.doFinal(cipherBytes)
        } catch (_: Exception) {
            null
        }
    }
}
