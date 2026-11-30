package com.vlesscardvpn.core

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * «Под приложение»: sees which app is open (usage access) and tunes the VPN for it:
 * Gemini/ChatGPT/Claude/Spotify… → servers of a country where the service works (and GPS there, if allowed);
 * YouTube → «Ускорить YouTube» once per network. Rule-based, runs on the phone, no network calls of its own.
 */
object AppWatch {
    data class Need(val title: String, val avoid: Set<String> = emptySet(), val youtube: Boolean = false)

    val AI_BAD = setOf("RU", "BY", "CN", "HK", "MO", "IR", "KP", "SY", "CU", "VE")
    private val MEDIA_BAD = setOf("RU", "BY", "CN", "IR", "KP", "SY", "CU")
    /** AI services: always through the servers (never direct / DPI bypass), even with «Через VPN только…». */
    val AI_DOMAINS = listOf("domain:gemini.google.com", "domain:gemini.google", "domain:bard.google.com", "domain:aistudio.google.com",
        "domain:ai.google.dev", "domain:generativelanguage.googleapis.com", "domain:alkalimakersuite-pa.clients6.google.com",
        "domain:proactivebackend-pa.googleapis.com", "domain:robinfrontend-pa.googleapis.com", "domain:geller-pa.googleapis.com",
        "domain:assistant-s3-pa.googleapis.com", "domain:notebooklm.google", "domain:notebooklm.google.com", "domain:labs.google",
        "domain:deepmind.google", "domain:openai.com", "domain:chatgpt.com", "domain:oaistatic.com", "domain:oaiusercontent.com",
        "domain:anthropic.com", "domain:claude.ai", "domain:perplexity.ai", "domain:copilot.microsoft.com", "domain:x.ai", "domain:grok.com")
    val PREFER = listOf("US", "NL", "DE", "FI", "GB", "FR", "SE", "PL", "CA", "JP", "SG")

    val PROFILES: Map<String, Need> = mapOf(
        "com.google.android.apps.bard" to Need("Gemini", AI_BAD),
        "ai.x.grok" to Need("Grok", AI_BAD),
        "com.openai.chatgpt" to Need("ChatGPT", AI_BAD),
        "com.anthropic.claude" to Need("Claude", AI_BAD),
        "com.microsoft.copilot" to Need("Copilot", AI_BAD),
        "ai.perplexity.app.android" to Need("Perplexity", AI_BAD),
        "com.spotify.music" to Need("Spotify", MEDIA_BAD),
        "com.netflix.mediaclient" to Need("Netflix", MEDIA_BAD),
        "com.google.android.youtube" to Need("YouTube", youtube = true),
        "com.google.android.apps.youtube.music" to Need("YouTube Music", youtube = true),
        "app.revanced.android.youtube" to Need("YouTube", youtube = true),
    )

    /**
     * «Сторож сервисов»: Telegram MTProto / YouTube media / web for other apps. Checks go through the
     * tunnel (on opening and every 2 min); if it doesn't load twice in a row, other working servers are selected.
     */
    data class Guard(val title: String, val url: String)
    val GUARDS: Map<String, Guard> = mapOf(
        "com.google.android.apps.bard" to Guard("Gemini", "https://gemini.google.com/"),
        "com.openai.chatgpt" to Guard("ChatGPT", "https://chatgpt.com/"),
        "com.anthropic.claude" to Guard("Claude", "https://claude.ai/"),
        "org.telegram.messenger" to Guard("Telegram", "https://web.telegram.org/"),
        "org.telegram.messenger.web" to Guard("Telegram", "https://web.telegram.org/"),
        "org.thunderdog.challegram" to Guard("Telegram X", "https://web.telegram.org/"),
        "org.telegram.plus" to Guard("Telegram", "https://web.telegram.org/"),
        "com.whatsapp" to Guard("WhatsApp", "https://web.whatsapp.com/"),
        "com.whatsapp.w4b" to Guard("WhatsApp", "https://web.whatsapp.com/"),
        "com.instagram.android" to Guard("Instagram", "https://www.instagram.com/"),
        "com.facebook.katana" to Guard("Facebook", "https://www.facebook.com/"),
        "com.discord" to Guard("Discord", "https://discord.com/api/v9/gateway"),
        "com.twitter.android" to Guard("X", "https://x.com/"),
        "com.zhiliaoapp.musically" to Guard("TikTok", "https://www.tiktok.com/"),
        "com.ss.android.ugc.trill" to Guard("TikTok", "https://www.tiktok.com/"),
        "com.google.android.youtube" to Guard("YouTube", "https://www.youtube.com/"),
        "app.revanced.android.youtube" to Guard("YouTube", "https://www.youtube.com/"),
        "com.google.android.apps.youtube.music" to Guard("YouTube Music", "https://music.youtube.com/"),
        "com.openai.chatgpt" to Guard("ChatGPT", "https://chatgpt.com/"),
        "com.google.android.apps.bard" to Guard("Gemini", "https://gemini.google.com/"),
        "com.spotify.music" to Guard("Spotify", "https://open.spotify.com/"),
        "com.reddit.frontpage" to Guard("Reddit", "https://www.reddit.com/"),
        "com.viber.voip" to Guard("Viber", "https://www.viber.com/"),
        "com.linkedin.android" to Guard("LinkedIn", "https://www.linkedin.com/"),
        "com.android.chrome" to Guard("Google", "https://www.google.com/"),
        "com.google.android.googlequicksearchbox" to Guard("Google", "https://www.google.com/"),
        "com.sec.android.app.sbrowser" to Guard("Google", "https://www.google.com/"),
        "com.yandex.browser" to Guard("Google", "https://www.google.com/"),
        "org.mozilla.firefox" to Guard("Google", "https://www.google.com/"),
    )

