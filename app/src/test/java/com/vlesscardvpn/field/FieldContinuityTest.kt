package com.vlesscardvpn.field

import com.vlesscardvpn.core.NetworkHandoff
import java.io.Closeable
import org.junit.Test
import org.junit.Assert.*

class FieldContinuityTest {
    @Test fun backupFixtureIsDebugOnly() {
        val node=com.vlesscardvpn.model.Server("reserve","vless","127.0.0.2",9444,"test",security="tls",sni="node.test",pcs="0".repeat(64))
        assertEquals(com.vlesscardvpn.BuildConfig.DEBUG,com.vlesscardvpn.core.ServerOnlyPolicy.userRoute(node))
        assertFalse(com.vlesscardvpn.core.ServerOnlyPolicy.userRoute(node.copy(port=9445)))
    }
    @Test fun telegramAloneNeverRemovesTheBridge() {
        for (misses in 0..12) {
            assertEquals(Continuity.Action.SERVICE_ONLY,Continuity.decide(Reading(102,true,false),misses))
            assertEquals(Continuity.Action.KEEP,Continuity.decide(Reading(190,true,null),misses))
        }
    }
    @Test fun requireTwoTransportFailures() {
        for (p in listOf(Reading(0,true,null),Reading(-1,false,false),Reading(120,false,true))) {
            assertEquals(Continuity.Action.VERIFY,Continuity.decide(p,0))
            assertEquals(Continuity.Action.REPAIR,Continuity.decide(p,1))
        }
    }
    @Test fun linkAdditionsAreNotOutages() {
        val n=NetworkHandoff.Snapshot("1","Wi-Fi","m,n")
        assertTrue(Continuity.same(n,n.copy(path="k,m,n")))
        assertFalse(Continuity.same(n,n.copy(path="m,t")))
        assertFalse(Continuity.same(n,n.copy(handle="2")))
        assertFalse(Continuity.same(n,null))
    }
    @Test fun handoffHasOneOwner() {
        var count=0
        val slot=HandoffSlot<Closeable>()
        fun fill()=slot.offer(FieldRace.Result(Closeable { count++ },Reading(80,true,null)))
        fill()
        val taken=slot.consume()!!
        slot.close()
        assertEquals(0,count)
        taken.session.close()
        fill()
        slot.close()
        slot.close()
        assertEquals(2,count)
    }
    @Test fun coldPassKeepsAFullLane() {
        assertEquals(4800L,Continuity.budget(1900,0,4,12))
        assertEquals(1900L,Continuity.budget(1900,2,4,12))
        assertEquals(4800L,Continuity.budget(1900,2,4,3))
        assertEquals(4800L,Continuity.budget(0,2,4,12))
    }
}
