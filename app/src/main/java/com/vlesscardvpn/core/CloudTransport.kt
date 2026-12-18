package com.vlesscardvpn.core

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.dnsoverhttps.DnsOverHttps
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** PUBLIC control-plane data only. Never accepts arbitrary URLs or a private backup token. */
object CloudTransport {
    data class Download(val text: String?, val etag: String?, val unchanged: Boolean)
    private val http by lazy { OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(2500, TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build() }
    private val doh by lazy { http.newBuilder().dns(DnsOverHttps.Builder().client(http).url("https://cloudflare-dns.com/dns-query".toHttpUrl())
        .bootstrapDnsHosts(InetAddress.getByAddress(byteArrayOf(1,1,1,1)), InetAddress.getByAddress(byteArrayOf(1,0,0,1))).build()).build() }
    fun urls(path: String): List<String> {
        require(path in setOf("speed.json", "cloud.json", "cloud-manifest.json"))
        return listOf("https://raw.githubusercontent.com/Bugaga31/vless-card-vpn-app/servers/$path",
            "https://cdn.jsdelivr.net/gh/Bugaga31/vless-card-vpn-app@servers/$path")
    }
    fun fetch(ctx: Context, path: String, etag: String? = null, valid: (String) -> Unit): Download {
        // No network at all: neither raw.githubusercontent, nor jsDelivr, nor the SOCKS fallback can
        // answer. Fail at once instead of burning seconds of timeouts (and never start the local
        // ByeDPI proxy for a download that cannot succeed).
        check(Net.underlying(ctx) != null) { "нет сети" }
        val urls = urls(path)
        fun request(client: OkHttpClient, url: String, tag: String?): Download {
            return client.newCall(Request.Builder().url(url).apply { if (tag != null) header("If-None-Match", tag) }.build()).execute().use { r ->
                if (r.code == 304 && tag != null) return@use Download(null, tag, true)
                check(r.code == 200) { "Cloud HTTP ${r.code}" }
                val text = r.body!!.byteStream().use { String(BoundedInput.read(it, 2 * 1024 * 1024)) }
                valid(text); Download(text, if (url == urls.first()) r.header("ETag") else null, false)
            }
        }
        if (RoutePrivacy.required()) return request(RoutePrivacy.throughTunnel(http), urls.first(), etag)
        for ((client,url,tag) in listOf(Triple(doh,urls[0],etag),Triple(http,urls[1],null),Triple(http,urls[0],etag))) {
            runCatching { request(client,url,tag) }.getOrNull()?.let { return it }
        }
        val ports = (listOfNotNull(Tunnel.socks?.port, Tunnel.byeDpiPort) + Warp.extraSocks).distinct().take(3)
        for (port in ports) {
            runCatching { request(http.newBuilder().proxy(Proxy(Proxy.Type.SOCKS,InetSocketAddress("127.0.0.1",port))).build(),urls[0],etag) }
                .getOrNull()?.let { return it }
        }
        // A temporary local ByeDPI fallback only when power policy and the user's auto-optimisation setting permit it.
        if (Store.state.value.settings.autoOptimize && PhonePower.refresh(ctx).allowLight) {
            val proxy = DpiProxy(ctx)
            try {
                if (proxy.available(DpiEngine.BYEDPI)) {
                    val port = kotlinx.coroutines.runBlocking { proxy.start(DpiStrategies.CASCADE, Store.state.value.settings.byeDpiSni) }
                    return request(http.newBuilder().proxy(Proxy(Proxy.Type.SOCKS,InetSocketAddress("127.0.0.1",port))).build(),urls[0],etag)
                }
            } finally { proxy.close() }
        }
        error("Public cloud unavailable; keep last known cache")
    }
}
