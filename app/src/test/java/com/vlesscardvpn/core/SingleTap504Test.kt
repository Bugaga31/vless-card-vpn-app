package com.vlesscardvpn.core

import com.vlesscardvpn.model.Server
import com.vlesscardvpn.model.ServerState
import com.vlesscardvpn.model.Settings
import com.vlesscardvpn.xray.Masks
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SingleTap504Test {
    @Test fun hintsAreOptIn() = assertFalse(Report.DEFAULT_ENABLED)
    @Test fun newInstallHasNoDirectRuRoutes() = assertFalse(RoutePrivacy.from(Settings()).directRu)
    @Test fun missingFieldsDoNotEnableExceptions() {
        val saved = Settings.fromJson(org.json.JSONObject())
        assertFalse(RoutePrivacy.from(saved).directRu)
        assertFalse(saved.ruDns)
    }
    @Test fun explicitExemptionsRemainUnderUserControl() {
        val saved = Settings.fromJson(Settings(ruWhitelist=true).toJson())
        assertTrue(RoutePrivacy.from(saved).shortList)
        assertFalse(RoutePrivacy.from(saved.copy(tunnelOnly=true)).directRu)
    }

    private val a=Server("one","vless","one.test",443,"a",security="tls")
    private val b=a.copy(name="two",address="two.test")
    private val route=SpeedSweep.Variant(a,"")
    private val spare=SpeedSweep.Variant(b,"")
    private val basic=AutoCheckProfile.of(emptyList())
    private val full=AutoCheckProfile.of(listOf("telegram","youtube"))
    private fun proof(k:Int,profile:AutoCheckProfile=basic)=Probe(88,true,null,kbps=k,
        bodyBytes=TransferProof.REQUIRED_BYTES.toLong(),bodySource=0,autoChecksKey=AutoChecks.key(profile,3000))
    private fun paired(vararg rates:Int):SpeedSweep.Result? = runBlocking {
        var i=0
        SpeedSweep.compare(route,listOf(spare),basic,3000,{true}) {proof(rates[i++])}
    }
    @Test fun noGuessFromTruncatedOrFailedBody() {
        val p=proof(5000)
        assertFalse(SpeedSweep.sample(p.copy(bodyBytes=p.bodyBytes-1),basic,3000))
        assertFalse(SpeedSweep.sample(p.copy(bigOk=false),basic,3000))
        assertFalse(SpeedSweep.sample(p.copy(kbps=0),basic,3000))
        assertTrue(SpeedSweep.sample(p,basic,3000))
    }
    @Test fun checksAndLatencyBelongToExactProfile() {
        val p=proof(8000,full)
        assertFalse(SpeedSweep.sample(p,full,3000))
        val ok=p.copy(tgOk=true,tgMs=90,ytOk=true)
        assertTrue(SpeedSweep.sample(ok,full,3000))
        assertFalse(SpeedSweep.sample(ok,full,2999))
        assertFalse(SpeedSweep.sample(ok.copy(ytOk=false),full,3000))
        assertFalse(SpeedSweep.sample(ok,basic,3000))
        assertFalse(SpeedSweep.sample(ok.copy(tgMs=3001),full,3000))
    }
    @Test fun httpsOnlyCanConfirmWithoutTelegram() {
        val p=proof(7800)
        val result=MaskSamplePolicy.confirmed(p,p.copy(kbps=8100),basic,3000)!!
        val x=MaskSamplePolicy.adopt(ServerState(tgOk=true),"wifi","hello",51,result,false,false,true)
        assertNull(x.tgOk)
        assertEquals(7800,x.kbps)
        assertEquals(0,AutoChecks.rank(x,"wifi",52,basic,3000))
        assertEquals(1,AutoChecks.rank(x,"cell",52,basic,3000))
        assertNull(MaskSamplePolicy.confirmed(p,p.copy(autoChecksKey=""),basic,3000))
    }
    @Test fun doubleGateIsInclusiveAndOverflowSafe() {
        assertTrue(SpeedSweep.gain(2500,3000))
        assertFalse(SpeedSweep.gain(2500,2999))
        assertFalse(SpeedSweep.gain(1000,1300))
        assertFalse(SpeedSweep.gain(10000,11999))
        assertFalse(SpeedSweep.gain(Int.MAX_VALUE,Int.MAX_VALUE))
        assertFalse(SpeedSweep.gain(0,2000))
    }
    @Test fun slowFirstBaselineCannotForceASwitch() {
        assertFalse(paired(5000,8000,7900,7500)!!.change)
        assertFalse(paired(5000,8000,5555,5000)!!.change)
        assertNull(paired(5000,8000,0))
    }
    @Test fun selectFastestConfirmedRoute() {
        val r=paired(5000,8000,7800,5200)!!
        assertTrue(r.change)
        assertEquals(spare,r.route)
        assertEquals(7800,r.proof.kbps)
        assertEquals(5200,r.baseline.kbps)
    }
    @Test fun atMostSixSerialReadsNoDuplicatesAndReversedConfirmation() {
        val calls=mutableListOf<SpeedSweep.Variant>()
        val m=route.copy(mask="first")
        val n=route.copy(mask="second")
        runBlocking {
            SpeedSweep.compare(route,listOf(route,m,m,spare,n,route.copy(mask="fourth")),basic,3000,{true}) {
                calls.add(it)
                proof(if(it==spare) 8000 else 3000)
            }
        }
        assertEquals(listOf(route,m,spare,n,spare,route),calls)
    }
    @Test fun handoffDuringFinalReadRejectsWinner() {
        var count=0
        val r=runBlocking {SpeedSweep.compare(route,listOf(spare),basic,3000,{count<4}) {
            count++;proof(if(it==spare) 8000 else 3000)
        }}
        assertEquals(4,count)
        assertNull(r)
    }
    @Test fun realTunTrafficOrMissingCountersBlockMaintenance() {
        val s=longArrayOf(1,10,2,11)
        assertTrue(SpeedSweep.quiet(s,s.copyOf()))
        assertFalse(SpeedSweep.quiet(null,s))
        assertFalse(SpeedSweep.quiet(s,longArrayOf()))
        for (i in listOf(1,3)) assertFalse(SpeedSweep.quiet(s,s.copyOf().apply {this[i]++}))
    }
    @Test fun skipBusyAndStartupAndRespectOptOutAndCooldown() {
        assertTrue(SpeedSweep.due(30001,1,null,true,false,true))
        assertFalse(SpeedSweep.due(30000,1,null,true,false,true))
        assertFalse(SpeedSweep.due(31000,1,null,false,false,true))
        assertFalse(SpeedSweep.due(31000,1,null,true,true,true))
        assertFalse(SpeedSweep.due(31000,1,null,true,false,false))
        assertFalse(SpeedSweep.due(61000,1,31000,true,false,true))
    }
    @Test fun isolatedTestBytesDoNotStopAnOtherwisePermittedTest() {
        val input=PowerPolicy.Input(100,battery=85,activeTraffic=true)
        fun plan(i:PowerPolicy.Input)=PowerPolicy.evaluate(i,PowerPolicy.Options())
        assertFalse(plan(input).allowLight)
        assertTrue(plan(input).allowIsolatedContinuation)
        for (i in listOf(input.copy(voiceCall=true),input.copy(gaming=true),input.copy(saver=true),
            input.copy(metered=true),input.copy(lowMemory=true),input.copy(temp=47.0),input.copy(dataSaver=true)))
            assertFalse(plan(i).allowIsolatedContinuation)
    }
    @Test fun recentSpeedBeatsFasterTcpButNeverExplicitFailure() {
        val first=ServerState(realMs=55,kbps=8500,speedNetwork="n",speedCheckedAt=10)
        fun pick(now:Long,ms:Int)=AutoPrimaryPolicy.startWithSpeed(listOf(a,b),mapOf(a.id to ms,b.id to 5),
            {if(it==a) first else first.copy(kbps=2000)},"n",now,false).single()
        assertEquals(a,pick(111,77))
        assertEquals(b,pick(111,0))
        assertEquals(b,pick(300010,77))
    }
    @Test fun warmProofIsBoundToPhysicalPathMaskAndSettings() {
        val mem=WarmReserveMemory()
        val path=NetworkHandoff.Snapshot("11","mobile","path")
        val cfg=Settings()
        mem.record(path,b,"mask",MaskTrialFence.context(cfg),100)
        fun read(p:NetworkHandoff.Snapshot=path,s:Settings=cfg,mask:String="mask",time:Long=101L)=
            mem.candidates(p,listOf(a,b),{mask},MaskTrialFence.context(s),time)
        assertEquals(listOf(b),read())
        assertTrue(read(path.copy(handle="13")).isEmpty())
        assertTrue(read(path.copy(path="different")).isEmpty())
        assertTrue(read(mask="new").isEmpty())
        assertTrue(read(s=cfg.copy(mux=!cfg.mux)).isEmpty())
        assertTrue(read(s=cfg.copy(tunnelOnly=!cfg.tunnelOnly)).isEmpty())
        assertTrue(read(time=300101).isEmpty())
    }
    @Test fun automaticMaskKeepsLinkIdentity() {
        val server=a.copy(fp="firefox")
        val ids=SpeedSweep.alternatives(server,"",Settings(),emptyMap())
        assertTrue(ids.size in 1..2)
        for (id in ids) {
            val mask=Masks.byId(id)!!
            assertEquals("firefox",mask.fingerprint)
            assertFalse(mask.mux || mask.hasNoise || mask.viaByeDpi || mask.sni.isNotEmpty())
        }
    }
    @Test fun flyGraphFeaturesDifferAndRepeat() {
        val input=doubleArrayOf(1.0,0.3,0.4,1.0,0.9)
        val encoded=FlyReservoir.encodeRanking(input)
        assertArrayEquals(encoded,FlyReservoir.encodeRanking(input),0.0)
        assertEquals(16,encoded.drop(6).map {Math.round(it*1e8)}.distinct().size)
    }
    @Test fun rokiRejectsInconclusiveOrSingleClassTraining() {
        val r=RokiRanker()
        val x=ServerState(realMs=120)
        repeat(8) {r.observe("wifi",x,true)}
        r.observe("wifi",x,false,true)
        r.observe("wifi",x,null)
        assertEquals(8,r.samples("wifi"))
        assertFalse(r.stats("wifi").ready)
        repeat(2) {r.observe("wifi",x,false)}
        assertTrue(r.stats("wifi").ready)
        assertFalse(r.stats("mobile").ready)
        repeat(26){r.observe("other$it",x,true)}
        assertEquals(0,r.samples("wifi"))
    }
    @Test fun alternateMaskStaysOnTheExactServerAndExpires() {
        val cfg=Settings(autoChecks=emptySet(),autoHeal=true)
        val path=NetworkHandoff.Snapshot("1","wifi","same")
        val backup=WarmMask(a,"","chrome.hello.fast",proof(0).copy(bigOk=null),path,cfg,30,40)
        assertTrue(backup.valid(a,"",path,cfg,42,50))
        assertFalse(backup.valid(a.copy(secret="changed"),"",path,cfg,42,50))
        assertFalse(backup.valid(a,"other",path,cfg,42,50))
        assertFalse(backup.valid(a,"",path.copy(handle="2"),cfg,42,50))
        assertFalse(backup.valid(a,"",path,cfg,42,300041))
        assertFalse(backup.valid(a,"",path,cfg,300031,50))
        assertFalse(backup.valid(a,"",path,cfg.copy(autoHeal=false),42,50))
    }
    @Test fun alternateRequiresAllServicesAndTheExactLatencyStamp() {
        val cfg=Settings(autoChecks=full.selected,autoHeal=true)
        val path=NetworkHandoff.Snapshot("1","wifi","same")
        fun valid(p:Probe)=WarmMask(a,"","chrome.hello.fast",p,path,cfg,30,40).valid(a,"",path,cfg,31,42)
        val ok=proof(0,full).copy(bigOk=null,tgOk=true,tgMs=12,ytOk=true)
        assertTrue(valid(ok))
        assertFalse(valid(ok.copy(tgOk=null)))
        assertFalse(valid(ok.copy(ytOk=false)))
        assertFalse(valid(ok.copy(autoChecksKey=AutoChecks.key(full,1000))))
    }
    @Test fun changingDownloadOriginCannotWin() {
        var i=0
        val result=runBlocking {SpeedSweep.compare(route,listOf(spare),basic,3000,{true}) {
            if(it==route) proof(3000) else proof(9000).copy(bodySource=i++)
        }}
        assertNull(result)
        assertFalse(SpeedSweep.sample(proof(8000).copy(bodySource=-1),basic,3000))
    }
    @Test fun personalMeterPausesOptionalDownloadsOnly() {
        val s=Settings(monthLimitGb=10,traffic=mapOf("now" to (9L shl 30)))
        assertFalse(TrafficAccountingPolicy.allowSpeed(s,"now"))
        assertTrue(TrafficAccountingPolicy.allowSpeed(s,"next"))
        assertTrue(TrafficAccountingPolicy.allowSpeed(s.copy(monthLimitGb=0),"now"))
        assertTrue(TrafficAccountingPolicy.allowSpeed(s.copy(monthLimitGb=11),"now"))
    }
    private val net=NetworkHandoff.Snapshot("1","wifi","physical")
    private val actual=MaskRuntimeEvidence.Snapshot(3,MaskRuntimeEvidence.Config.CORE_STARTED,tunActive=true)
    private fun series()=VpnSeries.begin(net,actual,3000,"https",100)
    @Test fun threeConsecutivePairsNeededForStability() {
        val two=series().append(true,88,101).append(true,95,102)
        assertNull(two.result.stable)
        assertEquals(true,two.append(true,90,103).result.stable)
        assertEquals(false,two.append(false,90,103).result.stable)
        assertEquals(false,two.append(true,980,103).result.stable)
        assertEquals(false,two.append(true,0,103).result.stable)
    }
    @Test fun failureDropsOutOnlyAfterThreeGoodChecks() {
        val recovering=series().append(false,0,101).append(true,80,102).append(true,78,103)
        assertEquals(false,recovering.result.stable)
        val good=recovering.append(true,82,104)
        assertEquals(true,good.result.stable)
        assertEquals(4,good.result.spreadMs)
        assertNull(good.append(true,82,92000).result.stable)
    }
    @Test fun stabilityResetsOnNewCorePathProfileOrAge() {
        val proof=series()
        assertTrue(proof.current(net,actual,"https",3000,101))
        assertFalse(proof.current(net,actual.copy(tunActive=false),"https",3000,101))
        assertFalse(proof.current(net,actual.copy(epoch=4),"https",3000,101))
        assertFalse(proof.current(net,actual.copy(revision=1),"https",3000,101))
        assertFalse(proof.current(net,actual,"other",3000,101))
        assertFalse(proof.current(net,actual,"https",1000,101))
        assertFalse(proof.current(net.copy(path="other"),actual,"https",3000,101))
        assertFalse(proof.current(net,actual,"https",3000,90101))
    }
    @Test fun maskNeedsARepeatWithBoundedVariation() {
        val p=proof(0).copy(bigOk=null)
        assertTrue(WarmMask.confirm(p,p.copy(realMs=124),basic,3000))
        assertFalse(WarmMask.confirm(p,p.copy(realMs=1000),basic,3000))
        assertFalse(WarmMask.confirm(p,p.copy(realMs=0),basic,3000))
        assertFalse(WarmMask.confirm(p,p.copy(autoChecksKey=""),basic,3000))
    }
    @Test fun outlierTriggersConfirmationAndNeverLowersThreshold() {
        val rolling=WarmMask.Confirmation(basic,3000)
        fun check(ms:Int)=rolling.observe(proof(0).copy(realMs=ms,bigOk=null))
        assertFalse(check(89))
        assertFalse(check(296))
        assertFalse(check(93))
        assertTrue(check(103))
        assertFalse(rolling.observe(null))
        assertFalse(check(102))
        assertFalse(check(0))
        assertFalse(check(103))
        assertTrue(check(114))
    }

    @Test fun unstableFirstResponderDoesNotStarveOtherMask() {
        val race=WarmMask.Race(listOf("a","b"),basic,3000)
        fun p(ms:Int)=proof(0).copy(realMs=ms,bigOk=null)
        assertNull(race.observe(mapOf("a" to p(89),"b" to p(198))))
        assertEquals("b",race.observe(mapOf("a" to p(567),"b" to p(205)))?.first)
    }
    @Test fun noMixingDifferentIdsOrMissingRounds() {
        val race=WarmMask.Race(listOf("a","b"),basic,3000)
        val p=proof(0).copy(bigOk=null)
        assertNull(race.observe(mapOf("a" to p)))
        assertNull(race.observe(mapOf("b" to p)))
        assertNull(race.observe(mapOf("a" to p)))
        assertNull(race.observe(emptyMap()))
        assertNull(race.observe(mapOf("a" to p,"b" to p)))
        assertEquals("b",race.observe(mapOf("a" to p.copy(realMs=105),"b" to p))?.first)
    }
}
