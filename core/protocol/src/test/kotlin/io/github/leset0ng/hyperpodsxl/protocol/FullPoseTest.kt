package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.math.*
import kotlin.test.*

class FullPoseTest {
    private val m = doubleArrayOf(-1.0,0.0,0.0,0.0,-1.0,0.0,0.0,0.0,-1.0)
    private val zero = Quaternion(0.0,0.0,0.0,1.0)
    private fun pose(yaw:Double,pitch:Double,roll:Double):Quaternion {
        val a=Math.toRadians(-yaw)*.5
        val b=Math.toRadians(pitch)*.5
        val c=Math.toRadians(roll)*.5
        return Quaternion(0.0,0.0,sin(a),cos(a))*Quaternion(sin(b),0.0,0.0,cos(b))*
            Quaternion(0.0,sin(c),0.0,cos(c))
    }
    private fun delivered(t:AdaptiveHeadTracker,q:Quaternion,time:Long):Quaternion {
        val v=DoubleArray(3)
        t.update(q,m,time,v)
        val angle=sqrt(v.sumOf{it*it})
        assertTrue(angle.isFinite() && angle<=PI+1e-10)
        val k=if(angle<1e-9)0.5 else sin(angle*.5)/angle
        return Quaternion(k*v[0],-k*v[1],-k*v[2],cos(angle*.5))
    }
    private fun same(a:Quaternion,b:Quaternion) {
        assertTrue(abs(a.x*b.x+a.y*b.y+a.z*b.z+a.w*b.w)>1-1e-11,"expected $a got $b")
    }
    @Test fun fullSphereWithAlternatingSignsAndNonzeroManualReference() {
        val t=AdaptiveHeadTracker()
        val ref=pose(81.0,67.0,-23.0)
        for(i in -720..720) {
            val rel=pose(i*.5,i.toDouble(),-i*.25)
            val q=ref*rel
            t.recenter(ref)
            same(rel,delivered(t,if(i%2==0)q else Quaternion(-q.x,-q.y,-q.z,-q.w),100L))
        }
    }
    @Test fun reversedGravityAndVerticalHoldsCannotRedefineFront() {
        for(angle in listOf(-180.0,-95.0,-90.0,-72.0,60.0,89.999,90.0,91.0,180.0)) {
            val t=AdaptiveHeadTracker()
            t.reset(zero)
            val q=pose(79.0,angle,21.0)
            repeat(1600) { same(q,delivered(t,q,it*20L)) }
            assertFalse(t.isInBleedToZero)
            same(zero,delivered(t,zero,32000L))
            assertEquals(0.0,t.yawBiasRad)
        }
    }
    @Test fun correctionIsAboutStageUpAndSurvivesInversionAndReturn() {
        val t=AdaptiveHeadTracker()
        t.reset(zero)
        repeat(800) { delivered(t,pose(40.0,0.0,0.0),it*20L) }
        assertEquals(40.0,Math.toDegrees(t.yawBiasRad),.01)
        val bias=Math.toDegrees(t.yawBiasRad)
        repeat(1801) { i ->
            val elevation=90.0+50*sin(i*.02)
            val q=pose(76.0,elevation,31.0)
            same(pose(76.0-bias,elevation,31.0),delivered(t,q,16000L+20L*i))
        }
        same(zero,delivered(t,pose(bias,0.0,0.0),53000L))
        t.recenter(pose(82.0,90.0,13.0))
        same(zero,delivered(t,pose(82.0,90.0,13.0),53020L))
    }
    @Test fun quietLearningResumesOnlyAfterLeavingTiltBand() {
        val t=AdaptiveHeadTracker()
        t.reset(zero)
        delivered(t,pose(50.0,0.0,80.0),0L)
        repeat(400){delivered(t,pose(50.0,0.0,40.0),20L+20L*it)}
        assertEquals(0.0,t.yawBiasRad)
        repeat(800){delivered(t,pose(50.0,0.0,10.0),8020L+20L*it)}
        assertEquals(50.0,Math.toDegrees(t.yawBiasRad),.01)
    }
    @Test fun disconnectedTimeIsNotQuiescence() {
        val t=AdaptiveHeadTracker()
        t.reset(zero)
        repeat(250){ delivered(t,pose(60.0,0.0,0.0),20L*it) }
        delivered(t,pose(60.0,0.0,0.0),9000L)
        assertEquals(0.0,t.yawBiasRad)
        assertFalse(t.isInBleedToZero)
    }
}
