package com.vlesscardvpn.xray

import com.vlesscardvpn.model.Balance
import com.vlesscardvpn.model.Mode
import com.vlesscardvpn.model.Server
import com.vlesscardvpn.model.Settings
import org.json.JSONArray
import org.json.JSONObject

/** Local SOCKS listener of the running VPN (random port + login/password in stealth mode). */
data class SocksAuth(val port: Int, val user: String = "", val pass: String = "") { val auth: Boolean get() = user.isNotEmpty() }

/** Builds Xray-core JSON configs. Pure (no Android APIs) so it is covered by JVM tests and `xray run -test`. */
object XrayConfigBuilder {
    const val BYEDPI_TAG = "byedpi"
    const val PROXY_PREFIX = "proxy-"
    const val WARP_CHAIN = "warp-chain"
    const val TOR_TAG = "tor"
    const val TOR_UPLINK_INBOUND = "tor-uplink"
    /** A VPN config built from [settings0] carries Tor's outbound and both uplinks (HTTP for the daemon, SOCKS for its bridges). */
    fun torUplinks(settings0: Settings): Boolean = torOn(com.vlesscardvpn.core.ServerOnlyPolicy.normalize(settings0))
    private fun torOn(settings: Settings): Boolean = com.vlesscardvpn.tor.TorRoutePolicy.active(settings) || settings.torRotation
    const val TOR_PT_UPLINK_INBOUND = "tor-pt-uplink"
    const val RU_DNS = "77.88.8.8"
    val DNS_FALLBACKS = listOf("https://8.8.8.8/dns-query", "https://9.9.9.9/dns-query", "8.8.8.8", "1.1.1.1")
    /** DoH/DoT names resolved without asking anyone (Private DNS and «свой DNS» by name work even when DNS is broken). */
    val DNS_HOSTS = mapOf("dns.google" to "8.8.8.8", "cloudflare-dns.com" to "1.1.1.1", "one.one.one.one" to "1.1.1.1",
        "dns.quad9.net" to "9.9.9.9", "dns.adguard-dns.com" to "94.140.14.14", "common.dot.dns.yandex.net" to "77.88.8.8")
    /**
     * «Гибрид» domains for the DPI bypass, without Telegram: its addresses are blocked by IP in Russia, a DPI trick
     * cannot help there (media from cdn*.telesco.pe hung), so Telegram always goes through the servers.
     */
    fun hybridDomains(settings: com.vlesscardvpn.model.Settings): List<String> = settings.hybridDomains.filterNot { it in TELEGRAM_DOMAINS }
    val TELEGRAM_DOMAINS = setOf("geosite:telegram", "domain:t.me", "domain:telegram.org", "domain:telesco.pe", "domain:telegram.me")

    /** Heavy traffic (video): YouTube and its video / picture CDNs. */
    val HEAVY_DOMAINS = listOf("geosite:youtube", "domain:googlevideo.com", "domain:ytimg.com", "domain:ggpht.com", "domain:youtube.com", "domain:youtu.be")

    /** Indices of the servers for heavy traffic: really measured download ≥ 60% of the fastest, YouTube not failed, at most 2. */
    fun heavyOf(kbps: List<Int>, yt: List<Boolean?>): Set<Int> {
        if (kbps.size < 2) return emptySet()
        // A very fast server that failed YouTube must not raise the threshold for the usable ones.
        val usable = kbps.indices.filter { kbps[it] > 0 && yt.getOrNull(it) != false }
        val best = usable.maxOfOrNull { kbps[it] } ?: return emptySet()
        return usable.filter { kbps[it].toLong() * 10 >= best.toLong() * 6 }
            .sortedByDescending { kbps[it] }.take(2).toSet()
    }