    /** What the guard does after [fails] failed checks in a row: "wait", "switch" (others work) or "rescue" (nothing else). */
    fun guardDecide(fails: Int, others: Int, tunnelOk: Boolean?, sinceAction: Long): String = when {
        fails < 2 -> "wait"
        tunnelOk == false -> "wait" // the whole tunnel is down — the autopilot's «fix» handles that
        sinceAction < 3 * 60_000L -> "wait" // just switched: give the new servers a moment
        others > 0 -> "switch"
        sinceAction > 10 * 60_000L -> "rescue"
        else -> "wait"
    }
    private val guardAt = HashMap<String, Long>(); private var guardFails = 0; private var guardAction = 0L
    /** Service → servers it opened through last time: tried first when it breaks again. */
    private val guardGood = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
    /** Spare servers in the order to try: the ones this service worked through before, then the rest. */
    fun guardOrder(others: List<com.vlesscardvpn.model.Server>, good: Set<String>?): List<com.vlesscardvpn.model.Server> {
        val g = others.filter { good != null && it.id in good }
        return if (g.isNotEmpty()) g else others
    }

    /** Native apps are not tested by opening their marketing/web pages. */
    private fun serviceAnswer(g: Guard, port: Int): Pair<Boolean?, String> = when {
        g.title.startsWith("Telegram") -> TelegramProbe.check(port) to "MTProto"
        g.title.startsWith("YouTube") -> Tester.youtubeAccess(port).ok to "веб-доступ YouTube"
        else -> Tester.site(g.url, port).let { it.answers to it.result }
    }

