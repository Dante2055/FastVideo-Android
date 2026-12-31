package com.jinbit.fastvideo.net

import android.webkit.CookieManager
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object HttpClients {
    const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 13; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /**
     * Network interceptor that prevents manually-attached first-party `Cookie` headers from leaking
     * to a different registrable domain across HTTP 301/302/307/308 redirects.
     */
    private val crossDomainCookieGuardInterceptor = Interceptor { chain ->
        val networkReq = chain.request()
        val initialUrl = networkReq.tag(InitialRequestUrlTag::class.java)?.url
        if (initialUrl != null && networkReq.header("Cookie") != null) {
            val initDom = DesktopSitePolicy.domainKeyOf(initialUrl)
            val hopDom = DesktopSitePolicy.domainKeyOf(networkReq.url.toString())
            if (initDom != null && hopDom != null && !initDom.equals(hopDom, ignoreCase = true)) {
                val stripped = networkReq.newBuilder().removeHeader("Cookie")
                val targetCookie = runCatching {
                    CookieManager.getInstance().getCookie(networkReq.url.toString())?.takeIf { it.isNotBlank() }
                }.getOrNull()
                if (targetCookie != null) {
                    stripped.header("Cookie", targetCookie)
                }
                return@Interceptor chain.proceed(stripped.build())
            }
        }
        chain.proceed(networkReq)
    }

    private class InitialRequestUrlTag(val url: String)

    val shared: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 160
            maxRequestsPerHost = 64
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(64, 3, TimeUnit.MINUTES))
            .addNetworkInterceptor(crossDomainCookieGuardInterceptor)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Dedicated low-latency client for media/subtitle sniffing probes: shares [shared]'s
     * TLS connection pool for instant socket reuse, but uses an isolated [Dispatcher] and
     * brisk 5s/6s timeouts so an active 24-thread background download or stalled CDN HEAD
     * request can never starve or delay WebView video detection.
     */
    val probe: OkHttpClient by lazy {
        val probeDispatcher = Dispatcher().apply {
            maxRequests = 48
            maxRequestsPerHost = 16
        }
        shared.newBuilder()
            .dispatcher(probeDispatcher)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    fun applyHeaders(builder: Request.Builder, headers: Map<String, String>, targetUrl: String) {
        builder.tag(InitialRequestUrlTag::class.java, InitialRequestUrlTag(targetUrl))
        val targetDomain = DesktopSitePolicy.domainKeyOf(targetUrl)
        val sourceRefUrl = headers.entries.firstOrNull {
            it.key.equals("Referer", ignoreCase = true) || it.key.equals("Origin", ignoreCase = true)
        }?.value
        val sourceDomain = DesktopSitePolicy.domainKeyOf(sourceRefUrl)

        var hasUa = false
        var hasAccept = false
        var appliedCookie = false
        for ((k, v) in headers) {
            if (v.isBlank()) continue
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            if (k.equals("Accept", ignoreCase = true)) hasAccept = true
            if (k.equals("Cookie", ignoreCase = true)) {
                // Only forward captured Cookie directly when target shares the same site (or no Referer/Origin domain differs)
                if (sourceDomain == null || targetDomain == null || sourceDomain.equals(targetDomain, ignoreCase = true)) {
                    builder.header("Cookie", v)
                    appliedCookie = true
                }
                continue
            }
            builder.header(k, v)
        }
        if (!appliedCookie && targetUrl.isNotBlank()) {
            val targetCookie = runCatching {
                CookieManager.getInstance().getCookie(targetUrl)?.takeIf { it.isNotBlank() }
            }.getOrNull()
            if (targetCookie != null) {
                builder.header("Cookie", targetCookie)
            }
        }
        if (!hasUa) {
            builder.header("User-Agent", DEFAULT_UA)
        }
        if (!hasAccept) {
            builder.header("Accept", "*/*")
        }
    }
}
