package io.github.leset0ng.hyperpodsxl.hook;

import static org.junit.Assert.*;
import org.junit.Test;

public class MediaHandoffTest {
    private final MediaHandoff h = new MediaHandoff();

    @Test public void rapidReclaimIsDeliveredOnlyOnceAfterDisconnect() {
        assertTrue(h.beginRelease());
        h.releaseResult(true);
        assertFalse(h.awaitClose(1, true));
        assertFalse(h.awaitClose(2000, true));
        assertTrue(h.closing());
        assertEquals(MediaHandoff.AUTO, h.disconnected(2200));
        assertEquals(MediaHandoff.NONE, h.disconnected(2201));
        assertFalse(h.closing());
    }

    @Test public void repeatedYieldCancelsPendingReclaimWithoutAnotherClose() {
        h.beginRelease();
        h.releaseResult(true);
        h.awaitClose(1, true);
        assertFalse(h.beginRelease());
        assertEquals(MediaHandoff.NONE, h.disconnected(2));
    }

    @Test public void pendingClaimCannotOutliveUserOrBoundDevice() {
        for (int cancel = 0; cancel < 3; ++cancel) {
            assertTrue(h.beginRelease());
            h.releaseResult(true);
            h.awaitClose(10, false);
            if (cancel == 0) h.reset();
            if (cancel == 1) h.cancelClaim();
            assertEquals(MediaHandoff.NONE, h.disconnected(cancel == 2 ? 2411 : 12));
        }
    }

    @Test public void explicitSelectionBeatsCoincidentAutoPlayback() {
        h.beginRelease();
        h.releaseResult(true);
        h.awaitClose(0, true);
        h.awaitClose(1, false);
        h.awaitClose(2, true);
        assertEquals(MediaHandoff.EXPLICIT, h.disconnected(2400));
    }

    @Test public void retryOnlyOnNewClaimAfterRejectedClose() {
        h.beginRelease();
        h.releaseResult(false);
        assertTrue(h.awaitClose(100, true));
        assertFalse(h.awaitClose(101, true));
        h.releaseResult(true);
        assertFalse(h.awaitClose(102, true));
        assertEquals(MediaHandoff.AUTO, h.disconnected(200));
    }

    @Test public void duplicateClaimsDoNotExtendTheWait() {
        h.beginRelease();
        h.releaseResult(true);
        for (int t = 0; t <= MediaHandoff.MAX_WAIT_MS; ++t) assertFalse(h.awaitClose(t, true));
        assertEquals(MediaHandoff.NONE, h.disconnected(MediaHandoff.MAX_WAIT_MS + 1));
    }
}
