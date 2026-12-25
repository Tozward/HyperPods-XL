package io.github.leset0ng.hyperpodsxl.hook;

import org.junit.Test;
import static org.junit.Assert.*;

public class PeerHandoffRecoveryTest {
    private final PeerHandoffRecovery r = new PeerHandoffRecovery();
    private long evict(long now) {
        r.connected();
        return r.link(0,1,1,0x14,now);
    }
    @Test public void onlyEvictionOfConnectedClassicProfileArms() {
        assertEquals(-1,r.link(0,1,1,0x14,1));
        for (int status=0;status<=1;status++)
            for (int transport=0;transport<=2;transport++)
                for (int state=0;state<=1;state++)
                    for (int reason=0;reason<=255;reason++) {
                        r.connected();
                        boolean armed = r.link(status,transport,state,reason,1)>=0;
                        assertEquals(status==0 && transport==1 && state==1 && reason==0x14,armed);
                    }
    }
    @Test public void explicitDisconnectRebindAndNewConnectionCancel() {
        long t=evict(100);
        r.cancel();
        assertFalse(r.take(t,2500));
        t=evict(3000);
        r.connected();
        assertFalse(r.take(t,5500));
        t=evict(6000);
        r.link(0,1,0,0,7000);
        assertFalse(r.take(t,8500));
    }
    @Test public void staleCallbacksCannotConsumeNewTicket() {
        long t=evict(1);
        long newer=evict(2);
        assertFalse(r.take(t,2500));
        assertTrue(r.take(newer,2500));
        assertFalse(r.take(newer,2501));
    }
    @Test public void noImmediateRetryLoopOrStaleWork() {
        assertFalse(r.take(evict(100),2499));
        assertFalse(r.take(evict(3000),8001));
        assertTrue(r.take(evict(9000),11400));
        assertEquals(-1,evict(12000));
        assertEquals(-1,evict(71399));
        assertTrue(r.take(evict(71400),74000));
    }
}
