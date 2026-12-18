package com.vlesscardvpn.core

/** Evidence for the actual VPN core, independent of optional service-specific profiles. */
class VpnSeries(val path: NetworkHandoff.Snapshot, val epoch: Long, val revision: Long, val limit: Int,
                private val url: String, val at: Long, private val samples: List<LinkStabilityPolicy.Sample>) {
    val result = LinkStabilityPolicy.summarize(samples,limit)
    fun current(net: NetworkHandoff.Snapshot?, runtime: MaskRuntimeEvidence.Snapshot, test: String,
                maximum: Int, now: Long) =
        NetworkObservation.accepts(path,net) && epoch==runtime.epoch && revision==runtime.revision &&
        runtime.tunActive && runtime.config==MaskRuntimeEvidence.Config.CORE_STARTED &&
        test==url && maximum==limit && now>=at && now-at <= 90_000L

    fun append(ok: Boolean, ms: Int, now: Long): VpnSeries {
        val history=if(now>=at && now-at<=90_000L) samples else emptyList()
        return VpnSeries(path,epoch,revision,limit,url,now,
            (history + LinkStabilityPolicy.Sample(ok && ms>0,ms)).takeLast(3))
    }
    companion object {
        val live = kotlinx.coroutines.flow.MutableStateFlow<VpnSeries?>(null)
        fun begin(path: NetworkHandoff.Snapshot, runtime: MaskRuntimeEvidence.Snapshot, limit: Int,
                  url: String, now: Long) = VpnSeries(path,runtime.epoch,runtime.revision,limit,url,now,emptyList())
    }
}
