package com.vlesscardvpn.core

import com.vlesscardvpn.model.LinkParser
import com.vlesscardvpn.model.Server
import com.vlesscardvpn.model.Settings
import com.vlesscardvpn.model.Subs
import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class SubscriptionHead505Test {
    private val feed=Subs.CLOUD_WORKS
    private fun row(i:Int)="vless://00000000-0000-4000-8000-000000000001@edge$i.test:443?security=tls&sni=edge$i.test#fixture$i"
    @Test fun onlyExactProjectSourcesSupportPrefixes() {
        assertEquals(2,Settings.DEFAULT_SUBSCRIPTIONS.count(SubscriptionHead::supports))
        assertTrue(SubscriptionHead.supports(feed))
        assertFalse(SubscriptionHead.supports("$feed?user=private"))
        assertFalse(SubscriptionHead.supports(feed.replace("Bugaga31/","User/")))
        assertFalse(SubscriptionHead.supports(Subs.DIMAN))
        assertFalse(SubscriptionHead.supports("https://example.test/works.txt"))
    }
    @Test fun realRowsFromOversizedStreamReachParserWithoutReadingTail() {
        val body=(1..128).joinToString("\r\n",postfix="\r\n") {row(it)}+"x".repeat(4_000_000)
        val data=body.toByteArray()
        val input=ByteArrayInputStream(data)
        val prefix=SubscriptionHead.read(input)!!
        assertTrue(data.size-input.available()<=SubscriptionHead.BYTES)
        val parsed=LinkParser.parseMany(prefix,feed)
        assertEquals(128,parsed.size)
        assertTrue(parsed.all { it.source==feed && it.security=="tls" && it.sni==it.address })
    }
    @Test fun doNotAcceptPartialLastSecurityParameters() {
        val input=(row(1)+"\n"+row(2).substringBefore("?")+"?security=tl").byteInputStream()
        assertEquals(row(1)+"\n",SubscriptionHead.read(input))
        assertNull(SubscriptionHead.read(row(1).byteInputStream()))
        assertNull(SubscriptionHead.read("x".repeat(70000).byteInputStream()))
    }
    @Test fun requireFirstRangeOrWholeResponse() {
        assertTrue(SubscriptionHead.accepted(200,null))
        assertTrue(SubscriptionHead.accepted(206,"bytes 0-65535/4000000"))
        assertFalse(SubscriptionHead.accepted(206,"bytes 256-65535/4000000"))
        assertFalse(SubscriptionHead.accepted(206,null))
        assertFalse(SubscriptionHead.accepted(404,null))
    }
    @Test fun partialResponseCannotReplaceSavedCatalogueOrPersonalEntries() {
        val user=Server("own","vless","own.test",443,"id",source="manual")
        val kept=user.copy(address="saved.test",source=feed)
        val added=kept.copy(address="new.test")
        val old=listOf(user,kept)
        assertEquals(old+added,SubscriptionHead.merge(old,listOf(added,user.copy(source=feed),added,kept),feed,3))
        assertSame(old,SubscriptionHead.merge(old,listOf(added),feed,1))
        assertSame(old,SubscriptionHead.merge(old,listOf(user.copy(address="other.test")),feed,4))
    }
}
