package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.test.*

class ConversationPolicyTest {
    private val none = ConversationAction.NONE
    private val start = ConversationAction.START
    private val update = ConversationAction.UPDATE
    private val release = ConversationAction.RELEASE

    @Test fun eachKnownStartAndEndOwnsAndReleasesExactlyOneOperation() {
        for (begin in listOf(1, 2, 5, 12, 14)) for (end in listOf(4, 6, 7, 8, 9, 10, 11, 15)) {
            val policy = ConversationPolicy()
            assertEquals(start, policy.status(begin, true, 100))
            assertTrue(policy.active)
            assertEquals(release, policy.status(end, true, 200))
            assertFalse(policy.active)
            assertEquals(none, policy.status(end, true, 201))
            assertEquals(none, policy.cancel())
        }
    }

    @Test fun unknownAndEndOrTransitionOnlyReportsCannotStartAnOperation() {
        val policy = ConversationPolicy()
        for (status in listOf(-1, 0, 3, 4, 6, 7, 8, 9, 10, 11, 13, 15, 255)) {
            assertEquals(none, policy.status(status, true, 100), "status=$status")
            assertFalse(policy.active)
        }
    }

    @Test fun multiStageTransitionsEmitUpdatesWithoutRenewingLease() {
        val policy = ConversationPolicy(maxHoldMs = 1000)
        assertEquals(start, policy.status(1, true, 100))
        assertEquals(0.40f, policy.currentLevel)
        assertEquals(300L, policy.currentRampMs)
        assertEquals(update, policy.status(2, true, 400))
        assertEquals(0.30f, policy.currentLevel)
        assertEquals(200L, policy.currentRampMs)
        assertEquals(none, policy.status(2, true, 500))
        assertEquals(update, policy.status(3, true, 900))
        assertEquals(0.50f, policy.currentLevel)
        assertEquals(3000L, policy.currentRampMs)
        assertEquals(none, policy.status(255, true, 1099))
        assertTrue(policy.active)
        assertEquals(release, policy.check(true, 1100))
        assertFalse(policy.active)
        assertEquals(none, policy.check(true, 1101))
    }

    @Test fun timeoutOnAStartEventReleasesWithoutReacquiring() {
        for (begin in listOf(1, 2, 5, 12, 14)) {
            val policy = ConversationPolicy(maxHoldMs = 1000)
            assertEquals(start, policy.status(1, true, 0))
            assertEquals(release, policy.status(begin, true, 1000))
            assertFalse(policy.active)
            assertEquals(none, policy.check(true, 1001))
            assertEquals(start, policy.status(begin, true, 1002))
            assertTrue(policy.active)
        }
    }

    @Test fun end1AndPassthroughEndUse500MsReleaseWhileOthersUse300Ms() {
        val policy = ConversationPolicy()
        assertEquals(start, policy.status(1, true, 100))
        assertEquals(release, policy.status(4, true, 200))
        assertEquals(500L, policy.releaseRampMs)
        assertFalse(policy.active)
        assertEquals(none, policy.status(4, true, 201))

        assertEquals(start, policy.status(14, true, 300))
        assertEquals(release, policy.status(15, true, 400))
        assertEquals(500L, policy.releaseRampMs)

        assertEquals(start, policy.status(1, true, 500))
        assertEquals(release, policy.status(7, true, 600))
        assertEquals(300L, policy.releaseRampMs)
        assertEquals(none, policy.check(true, 700))
    }

    @Test fun unknownReportsCanTriggerExpiryButCannotReenterAfterwards() {
        val policy = ConversationPolicy(maxHoldMs = 1000)
        policy.status(2, true, 0)
        assertEquals(release, policy.status(255, true, 1000))
        assertEquals(none, policy.status(255, true, 1001))
        assertFalse(policy.active)
    }

    @Test fun leaseExpiresWhenNoMoreReportsArrive() {
        val policy = ConversationPolicy()
        policy.status(1, true, 0)
        assertEquals(none, policy.check(true, 59_999))
        assertEquals(release, policy.check(true, 60_000))
        assertEquals(none, policy.check(true, 120_000))
        assertFalse(policy.active)
    }

    @Test fun losingEligibilityReleasesAndRegainingItNeedsANewStart() {
        val policy = ConversationPolicy()
        policy.status(1, true, 100)
        assertEquals(release, policy.check(false, 200))
        assertEquals(none, policy.check(false, 201))
        assertEquals(none, policy.check(true, 300))
        assertFalse(policy.active)
        assertEquals(start, policy.status(2, true, 400))
    }

    @Test fun ineligibleReportsCannotStartOrKeepAnOperation() {
        val policy = ConversationPolicy()
        assertEquals(none, policy.status(1, false, 0))
        assertEquals(start, policy.status(1, true, 100))
        assertEquals(release, policy.status(2, false, 200))
        assertEquals(none, policy.status(1, false, 300))
        assertFalse(policy.active)
    }

    @Test fun cancellingForFocusFailureOrDisconnectIsIdempotent() {
        val policy = ConversationPolicy()
        policy.status(1, true, 100)
        assertEquals(release, policy.cancel())
        assertEquals(none, policy.cancel())
        assertEquals(none, policy.status(6, true, 200))
        assertEquals(none, policy.check(true, 300))
        assertFalse(policy.active)
        assertEquals(start, policy.status(1, true, 400))
    }

    @Test fun timeRegressionReleasesEvenWhenTimestampIsAfterStart() {
        val policy = ConversationPolicy()
        policy.status(1, true, 1000)
        assertEquals(none, policy.check(true, 1800))
        assertEquals(release, policy.status(2, true, 1600))
        assertFalse(policy.active)
        assertEquals(none, policy.check(true, 1700))
        assertEquals(start, policy.status(1, true, 1800))
    }

    @Test fun clockRollbackBeforeStartAlsoReleases() {
        val policy = ConversationPolicy()
        policy.status(1, true, 1000)
        assertEquals(release, policy.check(true, 999))
        assertEquals(none, policy.cancel())
    }

    @Test fun leaseMustHaveAPositiveBound() {
        assertFailsWith<IllegalArgumentException> { ConversationPolicy(maxHoldMs = 0) }
        assertFailsWith<IllegalArgumentException> { ConversationPolicy(maxHoldMs = -1) }
    }

    @Test fun dynamicTuningsAndVolumeCalibrationDriveEffectiveCurve() {
        val policy = ConversationPolicy()
        val custom = List(12) { idx ->
            when (idx) {
                0 -> ConversationTuning(0.55f, 420L)  // Start
                4 -> ConversationTuning(1.0f, 650L)   // End1
                else -> ConversationTuning(0.30f, 200L)
            }
        }
        policy.applyTunings(custom)
        assertEquals(start, policy.status(1, true, 100))
        assertEquals(0.55f, policy.currentLevel, 0.001f)
        assertEquals(420L, policy.currentRampMs)
        assertEquals(release, policy.status(4, true, 200))
        assertEquals(650L, policy.releaseRampMs)

        // Volume = 0.5 -> Start duck level = 0.5*0.25 - 0.5 + 0.75 = 0.375f
        policy.calibrateForVolume(0.5f)
        assertEquals(start, policy.status(1, true, 300))
        assertEquals(0.375f, policy.currentLevel, 0.001f)

        policy.resetTunings()
        assertEquals(release, policy.status(4, true, 400))
        assertEquals(500L, policy.releaseRampMs)
    }
}
