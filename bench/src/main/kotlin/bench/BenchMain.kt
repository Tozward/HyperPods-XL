/* SPDX-License-Identifier: GPL-3.0-or-later
 * Micro-benchmarks for the hot paths tracked in docs/PERFORMANCE.md.
 * Runs on the JVM (`./gradlew :bench:run`) and on an Android device through
 * `scripts/bench-device.sh`, which dexes the same jar and runs it with dalvikvm.
 */
package bench

import io.github.leset0ng.hyperpodsxl.hook.DiagnosticLogBuffer
import io.github.leset0ng.hyperpodsxl.hook.LogRedactor
import io.github.leset0ng.hyperpodsxl.protocol.Aacp
import io.github.leset0ng.hyperpodsxl.protocol.AacpFramer
import io.github.leset0ng.hyperpodsxl.protocol.AacpReports
import io.github.leset0ng.hyperpodsxl.protocol.AdaptiveHeadTracker
import io.github.leset0ng.hyperpodsxl.protocol.AppleAdvertisement
import io.github.leset0ng.hyperpodsxl.protocol.CaseStatusCodec
import io.github.leset0ng.hyperpodsxl.protocol.ConnectedPeer
import io.github.leset0ng.hyperpodsxl.protocol.Event
import io.github.leset0ng.hyperpodsxl.protocol.MotionCalibration
import io.github.leset0ng.hyperpodsxl.protocol.MotionCodec
import io.github.leset0ng.hyperpodsxl.protocol.ProximityCodec
import io.github.leset0ng.hyperpodsxl.protocol.Quaternion
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingCodec
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingPolicy
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.math.cos
import kotlin.math.sin

private class Bench(
    val name: String,
    val unit: String,
    val opsPerRound: Int,
    val body: () -> Long,
)

private data class Result(
    val name: String,
    val unit: String,
    val opsPerRound: Int,
    val nsPerOp: Double,
    val allocatedBytesPerOp: Double?,
    val checksum: Long,
)

private object Alloc {
    // Reflective so the same jar loads on Android, where com.sun.management is absent.
    private val method = runCatching {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        val sun = Class.forName("com.sun.management.ThreadMXBean")
        bean to sun.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
    }.getOrNull()

    fun supported() = method != null
    fun bytes(): Long = method?.let { (bean, getter) ->
        runCatching { getter.invoke(bean, Thread.currentThread().id) as? Long }.getOrNull()
    } ?: -1L
}

private fun motionBlob(): ByteArray = ByteArray(58).also { p ->
    p[0] = 1
    p[9] = 3
    listOf(10000, -14000, 9000).forEachIndexed { i, v ->
        p[20 + 2 * i] = v.toByte()
        p[21 + 2 * i] = (v shr 8).toByte()
    }
}

private fun motionFrame(service: Int = 16, blob: ByteArray = motionBlob()): ByteArray {
    val nested = byteArrayOf(8, service.toByte()) + byteArrayOf(0x1a, blob.size.toByte()) + blob
    val body = byteArrayOf(0x3a, nested.size.toByte()) + nested
    return Aacp.header + byteArrayOf(0x17, 0, 0, 0, 16, 0, body.size.toByte(), 0) + body
}

private val key = ByteArray(16) { (it * 7 + 3).toByte() }
private val irk = ByteArray(16) { (it * 5 + 1).toByte() }

