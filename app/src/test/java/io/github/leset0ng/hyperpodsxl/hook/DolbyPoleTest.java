package io.github.leset0ng.hyperpodsxl.hook;

import static org.junit.Assert.*;
import org.junit.Test;

public class DolbyPoleTest {
    // Same binary32 operation order as the vendor rotation-vector conversion.
    static float pitch(float[] v) {
        float a=v[0], b=v[1], c=v[2];
        float h=(float)Math.sqrt((b*b+a*a+c*c)*.25f);
        float s=(float)Math.sin(h)/h*.5f;
        return 2*((float)Math.cos(h)*(a*s)+(b*s)*(c*s));
    }
    @Test public void compoundVerticalPosesStayFinite() {
        int before=0, after=0;
        for (int sign : new int[]{-1,1}) {
            for (int i=-900;i<=900;i++) {
                // Unit quaternion on either pole, including rotations near pi.
                double r=i*Math.PI/1800;
                double angle=2*Math.acos(Math.cos(r)/Math.sqrt(2));
                for (double d : new double[]{-.01,-.001,-.0001,0,.0001,.001,.01}) {
                    double f=(angle+d)/Math.sqrt(1+Math.sin(r)*Math.sin(r));
                    float x=(float)(sign*Math.cos(r)*f), y=(float)(Math.sin(r)*f);
                    float[] v={x,y,sign*y};
                    if (Math.abs(pitch(v))>1) before++;
                    HostSpatialTracker.protectDolbyPole(v);
                    if (!(Math.abs(pitch(v))<1)) after++;
                    double shift=Math.hypot(v[0]-x,Math.hypot(v[1]-y,v[2]-sign*y));
                    assertTrue(shift<.0071);
                    if (Math.abs(d)>.005) assertEquals(0,shift,0);
                }
            }
        }
        assertTrue(before>0);
        assertEquals(0,after);
    }
}
