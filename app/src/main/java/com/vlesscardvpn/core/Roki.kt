package com.vlesscardvpn.core

import com.vlesscardvpn.model.Server
import com.vlesscardvpn.model.ServerState
import kotlin.math.exp

/** Session-local readout trained over a restricted real FlyWire-derived reservoir. No cloud, app inventory or
 * admission authority. No training on unknown/cancelled results. Cold start preserves order. */
class RokiRanker {
    private data class Model(val weights:DoubleArray=FlyReservoir.initialWeights.apply { fill(0.0, 6, size) },var samples:Int=0,var passed:Int=0,var failed:Int=0)
    private val models=java.util.LinkedHashMap<String,Model>(24, .75f, true)
    data class Stats(val samples: Int, val passes: Int, val misses: Int) {
        val ready get() = samples >= 8 && passes >= 2 && misses >= 2
    }
    @Synchronized fun stats(context: String): Stats {
        val m = models[context] ?: return Stats(0,0,0)
        return Stats(m.samples, m.passed, m.failed)
    }
    private val featureCache=java.util.LinkedHashMap<List<Double>,DoubleArray>(128, .75f, true)
    private fun features(s:ServerState):DoubleArray {
        val raw=doubleArrayOf(1.0,
        s.tcpMs.coerceIn(0,2000)/2000.0,s.realMs.coerceIn(0,2000)/2000.0,
        if(s.bigOk==true) 1.0 else 0.0,
        s.okCount.toDouble().coerceAtLeast(0.0)/(s.okCount.toDouble().coerceAtLeast(0.0)+s.failCount.toDouble().coerceAtLeast(0.0)+1.0))
        val key=raw.toList()
        return featureCache.getOrPut(key) {FlyReservoir.encodeRanking(raw)}.also {
            while(featureCache.size>128) featureCache.remove(featureCache.keys.first())
        }
    }
    private fun predict(m:Model,x:DoubleArray):Double {
        val z=m.weights.indices.sumOf {m.weights[it]*x[it]}.coerceIn(-20.0,20.0)
        return 1.0/(1.0+exp(-z))
    }
    @Synchronized fun observe(context:String,before:ServerState,verdict:Boolean?,cancelled:Boolean=false) {
        if(verdict==null || cancelled) return
        val m=models.getOrPut(context) {Model()}
        while(models.size>24) models.remove(models.keys.first())
        // Avoid one long streak making all future observations equally likely.
        val same = if (verdict) m.passed else m.failed
        val rate = 0.1 * ((m.samples + 2.0) / (2.0 * (same + 1.0))).coerceIn(0.5, 2.0)
        val x=features(before);val error=(if(verdict) 1.0 else 0.0)-predict(m,x)
        for(i in m.weights.indices) m.weights[i]=(m.weights[i]+rate*error*x[i]).coerceIn(-8.0,8.0)
        m.samples=(m.samples+1).coerceAtMost(1000000)
        if(verdict) m.passed=(m.passed+1).coerceAtMost(1000000) else m.failed=(m.failed+1).coerceAtMost(1000000)
    }
    @Synchronized fun samples(context:String)=models[context]?.samples ?: 0
    @Synchronized fun order(context:String,servers:List<Server>,state:(Server)->ServerState):List<Server> {
        val m=models[context] ?: return servers
        if(!stats(context).ready) return servers
        // Stable insertion, not a non-transitive epsilon comparator. Near ties retain baseline order.
        // Bound inference work and never discard candidates or override service admission.
        val ranked=mutableListOf<Pair<Server,Double>>()
        for(server in servers.take(64)) {
            val score=predict(m,features(state(server)))
            var at=ranked.size
            while(at>0 && score-ranked[at-1].second>0.08) at--
            ranked.add(at,server to score)
        }
        return ranked.map {it.first}+servers.drop(64)
    }
}
object Roki {
    val session=RokiRanker()
    fun liveContext(network: String, settings: com.vlesscardvpn.model.Settings) =
        context(network, AutoCheckProfile.of(settings.autoChecks),
            AutoLatencyRange.safe(settings.autoLatencyMinMs, settings.autoLatencyMaxMs).max, settings.testUrl) +
            "|mux=" + settings.mux + "|strict=" + settings.tunnelOnly + "|tor=" + settings.torAll
    fun context(network:String,profile:AutoCheckProfile,limit:Int,testUrl:String)=
        network+"|"+AutoChecks.key(profile,limit)+"|"+limit+"|"+testUrl
}
