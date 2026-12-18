package com.vlesscardvpn.core

import android.content.Context
import com.vlesscardvpn.model.Server
import com.vlesscardvpn.model.ServerState
import com.vlesscardvpn.model.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class AppState(
    val servers: List<Server> = emptyList(),
    val states: Map<String, ServerState> = emptyMap(),
    val settings: Settings = Settings(),
    /** Network → mask id → (ok, fail) over all servers: the mask search tries what worked on this network first. */
    val maskStats: Map<String, Map<String, MaskStat>> = emptyMap(),
) {
    fun state(s: Server): ServerState = states[s.id] ?: ServerState()
    val selected: List<Server> get() = servers.filter { state(it).selected }
}

data class MaskStat(val ok: Int = 0, val fail: Int = 0) {
    /** Laplace-smoothed success rate: unknown masks sit in the middle (0.5). */
    val score: Double get() = (ok + 1.0) / (ok + fail + 2.0)

    /**
     * One more result with a sliding memory: past [WINDOW] results both counters are halved, so what the DPI does
     * now outweighs a success from months ago (an old pass no longer keeps a mask «proven» forever).
     */
    fun record(success: Boolean): MaskStat {
        val next = if (success) copy(ok = ok + 1) else copy(fail = fail + 1)
        return if (next.ok + next.fail <= WINDOW) next else MaskStat((next.ok + 1) / 2, (next.fail + 1) / 2)
    }

    /**
     * Search order bucket on one network: 0 = works here (successes are not outweighed by failures),
     * 1 = unknown or mixed, 2 = keeps failing here (at least 4 failures and under one success per four failures).
     */
    val bucket: Int get() = when {
        ok > 0 && ok * 3 >= fail -> 0
        fail >= 4 && ok * 4 < fail -> 2
        else -> 1
    }

    companion object { const val WINDOW = 24 }
}

