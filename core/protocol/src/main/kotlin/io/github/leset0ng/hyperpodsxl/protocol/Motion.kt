/* SPDX-License-Identifier: GPL-3.0-or-later
 * RTBuddy wire layout researched by FIocker/aap-head-tracker and Untrosss/HeadTracker.
 * Bounded protobuf reader, quaternion math and calibration rewritten for HyperPods-XL.
 */
package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.math.*

data class Quaternion(val x:Double,val y:Double,val z:Double,val w:Double) {
    fun normalized():Quaternion {
        val n=sqrt(x*x+y*y+z*z+w*w)
        require(n.isFinite()&&n>1e-8)
        return Quaternion(x/n,y/n,z/n,w/n)
    }
    fun inverse()=Quaternion(-x,-y,-z,w)
    operator fun times(b:Quaternion)=Quaternion(w*b.x+x*b.w+y*b.z-z*b.y,
        w*b.y-x*b.z+y*b.w+z*b.x,w*b.z+x*b.y-y*b.x+z*b.w,w*b.w-x*b.x-y*b.y-z*b.z)
    fun rotationVector():List<Double> {
        val q=normalized().let{if(it.w<0)Quaternion(-it.x,-it.y,-it.z,-it.w)else it}
        val n=sqrt(q.x*q.x+q.y*q.y+q.z*q.z)
        if(n<1e-8)return listOf(0.0,0.0,0.0)
        val a=2*atan2(n,q.w)/n
        return listOf(q.x*a,q.y*a,q.z*a)
    }
    /** Writes the rotation vector into [out] without allocating. */
    internal fun rotationVectorInto(out:DoubleArray) {
        val norm=sqrt(x*x+y*y+z*z+w*w)
        require(norm.isFinite()&&norm>1e-8)
        var nx=x/norm;var ny=y/norm;var nz=z/norm;var nw=w/norm
        if(nw<0){nx=-nx;ny=-ny;nz=-nz;nw=-nw}
        val n=sqrt(nx*nx+ny*ny+nz*nz)
        if(n<1e-8){out[0]=0.0;out[1]=0.0;out[2]=0.0;return}
        val a=2*atan2(n,nw)/n
        out[0]=nx*a;out[1]=ny*a;out[2]=nz*a
    }
}

/**
 * One per subscription, confined to the motion lock. Derive the sensor time unit
 * from two independent spans of reports. Only relative timing is observable.
 */
class MotionTimeline {
    var sampleMs = 0L
        private set
    var synchronizedClock = false
        private set
    var discontinuity = true
        private set

    private var arrival = -1L
    private var ticks = 0L
    private var sequence = 0
    private var side = 0
    private var previousPose:Quaternion? = null
    private var anchorTicks = 0L
    private var anchorMs = 0L
    private var beforePrior = 0.0
    private var priorSpan = 0L
    private var priorTicks = 0L
    private var intervals = 0
    private var msPerTick = 0.0
    private var mapped = 0.0
    private var rejected = false
    private var synced = 0
    private var skipped = 0
    private var breaks = 0
    private var sideChanges = 0
    private var gaps = 0
    private var rateBreaks = 0
    private var repaired = 0
    private var maxLag = 0L

    fun reset() {
        arrival = -1L
        beforePrior = 0.0
        priorSpan = 0
        priorTicks = 0
        intervals = 0
        sideChanges = 0
        gaps = 0
        rateBreaks = 0
        repaired = 0
        previousPose = null
        msPerTick = 0.0
        sampleMs = 0L
        synchronizedClock = false
        discontinuity = true
        rejected = false
        synced = 0
        skipped = 0
        breaks = 0
        maxLag = 0L
    }

    /** Aggregate diagnostics only. Do not log poses, report identifiers or timestamps. */
    fun summary() = "synced=$synced filtered=$skipped breaks=$breaks ticksPerMs=${if (msPerTick > 0.0) (1.0 / msPerTick).roundToLong() else 0L} maxLagMs=$maxLag" +
        " sideChanges=$sideChanges gaps=$gaps rateBreaks=$rateBreaks paired=$repaired"

