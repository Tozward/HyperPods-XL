package io.github.leset0ng.hyperpodsxl.hook;

import static org.junit.Assert.*;
import org.junit.Test;

public class MotionResumeTest {
    private final MotionResume resume = new MotionResume();

    private static MotionResume.Attempt confirmed() {
        MotionResume.Attempt a = new MotionResume.Attempt(15, false);
        assertTrue(a.accept(a, 15));
        return a;
    }

    @Test public void confirmedServiceIsSingleUse() {
        resume.save("AA", confirmed(), true, false);
        assertEquals(15, resume.consume("AA", true, true, 1));
        assertEquals(-1, resume.consume("AA", true, true, 1));
    }

    @Test public void sameDeviceAfterDisconnectDoesNotReuseService() {
        resume.save("AA", confirmed(), true, false);
        resume.clear();
        assertEquals(-1, resume.consume("AA", true, true, null));
    }

    @Test public void deviceOrModeChangeConsumesCandidate() {
        resume.save("AA", confirmed(), true, false);
        assertEquals(-1, resume.consume("AB", true, true, 1));
        assertEquals(-1, resume.consume("AA", true, true, 1));
        resume.save("AA", confirmed(), true, false);
        assertEquals(-1, resume.consume("AA", false, true, 1));
        resume.save("AA", confirmed(), true, false);
        assertEquals(-1, resume.consume("AA", true, false, 1));
    }

    @Test public void ownershipAndFailedStopInvalidateResume() {
        resume.save("AA", confirmed(), false, false);
        assertEquals(-1, resume.consume("AA", true, true, 1));
        resume.save("AA", confirmed(), true, true);
        assertEquals(-1, resume.consume("AA", true, true, 1));
        resume.save("AA", confirmed(), true, false);
        assertEquals(-1, resume.consume("AA", true, true, 0));
    }

    @Test public void quickResumeRequiresExplicitService() {
        MotionResume.Attempt a = new MotionResume.Attempt(15, true);
        assertFalse(a.accept(a, -1));
        assertFalse(a.accept(a, 16));
        assertTrue(a.accept(a, 15));
        assertTrue(a.accept(a, -1));
        assertFalse(a.accept(a, 16));
    }

    @Test public void anonymousLegacySamplesWorkButCannotSeedResume() {
        MotionResume.Attempt a = new MotionResume.Attempt(15, false);
        assertTrue(a.accept(a, -1));
        resume.save("AA", a, true, false);
        assertEquals(-1, resume.consume("AA", true, true, 1));
    }

    @Test public void queuedSampleFromEarlierSubscriptionCannotStartNewAttempt() {
        MotionResume.Attempt old = confirmed();
        MotionResume.Attempt newer = new MotionResume.Attempt(15, true);
        assertFalse(newer.accept(null, 15));
        assertFalse(newer.accept(old, 15));
        assertFalse(newer.accept(newer, -1));
        assertTrue(newer.accept(newer, 15));
    }
}
