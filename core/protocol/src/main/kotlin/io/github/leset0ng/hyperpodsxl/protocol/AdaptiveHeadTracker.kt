package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 1-IMU adaptive head-tracking recenterer modeled after macOS CoreMotion's
 * CMBleedToZero + CMAudioPerceptualFilter pipeline.
 *
 * All orientation math operates in the calibrated HID head frame where:
 * - hid[0] = -pitch (up is negative X)
 * - hid[1] = -roll  (right tilt is negative Y)
 * - hid[2] = +yaw   (right turn is positive Z)
 */
class AdaptiveHeadTracker {
    companion object {
        // CMBleedToZero constants (from CoreMotion CMRelDMService / CMBleedToZero)
        const val QUIESCENT_SPEED_RAD_S = 0.1745329       // 10 deg/s
        const val NON_QUIESCENT_GRACE_SEC = 0.20          // 200ms jitter tolerance
        const val BASE_BTZ_HORIZON_SEC = 5.0              // TempestMinQuiescentPeriodForBTZ
        const val OFF_CENTER_SHORTEN_THRESHOLD_SEC = 15.0 // shorten horizon to 3.0s
        const val OFF_CENTER_SHORTEN_HORIZON_SEC = 3.0
        const val SLOW_TURN_SHORTEN_HORIZON_SEC = 1.0     // ForceShortendBTZHorizon
        const val KEEP_BORESIGHT_CENTERED_SEC = 25.0      // keepBoresightCentered fallback

        // CMAudioPerceptualFilter constants
        const val PERCEPTUAL_MIN_DRIFT_RAD_S = 0.04363323 // ~2.5 deg/s
        const val PERCEPTUAL_FAST_THRESHOLD_RAD = 0.01745329 // 1.0 deg
        const val MIN_SWEEP_DURATION_SEC = 0.10

        // Piecewise linear LUT for sweepDurationS(thetaNormRad):
        // (0 rad, 10s), (5 deg, 10s), (35 deg, 0.5s), (360 deg, 0.5s)
        private val LUT_THETA = doubleArrayOf(0.0, 0.08726646, 0.61086524, 6.28318548)
        private val LUT_DURATION = doubleArrayOf(10.0, 10.0, 0.5, 0.5)

        private const val OFF_CENTER_ANGLE_RAD = 0.08726646 // 5 deg
        private const val SLOW_TURN_MIN_SPEED = 0.08        // ~4.6 deg/s
        private const val SLOW_TURN_MAX_SPEED = 0.65        // ~37 deg/s
        private const val SLOW_TURN_MIN_DURATION_SEC = 0.5
        private const val SLOW_TURN_MIN_YAW_RAD = 0.35      // ~20 deg

        fun sweepDurationSeconds(thetaNormRad: Double): Double {
            if (thetaNormRad <= LUT_THETA[0]) return LUT_DURATION[0]
            for (i in 0 until LUT_THETA.size - 1) {
                val x0 = LUT_THETA[i]
                val x1 = LUT_THETA[i + 1]
                if (thetaNormRad < x1) {
                    val t = (thetaNormRad - x0) / (x1 - x0)
                    return LUT_DURATION[i] + t * (LUT_DURATION[i + 1] - LUT_DURATION[i])
                }
            }
            return LUT_DURATION.last()
        }

        fun normalizeAngle(angleRad: Double): Double {
            var a = angleRad % (2.0 * PI)
            if (a > PI) a -= 2.0 * PI
            if (a < -PI) a += 2.0 * PI
            return a
        }

        /**
         * Applies a horizontal yaw bias correction while preserving pitch and roll.
         * Input [hid] is [pitchNeg, rollNeg, yawPos] in radians.
         */
        fun applyYawBias(hid: List<Double>, yawBiasRad: Double): List<Double> {
            return listOf(hid[0], hid[1], normalizeAngle(hid[2] - yawBiasRad))
        }
    }

    private var neutral: Quaternion? = null
    private var prevOrientation: Quaternion? = null
    private var prevTimestampMs: Long = -1L

    private var currentYawBias: Double = 0.0
    private var targetYawBias: Double = 0.0

    private var quiescentDurationSec: Double = 0.0
    private var nonQuiescentDurationSec: Double = 0.0
    private var btzHorizonSec: Double = BASE_BTZ_HORIZON_SEC
    private var offCenterDurationSec: Double = 0.0

    private var slowTurnDurationSec: Double = 0.0
    private var slowTurnStartYaw: Double = 0.0
    private var slowTurnShortened: Boolean = false
    private var inBtz: Boolean = false

    val yawBiasRad: Double get() = currentYawBias
    val isInBleedToZero: Boolean get() = inBtz

    fun reset(initialOrientation: Quaternion? = null) {
        neutral = initialOrientation?.normalized()
        prevOrientation = neutral
        prevTimestampMs = -1L
        currentYawBias = 0.0
        targetYawBias = 0.0
        resetBtzState()
    }

    /** Immediate manual recenter (e.g., user tapped the Recenter button). */
    fun recenter(latestOrientation: Quaternion?) {
        reset(latestOrientation)
    }

    private fun resetBtzState() {
        quiescentDurationSec = 0.0
        nonQuiescentDurationSec = 0.0
        btzHorizonSec = BASE_BTZ_HORIZON_SEC
        offCenterDurationSec = 0.0
        slowTurnDurationSec = 0.0
        slowTurnStartYaw = 0.0
        slowTurnShortened = false
        inBtz = false
    }