    internal fun accept(now:Long, stamp:Long, seq:Int, ear:Int, pose:Quaternion? = null):Boolean {
        val gap = now - arrival
        val step = (seq - sequence) and 0xffff
        val delta = stamp - ticks
        val continuous = arrival >= 0 && gap in 0L..120L && side == ear && ticks > 0 && stamp > 0
        // Exact repeats carry no new information. Permit a genuine restart after one suspect report.
        val duplicate = step == 0 && delta == 0L
        // Before clock lock, require the same orientation too. Firmware with
        // constant timing fields must still be able to report real movement.
        val repeat = duplicate && (synchronizedClock || (pose != null && pose == previousPose))
        if (continuous && (repeat || (synchronizedClock && !rejected && step >= 0x8000 && delta <= 0))) {
            if (!duplicate) rejected = true
            skipped++
            return false
        }
        rejected = false
        discontinuity = !continuous || step !in 1..8 || delta <= 0
        if (!discontinuity) intervals++
        if (!discontinuity && intervals == 8) {
            val span = now - anchorMs
            // Average elapsed time, not frequency. A delayed arrival lengthens
            // one window and shortens the next by the same amount.
            val beforeUpdate = msPerTick
            val tickSpan = stamp - anchorTicks
            val scale = span.toDouble() / tickSpan
            if (span !in 80L..640L || scale <= 0.0) {
                discontinuity = true
            } else {
                if (msPerTick == 0.0) msPerTick = scale
                else if (abs(msPerTick / scale - 1.0) <= 0.2) {
                    msPerTick += (scale - msPerTick) * (if (synchronizedClock) 0.125 else 0.5)
                    synchronizedClock = true
                } else {
                    // A late boundary lengthens one span and shortens its neighbour.
                    // Test their sum only after lock and only for opposite errors.
                    val paired = (span + priorSpan).toDouble() / (tickSpan.toDouble() + priorTicks)
                    if (synchronizedClock && beforePrior>0 && priorTicks > 0 &&
                        (span - tickSpan * msPerTick) * (priorSpan - priorTicks * msPerTick) < 0 &&
                        abs(msPerTick / paired - 1.0) <= 0.05) {
                        // Undo the update contaminated by the shared boundary.
                        msPerTick = beforePrior + 0.125 * (paired - beforePrior)
                        repaired++
                    } else {
                        if (synchronizedClock) rateBreaks++
                        discontinuity = true
                    }
                }
            }
            beforePrior = beforeUpdate
            priorSpan = span
            priorTicks = tickSpan
            intervals = 0
        }
        if (!discontinuity && synchronizedClock) {
            val dt = delta * msPerTick
            // A hard ceiling at arrival alone accumulates early-arrival bias.
            // Recover at most 0.1 ms per report (5 ms/s at 50 Hz), never into the future.
            mapped = min(now.toDouble(), mapped + dt + 0.1)
            if (dt !in 4.0..120.0 || now - mapped > 80.0 || mapped.roundToLong() <= sampleMs)
                discontinuity = true
        }
        if (discontinuity) {
            if (arrival >= 0 && (synchronizedClock || side != ear || gap > 120)) {
                breaks++
                if (side != ear) sideChanges++
                if (gap > 120) gaps++
            }
            priorTicks = 0
            msPerTick = 0.0
            intervals = 0
            synchronizedClock = false
        }
        if (intervals == 0) {
            anchorTicks = stamp
            anchorMs = now
        }
        arrival = now
        ticks = stamp
        side = ear
        previousPose = pose
        sequence = seq
        if (!synchronizedClock) mapped = now.toDouble() else synced++
        sampleMs = mapped.roundToLong()
        maxLag = max(maxLag, now - sampleMs)
        return true
    }
}

