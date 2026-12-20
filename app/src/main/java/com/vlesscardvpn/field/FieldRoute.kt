package com.vlesscardvpn.field

import com.vlesscardvpn.model.Settings
import com.vlesscardvpn.xray.Masks
import com.vlesscardvpn.xray.SocksAuth
import com.vlesscardvpn.xray.XrayConfigBuilder
import org.json.JSONObject

/** The sole physical dial target is the entry. No probe, DNS or fallback direct outbound. */
class FieldRoute @JvmOverloads constructor(val entry: FieldNode, val exit: FieldNode,
    val profile: Profile, val tuning: Int = Rhythm.BASE) {
    val label get() = if (tuning==Rhythm.BASE) profile.label else "Ритм"
    val variant get() = if (tuning==Rhythm.BASE) -profile.ordinal-1 else tuning
    enum class Profile(val label: String, val suffix: String) {
        LIGHT("Лёгкий","hello.fast"), BALANCED("Баланс","hello.balanced"), MOBILE("Мобильный","hello.mobile")
    }
    init {
        require(tuning in Rhythm.BASE..Rhythm.MAX)
        require(entry.country=="RU" && exit.country!="RU" && entry.server.address!=exit.server.address)
    }
    fun alternate() = FieldRoute(entry,exit,Profile.values()[(profile.ordinal+1)%Profile.values().size])
    fun config(auth: SocksAuth): String {
        require(auth.auth && auth.pass.isNotBlank())
        val s = entry.server
        val fp = s.fp.ifBlank { "chrome" }
        val exact = if (tuning==Rhythm.BASE) requireNotNull(Masks.byId(fp+"."+profile.suffix))
            else Rhythm.mask(tuning,fp)
        require(Masks.compatible(exact,s) && !exact.viaByeDpi && exact.packets=="tlshello" &&
                exact.sni.isEmpty() && exact.alpn.isEmpty())
        val cfg = JSONObject(XrayConfigBuilder.vpnConfig(
            listOf(exit.server to null), Settings(tunnelOnly=true, blockStun=true, mux=false),
            null, auth, quietLogs=true))
        val outs = cfg.getJSONArray("outbounds")
        val tag = XrayConfigBuilder.PROXY_PREFIX + "0"
        val remote = outs.getJSONObject(0)
        require(remote.getString("tag")==tag && remote.getString("protocol")=="vless")
        remote.getJSONObject("streamSettings").getJSONObject("sockopt").put("dialerProxy","ru-entry")
        for (i in 1 until outs.length()) {
            require(outs.getJSONObject(i).getString("protocol") in setOf("blackhole","dns"))
        }
        val rules = cfg.getJSONObject("routing").getJSONArray("rules")
        for (i in 0 until rules.length()) {
            require(rules.getJSONObject(i).getString("outboundTag") in setOf(tag,"dns-out","block"))
        }
        val first = XrayConfigBuilder.outbound(s,"ru-entry",exact)
        require(first.getJSONObject("streamSettings").has("finalmask"))
        outs.put(first)
        cfg.getJSONObject("log").put("loglevel","none")
        return cfg.toString()
    }
}