    private suspend fun guard(pkg: String, g: Guard, opened: Boolean, reconnect: () -> Unit) {
        val context = appCtx ?: return
        if (PhonePower.isVoiceCallActive(context)) return
        val now = System.currentTimeMillis()
        if (!opened && now - (guardAt[pkg] ?: 0) < 120_000L) return
        if (Actions.progress.value.running) return
        guardAt[pkg] = now
        val port = Tunnel.socks?.port ?: return
        val network = appCtx?.let { Net.key(it) }
        val handle = appCtx?.let { Net.underlying(it)?.toString() }
        fun stillCurrent() = Tunnel.socks?.port == port && network == appCtx?.let { Net.key(it) } &&
            handle == appCtx?.let { Net.underlying(it)?.toString() }
        var p = withContext(Dispatchers.IO) { serviceAnswer(g, port) }
        if (p.first == false) { delay(1500); if (!stillCurrent()) return; p = withContext(Dispatchers.IO) { serviceAnswer(g, port) } }
        if (!stillCurrent()) return
        if (p.first == null) { guardFails = 0; return } // consent/cipher/insufficient budget is not a failed route
        guardFails = if (p.first == true) 0 else guardFails + 1
        if (p.first == true) { guardGood[g.title] = Store.state.value.selected.map { it.id }.toSet(); return }
        // does anything open through the tunnel? If not, it's the whole connection — the watchdog/autopilot handle that
        val control = withContext(Dispatchers.IO) { Tester.site(Store.state.value.settings.testUrl, port) }
        if (!control.answers || !stillCurrent()) { guardFails = 0; return }
        val st = Store.state.value
        val cur = st.selected.map { it.id }.toSet()
        // old «works» marks lie: switch only to servers that pass a check right now (never to a dead one)
        val others = st.servers.filter { it.id !in cur && st.state(it).works }.let { l ->
            if (l.isEmpty()) l else Actions.verified(guardOrder(l, guardGood[g.title]) + Actions.preferred(st, l).sortedBy { st.state(it).score }, 8, sort = false) }
        if (!stillCurrent()) return
        when (guardDecide(maxOf(guardFails, 2), others.size, Tunnel.status.value.checkOk, now - guardAction)) {
            "switch" -> {
                guardAction = now; guardFails = 0
                val n = Actions.selectBest(5, close = true, among = others)
                if (n > 0) {
                    reconnect(); say("${g.title} не открывался через текущие серверы (${p.second}) — переключил на $n других")
                    delay(10_000)
                    val ok = withContext(Dispatchers.IO) { serviceAnswer(g, Tunnel.socks?.port ?: port).first }
                    if (ok == true) say("${g.title} теперь открывается") else guardAt[pkg] = 0 // next check right away
                }
            }
            "rescue" -> {
                guardAction = now; guardFails = 0
                say("${g.title} не открывается, а других рабочих серверов нет — ищу маскировку, оживляю серверы за Cloudflare, обновляю подписки")
                withContext(Dispatchers.Main) { Actions.fixAll { reconnect() } }
            }
        }
    }

    /** Country to switch to for this app, or null when the current servers already fit (or nothing better works). */
    fun decide(need: Need, current: List<String>, available: List<Pair<String, Int>>, remembered: String? = null): String? {
        if (need.avoid.isEmpty()) return null
        val bad = current.isEmpty() || current.any { it in need.avoid } || current.all { it.isEmpty() }
        if (!bad) return null
        val ok = available.filter { it.first.isNotEmpty() && it.first !in need.avoid && it.second > 0 }
        if (remembered != null && ok.any { it.first == remembered }) return remembered
        return PREFER.firstOrNull { p -> ok.any { it.first == p } } ?: ok.maxByOrNull { it.second }?.first
    }

    /** Country for the fake GPS: the chosen «Страна», otherwise the first known country among the servers in use. */
    fun gpsCountry(chosen: String, current: List<String>): String = chosen.ifEmpty { current.firstOrNull { it.isNotEmpty() } ?: "" }

