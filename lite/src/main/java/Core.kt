package com.vlesscardvpn.core

import android.content.Context
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.Libv2ray

object AutoLatencyPolicy { const val MAX_MS = 3000 }

object XrayCore {
    private var ready=false
    @Synchronized fun init(context: Context) {
        if (ready) return
        Seq.setContext(context.applicationContext)
        Libv2ray.initCoreEnv(context.noBackupFilesDir.absolutePath,"")
        ready=true
    }
    class Instance(@Suppress("UNUSED_PARAMETER") name: String) {
        private val controller=Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup()=0L
            override fun shutdown()=0L
            override fun onEmitStatus(code:Long,msg:String?)=0L
        })
        val running get()=runCatching { controller.isRunning }.getOrDefault(false)
        fun start(config:String)=controller.startLoop(config,0)
        fun stop() { runCatching { controller.stopLoop() } }
    }
}
