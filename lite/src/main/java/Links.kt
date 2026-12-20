package com.vlesscardvpn.model

import java.net.URLDecoder
import java.security.MessageDigest

class Server(val address:String,val port:Int,val secret:String,val security:String,
             val sni:String,val fp:String,val flow:String,val pbk:String,val sid:String,
             val spx:String,val alpn:String,val pcs:String) {
    val protocol="vless"
    val network="tcp"
    val insecure=false
    val encryption="none"
    val headerType=""
    val ech=""
    val extra=""
    val vcn=""
    val pqv=""
    val id by lazy {
        val fields=listOf(address,port.toString(),secret,security,sni,fp,flow,pbk,sid,spx,alpn,pcs)
        val digest=MessageDigest.getInstance("SHA-256").digest(fields.joinToString("\u0000").toByteArray())
        okio.ByteString.of(*digest).hex()
    }
}

/** Accept a small, unambiguous subset of public VLESS links. No imported outbound JSON. */
object LinkParser {
    private val endpoint=Regex("vless://([0-9a-fA-F-]{36})@([0-9.]{7,15}):([0-9]{1,5})")
    private val host=Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
    private val pin=Regex("[0-9a-fA-F]{64}")
    private fun decode(v:String)=URLDecoder.decode(v.replace("+","%2B"),"UTF-8")
    fun parse(line:String):Server? {
        val prefix=line.substringBefore('?')
        val m=endpoint.matchEntire(prefix) ?: return null
        val port=m.groupValues[3].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val args=HashMap<String,String>()
        try {
            for (item in line.substringAfter('?', "").split('&')) {
                if (item.isBlank()) continue
                val key=decode(item.substringBefore('=')).lowercase()
                val value=decode(item.substringAfter('=',""))
                if (value.any { it.code<32 || it.code==127 } || args.put(key,value)!=null) return null
            }
        } catch (_:IllegalArgumentException) { return null }
        if (listOf("allowinsecure","insecure","skipverify","skip-cert-verify","skipcertverify").any {
                args[it]?.lowercase()?.let { v -> v!="0" && v!="false" }==true
            }) return null
        if ((args["type"] ?: "tcp") !in listOf("tcp","raw") || (args["encryption"] ?: "none")!="none" ||
            (args["headertype"] ?: "none") !in listOf("","none") ||
            listOf("ech","pqv","vcn","verifyPeerCertByName".lowercase(),"extra","sockopt","mux","dialerproxy").any { !args[it].isNullOrEmpty() }) return null
        val sec=args["security"] ?: return null
        if (sec!="tls" && sec!="reality") return null
        val name=args["sni"] ?: return null
        if (name.length>253 || !name.contains('.') || !name.split('.').all(host::matches)) return null
        val pcs=args["pcs"].orEmpty()
        if (pcs.isNotEmpty() && (sec!="tls" || !pin.matches(pcs))) return null
        val alpn=args["alpn"].orEmpty()
        if (alpn.isNotEmpty() && alpn.split(',').any { it !in listOf("h2","http/1.1","h3") }) return null
        return Server(m.groupValues[2],port,m.groupValues[1],sec,name,args["fp"].orEmpty(),args["flow"].orEmpty(),
            args["pbk"].orEmpty(),args["sid"].orEmpty(),args["spx"].orEmpty(),alpn,pcs)
    }
}