    val RU_DOMAINS = listOf("geosite:category-ru", "domain:ru", "domain:su", "domain:xn--p1ai")
    private val IPV4_LITERAL = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    /** Ad servers of YouTube / Google ads (banners, ad SDK, ad stats). Pre-rolls inside the YouTube app come from the same
     *  servers as the video itself — no VPN can cut those without breaking video. */
    val YT_ADS = listOf("full:ads.youtube.com", "full:pagead2.googlesyndication.com", "full:googleads.g.doubleclick.net",
        "full:pubads.g.doubleclick.net", "full:securepubads.g.doubleclick.net", "full:ad.doubleclick.net", "full:static.doubleclick.net",
        "full:pagead.googlesyndication.com", "full:adservice.google.com", "full:admob.googleapis.com", "full:imasdk.googleapis.com", "full:googleadservices.com", "full:www.googleadservices.com", "full:tpc.googlesyndication.com")    /** Telemetry beacons + crash trackers: apps phone home even when «everything else is direct». */
    /** Telemetry beacons and ad identities, not user content; blocked when the anti-tracker switch is on. */
    val TRACKERS = listOf("full:app-measurement.com", "full:app-measurement-admob.googleapis.com", "full:crashlytics.com", "full:crashlyticsreports-pa.googleapis.com",
        "full:update.crashlytics.com", "full:report.crashlytics.com", "full:sentry.io", "full:ingest.sentry.io", "full:o1069899.ingest.sentry.io",
        "full:api.amplitude.com", "full:api2.amplitude.com", "full:app.appsflyer.com", "full:sdk.adjust.com",
        "full:mobile-events-gw.android.googleservices.com", "full:firebaseremoteconfig.googleapis.com", "full:analytics.tiktok.com", "full:app-analytics.vk.com",
        "full:ads.yahoo.com", "full:graph.facebook.com", "full:pixel.facebook.com", "full:ctldl.windowsupdate.com", "full:dc.ads.linkedin.com")
    private fun arr(vararg v: Any): JSONArray = JSONArray().apply { v.forEach { put(it) } }
    private fun csv(s: String) = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** Proxy outbound for [s] with masking [mask] (per outbound, so many masks work at once). */
    fun outbound(s: Server, tag: String, mask: Mask?, mux: Boolean = false): JSONObject {
        if (s.protocol == "xray") return JSONObject(s.extra).put("tag", tag)
        val o = JSONObject().put("tag", tag)
        when (s.protocol) {
            "wireguard" -> o.put("protocol", "wireguard").put("settings", JSONObject().put("secretKey", s.secret)
                .put("address", JSONArray(csv(s.localAddress).ifEmpty { listOf("172.16.0.2/32") }))
                .put("peers", arr(JSONObject().put("publicKey", s.pbk).put("endpoint", (if (':' in s.address) "[${s.address}]" else s.address) + ":${s.port}")
                    .put("keepAlive", 25).apply { if (s.psk.isNotEmpty()) put("preSharedKey", s.psk) }))
                .put("mtu", if (s.mtu > 0) s.mtu else 1280).put("noKernelTun", true)
                .apply { csv(s.reserved).mapNotNull { it.toIntOrNull() }.takeIf { it.size == 3 }?.let { put("reserved", JSONArray(it)) } })
            "socks" -> o.put("protocol", "socks").put("settings", JSONObject().put("address", s.address).put("port", s.port)
                .apply { if (s.user.isNotEmpty() || s.secret.isNotEmpty()) put("user", s.user).put("pass", s.secret) })
            "vless" -> o.put("protocol", "vless").put("settings", JSONObject().put("vnext", arr(JSONObject()
                .put("address", s.address).put("port", s.port).put("users", arr(JSONObject().put("id", s.secret)
                    .put("encryption", s.encryption.ifEmpty { "none" }).put("level", 0).apply { if (s.flow.isNotEmpty()) put("flow", s.flow) })))))
            "vmess" -> o.put("protocol", "vmess").put("settings", JSONObject().put("vnext", arr(JSONObject()
                .put("address", s.address).put("port", s.port).put("users", arr(JSONObject().put("id", s.secret)
                    .put("security", s.method.ifEmpty { "auto" }).put("level", 0))))))
            "trojan" -> o.put("protocol", "trojan").put("settings", JSONObject().put("servers", arr(JSONObject()
                .put("address", s.address).put("port", s.port).put("password", s.secret).put("level", 0))))
            "shadowsocks" -> o.put("protocol", "shadowsocks").put("settings", JSONObject().put("servers", arr(JSONObject()
                .put("address", s.address).put("port", s.port).put("password", s.secret)
                .put("method", if (s.method == "plain") "none" else s.method).put("level", 0))))
            "hysteria2" -> o.put("protocol", "hysteria").put("settings", JSONObject().put("version", 2)
                .put("address", s.address).put("port", s.port))
            else -> throw IllegalArgumentException("unsupported protocol ${s.protocol}")
        }
        o.put("streamSettings", stream(s, mask))
        if ((mux || mask?.mux == true) && muxable(s)) o.put("mux", JSONObject().put("enabled", true).put("concurrency", 8)
            .put("xudpConcurrency", 16).put("xudpProxyUDP443", "reject"))
        return o
    }

    /**
     * Mux is incompatible with XTLS Vision, XHTTP (has its own) and UDP transports. Plain SOCKS servers do not
     * speak Mux.Cool at all: a muxed outbound would ask them for the fake host v1.mux.cool and every connection fails.
     */
    fun muxable(s: Server): Boolean = s.protocol in MUX_PROTOCOLS && s.isTcpBased && s.flow.isEmpty() && s.network != "xhttp"
    private val MUX_PROTOCOLS = setOf("vless", "vmess", "trojan", "shadowsocks")

