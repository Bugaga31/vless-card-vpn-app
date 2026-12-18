package com.vlesscardvpn.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Proxy

/** Diagnostics must use the current tunnel. Do not send server addresses to third parties. */
object Diagnose {
    enum class Cause(val title: String, val advice: String) {
        OK("доступен", ""),
        DNS("имя сервера не находится (DNS)", "включите «DNS через туннель» или укажите сервер по IP"),
        IP("заблокирован по IP — соединение не устанавливается", "маски тут не помогут: нужен другой сервер, сервер за CDN или WARP"),
        SNI("фильтруется по имени сайта (SNI)", "помогут маски с дроблением и SNI разрешённого сайта — запустите подбор маскировки"),
        TLS("TCP проходит, но TLS к этому IP режется", "попробуйте маски с шумом/дроблением или другой сервер"),
    }

    enum class Hs { OK, ANSWER, TIMEOUT, RESET, FAIL }

    /** Pure: TCP connected?, TLS with the real name, TLS with an allowed name. */
    fun classify(dnsOk: Boolean, tcp: Boolean, real: Hs?, benign: Hs?): Cause = when {
        !dnsOk -> Cause.DNS
        !tcp -> Cause.IP
        real == null -> Cause.OK                               // not a TLS server: TCP is all we can say
        real == Hs.OK || real == Hs.ANSWER -> Cause.OK
        benign == Hs.OK || benign == Hs.ANSWER -> Cause.SNI
        else -> Cause.TLS
    }

    enum class Freeze(val title: String) { OK("заморозки нет"), FROZEN("загрузка замирает после ~16 КБ — это «заморозка» ТСПУ"), FAIL("загрузка не пошла вообще"), }

    /** Pure: what a download that got [bytes] of [want] and then stopped (timedOut) means. */
    fun freezeOf(bytes: Long, want: Long, timedOut: Boolean): Freeze = when {
        bytes >= want -> Freeze.OK
        timedOut && bytes in 4_000L..64_000L -> Freeze.FROZEN
        bytes > 64_000L -> Freeze.OK
        else -> Freeze.FAIL
    }

    /** Through the running tunnel (SOCKS [port]): 256 KB from Cloudflare, 7 s without new bytes = stopped. */
    suspend fun freeze(port: Int): Freeze = withContext(Dispatchers.IO) {
        val want = 256_000L; var got = 0L; var timedOut = false
        runCatching {
            val c = java.net.URL("https://speed.cloudflare.com/__down?bytes=$want").openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as java.net.HttpURLConnection
            c.connectTimeout = 8000; c.readTimeout = 7000; c.instanceFollowRedirects = false
            try { if (c.responseCode == 200) c.inputStream.use { src -> val buf = ByteArray(8192); while (got < want) { val n = src.read(buf); if (n < 0) break; got += n } } }
            catch (e: java.net.SocketTimeoutException) { timedOut = true } finally { c.disconnect() }
        }
        freezeOf(got, want, timedOut)
    }

    /**
     * Networks (AS numbers) of hostings where the TSPU interferes — the crowdsourced list of the open project
     * Viktor45/as-tspu (MIT). A server there is likely to get the «заморозка» or slow-downs on mobile.
     */
    val TSPU_ASN: Set<Int> = "174,1219,1273,6142,8075,8560,8849,9009,10929,12876,13213,13335,13727,14061,14544,16276,16509,16625,20054,20473,20860,20940,21100,21130,21859,24940,24961,25198,25369,25788,26383,27458,29447,29838,29873,30058,30083,31898,32149,32181,32810,32934,33993,35042,36352,36530,40021,40676,42065,42708,42831,44907,48014,48282,48753,49453,49981,51167,51430,51765,53667,53755,54113,54253,54600,55170,56630,56971,58061,58065,59930,60068,62014,62041,62240,62563,63018,63023,63150,63473,63593,63949,135682,136744,137409,138915,140443,141995,151151,151338,153366,197540,199524,200019,200325,202053,202422,202662,202675,203020,204957,209058,209265,209312,209703,209753,209765,209847,209920,211157,211301,211812,211829,211865,212238,212317,213230,213887,213900,214041,214172,214206,215540,215730,215939,216071,263702,263812,272575,274113,274115,274116,274117,274118,274119,393511,393515,393929,394093,394177,396051,396356,396982,397571,398343,399622".split(',').map { it.toInt() }.toSet()

    /** "AS24940 Hetzner Online GmbH" → 24940 and the name; null when unknown. */
    fun parseOrg(org: String): Pair<Int, String>? = Regex("^AS(\\d+)\\s*(.*)$").find(org.trim())?.let { it.groupValues[1].toInt() to it.groupValues[2].trim() }

    internal fun canTest(status: Tunnel.Status, port: Int?, strict: Boolean): Boolean =
        status.state == Tunnel.State.CONNECTED && port != null && (!strict || status.privacy?.strict == true)

    suspend fun report(): String {
        val session = Tunnel.status.value
        val socks = Tunnel.socks ?: return "Для диагностики сначала подключите VPN."
        fun current(): Boolean {
            val status = Tunnel.status.value
            return socks === Tunnel.socks && status.since == session.since &&
                canTest(status, socks.port, RoutePrivacy.required())
        }
        val retry = "Маршрут изменился. Переподключитесь и запустите проверку снова."
        if (!current()) return retry
        val sites = Whitelist.check()
        if (!current() || !sites.viaServer) return retry
        val transfer = freeze(socks.port)
        if (!current()) return retry
        return Whitelist.report(sites) + "\n\nПроверка загрузки через VPN — " + when (transfer) {
            Freeze.OK -> "данные поступают."
            Freeze.FROZEN -> "передача прервалась. Попробуйте выбрать другой сервер."
            Freeze.FAIL -> "тестовый файл недоступен. Проверьте другой сайт или сервер."
        }
    }
}
