package com.vlesscardvpn.core

import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Warmup: after the tunnel comes up, quietly open and close the first TLS handshake
 * to the domains the user is about to need (YouTube, Discord media, Telegram).
 * The provider's DNS cache, our own resolver cache and TCP/TLS session resumption
 * make the *first* real request noticeably faster — the video starts sooner,
 * the Discord voice gateway connects faster. Traffic cost: ~1–2 KB total, one-shot.
 */
object Warmup {
    /** Domains warmed through the tunnel (browser-side TLS via SOCKS; UDP stays untouched). */
    val VIDEO = listOf(
        // 1.2.299: the real video edge host joins the TLS warm-up (the DNS warm list already
        // carries it): its handshake is what the first video request waits on, not the redirector.
        "www.youtube.com", "i.ytimg.com", "redirector.googlevideo.com",
        "rr1---sn-4g5e6nzz.googlevideo.com",
        "youtubei.googleapis.com", "play.google.com",
    )
    val SOCIAL = listOf(
        "gateway.discord.gg", "cdn.discordapp.com", "media.discordapp.net",
        "web.telegram.org", "venus.web.telegram.org",
    )
    val GENERAL = listOf("www.google.com", "www.gstatic.com", "fonts.gstatic.com")

    /**
     * Domains worth warming for the current settings. Pure: no network calls —
     * the VPN service performs the actual warm-up.
     */
    fun plan(settings: com.vlesscardvpn.model.Settings): List<String> {
        val list = mutableListOf<String>()
        list += VIDEO
        val social = setOf("discord", "telegram", "instagram")
        if (settings.services.isEmpty() || settings.services.intersect(social).isNotEmpty()) list += SOCIAL
        list += GENERAL
        // 1.2.306: the warm list widens 14 -> 16: two more domains get their DNS+TLS warmed inside
        // the same parallel budget, so first screens on cold start stay fast as the queue grows.
        return list.distinct().filter { d -> d.split(".").size >= 2 && d.length <= 253 }.take(16)
    }

    /**
     * One-shot TLS warm-up through the SOCKS tunnel: DNS + handshake, then close. ~1–2 KB per domain.
     * Parallel: all first screens (YouTube, Discord, Telegram) are warm within
     * one handshake time, not after a long queue. Domains are already ordered most-wanted first.
     */
    suspend fun warm(port: Int, domains: List<String>, parallel: Int = 8): Unit = withContext(kotlinx.coroutines.Dispatchers.IO) {
        // 1.2.207: the parallel cap comes from the caller (phone-power realParallel), so the
        // TLS warm-up respects the same concurrency ceiling the DNS warm-up already obeys.
        // 1.2.292: the internal cap rises 4 -> 8. PhonePower admits realParallel=10 on a healthy
        // phone, but this ceiling truncated it to 4, so 14 domains warmed in ~4 handshakes waves;
        // at 8 they finish in ~2 waves and the first screens are warm sooner. The phone-power
        // gate still decides whether the warm-up runs at all; only its width when it does changes.
        // 1.2.295: the cap rises 8 -> 10 to match PhonePower's realParallel=10 ceiling, so on a
        // healthy phone the 14 domains now finish in ONE wave instead of two (8+6) and the first
        // screens are warm a whole handshake-time sooner. The gate and the phone-power decision
        // are untouched; only the wave width when it does run changes.
        val sem = kotlinx.coroutines.sync.Semaphore(parallel.coerceIn(1, 10))
        domains.map { d -> launch { sem.withPermit { warmOne(port, d) } } }.forEach { it.join() }
    }

    private fun kotlinx.coroutines.CoroutineScope.warmOne(port: Int, d: String) {
        try {
            val proxy = java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", port))
            val s = java.net.Socket(proxy)
            try {
                s.soTimeout = 4000
                s.connect(java.net.InetSocketAddress.createUnresolved(d, 443), 4000)
                val f = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
                val tls = f.createSocket(s, d, 443, true) as javax.net.ssl.SSLSocket
                tls.startHandshake()
                tls.close()
            } finally {
                s.close()
            }
        } catch (t: Throwable) {
        }
    }
}
