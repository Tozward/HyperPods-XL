/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Body-frame increment for rendering only. Rates come from consecutive measured
 * quaternions, so keep a tighter angular budget than a direct gyro predictor.
 * Confined to the tracker's motion lock. All time inputs use the sample clock.
 */
internal class PosePredictor {
    private companion object {
        const val MAX_RATE = 8.72664626         // 500 deg/s
        const val MIN_ACCEL = 8.72664626        // 500 deg/s²
        const val MAX_ACCEL = 52.35987756       // 3000 deg/s²
        const val MAX_LEAD = 0.05235987756      // 3 deg on abrupt stop
        const val HISTORY = 4
    }

    val delta = DoubleArray(4)
    var predictionMs = 0.0
        private set
    private var trustedSamples = 0
    private var wx = 0.0
    private var wy = 0.0
    private var wz = 0.0
    private val accelerations = DoubleArray(3 * HISTORY)
    private var count = 0
    private var index = 0
    private var holdUntil = 0L
    private var yawHoldUntil = 0L
    private var tiltHoldUntil = 0L

    fun reset() {
        trustedSamples = 0
        count = 0
        index = 0
        predictionMs = 0.0
        holdUntil = 0L
        yawHoldUntil = 0L
        tiltHoldUntil = 0L
    }

    // Norm of the three per-axis variances, before clipping acceleration.
    private fun unstable(x: Double, y: Double, z: Double): Boolean {
        accelerations[index] = x
        accelerations[index + 1] = y
        accelerations[index + 2] = z
        index = (index + 3) % accelerations.size
        if (count < HISTORY) count++
        var squared = 0.0
        for (axis in 0..2) {
            var sum = 0.0
            var squares = 0.0
            for (i in 0 until count) {
                val a = accelerations[3 * i + axis]
                sum += a
                squares += a * a
            }
            val variance = (squares - sum * sum / count) / count
            squared += variance * variance
        }
        return squared > 3000.0 * 3000.0
    }

    /** Returns true only when [delta] contains a new incremental quaternion. */
    fun advance(x: Double, y: Double, z: Double, dt: Double, now: Long, budgetMs: Double): Boolean {
        val previousMs = predictionMs
        predictionMs = 0.0
        if (!budgetMs.isFinite() || budgetMs <= 0.0) {
            reset()
            return false
        }
        // The first sample on a new clock is an anchor. Never estimate
        // velocity across the arrival-time / sensor-time boundary.
        if (trustedSamples == 0 || dt <= 0.003 || dt > 0.040) {
            reset()
            trustedSamples = 1
            return false
        }
        val vx = x / dt
        val vy = y / dt
        val vz = z / dt
        val ax = (vx - wx) / dt
        val ay = (vy - wy) / dt
        val az = (vz - wz) / dt
        val continuing = vx * wx + vy * wy + vz * wz > 0.0
        wx = vx
        wy = vy
        wz = vz
        if (trustedSamples == 1) {
            trustedSamples = 2
            return false
        }
        if (unstable(ax, ay, az)) {
            holdUntil = now + 500
            yawHoldUntil = now + 1_000
            tiltHoldUntil = now + 10_000
        }
        val speed = sqrt(vx * vx + vy * vy + vz * vz)
        if (!continuing || now < holdUntil || speed < 0.01) return false
        // Taper near rest instead of switching at a hard slow-turn threshold.
        val target = min(100.0, budgetMs) * min(1.0, speed / 0.08)
        val h = min(target, previousMs + dt * 1000.0) * 0.001
        val accel = sqrt(ax * ax + ay * ay + az * az)
        val gain = if (accel < MIN_ACCEL) 0.0 else 0.5 * h * min(1.0, MAX_ACCEL / accel)
        // XL's head-up axis is Z. Never extrapolate a deceleration past rest.
        val px = if (now < tiltHoldUntil) vx else vx + gain * ax
        val py = if (now < tiltHoldUntil) vy else vy + gain * ay
        val pz = if (now < yawHoldUntil) vz else vz + gain * az
        if (px * vx + py * vy + pz * vz <= 0.0) return false
        val rate = sqrt(px * px + py * py + pz * pz)
        val lead = min(MAX_LEAD, min(rate, MAX_RATE) * h)
        val k = sin(0.5 * lead) / rate
        delta[0] = k * px
        delta[1] = k * py
        delta[2] = k * pz
        delta[3] = cos(0.5 * lead)
        predictionMs = lead * 1000.0 / rate
        return true
    }
}
