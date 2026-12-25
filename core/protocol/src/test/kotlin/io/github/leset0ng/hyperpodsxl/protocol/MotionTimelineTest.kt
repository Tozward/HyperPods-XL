/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.leset0ng.hyperpodsxl.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.*
import kotlin.math.abs

class MotionTimelineTest {
    private fun frame(stamp: Long, seq: Int, x: Int = 16000, flags: Int = 0x4000,
                      size: Int = 58, serviceLast: Boolean = false): ByteArray {
        val blob = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            .put(0, 1).put(9, 3).putShort(10, flags.toShort()).putLong(12, stamp)
            .putShort(20, x.toShort()).putShort(54, seq.toShort()).array()
        val data = byteArrayOf(0x1a, size.toByte()) + blob
        val id = byteArrayOf(8, 6)
        val nested = if (serviceLast) data + id else id + data
        val body = byteArrayOf(0x3a, nested.size.toByte()) + nested
        return Aacp.header + byteArrayOf(0x17, 0, 0, 0, 16, 0, body.size.toByte(), 0) + body
    }

    @Test fun v3FlagsAndScaleAgreeAcrossBothReaders() {
        for (x in listOf(0, 1, -32767, 32767)) {
            val p = frame(1, 0, x, serviceLast = true)
            val event = assertNotNull(MotionCodec.decode(p))
            assertEquals(event, Aacp.decode(p))
            assertEquals(6, event.service)
            assertEquals(1, event.side)
            assertEquals(x / 32767.0, event.orientation.x, 1e-12)
        }
        val bad = frame(50000, 42, flags = 0x8080)
        assertNull(MotionCodec.decode(bad))
        assertFalse(Aacp.decode(bad) is Event.Motion)
        assertNull(MotionCodec.decode(frame(0, 0, 0)))
    }

    @Test fun extendedLayoutKeepsLegacyScaleAndReceiveTime() {
        val t = MotionTimeline()
        repeat(32) { i ->
            val p = frame(20000L * (i+1), i, 16384, 0x8080, 60)
            val m = assertNotNull(MotionCodec.inspect(p, 6, null, t, 20L*i))
            assertEquals(0.5, m.orientation.x, 1e-12)
            assertEquals(2, m.side)
            assertEquals(20L*i, t.sampleMs)
            assertFalse(t.synchronizedClock)
        }
    }

    @Test fun duplicatesDuringClockAcquisitionDoNotDelayLockOrHideMovement() {
        val t = MotionTimeline()
        fun push(at:Long, i:Int, x:Int = 16000) =
            MotionCodec.inspect(frame((1L+i)*20000, i, x), 6, null, t, at)
        assertNotNull(push(0, 0))
        assertNull(push(1, 0))
        assertNotNull(push(2, 0, 16001))
        t.reset()
        repeat(17) { i ->
            assertNotNull(push(20L*i, i))
            assertNull(push(20L*i+1, i))
        }
        assertTrue(t.synchronizedClock)
        assertNotNull(push(600, 16))
        assertFalse(t.synchronizedClock)
        t.reset()
        assertNotNull(push(601, 16))
    }

    @Test fun periodicBatchingDoesNotAccumulateFalseLag() {
        val t = MotionTimeline()
        repeat(50000) { i ->
            val at = 1000L + 20L*i
            val delay = if (i > 0 && i%107 == 0) 20L else 0L
            assertTrue(t.accept(at + delay, 1000000L + 20000L*i, (i+65510) and 0xffff, 1))
            if (i >= 16) {
                assertTrue(t.synchronizedClock)
                assertTrue(abs(at - t.sampleMs) <= 5L)
            }
        }
    }

    @Test fun boundedRandomJitterDoesNotBiasTheClockOverTime() {
        val t = MotionTimeline()
        val rng = kotlin.random.Random(32)
        var withinFive = 0
        repeat(60_000) { i ->
            val ideal = 1000L + i*20L
            val received = ideal + rng.nextInt(21)
            assertTrue(t.accept(received, 1_000_000L + 20000L*i, i and 0xffff, 1))
            assertTrue(t.sampleMs <= received)
            if (t.synchronizedClock && abs(t.sampleMs - ideal) <= 5) withinFive++
        }
        assertTrue(withinFive >= 57_000)
    }

    @Test fun arbitraryClockUnitsWrapAndBatchedArrival() {
        for (rate in listOf(1L, 1000L, 24000L, 1000000L)) {
            val t = MotionTimeline()
            fun push(i:Int, arrival:Long) = MotionCodec.inspect(
                frame((1000000L + 20L*i)*rate, i+65525), 6, null, t, arrival)
            repeat(17) { assertNotNull(push(it, 20L*it)) }
            assertTrue(t.synchronizedClock)
            assertFalse(t.discontinuity)
            assertNotNull(push(17, 360))
            assertEquals(340L, t.sampleMs)
            assertNotNull(push(18, 360))
            assertEquals(360L, t.sampleMs)
            assertNull(push(18, 362))
            assertNull(push(18, 364))
            assertNotNull(push(19, 380))
            assertNull(push(17, 385))
            assertNotNull(push(20, 400))
            assertTrue(t.synchronizedClock)
            assertEquals(400L, t.sampleMs)
        }
    }

    @Test fun staleServiceInvalidImuAndRestartsCannotPoisonClock() {
        val t = MotionTimeline()
        repeat(17) { i ->
            assertNotNull(MotionCodec.inspect(frame(1000L+i*20, i), 6, null, t, 20L*i))
        }
        assertNull(MotionCodec.inspect(frame(1, 0), 16, null, t, 331))
        assertNull(MotionCodec.inspect(frame(1, 0, flags = 0x80), 6, null, t, 332))
        assertTrue(t.synchronizedClock)
        assertTrue(t.accept(340, 100, 0, 2))
        assertFalse(t.synchronizedClock)
        assertTrue(t.discontinuity)
        repeat(16) { i -> assertTrue(t.accept(360L+20*i, 120L+20*i, i+1, 2)) }
        assertTrue(t.synchronizedClock)
        assertFalse(t.accept(685, 1, 0, 2))
        assertTrue(t.accept(705, 21, 1, 2))
        assertTrue(t.discontinuity)
        assertEquals(705L, t.sampleMs)
        t.reset()
        assertFalse(t.synchronizedClock)
        assertTrue(t.accept(1000, 0, 0, 2))
        assertEquals(1000L, t.sampleMs)
    }

    @Test fun boundedDeliveryBurstDoesNotBreakAnEstablishedSensorClock() {
        val t = MotionTimeline()
        repeat(60) { i ->
            val arrival = if (i == 24 || i == 25) 505L else 20L * i
            assertTrue(t.accept(arrival, 1000000L + 20000L*i, i, 1))
            assertTrue(t.sampleMs <= arrival)
            if (i>=16) assertTrue(t.synchronizedClock, "lost clock at $i")
        }
        assertTrue(t.summary().contains("paired=1"))
        t.reset()
        assertTrue(t.summary().contains("paired=0"))
    }

    @Test fun trueRateChangeAndPauseStillBreakLock() {
        for (gap in listOf(true,false)) {
            val t = MotionTimeline()
            repeat(41) { i ->
                assertTrue(t.accept(20L*i, 1000000L+20000L*i, i, 1))
            }
            assertTrue(t.synchronizedClock)
            for (i in 41..48) {
                val now = 20L*i + if (gap) 200 else 0
                val ticks = 1000000L+20000L*i + if (gap) 0 else (i-40)*10000
                assertTrue(t.accept(now,ticks,i,1))
            }
            assertFalse(t.synchronizedClock)
        }
    }
}
