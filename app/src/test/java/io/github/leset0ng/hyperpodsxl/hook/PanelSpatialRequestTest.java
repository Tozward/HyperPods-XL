package io.github.leset0ng.hyperpodsxl.hook;

import static org.junit.Assert.*;
import static io.github.leset0ng.hyperpodsxl.hook.SpatialWire.*;
import org.junit.Test;

public class PanelSpatialRequestTest {
    private final PanelSpatialRequest request = new PanelSpatialRequest("AA", MODE_HEAD_TRACKING, 100);

    @Test public void waitForConfirmedTracking() {
        assertTrue(request.waiting("aa", true, MODE_OFF, false, 120));
        assertTrue(request.waiting("AA", true, MODE_FIXED, true, 500));
        assertTrue(request.waiting("AA", true, MODE_HEAD_TRACKING, true, 3200));
        assertFalse(request.waiting("AA", true, MODE_HEAD_TRACKING, false, 3210));
    }

    @Test public void busyClearingCanAlsoMeanCancellation() {
        assertTrue(request.waiting("AA", true, MODE_FIXED, true, 240));
        assertFalse(request.waiting("AA", true, MODE_FIXED, false, 1400));
    }

    @Test public void fastOperationCanSkipPendingReport() {
        assertFalse(request.waiting("AA", true, MODE_HEAD_TRACKING, false, 130));
        PanelSpatialRequest fixed = new PanelSpatialRequest("AA", MODE_FIXED, 100);
        assertFalse(fixed.waiting("AA", true, MODE_FIXED, false, 130));
    }

    @Test public void disconnectOrNewDeviceDoesNotInheritProgress() {
        assertFalse(request.waiting("AB", true, MODE_OFF, true, 200));
        assertFalse(request.waiting("AA", false, MODE_FIXED, true, 200));
    }

    @Test public void timeoutDoesNotDependOnAHostNotification() {
        assertTrue(request.waiting("AA", true, MODE_FIXED, false, 8099));
        assertFalse(request.waiting("AA", true, MODE_FIXED, false, 8100));
        assertFalse(request.waiting("AA", true, MODE_FIXED, true, 8101));
    }
}
