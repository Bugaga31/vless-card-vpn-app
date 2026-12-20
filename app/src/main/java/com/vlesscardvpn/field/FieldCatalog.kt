package com.vlesscardvpn.field

import com.vlesscardvpn.BuildConfig
import com.vlesscardvpn.core.KaringRuData
import com.vlesscardvpn.model.LinkParser
import com.vlesscardvpn.model.Server
import java.io.InputStream

/** No hostname resolution. Require agreement of the two offline snapshots, in both directions. */
class CountryIndex(private val ranges: List<LongRange>, private val countries: List<String>,
                   private val russian: List<LongRange>) {
    private fun locate(rows: List<LongRange>, ip: Long): Int =
        rows.binarySearch { if (ip < it.first) 1 else if (ip > it.last) -1 else 0 }

    fun country(value: String): String? {
        val ip = numeric(value) ?: return null
        val first = (ip ushr 24).toInt()
        val second = (ip ushr 16).toInt() and 255
        if(first in setOf(0,10,127) || first>=224 || first==169 && second==254 ||
            first==172 && second in 16..31 || first==192 && second==168 ||
            first==100 && second in 64..127 || first==198 && second in 18..19) return null
        val code = countries.getOrNull(locate(ranges, ip)) ?: return null
        if (code.length != 2 || !code.all { it in 'A'..'Z' } || code in setOf("XX","EU","ZZ","AP")) return null
        return code.takeIf { (it == "RU") == (locate(russian,ip) >= 0) }
    }
    companion object {
        fun numeric(str: String): Long? {
            val parts = str.split('.')
            if (parts.size != 4) return null
            var ip = 0L
            for (p in parts) {
                val n = p.toIntOrNull() ?: return null
                if (n !in 0..255 || p != n.toString()) return null
                ip = (ip shl 8) or n.toLong()
            }
            return ip
        }
        fun load(input: InputStream): CountryIndex {
            val ranges = ArrayList<LongRange>()
            val cc = ArrayList<String>()
            input.bufferedReader().useLines { lines ->
                lines.filter { it.isNotEmpty() && it[0] in '0'..'9' }.forEach { line ->
                    val a = line.indexOf(',')
                    val b = line.lastIndexOf(',')
                    val start = line.substring(0,a).toLong()
                    val end = line.substring(a+1,b).toLong()
                    require(start > (ranges.lastOrNull()?.last ?: -1L) && start <= end)
                    ranges.add(start..end)
                    cc.add(line.substring(b+1))
                }
            }
            val russian = KaringRuData.ipv4.map { cidr ->
                val ip = requireNotNull(numeric(cidr.substringBefore('/')))
                ip until ip + (1L shl (32 - cidr.substringAfter('/',"32").toInt()))
            }.sortedBy { it.first }
            return CountryIndex(ranges,cc,russian)
        }
    }
}

class FieldNode private constructor(val server: Server, val country: String) {
    companion object {
        private val uuid = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
        private val key = Regex("[A-Za-z0-9_-]{43}")
        private val sid = Regex("([a-fA-F0-9]{2}){0,8}")
        private val name = Regex("[A-Za-z0-9][A-Za-z0-9.-]{0,251}[A-Za-z0-9]")
        fun parse(line: String, geo: CountryIndex): FieldNode? {
            if (line.length !in 20..3072 || !line.startsWith("vless://")) return null
            val s = LinkParser.parse(line.substringBefore('#')) ?: return null
            if (s.protocol != "vless" || s.network != "tcp" || s.insecure || s.encryption != "none" ||
                s.flow !in listOf("","xtls-rprx-vision") || !uuid.matches(s.secret) ||
                s.headerType !in listOf("", "none") || s.ech.isNotEmpty() || s.extra.isNotEmpty() ||
                s.vcn.isNotEmpty() || s.pqv.isNotEmpty() || !name.matches(s.sni) || !s.sni.contains('.') ||
                s.fp !in listOf("", "chrome", "firefox", "safari")) return null
            if (s.security == "reality") {
                if (!key.matches(s.pbk) || !sid.matches(s.sid)) return null
            } else if (s.security != "tls") return null
            // Only a debug APK can exercise the two local endpoints of the CI fixture.
            if (BuildConfig.DEBUG && s.sni=="node.test" && s.security=="tls" && s.pcs.length==64) {
                if (s.address=="10.0.2.2" && s.port in 8444..8447) return FieldNode(s,"RU")
                if ((s.address=="127.0.0.1" || s.address=="127.0.0.2") && s.port in 9444..9447) return FieldNode(s,"NL")
            }
            val cc = geo.country(s.address) ?: return null
            return FieldNode(s,cc)
        }
    }
}

class FieldCatalog private constructor(
    val entries: List<FieldNode>, val exits: List<FieldNode>, val compact: String,
    val preferredEntries: Int, val preferredExits: Int
) {
    val ready get() = entries.isNotEmpty() && exits.isNotEmpty()
    companion object {
        private const val DIVIDER = "# field-fallback-v1"
        private const val LIMIT = 256
        private class Row(val node: FieldNode, val line: String, val preferred: Boolean)

        // Manual imports have no cloud trust marker. A cloud hint affects ordering only.
        fun parse(body: String, geo: CountryIndex) = collect("",body,geo,false)
        fun publicLists(checked: String, rest: String, geo: CountryIndex) = collect(checked,rest,geo,true)
        fun restore(body: String, geo: CountryIndex): FieldCatalog {
            val marker = DIVIDER+"\n"
            return if (body.contains(marker)) collect(body.substringBefore(marker),body.substringAfter(marker),geo,false)
                else parse(body,geo)
        }

        private fun collect(checked: String, rest: String, geo: CountryIndex, balance: Boolean): FieldCatalog {
            val inside = linkedMapOf<String,Row>()
            val outside = linkedMapOf<String,Row>()
            fun read(body: String, primary: Boolean) {
                for (raw in body.lineSequence().take(50000)) {
                    if (!raw.trimStart().startsWith("vless://")) continue
                    val line = raw.trim().substringBefore('#')
                    val node = FieldNode.parse(line,geo) ?: continue
                    val pool = if (node.country == "RU") inside else outside
                    val capacity = if (pool === outside && balance) 2048 else LIMIT
                    if (pool.size >= capacity || node.server.address in pool) continue
                    pool[node.server.address] = Row(node,line,primary)
                    if (inside.size == LIMIT && outside.size >= if (balance) 2048 else LIMIT) break
                }
            }
            read(checked,true)
            read(rest,false)
            // A long block of addresses from a single provider must not fill the exit pool.
            // Keep the cloud ranking within a country and sample several countries per round.
            fun spread(rows: List<Row>): List<Row> {
                val depth = mutableMapOf<String,Int>()
                return rows.map { row ->
                    val country = row.node.country
                    val rank = depth[country] ?: 0
                    depth[country] = rank + 1
                    rank to row
                }.sortedBy { it.first }.map { it.second }
            }
            val a = inside.values.toList()
            val b = if (balance) (spread(outside.values.filter { it.preferred }) +
                spread(outside.values.filterNot { it.preferred })).take(LIMIT) else outside.values.toList()
            val text = buildString {
                val rows = a+b
                rows.filter { it.preferred }.forEach { appendLine(it.line) }
                appendLine(DIVIDER)
                rows.filterNot { it.preferred }.forEach { appendLine(it.line) }
            }
            return FieldCatalog(a.map { it.node },b.map { it.node },text,a.count { it.preferred },b.count { it.preferred })
        }
    }
}
