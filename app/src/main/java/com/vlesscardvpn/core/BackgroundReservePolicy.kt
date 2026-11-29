package com.vlesscardvpn.core

/** Light Auto reserve work is distinct from optional throughput downloads. */
object BackgroundReservePolicy {
    const val RETRY_MS = 5000L
    const val AUTO_PASS_MS = 30000L
    fun mayProbe(auto: Boolean, plan: PowerPolicy.Plan) = plan.allowLight || auto && plan.allowReserve
    fun candidates(plan: PowerPolicy.Plan) = if(plan.allowed && plan.allowLight) ConnectPolicy.BACKGROUND else 2
    fun mayApply(protectTraffic: Boolean, busy: Boolean, voiceCall: Boolean) = !voiceCall && (!protectTraffic || !busy)
    // 1.2.213: auto mode's idle re-probe cadence climbs a calm ladder instead of a fixed 30 s pass:
    // every quiet pass (nothing switched) stretches the pause, a switched pass resets it. Reaction time is
    // unchanged: a network change or an explicit kick wakes the loop at once and resets the ladder.
    // 1.2.215: a sleeping screen stretches the ladder further — while the phone is asleep and the
    // screen is quiet the pass is pure overhead, and a network change or an explicit kick still wakes
    // the loop at once and resets the ladder. Awake rungs are unchanged.
    fun next(auto: Boolean, calm: Int, quiet: Boolean = false) = (if (auto)
        (if (quiet) longArrayOf(90_000L,180_000L,300_000L,600_000L)
            else longArrayOf(AUTO_PASS_MS,45_000L,60_000L,90_000L))
        else longArrayOf(60000L,120000L,180000L,300000L))[calm.coerceIn(0,3)]
}
