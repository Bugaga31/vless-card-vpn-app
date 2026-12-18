package com.vlesscardvpn

import com.vlesscardvpn.core.*
import com.vlesscardvpn.model.Server
import com.vlesscardvpn.model.Settings
import com.vlesscardvpn.model.Subs
import com.vlesscardvpn.xray.XrayConfigBuilder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RoutePrivacy503Test {
    private val server = Server("Test", "vless", "192.0.2.1", 443, "00000000-0000-4000-8000-000000000001", security = "tls", sni = "node.test")
    private val strict = Settings(tunnelOnly = true, ruWhitelist = true, ruAllDirect = true, ruDns = true,
        dnsAuto = false, dnsUrl = "localhost", alwaysDirect = listOf("example.net"), lanShare = true,
        proxyOnly = true, perApp = true, apps = listOf("org.example"))
    private fun config(s: Settings) = JSONObject(XrayConfigBuilder.vpnConfig(
        listOf(server to null), s, null, listen = "0.0.0.0", httpPort = 12345))
    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

    @Test fun noStrictDirectRouteOrOutboundEvenWithLegacySettings() {
        for (tor in listOf(false, true)) {
            val c = config(strict.copy(torAll = tor))
            val rules = c.getJSONObject("routing").getJSONArray("rules").objects()
            assertFalse(rules.any { it.optString("outboundTag") == "direct" })
            assertTrue(rules.any { it.optString("outboundTag") == "block" && "geoip:private" in it.toString() })
            assertFalse(c.getJSONArray("outbounds").objects().any { it.optString("protocol") == "freedom" })
            val dns = c.getJSONObject("dns").getJSONArray("servers").objects()
            assertEquals(DnsPolicy.ENCRYPTED, dns.map { it.getString("address") })
            assertTrue(rules.first().getString("outboundTag") == "dns-out")
            assertTrue(c.getJSONArray("inbounds").objects().all { it.getString("listen") == "127.0.0.1" })
        }
    }

    @Test fun oldPreferencesRemainReversible() {
        val restored = Settings.fromJson(strict.toJson())
        assertTrue(restored.tunnelOnly && restored.ruAllDirect && restored.ruWhitelist)
        assertFalse(RoutePrivacy.from(restored).directRu)
        assertTrue(RoutePrivacy.from(restored).autoDns)
        assertTrue(RoutePrivacy.from(restored.copy(tunnelOnly = false)).geo)
        assertFalse(Settings.fromJson(JSONObject()).tunnelOnly)
        assertNotEquals(AutoChainRunner.settingsKey(strict), AutoChainRunner.settingsKey(strict.copy(tunnelOnly = false)))
    }

    @Test fun diagnosticsRequireCurrentTunnelAndDoNotCreateDirectConnections() {
        val plain = Tunnel.Status(Tunnel.State.CONNECTED, privacy = RoutePrivacy.from(Settings()))
        assertFalse(Diagnose.canTest(Tunnel.Status(), 10808, false))
        assertFalse(Diagnose.canTest(plain, null, false))
        assertFalse(Diagnose.canTest(plain, 10808, true))
        assertTrue(Diagnose.canTest(plain, 10808, false))
        assertTrue(Diagnose.canTest(plain.copy(privacy = RoutePrivacy.from(strict)), 10808, true))
        val report = kotlinx.coroutines.runBlocking { Diagnose.report() }
        assertTrue(report.contains("подключите VPN"))
    }

    @Test fun downloadsWaitForStrictSessionInBothDirections() {
        assertTrue(RoutePrivacy.requiresTunnel(true, null))
        assertTrue(RoutePrivacy.requiresTunnel(false, RoutePrivacy.from(strict)))
        assertTrue(RoutePrivacy.requiresTunnel(true, RoutePrivacy.from(Settings())))
        assertFalse(RoutePrivacy.requiresTunnel(false, RoutePrivacy.from(Settings())))
    }

    @Test fun manualEntryDoesNotBecomeAnAutoCandidate() {
        val entry = server.copy(name = "🇷🇺 personal", source = "manual")
        assertFalse(AutoEligibility.selectable(entry, automatic = true))
        assertTrue(AutoEligibility.selectable(entry, automatic = false))
        assertFalse(AutoEligibility.selectable(entry.copy(source = "subscription"), automatic = false))
        assertFalse(AutoEligibility.selectable(entry.copy(address = "localhost"), automatic = false))
        assertEquals(listOf(entry), AutoEligibility.clean(AppState(servers = listOf(entry))).servers)
    }

    @Test fun migratesOnlyKnownPublicSources() {
        val old = "https://raw.githubusercontent.com/Bugaga31/vless-card-vpn/servers/works.txt"
        val original = Settings(rev = 84, subscriptions = listOf(old, old + "?personal", Subs.CLOUD_WORKS))
        val updated = Settings.migrate(original)
        assertEquals(listOf(Subs.CLOUD_WORKS, old + "?personal"), updated.subscriptions)
        assertEquals(updated, Settings.migrate(updated))
        assertEquals(Subs.CLOUD_WORKS, Store.decode(Store.encode(AppState(listOf(server.copy(source = old)),
            settings = original))).servers.single().source)
        assertTrue(Settings.migrate(Settings(rev = 84, subscriptions = emptyList())).subscriptions.isEmpty())
    }

    @Test fun fastestLiveHintSurvivesRankingAndFailuresAreNotPromoted() {
        val a = server
        val b = server.copy(address = "192.0.2.2")
        val verified = listOf(a, b)
        assertEquals(listOf(b), AutoPrimaryPolicy.startPool(verified, mapOf(a.id to 300, b.id to 42)))
        assertEquals(listOf(a), AutoPrimaryPolicy.startPool(verified, mapOf(a.id to -1, b.id to 0)))
        assertEquals(verified, AutoPrimaryPolicy.startPool(verified, emptyMap()))
        assertTrue(AutoPrimaryPolicy.startPool(verified, mapOf(a.id to 0, b.id to 0)).isEmpty())
    }

    @Test fun updateNamesAndVersionRangesAgreeWithV2() {
        assertEquals(499, Updater.codeOf("v1.2.388"))
        assertEquals(500, Updater.codeOf("v2.0.0"))
        assertEquals(503, Updater.codeOf("v2.0.3"))
        for (tag in listOf("v1.2.389", "v2.0.01", "v2.0.-1", "v2.0.2147483647", "v2.0.3/extra", "v2.1.3"))
            assertEquals(tag, 0, Updater.codeOf(tag))
        assertEquals("vless-card-vpn-2.0.3-arm64-v8a.apk", Updater.apkName("v2.0.3", true))
        assertEquals("vless-card-vpn-2.0.3-universal.apk", Updater.apkName("v2.0.3", false))
    }
}