object MotionCodec {
    /** SensorDataWX field 4 requests the firmware's actual service descriptors. */
    fun descriptorRequest(sequence:Int=256):ByteArray = envelope(byteArrayOf(8)+varint(sequence)+byteArrayOf(0x22,0))
    private fun varint(value:Int):ByteArray {
        require(value>=0)
        var next=value;val bytes=mutableListOf<Byte>()
        do{val low=next and 127;next=next ushr 7;bytes+=(low or if(next>0)128 else 0).toByte()}while(next>0)
        return bytes.toByteArray()
    }
    private fun envelope(body:ByteArray):ByteArray = Aacp.header+byteArrayOf(0x17,0,0,0,0x10,0,body.size.toByte(),(body.size ushr 8).toByte())+body
    fun subscription(service:Int,intervalMicros:Int,sequence:Int):ByteArray {
        require(service in 1..255&&intervalMicros in listOf(0,20000,40000))
        val configuration=byteArrayOf(1)+ByteArray(4){(intervalMicros ushr (8*it)).toByte()}
        val setting=byteArrayOf(8)+varint(service)+byteArrayOf(16,2,0x1a,5)+configuration
        return envelope(byteArrayOf(8)+varint(sequence)+byteArrayOf(0x42)+varint(setting.size)+setting)
    }
    data class SensorService(val id:Int,val name:String,val maxReportSize:Int,val protectedAccess:Boolean)
    private val SERVICE_NAME = Regex("[A-Za-z0-9_-]{1,48}")
    fun services(p:ByteArray):List<SensorService> = services(p, 0, p.size)
    internal fun services(p:ByteArray, off:Int, end:Int):List<SensorService> {
        val top=wxFields(p, off, end)?:return emptyList()
        val result=ArrayList<SensorService>(2)
        collectServices(p, top, result)
        return result
    }
    private fun collectServices(p:ByteArray, top:List<Field>, result:MutableList<SensorService>) {
        for(field in top) {
            if (field.id != 5 || field.length <= 0) continue
            val descriptor=fields(p, field.start, field.end)?:continue
            val id=descriptor.firstOrNull{it.id==1}?.number?:continue
            if(id !in 1..255)continue
            val metaField=descriptor.firstOrNull{it.id==2}?:continue
            if(metaField.length<=0)continue
            val metadata=IoSerial.dictionary(p, metaField.start, metaField.length)?:continue
            val name=metadata["AccessoryService"] as? String?:continue
            if(!SERVICE_NAME.matches(name))continue
            val size=(metadata["MaxReportSize"] as? Long)?.takeIf{it in 1..4096}?.toInt()?:0
            result.add(SensorService(id.toInt(),name,size,metadata["ProtectedAccess"]==true))
        }
    }
    /**
     * Decodes a frame once and optionally collects its sensor descriptors, so the
     * host's per-packet path parses the protobuf envelope only once.
     */
    fun inspect(p:ByteArray, expectedService:Int?, servicesOut:MutableList<SensorService>?) =
        inspect(p, expectedService, servicesOut, null, 0L)

    fun inspect(p:ByteArray, expectedService:Int?, servicesOut:MutableList<SensorService>?,
                timeline:MotionTimeline?, now:Long):Event.Motion? {
        val pbEnd = wxProtobufEnd(p, 0, p.size) ?: return null
        if (servicesOut != null && hasTopField(p, 12, pbEnd, 5)) {
            val top = fields(p, 12, pbEnd) ?: return null
            collectServices(p, top, servicesOut)
        }
        return decodeFast(p, 12, pbEnd, expectedService, timeline, now)
    }
    fun rtBuddySetup():List<ByteArray> = listOf(
        byteArrayOf(0,0,0,0,1,0,3,0,0,0,0,0,0,0,0,0),byteArrayOf(4,0,0,0,1,0,0),
        byteArrayOf(0,0,4,0,1,0,3,0,0,0,0,0,0,0,0,0),byteArrayOf(4,0,4,0,1,0,0)
    )
    /** Total frame length, excluding no bytes. Null means not enough header bytes. */
    fun frameLength(p:ByteArray):Int? = frameLength(p, 0, p.size)
    internal fun frameLength(p:ByteArray, off:Int, end:Int):Int? {
        if(end-off<12)return null
        val descriptor=p.u(off+6) or (p.u(off+7) shl 8) or (p.u(off+8) shl 16) or (p.u(off+9) shl 24)
        // RTBuddy carries discovery/control descriptors as well as sensor data.
        // Their body is still length-delimited; rejecting one used to discard the
        // rest of the read, including any later motion frame in the same batch.
        if(descriptor<=0||descriptor and (descriptor-1)!=0)return -1
        val length=p.u(off+10) or (p.u(off+11) shl 8)
        return if(length in 1..4000)12+length else -1
    }
    /** A protobuf field referencing bytes inside the frame; no slices are copied. */
    private class Field(val id:Int,val number:Long?,val start:Int,val end:Int) {
        val length get() = end - start
    }
    private fun fields(p:ByteArray, from:Int, to:Int):List<Field>? {
        var pos=from
        fun varint():Long? {
            var result=0L
            for(i in 0..9){
                if(pos>=to)return null
                val b=p.u(pos++)
                if(i==9&&b>1)return null
                result=result or ((b and 127).toLong() shl (7*i))
                if(b<128)return result
            }
            return null
        }
        val result=mutableListOf<Field>()
        while(pos<to){
            if(result.size>=128)return null
            val key=varint()?:return null
            if(key<=0||key>Int.MAX_VALUE)return null
            val id=(key ushr 3).toInt()
            if(id==0)return null
            when((key and 7).toInt()){
                0->result+=Field(id,varint()?:return null,0,0)
                2->{val n=varint()?:return null;if(n<0||n>to-pos)return null
                    val next=pos+n.toInt()
                    result+=Field(id,null,pos,next);pos=next}
                1,5->{val n=if((key and 7L)==1L)8 else 4;if(pos+n>to)return null;pos+=n}
                else->return null
            }
        }
        return result
    }
    private fun wxFields(p:ByteArray, off:Int, end:Int):List<Field>? {
        val size=end-off
        if(size<12||p[off]!=4.toByte()||p[off+1]!=0.toByte()||p[off+2]!=4.toByte()||p[off+3]!=0.toByte()||
            p.u(off+4)!=0x17||p.u(off+5)!=0||frameLength(p,off,end)!=size||
            p.u(off+6)!=0||p.u(off+7)!=0||p.u(off+8)!=16||p.u(off+9)!=0)return null
        fields(p,off+12,end)?.let{return it}
        // WX log types with bit 4 carry a two-byte trailer outside the protobuf.
        if(size<15)return null
        val trimmed=fields(p,off+12,end-2)?:return null
        return trimmed.takeIf{(it.firstOrNull{field->field.id==2}?.number?:0) and 4L !=0L}
    }
    private fun readVarint(p:ByteArray, start:Int, to:Int):Long {
        var pos=start
        var result=0L
        for(i in 0..9){
            if(pos>=to)return -1L
            val b=p.u(pos++)
            if(i==9&&b>1)return -1L
            result=result or ((b and 127).toLong() shl (7*i))
            if(b<128)return (result shl 4) or (pos - start).toLong()
        }
        return -1L
    }

