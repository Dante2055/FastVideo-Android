package com.jinbit.fastvideo.net

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.util.Locale

/**
 * Pure JVM-testable policy for Desktop Site ("电脑版网站") mode:
 * 1. Registrable domain key normalization (`gdcic.net`, `ejkedu.com`, `gd.gov.cn`) for per-site memory.
 * 2. Smart mobile-intercept URL recovery (e.g. `agzx.ejkedu.com/agryjxjy/h5-tip` -> `/agryjxjy/`,
 *    SPA `#/mobileTip` routes, DOM `"请到电脑端打开 https://..."` hints, and 302 pre-redirect entry URLs).
 * 3. Desktop Windows Chrome 131 User-Agent, `navigator.platform` / `navigator.userAgentData` overrides,
 *    and `1280px` desktop viewport pinning so Nuxt/Vue/React desktop portals render full wide layouts.
 */
object DesktopSitePolicy {

    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    const val DESKTOP_VIEWPORT_WIDTH = 1280

    private val IPV4_REGEX = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")
    private val TWO_PART_COUNTRY_SUFFIXES = hashSetOf(
        "com.cn", "net.cn", "gov.cn", "org.cn", "edu.cn", "ac.cn",
        "com.hk", "edu.hk", "gov.hk", "org.hk",
        "com.tw", "edu.tw", "gov.tw", "org.tw",
        "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp",
        "co.uk", "org.uk", "gov.uk", "ac.uk",
        "co.kr", "or.kr", "go.kr",
        "com.au", "com.sg", "com.my"
    )

    private val MOBILE_TRAP_PATH_SUFFIX_REGEX = Regex(
        "(?:/)(?:h5[-_]?tip|mobile[-_]?tip|pc[-_]?tip|wap[-_]?tip|only[-_]?pc|not[-_]?pc|err[-_]?mobile)/?$",
        RegexOption.IGNORE_CASE
    )
    private val MOBILE_TRAP_HASH_REGEX = Regex(
        "#/(?:h5[-_]?tip|mobile[-_]?tip|pc[-_]?tip|wap[-_]?tip|only[-_]?pc)(?:[/?].*)?$",
        RegexOption.IGNORE_CASE
    )
    private val MOBILE_REDIRECT_PATH_HINT_REGEX = Regex(
        "(?:^|/)(?:h5|wap|mobile|m|h5[-_]?tip|mobile[-_]?tip)(?:/|$)",
        RegexOption.IGNORE_CASE
    )
    private val EXPLICIT_HTTP_URL_REGEX = Regex(
        "https?://[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+",
        RegexOption.IGNORE_CASE
    )

    fun domainKeyOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        val parsedHttpUrl = trimmed.toHttpUrlOrNull()
        parsedHttpUrl?.topPrivateDomain()?.takeIf { it.isNotBlank() }?.let {
            return it.lowercase(Locale.ROOT)
        }

        val rawHost = (parsedHttpUrl?.host ?: runCatching { URI(trimmed).host }.getOrNull())
            ?.trim()
            ?.trimEnd('.')
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
            ?: extractHostFallback(trimmed)
            ?: return null

        if (rawHost == "localhost" || IPV4_REGEX.matches(rawHost) || rawHost.contains(':')) {
            return rawHost.removeSurrounding("[", "]")
        }

        val stripped = when {
            rawHost.startsWith("www.") && rawHost.count { it == '.' } >= 2 -> rawHost.removePrefix("www.")
            rawHost.startsWith("m.") && rawHost.count { it == '.' } >= 2 -> rawHost.removePrefix("m.")
            rawHost.startsWith("wap.") && rawHost.count { it == '.' } >= 2 -> rawHost.removePrefix("wap.")
            rawHost.startsWith("mobile.") && rawHost.count { it == '.' } >= 2 -> rawHost.removePrefix("mobile.")
            else -> rawHost
        }

        val labels = stripped.split('.').filter { it.isNotEmpty() }
        if (labels.size <= 2) return stripped
        val lastTwo = "${labels[labels.size - 2]}.${labels.last()}"
        return if (lastTwo in TWO_PART_COUNTRY_SUFFIXES && labels.size >= 3) {
            "${labels[labels.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    fun shouldUseDesktopMode(
        targetUrl: String,
        savedDesktopDomains: Set<String>,
        inheritFromActiveDesktopTab: Boolean
    ): Boolean {
        if (inheritFromActiveDesktopTab) return true
        val key = domainKeyOf(targetUrl) ?: return false
        return key in savedDesktopDomains
    }

