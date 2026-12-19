package com.vlesscardvpn.core

import com.vlesscardvpn.model.Server

import android.content.Context
import com.vlesscardvpn.model.LinkParser
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Optional read-only public hints, independent of private CloudSync backups. */
object Report {
    const val DEFAULT_ENABLED = false
    const val DATA = "https://raw.githubusercontent.com/Bugaga31/vless-card-vpn-app/servers/cloud.json"
    private const val PULL = 20 * 60_000L         // shared result (tiny, ETag: usually "not modified")
    const val PHONES = "https://raw.githubusercontent.com/Bugaga31/vless-card-vpn-app/servers/phones"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var busy = false
    @Volatile private var generation = 0

    fun stop() { generation++; scope.coroutineContext.cancelChildren(); busy = false }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("report", 0)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("on", DEFAULT_ENABLED)
    @Synchronized fun setEnabled(ctx: Context, on: Boolean) {
        val p = prefs(ctx)
        if (on) {
            p.edit().putBoolean("on", true).apply()
            return
        }
        stop()
        p.edit().clear().putBoolean("on", false).apply()
        load = emptyMap()
        CloudSpeed.clear()
        CloudControl.clear()
        CloudSpeed.status.value = "Публичное облако отключено"
    }

    // Local tie-breaker for manual balancing. Never persisted or sent to the server.
    val sessionSalt: String by lazy { kotlin.random.Random.nextLong().toString() }