    private fun readVarintLen(p:ByteArray, start:Int, to:Int):Int {
        var pos=start
        for(i in 0..9){
            if(pos>=to)return -1
            val b=p.u(pos++)
            if(i==9&&b>1)return -1
            if(b<128)return pos - start
        }
        return -1
    }

    private fun readVarintVal(p:ByteArray, start:Int, len:Int):Long {
        var result=0L
        for(i in 0 until len) result=result or ((p.u(start+i) and 127).toLong() shl (7*i))
        return result
    }

    private fun validateProtobuf(p:ByteArray, from:Int, to:Int, requireType4Bit:Boolean):Boolean {
        var pos=from
        var count=0
        var typeMask=0L
        while(pos<to){
            if(count>=128)return false
            val kl=readVarintLen(p, pos, to);if(kl<0)return false
            val key=readVarintVal(p, pos, kl);pos+=kl
            if(key<=0||key>Int.MAX_VALUE)return false
            val id=(key ushr 3).toInt()
            if(id==0)return false
            count++
            when((key and 7).toInt()){
                0->{val vl=readVarintLen(p, pos, to);if(vl<0)return false
                    if(id==2&&requireType4Bit) typeMask=readVarintVal(p, pos, vl)
                    pos+=vl}
                2->{val nl=readVarintLen(p, pos, to);if(nl<0)return false
                    val n=readVarintVal(p, pos, nl);pos+=nl
                    if(n<0||n>to-pos)return false
                    pos+=n.toInt()}
                1,5->{val n=if((key and 7L)==1L)8 else 4;if(pos+n>to)return false;pos+=n}
                else->return false
            }
        }
        return !requireType4Bit || (typeMask and 4L) != 0L
    }

    private fun wxProtobufEnd(p:ByteArray, off:Int, end:Int):Int? {
        val size=end-off
        if(size<12||p[off]!=4.toByte()||p[off+1]!=0.toByte()||p[off+2]!=4.toByte()||p[off+3]!=0.toByte()||
            p.u(off+4)!=0x17||p.u(off+5)!=0||frameLength(p,off,end)!=size||
            p.u(off+6)!=0||p.u(off+7)!=0||p.u(off+8)!=16||p.u(off+9)!=0)return null
        if(validateProtobuf(p, off+12, end, false))return end
        if(size<15)return null
        return if(validateProtobuf(p, off+12, end-2, true)) end-2 else null
    }

    private fun hasTopField(p:ByteArray, from:Int, to:Int, targetId:Int):Boolean {
        var pos=from
        while(pos<to){
            val kl=readVarintLen(p, pos, to);if(kl<0)return false
            val key=readVarintVal(p, pos, kl);pos+=kl
            val id=(key ushr 3).toInt()
            if(id==targetId)return true
            when((key and 7).toInt()){
                0->{val vl=readVarintLen(p, pos, to);if(vl<0)return false;pos+=vl}
                2->{val nl=readVarintLen(p, pos, to);if(nl<0)return false
                    val n=readVarintVal(p, pos, nl);pos+=nl+n.toInt()}
                1->pos+=8
                5->pos+=4
                else->return false
            }
        }
        return false
    }

