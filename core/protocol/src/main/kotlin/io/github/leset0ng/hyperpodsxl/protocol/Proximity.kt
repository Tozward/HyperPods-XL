/* SPDX-License-Identifier: GPL-3.0-or-later
 * Based on BLEManager/BluetoothCryptography in LibrePods (C) 2025 LibrePods contributors.
 * HyperPods-XL: strict identity validation, null handling, and lid-session state, 2026.
 */
package io.github.leset0ng.hyperpodsxl.protocol

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Cached AES-ECB primitives. `Cipher.getInstance` + `init` dominated every advertisement
 * decode; one initialized cipher per key and thread removes that cost. Ciphers are not
 * thread-safe, hence the ThreadLocal. Keys are copied so a caller mutating its array cannot
 * alias another entry.
 */
internal object AesEcb {
    private class Key(val bytes: ByteArray) {
        override fun equals(other: Any?) = other is Key && bytes.contentEquals(other.bytes)
        override fun hashCode() = bytes.contentHashCode()
    }

    private val encryptors = ThreadLocal.withInitial { HashMap<Key, Cipher>(4) }
    private val decryptors = ThreadLocal.withInitial { HashMap<Key, Cipher>(4) }

    fun encrypt(key: ByteArray, input: ByteArray, offset: Int, length: Int): ByteArray =
        cipher(encryptors.get(), Cipher.ENCRYPT_MODE, key).doFinal(input, offset, length)

    fun decrypt(key: ByteArray, input: ByteArray, offset: Int, length: Int): ByteArray =
        cipher(decryptors.get(), Cipher.DECRYPT_MODE, key).doFinal(input, offset, length)

    private fun cipher(cache: HashMap<Key, Cipher>, mode: Int, key: ByteArray): Cipher {
        val lookup = Key(key)
        cache[lookup]?.let { return it }
        if (cache.size >= 8) cache.clear()
        val created = Cipher.getInstance("AES/ECB/NoPadding")
        created.init(mode, SecretKeySpec(key, "AES"))
        cache[lookup] = created
        return created
    }
}

data class Proximity(
    val modelId: Int,
    val lidOpen: Boolean,
    val batteries: List<Battery>,
    val precise: Boolean,
    val inEar: Boolean = false,
    val primaryInCase: Boolean = false,
    val secondaryInCase: Boolean = false,
    val sourceCount: Int = 0,
    val audioState: Int = 0,
    val lastConnectSuffix: String = "",
) {
    val anyInCase: Boolean get() = primaryInCase || secondaryInCase
    val bothInCase: Boolean get() = primaryInCase && secondaryInCase
    val remoteAudioActive: Boolean get() = audioState != 0

    fun lastConnectMatches(localMac: String?): Boolean {
        if (lastConnectSuffix.length != 8 || localMac.isNullOrBlank()) return false
        return localMac.endsWith(lastConnectSuffix, ignoreCase = true)
    }
}
/** Apple manufacturer data may contain several length-prefixed Continuity messages. */
object AppleAdvertisement {
    fun proximityMessages(data: ByteArray): List<ByteArray> {
        val messages=mutableListOf<ByteArray>()
        var offset=0
        while(offset+2<=data.size) {
            val length=data.u(offset+1)
            val end=offset+2+length
            if(length==0 || end>data.size)break
            if(data.u(offset)==7)messages+=data.copyOfRange(offset,end)
            offset=end
        }
        return messages
    }
}
object ProximityCodec {
    private val HEX = "0123456789ABCDEF"

