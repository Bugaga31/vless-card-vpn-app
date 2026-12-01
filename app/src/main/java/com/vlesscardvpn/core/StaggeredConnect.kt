package com.vlesscardvpn.core

import java.net.InetAddress
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Interleave resolver-provided families; preserve its first preference and order within a family.
 * No invented NAT64 address and no permanent IPv4-only fallback.
 */
object DualStackOrder {
    fun order(addresses:List<InetAddress>):List<InetAddress> {
        val unique=addresses.distinctBy {it.hostAddress}
        if(unique.isEmpty()) return emptyList()
        val (first,other)=unique.partition {(it.address.size==16)==(unique.first().address.size==16)}
        val result=mutableListOf<InetAddress>()
        for(i in 0 until maxOf(first.size,other.size)) {first.getOrNull(i)?.let(result::add);other.getOrNull(i)?.let(result::add)}
        // 1.2.278: the candidate cap widens 4 -> 6: when the resolver's first choices are dead, the
        // 5th and 6th addresses get a real probe inside the same shared deadline instead of the
        // whole hint failing, so a connect over a half-dead DNS answer succeeds sooner.
        // 1.2.283: the cap widens again 6 -> 8, so the 7th and 8th addresses get the same real
        // probe when a big DNS answer is half dead; the socket cap, stagger, shared deadline and
        // battery sleeps are untouched.
        // 1.2.290: the cap widens 8 -> 10, so the 9th and 10th addresses get the same real probe
        // when a big DNS answer is half dead; with the 40 ms stagger the 10th candidate starts at
        // 360 ms, inside the shared deadline, so the sweep ends no later than before. The socket
        // cap, stagger, shared deadline and battery sleeps are untouched.
        return result.take(10)
    }
}

/** A small Happy-Eyeballs-inspired TCP HINT, not full RFC8305 or authenticated VPN proof.
 * <=10 addresses (1.2.290, was 8), <=5 simultaneous sockets (1.2.288, was 4), 40ms stagger (1.2.289, was 50ms) and one shared deadline.
 * 1.2.276: the stagger is 150ms (was 250ms) and the socket cap 3 (was 2), so the 3rd and
 * 4th candidates start 200ms and 400ms sooner and a full sweep ends sooner;
 * one shared deadline and the battery sleeps are untouched.
 * Return >0 elapsed ms, 0 only for definite failures of ALL addresses, -1 for unknown.
 */
object StaggeredConnect {
    suspend fun <T> hint(candidates:List<T>,budgetMs:Long,
        connect:suspend(T,Long)->Boolean?):Int = coroutineScope {
        // 1.2.283: the probe list cap widens 6 -> 8 alongside the resolver cap above.
        // 1.2.290: the probe list cap widens 8 -> 10 alongside the resolver cap above, so the
        // 9th and 10th addresses get a real probe inside the same shared deadline when a big DNS
        // answer is half dead; the socket cap, stagger, shared deadline and battery sleeps are
        // untouched.
        val list=candidates.take(10)
        if(list.isEmpty() || budgetMs<=0) return@coroutineScope -1
        val started=System.nanoTime();val budget=budgetMs.coerceAtMost(60000L)
        // 1.2.281: the socket cap widens 3 -> 4, so a 4th candidate probes alongside the first
        // three and a sweep over half-dead DNS answers concludes sooner; the stagger, shared
        // deadline and battery sleeps are untouched.
        // 1.2.288: the socket cap widens 4 -> 5, so a 5th candidate probes alongside the first
        // four and the second wave of a sweep over a big or half-dead DNS answer starts one slot
        // sooner; the stagger, shared deadline and battery sleeps are untouched.
        val responses=Channel<Boolean?>(list.size);val sem=Semaphore(5)
        // 1.2.280: the stagger tightens again 150 ms -> 100 ms, so the 2nd..6th candidates start
        // sooner and a full sweep over half-dead DNS ends sooner; the socket cap, shared deadline
        // and battery sleeps are untouched.
        val jobs=list.mapIndexed {i,target->launch {
            // 1.2.282: the stagger tightens again 100 ms -> 75 ms, so candidates 2..6 start
            // sooner and the sweep ends sooner; socket cap, shared deadline and battery
            // sleeps are untouched.
            // 1.2.284: the stagger tightens once more 75 ms -> 50 ms, so candidates 2..8 start
            // sooner still (the 4 parallel sockets all fill by 150 ms instead of 225 ms and the
            // 8th candidate starts at 350 ms instead of 525 ms) and a sweep over half-dead DNS
            // concludes sooner; the socket cap, shared deadline and battery sleeps are untouched.
            // 1.2.289: the stagger tightens 50 ms -> 40 ms, so with the widened 5-socket cap the
            // five parallel sockets all fill by 160 ms instead of 200 ms and the 8th candidate
            // starts at 280 ms instead of 350 ms; a sweep over a half-dead DNS answer concludes
            // sooner. The socket cap, shared deadline and battery sleeps are untouched.
            delay(i*40L)
            val result=sem.withPermit {
                val left=budget-(System.nanoTime()-started)/1000000L
                if(left<=0) null else try {connect(target,left)}
                catch(e:CancellationException) {throw e} catch(_:Exception) {false}
            }
            responses.send(result)
        }}
        try {
            withTimeoutOrNull(budget) {
                var unknown=false
                repeat(list.size) {
                    when(responses.receive()) {
                        true->return@withTimeoutOrNull ((System.nanoTime()-started)/1000000L).toInt().coerceAtLeast(1)
                        null->unknown=true
                        false->Unit
                    }
                }
                if(unknown) -1 else 0
            } ?: -1
        } finally {jobs.forEach {it.cancel()};responses.close()}
    }
}
