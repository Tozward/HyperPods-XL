/* SPDX-License-Identifier: GPL-3.0-or-later
 * Protocol definitions derived from LibrePods, Copyright (C) 2025 LibrePods contributors.
 * HyperPods-XL: rewritten bounded parsers and command framing, 2026.
 * See THIRD_PARTY.md and LICENSE for attribution and license terms.
 */
package io.github.leset0ng.hyperpodsxl.protocol

data class Battery(val component: Int, val level: Int?, val charging: Boolean, val connected: Boolean)
data class ConnectedPeer(val mac: String, val info1: Int, val info2: Int)
data class ConversationTuning(val duckLevel: Float, val rampMs: Long)
sealed interface Event {
    data class Batteries(val values: List<Battery>) : Event
    data class Control(val id: Int, val value: List<Int>) : Event
    // The wire order is primary/secondary, not fixed left/right.
    data class Wearing(val primary: WearState, val secondary: WearState) : Event {
        val inEarCount: Int get() = (if (primary == WearState.IN_EAR) 1 else 0) + (if (secondary == WearState.IN_EAR) 1 else 0)
    }
    data class Information(val name: String, val model: String, val firmware: String) : Event
    data class Equalizer(val state: Int, val low: Int, val mid: Int, val high: Int) : Event
    data class CardStatus(val flags: List<Int>) : Event
    // Preserve firmware values. The controller decides which subtype/status is supported.
    data class Conversation(val subtype: Int, val status: Int) : Event
    data class ConversationTunings(val size: Int, val tunings: List<ConversationTuning> = emptyList()) : Event
    // Keep the peer MAC out of data-class equality and toString() so logs never leak addresses.
    data class AudioSource(val state: Int) : Event {
        var mac: String = ""
            private set

        internal constructor(state: Int, mac: String) : this(state) {
            this.mac = mac
        }
    }
    data class ConnectedDevices(val devices: List<ConnectedPeer>) : Event {
        override fun toString() = "ConnectedDevices(count=${devices.size})"
    }
    data class SmartRouting(
        val senderMac: String,
        val setOwnershipToFalse: Boolean,
        val reverseBannerTapped: Boolean,
        val showNearbyUi: Boolean,
        val deviceHint: String?,
        val otherDeviceAudioCategory: Int? = null,
        val hijackRequest: Boolean = false,
        val hijackRequestId: Int? = null,
        val audioRoutingScore: Int? = null,
    ) : Event {
        override fun toString() =
            "SmartRouting(setOwnershipToFalse=$setOwnershipToFalse, reverse=$reverseBannerTapped, " +
                "nearbyUi=$showNearbyUi, category=$otherDeviceAudioCategory, " +
                "hijackRequest=$hijackRequest, score=$audioRoutingScore)"
    }
    data class Motion(val orientation:Quaternion,val service:Int,val side:Int=0):Event
    data class MotionAcknowledgement(val service:Int,val error:Long=0):Event
    // Per-category adaptive volume targets in percent plus the firmware's ramp times.
    data class AdaptiveVolume(
        val media: Int,
        val telephony: Int,
        val voice: Int,
        val rampUpMs: Int,
        val rampDownMs: Int,
    ) : Event
    // Volume DRC metadata: the mode stays raw, the version is 0 or 1.
    data class VolumeDrc(val mode: Int, val version: Int) : Event
    class Keys(val values: Map<Int, ByteArray>) : Event { override fun toString() = "Keys(redacted)" }
    data class Unknown(val opcode: Int, val length: Int) : Event
}

