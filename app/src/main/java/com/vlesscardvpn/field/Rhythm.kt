package com.vlesscardvpn.field

import com.vlesscardvpn.xray.Mask
import kotlin.math.abs

/**
 * A local feedback controller for the existing Xray TLS writer. Fit an envelope to two
 * real replies on this path. With a noisy or slow link, spend less time on extra writes.
 * Neither endpoint identity, TLS parameters nor application bytes are rewritten here.
 * Persist only a bounded tuning index, never untrusted mask JSON.
 */
internal object Rhythm {
    const val BASE = 0
    const val MAX = 32
    fun fit(samples: List<Reading>): Int? {
        val pair = samples.takeLast(2)
        if (pair.size!=2 || pair.any { !it.ok }) return null
        val a = pair[0].ms.coerceAtMost(5000)
        val b = pair[1].ms.coerceAtMost(5000)
        val cost = (a+b)/2 + 2*abs(a-b)
        return (1 + cost/40).coerceIn(1, MAX)
    }

    fun mask(index: Int, fp: String): Mask {
        require(index in 1..MAX)
        val centre = 88 + 7*index
        val radius = 12 + index
        return Mask("field.rhythm.$index","Ритм",fp,packets="tlshello",
            length="${centre-radius}-${centre+radius}",
            delay=if (index<12) "0-1" else "0-0",maxSplit=(9-index/6).toString())
    }

    // Only defer the other workers for a previously validated route.
    fun headStart(known: Boolean) = if (known) 450L else 0L
}
