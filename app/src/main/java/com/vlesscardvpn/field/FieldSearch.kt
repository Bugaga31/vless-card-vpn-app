package com.vlesscardvpn.field

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.selects.onTimeout
import java.io.Closeable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** A hint is never a successful check. Look up both endpoints in today's validated catalogue. */
internal class FieldHints private constructor(private val rows: MutableList<Hint>) {
    private data class Hint(val link: Link, val time: Long, val entry: String, val exit: String,
                            val profile: FieldRoute.Profile, val tuning: Int)
    companion object {
        const val TTL = 24 * 60 * 60 * 1000L
        fun read(raw: String?, now: Long): FieldHints {
            val rows = raw.orEmpty().lineSequence().take(12).mapNotNull { line ->
                val v = line.split(' ')
                if (v.size != 6) return@mapNotNull null
                runCatching { Hint(Link.valueOf(v[0]), v[1].toLong(), v[2], v[3],
                    FieldRoute.Profile.valueOf(v[4]), v[5].toInt()) }.getOrNull()?.takeIf { it.time in (now-TTL)..now && it.tuning in 0..Rhythm.MAX }
            }.toMutableList()
            return FieldHints(rows)
        }
    }
    fun encode(): String = rows.joinToString("\n") { "${it.link} ${it.time} ${it.entry} ${it.exit} ${it.profile} ${it.tuning}" }
    fun remember(link: Link, route: FieldRoute, now: Long, primary: Boolean) {
        val hint = Hint(link,now,route.entry.server.id,route.exit.server.id,route.profile,route.tuning)
        rows.removeAll { it.link==link && it.entry==hint.entry || it.time !in (now-TTL)..now }
        val head = rows.indexOfFirst { it.link==link }
        rows.add(if (primary || head<0) 0 else head+1,hint)
        rows.removeAll(rows.filter { it.link==link }.drop(4).toSet())
    }
    fun discard(link: Link, route: FieldRoute) {
        rows.removeAll { it.link==link && it.entry==route.entry.server.id && it.exit==route.exit.server.id }
    }
    fun routes(link: Link, catalog: FieldCatalog, now: Long): List<FieldRoute> {
        val matching=rows.filter { it.link==link && it.time in (now-TTL)..now }
        if (matching.isEmpty()) return emptyList()
        val entries=catalog.entries.associateBy { it.server.id }
        val exits=catalog.exits.associateBy { it.server.id }
        return matching.mapNotNull { h ->
            val entry=entries[h.entry] ?: return@mapNotNull null
            val exit=exits[h.exit] ?: return@mapNotNull null
            FieldRoute(entry,exit,h.profile,h.tuning)
        }
    }
}

/** Prefer a reproducible gain on the same pair. A failed or isolated quick reply cannot win. */
internal object ProfileChoice {
    fun score(samples: List<Reading>): Int? =
        samples.takeLast(2).takeIf { it.size==2 && it.all(Reading::ok) }?.maxOf { it.ms }

    fun better(current: Int, alternative: Int): Boolean =
        current > 0 && alternative > 0 && current-alternative >= maxOf(40,current/6)
}

/** The first wave favours successful cloud transfers, with room for other locally available nodes.
 * Rotate partners after each pass; even equal pool sizes cannot lock the search to one pairing.
 */
internal class FieldPlan(catalog: FieldCatalog, link: Link, private val random: Random = Random.Default) {
    private fun order(nodes: List<FieldNode>, priority: Int): List<FieldNode> {
        // Avoid spending every concurrent slot on a single subnet or country.
        fun spread(pool: List<FieldNode>): List<FieldNode> {
            val depth=mutableMapOf<String,Int>()
            return pool.shuffled(random).map { node ->
                val key=if(node.country=="RU") node.server.address.substringBeforeLast('.') else node.country
                val rank=depth[key] ?: 0
                depth[key]=rank+1
                rank to node
            }.sortedBy { it.first }.map { it.second }
        }
        val good = spread(nodes.take(priority))
        val rest = spread(nodes.drop(priority))
        if (good.isEmpty() || rest.isEmpty()) return good+rest
        val order = mutableListOf<FieldNode>()
        var j=0
        for (n in good) {
            order.add(n)
            if (order.size%4==3 && j<rest.size) order.add(rest[j++])
        }
        return order+rest.drop(j)
    }
    private val entries=order(catalog.entries,catalog.preferredEntries)
    private val exits=order(catalog.exits,catalog.preferredExits)
    private val profiles=FieldRoute.Profile.values()
    private val offset=if (link==Link.CELL) FieldRoute.Profile.MOBILE.ordinal else 0
    private var cursor=0L
    private fun at(i: Long): FieldRoute {
        val span=maxOf(entries.size,exits.size)
        val step=(i/span).toInt()
        val pos=(i%span).toInt()
        val entry=entries[(pos + if (entries.size<=exits.size) step else 0)%entries.size]
        val exit=exits[(pos + if (entries.size>exits.size) step else 0)%exits.size]
        return FieldRoute(entry,exit,profiles[(pos+step%minOf(entries.size,exits.size)+step/minOf(entries.size,exits.size)+offset)%profiles.size])
    }
    fun take(hints: List<FieldRoute>, limit: Int): List<FieldRoute> {
        val rows=linkedMapOf<Triple<FieldNode,FieldNode,Int>,FieldRoute>()
        fun add(r: FieldRoute) { if (rows.size<limit) rows.putIfAbsent(Triple(r.entry,r.exit,r.variant),r) }
        hints.forEach(::add)
        val end=cursor+minOf(entries.size*exits.size*profiles.size,limit*3)
        while (rows.size<limit && cursor<end) add(at(cursor++))
        return rows.values.toList()
    }
    fun spares(route: FieldRoute, round: Int = 0): List<FieldRoute> {
        val pool=(0..15).map { at(cursor+round*3+it) }
        val candidates=pool.filter { it.entry!=route.entry }.distinctBy { it.entry }.take(3)
        return candidates+route.alternate()
    }

