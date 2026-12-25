package io.github.leset0ng.hyperpodsxl.hook;

import static org.junit.Assert.*;
import org.junit.Test;

public class MediaHandoffTest {
    private final MediaHandoff h = new MediaHandoff();

    @Test public void idleAfterRealCloseAllowsOnePassiveAttempt() {
        h.beginRelease();
        h.releaseResult(true, 20);
        h.disconnected(100);
        assertFalse(h.admitStandby(3000, true));
        h.peerIdle(true);
        assertFalse(h.admitStandby(2499, true));
        assertFalse(h.admitStandby(19000, false));
        assertTrue(h.admitStandby(40123, true));
        h.peerIdle(true);
        assertFalse(h.admitStandby(80260, true));
    }

    @Test public void passiveAdmissionRequiresFreshReleaseAndCurrentIdle() {
        for (int i=0; i<6; i++) {
            h.reset();
            h.beginRelease();
            h.releaseResult(i != 0, 20);
            h.peerIdle(true);
            assertFalse(h.admitStandby(3000, true));
            if (i==1) h.awaitClose(22, true);
            h.disconnected(100);
            if (i==2) h.cancelClaim();
            if (i==3) h.reset();
            if (i==4) h.peerIdle(false);
            assertFalse(h.admitStandby(i==5 ? 90101 : 3000, true));
        }
    }

    @Test public void manualDisconnectDuringReleaseCannotRearmStandby() {
        h.beginRelease();
        h.releaseResult(true, 0);
        h.cancelClaim();
        h.disconnected(100);
        h.peerIdle(true);
        assertFalse(h.admitStandby(3000, true));
    }

    @Test public void rapidReclaimIsDeliveredOnlyOnceAfterDisconnect() {
        assertTrue(h.beginRelease());
        h.releaseResult(true, 0);
        assertFalse(h.awaitClose(1, true));
        assertFalse(h.awaitClose(2000, true));
        assertTrue(h.closing());
        assertEquals(MediaHandoff.AUTO, h.disconnected(2200));
        assertEquals(MediaHandoff.NONE, h.disconnected(2201));
        assertFalse(h.closing());
    }

    @Test public void repeatedYieldCancelsPendingReclaimWithoutAnotherClose() {
        h.beginRelease();
        h.releaseResult(true, 0);
        h.awaitClose(1, true);
        assertFalse(h.beginRelease());
        assertEquals(MediaHandoff.NONE, h.disconnected(2));
    }

    @Test public void pendingClaimCannotOutliveUserOrBoundDevice() {
        for (int cancel = 0; cancel < 3; ++cancel) {
            assertTrue(h.beginRelease());
            h.releaseResult(true, 0);
            h.awaitClose(10, false);
            if (cancel == 0) h.reset();
            if (cancel == 1) h.cancelClaim();
            assertEquals(MediaHandoff.NONE, h.disconnected(cancel == 2 ? 2411 : 12));
        }
    }

    @Test public void explicitSelectionBeatsCoincidentAutoPlayback() {
        h.beginRelease();
        h.releaseResult(true, 0);
        h.awaitClose(0, true);
        h.awaitClose(1, false);
        h.awaitClose(2, true);
        assertEquals(MediaHandoff.EXPLICIT, h.disconnected(2400));
    }

    @Test public void retryOnlyOnNewClaimAfterRejectedClose() {
        h.beginRelease();
        h.releaseResult(false, 0);
        assertTrue(h.awaitClose(100, true));
        assertFalse(h.awaitClose(101, true));
        h.releaseResult(true, 0);
        assertFalse(h.awaitClose(102, true));
        assertEquals(MediaHandoff.AUTO, h.disconnected(200));
    }

    @Test public void duplicateClaimsDoNotExtendTheWait() {
        h.beginRelease();
        h.releaseResult(true, 0);
        for (int t = 0; t <= MediaHandoff.MAX_WAIT_MS; ++t) assertFalse(h.awaitClose(t, true));
        assertEquals(MediaHandoff.NONE, h.disconnected(MediaHandoff.MAX_WAIT_MS + 1));
    }

    @Test public void acceptedButStalledCloseDoesNotStrandFutureClaims() {
        h.beginRelease();
        h.releaseResult(true, 50);
        assertTrue(h.awaitClose(2500, true));
        h.releaseResult(true, 2500);
        assertFalse(h.awaitClose(2501, true));
        assertTrue(h.closing());
        assertEquals(MediaHandoff.AUTO, h.disconnected(2650));
    }

    @Test public void abortDropsOldClaimAndAllowsFreshReleaseOnly() {
        h.beginRelease();
        h.releaseResult(true, 0);
        h.awaitClose(100, true);
        h.releaseAborted();
        assertFalse(h.beginRelease());
        assertTrue(h.closing());
        assertTrue(h.awaitClose(150, false));
        assertFalse(h.awaitClose(151, true));
        assertEquals(MediaHandoff.EXPLICIT, h.disconnected(200));
        h.releaseResult(true, 201);
        assertTrue(h.beginRelease());
        assertTrue(h.awaitClose(202, true));
        h.releaseAborted();
        assertEquals(MediaHandoff.NONE, h.disconnected(203));
    }
}
