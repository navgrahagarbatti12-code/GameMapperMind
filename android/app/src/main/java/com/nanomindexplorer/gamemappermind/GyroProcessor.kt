package com.nanomindexplorer.gamemappermind

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Gyro configuration for one game profile. Pure data, no Android dependencies, so it can be
 * unit-tested on a plain JVM. Parsed from the profile's "gyro" JSON object by [fromJson].
 */
data class GyroConfig(
    val enabled: Boolean = false,
    val sensitivityX: Float = 1.0f,      // stick deflection per rad/s
    val sensitivityY: Float = 1.0f,
    val smoothing: Float = 0.25f,        // 0..0.95, output EMA (higher = smoother, more latency)
    val filterStrength: Float = 0.4f,    // 0..1, low-pass on raw rate + spike rejection
    val deadzone: Float = 0.02f,         // rad/s, applied after bias removal
    val invertX: Boolean = false,
    val invertY: Boolean = false,
    val activationMode: String = MODE_ALWAYS,
    val activationButton: String = "",   // hold/toggle: physical button; ads: ADS button
    val activationMappingId: String = "", // mapping mode: id of the virtual button node
    val biasX: Float = 0f,               // rad/s, from still-device calibration
    val biasY: Float = 0f,
    val biasZ: Float = 0f
) {
    companion object {
        const val MODE_ALWAYS = "always"
        const val MODE_HOLD = "hold"
        const val MODE_TOGGLE = "toggle"
        const val MODE_ADS = "ads"
        const val MODE_MAPPING = "mapping"
        val MODES = setOf(MODE_ALWAYS, MODE_HOLD, MODE_TOGGLE, MODE_ADS, MODE_MAPPING)
    }
}

/**
 * Converts raw gyro angular velocity (rad/s, device axes) into a stick deflection (-1..1).
 *
 * Responsibilities: orientation mapping, bias removal, spike rejection, low-pass filter,
 * dead zone, per-axis sensitivity/inversion, output smoothing, and a soft-start ramp so the
 * camera never jumps when gyro (re)activates. Not thread-safe: call from a single thread.
 */
class GyroProcessor {
    @Volatile var config: GyroConfig = GyroConfig()
        set(value) { field = value }

    // Filter state
    private var fx = 0f
    private var fy = 0f
    private var sx = 0f
    private var sy = 0f
    private var primed = false
    private var rampStartNanos = 0L

    var outX = 0f; private set
    var outY = 0f; private set

    /** Clear all filter state. Call whenever gyro goes from inactive to active. */
    fun reset(nowNanos: Long) {
        fx = 0f; fy = 0f; sx = 0f; sy = 0f
        outX = 0f; outY = 0f
        primed = false
        rampStartNanos = nowNanos
    }

    /**
     * @param gx,gy,gz raw TYPE_GYROSCOPE values (rad/s)
     * @param rotation Surface.ROTATION_* (0,1,2,3)
     * @param nowNanos SensorEvent.timestamp (monotonic)
     * @return true if output is non-zero
     */
    fun process(gx: Float, gy: Float, gz: Float, rotation: Int, nowNanos: Long): Boolean {
        val c = config
        val bx = gx - c.biasX
        val by = gy - c.biasY
        val bz = gz - c.biasZ
        val (rawX, rawY) = mapToScreen(bx, by, bz, rotation)

        // Reject non-finite and absurd samples (sensor glitches). 35 rad/s ~ 2000 deg/s.
        if (!rawX.isFinite() || !rawY.isFinite() || abs(rawX) > 35f || abs(rawY) > 35f) {
            return outX != 0f || outY != 0f
        }

        if (!primed) { fx = rawX; fy = rawY; primed = true }

        // Spike rejection: large single-sample jumps are blended instead of passed through.
        val spikeLimit = 6f - 4f * c.filterStrength.coerceIn(0f, 1f) // 6 .. 2 rad/s per sample
        val dxs = rawX - fx
        val dys = rawY - fy
        val clampedX = if (abs(dxs) > spikeLimit) fx + dxs.coerceIn(-spikeLimit, spikeLimit) else rawX
        val clampedY = if (abs(dys) > spikeLimit) fy + dys.coerceIn(-spikeLimit, spikeLimit) else rawY

        // Low-pass (EMA). filterStrength 0 -> alpha 1 (no filter), 1 -> alpha 0.15.
        val aLow = 1f - 0.85f * c.filterStrength.coerceIn(0f, 1f)
        fx += aLow * (clampedX - fx)
        fy += aLow * (clampedY - fy)

        // Radial dead zone with rescale so output ramps from 0 (no step at the edge).
        var ex = fx; var ey = fy
        val mag = sqrt(ex * ex + ey * ey)
        val dz = c.deadzone.coerceIn(0f, 1f)
        if (mag <= dz) { ex = 0f; ey = 0f } else {
            val k = (mag - dz) / mag
            ex *= k; ey *= k
        }

        var tx = ex * c.sensitivityX * (if (c.invertX) -1f else 1f)
        var ty = ey * c.sensitivityY * (if (c.invertY) -1f else 1f)

        // Soft start: ramp 0 -> 1 over 120 ms after activation.
        val ramp = ((nowNanos - rampStartNanos) / 120_000_000f).coerceIn(0f, 1f)
        tx *= ramp; ty *= ramp

        // Output smoothing.
        val aOut = 1f - c.smoothing.coerceIn(0f, 0.95f)
        sx += aOut * (tx - sx)
        sy += aOut * (ty - sy)
        if (abs(sx) < 0.0005f) sx = 0f
        if (abs(sy) < 0.0005f) sy = 0f

        outX = sx.coerceIn(-1f, 1f)
        outY = sy.coerceIn(-1f, 1f)
        return outX != 0f || outY != 0f
    }

