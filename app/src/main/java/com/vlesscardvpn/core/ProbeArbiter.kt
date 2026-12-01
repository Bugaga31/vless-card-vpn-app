package com.vlesscardvpn.core

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** A single test-core permit. Foreground gets the next permit, not an unsafe kill of a running probe.
 *  1.2.259: a background waiter used to re-poll the permit every 20 ms while a foreground probe held it,
 *  ~50 CPU wakes per second for the whole foreground run; the foreground permit is released only when its
 *  probe finishes anyway, so the re-poll pace is 500 ms — the background starts within half a second of the
 *  free permit, the foreground hand-off is untouched.
 *  1.2.261: while the phone sleeps the same background re-poll stretches to 5 s — the permit is
 *  released by the foreground probe finishing, not by the waiter noticing faster, so 2 CPU wakes a
 *  second through a dark-screen probe bought nothing; on wake the next cycle is back at 500 ms.
 *  1.2.291: a permit hold is bounded by HOLD_CAP_MS. A wedged holder (native core start/stop stuck,
 *  a probe that never returns) used to keep the arbiter's mutex locked forever and every later
 *  probe queued behind it, which surfaced as "pinging never starts". Now an over-long hold is cut
 *  at the cap, the mutex is released in the normal finally and the queue keeps moving; the holder's
 *  caller sees a failed probe instead of an endless wait. Legitimate holds sit far below the cap:
 *  probe budgets are ~6.5 s, the auto-chain compare is bounded by AutoChainSelection.TOTAL_MS and
 *  a speed run is 3 s per variant. An inner withTimeout of the block is left untouched: the
 *  elapsed-time check only converts a timeout that actually matches this cap. */
object ProbeArbiter {
    data class Snapshot(val active:String="idle",val foregroundWaiting:Int=0,val lastWaitMs:Long=0,val completed:Long=0)
    val state=MutableStateFlow(Snapshot())
    private val mutex=Mutex()
    private val urgent=AtomicInteger()
    private fun waiting() {state.update {it.copy(foregroundWaiting=urgent.get().coerceAtLeast(0))}}
    /** 1.2.261: asleep the permit re-poll stretches 500 ms -> 5 s (screenInteractive, a cheap
     *  cached read from PhonePower) so a dark-screen foreground probe no longer wakes the CPU
     *  twice a second just for the waiter's polling. */
    private fun waitMs(): Long = if (PhonePower.state.value.screenInteractive) 500L else 5_000L
    /** 1.2.291: ceiling for one permit hold; wedged holders are cut here so the queue never freezes. */
    private const val HOLD_CAP_MS = 120_000L

    suspend fun <T> withPermit(foreground:Boolean=false,block:suspend ()->T):T {
        val start=SystemClock.elapsedRealtime()
        var registered=foreground
        if(registered) {urgent.incrementAndGet();waiting()}
        try {
            while(true) {
                if(!foreground && urgent.get()>0) {delay(waitMs());continue}
                mutex.lock()
                if(!foreground && urgent.get()>0) {mutex.unlock();delay(waitMs());continue}
                if(registered) {urgent.decrementAndGet();registered=false}
                state.update {it.copy(active=if(foreground) "foreground" else "background",foregroundWaiting=urgent.get().coerceAtLeast(0),lastWaitMs=(SystemClock.elapsedRealtime()-start).coerceAtLeast(0))}
                val holdStart=SystemClock.elapsedRealtime()
                try {return withTimeout(HOLD_CAP_MS) {block()}}
                catch(e:TimeoutCancellationException) {
                    if(SystemClock.elapsedRealtime()-holdStart>=HOLD_CAP_MS-1_000L)
                        throw IllegalStateException("probe permit hold exceeded ${HOLD_CAP_MS/1000}s; queue unblocked",e)
                    throw e
                }
                finally {
                    state.update {it.copy(active="idle",foregroundWaiting=urgent.get().coerceAtLeast(0),completed=(it.completed+1).coerceAtMost(1_000_000))}
                    mutex.unlock()
                }
            }
        } finally {if(registered) {urgent.decrementAndGet();waiting()}}
    }
    fun report():JSONObject {
        val s=state.value
        return JSONObject().put("active",s.active).put("foreground_waiting",s.foregroundWaiting)
            .put("last_permit_wait_ms",s.lastWaitMs).put("completed_batches",s.completed)
    }
}
