package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.math.*
import kotlin.test.*

class PosePredictorTest {
    private val axes = doubleArrayOf(-1.0,0.0,0.0, 0.0,-1.0,0.0, 0.0,0.0,-1.0)
    private val out = DoubleArray(3)
    private val tracker = AdaptiveHeadTracker()
    private fun yaw(deg: Double): Quaternion {
        val a = deg * PI / 360
        return Quaternion(0.0, 0.0, sin(a), cos(a))
    }

    private fun step(i: Int, q: Quaternion, budget: Double = 40.0): Quaternion {
        tracker.update(q, axes, 20L * i, out, budget)
        val angle = sqrt(out.sumOf { it * it })
        assertTrue(angle.isFinite() && angle <= PI + 1e-10)
        val k = if (angle < 1e-9) 0.5 else sin(angle / 2) / angle
        return Quaternion(out[0] * k, -out[1] * k, -out[2] * k, cos(angle / 2))
    }

    private fun same(a: Quaternion, b: Quaternion) {
        assertTrue(abs(a.x*b.x + a.y*b.y + a.z*b.z + a.w*b.w) > 1 - 1e-10, "$a vs $b")
    }

    @Test fun steadyRotationUsesMeasuredTimeAcrossBothRearCrossings() {
        val ref = yaw(72.0)
        val tilt = Quaternion(sin(.2), 0.0, 0.0, cos(.2))
        for (sign in listOf(-1, 1)) {
            tracker.reset(ref)
            for (i in 0..400) {
                val sample = ref * tilt * yaw(sign * i * .6)
                val q = if (i % 2 == 0) sample else Quaternion(-sample.x,-sample.y,-sample.z,-sample.w)
                val rendered = step(i, q)
                if (i >= 4) {
                    same(tilt * yaw(sign * (i + 2) * .6), rendered)
                    assertEquals(40.0, tracker.predictionMs, 1e-8)
                }
            }
        }
    }

    @Test fun abruptStopReversalAndRecenterCannotFeedBackPredictedPose() {
        tracker.reset(yaw(0.0))
        for (i in 0..15) {
            val q = step(i, yaw(i * 8.0), 120.0)
            if (i >= 3) same(yaw(i * 8.0 + 3.0), q)
        }
        same(yaw(120.0), step(16, yaw(120.0)))
        assertEquals(0.0, tracker.predictionMs)
        repeat(20) {
            val q = yaw(119.0 - it)
            same(q, step(17 + it, q))
        }
        for (i in 37..70) step(i, yaw(136.0 - i))
        assertTrue(tracker.predictionMs > 0)
        same(yaw(67.0), step(71, yaw(67.0)))
        tracker.recenter(yaw(67.0))
        assertEquals(0.0, tracker.predictionMs)
        same(yaw(0.0), step(72, yaw(67.0)))
    }

    @Test fun untrustedClocksAndMissingSamplesDoNotReuseVelocity() {
        tracker.reset(yaw(0.0))
        for (i in 0..15) step(i, yaw(i * 0.4))
        assertTrue(tracker.predictionMs > 0.0)
        for (h in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            same(yaw(7.0), step(16, yaw(7.0), h))
            assertEquals(0.0, tracker.predictionMs)
        }
        same(yaw(10.0), step(17, yaw(10.0)))
        for (i in 18..30) step(i, yaw(10.0 + (i - 17) * .4))
        assertTrue(tracker.predictionMs > 0.0)
        same(yaw(19.0), step(34, yaw(19.0)))
        same(yaw(20.0), step(33, yaw(20.0)))
    }

    @Test fun slowTurnFollowedByQuickReverseCannotLeaveShortRecenterArmed() {
        tracker.reset(yaw(0.0))
        for (i in 0..75) step(i, yaw(i * .4))
        assertTrue(tracker.predictionMs > 0.0)
        for (i in 76..150) step(i, yaw(-20.0))
        assertFalse(tracker.isInBleedToZero)
        assertEquals(0.0, tracker.yawBiasRad)
        for (i in 151..350) step(i, yaw(-20.0))
        assertTrue(tracker.isInBleedToZero)
    }

    @Test fun accelerationAndRenderBudgetsAreBounded() {
        val p = PosePredictor()
        assertFalse(p.advance(0.0, 0.0, 0.0, 0.0, -20L, 500.0))
        repeat(6) { p.advance(.004, 0.0, 0.0, .02, 20L * it, 500.0) }
        assertEquals(100.0, p.predictionMs, 1e-8)
        assertTrue(p.advance(.008, 0.0, 0.0, .02, 120L, 20.0))
        // v=0.4 rad/s, a=10 rad/s², h=0.02s
        assertEquals(sin(.005), p.delta[0], 1e-9)
        assertFalse(p.advance(-.008, 0.0, 0.0, .02, 140L, 20.0))
        assertFalse(p.advance(-.008, 0.0, 0.0, .003, 143L, 20.0))
    }

    @Test fun slowObliqueRotationUsesHeadAxesAtIrregularIntervals() {
        val mount = yaw(90.0)
        val basis = doubleArrayOf(0.0,-1.0,0.0, 1.0,0.0,0.0, 0.0,0.0,-1.0)
        val ref = yaw(-40.0)
        tracker.reset(ref)
        val speed = PI / 60 // 3 deg/s
        fun orientation(ms: Double): Quaternion {
            val a = ms * speed / 2000
            return Quaternion(.6*sin(a), .8*sin(a), 0.0, cos(a))
        }
        repeat(100) { i ->
            val ms = 20L * i + 2L * (i % 2)
            val sample = ref * mount * orientation(ms.toDouble()) * mount.inverse()
            tracker.update(sample, basis, ms, out, 40.0)
            if (i > 4) {
                val h = 40.0 * speed / .08
                assertEquals(h, tracker.predictionMs, 1e-6)
                val expected = orientation(ms + h).rotationVector()
                assertEquals(expected[0], out[0], 1e-8)
                assertEquals(-expected[1], out[1], 1e-8)
                assertEquals(0.0, out[2], 1e-8)
            }
        }
    }
}
