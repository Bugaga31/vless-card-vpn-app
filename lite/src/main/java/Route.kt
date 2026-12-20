package com.vlesscardvpn.field

import com.vlesscardvpn.core.DnsPolicy
import com.vlesscardvpn.xray.SocksAuth
import org.json.JSONObject
import org.json.JSONArray

private fun obj(vararg pairs: Pair<String,Any>)=JSONObject().apply { for ((k,v) in pairs) put(k,v) }
private fun arr(vararg values: Any)=JSONArray().apply { values.forEach { put(it) } }

/** Construct only the two permitted remote outbounds. All DNS upstreams use the exit. */
class FieldRoute @JvmOverloads constructor(val entry:FieldNode,val exit:FieldNode,val profile:Profile,val tuning:Int=0) {
    enum class Profile(val label:String,val length:String,val delay:String,val cap:String) {
        LIGHT("Лёгкий","100-200","0-1","10"), BALANCED("Баланс","64-128","0-1","8"), MOBILE("Мобильный","128-256","0-2","6")
    }
    init { require(entry.country=="RU" && exit.country!="RU" && entry.server.address!=exit.server.address && tuning in 0..Rhythm.MAX) }
    val variant get()=if(tuning==0) -profile.ordinal-1 else tuning
    val label get()=if(tuning==0) profile.label else "Ритм"
    fun alternate()=FieldRoute(entry,exit,Profile.values()[(profile.ordinal+1)%3])
    private fun outbound(node:FieldNode,first:Boolean):JSONObject {
        val s=node.server
        val fp=s.fp.ifBlank { "chrome" }
        val tls=obj("serverName" to s.sni,"fingerprint" to fp)
        val stream=obj("network" to "tcp","security" to s.security)
        when(s.security) {
            "tls" -> {
                if (s.pcs.isNotEmpty()) tls.put("pinnedPeerCertSha256",s.pcs)
                if (s.alpn.isNotEmpty()) tls.put("alpn",JSONArray(s.alpn.split(',')))
                stream.put("tlsSettings",tls)
            }
            "reality" -> {
                tls.put("publicKey",s.pbk).put("shortId",s.sid)
                if (s.spx.isNotEmpty()) tls.put("spiderX",s.spx)
                stream.put("realitySettings",tls)
            }
            else -> error("unsupported transport")
        }
        if (first) {
            val m=if(tuning>0) Rhythm.mask(tuning,fp) else null
            val fragment=obj("packets" to "tlshello","length" to (m?.length ?: profile.length),
                "delay" to (m?.delay ?: profile.delay),"maxSplit" to (m?.maxSplit ?: profile.cap))
            stream.put("finalmask",obj("tcp" to arr(obj("type" to "fragment","settings" to fragment))))
        } else stream.put("sockopt",obj("dialerProxy" to "ru-entry"))
        val user=obj("id" to s.secret,"encryption" to "none")
        if (s.flow.isNotBlank()) user.put("flow",s.flow)
        return obj("tag" to (if(first) "ru-entry" else "proxy-0"),"protocol" to "vless","streamSettings" to stream,
            "settings" to obj("vnext" to arr(obj("address" to s.address,"port" to s.port,"users" to arr(user)))))
    }
    fun config(auth:SocksAuth):String {
        require(auth.user.isNotBlank() && auth.pass.isNotBlank() && auth.port in 1..65535)
        val inbound=obj("tag" to "socks","listen" to "127.0.0.1","port" to auth.port,"protocol" to "socks",
            "settings" to obj("ip" to "127.0.0.1","udp" to true,"auth" to "password",
                "accounts" to arr(obj("user" to auth.user,"pass" to auth.pass))))
        val rules=arr(obj("inboundTag" to arr("socks"),"port" to "53","outboundTag" to "dns-out"),
            obj("inboundTag" to arr("dns-module"),"outboundTag" to "proxy-0"),
            obj("network" to "udp","port" to "443,3478-3481,5349","outboundTag" to "block"),
            obj("network" to "tcp,udp","outboundTag" to "proxy-0"))
        val dns=obj("tag" to "dns-module","queryStrategy" to "UseIPv4","enableParallelQuery" to true,
            "servers" to JSONArray(DnsPolicy.ENCRYPTED.map { obj("address" to it,"timeoutMs" to 2500) }))
        return obj("log" to obj("loglevel" to "none"),"inbounds" to arr(inbound),"dns" to dns,
            "routing" to obj("domainStrategy" to "AsIs","rules" to rules),
            "outbounds" to arr(outbound(exit,false),outbound(entry,true),obj("tag" to "block","protocol" to "blackhole"),
                obj("tag" to "dns-out","protocol" to "dns","settings" to obj("nonIPQuery" to "skip")))).toString()
    }
}
