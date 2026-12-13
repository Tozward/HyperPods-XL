/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.leset0ng.hyperpodsxl.protocol

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** AirPods BR/EDR ATT characteristic, independent of the AACP single-ear ANC setting. */
object LoudSoundReduction {
    const val PSM = 0x001f
    private const val HANDLE: Byte = 0x1b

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
