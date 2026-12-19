package com.vlesscardvpn.core

import com.vlesscardvpn.model.Server
import com.vlesscardvpn.model.Settings

/** One alternate for the live server. Never count it as a different standby server. */
class WarmMask(val server: Server, val original: String, val alternate: String, val sample: Probe,
               val path: NetworkHandoff.Snapshot, settings: Settings, val stamp: Long, val elapsed: Long) {
    private val context = MaskTrialFence.context(settings)
    fun valid(s: Server, current: String, net: NetworkHandoff.Snapshot?, cfg: Settings, now: Long, tick: Long): Boolean {
        val profile = AutoCheckProfile.of(cfg.autoChecks)
        val ms = AutoLatencyRange.safe(cfg.autoLatencyMinMs,cfg.autoLatencyMaxMs).max
        return s == server && current == original && alternate != current && alternate.isNotEmpty() &&
            cfg.mode == com.vlesscardvpn.model.Mode.AUTO && cfg.autoHeal &&
            context == MaskTrialFence.context(cfg) && NetworkObservation.accepts(path,net) &&
            tick >= elapsed && tick-elapsed <= WarmReserveMemory.TTL_MS &&
            profile.accepts(sample,ms) && AutoChecks.fresh(sample.autoChecksKey,profile,ms,stamp,now)
    }
    /** Rolling consecutive results for one exact variant. A miss clears the previous observation. */
    class Confirmation(private val profile:AutoCheckProfile,private val limit:Int) {
        private var previous:Probe?=null
        fun observe(p:Probe?):Boolean {
            val prior=previous
            previous=p?.takeIf { it.autoChecksKey==AutoChecks.key(profile,limit) && profile.accepts(it,limit) }
            return prior!=null && p!=null && confirm(prior,p,profile,limit)
        }
    }

    class Race(ids:List<String>,profile:AutoCheckProfile,limit:Int) {
        private val lanes=ids.distinct().associateWith { Confirmation(profile,limit) }
        fun observe(round:Map<String,Probe>):Pair<String,Probe>? =
            lanes.mapNotNull { (id,lane) ->
                val probe=round[id]
                if(lane.observe(probe) && probe!=null) id to probe else null
            }.minByOrNull { it.second.realMs }
    }

    companion object {
        fun confirm(a:Probe,b:Probe,profile:AutoCheckProfile,limit:Int):Boolean =
            listOf(a,b).all { it.autoChecksKey==AutoChecks.key(profile,limit) && profile.accepts(it,limit) } &&
                kotlin.math.abs(a.realMs-b.realMs)<=maxOf(150,maxOf(a.realMs,b.realMs)/2)
    }
}
