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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentLinkedQueue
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
        startForeground(506,n.setSmallIcon(android.R.drawable.ic_lock_lock).setContentTitle("VLESS Card · RU")
            .setContentText(line).setContentIntent(open).setOngoing(true).build())
    }
    override fun onStartCommand(intent: Intent?,flags:Int,startId:Int):Int {
        if (intent?.action=="stop") {
            if(service==null) stopSelf() else service?.cancel()
            return START_NOT_STICKY
        }
        if(service!=null) return START_NOT_STICKY
        foreground("Подготовка VPN")
        state.update { it.interrupt().copy(running=true,line="Подготовка VPN",attempt=0) }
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

    private data class Winner(val session: FieldSession, val reading: Reading)
    private data class Reserve(val route: FieldRoute,val at:Long)
    private suspend fun race(routes: List<FieldRoute>,tg:Boolean): Winner? = coroutineScope {
        val results=Channel<Winner?>(Channel.UNLIMITED)
        val sessions=ConcurrentLinkedQueue<FieldSession>()
        var winner: Winner?=null
        val tasks=routes.map { route -> launch {
            var result: Winner?=null
            try {
                val s=FieldSession(route)
                sessions.add(s)
                s.open()
                val p=s.measure(tg)
                if(p.ok && s.alive) result=Winner(s,p)
                trace("candidate https=${p.ms>0} dns=${p.dns} ok=${p.ok}")
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { trace("candidate error="+e.javaClass.simpleName) }
            finally { results.trySend(result) }
        } }
        try {
            for(i in routes.indices) {
                winner=results.receive()
                if(winner!=null) break
            }
            winner
        } finally {
            tasks.forEach { it.cancel() }
            withContext(NonCancellable) {
                tasks.joinAll()
                sessions.filter { it!==winner?.session }.forEach { it.close() }
                if (!this@coroutineScope.isActive) winner?.session?.close()
            }
        }
    }

    private suspend fun loop(catalog: FieldCatalog, fd: ParcelFileDescriptor, tg:Boolean) {
        var path: NetworkHandoff.Snapshot?=null
        var switches=0
        var start=now()
        var wave=0
        var entries=catalog.entries
        var exits=catalog.exits
        val saved=mutableListOf<Reserve>()
        var previous:FieldRoute?=null
        while(currentCoroutineContext().isActive) {
            val current=Net.observation(this)
            if(!NetworkObservation.accepts(current,current)) {
                state.update { it.interrupt().copy(line="Нет сети · жду подключения") }
                path=null
                delay(1200)
                continue
            }
            val net=checkNotNull(current)
            val link=Link.from(net.profile)
            if(net!=path) {
                if(path!=null || wave>0) start=now()
                path=net
                saved.clear()
                wave=0
                entries=catalog.entries.shuffled()
                exits=catalog.exits.shuffled()
                previous=null
                runCatching { setUnderlyingNetworks(Net.underlying(this)?.let { arrayOf(it) }) }
            }
            val masks=FieldRoute.Profile.values()
            fun pair(index:Int):FieldRoute {
                val offset=if(link==Link.CELL) FieldRoute.Profile.MOBILE.ordinal else 0
                val profile=masks[(index+offset)%masks.size]
                return FieldRoute(entries[index%entries.size],exits[(index+index/entries.size)%exits.size],profile)
            }
            state.update { it.interrupt().copy(line="Проверяю цепочки · ${link.label}",attempt=wave+1) }
            saved.removeAll { now()-it.at !in 0..90000 }
            val warm=saved.take(3).map { it.route }
            saved.clear()
            val choices=(warm+(0..2).map { pair(wave*3+it) }).distinctBy {
                Triple(it.entry.server.address,it.exit.server.address,it.profile)
            }.take(3)
            val chosen=race(choices,tg)
            wave++
            if(chosen==null) {
                state.update { it.copy(line=if(wave%3==0) "Нет ответа · проверю другие пары" else "Ищу другой маршрут") }
                delay(when { wave<4 -> 300L; wave<8 -> 2400L; else -> 10000L })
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
                    var trial=Trial(link,route.profile.label,route.exit.country,now()-start,listOf(chosen.reading),switches)
                    fun report() {
                        state.update { it.copy(active=link,live=true,line="RU → ${route.exit.country} · ${route.profile.label}",
                            reports=it.reports+(link to trial),attempt=0) }
                        trace("live replies=${trial.readings.size} success=${trial.summary.answered} switches=$switches")
                    }
                    report()
                    foreground("Подключено через RU")
                    coroutineScope {
                        val spare=launch {
                            val options=(listOf(route.alternate())+(0..6).map { pair(wave*3+it) })
                                .filter { it.entry!=route.entry || it.exit==route.exit && it.profile!=route.profile }
                                .distinctBy { it.entry.server.address }.take(4)
                            fun publish() {
                                saved.removeAll { now()-it.at !in 0..90000 }
                                state.update { it.copy(backups=saved.count { r -> r.route.entry!=route.entry },
                                    alternate=saved.any { r -> r.route.entry==route.entry }) }
                            }
                            while(isActive && live.get() && Net.matches(this@FieldVpn,net)) {
                                for(option in options) {
                                    if(!Net.matches(this@FieldVpn,net) || !live.get()) break
                                    val result=race(listOf(option),tg) ?: continue
                                    val valid=result.session.use {
                                        delay(400)
                                        it.alive && it.measure(tg).ok
                                    }
                                    if(valid && Net.matches(this@FieldVpn,net) && live.get()) {
                                        saved.removeAll { it.route.entry==option.entry }
                                        saved.add(Reserve(option,now()))
                                        publish()
                                        trace("standby=${saved.size}")
                                    }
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
                            var due=now()+7000
                            while(isActive && session.alive && TProxyService.TProxyIsRunning() &&
                                Net.matches(this@FieldVpn,net)) {
                                delay(1000)
                                if(now()<due) continue
                                val p=session.measure(tg)
                                if(!Net.matches(this@FieldVpn,net)) break
                                if(!trial.complete) {
                                    trial=trial.copy(readings=trial.readings+p)
                                    report()
                                }
                                failures=if(p.ok) 0 else failures+1
                                if(failures>=2) break
                                state.update { it.copy(line=if(p.ok) "RU → ${route.exit.country} · ${route.profile.label}" else "Нет ответа · перепроверяю") }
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
                    start=now()
                }
            }
        }
    }
}