    /**
     * «Автопилот помощника»: what to do now. fails = checks in a row that said «no internet»; heavy = slow mask in use.
     * "fix" → «Починить» (servers, masks, DPI), "lighten" → light masks; rate-limited so it never fights the user.
     */
    fun pilot(fails: Int, heavy: Boolean, busy: Boolean, sinceFix: Long, sinceLight: Long, sinceEvolve: Long = 0, slow: Boolean = false, sinceSpeedup: Long = 0): String? = when {
        busy -> null
        fails >= 2 && sinceFix > 3 * 60_000L -> "fix"
        heavy && sinceLight > 3600_000L -> "lighten"
        slow && sinceSpeedup > 90 * 60_000L -> "speedup"
        fails == 0 && sinceEvolve > 2 * 3600_000L -> "evolve"
        else -> null
    }
    private var evoN = 0
    @Volatile var ecoOn = false; private set
    /** Battery saver on, or under 20 % and not charging. */
    private fun lowPower(): Boolean = runCatching {
        val ctx = appCtx!!
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
        eco(pm.isPowerSaveMode, bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY), bm.isCharging)
    }.getOrDefault(false)
    fun eco(saver: Boolean, percent: Int, charging: Boolean) = saver || !charging && percent in 1..19
    private var lastLatency = System.currentTimeMillis() - 10 * 60_000L; private var slowMs = 0
    private var lastRevive = System.currentTimeMillis() - 330 * 60_000L // first try ~30 min after start
    private var lastFreeze = System.currentTimeMillis() - 110 * 60_000L
    private var fails = 0; private var lastFix = 0L; private var lastLight = 0L; private var pilotAt = -60000L
    private var lastSpeedup = 0L; private var lastSpeedCheck = System.currentTimeMillis() - 40 * 60_000L // first speed check ~5 min after start
    @Volatile var lastMbps = 0.0
    private var evolveNet = ""
    private var lastEvolve = System.currentTimeMillis() - 100 * 60_000L // first evolution ~20 min after start
    /** What the autopilot did (newest first): time + text, shown in «Помощник». */
    val journal = MutableStateFlow<List<Pair<Long, String>>>(emptyList())

    private var powerReason = ""
    private fun powerNote(plan: PowerPolicy.Plan) {
        val reason = plan.reason.substringBefore(": ")
        if (reason != powerReason) { powerReason = reason; say("Нагрузка VPN: ${plan.reason}. Самовосстановление остаётся включено") }
    }

    private suspend fun autopilot(reconnect: () -> Unit, maintenanceReconnect: () -> Unit, connectedAt: () -> Long) {
        val elapsed = android.os.SystemClock.elapsedRealtime()
        if (elapsed - pilotAt < 60000) return
        pilotAt = elapsed
        val plan = appCtx?.let { PhonePower.refresh(it) } ?: return
        powerNote(plan)
        val optionalAllowed = MaintenanceReconnectPolicy.mayProbe(elapsed, connectedAt(), plan.allowed)
        if (optionalAllowed) appCtx?.let { Updater.check(ctx = it); CloudSync.auto(it) } // hourly APK checks / 3 h private sync while VPN monitoring runs
        // battery saver on or < 20 %: only what keeps the internet working (fix, switching) — no evolution, revival,
        // freeze/latency/speed checks; they come back when the phone charges
        val eco = !optionalAllowed
        if (MaintenanceReconnectPolicy.mayProbe(elapsed, connectedAt(), plan.allowLight)) appCtx?.let { Report.auto(it) } // shared cloud: pull what all phones learned, send this one's report
        ecoOn = eco
        val s = Tunnel.status.value
        fails = if (s.checkOk == false) fails + 1 else 0
        if (VoiceCallPolicy.deferRepair(plan.voiceCallActive, fails)) return
        val now = System.currentTimeMillis()
        // new network: masks that passed elsewhere may not pass here — evolve here ~15 min later instead of waiting 2 h
        val net = appCtx?.let { runCatching { Net.key(it) }.getOrNull() }.orEmpty()
        if (net.isNotEmpty() && net != evolveNet) lastFreeze = now - 110 * 60_000L // new network: freeze check in ~10 min
        // mobile «заморозка» (TSPU stops downloads from hosting IPs after ~16 KB): 256 KB through the tunnel every 2 h
        if (!ecoOn && net.startsWith("Моб.") && now - lastFreeze > 2 * 3600_000L && fails == 0 && !Actions.progress.value.running) {
            lastFreeze = now
            Tunnel.socks?.port?.let { p ->
                if (Diagnose.freeze(p) == Diagnose.Freeze.FROZEN && now - lastSpeedup > 30 * 60_000L) {
                    lastSpeedup = now
                    say("Автопилот: в этой сети загрузка через сервер замирает после ~16 КБ («заморозка» ТСПУ) — ищу сервер и маску, где этого нет")
                    withContext(Dispatchers.Main) { Actions.boostYoutube(maintenanceReconnect) }
                }
            }
        }
        if (net.isNotEmpty() && net != evolveNet) { evolveNet = net; lastEvolve = minOf(lastEvolve, now - (if (Store.summary.value.mask.isEmpty()) 117 else 105) * 60_000L) } // no mask known here: search in ~3 min
        // dead servers behind Cloudflare: quietly try them on other edge addresses every 6 h (the list grows by itself)
        if (!ecoOn && now - lastRevive > 6 * 3600_000L && fails == 0 && !Actions.progress.value.running && !Thermal.cooling) {
            lastRevive = now
            val dead = Actions.deadCdn()
            if (dead.isNotEmpty()) { val n = Actions.doRevive(dead, 6); if (n > 0) say("Автопилот: ожило $n нерабочих серверов за Cloudflare (на других адресах, пометка «· CDN») — теперь они в запасе") }
        }
        // light speed check (4 s) every 45 min, only on unmetered networks (Wi-Fi) — mobile data is not spent on it
        var slow = false
        if (!ecoOn && now - lastSpeedCheck > 45 * 60_000L && fails == 0 && !Actions.progress.value.running && unmetered()) {
            lastSpeedCheck = now
            val port = Tunnel.socks?.port
            if (port != null) { lastMbps = withContext(Dispatchers.IO) { runCatching { Tester.speed(port, 4).mbps }.getOrDefault(0.0) }; slow = lastMbps in 0.01..3.0 }
        }
        // mobile data: no speed test (costs traffic) — instead a tiny page timed every 15 min; >2.5 s twice = slow
        if (!ecoOn && !unmetered() && now - lastLatency > 15 * 60_000L && fails == 0 && !Actions.progress.value.running) {
            lastLatency = now
            Tunnel.socks?.port?.let { port ->
                val url = Store.state.value.settings.testUrl
                val a = withContext(Dispatchers.IO) { Tester.site(url, port) }
                if (a.answers && a.ms > 2500) {
                    val b = withContext(Dispatchers.IO) { Tester.site(url, port) }
                    if (b.answers && b.ms > 2500) { slow = true; slowMs = minOf(a.ms, b.ms); lastMbps = 0.0 }
                }
            }
        }
        when (pilot(fails, Store.summary.value.heavyMask, Actions.progress.value.running || (Thermal.cooling || ecoOn) && fails < 2, now - lastFix, now - lastLight, now - lastEvolve, slow, now - lastSpeedup)) {
            "speedup" -> { lastSpeedup = now; say(if (lastMbps > 0) "Автопилот: скорость всего %.1f Мбит/с — ищу серверы и маски быстрее".format(lastMbps) else "Автопилот: сайты открываются медленно (ответ ${slowMs / 1000.0} с) — ищу серверы и маски быстрее"); withContext(Dispatchers.Main) { Actions.boostYoutube(maintenanceReconnect) } }
            "evolve" -> {
                lastEvolve = now; evoN++
                val st0 = Store.state.value
                val sel = st0.selected
                if (sel.isNotEmpty()) {
                    say("Автопилот: эволюция масок — скрещиваю и проверяю мутантов рабочих масок в этой сети")
                    withContext(Dispatchers.Main) { Actions.findMasks(sel.take(3), perServer = 12) }
                    // 1.2.228: the evolve progress poll runs every 1 s awake; with the screen off it
                    // stretches to 5 s so findMasks does not wake doze every second.
                    // 1.2.257: the dark-screen poll stretches 5 s -> 30 s — the wait only reads job state
                    // to report the final message, so a wake every 5 s bought nothing; on wake the 1 s
                    // cadence resumes at once.
                    delay(1000); while (Actions.progress.value.running) delay(if (appCtx?.let { interactive(it) } ?: true) 1000 else 30_000L)
                    Actions.progress.value.message.takeIf { it.isNotEmpty() }?.let { say("Эволюция: $it") }
                }
            }
            "fix" -> { lastFix = now; fails = 0; say("Автопилот: VLESS-маршрут пропал — проверяю серверы и маскировки"); withContext(Dispatchers.Main) { Actions.fixAll { reconnect() } } }
            "lighten" -> { lastLight = now; say("Автопилот: маска тяжёлая, видео может тормозить — ищу лёгкую"); withContext(Dispatchers.Main) { Actions.lighten(maintenanceReconnect) } }
        }
    }

    val status = MutableStateFlow("")
    private var job: Job? = null
    private val ytDone = HashMap<String, Long>()
    /** app → exit country that worked for it (picked first next time). */
    private val goodFor = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun hasAccess(ctx: Context): Boolean = runCatching {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
        @Suppress("DEPRECATION")
        val m = if (android.os.Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), ctx.packageName)
            else ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), ctx.packageName)
        m == android.app.AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    fun openAccess(ctx: Context) = runCatching {
        ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun foreground(ctx: Context): String? = runCatching {
        val um = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
        val now = System.currentTimeMillis()
        val ev = um.queryEvents(now - 15_000, now); val e = android.app.usage.UsageEvents.Event(); var last: String? = null
        while (ev.hasNextEvent()) { ev.getNextEvent(e); if (e.eventType == 1 /* ACTIVITY_RESUMED */) last = e.packageName }
        last
    }.getOrNull()

    private fun countries(): List<String> = Store.state.value.selected.map { Countries.of(it.name) }

    /** Runs while the VPN is on. reconnect() re-applies the servers without dropping the tunnel. */
    fun start(ctx: Context, reconnect: () -> Unit, maintenanceReconnect: () -> Unit, connectedAt: () -> Long) {
        if (job?.isActive == true) return
        val app = ctx.applicationContext; appCtx = app
        job = CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            var last = ""
            try {
                while (isActive && Tunnel.status.value.state == Tunnel.State.CONNECTED) {
                    val st = Store.state.value.settings
                    val plan = PhonePower.refresh(app)
                    if (st.gpsSpoof && interactive(app)) GpsMock.follow(app, gpsCountry(st.country, countries())) else GpsMock.stop(app)
                    val pkg = if (st.appAware && interactive(app) && hasAccess(app)) foreground(app) else null
                    val opened = pkg != null && pkg != last
                    if (opened) { last = pkg!!; PROFILES[pkg]?.let { if (!it.youtube || plan.allowed) handle(app, it, reconnect, maintenanceReconnect) } }
                    // usage events only show an app when it opens: until another one opens, the last one is still on screen
                    if (st.autopilot && last.isNotEmpty() && interactive(app)) GUARDS[last]?.let { runCatching { guard(last, it, opened, reconnect) } }
                    if (st.autopilot) autopilot(reconnect, maintenanceReconnect, connectedAt)
                    // 1.2.254: with the screen off the watch loop waits 60 s instead of the plan's 15 s —
                    // asleep the body does nothing interactive-only anyway (app aware, guards, GPS follow are
                    // skipped dark), so a 15 s CPU wake all night bought nothing; the awake cadence is unchanged
                    // and the first tick after screen-on still picks the opened app up within a minute.
                    delay(if (interactive(app)) plan.loopMs else 60_000L)
                }
            } finally { GpsMock.stop(app); status.value = "" }
        }
    }

    private suspend fun handle(app: Context, need: Need, reconnect: () -> Unit, maintenanceReconnect: () -> Unit) {
        if (need.youtube) {
            val net = Net.key(app); val t = ytDone[net] ?: 0
            if (Store.state.value.settings.smartYoutube && System.currentTimeMillis() - t > 6 * 3600_000L && !Actions.progress.value.running) {
                ytDone[net] = System.currentTimeMillis()
                say("Открыт ${need.title}: ускоряю видео для этой сети")
                withContext(Dispatchers.Main) { Actions.boostYoutube(maintenanceReconnect) }
            }
            return
        }
        // what the internet really sees (Cloudflare trace through the tunnel) beats what the server names say
        val exit = Tunnel.socks?.port?.let { p -> withContext(Dispatchers.IO) { Tester.exitCountry(p) } }
        val cur = if (exit != null) listOf(exit) else countries()
        if (exit != null && exit !in need.avoid) { goodFor[need.title] = exit; status.value = "${need.title}: выход в ${Countries.title(exit)} — подходит"; return }
        val target = decide(need, cur, Actions.countries(Store.state.value).filter { it.first != exit }, goodFor[need.title])
        if (target == null) { say("Открыт ${need.title}: выход ${exit?.let { Countries.title(it) } ?: "в неизвестной стране"}, а серверов нужной страны нет — добавьте серверы США/Европы"); return }
        Store.update { it.copy(settings = it.settings.copy(country = target)) }
        val n = Actions.selectBest(5, close = true)
        if (n > 0) { reconnect(); say("Открыт ${need.title}: переключил на серверы ${Countries.title(target)}" + if (Store.state.value.settings.gpsSpoof) ", GPS тоже там" else "") }
    }

    private fun interactive(ctx: Context) = runCatching { (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive }.getOrDefault(true)
    private var appCtx: Context? = null
    private fun unmetered(): Boolean = runCatching {
        val cm = appCtx!!.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val n = cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }.firstOrNull { !it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) && it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) }
        n?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    }.getOrDefault(false)

    /** A line into the journal and the chat (also from the service). */
    fun note(t: String) = say(t)

    private fun say(t: String) { status.value = t; journal.value = (listOf(System.currentTimeMillis() to t) + journal.value).take(20); Assistant.note(t) }
}
