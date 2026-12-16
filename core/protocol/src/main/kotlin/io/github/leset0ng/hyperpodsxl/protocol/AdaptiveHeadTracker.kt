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

    private var hasNeutral = false
    private var neutralX = 0.0
    private var neutralY = 0.0
    private var neutralZ = 0.0
    private var neutralW = 1.0
    private var hasPrev = false
    private var prevX = 0.0
    private var prevY = 0.0
    private var prevZ = 0.0
    private var prevW = 1.0
    private var prevTimestampMs: Long = -1L
    // Reusable scratch buffers; the tracker is confined to one motion lock.
    private val scratchRaw = DoubleArray(3)
    private val scratchHid = DoubleArray(3)
    private val scratchDelta = DoubleArray(3)
    private val scratchDeltaHid = DoubleArray(3)
    private val scratchOut = DoubleArray(3)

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
        if (initialOrientation == null) {
            hasNeutral = false
            hasPrev = false
        } else {
            val q = initialOrientation.normalized()
            hasNeutral = true
            neutralX = q.x; neutralY = q.y; neutralZ = q.z; neutralW = q.w
            hasPrev = true
            prevX = q.x; prevY = q.y; prevZ = q.z; prevW = q.w
        }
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
        val out = DoubleArray(3)
        update(orientation, calMatrix, timestampMs, out)
        return listOf(out[0], out[1], out[2])
    }

    /**
     * Allocation-light [update] for the per-frame host path. [out] receives the
     * Dolby head-to-stage rotation vector.
     */
    fun update(
        orientation: Quaternion,
        calMatrix: List<Double>,
        timestampMs: Long,
        out: DoubleArray,
    ) {
        require(calMatrix.size == 9)
        for (i in 0 until 9) {
            val v = calMatrix[i]
            require(v.isFinite())
            scratchCal[i] = v
        }
        updateInto(orientation, scratchCal, timestampMs, out)
    }

    /**
     * Zero-allocation [update] for callers that already hold a validated 3x3 row-major [DoubleArray].
     */
    fun update(
        orientation: Quaternion,
        calMatrix: DoubleArray,
        timestampMs: Long,
        out: DoubleArray,
    ) {
        require(calMatrix.size == 9)
        for (i in 0 until 9) require(calMatrix[i].isFinite())
        updateInto(orientation, calMatrix, timestampMs, out)
    }

    private val scratchCal = DoubleArray(9)

    private fun updateInto(
        orientation: Quaternion,
        calMatrix: DoubleArray,
        timestampMs: Long,
        out: DoubleArray,
    ) {
        // Normalize the incoming sample once.
        val ox = orientation.x; val oy = orientation.y; val oz = orientation.z; val ow = orientation.w
        val norm = sqrt(ox * ox + oy * oy + oz * oz + ow * ow)
        require(norm.isFinite() && norm > 1e-8)
        val qx = ox / norm; val qy = oy / norm; val qz = oz / norm; val qw = ow / norm

        if (!hasNeutral) {
            hasNeutral = true
            neutralX = qx; neutralY = qy; neutralZ = qz; neutralW = qw
        }

        val dt = computeDtSeconds(timestampMs)
        // rawVector = (ref.inverse() * normQ).rotationVector()
        val rx = neutralX; val ry = neutralY; val rz = neutralZ; val rw = neutralW
        val dx = rw * qx - rx * qw - ry * qz + rz * qy
        val dy = rw * qy + rx * qz - ry * qw - rz * qx
        val dz = rw * qz - rx * qy + ry * qx - rz * qw
        val dw = rw * qw + rx * qx + ry * qy + rz * qz
        rotationVectorInto(dx, dy, dz, dw, scratchRaw)
        applyUnchecked(calMatrix, scratchRaw, scratchHid)
        val rawYaw = scratchHid[2]

        // computeRates
        var angularSpeed = 0.0
        var yawRate = 0.0
        if (hasPrev && dt > 0.0) {
            val px = prevX; val py = prevY; val pz = prevZ; val pw = prevW
            val ex = pw * qx - px * qw - py * qz + pz * qy
            val ey = pw * qy + px * qz - py * qw - pz * qx
            val ez = pw * qz - px * qy + py * qx - pz * qw
            val ew = pw * qw + px * qx + py * qy + pz * qz
            rotationVectorInto(ex, ey, ez, ew, scratchDelta)
            angularSpeed = sqrt(
                scratchDelta[0] * scratchDelta[0] +
                    scratchDelta[1] * scratchDelta[1] +
                    scratchDelta[2] * scratchDelta[2]
            ) / dt
            applyUnchecked(calMatrix, scratchDelta, scratchDeltaHid)
            yawRate = kotlin.math.abs(scratchDeltaHid[2]) / dt
        }
        hasPrev = true
        prevX = qx; prevY = qy; prevZ = qz; prevW = qw

        if (dt > 0.0) {
            updateBtzAndPerceptualFilter(rawYaw, angularSpeed, yawRate, dt)
        }

        val correctedYaw = normalizeAngle(scratchHid[2] - currentYawBias)
        MotionCalibration.toHeadToStageInto(scratchHid[0], scratchHid[1], correctedYaw, out)
    }

    private fun rotationVectorInto(x: Double, y: Double, z: Double, w: Double, out: DoubleArray) {
        var nx = x; var ny = y; var nz = z; var nw = w
        if (nw < 0) { nx = -nx; ny = -ny; nz = -nz; nw = -nw }
        val n = sqrt(nx * nx + ny * ny + nz * nz)
        if (n < 1e-8) { out[0] = 0.0; out[1] = 0.0; out[2] = 0.0; return }
        val a = 2 * atan2(n, nw) / n
        out[0] = nx * a; out[1] = ny * a; out[2] = nz * a
    }

    private fun applyUnchecked(m: DoubleArray, v: DoubleArray, out: DoubleArray) {
        val x = v[0]; val y = v[1]; val z = v[2]
        out[0] = m[0] * x + m[1] * y + m[2] * z
        out[1] = m[3] * x + m[4] * y + m[5] * z
        out[2] = m[6] * x + m[7] * y + m[8] * z
    }

    private fun computeDtSeconds(timestampMs: Long): Double {
        val prev = prevTimestampMs
        prevTimestampMs = timestampMs
        if (prev < 0L || timestampMs <= prev) return 0.0
        return ((timestampMs - prev) / 1000.0).coerceIn(0.001, 0.25)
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
                    slowTurnShortened = false
                    btzHorizonSec = BASE_BTZ_HORIZON_SEC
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
            if (!slowTurnShortened && btzHorizonSec > SLOW_TURN_SHORTEN_HORIZON_SEC) {
                btzHorizonSec = BASE_BTZ_HORIZON_SEC
            }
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
