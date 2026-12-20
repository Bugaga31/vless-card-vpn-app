package com.vlesscardvpn.field

import android.content.Context
import com.vlesscardvpn.core.BoundedInput
import com.vlesscardvpn.core.CancellableProbe
import com.vlesscardvpn.core.LocalSecrets
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object FieldStore {
    private const val WORKS="https://raw.githubusercontent.com/Bugaga31/vless-card-vpn-app/servers/works.txt"
    private var geo: CountryIndex? = null
    @Volatile var catalog: FieldCatalog? = null
        private set
    @Synchronized private fun index(ctx: Context): CountryIndex =
        geo ?: packedIndex(ctx.assets.open("ranges.bin")).also { geo=it }
    fun load(ctx: Context) = catalog ?: LocalSecrets.readState(ctx)?.let {
        FieldCatalog.restore(it,index(ctx)).takeIf { data -> data.ready }?.also { data -> catalog=data }
    }
    fun import(ctx: Context, body: String) = save(ctx,FieldCatalog.parse(body,index(ctx)))
    @Synchronized private fun save(ctx: Context, result: FieldCatalog): FieldCatalog {
        if (result.ready) {
            LocalSecrets.writeState(ctx,result.compact)
            catalog = result
        }
        return result
    }
    fun forget(ctx: Context) {
        LocalSecrets.deleteState(ctx)
        LocalSecrets.deleteFieldHints(ctx)
        catalog=null
    }
    /** Only an explicit UI action may fetch the public catalogue, while this VPN is off. */
    suspend fun download(ctx: Context, full:Boolean=false): FieldCatalog = coroutineScope {
        check(!FieldState.flow.value.running)
        val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(18,TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
        val urls = listOf(WORKS, WORKS.replace("works.txt","alive_ru.txt"))
        val db=async(Dispatchers.IO) { index(ctx) }
        fun fetch(url:String)=async(Dispatchers.IO) {
                try {
                    CancellableProbe.run { bind ->
                        val call = client.newCall(Request.Builder().url(url).build())
                        bind { call.cancel() }
                        call.execute().use {
                            check(it.code==200)
                            BoundedInput.read(requireNotNull(it.body).byteStream(),8*1024*1024).toString(Charsets.UTF_8)
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { "" }
        }
        val primary=fetch(urls.first())
        val secondary=if(full) fetch(urls.last()) else null
        val first=primary.await()
        val geo=db.await()
        if (!full && first.isNotBlank()) {
            val fast=FieldCatalog.publicLists(first,"",geo)
            if (fast.entries.size>=8 && fast.exits.size>=8) return@coroutineScope save(ctx,fast)
        }
        val data=listOf(first,(secondary ?: fetch(urls.last())).await())
        check(data.any { it.isNotBlank() })
        save(ctx,FieldCatalog.publicLists(data[0],data[1],geo))
    }
}
