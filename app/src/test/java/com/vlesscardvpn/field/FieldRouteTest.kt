package com.vlesscardvpn.field

import com.vlesscardvpn.BuildConfig
import com.vlesscardvpn.xray.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FieldRouteTest {
    private val one="45.1.1.1"
    private val two="91.1.1.1"
    private fun cidr(ip:String)=CountryIndex.numeric(ip)!!.let { it..it }
    private val db=CountryIndex(listOf(cidr(one),cidr(two)),listOf("RU","DE"),listOf(cidr(one)))
    private fun url(ip:String)="vless://7e175859-45ae-4e31-b401-780d96c84466@$ip:443?security=tls&sni=site.test#RU"
    private val a=FieldNode.parse(url(one),db)!!
    private val b=FieldNode.parse(url(two),db)!!
    private val auth=SocksAuth(10809,"user","pass")
    @Test fun noGuessesFromCountryLabels() {
        assertEquals("RU",a.country)
        assertEquals("DE",b.country)
        assertNull(db.country("ru.test"))
        assertNull(db.country("45.01.1.1"))
        assertNull(db.country("91.1.1.2"))
        assertNull(CountryIndex(listOf(cidr(one)),listOf("RU"),emptyList()).country(one))
        assertNull(CountryIndex(listOf(cidr(one)),listOf("NL"),listOf(cidr(one))).country(one))
    }
    @Test fun incompleteAndInvalidProfilesNeverBecomePaths() {
        assertFalse(FieldCatalog.parse(url(one),db).ready)
        assertFalse(FieldCatalog.parse(url(two),db).ready)
        assertTrue(FieldCatalog.parse(url(one)+"\n"+url(two),db).ready)
        for(change in listOf("none","tls&allowInsecure=1","tls&type=ws","tls&type=xhttp","reality","tls&ech=auto"))
            assertNull(FieldNode.parse(url(one).replace("tls",change),db))
        assertThrows(IllegalArgumentException::class.java) { FieldRoute(b,a,FieldRoute.Profile.LIGHT) }
        assertThrows(IllegalArgumentException::class.java) { FieldRoute(a,a,FieldRoute.Profile.LIGHT) }
    }
    @Test fun emulatorIsNeverAcceptedInProduction() {
        val link=url("10.0.2.2").replace("443","8444").replace("site.test","node.test&pcs="+"0".repeat(64))
        assertEquals(BuildConfig.DEBUG,FieldNode.parse(link,db)!=null)
    }
    @Test fun strictConfigAcrossAllMasks() {
        for(profile in FieldRoute.Profile.values()) {
            val root=JSONObject(FieldRoute(a,b,profile).config(auth))
            val outs=root.getJSONArray("outbounds")
            val all=(0 until outs.length()).map { outs.getJSONObject(it) }
            assertEquals(2,all.count { it.getString("protocol")=="vless" })
            assertFalse(all.any { it.getString("protocol")=="freedom" })
            val entry=all.single { it.getString("tag")=="ru-entry" }.getJSONObject("streamSettings")
            assertTrue(entry.has("finalmask"))
            assertFalse(entry.getJSONObject("sockopt").has("dialerProxy"))
            assertEquals("ru-entry",outs.getJSONObject(0).getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
            val rules=root.getJSONObject("routing").getJSONArray("rules")
            assertTrue((0 until rules.length()).none { rules.getJSONObject(it).getString("outboundTag")=="ru-entry" })
            assertEquals("proxy-0",(0 until rules.length()).map {rules.getJSONObject(it)}.first {it.optJSONArray("inboundTag")?.optString(0)=="dns-module"}.getString("outboundTag"))
            assertEquals("password",root.getJSONArray("inbounds").getJSONObject(0).getJSONObject("settings").getString("auth"))
        }
    }
    @Test fun engineLossDoesNotValidateAnotherMask() {
        val mask=Mask("custom","custom","chrome",dpi="absent")
        for(current in listOf(null,14441)) assertThrows(IllegalArgumentException::class.java) {
            XrayConfigBuilder.testConfig(listOf(a.server to mask),listOf(22001),current)
        }
    }
    @Test fun interruptionDoesNotCreateSuccess() {
        val samples=List(5) { Reading(80,true,true) }
        val trial=Trial(Link.CELL,"Баланс","DE",1100,samples,0)
        assertEquals("Серия пройдена",trial.status)
        assertEquals("Были сбои",trial.copy(readings=samples.drop(1)+Reading(90,false,true)).status)
        assertEquals("Были сбои",trial.copy(readings=samples.drop(1)+Reading(80,true,false)).status)
        assertEquals("Большой разброс",trial.copy(readings=samples.drop(1)+Reading(1500,true,true)).status)
        val wifi=trial.copy(kind=Link.WIFI,readings=samples.take(4))
        val s=FieldState(live=true,reports=mapOf(Link.CELL to trial,Link.WIFI to wifi)).interrupt()
        assertTrue(s.reports.getValue(Link.WIFI).stopped)
        assertFalse(s.reports.getValue(Link.CELL).stopped)
        assertFalse(s.live)
        assertEquals(Link.CELL,Link.from("Моб.: secret"))
        assertEquals(Link.WIFI,Link.from("Wi-Fi · secret"))
        assertFalse(trial.text().contains("secret"))
    }
}
