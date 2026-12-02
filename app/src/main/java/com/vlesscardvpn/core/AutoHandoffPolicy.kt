package com.vlesscardvpn.core

import com.vlesscardvpn.model.Server
import com.vlesscardvpn.model.ServerState

/** Prior endpoints and per-network history are hints. Handoff requires new body probes. */
object AutoHandoffPolicy {
    /** 1.2.135: a 4.5 s window with four probes at a time often expired on a fresh cellular link
     * (Telegram series + Discord + UDP gates), and every miss restarted the whole discovery. */
    const val TOTAL_MS = 9000L
    const val PROBE_WINDOW_MS = 7000L
    /** One isolated attempt must fit inside the window, leaving the rest of [TOTAL_MS] for selection. */
    const val PROBE_BUDGET_MS = 6500L
    // 1.2.308: the handoff candidate pool widens 8 -> 10: when the current server dies,
    // two more distinct endpoints are tried in the same parallel pass, so reconnect
    // finds a working server sooner.
    const val MAX_CANDIDATES = 10
    /** The whole bounded wave at once: a slow head of the queue can no longer hide a working route behind it. */
    const val PARALLEL = MAX_CANDIDATES
    /** Exact-network remembered routes get first probe slots, never automatic success. */
    fun prioritize(candidates:List<Server>,remembered:Set<String>):List<Server> =
        candidates.distinctBy {it.id}.sortedBy {if(it.id in remembered) 0 else 1}.take(MAX_CANDIDATES)
    fun resetRuntime(state: ServerState, network: String): ServerState = state.forAutomaticNetwork(network).copy(
        tcpMs = -1, realMs = -1, checkedAt = 0, bigOk = null, ytOk = null, tgOk = null, tgMs = 0, kbps = 0,
        serviceNetwork = "", serviceMask = "", serviceCheckedAt = 0, speedCheckedAt = 0)
    fun candidates(previous: List<Server>, catalog: List<Server>, others: List<Server>): List<Server> {
        val current = catalog.associateBy { it.id }
        val hints = previous.take(MAX_CANDIDATES).mapNotNull { old ->
            current[old.id]?.takeIf { it.toJson().toString() == old.toJson().toString() }
        }
        val priorIds=previous.take(MAX_CANDIDATES).mapTo(HashSet()) { it.id }
        // A large old pool must not consume the whole wave before new-network challengers.
        val challengers=others.filter { it.id !in priorIds }
        return ServerChoice.diverse((hints.take(2) + challengers + others).filter(AutoEligibility::vlessServer).distinctBy { it.id }, MAX_CANDIDATES)
    }
}
