package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.math.*
import kotlin.test.*

class BalancedCalibrationTest {
    private val center = Quaternion(0.0, 0.0, 0.0, 1.0)

    private fun capture(c: MotionCalibration, x: Double, y: Double, z: Double, skewSpike: Boolean = false): Boolean {
        c.begin(center)
        for (i in 0..60) {
            val s = sin(.28) / sqrt(x*x+y*y+z*z)
            c.sample(if (skewSpike && i == 30) Quaternion(.65,.24,0.0,.72).normalized()
                else Quaternion(x*s,y*s,z*s,cos(.28)))
        }
        return c.finish()
    }

    @Test fun skewRejectsOnlyCurrentStepAndSingleOvershootCannotSetPitch() {
        val c=MotionCalibration()
        assertTrue(capture(c,0.0,0.0,-1.0))
        assertFalse(capture(c,1.0,0.0,.30))
        assertEquals(1,c.progress)
        assertNull(c.matrix())
        assertTrue(capture(c,1.0,0.0,0.0,true))
        assertTrue(capture(c,0.0,1.0,0.0))
        val m=assertNotNull(c.matrix())
        assertTrue(abs(m[1])<.002)
    }

    @Test fun measuredYawAndPitchShareCorrectionEqually() {
        val c=MotionCalibration()
        val a=PI/30
        assertTrue(capture(c,sin(a),0.0,-cos(a)))
        assertTrue(capture(c,1.0,0.0,0.0))
        assertTrue(capture(c,0.0,1.0,0.0))
        val m=assertNotNull(c.matrix())
        assertEquals(-cos(a/2),m[0],1e-10)
        assertEquals(sin(a/2),m[6],1e-10)
        assertEquals(-cos(a/2),m[8],1e-10)
    }

    @Test fun neutralAndOneSpikeDoNotAdvance() {
        val c=MotionCalibration()
        c.begin(center)
        repeat(25) { c.sample(center) }
        c.sample(Quaternion(0.0,0.0,-.3,.95))
        assertFalse(c.finish())
        assertEquals(0,c.progress)
        assertFalse(c.finish())
    }

    @Test fun sideTiltCanContainNoddingButMustDominateWithOneSign() {
        for (sign in listOf(-1.0,1.0)) {
            val c=MotionCalibration()
            assertTrue(capture(c,0.0,0.0,-1.0))
            assertTrue(capture(c,1.0,0.0,0.0))
            assertFalse(capture(c,1.0,0.1,0.0))
            assertFalse(capture(c,0.0,0.1,1.0))
            c.begin(center)
            repeat(50) { c.sample(Quaternion(0.0,if(it < 25) .25 else -.25,0.0,.968)) }
            assertFalse(c.finish())
            assertEquals(2,c.progress)
            assertNull(c.matrix())
            c.begin(center)
            repeat(50) { i ->
                val nod = if (i%2 == 0) 0.14 else -0.14
                c.sample(Quaternion(nod,.2*sign,0.04,.96))
            }
            assertTrue(c.finish())
            val m=assertNotNull(c.matrix())
            assertEquals(-sign,m[4],1e-10)
            assertEquals(-1.0,m[0],1e-10)
            assertEquals(-1.0,m[8],1e-10)
        }
    }

    @Test fun measuredNineDegreeCrossCouplingStillAllowsManualCalibration() {
        for (a in listOf(-9.5, -8.5, 8.5, 9.5, 14.8)) {
            val c=MotionCalibration()
            assertTrue(capture(c,0.0,0.0,-1.0))
            assertTrue(capture(c,1.0,0.0,tan(Math.toRadians(a))))
            assertTrue(capture(c,0.0,1.0,0.0))
            assertNotNull(c.matrix())
        }
    }
}
