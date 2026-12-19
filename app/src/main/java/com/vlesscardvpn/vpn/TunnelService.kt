package com.vlesscardvpn.vpn

import kotlinx.coroutines.ensureActive
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.LinkProperties
import com.vlesscardvpn.core.NetworkHandoff
import com.vlesscardvpn.core.SpeedSweep
import com.vlesscardvpn.core.VpnSeries
import com.vlesscardvpn.core.SessionHold
import com.vlesscardvpn.core.GameSession
import com.vlesscardvpn.core.PhonePower
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.vlesscardvpn.MainActivity
import com.vlesscardvpn.core.Actions
import com.vlesscardvpn.core.DpiSet
import com.vlesscardvpn.core.DpiStrategies
import com.vlesscardvpn.core.Net
import com.vlesscardvpn.BuildConfig
import com.vlesscardvpn.xray.SocksAuth
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import com.vlesscardvpn.core.Store
import com.vlesscardvpn.core.TProxyService
import com.vlesscardvpn.core.Tester
import com.vlesscardvpn.core.Tunnel
import com.vlesscardvpn.core.XrayCore
import com.vlesscardvpn.model.Mode
import com.vlesscardvpn.xray.Masks
import com.vlesscardvpn.model.Settings
import com.vlesscardvpn.xray.XrayConfigBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * TUN (VpnService) → hev-socks5-tunnel → SOCKS 127.0.0.1:10808 → Xray-core → selected servers (balancer)
 * or the built-in ByeDPI. The app itself is excluded from the VPN, so Xray/ByeDPI sockets go straight out.
 */
