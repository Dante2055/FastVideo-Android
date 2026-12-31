package com.jinbit.fastvideo.sniffer

import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

object AdBlocker {
    @Volatile
    var enabled: Boolean = true

    private val EMPTY_BYTES = ByteArray(0)
    private val EMPTY_JSON_BYTES = "{\"data\":[],\"models\":[]}".toByteArray(Charsets.UTF_8)
    private val CORS_HEADERS = mapOf("Access-Control-Allow-Origin" to "*")

    // Never block real media / cover CDNs
    private val SAFE_MEDIA_SUFFIXES = hashSetOf(
        "surrit.com",
        "nineyu.com",
        "fourhoi.com"
    )

    // Match host prefix/substring regardless of rotated TLD (.com/.net/.org/.live/.me/.tech)
    private val BLOCKED_HOST_TOKENS = listOf(
        "doppiocdn.",
        "bcrncdn.",
        "saawsedge.",
        "edge-hls.",
        "live-edge.",
        "strpst.",
        "stripst.",
        "stripchat.",
        "xlivrdr.",
        "rmhfrtnd.",
        "mnaspm.",
        "myavlive.",
        "camschat.",
        "tscprts.",
        "tsyndicate.",
        "pxlcntr.",
        "velocecdn.",
        "hpyrdr.",
        "blcdog.",
        "rndskittytor.",
        "sunnycloudstone.",
        "ochreplatform.",
        "b2bcams.",
        "lovense.",
        "chaturbate.",
        "highwebmedia.",
        "livejasmin.",
        "awempire.",
        "dditscdn.",
        "bongacams.",
        "bcncdn.",
        "cam4.",
        "camsoda.",
        "myfreecams.",
        "jerkmate.",
        "streamate.",
        "naiadsystems.",
        "exoclick.",
        "exosrv.",
        "magsrv.",
        "realsrv.",
        "juicyads.",
        "adsterra.",
        "adsterratools.",
        "highperformanceformat.",
        "profitablecpmrate.",
        "clickadilla.",
        "wpadmngr.",
        "trafficjunky.",
        "adtng.",
        "trafficstars.",
        "hilltopads.",
        "propellerads.",
        "onclkds.",
        "adxpansion.",
        "plugrush.",
        "ero-advertising.",
        "eroadvertising.",
        "spotscenered.",
        "onclickalgo.",
        "onclickperformance.",
        "carettareagent.",
        "pallingwiddergypsied.",
        "mistymeat.",
        "kosher-replacement.",
        "illexamination.",
        "storagexhd."
    )

    private val BLOCKED_SUFFIXES = hashSetOf(
        "storagexhd.com",
        "sexad.net",
        "superchat.live",
        "irtyc.com",
        "acscdn.com",
        "usrpubtrk.com",
        "jasmin.com",
        "mmcdn.com",
        "flirt4free.com",
        "imlive.com",
        "cherry.tv",
        "amateur.tv",
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "googletagservices.com",
        "googletagmanager.com",
        "google-analytics.com",
        "analytics.google.com",
        "adservice.google.com",
        "imasdk.googleapis.com",
        "2mdn.net",
        "jads.co",
        "popads.net",
        "popcash.net",
        "a-ads.com",
        "bidgear.com",
        "outbrain.com",
        "taboola.com",
        "mgid.com",
        "revcontent.com",
        "applovin.com",
        "applvn.com",
        "vungle.com",
        "inmobi.com",
        "pangle.io",
        "pangleglobal.com",
        "ad.deepthought.industries",
        "mc.yandex.ru",
        "hm.baidu.com",
        "fclick.baidu.com",
        "pos.baidu.com",
        "cpro.baidu.com",
        "gglm.dog",
        "8x6bhgg.com",
        "u8rp6zd.com",
        "7eqcow.com",
        "coief5g.com",
        "y41gqns.com",
        "im848v4.com",
        "06k3zie.com"
    )

    private val BLOCKED_URL_KEYWORDS = listOf(
        "/api/cams",
        "/api/v4/models",
        "/api/front/models",
        "/b2b/models",
        "/popunder",
        "ad-provider",
        "tsyndicate",
        "doppiocdn",
        "bcrncdn",
        "saawsedge",
        "edge-hls",
        "strpst",
        "xlivrdr",
        "myavlive",
        "rmhfrtnd",
        "mnaspm",
        "highwebmedia",
        "naiadsystems",
        "exo_slider",
        "exo-native",
        "spot_id=",
        "utm_medium=cams",
        "utm_campaign=cams",
        "?iframeid=",
        "yloaotys"
    )

    /**
     * Domain-rotation-proof signatures for Chinese CMS anti-adblock mobile alliances (e.g. gglm.dog):
     * - `:8005/sc/<zoneId>`, `:8005/d/<zoneId>`, `:8005/cc/<zoneId>` script/config/click-hijack endpoints
     * - `:20095/<zoneId>` WebSocket remote-eval ad push channels
     * - `/cc/<zoneId>?...is_not=1&target=1` touch-hijack forced redirects on any port/domain
     */
    private val ROTATING_PORT_AD_REGEX = Regex(
        """:(?:8005/(?:sc|d|cc)/\d{2,10}|20095/\d{2,10})(?:$|[/?#])""",
        RegexOption.IGNORE_CASE
    )
    private val ROTATING_CLICK_HIJACK_PATH_REGEX = Regex(
        """/cc/\d{2,10}\?""",
        RegexOption.IGNORE_CASE
    )

    private val JS_REGEX_META = Regex("""[\\/.+*?^$\(\)\[\]\{\}|]""")