    /**
     * Processes one sensor orientation sample at [timestampMs] using [calMatrix]
     * and returns the calibrated Dolby head-to-stage 3D rotation vector.
     */
    fun update(
        orientation: Quaternion,
        calMatrix: List<Double>,
        timestampMs: Long,
    ): List<Double> {
        val normQ = orientation.normalized()
        val ref = neutral ?: normQ.also { neutral = it }

        val dt = computeDtSeconds(timestampMs)
        val rawVector = (ref.inverse() * normQ).rotationVector()
        val rawHid = MotionCalibration.apply(calMatrix, rawVector)
        val rawYaw = rawHid[2]

        val (angularSpeed, yawRate) = computeRates(normQ, calMatrix, dt)
        prevOrientation = normQ

        if (dt > 0.0) {
            updateBtzAndPerceptualFilter(rawYaw, angularSpeed, yawRate, dt)
        }

        val correctedHid = applyYawBias(rawHid, currentYawBias)
        return MotionCalibration.toHeadToStage(correctedHid)
    }

    private fun computeDtSeconds(timestampMs: Long): Double {
        val prev = prevTimestampMs
        prevTimestampMs = timestampMs
        if (prev < 0L || timestampMs <= prev) return 0.0
        return ((timestampMs - prev) / 1000.0).coerceIn(0.001, 0.25)
    }

    private fun computeRates(
        curr: Quaternion,
        calMatrix: List<Double>,
        dt: Double,
    ): Pair<Double, Double> {
        val prev = prevOrientation ?: return 0.0 to 0.0
        if (dt <= 0.0) return 0.0 to 0.0
        val dqVec = (prev.inverse() * curr).rotationVector()
        val totalSpeed = MotionCalibration.norm(dqVec) / dt
        val hidDelta = MotionCalibration.apply(calMatrix, dqVec)
        val yawRate = abs(hidDelta[2]) / dt
        return totalSpeed to yawRate
    }

    private fun updateBtzAndPerceptualFilter(
        rawYaw: Double,
        angularSpeed: Double,
        yawRate: Double,
        dt: Double,
    ) {
        // 1. Track slow body turns (likelySlowBodyTurn -> 1.0s horizon)
        if (angularSpeed in SLOW_TURN_MIN_SPEED..SLOW_TURN_MAX_SPEED) {
            if (slowTurnDurationSec == 0.0) slowTurnStartYaw = rawYaw
            slowTurnDurationSec += dt
            if (!slowTurnShortened
                && slowTurnDurationSec >= SLOW_TURN_MIN_DURATION_SEC
                && abs(normalizeAngle(rawYaw - slowTurnStartYaw)) >= SLOW_TURN_MIN_YAW_RAD
            ) {
                slowTurnShortened = true
                btzHorizonSec = min(btzHorizonSec, SLOW_TURN_SHORTEN_HORIZON_SEC)
            }
        } else {
            slowTurnDurationSec = 0.0
        }

        // 2. CMBleedToZero::updateMutualQuiescence (1-IMU)
        if (angularSpeed <= QUIESCENT_SPEED_RAD_S) {
            quiescentDurationSec += dt
            nonQuiescentDurationSec = max(0.0, nonQuiescentDurationSec - dt)
        } else {
            nonQuiescentDurationSec += dt
            if (nonQuiescentDurationSec > NON_QUIESCENT_GRACE_SEC) {
                quiescentDurationSec = 0.0
                if (inBtz) {
                    inBtz = false
                    if (slowTurnShortened) {
                        slowTurnShortened = false
                        btzHorizonSec = BASE_BTZ_HORIZON_SEC
                    }
                }
            }
        }

        // 3. Off-center duration & keepBoresightCentered / 15s shorten
        val yawDeviation = abs(normalizeAngle(rawYaw - currentYawBias))
        if (yawDeviation > OFF_CENTER_ANGLE_RAD) {
            offCenterDurationSec += dt
            if (!inBtz && offCenterDurationSec > OFF_CENTER_SHORTEN_THRESHOLD_SEC && btzHorizonSec > OFF_CENTER_SHORTEN_HORIZON_SEC) {
                btzHorizonSec = OFF_CENTER_SHORTEN_HORIZON_SEC
            }
            if (offCenterDurationSec > KEEP_BORESIGHT_CENTERED_SEC) {
                inBtz = true
                targetYawBias = rawYaw
                offCenterDurationSec = 0.0
            }
        } else {
            offCenterDurationSec = 0.0
        }

        // 4. Enter BTZ when quiescent period exceeds horizon
        if (quiescentDurationSec >= btzHorizonSec) {
            inBtz = true
            targetYawBias = rawYaw
        }

        // 5. CMAudioPerceptualFilter::feed
        val error = normalizeAngle(targetYawBias - currentYawBias)
        val theta = abs(error)
        if (theta > 1e-5) {
            val omega = if (theta > PERCEPTUAL_FAST_THRESHOLD_RAD) {
                val sweepS = max(sweepDurationSeconds(theta), MIN_SWEEP_DURATION_SEC)
                max(theta / sweepS, max(yawRate, PERCEPTUAL_MIN_DRIFT_RAD_S))
            } else {
                PERCEPTUAL_MIN_DRIFT_RAD_S
            }
            val step = min(theta, omega * dt)
            currentYawBias = normalizeAngle(currentYawBias + sign(error) * step)
        }
    }
}