class TunnelService : VpnService() {
    companion object {
        const val ACTION_START = "com.vlesscardvpn.START"
        const val ACTION_STOP = "com.vlesscardvpn.STOP"
        const val ACTION_REPAIR_TELEGRAM = "com.vlesscardvpn.REPAIR_TELEGRAM"
        const val ACTION_PAUSE = "com.vlesscardvpn.PAUSE"
        const val PAUSE_MS = 5 * 60_000L
        val WARM = listOf("www.youtube.com", "i.ytimg.com", "yt3.ggpht.com", "rr1---sn-4g5e6nzz.googlevideo.com", "www.google.com",
            "play.googleapis.com", "web.telegram.org", "www.instagram.com", "scontent.cdninstagram.com", "discord.com", "chatgpt.com", "x.com")
        /** Compatibility ceiling; actual MTU is selected per underlying network. */
        const val TURBO_MTU = 1400
        private const val CHANNEL = "vpn"
        private const val TAG = "TunnelService"
        const val MTU = 1500
        const val IPV4 = "10.10.14.1"
        const val IPV6 = "fd66:6c65:7373::1"

        fun start(context: Context) {
            if (BuildConfig.DEBUG) Log.i("E2E", "start request caller=${com.vlesscardvpn.core.ConnectDiagnostics.startCaller(Throwable().stackTrace)}")
            val i = Intent(context, TunnelService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }
        fun repairTelegram(context: Context) { context.startService(Intent(context,TunnelService::class.java).setAction(ACTION_REPAIR_TELEGRAM)) }
        fun pause(context: Context) { context.startService(Intent(context, TunnelService::class.java).setAction(ACTION_PAUSE)) }
        fun stop(context: Context) {
            com.vlesscardvpn.core.SlowRouteConsent.clear()
            context.startService(Intent(context, TunnelService::class.java).setAction(ACTION_STOP))
        }
    }

    /** A failure in a background job (check, heal, speed-up) must never take the whole app down. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Log.w(TAG, "background job failed", e) })
    private val lock = Mutex()
    private var tun: ParcelFileDescriptor? = null
    private var core: XrayCore.Instance? = null
    private var dpi: DpiSet? = null
    private var checkJob: Job? = null
    private var sessionMeterJob: Job? = null
    @Volatile private var offlineAbort = false
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private val handoff = NetworkHandoff()
    private var networkRefreshJob: Job? = null
    private val networkSignal = java.util.concurrent.atomic.AtomicLong()
    private val networkRefreshWindow = com.vlesscardvpn.core.NetworkRefreshWindow()
    private val validationWake = com.vlesscardvpn.core.NetworkValidationWake()
    private val networkWakeSignals = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** Self-healing step after failed checks (0 = healthy); reset by a successful check or a user (re)connect. */
    private var healStep = 0
    /** Servers of the running connection (selected or the best ones taken automatically). */
    @Volatile private var usedTorRoute: Boolean = false
    private var chainJob: Job? = null
    @Volatile private var chainMeasuring = false
    private val chainEpoch = java.util.concurrent.atomic.AtomicLong()
    private var chainChoice: com.vlesscardvpn.core.AutoChainRunner.Measured? = null
    @Volatile private var usedChain: com.vlesscardvpn.core.AutoChainRunner.Choice? = null
    private val chainReserves = com.vlesscardvpn.core.AutoChainReserves()
    private var chainScanAfter = 0L
    @Volatile private var usedVariants: List<Pair<com.vlesscardvpn.model.Server,com.vlesscardvpn.xray.Mask?>> = emptyList()
    private fun cancelChainSearch() { chainReserves.clear(); chainEpoch.incrementAndGet(); chainJob?.cancel(); chainJob=null; chainChoice=null }
    @Volatile private var usedServers: List<com.vlesscardvpn.model.Server> = emptyList()
    @Volatile private var appliedAutoWeights = ""
    @Volatile private var warpChained = false
    /** DPI-strategy repairs in a row (reset by a good check). */
    private var dpiHeals = 0
    /** Connect attempts that failed to start (Auto mode retries with safer settings). */
    private var connectFails = 0
    private var maintenanceJob: Job? = null
    private var connectedElapsed = 0L
    /** Retry after a failed start: links' own settings, no masks. */
    private var safeMasks = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REPAIR_TELEGRAM) {
            if (Tunnel.status.value.state == Tunnel.State.CONNECTED) repairTelegramRoute(manual = true)
            else if (Tunnel.status.value.state == Tunnel.State.IDLE || Tunnel.status.value.state == Tunnel.State.ERROR) stopSelf(startId)
            return if (Tunnel.status.value.state == Tunnel.State.CONNECTED) START_STICKY else START_NOT_STICKY
        }
        if (BuildConfig.DEBUG) {
            val command = when { intent?.getBooleanExtra("e2e_chain_check",false)==true -> "chain"; intent?.action==ACTION_STOP -> "stop"; intent?.action==ACTION_PAUSE -> "pause"; intent?.action==ACTION_START -> "start"; else -> "sticky" }
            Log.i("E2E", "service command=$command state=${Tunnel.status.value.state}")
        }
        cancelChainSearch()
        if(BuildConfig.DEBUG && intent?.getBooleanExtra("e2e_chain_check",false)==true) {
            scope.launch {
                kotlinx.coroutines.withTimeoutOrNull(60_000) {while(Actions.running.value)delay(100)}
                lock.withLock {
                try {
                    val set=dpi ?: error("No running DPI set")
                    val settings=Store.state.value.settings
                    val epoch=chainEpoch.get()
                    val observed=core
                    val net=Net.key(this@TunnelService)
                    val handle=Net.underlying(this@TunnelService)?.toString()
                    fun generation():Long=if(core===observed && Net.key(this@TunnelService)==net && Net.underlying(this@TunnelService)?.toString()==handle)chainEpoch.get() else Long.MIN_VALUE
                    set.warmCurrent(settings,net,true)
                    val measured=com.vlesscardvpn.core.RuntimeChainE2E.measure(settings,Store.state.value.servers,set,net,epoch,::generation)
                    check(measured!=null && generation()==epoch){"No verified DPI-server winner"}
                    chainChoice=measured
                    connect(soft = true, reason = SoftReason.CHAIN_E2E)
                    check(usedChain?.chain?.layout==com.vlesscardvpn.core.AutoChainSelection.Layout.DPI_SERVER){"Measured chain was not applied"}
                    Log.i("E2E","auto-chain-e2e applied=DPI_SERVER body=${measured.sample.bodyBytes} data=${measured.sample.data}")
                }catch(e:kotlinx.coroutines.CancellationException){throw e}
                 catch(e:Exception){Log.i("E2E","auto-chain-e2e FAIL ${e.javaClass.simpleName}"); Log.i("E2E", com.vlesscardvpn.core.ConnectDiagnostics.describe("chain","chain_check",e))}
            }}
            return START_STICKY
        }
        if (intent?.action != ACTION_PAUSE) { pauseJob?.cancel(); Tunnel.pausedUntil.value = 0 }
        when (intent?.action) {
            ACTION_PAUSE -> { offlineAbort = true; scope.launch { lock.withLock { pause() } } }
            ACTION_STOP -> { hardRestartJob?.cancel(); offlineAbort = true; scope.launch { lock.withLock { teardown("") } ; stopSelf() } }
            else -> { // ACTION_START or always-on restart (null intent)
                foreground("Подключение…")
                healStep = 0; dpiHeals = 0; connectFails = 0; safeMasks = false
                scope.launch { lock.withLock { connect() } }
            }
        }
        return START_STICKY
    }

    override fun onRevoke() { hardRestartJob?.cancel(); cancelChainSearch(); offlineAbort = true; scope.launch { lock.withLock { teardown("VPN отключён системой или другим VPN") }; stopSelf() } }

    private var pauseJob: Job? = null
    /** «Пауза 5 минут» (for a bank or a game that hates VPNs): VPN off, the service waits and switches it back on by itself. */
    private fun pause() {
        teardown(null)
        val until = System.currentTimeMillis() + PAUSE_MS
        Tunnel.pausedUntil.value = until
        val at = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(until))
        Tunnel.status.value = Tunnel.Status(Tunnel.State.IDLE, "Пауза — VPN включится сам в $at")
        foreground("Пауза до $at", paused = true)
        pauseJob?.cancel()
        pauseJob = scope.launch {
            delay(PAUSE_MS)
            if (Tunnel.pausedUntil.value != 0L) { Tunnel.pausedUntil.value = 0; lock.withLock { connect() } }
        }
    }

    /** Quiet screen suppresses optional work, not Auto liveness/recovery or bounded standby preparation. */
    private fun asleep(): Boolean {
        val pm = getSystemService(android.os.PowerManager::class.java) ?: return false
        return !pm.isInteractive && Store.state.value.settings.quietScreen
    }

    private val screenSignals = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var screenReceiver: android.content.BroadcastReceiver? = null
    /** Phone unlocked after sleeping: one light check, so a connection that died at night is fixed before the user notices. */
    private fun watchScreen() {
        if (screenReceiver != null) return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (Tunnel.status.value.state != Tunnel.State.CONNECTED) return
                // One watchdog owns the wake probe, rather than a second parallel HTTP probe.
                screenSignals.trySend(Unit)
                watchdog()
                if (i?.action == Intent.ACTION_SCREEN_ON) { coverTraffic(); torLoop() }
            }
        }
        runCatching { registerReceiver(r, android.content.IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }); screenReceiver = r }
    }

    override fun onDestroy() {
        recoveryAlert.clear()
        runCatching {getSystemService(NotificationManager::class.java).cancel(RECOVERY_NOTIFICATION)}
        cancelChainSearch()
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }; screenReceiver = null
        if (Tunnel.status.value.state == Tunnel.State.CONNECTED) runCatching { com.vlesscardvpn.core.Traffic.tick() }
        // Never block the main thread on a long connect/heal holding the lock (that was an ANR): wait 1.5 s at most.
        runCatching { kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(1500) { lock.withLock { teardown(null) } } ?: teardown(null) } }
        netCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }; netCallback = null
        scope.cancel()
        com.vlesscardvpn.tor.TorCard.stopEmbedded()
        super.onDestroy()
    }

    /**
     * [soft]: internal reconnect (network change, healing, speed-up) — the TUN and its local proxy stay, only Xray and
     * the DPI engines restart. No moment without VPN: apps don't leak past it and don't drop everything on "VPN off".
     */
    private enum class SoftReason { CHAIN_E2E, SAFE_RETRY, YOUTUBE_REPAIR, CHAIN_REPAIR, APP_REPAIR, CHAIN_SCOUT, SERVICE_ROUTES, MAINTENANCE, SPEED_COMPARISON, OPTIMIZE, TELEGRAM_REPAIR, AUTO_RESCUE, HEAL, HANDOFF }

    private suspend fun connect(soft: Boolean = false, reason: SoftReason? = null) {
        if (soft && BuildConfig.DEBUG) Log.i("E2E", "soft reconnect origin=${reason?.name ?: "UNKNOWN"} state=${Tunnel.status.value.state}")
        if (!soft) chainChoice = null
        val prevSocks = Tunnel.socks
        val keepTun = soft && tun != null && prevSocks != null
        lastSoft = keepTun
        teardown(null, keepTun)
        Store.init(this); Actions.init(this); com.vlesscardvpn.core.RouteLiveness.initPrefs(this)
        Store.update { state -> state.copy(settings=com.vlesscardvpn.tor.TorConnectionPolicy.bridged(state.settings)) }
        com.vlesscardvpn.core.ConnectionPassport.clear()
        com.vlesscardvpn.core.BackgroundOptimization.clear()
        val prev = Tunnel.status.value
        Tunnel.status.value = if (keepTun && prev.state == Tunnel.State.CONNECTED) prev.copy(check = "Переподключаюсь без разрыва VPN…", checkOk = null)
            else Tunnel.Status(Tunnel.State.CONNECTING, "Подключение…")
        val maskEpoch=com.vlesscardvpn.core.MaskRuntimeEvidence.begin()
        var connectPhase = "init"
        try {
            kotlinx.coroutines.withContext(Dispatchers.IO) { XrayCore.init(this@TunnelService) }
            connectPhase = "selection"
            val st = Store.state.value
            watchNetwork()
            // No internet: active searches cannot succeed and would only pollute the servers' local
            // statistics with offline failures. Wait for a network instead (the physical-network
            // watcher and the user's Stop can interrupt this hold).
            if (Net.underlying(this) == null) {
                offlineAbort = false
                Tunnel.status.value = Tunnel.Status(Tunnel.State.CONNECTING, "Нет сети",
                    check = "Интернета нет: серверы не проверяю. Подключусь, как только появится сеть.")
                if (BuildConfig.DEBUG) Log.i("E2E", "connect: offline, holding until a network returns")
                val deadline = android.os.SystemClock.elapsedRealtime() + 10 * 60_000L
                while (Net.underlying(this) == null) {
                    if (offlineAbort) error("Подключение отменено: сети нет")
                    if (android.os.SystemClock.elapsedRealtime() > deadline) error("Сети нет уже 10 минут: подключение отложено, нажмите «Подключить», когда интернет вернётся")
                    // 1.2.225: the no-network hold polls every 2 s awake; asleep it stretches to 10 s so a
                    // phone kept offline (airplane mode) does not wake doze every 2 seconds for 10 minutes.
                    // 1.2.253: the asleep poll stretches 10 s -> 60 s — up to 60 doze wakes per 10-min hold
                    // bought nothing; asleep a minute-old "network returned" is fine, the awake poll stays 2 s.
                    // 1.2.271: the asleep poll stretches 60 s -> 120 s (1 CPU wakeup per 2 min down to 1 per 4 min
                    // during a no-network hold); the awake poll stays 2 s and the hold deadline is unchanged.
                    kotlinx.coroutines.delay(if (asleep()) 120_000L else 2000)
                }
                Tunnel.status.value = Tunnel.Status(Tunnel.State.CONNECTING, "Подключение…", check = "Сеть появилась: продолжаю подключение")
            }
            val network = Net.key(this)
            var settings = com.vlesscardvpn.tor.TorConnectionPolicy.runtime(
                com.vlesscardvpn.tor.TorNetworkRecommendations.apply(st.settings, Net.family(network)))
            val automatic = settings.mode == Mode.AUTO
            var selected = st.selected.filter { com.vlesscardvpn.core.AutoEligibility.selectable(it, automatic) }
            if (!automatic && settings.tunnelOnly && selected.isEmpty()) {
                error("Строгий маршрут: выберите сервер вручную или включите Авто")
            }
            if (selected.isEmpty()) {
                // Nothing chosen: take the best servers that passed the last test.
                val candidates = Actions.preferred(st, st.servers.filter { st.state(it).works })
                selected = if (automatic && !com.vlesscardvpn.core.GameSession.active()) candidates.sortedWith(
                    com.vlesscardvpn.core.ServerChoice.downloadOrder({ st.state(it) },network,System.currentTimeMillis())).take(10)
                else candidates.sortedBy { st.state(it).score }.take(10)
                    .let { l -> l.take(Actions.closeOnes(l.map { st.state(it).score })) }
            }
            if (settings.mode == Mode.AUTO) {
                // Stable single-primary Auto: keep verified alternatives out of the active balancer.
                // A native app no longer gets a different exit on every new connection.
                val now = System.currentTimeMillis()
                val gaming = com.vlesscardvpn.core.GameSession.active()
                val candidates = Actions.preferred(st, (selected + st.servers.filter { st.state(it).works }).distinctBy { it.id })
                val selectedIds = selected.mapTo(hashSetOf()) { it.id }
                val chosen = candidates.filter { it.id in selectedIds }
                selected = com.vlesscardvpn.core.AutoEligibility.connectedPool(chosen, st::state, network, now, gaming)
                    .ifEmpty { com.vlesscardvpn.core.AutoEligibility.connectedPool(candidates, st::state, network, now, gaming) }
                settings = settings.copy(mode = Mode.SERVERS)
            }
            // Xray round-robin treats an outbound with no observation yet as alive.
            // Exclude only explicit negative TCP hints before exposing a manual pool;
            // keep timeouts/unknown, and never turn this hint into working/PASS evidence.
            // Auto already uses measured eligibility; do not extend its search budget.
            if (!automatic && selected.size > 1) {
                val handle = Net.underlying(this)?.toString()
                // 1.2.286: the startup hint sweep widens 16 -> 20 candidates: the TCP wave is parallel
                // (window from ProbeConcurrencyPolicy) and the shared 600 ms budget is unchanged, so a
                // manual pool learns the real state of up to four more servers without starting slower.
                val hints = Tester.fastFilter(selected.take(20), budgetMs = 600)
                check(Net.key(this) == network && Net.underlying(this)?.toString() == handle) { "Network changed during pool startup" }
                selected = com.vlesscardvpn.core.ManualPoolFilter.retain(selected, { it.id }, hints)
            }
            val measuredChain = chainChoice?.takeIf { measured ->
                com.vlesscardvpn.core.AutoChainRunner.fresh(measured, st.settings, network, chainEpoch.get(), android.os.SystemClock.elapsedRealtime()) &&
                com.vlesscardvpn.core.AutoChainLivePolicy.enabled(st.settings) &&
                (measured.choice.server == null || st.servers.any { it.toJson().toString() == measured.choice.server.toJson().toString() })
            }
            if (measuredChain == null) chainChoice = null
            if (measuredChain != null) {
                selected = listOfNotNull(measuredChain.choice.server)
                settings = settings.copy(mode=Mode.SERVERS, torAll = settings.torAll || measuredChain.choice.chain.layout.tor)
            }
            if (com.vlesscardvpn.BuildConfig.DEBUG) Log.i("E2E",
                "selection automatic=$automatic catalog=${st.servers.size} stored_selected=${st.selected.size} working=${st.servers.count { st.state(it).works }} eligible=${selected.size}")
            if (selected.isEmpty()) error("Нет рабочего VLESS-сервера. Прямой режим недоступен; нажмите «Авто» или обновите серверы.")
            selected = Actions.pinCertificates(com.vlesscardvpn.core.AutoEligibility.launchPool(selected, automatic))
            usedServers = selected
            val rotate = settings.rotateMasks
            val requestedMasks=mutableMapOf<String,com.vlesscardvpn.xray.Mask?>()
            val withMasks = measuredChain?.choice?.let { choice ->
                choice.server?.let { server -> listOf(server to if(choice.chain.layout == com.vlesscardvpn.core.AutoChainSelection.Layout.DPI_SERVER)
                    (choice.mask ?: com.vlesscardvpn.xray.Mask("auto-chain-dpi","Auto DPI","")).copy(dpi=choice.dpiStrategy) else choice.mask) } ?: emptyList()
            } ?: selected.map { srv ->
                val ss = st.state(srv)
                val mine = ss.maskFor(network)
                // rotate only among masks no heavier than the measured one (a tiny-packet mask would slow YouTube down)
                val limit = Masks.byId(mine)?.let { Masks.cost(it) } ?: 0
                val pool = (ss.goodMasks + mine).filter { it.isNotEmpty() && (Masks.byId(it)?.let { m -> Masks.cost(m) } ?: 0) <= limit }
                val id = com.vlesscardvpn.core.AutoRoutePolicy.launchMask(automatic, rotate, mine, pool) { it.random() }
                val requested=Masks.byId(id)
                requestedMasks[srv.id]=requested
                srv to if (safeMasks) null else requested
            }
            // Chain paths already carry their precise requested variant; never infer it from names or stored defaults.
            withMasks.forEach { (server,mask) -> if(server.id !in requestedMasks) requestedMasks[server.id]=mask }
            val needCurrent = withMasks.any { it.second?.dpi == Masks.CURRENT_DPI }
            val fixed = Masks.strategies(withMasks.map { it.second }) - Masks.CURRENT_DPI
            connectPhase = "dpi"
            val set = DpiSet(this); dpi = set
            set.start(settings, network, needCurrent, fixed, allowLocal = BuildConfig.DEBUG)
            set.watch(scope) { asleep() }
            if (measuredChain?.choice?.chain?.layout == com.vlesscardvpn.core.AutoChainSelection.Layout.DPI_SERVER) {
                val choice=measuredChain.choice
                val actual=if(choice.dpiStrategy == Masks.CURRENT_DPI) set.current else DpiStrategies.byId(choice.dpiStrategy,settings)
                check(actual != null && com.vlesscardvpn.core.AutoChainRunner.digest(actual.toString()+"|"+settings.byeDpiSni) == choice.chain.dpiKey) { "Measured DPI strategy changed" }
            }
            val bdPort = set.currentPort
            Tunnel.byeDpiPort = bdPort
            val dpiLabel = set.current?.label.orEmpty()
            Tunnel.dpiLabel = dpiLabel
            val proxy = settings.proxyOnly
            // Proxy mode: other apps must find the proxy, so the fixed port without a password (only on 127.0.0.1 unless shared).
            val socks = if (keepTun && prevSocks != null) prevSocks else if (settings.stealthSocks && !proxy) SocksAuth(randomPort(), randomToken(), randomToken()) else SocksAuth(settings.socksPort)
            // «WARP через сервер»: WARP account from the list, the ordinary servers carry it
            val warpHop = if (measuredChain == null && settings.warpChain && withMasks.any { it.first.protocol != "wireguard" }) st.servers.firstOrNull { Masks.isWarp(it) } else null
            warpChained = warpHop != null
            val used = if (warpHop != null) withMasks.filter { it.first.protocol != "wireguard" } else withMasks
            val downloadSpeeds = if (automatic && !com.vlesscardvpn.core.GameSession.active()) used.map {
                com.vlesscardvpn.core.ServerChoice.measuredSpeed(st.state(it.first),network,System.currentTimeMillis()) } else emptyList()
            val downloadLatencies = used.map { st.state(it.first).realMs }
            connectPhase = "config"
            // Auto ad blocker: restore the last fetched list for this build; refresh runs on its own.
            if (settings.blockAds) {
                com.vlesscardvpn.core.AdBlockPolicy.load(filesDir)
                scope.launch { runCatching { com.vlesscardvpn.core.AdBlockPolicy.refreshIfDue(filesDir) } }
            }
            if(com.vlesscardvpn.tor.TorRoutePolicy.active(settings)) {
                com.vlesscardvpn.tor.TorCard.requireOwnedOrFree()
            }
            val config = XrayConfigBuilder.vpnConfig(used, settings, bdPort, socks, set.ports,
                listen = if (proxy && settings.lanShare) "0.0.0.0" else "127.0.0.1", httpPort = if (proxy) settings.httpPort else null, warpHop = warpHop,
                heavy = XrayConfigBuilder.heavyOf(used.map { if (automatic) com.vlesscardvpn.core.ServerChoice.measuredSpeed(st.state(it.first),network,System.currentTimeMillis()) else st.state(it.first).kbps },
                    used.map { if (automatic && com.vlesscardvpn.core.AutoEligibility.serviceRank(st.state(it.first),network,System.currentTimeMillis()) == 1) null else st.state(it.first).ytOk }),
                serviceRoutes = if (measuredChain == null) com.vlesscardvpn.core.ServiceRoutes.snapshot(network, android.os.SystemClock.elapsedRealtime()) else emptyMap(),
                quietLogs = !com.vlesscardvpn.core.PhonePower.refresh(this).allowLight,
                downloadSpeeds = downloadSpeeds, downloadLatencies = downloadLatencies)
            val c = XrayCore.Instance("vpn"); core = c
            Tunnel.wireguardKeys = (used.map { it.first } + listOfNotNull(warpHop)).filter { it.protocol == "wireguard" }.map { it.secret }.toSet()
            connectPhase = "core"
            c.start(config)
            check(c.running) { "Xray не запустился: ${c.lastStatus}" }
            fun maskEntries()=used.map { (server,mask) ->
                val requested=requestedMasks[server.id]
                val effective=XrayConfigBuilder.resolveMask(mask,bdPort,set.ports)
                val engine=effective?.takeIf {it.viaByeDpi}?.let {set.runtimeEngine(it.dpi)}
                com.vlesscardvpn.core.MaskRuntimeEvidence.Entry(
                    requested?.id,effective?.id?.takeIf {effective==requested},
                    requested?.title ?: "Профиль ссылки",effective?.title ?: "Профиль ссылки",
                    engine?.first ?: if(effective?.packets?.isNotEmpty()==true) "Xray FinalMask" else "Встроенный Xray",
                    when {engine==null->com.vlesscardvpn.core.MaskRuntimeEvidence.Engine.NOT_REQUIRED
                        engine.second->com.vlesscardvpn.core.MaskRuntimeEvidence.Engine.RUNNING
                        else->com.vlesscardvpn.core.MaskRuntimeEvidence.Engine.UNAVAILABLE},requested!=effective)
            }
            com.vlesscardvpn.core.MaskRuntimeEvidence.started(maskEpoch,maskEntries(),proxy)
            set.onRuntimeChange=runtimeChange@{
                if(com.vlesscardvpn.core.MaskRuntimeEvidence.state.value.epoch!=maskEpoch) return@runtimeChange
                val entries=maskEntries()
                if(entries.any {it.engine==com.vlesscardvpn.core.MaskRuntimeEvidence.Engine.UNAVAILABLE})
                    com.vlesscardvpn.core.AutoCheckEvidence.clear()
                com.vlesscardvpn.core.MaskRuntimeEvidence.engines(maskEpoch,entries)
            }
            usedServers = used.map { it.first }; usedVariants=used
            usedChain = measuredChain?.choice
            usedTorRoute = com.vlesscardvpn.tor.TorRoutePolicy.active(settings) || measuredChain?.choice?.chain?.layout?.tor == true
            appliedAutoWeights = com.vlesscardvpn.core.SpeedBalance.fingerprint(downloadSpeeds,downloadLatencies)
            Tunnel.socks = socks
            // The app's own bridge-list requests take Tor's uplink (straight to VLESS): with all TCP through Tor the
            // main SOCKS would send them into the very Tor that is waiting for bridges.
            Tunnel.torUplink = if (XrayConfigBuilder.torUplinks(settings)) com.vlesscardvpn.tor.TorCard.DEFAULT_PT_UPSTREAM_PORT else null
            if (BuildConfig.DEBUG) Log.i("E2E", "pool size=${used.size} ids=${used.map { it.first.id }}")
            if (BuildConfig.DEBUG) Log.i("E2E", "runtime primary-port=${used.firstOrNull()?.first?.port ?: 0}")
            Log.i("E2E", "socks port=${socks.port} auth=${socks.auth} dpi=${dpiLabel.ifEmpty { "-" }} fixed=${set.ports.keys} mode=${settings.mode} services=${settings.services} proxy=$proxy")
            connectPhase = "tun"
            if (!proxy && !keepTun) startTun(settings, socks)
            if (!proxy && keepTun) {
                // The old local SOCKS sessions belong to the stopped Xray instance. Keeping
                // hev alive leaves application keep-alives/UDP associations on that old route.
                // Rebuild the userspace bridge, not the Android VPN interface: no direct fallback.
                TProxyService.resume(filesDir, checkNotNull(tun))
                if (BuildConfig.DEBUG) Log.i("E2E", "bridge resumed keepTun=true")
            }
            com.vlesscardvpn.core.MaskRuntimeEvidence.tun(tun!=null)

            val auto = com.vlesscardvpn.tor.TorConnectionPolicy.needsAutoSearch(st.settings)
            var route = if (selected.size == 1) selected[0].name else "${selected.size} серверов · ${settings.balance.title.lowercase()}"
            if (measuredChain != null) route = when (measuredChain.choice.chain.layout) {
                com.vlesscardvpn.core.AutoChainSelection.Layout.SERVER_TOR,
                com.vlesscardvpn.core.AutoChainSelection.Layout.DPI_SERVER_TOR -> "${selected.first().name} → Tor · через VLESS"
                com.vlesscardvpn.core.AutoChainSelection.Layout.DPI_SERVER -> "ByeDPI → ${selected.first().name}"
                else -> selected.firstOrNull()?.name ?: "Измеренная цепочка"
            } else if (settings.torAll) route += " → Tor через VLESS · UDP через VLESS"
            else if (usedTorRoute) route += " · выбранные TCP-сервисы через Tor/VLESS"
            if (auto) route = "Авто · $route"
            if (proxy) route = "Прокси SOCKS5 :${socks.port} · HTTP :${settings.httpPort}" + (if (settings.lanShare) " (для всей сети: ${lanIp() ?: "IP телефона"})" else "") + " · $route"
            val since = if (keepTun && prev.since > 0) prev.since else System.currentTimeMillis()
            if (!keepTun) { com.vlesscardvpn.core.Traffic.start(); Tunnel.rx0 = android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid()); Tunnel.tx0 = android.net.TrafficStats.getUidTxBytes(android.os.Process.myUid()) }
            if (!keepTun) com.vlesscardvpn.core.SessionMeter.reset()
            connectedElapsed = android.os.SystemClock.elapsedRealtime()
            Tunnel.status.value = Tunnel.Status(Tunnel.State.CONNECTED, "Подключено", route, "Проверяю интернет…", null, since,
                privacy = com.vlesscardvpn.core.RoutePrivacy.from(settings),
                activeRoute = used.singleOrNull()?.takeIf { automatic && !settings.torAll && measuredChain == null && warpHop == null }
                    ?.let { (server,mask) -> com.vlesscardvpn.core.SpeedSweep.Active(server.id, mask?.id.orEmpty(), settings.mux, network) })
            watchScreen()
            foreground(if (settings.quietNotification) "Активно" else "Подключено · $route")
            connectPhase = "notification"
            liveNotification(route)
            watchNetwork()
            torLoop()
            verifyStartup()
            // Instant start: DNS and first TLS handshakes fire at once, in parallel — not after the verify.
            scope.launch { runCatching { warmUp() } }
            // 1.2.203: the TLS warm-up now respects the phone-power gate the DNS warm already
            // obeys, so an eco/battery-saver phone no longer opens 14 extra handshakes.
            scope.launch {
                // 1.2.275: the warm-ups start at once instead of 250 ms after CONNECTED; the SOCKS
                // core is already listening by then, so the handshakes go straight through.
                // 1.2.205: the TLS warm-up gets the same bounded retry the DNS warm-up got in
                // 1.2.204: a gate-blocked warm-up re-checks the phone-power gate (4 waits,
                // 30s..120s) instead of staying cold; the tunnel dropping ends the retry.
                for (attempt in 0..4) {
                    if (attempt > 0) kotlinx.coroutines.delay(30_000L * attempt)
                    if (Tunnel.status.value.state != Tunnel.State.CONNECTED) return@launch
                    if (com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService).allowed) {
                        runCatching { com.vlesscardvpn.core.Warmup.warm(socks.port, com.vlesscardvpn.core.Warmup.plan(settings), com.vlesscardvpn.core.PhonePower.state.value.realParallel) }
                        return@launch
                    }
                    // 1.2.208: same standing-block shortcut as the DNS warm-up retry.
                    if (com.vlesscardvpn.core.PhonePower.state.value.standingBlock) return@launch
                }
            }
            // Live speed history: the service samples it even when no screen is open, so the
            // graph on the home screen is already filled when it is opened.
            // 1.2.216: while the phone sleeps the tick stretches and appends no history
            // point (the sleeping screen cannot see the graph); on wake the 5 s cadence resumes.
            // 1.2.242: the sleep tick goes 30 s -> 60 s (2 wakeups a minute down to 1).
            sessionMeterJob?.cancel()
            sessionMeterJob = scope.launch {
                val uid = android.os.Process.myUid()
                kotlinx.coroutines.delay(com.vlesscardvpn.core.SessionMeter.SAMPLE_MS)
                while (true) {
                    val sleeping = asleep()
                    runCatching { com.vlesscardvpn.core.SessionMeter.sample(
                        android.net.TrafficStats.getUidRxBytes(uid), android.net.TrafficStats.getUidTxBytes(uid),
                        android.os.SystemClock.elapsedRealtime(), !sleeping) }
                    kotlinx.coroutines.delay(if (sleeping) com.vlesscardvpn.core.SessionMeter.SLEEP_SAMPLE_MS
                        else com.vlesscardvpn.core.SessionMeter.SAMPLE_MS)
                }
            }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            chainChoice = null; usedChain = null
            if (BuildConfig.DEBUG) Log.i("E2E","vpn startup failure phase=$connectPhase type=${e.javaClass.simpleName}")
            if (BuildConfig.DEBUG) Log.i("E2E", com.vlesscardvpn.core.ConnectDiagnostics.describe("connect",connectPhase,e))
            Log.w(TAG, "connect failed", e)
            Log.i("E2E", "connect failed: ${e.message}")
            if (keepTun) {
                if (connectFails == 0) {
                    connectFails = 1
                    safeMasks = true
                    teardown(null, keepTun = true)
                    Tunnel.status.value = prev.copy(check = "VLESS не запустился (${com.vlesscardvpn.core.Errors.human(e)}); повторяю с безопасной маскировкой. Трафик остаётся заблокированным до сервера.", checkOk = false)
                    connect(soft = true, reason = SoftReason.SAFE_RETRY)
                    return
                }
                safeMasks = false
                teardown(null, keepTun = true)
                Tunnel.status.value = prev.copy(state = Tunnel.State.CONNECTED, message = "Защита VPN включена",
                    check = "VLESS не восстановлен (${com.vlesscardvpn.core.Errors.human(e)}). Трафик заблокирован; ищу рабочий сервер.",
                    checkOk = false)
                foreground("Трафик заблокирован · поиск VLESS")
                if (Store.state.value.settings.mode == Mode.AUTO) { if (BuildConfig.DEBUG) Log.i("E2E", "recovery request=connect_failure"); recoverServerRoute() } else heal()
                return
            }
            if (com.vlesscardvpn.tor.TorConnectionPolicy.needsAutoSearch(Store.state.value.settings) && connectFails < 2) {
                connectFails++
                if (connectFails == 1) {
                    safeMasks = true
                    teardown(null)
                    Tunnel.status.value = Tunnel.Status(Tunnel.State.CONNECTING, "Подключение…", check = "Повторяю с безопасной маскировкой VLESS…")
                    connect(); return
                }
                safeMasks = false
                val found = runCatching { Store.busy { Actions.autoRescue(usedServers, 1) } }.getOrDefault(0)
                if (found > 0) {
                    connectFails = 2
                    teardown(null)
                    Tunnel.status.value = Tunnel.Status(Tunnel.State.CONNECTING, "Подключение…", check = "Проверенный резервный VLESS-сервер найден…")
                    connect(); return
                }
            }
            teardown(if (e is IllegalStateException) e.message ?: com.vlesscardvpn.core.Errors.human(e) else com.vlesscardvpn.core.Errors.human(e))
            stopSelf()
        }
    }

    /** 10.10.14.1 → 10.10.14.2: the other address of the tunnel's /30. */
    private fun dnsIn(v4: String) = v4.substringBeforeLast('.') + "." + ((v4.substringAfterLast('.').toIntOrNull() ?: 1) + 1)

    private fun startTun(settings: com.vlesscardvpn.model.Settings, socks: SocksAuth) {
        val v4 = if (settings.randomTun) com.vlesscardvpn.core.Disguise.tunV4() else IPV4
        val cm = getSystemService(ConnectivityManager::class.java)
        val network = Net.underlying(this)
        val caps = cm?.getNetworkCapabilities(network)
        val mtu = com.vlesscardvpn.core.TransportPolicy.mtu(caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true,
            warpChained || usedServers.any { Masks.isWarp(it) }, if (Build.VERSION.SDK_INT >= 29) cm?.getLinkProperties(network)?.mtu ?: 0 else 0)
        val b = Builder().setSession(if (settings.randomTun || settings.quietNotification) "Sync" else "VLESS Card").setMtu(mtu)
            .addAddress(v4, 30).addRoute("0.0.0.0", 0)
            // No IPv6 in the tunnel: Android then refuses IPv6 at once and apps (Chrome) fall back to IPv4 instantly.
            // With an IPv6 route the local TUN «accepted» IPv6 connections and Xray dropped them — Chrome saw a
            // connection that died and showed «нет соединения» instead of retrying over IPv4.
            // DNS: an address inside the tunnel, not 1.1.1.1/8.8.8.8 — for those Chrome («Безопасный DNS») and Android
            // («Частный DNS») switch to their own encrypted DNS, which returns IPv6 addresses and skips the VPN's DNS.
            // Every query to port 53 goes to Xray's DNS anyway, whatever the address.
            .addDnsServer(dnsIn(v4))
            .setConfigureIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        val apps = settings.apps.filter { it != packageName }
        if (!settings.perApp) b.addDisallowedApplication(packageName)
        else if (settings.onlyApps && apps.isNotEmpty()) apps.forEach { runCatching { b.addAllowedApplication(it) } }
        else {
            b.addDisallowedApplication(packageName); apps.forEach { runCatching { b.addDisallowedApplication(it) } }
            // banks, Госуслуги, маркетплейсы: around the VPN — they see a normal Russian user (skipped if not installed)
            if (settings.ruAppsDirect) (com.vlesscardvpn.core.Disguise.RU_APPS - apps.toSet()).forEach { runCatching { b.addDisallowedApplication(it) } }
        }        // Отдельный путь Tor: демон Tor (Termux) исключается из туннеля — его цепочки идут в интернет
        // напрямую, своим шифрованием (или мостами), а не через VLESS; Tor остаётся жив даже при упавшем VPN.
        if (settings.torRouting && settings.torDirect) runCatching { b.addDisallowedApplication("com.termux") }
        if (Build.VERSION.SDK_INT >= 29) b.setMetered(false)
        val fd = b.establish() ?: error("Система не дала создать VPN (нет разрешения)")
        tun = fd
        TProxyService.start(filesDir, fd, socks.port, mtu, v4, null, socks.user, socks.pass,
            !com.vlesscardvpn.core.PhonePower.refresh(this).allowLight)
    }

    private fun lanIp(): String? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.name.startsWith("tun") }
            .flatMap { it.inetAddresses.toList() }.firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress
    }.getOrNull()

    private suspend fun torCircuitReady(): Boolean = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if(!com.vlesscardvpn.tor.TorCard.ownsRunningEmbedded()) return@withContext false
        com.vlesscardvpn.tor.TorCard.controlEndpoints(this@TunnelService).any { endpoint ->
            val control=com.vlesscardvpn.tor.TorControl("127.0.0.1",endpoint.port,600)
            try { control.connect(endpoint.cookieHex); control.circuitEstablished() }
            catch(_:java.io.IOException) { false } finally { control.close() }
        }
    }

    /** End-to-end check through the running chain (app → 127.0.0.1:socks → Xray → server → internet). */
    private val serviceLease=com.vlesscardvpn.core.PeriodicServicePolicy()
    private val recoveryAlert=com.vlesscardvpn.core.RecoveryAlertPolicy()
    private val stabilityConfirmation=com.vlesscardvpn.core.StabilityRecoveryConfirmation()
    private var qualityVerifyJob:Job?=null
    private fun scheduleQualityRecheck(key:String, delayMs:Long) {
        qualityVerifyJob?.cancel()
        qualityVerifyJob=scope.launch(start=kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                delay(delayMs)
                // 1.2.227: the quality-recheck wait polls every 1 s awake; asleep it stretches to 5 s so a
                // long service check does not wake doze every second.
                // 1.2.251: the asleep poll stretches 5 s -> 30 s — a CPU wake every 5 s all night for a
                // wait that only re-reads job state bought nothing; on wake the recheck fires within one
                // poll interval, the awake cadence keeps 1 s.
                // 1.2.272: the asleep poll stretches 30 s -> 60 s (1 CPU wakeup per 2 min down to 1 per 4 min
                // while a service check is still running asleep); on wake the recheck still fires within one
                // poll interval, and the awake 1 s cadence is unchanged.
                while (checkJob?.isActive==true && serviceCheckKey()==key && Tunnel.status.value.state==Tunnel.State.CONNECTED) delay(if (asleep()) 60_000L else 1000)
                if (serviceCheckKey()==key && Tunnel.status.value.state==Tunnel.State.CONNECTED) {
                    qualityVerifyJob=null
                    verifySoon(0,suspectedFailure=true)
                }
            } finally { if (qualityVerifyJob===coroutineContext[Job]) qualityVerifyJob=null }
        }
        qualityVerifyJob?.start()
    }
    private fun serviceCheckKey():String {
        val s=Store.state.value.settings
        val runtime=com.vlesscardvpn.core.MaskRuntimeEvidence.state.value
        return listOf(System.identityHashCode(core),chainEpoch.get(),Tunnel.socks?.port,
            Net.key(this),Net.underlying(this)?.toString(),s.testUrl,s.mode,s.autoChecks.sorted(),
            com.vlesscardvpn.core.AutoLatencyPolicy.MAX_MS,com.vlesscardvpn.core.SlowRouteConsent.runtime(usedServers),
            usedServers.map {it.id},usedVariants.map {it.second?.id},runtime.epoch,runtime.revision).joinToString("|")
    }
    private var seriesJob: Job? = null

    /** Initial verification already measured the first HTTPS and DNS pair. Never delay first use. */
    private fun confirmStability(firstMs: Int, path: NetworkHandoff.Snapshot?, key: String) {
        val auth=Tunnel.socks ?: return
        val runtime=com.vlesscardvpn.core.MaskRuntimeEvidence.state.value
        if(path==null || !runtime.tunActive || !Net.matches(this,path) || key!=serviceCheckKey()) return
        val url=Store.state.value.settings.testUrl
        val limit=com.vlesscardvpn.core.AutoLatencyPolicy.MAX_MS
        seriesJob?.cancel()
        seriesJob=scope.launch {
            fun live() = isActive && Tunnel.socks==auth && Tunnel.status.value.state==Tunnel.State.CONNECTED &&
                Net.matches(this@TunnelService,path) && key==serviceCheckKey() &&
                com.vlesscardvpn.core.MaskRuntimeEvidence.matches(runtime)
            val start=android.os.SystemClock.elapsedRealtime()
            var series=VpnSeries.begin(path,runtime,limit,url,start).append(true,firstMs,start)
            if(!live()) return@launch
            VpnSeries.live.value=series
            repeat(4) {
                delay(1100L)
                if(!live()) return@launch
                val response=com.vlesscardvpn.core.CancellableProbe.run { bind ->
                    Tester.probeSocks(auth.port,url,big=false,youtube=false,telegram=false,attempts=1,budgetMs=3500L,
                        user=auth.user,pass=auth.pass,onCall={call -> bind {call.cancel()}},onCancel=bind)
                }
                val dns=response.works && com.vlesscardvpn.core.CancellableProbe.run { bind ->
                    Tester.dnsViaSocks(auth.port,auth.user,auth.pass,budgetMs=3000,onCancel=bind)
                }
                if(!live()) return@launch
                series=series.append(response.works && dns,response.realMs,android.os.SystemClock.elapsedRealtime())
                VpnSeries.live.value=series
                if (BuildConfig.DEBUG) Log.i("E2E","vpn series replies=${series.result.answered} stable=${series.result.stable} ms=${response.realMs} dns=$dns spread=${series.result.spreadMs}")
                if (series.result.stable==true) return@launch
            }
            // Jitter alone is never permission to tear down a working call. The watchdog confirms loss.
            if(live() && series.result.stable==false) verifySoon(0,suspectedFailure=true)
        }
    }

    private fun stableConnection(): Boolean {
        val series=VpnSeries.live.value ?: return false
        return series.result.stable==true && series.current(Net.observation(this),
            com.vlesscardvpn.core.MaskRuntimeEvidence.state.value,Store.state.value.settings.testUrl,
            com.vlesscardvpn.core.AutoLatencyPolicy.MAX_MS,android.os.SystemClock.elapsedRealtime())
    }

    private var startupCheck: Job? = null

    /** A probe can be discarded when Android updates the physical link during TUN setup.
     * Only a completed check counts. Re-sample on the current path, never publish discarded data. */
    private fun verifyStartup() {
        startupCheck?.cancel()
        val instance = core ?: return
        val auth = Tunnel.socks ?: return
        val epoch = com.vlesscardvpn.core.MaskRuntimeEvidence.state.value.epoch
        if (BuildConfig.DEBUG) Log.i("E2E","vpn startup tun=${tun!=null}")
        verifySoon(0)
        if (tun==null || usedTorRoute) return
        startupCheck=scope.launch {
            repeat(2) { attempt ->
                checkJob?.join()
                delay(if (attempt==0) 350L else 1000L)
                if (instance !== core || Tunnel.socks!=auth || tun==null ||
                    epoch!=com.vlesscardvpn.core.MaskRuntimeEvidence.state.value.epoch ||
                    Tunnel.status.value.state!=Tunnel.State.CONNECTED ||
                    !serviceLease.contextChanged(serviceCheckKey()) || Net.underlying(this@TunnelService)==null ||
                    netJob?.isActive==true || recoveryJob?.isActive==true) return@launch
                if (BuildConfig.DEBUG) Log.i("E2E","vpn startup recheck=${attempt+1}")
                verifySoon(0)
            }
        }
    }

    @Synchronized private fun verifySoon(delayMs: Long, suspectedFailure:Boolean=false) {
        if(!serviceLease.due(serviceCheckKey(),android.os.SystemClock.elapsedRealtime(),checkJob?.isActive==true,suspectedFailure)) return
        checkJob = scope.launch {
            delay(delayMs)
            val st = Store.state.value.settings
            val auth = Tunnel.socks ?: return@launch
            val port = auth.port
            val sampledServiceKey=serviceCheckKey()
            if(BuildConfig.DEBUG) Log.i("E2E","vpn startup probe")
            val sampledNet = Net.key(this@TunnelService)
            val sampledHandle = Net.underlying(this@TunnelService)?.toString()
            val sampledServers = usedServers.toList()
            val sampleStarted=System.currentTimeMillis()
            val sampledTorRoute = usedTorRoute
            val attributeServers = usedChain == null && com.vlesscardvpn.tor.TorRoutePolicy.canAttributeServerEvidence(sampledTorRoute)
            val sampledCore = core
            val sampledUiRuntime=com.vlesscardvpn.core.MaskRuntimeEvidence.state.value
            val sampledUiNetwork=Net.observation(this@TunnelService)
            val sampledChainEpoch = chainEpoch.get()
            val profile=if(st.mode==Mode.AUTO) com.vlesscardvpn.core.AutoCheckProfile.of(st.autoChecks) else null
            val configuredLimit=com.vlesscardvpn.core.AutoLatencyPolicy.MAX_MS
            val profileLimit=com.vlesscardvpn.core.SlowRouteConsent.runtimeLimit(usedServers)
            val checkServices = profile?.telegram ?: Tunnel.ytViaDpi
            if(sampledTorRoute && !torCircuitReady()) {
                if(core !== sampledCore || Tunnel.socks!=auth || chainEpoch.get()!=sampledChainEpoch) return@launch
                com.vlesscardvpn.core.ConnectionPassport.torPending()
                val elapsed=android.os.SystemClock.elapsedRealtime()-connectedElapsed
                val boot=com.vlesscardvpn.core.TorBootstrapStatus.state.value
                // A daemon that still moves forward is «building», not «failed»: slow bridges need more than 45 s.
                val pending=elapsed in 0..45_000L || com.vlesscardvpn.core.TorBootstrapStatus.progressing(boot,elapsed)
                val cur=Tunnel.status.value
                Tunnel.status.value=cur.copy(check=if(pending) "Tor строит цепочку через обязательные мосты и VLESS"+com.vlesscardvpn.core.TorBootstrapStatus.suffix(boot)+". Telegram пока не подтверждён…"
                    else "Tor-цепочка не подтвердилась"+com.vlesscardvpn.core.TorBootstrapStatus.suffix(boot)+". Проверьте мосты igareck; работа Telegram через Tor не подтверждена. Прямого обхода нет.",
                    checkOk=if(pending) null else false)
                watchdog() // Circuit readiness must be revisited even before the first full probe succeeds.
                return@launch
            }
            // A route proven seconds ago (reconnect, handoff, a just-verified reserve) gets a shorter
            // first ping: the full budget only made the user wait for a verdict that was already known.
            val routeFresh = usedServers.isNotEmpty() && usedServers.all { srv -> Store.state.value.state(srv).works }
            val routeAge = if (routeFresh) usedServers.maxOf { System.currentTimeMillis() - Store.state.value.state(it).checkedAt } else null
            var p = Tester.probeSocks(port, st.testUrl, big = false, youtube = Tunnel.ytViaDpi, telegram = checkServices, attempts = 1,
                budgetMs = com.vlesscardvpn.core.FastVerifyPolicy.budget(routeAge), autoChecks=profile,user=auth.user,pass=auth.pass)
            // right after connecting the first packets may still be on their way (WireGuard/WARP handshake, a slow
            // mobile network): one calm second try before calling the route bad and starting a heal or a reconnect
            // 1.2.211: the second-chance probe re-checks the connection context (core, chain epoch, socks, network)
            // like every other delayed probe in verifySoon — taken after a network handoff, it could otherwise
            // be recorded as the verdict on the old route's servers.
            if (!p.works) { delay(com.vlesscardvpn.core.FastVerifyPolicy.RETRY_MS); if (Tunnel.socks?.port == port && core === sampledCore && chainEpoch.get() == sampledChainEpoch && Net.key(this@TunnelService) == sampledNet && Net.underlying(this@TunnelService)?.toString() == sampledHandle) p = Tester.probeSocks(port, st.testUrl, big = false, youtube = Tunnel.ytViaDpi, telegram = checkServices, attempts = 1, budgetMs = 6500, autoChecks=profile,user=auth.user,pass=auth.pass) }
            if (p.works && checkServices && p.tgOk == false) {
                // 1.2.287: the Telegram re-probe wait tightens 1500 -> 1000 ms: a lost UDP voice train is
                // confirmed or cleared half a second sooner, so a false service alarm releases faster.
                // The awake 1 s settle is kept; asleep stretch-polls and battery pauses are untouched.
                delay(1000)
                if (core !== sampledCore || Tunnel.socks != auth || Net.key(this@TunnelService) != sampledNet ||
                    Net.underlying(this@TunnelService)?.toString() != sampledHandle) return@launch
                p = Tester.probeSocks(port, st.testUrl, big = false, youtube = Tunnel.ytViaDpi, telegram = checkServices, attempts = 1, budgetMs = 6500L, autoChecks=profile,user=auth.user,pass=auth.pass)
            }
            // 1.2.136: one failed sample of another selected service (a lost UDP voice train, one slow Discord or
            // YouTube answer) is measured once more on the same route before recovery switches servers.
            if (profile != null && st.autoHeal && usedChain == null && !usedTorRoute &&
                com.vlesscardvpn.core.RequiredServiceRecovery.needsConfirmation(profile, p)) {
                delay(2000)
                if (core !== sampledCore || Tunnel.socks != auth || Net.key(this@TunnelService) != sampledNet ||
                    Net.underlying(this@TunnelService)?.toString() != sampledHandle) return@launch
                val again = Tester.probeSocks(port, st.testUrl, big = false, youtube = Tunnel.ytViaDpi, telegram = checkServices, attempts = 1, budgetMs = 6500L, autoChecks=profile,user=auth.user,pass=auth.pass)
                if (BuildConfig.DEBUG) Log.i("E2E", "service recheck works=${again.works} failed=${com.vlesscardvpn.core.RequiredServiceRecovery.failed(profile, again)}")
                if (again.works) p = again
            }
            // A SOCKS HTTPS success uses remote name resolution and does not prove
            // Android apps' UDP DNS path. Never show a healthy VPN on that evidence alone.
            if(BuildConfig.DEBUG) Log.i("E2E","vpn startup HTTPS=${p.works}")
            val measuredBeforeDns = p
            val httpsReachable = p.works
            val dnsOk = if (p.works && !st.proxyOnly) com.vlesscardvpn.core.CancellableProbe.run { bind ->
                Tester.dnsViaSocks(port, auth.user, auth.pass, budgetMs = 4500, onCancel = bind)
            } else st.proxyOnly
            if(BuildConfig.DEBUG) Log.i("E2E","vpn startup dns=$dnsOk")
            if (p.works && !dnsOk) p = p.copy(realMs = 0, error = "DNS через туннель не отвечает")
            val chainExitRejected = if(usedChain?.chain?.layout?.tor == true) {
                val country=com.vlesscardvpn.core.CancellableProbe.run {bind -> Tester.exitCountry(port,1000,onCall={call->bind {call.cancel()}})}
                country == null || country == "RU"
            } else false
            val cur = Tunnel.status.value
            if (cur.state != Tunnel.State.CONNECTED || core !== sampledCore || chainEpoch.get()!=sampledChainEpoch || Net.key(this@TunnelService) != sampledNet ||
                Net.underlying(this@TunnelService)?.toString() != sampledHandle) return@launch
            // WARP: ask Cloudflare itself whether the traffic comes through WARP (warp=on / plus), so it's clear it works.
            val warp = if (attributeServers && p.realMs > 0 && (warpChained || usedServers.any { Masks.isWarp(it) }))
                when (Tester.warpTrace(port).let { t -> if (t == "plus" || t == "on" || t == "off") t else { delay(2000); Tester.warpTrace(port) } }) {
                "plus" -> " · WARP+: включён ✓"; "on" -> " · WARP: включён ✓"; "off" -> " · WARP: не через Cloudflare ✗"; else -> " · WARP: Cloudflare не ответил"
            } else ""
            if (Tunnel.status.value.state != Tunnel.State.CONNECTED || core !== sampledCore ||
                chainEpoch.get()!=sampledChainEpoch || Tunnel.socks!=auth ||
                Net.key(this@TunnelService) != sampledNet || Net.underlying(this@TunnelService)?.toString() != sampledHandle) return@launch
            val text = if(chainExitRejected) "Выход Tor не подтверждён или недопустим — возвращаюсь к проверенному Auto" else if (p.realMs > 0) "HTTPS · ${p.realMs} мс · YouTube · HTTP-доступ (не видео): ${com.vlesscardvpn.core.ServiceProbeStatus.label(profile?.youtube ?: Tunnel.ytViaDpi,p.ytOk,p.serviceNotes["youtube"])} · Telegram MTProto: ${if(p.tgOk==true && (profile?.telegram ?: true)) "${p.tgMs} мс" else com.vlesscardvpn.core.ServiceProbeStatus.label(profile?.telegram ?: true,p.tgOk,p.serviceNotes["telegram"])}$warp"
                else "Нет ответа через выбранный маршрут (${p.error}). " + if (st.mode == Mode.AUTO && st.autoHeal) "Ищу рабочий вариант сам…" else "Проверьте серверы или включите маскировку."
            // Module supervisor owns health aggregation; this service owns lifecycle/recovery.
            // Preserve the HTTPS measurement even if the separate DNS module fails.
            val moduleHealth=com.vlesscardvpn.health.LiveHealthCoordinator.assess(
                measuredBeforeDns,if(st.proxyOnly || !httpsReachable) null else dnsOk,
                requireDns=!st.proxyOnly,requireTelegram=profile?.telegram ?: false,requireYouTube=profile?.youtube ?: Tunnel.ytViaDpi,
                strictLatency=st.mode==Mode.AUTO && usedChain==null && !usedTorRoute && !com.vlesscardvpn.core.SlowRouteConsent.runtime(usedServers),blocked=chainExitRejected)
            if(profile!=null && (com.vlesscardvpn.core.AutoChecks.current!=profile || com.vlesscardvpn.core.AutoLatencyPolicy.MAX_MS!=configuredLimit)) return@launch
            val consentedProbe=if(com.vlesscardvpn.core.SlowRouteConsent.runtime(usedServers)) measuredBeforeDns.latencyConsented() else measuredBeforeDns
            val selectedVerdict=profile?.verdict(consentedProbe,profileLimit)
            val liveHealthy=if(profile==null) moduleHealth.ready else when {
                moduleHealth.ready==false || selectedVerdict==false -> false
                moduleHealth.ready==null || selectedVerdict==null -> null
                else -> true
            }
            if(serviceCheckKey()!=sampledServiceKey) return@launch
            if(profile!=null && com.vlesscardvpn.core.NetworkObservation.accepts(sampledUiNetwork,Net.observation(this@TunnelService)))
                com.vlesscardvpn.core.AutoCheckEvidence.publish(profile,configuredLimit,measuredBeforeDns,sampledUiNetwork,sampledUiRuntime)
            com.vlesscardvpn.core.ConnectionPassport.full(httpsReachable, if(st.proxyOnly || !httpsReachable) null else dnsOk, p.tgOk, p.ytOk)
            com.vlesscardvpn.core.ConnectionPassport.fullModules(moduleHealth)
            if(attributeServers && profile!=null && sampledServers.size==1) {
                val server=sampledServers.single()
                val mask=usedVariants.firstOrNull {it.first.id==server.id}?.second?.id ?: Store.state.value.state(server).maskFor(sampledNet)
                Store.setState(server.id) {old->com.vlesscardvpn.core.LiveRouteEvidence.commit(old,p,profile,sampledNet,mask,sampleStarted,System.currentTimeMillis())}
            }
            serviceLease.completed(sampledServiceKey,android.os.SystemClock.elapsedRealtime(),liveHealthy==true)
            if(recoveryAlert.recovered(liveHealthy==true)) recoveryNotice("Соединение восстановлено",false)
            Tunnel.status.value = cur.copy(check = text + (if(com.vlesscardvpn.core.SlowRouteConsent.runtime(usedServers)) " · повышенная задержка разрешена вами для этой сессии" else ""), checkOk = liveHealthy)
            if (attributeServers) runCatching { val stv = Store.state.value; com.vlesscardvpn.core.Brain.lived(sampledNet, sampledServers, { stv.state(it) }, p.works); com.vlesscardvpn.core.Brain.save(this@TunnelService) }
            Log.i("E2E", "check ok=${p.works} ms=${p.realMs} big=${p.bigOk} yt=${p.ytOk} tg=${p.tgOk} err=${p.error} warp=$warp dns=$dnsOk")
            if (p.works && dnsOk && !st.proxyOnly) confirmStability(p.realMs,sampledUiNetwork,sampledServiceKey)
            else { seriesJob?.cancel(); VpnSeries.live.value=null }
            if (attributeServers && liveHealthy == true && st.mode == Mode.AUTO) Actions.rememberNet(sampledNet)
            // «Умный YouTube» broke YouTube here (the bypass stopped working): back to the servers for YouTube
            if (p.realMs > 0 && p.ytOk == false && Tunnel.ytViaDpi) {
                val net = Net.key(this@TunnelService)
                Store.update { a -> a.copy(settings = a.settings.copy(ytDpi = a.settings.ytDpi + (net to false))) }
                scope.launch { lock.withLock { connect(soft = true, reason = SoftReason.YOUTUBE_REPAIR) } }
                return@launch
            }
            if((!p.works || chainExitRejected || p.tgOk==false || p.ytOk==false) && usedChain != null) {
                usedChain?.let {com.vlesscardvpn.core.AutoChainRunner.reject(it,sampledNet,android.os.SystemClock.elapsedRealtime(),
                    definiteFailure=!p.works || p.tgOk==false || p.ytOk==false)}
                chainChoice=chainReserves.take(st,sampledNet,chainEpoch.get(),android.os.SystemClock.elapsedRealtime(),usedChain?.chain?.id)
                usedChain=null; chainScanAfter=if(chainChoice == null) android.os.SystemClock.elapsedRealtime()+120_000 else 0L
                scope.launch { lock.withLock { connect(soft = true, reason = SoftReason.CHAIN_REPAIR) } }
                return@launch
            }
            // HTTPS success must not suppress recovery of a broken native service.
            if (p.works && st.mode == Mode.AUTO && p.tgOk == false && usedChain == null && !st.torAll &&
                !(st.torRouting && "telegram" in st.services)) {
                watchdog()
                repairTelegramRoute()
                return@launch
            }
            // A failed quality series is not a dead connection. Keep its strict FAIL
            // verdict, but confirm it on the same route before disruptive recovery.
            val qualityOnly=profile!=null && com.vlesscardvpn.core.RequiredServiceRecovery.qualityOnly(profile,p)
            if (!qualityOnly) { stabilityConfirmation.clear(); qualityVerifyJob?.cancel(); qualityVerifyJob=null }
            if (p.works && profile!=null && st.autoHeal && usedChain==null && !usedTorRoute &&
                com.vlesscardvpn.core.RequiredServiceRecovery.failed(profile,p)) {
                val callActive=com.vlesscardvpn.core.PhonePower.isVoiceCallActive(this@TunnelService)
                val now=android.os.SystemClock.elapsedRealtime()
                val remaining=if(qualityOnly) stabilityConfirmation.remaining(sampledServiceKey,now) else 0L
                if (qualityOnly && (remaining>0L || callActive)) {
                    if (BuildConfig.DEBUG) Log.i("E2E", "stability recovery=deferred")
                    scheduleQualityRecheck(sampledServiceKey,maxOf(remaining,if(callActive) 30_000L else 0L))
                } else if (!callActive) {
                    if (qualityOnly) stabilityConfirmation.attempted(now)
                    if (BuildConfig.DEBUG) {
                        val stabilityReason = p.serviceNotes["stability"].takeIf { it in setOf("STABILITY_RESPONSE_FAILED", "STABILITY_SPREAD", "STABILITY_LATENCY", "STABILITY_INCOMPLETE") } ?: "OTHER"
                        Log.i("E2E", "recovery request=required_service telegram=${profile.telegram && p.tgOk==false} stability=${profile.stability && p.stableOk==false} voice=${profile.voice && p.callsOk==false} discord=${profile.discord && p.discordOk==false} youtube=${profile.youtube && p.ytOk==false} instagram=${profile.instagram && p.instagramOk==false} stability_reason=$stabilityReason")
                    }
                    recoverServerRoute()
                    return@launch
                }
            }
            if (!p.works && lastSoft && Store.state.value.settings.autoHeal) {
                // a fresh Xray sometimes needs a moment: look again in 3 s before rebuilding the whole VPN
                // (every rebuild makes browsers show «нет сети» for a second — it must not happen by mistake)
                delay(3000)
                if (Tester.probeSocks(port, st.testUrl, big = false, youtube = false, attempts = 2).realMs > 0) { lastSoft = false; verifySoon(0); return@launch }
                if (!Actions.online()) { heal(); return@launch }
                // after an internal reconnect (network change, switching servers) the internet didn't come back: do what the
                // big button does (stop + start, the TUN rebuilt) before the longer healing — once per network change
                val now = android.os.SystemClock.elapsedRealtime()
                if (com.vlesscardvpn.core.RestartCooldown.recentNetwork(now, netChangedAt) && !netHardDone) { netHardDone = true; hardRestart("новая сеть, а интернет не пошёл", force = true); return@launch }
                if (com.vlesscardvpn.core.RestartCooldown.hardDue(now, lastHard)) { hardRestart("после переподключения интернет не пошёл"); return@launch }
            }
            if (p.works) { healStep = 0; dpiHeals = 0; connectFails = 0; scheduleOptimize(60_000); if(st.mode!=Mode.AUTO) com.vlesscardvpn.core.AppWatch.start(this@TunnelService, reconnect = { scope.launch { lock.withLock { connect(soft = true, reason = SoftReason.APP_REPAIR) } } }, maintenanceReconnect = { scheduleMaintenanceReconnect() }, connectedAt = { connectedElapsed }); watchdog(); standbyScout(); coverTraffic(); torLoop(); serviceRoutes(); if(st.mode!=Mode.AUTO) autoChainScout() } else { heal(); watchdog() } // the detector outlives a failed check
        }
    }

    /** Keep the working TUN while probing isolated alternatives. This, not a detached
     * policy object, applies the measured winner to the next live Xray config. */
    private fun autoChainScout() {
        if(chainJob?.isActive == true || !com.vlesscardvpn.core.AutoChainLivePolicy.enabled(Store.state.value.settings)) return
        chainJob=scope.launch(Dispatchers.IO) {
            delay(2_000)
            while(isActive && Tunnel.status.value.state == Tunnel.State.CONNECTED) {
                val settings=Store.state.value.settings
                if(!com.vlesscardvpn.core.AutoChainLivePolicy.enabled(settings)) return@launch
                if(com.vlesscardvpn.core.SessionHold.active()) {delay(5000);continue}
                // 1.2.250: while the phone sleeps this scout skips the pass entirely anyway, so the sleep
                // wait stretches 30 s -> 120 s (a CPU wake every 30 s all night bought nothing); the awake
                // wait and cadence are unchanged, and on wake the next scan runs within the current wait.
                val asleepNow = asleep()
                if (asleepNow) {delay(120_000);continue}
                if(android.os.SystemClock.elapsedRealtime()<chainScanAfter || com.vlesscardvpn.core.GameSession.active() ||
                    !com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService).let {it.allowLight && !it.deferTraffic} ||
                    healJob?.isActive==true || Actions.deepPending) {delay(30_000);continue}
                if(settings.protectActiveTraffic && userActive()) {delay(30_000);continue}
                var changed=false
                try { lock.withLock {
                    chainMeasuring=true
                    val observedCore=core ?: return@withLock
                    val net=Net.key(this@TunnelService)
                    val handle=Net.underlying(this@TunnelService)?.toString()
                    val epoch=chainEpoch.get()
                    val settingsKey=com.vlesscardvpn.core.AutoChainRunner.settingsKey(settings)
                    fun generation():Long = if(!com.vlesscardvpn.core.SessionHold.active() && core===observedCore && Net.key(this@TunnelService)==net &&
                        Net.underlying(this@TunnelService)?.toString()==handle &&
                        com.vlesscardvpn.core.AutoChainRunner.settingsKey(Store.state.value.settings)==settingsKey) chainEpoch.get() else Long.MIN_VALUE
                    val set=dpi ?: return@withLock
                    kotlinx.coroutines.withTimeoutOrNull(2500) {set.warmCurrent(settings,net,BuildConfig.DEBUG)}
                    var torReady=false
                    if(settings.torAuto && com.vlesscardvpn.tor.TorCard.ownsRunningEmbedded()) {
                        torReady=kotlinx.coroutines.withTimeoutOrNull(1500) {
                            com.vlesscardvpn.core.CancellableProbe.run {bind ->
                                com.vlesscardvpn.tor.TorCard.controlEndpoints(this@TunnelService).any { endpoint ->
                                    val control=com.vlesscardvpn.tor.TorControl("127.0.0.1",endpoint.port,600)
                                    bind {control.close()}
                                    try {control.connect(endpoint.cookieHex);control.circuitEstablished()}catch(_:java.io.IOException){false}finally{control.close()}
                                }
                            }
                        } ?: false
                    }
                    val pool=ArrayList<com.vlesscardvpn.core.AutoChainRunner.Choice>()
                    val pairs=(usedVariants+Store.state.value.let {a -> a.servers.filter {a.state(it).works && com.vlesscardvpn.core.AutoEligibility.allowed(it)}
                        .take(2).map {it to Masks.byId(a.state(it).maskFor(net))}}).distinctBy {it.first.id}.take(2)
                    fun add(server:com.vlesscardvpn.model.Server?,mask:com.vlesscardvpn.xray.Mask?,layout:com.vlesscardvpn.core.AutoChainSelection.Layout,strategy:String="") {
                        val st=if(strategy==Masks.CURRENT_DPI)set.current else DpiStrategies.byId(strategy,settings)
                        val identity=st?.let {it.toString()+"|"+settings.byeDpiSni}.orEmpty()
                        pool.add(com.vlesscardvpn.core.AutoChainRunner.choice(server,mask,layout,settings,identity,strategy))
                    }
                    val current=usedChain ?: pairs.firstOrNull()?.let {(server,mask) ->
                        val st=if(mask?.dpi==Masks.CURRENT_DPI)set.current else mask?.dpi?.let {DpiStrategies.byId(it,settings)}
                        com.vlesscardvpn.core.AutoChainRunner.choice(server,mask,if(mask?.viaByeDpi==true) com.vlesscardvpn.core.AutoChainSelection.Layout.DPI_SERVER else com.vlesscardvpn.core.AutoChainSelection.Layout.SERVER,
                            settings,st?.let {it.toString()+"|"+settings.byeDpiSni}.orEmpty(),mask?.dpi.orEmpty())
                    }
                    current?.let(pool::add)
                    if(torReady) {
                        // Reserve a Tor challenger early, not behind six timed-out native trials.
                        pairs.firstOrNull {it.first.isTcpBased}?.let {(server,mask) -> add(server,mask,com.vlesscardvpn.core.AutoChainSelection.Layout.TOR_SERVER)}
                        add(null,null,com.vlesscardvpn.core.AutoChainSelection.Layout.TOR)
                    }
                    pairs.forEach {(server,mask) ->
                        if(server.isTcpBased && server.protocol in setOf("vless","vmess","trojan","shadowsocks","socks")) {
                            add(server,mask,com.vlesscardvpn.core.AutoChainSelection.Layout.SERVER)
                            if(set.currentPort!=null)add(server,mask,com.vlesscardvpn.core.AutoChainSelection.Layout.DPI_SERVER,Masks.CURRENT_DPI)
                        }
                    }
                    if(generation()!=epoch)return@withLock
                    val winner=com.vlesscardvpn.core.AutoChainRunner.compare(pool,settings,net,epoch,::generation,android.os.SystemClock::elapsedRealtime,
                        current?.chain?.id,set.currentPort,set.ports.toMap(),torReady,onMeasured={ measured ->
                            if(generation()==epoch) chainReserves.record(measured,settings,net,epoch,android.os.SystemClock.elapsedRealtime(),current?.chain?.id)
                        },onRejected={ rejected -> if(generation()==epoch) chainReserves.discard(rejected.chain.id) })
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if(winner!=null && generation()==epoch && Tunnel.status.value.state==Tunnel.State.CONNECTED) {
                        chainChoice=winner;changed=true
                        Log.i("E2E","auto-chain selected=${winner.choice.chain.layout} data=${winner.sample.data} tg=${winner.sample.telegram} yt=${winner.sample.youtube}")
                    }
                }
                } catch(e: kotlinx.coroutines.CancellationException) {throw e}
                  catch(e: Exception) {Log.i("E2E","auto-chain probe skipped: ${e.javaClass.simpleName}")}
                  finally {chainMeasuring=false}
                if(changed) {
                    // A separate job performs the soft switch: teardown cancels the scout itself.
                    scope.launch {lock.withLock {
                        if(chainChoice?.let {com.vlesscardvpn.core.AutoChainRunner.fresh(it,Store.state.value.settings,Net.key(this@TunnelService),chainEpoch.get(),android.os.SystemClock.elapsedRealtime())}==true &&
                            Tunnel.status.value.state==Tunnel.State.CONNECTED) connect(soft = true, reason = SoftReason.CHAIN_SCOUT)
                    }}
                    return@launch
                }
                delay(120_000)
            }
        }
    }

    private var torCountryJob: Job? = null
    private fun clearTorCountry() {
        torCountryJob?.cancel();torCountryJob=null
        com.vlesscardvpn.core.TorExitStatus.clear()
    }
    private fun observeTorCountry() {
        if(torCountryJob?.isActive==true) return
        val ticket=com.vlesscardvpn.core.TorExitStatus.begin()
        torCountryJob=scope.launch(Dispatchers.IO) {
            try {
                while(Tunnel.status.value.state==Tunnel.State.CONNECTED) {
                    val observation=Net.observation(this@TunnelService)
                    val result=if(com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService).allowLight)
                        com.vlesscardvpn.tor.TorProbes.exitInfo() else null
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    com.vlesscardvpn.core.TorExitStatus.publish(ticket,
                        if(Net.matches(this@TunnelService,observation)) result?.second else null)
                    // 1.2.222: while the phone sleeps the exit-info monitor stretches to 5 min; the awake 60 s cadence is unchanged.
                    delay(if (asleep()) 300_000L else 60_000L)
                }
            } finally { com.vlesscardvpn.core.TorExitStatus.publish(ticket,null) }
        }
    }
    /** Restarts of one Tor session (a stalled start, a route lost after DONE) share one bounded budget. */
    @Volatile private var torHealth = com.vlesscardvpn.tor.TorBridgeHealth()
    /** The core whose upstream listeners the running daemon last (re)connected through. */
    @Volatile private var torUpstreamCore: XrayCore.Instance? = null

    /**
     * Start progress of Tor for Home and the route check (GETINFO status/bootstrap-phase once a second), then the
     * route itself while connected ([superviseTor]). A stalled start or a lost route takes other bridges — a fresh
     * source list when one is due, otherwise untried ones from the saved catalog — within the shared restart budget.
     * [kickFirst]: a reused daemon whose upstream core was just restarted reconnects at once instead of waiting for
     * dead sockets to time out. There is never a direct fallback: the route stays Tor.
     */
    private suspend fun watchTorBootstrap(startTicket: Long, bridge: String, startedLines: List<String>, kickFirst: Boolean = false) {
        var ticket = startTicket
        var began = android.os.SystemClock.elapsedRealtime()
        var lines = startedLines
        var watch = com.vlesscardvpn.tor.TorBootstrap.Watch(bridges = startedLines.size)
        var stallHandled = false
        var restarted = false
        var pendingKick = kickFirst
        var control: com.vlesscardvpn.tor.TorControl? = null
        fun reachable(): com.vlesscardvpn.tor.TorControl? = com.vlesscardvpn.tor.TorCard.controlEndpoints(this@TunnelService).firstNotNullOfOrNull { e ->
            val candidate = com.vlesscardvpn.tor.TorControl("127.0.0.1", e.port, 1500)
            try { candidate.connect(e.cookieHex); candidate } catch (_: Exception) { candidate.close(); null }
        }
        fun kick(why: String) {
            val c = control ?: reachable().also { control = it } ?: return
            try { c.kickNetwork(); runCatching { c.signalActive() }; Log.i("TOR", "network kick: $why") }
            catch (_: java.io.IOException) { c.close(); control = null }
        }
        suspend fun restart(fresh: List<String>): Boolean {
            control?.close(); control = null
            // The old daemon gets one second to exit; a slow exit is retried once instead of leaving no Tor.
            for (attempt in 0..1) {
                try {
                    com.vlesscardvpn.tor.TorCard.ensureStarted(this@TunnelService, bridge, bridgeLines = fresh)
                    torUpstreamCore = core
                    com.vlesscardvpn.tor.TorBridgeUpdates.resetHealth()
                    return true
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w("TOR", "Tor restart failed (attempt ${attempt + 1})")
                    if (attempt == 0) delay(2_000L)
                }
            }
            return false
        }
        try {
            while (Tunnel.status.value.state == Tunnel.State.CONNECTED) {
                if (pendingKick && com.vlesscardvpn.tor.TorCard.ownsRunningEmbedded()) { pendingKick = false; kick("upstream core restarted") }
                val phase = try {
                    (control ?: reachable().also { control = it })?.bootstrap()
                } catch (_: java.io.IOException) { control?.close(); control = null; null }
                // Bytes still arriving (a slow consensus download) are progress too, not a reason to swap bridges.
                val verdict = watch.observe(phase, android.os.SystemClock.elapsedRealtime(), control?.trafficRead())
                val expired = android.os.SystemClock.elapsedRealtime() - began >= com.vlesscardvpn.tor.TorBootstrap.WATCH_MAX_MS
                if (verdict == com.vlesscardvpn.tor.TorBootstrap.Verdict.DONE || expired) {
                    if (verdict == com.vlesscardvpn.tor.TorBootstrap.Verdict.DONE) {
                        com.vlesscardvpn.core.TorBootstrapStatus.publish(ticket, phase, stalled = false)
                        torHealth.recovered()
                        // Tor's own verdict per bridge: the next rotation keeps these and skips the dead ones.
                        com.vlesscardvpn.tor.TorBridgeUpdates.noteHealth(this@TunnelService, bridge, lines, control?.entryGuards())
                        // The circuit exists now: confirm the route at once instead of waiting for the next watchdog pass.
                        if (Tunnel.status.value.checkOk != true) verifySoon(0)
                    }
                    control?.close(); control = null
                    val fresh = superviseTor(bridge, lines, ::reachable) ?: return
                    if (!restart(fresh)) return
                    Log.i("TOR", "lost route: restarted with other bridges")
                    lines = fresh; watch = com.vlesscardvpn.tor.TorBootstrap.Watch(bridges = fresh.size); stallHandled = false; restarted = true
                    began = android.os.SystemClock.elapsedRealtime()
                    ticket = com.vlesscardvpn.core.TorBootstrapStatus.begin(bridge)
                    com.vlesscardvpn.core.TorBootstrapStatus.publish(ticket, null, false, com.vlesscardvpn.core.TorBootstrapStatus.Hint.RESTARTED)
                    delay(1_000L)
                    continue
                }
                val stalled = verdict == com.vlesscardvpn.tor.TorBootstrap.Verdict.STALLED
                // Progress after a kick re-arms the stall handling: a later stall is a new one (restarts stay budgeted).
                if (!stalled) stallHandled = false
                if (stalled && !stallHandled && com.vlesscardvpn.tor.TorCard.ownsRunningEmbedded()) {
                    stallHandled = true
                    if (torHealth.canRestart(android.os.SystemClock.elapsedRealtime())) {
                        com.vlesscardvpn.core.TorBootstrapStatus.publish(ticket, phase, true, com.vlesscardvpn.core.TorBootstrapStatus.Hint.REFRESHING)
                        val fresh = com.vlesscardvpn.tor.TorBridgeUpdates.replacementFor(this@TunnelService, bridge, lines, control?.entryGuards())
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (fresh != null && Store.state.value.settings.torBridge == bridge && Tunnel.status.value.state == Tunnel.State.CONNECTED &&
                            torHealth.allowRestart(android.os.SystemClock.elapsedRealtime()) && restart(fresh)) {
                            Log.i("TOR", "stalled start: restarted with other bridges")
                            lines = fresh; watch = com.vlesscardvpn.tor.TorBootstrap.Watch(bridges = fresh.size); stallHandled = false; restarted = true
                            began = android.os.SystemClock.elapsedRealtime()
                            com.vlesscardvpn.core.TorBootstrapStatus.publish(ticket, null, false, com.vlesscardvpn.core.TorBootstrapStatus.Hint.RESTARTED)
                            delay(1_000L)
                            continue
                        }
                    }
                    // Nothing different to take, or the budget is spent: the daemon's own connections start over once.
                    kick("stalled start")
                }
                com.vlesscardvpn.core.TorBootstrapStatus.publish(ticket, phase, stalled, when {
                    stalled -> com.vlesscardvpn.core.TorBootstrapStatus.Hint.TRY_OTHER
                    restarted -> com.vlesscardvpn.core.TorBootstrapStatus.Hint.RESTARTED
                    else -> com.vlesscardvpn.core.TorBootstrapStatus.Hint.NONE
                })
                delay(1_000L)
            }
        } finally { control?.close() }
    }

    /**
     * After the start: Tor's circuit and liveness flags every [com.vlesscardvpn.tor.TorBridgeHealth.POLL_MS] (one loopback
     * exchange; slower while the phone saves power). A suspected loss is confirmed by one real request through Tor
     * before anything happens: first a network kick, then other bridges within the restart budget.
     * Returns the lines to restart with, or null when the session ends or the daemon is not this app's.
     */
    private suspend fun superviseTor(bridge: String, lines: List<String>, reachable: () -> com.vlesscardvpn.tor.TorControl?): List<String>? {
        var control: com.vlesscardvpn.tor.TorControl? = null
        var noted: Map<String, String>? = null
        fun kick(why: String) {
            val c = control ?: reachable().also { control = it } ?: return
            try { c.kickNetwork(); runCatching { c.signalActive() }; Log.i("TOR", "network kick: $why") }
            catch (_: java.io.IOException) { c.close(); control = null }
        }
        try {
            while (Tunnel.status.value.state == Tunnel.State.CONNECTED) {
                val light = com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService).allowLight
                // 1.2.236: while the phone sleeps the bridge-health poll stretches; the awake
                // 10/30 s cadence is unchanged. The loss clock (LOST_MS 30 s) runs on real time, so a
                // lost bridge still escalates after one stretched poll instead of waking the CPU every 10-30 s.
                // 1.2.243: the sleep poll goes 60 s -> 120 s (1 CPU wakeup a minute down to 1 per 2 min);
                // a dead tunnel is caught by the general recovery path either way, and the wake poll is unchanged.
                // 1.2.270: the sleep poll stretches 120 s -> 240 s (1 CPU wakeup per 2 min down to 1 per 4 min);
                // bridge death during sleep is caught by the general recovery path on wake within one poll,
                // and the awake 10/30 s cadence is unchanged.
                delay(if (asleep()) 240_000L else if (light) com.vlesscardvpn.tor.TorBridgeHealth.POLL_MS else com.vlesscardvpn.tor.TorBridgeHealth.IDLE_POLL_MS)
                if (Tunnel.status.value.state != Tunnel.State.CONNECTED || !com.vlesscardvpn.tor.TorCard.ownsRunningEmbedded()) return null
                if (Store.state.value.settings.torBridge != bridge) return null
                val c = control ?: reachable().also { control = it }
                val healthy = c?.let {
                    try {
                        // An interrupted kick must never leave the daemon offline.
                        if (it.ensureNetworkEnabled()) Log.i("TOR", "network was left disabled; enabled again")
                        val circuit = it.circuitState()
                        if (circuit == null) { it.close(); control = null; null }
                        else com.vlesscardvpn.tor.TorBridgeHealth.state(circuit, it.networkLive())
                    } catch (_: java.io.IOException) { it.close(); control = null; null }
                }
                if (healthy == true) c?.entryGuards()?.takeIf { it != noted }?.let { guards ->
                    noted = guards; com.vlesscardvpn.tor.TorBridgeUpdates.noteHealth(this@TunnelService, bridge, lines, guards)
                }
                val action = torHealth.observe(healthy, Net.underlying(this@TunnelService) != null, android.os.SystemClock.elapsedRealtime())
                if (action == com.vlesscardvpn.tor.TorBridgeHealth.Action.NONE) continue
                // Tor's flags lag behind and an idle daemon has no circuit to show: one real request decides.
                if (com.vlesscardvpn.tor.TorProbes.reachable()) { torHealth.recovered(); continue }
                if (Tunnel.status.value.state != Tunnel.State.CONNECTED) return null
                if (action == com.vlesscardvpn.tor.TorBridgeHealth.Action.KICK ||
                    !torHealth.canRestart(android.os.SystemClock.elapsedRealtime())) { kick("route lost"); continue }
                val guards = (control ?: reachable().also { control = it })?.entryGuards()
                val fresh = com.vlesscardvpn.tor.TorBridgeUpdates.replacementFor(this@TunnelService, bridge, lines, guards)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (fresh == null || Store.state.value.settings.torBridge != bridge ||
                    !torHealth.allowRestart(android.os.SystemClock.elapsedRealtime())) { kick("route lost, nothing new to take"); continue }
                return fresh
            }
            return null
        } finally { control?.close() }
    }

    private var torJob: Job? = null
    private var torBridgeRefreshJob: Job? = null
    /**
     * Tor exit rotator, absorbed from tor-rotator-vless (docs/tor-rotator-absorption.md).
     * Opt-in via settings.torRotation. Rotates the exit node of a locally started Tor
     * (embedded libTor.so, or Termux SocksPort/ControlPort — see tor/TorCard).
     *
     * Self-healing: the embedded daemon can be killed by the system mid-session — the loop
     * watches the SOCKS port and restarts it; a dropped control socket is re-armed on the
     * next tick instead of idling the rotator until reconnect. In torRouting-only mode
     * (no rotation) a light watchdog keeps the daemon alive the same way.
     */
    private fun torLoop() {
        if (torJob?.isActive == true) return
        val st = com.vlesscardvpn.tor.TorNetworkRecommendations.apply(Store.state.value.settings, Net.family(Net.key(this)))
        if (!st.torRotation && !st.torRouting && !st.torAll && !(st.mode==Mode.AUTO && st.autoChainSearch && st.torAuto)) return
        torJob = scope.launch(Dispatchers.IO) {
            // Embedded daemon (no Termux needed); Termux instance wins when its cookie is readable.
            try {
                // Cached/user bridges start immediately. With no list, try the bundled obfs4 bridges first;
                // the regular refresh below runs in the background and never replaces a working daemon.
                // WebTunnel has no bundled bridges, so it still needs the consented source fetch.
                if (st.torBridge != "none" && com.vlesscardvpn.tor.TorBridgeUpdates.enabled(this@TunnelService) &&
                    runCatching { com.vlesscardvpn.tor.TorBridgeCatalog.selected(st.torBridgeLines, st.torBridge) }.isFailure) {
                    val bundled = com.vlesscardvpn.tor.TorBridgeUpdates.adoptBuiltins(this@TunnelService, st.torBridge)
                    if (bundled == null && runCatching {
                        com.vlesscardvpn.tor.TorBridgeCatalog.selected(Store.state.value.settings.torBridgeLines, st.torBridge)
                    }.isFailure) com.vlesscardvpn.tor.TorBridgeUpdates.refresh(this@TunnelService)
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val active = Store.state.value.settings
                if (active.torBridge != st.torBridge || (!active.torRotation && !active.torRouting && !active.torAll && !(active.mode==Mode.AUTO && active.autoChainSearch && active.torAuto))) return@launch
                // Still nothing usable after asking the source: Tor Project's built-in bridges instead of no Tor at all.
                val startedLines = runCatching { com.vlesscardvpn.tor.TorBridgeCatalog.selected(active.torBridgeLines, active.torBridge) }.getOrNull()
                    ?: com.vlesscardvpn.tor.TorBridgeUpdates.adoptBuiltins(this@TunnelService, active.torBridge)
                    ?: com.vlesscardvpn.tor.TorBridgeCatalog.selected(Store.state.value.settings.torBridgeLines, active.torBridge)
                val started = com.vlesscardvpn.tor.TorCard.ensureStarted(this@TunnelService, active.torBridge, bridgeLines = startedLines,
                    exitCountry = if (active.torExitCountries.isBlank()) active.torExit else "")
                // A reused daemon still holds connections through the previous core's upstream listeners.
                val upstreamChanged = started == null && torUpstreamCore !== core
                if (started != null) { torHealth = com.vlesscardvpn.tor.TorBridgeHealth(); com.vlesscardvpn.tor.TorBridgeUpdates.resetHealth() }
                torUpstreamCore = core
                val bootTicket = com.vlesscardvpn.core.TorBootstrapStatus.begin(active.torBridge)
                launch { watchTorBootstrap(bootTicket, active.torBridge, startedLines, kickFirst = upstreamChanged) }
                observeTorCountry()
                if (torBridgeRefreshJob?.isActive != true) {
                    torBridgeRefreshJob = scope.launch(Dispatchers.IO) {
                        while (true) {
                            val current = Store.state.value.settings
                            if (!current.torRotation && !current.torRouting && !current.torAll && !(current.mode==Mode.AUTO && current.autoChainSearch && current.torAuto)) break
                            // 1.2.245: a sleeping phone skips the bridge-list refresh entirely and waits 60 min
                            // (the 15-min refresh woke the radio and CPU four times an hour around the clock;
                            // the lists are fetched on the first awake cycle after waking, so nothing is lost).
                            if (asleep()) { delay(60 * 60_000L); continue }
                            com.vlesscardvpn.tor.TorBridgeUpdates.refresh(this@TunnelService)
                            delay(com.vlesscardvpn.tor.TorBridgeRefreshPolicy.RETRY_MS)
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w("TOR", "Tor startup failed; no direct fallback for Tor routes")
                return@launch
            }
            // A new daemon creates its cookie asynchronously. Do not permanently abandon rotation
            // because the first read raced startup. Delay is cancellable and the wait is bounded.
            val endpoint = kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                var found: com.vlesscardvpn.tor.TorCard.ControlEndpoint? = null
                while (found == null) {
                    for (candidate in com.vlesscardvpn.tor.TorCard.controlEndpoints(this@TunnelService)) {
                        val control = com.vlesscardvpn.tor.TorControl("127.0.0.1", candidate.port, 600)
                        try {
                            control.connect(candidate.cookieHex)
                            found = candidate
                            break
                        } catch (_: Exception) {
                        } finally { control.close() }
                    }
                    // 1.2.233: asleep the discovery wait polls 2 s instead of 500 ms (awake unchanged).
                    // 1.2.274: the asleep discovery wait stretches 2 s -> 10 s — the wait is bounded by a
                    // 30 s timeout, so a sleeping phone is polled at most 3 times instead of 15; a new
                    // daemon's cookie appears asynchronously and the first awake poll catches it anyway.
                    if (found == null) delay(if (asleep()) 10_000L else 500)
                }
                found
            }
            if (endpoint == null) { Log.i("TOR", "control endpoint unavailable; rotator idle"); return@launch }
            if (!st.torRotation) {
                // torRouting only: no rotator, but the SOCKS port must stay up for the whole session.
                while (Tunnel.status.value.state == Tunnel.State.CONNECTED && Store.state.value.settings.torRouting) {
                    // 1.2.222: the port-keeper's wake-ups stretch to 5 min while the phone sleeps; awake stays 60 s.
                    delay(if (asleep()) 300_000L else 60_000L)
                    if (!com.vlesscardvpn.tor.TorCard.portUp()) {
                        runCatching { com.vlesscardvpn.tor.TorCard.stopEmbedded() }
                        val cur = Store.state.value.settings
                        runCatching { com.vlesscardvpn.tor.TorCard.ensureStarted(this@TunnelService, cur.torBridge, bridgeLines = runCatching { com.vlesscardvpn.tor.TorBridgeCatalog.selected(cur.torBridgeLines, cur.torBridge) }.getOrDefault(emptyList()), exitCountry = if (cur.torExitCountries.isBlank()) cur.torExit else "") }
                    }
                }
                return@launch
            }
            // One policy for the whole session: a control reconnect (daemon restarted with fresh bridges, socket
            // dropped) keeps the measured exit history instead of starting the rotation brain from scratch.
            val rotation = com.vlesscardvpn.tor.TorConnectionPolicy.rotation(st, android.os.SystemClock::elapsedRealtime)
            fun rotatorFor(e: com.vlesscardvpn.tor.TorCard.ControlEndpoint) = com.vlesscardvpn.tor.TorRotator(
                com.vlesscardvpn.tor.TorControl("127.0.0.1", e.port),
                rotation = rotation,
                countries = com.vlesscardvpn.tor.TorCountryPolicy.parse(st.torExitCountries).map {it.lowercase()},
                cookieHex = e.cookieHex,
                clearInheritedCountries = st.torExitCountries.isBlank(),
            )
            var rotator = rotatorFor(endpoint)
            var lastReconnect = 0L
            try {
                val ready = kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                    // 1.2.229: the control-connection retry polls every 200 ms awake; while the phone
                    // sleeps it stretches to 1 s so the bootstrap wait does not wake doze 5x/s.
                    // 1.2.264: asleep the bootstrap wait stretches 1 s -> 5 s — a sleeping phone is not
                    // woken to poll an unchanged control socket six times a minute; on wake the first
                    // poll catches the ready socket, the awake 200 ms cadence is unchanged.
                    while (!rotator.connect()) delay(if (asleep()) 5_000L else 200)
                    true
                } == true
                if (!ready) { Log.i("TOR", "control connection unavailable; rotator idle"); return@launch }
                var lastMeasure = 0L
                while (true) {
                    // 1.2.220: while the phone sleeps the rotator's tick stretches and skips its
                    // per-second system refresh and self-heal pass (the control socket and measured exit
                    // history survive doze; a wake resumes the 1 s cadence at once), so a sleeping phone
                    // is not woken by this loop every second.
                    // 1.2.241: the sleep tick goes 15 s -> 30 s (4 wakeups a minute down to 2); the asleep
                    // tick only refreshes the online flag, rotation work still resumes on wake.
                    // 1.2.256: the sleep tick goes 30 s -> 60 s (2 CPU wakeups a minute down to 1);
                    // the awake 1 s cadence and wake-time rotation are untouched.
                    // 1.2.273: the sleep tick goes 60 s -> 120 s (1 CPU wakeup a minute down to 1 per
                    // 2 min); asleep it only refreshes the online flag, so nothing sleeps worse and
                    // rotation work still resumes on wake at the 1 s cadence.
                    val torAsleep = asleep()
                    if (torAsleep) delay(120_000L) else delay(1_000L)
                    if (Tunnel.status.value.state != Tunnel.State.CONNECTED || !Store.state.value.settings.torRotation) break
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    val online = Net.underlying(this@TunnelService) != null
                    rotator.setOnline(online)
                    if (!online) continue
                    if (torAsleep) continue
                    val power = com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService)
                    // Metered/mobile is not an exclusion for this small, user-enabled control loop.
                    if (!power.allowLight) continue
                    // self-healing: the daemon may have been killed (OOM, system) — bring it back;
                    // the next needsReconnect pass re-arms the control socket with the fresh endpoint.
                    if (!com.vlesscardvpn.tor.TorCard.portUp()) {
                        runCatching { com.vlesscardvpn.tor.TorCard.stopEmbedded() }
                        val cur = Store.state.value.settings
                        runCatching { com.vlesscardvpn.tor.TorCard.ensureStarted(this@TunnelService, cur.torBridge, bridgeLines = runCatching { com.vlesscardvpn.tor.TorBridgeCatalog.selected(cur.torBridgeLines, cur.torBridge) }.getOrDefault(emptyList()), exitCountry = if (cur.torExitCountries.isBlank()) cur.torExit else "") }
                    }
                    if (rotator.needsReconnect) {
                        if (nowMs - lastReconnect < com.vlesscardvpn.tor.TorRotator.RECONNECT_MS) continue
                        lastReconnect = nowMs
                        runCatching { rotator.close() }
                        // A restarted daemon writes a new cookie: read the endpoint again.
                        val fresh = com.vlesscardvpn.tor.TorCard.controlEndpoints(this@TunnelService).firstOrNull { it.port == endpoint.port }
                            ?: com.vlesscardvpn.tor.TorCard.controlEndpoints(this@TunnelService).firstOrNull() ?: continue
                        rotator = rotatorFor(fresh)
                        if (!rotator.connect()) continue
                        Log.i("TOR", "rotator reconnected")
                    }
                    // tor-rotator algorithm: measure the real exit through the tunnel (Cloudflare trace, loc=)
                    // and feed the policy — the history learns which countries are actually fast right now.
                    if (nowMs - lastMeasure >= 30_000L) {
                        lastMeasure = nowMs
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            com.vlesscardvpn.tor.TorProbes.exitInfo(com.vlesscardvpn.tor.TorCard.DEFAULT_SOCKS_PORT)
                        }?.let { (ms, cc) -> rotator.recordExit(ms, cc) }
                    }
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if(rotator.tick(android.os.SystemClock.elapsedRealtime())) { clearTorCountry();observeTorCountry();chainReserves.clear();chainEpoch.incrementAndGet();chainChoice=null }
                }
            } catch (e: Exception) {
                Log.i("TOR", "rotator stopped: ${e.message}")
            } finally { runCatching { rotator.close() } }
        }
    }

    private var coverJob: Job? = null
    /** «Фон обычного пользователя»: an ordinary Russian site directly every 40 s…3 min while connected (core/Disguise). */
    private fun coverTraffic() {
        if (coverJob?.isActive == true || !Store.state.value.settings.coverTraffic) return
        coverJob = scope.launch {
            while (true) {
                // 1.2.217: a sleeping phone skips cover requests (a person asleep does not browse, so the
                // quiet screen both looks more natural and burns no radio/CPU) and checks again 4× later.
                val sleeping = asleep()
                delay(com.vlesscardvpn.core.Disguise.nextDelaySec() * (if (sleeping) 4 else 1) * 1000L)
                if (Tunnel.status.value.state != Tunnel.State.CONNECTED || !Store.state.value.settings.coverTraffic) break
                if (sleeping) continue
                if (com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService).allowed) com.vlesscardvpn.core.Disguise.cover()
            }
        }
    }

    private var serviceJob: Job? = null
    private fun serviceRoutes() {
        if(usedChain != null) return
        if (Store.state.value.settings.torAll || serviceJob?.isActive == true) return
        serviceJob = scope.launch {
            delay(15000)
            var pending = false
            while (Tunnel.status.value.state == Tunnel.State.CONNECTED) {
                // 1.2.218: while the phone sleeps this maintenance loop skips the pass entirely and waits
                // 120 s (4× fewer wakeups for the battery); the awake pass and cadence are unchanged.
                val sleeping = asleep()
                if (!sleeping) {
                    val p = com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService)
                    if (p.allowLight && !p.deferTraffic && !Actions.progress.value.running) {
                        pending = runCatching { Store.busy { Actions.checkServiceRoutes() } }.getOrDefault(false) || pending
                        if (pending && (!Store.state.value.settings.protectActiveTraffic || !userActive())) {
                            pending = false
                            scope.launch { lock.withLock { connect(soft = true, reason = SoftReason.SERVICE_ROUTES) } }
                            break
                        }
                    }
                }
                delay(if (sleeping) 120_000L else 30_000L)
            }
        }
    }

    private var optJob: kotlinx.coroutines.Job? = null
    /**
     * Background speed-up while connected. Adaptive: first pass 2 min after a good check; after a switch the next
     * one comes in 5 min (confirm the new choice), and while nothing changes the interval grows 10 → 20 → 30 min,
     * so a stable connection is left alone and the battery is spared. A network change restarts the cycle.
     */
    /**
     * «Прогрев»: right after the tunnel works, the names apps open first (YouTube and its video servers, Google,
     * Telegram, Instagram…) are resolved through it — the DNS cache is warm, the first open doesn't wait for DNS.
     */
    private fun warmUp() {
        val auth = Tunnel.socks ?: return
        scope.launch(Dispatchers.IO) {
            // 1.2.204: a warm-up the phone-power gate blocked is retried, not dropped: 4 bounded
            // waits (30s, 60s, 90s, 120s) re-check the gate, so an eco/battery-saver phone still
            // gets its DNS cache warmed once the gate lifts. The tunnel dropping ends the retry.
            for (attempt in 0..4) {
                if (attempt > 0) delay(30_000L * attempt)
                if (Tunnel.status.value.state != Tunnel.State.CONNECTED) return@launch
                // 1.2.252: the waves hold while the phone sleeps (re-checked every 2 min, the full warm-up
                // fires on wake), so a connect right before sleep no longer runs night-time DNS queries
                // nobody is waiting for; the awake retry ladder is unchanged.
                while (asleep()) delay(120_000L)
                if (com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService).allowed) break
                // 1.2.208: a standing block (eco profile, charge-only while unplugged) will not
                // lift by waiting — end the retries at once instead of burning 4 delayed wakeups.
                if (com.vlesscardvpn.core.PhonePower.state.value.standingBlock) return@launch
                if (attempt == 4) return@launch
            }
            val parallel = com.vlesscardvpn.core.PhonePower.state.value.realParallel.coerceIn(1, WARM.size)
            WARM.take(parallel).forEach { h -> launch { runCatching { Tester.dnsViaSocks(auth.port, auth.user, auth.pass, h) } } }
            // 1.2.206: the warm list tail runs as a second, throttled wave (2 at a time, 2s apart)
            // instead of being dropped when the parallel cap is small, so the DNS cache covers
            // more of the apps the user actually opens. Cancellation ends the tail with the job.
            // 1.2.210: each wave re-checks the tunnel state first — the warm-up job outlives a
            // tunnel drop (only teardown cancels it), so without this the tail kept firing DNS
            // queries into a dead route for the rest of the tail (up to ~30s of wasted traffic).
            WARM.drop(parallel).chunked(2).forEach { wave ->
                if (Tunnel.status.value.state != Tunnel.State.CONNECTED) return@launch
                wave.forEach { h -> launch { runCatching { Tester.dnsViaSocks(auth.port, auth.user, auth.pass, h) } } }
                delay(2_000)
            }
        }
    }

    /** A lighter mask/faster route is optional: never hard-restart a healthy VPN for it.
     * Emergency repair keeps its separate immediate reconnect callback. */
    private fun scheduleMaintenanceReconnect() {
        if (maintenanceJob?.isActive == true) return
        val observed = core ?: return
        val net = Net.key(this)
        val handle = Net.underlying(this)?.toString()
        fun current() = core === observed && observed.running && Tunnel.status.value.state == Tunnel.State.CONNECTED &&
            Tunnel.status.value.checkOk == true && Net.key(this) == net && Net.underlying(this)?.toString() == handle
        if (!current()) return
        if (BuildConfig.DEBUG) Log.i("E2E", "maintenance queued")
        maintenanceJob = scope.launch {
            try {
                while (current()) {
                    // 1.2.223: the maintenance loop's call hold polls every 15 s instead of 5 s.
                    if (com.vlesscardvpn.core.SessionHold.active()) { delay(15_000L); continue }
                    // 1.2.221: a maintenance reconnect while the phone sleeps is a tunnel rebuild nobody
                    // is waiting for (wake signal, Xray restart, warm-up); hold the loop while asleep and
                    // apply it promptly once the phone is awake again — the awake path is unchanged.
                    // 1.2.247: the asleep hold stretches 30 s -> 120 s — nothing applies while the phone
                    // sleeps, so a CPU wake every 30 s all night bought nothing; the deferred reconnect
                    // may now apply up to 2 min after waking, the awake path keeps its step.
                    if (asleep()) { delay(120_000L); continue }
                    val remaining = com.vlesscardvpn.core.MaintenanceReconnectPolicy.remaining(
                        android.os.SystemClock.elapsedRealtime(), connectedElapsed)
                    if (remaining > 0) { delay(remaining); continue }
                    val protect = Store.state.value.settings.protectActiveTraffic
                    val uid = android.os.Process.myUid()
                    val rx = android.net.TrafficStats.getUidRxBytes(uid)
                    val tx = android.net.TrafficStats.getUidTxBytes(uid)
                    // Conservative: even a slow transfer (or unavailable counters) defers an optional switch.
                    delay(5000)
                    val idle = com.vlesscardvpn.core.MaintenanceReconnectPolicy.idle(rx, tx,
                        android.net.TrafficStats.getUidRxBytes(uid), android.net.TrafficStats.getUidTxBytes(uid))
                    if (!com.vlesscardvpn.core.MaintenanceReconnectPolicy.mayApply(current(), true, protect, idle)) {
                        if (!current()) return@launch
                        continue
                    }
                    lock.withLock {
                        if (current() && !com.vlesscardvpn.core.SessionHold.active()) {
                            if (BuildConfig.DEBUG) Log.i("E2E", "maintenance applying=soft")
                            // teardown must not cancel the coroutine performing this reconnect.
                            maintenanceJob = null
                            connect(soft = true, reason = SoftReason.MAINTENANCE)
                        }
                    }
                    return@launch
                }
            } finally { if (maintenanceJob === coroutineContext[Job]) maintenanceJob = null }
        }
    }

    private fun scheduleOptimize(firstDelay: Long = 30_000) {
        val settings = Store.state.value.settings
        if(settings.mode==Mode.AUTO) {com.vlesscardvpn.core.BackgroundOptimization.clear(); return} // The Auto scout owns idle comparisons.
        if (!com.vlesscardvpn.core.BackgroundRunPolicy.enabled(settings.mode == Mode.AUTO,settings.autoOptimize,
                settings.torAll || settings.mode == Mode.BYEDPI || settings.mode == Mode.HYBRID)) {
            optJob?.cancel(); optJob = null
            com.vlesscardvpn.core.BackgroundOptimization.clear()
            return
        }
        if (optJob?.isActive == true) return
        com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.SCHEDULED)
        optJob = scope.launch {
            delay(firstDelay)
            var calm = 0
            while (Tunnel.status.value.state == Tunnel.State.CONNECTED) {
                val currentSettings = Store.state.value.settings
                if (!com.vlesscardvpn.core.BackgroundRunPolicy.enabled(currentSettings.mode == Mode.AUTO,currentSettings.autoOptimize,
                        currentSettings.torAll || currentSettings.mode == Mode.BYEDPI || currentSettings.mode == Mode.HYBRID)) {
                    com.vlesscardvpn.core.BackgroundOptimization.clear()
                    break
                }
                // 1.2.223: during a call the HOLD poll stretches to 15 s — a call can last minutes, and
                // 5 s wake-ups buy nothing here; the deferred apply happens within 15 s of the call end.
                if (com.vlesscardvpn.core.SessionHold.active()) { com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.HOLD); delay(15_000L); continue }
                // 1.2.237: the asleep wait stretched to 30 s — RETRY_MS (5 s) was a CPU wake every 5 s all night.
                // 1.2.246: it goes 30 s -> 120 s — a wake every 30 s bought nothing, since no re-tests happen
                // while the phone sleeps; the first post-wake pass may now come up to 2 min after the screen
                // returns, and the awake path keeps 5 s.
                while (asleep() && Tunnel.status.value.state == Tunnel.State.CONNECTED) { com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.POWER); delay(120_000L) }
                // Starting test cores/downloads is itself load, even when their resulting reconnect is deferred.
                val startupRemaining = com.vlesscardvpn.core.MaintenanceReconnectPolicy.remaining(
                    android.os.SystemClock.elapsedRealtime(), connectedElapsed)
                if (startupRemaining > 0) { com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.SCHEDULED); delay(startupRemaining); continue }
                if (!com.vlesscardvpn.core.BackgroundReservePolicy.mayProbe(currentSettings.mode == Mode.AUTO,com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService))) { com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.POWER); delay(com.vlesscardvpn.core.BackgroundReservePolicy.RETRY_MS); continue }
                if (Store.state.value.settings.protectActiveTraffic && userActive() &&
                    !(Store.state.value.settings.mode == Mode.AUTO && usedServers.size < com.vlesscardvpn.core.AutoEligibility.ACTIVE)) { com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.TRAFFIC); delay(com.vlesscardvpn.core.BackgroundReservePolicy.RETRY_MS); continue } // hot phone: no background re-tests
                if (chainMeasuring || usedChain != null) { com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.CHAIN); delay(com.vlesscardvpn.core.BackgroundReservePolicy.RETRY_MS);continue }
                if (Actions.progress.value.running) { com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.SCHEDULED); delay(5000); continue }
                com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.RUNNING)
                val result = runCatching { Store.busy { Actions.optimize() } }.getOrElse {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    false
                }
                // An earlier pass may have deferred applying a changed pool during a call/download.
                // Compare with the running engine, not only with the already-updated Store selection.
                val pending = Store.state.value.let { s -> s.settings.mode == Mode.AUTO &&
                    (s.selected.map { it.id }.toSet() != usedServers.map { it.id }.toSet() ||
                    com.vlesscardvpn.core.BackgroundOptimizationPolicy.weightsNeedRefresh(usedServers.size, appliedAutoWeights, com.vlesscardvpn.core.SpeedBalance.fingerprint(
                        if (!com.vlesscardvpn.core.GameSession.active()) usedServers.map {
                            com.vlesscardvpn.core.ServerChoice.measuredSpeed(s.state(it),Net.key(this@TunnelService),System.currentTimeMillis()) } else emptyList(),
                        usedServers.map { s.state(it).realMs }))) }
                val reconnect = result || pending
                // Respect traffic protection; re-check deferred application in five seconds, not a minute.
                val applySettings = Store.state.value.settings
                val trafficBusy = reconnect && applySettings.protectActiveTraffic && userActive()
                // Calls can start while the traffic sample is suspended: read power after it.
                val busyNow = reconnect && !com.vlesscardvpn.core.BackgroundReservePolicy.mayApply(
                    applySettings.protectActiveTraffic, trafficBusy,
                    com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService).voiceCallActive)
                if (busyNow) com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.DEFERRED)
                if (reconnect && !busyNow && !com.vlesscardvpn.core.SessionHold.active() && Tunnel.status.value.state == Tunnel.State.CONNECTED) {
                    Log.i("E2E", "optimize: switching to faster servers")
                    com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.APPLYING)
                    lock.withLock { connect(soft = true, reason = SoftReason.OPTIMIZE) }
                }
                if (!busyNow) com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.FINISHED)
                calm = if (Actions.lastOptimizeSwitched) 0 else minOf(calm + 1, 3)
                // sleep until the next pass, or wake early (45 s) when the network changes
                val next = if (busyNow) com.vlesscardvpn.core.BackgroundReservePolicy.RETRY_MS else com.vlesscardvpn.core.BackgroundReservePolicy.next(currentSettings.mode == Mode.AUTO,calm,asleep())
                if (kotlinx.coroutines.withTimeoutOrNull(next) { optKick.receive() } != null) { calm = 0; delay(5_000) }
            }
        }
    }

    /** Traffic is flowing (call, video, download: > 40 KB/s for 5 s): non-urgent switches wait so they don't cut it. */
    private suspend fun userActive(): Boolean {
        val a = android.net.TrafficStats.getTotalRxBytes() + android.net.TrafficStats.getTotalTxBytes()
        delay(5000)
        val b = android.net.TrafficStats.getTotalRxBytes() + android.net.TrafficStats.getTotalTxBytes()
        return a > 0 && b - a > 200_000
    }

    /** New network (Wi-Fi ↔ mobile): other servers may be faster here — re-run the speed-up soon. */
    private val optKick = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private fun optimizeSoon() {
        if (optJob?.isActive == true) optKick.trySend(Unit) else scheduleOptimize(firstDelay = 5_000)
    }

    private var netJob: Job? = null
    private var watchJob: Job? = null
    /**
     * Watchdog: a light request through the tunnel every 20 s (a miss is re-checked after 3 s). Two misses in a row = the connection broke
     * (masking recognised, server died) → self-healing, without waiting for the user to notice.
     */
    /** Hold CPU only during actual recovery/probe work, never during healthy timer sleeps.
     * This is not an exemption from Doze/network policy or force-stop. */
    private suspend fun <T> recoveryCpuLease(block: suspend () -> T): T {
        val wake=runCatching {
            getSystemService(android.os.PowerManager::class.java)?.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK,"VlessCard:recovery")?.apply {
                setReferenceCounted(false); acquire(120_000L)
            }
        }.getOrNull()
        try { return block() }
        finally { runCatching { if(wake?.isHeld==true) wake.release() } }
    }

    private fun watchdog() {
        if (watchJob?.isActive == true) return
        watchJob = scope.launch {
            var miss = 0; var dnsMiss = 0; var stall = 0; var telegramMiss = 0; var telegramSlow = 0; var telegramUnstable = 0
            var offline = false
            var servicePending = Store.state.value.settings.mode == Mode.AUTO &&
                com.vlesscardvpn.core.ConnectionPassport.state.value.telegram.value != true
            var stats = TProxyService.stats()
            while (Tunnel.status.value.state == Tunnel.State.CONNECTED) {
                try {
                // wait 45 s (10 s offline), but check right away when the screen turns back on — that's when apps are opened
                val watchSettings = Store.state.value.settings
                val stabilityPending = "stability" in watchSettings.autoChecks && watchSettings.mode == Mode.AUTO && usedChain==null && !usedTorRoute && !watchSettings.torAll &&
                    !(watchSettings.torRouting && "telegram" in watchSettings.services) &&
                    com.vlesscardvpn.core.TelegramStability.summary(android.os.SystemClock.elapsedRealtime()).attempted < 3
                val autoWatch=watchSettings.mode==Mode.AUTO
                val quietAuto=com.vlesscardvpn.core.VpnRecoveryPolicy.healthOnly(asleep(),autoWatch)
                val urgent=miss>0 || dnsMiss>0 || !quietAuto && (telegramUnstable>0 || telegramMiss>0 || telegramSlow>0 || stabilityPending || servicePending && autoWatch && usedChain==null && !usedTorRoute)
                val period = if(offline) 10_000L else if(urgent) com.vlesscardvpn.core.RecoveryWavePolicy.confirmDelayMs(autoWatch) else
                    com.vlesscardvpn.core.VpnRecoveryPolicy.watchPeriod(com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService).healthyMs,autoWatch,asleep())
                if (com.vlesscardvpn.core.VpnRecoveryPolicy.pauseWatchdog(asleep(),autoWatch)) {
                    // Manual mode retains its quiet-screen policy. Auto must keep failure detection.
                    do { screenSignals.receive() } while (com.vlesscardvpn.core.VpnRecoveryPolicy.pauseWatchdog(asleep(),Store.state.value.settings.mode==Mode.AUTO))
                    delay(1500)
                } else {
                    val wake = com.vlesscardvpn.core.WatchdogSignals.wait(screenSignals, networkWakeSignals, offline, period)
                    if (com.vlesscardvpn.core.VpnRecoveryPolicy.pauseWatchdog(asleep(),autoWatch)) continue
                    if (wake == com.vlesscardvpn.core.WatchdogSignals.Wake.SCREEN) delay(1500)
                }
                com.vlesscardvpn.core.Traffic.tick()
                if (healJob?.isActive == true || recoveryJob?.isActive == true || com.vlesscardvpn.core.VpnRecoveryPolicy.pauseWatchdog(asleep(),autoWatch)) continue
                val auth = Tunnel.socks ?: break
                val port = auth.port
                val vpnMode = true
                // the TUN engine stopped: nothing in the phone works, though the proxy itself is fine — rebuild like the big button
                // 1.2.136: a stopped engine is rebuilt even soon after another restart (once a minute at most), and
                // the detector survives when the restart is diverted to healing instead of being launched.
                if (vpnMode && runCatching { !TProxyService.TProxyIsRunning() }.getOrDefault(false)) {
                    if (hardRestart("движок VPN остановился", force = com.vlesscardvpn.core.RestartCooldown.engineDue(android.os.SystemClock.elapsedRealtime(), lastHard))) break
                    continue
                }
                val settings = Store.state.value.settings
                val sampledCore = core
                val sampledUiRuntime=com.vlesscardvpn.core.MaskRuntimeEvidence.state.value
                val sampledUiNetwork=Net.observation(this@TunnelService)
                val sampledEpoch = chainEpoch.get()
                val sampledTorRoute = usedTorRoute
                val network = Net.key(this@TunnelService)
                val handle = Net.underlying(this@TunnelService)?.toString()
                if(sampledTorRoute && !torCircuitReady()) {
                    if(core !== sampledCore || Tunnel.socks!=auth || chainEpoch.get()!=sampledEpoch ||
                        Net.key(this@TunnelService)!=network || Net.underlying(this@TunnelService)?.toString()!=handle) continue
                    com.vlesscardvpn.core.ConnectionPassport.torPending()
                    val cur=Tunnel.status.value
                    val pending=android.os.SystemClock.elapsedRealtime()-connectedElapsed in 0..45_000L
                    Tunnel.status.value=cur.copy(check=if(pending) "Ожидаю Tor-цепочку через мосты. VLESS ещё не подтверждает Telegram через Tor."
                        else "Tor через мосты не подтвердился. Проверьте мосты; прямой обход запрещён.",checkOk=if(pending) null else false)
                    continue
                }
                if(sampledTorRoute && Tunnel.status.value.checkOk!=true) verifySoon(0)
                // Sleeping Auto samples liveness only: no repeated video/Instagram/voice downloads,
                // no new full-profile evidence or reserve permission from a light HTTPS response.
                val healthOnly=com.vlesscardvpn.core.VpnRecoveryPolicy.healthOnly(asleep(),settings.mode==Mode.AUTO)
                val profile=if(settings.mode==Mode.AUTO && !healthOnly) com.vlesscardvpn.core.AutoCheckProfile.of(settings.autoChecks) else null
                val configuredLimit=com.vlesscardvpn.core.AutoLatencyPolicy.MAX_MS
                val profileLimit=com.vlesscardvpn.core.SlowRouteConsent.runtimeLimit(usedServers)
                val checkTelegram = profile?.telegram==true && !settings.torAll &&
                    !(settings.torRouting && "telegram" in settings.services) && usedChain == null
                val live = recoveryCpuLease { com.vlesscardvpn.core.CancellableProbe.run { bind ->
                    Tester.probeSocks(port, settings.testUrl, big = false, youtube = false, telegram = checkTelegram,
                        attempts = 1, budgetMs = if(healthOnly) 3500L else 6500L, onCall = { call -> bind { call.cancel() } }, onCancel = bind, autoChecks=profile,user=auth.user,pass=auth.pass)
                } }
                if (core !== sampledCore || chainEpoch.get()!=sampledEpoch || usedTorRoute!=sampledTorRoute ||
                    Tunnel.socks != auth || Net.key(this@TunnelService) != network ||
                    Net.underlying(this@TunnelService)?.toString() != handle) { telegramMiss = 0; telegramSlow = 0; com.vlesscardvpn.core.TelegramStability.clear(); continue }
                if(profile!=null && (com.vlesscardvpn.core.AutoChecks.current!=profile || com.vlesscardvpn.core.AutoLatencyPolicy.MAX_MS!=configuredLimit)) continue
                if(!live.works) VpnSeries.live.value=null
                var ok = live.works
                var confirmedDead = false
                if (!ok && Actions.online()) {
                    // 1.2.136: a slow answer, or an outage of the phone's own network, is not a dead server.
                    // Ask the route (two URLs, any HTTP answer, a calmer window) and the network at once.
                    val verdict = recoveryCpuLease { confirmLoss(port, settings.testUrl) }
                    if (core !== sampledCore || chainEpoch.get()!=sampledEpoch || usedTorRoute!=sampledTorRoute ||
                        Tunnel.socks != auth || Net.key(this@TunnelService) != network ||
                        Net.underlying(this@TunnelService)?.toString() != handle ||
                        !Net.matches(this@TunnelService, sampledUiNetwork)) continue
                    when (verdict) {
                        com.vlesscardvpn.core.RouteLiveness.Verdict.ALIVE -> ok = true
                        com.vlesscardvpn.core.RouteLiveness.Verdict.OFFLINE -> {
                            miss = 0
                            val cur = Tunnel.status.value
                            if (cur.state == Tunnel.State.CONNECTED) Tunnel.status.value = cur.copy(
                                check = "Сеть подключена, но интернета у неё нет — VPN ждёт и восстановится сам; серверы не помечаются нерабочими", checkOk = null)
                            offline = true
                            continue
                        }
                        com.vlesscardvpn.core.RouteLiveness.Verdict.DEAD -> confirmedDead = true
                    }
                }
                if(profile!=null) {
                    if(com.vlesscardvpn.core.NetworkObservation.accepts(sampledUiNetwork,Net.observation(this@TunnelService)))
                        com.vlesscardvpn.core.AutoCheckEvidence.publish(profile,configuredLimit,live,sampledUiNetwork,sampledUiRuntime)
                    val selectedLive=if(com.vlesscardvpn.core.SlowRouteConsent.runtime(usedServers)) live.latencyConsented() else live
                    if(profile.verdict(selectedLive,profileLimit)!=true) {
                        val cur=Tunnel.status.value
                        Tunnel.status.value=cur.copy(check="Не все выбранные проверки подтверждены. Смотрите результаты ниже.",checkOk=profile.verdict(selectedLive,profileLimit))
                    }
                }
                // Age alone never starts a new full-service test on a connected route.
                // A changed network/profile/engine still requires its own new evidence.
                if(settings.mode==Mode.AUTO && serviceLease.contextChanged(serviceCheckKey())) verifySoon(0)
                val qualityPlan=com.vlesscardvpn.core.PhonePower.refresh(this@TunnelService)
                if(com.vlesscardvpn.core.RouteStabilityMemory.mayAttribute(checkTelegram,usedServers.size,qualityPlan) && (ok || Actions.online())) {
                    val server=usedServers.single()
                    val mask=usedVariants.firstOrNull {it.first.id==server.id}?.second?.id ?: Store.state.value.state(server).maskFor(network)
                    if(Store.state.value.state(server).maskFor(network)==mask) {
                        val outcome=if(!ok || live.tgOk==false) false else live.tgOk
                        val quarantined=com.vlesscardvpn.core.RouteStabilityMemory.session.record(network,server.id,mask,
                            com.vlesscardvpn.core.LinkStabilityPolicy.Sample(outcome,maxOf(live.realMs,live.tgMs)),System.currentTimeMillis(),
                            profileLimit)
                        if(quarantined) {
                            val cur=Tunnel.status.value
                            Tunnel.status.value=cur.copy(check="Маршрут нестабилен — временно исключён из Авто. Проверяю резерв без прямого обхода.",checkOk=false)
                            repairTelegramRoute(unstable=true)
                        }
                    }
                }
                com.vlesscardvpn.core.ConnectionPassport.light(ok,live.tgOk,checkTelegram)
                com.vlesscardvpn.core.ConnectionPassport.lightModules(live,checkTelegram,
                    profile!=null && usedChain==null && !sampledTorRoute && !com.vlesscardvpn.core.SlowRouteConsent.runtime(usedServers))
                // Never leave a healthy heading after a fresh failure/unknown Telegram result.
                if(!ok || checkTelegram && live.tgOk!=true) {
                    val cur=Tunnel.status.value
                    Tunnel.status.value=cur.copy(check=if(!ok) "HTTPS не подтвердился — перепроверяю маршрут…"
                        else if(live.tgOk==false) "Дата-центры Telegram не ответили — перепроверяю маршрут…"
                        else "Проверка Telegram не завершена — работоспособность пока не подтверждена.",
                        checkOk=if(!ok || live.tgOk==false) false else null)
                }
                if(checkTelegram) com.vlesscardvpn.core.TelegramStability.record(live.tgOk,live.tgMs,"$network/$handle/${auth.port}/${chainEpoch.get()}")
                if (ok && checkTelegram) {
                    telegramSlow = com.vlesscardvpn.core.AutoLatencyPolicy.slowStreak(telegramSlow,live,profileLimit)
                    val stability = com.vlesscardvpn.core.TelegramStability.summary(android.os.SystemClock.elapsedRealtime())
                    telegramUnstable = if(profile?.stability==true && stability.stable==false && live.tgOk==true) (telegramUnstable+1).coerceAtMost(3) else 0
                    if(telegramUnstable>=3 && !com.vlesscardvpn.core.SessionHold.active() &&
                        !com.vlesscardvpn.core.PhonePower.isVoiceCallActive(this@TunnelService)) {
                        optimizeSoon(); telegramUnstable=0 // Compare reserves; never tear down a call for probe variance alone.
                    }
                    val wasFailing = telegramMiss > 0 || servicePending
                    servicePending = live.tgOk != true
                    telegramMiss = when (live.tgOk) { true -> 0; false -> telegramMiss + 1; null -> telegramMiss }
                    if (live.tgOk == false) {
                        val cur = Tunnel.status.value
                        Tunnel.status.value = cur.copy(check = "HTTPS отвечает, Telegram MTProto — нет. Перепроверяю и подбираю маршрут…", checkOk = false)
                    }
                    if(telegramSlow>0) {
                        val cur=Tunnel.status.value
                        Tunnel.status.value=cur.copy(check="Telegram ${live.tgMs} мс · HTTPS ${live.realMs} мс; цель ≤${com.vlesscardvpn.core.AutoLatencyPolicy.MAX_MS} мс. Перепроверяю…",checkOk=false)
                    }
                    if (telegramMiss >= 2) { repairTelegramRoute(); telegramMiss = 0 }
                    else if(telegramSlow>=3 && !com.vlesscardvpn.core.SessionHold.active() && !com.vlesscardvpn.core.PhonePower.isVoiceCallActive(this@TunnelService)) {
                        optimizeSoon(); telegramSlow=0 // Keep TUN and working route until a strict faster candidate exists.
                    }
                    else if (live.tgOk == true && telegramSlow==0 && (wasFailing || Tunnel.status.value.checkOk != true)) verifySoon(0)
                }
                if (!ok && !Actions.online()) {
                    miss = 0
                    val cur = Tunnel.status.value
                    if (cur.state == Tunnel.State.CONNECTED) Tunnel.status.value = cur.copy(check = "Нет интернета у самой сети — VPN ждёт и восстановится сам", checkOk = null)
                    offline = true
                    continue
                }
                // Internet is back: a full check (WARP, YouTube…), and this detector keeps running — it used to
                // stop here, and when that check was not due nothing watched the route until the screen turned on.
                if (ok && offline) { offline = false; miss = 0; verifySoon(0, suspectedFailure = true); continue }
                // A confirmed loss (no answer in the calm window while the network itself works) needs no second miss.
                miss = if (ok) 0 else if (confirmedDead) maxOf(miss + 1, 2) else miss + 1
                if (miss >= 2) {
                    val callActive = com.vlesscardvpn.core.PhonePower.isVoiceCallActive(this@TunnelService)
                    if (com.vlesscardvpn.core.VoiceCallPolicy.deferRepair(callActive, miss)) {
                        val cur = Tunnel.status.value
                        Tunnel.status.value = cur.copy(check = "Идёт звонок — перепроверяю маршрут без перезапуска", checkOk = false)
                        continue
                    }
                    Log.i("E2E", "watchdog: connection lost")
                    val cur = Tunnel.status.value
                    Tunnel.status.value = cur.copy(check = "Связь пропала — проверяю резервный маршрут…", checkOk = false)
                    if(settings.mode==Mode.AUTO && usedChain==null && !usedTorRoute) {
                        // Recovery may already be owned by a service repair job, or fail before
                        // launching. Never retire the only detector merely because it was requested.
                        if (BuildConfig.DEBUG) Log.i("E2E", "recovery request=watchdog")
                        recoverServerRoute()
                        continue
                    }
                    if (hardRestart("сервер перестал отвечать")) break
                    miss = 0
                    continue
                }
                if (ok && vpnMode) {
                    // the proxy works, but do apps? DNS the way apps ask it, and traffic through the TUN in both directions
                    val dnsHealthy = recoveryCpuLease { Tester.dnsViaSocks(port, auth.user, auth.pass) || Tester.dnsViaSocks(port, auth.user, auth.pass, "cloudflare.com") }
                    if (core !== sampledCore || chainEpoch.get()!=sampledEpoch || usedTorRoute!=sampledTorRoute ||
                        Tunnel.socks != auth || Net.key(this@TunnelService) != network ||
                        Net.underlying(this@TunnelService)?.toString() != handle) continue
                    if (seriesJob?.isActive!=true && sampledUiNetwork!=null &&
                        Net.matches(this@TunnelService,sampledUiNetwork) && com.vlesscardvpn.core.MaskRuntimeEvidence.matches(sampledUiRuntime)) {
                        val tick=android.os.SystemClock.elapsedRealtime()
                        val previous=VpnSeries.live.value
                        val series=previous?.takeIf { it.current(sampledUiNetwork,sampledUiRuntime,settings.testUrl,configuredLimit,tick) }
                            ?: VpnSeries.begin(sampledUiNetwork,sampledUiRuntime,configuredLimit,settings.testUrl,tick)
                        VpnSeries.live.compareAndSet(previous,series.append(live.works && dnsHealthy,live.realMs,tick))
                    }
                    com.vlesscardvpn.core.ConnectionPassport.dns(dnsHealthy)
                    com.vlesscardvpn.core.ConnectionPassport.dnsModule(dnsHealthy)
                    if(!dnsHealthy) {
                        val cur=Tunnel.status.value
                        Tunnel.status.value=cur.copy(check="DNS через SOCKS не отвечает — перепроверяю путь приложений…",checkOk=false)
                    }
                    dnsMiss = if (dnsHealthy) 0 else dnsMiss + 1
                    val now = TProxyService.stats()
                    stall = if (Tester.tunStalled(stats, now)) stall + 1 else 0
                    stats = now
                    val callActive = com.vlesscardvpn.core.PhonePower.isVoiceCallActive(this@TunnelService)
                    if ((dnsMiss >= 2 || stall >= 3) && com.vlesscardvpn.core.VoiceCallPolicy.deferRepair(callActive, maxOf(dnsMiss, stall))) {
                        val cur = Tunnel.status.value
                        Tunnel.status.value = cur.copy(check = "Идёт звонок — подтверждаю сбой перед перезапуском", checkOk = false)
                        continue
                    }
                    if (dnsMiss >= 2) { if (hardRestart("DNS перестал отвечать")) break; dnsMiss = 0; continue }
                    if (stall >= 3) { if (hardRestart("трафик приложений завис")) break; stall = 0; continue }
                }
                } catch(e:kotlinx.coroutines.CancellationException) { throw e }
                  catch(e:Exception) {
                    // SupervisorJob logs a dead child but does not restart it. Keep this service-owned
                    // detector alive without requiring ACTION_SCREEN_ON or opening MainActivity.
                    Log.w(TAG,"watchdog cycle failed; retrying",e)
                    delay(com.vlesscardvpn.core.VpnRecoveryPolicy.RETRY_MS)
                }
            }
        }
    }

    private var standbyJob: Job? = null
    private var standbyAttemptAt: Long? = null
    private fun prepareStandbySoon() {
        val now=android.os.SystemClock.elapsedRealtime()
        if(!com.vlesscardvpn.core.StandbyPreparationPolicy.due(now,standbyAttemptAt,Actions.warmReserveCount(usedServers),
                standbyJob?.isActive==true || sweepJob?.isActive==true || Actions.running.value ||
                Actions.speed.value.running || checkJob?.isActive==true || chainMeasuring ||
                SessionHold.active() || GameSession.active() || Tunnel.status.value.checkOk!=true)) return
        standbyAttemptAt=now
        val sampledCore=core; val sampledEpoch=chainEpoch.get(); val servers=usedServers.toList()
        val sampledNetwork=Net.observation(this@TunnelService)
        standbyJob=scope.launch {
            try {
                if(core===sampledCore && Tunnel.status.value.state==Tunnel.State.CONNECTED) {
                    // One bounded wave fills missing reserves without a 30s pause after each
                    // actual success. Never spin on an empty/failed/inconclusive pass.
                    recoveryCpuLease {
                        kotlinx.coroutines.withTimeoutOrNull(com.vlesscardvpn.core.StandbyPreparationPolicy.passTimeoutMs(Actions.standbyPoolSize(servers))) {
                            var before=Actions.warmReserveCount(servers)
                            repeat(com.vlesscardvpn.core.StandbyPreparationPolicy.TARGET) { pass ->
                                if (!isActive || core!==sampledCore || chainEpoch.get()!=sampledEpoch ||
                                    !Net.matches(this@TunnelService,sampledNetwork) ||
                                    Tunnel.status.value.state!=Tunnel.State.CONNECTED || usedServers.toList()!=servers) return@withTimeoutOrNull
                                val passStarted=android.os.SystemClock.elapsedRealtime()
                                Actions.prepareStandby(servers)
                                val after=Actions.warmReserveCount(servers)
                                if (core===sampledCore && Net.matches(this@TunnelService,sampledNetwork))
                                    Actions.readyReserves.value=after
                                if(BuildConfig.DEBUG) Log.i("E2E","standby wave=$now pass=${pass+1} before=$before after=$after start=$passStarted end=${android.os.SystemClock.elapsedRealtime()}")
                                if (!com.vlesscardvpn.core.StandbyPreparationPolicy.continueAfter(before,after)) return@withTimeoutOrNull
                                before=after
                            }
                        }
                    }
                    if(BuildConfig.DEBUG) Log.i("E2E","standby prepared count=${Actions.warmReserveCount(servers)}")
                }
            } catch(e:kotlinx.coroutines.CancellationException) {throw e}
              catch(e:Exception) {Log.w(TAG,"standby preparation failed; retry remains scheduled",e)}
        }
    }

    private var maskAttempt: Long? = null
    private fun prepareAlternate(now: Long) {
        val state=Store.state.value
        val cfg=state.settings
        val active=Tunnel.status.value.activeRoute ?: return
        val server=usedServers.singleOrNull() ?: return
        if (!cfg.autoHeal || cfg.mode!=Mode.AUTO || active.serverId!=server.id ||
            Tunnel.status.value.checkOk!=true || standbyJob?.isActive==true || sweepJob?.isActive==true ||
            checkJob?.isActive==true || Actions.running.value || Actions.speed.value.running ||
            SessionHold.active() || GameSession.active() || chainMeasuring) return
        val prior=Actions.readyMask.value
        if(prior!=null) {
            if(prior.valid(server,active.mask,Net.observation(this),cfg,System.currentTimeMillis(),now)) return
            Actions.readyMask.compareAndSet(prior,null)
        }
        if(maskAttempt?.let { now-it in 0 until 60_000L }==true) return
        if(!com.vlesscardvpn.core.StandbyPreparationPolicy.mayPrepare(true,PhonePower.refresh(this))) return
        maskAttempt=now
        standbyJob=scope.launch {
            if(BuildConfig.DEBUG) Log.i("E2E","alternate mask start")
            kotlinx.coroutines.withTimeoutOrNull(15_000L) { Actions.prepareMask(server) }
            if(BuildConfig.DEBUG) Log.i("E2E","alternate mask finish ready=${Actions.readyMask.value!=null}")
        }
    }

    private var sweepJob: Job? = null
    private var lastSweep: Long? = null
    private var sweepPath: NetworkHandoff.Snapshot? = null

    /** Do not make a user wait for speed probes. One round per path in this session. */
    private fun compareWhenQuiet(counters: LongArray) {
        val now = android.os.SystemClock.elapsedRealtime()
        val live = Tunnel.status.value
        val cfg = Store.state.value.settings
        if (live.activeRoute == null || live.checkOk != true || cfg.mode != Mode.AUTO || cfg.torAll || cfg.warpChain) return
        fun busy() = standbyJob?.isActive == true || healJob?.isActive == true || recoveryJob?.isActive == true ||
            checkJob?.isActive == true || chainMeasuring || Actions.running.value || Actions.speed.value.running ||
            SessionHold.active() || GameSession.active()
        if (!SpeedSweep.due(now,connectedElapsed,lastSweep,cfg.autoOptimize,busy(),true)) return
        val path = Net.observation(this) ?: return
        if (sweepPath == path || sweepJob?.isActive == true || !stableConnection()) return
        fun permitted() = PhonePower.refresh(this).let { it.allowLight && !it.deferTraffic && !it.voiceCallActive && !it.memory.hot }
        if (!permitted()) return
        if (!com.vlesscardvpn.core.TrafficAccountingPolicy.allowSpeed(cfg,com.vlesscardvpn.core.Traffic.month())) {
            Actions.speedStatus.value="Замер отложен · близко к вашему лимиту трафика"
            return
        }
        val sampledCore = core
        fun idle() = core === sampledCore && !asleep() && !busy() && stableConnection() && Net.matches(this,path) &&
            SpeedSweep.quiet(counters,TProxyService.stats())
        if (!idle()) return
        lastSweep = now
        sweepPath = path
        sweepJob = scope.launch {
            try {
                val result = Actions.compareSpeed(::idle) { commit ->
                    delay(2000)
                    lock.withLock {
                        if (isActive && PhonePower.refresh(this@TunnelService).allowIsolatedContinuation && idle() && commit()) {
                            sweepJob = null
                            connect(soft = true, reason = SoftReason.SPEED_COMPARISON)
                            true
                        } else false
                    }
                }
                if (Net.matches(this@TunnelService,path) && Tunnel.status.value.since == live.since)
                    Actions.speedStatus.value = result
            } catch (e:kotlinx.coroutines.CancellationException) { throw e }
            catch (e:Exception) {
                Actions.speedStatus.value = ""
                Log.w(TAG,"Optional speed comparison stopped",e)
            }
        }
    }

    private var scoutJob: Job? = null
    private fun standbyScout() {
        if(usedChain!=null || Store.state.value.settings.torAll || scoutJob?.isActive==true) return
        scoutJob=scope.launch {
            var previous=TProxyService.stats();var windows=0
            var quietSeconds=0
            var nextCount=0L
            while(isActive && Tunnel.status.value.state==Tunnel.State.CONNECTED) {
                // 1.2.214: a quiet screen slows this scout to a 4 s heartbeat instead of 1 s and pauses
                // the detection (the optimize loop already pauses re-tests while the phone sleeps). The
                // traffic baseline is re-synced on wake so the sleep gap can never count as a suspicious window.
                // 1.2.219: while the phone sleeps the heartbeat stretches (detection stays paused and
                // the baseline re-syncs on wake anyway), so the loop wakes the CPU far less often; on wake the
                // next cycle resumes detection within one heartbeat.
                // 1.2.240: the sleep heartbeat goes 15 s -> 30 s (4 wakeups a minute down to 2); the baseline
                // still re-syncs every cycle, so on wake the resumed window stays short.
                // 1.2.249: the sleep heartbeat goes 30 s -> 60 s — detection is paused while the phone sleeps
                // and the baseline re-syncs on the first awake cycle anyway, so a CPU wake every 30 s all
                // night bought nothing; on wake detection resumes within one heartbeat.
                // 1.2.269: the sleep heartbeat goes 60 s -> 120 s — the scout is fully paused asleep and the
                // baseline re-syncs on the first awake cycle, so a liveness wake every minute bought nothing;
                // on wake detection resumes within one heartbeat.
                val scoutDoze = asleep()
                if (scoutDoze) delay(120_000L) else delay(1000)
                try {
                if(Store.state.value.settings.mode!=Mode.AUTO) break
                if(healJob?.isActive==true || recoveryJob?.isActive==true) continue
                if(scoutDoze) { previous=TProxyService.stats();windows=0;quietSeconds=0;continue }
                val current=TProxyService.stats();val old=previous;previous=current
                val suspicious=old!=null && current!=null && old.size>=4 && current.size>=4 && current[1]-old[1]>=4096 && current[3]==old[3]
                windows=if(suspicious) windows+1 else 0
                quietSeconds=if(SpeedSweep.quiet(old,current)) (quietSeconds+1).coerceAtMost(5) else 0
                val tick=android.os.SystemClock.elapsedRealtime()
                if(tick>=nextCount) {
                    if(BuildConfig.DEBUG && Actions.readyMask.value==null && tick-connectedElapsed<30_000L)
                        Log.i("E2E","scout check=${Tunnel.status.value.checkOk} busy=${Actions.running.value} selected=${Store.state.value.selected.size} hold=${SessionHold.active()} game=${GameSession.active()} heat=${PhonePower.state.value.memory.hot} voice=${PhonePower.state.value.voiceCallActive}")
                    Actions.readyReserves.value=Actions.warmReserveCount(usedServers)
                    nextCount=tick+5000L
                }
                when(com.vlesscardvpn.core.ReserveScoutPolicy.next(windows,Actions.readyReserves.value)) {
                    // Prepare only missing isolated spares, never re-test or replace the healthy primary.
                    com.vlesscardvpn.core.ReserveScoutPolicy.Action.PREPARE -> prepareStandbySoon()
                    com.vlesscardvpn.core.ReserveScoutPolicy.Action.VERIFY -> {windows=0;verifySoon(0,suspectedFailure=true)}
                    com.vlesscardvpn.core.ReserveScoutPolicy.Action.KEEP -> Unit
                }
                // Small reliability probes cannot wait for complete silence on chatty mobile networks.
                // Only a speed-driven route replacement requires unchanged TUN counters.
                if (windows==0) prepareAlternate(tick)
                if (quietSeconds>=5 && current!=null) compareWhenQuiet(current)
                } catch(e:kotlinx.coroutines.CancellationException) {throw e}
                  catch(e:Exception) {Log.w(TAG,"standby scout cycle failed; retrying",e);delay(5000)}
            }
        }
    }

    @Volatile private var lastHard = -1L
    @Volatile private var hardRestartJob: Job? = null
    @Volatile private var lastSoft = false
    @Volatile private var netChangedAt = -1L
    @Volatile private var netHardDone = true
    /** The network the tunnel was built on; kept across reconnects so a change during a reconnect is not missed. */
    @Volatile private var curNet: Network? = null
    /** true when a reconnect was actually launched; false when it was diverted to healing (the caller keeps watching). */
    @Synchronized private fun hardRestart(why: String, force: Boolean = false): Boolean {
        // Do not queue duplicate rebuilds while another caller is already rebuilding the same tunnel.
        if (hardRestartJob?.isActive == true) return false
        // A restart can be caused by DNS/TUN/app stalls; it is not a failed probe of every server.
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && !com.vlesscardvpn.core.RestartCooldown.hardDue(now, lastHard)) { Log.i("E2E", "hard restart diverted to heal — $why"); heal(); return false } // twice in 5 min: restarting doesn't help — heal (masks, servers)
        lastHard = now
        recoveryStarted()
        Log.i("E2E", "watchdog: hard restart — $why")
        val cur = Tunnel.status.value
        if (cur.state == Tunnel.State.CONNECTED) Tunnel.status.value = cur.copy(check = "Сам переподключаюсь: $why", checkOk = null)
        com.vlesscardvpn.core.AppWatch.note("Связь: $why — переподключился сам, нажимать кнопку не нужно")
        hardRestartJob = scope.launch { lock.withLock { connect(soft = false) } }
        return true
    }

    private var telegramRepairAt = -60_000L
    /** Isolate bad members instead of restarting the same aggregate pool indefinitely. */
    private fun repairTelegramRoute(manual: Boolean = false, unstable: Boolean = false) {
        val settings = Store.state.value.settings
        if (settings.mode != Mode.AUTO || settings.torAll || usedChain != null ||
            settings.torRouting && "telegram" in settings.services) {
            if (manual) android.widget.Toast.makeText(this,"Эта кнопка предназначена для обычного Авто без Tor-маршрута Telegram",android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (manual && Actions.running.value) return
        if (recoveryJob?.isActive == true || tun == null || Tunnel.socks == null) return
        if (com.vlesscardvpn.core.PhonePower.isVoiceCallActive(this)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - telegramRepairAt < if (manual || unstable) 10_000L else 60_000L) return
        telegramRepairAt = now
        val sampledCore = core
        val auth = Tunnel.socks
        val network = Net.key(this); val handle = Net.underlying(this)?.toString()
        val servers = usedServers.toList()
        recoveryJob = scope.launch {
            val before = Tunnel.status.value
            Tunnel.status.value = before.copy(check = if(unstable) "Маршрут нестабилен — проверяю резерв; проблемный сервер временно вне Авто" else "Telegram не отвечает — проверяю серверы отдельно и ищу резерв", checkOk = false)
            val found = try { Store.busy { Actions.repairTelegram(servers, preferAlternative = manual || unstable) } }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { Log.w(TAG, "Telegram repair failed", e); 0 }
            if (core !== sampledCore || Tunnel.socks != auth || Net.key(this@TunnelService) != network ||
                Net.underlying(this@TunnelService)?.toString() != handle || Tunnel.status.value.state != Tunnel.State.CONNECTED) return@launch
            if (found > 0) lock.withLock {
                if (core === sampledCore && Tunnel.socks == auth && Net.key(this@TunnelService) == network &&
                    Net.underlying(this@TunnelService)?.toString() == handle &&
                    !com.vlesscardvpn.core.PhonePower.isVoiceCallActive(this@TunnelService)) {
                    recoveryStarted()
                    connect(soft = true, reason = SoftReason.TELEGRAM_REPAIR)
                }
            } else {
                val cur = Tunnel.status.value
                Tunnel.status.value = cur.copy(check = "HTTPS есть, Telegram пока не подтверждён. Рабочий резерв не найден; повторю поиск автоматически", checkOk = false)
                Actions.deepPending = true
                scheduleOptimize(60_000)
            }
        }
    }

    private var healJob: Job? = null
    private var recoveryJob: Job? = null
    private fun healStatus(text: String) { val cur = Tunnel.status.value; if (cur.state == Tunnel.State.CONNECTED) Tunnel.status.value = cur.copy(check = text, checkOk = null) }

    /** [com.vlesscardvpn.core.RouteLiveness] witnesses: anycast resolvers + a few TCP VLESS endpoints (running first). */
    private fun physicalTargets(): List<Pair<String, Int>> {
        val st = Store.state.value
        val endpoints = (usedServers + st.servers.filter { st.state(it).works } + st.servers)
            .filter { it.protocol in com.vlesscardvpn.core.RouteLiveness.TCP_PROTOCOLS }
            .map { it.address to it.port }
        return com.vlesscardvpn.core.RouteLiveness.targets(endpoints)
    }

    /** The phone's own network reaches the internet (direct TCP, never through the tunnel). */
    private suspend fun physicalOk(): Boolean {
        val targets = physicalTargets()
        return kotlinx.coroutines.withContext(Dispatchers.IO) { kotlinx.coroutines.runInterruptible { Tester.physicalInternet(targets) } }
    }

    /**
     * 1.2.136: one missed light probe is confirmed before anything is blamed. The running route (two URLs, any HTTP
     * answer, [com.vlesscardvpn.core.RouteLiveness.CONFIRM_MS]) and the physical network are asked at the same time.
     */
    private suspend fun confirmLoss(port: Int, testUrl: String): com.vlesscardvpn.core.RouteLiveness.Verdict = kotlinx.coroutines.coroutineScope {
        val targets = physicalTargets()
        val physical = async(Dispatchers.IO) { kotlinx.coroutines.runInterruptible { Tester.physicalInternet(targets) } }
        val alive = try {
            com.vlesscardvpn.core.CancellableProbe.run { bind ->
                Tester.alive(port, com.vlesscardvpn.core.RouteLiveness.urls(testUrl), com.vlesscardvpn.core.RouteLiveness.CONFIRM_MS, bind)
            }
        } catch (e: kotlinx.coroutines.CancellationException) { physical.cancel(); throw e }
          catch (e: Exception) { false }
        val verdict = if (alive) com.vlesscardvpn.core.RouteLiveness.Verdict.ALIVE
            else com.vlesscardvpn.core.RouteLiveness.verdict(false, try { physical.await() }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { true })
        physical.cancel()
        if (BuildConfig.DEBUG) Log.i("E2E", "watchdog confirm verdict=$verdict")
        verdict
    }

    private fun recoverServerRoute() {
        sweepJob?.cancel(); sweepJob=null
        Actions.speedStatus.value=""
        standbyJob?.cancel(); standbyJob=null
        if (recoveryJob?.isActive == true || tun == null || Tunnel.socks == null) return
        recoveryStarted()
        recoveryJob = scope.launch {
            var attempt = 0
            val attempted=mutableSetOf<String>()
            var identity=Net.key(this@TunnelService) to Net.underlying(this@TunnelService)?.toString()
            var resetAt=android.os.SystemClock.elapsedRealtime()
            var waitedOffline=false
            var lastCatalogIds: Set<String> = Store.state.value.servers.mapTo(HashSet()) { it.id }
            var lastPhysical: Pair<String, String?>? = null
            while (tun != null && Tunnel.socks != null && Tunnel.status.value.state == Tunnel.State.CONNECTED) {
                // Reached only after confirmed failure (VoiceCallPolicy already protects uncertain calls).
                // A broken route must not wait forever merely because AudioManager still reports a call.
                if (!Actions.online()) {
                    healStatus("Сеть недоступна — VPN оставляет трафик заблокированным и повторит поиск")
                    waitedOffline=true
                    // 1.2.231: while the phone sleeps there is no point re-checking a dead network every second;
                    // asleep the offline wait stretches to 10 s, awake it stays 1 s.
                    // 1.2.267: the asleep offline wait stretches 10 s -> 30 s — a dozing phone's network does not
                    // come back under it, so every 10 s re-check only bought a CPU wake; on wake the first poll
                    // settles it, the awake RETRY_MS cadence is unchanged.
                    delay(if (asleep()) 30_000L else com.vlesscardvpn.core.VpnRecoveryPolicy.RETRY_MS)
                    continue
                }
                // 1.2.136: Android still reports INTERNET while the network itself is silent (lift, tunnel, an
                // exhausted mobile balance). Rescue would mark the running server dead and hop between servers
                // that cannot work either; wait instead, blaming nobody.
                val observedPath = Net.observation(this@TunnelService)
                val observedCore = core; val observedSocks = Tunnel.socks
                val reachable = physicalOk()
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!Net.matches(this@TunnelService, observedPath) || core !== observedCore || Tunnel.socks != observedSocks) {
                    // 1.2.232: a state flap re-check stretches to 5 s while the phone sleeps (awake stays at 500 ms).
// 1.2.263: the asleep flap re-check stretches 5 s -> 30 s — re-reading an unchanged state every 5 s
                    // all night only buys CPU wakes; on wake the first poll settles it, the awake 500 ms cadence is unchanged.
                    delay(if (asleep()) 30_000L else 500); continue
                }
                if (!reachable) {
                    healStatus("Сеть подключена, но интернета у неё нет — жду; серверы не помечаю нерабочими")
                    waitedOffline=true
                    // 1.2.224: while the phone sleeps there is no point polling a dead uplink every 2 s;
                    // asleep the outage wait stretches to 10 s, awake it stays 2 s.
                    // 1.2.267: the asleep outage wait stretches 10 s -> 30 s for the same reason — the dead
                    // uplink does not heal under a sleeping phone; the awake 2 s cadence is unchanged.
                    delay(if (asleep()) 30_000L else 2000)
                    continue
                }
                if (waitedOffline) {
                    val current=Tunnel.socks
                    val answers=current!=null && runCatching {
                        com.vlesscardvpn.core.CancellableProbe.run { bind ->
                            Tester.alive(current.port,com.vlesscardvpn.core.RouteLiveness.urls(Store.state.value.settings.testUrl),
                                com.vlesscardvpn.core.RouteLiveness.CONFIRM_MS,bind)
                        }
                    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(false)
                    if (!Net.matches(this@TunnelService, observedPath) || core !== observedCore || Tunnel.socks != observedSocks) {
// 1.2.263: the asleep flap re-check stretches 5 s -> 30 s — re-reading an unchanged state every 5 s
                    // all night only buys CPU wakes; on wake the first poll settles it, the awake 500 ms cadence is unchanged.
                        // 1.2.232: a state flap re-check stretches to 5 s while the phone sleeps (awake stays at 500 ms).
                    // 1.2.266: this second flap re-check (after the offline wait) was missed by the 1.2.263 pass that
                    // stretched the first one to 30 s: its comment already said 30 s but the delay still said 5 s;
                    // asleep the socket and network state do not change under it, so 5 s woke the CPU for nothing.
                    delay(if (asleep()) 30_000L else 500); continue
                    }
                    waitedOffline=false
                    if (answers && Tunnel.socks==current && Tunnel.status.value.state==Tunnel.State.CONNECTED) {
                        // The outage was the network, not the route: keep it, re-verify, let the watchdog continue.
                        if (BuildConfig.DEBUG) Log.i("E2E", "recovery network_back route_kept=true")
                        healStatus("Интернет вернулся — маршрут отвечает, перепроверяю…")
                        verifySoon(0,suspectedFailure=true)
                        break
                    }
                }
                healStatus(if (attempt == 0) "Сервер не отвечает — ищу рабочий VLESS-маршрут; прямого обхода нет" else "VLESS-маршрут не найден — повторяю поиск")
                val physical=Net.key(this@TunnelService) to Net.underlying(this@TunnelService)?.toString()
                val elapsed=android.os.SystemClock.elapsedRealtime()
                if(physical!=identity || elapsed<resetAt || elapsed-resetAt>=60_000L &&
                    Store.state.value.servers.filter(com.vlesscardvpn.core.AutoEligibility::vlessServer).all {it.id in attempted}) {
                    attempted.clear();identity=physical;resetAt=elapsed
                }
                val sampledCore=core;val auth=Tunnel.socks
                // Reuse a proven spare or alternate mask before opening a fresh TCP wave.
                // Keep bounded discovery for the case where no previous proof is usable.
                var found = try { recoveryCpuLease { Store.busy { Actions.linearRescue(usedServers, attempted=attempted, onStep={healStatus("Восстановление: $it")}) } } }
                    catch(e:kotlinx.coroutines.CancellationException) {throw e}
                    catch(e:Exception) {Log.w(TAG,"Auto recovery failed",e);0}
                if (found <= 0 && attempt >= 2) {
                    found = try { recoveryCpuLease { Store.busy { Actions.autoRescue(usedServers, 3, attempted=attempted, onStep={healStatus("Восстановление: $it")}, wave=attempt) } } }
                        catch(e:kotlinx.coroutines.CancellationException) {throw e}
                        catch(e:Exception) {Log.w(TAG,"Auto recovery (deep) failed",e);0}
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if(physical!=(Net.key(this@TunnelService) to Net.underlying(this@TunnelService)?.toString()) ||
                    core!==sampledCore || Tunnel.socks!=auth) continue
                if (found > 0) {
                    safeMasks = false
                    connectFails = 0
                    lock.withLock {
                        if (tun != null && Tunnel.status.value.state == Tunnel.State.CONNECTED && core===sampledCore &&
                            Tunnel.socks==auth && physical==(Net.key(this@TunnelService) to Net.underlying(this@TunnelService)?.toString())) connect(soft = true, reason = SoftReason.AUTO_RESCUE)
                    }
                    // 1.2.234: the old literal-string match saw only a still-pending check. A check that
                    // completed between the reconnect and this read (checkOk set) made the recovery loop
                    // treat a verified-good route as unconfirmed and keep scanning; now any CONNECTED status
                    // whose check has not failed (pending or passed) ends the recovery loop.
                    val stNow = Tunnel.status.value
                    val awaitingVerification = stNow.state == Tunnel.State.CONNECTED &&
                        (stNow.check == "Проверяю интернет…" || stNow.checkOk != false)
                    if (BuildConfig.DEBUG) Log.i("E2E", "recovery applied awaiting_verification=$awaitingVerification")
                    if (awaitingVerification) break
                }
                attempt++
                // A refreshed catalog or a network change brings new material: retry at the fast
                // pace at once. An outage where nothing changed backs off, so a settled failure
                // stops burning battery on identical full scans every second.
                val idsNow = Store.state.value.servers.mapTo(HashSet()) { it.id }
                val catalogChanged = idsNow != lastCatalogIds
                lastCatalogIds = idsNow
                val networkChanged = lastPhysical != null && physical != lastPhysical
                lastPhysical = physical
                val wait = com.vlesscardvpn.core.RescueRetryPolicy.delayMs(attempt, catalogChanged, networkChanged)
                healStatus("Рабочего VLESS-сервера пока нет. Трафик остаётся заблокированным; повторный поиск через ${com.vlesscardvpn.core.RescueRetryPolicy.describe(wait)}")
                delay(wait)
            }
        }
    }

    private fun heal() {
        val st = Store.state.value
        if (healJob?.isActive == true) return
        if (st.settings.mode == Mode.AUTO) {
            if (BuildConfig.DEBUG) Log.i("E2E", "recovery request=heal")
            recoverServerRoute()
            return
        }
        if (!st.settings.autoHeal) return
        val servers = usedServers.filter(com.vlesscardvpn.core.AutoEligibility::vlessServer)
        if (servers.isEmpty()) return
        healJob = scope.launch {
            if (!Actions.online() || !physicalOk()) {
                healStatus("Нет интернета у самой сети — маршрут через VLESS оставлен без прямого обхода")
                delay(20_000)
                // 1.2.136: a plain verifySoon(0) was usually not due yet (the failed check ran <30 s ago), and with
                // no watchdog running nothing looked at the route again until the screen turned on.
                verifySoon(0, suspectedFailure = true)
                watchdog()
                return@launch
            }
            val reachable = healStep == 0 && servers.take(5).any { Tester.tcpOne(it.address, it.port, 1500) > 0 }
            healStep++
            if (reachable && healStep == 1 && Actions.nextMasks(servers)) {
                healStatus("Проверяю следующую маскировку VLESS-сервера…")
            } else {
                healStatus("Ищу рабочую маскировку для выбранного VLESS-сервера…")
                runCatching { Store.busy { Actions.doFindMasks(servers, 24) } }
            }
            val stillWorking = Store.state.value.servers.filter { server -> server.id in servers.map { it.id }.toSet() && Store.state.value.state(server).works }
            if (stillWorking.isEmpty()) {
                healStatus("Выбранный сервер не восстановлен. Трафик не отправляется напрямую; выберите другой сервер или Авто.")
                return@launch
            }
            delay(500)
            lock.withLock { connect(soft = true, reason = SoftReason.HEAL) }
        }
    }

    /** Observe physical networks, not only the VPN default. Wi-Fi→Wi-Fi can also change link properties. */
    private fun watchNetwork() {
        if (netCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val initial = Net.underlying(this)
        validationWake.reset()
        initial?.let { validationWake.observe(it.toString(), it.toString(),
            cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) }
        curNet = initial
        handoff.seed(initial?.let { NetworkHandoff.Snapshot(it.toString(), Net.key(this, it), Net.pathRevision(this,it)) })
        // 1.2.195: capabilities events fire on every bandwidth-estimate tick (tens per minute on modern Android);
        // queue the refresh only when the transport set of this network actually changed — validation recovery is
        // handled by the wake above, and a same-network refresh was always an early-return churn anyway.
        val lastCapsTransports = java.util.concurrent.ConcurrentHashMap<String, String>()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = queueNetworkRefresh()
            override fun onLost(network: Network) {
                // 1.2.199: a lost network's transports entry stays in the map forever (one entry per
                // Wi-Fi/cellular cycle) and a stale entry would suppress a refresh if the same handle
                // reappeared — drop it on loss, then queue the refresh as before.
                lastCapsTransports.remove(network.toString())
                queueNetworkRefresh()
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val selected = Net.underlying(this@TunnelService)?.toString()
                if (validationWake.observe(network.toString(), selected, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)))
                    networkWakeSignals.trySend(Unit) // hint only: the normal SOCKS and physical probes still decide
                val caps_ = caps
                val transports = listOf(
                    caps_.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    caps_.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                    caps_.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                    caps_.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH),
                    caps_.hasTransport(NetworkCapabilities.TRANSPORT_LOWPAN)
                ).joinToString(",")
                if (lastCapsTransports[network.toString()] != transports) {
                    lastCapsTransports[network.toString()] = transports
                    queueNetworkRefresh()
                }
            }
            override fun onLinkPropertiesChanged(network: Network, links: LinkProperties) = queueNetworkRefresh()
        }
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        runCatching { cm.registerNetworkCallback(request, cb); netCallback = cb }
            .onFailure { Log.w(TAG, "physical network observer registration failed", it) }
    }

    private fun queueNetworkRefresh() {
        val signal = networkSignal.incrementAndGet()
        val waitMs = networkRefreshWindow.delayMs(android.os.SystemClock.elapsedRealtime())
        networkRefreshJob?.cancel()
        networkRefreshJob = scope.launch {
            delay(waitMs) // 100ms quiet period, bounded to 250ms from the first callback
            if (networkSignal.get() != signal || netCallback == null) return@launch
            networkRefreshWindow.reset()
            val network = Net.underlying(this@TunnelService)
            val profile = network?.let { Net.key(this@TunnelService, it) }
            val snapshot = network?.let { NetworkHandoff.Snapshot(it.toString(), profile!!, Net.pathRevision(this@TunnelService,it)) }
            // 1.2.136: the same network merely gained a path element (an IPv6 prefix after IPv4, a second address):
            // established connections are untouched — nothing is cancelled, reset or reconnected.
            if (handoff.adopt(snapshot)) { if (BuildConfig.DEBUG) Log.i("E2E", "handoff adopted=extension"); return@launch }
            val change = handoff.update(snapshot) ?: return@launch
            if (BuildConfig.DEBUG) Log.i("E2E", "handoff delta handle=${change.handleChanged} profile=${change.profileChanged} path=${change.pathChanged} presence=${change.presenceChanged} state=${Tunnel.status.value.state}")
            // Carry endpoints only as unverified candidate hints, never their old-network samples.
            val previousCandidates=(usedServers+chainReserves.candidateServers()).distinctBy {it.id}.take(8)
            cancelChainSearch()
            curNet = network
            runCatching { setUnderlyingNetworks(network?.let { arrayOf(it) }) }
            netJob?.cancel(); checkJob?.cancel(); healJob?.cancel(); recoveryJob?.cancel(); optJob?.cancel(); scoutJob?.cancel(); standbyJob?.cancel()
            watchJob?.cancel(); coverJob?.cancel(); serviceJob?.cancel(); liveJob?.cancel(); torJob?.cancel(); torJob = null
            torBridgeRefreshJob?.cancel(); torBridgeRefreshJob = null
            clearTorCountry(); com.vlesscardvpn.core.TorBootstrapStatus.clear()
            com.vlesscardvpn.tor.TorCard.invalidateStartup()
            Actions.cancelForNetworkChange()
            if (!change.online) {
                com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.NETWORK)
                val current = Tunnel.status.value
                if (current.state == Tunnel.State.CONNECTED) Tunnel.status.value = current.copy(
                    check = "Сеть пропала — жду новую, её отсутствие не портит обучение серверов", checkOk = null)
                return@launch
            }
            val family=Net.family(profile.orEmpty())
            val recoveryText=com.vlesscardvpn.core.NetworkRecoveryPresentation.message(family)
            healStatus(recoveryText)
            com.vlesscardvpn.core.BackgroundOptimization.show(com.vlesscardvpn.core.BackgroundOptimization.Stage.NETWORK)
            runCatching { foreground(recoveryText) }
            netChangedAt = android.os.SystemClock.elapsedRealtime(); netHardDone = false
            netJob = scope.launch reconnect@ {
                // The callback window already coalesced link setup; no second fixed sleep.
                if (!handoff.valid(change.revision)) return@reconnect
                val state = Tunnel.status.value.state
                if (state != Tunnel.State.CONNECTED && state != Tunnel.State.CONNECTING) return@reconnect
                healStep = 0; dpiHeals = 0; connectFails = 0; safeMasks = false
                healStatus(recoveryText)
                val automatic=com.vlesscardvpn.tor.TorConnectionPolicy.needsAutoSearch(Store.state.value.settings)
                var recheckPassed=false
                if (automatic) {
                    Actions.recallNet(profile!!)
                    // The running route races the isolated wave: when it already works here, no discovery restart.
                    val live: suspend (String) -> com.vlesscardvpn.model.Server? = { net -> liveHandoffProbe(net, change.revision) }
                    recheckPassed=runCatching { Actions.quickRecheck(previousCandidates, live) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(false)
                }
                if (!handoff.valid(change.revision)) return@reconnect
                if (com.vlesscardvpn.core.NetworkRecoveryPolicy.restartDiscovery(automatic,tun != null,recheckPassed)) {
                    Actions.autoConnect {
                        val current=Tunnel.status.value.state
                        if (handoff.valid(change.revision) && (current == Tunnel.State.CONNECTING || current == Tunnel.State.CONNECTED))
                            start(this@TunnelService)
                    }
                    return@reconnect
                }
                lock.withLock {
                    if (handoff.valid(change.revision)) {
                        Log.i("E2E", "physical network changed → applying new profile")
                        connect(soft = true, reason = SoftReason.HANDOFF)
                    }
                }
            }
        }
    }

    /**
     * [com.vlesscardvpn.core.LiveHandoffProbe]: one bounded HTTPS+services probe through the running single route
     * after a physical handoff. Its fresh result for the new network lets the soft reconnect keep the route at once.
     */
    private suspend fun liveHandoffProbe(net: String, revision: Long): com.vlesscardvpn.model.Server? {
        val st = Store.state.value
        val auth = Tunnel.socks ?: return null
        val sampledCore = core ?: return null
        val variant = usedVariants.singleOrNull() ?: return null
        val server = variant.first
        val mask = variant.second?.id.orEmpty()
        if (!com.vlesscardvpn.core.LiveHandoffProbe.eligible(st.settings.mode == Mode.AUTO, usedServers.size, usedChain != null,
                usedTorRoute, warpChained, st.settings.mux || variant.second?.mux == true)) return null
        if (st.servers.none { it.toJson().toString() == server.toJson().toString() } || !com.vlesscardvpn.core.AutoEligibility.vlessServer(server)) return null
        if (!com.vlesscardvpn.core.LiveHandoffProbe.maskAllowed(st.state(server), net, mask)) return null
        val profile = com.vlesscardvpn.core.AutoCheckProfile.of(st.settings.autoChecks)
        val limit = com.vlesscardvpn.core.AutoLatencyPolicy.MAX_MS
        val started = System.currentTimeMillis()
        val p = com.vlesscardvpn.core.CancellableProbe.run { bind ->
            Tester.probeSocks(auth.port, st.settings.testUrl, big = false, youtube = false, telegram = true, attempts = 1,
                budgetMs = com.vlesscardvpn.core.LiveHandoffProbe.BUDGET_MS, autoChecks = profile, user = auth.user, pass = auth.pass, onCancel = bind)
        }
        if (core !== sampledCore || Tunnel.socks != auth || !handoff.valid(revision) || Net.key(this) != net) return null
        if (com.vlesscardvpn.core.AutoChecks.current != profile || com.vlesscardvpn.core.AutoLatencyPolicy.MAX_MS != limit) return null
        val accepted = com.vlesscardvpn.core.LiveHandoffProbe.accepted(p, profile, limit)
        if (BuildConfig.DEBUG) Log.i("E2E", "handoff live_probe accepted=$accepted ms=${p.realMs} tg=${p.tgOk}")
        if (!accepted) return null
        var committed = false
        Store.setState(server.id) { old -> com.vlesscardvpn.core.LiveHandoffProbe.commit(old, p, profile, net, mask, started, System.currentTimeMillis()).also { committed = it !== old } }
        return server.takeIf { committed }
    }

    private fun teardown(error: String?, keepTun: Boolean = false) {
        maintenanceJob?.cancel(); maintenanceJob = null
        com.vlesscardvpn.core.ConnectionPassport.clear()
        com.vlesscardvpn.core.BackgroundOptimization.clear()
        if (error != null) com.vlesscardvpn.core.SessionHold.clear()
        if (BuildConfig.DEBUG) Log.i("E2E", "teardown state=${Tunnel.status.value.state} keepTun=$keepTun reason=${if(error == null) "restart" else if(error.isEmpty()) "stop" else "error"}")
        chainJob?.cancel();chainJob=null;usedChain=null
        if(error != null || !keepTun) { chainReserves.clear();chainChoice=null;chainEpoch.incrementAndGet() }
        torJob?.cancel(); torJob = null
        torBridgeRefreshJob?.cancel(); torBridgeRefreshJob = null
        clearTorCountry(); com.vlesscardvpn.core.TorBootstrapStatus.clear()
        com.vlesscardvpn.tor.TorCard.invalidateStartup()
        if (error != null) com.vlesscardvpn.tor.TorCard.stopEmbedded()
        if (!keepTun) runCatching { com.vlesscardvpn.core.Traffic.tick() }
        liveJob?.cancel()
        startupCheck?.cancel(); startupCheck=null
        seriesJob?.cancel(); seriesJob=null; VpnSeries.live.value=null
        scoutJob?.cancel(); scoutJob=null
        standbyJob?.cancel(); standbyJob=null; standbyAttemptAt=null
        sweepJob?.cancel(); sweepJob=null
        maskAttempt=null
        Actions.readyMask.value=null
        Actions.readyReserves.value=0
        Actions.speedStatus.value=""
        if (!keepTun) sweepPath=null
        sessionMeterJob?.cancel(); sessionMeterJob=null
        qualityVerifyJob?.cancel(); qualityVerifyJob=null
        checkJob?.cancel(); watchJob?.cancel(); coverJob?.cancel(); serviceJob?.cancel(); if (error != null) netJob?.cancel()
        if (error != null) { hardRestartJob?.cancel(); healJob?.cancel(); recoveryJob?.cancel() }
        if (error != null) optJob?.cancel()
        if (error != null) {
            netCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
            netCallback = null; curNet = null
            networkRefreshJob?.cancel(); networkSignal.incrementAndGet(); networkRefreshWindow.reset(); handoff.reset()
            validationWake.reset(); networkWakeSignals.tryReceive()
        }
        // Always dispose sessions tied to the old SOCKS core, including soft recovery.
        // stop() joins the native worker; only the VpnService owns/closes the retained TUN fd.
        TProxyService.stop()
        com.vlesscardvpn.core.MaskRuntimeEvidence.stop(keepTun,error?.isNotEmpty()==true)
        core?.stop(); core = null; Tunnel.wireguardKeys = emptySet(); Tunnel.torUplink = null
        dpi?.close(); dpi = null; Tunnel.byeDpiPort = null
        if (!keepTun) { Tunnel.socks = null; runCatching { tun?.close() }; tun = null }
        if (error != null) {
            Tunnel.status.value = if (error.isEmpty()) Tunnel.Status() else Tunnel.Status(Tunnel.State.ERROR, error)
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    private fun randomPort(): Int {
        val rnd = SecureRandom()
        repeat(20) {
            val p = 20000 + rnd.nextInt(40000)
            if (runCatching { ServerSocket(p, 1, InetAddress.getByName("127.0.0.1")).close() }.isSuccess) return p
        }
        return ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    }

    private fun randomToken(): String {
        val abc = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = SecureRandom()
        return String(CharArray(20) { abc[rnd.nextInt(abc.length)] })
    }

    private var liveJob: Job? = null

    /** Speed right in the notification (every 10 s, only with the screen on — nothing runs while the phone sleeps). */
    private fun liveNotification(route: String) {
        liveJob?.cancel()
        if (Store.state.value.settings.quietNotification || !Store.state.value.settings.notifSpeed) return
        liveJob = scope.launch {
            val uid = android.os.Process.myUid()
            var rx = android.net.TrafficStats.getUidRxBytes(uid); var tx = android.net.TrafficStats.getUidTxBytes(uid); var t = System.nanoTime()
            while (Tunnel.status.value.state == Tunnel.State.CONNECTED) {
                delay(30_000)
                if (!(getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: true)) {
                    com.vlesscardvpn.core.PhonePower.state.first { it.screenInteractive }
                    rx = android.net.TrafficStats.getUidRxBytes(uid); tx = android.net.TrafficStats.getUidTxBytes(uid); t = System.nanoTime(); continue
                }
                if (Tunnel.pausedUntil.value > 0) continue
                val r2 = android.net.TrafficStats.getUidRxBytes(uid); val t2x = android.net.TrafficStats.getUidTxBytes(uid); val now = System.nanoTime()
                val ms = ((now - t) / 1_000_000).coerceAtLeast(1)
                val down = ((r2 - rx) * 8 / ms).toInt().coerceAtLeast(0); val up = ((t2x - tx) * 8 / ms).toInt().coerceAtLeast(0)
                rx = r2; tx = t2x; t = now
                runCatching { foreground("↓ ${Actions.mbps(down)} ↑ ${Actions.mbps(up)} · $route") }
            }
        }
    }

    private val RECOVERY_NOTIFICATION=22802
    private fun recoveryStarted() {
        val alert=recoveryAlert.begin(android.os.SystemClock.elapsedRealtime())
        if(alert!=com.vlesscardvpn.core.RecoveryAlertPolicy.Alert.NONE)
            recoveryNotice("Проблема соединения — ищу рабочий маршрут и переподключаю VPN",alert==com.vlesscardvpn.core.RecoveryAlertPolicy.Alert.SOUND)
    }
    /** Best effort: OS notification permissions, channel settings and Do Not Disturb are respected. */
    private fun recoveryNotice(text:String,sound:Boolean) {
        runCatching {
            val nm=getSystemService(NotificationManager::class.java)
            if(!nm.areNotificationsEnabled()) return
            if(Build.VERSION.SDK_INT>=33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED) return
            val quiet=Store.state.value.settings.quietNotification
            val audible=sound && !quiet
            val channel=if(audible) "vpn-recovery-alerts-v1" else "vpn-recovery-status-v1"
            if(Build.VERSION.SDK_INT>=26) {
                val ch=NotificationChannel(channel,if(audible) "Сбой VPN со звуком" else "Состояние восстановления VPN",if(audible) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_LOW)
                ch.description="Уведомления об эпизоде восстановления, не о каждой проверке сервера"
                ch.setSound(if(audible) android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION) else null,
                    android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION).build())
                nm.createNotificationChannel(ch)
            }
            val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
            val builder=(if(Build.VERSION.SDK_INT>=26) Notification.Builder(this,channel) else @Suppress("DEPRECATION") Notification.Builder(this))
                .setSmallIcon(android.R.drawable.ic_lock_lock).setContentTitle(if(quiet) "Синхронизация" else "VLESS Card")
                .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true).setOnlyAlertOnce(!sound || quiet)
                .setCategory(Notification.CATEGORY_STATUS)
            if(Build.VERSION.SDK_INT<26 && sound && !quiet) builder.setDefaults(Notification.DEFAULT_SOUND)
            nm.notify(RECOVERY_NOTIFICATION,builder.build())
        }
    }

    private fun foreground(text: String, paused: Boolean = false) {
        val quiet = Store.state.value.settings.quietNotification
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "VPN", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, TunnelService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this))
            .setSmallIcon(if (quiet) android.R.drawable.stat_notify_sync_noanim else android.R.drawable.ic_lock_lock)
            .setContentTitle(if (quiet) "Синхронизация" else "VLESS Card").setContentText(if (quiet) "Активно" else text)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .apply {
                if (paused) addAction(Notification.Action.Builder(null, "Включить сейчас",
                    PendingIntent.getService(this@TunnelService, 3, Intent(this@TunnelService, TunnelService::class.java).setAction(ACTION_START), PendingIntent.FLAG_IMMUTABLE)).build())
                else addAction(Notification.Action.Builder(null, "Пауза 5 мин",
                    PendingIntent.getService(this@TunnelService, 2, Intent(this@TunnelService, TunnelService::class.java).setAction(ACTION_PAUSE), PendingIntent.FLAG_IMMUTABLE)).build())
            }
            .addAction(Notification.Action.Builder(null, "Отключить", stop).build()).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
    }
}