/** App state persisted as one JSON file (servers, test results, settings). */
object Store {
    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state
    private val scope = CoroutineScope(SupervisorJob() + Bg.cpu + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> android.util.Log.w("VLESS", "background job failed", e) })
    private val busyN = java.util.concurrent.atomic.AtomicInteger()
    /** A check / search is running: the list redraws and the file is saved less often. */
    val busy: Boolean get() = busyN.get() > 0
    suspend fun <T> busy(block: suspend () -> T): T { busyN.incrementAndGet(); try { return block() } finally { busyN.decrementAndGet() } }
    /**
     * For lists: the same state, but during a big check at most ~3 times a second (thousands of results used to
     * redraw the list for each one). When idle, a tap shows at once.
     */
    val ui: StateFlow<AppState> = _state.transform { emit(it); delay(if (busy) 350 else 30) }
        .stateIn(scope, SharingStarted.Eagerly, _state.value)
    /** Settings only: screens that show settings don't redraw for every server result. */
    val settings: StateFlow<Settings> = _state.map { it.settings }.distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, _state.value.settings)

    /** What the home screen shows about servers (counted in the background, not on the UI thread). */
    data class Summary(val total: Int = 0, val working: Int = 0, val selectedCount: Int = 0, val selectedNames: List<String> = emptyList(), val mask: String = "",
        /** the best selected server: ping, download speed, YouTube */
        val bestMs: Int = 0, val bestKbps: Int = 0, val bestYt: Boolean? = null, val heavyMask: Boolean = false)
    val summary: StateFlow<Summary> = ui.map { st ->
        val sel = st.selected
        val mask = sel.firstNotNullOfOrNull { com.vlesscardvpn.xray.Masks.byId(st.state(it).maskId)?.takeIf { m -> m.id != com.vlesscardvpn.xray.Masks.DEFAULT.id } }?.title.orEmpty()
        val top = sel.filter { st.state(it).works }.minByOrNull { st.state(it).score }?.let { st.state(it) }
        Summary(st.servers.size, st.servers.count { st.state(it).works }, sel.size, sel.take(3).map { it.name }, mask,
            top?.realMs ?: 0, top?.kbps ?: 0, top?.ytOk,
            sel.any { com.vlesscardvpn.xray.Masks.byId(st.state(it).maskId)?.let { m -> com.vlesscardvpn.xray.Masks.cost(m) >= 2 } == true })
    }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, Summary())
    private var file: File? = null
    private var app: Context? = null
    private var storageReady = true
    val storageError = MutableStateFlow("")
    private var saveJob: Job? = null
    private val lock = Any()

    fun init(context: Context) = synchronized(lock) {
        if (file != null) return
        val f = File(context.filesDir, "state.json"); file = f; app = context.applicationContext
        try {
            if (com.vlesscardvpn.BuildConfig.DEBUG) {
                if (f.isFile) _state.value = decode(JSONObject(f.readText()))
            } else {
                LocalSecrets.readOrMigrateState(context, f) { decode(JSONObject(it)) }
                    ?.let { _state.value = decode(JSONObject(it)) }
            }
            storageReady = true; storageError.value = ""
        } catch (_: Exception) {
            storageReady = false
            storageError.value = "Не удалось открыть защищённое хранилище. Данные не удалены и не перезаписываются. Перезапустите телефон; при утрате ключа сначала явно сотрите локальные данные, затем восстановите свою резервную копию."
        }
        syncMasks()
    }

    private var syncedMasks: List<String>? = null
    private var syncedAuto: List<String>? = null
    /** «Мои маскировки» live in Settings; Masks (used by the config builder and the search) reads them from here. */
    @Synchronized private fun syncMasks() {
        val auto = _state.value.settings.autoMasks
        if (auto !== syncedAuto) { syncedAuto = auto; com.vlesscardvpn.xray.Masks.auto = com.vlesscardvpn.xray.MaskLab.load(auto) }
        val my = _state.value.settings.myMasks
        if (my === syncedMasks) return
        syncedMasks = my
        com.vlesscardvpn.xray.Masks.custom = com.vlesscardvpn.xray.MyMasks.load(my)
    }

    /** Re-reads state.json (used by the debug e2e hook after the file was replaced). */
    fun reload(context: Context) = synchronized(lock) {
        if (!com.vlesscardvpn.BuildConfig.DEBUG) return
        val f = File(context.filesDir, "state.json"); file = f
        val o = if (f.isFile) runCatching { JSONObject(f.readText()) }.getOrNull() else null
        var st = o?.let { runCatching { decode(it) }.getOrNull() } ?: AppState()
        // e2e helpers: select / mask servers by name (ids are computed by the app).
        val sel = o?.optJSONArray("e2e_select"); val masks = o?.optJSONObject("e2e_masks")
        if (sel != null || masks != null) {
            val names = sel?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }.orEmpty()
            st = st.copy(states = st.servers.associate { s ->
                s.id to st.state(s).copy(selected = s.name in names, maskId = masks?.optString(s.name).orEmpty())
            })
        }
        _state.value = st
        syncMasks()
    }

    fun update(change: (AppState) -> AppState) {
        _state.update { old ->
            // Keep saved preferences for rollback; runtime routing enforces ServerOnlyPolicy.
            val next = change(old)
            if (next.servers !== old.servers) AutoEligibility.clean(next) else next
        }
        syncMasks()
        synchronized(lock) {
            // During a check: one save every few seconds instead of encoding thousands of servers after every batch.
            if (busy && saveJob?.isActive == true) return
            saveJob?.cancel()
            saveJob = scope.launch { delay(if (busy) 4000 else 400); save() }
        }
    }

    fun setState(id: String, change: (ServerState) -> ServerState) =
        update { st -> st.copy(states = st.states + (id to change(st.states[id] ?: ServerState()))) }

    /** Many results in one state change (one map copy instead of one per server: 10 000 servers were O(n²)). */
    fun setStates(changes: Map<String, (ServerState) -> ServerState>) {
        if (changes.isEmpty()) return
        update { st -> st.copy(states = HashMap(st.states).apply { changes.forEach { (id, f) -> put(id, f(get(id) ?: ServerState())) } }) }
    }

    /** Mask search results for [network]: (mask id → worked?) added to the per-network statistics. */
    fun recordMasks(network: String, results: List<Pair<String, Boolean>>) {
        if (results.isEmpty()) return
        update { st ->
            val m = HashMap(st.maskStats[network].orEmpty())
            results.forEach { (id, ok) -> m[id] = (m[id] ?: MaskStat()).record(ok) }
            st.copy(maskStats = st.maskStats + (network to m))
        }
    }

    fun saveNow() { saveJob?.cancel(); save() }

    private fun save(): Unit = synchronized(lock) {
        val f = file ?: return
        if (!storageReady) return
        runCatching {
            val text = encode(_state.value).toString()
            if (com.vlesscardvpn.BuildConfig.DEBUG) {
                val atomic = android.util.AtomicFile(f); val out = atomic.startWrite()
                try { out.write(text.toByteArray()); atomic.finishWrite(out) }
                catch (e: Exception) { atomic.failWrite(out); throw e }
            } else {
                val ctx = app ?: return
                LocalSecrets.writeState(ctx, text)
            }
            storageError.value = ""
        }.onFailure { storageError.value = "Не удалось сохранить данные в защищённое хранилище. Предыдущее сохранение не удалено; следующая запись повторит попытку." }
        Unit
    }

    fun encode(s: AppState): JSONObject = JSONObject()
        .put("servers", JSONArray().apply { s.servers.forEach { put(it.toJson()) } })
        .put("states", JSONObject().apply { val ids = s.servers.mapTo(HashSet()) { it.id }; s.states.forEach { (k, v) -> if (k in ids) put(k, v.toJson()) } })
        .put("settings", s.settings.toJson())
        .put("maskStats", JSONObject().apply { s.maskStats.forEach { (net, m) -> put(net, JSONObject().apply { m.forEach { (id, st) -> put(id, JSONArray().put(st.ok).put(st.fail)) } }) } })

    fun decode(o: JSONObject): AppState {
        val arr = o.optJSONArray("servers") ?: JSONArray()
        val servers = (0 until arr.length()).mapNotNull { runCatching { Server.fromJson(arr.getJSONObject(it)).let { server ->
            val source = com.vlesscardvpn.model.Subs.currentSource(server.source)
            if (source == server.source) server else server.copy(source = source)
        } }.getOrNull() }
        val so = o.optJSONObject("states") ?: JSONObject()
        val states = so.keys().asSequence().associateWith { ServerState.fromJson(so.getJSONObject(it)) }
        val settings = o.optJSONObject("settings")?.let { Settings.migrate(Settings.fromJson(it)) } ?: Settings()
        val ms = o.optJSONObject("maskStats") ?: JSONObject()
        val maskStats = ms.keys().asSequence().associateWith { net ->
            val m = ms.getJSONObject(net); m.keys().asSequence().associateWith { id -> m.getJSONArray(id).let { MaskStat(it.optInt(0), it.optInt(1)) } }
        }
        return AutoEligibility.clean(AppState(servers, states, settings, maskStats))
    }

    /** Adds servers (dedupe by id). Returns number of new ones. */
    fun addServers(list: List<Server>): Int {
        var added = 0
        update { st ->
            val known = st.servers.map { it.id }.toHashSet()
            val fresh = list.filter { known.add(it.id) }
            added = fresh.size
            st.copy(servers = st.servers + fresh)
        }
        return added
    }

    /** Replaces the servers of one subscription, keeping results/selection of the ones still present. */
    fun replaceSource(source: String, list: List<Server>) = update { st ->
        val keep = st.servers.filter { it.source != source }
        val ids = keep.map { it.id }.toHashSet()
        st.copy(servers = keep + list.filter { ids.add(it.id) })
    }

    fun wipe(context: Context) = synchronized(lock) {
        saveJob?.cancel()
        _state.value = AppState()
        syncMasks()
        runCatching { LocalSecrets.deleteState(context) }
        runCatching { android.util.AtomicFile(File(context.filesDir, "state.json")).delete(); File(context.filesDir, "state.json.tmp").delete() }
        CloudSync.forget(context); Report.stop(); Brain.clear(); runCatching { PhoneBrain.reset(context); DeviceCoach.background(context, false) }
        listOf("brain", "report", "cloud_speed", "clip", "tor_bridge_updates").forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        runCatching { LocalSecrets.destroy(context) }
        com.vlesscardvpn.tor.TorBridgeUpdates.consentCleared()
        CloudSpeed.clear(); Report.load = emptyMap()
        storageReady = true; storageError.value = ""
        runCatching { File(context.filesDir, "hev-socks5-tunnel.yaml").delete() }
        runCatching { context.cacheDir.deleteRecursively() }
    }

    fun remove(ids: Set<String>) = update { st -> st.copy(servers = st.servers.filterNot { it.id in ids }, states = st.states - ids) }
}
