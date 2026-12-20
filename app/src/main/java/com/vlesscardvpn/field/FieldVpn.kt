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
        startForeground(507,n.setSmallIcon(android.R.drawable.ic_lock_lock).setContentTitle("VLESS Card · RU")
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
        val tg=intent?.getBooleanExtra("telegram",true) ?: true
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

    private suspend fun race(routes: List<FieldRoute>,tg: Boolean,net: NetworkHandoff.Snapshot,
                             warm: Boolean=false, rejected: (Reading?) -> Unit = {}) =
        FieldRace.first(routes,slots,Rhythm.headStart(warm),{ Net.matches(this,net) },::FieldSession,{ session ->
            session.open()
            val p=session.measure(tg)
            trace("candidate https=${p.ms>0} dns=${p.dns} ok=${p.ok}")
            if (session.alive) p else Reading(0,false,if (tg) false else null)
        },rejected)

    private suspend fun loop(catalog: FieldCatalog, fd: ParcelFileDescriptor, tg:Boolean) {
        var path: NetworkHandoff.Snapshot?=null
        var switches=0
        var start=now()
        var wave=0
        var plan: FieldPlan?=null
        val hints=FieldHints.read(runCatching { LocalSecrets.readFieldHints(this) }.getOrNull(),System.currentTimeMillis())
        val saved=mutableListOf<Reserve>()
        var previous:FieldRoute?=null
        while(currentCoroutineContext().isActive) {
            val current=Net.observation(this)
            if(!NetworkObservation.accepts(current,current)) {
                state.update { it.interrupt().copy(line="Нет сети · жду подключения",attempt=0) }
                path=null
                delay(800)
                continue
            }
            val net=checkNotNull(current)
            val link=Link.from(net.profile)
            if(net!=path) {
                if(path!=null || wave>0) start=now()
                path=net
                saved.clear()
                wave=0
                plan=FieldPlan(catalog,link)
                previous=null
                runCatching { setUnderlyingNetworks(Net.underlying(this)?.let { arrayOf(it) }) }
            }
            val queue=checkNotNull(plan)
            saved.removeAll { now()-it.at !in 0..90000 }
            val warm=if (wave>0) emptyList() else (saved.sortedBy { it.route.entry==previous?.entry }.map { it.route } +
                hints.routes(link,catalog,System.currentTimeMillis()).filter { it.entry!=previous?.entry })
            saved.clear()
            val choices=queue.take(warm,12)
            val fromMemory=warm.isNotEmpty()
            if (wave==0) trace("search remembered=$fromMemory")
            val title=if (fromMemory) "Проверяю сохранённый путь" else "Ищу маршрут через RU"
            state.update { it.interrupt().copy(line=title,attempt=wave+1,
                search=if (wave==0) SearchStats(link,warm=fromMemory) else it.search) }
            val chosen=race(choices,tg,net,fromMemory) { failure ->
                state.update { it.copy(search=it.search?.reject(failure)?.copy(seconds=(now()-start)/1000)) }
            }
            wave++
            if(chosen==null) {
                if (!Net.matches(this,net)) continue
                state.update { it.copy(line="Проверяю другие пары") }
                var wait=FieldPlan.pause(wave,choices.size<=slots)
                while(wait>0 && Net.matches(this,net)) {
                    delay(minOf(400L,wait))
                    wait-=400
                    state.update { it.copy(search=it.search?.copy(seconds=(now()-start)/1000)) }
                }
                continue
            }
            chosen.session.use { session ->
                if(!Net.matches(this,net)) return@use
                val route=session.route
                if(previous!=null) switches++
                previous=route
                val a=session.auth
                val live=AtomicBoolean(true)
                try {
                    TProxyService.start(filesDir,fd,a.port,1350,"10.10.14.1",null,a.user,a.pass,true)
                    val elapsed=now()-start
                    var trial=Trial(link,route.label,route.exit.country,elapsed,listOf(chosen.reading),switches,
                        search=state.value.search?.copy(seconds=elapsed/1000))
                    fun learn(option: FieldRoute,primary: Boolean) {
                        if (!Net.matches(this@FieldVpn,net)) return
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
                            val options=queue.spares(route)
                            fun publish() {
                                saved.removeAll { now()-it.at !in 0..90000 }
                                state.update { it.copy(backups=saved.count { r -> r.route.entry!=route.entry },
                                    alternate=saved.any { r -> r.route.entry==route.entry }) }
                            }
                            var tuned=false
                            while(isActive && live.get() && Net.matches(this@FieldVpn,net)) {
                                for(option in options) {
                                    if(!Net.matches(this@FieldVpn,net) || !live.get()) break
                                    val result=race(listOf(option),tg,net) ?: continue
                                    val valid=result.session.use {
                                        delay(400)
                                        it.alive && it.measure(tg).ok
                                    }
                                    if(valid && Net.matches(this@FieldVpn,net) && live.get()) {
                                        saved.removeAll { it.route.entry==option.entry }
                                        saved.add(Reserve(option,now()))
                                        publish()
                                        if (option.entry!=route.entry) learn(option,false)
                                        trace("standby=${saved.size}")
                                    }
                                }
                                if (!tuned) {
                                    val control=baseline.await()
                                    val index=Rhythm.fit(control)
                                    val score=ProfileChoice.score(control)
                                    if (index!=null && score!=null && route.tuning!=index &&
                                        live.get() && Net.matches(this@FieldVpn,net)) {
                                        val candidate=FieldRoute(route.entry,route.exit,route.profile,index)
                                        state.update { it.copy(rhythm="Ритм · сравниваю два профиля") }
                                        val test=race(listOf(candidate),tg,net)
                                        val value=test?.session?.use { trialSession ->
                                            delay(400)
                                            if (!trialSession.alive) null else
                                                ProfileChoice.score(listOf(test.reading,trialSession.measure(tg)))
                                        }
                                        if (live.get() && Net.matches(this@FieldVpn,net)) {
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
                                repeat(12) {
                                    delay(6000)
                                    publish()
                                }
                            }
                        }
                        try {
                            var failures=0
                            var due=now()+2000
                            while(isActive && session.alive && TProxyService.TProxyIsRunning() &&
                                Net.matches(this@FieldVpn,net)) {
                                delay(1000)
                                if(now()<due) continue
                                val p=session.measure(tg)
                                if(!Net.matches(this@FieldVpn,net)) break
                                if(!trial.complete) {
                                    trial=trial.copy(readings=trial.readings+p)
                                    report()
                                    if (Rhythm.fit(trial.readings)!=null) baseline.complete(trial.readings.takeLast(2))
                                    else if (trial.complete) baseline.complete(emptyList())
                                }
                                failures=if(p.ok) 0 else failures+1
                                if(failures>=2) break
                                state.update { it.copy(line=if(p.ok) "RU → ${route.exit.country} · ${route.label}" else "Нет ответа · перепроверяю") }
                                due=now()+when { failures>0 -> 1000; trial.complete -> 25000; else -> 7000 }
                            }
                        } finally {
                            live.set(false)
                            spare.cancelAndJoin()
                        }
                    }
                } finally {
                    TProxyService.stop()
                    filesDir.resolve("hev-socks5-tunnel.yaml").delete()
                    state.update { it.interrupt().copy(line="Проверяю резерв") }
                    if(currentCoroutineContext().isActive) {
                        trace("recovering with TUN retained")
                        foreground("Проверяю резерв")
                    }
                    wave=0
                    start=now()
                }
            }
        }
    }
}
