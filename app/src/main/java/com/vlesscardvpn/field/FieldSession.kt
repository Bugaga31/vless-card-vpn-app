package com.vlesscardvpn.field

import com.vlesscardvpn.core.CancellableProbe
import com.vlesscardvpn.core.Tester
import com.vlesscardvpn.core.XrayCore
import com.vlesscardvpn.xray.SocksAuth
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import java.io.Closeable
import java.net.Authenticator
import java.net.InetAddress
import java.net.PasswordAuthentication
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One authenticated local listener per candidate. Only the winning core is wired to Android. */
class FieldSession(val route: FieldRoute) : Closeable {
    private val core = XrayCore.Instance("field")
    val auth = SocksAuth(ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { it.localPort },
        UUID.randomUUID().toString(),UUID.randomUUID().toString())
    val alive get() = core.running
    fun open() {
        val config = route.config(auth)
        check(listeners.putIfAbsent(auth.port,auth)==null)
        core.start(config)
        check(alive)
    }
    suspend fun measure(telegram: Boolean, alternate: Boolean=false): Reading = try { sample(telegram,alternate) }
        catch(e: CancellationException) { throw e }
        catch(_: Exception) { Reading(0,false,if(telegram) false else null) }

    private suspend fun sample(telegram: Boolean, alternate: Boolean): Reading = coroutineScope {
        val dns = async {
            CancellableProbe.run { bind ->
                Tester.dnsViaSocks(auth.port,auth.user,auth.pass,budgetMs=3500,onCancel=bind)
            }
        }
        val web = async { CancellableProbe.run { bind ->
            val target=if (alternate) "https://1.0.0.1/cdn-cgi/trace" else "https://1.1.1.1/cdn-cgi/trace"
            Tester.probeSocks(auth.port,target,big=false,youtube=false,telegram=telegram,
                user=auth.user,pass=auth.pass,attempts=1,budgetMs=4500,
                onCall={ call -> bind { call.cancel() } },onCancel=bind)
        } }
        // A losing branch cannot become eligible. Release its slot and close its sockets.
        val dnsFirst = select<Boolean> {
            dns.onAwait { true }
            web.onAwait { false }
        }
        if (dnsFirst && !dns.await() && !web.isCompleted) {
            web.cancel()
            return@coroutineScope Reading(-1,false,if (telegram) false else null)
        }
        val p=web.await()
        if (!p.works) {
            dns.cancel()
            return@coroutineScope Reading(0,false,if (telegram) false else null)
        }
        Reading(p.realMs,dns.await(),if(telegram) p.tgOk==true else null)
    }
    override fun close() {
        listeners.remove(auth.port,auth)
        core.stop()
    }
    companion object {
        private val listeners = ConcurrentHashMap<Int,SocksAuth>()
        fun init() {
            Authenticator.setDefault(object : Authenticator() {
                override fun getPasswordAuthentication(): PasswordAuthentication? {
                    if (requestingSite?.isLoopbackAddress != true && requestingHost!="127.0.0.1") return null
                    val a = listeners[requestingPort] ?: return null
                    return PasswordAuthentication(a.user,a.pass.toCharArray())
                }
            })
        }
    }
}
