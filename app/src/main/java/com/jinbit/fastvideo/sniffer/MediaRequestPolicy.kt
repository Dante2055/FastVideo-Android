package com.jinbit.fastvideo.sniffer

import com.jinbit.fastvideo.net.HttpClients
import com.jinbit.fastvideo.subtitle.SubtitleParser
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.util.Locale

/**
 * Pure JVM-testable HTTP media candidate classification and anti-hotlink header resolution.
 *
 * Key invariants:
 * 1. Respects W3C Referrer-Policy (`no-referrer`) when wire headers from `shouldInterceptRequest`
 *    deliberately omit `Referer` (avoiding CDN empty-referer 403 blocks such as CCDN 020200).
 * 2. Provides ordered fallback header candidates (wire/referer <-> bare no-referer) so JS-hook
 *    detections (`requestHeaders == null`) and strict anti-hotlink CDNs both self-heal automatically,
 *    persisting the verified working header set for downstream ExoPlayer playback and multi-thread download.
 */
internal object MediaRequestPolicy {

    enum class CandidateKind {
        NONE,
        CCTV,
        HLS,
        DIRECT_VIDEO,
        HINTED_MEDIA,
        SUBTITLE
    }

    private val CCTV_SCRAMBLED_PATH_REGEX =
        Regex("/asp/(?:h5e|enc|enc2|hlsaudio|hls)/(?:hls/)?(?:main|\\d+)/[^?#]*/([0-9a-fA-F]{32})/")
    private val DIRECT_VIDEO_PATH_REGEX =
        Regex("\\.(mp4|mkv|webm|mov|m4v|flv)$")
    private val BANNER_AD_DIM_VIDEO_REGEX =
        Regex("(?:^|[/_.-])(300x250|728x90|160x600|300x100|320x50|320x100|970x250|468x60)(?:[._-]|\\.(?:mp4|webm))")
    private val SUBTITLE_PATH_REGEX =
        Regex("\\.(vtt|webvtt|srt|ass|ssa)$")
    private val SEGMENT_OR_STATIC_PATH_REGEX =
        Regex("\\.(ts|m4s|cmfv|cmfa|m4a|aac|mp3|opus|ac3|ec3|key|jpe?g|png|gif|webp|bmp|ico|svg|css|js|mjs|json|txt|xml|woff2?|ttf)$")
    private val HLS_QUERY_HINT_REGEX =
        Regex("(?:^|[?&])(format|type|ext|mime)=(m3u8|hls)(?:&|$)")
    private val DIRECT_VIDEO_QUERY_HINT_REGEX =
        Regex("(?:^|[?&])(mime_type|mime|content_type|content-type|response-content-type)=(video[_/]|video%2f)(mp4|webm|x-matroska|quicktime|x-m4v|x-flv)(?:&|$)")
    private val ENCRYPTED_MEDIA_URL_REGEX =
        Regex("(?:^|[?&])(er=1|encrypt=1)(?:&|$)|(?:^|[?&])(spade_a|play_?auth(?:_?token)?|drm_?type|private_drm)=|/media-(?:video|audio)-[a-z0-9_-]+/")

    private val NON_MEDIA_FETCH_DESTS = hashSetOf(
        "iframe",
        "script",
        "style",
        "image",
        "font",
        "manifest",
        "worker",
        "sharedworker",
        "serviceworker"
    )

    private val ISO_BMFF_TOP_BOXES = hashSetOf(
        "ftyp", "moov", "styp", "moof", "mdat", "free", "skip", "wide"
    )
    private val ISO_BMFF_CENC_BOXES = hashSetOf(
        "pssh", "encv", "enca", "sinf", "tenc", "senc"
    )
    private val ISO_BMFF_PURE_CONTAINERS = hashSetOf(
        "moov", "trak", "mdia", "minf", "stbl", "edts", "moof", "traf", "sinf", "schi"
    )
    private val ISO_BMFF_VISUAL_SAMPLE_ENTRIES = hashSetOf(
        "avc1", "avc3", "hvc1", "hev1", "vp09", "av01", "mp4v"
    )
    private val ISO_BMFF_AUDIO_SAMPLE_ENTRIES = hashSetOf(
        "mp4a", "ac-3", "ec-3", "Opus"
    )