    private fun stream(s: Server, mask: Mask?): JSONObject {
        val st = JSONObject()
        val net = when (s.protocol) { "shadowsocks", "socks" -> "tcp"; "hysteria2" -> "hysteria"; "wireguard" -> ""; else -> s.network }
        if (net.isNotEmpty()) st.put("network", net)
        var hostSni = ""
        when (net) {
            "tcp" -> if (s.headerType == "http") {
                val hosts = csv(s.host)
                st.put("tcpSettings", JSONObject().put("header", JSONObject().put("type", "http").put("request", JSONObject()
                    .put("version", "1.1").put("method", "GET").put("path", JSONArray(csv(s.path).ifEmpty { listOf("/") }))
                    .put("headers", JSONObject().put("Host", JSONArray(hosts)).put("Connection", arr("keep-alive"))))))
                hostSni = hosts.firstOrNull().orEmpty()
            }
            "ws" -> { st.put("wsSettings", JSONObject().put("path", s.path.ifEmpty { "/" }).apply { if (s.host.isNotEmpty()) put("host", s.host) }); hostSni = s.host }
            "httpupgrade" -> { st.put("httpupgradeSettings", JSONObject().put("path", s.path.ifEmpty { "/" }).apply { if (s.host.isNotEmpty()) put("host", s.host) }); hostSni = s.host }
            "xhttp" -> {
                val x = JSONObject().put("path", s.path.ifEmpty { "/" }).put("mode", s.mode.ifEmpty { "auto" })
                if (s.host.isNotEmpty()) x.put("host", s.host)
                if (s.extra.isNotEmpty()) runCatching { x.put("extra", JSONObject(s.extra)) }
                st.put("xhttpSettings", x); hostSni = s.host
            }
            "grpc" -> { st.put("grpcSettings", JSONObject().put("serviceName", s.serviceName).put("multiMode", s.mode == "multi")
                .put("idle_timeout", 60).put("health_check_timeout", 20).apply { if (s.host.isNotEmpty()) put("authority", s.host) }); hostSni = s.host }
            "h2" -> { st.put("httpSettings", JSONObject().put("path", s.path.ifEmpty { "/" }).put("host", JSONArray(csv(s.host)))); hostSni = csv(s.host).firstOrNull().orEmpty() }
            "kcp" -> st.put("kcpSettings", JSONObject().put("header", JSONObject().put("type", s.headerType.ifEmpty { "none" })).apply { if (s.path.isNotEmpty()) put("seed", s.path) })
            "hysteria" -> st.put("hysteriaSettings", JSONObject().put("version", 2).put("auth", s.secret))
        }
        val security = when (s.protocol) { "hysteria2" -> "tls"; "wireguard", "socks", "shadowsocks" -> ""; else -> s.security }
        val fp = when {
            mask != null && mask.fingerprint.isNotEmpty() && s.protocol != "hysteria2" -> mask.fingerprint
            s.fp.isNotEmpty() -> s.fp
            else -> "chrome"
        }
        if (security == "tls" || security == "reality") {
            val sni0 = s.sni.ifEmpty { hostSni.takeIf { it.isNotEmpty() } ?: s.address.takeIf { !IPV4_LITERAL.matches(it) && ':' !in it }.orEmpty() }
            // «Белый SNI»: the certificate is pinned by hash, so the name in the hello is free to look like a Russian site
            val sni = if (mask != null && mask.sni.isNotEmpty() && security == "tls" && s.pcs.isNotEmpty() && s.ech.isEmpty() && s.protocol != "hysteria2") mask.sni else sni0
            val t = JSONObject()
            if (sni.isNotEmpty()) t.put("serverName", sni)
            if (s.protocol != "hysteria2") t.put("fingerprint", fp)
            if (security == "tls") {
                val alpn = if (mask != null && mask.alpn.isNotEmpty() && s.protocol != "hysteria2" && Masks.signatureOk(mask, s)) csv(mask.alpn)
                    else csv(s.alpn).ifEmpty { if (s.protocol == "hysteria2") listOf("h3") else emptyList() }
                if (alpn.isNotEmpty()) t.put("alpn", JSONArray(alpn))
                // Xray 26 removed allowInsecure: self-signed servers are pinned by certificate SHA-256 instead.
                if (s.pcs.isNotEmpty()) t.put("pinnedPeerCertSha256", s.pcs)
                if (s.vcn.isNotEmpty()) t.put("verifyPeerCertByName", s.vcn)
                if (s.ech.isNotEmpty()) t.put("echConfigList", s.ech)
                st.put("security", "tls").put("tlsSettings", t)
            } else {
                t.put("publicKey", s.pbk).put("shortId", s.sid)
                if (s.spx.isNotEmpty()) t.put("spiderX", s.spx)
                if (s.pqv.isNotEmpty()) t.put("mldsa65Verify", s.pqv)
                st.put("security", "reality").put("realitySettings", t)
            }
        }
        val fm = JSONObject()
        if (mask != null && mask.packets.isNotEmpty() && s.isTcpBased) {
            val f = JSONObject().put("packets", mask.packets)
            if (mask.lengths.isNotEmpty()) f.put("lengths", JSONArray(csv(mask.lengths))).put("delays", JSONArray(csv(mask.delays)))
            else f.put("length", mask.length).put("delay", mask.delay)
            if (mask.maxSplit.isNotEmpty() && mask.maxSplit != "0") f.put("maxSplit", mask.maxSplit)
            fm.put("tcp", arr(JSONObject().put("type", "fragment").put("settings", f)))
        }
        if (s.protocol == "hysteria2" && s.obfsPassword.isNotEmpty())
            fm.put("udp", arr(JSONObject().put("type", "salamander").put("settings", JSONObject().put("password", s.obfsPassword))))
        val noise = mask?.let { Masks.noiseFor(it) }
        if (noise != null && !s.isTcpBased) {
            val u = fm.optJSONArray("udp") ?: JSONArray().also { fm.put("udp", it) }
            u.put(JSONObject().put("type", "noise").put("settings", JSONObject().put("noise", JSONArray(noise))))
        }
        if (mask != null && mask.hop.isNotEmpty() && s.protocol == "wireguard") {
            val u = fm.optJSONArray("udp") ?: JSONArray().also { fm.put("udp", it) }
            val h = JSONObject().put("interval", "10-20")
            if (mask.hop == Masks.HOP_WARP) h.put("mode", "intervalLocal,intervalRemote").put("remotePorts", Masks.WARP_PORTS)
            else h.put("mode", "intervalLocal")
            u.put(JSONObject().put("type", "udphop").put("settings", h))
        }
        if (fm.length() > 0) st.put("finalmask", fm)
        val sock = JSONObject().put("tcpKeepAliveInterval", 15)
        if (mask?.viaByeDpi == true && s.isTcpBased) sock.put("dialerProxy", dpiTag(mask.dpi))
        else if (mask != null) {
            if (mask.mss > 0 && s.isTcpBased) sock.put("tcpMaxSeg", mask.mss)
            if (mask.tfo && s.isTcpBased) sock.put("tcpFastOpen", true)
            if (mask.ipv6) sock.put("domainStrategy", "UseIPv6v4").put("happyEyeballs", JSONObject().put("tryDelayMs", 250)
                .put("prioritizeIPv6", true).put("interleave", 2).put("maxConcurrentTry", 4))
        }
        st.put("sockopt", sock)
        return st
    }