    private fun decodeFast(p:ByteArray, from:Int, to:Int, expectedService:Int?,
                           timeline:MotionTimeline?=null, now:Long=0L):Event.Motion? {
        var pos=from
        while(pos<to){
            val kl=readVarintLen(p, pos, to);if(kl<0)return null
            val key=readVarintVal(p, pos, kl);pos+=kl
            val id=(key ushr 3).toInt()
            val wire=(key and 7).toInt()
            when(wire){
                0->{val vl=readVarintLen(p, pos, to);if(vl<0)return null;pos+=vl}
                2->{val nl=readVarintLen(p, pos, to);if(nl<0)return null
                    val n=readVarintVal(p, pos, nl).toInt();pos+=nl
                    val fStart=pos;val fEnd=pos+n;pos=fEnd
                    if((id==3||id==7)&&n>0){
                        decodeNestedFast(p, fStart, fEnd, id==7, expectedService, timeline, now)?.let{return it}
                    }}
                1->pos+=8
                5->pos+=4
                else->return null
            }
        }
        return null
    }

    private fun decodeNestedFast(p:ByteArray, from:Int, to:Int, requireService:Boolean, expectedService:Int?,
                                 timeline:MotionTimeline?, now:Long):Event.Motion? {
        if(!validateProtobuf(p, from, to, false))return null
        var service=-1
        var hasService=false
        var blobStart=-1
        var timed=false
        var motion:Event.Motion?=null
        var pos=from
        while(pos<to){
            val kl=readVarintLen(p, pos, to);if(kl<0)return null
            val key=readVarintVal(p, pos, kl);pos+=kl
            val id=(key ushr 3).toInt()
            when((key and 7).toInt()){
                0->{val vl=readVarintLen(p, pos, to);if(vl<0)return null
                    if(requireService&&id==1&&!hasService){service=readVarintVal(p, pos, vl).toInt();hasService=true}
                    pos+=vl}
                2->{val nl=readVarintLen(p, pos, to);if(nl<0)return null
                    val n=readVarintVal(p, pos, nl).toInt();pos+=nl
                    if(id==3 && motion==null) {
                        motion=report(p,pos,n,service)
                        if(motion!=null) { blobStart=pos; timed=n==58 }
                    }
                    pos+=n}
                1->pos+=8
                5->pos+=4
                else->return null
            }
        }
        if(requireService&&!hasService)return null
        if(service!=-1 && if(expectedService!=null)service!=expectedService else (service!=6&&service!=14&&service!=16))return null
        val result = motion ?: return null
        if (timeline != null) {
            val stamp = if(timed) sensorTime(p,blobStart) else 0L
            if (!timeline.accept(now, stamp, u16(p,blobStart+54), result.side, result.orientation)) return null
        }
        // Protobuf permits the service id to follow the report.
        return if (result.service == service) result else result.copy(service=service)
    }

    private fun u16(p:ByteArray, i:Int) = p.u(i) or (p.u(i+1) shl 8)

    private fun sensorTime(p:ByteArray, start:Int):Long {
        var value=0L
        for (i in 19 downTo 12) value = (value shl 8) or p.u(start+i).toLong()
        return value
    }

    /** WX wraps the 49-byte v3 IMU report in a nine-byte header. */
    private fun report(p:ByteArray, start:Int, size:Int, service:Int):Event.Motion? {
        if (size < 58 || p.u(start)!=1 || p.u(start+9)!=3) return null
        val v3 = size == 58
        val flags = u16(p,start+10)
        if (v3 && flags and 0x80 != 0) return null
        val side=when {
            flags and 0x4000 != 0 -> 1
            flags and 0x8000 != 0 -> 2
            else -> 0
        }
        val scale = if (v3) 32767.0 else 32768.0
        val x = u16(p,start+20).toShort() / scale
        val y = u16(p,start+22).toShort() / scale
        val z = u16(p,start+24).toShort() / scale
        val n = x*x+y*y+z*z
        // Near identity is valid for a live sensor. Keep rejecting empty and unrecognized reports.
        if (n>1.01 || (n<0.01 && (!v3 || sensorTime(p,start)<=0L))) return null
        val w = sqrt(max(0.0, 1.0-n))
        val norm = sqrt(n+w*w)
        return Event.Motion(Quaternion(x/norm,y/norm,z/norm,w/norm), service, side)
    }

