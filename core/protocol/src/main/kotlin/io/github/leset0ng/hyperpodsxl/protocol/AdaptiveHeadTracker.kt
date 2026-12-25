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
 * The calibration maps infinitesimal rotations to the following HID axis signs.
 * Its components are not independent Euler angles.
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
    private val predictor = PosePredictor()
    val predictionMs: Double get() = predictor.predictionMs

    private var currentYawBias: Double = 0.0
    private var targetYawBias: Double = 0.0

    // Hysteresis applies to learning the neutral yaw only, never to rendering.
    private var tiltGuard = false
    private var quietAnchorYaw = 0.0
    private var hasQuietAnchor = false
    private var quiescentDurationSec: Double = 0.0
    private var nonQuiescentDurationSec: Double = 0.0
    private var btzHorizonSec: Double = BASE_BTZ_HORIZON_SEC
    private var offCenterDurationSec: Double = 0.0

    private var slowTurnDurationSec: Double = 0.0
    private var slowTurnStartYaw: Double = 0.0
    private var slowTurnDirection = 0.0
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
        predictor.reset()
        currentYawBias = 0.0
        targetYawBias = 0.0
        resetBtzState()
    }

    /** Immediate manual recenter (e.g., user tapped the Recenter button). */
    fun recenter(latestOrientation: Quaternion?) {
        reset(latestOrientation)
    }

    private fun resetBtzState() {
        hasQuietAnchor = false
        tiltGuard = false
        quiescentDurationSec = 0.0
        nonQuiescentDurationSec = 0.0
        btzHorizonSec = BASE_BTZ_HORIZON_SEC
        offCenterDurationSec = 0.0
        slowTurnDurationSec = 0.0
        slowTurnStartYaw = 0.0
        slowTurnDirection = 0.0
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
    ) = update(orientation, calMatrix, timestampMs, out, 0.0)

    /** [predictionMs] is the trusted sample-to-render budget. Zero disables prediction. */
    fun update(
        orientation: Quaternion,
        calMatrix: List<Double>,
        timestampMs: Long,
        out: DoubleArray,
        predictionMs: Double,
    ) {
        require(calMatrix.size == 9)
        for (i in 0 until 9) {
            val v = calMatrix[i]
            require(v.isFinite())
            scratchCal[i] = v
        }
        updateInto(orientation, scratchCal, timestampMs, out, predictionMs)
    }

    /**
     * Zero-allocation [update] for callers that already hold a validated 3x3 row-major [DoubleArray].
     */
    fun update(
        orientation: Quaternion,
        calMatrix: DoubleArray,
        timestampMs: Long,
        out: DoubleArray,
    ) = update(orientation, calMatrix, timestampMs, out, 0.0)

    fun update(
        orientation: Quaternion,
        calMatrix: DoubleArray,
        timestampMs: Long,
        out: DoubleArray,
        predictionMs: Double,
    ) {
        require(calMatrix.size == 9)
        for (i in 0 until 9) require(calMatrix[i].isFinite())
        updateInto(orientation, calMatrix, timestampMs, out, predictionMs)
    }

    private val scratchCal = DoubleArray(9)

    private fun updateInto(
        orientation: Quaternion,
        calMatrix: DoubleArray,
        timestampMs: Long,
        out: DoubleArray,
        predictionMs: Double,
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

        // A gap in sensor delivery is not evidence of stillness. Keep the
        // manual reference and accumulated bias, forget only the pending sweep.
        val interrupted = prevTimestampMs >= 0L &&
            (timestampMs < prevTimestampMs || timestampMs - prevTimestampMs > 250L)
        val dt = computeDtSeconds(timestampMs)
        if (interrupted) {
            resetBtzState()
            targetYawBias = currentYawBias
        }
        // Reference-relative unit quaternion, before taking any principal logarithm.
        val rx = neutralX; val ry = neutralY; val rz = neutralZ; val rw = neutralW
        val dx = rw * qx - rx * qw - ry * qz + rz * qy
        val dy = rw * qy + rx * qz - ry * qw - rz * qx
        val dz = rw * qz - rx * qy + ry * qx - rz * qw
        val dw = rw * qw + rx * qx + ry * qy + rz * qz
        scratchRaw[0] = dx; scratchRaw[1] = dy; scratchRaw[2] = dz
        applyUnchecked(calMatrix, scratchRaw, scratchHid)
        // Map the full rotation into the renderer basis. The HID matrix
        // can be a reflection. The Y sign makes the quaternion axis map a
        // proper rotation for both handednesses while preserving X and Z.
        val m = calMatrix
        val det = m[0] * (m[4]*m[8] - m[5]*m[7]) +
            m[1] * (m[5]*m[6] - m[3]*m[8]) + m[2] * (m[3]*m[7] - m[4]*m[6])
        val handed = if (det < 0.0) -1.0 else 1.0
        val x = scratchHid[0]; val y = scratchHid[1]; val z = scratchHid[2]
        // Compare head-up with the reference up, including roll and inversion.
        // Do not learn heading from an ill-conditioned horizontal projection.
        // Enter at 45 degrees tilt, leave at 35. Resume with a fresh quiet timer.
        val up = 1.0 - 2.0 * (x*x + y*y)
        val guarded = up < if (tiltGuard) 0.8191520442889918 else 0.7071067811865476
        if (guarded != tiltGuard) {
            resetBtzState()
            targetYawBias = currentYawBias
            tiltGuard = guarded
        }
        val learn = !guarded && !interrupted && dt > 0.0

        // computeRates
        var angularSpeed = 0.0
        var yawRate = 0.0
        val hasDelta = hasPrev && !interrupted && dt > 0.0
        if (hasDelta && (learn || predictionMs > 0.0)) {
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
            yawRate = scratchDeltaHid[2] / dt
        }
        hasPrev = true
        prevX = qx; prevY = qy; prevZ = qz; prevW = qw

        if (learn) {
            val right = 2.0 * (dw*z - handed*x*y)
            val forward = 1.0 - 2.0 * (x*x + z*z)
            updateBtzAndPerceptualFilter(atan2(right, forward), angularSpeed, yawRate, dt)
        }

        // Left multiply by Rz(-bias) in the reference frame. Never decompose
        // the rendered pose into heading/elevation or discard the roll axis.
        // DolbyHidl subsequently maps (rx,ry,rz) to (rx,-ry,-rz).
        var vx = -x
        var vy = -handed*y
        var vz = z
        var vw = dw
        // Right multiply in the local head frame. Prediction never feeds back
        // into the measured sample, recentering, or the next velocity estimate.
        if (predictor.advance(-scratchDeltaHid[0], -handed*scratchDeltaHid[1], scratchDeltaHid[2],
                if (hasDelta) dt else 0.0, timestampMs, predictionMs)) {
            val d = predictor.delta
            val ox = vx
            val oy = vy
            vx = ox*d[3] + dw*d[0] + oy*d[2] - z*d[1]
            vy = oy*d[3] + dw*d[1] + z*d[0] - ox*d[2]
            vz = z*d[3] + dw*d[2] + ox*d[1] - oy*d[0]
            vw = dw*d[3] - ox*d[0] - oy*d[1] - z*d[2]
        }
        if (currentYawBias == 0.0) {
            rotationVectorInto(vx, vy, vz, vw, out)
        } else {
            val half = currentYawBias * 0.5
            val c = cos(half)
            val s = sin(half)
            rotationVectorInto(c*vx + s*vy, c*vy - s*vx, c*vz - s*vw, c*vw + s*vz, out)
        }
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
        val yawSpeed = abs(yawRate)
        // A subsequent brisk turn or reversal cancels a pending one-second
        // horizon, even if quiet time never reached the BTZ entry threshold.
        if (angularSpeed > SLOW_TURN_MAX_SPEED ||
            (yawSpeed >= SLOW_TURN_MIN_SPEED && yawRate * slowTurnDirection < 0.0)) {
            slowTurnDurationSec = 0.0
            slowTurnShortened = false
            btzHorizonSec = BASE_BTZ_HORIZON_SEC
        }
        if (yawSpeed >= SLOW_TURN_MIN_SPEED && angularSpeed <= SLOW_TURN_MAX_SPEED) {
            if (slowTurnDurationSec == 0.0) {
                slowTurnStartYaw = rawYaw
                slowTurnDirection = sign(yawRate)
            }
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

        // The grace period tolerates jitter in the quiet timer, never in
        // the rendered angle. A deliberate movement also invalidates a stale
        // sweep target. Use net displacement to catch slow turns below 10°/s.
        val moving = angularSpeed > QUIESCENT_SPEED_RAD_S
        if (!hasQuietAnchor) {
            hasQuietAnchor = true
            quietAnchorYaw = rawYaw
        }
        if (moving) nonQuiescentDurationSec = min(NON_QUIESCENT_GRACE_SEC + 1e-6, nonQuiescentDurationSec + dt)
        else nonQuiescentDurationSec = max(0.0, nonQuiescentDurationSec - dt)
        if (nonQuiescentDurationSec > NON_QUIESCENT_GRACE_SEC ||
            abs(normalizeAngle(rawYaw - quietAnchorYaw)) > 0.034906585) { // 2°
            quiescentDurationSec = 0.0
            quietAnchorYaw = rawYaw
            targetYawBias = currentYawBias
            if (inBtz) {
                inBtz = false
                slowTurnShortened = false
                btzHorizonSec = BASE_BTZ_HORIZON_SEC
            }
        }
        if (moving) {
            targetYawBias = currentYawBias
            return
        }
        quiescentDurationSec += dt

        // 3. Off-center duration & keepBoresightCentered / 15s shorten
        val yawDeviation = abs(normalizeAngle(rawYaw - currentYawBias))
        if (yawDeviation > OFF_CENTER_ANGLE_RAD) {
            offCenterDurationSec += dt
            if (!inBtz && offCenterDurationSec > OFF_CENTER_SHORTEN_THRESHOLD_SEC && btzHorizonSec > OFF_CENTER_SHORTEN_HORIZON_SEC) {
                btzHorizonSec = OFF_CENTER_SHORTEN_HORIZON_SEC
            }
            if (offCenterDurationSec > KEEP_BORESIGHT_CENTERED_SEC && quiescentDurationSec >= SLOW_TURN_SHORTEN_HORIZON_SEC) {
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
                max(theta / sweepS, max(yawSpeed, PERCEPTUAL_MIN_DRIFT_RAD_S))
            } else {
                PERCEPTUAL_MIN_DRIFT_RAD_S
            }
            val step = min(theta, omega * dt)
            currentYawBias = normalizeAngle(currentYawBias + sign(error) * step)
        }
    }
}