    fun byeDpiOutbound(port: Int, tag: String = BYEDPI_TAG): JSONObject = JSONObject().put("tag", tag).put("protocol", "socks")
        .put("settings", JSONObject().put("servers", arr(JSONObject().put("address", "127.0.0.1").put("port", port))))

    /** Outbound tag of a local DPI engine: the current strategy is "byedpi", fixed ones "dpi-<id>". */
    fun dpiTag(dpi: String): String = if (dpi.isEmpty() || dpi == Masks.CURRENT_DPI) BYEDPI_TAG else "dpi-" + dpi.replace(Regex("[^A-Za-z0-9_]"), "_")

    /** Masks whose engine is not running fall back to the current one, or to direct. */
    fun resolveMask(m: Mask?, cur: Int?, ports: Map<String, Int>): Mask? = when {
        m == null || !m.viaByeDpi -> m
        m.dpi == Masks.CURRENT_DPI -> if (cur != null) m else m.copy(dpi = "")
        ports.containsKey(m.dpi) -> m
        cur != null -> m.copy(dpi = Masks.CURRENT_DPI)
        else -> m.copy(dpi = "")
    }

    private fun dpiOutbounds(outs: JSONArray, cur: Int?, ports: Map<String, Int>) {
        if (cur != null) outs.put(byeDpiOutbound(cur))
        ports.forEach { (id, p) -> outs.put(byeDpiOutbound(p, dpiTag(id))) }
    }

    private fun base(): JSONObject = JSONObject().put("log", JSONObject().put("loglevel", "warning"))