private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun encryptedMessage(plainHex: String, with: ByteArray = key): ByteArray {
    val cipher = Cipher.getInstance("AES/ECB/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(with, "AES"))
    return byteArrayOf(7, 0x11, 6) + cipher.doFinal(hex(plainHex))
}

private fun proximityMessage(encrypted: Boolean = false): ByteArray = ByteArray(27).also {
    it[0] = 7
    it[1] = 25
    it[3] = 0x27
    it[4] = 0x20
    it[5] = 0x13
    it[6] = 0xAA.toByte()
    it[7] = 0x98.toByte()
    it[8] = 0x31
    it[10] = 0x05
    if (encrypted) {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        val plain = ByteArray(16).also { p ->
            p[2] = 81
            p[1] = 100
            p[3] = 68
            p[4] = 0x12
            p[5] = 0x34
            p[6] = 0x56
        }
        cipher.doFinal(plain).copyInto(it, 11)
    }
}

private fun rotationQuaternions(count: Int): Array<Quaternion> = Array(count) { i ->
    val t = i * 0.02
    val yaw = sin(t) * 0.4
    val pitch = sin(t * 0.7) * 0.2
    val qz = Quaternion(0.0, 0.0, sin(yaw / 2), cos(yaw / 2))
    val qx = Quaternion(-sin(pitch / 2), 0.0, 0.0, cos(pitch / 2))
    (qz * qx).normalized()
}

private val logLines = arrayOf(
    "Adaptive volume stream=3 index=5->6/15",
    "Host spatial tracker stopped: Earbuds removed",
    "Bluetooth alias write failed: SecurityException",
    "AVRCP report=71 requested=71 ageMs=812",
    "connect AA:BB:CC:DD:EE:FF failed; {\"address\":\"aa-bb-cc-dd-ee-ff\"}",
    "IRK=00112233445566778899aabbccddeeff",
)

private fun benchmarks(): List<Bench> {
    val frame = motionFrame()
    val frameStream = ByteArray(256 * frame.size).also { out ->
        for (i in 0 until 256) frame.copyInto(out, i * frame.size)
    }
    val streamChunks = (0 until frameStream.size step 512).map { off ->
        frameStream.copyOfRange(off, minOf(off + 512, frameStream.size))
    }
    val quats = rotationQuaternions(512)
    val matrix = MotionCalibration.defaultMatrix("A3065", 2)
    val encryptedProximity = proximityMessage(encrypted = true)
    val plainProximity = proximityMessage()
    val caseMessage = encryptedMessage("29200e51e4d15b0200000000b11a0000")
    val advertisement = byteArrayOf(0x12, 0x02, 0x11, 0x22) + plainProximity
    val rpaAddress = "4C:2A:9F:11:22:33"
    val rpa = ProximityCodec.matchesIdentity(rpaAddress, irk)
    val controlPacket = Aacp.control(0x0d, listOf(2))
    val batteryPacket = Aacp.header + byteArrayOf(4, 0, 3, 2, 0, 81, 2, 0, 4, 0, 0, 1, 0, 8, 0, -1, 4, 0)
    val conversationPacket = Aacp.header + byteArrayOf(0x4b, 0, 2, 0, 1, 2)
    val selfMac = "AA:BB:CC:DD:EE:FF"
    val peerMac = "11:22:33:44:55:66"
    val policy = SmartRoutingPolicy()
    policy.onConnectedDevices(selfMac, Event.ConnectedDevices(listOf(ConnectedPeer(peerMac, 0, 0))))
    val longText = "日志🙂done " + "x".repeat(200)

    return listOf(
        Bench("framer/motion-stream", "frame", 256) {
            val framer = AacpFramer()
            var hash = 0L
            for (chunk in streamChunks) hash += framer.feed(chunk).size
            hash
        },
        Bench("reports/motion-stream", "frame", 256) {
            val reports = AacpReports()
            var hash = 0L
            for (chunk in streamChunks) hash += reports.feed(chunk).size
            hash + reports.snapshot().size
        },
        Bench("aacp/decode-control", "call", 500) {
            var hash = 0L
            repeat(500) {
                val event = Aacp.decode(controlPacket) as Event.Control
                hash += event.id + event.value[0]
            }
            hash
        },
        Bench("aacp/decode-battery", "call", 500) {
            var hash = 0L
            repeat(500) {
                val event = Aacp.decode(batteryPacket) as Event.Batteries
                hash += event.values.size
            }
            hash
        },
        Bench("aacp/decode-conversation", "call", 500) {
            var hash = 0L
            repeat(500) {
                val event = Aacp.decode(conversationPacket) as Event.Conversation
                hash += event.subtype + event.status
            }
            hash
        },
        Bench("motion/services", "frame", 200) {
            var hash = 0L
            repeat(200) { hash += MotionCodec.services(frame).size }
            hash
        },
        Bench("motion/decode", "frame", 200) {
            var hash = 0L
            repeat(200) {
                val motion = MotionCodec.decode(frame, 16)
                hash += (motion?.orientation?.x?.let { (it * 1e9).toLong() } ?: 0L)
            }
            hash
        },
        Bench("motion/services+decode", "frame", 200) {
            var hash = 0L
            val descriptors = ArrayList<MotionCodec.SensorService>(2)
            repeat(200) {
                descriptors.clear()
                val motion = MotionCodec.inspect(frame, 16, descriptors)
                hash += descriptors.size + (motion?.orientation?.x?.let { (it * 1e9).toLong() } ?: 0L)
            }
            hash
        },
        Bench("motion/headtracker-update", "frame", quats.size) {
            val tracker = AdaptiveHeadTracker()
            tracker.reset(quats[0])
            val matrixArr = matrix.toDoubleArray()
            val out = DoubleArray(3)
            var hash = 0L
            var t = 1000L
            for (q in quats) {
                t += 20L
                tracker.update(q, matrixArr, t, out)
                hash += (out[2] * 1e9).toLong()
            }
            hash
        },
        Bench("proximity/matches-identity", "call", 500) {
            var hash = 0L
            repeat(500) { hash += if (ProximityCodec.matchesIdentity(rpaAddress, irk)) 1 else 0 }
            hash + if (rpa) 0 else 1
        },
        Bench("proximity/decode-encrypted", "call", 500) {
            var hash = 0L
            repeat(500) {
                val status = ProximityCodec.decode(encryptedProximity, key)
                hash += (status?.batteries?.sumOf { it.level ?: 0 } ?: 0).toLong()
            }
            hash
        },
        Bench("proximity/decode-plain", "call", 500) {
            var hash = 0L
            repeat(500) {
                val status = ProximityCodec.decode(plainProximity, null)
                hash += (status?.batteries?.sumOf { it.level ?: 0 } ?: 0).toLong()
            }
            hash
        },
        Bench("case/decode", "call", 500) {
            var hash = 0L
            repeat(500) {
                val values = CaseStatusCodec.decode(caseMessage, key)
                hash += (values?.sumOf { it.level ?: 0 } ?: 0).toLong()
            }
            hash
        },
        Bench("adv/proximity-messages", "call", 500) {
            var hash = 0L
            repeat(500) {
                val messages = AppleAdvertisement.proximityMessages(advertisement)
                hash += messages.size
                for (message in messages) hash += ProximityCodec.decode(message, key)?.modelId ?: 0
            }
            hash
        },
        Bench("diag/redact", "record", 500) {
            var hash = 0L
            repeat(500) { i -> hash += LogRedactor.redact(logLines[i % logLines.size]).length }
            hash
        },
        Bench("diag/limit-utf8", "record", 500) {
            var hash = 0L
            repeat(500) { hash += LogRedactor.limitUtf8(longText, 7500).length }
            hash
        },
        Bench("diag/buffer-add", "record", 500) {
            val buffer = DiagnosticLogBuffer(64 * 1024, 1000)
            var hash = 0L
            repeat(500) { i -> hash += buffer.add(logLines[i % logLines.size]).length }
            hash
        },
        Bench("diag/write", "record", 500) {
            val buffer = DiagnosticLogBuffer(64 * 1024, 1000)
            var hash = 0L
            repeat(500) { i ->
                val line = logLines[i % logLines.size]
                val clean = LogRedactor.limitUtf8(LogRedactor.redact(line), 7500)
                hash += buffer.add("2026-01-01T00:00:00Z 4 [1234:5678] HyperPods-XL: $clean", true).length
            }
            hash
        },
        Bench("smartrouting/is-valid-mac", "call", 500) {
            var hash = 0L
            repeat(500) { hash += if (SmartRoutingCodec.isValidMac(selfMac)) 1 else 0 }
            hash
        },
        Bench("smartrouting/snapshot", "call", 500) {
            var hash = 0L
            repeat(500) {
                val snap = policy.snapshot(selfMac)
                hash += snap.remotePeerCount + (snap.ownsConnection?.let { if (it) 1 else 2 } ?: 0)
            }
            hash
        },
    )
}

private fun runOnce(bench: Bench, opsPerRound: Int): Pair<Double, Double?> {
    val startAlloc = Alloc.bytes()
    val start = System.nanoTime()
    val checksum = bench.body()
    val elapsed = System.nanoTime() - start
    val endAlloc = Alloc.bytes()
    if (checksum == Long.MIN_VALUE) println("unreachable $checksum")
    val nsPerOp = elapsed.toDouble() / opsPerRound
    val allocPerOp = if (startAlloc >= 0 && endAlloc >= startAlloc) (endAlloc - startAlloc).toDouble() / opsPerRound else null
    return nsPerOp to allocPerOp
}

private fun measure(bench: Bench): Result {
    var checksum = 0L
    // Warm up the JIT/ART tiers before measuring; a single benchmark per process keeps
    // one benchmark's compiled code and heap state from skewing the next one.
    repeat(8) {
        checksum = bench.body()
    }
    val samples = ArrayList<Double>(9)
    val allocs = ArrayList<Double>(9)
    repeat(9) {
        val (ns, alloc) = runOnce(bench, bench.opsPerRound)
        samples.add(ns)
        if (alloc != null) allocs.add(alloc)
    }
    samples.sort()
    val median = samples[samples.size / 2]
    val medianAlloc = if (allocs.isEmpty()) null else {
        allocs.sort()
        allocs[allocs.size / 2]
    }
    return Result(bench.name, bench.unit, bench.opsPerRound, median, medianAlloc, checksum)
}

private fun format(value: Double, decimals: Int): String = String.format(Locale.ROOT, "%.${decimals}f", value)

fun main(args: Array<String>) {
    val json = args.contains("--json")
    val filter = args.firstOrNull { !it.startsWith("--") }
    if (args.contains("--list")) {
        for (bench in benchmarks()) println(bench.name)
        return
    }
    val results = benchmarks().filter { filter == null || it.name.contains(filter) }.map(::measure)
    if (json) {
        println("[")
        results.forEachIndexed { index, r ->
            val alloc = r.allocatedBytesPerOp?.let { format(it, 1) } ?: "null"
            println("  {\"name\":\"${r.name}\",\"unit\":\"${r.unit}\",\"ops\":${r.opsPerRound}," +
                "\"nsPerOp\":${format(r.nsPerOp, 1)},\"allocatedBytesPerOp\":$alloc,\"checksum\":${r.checksum}}" +
                if (index == results.lastIndex) "" else ",")
        }
        println("]")
        return
    }
    println(String.format(Locale.ROOT, "%-30s %10s %14s %16s", "benchmark", "unit", "ns/op", "alloc B/op"))
    for (r in results) {
        val alloc = r.allocatedBytesPerOp?.let { format(it, 1) } ?: "n/a"
        println(String.format(Locale.ROOT, "%-30s %10s %14s %16s", r.name, r.unit, format(r.nsPerOp, 1), alloc))
    }
}
