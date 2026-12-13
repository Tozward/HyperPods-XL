/* SPDX-License-Identifier: GPL-3.0-or-later
 * Status mappings from LibrePods 2.0.0-alpha.3, Copyright (C) 2025 LibrePods contributors.
 * HyperPods-XL: bounded conversation ownership policy, 2026.
 * See THIRD_PARTY.md for attribution and license terms.
 */
package io.github.leset0ng.hyperpodsxl.protocol

enum class ConversationAction { NONE, START, UPDATE, RELEASE }

/**
 * Owns one bounded conversation operation with multi-stage ducking levels and ramp durations
 * aligned with macOS audioaccessoryd signal tunings. The caller serializes access, validates
 * the packet subtype/session, and cancels ownership if its media operation fails.
 * Checks never start an operation; duplicate active reports never extend its lease.
 */
class ConversationPolicy(private val maxHoldMs: Long = 60_000) {
    init { require(maxHoldMs > 0) }

    private data class Tuning(val level: Float, val rampMs: Long, val canStart: Boolean)

    private var startedAt: Long? = null
    private var lastObservedAt: Long? = null

    private var startTuning = Tuning(0.40f, 300L, canStart = true)
    private var latch1Tuning = Tuning(0.30f, 200L, canStart = true)
    private var latch2Tuning = Tuning(0.30f, 100L, canStart = true)
    private var unlatchTuning = Tuning(0.50f, 3000L, canStart = false)
    private var start2Tuning = Tuning(0.45f, 250L, canStart = true)
    private var passthroughAlertTuning = Tuning(1.00f, 350L, canStart = false)
    private var passthroughConfirmTuning = Tuning(0.25f, 150L, canStart = true)
    private var end1RampMs = 500L
    private var end2RampMs = 300L
    private var resetRampMs = 300L
    private var pauseRampMs = 300L
    private var passthroughEndRampMs = 500L
    private var lastCalibratedVolume: Float? = null

    val active: Boolean get() = startedAt != null
    var currentLevel: Float = 1.0f
        private set
    var currentRampMs: Long = 300L
        private set
    var releaseRampMs: Long = 300L
        private set

    fun applyTunings(tunings: List<ConversationTuning>) {
        if (tunings.size < 12) return
        startTuning = Tuning(tunings[0].duckLevel, tunings[0].rampMs.coerceIn(0L, 3000L), canStart = true)
        latch1Tuning = Tuning(tunings[1].duckLevel, tunings[1].rampMs.coerceIn(0L, 3000L), canStart = true)
        latch2Tuning = Tuning(tunings[2].duckLevel, tunings[2].rampMs.coerceIn(0L, 3000L), canStart = true)
        unlatchTuning = Tuning(tunings[3].duckLevel, tunings[3].rampMs.coerceIn(0L, 3000L), canStart = false)
        end1RampMs = tunings[4].rampMs.coerceIn(0L, 3000L)
        end2RampMs = tunings[5].rampMs.coerceIn(0L, 3000L)
        resetRampMs = tunings[6].rampMs.coerceIn(0L, 3000L)
        pauseRampMs = tunings[7].rampMs.coerceIn(0L, 3000L)
        start2Tuning = Tuning(tunings[8].duckLevel, tunings[8].rampMs.coerceIn(0L, 3000L), canStart = true)
        passthroughAlertTuning = Tuning(tunings[9].duckLevel, tunings[9].rampMs.coerceIn(0L, 3000L), canStart = false)
        passthroughConfirmTuning = Tuning(tunings[10].duckLevel, tunings[10].rampMs.coerceIn(0L, 3000L), canStart = true)
        passthroughEndRampMs = tunings[11].rampMs.coerceIn(0L, 3000L)
        lastCalibratedVolume?.let { calibrateForVolume(it) }
    }