    private fun escapeForJsRegexLiteral(token: String): String =
        JS_REGEX_META.replace(token) { "\\${it.value}" }

    /**
     * Single-source-of-truth JS regex pattern dynamically compiled from [BLOCKED_HOST_TOKENS],
     * [BLOCKED_SUFFIXES], and [BLOCKED_URL_KEYWORDS] so injected WebView hooks never drift out of sync.
     */
    val jsAdRegexPattern: String by lazy {
        val parts = LinkedHashSet<String>()
        for (hostToken in BLOCKED_HOST_TOKENS) {
            val stem = hostToken.removeSuffix(".")
            // Short tokens keep trailing dot to prevent accidental class/id collisions
            val pat = if (stem.length >= 6) stem else hostToken
            parts.add(escapeForJsRegexLiteral(pat))
        }
        for (suffix in BLOCKED_SUFFIXES) {
            parts.add(escapeForJsRegexLiteral(suffix))
        }
        for (kw in BLOCKED_URL_KEYWORDS) {
            parts.add(escapeForJsRegexLiteral(kw))
        }
        parts.joinToString("|")
    }

    private fun matchesDomainSuffix(host: String, suffixes: Set<String>): Boolean {
        if (host in suffixes) return true
        var dot = host.indexOf('.')
        while (dot >= 0 && dot + 1 < host.length) {
            if (host.substring(dot + 1) in suffixes) return true
            dot = host.indexOf('.', dot + 1)
        }
        return false
    }

    private fun extractHostFast(rawUrl: String): String {
        val schemeSep = rawUrl.indexOf("://")
        if (schemeSep < 0) return ""
        val authStart = schemeSep + 3
        var authEnd = authStart
        while (authEnd < rawUrl.length) {
            val ch = rawUrl[authEnd]
            if (ch == '/' || ch == '?' || ch == '#') break
            authEnd++
        }
        if (authEnd <= authStart) return ""
        val authority = rawUrl.substring(authStart, authEnd).substringAfterLast('@')
        if (authority.startsWith('[')) {
            val close = authority.indexOf(']')
            return if (close > 1) authority.substring(1, close).lowercase() else ""
        }
        return authority.substringBefore(':').lowercase()
    }

    fun isAdUri(uri: Uri?, rawUrl: String? = uri?.toString()): Boolean {
        if (!enabled || rawUrl.isNullOrBlank()) return false
        val host = uri?.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: extractHostFast(rawUrl)
        if (host.isNotEmpty() && matchesDomainSuffix(host, SAFE_MEDIA_SUFFIXES)) {
            return false
        }
        if (host.isNotEmpty()) {
            if ( matchesDomainSuffix(host, BLOCKED_SUFFIXES)) return true
            if (BLOCKED_HOST_TOKENS.any { host.contains(it) }) return true
        }
        val lower = rawUrl.lowercase()
        if (BLOCKED_URL_KEYWORDS.any { lower.contains(it) }) return true
        if (ROTATING_PORT_AD_REGEX.containsMatchIn(lower)) return true
        if (lower.contains("is_not=") && lower.contains("target=") &&
            ROTATING_CLICK_HIJACK_PATH_REGEX.containsMatchIn(lower)
        ) {
            return true
        }
        // Rotating-domain AdCash anti-adblock popunder payload (/gd/<zoneId>?md=eyJ...)
        return lower.contains("/gd/") && lower.contains("?md=eyj")
    }

    fun isAdUrl(url: String?): Boolean {
        if (!enabled || url.isNullOrBlank()) return false
        val parsed = try {
            Uri.parse(url)
        } catch (_: Exception) {
            null
        }
        return isAdUri(parsed, url)
    }

    fun shouldBlockNavigation(currentPageUrl: String?, targetUrl: String?): Boolean {
        if (targetUrl.isNullOrBlank()) return false
        val trimmed = targetUrl.trim()
        // Always prevent main-frame navigation to non-HTTP(S) schemes (e.g. bilibili://, snssdk://)
        // regardless of AdBlocker toggle so WebView never renders net::ERR_UNKNOWN_URL_SCHEME.
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return true
        }
        if (!enabled) return false
        if (isAdUrl(trimmed)) return true
        val lower = trimmed.lowercase()
        if (lower.contains("/out/") || lower.contains("aff_id=") || lower.contains("popunder=")) {
            return true
        }
        if (!currentPageUrl.isNullOrBlank()) {
            try {
                val curHost = (Uri.parse(currentPageUrl)?.host?.takeIf { it.isNotEmpty() }
                    ?: extractHostFast(currentPageUrl)).lowercase().removePrefix("www.")
                val dstHost = (Uri.parse(trimmed)?.host?.takeIf { it.isNotEmpty() }
                    ?: extractHostFast(trimmed)).lowercase().removePrefix("www.")
                if (curHost.isNotBlank() && dstHost.isNotBlank() && curHost != dstHost) {
                    if (dstHost.contains("live") && (dstHost.contains("cam") || dstHost.contains("girl") || dstHost.contains("chat"))) {
                        return true
                    }
                }
            } catch (_: Exception) {
            }
        }
        return false
    }

    fun emptyResponse(url: String? = null): WebResourceResponse {
        val lower = url?.lowercase().orEmpty()
        if (lower.contains("/api/") || lower.endsWith(".json")) {
            return WebResourceResponse(
                "application/json",
                "utf-8",
                200,
                "OK",
                CORS_HEADERS,
                ByteArrayInputStream(EMPTY_JSON_BYTES)
            )
        }
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            204,
            "No Content",
            CORS_HEADERS,
            ByteArrayInputStream(EMPTY_BYTES)
        )
    }
}
