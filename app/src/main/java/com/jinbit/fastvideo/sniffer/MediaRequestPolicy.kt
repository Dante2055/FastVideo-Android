package com.jinbit.fastvideo.sniffer

import com.jinbit.fastvideo.net.HttpClients
import java.net.URI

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
        HINTED_MEDIA
    }

    private val CCTV_SCRAMBLED_PATH_REGEX =
        Regex("/asp/(?:h5e|enc|enc2|hlsaudio|hls)/(?:hls/)?(?:main|\\d+)/[^?#]*/([0-9a-fA-F]{32})/")
    private val DIRECT_VIDEO_PATH_REGEX =
        Regex("\\.(mp4|mkv|webm|mov|m4v|flv)$")
    private val SEGMENT_OR_STATIC_PATH_REGEX =
        Regex("\\.(ts|m4s|cmfv|cmfa|m4a|aac|mp3|opus|ac3|ec3|key|vtt|srt|ass|ssa|jpe?g|png|gif|webp|bmp|ico|svg|css|js|mjs|json|txt|xml|woff2?|ttf)$")
    private val HLS_QUERY_HINT_REGEX =
        Regex("(?:^|[?&])(format|type|ext|mime)=(m3u8|hls)(?:&|$)")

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
        return try {
            val u = URI(url.trim())
            val scheme = u.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = u.host?.takeIf { it.isNotBlank() } ?: return null
            if (u.port > 0) "$scheme://$host:${u.port}" else "$scheme://$host"
        } catch (_: Exception) {
            null
        }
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

        if (lower.contains("gethttpvideoinfo.do") || CCTV_SCRAMBLED_PATH_REGEX.containsMatchIn(noFrag)) {
            return CandidateKind.CCTV
        }

        if (pathLower.endsWith("/preview.mp4") ||
            (pathLower.endsWith(".mp4") && pathLower.contains("preview") && lower.contains("thumb"))
        ) {
            return CandidateKind.NONE
        }

        if (pathLower.endsWith(".m3u8")) {
            return CandidateKind.HLS
        }
        if (DIRECT_VIDEO_PATH_REGEX.containsMatchIn(pathLower)) {
            return CandidateKind.DIRECT_VIDEO
        }

        if (SEGMENT_OR_STATIC_PATH_REGEX.containsMatchIn(pathLower)) {
            return CandidateKind.NONE
        }

        val secFetchDest = findHeader(requestHeaders, "Sec-Fetch-Dest")?.lowercase()
        if (secFetchDest != null && secFetchDest in NON_MEDIA_FETCH_DESTS) {
            return CandidateKind.NONE
        }

        if (lower.contains(".m3u8") || HLS_QUERY_HINT_REGEX.containsMatchIn(lower)) {
            return CandidateKind.HLS
        }

        val accept = findHeader(requestHeaders, "Accept")?.lowercase().orEmpty()
        if (secFetchDest == "video" || accept.startsWith("video/")) {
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
        mediaCookie: String?
    ): List<Map<String, String>> {
        val ua = findHeader(reqHeaders, "User-Agent") ?: HttpClients.DEFAULT_UA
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
}