    fun decode(p:ByteArray,expectedService:Int?=null):Event.Motion? = decode(p, 0, p.size, expectedService)
    /** Decodes a frame that [AacpFramer] already isolated, without copying it. */
    internal fun decode(p:ByteArray, off:Int, end:Int, expectedService:Int?):Event.Motion? {
        val pbEnd=wxProtobufEnd(p, off, end)?:return null
        return decodeFast(p, off+12, pbEnd, expectedService)
    }
    private fun decodeFrom(p:ByteArray, top:List<Field>, expectedService:Int?):Event.Motion? {
        for(f in top){
            if((f.id!=3&&f.id!=7)||f.length<=0)continue
            val nested=fields(p, f.start, f.end)?:continue
            val service=if(f.id==7)nested.firstOrNull{it.id==1}?.number?.toInt()?:continue else -1
            if(service!=-1 && if(expectedService!=null)service!=expectedService else (service!=6&&service!=14&&service!=16))continue
            for(field in nested){
                if(field.id==3) report(p,field.start,field.length,service)?.let { return it }
            }
        }
        return null
    }
    /** Motion or acknowledgement, parsing the envelope once for both variants. */
    fun motionOrAcknowledgement(p:ByteArray):Event? = motionOrAcknowledgement(p, 0, p.size)
    internal fun motionOrAcknowledgement(p:ByteArray, off:Int, end:Int):Event? {
        val top=wxFields(p, off, end)?:return Event.Unknown(0x17, end - off)
        decodeFrom(p, top, null)?.let{return it}
        for(f in top){
            if(f.id!=9||f.length<=0)continue
            val nested=fields(p, f.start, f.end)?:continue
            val service=nested.firstOrNull{it.id==1}?.number?:continue
            val error=nested.firstOrNull{it.id==2}?.number?:0
            if(service in 0..255)return Event.MotionAcknowledgement(service.toInt(),error)
        }
        return Event.Unknown(0x17, end - off)
    }
    fun acknowledgement(p:ByteArray):Event.MotionAcknowledgement? = acknowledgement(p, 0, p.size)
    internal fun acknowledgement(p:ByteArray, off:Int, end:Int):Event.MotionAcknowledgement? {
        val top=wxFields(p, off, end)?:return null
        for(f in top){
            if(f.id!=9||f.length<=0)continue
            val nested=fields(p, f.start, f.end)?:continue
            val service=nested.firstOrNull{it.id==1}?.number?:continue
            val error=nested.firstOrNull{it.id==2}?.number?:0
            if(service in 0..255)return Event.MotionAcknowledgement(service.toInt(),error)
        }
        return null
    }
}

/** Learns three sensor axes from deliberate right / up / right-tilt head movements. */
class MotionCalibration {
    private var origin: Quaternion? = null
    private val axes = mutableListOf<List<Double>>()
    private val directions = DoubleArray(3 * 256)
    private val reservoir = java.util.Random(0L)
    private var frames = 0
    private var eligible = 0
    val progress get() = axes.size

    fun begin(q: Quaternion) {
        origin = q.normalized()
        frames = 0
        eligible = 0
        reservoir.setSeed(0L)
    }

    fun sample(q: Quaternion) {
        val start = origin ?: return
        frames++
        val v = (start.inverse() * q).rotationVector()
        val angle = norm(v)
        if (angle < 0.18 || angle >= 1.4) return
        // Each eligible direction gets one vote. Keep a bounded, reproducible
        // sample of a long gesture without favouring its beginning or end.
        val capacity = directions.size / 3
        eligible++
        val slot = if (eligible <= capacity) eligible - 1 else reservoir.nextInt(eligible)
        if (slot >= capacity) return
        for (k in 0..2) directions[3 * slot + k] = v[k] / angle
    }

