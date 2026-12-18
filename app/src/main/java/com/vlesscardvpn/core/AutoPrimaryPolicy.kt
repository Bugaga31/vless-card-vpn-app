package com.vlesscardvpn.core

import com.vlesscardvpn.model.Server
import com.vlesscardvpn.model.ServerState

/** One stable primary; other measured routes stay as reserves, not random connection destinations. */
object AutoPrimaryPolicy {
    // A positive TCP hint breaks ties only within a pool that has passed the service checks.
    // Unknowns (including UDP-based transports) remain eligible if no TCP hint succeeded.
    fun startPool(verified: List<Server>, hints: Map<String, Int>): List<Server> {
        val alive = verified.filter { (hints[it.id] ?: -1) > 0 }
        return if (alive.isNotEmpty()) listOf(alive.minBy { hints.getValue(it.id) })
            else verified.filter { hints[it.id] != 0 }
    }

    /** Never let a TCP handshake alone displace a recent, verified faster download. */
    fun startWithSpeed(verified: List<Server>, hints: Map<String, Int>, state: (Server) -> ServerState,
                       net: String, now: Long, gaming: Boolean): List<Server> {
        val reachable = verified.filter { hints[it.id] != 0 }
        if (gaming) return reachable.sortedBy { ServerChoice.latencyScore(state(it).evidenceFor(net), state(it).realMs) }
        val measured = reachable.filter { state(it).works && !AutoSelection.needsSample(state(it),net,now) }
        if (measured.isEmpty()) return startPool(verified,hints)
        return listOf(measured.minWith(compareByDescending<Server> { ServerChoice.measuredSpeed(state(it),net,now) }
            .thenBy { hints[it.id]?.takeIf { ms -> ms > 0 } ?: Int.MAX_VALUE }.thenBy { state(it).realMs }))
    }

    fun choose(ranked: List<Server>, state: (Server) -> ServerState, net: String, now: Long, gaming: Boolean): List<Server> {
        val leader = ranked.firstOrNull() ?: return emptyList()
        val current = ranked.firstOrNull { state(it).selected } ?: return listOf(leader)
        if (current.id == leader.id) return listOf(current)
        if (gaming) {
            val old = state(current).realMs
            val next = state(leader).realMs
            return listOf(if (old > 0 && next > 0 && next <= old * 0.8 && old - next >= 15) leader else current)
        }
        // Match the background decision exactly: a 20–25% gain must not be
        // accepted there and silently rejected here during selectBest().
        // No proof of an improvement means no speed-only reconnect. Failed/expired service
        // routes are removed before this policy, so stability never preserves a known failure.
        val worthwhile = ServerChoice.downloadUpgrade(state(current),state(leader),net,now)
        return listOf(if (worthwhile) leader else current)
    }
}
