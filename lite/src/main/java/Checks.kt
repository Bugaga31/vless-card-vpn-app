package com.vlesscardvpn.core
import java.net.InetAddress

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import com.vlesscardvpn.field.Reading

object Tester {
    class Probe(val realMs:Int,val tgOk:Boolean?) { val works get()=realMs>0 }
    private val checks=Executors.newFixedThreadPool(5)
    private val http=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()

    @Suppress("UNUSED_PARAMETER")
    fun probeSocks(port:Int,testUrl:String,big:Boolean,youtube:Boolean,telegram:Boolean,user:String,pass:String,
                   attempts:Int,budgetMs:Long,onCall:(Call)->Unit,onCancel:((()->Unit)->Unit)):Probe {
        require(testUrl in listOf("https://1.1.1.1/cdn-cgi/trace","https://1.0.0.1/cdn-cgi/trace"))
        val client=http.newBuilder().proxy(Proxy(Proxy.Type.SOCKS,InetSocketAddress("127.0.0.1",port)))
            .connectionPool(okhttp3.ConnectionPool(0,1,TimeUnit.SECONDS))
            .callTimeout(budgetMs,TimeUnit.MILLISECONDS).build()
        val tg=if (telegram) checks.submit<Boolean?> { TelegramProbe.measure(port,3100L,onCancel).ok } else null
        val call=client.newCall(Request.Builder().url(testUrl).build())
        onCall(call)
        val start=System.nanoTime()
        fun elapsed()=((System.nanoTime()-start)/1000000).toInt().coerceAtLeast(1)
        return try {
            val ok=call.execute().use { it.code==200 && (it.body?.byteStream()?.read() ?: -1)>=0 }
            val ms=elapsed()
            Probe(if (ok) ms else 0,if (tg==null) null else
                ok && runCatching { tg.get((budgetMs-ms).coerceAtLeast(1),TimeUnit.MILLISECONDS) }.getOrNull()==true)
        } finally { tg?.cancel(true) }
    }
    fun dnsQuery(host: String, id: Int = 0x5a5a): ByteArray = DnsWire.query(host, id)
    /** UDP health query: up to three sends, one every 1.2 s, inside the caller's budget. */
    const val DNS_HEALTH_QUERIES = 3
    const val DNS_HEALTH_RESEND_MS = 1200L

    /**
     * The phone's DNS path as apps use it: SOCKS5 UDP ASSOCIATE → 1.1.1.1:53 → Xray's DNS. HTTP checks go via socks5h
     * (Xray resolves on the server side), so a dead DNS path used to look healthy while apps could not open anything.
     */
    fun dnsViaSocks(port: Int, user: String = "", pass: String = "", host: String = "www.google.com", budgetMs: Int = 5000, onCancel: ((() -> Unit) -> Unit)? = null): Boolean = runCatching {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs.coerceIn(1, 5000).toLong())
        fun remaining(): Int {
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (left <= 0) throw java.net.SocketTimeoutException("DNS deadline")
            return left.toInt().coerceAtLeast(1)
        }
        java.net.Socket().use { s ->
            onCancel?.invoke { s.close() }
            s.connect(InetSocketAddress("127.0.0.1", port), minOf(2000, remaining())); s.soTimeout = remaining()
            val o = s.getOutputStream(); val i = java.io.DataInputStream(s.getInputStream())
            o.write(if (user.isNotEmpty()) byteArrayOf(5, 1, 2) else byteArrayOf(5, 1, 0)); o.flush()
            val m = ByteArray(2); i.readFully(m); check(m[0].toInt() == 5 && m[1].toInt() == if (user.isNotEmpty()) 2 else 0)
            if (m[1].toInt() == 2) {
                val u = user.toByteArray(); val p = pass.toByteArray(); check(u.size in 1..255 && p.size <= 255)
                o.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p); o.flush()
                val r = ByteArray(2); i.readFully(r); check(r[0].toInt() == 1 && r[1].toInt() == 0)
            } else check(m[1].toInt() == 0)
            o.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0)); o.flush()
            s.soTimeout = remaining()
            val h = ByteArray(4); i.readFully(h); check(h[0].toInt() == 5 && h[1].toInt() == 0 && h[2].toInt() == 0)
            val addr = when (h[3].toInt()) { 1 -> ByteArray(4); 4 -> ByteArray(16); else -> error("atyp") }.also { i.readFully(it) }
            val rport = i.readUnsignedShort(); check(rport > 0)
            val relay = InetAddress.getByAddress(addr).let { if (it.isAnyLocalAddress) InetAddress.getByName("127.0.0.1") else it }
            check(relay.isLoopbackAddress)
            java.net.DatagramSocket().use { u ->
                onCancel?.invoke { u.close(); s.close() }
                u.connect(relay, rport)
                // One lost datagram on a fresh cellular link is not a dead DNS path: resend with a new ID while the
                // budget lasts and accept an answer to any query that was sent (each answer is still fully validated).
                val sent = ArrayList<ByteArray>(DNS_HEALTH_QUERIES)
                val firstId = (System.nanoTime() and 0xffff).toInt()
                val buf = ByteArray(1500)
                var nextSend = System.nanoTime()
                var answered = false
                // Ends with an answer or with remaining() throwing at the deadline (runCatching → false).
                while (!answered) {
                    if (sent.size < DNS_HEALTH_QUERIES && System.nanoTime() - nextSend >= 0) {
                        val q = dnsQuery(host, (firstId + sent.size * 0x3d1) and 0xffff)
                        val pkt = byteArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0, 53) + q
                        u.send(java.net.DatagramPacket(pkt, pkt.size, relay, rport))
                        sent += q
                        nextSend = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DNS_HEALTH_RESEND_MS)
                    }
                    val untilResend = TimeUnit.NANOSECONDS.toMillis(nextSend - System.nanoTime()).coerceAtLeast(1)
                    u.soTimeout = if (sent.size < DNS_HEALTH_QUERIES) minOf(remaining().toLong(), untilResend).toInt() else remaining()
                    val dp = java.net.DatagramPacket(buf, buf.size)
                    val got = try { u.receive(dp); true } catch (_: java.net.SocketTimeoutException) { remaining(); false }
                    val response = if (got) DnsWire.payload(buf, dp.length) else null
                    answered = response != null && sent.any { DnsWire.hasAnswer(response, it) }
                }
                answered
            }
        }
    }.getOrDefault(false)
}
