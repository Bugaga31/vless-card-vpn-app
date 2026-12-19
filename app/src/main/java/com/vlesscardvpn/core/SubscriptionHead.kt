package com.vlesscardvpn.core

import com.vlesscardvpn.model.Server
import com.vlesscardvpn.model.Subs
import java.io.InputStream

/** Only our own newline-delimited public feeds can be consumed as a prefix.
 * Never reinterpret a user subscription, JSON or base64 as a partial update. */
object SubscriptionHead {
    const val BYTES = 64 * 1024
    const val LINES = 128
    const val BUDGET_MS = 6500L
    const val RANGE = "bytes=0-65535"
    fun supports(source:String) = source==Subs.CLOUD_WORKS ||
        source==Subs.CLOUD_WORKS.substringBeforeLast('/')+"/alive_ru.txt" ||
        source==Subs.CLOUD_WORKS.substringBeforeLast('/')+"/alive.txt"
    fun accepted(status:Int,range:String?) =
        status==200 || (status==206 && range?.startsWith("bytes 0-")==true)

    fun read(input:InputStream):String? {
        val buffer=ByteArray(BYTES)
        var used=0
        var end=0
        var lines=0
        while(used<BYTES && lines<LINES) {
            val count=input.read(buffer,used,minOf(4096,BYTES-used))
            if(count<=0) break
            for(i in used until used+count) {
                if(buffer[i]==10.toByte()) {
                    end=i+1
                    if(++lines>=LINES) break
                }
            }
            used+=count
        }
        // A URI cut off in the middle can still parse but with missing security options.
        return if(end==0) null else String(buffer,0,end,Charsets.UTF_8)
    }

    /** A partial response has no authority to remove entries from a full refresh. */
    fun merge(old:List<Server>,head:List<Server>,source:String,limit:Int):List<Server> {
        val remaining=(limit-old.count { it.source==source }).coerceAtLeast(0)
        if(remaining==0) return old
        val ids=old.mapTo(HashSet()) { it.id }
        val fresh=head.asSequence().filter { it.source==source && ids.add(it.id) }.take(remaining).toList()
        return if(fresh.isEmpty()) old else old+fresh
    }
}
