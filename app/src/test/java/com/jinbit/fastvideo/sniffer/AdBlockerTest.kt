package com.jinbit.fastvideo.sniffer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdBlockerTest {

    @Test
    fun `blocks known and rotating-domain port 8005 anti-adblock scripts and XHR configs`() {
        assertTrue(AdBlocker.isAdUrl("https://18613g.u8rp6zd.com:8005/sc/8613?n=yloaotys"))
        assertTrue(AdBlocker.isAdUrl("https://18613gc.8x6bhgg.com:8005/d/8613?c=1&n=yloaotys"))
        assertTrue(AdBlocker.isAdUrl("https://0107gc.7eqcow.com:8005/d/8613?t=0.41827"))
        assertTrue(AdBlocker.isAdUrl("https://img.coief5g.com/a9b8c7d6"))

        // Even when the ad network rotates to brand-new random domains tomorrow:
        assertTrue(AdBlocker.isAdUrl("https://258613g.brandnewrandom99.xyz:8005/sc/8613?foo=bar"))
        assertTrue(AdBlocker.isAdUrl("https://0999gc.freshdomain123.top:8005/d/9912?t=0.88"))
        assertTrue(AdBlocker.isAdUrl("wss://1be2e750b6416f41gw.newpushhost.net:20095/8613"))
    }

    @Test
    fun `blocks touch-hijack click redirect URLs across rotating domains`() {
        val pageUrl = "https://www.kanmovie.com.cn/detail/www.huyaapi.com~159987"
        val hijackWithPort = "https://17356890008613gc.unknownhost77.com:8005/cc/8613?abc=def&is_not=1&target=1"
        val hijackDefaultPort = "https://click.unknownhost77.com/cc/8613?xyz=123&ty=2&is_not=1&target=1"

        assertTrue(AdBlocker.isAdUrl(hijackWithPort))
        assertTrue(AdBlocker.isAdUrl(hijackDefaultPort))
        assertTrue(AdBlocker.shouldBlockNavigation(pageUrl, hijackWithPort))
        assertTrue(AdBlocker.shouldBlockNavigation(pageUrl, hijackDefaultPort))
    }

    @Test
    fun `never blocks legitimate HLS and TS streams on non-standard ports or normal navigation`() {
        val pageUrl = "https://www.kanmovie.com.cn/detail/www.huyaapi.com~159987"
        assertFalse(AdBlocker.isAdUrl("https://1080p.huyall.com/play/epY97BXa/index.m3u8"))
        assertFalse(AdBlocker.isAdUrl("https://c.baisiweiting.com:18443/hls/1004/20261120/4623748/plist0.ts"))
        assertFalse(AdBlocker.isAdUrl("https://play.ly166.com:65/videos/20261231/6b35f197fc050207356f6cd8/3aeg6a/index.m3u8"))
        assertFalse(AdBlocker.isAdUrl("https://www.kanmovie.com.cn/api/detail-snapshot?id=www.huyaapi.com~159987"))
        assertFalse(AdBlocker.shouldBlockNavigation(pageUrl, "https://www.kanmovie.com.cn/play/www.huyaapi.com~159987"))
    }
}
