package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdaptiveHeadTrackerTest {
    private val identityMatrix = listOf(
        1.0, 0.0, 0.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0,
    )

    private fun quatFromYawPitch(yawRad: Double, pitchRad: Double = 0.0): Quaternion {
        // HID: pitch-up = -X, yaw-right = +Z
        val qz = Quaternion(0.0, 0.0, sin(yawRad / 2.0), cos(yawRad / 2.0))
        val qx = Quaternion(-sin(pitchRad / 2.0), 0.0, 0.0, cos(pitchRad / 2.0))
        return (qz * qx).normalized()
    }

    @Test
    fun sweepDurationLutMatchesCoreMotionCurve() {
        assertEquals(10.0, AdaptiveHeadTracker.sweepDurationSeconds(0.0), 1e-6)
        assertEquals(10.0, AdaptiveHeadTracker.sweepDurationSeconds(0.08726646), 1e-6)
        // Midpoint between 5 deg (0.08726646, 10.0s) and 35 deg (0.61086524, 0.5s) -> 5.25s
        val midTheta = (0.08726646 + 0.61086524) / 2.0
        assertEquals(5.25, AdaptiveHeadTracker.sweepDurationSeconds(midTheta), 1e-4)
        assertEquals(0.5, AdaptiveHeadTracker.sweepDurationSeconds(0.61086524), 1e-6)
        assertEquals(0.5, AdaptiveHeadTracker.sweepDurationSeconds(2.0), 1e-6)
    }

    @Test
    fun headTurnPassesThroughWithoutLagThenBleedsYawOnlyWhilePreservingPitch() {
        val tracker = AdaptiveHeadTracker()
        val neutral = quatFromYawPitch(0.0, 0.0)
        tracker.reset(neutral)

        var t = 1000L
        // Quick turn to yaw = 30 deg, pitch = 15 deg
        val turned = quatFromYawPitch(Math.toRadians(30.0), Math.toRadians(15.0))
        t += 200L
        val immediate = tracker.update(turned, identityMatrix, t)
        // Immediate response: yaw ~ 0.5236 rad, pitch ~ 0.2618 rad
        assertTrue(abs(immediate[2]) > 0.45, "Expected immediate yaw pass-through, got ${immediate[2]}")
        assertFalse(tracker.isInBleedToZero)

        // Hold still for 4.8s (< 5.0s base horizon): BTZ should not have triggered yet
        repeat(240) {
            t += 20L
            tracker.update(turned, identityMatrix, t)
        }
        assertFalse(tracker.isInBleedToZero)

        // Hold still past 5.0s total -> enters BTZ and smoothly converges yaw toward 0
        repeat(600) {
            t += 20L
            tracker.update(turned, identityMatrix, t)
        }
        assertTrue(tracker.isInBleedToZero)
        assertEquals(Math.toRadians(30.0), tracker.yawBiasRad, 0.02)

        // Output vector should now have yaw ~ 0 while preserving pitch ~ 0.2618 rad
        val settled = tracker.update(turned, identityMatrix, t + 20L)
        assertTrue(abs(settled[2]) < 0.02, "Expected yaw bled to ~0, got ${settled[2]}")
        assertEquals(Math.toRadians(15.0), settled[0], 0.02)
    }

    @Test
    fun briefJitterUnder200msDoesNotResetQuiescenceTimer() {
        val tracker = AdaptiveHeadTracker()
        tracker.reset(quatFromYawPitch(0.0))
        val target = quatFromYawPitch(Math.toRadians(25.0))
        var t = 0L
        tracker.update(target, identityMatrix, t)

        // 3.0s quiescent
        repeat(150) {
            t += 20L
            tracker.update(target, identityMatrix, t)
        }
        // Single 20ms micro-jitter > 10 deg/s (< 200ms grace)
        t += 20L
        tracker.update(quatFromYawPitch(Math.toRadians(25.5)), identityMatrix, t)
        t += 20L
        tracker.update(target, identityMatrix, t)

        // Another 2.2s quiescent -> total > 5.0s -> should trigger BTZ
        repeat(110) {
            t += 20L
            tracker.update(target, identityMatrix, t)
        }
        assertTrue(tracker.isInBleedToZero)
    }

    @Test
    fun slowBodyTurnShortensHorizonToOneSecond() {
        val tracker = AdaptiveHeadTracker()
        tracker.reset(quatFromYawPitch(0.0))
        var t = 0L
        var yawDeg = 0.0

        // Slow body turn: 20 deg/s (~0.35 rad/s) for 1.5s -> 30 deg total
        repeat(75) {
            t += 20L
            yawDeg += 0.4
            tracker.update(quatFromYawPitch(Math.toRadians(yawDeg)), identityMatrix, t)
        }
        val finalPose = quatFromYawPitch(Math.toRadians(yawDeg))
        // Hold still for 1.1s (should enter BTZ via 1.0s shortened horizon, without waiting 5s)
        repeat(55) {
            t += 20L
            tracker.update(finalPose, identityMatrix, t)
        }
        assertTrue(tracker.isInBleedToZero)
    }

    @Test
    fun manualRecenterImmediatelyClearsYawBias() {
        val tracker = AdaptiveHeadTracker()
        val pose = quatFromYawPitch(Math.toRadians(40.0))
        tracker.reset(quatFromYawPitch(0.0))
        var t = 0L
        repeat(600) {
            t += 20L
            tracker.update(pose, identityMatrix, t)
        }
        assertTrue(tracker.yawBiasRad > 0.5)

        tracker.recenter(pose)
        assertEquals(0.0, tracker.yawBiasRad, 1e-9)
        assertFalse(tracker.isInBleedToZero)
        val out = tracker.update(pose, identityMatrix, t + 20L)
        assertEquals(0.0, out[0], 1e-6)
        assertEquals(0.0, out[1], 1e-6)
        assertEquals(0.0, out[2], 1e-6)
    }
}