    private fun fitAxis(): List<Double>? {
        val count = min(eligible, directions.size / 3)
        // Legacy callers may supply just one pose. A normal capture must contain
        // sustained motion, not a single spike among neutral samples.
        if (count == 0 || (frames >= 6 && count < 4)) return null
        if (axes.size == 2) {
            // Yaw and pitch already define the remaining axis up to sign.
            // A natural side tilt can include nodding. Count signed projections
            // on that normal instead of fitting a third independent axis.
            val n = cross(axes[0], axes[1])
            val length = norm(n)
            if (length < 1e-8) return null
            var positive = 0
            var negative = 0
            for (i in 0 until count) {
                val d = (n[0]*directions[3*i] + n[1]*directions[3*i+1] +
                    n[2]*directions[3*i+2]) / length
                if (d >= 0.7071067811865476) positive++
                if (d <= -0.7071067811865476) negative++
            }
            // Require a clear majority, with very little reversal.
            if (max(positive,negative)*3 < count*2 || min(positive,negative)*10 > count) return null
            val scale = (if (positive > negative) 1.0 else -1.0) / length
            return listOf(n[0]*scale, n[1]*scale, n[2]*scale)
        }
        var x = 0.0
        var y = 0.0
        var z = 0.0
        // Start with the signed mean. Reweight by inverse chord distance with
        // a 3-degree noise floor. Opposite directions must not cancel silently.
        for (pass in 0..4) {
            var sx = 0.0
            var sy = 0.0
            var sz = 0.0
            for (i in 0 until count) {
                val a = directions[3 * i]
                val b = directions[3 * i + 1]
                val c = directions[3 * i + 2]
                val agreement = x*a + y*b + z*c
                val weight = if (pass == 0) 1.0 else 1.0 / sqrt(max(0.00274, 2.0 - 2.0*agreement))
                sx += weight * a
                sy += weight * b
                sz += weight * c
            }
            val length = sqrt(sx*sx + sy*sy + sz*sz)
            if (length < 1e-8) return null
            x = sx/length
            y = sy/length
            z = sz/length
        }
        // At least three quarters must agree within 12 degrees. Reject a
        // broad or split cluster even if it happens to have a symmetric mean.
        var inliers = 0
        var agreementSum = 0.0
        for (i in 0 until count) {
            val agreement = x*directions[3*i] + y*directions[3*i+1] + z*directions[3*i+2]
            if (agreement >= 0.9781476007338057) { // cos(12 degrees)
                inliers++
                agreementSum += agreement
            }
        }
        if (4*inliers < 3*count || agreementSum < inliers*0.992546151641322) return null // cos(7 degrees)
        return listOf(x, y, z)
    }

    fun finish(): Boolean {
        if (origin == null || axes.size >= 3) return false
        origin = null
        val axis = fitAxis() ?: return false
        // For the two axes defining the front, reject >15 degrees of conflict
        // before any preference is written. Tilt only resolves handedness.
        if (axes.size == 1 && abs(dot(axes[0], axis)) > 0.25881904510252074) return false
        axes += axis
        return true
    }

