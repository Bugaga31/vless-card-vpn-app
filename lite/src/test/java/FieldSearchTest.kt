package com.vlesscardvpn.field

import com.vlesscardvpn.xray.SocksAuth
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class FieldSearchTest {
    private val now = 2*FieldHints.TTL
    private val good = Reading(147,true,true)
    private val bad = Reading(0,false,false)
    private fun range(address: String) = CountryIndex.numeric(address)!!.let { it..it }
    private val ips = (1..8).map { "45.1.1.$it" } + (1..6).map { "91.1.1.$it" }
    private val geo = CountryIndex(ips.map(::range), List(8){"RU"}+listOf("DE","DE","FI","GB","NL","FI"),
        ips.take(8).map(::range))
    private fun link(ip: String) = "vless://7e175859-45ae-4e31-b401-780d96c84466@$ip:443?security=tls&sni=site.test"
    private fun lines(list: List<String>) = list.joinToString("\n",transform=::link)
    private val book = FieldCatalog.publicLists(lines(ips.take(3)+ips.drop(8)),lines(ips),geo)
    private val path = FieldRoute(book.entries.first(),book.exits.first(),FieldRoute.Profile.BALANCED,5)

    @Test fun feedPriorityAndDiversitySurviveEncryptedStateRoundtrip() {
        val c = FieldCatalog.restore(book.compact,geo)
        assertEquals(3,c.preferredEntries)
        assertEquals(6,c.preferredExits)
        assertEquals(8,c.entries.size)
        assertEquals(4,c.exits.take(4).map { it.country }.distinct().size)
        assertEquals(book.compact,c.compact)
        assertEquals(0,FieldCatalog.parse(c.compact,geo).preferredEntries)
        repeat(30) {
            val batch=FieldPlan(c,Link.WIFI,Random(it)).take(emptyList(),4)
            assertTrue(batch.take(3).all { it.entry in c.entries.take(3) })
            assertTrue(batch.last().entry in c.entries.drop(3))
            assertEquals(4,batch.map { it.exit.country }.distinct().size)
        }
    }

    @Test fun noLockedPairsOrDuplicateSmallCatalogues() {
        for (m in 1..6) for (n in 1..6) {
            val c=FieldCatalog.parse(lines(ips.take(m)+ips.takeLast(n)),geo)
            val plan=FieldPlan(c,Link.CELL,Random(7))
            val routes=plan.take(emptyList(),m*n*3+1)
            assertEquals(m*n*3,routes.map { Triple(it.entry,it.exit,it.profile) }.distinct().size)
            assertEquals(FieldRoute.Profile.MOBILE,routes.first().profile)
            assertTrue(routes.all { it.entry.country=="RU" && it.exit.country!="RU" })
        }
    }

    @Test fun historyExpiresAndNeverSuppliesMissingServers() {
        val hints=FieldHints.read(null,now)
        hints.remember(Link.WIFI,path,now,true)
        val raw=hints.encode()
        assertFalse(raw.contains("vless://"))
        assertFalse(raw.contains(path.entry.server.address))
        val h=FieldHints.read(raw,now)
        assertEquals(5,h.routes(Link.WIFI,book,now).single().tuning)
        assertTrue(h.routes(Link.CELL,book,now).isEmpty())
        assertTrue(h.routes(Link.WIFI,book,now+FieldHints.TTL+1).isEmpty())
        assertTrue(h.routes(Link.WIFI,book,now-1).isEmpty())
        assertTrue(h.routes(Link.WIFI,FieldCatalog.parse(lines(ips.drop(1)),geo),now).isEmpty())
        assertTrue(FieldHints.read(raw.dropLast(1)+"999",now).routes(Link.WIFI,book,now).isEmpty())
        for (e in book.entries.drop(1)) {
            h.remember(Link.WIFI,FieldRoute(e,path.exit,path.profile),now,false)
        }
        val candidates=h.routes(Link.WIFI,book,now)
        assertEquals(4,candidates.size)
        assertEquals(path.entry,candidates.first().entry)
        assertEquals(5,FieldPlan(book,Link.WIFI).take(candidates,12).first().tuning)
    }

    @Test fun scoreRejectsOutliersFailuresAndTinyImprovements() {
        assertNull(Rhythm.fit(listOf(good)))
        for (failure in listOf(bad,good.copy(dns=false),good.copy(telegram=false))) {
            assertNull(Rhythm.fit(listOf(good,failure)))
            assertNull(ProfileChoice.score(listOf(failure,good)))
        }
        assertTrue(Rhythm.fit(listOf(good,good))!! < Rhythm.fit(listOf(good,good.copy(ms=700)))!!)
        assertFalse(ProfileChoice.better(220,205))
        assertTrue(ProfileChoice.better(220,157))
        assertEquals(450,ProfileChoice.score(listOf(good,good.copy(ms=450))))
    }

    @Test fun fittedProfileOnlyTouchesTheEntryWriter() {
        val auth=SocksAuth(10809,"user","pass")
        val reference=JSONObject(path.config(auth))
        val variants=mutableSetOf<String>()
        for (i in 1..Rhythm.MAX) {
            val cfg=JSONObject(FieldRoute(path.entry,path.exit,path.profile,i).config(auth))
            val outs=cfg.getJSONArray("outbounds")
            val entry=(0 until outs.length()).map { outs.getJSONObject(it) }.single { it.getString("tag")=="ru-entry" }
            val stream=entry.getJSONObject("streamSettings")
            variants.add(stream.getJSONObject("finalmask").toString())
            assertEquals("site.test",stream.getJSONObject("tlsSettings").getString("serverName"))
            assertTrue(stream.getJSONObject("finalmask").getJSONArray("tcp").length()==1)
            assertEquals(reference.getJSONArray("outbounds").getJSONObject(0).toString(),outs.getJSONObject(0).toString())
            assertEquals(reference.getJSONObject("routing").toString(),cfg.getJSONObject("routing").toString())
        }
        assertEquals(Rhythm.MAX,variants.size)
        for (invalid in listOf(-1,33)) assertThrows(IllegalArgumentException::class.java) {
            FieldRoute(path.entry,path.exit,path.profile,invalid)
        }
    }

    private class Resource(val id: Int,val closed: AtomicInteger): Closeable {
        private var done=false
        override fun close() { check(!done); done=true; closed.incrementAndGet() }
    }

    @Test fun rollingQueueDoesNotWaitForStalledNeighbours() = runBlocking {
        val closed=AtomicInteger()
        val rejected=AtomicInteger()
        val result=withTimeout(2000L) {
            FieldRace.first((1..12).toList(),3,0,{ true },{ Resource(it,closed) },{
                when(it.id) {
                    1,2 -> awaitCancellation()
                    3 -> bad
                    else -> good
                }
            },{ rejected.incrementAndGet() })
        }!!
        assertEquals(4,result.session.id)
        assertEquals(1,rejected.get())
        assertEquals(3,closed.get())
        result.session.close()
        assertEquals(4,closed.get())
    }

    @Test fun rememberedWinnerCanFinishWithoutOpeningOtherSlots() = runBlocking {
        val closed=AtomicInteger()
        val created=AtomicInteger()
        val result=FieldRace.first((1..5).toList(),4,Rhythm.headStart(true),{ true },{
            created.incrementAndGet()
            Resource(it,closed)
        },{ good },{ fail() })!!
        assertEquals(1,created.get())
        assertEquals(0,closed.get())
        result.session.close()
        assertEquals(1,closed.get())
    }

    @Test fun partialEvidenceCannotWinAndNoResourceLeaks() = runBlocking {
        val closed=AtomicInteger()
        val rejected=AtomicInteger()
        val result=FieldRace.first(listOf(1,2,3,4),3,0,{ true },{ Resource(it,closed) },{
            when (it.id) {
                1 -> good.copy(telegram=false)
                2 -> good.copy(dns=false)
                3 -> throw IllegalStateException()
                else -> bad
            }
        },{ rejected.incrementAndGet() })
        assertNull(result)
        assertEquals(4,rejected.get())
        assertEquals(4,closed.get())
    }

    @Test fun cancellingSearchClosesAllActiveSessions() = runBlocking {
        val closed=AtomicInteger()
        val busy=CompletableDeferred<Unit>()
        val search=launch {
            FieldRace.first((1..12).toList(),4,0,{ true },{ Resource(it,closed) },{
                if (it.id==4) busy.complete(Unit)
                awaitCancellation()
            },{ fail() })
        }
        withTimeout(2000L) { busy.await() }
        search.cancelAndJoin()
        assertEquals(4,closed.get())
    }

    @Test fun diagnosticRecordsOneBlockingCheckPerRejection() {
        val stats=SearchStats(Link.CELL).reject(null).reject(bad)
            .reject(good.copy(dns=false)).reject(good.copy(telegram=false))
        assertEquals(4,stats.failed)
        assertEquals(1,stats.tg)
        assertEquals(1,stats.dns)
        assertEquals(1,stats.web)
        assertTrue(FieldPlan.pause(8,false) < 10000)
        assertFalse(stats.text().contains("vless://"))
    }
}
