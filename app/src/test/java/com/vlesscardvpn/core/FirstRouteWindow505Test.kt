package com.vlesscardvpn.core

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class FirstRouteWindow505Test {
    @Test fun noMinuteBarrierAfterAllRoutesFail()=runBlocking<Unit> {
        var clock=0L
        val passes=mutableListOf<Long>()
        AutoSearchCampaign.runPersistent<String>({"n"},{true},{clock},{_,_->},
            exhausted={it.contains("a")},pause={clock+=it}) { _,ids ->
            assertTrue(ids.isEmpty())
            passes+=clock
            ids+="a"
            if(passes.size==6) "ok" else null
        }
        assertEquals(listOf(0L,4000L,12000L,28000L,58000L,88000L),passes)
    }
    @Test fun noRetryLoopOnAnEmptyNetwork()=runBlocking<Unit> {
        var clock=0L
        var probes=0
        AutoSearchCampaign.runPersistent<String>({"n"},{clock>=8000},{clock},{_,_->},pause={clock+=it}) { _,_ ->
            probes++
            "ok"
        }
        assertEquals(1,probes)
        assertEquals(8000L,clock)
    }
    @Test fun otherSourcesCanResumeImmediately()=runBlocking<Unit> {
        var clock=0L
        AutoSearchCampaign.runPersistent<String>({"n"},{true},{clock},{_,_->},
            exhausted={clock<2000 && "a" in it},pause={clock+=it}) { _,ids ->
            if(ids.add("a")) null else "b"
        }
        assertEquals(2000L,clock)
    }
    @Test fun partialResultsSurviveCancellationOfSlowPeers()=runBlocking<Unit> {
        var stopped=false
        val got=withTimeout(2000L) {
            FirstRouteWindow.collect(1000L,30L) { hint ->
                try {
                    hint("slow", -1)
                    hint("dead", 0)
                    hint("ok", 82)
                    awaitCancellation()
                } finally {stopped=true}
            }
        }
        assertTrue(stopped)
        assertEquals(mapOf("slow" to -1,"dead" to 0,"ok" to 82),got)
    }
    @Test fun hardTimeoutKeepsDefinitiveResultsOnly()=runBlocking<Unit> {
        val got=FirstRouteWindow.collect(150L,100L) { hint ->
            hint("a",0)
            awaitCancellation()
        }
        assertEquals(mapOf("a" to 0),got)
    }
    @Test fun noMinimumSleepForCompleteResults()=runBlocking<Unit> {
        val got=withTimeout(1500L) {
            FirstRouteWindow.collect(5000L,5000L) { hint -> hint("ok",10) }
        }
        assertEquals(10,got["ok"])
    }
    @Test fun parentCancelStopsHintWorker()=runBlocking<Unit> {
        val entered=CompletableDeferred<Unit>()
        var resumed=false
        var stopped=false
        val job=launch {
            FirstRouteWindow.collect { _ ->
                try {entered.complete(Unit); awaitCancellation()} finally {stopped=true}
            }
            resumed=true
        }
        entered.await()
        job.cancelAndJoin()
        assertTrue(stopped)
        assertFalse(resumed)
    }
    @Test fun noTimeoutIsReclassifiedAsRefusal() {
        val all=listOf("refused","unknown","untested","good","recent")
        val got=FirstRouteWindow.prioritize(all,setOf("recent"),mapOf("refused" to 0,"unknown" to -1,"good" to 5),false) {it}
        assertEquals(listOf("good","recent","unknown","untested"),got)
    }
    @Test fun largeListsLookBeyondFirstTwentyWithAStrictBound() {
        val list=(1..100).toList().take(FirstRouteWindow.size(80))
        assertEquals(64,list.size)
        assertEquals(3,FirstRouteWindow.size(3))
        val hints=list.associate {it.toString() to if(it==48) 17 else 0}
        assertEquals(listOf(48),FirstRouteWindow.prioritize(list,emptySet(),hints,false) {it.toString()})
        assertEquals(64,FirstRouteWindow.prioritize(list,emptySet(),hints,true) {it.toString()}.size)
    }
    @Test fun badEntryKeepsOtherRoutesGroupedAndDoesNotLoseAny() {
        for(n in 2..80) {
            val ids=(0 until n).toList()
            val parts=FirstRouteWindow.split(ids)
            assertEquals(ids,parts.flatten())
            assertTrue(parts.all { it.size in 1 until n })
            assertTrue(kotlin.math.abs(parts.first().size-parts.last().size)<=1)
        }
    }
}