    /**
     * Extracts an explicit desktop portal URL if the webpage body is a short mobile-block notice
     * such as `"请到电脑端打开网页学习 https://agzx.ejkedu.com/agryjxjy/"`.
     */
    fun extractDesktopUrlFromBlockNotice(pageText: String?, currentUrl: String): String? {
        if (pageText.isNullOrBlank()) return null
        val compact = pageText.trim()
        if (compact.length > 1600) return null
        val hasDesktopPrompt = compact.contains("电脑端") ||
            compact.contains("电脑上打开") ||
            compact.contains("电脑浏览器") ||
            compact.contains("PC端", ignoreCase = true) ||
            compact.contains("电脑打开") ||
            compact.contains("桌面端")
        if (!hasDesktopPrompt) return null

        val candidate = EXPLICIT_HTTP_URL_REGEX.find(compact)?.value
            ?.trimEnd('.', ',', ';', ')', ']', '>', '。', '，', '；', '）')
            ?: return null
        if (candidate.equals(currentUrl.trim(), ignoreCase = true)) return null
        return candidate
    }

    /**
     * Resolves the clean URL to load when switching a tab from Mobile Mode into Desktop Mode,
     * escaping server-side `302 -> /h5-tip` or `#/mobileTip` dead-end block routes automatically.
     */
    fun resolveDesktopReloadUrl(
        currentUrl: String,
        lastRequestedEntryUrl: String? = null,
        domNoticeText: String? = null
    ): String {
        val cleanCur = currentUrl.trim()
        if (cleanCur.isEmpty()) return cleanCur

        // 1. Explicit URL printed inside a "请到电脑端打开 https://..." block notice
        extractDesktopUrlFromBlockNotice(domNoticeText, cleanCur)?.let { return it }

        // 2. Pre-redirect entry URL recovery when server 302-redirected a deep link to /h5-tip, /h5/, or m.<domain>
        val pre = lastRequestedEntryUrl?.trim().orEmpty()
        if (pre.isNotEmpty() && !pre.equals(cleanCur, ignoreCase = true)) {
            val curKey = domainKeyOf(cleanCur)
            val preKey = domainKeyOf(pre)
            if (curKey != null && curKey == preKey) {
                val curPathAndHost = cleanCur.removePrefix("https://").removePrefix("http://")
                val prePathAndHost = pre.removePrefix("https://").removePrefix("http://")
                val preIsClean = !MOBILE_TRAP_PATH_SUFFIX_REGEX.containsMatchIn(prePathAndHost.substringBefore('?')) &&
                    !MOBILE_TRAP_HASH_REGEX.containsMatchIn(pre)
                if (preIsClean && (
                        MOBILE_TRAP_PATH_SUFFIX_REGEX.containsMatchIn(cleanCur.substringBefore('#').substringBefore('?')) ||
                            MOBILE_TRAP_HASH_REGEX.containsMatchIn(cleanCur) ||
                            MOBILE_REDIRECT_PATH_HINT_REGEX.containsMatchIn(curPathAndHost) ||
                            curPathAndHost.startsWith("m.", true) ||
                            curPathAndHost.startsWith("wap.", true)
                        )
                ) {
                    return pre
                }
            }
        }

        // 3. SPA hash mobile-block route (e.g. https://site.com/app/#/h5-tip -> https://site.com/app/#/)
        if (MOBILE_TRAP_HASH_REGEX.containsMatchIn(cleanCur)) {
            return cleanCur.replace(MOBILE_TRAP_HASH_REGEX, "#/")
        }

        // 4. Path mobile-block route (e.g. https://agzx.ejkedu.com/agryjxjy/h5-tip -> https://agzx.ejkedu.com/agryjxjy/)
        val noHash = cleanCur.substringBefore('#')
        val qIdx = noHash.indexOf('?')
        val pathOnly = if (qIdx >= 0) noHash.substring(0, qIdx) else noHash
        val querySuffix = if (qIdx >= 0) noHash.substring(qIdx) else ""
        if (MOBILE_TRAP_PATH_SUFFIX_REGEX.containsMatchIn(pathOnly)) {
            return pathOnly.replace(MOBILE_TRAP_PATH_SUFFIX_REGEX, "/") + querySuffix
        }

        return cleanCur
    }