    fun matrix(): List<Double>? {
        if (axes.size != 3) return null
        // Polar factor of the two unit axes. The normalized sum and difference
        // are perpendicular. Split the correction equally, regardless of order.
        val pair = dot(axes[0], axes[1])
        if (abs(pair) >= 1.0) return null
        val add = 0.5 / sqrt(1.0 + pair)
        val sub = 0.5 / sqrt(1.0 - pair)
        val yaw = axes[0].mapIndexed { i, a ->
            val b = axes[1][i]
            (a + b)*add + (a - b)*sub
        }
        val pitch = axes[0].mapIndexed { i, a ->
            val b = axes[1][i]
            (a + b)*add - (a - b)*sub
        }
        val normal = cross(yaw, pitch)
        val sign = if (dot(normal, axes[2]) < 0.0) -1.0 else 1.0
        // HID reference -> head: pitch-up=-X, roll-right=-Y, yaw-right=+Z.
        return pitch.map { -it } + normal.map { -sign*it } + yaw
    }
    companion object {
        // Factory q_bf head-to-headset quaternions extracted from macOS CoreMotion
        // (CMMediaSession::_feedAccessoryConfig:): side 1 = Left, side 2 = Right.
        private val Q_BF_PRO_LEFT = Quaternion(0.563023, -0.163421, -0.729097, 0.353152).normalized()
        private val Q_BF_PRO_RIGHT = Quaternion(0.563023, 0.163421, 0.729097, 0.353152).normalized()
        private val Q_BF_AIRPODS_3_LEFT = Quaternion(-0.350894, 0.190958, 0.082299, 0.913036).normalized()
        private val Q_BF_AIRPODS_3_RIGHT = Quaternion(-0.350894, -0.190958, -0.082299, 0.913036).normalized()
        private val Q_BF_BEATS_FIT_LEFT = Quaternion(0.528025, -0.120611, -0.825862, 0.156826).normalized()
        private val Q_BF_BEATS_FIT_RIGHT = Quaternion(0.528025, 0.120611, 0.825862, 0.156826).normalized()
        private val Q_BF_OVER_EAR = Quaternion(0.014963, 0.704552, -0.059505, 0.706995).normalized()

        /**
         * Returns a fallback 3x3 calibration matrix derived from CoreMotion's factory q_bf
         * head-to-headset transform for [model] and [side] (1=Left, 2=Right, 0=Unknown->Right).
         */
        @JvmOverloads
        fun defaultMatrix(model: String = "", side: Int = 2): List<Double> {
            val left = side == 1
            val q = when (model.trim().uppercase()) {
                "A2096", "A3184", "A2924" -> Q_BF_OVER_EAR
                "A2564", "A2565", "A2566" -> if (left) Q_BF_AIRPODS_3_LEFT else Q_BF_AIRPODS_3_RIGHT
                "A2576", "A2577" -> if (left) Q_BF_BEATS_FIT_LEFT else Q_BF_BEATS_FIT_RIGHT
                else -> if (left) Q_BF_PRO_LEFT else Q_BF_PRO_RIGHT
            }
            return fromHeadToHeadsetQuaternion(q)
        }

        /** Converts a unit q_bf quaternion (accessory -> Apple head frame) into the HID calibration matrix. */
        fun fromHeadToHeadsetQuaternion(q: Quaternion): List<Double> {
            val n = q.normalized()
            val x = n.x; val y = n.y; val z = n.z; val w = n.w
            // Apple head frame (+X=pitchUp, +Y=rollRight, +Z=yawLeft) -> HID (-X, -Y, -Z).
            val r00 = 1.0 - 2.0 * (y * y + z * z)
            val r01 = 2.0 * (x * y - z * w)
            val r02 = 2.0 * (x * z + y * w)
            val r10 = 2.0 * (x * y + z * w)
            val r11 = 1.0 - 2.0 * (x * x + z * z)
            val r12 = 2.0 * (y * z - x * w)
            val r20 = 2.0 * (x * z - y * w)
            val r21 = 2.0 * (y * z + x * w)
            val r22 = 1.0 - 2.0 * (x * x + y * y)
            return listOf(-r00, -r01, -r02, -r10, -r11, -r12, -r20, -r21, -r22)
        }

        fun apply(matrix:List<Double>,vector:List<Double>):List<Double> {
            require(matrix.size==9&&matrix.all{it.isFinite()}&&vector.size==3&&vector.all{it.isFinite()})
            return (0..2).map{r->(0..2).sumOf{c->matrix[r*3+c]*vector[c]}}
        }
        /** Same math as [apply] but writes into [out] and validates the matrix once. */
        internal fun applyInto(matrix:List<Double>,x:Double,y:Double,z:Double,out:DoubleArray) {
            require(x.isFinite()&&y.isFinite()&&z.isFinite())
            require(matrix.size==9&&matrix.all{it.isFinite()})
            out[0]=matrix[0]*x+matrix[1]*y+matrix[2]*z
            out[1]=matrix[3]*x+matrix[4]*y+matrix[5]*z
            out[2]=matrix[6]*x+matrix[7]*y+matrix[8]*z
        }
        internal fun toHeadToStageInto(x:Double,y:Double,z:Double,out:DoubleArray) {
            require(x.isFinite()&&y.isFinite()&&z.isFinite())
            val yaw=z
            val pitch=-x
            val cy=cos(yaw/2)
            val sy=sin(yaw/2)
            val cp=cos(pitch/2)
            val sp=sin(pitch/2)
            val qw=cy*cp
            val qx=cy*sp
            val qy=sy*sp
            val qz=sy*cp
            val magnitude=sqrt(qx*qx+qy*qy+qz*qz)
            val scale=if(magnitude>1e-8)2*atan2(magnitude,qw)/magnitude else 2.0
            out[0]=qx*scale;out[1]=qy*scale;out[2]=qz*scale
        }
        /** Converts calibrated HID components into Dolby's Rz(yaw) * Rx(pitch) vector. */
        fun toHeadToStage(hid: List<Double>): List<Double> {
            require(hid.size == 3 && hid.all { it.isFinite() })
            val yaw = hid[2]
            val pitch = -hid[0]
            val cy = cos(yaw / 2)
            val sy = sin(yaw / 2)
            val cp = cos(pitch / 2)
            val sp = sin(pitch / 2)
            val qw = cy * cp
            val qx = cy * sp
            val qy = sy * sp
            val qz = sy * cp
            val magnitude = sqrt(qx * qx + qy * qy + qz * qz)
            val scale = if (magnitude > 1e-8) 2 * atan2(magnitude, qw) / magnitude else 2.0
            return listOf(qx * scale, qy * scale, qz * scale)
        }
        fun norm(v:List<Double>)=sqrt(dot(v,v))
        private fun dot(a:List<Double>,b:List<Double>)=a.indices.sumOf{a[it]*b[it]}
        private fun cross(a:List<Double>,b:List<Double>)=listOf(a[1]*b[2]-a[2]*b[1],a[2]*b[0]-a[0]*b[2],a[0]*b[1]-a[1]*b[0])
    }
}
