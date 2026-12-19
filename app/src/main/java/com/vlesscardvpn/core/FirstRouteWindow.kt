package com.vlesscardvpn.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** TCP hints can order work, but only the selected app checks can approve a route. */
object FirstRouteWindow {
    const val DEADLINE_MS = 750L
    const val GRACE_MS = 160L
    fun size(slots:Int) = slots.coerceIn(1,64)

    /** Preserve completed hints when a resolver, TCP race or queued socket is still pending. */
    suspend fun collect(
        deadline:Long = DEADLINE_MS, grace:Long = GRACE_MS,
        work:suspend ((String,Int)->Unit)->Unit
    ):Map<String,Int> = coroutineScope {
        val results=ConcurrentHashMap<String,Int>()
        val signal=CompletableDeferred<Unit>()
        val filter=launch {
            try {
                work { id,ms ->
                    results[id]=ms
                    if(ms>0) signal.complete(Unit)
                }
            } finally { signal.complete(Unit) }
        }
        try {
            withTimeoutOrNull(deadline) {
                signal.await()
                withTimeoutOrNull(grace) { filter.join() }
            }
        } finally { filter.cancelAndJoin() }
        results.toMap()
    }

    /** Prefer routes with a valid recent proof or an open socket. Missing hints
     * are eligible. A refused endpoint is deferred, never permanently excluded. */
    fun <T> prioritize(candidates:List<T>, known:Set<String>, hints:Map<String,Int>,
                       keepFailures:Boolean, id:(T)->String):List<T> =
        candidates.filter { keepFailures || id(it) in known || hints[id(it)]!=0 }
            .sortedBy { if(id(it) in known || (hints[id(it)]?:-1)>0) 0 else 1 }

    /** A configuration rejected by Xray is isolated by subdivision. Keep the
     * good siblings in batches so they can still finish in parallel. */
    fun split(rejected:List<Int>):List<List<Int>> {
        require(rejected.size>1)
        val middle=rejected.size/2
        return listOf(rejected.take(middle),rejected.drop(middle))
    }
}