    /**
     * JS snippet injected when Desktop Mode is active for the current tab:
     * - Spoofs `navigator.platform` (`Win32`), `navigator.maxTouchPoints` (`0`), and `navigator.userAgentData`
     *   (`mobile: false, platform: 'Windows'`) so modern client-side checks match Desktop Chrome.
     * - Pins `<meta name="viewport">` to `width=1280, user-scalable=yes` (including across Nuxt/Vue
     *   `vue-meta` hydration mutations) so Android WebView scales the full 1280px PC layout to screen width.
     */
    fun buildDesktopEnvironmentJs(viewportWidth: Int = DESKTOP_VIEWPORT_WIDTH): String {
        return """
            try {
                if (!window.__fvDesktopEnvApplied) {
                    window.__fvDesktopEnvApplied = true;
                    try {
                        Object.defineProperty(navigator, 'platform', { get: function() { return 'Win32'; }, configurable: true });
                    } catch(e) {}
                    try {
                        Object.defineProperty(navigator, 'maxTouchPoints', { get: function() { return 0; }, configurable: true });
                    } catch(e) {}
                    try {
                        Object.defineProperty(navigator, 'vendor', { get: function() { return 'Google Inc.'; }, configurable: true });
                    } catch(e) {}
                    try {
                        var desktopUaData = {
                            brands: [
                                { brand: 'Google Chrome', version: '131' },
                                { brand: 'Chromium', version: '131' },
                                { brand: 'Not_A Brand', version: '24' }
                            ],
                            mobile: false,
                            platform: 'Windows',
                            getHighEntropyValues: function() {
                                return Promise.resolve({
                                    architecture: 'x86',
                                    bitness: '64',
                                    brands: this.brands,
                                    mobile: false,
                                    model: '',
                                    platform: 'Windows',
                                    platformVersion: '15.0.0',
                                    uaFullVersion: '131.0.0.0'
                                });
                            },
                            toJSON: function() {
                                return { brands: this.brands, mobile: false, platform: 'Windows' };
                            }
                        };
                        Object.defineProperty(navigator, 'userAgentData', { get: function() { return desktopUaData; }, configurable: true });
                    } catch(e) {}
                }
                function enforceDesktopViewport() {
                    var head = document.head || document.getElementsByTagName('head')[0];
                    if (!head) return;
                    var targetContent = 'width=$viewportWidth, user-scalable=yes';
                    var metas = head.querySelectorAll('meta[name="viewport"]');
                    if (metas && metas.length > 0) {
                        for (var i = 0; i < metas.length; i++) {
                            if (metas[i].getAttribute('content') !== targetContent) {
                                metas[i].setAttribute('content', targetContent);
                            }
                        }
                    } else {
                        var m = document.createElement('meta');
                        m.setAttribute('name', 'viewport');
                        m.setAttribute('content', targetContent);
                        head.appendChild(m);
                    }
                }
                enforceDesktopViewport();
                if (!window.__fvDesktopVpObserved && document.documentElement) {
                    window.__fvDesktopVpObserved = true;
                    document.addEventListener('DOMContentLoaded', enforceDesktopViewport);
                    var vpMo = new MutationObserver(function() { enforceDesktopViewport(); });
                    vpMo.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['content'] });
                }
            } catch(e) {}
        """.trimIndent()
    }

    private fun extractHostFallback(url: String): String? {
        val sep = url.indexOf("://")
        if (sep < 0) return null
        val authStart = sep + 3
        var authEnd = authStart
        while (authEnd < url.length) {
            val ch = url[authEnd]
            if (ch == '/' || ch == '?' || ch == '#') break
            authEnd++
        }
        if (authEnd <= authStart) return null
        val authority = url.substring(authStart, authEnd).substringAfterLast('@')
        if (authority.isEmpty()) return null
        if (authority.startsWith('[')) {
            val close = authority.indexOf(']')
            return if (close > 1) authority.substring(1, close).lowercase(Locale.ROOT) else null
        }
        return authority.substringBefore(':').trimEnd('.').lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
    }
}
