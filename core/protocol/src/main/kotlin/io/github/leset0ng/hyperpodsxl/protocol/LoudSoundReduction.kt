/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.leset0ng.hyperpodsxl.protocol

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** AirPods BR/EDR ATT characteristic, independent of the AACP single-ear ANC setting. */
object LoudSoundReduction {
    const val PSM = 0x001f
    private const val HANDLE: Byte = 0x1b
    private const val LOCAL_MTU = 512
    private const val OP_ERROR_RSP: Byte = 0x01
    private const val ERR_INVALID_HANDLE: Byte = 0x01
    private const val ERR_REQUEST_NOT_SUPPORTED: Byte = 0x06
    private const val ERR_ATTRIBUTE_NOT_FOUND: Byte = 0x0A

    /**
     * Answers ATT requests sent by AirPods on a shared BR/EDR ATT bearer (PSM 0x1F).
     * AirPods firmware 9A348+ opens the bearer itself when Apple VendorID is present and waits
     * up to the 30s ATT transaction timeout if requests go unanswered.
     */
    @JvmStatic
    fun respondToPeer(pdu: ByteArray): ByteArray? {
        if (pdu.isEmpty()) return null
        val opcode = pdu[0].toInt() and 0xff
        val handle = if (pdu.size >= 3) {
            (pdu[1].toInt() and 0xff) or ((pdu[2].toInt() and 0xff) shl 8)
        } else 0
        fun error(code: Byte) = byteArrayOf(
            OP_ERROR_RSP,
            opcode.toByte(),
            (handle and 0xff).toByte(),
            ((handle ushr 8) and 0xff).toByte(),
            code,
        )
        fun errorZero(code: Byte) = byteArrayOf(OP_ERROR_RSP, opcode.toByte(), 0, 0, code)
        return when (opcode) {
            0x02 -> byteArrayOf(0x03, (LOCAL_MTU and 0xff).toByte(), (LOCAL_MTU ushr 8).toByte())
            0x04, 0x06, 0x08, 0x10 -> error(ERR_ATTRIBUTE_NOT_FOUND)
            0x0a, 0x0c, 0x12, 0x16 -> error(ERR_INVALID_HANDLE)
            0x0e, 0x18, 0x20 -> errorZero(ERR_REQUEST_NOT_SUPPORTED)
            0x1d -> byteArrayOf(0x1e)
            else -> null
        }
    }

    @JvmStatic
    fun supported(model: String): Boolean = when (model) {
        "A2931", "A2699", "A2698", "A3047", "A3048", "A3049", // Pro 2
        "A3063", "A3064", "A3065", // Pro 3
        "A3454" -> true // Max 2
        else -> false
    }

    /** One ATT PDU per L2CAP read. Hub toggles use 1/2, the characteristic uses 1/0. */
    @JvmStatic
    @Throws(IOException::class)
    fun exchange(input: InputStream, output: OutputStream, target: Int?): Int {
        val response = ByteArray(512)
        fun request(packet: ByteArray, opcode: Int, length: Int) {
            output.write(packet)
            output.flush()
            while (true) {
                val size = input.read(response)
                if (size < 1) throw IOException("ATT stream closed")
                val received = response[0].toInt() and 0xff
                if (received == 0x1b && size >= 3) continue // Unsolicited notification
                val peerReply = respondToPeer(response.copyOf(size))
                if (peerReply != null) {
                    output.write(peerReply)
                    output.flush()
                    continue
                }
                if (received == 0x01 && size == 5) throw IOException("ATT error ${response[4].toInt() and 0xff}")
                if (received != opcode || size != length) throw IOException("Unexpected ATT response $received ($size bytes)")
                return
            }
        }
        if (target != null) {
            require(target in 1..2)
            request(byteArrayOf(0x12, HANDLE, 0, if (target == 1) 1 else 0), 0x13, 1)
        }
        // A write response only acknowledges the request. Always read the actual setting.
        request(byteArrayOf(0x0a, HANDLE, 0), 0x0b, 2)
        return when (response[1].toInt()) {
            1 -> 1
            0 -> 2
            else -> throw IOException("Invalid Loud Sound Reduction value")
        }
    }
}