object Aacp {
    const val PSM = 0x1001
    /** The 4-byte AACP header; callers must not mutate this shared array. */
    val header = byteArrayOf(4, 0, 4, 0)
    // LibrePods 2.0.0-alpha.3 negotiates AACP 1.3 with the AirPods 5 family.
    val handshake get() = byteArrayOf(0, 0, 4, 0, 1, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    fun notifications() = header + byteArrayOf(0x0f, 0, -1, -1, -1, -1)
    // Source feature bit 3 advertises support for the 0x4c adaptive volume exchange.
    fun features() = header + byteArrayOf(0x4d, 0, 0xdf.toByte(), 0, 0, 0, 0, 0, 0, 0)
    /** Negotiate a newly opened direct socket. Some firmware sends its settings only once per L2CAP connection. */
    fun settingsRequest(): List<ByteArray> = listOf(handshake, features(), notifications())
    fun keyRequest(type: Int): ByteArray { require(type == 1 || type == 4); return header + byteArrayOf(0x30, 0, type.toByte(), 0) }
    fun control(id: Int, values: List<Int>): ByteArray {
        require(id in 0..255 && values.size in 1..4 && values.all { it in 0..255 })
        return header + byteArrayOf(9, 0, id.toByte()) + ByteArray(4) { values.getOrElse(it) { 0 }.toByte() }
    }
    fun rename(name: String): ByteArray {
        val data = name.trim().toByteArray(Charsets.UTF_8)
        require(data.size in 1..32 && 0.toByte() !in data)
        return header + byteArrayOf(0x1a, 0, 1, data.size.toByte(), 0) + data
    }
    fun equalizer(values: List<Int>): ByteArray {
        require(values.size == 4 && values[0] in 1..2 && values.drop(1).all { it in 0..100 })
        return header + byteArrayOf(0x63, 0, 5, 0, 1) + values.map { it.toByte() }.toByteArray()
    }
    /** Report a manual change, including whether a ramp was in progress at that point. */
    fun manualVolume(category: Int, current: Int, updated: Int, ramping: Boolean): ByteArray {
        require(category in 1..3 && current in 0..100 && updated in 0..100)
        val payload = byteArrayOf(3, category.toByte(), current.toByte(), updated.toByte(), if (ramping) 1 else 0)
        // AACP header, opcode, a zero byte, then the payload length as UInt16LE and the payload.
        return header + byteArrayOf(0x4c, 0, payload.size.toByte(), (payload.size ushr 8).toByte()) + payload
    }
    /** Report adaptive volume ramp completion (0x4C subtype 2) with category and reason. */
    fun rampEnd(category: Int, current: Int, reason: Int): ByteArray {
        require(category in 1..3 && current in 0..100 && reason in 0..255)
        val payload = byteArrayOf(2, current.toByte(), category.toByte(), reason.toByte())
        return header + byteArrayOf(0x4c, 0, payload.size.toByte(), (payload.size ushr 8).toByte()) + payload
    }
    /** Notify accessory whether conversation awareness should pause (e.g., mic in use = reason 3). */
    @JvmOverloads
    fun conversationPause(paused: Boolean, reason: Int = 3): ByteArray {
        val payload = byteArrayOf(3, if (paused) 1 else 0, reason.coerceIn(0, 255).toByte())
        return header + byteArrayOf(0x4b, 0, payload.size.toByte(), 0) + payload
    }
    /** Request accessory conversation awareness session reset. */
    @JvmOverloads
    fun conversationReset(state: Int = 1): ByteArray {
        val payload = byteArrayOf(5, state.coerceIn(0, 255).toByte())
        return header + byteArrayOf(0x4b, 0, payload.size.toByte(), 0) + payload
    }
    fun hasDataHeader(packet: ByteArray): Boolean =
        packet.size >= 6 && packet[0] == 4.toByte() && packet[1] == 0.toByte() &&
            packet[2] == 4.toByte() && packet[3] == 0.toByte()

    fun decode(packet: ByteArray): Event? {
        if (!hasDataHeader(packet)) return null
        val opcode = packet.u(4)
        return when (opcode) {
            4 -> {
                if (packet.size < 7) return null
                val count = packet.u(6)
                if (count !in 1..8 || packet.size < 7 + count * 5) return null
                val values = ArrayList<Battery>(count)
                for (i in 0 until count) {
                    val pos = 7 + i * 5
                    val component = packet.u(pos)
                    if (component != 2 && component != 4 && component != 8) continue
                    val status = packet.u(pos + 3)
                    values.add(Battery(component, packet.u(pos + 2).takeIf { it <= 100 && status != 4 }, status == 1, status != 4))
                }
                Event.Batteries(values)
            }
            9 -> if (packet.size >= 8) {
                val size = packet.size - 7
                val values = ArrayList<Int>(size)
                for (i in 0 until size) values.add(packet.u(7 + i))
                Event.Control(packet.u(6), values)
            } else null
            6 -> {
                if (packet.size != 8) return null
                val primary = WearState.fromWire(packet.u(6)) ?: return null
                val secondary = WearState.fromWire(packet.u(7)) ?: return null
                Event.Wearing(primary, secondary)
            }
            0x1d -> {
                val text = String(packet, 6, packet.size - 6, Charsets.UTF_8)
                val fields = text.split('\u0000').filter { it.isNotBlank() }
                val modelIndex = fields.indexOfFirst { MODEL_NAME.matches(it) }
                if (modelIndex < 0) return null
                val firmware = fields.drop(modelIndex + 3).firstOrNull { FIRMWARE_NAME.matches(it) }
                    ?: fields.getOrElse(modelIndex + 3) { "" }
                Event.Information(fields.getOrElse(modelIndex - 1) { "AirPods" }, fields[modelIndex], firmware)
            }
            0x31 -> {
                if (packet.size < 7 || packet.u(6) > 8) return null
                val keys = mutableMapOf<Int, ByteArray>()
                var pos = 7
                repeat(packet.u(6)) {
                    if (pos + 4 > packet.size) return null
                    val type = packet.u(pos) or (packet.u(pos+1) shl 8)
                    val length = packet.u(pos + 2) or (packet.u(pos + 3) shl 8)
                    pos += 4
                    if (length > 256 || pos + length > packet.size) return null
                    if ((type == 1 || type == 4) && length == 16) keys[type] = packet.copyOfRange(pos, pos + length)
                    pos += length
                }
                Event.Keys(keys)
            }
            0x63 -> if (packet.size >= 13 && packet.u(6) == 5 && packet.u(7) == 0
                && packet.u(9) in 1..2 && (10..12).all { packet.u(it) <= 100 })
                Event.Equalizer(packet.u(9),packet.u(10),packet.u(11),packet.u(12)) else null
            0x4e -> if (packet.size == 14) {
                val values = ArrayList<Int>(8)
                for (i in 6 until 14) values.add(packet.u(i))
                Event.CardStatus(values)
            } else null
            0x4b -> {
                val length = conversationFrameLength(packet) ?: return null
                if (length < 0 || packet.size != length) return null
                if (length == 10) Event.Conversation(packet.u(8), packet.u(9))
                else if (packet.u(8) == 2 && length >= 188) Event.ConversationTunings(length - 8, decodeConversationTunings(packet))
                else Event.Unknown(opcode, packet.size)
            }
            0x0e -> if (packet.u(5) == 0 && packet.size == 13 && packet.u(12) in 0..2)
                Event.AudioSource(packet.u(12), formatMac(packet, 6, reversed = true)) else null
            0x2e -> decodeConnectedDevices(packet)
            0x11 -> decodeSmartRouting(packet)
            0x17 -> MotionCodec.motionOrAcknowledgement(packet)
            0x4c -> decodeAdaptiveVolume(packet)
            else -> Event.Unknown(opcode, packet.size)
        }
    }
    /** Conversation and volume reports both carry a UInt16LE payload size after the opcode. */
    internal fun audioFrameLength(packet: ByteArray): Int? = audioFrameLength(packet, 0, packet.size)

    internal fun audioFrameLength(packet: ByteArray, off: Int, end: Int): Int? {
        if (end - off < 8) return null
        if (packet.u(off + 5) != 0) return -1
        val size = packet.u(off + 6) or (packet.u(off + 7) shl 8)
        // Bound unknown variants so corrupt lengths cannot block the control/motion stream.
        return if (size in 1..64) 8 + size else -1
    }

    internal fun conversationFrameLength(packet: ByteArray): Int? = conversationFrameLength(packet, 0, packet.size)

    internal fun conversationFrameLength(packet: ByteArray, off: Int, end: Int): Int? {
        if (end - off < 8) return null
        if (packet.u(off + 5) != 0) return -1
        val size = packet.u(off + 6) or (packet.u(off + 7) shl 8)
        if (size in 1..64) return 8 + size
        if (size in 180..512) {
            if (end - off < 9) return null
            if (packet.u(off + 8) == 2) return 8 + size
        }
        return -1
    }

    private fun decodeConversationTunings(packet: ByteArray): List<ConversationTuning> {
        // Payload starts at offset 8; the 12 (duckLevel, rampSecs) float32LE pairs sit at payload + 84 (packet + 92).
        val base = 92
        if (packet.size < base + 96) return emptyList()
        return List(12) { index ->
            val offset = base + index * 8
            val rawLevel = floatLe(packet, offset)
            val rawRampSecs = floatLe(packet, offset + 4)
            val duckLevel = if (rawLevel.isFinite()) rawLevel.coerceIn(0f, 1f) else 1f
            val rampSecs = if (rawRampSecs.isFinite()) rawRampSecs.coerceIn(0f, 3f) else 0.3f
            ConversationTuning(duckLevel, (rampSecs * 1000f).toLong())
        }
    }

    private fun floatLe(packet: ByteArray, offset: Int): Float {
        val bits = packet.u(offset) or
            (packet.u(offset + 1) shl 8) or
            (packet.u(offset + 2) shl 16) or
            (packet.u(offset + 3) shl 24)
        return Float.fromBits(bits)
    }

    private fun decodeAdaptiveVolume(packet: ByteArray): Event? {
        if (audioFrameLength(packet) != packet.size) return null
        return when (packet.u(8)) {
            1 -> if (packet.size == 16 && (9..11).all { packet.u(it) <= 100 }) {
                Event.AdaptiveVolume(
                    media = packet.u(9), telephony = packet.u(10), voice = packet.u(11),
                    rampUpMs = packet.u(12) or (packet.u(13) shl 8),
                    rampDownMs = packet.u(14) or (packet.u(15) shl 8),
                )
            } else null
            4 -> if (packet.size == 11 && packet.u(10) in 0..1) Event.VolumeDrc(packet.u(9), packet.u(10)) else null
            else -> Event.Unknown(packet.u(4), packet.size)
        }
    }

    internal fun connectedDevicesFrameLength(packet: ByteArray): Int? =
        connectedDevicesFrameLength(packet, 0, packet.size)

    internal fun connectedDevicesFrameLength(packet: ByteArray, off: Int, end: Int): Int? {
        if (end - off < 9) return null
        val count = packet.u(off + 8)
        return if (count in 0..8) 9 + count * 8 else -1
    }

    internal fun smartRoutingFrameLength(packet: ByteArray): Int? = smartRoutingFrameLength(packet, 0, packet.size)

    internal fun smartRoutingFrameLength(packet: ByteArray, off: Int, end: Int): Int? {
        if (end - off < 14) return null
        val payloadLength = packet.u(off + 12) or (packet.u(off + 13) shl 8)
        return if (payloadLength in 1..1024) 14 + payloadLength else -1
    }

    private fun decodeConnectedDevices(packet: ByteArray): Event.ConnectedDevices? {
        val expected = connectedDevicesFrameLength(packet) ?: return null
        if (expected < 0 || packet.size < expected) return null
        val count = packet.u(8)
        val devices = ArrayList<ConnectedPeer>(count)
        for (i in 0 until count) {
            val offset = 9 + i * 8
            devices.add(ConnectedPeer(
                mac = formatMac(packet, offset, reversed = false),
                info1 = packet.u(offset + 6),
                info2 = packet.u(offset + 7),
            ))
        }
        return Event.ConnectedDevices(devices)
    }

    private fun decodeSmartRouting(packet: ByteArray): Event.SmartRouting? {
        if (packet.size < 14) return null
        val senderMac = formatMac(packet, 6, reversed = true)
        val payload = packet.copyOfRange(14, packet.size)
        val text = payload.toString(Charsets.ISO_8859_1)
        val hint = extractOpackString(payload, "btName") ?: when {
            "iPad" in text -> "iPad"
            "Mac" in text -> "Mac"
            "iPhone" in text -> "iPhone"
            "Linux" in text -> "Linux"
            "Android" in text -> "Android"
            else -> null
        }
        val otherCategory = extractOpackInt(payload, "otherDeviceAudioCategory")
        val hijackScore = extractOpackInt(payload, "audioRoutingScore")
        val hijackRequestId = extractOpackInt(payload, "audioRoutingRequestID")
        val hijackRequest = extractOpackKeyPresent(payload, "audioRoutingHijackRequest") ||
            "audioRoutingHijackRequest" in text
        return Event.SmartRouting(
            senderMac = senderMac,
            setOwnershipToFalse = "SetOwnershipToFalse" in text,
            reverseBannerTapped = "ReverseBannerTapped" in text,
            showNearbyUi = "ShowNearbyUI" in text,
            deviceHint = hint,
            otherDeviceAudioCategory = otherCategory,
            hijackRequest = hijackRequest,
            hijackRequestId = hijackRequestId,
            audioRoutingScore = hijackScore,
        )
    }

    /** Finds the byte offset immediately after an OPACK string key, or -1 if absent. */
    private fun findOpackValueOffset(payload: ByteArray, keyName: String): Int {
        val keyBytes = keyName.toByteArray(Charsets.UTF_8)
        val header = if (keyBytes.size <= 31) {
            byteArrayOf((0x40 + keyBytes.size).toByte()) + keyBytes
        } else {
            byteArrayOf(0x61, keyBytes.size.toByte()) + keyBytes
        }
        outer@ for (i in 0..(payload.size - header.size)) {
            for (j in header.indices) {
                if (payload[i + j] != header[j]) continue@outer
            }
            return i + header.size
        }
        return -1
    }

    private fun extractOpackKeyPresent(payload: ByteArray, keyName: String): Boolean {
        val pos = findOpackValueOffset(payload, keyName)
        return pos >= 0 && pos < payload.size
    }

    /** Extracts an OPACK integer value following [keyName], or null if absent/unsupported. */
    private fun extractOpackInt(payload: ByteArray, keyName: String): Int? {
        val pos = findOpackValueOffset(payload, keyName)
        if (pos < 0 || pos >= payload.size) return null
        val tag = payload[pos].toInt() and 0xFF
        return when {
            tag in 0x08..0x2F -> tag - 0x08
            tag == 0x30 && pos + 1 < payload.size -> payload[pos + 1].toInt() and 0xFF
            tag == 0x31 && pos + 2 < payload.size ->
                (payload[pos + 1].toInt() and 0xFF) or ((payload[pos + 2].toInt() and 0xFF) shl 8)
            tag == 0x32 && pos + 4 < payload.size ->
                (payload[pos + 1].toInt() and 0xFF) or
                    ((payload[pos + 2].toInt() and 0xFF) shl 8) or
                    ((payload[pos + 3].toInt() and 0xFF) shl 16) or
                    ((payload[pos + 4].toInt() and 0xFF) shl 24)
            tag == 0x33 && pos + 8 < payload.size ->
                (payload[pos + 1].toInt() and 0xFF) or
                    ((payload[pos + 2].toInt() and 0xFF) shl 8) or
                    ((payload[pos + 3].toInt() and 0xFF) shl 16) or
                    ((payload[pos + 4].toInt() and 0xFF) shl 24)
            else -> null
        }
    }

    /** Extracts a UTF-8 OPACK string value following [keyName], if present. */
    private fun extractOpackString(payload: ByteArray, keyName: String): String? {
        val pos = findOpackValueOffset(payload, keyName)
        if (pos < 0 || pos >= payload.size) return null
        val tag = payload[pos].toInt() and 0xFF
        val start: Int
        val len: Int
        when {
            tag in 0x41..0x5F -> {
                start = pos + 1
                len = tag - 0x40
            }
            tag == 0x61 && pos + 1 < payload.size -> {
                start = pos + 2
                len = payload[pos + 1].toInt() and 0xFF
            }
            else -> return null
        }
        if (len !in 1..64 || start + len > payload.size) return null
        val raw = payload.copyOfRange(start, start + len).toString(Charsets.UTF_8)
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (ch >= ' ' && ch != '\u007F') append(ch)
            }
        }.trim()
        return cleaned.ifEmpty { null }
    }

    private fun formatMac(packet: ByteArray, offset: Int, reversed: Boolean): String {
        val out = StringBuilder(17)
        for (i in 0 until 6) {
            if (i > 0) out.append(':')
            val index = if (reversed) offset + 5 - i else offset + i
            val value = packet.u(index)
            out.append(HEX_CHARS[value ushr 4]).append(HEX_CHARS[value and 0x0f])
        }
        return out.toString()
    }
    private val MODEL_NAME = Regex("A[0-9]{4}")
    private val FIRMWARE_NAME = Regex("[0-9]+[A-Z][0-9]+[a-z]?")
    private val HEX_CHARS = "0123456789ABCDEF"
}

