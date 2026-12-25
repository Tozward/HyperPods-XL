package io.github.leset0ng.hyperpodsxl.hook;

import static org.junit.Assert.*;
import org.junit.Test;

public final class MotionDiagnosticsTest {
    private final MotionDiagnostics m = new MotionDiagnostics();
    private static final double[] VECTOR = { Math.toRadians(31), 0, 0 };

    private void pose(long now) {
        m.packet();
        m.accepted(now);
        m.vectorReady();
    }

    private MotionDiagnostics.Sample snapshot(long now) {
        return m.read(now, true, true, false, false, false, VECTOR);
    }

    @Test public void idleStartupWaitAndCalibrationAreDistinct() {
        m.reset();
        assertEquals("idle", m.read(0,false,false,false,false,false,VECTOR).state);
        assertEquals("starting", m.read(1,false,false,true,false,false,VECTOR).state);
        m.packet();
        MotionDiagnostics.Sample waiting = snapshot(10);
        assertEquals("waiting", waiting.state);
        assertFalse(waiting.active);
        assertEquals(1, waiting.packets);
        assertEquals(0, waiting.poses);
        assertEquals(-1, waiting.rate);
        m.packet();
        m.accepted(20);
        MotionDiagnostics.Sample sample = m.read(25,true,false,false,true,false,VECTOR);
        assertEquals("calibrating", sample.state);
        assertTrue(sample.active);
        assertEquals(-1, sample.magnitude);
        assertEquals(-1, snapshot(26).magnitude);
    }

    @Test public void cadenceAndPrivacy() {
        m.reset();
        m.packet(); // descriptor or non-pose frame
        for (int i=0;i<=100;i++) pose(5000 + 20L*i);
        MotionDiagnostics.Sample sample = snapshot(7010);
        assertTrue(sample.active);
        assertEquals("tracking", sample.state);
        assertEquals(102, sample.packets);
        assertEquals(101, sample.poses);
        assertEquals(50, sample.rate);
        assertEquals(10, sample.age);
        assertEquals(30, sample.magnitude);
        assertEquals(sample.magnitude, m.read(7010,true,true,false,false,false,
            new double[]{0,-VECTOR[0],0}).magnitude);
        assertEquals(-1, m.read(7010,true,true,false,false,false,new double[]{0,Double.NaN,0}).magnitude);
    }

    @Test public void staleAndRestartCannotReuseRateOrVector() {
        m.reset();
        for (int i=0;i<=25;i++) pose(10L*i);
        assertEquals(100, snapshot(250).rate);
        assertTrue(snapshot(500).active);
        MotionDiagnostics.Sample stale = snapshot(501);
        assertFalse(stale.active);
        assertEquals("stale", stale.state);
        assertEquals(-1, stale.rate);
        assertEquals(-1, stale.magnitude);
        m.packet(); m.accepted(600);
        assertEquals(-1, snapshot(601).rate);
        assertEquals(-1, snapshot(601).magnitude);
        assertFalse(m.read(601,true,true,false,false,true,VECTOR).active);
        m.reset();
        assertEquals(0, snapshot(602).packets);
        assertEquals(0, snapshot(602).poses);
        assertFalse(snapshot(602).active);
    }

    @Test public void shortWindowAndClockDiscontinuity() {
        m.reset();
        for (int i=0;i<10;i++) pose(1000+20L*i);
        assertEquals(-1, snapshot(1200).rate);
        assertFalse(snapshot(1100).active);
        pose(1000);
        assertEquals(-1,snapshot(1001).rate);
        assertFalse(m.read(1010,false,false,false,false,false,VECTOR).active);
    }
}