    /**
     * Config for the running VPN: SOCKS inbound 127.0.0.1:[Settings.socksPort] (hev-socks5-tunnel feeds the TUN into it),
     * one outbound per selected server, balancer + observatory across them, DNS via DoH through the tunnel.
     */
    fun vpnConfig(servers: List<Pair<Server, Mask?>>, settings0: Settings, byeDpiPort: Int?, socks: SocksAuth = SocksAuth(settings0.socksPort),
                  dpiPorts: Map<String, Int> = emptyMap(), listen: String = "127.0.0.1", httpPort: Int? = null, warpHop: Server? = null,
                  heavy: Set<Int> = emptySet(), serviceRoutes: Map<String, List<String>> = emptyMap(), quietLogs: Boolean = false, downloadSpeeds: List<Int> = emptyList(), downloadLatencies: List<Int> = emptyList(), serverViaTor: Set<String> = emptySet(), torUpstreamPort: Int = com.vlesscardvpn.tor.TorCard.DEFAULT_UPSTREAM_PORT, torPtUpstreamPort: Int = com.vlesscardvpn.tor.TorCard.DEFAULT_PT_UPSTREAM_PORT, torUpstreamIndex: Int = 0): String {
        val normalized = com.vlesscardvpn.core.ServerOnlyPolicy.normalize(settings0)
        val settings = if (normalized.tunnelOnly) normalized.copy(dnsAuto = true) else normalized
        require(servers.isNotEmpty()) { "Для VPN нужен рабочий VLESS-сервер" }
        require(servers.all { com.vlesscardvpn.core.ServerOnlyPolicy.userRoute(it.first) }) { "Только удалённые VLESS/Xray-серверы могут передавать пользовательский трафик" }
        require(settings.mode in setOf(Mode.AUTO, Mode.SERVERS)) { "Режим без VLESS-сервера недоступен" }
        require(serverViaTor.isEmpty()) { "Tor must not dial a server through itself" }
        // Old backups and callers may still request a network-facing proxy. Honour the effective policy only.
        val localListen = if (settings.proxyOnly && settings.lanShare) listen else "127.0.0.1"
        val httpInbound = httpPort?.takeIf { settings.proxyOnly }
        val torOn = torOn(settings)
        if (torOn) {
            val reserved = setOf(socks.port, settings.socksPort, settings.httpPort, com.vlesscardvpn.tor.TorCard.DEFAULT_SOCKS_PORT, com.vlesscardvpn.tor.TorCard.DEFAULT_CONTROL_PORT)
            require(torUpstreamPort in 1024..65535 && torUpstreamPort !in reserved) { "Invalid Tor HTTP upstream port" }
            require(torPtUpstreamPort in 1024..65535 && torPtUpstreamPort !in reserved && torPtUpstreamPort != torUpstreamPort) { "Invalid Tor transport upstream port" }
            require(torUpstreamIndex in servers.indices) { "Invalid VLESS upstream server" }
        }
        val c = base()
        if (quietLogs) c.getJSONObject("log").put("loglevel", "error")
        val inSettings = JSONObject().put("udp", true).put("ip", "127.0.0.1")
        if (socks.auth) inSettings.put("auth", "password").put("accounts", arr(JSONObject().put("user", socks.user).put("pass", socks.pass)))
        else inSettings.put("auth", "noauth")
        // Chrome stalls on HTTP/3 whose QUIC packets are silently blackholed: it keeps retrying HTTP/3 before
        // falling back to TCP. Real VLESS/WARP servers carry UDP 443 inside the encrypted tunnel, where no DPI
        // desync is needed, so QUIC goes through instead of being dropped; Tor does not carry UDP. Sniff QUIC
        // whenever it flows, so domain rules (RU exception, ads, services) apply to those UDP flows too.
        val quicTunneled = !(settings.torAll && torOn)
        fun sniff() = JSONObject().put("enabled", true).put("destOverride", JSONArray(com.vlesscardvpn.core.TransportPolicy.sniff(!settings.blockQuic || com.vlesscardvpn.core.RuWhitelistPolicy.rules(settings).isNotEmpty() || (settings.blockQuic && quicTunneled)))).put("routeOnly", true)
        val inbounds = arr(JSONObject().put("tag", "socks").put("listen", localListen).put("port", socks.port)
            .put("protocol", "socks").put("settings", inSettings).put("sniffing", sniff()))
        // 1.2.180: httpPort was accepted but silently ignored — proxy mode showed an HTTP port nobody listened on
        if (httpInbound != null) inbounds.put(JSONObject().put("tag", "http").put("listen", localListen).put("port", httpInbound)
            .put("protocol", "http").put("settings", JSONObject(inSettings.toString())).put("sniffing", sniff()))
        if (torOn) {
            inbounds.put(JSONObject().put("tag", TOR_UPLINK_INBOUND).put("listen", "127.0.0.1").put("port", torUpstreamPort)
                .put("protocol", "http").put("settings", JSONObject()))
            inbounds.put(JSONObject().put("tag", TOR_PT_UPLINK_INBOUND).put("listen", "127.0.0.1").put("port", torPtUpstreamPort)
                .put("protocol", "socks").put("settings", JSONObject().put("auth", "noauth").put("udp", false)))
        }
        c.put("inbounds", inbounds)
        val outs = JSONArray()
        val useServers = true
        servers.forEachIndexed { i, (s, m) ->
            outs.put(outbound(s, "$PROXY_PREFIX$i", resolveMask(m, byeDpiPort, dpiPorts), settings.mux))
        }
        if (!settings.tunnelOnly) outs.put(JSONObject().put("tag", "direct").put("protocol", "freedom").put("settings", JSONObject().put("domainStrategy", "UseIPv4")))
        if (torOn) outs.put(JSONObject().put("tag", TOR_TAG).put("protocol", "socks")
            .put("settings", JSONObject().put("servers", arr(JSONObject().put("address", "127.0.0.1").put("port", com.vlesscardvpn.tor.TorCard.DEFAULT_SOCKS_PORT)))))
        outs.put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
        // MX/TXT/SRV/HTTPS records are passed on instead of dropped (apps used to hang waiting for them)
        outs.put(JSONObject().put("tag", "dns-out").put("protocol", "dns").put("settings", JSONObject().put("nonIPQuery", "skip")))
        dpiOutbounds(outs, byeDpiPort, if (useServers) dpiPorts else emptyMap())
        // «WARP через сервер»: WireGuard to Cloudflare is dialed through the first ordinary server (DPI sees only that server's mask)
        val hopIdx = if (useServers && warpHop != null) servers.indexOfFirst { it.first.protocol != "wireguard" } else -1
        if (hopIdx >= 0) {
            val w = outbound(warpHop!!, WARP_CHAIN, null)
            val ss = w.optJSONObject("streamSettings") ?: JSONObject().also { w.put("streamSettings", it) }
            (ss.optJSONObject("sockopt") ?: JSONObject().also { ss.put("sockopt", it) }).put("dialerProxy", "$PROXY_PREFIX$hopIdx")
            ss.remove("finalmask")
            outs.put(w)
        }
        c.put("outbounds", outs)

        val many = useServers && servers.size > 1
        fun toServer(rule: JSONObject): JSONObject = when {
            hopIdx >= 0 -> rule.put("outboundTag", WARP_CHAIN)
            many -> rule.put("balancerTag", "balancer")
            else -> rule.put("outboundTag", "${PROXY_PREFIX}0")
        }
        fun toTor(rule: JSONObject): JSONObject = rule.put("network", "tcp").put("outboundTag", TOR_TAG)
        fun toTorUpstream(rule: JSONObject): JSONObject = rule.put("network", "tcp").put("outboundTag", if (hopIdx >= 0) WARP_CHAIN else "$PROXY_PREFIX$torUpstreamIndex")
        fun toMain(rule: JSONObject): JSONObject = if (settings.torAll && torOn) toTor(rule) else toServer(rule)
        val ruRules = com.vlesscardvpn.core.RuWhitelistPolicy.rules(settings)
        val ruIps = com.vlesscardvpn.core.RuGeoPolicy.ips(settings)
        val dnsServers = JSONArray()
        val ruDns = settings.ruDns && settings.ruDirect && useServers && !settings.torAll && settings.alwaysVpn.isEmpty()
        if (ruDns) dnsServers.put(JSONObject().put("address", RU_DNS).put("port", 53)
            .put("domains", JSONArray(RU_DOMAINS)).put("skipFallback", true))
        // Xray 26.9.30 supports parallel queries within an identical policy group.
        // All automatic upstreams deliberately have the same policy/tag: race real DNS
        // answers rather than waiting for one slow resolver to exhaust Android's timeout.
        val upstreams = if (settings.dnsAuto) com.vlesscardvpn.core.DnsPolicy.ENCRYPTED else (listOf(settings.dnsUrl) + DNS_FALLBACKS).distinct()
        upstreams.filter { !torOn || it.startsWith("https://") }.forEach {
            dnsServers.put(if (settings.dnsAuto) JSONObject().put("address", it)
                .put("timeoutMs", com.vlesscardvpn.core.DnsPolicy.TIMEOUT_MS) else it)
        }
        if (ruRules.isNotEmpty()) dnsServers.put(JSONObject()
            .put("address", com.vlesscardvpn.core.RuWhitelistPolicy.DNS).put("port", 53)
            .put("domains", JSONArray(ruRules)).put("skipFallback", true))
        c.put("dns", JSONObject().put("servers", dnsServers).put("queryStrategy", "UseIPv4").put("tag", "dns-module")
            .put("hosts", JSONObject(DNS_HOSTS as Map<*, *>))
            .put("enableParallelQuery", settings.dnsAuto)
            // «Ускорение»: an expired answer is served at once and refreshed in the background (no wait on every open)
            .apply { if (settings.turbo) put("serveStale", true) })

        val rules = JSONArray()
        rules.put(JSONObject().put("inboundTag", if (httpInbound != null) arr("socks", "http") else arr("socks")).put("port", "53").put("outboundTag", "dns-out"))
        if (torOn) rules.put(toTorUpstream(JSONObject().put("inboundTag", arr(TOR_UPLINK_INBOUND, TOR_PT_UPLINK_INBOUND))))
        if (ruRules.isNotEmpty()) rules.put(JSONObject().put("inboundTag", arr("dns-module"))
            .put("ip", arr(com.vlesscardvpn.core.RuWhitelistPolicy.DNS + "/32")).put("port", "53")
            .put("network", "tcp,udp").put("outboundTag", "direct"))
        rules.put(toMain(JSONObject().put("inboundTag", arr("dns-module"))))
        rules.put(JSONObject().put("ip", arr("geoip:private")).put("outboundTag", if (settings.tunnelOnly) "block" else "direct"))
        rules.put(JSONObject().put("ip", arr("::/0")).put("outboundTag", "block"))
        // WebRTC/STUN would reveal the real address to websites; QUIC can't be desynced, so TCP+TLS is forced.
        if (settings.blockStun) rules.put(JSONObject().put("network", "udp").put("port", "3478,5349,19302-19309").put("outboundTag", "block"))

        // RU QUIC exception is scoped before the existing global QUIC block. Preserve
        // ad/tracker blocking for this exception; foreign/pinned QUIC stays blocked as before.
        if (settings.blockQuic) {
            fun quicRule(domains: List<String>, tag: String) = JSONObject().put("network", "udp")
                .put("port", "443").put("domain", JSONArray(domains)).put("outboundTag", tag)
            if (settings.blockAds) rules.put(quicRule(listOf("geosite:category-ads-all") + YT_ADS, "block"))
            if (settings.blockTrackers) rules.put(quicRule(TRACKERS, "block"))
            if (ruRules.isNotEmpty()) rules.put(quicRule(ruRules, "direct"))
        }
        if (settings.blockQuic && quicTunneled) rules.put(toMain(JSONObject().put("network", "udp").put("port", "443")))
        else if (settings.blockQuic || !useServers) rules.put(JSONObject().put("network", "udp").put("port", "443").put("outboundTag", "block"))
        else if (settings.mode == Mode.HYBRID && hybridDomains(settings).isNotEmpty())
            rules.put(JSONObject().put("network", "udp").put("port", "443").put("domain", JSONArray(hybridDomains(settings))).put("outboundTag", "block"))
        // «Сайт не открывается?» — the user's own choice wins over everything below (RU direct, services, hybrid)
        if (settings.alwaysDirect.isNotEmpty()) rules.put(JSONObject().put("domain", JSONArray(settings.alwaysDirect.map { "domain:$it" })).put("outboundTag", "direct"))
        if (settings.alwaysVpn.isNotEmpty()) rules.put(toMain(JSONObject().put("domain", JSONArray(settings.alwaysVpn.map { "domain:$it" }))))

        // AI services (Gemini, ChatGPT, Claude…) refuse Russian addresses: always through the servers, never direct or via the DPI bypass
        val servicePools = if (warpHop == null) com.vlesscardvpn.core.ServiceRoutes.indices(servers.map { it.first.id }, serviceRoutes) else emptyMap()
        servicePools.forEach { (id, pool) ->
            val target = com.vlesscardvpn.core.ServiceRoutes.targets.first { it.id == id }
            val throughTor = id != "calls" && torOn && (settings.torAll || settings.torRouting && id in settings.services)
            fun pinned(rule: JSONObject): JSONObject = when {
                throughTor -> toTor(rule)
                pool.size == 1 -> rule.put("outboundTag", "$PROXY_PREFIX${pool.first()}")
                else -> rule.put("balancerTag", "service-$id")
            }
            fun serviceRule(rule: JSONObject): JSONObject = pinned(rule).also { if (id == "calls") it.put("network", "udp") }
            rules.put(serviceRule(JSONObject().put("domain", JSONArray(target.domains))))
            if (target.ips.isNotEmpty()) rules.put(serviceRule(JSONObject().put("ip", JSONArray(target.ips))))
        }
        if (useServers) rules.put(toMain(JSONObject().put("domain", JSONArray(com.vlesscardvpn.core.AppWatch.AI_DOMAINS))))
        // The bundled geosite category plus the auto-refreshed live list (AdBlockPolicy): new ad
        // domains block without an app update. User's «always direct» rules above still win.
        if (settings.blockAds) rules.put(JSONObject().put("domain", JSONArray(listOf("geosite:category-ads-all") + YT_ADS +
            com.vlesscardvpn.core.AdBlockPolicy.blocked().map { "domain:$it" })).put("outboundTag", "block"))
        // «Не отслеживаются»: mobile telemetry beacons + encrypted-DNS bypass. Beats RU direct and service pins alike.
        if (settings.blockTrackers) {
            rules.put(JSONObject().put("domain", JSONArray(TRACKERS)).put("outboundTag", "block"))
            rules.put(JSONObject().put("network", "tcp,udp").put("port", "853").put("outboundTag", "block"))
        }
        if (ruRules.isNotEmpty()) rules.put(JSONObject().put("domain", JSONArray(ruRules))
            .put("network", "tcp,udp").put("outboundTag", "direct"))

        // Explicit Tor service routing must not depend on a learned VLESS service pool.
        // Only TCP is supported by Tor; arbitrary UDP is not promoted to a Tor success.
        if (torOn && settings.torRouting && !settings.torAll) {
            val domains = com.vlesscardvpn.core.Services.domains(settings.services)
            val ips = com.vlesscardvpn.core.Services.ips(settings.services)
            if (domains.isNotEmpty()) rules.put(JSONObject().put("network", "tcp").put("domain", JSONArray(domains)).put("outboundTag", TOR_TAG))
            if (ips.isNotEmpty()) rules.put(JSONObject().put("network", "tcp").put("ip", JSONArray(ips)).put("outboundTag", TOR_TAG))
        }
        if (!settings.torAll && settings.mode == Mode.HYBRID && hybridDomains(settings).isNotEmpty())
            rules.put(JSONObject().put("domain", JSONArray(hybridDomains(settings))).put("outboundTag", BYEDPI_TAG))
        if (!settings.torAll && !(settings.torRouting && "telegram" in settings.services)) {
            rules.put(toServer(JSONObject().put("domain", JSONArray(com.vlesscardvpn.core.Services.domains(listOf("telegram"))))))
            rules.put(toServer(JSONObject().put("ip", JSONArray(com.vlesscardvpn.core.Services.ips(listOf("telegram"))))))
        }
        // After explicit VPN/Tor/service protections, before the generic route. Keep global IPv6/STUN/QUIC blocks.
        if (ruIps.isNotEmpty()) rules.put(JSONObject().put("ip", JSONArray(ruIps))
            .put("network", "tcp,udp").put("outboundTag", "direct"))
        val only = emptyList<String>()
        val speedAware = downloadSpeeds.size == servers.size && downloadSpeeds.any { it > 0 }
        val heavyOn = !settings.torAll && !speedAware && many && hopIdx < 0 && servers.size <= 10 && heavy.isNotEmpty() && heavy.size < servers.size && heavy.all { it in servers.indices }
        if (heavyOn) rules.put(JSONObject().put("domain", JSONArray(HEAVY_DOMAINS)).put("balancerTag", "heavy"))
        if (settings.torAll && torOn) {
            rules.put(toTor(JSONObject().put("network", "tcp")))
            rules.put(toServer(JSONObject().put("network", "udp")))
        } else rules.put(toServer(JSONObject().put("network", "tcp,udp")))
        val routing = JSONObject().put("domainStrategy", if (ruIps.isNotEmpty()) "IPOnDemand" else "AsIs").put("rules", rules)
        if (many) {
            fun strategy() = if (speedAware) com.vlesscardvpn.core.SpeedBalance.strategy(downloadSpeeds,downloadLatencies)
            else JSONObject().put("type", settings.balance.xray).apply {
                // spread connections over the 3 best that are within 30% of each other (not everything on one server)
                if (settings.balance == Balance.LEAST_LOAD) put("settings", JSONObject().put("expected", 3).put("maxRTT", "1500ms")
                    .put("tolerance", 0.3).put("baselines", JSONArray().put("400ms").put("1s")))
            }
            // 1.2.200: with measured speeds on, the main balancer fallback points at the lowest-cost
            // (fastest measured) server instead of a fixed proxy-0, so a selection miss lands on the
            // best route this network kind actually measured; without speed data proxy-0 stays.
            val fallbackIdx = if (speedAware)
                com.vlesscardvpn.core.SpeedBalance.costs(downloadSpeeds, downloadLatencies).withIndex().minByOrNull { it.value }?.index ?: 0
            else 0
            val bals = arr(JSONObject().put("tag", "balancer").put("selector", arr(PROXY_PREFIX)).put("strategy", strategy()).put("fallbackTag", "$PROXY_PREFIX$fallbackIdx"))
            // 1.2.196 fix: the «heavy» fallback now points at the first NON-heavy server of the whole pool.
            // It used to point at the first heavy server itself, so when every fast server died the fallback
            // landed back on the dead pool and the video stalled; a dead fast server no longer stops the video.
            val firstNonHeavy = servers.indices.firstOrNull { it !in heavy }
            if (heavyOn) bals.put(JSONObject().put("tag", "heavy").put("selector", JSONArray(heavy.sorted().map { "$PROXY_PREFIX$it" }))
                .put("strategy", strategy()).put("fallbackTag", "$PROXY_PREFIX${firstNonHeavy ?: 0}"))
            servicePools.filterValues { it.size > 1 }.forEach { (id, pool) ->
                // 1.2.198 fix: the service pool's fallback no longer points back into the pool itself (its own
                // first member): when every server of the pool died, service traffic fell back onto a dead
                // server; it now lands on the first server OUTSIDE the pool, and a pool covering all servers
                // keeps the old behavior (no outside server exists).
                val poolSet = pool.toSet()
                val outside = servers.indices.firstOrNull { it !in poolSet }
                bals.put(JSONObject().put("tag", "service-$id").put("selector", JSONArray(pool.map { "$PROXY_PREFIX$it" }))
                    .put("strategy", strategy()).put("fallbackTag", "$PROXY_PREFIX${outside ?: pool.first()}"))
            }
            routing.put("balancers", bals)
            val probe = settings.testUrl
            if (settings.balance == Balance.LEAST_LOAD && !speedAware) {
                c.put("burstObservatory", JSONObject().put("subjectSelector", arr(PROXY_PREFIX)).put("pingConfig", JSONObject()
                    .put("destination", probe).put("interval", com.vlesscardvpn.core.BatteryProbePolicy.interval(settings.powerProfile)).put("connectivity", "").put("timeout", "10s").put("sampling", 3)))
            } else {
                c.put("observatory", JSONObject().put("subjectSelector", arr(PROXY_PREFIX)).put("probeUrl", probe)
                    .put("probeInterval", com.vlesscardvpn.core.BatteryProbePolicy.interval(settings.powerProfile)).put("enableConcurrency", true))
            }
        }
        if (settings.tunnelOnly) {
            check((0 until rules.length()).none { rules.getJSONObject(it).optString("outboundTag") == "direct" }) {
                "Прямой маршрут недопустим в строгом режиме"
            }
        }
        c.put("routing", routing)
        // bufferSize (KB per connection): on arm64 Xray's default is only 4 KB — a video stream waits on the hand-off between
        // the app side and the server side. 64 KB keeps the pipe full (memory only while a connection is busy).
        c.put("policy", JSONObject().put("levels", JSONObject().put("0", JSONObject().put("handshake", 6).put("connIdle", 300)
            .put("uplinkOnly", 2).put("downlinkOnly", 5).apply { if (settings.turbo) put("bufferSize", 64) })))
        return c.toString(2)
    }