/** Latest state from a live stream, for a client that attaches after the initial reports. */
class AacpReports {
    // The native reader only sees incoming traffic. In particular, zero bytes at the
    // end of a connection response must not join the next header as an outgoing handshake.
    private val framer = AacpFramer(acceptHandshake = false)
    private val latest = linkedMapOf<Int, ByteArray>()

    fun feed(data: ByteArray): List<ByteArray> = feed(data, 0, data.size)

    fun feed(data: ByteArray, offset: Int, length: Int): List<ByteArray> {
        val frames = framer.feed(data, offset, length)
        if (frames.isEmpty()) return frames
        for (frame in frames) {
            val opcode = frame.u(4)
            // High-rate motion frames are never part of the replay snapshot; skip decoding them.
            if (opcode == 0x17) continue
            val event = Aacp.decode(frame) ?: continue
            val key = when (opcode) {
                // Identity keys are persistent session state. Keep them in the snapshot so a
                // client attaching after AirCore's initial key exchange can still decrypt case
                // status advertisements.
                0x04, 0x06, 0x0e, 0x1d, 0x2e, 0x4e, 0x63 -> opcode
                0x31 -> {
                    val types = (event as? Event.Keys)?.values?.keys?.fold(0) { mask, type ->
                        mask or (1 shl type)
                    } ?: 0
                    if (types == 0) continue
                    0x3100 or types
                }
                0x09 -> 0x100 + frame.u(6)
                else -> continue
            }
            latest[key] = frame
        }
        return frames
    }

