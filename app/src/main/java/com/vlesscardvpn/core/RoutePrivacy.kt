package com.vlesscardvpn.core

import com.vlesscardvpn.model.Settings
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy

/** What the core was actually configured to do. Never infer IP location or ISP billing. */
data class RoutePrivacy(val strict: Boolean, val shortList: Boolean, val geo: Boolean, val autoDns: Boolean) {
    val directRu get() = shortList || geo

    companion object {
        fun from(s: Settings) = RoutePrivacy(
            strict = s.tunnelOnly,
            shortList = RuWhitelistPolicy.domains(s).isNotEmpty(),
            geo = RuGeoPolicy.enabled(s),
            autoDns = s.tunnelOnly || s.dnsAuto
        )

        // This app is outside its own TUN. Do not retry these downloads on the physical
        // network while strict routing is selected or a strict session is still running.
        fun requiresTunnel(requested: Boolean, applied: RoutePrivacy?) = requested || applied?.strict == true
        fun required() = requiresTunnel(Store.state.value.settings.tunnelOnly, Tunnel.status.value.privacy)

        fun throughTunnel(base: OkHttpClient): OkHttpClient {
            val status = Tunnel.status.value
            val port = Tunnel.socks?.port
            if (status.state != Tunnel.State.CONNECTED || status.privacy?.strict != true || port == null)
                throw java.io.IOException("Для загрузки подключите VPN со строгим маршрутом")
            return base.newBuilder()
                .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
                .followSslRedirects(false).build()
        }
    }
}
