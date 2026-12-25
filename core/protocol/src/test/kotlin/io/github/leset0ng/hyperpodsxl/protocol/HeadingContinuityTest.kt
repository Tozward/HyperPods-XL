package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.math.*
import kotlin.test.Test
import kotlin.test.assertTrue

class HeadingContinuityTest {
    private val neutral = Quaternion(0.0,0.0,0.0,1.0)
    private fun matrix(h: Double) = listOf(h,0.0,0.0, 0.0,h,0.0, 0.0,0.0,h)
    private fun rotation(yaw: Double, pitch: Double, roll: Double): Quaternion {
        val z = Math.toRadians(yaw)/2
        val x = Math.toRadians(pitch)/2
        val y = Math.toRadians(roll)/2
        return Quaternion(0.0,0.0,sin(z),cos(z)) * Quaternion(sin(x),0.0,0.0,cos(x)) *
            Quaternion(0.0,sin(y),0.0,cos(y))
    }
    // Compare orientations, not components separated by a 2π branch cut.
    private fun checkPose(v: List<Double>, yaw: Double, pitch: Double, roll: Double = 0.0) {
        val a = sqrt(v.sumOf { it*it })
        val s = if (a == 0.0) 0.0 else sin(a/2)/a
        val q = rotation(yaw,pitch,roll)
        val dot = cos(a/2)*q.w + s*(v[0]*q.x + v[1]*q.y + v[2]*q.z)
        assertTrue(abs(dot) > 1.0-1e-9 && a*a <= 10.0, "yaw=$yaw pitch=$pitch v=$v")
    }
    @Test fun rearCrossingsBothWaysIncludeTiltSignFlipsAndNonzeroNeutral() {
        for (h in listOf(-1.0,1.0)) for (d in listOf(-1,1)) {
            val t = AdaptiveHeadTracker()
            val origin = rotation(58.0,10.0,-8.0)
            t.reset(origin)
            repeat(1441) { i ->
                val yaw = i*d*0.5
                val q = origin * rotation(h*yaw,-h*15.0,-h*10.0)
                val sample = if (i%2==0) q else Quaternion(-q.x,-q.y,-q.z,-q.w)
                checkPose(t.update(sample, matrix(h),10L*i),yaw,15.0,h*10.0)
            }
        }
    }
    @Test fun restDoesNotSwallowFirstTurnOrFinishOldSweepWhileMoving() {
        for (offset in listOf(0.0,90.0)) {
            val t = AdaptiveHeadTracker()
            t.reset(neutral)
            repeat(510) { t.update(rotation(offset,0.0,0.0),matrix(1.0),10L*it) }
            val bias = Math.toDegrees(t.yawBiasRad)
            repeat(30) { i ->
                val yaw = offset + (i+1)*2.0
                checkPose(t.update(rotation(yaw,0.0,0.0),matrix(1.0),5100L+10L*i),yaw-bias,0.0)
            }
        }
    }
    @Test fun continuousSlowTurnDoesNotCountAsRest() {
        val t = AdaptiveHeadTracker()
        t.reset(neutral)
        repeat(1200) { i ->
            val yaw = i*0.08
            checkPose(t.update(rotation(yaw,0.0,0.0),matrix(1.0),10L*i),yaw,0.0)
        }
    }
    @Test fun verticalOrientationIsIndependentOfApproachAndPreservesRoll() {
        val t = AdaptiveHeadTracker()
        t.reset(neutral)
        t.update(rotation(40.0,0.0,0.0),matrix(1.0),0L)
        checkPose(t.update(rotation(70.0,-90.0,5.0),matrix(1.0),10L),70.0,90.0,-5.0)
        t.reset(neutral)
        checkPose(t.update(rotation(70.0,-90.0,5.0),matrix(1.0),20L),70.0,90.0,-5.0)
    }
}