    /** Parses "AA:BB:CC:DD:EE:FF" into 6 bytes, or null when malformed. */
    internal fun parseMac(address: String, out: ByteArray): Boolean {
        if (address.length != 17) return false
        for (i in 0 until 6) {
            val base = i * 3
            val hi = hexDigit(address[base])
            val lo = hexDigit(address[base + 1])
            if (hi < 0 || lo < 0) return false
            if (i < 5 && address[base + 2] != ':') return false
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return true
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    fun matchesIdentity(address: String, irk: ByteArray): Boolean {
        if (irk.size != 16) return false
        // addr is in display order: A0..A5. The advertisement carries the hash in A3..A5
        // and the prand in A0..A2 (with the random-address bit set in A0).
        val addr = ByteArray(6)
        if (!parseMac(address, addr)) return false
        if ((addr[0].toInt() and 0xc0) != 0x40) return false
        // Reference algorithm: rpa = reverse(addr) = [A5,A4,A3,A2,A1,A0]; block[0..2] =
        // rpa[3..5] = [A2,A1,A0]; cipher input is reverse(block) = [0...0,A0,A1,A2]. The
        // reversed ciphertext truncated to 3 bytes must equal rpa[0..2] = [A5,A4,A3].
        val input = ByteArray(16).also {
            it[13] = addr[0]; it[14] = addr[1]; it[15] = addr[2]
        }
        val reversedKey = ByteArray(16).also { k ->
            for (i in 0 until 16) k[i] = irk[15 - i]
        }
        val encrypted = runCatching { AesEcb.encrypt(reversedKey, input, 0, 16) }.getOrNull() ?: return false
        return encrypted[15] == addr[5] && encrypted[14] == addr[4] && encrypted[13] == addr[3]
    }

    fun decode(data: ByteArray, encryptionKey: ByteArray? = null): Proximity? {
        if (data.size < 11 || data.u(0) != 7 || data.u(1) + 2 != data.size) return null
        val flags = data.u(5)
        val swapped = (flags and 0x20) == 0
        val decrypted = if (data.size >= 27 && encryptionKey?.size == 16)
            runCatching { AesEcb.decrypt(encryptionKey, data, data.size - 16, 16) }.getOrNull()
        else null
        val batteries = if (decrypted != null) {
            val leftIndex = if (swapped) 2 else 1
            val rightIndex = if (swapped) 1 else 2
            val l = decrypted.u(leftIndex)
            val r = decrypted.u(rightIndex)
            val c = decrypted.u(3)
            listOf(
                Battery(4, (l and 0x7f).takeIf { it <= 100 && l != 255 }, l and 128 != 0 && l != 255, l != 255),
                Battery(2, (r and 0x7f).takeIf { it <= 100 && r != 255 }, r and 128 != 0 && r != 255, r != 255),
                Battery(8, (c and 0x7f).takeIf { it <= 100 && c != 255 }, c and 128 != 0 && c != 255, c != 255),
            )
        } else {
            val rawLeft = if (swapped) data.u(6) shr 4 else data.u(6) and 15
            val rawRight = if (swapped) data.u(6) and 15 else data.u(6) shr 4
            val charge = data.u(7) shr 4
            val leftMask = if (swapped) 2 else 1
            val rightMask = if (swapped) 1 else 2
            val caseRaw = data.u(7) and 15
            listOf(
                Battery(4, coarseLevel(rawLeft), charge and leftMask != 0, rawLeft != 15),
                Battery(2, coarseLevel(rawRight), charge and rightMask != 0, rawRight != 15),
                Battery(8, coarseLevel(caseRaw), charge and 4 != 0, caseRaw != 15),
            )
        }
        val sourceCount = (data.u(10) shr 2) and 0x03
        val audioState = data.u(10) and 0x03
        val lastConnectSuffix = if (decrypted != null) {
            val b0 = decrypted.u(4)
            val b1 = decrypted.u(5)
            val b2 = decrypted.u(6)
            if (b0 == 0 && b1 == 0 && b2 == 0) "" else
                StringBuilder(8).append(HEX[b0 ushr 4]).append(HEX[b0 and 15]).append(':')
                    .append(HEX[b1 ushr 4]).append(HEX[b1 and 15]).append(':')
                    .append(HEX[b2 ushr 4]).append(HEX[b2 and 15]).toString()
        } else {
            ""
        }
        return Proximity(
            modelId = (data.u(3) shl 8) or data.u(4),
            lidOpen = data.u(8) and 8 == 0,
            batteries = batteries,
            precise = decrypted != null,
            inEar = (flags and 0x0A) != 0,
            primaryInCase = (flags and 0x04) != 0,
            secondaryInCase = (flags and 0x10) != 0,
            sourceCount = sourceCount,
            audioState = audioState,
            lastConnectSuffix = lastConnectSuffix,
        )
    }

    private fun coarseLevel(n: Int): Int? = when (n) {
        in 0..9 -> n * 10
        in 10..14 -> 100
        else -> null
    }
}

/** Scan batches can contain old or out-of-order lid states. Use capture time, then settle. */
class LidSession(
    private val cooldownMs: Long = 3000,
    private val settleMs: Long = 900,
    private val maxAgeMs: Long = 15000
) {
    var open: Boolean? = null
        private set
    private var lastObserved = Long.MIN_VALUE / 2
    private var candidateSince: Long? = null
    private var notified = false
    private var lastPopup = Long.MIN_VALUE / 2
    /** Returns whether this sample is newer and fresh enough to update device state. */
    fun observe(value: Boolean, capturedAt: Long, now: Long): Boolean {
        if (capturedAt <= lastObserved || now - capturedAt !in 0..maxAgeMs) return false
        lastObserved = capturedAt
        if (open != value) {
            open = value
            notified = value && now - lastPopup < cooldownMs
            candidateSince = if (value && !notified) now else null
        }
        return true
    }
    fun confirmationDelay(now: Long): Long? = candidateSince?.let { (it + settleMs - now).coerceAtLeast(0) }
    /** Called after the entire batch has been processed, on the same serial event loop. */
    fun confirm(now: Long): Boolean {
        val since = candidateSince ?: return false
        if (open != true || notified || now - since < settleMs || now - lastObserved !in 0..maxAgeMs) return false
        candidateSince = null
        notified = true
        lastPopup = now
        return true
    }
    fun expire() { /* silence never proves the physical lid was closed */ }
    fun reset() { open = null; lastObserved = Long.MIN_VALUE / 2; candidateSince = null; notified = false }
}