    fun snapshot(): List<ByteArray> = latest.values.toList()
}
internal fun ByteArray.u(index: Int) = this[index].toInt() and 255

/** Frame known fixed/length-bearing messages; unknown messages retain their L2CAP SDU boundary. */
class AacpFramer(private val acceptHandshake: Boolean = true) {
    private var buffer = ByteArray(256)
    private var start = 0
    private var end = 0

    fun feed(data: ByteArray): List<ByteArray> = feed(data, 0, data.size)

    fun feed(data: ByteArray, offset: Int, length: Int): List<ByteArray> {
        if (length <= 0) return emptyList()
        val pending = end - start
        if (pending + length > 65536) {
            start = 0
            end = 0
            return emptyList()
        }
        if (buffer.size - end < length) {
            if (buffer.size < pending + length) {
                var capacity = buffer.size
                while (capacity < pending + length) capacity = capacity shl 1
                buffer = buffer.copyOf(capacity)
            }
            if (start > 0) {
                System.arraycopy(buffer, start, buffer, 0, pending)
                start = 0
                end = pending
            }
        }
        System.arraycopy(data, offset, buffer, end, length)
        end += length

        var result: ArrayList<ByteArray>? = null
        while (start < end) {
            val available = end - start
            if (available < 4) break
            if (acceptHandshake && isHandshake(buffer, start)) {
                if (available < 16) break
                start += 16
                continue
            }
            if (!isHeader(buffer, start)) {
                start++
                continue
            }
            if (available < 7) break
            val opcode = buffer[start + 4].toInt() and 255
            val size = when (opcode) {
                4 -> {
                    val count = buffer[start + 6].toInt() and 255
                    if (count in 1..8) 7 + count * 5 else -1
                }
                9 -> 11
                6 -> 8
                0x31 -> keyLength(buffer, start, end) ?: break
                0x63 -> 13
                0x4e -> 14
                0x4b -> Aacp.conversationFrameLength(buffer, start, end) ?: break
                0x4c -> Aacp.audioFrameLength(buffer, start, end) ?: break
                0x0e -> 13
                0x11 -> Aacp.smartRoutingFrameLength(buffer, start, end) ?: break
                0x2e -> Aacp.connectedDevicesFrameLength(buffer, start, end) ?: break
                0x17 -> MotionCodec.frameLength(buffer, start, end) ?: break
                else -> {
                    val next = findHeader(buffer, start + 4, end)
                    if (next != null) next - start else available
                }
            }
            if (size !in 6..4096) {
                // Resynchronize on an actual AACP header. Byte-at-a-time
                // skipping could mistake corrupt length bytes followed by
                // the next frame for a 16-byte handshake and swallow it.
                val next = findHeader(buffer, start + 4, end)
                if (next != null) {
                    start = next
                    continue
                }
                var prefix = 0
                for (n in 3 downTo 1) {
                    if (available >= n && matchesHeaderPrefix(buffer, end - n, n)) {
                        prefix = n
                        break
                    }
                }
                if (prefix > 0) System.arraycopy(buffer, end - prefix, buffer, 0, prefix)
                start = 0
                end = prefix
                break
            }
            if (available < size) break
            val out = result ?: ArrayList<ByteArray>(4).also { result = it }
            out.add(buffer.copyOfRange(start, start + size))
            start += size
        }
        val remaining = end - start
        if (remaining <= 0) {
            start = 0
            end = 0
        } else if (start > 0) {
            System.arraycopy(buffer, start, buffer, 0, remaining)
            start = 0
            end = remaining
        }
        return result ?: emptyList()
    }

