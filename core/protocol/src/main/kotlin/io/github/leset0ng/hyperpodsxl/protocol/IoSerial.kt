/* SPDX-License-Identifier: GPL-3.0-or-later
 * Bounded reader for the OS serialization wire format documented by Apple's XNU.
 * Only sensor descriptor metadata is exposed by MotionCodec; device identifiers are discarded.
 */
package io.github.leset0ng.hyperpodsxl.protocol

internal object IoSerial {
    fun dictionary(bytes:ByteArray):Map<*,*>? = dictionary(bytes, 0, bytes.size)

    /** Reads a dictionary embedded in a larger buffer without copying its bytes first. */
    fun dictionary(bytes:ByteArray, start:Int, length:Int):Map<*,*>? = runCatching {
        require(length in 8..16384 && start >= 0 && start <= bytes.size - length)
        require(bytes.u(start) == 0xd3 && bytes.u(start + 1) == 0 && bytes.u(start + 2) == 0 && bytes.u(start + 3) == 0)
        Reader(bytes, start + 4, start + length).value(0) as? Map<*,*>
    }.getOrNull()

    private class Reader(private val bytes:ByteArray, start:Int, private val end:Int) {
        private var offset=start
        private val objects=mutableListOf<Any?>()
        private fun word():Long {
            require(offset+4<=end)
            var value=0L
            repeat(4){value=value or ((bytes[offset++].toLong() and 255) shl (8*it))}
            return value
        }
        fun value(depth:Int):Any? {
            require(depth<=8&&objects.size<256)
            val header=word();val kind=((header ushr 24) and 127).toInt();val count=(header and 0xffffff).toInt()
            if(kind==12){require(count in objects.indices&&objects[count]!=null);return objects[count]}
            val index=objects.size;objects+=null
            val result:Any?=when(kind){
                1->{
                    require(count<=64)
                    val map=linkedMapOf<String,Any?>()
                    repeat(count){val key=value(depth+1) as? String?:error("dictionary key");map[key]=value(depth+1)}
                    map
                }
                2,3->{require(count<=128);List(count){value(depth+1)}}
                4->{require(count in listOf(8,16,32,64));val low=word();val high=word();low or (high shl 32)}
                8,9,10->{
                    require(count<=16384&&offset+count<=end)
                    val raw=bytes.copyOfRange(offset,offset+count);offset+=(count+3) and -4
                    require(offset<=end)
                    if(kind==10)raw else raw.toString(Charsets.UTF_8).trimEnd('\u0000')
                }
                11->{require(count in 0..1);count==1}
                else->error("unsupported type")
            }
            objects[index]=result
            return result
        }
    }
}
