package com.vlesscardvpn.core

import kotlinx.coroutines.flow.MutableStateFlow

/** Shared VPN status (service and UI live in one process). */
object Tunnel {
    enum class State { IDLE, CONNECTING, CONNECTED, ERROR }
    data class Status(
        val state: State = State.IDLE,
        val message: String = "",
        val route: String = "",           // what carries the traffic, e.g. "3 сервера · самый быстрый"
        val check: String = "",           // result of the end-to-end check through 127.0.0.1:socks
        val checkOk: Boolean? = null,
        val since: Long = 0,
        val privacy: RoutePrivacy? = null,
        val activeRoute: SpeedSweep.Active? = null,
    )
    val status = MutableStateFlow(Status())
    @Volatile var byeDpiPort: Int? = null
    /** Running VPN's local SOCKS listener (random port + login in stealth mode); null when disconnected. */
    @Volatile var socks: com.vlesscardvpn.xray.SocksAuth? = null
    /** Running core's SOCKS uplink for Tor's bridges (routed to VLESS, never into Tor); null without Tor in the config. */
    @Volatile var torUplink: Int? = null
    /** Keys only in process memory; never logged or persisted here. Avoid probe peer-roaming. */
    @Volatile var wireguardKeys: Set<String> = emptySet()
    @Volatile var dpiLabel: String = ""
    /** «Умный YouTube» is on in the running connection (YouTube through the DPI bypass, the rest through the servers). */
    @Volatile var ytViaDpi: Boolean = false
    /** Traffic of the app (Xray) at connect: the home screen shows what went through the VPN in this session. */
    @Volatile var rx0: Long = 0
    @Volatile var tx0: Long = 0
    /** «Пауза»: time (ms) when the VPN switches itself back on; 0 = no pause. */
    val pausedUntil = MutableStateFlow(0L)
}
