package com.vlesscardvpn.field

import com.vlesscardvpn.core.KaringRuData
import java.nio.ByteBuffer
import java.io.InputStream

/** Fixed-width big-endian ranges. Keep the table packed during binary search. */
internal fun packedIndex(input:InputStream):CountryIndex {
    val data=ByteBuffer.wrap(input.use { it.readBytes() })
    val rows=data.limit()/10
    check(rows>0 && rows*10==data.limit())
    fun ip(offset:Int)=data.getInt(offset).toLong() and 0xffffffffL
    val ranges=object:AbstractList<LongRange>(),RandomAccess {
        override val size=rows
        override fun get(index:Int)=ip(10*index)..ip(10*index+4)
    }
    val countries=object:AbstractList<String>(),RandomAccess {
        override val size=rows
        override fun get(index:Int)=String(data.array(),10*index+8,2,Charsets.US_ASCII)
    }
    val ru=KaringRuData.ipv4.map { cidr ->
        val start=requireNotNull(CountryIndex.numeric(cidr.substringBefore('/')))
        start until start+(1L shl (32-cidr.substringAfter('/',"32").toInt()))
    }.sortedBy { it.first }
    return CountryIndex(ranges,countries,ru)
}