    /** The same working entry with a different exit can rescue a small catalogue, too. */
    fun repair(route: FieldRoute, reserves: List<FieldRoute>, offset: Int, limit: Int): List<FieldRoute> {
        val pool=(0..15).map { at(cursor+offset*limit+it) }
        val pairs=(reserves+pool).filter { it.entry!=route.entry || it.exit!=route.exit }
            .distinctBy { it.entry to it.exit }
        val different=pairs.filter { it.entry!=route.entry }
        val same=pairs.filter { it.entry==route.entry }
        val partner=exits.firstOrNull { it!=route.exit }?.let { FieldRoute(route.entry,it,route.profile) }
        return (different.take(2)+same.take(1)+listOfNotNull(partner)+different.drop(2)+same.drop(1))
            .distinctBy { it.entry to it.exit }.take(limit)
    }
    companion object {
        fun pause(round: Int, small: Boolean): Long = when {
            small -> if (round<3) 700 else 4000
            round<=2 -> 150
            round<=4 -> 1000
            else -> 4000
        }
    }
}

/** Rolling, bounded work queue. Every acquired resource has exactly one owner even if the
 * network changes or two candidates succeed simultaneously. No barrier between triples. */
internal object FieldRace {
    class Result<S: Closeable>(val session: S, val reading: Reading)
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun <R,S: Closeable> first(
        choices: List<R>, parallelism: Int, headStart: Long, current: () -> Boolean,
        create: (R) -> S, measure: suspend (S) -> Reading,
        rejected: (Reading?) -> Unit,
        quickMs: Long = 0L,
        retrySlow: (R) -> Unit = {}
    ): Result<S>? {
        val owned=ConcurrentLinkedQueue<S>()
        var winner: Result<S>?=null
        try {
            winner=coroutineScope {
                val count=minOf(choices.size,parallelism)
                val events=Channel<Result<S>?>(Channel.UNLIMITED)
                val index=AtomicInteger()
                val workers=List(count) { lane -> launch {
                    try {
                        if (lane>0 && headStart>0L) delay(headStart)
                        while (isActive) {
                            val i=index.getAndIncrement()
                            if (i>=choices.size) break
                            var session: S?=null
                            var reading: Reading?=null
                            var offered=false
                            try {
                                session=create(choices[i])
                                owned.add(session)
                                val budget=Continuity.budget(quickMs,i,count,choices.size)
                                reading=withTimeoutOrNull(budget) { measure(session) }
                                if (reading==null && budget<4800L) retrySlow(choices[i])
                                if (reading?.ok==true) {
                                    offered=events.trySend(Result(session,reading)).isSuccess
                                    break
                                }
                            } catch(e: CancellationException) { throw e }
                            catch(_: Exception) { /* invalid or unavailable candidate */ }
                            finally {
                                if (!offered && session!=null && owned.remove(session)) session.close()
                            }
                            rejected(reading)
                            if (isActive && index.get()<choices.size) delay(60)
                        }
                    } finally { events.trySend(null) }
                } }
                try {
                    var remaining=count
                    var result: Result<S>?=null
                    while (remaining>0 && result==null && current()) {
                        select<Unit> {
                            events.onReceive { result=it; remaining-- }
                            onTimeout(400L) { /* re-check the physical path */ }
                        }
                    }
                    result
                } finally { workers.forEach { it.cancel() } }
            }
            currentCoroutineContext().ensureActive()
            return winner
        } catch (e: Throwable) {
            winner=null
            throw e
        } finally {
            owned.filter { it!==winner?.session }.forEach { it.close() }
        }
    }
}