    /** Removes what could say who the user is or where they go: sites, addresses, numbers longer than 3 digits. */
    fun clean(line: String): String = line
        .replace(Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?\\b"), "IP")
        .replace(Regex("\\b([a-zA-Z0-9-]+\\.)+[a-zA-Z]{2,}\\b"), "сайт")
        .replace(Regex("\\d{4,}"), "#").take(200)

    /** Short anonymous key of a server ("host:port" hashed): the cloud counts how many phones sit on each one. */
    fun serverKey(s: Server): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest("${s.address.lowercase()}:${s.port}".toByteArray()).take(4).joinToString("") { "%02x".format(it) }

    /** Cloud load: server key → phones connected to it in the last hours (from cloud.json "load"). */
    @Volatile var load: Map<String, Int> = emptyMap()
    fun loadFrom(ctx: Context) { if (enabled(ctx) && load.isEmpty()) prefs(ctx).getString("load", null)?.let { load = parseLoad(it) } }
    fun parseLoad(json: String): Map<String, Int> = runCatching { JSONObject(json).let { o -> o.keys().asSequence().associateWith { o.optInt(it) } } }.getOrDefault(emptyMap())

    /**
     * What this phone measured on its current network in the last 6 h, anonymous ([serverKey]): [key, kbit/s, ms, YouTube 1/0/-1].
     * ms 0 = it answered the ping but carried nothing — blocked here. The cloud sums this per operator.
     */
    fun speeds(st: AppState, now: Long): JSONArray {
        val recent = st.servers.filter { s -> publicSource(s.source) || s.source == PHONES }.map { it to st.state(it) }
            .filter { (_, ss) -> ss.realMs >= 0 && now - ss.checkedAt < 6 * 3600_000L && (ss.realMs > 0 || ss.tcpMs > 0) }
        val ok = recent.filter { it.second.realMs > 0 }.sortedByDescending { it.second.kbps }.take(30)
        val bad = recent.filter { it.second.realMs == 0 }.take(20)
        return JSONArray((ok + bad).map { (s, ss) -> JSONArray().put(serverKey(s)).put(ss.kbps.coerceAtLeast(0)).put(ss.realMs)
            .put(when (ss.ytOk) { true -> 1; false -> 0; null -> -1 }) })
    }

    /** Public servers only (from GitHub lists): never the user's own or paid subscriptions. */
    fun publicSource(src: String) = src.contains("githubusercontent.com") || src.contains("github.com/")

    private fun client() = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private fun <T> call(block: (OkHttpClient) -> T): T {
        val c = client()
        if (RoutePrivacy.required()) return block(RoutePrivacy.throughTunnel(c))
        return try { block(c) } catch (e: Exception) {
            if (RoutePrivacy.required() || e is CancellationException || e !is java.io.IOException) throw e
            val p = Tunnel.socks?.port ?: throw e
            block(c.newBuilder().proxy(java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", p))).build())
        }
    }

    @Synchronized fun auto(ctx: Context) {
        val app = ctx.applicationContext; val p = prefs(app); val now = System.currentTimeMillis()
        if (busy || !enabled(app)) return
        val pull = now - p.getLong("pulled", 0) > PULL
        val applyCached = p.contains("cloud") && p.getString("appliedNet", "") != Net.key(app)
        if (!pull && !applyCached) return
        busy = true
        val g = generation
        scope.launch {
            try {
                // Network switch needs no download: the saved snapshot contains all operators.
                if (applyCached) runCatching { applyCloud(app, p.getString("cloud", "").orEmpty()) }
                if (pull) runCatching { pull(app, g) }.onSuccess { if (g == generation) p.edit().putLong("pulled", now).apply() }.onFailure { if (g == generation) p.edit().putLong("pulled", now - PULL + 5 * 60_000L).apply() }
            } finally { if (g == generation) busy = false }
        }
    }

    /** Apply saved public hints now; the refresh runs asynchronously and never gates connection. */
    fun prime(ctx: Context) {
        val p = prefs(ctx)
        if (p.contains("id") || p.contains("bugQueue")) p.edit().remove("id").remove("bugQueue").apply()
        if (!enabled(ctx)) return
        p.getString("cloud", null)?.let { runCatching { applyCloud(ctx, it) } }
        auto(ctx)
    }

    /** Shared result: the merged model and the network setup for this operator (applied once per new cloud version). */
    private fun pull(ctx: Context, g: Int) {
        val p = prefs(ctx)
        val result = call { c -> c.newCall(Request.Builder().url(DATA).apply {
            if (p.contains("cloud")) p.getString("etag", null)?.let { header("If-None-Match", it) }
        }.build()).execute().use { r ->
            if (r.code == 304) return@use null
            if (r.code != 200) error("нет данных ${r.code}")
            r.body!!.byteStream().use { String(BoundedInput.read(it, 2 * 1024 * 1024)) } to r.header("ETag") } }
        if (g != generation || !enabled(ctx)) return
        if (result == null) {
            p.getString("cloud", null)?.let { applyCloud(ctx, it) }
            return
        }
        applyCloud(ctx, result.first)
        // Save only after successful parsing/application, otherwise the next 304 could hide bad data.
        p.edit().putString("cloud", result.first).putString("etag", result.second).apply()
    }

    fun needsNetwork(stamp: String, appliedStamp: String, key: String, appliedKey: String): Boolean =
        stamp != appliedStamp || key != appliedKey

    @Synchronized private fun applyCloud(ctx: Context, text: String) {
        if (!enabled(ctx)) return
        val p = prefs(ctx)
        val o = JSONObject(text); val stamp = o.optString("stamp")
        require(stamp.isNotEmpty()) { "облако без версии" }
        val key = Net.key(ctx); val fam = Net.family(key)
        if (needsNetwork(stamp, p.getString("netStamp", "").orEmpty(), key, p.getString("appliedNet", "").orEmpty())) {
            CloudSpeed.cacheNet(ctx, o.optJSONObject("net")?.toString() ?: "{}", fam)
            // Returning to a network must not count the same cloud masks as new successful tests.
            if (p.getString("profileStamp:$key", "") != stamp) {
                o.optJSONObject("profiles")?.optString(fam)?.takeIf { it.startsWith(NetProfile.SCHEME) }?.let { link ->
                    val prof = runCatching { NetProfile.decode(link) }.getOrNull()
                    if (prof != null && !prof.isEmpty) Store.update { st -> NetProfile.apply(st, prof, key).first }
                }
                p.edit().putString("profileStamp:$key", stamp).apply()
            }
            p.edit().putString("netStamp", stamp).putString("appliedNet", key).apply()
        }
        if (stamp == p.getString("stamp", "")) return
        o.optJSONObject("brain")?.let { Brain.blend(it, o.optInt("phones")) }
        load = parseLoad(o.optJSONObject("load")?.toString() ?: "{}")
        p.edit().putString("load", o.optJSONObject("load")?.toString() ?: "{}").apply()
        // servers that really worked on phones: a small list of their own, tried by the autopilot's rescue
        o.optJSONArray("servers")?.let { a -> (0 until minOf(a.length(), 40)).mapNotNull { LinkParser.parse(a.optString(it), PHONES) } }
            ?.takeIf { it.isNotEmpty() }?.let { list -> Store.update { st ->
                // the ones in use stay even when the cloud dropped them
                val keep = st.servers.filter { it.source != PHONES || st.state(it).selected }; val ids = keep.map { it.id }.toHashSet()
                st.copy(servers = keep + list.filter { ids.add(it.id) })
            } }
        // Elite offers: read-only, hash-stamped with the same cloud stamp, opt-in by tap.
        Offers.update(o)
        p.edit().putString("stamp", stamp).apply()
        runCatching { Brain.save(ctx) }
    }
}