    fun isLikelyEncryptedMediaRequest(url: String): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        val lower = trimmed.substringBefore('#').lowercase()
        return ENCRYPTED_MEDIA_URL_REGEX.containsMatchIn(lower)
    }

    /**
     * Evaluates whether a DOM `<video>` element's CSS pixel box qualifies as a main content player
     * (supporting both 16:9 landscape players and 9:16 portrait short-drama players in 1280px PC mode)
     * while still rejecting 2-column mobile thumbnails and 300x250 / 728x90 ad slots.
     */
    fun isMainCandidateVideoRect(
        videoWidthPx: Int,
        videoHeightPx: Int,
        viewportWidthPx: Int
    ): Boolean {
        if (videoWidthPx <= 0) return true
        if (viewportWidthPx >= 900) {
            if (videoWidthPx >= (viewportWidthPx * 0.42).toInt() && (videoHeightPx <= 0 || videoHeightPx >= 240)) {
                return true
            }
        } else if (viewportWidthPx > 0) {
            if (videoWidthPx >= (viewportWidthPx * 0.54).toInt()) {
                return true
            }
        }
        if (videoWidthPx >= 200 && videoHeightPx >= 360 && videoHeightPx * 100 > videoWidthPx * 115) {
            return true
        }
        return false
    }

    fun extractCctvScrambledPid(url: String): String? =
        CCTV_SCRAMBLED_PATH_REGEX.find(url)?.groupValues?.get(1)

    fun findHeader(headers: Map<String, String>?, name: String): String? {
        if (headers.isNullOrEmpty()) return null
        return headers.entries
            .firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    fun extractOrigin(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        val parsed = trimmed.toHttpUrlOrNull()
        if (parsed != null && (parsed.scheme == "http" || parsed.scheme == "https")) {
            val defaultPort = if (parsed.scheme == "https") 443 else 80
            val hostOut = if (parsed.host.contains(':')) "[${parsed.host}]" else parsed.host.lowercase(Locale.ROOT)
            return if (parsed.port != defaultPort) {
                "${parsed.scheme}://$hostOut:${parsed.port}"
            } else {
                "${parsed.scheme}://$hostOut"
            }
        }
        // Fallback when path/query contains unescaped characters (`[`, `]`, `|`, spaces) rejected by URI
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return null
        val scheme = trimmed.substring(0, schemeSep).lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        val authOnly = trimmed.substring(schemeSep + 3)
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
        if (authOnly.isBlank()) return null
        return runCatching {
            val u = URI("$scheme://$authOnly")
            val host = u.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
            val defaultPort = if (scheme == "https") 443 else 80
            if (u.port > 0 && u.port != defaultPort) "$scheme://$host:${u.port}" else "$scheme://$host"
        }.getOrNull()
    }

    fun classifyRequest(url: String, requestHeaders: Map<String, String>? = null): CandidateKind {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return CandidateKind.NONE
        }

        val noFrag = trimmed.substringBefore('#')
        val lower = noFrag.lowercase()
        val pathLower = lower.substringBefore('?')

        if (ENCRYPTED_MEDIA_URL_REGEX.containsMatchIn(lower)) {
            return CandidateKind.NONE
        }

        if (lower.contains("gethttpvideoinfo.do") || CCTV_SCRAMBLED_PATH_REGEX.containsMatchIn(noFrag)) {
            return CandidateKind.CCTV
        }

        if (pathLower.endsWith("/preview.mp4") ||
            (pathLower.endsWith(".mp4") && pathLower.contains("preview") && lower.contains("thumb")) ||
            BANNER_AD_DIM_VIDEO_REGEX.containsMatchIn(pathLower)
        ) {
            return CandidateKind.NONE
        }

        if (pathLower.endsWith(".m3u8")) {
            return CandidateKind.HLS
        }
        if (DIRECT_VIDEO_PATH_REGEX.containsMatchIn(pathLower)) {
            return CandidateKind.DIRECT_VIDEO
        }
        if (SUBTITLE_PATH_REGEX.containsMatchIn(pathLower)) {
            return if (SubtitleParser.isLikelyNonDialogueSubtitleUrl(noFrag)) {
                CandidateKind.NONE
            } else {
                CandidateKind.SUBTITLE
            }
        }

        if (SEGMENT_OR_STATIC_PATH_REGEX.containsMatchIn(pathLower)) {
            return CandidateKind.NONE
        }

        val secFetchDest = findHeader(requestHeaders, "Sec-Fetch-Dest")?.lowercase()
        if (secFetchDest == "track") {
            return if (SubtitleParser.isLikelyNonDialogueSubtitleUrl(noFrag)) {
                CandidateKind.NONE
            } else {
                CandidateKind.SUBTITLE
            }
        }
        if (secFetchDest != null && secFetchDest in NON_MEDIA_FETCH_DESTS) {
            return CandidateKind.NONE
        }

        if (lower.contains(".m3u8") || HLS_QUERY_HINT_REGEX.containsMatchIn(lower)) {
            return CandidateKind.HLS
        }

        val accept = findHeader(requestHeaders, "Accept")?.lowercase().orEmpty()
        if (secFetchDest == "video" || accept.startsWith("video/") || DIRECT_VIDEO_QUERY_HINT_REGEX.containsMatchIn(lower)) {
            return CandidateKind.HINTED_MEDIA
        }

        return CandidateKind.NONE
    }

    /**
     * Builds ordered HTTP header profiles to probe a candidate media URL:
     * - When [reqHeaders] is non-null (`WebViewClient.shouldInterceptRequest`), Candidate #1 honors
     *   the exact wire `Referer` / `Origin` presence (crucial for `<meta name="referrer" content="no-referrer">`),
     *   followed by bare no-referer and page-referer fallbacks if the primary probe gets rejected.
     * - When [reqHeaders] is null (JS hook), Candidate #1 tries `Referer: pageUrl`, and Candidate #2
     *   falls back to bare no-referer so empty-referer CDNs still succeed.
     */
    fun buildHeaderCandidates(
        pageUrl: String,
        reqHeaders: Map<String, String>?,
        mediaCookie: String?,
        defaultUserAgent: String = HttpClients.DEFAULT_UA
    ): List<Map<String, String>> {
        val ua = findHeader(reqHeaders, "User-Agent") ?: defaultUserAgent.ifBlank { HttpClients.DEFAULT_UA }
        val cookie = (mediaCookie?.trim()?.takeIf { it.isNotEmpty() })
            ?: findHeader(reqHeaders, "Cookie")

        fun baseHeaders(): LinkedHashMap<String, String> {
            val map = LinkedHashMap<String, String>(4)
            map["User-Agent"] = ua
            if (cookie != null) {
                map["Cookie"] = cookie
            }
            return map
        }

        fun withReferer(refUrl: String, explicitOrigin: String? = null): LinkedHashMap<String, String> {
            val map = baseHeaders()
            map["Referer"] = refUrl
            val origin = explicitOrigin ?: extractOrigin(refUrl)
            if (origin != null) {
                map["Origin"] = origin
            }
            return map
        }

        val candidates = ArrayList<Map<String, String>>(3)
        val cleanPageUrl = pageUrl.trim().takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        }

        if (reqHeaders != null) {
            val wireRef = findHeader(reqHeaders, "Referer")
            val wireOrigin = findHeader(reqHeaders, "Origin")
                ?.takeIf { !it.equals("null", ignoreCase = true) }

            val primary = if (wireRef != null) {
                withReferer(wireRef, wireOrigin)
            } else {
                baseHeaders().apply {
                    if (wireOrigin != null) put("Origin", wireOrigin)
                }
            }
            candidates.add(primary)

            val bare = baseHeaders()
            if (bare != primary) {
                candidates.add(bare)
            }
            if (cleanPageUrl != null) {
                val pageRefMap = withReferer(cleanPageUrl)
                if (candidates.none { it == pageRefMap }) {
                    candidates.add(pageRefMap)
                }
            }
        } else {
            if (cleanPageUrl != null) {
                candidates.add(withReferer(cleanPageUrl))
            }
            val bare = baseHeaders()
            if (candidates.none { it == bare }) {
                candidates.add(bare)
            }
        }

        return candidates
    }

    /**
     * Checks leading bytes for MP4/MOV ISO-BMFF top-level boxes, MKV/WebM EBML magic, or FLV header.
     */
    fun hasVideoContainerSignature(buf: ByteArray, limit: Int): Boolean {
        if (limit >= 4) {
            // Matroska / WebM EBML header: 0x1A 0x45 0xDF 0xA3
            if (buf[0] == 0x1A.toByte() &&
                buf[1] == 0x45.toByte() &&
                buf[2] == 0xDF.toByte() &&
                buf[3] == 0xA3.toByte()
            ) {
                return true
            }
            // FLV header: 'F' 'L' 'V' 0x01
            if (buf[0] == 0x46.toByte() &&
                buf[1] == 0x4C.toByte() &&
                buf[2] == 0x56.toByte() &&
                buf[3] == 0x01.toByte()
            ) {
                return true
            }
        }
        if (limit >= 8) {
            val boxType = String(buf, 4, 4, Charsets.ISO_8859_1)
            if (boxType in ISO_BMFF_TOP_BOXES) {
                return true
            }
        }
        return false
    }

    /**
     * Inspects ISO-BMFF (`ftyp`/`moov`/`moof`) header bytes for Common Encryption (CENC / DRM) boxes
     * (`pssh`, `encv`, `enca`, `sinf`, `tenc`, `senc`) via structured box traversal so encrypted streams
     * are never misreported as playable MP4 downloads.
     */
    fun hasEncryptedMp4Signature(buf: ByteArray, limit: Int): Boolean {
        val cap = minOf(limit, buf.size)
        if (cap < 16) return false
        val firstBox = String(buf, 4, 4, Charsets.ISO_8859_1)
        if (firstBox !in ISO_BMFF_TOP_BOXES && firstBox != "pssh") return false

        fun u32(off: Int): Long =
            ((buf[off].toLong() and 0xFFL) shl 24) or
                ((buf[off + 1].toLong() and 0xFFL) shl 16) or
                ((buf[off + 2].toLong() and 0xFFL) shl 8) or
                (buf[off + 3].toLong() and 0xFFL)

        fun scanRange(start: Int, end: Int, depth: Int): Boolean {
            if (depth > 8) return false
            var pos = start
            while (pos + 8 <= end) {
                val rawSize = u32(pos)
                val type = String(buf, pos + 4, 4, Charsets.ISO_8859_1)
                val headerLen: Int
                val boxSize: Long
                when (rawSize) {
                    1L -> {
                        if (pos + 16 > end) return false
                        headerLen = 16
                        boxSize = (u32(pos + 8) shl 32) or u32(pos + 12)
                    }
                    0L -> {
                        headerLen = 8
                        boxSize = (end - pos).toLong()
                    }
                    else -> {
                        if (rawSize < 8L) return false
                        headerLen = 8
                        boxSize = rawSize
                    }
                }
                if (type in ISO_BMFF_CENC_BOXES) return true

                val childEnd = minOf(end.toLong(), pos.toLong() + boxSize).toInt()
                val childStart = when {
                    type in ISO_BMFF_PURE_CONTAINERS -> pos + headerLen
                    type == "stsd" -> pos + headerLen + 8
                    type in ISO_BMFF_VISUAL_SAMPLE_ENTRIES -> pos + headerLen + 78
                    type in ISO_BMFF_AUDIO_SAMPLE_ENTRIES -> pos + headerLen + 28
                    else -> -1
                }
                if (childStart in (pos + headerLen) until childEnd) {
                    if (scanRange(childStart, childEnd, depth + 1)) return true
                }
                if (boxSize <= 0L || pos.toLong() + boxSize > end.toLong()) break
                pos += boxSize.toInt()
            }
            return false
        }

        return scanRange(0, cap, 0)
    }
}
