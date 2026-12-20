package com.vlesscardvpn.field

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.vlesscardvpn.BuildConfig
import com.vlesscardvpn.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

class FieldVpn : VpnService() {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var service: Job? = null
    private val state get() = FieldState.flow
    private fun now() = SystemClock.elapsedRealtime()
    private fun trace(message: String) { if (BuildConfig.DEBUG) Log.i("FieldTest",message) }
    private fun foreground(line: String) {
        val id="field"
        if(Build.VERSION.SDK_INT>=26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(id,"VPN",NotificationManager.IMPORTANCE_LOW))
        @Suppress("DEPRECATION")
        val n=if(Build.VERSION.SDK_INT>=26) Notification.Builder(this,id) else Notification.Builder(this)
        val open=PendingIntent.getActivity(this,0,Intent(this,FieldActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        startForeground(508,n.setSmallIcon(android.R.drawable.ic_lock_lock).setContentTitle("VLESS Card · RU")
            .setContentText(line).setContentIntent(open).setOngoing(true).build())
    }
    override fun onStartCommand(intent: Intent?,flags:Int,startId:Int):Int {
        if (intent?.action=="stop") {
            if(service==null) stopSelf() else service?.cancel()
            return START_NOT_STICKY
        }
        if(service!=null) return START_NOT_STICKY
        foreground("Подготовка VPN")
        state.update { it.interrupt().copy(running=true,search=null,line="Подготовка VPN",attempt=0) }
        val tg=intent?.getBooleanExtra("telegram",false) ?: false
        trace("service start telegram=$tg")
        service=scope.launch {
            var fd: ParcelFileDescriptor?=null
            var end="VPN выключен"
            try {
                val catalog=checkNotNull(FieldStore.load(this@FieldVpn))
                require(catalog.ready)
                FieldSession.init()
                XrayCore.init(this@FieldVpn)
                val tun=Builder().setSession("VLESS Card · RU").setMtu(1350)
                    .addAddress("10.10.14.1",30).addRoute("0.0.0.0",0).addDnsServer("10.10.14.2")
                    .addDisallowedApplication(packageName).establish() ?: error("VPN")
                fd=tun
                foreground("Поиск пути через RU")
                loop(catalog,tun,tg)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                trace("error="+e.javaClass.simpleName)
                if (fd!=null) {
                    state.update { it.interrupt().copy(line="Ошибка маршрута · трафик удерживается до отключения") }
                    foreground("Ошибка маршрута · откройте приложение")
                    awaitCancellation()
                } else end="Не удалось создать VPN. Проверьте разрешение и список."
            } finally {
                runCatching { fd?.close() }
                state.update { it.interrupt().copy(running=false,line=end,attempt=0) }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }
    override fun onRevoke() { service?.cancel(); super.onRevoke() }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private data class Reserve(val route: FieldRoute,val at:Long)
    private val slots by lazy {
        if (getSystemService(android.app.ActivityManager::class.java).isLowRamDevice) 3 else 4
    }

    private fun matches(net: NetworkHandoff.Snapshot) = Continuity.same(net,Net.observation(this))

    private suspend fun stillHere(net: NetworkHandoff.Snapshot): Boolean {
        if (matches(net)) return true
        // Android can report no underlying link momentarily during a capability change.
        delay(700)
        return matches(net)
    }

    private suspend fun race(routes: List<FieldRoute>,tg: Boolean,net: NetworkHandoff.Snapshot,
                             warm: Boolean=false, quickMs: Long=0L,
                             retrySlow: (FieldRoute) -> Unit = {}, rejected: (Reading?) -> Unit = {}) =
        FieldRace.first(routes,slots,Rhythm.headStart(warm),{ matches(net) },::FieldSession,{ session ->
            session.open()
            val p=session.measure(tg)
            trace("candidate https=${p.ms>0} dns=${p.dns} ok=${p.ok}")
            if (session.alive) p else Reading(0,false,if (tg) false else null)
        },rejected,quickMs,retrySlow)

    /** Hold the candidate open across both checks. A failed test or cancelled search
     * must never replace a usable bridge. Ownership moves only after confirmation. */
    private suspend fun prepare(routes: List<FieldRoute>, tg: Boolean, net: NetworkHandoff.Snapshot,
                                slot: HandoffSlot<FieldSession>) {
        if (routes.isEmpty()) return
        val candidate=race(routes,tg,net) ?: return
        var offered=false
        try {
            delay(350)
            val proof=candidate.session.measure(tg)
            if (proof.ok && candidate.session.alive && matches(net)) {
                slot.offer(FieldRace.Result(candidate.session,proof))
                offered=true
                trace("replacement verified twice")
            }
        } finally {
            if (!offered) candidate.session.close()
        }
    }

    private suspend fun loop(catalog: FieldCatalog, fd: ParcelFileDescriptor, tg:Boolean) {
        var path: NetworkHandoff.Snapshot?=null
        var switches=0
        var moved=0
        var restored=0
        var serviceMisses=0
        val deferred=ConcurrentLinkedQueue<FieldRoute>()
        var drops=RecentDrops()
        val handoff=HandoffSlot<FieldSession>()
        var start=now()
        var wave=0
        var plan: FieldPlan?=null
        val hints=FieldHints.read(runCatching { LocalSecrets.readFieldHints(this) }.getOrNull(),System.currentTimeMillis())
        val saved=CopyOnWriteArrayList<Reserve>()
        var previous:FieldRoute?=null
        try {
        while(currentCoroutineContext().isActive) {
            val current=Net.observation(this)
            if(!NetworkObservation.accepts(current,current)) {
                state.update { it.interrupt().copy(line="Нет сети · жду подключения",attempt=0) }
                handoff.close()
                path=null
                delay(800)
                continue
            }
            val net=checkNotNull(current)
            val link=Link.from(net.profile)
            if(path?.let { Continuity.same(it,net) }!=true) {
                if (previous!=null) moved++
                handoff.close()
                drops=RecentDrops()
                deferred.clear()
                if(path!=null || wave>0) start=now()
                saved.clear()
                wave=0
                plan=FieldPlan(catalog,link)
                previous=null
                runCatching { setUnderlyingNetworks(Net.underlying(this)?.let { arrayOf(it) }) }
            }
            path=net
            val queue=checkNotNull(plan)
            saved.removeIf { now()-it.at !in 0..90000 }
            val warm=if (wave>0) emptyList() else (saved.sortedBy { it.route.entry==previous?.entry }.map { it.route } +
                hints.routes(link,catalog,System.currentTimeMillis()).filter { it.entry!=previous?.entry })
            saved.clear()
            val fromMemory=warm.isNotEmpty()
            if (wave==0) trace("search remembered=$fromMemory")
            val ready=handoff.consume()
            val chosen=if (ready!=null && ready.session.alive) {
                trace("handoff using open session")
                ready
            } else {
                ready?.session?.close()
                val retry=if (fromMemory) emptyList() else listOfNotNull(deferred.poll())
                val choices=drops.rank(queue.take(warm+retry,12),now())
                val quick=when {
                    fromMemory || wave>1 || catalog.entries.size<4 || choices.size<8 -> 0L
                    link==Link.CELL -> 2400L
                    else -> 1900L
                }
                val title=if (fromMemory) "Проверяю сохранённый путь" else "Ищу маршрут через RU"
                state.update { it.interrupt().copy(line=title,attempt=wave+1,
                    search=if (wave==0) SearchStats(link,warm=fromMemory) else it.search) }
                val found=race(choices,tg,net,fromMemory,quick,{ if (deferred.size<12) deferred.add(it) }) { failure ->
                    state.update { it.copy(search=it.search?.reject(failure)?.copy(seconds=(now()-start)/1000)) }
                }
                if (found==null && matches(net)) {
                    var wait=FieldPlan.pause(wave+1,choices.size<=slots)
                    while(wait>0 && matches(net)) {
                        delay(minOf(400L,wait))
                        wait-=400
                        state.update { it.copy(search=it.search?.copy(seconds=(now()-start)/1000)) }
                    }
                }
                found
            }
            wave++
            if(chosen==null) continue
            deferred.clear()
            chosen.session.use { session ->
                if(!matches(net)) return@use
                val route=session.route
                if(previous!=null) switches++
                previous=route
                val a=session.auth
                val live=AtomicBoolean(true)
                val repairing=AtomicBoolean(false)
                try {
                    TProxyService.start(filesDir,fd,a.port,1350,"10.10.14.1",null,a.user,a.pass,true)
                    val elapsed=now()-start
                    var trial=Trial(link,route.label,route.exit.country,elapsed,listOf(chosen.reading),switches,
                        search=state.value.search?.copy(seconds=elapsed/1000),
                        moved=moved,serviceMisses=serviceMisses,restored=restored)
                    fun learn(option: FieldRoute,primary: Boolean) {
                        if (!matches(net)) return
                        hints.remember(link,option,System.currentTimeMillis(),primary)
                        runCatching { LocalSecrets.writeFieldHints(this@FieldVpn,hints.encode()) }
                    }
                    fun report() {
                        state.update { it.copy(active=link,live=true,line="RU → ${route.exit.country} · ${route.label}",
                            reports=it.reports+(link to trial),attempt=0,search=null) }
                        trace("live replies=${trial.readings.size} success=${trial.summary.answered} switches=$switches")
                    }
                    report()
                    foreground("Подключено через RU")
                    learn(route,true)
                    trace("connected ms=$elapsed cached=${warm.any { it===route }}")
                    coroutineScope {
                        val baseline=CompletableDeferred<List<Reading>>()
                        val spare=launch {
                            var round=0
                            fun publish() {
                                saved.removeIf { now()-it.at !in 0..90000 }
                                state.update { it.copy(backups=saved.count { r -> r.route.entry!=route.entry },
                                    alternate=saved.any { r -> r.route.entry==route.entry }) }
                            }
                            var tuned=false
                            while(isActive && live.get()) {
                                if (repairing.get() || !matches(net)) {
                                    delay(900)
                                    continue
                                }
                                val kept=saved.filter { it.route.entry!=route.entry && now()-it.at in 0..90000 }.map { it.route }
                                val options=(kept+queue.spares(route,round++)).filter { it.entry!=route.entry }
                                    .distinctBy { it.entry }.take(3)+route.alternate()
                                for(option in options) {
                                    if(!matches(net) || !live.get() || repairing.get()) break
                                    val result=race(listOf(option),tg,net) ?: continue
                                    val valid=result.session.use {
                                        delay(400)
                                        it.alive && it.measure(tg).ok
                                    }
                                    if(valid && matches(net) && live.get()) {
                                        saved.removeIf { it.route.entry==option.entry }
                                        saved.add(Reserve(option,now()))
                                        publish()
                                        if (option.entry!=route.entry) learn(option,false)
                                        trace("standby=${saved.size}")
                                    }
                                }
                                if (!tuned && !repairing.get()) {
                                    val control=baseline.await()
                                    val index=Rhythm.fit(control)
                                    val score=ProfileChoice.score(control)
                                    if (index!=null && score!=null && route.tuning!=index &&
                                        live.get() && !repairing.get() && matches(net)) {
                                        val candidate=FieldRoute(route.entry,route.exit,route.profile,index)
                                        state.update { it.copy(rhythm="Ритм · сравниваю два профиля") }
                                        val test=race(listOf(candidate),tg,net)
                                        val value=test?.session?.use { trialSession ->
                                            delay(400)
                                            if (!trialSession.alive) null else
                                                ProfileChoice.score(listOf(test.reading,trialSession.measure(tg)))
                                        }
                                        if (live.get() && matches(net)) {
                                            val better=value!=null && ProfileChoice.better(score,value)
                                            if (better) learn(candidate,true)
                                            val feedback=when {
                                                value==null -> "Ритм · проверка не пройдена"
                                                better -> "Ритм · $value мс вместо $score мс. Сохранён для следующего старта"
                                                else -> "Ритм · $value мс, текущий · $score мс. Оставил текущий профиль"
                                            }
                                            state.update { it.copy(rhythm=feedback) }
                                            trace("rhythm verified=${value!=null} promoted=$better")
                                        }
                                    } else if (index!=null && route.tuning==index) {
                                        state.update { it.copy(rhythm="Ритм · профиль подтверждён") }
                                    }
                                    tuned=true
                                }
                                // No indefinite standby claims, nor continuous polling of an idle phone.
                                // Refresh confirmed backups and rotate failed options, instead of
                                // repeatedly testing a single dead set for the whole session.
                                repeat(if(saved.none { it.route.entry!=route.entry } && catalog.entries.size>1 && round<4) 1 else 10) {
                                    delay(6000)
                                    publish()
                                }
                            }
                        }
                        try {
                            var failures=0
                            var due=now()+2000
                            var useAlternate=false
                            while(isActive && session.alive && TProxyService.TProxyIsRunning()) {
                                delay(400)
                                if (!stillHere(net)) break
                                if (now()<due) continue
                                // Check the original route concurrently with the replacement. Do not
                                // stop the working bridge while a server or a single service is slow.
                                val pending=HandoffSlot<FieldSession>()
                                val attempt=if (failures>0) {
                                    val reserves=if (failures==1) saved.filter { now()-it.at in 0..90000 }.map { it.route }
                                        else emptyList()
                                    val alternatives=drops.rank(queue.repair(route,reserves,failures-1,slots-1),now())
                                    launch { prepare(alternatives,tg,net,pending) }
                                } else null
                                try {
                                    val alt=if (failures>0) !useAlternate else useAlternate
                                    val p=session.measure(tg,alt)
                                    if (!stillHere(net)) break
                                    val action=Continuity.decide(p,failures)
                                    val wasDown=failures>0
                                    val working=action==Continuity.Action.KEEP || action==Continuity.Action.SERVICE_ONLY
                                    if (working) {
                                        useAlternate=alt
                                        failures=0
                                        if (wasDown) {
                                            restored++
                                            trace("original path restored without bridge restart")
                                            foreground("Подключено через RU")
                                        }
                                        if (action==Continuity.Action.SERVICE_ONLY) serviceMisses++
                                    } else {
                                        failures++
                                        if (failures==1) {
                                            trace("verifying with TUN retained")
                                            foreground("Проверяю связь через RU")
                                        }
                                    }
                                    repairing.set(!working)
                                    if (!trial.complete) {
                                        trial=trial.copy(readings=trial.readings+p)
                                        if (Rhythm.fit(trial.readings)!=null) baseline.complete(trial.readings.takeLast(2))
                                        else if (trial.complete) baseline.complete(emptyList())
                                    }
                                    trial=trial.copy(restored=restored,serviceMisses=serviceMisses)
                                    val note=when(action) {
                                        Continuity.Action.KEEP -> if(wasDown) "Связь восстановлена без переключения" else ""
                                        Continuity.Action.SERVICE_ONLY -> "Telegram не ответил. HTTPS и DNS работают"
                                        Continuity.Action.VERIFY -> "Перепроверяю связь по другому адресу"
                                        Continuity.Action.REPAIR -> "Нет ответа. Проверяю резерв, VPN остаётся включён"
                                    }
                                    state.update { it.copy(reports=it.reports+(link to trial),notice=note,degraded=!working,
                                        line=if (working) "RU → ${route.exit.country} · ${route.label}" else "Связь нестабильна") }
                                    trace("live replies=${trial.readings.size} success=${trial.summary.answered} switches=$switches health=$action")
                                    if (action==Continuity.Action.REPAIR && attempt!=null) {
                                        attempt.join()
                                        if (pending.occupied && matches(net)) {
                                            start=now()
                                            drops.mark(route,start)
                                            hints.discard(link,route)
                                            runCatching { LocalSecrets.writeFieldHints(this@FieldVpn,hints.encode()) }
                                            handoff.offer(checkNotNull(pending.consume()))
                                            break
                                        }
                                    }
                                    due=now()+Continuity.delayMs(action,trial.complete,failures)
                                } finally {
                                    withContext(NonCancellable) {
                                        attempt?.cancelAndJoin()
                                        pending.close()
                                    }
                                }
                            }
                        } finally {
                            live.set(false)
                            spare.cancelAndJoin()
                        }
                    }
                } finally {
                    TProxyService.stop()
                    filesDir.resolve("hev-socks5-tunnel.yaml").delete()
                    state.update { it.interrupt().copy(line=if(handoff.occupied) "Включаю проверенный резерв" else "Проверяю сеть") }
                    if(currentCoroutineContext().isActive) {
                        trace("recovering with TUN retained")
                        foreground("Проверяю резерв")
                    }
                    wave=0
                    if (!handoff.occupied) start=now()
                }
            }
        }
        } finally {
            handoff.close()
        }
    }
}