    private fun keyLength(p: ByteArray, off: Int, end: Int): Int? {
        if (p.u(off + 6) > 8) return 65537
        var pos = off + 7
        repeat(p.u(off + 6)) {
            if (pos + 4 > end) return null
            val length = p.u(pos + 2) or (p.u(pos + 3) shl 8)
            if (length > 256) return 65537
            pos += 4 + length
        }
        return pos - off
    }

    private companion object {
        fun isHeader(p: ByteArray, off: Int): Boolean =
            p[off] == 4.toByte() && p[off + 1] == 0.toByte() &&
                p[off + 2] == 4.toByte() && p[off + 3] == 0.toByte()

        fun isHandshake(p: ByteArray, off: Int): Boolean =
            p[off] == 0.toByte() && p[off + 1] == 0.toByte() &&
                p[off + 2] == 4.toByte() && p[off + 3] == 0.toByte()

        fun matchesHeaderPrefix(p: ByteArray, off: Int, length: Int): Boolean {
            for (i in 0 until length) {
                val expected = when (i) { 0 -> 4; 2 -> 4; else -> 0 }
                if (p[off + i].toInt() and 255 != expected) return false
            }
            return true
        }

        fun findHeader(p: ByteArray, from: Int, end: Int): Int? {
            var i = from
            while (i + 4 <= end) {
                if (isHeader(p, i)) return i
                i++
            }
            return null
        }
    }
}
