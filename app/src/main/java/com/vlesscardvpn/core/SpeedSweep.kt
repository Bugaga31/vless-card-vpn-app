package com.vlesscardvpn.core

import com.vlesscardvpn.model.Server
import com.vlesscardvpn.model.Settings
import com.vlesscardvpn.xray.Masks
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One idle comparison after a successful Auto connection. No settings mutation until all proofs and the session match. */
object SpeedSweep {
    data class Active(val serverId: String, val mask: String, val mux: Boolean, val network: String)
    data class Variant(val server: Server, val mask: String)
    data class Result(val baseline: Probe, val route: Variant, val proof: Probe, val change: Boolean)

    fun alternatives(server: Server, current: String, settings: Settings,
                     stats: Map<String, MaskStat>): List<String> {
        val native = AutoRoutePolicy.maskTrials(server,current,settings)
        val fp = server.fp.ifEmpty { "chrome" }
        val simple = MaskWarmStart.trials(server,current,settings,8).filter {
            it.id != "$fp.n" && it.fingerprint == fp && it.packets == "tlshello" &&
                it.alpn.isEmpty() && !it.tfo && !it.ipv6 && Masks.compatible(it,server)
        }.map { it.id }
        return (native + simple).distinct().sortedByDescending { stats[it]?.score ?: 0.5 }.take(2)
    }

    fun sample(p: Probe?, profile: AutoCheckProfile, limit: Int): Boolean =
        p != null && p.bodySource >= 0 && p.bigOk == true && p.kbps > 0 && p.bodyBytes >= TransferProof.REQUIRED_BYTES &&
            profile.accepts(p,limit) && p.autoChecksKey == AutoChecks.key(profile,limit)

    fun quiet(before: LongArray?, after: LongArray?): Boolean =
        before != null && after != null && before.size >= 4 && after.size >= 4 &&
            MaintenanceReconnectPolicy.idle(before[3],before[1],after[3],after[1])

    fun due(now: Long, connectedAt: Long, last: Long?, enabled: Boolean, busy: Boolean, quiet: Boolean): Boolean =
        enabled && !busy && quiet && MaintenanceReconnectPolicy.remaining(now,connectedAt)==0L &&
            (last == null || now < last || now - last >= 600_000L)

    fun gain(old: Int, speed: Int): Boolean = old > 0 && speed.toLong() - old >= 500 &&
        speed.toLong() * 100 >= old.toLong() * 120

    suspend fun compare(active: Variant, candidates: List<Variant>, profile: AutoCheckProfile, limit: Int,
                        valid: () -> Boolean, measure: suspend (Variant) -> Probe?): Result? {
        suspend fun read(route: Variant): Probe? {
            currentCoroutineContext().ensureActive()
            if (!valid()) return null
            val result = measure(route)
            currentCoroutineContext().ensureActive()
            return result?.takeIf { valid() && sample(it,profile,limit) }
        }
        val base = read(active) ?: return null
        val stay = Result(base,active,base,false)
        var leader = stay
        for (route in candidates.distinct().filter { it != active }.take(3)) {
            if (!valid()) return null
            val p = read(route) ?: continue
            if (p.bodySource != base.bodySource) continue
            if (gain(base.kbps,p.kbps) && p.kbps > leader.proof.kbps)
                leader = Result(base,route,p,true)
        }
        if (!valid()) return null
        if (!leader.change) return stay
        // Reverse the order on pass two. A one-off burst or a slow first baseline cannot win.
        val next = read(leader.route) ?: return null
        val repeat = read(active) ?: return null
        if (next.bodySource != base.bodySource || repeat.bodySource != base.bodySource) return null
        val proof = MaskSamplePolicy.confirmed(leader.proof,next,profile,limit) ?: return null
        val baseline = repeat.copy(kbps=maxOf(base.kbps,repeat.kbps))
        return if (gain(baseline.kbps,proof.kbps)) Result(baseline,leader.route,proof,true)
            else Result(baseline,active,baseline,false)
    }
}
