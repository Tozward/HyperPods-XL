package io.github.leset0ng.hyperpodsxl.protocol

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import kotlin.test.*

class LoudSoundReductionTest {
    private val output = ByteArrayOutputStream()

    // BluetoothSocket returns one L2CAP SDU at a time when the receive buffer is large enough.
    private fun responses(vararg packets: ByteArray) = object : InputStream() {
        private val iterator = packets.iterator()
        override fun read(): Int = error("Expected a packet read")
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!iterator.hasNext()) return -1
            val packet = iterator.next()
            packet.copyInto(buffer, offset)
            return packet.size
        }
    }

    @Test fun readDoesNotChangeTheSetting() {
        val result = LoudSoundReduction.exchange(responses(byteArrayOf(0x0b, 1)), output, null)
        assertEquals(1, result)
        assertContentEquals(byteArrayOf(0x0a, 0x1b, 0), output.toByteArray())
    }

    @Test fun writesUseAttBooleansAndReadBackAfterAcknowledgement() {
        for ((toggle, raw) in listOf(1 to 1.toByte(), 2 to 0.toByte())) {
            output.reset()
            val input = responses(byteArrayOf(0x13), byteArrayOf(0x0b, raw))
            assertEquals(toggle, LoudSoundReduction.exchange(input, output, toggle))
            assertContentEquals(byteArrayOf(0x12, 0x1b, 0, raw, 0x0a, 0x1b, 0), output.toByteArray())
        }
    }

    @Test fun notificationAndAcknowledgementCannotOverrideTheReadback() {
        val input = responses(byteArrayOf(0x13), byteArrayOf(0x1b, 0x18, 0, 1), byteArrayOf(0x0b, 0))
        assertEquals(2, LoudSoundReduction.exchange(input, output, 1))
    }

    @Test fun errorsTruncationAndUnknownValuesAreNotReportedAsOff() {
        for (packet in listOf(byteArrayOf(1, 0x0a, 0x1b, 0, 5), byteArrayOf(0x0b), byteArrayOf(0x0b, 2),
                byteArrayOf(0x0b, 1, 0), byteArrayOf(0x13, 1))) {
            assertFailsWith<IOException> { LoudSoundReduction.exchange(responses(packet), output, null) }
        }
        assertFailsWith<IOException> { LoudSoundReduction.exchange(responses(byteArrayOf(0x13)), output, 1) }
        assertFailsWith<IOException> { LoudSoundReduction.exchange(responses(byteArrayOf(0x0b, 1)), output, 1) }
        val timeout = object : InputStream() { override fun read(): Int = throw SocketTimeoutException() }
        assertFailsWith<SocketTimeoutException> { LoudSoundReduction.exchange(timeout, output, 2) }
    }

    @Test fun hubControlIsSeparateFromSingleEarAnc() {
        val id = ControlCommands.LOUD_SOUND_REDUCTION
        assertTrue(ControlCommands.allowed(id, listOf(1)))
        assertTrue(ControlCommands.allowed(id, listOf(2)))
        assertFalse(ControlCommands.allowed(id, listOf(0)))
        assertFalse(ControlCommands.allowed(id, listOf(1, 0)))
        assertEquals(listOf(2), ControlCommands.valuesForWrite(id, 2, listOf(1, 0, 0, 0)))
        assertFailsWith<IllegalArgumentException> { Aacp.control(id, listOf(1)) }
        assertFailsWith<IllegalArgumentException> { LoudSoundReduction.exchange(responses(), output, 0) }
        assertEquals(0, output.size())
    }

    @Test fun modelsMatchTheHeadsetCapabilities() {
        for (model in listOf("A2698", "A3047", "A3063", "A3064", "A3065", "A3454")) {
            assertTrue(LoudSoundReduction.supported(model))
        }
        for (model in listOf("", "A3441", "A3531", "A2083", "unknown")) {
            assertFalse(LoudSoundReduction.supported(model))
        }
    }

    @Test fun peerAttRequestsReceiveExpectedResponses() {
        assertEquals(listOf<Byte>(0x03, 0x00, 0x02), LoudSoundReduction.respondToPeer(byteArrayOf(0x02, 0x17, 0x00))?.toList())
        assertEquals(listOf<Byte>(0x01, 0x10, 0x01, 0x00, 0x0a), LoudSoundReduction.respondToPeer(byteArrayOf(0x10, 0x01, 0x00))?.toList())
        assertEquals(listOf<Byte>(0x01, 0x0a, 0x1b, 0x00, 0x01), LoudSoundReduction.respondToPeer(byteArrayOf(0x0a, 0x1b, 0x00))?.toList())
        assertEquals(listOf<Byte>(0x01, 0x0e, 0x00, 0x00, 0x06), LoudSoundReduction.respondToPeer(byteArrayOf(0x0e, 0x01, 0x00))?.toList())
        assertEquals(listOf<Byte>(0x1e), LoudSoundReduction.respondToPeer(byteArrayOf(0x1d, 0x1b, 0x00, 0x01))?.toList())
        assertEquals(null, LoudSoundReduction.respondToPeer(byteArrayOf(0x0b, 0x01)))
        assertEquals(null, LoudSoundReduction.respondToPeer(byteArrayOf()))
    }
}