    fun calibrateForVolume(volumeRatio: Float) {
        val v = volumeRatio.coerceIn(0f, 1f)
        lastCalibratedVolume = v
        startTuning = startTuning.copy(level = polyDuck(0.5f, -1.0f, 0.75f, v))
        val latchLevel = polyDuck(0.3541f, -0.6279f, 0.2814f, v)
        latch1Tuning = latch1Tuning.copy(level = latchLevel)
        latch2Tuning = latch2Tuning.copy(level = latchLevel)
        unlatchTuning = unlatchTuning.copy(level = polyDuck(0.4369f, -0.7894f, 0.6051f, v))
        start2Tuning = start2Tuning.copy(level = 1.0f)
        passthroughAlertTuning = passthroughAlertTuning.copy(level = 1.0f)
        passthroughConfirmTuning = passthroughConfirmTuning.copy(level = polyDuck(0.8f, 0.0f, 0.0f, v))
    }

    fun resetTunings() {
        startTuning = Tuning(0.40f, 300L, canStart = true)
        latch1Tuning = Tuning(0.30f, 200L, canStart = true)
        latch2Tuning = Tuning(0.30f, 100L, canStart = true)
        unlatchTuning = Tuning(0.50f, 3000L, canStart = false)
        start2Tuning = Tuning(0.45f, 250L, canStart = true)
        passthroughAlertTuning = Tuning(1.00f, 350L, canStart = false)
        passthroughConfirmTuning = Tuning(0.25f, 150L, canStart = true)
        end1RampMs = 500L
        end2RampMs = 300L
        resetRampMs = 300L
        pauseRampMs = 300L
        passthroughEndRampMs = 500L
        lastCalibratedVolume = null
    }

    fun status(status: Int, eligible: Boolean, now: Long): ConversationAction {
        val expiration = check(eligible, now)
        // An event that discovers an expired lease cannot immediately acquire another.
        if (expiration == ConversationAction.RELEASE || !eligible) return expiration

        val tuning = tuningFor(status)
        if (tuning != null) {
            if (!active) {
                if (!tuning.canStart) return ConversationAction.NONE
                startedAt = now
                lastObservedAt = now
                currentLevel = tuning.level
                currentRampMs = tuning.rampMs
                return ConversationAction.START
            }
            if (currentLevel != tuning.level || currentRampMs != tuning.rampMs) {
                currentLevel = tuning.level
                currentRampMs = tuning.rampMs
                return ConversationAction.UPDATE
            }
            return ConversationAction.NONE
        }

        val endRampMs = releaseRampFor(status)
        if (endRampMs != null) {
            return cancel(endRampMs)
        }
        return ConversationAction.NONE
    }

    fun check(eligible: Boolean, now: Long): ConversationAction {
        if (!eligible) return cancel()
        val start = startedAt ?: return ConversationAction.NONE
        val age = now - start
        if (now < (lastObservedAt ?: start) || age < 0 || age >= maxHoldMs) return cancel()
        lastObservedAt = now
        return ConversationAction.NONE
    }

    @JvmOverloads
    fun cancel(rampMs: Long = 300L): ConversationAction {
        val action = if (active) ConversationAction.RELEASE else ConversationAction.NONE
        if (action == ConversationAction.RELEASE) {
            releaseRampMs = rampMs
        }
        startedAt = null
        lastObservedAt = null
        currentLevel = 1.0f
        currentRampMs = 300L
        return action
    }

    private fun tuningFor(status: Int): Tuning? = when (status) {
        1 -> startTuning
        2 -> latch1Tuning
        3 -> unlatchTuning
        5 -> latch2Tuning
        12 -> start2Tuning
        13 -> passthroughAlertTuning
        14 -> passthroughConfirmTuning
        else -> null
    }

    private fun releaseRampFor(status: Int): Long? = when (status) {
        4 -> end1RampMs
        6 -> end2RampMs
        7 -> resetRampMs
        8, 10 -> pauseRampMs
        9 -> 200L
        11 -> 300L
        15 -> passthroughEndRampMs
        else -> null
    }

    private companion object {
        fun polyDuck(c0: Float, c1: Float, c2: Float, volume: Float): Float =
            (c2 + (c1 * volume) + (c0 * volume * volume)).coerceIn(0f, 1f)
    }
}
