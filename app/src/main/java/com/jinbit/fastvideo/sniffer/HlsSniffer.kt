package com.jinbit.fastvideo.sniffer

import android.net.Uri
import android.webkit.CookieManager
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.MediaVariant
import com.jinbit.fastvideo.model.SniffedMediaGroup
import com.jinbit.fastvideo.net.HttpClients
import com.jinbit.fastvideo.ui.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class HlsSniffer(
    private val onGroupsUpdated: (List<SniffedMediaGroup>, SniffedMediaGroup?) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val seenUrls = ConcurrentHashMap.newKeySet<String>()
    private val seenAudioPlaylistPaths = ConcurrentHashMap.newKeySet<String>()
    private val seenCctvPids = ConcurrentHashMap.newKeySet<String>()
    private val groups = ArrayList<SniffedMediaGroup>()

    @Volatile
    private var activePageUrl: String = ""

    @Volatile
    private var activePageTitle: String = ""

    @Volatile
    private var activeThumbUrl: String? = null

    fun onPageReset(newUrl: String) {
        if (newUrl.isBlank()) return
        val newKey = basePageKey(newUrl)
        val oldKey = basePageKey(activePageUrl)
        if (newKey != oldKey) {
            seenUrls.clear()
            seenAudioPlaylistPaths.clear()
            seenCctvPids.clear()
            synchronized(groups) {
                groups.clear()
            }
            activePageUrl = newUrl
            activePageTitle = ""
            activeThumbUrl = null
            onGroupsUpdated(emptyList(), null)
        }
    }

    fun updatePageMetadata(pageUrl: String, title: String?, thumbUrl: String? = null) {
        if (pageUrl.isNotBlank()) activePageUrl = pageUrl
        if (!thumbUrl.isNullOrBlank()) {
            activeThumbUrl = thumbUrl
        }
        val cleanTitle = cleanWebTitle(title)
        var changed = false
        synchronized(groups) {
            for (g in groups) {
                if (cleanTitle.isNotBlank() &&
                    (g.pageTitle.isBlank() || g.pageTitle.startsWith("http") || g.pageTitle.startsWith("网页视频") || g.pageTitle.startsWith("Web Video"))
                ) {
                    g.pageTitle = cleanTitle
                    if (g.customTitle.isBlank() || g.customTitle.startsWith("网页视频") || g.customTitle.startsWith("Web Video")) {
                        g.customTitle = cleanTitle
                    }
                    changed = true
                }
                if (g.thumbnailUrl.isNullOrBlank() && !activeThumbUrl.isNullOrBlank()) {
                    g.thumbnailUrl = activeThumbUrl
                    changed = true
                }
            }
        }
        if (cleanTitle.isNotBlank()) {
            activePageTitle = cleanTitle
        }
        if (changed) notifyChanged(null)
    }

    fun getGroups(): List<SniffedMediaGroup> = synchronized(groups) { groups.toList() }

    fun close() {
        scope.cancel()
    }

    /**
     * Resolves CNTV / v.cctv.com 32-hex video GUID directly via official getHttpVideoInfo.do API
     * into 100% unencrypted standard H.264/AAC HLS variants (avoiding h5e/enc2 WASM-scrambled green mosaic!).
     */
    fun inspectCctvPid(pid: String, pageUrl: String, pageTitle: String?) {
        val cleanPid = pid.trim().lowercase()
        if (!HEX32_REGEX.matches(cleanPid)) return
        if (!seenCctvPids.add(cleanPid)) return

        val effPageUrl = pageUrl.ifBlank { activePageUrl }
        val headers = buildMediaHeaderCandidates("https://vdn.apps.cntv.cn/", effPageUrl, null).first()
        scope.launch {
            try {
                resolveCctvVideoInfo(cleanPid, effPageUrl, cleanWebTitle(pageTitle), headers)
            } catch (_: Exception) {
                seenCctvPids.remove(cleanPid)
            }
        }
    }

    fun inspectCandidateUrl(
        candidateUrl: String,
        pageUrl: String,
        pageTitle: String?,
        requestHeaders: Map<String, String>?
    ) {
        if (candidateUrl.isBlank() || AdBlocker.isAdUrl(candidateUrl)) return
        val kind = MediaRequestPolicy.classifyRequest(candidateUrl, requestHeaders)
        if (kind == MediaRequestPolicy.CandidateKind.NONE) return

        if (kind == MediaRequestPolicy.CandidateKind.CCTV) {
            val pid = if (candidateUrl.contains("gethttpvideoinfo.do", ignoreCase = true)) {
                CCTV_PID_QUERY_REGEX.find(candidateUrl)?.groupValues?.get(1)
            } else {
                MediaRequestPolicy.extractCctvScrambledPid(candidateUrl)
            }
            if (!pid.isNullOrBlank()) {
                inspectCctvPid(pid, pageUrl, pageTitle)
            }
            return
        }

        val canonical = candidateUrl.substringBefore('#')
        if (!seenUrls.add(canonical)) return

        val effPageUrl = pageUrl.ifBlank { activePageUrl }
        val initialTitle = cleanWebTitle(pageTitle).ifBlank { activePageTitle }

        scope.launch {
            var shouldUnmarkSeen = false
            try {
                val headerCandidates = buildMediaHeaderCandidates(canonical, effPageUrl, requestHeaders)
                val ok = when (kind) {
                    MediaRequestPolicy.CandidateKind.HLS ->
                        probeAndParseHlsUrl(canonical, effPageUrl, initialTitle, headerCandidates)
                    MediaRequestPolicy.CandidateKind.DIRECT_VIDEO ->
                        probeAndParseDirectMediaUrl(canonical, effPageUrl, initialTitle, headerCandidates, requireVerifiedSignature = false)
                    MediaRequestPolicy.CandidateKind.HINTED_MEDIA ->
                        probeAndParseDirectMediaUrl(canonical, effPageUrl, initialTitle, headerCandidates, requireVerifiedSignature = true)
                    else -> true
                }
                if (!ok) {
                    shouldUnmarkSeen = true
                }
            } catch (_: Exception) {
                shouldUnmarkSeen = true
            }
            if (shouldUnmarkSeen) {
                seenUrls.remove(canonical)
            }
        }
    }

    private suspend fun resolveCctvVideoInfo(
        pid: String,
        pageUrl: String,
        initialTitle: String,
        headers: Map<String, String>
    ) {
        val apiUrl = "https://vdn.apps.cntv.cn/api/getHttpVideoInfo.do?pid=$pid"
        val jsonText = fetchText(apiUrl, headers) ?: return
        val obj = JSONObject(jsonText)
        val apiTitle = cleanWebTitle(obj.optString("title"))
        val coverImg = obj.optString("image").takeIf { it.startsWith("http") } ?: activeThumbUrl
        val videoObj = obj.optJSONObject("video")
        val totalLenSec = videoObj?.optString("totalLength")?.toDoubleOrNull()?.toLong() ?: 0L

        val hlsUrl = obj.optString("hls_url")
        // Extract subpath like 0303000a/3/default/<pid> from hls_url
        val subPath = CCTV_HLS_SUBPATH_REGEX.find(hlsUrl)?.groupValues?.get(1)
            ?: "0303000a/3/default/$pid"

        // Standard unencrypted CNTV CDN hosts (verified clean H.264 + AAC, zero WASM scrambling)
        val cdnBase = "https://newcntv.qcloudcdn.com/asp/hls"

        data class CctvTier(val code: String, val label: String, val height: Int, val kbps: Long)
        val tiers = listOf(
            CctvTier("2000", "720P 超清", 720, 2048_000L),
            CctvTier("1200", "540P 高清", 540, 1228_800L),
            CctvTier("850", "360P 标清", 360, 870_400L),
            CctvTier("450", "270P 流畅", 270, 460_800L)
        )

        var resolvedDur = totalLenSec
        val validVariants = kotlinx.coroutines.coroutineScope {
            tiers.map { tier ->
                async {
                    val u1 = "$cdnBase/${tier.code}/$subPath/${tier.code}.m3u8"
                    val u2 = "https://hls.cntv.lxdns.com/asp/hls/${tier.code}/$subPath/${tier.code}.m3u8"
                    val chosenUrl = when {
                        probeMediaPlaylist(u1, headers)?.also { if (resolvedDur <= 0L && it.durationSec > 0L) resolvedDur = it.durationSec } != null -> u1
                        probeMediaPlaylist(u2, headers)?.also { if (resolvedDur <= 0L && it.durationSec > 0L) resolvedDur = it.durationSec } != null -> u2
                        else -> null
                    }
                    if (chosenUrl != null) {
                        seenUrls.add(chosenUrl)
                        val est = if (resolvedDur > 0L) (tier.kbps * resolvedDur) / 8L else 0L
                        MediaVariant(
                            label = tier.label,
                            height = tier.height,
                            bandwidth = tier.kbps,
                            estimatedBytes = est,
                            url = chosenUrl,
                            isHls = true
                        )
                    } else null
                }
            }.awaitAll().filterNotNull()
        }

        if (validVariants.isEmpty()) return
        val finalVariants = if (resolvedDur > 0L) {
            validVariants.map { v ->
                if (v.estimatedBytes > 0L) v else v.copy(estimatedBytes = (v.bandwidth * resolvedDur) / 8L)
            }
        } else validVariants

        val finalTitle = apiTitle.ifBlank { initialTitle }.ifBlank { activePageTitle }.ifBlank { "央视网视频_$pid" }
        val group = SniffedMediaGroup(
            id = UUID.randomUUID().toString(),
            pageUrl = pageUrl,
            pageTitle = finalTitle,
            customTitle = finalTitle,
            durationSec = resolvedDur,
            thumbnailUrl = coverImg,
            variants = finalVariants.toMutableList(),
            headers = headers
        )
        synchronized(groups) {
            groups.removeAll { basePageKey(it.pageUrl) == basePageKey(pageUrl) }
            groups.add(0, group)
            sortAndPruneGroupsLocked()
        }
        notifyChanged(group)
    }

    private suspend fun probeAndParseHlsUrl(
        url: String,
        pageUrl: String,
        initialTitle: String,
        headerCandidates: List<Map<String, String>>
    ): Boolean {
        var sawHttpSuccess = false
        for (headers in headerCandidates) {
            val (code, text) = fetchTextWithStatus(url, headers)
            if (code in 200..299 && text != null) {
                sawHttpSuccess = true
                if (text.contains("#EXTM3U")) {
                    parseHlsPlaylistText(url, text, pageUrl, initialTitle, headers)
                    return true
                }
            }
        }
        return sawHttpSuccess
    }

    private suspend fun parseHlsPlaylistText(
        url: String,
        text: String,
        pageUrl: String,
        initialTitle: String,
        headers: Map<String, String>
    ) {
        if (!text.contains("#EXTM3U")) return

        if (text.contains("#EXT-X-STREAM-INF")) {
            val masterResult = parseMasterPlaylist(url, text)
            val rawVariants = masterResult.variants
            if (rawVariants.isEmpty()) return

            rawVariants.forEach { seenUrls.add(it.url.substringBefore('#')) }
            masterResult.audioUrls.forEach { aUrl ->
                seenUrls.add(aUrl.substringBefore('#'))
                seenAudioPlaylistPaths.add(aUrl.substringBefore('?'))
            }

            val probeVariant = rawVariants.first()
            val mediaInfo = probeMediaPlaylist(probeVariant.url, headers)
            if (mediaInfo != null && isLiveCamSlidingStream(mediaInfo, pageUrl)) {
                return
            }
            val durationSec = mediaInfo?.durationSec ?: 0L

            val enriched = kotlinx.coroutines.coroutineScope {
                rawVariants.map { v ->
                    async {
                        val estBytes = when {
                            v.bandwidth > 0L && durationSec > 0L -> (v.bandwidth * durationSec) / 8L
                            else -> probeVariantEstimatedBytes(v.url, headers)
                        }
                        v.copy(estimatedBytes = estBytes)
                    }
                }.awaitAll()
            }.sortedWith(compareByDescending<MediaVariant> { it.height }.thenByDescending { it.bandwidth })

            val title = initialTitle.ifBlank { activePageTitle }.ifBlank { guessTitleFromUrl(pageUrl.ifBlank { url }) }
            val group = SniffedMediaGroup(
                id = UUID.randomUUID().toString(),
                pageUrl = pageUrl,
                pageTitle = title,
                customTitle = title,
                durationSec = durationSec,
                thumbnailUrl = activeThumbUrl,
                variants = enriched.toMutableList(),
                headers = headers
            )
            addOrMergeGroup(group)
        } else if (text.contains("#EXTINF")) {
            if (isAudioOnlyMediaPlaylist(url, text)) {
                seenAudioPlaylistPaths.add(url.substringBefore('?'))
                attachFallbackAudioToExistingGroup(pageUrl, url)
                return
            }
            val info = parseMediaPlaylistStats(url, text)
            if (isLiveCamSlidingStream(info, pageUrl)) return
            if (DownloadRepository.isShortClipFilterEnabled() && info.durationSec in 1L..15L && hasFeatureVideo()) return

            val sampleBytes = if (info.sampleSegUrl != null && info.segCount > 0) {
                val oneSegLen = fetchContentLength(info.sampleSegUrl, headers)
                if (oneSegLen > 0L) oneSegLen * info.segCount else 0L
            } else 0L

            val resHeight = inferHeightFromUrl(url)
            val label = if (resHeight > 0) "${resHeight}P" else tr("高清 HLS", "HD HLS")
            val variant = MediaVariant(
                label = label,
                height = if (resHeight > 0) resHeight else 720,
                bandwidth = 0L,
                estimatedBytes = sampleBytes,
                url = url,
                isHls = true
            )
            val title = initialTitle.ifBlank { activePageTitle }.ifBlank { guessTitleFromUrl(pageUrl.ifBlank { url }) }
            addVariantToMatchingGroupOrCreate(pageUrl, title, info.durationSec, variant, headers)
        }
    }

    private suspend fun probeAndParseDirectMediaUrl(
        url: String,
        pageUrl: String,
        initialTitle: String,
        headerCandidates: List<Map<String, String>>,
        requireVerifiedSignature: Boolean
    ): Boolean {
        var sawHttpSuccess = false
        for (headers in headerCandidates) {
            val probe = probeDirectMediaOnce(url, headers) ?: continue
            if (!probe.httpOk) continue
            sawHttpSuccess = true

            if (probe.looksLikeHls) {
                val fullPlaylist = if (probe.isCompleteBody) {
                    String(probe.prefixBytes, 0, probe.prefixLen, Charsets.UTF_8)
                } else {
                    fetchText(url, headers)
                }
                if (!fullPlaylist.isNullOrBlank() && fullPlaylist.contains("#EXTM3U")) {
                    parseHlsPlaylistText(url, fullPlaylist, pageUrl, initialTitle, headers)
                    return true
                }
                continue
            }

            if (probe.isTextErrorPayload) continue
            if (requireVerifiedSignature && !probe.isVerifiedVideo) continue

            val len = if (probe.totalLen > 0L) probe.totalLen else fetchContentLength(url, headers)
            val probedDurSec = probe.durationSec
            if (len in 1..600_000L) return true
            if (DownloadRepository.isShortClipFilterEnabled() &&
                (probedDurSec in 1L..15L || (probedDurSec <= 0L && len in 1L until (2L * 1024L * 1024L))) &&
                hasFeatureVideo()
            ) {
                return true
            }

            val h = inferHeightFromUrl(url)
            val label = if (h > 0) "${h}P" else tr("MP4 直链", "Direct MP4")
            val variant = MediaVariant(
                label = label,
                height = if (h > 0) h else 720,
                bandwidth = if (probedDurSec > 0L && len > 0L) (len * 8L) / probedDurSec else 0L,
                estimatedBytes = len,
                url = url,
                isHls = false
            )
            val title = initialTitle.ifBlank { activePageTitle }.ifBlank { guessTitleFromUrl(url) }
            addVariantToMatchingGroupOrCreate(pageUrl, title, probedDurSec, variant, headers)
            return true
        }
        return sawHttpSuccess
    }

    private fun hasFeatureVideo(): Boolean = synchronized(groups) {
        groups.any { it.isFeatureLength }
    }

    private fun sortAndPruneGroupsLocked() {
        if (DownloadRepository.isShortClipFilterEnabled() && groups.any { it.isFeatureLength }) {
            groups.removeAll { it.isShortNoiseClip }
        }
        groups.sortWith(
            compareByDescending<SniffedMediaGroup> { it.effectiveDurationSec }
                .thenByDescending { it.maxHeight }
                .thenByDescending { it.variants.size }
                .thenByDescending { it.maxEstimatedBytes }
                .thenByDescending { it.createdAt }
        )
    }

    private fun addOrMergeGroup(newGroup: SniffedMediaGroup) {
        var addedGroup: SniffedMediaGroup? = newGroup
        synchronized(groups) {
            if (DownloadRepository.isShortClipFilterEnabled() && newGroup.isShortNoiseClip && groups.any { it.isFeatureLength }) {
                return
            }
            val newChildPaths = newGroup.variants.mapTo(HashSet()) { it.url.substringBefore('?') }
            val existing = groups.firstOrNull { g ->
                g.variants.any { it.url.substringBefore('?') in newChildPaths } ||
                    (basePageKey(g.pageUrl) == basePageKey(newGroup.pageUrl) &&
                        (g.variants.size <= 2 || g.variants.any { v -> v.url.substringBefore('?') in seenAudioPlaylistPaths }) &&
                        (g.durationSec <= 0L || (newGroup.durationSec > 0L && kotlin.math.abs(g.durationSec - newGroup.durationSec) <= 3L)))
            }
            if (existing != null && newGroup.variants.isNotEmpty()) {
                existing.variants.clear()
                existing.variants.addAll(newGroup.variants)
                if (newGroup.durationSec > 0) existing.durationSec = newGroup.durationSec
                if (!newGroup.thumbnailUrl.isNullOrBlank()) existing.thumbnailUrl = newGroup.thumbnailUrl
                if (newGroup.pageTitle.isNotBlank()) {
                    existing.pageTitle = newGroup.pageTitle
                    existing.customTitle = newGroup.customTitle
                }
                addedGroup = existing
            } else {
                groups.add(newGroup)
            }
            // Strip any standalone audio-only group/variant that raced ahead of the Master playlist
            groups.forEach { g ->
                if (g.variants.size > 1) {
                    g.variants.removeAll { v ->
                        v.url.substringBefore('?') in seenAudioPlaylistPaths || isAudioOnlyPlaylistUrl(v.url)
                    }
                }
            }
            groups.removeAll { g ->
                g.variants.isEmpty() || g.variants.all { v ->
                    v.url.substringBefore('?') in seenAudioPlaylistPaths || isAudioOnlyPlaylistUrl(v.url)
                }
            }
            sortAndPruneGroupsLocked()
            if (addedGroup != null && groups.none { it.id == addedGroup!!.id }) {
                addedGroup = null
            }
        }
        notifyChanged(addedGroup)
    }

    private fun addVariantToMatchingGroupOrCreate(
        pageUrl: String,
        title: String,
        durationSec: Long,
        variant: MediaVariant,
        headers: Map<String, String>
    ) {
        var target: SniffedMediaGroup?
        synchronized(groups) {
            val existing = groups.firstOrNull { g ->
                g.variants.any { it.url.substringBefore('?') == variant.url.substringBefore('?') } ||
                    (basePageKey(g.pageUrl) == basePageKey(pageUrl) &&
                        durationSec > 0 &&
                        g.durationSec > 0 &&
                        kotlin.math.abs(g.durationSec - durationSec) <= 3)
            }
            if (existing != null) {
                if (existing.variants.none { it.label == variant.label || it.url == variant.url }) {
                    existing.variants.add(variant)
                    existing.variants.sortWith(compareByDescending<MediaVariant> { it.height }.thenByDescending { it.bandwidth })
                }
                if (existing.durationSec <= 0L && durationSec > 0L) existing.durationSec = durationSec
                if (existing.thumbnailUrl.isNullOrBlank() && !activeThumbUrl.isNullOrBlank()) {
                    existing.thumbnailUrl = activeThumbUrl
                }
                target = existing
            } else {
                val g = SniffedMediaGroup(
                    id = UUID.randomUUID().toString(),
                    pageUrl = pageUrl,
                    pageTitle = title,
                    customTitle = title,
                    durationSec = durationSec,
                    thumbnailUrl = activeThumbUrl,
                    variants = mutableListOf(variant),
                    headers = headers
                )
                if (DownloadRepository.isShortClipFilterEnabled() && g.isShortNoiseClip && groups.any { it.isFeatureLength }) {
                    return
                }
                groups.add(g)
                target = g
            }
            sortAndPruneGroupsLocked()
            if (target != null && groups.none { it.id == target!!.id }) {
                target = null
            }
        }
        notifyChanged(target)
    }

    private fun notifyChanged(latest: SniffedMediaGroup?) {
        val snapshot = getGroups()
        onGroupsUpdated(snapshot, latest)
    }

    private fun isAudioOnlyMediaPlaylist(playlistUrl: String, text: String): Boolean {
        val clean = playlistUrl.substringBefore('?')
        if (clean in seenAudioPlaylistPaths || isAudioOnlyPlaylistUrl(playlistUrl)) return true
        var sawMediaSegment = false
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-MAP:")) {
                val uri = ATTR_URI_REGEX.find(line)?.groupValues?.get(1).orEmpty()
                if (isAudioOnlyPlaylistUrl(uri) || AUDIO_SEGMENT_EXT_REGEX.containsMatchIn(uri)) {
                    return true
                }
            } else if (!line.startsWith("#")) {
                sawMediaSegment = true
                if (isAudioOnlyPlaylistUrl(line) || AUDIO_SEGMENT_EXT_REGEX.containsMatchIn(line)) {
                    return true
                }
                break
            }
        }
        return sawMediaSegment && clean.contains("audio", ignoreCase = true)
    }

    private fun attachFallbackAudioToExistingGroup(pageUrl: String, audioUrl: String) {
        var updated: SniffedMediaGroup? = null
        synchronized(groups) {
            val target = groups.firstOrNull { basePageKey(it.pageUrl) == basePageKey(pageUrl) } ?: return
            target.variants.removeAll { it.url.substringBefore('?') == audioUrl.substringBefore('?') || isAudioOnlyPlaylistUrl(it.url) }
            var changed = false
            for (idx in target.variants.indices) {
                val v = target.variants[idx]
                if (v.isHls && v.audioUrl.isNullOrBlank()) {
                    target.variants[idx] = v.copy(audioUrl = audioUrl)
                    changed = true
                }
            }
            if (changed) updated = target
        }
        if (updated != null) notifyChanged(updated)
    }

    private data class MediaPlaylistStats(
        val durationSec: Long,
        val segCount: Int,
        val sampleSegUrl: String?,
        val hasEndList: Boolean,
        val mediaSequence: Long
    )

    private fun isLiveCamSlidingStream(stats: MediaPlaylistStats, pageUrl: String): Boolean {
        if (stats.hasEndList) return false
        val p = pageUrl.lowercase()
        if (p.contains("cctv.com") || p.contains("cntv.cn") || p.contains("bilibili.com") || p.contains("youtube.com")) {
            return false
        }
        // Live cam widget playlists have NO #EXT-X-ENDLIST and only a few short rolling chunks (e.g. 3 x 2s = 00:06)!
        return stats.segCount in 1..15 && stats.durationSec in 1L..45L
    }

    private fun probeMediaPlaylist(playlistUrl: String, headers: Map<String, String>): MediaPlaylistStats? {
        val text = fetchText(playlistUrl, headers) ?: return null
        if (!text.contains("#EXTINF")) return null
        return parseMediaPlaylistStats(playlistUrl, text)
    }

    private fun probeVariantEstimatedBytes(playlistUrl: String, headers: Map<String, String>): Long {
        val stats = probeMediaPlaylist(playlistUrl, headers) ?: return 0L
        val sample = stats.sampleSegUrl ?: return 0L
        if (stats.segCount <= 0) return 0L
        val segLen = fetchContentLength(sample, headers)
        return if (segLen > 0L) segLen * stats.segCount else 0L
    }

    private fun parseMediaPlaylistStats(playlistUrl: String, text: String): MediaPlaylistStats {
        var totalDur = 0.0
        var hasEnd = false
        var seq = 0L
        val segUrls = ArrayList<String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-ENDLIST") -> hasEnd = true
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    seq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXTINF:") -> {
                    val num = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                    totalDur += num
                }
                !line.startsWith("#") -> {
                    segUrls.add(resolveUrl(playlistUrl, line))
                }
            }
        }
        val midSeg = if (segUrls.isNotEmpty()) segUrls[segUrls.size / 2] else null
        return MediaPlaylistStats(
            durationSec = totalDur.toLong(),
            segCount = segUrls.size,
            sampleSegUrl = midSeg,
            hasEndList = hasEnd,
            mediaSequence = seq
        )
    }

    private fun fetchText(url: String, headers: Map<String, String>): String? =
        fetchTextWithStatus(url, headers).second

    private fun fetchTextWithStatus(url: String, headers: Map<String, String>): Pair<Int, String?> {
        return try {
            val reqBuilder = Request.Builder().url(url).get()
            HttpClients.applyHeaders(reqBuilder, headers, url)
            HttpClients.shared.newCall(reqBuilder.build()).execute().use { resp ->
                val code = resp.code
                if (!resp.isSuccessful) return code to null
                code to resp.body?.string()
            }
        } catch (_: Exception) {
            -1 to null
        }
    }

    private class DirectMediaProbeResult(
        val httpOk: Boolean,
        val totalLen: Long,
        val durationSec: Long,
        val prefixBytes: ByteArray,
        val prefixLen: Int,
        val isCompleteBody: Boolean,
        val looksLikeHls: Boolean,
        val isTextErrorPayload: Boolean,
        val isVerifiedVideo: Boolean
    )

    /**
     * Fetches total byte length, inspects leading 64 KB for HLS / container magic / WAF HTML,
     * and parses ISO-BMFF `moov/mvhd` duration in a single lightweight Range request.
     */
    private fun probeDirectMediaOnce(url: String, headers: Map<String, String>): DirectMediaProbeResult? {
        return try {
            val rangeReq = Request.Builder().url(url).get()
            HttpClients.applyHeaders(rangeReq, headers, url)
            rangeReq.header("Range", "bytes=0-65535")
            HttpClients.shared.newCall(rangeReq.build()).execute().use { resp ->
                val ok = resp.isSuccessful || resp.code == 206
                if (!ok) {
                    return DirectMediaProbeResult(false, 0L, 0L, ByteArray(0), 0, false, false, false, false)
                }
                val contentType = resp.header("Content-Type")?.lowercase().orEmpty()
                val cr = resp.header("Content-Range")
                val crTotal = cr?.substringAfter('/', "")?.trim()?.toLongOrNull() ?: -1L
                val cl = resp.header("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                val totalLen = when {
                    crTotal > 0L -> crTotal
                    resp.code == 200 && cl > 0L -> cl
                    else -> 0L
                }
                val buf = ByteArray(65536)
                var readTotal = 0
                val ins = resp.body?.byteStream()
                if (ins != null) {
                    while (readTotal < buf.size) {
                        val r = ins.read(buf, readTotal, buf.size - readTotal)
                        if (r <= 0) break
                        readTotal += r
                    }
                }
                val headSnippet = if (readTotal >= 7) {
                    String(buf, 0, minOf(readTotal, 256), Charsets.UTF_8).trimStart()
                } else ""
                val looksLikeHls = headSnippet.startsWith("#EXTM3U") ||
                    (contentType.contains("mpegurl") && headSnippet.contains("#EXT"))
                val hasContainerSig = MediaRequestPolicy.hasVideoContainerSignature(buf, readTotal)
                val isTextError = !hasContainerSig && (
                    contentType.startsWith("text/html") ||
                        contentType.startsWith("application/json") ||
                        headSnippet.startsWith("<!DOCTYPE", ignoreCase = true) ||
                        headSnippet.startsWith("<html", ignoreCase = true)
                    )
                val isVerifiedVideo = contentType.startsWith("video/") || hasContainerSig
                val durationSec = if (!looksLikeHls && readTotal >= 32) {
                    parseMp4MvhdDurationSec(buf, readTotal)
                } else 0L
                val isCompleteBody = resp.code == 200 && readTotal < buf.size && (cl <= 0L || readTotal.toLong() == cl)
                DirectMediaProbeResult(
                    httpOk = true,
                    totalLen = totalLen,
                    durationSec = durationSec,
                    prefixBytes = buf,
                    prefixLen = readTotal,
                    isCompleteBody = isCompleteBody,
                    looksLikeHls = looksLikeHls,
                    isTextErrorPayload = isTextError,
                    isVerifiedVideo = isVerifiedVideo
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseMp4MvhdDurationSec(buf: ByteArray, limit: Int): Long {
        fun u32(off: Int): Long {
            return ((buf[off].toLong() and 0xFFL) shl 24) or
                ((buf[off + 1].toLong() and 0xFFL) shl 16) or
                ((buf[off + 2].toLong() and 0xFFL) shl 8) or
                (buf[off + 3].toLong() and 0xFFL)
        }
        fun u64(off: Int): Long {
            return (u32(off) shl 32) or u32(off + 4)
        }
        fun boxType(off: Int): String {
            return String(buf, off, 4, Charsets.ISO_8859_1)
        }

        var pos = 0
        while (pos + 8 <= limit) {
            val rawSize = u32(pos)
            val type = boxType(pos + 4)
            val headerLen: Int
            val boxSize: Long
            if (rawSize == 1L) {
                if (pos + 16 > limit) break
                headerLen = 16
                boxSize = u64(pos + 8)
            } else {
                headerLen = 8
                boxSize = rawSize
            }
            if (type == "moov") {
                var child = pos + headerLen
                val moovEnd = if (boxSize > headerLen) minOf(limit.toLong(), pos + boxSize).toInt() else limit
                while (child + 8 <= moovEnd) {
                    val cRaw = u32(child)
                    val cType = boxType(child + 4)
                    val cHdr = if (cRaw == 1L) 16 else 8
                    val cSize = if (cRaw == 1L) {
                        if (child + 16 > moovEnd) break
                        u64(child + 8)
                    } else cRaw
                    if (cType == "mvhd") {
                        val body = child + cHdr
                        if (body + 20 > limit) return 0L
                        val ver = buf[body].toInt() and 0xFF
                        return if (ver == 1) {
                            if (body + 32 > limit) return 0L
                            val scale = u32(body + 20)
                            val dur = u64(body + 24)
                            if (scale > 0L && dur > 0L) dur / scale else 0L
                        } else {
                            val scale = u32(body + 12)
                            val dur = u32(body + 16)
                            if (scale > 0L && dur in 1L until 0xFFFFFFFFL) dur / scale else 0L
                        }
                    }
                    if (cSize < cHdr) break
                    child = (child + cSize).toInt()
                }
                return 0L
            }
            if (boxSize < headerLen || pos + boxSize > limit) break
            pos = (pos + boxSize).toInt()
        }
        return 0L
    }

    private fun fetchContentLength(url: String, headers: Map<String, String>): Long {
        try {
            val headReq = Request.Builder().url(url).head()
            HttpClients.applyHeaders(headReq, headers, url)
            HttpClients.shared.newCall(headReq.build()).execute().use { resp ->
                val cl = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                if (resp.isSuccessful && cl > 0L) return cl
            }
        } catch (_: Exception) {
        }
        try {
            val rangeReq = Request.Builder().url(url).get()
            HttpClients.applyHeaders(rangeReq, headers, url)
            rangeReq.header("Range", "bytes=0-1")
            HttpClients.shared.newCall(rangeReq.build()).execute().use { resp ->
                val cr = resp.header("Content-Range")
                val total = cr?.substringAfter('/', "")?.toLongOrNull() ?: -1L
                if (total > 0L) return total
                return resp.header("Content-Length")?.toLongOrNull() ?: 0L
            }
        } catch (_: Exception) {
            return 0L
        }
    }

    private fun buildMediaHeaderCandidates(
        mediaUrl: String,
        pageUrl: String,
        reqHeaders: Map<String, String>?
    ): List<Map<String, String>> {
        val mediaCookie = try {
            CookieManager.getInstance().getCookie(mediaUrl)?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
        return MediaRequestPolicy.buildHeaderCandidates(
            pageUrl = pageUrl,
            reqHeaders = reqHeaders,
            mediaCookie = mediaCookie
        )
    }

    private fun cleanWebTitle(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw
            .replace(WEB_TITLE_PREFIX_REGEX, "")
            .replace(WEB_TITLE_SUFFIX_REGEX, "")
            .trim()
    }

    private fun guessTitleFromUrl(url: String): String {
        return try {
            val seg = Uri.parse(url).lastPathSegment?.substringBeforeLast('.') ?: "video"
            seg.ifBlank { tr("网页视频", "Web Video") }
        } catch (_: Exception) {
            tr("网页视频", "Web Video")
        }
    }

    private fun basePageKey(url: String): String {
        return url.substringBefore('#').substringBefore('?').trimEnd('/')
    }

    companion object {
        private val HEX32_REGEX = Regex("^[0-9a-f]{32}$")
        private val CCTV_PID_QUERY_REGEX = Regex("[?&]pid=([0-9a-fA-F]{32})")
        private val CCTV_HLS_SUBPATH_REGEX = Regex("/asp/hls/main/([^?]+?)/main\\.m3u8")
        private val AUDIO_PLAYLIST_URL_REGEX = Regex("/(mp4a|audio|aac|opus|ac3|ec3)/|[_\\-]audio\\.m3u8$", RegexOption.IGNORE_CASE)
        private val AUDIO_SEGMENT_EXT_REGEX = Regex("\\.(m4a|aac|mp3|opus|ac3|ec3|cmfa)(\\?|$)", RegexOption.IGNORE_CASE)
        private val ATTR_TYPE_AUDIO_REGEX = Regex("TYPE=\"?AUDIO\"?", RegexOption.IGNORE_CASE)
        private val ATTR_URI_REGEX = Regex("URI=\"([^\"]+)\"")
        private val ATTR_GROUP_ID_REGEX = Regex("GROUP-ID=\"([^\"]+)\"")
        private val ATTR_DEFAULT_YES_REGEX = Regex("DEFAULT=\"?YES\"?", RegexOption.IGNORE_CASE)
        private val DIGITS_4_7_REGEX = Regex("(\\d{4,7})")
        private val SLASH_DIGITS_4_7_REGEX = Regex("/(\\d{4,7})/")
        private val ATTR_AVG_BANDWIDTH_REGEX = Regex("AVERAGE-BANDWIDTH=(\\d+)")
        private val ATTR_BANDWIDTH_REGEX = Regex("BANDWIDTH=(\\d+)")
        private val ATTR_RESOLUTION_REGEX = Regex("RESOLUTION=(\\d+)x(\\d+)")
        private val ATTR_NAME_REGEX = Regex("NAME=\"([^\"]+)\"")
        private val ATTR_CODECS_REGEX = Regex("CODECS=\"([^\"]+)\"")
        private val ATTR_AUDIO_REGEX = Regex("AUDIO=\"([^\"]+)\"")
        private val VIDEO_CODECS_REGEX = Regex("avc1|hev1|hvc1|vp09|vp8|av01|mp4v", RegexOption.IGNORE_CASE)
        private val AUDIO_CODECS_REGEX = Regex("mp4a|ac-3|ec-3|opus", RegexOption.IGNORE_CASE)
        private val WEB_TITLE_PREFIX_REGEX = Regex("^(?:正在播放|在线播放)\\s*[:：]?\\s*")
        private val WEB_TITLE_SUFFIX_REGEX = Regex(
            "\\s*[_\\-|–—]\\s*([A-Za-z0-9-]+\\.(ws|tv|com|net|org|me|cc)|[^\\s_\\-|–—]{1,12}(?:影院|影视)|央视网|CCTV节目官网|哔哩哔哩|bilibili|YouTube|在线观看|在线播放|高清|免费).*$",
            RegexOption.IGNORE_CASE
        )
        private val URL_HEIGHT_REGEX = Regex("(?<!\\d)(2160|1440|1080|720|540|480|360|270|240)[pP]?(?!\\d)")
        private val CCTV_LEGACY_URL_REGEX = Regex("https?://[^/]+/asp/(?:h5e|enc|enc2)/hls/(.+)")

        internal data class MasterParseResult(
            val variants: List<MediaVariant>,
            val audioUrls: List<String>
        )

        private data class AudioRendition(
            val groupId: String,
            val url: String,
            val isDefault: Boolean,
            val bitrateHint: Long
        )

        fun sanitizeLegacyStreamUrl(rawUrl: String): String {
            val cctvMatch = CCTV_LEGACY_URL_REGEX.find(rawUrl)
            if (cctvMatch != null) {
                return "https://newcntv.qcloudcdn.com/asp/hls/${cctvMatch.groupValues[1].substringBefore('?')}"
            }
            return rawUrl
        }

        internal fun isAudioOnlyPlaylistUrl(url: String): Boolean {
            val clean = url.substringBefore('?')
            return AUDIO_PLAYLIST_URL_REGEX.containsMatchIn(clean)
        }

        internal fun inferHeightFromUrl(url: String): Int {
            val m = URL_HEIGHT_REGEX.find(url)
            return m?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }

        internal fun parseMasterPlaylist(masterUrl: String, text: String): MasterParseResult {
            data class RawItem(
                val baseLabel: String,
                val height: Int,
                val bw: Long,
                val url: String,
                val audioUrl: String?
            )
            val lines = text.lines().map { it.trim() }

            val audioRenditions = ArrayList<AudioRendition>()
            for (line in lines) {
                if (!line.startsWith("#EXT-X-MEDIA:")) continue
                val attrs = line.removePrefix("#EXT-X-MEDIA:")
                if (!ATTR_TYPE_AUDIO_REGEX.containsMatchIn(attrs)) continue
                val uriAttr = ATTR_URI_REGEX.find(attrs)?.groupValues?.get(1) ?: continue
                if (uriAttr.isBlank()) continue
                val groupId = ATTR_GROUP_ID_REGEX.find(attrs)?.groupValues?.get(1).orEmpty()
                val isDef = ATTR_DEFAULT_YES_REGEX.containsMatchIn(attrs)
                val resolvedAudio = resolveUrl(masterUrl, uriAttr)
                val bwHint = DIGITS_4_7_REGEX.find(groupId)?.groupValues?.get(1)?.toLongOrNull()
                    ?: SLASH_DIGITS_4_7_REGEX.find(uriAttr)?.groupValues?.get(1)?.toLongOrNull()
                    ?: 0L
                audioRenditions.add(AudioRendition(groupId, resolvedAudio, isDef, bwHint))
            }

            val audioByGroup: Map<String, List<AudioRendition>> = audioRenditions
                .groupBy { it.groupId }
                .mapValues { (_, list) ->
                    list.sortedWith(compareByDescending<AudioRendition> { it.bitrateHint }.thenByDescending { it.isDefault })
                }
            val bestOverallAudioUrl: String? = audioRenditions
                .maxWithOrNull(compareBy<AudioRendition> { it.bitrateHint }.thenBy { it.isDefault })
                ?.url

            val rawItems = ArrayList<RawItem>()
            val seenUrlsLocal = HashSet<String>()
            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val attrs = line.removePrefix("#EXT-X-STREAM-INF:")
                    val bw = ATTR_AVG_BANDWIDTH_REGEX.find(attrs)?.groupValues?.get(1)?.toLongOrNull()
                        ?: ATTR_BANDWIDTH_REGEX.find(attrs)?.groupValues?.get(1)?.toLongOrNull()
                        ?: 0L
                    val resMatch = ATTR_RESOLUTION_REGEX.find(attrs)
                    val w = resMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val h = resMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
                    val nameAttr = ATTR_NAME_REGEX.find(attrs)?.groupValues?.get(1)
                    val codecsAttr = ATTR_CODECS_REGEX.find(attrs)?.groupValues?.get(1).orEmpty()
                    val audioGroupAttr = ATTR_AUDIO_REGEX.find(attrs)?.groupValues?.get(1)

                    var nextIdx = i + 1
                    while (nextIdx < lines.size && (lines[nextIdx].isEmpty() || lines[nextIdx].startsWith("#"))) {
                        nextIdx++
                    }
                    if (nextIdx < lines.size) {
                        val childUrl = resolveUrl(masterUrl, lines[nextIdx])
                        val hasVideoCodec = codecsAttr.isBlank() ||
                            VIDEO_CODECS_REGEX.containsMatchIn(codecsAttr)
                        val isAudioOnlyStreamInf = (w == 0 && h == 0 && !hasVideoCodec) || isAudioOnlyPlaylistUrl(childUrl)

                        if (isAudioOnlyStreamInf) {
                            audioRenditions.add(AudioRendition("", childUrl, false, bw))
                        } else if (seenUrlsLocal.add(childUrl)) {
                            val shortSide = if (w > 0 && h > 0) minOf(w, h) else h
                            val inferredH = inferHeightFromUrl(childUrl)
                            val heightVal = when {
                                shortSide > 0 -> shortSide
                                inferredH > 0 -> inferredH
                                else -> 720
                            }
                            val baseLabel = when {
                                !nameAttr.isNullOrBlank() && nameAttr.endsWith("p", true) -> nameAttr.uppercase()
                                shortSide > 0 -> "${shortSide}P"
                                inferredH > 0 -> "${inferredH}P"
                                else -> tr("源画质", "Source")
                            }
                            val pairedAudio = when {
                                !audioGroupAttr.isNullOrBlank() -> audioByGroup[audioGroupAttr]?.firstOrNull()?.url ?: bestOverallAudioUrl
                                bestOverallAudioUrl != null && !AUDIO_CODECS_REGEX.containsMatchIn(codecsAttr) -> bestOverallAudioUrl
                                else -> null
                            }
                            rawItems.add(RawItem(baseLabel, heightVal, bw, childUrl, pairedAudio))
                        }
                        i = nextIdx
                    }
                }
                i++
            }

            val sorted = rawItems.sortedWith(compareByDescending<RawItem> { it.height }.thenByDescending { it.bw })
            val labelCounts = sorted.groupingBy { it.baseLabel }.eachCount()
            val labelRank = HashMap<String, Int>()

            val variants = sorted.map { item ->
                val totalSame = labelCounts[item.baseLabel] ?: 1
                val finalLabel = if (totalSame <= 1) {
                    item.baseLabel
                } else {
                    val rank = (labelRank[item.baseLabel] ?: 0) + 1
                    labelRank[item.baseLabel] = rank
                    when {
                        rank == 1 -> "${item.baseLabel} ${tr("超清", "High")}"
                        rank == 2 && totalSame >= 3 -> "${item.baseLabel} ${tr("高清", "Med")}"
                        rank == 2 -> item.baseLabel
                        rank == 3 && totalSame >= 4 -> "${item.baseLabel} ${tr("标清", "Std")}"
                        else -> "${item.baseLabel} ${tr("流畅", "Low")}"
                    }
                }
                MediaVariant(
                    label = finalLabel,
                    height = item.height,
                    bandwidth = item.bw,
                    estimatedBytes = 0L,
                    url = item.url,
                    isHls = true,
                    audioUrl = item.audioUrl
                )
            }
            return MasterParseResult(
                variants = variants,
                audioUrls = audioRenditions.map { it.url }.distinct()
            )
        }

        fun resolveUrl(baseUrl: String, ref: String): String {
            val trimmed = ref.trim()
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
            return try {
                URI(baseUrl).resolve(trimmed).toString()
            } catch (_: Exception) {
                trimmed
            }
        }
    }
}
