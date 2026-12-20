package com.vlesscardvpn.field

import com.vlesscardvpn.core.NetworkHandoff
import com.vlesscardvpn.core.NetworkObservation
import com.vlesscardvpn.core.NetworkPath
import java.io.Closeable

/** Only a failed transport can start a repair. An optional application check
 * must never interrupt other working applications on the device. */
internal object Continuity {
    enum class Action { KEEP, SERVICE_ONLY, VERIFY, REPAIR }
    fun decide(p: Reading, bad: Int): Action = when {
        p.ok -> Action.KEEP
        p.ms>0 && p.dns -> Action.SERVICE_ONLY
        bad==0 -> Action.VERIFY
        else -> Action.REPAIR
    }

    /** Android often reports a second address a moment after the first one.
     * Loss or replacement of an existing address, or a different handle, is not an addition. */
    fun same(start: NetworkHandoff.Snapshot, current: NetworkHandoff.Snapshot?): Boolean =
        NetworkObservation.accepts(start,current) ||
            (current!=null && start.handle.isNotEmpty() && start.handle==current.handle &&
                start.profile==current.profile && NetworkPath.extends(start.path,current.path))

    fun delayMs(action: Action, complete: Boolean, misses: Int): Long = when(action) {
        Action.VERIFY -> 600L
        Action.REPAIR -> if (misses<5) 900L else 3500L
        Action.SERVICE_ONLY -> if (complete) 18000L else 7000L
        Action.KEEP -> if (complete) 18000L else 7000L
    }

    // One lane always keeps the normal budget. Cached, manual and short lists
    // are not subject to the quick pass. Later waves use the original deadline.
    fun budget(quickMs: Long, index: Int, lanes: Int, size: Int): Long =
        if (quickMs<=0 || size<=lanes || index%lanes==0) 4800L else quickMs.coerceIn(1500L,4800L)
}

/** The handoff slot owns at most one already authenticated core. consume() moves
 * ownership to the bridge. A cancellation or a path change closes everything else. */
internal class HandoffSlot<T: Closeable> : Closeable {
    private var ready: FieldRace.Result<T>? = null
    fun offer(value: FieldRace.Result<T>) {
        check(ready==null)
        ready=value
    }
    fun consume(): FieldRace.Result<T>? = ready.also { ready=null }
    val occupied get() = ready!=null
    override fun close() { consume()?.session?.close() }
}

/** Don't remember a flapping route as the fastest way back. Demote only the pair,
 * not the entry alone: a bad exit says nothing about another exit on that ingress. */
internal class RecentDrops {
    private val until=linkedMapOf<Pair<FieldNode,FieldNode>,Long>()
    fun mark(route: FieldRoute, now: Long) {
        until[route.entry to route.exit]=now+90000
        while (until.size>16) until.remove(until.keys.first())
    }
    fun rank(routes: List<FieldRoute>, now: Long): List<FieldRoute> {
        until.entries.removeAll { it.value<=now }
        return routes.sortedBy { (it.entry to it.exit) in until }
    }
}