    companion object {
        /**
         * Map device-frame angular velocity to screen-space aiming rates for the display
         * rotation. Yaw (turn left/right) and pitch (tilt up/down) as the player perceives them.
         * Landscape (ROTATION_90/270) is the normal gaming orientation.
         */
        fun mapToScreen(gx: Float, gy: Float, gz: Float, rotation: Int): Pair<Float, Float> =
            when (rotation) {
                1 -> Pair(-gy, gx)    // ROTATION_90  (landscape)
                3 -> Pair(gy, -gx)    // ROTATION_270 (reverse landscape)
                2 -> Pair(-gz, -gx)   // ROTATION_180
                else -> Pair(gz, gx)  // ROTATION_0 (portrait)
            }

        /**
         * Average still samples into a bias. Returns null if the device was not still
         * (so a bad calibration never gets saved).
         */
        fun computeBias(samples: List<FloatArray>, maxStdDev: Float = 0.05f): FloatArray? {
            if (samples.size < 30) return null
            val n = samples.size
            val mean = FloatArray(3)
            for (s in samples) for (i in 0..2) mean[i] += s[i] / n
            for (i in 0..2) {
                var v = 0f
                for (s in samples) { val d = s[i] - mean[i]; v += d * d }
                if (sqrt(v / n) > maxStdDev) return null
            }
            return mean
        }
    }
}

/**
 * Decides whether gyro should currently influence the camera, based on activation mode and
 * controller state. Pure logic; the mapper feeds it button/mapping events.
 */
class GyroActivation {
    private var toggled = false
    private var buttonHeld = false
    private var mappingActive = false

    fun reset() { toggled = false; buttonHeld = false; mappingActive = false }

    fun onButton(cfg: GyroConfig, name: String, isDown: Boolean) {
        val target = cfg.activationButton
        if (target.isEmpty() || !name.equals(target, ignoreCase = true)) return
        when (cfg.activationMode) {
            GyroConfig.MODE_HOLD, GyroConfig.MODE_ADS -> buttonHeld = isDown
            GyroConfig.MODE_TOGGLE -> if (isDown) toggled = !toggled
        }
    }

    fun setMappingActive(active: Boolean) { mappingActive = active }

    /** Physical controller gone: nothing can be held any more. Keeps toggle state off too. */
    fun onControllerLost() { buttonHeld = false; mappingActive = false; toggled = false }

    fun isActive(cfg: GyroConfig): Boolean {
        if (!cfg.enabled) return false
        return when (cfg.activationMode) {
            GyroConfig.MODE_ALWAYS -> true
            GyroConfig.MODE_HOLD, GyroConfig.MODE_ADS -> buttonHeld
            GyroConfig.MODE_TOGGLE -> toggled
            GyroConfig.MODE_MAPPING -> mappingActive
            else -> false
        }
    }
}