    /**
     * Test config: one SOCKS inbound per (server, mask) variant on consecutive loopback ports, each routed to its own
     * outbound. Lets the app test many servers/masks in parallel through one Xray instance.
     */
    fun testConfig(variants: List<Pair<Server, Mask?>>, ports: List<Int>, byeDpiPort: Int?, dpiPorts: Map<String, Int> = emptyMap(),
                   mux: Boolean = false): String {
        require(ports.size == variants.size)
        val c = base()
        val ins = JSONArray(); val outs = JSONArray(); val rules = JSONArray()
        variants.forEachIndexed { i, (s, m) ->
            ins.put(JSONObject().put("tag", "t$i").put("listen", "127.0.0.1").put("port", ports[i]).put("protocol", "socks")
                .put("settings", JSONObject().put("auth", "noauth").put("udp", true).put("ip", "127.0.0.1")))
            // Same mux decision as vpnConfig: a probe must not pass a server that the live tunnel then runs differently.
            require(resolveMask(m, byeDpiPort, dpiPorts) == m) { "Запрошенная маскировка недоступна" }
            outs.put(outbound(s, "v$i", m, mux))
            rules.put(JSONObject().put("inboundTag", arr("t$i")).put("outboundTag", "v$i"))
        }
        dpiOutbounds(outs, byeDpiPort, dpiPorts)
        outs.put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
        c.put("inbounds", ins).put("outbounds", outs).put("routing", JSONObject().put("rules", rules))
        c.put("policy", JSONObject().put("levels", JSONObject().put("0", JSONObject().put("handshake", 8).put("connIdle", 30))))
        return c.toString()
    }

    /** ByeDPI-only test config: one SOCKS inbound routed to the ByeDPI outbound. */
    fun byeDpiTestConfig(port: Int, byeDpiPort: Int): String = base()
        .put("inbounds", arr(JSONObject().put("tag", "t0").put("listen", "127.0.0.1").put("port", port).put("protocol", "socks")
            .put("settings", JSONObject().put("auth", "noauth"))))
        .put("outbounds", arr(byeDpiOutbound(byeDpiPort))).toString()
}
